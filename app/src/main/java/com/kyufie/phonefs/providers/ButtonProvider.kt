package com.kyufie.phonefs.providers

import android.view.KeyEvent
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ReadableFileNode
import com.kyufie.phonefs.vfs.TextOutputFormat
import com.kyufie.phonefs.vfs.ValueParsers
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.WatchMode
import com.kyufie.phonefs.vfs.WatchableFileNode
import com.kyufie.phonefs.vfs.WritableFileNode
import com.kyufie.phonefs.vfs.subscribeStateChanges
import java.util.concurrent.CopyOnWriteArraySet

enum class Button(val wireName: String, val keyCode: Int) {
    VOLUME_UP("volume_up", KeyEvent.KEYCODE_VOLUME_UP),
    VOLUME_DOWN("volume_down", KeyEvent.KEYCODE_VOLUME_DOWN),
    CAMERA("camera", KeyEvent.KEYCODE_CAMERA);

    companion object {
        fun fromKeyCode(keyCode: Int): Button? = entries.firstOrNull { it.keyCode == keyCode }
    }
}

data class ButtonEvent(
    val button: Button,
    val isDown: Boolean,
    val timeMillis: Long,
    val heldMillis: Long
)

interface ButtonSource {
    fun isGrabbed(button: Button): Boolean
    fun setGrabbed(button: Button, grabbed: Boolean)
    fun watchGrab(onChanged: () -> Unit): () -> Unit
    fun watchEvents(buttons: Set<Button>, onEvent: (ButtonEvent) -> Unit): () -> Unit
}

/**
 * In-memory button state shared by the VFS and the accessibility service. It is never
 * persisted: going offline (server stopped) releases all grabs.
 */
class ButtonHub(private val clock: () -> Long = System::currentTimeMillis) : ButtonSource {

    private class Watcher(val buttons: Set<Button>, val onEvent: (ButtonEvent) -> Unit)

    private val watchers = CopyOnWriteArraySet<Watcher>()
    private val grabListeners = CopyOnWriteArraySet<() -> Unit>()
    private val grabbed = mutableSetOf<Button>()

    /** Buttons currently held down, mapped to whether their press is hidden from Android. */
    private val pressed = mutableMapOf<Button, Boolean>()
    private var isOnline = false

    fun setOnline(online: Boolean) {
        synchronized(this) {
            isOnline = online
            if (!online) grabbed.clear()
        }
        notifyGrabChanged()
    }

    /**
     * Handles a key going down, including auto-repeats. Returns whether to consume it.
     * The choice is made on the first down and kept until the matching [release].
     */
    fun press(button: Button): Boolean {
        val consume = synchronized(this) {
            pressed[button]?.let { return it }
            if (!isOnline) return false
            val consume = button in grabbed && watchers.any { button in it.buttons }
            pressed[button] = consume
            consume
        }
        dispatch(ButtonEvent(button, isDown = true, timeMillis = clock(), heldMillis = 0))
        return consume
    }

    /** Handles a key going up. Returns whether to consume it. */
    fun release(button: Button, heldMillis: Long): Boolean {
        val consume = synchronized(this) { pressed.remove(button) } ?: return false
        dispatch(ButtonEvent(button, isDown = false, timeMillis = clock(), heldMillis = heldMillis))
        return consume
    }

    /** Forgets held buttons, for when key events stop arriving. */
    @Synchronized
    fun reset() {
        pressed.clear()
    }

    @Synchronized
    override fun isGrabbed(button: Button): Boolean = button in grabbed

    override fun setGrabbed(button: Button, grabbed: Boolean) {
        synchronized(this) {
            if (grabbed) this.grabbed.add(button) else this.grabbed.remove(button)
        }
        notifyGrabChanged()
    }

    override fun watchGrab(onChanged: () -> Unit): () -> Unit {
        grabListeners.add(onChanged)
        return { grabListeners.remove(onChanged) }
    }

    override fun watchEvents(buttons: Set<Button>, onEvent: (ButtonEvent) -> Unit): () -> Unit {
        val watcher = Watcher(buttons, onEvent)
        watchers.add(watcher)
        return { watchers.remove(watcher) }
    }

    private fun dispatch(event: ButtonEvent) {
        watchers.forEach { if (event.button in it.buttons) it.onEvent(event) }
    }

    private fun notifyGrabChanged() {
        grabListeners.forEach { it() }
    }

    companion object {
        /** The instance used by the `:service` process. */
        val shared = ButtonHub()
    }
}

/**
 * Exposes hardware buttons under `/button`.
 */
class ButtonProvider(
    private val source: ButtonSource = ButtonHub.shared,
    private val cameraSupported: Boolean = true
) : VfsDriver {

    override fun register(registry: VfsRegistry) {
        registry.registerFile(
            "/button/events",
            eventsNode(
                doc = "Presses of any button as TSV (event, button, time_ms, held_ms), event is down or up",
                buttons = Button.entries.toSet(),
                format = ALL_EVENTS_FORMAT
            )
        )
        for (button in Button.entries) {
            val base = "/button/${button.wireName}"
            val supported = button != Button.CAMERA || cameraSupported
            registry.registerFile(
                "$base/events",
                eventsNode(
                    doc = "Presses of this button as TSV (event, time_ms, held_ms), event is down or up",
                    buttons = setOf(button),
                    supported = supported,
                    format = BUTTON_EVENTS_FORMAT
                )
            )
            registry.registerFile("$base/grab", grabNode(button, supported))
        }
    }

    private fun eventsNode(
        doc: String,
        buttons: Set<Button>,
        supported: Boolean = true,
        format: TextOutputFormat<ButtonEvent>
    ): FileNode = object : WatchableFileNode<ButtonEvent> {
        override val doc = doc
        override val outputFormat = format
        override val watchMode = WatchMode.EVENT

        override fun isSupported(): Boolean = supported

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
            if (op == VfsOperation.WATCH) setOf(VfsPermissions.ACCESSIBILITY) else emptySet()

        override fun subscribe(emit: (ButtonEvent) -> Unit): () -> Unit =
            source.watchEvents(buttons, emit)
    }

    private fun grabNode(button: Button, supported: Boolean): FileNode =
        object : ReadableFileNode<Boolean>, WritableFileNode<Boolean>, WatchableFileNode<Boolean> {
            override val doc =
                "Whether presses are hidden from Android while this button is watched (true/false)"
            override val outputFormat = OutputFormats.Bool

            override fun isSupported(): Boolean = supported

            override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
                if (op == VfsOperation.WRITE) setOf(VfsPermissions.ACCESSIBILITY) else emptySet()

            override fun readValue(): Boolean = source.isGrabbed(button)

            override fun validateInput(content: String): Boolean =
                ValueParsers.boolean("grab")(content)

            override fun writeValue(value: Boolean) {
                source.setGrabbed(button, value)
            }

            override fun subscribe(emit: (Boolean) -> Unit): () -> Unit =
                subscribeStateChanges(::readValue, OutputFormats.Bool, source::watchGrab, emit)
        }

    private enum class ButtonAction(val wireName: String) {
        DOWN("down"),
        UP("up")
    }

    private companion object {
        val ACTION_FORMAT = OutputFormats.enumChoice(ButtonAction.entries) { it.wireName }
        val BUTTON_FORMAT = OutputFormats.enumChoice(Button.entries) { it.wireName }

        val EVENT_FIELD = OutputFormats.field<ButtonEvent, ButtonAction>("event", ACTION_FORMAT) {
            if (it.isDown) ButtonAction.DOWN else ButtonAction.UP
        }
        val BUTTON_FIELD = OutputFormats.field<ButtonEvent, Button>("button", BUTTON_FORMAT) { it.button }
        val TIME_FIELD = OutputFormats.field<ButtonEvent, Long>("time_ms", OutputFormats.LongInteger) { it.timeMillis }
        val HELD_FIELD = OutputFormats.field<ButtonEvent, Long>("held_ms", OutputFormats.LongInteger) { it.heldMillis }

        val ALL_EVENTS_FORMAT = OutputFormats.Row(listOf(EVENT_FIELD, BUTTON_FIELD, TIME_FIELD, HELD_FIELD))
        val BUTTON_EVENTS_FORMAT = OutputFormats.Row(listOf(EVENT_FIELD, TIME_FIELD, HELD_FIELD))
    }
}
