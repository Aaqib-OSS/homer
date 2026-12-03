package homer.app.infra

import homer.app.models.Agent

/**
 * The host variable names an agent definition may reference with `@SYSENV:`: the operator's
 * `agentSysEnvAllowlist` plus the names `globalEnv` references. See ADR-0037.
 */
internal class AgentSysEnvAllowlist(
    private val names: Set<String>,
) {
    /** Why [agent]'s `@SYSENV:` references are refused, naming each unlisted variable without reading it. */
    fun refusal(agent: Agent): String? {
        val refusals = unlistedSites(agent)
        if (refusals.isEmpty()) return null
        return "${refusals.joinToString("; ")} with @SYSENV:, which neither agentSysEnvAllowlist nor globalEnv names"
    }

    /** One clause per site naming an unlisted variable: `env` first, then `cron.enabled`. */
    private fun unlistedSites(agent: Agent): List<String> {
        val env = SysEnvResolver.referencedNames(agent.env) - names
        val cron = listOfNotNull(CronEnabled.referencedName(agent.cron?.enabled)).filterNot { it in names }
        return listOfNotNull(
            env.takeIf { it.isNotEmpty() }?.let { "env references host variable(s) ${quoted(it)}" },
            cron.takeIf { it.isNotEmpty() }?.let { "cron.enabled references host variable(s) ${quoted(it)}" },
        )
    }

    private fun quoted(variables: Collection<String>): String = variables.sorted().joinToString { "'$it'" }
}
