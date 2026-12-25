package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.WifiFind
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.android.network.SsidLocationBlockReason
import com.example.android.network.SsidMatchResult
import com.example.android.network.SsidState
import com.example.core.connectivity.InternetCheckResult
import com.example.core.connectivity.ProbeCategory
import com.example.core.coordinator.AutomationStepId
import com.example.core.coordinator.AutomationStepStatus
import com.example.ui.NautaGuardianUiState
import com.example.ui.components.BadgeTone
import com.example.ui.components.StatusPill
import com.example.ui.components.TelemetryKeyValueRow
import com.example.ui.components.TelemetrySectionCard
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.NautaTheme

@Composable
fun ConfiguredAutomationStepsCard(
  uiState: NautaGuardianUiState,
  onRunAllSteps: () -> Unit,
  onRunStep: (AutomationStepId) -> Unit,
) {
  val coord = uiState.coordinatorState
  val busy =
    uiState.isRunningConfiguredFlow ||
      uiState.runningConfiguredStep != null ||
      coord.isOperationInProgress

  TelemetrySectionCard(
    title = "Pruebas de Automatización (Config)",
    subtitle = "Sincronizado en tiempo real con Panel • SSID, portal y credenciales cifradas",
    icon = Icons.Outlined.VerifiedUser,
  ) {
    Surface(
      color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
      shape = RoundedCornerShape(10.dp),
      modifier = Modifier.fillMaxWidth(),
    ) {
      Column(
        modifier = Modifier.padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        TelemetryKeyValueRow(
          label = "SSID configurado",
          value = coord.settings.targetSsid.ifBlank { "(sin configurar)" },
          monoValue = true,
        )
        TelemetryKeyValueRow(
          label = "Credenciales",
          value =
            if (coord.credentialStatus.hasStoredCredentials) {
              "${coord.credentialStatus.maskedUsername ?: "***"} (cifradas)"
            } else {
              "No guardadas en Config"
            },
          monoValue = true,
        )
        TelemetryKeyValueRow(
          label = "Portal configurado",
          value = coord.settings.portalEntryUrl,
          monoValue = true,
        )
      }
    }

    Button(
      onClick = onRunAllSteps,
      enabled = !busy,
      modifier =
        Modifier.fillMaxWidth()
          .minimumInteractiveComponentSize()
          .testTag("run_configured_flow_button"),
    ) {
      if (uiState.isRunningConfiguredFlow) {
        CircularProgressIndicator(
          modifier = Modifier.size(18.dp),
          strokeWidth = 2.dp,
          color = MaterialTheme.colorScheme.onPrimary,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text("Ejecutando flujo paso a paso…")
      } else {
        Icon(imageVector = Icons.Outlined.PlayArrow, contentDescription = null)
        Spacer(modifier = Modifier.width(6.dp))
        Text("Probar flujo completo (Config)")
      }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
      AutomationStepId.entries.forEach { stepId ->
        val report = uiState.configuredStepReports[stepId]
        val status = report?.status ?: AutomationStepStatus.PENDING
        val (statusLabel, tone) = stepStatusVisuals(status)
        val isThisRunning =
          uiState.runningConfiguredStep == stepId || status == AutomationStepStatus.RUNNING

        Surface(
          color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
          shape = RoundedCornerShape(10.dp),
          modifier = Modifier.fillMaxWidth(),
        ) {
          Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Column(
                modifier = Modifier.weight(1f).padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
              ) {
                Text(
                  text = stepId.label,
                  style = MaterialTheme.typography.titleSmall,
                )
                StatusPill(label = statusLabel, tone = tone)
              }
              OutlinedButton(
                onClick = { onRunStep(stepId) },
                enabled = !busy,
                modifier =
                  Modifier.minimumInteractiveComponentSize()
                    .testTag("run_configured_step_${stepId.stepNumber}"),
              ) {
                if (isThisRunning) {
                  CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                } else {
                  Text("Probar")
                }
              }
            }
            if (report != null && status != AutomationStepStatus.PENDING) {
              Text(
                text = report.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      }
    }
  }
}

@Composable
fun ManualSsidCheckCard(
  uiState: NautaGuardianUiState,
  onManualSsidChanged: (String) -> Unit,
  onVerifyManualSsid: () -> Unit,
  onRequestLocationPermission: () -> Unit,
  onOpenLocationSettings: () -> Unit = {},
  onOpenAppSettings: () -> Unit = {},
) {
  val net = uiState.networkSnapshot
  val matchResult = uiState.manualSsidComparison
  val locationBlockReason = net.ssidLocationBlockReason()
  val (matchLabel, matchTone) =
    when (matchResult) {
      SsidMatchResult.MATCH -> "COINCIDE" to BadgeTone.SUCCESS
      SsidMatchResult.MISMATCH -> "SSID DISTINTO" to BadgeTone.ERROR
      SsidMatchResult.UNKNOWN_CURRENT_SSID -> "SSID DESCONOCIDO" to BadgeTone.WARNING
      SsidMatchResult.NO_TARGET_CONFIGURED -> "SIN OBJETIVO" to BadgeTone.NEUTRAL
    }

  TelemetrySectionCard(
    title = "Control Manual: Verificar SSID Wi-Fi",
    subtitle = "Prueba en vivo sin modificar el SSID guardado en Config",
    icon = Icons.Outlined.WifiFind,
    headerTrailing = { StatusPill(label = matchLabel, tone = matchTone) },
  ) {
    if (!net.hasLocationPermission || !net.isLocationServiceEnabled) {
      Surface(
        color = NautaTheme.diagnostic.warningContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().testTag("advanced_location_alert_banner"),
      ) {
        Column(
          modifier = Modifier.padding(10.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
              imageVector = Icons.Outlined.LocationOn,
              contentDescription = null,
              tint = NautaTheme.diagnostic.warning,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text =
                when (locationBlockReason) {
                  SsidLocationBlockReason.PERMISSION_DENIED ->
                    "No se puede verificar el SSID: falta permiso de ubicación"
                  SsidLocationBlockReason.LOCATION_SERVICES_DISABLED ->
                    "No se puede verificar el SSID: ubicación (GPS) apagada"
                  SsidLocationBlockReason.NONE ->
                    if (!net.hasLocationPermission) "Permiso de ubicación requerido para leer el SSID"
                    else "Servicios de ubicación desactivados para leer el SSID"
                },
              style = MaterialTheme.typography.labelLarge,
              color = NautaTheme.diagnostic.warning,
            )
          }
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!net.hasLocationPermission) {
              OutlinedButton(
                onClick = onRequestLocationPermission,
                modifier = Modifier.minimumInteractiveComponentSize(),
              ) {
                Text("Conceder permiso")
              }
              OutlinedButton(
                onClick = onOpenAppSettings,
                modifier = Modifier.minimumInteractiveComponentSize(),
              ) {
                Text("Ajustes")
              }
            } else {
              OutlinedButton(
                onClick = onOpenLocationSettings,
                modifier = Modifier.minimumInteractiveComponentSize(),
              ) {
                Text("Activar ubicación")
              }
            }
          }
        }
      }
    }

    OutlinedTextField(
      value = uiState.manualSsidInput,
      onValueChange = onManualSsidChanged,
      label = { Text("SSID manual a comprobar") },
      placeholder = { Text("WIFI_ETECSA") },
      singleLine = true,
      modifier = Modifier.fillMaxWidth().testTag("manual_ssid_input"),
    )

    Button(
      onClick = onVerifyManualSsid,
      modifier =
        Modifier.fillMaxWidth()
          .minimumInteractiveComponentSize()
          .testTag("verify_manual_ssid_button"),
    ) {
      Text("Verificar SSID Wi-Fi")
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))

    val resolvedText =
      when (val s = net.ssidState) {
        is SsidState.Resolved -> s.normalizedSsid
        is SsidState.Unknown -> "No verificado (${s.reason})"
      }
    TelemetryKeyValueRow(
      label = "Wi-Fi conectada",
      value = if (net.isWifiConnected) "Sí" else "No",
      monoValue = true,
    )
    TelemetryKeyValueRow(
      label = "SSID actual",
      value = resolvedText,
      monoValue = true,
    )
    TelemetryKeyValueRow(
      label = "Enlace local",
      value = net.localLinkSummary,
      monoValue = true,
    )
    TelemetryKeyValueRow(
      label = "Validación / Cautivo OS",
      value = "validada=${net.isSystemValidated} • cautivo=${net.isSystemCaptivePortal}",
      monoValue = true,
    )
    TelemetryKeyValueRow(
      label = "DNS Privado OS",
      value =
        if (net.isPrivateDnsActive) "Activo (${net.privateDnsServerName ?: "Automático"})"
        else "Inactivo",
      monoValue = true,
    )
    TelemetryKeyValueRow(
      label = "Permiso / GPS",
      value = "permiso=${net.hasLocationPermission} • ubicación=${net.isLocationServiceEnabled}",
      monoValue = true,
    )
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ManualInternetDnsProbeCard(
  uiState: NautaGuardianUiState,
  onCustomDnsChanged: (String) -> Unit,
  onCustomEndpointChanged: (String) -> Unit,
  onAddProbeEndpoint: () -> Unit,
  onResetProbeEndpoints: () -> Unit,
  onRunInternetCheck: () -> Unit,
) {
  val dnsPresets = listOf("" to "DNS Sistema", "1.1.1.1" to "1.1.1.1", "8.8.8.8" to "8.8.8.8", "9.9.9.9" to "9.9.9.9")

  TelemetrySectionCard(
    title = "Control Manual: Internet y DNS",
    subtitle = "Sondea endpoints 204 usando DNS del sistema o una IP DNS personalizada",
    icon = Icons.Outlined.Public,
  ) {
    OutlinedTextField(
      value = uiState.customDnsInput,
      onValueChange = onCustomDnsChanged,
      label = { Text("Servidor DNS personalizado (vacío = Sistema)") },
      placeholder = { Text("1.1.1.1 o 192.168.1.1:53") },
      leadingIcon = { Icon(imageVector = Icons.Outlined.Dns, contentDescription = null) },
      singleLine = true,
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
      modifier = Modifier.fillMaxWidth().testTag("custom_dns_input"),
    )

    FlowRow(
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      dnsPresets.forEach { (dnsValue, label) ->
        val selected = uiState.customDnsInput.trim() == dnsValue
        FilterChip(
          selected = selected,
          onClick = { onCustomDnsChanged(dnsValue) },
          label = { Text(label) },
          modifier = Modifier.testTag("dns_preset_${dnsValue.ifEmpty { "system" }}"),
        )
      }
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      OutlinedTextField(
        value = uiState.customEndpointInput,
        onValueChange = onCustomEndpointChanged,
        label = { Text("Sonda 204 personalizada") },
        placeholder = { Text("https://connectivitycheck.gstatic.com/generate_204") },
        singleLine = true,
        modifier = Modifier.weight(1f).testTag("custom_probe_endpoint_input"),
      )
      OutlinedButton(
        onClick = onAddProbeEndpoint,
        modifier = Modifier.minimumInteractiveComponentSize().testTag("add_probe_endpoint_button"),
      ) {
        Text("Añadir")
      }
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = "${uiState.probeEndpoints.size} sonda(s) activas",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      OutlinedButton(
        onClick = onResetProbeEndpoints,
        modifier = Modifier.minimumInteractiveComponentSize().testTag("reset_probe_endpoints_button"),
      ) {
        Text("Restaurar sondas")
      }
    }

    Button(
      onClick = onRunInternetCheck,
      enabled = !uiState.isCheckingInternet,
      modifier =
        Modifier.fillMaxWidth()
          .minimumInteractiveComponentSize()
          .testTag("run_manual_internet_check_button"),
    ) {
      if (uiState.isCheckingInternet) {
        CircularProgressIndicator(
          modifier = Modifier.size(18.dp),
          strokeWidth = 2.dp,
          color = MaterialTheme.colorScheme.onPrimary,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text("Sondeando conectividad…")
      } else {
        Text("Sondear Internet (204)")
      }
    }

    uiState.internetResult?.let { result ->
      val (statusLabel, tone, summary) =
        when (result) {
          is InternetCheckResult.InternetAvailable ->
            Triple(
              "Internet Disponible",
              BadgeTone.SUCCESS,
              "${result.confirmedEndpointCount}/${result.probes.size} sondas confirmaron HTTP 204.",
            )
          is InternetCheckResult.CaptivePortalDetected ->
            Triple(
              "Portal Cautivo Detectado",
              BadgeTone.WARNING,
              "${result.evidence}${result.portalTarget?.let { " • destino=$it" } ?: ""}",
            )
          is InternetCheckResult.NoInternet ->
            Triple("Sin Internet", BadgeTone.ERROR, result.reason)
          is InternetCheckResult.Inconclusive ->
            Triple("Resultado Inconcluso", BadgeTone.WARNING, result.reason)
        }

      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
      StatusPill(label = statusLabel, tone = tone)
      TelemetryKeyValueRow(
        label = "DNS utilizado",
        value = result.dnsServerUsed ?: "DNS del sistema",
        monoValue = true,
      )
      Text(
        text = summary,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface,
      )

      result.probes.forEach { probe ->
        val probeTone =
          when (probe.category) {
            ProbeCategory.INTERNET_REACHABLE -> BadgeTone.SUCCESS
            ProbeCategory.CAPTIVE_PORTAL_REDIRECT,
            ProbeCategory.CAPTIVE_PORTAL_CONTENT, -> BadgeTone.WARNING
            ProbeCategory.TLS_FAILURE,
            ProbeCategory.NETWORK_FAILURE,
            ProbeCategory.UNEXPECTED_HTTP, -> BadgeTone.ERROR
          }
        Surface(
          color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
          shape = RoundedCornerShape(10.dp),
          modifier = Modifier.fillMaxWidth(),
        ) {
          Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = probe.endpoint.id,
                style =
                  MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFontFamily),
              )
              StatusPill(
                label = "${probe.httpStatus ?: "ERR"} • ${probe.latencyMs}ms",
                tone = probeTone,
              )
            }
            Text(
              text = probe.detail,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (probe.resolvedAddresses.isNotEmpty()) {
              Text(
                text = "IPs resueltas: ${probe.resolvedAddresses.joinToString(", ")}",
                style =
                  MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                color = MaterialTheme.colorScheme.primary,
              )
            }
            probe.redirectLocation?.let { loc ->
              Text(
                text = "Redirección: $loc",
                style =
                  MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                color = NautaTheme.diagnostic.warning,
              )
            }
          }
        }
      }
    }
  }
}

private fun stepStatusVisuals(status: AutomationStepStatus): Pair<String, BadgeTone> =
  when (status) {
    AutomationStepStatus.PENDING -> "Pendiente" to BadgeTone.NEUTRAL
    AutomationStepStatus.RUNNING -> "Ejecutando" to BadgeTone.INFO
    AutomationStepStatus.PASSED -> "OK" to BadgeTone.SUCCESS
    AutomationStepStatus.WARNING -> "Aviso" to BadgeTone.WARNING
    AutomationStepStatus.SKIPPED -> "Omitido" to BadgeTone.NEUTRAL
    AutomationStepStatus.BLOCKED -> "Bloqueado" to BadgeTone.WARNING
    AutomationStepStatus.FAILED -> "Fallo" to BadgeTone.ERROR
  }
