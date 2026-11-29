package com.example.core.nauta

import com.example.core.connectivity.InternetCheckResult

data class NautaClientConfig(
  val portalEntryUrl: String = DEFAULT_PORTAL_URL,
  val connectTimeoutMs: Long = 5_000L,
  val requestTimeoutMs: Long = 8_000L,
  val maxRedirectsToFollow: Int = 5,
) {
  companion object {
    const val DEFAULT_PORTAL_URL = "https://secure.etecsa.net:8443"
  }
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

enum class SessionStatus {
  ACTIVE,
  INACTIVE,
  UNKNOWN,
}

enum class SessionTimeSource {
  PORTAL_VERIFIED,
  UNAVAILABLE,
}

data class NautaSessionInfo(
  val status: SessionStatus,
  val elapsedSeconds: Long?,
  val remainingSeconds: Long?,
  val timeSource: SessionTimeSource,
  val note: String,
)

sealed class NautaAuthResult {
  data class Authenticated(
    val verifiedInternet: Boolean,
    val postAuthCheck: InternetCheckResult,
    val sessionInfo: NautaSessionInfo?,
    val redirectTarget: String?,
  ) : NautaAuthResult()

  data class InvalidCredentials(val reason: String) : NautaAuthResult()

  data class SessionAlreadyActive(
    val verifiedInternet: Boolean,
    val postAuthCheck: InternetCheckResult,
    val sessionInfo: NautaSessionInfo?,
  ) : NautaAuthResult()

  data class UnexpectedResponse(val httpStatus: Int, val diagnosticSummary: String) :
    NautaAuthResult()

  data class NetworkError(val causeType: String, val message: String) : NautaAuthResult()

  data class TlsError(val reason: String, val certificateIssue: String?) : NautaAuthResult()

  data class ProtocolNotVerified(val message: String) : NautaAuthResult()
}

sealed class SessionQueryResult {
  data class StatusRetrieved(val info: NautaSessionInfo) : SessionQueryResult()

  data class UnsupportedOrPendingVerification(val reason: String) : SessionQueryResult()

  data class NetworkError(val causeType: String, val message: String) : SessionQueryResult()

  data class TlsError(val reason: String) : SessionQueryResult()
}
