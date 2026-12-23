package com.kyufie.phonefs.ui.sections.serverstatus

import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kyufie.phonefs.R

@Composable
internal fun ServerControlButton(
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
