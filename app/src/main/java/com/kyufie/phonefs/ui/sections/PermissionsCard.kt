package com.kyufie.phonefs.ui.sections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.kyufie.phonefs.R
import com.kyufie.phonefs.ui.components.SectionCard

data class PermissionItemUi(
    val id: String,
    val description: String,
    val isGranted: Boolean
)

@Composable
fun PermissionsCard(
    permissions: List<PermissionItemUi>,
    onPermissionClick: (PermissionItemUi) -> Unit
) {
    SectionCard(
        icon = Icons.Rounded.Security,
        title = stringResource(R.string.section_permissions),
        contentSpacing = 12.dp
    ) {
        permissions.forEachIndexed { index, item ->
            key(item.id) {
                if (index > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 2.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                    )
                }
                PermissionRow(
                    item = item,
                    onClick = { onPermissionClick(item) }
                )
            }
        }
    }
}

@Composable
private fun PermissionRow(
    item: PermissionItemUi,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .toggleable(
                value = item.isGranted,
                enabled = !item.isGranted,
                role = Role.Checkbox,
                onValueChange = { onClick() }
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = item.description,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
        Checkbox(
            checked = item.isGranted,
            onCheckedChange = null
        )
    }
}
