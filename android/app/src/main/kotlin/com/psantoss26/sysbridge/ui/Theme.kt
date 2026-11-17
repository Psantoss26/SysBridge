package com.psantoss26.sysbridge.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// Esquema propio (azul petróleo, el color del icono) para Android 11 y por si se apaga el color dinámico.
private val Light = lightColorScheme(
    primary = Color(0xFF1B5E7A), onPrimary = Color.White,
    primaryContainer = Color(0xFFC4E7FF), onPrimaryContainer = Color(0xFF001E2C),
    secondary = Color(0xFF4E616D), onSecondary = Color.White,
    secondaryContainer = Color(0xFFD1E5F4), onSecondaryContainer = Color(0xFF0A1E28),
    tertiary = Color(0xFF615A7C), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFE7DEFF), onTertiaryContainer = Color(0xFF1D1736),
    error = Color(0xFFBA1A1A), onError = Color.White,
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF6FAFE), onBackground = Color(0xFF171C20),
    surface = Color(0xFFF6FAFE), onSurface = Color(0xFF171C20),
    surfaceVariant = Color(0xFFDDE3EA), onSurfaceVariant = Color(0xFF41484D),
    outline = Color(0xFF71787E), outlineVariant = Color(0xFFC1C7CE),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF0F4F8),
    surfaceContainer = Color(0xFFEAEEF2), surfaceContainerHigh = Color(0xFFE4E9ED),
    surfaceContainerHighest = Color(0xFFDFE3E7),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF8FCDE8), onPrimary = Color(0xFF003548),
    primaryContainer = Color(0xFF004D67), onPrimaryContainer = Color(0xFFC4E7FF),
    secondary = Color(0xFFB5C9D7), onSecondary = Color(0xFF20333E),
    secondaryContainer = Color(0xFF364955), onSecondaryContainer = Color(0xFFD1E5F4),
    tertiary = Color(0xFFCBC1E9), onTertiary = Color(0xFF332C4C),
    tertiaryContainer = Color(0xFF49425F), onTertiaryContainer = Color(0xFFE7DEFF),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0F1417), onBackground = Color(0xFFDFE3E7),
    surface = Color(0xFF0F1417), onSurface = Color(0xFFDFE3E7),
    surfaceVariant = Color(0xFF41484D), onSurfaceVariant = Color(0xFFC1C7CE),
    outline = Color(0xFF8B9298), outlineVariant = Color(0xFF41484D),
    surfaceContainerLowest = Color(0xFF0A0F12), surfaceContainerLow = Color(0xFF171C20),
    surfaceContainer = Color(0xFF1B2024), surfaceContainerHigh = Color(0xFF252B2E),
    surfaceContainerHighest = Color(0xFF303539),
)

/** Material 3 con el color del fondo de pantalla (Android 12+) o, si no, el esquema propio. */
@Composable
fun SysBridgeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamic: Boolean = true,
    content: @Composable () -> Unit,
) {
    val ctx = LocalContext.current
    val scheme = when {
        dynamic && Build.VERSION.SDK_INT >= 31 -> if (darkTheme) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        darkTheme -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
