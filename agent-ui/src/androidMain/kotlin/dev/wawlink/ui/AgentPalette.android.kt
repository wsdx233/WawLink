package dev.wawlink.ui

import android.content.Context
import android.os.Build
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import dev.wawlink.protocol.AgentAppearance
import dev.wawlink.protocol.AgentColorSource

@Composable
internal actual fun agentSystemColorScheme(dark: Boolean): ColorScheme? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    val context = LocalContext.current
    // Wallpaper / overlay and night-mode changes must invalidate native Monet roles.
    val configuration = LocalConfiguration.current
    return remember(context, configuration, dark) {
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }
}

/** Resolve the current Material 3 theme outside Compose (e.g. Android floating overlay views). */
fun resolveAgentColorScheme(context: Context, appearance: AgentAppearance): AgentColorScheme {
    val system = if (appearance.colorSource == AgentColorSource.SYSTEM && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        runCatching { if (appearance.darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context) }.getOrNull()
    } else null
    return AgentColorScheme.fromMaterial(agentPaletteScheme(appearance, system), appearance.darkTheme, appearance.colorVisionAssist)
}
