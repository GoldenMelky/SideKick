package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.AppStatus
import com.example.core.IpaApp
import com.example.core.IpaEdits
import com.example.ui.components.AppIconAvatar
import com.example.ui.components.SideKickErrorState
import com.example.ui.theme.LocalSideKickColors
import com.example.ui.theme.MonoCodeStyle
import com.example.ui.theme.SideKickTheme
import com.example.viewmodel.AppsViewModel

@Composable
fun EditIpaRoute(
    appId: String,
    viewModel: AppsViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Long operations (the IPA rebuild for heavy packages) run on the
    // ViewModel: mirror the busy flag so the Save button can spin.
    val busyAppId by viewModel.busyAppId.collectAsState()

    // Do not let the user leave while a save is in flight: the success
    // callback navigates back on its own.
    BackHandler(enabled = busyAppId == null, onBack = onBack)

    val app = remember(appId) { viewModel.getAppById(appId) }
    if (app == null) {
        SideKickErrorState(
            message = stringResource(R.string.state_error_generic),
            onRetry = onBack,
            modifier = modifier
        )
        return
    }

    EditIpaScreen(
        app = app,
        isSaving = busyAppId == app.id,
        onBack = onBack,
        onRestoreOriginal = { done -> viewModel.restoreOriginalApp(app.id, done) },
        onSave = { edits ->
            viewModel.saveAppEdits(app.id, edits, onSaved = onBack)
        },
        modifier = modifier
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditIpaScreen(
    app: IpaApp,
    isSaving: Boolean = false,
    onBack: () -> Unit,
    onRestoreOriginal: ((IpaApp) -> Unit) -> Unit,
    onSave: (IpaEdits) -> Unit,
    modifier: Modifier = Modifier
) {
    var displayName by remember(app.id) { mutableStateOf(app.displayName) }
    var bundleId by remember(app.id) { mutableStateOf(app.bundleId) }
    var autoBundle by remember(app.id) { mutableStateOf(false) }
    var version by remember(app.id) { mutableStateOf(app.version) }
    var buildNumber by remember(app.id) { mutableStateOf(app.buildNumber) }
    var minIosVersion by remember(app.id) { mutableStateOf(app.minIosVersion) }
    var iconUri by remember(app.id) { mutableStateOf<Uri?>(app.iconUri) }
    var removeExtensions by remember(app.id) { mutableStateOf(app.removeExtensions) }
    var removeDeviceLimit by remember(app.id) { mutableStateOf(app.removeDeviceLimit) }
    var enableFileSharing by remember(app.id) { mutableStateOf(app.enableFileSharing) }
    var forceDebugMode by remember(app.id) { mutableStateOf(app.forceDebugMode) }
    var extraEntitlements by remember(app.id) { mutableStateOf(app.extraEntitlements) }

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            iconUri = uri
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.edit_ipa_title)) },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("edit_ipa_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val isWide = maxWidth >= 720.dp

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                item {
                    EditIconCard(
                        displayName = displayName,
                        iconUri = iconUri,
                        accentIndex = app.iconAccentIndex,
                        onPickImage = {
                            photoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        onResetIcon = { iconUri = null }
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
                                IdentityFormCard(
                                    displayName = displayName,
                                    onDisplayNameChange = { displayName = it },
                                    bundleId = bundleId,
                                    onBundleIdChange = { bundleId = it },
                                    autoBundle = autoBundle,
                                    onAutoBundleChange = { autoBundle = it },
                                    version = version,
                                    onVersionChange = { version = it },
                                    buildNumber = buildNumber,
                                    onBuildNumberChange = { buildNumber = it },
                                    minIosVersion = minIosVersion,
                                    onMinIosChange = { minIosVersion = it }
                                )
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                TweaksFormCard(
                                    removeExtensions = removeExtensions,
                                    onRemoveExtensions = { removeExtensions = it },
                                    removeDeviceLimit = removeDeviceLimit,
                                    onRemoveDeviceLimit = { removeDeviceLimit = it },
                                    enableFileSharing = enableFileSharing,
                                    onEnableFileSharing = { enableFileSharing = it },
                                    forceDebugMode = forceDebugMode,
                                    onForceDebugMode = { forceDebugMode = it },
                                    extraEntitlements = extraEntitlements,
                                    onExtraEntitlements = { extraEntitlements = it }
                                )
                            }
                        }
                    }
                } else {
                    item {
                        IdentityFormCard(
                            displayName = displayName,
                            onDisplayNameChange = { displayName = it },
                            bundleId = bundleId,
                            onBundleIdChange = { bundleId = it },
                            autoBundle = autoBundle,
                            onAutoBundleChange = { autoBundle = it },
                            version = version,
                            onVersionChange = { version = it },
                            buildNumber = buildNumber,
                            onBuildNumberChange = { buildNumber = it },
                            minIosVersion = minIosVersion,
                            onMinIosChange = { minIosVersion = it }
                        )
                    }
                    item {
                        TweaksFormCard(
                            removeExtensions = removeExtensions,
                            onRemoveExtensions = { removeExtensions = it },
                            removeDeviceLimit = removeDeviceLimit,
                            onRemoveDeviceLimit = { removeDeviceLimit = it },
                            enableFileSharing = enableFileSharing,
                            onEnableFileSharing = { enableFileSharing = it },
                            forceDebugMode = forceDebugMode,
                            onForceDebugMode = { forceDebugMode = it },
                            extraEntitlements = extraEntitlements,
                            onExtraEntitlements = { extraEntitlements = it }
                        )
                    }
                }

                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                onRestoreOriginal { restored ->
                                    displayName = restored.displayName
                                    bundleId = restored.originalBundleId
                                    autoBundle = false
                                    version = restored.version
                                    buildNumber = restored.buildNumber
                                    minIosVersion = restored.minIosVersion
                                    iconUri = null
                                    removeExtensions = restored.removeExtensions
                                    removeDeviceLimit = restored.removeDeviceLimit
                                    enableFileSharing = restored.enableFileSharing
                                    forceDebugMode = restored.forceDebugMode
                                    extraEntitlements = restored.extraEntitlements
                                }
                            },
                            enabled = !isSaving,
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("edit_ipa_restore_button")
                        ) {
                            Icon(Icons.Filled.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.edit_ipa_btn_restore))
                        }
                        Button(
                            onClick = {
                                onSave(
                                    IpaEdits(
                                        displayName = displayName,
                                        bundleId = bundleId,
                                        autoGenerateBundleId = autoBundle,
                                        version = version,
                                        buildNumber = buildNumber,
                                        iconUri = iconUri,
                                        minIosVersion = minIosVersion,
                                        removeExtensions = removeExtensions,
                                        removeDeviceLimit = removeDeviceLimit,
                                        enableFileSharing = enableFileSharing,
                                        forceDebugMode = forceDebugMode,
                                        extraEntitlements = extraEntitlements
                                    )
                                )
                            },
                            enabled = !isSaving,
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("edit_ipa_save_button")
                        ) {
                            if (isSaving) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.edit_ipa_btn_saving))
                            } else {
                                Icon(Icons.Filled.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.edit_ipa_btn_save))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EditIconCard(
    displayName: String,
    iconUri: Uri?,
    accentIndex: Int,
    onPickImage: () -> Unit,
    onResetIcon: () -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            AppIconAvatar(
                displayName = displayName,
                iconUri = iconUri,
                accentIndex = accentIndex,
                size = 68.dp
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.edit_ipa_icon_section),
                    style = MaterialTheme.typography.titleSmall
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onPickImage,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("edit_ipa_pick_icon_button")
                    ) {
                        Icon(Icons.Filled.Image, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.edit_ipa_pick_icon))
                    }
                    if (iconUri != null) {
                        TextButton(onClick = onResetIcon) {
                            Text(stringResource(R.string.edit_ipa_reset_icon))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun IdentityFormCard(
    displayName: String,
    onDisplayNameChange: (String) -> Unit,
    bundleId: String,
    onBundleIdChange: (String) -> Unit,
    autoBundle: Boolean,
    onAutoBundleChange: (Boolean) -> Unit,
    version: String,
    onVersionChange: (String) -> Unit,
    buildNumber: String,
    onBuildNumberChange: (String) -> Unit,
    minIosVersion: String,
    onMinIosChange: (String) -> Unit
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
                text = stringResource(R.string.edit_ipa_section_identity),
                style = MaterialTheme.typography.titleMedium
            )
            OutlinedTextField(
                value = displayName,
                onValueChange = onDisplayNameChange,
                label = { Text(stringResource(R.string.edit_ipa_display_name)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("edit_ipa_name_field")
            )
            OutlinedTextField(
                value = bundleId,
                onValueChange = onBundleIdChange,
                enabled = !autoBundle,
                label = { Text(stringResource(R.string.edit_ipa_bundle_id)) },
                textStyle = MonoCodeStyle,
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("edit_ipa_bundle_field")
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Checkbox(
                    checked = autoBundle,
                    onCheckedChange = onAutoBundleChange,
                    modifier = Modifier.testTag("edit_ipa_auto_bundle_checkbox")
                )
                Text(
                    text = stringResource(R.string.edit_ipa_auto_bundle),
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            Surface(
                shape = MaterialTheme.shapes.small,
                color = ext.warning.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, ext.warning.copy(alpha = 0.4f))
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Filled.WarningAmber,
                        contentDescription = null,
                        tint = ext.warning,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.edit_ipa_bundle_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = version,
                    onValueChange = onVersionChange,
                    label = { Text(stringResource(R.string.edit_ipa_version)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = buildNumber,
                    onValueChange = onBuildNumberChange,
                    label = { Text(stringResource(R.string.edit_ipa_build)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }
            OutlinedTextField(
                value = minIosVersion,
                onValueChange = onMinIosChange,
                label = { Text(stringResource(R.string.edit_ipa_min_ios)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun TweaksFormCard(
    removeExtensions: Boolean,
    onRemoveExtensions: (Boolean) -> Unit,
    removeDeviceLimit: Boolean,
    onRemoveDeviceLimit: (Boolean) -> Unit,
    enableFileSharing: Boolean,
    onEnableFileSharing: (Boolean) -> Unit,
    forceDebugMode: Boolean,
    onForceDebugMode: (Boolean) -> Unit,
    extraEntitlements: String,
    onExtraEntitlements: (String) -> Unit
) {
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
            Text(
                text = stringResource(R.string.edit_ipa_section_tweaks),
                style = MaterialTheme.typography.titleMedium
            )
            TweakSwitchRow(
                title = stringResource(R.string.edit_ipa_remove_extensions),
                subtitle = stringResource(R.string.edit_ipa_remove_extensions_desc),
                checked = removeExtensions,
                onCheckedChange = onRemoveExtensions
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            TweakSwitchRow(
                title = stringResource(R.string.edit_ipa_remove_device_limit),
                subtitle = stringResource(R.string.edit_ipa_remove_device_limit_desc),
                checked = removeDeviceLimit,
                onCheckedChange = onRemoveDeviceLimit
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            TweakSwitchRow(
                title = stringResource(R.string.edit_ipa_file_sharing),
                subtitle = stringResource(R.string.edit_ipa_file_sharing_desc),
                checked = enableFileSharing,
                onCheckedChange = onEnableFileSharing
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            TweakSwitchRow(
                title = stringResource(R.string.edit_ipa_force_debug),
                subtitle = stringResource(R.string.edit_ipa_force_debug_desc),
                checked = forceDebugMode,
                onCheckedChange = onForceDebugMode
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            OutlinedTextField(
                value = extraEntitlements,
                onValueChange = onExtraEntitlements,
                label = { Text(stringResource(R.string.edit_ipa_entitlements)) },
                placeholder = {
                    Text(
                        text = stringResource(R.string.edit_ipa_entitlements_hint),
                        style = MonoCodeStyle
                    )
                },
                textStyle = MonoCodeStyle,
                minLines = 3,
                maxLines = 6,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("edit_ipa_entitlements_field")
            )
        }
    }
}

@Composable
private fun TweakSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Preview(showBackground = true)
@Composable
private fun EditIpaPreview() {
    SideKickTheme {
        val sample = IpaApp(
            id = "app-delta",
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
        EditIpaScreen(
            app = sample,
            onBack = {},
            onRestoreOriginal = { done -> done(sample) },
            onSave = {}
        )
    }
}
