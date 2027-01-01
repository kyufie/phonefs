package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VirtualFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsProviderTest {
    private class FakeTtsSource : TtsSource {
        var voiceList = listOf(
            TtsVoice("en-us-net", "en-US", true),
            TtsVoice("en-us-local", "en-US", false),
            TtsVoice("en-gb-local", "en-GB", false),
            TtsVoice("id-net", "id-ID", true)
        )
        var language = "en-US"
        var defaultVoice: String? = null
        var engineFails = false
        var outcome: TtsOutcome? = TtsOutcome.DONE
        var speaking = false
        var stopCount = 0
        val requests = mutableListOf<TtsSpeakRequest>()

        override fun engine(): String = "com.example.tts"
        override fun voices(): List<TtsVoice> {
            if (engineFails) throw ProviderException.FailureException("no engine", IllegalStateException())
            return voiceList
        }
        override fun defaultVoiceId(): String? = defaultVoice
        override fun defaultLanguage(): String = language
        override fun maxTextLength(): Int = 20
        override fun isSpeaking(): Boolean = speaking
        override fun stop() {
            stopCount++
        }
        override fun speak(request: TtsSpeakRequest): TtsUtterance {
            requests += request
            return TtsUtterance().also { utterance -> outcome?.let(utterance::complete) }
        }
    }

    private val source = FakeTtsSource()
    private val vfs = VirtualFileSystem(listOf(TtsProvider(source, pollMillis = 1, maxIdlePolls = 3)))

    private fun speak(vararg args: String): String =
        (vfs.action("/tts/speak", rawArgs = args.toList()) as ActionOutput.Text).text

    private fun read(path: String): String = (vfs.read(path) as VfsOutput.Text).text

    private fun assertRejected(vararg args: String) {
        assertThrows(ProviderException.InvalidValueException::class.java) { speak(*args) }
        assertTrue(source.requests.isEmpty())
    }

    @Test
    fun `exposes the tts nodes`() {
        assertEquals(
            setOf("available", "engine", "voices", "speak", "stop", "README"),
            vfs.list("/tts").map { it.name }.toSet()
        )
        assertEquals("com.example.tts\n", read("/tts/engine"))
    }

    @Test
    fun `lists voices as tab separated rows`() {
        source.voiceList = listOf(TtsVoice("b", "id-ID", true), TtsVoice("a", "en-US", false))
        assertEquals("a\ten-US\tfalse\nb\tid-ID\ttrue\n", read("/tts/voices"))
    }

    @Test
    fun `available is false without an engine or voices`() {
        assertEquals("true\n", read("/tts/available"))
        source.voiceList = emptyList()
        assertEquals("false\n", read("/tts/available"))
        source.engineFails = true
        assertEquals("false\n", read("/tts/available"))
    }

    @Test
    fun `speaks with defaults and returns the voice id`() {
        assertEquals("en-us-local\n", speak("hello"))
        assertEquals(
            TtsSpeakRequest("hello", "en-us-local", 100, 100, TtsStream.MUSIC, TtsQueue.ADD),
            source.requests.single()
        )
    }

    @Test
    fun `passes speech settings through`() {
        speak("text=x=5", "rate=150", "pitch=80", "stream=alarm", "queue=flush")
        assertEquals(
            TtsSpeakRequest("x=5", "en-us-local", 150, 80, TtsStream.ALARM, TtsQueue.FLUSH),
            source.requests.single()
        )
    }

    @Test
    fun `prefers the default voice then the requested region`() {
        source.defaultVoice = "en-us-local"
        assertEquals("en-us-local\n", speak("hi", "lang=en"))
        assertEquals("en-gb-local\n", speak("hi", "lang=en-GB"))
    }

    @Test
    fun `offline voice of another region beats a network voice of the same region`() {
        source.voiceList = listOf(TtsVoice("gb-net", "en-GB", true), TtsVoice("us-local", "en-US", false))
        assertEquals("us-local\n", speak("hi", "lang=en-GB"))
    }

    @Test
    fun `falls back to a network voice unless offline`() {
        assertEquals("id-net\n", speak("halo", "lang=id-ID"))
        source.requests.clear()
        assertRejected("halo", "lang=id-ID", "offline=true")
    }

    @Test
    fun `matches legacy and three letter language codes`() {
        source.voiceList = listOf(TtsVoice("ind", "ind", false))
        assertEquals("ind\n", speak("halo", "lang=id"))
        assertEquals("ind\n", speak("halo", "lang=in"))
    }

    @Test
    fun `never substitutes another language`() {
        assertRejected("bonjour", "lang=fr-FR")
    }

    @Test
    fun `explicit voice is used exactly`() {
        assertEquals("id-net\n", speak("halo", "voice=id-net"))
    }

    @Test
    fun `rejects conflicting or invalid arguments`() {
        assertRejected("hi", "voice=en-us-local", "lang=en-US")
        assertRejected("hi", "voice=id-net", "offline=true")
        assertRejected("hi", "voice=missing")
        assertRejected("hi", "lang=!!")
        assertRejected("x".repeat(21))
        assertRejected("hi", "rate=5")
        assertRejected()
    }

    @Test
    fun `blocking speak reports stop and synthesis failure`() {
        for (failed in listOf(TtsOutcome.STOPPED, TtsOutcome.FAILED)) {
            source.outcome = failed
            assertThrows(ProviderException.FailureException::class.java) { speak("hi") }
        }
    }

    @Test
    fun `blocking speak gives up on a silent engine`() {
        source.outcome = null
        assertThrows(ProviderException.FailureException::class.java) { speak("hi") }
    }

    @Test
    fun `wait false returns without waiting or registering cancel`() {
        source.outcome = null
        var cancel: (() -> Unit)? = null
        vfs.action("/tts/speak", rawArgs = listOf("hi", "wait=false"), registerCancel = { cancel = it })
        assertEquals(null, cancel)
    }

    @Test
    fun `cancelling a blocking speak stops speech`() {
        source.outcome = null
        source.speaking = true
        var cancel: (() -> Unit)? = null
        assertThrows(ProviderException.FailureException::class.java) {
            vfs.action("/tts/speak", rawArgs = listOf("hi"), registerCancel = { hook ->
                cancel = hook
                hook()
            })
        }
        assertNotNull(cancel)
        assertEquals(1, source.stopCount)
    }

    @Test
    fun `stop action stops the source`() {
        assertEquals(ActionOutput.Ok, vfs.action("/tts/stop"))
        assertEquals(1, source.stopCount)
    }
}
