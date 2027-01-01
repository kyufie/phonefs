package com.kyufie.phonefs.providers

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators
import com.kyufie.phonefs.vfs.ActionArg
import com.kyufie.phonefs.vfs.ActionArgs
import com.kyufie.phonefs.vfs.ActionFileNode
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.OutputFormat
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.ReadableFileNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.VfsUnit

enum class BiometricStatus(val wireName: String) {
    READY("ready"),
    NONE_ENROLLED("none_enrolled"),
    NO_HARDWARE("no_hardware"),
    HW_UNAVAILABLE("hw_unavailable"),
    SECURITY_UPDATE_REQUIRED("security_update_required"),
    UNKNOWN("unknown")
}

enum class BiometricAuthenticator(val wireName: String) {
    STRONG("strong"),
    WEAK("weak"),
    DEVICE_CREDENTIAL("device_credential")
}

enum class BiometricStrength(val wireName: String) {
    STRONG("strong"),
    WEAK("weak")
}

enum class BiometricAuthResult(val wireName: String) {
    OK("ok"),
    CANCELLED("cancelled"),
    FAILED("failed"),
    TIMEOUT("timeout"),
    UNAVAILABLE("unavailable");

    companion object {
        fun fromWireName(value: String?): BiometricAuthResult? =
            entries.firstOrNull { it.wireName == value }
    }
}

data class BiometricAuthRequest(
    val title: String,
    val subtitle: String? = null,
    val description: String? = null,
    val negativeText: String = "Cancel",
    val strength: BiometricStrength = BiometricStrength.STRONG,
    val allowDeviceCredential: Boolean = false,
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS
) {
    companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 60
    }
}

interface BiometricSource {
    fun status(): BiometricStatus
    fun hasHardware(): Boolean
    fun availableAuthenticators(): List<BiometricAuthenticator>
    fun authenticate(request: BiometricAuthRequest): BiometricAuthResult
    fun authenticate(
        request: BiometricAuthRequest,
        registerCancel: (() -> Unit) -> Unit
    ): BiometricAuthResult = authenticate(request)
}

private const val START_TIMEOUT_MS = 5_000L

class AndroidBiometricSource(private val context: Context) : BiometricSource {

    private val biometricManager: BiometricManager by lazy {
        BiometricManager.from(context.applicationContext)
    }

    override fun status(): BiometricStatus =
        when (canAuthenticate(Authenticators.BIOMETRIC_WEAK)) {
            BiometricManager.BIOMETRIC_SUCCESS -> BiometricStatus.READY
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> BiometricStatus.NONE_ENROLLED
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE,
            BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED -> BiometricStatus.NO_HARDWARE
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> BiometricStatus.HW_UNAVAILABLE
            BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED -> BiometricStatus.SECURITY_UPDATE_REQUIRED
            else -> BiometricStatus.UNKNOWN
        }

    override fun hasHardware(): Boolean = when (canAuthenticate(Authenticators.BIOMETRIC_WEAK)) {
        BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE,
        BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED -> false
        else -> true
    }

    override fun availableAuthenticators(): List<BiometricAuthenticator> = buildList {
        if (canAuthenticate(Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS) {
            add(BiometricAuthenticator.STRONG)
        }
        if (canAuthenticate(Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS) {
            add(BiometricAuthenticator.WEAK)
        }
        if (canAuthenticate(Authenticators.DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS) {
            add(BiometricAuthenticator.DEVICE_CREDENTIAL)
        }
    }

    override fun authenticate(request: BiometricAuthRequest): BiometricAuthResult =
        authenticate(request) {}

    override fun authenticate(
        request: BiometricAuthRequest,
        registerCancel: (() -> Unit) -> Unit
    ): BiometricAuthResult {
        val requiredAuthenticators = requiredAuthenticatorsFor(request)
        if (canAuthenticate(requiredAuthenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
            return BiometricAuthResult.UNAVAILABLE
        }

        val session = BiometricSession()
        registerCancel(session::cancel)
        if (session.isFinished) {
            return BiometricAuthResult.CANCELLED
        }

        val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                when (resultCode) {
                    BiometricPromptActivity.RESULT_STARTED -> {
                        @Suppress("DEPRECATION")
                        val canceller = resultData?.getParcelable<ResultReceiver>(
                            BiometricPromptActivity.EXTRA_CANCEL_RECEIVER
                        )
                        session.onStarted { canceller?.send(0, null) }
                    }

                    BiometricPromptActivity.RESULT_FINISHED -> {
                        val wire = resultData?.getString(BiometricPromptActivity.EXTRA_RESULT_STATUS)
                        session.onResult(
                            BiometricAuthResult.fromWireName(wire) ?: BiometricAuthResult.FAILED
                        )
                    }
                }
            }
        }

        val intent = Intent(context.applicationContext, BiometricPromptActivity::class.java).apply {
            // CLEAR_TASK replaces a leftover prompt instead of handing it this intent.
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            putExtra(BiometricPromptActivity.EXTRA_TITLE, request.title)
            putExtra(BiometricPromptActivity.EXTRA_SUBTITLE, request.subtitle)
            putExtra(BiometricPromptActivity.EXTRA_DESCRIPTION, request.description)
            putExtra(BiometricPromptActivity.EXTRA_NEGATIVE_TEXT, request.negativeText)
            putExtra(BiometricPromptActivity.EXTRA_STRENGTH, request.strength.wireName)
            putExtra(BiometricPromptActivity.EXTRA_ALLOW_DEVICE_CREDENTIAL, request.allowDeviceCredential)
            putExtra(BiometricPromptActivity.EXTRA_TIMEOUT_MS, request.timeoutSeconds * 1000L)
            putExtra(BiometricPromptActivity.EXTRA_RESULT_RECEIVER, receiver)
        }

        try {
            context.applicationContext.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            throw ProviderException.FailureException("Biometric prompt activity is unavailable", e)
        } catch (e: SecurityException) {
            throw ProviderException.FailureException("Permission denied launching biometric prompt: ${e.message}", e)
        }

        val result = try {
            // The extra second lets the activity's own timeout fire first.
            session.await(START_TIMEOUT_MS, (request.timeoutSeconds + 1) * 1000L)
        } catch (_: InterruptedException) {
            session.cancel()
            Thread.currentThread().interrupt()
            return BiometricAuthResult.CANCELLED
        }

        return result ?: throw ProviderException.FailureException(
            "Biometric prompt did not open, the system may have blocked it",
            IllegalStateException("No start acknowledgement")
        )
    }

    private fun requiredAuthenticatorsFor(request: BiometricAuthRequest): Int {
        val base = when (request.strength) {
            BiometricStrength.STRONG -> Authenticators.BIOMETRIC_STRONG
            BiometricStrength.WEAK -> Authenticators.BIOMETRIC_WEAK
        }
        return if (request.allowDeviceCredential) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                base or Authenticators.DEVICE_CREDENTIAL
            } else {
                Authenticators.BIOMETRIC_WEAK or Authenticators.DEVICE_CREDENTIAL
            }
        } else {
            base
        }
    }

    private fun canAuthenticate(authenticators: Int): Int = try {
        biometricManager.canAuthenticate(authenticators)
    } catch (_: IllegalArgumentException) {
        BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED
    }
}

class BiometricProvider(
    private val source: BiometricSource
) : VfsDriver {

    constructor(context: Context) : this(AndroidBiometricSource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/biometric")
        registry.registerFile("/biometric/present", presentNode())
        registry.registerFile("/biometric/available", availableNode())
        registry.registerFile("/biometric/enrolled", enrolledNode())
        registry.registerFile("/biometric/status", statusNode())
        registry.registerFile("/biometric/authenticators", authenticatorsNode())
        registry.registerFile("/biometric/authenticate", authenticateNode())
    }

    private fun presentNode(): ReadableFileNode<Boolean> = object : ReadableFileNode<Boolean> {
        override val doc: String = "Whether biometric hardware is present on the device"
        override val outputFormat: OutputFormat<Boolean> = OutputFormats.Bool

        override fun readValue(): Boolean = source.hasHardware()
    }

    private fun availableNode(): ReadableFileNode<Boolean> = object : ReadableFileNode<Boolean> {
        override val doc: String = "Whether biometric authentication is currently ready to use"
        override val outputFormat: OutputFormat<Boolean> = OutputFormats.Bool

        override fun readValue(): Boolean = source.status() == BiometricStatus.READY
    }

    private fun enrolledNode(): ReadableFileNode<Boolean> = object : ReadableFileNode<Boolean> {
        override val doc: String = "Whether at least one biometric credential is enrolled"
        override val outputFormat: OutputFormat<Boolean> = OutputFormats.Bool

        override fun readValue(): Boolean =
            source.hasHardware() && source.status() != BiometricStatus.NONE_ENROLLED
    }

    private fun statusNode(): ReadableFileNode<BiometricStatus> = object : ReadableFileNode<BiometricStatus> {
        override val doc: String = "Current biometric readiness status"
        override val outputFormat: OutputFormat<BiometricStatus> = STATUS_FORMAT

        override fun readValue(): BiometricStatus = source.status()
    }

    private fun authenticatorsNode(): ReadableFileNode<List<BiometricAuthenticator>> =
        object : ReadableFileNode<List<BiometricAuthenticator>> {
            override val doc: String = "Currently usable authenticator classes"
            override val outputFormat: OutputFormat<List<BiometricAuthenticator>> = AUTHENTICATORS_FORMAT

            override fun readValue(): List<BiometricAuthenticator> = source.availableAuthenticators()
        }

    private fun authenticateNode(): ActionFileNode = object : ActionFileNode {
        override val doc: String = "Prompt the user for biometric authentication and return the outcome"
        override val outputFormat: OutputFormat<*> = AUTH_RESULT_FORMAT

        override val actionArgs: List<ActionArg> = listOf(
            ActionArg(
                name = "title",
                type = ArgType.Text(),
                default = "Authentication required",
                doc = "Prompt title"
            ),
            ActionArg(
                name = "subtitle",
                type = ArgType.Text(),
                doc = "Optional prompt subtitle"
            ),
            ActionArg(
                name = "description",
                type = ArgType.Text(),
                doc = "Optional prompt description"
            ),
            ActionArg(
                name = "negative_text",
                type = ArgType.Text(),
                default = "Cancel",
                doc = "Negative button label when device credential fallback is disabled"
            ),
            ActionArg(
                name = "strength",
                type = ArgType.Choice(BiometricStrength.entries.map { it.wireName }),
                default = BiometricStrength.STRONG.wireName,
                doc = "Minimum biometric strength"
            ),
            ActionArg(
                name = "allow_device_credential",
                type = ArgType.Bool,
                default = "false",
                doc = "Allow PIN, pattern, or password fallback"
            ),
            ActionArg(
                name = "timeout",
                type = ArgType.Integer(min = 1, max = 300),
                default = BiometricAuthRequest.DEFAULT_TIMEOUT_SECONDS.toString(),
                unit = VfsUnit.SECONDS,
                doc = "Timeout before cancelling the prompt"
            )
        )

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
            if (op == VfsOperation.ACTION) setOf(VfsPermissions.SYSTEM_ALERT_WINDOW) else emptySet()

        override fun action(args: ActionArgs): ActionOutput = action(args) {}

        override fun action(args: ActionArgs, registerCancel: (() -> Unit) -> Unit): ActionOutput {
            val strengthRaw = args.string("strength")
            val strength = BiometricStrength.entries.first { it.wireName == strengthRaw }
            val result = source.authenticate(
                BiometricAuthRequest(
                    title = args.string("title"),
                    subtitle = args.optionalString("subtitle"),
                    description = args.optionalString("description"),
                    negativeText = args.string("negative_text"),
                    strength = strength,
                    allowDeviceCredential = args.bool("allow_device_credential"),
                    timeoutSeconds = args.int("timeout")
                ),
                registerCancel = registerCancel
            )
            return ActionOutput.Text(AUTH_RESULT_FORMAT.format(result))
        }
    }

    companion object {
        val STATUS_FORMAT = OutputFormats.Choice(
            choices = BiometricStatus.entries,
            wireName = { it.wireName }
        )

        val AUTHENTICATOR_FORMAT = OutputFormats.Choice(
            choices = BiometricAuthenticator.entries,
            wireName = { it.wireName }
        )

        val AUTHENTICATORS_FORMAT = OutputFormats.Delimited(
            itemFormat = AUTHENTICATOR_FORMAT,
            separator = " ",
            emptyToken = "none"
        )

        val AUTH_RESULT_FORMAT = OutputFormats.Choice(
            choices = BiometricAuthResult.entries,
            wireName = { it.wireName }
        )
    }
}
