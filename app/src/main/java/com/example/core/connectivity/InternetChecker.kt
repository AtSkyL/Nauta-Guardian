package com.example.core.connectivity

import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.delay

data class ProbeEndpoint(
  val id: String,
  val url: String,
  val expectedStatusCode: Int = 204,
  val expectedExactBody: String? = null,
)

enum class ProbeCategory {
  INTERNET_REACHABLE,
  CAPTIVE_PORTAL_REDIRECT,
  CAPTIVE_PORTAL_CONTENT,
  TLS_FAILURE,
  NETWORK_FAILURE,
  UNEXPECTED_HTTP,
}

data class ProbeResult(
  val endpoint: ProbeEndpoint,
  val category: ProbeCategory,
  val httpStatus: Int?,
  val latencyMs: Long,
  val detail: String,
  val redirectLocation: String? = null,
)

sealed class InternetCheckResult {
  abstract val probes: List<ProbeResult>
  abstract val checkedAtEpochMs: Long

  data class InternetAvailable(
    override val probes: List<ProbeResult>,
    override val checkedAtEpochMs: Long,
    val confirmedEndpointCount: Int,
  ) : InternetCheckResult()

  data class CaptivePortalDetected(
    override val probes: List<ProbeResult>,
    override val checkedAtEpochMs: Long,
    val portalTarget: String?,
    val evidence: String,
  ) : InternetCheckResult()

  data class NoInternet(
    override val probes: List<ProbeResult>,
    override val checkedAtEpochMs: Long,
    val reason: String,
  ) : InternetCheckResult()

  data class Inconclusive(
    override val probes: List<ProbeResult>,
    override val checkedAtEpochMs: Long,
    val reason: String,
  ) : InternetCheckResult()
}

data class InternetCheckerConfig(
  val endpoints: List<ProbeEndpoint> = defaultEndpoints(),
  val connectTimeoutMs: Long = 3_500L,
  val requestTimeoutMs: Long = 4_500L,
  val maxRetriesPerEndpoint: Int = 1,
  val retryDelayMs: Long = 300L,
) {
  companion object {
    fun defaultEndpoints(): List<ProbeEndpoint> =
      listOf(
        ProbeEndpoint(
          id = "gstatic_204",
          url = "https://connectivitycheck.gstatic.com/generate_204",
          expectedStatusCode = 204,
        ),
        ProbeEndpoint(
          id = "google_204",
          url = "https://clients3.google.com/generate_204",
          expectedStatusCode = 204,
        ),
        ProbeEndpoint(
          id = "cloudflare_204",
          url = "https://cp.cloudflare.com/generate_204",
          expectedStatusCode = 204,
        ),
      )
  }
}

class InternetChecker(
  engine: HttpClientEngine,
  private val logger: DiagnosticLogger,
  private val clock: () -> Long = { System.currentTimeMillis() },
) {
  private val client =
    HttpClient(engine) {
      followRedirects = false
      expectSuccess = false
      install(HttpTimeout) {
        connectTimeoutMillis = 4_000L
        requestTimeoutMillis = 5_000L
        socketTimeoutMillis = 4_000L
      }
    }

  suspend fun check(config: InternetCheckerConfig = InternetCheckerConfig()): InternetCheckResult {
    val endpoints = config.endpoints
    if (endpoints.isEmpty()) {
      return InternetCheckResult.Inconclusive(
        probes = emptyList(),
        checkedAtEpochMs = clock(),
        reason = "No hay endpoints de comprobación configurados.",
      )
    }

    val results = endpoints.map { endpoint -> probeWithRetry(endpoint, config) }
    val reachableCount = results.count { it.category == ProbeCategory.INTERNET_REACHABLE }
    val captiveProbe =
      results.firstOrNull {
        it.category == ProbeCategory.CAPTIVE_PORTAL_REDIRECT ||
          it.category == ProbeCategory.CAPTIVE_PORTAL_CONTENT
      }
    val tlsFailure = results.firstOrNull { it.category == ProbeCategory.TLS_FAILURE }
    val networkFailures = results.count { it.category == ProbeCategory.NETWORK_FAILURE }

    val aggregated =
      when {
        captiveProbe != null && reachableCount == 0 -> {
          InternetCheckResult.CaptivePortalDetected(
            probes = results,
            checkedAtEpochMs = clock(),
            portalTarget = captiveProbe.redirectLocation,
            evidence = captiveProbe.detail,
          )
        }
        reachableCount >= 1 && captiveProbe == null -> {
          InternetCheckResult.InternetAvailable(
            probes = results,
            checkedAtEpochMs = clock(),
            confirmedEndpointCount = reachableCount,
          )
        }
        captiveProbe != null && reachableCount >= 1 -> {
          InternetCheckResult.Inconclusive(
            probes = results,
            checkedAtEpochMs = clock(),
            reason =
              "Respuesta mixta: $reachableCount endpoint(s) reachable y posible portal en ${captiveProbe.endpoint.id}.",
          )
        }
        tlsFailure != null && reachableCount == 0 -> {
          InternetCheckResult.CaptivePortalDetected(
            probes = results,
            checkedAtEpochMs = clock(),
            portalTarget = null,
            evidence = "Intercepción o error TLS al verificar Internet: ${tlsFailure.detail}",
          )
        }
        networkFailures == results.size -> {
          InternetCheckResult.NoInternet(
            probes = results,
            checkedAtEpochMs = clock(),
            reason = results.firstOrNull()?.detail ?: "Todos los endpoints fallaron por red.",
          )
        }
        else -> {
          InternetCheckResult.Inconclusive(
            probes = results,
            checkedAtEpochMs = clock(),
            reason = "Ningún endpoint confirmó conectividad ni redirección inequívoca.",
          )
        }
      }

    logger.log(
      tag = "InternetChecker",
      severity =
        when (aggregated) {
          is InternetCheckResult.InternetAvailable -> LogSeverity.SUCCESS
          is InternetCheckResult.CaptivePortalDetected -> LogSeverity.WARNING
          is InternetCheckResult.NoInternet -> LogSeverity.ERROR
          is InternetCheckResult.Inconclusive -> LogSeverity.WARNING
        },
      message = "Resultado conectividad: ${aggregated::class.simpleName} (${results.size} sondas).",
    )
    return aggregated
  }

  private suspend fun probeWithRetry(
    endpoint: ProbeEndpoint,
    config: InternetCheckerConfig,
  ): ProbeResult {
    var lastResult: ProbeResult? = null
    val totalAttempts = 1 + config.maxRetriesPerEndpoint.coerceIn(0, 2)
    for (attempt in 1..totalAttempts) {
      val result = probeOnce(endpoint, config)
      lastResult = result
      if (result.category != ProbeCategory.NETWORK_FAILURE) {
        return result
      }
      if (attempt < totalAttempts) {
        delay(config.retryDelayMs)
      }
    }
    return lastResult!!
  }

  private suspend fun probeOnce(
    endpoint: ProbeEndpoint,
    config: InternetCheckerConfig,
  ): ProbeResult {
    val started = clock()
    return try {
      val response: HttpResponse =
        client.get(endpoint.url) {
          headers.append(HttpHeaders.CacheControl, "no-store, no-cache")
          headers.append(HttpHeaders.Connection, "close")
        }
      val latency = (clock() - started).coerceAtLeast(0L)
      classifyResponse(endpoint, response, latency)
    } catch (e: SSLPeerUnverifiedException) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.TLS_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = "Certificado TLS no coincide (posible intercepción): ${e.message ?: "SSLPeerUnverified"}",
      )
    } catch (e: SSLHandshakeException) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.TLS_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = "Fallo en handshake TLS: ${e.message ?: "SSLHandshakeException"}",
      )
    } catch (e: SSLException) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.TLS_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = "Error TLS: ${e.message ?: "SSLException"}",
      )
    } catch (e: UnknownHostException) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.NETWORK_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = "DNS no resuelto para ${endpoint.id}",
      )
    } catch (e: SocketTimeoutException) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.NETWORK_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = "Timeout tras ${config.requestTimeoutMs}ms",
      )
    } catch (e: IOException) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.NETWORK_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = "Error E/S: ${e.javaClass.simpleName}",
      )
    } catch (e: Exception) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.NETWORK_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = "Fallo de conexión: ${e.javaClass.simpleName}",
      )
    }
  }

  private suspend fun classifyResponse(
    endpoint: ProbeEndpoint,
    response: HttpResponse,
    latencyMs: Long,
  ): ProbeResult {
    val status = response.status.value
    val location = response.headers[HttpHeaders.Location]
    if (status in 300..399) {
      return ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.CAPTIVE_PORTAL_REDIRECT,
        httpStatus = status,
        latencyMs = latencyMs,
        detail = "Redirección HTTP $status detectada",
        redirectLocation = sanitizeUrlForDisplay(location),
      )
    }

    val bodyText = runCatching { response.bodyAsText() }.getOrDefault("")

    // Never accept HTTP 200 blindly on a 204 probe or when unexpected HTML is returned.
    if (status == endpoint.expectedStatusCode) {
      val expectedBody = endpoint.expectedExactBody
      val bodyMatches =
        if (expectedBody == null) {
          bodyText.isBlank()
        } else {
          bodyText.trim() == expectedBody.trim()
        }
      return if (bodyMatches) {
        ProbeResult(
          endpoint = endpoint,
          category = ProbeCategory.INTERNET_REACHABLE,
          httpStatus = status,
          latencyMs = latencyMs,
          detail = "HTTP $status verificado (${latencyMs}ms)",
        )
      } else {
        ProbeResult(
          endpoint = endpoint,
          category = ProbeCategory.CAPTIVE_PORTAL_CONTENT,
          httpStatus = status,
          latencyMs = latencyMs,
          detail = "HTTP $status con cuerpo inesperado (${bodyText.length} bytes)",
        )
      }
    }

    if (status == 200) {
      val looksLikeCaptiveHtml =
        bodyText.contains("<html", ignoreCase = true) ||
          bodyText.contains("<form", ignoreCase = true) ||
          bodyText.contains("etecsa", ignoreCase = true) ||
          bodyText.contains("nauta", ignoreCase = true) ||
          bodyText.isNotBlank()
      return ProbeResult(
        endpoint = endpoint,
        category =
          if (looksLikeCaptiveHtml) ProbeCategory.CAPTIVE_PORTAL_CONTENT
          else ProbeCategory.UNEXPECTED_HTTP,
        httpStatus = status,
        latencyMs = latencyMs,
        detail =
          "HTTP 200 en sonda ${endpoint.expectedStatusCode} (no se acepta como Internet sin firma esperada)",
      )
    }

    return ProbeResult(
      endpoint = endpoint,
      category = ProbeCategory.UNEXPECTED_HTTP,
      httpStatus = status,
      latencyMs = latencyMs,
      detail = "Estado HTTP inesperado: $status",
    )
  }

  private fun sanitizeUrlForDisplay(rawLocation: String?): String? {
    if (rawLocation.isNullOrBlank()) return null
    return rawLocation.substringBefore('?')
  }

  fun close() {
    client.close()
  }
}
