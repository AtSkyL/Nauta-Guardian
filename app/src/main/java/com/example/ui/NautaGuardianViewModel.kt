package com.example.ui

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.NautaGuardianAppContainer
import com.example.NautaGuardianApplication
import com.example.android.network.NetworkSnapshot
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
  val targetSsidDraft: String = GuardianSettings.DEFAULT_TARGET_SSID,
  val settingsUsernameDraft: String = "",
  val settingsPasswordDraft: String = "",
  val credentialsEditingUnlocked: Boolean = false,
  val settingsFeedbackMessage: String? = null,
  val settingsFeedbackIsError: Boolean = false,
  val isSavingCredentials: Boolean = false,
  val targetSsidInput: String = GuardianSettings.DEFAULT_TARGET_SSID,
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
      state.copy(
        coordinatorState = coordState,
        networkSnapshot = netSnap,
        targetSsidInput = coordState.settings.targetSsid,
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
    viewModelScope.launch {
      settingsStore.updatePortalEntryUrl(value)
    }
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
