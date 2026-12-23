package com.kyufie.phonefs.ui

import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kyufie.phonefs.R
import com.kyufie.phonefs.ssh.AuthorizedKeyItem
import com.kyufie.phonefs.ui.sections.AuthorizedKeysCallbacks
import com.kyufie.phonefs.ui.sections.AuthorizedKeysCard
import com.kyufie.phonefs.ui.sections.PermissionItemUi
import com.kyufie.phonefs.ui.sections.PermissionsCard
import com.kyufie.phonefs.ui.sections.serverstatus.ServerCallbacks
import com.kyufie.phonefs.ui.sections.serverstatus.ServerStatusCard
import com.kyufie.phonefs.ui.sections.serverstatus.ServerUiState
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    serverState: ServerUiState,
    serverCallbacks: ServerCallbacks,
    permissions: List<PermissionItemUi>,
    onPermissionClick: (PermissionItemUi) -> Unit,
    authorizedKeys: List<AuthorizedKeyItem>,
    authorizedKeysCallbacks: AuthorizedKeysCallbacks,
    serverError: String? = null,
    onDismissServerError: () -> Unit = {}
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    LaunchedEffect(serverError) {
        if (serverError != null) {
            snackbarHostState.showSnackbar(serverError)
            onDismissServerError()
        }
    }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val context = LocalContext.current
    val appVersion = remember(context) {
        val versionName = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                ).versionName
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }
        }.getOrNull()
        versionName?.let { "v$it" }.orEmpty()
    }

    val showSnackbar: (String) -> Unit = remember(snackbarHostState, scope) {
        { message ->
            scope.launch {
                snackbarHostState.showSnackbar(message)
            }
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (appVersion.isNotEmpty()) {
                            Text(
                                text = appVersion,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                scrollBehavior = scrollBehavior
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item(key = "server") {
                ServerStatusCard(
                    state = serverState,
                    callbacks = serverCallbacks
                )
            }

            item(key = "keys") {
                AuthorizedKeysCard(
                    keys = authorizedKeys,
                    callbacks = authorizedKeysCallbacks,
                    onShowSnackbar = showSnackbar
                )
            }

            item(key = "permissions") {
                PermissionsCard(
                    permissions = permissions,
                    onPermissionClick = onPermissionClick
                )
            }
        }
    }
}
