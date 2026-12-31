package dev.dertyp.proxy

import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

private val logger = LoggerFactory.getLogger("TrustedProxies")

object IpLiteral {
    private val literal = Regex("""\d{1,3}(\.\d{1,3}){3}|[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*""")

    fun parse(text: String): InetAddress? {
        if (!literal.matches(text)) return null
        return try {
            InetAddress.ofLiteral(text)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun parsePeer(address: String): InetAddress? = parse(address.substringBefore('%'))
}

private class IpRange(network: InetAddress, prefixLength: Int) {
    private val size = network.address.size
    private val hostBits = size * Byte.SIZE_BITS - prefixLength
    private val prefix = prefixOf(network)

    operator fun contains(address: InetAddress): Boolean = address.address.size == size && prefixOf(address) == prefix

    private fun prefixOf(address: InetAddress): BigInteger = BigInteger(1, address.address).shiftRight(hostBits)

    companion object {
        private const val IPV4_BITS = 32
        private const val IPV6_BITS = 128

        fun parse(text: String): IpRange? {
            val address = IpLiteral.parse(text.substringBefore('/')) ?: return null
            val bits = address.address.size * Byte.SIZE_BITS
            if ('/' !in text) return IpRange(address, bits)
            val writtenBits = if (':' in text) IPV6_BITS else IPV4_BITS
            val prefixLength = text.substringAfter('/').toIntOrNull()?.minus(writtenBits - bits)
            return prefixLength?.takeIf { it in 0..bits }?.let { IpRange(address, it) }
        }
    }
}

class TrustedProxies private constructor(private val ranges: List<IpRange>) {
    private val hinted = AtomicBoolean(false)

    fun clientAddress(peerAddress: String, forwardedFor: List<String>): String {
        if (forwardedFor.isEmpty()) return peerAddress
        val peer = IpLiteral.parsePeer(peerAddress) ?: return peerAddress
        if (ranges.isEmpty()) {
            if (isLocal(peer) && hinted.compareAndSet(false, true)) {
                logger.warn(
                    "A request from {} carries X-Forwarded-For, but {} is empty. If a reverse proxy runs at that address, " +
                        "add the address to {}, otherwise all its clients count as one address",
                    peerAddress, VARIABLE, VARIABLE
                )
            }
            return peerAddress
        }
        if (!isTrusted(peer)) return peerAddress
        return forwardedFor
            .flatMap { it.split(',') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map(IpLiteral::parse)
            .lastOrNull { it == null || !isTrusted(it) }
            ?.hostAddress
            ?: peerAddress
    }

    private fun isTrusted(address: InetAddress): Boolean = ranges.any { address in it }

    private fun isLocal(address: InetAddress): Boolean =
        address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress ||
            (address is Inet6Address && address in uniqueLocal)

    companion object {
        const val VARIABLE = "TRUSTED_PROXIES"
        private val uniqueLocal = IpRange(InetAddress.ofLiteral("fc00::"), 7)

        fun parse(value: String?): TrustedProxies = TrustedProxies(
            value.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { entry ->
                IpRange.parse(entry).also {
                    if (it == null) logger.error("{} contains \"{}\", which is no IP address or CIDR range. The entry is ignored", VARIABLE, entry)
                }
            }
        )
    }
}
