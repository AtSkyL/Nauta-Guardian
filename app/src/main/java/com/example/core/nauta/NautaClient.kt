package com.example.core.nauta

import com.example.core.connectivity.InternetCheckResult
import com.example.core.connectivity.InternetChecker
import com.example.core.connectivity.InternetCheckerConfig
import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.plugins.cookies.cookies
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.http.Url
import java.io.IOException
import java.net.URI
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class NautaClient(
  engine: HttpClientEngine,
  private val internetChecker: InternetChecker,
  private val logger: DiagnosticLogger,
  private val config: NautaClientConfig = NautaClientConfig(),
  private val clock: () -> Long = { System.currentTimeMillis() },
) {
  private val cookieStorage = AcceptAllCookiesStorage()

  private val httpClient =
    HttpClient(engine) {
      followRedirects = false
      expectSuccess = false
      install(HttpCookies) { storage = cookieStorage }
      install(HttpTimeout) {
        connectTimeoutMillis = config.connectTimeoutMs
        requestTimeoutMillis = config.requestTimeoutMs
        socketTimeoutMillis = config.requestTimeoutMs
      }
    }

  private var lastInspectedPlan: AuthSubmissionPlan? = null
  private var lastKnownSessionInfo: NautaSessionInfo? = null
  private var lastInspectedEntryUrl: String? = null

  suspend fun inspectPortal(entryUrl: String = config.portalEntryUrl): PortalInspectionResult {
    logger.log("NautaClient", LogSeverity.INFO, "Iniciando inspección HTTP de portal: $entryUrl")
    return try {
      val chainResult = followGetWithTrace(entryUrl, config.maxRedirectsToFollow)
      val finalResponse = chainResult.finalResponse
      val finalUrl = chainResult.finalUrl
      val body = runCatching { finalResponse.bodyAsText() }.getOrDefault("")
      val parsed = HtmlPortalParser.parse(body, finalUrl)

      val loginFormIndex =
        parsed.forms.indexOfFirst { it.usernameFieldCandidate != null && it.passwordFieldCandidate != null }
      val selectedForm = if (loginFormIndex >= 0) parsed.forms[loginFormIndex] else null

      if (selectedForm != null &&
        selectedForm.actionUrl != null &&
        selectedForm.usernameFieldCandidate != null &&
        selectedForm.passwordFieldCandidate != null
      ) {
        lastInspectedPlan =
          AuthSubmissionPlan(
            targetUrl = selectedForm.actionUrl,
            httpMethod = selectedForm.method,
            usernameField = selectedForm.usernameFieldCandidate,
            passwordField = selectedForm.passwordFieldCandidate,
            extraFormFields = parsed.rawHiddenDefaultsByFormIndex[loginFormIndex].orEmpty(),
          )
      } else {
        lastInspectedPlan = null
      }
      lastInspectedEntryUrl = entryUrl

      val allCookies = collectCookieNamesOnly(finalUrl, chainResult.hops)
      val verificationStatus =
        when {
          lastInspectedPlan != null -> ProtocolVerificationStatus.OBSERVED_FORM_READY
          parsed.looksLikeActiveSessionPage ->
            ProtocolVerificationStatus.ALREADY_LOGGED_IN_OR_STATUS_PAGE
          parsed.forms.isNotEmpty() -> ProtocolVerificationStatus.OBSERVED_NO_FORM
          else -> ProtocolVerificationStatus.PENDING_LIVE_CAPTURE
        }

      val missingEvidenceNote =
        when (verificationStatus) {
          ProtocolVerificationStatus.OBSERVED_FORM_READY -> null
          ProtocolVerificationStatus.ALREADY_LOGGED_IN_OR_STATUS_PAGE ->
            "El portal muestra página de sesión activa; no expone formulario de login en este estado."
          ProtocolVerificationStatus.OBSERVED_NO_FORM ->
            "Se detectaron formularios pero no se identificaron con certeza campos usuario/contraseña."
          ProtocolVerificationStatus.PENDING_LIVE_CAPTURE ->
            "No se observó formulario de inicio de sesión. Requiere captura desde una red Wi-Fi NAUTA."
        }

      if (parsed.looksLikeActiveSessionPage) {
        lastKnownSessionInfo =
          NautaSessionInfo(
            status = SessionStatus.ACTIVE,
            elapsedSeconds = parsed.verifiedElapsedSeconds,
            remainingSeconds = parsed.verifiedRemainingSeconds,
            timeSource =
              if (parsed.verifiedRemainingSeconds != null || parsed.verifiedElapsedSeconds != null) {
                SessionTimeSource.PORTAL_VERIFIED
              } else {
                SessionTimeSource.UNAVAILABLE
              },
            note =
              if (parsed.verifiedRemainingSeconds != null) {
                "Tiempo reportado en la respuesta del portal."
              } else {
                "El portal no expuso tiempo restante verificable en la inspección HTML."
              },
          )
      }

      val report =
        PortalInspectionReport(
          entryUrl = entryUrl,
          finalUrlWithoutQuery = stripQuery(finalUrl),
          finalHttpStatus = finalResponse.status.value,
          redirectChain = chainResult.hops,
          tlsObservation =
            TlsObservation(
              isHttps = finalUrl.startsWith("https://", ignoreCase = true),
              validationEnforced = true,
              handshakeSucceeded = true,
              summary =
                if (finalUrl.startsWith("https://", ignoreCase = true)) {
                  "TLS validado estrictamente por el stack de plataforma."
                } else {
                  "Conexión sin TLS (HTTP plano)."
                },
            ),
          cookieNamesOnly = allCookies,
          forms = parsed.forms,
          detectedHints = parsed.hints,
          verificationStatus = verificationStatus,
          missingEvidenceNote = missingEvidenceNote,
          inspectedAtEpochMs = clock(),
        )

      logger.log(
        "NautaClient",
        LogSeverity.SUCCESS,
        "Inspección completada: HTTP ${report.finalHttpStatus}, estado=${verificationStatus.name}, cookies=${allCookies.size}.",
      )
      PortalInspectionResult.Success(report)
    } catch (e: SSLPeerUnverifiedException) {
      logger.log("NautaClient", LogSeverity.ERROR, "Error TLS PeerUnverified en inspección.")
      PortalInspectionResult.TlsError(
        reason = "El certificado del servidor no coincide con el host.",
        certificateIssue = e.message,
      )
    } catch (e: SSLHandshakeException) {
      logger.log("NautaClient", LogSeverity.ERROR, "Error TLS Handshake en inspección.")
      PortalInspectionResult.TlsError(
        reason = "Fallo durante el handshake TLS.",
        certificateIssue = e.message,
      )
    } catch (e: SSLException) {
      logger.log("NautaClient", LogSeverity.ERROR, "Error TLS en inspección.")
      PortalInspectionResult.TlsError(
        reason = "Excepción TLS durante conexión al portal.",
        certificateIssue = e.message,
      )
    } catch (e: IOException) {
      logger.log("NautaClient", LogSeverity.ERROR, "Portal inaccesible: ${e.javaClass.simpleName}")
      PortalInspectionResult.NetworkError(
        causeType = e.javaClass.simpleName,
        message = "No se pudo contactar con el portal (${e.message ?: "error de red"}).",
      )
    } catch (e: Exception) {
      logger.log("NautaClient", LogSeverity.ERROR, "Fallo inesperado inspeccionando portal: ${e.javaClass.simpleName}")
      PortalInspectionResult.NetworkError(
        causeType = e.javaClass.simpleName,
        message = e.message ?: "Error desconocido al inspeccionar el portal.",
      )
    }
  }

  suspend fun authenticate(
    username: String,
    password: String,
    planOverride: AuthSubmissionPlan? = null,
    internetCheckConfig: InternetCheckerConfig = InternetCheckerConfig(),
  ): NautaAuthResult {
    if (username.isBlank() || password.isBlank()) {
      return NautaAuthResult.InvalidCredentials("Usuario y contraseña no pueden estar vacíos.")
    }

    val plan = planOverride ?: lastInspectedPlan
    if (plan == null) {
      val message =
        "Protocolo pendiente de verificación en vivo: ejecute primero 'Inspeccionar Portal' conectado a NAUTA para capturar la URL, método y campos reales del formulario."
      logger.log("NautaClient", LogSeverity.WARNING, message)
      return NautaAuthResult.ProtocolNotVerified(message)
    }

    logger.registerSecret(password)
    return try {
      logger.log(
        "NautaClient",
        LogSeverity.INFO,
        "Enviando autenticación ${plan.httpMethod} a ${stripQuery(plan.targetUrl)} (campos: ${plan.usernameField}, ${plan.passwordField}).",
      )

      val submitResponse = executeSubmission(plan, username, password)
      val followed = followAfterSubmissionIfRedirect(submitResponse, plan.targetUrl)
      val statusCode = followed.finalResponse.status.value
      val bodyText = runCatching { followed.finalResponse.bodyAsText() }.getOrDefault("")
      val parsed = HtmlPortalParser.parse(bodyText, followed.finalUrl)

      // Check explicit rejection first
      if (parsed.looksLikeLoginRejected) {
        logger.log("NautaClient", LogSeverity.WARNING, "Portal rechazó credenciales (HTTP $statusCode).")
        return NautaAuthResult.InvalidCredentials(
          parsed.rejectedReason ?: "El portal rechazó las credenciales proporcionadas.",
        )
      }

      // Always verify actual Internet connectivity after portal submission — NEVER trust HTTP 200 alone.
      val postCheck = internetChecker.check(internetCheckConfig)
      val internetVerified = postCheck is InternetCheckResult.InternetAvailable

      val sessionInfo =
        NautaSessionInfo(
          status =
            when {
              parsed.looksLikeActiveSessionPage || internetVerified -> SessionStatus.ACTIVE
              else -> SessionStatus.UNKNOWN
            },
          elapsedSeconds = parsed.verifiedElapsedSeconds,
          remainingSeconds = parsed.verifiedRemainingSeconds,
          timeSource =
            if (parsed.verifiedRemainingSeconds != null || parsed.verifiedElapsedSeconds != null) {
              SessionTimeSource.PORTAL_VERIFIED
            } else {
              SessionTimeSource.UNAVAILABLE
            },
          note =
            if (parsed.verifiedRemainingSeconds != null) {
              "Duración verificada directamente desde la respuesta del portal."
            } else {
              "El portal no devolvió tiempo restante verificable en esta respuesta."
            },
        )
      lastKnownSessionInfo = sessionInfo

      if (parsed.looksLikeActiveSessionPage && !internetVerified) {
        logger.log(
          "NautaClient",
          LogSeverity.WARNING,
          "El portal sugiere sesión activa, pero la sonda externa aún no confirma Internet ($statusCode).",
        )
        return NautaAuthResult.SessionAlreadyActive(
          verifiedInternet = false,
          postAuthCheck = postCheck,
          sessionInfo = sessionInfo,
        )
      }

      if (internetVerified) {
        logger.log(
          "NautaClient",
          LogSeverity.SUCCESS,
          "Autenticación HTTP completada y verificada con acceso real a Internet.",
        )
        return NautaAuthResult.Authenticated(
          verifiedInternet = true,
          postAuthCheck = postCheck,
          sessionInfo = sessionInfo,
          redirectTarget = stripQuery(followed.finalUrl),
        )
      }

      // HTTP 200 without confirmed internet and without clear rejection -> UnexpectedResponse!
      val summary =
        "HTTP $statusCode recibido, pero las sondas de Internet devolvieron ${postCheck::class.simpleName}. No se declara éxito sin tráfico externo real."
      logger.log("NautaClient", LogSeverity.WARNING, summary)
      NautaAuthResult.UnexpectedResponse(httpStatus = statusCode, diagnosticSummary = summary)
    } catch (e: SSLPeerUnverifiedException) {
      logger.log("NautaClient", LogSeverity.ERROR, "Fallo TLS (certificado no verificado) en auth.")
      NautaAuthResult.TlsError(
        reason = "Certificado TLS inválido o no coincide con el host.",
        certificateIssue = e.message,
      )
    } catch (e: SSLHandshakeException) {
      logger.log("NautaClient", LogSeverity.ERROR, "Fallo TLS handshake en auth.")
      NautaAuthResult.TlsError(
        reason = "Fallo en handshake TLS.",
        certificateIssue = e.message,
      )
    } catch (e: SSLException) {
      logger.log("NautaClient", LogSeverity.ERROR, "Excepción TLS en auth.")
      NautaAuthResult.TlsError(
        reason = "Error TLS durante envío de credenciales.",
        certificateIssue = e.message,
      )
    } catch (e: IOException) {
      logger.log("NautaClient", LogSeverity.ERROR, "Error de red en auth: ${e.javaClass.simpleName}")
      NautaAuthResult.NetworkError(
        causeType = e.javaClass.simpleName,
        message = "Error de comunicación de red: ${e.message ?: "desconocido"}",
      )
    } catch (e: Exception) {
      logger.log("NautaClient", LogSeverity.ERROR, "Error inesperado en auth: ${e.javaClass.simpleName}")
      NautaAuthResult.NetworkError(
        causeType = e.javaClass.simpleName,
        message = e.message ?: "Error inesperado durante la autenticación.",
      )
    } finally {
      logger.unregisterSecret(password)
    }
  }

  suspend fun querySessionStatus(): SessionQueryResult {
    val cached = lastKnownSessionInfo
    if (cached != null && cached.timeSource == SessionTimeSource.PORTAL_VERIFIED) {
      return SessionQueryResult.StatusRetrieved(cached)
    }
    return SessionQueryResult.UnsupportedOrPendingVerification(
      reason =
        "Endpoint de consulta de tiempo restante pendiente de verificación contra el portal real en vivo. " +
          "De acuerdo con el alcance de Fase 1, no se infiere ni estima una duración fija.",
    )
  }

  private suspend fun executeSubmission(
    plan: AuthSubmissionPlan,
    username: String,
    password: String,
  ): HttpResponse {
    return if (plan.httpMethod.equals("GET", ignoreCase = true)) {
      httpClient.get(plan.targetUrl) {
        plan.extraFormFields.forEach { (k, v) -> parameter(k, v) }
        parameter(plan.usernameField, username)
        parameter(plan.passwordField, password)
      }
    } else {
      val formParams =
        Parameters.build {
          plan.extraFormFields.forEach { (k, v) -> append(k, v) }
          append(plan.usernameField, username)
          append(plan.passwordField, password)
        }
      httpClient.submitForm(url = plan.targetUrl, formParameters = formParams)
    }
  }

  private data class FollowChainResult(
    val finalResponse: HttpResponse,
    val finalUrl: String,
    val hops: List<RedirectHop>,
  )

  private suspend fun followGetWithTrace(startUrl: String, maxHops: Int): FollowChainResult {
    var currentUrl = startUrl
    val hops = mutableListOf<RedirectHop>()
    var response = httpClient.get(currentUrl)
    var step = 0

    while (response.status.value in 300..399 && step < maxHops) {
      step++
      val location = response.headers[HttpHeaders.Location]
      val resolvedNext = location?.let { resolveRelativeUrl(currentUrl, it) }
      val setCookieNames = extractSetCookieNames(response)
      hops.add(
        RedirectHop(
          step = step,
          urlWithoutQuery = stripQuery(currentUrl),
          statusCode = response.status.value,
          locationWithoutQuery = resolvedNext?.let(::stripQuery),
          cookieNamesReceived = setCookieNames,
        )
      )
      if (resolvedNext == null) break
      currentUrl = resolvedNext
      response = httpClient.get(currentUrl)
    }

    return FollowChainResult(finalResponse = response, finalUrl = currentUrl, hops = hops)
  }

  private suspend fun followAfterSubmissionIfRedirect(
    initialResponse: HttpResponse,
    initialUrl: String,
  ): FollowChainResult {
    var currentUrl = initialUrl
    var response = initialResponse
    val hops = mutableListOf<RedirectHop>()
    var step = 0
    while (response.status.value in 300..399 && step < config.maxRedirectsToFollow) {
      step++
      val location = response.headers[HttpHeaders.Location] ?: break
      val resolvedNext = resolveRelativeUrl(currentUrl, location)
      hops.add(
        RedirectHop(
          step = step,
          urlWithoutQuery = stripQuery(currentUrl),
          statusCode = response.status.value,
          locationWithoutQuery = stripQuery(resolvedNext),
          cookieNamesReceived = extractSetCookieNames(response),
        )
      )
      currentUrl = resolvedNext
      response = httpClient.get(currentUrl)
    }
    return FollowChainResult(finalResponse = response, finalUrl = currentUrl, hops = hops)
  }

  private suspend fun collectCookieNamesOnly(
    finalUrl: String,
    hops: List<RedirectHop>,
  ): List<String> {
    val storedNames =
      runCatching { cookieStorage.get(Url(finalUrl)).map { it.name } }.getOrDefault(emptyList())
    val hopNames = hops.flatMap { it.cookieNamesReceived }
    return (storedNames + hopNames).distinct()
  }

  private fun extractSetCookieNames(response: HttpResponse): List<String> {
    return response.headers.getAll(HttpHeaders.SetCookie)
      .orEmpty()
      .mapNotNull { header -> header.substringBefore('=').trim().takeIf { it.isNotEmpty() } }
      .distinct()
  }

  private fun resolveRelativeUrl(baseUrl: String, location: String): String {
    return runCatching { URI(baseUrl).resolve(location).toString() }.getOrElse { location }
  }

  private fun stripQuery(url: String): String = url.substringBefore('?')

  fun close() {
    httpClient.close()
  }
}
