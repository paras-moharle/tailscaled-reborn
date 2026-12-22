package com.paras.tailbridge

import android.content.Intent
import androidx.compose.animation.animateContentSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.progressSemantics
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
private fun TransferBar(percent: Int?, thin: Boolean = false) =
    ByteTrack(percent?.coerceIn(0,100)?.div(100f),thin)

@Composable internal fun ByteTrack(ratio:Float?, thin:Boolean=false) {
    val modifier = Modifier.fillMaxWidth().height(if (thin) 5.dp else 9.dp)
    if (ratio == null || !ratio.isFinite()) LinearProgressIndicator(modifier.clip(CircleShape))
    else {
        val fraction = ratio.coerceIn(0f,1f)
        val rendered = androidx.compose.animation.core.animateFloatAsState(fraction,
            androidx.compose.animation.core.tween(140),label="Bytes transferred")
        val colors = MaterialTheme.colorScheme
        val fill = remember(colors) { Brush.horizontalGradient(listOf(colors.secondary,colors.primary)) }
        Box(modifier.progressSemantics(fraction).clip(CircleShape).background(colors.surfaceContainerHighest)) {
            Canvas(Modifier.fillMaxSize()) {
                val width = size.width * minOf(rendered.value, fraction)
                drawRoundRect(fill, size=androidx.compose.ui.geometry.Size(width,size.height),
                    cornerRadius=androidx.compose.ui.geometry.CornerRadius(minOf(width,size.height)/2))
            }
        }
    }
}

@Composable
internal fun ActiveTransfer() {
    val progress by Transfers.progress.collectAsStateWithLifecycle()
    val state = progress ?: return
    val job = Transfers.current.get()?.takeIf { it.id == state.jobId } ?: return
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val files = job.files.size
    val devices = job.recipients.size
    val single = files == 1 && devices == 1
    val recipient = job.recipients.singleOrNull()?.let { job.labels[it.peerId] }?.takeIf { it.isNotBlank() }
    val title = if (recipient != null) "Sending to $recipient"
        else "Sending $files " + (if (files == 1) "file" else "files") +
            " to $devices " + if (devices == 1) "device" else "devices"
    val duplicates = remember(job.id) { job.labels.values.groupingBy { it }.eachCount() }
    val large = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.35f
    var expanded by androidx.compose.runtime.saveable.rememberSaveable(job.id) { mutableStateOf(!single && devices <= 2) }
    var menu by remember(job.id) { mutableStateOf(false) }
    var page by remember(job.id, state.deviceIndex) { mutableIntStateOf(state.deviceIndex.coerceAtLeast(0) / 6) }
    Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FeatureIcon(Mark.SEND)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, style = type.titleMedium, maxLines=2, overflow=TextOverflow.Ellipsis)
                    Text(when {
                        state.rows.isEmpty() -> "Preparing files"
                        state.confirming -> "Waiting for confirmation"
                        single -> job.files.first().info.name
                        else -> "${state.accepted} of ${files * devices} accepted for sending"
                    },
                        style = type.bodyMedium, color = colors.onSurfaceVariant, maxLines=2, overflow=TextOverflow.Ellipsis)
                }
                Box {
                    IconButton({ menu = true }) { Icon(painterResource(R.drawable.ic_more), "Transfer options") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Cancel transfer") }, onClick = {
                            menu = false
                            context.startService(Intent(context, TransferService::class.java).setAction("cancel-" + job.id))
                        })
                    }
                }
            }
            val amount = state.percent?.let { "$it%" } ?: byteLabel(state.streamed)
            if(large) {
                Text(amount,style=type.headlineSmall)
                state.speed?.let { Text("${byteLabel(it)}/s",style=type.labelLarge) }
            } else Row(verticalAlignment=Alignment.CenterVertically) {
                Text(amount,Modifier.weight(1f),style=type.headlineMedium)
                state.speed?.let { Text("${byteLabel(it)}/s",style=type.labelLarge) }
            }
            TransferBar(state.percent)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (state.overallBytes != null && state.totalBytes != null)
                    "${byteLabel(state.overallBytes)} of ${byteLabel(state.totalBytes)} streamed"
                    else "Total size unknown", Modifier.weight(1f), style = type.bodySmall)
                state.seconds?.let { Text((if(single) "" else "File · ") + fileEta(it), style = type.bodySmall) }
            }
            if (state.uncertain > 0) Text("${state.uncertain} uncertain · ${state.pending} pending", color = colors.error)
            if (state.rows.isNotEmpty()) TextButton({ expanded = !expanded }) {
                Text(if (expanded) "Hide details" else "Transfer details")
            }
            Column(Modifier.fillMaxWidth().animateContentSize()) {
            if (expanded) (page * 6 until minOf(page * 6 + 6,state.rows.size)).forEach { index ->
                val row = state.rows[index]
                val id = job.recipients[index].peerId
                val active = index == state.deviceIndex
                val status = when {
                    active && state.confirming -> "Confirming"
                    active -> "Sending"
                    '?' in row -> "Uncertain"
                    'F' in row -> "Failed before send"
                    '-' in row -> "Queued"
                    else -> "Accepted"
                }
                HorizontalDivider(color = colors.outlineVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(painterResource(R.drawable.ic_system), null, Modifier.size(22.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val label = job.labels[id].orEmpty()
                            val duplicate = (duplicates[label] ?: 0) > 1
                            Text(if (label.isBlank()) "Device ${index + 1}" else if (duplicate) "$label · ${id.takeLast(5)}" else label,
                                Modifier.weight(1f), style = type.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if(!large) Text(status, color = if (active) colors.primary else colors.onSurfaceVariant, style = type.labelLarge)
                        }
                        if(large) Text(status,style=type.labelLarge,color=colors.primary)
                        if (files > 1) Text("${row.count { it == 'A' }} of $files accepted", style = type.bodySmall, color = colors.onSurfaceVariant)
                        if (active) key(state.fileIndex) {
                            val file = job.files[state.fileIndex]
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilePreview(file, 44)
                                Text(file.info.name, Modifier.weight(1f), style=type.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (!single && !large) state.filePercent?.let { Text("$it%", style = type.bodyMedium.copy(fontFeatureSettings="tnum")) }
                            }
                            if (!single) TransferBar(state.filePercent, true)
                            if (!single) Text("File ${state.fileIndex + 1} of $files · ${byteLabel(state.streamed)}" +
                                if (file.info.size >= 0) " / ${byteLabel(file.info.size)}" else "", style = type.bodySmall)
                        }
                    }
                }
            }
            }
            if (expanded && devices > 6) Row {
                TextButton({ page-- }, enabled = page > 0) { Text("Previous") }
                TextButton({ page++ }, enabled = (page + 1) * 6 < devices) { Text("More devices") }
            }
        }
    }
}

internal fun fileEta(seconds:Long) = when {
    seconds < 60 -> "≈ ${seconds}s left"
    seconds < 3600 -> "≈ ${seconds / 60}m ${seconds % 60}s left"
    else -> "≈ ${seconds / 3600}h ${seconds % 3600 / 60}m left"
}
