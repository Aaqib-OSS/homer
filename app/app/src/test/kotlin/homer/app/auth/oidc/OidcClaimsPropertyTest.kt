package homer.app.auth.oidc

import homer.app.models.Action
import homer.app.models.Grant
import homer.app.models.OidcAccessRule
import homer.app.models.OidcMapping
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Property coverage for the OIDC claim evaluation (ADR-0120): IdP-controlled
 * claim data never throws, the extracted values stay config-bounded, and
 * dropping unreferenced data never changes the authority.
 */
class OidcClaimsPropertyTest {
    private val keys = listOf("a", "b", "c", "groups", "roles", "realm_access", "homer", "x y", "")

    private val scalars: Arb<Any?> =
        Arb.choice(
            Arb.string(0..6),
            Arb.int(-5..5),
            Arb.boolean(),
            Arb.constant(null),
        )

    private val leaves: Arb<Any?> =
        Arb.choice(
            scalars,
            Arb.list(scalars, 0..4),
        )

    private val claimMaps: Arb<Map<String, Any?>> =
        Arb.map(
            Arb.element(keys),
            Arb.choice(leaves, Arb.map(Arb.element(keys), leaves, minSize = 0, maxSize = 3)),
            minSize = 0,
            maxSize = 5,
        )

    private val paths: Arb<String> =
        Arb
            .list(Arb.element("groups", "realm_access", "roles", "a", "b", "homer", "x y"), 1..3)
            .map { it.joinToString(".") }

    private val anyPaths: Arb<String> =
        Arb.choice(
            paths,
            Arb.string(0..10),
            Arb.element("", " ", ".", "..", "a..b", ".a", "a.", "a b"),
        )

    private val configuredValues = Arb.element("staff", "admin", "ops", "Admins", "*", "a", "b", " x ")

    private val grants: Arb<List<Grant>> =
        Arb.list(
            Arb.bind(
                Arb.list(Arb.element("a", "b-*", "*"), 1..2),
                Arb.list(Arb.element(Action.entries.toList()), 1..2),
            ) { agents, actions -> Grant(agents, actions) },
            0..2,
        )

    private val accessRules: Arb<OidcAccessRule> =
        Arb.bind(paths, Arb.list(configuredValues, 1..3)) { path, anyOf -> OidcAccessRule(path, anyOf) }

    private val mappings: Arb<OidcMapping> =
        Arb.bind(paths, configuredValues, Arb.choice(Arb.constant(null), Arb.constant("admin")), grants) { path, value, role, grants ->
            if (role == null && grants.isEmpty()) {
                OidcMapping(path, value, role = "admin")
            } else {
                OidcMapping(path, value, role, grants)
            }
        }

    private val mappingLists: Arb<List<OidcMapping>> = Arb.list(mappings, 0..4)

    @Test
    fun `values never throws on arbitrary nested claim maps and paths`() =
        runTest {
            checkAll(claimMaps, anyPaths) { claims, path ->
                val result = OidcClaimPath.values(claims, path)
                assertTrue(result.all { it in allStrings(claims) }, "$result is not drawn from $claims at '$path'")
            }
        }

    @Test
    fun `referencedClaimValues is a subset of the configured values`() =
        runTest {
            checkAll(claimMaps, accessRules, mappingLists) { claims, access, mappings ->
                val mentioned = mentionedValues(access, mappings)
                val referenced = referencedClaimValues(claims, access, mappings)

                assertEquals(mentioned.keys, referenced.keys)
                referenced.forEach { (path, values) ->
                    assertTrue(values.all { it in mentioned.getValue(path) }, "$path leaked ${values - mentioned.getValue(path)}")
                    assertTrue(values.size <= mentioned.getValue(path).size, "$path exceeds the configured values")
                }
            }
        }

    @Test
    fun `evaluateAuthority on referencedClaimValues equals evaluateAuthority on the full extraction`() =
        runTest {
            checkAll(claimMaps, accessRules, mappingLists) { claims, access, mappings ->
                val referenced = referencedClaimValues(claims, access, mappings)
                val full = mentionedValues(access, mappings).keys.associateWith { OidcClaimPath.values(claims, it) }
                assertEquals(
                    evaluateAuthority(full, access, mappings),
                    evaluateAuthority(referenced, access, mappings),
                )
            }
        }

    @Test
    fun `removing every access value from the claims always yields NotAllowed`() =
        runTest {
            checkAll(claimMaps, accessRules, mappingLists) { claims, access, mappings ->
                val referenced = referencedClaimValues(claims, access, mappings).toMutableMap()
                referenced[access.claim] = referenced[access.claim].orEmpty() - access.anyOf.toSet()
                assertIs<OidcAuthority.NotAllowed>(evaluateAuthority(referenced, access, mappings))
            }
        }

    private fun mentionedValues(
        access: OidcAccessRule,
        mappings: List<OidcMapping>,
    ): Map<String, Set<String>> {
        val mentioned = mutableMapOf<String, MutableSet<String>>()
        mentioned.getOrPut(access.claim) { mutableSetOf() } += access.anyOf
        mappings.forEach { mentioned.getOrPut(it.claim) { mutableSetOf() } += it.value }
        return mentioned
    }

    private fun allStrings(value: Any?): Set<String> =
        when (value) {
            is String -> setOf(value)
            is Map<*, *> -> value.values.flatMapTo(mutableSetOf()) { allStrings(it) }
            is List<*> -> value.flatMapTo(mutableSetOf()) { allStrings(it) }
            else -> emptySet()
        }
}
