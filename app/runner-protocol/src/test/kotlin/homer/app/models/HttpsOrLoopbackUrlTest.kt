package homer.app.models

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The secret-carrying URL gate both the server and the runner call at their point of use (ADR-0119, CWE-522). */
class HttpsOrLoopbackUrlTest {
    @Test
    fun `an https URL with a host is accepted`() {
        assertTrue(isHttpsOrLoopbackHttpUrl("https://homer.example.com"))
        assertTrue(isHttpsOrLoopbackHttpUrl("https://homer.example.com:8443/api/v1"))
        assertTrue(isHttpsOrLoopbackHttpUrl("HTTPS://homer.example.com"))
    }

    @Test
    fun `plain http is accepted only for a loopback host`() {
        assertTrue(isHttpsOrLoopbackHttpUrl("http://localhost"))
        assertTrue(isHttpsOrLoopbackHttpUrl("http://localhost:8080/api"))
        assertTrue(isHttpsOrLoopbackHttpUrl("http://127.0.0.1:9000"))
        assertTrue(isHttpsOrLoopbackHttpUrl("http://[::1]/api"))
    }

    @Test
    fun `plain http to a remote host is refused`() {
        assertFalse(isHttpsOrLoopbackHttpUrl("http://homer.example.com"))
        assertFalse(isHttpsOrLoopbackHttpUrl("ftp://homer.example.com"))
        assertFalse(isHttpsOrLoopbackHttpUrl("homer.example.com"))
    }

    @Test
    fun `a host that merely starts with a loopback name is refused`() {
        assertFalse(isHttpsOrLoopbackHttpUrl("http://localhost.evil"))
        assertFalse(isHttpsOrLoopbackHttpUrl("http://127.0.0.1.evil:8080"))
    }

    @Test
    fun `userinfo is refused rather than stripped`() {
        assertFalse(isHttpsOrLoopbackHttpUrl("https://user:pw@homer.example.com"))
        assertFalse(isHttpsOrLoopbackHttpUrl("http://token@localhost:8080"))
    }

    @Test
    fun `an https URL without a host is refused`() {
        assertFalse(isHttpsOrLoopbackHttpUrl("https://"))
        assertFalse(isHttpsOrLoopbackHttpUrl("https:///api"))
    }
}
