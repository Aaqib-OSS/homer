package homer.app.infra

import io.opentelemetry.api.trace.Tracer

/**
 * OpenTelemetry tracing for a run: the `Tracer` its spans are created from. A test seam, because
 * route and starter tests implement it. See ADR-0083.
 */
interface TelemetryService {
    val tracer: Tracer
}
