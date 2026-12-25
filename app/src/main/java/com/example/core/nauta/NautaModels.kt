package com.example.core.nauta

import com.example.core.connectivity.InternetCheckResult

data class NautaClientConfig(
  val portalEntryUrl: String = DEFAULT_PORTAL_URL,
  val captiveHttpTriggerUrl: String = DEFAULT_CAPTIVE_HTTP_TRIGGER_URL,
  val connectTimeoutMs: Long = 5_000L,
  val requestTimeoutMs: Long = 8_000L,
  val maxRedirectsToFollow: Int = 5,
  val maxSessionQueryRetries: Int = 2,
  val sessionQueryRetryDelayMs: Long = 250L,
  val duplicateAuthCooldownMs: Long = 5_000L,
  val experimentalQueryEndpoint: String? = null,
) {
  companion object {
    const val DEFAULT_PORTAL_URL = "https://secure.etecsa.net:8443"
    const val DEFAULT_CAPTIVE_HTTP_TRIGGER_URL = "http://connectivitycheck.gstatic.com/generate_204"
  }
}

enum class PortalDiscoveryMode {
  DIRECT_HTTPS,
  HTTP_CAPTIVE_REDIRECT,
}

data class RedirectHop(
  val step: Int,
  val urlWithoutQuery: String,
  val statusCode: Int,
  val locationWithoutQuery: String?,
  val cookieNamesReceived: List<String>,
)

data class TlsObservation(
  val isHttps: Boolean,
  val validationEnforced: Boolean,
  val handshakeSucceeded: Boolean,
  val summary: String,
)

data class InspectedField(
  val name: String,
  val type: String,
  val hasNonEmptyDefault: Boolean,
  val sanitizedDefaultPreview: String?,
)

data class InspectedForm(
  val actionUrl: String?,
  val method: String,
  val fields: List<InspectedField>,
  val usernameFieldCandidate: String?,
  val passwordFieldCandidate: String?,
  val nonSensitiveHiddenDefaults: Map<String, String>,
)

enum class ProtocolVerificationStatus {
  OBSERVED_FORM_READY,
  OBSERVED_NO_FORM,
  ALREADY_LOGGED_IN_OR_STATUS_PAGE,
  PENDING_LIVE_CAPTURE,
}

data class PortalInspectionReport(
  val entryUrl: String,
  val finalUrlWithoutQuery: String,
  val finalHttpStatus: Int,
  val redirectChain: List<RedirectHop>,
  val tlsObservation: TlsObservation,
  val cookieNamesOnly: List<String>,
  val forms: List<InspectedForm>,
  val detectedHints: List<String>,
  val verificationStatus: ProtocolVerificationStatus,
  val missingEvidenceNote: String?,
  val inspectedAtEpochMs: Long,
  val discoveryMode: PortalDiscoveryMode = PortalDiscoveryMode.DIRECT_HTTPS,
  val captiveDiscoveryNote: String? = null,
)

sealed class PortalInspectionResult {
  data class Success(val report: PortalInspectionReport) : PortalInspectionResult()

  data class NetworkError(val causeType: String, val message: String) : PortalInspectionResult()

  data class TlsError(val reason: String, val certificateIssue: String?) : PortalInspectionResult()
}

data class AuthSubmissionPlan(
  val targetUrl: String,
  val httpMethod: String,
  val usernameField: String,
  val passwordField: String,
  val extraFormFields: Map<String, String> = emptyMap(),
)

/**
 * Único enum de estado de sesión en toda la arquitectura (4 estados exclusivos).
 * Regla invariante: una respuesta HTTP 204 nunca confirma ACTIVE_VERIFIED.
 */
enum class NautaSessionState {
  INTERNET_AVAILABLE_SESSION_UNVERIFIED,
  ACTIVE_VERIFIED,
  EXPIRED_VERIFIED,
  INCONCLUSIVE,
}

/**
 * Dimensión independiente de conectividad externa (InternetChecker).
 * Un timeout nunca concluye automáticamente ausencia de Internet ni expiración.
 */
enum class ConnectivityOutcome {
  HTTP_204_VERIFIED,
  CAPTIVE_INTERCEPTED,
  TIMEOUT_OR_NETWORK_FAILURE,
  UNKNOWN,
}

/**
 * Condición de verificación del protocolo frente al portal real en vivo.
 * Independiente de NautaSessionState.
 */
enum class ProtocolVerificationCondition {
  PENDING_LIVE_VERIFICATION,
  VERIFIED_IN_FIELD,
}

/**
 * Resultado independiente del tiempo restante.
 * Nunca se calcula localmente como si fuera un dato del servidor.
 */
sealed class RemainingTimeResult {
  data class Confirmed(val remainingSeconds: Long, val portalSource: String) :
    RemainingTimeResult()

  data class Unavailable(val reason: String) : RemainingTimeResult()
}

enum class FieldOrigin {
  OBSERVED_CURRENT_PORTAL,
  INHERITED_SUITETECSA_UNVERIFIED,
}

data class CapturedProtocolField(
  val name: String,
  val value: String,
  val origin: FieldOrigin,
  val isSensitive: Boolean,
)

/**
 * Modelo observacional efímero en memoria.
 * Sin persistencia en disco, sin username y sin campos hipotéticos obligatorios.
 */
data class DataSession(
  val portalEntryUrl: String,
  val loginActionUrl: String?,
  val queryEndpointCandidate: String? = null,
  val logoutEndpointCandidate: String? = null,
  val capturedAtEpochMs: Long,
  val observedCookieNames: List<String> = emptyList(),
  val capturedFields: Map<String, CapturedProtocolField> = emptyMap(),
) {
  fun sanitizedFieldSummary(): Map<String, String> =
    capturedFields.mapValues { (_, field) ->
      val preview = if (field.isSensitive) "[REDACTED]" else field.value.take(40)
      "$preview (${field.origin.name})"
    }
}

enum class AutoReauthDecision {
  ALLOWED_EXPIRED_VERIFIED,
  BLOCKED_ACTIVE_VERIFIED,
  BLOCKED_INTERNET_AVAILABLE_WAIT,
  BLOCKED_INCONCLUSIVE,
  BLOCKED_AUTH_IN_PROGRESS_OR_COOLDOWN,
}

enum class PortalQueryOutcome {
  ACTIVE_CONFIRMED,
  EXPIRED_CONFIRMED,
  UNAVAILABLE_OR_PENDING,
  TIMEOUT_OR_NETWORK_ERROR,
  UNEXPECTED_OR_CONTRADICTORY,
}

data class PortalQueryProbe(
  val outcome: PortalQueryOutcome,
  val remainingTime: RemainingTimeResult,
  val protocolVerification: ProtocolVerificationCondition,
  val detail: String,
  val attemptsMade: Int = 0,
  val sentQueryParamNames: List<String> = emptyList(),
)

data class NautaSessionInfo(
  val state: NautaSessionState,
  val connectivityOutcome: ConnectivityOutcome,
  val protocolVerification: ProtocolVerificationCondition,
  val remainingTime: RemainingTimeResult,
  val autoReauthDecision: AutoReauthDecision,
  val queryAttemptsMade: Int = 0,
  val note: String,
  val sentQueryParamNames: List<String> = emptyList(),
)

sealed class NautaAuthResult {
  data class Authenticated(
    val verifiedInternet: Boolean,
    val postAuthCheck: InternetCheckResult,
    val sessionInfo: NautaSessionInfo?,
    val dataSession: DataSession?,
    val redirectTarget: String?,
    val postAuthHints: List<String> = emptyList(),
    val postAuthAlerts: List<String> = emptyList(),
  ) : NautaAuthResult()

  data class InvalidCredentials(val reason: String) : NautaAuthResult()

  data class SessionAlreadyActive(
    val verifiedInternet: Boolean,
    val postAuthCheck: InternetCheckResult,
    val sessionInfo: NautaSessionInfo?,
    val dataSession: DataSession?,
  ) : NautaAuthResult()

  data class UnexpectedResponse(val httpStatus: Int, val diagnosticSummary: String) :
    NautaAuthResult()

  data class DuplicateOrBlocked(val reason: String) : NautaAuthResult()

  data class NetworkError(val causeType: String, val message: String) : NautaAuthResult()

  data class TlsError(val reason: String, val certificateIssue: String?) : NautaAuthResult()

  data class ProtocolNotVerified(val message: String) : NautaAuthResult()
}

sealed class SessionQueryResult {
  data class StatusEvaluated(
    val info: NautaSessionInfo,
    val dataSessionSummary: DataSession?,
  ) : SessionQueryResult()

  data class TlsError(
    val reason: String,
    val preservedDataSession: DataSession? = null,
  ) : SessionQueryResult()
}

sealed class NautaLogoutResult {
  data class LoggedOut(
    val endpointUsed: String,
    val httpStatus: Int,
    val note: String,
  ) : NautaLogoutResult()

  data class Unavailable(val reason: String) : NautaLogoutResult()

  data class TlsError(val reason: String) : NautaLogoutResult()

  data class NetworkError(val causeType: String, val message: String) : NautaLogoutResult()
}
