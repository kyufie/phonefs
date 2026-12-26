package com.kyufie.phonefs.ui.sections.serverstatus

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kyufie.phonefs.R
import com.kyufie.phonefs.ssh.ListenAddressValidator
import com.kyufie.phonefs.ssh.NetworkInterfaceOption
import com.kyufie.phonefs.ssh.ServerListenConfig
import com.kyufie.phonefs.ui.components.SectionCard
import com.kyufie.phonefs.ui.components.SectionCardDefaults

data class ServerUiState(
    val isRunning: Boolean,
    val isTransitioning: Boolean = false,
    val listenConfig: ServerListenConfig,
    val interfaceOptions: List<NetworkInterfaceOption>,
    val isBatteryOptimizationExempt: Boolean = true,
    val startAtBoot: Boolean = false,
    val canDrawOverlays: Boolean = false,
    val hostKeyFingerprint: String = ""
)

data class ServerCallbacks(
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onSelectListenHost: (String) -> Result<String>,
    val onSavePort: (Int) -> Result<Int>,
    val onRefreshInterfaces: () -> Unit,
    val onRequestBatteryOptimizationExemption: () -> Unit,
    val onSetStartAtBoot: (Boolean) -> Unit,
    val onRequestOverlayPermission: () -> Unit,
    val onRegenerateHostKey: (restart: Boolean) -> Unit
)

@Composable
fun ServerStatusCard(
    state: ServerUiState,
    callbacks: ServerCallbacks,
    onShowSnackbar: (String) -> Unit
) {
    var listenMenuExpanded by remember { mutableStateOf(false) }
    var pendingPublicHost by remember { mutableStateOf<String?>(null) }
    var portInput by remember { mutableStateOf(state.listenConfig.port.toString()) }
    var portError by remember { mutableStateOf<String?>(null) }
    val focusManager = LocalFocusManager.current

    val saveHostError = stringResource(R.string.error_save_listen_host)
    val savePortError = stringResource(R.string.error_save_port)

    fun applyHostSelection(host: String) {
        callbacks.onSelectListenHost(host).onFailure { err ->
            onShowSnackbar(err.message ?: saveHostError)
        }
    }

    fun commitPortIfValid() {
        ListenAddressValidator.validatePort(portInput).onSuccess { validPort ->
            portError = null
            if (validPort != state.listenConfig.port) {
                callbacks.onSavePort(validPort).onFailure { err ->
                    portError = err.message ?: savePortError
                }
            }
        }
    }

    fun onPortChange(newValue: String) {
        portInput = newValue
        ListenAddressValidator.validatePort(newValue).fold(
            onSuccess = { portError = null },
            onFailure = { err -> portError = err.message ?: "Invalid port" }
        )
    }

    val controlsLocked = state.isRunning || state.isTransitioning

    LaunchedEffect(controlsLocked) {
        if (controlsLocked) listenMenuExpanded = false
    }

    LaunchedEffect(state.listenConfig.port) {
        if (portInput.trim().toIntOrNull() != state.listenConfig.port) {
            portInput = state.listenConfig.port.toString()
            portError = null
        }
    }

    pendingPublicHost?.let { targetHost ->
        PublicListenConfirmDialog(
            targetHost = targetHost,
            onConfirm = {
                pendingPublicHost = null
                applyHostSelection(targetHost)
            },
            onDismiss = { pendingPublicHost = null }
        )
    }

    SectionCard(
        icon = Icons.Rounded.Terminal,
        title = stringResource(R.string.section_ssh_server),
        contentSpacing = 14.dp,
        contentHorizontalPadding = 0.dp
    ) {
        val showPublicWarning = remember(state.listenConfig.host) {
            ListenAddressValidator.isPublicListenHost(state.listenConfig.host)
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = SectionCardDefaults.ContentHorizontalPadding)
        ) {
            if (showPublicWarning) {
                PublicExposureWarningBanner(host = state.listenConfig.host)
                Spacer(modifier = Modifier.height(16.dp))
            }

            if (!state.isBatteryOptimizationExempt) {
                BatteryOptimizationWarningBanner(
                    onGrantClick = callbacks.onRequestBatteryOptimizationExemption
                )
                Spacer(modifier = Modifier.height(16.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ListenAddressDropdown(
                    isRunning = controlsLocked,
                    expanded = listenMenuExpanded,
                    listenHost = state.listenConfig.host,
                    interfaceOptions = state.interfaceOptions,
                    onExpandedChange = { nextExpanded ->
                        if (!controlsLocked) {
                            if (nextExpanded) callbacks.onRefreshInterfaces()
                            listenMenuExpanded = nextExpanded
                        }
                    },
                    onSelectHost = { host ->
                        listenMenuExpanded = false
                        if (ListenAddressValidator.isPublicListenHost(host)) {
                            pendingPublicHost = host
                        } else {
                            applyHostSelection(host)
                        }
                    },
                    modifier = Modifier.weight(1f)
                )

                PortTextField(
                    portInput = portInput,
                    portError = portError,
                    isRunning = controlsLocked,
                    onPortInputChange = ::onPortChange,
                    onCommitPort = ::commitPortIfValid,
                    onDone = {
                        commitPortIfValid()
                        focusManager.clearFocus()
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        StartAtBootRow(
            checked = state.startAtBoot,
            canDrawOverlays = state.canDrawOverlays,
            onCheckedChange = callbacks.onSetStartAtBoot,
            onRequestOverlayPermission = callbacks.onRequestOverlayPermission
        )

        HostKeyRow(
            fingerprint = state.hostKeyFingerprint,
            isServerRunning = state.isRunning,
            isTransitioning = state.isTransitioning,
            onRegenerate = callbacks.onRegenerateHostKey,
            onShowSnackbar = onShowSnackbar
        )

        Spacer(modifier = Modifier.height(8.dp))

        Box(modifier = Modifier.padding(horizontal = SectionCardDefaults.ContentHorizontalPadding)) {
            ServerControlButton(
                isRunning = state.isRunning,
                isTransitioning = state.isTransitioning,
                startEnabled = portError == null,
                onStart = {
                    commitPortIfValid()
                    callbacks.onStart()
                },
                onStop = callbacks.onStop
            )
        }
    }
}
