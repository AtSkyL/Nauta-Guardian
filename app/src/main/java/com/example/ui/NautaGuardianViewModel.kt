package com.example.ui

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.NautaGuardianAppContainer
import com.example.NautaGuardianApplication
import com.example.android.network.NetworkSnapshot
import com.example.android.network.SsidMatchResult
import com.example.android.network.SsidState
import com.example.android.network.SsidUtils
import com.example.android.notifications.GuardianNotifier
import com.example.android.service.GuardianMonitorService
import com.example.core.connectivity.InternetCheckResult
import com.example.core.connectivity.InternetCheckerConfig
import com.example.core.connectivity.ProbeEndpoint
import com.example.core.coordinator.AutomationStatus
import com.example.core.coordinator.ConnectionCoordinator
import com.example.core.coordinator.CoordinatorState
import com.example.core.coordinator.GuardianConnectionState
import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import com.example.core.logging.SanitizedLogEntry
import com.example.core.nauta.DataSession
import com.example.core.nauta.NautaAuthResult
import com.example.core.nauta.NautaClientConfig
import com.example.core.nauta.NautaSessionState
import com.example.core.nauta.PortalInspectionResult
import com.example.core.nauta.ProtocolVerificationStatus
import com.example.core.nauta.RemainingTimeResult
import com.example.core.nauta.SessionQueryResult
import com.example.core.nauta.SessionTracker
import com.example.core.security.CredentialSaveResult
import com.example.core.storage.GuardianSettings
import com.example.core.update.UpdateUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class GuardianTab {
  PANEL,
  SETTINGS,
  PORTAL,
  DIAGNOSTICS,
}

data class LastValidSessionSnapshot(
  val state: NautaSessionState,
  val remainingTime: RemainingTimeResult,
  val dataSession: DataSession,
  val capturedAtEpochMs: Long,
  val sourceLabel: String,
)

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

fun defaultConfiguredStepReports(): Map<AutomationStepId, AutomationStepReport> =
  AutomationStepId.entries.associateWith { AutomationStepReport(step = it) }

data class NautaGuardianUiState(
  val activeTab: GuardianTab = GuardianTab.PANEL,
  val coordinatorState: CoordinatorState = CoordinatorState(),
  val elapsedSecondsLive: Long? = null,
  val retryCountdownSeconds: Long? = null,
  val hasNotificationPermission: Boolean = true,
  val targetSsidDraft: String = GuardianSettings.DEFAULT_TARGET_SSID,
  val settingsUsernameDraft: String = "",
  val settingsPasswordDraft: String = "",
  val credentialsEditingUnlocked: Boolean = false,
  val settingsFeedbackMessage: String? = null,
  val settingsFeedbackIsError: Boolean = false,
  val isSavingCredentials: Boolean = false,
  val targetSsidInput: String = GuardianSettings.DEFAULT_TARGET_SSID,
  val networkSnapshot: NetworkSnapshot = NetworkSnapshot(),
  val configuredStepReports: Map<AutomationStepId, AutomationStepReport> =
    defaultConfiguredStepReports(),
  val isRunningConfiguredFlow: Boolean = false,
  val runningConfiguredStep: AutomationStepId? = null,
  val manualSsidInput: String = GuardianSettings.DEFAULT_TARGET_SSID,
  val manualSsidComparison: SsidMatchResult = SsidMatchResult.UNKNOWN_CURRENT_SSID,
  val customDnsInput: String = "",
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
  val updateState: UpdateUiState = UpdateUiState(),
)

class NautaGuardianViewModel(
  application: Application,
) : AndroidViewModel(application) {

  private val isOwnedContainer = application !is NautaGuardianApplication
  private val container: NautaGuardianAppContainer =
    (application as? NautaGuardianApplication)?.container
      ?: NautaGuardianAppContainer(application)

  private val logger: DiagnosticLogger = container.logger
  private val coordinator: ConnectionCoordinator = container.coordinator
  private val settingsStore = container.settingsStore
  private val credentialStore = container.credentialStore
  private val networkInspector = container.networkInspector
  private val internetChecker = container.internetChecker
  private val nautaClient = container.nautaClient
  private val notifier: GuardianNotifier = container.notifier
  private val updateManager = container.updateManager

  private val stepCheckMutex = Mutex()

  private val internalState =
    MutableStateFlow(
      NautaGuardianUiState(
        hasNotificationPermission = notifier.hasNotificationPermission(),
        credentialsEditingUnlocked = !credentialStore.status.value.hasStoredCredentials,
        updateState = updateManager.state.value,
      ),
    )

  val uiState: StateFlow<NautaGuardianUiState> =
    combine(
      internalState,
      coordinator.state,
      networkInspector.snapshot,
      logger.entries,
      updateManager.state,
    ) { state, coordState, netSnap, logs, updateUiState ->
      val nowMono = SystemClock.elapsedRealtime()
      val elapsedLive = coordState.sessionSnapshot.computeElapsedSeconds(nowMono)
      val retrySec =
        coordState.nextRetryAtMonotonicMs?.let { target ->
          ((target - nowMono + 999L) / 1_000L).coerceAtLeast(0L)
        }
      val manualMatch = SsidUtils.compare(netSnap.ssidState, state.manualSsidInput)
      state.copy(
        coordinatorState = coordState,
        networkSnapshot = netSnap,
        targetSsidInput = coordState.settings.targetSsid,
        manualSsidComparison = manualMatch,
        elapsedSecondsLive = elapsedLive,
        retryCountdownSeconds = retrySec,
        logs = logs,
        updateState = updateUiState,
      )
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000L),
      initialValue = NautaGuardianUiState(updateState = updateManager.state.value),
    )

  init {
    viewModelScope.launch {
      var initializedSsidDraft = false
      coordinator.state.collectLatest { coord ->
        if (!initializedSsidDraft) {
          initializedSsidDraft = true
          internalState.update {
            it.copy(
              targetSsidDraft = coord.settings.targetSsid,
              manualSsidInput = coord.settings.targetSsid,
              portalUrlInput = coord.settings.portalEntryUrl,
              credentialsEditingUnlocked = !coord.credentialStatus.hasStoredCredentials,
            )
          }
        }
      }
    }

    viewModelScope.launch {
      while (isActive) {
        val currentCoord = coordinator.state.value
        val needsTick =
          currentCoord.sessionSnapshot.authenticatedSinceMonotonicMs != null ||
            currentCoord.nextRetryAtMonotonicMs != null
        if (needsTick) {
          val nowMono = SystemClock.elapsedRealtime()
          internalState.update { state ->
            state.copy(
              elapsedSecondsLive = currentCoord.sessionSnapshot.computeElapsedSeconds(nowMono),
              retryCountdownSeconds =
                currentCoord.nextRetryAtMonotonicMs?.let { target ->
                  ((target - nowMono + 999L) / 1_000L).coerceAtLeast(0L)
                },
            )
          }
        }
        delay(1_000L)
      }
    }
  }

  fun selectTab(tab: GuardianTab) {
    internalState.update { it.copy(activeTab = tab) }
  }

  fun startAutomation() {
    coordinator.startAutomation()
    val fgsStarted = GuardianMonitorService.start(getApplication())
    if (!fgsStarted) {
      logger.log(
        "MonitorService",
        LogSeverity.WARNING,
        "No se pudo iniciar el servicio en primer plano; la supervisión continúa mientras la app permanezca abierta.",
      )
    }
  }

  fun pauseAutomation() {
    coordinator.pauseAutomation()
  }

  fun stopAutomation() {
    coordinator.stopAutomation()
    GuardianMonitorService.stop(getApplication())
  }

  fun checkConnectivityNow() {
    coordinator.checkNow()
  }

  fun reconnectNow() {
    coordinator.reconnectNow()
  }

  fun updateTargetSsidDraft(value: String) {
    internalState.update { it.copy(targetSsidDraft = value, settingsFeedbackMessage = null) }
  }

  fun saveTargetSsid() {
    val clean = internalState.value.targetSsidDraft.trim()
    if (clean.isEmpty()) {
      internalState.update {
        it.copy(
          settingsFeedbackMessage = "El SSID objetivo no puede estar vacío.",
          settingsFeedbackIsError = true,
        )
      }
      return
    }
    viewModelScope.launch {
      settingsStore.updateTargetSsid(clean)
      internalState.update {
        it.copy(
          targetSsidDraft = clean,
          settingsFeedbackMessage = "SSID objetivo guardado: '$clean'.",
          settingsFeedbackIsError = false,
        )
      }
      logger.log("SettingsStore", LogSeverity.INFO, "SSID objetivo actualizado a '$clean'.")
    }
  }

  fun updateSettingsUsernameDraft(value: String) {
    internalState.update { it.copy(settingsUsernameDraft = value, settingsFeedbackMessage = null) }
  }

  fun updateSettingsPasswordDraft(value: String) {
    internalState.update { it.copy(settingsPasswordDraft = value, settingsFeedbackMessage = null) }
  }

  fun unlockCredentialEditing() {
    internalState.update {
      it.copy(
        credentialsEditingUnlocked = true,
        settingsUsernameDraft = "",
        settingsPasswordDraft = "",
        settingsFeedbackMessage = null,
      )
    }
  }

  fun cancelCredentialEditing() {
    val hasCreds = coordinator.state.value.credentialStatus.hasStoredCredentials
    internalState.update {
      it.copy(
        credentialsEditingUnlocked = !hasCreds,
        settingsUsernameDraft = "",
        settingsPasswordDraft = "",
      )
    }
  }

  fun saveEncryptedCredentials() {
    val current = internalState.value
    if (current.isSavingCredentials) return
    internalState.update { it.copy(isSavingCredentials = true, settingsFeedbackMessage = null) }
    viewModelScope.launch {
      when (
        val res =
          credentialStore.save(
            username = current.settingsUsernameDraft,
            password = current.settingsPasswordDraft,
          )
      ) {
        is CredentialSaveResult.Saved -> {
          internalState.update {
            it.copy(
              isSavingCredentials = false,
              settingsUsernameDraft = "",
              settingsPasswordDraft = "",
              credentialsEditingUnlocked = false,
              settingsFeedbackMessage = "Credenciales cifradas guardadas con Android Keystore.",
              settingsFeedbackIsError = false,
            )
          }
        }
        is CredentialSaveResult.ValidationError -> {
          internalState.update {
            it.copy(
              isSavingCredentials = false,
              settingsFeedbackMessage = res.reason,
              settingsFeedbackIsError = true,
            )
          }
        }
        is CredentialSaveResult.StorageError -> {
          internalState.update {
            it.copy(
              isSavingCredentials = false,
              settingsFeedbackMessage = res.reason,
              settingsFeedbackIsError = true,
            )
          }
        }
      }
    }
  }

  fun deleteEncryptedCredentials() {
    viewModelScope.launch {
      credentialStore.clear()
      internalState.update {
        it.copy(
          settingsUsernameDraft = "",
          settingsPasswordDraft = "",
          credentialsEditingUnlocked = true,
          settingsFeedbackMessage = "Credenciales eliminadas del dispositivo.",
          settingsFeedbackIsError = false,
        )
      }
    }
  }

  fun setAutoReconnectEnabled(enabled: Boolean) {
    viewModelScope.launch {
      settingsStore.updateAutoReconnect(enabled)
      logger.log(
        "SettingsStore",
        LogSeverity.INFO,
        "Reconexión automática ${if (enabled) "activada" else "desactivada"}.",
      )
    }
  }

  fun setCheckIntervalSeconds(seconds: Int) {
    val clamped = GuardianSettings.clampInterval(seconds)
    viewModelScope.launch {
      settingsStore.updateCheckIntervalSeconds(clamped)
      logger.log("SettingsStore", LogSeverity.INFO, "Intervalo de comprobación fijado en ${clamped}s.")
    }
  }

  fun setNotificationsEnabled(enabled: Boolean) {
    viewModelScope.launch {
      settingsStore.updateNotificationsEnabled(enabled)
      internalState.update {
        it.copy(hasNotificationPermission = notifier.hasNotificationPermission())
      }
      logger.log(
        "SettingsStore",
        LogSeverity.INFO,
        "Notificaciones ${if (enabled) "activadas" else "desactivadas"}.",
      )
    }
  }

  fun onLocationPermissionResult(granted: Boolean) {
    logger.log(
      "Permisos",
      if (granted) LogSeverity.SUCCESS else LogSeverity.WARNING,
      if (granted) "Permiso de ubicación concedido para verificación de SSID."
      else "Permiso de ubicación denegado; no se podrá verificar el SSID actual.",
    )
    networkInspector.refreshSnapshot(
      if (granted) "Permiso de ubicación concedido" else "Permiso de ubicación denegado",
    )
  }

  fun onNotificationPermissionResult(granted: Boolean) {
    internalState.update { it.copy(hasNotificationPermission = granted) }
    logger.log(
      "Permisos",
      if (granted) LogSeverity.SUCCESS else LogSeverity.WARNING,
      if (granted) "Permiso de notificaciones concedido."
      else "Permiso de notificaciones denegado; no se mostrarán alertas en barra de estado.",
    )
  }

  // --- Phase 1 manual inspection & portal diagnostics preserved ---

  fun refreshNetworkState() {
    networkInspector.refreshSnapshot("Verificación manual de estado de red")
    updateManager.refreshLocalStatus()
  }

  fun checkForUpdates() {
    updateManager.checkForUpdates()
  }

  fun downloadUpdate() {
    updateManager.downloadAndVerifyUpdate()
  }

  fun cancelUpdateDownload() {
    updateManager.cancelDownload()
  }

  fun requestUpdateInstall(onLaunchIntent: (Intent) -> Unit) {
    updateManager.requestInstall(onLaunchIntent)
  }

  fun createUnknownSourcesSettingsIntent(): Intent =
    updateManager.createUnknownSourcesSettingsIntent()

  fun createAccessibilitySettingsIntent(): Intent =
    updateManager.createAccessibilitySettingsIntent()

  fun onUnknownSourcesSettingsReturned() {
    updateManager.onUnknownSourcesSettingsReturned()
  }

  fun onInstallFlowReturned() {
    updateManager.onInstallFlowReturned()
  }

  fun onInstallLaunchFailed(reason: String) {
    updateManager.onInstallLaunchFailed(reason)
  }

  fun dismissUpdate() {
    updateManager.clearDownloadedUpdate()
  }

  // --- Avanzado: Pruebas manuales de pasos con Config + Control Manual ---

  fun runConfiguredAutomationStep(stepId: AutomationStepId) {
    viewModelScope.launch {
      stepCheckMutex.withLock {
        if (internalState.value.isRunningConfiguredFlow || internalState.value.runningConfiguredStep != null) {
          return@withLock
        }
        internalState.update { it.copy(runningConfiguredStep = stepId) }
        try {
          executeConfiguredStep(stepId)
        } finally {
          internalState.update { it.copy(runningConfiguredStep = null) }
        }
      }
    }
  }

  fun runAllConfiguredAutomationSteps() {
    viewModelScope.launch {
      stepCheckMutex.withLock {
        if (internalState.value.isRunningConfiguredFlow || internalState.value.runningConfiguredStep != null) {
          return@withLock
        }
        internalState.update {
          it.copy(
            isRunningConfiguredFlow = true,
            configuredStepReports = defaultConfiguredStepReports(),
          )
        }
        try {
          val ssidReport = executeConfiguredStep(AutomationStepId.CHECK_SSID)
          if (ssidReport.status != AutomationStepStatus.PASSED) {
            markRemainingStepsSkipped(
              afterStep = AutomationStepId.CHECK_SSID,
              reason = "Detenido: el SSID configurado no está verificado.",
            )
            return@withLock
          }

          val internetReport = executeConfiguredStep(AutomationStepId.PROBE_INTERNET)
          if (internetReport.status == AutomationStepStatus.FAILED) {
            markRemainingStepsSkipped(
              afterStep = AutomationStepId.PROBE_INTERNET,
              reason = "Detenido: no hay respuesta de red para continuar.",
            )
            return@withLock
          }

          if (internetReport.status == AutomationStepStatus.PASSED) {
            updateStepReport(
              AutomationStepId.INSPECT_PORTAL,
              AutomationStepStatus.SKIPPED,
              "Internet 204 ya disponible; sin redirección cautiva pendiente.",
            )
            updateStepReport(
              AutomationStepId.AUTHENTICATE_CONFIGURED,
              AutomationStepStatus.SKIPPED,
              "No requiere autenticación (acceso a Internet ya abierto).",
            )
            executeConfiguredStep(AutomationStepId.QUERY_SESSION)
            return@withLock
          }

          val portalReport = executeConfiguredStep(AutomationStepId.INSPECT_PORTAL)
          if (portalReport.status == AutomationStepStatus.FAILED) {
            markRemainingStepsSkipped(
              afterStep = AutomationStepId.INSPECT_PORTAL,
              reason = "Detenido: no se obtuvo formulario de login válido.",
            )
            return@withLock
          }

          if (portalReport.status == AutomationStepStatus.WARNING) {
            updateStepReport(
              AutomationStepId.AUTHENTICATE_CONFIGURED,
              AutomationStepStatus.SKIPPED,
              "El portal ya indica sesión activa.",
            )
            executeConfiguredStep(AutomationStepId.QUERY_SESSION)
            return@withLock
          }

          val authReport = executeConfiguredStep(AutomationStepId.AUTHENTICATE_CONFIGURED)
          if (authReport.status == AutomationStepStatus.PASSED ||
            authReport.status == AutomationStepStatus.WARNING
          ) {
            executeConfiguredStep(AutomationStepId.QUERY_SESSION)
          } else {
            updateStepReport(
              AutomationStepId.QUERY_SESSION,
              AutomationStepStatus.SKIPPED,
              "Omitido porque la autenticación no se completó.",
            )
          }
        } finally {
          internalState.update {
            it.copy(
              isRunningConfiguredFlow = false,
              runningConfiguredStep = null,
            )
          }
        }
      }
    }
  }

  private fun markRemainingStepsSkipped(afterStep: AutomationStepId, reason: String) {
    AutomationStepId.entries
      .filter { it.stepNumber > afterStep.stepNumber }
      .forEach { step ->
        updateStepReport(step, AutomationStepStatus.SKIPPED, reason)
      }
  }

  private fun updateStepReport(
    step: AutomationStepId,
    status: AutomationStepStatus,
    detail: String,
  ) {
    val now = System.currentTimeMillis()
    internalState.update { state ->
      val updated = state.configuredStepReports.toMutableMap()
      updated[step] =
        AutomationStepReport(
          step = step,
          status = status,
          detail = detail,
          updatedAtEpochMs = now,
        )
      state.copy(configuredStepReports = updated)
    }
  }

  private suspend fun executeConfiguredStep(stepId: AutomationStepId): AutomationStepReport {
    updateStepReport(stepId, AutomationStepStatus.RUNNING, "Ejecutando…")
    val coordSettings = coordinator.state.value.settings
    when (stepId) {
      AutomationStepId.CHECK_SSID -> {
        networkInspector.refreshSnapshot("Prueba manual paso 1: SSID configurado")
        val snap = networkInspector.snapshot.value
        val (status, detail) =
          when {
            !snap.isWifiConnected ->
              AutomationStepStatus.FAILED to "Wi-Fi desconectada (${snap.localLinkSummary})."
            snap.ssidMatch == SsidMatchResult.MATCH ->
              AutomationStepStatus.PASSED to
                "SSID '${snap.targetSsid}' verificado (${snap.localLinkSummary})."
            snap.ssidMatch == SsidMatchResult.UNKNOWN_CURRENT_SSID -> {
              val reason = (snap.ssidState as? SsidState.Unknown)?.reason ?: "desconocido"
              AutomationStepStatus.BLOCKED to
                "SSID sin verificar ($reason). Bloqueado por seguridad."
            }
            snap.ssidMatch == SsidMatchResult.NO_TARGET_CONFIGURED ->
              AutomationStepStatus.FAILED to "No hay SSID objetivo configurado en Config."
            else -> {
              val current = (snap.ssidState as? SsidState.Resolved)?.normalizedSsid ?: "<otra red>"
              AutomationStepStatus.BLOCKED to
                "Red '$current' no coincide con '${snap.targetSsid}'. Bloqueado."
            }
          }
        logger.log(
          "PasoConfig",
          if (status == AutomationStepStatus.PASSED) LogSeverity.SUCCESS else LogSeverity.WARNING,
          "Paso 1 (SSID): $detail",
        )
        updateStepReport(stepId, status, detail)
      }

      AutomationStepId.PROBE_INTERNET -> {
        val result = internetChecker.check(InternetCheckerConfig())
        val (status, detail) =
          when (result) {
            is InternetCheckResult.InternetAvailable ->
              AutomationStepStatus.PASSED to
                "Internet 204 confirmada (${result.confirmedEndpointCount}/${result.probes.size} sondas)."
            is InternetCheckResult.CaptivePortalDetected ->
              AutomationStepStatus.WARNING to
                "Portal cautivo detectado: ${result.evidence}${result.portalTarget?.let { " -> $it" } ?: ""}"
            is InternetCheckResult.NoInternet ->
              AutomationStepStatus.FAILED to "Sin salida a Internet: ${result.reason}"
            is InternetCheckResult.Inconclusive ->
              AutomationStepStatus.WARNING to "Sondeo inconcluso: ${result.reason}"
          }
        internalState.update { it.copy(internetResult = result) }
        updateStepReport(stepId, status, detail)
      }

      AutomationStepId.INSPECT_PORTAL -> {
        val result =
          nautaClient.inspectPortalWithCaptiveDiscovery(
            fallbackEntryUrl = coordSettings.portalEntryUrl,
          )
        internalState.update { it.copy(portalInspectionResult = result) }
        val (status, detail) =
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
        updateStepReport(stepId, status, detail)
      }

      AutomationStepId.AUTHENTICATE_CONFIGURED -> {
        networkInspector.refreshSnapshot("Prueba manual paso 4: verificar SSID antes de auth")
        val snap = networkInspector.snapshot.value
        if (!snap.isWifiConnected || snap.ssidMatch != SsidMatchResult.MATCH) {
          val reason =
            if (!snap.isWifiConnected) {
              "Wi-Fi desconectada."
            } else {
              "SSID no coincide o sin verificar (${snap.ssidMatch.name})."
            }
          val detail = "Bloqueado por guardia de seguridad: $reason"
          logger.log("PasoConfig", LogSeverity.WARNING, "Paso 4 bloqueado: $reason")
          updateStepReport(stepId, AutomationStepStatus.BLOCKED, detail)
          return internalState.value.configuredStepReports[stepId]!!
        }

        val creds = credentialStore.load()
        if (creds == null) {
          val detail = "No hay credenciales cifradas guardadas en Config."
          updateStepReport(stepId, AutomationStepStatus.BLOCKED, detail)
          return internalState.value.configuredStepReports[stepId]!!
        }

        var authRes =
          nautaClient.authenticate(
            username = creds.username,
            password = creds.password,
            internetCheckConfig = InternetCheckerConfig(),
          )
        if (authRes is NautaAuthResult.ProtocolNotVerified) {
          val insp =
            nautaClient.inspectPortalWithCaptiveDiscovery(
              fallbackEntryUrl = coordSettings.portalEntryUrl,
            )
          internalState.update { it.copy(portalInspectionResult = insp) }
          if (insp is PortalInspectionResult.Success &&
            insp.report.verificationStatus == ProtocolVerificationStatus.OBSERVED_FORM_READY
          ) {
            authRes =
              nautaClient.authenticate(
                username = creds.username,
                password = creds.password,
                internetCheckConfig = InternetCheckerConfig(),
              )
          }
        }

        val (status, detail) =
          when (authRes) {
            is NautaAuthResult.Authenticated ->
              if (authRes.verifiedInternet) {
                AutomationStepStatus.PASSED to
                  "Autenticado con credenciales guardadas y verificado por 204 (${authRes.redirectTarget ?: "OK"})."
              } else {
                AutomationStepStatus.WARNING to
                  "Portal respondió OK, pero Internet 204 aún no confirma."
              }
            is NautaAuthResult.SessionAlreadyActive ->
              if (authRes.verifiedInternet) {
                AutomationStepStatus.PASSED to "Sesión ya activa confirmada por portal y 204."
              } else {
                AutomationStepStatus.WARNING to "Portal indica sesión activa sin 204 confirmado."
              }
            is NautaAuthResult.InvalidCredentials ->
              AutomationStepStatus.FAILED to "Credenciales guardadas rechazadas: ${authRes.reason}"
            is NautaAuthResult.DuplicateOrBlocked ->
              AutomationStepStatus.BLOCKED to authRes.reason
            is NautaAuthResult.TlsError ->
              AutomationStepStatus.FAILED to "Error TLS estricto: ${authRes.reason}"
            is NautaAuthResult.NetworkError ->
              AutomationStepStatus.FAILED to "Error de red (${authRes.causeType}): ${authRes.message}"
            is NautaAuthResult.UnexpectedResponse ->
              AutomationStepStatus.FAILED to
                "HTTP ${authRes.httpStatus}: ${authRes.diagnosticSummary}"
            is NautaAuthResult.ProtocolNotVerified ->
              AutomationStepStatus.FAILED to authRes.message
          }

        internalState.update { state ->
          val updatedSnap =
            when (authRes) {
              is NautaAuthResult.Authenticated -> {
                val ds = authRes.dataSession
                val info = authRes.sessionInfo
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
                    sourceLabel = "Paso 4 (Config)",
                  )
                } else {
                  state.lastValidSessionSnapshot
                }
              }
              is NautaAuthResult.InvalidCredentials -> null
              else -> state.lastValidSessionSnapshot
            }
          state.copy(authResult = authRes, lastValidSessionSnapshot = updatedSnap)
        }
        updateStepReport(stepId, status, detail)
      }

      AutomationStepId.QUERY_SESSION -> {
        val result =
          nautaClient.querySessionStatus(
            internetCheckConfig = InternetCheckerConfig(),
            usernameForExperimentalQuery = null,
          )
        val (status, detail) =
          when (result) {
            is SessionQueryResult.TlsError ->
              AutomationStepStatus.FAILED to "Error TLS al consultar sesión: ${result.reason}"
            is SessionQueryResult.StatusEvaluated -> {
              val info = result.info
              val timeStr =
                when (val rt = info.remainingTime) {
                  is RemainingTimeResult.Confirmed ->
                    "${SessionTracker.formatDuration(rt.remainingSeconds)} (${rt.portalSource})"
                  is RemainingTimeResult.Unavailable -> "No disponible (${rt.reason})"
                }
              val st =
                when (info.state) {
                  NautaSessionState.ACTIVE_VERIFIED -> AutomationStepStatus.PASSED
                  NautaSessionState.INTERNET_AVAILABLE_SESSION_UNVERIFIED ->
                    AutomationStepStatus.WARNING
                  NautaSessionState.EXPIRED_VERIFIED -> AutomationStepStatus.FAILED
                  NautaSessionState.INCONCLUSIVE -> AutomationStepStatus.WARNING
                }
              st to "${info.state.name} • Tiempo restante: $timeStr"
            }
          }
        internalState.update { state ->
          val updatedSnap =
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
                      sourceLabel = "Paso 5 (Config)",
                    )
                  else -> state.lastValidSessionSnapshot
                }
              }
              is SessionQueryResult.TlsError -> state.lastValidSessionSnapshot
            }
          state.copy(sessionQueryResult = result, lastValidSessionSnapshot = updatedSnap)
        }
        updateStepReport(stepId, status, detail)
      }
    }
    return internalState.value.configuredStepReports[stepId]!!
  }

  fun updateManualSsidInput(value: String) {
    internalState.update { it.copy(manualSsidInput = value) }
  }

  fun verifyManualSsid() {
    val target = internalState.value.manualSsidInput.trim()
    networkInspector.refreshSnapshot("Verificación manual de SSID contra '$target'")
    val netSnap = networkInspector.snapshot.value
    val match = SsidUtils.compare(netSnap.ssidState, target)
    logger.log(
      "ManualSsid",
      if (match == SsidMatchResult.MATCH) LogSeverity.SUCCESS else LogSeverity.WARNING,
      "Verificación manual SSID objetivo='${target.ifEmpty { "(vacío)" }}': $match (actual=${netSnap.ssidState}).",
    )
  }

  fun updateCustomDnsInput(value: String) {
    internalState.update { it.copy(customDnsInput = value) }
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
    val current = internalState.value
    if (current.isCheckingInternet) return
    val endpoints = current.probeEndpoints
    val customDns = current.customDnsInput.trim().takeIf { it.isNotEmpty() }
    internalState.update { it.copy(isCheckingInternet = true) }
    viewModelScope.launch {
      val result =
        internetChecker.check(
          InternetCheckerConfig(
            endpoints = endpoints,
            customDnsServer = customDns,
          ),
        )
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
    logger.log("NautaClient", LogSeverity.INFO, "Credenciales temporales de prueba limpiadas.")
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
    val coord = s.coordinatorState
    val sb = StringBuilder()
    sb.appendLine("=== NAUTA GUARDIAN — INFORME FASE 2 (SANITIZADO) ===")
    sb.appendLine("Estado coordinador: ${coord.connectionState.name} (automatización=${coord.automationStatus.name})")
    sb.appendLine("SSID objetivo: ${coord.settings.targetSsid}")
    sb.appendLine("SSID actual: ${s.networkSnapshot.ssidState}")
    sb.appendLine("Coincidencia SSID: ${s.networkSnapshot.ssidMatch}")
    sb.appendLine("Reconexión automática: ${coord.settings.autoReconnectEnabled} • Intervalo: ${coord.settings.checkIntervalSeconds}s")
    sb.appendLine("Credenciales almacenadas: ${coord.credentialStatus.hasStoredCredentials} (${coord.credentialStatus.storageMechanism})")
    sb.appendLine(
      "Tiempo transcurrido: ${s.elapsedSecondsLive?.let { SessionTracker.formatDuration(it) } ?: "Sin sesión activa"}",
    )
    sb.appendLine(
      "Tiempo restante: ${
        when (val rt = coord.sessionSnapshot.remainingTime) {
          is RemainingTimeResult.Confirmed -> "${SessionTracker.formatDuration(rt.remainingSeconds)} (${rt.portalSource})"
          is RemainingTimeResult.Unavailable -> "No disponible"
        }
      }",
    )
    sb.appendLine("Enlace local: ${s.networkSnapshot.localLinkSummary}")
    sb.appendLine("Validación sistema: ${s.networkSnapshot.isSystemValidated}")
    sb.appendLine(
      "DNS Privado sistema: ${if (s.networkSnapshot.isPrivateDnsActive) "Activo (${s.networkSnapshot.privateDnsServerName ?: "Automático"})" else "Inactivo"}",
    )
    coord.recoverableErrorReason?.let { err ->
      sb.appendLine("Error recuperable actual: $err")
    }
    s.lastValidSessionSnapshot?.let { snap ->
      val snapTime =
        when (val rt = snap.remainingTime) {
          is RemainingTimeResult.Confirmed -> "${rt.remainingSeconds}s (${rt.portalSource})"
          is RemainingTimeResult.Unavailable -> "UNAVAILABLE (${rt.reason})"
        }
      sb.appendLine(
        "Último snapshot válido (${snap.sourceLabel}): state=${snap.state.name}, tiempo=$snapTime, cookies=${snap.dataSession.observedCookieNames.joinToString()}, campos=${snap.dataSession.sanitizedFieldSummary()}",
      )
    }
    sb.appendLine("--- Bitácora reciente ---")
    s.logs.takeLast(35).forEach { entry ->
      sb.appendLine("[${entry.formattedTime}] [${entry.severity}] ${entry.tag}: ${entry.message}")
    }
    return sb.toString()
  }

  override fun onCleared() {
    super.onCleared()
    if (isOwnedContainer) {
      networkInspector.stopMonitoring()
      nautaClient.close()
      internetChecker.close()
      container.releaseRepository.close()
      container.apkDownloader.close()
    }
  }
}
