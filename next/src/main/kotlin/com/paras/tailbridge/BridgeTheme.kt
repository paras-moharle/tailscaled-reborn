package com.paras.tailbridge
import androidx.core.graphics.drawable.toDrawable

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight

private val display = FontFamily(Font(R.font.outfit_semibold, FontWeight.SemiBold))
private val type = Typography().run {
    copy(headlineLarge = headlineLarge.copy(fontFamily = display, fontSize = 28.sp, lineHeight = 34.sp),
        headlineSmall = headlineSmall.copy(fontFamily = display, fontSize = 23.sp, lineHeight = 29.sp),
        headlineMedium = headlineMedium.copy(fontFamily = display, fontSize = 28.sp, lineHeight = 34.sp, fontFeatureSettings = "tnum"),
        bodyLarge = bodyLarge.copy(fontSize = 16.sp, lineHeight = 23.sp, letterSpacing = .12.sp),
        bodyMedium = bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = .1.sp),
        labelLarge = labelLarge.copy(fontWeight = FontWeight.Medium, lineHeight = 20.sp, fontFeatureSettings = "tnum"),
        titleLarge = titleLarge.copy(fontFamily = display,fontSize=21.sp,lineHeight=27.sp),
        bodySmall = bodySmall.copy(fontSize=13.sp,lineHeight=18.sp),
        labelMedium = labelMedium.copy(fontFeatureSettings="tnum"),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold, lineHeight = 22.sp, letterSpacing = .1.sp))
}

private val day = lightColorScheme(
    primary = Color(0xFF304FA5), onPrimary = Color.White, secondary = Color(0xFF6244AD),
    primaryContainer = Color(0xFFDEE6FF), onPrimaryContainer = Color(0xFF152D68),
    secondaryContainer = Color(0xFFECE7FF), onSecondaryContainer = Color(0xFF412789),
    background = Color(0xFFF4F6FB), onBackground = Color(0xFF161B29),
    surface = Color.White, surfaceContainer = Color.White, surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF0F3FA),
    surfaceContainerHigh = Color(0xFFE9EDF7), surfaceContainerHighest = Color(0xFFE1E6F1),
    onSurface = Color(0xFF161B29), onSurfaceVariant = Color(0xFF515B71),
    outline = Color(0xFF626C80), outlineVariant = Color(0xFFDDE3EF)
)
private val night = darkColorScheme(
    primary = Color(0xFF829FFF), onPrimary = Color(0xFF07132F), secondary = Color(0xFFAD98FF),
    primaryContainer = Color(0xFF242D42), onPrimaryContainer = Color(0xFFDAE4FF),
    secondaryContainer = Color(0xFF2B2943), onSecondaryContainer = Color(0xFFD8CEFF),
    background = Color(0xFF090B10), onBackground = Color(0xFFF1F3FA),
    surface = Color(0xFF141720), surfaceContainer = Color(0xFF141720),
    surfaceContainerLow = Color(0xFF0D1017), surfaceContainerLowest = Color(0xFF090B10),
    surfaceContainerHigh = Color(0xFF1C2130), surfaceContainerHighest = Color(0xFF242D42),
    onSurface = Color(0xFFF1F3FA), onSurfaceVariant = Color(0xFFA5ADBF),
    outline = Color(0xFF858E9F), outlineVariant = Color(0xFF303643),
    error = Color(0xFFFF818E), onError = Color(0xFF41000C)
)

@Composable
internal fun BridgeTheme(choice: AppearanceChoice, content: @Composable () -> Unit) {
    val mode = choice.preset
    val dark = mode == 2 || mode == 3 || (mode == 0 || mode == 4) && isSystemInDarkTheme()
    val base = when {
        (mode == 4 || choice.dynamic) && android.os.Build.VERSION.SDK_INT >= 31 -> {
            val context = androidx.compose.ui.platform.LocalContext.current
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        dark -> night
        else -> day
    }
    val scheme = if (dark && (mode == 3 || choice.blackWhenDark))
        base.copy(background = Color.Black, surface = Color.Black, surfaceContainerLowest = Color.Black)
    else base
    val host = androidx.compose.ui.platform.LocalView.current
    val activity = androidx.activity.compose.LocalActivity.current
    androidx.compose.runtime.DisposableEffect(host, activity, scheme.background, dark) {
        activity?.window?.let { window ->
            window.setBackgroundDrawable(scheme.background.toArgb().toDrawable())
            androidx.core.view.WindowCompat.getInsetsController(window,host).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
        onDispose {}
    }
    MaterialTheme(
        typography = type,
        colorScheme = scheme,
        shapes = Shapes(
            extraSmall = RoundedCornerShape(8.dp), small = RoundedCornerShape(12.dp),
            medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(21.dp),
            extraLarge = RoundedCornerShape(28.dp)
        ),
        content = content
    )
}
