package com.example.core.connectivity

import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import java.io.IOException
import java.net.ConnectException
import java.net.DatagramSocket
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import okhttp3.ConnectionPool
import okhttp3.Dns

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
  val resolvedAddresses: List<String> = emptyList(),
)

sealed class InternetCheckResult {
  abstract val probes: List<ProbeResult>
  abstract val checkedAtEpochMs: Long
  abstract val dnsServerUsed: String?

  data class InternetAvailable(
    override val probes: List<ProbeResult>,
    override val checkedAtEpochMs: Long,
    val confirmedEndpointCount: Int,
    override val dnsServerUsed: String? = null,
  ) : InternetCheckResult()

  data class CaptivePortalDetected(
    override val probes: List<ProbeResult>,
    override val checkedAtEpochMs: Long,
    val portalTarget: String?,
    val evidence: String,
    override val dnsServerUsed: String? = null,
  ) : InternetCheckResult()

  data class NoInternet(
    override val probes: List<ProbeResult>,
    override val checkedAtEpochMs: Long,
    val reason: String,
    override val dnsServerUsed: String? = null,
  ) : InternetCheckResult()

  data class Inconclusive(
    override val probes: List<ProbeResult>,
    override val checkedAtEpochMs: Long,
    val reason: String,
    override val dnsServerUsed: String? = null,
  ) : InternetCheckResult()
}

data class InternetCheckerConfig(
  val endpoints: List<ProbeEndpoint> = defaultEndpoints(),
  val connectTimeoutMs: Long = 3_500L,
  val requestTimeoutMs: Long = 4_500L,
  val maxRetriesPerEndpoint: Int = 1,
  val retryDelayMs: Long = 300L,
  val customDnsServer: String? = null,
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
  private val dnsSocketBinder: ((DatagramSocket) -> Unit)? = null,
  private val customDnsEngineFactory: ((Dns) -> HttpClientEngine)? = null,
) {
  private val defaultClient = buildClient(engine, connectTimeoutMs = 4_000L, requestTimeoutMs = 5_000L)

  private fun buildClient(
    engine: HttpClientEngine,
    connectTimeoutMs: Long,
    requestTimeoutMs: Long,
  ): HttpClient =
    HttpClient(engine) {
      followRedirects = false
      expectSuccess = false
      install(HttpTimeout) {
        connectTimeoutMillis = connectTimeoutMs
        requestTimeoutMillis = requestTimeoutMs
        socketTimeoutMillis = connectTimeoutMs
      }
    }

  suspend fun check(config: InternetCheckerConfig = InternetCheckerConfig()): InternetCheckResult {
    val endpoints = config.endpoints
    if (endpoints.isEmpty()) {
      return InternetCheckResult.Inconclusive(
        probes = emptyList(),
        checkedAtEpochMs = clock(),
        reason = "No hay endpoints de comprobación configurados.",
        dnsServerUsed = config.customDnsServer?.trim()?.takeIf { it.isNotEmpty() },
      )
    }

    val rawCustomDns = config.customDnsServer?.trim()?.takeIf { it.isNotEmpty() }
    var customDnsResolver: CustomUdpDns? = null
    var temporaryClient: HttpClient? = null
    val dnsLabel: String?

    if (rawCustomDns != null) {
      val parsedEndpoint = CustomUdpDns.parseDnsServerEndpoint(rawCustomDns)
      if (parsedEndpoint == null) {
        val reason =
          "Servidor DNS personalizado inválido: '$rawCustomDns'. Usa una IP IPv4 o IPv6 válida (ej. 1.1.1.1 o 8.8.8.8:53)."
        logger.log("InternetChecker", LogSeverity.ERROR, reason)
        return InternetCheckResult.Inconclusive(
          probes = emptyList(),
          checkedAtEpochMs = clock(),
          reason = reason,
          dnsServerUsed = rawCustomDns,
        )
      }
      dnsLabel = parsedEndpoint.displayLabel()
      val resolver =
        CustomUdpDns(
          endpoint = parsedEndpoint,
          socketBinder = dnsSocketBinder,
          logger = logger,
        )
      customDnsResolver = resolver
      val customEngine =
        customDnsEngineFactory?.invoke(resolver)
          ?: OkHttp.create {
            config {
              connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
              dns(resolver)
            }
          }
      temporaryClient =
        buildClient(
          engine = customEngine,
          connectTimeoutMs = config.connectTimeoutMs,
          requestTimeoutMs = config.requestTimeoutMs,
        )
    } else {
      dnsLabel = null
    }

    val activeClient = temporaryClient ?: defaultClient
    val results =
      try {
        endpoints.map { endpoint ->
          probeWithRetry(
            httpClient = activeClient,
            endpoint = endpoint,
            config = config,
            customDns = customDnsResolver,
          )
        }
      } finally {
        temporaryClient?.close()
      }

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
            dnsServerUsed = dnsLabel,
          )
        }
        reachableCount >= 1 && captiveProbe == null -> {
          InternetCheckResult.InternetAvailable(
            probes = results,
            checkedAtEpochMs = clock(),
            confirmedEndpointCount = reachableCount,
            dnsServerUsed = dnsLabel,
          )
        }
        captiveProbe != null && reachableCount >= 1 -> {
          InternetCheckResult.Inconclusive(
            probes = results,
            checkedAtEpochMs = clock(),
            reason =
              "Respuesta mixta: $reachableCount endpoint(s) reachable y posible portal en ${captiveProbe.endpoint.id}.",
            dnsServerUsed = dnsLabel,
          )
        }
        tlsFailure != null && reachableCount == 0 -> {
          InternetCheckResult.CaptivePortalDetected(
            probes = results,
            checkedAtEpochMs = clock(),
            portalTarget = null,
            evidence = "Intercepción o error TLS al verificar Internet: ${tlsFailure.detail}",
            dnsServerUsed = dnsLabel,
          )
        }
        networkFailures == results.size -> {
          InternetCheckResult.NoInternet(
            probes = results,
            checkedAtEpochMs = clock(),
            reason = results.firstOrNull()?.detail ?: "Todos los endpoints fallaron por red.",
            dnsServerUsed = dnsLabel,
          )
        }
        else -> {
          InternetCheckResult.Inconclusive(
            probes = results,
            checkedAtEpochMs = clock(),
            reason = "Ningún endpoint confirmó conectividad ni redirección inequívoca.",
            dnsServerUsed = dnsLabel,
          )
        }
      }

    val dnsNote = dnsLabel?.let { " [DNS $it]" } ?: ""
    val resultLabel =
      when (aggregated) {
        is InternetCheckResult.InternetAvailable -> "InternetAvailable"
        is InternetCheckResult.CaptivePortalDetected -> "CaptivePortalDetected"
        is InternetCheckResult.NoInternet -> "NoInternet"
        is InternetCheckResult.Inconclusive -> "Inconclusive"
      }
    val detailNote =
      when (aggregated) {
        is InternetCheckResult.InternetAvailable ->
          " (${aggregated.confirmedEndpointCount}/${results.size} sondas 204)"
        is InternetCheckResult.CaptivePortalDetected ->
          " (${results.size} sondas • ${aggregated.evidence})"
        is InternetCheckResult.NoInternet ->
          " (${results.size} sondas • ${aggregated.reason})"
        is InternetCheckResult.Inconclusive ->
          " (${results.size} sondas • ${aggregated.reason})"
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
      message = "Resultado conectividad$dnsNote: $resultLabel$detailNote.",
    )
    return aggregated
  }

  private suspend fun probeWithRetry(
    httpClient: HttpClient,
    endpoint: ProbeEndpoint,
    config: InternetCheckerConfig,
    customDns: CustomUdpDns?,
  ): ProbeResult {
    var lastResult: ProbeResult? = null
    val totalAttempts = 1 + config.maxRetriesPerEndpoint.coerceIn(0, 2)
    for (attempt in 1..totalAttempts) {
      val result = probeOnce(httpClient, endpoint, config, customDns)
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
    httpClient: HttpClient,
    endpoint: ProbeEndpoint,
    config: InternetCheckerConfig,
    customDns: CustomUdpDns?,
  ): ProbeResult {
    val started = clock()
    val host = runCatching { URI(endpoint.url).host }.getOrNull().orEmpty()
    val resolvedIps = {
      if (host.isNotBlank()) customDns?.resolvedAddressesForHost(host).orEmpty() else emptyList()
    }
    return try {
      val response: HttpResponse =
        httpClient.get(endpoint.url) {
          headers.append(HttpHeaders.CacheControl, "no-store, no-cache")
          headers.append(HttpHeaders.Connection, "close")
        }
      val latency = (clock() - started).coerceAtLeast(0L)
      classifyResponse(endpoint, response, latency, resolvedIps())
    } catch (e: SSLPeerUnverifiedException) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.TLS_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = "Certificado TLS no coincide (posible intercepción): ${e.message ?: "SSLPeerUnverified"}",
        resolvedAddresses = resolvedIps(),
      )
    } catch (e: SSLHandshakeException) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.TLS_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = "Fallo en handshake TLS: ${e.message ?: "SSLHandshakeException"}",
        resolvedAddresses = resolvedIps(),
      )
    } catch (e: SSLException) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.TLS_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = "Error TLS: ${e.message ?: "SSLException"}",
        resolvedAddresses = resolvedIps(),
      )
    } catch (e: UnknownHostException) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.NETWORK_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = e.message?.takeIf { it.isNotBlank() } ?: "DNS no resuelto para ${endpoint.id}",
        resolvedAddresses = resolvedIps(),
      )
    } catch (e: HttpRequestTimeoutException) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.NETWORK_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = "Timeout de petición tras ${config.requestTimeoutMs}ms",
        resolvedAddresses = resolvedIps(),
      )
    } catch (e: SocketTimeoutException) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.NETWORK_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = "Timeout tras ${config.requestTimeoutMs}ms",
        resolvedAddresses = resolvedIps(),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: IOException) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.NETWORK_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = describeNetworkError("Error E/S", e),
        resolvedAddresses = resolvedIps(),
      )
    } catch (e: Exception) {
      ProbeResult(
        endpoint = endpoint,
        category = ProbeCategory.NETWORK_FAILURE,
        httpStatus = null,
        latencyMs = (clock() - started).coerceAtLeast(0L),
        detail = describeNetworkError("Fallo de conexión", e),
        resolvedAddresses = resolvedIps(),
      )
    }
  }

  private fun describeNetworkError(prefix: String, error: Throwable): String {
    val label =
      when (error) {
        is ConnectException -> "ConnectException"
        is NoRouteToHostException -> "NoRouteToHostException"
        is UnknownHostException -> "UnknownHostException"
        is SocketTimeoutException -> "SocketTimeoutException"
        is HttpRequestTimeoutException -> "HttpRequestTimeoutException"
        is SocketException -> "SocketException"
        else -> {
          val rawName = error.javaClass.simpleName.orEmpty()
          // Avoid leaking tiny R8-obfuscated class tokens without context
          if (rawName.length <= 3) "IO" else rawName
        }
      }
    val msg =
      error.message
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.take(100)
    return if (msg != null) "$prefix: $label ($msg)" else "$prefix: $label"
  }

  private suspend fun classifyResponse(
    endpoint: ProbeEndpoint,
    response: HttpResponse,
    latencyMs: Long,
    resolvedAddresses: List<String>,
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
        resolvedAddresses = resolvedAddresses,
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
          resolvedAddresses = resolvedAddresses,
        )
      } else {
        ProbeResult(
          endpoint = endpoint,
          category = ProbeCategory.CAPTIVE_PORTAL_CONTENT,
          httpStatus = status,
          latencyMs = latencyMs,
          detail = "HTTP $status con cuerpo inesperado (${bodyText.length} bytes)",
          resolvedAddresses = resolvedAddresses,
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
        resolvedAddresses = resolvedAddresses,
      )
    }

    return ProbeResult(
      endpoint = endpoint,
      category = ProbeCategory.UNEXPECTED_HTTP,
      httpStatus = status,
      latencyMs = latencyMs,
      detail = "Estado HTTP inesperado: $status",
      resolvedAddresses = resolvedAddresses,
    )
  }

  private fun sanitizeUrlForDisplay(rawLocation: String?): String? {
    if (rawLocation.isNullOrBlank()) return null
    return rawLocation.substringBefore('?')
  }

  fun close() {
    defaultClient.close()
  }
}
