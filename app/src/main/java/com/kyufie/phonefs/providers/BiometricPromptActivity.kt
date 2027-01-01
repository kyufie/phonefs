package com.kyufie.phonefs.providers

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.ResultReceiver
import androidx.biometric.BiometricManager.Authenticators
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.util.concurrent.atomic.AtomicBoolean

class BiometricPromptActivity : FragmentActivity() {

    private val delivered = AtomicBoolean(false)
    private val promptStarted = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var timeoutRunnable: Runnable? = null
    private var biometricPrompt: BiometricPrompt? = null
    private var pendingPromptInfo: BiometricPrompt.PromptInfo? = null
    private var resultReceiver: ResultReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        resultReceiver = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_RECEIVER, ResultReceiver::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_RECEIVER)
        }

        // Sent before anything can fail: it tells the caller that the launch was not blocked.
        resultReceiver?.send(
            RESULT_STARTED,
            Bundle().apply { putParcelable(EXTRA_CANCEL_RECEIVER, cancelReceiver()) }
        )

        val title = intent.getStringExtra(EXTRA_TITLE) ?: "Authentication required"
        val subtitle = intent.getStringExtra(EXTRA_SUBTITLE)
        val description = intent.getStringExtra(EXTRA_DESCRIPTION)
        val negativeText = intent.getStringExtra(EXTRA_NEGATIVE_TEXT) ?: "Cancel"
        val strength = intent.getStringExtra(EXTRA_STRENGTH) ?: BiometricStrength.STRONG.wireName
        val allowDeviceCredential = intent.getBooleanExtra(EXTRA_ALLOW_DEVICE_CREDENTIAL, false)
        val timeoutMs = intent.getLongExtra(EXTRA_TIMEOUT_MS, 0L)

        val promptInfo = try {
            buildPromptInfo(
                title = title,
                subtitle = subtitle,
                description = description,
                negativeText = negativeText,
                strength = strength,
                allowDeviceCredential = allowDeviceCredential
            )
        } catch (_: IllegalArgumentException) {
            deliverAndFinish(BiometricAuthResult.UNAVAILABLE)
            return
        }

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    deliverAndFinish(BiometricAuthResult.OK)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    deliverAndFinish(mapErrorCode(errorCode))
                }
            }
        )
        biometricPrompt = prompt
        pendingPromptInfo = promptInfo

        if (timeoutMs > 0L) {
            val runnable = Runnable {
                biometricPrompt?.cancelAuthentication()
                deliverAndFinish(BiometricAuthResult.TIMEOUT)
            }
            timeoutRunnable = runnable
            mainHandler.postDelayed(runnable, timeoutMs)
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (!isFinishing && promptStarted.compareAndSet(false, true)) {
            val prompt = biometricPrompt ?: return
            val info = pendingPromptInfo ?: return
            prompt.authenticate(info)
        }
    }

    override fun onDestroy() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
        // If destroyed before delivering a result (e.g. task removed), unblock the caller.
        deliverResult(BiometricAuthResult.CANCELLED)
        super.onDestroy()
    }

    /** A receiver that the caller can use to close this prompt without launching anything. */
    private fun cancelReceiver(): ResultReceiver {
        val receiver = object : ResultReceiver(mainHandler) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                biometricPrompt?.cancelAuthentication()
                deliverAndFinish(BiometricAuthResult.CANCELLED)
            }
        }
        // Parcel it as a plain ResultReceiver: the other process may fail to load this subclass.
        val parcel = Parcel.obtain()
        return try {
            receiver.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            ResultReceiver.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun buildPromptInfo(
        title: String,
        subtitle: String?,
        description: String?,
        negativeText: String,
        strength: String,
        allowDeviceCredential: Boolean
    ): BiometricPrompt.PromptInfo {
        val builder = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
        if (!subtitle.isNullOrBlank()) {
            builder.setSubtitle(subtitle)
        }
        if (!description.isNullOrBlank()) {
            builder.setDescription(description)
        }

        val baseAuthenticator = if (strength == BiometricStrength.WEAK.wireName) {
            Authenticators.BIOMETRIC_WEAK
        } else {
            Authenticators.BIOMETRIC_STRONG
        }

        if (allowDeviceCredential) {
            // Android < 30 only supports DEVICE_CREDENTIAL combined with BIOMETRIC_WEAK.
            val combined = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                baseAuthenticator or Authenticators.DEVICE_CREDENTIAL
            } else {
                Authenticators.BIOMETRIC_WEAK or Authenticators.DEVICE_CREDENTIAL
            }
            builder.setAllowedAuthenticators(combined)
        } else {
            builder.setAllowedAuthenticators(baseAuthenticator)
            builder.setNegativeButtonText(negativeText)
        }

        return builder.build()
    }

    private fun mapErrorCode(errorCode: Int): BiometricAuthResult = when (errorCode) {
        BiometricPrompt.ERROR_USER_CANCELED,
        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
        BiometricPrompt.ERROR_CANCELED -> BiometricAuthResult.CANCELLED

        BiometricPrompt.ERROR_TIMEOUT -> BiometricAuthResult.TIMEOUT

        BiometricPrompt.ERROR_NO_BIOMETRICS,
        BiometricPrompt.ERROR_HW_NOT_PRESENT,
        BiometricPrompt.ERROR_HW_UNAVAILABLE,
        BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL,
        BiometricPrompt.ERROR_SECURITY_UPDATE_REQUIRED -> BiometricAuthResult.UNAVAILABLE

        else -> BiometricAuthResult.FAILED
    }

    private fun deliverAndFinish(result: BiometricAuthResult) {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
        deliverResult(result)
        if (!isFinishing) {
            finish()
            overridePendingTransition(0, 0)
        }
    }

    private fun deliverResult(result: BiometricAuthResult) {
        if (!delivered.compareAndSet(false, true)) return
        val bundle = Bundle().apply {
            putString(EXTRA_RESULT_STATUS, result.wireName)
        }
        resultReceiver?.send(RESULT_FINISHED, bundle)
    }

    companion object {
        const val RESULT_STARTED = 1
        const val RESULT_FINISHED = 2
        const val EXTRA_CANCEL_RECEIVER = "com.kyufie.phonefs.biometric.CANCEL_RECEIVER"
        const val EXTRA_TITLE = "com.kyufie.phonefs.biometric.TITLE"
        const val EXTRA_SUBTITLE = "com.kyufie.phonefs.biometric.SUBTITLE"
        const val EXTRA_DESCRIPTION = "com.kyufie.phonefs.biometric.DESCRIPTION"
        const val EXTRA_NEGATIVE_TEXT = "com.kyufie.phonefs.biometric.NEGATIVE_TEXT"
        const val EXTRA_STRENGTH = "com.kyufie.phonefs.biometric.STRENGTH"
        const val EXTRA_ALLOW_DEVICE_CREDENTIAL = "com.kyufie.phonefs.biometric.ALLOW_DEVICE_CREDENTIAL"
        const val EXTRA_TIMEOUT_MS = "com.kyufie.phonefs.biometric.TIMEOUT_MS"
        const val EXTRA_RESULT_RECEIVER = "com.kyufie.phonefs.biometric.RESULT_RECEIVER"
        const val EXTRA_RESULT_STATUS = "com.kyufie.phonefs.biometric.RESULT_STATUS"
    }
}
