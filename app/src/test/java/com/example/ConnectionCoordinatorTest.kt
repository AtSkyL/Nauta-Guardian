package com.example

import com.example.android.network.NetworkSnapshot
import com.example.android.network.SsidLocationBlockReason
import com.example.android.network.SsidMatchResult
import com.example.android.network.SsidState
import com.example.android.network.WifiMonitor
import com.example.android.network.WifiNetworkContext
import com.example.core.connectivity.ConnectivityChecker
import com.example.core.connectivity.InternetCheckResult
import com.example.core.connectivity.InternetCheckerConfig
import com.example.core.connectivity.ProbeCategory
import com.example.core.connectivity.ProbeEndpoint
import com.example.core.connectivity.ProbeResult
import com.example.core.coordinator.AutomationStatus
import com.example.core.coordinator.AutomationStepId
import com.example.core.coordinator.AutomationStepStatus
import com.example.core.coordinator.ConnectionCoordinator
import com.example.core.coordinator.CoordinatorAlert
import com.example.core.coordinator.CoordinatorAlertType
import com.example.core.coordinator.GuardianConnectionState
import com.example.core.coordinator.LocationSsidAlertEvent
import com.example.core.coordinator.NautaPortalGateway
import com.example.core.coordinator.RetryPolicy
import com.example.core.logging.InMemoryDiagnosticLogger
import com.example.core.nauta.DataSession
import com.example.core.nauta.NautaAuthResult
import com.example.core.nauta.NautaLogoutResult
import com.example.core.nauta.NautaSessionInfo
import com.example.core.nauta.NautaSessionState
import com.example.core.nauta.PortalInspectionReport
import com.example.core.nauta.PortalInspectionResult
import com.example.core.nauta.ProtocolVerificationCondition
import com.example.core.nauta.ProtocolVerificationStatus
import com.example.core.nauta.RemainingTimeResult
import com.example.core.nauta.SessionQueryResult
import com.example.core.nauta.SessionTracker
import com.example.core.nauta.TlsObservation
import com.example.core.security.CredentialSaveResult
import com.example.core.security.CredentialStatus
import com.example.core.security.CredentialStore
import com.example.core.security.StoredCredentials
import com.example.core.storage.GuardianSettings
import com.example.core.storage.SettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionCoordinatorTest {

  private class FakeWifiMonitor(initial: NetworkSnapshot) : WifiMonitor {
    private val _snapshot = MutableStateFlow(initial)
    override val snapshot: StateFlow<NetworkSnapshot> = _snapshot.asStateFlow()

    override fun currentWifiNetworkContext(): WifiNetworkContext =
      WifiNetworkContext(network = null, generation = 1L, isWifiConnected = _snapshot.value.isWifiConnected)

    override fun setTargetSsid(newTarget: String) {
      _snapshot.value = _snapshot.value.copy(targetSsid = newTarget)
    }

    override fun startMonitoring() = Unit

    override fun stopMonitoring() = Unit

    override fun refreshSnapshot(eventNote: String) = Unit

    fun emit(snapshot: NetworkSnapshot) {
      _snapshot.value = snapshot
    }
  }

  private class FakeSettingsStore(
    initial: GuardianSettings = GuardianSettings(),
  ) : SettingsStore {
    private val flow = MutableStateFlow(initial)
    override val settings: Flow<GuardianSettings> = flow

    override suspend fun updateTargetSsid(ssid: String) {
      flow.value = flow.value.copy(targetSsid = ssid.trim())
    }

    override suspend fun updateAutoReconnect(enabled: Boolean) {
      flow.value = flow.value.copy(autoReconnectEnabled = enabled)
    }

    override suspend fun updateCheckIntervalSeconds(seconds: Int) {
      flow.value = flow.value.copy(checkIntervalSeconds = GuardianSettings.clampInterval(seconds))
    }

    override suspend fun updateNotificationsEnabled(enabled: Boolean) {
      flow.value = flow.value.copy(notificationsEnabled = enabled)
    }

    override suspend fun updatePortalEntryUrl(url: String) {
      flow.value = flow.value.copy(portalEntryUrl = url)
    }
  }

  private class FakeCredentialStore(
    private var creds: StoredCredentials? = StoredCredentials("user@nauta.com.cu", "pass123"),
  ) : CredentialStore {
    private val _status =
      MutableStateFlow(
        CredentialStatus(hasStoredCredentials = creds != null, maskedUsername = creds?.let { "us***" }),
      )
    override val status: StateFlow<CredentialStatus> = _status.asStateFlow()

    override suspend fun refreshStatus() {
      _status.value =
        CredentialStatus(hasStoredCredentials = creds != null, maskedUsername = creds?.let { "us***" })
    }

    override suspend fun save(username: String, password: String): CredentialSaveResult {
      creds = StoredCredentials(username, password)
      refreshStatus()
      return CredentialSaveResult.Saved
    }

    override suspend fun load(): StoredCredentials? = creds

    override suspend fun clear() {
      creds = null
      refreshStatus()
    }
  }

  private inner class FakePortalGateway : NautaPortalGateway {
    var inspectCallCount = 0
    var authCallCount = 0
    var inspectResult: PortalInspectionResult =
      PortalInspectionResult.Success(
        PortalInspectionReport(
          entryUrl = "https://secure.etecsa.net:8443",
          finalUrlWithoutQuery = "https://secure.etecsa.net:8443",
          finalHttpStatus = 200,
          redirectChain = emptyList(),
          tlsObservation = TlsObservation(true, true, true, "OK"),
          cookieNamesOnly = listOf("JSESSIONID"),
          forms = emptyList(),
          detectedHints = emptyList(),
          verificationStatus = ProtocolVerificationStatus.OBSERVED_FORM_READY,
          missingEvidenceNote = null,
          inspectedAtEpochMs = 1L,
        ),
      )
    var authDeferred: CompletableDeferred<Unit>? = null
    var authResult: NautaAuthResult =
      NautaAuthResult.Authenticated(
        verifiedInternet = true,
        postAuthCheck = internetAvailableResult(),
        sessionInfo =
          NautaSessionInfo(
            state = NautaSessionState.ACTIVE_VERIFIED,
            connectivityOutcome = com.example.core.nauta.ConnectivityOutcome.HTTP_204_VERIFIED,
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            remainingTime = RemainingTimeResult.Confirmed(3600L, "Portal"),
            autoReauthDecision = com.example.core.nauta.AutoReauthDecision.BLOCKED_ACTIVE_VERIFIED,
            note = "OK",
          ),
        dataSession =
          DataSession(
            portalEntryUrl = "https://secure.etecsa.net:8443",
            loginActionUrl = "https://secure.etecsa.net:8443//LoginServlet",
            capturedAtEpochMs = 1L,
          ),
        redirectTarget = "https://secure.etecsa.net:8443/web/online.do",
      )

    var queryResult: SessionQueryResult =
      SessionQueryResult.StatusEvaluated(
        info =
          NautaSessionInfo(
            state = NautaSessionState.INTERNET_AVAILABLE_SESSION_UNVERIFIED,
            connectivityOutcome = com.example.core.nauta.ConnectivityOutcome.HTTP_204_VERIFIED,
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            remainingTime = RemainingTimeResult.Unavailable("No disponible"),
            autoReauthDecision =
              com.example.core.nauta.AutoReauthDecision.BLOCKED_INTERNET_AVAILABLE_WAIT,
            note = "Sin confirmar",
          ),
        dataSessionSummary = null,
      )

    override suspend fun inspectPortal(entryUrl: String): PortalInspectionResult {
      inspectCallCount++
      return inspectResult
    }

    override suspend fun inspectPortalWithCaptiveDiscovery(
      fallbackEntryUrl: String,
    ): PortalInspectionResult {
      inspectCallCount++
      return inspectResult
    }

    override suspend fun authenticate(
      username: String,
      password: String,
      internetCheckConfig: InternetCheckerConfig,
    ): NautaAuthResult {
      authCallCount++
      authDeferred?.await()
      return authResult
    }

    override suspend fun querySessionStatus(
      internetCheckConfig: InternetCheckerConfig,
      queryEndpointOverride: String?,
      usernameForExperimentalQuery: String?,
    ): SessionQueryResult {
      return queryResult
    }

    var logoutCallCount = 0
    var logoutResult: NautaLogoutResult =
      NautaLogoutResult.LoggedOut(
        endpointUsed = "https://secure.etecsa.net:8443/LogoutServlet",
        httpStatus = 200,
        note = "HTTP 200",
      )

    override suspend fun logout(usernameForLogout: String?): NautaLogoutResult {
      logoutCallCount++
      return logoutResult
    }

    override fun hasCapturedSessionCandidate(): Boolean = false
  }

  private fun matchingWifiSnapshot(ssid: String = "WIFI_ETECSA") =
    NetworkSnapshot(
      isWifiConnected = true,
      targetSsid = ssid,
      ssidState = SsidState.Resolved("\"$ssid\"", ssid),
      ssidMatch = SsidMatchResult.MATCH,
    )

  @Test
  fun `never authenticates on wrong SSID or unknown SSID`() = runTest {
    var monoNow = 10_000L
    val logger = InMemoryDiagnosticLogger()
    val wifi =
      FakeWifiMonitor(
        NetworkSnapshot(
          isWifiConnected = true,
          targetSsid = "WIFI_ETECSA",
          ssidState = SsidState.Resolved("\"MI_CASA_WIFI\"", "MI_CASA_WIFI"),
          ssidMatch = SsidMatchResult.MISMATCH,
        ),
      )
    val gateway = FakePortalGateway()
    val checker = ConnectivityChecker({ captiveResult() }, logger)
    val coordinator =
      ConnectionCoordinator(
        wifiMonitor = wifi,
        connectivityChecker = checker,
        portalGateway = gateway,
        settingsStore = FakeSettingsStore(),
        credentialStore = FakeCredentialStore(),
        sessionTracker = SessionTracker({ monoNow }, { 1000L }),
        logger = logger,
        scope = backgroundScope,
        monotonicClockMs = { monoNow },
      )
    coordinator.startObserving()
    advanceUntilIdle()

    coordinator.evaluateOnce(allowAutoAuth = true)
    assertEquals(GuardianConnectionState.WRONG_SSID, coordinator.state.value.connectionState)
    assertEquals(0, gateway.inspectCallCount)
    assertEquals(0, gateway.authCallCount)

    // Unknown SSID due to missing location permission
    wifi.emit(
      NetworkSnapshot(
        isWifiConnected = true,
        targetSsid = "WIFI_ETECSA",
        ssidState = SsidState.Unknown("Permiso requerido"),
        ssidMatch = SsidMatchResult.UNKNOWN_CURRENT_SSID,
      ),
    )
    testScheduler.runCurrent()
    advanceUntilIdle()
    coordinator.evaluateOnce(allowAutoAuth = true)
    assertEquals(GuardianConnectionState.WRONG_SSID, coordinator.state.value.connectionState)
    assertEquals(0, gateway.authCallCount)

    // Once SSID is resolved and matches (even with automation STOPPED), WRONG_SSID must clear without auto-auth
    wifi.emit(matchingWifiSnapshot("WIFI_ETECSA"))
    testScheduler.runCurrent()
    advanceUntilIdle()
    assertEquals(GuardianConnectionState.CAPTIVE_PORTAL_DETECTED, coordinator.state.value.connectionState)
    assertEquals(0, gateway.authCallCount)
  }

  @Test
  fun `tolerates single transient failure when already connected and drops on second`() = runTest {
    var monoNow = 1_000L
    var nextCheckResult: InternetCheckResult = internetAvailableResult()
    val logger = InMemoryDiagnosticLogger()
    val wifi = FakeWifiMonitor(matchingWifiSnapshot())
    val gateway = FakePortalGateway()
    val checker = ConnectivityChecker({ nextCheckResult }, logger, consecutiveFailuresToDeclareDrop = 2)
    val coordinator =
      ConnectionCoordinator(
        wifiMonitor = wifi,
        connectivityChecker = checker,
        portalGateway = gateway,
        settingsStore = FakeSettingsStore(),
        credentialStore = FakeCredentialStore(),
        sessionTracker = SessionTracker({ monoNow }, { 1000L }),
        logger = logger,
        scope = backgroundScope,
        monotonicClockMs = { monoNow },
      )
    coordinator.startObserving()
    advanceUntilIdle()

    // First cycle verifies Internet -> CONNECTED
    coordinator.evaluateOnce(allowAutoAuth = true)
    assertEquals(GuardianConnectionState.CONNECTED, coordinator.state.value.connectionState)

    // 1st network failure is tolerated -> still CONNECTED
    nextCheckResult = noInternetResult()
    monoNow += 10_000L
    coordinator.evaluateOnce(allowAutoAuth = true)
    assertEquals(GuardianConnectionState.CONNECTED, coordinator.state.value.connectionState)

    // 2nd consecutive failure with unreachable portal -> CONNECTED_NO_INTERNET + backoff scheduled
    gateway.inspectResult = PortalInspectionResult.NetworkError("ConnectException", "Sin ruta al portal")
    monoNow += 10_000L
    coordinator.evaluateOnce(allowAutoAuth = true)
    assertEquals(1, gateway.inspectCallCount)
    assertEquals(
      GuardianConnectionState.CONNECTED_NO_INTERNET,
      coordinator.state.value.connectionState,
    )
    assertNotNull(coordinator.state.value.nextRetryAtMonotonicMs)
  }

  @Test
  fun `falls back to portal inspection and auto-auth when probes return NoInternet and portal responds`() =
    runTest {
      var monoNow = 50_000L
      val logger = InMemoryDiagnosticLogger()
      val wifi = FakeWifiMonitor(matchingWifiSnapshot())
      val gateway = FakePortalGateway()
      val checker = ConnectivityChecker({ noInternetResult() }, logger, consecutiveFailuresToDeclareDrop = 2)
      val coordinator =
        ConnectionCoordinator(
          wifiMonitor = wifi,
          connectivityChecker = checker,
          portalGateway = gateway,
          settingsStore = FakeSettingsStore(),
          credentialStore = FakeCredentialStore(),
          sessionTracker = SessionTracker({ monoNow }, { 1000L }),
          logger = logger,
          scope = backgroundScope,
          monotonicClockMs = { monoNow },
        )
      coordinator.startObserving()
      testScheduler.runCurrent()
      advanceUntilIdle()

      // First failure triggers CONNECTION_DROPPED (not previously connected) and falls back to portal
      monoNow += 25_000L
      coordinator.evaluateOnce(allowAutoAuth = true)
      assertEquals(1, gateway.inspectCallCount)
      assertEquals(1, gateway.authCallCount)
      assertEquals(GuardianConnectionState.CONNECTED, coordinator.state.value.connectionState)
      assertEquals(
        AutomationStepStatus.PASSED,
        coordinator.state.value.stepReports[AutomationStepId.INSPECT_PORTAL]?.status,
      )
      assertEquals(
        AutomationStepStatus.PASSED,
        coordinator.state.value.stepReports[AutomationStepId.AUTHENTICATE_CONFIGURED]?.status,
      )
    }

  @Test
  fun `runAllConfiguredSteps proceeds to portal inspection when Step 2 returns NoInternet`() =
    runTest {
      var monoNow = 50_000L
      val logger = InMemoryDiagnosticLogger()
      val wifi = FakeWifiMonitor(matchingWifiSnapshot())
      val gateway = FakePortalGateway()
      val checker = ConnectivityChecker({ noInternetResult() }, logger, consecutiveFailuresToDeclareDrop = 1)
      val coordinator =
        ConnectionCoordinator(
          wifiMonitor = wifi,
          connectivityChecker = checker,
          portalGateway = gateway,
          settingsStore = FakeSettingsStore(),
          credentialStore = FakeCredentialStore(),
          sessionTracker = SessionTracker({ monoNow }, { 1000L }),
          logger = logger,
          scope = backgroundScope,
          monotonicClockMs = { monoNow },
        )
      coordinator.startObserving()
      testScheduler.runCurrent()
      advanceUntilIdle()

      coordinator.runAllConfiguredSteps()
      assertEquals(1, gateway.inspectCallCount)
      assertEquals(1, gateway.authCallCount)
      assertEquals(
        AutomationStepStatus.FAILED,
        coordinator.state.value.stepReports[AutomationStepId.PROBE_INTERNET]?.status,
      )
      assertEquals(
        AutomationStepStatus.PASSED,
        coordinator.state.value.stepReports[AutomationStepId.INSPECT_PORTAL]?.status,
      )
      assertEquals(
        AutomationStepStatus.PASSED,
        coordinator.state.value.stepReports[AutomationStepId.AUTHENTICATE_CONFIGURED]?.status,
      )
      assertEquals(GuardianConnectionState.CONNECTED, coordinator.state.value.connectionState)
    }

  @Test
  fun `authenticates on captive portal, prevents duplicate concurrent auth, and tracks elapsed time`() =
    runTest {
      var monoNow = 50_000L
      val logger = InMemoryDiagnosticLogger()
      val wifi = FakeWifiMonitor(matchingWifiSnapshot())
      val gateway = FakePortalGateway()
      gateway.authDeferred = CompletableDeferred()
      val checker = ConnectivityChecker({ captiveResult() }, logger)
      val coordinator =
        ConnectionCoordinator(
          wifiMonitor = wifi,
          connectivityChecker = checker,
          portalGateway = gateway,
          settingsStore = FakeSettingsStore(),
          credentialStore = FakeCredentialStore(),
          sessionTracker = SessionTracker({ monoNow }, { 1000L }),
          logger = logger,
          scope = backgroundScope,
          monotonicClockMs = { monoNow },
        )
      coordinator.startObserving()
      advanceUntilIdle()

      val firstJob = async { coordinator.evaluateOnce(allowAutoAuth = true) }
      advanceUntilIdle()
      // Second concurrent call must be ignored by cycleMutex
      coordinator.evaluateOnce(allowAutoAuth = true)

      gateway.authDeferred!!.complete(Unit)
      firstJob.await()

      assertEquals(1, gateway.inspectCallCount)
      assertEquals(1, gateway.authCallCount)
      assertEquals(GuardianConnectionState.CONNECTED, coordinator.state.value.connectionState)
      assertNotNull(coordinator.state.value.sessionSnapshot.authenticatedSinceMonotonicMs)
      assertTrue(
        coordinator.state.value.sessionSnapshot.remainingTime is RemainingTimeResult.Confirmed,
      )
      assertFalse(logger.entries.value.any { it.message.contains("pass123") })
    }

  @Test
  fun `ambiguous response and invalid credentials enter recoverable ERROR without infinite retry`() =
    runTest {
      var monoNow = 100_000L
      val logger = InMemoryDiagnosticLogger()
      val wifi = FakeWifiMonitor(matchingWifiSnapshot())
      val gateway = FakePortalGateway()
      gateway.authResult = NautaAuthResult.UnexpectedResponse(200, "HTML ambiguo sin sesión")
      val checker = ConnectivityChecker({ captiveResult() }, logger)
      val coordinator =
        ConnectionCoordinator(
          wifiMonitor = wifi,
          connectivityChecker = checker,
          portalGateway = gateway,
          settingsStore = FakeSettingsStore(),
          credentialStore = FakeCredentialStore(),
          sessionTracker = SessionTracker({ monoNow }, { 1000L }),
          logger = logger,
          scope = backgroundScope,
          monotonicClockMs = { monoNow },
        )
      coordinator.startObserving()
      advanceUntilIdle()

      coordinator.evaluateOnce(allowAutoAuth = true)
      assertEquals(GuardianConnectionState.ERROR, coordinator.state.value.connectionState)
      assertNotNull(coordinator.state.value.recoverableErrorReason)
      assertNull(coordinator.state.value.nextRetryAtMonotonicMs)

      // Invalid credentials also enters recoverable ERROR
      gateway.authResult = NautaAuthResult.InvalidCredentials("Usuario o contraseña incorrecta")
      monoNow += 30_000L
      coordinator.evaluateOnce(allowAutoAuth = true, forceBypassCooldown = true)
      assertEquals(GuardianConnectionState.ERROR, coordinator.state.value.connectionState)
      assertTrue(
        coordinator.state.value.recoverableErrorReason!!.contains("Credenciales rechazadas"),
      )
    }

  @Test
  fun `retry policy computes bounded exponential backoff and cooldown`() {
    val policy =
      RetryPolicy(
        baseDelayMs = 15_000L,
        maxDelayMs = 120_000L,
        minAuthIntervalMs = 20_000L,
        maxConsecutiveFailures = 4,
      )
    assertEquals(15_000L, policy.nextBackoffDelayMs(1))
    assertEquals(30_000L, policy.nextBackoffDelayMs(2))
    assertEquals(60_000L, policy.nextBackoffDelayMs(3))
    assertEquals(120_000L, policy.nextBackoffDelayMs(4))
    assertEquals(120_000L, policy.nextBackoffDelayMs(10))

    assertEquals(12_000L, policy.remainingCooldownMs(lastAuthAttemptMonotonicMs = 10_000L, nowMonotonicMs = 18_000L))
    assertEquals(0L, policy.remainingCooldownMs(lastAuthAttemptMonotonicMs = 10_000L, nowMonotonicMs = 35_000L))
    assertTrue(policy.hasExceededMaxFailures(4))
    assertFalse(policy.hasExceededMaxFailures(3))
  }

  @Test
  fun `pause and stop update automation status cleanly and wifi disconnect resets session timer`() =
    runTest {
      var monoNow = 1_000L
      val logger = InMemoryDiagnosticLogger()
      val wifi = FakeWifiMonitor(matchingWifiSnapshot())
      val gateway = FakePortalGateway()
      val checker = ConnectivityChecker({ internetAvailableResult() }, logger)
      val coordinator =
        ConnectionCoordinator(
          wifiMonitor = wifi,
          connectivityChecker = checker,
          portalGateway = gateway,
          settingsStore = FakeSettingsStore(),
          credentialStore = FakeCredentialStore(),
          sessionTracker = SessionTracker({ monoNow }, { 1000L }),
          logger = logger,
          scope = backgroundScope,
          monotonicClockMs = { monoNow },
        )
      coordinator.startObserving()
      advanceUntilIdle()

      coordinator.evaluateOnce(allowAutoAuth = true)
      assertEquals(GuardianConnectionState.CONNECTED, coordinator.state.value.connectionState)
      assertNotNull(coordinator.state.value.sessionSnapshot.authenticatedSinceMonotonicMs)

      coordinator.pauseAutomation()
      assertEquals(AutomationStatus.PAUSED, coordinator.state.value.automationStatus)

      coordinator.stopAutomation()
      assertEquals(AutomationStatus.STOPPED, coordinator.state.value.automationStatus)

      wifi.emit(NetworkSnapshot(isWifiConnected = false, targetSsid = "WIFI_ETECSA"))
      testScheduler.runCurrent()
      advanceUntilIdle()
      assertEquals(
        "Logs=${logger.entries.value.map { it.message }} wifi=${wifi.snapshot.value}",
        GuardianConnectionState.WIFI_DISCONNECTED,
        coordinator.state.value.connectionState,
      )
      assertNull(coordinator.state.value.sessionSnapshot.authenticatedSinceMonotonicMs)
    }

  @Test
  fun `automatic evaluateOnce synchronizes stepReports and last results in CoordinatorState`() =
    runTest {
      var monoNow = 25_000L
      val logger = InMemoryDiagnosticLogger()
      val wifi = FakeWifiMonitor(matchingWifiSnapshot())
      val gateway = FakePortalGateway()
      val checker = ConnectivityChecker({ captiveResult() }, logger)
      val coordinator =
        ConnectionCoordinator(
          wifiMonitor = wifi,
          connectivityChecker = checker,
          portalGateway = gateway,
          settingsStore = FakeSettingsStore(),
          credentialStore = FakeCredentialStore(),
          sessionTracker = SessionTracker({ monoNow }, { 1000L }),
          logger = logger,
          scope = backgroundScope,
          monotonicClockMs = { monoNow },
        )
      coordinator.startObserving()
      advanceUntilIdle()

      coordinator.evaluateOnce(allowAutoAuth = true)

      val state = coordinator.state.value
      assertEquals(GuardianConnectionState.CONNECTED, state.connectionState)
      assertNotNull(state.lastInternetResult)
      assertNotNull(state.lastPortalInspectionResult)
      assertNotNull(state.lastAuthResult)
      assertNotNull(state.lastSessionQueryResult)
      assertEquals(AutomationStepStatus.PASSED, state.stepReports[AutomationStepId.CHECK_SSID]?.status)
      assertEquals(AutomationStepStatus.WARNING, state.stepReports[AutomationStepId.PROBE_INTERNET]?.status)
      assertEquals(AutomationStepStatus.PASSED, state.stepReports[AutomationStepId.INSPECT_PORTAL]?.status)
      assertEquals(AutomationStepStatus.PASSED, state.stepReports[AutomationStepId.AUTHENTICATE_CONFIGURED]?.status)
      assertEquals(AutomationStepStatus.PASSED, state.stepReports[AutomationStepId.QUERY_SESSION]?.status)
    }

  @Test
  fun `manual step flow and manual auth synchronize CoordinatorState and preserve custom DNS isolation`() =
    runTest {
      var monoNow = 30_000L
      val logger = InMemoryDiagnosticLogger()
      val wifi = FakeWifiMonitor(matchingWifiSnapshot())
      val gateway = FakePortalGateway()
      var checkerResult: InternetCheckResult = captiveResult()
      val checker = ConnectivityChecker({ checkerResult }, logger, consecutiveFailuresToDeclareDrop = 2)
      val coordinator =
        ConnectionCoordinator(
          wifiMonitor = wifi,
          connectivityChecker = checker,
          portalGateway = gateway,
          settingsStore = FakeSettingsStore(),
          credentialStore = FakeCredentialStore(),
          sessionTracker = SessionTracker({ monoNow }, { 1000L }),
          logger = logger,
          scope = backgroundScope,
          monotonicClockMs = { monoNow },
          directInternetProbe = { cfg ->
            noInternetResult().copy(dnsServerUsed = cfg.customDnsServer)
          },
        )
      coordinator.startObserving()
      advanceUntilIdle()

      // 1. Run full configured step-by-step flow manually -> updates main Panel state too
      coordinator.runAllConfiguredSteps()
      var state = coordinator.state.value
      assertEquals(GuardianConnectionState.CONNECTED, state.connectionState)
      assertNotNull(state.sessionSnapshot.authenticatedSinceMonotonicMs)
      assertEquals(AutomationStepStatus.PASSED, state.stepReports[AutomationStepId.AUTHENTICATE_CONFIGURED]?.status)

      // 2. Experimental custom DNS failure must NOT pollute ConnectivityChecker or drop Panel state
      val customRes =
        coordinator.runManualInternetCheck(
          InternetCheckerConfig(customDnsServer = "1.1.1.1"),
        )
      assertTrue(customRes is InternetCheckResult.NoInternet)
      assertEquals("1.1.1.1", customRes.dnsServerUsed)
      state = coordinator.state.value
      assertEquals(GuardianConnectionState.CONNECTED, state.connectionState)
      assertEquals(AutomationStepStatus.FAILED, state.stepReports[AutomationStepId.PROBE_INTERNET]?.status)

      // 3. Manual session query confirming expired session updates both Step 5 and Panel state
      gateway.queryResult =
        SessionQueryResult.StatusEvaluated(
          info =
            NautaSessionInfo(
              state = NautaSessionState.EXPIRED_VERIFIED,
              connectivityOutcome = com.example.core.nauta.ConnectivityOutcome.CAPTIVE_INTERCEPTED,
              protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
              remainingTime = RemainingTimeResult.Unavailable("Expirada"),
              autoReauthDecision = com.example.core.nauta.AutoReauthDecision.ALLOWED_EXPIRED_VERIFIED,
              note = "Sesión cerrada en portal",
            ),
          dataSessionSummary = null,
        )
      coordinator.runManualSessionQuery(InternetCheckerConfig(), null, null)
      state = coordinator.state.value
      assertEquals(GuardianConnectionState.SESSION_EXPIRED, state.connectionState)
      assertEquals(AutomationStepStatus.FAILED, state.stepReports[AutomationStepId.QUERY_SESSION]?.status)

      // 4. Manual auth recovers CONNECTED state and Step 4/5
      coordinator.runManualAuthTest("manual@nauta.com.cu", "secret", InternetCheckerConfig())
      state = coordinator.state.value
      assertEquals(GuardianConnectionState.CONNECTED, state.connectionState)
      assertEquals(AutomationStepStatus.PASSED, state.stepReports[AutomationStepId.AUTHENTICATE_CONFIGURED]?.status)
      assertEquals(AutomationStepStatus.PASSED, state.stepReports[AutomationStepId.QUERY_SESSION]?.status)
      assertFalse(logger.entries.value.any { it.message.contains("secret") })
    }

  @Test
  fun `emits alert when SSID cannot be verified due to missing location permission or disabled GPS`() =
    runTest {
      var monoNow = 10_000L
      val logger = InMemoryDiagnosticLogger()
      val alerts = mutableListOf<CoordinatorAlert>()
      val uiEvents = mutableListOf<LocationSsidAlertEvent>()
      val wifi =
        FakeWifiMonitor(
          NetworkSnapshot(
            isWifiConnected = true,
            targetSsid = "WIFI_ETECSA",
            ssidState = SsidState.Unknown("Permiso de ubicación requerido"),
            ssidMatch = SsidMatchResult.UNKNOWN_CURRENT_SSID,
            hasLocationPermission = false,
            isLocationServiceEnabled = true,
          ),
        )
      val gateway = FakePortalGateway()
      val checker = ConnectivityChecker({ internetAvailableResult() }, logger)
      val coordinator =
        ConnectionCoordinator(
          wifiMonitor = wifi,
          connectivityChecker = checker,
          portalGateway = gateway,
          settingsStore = FakeSettingsStore(),
          credentialStore = FakeCredentialStore(),
          sessionTracker = SessionTracker({ monoNow }, { 1000L }),
          logger = logger,
          scope = backgroundScope,
          monotonicClockMs = { monoNow },
          onAlert = { alerts.add(it) },
        )

      val collectJob =
        backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
          coordinator.locationAlertEvents.collect { uiEvents.add(it) }
        }
      coordinator.startObserving()
      testScheduler.runCurrent()
      advanceUntilIdle()

      // 1. Permission denied triggers UI event on initial blocked snapshot
      assertEquals(1, uiEvents.size)
      assertEquals(SsidLocationBlockReason.PERMISSION_DENIED, uiEvents.first().reason)

      // 2. Duplicate identical snapshot does NOT spam alerts
      wifi.emit(wifi.snapshot.value.copy(updatedAtEpochMs = 2L))
      testScheduler.runCurrent()
      advanceUntilIdle()
      assertEquals(1, uiEvents.size)

      // 3. Explicit checkNow when blocked emits both system alert and UI event
      coordinator.checkNow()
      testScheduler.runCurrent()
      advanceUntilIdle()
      assertTrue(alerts.any { it.type == CoordinatorAlertType.SSID_LOCATION_REQUIRED })
      assertEquals(2, uiEvents.size)

      // 4. Permission granted, but location services (GPS) disabled -> new alert for LOCATION_SERVICES_DISABLED
      wifi.emit(
        NetworkSnapshot(
          isWifiConnected = true,
          targetSsid = "WIFI_ETECSA",
          ssidState = SsidState.Unknown("Servicios de ubicación desactivados"),
          ssidMatch = SsidMatchResult.UNKNOWN_CURRENT_SSID,
          hasLocationPermission = true,
          isLocationServiceEnabled = false,
        ),
      )
      testScheduler.runCurrent()
      advanceUntilIdle()
      assertEquals(3, uiEvents.size)
      assertEquals(SsidLocationBlockReason.LOCATION_SERVICES_DISABLED, uiEvents.last().reason)

      // 5. Explicit Step 1 manual check while GPS disabled also triggers location alert
      coordinator.runConfiguredStep(AutomationStepId.CHECK_SSID)
      testScheduler.runCurrent()
      advanceUntilIdle()
      assertEquals(4, uiEvents.size)
      assertTrue(
        alerts.count {
          it.type == CoordinatorAlertType.SSID_LOCATION_REQUIRED &&
            it.locationBlockReason == SsidLocationBlockReason.LOCATION_SERVICES_DISABLED
        } >= 1,
      )

      collectJob.cancel()
    }

  @Test
  fun `manual logout pauses running automation and clears active session snapshot`() =
    runTest {
      var monoNow = 10_000L
      val logger = InMemoryDiagnosticLogger()
      val wifi = FakeWifiMonitor(matchingWifiSnapshot())
      val gateway = FakePortalGateway()
      val checker = ConnectivityChecker({ captiveResult() }, logger)
      val coordinator =
        ConnectionCoordinator(
          wifiMonitor = wifi,
          connectivityChecker = checker,
          portalGateway = gateway,
          settingsStore = FakeSettingsStore(),
          credentialStore = FakeCredentialStore(),
          sessionTracker = SessionTracker({ monoNow }, { 1000L }),
          logger = logger,
          scope = backgroundScope,
          monotonicClockMs = { monoNow },
        )
      coordinator.startObserving()
      testScheduler.runCurrent()
      advanceUntilIdle()

      coordinator.evaluateOnce(allowAutoAuth = true)
      assertEquals(GuardianConnectionState.CONNECTED, coordinator.state.value.connectionState)
      assertNotNull(coordinator.state.value.sessionSnapshot.authenticatedSinceMonotonicMs)

      coordinator.startAutomation()
      testScheduler.runCurrent()
      assertEquals(AutomationStatus.RUNNING, coordinator.state.value.automationStatus)

      val logoutRes = coordinator.logoutSession()
      assertTrue(logoutRes is NautaLogoutResult.LoggedOut)
      assertEquals(1, gateway.logoutCallCount)
      assertEquals(GuardianConnectionState.SESSION_EXPIRED, coordinator.state.value.connectionState)
      assertEquals(AutomationStatus.PAUSED, coordinator.state.value.automationStatus)
      assertNull(coordinator.state.value.sessionSnapshot.authenticatedSinceMonotonicMs)
      assertNull(coordinator.state.value.sessionSnapshot.lastValidSnapshot)
      coordinator.stopAutomation()
    }

  private fun internetAvailableResult(): InternetCheckResult.InternetAvailable {
    val endpoint = ProbeEndpoint("gstatic", "https://connectivitycheck.gstatic.com/generate_204")
    return InternetCheckResult.InternetAvailable(
      probes =
        listOf(
          ProbeResult(endpoint, ProbeCategory.INTERNET_REACHABLE, 204, 25L, "HTTP 204"),
        ),
      checkedAtEpochMs = 1000L,
      confirmedEndpointCount = 1,
    )
  }

  private fun captiveResult(): InternetCheckResult.CaptivePortalDetected {
    val endpoint = ProbeEndpoint("gstatic", "https://connectivitycheck.gstatic.com/generate_204")
    return InternetCheckResult.CaptivePortalDetected(
      probes =
        listOf(
          ProbeResult(
            endpoint,
            ProbeCategory.CAPTIVE_PORTAL_REDIRECT,
            302,
            18L,
            "Redirección 302",
            "https://secure.etecsa.net:8443/",
          ),
        ),
      checkedAtEpochMs = 1000L,
      portalTarget = "https://secure.etecsa.net:8443/",
      evidence = "Redirección 302",
    )
  }

  private fun noInternetResult(): InternetCheckResult.NoInternet {
    val endpoint = ProbeEndpoint("gstatic", "https://connectivitycheck.gstatic.com/generate_204")
    return InternetCheckResult.NoInternet(
      probes =
        listOf(
          ProbeResult(endpoint, ProbeCategory.NETWORK_FAILURE, null, 3500L, "Timeout"),
        ),
      checkedAtEpochMs = 1000L,
      reason = "Timeout",
    )
  }
}
