package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ReadableFileNode
import com.kyufie.phonefs.vfs.TextOutputFormat
import com.kyufie.phonefs.vfs.ValueParsers
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.WatchMode
import com.kyufie.phonefs.vfs.WatchableFileNode
import com.kyufie.phonefs.vfs.WritableFileNode
import com.kyufie.phonefs.vfs.subscribeStateChanges
import java.util.concurrent.CopyOnWriteArraySet

/** Tiles are declared statically in the manifest, one service per slot. */
const val TILE_COUNT = 4

enum class TileState(val wireName: String) {
    ACTIVE("active"),
    INACTIVE("inactive"),
    UNAVAILABLE("unavailable")
}

enum class TileIcon(val wireName: String) {
    DEFAULT("default"),
    PLAY("play"),
    PAUSE("pause"),
    POWER("power"),
    HOME("home"),
    STAR("star"),
    BELL("bell"),
    LIGHTBULB("lightbulb")
}

data class TileConfig(
    val label: String,
    val subtitle: String = "",
    val state: TileState = TileState.INACTIVE,
    val icon: TileIcon = TileIcon.DEFAULT
)

data class TileClick(
    val slot: Int,
    val timeMillis: Long
)

interface TileSource {
    fun config(slot: Int): TileConfig
    fun update(slot: Int, transform: (TileConfig) -> TileConfig)
    fun watchConfig(onChanged: () -> Unit): () -> Unit
    fun watchClicks(onClick: (TileClick) -> Unit): () -> Unit
}

/**
 * In-memory tile state shared by the VFS and the tile services. It is never persisted:
 * going offline (server stopped) restores the defaults.
 */
class TileHub(private val clock: () -> Long = System::currentTimeMillis) : TileSource {

    private val configs = Array(TILE_COUNT) { defaultConfig(it + 1) }
    private val configListeners = CopyOnWriteArraySet<() -> Unit>()
    private val clickListeners = CopyOnWriteArraySet<(TileClick) -> Unit>()

    /** Whether the SSH server is running. */
    @Volatile
    var isOnline = false
        private set

    fun setOnline(online: Boolean) {
        synchronized(this) {
            isOnline = online
            if (!online) {
                for (index in configs.indices) configs[index] = defaultConfig(index + 1)
            }
        }
        notifyConfigChanged()
    }

    @Synchronized
    override fun config(slot: Int): TileConfig = configs[slot - 1]

    override fun update(slot: Int, transform: (TileConfig) -> TileConfig) {
        synchronized(this) {
            configs[slot - 1] = transform(configs[slot - 1])
        }
        notifyConfigChanged()
    }

    /** Reports a tap. Taps are dropped, not queued, when nobody can receive them. */
    fun click(slot: Int) {
        val click = synchronized(this) {
            if (!isOnline || configs[slot - 1].state == TileState.UNAVAILABLE) return
            TileClick(slot, clock())
        }
        clickListeners.forEach { it(click) }
    }

    override fun watchConfig(onChanged: () -> Unit): () -> Unit {
        configListeners.add(onChanged)
        return { configListeners.remove(onChanged) }
    }

    override fun watchClicks(onClick: (TileClick) -> Unit): () -> Unit {
        clickListeners.add(onClick)
        return { clickListeners.remove(onClick) }
    }

    private fun notifyConfigChanged() {
        configListeners.forEach { it() }
    }

    private fun defaultConfig(slot: Int) = TileConfig(label = "PhoneFS $slot")

    companion object {
        /** The instance used by the `:service` process. */
        val shared = TileHub()
    }
}

/**
 * Exposes Quick Settings tiles under `/tile`.
 */
class TileProvider(
    private val source: TileSource = TileHub.shared,
    private val subtitleSupported: Boolean = true
) : VfsDriver {

    override fun register(registry: VfsRegistry) {
        registry.registerFile(
            "/tile/events",
            eventsNode("Taps on any tile as TSV (event, tile, time_ms)", format = ALL_EVENTS_FORMAT)
        )
        for (slot in 1..TILE_COUNT) {
            registerTile(registry, slot)
        }
    }

    private fun registerTile(registry: VfsRegistry, slot: Int) {
        val base = "/tile/$slot"

        registry.registerFile(
            "$base/label",
            configNode(
                slot,
                doc = "Tile title",
                format = OutputFormats.Line(allowBlank = false),
                reader = { it.label },
                parser = ValueParsers.line("label"),
                writer = { config, value -> config.copy(label = value) }
            )
        )
        registry.registerFile(
            "$base/subtitle",
            configNode(
                slot,
                doc = "Tile second line, may be empty (Android 10+)",
                supported = subtitleSupported,
                format = OutputFormats.Line(allowBlank = true),
                reader = { it.subtitle },
                parser = ValueParsers.line("subtitle", allowBlank = true),
                writer = { config, value -> config.copy(subtitle = value) }
            )
        )
        registry.registerFile(
            "$base/state",
            configNode(
                slot,
                doc = "Tile state (${TileState.entries.joinToString(", ") { it.wireName }})",
                format = STATE_FORMAT,
                reader = { it.state },
                parser = ValueParsers.choice("state", TileState.entries) { it.wireName },
                writer = { config, value -> config.copy(state = value) }
            )
        )
        registry.registerFile(
            "$base/icon",
            configNode(
                slot,
                doc = "Tile icon (${TileIcon.entries.joinToString(", ") { it.wireName }})",
                format = ICON_FORMAT,
                reader = { it.icon },
                parser = ValueParsers.choice("icon", TileIcon.entries) { it.wireName },
                writer = { config, value -> config.copy(icon = value) }
            )
        )
        registry.registerFile(
            "$base/events",
            eventsNode("Taps on this tile as TSV (event, time_ms)", slot, TILE_EVENTS_FORMAT)
        )
    }

    private fun <T> configNode(
        slot: Int,
        doc: String,
        supported: Boolean = true,
        format: TextOutputFormat<T>,
        reader: (TileConfig) -> T,
        parser: (String) -> T,
        writer: (TileConfig, T) -> TileConfig
    ): FileNode {
        val readCurrent = { reader(source.config(slot)) }
        return object : ReadableFileNode<T>, WritableFileNode<T>, WatchableFileNode<T> {
            override val doc = doc
            override val outputFormat = format

            override fun isSupported(): Boolean = supported

            override fun readValue(): T = readCurrent()

            override fun validateInput(content: String): T = parser(content)

            override fun writeValue(value: T) {
                source.update(slot) { writer(it, value) }
            }

            override fun subscribe(emit: (T) -> Unit): () -> Unit =
                subscribeStateChanges(readCurrent, format, source::watchConfig, emit)
        }
    }

    /** A watch-only event stream of taps, limited to [slot] unless it is null. */
    private fun eventsNode(
        doc: String,
        slot: Int? = null,
        format: TextOutputFormat<TileClick>
    ): FileNode = object : WatchableFileNode<TileClick> {
        override val doc = doc
        override val outputFormat = format
        override val watchMode = WatchMode.EVENT

        override fun subscribe(emit: (TileClick) -> Unit): () -> Unit =
            source.watchClicks { click ->
                if (slot == null || click.slot == slot) emit(click)
            }
    }

    private enum class TileEventType(val wireName: String) {
        CLICK("click")
    }

    private companion object {
        val STATE_FORMAT = OutputFormats.enumChoice(TileState.entries) { it.wireName }
        val ICON_FORMAT = OutputFormats.enumChoice(TileIcon.entries) { it.wireName }
        val EVENT_TYPE_FORMAT = OutputFormats.enumChoice(TileEventType.entries) { it.wireName }

        val EVENT_FIELD = OutputFormats.field<TileClick, TileEventType>("event", EVENT_TYPE_FORMAT) { TileEventType.CLICK }
        val TILE_FIELD = OutputFormats.field<TileClick, Int>("tile", OutputFormats.Integer) { it.slot }
        val TIME_FIELD = OutputFormats.field<TileClick, Long>("time_ms", OutputFormats.LongInteger) { it.timeMillis }

        val ALL_EVENTS_FORMAT = OutputFormats.Row(listOf(EVENT_FIELD, TILE_FIELD, TIME_FIELD))
        val TILE_EVENTS_FORMAT = OutputFormats.Row(listOf(EVENT_FIELD, TIME_FIELD))
    }
}
