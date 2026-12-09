package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeveloperMode
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.TabletMac
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.ConnectionType
import com.example.core.Device
import com.example.core.InstalledApp
import com.example.ui.components.SideKickErrorState
import com.example.ui.components.SideKickLoadingState
import com.example.ui.components.StatusPill
import com.example.ui.theme.LocalSideKickColors
import com.example.ui.theme.MonoCodeStyle
import com.example.ui.theme.SideKickTheme
import com.example.viewmodel.DeviceUiState
import com.example.viewmodel.DeviceViewModel
import com.example.viewmodel.InstalledAppsUiState

@Composable
fun DispositivoRoute(
    viewModel: DeviceViewModel,
    onShowSnackbar: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val appsState by viewModel.appsState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val udidCopiedMsg = stringResource(R.string.device_udid_copied)

    LaunchedEffect(viewModel) {
        viewModel.events.collect { msg ->
            onShowSnackbar(msg)
        }
    }

    DispositivoScreen(
        uiState = uiState,
        appsState = appsState,
        onCopyUdid = { udid ->
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("UDID", udid))
            onShowSnackbar(udidCopiedMsg)
        },
        onPairDevice = viewModel::pairDevice,
        onDisconnectDevice = viewModel::disconnectDevice,
        onToggleDetails = viewModel::toggleDetailsExpanded,
        onMarkDevModeEnabled = viewModel::markDeveloperModeEnabled,
        onReloadApps = viewModel::loadInstalledApps,
        onSetShowSystemApps = viewModel::setShowSystemApps,
        onToggleAppSelection = viewModel::toggleAppSelection,
        onUninstallSelected = viewModel::uninstallSelectedApps,
        onSimulateConnect = { viewModel.simulateConnect(paired = true, devMode = true) },
        onSimulateUnpaired = { viewModel.simulateConnect(paired = false, devMode = false) },
        onSimulateError = viewModel::simulateError,
        onRetryError = viewModel::clearErrorAndRetry,
        modifier = modifier
    )
}

@Composable
fun DispositivoScreen(
    uiState: DeviceUiState,
    // M8: installed-apps section (defaults keep the existing previews valid).
    appsState: InstalledAppsUiState = InstalledAppsUiState(),
    onReloadApps: (String) -> Unit = {},
    onSetShowSystemApps: (String, Boolean) -> Unit = { _, _ -> },
    onToggleAppSelection: (String) -> Unit = {},
    onUninstallSelected: (String) -> Unit = {},
    onCopyUdid: (String) -> Unit,
    onPairDevice: (String) -> Unit,
    onDisconnectDevice: (String) -> Unit,
    onToggleDetails: () -> Unit,
    onMarkDevModeEnabled: (String) -> Unit,
    onSimulateConnect: () -> Unit,
    onSimulateUnpaired: () -> Unit,
    onSimulateError: () -> Unit,
    onRetryError: () -> Unit,
    modifier: Modifier = Modifier
) {
    when (uiState) {
        is DeviceUiState.Loading -> SideKickLoadingState(modifier = modifier)
        is DeviceUiState.Error -> SideKickErrorState(
            message = uiState.message,
            onRetry = onRetryError,
            modifier = modifier
        )
        is DeviceUiState.Empty -> DispositivoEmptyContent(
            onSimulateConnect = onSimulateConnect,
            onSimulateUnpaired = onSimulateUnpaired,
            onSimulateError = onSimulateError,
            modifier = modifier
        )
        is DeviceUiState.Connected -> DispositivoConnectedContent(
            state = uiState,
            appsState = appsState,
            onCopyUdid = onCopyUdid,
            onPairDevice = onPairDevice,
            onDisconnectDevice = onDisconnectDevice,
            onToggleDetails = onToggleDetails,
            onMarkDevModeEnabled = onMarkDevModeEnabled,
            onReloadApps = onReloadApps,
            onSetShowSystemApps = onSetShowSystemApps,
            onToggleAppSelection = onToggleAppSelection,
            onUninstallSelected = onUninstallSelected,
            modifier = modifier
        )
    }
}

@Composable
private fun DispositivoConnectedContent(
    state: DeviceUiState.Connected,
    appsState: InstalledAppsUiState,
    onCopyUdid: (String) -> Unit,
    onPairDevice: (String) -> Unit,
    onDisconnectDevice: (String) -> Unit,
    onToggleDetails: () -> Unit,
    onMarkDevModeEnabled: (String) -> Unit,
    onReloadApps: (String) -> Unit,
    onSetShowSystemApps: (String, Boolean) -> Unit,
    onToggleAppSelection: (String) -> Unit,
    onUninstallSelected: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val device = state.device
    val ext = LocalSideKickColors.current

    if (state.isPairingInProgress) {
        AlertDialog(
            onDismissRequest = {},
            icon = {
                CircularProgressIndicator(modifier = Modifier.size(36.dp))
            },
            title = { Text(text = stringResource(R.string.device_pairing_waiting_title)) },
            text = { Text(text = stringResource(R.string.device_pairing_waiting_desc)) },
            confirmButton = {}
        )
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isWide = maxWidth >= 720.dp

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Text(
                    text = stringResource(R.string.device_screen_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            if (isWide) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(
                            modifier = Modifier.weight(1.1f),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            ConnectedDeviceHeroCard(
                                device = device,
                                onCopyUdid = onCopyUdid
                            )
                            CollapsibleDeviceInfoCard(
                                device = device,
                                expanded = state.isDetailsExpanded,
                                onToggle = onToggleDetails,
                                onDisconnect = { onDisconnectDevice(device.id) }
                            )
                        }
                        Column(
                            modifier = Modifier.weight(0.9f),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            PrerequisitesChecklistCard(
                                device = device,
                                isPairing = state.isPairingInProgress,
                                onPair = { onPairDevice(device.id) },
                                onEnableDevMode = { onMarkDevModeEnabled(device.id) }
                            )
                        }
                    }
                }
            } else {
                item {
                    ConnectedDeviceHeroCard(
                        device = device,
                        onCopyUdid = onCopyUdid
                    )
                }
                item {
                    PrerequisitesChecklistCard(
                        device = device,
                        isPairing = state.isPairingInProgress,
                        onPair = { onPairDevice(device.id) },
                        onEnableDevMode = { onMarkDevModeEnabled(device.id) }
                    )
                }
                item {
                    CollapsibleDeviceInfoCard(
                        device = device,
                        expanded = state.isDetailsExpanded,
                        onToggle = onToggleDetails,
                        onDisconnect = { onDisconnectDevice(device.id) }
                    )
                }
            }

            // M8: full-width card, both layouts.
            item {
                InstalledAppsCard(
                    device = device,
                    appsState = appsState,
                    onReloadApps = onReloadApps,
                    onSetShowSystemApps = onSetShowSystemApps,
                    onToggleAppSelection = onToggleAppSelection,
                    onUninstallSelected = onUninstallSelected
                )
            }
        }
    }
}

@Composable
private fun ConnectedDeviceHeroCard(
    device: Device,
    onCopyUdid: (String) -> Unit
) {
    val ext = LocalSideKickColors.current
    // Bugfix: il core reale riporta storage 0/0 finché il dispositivo non è
    // abbinato; 0/0 = NaN fa crashare LinearProgressIndicator
    // (IllegalArgumentException: current must not be NaN).
    val storageRatio = if (device.totalStorageGb > 0f) {
        (device.usedStorageGb / device.totalStorageGb).coerceIn(0f, 1f)
    } else {
        0f
    }

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                            MaterialTheme.colorScheme.surfaceContainer
                        )
                    )
                )
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                    modifier = Modifier.size(56.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.TabletMac,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = device.name,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    // Sentinel values ("N/D") are never shown as data (SPEC):
                    // only the real parts of the subtitle are rendered.
                    Text(
                        text = listOf(device.model, device.iosVersion)
                            .filterNot(::isSentinelText)
                            .joinToString(" • "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val isUsb = device.connectionType == ConnectionType.USB
                StatusPill(
                    text = stringResource(
                        if (isUsb) R.string.device_connection_usb else R.string.device_connection_wifi
                    ),
                    tint = MaterialTheme.colorScheme.primary,
                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                    icon = if (isUsb) Icons.Filled.Usb else Icons.Filled.Wifi
                )
                StatusPill(
                    text = stringResource(
                        if (device.isPaired) R.string.device_paired_badge else R.string.device_unpaired_badge
                    ),
                    tint = if (device.isPaired) ext.success else ext.warning,
                    containerColor = (if (device.isPaired) ext.success else ext.warning).copy(alpha = 0.16f),
                    icon = if (device.isPaired) Icons.Filled.VerifiedUser else Icons.Filled.WarningAmber
                )
            }

            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .clip(MaterialTheme.shapes.small)
                    .clickable { onCopyUdid(device.udid) }
                    .testTag("copy_udid_card")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.device_udid_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = device.udid,
                            style = MonoCodeStyle,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Icon(
                        imageVector = Icons.Filled.ContentCopy,
                        contentDescription = stringResource(R.string.cd_copy_udid),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.device_storage_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(
                            R.string.device_storage_format,
                            device.usedStorageGb,
                            device.totalStorageGb
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                LinearProgressIndicator(
                    progress = { storageRatio },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(CircleShape),
                    color = if (storageRatio > 0.85f) ext.warning else MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                )
            }
        }
    }
}

@Composable
private fun PrerequisitesChecklistCard(
    device: Device,
    isPairing: Boolean,
    onPair: () -> Unit,
    onEnableDevMode: () -> Unit
) {
    val ext = LocalSideKickColors.current
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.device_checklist_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            ChecklistRow(
                label = stringResource(R.string.device_check_usb_permission),
                ok = device.usbPermissionGranted,
                okColor = ext.success,
                failColor = ext.danger
            )
            ChecklistRow(
                label = stringResource(R.string.device_check_paired),
                ok = device.isPaired,
                okColor = ext.success,
                failColor = ext.warning
            )
            ChecklistRow(
                label = stringResource(R.string.device_check_dev_mode),
                ok = device.developerModeEnabled,
                okColor = ext.success,
                failColor = ext.warning
            )

            if (!device.developerModeEnabled) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = ext.warning.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, ext.warning.copy(alpha = 0.45f))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.DeveloperMode,
                                contentDescription = null,
                                tint = ext.warning,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = stringResource(R.string.device_dev_mode_warning_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = ext.warning
                            )
                        }
                        Text(
                            text = stringResource(R.string.device_dev_mode_warning_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        TextButton(
                            onClick = onEnableDevMode,
                            modifier = Modifier
                                .align(Alignment.End)
                                .testTag("simulate_dev_mode_button")
                        ) {
                            Text(text = stringResource(R.string.device_dev_mode_simulate_enable))
                        }
                    }
                }
            }

            if (!device.isPaired) {
                Button(
                    onClick = onPair,
                    enabled = !isPairing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("pair_device_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.LockOpen,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = stringResource(R.string.device_btn_pair))
                }
            }
        }
    }
}

@Composable
private fun ChecklistRow(
    label: String,
    ok: Boolean,
    okColor: androidx.compose.ui.graphics.Color,
    failColor: androidx.compose.ui.graphics.Color
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = if (ok) Icons.Filled.CheckCircle else Icons.Filled.WarningAmber,
            contentDescription = null,
            tint = if (ok) okColor else failColor,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun CollapsibleDeviceInfoCard(
    device: Device,
    expanded: Boolean,
    onToggle: () -> Unit,
    onDisconnect: () -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag("toggle_device_info_card"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.device_info_collapsible_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = stringResource(R.string.cd_expand_info),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(),
                exit = shrinkVertically()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    // Sentinel values are never shown as data (SPEC): fields the
                    // core cannot report are hidden instead of showing "N/D"/-1%.
                    if (!isSentinelText(device.ecid)) {
                        InfoDetailRow(stringResource(R.string.device_info_ecid), device.ecid, mono = true)
                    }
                    if (!isSentinelText(device.serialNumber)) {
                        InfoDetailRow(stringResource(R.string.device_info_serial), device.serialNumber, mono = true)
                    }
                    if (!isSentinelText(device.architecture)) {
                        InfoDetailRow(stringResource(R.string.device_info_arch), device.architecture)
                    }
                    if (device.batteryPercent >= 0) {
                        InfoDetailRow(
                            stringResource(R.string.device_info_battery),
                            stringResource(R.string.device_info_battery_value, device.batteryPercent)
                        )
                    }
                    if (!isSentinelText(device.lastAddress)) {
                        InfoDetailRow(stringResource(R.string.device_info_address), device.lastAddress)
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                OutlinedButton(
                    onClick = onDisconnect,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("disconnect_device_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.LinkOff,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = stringResource(R.string.device_btn_disconnect))
                }
            }
        }
    }
}

/**
 * Sentinel detection (SPEC: sentinels must never be shown as data). The real
 * core reports "N/D" / empty strings / battery -1 for fields a device does
 * not expose; those fields are hidden rather than rendered as if they were
 * real values.
 */
/**
 * M8: "App installate" — elenco letto DAL dispositivo via installation_proxy
 * (mai una lista finta), con selezione multipla e disinstallazione confermata.
 *
 * Struttura: header (titolo + filtro app di sistema + aggiorna), corpo
 * (loading / errore / lista), barra disinstallazione. Stile Material 3 come
 * le altre card della schermata; il dialog di conferma elenca sempre le
 * conseguenze prima di agire.
 */
@Composable
private fun InstalledAppsCard(
    device: Device,
    appsState: InstalledAppsUiState,
    onReloadApps: (String) -> Unit,
    onSetShowSystemApps: (String, Boolean) -> Unit,
    onToggleAppSelection: (String) -> Unit,
    onUninstallSelected: (String) -> Unit
) {
    val ext = LocalSideKickColors.current
    var confirmUninstall by remember { mutableStateOf(false) }

    // Initial load when the card appears; the ViewModel guards re-entries.
    LaunchedEffect(device.id) {
        onReloadApps(device.id)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.device_apps_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = stringResource(R.string.device_apps_show_system),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Switch(
                    checked = appsState.showSystemApps,
                    onCheckedChange = { onSetShowSystemApps(device.id, it) }
                )
            }

            val error = appsState.lastError
            when {
                appsState.isLoading && appsState.apps.isEmpty() -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                error != null && appsState.apps.isEmpty() -> {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.danger
                    )
                    TextButton(onClick = { onReloadApps(device.id) }) {
                        Text(stringResource(R.string.action_retry))
                    }
                }

                appsState.apps.isEmpty() -> {
                    Text(
                        text = stringResource(R.string.device_apps_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                else -> {
                    appsState.apps.forEach { app ->
                        InstalledAppRow(
                            app = app,
                            selected = app.bundleId in appsState.selectedBundleIds,
                            enabled = !appsState.isUninstalling,
                            onToggle = { onToggleAppSelection(app.bundleId) }
                        )
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.device_apps_selected_count, appsState.selectedBundleIds.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FilledTonalButton(
                            enabled = appsState.selectedBundleIds.isNotEmpty() &&
                                !appsState.isUninstalling,
                            onClick = { confirmUninstall = true }
                        ) {
                            if (appsState.isUninstalling) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Text(stringResource(R.string.device_apps_uninstall))
                            }
                        }
                    }
                }
            }

            TextButton(
                onClick = { onReloadApps(device.id) },
                enabled = !appsState.isLoading && !appsState.isUninstalling
            ) {
                Text(stringResource(R.string.device_apps_refresh))
            }
        }
    }

    if (confirmUninstall) {
        val count = appsState.selectedBundleIds.size
        AlertDialog(
            onDismissRequest = {
                if (!appsState.isUninstalling) confirmUninstall = false
            },
            title = { Text(stringResource(R.string.device_apps_uninstall_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.device_apps_uninstall_confirm_body,
                        count,
                        device.name
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmUninstall = false
                    onUninstallSelected(device.id)
                }) {
                    Text(stringResource(R.string.device_apps_uninstall), color = ext.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmUninstall = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

/** Una riga della lista: checkbox di selezione + nome + bundle id + meta. */
@Composable
private fun InstalledAppRow(
    app: InstalledApp,
    selected: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = selected,
            enabled = enabled,
            onCheckedChange = { onToggle() }
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = app.displayName.ifBlank { app.bundleId },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = app.bundleId,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (app.version.isNotBlank()) {
            Text(
                text = app.version,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.width(8.dp))
        }
        if (app.applicationType.isNotBlank() && app.applicationType != "User") {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Text(
                    text = app.applicationType,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
    }
}

private fun isSentinelText(value: String): Boolean = value.isBlank() || value == "N/D"

@Composable
private fun InfoDetailRow(label: String, value: String, mono: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = if (mono) MonoCodeStyle else MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun DispositivoEmptyContent(
    onSimulateConnect: () -> Unit,
    onSimulateUnpaired: () -> Unit,
    onSimulateError: () -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Box(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.device_screen_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }
        }
        item {
            Column(
                modifier = Modifier.widthIn(max = 560.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.img_empty_device),
                    contentDescription = stringResource(R.string.cd_device_empty_illustration),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                        .clip(MaterialTheme.shapes.large),
                    contentScale = ContentScale.Crop
                )
                Text(
                    text = stringResource(R.string.device_empty_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.device_empty_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Card(
                    shape = MaterialTheme.shapes.medium,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OnboardingStepRow(
                            stringResource(R.string.device_empty_step_1_title),
                            stringResource(R.string.device_empty_step_1_desc)
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        OnboardingStepRow(
                            stringResource(R.string.device_empty_step_2_title),
                            stringResource(R.string.device_empty_step_2_desc)
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        OnboardingStepRow(
                            stringResource(R.string.device_empty_step_3_title),
                            stringResource(R.string.device_empty_step_3_desc)
                        )
                    }
                }

                Button(
                    onClick = onSimulateConnect,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("simulate_usb_connect_button")
                ) {
                    Icon(Icons.Filled.Usb, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = stringResource(R.string.device_btn_simulate_usb))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onSimulateUnpaired,
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .testTag("simulate_unpaired_button")
                    ) {
                        Text(
                            text = stringResource(R.string.device_btn_simulate_unpaired),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = onSimulateError,
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .testTag("simulate_usb_error_button")
                    ) {
                        Text(
                            text = stringResource(R.string.device_btn_simulate_error),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OnboardingStepRow(title: String, desc: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = desc,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun DispositivoConnectedPreview() {
    SideKickTheme {
        DispositivoScreen(
            uiState = DeviceUiState.Connected(
                device = Device(
                    id = "1",
                    name = "iPad Air di Marco",
                    model = "iPad Air M2",
                    iosVersion = "iPadOS 18.2",
                    udid = "00008112-001E28A40E8A401E",
                    totalStorageGb = 256f,
                    usedStorageGb = 148.4f,
                    connectionType = ConnectionType.USB,
                    isConnected = true,
                    isPaired = true,
                    usbPermissionGranted = true,
                    developerModeEnabled = false,
                    isOnline = true,
                    lastSeenText = "Ora",
                    lastAddress = "USB-C OTG",
                    autoRefreshEnabled = true
                ),
                isDetailsExpanded = true
            ),
            onCopyUdid = {},
            onPairDevice = {},
            onDisconnectDevice = {},
            onToggleDetails = {},
            onMarkDevModeEnabled = {},
            onSimulateConnect = {},
            onSimulateUnpaired = {},
            onSimulateError = {},
            onRetryError = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun DispositivoEmptyPreview() {
    SideKickTheme {
        DispositivoScreen(
            uiState = DeviceUiState.Empty,
            onCopyUdid = {},
            onPairDevice = {},
            onDisconnectDevice = {},
            onToggleDetails = {},
            onMarkDevModeEnabled = {},
            onSimulateConnect = {},
            onSimulateUnpaired = {},
            onSimulateError = {},
            onRetryError = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun DispositivoLoadingPreview() {
    SideKickTheme {
        DispositivoScreen(
            uiState = DeviceUiState.Loading,
            onCopyUdid = {},
            onPairDevice = {},
            onDisconnectDevice = {},
            onToggleDetails = {},
            onMarkDevModeEnabled = {},
            onSimulateConnect = {},
            onSimulateUnpaired = {},
            onSimulateError = {},
            onRetryError = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun DispositivoErrorPreview() {
    SideKickTheme {
        DispositivoScreen(
            uiState = DeviceUiState.Error("Errore connessione usbmuxd"),
            onCopyUdid = {},
            onPairDevice = {},
            onDisconnectDevice = {},
            onToggleDetails = {},
            onMarkDevModeEnabled = {},
            onSimulateConnect = {},
            onSimulateUnpaired = {},
            onSimulateError = {},
            onRetryError = {}
        )
    }
}
