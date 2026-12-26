package com.kyufie.phonefs.ui.sections

import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kyufie.phonefs.R
import com.kyufie.phonefs.ssh.AddKeyException
import com.kyufie.phonefs.ssh.AuthorizedKeyItem
import com.kyufie.phonefs.ssh.KeyLine
import com.kyufie.phonefs.vfs.AccessScope
import com.kyufie.phonefs.vfs.ScopeTree
import kotlinx.coroutines.launch

private const val COMMAND = "command"
private const val SCOPE = "phonefs-allow"

// The same corners as the fields in the server status card.
private val FieldShape = RoundedCornerShape(16.dp)

/** Adds a key, or edits [original]. Options the form has no control for are kept as written. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun KeyEditorScreen(
    original: AuthorizedKeyItem?,
    scopeEntries: List<String>,
    isServerRunning: Boolean,
    onSave: suspend (line: String, name: String?, restart: Boolean) -> Result<Unit>,
    onDismiss: () -> Unit
) {
    val initial = remember { KeyLine.parse(original?.line.orEmpty()) }
    val initialScope = remember { initial.value(SCOPE)?.let { AccessScope.parse(it) } }
    var name by remember { mutableStateOf(original?.name.orEmpty()) }
    var keyText by remember { mutableStateOf(initial.key) }
    var options by remember { mutableStateOf(initial.copy(key = "")) }
    var command by remember { mutableStateOf(initial.value(COMMAND).orEmpty()) }
    var limited by remember { mutableStateOf(initial.value(SCOPE) != null) }
    var grants by remember { mutableStateOf(initialScope?.grants.orEmpty()) }
    var advanced by remember { mutableStateOf(initial.options.isNotEmpty()) }
    var expanded by remember { mutableStateOf(setOf(emptyList<String>())) }
    var error by remember { mutableStateOf<KeyError?>(null) }
    var isSubmitting by remember { mutableStateOf(false) }
    var pendingLine by remember { mutableStateOf<String?>(null) }
    val tree = remember(scopeEntries) { ScopeTree.fromEntries(scopeEntries) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // A pasted line that carries options fills in the controls.
    fun setKeyText(text: String) {
        error = null
        val parsed = KeyLine.parse(text)
        val isFullLine = parsed.key.split(' ').getOrNull(1)?.startsWith("AAAA") == true
        if (parsed.options.isEmpty() || !isFullLine) {
            keyText = text
            return
        }
        keyText = parsed.key
        options = parsed.copy(key = "")
        command = parsed.value(COMMAND).orEmpty()
        val pasted = parsed.value(SCOPE)
        limited = pasted != null
        grants = pasted?.let { AccessScope.parse(it)?.grants }.orEmpty()
        advanced = true
    }

    fun save(line: String, restart: Boolean) {
        pendingLine = null
        scope.launch {
            isSubmitting = true
            val result = onSave(line, name, restart)
            // Stays set on success so that nothing can be tapped while the screen leaves.
            isSubmitting = result.isSuccess
            result.exceptionOrNull()?.let { error = formatKeyError(it) }
        }
    }

    fun submit() {
        if ('"' in command) {
            error = KeyError(R.string.error_command_quote)
            return
        }
        if (limited && grants.isEmpty()) {
            // An unreadable existing value is kept so that it is rejected, not widened.
            val keepInvalid = initial.value(SCOPE) != null && initialScope == null
            if (!keepInvalid) {
                error = KeyError(R.string.error_empty_scope)
                return
            }
        }
        val scopeValue = when {
            !limited -> null
            grants.isEmpty() -> options.value(SCOPE)
            grants == initialScope?.grants -> initial.value(SCOPE)
            else -> AccessScope(grants).toString()
        }
        val line = options.copy(key = keyText.trim())
            .withValue(COMMAND, command.ifBlank { null })
            .withValue(SCOPE, scopeValue)
        val accessChanged = original != null && line.access() != initial.access()
        if (accessChanged && isServerRunning) pendingLine = line.toString() else save(line.toString(), false)
    }

    pendingLine?.let { line ->
        AlertDialog(
            onDismissRequest = { pendingLine = null },
            title = { Text(stringResource(R.string.dialog_restart_title)) },
            text = { Text(stringResource(R.string.dialog_restart_message)) },
            confirmButton = {
                TextButton(onClick = { save(line, true) }) {
                    Text(stringResource(R.string.action_save_restart))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingLine = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
                TextButton(onClick = { save(line, false) }) {
                    Text(stringResource(R.string.action_save_only))
                }
            }
        )
    }

    // Back is swallowed while saving so that the result is not lost.
    BackHandler { if (!isSubmitting) onDismiss() }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(
                            if (original == null) R.string.dialog_add_key_title else R.string.dialog_edit_key_title
                        )
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onDismiss, enabled = !isSubmitting) {
                        Icon(Icons.Rounded.Clear, stringResource(R.string.action_cancel))
                    }
                },
                actions = {
                    TextButton(onClick = ::submit, enabled = keyText.isNotBlank() && !isSubmitting) {
                        Text(stringResource(R.string.action_save))
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // At the top so that it is visible next to the Save action.
            error?.let { err ->
                item {
                    val text = if (err.arg != null) {
                        stringResource(err.resId, err.arg)
                    } else {
                        stringResource(err.resId)
                    }
                    Text(text, color = MaterialTheme.colorScheme.error)
                }
            }
            item {
                OutlinedTextField(
                    shape = FieldShape,
                    value = name,
                    onValueChange = {
                        name = it
                        error = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.hint_key_name)) },
                    placeholder = { Text(stringResource(R.string.placeholder_key_name)) },
                    singleLine = true
                )
            }
            item {
                OutlinedTextField(
                    shape = FieldShape,
                    value = keyText,
                    onValueChange = ::setKeyText,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.hint_public_key)) },
                    placeholder = { Text(stringResource(R.string.placeholder_public_key)) },
                    trailingIcon = {
                        if (keyText.isNotEmpty()) {
                            IconButton(onClick = { setKeyText("") }) {
                                Icon(Icons.Rounded.Clear, contentDescription = null)
                            }
                        } else {
                            IconButton(onClick = {
                                val clip = context.getSystemService(ClipboardManager::class.java)
                                    ?.primaryClip
                                    ?.takeIf { it.itemCount > 0 }
                                    ?.getItemAt(0)
                                    ?.coerceToText(context)
                                    ?.toString()
                                if (!clip.isNullOrBlank()) setKeyText(clip.trim())
                            }) {
                                Icon(Icons.Rounded.ContentPaste, stringResource(R.string.action_paste_key))
                            }
                        }
                    },
                    maxLines = 4
                )
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { advanced = !advanced }.padding(vertical = 12.dp, horizontal = 5.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(stringResource(R.string.section_advanced_options))
                    Icon(
                        if (advanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null
                    )
                }
            }
            if (!advanced) return@LazyColumn
            item {
                OutlinedTextField(
                    shape = FieldShape,
                    value = command,
                    onValueChange = {
                        command = it.replace("\n", "")
                        error = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.option_forced_command)) },
                    supportingText = { Text(stringResource(R.string.option_forced_command_help)) },
                    singleLine = true
                )
            }
            item {
                Row (modifier = Modifier.padding(horizontal = 5.dp)) {
                    SwitchRow(
                        label = stringResource(R.string.option_shell),
                        checked = command.isBlank() && !options.shellDisabled,
                        enabled = command.isBlank(),
                        onChange = { options = options.withShell(it) },
                    )
                }
            }
            item {
                Row (modifier = Modifier.padding(horizontal = 5.dp)) {
                    SwitchRow(
                        label = stringResource(R.string.option_limit_paths),
                        checked = limited,
                        enabled = true,
                        onChange = {
                            limited = it
                            error = null
                        }
                    )
                }
            }
            if (limited) {
                scopeItems(
                    tree = tree,
                    grants = grants,
                    expanded = expanded,
                    onExpandedChange = { expanded = it },
                    onGrantsChange = {
                        grants = it
                        error = null
                    }
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

private class KeyError(@StringRes val resId: Int, val arg: String? = null)

private fun formatKeyError(error: Throwable): KeyError = when (error) {
    is AddKeyException.EmptyKeyException -> KeyError(R.string.error_empty_key)
    is AddKeyException.DuplicateKeyException -> KeyError(R.string.error_duplicate_key)
    is AddKeyException.DuplicateKeyNameException -> KeyError(R.string.error_duplicate_key_name)
    is AddKeyException.InvalidScopeException -> KeyError(R.string.error_invalid_key_scope)
    is AddKeyException.KeyNotFoundException -> KeyError(R.string.error_key_not_found)
    is AddKeyException.AmbiguousOptionException -> KeyError(R.string.error_ambiguous_option)
    is AddKeyException.UnsupportedOptionException ->
        KeyError(R.string.error_unsupported_key_option, error.option)
    else -> error.message?.takeIf { it.isNotBlank() }
        ?.let { KeyError(R.string.msg_invalid_key, it) }
        ?: KeyError(R.string.error_invalid_key)
}
