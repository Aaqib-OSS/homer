package homer.app.di

import homer.app.models.AppConfig
import homer.app.services.HookFireService
import homer.app.services.HookService
import homer.app.services.persistence.HookRepository
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module

/**
 * The agent-level status-hook layer (ADR-0107): the durable row queue, the fire and the service that
 * hands it the rows a committed transition recorded. Beside [appModule] in a subject file of its own.
 */
internal val hookModule =
    module {
        single { HookRepository(db = get()) }

        single {
            HookFireService(
                repository = get(),
                derivedRunStarter = get(),
                processManager = get(),
                logger = get { parametersOf("homer.app.services.HookFireService") },
                config = get<AppConfig>().server.hooks,
            )
        }

        single {
            HookService(
                repository = get(),
                fires = get(),
                agents = get(),
                logger = get { parametersOf("homer.app.services.HookService") },
                config = get<AppConfig>().server.hooks,
            )
        }
    }
