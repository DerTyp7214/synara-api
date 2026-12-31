package dev.dertyp.proxy

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TrustedProxiesLogTest {
    private val logger = LoggerFactory.getLogger("TrustedProxies") as Logger
    private val log = ListAppender<ILoggingEvent>()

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

    @Test
    fun `an unlisted local proxy is named once`() {
        val trustedProxies = TrustedProxies.parse("")
        trustedProxies.clientAddress("127.0.0.1", emptyList())
        trustedProxies.clientAddress("203.0.113.1", listOf("203.0.113.9"))
        assertTrue(log.list.isEmpty())

        listOf("172.17.0.1", "127.0.0.1", "::1").forEach { trustedProxies.clientAddress(it, listOf("203.0.113.9")) }
        val warning = log.list.single()
        assertEquals(Level.WARN, warning.level)
        assertContains(warning.formattedMessage, "172.17.0.1")
        assertContains(warning.formattedMessage, "TRUSTED_PROXIES")
    }

    @Test
    fun `every kind of local peer gives the warning`() {
        listOf("127.0.0.1", "::1", "10.0.0.1", "192.168.1.1", "fe80::1%eth0", "fd00::1").forEach {
            log.list.clear()
            TrustedProxies.parse(null).clientAddress(it, listOf("203.0.113.9"))
            assertEquals(1, log.list.size, it)
        }
    }

    @Test
    fun `a configured list gives no warning and invalid entries are named`() {
        TrustedProxies.parse("10.0.0.1, proxy.example, 10.0.0.0/40").clientAddress("127.0.0.1", listOf("203.0.113.9"))
        assertEquals(listOf(Level.ERROR, Level.ERROR), log.list.map { it.level })
        assertContains(log.list[0].formattedMessage, "proxy.example")
        assertContains(log.list[1].formattedMessage, "10.0.0.0/40")
    }
}
