package com.example

import com.example.core.connectivity.InternetCheckResult
import com.example.core.connectivity.InternetChecker
import com.example.core.connectivity.InternetCheckerConfig
import com.example.core.connectivity.ProbeEndpoint
import com.example.core.logging.InMemoryDiagnosticLogger
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

class InternetCheckerTest {

  private val testConfig =
    InternetCheckerConfig(
      endpoints =
        listOf(
          ProbeEndpoint("probe1", "https://connectivitycheck.gstatic.com/generate_204", 204),
          ProbeEndpoint("probe2", "https://cp.cloudflare.com/generate_204", 204),
        ),
      maxRetriesPerEndpoint = 0,
    )

  @Test
  fun `returns InternetAvailable when probes respond with 204 empty body`() = runTest {
    val engine =
      MockEngine {
        respond(
          content = "",
          status = HttpStatusCode.NoContent,
        )
      }
    val checker = InternetChecker(engine, InMemoryDiagnosticLogger())
    val result = checker.check(testConfig)
    assertTrue(result is InternetCheckResult.InternetAvailable)
  }

  @Test
  fun `never treats HTTP 200 HTML response on 204 probe as InternetAvailable`() = runTest {
    val engine =
      MockEngine {
        respond(
          content = "<html><body><form action='https://secure.etecsa.net:8443/'>Login</form></body></html>",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, "text/html"),
        )
      }
    val checker = InternetChecker(engine, InMemoryDiagnosticLogger())
    val result = checker.check(testConfig)
    assertTrue(result is InternetCheckResult.CaptivePortalDetected)
  }

  @Test
  fun `detects captive portal on HTTP 302 redirect`() = runTest {
    val engine =
      MockEngine {
        respond(
          content = "",
          status = HttpStatusCode.Found,
          headers = headersOf(HttpHeaders.Location, "https://secure.etecsa.net:8443/"),
        )
      }
    val checker = InternetChecker(engine, InMemoryDiagnosticLogger())
    val result = checker.check(testConfig)
    assertTrue(result is InternetCheckResult.CaptivePortalDetected)
  }

  @Test
  fun `detects captive TLS interception on SSLPeerUnverifiedException`() = runTest {
    val engine = MockEngine { throw SSLPeerUnverifiedException("Hostname mismatch") }
    val checker = InternetChecker(engine, InMemoryDiagnosticLogger())
    val result = checker.check(testConfig)
    assertTrue(result is InternetCheckResult.CaptivePortalDetected)
  }

  @Test
  fun `returns NoInternet when all probes fail with IOException`() = runTest {
    val engine = MockEngine { throw IOException("Network unreachable") }
    val checker = InternetChecker(engine, InMemoryDiagnosticLogger())
    val result = checker.check(testConfig)
    assertTrue(result is InternetCheckResult.NoInternet)
  }
}
