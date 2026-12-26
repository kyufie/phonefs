package com.kyufie.phonefs

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.kyufie.phonefs.permissions.AppPermissionRegistry
import com.kyufie.phonefs.service.BootStartSetting
import com.kyufie.phonefs.service.PhoneFsService
import com.kyufie.phonefs.ssh.AuthorizedKeyItem
import com.kyufie.phonefs.ssh.AuthorizedKeyStore
import com.kyufie.phonefs.ssh.HostKeyManager
import com.kyufie.phonefs.ssh.ListenAddressValidator
import com.kyufie.phonefs.ssh.NetworkInterfaceOption
import com.kyufie.phonefs.ssh.ServerConfigStore
import com.kyufie.phonefs.ssh.ServerListenConfig
import com.kyufie.phonefs.ui.MainScreen
import com.kyufie.phonefs.ui.sections.AuthorizedKeysCallbacks
import com.kyufie.phonefs.ui.sections.PermissionItemUi
import com.kyufie.phonefs.ui.sections.serverstatus.ServerCallbacks
import com.kyufie.phonefs.ui.sections.serverstatus.ServerUiState
import com.kyufie.phonefs.ui.theme.PhoneFsTheme
import com.kyufie.phonefs.update.ReleaseChecker
import com.kyufie.phonefs.update.ReleaseNotice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.sshd.common.util.OsUtils

class MainActivity : ComponentActivity() {

    private lateinit var keyStore: AuthorizedKeyStore
    private lateinit var serverConfigStore: ServerConfigStore
    private lateinit var hostKeyManager: HostKeyManager
    private lateinit var releaseChecker: ReleaseChecker

    private var serviceStatus by mutableStateOf(PhoneFsService.ServiceStatus())
    private var listenConfig by mutableStateOf(ServerListenConfig())
    private var interfaceOptions by mutableStateOf<List<NetworkInterfaceOption>>(emptyList())
    private var permissionItems by mutableStateOf<List<PermissionItemUi>>(emptyList())
    private var authorizedKeys by mutableStateOf<List<AuthorizedKeyItem>>(emptyList())
    private var hostKeyFingerprint by mutableStateOf("")
    private var releaseNotice by mutableStateOf<ReleaseNotice?>(null)

    private var scopeEntries by mutableStateOf<List<String>>(emptyList())
    private var isRestartPending = false
    private var startAtBoot by mutableStateOf(false)
    private var isForegroundUpgradePending = false

    private var serviceMessenger: Messenger? = null
    private var isServiceBound = false
    private val clientMessenger = Messenger(
        Handler(Looper.getMainLooper()) { msg ->
            if (msg.what == PhoneFsService.MSG_STATUS_UPDATE) {
                serviceStatus = PhoneFsService.ServiceStatus.fromBundle(msg.data)
                if (isRestartPending && !serviceStatus.running && !serviceStatus.isTransitioning) {
                    isRestartPending = false
                    startPhoneFsService()
                }
                // After a boot start the service may still lack camera and location.
                if (isForegroundUpgradePending && serviceStatus.running &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                ) {
                    isForegroundUpgradePending = false
                    updateForegroundService()
                }
                true
            } else if (msg.what == PhoneFsService.MSG_SCOPE_ENTRIES) {
                scopeEntries = msg.data.getStringArrayList(PhoneFsService.KEY_SCOPE_ENTRIES).orEmpty()
                true
            } else {
                false
            }
        }
    )
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val remote = Messenger(service)
            serviceMessenger = remote
            sendServiceMessage(PhoneFsService.MSG_REGISTER_CLIENT, includeReplyTo = true)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceMessenger = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        System.setProperty(OsUtils.ANDROID_MODE_OVERRIDE_PROP, "true")
        System.setProperty("org.apache.sshd.registerBouncyCastle", "false")
        OsUtils.setAndroid(true)
        keyStore = AuthorizedKeyStore(applicationContext)
        serverConfigStore = ServerConfigStore(applicationContext)
        hostKeyManager = HostKeyManager(applicationContext)
        releaseChecker = ReleaseChecker(
            context = applicationContext,
            repoUrl = getString(R.string.url_github_repo),
            currentVersionName = getAppVersionName()
        )
        lifecycleScope.launch {
            releaseNotice = withContext(Dispatchers.IO) {
                releaseChecker.checkForUpdate()
            }
        }

        if (!AppPermissionRegistry.POST_NOTIFICATIONS.isGranted(this)) {
            AppPermissionRegistry.POST_NOTIFICATIONS.request(this)
        }

        setContent {
            val serverCallbacks = remember {
                ServerCallbacks(
                    onStart = ::startPhoneFsService,
                    onStop = ::stopPhoneFsService,
                    onSelectListenHost = { host ->
                        val result = serverConfigStore.saveHost(host)
                        refreshServerConfig()
                        result
                    },
                    onSavePort = { port ->
                        val result = serverConfigStore.savePort(port)
                        refreshServerConfig()
                        result
                    },
                    onRefreshInterfaces = ::refreshInterfaces,
                    onRequestBatteryOptimizationExemption = {
                        val entry = AppPermissionRegistry.IGNORE_BATTERY_OPTIMIZATIONS
                        if (!entry.isGranted(this)) {
                            entry.request(this)
                        }
                    },
                    onSetStartAtBoot = { enabled ->
                        BootStartSetting.setEnabled(this, enabled)
                        startAtBoot = enabled
                    },
                    onRequestOverlayPermission = {
                        AppPermissionRegistry.DRAW_OVERLAYS.request(this)
                    },
                    onRegenerateHostKey = { restart ->
                        lifecycleScope.launch {
                            hostKeyFingerprint = withContext(Dispatchers.IO) {
                                hostKeyManager.regenerateKeyPair()
                            }
                            if (restart) {
                                isRestartPending = true
                                stopPhoneFsService()
                            }
                        }
                    }
                )
            }
            val onPermissionClick = remember<(PermissionItemUi) -> Unit> {
                { item ->
                    val entry = AppPermissionRegistry.all.firstOrNull {
                        it.permission.id == item.id
                    }
                    if (entry != null) {
                        if (entry.isGranted(this)) {
                            openAppInfo()
                        } else {
                            entry.request(this)
                        }
                    }
                }
            }
            val authorizedKeysCallbacks = remember {
                AuthorizedKeysCallbacks(
                    onAddKey = { rawLine, name ->
                        val (result, items) = withContext(Dispatchers.IO) {
                            val addResult = keyStore.addKeyLine(rawLine, name)
                            addResult to keyStore.getKeyItems()
                        }
                        authorizedKeys = items
                        result
                    },
                    onRemoveKey = { keyItem ->
                        val (removed, items) = withContext(Dispatchers.IO) {
                            val didRemove = keyStore.removeKeyLine(keyItem.line)
                            didRemove to keyStore.getKeyItems()
                        }
                        authorizedKeys = items
                        removed
                    },
                    onUpdateKey = { keyItem, rawLine, name ->
                        val (result, items) = withContext(Dispatchers.IO) {
                            val updateResult = keyStore.updateKeyLine(keyItem.line, rawLine, name)
                            updateResult to keyStore.getKeyItems()
                        }
                        authorizedKeys = items
                        result
                    },
                    onRequestScopeEntries = {
                        sendServiceMessage(PhoneFsService.MSG_GET_SCOPE_ENTRIES, includeReplyTo = true)
                    },
                    onRestartServer = {
                        isRestartPending = true
                        stopPhoneFsService()
                    }
                )
            }
            val batteryOptimizationExempt = permissionItems
                .firstOrNull {
                    it.id == AppPermissionRegistry.IGNORE_BATTERY_OPTIMIZATIONS.permission.id
                }
                ?.isGranted ?: true
            val canDrawOverlays = permissionItems
                .firstOrNull { it.id == AppPermissionRegistry.DRAW_OVERLAYS.permission.id }
                ?.isGranted ?: false
            PhoneFsTheme {
                MainScreen(
                    serverState = ServerUiState(
                        isRunning = serviceStatus.running,
                        isTransitioning = serviceStatus.isTransitioning,
                        listenConfig = listenConfig,
                        interfaceOptions = interfaceOptions,
                        isBatteryOptimizationExempt = batteryOptimizationExempt,
                        startAtBoot = startAtBoot,
                        canDrawOverlays = canDrawOverlays,
                        hostKeyFingerprint = hostKeyFingerprint
                    ),
                    serverError = serviceStatus.lastError,
                    onDismissServerError = ::clearServerError,
                    serverCallbacks = serverCallbacks,
                    permissions = permissionItems,
                    onPermissionClick = onPermissionClick,
                    authorizedKeys = authorizedKeys,
                    scopeEntries = scopeEntries,
                    authorizedKeysCallbacks = authorizedKeysCallbacks,
                    releaseNotice = releaseNotice,
                    onDismissReleaseNotice = {
                        val currentNotice = releaseNotice ?: return@MainScreen
                        releaseChecker.dismiss(currentNotice.tag)
                        releaseNotice = null
                    }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        isForegroundUpgradePending = true
        val intent = Intent(this, PhoneFsService::class.java)
        isServiceBound = bindService(intent, serviceConnection, BIND_AUTO_CREATE)
    }

    override fun onStop() {
        if (isServiceBound) {
            sendServiceMessage(PhoneFsService.MSG_UNREGISTER_CLIENT, includeReplyTo = true)
            unbindService(serviceConnection)
            isServiceBound = false
            serviceMessenger = null
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Stops here if precise location was refused.
        if (requestCode == AppPermissionRegistry.REQUEST_LOCATION_THEN_BACKGROUND &&
            AppPermissionRegistry.ACCESS_FINE_LOCATION.isGranted(this) &&
            !AppPermissionRegistry.ACCESS_BACKGROUND_LOCATION.isGranted(this)
        ) {
            AppPermissionRegistry.ACCESS_BACKGROUND_LOCATION.request(this)
        }
        if (serviceStatus.running) {
            updateForegroundService()
        }
        refreshPermissions()
    }

    private fun updateForegroundService() {
        ContextCompat.startForegroundService(
            this,
            Intent(this, PhoneFsService::class.java)
                .setAction(PhoneFsService.ACTION_UPDATE_FOREGROUND)
        )
    }

    private fun startPhoneFsService() {
        clearServerError()
        val intent = Intent(this, PhoneFsService::class.java).apply {
            putExtra(PhoneFsService.EXTRA_LISTEN_HOST, listenConfig.host)
            putExtra(PhoneFsService.EXTRA_LISTEN_PORT, listenConfig.port)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopPhoneFsService() {
        if (!sendServiceMessage(PhoneFsService.MSG_STOP_SERVER)) {
            startService(
                Intent(this, PhoneFsService::class.java)
                    .setAction(PhoneFsService.ACTION_STOP)
            )
        }
    }

    private fun clearServerError() {
        serviceStatus = serviceStatus.copy(lastError = null)
        sendServiceMessage(PhoneFsService.MSG_CLEAR_ERROR)
    }

    private fun sendServiceMessage(what: Int, includeReplyTo: Boolean = false): Boolean {
        val remote = serviceMessenger ?: return false
        val msg = Message.obtain(null, what).apply {
            if (includeReplyTo) {
                replyTo = clientMessenger
            }
        }
        return try {
            remote.send(msg)
            true
        } catch (_: RemoteException) {
            serviceMessenger = null
            false
        }
    }

    private fun refreshUi() {
        startAtBoot = BootStartSetting.isEnabled(this)
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                UiSnapshot(
                    listenConfig = serverConfigStore.getConfig(),
                    interfaceOptions = ListenAddressValidator.listActiveInterfaceOptions(),
                    permissionItems = loadPermissionItems(),
                    authorizedKeys = keyStore.getKeyItems(),
                    hostKeyFingerprint = hostKeyManager.getSha256Fingerprint()
                )
            }
            listenConfig = snapshot.listenConfig
            interfaceOptions = snapshot.interfaceOptions
            permissionItems = snapshot.permissionItems
            authorizedKeys = snapshot.authorizedKeys
            hostKeyFingerprint = snapshot.hostKeyFingerprint
        }
    }

    private fun refreshServerConfig() {
        listenConfig = serverConfigStore.getConfig()
    }

    private fun refreshInterfaces() {
        lifecycleScope.launch {
            interfaceOptions = withContext(Dispatchers.IO) {
                ListenAddressValidator.listActiveInterfaceOptions()
            }
        }
    }

    private fun openAppInfo() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = "package:$packageName".toUri()
        }
        startActivity(intent)
    }

    private fun refreshPermissions() {
        lifecycleScope.launch {
            permissionItems = withContext(Dispatchers.IO) {
                loadPermissionItems()
            }
        }
    }

    private fun loadPermissionItems(): List<PermissionItemUi> {
        return AppPermissionRegistry.all.map { entry ->
            PermissionItemUi(
                id = entry.permission.id,
                description = getString(entry.descriptionRes),
                isGranted = entry.isGranted(this)
            )
        }
    }

    private fun getAppVersionName(): String {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(0)
                ).versionName
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0).versionName
            }
        }.getOrNull().orEmpty()
    }

    private data class UiSnapshot(
        val listenConfig: ServerListenConfig,
        val interfaceOptions: List<NetworkInterfaceOption>,
        val permissionItems: List<PermissionItemUi>,
        val authorizedKeys: List<AuthorizedKeyItem>,
        val hostKeyFingerprint: String
    )
}
