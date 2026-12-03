package dev.dertyp.services.podcast

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

class PublicAddressGuardTest {

    @ParameterizedTest
    @ValueSource(
        strings = [
            "0.0.0.0", "0.1.2.3", "10.0.0.1", "127.0.0.1", "127.8.8.8", "100.64.0.1", "100.127.255.254",
            "169.254.169.254", "172.16.0.1", "172.31.255.255", "192.168.1.1", "192.0.0.8", "198.18.0.1",
            "198.19.255.255", "224.0.0.1", "240.0.0.1", "255.255.255.255",
            "::", "::1", "fe80::1", "fec0::1", "fc00::1", "fd12:3456::1", "ff02::1",
            "::ffff:127.0.0.1", "::ffff:10.1.2.3", "::ffff:100.64.0.1", "64:ff9b::a00:1", "64:ff9b::7f00:1",
        ]
    )
    fun `internal addresses are not public`(address: String) {
        assertEquals(false, isPublicAddress(InetAddress.getByName(address)), address)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "1.1.1.1", "8.8.8.8", "100.63.255.255", "100.128.0.1", "172.15.255.255", "172.32.0.1",
            "192.0.1.1", "198.17.255.255", "198.20.0.1", "223.255.255.255",
            "2606:4700:4700::1111", "2001:4860:4860::8888", "::ffff:8.8.8.8", "64:ff9b::808:808",
        ]
    )
    fun `public addresses are public`(address: String) {
        assertEquals(true, isPublicAddress(InetAddress.getByName(address)), address)
    }

    @Test
    fun `the dns refuses names and literals that resolve internally`() {
        assertThrows<UnknownHostException> { PublicAddressDns.lookup("localhost") }
        assertThrows<UnknownHostException> { PublicAddressDns.lookup("127.0.0.1") }
        assertThrows<UnknownHostException> { PublicAddressDns.lookup("10.0.0.1") }
        assertEquals(listOf(InetAddress.getByName("8.8.8.8")), PublicAddressDns.lookup("8.8.8.8"))
    }

    @Test
    fun `a connection to an internal ip literal is refused before any packet is sent`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 500
            val client = OkHttpClient.Builder()
                .dns(PublicAddressDns)
                .socketFactory(PublicAddressSocketFactory)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            try {
                val request = Request.Builder().url("http://127.0.0.1:${server.localPort}/api.json").build()
                val error = assertThrows<IOException> { client.newCall(request).execute().close() }
                val messages = generateSequence<Throwable>(error) { it.cause }.map { it.message.orEmpty() }.toList()
                assertTrue(messages.any { it.contains("non public address") }, messages.toString())
                assertThrows<SocketTimeoutException> { server.accept().close() }
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun `the socket factory refuses internal targets on every create path`() {
        val loopback = InetAddress.getLoopbackAddress()
        assertThrows<ConnectException> { PublicAddressSocketFactory.createSocket(loopback, 80) }
        assertThrows<ConnectException> { PublicAddressSocketFactory.createSocket("10.0.0.1", 80) }
        PublicAddressSocketFactory.createSocket().use { socket ->
            assertThrows<ConnectException> { socket.connect(InetSocketAddress("100.64.0.1", 80), 10_000) }
        }
    }
}
