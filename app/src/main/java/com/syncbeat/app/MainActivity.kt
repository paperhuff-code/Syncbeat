package com.syncbeat.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.syncbeat.app.ui.MainScreen
import com.syncbeat.app.ui.MainViewModel
import com.syncbeat.app.ui.theme.SyncBeatTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private var requestedNotificationOnce = false

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            viewModel.onNotificationPermissionResult(granted)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SyncBeatTheme {
                MainScreen(
                    viewModel = viewModel,
                    onRequestNotificationPermission = ::requestNotificationPermission,
                    onOpenBatterySettings = ::openBatteryOptimizationSettings,
                    onEnsureNotificationPrompt = ::promptNotificationPermissionIfNeeded,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onUiVisibilityChanged(true)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshEnvironmentState()
    }

    override fun onStop() {
        viewModel.onUiVisibilityChanged(false)
        super.onStop()
    }

    private fun promptNotificationPermissionIfNeeded() {
        if (!requestedNotificationOnce && !viewModel.uiState.value.notificationsGranted) {
            requestedNotificationOnce = true
            requestNotificationPermission()
        }
    }

    private fun requestNotificationPermission() {
        if (!viewModel.uiState.value.notificationsGranted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun openBatteryOptimizationSettings() {
        val packageUri = Uri.parse("package:$packageName")
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
        try {
            startActivity(directIntent)
            viewModel.logEvent("Opened ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS")
            return
        } catch (_: ActivityNotFoundException) {
            // Fall through to general list / app details on devices blocking direct dialog.
        } catch (_: SecurityException) {
            // Fall through to settings screen.
        }

        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        try {
            startActivity(listIntent)
            viewModel.logEvent("Opened ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS fallback")
            return
        } catch (_: ActivityNotFoundException) {
            // Fall through to app details.
        }

        val detailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        try {
            startActivity(detailsIntent)
            viewModel.logEvent("Opened ACTION_APPLICATION_DETAILS_SETTINGS fallback")
        } catch (t: Throwable) {
            viewModel.logEvent("ERROR opening battery settings: ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}
