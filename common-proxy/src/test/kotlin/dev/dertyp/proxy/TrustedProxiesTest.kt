package dev.dertyp.proxy

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrustedProxiesTest {
    private fun address(trusted: String?, peer: String, vararg forwardedFor: String): String =
        TrustedProxies.parse(trusted).clientAddress(peer, forwardedFor.toList())

    @Test
    fun `without a list the peer counts`() {
        listOf(null, "", " ", ",").forEach { trusted ->
            assertEquals("127.0.0.1", address(trusted, "127.0.0.1", "203.0.113.9"))
            assertEquals("198.51.100.1", address(trusted, "198.51.100.1", "203.0.113.9"))
        }
    }

    @Test
    fun `only a peer on the list speaks for its clients`() {
        assertEquals("203.0.113.9", address("127.0.0.1", "127.0.0.1", "203.0.113.9"))
        assertEquals("127.0.0.2", address("127.0.0.1", "127.0.0.2", "203.0.113.9"))
        assertEquals("127.0.0.1", address("127.0.0.1", "127.0.0.1"))
    }

    @Test
    fun `ranges match by their prefix`() {
        assertEquals("203.0.113.9", address("10.1.0.0/16", "10.1.255.255", "203.0.113.9"))
        assertEquals("10.2.0.0", address("10.1.0.0/16", "10.2.0.0", "203.0.113.9"))
        assertEquals("203.0.113.9", address("10.1.2.3/16", "10.1.0.1", "203.0.113.9"))
        assertEquals("203.0.113.9", address("172.16.0.0/12", "172.31.0.1", "203.0.113.9"))
        assertEquals("172.32.0.1", address("172.16.0.0/12", "172.32.0.1", "203.0.113.9"))
        assertEquals("203.0.113.9", address("2001:db8::/33", "2001:db8:7fff::1", "203.0.113.9"))
        assertEquals("2001:db8:8000::1", address("2001:db8::/33", "2001:db8:8000::1", "203.0.113.9"))
        assertEquals("203.0.113.9", address(" 192.0.2.1 , ::1 ", "0:0:0:0:0:0:0:1", "203.0.113.9"))
        assertEquals("fe80::1%eth0", address("fe80::/11", "fe80::1%eth0"))
        assertEquals("203.0.113.9", address("fe80::/10", "fe80::1%eth0", "203.0.113.9"))
    }

    @Test
    fun `an IPv4 range never matches IPv6 and the other way round`() {
        assertEquals("::1", address("0.0.0.0/0", "::1", "203.0.113.9"))
        assertEquals("127.0.0.1", address("::/0", "127.0.0.1", "203.0.113.9"))
    }

    @Test
    fun `mapped IPv6 is the IPv4 address in it`() {
        assertEquals("203.0.113.9", address("127.0.0.1", "::ffff:127.0.0.1", "203.0.113.9"))
        assertEquals("203.0.113.9", address("::ffff:127.0.0.1", "127.0.0.1", "203.0.113.9"))
        assertEquals("203.0.113.9", address("::ffff:10.0.0.0/104", "10.9.9.9", "203.0.113.9"))
        assertEquals("11.0.0.1", address("::ffff:10.0.0.0/104", "11.0.0.1", "203.0.113.9"))
        assertEquals("203.0.113.9", address("127.0.0.1", "127.0.0.1", "::ffff:203.0.113.9"))
        assertEquals("203.0.113.9", address("127.0.0.1, 10.0.0.1", "127.0.0.1", "203.0.113.9, ::ffff:10.0.0.1"))
    }

    @Test
    fun `the rightmost address that is not trusted wins over all header lines`() {
        val trusted = "127.0.0.1, 10.0.0.0/8"
        assertEquals("198.51.100.4", address(trusted, "127.0.0.1", "203.0.113.9, 198.51.100.4"))
        assertEquals("198.51.100.4", address(trusted, "127.0.0.1", "203.0.113.9, 198.51.100.4, 10.0.0.7,10.0.0.8"))
        assertEquals("198.51.100.4", address(trusted, "127.0.0.1", "203.0.113.9", "198.51.100.4", "10.0.0.7"))
        assertEquals("198.51.100.4", address(trusted, "127.0.0.1", "203.0.113.9, 198.51.100.4,", " , "))
    }

    @Test
    fun `without a usable address the peer counts`() {
        listOf(
            "", ",", "10.0.0.7", "unknown", "localhost", "example.com", "203.0.113.9:4711", "[2001:db8::1]", "[2001:db8::1]:443",
            "2001:db8::1%eth0", "203.0.113", "203.0.113.256", "3405803785", "0xCB007109", "\"203.0.113.9\"", ":", ":::", "1:2:3",
            "203.0.113.9, unknown", "203.0.113.9, unknown, 10.0.0.7",
        ).forEach { assertEquals("127.0.0.1", address("127.0.0.1, 10.0.0.0/8", "127.0.0.1", it), it) }
    }

    @Test
    fun `an IPv6 client is written in one form`() {
        assertEquals(
            address("127.0.0.1", "127.0.0.1", "2001:DB8::1"),
            address("127.0.0.1", "127.0.0.1", "2001:0db8:0:0:0:0:0:1"),
        )
    }

    @Test
    fun `invalid entries are ignored and the others stay`() {
        val trusted = "localhost, 10.0.0.0/33, 10.0.0.0/-1, 10.0.0.0/, 10.0.0.0/8/8, ::1/129, ::ffff:10.0.0.0/95, 10.0.0.256, proxy.example, 127.0.0.1"
        assertEquals("203.0.113.9", address(trusted, "127.0.0.1", "203.0.113.9"))
        listOf("10.0.0.1", "::1", "localhost").forEach { assertEquals(it, address(trusted, it, "203.0.113.9")) }
    }

    @Test
    fun `only addresses are parsed and never host names`() {
        listOf("localhost", "example.com", "a", "beef", "", " ", "1", "1.2.3", "1.2.3.4.5", "[::1]", "::1%1").forEach {
            assertNull(IpLiteral.parse(it), it)
        }
        assertEquals("127.0.0.1", IpLiteral.parse("127.0.0.1")?.hostAddress)
        assertEquals("127.0.0.1", IpLiteral.parse("::ffff:127.0.0.1")?.hostAddress)
        assertEquals("0:0:0:0:0:0:0:1", IpLiteral.parse("::1")?.hostAddress)
    }
}
