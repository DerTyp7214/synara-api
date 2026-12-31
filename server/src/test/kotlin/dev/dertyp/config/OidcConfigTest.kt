package dev.dertyp.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.dertyp.data.PasswordLogin
import dev.dertyp.data.UserCapability
import io.ktor.server.config.MapApplicationConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OidcConfigTest {
    private val log = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger("ServerConfig") as Logger

    @BeforeEach
    fun setUp() {
        log.context = logger.loggerContext
        log.start()
        logger.addAppender(log)
    }

    @AfterEach
    fun tearDown() {
        logger.detachAppender(log)
    }

    private val complete = mapOf(
        "oidc.issuer" to "https://auth.example.com/application/o/synara/",
        "oidc.clientId" to "synara",
        "oidc.publicUrl" to "https://proxy.example.com/instance-1/",
    )

    private fun parse(vararg changes: Pair<String, String>, base: Map<String, String> = complete) =
        ServerConfig(MapApplicationConfig(*(base + changes).toList().toTypedArray()))

    private fun errors(): List<String> = log.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }

    private fun assertOff(expected: String, vararg changes: Pair<String, String>, base: Map<String, String> = complete) {
        log.list.clear()
        assertNull(parse(*changes, base = base).oidc)
        assertEquals(1, errors().size, errors().toString())
        assertContains(errors().single(), expected)
    }

    @Test
    fun `nothing configured is off without a message`() {
        val defaults = mapOf(
            "oidc.issuer" to "", "oidc.clientId" to "", "oidc.clientSecret" to "", "oidc.publicUrl" to "", "oidc.webUrls" to "",
            "oidc.scopes" to "openid profile email", "oidc.label" to "SSO", "oidc.createAccounts" to "false",
            "oidc.groupsClaim" to "groups", "oidc.adminGroups" to "", "oidc.capabilityGroups" to "",
            "auth.passwordLogin" to "everyone",
        )
        listOf(emptyMap(), defaults).forEach { base ->
            val config = parse(base = base)
            assertNull(config.oidc)
            assertEquals(PasswordLogin.EVERYONE, config.passwordLogin)
        }
        assertTrue(log.list.isEmpty())
    }

    @Test
    fun `the three required values are enough`() {
        val oidc = assertNotNull(parse().oidc)
        assertEquals("https://auth.example.com/application/o/synara/", oidc.issuer)
        assertEquals("https://proxy.example.com/instance-1", oidc.publicUrl)
        assertEquals("proxy.example.com", oidc.publicHost)
        assertNull(oidc.clientSecret)
        assertEquals(listOf("openid", "profile", "email"), oidc.scopes)
        assertEquals("SSO", oidc.label)
        assertEquals("groups", oidc.groupsClaim)
        assertFalse(oidc.createAccounts)
        assertTrue(oidc.adminGroups.isEmpty() && oidc.capabilityGroups.isEmpty() && oidc.webUrls.isEmpty())
        assertTrue(errors().isEmpty())
    }

    @Test
    fun `every value is read`() {
        val oidc = parse(
            "oidc.clientSecret" to "secret",
            "oidc.webUrls" to "https://music.example.com/, http://localhost:8080",
            "oidc.scopes" to "openid  groups",
            "oidc.label" to "Authelia",
            "oidc.createAccounts" to "TRUE",
            "oidc.groupsClaim" to "roles",
            "oidc.adminGroups" to "admins, owners",
            "oidc.capabilityGroups" to "EDIT=editors, staff; podcast_edit=staff;",
        ).oidc!!
        assertEquals("secret", oidc.clientSecret)
        assertEquals(listOf("https://music.example.com", "http://localhost:8080"), oidc.webUrls)
        assertEquals(listOf("openid", "groups"), oidc.scopes)
        assertEquals("Authelia", oidc.label)
        assertTrue(oidc.createAccounts)
        assertEquals("roles", oidc.groupsClaim)
        assertEquals(setOf("admins", "owners"), oidc.adminGroups)
        assertEquals(
            mapOf(UserCapability.EDIT to setOf("editors", "staff"), UserCapability.PODCAST_EDIT to setOf("staff")),
            oidc.capabilityGroups
        )
    }

    @Test
    fun `a partial configuration names what is missing`() {
        assertOff("OIDC_ISSUER, OIDC_PUBLIC_URL must be set", base = mapOf("oidc.clientId" to "synara"))
        assertOff("OIDC_CLIENT_ID must be set", "oidc.clientId" to " ")
        assertOff("must be set", base = mapOf("oidc.clientSecret" to "secret"))
        assertOff("must be set", base = mapOf("oidc.createAccounts" to "true"))
    }

    @Test
    fun `an invalid value is named`() {
        assertOff("OIDC_ISSUER \"http://auth.example.com\" must start with https://", "oidc.issuer" to "http://auth.example.com")
        assertOff("OIDC_ISSUER", "oidc.issuer" to "auth.example.com")
        assertOff("OIDC_ISSUER", "oidc.issuer" to "//auth.example.com")
        assertOff("OIDC_ISSUER", "oidc.issuer" to "https://auth.example.com/?x=1")
        assertOff("OIDC_PUBLIC_URL", "oidc.publicUrl" to "https://music.example.com/#x")
        assertOff("OIDC_PUBLIC_URL", "oidc.publicUrl" to "http://127.0.0.1.evil.example")
        assertOff("OIDC_PUBLIC_URL", "oidc.publicUrl" to "not a url")
        assertOff("OIDC_WEB_URLS \"http://music.example.com\"", "oidc.webUrls" to "https://a.example.com,http://music.example.com")
        assertOff("OIDC_SCOPES must contain openid", "oidc.scopes" to "profile")
        assertOff("OIDC_CREATE_ACCOUNTS", "oidc.createAccounts" to "yes")
        assertOff("unknown capability \"SING\"", "oidc.capabilityGroups" to "SING=choir")
        assertOff("no group for EDIT", "oidc.capabilityGroups" to "EDIT=")
        assertOff("no group for EDIT", "oidc.capabilityGroups" to "EDIT")
    }

    @Test
    fun `a password inside a url is not logged`() {
        assertOff("OIDC_ISSUER must not contain a user name", "oidc.issuer" to "https://user:hidden@auth.example.com")
        assertFalse("hidden" in errors().single())
    }

    @Test
    fun `http is accepted on loopback`() {
        listOf("http://127.0.0.1:9000", "http://localhost:9000", "http://[::1]:9000").forEach {
            assertEquals(it, parse("oidc.issuer" to it, "oidc.publicUrl" to it).oidc?.publicUrl)
        }
    }

    @Test
    fun `password login is read in any case`() {
        mapOf("everyone" to PasswordLogin.EVERYONE, "Admins" to PasswordLogin.ADMINS, "OFF" to PasswordLogin.OFF, "" to PasswordLogin.EVERYONE)
            .forEach { (value, expected) -> assertEquals(expected, parse("auth.passwordLogin" to value).passwordLogin) }
        assertTrue(errors().isEmpty())
    }

    @Test
    fun `an unknown password login value is reported and stays on`() {
        assertEquals(PasswordLogin.EVERYONE, parse("auth.passwordLogin" to "none").passwordLogin)
        assertContains(errors().single(), "PASSWORD_LOGIN must be everyone, admins or off, but is \"none\"")
    }

    @Test
    fun `password login stays on without a complete configuration`() {
        listOf("admins", "off").forEach { value ->
            log.list.clear()
            assertEquals(PasswordLogin.EVERYONE, parse("auth.passwordLogin" to value, base = emptyMap()).passwordLogin)
            assertContains(errors().single(), "PASSWORD_LOGIN is \"$value\"")
        }
        assertEquals(PasswordLogin.EVERYONE, parse("auth.passwordLogin" to "off", "oidc.issuer" to "").passwordLogin)
    }
}
