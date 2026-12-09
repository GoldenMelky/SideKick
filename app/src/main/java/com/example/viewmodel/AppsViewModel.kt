package com.example.viewmodel

import android.net.Uri
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.Device
import com.example.core.IpaApp
import com.example.core.IpaEdits
import com.example.R
import com.example.core.SideloadCore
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

sealed interface AppsUiState {
    data object Loading : AppsUiState
    data object Empty : AppsUiState
    data class Error(val message: String) : AppsUiState
    data class Success(
        val apps: List<IpaApp>,
        val activeCount: Int,
        val isImporting: Boolean = false,
        val busyAppId: String? = null,
        /** M11: bundle ID -> names of the devices really having the app. */
        val installedDevicesByBundle: Map<String, List<String>> = emptyMap()
    ) : AppsUiState
}

class AppsViewModel(
    private val core: SideloadCore,
    private val appContext: Context
) : ViewModel() {

    private val _isImporting = MutableStateFlow(false)
    private val _busyAppId = MutableStateFlow<String?>(null)

    /** The app a long-running operation is working on, or null. */
    val busyAppId: StateFlow<String?> = _busyAppId.asStateFlow()
    private val _errorBanner = MutableStateFlow<String?>(null)
    private val _showActiveLimitDialog = MutableStateFlow(false)
    val showActiveLimitDialog: StateFlow<Boolean> = _showActiveLimitDialog.asStateFlow()

    private val _snackbarMessages = MutableSharedFlow<String>()
    val snackbarMessages: SharedFlow<String> = _snackbarMessages.asSharedFlow()

    val uiState: StateFlow<AppsUiState> = combine(
        core.apps,
        _isImporting,
        _busyAppId,
        _errorBanner,
        combine(core.installedBundles, core.devices) { installed, devices ->
            installed to devices
        }
    ) { apps, importing, busyId, err, installedPair ->
        when {
            err != null -> AppsUiState.Error(err)
            apps.isEmpty() -> AppsUiState.Empty
            else -> AppsUiState.Success(
                apps = apps,
                activeCount = apps.count { it.isActive },
                isImporting = importing,
                busyAppId = busyId,
                installedDevicesByBundle = installedDeviceNames(
                    installedPair.first,
                    installedPair.second
                )
            )
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AppsUiState.Loading
    )

    /**
     * M11: maps the core's per-device cache (UDID -> bundle IDs) to
     * bundle ID -> device display names, for the library badges.
     */
    private fun installedDeviceNames(
        installed: Map<String, Set<String>>,
        devices: List<Device>
    ): Map<String, List<String>> {
        val result = mutableMapOf<String, MutableList<String>>()
        for ((udid, bundles) in installed) {
            val device = devices.firstOrNull { it.udid == udid || it.id == udid } ?: continue
            for (bundle in bundles) {
                result.getOrPut(bundle) { mutableListOf() }.add(device.name)
            }
        }
        return result
    }

    fun dismissLimitDialog() {
        _showActiveLimitDialog.value = false
    }

    fun importIpa(uri: Uri) {
        viewModelScope.launch {
            _isImporting.value = true
            val result = core.importIpa(uri)
            _isImporting.value = false
            result.onSuccess { app ->
                _snackbarMessages.emit("${app.displayName} importata nella libreria")
            }.onFailure { err ->
                _snackbarMessages.emit(err.message ?: appContext.getString(R.string.vm_err_import_ipa))
            }
        }
    }

    fun toggleAppActive(appId: String, active: Boolean) {
        viewModelScope.launch {
            val result = core.setAppActive(appId, active)
            result.onFailure {
                _showActiveLimitDialog.value = true
            }
        }
    }

    fun signApp(appId: String) {
        viewModelScope.launch {
            _busyAppId.value = appId
            val result = core.signOnlyApp(appId)
            _busyAppId.value = null
            result.onSuccess { app ->
                _snackbarMessages.emit("${app.displayName} firmata con successo")
            }.onFailure { err ->
                _snackbarMessages.emit(err.message ?: appContext.getString(R.string.vm_err_sign_ipa))
            }
        }
    }

    fun deleteApp(appId: String) {
        viewModelScope.launch {
            core.deleteApp(appId).onSuccess {
                _snackbarMessages.emit(appContext.getString(R.string.apps_removed))
            }.onFailure { err ->
                _snackbarMessages.emit(err.message ?: appContext.getString(R.string.vm_err_remove_app))
            }
        }
    }

    fun getAppById(appId: String): IpaApp? {
        return core.apps.value.find { it.id == appId }
    }

    fun saveAppEdits(appId: String, edits: IpaEdits, onSaved: () -> Unit) {
        viewModelScope.launch {
            _busyAppId.value = appId
            val result = core.editIpa(appId, edits)
            _busyAppId.value = null
            result.onSuccess { updated ->
                _snackbarMessages.emit(appContext.getString(R.string.apps_edits_saved, updated.displayName))
                onSaved()
            }.onFailure { err ->
                _snackbarMessages.emit(err.message ?: appContext.getString(R.string.vm_err_save_edits))
            }
        }
    }

    fun restoreOriginalApp(appId: String, onRestored: (IpaApp) -> Unit) {
        viewModelScope.launch {
            core.resetAppToOriginal(appId).onSuccess { restored ->
                onRestored(restored)
                _snackbarMessages.emit(appContext.getString(R.string.apps_params_restored))
            }.onFailure { err ->
                _snackbarMessages.emit(err.message ?: appContext.getString(R.string.vm_err_restore_app))
            }
        }
    }

    fun clearError() {
        _errorBanner.value = null
    }
}
