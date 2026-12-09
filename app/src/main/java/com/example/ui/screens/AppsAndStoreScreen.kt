package com.example.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Store
import androidx.compose.material3.Icon
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.example.R
import com.example.viewmodel.AppsViewModel
import com.example.viewmodel.StoreViewModel

/**
 * Item 3: Apps + Store fused into a single top-level tab with a Material 3
 * TabRow ("App" / "Store"). Tab 0 reuses the existing library screen
 * (Scaffold + FAB intact); tab 1 is the redesigned store catalog. Source
 * management opens as a separate subpage via [onManageSources].
 */
@Composable
fun AppsAndStoreRoute(
    appsViewModel: AppsViewModel,
    storeViewModel: StoreViewModel,
    onEditApp: (String) -> Unit,
    onInstallOrRefreshApp: (String) -> Unit,
    onManageSources: () -> Unit,
    onShowSnackbar: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    // Tab selection survives configuration changes and tab re-navigation.
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    Column(
        modifier = modifier.fillMaxSize()
    ) {
        TabRow(
            selectedTabIndex = selectedTab,
            modifier = Modifier.testTag("apps_store_tab_row")
        ) {
            Tab(
                selected = selectedTab == 0,
                onClick = { selectedTab = 0 },
                icon = { Icon(Icons.Filled.Apps, contentDescription = null) },
                text = { Text(stringResource(R.string.nav_app), maxLines = 1) },
                modifier = Modifier.testTag("apps_store_tab_library")
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { selectedTab = 1 },
                icon = { Icon(Icons.Filled.Store, contentDescription = null) },
                text = { Text(stringResource(R.string.nav_store), maxLines = 1) },
                modifier = Modifier.testTag("apps_store_tab_store")
            )
        }

        when (selectedTab) {
            0 -> AppLibraryRoute(
                viewModel = appsViewModel,
                onEditApp = onEditApp,
                onInstallOrRefreshApp = onInstallOrRefreshApp,
                onShowSnackbar = onShowSnackbar
            )
            else -> StoreRoute(
                viewModel = storeViewModel,
                onShowSnackbar = onShowSnackbar,
                onManageSources = onManageSources
            )
        }
    }
}