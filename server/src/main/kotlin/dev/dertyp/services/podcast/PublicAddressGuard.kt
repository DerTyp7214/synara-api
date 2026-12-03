package dev.dertyp.services.podcast

import okhttp3.Dns
import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import javax.net.SocketFactory

fun isPublicAddress(address: InetAddress): Boolean {
    if (
        address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress ||
        address.isAnyLocalAddress || address.isMulticastAddress
    ) return false

    val bytes = address.address
    return when (address) {
        is Inet4Address -> isPublicIpv4(bytes)
        is Inet6Address -> isPublicIpv6(bytes)
        else -> false
    }
}

private fun isPublicIpv4(bytes: ByteArray): Boolean {
    val first = bytes[0].toInt() and 0xFF
    val second = bytes[1].toInt() and 0xFF
    val third = bytes[2].toInt() and 0xFF
    return when {
        first == 0 -> false
        first == 10 -> false
        first == 127 -> false
        first == 100 && second and 0xC0 == 64 -> false
        first == 169 && second == 254 -> false
        first == 172 && second and 0xF0 == 16 -> false
        first == 192 && second == 168 -> false
        first == 192 && second == 0 && third == 0 -> false
        first == 198 && second and 0xFE == 18 -> false
        first >= 224 -> false
        else -> true
    }
}

private val NAT64_PREFIX = byteArrayOf(0x00, 0x64, 0xFF.toByte(), 0x9B.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)

private fun isPublicIpv6(bytes: ByteArray): Boolean {
    val first = bytes[0].toInt() and 0xFF
    if (first and 0xFE == 0xFC) return false

    val embedsIpv4 = (0 until 10).all { bytes[it] == 0.toByte() } &&
        (bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte() || bytes[10] == 0.toByte() && bytes[11] == 0.toByte())
    val nat64 = (0 until 12).all { bytes[it] == NAT64_PREFIX[it] }
    if (embedsIpv4 || nat64) return isPublicIpv4(bytes.copyOfRange(12, 16))

    return true
}

object PublicAddressDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = Dns.SYSTEM.lookup(hostname)
        if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) {
            throw UnknownHostException("Host resolves to a non public address: $hostname")
        }
        return addresses
    }
}

object PublicAddressSocketFactory : SocketFactory() {
    override fun createSocket(): Socket = PublicAddressSocket()

    override fun createSocket(host: String, port: Int): Socket =
        PublicAddressSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        PublicAddressSocket().apply {
            bind(InetSocketAddress(localHost, localPort))
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        PublicAddressSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        PublicAddressSocket().apply {
            bind(InetSocketAddress(localAddress, localPort))
            connect(InetSocketAddress(address, port))
        }
}

private class PublicAddressSocket : Socket() {
    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val address = (endpoint as? InetSocketAddress)?.address
        if (address == null || !isPublicAddress(address)) {
            throw ConnectException("Refusing to connect to a non public address: $endpoint")
        }
        super.connect(endpoint, timeout)
    }
}
