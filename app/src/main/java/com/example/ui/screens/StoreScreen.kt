package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Store
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.example.viewmodel.StoreViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * M13: Store screen — community JSON sources (AltStore / Scarlet style).
 *
 * Flow: add a source URL -> refresh the catalog (the core downloads and
 * parses the index) -> tap Download on an app (the core streams it,
 * verifies the sha256 when the index declares one, and imports the IPA
 * into the library with provenance in `store-origin.json`).
 *
 * All error/success messages come from the core (Italian by default) via
 * the events SharedFlow, shown in the global snackbar.
 */
@Composable
fun StoreRoute(
    viewModel: StoreViewModel,
    onShowSnackbar: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val sources by viewModel.sources.collectAsStateWithLifecycle()
    val catalogs by viewModel.catalogs.collectAsStateWithLifecycle()
    val refreshingId by viewModel.refreshingSourceId.collectAsStateWithLifecycle()
    val downloadingId by viewModel.downloadingAppId.collectAsStateWithLifecycle()

    // Forward core/VM events (already localized) to the global snackbar.
    LaunchedEffect(Unit) {
        viewModel.events.collect { onShowSnackbar(it) }
    }

    var showAddDialog by remember { mutableStateOf(false) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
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
            item {
                // Screen header, same visual language as the other screens.
                Row(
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
                        style = MaterialTheme.typography.headlineMedium
                    )
                }
            }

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
                            isDownloading = downloadingAppId == app.id,
                            onDownload = { onDownload(app) }
                        )
                    }
                }
            }
        }
    }
}

/** One catalog entry: name + version/size line + download button. */
@Composable
private fun StoreAppRow(
    app: StoreApp,
    isDownloading: Boolean,
    onDownload: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = app.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            // Version and size (when the index declares them).
            val meta = listOf(app.version, sizeLabel(app.sizeBytes))
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
            if (meta.isNotEmpty()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        if (isDownloading) {
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 2.dp
            )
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
            onRefresh = {},
            onRemove = {},
            onDownload = {}
        )
    }
}
