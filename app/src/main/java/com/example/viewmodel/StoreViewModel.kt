package com.example.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.core.SideloadCore
import com.example.core.StoreApp
import com.example.core.StoreSource
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * M13: state for the Store screen — registered sources, the catalog
 * (app list) of each source after a refresh, and the in-flight
 * refresh/download operations. User-facing strings come from the core
 * (Italian by default) or from the resources below.
 */
class StoreViewModel(
    private val core: SideloadCore,
    private val appContext: Context
) : ViewModel() {

    /** Registered sources (persisted by the core). */
    val sources: StateFlow<List<StoreSource>> = core.storeSources

    /** Latest catalog per source id; present only after a successful refresh. */
    private val _catalogs = MutableStateFlow<Map<String, List<StoreApp>>>(emptyMap())
    val catalogs: StateFlow<Map<String, List<StoreApp>>> = _catalogs.asStateFlow()

    /** Source whose index is being fetched right now (null when idle). */
    private val _refreshingSourceId = MutableStateFlow<String?>(null)
    val refreshingSourceId: StateFlow<String?> = _refreshingSourceId.asStateFlow()

    /** App being downloaded right now (null when idle). */
    private val _downloadingAppId = MutableStateFlow<String?>(null)
    val downloadingAppId: StateFlow<String?> = _downloadingAppId.asStateFlow()

    /** 0f..1f progress of the in-flight download (-1f = unknown). */
    private val _downloadProgress = MutableStateFlow(-1f)
    val downloadProgress: StateFlow<Float> = _downloadProgress.asStateFlow()

    private val _events = MutableSharedFlow<String>()
    val events: SharedFlow<String> = _events.asSharedFlow()

    /** Adds a source; the catalog must then be fetched with [refresh]. */
    fun addSource(name: String, url: String) {
        viewModelScope.launch {
            core.addStoreSource(name, url)
                .onSuccess { source ->
                    _events.emit(appContext.getString(R.string.store_source_added, source.name))
                }
                .onFailure { err ->
                    _events.emit(err.message ?: appContext.getString(R.string.core_err_internal))
                }
        }
    }

    /** Removes a source and drops its cached catalog. */
    fun removeSource(id: String) {
        viewModelScope.launch {
            core.removeStoreSource(id)
                .onSuccess {
                    _catalogs.value = _catalogs.value - id
                    _events.emit(appContext.getString(R.string.store_source_removed))
                }
                .onFailure { err ->
                    _events.emit(err.message ?: appContext.getString(R.string.core_err_internal))
                }
        }
    }

    /** Fetches + parses the source index into the catalog state. */
    fun refresh(sourceId: String) {
        viewModelScope.launch {
            _refreshingSourceId.value = sourceId
            core.refreshStoreSource(sourceId)
                .onSuccess { apps ->
                    _catalogs.value = _catalogs.value + (sourceId to apps)
                }
                .onFailure { err ->
                    _events.emit(err.message ?: appContext.getString(R.string.core_err_internal))
                }
            _refreshingSourceId.value = null
        }
    }

    /** Downloads the app (sha256-checked by the core) into the IPA library. */
    fun download(app: StoreApp) {
        viewModelScope.launch {
            _downloadingAppId.value = app.id
            _downloadProgress.value = -1f
            // Progress variant: the callback runs on the IO thread, but
            // MutableStateFlow.value is thread-safe, so no extra hop needed.
            core.downloadStoreAppWithProgress(app) { fraction ->
                _downloadProgress.value = fraction
            }
                .onSuccess { imported ->
                    _events.emit(
                        appContext.getString(R.string.store_imported, imported.displayName)
                    )
                }
                .onFailure { err ->
                    _events.emit(err.message ?: appContext.getString(R.string.core_err_internal))
                }
            _downloadingAppId.value = null
            _downloadProgress.value = -1f
        }
    }
}
