package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.example.core.logging.LogSeverity
import com.example.ui.NautaGuardianUiState
import com.example.ui.components.BadgeTone
import com.example.ui.components.StatusPill
import com.example.ui.components.TelemetryKeyValueRow
import com.example.ui.components.TelemetrySectionCard
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.NautaTheme

@Composable
fun DiagnosticReportScreen(
  uiState: NautaGuardianUiState,
  onClearLogs: () -> Unit,
  buildReportText: () -> String,
  modifier: Modifier = Modifier,
) {
  val scrollState = rememberScrollState()
  @Suppress("DEPRECATION")
  val clipboardManager = LocalClipboardManager.current
  var copiedFeedback by remember { mutableStateOf(false) }

  Column(
    modifier = modifier.fillMaxSize().verticalScroll(scrollState).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    TelemetrySectionCard(
      title = "Criterios de Aceptación Fase 1",
      subtitle = "Estado de verificación reproducible y bloqueos documentados",
      icon = Icons.Outlined.Checklist,
    ) {
      TelemetryKeyValueRow(
        label = "Comparación SSID",
        value = "Normaliza comillas y rechaza <unknown ssid> u otras redes",
      )
      TelemetryKeyValueRow(
        label = "Comprobación Internet",
        value = "3 sondas 204 configurables; HTTP 200 nunca se asume válido",
      )
      TelemetryKeyValueRow(
        label = "Validación TLS",
        value = "Estricta por defecto (sin TrustAll ni HostnameVerifier permisivo)",
      )
      TelemetryKeyValueRow(
        label = "Seguridad de logs",
        value = "Contraseñas, cookies y tokens redactados automáticamente",
      )
      TelemetryKeyValueRow(
        label = "Flujo real ETECSA",
        value = "Pendiente de captura en vivo desde red Wi-Fi NAUTA",
        valueColor = NautaTheme.diagnostic.warning,
      )
      TelemetryKeyValueRow(
        label = "Tiempo restante",
        value = "Sin estimación fija; pendiente de verificar endpoint real",
        valueColor = NautaTheme.diagnostic.warning,
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Button(
          onClick = {
            clipboardManager.setText(AnnotatedString(buildReportText()))
            copiedFeedback = true
          },
          modifier =
            Modifier.weight(1f)
              .minimumInteractiveComponentSize()
              .testTag("copy_report_button"),
        ) {
          Icon(imageVector = Icons.Outlined.ContentCopy, contentDescription = null)
          Spacer(modifier = Modifier.width(8.dp))
          Text(if (copiedFeedback) "Informe copiado" else "Copiar informe")
        }
        OutlinedButton(
          onClick = {
            copiedFeedback = false
            onClearLogs()
          },
          modifier =
            Modifier.minimumInteractiveComponentSize().testTag("clear_logs_button"),
        ) {
          Icon(imageVector = Icons.Outlined.DeleteOutline, contentDescription = "Limpiar bitácora")
        }
      }
    }

    TelemetrySectionCard(
      title = "Bitácora Sanitizada",
      subtitle = "${uiState.logs.size} evento(s) registrados en sesión",
      icon = Icons.Outlined.Terminal,
    ) {
      if (uiState.logs.isEmpty()) {
        Text(
          text = "No hay eventos registrados en la bitácora.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          uiState.logs.asReversed().forEach { entry ->
            val tone =
              when (entry.severity) {
                LogSeverity.INFO -> BadgeTone.INFO
                LogSeverity.SUCCESS -> BadgeTone.SUCCESS
                LogSeverity.WARNING -> BadgeTone.WARNING
                LogSeverity.ERROR -> BadgeTone.ERROR
              }
            Surface(
              color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier.fillMaxWidth(),
            ) {
              Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
              ) {
                Row(
                  modifier = Modifier.fillMaxWidth(),
                  horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                  Text(
                    text = "${entry.formattedTime} • ${entry.tag}",
                    style =
                      MaterialTheme.typography.labelSmall.copy(
                        fontFamily = JetBrainsMonoFontFamily,
                      ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                  StatusPill(label = entry.severity.name, tone = tone)
                }
                Text(
                  text = entry.message,
                  style =
                    MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFontFamily),
                  color = MaterialTheme.colorScheme.onSurface,
                )
              }
            }
          }
        }
      }
    }

    Spacer(modifier = Modifier.height(12.dp))
  }
}
