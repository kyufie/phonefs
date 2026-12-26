package com.kyufie.phonefs.ui.sections.serverstatus

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.kyufie.phonefs.R
import com.kyufie.phonefs.ui.components.SectionCardDefaults

@Composable
internal fun StartAtBootRow(
    checked: Boolean,
    canDrawOverlays: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onRequestOverlayPermission: () -> Unit
) {
    var showInfo by rememberSaveable { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = SectionCardDefaults.ContentHorizontalPadding),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.label_start_at_boot),
            style = MaterialTheme.typography.bodyMedium
        )
        IconButton(onClick = { showInfo = true }) {
            Icon(
                imageVector = Icons.Rounded.Info,
                contentDescription = stringResource(R.string.action_start_at_boot_info),
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }

    if (showInfo) {
        AlertDialog(
            onDismissRequest = { showInfo = false },
            title = { Text(stringResource(R.string.label_start_at_boot)) },
            text = { Text(stringResource(R.string.dialog_start_at_boot_message)) },
            confirmButton = {
                TextButton(onClick = { showInfo = false }) {
                    Text(stringResource(R.string.action_close))
                }
            },
            dismissButton = {
                TextButton(onClick = onRequestOverlayPermission, enabled = !canDrawOverlays) {
                    val state = if (canDrawOverlays) {
                        R.string.permission_granted
                    } else {
                        R.string.permission_grant
                    }
                    Text(stringResource(state))
                }
            }
        )
    }
}
