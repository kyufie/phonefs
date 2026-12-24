package com.kyufie.phonefs.ssh

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyLineTest {
    private val key = "ssh-ed25519 AAAAC3Nz a comment"

    @Test
    fun `parse options with quoted commas and spaces`() {
        val line = "restrict,command=\"cat /a,b\",phonefs-allow=\"r:/a,w:/b\" $key"
        val parsed = KeyLine.parse(line)
        assertEquals(key, parsed.key)
        assertEquals("cat /a,b", parsed.value("command"))
        assertEquals("r:/a,w:/b", parsed.value("phonefs-allow"))
        assertEquals(line, parsed.toString())
    }

    @Test
    fun `edit shell and values`() {
        val parsed = KeyLine.parse("restrict,no-port-forwarding $key")
        assertEquals("no-port-forwarding $key", parsed.withShell(true).toString())
        assertEquals(parsed, parsed.withShell(false))
        assertEquals("no-shell $key", KeyLine.parse(key).withShell(false).toString())
        val scoped = KeyLine.parse(key).withValue("phonefs-allow", "r:/")
        assertEquals("phonefs-allow=\"r:/\" $key", scoped.toString())
        assertEquals(key, scoped.withValue("phonefs-allow", null).toString())
    }

    @Test
    fun `access ignores the comment`() {
        assertEquals(KeyLine.parse(key).access(), KeyLine.parse("ssh-ed25519 AAAAC3Nz other").access())
    }
}
