package homer.app.auth.oidc

import homer.app.models.OidcSettings
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import kotlinx.coroutines.CoroutineScope
import java.time.Clock

/** Builds the OIDC collaborators for [settings] and starts the provider client on [applicationScope]. */
internal fun Application.buildOidcRouteWiring(
    settings: OidcSettings,
    applicationScope: CoroutineScope,
    directory: OidcAuthorityDirectory,
    clock: Clock,
): OidcRouteWiring {
    val client = OidcProviderClient(settings.toClientSettings())
    client.start(applicationScope)
    monitor.subscribe(ApplicationStopping) { client.close() }
    return OidcRouteWiring(
        settings = settings,
        codec = OidcCookieCodec(settings.sessionSecret, settings.sessionSecretPrevious),
        client = client,
        directory = directory,
        clock = clock,
    )
}
