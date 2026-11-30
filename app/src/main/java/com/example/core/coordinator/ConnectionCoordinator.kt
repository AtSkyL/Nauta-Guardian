package com.example.core.coordinator

import android.os.SystemClock
import com.example.android.network.NetworkSnapshot
import com.example.android.network.SsidMatchResult
import com.example.android.network.SsidState
import com.example.android.network.WifiMonitor
import com.example.core.connectivity.ConnectivityAssessment
import com.example.core.connectivity.ConnectivityChecker
import com.example.core.connectivity.InternetCheckResult
import com.example.core.connectivity.InternetCheckerConfig
import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import com.example.core.nauta.NautaAuthResult
import com.example.core.nauta.NautaClient
import com.example.core.nauta.NautaSessionState
import com.example.core.nauta.PortalInspectionResult
import com.example.core.nauta.ProtocolVerificationStatus
import com.example.core.nauta.SessionQueryResult
import com.example.core.nauta.SessionTracker
import com.example.core.nauta.SessionTrackingSnapshot
import com.example.core.security.CredentialStatus
import com.example.core.security.CredentialStore
import com.example.core.storage.GuardianSettings
import com.example.core.storage.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

enum class GuardianConnectionState {
  WIFI_DISCONNECTED,
  WRONG_SSID,
  CHECKING_CONNECTIVITY,
  CONNECTED_NO_INTERNET,
  CAPTIVE_PORTAL_DETECTED,
  AUTHENTICATING,
  CONNECTED,
  SESSION_EXPIRED,
  RETRY_WAIT,
  ERROR,
}

enum class AutomationStatus {
  STOPPED,
  RUNNING,
  PAUSED,
}

enum class CoordinatorAlertType {
  SESSION_CONNECTED,
  SESSION_EXPIRED_OR_DROPPED,
  RECOVERABLE_ERROR,
}

data class CoordinatorAlert(
  val type: CoordinatorAlertType,
  val title: String,
  val message: String,
  val timestampEpochMs: Long,
)

data class CoordinatorState(
  val connectionState: GuardianConnectionState = GuardianConnectionState.WIFI_DISCONNECTED,
  val automationStatus: AutomationStatus = AutomationStatus.STOPPED,
  val settings: GuardianSettings = GuardianSettings(),
  val wifiSnapshot: NetworkSnapshot = NetworkSnapshot(),
  val credentialStatus: CredentialStatus = CredentialStatus(),
  val sessionSnapshot: SessionTrackingSnapshot = SessionTrackingSnapshot(),
  val statusMessage: String = "Automatización detenida. Pulsa Iniciar para supervisar la red.",
  val recoverableErrorReason: String? = null,
  val consecutiveFailures: Int = 0,
  val nextRetryAtMonotonicMs: Long? = null,
  val isOperationInProgress: Boolean = false,
)

interface NautaPortalGateway {
  suspend fun inspectPortalWithCaptiveDiscovery(fallbackEntryUrl: String): PortalInspectionResult

  suspend fun authenticate(
    username: String,
    password: String,
    internetCheckConfig: InternetCheckerConfig,
  ): NautaAuthResult

  suspend fun querySessionStatus(
    internetCheckConfig: InternetCheckerConfig,
    usernameForExperimentalQuery: String? = null,
  ): SessionQueryResult

  fun hasCapturedSessionCandidate(): Boolean
}

class NautaClientPortalGateway(
  private val nautaClient: NautaClient,
) : NautaPortalGateway {
  override suspend fun inspectPortalWithCaptiveDiscovery(
    fallbackEntryUrl: String,
  ): PortalInspectionResult =
    nautaClient.inspectPortalWithCaptiveDiscovery(fallbackEntryUrl = fallbackEntryUrl)

  override suspend fun authenticate(
    username: String,
    password: String,
    internetCheckConfig: InternetCheckerConfig,
  ): NautaAuthResult =
    nautaClient.authenticate(
      username = username,
      password = password,
      internetCheckConfig = internetCheckConfig,
    )

  override suspend fun querySessionStatus(
    internetCheckConfig: InternetCheckerConfig,
    usernameForExperimentalQuery: String?,
  ): SessionQueryResult =
    nautaClient.querySessionStatus(
      internetCheckConfig = internetCheckConfig,
      usernameForExperimentalQuery = usernameForExperimentalQuery,
    )

  override fun hasCapturedSessionCandidate(): Boolean =
    nautaClient.currentDataSession()?.capturedFields?.containsKey("ATTRIBUTE_UUID") == true ||
      nautaClient.lastVerifiedDataSession() != null
}

/**
 * Única fuente de verdad para el estado de conexión y automatización NAUTA en Fase 2.
 * Coordina `WifiMonitor`, `ConnectivityChecker`, `NautaPortalGateway`, `SessionTracker`
 * y `CredentialStore` evitando autenticaciones simultáneas o en SSIDs distintos al objetivo.
 */
class ConnectionCoordinator(
  private val wifiMonitor: WifiMonitor,
  private val connectivityChecker: ConnectivityChecker,
  private val portalGateway: NautaPortalGateway,
  private val settingsStore: SettingsStore,
  private val credentialStore: CredentialStore,
  private val sessionTracker: SessionTracker,
  private val logger: DiagnosticLogger,
  private val scope: CoroutineScope,
  private val retryPolicy: RetryPolicy = RetryPolicy(),
  private val monotonicClockMs: () -> Long = { SystemClock.elapsedRealtime() },
  private val wallClockMs: () -> Long = { System.currentTimeMillis() },
  private val probeConfigProvider: () -> InternetCheckerConfig = { InternetCheckerConfig() },
  private val onAlert: (CoordinatorAlert) -> Unit = {},
) {
  private val cycleMutex = Mutex()
  private val _state = MutableStateFlow(CoordinatorState())
  val state: StateFlow<CoordinatorState> = _state.asStateFlow()

  private var loopJob: Job? = null
  private var observersStarted = false
  private var lastAuthAttemptMonotonicMs: Long? = null
  private var autoRetryHaltedForError = false
  private var lastObservedWifiConnected: Boolean? = null
  private var lastObservedSsidMatch: SsidMatchResult? = null
  private var portalQueriedOnceForCurrentConnection = false

  fun startObserving() {
    if (observersStarted) return
    observersStarted = true

    wifiMonitor.startMonitoring()

    scope.launch {
      credentialStore.refreshStatus()
      credentialStore.status.collect { credStatus ->
        _state.update { current ->
          current.copy(credentialStatus = credStatus)
        }
        if (credStatus.hasStoredCredentials && autoRetryHaltedForError) {
          autoRetryHaltedForError = false
        }
      }
    }

    scope.launch {
      var firstSettingsLoad = true
      settingsStore.settings.collect { settings ->
        wifiMonitor.setTargetSsid(settings.targetSsid)
        if (firstSettingsLoad) {
          firstSettingsLoad = false
          sessionTracker.markUnknownAfterRestart(
            hasSavedConfig = settings.targetSsid.isNotBlank(),
          )
        }
        _state.update { current ->
          current.copy(
            settings = settings,
            sessionSnapshot = sessionTracker.current(),
          )
        }
      }
    }

    scope.launch {
      wifiMonitor.snapshot.collect { netSnap ->
        handleWifiSnapshotUpdate(netSnap)
      }
    }
  }

  private fun handleWifiSnapshotUpdate(netSnap: NetworkSnapshot) {
    val prevConnected = lastObservedWifiConnected
    val prevMatch = lastObservedSsidMatch
    lastObservedWifiConnected = netSnap.isWifiConnected
    lastObservedSsidMatch = netSnap.ssidMatch

    if (!netSnap.isWifiConnected) {
      connectivityChecker.resetTolerance()
      autoRetryHaltedForError = false
      portalQueriedOnceForCurrentConnection = false
      val updatedSession =
        sessionTracker.markDisconnectedOrExpired(
          clearValidSnapshot = true,
          reason = "Wi-Fi desconectada.",
        )
      _state.update { current ->
        current.copy(
          wifiSnapshot = netSnap,
          connectionState = GuardianConnectionState.WIFI_DISCONNECTED,
          sessionSnapshot = updatedSession,
          nextRetryAtMonotonicMs = null,
          recoverableErrorReason = null,
          statusMessage = "Sin conexión Wi-Fi activa.",
        )
      }
      logger.log("Coordinator", LogSeverity.INFO, "Estado actualizado: WIFI_DISCONNECTED.")
      return
    }

    if (netSnap.ssidMatch != SsidMatchResult.MATCH) {
      connectivityChecker.resetTolerance()
      autoRetryHaltedForError = false
      portalQueriedOnceForCurrentConnection = false
      val updatedSession =
        sessionTracker.markDisconnectedOrExpired(
          clearValidSnapshot = true,
          reason = nonMatchingSsidExplanation(netSnap),
        )
      val nextConnState =
        if (netSnap.ssidMatch == SsidMatchResult.NO_TARGET_CONFIGURED) {
          GuardianConnectionState.ERROR
        } else {
          GuardianConnectionState.WRONG_SSID
        }
      _state.update { current ->
        current.copy(
          wifiSnapshot = netSnap,
          connectionState = nextConnState,
          sessionSnapshot = updatedSession,
          nextRetryAtMonotonicMs = null,
          recoverableErrorReason =
            if (nextConnState == GuardianConnectionState.ERROR) {
              "No hay SSID objetivo configurado en Configuración."
            } else {
              null
            },
          statusMessage = nonMatchingSsidExplanation(netSnap),
        )
      }
      return
    }

    val prevConnState = _state.value.connectionState
    val becameEligible =
      prevConnected == false || (prevMatch != null && prevMatch != SsidMatchResult.MATCH)
    val stuckInNonMatchingState =
      prevConnState == GuardianConnectionState.WIFI_DISCONNECTED ||
        prevConnState == GuardianConnectionState.WRONG_SSID ||
        (prevConnState == GuardianConnectionState.ERROR && prevMatch == SsidMatchResult.NO_TARGET_CONFIGURED)

    if (becameEligible || stuckInNonMatchingState) {
      val autoAllowed =
        _state.value.automationStatus == AutomationStatus.RUNNING &&
          _state.value.settings.autoReconnectEnabled &&
          !autoRetryHaltedForError
      _state.update {
        it.copy(
          wifiSnapshot = netSnap,
          connectionState = GuardianConnectionState.CHECKING_CONNECTIVITY,
          recoverableErrorReason = null,
          statusMessage = "Red '${netSnap.targetSsid}' detectada. Comprobando conectividad…",
        )
      }
      scope.launch { evaluateOnce(allowAutoAuth = autoAllowed) }
    } else {
      _state.update { it.copy(wifiSnapshot = netSnap) }
    }
  }

  fun startAutomation() {
    autoRetryHaltedForError = false
    connectivityChecker.resetTolerance()
    wifiMonitor.startMonitoring()
    _state.update { current ->
      current.copy(
        automationStatus = AutomationStatus.RUNNING,
        consecutiveFailures = 0,
        nextRetryAtMonotonicMs = null,
        recoverableErrorReason = null,
        statusMessage = "Supervisión iniciada.",
      )
    }
    logger.log("Coordinator", LogSeverity.INFO, "Automatización iniciada por el usuario.")
    launchMonitoringLoop()
  }

  fun pauseAutomation() {
    loopJob?.cancel()
    loopJob = null
    _state.update { current ->
      current.copy(
        automationStatus = AutomationStatus.PAUSED,
        nextRetryAtMonotonicMs = null,
        statusMessage = "Automatización en pausa. Pulsa Reanudar para continuar.",
      )
    }
    logger.log("Coordinator", LogSeverity.INFO, "Automatización pausada por el usuario.")
  }

  fun stopAutomation() {
    loopJob?.cancel()
    loopJob = null
    autoRetryHaltedForError = false
    connectivityChecker.resetTolerance()
    _state.update { current ->
      current.copy(
        automationStatus = AutomationStatus.STOPPED,
        consecutiveFailures = 0,
        nextRetryAtMonotonicMs = null,
        recoverableErrorReason = null,
        statusMessage = "Automatización detenida.",
      )
    }
    logger.log("Coordinator", LogSeverity.INFO, "Automatización detenida por el usuario.")
  }

  fun checkNow() {
    scope.launch {
      val autoAllowed =
        _state.value.automationStatus == AutomationStatus.RUNNING &&
          _state.value.settings.autoReconnectEnabled &&
          !autoRetryHaltedForError
      evaluateOnce(allowAutoAuth = autoAllowed)
    }
  }

  fun reconnectNow() {
    scope.launch {
      autoRetryHaltedForError = false
      _state.update {
        it.copy(
          consecutiveFailures = 0,
          nextRetryAtMonotonicMs = null,
          recoverableErrorReason = null,
        )
      }
      evaluateOnce(allowAutoAuth = true, forceBypassCooldown = false)
    }
  }

  private fun launchMonitoringLoop() {
    loopJob?.cancel()
    loopJob =
      scope.launch {
        while (isActive && _state.value.automationStatus == AutomationStatus.RUNNING) {
          val retryTarget = _state.value.nextRetryAtMonotonicMs
          val now = monotonicClockMs()
          val shouldExecute =
            if (retryTarget != null && now < retryTarget) {
              false
            } else {
              true
            }
          if (shouldExecute) {
            val allowAuto =
              _state.value.automationStatus == AutomationStatus.RUNNING &&
                _state.value.settings.autoReconnectEnabled &&
                !autoRetryHaltedForError
            evaluateOnce(allowAutoAuth = allowAuto)
          }
          val intervalMs =
            GuardianSettings.clampInterval(_state.value.settings.checkIntervalSeconds) * 1_000L
          val waitMs =
            _state.value.nextRetryAtMonotonicMs?.let { target ->
              (target - monotonicClockMs()).coerceIn(2_000L, intervalMs)
            } ?: intervalMs
          delay(waitMs)
        }
      }
  }

  suspend fun evaluateOnce(
    allowAutoAuth: Boolean,
    forceBypassCooldown: Boolean = false,
  ) {
    if (!cycleMutex.tryLock()) {
      logger.log(
        "Coordinator",
        LogSeverity.INFO,
        "Ciclo ya en ejecución; se descarta evaluación simultánea.",
      )
      return
    }
    try {
      wifiMonitor.refreshSnapshot("Evaluación de conectividad")
      val netSnap = wifiMonitor.snapshot.value
      val currentSettings = _state.value.settings

      if (!netSnap.isWifiConnected) {
        handleWifiSnapshotUpdate(netSnap)
        return
      }
      if (netSnap.ssidMatch != SsidMatchResult.MATCH) {
        handleWifiSnapshotUpdate(netSnap)
        return
      }

      val wasConnected = _state.value.connectionState == GuardianConnectionState.CONNECTED
      _state.update {
        it.copy(
          wifiSnapshot = netSnap,
          isOperationInProgress = true,
          connectionState = GuardianConnectionState.CHECKING_CONNECTIVITY,
          statusMessage = "Comprobando acceso real a Internet en '${currentSettings.targetSsid}'…",
        )
      }

      val probeConfig = probeConfigProvider()
      val evaluation =
        connectivityChecker.check(
          config = probeConfig,
          wasPreviouslyConnected = wasConnected,
        )

      when (evaluation.assessment) {
        ConnectivityAssessment.INTERNET_AVAILABLE -> {
          val maybeSessionQuery =
            if (!portalQueriedOnceForCurrentConnection && portalGateway.hasCapturedSessionCandidate()) {
              portalQueriedOnceForCurrentConnection = true
              runCatching { portalGateway.querySessionStatus(probeConfig, null) }.getOrNull()
            } else {
              null
            }

          val evaluatedInfo = (maybeSessionQuery as? SessionQueryResult.StatusEvaluated)?.info
          val evaluatedDataSession =
            (maybeSessionQuery as? SessionQueryResult.StatusEvaluated)?.dataSessionSummary

          if (evaluatedInfo?.state == NautaSessionState.EXPIRED_VERIFIED) {
            handleCaptiveOrExpired(
              wasConnected = wasConnected,
              reason = "El portal confirmó sesión expirada.",
              allowAutoAuth = allowAutoAuth,
              forceBypassCooldown = forceBypassCooldown,
              probeConfig = probeConfig,
            )
            return
          }

          val updatedSession =
            sessionTracker.markConnectedVerifiedFromInternetOrPortal(
              sessionInfo = evaluatedInfo,
              dataSession = evaluatedDataSession,
            )
          autoRetryHaltedForError = false
          _state.update { current ->
            current.copy(
              connectionState = GuardianConnectionState.CONNECTED,
              sessionSnapshot = updatedSession,
              consecutiveFailures = 0,
              nextRetryAtMonotonicMs = null,
              recoverableErrorReason = null,
              statusMessage =
                "Conectado en '${currentSettings.targetSsid}'. ${evaluation.summary}",
            )
          }
          if (!wasConnected) {
            emitAlert(
              CoordinatorAlertType.SESSION_CONNECTED,
              "Sesión conectada",
              "Acceso a Internet verificado en ${currentSettings.targetSsid}.",
            )
          }
        }
        ConnectivityAssessment.TRANSIENT_FAILURE_WITHIN_TOLERANCE -> {
          val updatedSession =
            sessionTracker.recordCheckTimestampOnly(evaluation.summary)
          _state.update { current ->
            current.copy(
              connectionState =
                if (wasConnected) GuardianConnectionState.CONNECTED
                else GuardianConnectionState.CHECKING_CONNECTIVITY,
              sessionSnapshot = updatedSession,
              statusMessage = evaluation.summary,
            )
          }
        }
        ConnectivityAssessment.CONNECTION_DROPPED -> {
          val updatedSession =
            sessionTracker.markDisconnectedOrExpired(
              clearValidSnapshot = false,
              reason = evaluation.summary,
            )
          val failures = _state.value.consecutiveFailures + 1
          val canScheduleWait =
            allowAutoAuth &&
              currentSettings.autoReconnectEnabled &&
              !autoRetryHaltedForError &&
              !retryPolicy.hasExceededMaxFailures(failures)
          val nextRetry =
            if (canScheduleWait) {
              monotonicClockMs() + retryPolicy.nextBackoffDelayMs(failures)
            } else {
              null
            }
          _state.update { current ->
            current.copy(
              connectionState = GuardianConnectionState.CONNECTED_NO_INTERNET,
              sessionSnapshot = updatedSession,
              consecutiveFailures = failures,
              nextRetryAtMonotonicMs = nextRetry,
              recoverableErrorReason =
                if (!canScheduleWait && retryPolicy.hasExceededMaxFailures(failures)) {
                  "Sin salida a Internet tras $failures comprobaciones fallidas."
                } else {
                  null
                },
              statusMessage =
                if (nextRetry != null) {
                  "Wi-Fi conectada sin Internet. Próximo reintento en ${(nextRetry - monotonicClockMs()) / 1000}s."
                } else {
                  "Wi-Fi conectada sin salida a Internet (${evaluation.summary})."
                },
            )
          }
          if (wasConnected) {
            emitAlert(
              CoordinatorAlertType.SESSION_EXPIRED_OR_DROPPED,
              "Conectividad perdida",
              "La red ${currentSettings.targetSsid} perdió acceso a Internet.",
            )
          }
        }
        ConnectivityAssessment.INCONCLUSIVE -> {
          val updatedSession =
            sessionTracker.recordCheckTimestampOnly(evaluation.summary)
          _state.update { current ->
            current.copy(
              connectionState = GuardianConnectionState.ERROR,
              sessionSnapshot = updatedSession,
              recoverableErrorReason = evaluation.summary,
              statusMessage = "Comprobación inconclusa: ${evaluation.summary}",
            )
          }
        }
        ConnectivityAssessment.CAPTIVE_PORTAL_DETECTED -> {
          handleCaptiveOrExpired(
            wasConnected = wasConnected,
            reason = evaluation.summary,
            allowAutoAuth = allowAutoAuth,
            forceBypassCooldown = forceBypassCooldown,
            probeConfig = probeConfig,
          )
        }
      }
    } finally {
      _state.update { it.copy(isOperationInProgress = false) }
      cycleMutex.unlock()
    }
  }

  private suspend fun handleCaptiveOrExpired(
    wasConnected: Boolean,
    reason: String,
    allowAutoAuth: Boolean,
    forceBypassCooldown: Boolean,
    probeConfig: InternetCheckerConfig,
  ) {
    val updatedSession =
      sessionTracker.markDisconnectedOrExpired(
        clearValidSnapshot = true,
        reason = reason,
      )
    val initialDetectedState =
      if (wasConnected) GuardianConnectionState.SESSION_EXPIRED
      else GuardianConnectionState.CAPTIVE_PORTAL_DETECTED

    if (wasConnected) {
      emitAlert(
        CoordinatorAlertType.SESSION_EXPIRED_OR_DROPPED,
        "Sesión NAUTA expirada",
        "El portal cautivo interceptó la conexión.",
      )
    }

    if (!allowAutoAuth) {
      _state.update { current ->
        current.copy(
          connectionState = initialDetectedState,
          sessionSnapshot = updatedSession,
          statusMessage =
            if (initialDetectedState == GuardianConnectionState.SESSION_EXPIRED) {
              "Sesión expirada. Reconexión automática inactiva o en pausa."
            } else {
              "Portal cautivo detectado. Pulsa Reintentar o Iniciar para autenticar."
            },
        )
      }
      return
    }

    val creds = credentialStore.load()
    if (creds == null) {
      autoRetryHaltedForError = true
      _state.update { current ->
        current.copy(
          connectionState = GuardianConnectionState.ERROR,
          sessionSnapshot = updatedSession,
          nextRetryAtMonotonicMs = null,
          recoverableErrorReason =
            "Portal cautivo detectado, pero no hay credenciales NAUTA guardadas en Configuración.",
          statusMessage = "Faltan credenciales NAUTA para autenticar.",
        )
      }
      emitAlert(
        CoordinatorAlertType.RECOVERABLE_ERROR,
        "Credenciales requeridas",
        "Configura tu usuario y contraseña NAUTA para habilitar la autenticación.",
      )
      return
    }

    val failures = _state.value.consecutiveFailures
    if (retryPolicy.hasExceededMaxFailures(failures)) {
      autoRetryHaltedForError = true
      val errorMsg =
        "Se alcanzó el límite de ${retryPolicy.maxConsecutiveFailures} reintentos sin éxito."
      _state.update { current ->
        current.copy(
          connectionState = GuardianConnectionState.ERROR,
          sessionSnapshot = updatedSession,
          nextRetryAtMonotonicMs = null,
          recoverableErrorReason = errorMsg,
          statusMessage = errorMsg,
        )
      }
      return
    }

    val nowMono = monotonicClockMs()
    val cooldownRemaining =
      if (forceBypassCooldown) 0L
      else retryPolicy.remainingCooldownMs(lastAuthAttemptMonotonicMs, nowMono)

    if (cooldownRemaining > 0L) {
      val nextRetry = nowMono + cooldownRemaining
      _state.update { current ->
        current.copy(
          connectionState = GuardianConnectionState.RETRY_WAIT,
          sessionSnapshot = updatedSession,
          nextRetryAtMonotonicMs = nextRetry,
          statusMessage =
            "Esperando tiempo mínimo entre intentos (${(cooldownRemaining + 999) / 1000}s).",
        )
      }
      return
    }

    // Re-verificación estricta de SSID justo antes de abrir credenciales hacia el portal
    val latestWifi = wifiMonitor.snapshot.value
    if (!latestWifi.isWifiConnected || latestWifi.ssidMatch != SsidMatchResult.MATCH) {
      handleWifiSnapshotUpdate(latestWifi)
      return
    }

    _state.update { current ->
      current.copy(
        connectionState = GuardianConnectionState.AUTHENTICATING,
        sessionSnapshot = updatedSession,
        nextRetryAtMonotonicMs = null,
        recoverableErrorReason = null,
        statusMessage = "Descubriendo portal y autenticando en '${current.settings.targetSsid}'…",
      )
    }

    lastAuthAttemptMonotonicMs = monotonicClockMs()
    val inspection =
      portalGateway.inspectPortalWithCaptiveDiscovery(
        fallbackEntryUrl = _state.value.settings.portalEntryUrl,
      )

    when (inspection) {
      is PortalInspectionResult.TlsError -> {
        autoRetryHaltedForError = true
        val msg = "Error TLS estricto del portal: ${inspection.reason}"
        _state.update { current ->
          current.copy(
            connectionState = GuardianConnectionState.ERROR,
            recoverableErrorReason = msg,
            statusMessage = msg,
          )
        }
        emitAlert(CoordinatorAlertType.RECOVERABLE_ERROR, "Error TLS", msg)
        return
      }
      is PortalInspectionResult.NetworkError -> {
        scheduleBackoffRetry(
          reason = "Portal inaccesible (${inspection.causeType}): ${inspection.message}",
          updatedSession = updatedSession,
        )
        return
      }
      is PortalInspectionResult.Success -> {
        val status = inspection.report.verificationStatus
        if (status == ProtocolVerificationStatus.ALREADY_LOGGED_IN_OR_STATUS_PAGE) {
          val recheck = connectivityChecker.check(probeConfig, wasPreviouslyConnected = false)
          if (recheck.assessment == ConnectivityAssessment.INTERNET_AVAILABLE) {
            val connectedSnap =
              sessionTracker.markConnectedVerifiedFromInternetOrPortal(null, null)
            _state.update { current ->
              current.copy(
                connectionState = GuardianConnectionState.CONNECTED,
                sessionSnapshot = connectedSnap,
                consecutiveFailures = 0,
                nextRetryAtMonotonicMs = null,
                recoverableErrorReason = null,
                statusMessage = "Sesión ya activa en el portal y verificada por 204.",
              )
            }
            return
          } else {
            autoRetryHaltedForError = true
            val msg =
              "El portal muestra página de sesión activa, pero Internet 204 no responde. Pulsa Reintentar tras revisar la red."
            _state.update { current ->
              current.copy(
                connectionState = GuardianConnectionState.ERROR,
                recoverableErrorReason = msg,
                statusMessage = msg,
              )
            }
            return
          }
        }
        if (status != ProtocolVerificationStatus.OBSERVED_FORM_READY) {
          autoRetryHaltedForError = true
          val msg =
            "Respuesta ambigua del portal (${status.name}): no se encontró formulario válido. Se detienen los reintentos automáticos."
          _state.update { current ->
            current.copy(
              connectionState = GuardianConnectionState.ERROR,
              recoverableErrorReason = msg,
              statusMessage = msg,
            )
          }
          emitAlert(CoordinatorAlertType.RECOVERABLE_ERROR, "Respuesta ambigua", msg)
          return
        }
      }
    }

    val authResult =
      portalGateway.authenticate(
        username = creds.username,
        password = creds.password,
        internetCheckConfig = probeConfig,
      )

    when (authResult) {
      is NautaAuthResult.Authenticated -> {
        if (authResult.verifiedInternet) {
          portalQueriedOnceForCurrentConnection = true
          val connectedSnap =
            sessionTracker.markConnectedByAppAuth(
              sessionInfo = authResult.sessionInfo,
              dataSession = authResult.dataSession,
            )
          autoRetryHaltedForError = false
          _state.update { current ->
            current.copy(
              connectionState = GuardianConnectionState.CONNECTED,
              sessionSnapshot = connectedSnap,
              consecutiveFailures = 0,
              nextRetryAtMonotonicMs = null,
              recoverableErrorReason = null,
              statusMessage =
                "Conectado y verificado en '${current.settings.targetSsid}'.",
            )
          }
          emitAlert(
            CoordinatorAlertType.SESSION_CONNECTED,
            "Sesión NAUTA conectada",
            "Autenticación completada en ${_state.value.settings.targetSsid}.",
          )
        } else {
          autoRetryHaltedForError = true
          val msg =
            "El portal respondió sin confirmar acceso externo 204. Se pasa a error recuperable."
          _state.update { current ->
            current.copy(
              connectionState = GuardianConnectionState.ERROR,
              recoverableErrorReason = msg,
              statusMessage = msg,
            )
          }
        }
      }
      is NautaAuthResult.SessionAlreadyActive -> {
        if (authResult.verifiedInternet) {
          val connectedSnap =
            sessionTracker.markConnectedVerifiedFromInternetOrPortal(
              sessionInfo = authResult.sessionInfo,
              dataSession = authResult.dataSession,
            )
          autoRetryHaltedForError = false
          _state.update { current ->
            current.copy(
              connectionState = GuardianConnectionState.CONNECTED,
              sessionSnapshot = connectedSnap,
              consecutiveFailures = 0,
              nextRetryAtMonotonicMs = null,
              recoverableErrorReason = null,
              statusMessage = "Sesión ya activa confirmada.",
            )
          }
        } else {
          autoRetryHaltedForError = true
          val msg = "El portal indica sesión activa pero las sondas 204 no confirman Internet."
          _state.update { current ->
            current.copy(
              connectionState = GuardianConnectionState.ERROR,
              recoverableErrorReason = msg,
              statusMessage = msg,
            )
          }
        }
      }
      is NautaAuthResult.InvalidCredentials -> {
        autoRetryHaltedForError = true
        val msg = "Credenciales rechazadas: ${authResult.reason}"
        _state.update { current ->
          current.copy(
            connectionState = GuardianConnectionState.ERROR,
            nextRetryAtMonotonicMs = null,
            recoverableErrorReason = msg,
            statusMessage = msg,
          )
        }
        emitAlert(CoordinatorAlertType.RECOVERABLE_ERROR, "Credenciales inválidas", msg)
      }
      is NautaAuthResult.TlsError -> {
        autoRetryHaltedForError = true
        val msg = "Error TLS estricto al autenticar: ${authResult.reason}"
        _state.update { current ->
          current.copy(
            connectionState = GuardianConnectionState.ERROR,
            nextRetryAtMonotonicMs = null,
            recoverableErrorReason = msg,
            statusMessage = msg,
          )
        }
        emitAlert(CoordinatorAlertType.RECOVERABLE_ERROR, "Error TLS", msg)
      }
      is NautaAuthResult.UnexpectedResponse -> {
        autoRetryHaltedForError = true
        val msg =
          "Respuesta ambigua HTTP ${authResult.httpStatus}: ${authResult.diagnosticSummary}"
        _state.update { current ->
          current.copy(
            connectionState = GuardianConnectionState.ERROR,
            nextRetryAtMonotonicMs = null,
            recoverableErrorReason = msg,
            statusMessage = msg,
          )
        }
        emitAlert(CoordinatorAlertType.RECOVERABLE_ERROR, "Respuesta ambigua", msg)
      }
      is NautaAuthResult.ProtocolNotVerified -> {
        autoRetryHaltedForError = true
        _state.update { current ->
          current.copy(
            connectionState = GuardianConnectionState.ERROR,
            nextRetryAtMonotonicMs = null,
            recoverableErrorReason = authResult.message,
            statusMessage = authResult.message,
          )
        }
      }
      is NautaAuthResult.DuplicateOrBlocked -> {
        val nextRetry = monotonicClockMs() + retryPolicy.minAuthIntervalMs
        _state.update { current ->
          current.copy(
            connectionState = GuardianConnectionState.RETRY_WAIT,
            nextRetryAtMonotonicMs = nextRetry,
            statusMessage = authResult.reason,
          )
        }
      }
      is NautaAuthResult.NetworkError -> {
        scheduleBackoffRetry(
          reason = "Error de red (${authResult.causeType}): ${authResult.message}",
          updatedSession = updatedSession,
        )
      }
    }
  }

  private fun scheduleBackoffRetry(
    reason: String,
    updatedSession: SessionTrackingSnapshot,
  ) {
    val nextFailureCount = _state.value.consecutiveFailures + 1
    if (retryPolicy.hasExceededMaxFailures(nextFailureCount)) {
      autoRetryHaltedForError = true
      val limitMsg =
        "$reason • Límite de ${retryPolicy.maxConsecutiveFailures} intentos alcanzado."
      _state.update { current ->
        current.copy(
          connectionState = GuardianConnectionState.ERROR,
          sessionSnapshot = updatedSession,
          consecutiveFailures = nextFailureCount,
          nextRetryAtMonotonicMs = null,
          recoverableErrorReason = limitMsg,
          statusMessage = limitMsg,
        )
      }
      emitAlert(CoordinatorAlertType.RECOVERABLE_ERROR, "Reintentos agotados", limitMsg)
    } else {
      val backoffMs = retryPolicy.nextBackoffDelayMs(nextFailureCount)
      val nextRetry = monotonicClockMs() + backoffMs
      _state.update { current ->
        current.copy(
          connectionState = GuardianConnectionState.RETRY_WAIT,
          sessionSnapshot = updatedSession,
          consecutiveFailures = nextFailureCount,
          nextRetryAtMonotonicMs = nextRetry,
          statusMessage =
            "$reason • Reintento #$nextFailureCount en ${backoffMs / 1000}s.",
        )
      }
      logger.log(
        "Coordinator",
        LogSeverity.WARNING,
        "$reason • Backoff #$nextFailureCount programado (${backoffMs / 1000}s).",
      )
    }
  }

  private fun emitAlert(type: CoordinatorAlertType, title: String, message: String) {
    if (_state.value.settings.notificationsEnabled) {
      onAlert(
        CoordinatorAlert(
          type = type,
          title = title,
          message = message,
          timestampEpochMs = wallClockMs(),
        ),
      )
    }
  }

  private fun nonMatchingSsidExplanation(netSnap: NetworkSnapshot): String {
    val target = netSnap.targetSsid.ifBlank { "(sin objetivo)" }
    return when (netSnap.ssidMatch) {
      SsidMatchResult.MISMATCH -> {
        val current = (netSnap.ssidState as? SsidState.Resolved)?.normalizedSsid ?: "<otra red>"
        "SSID actual '$current' no coincide con el objetivo '$target'. Autenticación bloqueada."
      }
      SsidMatchResult.UNKNOWN_CURRENT_SSID -> {
        val reason = (netSnap.ssidState as? SsidState.Unknown)?.reason ?: "desconocido"
        "SSID no verificable ($reason). No se autenticará hasta confirmar '$target'."
      }
      SsidMatchResult.NO_TARGET_CONFIGURED ->
        "No hay SSID objetivo configurado."
      SsidMatchResult.MATCH -> "SSID coincidente: $target"
    }
  }
}
