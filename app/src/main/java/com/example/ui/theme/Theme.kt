package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val StudioDarkColorScheme = darkColorScheme(
    primary = CoralPrimary,
    onPrimary = Color.White,
    primaryContainer = CoralContainer,
    onPrimaryContainer = CoralOnContainer,
    secondary = CyanSecondary,
    onSecondary = Color(0xFF00201D),
    secondaryContainer = CyanContainer,
    onSecondaryContainer = CyanOnContainer,
    tertiary = AmberTertiary,
    onTertiary = Color(0xFF281800),
    tertiaryContainer = AmberContainer,
    onTertiaryContainer = AmberOnContainer,
    background = StudioObsidian,
    onBackground = StudioOnDark,
    surface = StudioSurface,
    onSurface = StudioOnDark,
    surfaceVariant = StudioSurfaceHigh,
    onSurfaceVariant = StudioOnSurfaceVariant,
    surfaceContainerLowest = StudioObsidian,
    surfaceContainerLow = StudioSurface,
    surfaceContainer = StudioSurfaceHigh,
    surfaceContainerHigh = StudioSurfaceHighest,
    outline = StudioOutline,
    outlineVariant = StudioOutlineVariant,
    error = ErrorRed,
    onError = Color(0xFF3B0000),
    errorContainer = ErrorContainerDark,
    onErrorContainer = Color(0xFFFFDAD6)
)

private val StudioLightColorScheme = lightColorScheme(
    primary = Color(0xFFD93F24),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDAD2),
    onPrimaryContainer = Color(0xFF3E0800),
    secondary = Color(0xFF006B63),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF9DF2E8),
    onSecondaryContainer = Color(0xFF00201D),
    tertiary = Color(0xFF915D00),
    onTertiary = Color.White,
    background = LightBackground,
    onBackground = LightOnText,
    surface = LightSurface,
    onSurface = LightOnText,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightOnTextMuted
)

val ReelCraftShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun ReelCraftTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) StudioDarkColorScheme else StudioLightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        typography = ReelCraftTypography,
        shapes = ReelCraftShapes,
        content = content
    )
}
