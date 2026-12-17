package homer.app.di

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.executors.LockManager
import homer.app.services.ProcessManager
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.slf4j.LoggerFactory
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger

class ExecutionWiringTest {
    @Test
    fun `the graph's lock manager logs under the pre-inline category the app-log filters keep`() =
        runTest {
            // The binding names the category for the class the inlining removed on purpose; this pins it,
            // so a rename cannot silently drop what operators filter `app.log` by.
            val category = "homer.app.executors.DefaultLockManager"
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            val logbackLogger = LoggerFactory.getLogger(category) as LogbackLogger
            logbackLogger.addAppender(appender)

            val app =
                koinApplication {
                    modules(appModule, executionModule, module { single { mockk<ProcessManager>(relaxed = true) } })
                }
            try {
                app.koin.get<LockManager>().releaseLock("ghost-lock", 1)

                assertTrue(appender.list.any { it.level == Level.WARN && it.loggerName == category })
            } finally {
                app.close()
                logbackLogger.detachAppender(appender)
            }
        }
}
