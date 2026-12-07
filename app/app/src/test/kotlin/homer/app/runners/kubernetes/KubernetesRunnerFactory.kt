package homer.app.runners.kubernetes

import homer.app.models.RunnerConfig
import io.kubernetes.client.openapi.apis.BatchV1Api
import io.kubernetes.client.openapi.apis.CoreV1Api
import io.opentelemetry.api.trace.Tracer

/** The runner under test: the API facades and wiring settings a test varies, wrapped in their holders. */
internal fun kubernetesRunner(
    alias: String,
    config: RunnerConfig.Kubernetes,
    api: CoreV1Api,
    execClient: KubernetesExecClient,
    nowMs: () -> Long = System::currentTimeMillis,
    stateSink: RunnerStateSink = RunnerStateSink.NOOP,
    tracer: Tracer? = null,
    instanceId: String = "",
    batchApi: BatchV1Api? = null,
): KubernetesRunner =
    KubernetesRunner(
        alias = alias,
        config = config,
        clients = KubernetesClients(api = api, execClient = execClient, batchApi = batchApi),
        settings = KubernetesRunnerSettings(instanceId = instanceId, clock = nowMs),
        stateSink = stateSink,
        tracer = tracer,
    )
