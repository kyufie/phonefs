package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.ValueParsers
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.WatchMode
import com.kyufie.phonefs.vfs.WritableFileNode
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
    val timeMillis: Long,
    val state: TileState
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
            val state = configs[slot - 1].state
            if (!isOnline || state == TileState.UNAVAILABLE) return
            TileClick(slot, clock(), state)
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
            eventsNode("Taps on any tile as TSV (event, tile, time_ms, state)") { click ->
                "click\t${click.slot}\t${click.timeMillis}\t${click.state.wireName}\n"
            }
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
                reader = { it.state.wireName },
                parser = ValueParsers.choice("state", TileState.entries) { it.wireName },
                writer = { config, value -> config.copy(state = value) }
            )
        )
        registry.registerFile(
            "$base/icon",
            configNode(
                slot,
                doc = "Tile icon (${TileIcon.entries.joinToString(", ") { it.wireName }})",
                reader = { it.icon.wireName },
                parser = ValueParsers.choice("icon", TileIcon.entries) { it.wireName },
                writer = { config, value -> config.copy(icon = value) }
            )
        )
        registry.registerFile(
            "$base/events",
            eventsNode("Taps on this tile as TSV (event, time_ms, state)", slot) { click ->
                "click\t${click.timeMillis}\t${click.state.wireName}\n"
            }
        )
    }

    private fun <T> configNode(
        slot: Int,
        doc: String,
        supported: Boolean = true,
        reader: (TileConfig) -> String,
        parser: (String) -> T,
        writer: (TileConfig, T) -> TileConfig
    ): FileNode = object : WritableFileNode<T> {
        override val doc = doc

        override val capabilities =
            setOf(VfsOperation.READ, VfsOperation.WRITE, VfsOperation.WATCH)

        override fun isSupported(): Boolean = supported

        override fun read(): String = "${reader(source.config(slot))}\n"

        override fun validateInput(content: String): T = parser(content)

        override fun writeValue(value: T) {
            source.update(slot) { writer(it, value) }
        }

        override fun subscribe(emit: (String) -> Unit): () -> Unit {
            val lock = Any()
            return synchronized(lock) {
                var lastEmitted = read()
                source.watchConfig {
                    synchronized(lock) {
                        val current = read()
                        if (current != lastEmitted) {
                            lastEmitted = current
                            emit(current)
                        }
                    }
                }
            }
        }
    }

    /** A watch-only event stream of taps, limited to [slot] unless it is null. */
    private fun eventsNode(
        doc: String,
        slot: Int? = null,
        format: (TileClick) -> String
    ): FileNode = object : FileNode {
        override val doc = doc

        override val capabilities = setOf(VfsOperation.WATCH)

        override val watchMode = WatchMode.EVENT

        override fun read(): String {
            throw UnsupportedOperationException("Tile events are watch-only")
        }

        override fun subscribe(emit: (String) -> Unit): () -> Unit =
            source.watchClicks { click ->
                if (slot == null || click.slot == slot) emit(format(click))
            }
    }
}
