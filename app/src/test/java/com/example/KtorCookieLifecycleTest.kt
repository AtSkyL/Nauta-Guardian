package com.example

import com.example.core.connectivity.InternetChecker
import com.example.core.connectivity.InternetCheckerConfig
import com.example.core.connectivity.ProbeEndpoint
import com.example.core.logging.InMemoryDiagnosticLogger
import com.example.core.nauta.NautaClient
import com.example.core.nauta.NautaClientConfig
import com.example.core.nauta.PortalInspectionResult
import com.example.core.nauta.SessionQueryResult
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas unitarias enfocadas en verificar el comportamiento concreto de Ktor AcceptAllCookiesStorage
 * en memoria respecto a RFC 6265 (sin aislamiento artificial por puerto).
 */
class KtorCookieLifecycleTest {

  @Test
  fun `captures Set-Cookie and forwards Cookie across same storage respecting Domain, Path and Secure`() =
    runTest {
      val storage = AcceptAllCookiesStorage()
      val seenCookieHeaders = linkedMapOf<String, String>()

      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          seenCookieHeaders[url] = request.headers[HttpHeaders.Cookie].orEmpty()
          when {
            url.startsWith("https://secure.etecsa.net:8443/init") ->
              respond(
                content = "ok",
                status = HttpStatusCode.OK,
                headers =
                  headersOf(
                    HttpHeaders.SetCookie,
                    listOf(
                      "JSESSIONID=sess_value_123; Domain=secure.etecsa.net; Path=/portal; Secure; HttpOnly",
                    ),
                  ),
              )
            else -> respond("ok", HttpStatusCode.OK)
          }
        }

      val client =
        HttpClient(engine) {
          followRedirects = false
          install(HttpCookies) { this.storage = storage }
        }

      // 1. Captura de Set-Cookie sobre HTTPS :8443
      client.get("https://secure.etecsa.net:8443/init")
      val storedCookies = storage.get(Url("https://secure.etecsa.net:8443/portal/query"))
      assertEquals(1, storedCookies.size)
      assertEquals("sess_value_123", storedCookies.first().value)

      // 2. Coincidencia de Domain + Path + Secure (+ puerto 8443)
      client.get("https://secure.etecsa.net:8443/portal/query")
      assertTrue(
        seenCookieHeaders["https://secure.etecsa.net:8443/portal/query"]
          .orEmpty()
          .contains("JSESSIONID=sess_value_123"),
      )

      // 3. Sin aislamiento artificial por puerto: mismo dominio/ruta/HTTPS en puerto 443 también recibe la cookie RFC 6265
      client.get("https://secure.etecsa.net/portal/query")
      assertTrue(
        seenCookieHeaders["https://secure.etecsa.net/portal/query"]
          .orEmpty()
          .contains("JSESSIONID=sess_value_123"),
      )

      // 4. Restricción de Path: ruta fuera de /portal NO recibe JSESSIONID
      client.get("https://secure.etecsa.net:8443/other/page")
      assertFalse(
        seenCookieHeaders["https://secure.etecsa.net:8443/other/page"]
          .orEmpty()
          .contains("JSESSIONID"),
      )

      // 5. Restricción de Domain: otro host NO recibe JSESSIONID
      client.get("https://other.example.com:8443/portal/query")
      assertFalse(
        seenCookieHeaders["https://other.example.com:8443/portal/query"]
          .orEmpty()
          .contains("JSESSIONID"),
      )

      // 6. Restricción Secure: HTTP plano NO recibe cookie Secure
      client.get("http://secure.etecsa.net:8443/portal/query")
      assertFalse(
        seenCookieHeaders["http://secure.etecsa.net:8443/portal/query"]
          .orEmpty()
          .contains("JSESSIONID"),
      )

      client.close()
    }

  @Test
  fun `captures cookies during manual 30x redirects and preserves session only when CookiesStorage is shared`() =
    runTest {
      val sharedStorage = AcceptAllCookiesStorage()
      val seenOnQuery = mutableListOf<String>()
      val logger = InMemoryDiagnosticLogger()
      val probeConfig =
        InternetCheckerConfig(
          endpoints = listOf(ProbeEndpoint("gstatic", "https://connectivitycheck.gstatic.com/generate_204", 204)),
          maxRetriesPerEndpoint = 0,
        )

      val engine =
        MockEngine { request ->
          val url = request.url.toString()
          when {
            url == "https://secure.etecsa.net:8443" || url == "https://secure.etecsa.net:8443/" ->
              respond(
                content = "",
                status = HttpStatusCode.Found,
                headers =
                  headersOf(
                    HttpHeaders.Location to listOf("/portal/login.jsp"),
                    HttpHeaders.SetCookie to listOf("JSESSIONID=redirect_cookie_xyz; Path=/; Secure"),
                  ),
              )
            url.contains("/portal/login.jsp") -> {
              val cookieSent = request.headers[HttpHeaders.Cookie].orEmpty()
              assertTrue("Cookie de redirección 302 debe reenviarse en siguiente salto", cookieSent.contains("JSESSIONID=redirect_cookie_xyz"))
              respond(
                content =
                  """
                  <html><body>
                    <form action="/portal/LoginServlet" method="POST">
                      <input type="text" name="username" />
                      <input type="password" name="password" />
                    </form>
                  </body></html>
                  """.trimIndent(),
                status = HttpStatusCode.OK,
              )
            }
            url.contains("/portal/EtecsaQueryServlet") -> {
              val cookieSent = request.headers[HttpHeaders.Cookie].orEmpty()
              seenOnQuery.add(cookieSent)
              if (cookieSent.contains("JSESSIONID=redirect_cookie_xyz")) {
                respond("00:45:00", HttpStatusCode.OK)
              } else {
                respond("<html><body>Sesión expirada</body></html>", HttpStatusCode.OK)
              }
            }
            url.contains("generate_204") -> respond("", HttpStatusCode.NoContent)
            else -> respond("", HttpStatusCode.NotFound)
          }
        }

      val clientConfig =
        NautaClientConfig(
          portalEntryUrl = "https://secure.etecsa.net:8443",
          experimentalQueryEndpoint = "https://secure.etecsa.net:8443/portal/EtecsaQueryServlet",
          maxSessionQueryRetries = 0,
        )

      val firstClient =
        NautaClient(
          engine = engine,
          internetChecker = InternetChecker(engine, logger),
          logger = logger,
          config = clientConfig,
          cookieStorage = sharedStorage,
        )

      val insp = firstClient.inspectPortal()
      assertTrue(insp is PortalInspectionResult.Success)
      assertTrue((insp as PortalInspectionResult.Success).report.cookieNamesOnly.contains("JSESSIONID"))

      // Nueva instancia compartiendo el mismo CookiesStorage en memoria SÍ conserva y reenvía JSESSIONID
      val secondClientShared =
        NautaClient(
          engine = engine,
          internetChecker = InternetChecker(engine, logger),
          logger = logger,
          config = clientConfig,
          cookieStorage = sharedStorage,
        )
      val sharedQuery = secondClientShared.querySessionStatus(probeConfig)
      assertTrue(sharedQuery is SessionQueryResult.StatusEvaluated)
      assertTrue(seenOnQuery.last().contains("JSESSIONID=redirect_cookie_xyz"))

      // Nueva instancia con almacenamiento aislado NO recibe JSESSIONID
      val thirdClientIsolated =
        NautaClient(
          engine = engine,
          internetChecker = InternetChecker(engine, logger),
          logger = logger,
          config = clientConfig,
          cookieStorage = AcceptAllCookiesStorage(),
        )
      thirdClientIsolated.querySessionStatus(probeConfig)
      assertEquals("", seenOnQuery.last())

      // Ningún valor de cookie debe fugarse a los logs
      val allLogs = logger.entries.value.joinToString("\n") { it.message }
      assertFalse(allLogs.contains("redirect_cookie_xyz"))

      firstClient.close()
      secondClientShared.close()
      thirdClientIsolated.close()
    }
}
