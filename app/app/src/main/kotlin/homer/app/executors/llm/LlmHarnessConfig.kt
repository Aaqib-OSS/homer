package homer.app.executors.llm

/**
 * The LLM harness tuning values the operator configures, bundled so the executors take one parameter
 * object instead of loose values (root CLAUDE.md section 2).
 */
data class LlmHarnessConfig(
    /** Pins the Claude CLI version the `claude` harness accepts; null accepts any. */
    val requireClaudeCodeVersion: String? = null,
    /** Claude system-message subtypes dropped from stdout before translation (ADR-0063). */
    val claudeDropSystemSubtypes: Set<String> = emptySet(),
)
