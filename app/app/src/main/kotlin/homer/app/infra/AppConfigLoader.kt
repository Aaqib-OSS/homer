package homer.app.infra

import com.charleskorn.kaml.Yaml
import homer.app.config.resolveLlmPrice
import homer.app.exceptions.ConfigurationException
import homer.app.models.AppConfig
import homer.app.models.SYSENV_NAME
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File

/** The bootstrap read's own cap: the configured cap lives inside the file being read (CWE-400). */
internal const val BOOTSTRAP_CONFIG_SIZE_CAP: Long = 1L * 1024 * 1024

private const val JSON_EXTENSION = "json"
private const val YAML_EXTENSION = "yaml"

/** Built from the kernel's [SYSENV_NAME], so the rewrite and `SysEnvResolver` can never disagree on the grammar. */
private val SYSENV_PLACEHOLDER = Regex("@SYSENV:($SYSENV_NAME)")

/**
 * Loads [path] under the shared rules: the 1 MiB cap, `.yaml`/`.json` only, strict decode, then
 * `@SYSENV` resolution of `globalEnv` and `llmPrice`. [sysEnvOverrides] is `agentdebug`'s `--env`
 * rewrite; [beforeResolve] runs before any host variable is read. See ADR-0047.
 */
fun loadAppConfigFile(
    path: String,
    sysEnvOverrides: Map<String, String> = emptyMap(),
    sysEnvResolver: SysEnvResolver = SysEnvResolver(),
    beforeResolve: (AppConfig) -> AppConfig = { it },
): AppConfig {
    val file = File(path)
    if (!file.exists()) throw ConfigurationException("Configuration file not found: $path")
    val raw = readCapped(file)
    val extension = file.extension
    if (extension != JSON_EXTENSION && extension != YAML_EXTENSION) {
        throw ConfigurationException(
            "Unsupported configuration file extension '$extension'; use .$YAML_EXTENSION or .$JSON_EXTENSION",
        )
    }
    // The name sets come from the raw text: the --env rewrite and resolveMapValues both erase the
    // @SYSENV: placeholders (ADR-0047 rule 7).
    val rawConfig = decode(raw, extension)
    val sysEnvBackedGlobalEnvNames = sysEnvResolver.secretNamesFor(rawConfig.globalEnv)
    val globalEnvSysEnvNames = SysEnvResolver.referencedNames(rawConfig.globalEnv)
    val decoded = if (sysEnvOverrides.isEmpty()) rawConfig else decodeWithOverrides(raw, extension, sysEnvOverrides)
    val config = beforeResolve(decoded)
    return config.copy(
        globalEnv = sysEnvResolver.resolveMapValues(config.globalEnv),
        llmPrice = resolveLlmPrice(config.llmPrice, sysEnvResolver::resolve),
        sysEnvBackedGlobalEnvNames = sysEnvBackedGlobalEnvNames,
        globalEnvSysEnvNames = globalEnvSysEnvNames,
    )
}

/**
 * Reads at most the cap plus one byte, so a file that grows after the stat cannot be read whole (CWE-400).
 * Deliberately not [homer.app.infra.FileOperations.readTextBounded]: the config path is operator-owned, so a
 * symlinked `config.yaml` must keep loading, and missing vs. oversized needs two distinct errors, not a null.
 */
private fun readCapped(file: File): String {
    val declared = file.length()
    if (declared > BOOTSTRAP_CONFIG_SIZE_CAP) throw oversize(file.path, declared)
    val bytes = file.inputStream().use { it.readNBytes((BOOTSTRAP_CONFIG_SIZE_CAP + 1).toInt()) }
    if (bytes.size > BOOTSTRAP_CONFIG_SIZE_CAP) throw oversize(file.path, bytes.size.toLong())
    return bytes.decodeToString()
}

private fun oversize(
    path: String,
    size: Long,
): ConfigurationException = ConfigurationException("Configuration file $path is $size bytes; cap is $BOOTSTRAP_CONFIG_SIZE_CAP bytes")

/**
 * The decoder's message and cause can echo a substituted override value, so only the override names
 * travel and the cause is dropped (CWE-209, CWE-532).
 */
private fun decodeWithOverrides(
    raw: String,
    extension: String,
    sysEnvOverrides: Map<String, String>,
): AppConfig =
    try {
        decode(rewrite(raw, sysEnvOverrides), extension)
    } catch (_: SerializationException) {
        throw ConfigurationException(
            "Failed to parse configuration file after applying overrides (${sysEnvOverrides.keys.sorted().joinToString(", ")})",
        )
    }

private fun rewrite(
    raw: String,
    sysEnvOverrides: Map<String, String>,
): String = SYSENV_PLACEHOLDER.replace(raw) { match -> sysEnvOverrides[match.groupValues[1]] ?: match.value }

private fun decode(
    raw: String,
    extension: String,
): AppConfig =
    if (extension == JSON_EXTENSION) {
        Json.decodeFromString<AppConfig>(raw)
    } else {
        Yaml.default.decodeFromString(AppConfig.serializer(), raw)
    }
