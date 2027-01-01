package com.kyufie.phonefs.providers

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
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
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.VfsUnit
import java.util.Locale
import java.util.MissingResourceException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** An installed engine voice. [locale] is a BCP 47 language tag. */
data class TtsVoice(val id: String, val locale: String, val needsNetwork: Boolean)

enum class TtsStream(val wireName: String) {
    MUSIC("music"),
    NOTIFICATION("notification"),
    ALARM("alarm")
}

enum class TtsQueue(val wireName: String) {
    ADD("add"),
    FLUSH("flush")
}

data class TtsSpeakRequest(
    val text: String,
    val voiceId: String,
    val ratePercent: Int,
    val pitchPercent: Int,
    val stream: TtsStream,
    val queue: TtsQueue
)

enum class TtsOutcome { DONE, STOPPED, FAILED }

/** Completion handle for one utterance. Only the first [complete] call counts. */
class TtsUtterance {
    private val done = CountDownLatch(1)
    private val result = AtomicReference<TtsOutcome?>()

    fun complete(outcome: TtsOutcome) {
        if (result.compareAndSet(null, outcome)) done.countDown()
    }

    /** Returns null if the utterance has not finished within [timeoutMillis]. */
    fun await(timeoutMillis: Long): TtsOutcome? {
        done.await(timeoutMillis, TimeUnit.MILLISECONDS)
        return result.get()
    }
}

/** Calls other than [stop] start the engine if needed and throw [ProviderException.FailureException] on failure. */
interface TtsSource {
    fun engine(): String
    fun voices(): List<TtsVoice>
    fun defaultVoiceId(): String?
    fun defaultLanguage(): String
    fun maxTextLength(): Int
    fun speak(request: TtsSpeakRequest): TtsUtterance
    fun isSpeaking(): Boolean

    /** Stops everything queued by this app and completes the pending utterances. */
    fun stop()
}

class AndroidTtsSource(context: Context) : TtsSource {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val pending = HashMap<String, TtsUtterance>()
    private var tts: TextToSpeech? = null
    private var nextId = 0L
    private val idleShutdown = Runnable { shutdownIfIdle() }

    @Synchronized
    override fun engine(): String = withEngine { engine ->
        engine.defaultEngine ?: throw failure("No text-to-speech engine is installed")
    }

    @Synchronized
    override fun voices(): List<TtsVoice> = withEngine { engine ->
        installedVoices(engine).map {
            TtsVoice(it.name, it.locale.toLanguageTag(), it.isNetworkConnectionRequired)
        }
    }

    @Synchronized
    override fun defaultVoiceId(): String? = withEngine { it.defaultVoice?.name }

    override fun defaultLanguage(): String = Locale.getDefault().toLanguageTag()

    override fun maxTextLength(): Int = TextToSpeech.getMaxSpeechInputLength()

    @Synchronized
    override fun speak(request: TtsSpeakRequest): TtsUtterance = withEngine { engine ->
        val voice = installedVoices(engine).firstOrNull { it.name == request.voiceId }
            ?: throw failure("Voice is no longer available: ${request.voiceId}")
        val usage = when (request.stream) {
            TtsStream.MUSIC -> AudioAttributes.USAGE_MEDIA
            TtsStream.NOTIFICATION -> AudioAttributes.USAGE_NOTIFICATION
            TtsStream.ALARM -> AudioAttributes.USAGE_ALARM
        }
        val attributes = AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        // A rejected setting must not fall back to another voice, which might use the network.
        if (engine.setVoice(voice) != TextToSpeech.SUCCESS) throw failure("Engine rejected voice: ${voice.name}")
        engine.setSpeechRate(request.ratePercent / 100f)
        engine.setPitch(request.pitchPercent / 100f)
        engine.setAudioAttributes(attributes)

        val queueMode = if (request.queue == TtsQueue.FLUSH) {
            completeAll(TtsOutcome.STOPPED)
            TextToSpeech.QUEUE_FLUSH
        } else {
            TextToSpeech.QUEUE_ADD
        }
        val id = "phonefs-${nextId++}"
        val utterance = TtsUtterance()
        pending[id] = utterance
        if (engine.speak(request.text, queueMode, null, id) != TextToSpeech.SUCCESS) {
            pending.remove(id)
            throw failure("Engine refused to speak")
        }
        utterance
    }

    @Synchronized
    override fun isSpeaking(): Boolean = tts?.isSpeaking == true

    @Synchronized
    override fun stop() {
        tts?.stop()
        // Not every Android version reports dropped utterances, so complete them here.
        completeAll(TtsOutcome.STOPPED)
    }

    private fun installedVoices(engine: TextToSpeech): List<Voice> = try {
        engine.voices.orEmpty().filterNot { TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in it.features }
    } catch (e: Exception) {
        // Some engines throw instead of returning an empty set.
        throw ProviderException.FailureException("Could not list engine voices", e)
    }

    private fun <T> withEngine(block: (TextToSpeech) -> T): T {
        handler.removeCallbacks(idleShutdown)
        try {
            return block(tts ?: start())
        } finally {
            handler.postDelayed(idleShutdown, IDLE_SHUTDOWN_MS)
        }
    }

    private fun start(): TextToSpeech {
        val ready = CountDownLatch(1)
        var status = TextToSpeech.ERROR
        val engine = TextToSpeech(appContext) {
            status = it
            ready.countDown()
        }
        val started = try {
            ready.await(START_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!started || status != TextToSpeech.SUCCESS) {
            engine.shutdown()
            throw failure(if (started) "Text-to-speech engine failed to start" else "Text-to-speech engine start timed out")
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) = Unit
            override fun onDone(utteranceId: String) = finish(utteranceId, TtsOutcome.DONE)
            override fun onStop(utteranceId: String, interrupted: Boolean) = finish(utteranceId, TtsOutcome.STOPPED)

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String) = finish(utteranceId, TtsOutcome.FAILED)
        })
        tts = engine
        return engine
    }

    @Synchronized
    private fun finish(id: String, outcome: TtsOutcome) {
        pending.remove(id)?.complete(outcome)
    }

    private fun completeAll(outcome: TtsOutcome) {
        pending.values.forEach { it.complete(outcome) }
        pending.clear()
    }

    @Synchronized
    private fun shutdownIfIdle() {
        val engine = tts ?: return
        if (engine.isSpeaking) {
            handler.postDelayed(idleShutdown, IDLE_SHUTDOWN_MS)
            return
        }
        completeAll(TtsOutcome.FAILED)
        engine.shutdown()
        tts = null
    }

    private fun failure(message: String) =
        ProviderException.FailureException(message, IllegalStateException(message))

    private companion object {
        const val START_TIMEOUT_MS = 5_000L
        const val IDLE_SHUTDOWN_MS = 60_000L
    }
}

class TtsProvider(
    private val source: TtsSource,
    private val pollMillis: Long = 1_000L,
    private val maxIdlePolls: Int = 10
) : VfsDriver {

    constructor(context: Context) : this(AndroidTtsSource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/tts")
        registry.registerFile("/tts/available", availableNode())
        registry.registerFile("/tts/engine", engineNode())
        registry.registerFile("/tts/voices", voicesNode())
        registry.registerFile("/tts/speak", speakNode())
        registry.registerFile("/tts/stop", stopNode())
    }

    private fun availableNode(): ReadableFileNode<Boolean> = object : ReadableFileNode<Boolean> {
        override val doc: String = "Whether the text-to-speech engine can be started and has an installed voice"
        override val outputFormat: OutputFormat<Boolean> = OutputFormats.Bool

        override fun readValue(): Boolean = try {
            source.voices().isNotEmpty()
        } catch (_: ProviderException.FailureException) {
            false
        }
    }

    private fun engineNode(): ReadableFileNode<String> = object : ReadableFileNode<String> {
        override val doc: String = "Package name of the default text-to-speech engine"
        override val outputFormat: OutputFormat<String> = OutputFormats.Line(allowBlank = false)

        override fun readValue(): String = source.engine()
    }

    private fun voicesNode(): ReadableFileNode<List<TtsVoice>> = object : ReadableFileNode<List<TtsVoice>> {
        override val doc: String = "Installed voices"
        override val outputFormat: OutputFormat<List<TtsVoice>> = VOICES_FORMAT

        override fun readValue(): List<TtsVoice> = source.voices().sortedWith(compareBy({ it.locale }, { it.id }))
    }

    private fun speakNode(): ActionFileNode = object : ActionFileNode {
        override val doc: String = "Speak text aloud and return the id of the voice used"
        override val outputFormat: OutputFormat<*> = OutputFormats.Line(allowBlank = false)

        override val actionArgs: List<ActionArg> = listOf(
            ActionArg(name = "text", type = ArgType.Text(), required = true, doc = "Text to speak"),
            ActionArg(
                name = "lang",
                type = ArgType.Text(),
                doc = "Language tag such as en-US, defaults to the phone language"
            ),
            ActionArg(
                name = "voice",
                type = ArgType.Text(),
                doc = "Voice id from voices, cannot be combined with lang"
            ),
            ActionArg(name = "offline", type = ArgType.Bool, default = "false", doc = "Never use a network voice"),
            ActionArg(
                name = "rate",
                type = ArgType.Integer(10, 400),
                default = "100",
                doc = "Speech rate",
                unit = VfsUnit.PERCENT
            ),
            ActionArg(
                name = "pitch",
                type = ArgType.Integer(25, 400),
                default = "100",
                doc = "Voice pitch",
                unit = VfsUnit.PERCENT
            ),
            ActionArg(
                name = "stream",
                type = ArgType.Choice(TtsStream.values().map { it.wireName }),
                default = TtsStream.MUSIC.wireName,
                doc = "Audio stream"
            ),
            ActionArg(
                name = "queue",
                type = ArgType.Choice(TtsQueue.values().map { it.wireName }),
                default = TtsQueue.ADD.wireName,
                doc = "Queue after or replace current speech"
            ),
            ActionArg(name = "wait", type = ArgType.Bool, default = "true", doc = "Wait until speech ends")
        )

        override fun action(args: ActionArgs): ActionOutput = action(args) {}

        override fun action(args: ActionArgs, registerCancel: (() -> Unit) -> Unit): ActionOutput {
            val text = args.string("text")
            val maxLength = source.maxTextLength()
            if (text.length > maxLength) {
                throw invalid("Text is longer than $maxLength characters")
            }
            val voice = selectVoice(args.optionalString("voice"), args.optionalString("lang"), args.bool("offline"))
            val request = TtsSpeakRequest(
                text = text,
                voiceId = voice.id,
                ratePercent = args.int("rate"),
                pitchPercent = args.int("pitch"),
                stream = TtsStream.values().first { it.wireName == args.string("stream") },
                queue = TtsQueue.values().first { it.wireName == args.string("queue") }
            )
            val utterance = source.speak(request)
            if (args.bool("wait")) {
                registerCancel {
                    source.stop()
                    utterance.complete(TtsOutcome.STOPPED)
                }
                awaitCompletion(utterance)
            }
            return ActionOutput.Text("${voice.id}\n")
        }
    }

    private fun stopNode(): ActionFileNode = object : ActionFileNode {
        override val doc: String = "Stop all speech queued by phonefs"
        override val outputFormat: OutputFormat<*> = OutputFormats.Ok

        override fun action(args: ActionArgs): ActionOutput {
            source.stop()
            return ActionOutput.Ok
        }
    }

    private fun selectVoice(voiceId: String?, lang: String?, offline: Boolean): TtsVoice {
        if (voiceId != null && lang != null) throw invalid("voice and lang cannot be combined")

        if (voiceId != null) {
            val voice = source.voices().firstOrNull { it.id == voiceId }
                ?: throw invalid("Unknown or not installed voice: $voiceId")
            if (offline && voice.needsNetwork) {
                throw invalid("Voice $voiceId needs the network, which offline=true forbids")
            }
            return voice
        }

        val tag = lang ?: source.defaultLanguage()
        val wanted = Locale.forLanguageTag(tag)
        if (wanted.language.isEmpty()) throw invalid("Invalid language tag: $tag")

        val matches = source.voices().filter { sameLanguage(Locale.forLanguageTag(it.locale), wanted) }
        if (matches.isEmpty()) throw invalid("No installed voice for language $tag")
        val candidates = matches.filter { !offline || !it.needsNetwork }
        if (candidates.isEmpty()) throw invalid("No offline voice for language $tag")

        val defaultId = source.defaultVoiceId()
        return candidates.sortedWith(
            compareBy<TtsVoice> { it.needsNetwork }
                .thenBy { !sameRegion(Locale.forLanguageTag(it.locale), wanted) }
                .thenBy { it.id != defaultId }
                .thenBy { it.id }
        ).first()
    }

    private fun awaitCompletion(utterance: TtsUtterance) {
        var idlePolls = 0
        var outcome: TtsOutcome?
        try {
            while (true) {
                outcome = utterance.await(pollMillis)
                if (outcome != null) break
                // Guards against an engine that never reports back.
                idlePolls = if (source.isSpeaking()) 0 else idlePolls + 1
                if (idlePolls >= maxIdlePolls) throw failure("Engine did not report the end of speech")
            }
        } catch (_: InterruptedException) {
            source.stop()
            Thread.currentThread().interrupt()
            return
        }
        when (outcome) {
            TtsOutcome.STOPPED -> throw failure("Speech was stopped before it finished")
            TtsOutcome.FAILED -> throw failure("Speech synthesis failed")
            else -> Unit
        }
    }

    // ISO 639-2 codes make aliases such as id/in and en/eng compare equal.
    private fun sameLanguage(a: Locale, b: Locale): Boolean = iso3Language(a) == iso3Language(b)

    private fun iso3Language(locale: Locale): String = try {
        locale.isO3Language
    } catch (_: MissingResourceException) {
        locale.language
    }

    private fun sameRegion(a: Locale, b: Locale): Boolean = b.country.isEmpty() || a.country == b.country

    private fun invalid(message: String) = ProviderException.InvalidValueException(message)

    private fun failure(message: String) =
        ProviderException.FailureException(message, IllegalStateException(message))

    private companion object {
        val VOICES_FORMAT = OutputFormats.Lines(
            OutputFormats.Row<TtsVoice>(
                listOf(
                    OutputFormats.field("id", OutputFormats.EscapedLine) { it.id },
                    OutputFormats.field("locale", OutputFormats.Line()) { it.locale },
                    OutputFormats.field("needs_network", OutputFormats.Bool) { it.needsNetwork }
                )
            )
        )
    }
}
