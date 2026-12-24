package com.kyufie.phonefs.ui.sections

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kyufie.phonefs.R
import com.kyufie.phonefs.ssh.AddKeyException
import com.kyufie.phonefs.ssh.AuthorizedKeyItem
import com.kyufie.phonefs.ui.components.SectionCard
import kotlinx.coroutines.launch

data class AuthorizedKeysCallbacks(
    val onAddKey: suspend (String, String?) -> Result<Unit>,
    val onRemoveKey: suspend (AuthorizedKeyItem) -> Boolean
)

@Composable
fun AuthorizedKeysCard(
    keys: List<AuthorizedKeyItem>,
    callbacks: AuthorizedKeysCallbacks,
    onShowSnackbar: (String) -> Unit
) {
    var showAddDialog by remember { mutableStateOf(false) }
    var keyPendingRemoval by remember { mutableStateOf<AuthorizedKeyItem?>(null) }
    val scope = rememberCoroutineScope()

    val keyAddedMsg = stringResource(R.string.msg_key_added)
    val keyRemovedMsg = stringResource(R.string.msg_key_removed)

    if (showAddDialog) {
        AddKeyDialog(
            onAddKey = { rawLine, name ->
                val result = callbacks.onAddKey(rawLine, name)
                if (result.isSuccess) {
                    showAddDialog = false
                    onShowSnackbar(keyAddedMsg)
                }
                result
            },
            onDismiss = { showAddDialog = false }
        )
    }

    keyPendingRemoval?.let { targetKey ->
        RemoveKeyConfirmDialog(
            targetKey = targetKey,
            onConfirm = {
                keyPendingRemoval = null
                scope.launch {
                    if (callbacks.onRemoveKey(targetKey)) {
                        onShowSnackbar(keyRemovedMsg)
                    }
                }
            },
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
                            onRemove = { keyPendingRemoval = keyItem }
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        Button(
            onClick = { showAddDialog = true },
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
private fun AddKeyDialog(
    onAddKey: suspend (String, String?) -> Result<Unit>,
    onDismiss: () -> Unit
) {
    var nameInput by remember { mutableStateOf("") }
    var keyInput by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var isSubmitting by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = {
            if (!isSubmitting) onDismiss()
        },
        title = { Text(stringResource(R.string.dialog_add_key_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = {
                        nameInput = it
                        if (errorMessage != null) errorMessage = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.hint_key_name)) },
                    placeholder = { Text(stringResource(R.string.placeholder_key_name)) },
                    singleLine = true,
                    trailingIcon = if (nameInput.isNotEmpty()) {
                        {
                            IconButton(onClick = {
                                nameInput = ""
                                if (errorMessage != null) errorMessage = null
                            }) {
                                Icon(
                                    imageVector = Icons.Rounded.Clear,
                                    contentDescription = null
                                )
                            }
                        }
                    } else {
                        null
                    },
                    shape = RoundedCornerShape(16.dp)
                )

                OutlinedTextField(
                    value = keyInput,
                    onValueChange = {
                        keyInput = it
                        if (errorMessage != null) errorMessage = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.hint_public_key)) },
                    placeholder = { Text(stringResource(R.string.placeholder_public_key)) },
                    isError = errorMessage != null,
                    supportingText = errorMessage?.let { msg ->
                        { Text(msg) }
                    },
                    trailingIcon = {
                        if (keyInput.isNotEmpty()) {
                            IconButton(onClick = {
                                keyInput = ""
                                if (errorMessage != null) errorMessage = null
                            }) {
                                Icon(
                                    imageVector = Icons.Rounded.Clear,
                                    contentDescription = null
                                )
                            }
                        } else {
                            IconButton(onClick = {
                                val clipboard = context.getSystemService(ClipboardManager::class.java)
                                val clipText = clipboard?.primaryClip
                                    ?.takeIf { it.itemCount > 0 }
                                    ?.getItemAt(0)
                                    ?.coerceToText(context)
                                    ?.toString()
                                if (!clipText.isNullOrBlank()) {
                                    keyInput = clipText
                                    if (errorMessage != null) errorMessage = null
                                }
                            }) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentPaste,
                                    contentDescription = stringResource(R.string.action_paste_key)
                                )
                            }
                        }
                    },
                    minLines = 3,
                    maxLines = 4,
                    shape = RoundedCornerShape(16.dp)
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (isSubmitting) return@TextButton
                    scope.launch {
                        isSubmitting = true
                        val result = onAddKey(keyInput, nameInput)
                        isSubmitting = false
                        if (result.isFailure) {
                            errorMessage = formatAddKeyError(context, result.exceptionOrNull())
                        }
                    }
                },
                enabled = keyInput.isNotBlank() && !isSubmitting
            ) {
                Text(stringResource(R.string.action_add))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isSubmitting
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
private fun RemoveKeyConfirmDialog(
    targetKey: AuthorizedKeyItem,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dialog_remove_key_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.dialog_remove_key_message))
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
            TextButton(onClick = onConfirm) {
                Text(
                    text = stringResource(R.string.action_confirm_remove),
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

@Composable
private fun AuthorizedKeyRow(
    keyItem: AuthorizedKeyItem,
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
            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = stringResource(R.string.action_remove_key),
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

private fun formatAddKeyError(context: Context, error: Throwable?): String = when (error) {
    is AddKeyException.EmptyKeyException -> context.getString(R.string.error_empty_key)
    is AddKeyException.DuplicateKeyException -> context.getString(R.string.error_duplicate_key)
    is AddKeyException.DuplicateKeyNameException -> context.getString(R.string.error_duplicate_key_name)
    is AddKeyException.InvalidScopeException -> context.getString(R.string.error_invalid_key_scope)
    is AddKeyException.UnsupportedOptionException ->
        context.getString(R.string.error_unsupported_key_option, error.option)
    else -> {
        val detail = error?.message?.takeIf { it.isNotBlank() }
        if (detail != null) {
            context.getString(R.string.msg_invalid_key, detail)
        } else {
            context.getString(R.string.error_invalid_key)
        }
    }
}
