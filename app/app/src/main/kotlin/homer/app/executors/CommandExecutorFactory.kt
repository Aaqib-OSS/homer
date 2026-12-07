package homer.app.executors

import homer.app.executors.llm.LlmCommandExecutors
import homer.app.infra.FileOperations
import homer.app.models.Command

/**
 * Factory for creating appropriate command executors
 */
class CommandExecutorFactory(
    internal val fileOperations: FileOperations,
    private val llmExecutors: LlmCommandExecutors,
    private val runAgentExecutor: CommandExecutor<Command.RunAgent>,
    private val langGraphExecutor: CommandExecutor<Command.LangGraph>,
    private val runnerCmdExecutor: CommandExecutor<Command.RunnerCmd>,
) {
    private val cmdExecutor = CmdExecutor(fileOperations)
    private val scriptExecutor = ScriptExecutor(fileOperations)

    /**
     * Get executor for a specific command type
     */
    fun <T : Command> getExecutor(command: T): CommandExecutor<T> {
        val executor =
            when (command) {
                is Command.Cmd -> cmdExecutor
                is Command.Script -> scriptExecutor
                is Command.RunAgent -> runAgentExecutor
                is Command.LangGraph -> langGraphExecutor
                is Command.RunnerCmd -> runnerCmdExecutor
                is Command.LlmCommand -> llmExecutors.executor(command)
            }
        @Suppress("UNCHECKED_CAST") // the `when` above picks the executor for this command subtype
        return executor as CommandExecutor<T>
    }
}
