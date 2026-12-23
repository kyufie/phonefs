package com.kyufie.phonefs.ui.sections.serverstatus

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.kyufie.phonefs.R
import com.kyufie.phonefs.ssh.ListenAddressValidator
import com.kyufie.phonefs.ssh.NetworkInterfaceOption

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ListenAddressDropdown(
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
        ListenAddressValidator.DEFAULT_HOST -> stringResource(R.string.listen_localhost_compact)
        ListenAddressValidator.ALL_INTERFACES_HOST -> stringResource(R.string.listen_all_compact)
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
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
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
internal fun PortTextField(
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
                if (hadFocus && !focusState.isFocused) onCommitPort()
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
