package com.kyufie.phonefs.ui.sections

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.kyufie.phonefs.R
import com.kyufie.phonefs.vfs.AccessScope
import com.kyufie.phonefs.vfs.GrantState
import com.kyufie.phonefs.vfs.ScopeNode
import com.kyufie.phonefs.vfs.ScopeTree

/** The expandable path tree, followed by any grants for paths that are not in it. */
internal fun LazyListScope.scopeItems(
    tree: ScopeTree,
    grants: Set<AccessScope.Grant>,
    expanded: Set<List<String>>,
    onExpandedChange: (Set<List<String>>) -> Unit,
    onGrantsChange: (Set<AccessScope.Grant>) -> Unit
) {
    item {
        Text(stringResource(R.string.scope_help), style = MaterialTheme.typography.bodySmall)
    }
    val root = tree.root
    if (root == null) {
        item { Text(stringResource(R.string.scope_loading)) }
        return
    }

    val visible = mutableListOf<ScopeNode>()
    fun visit(node: ScopeNode) {
        visible.add(node)
        if (node.segments in expanded) tree.children(node.segments).forEach(::visit)
    }
    visit(root)

    items(visible.size, key = { visible[it].segments.joinToString("/", prefix = "/") }) { index ->
        val node = visible[index]
        val label = node.segments.lastOrNull().orEmpty() + if (node.isDirectory) "/" else ""
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = (node.segments.size * 12).dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val marker = when {
                !node.isDirectory -> ""
                node.segments in expanded -> "▾ "
                else -> "▸ "
            }
            Text(
                text = marker + label,
                modifier = Modifier.weight(1f).clickable(enabled = node.isDirectory) {
                    onExpandedChange(
                        if (node.segments in expanded) expanded - setOf(node.segments)
                        else expanded + setOf(node.segments)
                    )
                }.padding(vertical = 12.dp)
            )
            "rwx".filter { it in node.flags }.forEach { flag ->
                val state = tree.state(grants, node.segments, flag)
                TriStateCheckbox(
                    state = when (state) {
                        GrantState.CHECKED -> ToggleableState.On
                        GrantState.PARTIAL -> ToggleableState.Indeterminate
                        GrantState.NONE -> ToggleableState.Off
                    },
                    onClick = {
                        onGrantsChange(tree.set(grants, node.segments, flag, state != GrantState.CHECKED))
                    }
                )
                Text(flag.toString(), style = MaterialTheme.typography.labelMedium)
            }
        }
    }

    val missing = grants.filter { it.segments !in tree }
    if (missing.isEmpty()) return
    item { Text(stringResource(R.string.scope_other_grants)) }
    missing.forEach { grant ->
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(AccessScope(setOf(grant)).toString(), modifier = Modifier.weight(1f))
                IconButton(onClick = { onGrantsChange(grants - grant) }) {
                    Icon(Icons.Rounded.Clear, stringResource(R.string.action_remove_grant))
                }
            }
        }
    }
}
