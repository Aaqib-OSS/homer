package homer.app.auth.oidc

import homer.app.models.Action
import homer.app.models.Grant
import homer.app.models.OidcAccessRule
import homer.app.models.OidcMapping
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OidcClaimsTest {
    private val readAgents =
        Grant(agents = listOf("a-*"), actions = listOf(Action.READ))

    @Test
    fun `reads a nested array claim`() {
        val claims = mapOf("realm_access" to mapOf("roles" to listOf("a", "b")))
        assertEquals(setOf("a", "b"), OidcClaimPath.values(claims, "realm_access.roles"))
    }

    @Test
    fun `reads a string claim as one value`() {
        val claims = mapOf("groups" to "admins")
        assertEquals(setOf("admins"), OidcClaimPath.values(claims, "groups"))
    }

    @Test
    fun `missing path yields empty set`() {
        val claims = mapOf("groups" to listOf("admins"))
        assertEquals(emptySet(), OidcClaimPath.values(claims, "realm_access.roles"))
        assertEquals(emptySet(), OidcClaimPath.values(claims, "groups.roles"))
    }

    @Test
    fun `non-object intermediate yields empty set`() {
        val claims = mapOf("realm_access" to "not-an-object")
        assertEquals(emptySet(), OidcClaimPath.values(claims, "realm_access.roles"))
    }

    @Test
    fun `non-string and non-object claim data grants nothing`() {
        val claims =
            mapOf(
                "n" to 7,
                "b" to true,
                "nil" to null,
                "obj" to mapOf("x" to "y"),
                "mixed" to listOf("ok", 1, null, false, "two"),
            )
        assertEquals(emptySet(), OidcClaimPath.values(claims, "n"))
        assertEquals(emptySet(), OidcClaimPath.values(claims, "b"))
        assertEquals(emptySet(), OidcClaimPath.values(claims, "nil"))
        assertEquals(emptySet(), OidcClaimPath.values(claims, "obj"))
        assertEquals(setOf("ok", "two"), OidcClaimPath.values(claims, "mixed"))
    }

    @Test
    fun `gate failure is NotAllowed`() {
        val access = OidcAccessRule("groups", listOf("staff"))
        val mappings = listOf(OidcMapping("groups", "admins", role = "admin"))
        val claims = mapOf("groups" to listOf("admins"))
        val authority =
            evaluateAuthority(
                claimValues = mapOf("groups" to setOf("admins")),
                access = access,
                mappings = mappings,
            )
        assertIs<OidcAuthority.NotAllowed>(authority)
        assertIs<OidcAuthority.NotAllowed>(evaluateAuthority(referencedClaimValues(claims, access, mappings), access, mappings))
    }

    @Test
    fun `gate passes and no mapping matches is NoMapping`() {
        val access = OidcAccessRule("groups", listOf("staff"))
        val mappings = listOf(OidcMapping("groups", "admins", role = "admin"))
        val authority = evaluateAuthority(mapOf("groups" to setOf("staff")), access, mappings)
        assertIs<OidcAuthority.NoMapping>(authority)
    }

    @Test
    fun `a mapping on a claim the access gate does not read still matches`() {
        val access = OidcAccessRule("groups", listOf("staff"))
        val mappings = listOf(OidcMapping("realm_access.roles", "admins", role = "admin"))
        val claims =
            mapOf(
                "groups" to listOf("staff"),
                "realm_access" to mapOf("roles" to listOf("admins")),
            )
        assertIs<OidcAuthority.Granted>(
            evaluateAuthority(
                mapOf("groups" to setOf("staff"), "realm_access.roles" to setOf("admins")),
                access,
                mappings,
            ),
        )
        assertIs<OidcAuthority.Granted>(
            evaluateAuthority(referencedClaimValues(claims, access, mappings), access, mappings),
        )
    }

    @Test
    fun `claim values match exactly`() {
        val access = OidcAccessRule("groups", listOf("Staff"))
        val mappings = listOf(OidcMapping("groups", "admins", role = "admin"))
        listOf("staff", "Staffs", "taff", "*").forEach { value ->
            assertIs<OidcAuthority.NotAllowed>(
                evaluateAuthority(mapOf("groups" to setOf(value)), access, mappings),
                "gate must not match '$value'",
            )
        }
        val caseVariant = OidcAccessRule("groups", listOf("staff"))
        listOf("Admins", "admins-extra", "dmins", "*").forEach { value ->
            assertIs<OidcAuthority.NoMapping>(
                evaluateAuthority(mapOf("groups" to setOf("staff", value)), caseVariant, mappings),
                "mapping must not match '$value'",
            )
        }
        assertIs<OidcAuthority.Granted>(
            evaluateAuthority(mapOf("groups" to setOf("staff", "admins")), caseVariant, mappings),
        )
    }

    @Test
    fun `admin mapping wins over grants`() {
        val access = OidcAccessRule("groups", listOf("staff"))
        val mappings =
            listOf(
                OidcMapping("groups", "readers", grants = listOf(readAgents)),
                OidcMapping("groups", "admins", role = "admin"),
            )
        val authority =
            evaluateAuthority(mapOf("groups" to setOf("staff", "readers", "admins")), access, mappings)
        assertEquals(OidcAuthority.Granted(admin = true, grants = listOf(readAgents)), authority)
    }

    @Test
    fun `grants of all matched mappings are unioned`() {
        val access = OidcAccessRule("groups", listOf("staff"))
        val runAgents = Grant(agents = listOf("b-*"), actions = listOf(Action.RUN))
        val mappings =
            listOf(
                OidcMapping("groups", "readers", grants = listOf(readAgents)),
                OidcMapping("groups", "runners", grants = listOf(runAgents, readAgents)),
                OidcMapping("groups", "absent", grants = listOf(Grant(agents = listOf("z"), actions = listOf(Action.DEBUG)))),
            )
        val authority =
            evaluateAuthority(mapOf("groups" to setOf("staff", "readers", "runners")), access, mappings)
        val granted = assertIs<OidcAuthority.Granted>(authority)
        assertFalse(granted.admin)
        assertEquals(listOf(readAgents, runAgents), granted.grants)
    }

    @Test
    fun `referenced values drop claims and values no rule mentions`() {
        val access = OidcAccessRule("realm_access.roles", listOf("staff", "employee"))
        val mappings =
            listOf(
                OidcMapping("realm_access.roles", "admin", role = "admin"),
                OidcMapping("groups", "ops", grants = listOf(readAgents)),
            )
        val claims =
            mapOf(
                "realm_access" to mapOf("roles" to listOf("staff", "unrelated", "admin")),
                "groups" to listOf("ops", "random"),
                "email" to "person@example.com",
            )
        val referenced = referencedClaimValues(claims, access, mappings)
        assertEquals(setOf("realm_access.roles", "groups"), referenced.keys)
        assertEquals(setOf("staff", "admin"), referenced["realm_access.roles"])
        assertEquals(setOf("ops"), referenced["groups"])
    }

    @Test
    fun `missing claimValues key fails closed as NotAllowed`() {
        val access = OidcAccessRule("groups", listOf("staff"))
        val mappings = listOf(OidcMapping("groups", "staff", role = "admin"))
        assertIs<OidcAuthority.NotAllowed>(evaluateAuthority(emptyMap(), access, mappings))
        assertIs<OidcAuthority.NotAllowed>(evaluateAuthority(mapOf("groups" to emptySet()), access, mappings))
    }

    @Test
    fun `access rule rejects an empty or blank anyOf`() {
        assertFailsWith<IllegalArgumentException> { OidcAccessRule("groups", emptyList()) }
        assertFailsWith<IllegalArgumentException> { OidcAccessRule("groups", listOf("staff", "  ")) }
        assertFailsWith<IllegalArgumentException> { OidcAccessRule("groups", listOf("")) }
    }

    @Test
    fun `access rule rejects a blank path or an empty path segment`() {
        assertFailsWith<IllegalArgumentException> { OidcAccessRule("", listOf("staff")) }
        assertFailsWith<IllegalArgumentException> { OidcAccessRule("  ", listOf("staff")) }
        assertFailsWith<IllegalArgumentException> { OidcAccessRule("realm_access..roles", listOf("staff")) }
        assertFailsWith<IllegalArgumentException> { OidcAccessRule("groups. .roles", listOf("staff")) }
        assertFailsWith<IllegalArgumentException> { OidcAccessRule(".roles", listOf("staff")) }
        assertFailsWith<IllegalArgumentException> { OidcAccessRule("realm_access.", listOf("staff")) }
    }

    @Test
    fun `mapping without role or grants is rejected`() {
        assertFailsWith<IllegalArgumentException> { OidcMapping("groups", "admins") }
    }

    @Test
    fun `mapping rejects a role other than admin`() {
        assertFailsWith<IllegalArgumentException> {
            OidcMapping("groups", "admins", role = "superuser", grants = listOf(readAgents))
        }
    }

    @Test
    fun `mapping rejects a blank value`() {
        assertFailsWith<IllegalArgumentException> { OidcMapping("groups", " ", role = "admin") }
        assertFailsWith<IllegalArgumentException> { OidcMapping("groups", "", role = "admin") }
    }

    @Test
    fun `mapping rejects a blank path or an empty path segment`() {
        assertFailsWith<IllegalArgumentException> { OidcMapping("groups..x", "admins", role = "admin") }
        assertFailsWith<IllegalArgumentException> { OidcMapping("groups. .x", "admins", role = "admin") }
        assertFailsWith<IllegalArgumentException> { OidcMapping(" ", "admins", role = "admin") }
    }

    @Test
    fun `rejection messages name no claim value`() {
        val secret = "person@example.com"
        val failures =
            listOf(
                assertFailsWith<IllegalArgumentException> { OidcAccessRule("groups", listOf(secret, " ")) },
                assertFailsWith<IllegalArgumentException> { OidcAccessRule("", listOf(secret)) },
                assertFailsWith<IllegalArgumentException> { OidcMapping("groups", " ", role = "admin") },
                assertFailsWith<IllegalArgumentException> { OidcMapping("groups", secret, role = "root") },
                assertFailsWith<IllegalArgumentException> { OidcMapping("groups", secret) },
            )
        failures.forEach { failure ->
            assertFalse(failure.message.orEmpty().contains(secret), "message must not echo claim data: ${failure.message}")
        }
        assertFalse(OidcAuthority.NotAllowed.toString().contains(secret))
        assertFalse(OidcAuthority.NoMapping.toString().contains(secret))
    }

    @Test
    fun `mapping with grants and no role is accepted`() {
        val mapping = OidcMapping("groups", "readers", grants = listOf(readAgents))
        assertEquals(listOf(readAgents), mapping.grants)
        assertEquals(null, mapping.role)
    }

    @Test
    fun `a mapping naming the same value twice grants it once`() {
        val access = OidcAccessRule("groups", listOf("staff"))
        val mappings =
            listOf(
                OidcMapping("groups", "staff", grants = listOf(readAgents)),
                OidcMapping("groups", "staff", role = "admin"),
            )
        val authority = evaluateAuthority(mapOf("groups" to setOf("staff")), access, mappings)
        assertEquals(OidcAuthority.Granted(admin = true, grants = listOf(readAgents)), authority)
        assertTrue(assertIs<OidcAuthority.Granted>(authority).admin)
    }
}
