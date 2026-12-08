package com.clientintake.coreapi.ratelimit

import io.micronaut.context.exceptions.ConfigurationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ClientIpResolverTest {
    private val behindProxies = ClientIpResolver("X-Forwarded-For", "10.0.0.0/8, 192.168.1.5, fd00::/8")

    private fun ip(text: String) = parseIpLiteral(text)!!

    private fun ClientIpResolver.client(
        peer: String,
        vararg forwarded: String,
    ) = resolve(ip(peer), forwarded.toList()).hostAddress

    @Test
    fun `the forwarded header is ignored when the connection isn't from a trusted proxy`() {
        assertEquals("203.0.113.7", behindProxies.client("203.0.113.7", "198.51.100.1"))
        assertEquals("127.0.0.1", ClientIpResolver("X-Forwarded-For", "").client("127.0.0.1", "198.51.100.1"))
    }

    @Test
    fun `behind a trusted proxy the client is the right-most untrusted address`() {
        assertEquals("198.51.100.1", behindProxies.client("10.1.2.3", "198.51.100.1"))
        // Entries left of the one our proxy wrote come from the client and are ignored.
        assertEquals("198.51.100.1", behindProxies.client("10.1.2.3", "1.2.3.4, 5.6.7.8, 198.51.100.1"))
        // Trusted hops (a chain of our own proxies) are skipped, also across repeated header lines.
        assertEquals("198.51.100.1", behindProxies.client("10.1.2.3", "1.2.3.4, 198.51.100.1", "192.168.1.5, 10.9.9.9"))
    }

    @Test
    fun `without a usable forwarded address the proxy's own address is used`() {
        assertEquals("10.1.2.3", behindProxies.client("10.1.2.3"))
        assertEquals("10.1.2.3", behindProxies.client("10.1.2.3", "not-an-ip"))
        // A host name is never looked up.
        assertEquals("10.1.2.3", behindProxies.client("10.1.2.3", "localhost"))
        // Garbage left of a good entry doesn't matter: the walk stops at the first untrusted address.
        assertEquals("198.51.100.1", behindProxies.client("10.1.2.3", "junk, 198.51.100.1"))
    }

    @Test
    fun `IPv6 addresses and ranges work`() {
        assertEquals("2001:db8:0:0:0:0:0:1", behindProxies.client("fd12::1", "2001:db8::1"))
        assertEquals("2001:db8:0:0:0:0:0:2", behindProxies.client("2001:db8::2", "198.51.100.1"))
    }

    @Test
    fun `address ranges match on their prefix`() {
        val range = CidrBlock.parse("192.168.0.0/23")
        assertTrue(ip("192.168.1.255") in range)
        assertFalse(ip("192.168.2.0") in range)
        assertFalse(ip("::1") in range)
        assertTrue(ip("8.8.8.8") in CidrBlock.parse("0.0.0.0/0"))
        assertTrue(ip("192.168.1.5") in CidrBlock.parse("192.168.1.5"))
        assertFalse(ip("192.168.1.6") in CidrBlock.parse("192.168.1.5"))
    }

    @Test
    fun `a bad trusted proxy range stops startup`() {
        for (bad in listOf("10.0.0.0/33", "proxy.example", "10.0.0.0/x", "300.1.1.1")) {
            assertThrows<ConfigurationException>(bad) { ClientIpResolver("X-Forwarded-For", bad) }
        }
    }

    @Test
    fun `only IP literals parse`() {
        assertNull(parseIpLiteral("example.com"))
        assertEquals("203.0.113.9", parseIpLiteral(" 203.0.113.9 ")!!.hostAddress)
    }
}
