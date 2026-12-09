package com.example.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.background.RefreshSettingsStore
import com.example.core.Device
import com.example.core.RefreshStatus
import com.example.core.RenewalHistoryItem
import com.example.R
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

/**
 * Wireless screen state. Settings (M5.5) live in the injected
 * [RefreshSettingsStore] — persisted and shared with the background
 * worker — instead of in-memory flows, so the UI and the scheduled job
 * never diverge. Everything else is unchanged.
 */
class WirelessViewModel(
    private val core: SideloadCore,
    private val refreshSettings: RefreshSettingsStore,
    private val appContext: Context
) : ViewModel() {

    private val _isScanning = MutableStateFlow(false)
    private val _isRefreshing = MutableStateFlow(false)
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
        refreshSettings.settings
    ) { scanning, refreshing, settings ->
        SettingsBundle(
            scanning = scanning,
            refreshing = refreshing,
            autoGlobal = settings.autoRenewalEnabled,
            freq = hoursToFrequency(settings.frequencyHours),
            days = settings.renewBeforeDays,
            wifiOnly = settings.wifiOnly,
            notify = settings.notifyOnResult
        )
    }

    val uiState: StateFlow<WirelessUiState> = combine(
        core.devices,
        core.renewalHistory,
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
        viewModelScope.launch { core.setDeviceAutoRefresh(deviceId, enabled) }
    }

    fun scanNetwork() {
        viewModelScope.launch {
            _isScanning.value = true
            val found = core.scanWirelessDevices()
            _isScanning.value = false
            val onlineCount = found.count { it.isOnline }
            _events.emit(appContext.getString(R.string.wireless_scan_done, onlineCount))
        }
    }

    fun addManualDevice(name: String, ip: String, onSuccess: () -> Unit) {
        viewModelScope.launch {
            val res = core.addManualWirelessDevice(name, ip)
            res.onSuccess { dev ->
                _events.emit(appContext.getString(R.string.wireless_device_added, dev.name))
                onSuccess()
            }.onFailure { err ->
                _events.emit(err.message ?: appContext.getString(R.string.vm_err_add_device))
            }
        }
    }

    fun setAutoRenewalGlobal(enabled: Boolean) {
        viewModelScope.launch {
            refreshSettings.update { it.copy(autoRenewalEnabled = enabled) }
        }
    }

    fun setFrequency(freq: RenewalFrequency) {
        viewModelScope.launch {
            refreshSettings.update { it.copy(frequencyHours = freq.hours) }
        }
    }

    fun setRenewBeforeDays(days: Int) {
        viewModelScope.launch {
            refreshSettings.update { it.copy(renewBeforeDays = days.coerceIn(1, 6)) }
        }
    }

    fun setWifiOnly(enabled: Boolean) {
        viewModelScope.launch {
            refreshSettings.update { it.copy(wifiOnly = enabled) }
        }
    }

    fun setNotifyOnResult(enabled: Boolean) {
        viewModelScope.launch {
            refreshSettings.update { it.copy(notifyOnResult = enabled) }
        }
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
                _events.emit(appContext.getString(R.string.wireless_renew_done_errors, failures))
            } else {
                _events.emit(appContext.getString(R.string.wireless_renew_done_ok))
            }
        }
    }

    private fun hoursToFrequency(hours: Long): RenewalFrequency = when (hours) {
        6L -> RenewalFrequency.EVERY_6H
        24L -> RenewalFrequency.EVERY_24H
        else -> RenewalFrequency.EVERY_12H
    }

    private val RenewalFrequency.hours: Long
        get() = when (this) {
            RenewalFrequency.EVERY_6H -> 6L
            RenewalFrequency.EVERY_12H -> 12L
            RenewalFrequency.EVERY_24H -> 24L
        }
}
