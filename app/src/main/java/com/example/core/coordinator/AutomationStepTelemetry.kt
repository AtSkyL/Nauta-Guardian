package com.example.core.coordinator

import com.example.android.network.NetworkSnapshot
import com.example.android.network.SsidMatchResult
import com.example.android.network.SsidState
import com.example.core.connectivity.ConnectivityAssessment
import com.example.core.connectivity.ConnectivityEvaluation
import com.example.core.connectivity.InternetCheckResult
import com.example.core.nauta.NautaAuthResult
import com.example.core.nauta.NautaSessionInfo
import com.example.core.nauta.NautaSessionState
import com.example.core.nauta.PortalInspectionResult
import com.example.core.nauta.ProtocolVerificationStatus
import com.example.core.nauta.RemainingTimeResult
import com.example.core.nauta.SessionQueryResult
import com.example.core.nauta.SessionTracker

enum class AutomationStepId(
  val stepNumber: Int,
  val label: String,
) {
  CHECK_SSID(1, "1. Verificar Wi-Fi y SSID objetivo"),
  PROBE_INTERNET(2, "2. Sondeo conectividad 204"),
  INSPECT_PORTAL(3, "3. Descubrir e inspeccionar portal"),
  AUTHENTICATE_CONFIGURED(4, "4. Autenticar con credenciales cifradas"),
  QUERY_SESSION(5, "5. Consultar sesión y tiempo"),
}

enum class AutomationStepStatus {
  PENDING,
  RUNNING,
  PASSED,
  WARNING,
  SKIPPED,
  BLOCKED,
  FAILED,
}

data class AutomationStepReport(
  val step: AutomationStepId,
  val status: AutomationStepStatus = AutomationStepStatus.PENDING,
  val detail: String = "Sin ejecutar",
  val updatedAtEpochMs: Long? = null,
)

fun defaultAutomationStepReports(): Map<AutomationStepId, AutomationStepReport> =
  AutomationStepId.entries.associateWith { AutomationStepReport(step = it) }

object AutomationStepMapper {
  fun fromWifiSnapshot(netSnap: NetworkSnapshot): Pair<AutomationStepStatus, String> =
    when {
      !netSnap.isWifiConnected ->
        AutomationStepStatus.FAILED to "Wi-Fi desconectada (${netSnap.localLinkSummary})."
      netSnap.ssidMatch == SsidMatchResult.MATCH ->
        AutomationStepStatus.PASSED to
          "SSID '${netSnap.targetSsid}' verificado (${netSnap.localLinkSummary})."
      netSnap.ssidMatch == SsidMatchResult.UNKNOWN_CURRENT_SSID -> {
        val reason = (netSnap.ssidState as? SsidState.Unknown)?.reason ?: "desconocido"
        AutomationStepStatus.BLOCKED to
          "SSID sin verificar ($reason). Bloqueado por seguridad."
      }
      netSnap.ssidMatch == SsidMatchResult.NO_TARGET_CONFIGURED ->
        AutomationStepStatus.FAILED to "No hay SSID objetivo configurado en Config."
      else -> {
        val current = (netSnap.ssidState as? SsidState.Resolved)?.normalizedSsid ?: "<otra red>"
        AutomationStepStatus.BLOCKED to
          "Red '$current' no coincide con '${netSnap.targetSsid}'. Bloqueado."
      }
    }

  fun fromConnectivityEvaluation(evaluation: ConnectivityEvaluation): Pair<AutomationStepStatus, String> {
    val raw = evaluation.rawResult
    return when (evaluation.assessment) {
      ConnectivityAssessment.INTERNET_AVAILABLE -> fromInternetResult(raw)
      ConnectivityAssessment.CAPTIVE_PORTAL_DETECTED -> fromInternetResult(raw)
      ConnectivityAssessment.TRANSIENT_FAILURE_WITHIN_TOLERANCE ->
        AutomationStepStatus.WARNING to evaluation.summary
      ConnectivityAssessment.CONNECTION_DROPPED ->
        AutomationStepStatus.FAILED to "Sin salida a Internet: ${evaluation.summary}"
      ConnectivityAssessment.INCONCLUSIVE ->
        AutomationStepStatus.WARNING to "Sondeo inconcluso: ${evaluation.summary}"
    }
  }

  fun fromInternetResult(result: InternetCheckResult): Pair<AutomationStepStatus, String> {
    val dnsTag = result.dnsServerUsed?.let { " [DNS $it]" } ?: ""
    return when (result) {
      is InternetCheckResult.InternetAvailable ->
        AutomationStepStatus.PASSED to
          "Internet 204 confirmada (${result.confirmedEndpointCount}/${result.probes.size} sondas)$dnsTag."
      is InternetCheckResult.CaptivePortalDetected ->
        AutomationStepStatus.WARNING to
          "Portal cautivo detectado$dnsTag: ${result.evidence}${result.portalTarget?.let { " -> $it" } ?: ""}"
      is InternetCheckResult.NoInternet ->
        AutomationStepStatus.FAILED to "Sin salida a Internet$dnsTag: ${result.reason}"
      is InternetCheckResult.Inconclusive ->
        AutomationStepStatus.WARNING to "Sondeo inconcluso$dnsTag: ${result.reason}"
    }
  }

  fun fromPortalInspection(result: PortalInspectionResult): Pair<AutomationStepStatus, String> =
    when (result) {
      is PortalInspectionResult.TlsError ->
        AutomationStepStatus.FAILED to "Error TLS estricto: ${result.reason}"
      is PortalInspectionResult.NetworkError ->
        AutomationStepStatus.FAILED to
          "Portal inaccesible (${result.causeType}): ${result.message}"
      is PortalInspectionResult.Success -> {
        val r = result.report
        when (r.verificationStatus) {
          ProtocolVerificationStatus.OBSERVED_FORM_READY ->
            AutomationStepStatus.PASSED to
              "Formulario listo vía ${r.discoveryMode.name} (HTTP ${r.finalHttpStatus}, cookies=${r.cookieNamesOnly.joinToString().ifEmpty { "ninguna" }})."
          ProtocolVerificationStatus.ALREADY_LOGGED_IN_OR_STATUS_PAGE ->
            AutomationStepStatus.WARNING to
              "Portal muestra sesión ya activa (${r.finalUrlWithoutQuery})."
          else ->
            AutomationStepStatus.FAILED to
              "Respuesta sin formulario válido (${r.verificationStatus.name})."
        }
      }
    }

  fun fromAuthResult(
    authResult: NautaAuthResult,
    sourceLabel: String = "credenciales guardadas",
  ): Pair<AutomationStepStatus, String> =
    when (authResult) {
      is NautaAuthResult.Authenticated ->
        if (authResult.verifiedInternet) {
          AutomationStepStatus.PASSED to
            "Autenticado con $sourceLabel y verificado por 204 (${authResult.redirectTarget ?: "OK"})."
        } else {
          AutomationStepStatus.WARNING to
            "Portal respondió OK, pero Internet 204 aún no confirma."
        }
      is NautaAuthResult.SessionAlreadyActive ->
        if (authResult.verifiedInternet) {
          AutomationStepStatus.PASSED to "Sesión ya activa confirmada por portal y 204."
        } else {
          AutomationStepStatus.WARNING to "Portal indica sesión activa sin 204 confirmado."
        }
      is NautaAuthResult.InvalidCredentials ->
        AutomationStepStatus.FAILED to "Credenciales rechazadas ($sourceLabel): ${authResult.reason}"
      is NautaAuthResult.DuplicateOrBlocked ->
        AutomationStepStatus.BLOCKED to authResult.reason
      is NautaAuthResult.TlsError ->
        AutomationStepStatus.FAILED to "Error TLS estricto: ${authResult.reason}"
      is NautaAuthResult.NetworkError ->
        AutomationStepStatus.FAILED to
          "Error de red (${authResult.causeType}): ${authResult.message}"
      is NautaAuthResult.UnexpectedResponse ->
        AutomationStepStatus.FAILED to
          "HTTP ${authResult.httpStatus}: ${authResult.diagnosticSummary}"
      is NautaAuthResult.ProtocolNotVerified ->
        AutomationStepStatus.FAILED to authResult.message
    }

  fun fromSessionInfo(info: NautaSessionInfo): Pair<AutomationStepStatus, String> {
    val timeStr =
      when (val rt = info.remainingTime) {
        is RemainingTimeResult.Confirmed ->
          "${SessionTracker.formatDuration(rt.remainingSeconds)} (${rt.portalSource})"
        is RemainingTimeResult.Unavailable -> "No disponible (${rt.reason})"
      }
    val status =
      when (info.state) {
        NautaSessionState.ACTIVE_VERIFIED -> AutomationStepStatus.PASSED
        NautaSessionState.INTERNET_AVAILABLE_SESSION_UNVERIFIED -> AutomationStepStatus.WARNING
        NautaSessionState.EXPIRED_VERIFIED -> AutomationStepStatus.FAILED
        NautaSessionState.INCONCLUSIVE -> AutomationStepStatus.WARNING
      }
    return status to "${info.state.name} • Tiempo restante: $timeStr"
  }

  fun fromSessionQueryResult(result: SessionQueryResult): Pair<AutomationStepStatus, String> =
    when (result) {
      is SessionQueryResult.TlsError ->
        AutomationStepStatus.FAILED to "Error TLS al consultar sesión: ${result.reason}"
      is SessionQueryResult.StatusEvaluated -> fromSessionInfo(result.info)
    }
}
