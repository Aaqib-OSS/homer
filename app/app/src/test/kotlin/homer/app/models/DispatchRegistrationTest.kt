package homer.app.models

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DispatchRegistrationTest {
    @Test
    fun `toString names the param keys but never their values`() {
        val text =
            DispatchRegistration(
                originProcessId = 7,
                agent = "handler",
                answerParam = "answer",
                params = mapOf("API_TOKEN" to "tok-secret-value"),
                ttlSec = 60,
            ).toString()

        assertFalse("tok-secret-value" in text)
        assertTrue("API_TOKEN" in text)
    }
}
