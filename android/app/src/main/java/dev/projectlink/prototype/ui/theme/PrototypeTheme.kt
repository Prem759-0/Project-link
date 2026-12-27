package dev.projectlink.prototype.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.isSystemInDarkTheme

private val LinkBlue = Color(0xFF0F4C81)
private val LinkBlueLight = Color(0xFF5D99C6)
private val LinkTeal = Color(0xFF00796B)
private val LinkError = Color(0xFFB3261E)

private val LightColors = lightColorScheme(
    primary = LinkBlue,
    secondary = LinkTeal,
    error = LinkError,
    background = Color(0xFFF6F8FA),
    surface = Color(0xFFFFFFFF),
)

private val DarkColors = darkColorScheme(
    primary = LinkBlueLight,
    secondary = Color(0xFF4DB6AC),
    error = Color(0xFFF2B8B5),
    background = Color(0xFF101418),
    surface = Color(0xFF192026),
)

@Composable
fun ProjectLinkPrototypeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
