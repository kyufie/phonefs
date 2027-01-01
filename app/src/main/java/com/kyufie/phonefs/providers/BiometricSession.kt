package com.kyufie.phonefs.providers

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The caller's side of one biometric prompt. The first outcome wins, whether it
 * comes from the prompt, a cancellation, or a timeout.
 */
internal class BiometricSession {
    private val started = CountDownLatch(1)
    private val finished = CountDownLatch(1)
    private var outcome: BiometricAuthResult? = null
    private var dismiss: (() -> Unit)? = null

    val isFinished: Boolean
        @Synchronized get() = outcome != null

    /** The prompt is up. [dismiss] closes it, and runs at once if nobody is waiting anymore. */
    fun onStarted(dismiss: () -> Unit) {
        val tooLate = synchronized(this) {
            this.dismiss = dismiss
            outcome != null
        }
        if (tooLate) dismiss()
        started.countDown()
    }

    fun onResult(result: BiometricAuthResult) {
        settle(result)
    }

    fun cancel() {
        abort(BiometricAuthResult.CANCELLED)
    }

    /** Returns null if the prompt did not start within [startTimeoutMs]. */
    fun await(startTimeoutMs: Long, resultTimeoutMs: Long): BiometricAuthResult? {
        if (!started.await(startTimeoutMs, TimeUnit.MILLISECONDS) &&
            abort(BiometricAuthResult.CANCELLED)
        ) {
            return null
        }
        if (!finished.await(resultTimeoutMs, TimeUnit.MILLISECONDS)) {
            abort(BiometricAuthResult.TIMEOUT)
        }
        return synchronized(this) { outcome }
    }

    /** Settles with [result] and closes the prompt, unless already settled. */
    private fun abort(result: BiometricAuthResult): Boolean {
        if (!settle(result)) return false
        synchronized(this) { dismiss }?.invoke()
        return true
    }

    private fun settle(result: BiometricAuthResult): Boolean {
        synchronized(this) {
            if (outcome != null) return false
            outcome = result
        }
        started.countDown()
        finished.countDown()
        return true
    }
}
