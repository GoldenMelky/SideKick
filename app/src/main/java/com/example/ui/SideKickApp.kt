package com.example.ui

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.background.RefreshSettingsStore
import com.example.core.SideloadCore
import com.example.navigation.SideKickRoutes
import com.example.navigation.SideKickTab
import com.example.ui.screens.AccountRoute
import com.example.ui.screens.AppsAndStoreRoute
import com.example.ui.screens.DispositivoRoute
import com.example.ui.screens.EditIpaRoute
import com.example.ui.screens.InstallaRoute
import com.example.ui.screens.StoreSourcesRoute
import com.example.ui.screens.WirelessRoute
import com.example.viewmodel.AccountViewModel
import com.example.viewmodel.AppsViewModel
import com.example.viewmodel.DeviceViewModel
import com.example.viewmodel.InstallViewModel
import com.example.viewmodel.StoreViewModel
import com.example.viewmodel.WirelessViewModel
import kotlinx.coroutines.launch

@Composable
fun SideKickApp(
    core: SideloadCore,
    refreshSettingsStore: RefreshSettingsStore,
    modifier: Modifier = Modifier
) {
    // M10 i18n: application context lets the ViewModels resolve snackbar
    // and error strings from resources (system locale).
    val appContext = LocalContext.current.applicationContext
    val factory = remember(core, appContext) {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return when {
                    modelClass.isAssignableFrom(DeviceViewModel::class.java) ->
                        DeviceViewModel(core, appContext) as T
                    modelClass.isAssignableFrom(AppsViewModel::class.java) ->
                        AppsViewModel(core, appContext) as T
                    modelClass.isAssignableFrom(InstallViewModel::class.java) ->
                        InstallViewModel(core, appContext) as T
                    modelClass.isAssignableFrom(WirelessViewModel::class.java) ->
                        WirelessViewModel(core, refreshSettingsStore, appContext) as T
                    modelClass.isAssignableFrom(AccountViewModel::class.java) ->
                        AccountViewModel(core, appContext) as T
                    modelClass.isAssignableFrom(StoreViewModel::class.java) ->
                        StoreViewModel(core, appContext) as T
                    else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            }
        }
    }

    val deviceViewModel: DeviceViewModel = viewModel(factory = factory)
    val appsViewModel: AppsViewModel = viewModel(factory = factory)
    val installViewModel: InstallViewModel = viewModel(factory = factory)
    val wirelessViewModel: WirelessViewModel = viewModel(factory = factory)
    val accountViewModel: AccountViewModel = viewModel(factory = factory)
    val storeViewModel: StoreViewModel = viewModel(factory = factory)

    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    val isTopLevelRoute = SideKickTab.entries.any { tab ->
        currentDestination?.hierarchy?.any { it.route == tab.route } == true
    }

    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val showSnackbar: (String) -> Unit = { message ->
        coroutineScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    fun navigateToTab(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val useNavRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useNavRail && isTopLevelRoute) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        SideKickTab.entries.forEach { tab ->
                            val selected = currentDestination?.hierarchy?.any {
                                it.route == tab.route
                            } == true
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateToTab(tab.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = {
                                    Text(
                                        text = stringResource(tab.labelRes),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavRail && isTopLevelRoute) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxHeight()
                    ) {
                        SideKickTab.entries.forEach { tab ->
                            val selected = currentDestination?.hierarchy?.any {
                                it.route == tab.route
                            } == true
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateToTab(tab.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = {
                                    Text(
                                        text = stringResource(tab.labelRes),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }

                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    NavHost(
                        navController = navController,
                        startDestination = SideKickRoutes.ROUTE_DISPOSITIVO
                    ) {
                        composable(SideKickRoutes.ROUTE_DISPOSITIVO) {
                            DispositivoRoute(
                                viewModel = deviceViewModel,
                                onShowSnackbar = showSnackbar
                            )
                        }
                        composable(SideKickRoutes.ROUTE_APP) {
                            // Item 3: Apps + Store fused tab (TabRow inside).
                            AppsAndStoreRoute(
                                appsViewModel = appsViewModel,
                                storeViewModel = storeViewModel,
                                onEditApp = { appId ->
                                    navController.navigate(SideKickRoutes.editIpaRoute(appId))
                                },
                                onInstallOrRefreshApp = { appId ->
                                    installViewModel.selectApp(appId)
                                    navigateToTab(SideKickRoutes.ROUTE_INSTALLA)
                                },
                                onManageSources = {
                                    navController.navigate(SideKickRoutes.ROUTE_STORE_SOURCES)
                                },
                                onShowSnackbar = showSnackbar
                            )
                        }
                        composable(SideKickRoutes.ROUTE_STORE_SOURCES) {
                            // Store source management subpage (item 2).
                            StoreSourcesRoute(
                                viewModel = storeViewModel,
                                onShowSnackbar = showSnackbar,
                                onBack = { navController.popBackStack() }
                            )
                        }
                        composable(SideKickRoutes.ROUTE_INSTALLA) {
                            InstallaRoute(
                                viewModel = installViewModel,
                                onShowSnackbar = showSnackbar
                            )
                        }
                        composable(SideKickRoutes.ROUTE_WIRELESS) {
                            WirelessRoute(
                                viewModel = wirelessViewModel,
                                onShowSnackbar = showSnackbar
                            )
                        }
                        composable(SideKickRoutes.ROUTE_ACCOUNT) {
                            AccountRoute(
                                viewModel = accountViewModel,
                                onShowSnackbar = showSnackbar
                            )
                        }
                        composable(
                            route = SideKickRoutes.ROUTE_EDIT_IPA,
                            arguments = listOf(
                                navArgument("appId") { type = NavType.StringType }
                            )
                        ) { backStackEntry ->
                            val appId = backStackEntry.arguments?.getString("appId") ?: ""
                            EditIpaRoute(
                                appId = appId,
                                viewModel = appsViewModel,
                                onBack = { navController.popBackStack() }
                            )
                        }
                    }
                }
            }
        }
    }
}
