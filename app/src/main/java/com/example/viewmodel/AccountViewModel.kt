package com.example.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.net.Uri
import com.example.core.AppleAccount
import com.example.core.AppleAccountSummary
import com.example.core.ExportedIdentity
import com.example.core.ImportedCertificate
import com.example.core.SimulationControls
import kotlinx.coroutines.flow.flowOf
import com.example.core.LogLevel
import com.example.core.SessionRestoreStatus
import com.example.R
import com.example.core.SideloadCore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class AnisetteTestStatus {
    IDLE,
    TESTING,
    SUCCESS,
    FAILED
}

data class AccountUiState(
    val isLoading: Boolean = false,
    val account: AppleAccount? = null,
    val isLoggingIn: Boolean = false,
    val isRestoringSession: Boolean = false,
    val showTwoFactorPrompt: Boolean = false,
    val anisetteUrl: String = "https://ani.iloader.app",
    val anisetteStatus: AnisetteTestStatus = AnisetteTestStatus.IDLE,
    val anisetteMessage: String? = null,
    val logLevel: LogLevel = LogLevel.INFO,
    val simulateRandomErrors: Boolean = true,
    val isBusyAdvancedAction: Boolean = false,
    /** M12: registered Apple accounts for the switcher section. */
    val accounts: List<AppleAccountSummary> = emptyList(),
    /** M12c: user-imported signing certificates. */
    val importedCertificates: List<ImportedCertificate> = emptyList(),
    /** M12d: certificate picked for signing (null = automatic Apple flow). */
    val selectedSigningCertificate: String? = null
)

class AccountViewModel(
    private val core: SideloadCore,
    private val appContext: Context,
    private val sim: SimulationControls? = core as? SimulationControls
) : ViewModel() {

    private val _isLoggingIn = MutableStateFlow(false)
    private val _showTwoFactor = MutableStateFlow(false)
    private val _anisetteStatus = MutableStateFlow(AnisetteTestStatus.IDLE)
    private val _anisetteMsg = MutableStateFlow<String?>(null)
    private val _isBusyAdvanced = MutableStateFlow(false)
    private val restoreStatus = core as? SessionRestoreStatus

    private val _events = MutableSharedFlow<String>()
    val events: SharedFlow<String> = _events.asSharedFlow()

    private var pendingTwoFactorDeferred: CompletableDeferred<String>? = null

    private val anisetteFlow = combine(
        core.anisetteUrl,
        _anisetteStatus,
        _anisetteMsg
    ) { url, status, msg ->
        Triple(url, status, msg)
    }

    val uiState: StateFlow<AccountUiState> = combine(
        core.account,
        _isLoggingIn,
        _showTwoFactor,
        anisetteFlow,
        core.logLevel,
    ) { account, loggingIn, twoFactor, ani, logLevel ->
        AccountUiState(
            isLoading = false,
            account = account,
            isLoggingIn = loggingIn,
            showTwoFactorPrompt = twoFactor,
            anisetteUrl = ani.first,
            anisetteStatus = ani.second,
            anisetteMessage = ani.third,
            logLevel = logLevel
        )
    }.combine(sim?.simulateRandomErrors ?: flowOf(false)) { state, simErrors ->
        state.copy(simulateRandomErrors = simErrors)
    }.combine(_isBusyAdvanced) { state, busy ->
        state.copy(isBusyAdvancedAction = busy)
    }.combine(restoreStatus?.isRestoringSession ?: flowOf(false)) { state, restoring ->
        state.copy(isRestoringSession = restoring)
    }.combine(core.accounts) { state, accounts ->
        state.copy(accounts = accounts)
    }.combine(core.importedCertificates) { state, certs ->
        state.copy(importedCertificates = certs)
    }.combine(core.selectedSigningCertificate) { state, selected ->
        state.copy(selectedSigningCertificate = selected)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AccountUiState(isLoading = true)
    )

    fun login(email: String, password: String) {
        viewModelScope.launch {
            _isLoggingIn.value = true
            val result = core.login(
                email = email,
                password = password,
                onTwoFactor = {
                    val deferred = CompletableDeferred<String>()
                    pendingTwoFactorDeferred = deferred
                    _showTwoFactor.value = true
                    deferred.await()
                }
            )
            _showTwoFactor.value = false
            _isLoggingIn.value = false
            result.onSuccess { acc ->
                _events.emit(appContext.getString(R.string.account_signed_in_as, acc.email))
            }.onFailure { err ->
                _events.emit(err.message ?: appContext.getString(R.string.vm_err_signin))
            }
        }
    }

    fun submitTwoFactorCode(code: String) {
        _showTwoFactor.value = false
        pendingTwoFactorDeferred?.complete(code)
        pendingTwoFactorDeferred = null
    }

    fun cancelTwoFactor() {
        _showTwoFactor.value = false
        pendingTwoFactorDeferred?.complete("")
        pendingTwoFactorDeferred = null
    }

    /** M12: switch the active account (restores its saved session). */
    fun selectAccount(email: String) {
        viewModelScope.launch {
            val result = core.selectAccount(email)
            result.onFailure { err ->
                _events.emit(err.message ?: appContext.getString(R.string.vm_err_switch_account))
            }.onSuccess {
                _events.emit(appContext.getString(R.string.account_switch_done, email))
            }
        }
    }

    /** M12c: imports a signing certificate (.p12/.pfx or PEM chain). */
    fun importCertificate(uri: Uri, password: String) {
        viewModelScope.launch {
            core.importCertificate(uri, password).onSuccess { cert ->
                _events.emit(appContext.getString(R.string.certificates_import_done, cert.label))
            }.onFailure { err ->
                _events.emit(err.message ?: appContext.getString(R.string.vm_err_import_cert))
            }
        }
    }

    // ---- M15: export of the Apple signing identity (.p12) ----

    /** Pending export shown in the dialog; null when idle. */
    private val _exportedIdentity = MutableStateFlow<ExportedIdentity?>(null)
    val exportedIdentity: StateFlow<ExportedIdentity?> = _exportedIdentity.asStateFlow()

    /** Exports the active account's identity (the core may hit Apple). */
    fun exportIdentity() {
        viewModelScope.launch {
            core.exportSigningIdentity()
                .onSuccess { _exportedIdentity.value = it }
                .onFailure { err ->
                    _events.emit(err.message ?: appContext.getString(R.string.vm_err_export_identity))
                }
        }
    }

    /** Writes the exported p12 to the SAF-picked [uri], then clears it. */
    fun saveExportedP12(uri: Uri) {
        val identity = _exportedIdentity.value ?: return
        viewModelScope.launch {
            try {
                appContext.contentResolver.openOutputStream(uri)?.use { it.write(identity.p12) }
                    ?: throw java.io.IOException("openOutputStream returned null")
                _exportedIdentity.value = null
                _events.emit(appContext.getString(R.string.export_done))
            } catch (t: Throwable) {
                _events.emit(appContext.getString(R.string.export_save_failed))
            }
        }
    }

    /** Closes the export dialog without saving. */
    fun dismissExport() {
        _exportedIdentity.value = null
    }

    /** M12c: removes an imported certificate from the library. */
    fun deleteCertificate(id: String) {
        viewModelScope.launch {
            core.deleteImportedCertificate(id).onSuccess {
                _events.emit(appContext.getString(R.string.certificates_delete_done))
            }.onFailure { err ->
                _events.emit(err.message ?: appContext.getString(R.string.vm_err_import_cert))
            }
        }
    }

    /** M12d: picks (or clears, with null) the signing identity. */
    fun selectSigningCertificate(id: String?) {
        viewModelScope.launch {
            val result = core.selectSigningCertificate(id)
            result.onFailure { err ->
                _events.emit(err.message ?: appContext.getString(R.string.vm_err_import_cert))
            }.onSuccess {
                val label = uiState.value.importedCertificates
                    .firstOrNull { it.id == id }?.label
                _events.emit(
                    if (label != null) {
                        appContext.getString(R.string.certificates_signing_selected_done, label)
                    } else {
                        appContext.getString(R.string.certificates_signing_auto_done)
                    }
                )
            }
        }
    }

    fun logout() {
        viewModelScope.launch {
            core.logout()
            _events.emit(appContext.getString(R.string.account_signout_done))
        }
    }

    fun testAnisette(url: String) {
        viewModelScope.launch {
            _anisetteStatus.value = AnisetteTestStatus.TESTING
            val res = core.testAnisette(url.trim())
            res.onSuccess {
                core.setAnisetteUrl(url.trim())
                _anisetteStatus.value = AnisetteTestStatus.SUCCESS
                _anisetteMsg.value = "Server Anisette v3 operativo"
            }.onFailure { err ->
                _anisetteStatus.value = AnisetteTestStatus.FAILED
                _anisetteMsg.value = err.message ?: appContext.getString(R.string.vm_err_connection)
                _events.emit(err.message ?: appContext.getString(R.string.vm_err_anisette_test))
            }
        }
    }

    fun setLogLevel(level: LogLevel) {
        viewModelScope.launch { core.setLogLevel(level) }
    }

    fun setSimulateRandomErrors(enabled: Boolean) {
        sim?.setSimulateRandomErrors(enabled)
    }

    fun clearCache() {
        viewModelScope.launch {
            _isBusyAdvanced.value = true
            val freed = core.clearCache().getOrDefault(0)
            _isBusyAdvanced.value = false
            _events.emit(appContext.getString(R.string.account_cache_cleared, freed))
        }
    }

    fun regenerateCertificate() {
        viewModelScope.launch {
            _isBusyAdvanced.value = true
            val res = core.regenerateCertificate()
            _isBusyAdvanced.value = false
            res.onSuccess {
                _events.emit(appContext.getString(R.string.account_cert_regenerated))
            }.onFailure { err ->
                _events.emit(err.message ?: appContext.getString(R.string.vm_err_cert_regen))
            }
        }
    }

    fun resetPairingFiles() {
        viewModelScope.launch {
            _isBusyAdvanced.value = true
            core.resetPairingFiles()
            _isBusyAdvanced.value = false
            _events.emit(appContext.getString(R.string.account_pairing_reset))
        }
    }
}
