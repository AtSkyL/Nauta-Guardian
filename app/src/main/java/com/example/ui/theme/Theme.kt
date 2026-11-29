package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Immutable
data class DiagnosticColors(
  val success: Color,
  val successContainer: Color,
  val warning: Color,
  val warningContainer: Color,
  val error: Color,
  val errorContainer: Color,
  val info: Color,
  val infoContainer: Color,
)

private val LightDiagnosticColors =
  DiagnosticColors(
    success = StatusSuccessLight,
    successContainer = StatusSuccessContainerLight,
    warning = StatusWarningLight,
    warningContainer = StatusWarningContainerLight,
    error = StatusErrorLight,
    errorContainer = StatusErrorContainerLight,
    info = StatusInfoLight,
    infoContainer = StatusInfoContainerLight,
  )

private val DarkDiagnosticColors =
  DiagnosticColors(
    success = StatusSuccessDark,
    successContainer = StatusSuccessContainerDark,
    warning = StatusWarningDark,
    warningContainer = StatusWarningContainerDark,
    error = StatusErrorDark,
    errorContainer = StatusErrorContainerDark,
    info = StatusInfoDark,
    infoContainer = StatusInfoContainerDark,
  )

val LocalDiagnosticColors = staticCompositionLocalOf { LightDiagnosticColors }

private val LightColorScheme =
  lightColorScheme(
    primary = OceanicPrimaryLight,
    onPrimary = OceanicOnPrimaryLight,
    primaryContainer = OceanicPrimaryContainerLight,
    onPrimaryContainer = OceanicOnPrimaryContainerLight,
    secondary = OceanicSecondaryLight,
    onSecondary = OceanicOnSecondaryLight,
    secondaryContainer = OceanicSecondaryContainerLight,
    onSecondaryContainer = OceanicOnSecondaryContainerLight,
    tertiary = OceanicTertiaryLight,
    onTertiary = OceanicOnTertiaryLight,
    tertiaryContainer = OceanicTertiaryContainerLight,
    onTertiaryContainer = OceanicOnTertiaryContainerLight,
    background = OceanicBackgroundLight,
    onBackground = OceanicOnSurfaceLight,
    surface = OceanicSurfaceLight,
    onSurface = OceanicOnSurfaceLight,
    surfaceVariant = OceanicSurfaceVariantLight,
    onSurfaceVariant = OceanicOnSurfaceVariantLight,
    outline = OceanicOutlineLight,
    error = StatusErrorLight,
    errorContainer = StatusErrorContainerLight,
  )

private val DarkColorScheme =
  darkColorScheme(
    primary = OceanicPrimaryDark,
    onPrimary = OceanicOnPrimaryDark,
    primaryContainer = OceanicPrimaryContainerDark,
    onPrimaryContainer = OceanicOnPrimaryContainerDark,
    secondary = OceanicSecondaryDark,
    onSecondary = OceanicOnSecondaryDark,
    secondaryContainer = OceanicSecondaryContainerDark,
    onSecondaryContainer = OceanicOnSecondaryContainerDark,
    tertiary = OceanicTertiaryDark,
    onTertiary = OceanicOnTertiaryDark,
    tertiaryContainer = OceanicTertiaryContainerDark,
    onTertiaryContainer = OceanicOnTertiaryContainerDark,
    background = OceanicBackgroundDark,
    onBackground = OceanicOnSurfaceDark,
    surface = OceanicSurfaceDark,
    onSurface = OceanicOnSurfaceDark,
    surfaceVariant = OceanicSurfaceVariantDark,
    onSurfaceVariant = OceanicOnSurfaceVariantDark,
    outline = OceanicOutlineDark,
    error = StatusErrorDark,
    errorContainer = StatusErrorContainerDark,
  )

private val NautaShapes =
  Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
  )

@Composable
fun NautaGuardianTheme(
  darkTheme: Boolean = isSystemInDarkTheme(),
  content: @Composable () -> Unit,
) {
  val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
  val diagnosticColors = if (darkTheme) DarkDiagnosticColors else LightDiagnosticColors

  CompositionLocalProvider(LocalDiagnosticColors provides diagnosticColors) {
    MaterialTheme(
      colorScheme = colorScheme,
      typography = Typography,
      shapes = NautaShapes,
      content = content,
    )
  }
}

object NautaTheme {
  val diagnostic: DiagnosticColors
    @Composable get() = LocalDiagnosticColors.current
}
