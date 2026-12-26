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
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.http.Url
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.URI
import java.security.cert.CertificateException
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
  private var lastVerifiedDataSession: DataSession? = null
  private var lastInspectedEntryUrl: String? = null
  private var lastTransientUsername: String? = null

  fun currentDataSession(): DataSession? = lastDataSession

  fun lastVerifiedDataSession(): DataSession? = lastVerifiedDataSession

  suspend fun inspectPortalWithCaptiveDiscovery(
    fallbackEntryUrl: String = config.portalEntryUrl,
    triggerUrl: String = config.captiveHttpTriggerUrl,
  ): PortalInspectionResult {
    logger.log(
      "NautaClient",
      LogSeverity.INFO,
      "Iniciando descubrimiento por redirección cautiva HTTP: $triggerUrl",
    )
    return try {
      val response = httpClient.get(triggerUrl)
      val status = response.status.value
      when {
        status in 300..399 -> {
          val rawLocation = response.headers[HttpHeaders.Location]?.trim()
          val resolved = rawLocation?.let { resolveRelativeUrl(triggerUrl, it) }
          if (!resolved.isNullOrEmpty() && resolved.startsWith("https://", ignoreCase = true)) {
            val paramNames = extractQueryParamNames(resolved)
            val note =
              "Redirección HTTP $status desde $triggerUrl -> ${stripQuery(resolved)} (params=[${paramNames.joinToString()}])."
            logger.log(
              "NautaClient",
              LogSeverity.INFO,
              "Redirección cautiva HTTP ($status) capturada hacia ${stripQuery(resolved)} con params=[${paramNames.joinToString()}].",
            )
            inspectPortal(
              entryUrl = resolved,
              discoveryMode = PortalDiscoveryMode.HTTP_CAPTIVE_REDIRECT,
              captiveDiscoveryNote = note,
            )
          } else {
            val note =
              if (resolved.isNullOrEmpty()) {
                "Respuesta HTTP $status sin cabecera Location en $triggerUrl; se usó entrada HTTPS directa."
              } else {
                "Destino cautivo no-HTTPS descartado (${stripQuery(resolved)}); se usó entrada HTTPS directa."
              }
            logger.log("NautaClient", LogSeverity.WARNING, note)
            inspectPortal(
              entryUrl = fallbackEntryUrl,
              discoveryMode = PortalDiscoveryMode.DIRECT_HTTPS,
              captiveDiscoveryNote = note,
            )
          }
        }
        status == 204 -> {
          val note =
            "Sonda HTTP $triggerUrl devolvió 204 (red ya abierta o sin intercepción cautiva); se usó entrada HTTPS directa."
          logger.log("NautaClient", LogSeverity.INFO, note)
          inspectPortal(
            entryUrl = fallbackEntryUrl,
            discoveryMode = PortalDiscoveryMode.DIRECT_HTTPS,
            captiveDiscoveryNote = note,
          )
        }
        else -> {
          val body = runCatching { response.bodyAsText() }.getOrDefault("")
          val htmlTarget = HtmlPortalParser.parse(body, triggerUrl).redirectTargetCandidate
          if (!htmlTarget.isNullOrEmpty() && htmlTarget.startsWith("https://", ignoreCase = true)) {
            val paramNames = extractQueryParamNames(htmlTarget)
            val note =
              "Redirección HTML/JS desde HTTP $status en $triggerUrl -> ${stripQuery(htmlTarget)} (params=[${paramNames.joinToString()}])."
            logger.log("NautaClient", LogSeverity.INFO, note)
            inspectPortal(
              entryUrl = htmlTarget,
              discoveryMode = PortalDiscoveryMode.HTTP_CAPTIVE_REDIRECT,
              captiveDiscoveryNote = note,
            )
          } else {
            val note =
              "Sonda HTTP $triggerUrl devolvió HTTP $status sin redirección HTTPS; se usó entrada HTTPS directa."
            logger.log("NautaClient", LogSeverity.WARNING, note)
            inspectPortal(
              entryUrl = fallbackEntryUrl,
              discoveryMode = PortalDiscoveryMode.DIRECT_HTTPS,
              captiveDiscoveryNote = note,
            )
          }
        }
      }
    } catch (e: Exception) {
      val note =
        "Fallo en sonda cautiva HTTP (${e.javaClass.simpleName}); se usó entrada HTTPS directa."
      logger.log("NautaClient", LogSeverity.WARNING, note)
      inspectPortal(
        entryUrl = fallbackEntryUrl,
        discoveryMode = PortalDiscoveryMode.DIRECT_HTTPS,
        captiveDiscoveryNote = note,
      )
    }
  }

  suspend fun inspectPortal(
    entryUrl: String = config.portalEntryUrl,
    discoveryMode: PortalDiscoveryMode = PortalDiscoveryMode.DIRECT_HTTPS,
    captiveDiscoveryNote: String? = null,
  ): PortalInspectionResult {
    val entryParamNames = extractQueryParamNames(entryUrl)
    val entryLogLabel =
      if (entryParamNames.isEmpty()) stripQuery(entryUrl)
      else "${stripQuery(entryUrl)}?params=[${entryParamNames.joinToString()}]"
    logger.log("NautaClient", LogSeverity.INFO, "Iniciando inspección HTTP de portal: $entryLogLabel")
    return try {
      val chainResult = followGetWithTrace(entryUrl, config.maxRedirectsToFollow)
      var finalResponse = chainResult.finalResponse
      var finalUrl = chainResult.finalUrl
      var allHops = chainResult.hops
      var body = runCatching { finalResponse.bodyAsText() }.getOrDefault("")
      var parsed = HtmlPortalParser.parse(body, finalUrl)

      if (parsed.forms.isEmpty()) {
        val htmlRedirect = parsed.redirectTargetCandidate
        if (htmlRedirect != null && isSameHost(finalUrl, htmlRedirect)) {
          val jsFollow = runCatching { followGetWithTrace(htmlRedirect, 2) }.getOrNull()
          if (jsFollow != null) {
            finalResponse = jsFollow.finalResponse
            finalUrl = jsFollow.finalUrl
            allHops =
              allHops +
                RedirectHop(
                  step = allHops.size + 1,
                  urlWithoutQuery = stripQuery(htmlRedirect),
                  statusCode = finalResponse.status.value,
                  locationWithoutQuery = stripQuery(finalUrl),
                  cookieNamesReceived = collectCookieNamesOnly(finalUrl, jsFollow.hops),
                ) +
                jsFollow.hops
            body = runCatching { finalResponse.bodyAsText() }.getOrDefault("")
            parsed = HtmlPortalParser.parse(body, finalUrl)
          }
        }
      }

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
      val cleanEntryUrl = stripQuery(entryUrl)
      lastInspectedEntryUrl = cleanEntryUrl

      val allCookies = collectCookieNamesOnly(finalUrl, allHops)
      lastDataSession =
        DataSession(
          portalEntryUrl = cleanEntryUrl,
          loginActionUrl = selectedForm?.actionUrl,
          queryEndpointCandidate = parsed.queryEndpointCandidate,
          logoutEndpointCandidate = parsed.logoutEndpointCandidate,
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
          entryUrl = cleanEntryUrl,
          finalUrlWithoutQuery = stripQuery(finalUrl),
          finalHttpStatus = finalResponse.status.value,
          redirectChain = allHops,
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
          discoveryMode = discoveryMode,
          captiveDiscoveryNote = captiveDiscoveryNote,
        )

      logger.log(
        "NautaClient",
        LogSeverity.SUCCESS,
        "Inspección completada: HTTP ${report.finalHttpStatus}, estado=${verificationStatus.name}, cookies=${allCookies.size}, campos=${parsed.observedParameters.keys.joinToString()}.",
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
    queryEndpointOverride: String? = null,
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

    return when (val sessionResult = querySessionStatus(internetCheckConfig, queryEndpointOverride)) {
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

    val trimmedUsername = username.trim()
    logger.registerSecret(password)
    logger.registerSecret(trimmedUsername)
    return try {
      lastTransientUsername = trimmedUsername
      lastAuthAttemptEpochMs = clock()
      logger.log(
        "NautaClient",
        LogSeverity.INFO,
        "Enviando autenticación ${plan.httpMethod} a ${stripQuery(plan.targetUrl)} (campos: ${plan.usernameField}, ${plan.passwordField}).",
      )

      val submitResponse = executeSubmission(plan, username, password)
      val followed = followAfterSubmissionIfRedirect(submitResponse, plan.targetUrl)
      var effectiveStatusCode = followed.finalResponse.status.value
      var effectiveUrl = followed.finalUrl
      var effectiveBody = runCatching { followed.finalResponse.bodyAsText() }.getOrDefault("")
      var effectiveParsed = HtmlPortalParser.parse(effectiveBody, effectiveUrl)
      val allPostHops = followed.hops.toMutableList()

      if (allPostHops.isNotEmpty()) {
        val hopSummary =
          allPostHops.joinToString(" -> ") {
            "${it.statusCode}:${it.locationWithoutQuery ?: it.urlWithoutQuery}"
          }
        logger.log("NautaClient", LogSeverity.INFO, "Redirecciones HTTP post-auth: $hopSummary")
      }

      if (effectiveParsed.looksLikeLoginRejected) {
        lastVerifiedDataSession = null
        logger.log("NautaClient", LogSeverity.WARNING, "Portal rechazó credenciales (HTTP $effectiveStatusCode).")
        return NautaAuthResult.InvalidCredentials(
          effectiveParsed.rejectedReason ?: "El portal rechazó las credenciales proporcionadas.",
        )
      }

      // Si el portal devolvió una redirección HTML/JS en el mismo host, la seguimos para capturar
      // la página de sesión activa o parámetros (p. ej. ATTRIBUTE_UUID / online.do / pc_index.jsp).
      val htmlJsRedirect = effectiveParsed.redirectTargetCandidate
      if (htmlJsRedirect != null && isSameHost(effectiveUrl, htmlJsRedirect)) {
        logger.log(
          "NautaClient",
          LogSeverity.INFO,
          "Siguiendo redirección HTML/JS post-auth hacia ${stripQuery(htmlJsRedirect)}.",
        )
        runCatching { followGetWithTrace(htmlJsRedirect, 2) }
          .onSuccess { redirected ->
            effectiveStatusCode = redirected.finalResponse.status.value
            effectiveUrl = redirected.finalUrl
            effectiveBody = runCatching { redirected.finalResponse.bodyAsText() }.getOrDefault("")
            val redirectedParsed = HtmlPortalParser.parse(effectiveBody, effectiveUrl)
            allPostHops.addAll(redirected.hops)
            effectiveParsed = mergeParsedDocuments(effectiveParsed, redirectedParsed)
          }
          .onFailure { err ->
            logger.log(
              "NautaClient",
              LogSeverity.WARNING,
              "No se pudo seguir redirección HTML/JS post-auth (${err.javaClass.simpleName}).",
            )
          }
      }

      val postCheck = internetChecker.check(internetCheckConfig)
      val connectivity = NautaSessionStateMachine.mapConnectivityOutcome(postCheck)
      val internetVerified = postCheck is InternetCheckResult.InternetAvailable

      val preSuccessMergedFields =
        linkedMapOf<String, CapturedProtocolField>().apply {
          lastDataSession?.capturedFields?.let { putAll(it) }
          putAll(effectiveParsed.observedParameters)
        }

      // Si ya hay Internet 204 pero LoginServlet devolvió formulario sin confirmación ni redirección JS,
      // consultamos `successpage` observado en el mismo host (p. ej. /nauta_etecsa/OnlineURL/pc_index.jsp).
      val rawSuccessPage = preSuccessMergedFields["successpage"]?.value?.trim()
      if (internetVerified &&
        !effectiveParsed.looksLikeActiveSessionPage &&
        htmlJsRedirect == null &&
        !rawSuccessPage.isNullOrEmpty() &&
        !rawSuccessPage.equals("notFound.jsp", ignoreCase = true)
      ) {
        val resolvedSuccessUrl = resolveRelativeUrl(effectiveUrl, rawSuccessPage)
        if (isSameHost(effectiveUrl, resolvedSuccessUrl) &&
          !stripQuery(resolvedSuccessUrl).equals(stripQuery(effectiveUrl), ignoreCase = true)
        ) {
          logger.log(
            "NautaClient",
            LogSeverity.INFO,
            "Consultando successpage observado en mismo host: ${stripQuery(resolvedSuccessUrl)}.",
          )
          runCatching { followGetWithTrace(resolvedSuccessUrl, 2) }
            .onSuccess { successRes ->
              val successStatus = successRes.finalResponse.status.value
              val successBody = runCatching { successRes.finalResponse.bodyAsText() }.getOrDefault("")
              val successParsed = HtmlPortalParser.parse(successBody, successRes.finalUrl)
              allPostHops.addAll(successRes.hops)
              effectiveStatusCode = successStatus
              effectiveUrl = successRes.finalUrl
              effectiveParsed = mergeParsedDocuments(effectiveParsed, successParsed)
              logger.log(
                "NautaClient",
                LogSeverity.INFO,
                "Respuesta successpage HTTP $successStatus en ${stripQuery(successRes.finalUrl)}: ${successParsed.hints.take(4).joinToString(" | ")}${successParsed.sanitizedResponseSnippet?.let { " • texto='$it'" }.orEmpty()}",
              )
            }
            .onFailure { err ->
              logger.log(
                "NautaClient",
                LogSeverity.WARNING,
                "Fallo consultando successpage (${err.javaClass.simpleName}).",
              )
            }
        }
      }

      val updatedCookies = collectCookieNamesOnly(effectiveUrl, allPostHops)
      val mergedFields =
        linkedMapOf<String, CapturedProtocolField>().apply {
          lastDataSession?.capturedFields?.let { putAll(it) }
          putAll(effectiveParsed.observedParameters)
        }
      val resolvedQueryCandidate =
        effectiveParsed.queryEndpointCandidate ?: lastDataSession?.queryEndpointCandidate
      val resolvedLogoutCandidate =
        effectiveParsed.logoutEndpointCandidate ?: lastDataSession?.logoutEndpointCandidate
      val dataSession =
        DataSession(
          portalEntryUrl = lastInspectedEntryUrl ?: config.portalEntryUrl,
          loginActionUrl = plan.targetUrl,
          queryEndpointCandidate = resolvedQueryCandidate,
          logoutEndpointCandidate = resolvedLogoutCandidate,
          capturedAtEpochMs = clock(),
          observedCookieNames = updatedCookies,
          capturedFields = mergedFields,
        )
      lastDataSession = dataSession
      if (mergedFields.containsKey("ATTRIBUTE_UUID") ||
        effectiveParsed.looksLikeActiveSessionPage ||
        effectiveParsed.verifiedRemainingSeconds != null
      ) {
        lastVerifiedDataSession = dataSession
      } else if (effectiveParsed.looksLikeSessionExpiredPage) {
        lastVerifiedDataSession = null
      }

      logger.log(
        "NautaClient",
        LogSeverity.INFO,
        "Post-auth HTTP $effectiveStatusCode en ${stripQuery(effectiveUrl)}: cookies=${updatedCookies.joinToString()}, campos=${mergedFields.keys.joinToString()}, candidatoConsulta=${resolvedQueryCandidate?.let(::stripQuery) ?: "ninguno"}.",
      )
      if (effectiveParsed.hints.isNotEmpty() || effectiveParsed.sanitizedResponseSnippet != null) {
        logger.log(
          "NautaClient",
          LogSeverity.INFO,
          "Pistas post-auth: ${effectiveParsed.hints.take(6).joinToString(" | ")}${effectiveParsed.sanitizedResponseSnippet?.let { " • texto='$it'" }.orEmpty()}",
        )
      }

      val portalProbe =
        when {
          effectiveParsed.looksLikeSessionExpiredPage ->
            PortalQueryProbe(
              outcome = PortalQueryOutcome.EXPIRED_CONFIRMED,
              remainingTime = RemainingTimeResult.Unavailable("La respuesta indica sesión expirada."),
              protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
              detail = "Respuesta HTML indica sesión expirada",
            )
          effectiveParsed.looksLikeActiveSessionPage ->
            PortalQueryProbe(
              outcome = PortalQueryOutcome.ACTIVE_CONFIRMED,
              remainingTime =
                effectiveParsed.verifiedRemainingSeconds?.let { seconds ->
                  RemainingTimeResult.Confirmed(seconds, "HTML post-login del portal")
                } ?: RemainingTimeResult.Unavailable("El portal no expuso tiempo restante en esta respuesta."),
              protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
              detail = "Respuesta HTML confirma sesión activa",
            )
          else ->
            PortalQueryProbe(
              outcome = PortalQueryOutcome.UNAVAILABLE_OR_PENDING,
              remainingTime =
                effectiveParsed.verifiedRemainingSeconds?.let { seconds ->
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

      if (effectiveParsed.looksLikeActiveSessionPage && !internetVerified) {
        logger.log(
          "NautaClient",
          LogSeverity.WARNING,
          "El portal sugiere sesión activa, pero la sonda externa aún no confirma Internet ($effectiveStatusCode).",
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
          redirectTarget = stripQuery(effectiveUrl),
          postAuthHints = effectiveParsed.hints.take(6),
          postAuthAlerts = effectiveParsed.scriptAlerts,
        )
      }

      val summary =
        "HTTP $effectiveStatusCode recibido, pero las sondas de Internet devolvieron ${postCheck::class.simpleName}. No se declara éxito sin tráfico externo real."
      logger.log("NautaClient", LogSeverity.WARNING, summary)
      NautaAuthResult.UnexpectedResponse(httpStatus = effectiveStatusCode, diagnosticSummary = summary)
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
      logger.unregisterSecret(trimmedUsername)
      authMutex.unlock()
    }
  }

  suspend fun querySessionStatus(
    internetCheckConfig: InternetCheckerConfig = InternetCheckerConfig(),
    queryEndpointOverride: String? = null,
    usernameForExperimentalQuery: String? = null,
  ): SessionQueryResult {
    val connectivityResult = internetChecker.check(internetCheckConfig)
    val connectivity = NautaSessionStateMachine.mapConnectivityOutcome(connectivityResult)

    val explicitOrDiscoveredEndpoint =
      queryEndpointOverride?.trim()?.takeIf { it.isNotEmpty() }
        ?: config.experimentalQueryEndpoint
        ?: lastDataSession?.queryEndpointCandidate

    val portalFallbackEndpoint =
      if (explicitOrDiscoveredEndpoint == null) lastDataSession?.portalEntryUrl else null
    val targetEndpoint = explicitOrDiscoveredEndpoint ?: portalFallbackEndpoint
    val isPortalFallback = explicitOrDiscoveredEndpoint == null && portalFallbackEndpoint != null
    val transientUsername =
      usernameForExperimentalQuery?.trim()?.takeIf { it.isNotEmpty() } ?: lastTransientUsername

    val portalProbe =
      if (targetEndpoint == null) {
        PortalQueryProbe(
          outcome = PortalQueryOutcome.UNAVAILABLE_OR_PENDING,
          remainingTime =
            RemainingTimeResult.Unavailable(
              "Sin sesión inspeccionada ni endpoint de consulta configurado. Inspeccione o autentique primero.",
            ),
          protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
          detail = "Sin endpoint ni DataSession previa",
          attemptsMade = 0,
        )
      } else {
        try {
          probeQueryEndpointWithRetries(targetEndpoint, isPortalFallback, transientUsername)
        } catch (e: SSLException) {
          logger.log("NautaClient", LogSeverity.ERROR, "Error TLS consultando estado de sesión.")
          return SessionQueryResult.TlsError(
            reason = e.message ?: "Error TLS al consultar el portal.",
            preservedDataSession = lastVerifiedDataSession ?: lastDataSession,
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

    if (evaluated.state == NautaSessionState.ACTIVE_VERIFIED) {
      lastDataSession?.let { lastVerifiedDataSession = it }
    } else if (evaluated.state == NautaSessionState.EXPIRED_VERIFIED) {
      lastVerifiedDataSession = null
    }

    logger.log(
      "NautaClient",
      when (evaluated.state) {
        NautaSessionState.ACTIVE_VERIFIED -> LogSeverity.SUCCESS
        NautaSessionState.INTERNET_AVAILABLE_SESSION_UNVERIFIED -> LogSeverity.INFO
        NautaSessionState.EXPIRED_VERIFIED -> LogSeverity.WARNING
        NautaSessionState.INCONCLUSIVE -> LogSeverity.WARNING
      },
      "Evaluación sesión: state=${evaluated.state.name}, conectividad=${evaluated.connectivityOutcome.name}, protocolo=${evaluated.protocolVerification.name}, intentos=${evaluated.queryAttemptsMade}, detalle=${portalProbe.detail}.",
    )

    return SessionQueryResult.StatusEvaluated(
      info = evaluated,
      dataSessionSummary = lastDataSession ?: lastVerifiedDataSession,
    )
  }

  private suspend fun probeQueryEndpointWithRetries(
    queryEndpoint: String,
    isPortalFallback: Boolean,
    transientUsername: String? = null,
  ): PortalQueryProbe {
    val totalAttempts = 1 + config.maxSessionQueryRetries.coerceIn(0, 3)
    var lastProbe: PortalQueryProbe? = null

    for (attempt in 1..totalAttempts) {
      val probe =
        executeSingleQueryAttempt(
          queryEndpoint = queryEndpoint,
          attempt = attempt,
          isPortalFallback = isPortalFallback,
          transientUsername = transientUsername,
        )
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
    isPortalFallback: Boolean,
    transientUsername: String? = null,
  ): PortalQueryProbe {
    val sensitiveValues =
      (lastDataSession?.capturedFields?.values?.filter { it.isSensitive }?.map { it.value }.orEmpty() +
        listOfNotNull(transientUsername))
        .distinct()
    sensitiveValues.forEach { logger.registerSecret(it) }

    val looksLikeServlet = queryEndpoint.contains("QueryServlet", ignoreCase = true)
    val urlQueryParamNames = extractQueryParamNames(queryEndpoint)
    val primaryParams =
      if (looksLikeServlet) buildCleanServletQueryParams(queryEndpoint) else emptyMap()
    var sentParamNames =
      if (looksLikeServlet) {
        (urlQueryParamNames + primaryParams.keys).distinct()
      } else {
        urlQueryParamNames
      }

    return try {
      val refererUrl =
        lastDataSession?.loginActionUrl?.let(::stripQuery)
          ?: lastDataSession?.portalEntryUrl?.let(::stripQuery)
          ?: config.portalEntryUrl

      var (finalResponse, finalUrl, hops) =
        if (looksLikeServlet) {
          val hasUuid = sentParamNames.any { it.equals("ATTRIBUTE_UUID", ignoreCase = true) }
          logger.log(
            "NautaClient",
            LogSeverity.INFO,
            "Consultando servlet (${stripQuery(queryEndpoint)}) con params=[${sentParamNames.joinToString()}] (uuidObservado=${if (hasUuid) "sí" else "no"}).",
          )
          executeServletRequest(queryEndpoint, primaryParams, refererUrl)
        } else {
          val chain = followGetWithTrace(queryEndpoint, config.maxRedirectsToFollow)
          Triple(chain.finalResponse, chain.finalUrl, chain.hops)
        }

      var status = finalResponse.status.value
      var body = runCatching { finalResponse.bodyAsText() }.getOrDefault("")
      var parsed = HtmlPortalParser.parse(body, finalUrl)

      // Si EtecsaQueryServlet rechazó con 'errorop', probamos variantes acotadas de parámetros
      // (p. ej. incluyendo username en memoria o quitando loggerId del login) sin guardarlo en DataSession.
      if (looksLikeServlet && parsed.looksLikeQueryError) {
        val fallbackParamSets = mutableListOf<Map<String, String>>()
        if (!transientUsername.isNullOrBlank()) {
          fallbackParamSets.add(
            buildCleanServletQueryParams(
              queryEndpoint = queryEndpoint,
              includeLoggerId = true,
              transientUsername = transientUsername,
            ),
          )
          if (primaryParams.containsKey("loggerId")) {
            fallbackParamSets.add(
              buildCleanServletQueryParams(
                queryEndpoint = queryEndpoint,
                includeLoggerId = false,
                transientUsername = transientUsername,
              ),
            )
          }
        }
        if (primaryParams.containsKey("loggerId")) {
          fallbackParamSets.add(
            buildCleanServletQueryParams(
              queryEndpoint = queryEndpoint,
              includeLoggerId = false,
              transientUsername = null,
            ),
          )
        }

        for (candidateParams in fallbackParamSets) {
          if (candidateParams == primaryParams) continue
          val candidateNames = (urlQueryParamNames + candidateParams.keys).distinct()
          logger.log(
            "NautaClient",
            LogSeverity.INFO,
            "Servlet devolvió 'errorop'; probando variante de parámetros [${candidateNames.joinToString()}] (sin alterar DataSession).",
          )
          val retryResult = executeServletRequest(queryEndpoint, candidateParams, refererUrl)
          finalResponse = retryResult.first
          finalUrl = retryResult.second
          hops = retryResult.third
          status = finalResponse.status.value
          body = runCatching { finalResponse.bodyAsText() }.getOrDefault("")
          parsed = HtmlPortalParser.parse(body, finalUrl)
          sentParamNames = candidateNames
          if (!parsed.looksLikeQueryError) break
        }
      }

      val hasLoginForm = parsed.forms.any { it.passwordFieldCandidate != null }

      // Actualiza DataSession en memoria si la respuesta trajo nuevos parámetros o candidato de consulta
      lastDataSession?.let { existing ->
        val mergedFields =
          linkedMapOf<String, CapturedProtocolField>().apply {
            putAll(existing.capturedFields)
            putAll(parsed.observedParameters)
          }
        val mergedCookies = (existing.observedCookieNames + collectCookieNamesOnly(finalUrl, hops)).distinct()
        lastDataSession =
          existing.copy(
            queryEndpointCandidate = parsed.queryEndpointCandidate ?: existing.queryEndpointCandidate,
            observedCookieNames = mergedCookies,
            capturedFields = mergedFields,
          )
      }

      val cleanUrl = stripQuery(finalUrl)
      when {
        parsed.verifiedRemainingSeconds != null ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.ACTIVE_CONFIRMED,
            remainingTime =
              RemainingTimeResult.Confirmed(
                remainingSeconds = parsed.verifiedRemainingSeconds,
                portalSource = "Respuesta de $cleanUrl",
              ),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "HTTP $status en $cleanUrl devolvió tiempo restante",
            attemptsMade = attempt,
            sentQueryParamNames = sentParamNames,
          )
        parsed.looksLikeActiveSessionPage ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.ACTIVE_CONFIRMED,
            remainingTime = RemainingTimeResult.Unavailable("Sesión activa confirmada en $cleanUrl sin contador legible."),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "HTTP $status en $cleanUrl confirmó sesión activa",
            attemptsMade = attempt,
            sentQueryParamNames = sentParamNames,
          )
        parsed.looksLikeSessionExpiredPage ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.EXPIRED_CONFIRMED,
            remainingTime = RemainingTimeResult.Unavailable("El portal en $cleanUrl indicó sesión expirada."),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "HTTP $status en $cleanUrl confirmó expiración",
            attemptsMade = attempt,
            sentQueryParamNames = sentParamNames,
          )
        !isPortalFallback && (status in 300..399 || hasLoginForm) ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.EXPIRED_CONFIRMED,
            remainingTime = RemainingTimeResult.Unavailable("Consulta en $cleanUrl redirigió o devolvió formulario de login."),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "HTTP $status en $cleanUrl solicitó nueva autenticación",
            attemptsMade = attempt,
            sentQueryParamNames = sentParamNames,
          )
        isPortalFallback && hasLoginForm ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.UNAVAILABLE_OR_PENDING,
            remainingTime =
              RemainingTimeResult.Unavailable(
                "La entrada del portal ($cleanUrl) mostró formulario de login y no expuso página/endpoint de consulta de sesión.",
              ),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "Fallback HTTP $status en $cleanUrl mostró formulario sin confirmar estado; configure o capture endpoint de consulta",
            attemptsMade = attempt,
            sentQueryParamNames = sentParamNames,
          )
        parsed.looksLikeQueryError ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.UNEXPECTED_OR_CONTRADICTORY,
            remainingTime =
              RemainingTimeResult.Unavailable(
                "El servlet en $cleanUrl devolvió 'errorop' (operación o parámetros rechazados por el portal).",
              ),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "HTTP $status en $cleanUrl devolvió 'errorop'",
            attemptsMade = attempt,
            sentQueryParamNames = sentParamNames,
          )
        status >= 500 || status == 404 || status == 400 ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.TIMEOUT_OR_NETWORK_ERROR,
            remainingTime = RemainingTimeResult.Unavailable("HTTP $status en $cleanUrl."),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail = "HTTP $status en $cleanUrl",
            attemptsMade = attempt,
            sentQueryParamNames = sentParamNames,
          )
        else ->
          PortalQueryProbe(
            outcome = PortalQueryOutcome.UNEXPECTED_OR_CONTRADICTORY,
            remainingTime = RemainingTimeResult.Unavailable("Respuesta inesperada HTTP $status en $cleanUrl."),
            protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
            detail =
              "Respuesta ambigua HTTP $status en $cleanUrl (hints=${parsed.hints.take(2).joinToString()}, texto=${parsed.sanitizedResponseSnippet ?: "vacío"})",
            attemptsMade = attempt,
            sentQueryParamNames = sentParamNames,
          )
      }
    } catch (e: SSLException) {
      if (isTransientSocketClosureSsl(e)) {
        logger.log(
          "NautaClient",
          LogSeverity.WARNING,
          "Cierre transitorio de conexión TLS en consulta (${e.message ?: e.javaClass.simpleName}); se conserva DataSession y se permite reintento.",
        )
        PortalQueryProbe(
          outcome = PortalQueryOutcome.TIMEOUT_OR_NETWORK_ERROR,
          remainingTime =
            RemainingTimeResult.Unavailable(
              "El portal cerró la conexión TLS (${e.message ?: "connection closed"}).",
            ),
          protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
          detail = "Cierre transitorio TLS: ${e.message ?: e.javaClass.simpleName}",
          attemptsMade = attempt,
          sentQueryParamNames = sentParamNames,
        )
      } else {
        throw e
      }
    } catch (e: IOException) {
      PortalQueryProbe(
        outcome = PortalQueryOutcome.TIMEOUT_OR_NETWORK_ERROR,
        remainingTime = RemainingTimeResult.Unavailable("Error de red/timeout (${e.javaClass.simpleName})."),
        protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
        detail = "Timeout o error de red: ${e.javaClass.simpleName}",
        attemptsMade = attempt,
        sentQueryParamNames = sentParamNames,
      )
    } catch (e: Exception) {
      PortalQueryProbe(
        outcome = PortalQueryOutcome.UNEXPECTED_OR_CONTRADICTORY,
        remainingTime = RemainingTimeResult.Unavailable("Error inesperado (${e.javaClass.simpleName})."),
        protocolVerification = ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION,
        detail = e.javaClass.simpleName,
        attemptsMade = attempt,
        sentQueryParamNames = sentParamNames,
      )
    } finally {
      sensitiveValues.forEach { logger.unregisterSecret(it) }
    }
  }

  /**
   * Cierre de sesión manual contra LogoutServlet usando el endpoint detectado o la base HTTPS del portal.
   * Nunca inventa tokens ni desactiva TLS; redacta valores sensibles en logs.
   */
  suspend fun logout(usernameForLogout: String? = null): NautaLogoutResult {
    val activeSession = lastDataSession ?: lastVerifiedDataSession
    val basePortalUrl =
      (activeSession?.portalEntryUrl ?: lastInspectedEntryUrl ?: config.portalEntryUrl).trim()
    val logoutEndpoint =
      (activeSession?.logoutEndpointCandidate
        ?: runCatching {
          val uri = URI(basePortalUrl)
          val portPart = if (uri.port > 0) ":${uri.port}" else ""
          "${uri.scheme}://${uri.host}$portPart/LogoutServlet"
        }.getOrNull())
        ?.trim()
    if (logoutEndpoint.isNullOrEmpty() || !logoutEndpoint.startsWith("https://", ignoreCase = true)) {
      val msg = "No se pudo determinar una URL HTTPS válida de LogoutServlet."
      logger.log("NautaClient", LogSeverity.WARNING, "$msg (base='$basePortalUrl')")
      return NautaLogoutResult.Unavailable(msg)
    }

    val captured = activeSession?.capturedFields.orEmpty()
    val existingKeys = extractQueryParamNames(logoutEndpoint).map { it.lowercase() }.toSet()
    fun findField(vararg names: String): String? =
      captured.entries.firstOrNull { entry ->
        names.any { target -> entry.key.equals(target, ignoreCase = true) }
      }?.value?.value?.trim()?.takeIf { it.isNotEmpty() }

    val params = linkedMapOf<String, String>()
    if ("attribute_uuid" !in existingKeys) {
      findField("ATTRIBUTE_UUID", "attributeUuid")?.let { params["ATTRIBUTE_UUID"] = it }
    }
    if ("csrfhw" !in existingKeys) {
      findField("CSRFHW")?.let { params["CSRFHW"] = it }
    }
    if ("wlanuserip" !in existingKeys) {
      findField("wlanuserip")?.let { params["wlanuserip"] = it }
    }
    if ("loggerid" !in existingKeys) {
      findField("loggerId")?.let { params["loggerId"] = it }
    }
    if ("ssid" !in existingKeys) {
      findField("ssid")?.let { params["ssid"] = it }
    }
    if ("domain" !in existingKeys) {
      findField("domain")?.let { params["domain"] = it }
    }
    val effectiveUser = usernameForLogout?.trim()?.takeIf { it.isNotEmpty() } ?: lastTransientUsername
    if (!effectiveUser.isNullOrBlank() && "username" !in existingKeys) {
      params["username"] = effectiveUser
    }

    if (params.isEmpty() && existingKeys.isEmpty()) {
      val msg =
        "No hay datos de sesión en memoria (ATTRIBUTE_UUID / CSRFHW / cookies) para cerrar la sesión en el portal."
      logger.log("NautaClient", LogSeverity.WARNING, msg)
      return NautaLogoutResult.Unavailable(msg)
    }

    val sensitiveValues =
      buildList {
        effectiveUser?.let { add(it) }
        captured.values.filter { it.isSensitive && it.value.isNotBlank() }.forEach { add(it.value) }
      }.distinct()
    sensitiveValues.forEach { logger.registerSecret(it) }

    val cleanEndpoint = stripQuery(logoutEndpoint)
    logger.log(
      "NautaClient",
      LogSeverity.INFO,
      "Enviando cierre de sesión manual a $cleanEndpoint con params=[${params.keys.joinToString()}].",
    )

    return try {
      val (response, _, _) =
        executeServletRequest(
          queryEndpoint = logoutEndpoint,
          paramsToSend = params,
          refererUrl = basePortalUrl,
        )
      val status = response.status.value
      val body = runCatching { response.bodyAsText() }.getOrDefault("")
      val parsed = HtmlPortalParser.parse(body, cleanEndpoint)
      val indicatesLogoutFailure =
        Regex("""logoutcallback\s*\(\s*['"]failure['"]\s*\)""", RegexOption.IGNORE_CASE)
          .containsMatchIn(body)
      if (status in 200..399 && !parsed.looksLikeQueryError && !indicatesLogoutFailure) {
        lastDataSession = null
        lastVerifiedDataSession = null
        lastInspectedPlan = null
        lastTransientUsername = null
        val note =
          parsed.sanitizedResponseSnippet?.take(120)?.let { "HTTP $status ($it)" }
            ?: "HTTP $status en $cleanEndpoint"
        logger.log("NautaClient", LogSeverity.SUCCESS, "Sesión cerrada manualmente en el portal: $note.")
        NautaLogoutResult.LoggedOut(
          endpointUsed = cleanEndpoint,
          httpStatus = status,
          note = note,
        )
      } else {
        val reasonDetail =
          when {
            indicatesLogoutFailure -> "logoutcallback('FAILURE')"
            parsed.looksLikeQueryError -> "errorop"
            else -> null
          }
        val msg =
          "El portal no confirmó el cierre de sesión (HTTP $status${if (reasonDetail != null) ", $reasonDetail" else ""})."
        logger.log("NautaClient", LogSeverity.WARNING, msg)
        NautaLogoutResult.Unavailable(msg)
      }
    } catch (e: SSLHandshakeException) {
      logger.log("NautaClient", LogSeverity.ERROR, "Error TLS cerrando sesión manualmente.")
      NautaLogoutResult.TlsError(e.message ?: "Error de handshake TLS")
    } catch (e: SSLPeerUnverifiedException) {
      logger.log("NautaClient", LogSeverity.ERROR, "Certificado TLS no verificado cerrando sesión.")
      NautaLogoutResult.TlsError(e.message ?: "Certificado no confiable")
    } catch (e: SSLException) {
      if (isTransientSocketClosureSsl(e)) {
        logger.log(
          "NautaClient",
          LogSeverity.WARNING,
          "Cierre transitorio TLS cerrando sesión: ${e.javaClass.simpleName}: ${e.message ?: "connection closed"}",
        )
        NautaLogoutResult.NetworkError("SSLException", e.message ?: "connection closed")
      } else {
        logger.log(
          "NautaClient",
          LogSeverity.ERROR,
          "Error TLS cerrando sesión: ${e.javaClass.simpleName}: ${e.message ?: "Error TLS"}",
        )
        NautaLogoutResult.TlsError(e.message ?: "Error TLS")
      }
    } catch (e: IOException) {
      logger.log(
        "NautaClient",
        LogSeverity.ERROR,
        "Error de red cerrando sesión: ${e.javaClass.simpleName}: ${e.message ?: "Error de red"}",
      )
      NautaLogoutResult.NetworkError(e.javaClass.simpleName, e.message ?: "Error de red")
    } catch (e: Exception) {
      logger.log(
        "NautaClient",
        LogSeverity.ERROR,
        "Error inesperado cerrando sesión: ${e.javaClass.simpleName}: ${e.message ?: "Error inesperado"}",
      )
      NautaLogoutResult.NetworkError(e.javaClass.simpleName, e.message ?: "Error inesperado")
    } finally {
      sensitiveValues.forEach { logger.unregisterSecret(it) }
    }
  }

  private fun isTransientSocketClosureSsl(e: SSLException): Boolean {
    if (e is SSLPeerUnverifiedException) return false
    val msg = e.message?.lowercase().orEmpty()
    val causeChain = generateSequence<Throwable>(e) { it.cause }.toList()
    val hasCertificateFailure =
      causeChain.any { it is CertificateException } ||
        msg.contains("trust") ||
        msg.contains("cert") ||
        msg.contains("anchor") ||
        msg.contains("hostname") ||
        msg.contains("untrusted")
    if (hasCertificateFailure) return false
    return msg.contains("connection closed") ||
      msg.contains("closed by peer") ||
      msg.contains("connection reset") ||
      msg.contains("broken pipe") ||
      msg.contains("unexpected eof") ||
      causeChain.any { it is EOFException || it is SocketException }
  }

  private suspend fun executeServletRequest(
    queryEndpoint: String,
    paramsToSend: Map<String, String>,
    refererUrl: String,
  ): Triple<HttpResponse, String, List<RedirectHop>> {
    val postParams =
      Parameters.build {
        paramsToSend.forEach { (k, v) -> append(k, v) }
      }
    val postResponse =
      httpClient.submitForm(url = queryEndpoint, formParameters = postParams) {
        header(HttpHeaders.Referrer, refererUrl)
      }
    val postStatus = postResponse.status.value
    val postBody = runCatching { postResponse.bodyAsText() }.getOrDefault("")
    return if (postStatus == 405 || postStatus == 404 || postStatus == 400 || postBody.isBlank()) {
      val getChain =
        followGetWithParams(
          startUrl = queryEndpoint,
          extraParams = paramsToSend,
          refererUrl = refererUrl,
        )
      Triple(getChain.finalResponse, getChain.finalUrl, getChain.hops)
    } else {
      Triple(postResponse, queryEndpoint, emptyList())
    }
  }

  private fun buildCleanServletQueryParams(
    queryEndpoint: String,
    includeLoggerId: Boolean = true,
    transientUsername: String? = null,
  ): Map<String, String> {
    val captured = lastDataSession?.capturedFields.orEmpty()
    val existingQueryKeys = extractQueryParamNames(queryEndpoint).map { it.lowercase() }.toSet()

    fun findCaptured(vararg names: String): String? =
      captured.entries.firstOrNull { entry ->
        names.any { target -> entry.key.equals(target, ignoreCase = true) }
      }?.value?.value?.trim()?.takeIf { it.isNotEmpty() }

    val params = linkedMapOf<String, String>()
    if ("op" !in existingQueryKeys) {
      params["op"] = "getLeftTime"
    }
    if ("attribute_uuid" !in existingQueryKeys) {
      findCaptured("ATTRIBUTE_UUID", "attributeUuid")?.let { params["ATTRIBUTE_UUID"] = it }
    }
    if ("csrfhw" !in existingQueryKeys) {
      findCaptured("CSRFHW")?.let { params["CSRFHW"] = it }
    }
    if ("wlanuserip" !in existingQueryKeys) {
      findCaptured("wlanuserip")?.let { params["wlanuserip"] = it }
    }
    if ("ssid" !in existingQueryKeys) {
      findCaptured("ssid")?.let { params["ssid"] = it }
    }
    if ("domain" !in existingQueryKeys) {
      findCaptured("domain")?.let { params["domain"] = it }
    }
    if (includeLoggerId && "loggerid" !in existingQueryKeys) {
      findCaptured("loggerId")?.let { params["loggerId"] = it }
    }
    if (!transientUsername.isNullOrBlank() && "username" !in existingQueryKeys) {
      params["username"] = transientUsername.trim()
    }
    return params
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

  private suspend fun followGetWithParams(
    startUrl: String,
    extraParams: Map<String, String>,
    refererUrl: String? = null,
  ): FollowChainResult {
    val hops = mutableListOf<RedirectHop>()
    var currentUrl = startUrl
    var response =
      httpClient.get(currentUrl) {
        extraParams.forEach { (k, v) -> parameter(k, v) }
        if (!refererUrl.isNullOrBlank()) {
          header(HttpHeaders.Referrer, refererUrl)
        }
      }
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
        ),
      )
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

  private fun mergeParsedDocuments(
    base: ParsedPortalDocument,
    redirected: ParsedPortalDocument,
  ): ParsedPortalDocument {
    val mergedParams =
      linkedMapOf<String, CapturedProtocolField>().apply {
        putAll(base.observedParameters)
        putAll(redirected.observedParameters)
      }
    return redirected.copy(
      hints = (base.hints + redirected.hints).distinct(),
      queryEndpointCandidate = redirected.queryEndpointCandidate ?: base.queryEndpointCandidate,
      logoutEndpointCandidate = redirected.logoutEndpointCandidate ?: base.logoutEndpointCandidate,
      verifiedRemainingSeconds = redirected.verifiedRemainingSeconds ?: base.verifiedRemainingSeconds,
      observedParameters = mergedParams,
      scriptAlerts = (base.scriptAlerts + redirected.scriptAlerts).distinct(),
    )
  }

  private fun isSameHost(firstUrl: String, secondUrl: String): Boolean {
    return runCatching {
      val hostA = URI(firstUrl).host
      val hostB = URI(secondUrl).host
      !hostA.isNullOrBlank() && hostA.equals(hostB, ignoreCase = true)
    }.getOrDefault(false)
  }

  private fun stripQuery(url: String): String = url.substringBefore('?')

  private fun extractQueryParamNames(url: String): List<String> {
    val query = url.substringAfter('?', "").trim()
    if (query.isEmpty()) return emptyList()
    return query.split('&')
      .mapNotNull { pair -> pair.substringBefore('=').trim().takeIf { it.isNotEmpty() } }
      .distinct()
  }

  fun close() {
    httpClient.close()
  }
}
