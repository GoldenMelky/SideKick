package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.TabletMac
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Token
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.AppStatus
import com.example.core.ConnectionType
import com.example.core.Device
import com.example.core.InstallStage
import com.example.core.InstallStep
import com.example.core.IpaApp
import com.example.core.StepState
import com.example.ui.components.AppIconAvatar
import com.example.ui.components.SideKickErrorState
import com.example.ui.components.SideKickLoadingState
import com.example.ui.theme.LocalSideKickColors
import com.example.ui.theme.MonoCodeStyle
import com.example.ui.theme.SideKickTheme
import com.example.viewmodel.InstallUiState
import com.example.viewmodel.InstallViewModel
import com.example.viewmodel.defaultInstallSteps

@Composable
fun InstallaRoute(
    viewModel: InstallViewModel,
    onShowSnackbar: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val logsCopiedMsg = stringResource(R.string.install_logs_copied)

    val ipaPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importAndSelectIpa(uri)
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { msg ->
            onShowSnackbar(msg)
        }
    }

    InstallaScreen(
        uiState = uiState,
        onSelectApp = viewModel::selectApp,
        onImportNewIpa = { ipaPicker.launch(arrayOf("*/*")) },
        onSelectDevice = viewModel::selectDevice,
        onSignOnlyChange = viewModel::setSignOnly,
        onKeepDataChange = viewModel::setKeepExistingData,
        onStartInstall = viewModel::startInstall,
        onToggleConsole = viewModel::toggleConsoleExpanded,
        onCopyLogs = { logsText ->
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("SideKick Logs", logsText))
            onShowSnackbar(logsCopiedMsg)
        },
        onShareLogs = { logsText ->
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, logsText)
            }
            context.startActivity(Intent.createChooser(intent, null))
        },
        modifier = modifier
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InstallaScreen(
    uiState: InstallUiState,
    onSelectApp: (String) -> Unit,
    onImportNewIpa: () -> Unit,
    onSelectDevice: (String) -> Unit,
    onSignOnlyChange: (Boolean) -> Unit,
    onKeepDataChange: (Boolean) -> Unit,
    onStartInstall: () -> Unit,
    onToggleConsole: () -> Unit,
    onCopyLogs: (String) -> Unit,
    onShareLogs: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (uiState.isLoading) {
        SideKickLoadingState(modifier = modifier)
        return
    }

    var showAppPickerSheet by remember { mutableStateOf(false) }
    var showDevicePickerSheet by remember { mutableStateOf(false) }

    if (showAppPickerSheet) {
        ModalBottomSheet(onDismissRequest = { showAppPickerSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.install_pick_app_sheet_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
                if (uiState.availableApps.isEmpty()) {
                    Text(
                        text = stringResource(R.string.apps_empty_title),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp)
                    )
                } else {
                    uiState.availableApps.forEach { app ->
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = if (app.id == uiState.selectedApp?.id) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainer
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .clip(MaterialTheme.shapes.medium)
                                .clickable {
                                    onSelectApp(app.id)
                                    showAppPickerSheet = false
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                AppIconAvatar(
                                    displayName = app.displayName,
                                    iconUri = app.iconUri,
                                    accentIndex = app.iconAccentIndex,
                                    size = 42.dp
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(app.displayName, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        app.bundleId,
                                        style = MonoCodeStyle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    if (showDevicePickerSheet) {
        ModalBottomSheet(onDismissRequest = { showDevicePickerSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.install_pick_device_sheet_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
                if (uiState.availableDevices.isEmpty()) {
                    Text(
                        text = stringResource(R.string.install_selector_device_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp)
                    )
                } else {
                    uiState.availableDevices.forEach { device ->
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = if (device.id == uiState.selectedDevice?.id) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainer
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .clip(MaterialTheme.shapes.medium)
                                .clickable {
                                    onSelectDevice(device.id)
                                    showDevicePickerSheet = false
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = if (device.connectionType == ConnectionType.USB) {
                                        Icons.Filled.Usb
                                    } else {
                                        Icons.Filled.Wifi
                                    },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(device.name, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        "${device.iosVersion} • ${device.lastAddress}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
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
                Text(
                    text = stringResource(R.string.install_screen_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            item {
                WeeklyLimitsBanner(
                    remaining = uiState.weeklyAppIdsRemaining,
                    max = uiState.weeklyAppIdsMax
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
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            SelectorsAndOptionsBlock(
                                uiState = uiState,
                                onOpenAppSheet = { showAppPickerSheet = true },
                                onImportNewIpa = onImportNewIpa,
                                onOpenDeviceSheet = { showDevicePickerSheet = true },
                                onSignOnlyChange = onSignOnlyChange,
                                onKeepDataChange = onKeepDataChange,
                                onStartInstall = onStartInstall
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            PipelineStepperCard(steps = uiState.steps)
                            LogConsoleCard(
                                logs = uiState.logs,
                                expanded = uiState.isConsoleExpanded,
                                onToggle = onToggleConsole,
                                onCopy = { onCopyLogs(uiState.logs.joinToString("\n")) },
                                onShare = { onShareLogs(uiState.logs.joinToString("\n")) }
                            )
                        }
                    }
                }
            } else {
                item {
                    SelectorsAndOptionsBlock(
                        uiState = uiState,
                        onOpenAppSheet = { showAppPickerSheet = true },
                        onImportNewIpa = onImportNewIpa,
                        onOpenDeviceSheet = { showDevicePickerSheet = true },
                        onSignOnlyChange = onSignOnlyChange,
                        onKeepDataChange = onKeepDataChange,
                        onStartInstall = onStartInstall
                    )
                }
                item {
                    PipelineStepperCard(steps = uiState.steps)
                }
                item {
                    LogConsoleCard(
                        logs = uiState.logs,
                        expanded = uiState.isConsoleExpanded,
                        onToggle = onToggleConsole,
                        onCopy = { onCopyLogs(uiState.logs.joinToString("\n")) },
                        onShare = { onShareLogs(uiState.logs.joinToString("\n")) }
                    )
                }
            }
        }
    }
}

@Composable
private fun WeeklyLimitsBanner(remaining: Int, max: Int) {
    val ext = LocalSideKickColors.current
    val tint = if (remaining <= 2) ext.warning else MaterialTheme.colorScheme.primary
    Surface(
        shape = MaterialTheme.shapes.small,
        color = tint.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("weekly_appid_banner")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Token,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = stringResource(R.string.install_weekly_banner, remaining, max),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun SelectorsAndOptionsBlock(
    uiState: InstallUiState,
    onOpenAppSheet: () -> Unit,
    onImportNewIpa: () -> Unit,
    onOpenDeviceSheet: () -> Unit,
    onSignOnlyChange: (Boolean) -> Unit,
    onKeepDataChange: (Boolean) -> Unit,
    onStartInstall: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // App Selector Card
        Card(
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .clickable(enabled = !uiState.isInstalling, onClick = onOpenAppSheet)
                .testTag("install_app_selector_card")
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.install_selector_app_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(
                        onClick = onImportNewIpa,
                        enabled = !uiState.isInstalling,
                        modifier = Modifier.testTag("install_import_new_button")
                    ) {
                        Icon(Icons.Filled.FileOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.install_selector_import_new))
                    }
                }
                val app = uiState.selectedApp
                if (app != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        AppIconAvatar(
                            displayName = app.displayName,
                            iconUri = app.iconUri,
                            accentIndex = app.iconAccentIndex,
                            size = 44.dp
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(app.displayName, style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = "${app.bundleId} • v${app.version}",
                                style = MonoCodeStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Filled.Apps, contentDescription = null)
                        Text(
                            text = stringResource(R.string.install_selector_app_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // Target Device Selector Card
        Card(
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .clickable(
                    enabled = !uiState.isInstalling && !uiState.signOnlyExport,
                    onClick = onOpenDeviceSheet
                )
                .testTag("install_device_selector_card")
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.install_selector_device_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val device = uiState.selectedDevice
                if (device != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                            modifier = Modifier.size(42.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Filled.TabletMac,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(device.name, style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = "${device.iosVersion} • ${device.connectionType.name} • ${device.lastAddress}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    Text(
                        text = stringResource(R.string.install_selector_device_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Options Card
        Card(
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.install_options_title),
                    style = MaterialTheme.typography.titleSmall
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.install_option_sign_only),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = uiState.signOnlyExport,
                        onCheckedChange = onSignOnlyChange,
                        enabled = !uiState.isInstalling,
                        modifier = Modifier.testTag("install_sign_only_switch")
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.install_option_keep_data),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = uiState.keepExistingData,
                        onCheckedChange = onKeepDataChange,
                        enabled = !uiState.isInstalling && !uiState.signOnlyExport,
                        modifier = Modifier.testTag("install_keep_data_switch")
                    )
                }
            }
        }

        // Primary Action Button
        Button(
            onClick = onStartInstall,
            enabled = !uiState.isInstalling && uiState.selectedApp != null,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .minimumInteractiveComponentSize()
                .testTag("install_primary_button")
        ) {
            if (uiState.isInstalling) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(stringResource(R.string.install_btn_running))
            } else {
                Icon(Icons.Filled.PlayArrow, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(
                        if (uiState.signOnlyExport) R.string.install_btn_sign_only
                        else R.string.install_btn_start
                    ),
                    style = MaterialTheme.typography.titleMedium
                )
            }
        }
    }
}

@Composable
private fun PipelineStepperCard(steps: List<InstallStep>) {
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
                text = stringResource(R.string.install_stepper_title),
                style = MaterialTheme.typography.titleMedium
            )
            steps.forEachIndexed { index, step ->
                val stageTitle = when (step.stage) {
                    InstallStage.APPLE_LOGIN -> stringResource(R.string.install_stage_login)
                    InstallStage.CERTIFICATE -> stringResource(R.string.install_stage_cert)
                    InstallStage.APP_ID -> stringResource(R.string.install_stage_appid)
                    InstallStage.PROVISIONING -> stringResource(R.string.install_stage_prov)
                    InstallStage.SIGNING -> stringResource(R.string.install_stage_sign)
                    InstallStage.UPLOAD -> stringResource(R.string.install_stage_upload)
                    InstallStage.INSTALLATION -> stringResource(R.string.install_stage_install)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier.size(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        when (step.state) {
                            StepState.PENDING -> Icon(
                                imageVector = Icons.Filled.RadioButtonUnchecked,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.size(20.dp)
                            )
                            StepState.RUNNING -> CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.5.dp,
                                color = ext.info
                            )
                            StepState.DONE -> Icon(
                                imageVector = Icons.Filled.CheckCircle,
                                contentDescription = null,
                                tint = ext.success,
                                modifier = Modifier.size(22.dp)
                            )
                            StepState.ERROR -> Icon(
                                imageVector = Icons.Filled.Error,
                                contentDescription = null,
                                tint = ext.danger,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stageTitle,
                            style = MaterialTheme.typography.titleSmall,
                            color = when (step.state) {
                                StepState.PENDING -> MaterialTheme.colorScheme.onSurfaceVariant
                                StepState.RUNNING -> ext.info
                                StepState.DONE -> MaterialTheme.colorScheme.onSurface
                                StepState.ERROR -> ext.danger
                            }
                        )
                        Text(
                            text = step.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (step.state == StepState.ERROR) {
                                ext.danger
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        // M7: stages that report a percentage show a real
                        // Material 3 progress bar instead of relying on the
                        // spinner alone. progress == 0 (unknown) keeps the
                        // spinner-only look above.
                        if (step.state == StepState.RUNNING && step.progress > 0.001f) {
                            Spacer(Modifier.height(4.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                LinearProgressIndicator(
                                    progress = { step.progress.coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(6.dp),
                                    strokeCap = StrokeCap.Round,
                                    color = ext.info,
                                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                                )
                                Text(
                                    text = "${(step.progress.coerceIn(0f, 1f) * 100).toInt()}%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ext.info
                                )
                            }
                        }
                    }
                }
                if (index < steps.lastIndex) {
                    Box(
                        modifier = Modifier
                            .padding(start = 11.dp)
                            .width(2.dp)
                            .height(10.dp)
                            .background(
                                if (step.state == StepState.DONE) ext.success.copy(alpha = 0.5f)
                                else MaterialTheme.colorScheme.outlineVariant
                            )
                    )
                }
            }
        }
    }
}

@Composable
private fun LogConsoleCard(
    logs: List<String>,
    expanded: Boolean,
    onToggle: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit
) {
    val ext = LocalSideKickColors.current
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
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .testTag("toggle_log_console"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Terminal,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.install_console_title),
                        style = MaterialTheme.typography.titleSmall
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (logs.isNotEmpty()) {
                        IconButton(
                            onClick = onCopy,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("copy_logs_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ContentCopy,
                                contentDescription = stringResource(R.string.action_copy),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(
                            onClick = onShare,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("share_logs_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Share,
                                contentDescription = stringResource(R.string.action_share),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    Icon(
                        imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = null
                    )
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(),
                exit = shrinkVertically()
            ) {
                Surface(
                    color = ext.consoleSurface,
                    shape = MaterialTheme.shapes.small,
                    border = BorderStroke(1.dp, ext.consoleBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (logs.isEmpty()) {
                            Text(
                                text = stringResource(R.string.install_console_empty),
                                style = MonoCodeStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            logs.forEach { line ->
                                Text(
                                    text = line,
                                    style = MonoCodeStyle,
                                    color = when {
                                        line.startsWith("[ERR]") -> ext.danger
                                        line.startsWith("[INST]") || line.startsWith("[OUT]") -> ext.success
                                        else -> MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun InstallaSuccessPreview() {
    SideKickTheme {
        val sampleApp = IpaApp(
            id = "1",
            displayName = "Delta Emulator",
            bundleId = "com.rileytestut.Delta.SK881",
            originalBundleId = "com.rileytestut.Delta",
            version = "1.6.1",
            buildNumber = "142",
            sizeMb = 48.4f,
            status = AppStatus.INSTALLED,
            isActive = true,
            daysRemaining = 6
        )
        val sampleDevice = Device(
            id = "d1",
            name = "iPad Air di Marco",
            model = "iPad Air M2",
            iosVersion = "iPadOS 18.2",
            udid = "00008112",
            totalStorageGb = 256f,
            usedStorageGb = 120f,
            connectionType = ConnectionType.USB,
            isConnected = true,
            isPaired = true,
            usbPermissionGranted = true,
            developerModeEnabled = true,
            isOnline = true,
            lastSeenText = "Ora",
            lastAddress = "USB-C OTG",
            autoRefreshEnabled = true
        )
        InstallaScreen(
            uiState = InstallUiState(
                availableApps = listOf(sampleApp),
                availableDevices = listOf(sampleDevice),
                selectedApp = sampleApp,
                selectedDevice = sampleDevice,
                steps = defaultInstallSteps().mapIndexed { idx, s ->
                    when {
                        idx < 4 -> s.copy(state = StepState.DONE, message = "Completato")
                        idx == 4 -> s.copy(state = StepState.RUNNING, message = "Firma binari Mach-O...")
                        else -> s
                    }
                },
                logs = listOf("[AUTH] Token GSA valido", "[SIGN] Firma SHA-256 in corso..."),
                isConsoleExpanded = true
            ),
            onSelectApp = {},
            onImportNewIpa = {},
            onSelectDevice = {},
            onSignOnlyChange = {},
            onKeepDataChange = {},
            onStartInstall = {},
            onToggleConsole = {},
            onCopyLogs = {},
            onShareLogs = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun InstallaEmptyPreview() {
    SideKickTheme {
        InstallaScreen(
            uiState = InstallUiState(),
            onSelectApp = {},
            onImportNewIpa = {},
            onSelectDevice = {},
            onSignOnlyChange = {},
            onKeepDataChange = {},
            onStartInstall = {},
            onToggleConsole = {},
            onCopyLogs = {},
            onShareLogs = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun InstallaLoadingPreview() {
    SideKickTheme {
        InstallaScreen(
            uiState = InstallUiState(isLoading = true),
            onSelectApp = {},
            onImportNewIpa = {},
            onSelectDevice = {},
            onSignOnlyChange = {},
            onKeepDataChange = {},
            onStartInstall = {},
            onToggleConsole = {},
            onCopyLogs = {},
            onShareLogs = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun InstallaErrorPreview() {
    SideKickTheme {
        SideKickErrorState(
            message = "Connessione con il dispositivo interrotta durante il trasferimento.",
            onRetry = {}
        )
    }
}
