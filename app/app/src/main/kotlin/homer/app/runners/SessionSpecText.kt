package homer.app.runners

import homer.app.models.ExtraUploadSpec

/**
 * A session spec's `toString`, with the env maps rendered by name: their values may be secrets, and a generated
 * `toString` would carry them into logs and spans (ADR-0047 rule 7).
 */
internal fun sessionSpecText(
    type: String,
    runnerAlias: String,
    translator: RemotePathTranslator,
    initialEnv: Map<String, String>,
    syncExcludes: List<String>,
    extraUploads: List<ExtraUploadSpec>,
    env: Map<String, String>? = null,
): String =
    "$type(runnerAlias=$runnerAlias, translator=$translator, initialEnv=${initialEnv.keys}, " +
        "syncExcludes=$syncExcludes, extraUploads=$extraUploads${env?.let { ", env=${it.keys}" } ?: ""})"
