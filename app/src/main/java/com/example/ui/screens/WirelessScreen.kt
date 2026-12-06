package com.example.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.ConnectionType
import com.example.core.Device
import com.example.core.RenewalHistoryItem
import com.example.ui.components.SectionHeader
import com.example.ui.components.SideKickErrorState
import com.example.ui.components.SideKickLoadingState
import com.example.ui.theme.LocalSideKickColors
import com.example.ui.theme.MonoCodeStyle
import com.example.ui.theme.SideKickTheme
import com.example.viewmodel.RenewalFrequency
import com.example.viewmodel.WirelessUiState
import com.example.viewmodel.WirelessViewModel

@Composable
fun WirelessRoute(
    viewModel: WirelessViewModel,
    onShowSnackbar: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel) {
        viewModel.events.collect { msg ->
            onShowSnackbar(msg)
        }
    }

    WirelessScreen(
        uiState = uiState,
        onToggleDeviceAutoRefresh = viewModel::toggleDeviceAutoRefresh,
        onScanNetwork = viewModel::scanNetwork,
        onAddManualDevice = viewModel::addManualDevice,
        onToggleAutoRenewalGlobal = viewModel::setAutoRenewalGlobal,
        onSelectFrequency = viewModel::setFrequency,
        onDaysChange = viewModel::setRenewBeforeDays,
        onWifiOnlyChange = viewModel::setWifiOnly,
        onNotifyChange = viewModel::setNotifyOnResult,
        onRefreshNow = viewModel::refreshNow,
        modifier = modifier
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WirelessScreen(
    uiState: WirelessUiState,
    onToggleDeviceAutoRefresh: (String, Boolean) -> Unit,
    onScanNetwork: () -> Unit,
    onAddManualDevice: (String, String, () -> Unit) -> Unit,
    onToggleAutoRenewalGlobal: (Boolean) -> Unit,
    onSelectFrequency: (RenewalFrequency) -> Unit,
    onDaysChange: (Int) -> Unit,
    onWifiOnlyChange: (Boolean) -> Unit,
    onNotifyChange: (Boolean) -> Unit,
    onRefreshNow: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (uiState.isLoading) {
        SideKickLoadingState(modifier = modifier)
        return
    }
    if (uiState.errorMessage != null) {
        SideKickErrorState(
            message = uiState.errorMessage,
            onRetry = onScanNetwork,
            modifier = modifier
        )
        return
    }

    var showAddSheet by remember { mutableStateOf(false) }

    if (showAddSheet) {
        var deviceName by remember { mutableStateOf("") }
        var deviceIp by remember { mutableStateOf("") }
        var importedPairingName by remember { mutableStateOf<String?>(null) }

        val pairingPicker = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                importedPairingName = uri.lastPathSegment?.substringAfterLast('/') ?: "pairing.plist"
            }
        }

        ModalBottomSheet(onDismissRequest = { showAddSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = stringResource(R.string.wireless_add_sheet_title),
                    style = MaterialTheme.typography.titleLarge
                )
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.wireless_add_usb_notice),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                OutlinedTextField(
                    value = deviceName,
                    onValueChange = { deviceName = it },
                    label = { Text(stringResource(R.string.wireless_add_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = deviceIp,
                    onValueChange = { deviceIp = it },
                    label = { Text(stringResource(R.string.wireless_add_ip_label)) },
                    placeholder = { Text(stringResource(R.string.wireless_add_ip_hint)) },
                    textStyle = MonoCodeStyle,
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("wireless_manual_ip_field")
                )
                OutlinedButton(
                    onClick = { pairingPicker.launch(arrayOf("*/*")) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                ) {
                    Icon(Icons.Filled.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.wireless_add_import_pairing))
                }
                importedPairingName?.let { fileName ->
                    Text(
                        text = stringResource(R.string.wireless_add_pairing_imported, fileName),
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalSideKickColors.current.success
                    )
                }
                Button(
                    onClick = {
                        onAddManualDevice(deviceName, deviceIp) {
                            showAddSheet = false
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("wireless_save_manual_device_button")
                ) {
                    Text(stringResource(R.string.wireless_add_confirm))
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isWide = maxWidth >= 720.dp

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.wireless_screen_title),
                        style = MaterialTheme.typography.headlineMedium
                    )
                    OutlinedButton(
                        onClick = { showAddSheet = true },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("wireless_add_device_button")
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.wireless_btn_add_device))
                    }
                }
            }

            item {
                ScanNetworkButton(
                    isScanning = uiState.isScanning,
                    onScan = onScanNetwork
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
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            SavedDevicesSection(
                                devices = uiState.savedDevices,
                                onToggleAutoRefresh = onToggleDeviceAutoRefresh
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            AutoRenewalCard(
                                uiState = uiState,
                                onToggleGlobal = onToggleAutoRenewalGlobal,
                                onSelectFrequency = onSelectFrequency,
                                onDaysChange = onDaysChange,
                                onWifiOnlyChange = onWifiOnlyChange,
                                onNotifyChange = onNotifyChange,
                                onRefreshNow = onRefreshNow
                            )
                            RenewalHistoryCard(history = uiState.history)
                        }
                    }
                }
            } else {
                item {
                    SavedDevicesSection(
                        devices = uiState.savedDevices,
                        onToggleAutoRefresh = onToggleDeviceAutoRefresh
                    )
                }
                item {
                    AutoRenewalCard(
                        uiState = uiState,
                        onToggleGlobal = onToggleAutoRenewalGlobal,
                        onSelectFrequency = onSelectFrequency,
                        onDaysChange = onDaysChange,
                        onWifiOnlyChange = onWifiOnlyChange,
                        onNotifyChange = onNotifyChange,
                        onRefreshNow = onRefreshNow
                    )
                }
                item {
                    RenewalHistoryCard(history = uiState.history)
                }
            }
        }
    }
}

@Composable
private fun ScanNetworkButton(
    isScanning: Boolean,
    onScan: () -> Unit
) {
    val infiniteTransition = rememberInfiniteTransition(label = "scan_radar")
    val angle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1100, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "radar_rotation"
    )

    Button(
        onClick = onScan,
        enabled = !isScanning,
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .testTag("wireless_scan_button")
    ) {
        Icon(
            imageVector = Icons.Filled.Radar,
            contentDescription = null,
            modifier = Modifier
                .size(20.dp)
                .then(if (isScanning) Modifier.rotate(angle) else Modifier)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(
                if (isScanning) R.string.wireless_scanning else R.string.wireless_btn_scan
            )
        )
    }
}

@Composable
private fun SavedDevicesSection(
    devices: List<Device>,
    onToggleAutoRefresh: (String, Boolean) -> Unit
) {
    val ext = LocalSideKickColors.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionHeader(title = stringResource(R.string.wireless_devices_section))

        if (devices.isEmpty()) {
            Card(
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Text(
                    text = stringResource(R.string.wireless_empty_devices),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            devices.forEach { device ->
                Card(
                    shape = MaterialTheme.shapes.medium,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(if (device.isOnline) ext.success else ext.danger)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = device.name,
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = "${if (device.isOnline) stringResource(R.string.wireless_online) else stringResource(R.string.wireless_offline)} • ${stringResource(R.string.wireless_last_seen, device.lastSeenText)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = device.lastAddress,
                                    style = MonoCodeStyle,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Icon(
                                imageVector = Icons.Filled.Wifi,
                                contentDescription = null,
                                tint = if (device.isOnline) ext.success else MaterialTheme.colorScheme.outline
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.wireless_auto_refresh_toggle),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = device.autoRefreshEnabled,
                                onCheckedChange = { onToggleAutoRefresh(device.id, it) },
                                modifier = Modifier.testTag("wireless_device_autorefresh_${device.id}")
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AutoRenewalCard(
    uiState: WirelessUiState,
    onToggleGlobal: (Boolean) -> Unit,
    onSelectFrequency: (RenewalFrequency) -> Unit,
    onDaysChange: (Int) -> Unit,
    onWifiOnlyChange: (Boolean) -> Unit,
    onNotifyChange: (Boolean) -> Unit,
    onRefreshNow: () -> Unit
) {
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
            SectionHeader(title = stringResource(R.string.wireless_renewal_section))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.wireless_renewal_global_toggle),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = uiState.autoRenewalGlobal,
                    onCheckedChange = onToggleGlobal,
                    modifier = Modifier.testTag("wireless_global_renewal_switch")
                )
            }

            Column(
                modifier = Modifier.alpha(if (uiState.autoRenewalGlobal) 1f else 0.5f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.wireless_renewal_frequency),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val options = listOf(
                        RenewalFrequency.EVERY_6H to stringResource(R.string.wireless_freq_6h),
                        RenewalFrequency.EVERY_12H to stringResource(R.string.wireless_freq_12h),
                        RenewalFrequency.EVERY_24H to stringResource(R.string.wireless_freq_24h)
                    )
                    options.forEach { (freq, label) ->
                        FilterChip(
                            selected = uiState.renewalFrequency == freq,
                            onClick = { onSelectFrequency(freq) },
                            enabled = uiState.autoRenewalGlobal,
                            label = { Text(label) }
                        )
                    }
                }

                Column {
                    Text(
                        text = stringResource(R.string.wireless_renewal_days_slider, uiState.renewBeforeDays),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Slider(
                        value = uiState.renewBeforeDays.toFloat(),
                        onValueChange = { onDaysChange(it.toInt()) },
                        valueRange = 1f..6f,
                        steps = 4,
                        enabled = uiState.autoRenewalGlobal
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.wireless_renewal_wifi_only),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = uiState.wifiOnly,
                        onCheckedChange = onWifiOnlyChange,
                        enabled = uiState.autoRenewalGlobal
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.wireless_renewal_notify),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = uiState.notifyOnResult,
                        onCheckedChange = onNotifyChange,
                        enabled = uiState.autoRenewalGlobal
                    )
                }
            }

            Button(
                onClick = onRefreshNow,
                enabled = !uiState.isRefreshingNow,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("wireless_refresh_now_button")
            ) {
                if (uiState.isRefreshingNow) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.wireless_refreshing_now))
                } else {
                    Icon(Icons.Filled.Autorenew, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.wireless_btn_refresh_now))
                }
            }
        }
    }
}

@Composable
private fun RenewalHistoryCard(history: List<RenewalHistoryItem>) {
    val ext = LocalSideKickColors.current
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SectionHeader(title = stringResource(R.string.wireless_history_section))
            if (history.isEmpty()) {
                Text(
                    text = stringResource(R.string.wireless_history_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                history.forEachIndexed { index, item ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = if (item.success) Icons.Filled.CheckCircle else Icons.Filled.Error,
                            contentDescription = null,
                            tint = if (item.success) ext.success else ext.danger,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${item.appName} • ${item.deviceName}",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = item.timestamp,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                text = item.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (index < history.lastIndex) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun WirelessSuccessPreview() {
    SideKickTheme {
        WirelessScreen(
            uiState = WirelessUiState(
                savedDevices = listOf(
                    Device(
                        id = "1",
                        name = "iPhone 15 Pro",
                        model = "iPhone16,1",
                        iosVersion = "iOS 18.1.1",
                        udid = "00008130",
                        totalStorageGb = 256f,
                        usedStorageGb = 190f,
                        connectionType = ConnectionType.WIFI,
                        isConnected = false,
                        isPaired = true,
                        usbPermissionGranted = true,
                        developerModeEnabled = true,
                        isOnline = true,
                        lastSeenText = "3 min fa",
                        lastAddress = "192.168.1.42:62078",
                        autoRefreshEnabled = true
                    )
                ),
                history = listOf(
                    RenewalHistoryItem("1", "iPhone 15 Pro", "Delta", "Oggi, 09:14", true, "Firma rinnovata (7 giorni)")
                )
            ),
            onToggleDeviceAutoRefresh = { _, _ -> },
            onScanNetwork = {},
            onAddManualDevice = { _, _, _ -> },
            onToggleAutoRenewalGlobal = {},
            onSelectFrequency = {},
            onDaysChange = {},
            onWifiOnlyChange = {},
            onNotifyChange = {},
            onRefreshNow = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun WirelessEmptyPreview() {
    SideKickTheme {
        WirelessScreen(
            uiState = WirelessUiState(savedDevices = emptyList(), history = emptyList()),
            onToggleDeviceAutoRefresh = { _, _ -> },
            onScanNetwork = {},
            onAddManualDevice = { _, _, _ -> },
            onToggleAutoRenewalGlobal = {},
            onSelectFrequency = {},
            onDaysChange = {},
            onWifiOnlyChange = {},
            onNotifyChange = {},
            onRefreshNow = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun WirelessLoadingPreview() {
    SideKickTheme {
        WirelessScreen(
            uiState = WirelessUiState(isLoading = true),
            onToggleDeviceAutoRefresh = { _, _ -> },
            onScanNetwork = {},
            onAddManualDevice = { _, _, _ -> },
            onToggleAutoRenewalGlobal = {},
            onSelectFrequency = {},
            onDaysChange = {},
            onWifiOnlyChange = {},
            onNotifyChange = {},
            onRefreshNow = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun WirelessErrorPreview() {
    SideKickTheme {
        WirelessScreen(
            uiState = WirelessUiState(errorMessage = "Impossibile avviare il servizio Bonjour mDNS."),
            onToggleDeviceAutoRefresh = { _, _ -> },
            onScanNetwork = {},
            onAddManualDevice = { _, _, _ -> },
            onToggleAutoRenewalGlobal = {},
            onSelectFrequency = {},
            onDaysChange = {},
            onWifiOnlyChange = {},
            onNotifyChange = {},
            onRefreshNow = {}
        )
    }
}
