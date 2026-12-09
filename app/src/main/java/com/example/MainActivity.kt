package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import com.example.ui.SideKickApp
import com.example.ui.theme.SideKickTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // M5: outcome notifications for the background refresh. Denied ->
        // the refresh still runs, the result notification is skipped.
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }
        val app = application as SideKickApplication
        setContent {
            SideKickTheme(darkTheme = true, dynamicColor = true) {
                SideKickApp(
                    core = app.core,
                    refreshSettingsStore = app.refreshSettingsStore,
                )
            }
        }
    }
}
