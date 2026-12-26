package com.kyufie.phonefs.providers

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** Reads media sessions, which the enabled notification listener is allowed to access. */
class AndroidMediaSource(private val context: Context) : MediaSource {

    private val sessionManager: MediaSessionManager by lazy {
        context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    }

    private val listenerComponent: ComponentName by lazy {
        ComponentName(context, PhoneFsNotificationListenerService::class.java)
    }

    override fun snapshot(): MediaSnapshot? = selectedController()?.toSnapshot()

    override fun seekTo(positionMs: Long): Boolean {
        val controller = selectedController() ?: return false
        controller.transportControls.seekTo(positionMs)
        return true
    }

    override fun send(command: MediaCommand): Boolean {
        val controls = selectedController()?.transportControls ?: return false
        when (command) {
            MediaCommand.PLAY -> controls.play()
            MediaCommand.PAUSE -> controls.pause()
            MediaCommand.NEXT -> controls.skipToNext()
            MediaCommand.PREVIOUS -> controls.skipToPrevious()
        }
        return true
    }

    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()

    override fun watch(onChanged: () -> Unit): () -> Unit {
        val handler = Handler(Looper.getMainLooper())
        val lock = Any()
        val registered = mutableListOf<Pair<MediaController, MediaController.Callback>>()
        var closed = false

        fun unregisterAll() {
            registered.forEach { (controller, callback) -> controller.unregisterCallback(callback) }
            registered.clear()
        }

        // Selection depends on every session's state, so each one is observed.
        fun observe(controllers: List<MediaController>) = synchronized(lock) {
            if (closed) return@synchronized
            unregisterAll()
            for (controller in controllers) {
                val callback = object : MediaController.Callback() {
                    override fun onPlaybackStateChanged(state: PlaybackState?) = onChanged()
                    override fun onMetadataChanged(metadata: MediaMetadata?) = onChanged()
                    override fun onSessionDestroyed() = onChanged()
                }
                controller.registerCallback(callback, handler)
                registered.add(controller to callback)
            }
        }

        val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            observe(controllers.orEmpty())
            onChanged()
        }
        try {
            sessionManager.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent, handler)
        } catch (_: SecurityException) {
            return {}
        }
        synchronized(lock) { observe(activeControllers()) }

        return {
            sessionManager.removeOnActiveSessionsChangedListener(sessionsListener)
            synchronized(lock) {
                closed = true
                unregisterAll()
            }
        }
    }

    private fun activeControllers(): List<MediaController> =
        try {
            sessionManager.getActiveSessions(listenerComponent)
        } catch (_: SecurityException) {
            emptyList()
        }

    private fun selectedController(): MediaController? =
        selectMediaSession(activeControllers()) { it.playbackState.toMediaState() == MediaState.PLAYING }

    private fun PlaybackState?.toMediaState(): MediaState = when (this?.state) {
        PlaybackState.STATE_PLAYING,
        PlaybackState.STATE_FAST_FORWARDING,
        PlaybackState.STATE_REWINDING,
        PlaybackState.STATE_BUFFERING,
        PlaybackState.STATE_SKIPPING_TO_NEXT,
        PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
        PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> MediaState.PLAYING
        PlaybackState.STATE_PAUSED -> MediaState.PAUSED
        else -> MediaState.STOPPED
    }

    private fun MediaController.toSnapshot(): MediaSnapshot {
        val playback = playbackState
        val data = metadata
        fun text(key: String, fallback: String): String =
            (data?.getText(key) ?: data?.getText(fallback))?.toString().orEmpty()
        return MediaSnapshot(
            state = playback.toMediaState(),
            packageName = packageName,
            title = text(MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
            artist = text(MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
            album = data?.getText(MediaMetadata.METADATA_KEY_ALBUM)?.toString().orEmpty(),
            durationMs = data?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 },
            positionMs = playback?.position?.takeIf { it >= 0 },
            positionUpdateTimeMs = playback?.lastPositionUpdateTime ?: 0L,
            speed = playback?.playbackSpeed,
            isMoving = playback?.state == PlaybackState.STATE_PLAYING ||
                playback?.state == PlaybackState.STATE_FAST_FORWARDING ||
                playback?.state == PlaybackState.STATE_REWINDING,
            canSeek = ((playback?.actions ?: 0L) and PlaybackState.ACTION_SEEK_TO) != 0L
        )
    }
}
