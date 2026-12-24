package com.syncbeat.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.syncbeat.app.ui.MainScreen
import com.syncbeat.app.ui.MainViewModel
import com.syncbeat.app.ui.theme.SyncBeatTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SyncBeatTheme {
                MainScreen(viewModel = viewModel)
            }
        }
    }

    override fun onDestroy() {
        // Keep capture alive across app switching and configuration changes;
        // tear down immediately when the user closes/finishes the app.
        if (isFinishing) {
            viewModel.teardown()
        }
        super.onDestroy()
    }
}
