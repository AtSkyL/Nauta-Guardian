package com.example.core.nauta

import com.example.core.connectivity.InternetCheckResult

/**
 * Máquina de estados pura y sin contradicciones para evaluación de sesión NAUTA.
 *
 * Reglas invariantes:
 * 1. HTTP 204 jamás confirma ACTIVE_VERIFIED por sí solo.
 * 2. Un timeout de sonda o portal nunca concluye falta definitiva de Internet ni expiración.
 * 3. Únicamente EXPIRED_VERIFIED habilita la reautenticación automática.
 */
object NautaSessionStateMachine {

  fun mapConnectivityOutcome(checkResult: InternetCheckResult): ConnectivityOutcome {
    return when (checkResult) {
      is InternetCheckResult.InternetAvailable -> ConnectivityOutcome.HTTP_204_VERIFIED
      is InternetCheckResult.CaptivePortalDetected -> ConnectivityOutcome.CAPTIVE_INTERCEPTED
      is InternetCheckResult.NoInternet -> ConnectivityOutcome.TIMEOUT_OR_NETWORK_FAILURE
      is InternetCheckResult.Inconclusive -> ConnectivityOutcome.UNKNOWN
    }
  }

  fun evaluate(
    connectivity: ConnectivityOutcome,
    portalProbe: PortalQueryProbe,
    authInProgressOrCooldown: Boolean = false,
  ): NautaSessionInfo {
    val state =
      when (portalProbe.outcome) {
        PortalQueryOutcome.ACTIVE_CONFIRMED -> {
          if (connectivity == ConnectivityOutcome.CAPTIVE_INTERCEPTED) {
            NautaSessionState.INCONCLUSIVE
          } else {
            NautaSessionState.ACTIVE_VERIFIED
          }
        }
        PortalQueryOutcome.EXPIRED_CONFIRMED -> {
          if (connectivity == ConnectivityOutcome.HTTP_204_VERIFIED) {
            NautaSessionState.INCONCLUSIVE
          } else {
            NautaSessionState.EXPIRED_VERIFIED
          }
        }
        PortalQueryOutcome.UNAVAILABLE_OR_PENDING,
        PortalQueryOutcome.TIMEOUT_OR_NETWORK_ERROR, -> {
          if (connectivity == ConnectivityOutcome.HTTP_204_VERIFIED) {
            NautaSessionState.INTERNET_AVAILABLE_SESSION_UNVERIFIED
          } else {
            NautaSessionState.INCONCLUSIVE
          }
        }
        PortalQueryOutcome.UNEXPECTED_OR_CONTRADICTORY -> NautaSessionState.INCONCLUSIVE
      }

    val remainingTime =
      if (state == NautaSessionState.ACTIVE_VERIFIED) {
        portalProbe.remainingTime
      } else if (state == NautaSessionState.INCONCLUSIVE &&
        portalProbe.outcome == PortalQueryOutcome.ACTIVE_CONFIRMED &&
        connectivity == ConnectivityOutcome.CAPTIVE_INTERCEPTED
      ) {
        RemainingTimeResult.Unavailable(
          "Evidencia contradictoria: el portal reporta sesión activa pero la sonda 204 fue interceptada por portal cautivo.",
        )
      } else {
        portalProbe.remainingTime
      }

    val decision =
      when {
        state == NautaSessionState.ACTIVE_VERIFIED -> AutoReauthDecision.BLOCKED_ACTIVE_VERIFIED
        state == NautaSessionState.INTERNET_AVAILABLE_SESSION_UNVERIFIED ->
          AutoReauthDecision.BLOCKED_INTERNET_AVAILABLE_WAIT
        state == NautaSessionState.INCONCLUSIVE -> AutoReauthDecision.BLOCKED_INCONCLUSIVE
        authInProgressOrCooldown -> AutoReauthDecision.BLOCKED_AUTH_IN_PROGRESS_OR_COOLDOWN
        else -> AutoReauthDecision.ALLOWED_EXPIRED_VERIFIED
      }

    val note =
      when (state) {
        NautaSessionState.ACTIVE_VERIFIED ->
          "El portal confirmó sesión NAUTA activa (${portalProbe.detail})."
        NautaSessionState.EXPIRED_VERIFIED ->
          "El portal confirmó expiración de sesión (${portalProbe.detail})."
        NautaSessionState.INTERNET_AVAILABLE_SESSION_UNVERIFIED ->
          "Internet disponible mediante HTTP 204, pero la sesión NAUTA no pudo confirmarse (${portalProbe.detail}). Se conserva el estado y se prohíbe reautenticar."
        NautaSessionState.INCONCLUSIVE ->
          when {
            portalProbe.outcome == PortalQueryOutcome.ACTIVE_CONFIRMED &&
              connectivity == ConnectivityOutcome.CAPTIVE_INTERCEPTED ->
              "Evidencia contradictoria: portal sugiere sesión activa pero la sonda 204 detectó intercepción cautiva."
            portalProbe.outcome == PortalQueryOutcome.EXPIRED_CONFIRMED &&
              connectivity == ConnectivityOutcome.HTTP_204_VERIFIED ->
              "Evidencia contradictoria: portal sugiere expiración pero la sonda 204 alcanzó Internet."
            connectivity == ConnectivityOutcome.TIMEOUT_OR_NETWORK_FAILURE ->
              "Error de red o timeout en sonda/portal; no se concluye ausencia definitiva de Internet ni expiración."
            else ->
              "Evidencia insuficiente o ambigua (${portalProbe.detail})."
          }
      }

    return NautaSessionInfo(
      state = state,
      connectivityOutcome = connectivity,
      protocolVerification = portalProbe.protocolVerification,
      remainingTime = remainingTime,
      autoReauthDecision = decision,
      queryAttemptsMade = portalProbe.attemptsMade,
      note = note,
      sentQueryParamNames = portalProbe.sentQueryParamNames,
    )
  }
}
