package homer.app.auth.oidc

/** Holds the internal OIDC settings for the Koin graph; null in production until the config step wires it (ADR-0120). */
internal class OidcSettingsRef(
    val value: OidcSettings?,
)
