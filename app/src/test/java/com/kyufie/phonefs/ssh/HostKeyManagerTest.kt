package com.kyufie.phonefs.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostKeyManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `getSha256Fingerprint returns stable SHA256 fingerprint across calls`() {
        val manager = HostKeyManager(tempFolder.root)

        val first = manager.getSha256Fingerprint()
        val second = manager.getSha256Fingerprint()

        assertTrue(first.startsWith("SHA256:"))
        assertEquals(first, second)
    }

    @Test
    fun `regenerateKeyPair creates new key with different fingerprint`() {
        val manager = HostKeyManager(tempFolder.root)

        val original = manager.getSha256Fingerprint()
        val regenerated = manager.regenerateKeyPair()

        assertTrue(regenerated.startsWith("SHA256:"))
        assertNotEquals(original, regenerated)
        assertEquals(regenerated, manager.getSha256Fingerprint())
    }
}
