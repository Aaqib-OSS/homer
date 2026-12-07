package homer.app.executors

import homer.app.EnvConstants
import homer.app.exceptions.CommandExecutionException
import homer.app.infra.DefaultTextCompiler
import homer.app.infra.SecretRedactor
import java.nio.file.Path

/**
 * Renders an agent's `artifactNameTemplate` into per-attempt artifact paths, validated fail-closed at the point of use
 * (ADR-0047 rule 2, CWE-22); errors name the template, never the stem. [secrets] keeps the secret-classified env names
 * out of the render and refuses a stem carrying a secret value.
 */
class ArtifactNameResolver(
    private val template: String,
    private val textCompiler: DefaultTextCompiler,
    private val artifactsDir: Path,
    private val cmdIndex: Int,
    private val envProvider: () -> Map<String, String>,
    private val secrets: ArtifactStemSecrets = ArtifactStemSecrets.NONE,
) {
    fun stdOut(attempt: Int): Path = resolve(attempt, "out")

    fun stdErr(attempt: Int): Path = resolve(attempt, "err")

    private fun resolve(
        attempt: Int,
        suffix: String,
    ): Path {
        val stem = render(attempt)
        validate(stem)
        return artifactsDir.resolve("$stem.$suffix")
    }

    private fun render(attempt: Int): String =
        textCompiler.replaceArguments(
            template,
            secrets.withoutSecretNames(envProvider()) +
                mapOf(
                    EnvConstants.CMD_INDEX to cmdIndex.toString(),
                    EnvConstants.CMD_ATTEMPT to attempt.toString(),
                ),
        )

    private fun validate(stem: String) {
        val normalizedRoot = artifactsDir.normalize()
        val syntaxValid =
            SAFE_STEM.matches(stem) &&
                stem.length <= MAX_STEM_LENGTH &&
                stem != "." &&
                stem != ".." &&
                artifactsDir.resolve("$stem.out").normalize().parent == normalizedRoot
        if (!syntaxValid) {
            throw CommandExecutionException(
                message = "artifactNameTemplate '$template' rendered an invalid artifact file name",
                exitCode = -1,
                command = template,
            )
        }
        // A derived secret (a captured value copied into a non-secret var) escapes the name
        // exclusion: refuse any stem the redactor would alter, with a message that names no value (CWE-200).
        if (secrets.embedsSecret(stem)) {
            throw CommandExecutionException(
                message = "artifactNameTemplate '$template' rendered a name matching a secret value",
                exitCode = -1,
                command = template,
            )
        }
    }

    private companion object {
        val SAFE_STEM = Regex("^[A-Za-z0-9._-]+$")
        const val MAX_STEM_LENGTH = 200
    }
}

/**
 * The secret material a stem screen needs: the env names kept out of the render, and the redactor whose
 * needles a rendered stem must not match. Not a `data` class — a generated `toString` would print
 * secret-bearing state. See ADR-0047.
 */
class ArtifactStemSecrets private constructor(
    private val names: Set<String>,
    private val redactor: SecretRedactor,
) {
    /** [env] without the secret-classified names, the map a stem renders from. */
    fun withoutSecretNames(env: Map<String, String>): Map<String, String> = env.filterKeys { it !in names }

    /** Whether [stem] carries a secret value, so the stem must be refused (CWE-200). */
    fun embedsSecret(stem: String): Boolean = redactor.redact(stem) != stem

    companion object {
        /** Nothing classified secret: every name renders, no stem is refused. */
        val NONE = ArtifactStemSecrets(emptySet(), SecretRedactor.NONE)

        /**
         * [env]'s secret-classified values under [names]. The redactor keeps
         * `SecretRedactor.ARTIFACT_STEM_MIN_NEEDLE_LENGTH`, so a short value cannot fail every stem.
         */
        fun of(
            env: Map<String, String>,
            names: Set<String>,
        ): ArtifactStemSecrets =
            ArtifactStemSecrets(
                names,
                SecretRedactor.from(env, names, minNeedleLength = SecretRedactor.ARTIFACT_STEM_MIN_NEEDLE_LENGTH),
            )
    }
}
