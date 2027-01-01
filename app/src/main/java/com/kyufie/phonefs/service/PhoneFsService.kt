package com.kyufie.phonefs.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import android.view.KeyCharacterMap
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.kyufie.phonefs.MainActivity
import com.kyufie.phonefs.R
import com.kyufie.phonefs.commands.CommandRunner
import com.kyufie.phonefs.permissions.AppPermissionRegistry
import com.kyufie.phonefs.providers.AndroidAppSource
import com.kyufie.phonefs.providers.AppProvider
import com.kyufie.phonefs.providers.AudioProvider
import com.kyufie.phonefs.providers.BatteryProvider
import com.kyufie.phonefs.providers.BiometricProvider
import com.kyufie.phonefs.providers.BluetoothProvider
import com.kyufie.phonefs.providers.ButtonHub
import com.kyufie.phonefs.providers.ButtonProvider
import com.kyufie.phonefs.providers.CameraProvider
import com.kyufie.phonefs.providers.CellularProvider
import com.kyufie.phonefs.providers.ClipboardProvider
import com.kyufie.phonefs.providers.ConnectivityProvider
import com.kyufie.phonefs.providers.IntentProvider
import com.kyufie.phonefs.providers.LocationProvider
import com.kyufie.phonefs.providers.MediaProvider
import com.kyufie.phonefs.providers.NotificationProvider
import com.kyufie.phonefs.providers.ScreenProvider
import com.kyufie.phonefs.providers.SensorDriver
import com.kyufie.phonefs.providers.SystemProvider
import com.kyufie.phonefs.providers.TileHub
import com.kyufie.phonefs.providers.TileProvider
import com.kyufie.phonefs.providers.ToastProvider
import com.kyufie.phonefs.providers.TtsProvider
import com.kyufie.phonefs.providers.VibratorProvider
import com.kyufie.phonefs.providers.WifiProvider
import com.kyufie.phonefs.ssh.AuthorizedKeyStore
import com.kyufie.phonefs.ssh.ListenAddressValidator
import com.kyufie.phonefs.ssh.PhoneFsSshServer
import com.kyufie.phonefs.ssh.ServerConfigStore
import com.kyufie.phonefs.ssh.ServerListenConfig
import com.kyufie.phonefs.vfs.VirtualFileSystem
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneFsService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var sshServer: PhoneFsSshServer? = null
    private var vfs: VirtualFileSystem? = null
    private var activeConfig: ServerListenConfig? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkSyncJob: Job? = null
    private val connectivityManager: ConnectivityManager? by lazy {
        getSystemService(ConnectivityManager::class.java)
    }
    private val clients = CopyOnWriteArraySet<Messenger>()
    private val incomingMessenger = Messenger(
        Handler(Looper.getMainLooper()) { msg ->
            when (msg.what) {
                MSG_REGISTER_CLIENT -> {
                    msg.replyTo?.let { client ->
                        clients.add(client)
                        sendStatusToClient(client, _status.value)
                    }
                    true
                }
                MSG_UNREGISTER_CLIENT -> {
                    msg.replyTo?.let { clients.remove(it) }
                    true
                }
                MSG_CLEAR_ERROR -> {
                    clearError()
                    true
                }
                MSG_STOP_SERVER -> {
                    stopServer()
                    true
                }
                MSG_GET_SCOPE_ENTRIES -> {
                    msg.replyTo?.let { sendScopeEntries(it) }
                    true
                }
                else -> false
            }
        }
    )

    private val bootOverlay by lazy { BootOverlay(this) }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    @Synchronized
    private fun ensureVfs(): VirtualFileSystem {
        vfs?.let { return it }
        return VirtualFileSystem(
            drivers = listOf(
                AudioProvider(applicationContext),
                BatteryProvider(applicationContext),
                SensorDriver(applicationContext),
                SystemProvider(applicationContext),
                ScreenProvider(applicationContext),
                ConnectivityProvider(applicationContext),
                WifiProvider(applicationContext),
                BluetoothProvider(applicationContext),
                CellularProvider(applicationContext),
                LocationProvider(applicationContext),
                NotificationProvider(applicationContext),
                CameraProvider(applicationContext),
                MediaProvider(applicationContext),
                TileProvider(subtitleSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q),
                VibratorProvider(applicationContext),
                ClipboardProvider(applicationContext),
                BiometricProvider(applicationContext),
                ButtonProvider(
                    cameraSupported = KeyCharacterMap.deviceHasKey(KeyEvent.KEYCODE_CAMERA)
                ),
                IntentProvider(applicationContext),
                AppProvider(AndroidAppSource(applicationContext)),
                TtsProvider(applicationContext),
                ToastProvider(applicationContext)
            ),
            permissionChecker = AppPermissionRegistry.checker(applicationContext)
        ).also { vfs = it }
    }

    private fun sendScopeEntries(client: Messenger) {
        serviceScope.launch {
            val entries = ensureVfs().scopeEntries()
            val msg = Message.obtain(null, MSG_SCOPE_ENTRIES).apply {
                data = Bundle().apply { putStringArrayList(KEY_SCOPE_ENTRIES, ArrayList(entries)) }
            }
            try {
                client.send(msg)
            } catch (_: RemoteException) {
                clients.remove(client)
            }
        }
    }

    private fun ensureSshServer(): PhoneFsSshServer {
        sshServer?.let { return it }
        val vfs = ensureVfs()
        val commandRunner = CommandRunner(vfs)
        val keyStore = AuthorizedKeyStore(applicationContext)
        return PhoneFsSshServer(
            context = applicationContext,
            commandRunner = commandRunner,
            authorizedKeyStore = keyStore
        ).also { sshServer = it }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopServer()
            return START_NOT_STICKY
        }

        val fromBoot = intent?.action == ACTION_BOOT_START
        val config = resolveListenConfig(intent)
        val status = _status.value
        // A boot start must not downgrade the types of a server that is already up.
        if (fromBoot && (status.running || status.isTransitioning)) return START_STICKY

        val notification = if (intent?.action == ACTION_UPDATE_FOREGROUND) {
            buildNotification(config, status.activeHost, status.waitingTarget)
        } else {
            buildNotification(config, boundHosts = null, waitingTarget = null)
        }
        promoteToForeground(notification, fromBoot)
        if (fromBoot) restoreCameraType(notification)

        if (intent?.action == ACTION_UPDATE_FOREGROUND) {
            if (!status.running && !status.isTransitioning) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            return START_STICKY
        }

        activeConfig = config
        _status.update { it.copy(isTransitioning = true, waitingTarget = null, lastError = null) }
        broadcastStatus(_status.value)
        serviceScope.launch {
            if (ListenAddressValidator.requiresDynamicResolution(config.host)) {
                registerNetworkWatcher()
            } else {
                unregisterNetworkWatcher()
            }
            syncServerWithCurrentNetwork(config, isInitialStart = true, fromBoot = fromBoot)
        }

        return START_STICKY
    }

    private suspend fun syncServerWithCurrentNetwork(
        config: ServerListenConfig,
        isInitialStart: Boolean,
        fromBoot: Boolean
    ) {
        if (!isInitialStart && activeConfig == null) return
        try {
            val addresses = ListenAddressValidator.resolveAddresses(config.host)
            if (addresses.isEmpty()) {
                if (sshServer?.isRunning() == true) {
                    sshServer?.reconcileAddresses(emptyList())
                }
                updateForegroundNotification(config, boundHosts = null, waitingTarget = config.host)
                updateState(
                    running = true,
                    isTransitioning = false,
                    host = null,
                    port = config.port,
                    waitingTarget = config.host,
                    lastError = null
                )
                return
            }

            val server = ensureSshServer()
            if (!server.isRunning()) {
                server.start(addresses = addresses, port = config.port)
            } else {
                server.reconcileAddresses(addresses)
            }
            val boundHosts = server.getListenHost()
            val activePort = server.getListenPort()
            updateForegroundNotification(config, boundHosts = boundHosts, waitingTarget = null)
            updateState(
                running = true,
                isTransitioning = false,
                host = boundHosts,
                port = activePort,
                waitingTarget = null,
                lastError = null
            )
        } catch (e: Exception) {
            unregisterNetworkWatcher()
            networkSyncJob?.cancel()
            networkSyncJob = null
            activeConfig = null
            try {
                sshServer?.stop()
            } catch (_: Exception) {
                // Best-effort cleanup after failed sync/start.
            }
            sshServer = null
            updateState(
                running = false,
                isTransitioning = false,
                host = null,
                port = config.port,
                waitingTarget = null,
                lastError = e.message?.takeIf { it.isNotBlank() } ?: "Failed to start SSH server"
            )
            withContext(Dispatchers.Main) {
                bootOverlay.remove()
                if (fromBoot && isInitialStart) notifyBootFailure(_status.value.lastError.orEmpty())
                ServiceCompat.stopForeground(
                    this@PhoneFsService,
                    ServiceCompat.STOP_FOREGROUND_REMOVE
                )
                stopSelf()
            }
        }
    }

    private fun registerNetworkWatcher() {
        if (networkCallback != null) return
        val cm = connectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleNetworkSync()
            override fun onLost(network: Network) = scheduleNetworkSync()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                scheduleNetworkSync()
        }
        val request = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            cm.registerNetworkCallback(request, callback)
            networkCallback = callback
        } catch (e: SecurityException) {
            Log.w(TAG, "Unable to register network callback", e)
        }
    }

    private fun unregisterNetworkWatcher() {
        val callback = networkCallback ?: return
        networkCallback = null
        try {
            connectivityManager?.unregisterNetworkCallback(callback)
        } catch (_: IllegalArgumentException) {
            // Already unregistered.
        }
    }

    private fun scheduleNetworkSync() {
        networkSyncJob?.cancel()
        networkSyncJob = serviceScope.launch {
            delay(NETWORK_SYNC_DEBOUNCE_MS)
            val config = activeConfig ?: return@launch
            syncServerWithCurrentNetwork(config, isInitialStart = false, fromBoot = false)
        }
    }

    private fun updateForegroundNotification(
        config: ServerListenConfig,
        boundHosts: String?,
        waitingTarget: String?
    ) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(config, boundHosts, waitingTarget))
    }

    /** Location stays in the types only with "Allow all the time", as at boot. */
    private fun restoreCameraType(notification: Notification) {
        if (!AppPermissionRegistry.CAMERA.isGranted(this)) return
        val types = foregroundServiceTypes(
            sdk = Build.VERSION.SDK_INT,
            hasLocation = AppPermissionRegistry.ACCESS_FINE_LOCATION.isGranted(this),
            hasCamera = true,
            fromBoot = false
        ) ?: return
        bootOverlay.show {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    startForeground(NOTIFICATION_ID, notification, types)
                    Log.i(TAG, "Added the camera type after boot")
                } catch (e: SecurityException) {
                    Log.w(TAG, "Camera type refused after boot", e)
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "Camera type refused after boot", e)
                }
            }
        }
    }

    private fun notifyBootFailure(reason: String) {
        if (!AppPermissionRegistry.POST_NOTIFICATIONS.isGranted(this)) return
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    BOOT_CHANNEL_ID,
                    getString(R.string.channel_boot_failure),
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, BOOT_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_boot_failure_title))
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(BOOT_FAILURE_NOTIFICATION_ID, notification)
    }

    private fun stopServer() {
        bootOverlay.remove()
        unregisterNetworkWatcher()
        networkSyncJob?.cancel()
        networkSyncJob = null
        activeConfig = null
        _status.update { it.copy(isTransitioning = true) }
        broadcastStatus(_status.value)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        serviceScope.launch {
            try {
                sshServer?.stop()
                sshServer = null
                vfs = null
            } finally {
                updateState(
                    running = false,
                    isTransitioning = false,
                    host = null,
                    port = _status.value.activePort,
                    waitingTarget = null,
                    lastError = _status.value.lastError
                )
                withContext(Dispatchers.Main) {
                    stopSelf()
                }
            }
        }
    }

    override fun onDestroy() {
        bootOverlay.remove()
        unregisterNetworkWatcher()
        networkSyncJob?.cancel()
        networkSyncJob = null
        activeConfig = null
        _status.update { it.copy(isTransitioning = true) }
        broadcastStatus(_status.value)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        serviceScope.launch {
            try {
                sshServer?.stop()
                sshServer = null
                vfs = null
            } finally {
                updateState(
                    running = false,
                    isTransitioning = false,
                    host = null,
                    port = _status.value.activePort,
                    waitingTarget = null,
                    lastError = _status.value.lastError
                )
                serviceScope.cancel()
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder = incomingMessenger.binder

    private fun resolveListenConfig(intent: Intent?): ServerListenConfig {
        val store = ServerConfigStore(applicationContext)
        val extraHost = intent?.getStringExtra(EXTRA_LISTEN_HOST)
        val extraPort = intent?.getIntExtra(EXTRA_LISTEN_PORT, -1) ?: -1
        if (extraHost != null || extraPort != -1) {
            if (extraHost != null) {
                store.saveHost(extraHost)
            }
            if (extraPort != -1) {
                store.savePort(extraPort)
            }
        }
        return store.getConfig()
    }

    private fun clearError() {
        _status.update { it.copy(lastError = null) }
        broadcastStatus(_status.value)
    }

    private fun updateState(
        running: Boolean,
        isTransitioning: Boolean = false,
        host: String?,
        port: Int,
        waitingTarget: String? = null,
        lastError: String?
    ) {
        val next = ServiceStatus(
            running = running,
            isTransitioning = isTransitioning,
            activeHost = host,
            activePort = port,
            waitingTarget = waitingTarget,
            lastError = lastError
        )
        _status.value = next
        TileHub.shared.setOnline(running)
        ButtonHub.shared.setOnline(running)
        broadcastStatus(next)
    }

    private fun broadcastStatus(status: ServiceStatus) {
        for (client in clients) {
            sendStatusToClient(client, status)
        }
    }

    private fun sendStatusToClient(client: Messenger, status: ServiceStatus) {
        val msg = Message.obtain(null, MSG_STATUS_UPDATE).apply {
            data = status.toBundle()
        }
        try {
            client.send(msg)
        } catch (_: RemoteException) {
            clients.remove(client)
        }
    }

    private fun promoteToForeground(notification: Notification, fromBoot: Boolean) {
        fun types(hasCamera: Boolean): Int? {
            val hasLocation = AppPermissionRegistry.ACCESS_FINE_LOCATION.isGranted(applicationContext)
            return foregroundServiceTypes(
                sdk = Build.VERSION.SDK_INT,
                hasLocation = hasLocation,
                hasCamera = hasCamera,
                fromBoot = fromBoot,
                hasBackgroundLocation = hasLocation
            )
        }

        val hasCamera = AppPermissionRegistry.CAMERA.isGranted(applicationContext)
        val preferred = types(hasCamera)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && preferred != null) {
            // Drop the camera first, so that "Allow all the time" location survives a refusal.
            for (candidate in listOfNotNull(preferred, types(hasCamera = false)).distinct()) {
                try {
                    startForeground(NOTIFICATION_ID, notification, candidate)
                    return
                } catch (e: SecurityException) {
                    Log.w(TAG, "Foreground service types $candidate refused", e)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "phonefs SSH Server",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the embedded phonefs SSH server running"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(
        config: ServerListenConfig,
        boundHosts: String?,
        waitingTarget: String?
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, PhoneFsService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE
        )
        val contentText = when {
            waitingTarget != null -> getString(R.string.notification_waiting_target, waitingTarget, config.port)
            !boundHosts.isNullOrBlank() -> {
                val hosts = boundHosts.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                val endpoint = if (hosts.size == 1) {
                    val single = hosts.first()
                    if (':' in single) "[$single]:${config.port}" else "$single:${config.port}"
                } else {
                    "$boundHosts (port ${config.port})"
                }
                getString(R.string.notification_listening_on, endpoint)
            }
            else -> getString(R.string.notification_listening_on, "${config.host}:${config.port}")
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .addAction(0, getString(R.string.action_stop_server), stopPendingIntent)
            .setOngoing(true)
            .build()
    }

    data class ServiceStatus(
        val running: Boolean = false,
        val isTransitioning: Boolean = false,
        val activeHost: String? = null,
        val activePort: Int = ListenAddressValidator.DEFAULT_PORT,
        val waitingTarget: String? = null,
        val lastError: String? = null
    ) {
        fun toBundle(): Bundle = Bundle().apply {
            putBoolean(KEY_RUNNING, running)
            putBoolean(KEY_TRANSITIONING, isTransitioning)
            putString(KEY_ACTIVE_HOST, activeHost)
            putInt(KEY_ACTIVE_PORT, activePort)
            putString(KEY_WAITING_TARGET, waitingTarget)
            putString(KEY_LAST_ERROR, lastError)
        }

        companion object {
            private const val KEY_RUNNING = "running"
            private const val KEY_TRANSITIONING = "is_transitioning"
            private const val KEY_ACTIVE_HOST = "active_host"
            private const val KEY_ACTIVE_PORT = "active_port"
            private const val KEY_WAITING_TARGET = "waiting_target"
            private const val KEY_LAST_ERROR = "last_error"

            fun fromBundle(bundle: Bundle?): ServiceStatus {
                if (bundle == null) return ServiceStatus()
                return ServiceStatus(
                    running = bundle.getBoolean(KEY_RUNNING, false),
                    isTransitioning = bundle.getBoolean(KEY_TRANSITIONING, false),
                    activeHost = bundle.getString(KEY_ACTIVE_HOST),
                    activePort = bundle.getInt(KEY_ACTIVE_PORT, ListenAddressValidator.DEFAULT_PORT),
                    waitingTarget = bundle.getString(KEY_WAITING_TARGET),
                    lastError = bundle.getString(KEY_LAST_ERROR)
                )
            }
        }
    }

    companion object {
        const val ACTION_BOOT_START = "com.kyufie.phonefs.ACTION_BOOT_START"
        const val ACTION_STOP = "com.kyufie.phonefs.ACTION_STOP"
        const val ACTION_UPDATE_FOREGROUND = "com.kyufie.phonefs.ACTION_UPDATE_FOREGROUND"
        const val EXTRA_LISTEN_HOST = "com.kyufie.phonefs.EXTRA_LISTEN_HOST"
        const val EXTRA_LISTEN_PORT = "com.kyufie.phonefs.EXTRA_LISTEN_PORT"

        const val MSG_REGISTER_CLIENT = 1
        const val MSG_UNREGISTER_CLIENT = 2
        const val MSG_CLEAR_ERROR = 3
        const val MSG_STATUS_UPDATE = 4
        const val MSG_STOP_SERVER = 5
        const val MSG_GET_SCOPE_ENTRIES = 6
        const val MSG_SCOPE_ENTRIES = 7
        const val KEY_SCOPE_ENTRIES = "scope_entries"

        private const val TAG = "PhoneFsService"
        private const val CHANNEL_ID = "phonefs_ssh_channel"
        private const val NOTIFICATION_ID = 1001
        private const val BOOT_CHANNEL_ID = "phonefs_boot_channel"
        private const val BOOT_FAILURE_NOTIFICATION_ID = 1002
        private const val NETWORK_SYNC_DEBOUNCE_MS = 100L

        private val _status = MutableStateFlow(ServiceStatus())
    }
}
