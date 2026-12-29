package com.kyufie.phonefs.providers

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.PhoneStateListener
import android.telephony.ServiceState
import android.telephony.SignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import java.util.concurrent.Executor

enum class CellularNetworkType(val wireName: String) {
    NR("nr"),
    LTE("lte"),
    HSPA("hspa"),
    UMTS("umts"),
    EDGE("edge"),
    GPRS("gprs"),
    CDMA("cdma"),
    EVDO("evdo"),
    RTT_1X("1xrtt"),
    NONE("none"),
    UNKNOWN("unknown")
}

enum class CellularDataState(val wireName: String) {
    CONNECTED("connected"),
    CONNECTING("connecting"),
    DISCONNECTED("disconnected"),
    SUSPENDED("suspended"),
    DISCONNECTING("disconnecting"),
    UNKNOWN("unknown")
}

enum class CellularSimState(val wireName: String) {
    READY("ready"),
    ABSENT("absent"),
    PIN_REQUIRED("pin_required"),
    PUK_REQUIRED("puk_required"),
    NETWORK_LOCKED("network_locked"),
    NOT_READY("not_ready"),
    PERM_DISABLED("perm_disabled"),
    CARD_IO_ERROR("card_io_error"),
    CARD_RESTRICTED("card_restricted"),
    UNKNOWN("unknown")
}

enum class CellularCallState(val wireName: String) {
    IDLE("idle"),
    RINGING("ringing"),
    OFFHOOK("offhook"),
    UNKNOWN("unknown")
}

data class CellularSnapshot(
    val carrier: String?,
    val networkType: CellularNetworkType,
    val dataEnabled: Boolean,
    val dataState: CellularDataState,
    val signalLevel: Int?,
    val roaming: Boolean,
    val simState: CellularSimState,
    val callState: CellularCallState,
    val ipAddresses: List<String> = emptyList()
)

interface CellularSource {
    fun isSupported(): Boolean
    fun slotCount(): Int
    fun snapshot(slotIndex: Int?): CellularSnapshot
    fun watch(slotIndex: Int?, onChanged: () -> Unit): () -> Unit
}

class AndroidCellularSource(private val context: Context) : CellularSource {

    private val telephonyManager: TelephonyManager? by lazy {
        context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    }

    private val subscriptionManager: SubscriptionManager? by lazy {
        context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
    }

    private val connectivityManager: ConnectivityManager? by lazy {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }

    override fun isSupported(): Boolean {
        return context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) &&
            telephonyManager != null
    }

    @Suppress("DEPRECATION")
    override fun slotCount(): Int {
        val tm = telephonyManager ?: return 0
        val count = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tm.activeModemCount
        } else {
            tm.phoneCount
        }
        return count.coerceAtLeast(1)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    override fun snapshot(slotIndex: Int?): CellularSnapshot {
        val baseTm = telephonyManager ?: return emptySnapshot(simState = CellularSimState.UNKNOWN)
        val tm = resolveTelephonyManager(baseTm, slotIndex)
            ?: return emptySnapshot(simState = mapSimState(readSlotSimState(baseTm, slotIndex)))

        val simState = if (slotIndex != null) {
            mapSimState(readSlotSimState(baseTm, slotIndex))
        } else {
            mapSimState(tm.simState)
        }

        val carrier = tm.networkOperatorName?.takeIf { it.isNotBlank() }
        val networkType = try {
            mapNetworkType(tm.dataNetworkType)
        } catch (_: SecurityException) {
            CellularNetworkType.UNKNOWN
        }
        val dataEnabled = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                tm.isDataEnabled
            } else {
                tm.dataState == TelephonyManager.DATA_CONNECTED ||
                    tm.dataState == TelephonyManager.DATA_CONNECTING
            }
        } catch (_: SecurityException) {
            false
        }
        val dataState = mapDataState(tm.dataState)
        val signalLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            tm.signalStrength?.level?.takeIf { it in 0..4 }
        } else {
            null
        }
        val roaming = tm.isNetworkRoaming
        val callState = try {
            mapCallState(tm.callState)
        } catch (_: SecurityException) {
            CellularCallState.UNKNOWN
        }

        val ipAddresses = if (slotIndex == null) {
            readTransportIpAddresses(
                connectivityManager,
                NetworkCapabilities.TRANSPORT_CELLULAR
            )
        } else {
            emptyList()
        }

        return CellularSnapshot(
            carrier = carrier,
            networkType = networkType,
            dataEnabled = dataEnabled,
            dataState = dataState,
            signalLevel = signalLevel,
            roaming = roaming,
            simState = simState,
            callState = callState,
            ipAddresses = ipAddresses
        )
    }

    override fun watch(slotIndex: Int?, onChanged: () -> Unit): () -> Unit {
        val baseTm = telephonyManager ?: return {}
        val tm = resolveTelephonyManager(baseTm, slotIndex) ?: baseTm

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                onChanged()
            }
        }
        val filter = IntentFilter().apply {
            addAction(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
            addAction("android.intent.action.SIM_STATE_CHANGED")
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        val unregTelephony = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerTelephonyCallbackApi31(tm, onChanged)
        } else {
            registerPhoneStateListenerLegacy(tm, onChanged)
        }
        val unregNet = if (slotIndex == null) {
            watchTransportNetwork(
                connectivityManager,
                NetworkCapabilities.TRANSPORT_CELLULAR,
                onChanged
            )
        } else {
            {}
        }

        return {
            context.unregisterReceiver(receiver)
            unregTelephony()
            unregNet()
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerTelephonyCallbackApi31(
        tm: TelephonyManager,
        onChanged: () -> Unit
    ): () -> Unit {
        val mainHandler = Handler(Looper.getMainLooper())
        val executor = Executor { command -> mainHandler.post(command) }
        val callback = object : TelephonyCallback(),
            TelephonyCallback.SignalStrengthsListener,
            TelephonyCallback.DataConnectionStateListener,
            TelephonyCallback.ServiceStateListener,
            TelephonyCallback.CallStateListener {
            override fun onSignalStrengthsChanged(signalStrength: SignalStrength) = onChanged()
            override fun onDataConnectionStateChanged(state: Int, networkType: Int) = onChanged()
            override fun onServiceStateChanged(serviceState: ServiceState) = onChanged()
            override fun onCallStateChanged(state: Int) = onChanged()
        }
        return try {
            tm.registerTelephonyCallback(executor, callback)
            val unsub: () -> Unit = { tm.unregisterTelephonyCallback(callback) }
            unsub
        } catch (_: SecurityException) {
            // Fallback without CallStateListener if READ_PHONE_STATE is not granted.
            val basicCallback = object : TelephonyCallback(),
                TelephonyCallback.SignalStrengthsListener,
                TelephonyCallback.ServiceStateListener {
                override fun onSignalStrengthsChanged(signalStrength: SignalStrength) = onChanged()
                override fun onServiceStateChanged(serviceState: ServiceState) = onChanged()
            }
            try {
                tm.registerTelephonyCallback(executor, basicCallback)
                val unsub: () -> Unit = { tm.unregisterTelephonyCallback(basicCallback) }
                unsub
            } catch (_: SecurityException) {
                {}
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun registerPhoneStateListenerLegacy(
        tm: TelephonyManager,
        onChanged: () -> Unit
    ): () -> Unit {
        val mainHandler = Handler(Looper.getMainLooper())
        var listener: PhoneStateListener? = null
        mainHandler.post {
            @Suppress("DEPRECATION")
            val l = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onSignalStrengthsChanged(signalStrength: SignalStrength?) = onChanged()
                @Deprecated("Deprecated in Java")
                override fun onDataConnectionStateChanged(state: Int, networkType: Int) = onChanged()
                @Deprecated("Deprecated in Java")
                override fun onServiceStateChanged(serviceState: ServiceState?) = onChanged()
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) = onChanged()
            }
            listener = l
            try {
                tm.listen(
                    l,
                    PhoneStateListener.LISTEN_SIGNAL_STRENGTHS or
                        PhoneStateListener.LISTEN_DATA_CONNECTION_STATE or
                        PhoneStateListener.LISTEN_SERVICE_STATE or
                        PhoneStateListener.LISTEN_CALL_STATE
                )
            } catch (_: SecurityException) {
                // Ignore if READ_PHONE_STATE is not granted.
            }
        }
        return {
            mainHandler.post {
                listener?.let { tm.listen(it, PhoneStateListener.LISTEN_NONE) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolveTelephonyManager(
        baseTm: TelephonyManager,
        slotIndex: Int?
    ): TelephonyManager? {
        if (slotIndex == null) {
            val defaultSubId = SubscriptionManager.getDefaultDataSubscriptionId()
            return if (defaultSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                baseTm.createForSubscriptionId(defaultSubId)
            } else {
                baseTm
            }
        }
        val subInfo = try {
            @Suppress("DEPRECATION")
            subscriptionManager?.activeSubscriptionInfoList?.firstOrNull {
                it.simSlotIndex == slotIndex
            }
        } catch (_: SecurityException) {
            null
        } ?: return null
        return baseTm.createForSubscriptionId(subInfo.subscriptionId)
    }

    @Suppress("DEPRECATION")
    private fun readSlotSimState(baseTm: TelephonyManager, slotIndex: Int?): Int {
        if (slotIndex == null) return baseTm.simState
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            baseTm.getSimState(slotIndex)
        } else {
            baseTm.simState
        }
    }

    private fun emptySnapshot(simState: CellularSimState): CellularSnapshot {
        return CellularSnapshot(
            carrier = null,
            networkType = CellularNetworkType.NONE,
            dataEnabled = false,
            dataState = CellularDataState.DISCONNECTED,
            signalLevel = null,
            roaming = false,
            simState = simState,
            callState = CellularCallState.IDLE
        )
    }

    @Suppress("DEPRECATION")
    private fun mapNetworkType(type: Int): CellularNetworkType {
        return when (type) {
            TelephonyManager.NETWORK_TYPE_NR -> CellularNetworkType.NR
            TelephonyManager.NETWORK_TYPE_LTE -> CellularNetworkType.LTE
            TelephonyManager.NETWORK_TYPE_HSPAP,
            TelephonyManager.NETWORK_TYPE_HSPA,
            TelephonyManager.NETWORK_TYPE_HSDPA,
            TelephonyManager.NETWORK_TYPE_HSUPA -> CellularNetworkType.HSPA
            TelephonyManager.NETWORK_TYPE_UMTS -> CellularNetworkType.UMTS
            TelephonyManager.NETWORK_TYPE_EDGE -> CellularNetworkType.EDGE
            TelephonyManager.NETWORK_TYPE_GPRS -> CellularNetworkType.GPRS
            TelephonyManager.NETWORK_TYPE_CDMA -> CellularNetworkType.CDMA
            TelephonyManager.NETWORK_TYPE_EVDO_0,
            TelephonyManager.NETWORK_TYPE_EVDO_A,
            TelephonyManager.NETWORK_TYPE_EVDO_B -> CellularNetworkType.EVDO
            TelephonyManager.NETWORK_TYPE_1xRTT -> CellularNetworkType.RTT_1X
            TelephonyManager.NETWORK_TYPE_UNKNOWN -> CellularNetworkType.NONE
            else -> CellularNetworkType.UNKNOWN
        }
    }

    private fun mapDataState(state: Int): CellularDataState {
        return when (state) {
            TelephonyManager.DATA_CONNECTED -> CellularDataState.CONNECTED
            TelephonyManager.DATA_CONNECTING -> CellularDataState.CONNECTING
            TelephonyManager.DATA_DISCONNECTED -> CellularDataState.DISCONNECTED
            TelephonyManager.DATA_SUSPENDED -> CellularDataState.SUSPENDED
            TelephonyManager.DATA_DISCONNECTING -> CellularDataState.DISCONNECTING
            else -> CellularDataState.UNKNOWN
        }
    }

    private fun mapSimState(state: Int): CellularSimState {
        return when (state) {
            TelephonyManager.SIM_STATE_READY -> CellularSimState.READY
            TelephonyManager.SIM_STATE_ABSENT -> CellularSimState.ABSENT
            TelephonyManager.SIM_STATE_PIN_REQUIRED -> CellularSimState.PIN_REQUIRED
            TelephonyManager.SIM_STATE_PUK_REQUIRED -> CellularSimState.PUK_REQUIRED
            TelephonyManager.SIM_STATE_NETWORK_LOCKED -> CellularSimState.NETWORK_LOCKED
            TelephonyManager.SIM_STATE_NOT_READY -> CellularSimState.NOT_READY
            TelephonyManager.SIM_STATE_PERM_DISABLED -> CellularSimState.PERM_DISABLED
            TelephonyManager.SIM_STATE_CARD_IO_ERROR -> CellularSimState.CARD_IO_ERROR
            TelephonyManager.SIM_STATE_CARD_RESTRICTED -> CellularSimState.CARD_RESTRICTED
            else -> CellularSimState.UNKNOWN
        }
    }

    private fun mapCallState(state: Int): CellularCallState {
        return when (state) {
            TelephonyManager.CALL_STATE_IDLE -> CellularCallState.IDLE
            TelephonyManager.CALL_STATE_RINGING -> CellularCallState.RINGING
            TelephonyManager.CALL_STATE_OFFHOOK -> CellularCallState.OFFHOOK
            else -> CellularCallState.UNKNOWN
        }
    }
}

/**
 * Exposes cellular and per-SIM state under `/net/cellular`.
 */
class CellularProvider(
    private val source: CellularSource
) : VfsDriver {

    constructor(context: Context) : this(AndroidCellularSource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/net/cellular")
        registry.registerFile(
            "/net/cellular/present",
            netNode(
                doc = "Whether cellular telephony hardware is present (true/false)",
                format = OutputFormats.Bool,
                watchable = false
            ) { source.isSupported() }
        )
        registry.registerFile(
            "/net/cellular/ip",
            netNode(
                doc = "IP addresses assigned to the cellular network (space-separated, or none)",
                format = IP_LIST_FORMAT,
                supported = source::isSupported,
                watcher = { onChanged -> source.watch(null, onChanged) }
            ) { source.snapshot(null).ipAddresses }
        )

        registry.registerDirectory("/net/cellular/sim")
        val slots = source.slotCount()
        registry.registerFile(
            "/net/cellular/sim/present",
            netNode(
                doc = "Whether at least one SIM card is present (true/false)",
                format = OutputFormats.Bool,
                watcher = { onChanged -> source.watch(null, onChanged) }
            ) {
                source.isSupported() && (0 until slots).any { slot ->
                    val state = source.snapshot(slot).simState
                    state != CellularSimState.ABSENT && state != CellularSimState.UNKNOWN
                }
            }
        )
        registerSimDirectory(registry, "/net/cellular/sim/default", slotIndex = null)

        for (slot in 0 until slots) {
            registerSimDirectory(registry, "/net/cellular/sim/$slot", slotIndex = slot)
        }
    }

    private fun registerSimDirectory(
        registry: VfsRegistry,
        basePath: String,
        slotIndex: Int?
    ) {
        registry.registerDirectory(basePath)
        val phoneStatePerm = setOf(VfsPermissions.READ_PHONE_STATE)
        val slotPhoneStatePerm = if (slotIndex != null) phoneStatePerm else emptySet()
        val slotPermNote = if (slotIndex != null) ". Requires phone state permission" else ""
        val watchSlot: (() -> Unit) -> () -> Unit = { onChanged -> source.watch(slotIndex, onChanged) }

        registry.registerFile(
            "$basePath/carrier",
            netNode(
                doc = "Registered cellular carrier name (or none)$slotPermNote",
                format = OPTIONAL_LINE_FORMAT,
                supported = source::isSupported,
                permissions = slotPhoneStatePerm,
                watcher = watchSlot
            ) { source.snapshot(slotIndex).carrier }
        )

        registry.registerFile(
            "$basePath/network_type",
            netNode(
                doc = "Mobile data radio technology (nr, lte, hspa, umts, edge, gprs, cdma, evdo, 1xrtt, none, unknown). Requires phone state permission",
                format = NETWORK_TYPE_FORMAT,
                supported = source::isSupported,
                permissions = phoneStatePerm,
                watcher = watchSlot
            ) { source.snapshot(slotIndex).networkType }
        )

        registry.registerFile(
            "$basePath/data_enabled",
            netNode(
                doc = "Whether mobile data is enabled in device settings (true/false). Requires phone state permission",
                format = OutputFormats.Bool,
                supported = source::isSupported,
                permissions = phoneStatePerm,
                watcher = watchSlot
            ) { source.snapshot(slotIndex).dataEnabled }
        )

        registry.registerFile(
            "$basePath/data_state",
            netNode(
                doc = "Cellular data connection state (connected, connecting, disconnected, suspended, disconnecting, unknown)$slotPermNote",
                format = DATA_STATE_FORMAT,
                supported = source::isSupported,
                permissions = slotPhoneStatePerm,
                watcher = watchSlot
            ) { source.snapshot(slotIndex).dataState }
        )

        registry.registerFile(
            "$basePath/signal_level",
            netNode(
                doc = "Cellular signal strength level (0-4, or none)$slotPermNote",
                format = OPTIONAL_INT_FORMAT,
                supported = source::isSupported,
                permissions = slotPhoneStatePerm,
                watcher = watchSlot
            ) { source.snapshot(slotIndex).signalLevel }
        )

        registry.registerFile(
            "$basePath/roaming",
            netNode(
                doc = "Whether the device is roaming on a cellular network (true/false)$slotPermNote",
                format = OutputFormats.Bool,
                supported = source::isSupported,
                permissions = slotPhoneStatePerm,
                watcher = watchSlot
            ) { source.snapshot(slotIndex).roaming }
        )

        registry.registerFile(
            "$basePath/sim_state",
            netNode(
                doc = "SIM card state (ready, absent, pin_required, puk_required, network_locked, not_ready, perm_disabled, card_io_error, card_restricted, unknown)",
                format = SIM_STATE_FORMAT,
                supported = source::isSupported,
                watcher = watchSlot
            ) { source.snapshot(slotIndex).simState }
        )

        registry.registerFile(
            "$basePath/call_state",
            netNode(
                doc = "Cellular voice call state (idle, ringing, offhook, unknown). Requires phone state permission",
                format = CALL_STATE_FORMAT,
                supported = source::isSupported,
                permissions = phoneStatePerm,
                watcher = watchSlot
            ) { source.snapshot(slotIndex).callState }
        )
    }

    private companion object {
        val NETWORK_TYPE_FORMAT = OutputFormats.enumChoice(CellularNetworkType.entries) { it.wireName }
        val DATA_STATE_FORMAT = OutputFormats.enumChoice(CellularDataState.entries) { it.wireName }
        val SIM_STATE_FORMAT = OutputFormats.enumChoice(CellularSimState.entries) { it.wireName }
        val CALL_STATE_FORMAT = OutputFormats.enumChoice(CellularCallState.entries) { it.wireName }
        val OPTIONAL_LINE_FORMAT = OutputFormats.Optional(OutputFormats.Line(), absentToken = "none")
        val OPTIONAL_INT_FORMAT = OutputFormats.Optional(OutputFormats.Integer, absentToken = "none")
    }
}
