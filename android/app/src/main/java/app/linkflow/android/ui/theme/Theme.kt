package app.linkflow.android.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver

val LocalLinkFlowExtraColors = staticCompositionLocalOf { DarkExtra }

/** `LinkFlowTheme.extra` で現在のテーマのアプリ固有色を取り出す */
object LinkFlowTheme {
    val extra: LinkFlowExtraColors
        @Composable
        @ReadOnlyComposable
        get() = LocalLinkFlowExtraColors.current
}

/**
 * LinkFlow 共通テーマ。端末のダーク/ライト設定に追従し、Dynamic Color は使わない。
 */
@Composable
fun LinkFlowTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val extra = if (darkTheme) DarkExtra else LightExtra
    val bg = if (darkTheme) DarkBg else LightBg
    val surface = if (darkTheme) DarkSurface else LightSurface
    val ink = if (darkTheme) DarkInk else LightInk
    val primaryContainer = extra.priSoft.compositeOver(surface)
    val errorContainer = if (darkTheme) Color(0xFF3B1A1A) else Color(0xFFFEE2E2)
    val onErrorContainer = if (darkTheme) Color(0xFFFCA5A5) else Color(0xFF991B1B)

    val scheme = if (darkTheme) {
        darkColorScheme(
            primary = Primary,
            onPrimary = OnPrimary,
            primaryContainer = primaryContainer,
            onPrimaryContainer = extra.priText,
            secondary = extra.priText,
            onSecondary = bg,
            secondaryContainer = extra.surface2,
            onSecondaryContainer = ink,
            background = bg,
            onBackground = ink,
            surface = surface,
            onSurface = ink,
            surfaceVariant = extra.surface2,
            onSurfaceVariant = extra.mute,
            surfaceContainerLowest = bg,
            surfaceContainerLow = surface,
            surfaceContainer = surface,
            surfaceContainerHigh = extra.surface2,
            surfaceContainerHighest = extra.surface2,
            outline = extra.line,
            outlineVariant = extra.line,
            error = extra.danger,
            onError = Color.White,
            errorContainer = errorContainer,
            onErrorContainer = onErrorContainer,
        )
    } else {
        lightColorScheme(
            primary = Primary,
            onPrimary = OnPrimary,
            primaryContainer = primaryContainer,
            onPrimaryContainer = extra.priText,
            secondary = extra.priText,
            onSecondary = Color.White,
            secondaryContainer = extra.surface2,
            onSecondaryContainer = ink,
            background = bg,
            onBackground = ink,
            surface = surface,
            onSurface = ink,
            surfaceVariant = extra.surface2,
            onSurfaceVariant = extra.mute,
            surfaceContainerLowest = surface,
            surfaceContainerLow = surface,
            surfaceContainer = surface,
            surfaceContainerHigh = extra.surface2,
            surfaceContainerHighest = extra.surface2,
            outline = extra.line,
            outlineVariant = extra.line,
            error = extra.danger,
            onError = Color.White,
            errorContainer = errorContainer,
            onErrorContainer = onErrorContainer,
        )
    }

    CompositionLocalProvider(LocalLinkFlowExtraColors provides extra) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
