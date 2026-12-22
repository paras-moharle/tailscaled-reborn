package com.paras.tailbridge

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.draw.clip

@Composable internal fun GuideLink(label:String,url:String) {
    val handler=LocalUriHandler.current
    var error by remember(url){mutableStateOf(false)}
    TextButton({error=runCatching { handler.openUri(url) }.isFailure}) {Text("$label ↗")}
    if(error) CopyBlock("Copy link",url)
}

@Composable internal fun DevicePairArt() {
    val colors=MaterialTheme.colorScheme
    Canvas(Modifier.fillMaxWidth().height(114.dp)) {
        val unit=minOf(size.width/300f,size.height/110f)
        val x=center.x
        val y=center.y
        fun p(a:Int,b:Int)=Offset(x+a*unit,y+b*unit)
        val line=Stroke(width=3*unit,cap=StrokeCap.Round)
        val beam=Brush.linearGradient(listOf(colors.primary,colors.secondary),p(-110,-30),p(110,30))
        for(side in listOf(-1,1)){
            val c=if(side<0) colors.primary else colors.secondary
            val focus=p(side*74,0)
            drawCircle(Brush.radialGradient(listOf(c.copy(alpha=.23f),c.copy(alpha=0f)),focus,54*unit),54*unit,focus)
        }
        val corners=androidx.compose.ui.geometry.CornerRadius(8*unit)
        drawRoundRect(beam,p(-102,-33),androidx.compose.ui.geometry.Size(39*unit,69*unit),corners,style=line)
        drawLine(colors.primary,p(-88,28),p(-78,28),3*unit,StrokeCap.Round)
        drawRoundRect(beam,p(36,-29),androidx.compose.ui.geometry.Size(84*unit,54*unit),corners,style=line)
        drawLine(colors.secondary,p(30,32),p(126,32),4*unit,StrokeCap.Round)
        drawPath(Path().apply {
            moveTo(p(-49,5).x,p(-49,5).y)
            quadraticTo(x-13*unit,y-35*unit,x+22*unit,y+5*unit)
        },beam,style=line)
        for(a in listOf(-49,22))drawCircle(beam,5*unit,p(a,5))
        drawCircle(colors.primary,4*unit,p(-13,-15))
    }
}

@Composable internal fun CopyBlock(title:String, raw:String, json:Boolean=false) {
    val clipboard=LocalClipboardManager.current
    val haptics=LocalHapticFeedback.current
    var copied by remember(raw) { mutableStateOf(false) }
    val colors=MaterialTheme.colorScheme
    LaunchedEffect(copied){if(copied){kotlinx.coroutines.delay(2000);copied=false}}
    val shown=remember(raw,json,colors) { buildAnnotatedString {
        append(raw)
        if(!json) Regex("TaildriveTest|'test'").findAll(raw).forEach { addStyle(SpanStyle(color=colors.secondary), it.range.first,it.range.last+1) }
        if(json) Regex("\"[^\"]*\"").findAll(raw).forEach {
            val end=it.range.last+1
            addStyle(SpanStyle(color=if(raw.getOrNull(end)==':') colors.primary else colors.secondary),it.range.first,end)
        }
    } }
    Surface(shape=MaterialTheme.shapes.large,color=colors.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            SelectionContainer {Text(shown,Modifier.horizontalScroll(rememberScrollState()),fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodySmall)}
            TextButton({clipboard.setText(AnnotatedString(raw));copied=true;haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)}) {
                Symbol(if(copied)Mark.CHECK else Mark.FILE)
                Spacer(Modifier.width(8.dp))
                Text(if(copied)"Copied" else title)
            }
        }
    }
}

@Composable internal fun SetupImage(id:Int,caption:String) {
    var zoom by remember(id){mutableStateOf(false)}
    val picture=painterResource(id)
    Column(Modifier.fillMaxWidth().clickable(onClickLabel="Enlarge image"){zoom=true}) {
        Image(picture,caption,Modifier.fillMaxWidth().heightIn(max=284.dp).clip(MaterialTheme.shapes.medium),contentScale=ContentScale.Fit)
        Text("$caption · Tap to enlarge",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if(zoom) Dialog({zoom=false}, properties=androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth=false)) {
        var scale by remember {mutableFloatStateOf(1f)}
        var pan by remember {mutableStateOf(Offset.Zero)}
        val state=rememberTransformableState { change,delta,_ ->
            scale=(scale*change).coerceIn(1f,4f)
            pan=if(scale<=1f) Offset.Zero else pan+delta
        }
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly) {
                    TextButton({scale=if(scale<3f)scale+1 else 1f;pan=Offset.Zero}){Text(if(scale<3f)"Zoom in" else "Reset")}
                    TextButton({zoom=false}){Text("Close")}
                }
                Box(Modifier.weight(1f).fillMaxWidth().graphicsLayer{clip=true}.transformable(state)) {
                    Image(picture,caption,Modifier.fillMaxSize().graphicsLayer{
                        scaleX=scale;scaleY=scale
                        translationX=pan.x.coerceIn(-size.width*(scale-1)/2,size.width*(scale-1)/2)
                        translationY=pan.y.coerceIn(-size.height*(scale-1)/2,size.height*(scale-1)/2)
                    })
                }
            }
        }
    }
}
