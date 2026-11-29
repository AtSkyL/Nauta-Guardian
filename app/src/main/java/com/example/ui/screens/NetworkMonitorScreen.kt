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
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.android.network.NetworkInspector
import com.example.android.network.SsidMatchResult
import com.example.android.network.SsidState
import com.example.core.connectivity.InternetCheckResult
import com.example.core.connectivity.ProbeCategory
import com.example.ui.NautaGuardianUiState
import com.example.ui.components.BadgeTone
import com.example.ui.components.StatusPill
import com.example.ui.components.TelemetryKeyValueRow
import com.example.ui.components.TelemetrySectionCard
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.NautaTheme

@Composable
fun NetworkMonitorScreen(
  uiState: NautaGuardianUiState,
  onTargetSsidChanged: (String) -> Unit,
  onRefreshNetwork: () -> Unit,
  onRequestLocationPermission: () -> Unit,
  onCustomEndpointChanged: (String) -> Unit,
  onAddEndpoint: () -> Unit,
  onResetEndpoints: () -> Unit,
  onRunInternetCheck: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val snap = uiState.networkSnapshot
  val scrollState = rememberScrollState()

  Column(
    modifier = modifier.fillMaxSize().verticalScroll(scrollState).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    // Hero Telemetry Header Banner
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
              text = "Fase 1 • Prueba Técnica",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.85f),
            )
            Text(
              text = "Monitor Wi-Fi y Conectividad",
              style = MaterialTheme.typography.headlineSmall,
              color = MaterialTheme.colorScheme.onPrimary,
            )
          }
          Icon(
            imageVector = if (snap.isWifiConnected) Icons.Outlined.Wifi else Icons.Outlined.WifiOff,
            contentDescription = "Estado Wi-Fi",
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(32.dp),
          )
        }
        Text(
          text =
            "Distingue enlace Wi-Fi local de acceso real a Internet mediante múltiples sondas HTTP sin aceptar HTTP 200 ciegamente.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.9f),
        )
      }
    }

    // Location Permission Banner if needed for SSID
    if (!snap.hasLocationPermission) {
      Surface(
        color = NautaTheme.diagnostic.warningContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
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
              text = "Permiso de ubicación necesario para leer SSID",
              style = MaterialTheme.typography.titleSmall,
              color = NautaTheme.diagnostic.warning,
            )
          }
          Text(
            text = NetworkInspector.permissionDocumentationSummary(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Button(
            onClick = onRequestLocationPermission,
            modifier =
              Modifier.minimumInteractiveComponentSize()
                .testTag("request_location_permission_button"),
          ) {
            Text("Conceder permiso de ubicación")
          }
        }
      }
    }

    // NetworkInspector Card
    TelemetrySectionCard(
      title = "NetworkInspector",
      subtitle = snap.lastEvent,
      icon = Icons.Outlined.Wifi,
      headerTrailing = {
        IconButton(
          onClick = onRefreshNetwork,
          modifier =
            Modifier.minimumInteractiveComponentSize().testTag("refresh_network_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Refresh,
            contentDescription = "Actualizar estado de red",
          )
        }
      },
    ) {
      OutlinedTextField(
        value = uiState.targetSsidInput,
        onValueChange = onTargetSsidChanged,
        label = { Text("SSID objetivo (ej. WIFI_ETECSA)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("target_ssid_input"),
      )

      val matchBadge =
        when (snap.ssidMatch) {
          SsidMatchResult.MATCH -> "SSID coincidente" to BadgeTone.SUCCESS
          SsidMatchResult.MISMATCH -> "SSID distinto" to BadgeTone.ERROR
          SsidMatchResult.UNKNOWN_CURRENT_SSID -> "SSID no resuelto" to BadgeTone.WARNING
          SsidMatchResult.NO_TARGET_CONFIGURED -> "Sin objetivo" to BadgeTone.NEUTRAL
        }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        StatusPill(
          label = if (snap.isWifiConnected) "Wi-Fi Conectada" else "Sin Wi-Fi",
          tone = if (snap.isWifiConnected) BadgeTone.INFO else BadgeTone.NEUTRAL,
        )
        StatusPill(label = matchBadge.first, tone = matchBadge.second)
      }

      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))

      val ssidText =
        when (val s = snap.ssidState) {
          is SsidState.Resolved -> s.normalizedSsid
          is SsidState.Unknown -> "<desconocido> (${s.reason})"
        }
      TelemetryKeyValueRow(label = "SSID detectado", value = ssidText, monoValue = true)
      TelemetryKeyValueRow(
        label = "Enlace local",
        value = snap.localLinkSummary,
        monoValue = true,
      )
      TelemetryKeyValueRow(
        label = "Capacidad INTERNET",
        value = if (snap.hasInternetCapability) "Sí (NET_CAPABILITY_INTERNET)" else "No",
      )
      TelemetryKeyValueRow(
        label = "Validación del sistema",
        value =
          when {
            snap.isSystemCaptivePortal -> "Portal cautivo marcado por Android"
            snap.isSystemValidated -> "Validado por Android (VALIDATED)"
            snap.isWifiConnected -> "Solo enlace local (no validado)"
            else -> "Inactivo"
          },
        valueColor =
          when {
            snap.isSystemCaptivePortal -> NautaTheme.diagnostic.warning
            snap.isSystemValidated -> NautaTheme.diagnostic.success
            else -> MaterialTheme.colorScheme.onSurface
          },
      )
      TelemetryKeyValueRow(
        label = "Permiso / GPS",
        value =
          "Permiso=${if (snap.hasLocationPermission) "OK" else "Denegado"} • Ubicación=${if (snap.isLocationServiceEnabled) "Activa" else "Inactiva"}",
      )
      TelemetryKeyValueRow(
        label = "DNS Privado",
        value =
          if (snap.isPrivateDnsActive) {
            "Activo (${snap.privateDnsServerName ?: "Automático"})"
          } else {
            "Inactivo"
          },
        valueColor =
          if (snap.isPrivateDnsActive) NautaTheme.diagnostic.warning
          else MaterialTheme.colorScheme.onSurface,
      )
    }

    // InternetChecker Card
    TelemetrySectionCard(
      title = "InternetChecker (Multi-sonda)",
      subtitle = "${uiState.probeEndpoints.size} endpoints configurados • timeout breve",
      icon = Icons.Outlined.NetworkCheck,
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        OutlinedTextField(
          value = uiState.customEndpointInput,
          onValueChange = onCustomEndpointChanged,
          label = { Text("Añadir URL de sonda 204") },
          singleLine = true,
          modifier = Modifier.weight(1f).testTag("custom_probe_input"),
        )
        OutlinedButton(
          onClick = onAddEndpoint,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("add_probe_button"),
        ) {
          Icon(imageVector = Icons.Outlined.Add, contentDescription = "Añadir sonda")
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Button(
          onClick = onRunInternetCheck,
          enabled = !uiState.isCheckingInternet,
          modifier =
            Modifier.weight(1f)
              .minimumInteractiveComponentSize()
              .testTag("run_internet_check_button"),
        ) {
          if (uiState.isCheckingInternet) {
            CircularProgressIndicator(
              modifier = Modifier.size(18.dp),
              strokeWidth = 2.dp,
              color = MaterialTheme.colorScheme.onPrimary,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text("Comprobando…")
          } else {
            Icon(imageVector = Icons.Outlined.Public, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Comprobar Internet")
          }
        }
        OutlinedButton(
          onClick = onResetEndpoints,
          modifier =
            Modifier.minimumInteractiveComponentSize().testTag("reset_probes_button"),
        ) {
          Icon(imageVector = Icons.Outlined.RestartAlt, contentDescription = "Restablecer sondas")
        }
      }

      val check = uiState.internetResult
      if (check == null) {
        Surface(
          color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
          shape = RoundedCornerShape(12.dp),
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(
            text =
              "Pulsa 'Comprobar Internet' para verificar acceso real frente a portal cautivo o corte de red.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(12.dp),
          )
        }
      } else {
        val (statusTitle, tone, detailText) =
          when (check) {
            is InternetCheckResult.InternetAvailable ->
              Triple(
                "Internet disponible",
                BadgeTone.SUCCESS,
                "${check.confirmedEndpointCount} de ${check.probes.size} sondas devolvieron 204 verificado.",
              )
            is InternetCheckResult.CaptivePortalDetected ->
              Triple(
                "Portal cautivo detectado",
                BadgeTone.WARNING,
                check.portalTarget?.let { "${check.evidence} -> $it" } ?: check.evidence,
              )
            is InternetCheckResult.NoInternet ->
              Triple("Sin acceso a Internet", BadgeTone.ERROR, check.reason)
            is InternetCheckResult.Inconclusive ->
              Triple("Resultado inconcluso", BadgeTone.NEUTRAL, check.reason)
          }

        StatusPill(label = statusTitle, tone = tone)
        Text(
          text = detailText,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurface,
        )

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          check.probes.forEach { probe ->
            val probeTone =
              when (probe.category) {
                ProbeCategory.INTERNET_REACHABLE -> BadgeTone.SUCCESS
                ProbeCategory.CAPTIVE_PORTAL_REDIRECT,
                ProbeCategory.CAPTIVE_PORTAL_CONTENT, -> BadgeTone.WARNING
                ProbeCategory.TLS_FAILURE,
                ProbeCategory.NETWORK_FAILURE, -> BadgeTone.ERROR
                ProbeCategory.UNEXPECTED_HTTP -> BadgeTone.NEUTRAL
              }
            Surface(
              color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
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
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Text(
                    text = probe.endpoint.id,
                    style =
                      MaterialTheme.typography.labelMedium.copy(
                        fontFamily = JetBrainsMonoFontFamily,
                        fontWeight = FontWeight.SemiBold,
                      ),
                  )
                  StatusPill(
                    label =
                      "${probe.httpStatus?.let { "HTTP $it" } ?: "ERR"} • ${probe.latencyMs}ms",
                    tone = probeTone,
                  )
                }
                Text(
                  text = probe.detail,
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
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
