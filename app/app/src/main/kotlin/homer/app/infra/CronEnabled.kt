package homer.app.infra

import homer.app.models.SYSENV_NAME

/**
 * The `cron.enabled` value: a literal boolean or one `@SYSENV:VAR` reference, resolved at agent load.
 * Every error names the variable, never the value it holds (ADR-0047 rule 7).
 */
internal object CronEnabled {
    private val reference = Regex("^@SYSENV:($SYSENV_NAME)$")

    /** The host variable [raw] references, or null when [raw] is absent or a literal boolean. */
    fun referencedName(raw: String?): String? = raw?.let { reference.matchEntire(it)?.groupValues?.get(1) }

    /** Why [raw] is not a usable value, or null when it is; never echoes [raw]. */
    fun checkRaw(raw: String?): String? =
        if (raw == null || isLiteral(raw) || reference.matches(raw)) {
            null
        } else {
            "cron.enabled must be true, false or an @SYSENV:VAR reference"
        }

    /**
     * [raw] normalised to `"true"`/`"false"`, resolving its reference through [sysEnvResolver].
     * An unset variable, or a value that is neither, throws naming the variable only.
     */
    fun resolve(
        raw: String?,
        sysEnvResolver: SysEnvResolver,
    ): String? {
        if (raw == null) return null
        val name = referencedName(raw)
        val resolved = if (name == null) raw else sysEnvResolver.resolve(raw)
        if (isLiteral(resolved)) return resolved.lowercase()
        val subject = if (name == null) "the value" else "host variable '$name'"
        error("cron.enabled: $subject must resolve to true or false")
    }

    private fun isLiteral(value: String): Boolean = value.equals("true", ignoreCase = true) || value.equals("false", ignoreCase = true)
}
