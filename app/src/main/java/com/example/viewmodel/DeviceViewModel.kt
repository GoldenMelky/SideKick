package com.example.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.Device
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
}
