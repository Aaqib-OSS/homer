package homer.app.di

import homer.app.infra.DefaultTextCompiler
import homer.app.models.AppConfig
import homer.app.services.HookService
import homer.app.services.ProcessManager
import homer.app.services.ProcessManagerConfig
import homer.app.services.ProcessTransitionEffects
import homer.app.services.QuestionsService
import homer.app.services.persistence.HookRecording
import homer.app.services.persistence.RecordedHooks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.core.parameter.parametersOf
import org.koin.core.qualifier.named
import org.koin.dsl.module
import kotlin.io.path.Path

/**
 * The run-lifecycle core's Koin definition, in a subject file of its own.
 * The hook rows it records are fired by [HookService], whose own definition is in `HookWiring`.
 */
internal val processModule =
    module {
        single {
            val config = get<AppConfig>()
            val questionsService = get<QuestionsService>()
            ProcessManager(
                repository = get(),
                jobRegistry = get(),
                logger = get { parametersOf("homer.app.services.ProcessManager") },
                broadcaster = get(),
                config =
                    ProcessManagerConfig(
                        maxProcesses = config.server.maxProcesses,
                        workspaceRoot = Path(get<DefaultTextCompiler>().replaceArguments(config.workspaceRootPath, config.globalEnv)),
                    ),
                // The hook catalog and the application scope are resolved at call time to break the cycle
                // ProcessManager → HookService → AgentRunStarter → ProcessExecutor → ProcessManager. See ADR-0107.
                effects =
                    object : ProcessTransitionEffects {
                        override fun hookRecording(): HookRecording? = get<HookService>().recording()

                        // Fired on the application scope, never awaited on the committing caller's coroutine: a start or kill
                        // response must not wait on the hook chain. See ADR-0107.
                        override suspend fun onHooksRecorded(recorded: RecordedHooks) {
                            get<CoroutineScope>(named("applicationScope")).launch {
                                get<HookService>().onRowsRecorded(recorded)
                            }
                        }

                        // Capacity eviction skips the WorkspacePurgeService path, so the per-process
                        // question registrations are released here.
                        override suspend fun onProcessEvicted(processId: Int) {
                            questionsService.removeForProcess(processId)
                        }
                    },
            )
        }
    }
