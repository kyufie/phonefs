package com.kyufie.phonefs.ssh

import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.common.util.OsUtils
import org.apache.sshd.server.session.ServerSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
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
            val key2 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIGQ1agTtn9KxENpRtyoMP3PONnyCUVuvvRl5PJsGaj7E second@host"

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
            val key2 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIGQ1agTtn9KxENpRtyoMP3PONnyCUVuvvRl5PJsGaj7E second@host"
            val key3 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIA6xTwdCxDAtN/79PAnt5WK955xs9udlM7a3YQOPTHCD third@host"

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
            val key2 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIGQ1agTtn9KxENpRtyoMP3PONnyCUVuvvRl5PJsGaj7E second@host"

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

    @Test
    fun `reject same key under different options or comment`() = withStore { store, _ ->
        assertTrue(store.addKeyLine("ssh-ed25519 $KEY a@host").isSuccess)
        val result = store.addKeyLine("restrict ssh-ed25519 $KEY b@host")
        assertTrue(result.exceptionOrNull() is AddKeyException.DuplicateKeyException)
    }

    @Test
    fun `reject unsupported options when adding`() = withStore { store, _ ->
        for (option in listOf("from=\"10.0.0.1\"", "expiry-time=\"20300101\"", "no-ptyy")) {
            val result = store.addKeyLine("$option ssh-ed25519 $KEY")
            assertTrue(option, result.exceptionOrNull() is AddKeyException.UnsupportedOptionException)
        }
        assertTrue(store.addKeyLine("No-PTY,no-port-forwarding ssh-ed25519 $KEY").isSuccess)
    }

    @Test
    fun `deny login for unsupported or conflicting stored entries`() = withStore { store, file ->
        val publicKey = AuthorizedKeyEntry.parseAuthorizedKeyEntry("ssh-ed25519 $KEY")
            .resolvePublicKey(null, PublicKeyEntryResolver.FAILING)
        // authenticate() only stores an attribute on the session.
        val session = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(ServerSession::class.java)
        ) { _, _, _ -> null } as ServerSession
        fun login(vararg lines: String): Boolean {
            file.writeText(lines.joinToString("\n"))
            return store.authenticate("u", publicKey, session)
        }

        val plain = "ssh-ed25519 $KEY"
        assertTrue(login(plain))
        assertTrue(login(plain, "$plain copy"))
        assertFalse(login("from=\"10.0.0.1\" $plain"))
        assertFalse(login(plain, "restrict $plain"))
        assertFalse(login(plain, "from=\"10.0.0.1\" $plain"))
    }

    @Test
    fun `reject malformed scope when adding and at login`() = withStore { store, file ->
        for (option in listOf("phonefs-allow", "phonefs-allow=\"\"", "phonefs-allow=\"battery\"")) {
            val result = store.addKeyLine("$option ssh-ed25519 $KEY")
            assertTrue(option, result.exceptionOrNull() is AddKeyException.InvalidScopeException)
        }
        assertTrue(store.addKeyLine("restrict,phonefs-allow=\"r:/battery,x:/camera\" ssh-ed25519 $KEY").isSuccess)
    }

    @Test
    fun `update a key in place`() = withStore { store, _ ->
        val first = "ssh-ed25519 $KEY a"
        val second = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIGQ1agTtn9KxENpRtyoMP3PONnyCUVuvvRl5PJsGaj7E b"
        store.addKeyLine(first, "A").getOrThrow()
        store.addKeyLine(second, "B").getOrThrow()

        val edited = "command=\"cat '/a b'\",phonefs-allow=\"r:/a,w:/b\" $first"
        store.updateKeyLine(first, edited, "A").getOrThrow()
        assertEquals(listOf(AuthorizedKeyItem(edited, "A"), AuthorizedKeyItem(second, "B")), store.getKeyItems())

        assertTrue(store.updateKeyLine(edited, second, "A").exceptionOrNull() is AddKeyException.DuplicateKeyException)
        assertTrue(store.updateKeyLine(edited, edited, "B").exceptionOrNull() is AddKeyException.DuplicateKeyNameException)
        assertTrue(store.updateKeyLine(first, first).exceptionOrNull() is AddKeyException.KeyNotFoundException)
        assertTrue(store.addKeyLine("command=\"echo \"x\"\" $second").isFailure)
    }

    private fun withStore(block: (AuthorizedKeyStore, File) -> Unit) {
        OsUtils.setAndroid(true)
        val tempDir = Files.createTempDirectory("phonefs-keys").toFile()
        try {
            val file = File(tempDir, "authorized_keys")
            block(AuthorizedKeyStore(file), file)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private companion object {
        const val KEY = "AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl"
    }
}
