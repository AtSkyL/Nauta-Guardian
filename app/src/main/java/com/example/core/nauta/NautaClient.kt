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
import io.ktor.client.plugins.cookies.CookiesStorage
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex

class NautaClient(
  engine: HttpClientEngine,
  private val internetChecker: InternetChecker,
  private val logger: DiagnosticLogger,
  private val config: NautaClientConfig = NautaClientConfig(),
  private val cookieStorage: CookiesStorage = AcceptAllCookiesStorage(),
  private val clock: () -> Long = { System.currentTimeMillis() },
) {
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

  private val authMutex = Mutex()
  private var lastAuthAttemptEpochMs: Long? = null
  private var lastInspectedPlan: AuthSubmissionPlan? = null
  private var lastDataSession: DataSession? = null
  private var lastInspectedEntryUrl: String? = null

  fun currentDataSession(): DataSession? = lastDataSession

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
      lastDataSession =
        DataSession(
          portalEntryUrl = entryUrl,
          loginActionUrl = selectedForm?.actionUrl,
          queryEndpointCandidate = parsed.queryEndpointCandidate,
          capturedAtEpochMs = clock(),
          observedCookieNames = allCookies,
          capturedFields = parsed.observedParameters,
        )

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

  /**
   * Evalúa primero la máquina de estados y únicamente permite reautenticación automática
   * cuando el estado es EXPIRED_VERIFIED (con guardia de concurrencia y cooldown).
   */
  suspend fun attemptAutoReauthIfAllowed(
    username: String,
    password: String,
    planOverride: AuthSubmissionPlan? = null,
    internetCheckConfig: InternetCheckerConfig = InternetCheckerConfig(),
  ): NautaAuthResult {
    if (authMutex.isLocked) {
      return NautaAuthResult.DuplicateOrBlocked(
        "Autenticación ya en curso; petición automática simultánea bloqueada.",
      )
    }

    val now = clock()
    val previousAttempt = lastAuthAttemptEpochMs
    if (previousAttempt != null && now - previousAttempt < config.duplicateAuthCooldownMs) {
      return NautaAuthResult.DuplicateOrBlocked(
        "Ventana anti-duplicados activa (${config.duplicateAuthCooldownMs}ms); se evita reautenticación repetida.",
      )
    }

    return when (val sessionResult = querySessionStatus(internetCheckConfig)) {
      is SessionQueryResult.TlsError ->
        NautaAuthResult.TlsError(reason = sessionResult.reason, certificateIssue = null)
      is SessionQueryResult.StatusEvaluated -> {
        val info = sessionResult.info
        if (info.state == NautaSessionState.EXPIRED_VERIFIED &&
          info.autoReauthDecision == AutoReauthDecision.ALLOWED_EXPIRED_VERIFIED
        ) {
          authenticate(
            username = username,
            password = password,
            planOverride = planOverride,
            internetCheckConfig = internetCheckConfig,
          )
        } else {
          val reason =
            "Reautenticación automática bloqueada (estado=${info.state.name}, decisión=${info.autoReauthDecision.name})."
          logger.log("NautaClient", LogSeverity.INFO, reason)
          NautaAuthResult.DuplicateOrBlocked(reason)
        }
      }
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

    if (!authMutex.tryLock()) {
      val reason = "Autenticación ya en curso; petición simultánea bloqueada."
      logger.log("NautaClient", LogSeverity.WARNING, reason)
      return NautaAuthResult.DuplicateOrBlocked(reason)
    }

    logger.registerSecret(password)
    return try {
      lastAuthAttemptEpochMs = clock()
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

      if (parsed.looksLikeLoginRejected) {
        logger.log("NautaClient", LogSeverity.WARNING, "Portal rechazó credenciales (HTTP $statusCode).")
        return NautaAuthResult.InvalidCredentials(
          parsed.rejectedReason ?: "El portal rechazó las credenciales proporcionadas.",
        )
      }

      val postCheck = internetChecker.check(internetCheckConfig)
      val connectivity = NautaSessionStateMachine.mapConnectivityOutcome(postCheck)
      val internetVerified = postCheck is InternetCheckResult.InternetAvailable

      val updatedCookies = collectCookieNamesOnly(followed.finalUrl, followed.hops)
      val mergedFields =
        linkedMapOf<String, CapturedProtocolField>().apply {
          lastDataSession?.capturedFields?.let { putAll(it) }
          putAll(parsed.observedParameters)
        }
      val dataSession =
        DataSession(
          portalEntryUrl = lastInspectedEntryUrl ?: config.portalEntryUrl,
          loginActionUrl = plan.targetUrl,
          queryEndpointCandidate = parsed.queryEndpointCandidate ?: lastDataSession?.queryEndpointCandidate,
          capturedAtEpochMs = clock(),
          observedCookieNames = updatedCookies,
          capturedFields = mergedFields,
        )
      lastDataSession = dataSession

      val portalProbe =
        when {
          parsed.looksLikeSessionExpiredPage ->
            PortalQueryProbe(
              outcome = PortalQueryOutcome.EXPIRED_CONFIRMED,
              remainingTime = RemainingTimeResult.Unavailable("La respuesta indica sesión expirada."),
              protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
              detail = "Respuesta HTML indica sesión expirada",
            )
          parsed.looksLikeActiveSessionPage ->
            PortalQueryProbe(
              outcome = PortalQueryOutcome.ACTIVE_CONFIRMED,
              remainingTime =
                parsed.verifiedRemainingSeconds?.let { seconds ->
                  RemainingTimeResult.Confirmed(seconds, "HTML post-login del portal")
                } ?: RemainingTimeResult.Unavailable("El portal no expuso tiempo restante en esta respuesta."),
              protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
              detail = "Respuesta HTML confirma sesión activa",
            )
          else ->
            PortalQueryProbe(
              outcome = PortalQueryOutcome.UNAVAILABLE_OR_PENDING,
              remainingTime =
                parsed.verifiedRemainingSeconds?.let { seconds ->
                  RemainingTimeResult.Confirmed(seconds, "HTML post-login del portal")
                } ?: RemainingTimeResult.Unavailable("El portal no devolvió confirmación explícita de sesión ni tiempo restante."),
              protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
              detail = "Sin confirmación explícita del portal tras el envío",
            )
        }

      val sessionInfo =
        NautaSessionStateMachine.evaluate(
          connectivity = connectivity,
          portalProbe = portalProbe,
          authInProgressOrCooldown = false,
        )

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
          dataSession = dataSession,
        )
      }

      if (internetVerified) {
        logger.log(
          "NautaClient",
          LogSeverity.SUCCESS,
          "Autenticación HTTP completada con conectividad 204 verificada (estado sesión: ${sessionInfo.state.name}).",
        )
        return NautaAuthResult.Authenticated(
          verifiedInternet = true,
          postAuthCheck = postCheck,
          sessionInfo = sessionInfo,
          dataSession = dataSession,
          redirectTarget = stripQuery(followed.finalUrl),
        )
      }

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
      authMutex.unlock()
    }
  }

  suspend fun querySessionStatus(
    internetCheckConfig: InternetCheckerConfig = InternetCheckerConfig(),
  ): SessionQueryResult {
    val connectivityResult = internetChecker.check(internetCheckConfig)
    val connectivity = NautaSessionStateMachine.mapConnectivityOutcome(connectivityResult)
    val queryEndpoint =
      config.experimentalQueryEndpoint ?: lastDataSession?.queryEndpointCandidate

    val portalProbe =
      if (queryEndpoint == null) {
        PortalQueryProbe(
          outcome = PortalQueryOutcome.UNAVAILABLE_OR_PENDING,
          remainingTime =
            RemainingTimeResult.Unavailable(
              "Endpoint de consulta pendiente de verificación en vivo; no se estiman valores locales.",
            ),
          protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
          detail = "Sin endpoint de consulta verificado",
          attemptsMade = 0,
        )
      } else {
        try {
          probeQueryEndpointWithRetries(queryEndpoint)
        } catch (e: SSLException) {
          logger.log("NautaClient", LogSeverity.ERROR, "Error TLS consultando estado de sesión.")
          return SessionQueryResult.TlsError(
            reason = e.message ?: "Error TLS al consultar el portal.",
          )
        }
      }

    val cooldownActive =
      authMutex.isLocked ||
        lastAuthAttemptEpochMs?.let { clock() - it < config.duplicateAuthCooldownMs } == true

    val evaluated =
      NautaSessionStateMachine.evaluate(
        connectivity = connectivity,
        portalProbe = portalProbe,
        authInProgressOrCooldown = cooldownActive,
      )

    logger.log(
      "NautaClient",
      when (evaluated.state) {
        NautaSessionState.ACTIVE_VERIFIED -> LogSeverity.SUCCESS
        NautaSessionState.INTERNET_AVAILABLE_SESSION_UNVERIFIED -> LogSeverity.INFO
        NautaSessionState.EXPIRED_VERIFIED -> LogSeverity.WARNING
        NautaSessionState.INCONCLUSIVE -> LogSeverity.WARNING
      },
      "Evaluación sesión: state=${evaluated.state.name}, conectividad=${evaluated.connectivityOutcome.name}, protocolo=${evaluated.protocolVerification.name}, intentos=${evaluated.queryAttemptsMade}.",
    )

    return SessionQueryResult.StatusEvaluated(
      info = evaluated,
      dataSessionSummary = lastDataSession,
    )
  }

  private suspend fun probeQueryEndpointWithRetries(queryEndpoint: String): PortalQueryProbe {
    val totalAttempts = 1 + config.maxSessionQueryRetries.coerceIn(0, 3)
    var lastProbe: PortalQueryProbe? = null

    for (attempt in 1..totalAttempts) {
      val probe = executeSingleQueryAttempt(queryEndpoint, attempt)
      lastProbe = probe
      if (probe.outcome != PortalQueryOutcome.TIMEOUT_OR_NETWORK_ERROR) {
        return probe
      }
      if (attempt < totalAttempts && config.sessionQueryRetryDelayMs > 0L) {
        delay(config.sessionQueryRetryDelayMs)
      }
    }

    return lastProbe ?: PortalQueryProbe(
      outcome = PortalQueryOutcome.TIMEOUT_OR_NETWORK_ERROR,
      remainingTime = RemainingTimeResult.Unavailable("No se pudo obtener respuesta del endpoint de consulta."),
      protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
      detail = "Sin respuesta tras $totalAttempts intento(s)",
      attemptsMade = totalAttempts,
    )
  }

  private suspend fun executeSingleQueryAttempt(
    queryEndpoint: String,
    attempt: Int,
  ): PortalQueryProbe {
    return try {
      val response =
        httpClient.get(queryEndpoint) {
          lastDataSession?.capturedFields?.forEach { (k, field) ->
            parameter(k, field.value)
          }
        }
      val status = response.status.value
      val body = runCatching { response.bodyAsText() }.getOrDefault("")
      val parsed = HtmlPortalParser.parse(body, queryEndpoint)
      val hasLoginForm = parsed.forms.any { it.passwordFieldCandidate != null }

      when {
        status in 300..399 ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.EXPIRED_CONFIRMED,
            remainingTime = RemainingTimeResult.Unavailable("Redirección HTTP $status desde consulta de sesión."),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "Redirección HTTP $status al portal de acceso",
            attemptsMade = attempt,
          )
        parsed.looksLikeSessionExpiredPage || hasLoginForm ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.EXPIRED_CONFIRMED,
            remainingTime = RemainingTimeResult.Unavailable("El portal indicó sesión expirada o devolvió formulario de login."),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "Portal confirma expiración o solicita nueva autenticación",
            attemptsMade = attempt,
          )
        parsed.verifiedRemainingSeconds != null ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.ACTIVE_CONFIRMED,
            remainingTime =
              RemainingTimeResult.Confirmed(
                remainingSeconds = parsed.verifiedRemainingSeconds,
                portalSource = "Respuesta experimental de ${stripQuery(queryEndpoint)}",
              ),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "Tiempo restante reportado por el endpoint",
            attemptsMade = attempt,
          )
        parsed.looksLikeActiveSessionPage ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.ACTIVE_CONFIRMED,
            remainingTime = RemainingTimeResult.Unavailable("Sesión activa reportada sin valor numérico de tiempo restante."),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "Sesión activa confirmada sin contador legible",
            attemptsMade = attempt,
          )
        status >= 500 || status == 404 || status == 400 ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.TIMEOUT_OR_NETWORK_ERROR,
            remainingTime = RemainingTimeResult.Unavailable("HTTP $status en endpoint de consulta."),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "HTTP $status en endpoint de consulta",
            attemptsMade = attempt,
          )
        else ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.UNEXPECTED_OR_CONTRADICTORY,
            remainingTime = RemainingTimeResult.Unavailable("Respuesta inesperada HTTP $status."),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "Respuesta ambigua HTTP $status",
            attemptsMade = attempt,
          )
      }
    } catch (e: SSLException) {
      throw e
    } catch (e: IOException) {
      PortalQueryProbe(
        outcome = PortalQueryOutcome.TIMEOUT_OR_NETWORK_ERROR,
        remainingTime = RemainingTimeResult.Unavailable("Error de red/timeout (${e.javaClass.simpleName})."),
        protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
        detail = "Timeout o error de red: ${e.javaClass.simpleName}",
        attemptsMade = attempt,
      )
    } catch (e: Exception) {
      PortalQueryProbe(
        outcome = PortalQueryOutcome.UNEXPECTED_OR_CONTRADICTORY,
        remainingTime = RemainingTimeResult.Unavailable("Error inesperado (${e.javaClass.simpleName})."),
        protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
        detail = e.javaClass.simpleName,
        attemptsMade = attempt,
      )
    }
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
