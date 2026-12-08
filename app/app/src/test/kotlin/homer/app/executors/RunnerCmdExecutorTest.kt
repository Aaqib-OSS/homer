package homer.app.executors

import homer.app.SpanAttributes
import homer.app.fixtures.TestFixtures
import homer.app.infra.ExecOutput
import homer.app.infra.ExecRequest
import homer.app.infra.FileOperations
import homer.app.infra.OutputLineFilter
import homer.app.infra.SecretRedactor
import homer.app.infra.ShellExecutor
import homer.app.models.Command
import homer.app.models.CommandResult
import homer.app.models.ExecLoss
import homer.app.models.ExtraUploadSpec
import homer.app.models.RunnerConfig
import homer.app.models.RunnerFilter
import homer.app.runners.ActiveSessionsRegistry
import homer.app.runners.DownloadMode
import homer.app.runners.Runner
import homer.app.runners.RunnerRegistry
import homer.app.runners.RunnerSession
import homer.app.runners.RunnerSessionParams
import homer.app.runners.TarPackRequest
import homer.app.runners.TarStreams
import homer.app.runners.external.ExternalRunnerDomain
import homer.app.runners.external.OpResult
import homer.app.runners.external.RegisterInstanceRequest
import homer.app.runners.external.RunnerOp
import homer.app.runners.queue.RunnerClaimQueue
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private class FakeShell(
    private val exitCodes: MutableList<Int>,
    private val onCmd: suspend () -> Unit = {},
) : ShellExecutor {
    val invocations = mutableListOf<Pair<List<String>, String?>>()
    val outputs = mutableListOf<ExecOutput>()
    var lastEnv: Map<String, String> = emptyMap()
    var lastTimeout: Duration? = null
    var lastInterruptGrace: Duration? = null
    var lastStdOutFilter: OutputLineFilter? = null

    override suspend fun cmd(
        request: ExecRequest,
        output: ExecOutput,
    ): CommandResult {
        invocations += request.command to request.stdIn
        outputs += output
        lastEnv = request.env
        lastTimeout = request.timeout
        lastInterruptGrace = request.interruptGrace
        lastStdOutFilter = output.stdOutFilter
        onCmd()
        val code = if (exitCodes.isEmpty()) 0 else exitCodes.removeFirst()
        return CommandResult(exitCode = code, stdOut = output.stdOut, stdErr = output.stdErr)
    }
}

private class FakeSession(
    override val shell: ShellExecutor,
    private val overrides: Map<String, String> = emptyMap(),
    private val materializeOnDownload: Boolean = true,
    override val extraUploads: List<ExtraUploadSpec> = emptyList(),
    private val packOnUpload: Boolean = false,
) : RunnerSession {
    val calls = mutableListOf<String>()
    override val runnerAlias = "fake-box"
    override val env = mapOf("SESSION_VAR" to "s1")

    override suspend fun createWorkspace(): Map<String, String> {
        calls += "createWorkspace"
        return overrides
    }

    override suspend fun upload(
        local: Path,
        remoteRelative: String,
        excludes: List<String>,
    ) {
        calls += "upload:$remoteRelative"
        // Stands in for the kubernetes transport: its sync packs the source, and
        // TarStreams.pack refuses a symlinked one.
        if (packOnUpload) TarStreams.pack(OutputStream.nullOutputStream(), TarPackRequest(local))
    }

    override suspend fun download(
        remoteRelative: String,
        local: Path,
        mode: DownloadMode,
    ) {
        calls += "download:$remoteRelative:mode=$mode"
        if (materializeOnDownload) {
            local.parent?.let { Files.createDirectories(it) }
            Files.writeString(local, "result")
        }
    }

    override suspend fun cleanWorkspace() {
        calls += "cleanWorkspace"
    }

    override fun close() {
        calls += "close"
    }
}

private class FakeRunner(
    private val session: RunnerSession,
    override val runnerEnv: Map<String, String> = emptyMap(),
    override val sysEnvBackedEnvNames: Set<String> = emptySet(),
    override val isRemote: Boolean = false,
) : Runner {
    override val alias = "fake-box"

    override suspend fun openSession(params: RunnerSessionParams): RunnerSession = session
}

class RunnerCmdExecutorTest {
    private fun executor(
        session: RunnerSession,
        scope: CoroutineScope,
        activeSessions: ActiveSessionsRegistry = ActiveSessionsRegistry(),
    ) = RunnerCmdExecutor(
        runners = RunnerRegistry(listOf(FakeRunner(session))).also { it.start(scope) },
        activeSessions = activeSessions,
        fileOperations = TestFixtures.mockFileOperations(),
    )

    private fun command(
        check: List<String> = emptyList(),
        syncToRemote: List<String> = emptyList(),
        syncFromRemote: List<String> = emptyList(),
        finishExitCode: Int? = null,
    ) = Command.RunnerCmd(
        runner = "fake-box",
        execute = "echo hi",
        check = check,
        syncToRemote = syncToRemote,
        syncFromRemote = syncFromRemote,
        finishExitCode = finishExitCode,
    )

    private fun context(workdir: Path): ExecutionContext {
        val config =
            TestFixtures.mockWorkspaceConfig(
                projectRoot = workdir.parent,
                workdir = workdir,
                artifacts = workdir.parent.resolve("artifacts"),
                env = mapOf("HMR_WORK_DIR" to workdir.toString()),
            )
        return TestFixtures.mockExecutionContext(
            workspace = TestFixtures.mockWorkspace(config),
            stdOut = workdir.parent.resolve("cmd_0.out"),
            stdErr = workdir.parent.resolve("cmd_0.err"),
        )
    }

    private val workspaceCredential = "ws-credential-${UUID.randomUUID()}"
    private val runnerCredential = "runner-credential-${UUID.randomUUID()}"

    /** A runnerCmd whose rendered text quotes both a workspace credential and a runner `@SYSENV:` one. */
    private fun commandQuotingCredentials(
        syncToRemote: List<String> = emptyList(),
        syncFromRemote: List<String> = emptyList(),
    ) = command(syncToRemote = syncToRemote, syncFromRemote = syncFromRemote)
        .copy(execute = "curl -H 'Authorization: $workspaceCredential $runnerCredential'")

    /**
     * Runs [command] over a runner whose own credentials its text also quotes, and returns the failure
     * message — the text a span status and the run log carry, so both needles must have been applied.
     */
    private suspend fun screenedFailureMessage(
        scope: CoroutineScope,
        workdir: Path,
        command: Command.RunnerCmd,
        materializeOnDownload: Boolean = true,
    ): String {
        val session = FakeSession(FakeShell(mutableListOf(0)), materializeOnDownload = materializeOnDownload)
        val config =
            TestFixtures.mockWorkspaceConfig(
                projectRoot = workdir.parent,
                workdir = workdir,
                artifacts = workdir.parent.resolve("artifacts"),
                env = mapOf("HMR_WORK_DIR" to workdir.toString(), "WS_TOKEN" to workspaceCredential),
                secretEnvNames = setOf("WS_TOKEN"),
            )
        val context =
            TestFixtures.mockExecutionContext(
                workspace = TestFixtures.mockWorkspace(config),
                stdOut = workdir.parent.resolve("cmd_0.out"),
                stdErr = workdir.parent.resolve("cmd_0.err"),
            )
        val runner =
            FakeRunner(
                session,
                runnerEnv = mapOf("RUNNER_TOKEN" to runnerCredential),
                sysEnvBackedEnvNames = setOf("RUNNER_TOKEN"),
            )
        return assertThrows<homer.app.exceptions.CommandExecutionException> {
            RunnerCmdExecutor(
                runners = RunnerRegistry(listOf(runner)).also { it.start(scope) },
                activeSessions = ActiveSessionsRegistry(),
                fileOperations = TestFixtures.mockFileOperations(),
            ).execute(command, context, TestFixtures.mockSpan())
        }.message!!
    }

    @Test
    fun `the step's capped timeout and interrupt grace reach the target shell`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(0))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        // A stop step runs under the run's hard deadline and always under a grace, so the
        // step's own `timeout` must not win here. See ADR-0108.
        val stopContext = context(workdir).copy(timeoutOverrideSeconds = 5, interruptGrace = 30.seconds)

        executor(session, backgroundScope).execute(command(), stopContext, TestFixtures.mockSpan())

        assertEquals(5.seconds, shell.lastTimeout, "the capped override must reach the shell, not the declared timeout")
        assertEquals(30.seconds, shell.lastInterruptGrace)
    }

    @Test
    fun `happy path runs phases in order and always cleans`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(0, 0))
        val session = FakeSession(shell, overrides = mapOf("HMR_WORK_DIR" to "/remote/w"))
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val result =
            executor(session, backgroundScope).execute(
                command(check = listOf("which cargo"), syncToRemote = listOf("src/"), syncFromRemote = listOf("out.bin")),
                context(workdir),
                TestFixtures.mockSpan(),
            )
        assertEquals(0, result.exitCode)
        assertEquals(
            listOf("createWorkspace", "upload:workdir/src/", "download:workdir/out.bin:mode=OVERWRITE", "cleanWorkspace", "close"),
            session.calls,
        )
        // check ran via `sh -c`, execute via `sh -s -` with the script on stdin
        assertEquals(listOf("sh", "-c", "which cargo") to null, shell.invocations[0])
        assertEquals(listOf("sh", "-s", "-") to "echo hi", shell.invocations[1])
        // target env = workspace env + session env + overrides, as a copy
        assertEquals("/remote/w", shell.lastEnv["HMR_WORK_DIR"])
        assertEquals("s1", shell.lastEnv["SESSION_VAR"])
        assertNull(shell.lastInterruptGrace)
        assertNull(shell.lastStdOutFilter)
    }

    @Test
    fun `a step targeting an external domain claims it by alias and runs there with the domain env and no host layer`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val queue = RunnerClaimQueue(maxPending = 10)
        val domain =
            ExternalRunnerDomain("workers", RunnerConfig.External(token = "t", env = mapOf("DOMAIN_VAR" to "from-domain")), queue)
        val instance = domain.register(RegisterInstanceRequest(name = "i1"))
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val config =
            TestFixtures.mockWorkspaceConfig(
                projectRoot = workdir.parent,
                workdir = workdir,
                artifacts = workdir.parent.resolve("artifacts"),
                env = mapOf("HMR_WORK_DIR" to workdir.toString(), "PATH" to "/homer/host/bin"),
                parentEnvLayerNames = setOf("PATH"),
            )
        val context =
            TestFixtures.mockExecutionContext(
                workspace = TestFixtures.mockWorkspace(config),
                stdOut = workdir.parent.resolve("cmd_0.out"),
                stdErr = workdir.parent.resolve("cmd_0.err"),
            )
        val claimedFilter = CompletableDeferred<RunnerFilter>()
        val cmdOp = CompletableDeferred<RunnerOp.Cmd>()
        // A scripted instance: claims through the real queue and answers each op the session sends.
        val instanceJob =
            launch {
                val request = queue.take(instance)
                claimedFilter.complete(request.filter)
                val session = domain.openSession(instance, request.params)
                check(request.complete(session))
                while (true) {
                    when (val op = session.mailbox.next(10.seconds) ?: continue) {
                        is RunnerOp.CreateWorkspace -> {
                            session.mailbox.complete(OpResult(op.opId, root = "/remote/root"))
                        }

                        is RunnerOp.Cmd -> {
                            cmdOp.complete(op)
                            session.sink(op.opId)!!.append("stdout", 0, "hi\n".toByteArray())
                            session.mailbox.complete(OpResult(op.opId, exitCode = 0, stdoutChunks = 1, stderrChunks = 0))
                        }

                        is RunnerOp.CleanWorkspace -> {
                            session.mailbox.complete(OpResult(op.opId))
                        }

                        is RunnerOp.Close -> {
                            break
                        }

                        else -> {
                            error("unexpected op $op")
                        }
                    }
                }
            }

        val result =
            RunnerCmdExecutor(
                runners = RunnerRegistry(emptyList(), externalDomains = listOf(domain), queue = queue),
                activeSessions = ActiveSessionsRegistry(),
                fileOperations = TestFixtures.mockFileOperations(),
            ).execute(Command.RunnerCmd(runner = "workers", execute = "echo hi"), context, TestFixtures.mockSpan())
        instanceJob.join()

        assertEquals(0, result.exitCode)
        assertEquals(RunnerFilter.Alias("workers"), claimedFilter.await())
        val op = cmdOp.await()
        assertEquals(listOf("sh", "-s", "-"), op.argv)
        assertEquals("echo hi", op.stdin)
        assertEquals("from-domain", op.env["DOMAIN_VAR"], "the domain env reaches the step")
        assertFalse("PATH" in op.env, "the host allowlist layer never reaches a remote target")
        assertEquals("/remote/root/workdir", op.env["HMR_WORK_DIR"])
        assertEquals("hi\n", Files.readString(context.stdOut))
        assertEquals(0, instance.inUse, "the session is closed after the step")
    }

    @Test
    fun `failing check returns its exit code and skips sync and execute`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(3))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val result =
            executor(session, backgroundScope).execute(
                command(check = listOf("which cargo"), syncToRemote = listOf("src/"), syncFromRemote = listOf("out.bin")),
                context(workdir),
                TestFixtures.mockSpan(),
            )
        assertEquals(3, result.exitCode)
        assertEquals(1, shell.invocations.size) // execute never ran
        assertEquals(listOf("createWorkspace", "cleanWorkspace", "close"), session.calls)
    }

    @Test
    fun `extraUploads are uploaded before syncToRemote`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(0))
        val session =
            FakeSession(
                shell,
                extraUploads = listOf(ExtraUploadSpec("/app/scripts", ".homer/scripts")),
            )
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        executor(session, backgroundScope).execute(
            command(syncToRemote = listOf("in.txt")),
            context(workdir),
            TestFixtures.mockSpan(),
        )
        val extraIdx = session.calls.indexOf("upload:.homer/scripts")
        val syncIdx = session.calls.indexOf("upload:workdir/in.txt")
        assertTrue(extraIdx in 0 until syncIdx)
    }

    @Test
    fun `a symlinked extraUploads source is resolved so the tar pack does not refuse it`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val realScripts = tmp.resolve("real-scripts").also { Files.createDirectories(it) }
        Files.writeString(realScripts.resolve("tool.sh"), "echo tool")
        val scriptsLink = Files.createSymbolicLink(tmp.resolve("scripts-link"), realScripts)
        val shell = FakeShell(mutableListOf(0))
        val session =
            FakeSession(
                shell,
                extraUploads = listOf(ExtraUploadSpec(scriptsLink.toString(), ".homer/scripts")),
                packOnUpload = true,
            )
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }

        val result = executor(session, backgroundScope).execute(command(), context(workdir), TestFixtures.mockSpan())

        assertEquals(0, result.exitCode)
        assertTrue("upload:.homer/scripts" in session.calls)
    }

    @Test
    fun `extraUploads are uploaded even when a check fails`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(3))
        val session =
            FakeSession(
                shell,
                extraUploads = listOf(ExtraUploadSpec("/app/scripts", ".homer/scripts")),
            )
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val result =
            executor(session, backgroundScope).execute(
                command(check = listOf("which cargo")),
                context(workdir),
                TestFixtures.mockSpan(),
            )
        assertEquals(3, result.exitCode)
        assertTrue("upload:.homer/scripts" in session.calls)
    }

    @Test
    fun `non-zero execute skips syncFromRemote but still cleans`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(1))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val result =
            executor(session, backgroundScope).execute(
                command(syncFromRemote = listOf("out.bin")),
                context(workdir),
                TestFixtures.mockSpan(),
            )
        assertEquals(1, result.exitCode)
        assertEquals(listOf("createWorkspace", "cleanWorkspace", "close"), session.calls)
    }

    @Test
    fun `finishExitCode counts as success for syncFromRemote`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(7))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        executor(session, backgroundScope).execute(
            command(syncFromRemote = listOf("out.bin"), finishExitCode = 7),
            context(workdir),
            TestFixtures.mockSpan(),
        )
        assertTrue(session.calls.contains("download:workdir/out.bin:mode=OVERWRITE"))
    }

    @Test
    fun `missing syncFromRemote path after download fails the command but cleanup still runs`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(0))
        val session = FakeSession(shell, materializeOnDownload = false)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        assertThrows<homer.app.exceptions.CommandExecutionException> {
            executor(session, backgroundScope).execute(
                command(syncFromRemote = listOf("out.bin")),
                context(workdir),
                TestFixtures.mockSpan(),
            )
        }
        assertEquals(listOf("createWorkspace", "download:workdir/out.bin:mode=OVERWRITE", "cleanWorkspace", "close"), session.calls)
    }

    @Test
    fun `syncToRemote through a workspace symlink that escapes is rejected before upload`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(0))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val outside = tmp.resolve("outside").also { Files.createDirectories(it) }
        // An earlier command left a symlink inside the workspace pointing at host files.
        Files.createSymbolicLink(workdir.resolve("escape"), outside)

        assertThrows<homer.app.exceptions.CommandExecutionException> {
            executor(session, backgroundScope).execute(
                command(syncToRemote = listOf("escape/secret")),
                context(workdir),
                TestFixtures.mockSpan(),
            )
        }
        // The escaping upload never happened; cleanup still ran.
        assertTrue(session.calls.none { it.startsWith("upload:") })
        assertEquals(listOf("createWorkspace", "cleanWorkspace", "close"), session.calls)
    }

    @Test
    fun `syncFromRemote through a workspace symlink that escapes is rejected before download`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(0))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val outside = tmp.resolve("outside").also { Files.createDirectories(it) }
        Files.createSymbolicLink(workdir.resolve("escape"), outside)

        assertThrows<homer.app.exceptions.CommandExecutionException> {
            executor(session, backgroundScope).execute(
                command(syncFromRemote = listOf("escape/target")),
                context(workdir),
                TestFixtures.mockSpan(),
            )
        }
        // The escaping download never happened; execute ran, cleanup still ran.
        assertTrue(session.calls.none { it.startsWith("download:") })
    }

    @Test
    fun `a rejected sync path fails the step without quoting either credential (CWE-532)`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        Files.createSymbolicLink(workdir.resolve("escape"), tmp.resolve("outside").also { Files.createDirectories(it) })

        val message =
            screenedFailureMessage(
                backgroundScope,
                workdir,
                commandQuotingCredentials(syncToRemote = listOf("escape/secret")),
            )

        assertTrue("resolves outside the workspace" in message, "expected the containment refusal, got: $message")
        assertTrue(SecretRedactor.REDACTED in message, "the quoted command must be screened, got: $message")
        assertFalse(message.contains(workspaceCredential), "the workspace credential must not survive: $message")
        assertFalse(message.contains(runnerCredential), "the runner credential must not survive: $message")
    }

    @Test
    fun `a missing syncFromRemote path fails the step without quoting either credential (CWE-532)`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }

        val message =
            screenedFailureMessage(
                backgroundScope,
                workdir,
                commandQuotingCredentials(syncFromRemote = listOf("out.bin")),
                materializeOnDownload = false,
            )

        assertTrue("path not found on target" in message, "expected the missing-path refusal, got: $message")
        assertTrue(SecretRedactor.REDACTED in message, "the quoted command must be screened, got: $message")
        assertFalse(message.contains(workspaceCredential), "the workspace credential must not survive: $message")
        assertFalse(message.contains(runnerCredential), "the runner credential must not survive: $message")
    }

    @Test
    fun `target env overrides are never merged into the workspace env`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(0))
        val session = FakeSession(shell, overrides = mapOf("HMR_WORK_DIR" to "/remote/w"))
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val ctx = context(workdir)
        executor(session, backgroundScope).execute(command(), ctx, TestFixtures.mockSpan())
        verify(exactly = 0) { ctx.workspace.appendToEnv(any()) }
    }

    @Test
    fun `non-empty runnerEnv is layered into the target command env`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(0))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val runner = FakeRunner(session, runnerEnv = mapOf("MY_RUNNER_VAR" to "from-runner"))
        RunnerCmdExecutor(
            runners = RunnerRegistry(listOf(runner)).also { it.start(backgroundScope) },
            activeSessions = ActiveSessionsRegistry(),
            fileOperations = TestFixtures.mockFileOperations(),
        ).execute(command(), context(workdir), TestFixtures.mockSpan())
        assertEquals("from-runner", shell.lastEnv["MY_RUNNER_VAR"])
    }

    @Test
    fun `target runner @SYSENV-backed secrets are redacted from output telemetry span (CWE-200)`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(0))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val runner =
            FakeRunner(
                session,
                runnerEnv = mapOf("RUNNER_TOKEN" to "secret-credential"),
                sysEnvBackedEnvNames = setOf("RUNNER_TOKEN"),
            )
        val fileOps =
            mockk<FileOperations>(relaxed = true) {
                every { fileSize(any()) } returns 100L
                every { readTextBounded(any(), any()) } returns "output contains secret-credential here"
            }
        val span = TestFixtures.mockSpan()
        val capturedOutput = slot<String>()
        every { span.setAttribute("output.value", capture(capturedOutput)) } returns span
        RunnerCmdExecutor(
            runners = RunnerRegistry(listOf(runner)).also { it.start(backgroundScope) },
            activeSessions = ActiveSessionsRegistry(),
            fileOperations = fileOps,
        ).execute(command(), context(workdir), span)
        assertFalse(capturedOutput.captured.contains("secret-credential"), "target runner secret must not appear in telemetry span")
        assertTrue(capturedOutput.captured.contains(SecretRedactor.REDACTED))
    }

    @Test
    fun `workspace and runner credentials sharing a name are both redacted (CWE-200)`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(0))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        // Same name declared by both sides: the runner's value wins, but the workspace credential is a distinct
        // @SYSENV:-backed secret and must not lose its redaction needle in the merge.
        val runner =
            FakeRunner(
                session,
                runnerEnv = mapOf("REPO_TOKEN" to "runner-credential"),
                sysEnvBackedEnvNames = setOf("REPO_TOKEN"),
            )
        val config =
            TestFixtures.mockWorkspaceConfig(
                projectRoot = workdir.parent,
                workdir = workdir,
                artifacts = workdir.parent.resolve("artifacts"),
                env = mapOf("REPO_TOKEN" to "workspace-credential"),
                secretEnvNames = setOf("REPO_TOKEN"),
            )
        val fileOps =
            mockk<FileOperations>(relaxed = true) {
                every { fileSize(any()) } returns 100L
                every { readTextBounded(any(), any()) } returns "workspace-credential runner-credential"
            }
        val span = TestFixtures.mockSpan()
        val capturedOutput = slot<String>()
        every { span.setAttribute("output.value", capture(capturedOutput)) } returns span
        RunnerCmdExecutor(
            runners = RunnerRegistry(listOf(runner)).also { it.start(backgroundScope) },
            activeSessions = ActiveSessionsRegistry(),
            fileOperations = fileOps,
        ).execute(
            command(),
            TestFixtures.mockExecutionContext(
                workspace = TestFixtures.mockWorkspace(config),
                stdOut = workdir.parent.resolve("cmd_0.out"),
                stdErr = workdir.parent.resolve("cmd_0.err"),
            ),
            span,
        )
        assertFalse(capturedOutput.captured.contains("workspace-credential"), "workspace credential must not appear in telemetry span")
        assertFalse(capturedOutput.captured.contains("runner-credential"), "runner credential must not appear in telemetry span")
        assertTrue(capturedOutput.captured.contains(SecretRedactor.REDACTED))
    }

    @Test
    fun `remote runnerCmd target receives no host-layer env keys a remote run would not get (CWE-200)`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        // A runnerCmd target inherits the requesting run's env, including the parentEnvAllowlist host layer; a remote
        // target must be stripped of exactly those host values, never an operator re-set one (ADR-0065).
        val shell = FakeShell(mutableListOf(0))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val runner =
            FakeRunner(
                session,
                runnerEnv = mapOf("MY_RUNNER_VAR" to "from-runner"),
                isRemote = true,
            )
        val config =
            TestFixtures.mockWorkspaceConfig(
                projectRoot = workdir.parent,
                workdir = workdir,
                artifacts = workdir.parent.resolve("artifacts"),
                env =
                    mapOf(
                        "HOME" to "/home/homer",
                        "PATH" to "/usr/bin",
                        "MY_AGENT_VAR" to "from-agent",
                        "HMR_WORK_DIR" to workdir.toString(),
                    ),
                parentEnvLayerNames = setOf("HOME", "PATH"),
            )
        RunnerCmdExecutor(
            runners = RunnerRegistry(listOf(runner)).also { it.start(backgroundScope) },
            activeSessions = ActiveSessionsRegistry(),
            fileOperations = TestFixtures.mockFileOperations(),
        ).execute(
            command(),
            TestFixtures.mockExecutionContext(
                workspace = TestFixtures.mockWorkspace(config),
                stdOut = workdir.parent.resolve("cmd_0.out"),
                stdErr = workdir.parent.resolve("cmd_0.err"),
            ),
            TestFixtures.mockSpan(),
        )
        assertFalse("HOME" in shell.lastEnv, "host HOME must not reach a remote runnerCmd target")
        assertFalse("PATH" in shell.lastEnv, "host PATH must not reach a remote runnerCmd target")
        // Agent/global values and the target runner's own env survive.
        assertEquals("from-agent", shell.lastEnv["MY_AGENT_VAR"])
        assertEquals("from-runner", shell.lastEnv["MY_RUNNER_VAR"])
    }

    @Test
    fun `local runnerCmd target keeps the host-layer env keys`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        // Parity: a local target runs on Homer's own host, where the allowlisted values are correct;
        // stripping them would break local-runnerCmd agents.
        val shell = FakeShell(mutableListOf(0))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val config =
            TestFixtures.mockWorkspaceConfig(
                projectRoot = workdir.parent,
                workdir = workdir,
                artifacts = workdir.parent.resolve("artifacts"),
                env = mapOf("HOME" to "/home/homer", "HMR_WORK_DIR" to workdir.toString()),
                parentEnvLayerNames = setOf("HOME"),
            )
        RunnerCmdExecutor(
            runners = RunnerRegistry(listOf(FakeRunner(session))).also { it.start(backgroundScope) },
            activeSessions = ActiveSessionsRegistry(),
            fileOperations = TestFixtures.mockFileOperations(),
        ).execute(
            command(),
            TestFixtures.mockExecutionContext(
                workspace = TestFixtures.mockWorkspace(config),
                stdOut = workdir.parent.resolve("cmd_0.out"),
                stdErr = workdir.parent.resolve("cmd_0.err"),
            ),
            TestFixtures.mockSpan(),
        )
        assertEquals("/home/homer", shell.lastEnv["HOME"])
    }

    // ========== Active-session bookkeeping (ADR-0033) ==========

    @Test
    fun `the target session is registered while the command runs and released after success`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val activeSessions = ActiveSessionsRegistry()
        val sizesWhileRunning = mutableListOf<Int>()
        val shell = FakeShell(mutableListOf(0), onCmd = { sizesWhileRunning += activeSessions.size() })
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }

        executor(session, backgroundScope, activeSessions).execute(command(), context(workdir), TestFixtures.mockSpan())

        assertEquals(listOf(1), sizesWhileRunning, "the session must be registered before the target command runs")
        assertEquals(0, activeSessions.size(), "the session must be released when the step ends")
    }

    @Test
    fun `the target session is released after a failing check`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val activeSessions = ActiveSessionsRegistry()
        val shell = FakeShell(mutableListOf(3))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }

        val result =
            executor(session, backgroundScope, activeSessions).execute(
                command(check = listOf("which cargo")),
                context(workdir),
                TestFixtures.mockSpan(),
            )

        assertEquals(3, result.exitCode)
        assertEquals(0, activeSessions.size())
    }

    @Test
    fun `the target session is released when the step throws`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val activeSessions = ActiveSessionsRegistry()
        val shell = FakeShell(mutableListOf(0))
        val session = FakeSession(shell, materializeOnDownload = false)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }

        assertThrows<homer.app.exceptions.CommandExecutionException> {
            executor(session, backgroundScope, activeSessions).execute(
                command(syncFromRemote = listOf("out.bin")),
                context(workdir),
                TestFixtures.mockSpan(),
            )
        }

        assertEquals(0, activeSessions.size())
    }

    @Test
    fun `the target session is released when the step is cancelled`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val activeSessions = ActiveSessionsRegistry()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val shell =
            FakeShell(
                mutableListOf(0),
                onCmd = {
                    started.complete(Unit)
                    gate.await()
                },
            )
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }

        val job =
            launch {
                executor(session, backgroundScope, activeSessions).execute(command(), context(workdir), TestFixtures.mockSpan())
            }
        // Bounded wait, and the job is cancelled even when the assertion fails, so a mutant that
        // never reaches the target command cannot leave the test waiting out its dispatch timeout.
        try {
            withTimeout(10.seconds) { started.await() }
            assertEquals(1, activeSessions.size())
        } finally {
            job.cancelAndJoin()
        }

        assertEquals(0, activeSessions.size())
    }

    @Test
    fun `a lost exec channel on the target shell lands on the step's span`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(0))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val span = TestFixtures.mockSpan()
        val event = slot<Attributes>()

        executor(session, backgroundScope).execute(command(), context(workdir), span)
        // The runner reports the loss through the sink the executor handed its shell call (ADR-0103).
        val output = shell.outputs.single()
        output.execLoss.record(ExecLoss(kind = "no_status_close", closeCode = 1006))

        verify { span.addEvent(SpanAttributes.EXEC_LOSS_EVENT, capture(event)) }
        assertEquals("no_status_close", event.captured.get(AttributeKey.stringKey(SpanAttributes.EXEC_LOSS_KIND)))
    }

    @Test
    fun `a lost exec channel in a check lands on the step's span`(
        @org.junit.jupiter.api.io.TempDir tmp: Path,
    ) = runTest {
        val shell = FakeShell(mutableListOf(0, 0))
        val session = FakeSession(shell)
        val workdir = tmp.resolve("workdir").also { Files.createDirectories(it) }
        val span = TestFixtures.mockSpan()
        val event = slot<Attributes>()

        executor(session, backgroundScope).execute(command(check = listOf("which cargo")), context(workdir), span)
        val checkOutput = shell.outputs.first()
        checkOutput.execLoss.record(ExecLoss(kind = "failure_status_no_exit"))

        verify { span.addEvent(SpanAttributes.EXEC_LOSS_EVENT, capture(event)) }
        assertEquals("failure_status_no_exit", event.captured.get(AttributeKey.stringKey(SpanAttributes.EXEC_LOSS_KIND)))
    }
}
