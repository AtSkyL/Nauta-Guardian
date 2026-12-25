package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Router
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.android.network.SsidLocationBlockReason
import com.example.android.network.SsidMatchResult
import com.example.android.network.SsidState
import com.example.core.coordinator.AutomationStatus
import com.example.core.coordinator.GuardianConnectionState
import com.example.core.nauta.RemainingTimeResult
import com.example.core.nauta.SessionOrigin
import com.example.core.nauta.SessionTracker
import com.example.ui.NautaGuardianUiState
import com.example.ui.components.BadgeTone
import com.example.ui.components.StatusPill
import com.example.ui.components.TelemetryKeyValueRow
import com.example.ui.components.TelemetrySectionCard
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.NautaTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DashboardScreen(
  uiState: NautaGuardianUiState,
  onStartAutomation: () -> Unit,
  onPauseAutomation: () -> Unit,
  onStopAutomation: () -> Unit,
  onCheckNow: () -> Unit,
  onReconnectNow: () -> Unit,
  onRequestLocationPermission: () -> Unit,
  onOpenSettings: () -> Unit,
  modifier: Modifier = Modifier,
  onOpenLocationSettings: () -> Unit = {},
  onOpenAppSettings: () -> Unit = {},
  onLogoutSession: () -> Unit = {},
) {
  val coord = uiState.coordinatorState
  val net = uiState.networkSnapshot
  val session = coord.sessionSnapshot
  val scrollState = rememberScrollState()
  var showLogoutConfirmDialog by rememberSaveable { mutableStateOf(false) }

  val (stateLabel, stateTone) = stateVisuals(coord.connectionState, net.ssidMatch)
  val (autoLabel, autoTone) =
    when (coord.automationStatus) {
      AutomationStatus.RUNNING -> "Activa" to BadgeTone.SUCCESS
      AutomationStatus.PAUSED -> "En pausa" to BadgeTone.WARNING
      AutomationStatus.STOPPED -> "Detenida" to BadgeTone.NEUTRAL
    }

  Column(
    modifier = modifier.fillMaxSize().verticalScroll(scrollState).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    // Hero Status Card
    Box(
      modifier =
        Modifier.fillMaxWidth()
          .clip(MaterialTheme.shapes.large)
          .background(
            Brush.linearGradient(
              colors =
                listOf(
                  MaterialTheme.colorScheme.primary,
                  MaterialTheme.colorScheme.tertiary,
                ),
            ),
          )
          .padding(18.dp),
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = "Red objetivo: ${coord.settings.targetSsid.ifBlank { "(sin configurar)" }}",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.85f),
            )
            Text(
              text = stateLabel,
              style = MaterialTheme.typography.headlineSmall,
              color = MaterialTheme.colorScheme.onPrimary,
              modifier = Modifier.testTag("dashboard_connection_state"),
            )
          }
          Icon(
            imageVector = if (net.isWifiConnected) Icons.Outlined.Wifi else Icons.Outlined.WifiOff,
            contentDescription = "Estado Wi-Fi",
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(32.dp),
          )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          StatusPill(label = coord.connectionState.name, tone = stateTone)
          StatusPill(label = "Automatización: $autoLabel", tone = autoTone)
        }
        Text(
          text = coord.statusMessage,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.92f),
        )
      }
    }

    // Control Bar: Start / Pause / Resume / Stop / Check Now
    TelemetrySectionCard(
      title = "Control de Automatización",
      subtitle =
        "Intervalo: ${coord.settings.checkIntervalSeconds}s • Reconexión: ${if (coord.settings.autoReconnectEnabled) "Activada" else "Manual"}",
      icon = Icons.Outlined.Router,
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        when (coord.automationStatus) {
          AutomationStatus.STOPPED,
          AutomationStatus.PAUSED, -> {
            Button(
              onClick = onStartAutomation,
              modifier =
                Modifier.weight(1f)
                  .minimumInteractiveComponentSize()
                  .testTag("automation_primary_button"),
            ) {
              Icon(imageVector = Icons.Outlined.PlayArrow, contentDescription = null)
              Spacer(modifier = Modifier.width(6.dp))
              Text(
                if (coord.automationStatus == AutomationStatus.PAUSED) "Reanudar"
                else "Iniciar",
              )
            }
          }
          AutomationStatus.RUNNING -> {
            Button(
              onClick = onPauseAutomation,
              modifier =
                Modifier.weight(1f)
                  .minimumInteractiveComponentSize()
                  .testTag("automation_primary_button"),
            ) {
              Icon(imageVector = Icons.Outlined.Pause, contentDescription = null)
              Spacer(modifier = Modifier.width(6.dp))
              Text("Pausar")
            }
          }
        }

        OutlinedButton(
          onClick = onStopAutomation,
          enabled = coord.automationStatus != AutomationStatus.STOPPED,
          modifier =
            Modifier.minimumInteractiveComponentSize().testTag("automation_stop_button"),
        ) {
          Icon(imageVector = Icons.Outlined.Stop, contentDescription = null)
          Spacer(modifier = Modifier.width(6.dp))
          Text("Detener")
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        OutlinedButton(
          onClick = onCheckNow,
          enabled = !coord.isOperationInProgress,
          modifier =
            Modifier.weight(1f)
              .minimumInteractiveComponentSize()
              .testTag("check_now_button"),
        ) {
          if (coord.isOperationInProgress) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Comprobando…")
          } else {
            Icon(imageVector = Icons.Outlined.Refresh, contentDescription = null)
            Spacer(modifier = Modifier.width(6.dp))
            Text("Comprobar ahora")
          }
        }

        if (coord.connectionState == GuardianConnectionState.ERROR ||
          coord.connectionState == GuardianConnectionState.CAPTIVE_PORTAL_DETECTED ||
          coord.connectionState == GuardianConnectionState.SESSION_EXPIRED ||
          coord.connectionState == GuardianConnectionState.RETRY_WAIT
        ) {
          Button(
            onClick = onReconnectNow,
            enabled = !coord.isOperationInProgress,
            modifier =
              Modifier.weight(1f)
                .minimumInteractiveComponentSize()
                .testTag("reconnect_now_button"),
          ) {
            Text("Reintentar login")
          }
        }
      }
    }

    // Location permission / GPS alert if SSID hidden or blocked by Android
    val locationBlockReason = net.ssidLocationBlockReason()
    if (!net.hasLocationPermission || !net.isLocationServiceEnabled) {
      Surface(
        color = NautaTheme.diagnostic.warningContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().testTag("dashboard_location_alert_banner"),
      ) {
        Column(
          modifier = Modifier.padding(14.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
              imageVector = Icons.Outlined.LocationOn,
              contentDescription = null,
              tint = NautaTheme.diagnostic.warning,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
              text =
                when {
                  locationBlockReason == SsidLocationBlockReason.PERMISSION_DENIED ->
                    "Alerta: no se puede verificar el SSID (sin permiso)"
                  locationBlockReason == SsidLocationBlockReason.LOCATION_SERVICES_DISABLED ->
                    "Alerta: no se puede verificar el SSID (ubicación apagada)"
                  !net.hasLocationPermission -> "Ubicación necesaria para verificar el SSID"
                  else -> "Servicios de ubicación desactivados"
                },
              style = MaterialTheme.typography.titleSmall,
              color = NautaTheme.diagnostic.warning,
            )
          }
          Text(
            text =
              if (!net.hasLocationPermission) {
                "Android 10+ exige ubicación exacta (Precisa) para leer el nombre de la red Wi-Fi. Nauta Guardian nunca autenticará sin confirmar exactamente el SSID objetivo."
              } else {
                "Android bloquea el nombre del Wi-Fi mientras los Servicios de ubicación (GPS/Ubicación) estén desactivados. Actívalos para verificar el SSID y permitir la reconexión."
              },
            style = MaterialTheme.typography.bodySmall,
          )
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!net.hasLocationPermission) {
              Button(
                onClick = onRequestLocationPermission,
                modifier =
                  Modifier.minimumInteractiveComponentSize().testTag("grant_location_banner_button"),
              ) {
                Text("Conceder permiso")
              }
              OutlinedButton(
                onClick = onOpenAppSettings,
                modifier = Modifier.minimumInteractiveComponentSize(),
              ) {
                Text("Ajustes app")
              }
            } else {
              Button(
                onClick = onOpenLocationSettings,
                modifier =
                  Modifier.minimumInteractiveComponentSize().testTag("enable_location_services_button"),
              ) {
                Text("Activar ubicación")
              }
            }
          }
        }
      }
    }

    // Missing credentials alert
    if (!coord.credentialStatus.hasStoredCredentials) {
      Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Row(
          modifier = Modifier.padding(14.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = "Credenciales NAUTA no configuradas",
              style = MaterialTheme.typography.titleSmall,
              color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
              text = "Configura tu usuario y contraseña cifrados para habilitar la reconexión.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
          }
          Spacer(modifier = Modifier.width(8.dp))
          OutlinedButton(
            onClick = onOpenSettings,
            modifier =
              Modifier.minimumInteractiveComponentSize().testTag("dashboard_go_settings_button"),
          ) {
            Text("Configurar")
          }
        }
      }
    }

    // Recoverable Error Banner
    coord.recoverableErrorReason?.let { errReason ->
      Surface(
        color = NautaTheme.diagnostic.errorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().testTag("dashboard_error_banner"),
      ) {
        Column(
          modifier = Modifier.padding(14.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
              imageVector = Icons.Outlined.ErrorOutline,
              contentDescription = null,
              tint = NautaTheme.diagnostic.error,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
              text = "Error recuperable",
              style = MaterialTheme.typography.titleSmall,
              color = NautaTheme.diagnostic.error,
            )
          }
          Text(
            text = errReason,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
          )
        }
      }
    }

    // Session Timing & Network Telemetry Card
    TelemetrySectionCard(
      title = "Estado de Sesión y Tiempos",
      subtitle = session.sessionNote,
      icon = Icons.Outlined.Timer,
    ) {
      val detectedSsid =
        when (val s = net.ssidState) {
          is SsidState.Resolved -> s.normalizedSsid
          is SsidState.Unknown -> "No verificado (${s.reason})"
        }
      val ssidMatchLabel =
        when (net.ssidMatch) {
          SsidMatchResult.MATCH -> "Coincide exactamente"
          SsidMatchResult.MISMATCH -> "SSID distinto (bloqueado)"
          SsidMatchResult.UNKNOWN_CURRENT_SSID -> "SSID desconocido (bloqueado)"
          SsidMatchResult.NO_TARGET_CONFIGURED -> "Sin objetivo"
        }

      TelemetryKeyValueRow(label = "SSID objetivo", value = coord.settings.targetSsid, monoValue = true)
      TelemetryKeyValueRow(label = "SSID actual", value = "$detectedSsid • $ssidMatchLabel", monoValue = true)
      TelemetryKeyValueRow(label = "Enlace local", value = net.localLinkSummary, monoValue = true)

      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))

      val elapsedText =
        uiState.elapsedSecondsLive?.let { SessionTracker.formatDuration(it) }
          ?: when (session.origin) {
            SessionOrigin.UNKNOWN_AFTER_RESTART -> "Desconocido tras reinicio"
            else -> "Sin sesión activa"
          }
      val remainingText =
        when (val rt = session.remainingTime) {
          is RemainingTimeResult.Confirmed ->
            "${SessionTracker.formatDuration(rt.remainingSeconds)} (${rt.portalSource})"
          is RemainingTimeResult.Unavailable -> "No disponible"
        }
      val lastCheckText =
        session.lastCheckEpochMs?.let { formatTime(it) } ?: "Sin comprobaciones aún"

      TelemetryKeyValueRow(
        label = "Tiempo transcurrido",
        value = elapsedText,
        monoValue = true,
        valueColor =
          if (uiState.elapsedSecondsLive != null) NautaTheme.diagnostic.success
          else MaterialTheme.colorScheme.onSurfaceVariant,
      )
      TelemetryKeyValueRow(
        label = "Tiempo restante",
        value = remainingText,
        monoValue = session.remainingTime is RemainingTimeResult.Confirmed,
      )
      TelemetryKeyValueRow(
        label = "Última comprobación",
        value = lastCheckText,
        monoValue = true,
      )
      uiState.retryCountdownSeconds?.let { countdown ->
        TelemetryKeyValueRow(
          label = "Próximo reintento",
          value = "${countdown}s (intento #${coord.consecutiveFailures + 1})",
          monoValue = true,
          valueColor = NautaTheme.diagnostic.warning,
        )
      }

      if (coord.connectionState == GuardianConnectionState.CONNECTED ||
        session.lastValidSnapshot != null
      ) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
        OutlinedButton(
          onClick = { showLogoutConfirmDialog = true },
          enabled = !coord.isOperationInProgress && !coord.isLoggingOut,
          modifier =
            Modifier.fillMaxWidth()
              .minimumInteractiveComponentSize()
              .testTag("dashboard_logout_button"),
        ) {
          Icon(imageVector = Icons.AutoMirrored.Outlined.Logout, contentDescription = null)
          Spacer(modifier = Modifier.width(6.dp))
          Text(if (coord.isLoggingOut) "Cerrando sesión…" else "Cerrar sesión NAUTA")
        }
      }
    }

    if (showLogoutConfirmDialog) {
      AlertDialog(
        onDismissRequest = { showLogoutConfirmDialog = false },
        title = { Text("¿Cerrar sesión en el portal?") },
        text = {
          Text(
            "Se enviará la solicitud de desconexión manual a LogoutServlet y se pausará la automatización para evitar que vuelva a conectarse de inmediato.",
          )
        },
        confirmButton = {
          TextButton(
            onClick = {
              showLogoutConfirmDialog = false
              onLogoutSession()
            },
            modifier = Modifier.testTag("confirm_logout_button"),
          ) {
            Text("Cerrar sesión")
          }
        },
        dismissButton = {
          TextButton(onClick = { showLogoutConfirmDialog = false }) {
            Text("Cancelar")
          }
        },
      )
    }

    // Android Platform Limits Card
    Surface(
      color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
      shape = RoundedCornerShape(14.dp),
      modifier = Modifier.fillMaxWidth(),
    ) {
      Row(
        modifier = Modifier.padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
      ) {
        Icon(
          imageVector = Icons.Outlined.Info,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(20.dp),
        )
        Text(
          text =
            "Límites de Android: el servicio en primer plano acompaña la monitorización activa, pero el sistema operativo puede pausarlo por cuotas de batería/tiempo (Doze o Android 15+) o al cerrar el proceso. Tras reiniciar, el estado se verifica desde cero.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }

    Spacer(modifier = Modifier.height(12.dp))
  }
}

@Composable
private fun stateVisuals(
  state: GuardianConnectionState,
  ssidMatch: SsidMatchResult,
): Pair<String, BadgeTone> =
  when (state) {
    GuardianConnectionState.WIFI_DISCONNECTED -> "Wi-Fi desconectada" to BadgeTone.NEUTRAL
    GuardianConnectionState.WRONG_SSID ->
      if (ssidMatch == SsidMatchResult.UNKNOWN_CURRENT_SSID) {
        "SSID sin verificar" to BadgeTone.WARNING
      } else {
        "Red Wi-Fi distinta" to BadgeTone.WARNING
      }
    GuardianConnectionState.CHECKING_CONNECTIVITY -> "Comprobando conectividad" to BadgeTone.INFO
    GuardianConnectionState.CONNECTED_NO_INTERNET -> "Wi-Fi sin Internet" to BadgeTone.ERROR
    GuardianConnectionState.CAPTIVE_PORTAL_DETECTED -> "Portal cautivo detectado" to BadgeTone.WARNING
    GuardianConnectionState.AUTHENTICATING -> "Autenticando en NAUTA" to BadgeTone.INFO
    GuardianConnectionState.CONNECTED -> "Conectado" to BadgeTone.SUCCESS
    GuardianConnectionState.SESSION_EXPIRED -> "Sesión expirada" to BadgeTone.WARNING
    GuardianConnectionState.RETRY_WAIT -> "Esperando reintento" to BadgeTone.WARNING
    GuardianConnectionState.ERROR -> "Error recuperable" to BadgeTone.ERROR
  }

private fun formatTime(epochMs: Long): String {
  val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
  return fmt.format(Date(epochMs))
}
