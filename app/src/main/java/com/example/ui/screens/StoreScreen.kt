package com.example.ui.screens

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Store
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.StoreApp
import com.example.core.StoreSource
import com.example.ui.components.AppIconAvatar
import com.example.viewmodel.StoreViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * M13 + redesign: Store screen fused into the App tab.
 *
 * [StoreRoute] is the catalog tab: search bar, one flat list of apps from
 * all registered sources (Coil icons via [AppIconAvatar]) and determinate
 * download progress. Source management (add/refresh/remove) lives in the
 * separate [StoreSourcesRoute] subpage.
 *
 * All error/success messages come from the core (Italian by default) via
 * the events SharedFlow, shown in the global snackbar.
 */
@Composable
fun StoreRoute(
    viewModel: StoreViewModel,
    onShowSnackbar: (String) -> Unit,
    onManageSources: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sources by viewModel.sources.collectAsStateWithLifecycle()
    val catalogs by viewModel.catalogs.collectAsStateWithLifecycle()
    val refreshingId by viewModel.refreshingSourceId.collectAsStateWithLifecycle()
    val downloadingAppId by viewModel.downloadingAppId.collectAsStateWithLifecycle()
    val downloadProgress by viewModel.downloadProgress.collectAsStateWithLifecycle()

    // Forward core/VM events (already localized) to the global snackbar.
    LaunchedEffect(Unit) {
        viewModel.events.collect { onShowSnackbar(it) }
    }

    // Auto-refresh every source once per screen session so the tab shows
    // content immediately after the first visit.
    val autoRefreshed = remember { mutableSetOf<String>() }
    LaunchedEffect(sources.map { it.id }) {
        sources.forEach { source ->
            if (source.id !in autoRefreshed) {
                autoRefreshed += source.id
                viewModel.refresh(source.id)
            }
        }
    }

    var searchQuery by remember { mutableStateOf("") }

    // Flat catalog across sources, filtered by the search query.
    val allApps = sources.flatMap { source ->
        catalogs[source.id].orEmpty().map { source.name to it }
    }.filter { (_, app) ->
        searchQuery.isBlank() ||
            app.name.contains(searchQuery, ignoreCase = true) ||
            app.bundleId.contains(searchQuery, ignoreCase = true)
    }
    val anyCatalogLoaded = catalogs.values.any { it != null }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        // Header: title + source management entry point.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Store,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Text(
                text = stringResource(R.string.nav_store),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = onManageSources,
                modifier = Modifier.testTag("store_manage_sources")
            ) {
                Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = stringResource(R.string.store_manage_sources)
                )
            }
        }

        // Search bar (filters by name and bundle id).
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            label = { Text(stringResource(R.string.store_search_hint)) },
            singleLine = true,
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("store_search_field")
        )

        when {
            sources.isEmpty() -> Card(
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.store_empty_sources),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("store_empty_sources")
                    )
                    TextButton(
                        onClick = onManageSources,
                        modifier = Modifier.testTag("store_go_sources")
                    ) {
                        Text(stringResource(R.string.store_manage_sources))
                    }
                }
            }

            allApps.isEmpty() && anyCatalogLoaded -> Text(
                text = if (searchQuery.isBlank()) {
                    stringResource(R.string.store_apps_none)
                } else {
                    stringResource(R.string.store_no_results)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 12.dp)
            )

            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(
                    items = allApps,
                    key = { (_, app) -> app.id }
                ) { (sourceName, app) ->
                    StoreAppRow(
                        app = app,
                        sourceName = sourceName,
                        isDownloading = downloadingAppId == app.id,
                        downloadProgress = if (downloadingAppId == app.id) downloadProgress else -1f,
                        onDownload = { viewModel.download(app) }
                    )
                }
            }
        }
    }
}

/**
 * Source management subpage: list sources, add/remove them and refresh a
 * catalog manually. Reached from the Store tab header (gear icon).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StoreSourcesRoute(
    viewModel: StoreViewModel,
    onShowSnackbar: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sources by viewModel.sources.collectAsStateWithLifecycle()
    val catalogs by viewModel.catalogs.collectAsStateWithLifecycle()
    val refreshingId by viewModel.refreshingSourceId.collectAsStateWithLifecycle()
    val downloadingId by viewModel.downloadingAppId.collectAsStateWithLifecycle()
    val downloadProgress by viewModel.downloadProgress.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        viewModel.events.collect { onShowSnackbar(it) }
    }

    var showAddDialog by remember { mutableStateOf(false) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.store_sources_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back)
                        )
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAddDialog = true },
                modifier = Modifier.testTag("store_add_fab")
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = stringResource(R.string.store_add_source)
                )
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (sources.isEmpty()) {
                item {
                    Card(
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer
                        )
                    ) {
                        Text(
                            text = stringResource(R.string.store_empty_sources),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp)
                                .testTag("store_empty_sources")
                        )
                    }
                }
            }

            sources.forEach { source ->
                item(key = "source_${source.id}") {
                    StoreSourceCard(
                        source = source,
                        apps = catalogs[source.id],
                        isRefreshing = refreshingId == source.id,
                        downloadingAppId = downloadingId,
                        downloadProgress = downloadProgress,
                        onRefresh = { viewModel.refresh(source.id) },
                        onRemove = { viewModel.removeSource(source.id) },
                        onDownload = { app -> viewModel.download(app) }
                    )
                }
            }
        }
    }

    if (showAddDialog) {
        AddSourceDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { name, url ->
                viewModel.addSource(name, url)
                showAddDialog = false
            }
        )
    }
}

/** One source: name/URL header, refresh + remove actions, app catalog. */
@Composable
private fun StoreSourceCard(
    source: StoreSource,
    /** Null until the first successful refresh. */
    apps: List<StoreApp>?,
    isRefreshing: Boolean,
    downloadingAppId: String?,
    downloadProgress: Float,
    onRefresh: () -> Unit,
    onRemove: () -> Unit,
    onDownload: (StoreApp) -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("store_source_${source.id}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = source.name,
                        style = MaterialTheme.typography.titleMedium,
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
                IconButton(
                    onClick = onRefresh,
                    enabled = !isRefreshing,
                    modifier = Modifier.testTag("store_refresh_${source.id}")
                ) {
                    if (isRefreshing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = stringResource(R.string.store_refresh)
                        )
                    }
                }
                IconButton(
                    onClick = onRemove,
                    modifier = Modifier.testTag("store_remove_${source.id}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = stringResource(R.string.store_remove_source)
                    )
                }
            }

            when {
                apps == null -> Unit // catalog not fetched yet: header only
                apps.isEmpty() -> Text(
                    text = stringResource(R.string.store_apps_none),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                else -> {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    apps.forEach { app ->
                        StoreAppRow(
                            app = app,
                            sourceName = source.name,
                            isDownloading = downloadingAppId == app.id,
                            downloadProgress = downloadProgress,
                            onDownload = { onDownload(app) }
                        )
                    }
                }
            }
        }
    }
}

/**
 * One catalog entry (redesign): remote icon + name/meta + download action.
 * While downloading, a determinate ring shows the real percentage when the
 * server declared a content length.
 */
@Composable
private fun StoreAppRow(
    app: StoreApp,
    sourceName: String,
    isDownloading: Boolean,
    downloadProgress: Float,
    onDownload: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Remote icon via Coil; AppIconAvatar falls back to initials when
        // the index does not declare an icon or the download fails.
        AppIconAvatar(
            displayName = app.name,
            iconUri = app.iconUrl.takeIf { it.isNotBlank() }?.let { Uri.parse(it) },
            accentIndex = app.id.hashCode(),
            size = 48.dp
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = app.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            // Version, size and originating source (when declared).
            val meta = listOf(app.version, sizeLabel(app.sizeBytes), sourceName)
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
            if (meta.isNotEmpty()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (isDownloading) {
            // Determinate ring + percentage when progress is known.
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 3.dp,
                    progress = { downloadProgress.coerceIn(0f, 1f) },
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
                if (downloadProgress >= 0f) {
                    Text(
                        text = "${(downloadProgress.coerceIn(0f, 1f) * 100).toInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            Button(
                onClick = onDownload,
                modifier = Modifier.testTag("store_download_${app.id}")
            ) {
                Icon(
                    imageVector = Icons.Filled.Download,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.store_download))
            }
        }
    }
}

/** "12.3 MB" when the index declared a size, else "". */
@Composable
private fun sizeLabel(sizeBytes: Long): String {
    if (sizeBytes <= 0L) return ""
    return stringResource(R.string.store_app_size, sizeBytes / (1024.0 * 1024.0))
}

/** Name + URL form for a new source. Empty name = use the URL. */
@Composable
private fun AddSourceDialog(
    onDismiss: () -> Unit,
    onConfirm: (name: String, url: String) -> Unit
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
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("store_dialog_name")
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(R.string.store_source_url)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("store_dialog_url")
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name, url.trim()) },
                enabled = url.isNotBlank(),
                modifier = Modifier.testTag("store_dialog_confirm")
            ) {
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

// ---------------------------------------------------------------------------
// Previews (static sample data; the Route itself needs a live ViewModel).
// ---------------------------------------------------------------------------

@Preview
@Composable
private fun StoreSourceCardPreview() {
    MaterialTheme {
        StoreSourceCard(
            source = StoreSource(
                id = "src-demo",
                name = "Community Repo",
                url = "https://example.com/apps.json"
            ),
            apps = listOf(
                StoreApp(
                    id = "sa-1",
                    sourceId = "src-demo",
                    sourceName = "Community Repo",
                    name = "Delta",
                    version = "1.2.3",
                    bundleId = "com.example.delta",
                    iconUrl = "",
                    downloadUrl = "https://example.com/delta.ipa",
                    sha256 = "",
                    sizeBytes = 25L * 1024 * 1024
                )
            ),
            isRefreshing = false,
            downloadingAppId = null,
            downloadProgress = -1f,
            onRefresh = {},
            onRemove = {},
            onDownload = {}
        )
    }
}