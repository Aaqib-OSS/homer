package homer.agentdebug.execution

import homer.agentdebug.stubs.DebugFileOperations
import homer.agentdebug.stubs.DebugLangfuseClient
import homer.agentdebug.stubs.SkipLangGraphExecutor
import homer.agentdebug.stubs.SkipRunAgentExecutor
import homer.agentdebug.stubs.SkipRunnerCmdExecutor
import homer.app.EnvConstants
import homer.app.config.ExecutionConfig
import homer.app.executors.ArtifactNameResolver
import homer.app.executors.ArtifactStemSecrets
import homer.app.executors.CommandExecutorFactory
import homer.app.executors.ExecutionContext
import homer.app.executors.llm.LlmCommandExecutors
import homer.app.executors.llm.LlmHarnessConfig
import homer.app.infra.DefaultTextCompiler
import homer.app.infra.DescriptorOpen
import homer.app.infra.LlmCostResolver
import homer.app.infra.OtelTelemetryService
import homer.app.infra.ProcessJobRegistry
import homer.app.infra.ResultToEnvMapper
import homer.app.infra.RunLineage
import homer.app.infra.SecretRedactor
import homer.app.infra.WhenEvaluator
import homer.app.infra.Workspace
import homer.app.infra.WorkspaceConfigFactory
import homer.app.infra.WorkspaceEnvConfig
import homer.app.models.Agent
import homer.app.models.AppConfig
import homer.app.models.Command
import homer.app.models.CommandResult
import homer.app.models.LangfuseConfig
import homer.app.models.OpenTelemetryExport
import homer.app.models.kind
import homer.app.services.CostMeter
import homer.app.services.LlmTelemetryService
import homer.app.services.ProcessManager
import homer.app.services.persistence.CostRepository
import homer.app.services.persistence.DatabaseService
import homer.app.services.persistence.ProcessRepository
import io.opentelemetry.api.trace.Span
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.Logger
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

class DebugAgentRunner(
    private val appConfig: AppConfig,
    private val agent: Agent,
    options: DebugRunOptions,
    private val logger: Logger,
) {
    private val envOverrides = options.envOverrides
    private val inputMap = options.inputMap
    private val dryRun = options.dryRun
    private val keepWorkspace = options.keepWorkspace
    private val cmdIndex = options.cmdIndex

    private val fileOperations = DebugFileOperations().also { DescriptorOpen.logStatus(logger) }

    private val dummyLangfuseConfig =
        LangfuseConfig(
            serverUrl = "http://localhost",
            publicKey = "pk-debug",
            secretKey = "sk-debug",
        )

    /** Runs the agent's commands; `true` = a command failed, a `when` aborted the run, or [cmdIndex] is out of range. */
    suspend fun run(): Boolean {
        val commands = agent.commands
        val totalCmds = commands.size
        if (cmdIndex != null && cmdIndex !in commands.indices) {
            println("[ERROR] ${outOfRangeMessage(totalCmds)}")
            return true
        }

        val textCompiler = DefaultTextCompiler()
        val executorFactory = debugExecutorFactory()
        val workspace = debugWorkspace(textCompiler)

        val globalEnvCount = appConfig.globalEnv.size
        val agentEnvCount = agent.env.size
        val inputCount = inputMap.size
        val totalVars = workspace.config.env.size

        println("[INFO] Agent: ${agent.name} ($totalCmds command${if (totalCmds != 1) "s" else ""})")
        println("[INFO] Workspace: ${workspace.config.projectRoot}")
        println("[INFO] Env: $globalEnvCount global + $agentEnvCount agent + $inputCount input = $totalVars vars")

        val executionConfig = ExecutionConfig()
        val session = DebugSession(workspace, executorFactory, textCompiler, executionConfig)
        val tally = RunTally()

        val indicesToRun = if (cmdIndex != null) listOf(cmdIndex) else commands.indices.toList()

        for (i in indicesToRun) {
            if (tally.record(runCommand(session, i, commands[i], totalCmds))) break
        }

        finish(tally, workspace)

        return tally.hadError
    }

    /** The `[ERROR]` line for a `--cmd` index outside the agent's commands; it names only the index, agent and count. */
    private fun outOfRangeMessage(totalCmds: Int): String {
        val count = "$totalCmds command${if (totalCmds != 1) "s" else ""}"
        val range = if (totalCmds == 0) "" else " (0..${totalCmds - 1})"
        return "--cmd $cmdIndex is out of range: agent '${agent.name}' has $count$range"
    }

    /**
     * The server's executor factory with the sub-agent, LangGraph and runnerCmd executors
     * stubbed out and no real Langfuse behind it.
     */
    private fun debugExecutorFactory(): CommandExecutorFactory {
        val telemetryService = OtelTelemetryService(dummyLangfuseConfig, OpenTelemetryExport.LOG)
        val llmTelemetryService = LlmTelemetryService(telemetryService, logger)
        val langfuseClient = DebugLangfuseClient()
        val skipRunAgentExecutor = SkipRunAgentExecutor()
        val skipLangGraphExecutor = SkipLangGraphExecutor()
        val skipRunnerCmdExecutor = SkipRunnerCmdExecutor()
        // processId stays -1 and agentName "", so cost and cap checks are no-ops; ProcessManager and CostMeter
        // need a throwaway temp database that has the schema.
        val dbFile = Files.createTempFile("agentdebug-", ".db")
        // WAL mode writes -wal/-shm sidecars next to the main file; delete all three on exit.
        listOf("", "-wal", "-shm").forEach { java.io.File("$dbFile$it").deleteOnExit() }
        val databaseService = DatabaseService(dbFile.toString(), logger).also { it.migrate() }
        val jobRegistry = ProcessJobRegistry()
        val processManager = ProcessManager(ProcessRepository(databaseService, jobRegistry), jobRegistry, logger)
        val costMeter = CostMeter(repository = CostRepository(databaseService))
        return CommandExecutorFactory(
            fileOperations = fileOperations,
            llmExecutors =
                LlmCommandExecutors.create(
                    langfuseClient = langfuseClient,
                    telemetry = llmTelemetryService,
                    stepRecords = processManager,
                    costRecorder = costMeter,
                    // A debug run exits when its agent does; a session lookup still settling then is simply dropped.
                    settlementScope = CoroutineScope(SupervisorJob()),
                    fileOperations = fileOperations,
                    llmCostResolver = LlmCostResolver(appConfig.llmPrice?.sessionSpend),
                    config =
                        LlmHarnessConfig(
                            requireClaudeCodeVersion = appConfig.server.requireClaudeCodeVersion,
                            claudeDropSystemSubtypes = appConfig.server.claudeDropSystemSubtypes.toSet(),
                        ),
                ),
            runAgentExecutor = skipRunAgentExecutor,
            langGraphExecutor = skipLangGraphExecutor,
            runnerCmdExecutor = skipRunnerCmdExecutor,
        )
    }

    /** The agent's workspace with the run's `HMR_*` debug values and env overrides applied, created on disk. */
    private fun debugWorkspace(textCompiler: DefaultTextCompiler): Workspace {
        val workspaceConfig =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = appConfig.workspaceRootPath,
                        globalEnv = appConfig.globalEnv,
                        parentEnvAllowlist = appConfig.parentEnvAllowlist,
                        // @SYSENV:-backed globalEnv names are secrets too; the factory folds
                        // them into secretEnvNames for every redactor built from this config.
                        sysEnvBackedGlobalEnvNames = appConfig.sysEnvBackedGlobalEnvNames,
                    ),
                textCompiler = textCompiler,
                hostEnvSupplier = { System.getenv() },
            ).createWorkspaceConfig(
                lineage = RunLineage(processId = 0),
                agent = agent.copy(workspace = agent.workspace.copy(cleanAfterFinish = !keepWorkspace)),
                queryParams = inputMap,
                // Same union as the run path (`Process.execute`): declared `secret: true` inputs and `@SYSENV:`-sourced
                // env values are screened. CWE-532.
                secretEnvNames = agent.secretEnvNames + agent.sysEnvBackedEnvNames,
            )

        // Apply HMR_* vars and env overrides
        val debugEnv =
            workspaceConfig.env +
                mapOf(
                    EnvConstants.SERVER_ID to "agentdebug",
                    EnvConstants.AGENT_NAME to agent.name,
                ) + envOverrides

        val finalWorkspaceConfig = workspaceConfig.copy(env = debugEnv)
        val workspace = Workspace(finalWorkspaceConfig, Span.getInvalid())
        workspace.create()
        return workspace
    }

    /** A real run's summary line, then the workspace kept or cleaned up; a dry run prints nothing more. */
    private suspend fun finish(
        tally: RunTally,
        workspace: Workspace,
    ) {
        if (!dryRun) {
            println("─".repeat(53))
            println("[INFO] Done: ${tally.executed} executed, ${tally.skipped} skipped")
            if (keepWorkspace) {
                println("[INFO] Workspace kept at: ${workspace.config.projectRoot}")
            } else {
                workspace.cleanup()
            }
        }
    }

    private suspend fun runCommand(
        session: DebugSession,
        i: Int,
        cmd: Command,
        totalCmds: Int,
    ): StepOutcome {
        val displayIndex = "$i/${totalCmds - 1}"

        println("─".repeat(53))
        println("[CMD $displayIndex] ${cmd.kind} \"${cmd.label}\"  timeout=${cmd.timeout}s")

        val skipReason = debugSkipReason(cmd)
        if (skipReason != null) {
            println(skipReason)
            return StepOutcome.SKIPPED
        }

        if (dryRun) {
            DryRunPrinter.print(
                cmd,
                session.workspace.config.env,
                SecretRedactor.from(session.workspace.config.env, session.workspace.config.secretEnvNames),
            )
            return StepOutcome.PRINTED
        }

        // Evaluate `when` predicate before running the command (real-run only).
        // Dry-run already printed the predicate via DryRunPrinter.
        evaluateWhen(cmd, i, session.workspace)?.let { return it }

        return executeCommand(session, i, cmd)
    }

    /** Why [cmd] is not executed in debug mode, as its `[SKIP]` line; `null` = it runs. */
    private fun debugSkipReason(cmd: Command): String? =
        when (cmd) {
            is Command.RunAgent -> {
                "[SKIP] Sub-agent commands are not executed in debug mode"
            }

            is Command.LangGraph -> {
                "[SKIP] LangGraph commands need server-side dispatch/continuation; not executed in debug mode"
            }

            is Command.RunnerCmd -> {
                "[SKIP] runnerCmd targets a configured RunnerRegistry, which agentdebug does not build; not executed in debug mode"
            }

            else -> {
                null
            }
        }

    /** The outcome a `when` predicate forces on [cmd]; `null` = run it. */
    private suspend fun evaluateWhen(
        cmd: Command,
        i: Int,
        workspace: Workspace,
    ): StepOutcome? {
        if (cmd.whenClause == null) return null
        val whenResult =
            WhenEvaluator(
                shell = workspace.shellExecutor,
                artifactsDir = workspace.config.artifacts,
                fileOperations = fileOperations,
            ).evaluate(cmd.whenClause, workspace.config.env, i)
        return when (
            val action =
                presentWhenResult(
                    whenResult,
                    SecretRedactor.from(workspace.config.env, workspace.config.secretEnvNames),
                )
        ) {
            is WhenAction.Run -> {
                null
            }

            is WhenAction.Skip -> {
                println(action.message)
                StepOutcome.SKIPPED
            }

            is WhenAction.Abort -> {
                println(action.message)
                StepOutcome.ABORTED
            }
        }
    }

    private suspend fun executeCommand(
        session: DebugSession,
        i: Int,
        cmd: Command,
    ): StepOutcome {
        val workspace = session.workspace
        val artifactNames = artifactNamesFor(i, workspace, session.textCompiler)
        val stdOut = artifactNames.stdOut(0)
        val stdErr = artifactNames.stdErr(0)

        val context =
            ExecutionContext(
                workspace = workspace,
                config = session.executionConfig,
                shell = workspace.shellExecutor,
                stdOut = stdOut,
                stdErr = stdErr,
                artifactNames = artifactNames,
            )

        val startMs = System.currentTimeMillis()
        val finalResult = executeTailing(cmd, context, session.executorFactory)

        val durationSec = (System.currentTimeMillis() - startMs) / 1000.0
        println("[CMD $i] exit=${finalResult.exitCode}  duration=${durationSec}s")

        // Apply resultEnvParam; the raw values still reach the workspace, only the printed line is screened (CWE-532).
        val envFromResult = ResultToEnvMapper(finalResult, fileOperations).mapToEnv(cmd.resultEnvParam)
        val redactor = SecretRedactor.from(workspace.config.env, workspace.config.secretEnvNames)
        envFromResult.forEach { (key, value) ->
            println("[ENV ] $key=${redactor.redact(value)}")
        }
        if (envFromResult.isNotEmpty()) {
            workspace.appendToEnv(envFromResult)
        }

        return stopOutcome(cmd, finalResult.exitCode)
    }

    /**
     * The outcome [exitCode] forces on [cmd]'s run: `FINISHED` at its `finishExitCode`, `FAILED` on an
     * unhandled non-zero exit, else `EXECUTED`. Mirrors `AgentExecutor`'s `finishRun = !continueIfFail && isFinishCode`.
     */
    private fun stopOutcome(
        cmd: Command,
        exitCode: Int,
    ): StepOutcome {
        val isFinishCode = cmd.finishExitCode != null && exitCode == cmd.finishExitCode
        if (!cmd.continueIfFail && isFinishCode) {
            println("[INFO] finishExitCode=$exitCode reached. Finishing run.")
            return StepOutcome.FINISHED
        }
        if (exitCode != 0 && !cmd.continueIfFail) {
            println("[ERROR] Command failed with exit=$exitCode. Stopping.")
            return StepOutcome.FAILED
        }
        return StepOutcome.EXECUTED
    }

    /** Command [i]'s artifact names, from the agent's template, as the server resolves them. */
    private fun artifactNamesFor(
        i: Int,
        workspace: Workspace,
        textCompiler: DefaultTextCompiler,
    ): ArtifactNameResolver =
        ArtifactNameResolver(
            template = agent.artifactNameTemplate,
            textCompiler = textCompiler,
            artifactsDir = workspace.config.artifacts,
            cmdIndex = i,
            envProvider = { workspace.config.env },
            secrets = ArtifactStemSecrets.of(workspace.config.env, workspace.config.secretEnvNames),
        )

    /** Runs [cmd] while echoing its stdout and stderr files as they grow, then flushes what is left. */
    private suspend fun executeTailing(
        cmd: Command,
        context: ExecutionContext,
        executorFactory: CommandExecutorFactory,
    ): CommandResult {
        // Each reader is single-owner: written only by its tail coroutine,
        // then read by the flush below after both coroutines are joined.
        val outReader = TailReader("[OUT]")
        val errReader = TailReader("[ERR]")

        val finalResult =
            coroutineScope {
                val tailOutJob: Job = launch(Dispatchers.IO) { tailFile(context.stdOut, outReader) }
                val tailErrJob: Job = launch(Dispatchers.IO) { tailFile(context.stdErr, errReader) }

                val executor = executorFactory.getExecutor(cmd)
                val result = executor.execute(cmd, context, Span.getInvalid())

                tailOutJob.cancelAndJoin()
                tailErrJob.cancelAndJoin()
                result
            }

        // Flush any remaining output (tail coroutines are joined, so the
        // readers' positions are final and accessed only from here).
        flushFile(context.stdOut, outReader)
        flushFile(context.stdErr, errReader)
        return finalResult
    }

    private suspend fun tailFile(
        path: Path,
        reader: TailReader,
    ) {
        while (true) {
            delay(100)
            if (!path.exists()) continue
            reader.consume(path.readText())
        }
    }

    private fun flushFile(
        path: Path,
        reader: TailReader,
    ) {
        if (!path.exists()) return
        reader.flushRemaining(path.readText())
    }
}

/** A debug run's execution environment, built once and shared by every command of the run. */
private data class DebugSession(
    val workspace: Workspace,
    val executorFactory: CommandExecutorFactory,
    val textCompiler: DefaultTextCompiler,
    val executionConfig: ExecutionConfig,
)

/** The run's counters, fed one [StepOutcome] per command. */
private class RunTally {
    var executed = 0
    var skipped = 0
    var hadError = false

    /** Counts [outcome]; true when it stops the run. */
    fun record(outcome: StepOutcome): Boolean =
        when (outcome) {
            StepOutcome.EXECUTED -> {
                executed++
                false
            }

            StepOutcome.SKIPPED -> {
                skipped++
                false
            }

            StepOutcome.PRINTED -> {
                false
            }

            StepOutcome.FAILED -> {
                executed++
                hadError = true
                true
            }

            StepOutcome.ABORTED -> {
                hadError = true
                true
            }

            StepOutcome.FINISHED -> {
                executed++
                true
            }
        }
}

/** How one command of the run ended, for the counters and the stop decision in `DebugAgentRunner.run`. */
private enum class StepOutcome { EXECUTED, SKIPPED, PRINTED, FAILED, ABORTED, FINISHED }
