package homer.agentdebug

import homer.app.infra.loadAppConfigFile
import homer.app.models.AppConfig
import java.io.File

object ConfigLoader {
    /**
     * Loads the config file under the same rules as the server: the 1 MiB cap, `.yaml`/`.json` only,
     * strict decoding. [extraEnv] is `--env`'s `@SYSENV:VAR` rewrite, applied before the decode.
     */
    fun loadAppConfig(
        configPath: String,
        extraEnv: Map<String, String> = emptyMap(),
    ): AppConfig = loadAppConfigFile(configPath, sysEnvOverrides = extraEnv)

    fun loadEnvFile(path: String): Map<String, String> {
        val file = File(path)
        require(file.exists()) { "Env file not found: $path" }
        return file
            .readLines()
            .mapNotNull { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) return@mapNotNull null
                val eq = trimmed.indexOf('=')
                require(eq > 0) { "Invalid line in env file '$path': $trimmed" }
                val key = trimmed.substring(0, eq).trim()
                val raw = trimmed.substring(eq + 1).trim()
                val value =
                    if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) {
                        raw.substring(1, raw.length - 1)
                    } else {
                        raw
                    }
                key to value
            }.toMap()
    }
}
