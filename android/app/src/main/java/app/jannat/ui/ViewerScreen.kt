package app.jannat.ui

import android.content.pm.ActivityInfo
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.jannat.core.Codes
import org.webrtc.EglBase
import org.webrtc.PeerConnection
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

enum class OrientationMode(val label: String) { Auto("Auto"), Portrait("Portrait"), Landscape("Landscape") }

@Composable
fun ViewerScreen(vm: ViewerViewModel, onExit: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val camera by vm.cameraTrack.collectAsStateWithLifecycle()
    val screen by vm.screenTrack.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = context.findActivity()

    var codeInput by rememberSaveable { mutableStateOf(state.code) }
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    var overlay by remember { mutableStateOf(true) }
    var orientation by rememberSaveable { mutableStateOf(OrientationMode.Auto) }

    val paired = state.phase == ViewerPhase.Paired

    LaunchedEffect(orientation) {
        activity?.requestedOrientation = when (orientation) {
            OrientationMode.Auto -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            OrientationMode.Portrait -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            OrientationMode.Landscape -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
    }

    LaunchedEffect(fullscreen) {
        val window = activity?.window ?: return@LaunchedEffect
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (fullscreen) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            overlay = true
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    DisposableEffect(Unit) {
        val window = activity?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            window?.let { WindowCompat.getInsetsController(it, it.decorView).show(WindowInsetsCompat.Type.systemBars()) }
        }
    }

    // A paired session can only be in fullscreen while it is actually paired.
    LaunchedEffect(paired) { if (!paired) fullscreen = false }

    BackHandler(enabled = true) {
        if (fullscreen) {
            fullscreen = false
        } else {
            vm.disconnect()
            onExit()
        }
    }

    val rootModifier = Modifier
        .fillMaxSize()
        .background(JannatColors.Black)
        .let { if (fullscreen) it else it.statusBarsPadding().navigationBarsPadding().imePadding() }

    Box(rootModifier) {
        if (fullscreen) {
            FullscreenStage(
                state = state,
                camera = camera,
                screen = screen,
                eglBase = vm.rtc.eglBase,
                overlay = overlay,
                onToggleOverlay = { overlay = !overlay },
                orientation = orientation,
                onOrientation = { orientation = it },
                onExitFullscreen = { fullscreen = false },
                vm = vm,
            )
        } else {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 18.dp)
                    .padding(top = 10.dp, bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CodeBar(
                    code = codeInput,
                    onCode = { codeInput = Codes.normalize(it) },
                    phase = state.phase,
                    onConnect = { vm.connect(codeInput) },
                )
                StatusLine(state)
                Stage(
                    state = state,
                    camera = camera,
                    screen = screen,
                    eglBase = vm.rtc.eglBase,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    onTap = null,
                )
                AnimatedVisibility(
                    visible = paired,
                    enter = fadeIn() + expandVertically() + slideInVertically { it / 3 },
                    exit = fadeOut() + shrinkVertically() + slideOutVertically { it / 3 },
                ) {
                    Controls(
                        state = state,
                        vm = vm,
                        orientation = orientation,
                        onOrientation = { orientation = it },
                        onFullscreen = { fullscreen = true },
                        onExit = onExit,
                    )
                }
                if (!paired) {
                    TextButtonRow(onBack = {
                        vm.disconnect()
                        onExit()
                    })
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------- top bar / status

@Composable
private fun CodeBar(code: String, onCode: (String) -> Unit, phase: ViewerPhase, onConnect: () -> Unit) {
    val busy = phase == ViewerPhase.Connecting || phase == ViewerPhase.Reconnecting
    val locked = phase == ViewerPhase.Paired || phase == ViewerPhase.WaitingHost
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = code,
            onValueChange = onCode,
            enabled = !busy && !locked,
            singleLine = true,
            placeholder = { Text("Host code", color = JannatColors.Muted) },
            textStyle = androidx.compose.ui.text.TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 20.sp,
                letterSpacing = 3.sp,
                color = JannatColors.Text,
            ),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { onConnect() }),
            shape = RoundedCornerShape(16.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = JannatColors.Emerald,
                unfocusedBorderColor = JannatColors.Outline,
                disabledBorderColor = JannatColors.Outline,
                cursorColor = JannatColors.Emerald,
                disabledTextColor = JannatColors.Muted,
            ),
            modifier = Modifier.weight(1f),
        )
        PrimaryButton(
            text = when (phase) {
                ViewerPhase.Connecting, ViewerPhase.Reconnecting -> "…"
                ViewerPhase.Paired, ViewerPhase.WaitingHost -> "Linked"
                else -> "Connect"
            },
            onClick = onConnect,
            enabled = !busy && !locked && code.length == Codes.LENGTH,
        )
    }
}

@Composable
private fun StatusLine(state: ViewerUiState) {
    val (text, color, pulsing) = when (state.phase) {
        ViewerPhase.Idle -> Triple(state.message.ifBlank { "Enter the code shown on the host phone" }, JannatColors.Muted, false)
        ViewerPhase.Connecting -> Triple("Pairing…", JannatColors.Emerald, true)
        ViewerPhase.WaitingHost -> Triple("Paired · host is offline, waiting for it", JannatColors.Red, true)
        ViewerPhase.Paired -> Triple(
            when (state.ice) {
                PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> "Paired · media connected"
                PeerConnection.IceConnectionState.FAILED -> "Paired · media failed, retrying"
                PeerConnection.IceConnectionState.DISCONNECTED -> "Paired · media interrupted"
                else -> "Paired · waiting for host media"
            },
            JannatColors.Emerald,
            state.ice != PeerConnection.IceConnectionState.CONNECTED,
        )
        ViewerPhase.Reconnecting -> Triple("Connection lost · retrying (#${state.retryAttempt})", JannatColors.Red, true)
        ViewerPhase.Failed -> Triple(state.message.ifBlank { "Pairing failed" }, JannatColors.Red, false)
    }
    StatusPill(text = text, color = color, pulsing = pulsing)
}

@Composable
private fun TextButtonRow(onBack: () -> Unit) {
    GhostButton(text = "Back", onClick = onBack, modifier = Modifier.fillMaxWidth())
}

// ---------------------------------------------------------------------------- stage

@Composable
private fun Stage(
    state: ViewerUiState,
    camera: VideoTrack?,
    screen: VideoTrack?,
    eglBase: EglBase,
    modifier: Modifier,
    onTap: (() -> Unit)?,
) {
    val showScreen = state.phase == ViewerPhase.Paired && state.screen.live && screen != null
    val showCamera = state.phase == ViewerPhase.Paired && state.camera.live && camera != null
    val live = showScreen || showCamera

    Box(
        modifier
            .clip(RoundedCornerShape(20.dp))
            .background(JannatColors.Surface)
            .border(1.dp, if (live) JannatColors.Red.copy(alpha = 0.6f) else JannatColors.Outline, RoundedCornerShape(20.dp))
            .let { m -> if (onTap != null) m.clickable(MutableInteractionSource(), null) { onTap() } else m },
        contentAlignment = Alignment.Center,
    ) {
        when {
            showScreen -> {
                VideoSurface(screen, eglBase, Modifier.fillMaxSize())
                if (showCamera) {
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(12.dp)
                            .size(width = 104.dp, height = 148.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .border(1.dp, JannatColors.Emerald, RoundedCornerShape(14.dp)),
                    ) {
                        VideoSurface(camera, eglBase, Modifier.fillMaxSize(), overlay = true)
                    }
                }
            }
            showCamera -> VideoSurface(camera, eglBase, Modifier.fillMaxSize())
            else -> Placeholder(state)
        }
        if (live) {
            StatusPill(
                text = if (showScreen) "LIVE · SCREEN" else if (state.camera.front) "LIVE · FRONT CAM" else "LIVE · BACK CAM",
                color = JannatColors.Red,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
                    .background(JannatColors.Black.copy(alpha = 0.55f), RoundedCornerShape(50)),
            )
        }
        if (state.phase == ViewerPhase.Paired && state.mic.live && !state.muted) {
            StatusPill(
                text = "AUDIO",
                color = JannatColors.Emerald,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .background(JannatColors.Black.copy(alpha = 0.55f), RoundedCornerShape(50)),
            )
        }
    }
}

@Composable
private fun Placeholder(state: ViewerUiState) {
    val text = when {
        state.phase != ViewerPhase.Paired -> "Remote view appears here once paired"
        state.camera.live || state.screen.live -> "Waiting for the first video frame…"
        else -> "Tap Camera or Screen Share to start viewing"
    }
    Text(text, color = JannatColors.Muted, fontSize = 14.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(24.dp))
}

@Composable
private fun VideoSurface(track: VideoTrack?, eglBase: EglBase, modifier: Modifier, overlay: Boolean = false) {
    var view by remember { mutableStateOf<SurfaceViewRenderer?>(null) }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceViewRenderer(ctx).apply {
                init(eglBase.eglBaseContext, null)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                setEnableHardwareScaler(true)
                setZOrderMediaOverlay(overlay)
                view = this
            }
        },
        onRelease = {
            runCatching { it.release() }
            view = null
        },
    )
    DisposableEffect(track, view) {
        val v = view
        if (track != null && v != null) runCatching { track.addSink(v) }
        onDispose {
            if (track != null && v != null) runCatching { track.removeSink(v) }
        }
    }
}

// ---------------------------------------------------------------------------- controls

@Composable
private fun Controls(
    state: ViewerUiState,
    vm: ViewerViewModel,
    orientation: OrientationMode,
    onOrientation: (OrientationMode) -> Unit,
    onFullscreen: () -> Unit,
    onExit: () -> Unit,
) {
    Column(
        Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GhostButton(
                text = feedLabel(if (state.camera.live) "Close camera" else "Camera", state.statusKnown, state.camera.granted),
                onClick = vm::toggleCamera,
                selected = state.camera.live,
                modifier = Modifier.weight(1f),
            )
            GhostButton(
                text = feedLabel(if (state.screen.live) "Stop screen" else "Screen Share", state.statusKnown, state.screen.granted),
                onClick = vm::toggleScreen,
                selected = state.screen.live,
                modifier = Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GhostButton(
                text = if (state.camera.front) "Switch to back camera" else "Switch to front camera",
                onClick = vm::switchCamera,
                enabled = state.camera.live,
                modifier = Modifier.weight(1f),
            )
            GhostButton(
                text = when {
                    !state.mic.live -> "Host mic off"
                    state.muted -> "Unmute audio"
                    else -> "Mute audio"
                },
                onClick = vm::toggleMute,
                enabled = state.mic.live,
                selected = state.mic.live && !state.muted,
                modifier = Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OrientationMode.entries.forEach { mode ->
                GhostButton(
                    text = mode.label,
                    onClick = { onOrientation(mode) },
                    selected = orientation == mode,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        GhostButton(text = "Full screen", onClick = onFullscreen, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GhostButton(text = "Reconnect", onClick = vm::reconnect, modifier = Modifier.weight(1f))
            GhostButton(
                text = "Disconnect",
                onClick = {
                    vm.disconnect()
                    onExit()
                },
                danger = true,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(2.dp))
    }
}

private fun feedLabel(base: String, known: Boolean, granted: Boolean): String =
    if (known && !granted) "$base · not granted" else base

@Composable
private fun FullscreenStage(
    state: ViewerUiState,
    camera: VideoTrack?,
    screen: VideoTrack?,
    eglBase: EglBase,
    overlay: Boolean,
    onToggleOverlay: () -> Unit,
    orientation: OrientationMode,
    onOrientation: (OrientationMode) -> Unit,
    onExitFullscreen: () -> Unit,
    vm: ViewerViewModel,
) {
    Box(Modifier.fillMaxSize()) {
        Stage(
            state = state,
            camera = camera,
            screen = screen,
            eglBase = eglBase,
            modifier = Modifier.fillMaxSize(),
            onTap = onToggleOverlay,
        )
        AnimatedVisibility(
            visible = overlay,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.72f))
                    .navigationBarsPadding()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GhostButton("Camera", onClick = vm::toggleCamera, selected = state.camera.live, modifier = Modifier.weight(1f))
                    GhostButton("Screen", onClick = vm::toggleScreen, selected = state.screen.live, modifier = Modifier.weight(1f))
                    GhostButton("Switch", onClick = vm::switchCamera, enabled = state.camera.live, modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OrientationMode.entries.forEach { mode ->
                        GhostButton(mode.label, onClick = { onOrientation(mode) }, selected = orientation == mode, modifier = Modifier.weight(1f))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GhostButton("Exit full screen", onClick = onExitFullscreen, modifier = Modifier.weight(1f))
                    GhostButton("Reconnect", onClick = vm::reconnect, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
