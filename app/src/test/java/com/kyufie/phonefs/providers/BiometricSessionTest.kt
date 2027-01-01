package com.kyufie.phonefs.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BiometricSessionTest {

    private val session = BiometricSession()
    private var dismissed = 0
    private val dismiss: () -> Unit = { dismissed++ }

    @Test
    fun `returns the prompt result without dismissing it`() {
        session.onStarted(dismiss)
        session.onResult(BiometricAuthResult.OK)

        assertEquals(BiometricAuthResult.OK, session.await(0, 0))
        assertEquals(0, dismissed)
    }

    @Test
    fun `reports a prompt that never starts and dismisses it if it shows up late`() {
        assertNull(session.await(10, 10))

        session.onStarted(dismiss)

        assertEquals(1, dismissed)
    }

    @Test
    fun `dismisses the prompt on timeout`() {
        session.onStarted(dismiss)

        assertEquals(BiometricAuthResult.TIMEOUT, session.await(0, 10))
        assertEquals(1, dismissed)
    }

    @Test
    fun `cancel dismisses a running prompt and ignores its later result`() {
        session.onStarted(dismiss)

        session.cancel()
        session.onResult(BiometricAuthResult.OK)

        assertEquals(BiometricAuthResult.CANCELLED, session.await(0, 0))
        assertEquals(1, dismissed)
    }

    @Test
    fun `cancel before start returns at once and dismisses on start`() {
        session.cancel()

        assertEquals(BiometricAuthResult.CANCELLED, session.await(5_000, 5_000))
        session.onStarted(dismiss)
        assertEquals(1, dismissed)
    }
}
