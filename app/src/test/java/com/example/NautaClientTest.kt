package com.example

import com.example.core.connectivity.InternetChecker
import com.example.core.connectivity.InternetCheckerConfig
import com.example.core.connectivity.ProbeEndpoint
import com.example.core.logging.InMemoryDiagnosticLogger
import com.example.core.nauta.AutoReauthDecision
import com.example.core.nauta.ConnectivityOutcome
import com.example.core.nauta.FieldOrigin
import com.example.core.nauta.NautaAuthResult
import com.example.core.nauta.NautaClient
import com.example.core.nauta.NautaClientConfig
import com.example.core.nauta.NautaLogoutResult
import com.example.core.nauta.NautaSessionState
import com.example.core.nauta.PortalDiscoveryMode
import com.example.core.nauta.PortalInspectionResult
import com.example.core.nauta.ProtocolVerificationCondition
import com.example.core.nauta.ProtocolVerificationStatus
import com.example.core.nauta.RemainingTimeResult
import com.example.core.nauta.SessionQueryResult
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.headersOf
import java.io.IOException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NautaClientTest {

  private val probeConfig =
    InternetCheckerConfig(
      endpoints = listOf(ProbeEndpoint("gstatic", "https://connectivitycheck.gstatic.com/generate_204", 204)),
      maxRetriesPerEndpoint = 0,
    )

  private val sampleLoginHtml =
    """
    <html><body>
      <form action="/auth/submit" method="POST">
        <input type="hidden" name="csrf" value="tok_abc_999" />
        <input type="hidden" name="wlanuserip" value="10.10.10.2" />
        <input type="text" name="username" />
        <input type="password" name="password" />
      </form>
    </body></html>
    """.trimIndent()

  @Test
  fun `authenticate requires prior portal inspection when no plan is provided`() = runTest {
    val logger = InMemoryDiagnosticLogger()
    val engine = MockEngine { respond("", HttpStatusCode.NoContent) }
    val checker = InternetChecker(engine, logger)
    val client = NautaClient(engine, checker, logger)

    val result = client.authenticate("user@nauta.com.cu", "MySecretPass123", internetCheckConfig = probeConfig)
    assertTrue(result is NautaAuthResult.ProtocolNotVerified)
    assertFalse(logger.entries.value.any { it.message.contains("MySecretPass123") })
  }

  @Test
  fun `matrix 1 - success inspects, retains cookies, builds observational DataSession without username, and checks 204`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      var authenticated = false
      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url.contains("secure.etecsa.net:8443") && !url.contains("submit") ->
              respond(
                content = sampleLoginHtml,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.SetCookie, "JSESSIONID=top_secret_cookie_val; Path=/"),
              )
            url.contains("/auth/submit") -> {
              val cookieHeader = request.headers[HttpHeaders.Cookie].orEmpty()
              assertTrue("Cookie must be sent back on submit", cookieHeader.contains("JSESSIONID"))
              authenticated = true
              respond(
                content = "<html><body>Sesión iniciada. Tiempo restante: 01:00:00</body></html>",
                status = HttpStatusCode.OK,
              )
            }
            url.contains("generate_204") -> {
              if (authenticated) {
                respond("", HttpStatusCode.NoContent)
              } else {
                respond(
                  "",
                  HttpStatusCode.Found,
                  headersOf(HttpHeaders.Location, "https://secure.etecsa.net:8443/"),
                )
              }
            }
            else -> respond("", HttpStatusCode.NotFound)
          }
        }

      val checker = InternetChecker(engine, logger)
      val client = NautaClient(engine, checker, logger)

      val inspection = client.inspectPortal("https://secure.etecsa.net:8443")
      assertTrue(inspection is PortalInspectionResult.Success)
      val report = (inspection as PortalInspectionResult.Success).report
      assertTrue(report.verificationStatus == ProtocolVerificationStatus.OBSERVED_FORM_READY)
      assertTrue(report.cookieNamesOnly.contains("JSESSIONID"))

      val auth = client.authenticate("user@nauta.com.cu", "MySecretPass123", internetCheckConfig = probeConfig)
      assertTrue(auth is NautaAuthResult.Authenticated)
      val authOk = auth as NautaAuthResult.Authenticated
      assertTrue(authOk.verifiedInternet)
      assertEquals(NautaSessionState.ACTIVE_VERIFIED, authOk.sessionInfo?.state)
      assertTrue(authOk.sessionInfo?.remainingTime is RemainingTimeResult.Confirmed)

      val ds = authOk.dataSession!!
      assertFalse(ds.capturedFields.containsKey("username"))
      assertEquals(FieldOrigin.OBSERVED_CURRENT_PORTAL, ds.capturedFields["csrf"]?.origin)
      assertFalse(ds.sanitizedFieldSummary().values.joinToString().contains("tok_abc_999"))

      val allLogText = logger.entries.value.joinToString("\n") { it.message }
      assertFalse(allLogText.contains("MySecretPass123"))
      assertFalse(allLogText.contains("top_secret_cookie_val"))
      assertFalse(allLogText.contains("tok_abc_999"))
    }

  @Test
  fun `matrix 2 - invalid credentials classified and password never logged`() = runTest {
    val logger = InMemoryDiagnosticLogger()
    val engine =
      MockEngine { request ->
        val url = request.url.toString()
        if (url.contains("/auth/submit")) {
          respond(
            content = "<html><body>Error: usuario o contraseña incorrecta</body></html>",
            status = HttpStatusCode.OK,
          )
        } else {
          respond(content = sampleLoginHtml, status = HttpStatusCode.OK)
        }
      }
    val client = NautaClient(engine, InternetChecker(engine, logger), logger)
    client.inspectPortal("https://secure.etecsa.net:8443")

    val auth = client.authenticate("user@nauta.com.cu", "WrongSecret999", internetCheckConfig = probeConfig)
    assertTrue(auth is NautaAuthResult.InvalidCredentials)
    assertFalse(logger.entries.value.any { it.message.contains("WrongSecret999") })
  }

  @Test
  fun `matrix 3 - HTTP 200 without external internet is NOT accepted as Authenticated`() = runTest {
    val logger = InMemoryDiagnosticLogger()
    val engine =
      MockEngine { request ->
        val url = request.url.toString()
        when {
          url.contains("generate_204") ->
            respond("<html><body>Captive Still Active</body></html>", HttpStatusCode.OK)
          url.contains("/auth/submit") ->
            respond("<html><body>OK</body></html>", HttpStatusCode.OK)
          else -> respond(sampleLoginHtml, HttpStatusCode.OK)
        }
      }
    val client = NautaClient(engine, InternetChecker(engine, logger), logger)
    client.inspectPortal("https://secure.etecsa.net:8443")

    val auth = client.authenticate("user@nauta.com.cu", "Pass123", internetCheckConfig = probeConfig)
    assertTrue(auth is NautaAuthResult.UnexpectedResponse)
  }

  @Test
  fun `matrix 4 - unreachable portal returns NetworkError`() = runTest {
    val logger = InMemoryDiagnosticLogger()
    val engine = MockEngine { throw IOException("Connection timed out") }
    val client = NautaClient(engine, InternetChecker(engine, logger), logger)

    val insp = client.inspectPortal("https://secure.etecsa.net:8443")
    assertTrue(insp is PortalInspectionResult.NetworkError)
  }

  @Test
  fun `matrix 5 - TLS handshake failure returns TlsError`() = runTest {
    val logger = InMemoryDiagnosticLogger()
    val engine = MockEngine { throw SSLHandshakeException("Untrusted anchor") }
    val client = NautaClient(engine, InternetChecker(engine, logger), logger)

    val insp = client.inspectPortal("https://secure.etecsa.net:8443")
    assertTrue(insp is PortalInspectionResult.TlsError)
  }

  @Test
  fun `when 204 succeeds and query endpoint fails retries, preserves INTERNET_AVAILABLE_SESSION_UNVERIFIED and blocks auto reauth`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      var queryHits = 0
      var authSubmitHits = 0
      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url.contains("generate_204") -> respond("", HttpStatusCode.NoContent)
            url.contains("EtecsaQueryServlet") -> {
              queryHits++
              throw IOException("Query endpoint timeout")
            }
            url.contains("/auth/submit") -> {
              authSubmitHits++
              respond("<html><body>Sesión iniciada</body></html>", HttpStatusCode.OK)
            }
            else -> respond(sampleLoginHtml, HttpStatusCode.OK)
          }
        }

      val client =
        NautaClient(
          engine = engine,
          internetChecker = InternetChecker(engine, logger),
          logger = logger,
          config =
            NautaClientConfig(
              experimentalQueryEndpoint = "https://secure.etecsa.net:8443/EtecsaQueryServlet",
              maxSessionQueryRetries = 2,
              sessionQueryRetryDelayMs = 0L,
            ),
        )
      client.inspectPortal()

      val sessionRes = client.querySessionStatus(probeConfig)
      assertTrue(sessionRes is SessionQueryResult.StatusEvaluated)
      val info = (sessionRes as SessionQueryResult.StatusEvaluated).info
      assertEquals(NautaSessionState.INTERNET_AVAILABLE_SESSION_UNVERIFIED, info.state)
      assertEquals(ConnectivityOutcome.HTTP_204_VERIFIED, info.connectivityOutcome)
      assertEquals(ProtocolVerificationCondition.PENDING_LIVE_VERIFICATION, info.protocolVerification)
      assertEquals(AutoReauthDecision.BLOCKED_INTERNET_AVAILABLE_WAIT, info.autoReauthDecision)
      assertEquals(3, info.queryAttemptsMade) // 1 initial + 2 retries
      assertEquals(3, queryHits)
      assertTrue(info.remainingTime is RemainingTimeResult.Unavailable)

      val autoReauth = client.attemptAutoReauthIfAllowed("user@nauta.com.cu", "Pass123", internetCheckConfig = probeConfig)
      assertTrue(autoReauth is NautaAuthResult.DuplicateOrBlocked)
      assertEquals(0, authSubmitHits)
    }

  @Test
  fun `transient query failure recovers within bounded retry budget`() = runTest {
    val logger = InMemoryDiagnosticLogger()
    var queryHits = 0
    val engine =
      MockEngine { request ->
        val url = request.url.toString()
        when {
          url.contains("generate_204") -> respond("", HttpStatusCode.NoContent)
          url.contains("EtecsaQueryServlet") -> {
            queryHits++
            if (queryHits == 1) throw IOException("Temporary glitch")
            else respond("00:30:00", HttpStatusCode.OK)
          }
          else -> respond("", HttpStatusCode.NotFound)
        }
      }

    val client =
      NautaClient(
        engine = engine,
        internetChecker = InternetChecker(engine, logger),
        logger = logger,
        config =
          NautaClientConfig(
            experimentalQueryEndpoint = "https://secure.etecsa.net:8443/EtecsaQueryServlet",
            maxSessionQueryRetries = 2,
            sessionQueryRetryDelayMs = 0L,
          ),
      )

    val res = client.querySessionStatus(probeConfig) as SessionQueryResult.StatusEvaluated
    assertEquals(NautaSessionState.ACTIVE_VERIFIED, res.info.state)
    assertEquals(2, res.info.queryAttemptsMade)
    assertEquals(1800L, (res.info.remainingTime as RemainingTimeResult.Confirmed).remainingSeconds)
  }

  @Test
  fun `prevents simultaneous authentication requests and cooldown duplicate auto reauth`() = runTest {
    val logger = InMemoryDiagnosticLogger()
    val firstSubmitStarted = CompletableDeferred<Unit>()
    val releaseFirstSubmit = CompletableDeferred<Unit>()
    var submitCount = 0
    var portalExpired = true
    var currentTimeMs = 10_000L

    val engine =
      MockEngine { request ->
        val url = request.url.toString()
        when {
          url.contains("/auth/submit") -> {
            submitCount++
            if (submitCount == 1) {
              firstSubmitStarted.complete(Unit)
              releaseFirstSubmit.await()
            }
            portalExpired = false
            respond("<html><body>Sesión iniciada</body></html>", HttpStatusCode.OK)
          }
          url.contains("EtecsaQueryServlet") -> {
            if (portalExpired) {
              respond("<html><body>Sesión expirada</body></html>", HttpStatusCode.OK)
            } else {
              respond("00:15:00", HttpStatusCode.OK)
            }
          }
          url.contains("generate_204") -> {
            if (portalExpired) {
              respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://secure.etecsa.net:8443/"))
            } else {
              respond("", HttpStatusCode.NoContent)
            }
          }
          else -> respond(sampleLoginHtml, HttpStatusCode.OK)
        }
      }

    val client =
      NautaClient(
        engine = engine,
        internetChecker = InternetChecker(engine, logger),
        logger = logger,
        config =
          NautaClientConfig(
            experimentalQueryEndpoint = "https://secure.etecsa.net:8443/EtecsaQueryServlet",
            maxSessionQueryRetries = 0,
            duplicateAuthCooldownMs = 5_000L,
          ),
        clock = { currentTimeMs },
      )
    client.inspectPortal()

    val firstAuth = async {
      client.authenticate("user@nauta.com.cu", "Pass123", internetCheckConfig = probeConfig)
    }
    firstSubmitStarted.await()

    // Petición simultánea debe bloquearse inmediatamente
    val concurrentAuth = client.authenticate("user@nauta.com.cu", "Pass123", internetCheckConfig = probeConfig)
    assertTrue(concurrentAuth is NautaAuthResult.DuplicateOrBlocked)

    releaseFirstSubmit.complete(Unit)
    assertTrue(firstAuth.await() is NautaAuthResult.Authenticated)
    assertEquals(1, submitCount)

    // Si vuelve a expirar dentro de la ventana de cooldown, auto-reauth queda bloqueado
    portalExpired = true
    currentTimeMs += 1_000L
    val cooldownBlocked = client.attemptAutoReauthIfAllowed("user@nauta.com.cu", "Pass123", internetCheckConfig = probeConfig)
    assertTrue(cooldownBlocked is NautaAuthResult.DuplicateOrBlocked)
    assertEquals(1, submitCount)

    // Pasado el cooldown y con EXPIRED_VERIFIED confirmado, se permite una única reautenticación
    currentTimeMs += 6_000L
    val allowedReauth = client.attemptAutoReauthIfAllowed("user@nauta.com.cu", "Pass123", internetCheckConfig = probeConfig)
    assertTrue(allowedReauth is NautaAuthResult.Authenticated)
    assertEquals(2, submitCount)
  }

  @Test
  fun `after in-app authenticate discovers online_do candidate, querySessionStatus queries it automatically with cookies`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      var queryEndpointCalled = false
      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url.startsWith("https://secure.etecsa.net:8443") &&
              !url.contains("submit") &&
              !url.contains("online.do") ->
              respond(
                content = sampleLoginHtml,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.SetCookie, "JSESSIONID=live_sess_444; Path=/"),
              )
            url.contains("/auth/submit") ->
              respond(
                content =
                  """
                  <html xmlns="http://www.w3.org/1999/xhtml"><body>
                    <script>
                      window.open("/web/online.do?ATTRIBUTE_UUID=uuid_post_555");
                    </script>
                  </body></html>
                  """.trimIndent(),
                status = HttpStatusCode.OK,
              )
            url.contains("/web/online.do") -> {
              queryEndpointCalled = true
              assertTrue(request.headers[HttpHeaders.Cookie].orEmpty().contains("JSESSIONID=live_sess_444"))
              respond(
                content = "<html><body>Usuario conectado. Tiempo restante: 01:05:00</body></html>",
                status = HttpStatusCode.OK,
              )
            }
            url.contains("generate_204") -> respond("", HttpStatusCode.NoContent)
            else -> respond("", HttpStatusCode.NotFound)
          }
        }

      val client = NautaClient(engine, InternetChecker(engine, logger), logger)
      client.inspectPortal()
      val auth = client.authenticate("user@nauta.com.cu", "Pass123", internetCheckConfig = probeConfig)
      assertTrue(auth is NautaAuthResult.Authenticated)

      val queryRes = client.querySessionStatus(probeConfig) as SessionQueryResult.StatusEvaluated
      assertTrue(queryEndpointCalled)
      assertEquals(NautaSessionState.ACTIVE_VERIFIED, queryRes.info.state)
      assertEquals(3900L, (queryRes.info.remainingTime as RemainingTimeResult.Confirmed).remainingSeconds)
      assertEquals("uuid_post_555", client.currentDataSession()?.capturedFields?.get("ATTRIBUTE_UUID")?.value)
    }

  @Test
  fun `after in-app authenticate without query candidate, probes portalEntryUrl and keeps INTERNET_AVAILABLE_SESSION_UNVERIFIED if login form returned`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      var portalFallbackHits = 0
      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url.startsWith("https://secure.etecsa.net:8443") && !url.contains("submit") -> {
              portalFallbackHits++
              respond(sampleLoginHtml, HttpStatusCode.OK)
            }
            url.contains("/auth/submit") ->
              respond("<html><body>OK sin detalles</body></html>", HttpStatusCode.OK)
            url.contains("generate_204") -> respond("", HttpStatusCode.NoContent)
            else -> respond("", HttpStatusCode.NotFound)
          }
        }

      val client = NautaClient(engine, InternetChecker(engine, logger), logger)
      client.inspectPortal()
      client.authenticate("user@nauta.com.cu", "Pass123", internetCheckConfig = probeConfig)

      val queryRes = client.querySessionStatus(probeConfig) as SessionQueryResult.StatusEvaluated
      assertEquals(2, portalFallbackHits) // 1 en inspectPortal + 1 en fallback de querySessionStatus
      assertEquals(1, queryRes.info.queryAttemptsMade)
      assertEquals(NautaSessionState.INTERNET_AVAILABLE_SESSION_UNVERIFIED, queryRes.info.state)
      assertEquals(AutoReauthDecision.BLOCKED_INTERNET_AVAILABLE_WAIT, queryRes.info.autoReauthDecision)
    }

  @Test
  fun `EtecsaQueryServlet override sends POST with op=getLeftTime and parses plain HH_MM_SS`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      var sawPostMethod = false
      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url.contains("EtecsaQueryServlet") -> {
              sawPostMethod = request.method.value == "POST"
              respond("00:50:00", HttpStatusCode.OK)
            }
            url.contains("generate_204") -> respond("", HttpStatusCode.NoContent)
            else -> respond("", HttpStatusCode.NotFound)
          }
        }

      val client = NautaClient(engine, InternetChecker(engine, logger), logger)
      val res =
        client.querySessionStatus(
          internetCheckConfig = probeConfig,
          queryEndpointOverride = "https://secure.etecsa.net:8443/EtecsaQueryServlet",
        ) as SessionQueryResult.StatusEvaluated

      assertTrue(sawPostMethod)
      assertEquals(NautaSessionState.ACTIVE_VERIFIED, res.info.state)
      assertEquals(3000L, (res.info.remainingTime as RemainingTimeResult.Confirmed).remainingSeconds)
    }

  @Test
  fun `EtecsaQueryServlet returning errorop yields INCONCLUSIVE and blocks reauth`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url.contains("EtecsaQueryServlet") -> respond("errorop", HttpStatusCode.OK)
            url.contains("generate_204") -> respond("", HttpStatusCode.NoContent)
            else -> respond("", HttpStatusCode.NotFound)
          }
        }

      val client = NautaClient(engine, InternetChecker(engine, logger), logger)
      val res =
        client.querySessionStatus(
          internetCheckConfig = probeConfig,
          queryEndpointOverride = "https://secure.etecsa.net:8443/EtecsaQueryServlet",
        ) as SessionQueryResult.StatusEvaluated

      assertEquals(NautaSessionState.INCONCLUSIVE, res.info.state)
      assertEquals(AutoReauthDecision.BLOCKED_INCONCLUSIVE, res.info.autoReauthDecision)
      assertTrue(res.info.remainingTime is RemainingTimeResult.Unavailable)
      assertTrue(res.info.note.contains("errorop"))
    }

  @Test
  fun `authenticate follows successpage when LoginServlet returns Bienvenido with 204 active and feeds ATTRIBUTE_UUID to EtecsaQueryServlet`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      val loginHtmlWithSuccessPage =
        """
        <html><head><title>Bienvenido</title></head><body>
          <form action="https://secure.etecsa.net:8443//LoginServlet" method="POST">
            <input type="hidden" name="CSRFHW" value="csrf_real_1" />
            <input type="hidden" name="wlanuserip" value="10.212.95.83" />
            <input type="hidden" name="successpage" value="/nauta_etecsa/OnlineURL/pc_index.jsp" />
            <input type="text" name="username" />
            <input type="password" name="password" />
          </form>
        </body></html>
        """.trimIndent()

      var queryReceivedUuid: String? = null
      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url == "https://secure.etecsa.net:8443" ->
              respond(
                content = loginHtmlWithSuccessPage,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.SetCookie, "JSESSIONID=sess_abc; Path=/"),
              )
            url.contains("//LoginServlet") ->
              respond(
                content =
                  """
                  <html><head><title>Bienvenido</title></head><body>
                    <script>var q = "/EtecsaQueryServlet";</script>
                    $loginHtmlWithSuccessPage
                  </body></html>
                  """.trimIndent(),
                status = HttpStatusCode.OK,
              )
            url.contains("/nauta_etecsa/OnlineURL/pc_index.jsp") ->
              respond(
                content =
                  """
                  <html><body>
                    <h2>Usuario conectado</h2>
                    <script>var ATTRIBUTE_UUID = "uuid_from_successpage";</script>
                    <a href="/EtecsaQueryServlet">Tiempo</a>
                  </body></html>
                  """.trimIndent(),
                status = HttpStatusCode.OK,
              )
            url.contains("/EtecsaQueryServlet") -> {
              val bodyText = request.body.toString()
              queryReceivedUuid = bodyText
              respond("00:45:00", HttpStatusCode.OK)
            }
            url.contains("generate_204") -> respond("", HttpStatusCode.NoContent)
            else -> respond("", HttpStatusCode.NotFound)
          }
        }

      val client = NautaClient(engine, InternetChecker(engine, logger), logger)
      client.inspectPortal()
      val auth = client.authenticate("user@nauta.com.cu", "Pass123", internetCheckConfig = probeConfig)
      assertTrue(auth is NautaAuthResult.Authenticated)
      val authOk = auth as NautaAuthResult.Authenticated
      assertEquals("https://secure.etecsa.net:8443/nauta_etecsa/OnlineURL/pc_index.jsp", authOk.redirectTarget)
      assertEquals(NautaSessionState.ACTIVE_VERIFIED, authOk.sessionInfo?.state)
      assertEquals("uuid_from_successpage", authOk.dataSession?.capturedFields?.get("ATTRIBUTE_UUID")?.value)

      val queryRes = client.querySessionStatus(probeConfig) as SessionQueryResult.StatusEvaluated
      assertEquals(NautaSessionState.ACTIVE_VERIFIED, queryRes.info.state)
      assertEquals(2700L, (queryRes.info.remainingTime as RemainingTimeResult.Confirmed).remainingSeconds)
      assertTrue(queryReceivedUuid != null)
    }

  @Test
  fun `inspectPortalWithCaptiveDiscovery captures HTTP 302 redirect to HTTPS portal and falls back on 204`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      var captiveOpen = false
      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url.startsWith("http://connectivitycheck.gstatic.com/generate_204") -> {
              if (!captiveOpen) {
                respond(
                  content = "",
                  status = HttpStatusCode.Found,
                  headers =
                    headersOf(
                      HttpHeaders.Location,
                      "https://secure.etecsa.net:8443/?wlanuserip=10.212.95.83&wlanacname=NAS_TEST&firsturl=http://www.google.com",
                    ),
                )
              } else {
                respond("", HttpStatusCode.NoContent)
              }
            }
            url.startsWith("https://secure.etecsa.net:8443") ->
              respond(
                content =
                  """
                  <html><body>
                    <form action="/auth/submit" method="POST">
                      <input type="hidden" name="CSRFHW" value="tok_captive_999" />
                      <input type="hidden" name="wlanuserip" value="10.212.95.83" />
                      <input type="text" name="username" />
                      <input type="password" name="password" />
                    </form>
                  </body></html>
                  """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.SetCookie, "JSESSIONID=captive_cookie_1; Path=/"),
              )
            else -> respond("", HttpStatusCode.NotFound)
          }
        }

      val client = NautaClient(engine, InternetChecker(engine, logger), logger)

      val captiveInsp = client.inspectPortalWithCaptiveDiscovery()
      assertTrue(captiveInsp is PortalInspectionResult.Success)
      val report = (captiveInsp as PortalInspectionResult.Success).report
      assertEquals(PortalDiscoveryMode.HTTP_CAPTIVE_REDIRECT, report.discoveryMode)
      assertEquals("NAS_TEST", client.currentDataSession()?.capturedFields?.get("wlanacname")?.value)
      assertEquals("10.212.95.83", client.currentDataSession()?.capturedFields?.get("wlanuserip")?.value)
      assertEquals("http://www.google.com", client.currentDataSession()?.capturedFields?.get("firsturl")?.value)

      captiveOpen = true
      val directFallback = client.inspectPortalWithCaptiveDiscovery() as PortalInspectionResult.Success
      assertEquals(PortalDiscoveryMode.DIRECT_HTTPS, directFallback.report.discoveryMode)
      assertTrue(directFallback.report.captiveDiscoveryNote.orEmpty().contains("204"))
    }

  @Test
  fun `EtecsaQueryServlet sends only clean SuitETECSA parameters and Referer, excluding login form fields and username`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      val realisticFormHtml =
        """
        <html><head><title>Bienvenido</title></head><body>
          <form action="https://secure.etecsa.net:8443//LoginServlet" method="POST">
            <input type="hidden" name="CSRFHW" value="csrf_tok_real" />
            <input type="hidden" name="wlanuserip" value="10.212.95.83" />
            <input type="hidden" name="loggerId" value="20261129123456+user" />
            <input type="hidden" name="firsturl" value="notFound.jsp" />
            <input type="hidden" name="gotopage" value="/nauta_etecsa/LoginURL/pc_login.jsp" />
            <input type="hidden" name="successpage" value="/nauta_etecsa/OnlineURL/pc_index.jsp" />
            <input type="hidden" name="lang" value="es_ES" />
            <input type="text" name="username" />
            <input type="password" name="password" />
          </form>
        </body></html>
        """.trimIndent()

      var capturedServletParams: Parameters = Parameters.Empty
      var capturedReferer: String? = null

      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url == "https://secure.etecsa.net:8443" ->
              respond(
                content = realisticFormHtml,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.SetCookie, "JSESSIONID=sess_clean_1; Path=/"),
              )
            url.contains("//LoginServlet") ->
              respond(
                content =
                  """
                  <html><body>
                    <script>
                      var q = "/EtecsaQueryServlet";
                      window.open("/web/online.do?ATTRIBUTE_UUID=uuid_clean_777");
                    </script>
                  </body></html>
                  """.trimIndent(),
                status = HttpStatusCode.OK,
              )
            url.contains("/EtecsaQueryServlet") -> {
              capturedServletParams = (request.body as FormDataContent).formData
              capturedReferer = request.headers[HttpHeaders.Referrer]
              respond("01:02:03", HttpStatusCode.OK)
            }
            url.contains("generate_204") -> respond("", HttpStatusCode.NoContent)
            else -> respond("", HttpStatusCode.NotFound)
          }
        }

      val client = NautaClient(engine, InternetChecker(engine, logger), logger)
      client.inspectPortal()
      client.authenticate("user@nauta.com.cu", "Pass123", internetCheckConfig = probeConfig)

      val queryRes =
        client.querySessionStatus(
          internetCheckConfig = probeConfig,
          queryEndpointOverride = "https://secure.etecsa.net:8443/EtecsaQueryServlet",
        ) as SessionQueryResult.StatusEvaluated

      assertEquals(NautaSessionState.ACTIVE_VERIFIED, queryRes.info.state)
      assertEquals("getLeftTime", capturedServletParams["op"])
      assertEquals("uuid_clean_777", capturedServletParams["ATTRIBUTE_UUID"])
      assertEquals("csrf_tok_real", capturedServletParams["CSRFHW"])
      assertEquals("10.212.95.83", capturedServletParams["wlanuserip"])
      assertEquals("20261129123456+user", capturedServletParams["loggerId"])

      assertFalse(capturedServletParams.contains("firsturl"))
      assertFalse(capturedServletParams.contains("gotopage"))
      assertFalse(capturedServletParams.contains("successpage"))
      assertFalse(capturedServletParams.contains("lang"))
      assertFalse(capturedServletParams.contains("username"))
      assertEquals("https://secure.etecsa.net:8443//LoginServlet", capturedReferer)
      assertTrue(queryRes.info.sentQueryParamNames.contains("ATTRIBUTE_UUID"))
      assertFalse(queryRes.info.sentQueryParamNames.contains("firsturl"))
    }

  @Test
  fun `EtecsaQueryServlet errorop retries with transient username and without loggerId while keeping username out of DataSession and logs`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      val seenParamSets = mutableListOf<Parameters>()

      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url == "https://secure.etecsa.net:8443" ->
              respond(
                content =
                  """
                  <html><body>
                    <form action="https://secure.etecsa.net:8443//LoginServlet" method="POST">
                      <input type="hidden" name="CSRFHW" value="csrf_tok_2" />
                      <input type="hidden" name="wlanuserip" value="10.212.95.83" />
                      <input type="hidden" name="loggerId" value="20261129+raw" />
                      <input type="text" name="username" />
                      <input type="password" name="password" />
                    </form>
                  </body></html>
                  """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.SetCookie, "JSESSIONID=sess_fb_1; Path=/"),
              )
            url.contains("//LoginServlet") ->
              respond(
                content =
                  """
                  <html><body>
                    <script>
                      var q = "/EtecsaQueryServlet";
                      window.open("/web/online.do?ATTRIBUTE_UUID=uuid_fb_999");
                    </script>
                  </body></html>
                  """.trimIndent(),
                status = HttpStatusCode.OK,
              )
            url.contains("/EtecsaQueryServlet") -> {
              val params = (request.body as FormDataContent).formData
              seenParamSets.add(params)
              // Simula portal que exige username y rechaza loggerId de login
              if (params.contains("username") && !params.contains("loggerId")) {
                respond("02:15:30", HttpStatusCode.OK)
              } else {
                respond("errorop", HttpStatusCode.OK)
              }
            }
            url.contains("generate_204") -> respond("", HttpStatusCode.NoContent)
            else -> respond("", HttpStatusCode.NotFound)
          }
        }

      val client = NautaClient(engine, InternetChecker(engine, logger), logger)
      client.inspectPortal()
      client.authenticate("privuser@nauta.com.cu", "SecretPass!", internetCheckConfig = probeConfig)

      val queryRes =
        client.querySessionStatus(
          internetCheckConfig = probeConfig,
          queryEndpointOverride = "https://secure.etecsa.net:8443/EtecsaQueryServlet",
        ) as SessionQueryResult.StatusEvaluated

      assertEquals(3, seenParamSets.size)
      assertFalse(seenParamSets[0].contains("username"))
      assertTrue(seenParamSets[1].contains("username") && seenParamSets[1].contains("loggerId"))
      assertTrue(seenParamSets[2].contains("username") && !seenParamSets[2].contains("loggerId"))

      assertEquals(NautaSessionState.ACTIVE_VERIFIED, queryRes.info.state)
      assertEquals(8130L, (queryRes.info.remainingTime as RemainingTimeResult.Confirmed).remainingSeconds)
      assertTrue(queryRes.info.sentQueryParamNames.contains("username"))
      assertFalse(queryRes.info.sentQueryParamNames.contains("loggerId"))
      assertFalse(client.currentDataSession()?.capturedFields?.containsKey("username") == true)

      val allLogs = logger.entries.value.joinToString("\n") { it.message }
      assertFalse(allLogs.contains("privuser@nauta.com.cu"))
      assertFalse(allLogs.contains("SecretPass!"))
    }

  @Test
  fun `transient SSLException connection closed retries and preserves DataSession and INTERNET_AVAILABLE_SESSION_UNVERIFIED`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      var queryHits = 0
      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url == "https://secure.etecsa.net:8443" ->
              respond(
                content =
                  """
                  <html><body>
                    <form action="https://secure.etecsa.net:8443//LoginServlet" method="POST">
                      <input type="hidden" name="CSRFHW" value="csrf_ssl_1" />
                      <input type="hidden" name="wlanuserip" value="10.212.95.83" />
                      <input type="hidden" name="ssid" value="WIFI_ETECSA" />
                      <input type="text" name="username" />
                      <input type="password" name="password" />
                    </form>
                  </body></html>
                  """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.SetCookie, "JSESSIONID=sess_ssl_1; Path=/"),
              )
            url.contains("//LoginServlet") ->
              respond(
                content =
                  """
                  <html><body>
                    <script>
                      var q = "/EtecsaQueryServlet";
                      window.open("/web/online.do?ATTRIBUTE_UUID=uuid_ssl_999");
                    </script>
                  </body></html>
                  """.trimIndent(),
                status = HttpStatusCode.OK,
              )
            url.contains("/EtecsaQueryServlet") -> {
              queryHits++
              throw SSLException("connection closed")
            }
            url.contains("generate_204") -> respond("", HttpStatusCode.NoContent)
            else -> respond("", HttpStatusCode.NotFound)
          }
        }

      val client =
        NautaClient(
          engine = engine,
          internetChecker = InternetChecker(engine, logger),
          logger = logger,
          config =
            NautaClientConfig(
              maxSessionQueryRetries = 2,
              sessionQueryRetryDelayMs = 0L,
            ),
        )
      client.inspectPortal()
      client.authenticate("user@nauta.com.cu", "Pass123", internetCheckConfig = probeConfig)

      val queryRes =
        client.querySessionStatus(
          internetCheckConfig = probeConfig,
          queryEndpointOverride = "https://secure.etecsa.net:8443/EtecsaQueryServlet",
        ) as SessionQueryResult.StatusEvaluated

      assertEquals(3, queryHits)
      assertEquals(NautaSessionState.INTERNET_AVAILABLE_SESSION_UNVERIFIED, queryRes.info.state)
      assertTrue(queryRes.info.sentQueryParamNames.contains("ssid"))
      assertEquals("uuid_ssl_999", queryRes.dataSessionSummary?.capturedFields?.get("ATTRIBUTE_UUID")?.value)
    }

  @Test
  fun `certificate SSLHandshakeException still returns TlsError while preserving verified DataSession`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url == "https://secure.etecsa.net:8443" ->
              respond(sampleLoginHtml, HttpStatusCode.OK)
            url.contains("/auth/submit") ->
              respond(
                content =
                  """
                  <html><body>
                    <script>window.open("/web/online.do?ATTRIBUTE_UUID=uuid_cert_keep");</script>
                  </body></html>
                  """.trimIndent(),
                status = HttpStatusCode.OK,
              )
            url.contains("/EtecsaQueryServlet") ->
              throw SSLHandshakeException("Trust anchor for certification path not found")
            url.contains("generate_204") -> respond("", HttpStatusCode.NoContent)
            else -> respond("", HttpStatusCode.NotFound)
          }
        }

      val client = NautaClient(engine, InternetChecker(engine, logger), logger)
      client.inspectPortal()
      client.authenticate("user@nauta.com.cu", "Pass123", internetCheckConfig = probeConfig)

      val queryRes =
        client.querySessionStatus(
          internetCheckConfig = probeConfig,
          queryEndpointOverride = "https://secure.etecsa.net:8443/EtecsaQueryServlet",
        )
      assertTrue(queryRes is SessionQueryResult.TlsError)
      val tlsErr = queryRes as SessionQueryResult.TlsError
      assertEquals(
        "uuid_cert_keep",
        tlsErr.preservedDataSession?.capturedFields?.get("ATTRIBUTE_UUID")?.value,
      )
    }

  @Test
  fun `logout returning HTTP 200 with logoutcallback FAILURE yields Unavailable and preserves session`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url == "https://secure.etecsa.net:8443" -> respond(sampleLoginHtml, HttpStatusCode.OK)
            url.contains("/auth/submit") ->
              respond(
                content =
                  """
                  <html><body>
                    <script>window.open("/web/online.do?ATTRIBUTE_UUID=uuid_keep_on_fail");</script>
                  </body></html>
                  """.trimIndent(),
                status = HttpStatusCode.OK,
              )
            url.contains("/LogoutServlet") ->
              respond("logoutcallback('FAILURE');", HttpStatusCode.OK)
            url.contains("generate_204") ->
              respond("", HttpStatusCode.NoContent)
            else -> respond("", HttpStatusCode.NotFound)
          }
        }

      val client = NautaClient(engine, InternetChecker(engine, logger), logger)
      client.inspectPortal()
      client.authenticate("user@nauta.com.cu", "Pass123", internetCheckConfig = probeConfig)

      val logoutRes = client.logout("user@nauta.com.cu")
      assertTrue(logoutRes is NautaLogoutResult.Unavailable)
      assertTrue((logoutRes as NautaLogoutResult.Unavailable).reason.contains("FAILURE"))
      assertEquals(
        "uuid_keep_on_fail",
        client.currentDataSession()?.capturedFields?.get("ATTRIBUTE_UUID")?.value,
      )
    }
}
