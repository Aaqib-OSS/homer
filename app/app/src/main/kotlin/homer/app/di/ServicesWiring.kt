package homer.app.di

import homer.app.auth.oidc.OidcSettingsRef
import homer.app.config.ContinuationTuning
import homer.app.config.DispatchTuning
import homer.app.executors.llm.ClaudeHarness
import homer.app.executors.llm.CodexHarness
import homer.app.executors.llm.OpencodeHarness
import homer.app.infra.AgentInputResolver
import homer.app.infra.DefaultTextCompiler
import homer.app.infra.GraphStateRunner
import homer.app.infra.ProcessGraphStateRunner
import homer.app.infra.QuestionsWorkspaceSetup
import homer.app.models.AppConfig
import homer.app.models.RunnerConfig
import homer.app.runners.RunnerRegistry
import homer.app.runners.local.LocalRunner
import homer.app.services.AgentFilesService
import homer.app.services.AgentLoadConfig
import homer.app.services.AgentsService
import homer.app.services.ArtifactService
import homer.app.services.ContinuationFireService
import homer.app.services.ContinuationRegistrationGate
import homer.app.services.ContinuationResultReader
import homer.app.services.ContinuationService
import homer.app.services.ContinuationStartService
import homer.app.services.ContinuationSweepService
import homer.app.services.CronSchedulerService
import homer.app.services.DispatchRecordService
import homer.app.services.DispatchSweepService
import homer.app.services.GraphInspectRunner
import homer.app.services.InterruptedRunReconciler
import homer.app.services.LangGraphInspectService
import homer.app.services.LangGraphRunStatusService
import homer.app.services.LlmEventStreamService
import homer.app.services.LogTailService
import homer.app.services.MaintenanceModeService
import homer.app.services.MaintenanceModeTuning
import homer.app.services.McpAgentTools
import homer.app.services.McpRunOutcome
import homer.app.services.McpRunTools
import homer.app.services.McpToolFactory
import homer.app.services.ProcessGraphInspectRunner
import homer.app.services.QuestionWaitPolicy
import homer.app.services.QuestionsMcpToolFactory
import homer.app.services.QuestionsService
import homer.app.services.ResultTokenService
import homer.app.services.RunMessagesService
import homer.app.services.StartupReconciliation
import homer.app.services.WorkspacePurgeService
import homer.app.services.persistence.OidcAuthorityRepository
import homer.app.services.persistence.ServerMetaRepository
import org.koin.core.parameter.parametersOf
import org.koin.core.scope.Scope
import org.koin.dsl.module
import kotlin.io.path.Path

/**
 * The Services layer's wiring: agent loading and inspection, the maintenance gate, the questions/messages/
 * dispatch/continuation stack with its sweeps, the MCP factories and the remaining long-running services.
 * Split out of [appModule] so each subject's bindings stay in one file.
 */
internal val servicesModule =
    module {
        single {
            val appConfig = get<AppConfig>()
            AgentsService(
                agentsSearchPath = appConfig.agentsSearchPath,
                logger = get { parametersOf("homer.app.services.AgentsService") },
                config =
                    AgentLoadConfig(
                        maxConfigFileBytes = appConfig.server.maxConfigFileBytes,
                        runnerAliases = setOf(LocalRunner.ALIAS) + appConfig.runners.keys,
                        agentSysEnvNames = appConfig.agentSysEnvNames,
                        runnerTagSets = {
                            val cfg = get<AppConfig>()
                            buildList {
                                if (cfg.server.localRunner.tags
                                        .isNotEmpty()
                                ) {
                                    add(
                                        cfg.server.localRunner.tags
                                            .toSet(),
                                    )
                                }
                                cfg.runners.values.forEach { r ->
                                    when (r) {
                                        is RunnerConfig.Kubernetes -> {
                                            if (r.tags.isNotEmpty()) add(r.tags.toSet())
                                        }

                                        is RunnerConfig.Ssh -> {
                                            if (r.tags.isNotEmpty()) add(r.tags.toSet())
                                        }

                                        is RunnerConfig.External -> {
                                            r.allowedTags?.let { add(it.toSet()) }
                                        }
                                    }
                                }
                                get<RunnerRegistry>().externalDomains.forEach { addAll(it.instanceTagSets()) }
                            }
                        },
                    ),
                broadcaster = get(),
                inputResolver = get(),
            )
        }

        single {
            AgentInputResolver(
                inputSchemaValidator = get(),
            )
        }

        single {
            val appConfig = get<AppConfig>()
            AgentFilesService(
                agentsService = get(),
                logger = get { parametersOf("homer.app.services.AgentFilesService") },
                maxConfigFileBytes = appConfig.server.maxConfigFileBytes,
                fileOperations = get(),
            )
        }

        single<GraphInspectRunner> { ProcessGraphInspectRunner() }

        single { LangGraphInspectService(runner = get()) }

        single<GraphStateRunner> { ProcessGraphStateRunner() }

        single {
            LangGraphRunStatusService(
                fileOperations = get(),
                stateRunner = get(),
                appConfig = get(),
                continuationRepository = get(),
                processManager = get(),
            )
        }

        single {
            val repository = get<ServerMetaRepository>()
            // The persisted flag is read once, blocking, while the service is built — before
            // traffic, after migrate(). See ADR-0020, ADR-0092.
            MaintenanceModeService(
                repository = repository,
                config = get<AppConfig>().server.maintenance,
                initialEnabled = repository.readMaintenanceMode(),
                logger = get { parametersOf("homer.app.services.MaintenanceModeService") },
                // The one shutdown flag: a start during the drain is refused (or admitted from a
                // live parent) instead of parked. See ADR-0102.
                tuning = MaintenanceModeTuning(isDraining = homer.app.isDraining::get),
            )
        }

        single {
            InterruptedRunReconciler(
                processRepository = get(),
                questionsService = get(),
                runMessagesService = get<RunMessagesService>(),
                hookService = get(),
                agentsService = get(),
                logger = get { parametersOf("homer.app.services.InterruptedRunReconciler") },
            )
        }

        single {
            StartupReconciliation(
                interruptedRuns = get(),
                dispatchService = get(),
                continuationService = get(),
                hookService = get(),
            )
        }

        single {
            McpRunOutcome(
                processManager = get(),
                artifactService = get(),
                processEventBroadcaster = get(),
            )
        }

        single {
            McpRunTools(
                processManager = get(),
                artifactService = get(),
                authorizer = get(),
                mcpConfig = get<AppConfig>().server.mcp,
            )
        }

        single {
            McpAgentTools(
                agentsService = get(),
                agentInputResolver = get(),
                agentRunStarter = get(),
                runOutcome = get(),
                mcpConfig = get<AppConfig>().server.mcp,
                logger = get { parametersOf("homer.app.services.McpAgentTools") },
            )
        }

        single {
            McpToolFactory(
                authorizer = get(),
                agentTools = get(),
                runTools = get(),
            )
        }

        single {
            QuestionsService(
                repository = get(),
                logger = get { parametersOf("homer.app.services.QuestionsService") },
                broadcaster = get(),
                config = get<AppConfig>().server.questions,
            )
        }

        single {
            RunMessagesService(
                repository = get(),
                broadcaster = get(),
                config = get<AppConfig>().server.messages,
                logger = get { parametersOf("homer.app.services.RunMessagesService") },
            )
        }

        single {
            DispatchTuning(
                dispatch = get<AppConfig>().server.dispatch,
                questions = get<AppConfig>().server.questions,
            )
        }

        single { ContinuationTuning(dispatch = get<AppConfig>().server.dispatch) }

        single { buildDispatchTargetGate() }

        single { buildDerivedRunStarter() }

        single { buildDispatchRecordService() }

        single { buildDispatchGroupService() }

        single { buildDispatchService() }

        single {
            DispatchSweepService(
                recordService = get<DispatchRecordService>(),
                intervalSec = get<AppConfig>().server.dispatch.sweepIntervalSec,
                logger = get { parametersOf("homer.app.services.DispatchSweepService") },
            )
        }

        single { buildContinuationRegistrationGate() }

        single { buildContinuationResultReader() }

        single { buildContinuationFireService() }

        single {
            ContinuationService(
                repository = get(),
                gate = get(),
                fires = get(),
                processManager = get(),
                logger = get { parametersOf("homer.app.services.ContinuationService") },
                tuning = get(),
            )
        }

        single {
            ContinuationStartService(
                continuations = get(),
                dispatchService = get(),
                processManager = get(),
                logger = get { parametersOf("homer.app.services.ContinuationStartService") },
            )
        }

        single {
            ResultTokenService(
                repository = get(),
                logger = get { parametersOf("homer.app.services.ResultTokenService") },
                config = get<AppConfig>().server.dispatch,
            )
        }

        single {
            val oidcSettings = get<OidcSettingsRef>().value
            ContinuationSweepService(
                continuationService = get(),
                resultTokenService = get(),
                hookService = get(),
                oidcAuthorityPrune =
                    oidcAuthorityPruneCallback(oidcSettings?.sessionMaxAgeMin, get<OidcAuthorityRepository>()),
                intervalSec = get<AppConfig>().server.dispatch.sweepIntervalSec,
                logger = get { parametersOf("homer.app.services.ContinuationSweepService") },
            )
        }

        single {
            QuestionsWorkspaceSetup(mcpEnabled = get<AppConfig>().server.mcp.enabled)
        }

        single {
            QuestionsMcpToolFactory(
                questionsService = get(),
                dispatchRecordService = get(),
                dispatchGroupService = get(),
                runMessagesService = get(),
                logger = get { parametersOf("homer.app.services.QuestionsMcpToolFactory") },
                waitPolicy = QuestionWaitPolicy(get<AppConfig>().server.questions.maxWaitSec),
            )
        }

        single {
            LogTailService(
                processManager = get(),
                logger = get { parametersOf("homer.app.services.LogTailService") },
            )
        }

        single {
            LlmEventStreamService(
                processManager = get(),
                // Translation reads no adapter config, so bare adapters suffice here.
                harnesses = listOf(ClaudeHarness(), CodexHarness(), OpencodeHarness()).associateBy { it.id },
                logger = get { parametersOf("homer.app.services.LlmEventStreamService") },
                pollIntervalMs =
                    get<AppConfig>()
                        .server.claudeStreamPollMs
                        .coerceIn(50, 2000)
                        .toLong(),
            )
        }

        single {
            val appConfig = get<AppConfig>()
            ArtifactService(
                processManager = get(),
                fileOperations = get(),
                logger = get { parametersOf("homer.app.services.ArtifactService") },
                maxArtifactBytes = appConfig.server.maxArtifactBytes,
            )
        }

        single {
            CronSchedulerService(
                agentsService = get(),
                agentRunStarter = get(),
                agentInputResolver = get(),
                maintenanceMode = get(),
                logger = get { parametersOf("homer.app.services.CronSchedulerService") },
            )
        }

        single {
            val config = get<AppConfig>()
            WorkspacePurgeService(
                processManager = get(),
                questionsService = get(),
                workspaceRoot = Path(get<DefaultTextCompiler>().replaceArguments(config.workspaceRootPath, config.globalEnv)),
                maxRetainedArtifactBytes = config.server.maxRetainedArtifactBytes,
                logger = get { parametersOf("homer.app.services.WorkspacePurgeService") },
            )
        }
    }

/** The [ContinuationRegistrationGate] the registration and join paths share (ADR-0023, ADR-0026). */
internal fun Scope.buildContinuationRegistrationGate(): ContinuationRegistrationGate =
    ContinuationRegistrationGate(
        targetGate = get(),
        questionsService = get(),
        agentsService = get(),
        authorizer = get(),
        tuning = get(),
    )

/** The [ContinuationResultReader] turning a watched run's result into a resume payload. ADR-0025. */
internal fun Scope.buildContinuationResultReader(): ContinuationResultReader =
    ContinuationResultReader(
        processManager = get(),
        resultTokenService = get(),
        logger = get { parametersOf("homer.app.services.ContinuationResultReader") },
        fileOperations = get(),
    )

/** The [ContinuationFireService] that claims and fires a due continuation (ADR-0023). */
internal fun Scope.buildContinuationFireService(): ContinuationFireService =
    ContinuationFireService(
        repository = get(),
        derivedRunStarter = get(),
        resultReader = get(),
        processManager = get(),
        logger = get { parametersOf("homer.app.services.ContinuationFireService") },
    )

/**
 * The sweep's OIDC authority prune: deletes rows lapsed past [sessionMaxAgeMin], or does nothing when OIDC is
 * not configured (null). See ADR-0120.
 */
internal fun oidcAuthorityPruneCallback(
    sessionMaxAgeMin: Int?,
    oidcAuthority: OidcAuthorityRepository,
    nowMs: () -> Long = System::currentTimeMillis,
): suspend () -> Int =
    {
        if (sessionMaxAgeMin == null) {
            0
        } else {
            oidcAuthority.deleteConfirmedBefore(nowMs() - sessionMaxAgeMin.toLong() * 60_000L)
        }
    }
