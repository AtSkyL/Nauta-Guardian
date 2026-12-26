package com.example.core.coordinator

import android.os.SystemClock
import com.example.android.network.NetworkSnapshot
import com.example.android.network.SsidLocationBlockReason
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
import com.example.core.nauta.NautaLogoutResult
import com.example.core.nauta.NautaSessionState
import com.example.core.nauta.PortalInspectionResult
import com.example.core.nauta.ProtocolVerificationStatus
import com.example.core.nauta.RemainingTimeResult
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
  SSID_LOCATION_REQUIRED,
}

data class CoordinatorAlert(
  val type: CoordinatorAlertType,
  val title: String,
  val message: String,
  val timestampEpochMs: Long,
  val locationBlockReason: SsidLocationBlockReason = SsidLocationBlockReason.NONE,
)

data class LocationSsidAlertEvent(
  val reason: SsidLocationBlockReason,
  val targetSsid: String,
  val message: String,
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
  val stepReports: Map<AutomationStepId, AutomationStepReport> = defaultAutomationStepReports(),
  val isRunningStepFlow: Boolean = false,
  val runningStep: AutomationStepId? = null,
  val lastInternetResult: InternetCheckResult? = null,
  val lastPortalInspectionResult: PortalInspectionResult? = null,
  val lastAuthResult: NautaAuthResult? = null,
  val lastSessionQueryResult: SessionQueryResult? = null,
  val isLoggingOut: Boolean = false,
  val lastLogoutResult: NautaLogoutResult? = null,
)

interface NautaPortalGateway {
  suspend fun inspectPortal(entryUrl: String): PortalInspectionResult

  suspend fun inspectPortalWithCaptiveDiscovery(fallbackEntryUrl: String): PortalInspectionResult

  suspend fun authenticate(
    username: String,
    password: String,
    internetCheckConfig: InternetCheckerConfig,
  ): NautaAuthResult

  suspend fun querySessionStatus(
    internetCheckConfig: InternetCheckerConfig,
    queryEndpointOverride: String? = null,
    usernameForExperimentalQuery: String? = null,
  ): SessionQueryResult

  suspend fun logout(usernameForLogout: String? = null): NautaLogoutResult

  fun hasCapturedSessionCandidate(): Boolean
}

class NautaClientPortalGateway(
  private val nautaClient: NautaClient,
) : NautaPortalGateway {
  override suspend fun inspectPortal(entryUrl: String): PortalInspectionResult =
    nautaClient.inspectPortal(entryUrl = entryUrl)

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
    queryEndpointOverride: String?,
    usernameForExperimentalQuery: String?,
  ): SessionQueryResult =
    nautaClient.querySessionStatus(
      internetCheckConfig = internetCheckConfig,
      queryEndpointOverride = queryEndpointOverride,
      usernameForExperimentalQuery = usernameForExperimentalQuery,
    )

  override suspend fun logout(usernameForLogout: String?): NautaLogoutResult =
    nautaClient.logout(usernameForLogout = usernameForLogout)

  override fun hasCapturedSessionCandidate(): Boolean =
    nautaClient.currentDataSession()?.capturedFields?.containsKey("ATTRIBUTE_UUID") == true ||
      nautaClient.lastVerifiedDataSession() != null
}

/**
 * Única fuente de verdad para el estado de conexión y automatización NAUTA en Fase 2.
 * Coordina `WifiMonitor`, `ConnectivityChecker`, `NautaPortalGateway`, `SessionTracker`
 * y `CredentialStore` evitando autenticaciones simultáneas o en SSIDs distintos al objetivo.
 * Sincroniza todas las acciones automáticas y manuales en `CoordinatorState` y `stepReports`.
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
  private val directInternetProbe: (suspend (InternetCheckerConfig) -> InternetCheckResult)? = null,
  private val onAlert: (CoordinatorAlert) -> Unit = {},
) {
  private val cycleMutex = Mutex()
  private val _state = MutableStateFlow(CoordinatorState())
  val state: StateFlow<CoordinatorState> = _state.asStateFlow()

  private val _locationAlertEvents = MutableSharedFlow<LocationSsidAlertEvent>(extraBufferCapacity = 4)
  val locationAlertEvents: SharedFlow<LocationSsidAlertEvent> = _locationAlertEvents.asSharedFlow()

  private var loopJob: Job? = null
  private var observersStarted = false
  private var lastAuthAttemptMonotonicMs: Long? = null
  private var autoRetryHaltedForError = false
  private var lastObservedWifiConnected: Boolean? = null
  private var lastObservedSsidMatch: SsidMatchResult? = null
  private var lastAlertedLocationBlockReason: SsidLocationBlockReason = SsidLocationBlockReason.NONE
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
      lastAlertedLocationBlockReason = SsidLocationBlockReason.NONE
      val updatedSession =
        sessionTracker.markDisconnectedOrExpired(
          clearValidSnapshot = true,
          reason = "Wi-Fi desconectada.",
        )
      val (step1Status, step1Detail) = AutomationStepMapper.fromWifiSnapshot(netSnap)
      val disconnectedSteps =
        buildUpdatedStepMap(
          AutomationStepId.CHECK_SSID to (step1Status to step1Detail),
          AutomationStepId.PROBE_INTERNET to (AutomationStepStatus.SKIPPED to "Wi-Fi desconectada."),
          AutomationStepId.INSPECT_PORTAL to (AutomationStepStatus.SKIPPED to "Wi-Fi desconectada."),
          AutomationStepId.AUTHENTICATE_CONFIGURED to (AutomationStepStatus.SKIPPED to "Wi-Fi desconectada."),
          AutomationStepId.QUERY_SESSION to (AutomationStepStatus.SKIPPED to "Wi-Fi desconectada."),
        )
      _state.update { current ->
        current.copy(
          wifiSnapshot = netSnap,
          connectionState = GuardianConnectionState.WIFI_DISCONNECTED,
          sessionSnapshot = updatedSession,
          nextRetryAtMonotonicMs = null,
          recoverableErrorReason = null,
          statusMessage = "Sin conexión Wi-Fi activa.",
          stepReports = disconnectedSteps,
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
      val (step1Status, step1Detail) = AutomationStepMapper.fromWifiSnapshot(netSnap)
      val blockedSteps =
        buildUpdatedStepMap(
          AutomationStepId.CHECK_SSID to (step1Status to step1Detail),
          AutomationStepId.PROBE_INTERNET to
            (AutomationStepStatus.SKIPPED to "Detenido: el SSID objetivo no está verificado."),
          AutomationStepId.INSPECT_PORTAL to
            (AutomationStepStatus.SKIPPED to "Detenido: el SSID objetivo no está verificado."),
          AutomationStepId.AUTHENTICATE_CONFIGURED to
            (AutomationStepStatus.BLOCKED to nonMatchingSsidExplanation(netSnap)),
          AutomationStepId.QUERY_SESSION to
            (AutomationStepStatus.SKIPPED to "Detenido: el SSID objetivo no está verificado."),
        )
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
          stepReports = blockedSteps,
        )
      }
      val locationBlockReason = netSnap.ssidLocationBlockReason()
      if (locationBlockReason != SsidLocationBlockReason.NONE) {
        if (lastAlertedLocationBlockReason != locationBlockReason) {
          lastAlertedLocationBlockReason = locationBlockReason
          maybeNotifyLocationSsidBlocked(
            netSnap = netSnap,
            reason = locationBlockReason,
            forceSystemAlert = _state.value.automationStatus == AutomationStatus.RUNNING,
            emitUiEvent = true,
          )
        }
      } else {
        lastAlertedLocationBlockReason = SsidLocationBlockReason.NONE
      }
      return
    }

    lastAlertedLocationBlockReason = SsidLocationBlockReason.NONE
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
    val snap = wifiMonitor.snapshot.value
    val locationBlock = snap.ssidLocationBlockReason()
    if (locationBlock != SsidLocationBlockReason.NONE) {
      lastAlertedLocationBlockReason = locationBlock
      maybeNotifyLocationSsidBlocked(
        netSnap = snap,
        reason = locationBlock,
        forceSystemAlert = true,
        emitUiEvent = true,
      )
    }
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
      evaluateOnce(allowAutoAuth = autoAllowed, forceAlertIfLocationBlocked = true)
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
      evaluateOnce(
        allowAutoAuth = true,
        forceBypassCooldown = false,
        forceAlertIfLocationBlocked = true,
      )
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
          val nowAfterCheck = monotonicClockMs()
          val waitMs =
            _state.value.nextRetryAtMonotonicMs
              ?.takeIf { it > nowAfterCheck }
              ?.let { target -> (target - nowAfterCheck).coerceIn(2_000L, intervalMs) }
              ?: intervalMs
          delay(waitMs)
        }
      }
  }

  suspend fun evaluateOnce(
    allowAutoAuth: Boolean,
    forceBypassCooldown: Boolean = false,
    forceAlertIfLocationBlocked: Boolean = false,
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
      setStepStatus(AutomationStepId.CHECK_SSID, AutomationStepStatus.RUNNING, "Verificando Wi-Fi y SSID objetivo…")
      wifiMonitor.refreshSnapshot("Evaluación de conectividad")
      val netSnap = wifiMonitor.snapshot.value
      val currentSettings = _state.value.settings

      if (!netSnap.isWifiConnected) {
        handleWifiSnapshotUpdate(netSnap)
        return
      }
      if (netSnap.ssidMatch != SsidMatchResult.MATCH) {
        handleWifiSnapshotUpdate(netSnap)
        val locationBlock = netSnap.ssidLocationBlockReason()
        if (forceAlertIfLocationBlocked && locationBlock != SsidLocationBlockReason.NONE) {
          maybeNotifyLocationSsidBlocked(
            netSnap = netSnap,
            reason = locationBlock,
            forceSystemAlert = true,
            emitUiEvent = true,
          )
        }
        return
      }

      val (ssidStatus, ssidDetail) = AutomationStepMapper.fromWifiSnapshot(netSnap)
      setStepStatus(AutomationStepId.CHECK_SSID, ssidStatus, ssidDetail)
      setStepStatus(AutomationStepId.PROBE_INTERNET, AutomationStepStatus.RUNNING, "Sondeando endpoints 204…")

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
      val (step2Status, step2Detail) = AutomationStepMapper.fromConnectivityEvaluation(evaluation)
      _state.update { it.copy(lastInternetResult = evaluation.rawResult) }
      setStepStatus(AutomationStepId.PROBE_INTERNET, step2Status, step2Detail)

      when (evaluation.assessment) {
        ConnectivityAssessment.INTERNET_AVAILABLE -> {
          setStepStatus(
            AutomationStepId.INSPECT_PORTAL,
            AutomationStepStatus.SKIPPED,
            "Internet 204 ya disponible; sin redirección cautiva pendiente.",
          )
          setStepStatus(
            AutomationStepId.AUTHENTICATE_CONFIGURED,
            AutomationStepStatus.SKIPPED,
            "No requiere autenticación (acceso a Internet ya abierto).",
          )

          val shouldQueryPortal =
            !portalQueriedOnceForCurrentConnection && portalGateway.hasCapturedSessionCandidate()
          val maybeSessionQuery =
            if (shouldQueryPortal) {
              portalQueriedOnceForCurrentConnection = true
              setStepStatus(AutomationStepId.QUERY_SESSION, AutomationStepStatus.RUNNING, "Consultando sesión en vivo…")
              runCatching { portalGateway.querySessionStatus(probeConfig, null, null) }.getOrNull()
            } else {
              null
            }

          if (shouldQueryPortal) {
            if (maybeSessionQuery != null) {
              _state.update { it.copy(lastSessionQueryResult = maybeSessionQuery) }
              val (qStatus, qDetail) = AutomationStepMapper.fromSessionQueryResult(maybeSessionQuery)
              setStepStatus(AutomationStepId.QUERY_SESSION, qStatus, qDetail)
            } else {
              setStepStatus(
                AutomationStepId.QUERY_SESSION,
                AutomationStepStatus.WARNING,
                "No se pudo completar la consulta de sesión.",
              )
            }
          } else {
            val existingStep5 = _state.value.stepReports[AutomationStepId.QUERY_SESSION]
            if (existingStep5 == null ||
              existingStep5.status == AutomationStepStatus.PENDING ||
              existingStep5.status == AutomationStepStatus.RUNNING
            ) {
              setStepStatus(
                AutomationStepId.QUERY_SESSION,
                AutomationStepStatus.SKIPPED,
                if (portalQueriedOnceForCurrentConnection) {
                  "Sesión ya evaluada en esta conexión."
                } else {
                  "Sin candidato de sesión capturado en memoria."
                },
              )
            }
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
          markStepsSkippedAfter(
            AutomationStepId.PROBE_INTERNET,
            "Fallo puntual tolerado; esperando siguiente comprobación.",
          )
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
          val canProbePortal =
            allowAutoAuth &&
              currentSettings.autoReconnectEnabled &&
              !autoRetryHaltedForError &&
              !retryPolicy.hasExceededMaxFailures(_state.value.consecutiveFailures)
          if (canProbePortal) {
            logger.log(
              "Coordinator",
              LogSeverity.INFO,
              "Sin salida a Internet (${evaluation.summary}); intentando descubrir/inspeccionar el portal cautivo…",
            )
            handleCaptiveOrExpired(
              wasConnected = wasConnected,
              reason = evaluation.summary,
              allowAutoAuth = true,
              forceBypassCooldown = forceBypassCooldown,
              probeConfig = probeConfig,
              isFallbackFromNoInternet = true,
            )
            return
          }
          markStepsSkippedAfter(
            AutomationStepId.PROBE_INTERNET,
            "Detenido: sin salida a Internet.",
          )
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
          markStepsSkippedAfter(
            AutomationStepId.PROBE_INTERNET,
            "Detenido: sondeo 204 inconcluso.",
          )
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

  /**
   * Ejecuta manualmente un único paso usando la configuración y credenciales guardadas,
   * sincronizando el estado compartido con la automatización.
   */
  suspend fun runConfiguredStep(stepId: AutomationStepId) {
    cycleMutex.withLock {
      _state.update { it.copy(isOperationInProgress = true, runningStep = stepId) }
      try {
        executeConfiguredStepLocked(stepId)
      } finally {
        _state.update { it.copy(isOperationInProgress = false, runningStep = null) }
      }
    }
  }

  /**
   * Ejecuta manualmente el flujo completo paso a paso (1..5) usando la configuración guardada,
   * sincronizando `CoordinatorState` y `stepReports`.
   */
  suspend fun runAllConfiguredSteps() {
    cycleMutex.withLock {
      _state.update {
        it.copy(
          isOperationInProgress = true,
          isRunningStepFlow = true,
          stepReports = defaultAutomationStepReports(),
        )
      }
      try {
        val ssidReport = executeConfiguredStepLocked(AutomationStepId.CHECK_SSID)
        if (ssidReport.status != AutomationStepStatus.PASSED) {
          markStepsSkippedAfter(
            AutomationStepId.CHECK_SSID,
            "Detenido: el SSID configurado no está verificado.",
          )
          return
        }

        val internetReport = executeConfiguredStepLocked(AutomationStepId.PROBE_INTERNET)
        if (internetReport.status == AutomationStepStatus.FAILED) {
          logger.log(
            "PasoConfig",
            LogSeverity.INFO,
            "Paso 2 sin Internet (${internetReport.detail}); continuando a Paso 3 para intentar descubrir el portal.",
          )
        }

        if (internetReport.status == AutomationStepStatus.PASSED) {
          setStepStatus(
            AutomationStepId.INSPECT_PORTAL,
            AutomationStepStatus.SKIPPED,
            "Internet 204 ya disponible; sin redirección cautiva pendiente.",
          )
          setStepStatus(
            AutomationStepId.AUTHENTICATE_CONFIGURED,
            AutomationStepStatus.SKIPPED,
            "No requiere autenticación (acceso a Internet ya abierto).",
          )
          executeConfiguredStepLocked(AutomationStepId.QUERY_SESSION)
          return
        }

        val portalReport = executeConfiguredStepLocked(AutomationStepId.INSPECT_PORTAL)
        if (portalReport.status == AutomationStepStatus.FAILED) {
          markStepsSkippedAfter(
            AutomationStepId.INSPECT_PORTAL,
            "Detenido: no se obtuvo formulario de login válido.",
          )
          return
        }

        if (portalReport.status == AutomationStepStatus.WARNING) {
          setStepStatus(
            AutomationStepId.AUTHENTICATE_CONFIGURED,
            AutomationStepStatus.SKIPPED,
            "El portal ya indica sesión activa.",
          )
          executeConfiguredStepLocked(AutomationStepId.QUERY_SESSION)
          return
        }

        val authReport = executeConfiguredStepLocked(AutomationStepId.AUTHENTICATE_CONFIGURED)
        if (authReport.status != AutomationStepStatus.PASSED &&
          authReport.status != AutomationStepStatus.WARNING
        ) {
          setStepStatus(
            AutomationStepId.QUERY_SESSION,
            AutomationStepStatus.SKIPPED,
            "Omitido porque la autenticación no se completó.",
          )
        } else if (
          _state.value.stepReports[AutomationStepId.QUERY_SESSION]?.status ==
            AutomationStepStatus.PENDING
        ) {
          executeConfiguredStepLocked(AutomationStepId.QUERY_SESSION)
        }
      } finally {
        _state.update {
          it.copy(
            isOperationInProgress = false,
            isRunningStepFlow = false,
            runningStep = null,
          )
        }
      }
    }
  }

  /**
   * Sondeo manual desde Avanzado (con endpoints o DNS personalizado).
   * Mantiene sincronizado el paso 2 y `lastInternetResult`.
   */
  suspend fun runManualInternetCheck(config: InternetCheckerConfig): InternetCheckResult {
    return cycleMutex.withLock {
      _state.update { it.copy(isOperationInProgress = true) }
      try {
        setStepStatus(
          AutomationStepId.PROBE_INTERNET,
          AutomationStepStatus.RUNNING,
          config.customDnsServer?.trim()?.takeIf { it.isNotEmpty() }?.let {
            "Sondeando Internet con DNS $it…"
          } ?: "Sondeando endpoints 204…",
        )
        val isCustomDns = !config.customDnsServer.isNullOrBlank()
        val raw =
          if (isCustomDns) {
            directInternetProbe?.invoke(config) ?: connectivityChecker.check(config, false).rawResult
          } else {
            val wasConnected = _state.value.connectionState == GuardianConnectionState.CONNECTED
            val eval = connectivityChecker.check(config, wasPreviouslyConnected = wasConnected)
            eval.rawResult
          }

        val (stepStatus, stepDetail) = AutomationStepMapper.fromInternetResult(raw)
        _state.update { it.copy(lastInternetResult = raw) }
        setStepStatus(AutomationStepId.PROBE_INTERNET, stepStatus, stepDetail)

        // Si es sondeo con DNS estándar y el SSID coincide, sincronizar estado de Panel también
        val netSnap = wifiMonitor.snapshot.value
        if (!isCustomDns && netSnap.isWifiConnected && netSnap.ssidMatch == SsidMatchResult.MATCH) {
          when (raw) {
            is InternetCheckResult.InternetAvailable -> {
              val updatedSession = sessionTracker.markConnectedVerifiedFromInternetOrPortal(null, null)
              _state.update {
                it.copy(
                  connectionState = GuardianConnectionState.CONNECTED,
                  sessionSnapshot = updatedSession,
                  consecutiveFailures = 0,
                  recoverableErrorReason = null,
                  statusMessage = "Internet 204 verificada manualmente en '${it.settings.targetSsid}'.",
                )
              }
            }
            is InternetCheckResult.CaptivePortalDetected -> {
              val updatedSession =
                sessionTracker.markDisconnectedOrExpired(clearValidSnapshot = false, reason = raw.evidence)
              _state.update {
                it.copy(
                  connectionState = GuardianConnectionState.CAPTIVE_PORTAL_DETECTED,
                  sessionSnapshot = updatedSession,
                  statusMessage = "Portal cautivo detectado manualmente: ${raw.evidence}",
                )
              }
            }
            is InternetCheckResult.NoInternet -> {
              val updatedSession = sessionTracker.recordCheckTimestampOnly(raw.reason)
              _state.update {
                it.copy(
                  connectionState = GuardianConnectionState.CONNECTED_NO_INTERNET,
                  sessionSnapshot = updatedSession,
                  statusMessage = "Wi-Fi sin salida a Internet (${raw.reason}).",
                )
              }
            }
            is InternetCheckResult.Inconclusive -> {
              sessionTracker.recordCheckTimestampOnly(raw.reason)
            }
          }
        }
        raw
      } finally {
        _state.update { it.copy(isOperationInProgress = false) }
      }
    }
  }

  /**
   * Inspección manual de portal desde Avanzado, sincronizada con Paso 3 y `lastPortalInspectionResult`.
   */
  suspend fun runManualPortalInspection(
    entryUrl: String,
    viaCaptiveRedirect: Boolean,
  ): PortalInspectionResult {
    return cycleMutex.withLock {
      _state.update { it.copy(isOperationInProgress = true) }
      try {
        setStepStatus(
          AutomationStepId.INSPECT_PORTAL,
          AutomationStepStatus.RUNNING,
          if (viaCaptiveRedirect) "Descubriendo portal vía redirección HTTP…"
          else "Inspeccionando portal HTTP…",
        )
        val result =
          if (viaCaptiveRedirect) {
            portalGateway.inspectPortalWithCaptiveDiscovery(entryUrl)
          } else {
            portalGateway.inspectPortal(entryUrl)
          }
        val (status, detail) = AutomationStepMapper.fromPortalInspection(result)
        _state.update { it.copy(lastPortalInspectionResult = result) }
        setStepStatus(AutomationStepId.INSPECT_PORTAL, status, detail)
        result
      } finally {
        _state.update { it.copy(isOperationInProgress = false) }
      }
    }
  }

  /**
   * Autenticación manual con credenciales introducidas en Avanzado, sincronizada con Paso 4, Paso 5
   * y el estado principal de `Panel`.
   */
  suspend fun runManualAuthTest(
    username: String,
    password: String,
    internetCheckConfig: InternetCheckerConfig,
  ): NautaAuthResult {
    return cycleMutex.withLock {
      _state.update { it.copy(isOperationInProgress = true) }
      try {
        setStepStatus(
          AutomationStepId.AUTHENTICATE_CONFIGURED,
          AutomationStepStatus.RUNNING,
          "Autenticando manualmente en el portal…",
        )
        val result =
          portalGateway.authenticate(
            username = username,
            password = password,
            internetCheckConfig = internetCheckConfig,
          )
        _state.update { it.copy(lastAuthResult = result) }
        val (step4Status, step4Detail) =
          AutomationStepMapper.fromAuthResult(result, sourceLabel = "prueba manual")
        setStepStatus(AutomationStepId.AUTHENTICATE_CONFIGURED, step4Status, step4Detail)
        syncCoordinatorWithAuthResult(result, sourceLabel = "Autenticación manual")
        result
      } finally {
        _state.update { it.copy(isOperationInProgress = false) }
      }
    }
  }

  /**
   * Consulta manual de sesión desde Avanzado, sincronizada con Paso 5 y `SessionTracker`.
   */
  suspend fun runManualSessionQuery(
    internetCheckConfig: InternetCheckerConfig,
    queryEndpointOverride: String?,
    usernameForExperimentalQuery: String?,
  ): SessionQueryResult {
    return cycleMutex.withLock {
      _state.update { it.copy(isOperationInProgress = true) }
      try {
        setStepStatus(
          AutomationStepId.QUERY_SESSION,
          AutomationStepStatus.RUNNING,
          "Consultando estado de sesión en el portal…",
        )
        val result =
          portalGateway.querySessionStatus(
            internetCheckConfig = internetCheckConfig,
            queryEndpointOverride = queryEndpointOverride,
            usernameForExperimentalQuery = usernameForExperimentalQuery,
          )
        _state.update { it.copy(lastSessionQueryResult = result) }
        val (status, detail) = AutomationStepMapper.fromSessionQueryResult(result)
        setStepStatus(AutomationStepId.QUERY_SESSION, status, detail)
        syncCoordinatorWithSessionQuery(result, sourceLabel = "Consulta manual")
        result
      } finally {
        _state.update { it.copy(isOperationInProgress = false) }
      }
    }
  }

  private suspend fun executeConfiguredStepLocked(stepId: AutomationStepId): AutomationStepReport {
    setStepStatus(stepId, AutomationStepStatus.RUNNING, "Ejecutando…")
    val coordSettings = _state.value.settings
    val probeConfig = probeConfigProvider()

    when (stepId) {
      AutomationStepId.CHECK_SSID -> {
        wifiMonitor.refreshSnapshot("Prueba manual paso 1: SSID configurado")
        val netSnap = wifiMonitor.snapshot.value
        val (status, detail) = AutomationStepMapper.fromWifiSnapshot(netSnap)
        logger.log(
          "PasoConfig",
          if (status == AutomationStepStatus.PASSED) LogSeverity.SUCCESS else LogSeverity.WARNING,
          "Paso 1 (SSID): $detail",
        )
        if (!netSnap.isWifiConnected || netSnap.ssidMatch != SsidMatchResult.MATCH) {
          handleWifiSnapshotUpdate(netSnap)
          val locationBlock = netSnap.ssidLocationBlockReason()
          if (locationBlock != SsidLocationBlockReason.NONE) {
            maybeNotifyLocationSsidBlocked(
              netSnap = netSnap,
              reason = locationBlock,
              forceSystemAlert = true,
              emitUiEvent = true,
            )
          }
        } else {
          _state.update { current ->
            current.copy(
              wifiSnapshot = netSnap,
              recoverableErrorReason =
                if (current.connectionState == GuardianConnectionState.ERROR &&
                  lastObservedSsidMatch == SsidMatchResult.NO_TARGET_CONFIGURED
                ) null else current.recoverableErrorReason,
            )
          }
          setStepStatus(stepId, status, detail)
        }
      }

      AutomationStepId.PROBE_INTERNET -> {
        val wasConnected = _state.value.connectionState == GuardianConnectionState.CONNECTED
        val eval = connectivityChecker.check(probeConfig, wasPreviouslyConnected = wasConnected)
        val (status, detail) = AutomationStepMapper.fromConnectivityEvaluation(eval)
        _state.update { it.copy(lastInternetResult = eval.rawResult) }
        setStepStatus(stepId, status, detail)

        val netSnap = wifiMonitor.snapshot.value
        if (netSnap.isWifiConnected && netSnap.ssidMatch == SsidMatchResult.MATCH) {
          when (eval.assessment) {
            ConnectivityAssessment.INTERNET_AVAILABLE -> {
              val updatedSession = sessionTracker.markConnectedVerifiedFromInternetOrPortal(null, null)
              _state.update {
                it.copy(
                  connectionState = GuardianConnectionState.CONNECTED,
                  sessionSnapshot = updatedSession,
                  consecutiveFailures = 0,
                  recoverableErrorReason = null,
                  statusMessage = "Conectado en '${coordSettings.targetSsid}'. ${eval.summary}",
                )
              }
            }
            ConnectivityAssessment.CAPTIVE_PORTAL_DETECTED -> {
              val updatedSession =
                sessionTracker.markDisconnectedOrExpired(clearValidSnapshot = true, reason = eval.summary)
              _state.update {
                it.copy(
                  connectionState =
                    if (wasConnected) GuardianConnectionState.SESSION_EXPIRED
                    else GuardianConnectionState.CAPTIVE_PORTAL_DETECTED,
                  sessionSnapshot = updatedSession,
                  statusMessage = "Portal cautivo detectado: ${eval.summary}",
                )
              }
            }
            ConnectivityAssessment.CONNECTION_DROPPED -> {
              val updatedSession =
                sessionTracker.markDisconnectedOrExpired(clearValidSnapshot = false, reason = eval.summary)
              _state.update {
                it.copy(
                  connectionState = GuardianConnectionState.CONNECTED_NO_INTERNET,
                  sessionSnapshot = updatedSession,
                  statusMessage = "Wi-Fi conectada sin salida a Internet (${eval.summary}).",
                )
              }
            }
            ConnectivityAssessment.TRANSIENT_FAILURE_WITHIN_TOLERANCE,
            ConnectivityAssessment.INCONCLUSIVE, -> {
              sessionTracker.recordCheckTimestampOnly(eval.summary)
            }
          }
        }
      }

      AutomationStepId.INSPECT_PORTAL -> {
        val result = portalGateway.inspectPortalWithCaptiveDiscovery(coordSettings.portalEntryUrl)
        val (status, detail) = AutomationStepMapper.fromPortalInspection(result)
        _state.update { it.copy(lastPortalInspectionResult = result) }
        setStepStatus(stepId, status, detail)
      }

      AutomationStepId.AUTHENTICATE_CONFIGURED -> {
        wifiMonitor.refreshSnapshot("Prueba manual paso 4: verificar SSID antes de auth")
        val snap = wifiMonitor.snapshot.value
        if (!snap.isWifiConnected || snap.ssidMatch != SsidMatchResult.MATCH) {
          val reason =
            if (!snap.isWifiConnected) {
              "Wi-Fi desconectada."
            } else {
              "SSID no coincide o sin verificar (${snap.ssidMatch.name})."
            }
          val detail = "Bloqueado por guardia de seguridad: $reason"
          logger.log("PasoConfig", LogSeverity.WARNING, "Paso 4 bloqueado: $reason")
          setStepStatus(stepId, AutomationStepStatus.BLOCKED, detail)
          val locationBlock = snap.ssidLocationBlockReason()
          if (locationBlock != SsidLocationBlockReason.NONE) {
            maybeNotifyLocationSsidBlocked(
              netSnap = snap,
              reason = locationBlock,
              forceSystemAlert = true,
              emitUiEvent = true,
            )
          }
          return _state.value.stepReports[stepId]!!
        }

        val creds = credentialStore.load()
        if (creds == null) {
          setStepStatus(
            stepId,
            AutomationStepStatus.BLOCKED,
            "No hay credenciales cifradas guardadas en Config.",
          )
          return _state.value.stepReports[stepId]!!
        }

        var authRes =
          portalGateway.authenticate(
            username = creds.username,
            password = creds.password,
            internetCheckConfig = probeConfig,
          )
        if (authRes is NautaAuthResult.ProtocolNotVerified) {
          val insp = portalGateway.inspectPortalWithCaptiveDiscovery(coordSettings.portalEntryUrl)
          val (inspStatus, inspDetail) = AutomationStepMapper.fromPortalInspection(insp)
          _state.update { it.copy(lastPortalInspectionResult = insp) }
          setStepStatus(AutomationStepId.INSPECT_PORTAL, inspStatus, inspDetail)
          if (insp is PortalInspectionResult.Success &&
            insp.report.verificationStatus == ProtocolVerificationStatus.OBSERVED_FORM_READY
          ) {
            authRes =
              portalGateway.authenticate(
                username = creds.username,
                password = creds.password,
                internetCheckConfig = probeConfig,
              )
          }
        }

        _state.update { it.copy(lastAuthResult = authRes) }
        val (status, detail) = AutomationStepMapper.fromAuthResult(authRes)
        setStepStatus(stepId, status, detail)
        syncCoordinatorWithAuthResult(authRes, sourceLabel = "Paso 4 (Config)")
      }

      AutomationStepId.QUERY_SESSION -> {
        val result = portalGateway.querySessionStatus(probeConfig, null, null)
        _state.update { it.copy(lastSessionQueryResult = result) }
        val (status, detail) = AutomationStepMapper.fromSessionQueryResult(result)
        setStepStatus(stepId, status, detail)
        syncCoordinatorWithSessionQuery(result, sourceLabel = "Paso 5 (Config)")
      }
    }
    return _state.value.stepReports[stepId]!!
  }

  private fun syncCoordinatorWithAuthResult(
    authResult: NautaAuthResult,
    sourceLabel: String,
  ) {
    when (authResult) {
      is NautaAuthResult.Authenticated -> {
        if (authResult.verifiedInternet) {
          portalQueriedOnceForCurrentConnection = true
          autoRetryHaltedForError = false
          val connectedSnap =
            sessionTracker.markConnectedByAppAuth(
              sessionInfo = authResult.sessionInfo,
              dataSession = authResult.dataSession,
              sourceLabel = sourceLabel,
            )
          val info = authResult.sessionInfo
          val step5Report =
            if (info != null) {
              val qRes = SessionQueryResult.StatusEvaluated(info, authResult.dataSession)
              _state.update { it.copy(lastSessionQueryResult = qRes) }
              AutomationStepMapper.fromSessionInfo(info)
            } else {
              AutomationStepStatus.WARNING to
                "Autenticado y verificado; el portal no devolvió detalles de tiempo."
            }
          setStepStatus(AutomationStepId.QUERY_SESSION, step5Report.first, step5Report.second)
          _state.update { current ->
            current.copy(
              connectionState = GuardianConnectionState.CONNECTED,
              sessionSnapshot = connectedSnap,
              consecutiveFailures = 0,
              nextRetryAtMonotonicMs = null,
              recoverableErrorReason = null,
              statusMessage = "Conectado y verificado ($sourceLabel).",
            )
          }
        } else {
          val msg = "El portal respondió sin confirmar acceso externo 204."
          _state.update {
            it.copy(
              connectionState = GuardianConnectionState.ERROR,
              recoverableErrorReason = msg,
              statusMessage = msg,
            )
          }
        }
      }
      is NautaAuthResult.SessionAlreadyActive -> {
        if (authResult.verifiedInternet) {
          autoRetryHaltedForError = false
          val connectedSnap =
            sessionTracker.markConnectedVerifiedFromInternetOrPortal(
              sessionInfo = authResult.sessionInfo,
              dataSession = authResult.dataSession,
              sourceLabel = sourceLabel,
            )
          authResult.sessionInfo?.let { info ->
            val qRes = SessionQueryResult.StatusEvaluated(info, authResult.dataSession)
            _state.update { it.copy(lastSessionQueryResult = qRes) }
            val (s5, d5) = AutomationStepMapper.fromSessionInfo(info)
            setStepStatus(AutomationStepId.QUERY_SESSION, s5, d5)
          }
          _state.update { current ->
            current.copy(
              connectionState = GuardianConnectionState.CONNECTED,
              sessionSnapshot = connectedSnap,
              consecutiveFailures = 0,
              nextRetryAtMonotonicMs = null,
              recoverableErrorReason = null,
              statusMessage = "Sesión ya activa confirmada ($sourceLabel).",
            )
          }
        }
      }
      is NautaAuthResult.InvalidCredentials -> {
        val updatedSession =
          sessionTracker.markDisconnectedOrExpired(
            clearValidSnapshot = true,
            reason = authResult.reason,
          )
        val msg = "Credenciales rechazadas: ${authResult.reason}"
        _state.update {
          it.copy(
            connectionState = GuardianConnectionState.ERROR,
            sessionSnapshot = updatedSession,
            recoverableErrorReason = msg,
            statusMessage = msg,
          )
        }
      }
      is NautaAuthResult.TlsError -> {
        val msg = "Error TLS estricto: ${authResult.reason}"
        _state.update {
          it.copy(
            connectionState = GuardianConnectionState.ERROR,
            recoverableErrorReason = msg,
            statusMessage = msg,
          )
        }
      }
      else -> Unit
    }
  }

  private fun syncCoordinatorWithSessionQuery(
    result: SessionQueryResult,
    sourceLabel: String,
  ) {
    if (result is SessionQueryResult.StatusEvaluated) {
      val info = result.info
      val ds = result.dataSessionSummary
      when {
        info.state == NautaSessionState.EXPIRED_VERIFIED -> {
          val updated =
            sessionTracker.markDisconnectedOrExpired(
              clearValidSnapshot = true,
              reason = info.note,
            )
          _state.update {
            it.copy(
              connectionState = GuardianConnectionState.SESSION_EXPIRED,
              sessionSnapshot = updated,
              statusMessage = "Sesión expirada confirmada por el portal.",
            )
          }
        }
        info.state == NautaSessionState.ACTIVE_VERIFIED ||
          info.remainingTime is RemainingTimeResult.Confirmed -> {
          val updated =
            sessionTracker.markConnectedVerifiedFromInternetOrPortal(
              sessionInfo = info,
              dataSession = ds,
              sourceLabel = sourceLabel,
            )
          _state.update {
            it.copy(
              connectionState = GuardianConnectionState.CONNECTED,
              sessionSnapshot = updated,
              consecutiveFailures = 0,
              recoverableErrorReason = null,
              statusMessage = "Sesión activa confirmada por el portal ($sourceLabel).",
            )
          }
        }
        else -> {
          val updated = sessionTracker.recordCheckTimestampOnly(info.note)
          _state.update { it.copy(sessionSnapshot = updated) }
        }
      }
    }
  }

  private suspend fun handleCaptiveOrExpired(
    wasConnected: Boolean,
    reason: String,
    allowAutoAuth: Boolean,
    forceBypassCooldown: Boolean,
    probeConfig: InternetCheckerConfig,
    isFallbackFromNoInternet: Boolean = false,
  ) {
    val updatedSession =
      sessionTracker.markDisconnectedOrExpired(
        clearValidSnapshot = true,
        reason = reason,
      )
    val initialDetectedState =
      if (wasConnected) GuardianConnectionState.SESSION_EXPIRED
      else GuardianConnectionState.CAPTIVE_PORTAL_DETECTED

    if (wasConnected && !isFallbackFromNoInternet) {
      emitAlert(
        CoordinatorAlertType.SESSION_EXPIRED_OR_DROPPED,
        "Sesión NAUTA expirada",
        "El portal cautivo interceptó la conexión.",
      )
    }

    if (!allowAutoAuth) {
      markStepsSkippedAfter(
        AutomationStepId.PROBE_INTERNET,
        if (initialDetectedState == GuardianConnectionState.SESSION_EXPIRED) {
          "Sesión expirada; reconexión automática inactiva o en pausa."
        } else {
          "Portal cautivo detectado; reconexión automática inactiva o en pausa."
        },
      )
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
      setStepStatus(
        AutomationStepId.INSPECT_PORTAL,
        AutomationStepStatus.SKIPPED,
        "Omitido por falta de credenciales en Config.",
      )
      setStepStatus(
        AutomationStepId.AUTHENTICATE_CONFIGURED,
        AutomationStepStatus.BLOCKED,
        "No hay credenciales NAUTA guardadas en Config.",
      )
      setStepStatus(
        AutomationStepId.QUERY_SESSION,
        AutomationStepStatus.SKIPPED,
        "Omitido por falta de credenciales.",
      )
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
      setStepStatus(AutomationStepId.INSPECT_PORTAL, AutomationStepStatus.SKIPPED, "Límite de reintentos alcanzado.")
      setStepStatus(AutomationStepId.AUTHENTICATE_CONFIGURED, AutomationStepStatus.BLOCKED, errorMsg)
      setStepStatus(AutomationStepId.QUERY_SESSION, AutomationStepStatus.SKIPPED, "Límite de reintentos alcanzado.")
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
      val waitSec = (cooldownRemaining + 999) / 1000
      setStepStatus(AutomationStepId.INSPECT_PORTAL, AutomationStepStatus.SKIPPED, "En espera de cooldown (${waitSec}s).")
      setStepStatus(
        AutomationStepId.AUTHENTICATE_CONFIGURED,
        AutomationStepStatus.BLOCKED,
        "Esperando tiempo mínimo entre intentos (${waitSec}s).",
      )
      setStepStatus(AutomationStepId.QUERY_SESSION, AutomationStepStatus.SKIPPED, "En espera de cooldown (${waitSec}s).")
      _state.update { current ->
        current.copy(
          connectionState =
            if (isFallbackFromNoInternet) GuardianConnectionState.CONNECTED_NO_INTERNET
            else GuardianConnectionState.RETRY_WAIT,
          sessionSnapshot = updatedSession,
          nextRetryAtMonotonicMs = nextRetry,
          statusMessage =
            if (isFallbackFromNoInternet) {
              "Wi-Fi sin Internet. Próxima comprobación del portal en ${waitSec}s."
            } else {
              "Esperando tiempo mínimo entre intentos (${waitSec}s)."
            },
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

    setStepStatus(
      AutomationStepId.INSPECT_PORTAL,
      AutomationStepStatus.RUNNING,
      "Descubriendo portal vía redirección cautiva HTTP…",
    )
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
    _state.update { it.copy(lastPortalInspectionResult = inspection) }
    val (inspStepStatus, inspStepDetail) = AutomationStepMapper.fromPortalInspection(inspection)
    setStepStatus(AutomationStepId.INSPECT_PORTAL, inspStepStatus, inspStepDetail)

    when (inspection) {
      is PortalInspectionResult.TlsError -> {
        autoRetryHaltedForError = true
        markStepsSkippedAfter(AutomationStepId.INSPECT_PORTAL, "Detenido por error TLS en Paso 3.")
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
        if (isFallbackFromNoInternet) {
          markStepsSkippedAfter(AutomationStepId.INSPECT_PORTAL, "Sin Internet ni portal accesible; reintento programado.")
          val failures = _state.value.consecutiveFailures + 1
          val canScheduleWait = !retryPolicy.hasExceededMaxFailures(failures)
          val nextRetry =
            if (canScheduleWait) {
              monotonicClockMs() + retryPolicy.nextBackoffDelayMs(failures)
            } else {
              null
            }
          val noInternetSession =
            sessionTracker.markDisconnectedOrExpired(
              clearValidSnapshot = false,
              reason = reason,
            )
          _state.update { current ->
            current.copy(
              connectionState = GuardianConnectionState.CONNECTED_NO_INTERNET,
              sessionSnapshot = noInternetSession,
              consecutiveFailures = failures,
              nextRetryAtMonotonicMs = nextRetry,
              recoverableErrorReason =
                if (!canScheduleWait) {
                  "Sin salida a Internet ni acceso al portal tras $failures comprobaciones fallidas."
                } else {
                  null
                },
              statusMessage =
                if (nextRetry != null) {
                  "Wi-Fi conectada sin Internet ni portal accesible. Próximo reintento en ${(nextRetry - monotonicClockMs()) / 1000}s."
                } else {
                  "Wi-Fi conectada sin salida a Internet ($reason)."
                },
            )
          }
          if (wasConnected) {
            emitAlert(
              CoordinatorAlertType.SESSION_EXPIRED_OR_DROPPED,
              "Conectividad perdida",
              "La red ${_state.value.settings.targetSsid} perdió acceso a Internet.",
            )
          }
          return
        }
        markStepsSkippedAfter(AutomationStepId.INSPECT_PORTAL, "Portal inaccesible; reintento programado.")
        scheduleBackoffRetry(
          reason = "Portal inaccesible (${inspection.causeType}): ${inspection.message}",
          updatedSession = updatedSession,
        )
        return
      }
      is PortalInspectionResult.Success -> {
        val status = inspection.report.verificationStatus
        if (status == ProtocolVerificationStatus.ALREADY_LOGGED_IN_OR_STATUS_PAGE) {
          setStepStatus(
            AutomationStepId.AUTHENTICATE_CONFIGURED,
            AutomationStepStatus.SKIPPED,
            "Portal indica sesión ya activa.",
          )
          val recheck = connectivityChecker.check(probeConfig, wasPreviouslyConnected = false)
          _state.update { it.copy(lastInternetResult = recheck.rawResult) }
          val (rcStatus, rcDetail) = AutomationStepMapper.fromConnectivityEvaluation(recheck)
          setStepStatus(AutomationStepId.PROBE_INTERNET, rcStatus, rcDetail)
          if (recheck.assessment == ConnectivityAssessment.INTERNET_AVAILABLE) {
            val connectedSnap =
              sessionTracker.markConnectedVerifiedFromInternetOrPortal(null, null)
            setStepStatus(
              AutomationStepId.QUERY_SESSION,
              AutomationStepStatus.PASSED,
              "Sesión activa confirmada por portal y sonda 204.",
            )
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
            setStepStatus(
              AutomationStepId.QUERY_SESSION,
              AutomationStepStatus.WARNING,
              "Portal muestra sesión activa pero 204 no responde.",
            )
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
          markStepsSkippedAfter(AutomationStepId.INSPECT_PORTAL, "Sin formulario válido en Paso 3.")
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

    setStepStatus(
      AutomationStepId.AUTHENTICATE_CONFIGURED,
      AutomationStepStatus.RUNNING,
      "Enviando credenciales cifradas al portal…",
    )
    val authResult =
      portalGateway.authenticate(
        username = creds.username,
        password = creds.password,
        internetCheckConfig = probeConfig,
      )
    _state.update { it.copy(lastAuthResult = authResult) }
    val (authStepStatus, authStepDetail) = AutomationStepMapper.fromAuthResult(authResult)
    setStepStatus(AutomationStepId.AUTHENTICATE_CONFIGURED, authStepStatus, authStepDetail)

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
          val info = authResult.sessionInfo
          if (info != null) {
            val qRes = SessionQueryResult.StatusEvaluated(info, authResult.dataSession)
            _state.update { it.copy(lastSessionQueryResult = qRes) }
            val (s5, d5) = AutomationStepMapper.fromSessionInfo(info)
            setStepStatus(AutomationStepId.QUERY_SESSION, s5, d5)
          } else {
            setStepStatus(
              AutomationStepId.QUERY_SESSION,
              AutomationStepStatus.WARNING,
              "Autenticado; el portal no devolvió tiempo restante.",
            )
          }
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
          setStepStatus(
            AutomationStepId.QUERY_SESSION,
            AutomationStepStatus.SKIPPED,
            "Internet 204 no confirmada tras autenticar.",
          )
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
          authResult.sessionInfo?.let { info ->
            val qRes = SessionQueryResult.StatusEvaluated(info, authResult.dataSession)
            _state.update { it.copy(lastSessionQueryResult = qRes) }
            val (s5, d5) = AutomationStepMapper.fromSessionInfo(info)
            setStepStatus(AutomationStepId.QUERY_SESSION, s5, d5)
          }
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
          setStepStatus(
            AutomationStepId.QUERY_SESSION,
            AutomationStepStatus.WARNING,
            "Portal indica sesión activa sin 204 confirmado.",
          )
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
        setStepStatus(
          AutomationStepId.QUERY_SESSION,
          AutomationStepStatus.SKIPPED,
          "Omitido: credenciales rechazadas.",
        )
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
        setStepStatus(AutomationStepId.QUERY_SESSION, AutomationStepStatus.SKIPPED, "Omitido por error TLS.")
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
        setStepStatus(
          AutomationStepId.QUERY_SESSION,
          AutomationStepStatus.SKIPPED,
          "Omitido por respuesta ambigua del portal.",
        )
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
        setStepStatus(
          AutomationStepId.QUERY_SESSION,
          AutomationStepStatus.SKIPPED,
          "Omitido: protocolo no verificado.",
        )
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
        setStepStatus(
          AutomationStepId.QUERY_SESSION,
          AutomationStepStatus.SKIPPED,
          "Omitido por espera mínima entre intentos.",
        )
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
        setStepStatus(
          AutomationStepId.QUERY_SESSION,
          AutomationStepStatus.SKIPPED,
          "Omitido por error de red en autenticación.",
        )
        scheduleBackoffRetry(
          reason = "Error de red (${authResult.causeType}): ${authResult.message}",
          updatedSession = updatedSession,
        )
      }
    }
  }

  private fun setStepStatus(
    stepId: AutomationStepId,
    status: AutomationStepStatus,
    detail: String,
  ) {
    val now = wallClockMs()
    _state.update { current ->
      val updated = current.stepReports.toMutableMap()
      updated[stepId] =
        AutomationStepReport(
          step = stepId,
          status = status,
          detail = detail,
          updatedAtEpochMs = now,
        )
      current.copy(stepReports = updated)
    }
  }

  suspend fun logoutSession(usernameOverride: String? = null): NautaLogoutResult {
    if (!cycleMutex.tryLock()) {
      val busy = NautaLogoutResult.Unavailable("Hay otra operación de red en curso; espera un momento.")
      logger.log("Coordinator", LogSeverity.WARNING, "Cierre de sesión omitido: ${busy.reason}")
      _state.update { it.copy(lastLogoutResult = busy) }
      return busy
    }
    _state.update { it.copy(isLoggingOut = true, isOperationInProgress = true) }
    try {
      val resolvedUser =
        usernameOverride?.trim()?.takeIf { it.isNotEmpty() }
          ?: credentialStore.load()?.username
      val result = portalGateway.logout(usernameForLogout = resolvedUser)
      when (result) {
        is NautaLogoutResult.LoggedOut -> {
          portalQueriedOnceForCurrentConnection = false
          autoRetryHaltedForError = false
          if (_state.value.automationStatus == AutomationStatus.RUNNING) {
            loopJob?.cancel()
            loopJob = null
          }
          val nextAutoStatus =
            if (_state.value.automationStatus == AutomationStatus.RUNNING) {
              AutomationStatus.PAUSED
            } else {
              _state.value.automationStatus
            }
          val updatedSession =
            sessionTracker.markDisconnectedOrExpired(
              clearValidSnapshot = true,
              reason = "Sesión cerrada manualmente (${result.note}).",
            )
          setStepStatus(
            AutomationStepId.QUERY_SESSION,
            AutomationStepStatus.WARNING,
            "Sesión cerrada manualmente en ${result.endpointUsed} (HTTP ${result.httpStatus}).",
          )
          _state.update { current ->
            current.copy(
              connectionState = GuardianConnectionState.SESSION_EXPIRED,
              automationStatus = nextAutoStatus,
              sessionSnapshot = updatedSession,
              nextRetryAtMonotonicMs = null,
              recoverableErrorReason = null,
              lastLogoutResult = result,
              statusMessage =
                if (nextAutoStatus == AutomationStatus.PAUSED) {
                  "Sesión cerrada manualmente. Automatización en pausa para evitar reconexión inmediata."
                } else {
                  "Sesión cerrada manualmente en el portal."
                },
            )
          }
        }
        is NautaLogoutResult.Unavailable -> {
          logger.log("Coordinator", LogSeverity.WARNING, "Cierre de sesión no completado: ${result.reason}")
          _state.update {
            it.copy(
              lastLogoutResult = result,
              statusMessage = result.reason,
            )
          }
        }
        is NautaLogoutResult.TlsError -> {
          logger.log("Coordinator", LogSeverity.ERROR, "Error TLS en cierre de sesión: ${result.reason}")
          _state.update {
            it.copy(
              lastLogoutResult = result,
              statusMessage = "Error TLS cerrando sesión: ${result.reason}",
            )
          }
        }
        is NautaLogoutResult.NetworkError -> {
          logger.log(
            "Coordinator",
            LogSeverity.ERROR,
            "Error de red en cierre de sesión (${result.causeType}): ${result.message}",
          )
          _state.update {
            it.copy(
              lastLogoutResult = result,
              statusMessage = "Error de red cerrando sesión (${result.causeType}).",
            )
          }
        }
      }
      return result
    } finally {
      _state.update { it.copy(isLoggingOut = false, isOperationInProgress = false) }
      cycleMutex.unlock()
    }
  }

  private fun markStepsSkippedAfter(afterStep: AutomationStepId, reason: String) {
    val now = wallClockMs()
    _state.update { current ->
      val updated = current.stepReports.toMutableMap()
      AutomationStepId.entries
        .filter { it.stepNumber > afterStep.stepNumber }
        .forEach { step ->
          updated[step] =
            AutomationStepReport(
              step = step,
              status = AutomationStepStatus.SKIPPED,
              detail = reason,
              updatedAtEpochMs = now,
            )
        }
      current.copy(stepReports = updated)
    }
  }

  private fun buildUpdatedStepMap(
    vararg pairs: Pair<AutomationStepId, Pair<AutomationStepStatus, String>>,
  ): Map<AutomationStepId, AutomationStepReport> {
    val now = wallClockMs()
    val map = _state.value.stepReports.toMutableMap()
    for ((step, statusAndDetail) in pairs) {
      map[step] =
        AutomationStepReport(
          step = step,
          status = statusAndDetail.first,
          detail = statusAndDetail.second,
          updatedAtEpochMs = now,
        )
    }
    return map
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

  private fun emitAlert(
    type: CoordinatorAlertType,
    title: String,
    message: String,
    locationBlockReason: SsidLocationBlockReason = SsidLocationBlockReason.NONE,
  ) {
    if (_state.value.settings.notificationsEnabled) {
      onAlert(
        CoordinatorAlert(
          type = type,
          title = title,
          message = message,
          timestampEpochMs = wallClockMs(),
          locationBlockReason = locationBlockReason,
        ),
      )
    }
  }

  private fun maybeNotifyLocationSsidBlocked(
    netSnap: NetworkSnapshot,
    reason: SsidLocationBlockReason,
    forceSystemAlert: Boolean,
    emitUiEvent: Boolean,
  ) {
    if (reason == SsidLocationBlockReason.NONE) return
    val target = netSnap.targetSsid.ifBlank { "(sin objetivo)" }
    val msg =
      when (reason) {
        SsidLocationBlockReason.PERMISSION_DENIED ->
          "No se puede verificar el SSID '$target' porque falta el permiso de ubicación precisa en Android."
        SsidLocationBlockReason.LOCATION_SERVICES_DISABLED ->
          "No se puede verificar el SSID '$target' porque los Servicios de ubicación (GPS) están desactivados."
        SsidLocationBlockReason.NONE -> return
      }
    logger.log("LocationGuard", LogSeverity.WARNING, msg)
    if (forceSystemAlert) {
      emitAlert(
        type = CoordinatorAlertType.SSID_LOCATION_REQUIRED,
        title = "No se puede verificar el SSID",
        message = msg,
        locationBlockReason = reason,
      )
    }
    if (emitUiEvent) {
      _locationAlertEvents.tryEmit(
        LocationSsidAlertEvent(
          reason = reason,
          targetSsid = target,
          message = msg,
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
