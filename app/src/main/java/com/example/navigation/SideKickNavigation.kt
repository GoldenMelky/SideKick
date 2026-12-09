package com.example.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Store
import androidx.compose.material.icons.filled.TabletMac
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material.icons.outlined.Store
import androidx.compose.material.icons.outlined.TabletMac
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.ui.graphics.vector.ImageVector
import com.example.R

object SideKickRoutes {
    const val ROUTE_DISPOSITIVO = "dispositivo"
    const val ROUTE_APP = "app"
    const val ROUTE_STORE = "store"
    const val ROUTE_INSTALLA = "installa"
    const val ROUTE_WIRELESS = "wireless"
    const val ROUTE_ACCOUNT = "account"
    const val ROUTE_EDIT_IPA = "edit_ipa/{appId}"

    fun editIpaRoute(appId: String): String = "edit_ipa/$appId"
}

enum class SideKickTab(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
) {
    DISPOSITIVO(
        route = SideKickRoutes.ROUTE_DISPOSITIVO,
        labelRes = R.string.nav_dispositivo,
        selectedIcon = Icons.Filled.TabletMac,
        unselectedIcon = Icons.Outlined.TabletMac,
        testTag = "nav_tab_dispositivo"
    ),
    APP(
        route = SideKickRoutes.ROUTE_APP,
        labelRes = R.string.nav_app,
        selectedIcon = Icons.Filled.Apps,
        unselectedIcon = Icons.Outlined.Apps,
        testTag = "nav_tab_app"
    ),
    STORE(
        route = SideKickRoutes.ROUTE_STORE,
        labelRes = R.string.nav_store,
        selectedIcon = Icons.Filled.Store,
        unselectedIcon = Icons.Outlined.Store,
        testTag = "nav_tab_store"
    ),
    INSTALLA(
        route = SideKickRoutes.ROUTE_INSTALLA,
        labelRes = R.string.nav_installa,
        selectedIcon = Icons.Filled.DownloadForOffline,
        unselectedIcon = Icons.Outlined.DownloadForOffline,
        testTag = "nav_tab_installa"
    ),
    WIRELESS(
        route = SideKickRoutes.ROUTE_WIRELESS,
        labelRes = R.string.nav_wireless,
        selectedIcon = Icons.Filled.Wifi,
        unselectedIcon = Icons.Outlined.Wifi,
        testTag = "nav_tab_wireless"
    ),
    ACCOUNT(
        route = SideKickRoutes.ROUTE_ACCOUNT,
        labelRes = R.string.nav_account,
        selectedIcon = Icons.Filled.AccountCircle,
        unselectedIcon = Icons.Outlined.AccountCircle,
        testTag = "nav_tab_account"
    )
}
