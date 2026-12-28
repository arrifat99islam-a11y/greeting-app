package app.jannat.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun EntryScreen(onHost: () -> Unit, onViewer: () -> Unit) {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val alpha by animateFloatAsState(if (shown) 1f else 0f, tween(700), label = "entryAlpha")
    val lift by animateFloatAsState(if (shown) 0f else 40f, spring(Spring.DampingRatioLowBouncy, Spring.StiffnessLow), label = "entryLift")

    Box(
        Modifier
            .fillMaxSize()
            .background(JannatColors.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 26.dp)
            .padding(bottom = 24.dp),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .alpha(alpha)
                .graphicsLayer { translationY = lift },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text("☪", color = JannatColors.Emerald, fontSize = 64.sp)
            Spacer(Modifier.height(8.dp))
            Text("Jannat", color = JannatColors.Text, fontSize = 40.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
            Spacer(Modifier.height(10.dp))
            Text(
                "Private one-way live link between two phones.",
                color = JannatColors.Muted,
                fontSize = 15.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(56.dp))
            PrimaryButton(text = "Host", onClick = onHost, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(14.dp))
            GhostButton(text = "Viewer", onClick = onViewer, modifier = Modifier.fillMaxWidth().scale(1f))
            Spacer(Modifier.height(28.dp))
            Text(
                "Host shares its screen, camera and microphone.\nViewer enters the Host's code to watch and control the camera.",
                color = JannatColors.Muted,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}
