package homer.app.di

import homer.app.executors.QuestionExpiry
import homer.app.executors.QuestionRegistration
import homer.app.executors.RunInputBytes
import homer.app.executors.RunKiller
import homer.app.executors.RunMessageExpiry
import homer.app.executors.RunRecords
import homer.app.executors.RunWorkRecords
import homer.app.executors.StepRecords
import homer.app.executors.SubRunStarter
import homer.app.executors.llm.CostRecorder
import homer.app.executors.llm.LlmStepTelemetry
import homer.app.models.AppConfig
import homer.app.models.MaintenanceConfig
import homer.app.models.McpServerConfig
import homer.app.models.QuestionsConfig
import homer.app.models.RunMessagesConfig
import homer.app.models.SessionSpendConfig
import homer.app.runners.ConfiguredRunners
import homer.app.runners.RunnerLookup
import homer.app.runners.kubernetes.ActiveRunIds
import homer.app.runners.queue.RegisteredRunner
import homer.app.services.QuestionWaitPolicy
import homer.app.services.persistence.ProcessRecordReads
import org.junit.jupiter.api.Test
import org.koin.core.annotation.KoinExperimentalAPI
import org.koin.core.annotation.KoinInternalApi
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.koin.test.verify.verify
import java.nio.file.Path
import java.time.Clock
import kotlin.test.assertEquals

/**
 * The graph the boot installs, checked as one graph: `verify()` fails on a constructor parameter no definition
 * provides, and [EXPECTED_TYPES] pins each module of [bootModules] (declared once in `di/BootModules.kt`)
 * so a definition dropped, registered twice or moved between modules fails.
 */
class KoinGraphTest {
    @OptIn(KoinInternalApi::class, KoinExperimentalAPI::class)
    @Test
    fun `every definition of the boot's graph resolves, exactly once`() {
        val modules = bootModules

        module { includes(bootModules) }
            .verify(extraTypes = EXTRA_TYPES)
            .verify()

        assertEquals(
            EXPECTED_TYPES.map { it.sorted() },
            modules.map { it.registeredTypes().sorted() },
        )
        assertEquals(
            listOf(named("applicationScope")),
            modules.flatMap { it.definitions() }.mapNotNull { it.qualifier },
        )
    }

    private companion object {
        /**
         * Types a constructor names that no definition provides, so `verify()` cannot see them resolved. Each entry
         * claims the type cannot come from the graph: `AppConfig`, a value built inline, or a port whose concrete
         * service is passed through `get<ConcreteService>()`; never a way to silence a missing binding.
         */
        val EXTRA_TYPES =
            listOf(
                AppConfig::class,
                Boolean::class,
                Map::class,
                Path::class,
                Clock::class,
                Function0::class,
                Function1::class,
                // Config sections read out of `AppConfig` and passed inline.
                MaintenanceConfig::class,
                McpServerConfig::class,
                QuestionsConfig::class,
                // The question tools' ask-and-wait timing, built inline from `server.questions`.
                QuestionWaitPolicy::class,
                RunMessagesConfig::class,
                SessionSpendConfig::class,
                CostRecorder::class,
                LlmStepTelemetry::class,
                // Ports implemented by a service registered under its own type: `ProcessManager` (run, question,
                // message, input-byte, kill and step records), `RunnerRegistry` (runners, runner lookup), `AgentSubRunStarter`.
                ActiveRunIds::class,
                ConfiguredRunners::class,
                ProcessRecordReads::class,
                QuestionExpiry::class,
                QuestionRegistration::class,
                RegisteredRunner::class,
                RunInputBytes::class,
                RunKiller::class,
                RunMessageExpiry::class,
                RunnerLookup::class,
                RunRecords::class,
                RunWorkRecords::class,
                StepRecords::class,
                SubRunStarter::class,
            )

        /**
         * Every definition of each boot module by primary type, one list per module of [bootModules] in order.
         * Adding a binding means adding it here; a dropped, duplicated or wrong-module definition fails.
         */
        val EXPECTED_TYPES =
            listOf(
                // appModule
                listOf(
                    "Logger",
                    "ExecutionConfig",
                    "DefaultTextCompiler",
                    "FileOperations",
                    "ProcessEventBroadcaster",
                    "InputSchemaValidator",
                    "PasswordVerifier",
                    "OidcAuthorityDirectory",
                    "Authorizer",
                    "ActiveSessionsRegistry",
                    "RunnerStateSink",
                ),
                // persistenceModule
                listOf(
                    "DatabaseService",
                    "ProcessJobRegistry",
                    "ProcessRepository",
                    "QuestionsRepository",
                    "RunMessagesRepository",
                    "DispatchRepository",
                    "ContinuationRepository",
                    "ResultTokenRepository",
                    "OidcAuthorityRepository",
                    "CostRepository",
                    "ServerMetaRepository",
                ),
                // telemetryModule
                listOf(
                    "TelemetryService",
                    "LangfuseClient",
                    "LlmTelemetryService",
                    "LlmCostResolver",
                    "CostMeter",
                    "CooldownGate",
                ),
                // executionModule
                listOf(
                    "WorkspaceConfigFactory",
                    "WorkspaceEnvConfig",
                    "LockManager",
                    "ParallelRunsManager",
                    "SweepStatus",
                    "KubernetesRunnerStartupSweep",
                    "RunnerRegistry",
                    "ProcessDeps",
                    "ProcessFactory",
                    "AgentRunStarter",
                    "RunPreflight",
                    "StartAdmission",
                    "CoroutineScope",
                    "ProcessExecutor",
                    "RunInputCap",
                    "ProcessTerminalCleanup",
                    "RunAgentExecutor",
                    "LangGraphExecutor",
                    "RunnerCmdExecutor",
                    "CommandExecutorFactory",
                    "LlmCommandExecutors",
                    "LlmHarnessConfig",
                ),
                // servicesModule
                listOf(
                    "AgentsService",
                    "AgentInputResolver",
                    "AgentFilesService",
                    "GraphInspectRunner",
                    "LangGraphInspectService",
                    "GraphStateRunner",
                    "LangGraphRunStatusService",
                    "MaintenanceModeService",
                    "InterruptedRunReconciler",
                    "StartupReconciliation",
                    "McpRunOutcome",
                    "McpRunTools",
                    "McpAgentTools",
                    "McpToolFactory",
                    "QuestionsService",
                    "RunMessagesService",
                    "DispatchTuning",
                    "ContinuationTuning",
                    "DispatchTargetGate",
                    "DerivedRunStarter",
                    "DispatchRecordService",
                    "DispatchGroupService",
                    "DispatchService",
                    "DispatchSweepService",
                    "ContinuationRegistrationGate",
                    "ContinuationResultReader",
                    "ContinuationFireService",
                    "ContinuationService",
                    "ContinuationStartService",
                    "ResultTokenService",
                    "ContinuationSweepService",
                    "QuestionsWorkspaceSetup",
                    "QuestionsMcpToolFactory",
                    "LogTailService",
                    "LlmEventStreamService",
                    "ArtifactService",
                    "CronSchedulerService",
                    "WorkspacePurgeService",
                ),
                // processModule
                listOf(
                    "ProcessManager",
                ),
                // hookModule
                listOf(
                    "HookRepository",
                    "HookFireService",
                    "HookService",
                ),
            )
    }
}

/** One entry per definition, whatever a definition binds its type under. */
@OptIn(KoinInternalApi::class)
private fun Module.definitions() = mappings.values.distinct().map { it.beanDefinition }

@OptIn(KoinInternalApi::class)
private fun Module.registeredTypes() = definitions().mapNotNull { it.primaryType.simpleName }
