package app.jannat.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.jannat.core.Codes
import app.jannat.service.HostHub
import app.jannat.service.HostPhase
import app.jannat.service.HostService
import app.jannat.service.HostUiState
import kotlinx.coroutines.delay

tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun HostScreen(state: HostUiState) {
    val context = LocalContext.current

    // The Host session is only ever ended explicitly. Back just minimizes; the service keeps running.
    BackHandler(enabled = true) { context.findActivity()?.moveTaskToBack(true) }

    Box(
        Modifier
            .fillMaxSize()
            .background(JannatColors.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 22.dp)
            .padding(top = 12.dp, bottom = 20.dp),
    ) {
        AnimatedContent(
            targetState = state.phase,
            transitionSpec = { (fadeIn(tween(350)) + slideInVertically(tween(350)) { it / 20 }) togetherWith fadeOut(tween(180)) },
            label = "hostPhase",
            modifier = Modifier.fillMaxSize(),
        ) { phase ->
            when (phase) {
                HostPhase.Locked -> PermissionGrantScreen(state)
                HostPhase.Failed -> FailedPanel(state)
                else -> CodePanel(state, waiting = phase == HostPhase.Waiting)
            }
        }
    }
}

// ---------------------------------------------------------------------------- pairing

@Composable
private fun CodePanel(state: HostUiState, waiting: Boolean) {
    val context = LocalContext.current
    val transition = rememberInfiniteTransition(label = "codeGlow")
    val glow by transition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1400), RepeatMode.Reverse),
        label = "glow",
    )
    Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("YOUR CODE", color = JannatColors.Muted, fontSize = 13.sp, letterSpacing = 3.sp)
        Spacer(Modifier.height(14.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .background(JannatColors.Surface, androidx.compose.foundation.shape.RoundedCornerShape(24.dp))
                .padding(vertical = 30.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                Codes.pretty(state.code),
                color = JannatColors.Emerald.copy(alpha = glow),
                fontSize = 40.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                letterSpacing = 4.sp,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(22.dp))
        StatusPill(
            text = if (waiting) "Waiting for a viewer to enter this code" else "Registering your code…",
            color = JannatColors.Emerald,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            "This code stays the same until you restart the session.",
            color = JannatColors.Muted,
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(36.dp))
        GhostButton(
            text = "Restart session (new code)",
            onClick = { HostService.end(context) },
            modifier = Modifier.fillMaxWidth(),
            danger = true,
        )
    }
}

@Composable
private fun FailedPanel(state: HostUiState) {
    val context = LocalContext.current
    var secondsLeft by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.retryAttempt, state.retryInMs) {
        secondsLeft = ((state.retryInMs + 999) / 1000).toInt()
        while (secondsLeft > 0) {
            delay(1000)
            secondsLeft--
        }
    }
    Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        PulseDot(JannatColors.Red, size = 16)
        Spacer(Modifier.height(18.dp))
        Text("Pairing failed", color = JannatColors.Red, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        Text(
            state.message.ifBlank { "Could not reach the pairing backend." },
            color = JannatColors.Text,
            fontSize = 15.sp,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(10.dp))
        if (state.code.isNotBlank()) {
            Text(Codes.pretty(state.code), color = JannatColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 18.sp)
        }
        Spacer(Modifier.height(6.dp))
        if (!state.fatal) {
            Text(
                if (secondsLeft > 0) "Retrying automatically in ${secondsLeft}s (attempt ${state.retryAttempt})"
                else "Retrying now…",
                color = JannatColors.Muted,
                fontSize = 13.sp,
            )
        }
        Spacer(Modifier.height(30.dp))
        if (state.fatal) {
            PrimaryButton(
                text = "Generate a new code",
                onClick = { HostService.restartWithNewCode(context) },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            PrimaryButton(text = "Retry now", onClick = { HostService.retry(context) }, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(12.dp))
            GhostButton(
                text = "Restart session (new code)",
                onClick = { HostService.end(context) },
                modifier = Modifier.fillMaxWidth(),
                danger = true,
            )
        }
    }
}

// ---------------------------------------------------------------------------- locked permission screen

/**
 * Shown the moment a viewer pairs. Deliberately the ONLY thing on screen: three grants,
 * no navigation, no settings, nothing about the viewer.
 */
@Composable
private fun PermissionGrantScreen(state: HostUiState) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { tick++ }

    val cameraGranted = remember(tick) { hasPermission(context, Manifest.permission.CAMERA) }
    val micGranted = remember(tick) { hasPermission(context, Manifest.permission.RECORD_AUDIO) }
    var cameraDenied by remember { mutableStateOf(false) }
    var micDenied by remember { mutableStateOf(false) }

    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        cameraDenied = !ok
        tick++
        HostService.refresh(context)
    }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        micDenied = !ok
        tick++
        HostService.refresh(context)
    }
    val projectionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) HostService.startProjection(context, data)
    }

    fun openSettings() {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        StatusPill("Connected", JannatColors.Emerald)
        Text("Grant access", color = JannatColors.Text, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Text(
            "Choose what this phone shares. Everything is sent one way, from this phone out.",
            color = JannatColors.Muted,
            fontSize = 14.sp,
        )
        Spacer(Modifier.height(4.dp))

        GrantCard(
            title = "Screen Share",
            description = "Your whole screen, using Android's screen-capture consent.",
            granted = state.screenGranted,
            live = state.screenLive,
            actionText = "Allow screen share",
            onAction = {
                val mpm = context.getSystemService(MediaProjectionManager::class.java)
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            },
        )
        GrantCard(
            title = "Camera",
            description = "Front or back camera, switched remotely. Opens only when it is requested.",
            granted = cameraGranted,
            live = state.cameraLive,
            liveLabel = if (state.cameraFront) "LIVE · FRONT" else "LIVE · BACK",
            actionText = if (cameraDenied) "Open settings" else "Allow camera",
            onAction = { if (cameraDenied) openSettings() else cameraLauncher.launch(Manifest.permission.CAMERA) },
        )
        GrantCard(
            title = "Microphone",
            description = "Streams your microphone while a viewer is connected.",
            granted = micGranted,
            live = state.micLive,
            actionText = if (micDenied) "Open settings" else "Allow microphone",
            onAction = { if (micDenied) openSettings() else micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
        )

        if (state.reconnecting) {
            Text("Connection interrupted — reconnecting…", color = JannatColors.Red, fontSize = 13.sp)
        }
        if (state.fgsLimited) {
            Text(
                "Android limited background capture for this session. Keep this screen open while granting.",
                color = JannatColors.Muted,
                fontSize = 12.sp,
            )
            state.lastError?.let { err ->
                Spacer(Modifier.height(4.dp))
                Text(
                    text = err,
                    color = JannatColors.Red,
                    fontSize = 11.sp,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun GrantCard(
    title: String,
    description: String,
    granted: Boolean,
    live: Boolean,
    actionText: String,
    onAction: () -> Unit,
    liveLabel: String = "LIVE",
) {
    val border = when {
        live -> JannatColors.Red.copy(alpha = 0.7f)
        granted -> JannatColors.Emerald.copy(alpha = 0.5f)
        else -> JannatColors.Outline
    }
    Panel(border = border) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, color = JannatColors.Text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(description, color = JannatColors.Muted, fontSize = 13.sp)
            }
            Spacer(Modifier.size(12.dp))
            when {
                live -> StatusPill(liveLabel, JannatColors.Red)
                granted -> StatusPill("Granted", JannatColors.Emerald, pulsing = false)
            }
        }
        if (!granted) {
            Spacer(Modifier.height(14.dp))
            PrimaryButton(text = actionText, onClick = onAction, modifier = Modifier.fillMaxWidth())
        }
    }
}

private fun hasPermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
