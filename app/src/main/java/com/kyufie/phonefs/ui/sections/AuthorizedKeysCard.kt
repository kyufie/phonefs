package com.kyufie.phonefs.ui.sections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kyufie.phonefs.R
import com.kyufie.phonefs.ssh.AuthorizedKeyItem
import com.kyufie.phonefs.ui.components.SectionCard
import kotlinx.coroutines.launch

data class AuthorizedKeysCallbacks(
    val onAddKey: suspend (String, String?) -> Result<Unit>,
    val onRemoveKey: suspend (AuthorizedKeyItem) -> Boolean,
    val onUpdateKey: suspend (AuthorizedKeyItem, String, String?) -> Result<Unit>,
    val onRequestScopeEntries: () -> Unit,
    val onRestartServer: () -> Unit
)

@Composable
fun AuthorizedKeysCard(
    keys: List<AuthorizedKeyItem>,
    callbacks: AuthorizedKeysCallbacks,
    onAddClick: () -> Unit,
    onEditClick: (AuthorizedKeyItem) -> Unit,
    isServerRunning: Boolean,
    onShowSnackbar: (String) -> Unit
) {
    var keyPendingRemoval by remember { mutableStateOf<AuthorizedKeyItem?>(null) }
    val scope = rememberCoroutineScope()

    val keyRemovedMsg = stringResource(R.string.msg_key_removed)

    keyPendingRemoval?.let { targetKey ->
        val remove: (Boolean) -> Unit = { restart ->
            keyPendingRemoval = null
            scope.launch {
                if (callbacks.onRemoveKey(targetKey)) {
                    if (restart) callbacks.onRestartServer()
                    onShowSnackbar(keyRemovedMsg)
                }
            }
        }
        RemoveKeyConfirmDialog(
            targetKey = targetKey,
            isServerRunning = isServerRunning,
            onConfirm = remove,
            onDismiss = { keyPendingRemoval = null }
        )
    }

    SectionCard(
        icon = Icons.Rounded.Key,
        title = stringResource(R.string.section_authorized_keys),
        contentSpacing = 14.dp
    ) {
        if (keys.isEmpty()) {
            Text(
                text = stringResource(R.string.empty_authorized_keys),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                keys.forEach { keyItem ->
                    key(keyItem.line) {
                        AuthorizedKeyRow(
                            keyItem = keyItem,
                            onEdit = { onEditClick(keyItem) },
                            onRemove = { keyPendingRemoval = keyItem }
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        Button(
            onClick = onAddClick,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.action_add_key))
        }
    }
}

@Composable
private fun RemoveKeyConfirmDialog(
    targetKey: AuthorizedKeyItem,
    isServerRunning: Boolean,
    onConfirm: (restart: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dialog_remove_key_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.dialog_remove_key_message))
                if (isServerRunning) Text(stringResource(R.string.dialog_restart_message))
                if (targetKey.name != null) {
                    Text(
                        text = targetKey.name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                }
                Text(
                    text = targetKey.line,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(isServerRunning) }) {
                Text(
                    text = stringResource(
                        if (isServerRunning) R.string.action_remove_restart else R.string.action_confirm_remove
                    ),
                    color = MaterialTheme.colorScheme.error
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
            if (isServerRunning) {
                TextButton(onClick = { onConfirm(false) }) {
                    Text(stringResource(R.string.action_remove_only))
                }
            }
        }
    )
}

@Composable
private fun AuthorizedKeyRow(
    keyItem: AuthorizedKeyItem,
    onEdit: () -> Unit,
    onRemove: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, top = 8.dp, bottom = 8.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (keyItem.name != null) {
                    Text(
                        text = keyItem.name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = keyItem.line,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = if (keyItem.name != null) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            var isMenuOpen by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { isMenuOpen = true }) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.action_more_options)
                    )
                }
                DropdownMenu(
                    expanded = isMenuOpen,
                    onDismissRequest = { isMenuOpen = false },
                    shape = RoundedCornerShape(12.dp)
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_edit_key)) },
                        leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                        onClick = {
                            isMenuOpen = false
                            onEdit()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_remove_key)) },
                        leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null) },
                        colors = MenuDefaults.itemColors(
                            textColor = MaterialTheme.colorScheme.error,
                            leadingIconColor = MaterialTheme.colorScheme.error
                        ),
                        onClick = {
                            isMenuOpen = false
                            onRemove()
                        }
                    )
                }
            }
        }
    }
}
