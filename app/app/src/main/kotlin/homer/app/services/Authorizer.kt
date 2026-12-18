package homer.app.services

import homer.app.models.Action
import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.Grant
import homer.app.models.Principaled
import homer.app.models.flattenAuthSchemes

/**
 * Authorization authority for the grants model, built once from the resolved config (ADR-0037).
 * `enabled = false`, unsecured mode with no auth scheme configured, passes every check (ADR-0039).
 */
class Authorizer(
    private val principals: Map<String, PrincipalGrants>,
    private val agentGrants: Map<String, List<Grant>>,
    private val enabled: Boolean,
    private val oidcGrants: (String) -> PrincipalGrants? = { null },
) {
    data class PrincipalGrants(
        val admin: Boolean,
        val grants: List<Grant>,
    )

    /** OIDC names resolve only through [oidcGrants], never through the configured `principals` map (ADR-0120). */
    private fun lookup(principal: String?): PrincipalGrants? =
        when {
            principal == null -> null
            principal.startsWith(OIDC_PRINCIPAL_PREFIX) -> oidcGrants(principal.removePrefix(OIDC_PRINCIPAL_PREFIX))
            else -> principals[principal]
        }

    /** The admin flag and grants [principal] holds; null for a name no auth scheme configures. */
    fun principalGrants(principal: String): PrincipalGrants? = lookup(principal)

    fun isAdmin(principal: String?): Boolean = !enabled || lookup(principal)?.admin == true

    fun hasAction(
        principal: String?,
        action: Action,
        agentName: String,
    ): Boolean {
        if (!enabled) return true
        val p = lookup(principal) ?: return false
        if (p.admin) return true
        return p.grants.any { it.matches(agentName, action) }
    }

    /** READ-granted agent-name patterns for [principal]; null = admin (no filter). */
    fun readableAgents(principal: String?): Set<String>? {
        if (!enabled || lookup(principal)?.admin == true) return null
        val p = lookup(principal) ?: return emptySet()
        return p.grants
            .filter { Action.READ in it.actions }
            .flatMap { it.agents }
            .toSet()
    }

    /**
     * Whether [principal] may read runner state (`GET /runners`, `/runners/queue`, `/maintenance`): an
     * admin, unsecured mode, or a READ grant on the literal `*`. An unknown or absent principal fails closed. ADR-0111.
     */
    fun canReadServerState(principal: String?): Boolean = isAdmin(principal) || readableAgents(principal)?.contains("*") == true

    /** Whether [principal] holds ANY action grant on [agentName] (admin: always true). Used to filter agent listings and hide agent existence on detail reads. */
    fun anyGrant(
        principal: String?,
        agentName: String,
    ): Boolean = Action.entries.any { hasAction(principal, it, agentName) }

    /** Whether agent [agentName]'s own agentGrants permit dispatching to [target] (ADR-0039). */
    fun agentCanDispatch(
        agentName: String,
        target: String,
    ): Boolean = agentGrants[agentName].orEmpty().any { it.matches(target, Action.RUN) }

    /**
     * Whether the hop `dispatchingAgent → target` is authorized: [root] holds RUN on [target], or
     * [dispatchingAgent] is delegated RUN on it by `server.agentGrants`. See ADR-0039.
     */
    fun canDispatchHop(
        root: String?,
        dispatchingAgent: String,
        target: String,
    ): Boolean = hasAction(root, Action.RUN, target) || agentCanDispatch(dispatchingAgent, target)

    /** Process-visibility union rule (ADR-0037): admin, owner match, or a READ grant. */
    fun canSee(
        principal: String?,
        owner: String?,
        agentName: String,
    ): Boolean = isAdmin(principal) || (owner != null && owner == principal) || hasAction(principal, Action.READ, agentName)

    /** Process-control union rule (ADR-0037): admin, owner match, or visible + a CONTROL grant. */
    fun canControl(
        principal: String?,
        owner: String?,
        agentName: String,
    ): Boolean =
        isAdmin(principal) ||
            (owner != null && owner == principal) ||
            (canSee(principal, owner, agentName) && hasAction(principal, Action.CONTROL, agentName))

    /** Process-retry rule (ADR-0037): visible AND a RUN grant (owner alone does not grant retry). */
    fun canRetry(
        principal: String?,
        owner: String?,
        agentName: String,
    ): Boolean = canSee(principal, owner, agentName) && hasAction(principal, Action.RUN, agentName)

    companion object {
        // Deliberately not `auth/`'s OIDC_PRINCIPAL_PREFIX: services never import auth/ (ADR-0083); drift fails closed.
        private const val OIDC_PRINCIPAL_PREFIX = "oidc:"

        fun from(
            config: AppConfig,
            oidcGrants: (String) -> PrincipalGrants? = { null },
        ): Authorizer {
            val schemes = flattenAuthSchemes(config.server.apiAuth)
            val enabled = schemes.isNotEmpty()
            val map = HashMap<String, PrincipalGrants>()

            fun add(
                name: String,
                p: Principaled,
            ) {
                map[name] = PrincipalGrants(admin = p.role == "admin", grants = p.grants)
            }
            schemes.forEach { s ->
                when (s) {
                    is AuthConfig.Bearer -> {
                        s.tokens.forEach { (n, c) -> add(n, c) }
                    }

                    is AuthConfig.Hmac -> {
                        s.keys.forEach { (n, c) -> add("hmac:$n", c) }
                    }

                    is AuthConfig.Password -> {
                        s.users.forEach { (n, c) -> add("session:$n", c) }
                    }

                    is AuthConfig.Oidc -> {
                        // OIDC principals resolve only through oidcGrants (ADR-0120).
                    }

                    is AuthConfig.Combined, is AuthConfig.Unsecured -> {
                        // flattenAuthSchemes never yields these to from().
                    }
                }
            }
            return Authorizer(map, config.server.agentGrants, enabled, oidcGrants)
        }
    }
}
