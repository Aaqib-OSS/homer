package homer.app.infra

import io.kotest.property.Arb
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ExecRequestTest {
    @Test
    fun `toString names the executable and env keys but never arguments, stdin or env values`() {
        val text =
            ExecRequest(
                command = listOf("deploy", "--token=arg-secret-value"),
                timeout = 5.seconds,
                stdIn = "stdin-secret-value",
                env = mapOf("API_TOKEN" to "env-secret-value"),
            ).toString()

        assertTrue("deploy" in text)
        assertTrue("API_TOKEN" in text)
        assertFalse("arg-secret-value" in text)
        assertFalse("stdin-secret-value" in text)
        assertFalse("env-secret-value" in text)
    }

    @Test
    fun `toString leaks no generated argument, stdin or env value`() =
        runTest {
            val secret = Arb.string(1..20).map { "SECRET-$it" }
            checkAll(Arb.list(secret, 0..3), secret, Arb.list(secret, 0..3)) { args, stdIn, values ->
                val env = values.mapIndexed { i, v -> "K$i" to v }.toMap()
                val text = ExecRequest(listOf("sh") + args, 1.seconds, stdIn, env).toString()

                assertFalse("SECRET-" in text, "a generated secret reached ExecRequest.toString")
            }
        }
}
