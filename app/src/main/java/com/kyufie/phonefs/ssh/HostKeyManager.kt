package com.kyufie.phonefs.ssh

import android.content.Context
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.SessionContext
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

class HostKeyManager(private val keyDir: File) {

    constructor(context: Context) : this(context.filesDir)

    private val privateKeyFile = File(keyDir, "ssh_host_rsa_private.der")
    private val publicKeyFile = File(keyDir, "ssh_host_rsa_public.der")

    fun getKeyPairProvider(): KeyPairProvider {
        val keyPair = loadOrCreateKeyPair()
        return KeyPairProvider { _: SessionContext? -> listOf(keyPair) }
    }

    /** Returns the OpenSSH SHA-256 fingerprint of the host public key, creating the key pair if needed. */
    fun getSha256Fingerprint(): String = KeyUtils.getFingerPrint(loadOrCreateKeyPair().public)

    /** Generates and persists a fresh RSA-2048 host key pair, returning its SHA-256 fingerprint. */
    @Synchronized
    fun regenerateKeyPair(): String = KeyUtils.getFingerPrint(generateAndSaveKeyPair().public)

    @Synchronized
    private fun loadOrCreateKeyPair(): KeyPair {
        if (privateKeyFile.exists() && publicKeyFile.exists()) {
            return try {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privateKeyFile.readBytes()))
                val pub = kf.generatePublic(X509EncodedKeySpec(publicKeyFile.readBytes()))
                KeyPair(pub, priv)
            } catch (_: Exception) {
                generateAndSaveKeyPair()
            }
        }
        return generateAndSaveKeyPair()
    }

    private fun generateAndSaveKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        val pair = generator.generateKeyPair()
        privateKeyFile.writeBytes(pair.private.encoded)
        publicKeyFile.writeBytes(pair.public.encoded)
        return pair
    }
}
