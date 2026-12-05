package homer.e2e

import homer.e2e.support.E2e
import homer.e2e.support.E2eTestBase
import homer.e2e.support.Me
import homer.e2e.support.MeGrant
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** `GET /api/v1/auth/me` on the bearer-only fixture server: each token gets its own role and grants. */
class AuthMeTest : E2eTestBase() {
    @Test
    fun `the admin token gets its own name and the admin role`() =
        runBlocking {
            val response = E2e.client.get("/api/v1/auth/me")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(Me(username = "e2e", role = "admin"), response.body<Me>())
        }

    private suspend fun scopedMe(): HttpResponse =
        E2e.unauthClient.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer echo-scoped-token-0123456789abcdef0123456789") }

    @Test
    fun `a scoped token gets its own grants and no role`() =
        runBlocking {
            val response = scopedMe()
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(Me(username = "echoScoped", grants = listOf(MeGrant(listOf("echo"), listOf("run", "read")))), response.body<Me>())
        }

    @Test
    fun `the answer never carries the token itself`() =
        runBlocking {
            val response = scopedMe()
            assertEquals(HttpStatusCode.OK, response.status)
            assertFalse("echo-scoped-token-0123456789abcdef0123456789" in response.bodyAsText())
        }

    @Test
    fun `an unknown token is refused with 401`() =
        runBlocking {
            val unknown = E2e.unauthClient.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer not-a-token") }
            assertEquals(HttpStatusCode.Unauthorized, unknown.status)
        }

    @Test
    fun `no credential is refused with 401`() =
        runBlocking {
            assertEquals(HttpStatusCode.Unauthorized, E2e.unauthClient.get("/api/v1/auth/me").status)
        }
}
