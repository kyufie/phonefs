package com.kyufie.phonefs.providers

import com.kyufie.phonefs.commands.CommandRunner
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.PermissionChecker
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VirtualFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class BiometricProviderTest {

    private class FakeBiometricSource : BiometricSource {
        var currentStatus: BiometricStatus = BiometricStatus.READY
        var hardwarePresent: Boolean = true
        var authenticators: List<BiometricAuthenticator> = listOf(
            BiometricAuthenticator.STRONG,
            BiometricAuthenticator.WEAK,
            BiometricAuthenticator.DEVICE_CREDENTIAL
        )
        var nextResult: BiometricAuthResult = BiometricAuthResult.OK
        var lastRequest: BiometricAuthRequest? = null

        override fun status(): BiometricStatus = currentStatus
        override fun hasHardware(): Boolean = hardwarePresent
        override fun availableAuthenticators(): List<BiometricAuthenticator> = authenticators
        override fun authenticate(request: BiometricAuthRequest): BiometricAuthResult {
            lastRequest = request
            return nextResult
        }
    }

    @Test
    fun `exposes expected biometric nodes and README`() {
        val vfs = VirtualFileSystem(listOf(BiometricProvider(FakeBiometricSource())))
        assertEquals(
            setOf("present", "available", "enrolled", "status", "authenticators", "authenticate", "README"),
            vfs.list("/biometric").map { it.name }.toSet()
        )

        val readme = (vfs.read("/biometric/README") as VfsOutput.Text).text
        assertTrue(readme.contains("r---"))
        assertTrue(readme.contains("---x"))
        assertTrue(readme.contains("[1:x]"))
        assertTrue(readme.contains("system_alert_window"))
        assertTrue(readme.contains("choice(ok, cancelled, failed, timeout, unavailable)"))
        assertTrue(readme.contains("allow_device_credential"))
    }

    @Test
    fun `reads hardware, availability, enrollment, and status`() {
        val src = FakeBiometricSource()
        val vfs = VirtualFileSystem(listOf(BiometricProvider(src)))

        assertEquals("true\n", (vfs.read("/biometric/present") as VfsOutput.Text).text)
        assertEquals("true\n", (vfs.read("/biometric/available") as VfsOutput.Text).text)
        assertEquals("true\n", (vfs.read("/biometric/enrolled") as VfsOutput.Text).text)
        assertEquals("ready\n", (vfs.read("/biometric/status") as VfsOutput.Text).text)

        src.currentStatus = BiometricStatus.NONE_ENROLLED
        assertEquals("true\n", (vfs.read("/biometric/present") as VfsOutput.Text).text)
        assertEquals("false\n", (vfs.read("/biometric/available") as VfsOutput.Text).text)
        assertEquals("false\n", (vfs.read("/biometric/enrolled") as VfsOutput.Text).text)
        assertEquals("none_enrolled\n", (vfs.read("/biometric/status") as VfsOutput.Text).text)

        src.hardwarePresent = false
        src.currentStatus = BiometricStatus.NO_HARDWARE
        assertEquals("false\n", (vfs.read("/biometric/present") as VfsOutput.Text).text)
        assertEquals("false\n", (vfs.read("/biometric/available") as VfsOutput.Text).text)
        assertEquals("false\n", (vfs.read("/biometric/enrolled") as VfsOutput.Text).text)
        assertEquals("no_hardware\n", (vfs.read("/biometric/status") as VfsOutput.Text).text)
    }

    @Test
    fun `formats authenticators space-separated or none when empty`() {
        val src = FakeBiometricSource()
        val vfs = VirtualFileSystem(listOf(BiometricProvider(src)))

        assertEquals(
            "strong weak device_credential\n",
            (vfs.read("/biometric/authenticators") as VfsOutput.Text).text
        )

        src.authenticators = emptyList()
        assertEquals(
            "none\n",
            (vfs.read("/biometric/authenticators") as VfsOutput.Text).text
        )
    }

    @Test
    fun `authenticate requires SYSTEM_ALERT_WINDOW permission`() {
        val src = FakeBiometricSource()
        val deniedVfs = VirtualFileSystem(
            drivers = listOf(BiometricProvider(src)),
            permissionChecker = PermissionChecker { false }
        )

        assertThrows(VfsException.PermissionDeniedException::class.java) {
            deniedVfs.action("/biometric/authenticate")
        }
        assertEquals(null, src.lastRequest)

        // Read nodes remain accessible without SYSTEM_ALERT_WINDOW.
        assertEquals("ready\n", (deniedVfs.read("/biometric/status") as VfsOutput.Text).text)
    }

    @Test
    fun `authenticate passes defaults and custom arguments and returns status token`() {
        val src = FakeBiometricSource()
        val vfs = VirtualFileSystem(
            drivers = listOf(BiometricProvider(src)),
            permissionChecker = PermissionChecker { it == VfsPermissions.SYSTEM_ALERT_WINDOW }
        )

        val defaultOut = vfs.action("/biometric/authenticate")
        assertEquals(ActionOutput.Text("ok\n"), defaultOut)
        assertEquals(
            BiometricAuthRequest(
                title = "Authentication required",
                subtitle = null,
                description = null,
                negativeText = "Cancel",
                strength = BiometricStrength.STRONG,
                allowDeviceCredential = false,
                timeoutSeconds = 60
            ),
            src.lastRequest
        )

        src.nextResult = BiometricAuthResult.CANCELLED
        val customOut = vfs.action(
            "/biometric/authenticate",
            rawArgs = listOf(
                "title=Approve deploy",
                "subtitle=prod-cluster",
                "description=Confirm production release",
                "negative_text=Abort",
                "strength=weak",
                "allow_device_credential=true",
                "timeout=30"
            )
        )
        assertEquals(ActionOutput.Text("cancelled\n"), customOut)
        assertEquals(
            BiometricAuthRequest(
                title = "Approve deploy",
                subtitle = "prod-cluster",
                description = "Confirm production release",
                negativeText = "Abort",
                strength = BiometricStrength.WEAK,
                allowDeviceCredential = true,
                timeoutSeconds = 30
            ),
            src.lastRequest
        )
    }

    @Test
    fun `authenticate returns all outcome tokens and rejects invalid args`() {
        val src = FakeBiometricSource()
        val vfs = VirtualFileSystem(
            drivers = listOf(BiometricProvider(src)),
            permissionChecker = PermissionChecker { true }
        )

        for (outcome in BiometricAuthResult.entries) {
            src.nextResult = outcome
            assertEquals(ActionOutput.Text("${outcome.wireName}\n"), vfs.action("/biometric/authenticate"))
        }

        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/biometric/authenticate", rawArgs = listOf("strength=invalid"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/biometric/authenticate", rawArgs = listOf("timeout=0"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/biometric/authenticate", rawArgs = listOf("timeout=301"))
        }
    }

    @Test
    fun `status nodes reject write and watch`() {
        val vfs = VirtualFileSystem(listOf(BiometricProvider(FakeBiometricSource())))

        assertThrows(VfsException.UnsupportedWriteException::class.java) {
            vfs.write("/biometric/status", content = "ready\n")
        }
        assertThrows(VfsException.UnsupportedWatchException::class.java) {
            vfs.watch("/biometric/status", onValue = {}, registerCancel = {})
        }
    }

    @Test
    fun `command runner cancels blocking action with exit code 130`() {
        val started = CountDownLatch(1)
        val unblocked = CountDownLatch(1)
        val blockingSource = object : BiometricSource {
            override fun status(): BiometricStatus = BiometricStatus.READY
            override fun hasHardware(): Boolean = true
            override fun availableAuthenticators(): List<BiometricAuthenticator> = emptyList()
            override fun authenticate(request: BiometricAuthRequest): BiometricAuthResult =
                BiometricAuthResult.OK

            override fun authenticate(
                request: BiometricAuthRequest,
                registerCancel: (() -> Unit) -> Unit
            ): BiometricAuthResult {
                registerCancel { unblocked.countDown() }
                started.countDown()
                unblocked.await(5, TimeUnit.SECONDS)
                return BiometricAuthResult.CANCELLED
            }
        }

        val vfs = VirtualFileSystem(
            drivers = listOf(BiometricProvider(blockingSource)),
            permissionChecker = PermissionChecker { true }
        )
        val runner = CommandRunner(vfs)
        val out = StringWriter()
        val err = StringWriter()
        val cancelHook = AtomicReference<(() -> Unit)?>(null)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Int> {
                runner.execute(
                    rawLine = "action /biometric/authenticate; echo after",
                    cwd = "/",
                    isShell = true,
                    stdout = PrintWriter(out, true),
                    stderr = PrintWriter(err, true),
                    registerCancel = { hook -> cancelHook.set(hook) }
                ).exitCode
            }

            assertTrue(started.await(2, TimeUnit.SECONDS))
            val hook = cancelHook.get() ?: error("Expected cancel hook to be registered")
            hook.invoke()

            assertEquals(130, future.get(2, TimeUnit.SECONDS))
            assertEquals("", out.toString())
            assertEquals("", err.toString())
        } finally {
            executor.shutdownNow()
        }
    }
}
