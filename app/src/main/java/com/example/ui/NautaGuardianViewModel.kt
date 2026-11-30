package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.android.network.NetworkInspector
import com.example.android.network.NetworkSnapshot
import com.example.android.network.PortalAwareDns
import com.example.core.connectivity.InternetCheckResult
import com.example.core.connectivity.InternetChecker
import com.example.core.connectivity.InternetCheckerConfig
import com.example.core.connectivity.ProbeEndpoint
import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.InMemoryDiagnosticLogger
import com.example.core.logging.LogSeverity
import com.example.core.logging.SanitizedLogEntry
import com.example.core.nauta.DataSession
import com.example.core.nauta.NautaAuthResult
import com.example.core.nauta.NautaClient
import com.example.core.nauta.NautaClientConfig
import com.example.core.nauta.NautaSessionState
import com.example.core.nauta.PortalInspectionResult
import com.example.core.nauta.RemainingTimeResult
import com.example.core.nauta.SessionQueryResult
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class Fase1Tab {
  MONITOR,
  PORTAL,
  REPORT,
}

data class LastValidSessionSnapshot(
  val state: NautaSessionState,
  val remainingTime: RemainingTimeResult,
  val dataSession: DataSession,
  val capturedAtEpochMs: Long,
  val sourceLabel: String,
)

data class NautaGuardianUiState(
  val activeTab: Fase1Tab = Fase1Tab.MONITOR,
  val targetSsidInput: String = "WIFI_ETECSA",
  val networkSnapshot: NetworkSnapshot = NetworkSnapshot(),
  val customEndpointInput: String = "",
  val probeEndpoints: List<ProbeEndpoint> = InternetCheckerConfig.defaultEndpoints(),
  val isCheckingInternet: Boolean = false,
  val internetResult: InternetCheckResult? = null,
  val portalUrlInput: String = NautaClientConfig.DEFAULT_PORTAL_URL,
  val isInspectingPortal: Boolean = false,
  val portalInspectionResult: PortalInspectionResult? = null,
  val usernameInput: String = "",
  val passwordInput: String = "",
  val isAuthenticating: Boolean = false,
  val authResult: NautaAuthResult? = null,
  val queryEndpointInput: String = "",
  val isQueryingSession: Boolean = false,
  val sessionQueryResult: SessionQueryResult? = null,
  val lastValidSessionSnapshot: LastValidSessionSnapshot? = null,
  val logs: List<SanitizedLogEntry> = emptyList(),
)

class NautaGuardianViewModel private constructor(
  application: Application,
  private val logger: DiagnosticLogger,
  private val networkInspector: NetworkInspector,
  private val internetEngine: HttpClientEngine,
  private val portalEngine: HttpClientEngine,
) : AndroidViewModel(application) {

  constructor(
    application: Application,
    logger: DiagnosticLogger,
    engineFactory: () -> HttpClientEngine,
  ) : this(
    application = application,
    logger = logger,
    networkInspector = NetworkInspector(application, logger),
    internetEngine = engineFactory(),
    portalEngine = engineFactory(),
  )

  @Suppress("unused")
  constructor(application: Application) : this(
    application = application,
    logger = InMemoryDiagnosticLogger(),
    useDefaultAndroidEngines = true,
  )

  private constructor(
    application: Application,
    logger: DiagnosticLogger,
    @Suppress("UNUSED_PARAMETER") useDefaultAndroidEngines: Boolean,
  ) : this(
    application = application,
    logger = logger,
    networkInspector = NetworkInspector(application, logger),
    useDefaultAndroidEngines = true,
  )

  private constructor(
    application: Application,
    logger: DiagnosticLogger,
    networkInspector: NetworkInspector,
    @Suppress("UNUSED_PARAMETER") useDefaultAndroidEngines: Boolean,
    @Suppress("UNUSED_PARAMETER") marker: Int = 0,
  ) : this(
    application = application,
    logger = logger,
    networkInspector = networkInspector,
    internetEngine = OkHttp.create(),
    portalEngine =
      OkHttp.create {
        config {
          connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
          dns(
            PortalAwareDns(
              logger = logger,
              contextProvider = { networkInspector.currentWifiNetworkContext() },
            ),
          )
        }
      },
  )

  private val internetChecker = InternetChecker(internetEngine, logger)
  private val nautaClient = NautaClient(this.portalEngine, internetChecker, logger)

  private val internalState = MutableStateFlow(NautaGuardianUiState())

  val uiState: StateFlow<NautaGuardianUiState> =
    combine(internalState, networkInspector.snapshot, logger.entries) { state, netSnap, logs ->
      state.copy(networkSnapshot = netSnap, logs = logs)
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000L),
      initialValue = NautaGuardianUiState(),
    )

  init {
    networkInspector.startMonitoring()
    logger.log(
      "Fase1",
      LogSeverity.INFO,
      "Prueba técnica iniciada. TLS validado estrictamente; credenciales sin almacenamiento persistente.",
    )
  }

  fun selectTab(tab: Fase1Tab) {
    internalState.update { it.copy(activeTab = tab) }
  }

  fun updateTargetSsid(value: String) {
    internalState.update { it.copy(targetSsidInput = value) }
    networkInspector.setTargetSsid(value)
  }

  fun refreshNetworkState() {
    networkInspector.refreshSnapshot("Verificación manual de estado de red")
  }

  fun onPermissionResult(granted: Boolean) {
    logger.log(
      "Permisos",
      if (granted) LogSeverity.SUCCESS else LogSeverity.WARNING,
      if (granted) "Permiso de ubicación concedido para lectura de SSID."
      else "Permiso de ubicación denegado; el SSID puede aparecer como <unknown ssid>.",
    )
    networkInspector.refreshSnapshot(
      if (granted) "Permiso de ubicación concedido" else "Permiso de ubicación denegado",
    )
  }

  fun updateCustomEndpointInput(value: String) {
    internalState.update { it.copy(customEndpointInput = value) }
  }

  fun addProbeEndpoint() {
    val raw = internalState.value.customEndpointInput.trim()
    if (raw.isEmpty()) return
    val normalizedUrl = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "https://$raw"
    val newProbe =
      ProbeEndpoint(
        id = "custom_${internalState.value.probeEndpoints.size + 1}",
        url = normalizedUrl,
        expectedStatusCode = 204,
      )
    internalState.update {
      it.copy(
        probeEndpoints = it.probeEndpoints + newProbe,
        customEndpointInput = "",
      )
    }
    logger.log("InternetChecker", LogSeverity.INFO, "Sonda personalizada añadida: $normalizedUrl")
  }

  fun resetProbeEndpoints() {
    internalState.update {
      it.copy(probeEndpoints = InternetCheckerConfig.defaultEndpoints())
    }
  }

  fun runInternetCheck() {
    if (internalState.value.isCheckingInternet) return
    val endpoints = internalState.value.probeEndpoints
    internalState.update { it.copy(isCheckingInternet = true) }
    viewModelScope.launch {
      val result = internetChecker.check(InternetCheckerConfig(endpoints = endpoints))
      internalState.update { it.copy(isCheckingInternet = false, internetResult = result) }
    }
  }

  fun updatePortalUrl(value: String) {
    internalState.update { it.copy(portalUrlInput = value) }
  }

  fun inspectPortal() {
    if (internalState.value.isInspectingPortal) return
    val url = internalState.value.portalUrlInput.trim().ifEmpty { NautaClientConfig.DEFAULT_PORTAL_URL }
    internalState.update { it.copy(isInspectingPortal = true) }
    viewModelScope.launch {
      val result = nautaClient.inspectPortal(url)
      internalState.update { it.copy(isInspectingPortal = false, portalInspectionResult = result) }
    }
  }

  fun inspectPortalViaCaptiveRedirect() {
    if (internalState.value.isInspectingPortal) return
    val fallbackUrl = internalState.value.portalUrlInput.trim().ifEmpty { NautaClientConfig.DEFAULT_PORTAL_URL }
    internalState.update { it.copy(isInspectingPortal = true) }
    viewModelScope.launch {
      val result = nautaClient.inspectPortalWithCaptiveDiscovery(fallbackEntryUrl = fallbackUrl)
      internalState.update { it.copy(isInspectingPortal = false, portalInspectionResult = result) }
    }
  }

  fun updateUsername(value: String) {
    internalState.update { it.copy(usernameInput = value) }
  }

  fun updatePassword(value: String) {
    internalState.update { it.copy(passwordInput = value) }
  }

  fun clearCredentials() {
    internalState.update { it.copy(usernameInput = "", passwordInput = "") }
    logger.log("NautaClient", LogSeverity.INFO, "Credenciales temporales limpiadas de memoria.")
  }

  fun runAuthenticationTest() {
    val current = internalState.value
    if (current.isAuthenticating) return
    internalState.update { it.copy(isAuthenticating = true) }
    viewModelScope.launch {
      val result =
        nautaClient.authenticate(
          username = current.usernameInput.trim(),
          password = current.passwordInput,
          internetCheckConfig = InternetCheckerConfig(endpoints = current.probeEndpoints),
        )
      internalState.update { state ->
        val updatedSnapshot =
          when (result) {
            is NautaAuthResult.Authenticated -> {
              val ds = result.dataSession
              val info = result.sessionInfo
              if (ds != null &&
                (info?.state == NautaSessionState.ACTIVE_VERIFIED ||
                  ds.capturedFields.containsKey("ATTRIBUTE_UUID"))
              ) {
                LastValidSessionSnapshot(
                  state = info?.state ?: NautaSessionState.ACTIVE_VERIFIED,
                  remainingTime =
                    info?.remainingTime
                      ?: RemainingTimeResult.Unavailable("Sesión autenticada sin tiempo aún."),
                  dataSession = ds,
                  capturedAtEpochMs = System.currentTimeMillis(),
                  sourceLabel = "Autenticación HTTP",
                )
              } else {
                state.lastValidSessionSnapshot
              }
            }
            is NautaAuthResult.InvalidCredentials -> null
            else -> state.lastValidSessionSnapshot
          }
        state.copy(
          isAuthenticating = false,
          authResult = result,
          lastValidSessionSnapshot = updatedSnapshot,
        )
      }
    }
  }

  fun updateQueryEndpoint(value: String) {
    internalState.update { it.copy(queryEndpointInput = value) }
  }

  fun querySessionStatus() {
    val current = internalState.value
    if (current.isQueryingSession) return
    internalState.update { it.copy(isQueryingSession = true) }
    viewModelScope.launch {
      val result =
        nautaClient.querySessionStatus(
          internetCheckConfig = InternetCheckerConfig(endpoints = current.probeEndpoints),
          queryEndpointOverride = current.queryEndpointInput.trim().takeIf { it.isNotEmpty() },
          usernameForExperimentalQuery = current.usernameInput.trim().takeIf { it.isNotEmpty() },
        )
      internalState.update { state ->
        val updatedSnapshot =
          when (result) {
            is SessionQueryResult.StatusEvaluated -> {
              val info = result.info
              val ds = result.dataSessionSummary
              when {
                info.state == NautaSessionState.EXPIRED_VERIFIED -> null
                (info.state == NautaSessionState.ACTIVE_VERIFIED ||
                  info.remainingTime is RemainingTimeResult.Confirmed) && ds != null ->
                  LastValidSessionSnapshot(
                    state = info.state,
                    remainingTime = info.remainingTime,
                    dataSession = ds,
                    capturedAtEpochMs = System.currentTimeMillis(),
                    sourceLabel = "Consulta de sesión",
                  )
                else -> state.lastValidSessionSnapshot
              }
            }
            is SessionQueryResult.TlsError -> state.lastValidSessionSnapshot
          }
        state.copy(
          isQueryingSession = false,
          sessionQueryResult = result,
          lastValidSessionSnapshot = updatedSnapshot,
        )
      }
    }
  }

  fun clearLogs() {
    logger.clear()
  }

  fun buildSanitizedReportText(): String {
    val s = uiState.value
    val sb = StringBuilder()
    sb.appendLine("=== NAUTA GUARDIAN — INFORME FASE 1 (SANITIZADO) ===")
    sb.appendLine("Wi-Fi conectada: ${s.networkSnapshot.isWifiConnected}")
    sb.appendLine("SSID objetivo: ${s.networkSnapshot.targetSsid}")
    sb.appendLine("SSID actual: ${s.networkSnapshot.ssidState}")
    sb.appendLine("Coincidencia SSID: ${s.networkSnapshot.ssidMatch}")
    sb.appendLine("Enlace local: ${s.networkSnapshot.localLinkSummary}")
    sb.appendLine("Validación sistema: ${s.networkSnapshot.isSystemValidated}")
    sb.appendLine(
      "DNS Privado sistema: ${if (s.networkSnapshot.isPrivateDnsActive) "Activo (${s.networkSnapshot.privateDnsServerName ?: "Automático"})" else "Inactivo"}",
    )
    sb.appendLine("Comprobación Internet: ${s.internetResult?.let { it::class.simpleName } ?: "No ejecutada"}")
    when (val insp = s.portalInspectionResult) {
      is PortalInspectionResult.Success -> {
        val r = insp.report
        sb.appendLine("Origen descubrimiento: ${r.discoveryMode.name}")
        r.captiveDiscoveryNote?.let { note -> sb.appendLine("Nota descubrimiento: $note") }
        sb.appendLine("Inspección portal: HTTP ${r.finalHttpStatus} -> ${r.finalUrlWithoutQuery}")
        sb.appendLine("Estado protocolo: ${r.verificationStatus}")
        sb.appendLine("TLS: ${r.tlsObservation.summary}")
        sb.appendLine("Cookies (solo nombres): ${r.cookieNamesOnly.joinToString()}")
        sb.appendLine("Formularios detectados: ${r.forms.size}")
        r.forms.forEachIndexed { idx, f ->
          sb.appendLine(
            "  Form #$idx: method=${f.method}, action=${f.actionUrl}, userField=${f.usernameFieldCandidate}, passField=${f.passwordFieldCandidate}, fields=${f.fields.map { "${it.name}:${it.type}" }}",
          )
        }
      }
      is PortalInspectionResult.NetworkError ->
        sb.appendLine("Inspección portal: Error red (${insp.causeType}): ${insp.message}")
      is PortalInspectionResult.TlsError ->
        sb.appendLine("Inspección portal: Error TLS: ${insp.reason}")
      null -> sb.appendLine("Inspección portal: Pendiente")
    }
    sb.appendLine("Resultado Auth HTTP: ${s.authResult?.let { it::class.simpleName } ?: "No ejecutado"}")
    if (s.authResult is NautaAuthResult.Authenticated) {
      val authOk = s.authResult
      val hasUuid = authOk.dataSession?.capturedFields?.containsKey("ATTRIBUTE_UUID") == true
      sb.appendLine(
        "ATTRIBUTE_UUID observado: ${if (hasUuid) "Sí (OBSERVED_CURRENT_PORTAL)" else "No observado"}",
      )
      sb.appendLine("Redirección final post-auth: ${authOk.redirectTarget ?: "N/A"}")
      if (authOk.postAuthHints.isNotEmpty()) {
        sb.appendLine("Pistas post-auth: ${authOk.postAuthHints.joinToString(" | ")}")
      }
      if (authOk.postAuthAlerts.isNotEmpty()) {
        sb.appendLine("Alertas JS post-auth: ${authOk.postAuthAlerts.joinToString(" | ")}")
      }
    }
    when (val q = s.sessionQueryResult) {
      is SessionQueryResult.StatusEvaluated -> {
        val info = q.info
        sb.appendLine(
          "Consulta sesión: state=${info.state.name}, conectividad=${info.connectivityOutcome.name}, protocolo=${info.protocolVerification.name}, reauth=${info.autoReauthDecision.name}, intentos=${info.queryAttemptsMade}",
        )
        if (info.sentQueryParamNames.isNotEmpty()) {
          sb.appendLine("Parámetros consulta (nombres): ${info.sentQueryParamNames.joinToString(", ")}")
        }
        val remainingSummary =
          when (val rt = info.remainingTime) {
            is RemainingTimeResult.Confirmed -> "${rt.remainingSeconds}s (${rt.portalSource})"
            is RemainingTimeResult.Unavailable -> "UNAVAILABLE (${rt.reason})"
          }
        sb.appendLine("Tiempo restante: $remainingSummary")
        sb.appendLine("Nota consulta: ${info.note}")
        q.dataSessionSummary?.let { ds ->
          sb.appendLine(
            "DataSession (memoria, sin username): cookies=${ds.observedCookieNames.joinToString()}, candidato=${ds.queryEndpointCandidate?.substringBefore('?') ?: "ninguno"}, campos=${ds.sanitizedFieldSummary()}",
          )
        }
      }
      is SessionQueryResult.TlsError -> {
        sb.appendLine("Consulta sesión: Error TLS (${q.reason})")
        q.preservedDataSession?.let { ds ->
          sb.appendLine(
            "DataSession (memoria, sin username): cookies=${ds.observedCookieNames.joinToString()}, candidato=${ds.queryEndpointCandidate?.substringBefore('?') ?: "ninguno"}, campos=${ds.sanitizedFieldSummary()}",
          )
        }
      }
      null -> sb.appendLine("Consulta sesión: No ejecutada")
    }
    s.lastValidSessionSnapshot?.let { snap ->
      val snapTime =
        when (val rt = snap.remainingTime) {
          is RemainingTimeResult.Confirmed -> "${rt.remainingSeconds}s (${rt.portalSource})"
          is RemainingTimeResult.Unavailable -> "UNAVAILABLE (${rt.reason})"
        }
      sb.appendLine(
        "Último snapshot válido conservado (${snap.sourceLabel}): state=${snap.state.name}, tiempo=$snapTime, cookies=${snap.dataSession.observedCookieNames.joinToString()}, candidato=${snap.dataSession.queryEndpointCandidate?.substringBefore('?') ?: "ninguno"}, campos=${snap.dataSession.sanitizedFieldSummary()}",
      )
    }
    sb.appendLine("--- Bitácora reciente ---")
    s.logs.takeLast(30).forEach { entry ->
      sb.appendLine("[${entry.formattedTime}] [${entry.severity}] ${entry.tag}: ${entry.message}")
    }
    return sb.toString()
  }

  override fun onCleared() {
    super.onCleared()
    networkInspector.stopMonitoring()
    nautaClient.close()
    internetChecker.close()
    if (portalEngine !== internetEngine) {
      portalEngine.close()
    }
    internetEngine.close()
  }
}
