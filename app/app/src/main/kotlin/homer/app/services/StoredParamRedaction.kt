package homer.app.services

import homer.app.models.Agent

/** Redacts a dispatch/continuation row's stored `params` (keyed by paramName, not envName). The secret set is the
 * union of the registration snapshot, the target agent's current flags and the raw stored key; a null agent fails
 * closed. A key absent from the current definition is redacted only when the snapshot is null. See ADR-0052. */
internal fun redactStoredParams(
    params: Map<String, String>,
    storedSecretKeys: Set<String>?,
    agent: Agent?,
    storedSecretParamNames: Set<String>?,
): Map<String, String> {
    if (agent == null) return params.mapValues { "***" }
    val secretEnvNames = storedSecretKeys.orEmpty() + agent.secretEnvNames
    val inputs = agent.effectiveInputs.orEmpty()
    val secretParamNames =
        inputs.filter { it.envName in secretEnvNames }.map { it.paramName }.toSet() + storedSecretParamNames.orEmpty()
    val declaredParamNames = inputs.map { it.paramName }.toSet()
    return params.mapValues { (k, v) ->
        when {
            k in secretParamNames || k in secretEnvNames -> "***"
            storedSecretKeys == null && k !in declaredParamNames -> "***"
            else -> v
        }
    }
}

/** A dispatch-bound answer becomes the target run's input under [dispatch]'s `answerParam`, so it masks by the same
 * union [redactStoredParams] applies to that row: registration snapshots plus the target's current flags, `***` when
 * the target is gone. A null dispatch fails closed; a null answer stays null. See ADR-0052. */
internal fun redactDispatchAnswer(
    answer: String?,
    dispatch: Dispatch?,
    agent: Agent?,
): String? {
    if (answer == null) return null
    if (dispatch == null || agent == null) return "***"
    return redactStoredParams(
        mapOf(dispatch.answerParam to answer),
        dispatch.secretInputKeys,
        agent,
        dispatch.secretParamNames,
    ).getValue(dispatch.answerParam)
}
