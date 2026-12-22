package com.kyufie.phonefs.ui.sections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.kyufie.phonefs.R
import com.kyufie.phonefs.ssh.ListenAddressValidator
import com.kyufie.phonefs.ssh.NetworkInterfaceOption
import com.kyufie.phonefs.ssh.ServerListenConfig
import com.kyufie.phonefs.ui.components.SectionCard

data class ServerUiState(
    val isRunning: Boolean,
    val isTransitioning: Boolean = false,
    val listenConfig: ServerListenConfig,
    val interfaceOptions: List<NetworkInterfaceOption>,
    val isBatteryOptimizationExempt: Boolean = true
)

data class ServerCallbacks(
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onSelectListenHost: (String) -> Result<String>,
    val onSavePort: (Int) -> Result<Int>,
    val onRefreshInterfaces: () -> Unit,
    val onRequestBatteryOptimizationExemption: () -> Unit
)

@Composable
fun ServerStatusCard(
    state: ServerUiState,
    callbacks: ServerCallbacks
) {
    var listenMenuExpanded by remember { mutableStateOf(false) }
    var pendingPublicHost by remember { mutableStateOf<String?>(null) }
    var portInput by remember { mutableStateOf(state.listenConfig.port.toString()) }
    var portError by remember { mutableStateOf<String?>(null) }
    val focusManager = LocalFocusManager.current

    fun applyHostSelection(host: String) {
        callbacks.onSelectListenHost(host)
    }

    fun commitPortIfValid() {
        ListenAddressValidator.validatePort(portInput).onSuccess { validPort ->
            portError = null
            if (validPort != state.listenConfig.port) {
                callbacks.onSavePort(validPort)
            }
        }
    }

    fun onPortChange(newValue: String) {
        portInput = newValue
        ListenAddressValidator.validatePort(newValue).fold(
            onSuccess = { portError = null },
            onFailure = { err ->
                portError = err.message ?: "Invalid port"
            }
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
        contentSpacing = 14.dp
    ) {
        val showPublicWarning = remember(state.listenConfig.host) {
            ListenAddressValidator.isPublicListenHost(state.listenConfig.host)
        }
        val showBatteryWarning = !state.isBatteryOptimizationExempt

        if (showPublicWarning) {
            PublicExposureWarningBanner(host = state.listenConfig.host)
            Spacer(modifier = Modifier.height(16.dp))
        }

        if (showBatteryWarning) {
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

        Spacer(modifier = Modifier.height(16.dp))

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

@Composable
private fun PublicListenConfirmDialog(
    targetHost: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val isAllInterfaces = ListenAddressValidator.isAllInterfacesHost(targetHost)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error
            )
        },
        title = { Text(stringResource(R.string.dialog_public_listen_title)) },
        text = {
            Text(
                if (isAllInterfaces) {
                    stringResource(R.string.dialog_public_listen_all_message)
                } else {
                    stringResource(R.string.dialog_public_listen_ip_message, targetHost)
                }
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = stringResource(R.string.action_confirm_public_listen),
                    color = MaterialTheme.colorScheme.error
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ListenAddressDropdown(
    isRunning: Boolean,
    expanded: Boolean,
    listenHost: String,
    interfaceOptions: List<NetworkInterfaceOption>,
    onExpandedChange: (Boolean) -> Unit,
    onSelectHost: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val matchedInterfaceLabel = remember(listenHost, interfaceOptions) {
        interfaceOptions.firstOrNull { it.address == listenHost }?.let {
            "${it.interfaceName} (${it.address})"
        }
    }
    val selectedListenLabel = when (listenHost) {
        ListenAddressValidator.DEFAULT_HOST ->
            stringResource(R.string.listen_localhost_compact)
        ListenAddressValidator.ALL_INTERFACES_HOST ->
            stringResource(R.string.listen_all_compact)
        else -> matchedInterfaceLabel ?: listenHost
    }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        modifier = modifier
    ) {
        OutlinedTextField(
            value = selectedListenLabel,
            onValueChange = {},
            readOnly = true,
            enabled = !isRunning,
            singleLine = true,
            label = { Text(stringResource(R.string.label_listen_address)) },
            trailingIcon = {
                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
            },
            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = !isRunning)
                .fillMaxWidth()
        )

        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) }
        ) {
            ListenAddressDropdownItem(
                selected = listenHost == ListenAddressValidator.DEFAULT_HOST,
                title = stringResource(R.string.listen_localhost_title),
                subtitle = stringResource(R.string.listen_localhost_subtitle),
                onClick = { onSelectHost(ListenAddressValidator.DEFAULT_HOST) }
            )

            ListenAddressDropdownItem(
                selected = listenHost == ListenAddressValidator.ALL_INTERFACES_HOST,
                title = stringResource(R.string.listen_all_title),
                subtitle = stringResource(R.string.listen_all_subtitle),
                onClick = { onSelectHost(ListenAddressValidator.ALL_INTERFACES_HOST) }
            )

            interfaceOptions.forEach { option ->
                ListenAddressDropdownItem(
                    selected = listenHost == option.address,
                    title = option.interfaceName,
                    subtitle = option.address,
                    onClick = { onSelectHost(option.address) }
                )
            }
        }
    }
}

@Composable
private fun PortTextField(
    portInput: String,
    portError: String?,
    isRunning: Boolean,
    onPortInputChange: (String) -> Unit,
    onCommitPort: () -> Unit,
    onDone: () -> Unit
) {
    var hadFocus by remember { mutableStateOf(false) }

    OutlinedTextField(
        value = portInput,
        onValueChange = onPortInputChange,
        enabled = !isRunning,
        modifier = Modifier
            .width(100.dp)
            .onFocusChanged { focusState ->
                if (hadFocus && !focusState.isFocused) {
                    onCommitPort()
                }
                hadFocus = focusState.isFocused
            },
        label = { Text(stringResource(R.string.label_port)) },
        isError = portError != null,
        supportingText = portError?.let { msg -> { Text(msg) } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Number,
            imeAction = ImeAction.Done
        ),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        shape = RoundedCornerShape(16.dp)
    )
}

@Composable
private fun ServerControlButton(
    isRunning: Boolean,
    isTransitioning: Boolean,
    startEnabled: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    val labelRes = when {
        isTransitioning && isRunning -> R.string.action_stopping_server
        isTransitioning -> R.string.action_starting_server
        isRunning -> R.string.action_stop_server
        else -> R.string.action_start_server
    }
    val buttonContent: @Composable RowScope.() -> Unit = {
        if (isTransitioning) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp
            )
        } else {
            Icon(
                imageVector = if (isRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Text(stringResource(labelRes))
    }

    if (isRunning) {
        FilledTonalButton(
            onClick = onStop,
            enabled = !isTransitioning,
            modifier = Modifier.fillMaxWidth(),
            content = buttonContent
        )
    } else {
        Button(
            onClick = onStart,
            enabled = startEnabled && !isTransitioning,
            modifier = Modifier.fillMaxWidth(),
            content = buttonContent
        )
    }
}

@Composable
private fun BatteryOptimizationWarningBanner(onGrantClick: () -> Unit) {
    WarningBanner(
        message = stringResource(R.string.warning_battery_optimization),
        actionLabel = stringResource(R.string.permission_grant),
        onAction = onGrantClick
    )
}

@Composable
private fun PublicExposureWarningBanner(host: String) {
    val message = if (ListenAddressValidator.isAllInterfacesHost(host)) {
        stringResource(R.string.warning_public_all_interfaces)
    } else {
        stringResource(R.string.warning_public_specific_ip, host)
    }
    WarningBanner(message = message)
}

@Composable
private fun WarningBanner(
    message: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f)
            )
            if (actionLabel != null && onAction != null) {
                TextButton(
                    onClick = onAction,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    )
                ) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
private fun ListenAddressDropdownItem(
    selected: Boolean,
    title: String,
    subtitle: String?,
    onClick: () -> Unit
) {
    DropdownMenuItem(
        text = {
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        trailingIcon = if (selected) {
            {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
        } else {
            null
        },
        onClick = onClick
    )
}
