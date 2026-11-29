package com.example

import com.example.core.connectivity.InternetCheckResult
import com.example.core.nauta.AutoReauthDecision
import com.example.core.nauta.ConnectivityOutcome
import com.example.core.nauta.NautaSessionState
import com.example.core.nauta.NautaSessionStateMachine
import com.example.core.nauta.PortalQueryOutcome
import com.example.core.nauta.PortalQueryProbe
import com.example.core.nauta.ProtocolVerificationCondition
import com.example.core.nauta.RemainingTimeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NautaSessionStateMachineTest {

  private val pendingUnavailable =
    RemainingTimeResult.Unavailable("Endpoint pendiente de verificación en vivo.")

  @Test
  fun `HTTP 204 without portal confirmation yields INTERNET_AVAILABLE_SESSION_UNVERIFIED and blocks reauth`() {
    val info =
      NautaSessionStateMachine.evaluate(
        connectivity = ConnectivityOutcome.HTTP_204_VERIFIED,
        portalProbe =
          PortalQueryProbe(
            outcome = PortalQueryOutcome.UNAVAILABLE_OR_PENDING,
            remainingTime = pendingUnavailable,
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "Sin endpoint",
          ),
      )

    assertEquals(NautaSessionState.INTERNET_AVAILABLE_SESSION_UNVERIFIED, info.state)
    assertEquals(ConnectivityOutcome.HTTP_204_VERIFIED, info.connectivityOutcome)
    assertEquals(ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION, info.protocolVerification)
    assertEquals(AutoReauthDecision.BLOCKED_INTERNET_AVAILABLE_WAIT, info.autoReauthDecision)
    assertTrue(info.remainingTime is RemainingTimeResult.Unavailable)
  }

  @Test
  fun `HTTP 204 with portal timeout keeps INTERNET_AVAILABLE_SESSION_UNVERIFIED and never triggers reauth`() {
    val info =
      NautaSessionStateMachine.evaluate(
        connectivity = ConnectivityOutcome.HTTP_204_VERIFIED,
        portalProbe =
          PortalQueryProbe(
            outcome = PortalQueryOutcome.TIMEOUT_OR_NETWORK_ERROR,
            remainingTime = pendingUnavailable,
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "Timeout en consulta",
            attemptsMade = 3,
          ),
      )

    assertEquals(NautaSessionState.INTERNET_AVAILABLE_SESSION_UNVERIFIED, info.state)
    assertEquals(AutoReauthDecision.BLOCKED_INTERNET_AVAILABLE_WAIT, info.autoReauthDecision)
    assertEquals(3, info.queryAttemptsMade)
  }

  @Test
  fun `explicit portal active confirmation with 204 yields ACTIVE_VERIFIED`() {
    val info =
      NautaSessionStateMachine.evaluate(
        connectivity = ConnectivityOutcome.HTTP_204_VERIFIED,
        portalProbe =
          PortalQueryProbe(
            outcome = PortalQueryOutcome.ACTIVE_CONFIRMED,
            remainingTime = RemainingTimeResult.Confirmed(3600L, "Portal"),
            protocolVerification = ProtocolVerificationCondition.VERIFIED_IN_FIELD,
            detail = "Sesión activa",
          ),
      )

    assertEquals(NautaSessionState.ACTIVE_VERIFIED, info.state)
    assertEquals(AutoReauthDecision.BLOCKED_ACTIVE_VERIFIED, info.autoReauthDecision)
    assertTrue(info.remainingTime is RemainingTimeResult.Confirmed)
  }

  @Test
  fun `explicit portal expiration without 204 contradiction yields EXPIRED_VERIFIED and allows reauth`() {
    val info =
      NautaSessionStateMachine.evaluate(
        connectivity = ConnectivityOutcome.CAPTIVE_INTERCEPTED,
        portalProbe =
          PortalQueryProbe(
            outcome = PortalQueryOutcome.EXPIRED_CONFIRMED,
            remainingTime = RemainingTimeResult.Unavailable("Expirada"),
            protocolVerification = ProtocolVerificationCondition.VERIFIED_IN_FIELD,
            detail = "Sesión expirada",
          ),
      )

    assertEquals(NautaSessionState.EXPIRED_VERIFIED, info.state)
    assertEquals(AutoReauthDecision.ALLOWED_EXPIRED_VERIFIED, info.autoReauthDecision)
  }

  @Test
  fun `timeout on connectivity without portal confirmation yields INCONCLUSIVE and blocks reauth`() {
    val mapped =
      NautaSessionStateMachine.mapConnectivityOutcome(
        InternetCheckResult.NoInternet(
          probes = emptyList(),
          checkedAtEpochMs = 1L,
          reason = "Timeout",
        ),
      )
    assertEquals(ConnectivityOutcome.TIMEOUT_OR_NETWORK_FAILURE, mapped)

    val info =
      NautaSessionStateMachine.evaluate(
        connectivity = mapped,
        portalProbe =
          PortalQueryProbe(
            outcome = PortalQueryOutcome.TIMEOUT_OR_NETWORK_ERROR,
            remainingTime = pendingUnavailable,
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "Timeout",
          ),
      )

    assertEquals(NautaSessionState.INCONCLUSIVE, info.state)
    assertEquals(AutoReauthDecision.BLOCKED_INCONCLUSIVE, info.autoReauthDecision)
  }

  @Test
  fun `contradictory portal active with captive redirect yields INCONCLUSIVE`() {
    val info =
      NautaSessionStateMachine.evaluate(
        connectivity = ConnectivityOutcome.CAPTIVE_INTERCEPTED,
        portalProbe =
          PortalQueryProbe(
            outcome = PortalQueryOutcome.ACTIVE_CONFIRMED,
            remainingTime = RemainingTimeResult.Confirmed(1200L, "Portal"),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "Activa",
          ),
      )

    assertEquals(NautaSessionState.INCONCLUSIVE, info.state)
    assertEquals(AutoReauthDecision.BLOCKED_INCONCLUSIVE, info.autoReauthDecision)
    assertTrue(info.remainingTime is RemainingTimeResult.Unavailable)
  }
}
