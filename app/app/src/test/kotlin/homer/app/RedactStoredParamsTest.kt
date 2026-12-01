package homer.app

import homer.app.fixtures.AgentFixtures
import homer.app.models.Param
import homer.app.services.Dispatch
import homer.app.services.DispatchStatus
import homer.app.services.redactDispatchAnswer
import homer.app.services.redactStoredParams
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Redaction of the parameters stored on a dispatch or continuation row, which hold them until an operator answers or
 * a watched process ends and are returned to anyone who can see the row (ADR-0052). `params` is keyed by paramName,
 * so every case uses `paramName` as the key; `storedSecretParamNames` is the paramName-keyed snapshot (null: pre-v17).
 */
class RedactStoredParamsTest {
    private fun agentWith(vararg inputs: Param) = AgentFixtures.simpleAgent(name = "a").copy(inputs = inputs.toList())

    @Test
    fun `a secret input is masked in the stored params`() {
        val agent = agentWith(Param(paramName = "token", envName = "TOKEN", secret = true))

        assertEquals(
            mapOf("token" to "***", "MR_IID" to "4211"),
            redactStoredParams(mapOf("token" to "tok-secret", "MR_IID" to "4211"), emptySet(), agent, storedSecretParamNames = null),
        )
    }

    @Test
    fun `a secret input is masked even when its paramName differs from its envName`() {
        // The stored key is "token" (paramName), but the secret set is
        // envName-keyed ("AUTH_TOKEN"). Comparing them directly leaves this unredacted.
        val agent = agentWith(Param(paramName = "token", envName = "AUTH_TOKEN", secret = true))

        assertEquals(
            mapOf("token" to "***"),
            redactStoredParams(mapOf("token" to "tok-secret"), emptySet(), agent, storedSecretParamNames = null),
        )
    }

    @Test
    fun `an input flipped to non-secret since registration stays masked`() {
        val agent = agentWith(Param(paramName = "token", envName = "TOKEN", secret = false))

        assertEquals(
            mapOf("token" to "***"),
            redactStoredParams(mapOf("token" to "tok-secret"), setOf("TOKEN"), agent, storedSecretParamNames = null),
        )
    }

    @Test
    fun `marking an input secret after registration masks rows already stored`() {
        val agent = agentWith(Param(paramName = "token", envName = "TOKEN", secret = true))

        assertEquals(
            mapOf("token" to "***"),
            redactStoredParams(mapOf("token" to "tok-secret"), emptySet(), agent, storedSecretParamNames = null),
        )
    }

    @Test
    fun `a row registered before the snapshot column falls back to the current flags`() {
        val agent = agentWith(Param(paramName = "token", envName = "TOKEN", secret = true))

        assertEquals(
            mapOf("token" to "***"),
            redactStoredParams(mapOf("token" to "tok-secret"), storedSecretKeys = null, agent = agent, storedSecretParamNames = null),
        )
    }

    @Test
    fun `without a snapshot an unknown key fails closed`() {
        // The case that breaks the "leave control params readable" shortcut: a renamed formerly-secret input of a
        // pre-v16 row matches neither the current flags nor a snapshot, so it cannot be proven non-secret.
        val agent = agentWith(Param(paramName = "mr", envName = "MR_IID"))

        assertEquals(
            mapOf("mr" to "4211", "OLD_TOKEN" to "***"),
            redactStoredParams(
                mapOf("mr" to "4211", "OLD_TOKEN" to "tok-secret"),
                storedSecretKeys = null,
                agent = agent,
                storedSecretParamNames = null,
            ),
        )
    }

    @Test
    fun `without a snapshot a declared param stays readable even when its paramName differs from its envName`() {
        // The no-snapshot fail-closed check must be paramName-aware too — matching
        // against envName here would wrongly redact a legitimate, declared value.
        val agent = agentWith(Param(paramName = "mr", envName = "MR_IID"))

        assertEquals(
            mapOf("mr" to "4211"),
            redactStoredParams(mapOf("mr" to "4211"), storedSecretKeys = null, agent = agent, storedSecretParamNames = null),
        )
    }

    @Test
    fun `a non-secret param with paramName differing from envName stays readable when a snapshot exists`() {
        val agent = agentWith(Param(paramName = "mr", envName = "MR_IID", secret = false))

        assertEquals(
            mapOf("mr" to "4211"),
            redactStoredParams(mapOf("mr" to "4211"), emptySet(), agent, storedSecretParamNames = null),
        )
    }

    @Test
    fun `control parameters that were never declared inputs are left readable`() {
        // Unlike a process's inputs, these maps legitimately carry control params; the snapshot covers a renamed
        // secret input, so blanking unknown keys would cost the console its view for no gain.
        val agent = agentWith(Param(paramName = "mr", envName = "MR_IID"))

        assertEquals(
            mapOf("mr" to "4211", "HMR_LG_THREAD" to "t-1"),
            redactStoredParams(mapOf("mr" to "4211", "HMR_LG_THREAD" to "t-1"), emptySet(), agent, storedSecretParamNames = null),
        )
    }

    @Test
    fun `everything is masked when the target agent is gone`() {
        assertEquals(
            mapOf("mr" to "***"),
            redactStoredParams(mapOf("mr" to "4211"), emptySet(), agent = null, storedSecretParamNames = null),
        )
    }

    @Test
    fun `a secret input removed since registration stays masked via the snapshot`() {
        // The paramName translation alone finds nothing here (no current input has
        // this envName any more) — only the raw envName check catches it.
        val agent = agentWith()

        assertEquals(
            mapOf("token" to "***"),
            redactStoredParams(
                mapOf("token" to "tok-secret"),
                storedSecretKeys = setOf("token"),
                agent = agent,
                storedSecretParamNames = null,
            ),
        )
    }

    @Test
    fun `a secret input re-pointed to a new envName with secret flipped off stays masked via the snapshot`() {
        // Same gap, different shape: the input still exists, but its *current* envName
        // no longer matches the snapshot's, so the paramName translation misses it too.
        val agent = agentWith(Param(paramName = "token", envName = "TOKEN_V2", secret = false))

        assertEquals(
            mapOf("token" to "***"),
            redactStoredParams(
                mapOf("token" to "tok-secret"),
                storedSecretKeys = setOf("token"),
                agent = agent,
                storedSecretParamNames = null,
            ),
        )
    }

    @Test
    fun `without a paramName snapshot the residual persists for a deleted input with an explicit paramName split`() {
        // The accepted residual: a pre-v17 row (storedSecretParamNames = null) whose paramName/envName split input
        // was later deleted cannot recover the historical paramName, so the value stays in cleartext (ADR-0052).
        val agent = agentWith()

        assertEquals(
            mapOf("token" to "tok-secret"),
            redactStoredParams(
                mapOf("token" to "tok-secret"),
                storedSecretKeys = setOf("AUTH_TOKEN"),
                agent = agent,
                storedSecretParamNames = null,
            ),
        )
    }

    @Test
    fun `a paramName snapshot closes the gap for a deleted input with an explicit paramName split`() {
        // A v17+ row's paramName-keyed snapshot is checked directly, needing no current input to translate through,
        // unlike the sibling test above, so this one is masked.
        val agent = agentWith()

        assertEquals(
            mapOf("token" to "***"),
            redactStoredParams(
                mapOf("token" to "tok-secret"),
                storedSecretKeys = setOf("AUTH_TOKEN"),
                agent = agent,
                storedSecretParamNames = setOf("token"),
            ),
        )
    }

    @Test
    fun `a paramName snapshot closes the gap for an input re-pointed to a different envName`() {
        val agent = agentWith(Param(paramName = "token", envName = "TOKEN_V2", secret = false))

        assertEquals(
            mapOf("token" to "***"),
            redactStoredParams(
                mapOf("token" to "tok-secret"),
                storedSecretKeys = setOf("AUTH_TOKEN"),
                agent = agent,
                storedSecretParamNames = setOf("token"),
            ),
        )
    }

    // ---------- redactDispatchAnswer ----------

    private fun dispatch(
        answerParam: String = "answer",
        secretInputKeys: Set<String>? = emptySet(),
        secretParamNames: Set<String>? = emptySet(),
    ) = Dispatch(
        id = 1,
        questionId = "q-1",
        status = DispatchStatus.PENDING,
        agentName = "handler",
        answerParam = answerParam,
        params = emptyMap(),
        originProcessId = 1,
        originAgentName = "asker",
        expiresAt = null,
        createdAt = 0,
        secretInputKeys = secretInputKeys,
        secretParamNames = secretParamNames,
    )

    @Test
    fun `the answer is masked when the answerParam is secret in the registration snapshot alone`() {
        // The target was flipped to `secret: false` since registration; the snapshot keeps the door shut (ADR-0052).
        val agent = agentWith(Param(paramName = "answer", envName = "ANSWER", secret = false))

        assertEquals(
            "***",
            redactDispatchAnswer("tok-secret", dispatch(secretInputKeys = setOf("ANSWER"), secretParamNames = setOf("answer")), agent),
        )
    }

    @Test
    fun `the answer is masked when the answerParam is secret in the current flags alone`() {
        val agent = agentWith(Param(paramName = "answer", envName = "ANSWER", secret = true))

        assertEquals("***", redactDispatchAnswer("tok-secret", dispatch(), agent))
    }

    @Test
    fun `the answer is masked when the answerParam is secret in the snapshot and the current flags`() {
        val agent = agentWith(Param(paramName = "answer", envName = "ANSWER", secret = true))

        assertEquals(
            "***",
            redactDispatchAnswer("tok-secret", dispatch(secretInputKeys = setOf("ANSWER"), secretParamNames = setOf("answer")), agent),
        )
    }

    @Test
    fun `a non-secret answerParam is served in the clear`() {
        val agent = agentWith(Param(paramName = "answer", envName = "ANSWER", secret = false))

        assertEquals("yes, go", redactDispatchAnswer("yes, go", dispatch(), agent))
    }

    @Test
    fun `the answer is masked when the target agent is gone`() {
        assertEquals("***", redactDispatchAnswer("tok-secret", dispatch(), agent = null))
    }

    @Test
    fun `the answer is masked when the dispatch row is gone`() {
        val agent = agentWith(Param(paramName = "answer", envName = "ANSWER", secret = false))

        assertEquals("***", redactDispatchAnswer("tok-secret", dispatch = null, agent = agent))
    }

    @Test
    fun `a pre-snapshot row whose answerParam is undeclared fails closed`() {
        // A row registered before v16 has no snapshots, so an answerParam absent from the current definition
        // cannot be proven non-secret and is masked (ADR-0052).
        val agent = agentWith()

        assertEquals(
            "***",
            redactDispatchAnswer("tok-secret", dispatch(secretInputKeys = null, secretParamNames = null), agent),
        )
    }

    @Test
    fun `an unanswered question stays unanswered`() {
        val agent = agentWith(Param(paramName = "answer", envName = "ANSWER", secret = true))

        assertNull(redactDispatchAnswer(null, dispatch(), agent))
    }
}
