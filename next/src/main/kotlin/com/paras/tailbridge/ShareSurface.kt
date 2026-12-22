package com.paras.tailbridge

import android.graphics.Bitmap
import android.os.Build
import android.os.CancellationSignal
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

// One activity window. Avoid a dialog inside an OEM freeform or split-screen task.
@Composable
internal fun ShareSurface(windowed: Boolean, locked: Boolean, close: () -> Unit,
                          content: @Composable ColumnScope.(Boolean) -> Unit) {
    BackHandler { if (!locked) close() }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            val compact = compactShare(windowed, maxHeight.value, maxWidth.value)
            Column(Modifier.widthIn(max=680.dp).fillMaxSize().padding(horizontal=if(compact) 12.dp else 20.dp),
                horizontalAlignment=Alignment.CenterHorizontally) { content(compact) }
        }
    }
}

internal fun compactShare(windowed: Boolean, height: Float, width: Float) =
    windowed || height < 440f || width < 320f

@Composable
internal fun FilePreview(item: SharedItem?, edge: Int = 56) {
    val resolver = LocalContext.current.contentResolver
    val pixels = with(androidx.compose.ui.platform.LocalDensity.current) { edge.dp.roundToPx().coerceIn(48, 160) }
    var preview by remember(item) { mutableStateOf<Bitmap?>(null) }
    val scope = rememberCoroutineScope()
    DisposableEffect(item, pixels) {
        val signal = CancellationSignal()
        val job = if (item != null && item.inline == null && item.entries.isEmpty() && Build.VERSION.SDK_INT >= 29) {
            scope.launch {
                preview = withContext(Dispatchers.IO) {
                    try {
                        val type = resolver.getType(item.uri).orEmpty()
                        if (type.startsWith("image/") || type.startsWith("video/"))
                            resolver.loadThumbnail(item.uri, Size(pixels, pixels), signal)
                                .takeIf { it.width <= 320 && it.height <= 320 }
                        else null
                    } catch (_: Exception) { null }
                }
            }
        } else null
        onDispose { job?.cancel(); signal.cancel() }
    }
    val bitmap = preview
    Box(Modifier.size(edge.dp).clip(MaterialTheme.shapes.medium)
        .background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        if (bitmap != null) Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else if (item?.inline != null) Symbol(Mark.TEXT)
        else if (item != null && item.entries.isEmpty() && item.info.name.contains('.'))
            if(androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.15f || edge < 40) Symbol(Mark.FILE)
            else Text(item.info.name.substringAfterLast('.').take(4).uppercase(), maxLines=1,softWrap=false, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer)
        else Icon(painterResource(if (item?.entries?.isNotEmpty() == true) R.drawable.ic_folder else R.drawable.ic_send),
            null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}
