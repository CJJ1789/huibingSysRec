package com.micloop.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import ui.feice.mochi.basic.MochiToastHost
import ui.feice.mochi.basic.rememberMochiToastState
import ui.feice.mochi.navigation.MochiNavHost
import ui.feice.mochi.navigation.rememberMochiNavigator
import ui.feice.mochi.utils.mochiEnableEdgeToEdge

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        mochiEnableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { AppRoot() }
    }
}

@Composable
fun AppRoot() {
    val context = LocalContext.current
    val state = remember { AppState(context) }
    val toast = rememberMochiToastState()
    val nav = rememberMochiNavigator("home")

    val postNotificationPermission = rememberLauncherForNotificationPermission()

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            postNotificationPermission()
        }
    }

    // 一次性提示（AppState.notice → Mochi Toast）
    LaunchedEffect(state.notice) {
        val msg = state.notice
        if (msg != null) {
            toast.show(msg)
            state.notice = null
        }
    }

    AppTheme(state) {
        Box(Modifier.fillMaxSize()) {
            MochiNavHost(nav) { route ->
                when (route) {
                    "pick/target" -> AppPickerScreen(state, target = true)
                    "pick/source" -> AppPickerScreen(state, target = false)
                    "logs" -> LogScreen(state)
                    else -> HomeScreen(state, nav)
                }
            }
            MochiToastHost(state = toast)
        }
    }
}

@Composable
private fun rememberLauncherForNotificationPermission(): () -> Unit {
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = {},
    )
    return {
        try {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } catch (_: Throwable) {
        }
    }
}