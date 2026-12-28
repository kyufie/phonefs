package com.kyufie.phonefs.ssh

import java.net.Inet6Address
import java.net.InetAddress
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
    fun `validateListenTarget accepts all five target syntaxes`() {
        assertEquals("127.0.0.1", ListenAddressValidator.validateListenTarget(" 127.0.0.1 ").getOrThrow())
        assertEquals("192.168.1.0/24", ListenAddressValidator.validateListenTarget("192.168.1.55/24").getOrThrow())
        assertEquals("100.64.0.0/10", ListenAddressValidator.validateListenTarget("100.64.0.0/10").getOrThrow())
        assertEquals("fd00:0:0:0:0:0:0:0/8", ListenAddressValidator.validateListenTarget("fd00::1/8").getOrThrow())
        assertEquals("@wlan0", ListenAddressValidator.validateListenTarget(" @wlan0 ").getOrThrow())
        assertEquals("192.168.1.42@wlan0", ListenAddressValidator.validateListenTarget("192.168.1.42@wlan0").getOrThrow())
        assertEquals("fe80:0:0:0:0:0:0:1@wlan0", ListenAddressValidator.validateListenTarget("[fe80::1]@wlan0").getOrThrow())
        assertEquals("192.168.1.0/24@wlan0", ListenAddressValidator.validateListenTarget("192.168.1.42/24@wlan0").getOrThrow())
        assertEquals("fe80:0:0:0:0:0:0:0/64@wlan0", ListenAddressValidator.validateListenTarget("fe80::/64@wlan0").getOrThrow())
    }

    @Test
    fun `validateListenTarget rejects invalid syntaxes and legacy percent scope`() {
        val invalidInputs = listOf(
            "",
            "   ",
            "wlan0",
            "localhost",
            "example.com",
            "@",
            "192.168.1.1@",
            "@@wlan0",
            "192.168.1.1@wlan0@eth0",
            "@bad iface",
            "@iface_name_too_long",
            "192.168.1.0/33",
            "192.168.1.0/-1",
            "fe80::/129",
            "192.168.1.0/",
            "/24",
            "192.168.1.0/24/1",
            "fe80::1%wlan0"
        )
        for (input in invalidInputs) {
            assertTrue("Expected failure for '$input'", ListenAddressValidator.validateListenTarget(input).isFailure)
        }
    }

    @Test
    fun `isPublicListenHost classifies loopback vs public targets`() {
        assertFalse(ListenAddressValidator.isPublicListenHost("127.0.0.1"))
        assertFalse(ListenAddressValidator.isPublicListenHost("127.0.0.2"))
        assertFalse(ListenAddressValidator.isPublicListenHost("::1"))
        assertFalse(ListenAddressValidator.isPublicListenHost("127.0.0.0/8"))
        assertFalse(ListenAddressValidator.isPublicListenHost("127.0.1.0/24"))
        assertFalse(ListenAddressValidator.isPublicListenHost("::1/128"))
        assertFalse(ListenAddressValidator.isPublicListenHost("@lo"))
        assertFalse(ListenAddressValidator.isPublicListenHost("127.0.0.1@lo"))

        assertTrue(ListenAddressValidator.isPublicListenHost("0.0.0.0"))
        assertTrue(ListenAddressValidator.isPublicListenHost("::"))
        assertTrue(ListenAddressValidator.isPublicListenHost("0.0.0.0/0"))
        assertTrue(ListenAddressValidator.isPublicListenHost("127.0.0.0/7"))
        assertTrue(ListenAddressValidator.isPublicListenHost("192.168.1.10"))
        assertTrue(ListenAddressValidator.isPublicListenHost("100.64.0.5"))
        assertTrue(ListenAddressValidator.isPublicListenHost("@wlan0"))
        assertTrue(ListenAddressValidator.isPublicListenHost("192.168.1.0/24"))
        assertTrue(ListenAddressValidator.isPublicListenHost("192.168.1.42@wlan0"))
        assertTrue(ListenAddressValidator.isPublicListenHost("fe80::1@wlan0"))
        assertTrue(ListenAddressValidator.isPublicListenHost("192.168.1.0/24@wlan0"))
    }

    @Test
    fun `requiresDynamicResolution skips wildcards and bare loopbacks`() {
        assertFalse(ListenAddressValidator.requiresDynamicResolution("127.0.0.1"))
        assertFalse(ListenAddressValidator.requiresDynamicResolution("127.0.0.2"))
        assertFalse(ListenAddressValidator.requiresDynamicResolution("::1"))
        assertFalse(ListenAddressValidator.requiresDynamicResolution("0.0.0.0"))
        assertFalse(ListenAddressValidator.requiresDynamicResolution("::"))

        assertTrue(ListenAddressValidator.requiresDynamicResolution("192.168.1.42"))
        assertTrue(ListenAddressValidator.requiresDynamicResolution("@wlan0"))
        assertTrue(ListenAddressValidator.requiresDynamicResolution("@lo"))
        assertTrue(ListenAddressValidator.requiresDynamicResolution("192.168.1.0/24"))
        assertTrue(ListenAddressValidator.requiresDynamicResolution("192.168.1.42@wlan0"))
        assertTrue(ListenAddressValidator.requiresDynamicResolution("192.168.1.0/24@wlan0"))
    }

    @Test
    fun `resolveAddresses resolves static loopback and wildcard without interfaces`() {
        assertEquals(
            listOf("127.0.0.1"),
            ListenAddressValidator.resolveAddresses("127.0.0.1", emptyList()).map { it.hostAddress }
        )
        assertEquals(
            listOf("0.0.0.0"),
            ListenAddressValidator.resolveAddresses("0.0.0.0", emptyList()).map { it.hostAddress }
        )
        assertTrue(ListenAddressValidator.resolveAddresses("192.168.1.42", emptyList()).isEmpty())
    }

    @Test
    fun `resolveAddresses handles interface, strict ip@iface, cidr, and link-local matching`() {
        val wlanV4 = InetAddress.getByName("192.168.1.42")
        val wlanV6 = InetAddress.getByName("2001:db8::42")
        val wlanLinkLocal = Inet6Address.getByAddress("fe80::1", InetAddress.getByName("fe80::1").address, 3)
        val tunV4 = InetAddress.getByName("100.64.0.5")
        val downV4 = InetAddress.getByName("192.168.1.99")
        val loV4 = InetAddress.getByName("127.0.0.1")

        val snapshot = listOf(
            InterfaceAddressEntry("lo", isUp = true, isLoopback = true, addresses = listOf(loV4)),
            InterfaceAddressEntry("wlan0", isUp = true, isLoopback = false, addresses = listOf(wlanV6, wlanLinkLocal, wlanV4)),
            InterfaceAddressEntry("tun0", isUp = true, isLoopback = false, addresses = listOf(tunV4)),
            InterfaceAddressEntry("eth0", isUp = false, isLoopback = false, addresses = listOf(downV4))
        )

        // @wlan0 binds all non-link-local IPv4 + IPv6 on wlan0
        assertEquals(
            listOf("192.168.1.42", "2001:db8:0:0:0:0:0:42"),
            ListenAddressValidator.resolveAddresses("@wlan0", snapshot).map { it.hostAddress }
        )

        // fe80::1@wlan0 binds the scoped link-local address on wlan0
        val resolvedLinkLocal = ListenAddressValidator.resolveAddresses("fe80::1@wlan0", snapshot)
        assertEquals(1, resolvedLinkLocal.size)
        assertTrue(resolvedLinkLocal.first().isLinkLocalAddress)
        assertEquals(3, (resolvedLinkLocal.first() as Inet6Address).scopeId)

        // fe80::1@tun0 does not match wlan0's link-local address
        assertTrue(ListenAddressValidator.resolveAddresses("fe80::1@tun0", snapshot).isEmpty())

        // CIDR matches across up non-loopback interfaces, ignores down eth0
        assertEquals(
            listOf("192.168.1.42"),
            ListenAddressValidator.resolveAddresses("192.168.1.0/24", snapshot).map { it.hostAddress }
        )
        assertEquals(
            listOf("100.64.0.5"),
            ListenAddressValidator.resolveAddresses("100.64.0.0/10", snapshot).map { it.hostAddress }
        )
        assertTrue(ListenAddressValidator.resolveAddresses("192.168.1.0/24@tun0", snapshot).isEmpty())

        // Explicit @lo matches loopback
        assertEquals(
            listOf("127.0.0.1"),
            ListenAddressValidator.resolveAddresses("@lo", snapshot).map { it.hostAddress }
        )
    }

    @Test
    fun `listActiveInterfaceOptions groups addresses per active non-loopback interface`() {
        val snapshot = listOf(
            InterfaceAddressEntry(
                "lo",
                isUp = true,
                isLoopback = true,
                addresses = listOf(InetAddress.getByName("127.0.0.1"))
            ),
            InterfaceAddressEntry(
                "wlan0",
                isUp = true,
                isLoopback = false,
                addresses = listOf(
                    InetAddress.getByName("2001:db8::42"),
                    InetAddress.getByName("fe80::1"),
                    InetAddress.getByName("192.168.1.42")
                )
            ),
            InterfaceAddressEntry(
                "eth0",
                isUp = false,
                isLoopback = false,
                addresses = listOf(InetAddress.getByName("10.0.0.2"))
            ),
            InterfaceAddressEntry(
                "rmnet0",
                isUp = true,
                isLoopback = false,
                addresses = listOf(InetAddress.getByName("fe80::2"))
            )
        )

        val options = ListenAddressValidator.listActiveInterfaceOptions(snapshot)
        assertEquals(
            listOf(
                NetworkInterfaceOption(
                    interfaceName = "wlan0",
                    addresses = listOf("192.168.1.42", "2001:db8:0:0:0:0:0:42")
                )
            ),
            options
        )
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
