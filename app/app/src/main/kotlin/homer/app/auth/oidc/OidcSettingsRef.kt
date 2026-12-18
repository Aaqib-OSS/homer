package homer.app.auth.oidc

import homer.app.models.OidcSettings

/** Holds the OIDC login settings for the Koin graph; null when no `oidc` scheme is configured (ADR-0120). */
internal class OidcSettingsRef(
    val value: OidcSettings?,
)
