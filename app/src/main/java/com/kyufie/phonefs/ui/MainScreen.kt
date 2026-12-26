package com.kyufie.phonefs.ui

import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kyufie.phonefs.R
import com.kyufie.phonefs.ssh.AuthorizedKeyItem
import com.kyufie.phonefs.ui.components.ReleaseNoticeBanner
import com.kyufie.phonefs.ui.sections.AuthorizedKeysCallbacks
import com.kyufie.phonefs.ui.sections.AuthorizedKeysCard
import com.kyufie.phonefs.ui.sections.KeyEditorScreen
import com.kyufie.phonefs.ui.sections.PermissionItemUi
import com.kyufie.phonefs.ui.sections.PermissionsCard
import com.kyufie.phonefs.ui.sections.serverstatus.ServerCallbacks
import com.kyufie.phonefs.ui.sections.serverstatus.ServerStatusCard
import com.kyufie.phonefs.ui.sections.serverstatus.ServerUiState
import com.kyufie.phonefs.update.ReleaseNotice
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
    scopeEntries: List<String>,
    serverError: String? = null,
    onDismissServerError: () -> Unit = {},
    releaseNotice: ReleaseNotice? = null,
    onDismissReleaseNotice: () -> Unit = {}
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

    // Declared outside the transition so that the page keeps its scroll position.
    val listState = rememberLazyListState()
    var page by remember { mutableStateOf<Page>(Page.Main) }

    AnimatedContent(
        targetState = page,
        transitionSpec = {
            // The editor comes in from the end side and leaves the same way.
            val direction = if (targetState == Page.Main) {
                AnimatedContentTransitionScope.SlideDirection.End
            } else {
                AnimatedContentTransitionScope.SlideDirection.Start
            }
            (slideIntoContainer(direction, tween(300), initialOffset = { it / 4 }) + fadeIn(tween(300)))
                .togetherWith(
                    slideOutOfContainer(direction, tween(300), targetOffset = { it / 4 }) + fadeOut(tween(150))
                )
        },
        label = "page"
    ) { current ->
        if (current != Page.Main) {
            val original = (current as? Page.Edit)?.key
            val savedMessage = stringResource(
                if (original == null) R.string.msg_key_added else R.string.msg_key_saved
            )
            val close = { page = Page.Main }
            LaunchedEffect(Unit) { authorizedKeysCallbacks.onRequestScopeEntries() }
            KeyEditorScreen(
                original = original,
                scopeEntries = scopeEntries,
                isServerRunning = serverState.isRunning,
                onSave = { line, name, restart ->
                    val result = if (original == null) {
                        authorizedKeysCallbacks.onAddKey(line, name)
                    } else {
                        authorizedKeysCallbacks.onUpdateKey(original, line, name)
                    }
                    if (result.isSuccess) {
                        close()
                        if (restart) authorizedKeysCallbacks.onRestartServer()
                        showSnackbar(savedMessage)
                    }
                    result
                },
                onDismiss = close
            )
            return@AnimatedContent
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
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .imePadding(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (releaseNotice != null) {
                    item(key = "release_notice") {
                        val uriHandler = LocalUriHandler.current
                        ReleaseNoticeBanner(
                            notice = releaseNotice,
                            onViewRelease = {
                                runCatching { uriHandler.openUri(releaseNotice.releaseUrl) }
                            },
                            onDismiss = onDismissReleaseNotice
                        )
                    }
                }

                item(key = "server") {
                    ServerStatusCard(
                        state = serverState,
                        callbacks = serverCallbacks,
                        onShowSnackbar = showSnackbar
                    )
                }

                item(key = "keys") {
                    AuthorizedKeysCard(
                        keys = authorizedKeys,
                        callbacks = authorizedKeysCallbacks,
                        onAddClick = { page = Page.Add },
                        onEditClick = { page = Page.Edit(it) },
                        isServerRunning = serverState.isRunning,
                        onShowSnackbar = showSnackbar
                    )
                }

                item(key = "permissions") {
                    PermissionsCard(
                        permissions = permissions,
                        onPermissionClick = onPermissionClick
                    )
                }

                item(key = "source_link") {
                    val uriHandler = LocalUriHandler.current
                    val githubUrl = stringResource(R.string.url_github_repo)
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        TextButton(
                            onClick = { runCatching { uriHandler.openUri(githubUrl) } },
                            colors = ButtonDefaults.textButtonColors(
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_github),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.action_view_source_github),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
            }
        }
    }
}

private sealed interface Page {
    data object Main : Page
    data object Add : Page
    data class Edit(val key: AuthorizedKeyItem) : Page
}
