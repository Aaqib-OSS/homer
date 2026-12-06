package homer.app.models

/**
 * How long Homer holds a pull runner's `claim` or `next` long-poll before answering 204.
 * `RunnerProtocol.POLL_SEC` is defined as this, so `RunnerConfig`'s heartbeat floor and the
 * protocol cannot drift apart.
 */
const val RUNNER_LONG_POLL_SEC = 30
