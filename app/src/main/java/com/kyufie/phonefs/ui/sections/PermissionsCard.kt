package com.kyufie.phonefs.ui.sections

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.kyufie.phonefs.R
import com.kyufie.phonefs.ui.components.SectionCard
import com.kyufie.phonefs.ui.components.SectionCardDefaults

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
        contentSpacing = 12.dp,
        contentHorizontalPadding = 0.dp
    ) {
        Text(
            text = stringResource(R.string.permissions_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(
                start = SectionCardDefaults.ContentHorizontalPadding,
                end = SectionCardDefaults.ContentHorizontalPadding,
                bottom = 8.dp
            )
        )
        permissions.forEachIndexed { index, item ->
            key(item.id) {
                if (index > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(
                            horizontal = SectionCardDefaults.ContentHorizontalPadding
                        ),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                    )
                }
                PermissionRow(
                    item = item,
                    hasDividerAbove = index > 0,
                    hasDividerBelow = index < permissions.lastIndex,
                    onClick = { onPermissionClick(item) }
                )
            }
        }
    }
}

@Composable
private fun PermissionRow(
    item: PermissionItemUi,
    hasDividerAbove: Boolean,
    hasDividerBelow: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = item.isGranted,
                role = Role.Checkbox,
                onValueChange = { onClick() }
            )
            .padding(
                start = SectionCardDefaults.ContentHorizontalPadding,
                top = if (hasDividerAbove) 6.dp else 0.dp,
                end = SectionCardDefaults.ContentHorizontalPadding,
                bottom = if (hasDividerBelow) 6.dp else 0.dp
            )
            .defaultMinSize(minHeight = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = item.description,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
        RoundedCheckbox(checked = item.isGranted)
    }
}

@Composable
private fun RoundedCheckbox(
    checked: Boolean,
    modifier: Modifier = Modifier
) {
    val containerColor by animateColorAsState(
        targetValue = if (checked) MaterialTheme.colorScheme.primary else Color.Transparent,
        label = "permissionCheckboxContainer"
    )
    val borderColor by animateColorAsState(
        targetValue = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        label = "permissionCheckboxBorder"
    )

    Box(
        modifier = modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(containerColor)
            .border(width = 2.dp, color = borderColor, shape = CircleShape),
        contentAlignment = Alignment.Center
    ) {
        if (checked) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(14.dp)
            )
        }
    }
}
