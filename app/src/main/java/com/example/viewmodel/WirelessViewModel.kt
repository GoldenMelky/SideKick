package com.example.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.Device
import com.example.core.FakeSideloadCore
import com.example.core.RefreshStatus
import com.example.core.RenewalHistoryItem
import com.example.core.SideloadCore
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class RenewalFrequency {
    EVERY_6H,
    EVERY_12H,
    EVERY_24H
}

data class WirelessUiState(
    val isLoading: Boolean = false,
    val savedDevices: List<Device> = emptyList(),
    val isScanning: Boolean = false,
    val isRefreshingNow: Boolean = false,
    val autoRenewalGlobal: Boolean = true,
    val renewalFrequency: RenewalFrequency = RenewalFrequency.EVERY_12H,
    val renewBeforeDays: Int = 2,
    val wifiOnly: Boolean = true,
    val notifyOnResult: Boolean = true,
    val history: List<RenewalHistoryItem> = emptyList(),
    val errorMessage: String? = null
)

class WirelessViewModel(
    private val core: SideloadCore,
    private val fakeCore: FakeSideloadCore
) : ViewModel() {

    private val _isScanning = MutableStateFlow(false)
    private val _isRefreshing = MutableStateFlow(false)
    private val _autoRenewalGlobal = MutableStateFlow(true)
    private val _frequency = MutableStateFlow(RenewalFrequency.EVERY_12H)
    private val _renewBeforeDays = MutableStateFlow(2)
    private val _wifiOnly = MutableStateFlow(true)
    private val _notifyOnResult = MutableStateFlow(true)
    private val _error = MutableStateFlow<String?>(null)

    private val _events = MutableSharedFlow<String>()
    val events: SharedFlow<String> = _events.asSharedFlow()

    private data class SettingsBundle(
        val scanning: Boolean,
        val refreshing: Boolean,
        val autoGlobal: Boolean,
        val freq: RenewalFrequency,
        val days: Int,
        val wifiOnly: Boolean,
        val notify: Boolean
    )

    private val settingsFlow = combine(
        _isScanning,
        _isRefreshing,
        _autoRenewalGlobal,
        _frequency,
        _renewBeforeDays
    ) { scanning, refreshing, autoGlobal, freq, days ->
        SettingsBundle(scanning, refreshing, autoGlobal, freq, days, true, true)
    }.combine(_wifiOnly) { b, wifi -> b.copy(wifiOnly = wifi) }
        .combine(_notifyOnResult) { b, notify -> b.copy(notify = notify) }

    val uiState: StateFlow<WirelessUiState> = combine(
        core.devices,
        fakeCore.renewalHistory,
        settingsFlow,
        _error
    ) { devices, history, settings, err ->
        WirelessUiState(
            isLoading = false,
            savedDevices = devices.filter { it.isPaired },
            isScanning = settings.scanning,
            isRefreshingNow = settings.refreshing,
            autoRenewalGlobal = settings.autoGlobal,
            renewalFrequency = settings.freq,
            renewBeforeDays = settings.days,
            wifiOnly = settings.wifiOnly,
            notifyOnResult = settings.notify,
            history = history,
            errorMessage = err
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = WirelessUiState(isLoading = true)
    )

    fun toggleDeviceAutoRefresh(deviceId: String, enabled: Boolean) {
        fakeCore.toggleDeviceAutoRefresh(deviceId, enabled)
    }

    fun scanNetwork() {
        viewModelScope.launch {
            _isScanning.value = true
            val found = core.scanWirelessDevices()
            _isScanning.value = false
            val onlineCount = found.count { it.isOnline }
            _events.emit("Scansione completata: $onlineCount dispositivi online trovati")
        }
    }

    fun addManualDevice(name: String, ip: String, onSuccess: () -> Unit) {
        viewModelScope.launch {
            val res = fakeCore.addManualWirelessDevice(name, ip)
            res.onSuccess { dev ->
                _events.emit("${dev.name} aggiunto ai dispositivi wireless")
                onSuccess()
            }.onFailure { err ->
                _events.emit(err.message ?: "Errore aggiunta dispositivo")
            }
        }
    }

    fun setAutoRenewalGlobal(enabled: Boolean) {
        _autoRenewalGlobal.value = enabled
    }

    fun setFrequency(freq: RenewalFrequency) {
        _frequency.value = freq
    }

    fun setRenewBeforeDays(days: Int) {
        _renewBeforeDays.value = days.coerceIn(1, 6)
    }

    fun setWifiOnly(enabled: Boolean) {
        _wifiOnly.value = enabled
    }

    fun setNotifyOnResult(enabled: Boolean) {
        _notifyOnResult.value = enabled
    }

    fun refreshNow() {
        viewModelScope.launch {
            _isRefreshing.value = true
            var failures = 0
            core.refreshAll().collect { event ->
                if (event.status == RefreshStatus.FAILED) {
                    failures++
                }
            }
            _isRefreshing.value = false
            if (failures > 0) {
                _events.emit("Rinnovo completato con $failures errori")
            } else {
                _events.emit("Controllo rinnovi completato con successo")
            }
        }
    }
}
