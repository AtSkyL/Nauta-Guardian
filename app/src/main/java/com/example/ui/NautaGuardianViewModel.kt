package com.example.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.BuildConfig
import com.example.NautaGuardianAppContainer
import com.example.NautaGuardianApplication
import com.example.android.network.NetworkSnapshot
import com.example.android.network.SsidLocationBlockReason
import com.example.android.network.SsidMatchResult
import com.example.android.network.SsidState
import com.example.android.network.SsidUtils
import com.example.android.notifications.GuardianNotifier
import com.example.android.service.GuardianMonitorService
import com.example.core.connectivity.InternetCheckResult
import com.example.core.connectivity.InternetCheckerConfig
import com.example.core.connectivity.ProbeEndpoint
import com.example.core.coordinator.AutomationStatus
import com.example.core.coordinator.AutomationStepId
import com.example.core.coordinator.AutomationStepReport
import com.example.core.coordinator.AutomationStepStatus
import com.example.core.coordinator.ConnectionCoordinator
import com.example.core.coordinator.CoordinatorAlert
import com.example.core.coordinator.CoordinatorAlertType
import com.example.core.coordinator.CoordinatorState
import com.example.core.coordinator.GuardianConnectionState
import com.example.core.coordinator.LocationSsidAlertEvent
import com.example.core.coordinator.defaultAutomationStepReports
import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import com.example.core.logging.SanitizedLogEntry
import com.example.core.nauta.DataSession
import com.example.core.nauta.NautaAuthResult
import com.example.core.nauta.NautaClientConfig
import com.example.core.nauta.NautaLogoutResult
import com.example.core.nauta.NautaSessionState
import com.example.core.nauta.PortalInspectionResult
import com.example.core.nauta.RemainingTimeResult
import com.example.core.nauta.SessionQueryResult
import com.example.core.nauta.SessionTracker
import com.example.core.security.CredentialSaveResult
import com.example.core.storage.GuardianSettings
import com.example.core.update.UpdateStatus
import com.example.core.update.UpdateUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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

data class NautaGuardianUiState(
  val activeTab: GuardianTab = GuardianTab.PANEL,
  val coordinatorState: CoordinatorState = CoordinatorState(),
  val elapsedSecondsLive: Long? = null,
  val retryCountdownSeconds: Long? = null,
  val hasNotificationPermission: Boolean = true,
  val isIgnoringBatteryOptimizations: Boolean = false,
  val targetSsidDraft: String = GuardianSettings.DEFAULT_TARGET_SSID,
  val portalEntryUrlDraft: String = NautaClientConfig.DEFAULT_PORTAL_URL,
  val settingsUsernameDraft: String = "",
  val settingsPasswordDraft: String = "",
  val credentialsEditingUnlocked: Boolean = false,
  val settingsFeedbackMessage: String? = null,
  val settingsFeedbackIsError: Boolean = false,
  val isSavingCredentials: Boolean = false,
  val targetSsidInput: String = GuardianSettings.DEFAULT_TARGET_SSID,
  val networkSnapshot: NetworkSnapshot = NetworkSnapshot(),
  val configuredStepReports: Map<AutomationStepId, AutomationStepReport> =
    defaultAutomationStepReports(),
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

  private val manualLocationAlerts = MutableSharedFlow<LocationSsidAlertEvent>(extraBufferCapacity = 4)
  val locationAlertEvents: Flow<LocationSsidAlertEvent> =
    merge(coordinator.locationAlertEvents, manualLocationAlerts)

  private val internalState =
    MutableStateFlow(
      NautaGuardianUiState(
        hasNotificationPermission = notifier.hasNotificationPermission(),
        isIgnoringBatteryOptimizations = checkIgnoringBatteryOptimizations(application),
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
      val preservedLastValid =
        coordState.sessionSnapshot.lastValidSnapshot?.let { summary ->
          LastValidSessionSnapshot(
            state = summary.state,
            remainingTime = summary.remainingTime,
            dataSession = summary.dataSession,
            capturedAtEpochMs = summary.capturedAtEpochMs,
            sourceLabel = summary.sourceLabel,
          )
        }
      state.copy(
        coordinatorState = coordState,
        networkSnapshot = netSnap,
        targetSsidInput = coordState.settings.targetSsid,
        manualSsidComparison = manualMatch,
        elapsedSecondsLive = elapsedLive,
        retryCountdownSeconds = retrySec,
        configuredStepReports = coordState.stepReports,
        isRunningConfiguredFlow = coordState.isRunningStepFlow,
        runningConfiguredStep = coordState.runningStep,
        internetResult = coordState.lastInternetResult,
        portalInspectionResult = coordState.lastPortalInspectionResult,
        authResult = coordState.lastAuthResult,
        sessionQueryResult = coordState.lastSessionQueryResult,
        lastValidSessionSnapshot = preservedLastValid,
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
              portalEntryUrlDraft = coord.settings.portalEntryUrl,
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
      val msg = "El SSID objetivo no puede estar vacío."
      internalState.update {
        it.copy(
          settingsFeedbackMessage = msg,
          settingsFeedbackIsError = true,
        )
      }
      logger.log("SettingsStore", LogSeverity.WARNING, "Validación fallida de SSID objetivo: $msg")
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

  fun updatePortalEntryUrlDraft(value: String) {
    internalState.update { it.copy(portalEntryUrlDraft = value, settingsFeedbackMessage = null) }
  }

  fun resetPortalEntryUrlToDefault() {
    internalState.update {
      it.copy(
        portalEntryUrlDraft = NautaClientConfig.DEFAULT_PORTAL_URL,
        settingsFeedbackMessage = null,
      )
    }
    logger.log(
      "SettingsStore",
      LogSeverity.INFO,
      "Borrador de URL del portal restablecido a '${NautaClientConfig.DEFAULT_PORTAL_URL}'.",
    )
  }

  fun savePortalEntryUrl() {
    val clean = internalState.value.portalEntryUrlDraft.trim().trimEnd('/')
    val uri = runCatching { java.net.URI(clean) }.getOrNull()
    if (clean.isEmpty() ||
      uri == null ||
      !uri.scheme.equals("https", ignoreCase = true) ||
      uri.host.isNullOrBlank()
    ) {
      val msg = "La URL del portal debe ser HTTPS válida (ej. ${NautaClientConfig.DEFAULT_PORTAL_URL})."
      internalState.update {
        it.copy(
          settingsFeedbackMessage = msg,
          settingsFeedbackIsError = true,
        )
      }
      logger.log(
        "SettingsStore",
        LogSeverity.WARNING,
        "Validación fallida de URL del portal ('$clean'): debe ser HTTPS válida.",
      )
      return
    }
    viewModelScope.launch {
      settingsStore.updatePortalEntryUrl(clean)
      internalState.update {
        it.copy(
          portalEntryUrlDraft = clean,
          portalUrlInput = clean,
          settingsFeedbackMessage = "URL del portal guardada: $clean",
          settingsFeedbackIsError = false,
        )
      }
      logger.log("SettingsStore", LogSeverity.INFO, "URL del portal actualizada a '$clean'.")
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
    val previousBatteryExemption = internalState.value.isIgnoringBatteryOptimizations
    val currentBatteryExemption = checkIgnoringBatteryOptimizations(getApplication())
    if (previousBatteryExemption != currentBatteryExemption) {
      logger.log(
        "Battery",
        if (currentBatteryExemption) LogSeverity.SUCCESS else LogSeverity.WARNING,
        if (currentBatteryExemption) {
          "Optimización de batería desactivada (exención Doze activa para la app)."
        } else {
          "Optimización de batería activa (Doze puede restringir comprobaciones en segundo plano)."
        },
      )
    }
    internalState.update {
      it.copy(
        hasNotificationPermission = notifier.hasNotificationPermission(),
        isIgnoringBatteryOptimizations = currentBatteryExemption,
      )
    }
  }

  fun logSystemActionEvent(tag: String, severity: LogSeverity, message: String) {
    logger.log(tag, severity, message)
  }

  fun logoutSession() {
    val manualUser = internalState.value.usernameInput.trim().takeIf { it.isNotEmpty() }
    logger.log(
      "NautaClient",
      LogSeverity.INFO,
      "Usuario solicitó cierre de sesión manual (usuario manual presente=${manualUser != null}).",
    )
    viewModelScope.launch {
      coordinator.logoutSession(usernameOverride = manualUser)
    }
  }

  private fun checkIgnoringBatteryOptimizations(app: Application): Boolean =
    runCatching {
      val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
      pm?.isIgnoringBatteryOptimizations(app.packageName) == true
    }.getOrDefault(false)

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

  // --- Avanzado: Pruebas manuales de pasos con Config + Control Manual sincronizados ---

  fun runConfiguredAutomationStep(stepId: AutomationStepId) {
    viewModelScope.launch {
      coordinator.runConfiguredStep(stepId)
    }
  }

  fun runAllConfiguredAutomationSteps() {
    viewModelScope.launch {
      coordinator.runAllConfiguredSteps()
    }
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
    if (netSnap.isWifiConnected && match == SsidMatchResult.UNKNOWN_CURRENT_SSID) {
      val reason =
        when {
          !netSnap.hasLocationPermission -> SsidLocationBlockReason.PERMISSION_DENIED
          !netSnap.isLocationServiceEnabled -> SsidLocationBlockReason.LOCATION_SERVICES_DISABLED
          else -> SsidLocationBlockReason.NONE
        }
      if (reason != SsidLocationBlockReason.NONE) {
        val msg =
          when (reason) {
            SsidLocationBlockReason.PERMISSION_DENIED ->
              "No se puede verificar el SSID porque falta el permiso de ubicación precisa en Android."
            SsidLocationBlockReason.LOCATION_SERVICES_DISABLED ->
              "No se puede verificar el SSID porque los Servicios de ubicación (GPS) están desactivados."
            SsidLocationBlockReason.NONE -> ""
          }
        manualLocationAlerts.tryEmit(
          LocationSsidAlertEvent(
            reason = reason,
            targetSsid = target.ifEmpty { netSnap.targetSsid },
            message = msg,
          ),
        )
        if (coordinator.state.value.settings.notificationsEnabled) {
          notifier.postAlert(
            CoordinatorAlert(
              type = CoordinatorAlertType.SSID_LOCATION_REQUIRED,
              title = "No se puede verificar el SSID",
              message = msg,
              timestampEpochMs = System.currentTimeMillis(),
              locationBlockReason = reason,
            ),
          )
        }
      }
    }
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
      try {
        coordinator.runManualInternetCheck(
          InternetCheckerConfig(
            endpoints = endpoints,
            customDnsServer = customDns,
          ),
        )
      } finally {
        internalState.update { it.copy(isCheckingInternet = false) }
      }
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
      try {
        coordinator.runManualPortalInspection(entryUrl = url, viaCaptiveRedirect = false)
      } finally {
        internalState.update { it.copy(isInspectingPortal = false) }
      }
    }
  }

  fun inspectPortalViaCaptiveRedirect() {
    if (internalState.value.isInspectingPortal) return
    val fallbackUrl = internalState.value.portalUrlInput.trim().ifEmpty { NautaClientConfig.DEFAULT_PORTAL_URL }
    internalState.update { it.copy(isInspectingPortal = true) }
    viewModelScope.launch {
      try {
        coordinator.runManualPortalInspection(entryUrl = fallbackUrl, viaCaptiveRedirect = true)
      } finally {
        internalState.update { it.copy(isInspectingPortal = false) }
      }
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
      try {
        coordinator.runManualAuthTest(
          username = current.usernameInput.trim(),
          password = current.passwordInput,
          internetCheckConfig = InternetCheckerConfig(endpoints = current.probeEndpoints),
        )
      } finally {
        internalState.update { it.copy(isAuthenticating = false) }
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
      try {
        coordinator.runManualSessionQuery(
          internetCheckConfig = InternetCheckerConfig(endpoints = current.probeEndpoints),
          queryEndpointOverride = current.queryEndpointInput.trim().takeIf { it.isNotEmpty() },
          usernameForExperimentalQuery = current.usernameInput.trim().takeIf { it.isNotEmpty() },
        )
      } finally {
        internalState.update { it.copy(isQueryingSession = false) }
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
    sb.appendLine("Versión app: ${BuildConfig.VERSION_NAME} (versionCode=${BuildConfig.VERSION_CODE})")
    sb.appendLine("Repositorio updates: ${BuildConfig.GITHUB_REPOSITORY}")
    sb.appendLine("Estado actualización: ${describeUpdateStatus(s.updateState.status)}")
    sb.appendLine("Estado coordinador: ${coord.connectionState.name} (automatización=${coord.automationStatus.name})")
    sb.appendLine("SSID objetivo: ${coord.settings.targetSsid}")
    sb.appendLine("SSID actual: ${s.networkSnapshot.ssidState}")
    sb.appendLine("Coincidencia SSID: ${s.networkSnapshot.ssidMatch}")
    sb.appendLine("URL portal configurada: ${coord.settings.portalEntryUrl}")
    sb.appendLine(
      "Optimización de batería (Doze): ${if (s.isIgnoringBatteryOptimizations) "Sin restricciones (exenta)" else "Activa (puede limitar segundo plano)"}",
    )
    sb.appendLine("Reconexión automática: ${coord.settings.autoReconnectEnabled} • Intervalo: ${coord.settings.checkIntervalSeconds}s")
    sb.appendLine("Notificaciones habilitadas: ${coord.settings.notificationsEnabled} (permiso=${s.hasNotificationPermission})")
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
    coord.lastLogoutResult?.let { logoutRes ->
      val logoutText =
        when (logoutRes) {
          is NautaLogoutResult.LoggedOut -> "OK HTTP ${logoutRes.httpStatus} en ${logoutRes.endpointUsed} (${logoutRes.note})"
          is NautaLogoutResult.Unavailable -> "No completado: ${logoutRes.reason}"
          is NautaLogoutResult.TlsError -> "Error TLS: ${logoutRes.reason}"
          is NautaLogoutResult.NetworkError -> "Error de red (${logoutRes.causeType}): ${logoutRes.message}"
        }
      sb.appendLine("Último cierre de sesión manual: $logoutText")
    }
    sb.appendLine("Enlace local: ${s.networkSnapshot.localLinkSummary}")
    sb.appendLine("Validación sistema: ${s.networkSnapshot.isSystemValidated}")
    sb.appendLine(
      "DNS Privado sistema: ${if (s.networkSnapshot.isPrivateDnsActive) "Activo (${s.networkSnapshot.privateDnsServerName ?: "Automático"})" else "Inactivo"}",
    )
    coord.recoverableErrorReason?.let { err ->
      sb.appendLine("Error recuperable actual: $err")
    }
    sb.appendLine("--- Pasos de automatización ---")
    AutomationStepId.entries.forEach { stepId ->
      val rep = s.configuredStepReports[stepId]
      sb.appendLine("  ${stepId.label}: [${rep?.status?.name ?: "PENDING"}] ${rep?.detail ?: "Sin ejecutar"}")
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
    sb.appendLine("--- Bitácora reciente (hasta 80 eventos) ---")
    s.logs.takeLast(80).forEach { entry ->
      sb.appendLine("[${entry.formattedTime}] [${entry.severity}] ${entry.tag}: ${entry.message}")
    }
    return sb.toString()
  }

  private fun describeUpdateStatus(status: UpdateStatus): String =
    when (status) {
      UpdateStatus.Idle -> "Idle"
      UpdateStatus.Checking -> "Checking"
      is UpdateStatus.UpToDate ->
        "UpToDate (instalada=${status.installedVersionName}/${status.installedVersionCode}, última=${status.latestVersionName ?: "n/a"})"
      is UpdateStatus.UpdateAvailable ->
        "UpdateAvailable (${status.info.versionName}/${status.info.versionCode})"
      is UpdateStatus.Downloading ->
        "Downloading (${status.info.versionName}, ${status.progress.bytesDownloaded}/${status.progress.totalBytes ?: "?"} bytes)"
      is UpdateStatus.Verifying ->
        "Verifying (${status.info.versionName})"
      is UpdateStatus.PermissionRequired ->
        "PermissionRequired (${status.info.versionName}, apk=${status.verifiedApkPath})"
      is UpdateStatus.ReadyToInstall ->
        "ReadyToInstall (${status.info.versionName}, apk=${status.verifiedApkPath})"
      is UpdateStatus.InstallCancelled ->
        "InstallCancelled (${status.info.versionName})"
      is UpdateStatus.Error ->
        "Error: ${status.message}"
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
