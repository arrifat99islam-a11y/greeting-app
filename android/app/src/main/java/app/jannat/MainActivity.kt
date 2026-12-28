package app.jannat

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.jannat.service.HostHub
import app.jannat.service.HostPhase
import app.jannat.service.HostService
import app.jannat.ui.EntryScreen
import app.jannat.ui.HostScreen
import app.jannat.ui.JannatTheme
import app.jannat.ui.ViewerScreen
import app.jannat.ui.ViewerViewModel

private enum class Route { Entry, Host, Viewer }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { JannatTheme { AppRoot() } }
    }

    override fun onStart() {
        super.onStart()
        // Reopening the app re-attaches to (or restarts) the persistent Host session.
        HostService.resumeIfActive(this)
    }
}

@Composable
private fun AppRoot() {
    val context = LocalContext.current
    val prefs = JannatApp.instance.prefs
    var route by rememberSaveable {
        mutableStateOf(
            when {
                prefs.hostActive -> Route.Host
                prefs.viewerActive -> Route.Viewer
                else -> Route.Entry
            },
        )
    }
    val host by HostHub.state.collectAsStateWithLifecycle()

    // Host session ended explicitly (restart / notification action): back to the entry screen.
    LaunchedEffect(host.phase, route) {
        if (route == Route.Host && host.phase == HostPhase.Idle && !prefs.hostActive) route = Route.Entry
    }

    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Granted or not, hosting works; the notification is only the visible status.
        HostService.start(context)
        route = Route.Host
    }

    AnimatedContent(
        targetState = route,
        transitionSpec = { fadeIn(tween(300)) togetherWith fadeOut(tween(200)) },
        label = "route",
    ) { current ->
        when (current) {
            Route.Entry -> EntryScreen(
                onHost = {
                    val needsNotificationPermission = ContextCompat.checkSelfPermission(
                        context, Manifest.permission.POST_NOTIFICATIONS,
                    ) != PackageManager.PERMISSION_GRANTED
                    if (needsNotificationPermission) {
                        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        HostService.start(context)
                        route = Route.Host
                    }
                },
                onViewer = { route = Route.Viewer },
            )
            Route.Host -> HostScreen(host)
            Route.Viewer -> {
                val vm: ViewerViewModel = viewModel()
                ViewerScreen(vm = vm, onExit = { route = Route.Entry })
            }
        }
    }
}
