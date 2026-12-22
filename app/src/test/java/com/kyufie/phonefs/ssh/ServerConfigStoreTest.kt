package com.kyufie.phonefs.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerConfigStoreTest {

    @Test
    fun `defaults are localhost and port 2222`() {
        val config = ServerListenConfig()
        assertEquals("127.0.0.1", config.host)
        assertEquals(2222, config.port)
        assertEquals("127.0.0.1", PhoneFsSshServer.DEFAULT_HOST)
        assertEquals(2222, PhoneFsSshServer.DEFAULT_PORT)
    }

    @Test
    fun `normalizeIpLiteral accepts valid IPv4 and IPv6 literals`() {
        assertEquals("127.0.0.1", ListenAddressValidator.normalizeIpLiteral(" 127.0.0.1 "))
        assertEquals("0.0.0.0", ListenAddressValidator.normalizeIpLiteral("0.0.0.0"))
        assertEquals("192.168.1.42", ListenAddressValidator.normalizeIpLiteral("192.168.1.42"))
        assertEquals("0:0:0:0:0:0:0:1", ListenAddressValidator.normalizeIpLiteral("[::1]"))
        assertEquals("0:0:0:0:0:0:0:0", ListenAddressValidator.normalizeIpLiteral("::"))
    }

    @Test
    fun `normalizeIpLiteral rejects hostnames and invalid IP addresses`() {
        assertNull(ListenAddressValidator.normalizeIpLiteral(""))
        assertNull(ListenAddressValidator.normalizeIpLiteral("localhost"))
        assertNull(ListenAddressValidator.normalizeIpLiteral("example.com"))
        assertNull(ListenAddressValidator.normalizeIpLiteral("256.0.0.1"))
        assertNull(ListenAddressValidator.normalizeIpLiteral("1.2.3"))
        assertNull(ListenAddressValidator.normalizeIpLiteral("not::an::ip::addr"))
    }

    @Test
    fun `isPublicListenHost classifies loopback vs public addresses`() {
        assertFalse(ListenAddressValidator.isPublicListenHost("127.0.0.1"))
        assertFalse(ListenAddressValidator.isPublicListenHost("127.0.0.2"))
        assertFalse(ListenAddressValidator.isPublicListenHost("::1"))

        assertTrue(ListenAddressValidator.isPublicListenHost("0.0.0.0"))
        assertTrue(ListenAddressValidator.isPublicListenHost("::"))
        assertTrue(ListenAddressValidator.isPublicListenHost("192.168.1.10"))
        assertTrue(ListenAddressValidator.isPublicListenHost("100.64.0.5"))
    }

    @Test
    fun `isAllInterfacesHost matches IPv4 and IPv6 wildcard addresses`() {
        assertTrue(ListenAddressValidator.isAllInterfacesHost("0.0.0.0"))
        assertTrue(ListenAddressValidator.isAllInterfacesHost("::"))
        assertFalse(ListenAddressValidator.isAllInterfacesHost("127.0.0.1"))
        assertFalse(ListenAddressValidator.isAllInterfacesHost("192.168.1.10"))
    }

    @Test
    fun `validatePort enforces unprivileged port range`() {
        assertEquals(2222, ListenAddressValidator.validatePort("2222").getOrThrow())
        assertEquals(1024, ListenAddressValidator.validatePort(" 1024 ").getOrThrow())
        assertEquals(65535, ListenAddressValidator.validatePort("65535").getOrThrow())

        assertTrue(ListenAddressValidator.validatePort("").isFailure)
        assertTrue(ListenAddressValidator.validatePort("abc").isFailure)
        assertTrue(ListenAddressValidator.validatePort("22").isFailure)
        assertTrue(ListenAddressValidator.validatePort("1023").isFailure)
        assertTrue(ListenAddressValidator.validatePort("65536").isFailure)
    }
}
