package com.clientintake.coreapi.ratelimit

import io.micronaut.context.annotation.Context
import io.micronaut.context.annotation.Requires
import io.micronaut.context.annotation.Value
import io.micronaut.context.exceptions.ConfigurationException
import io.micronaut.http.HttpRequest
import io.netty.util.NetUtil
import java.net.InetAddress

/** Parses an IP address literal only: never a host name, so no DNS lookup. Null if [text] isn't one. */
internal fun parseIpLiteral(text: String): InetAddress? = NetUtil.createInetAddressFromIpAddressString(text.trim())

/** An address range such as `10.0.0.0/8` or `fd00::/8`. A bare address is the range holding only itself. */
class CidrBlock private constructor(
    private val network: ByteArray,
    private val prefixLength: Int,
) {
    operator fun contains(address: InetAddress): Boolean {
        val bytes = address.address
        if (bytes.size != network.size) return false
        val fullBytes = prefixLength / 8
        for (i in 0 until fullBytes) if (bytes[i] != network[i]) return false
        val remainingBits = prefixLength % 8
        if (remainingBits == 0) return true
        val mask = (0xFF shl (8 - remainingBits)) and 0xFF
        return (bytes[fullBytes].toInt() and mask) == (network[fullBytes].toInt() and mask)
    }

    companion object {
        fun parse(text: String): CidrBlock {
            val address = parseIpLiteral(text.substringBefore('/')) ?: throw ConfigurationException("Not an IP range: $text")
            val bits = address.address.size * 8
            val prefixLength =
                if ('/' in text) {
                    text
                        .substringAfter('/')
                        .trim()
                        .toIntOrNull()
                        ?.takeIf { it in 0..bits }
                        ?: throw ConfigurationException("Not an IP range: $text")
                } else {
                    bits
                }
            return CidrBlock(address.address, prefixLength)
        }
    }
}

/**
 * The client's IP address, for per-IP rate limits (PRI-22). The forwarded header ([header], e.g. `X-Forwarded-For`)
 * is believed only when the connection comes from a trusted proxy (`TRUSTED_PROXIES`, the load balancer's ranges).
 * Then the client is the right-most address in the header that isn't a trusted proxy: anything left of it was written
 * by the client and can be spoofed. Otherwise the connection's own address is the client.
 *
 * IP addresses are personal information: use them as keys, never log them.
 */
@Context // A bad TRUSTED_PROXIES value stops startup.
@Requires(notEnv = ["worker"])
class ClientIpResolver(
    @Value("\${client-ip.header}") private val header: String,
    @Value("\${client-ip.trusted-proxies:}") trustedProxies: String,
) {
    private val trusted =
        trustedProxies
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map(CidrBlock::parse)

    fun resolve(request: HttpRequest<*>): String {
        val peer = request.remoteAddress.address ?: return "unknown"
        return resolve(peer, request.headers.getAll(header)).hostAddress
    }

    internal fun resolve(
        peer: InetAddress,
        forwardedValues: List<String>,
    ): InetAddress {
        if (!isTrusted(peer)) return peer
        val hops = forwardedValues.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
        var client = peer
        for (hop in hops.asReversed()) {
            // A trusted proxy wrote this entry, so it is the address that proxy saw. Stop at anything unparseable.
            client = parseIpLiteral(hop) ?: return client
            if (!isTrusted(client)) return client
        }
        return client
    }

    private fun isTrusted(address: InetAddress) = trusted.any { address in it }
}
