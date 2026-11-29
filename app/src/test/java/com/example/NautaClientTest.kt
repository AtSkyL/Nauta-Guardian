package com.example

import com.example.core.connectivity.InternetChecker
import com.example.core.connectivity.InternetCheckerConfig
import com.example.core.connectivity.ProbeEndpoint
import com.example.core.logging.InMemoryDiagnosticLogger
import com.example.core.nauta.NautaAuthResult
import com.example.core.nauta.NautaClient
import com.example.core.nauta.PortalInspectionResult
import com.example.core.nauta.ProtocolVerificationStatus
import com.example.core.nauta.SessionQueryResult
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.test.runTest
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
  fun `matrix 1 - success requires inspection, cookie handling, and post-auth 204 verification`() =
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
                content = "<html><body>Sesión iniciada</body></html>",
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
      assertTrue((auth as NautaAuthResult.Authenticated).verifiedInternet)

      // Ensure zero secret leakage in logs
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
  fun `session query explicitly returns UnsupportedOrPendingVerification when no time was verified`() =
    runTest {
      val logger = InMemoryDiagnosticLogger()
      val engine = MockEngine { respond("", HttpStatusCode.NoContent) }
      val client = NautaClient(engine, InternetChecker(engine, logger), logger)

      val session = client.querySessionStatus()
      assertTrue(session is SessionQueryResult.UnsupportedOrPendingVerification)
    }
}
