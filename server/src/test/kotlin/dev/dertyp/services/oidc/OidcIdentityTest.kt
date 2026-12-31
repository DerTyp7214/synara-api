package dev.dertyp.services.oidc

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OidcIdentityTest {
    private fun identity(idToken: String, userInfo: String? = null) = OidcIdentity.of(
        "https://auth.example.com", "groups",
        Json.parseToJsonElement(idToken).jsonObject,
        userInfo?.let { Json.parseToJsonElement(it).jsonObject },
    )

    @Test
    fun `claims missing in the ID token come from userinfo`() {
        val identity = identity(
            """{"sub":"1","name":"From token"}""",
            """{"sub":"1","name":"From userinfo","preferred_username":" alice ","groups":["a","b"]}""",
        )
        assertEquals(OidcIdentity("https://auth.example.com", "1", "alice", "alice", "From token", setOf("a", "b")), identity)
    }

    @Test
    fun `groups are a list or a single name, and missing is not empty`() {
        assertEquals(setOf("a"), identity("""{"sub":"1","groups":"a"}""")!!.groups)
        assertEquals(emptySet(), identity("""{"sub":"1","groups":[]}""")!!.groups)
        assertEquals(setOf("a"), identity("""{"sub":"1","groups":["a",1,null,{"b":1}]}""")!!.groups)
        assertNull(identity("""{"sub":"1","groups":{"a":1}}""")!!.groups)
        assertNull(identity("""{"sub":"1","groups":null}""")!!.groups)
        assertNull(identity("""{"sub":"1"}""")!!.groups)
    }

    @Test
    fun `the label falls back to mail, name and subject`() {
        assertEquals("a@example.com", identity("""{"sub":"1","email":"a@example.com","name":"A"}""")!!.label)
        assertEquals("A", identity("""{"sub":"1","name":"A"}""")!!.label)
        assertEquals("1", identity("""{"sub":"1"}""")!!.label)
    }

    @Test
    fun `the label carries no invisible characters`() {
        assertEquals("alice", identity("""{"sub":"1","preferred_username":"\u202Eal\u200Bi\uFEFFce\u2028"}""")!!.label)
        assertEquals("A", identity("""{"sub":"1","preferred_username":"\u200B\u2060","name":"A"}""")!!.label)
        assertEquals("%E2%80%8B", identity("""{"sub":"\u200B"}""")!!.label)
    }

    @Test
    fun `unusable subjects and names are dropped`() {
        assertNull(identity("""{"sub":" "}"""))
        assertNull(identity("""{"sub":5}"""))
        assertNull(identity("""{"sub":"a\u0000b"}"""))
        assertNull(identity("""{"sub":"${"a".repeat(256)}"}"""))
        assertNull(identity("""{"sub":"1","preferred_username":"a\nb"}""")!!.username)
        assertNull(identity("""{"sub":"1","preferred_username":"${"a".repeat(256)}"}""")!!.username)
    }
}
