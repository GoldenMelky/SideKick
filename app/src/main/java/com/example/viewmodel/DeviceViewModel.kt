package com.example.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.Device
import com.example.core.InstalledApp
import com.example.core.SimulationControls
import com.example.core.SideloadCore
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface DeviceUiState {
    data object Loading : DeviceUiState
    data object Empty : DeviceUiState
    data class Error(val message: String) : DeviceUiState
    data class Connected(
        val device: Device,
        val isPairingInProgress: Boolean = false,
        val isDetailsExpanded: Boolean = false
    ) : DeviceUiState
}

/**
 * M8: stato della sezione "App installate" della schermata Dispositivo.
 * La lista è sempre letta dal dispositivo (installation_proxy); `apps` è
 * vuota finché non arriva un caricamento riuscito.
 */
data class InstalledAppsUiState(
    val isLoading: Boolean = false,
    val isUninstalling: Boolean = false,
    val apps: List<InstalledApp> = emptyList(),
    val selectedBundleIds: Set<String> = emptySet(),
    val showSystemApps: Boolean = false,
    val lastError: String? = null
)

class DeviceViewModel(
    private val core: SideloadCore,
    private val sim: SimulationControls? = core as? SimulationControls
) : ViewModel() {

    private val _isPairing = MutableStateFlow(false)
    private val _detailsExpanded = MutableStateFlow(false)
    private val _forcedError = MutableStateFlow<String?>(null)
    private val _events = MutableSharedFlow<String>()
    val events: SharedFlow<String> = _events.asSharedFlow()

    val uiState: StateFlow<DeviceUiState> = kotlinx.coroutines.flow.combine(
        core.devices,
        _isPairing,
        _detailsExpanded,
        _forcedError
    ) { devices, pairing, expanded, forcedErr ->
        if (forcedErr != null) {
            DeviceUiState.Error(forcedErr)
        } else {
            val activeUsb = devices.firstOrNull { it.isConnected }
            if (activeUsb == null) {
                DeviceUiState.Empty
            } else {
                DeviceUiState.Connected(
                    device = activeUsb,
                    isPairingInProgress = pairing,
                    isDetailsExpanded = expanded
                )
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DeviceUiState.Loading
    )

    val usbPermissionState: StateFlow<Boolean> = core.devices
        .map { list -> list.firstOrNull { it.isConnected }?.usbPermissionGranted ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun toggleDetailsExpanded() {
        _detailsExpanded.value = !_detailsExpanded.value
    }

    fun pairDevice(deviceId: String) {
        viewModelScope.launch {
            _isPairing.value = true
            val result = core.pair(deviceId)
            _isPairing.value = false
            result.onSuccess {
                _events.emit("Dispositivo associato con successo!")
            }.onFailure { err ->
                _events.emit(err.message ?: "Errore durante l'associazione")
            }
        }
    }

    fun disconnectDevice(deviceId: String) {
        viewModelScope.launch { core.disconnectDevice(deviceId) }
    }

    fun simulateConnect(paired: Boolean = true, devMode: Boolean = true) {
        _forcedError.value = null
        sim?.simulateUsbConnect(paired = paired, devMode = devMode)
    }

    fun simulateError() {
        _forcedError.value = "Impossibile aprire l'interfaccia usbmuxd sul bus USB OTG. Controlla il cavo e riprova."
    }

    fun clearErrorAndRetry() {
        _forcedError.value = null
        sim?.simulateUsbConnect(paired = true, devMode = true)
    }

    fun markDeveloperModeEnabled(deviceId: String) {
        viewModelScope.launch {
            core.revealDeveloperMode(deviceId).onFailure { err ->
                _events.emit(err.message ?: "Impossibile attivare la Modalità sviluppatore")
            }
        }
    }

    // ---- M8: gestione app sul dispositivo (elenco + disinstallazione) ----

    private val _appsState = MutableStateFlow(InstalledAppsUiState())
    val appsState: StateFlow<InstalledAppsUiState> = _appsState.asStateFlow()

    /** Carica (o ricarica) l'elenco delle app installate sul dispositivo. */
    fun loadInstalledApps(deviceId: String) {
        val current = _appsState.value
        if (current.isLoading || current.isUninstalling) return
        viewModelScope.launch {
            _appsState.value = current.copy(isLoading = true, lastError = null)
            val result = core.listInstalledApps(deviceId, _appsState.value.showSystemApps)
            _appsState.value = result.fold(
                onSuccess = { apps ->
                    _appsState.value.copy(
                        isLoading = false,
                        apps = apps,
                        selectedBundleIds = emptySet(),
                        lastError = null
                    )
                },
                onFailure = { err ->
                    _appsState.value.copy(isLoading = false, lastError = err.message)
                }
            )
        }
    }

    /** Cambia il filtro app di sistema e ricarica l'elenco. */
    fun setShowSystemApps(deviceId: String, show: Boolean) {
        _appsState.value = _appsState.value.copy(showSystemApps = show)
        loadInstalledApps(deviceId)
    }

    fun toggleAppSelection(bundleId: String) {
        val current = _appsState.value.selectedBundleIds
        _appsState.value = _appsState.value.copy(
            selectedBundleIds = if (bundleId in current) current - bundleId else current + bundleId
        )
    }

    /** Disinstalla una per una le app selezionate, poi ricarica l'elenco. */
    fun uninstallSelectedApps(deviceId: String) {
        val selected = _appsState.value.selectedBundleIds.toList()
        if (selected.isEmpty() || _appsState.value.isUninstalling) return
        viewModelScope.launch {
            _appsState.value = _appsState.value.copy(isUninstalling = true)
            var done = 0
            var firstError: String? = null
            for (bundleId in selected) {
                core.uninstallApp(deviceId, bundleId)
                    .onSuccess { done++ }
                    .onFailure { err -> if (firstError == null) firstError = err.message }
            }
            _appsState.value = _appsState.value.copy(
                isUninstalling = false,
                selectedBundleIds = emptySet()
            )
            if (done > 0) {
                _events.emit(if (done == 1) "App disinstallata." else "$done app disinstallate.")
            }
            firstError?.let { _events.emit(it) }
            loadInstalledApps(deviceId)
        }
    }
}
