package com.example.core.connectivity

import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity

enum class ConnectivityAssessment {
  INTERNET_AVAILABLE,
  CAPTIVE_PORTAL_DETECTED,
  TRANSIENT_FAILURE_WITHIN_TOLERANCE,
  CONNECTION_DROPPED,
  INCONCLUSIVE,
}

data class ConnectivityEvaluation(
  val assessment: ConnectivityAssessment,
  val rawResult: InternetCheckResult,
  val consecutiveFailureCount: Int,
  val portalTarget: String? = null,
  val summary: String,
)

/**
 * Envuelve `InternetChecker` aplicando tolerancia a fallos puntuales antes de declarar
 * una caída definitiva cuando la sesión estaba conectada.
 */
class ConnectivityChecker(
  private val probeAction: suspend (InternetCheckerConfig) -> InternetCheckResult,
  private val logger: DiagnosticLogger,
  private val consecutiveFailuresToDeclareDrop: Int = DEFAULT_FAILURE_THRESHOLD,
) {
  constructor(
    internetChecker: InternetChecker,
    logger: DiagnosticLogger,
    consecutiveFailuresToDeclareDrop: Int = DEFAULT_FAILURE_THRESHOLD,
  ) : this(
    probeAction = { cfg -> internetChecker.check(cfg) },
    logger = logger,
    consecutiveFailuresToDeclareDrop = consecutiveFailuresToDeclareDrop,
  )

  private var consecutiveFailureCount: Int = 0
  private val threshold = consecutiveFailuresToDeclareDrop.coerceIn(1, 5)

  fun resetTolerance() {
    consecutiveFailureCount = 0
  }

  suspend fun check(
    config: InternetCheckerConfig = InternetCheckerConfig(),
    wasPreviouslyConnected: Boolean = false,
  ): ConnectivityEvaluation {
    val raw = probeAction(config)
    return when (raw) {
      is InternetCheckResult.InternetAvailable -> {
        consecutiveFailureCount = 0
        ConnectivityEvaluation(
          assessment = ConnectivityAssessment.INTERNET_AVAILABLE,
          rawResult = raw,
          consecutiveFailureCount = 0,
          summary =
            "Internet verificada (${raw.confirmedEndpointCount}/${raw.probes.size} sondas 204).",
        )
      }
      is InternetCheckResult.CaptivePortalDetected -> {
        consecutiveFailureCount = 0
        ConnectivityEvaluation(
          assessment = ConnectivityAssessment.CAPTIVE_PORTAL_DETECTED,
          rawResult = raw,
          consecutiveFailureCount = 0,
          portalTarget = raw.portalTarget,
          summary = raw.portalTarget?.let { "${raw.evidence} -> $it" } ?: raw.evidence,
        )
      }
      is InternetCheckResult.NoInternet -> {
        consecutiveFailureCount++
        if (wasPreviouslyConnected && consecutiveFailureCount < threshold) {
          logger.log(
            "ConnectivityChecker",
            LogSeverity.WARNING,
            "Fallo puntual de red ($consecutiveFailureCount/$threshold) tolerado antes de declarar caída: ${raw.reason}",
          )
          ConnectivityEvaluation(
            assessment = ConnectivityAssessment.TRANSIENT_FAILURE_WITHIN_TOLERANCE,
            rawResult = raw,
            consecutiveFailureCount = consecutiveFailureCount,
            summary =
              "Fallo puntual ($consecutiveFailureCount/$threshold) tolerado: ${raw.reason}",
          )
        } else {
          ConnectivityEvaluation(
            assessment = ConnectivityAssessment.CONNECTION_DROPPED,
            rawResult = raw,
            consecutiveFailureCount = consecutiveFailureCount,
            summary = raw.reason,
          )
        }
      }
      is InternetCheckResult.Inconclusive -> {
        if (wasPreviouslyConnected && consecutiveFailureCount + 1 < threshold) {
          consecutiveFailureCount++
          ConnectivityEvaluation(
            assessment = ConnectivityAssessment.TRANSIENT_FAILURE_WITHIN_TOLERANCE,
            rawResult = raw,
            consecutiveFailureCount = consecutiveFailureCount,
            summary =
              "Resultado inconcluso tolerado ($consecutiveFailureCount/$threshold): ${raw.reason}",
          )
        } else {
          ConnectivityEvaluation(
            assessment = ConnectivityAssessment.INCONCLUSIVE,
            rawResult = raw,
            consecutiveFailureCount = consecutiveFailureCount,
            summary = raw.reason,
          )
        }
      }
    }
  }

  companion object {
    const val DEFAULT_FAILURE_THRESHOLD = 2
  }
}
