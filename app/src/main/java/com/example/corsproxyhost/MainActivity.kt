package com.example.corsproxyhost

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableIntStateOf
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private val resumeTick = mutableIntStateOf(0)

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val settings = AppSettings(this)
        settings.ensureSecret()
        settings.ensureFwdPassword()
        if (settings.secretVisible && !settings.allowScreenshots) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }
        requestNotificationPermissionOnce(settings)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    MainScreen(settings = settings, resumeTick = resumeTick.intValue)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Lets the screen re-read state that can change outside the app, e.g. battery optimization.
        resumeTick.intValue++
    }

    private fun requestNotificationPermissionOnce(settings: AppSettings) {
        if (Build.VERSION.SDK_INT < 33 || settings.notificationPermissionAsked) return
        settings.notificationPermissionAsked = true
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
