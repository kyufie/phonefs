package com.kyufie.phonefs.ssh

import org.apache.sshd.common.kex.BuiltinDHFactories
import org.apache.sshd.common.util.OsUtils
import org.apache.sshd.server.SshServer
import org.junit.Assert.assertTrue
import org.junit.Test

class PostQuantumKexTest {

    @Test
    fun `default server includes post-quantum key exchange algorithms`() {
        System.setProperty(OsUtils.ANDROID_MODE_OVERRIDE_PROP, "true")
        System.setProperty("org.apache.sshd.registerBouncyCastle", "false")
        OsUtils.setAndroid(true)

        val sshd = SshServer.setUpDefaultServer()
        val kexNames = sshd.keyExchangeFactories.map { it.name }

        assertTrue(
            "Expected mlkem768x25519-sha256 in $kexNames",
            BuiltinDHFactories.Constants.MLKEM768_25519_SHA256 in kexNames
        )
        assertTrue(
            "Expected sntrup761x25519-sha512@openssh.com in $kexNames",
            BuiltinDHFactories.Constants.SNTRUP761_25519_SHA512_OPENSSH in kexNames
        )
        assertTrue(
            "Expected mlkem768nistp256-sha256 in $kexNames",
            BuiltinDHFactories.Constants.MLKEM768_NISTP256_SHA256 in kexNames
        )
        assertTrue(
            "Expected mlkem1024nistp384-sha384 in $kexNames",
            BuiltinDHFactories.Constants.MLKEM1024_NISTP384_SHA384 in kexNames
        )
    }
}
