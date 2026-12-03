package homer.app.executors

import homer.app.SpanAttributes
import homer.app.infra.ExecOutput
import homer.app.infra.ExecRequest
import homer.app.infra.FileOperations
import homer.app.models.Command
import homer.app.models.CommandResult
import io.opentelemetry.api.trace.Span
import kotlin.time.Duration.Companion.seconds

/**
 * Executor for Command.Cmd - simple command execution
 */
class CmdExecutor(
    private val fileOperations: FileOperations,
) : CommandExecutor<Command.Cmd> {
    override suspend fun execute(
        command: Command.Cmd,
        context: ExecutionContext,
        span: Span,
    ): CommandResult {
        val redactor = context.secretRedactor()
        span.setAttribute(SpanAttributes.INPUT_VALUE, redactor.redact(command.cmd.joinToString(" ")))

        val result =
            context.shell.cmd(
                ExecRequest(
                    command = command.cmd,
                    timeout = context.timeoutFor(command),
                    env = context.workspace.config.env,
                    interruptGrace = context.interruptGrace,
                ),
                ExecOutput(stdOut = context.stdOut, stdErr = context.stdErr),
            )

        span.setOutputValue(context, fileOperations, redactor)

        return result
    }
}
