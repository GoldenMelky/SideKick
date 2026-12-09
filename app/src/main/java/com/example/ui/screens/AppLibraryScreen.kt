package com.example.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.AppStatus
import com.example.core.IpaApp
import com.example.ui.components.AppIconAvatar
import com.example.ui.components.ExpiryProgressRing
import com.example.ui.components.SideKickErrorState
import com.example.ui.components.SideKickLoadingState
import com.example.ui.components.StatusPill
import com.example.ui.theme.LocalSideKickColors
import com.example.ui.theme.MonoCodeStyle
import com.example.ui.theme.SideKickTheme
import com.example.viewmodel.AppsUiState
import com.example.viewmodel.AppsViewModel

@Composable
fun AppLibraryRoute(
    viewModel: AppsViewModel,
    onEditApp: (String) -> Unit,
    onInstallOrRefreshApp: (String) -> Unit,
    onShowSnackbar: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val showLimitDialog by viewModel.showActiveLimitDialog.collectAsStateWithLifecycle()

    val ipaPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importIpa(uri)
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.snackbarMessages.collect { msg ->
            onShowSnackbar(msg)
        }
    }

    if (showLimitDialog) {
        AlertDialog(
            onDismissRequest = viewModel::dismissLimitDialog,
            icon = {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    tint = LocalSideKickColors.current.warning
                )
            },
            title = { Text(stringResource(R.string.apps_active_limit_title)) },
            text = { Text(stringResource(R.string.apps_active_limit_body)) },
            confirmButton = {
                TextButton(
                    onClick = viewModel::dismissLimitDialog,
                    modifier = Modifier.testTag("active_limit_dialog_ok")
                ) {
                    Text(stringResource(R.string.apps_active_limit_ok))
                }
            }
        )
    }

    AppLibraryScreen(
        uiState = uiState,
        onImportIpa = { ipaPicker.launch(arrayOf("*/*")) },
        onToggleActive = viewModel::toggleAppActive,
        onEdit = onEditApp,
        onSign = viewModel::signApp,
        onInstall = onInstallOrRefreshApp,
        onRefresh = onInstallOrRefreshApp,
        onDelete = viewModel::deleteApp,
        onRetry = viewModel::clearError,
        modifier = modifier
    )
}

@Composable
fun AppLibraryScreen(
    uiState: AppsUiState,
    onImportIpa: () -> Unit,
    onToggleActive: (String, Boolean) -> Unit,
    onEdit: (String) -> Unit,
    onSign: (String) -> Unit,
    onInstall: (String) -> Unit,
    onRefresh: (String) -> Unit,
    onDelete: (String) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    var pendingDeleteApp by remember { mutableStateOf<IpaApp?>(null) }

    pendingDeleteApp?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteApp = null },
            title = { Text(stringResource(R.string.apps_delete_confirm_title, target.displayName)) },
            text = { Text(stringResource(R.string.apps_delete_confirm_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDelete(target.id)
                        pendingDeleteApp = null
                    },
                    modifier = Modifier.testTag("confirm_delete_app_button")
                ) {
                    Text(
                        text = stringResource(R.string.apps_action_delete),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteApp = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onImportIpa,
                icon = {
                    if (uiState is AppsUiState.Success && uiState.isImporting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(Icons.Filled.Add, contentDescription = null)
                    }
                },
                text = { Text(stringResource(R.string.apps_fab_import)) },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.testTag("import_ipa_fab")
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (uiState) {
                is AppsUiState.Loading -> SideKickLoadingState()
                is AppsUiState.Error -> SideKickErrorState(
                    message = uiState.message,
                    onRetry = onRetry
                )
                is AppsUiState.Empty -> AppsEmptyState()
                is AppsUiState.Success -> {
                    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                        val isWide = maxWidth >= 720.dp

                        Column(modifier = Modifier.fillMaxSize()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = stringResource(R.string.apps_screen_title),
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = MaterialTheme.colorScheme.onBackground
                                )
                                val ext = LocalSideKickColors.current
                                val counterColor = if (uiState.activeCount >= 3) {
                                    ext.warning
                                } else {
                                    MaterialTheme.colorScheme.primary
                                }
                                StatusPill(
                                    text = stringResource(R.string.apps_active_counter, uiState.activeCount),
                                    tint = counterColor,
                                    containerColor = counterColor.copy(alpha = 0.16f),
                                    modifier = Modifier.testTag("active_apps_counter")
                                )
                            }

                            if (isWide) {
                                LazyVerticalGrid(
                                    columns = GridCells.Fixed(2),
                                    contentPadding = PaddingValues(
                                        start = 16.dp,
                                        end = 16.dp,
                                        bottom = 96.dp
                                    ),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    items(uiState.apps, key = { it.id }) { app ->
                                        IpaAppCard(
                                            app = app,
                                            isBusy = uiState.busyAppId == app.id,
                                            installedDeviceNames = uiState.installedDevicesByBundle[app.bundleId].orEmpty(),
                                            onToggleActive = { onToggleActive(app.id, it) },
                                            onEdit = { onEdit(app.id) },
                                            onSign = { onSign(app.id) },
                                            onInstall = { onInstall(app.id) },
                                            onRefresh = { onRefresh(app.id) },
                                            onDeleteRequest = { pendingDeleteApp = app }
                                        )
                                    }
                                }
                            } else {
                                LazyColumn(
                                    contentPadding = PaddingValues(
                                        start = 16.dp,
                                        end = 16.dp,
                                        bottom = 96.dp
                                    ),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    items(uiState.apps, key = { it.id }) { app ->
                                        IpaAppCard(
                                            app = app,
                                            isBusy = uiState.busyAppId == app.id,
                                            installedDeviceNames = uiState.installedDevicesByBundle[app.bundleId].orEmpty(),
                                            onToggleActive = { onToggleActive(app.id, it) },
                                            onEdit = { onEdit(app.id) },
                                            onSign = { onSign(app.id) },
                                            onInstall = { onInstall(app.id) },
                                            onRefresh = { onRefresh(app.id) },
                                            onDeleteRequest = { pendingDeleteApp = app }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun IpaAppCard(
    app: IpaApp,
    isBusy: Boolean,
    installedDeviceNames: List<String>,
    onToggleActive: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onSign: () -> Unit,
    onInstall: () -> Unit,
    onRefresh: () -> Unit,
    onDeleteRequest: () -> Unit
) {
    val ext = LocalSideKickColors.current
    var menuExpanded by remember { mutableStateOf(false) }
    // M11: detail dialog for the real per-device "installed" state.
    var showInstalledDevices by remember { mutableStateOf(false) }

    val (badgeText, badgeColor) = when (app.status) {
        AppStatus.UNSIGNED -> stringResource(R.string.apps_status_unsigned) to MaterialTheme.colorScheme.onSurfaceVariant
        AppStatus.SIGNED -> stringResource(R.string.apps_status_signed) to MaterialTheme.colorScheme.primary
        AppStatus.INSTALLED -> stringResource(R.string.apps_status_installed) to ext.success
        AppStatus.EXPIRING -> {
            val days = app.daysRemaining ?: 0
            val text = when {
                days > 1 -> stringResource(R.string.apps_status_expiring_days, days)
                days == 1 -> stringResource(R.string.apps_status_expiring_one_day)
                else -> stringResource(R.string.apps_status_expiring_hours, app.hoursRemaining ?: 12)
            }
            val color = if (days >= 1) ext.warning else ext.danger
            text to color
        }
    }

    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(
            width = 1.dp,
            color = if (app.isActive) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
            else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("app_card_${app.id}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AppIconAvatar(
                    displayName = app.displayName,
                    iconUri = app.iconUri,
                    accentIndex = app.iconAccentIndex,
                    size = 52.dp
                )

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = app.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = app.bundleId,
                        style = MonoCodeStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${stringResource(R.string.apps_version_format, app.version, app.buildNumber)} • ${stringResource(R.string.apps_size_mb, app.sizeMb)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    // M11: real "installed on N devices" state, tap for detail.
                    if (installedDeviceNames.isNotEmpty()) {
                        TextButton(
                            onClick = { showInstalledDevices = true },
                            contentPadding = PaddingValues(0.dp),
                            modifier = Modifier.testTag("app_installed_on_${app.id}")
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.apps_installed_on_n,
                                    installedDeviceNames.size
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = ext.success
                            )
                        }
                    }
                }

                ExpiryProgressRing(
                    daysRemaining = app.daysRemaining,
                    hoursRemaining = app.hoursRemaining,
                    status = app.status
                )

                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("app_menu_button_${app.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.MoreVert,
                            contentDescription = stringResource(R.string.cd_app_menu, app.displayName)
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.apps_action_edit)) },
                            leadingIcon = { Icon(Icons.Filled.Edit, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onEdit()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.apps_action_sign)) },
                            leadingIcon = { Icon(Icons.Filled.Verified, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onSign()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.apps_action_install)) },
                            leadingIcon = { Icon(Icons.Filled.Download, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onInstall()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.apps_action_refresh)) },
                            leadingIcon = { Icon(Icons.Filled.Refresh, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onRefresh()
                            }
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.apps_action_delete),
                                    color = MaterialTheme.colorScheme.error
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onDeleteRequest()
                            }
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StatusPill(
                        text = badgeText,
                        tint = badgeColor,
                        containerColor = badgeColor.copy(alpha = 0.16f)
                    )
                    if (isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.apps_active_switch_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Switch(
                        checked = app.isActive,
                        onCheckedChange = onToggleActive,
                        modifier = Modifier.testTag("app_active_switch_${app.id}")
                    )
                }
            }
        }
    }

    // M11: detail of the devices really having this app installed.
    if (showInstalledDevices) {
        AlertDialog(
            onDismissRequest = { showInstalledDevices = false },
            title = { Text(stringResource(R.string.apps_installed_devices_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    installedDeviceNames.forEach { name ->
                        Text(
                            text = "• $name",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { showInstalledDevices = false },
                    modifier = Modifier.testTag("close_installed_devices_button")
                ) {
                    Text(stringResource(R.string.action_close))
                }
            }
        )
    }
}

@Composable
private fun AppsEmptyState() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.size(72.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.Apps,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(36.dp)
                    )
                }
            }
            Text(
                text = stringResource(R.string.apps_empty_title),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(R.string.apps_empty_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun AppLibrarySuccessPreview() {
    SideKickTheme {
        AppLibraryScreen(
            uiState = AppsUiState.Success(
                activeCount = 2,
                apps = listOf(
                    IpaApp(
                        id = "1",
                        displayName = "Delta Emulator",
                        bundleId = "com.rileytestut.Delta.SK881",
                        originalBundleId = "com.rileytestut.Delta",
                        version = "1.6.1",
                        buildNumber = "142",
                        sizeMb = 48.4f,
                        status = AppStatus.INSTALLED,
                        isActive = true,
                        daysRemaining = 6,
                        hoursRemaining = 148
                    ),
                    IpaApp(
                        id = "2",
                        displayName = "uYouPlus",
                        bundleId = "com.google.ios.youtube.SK881",
                        originalBundleId = "com.google.ios.youtube",
                        version = "19.22.3",
                        buildNumber = "19223",
                        sizeMb = 142.8f,
                        status = AppStatus.EXPIRING,
                        isActive = true,
                        daysRemaining = 2,
                        hoursRemaining = 44,
                        iconAccentIndex = 1
                    ),
                    IpaApp(
                        id = "3",
                        displayName = "UTM SE",
                        bundleId = "com.utmapp.UTM-SE",
                        originalBundleId = "com.utmapp.UTM-SE",
                        version = "4.5.3",
                        buildNumber = "98",
                        sizeMb = 218.5f,
                        status = AppStatus.EXPIRING,
                        isActive = false,
                        daysRemaining = 0,
                        hoursRemaining = 14,
                        iconAccentIndex = 2
                    )
                )
            ),
            onImportIpa = {},
            onToggleActive = { _, _ -> },
            onEdit = {},
            onSign = {},
            onInstall = {},
            onRefresh = {},
            onDelete = {},
            onRetry = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun AppLibraryEmptyPreview() {
    SideKickTheme {
        AppLibraryScreen(
            uiState = AppsUiState.Empty,
            onImportIpa = {},
            onToggleActive = { _, _ -> },
            onEdit = {},
            onSign = {},
            onInstall = {},
            onRefresh = {},
            onDelete = {},
            onRetry = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun AppLibraryLoadingPreview() {
    SideKickTheme {
        AppLibraryScreen(
            uiState = AppsUiState.Loading,
            onImportIpa = {},
            onToggleActive = { _, _ -> },
            onEdit = {},
            onSign = {},
            onInstall = {},
            onRefresh = {},
            onDelete = {},
            onRetry = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun AppLibraryErrorPreview() {
    SideKickTheme {
        AppLibraryScreen(
            uiState = AppsUiState.Error("Impossibile leggere la libreria locale."),
            onImportIpa = {},
            onToggleActive = { _, _ -> },
            onEdit = {},
            onSign = {},
            onInstall = {},
            onRefresh = {},
            onDelete = {},
            onRetry = {}
        )
    }
}
