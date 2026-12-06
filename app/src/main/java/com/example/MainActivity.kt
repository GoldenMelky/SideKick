package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.example.ui.SideKickApp
import com.example.ui.theme.SideKickTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SideKickTheme(darkTheme = true, dynamicColor = true) {
                SideKickApp(core = (application as SideKickApplication).core)
            }
        }
    }
}
