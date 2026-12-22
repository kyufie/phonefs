package com.kyufie.phonefs.ssh

import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.common.util.OsUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AuthorizedKeyStoreTest {

    @Test
    fun `parse ed25519 and rsa authorized keys`() {
        OsUtils.setAndroid(true)
        val ed25519 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl test@host"
        val entry = AuthorizedKeyEntry.parseAuthorizedKeyEntry(ed25519)
        assertNotNull(entry)
        val pub = entry.resolvePublicKey(null, PublicKeyEntryResolver.FAILING)
        assertNotNull(pub)
    }

    @Test
    fun `parse restricted authorized key`() {
        OsUtils.setAndroid(true)
        val restricted = "no-pty,command=\"cat /battery/capacity\" ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl test@host"
        val entry = AuthorizedKeyEntry.parseAuthorizedKeyEntry(restricted)
        assertNotNull(entry)
        val pub = entry.resolvePublicKey(null, PublicKeyEntryResolver.FAILING)
        assertNotNull(pub)
    }

    @Test
    fun `add and remove individual authorized key lines`() {
        OsUtils.setAndroid(true)
        val tempDir = Files.createTempDirectory("phonefs-keys").toFile()
        try {
            val store = AuthorizedKeyStore(File(tempDir, "authorized_keys"))
            val key1 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl first@host"
            val key2 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl second@host"

            assertTrue(store.addKeyLine(key1).isSuccess)
            assertTrue(store.addKeyLine(key2).isSuccess)
            assertEquals(listOf(key1, key2), store.getKeyLines())

            assertTrue(store.removeKeyLine(key1))
            assertEquals(listOf(key2), store.getKeyLines())
            assertFalse(store.removeKeyLine(key1))

            assertTrue(store.removeKeyLine(key2))
            assertEquals(emptyList<String>(), store.getKeyLines())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `add and remove named authorized keys`() {
        OsUtils.setAndroid(true)
        val tempDir = Files.createTempDirectory("phonefs-keys").toFile()
        try {
            val keysFile = File(tempDir, "authorized_keys")
            val store = AuthorizedKeyStore(keysFile)
            val key1 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl first@host"
            val key2 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl second@host"
            val key3 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl third@host"

            assertTrue(store.addKeyLine(key1, "Laptop").isSuccess)
            assertTrue(store.addKeyLine(key2, "  ").isSuccess)
            assertTrue(store.addKeyLine(key3, null).isSuccess)

            assertEquals(
                listOf(
                    AuthorizedKeyItem(key1, "Laptop"),
                    AuthorizedKeyItem(key2, null),
                    AuthorizedKeyItem(key3, null)
                ),
                store.getKeyItems()
            )
            assertEquals(listOf(key1, key2, key3), store.getKeyLines())

            assertTrue(store.removeKeyLine(key1))
            assertEquals(
                listOf(
                    AuthorizedKeyItem(key2, null),
                    AuthorizedKeyItem(key3, null)
                ),
                store.getKeyItems()
            )
            assertFalse(keysFile.readText().contains("Laptop"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `reject duplicate key line or duplicate key name`() {
        OsUtils.setAndroid(true)
        val tempDir = Files.createTempDirectory("phonefs-keys").toFile()
        try {
            val store = AuthorizedKeyStore(File(tempDir, "authorized_keys"))
            val key1 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl first@host"
            val key2 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl second@host"

            assertTrue(store.addKeyLine(key1, "Work").isSuccess)

            val emptyKey = store.addKeyLine("   ")
            assertTrue(emptyKey.isFailure)
            assertTrue(emptyKey.exceptionOrNull() is AddKeyException.EmptyKeyException)

            val dupKey = store.addKeyLine(key1, "Other")
            assertTrue(dupKey.isFailure)
            assertTrue(dupKey.exceptionOrNull() is AddKeyException.DuplicateKeyException)

            val dupName = store.addKeyLine(key2, "Work")
            assertTrue(dupName.isFailure)
            assertTrue(dupName.exceptionOrNull() is AddKeyException.DuplicateKeyNameException)

            assertEquals(listOf(AuthorizedKeyItem(key1, "Work")), store.getKeyItems())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
