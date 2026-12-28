package com.kyufie.phonefs.ui.sections.serverstatus

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
    hostInput: String,
    hostError: String?,
    interfaceOptions: List<NetworkInterfaceOption>,
    onExpandedChange: (Boolean) -> Unit,
    onHostInputChange: (String) -> Unit,
    onCommitHost: () -> Unit,
    onDone: () -> Unit,
    onSelectHost: (String) -> Unit,
    onShowSyntaxGuide: () -> Unit,
    modifier: Modifier = Modifier
) {
    var hadFocus by remember { mutableStateOf(false) }
    val trimmedInput = hostInput.trim()

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        modifier = modifier
    ) {
        OutlinedTextField(
            value = hostInput,
            onValueChange = onHostInputChange,
            readOnly = false,
            enabled = !isRunning,
            singleLine = true,
            label = { Text(stringResource(R.string.label_listen_address)) },
            placeholder = { Text(stringResource(R.string.placeholder_listen_address)) },
            isError = hostError != null,
            supportingText = hostError?.let { msg -> { Text(msg) } },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Ascii,
                imeAction = ImeAction.Done
            ),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable, enabled = !isRunning)
                .fillMaxWidth()
                .onFocusChanged { focusState ->
                    if (hadFocus && !focusState.isFocused) onCommitHost()
                    hadFocus = focusState.isFocused
                }
        )

        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) }
        ) {
            ListenAddressDropdownItem(
                selected = trimmedInput == ListenAddressValidator.DEFAULT_HOST,
                title = stringResource(R.string.listen_localhost_title),
                subtitle = stringResource(R.string.listen_localhost_subtitle),
                onClick = { onSelectHost(ListenAddressValidator.DEFAULT_HOST) }
            )
            ListenAddressDropdownItem(
                selected = trimmedInput == ListenAddressValidator.ALL_INTERFACES_HOST,
                title = stringResource(R.string.listen_all_title),
                subtitle = stringResource(R.string.listen_all_subtitle),
                onClick = { onSelectHost(ListenAddressValidator.ALL_INTERFACES_HOST) }
            )
            interfaceOptions.forEach { option ->
                val target = "@${option.interfaceName}"
                ListenAddressDropdownItem(
                    selected = trimmedInput == target,
                    title = target,
                    subtitle = option.addresses.joinToString(", "),
                    onClick = { onSelectHost(target) }
                )
            }
            HorizontalDivider(modifier = Modifier.padding(bottom = 8.dp))
            DropdownMenuItem(
                text = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Info,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.action_listen_syntax_guide),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                },
                onClick = onShowSyntaxGuide
            )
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
            Column(
                modifier = Modifier.padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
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
