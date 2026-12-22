package com.paras.tailbridge

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal val response = spring<Float>(dampingRatio = .85f, stiffness = 620f)

@Composable
internal fun BridgeSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, enabled: Boolean) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale = animateFloatAsState(if (enabled && pressed) .94f else 1f, response, label = "Switch press")
    Switch(checked, onCheckedChange, enabled = enabled, interactionSource = source,
        modifier = Modifier.graphicsLayer { scaleY = scale.value; scaleX = 1f + (1f-scale.value)*.4f })
}

@Composable
internal fun ConfirmAction(action: () -> Unit) {
    PrimaryAction(action) { Text("Confirm") }
}

// A tap still opens the ordinary confirmation dialog. Holding only advances
// to that same review, never bypasses it, including with motion disabled.
@Composable
internal fun HistoryReview(review: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val feedback = LocalHapticFeedback.current
    var progress by remember { mutableFloatStateOf(0f) }
    val latest by rememberUpdatedState(review)
    LaunchedEffect(pressed) {
        progress = 0f
        if (pressed) {
            repeat(16) { delay(50); progress = (it + 1) / 16f }
            feedback.performHapticFeedback(HapticFeedbackType.LongPress)
            latest()
        }
    }
    TextButton(review, interactionSource = source) {
        Column {
            Text("Clear outgoing history")
            Box(Modifier.height(3.dp).width(136.dp)) {
                if (pressed) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
internal fun TabTrack(index: Int, count: Int) {
    val position = animateFloatAsState(index.toFloat(), response, label = "Destination")
    BoxWithConstraints(Modifier.fillMaxWidth().height(3.dp)) {
        val step = maxWidth / count
        Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(
            ((step.toPx() * (position.value + .5f)) - 16.dp.toPx()).toInt(), 0) }
            .size(32.dp, 3.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
    }
}

@Composable
internal fun RecipientPlaceholder() {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(180); visible = true }
    Box(Modifier.fillMaxWidth().heightIn(min = 64.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
        if (visible) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(12.dp))
            Text("Checking files and devices…")
        }
    }
}

// Use Material interaction semantics and ripple. Press changes only the draw layer.
@Composable
private fun ActionSurface(
    click: () -> Unit, modifier: Modifier, enabled: Boolean, colors: ButtonColors,
    border: androidx.compose.foundation.BorderStroke?, content: @Composable RowScope.() -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale = animateFloatAsState(if (enabled && pressed) .97f else 1f, response, label="Action press")
    Button(click, modifier.heightIn(min=48.dp).graphicsLayer {
        scaleX = scale.value
        scaleY = scale.value
    }, enabled=enabled, interactionSource=interaction, colors=colors, border=border,
        shape=MaterialTheme.shapes.medium, elevation=null,
        contentPadding=PaddingValues(horizontal=18.dp, vertical=11.dp), content=content)
}

@Composable internal fun PrimaryAction(onClick:()->Unit, modifier:Modifier=Modifier, enabled:Boolean=true,
    content:@Composable RowScope.()->Unit) =
    ActionSurface(onClick,modifier,enabled,ButtonDefaults.buttonColors(),null,content)

@Composable internal fun SoftAction(onClick:()->Unit, modifier:Modifier=Modifier, enabled:Boolean=true,
    content:@Composable RowScope.()->Unit) =
    ActionSurface(onClick,modifier,enabled,ButtonDefaults.filledTonalButtonColors(),null,content)

@Composable internal fun OutlineAction(onClick:()->Unit, modifier:Modifier=Modifier, enabled:Boolean=true,
    content:@Composable RowScope.()->Unit) =
    ActionSurface(onClick,modifier,enabled,ButtonDefaults.outlinedButtonColors(),
        ButtonDefaults.outlinedButtonBorder(enabled),content)
