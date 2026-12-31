package app.jannat.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object JannatColors {
    val Black = Color(0xFF000000)
    val Surface = Color(0xFF0A100D)
    val SurfaceHigh = Color(0xFF111A15)
    val Outline = Color(0xFF1E2C25)
    val Emerald = Color(0xFF10E58A)
    val EmeraldDim = Color(0xFF0B8F58)
    val Red = Color(0xFFFF7B7B)
    val RedDim = Color(0xFF3A1717)
    val Text = Color(0xFFE9FFF4)
    val Muted = Color(0xFF8CA89A)
}

private val scheme = darkColorScheme(
    primary = JannatColors.Emerald,
    onPrimary = JannatColors.Black,
    secondary = JannatColors.EmeraldDim,
    background = JannatColors.Black,
    onBackground = JannatColors.Text,
    surface = JannatColors.Surface,
    onSurface = JannatColors.Text,
    error = JannatColors.Red,
    onError = JannatColors.Black,
    outline = JannatColors.Outline,
)

@Composable
fun JannatTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, label = "press")
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = source,
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = JannatColors.Emerald,
            contentColor = JannatColors.Black,
            disabledContainerColor = JannatColors.EmeraldDim.copy(alpha = 0.35f),
            disabledContentColor = JannatColors.Black.copy(alpha = 0.6f),
        ),
        modifier = modifier
            .scale(scale)
            .height(56.dp),
    ) {
        Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun GhostButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    danger: Boolean = false,
    selected: Boolean = false,
) {
    val tint = if (danger) JannatColors.Red else JannatColors.Emerald
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, if (enabled) tint.copy(alpha = if (selected) 1f else 0.55f) else JannatColors.Outline),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (selected) tint.copy(alpha = 0.16f) else Color.Transparent,
            contentColor = tint,
            disabledContentColor = JannatColors.Muted,
        ),
        modifier = modifier.height(48.dp),
    ) {
        Text(text, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

/** Pulsing dot: red for LIVE / recording / error, emerald for healthy/waiting. */
@Composable
fun PulseDot(color: Color, modifier: Modifier = Modifier, size: Int = 10) {
    val transition = rememberInfiniteTransition(label = "pulse")
    val a by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "pulseAlpha",
    )
    Box(modifier.size(size.dp).alpha(a).background(color, CircleShape))
}

@Composable
fun StatusPill(text: String, color: Color, pulsing: Boolean = true, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .background(color.copy(alpha = 0.12f), RoundedCornerShape(50))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (pulsing) PulseDot(color, size = 8) else Box(Modifier.size(8.dp).background(color, CircleShape))
        Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun Panel(modifier: Modifier = Modifier, border: Color = JannatColors.Outline, content: @Composable () -> Unit) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(JannatColors.Surface, RoundedCornerShape(20.dp))
            .border(1.dp, border, RoundedCornerShape(20.dp))
            .padding(16.dp),
    ) {
        content()
    }
}
