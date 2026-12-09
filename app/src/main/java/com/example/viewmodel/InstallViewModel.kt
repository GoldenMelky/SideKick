package com.example.viewmodel

import android.net.Uri
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.Device
import com.example.core.InstallStage
import com.example.core.InstallStep
import com.example.core.IpaApp
import com.example.R
import com.example.core.AppleAccountSummary
import com.example.core.ImportedCertificate
import com.example.core.RemoteCertificate
import com.example.core.SideloadCore
import com.example.core.StepState
import com.example.core.StoreSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class InstallUiState(
    val isLoading: Boolean = false,
    val availableApps: List<IpaApp> = emptyList(),
    val availableDevices: List<Device> = emptyList(),
    val selectedApp: IpaApp? = null,
    val selectedDevice: Device? = null,
    val signOnlyExport: Boolean = false,
    val keepExistingData: Boolean = true,
    val weeklyAppIdsRemaining: Int = 7,
    val weeklyAppIdsMax: Int = 10,
    val steps: List<InstallStep> = defaultInstallSteps(),
    val logs: List<String> = emptyList(),
    val isInstalling: Boolean = false,
    val isConsoleExpanded: Boolean = false,
    val errorMessage: String? = null,
    /** Item 8: Apple accounts usable for signing. */
    val accounts: List<AppleAccountSummary> = emptyList(),
    /** Item 8: locally imported signing certificates. */
    val signingCertificates: List<ImportedCertificate> = emptyList(),
    /** Item 8: selected signing certificate id (null = Apple automatic). */
    val selectedCertId: String? = null,
    /** Item 8: enterprise certificate sources (M14 registry). */
    val certSources: List<StoreSource> = emptyList(),
    /** Item 8: remote certificates per source id (last refresh in sheet). */
    val remoteCertsBySource: Map<String, List<RemoteCertificate>> = emptyMap(),
    /** Item 8: source id being refreshed in the sheet (null when idle). */
    val refreshingCertSourceId: String? = null
)

fun defaultInstallSteps(): List<InstallStep> = listOf(
    InstallStep(InstallStage.APPLE_LOGIN, StepState.PENDING, "In attesa"),
    InstallStep(InstallStage.CERTIFICATE, StepState.PENDING, "In attesa"),
    InstallStep(InstallStage.APP_ID, StepState.PENDING, "In attesa"),
    InstallStep(InstallStage.PROVISIONING, StepState.PENDING, "In attesa"),
    InstallStep(InstallStage.SIGNING, StepState.PENDING, "In attesa"),
    InstallStep(InstallStage.UPLOAD, StepState.PENDING, "In attesa"),
    InstallStep(InstallStage.INSTALLATION, StepState.PENDING, "In attesa")
)

class InstallViewModel(
    private val core: SideloadCore,
    private val appContext: Context
) : ViewModel() {

    private val _selectedAppId = MutableStateFlow<String?>(null)
    private val _selectedDeviceId = MutableStateFlow<String?>(null)
    private val _signOnly = MutableStateFlow(false)
    private val _keepData = MutableStateFlow(true)
    private val _steps = MutableStateFlow(defaultInstallSteps())
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    private val _isInstalling = MutableStateFlow(false)
    private val _isConsoleExpanded = MutableStateFlow(false)
    private val _errorMessage = MutableStateFlow<String?>(null)

    // Item 8: signing-sheet local state (remote cert lists + refresh flag).
    private val _remoteSigningCerts = MutableStateFlow<Map<String, List<RemoteCertificate>>>(emptyMap())
    private val _refreshingSigningSourceId = MutableStateFlow<String?>(null)

    private val _events = MutableSharedFlow<String>()
    val events: SharedFlow<String> = _events.asSharedFlow()

    private var installJob: Job? = null

    private data class SelectionBundle(
        val appId: String?,
        val deviceId: String?,
        val signOnly: Boolean,
        val keepData: Boolean,
        val consoleExpanded: Boolean
    )

    private data class PipelineBundle(
        val steps: List<InstallStep>,
        val logs: List<String>,
        val isInstalling: Boolean,
        val error: String?
    )

    private val selectionFlow = combine(
        _selectedAppId,
        _selectedDeviceId,
        _signOnly,
        _keepData,
        _isConsoleExpanded
    ) { appId, deviceId, signOnly, keepData, expanded ->
        SelectionBundle(appId, deviceId, signOnly, keepData, expanded)
    }

    private val pipelineFlow = combine(
        _steps,
        _logs,
        _isInstalling,
        _errorMessage
    ) { steps, logs, installing, err ->
        PipelineBundle(steps, logs, installing, err)
    }

    val uiState: StateFlow<InstallUiState> = combine(
        core.apps,
        core.devices,
        core.account,
        selectionFlow,
        pipelineFlow
    ) { apps, devices, account, sel, pipe ->
        val pairedDevices = devices.filter { it.isPaired }
        val chosenApp = apps.find { it.id == sel.appId } ?: apps.firstOrNull()
        val chosenDevice = pairedDevices.find { it.id == sel.deviceId }
            ?: pairedDevices.firstOrNull { it.isConnected }
            ?: pairedDevices.firstOrNull()

        val remaining = if (account != null) {
            (account.weeklyAppIdsMax - account.weeklyAppIdsUsed).coerceAtLeast(0)
        } else 0
        val maxIds = account?.weeklyAppIdsMax ?: 10

        InstallUiState(
            isLoading = false,
            availableApps = apps,
            availableDevices = pairedDevices,
            selectedApp = chosenApp,
            selectedDevice = chosenDevice,
            signOnlyExport = sel.signOnly,
            keepExistingData = sel.keepData,
            weeklyAppIdsRemaining = remaining,
            weeklyAppIdsMax = maxIds,
            steps = pipe.steps,
            logs = pipe.logs,
            isInstalling = pipe.isInstalling,
            isConsoleExpanded = sel.consoleExpanded,
            errorMessage = pipe.error
        )
    }
    // Item 8: attach the signing metadata (accounts, certs, selection).
    .combine(
        combine(core.accounts, core.importedCertificates, core.selectedSigningCertificate) { accounts, certs, selectedId ->
            Triple(accounts, certs, selectedId)
        }
    ) { state, meta ->
        state.copy(
            accounts = meta.first,
            signingCertificates = meta.second,
            selectedCertId = meta.third
        )
    }
    // Item 8: attach the M14 enterprise source registry + remote lists.
    .combine(
        combine(core.certificateSources, _remoteSigningCerts, _refreshingSigningSourceId) { sources, remote, refreshing ->
            Triple(sources, remote, refreshing)
        }
    ) { state, meta ->
        state.copy(
            certSources = meta.first,
            remoteCertsBySource = meta.second,
            refreshingCertSourceId = meta.third
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = InstallUiState(isLoading = true)
    )

    fun selectApp(appId: String) {
        _selectedAppId.value = appId
    }

    fun selectDevice(deviceId: String) {
        _selectedDeviceId.value = deviceId
    }

    // ---- Item 8: signing method (account + certificate) ----

    fun selectSigningAccount(email: String) {
        viewModelScope.launch {
            core.selectAccount(email).onFailure { err ->
                _events.emit(err.message ?: appContext.getString(R.string.vm_err_cert_source))
            }
        }
    }

    /** null = automatic Apple signing; otherwise the picked certificate. */
    fun selectSigningCertificate(certId: String?) {
        viewModelScope.launch {
            core.selectSigningCertificate(certId).onFailure { err ->
                _events.emit(err.message ?: appContext.getString(R.string.vm_err_cert_source))
            }
        }
    }

    /** Lists the remote certificates of one enterprise source (sheet). */
    fun refreshRemoteSigningCerts(sourceId: String) {
        viewModelScope.launch {
            _refreshingSigningSourceId.value = sourceId
            core.refreshCertificateSource(sourceId)
                .onSuccess { certs ->
                    _remoteSigningCerts.value = _remoteSigningCerts.value + (sourceId to certs)
                }
                .onFailure { err ->
                    _events.emit(err.message ?: appContext.getString(R.string.vm_err_cert_source))
                }
            _refreshingSigningSourceId.value = null
        }
    }

    /** Imports a remote enterprise certificate and selects it for signing. */
    fun importRemoteSigningCert(certificate: RemoteCertificate) {
        viewModelScope.launch {
            core.importRemoteCertificate(certificate)
                .onSuccess { imported ->
                    _events.emit(appContext.getString(R.string.certificates_import_done, imported.label))
                    core.selectSigningCertificate(imported.id)
                }
                .onFailure { err ->
                    _events.emit(err.message ?: appContext.getString(R.string.vm_err_cert_source))
                }
        }
    }

    fun setSignOnly(enabled: Boolean) {
        _signOnly.value = enabled
    }

    fun setKeepExistingData(enabled: Boolean) {
        _keepData.value = enabled
    }

    fun toggleConsoleExpanded() {
        _isConsoleExpanded.value = !_isConsoleExpanded.value
    }

    fun importAndSelectIpa(uri: Uri) {
        viewModelScope.launch {
            val result = core.importIpa(uri)
            result.onSuccess { app ->
                _selectedAppId.value = app.id
                _events.emit(appContext.getString(R.string.install_imported_selected, app.displayName))
            }.onFailure { err ->
                _events.emit(err.message ?: appContext.getString(R.string.vm_err_import_ipa))
            }
        }
    }

    fun startInstall() {
        val current = uiState.value
        val app = current.selectedApp ?: return
        val device = current.selectedDevice

        if (!current.signOnlyExport && device == null) {
            viewModelScope.launch {
                _events.emit(appContext.getString(R.string.install_select_device))
            }
            return
        }

        installJob?.cancel()
        installJob = viewModelScope.launch {
            _isInstalling.value = true
            _errorMessage.value = null
            _steps.value = defaultInstallSteps()
            _logs.value = listOf(
                "[INFO] Avvio pipeline per ${app.displayName} (${app.bundleId})",
                "[OPT] Mantieni dati: ${current.keepExistingData} • Solo firma: ${current.signOnlyExport}"
            )

            if (current.signOnlyExport) {
                val res = core.signOnlyApp(app.id)
                res.onSuccess {
                    _steps.value = _steps.value.map { step ->
                        if (step.stage == InstallStage.UPLOAD || step.stage == InstallStage.INSTALLATION) {
                            step.copy(state = StepState.DONE, message = "Saltato (esportazione IPA)")
                        } else {
                            step.copy(state = StepState.DONE, message = "Completato")
                        }
                    }
                    _logs.value = _logs.value + "[OUT] IPA firmato esportato in Download/${app.displayName}_signed.ipa"
                    _events.emit(appContext.getString(R.string.install_signed_exported))
                }.onFailure { err ->
                    _errorMessage.value = err.message
                    _logs.value = _logs.value + "[ERR] ${err.message}"
                    _events.emit(err.message ?: appContext.getString(R.string.vm_err_sign))
                }
                _isInstalling.value = false
                return@launch
            }

            val targetDeviceId = device!!.id
            var hadError = false
            core.install(app.id, targetDeviceId).collect { stepUpdate ->
                _steps.value = _steps.value.map { existing ->
                    if (existing.stage == stepUpdate.stage) stepUpdate else existing
                }
                stepUpdate.logLine?.let { line ->
                    _logs.value = _logs.value + line
                }
                if (stepUpdate.state == StepState.ERROR) {
                    hadError = true
                    _errorMessage.value = stepUpdate.message
                    _events.emit(stepUpdate.message)
                }
            }
            _isInstalling.value = false
            if (!hadError) {
                _events.emit(appContext.getString(R.string.install_completed_success))
            }
        }
    }
}
