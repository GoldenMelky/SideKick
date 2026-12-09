package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.LockReset
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.AccountType
import com.example.core.ExportedIdentity
import com.example.core.AppleAccountSummary
import com.example.core.ImportedCertificate
import com.example.core.RemoteCertificate
import com.example.core.StoreSource
import com.example.core.AppleAccount
import com.example.core.LogLevel
import com.example.ui.components.SectionHeader
import com.example.ui.components.SideKickErrorState
import com.example.ui.components.SideKickLoadingState
import com.example.ui.components.StatusPill
import com.example.ui.theme.LocalSideKickColors
import com.example.ui.theme.MonoCodeStyle
import com.example.ui.theme.SideKickTheme
import com.example.viewmodel.AccountUiState
import java.text.DateFormat
import java.util.Date
import com.example.viewmodel.AccountViewModel
import com.example.viewmodel.AnisetteTestStatus

@Composable
fun AccountRoute(
    viewModel: AccountViewModel,
    onShowSnackbar: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val exportedMsg = stringResource(R.string.account_logs_exported)

    // M12c: certificate import. PKCS#12 files need a password dialog;
    // PEM/DER chains are imported directly (no password involved).
    var pendingCertUri by remember { mutableStateOf<Uri?>(null) }
    val certPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val ext = uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase()
            if (ext == "p12" || ext == "pfx") {
                pendingCertUri = uri
            } else {
                viewModel.importCertificate(uri, "")
            }
        }
    }
    // M15: export of the Apple signing identity as .p12 (SAF save).
    val exportedIdentity by viewModel.exportedIdentity.collectAsStateWithLifecycle()
    val p12Saver = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/x-pkcs12")
    ) { uri ->
        if (uri != null) viewModel.saveExportedP12(uri) else viewModel.dismissExport()
    }
    exportedIdentity?.let { identity ->
        ExportIdentityDialog(
            identity = identity,
            onCopyPassword = {
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(
                    ClipData.newPlainText("sidekick-p12-password", identity.password)
                )
                onShowSnackbar(context.getString(R.string.export_password_copied))
            },
            onSave = { p12Saver.launch("SideKick-" + identity.serialNumber + ".p12") },
            onDismiss = { viewModel.dismissExport() }
        )
    }

    pendingCertUri?.let { uri ->
        var password by remember(uri) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pendingCertUri = null },
            title = { Text(stringResource(R.string.cert_password_title)) },
            text = {
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.cert_password_title)) }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.importCertificate(uri, password)
                    pendingCertUri = null
                }) { Text(stringResource(R.string.cert_password_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingCertUri = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { msg ->
            onShowSnackbar(msg)
        }
    }

    AccountScreen(
        uiState = uiState,
        onLogin = viewModel::login,
        onSubmitTwoFactor = viewModel::submitTwoFactorCode,
        onCancelTwoFactor = viewModel::cancelTwoFactor,
        onLogout = viewModel::logout,
        onTestAnisette = viewModel::testAnisette,
        onSetLogLevel = viewModel::setLogLevel,
        onClearCache = viewModel::clearCache,
        onExportLogs = {
            val sampleDiagnostic = "SideKick v1.0.0\nLogLevel=${uiState.logLevel}\nAnisette=${uiState.anisetteUrl}\nAccount=${uiState.account?.email ?: "none"}"
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, sampleDiagnostic)
            }
            context.startActivity(Intent.createChooser(intent, null))
            onShowSnackbar(exportedMsg)
        },
        onRegenerateCert = viewModel::regenerateCertificate,
        onResetPairing = viewModel::resetPairingFiles,
        onSelectAccount = viewModel::selectAccount,
        onImportCertificate = { certPicker.launch(arrayOf("*/*")) },
        onExportIdentity = viewModel::exportIdentity,
        onDeleteCertificate = viewModel::deleteCertificate,
        selectedSigningCertificate = uiState.selectedSigningCertificate,
        onSelectSigningCertificate = viewModel::selectSigningCertificate,
        onAddCertificateSource = viewModel::addCertificateSource,
        onRemoveCertificateSource = viewModel::removeCertificateSource,
        onRefreshCertificates = viewModel::refreshCertificates,
        onImportRemoteCertificate = viewModel::importRemoteCertificate,
        modifier = modifier
    )
}

@Composable
fun AccountScreen(
    uiState: AccountUiState,
    onLogin: (String, String) -> Unit,
    onSubmitTwoFactor: (String) -> Unit,
    onCancelTwoFactor: () -> Unit,
    onLogout: () -> Unit,
    onTestAnisette: (String) -> Unit,
    onSetLogLevel: (LogLevel) -> Unit,
    onClearCache: () -> Unit,
    onExportLogs: () -> Unit,
    onRegenerateCert: () -> Unit,
    onResetPairing: () -> Unit,
    onSelectAccount: (String) -> Unit,
    onImportCertificate: () -> Unit,
    onDeleteCertificate: (String) -> Unit,
    selectedSigningCertificate: String?,
    onSelectSigningCertificate: (String?) -> Unit,
    onExportIdentity: () -> Unit = {},
    // M14: remote enterprise certificate sources.
    onAddCertificateSource: (String, String) -> Unit = { _, _ -> },
    onRemoveCertificateSource: (String) -> Unit = {},
    onRefreshCertificates: (String) -> Unit = {},
    onImportRemoteCertificate: (RemoteCertificate) -> Unit = {},
    modifier: Modifier = Modifier
) {
    if (uiState.isLoading) {
        SideKickLoadingState(modifier = modifier)
        return
    }

    if (uiState.showTwoFactorPrompt) {
        var twoFactorCode by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = onCancelTwoFactor,
            icon = {
                Icon(
                    imageVector = Icons.Filled.Key,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
            },
            title = { Text(stringResource(R.string.account_2fa_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(R.string.account_2fa_body),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    OutlinedTextField(
                        value = twoFactorCode,
                        onValueChange = { input ->
                            if (input.length <= 6 && input.all { it.isDigit() }) {
                                twoFactorCode = input
                            }
                        },
                        label = { Text(stringResource(R.string.account_2fa_code_label)) },
                        textStyle = MonoCodeStyle,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("account_2fa_input")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { onSubmitTwoFactor(twoFactorCode) },
                    enabled = twoFactorCode.length == 6,
                    modifier = Modifier.testTag("account_2fa_verify_button")
                ) {
                    Text(stringResource(R.string.account_2fa_verify))
                }
            },
            dismissButton = {
                TextButton(onClick = onCancelTwoFactor) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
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
                    text = stringResource(R.string.account_screen_title),
                    style = MaterialTheme.typography.headlineMedium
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
                            AppleAccountCard(
                                account = uiState.account,
                                isLoggingIn = uiState.isLoggingIn,
                                isRestoring = uiState.isRestoringSession,
                                onLogin = onLogin,
                                onLogout = onLogout
                            )
                            // M12: account switcher; always visible so a
                            // second account can be added (item 5).
                            AccountsCard(
                                accounts = uiState.accounts,
                                onSelectAccount = onSelectAccount,
                                onAddAccount = onLogin
                            )
                            AnisetteServerCard(
                                initialUrl = uiState.anisetteUrl,
                                status = uiState.anisetteStatus,
                                statusMessage = uiState.anisetteMessage,
                                onTest = onTestAnisette
                            )
                            CertificatesCard(
                                certificates = uiState.importedCertificates,
                                selectedSigningCertificate = selectedSigningCertificate,
                                onImport = onImportCertificate,
                                onDelete = onDeleteCertificate,
                                onSelectSigning = onSelectSigningCertificate
                            )
                            // M14: remote enterprise certificate sources.
                            RemoteCertificatesCard(
                                sources = uiState.certificateSources,
                                remoteCerts = uiState.remoteCerts,
                                refreshingSourceId = uiState.refreshingCertSourceId,
                                importingCertId = uiState.importingRemoteCertId,
                                onAddSource = onAddCertificateSource,
                                onRemoveSource = onRemoveCertificateSource,
                                onRefresh = onRefreshCertificates,
                                onImport = onImportRemoteCertificate
                            )
                            // M15: export the Apple signing identity as .p12.
                            ExportIdentityCard(
                                enabled = uiState.account != null,
                                onExport = onExportIdentity
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            AdvancedSettingsCard(
                                logLevel = uiState.logLevel,
                                isBusy = uiState.isBusyAdvancedAction,
                                onSetLogLevel = onSetLogLevel,
                                onClearCache = onClearCache,
                                onExportLogs = onExportLogs,
                                onRegenerateCert = onRegenerateCert,
                                onResetPairing = onResetPairing
                            )
                            AboutCard()
                        }
                    }
                }
            } else {
                item {
                    AppleAccountCard(
                        account = uiState.account,
                        isLoggingIn = uiState.isLoggingIn,
                        isRestoring = uiState.isRestoringSession,
                        onLogin = onLogin,
                        onLogout = onLogout
                    )
                }
                // M12: account switcher; always visible (add-account entry).
                item {
                    AccountsCard(
                        accounts = uiState.accounts,
                        onSelectAccount = onSelectAccount,
                        onAddAccount = onLogin
                    )
                }
                item {
                    AnisetteServerCard(
                        initialUrl = uiState.anisetteUrl,
                        status = uiState.anisetteStatus,
                        statusMessage = uiState.anisetteMessage,
                        onTest = onTestAnisette
                    )
                }
                item {
                    CertificatesCard(
                        certificates = uiState.importedCertificates,
                        selectedSigningCertificate = selectedSigningCertificate,
                        onImport = onImportCertificate,
                        onDelete = onDeleteCertificate,
                        onSelectSigning = onSelectSigningCertificate
                    )
                }
                // M14: remote enterprise certificate sources.
                item {
                    RemoteCertificatesCard(
                        sources = uiState.certificateSources,
                        remoteCerts = uiState.remoteCerts,
                        refreshingSourceId = uiState.refreshingCertSourceId,
                        importingCertId = uiState.importingRemoteCertId,
                        onAddSource = onAddCertificateSource,
                        onRemoveSource = onRemoveCertificateSource,
                        onRefresh = onRefreshCertificates,
                        onImport = onImportRemoteCertificate
                    )
                }
                // M15: export the Apple signing identity as .p12.
                item {
                    ExportIdentityCard(
                        enabled = uiState.account != null,
                        onExport = onExportIdentity
                    )
                }
                item {
                    AdvancedSettingsCard(
                        logLevel = uiState.logLevel,
                        isBusy = uiState.isBusyAdvancedAction,
                        onSetLogLevel = onSetLogLevel,
                        onClearCache = onClearCache,
                        onExportLogs = onExportLogs,
                        onRegenerateCert = onRegenerateCert,
                        onResetPairing = onResetPairing
                    )
                }
                item {
                    AboutCard()
                }
            }
        }
    }
}

@Composable
private fun AppleAccountCard(
    account: AppleAccount?,
    isLoggingIn: Boolean,
    isRestoring: Boolean,
    onLogin: (String, String) -> Unit,
    onLogout: () -> Unit
) {
    val ext = LocalSideKickColors.current
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.AccountCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp)
                    )
                    Text(
                        text = stringResource(R.string.account_card_title),
                        style = MaterialTheme.typography.titleLarge
                    )
                }
                if (account != null && account.isSignedIn) {
                    StatusPill(
                        text = stringResource(
                            if (account.accountType == AccountType.FREE) R.string.account_type_free
                            else R.string.account_type_developer
                        ),
                        tint = MaterialTheme.colorScheme.primary,
                        containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                    )
                } else {
                    StatusPill(
                        text = stringResource(R.string.account_signed_out),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    )
                }
            }

            if (account != null && account.isSignedIn) {
                Text(
                    text = account.displayName,
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = account.email,
                    style = MonoCodeStyle,
                    color = MaterialTheme.colorScheme.primary
                )
                val certDate = account.certificateExpiryDate
                val certDays = account.certificateExpiryDays
                // No development certificate exists before the first signing
                // (the core reports 0 + empty date, an honest sentinel). Do
                // not render it as "expired".
                val certText = when {
                    certDate.isBlank() -> stringResource(R.string.account_cert_none)
                    certDays <= 0 -> stringResource(R.string.account_cert_today, certDate)
                    certDays == 1 -> stringResource(R.string.account_cert_tomorrow, certDate)
                    else -> pluralStringResource(
                        R.plurals.account_cert_in_days,
                        certDays,
                        certDays,
                        certDate
                    )
                }
                val certColor =
                    if (certDate.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                    else if (certDays <= 2) ext.warning else ext.success
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = certText,
                            style = MaterialTheme.typography.bodySmall,
                            color = certColor
                        )
                        Text(
                            text = stringResource(R.string.account_team_id, account.teamId),
                            style = MonoCodeStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                OutlinedButton(
                    onClick = onLogout,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("account_logout_button")
                ) {
                    Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.account_btn_logout))
                }
            } else {
                if (isRestoring) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Text(
                            text = stringResource(R.string.account_restoring_session),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                var email by remember { mutableStateOf("") }
                var password by remember { mutableStateOf("") }
                var showPassword by remember { mutableStateOf(false) }

                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text(stringResource(R.string.account_login_email)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("account_email_field")
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(R.string.account_login_password)) },
                    singleLine = true,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(
                                imageVector = if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                contentDescription = null
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("account_password_field")
                )
                Text(
                    text = stringResource(R.string.account_login_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = { onLogin(email, password) },
                    enabled = !isLoggingIn && email.isNotBlank() && password.isNotBlank(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("account_login_button")
                ) {
                    if (isLoggingIn) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text(stringResource(R.string.account_btn_login))
                }
            }
        }
    }
}

/**
 * M12: registered Apple accounts with a switch action. Visible only when
 * more than one account is registered (see AccountScreen call sites).
 */
@Composable
private fun AccountsCard(
    accounts: List<AppleAccountSummary>,
    onSelectAccount: (String) -> Unit,
    onAddAccount: (String, String) -> Unit
) {
    var showAddDialog by remember { mutableStateOf(false) }
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.People,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stringResource(R.string.account_accounts_section),
                    style = MaterialTheme.typography.titleMedium
                )
            }
            accounts.forEach { account ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = account.email,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (account.isActive) {
                        StatusPill(
                            text = stringResource(R.string.account_active_pill),
                            tint = MaterialTheme.colorScheme.primary,
                            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                            modifier = Modifier.testTag("account_active_${account.email}")
                        )
                    } else {
                        TextButton(
                            onClick = { onSelectAccount(account.email) },
                            modifier = Modifier.testTag("account_select_${account.email}")
                        ) {
                            Text(stringResource(R.string.account_switch_action))
                        }
                    }
                }
            }

            // Item 5: entry point to log in with a SECOND Apple ID without
            // logging out. The card is now always visible (even with one
            // account) so this button is always reachable. It reuses the
            // same login path as the main form (2FA dialog included).
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            TextButton(
                onClick = { showAddDialog = true },
                modifier = Modifier.testTag("account_add_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.account_add))
            }
        }
    }

    if (showAddDialog) {
        var email by remember { mutableStateOf("") }
        var password by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text(stringResource(R.string.account_add)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = email,
                        onValueChange = { email = it },
                        label = { Text(stringResource(R.string.account_login_email)) },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text(stringResource(R.string.account_login_password)) },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = email.isNotBlank() && password.isNotEmpty(),
                    onClick = {
                        onAddAccount(email.trim(), password)
                        showAddDialog = false
                    }
                ) {
                    Text(stringResource(R.string.store_add))
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) {
                    Text(stringResource(R.string.store_cancel))
                }
            }
        )
    }
}

/**
 * M12c: library of user-imported signing certificates (.p12/.pfx with
 * private key, or PEM chains). The list shows label, expiry and key
 * availability; the payload stays encrypted in the Keystore vault.
 */
@Composable
private fun CertificatesCard(
    certificates: List<ImportedCertificate>,
    selectedSigningCertificate: String?,
    onImport: () -> Unit,
    onDelete: (String) -> Unit,
    onSelectSigning: (String?) -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Key,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stringResource(R.string.certificates_section),
                    style = MaterialTheme.typography.titleMedium
                )
            }

            // M12d: which identity signs the next install (automatic or picked).
            val selectedLabel = certificates
                .firstOrNull { it.id == selectedSigningCertificate }?.label
            Text(
                text = stringResource(
                    if (selectedLabel != null) R.string.certificates_signing_selected
                    else R.string.certificates_signing_auto,
                    *(if (selectedLabel != null) arrayOf(selectedLabel) else emptyArray())
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("cert_signing_status")
            )

            if (certificates.isEmpty()) {
                Text(
                    text = stringResource(R.string.certificates_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            certificates.forEach { cert ->
                val dateText = remember(cert.notAfterMs) {
                    DateFormat.getDateInstance().format(Date(cert.notAfterMs))
                }
                val expiresText = stringResource(R.string.certificates_expires, dateText)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = cert.label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("cert_label_${cert.id}")
                        )
                        Text(
                            text = expiresText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    StatusPill(
                        text = stringResource(
                            if (cert.hasPrivateKey) R.string.certificates_has_key
                            else R.string.certificates_no_key
                        ),
                        tint = MaterialTheme.colorScheme.secondary,
                        containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
                        modifier = Modifier.testTag("cert_kind_${cert.id}")
                    )
                    if (cert.hasPrivateKey) {
                        // M12d: only PKCS#12 entries carry a private key and
                        // can sign; tapping toggles the selection.
                        if (selectedSigningCertificate == cert.id) {
                            StatusPill(
                                text = stringResource(R.string.certificates_signing_pill),
                                tint = MaterialTheme.colorScheme.primary,
                                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                                modifier = Modifier
                                    .testTag("cert_signing_${cert.id}")
                                    .clickable { onSelectSigning(null) }
                            )
                        } else {
                            TextButton(
                                onClick = { onSelectSigning(cert.id) },
                                modifier = Modifier.testTag("cert_select_signing_${cert.id}")
                            ) {
                                Text(stringResource(R.string.certificates_use_for_signing))
                            }
                        }
                    }
                    IconButton(
                        onClick = { onDelete(cert.id) },
                        modifier = Modifier.testTag("cert_delete_${cert.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Delete,
                            contentDescription = stringResource(R.string.certificates_delete)
                        )
                    }
                }
            }

            OutlinedButton(onClick = onImport, modifier = Modifier.testTag("cert_import")) {
                Icon(imageVector = Icons.Filled.Key, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.certificates_import))
            }
        }
    }
}

@Composable
private fun AnisetteServerCard(
    initialUrl: String,
    status: AnisetteTestStatus,
    statusMessage: String?,
    onTest: (String) -> Unit
) {
    val ext = LocalSideKickColors.current
    var urlText by remember(initialUrl) { mutableStateOf(initialUrl) }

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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Dns,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stringResource(R.string.account_anisette_section),
                    style = MaterialTheme.typography.titleMedium
                )
            }

            OutlinedTextField(
                value = urlText,
                onValueChange = { urlText = it },
                label = { Text(stringResource(R.string.account_anisette_url)) },
                textStyle = MonoCodeStyle,
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("account_anisette_url_field")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                when (status) {
                    AnisetteTestStatus.IDLE -> StatusPill(
                        text = stringResource(R.string.account_anisette_idle),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    )
                    AnisetteTestStatus.TESTING -> CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp
                    )
                    AnisetteTestStatus.SUCCESS -> StatusPill(
                        text = stringResource(R.string.account_anisette_ok),
                        tint = ext.success,
                        containerColor = ext.success.copy(alpha = 0.16f),
                        icon = Icons.Filled.CloudDone
                    )
                    AnisetteTestStatus.FAILED -> StatusPill(
                        text = stringResource(R.string.account_anisette_fail),
                        tint = ext.danger,
                        containerColor = ext.danger.copy(alpha = 0.16f),
                        icon = Icons.Filled.CloudOff
                    )
                }

                OutlinedButton(
                    onClick = { onTest(urlText) },
                    enabled = status != AnisetteTestStatus.TESTING,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("account_test_anisette_button")
                ) {
                    Text(stringResource(R.string.account_anisette_test))
                }
            }

            if (statusMessage != null) {
                Text(
                    text = statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status == AnisetteTestStatus.FAILED) ext.danger else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun AdvancedSettingsCard(
    logLevel: LogLevel,
    isBusy: Boolean,
    onSetLogLevel: (LogLevel) -> Unit,
    onClearCache: () -> Unit,
    onExportLogs: () -> Unit,
    onRegenerateCert: () -> Unit,
    onResetPairing: () -> Unit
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
            SectionHeader(title = stringResource(R.string.account_advanced_section))

            Text(
                text = stringResource(R.string.account_log_level),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LogLevel.entries.forEach { level ->
                    FilterChip(
                        selected = logLevel == level,
                        onClick = { onSetLogLevel(level) },
                        label = { Text(level.name) }
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            AdvancedActionRow(
                icon = Icons.Filled.CleaningServices,
                label = stringResource(R.string.account_clear_cache),
                enabled = !isBusy,
                onClick = onClearCache,
                testTag = "account_clear_cache_row"
            )
            AdvancedActionRow(
                icon = Icons.Filled.Share,
                label = stringResource(R.string.account_export_logs),
                enabled = !isBusy,
                onClick = onExportLogs,
                testTag = "account_export_logs_row"
            )
            AdvancedActionRow(
                icon = Icons.Filled.VerifiedUser,
                label = stringResource(R.string.account_regen_cert),
                enabled = !isBusy,
                onClick = onRegenerateCert,
                testTag = "account_regen_cert_row"
            )
            AdvancedActionRow(
                icon = Icons.Filled.LockReset,
                label = stringResource(R.string.account_reset_pairing),
                enabled = !isBusy,
                onClick = onResetPairing,
                isDestructive = true,
                testTag = "account_reset_pairing_row"
            )
        }
    }
}

@Composable
private fun AdvancedActionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    testTag: String,
    isDestructive: Boolean = false
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 8.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun AboutCard() {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Column {
                Text(
                    text = stringResource(R.string.account_about_title),
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    text = stringResource(R.string.account_about_version),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun AccountSignedInPreview() {
    SideKickTheme {
        AccountScreen(
            uiState = AccountUiState(
                account = AppleAccount(
                    email = "marco.rossi@icloud.com",
                    displayName = "Marco Rossi",
                    accountType = AccountType.FREE,
                    teamId = "SK881M4Q92",
                    certificateExpiryDays = 6,
                    certificateExpiryDate = "13 Dic 2026",
                    isSignedIn = true,
                    weeklyAppIdsUsed = 3,
                    weeklyAppIdsMax = 10
                ),
                anisetteStatus = AnisetteTestStatus.SUCCESS,
                anisetteMessage = "Server Anisette v3 operativo"
            ),
            onLogin = { _, _ -> },
            onSubmitTwoFactor = {},
            onCancelTwoFactor = {},
            onLogout = {},
            onTestAnisette = {},
            onSetLogLevel = {},
            onClearCache = {},
            onExportLogs = {},
            onRegenerateCert = {},
            onResetPairing = {},
            onSelectAccount = {},
            onImportCertificate = {},
            onDeleteCertificate = {},
            selectedSigningCertificate = null,
            onSelectSigningCertificate = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun AccountSignedOutPreview() {
    SideKickTheme {
        AccountScreen(
            uiState = AccountUiState(
                account = null,
                anisetteStatus = AnisetteTestStatus.FAILED,
                anisetteMessage = "Server Anisette non raggiungibile (HTTP 503)."
            ),
            onLogin = { _, _ -> },
            onSubmitTwoFactor = {},
            onCancelTwoFactor = {},
            onLogout = {},
            onTestAnisette = {},
            onSetLogLevel = {},
            onClearCache = {},
            onExportLogs = {},
            onRegenerateCert = {},
            onResetPairing = {},
            onSelectAccount = {},
            onImportCertificate = {},
            onDeleteCertificate = {},
            selectedSigningCertificate = null,
            onSelectSigningCertificate = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun AccountLoadingPreview() {
    SideKickTheme {
        AccountScreen(
            uiState = AccountUiState(isLoading = true),
            onLogin = { _, _ -> },
            onSubmitTwoFactor = {},
            onCancelTwoFactor = {},
            onLogout = {},
            onTestAnisette = {},
            onSetLogLevel = {},
            onClearCache = {},
            onExportLogs = {},
            onRegenerateCert = {},
            onResetPairing = {},
            onSelectAccount = {},
            onImportCertificate = {},
            onDeleteCertificate = {},
            selectedSigningCertificate = null,
            onSelectSigningCertificate = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun AccountErrorPreview() {
    SideKickTheme {
        SideKickErrorState(
            message = "Impossibile inizializzare il keychain locale.",
            onRetry = {}
        )
    }
}

/**
 * M15: card that triggers the signing-identity export (Apple-issued
 * certificate + private key as .p12), for import into AltStore /
 * SideStore / LiveContainer. The dialog with the file password lives in
 * AccountRoute because it needs the SAF launcher.
 */
@Composable
private fun ExportIdentityCard(
    enabled: Boolean,
    onExport: () -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.medium,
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
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Upload,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stringResource(R.string.export_identity_title),
                    style = MaterialTheme.typography.titleMedium
                )
            }
            Text(
                text = stringResource(R.string.export_identity_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(
                onClick = onExport,
                enabled = enabled,
                modifier = Modifier.testTag("export_identity_button")
            ) {
                Text(stringResource(R.string.export_identity_button))
            }
        }
    }
}

/**
 * M15: shows the exported identity (account, serial, expiry) and its
 * .p12 password (the machine id, AltStore/SideStore convention) with a
 * copy action; saving goes through the SAF launcher owned by AccountRoute.
 */
@Composable
private fun ExportIdentityDialog(
    identity: ExportedIdentity,
    onCopyPassword: () -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.export_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.export_account) + ": " + identity.appleId,
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = stringResource(R.string.export_serial) + ": " + identity.serialNumber,
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = stringResource(R.string.export_expiry) + ": " + identity.notAfter,
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.export_password_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = identity.password,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onCopyPassword) {
                        Text(stringResource(R.string.export_copy_password))
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onSave,
                modifier = Modifier.testTag("export_save_p12")
            ) {
                Text(stringResource(R.string.export_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.export_cancel))
            }
        }
    )
}

/**
 * M14: remote enterprise certificate sources. Mirrors the store source
 * card (StoreScreen): add/remove sources, refresh to list the certificates
 * a source publishes, import to add the picked p12 to the local
 * certificate library (the core handles the transient password download).
 */
@Composable
private fun RemoteCertificatesCard(
    sources: List<StoreSource>,
    remoteCerts: Map<String, List<RemoteCertificate>>,
    refreshingSourceId: String?,
    importingCertId: String?,
    onAddSource: (String, String) -> Unit,
    onRemoveSource: (String) -> Unit,
    onRefresh: (String) -> Unit,
    onImport: (RemoteCertificate) -> Unit
) {
    var showAddDialog by remember { mutableStateOf(false) }
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Header row, same visual language as the other account cards.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.VerifiedUser,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stringResource(R.string.certificates_remote_section),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { showAddDialog = true }) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = stringResource(R.string.store_add_source)
                    )
                }
            }

            // Honest warning: public enterprise certs are revoked a lot.
            Text(
                text = stringResource(R.string.certificates_remote_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (sources.isEmpty()) {
                Text(
                    text = stringResource(R.string.certificates_remote_empty_sources),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    sources.forEach { source ->
                        RemoteCertificateSourceRow(
                            source = source,
                            certs = remoteCerts[source.id],
                            isRefreshing = refreshingSourceId == source.id,
                            isImporting = importingCertId != null,
                            onRemove = { onRemoveSource(source.id) },
                            onRefresh = { onRefresh(source.id) },
                            onImport = onImport
                        )
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddCertificateSourceDialog(
            onDismiss = { showAddDialog = false },
            onAdd = { name, url ->
                onAddSource(name, url)
                showAddDialog = false
            }
        )
    }
}

/** One registered source: name/url, refresh + remove actions, cert list. */
@Composable
private fun RemoteCertificateSourceRow(
    source: StoreSource,
    /** Null until the first successful refresh of this source. */
    certs: List<RemoteCertificate>?,
    isRefreshing: Boolean,
    isImporting: Boolean,
    onRemove: () -> Unit,
    onRefresh: () -> Unit,
    onImport: (RemoteCertificate) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = source.name.ifBlank { source.url },
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = source.url,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = onRefresh, enabled = !isRefreshing) {
                if (isRefreshing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = stringResource(R.string.certificates_remote_refresh)
                    )
                }
            }
            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.store_remove_source)
                )
            }
        }

        // The refreshed list appears under the source it belongs to.
        if (certs != null) {
            if (certs.isEmpty()) {
                Text(
                    text = stringResource(R.string.certificates_remote_none),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                certs.forEach { cert ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = cert.label,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        TextButton(onClick = { onImport(cert) }, enabled = !isImporting) {
                            Text(stringResource(R.string.certificates_remote_import))
                        }
                    }
                }
            }
        }
    }
}

/** M14: add-source dialog, same shape as the store one (name + URL). */
@Composable
private fun AddCertificateSourceDialog(
    onDismiss: () -> Unit,
    onAdd: (name: String, url: String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.store_add_source)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.store_source_name)) },
                    singleLine = true
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(R.string.certificates_remote_source_url)) },
                    singleLine = true
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onAdd(name.trim(), url.trim()) }) {
                Text(stringResource(R.string.store_add))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.store_cancel))
            }
        }
    )
}
