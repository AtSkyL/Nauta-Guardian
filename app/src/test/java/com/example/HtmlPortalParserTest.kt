package com.example

import com.example.core.nauta.FieldOrigin
import com.example.core.nauta.HtmlPortalParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlPortalParserTest {

  @Test
  fun `extracts form fields and tags observed portal origin without inventing ATTRIBUTE_UUID`() {
    val html =
      """
      <html>
        <head><title>Portal Test</title></head>
        <body>
          <form action="/login.do" method="post">
            <input type="hidden" name="CSRFHW" value="secret_csrf_123" />
            <input type="hidden" name="wlanuserip" value="10.10.10.2" />
            <input type="text" name="username" value="" />
            <input type="password" name="password" value="prepopulated_secret" />
          </form>
        </body>
      </html>
      """.trimIndent()

    val parsed = HtmlPortalParser.parse(html, "https://secure.etecsa.net:8443/index.jsp")
    assertEquals(1, parsed.forms.size)
    val form = parsed.forms.first()
    assertEquals("https://secure.etecsa.net:8443/login.do", form.actionUrl)
    assertEquals("POST", form.method)
    assertEquals("username", form.usernameFieldCandidate)
    assertEquals("password", form.passwordFieldCandidate)

    val csrfPreview = form.fields.first { it.name == "CSRFHW" }.sanitizedDefaultPreview
    assertEquals("[REDACTED]", csrfPreview)
    assertFalse(form.nonSensitiveHiddenDefaults.containsKey("CSRFHW"))
    assertEquals("10.10.10.2", form.nonSensitiveHiddenDefaults["wlanuserip"])
    assertEquals("secret_csrf_123", parsed.rawHiddenDefaultsByFormIndex[0]?.get("CSRFHW"))

    assertEquals(FieldOrigin.OBSERVED_CURRENT_PORTAL, parsed.observedParameters["CSRFHW"]?.origin)
    assertEquals(FieldOrigin.OBSERVED_CURRENT_PORTAL, parsed.observedParameters["wlanuserip"]?.origin)
    assertNull(parsed.observedParameters["ATTRIBUTE_UUID"])
  }

  @Test
  fun `detects active session cue and remaining time when no password field exists`() {
    val html =
      """
      <html><body>
        <h2>Usuario conectado</h2>
        <p>Tiempo restante: 01:25:00</p>
        <a href="/logout">Cerrar sesión</a>
      </body></html>
      """.trimIndent()

    val parsed = HtmlPortalParser.parse(html, "https://secure.etecsa.net:8443/status")
    assertTrue(parsed.looksLikeActiveSessionPage)
    assertFalse(parsed.looksLikeSessionExpiredPage)
    assertEquals(5100L, parsed.verifiedRemainingSeconds)
  }

  @Test
  fun `detects explicit session expired cues`() {
    val html =
      """
      <html><body>
        <h2>Sesión expirada</h2>
        <p>Su tiempo de navegación ha finalizado.</p>
      </body></html>
      """.trimIndent()

    val parsed = HtmlPortalParser.parse(html, "https://secure.etecsa.net:8443/status")
    assertTrue(parsed.looksLikeSessionExpiredPage)
    assertFalse(parsed.looksLikeActiveSessionPage)
    assertNull(parsed.verifiedRemainingSeconds)
  }

  @Test
  fun `parses plain HH_MM_SS servlet time response`() {
    val parsed = HtmlPortalParser.parse("02:10:05", "https://secure.etecsa.net:8443/EtecsaQueryServlet")
    assertEquals(7805L, parsed.verifiedRemainingSeconds)
  }

  @Test
  fun `prioritizes online_do or QueryServlet over generic xmlns URLs and extracts script ATTRIBUTE_UUID when present`() {
    val html =
      """
      <html xmlns="http://www.w3.org/1999/xhtml">
        <head><link href="https://secure.etecsa.net:8443/css/style.css" /></head>
        <body>
          <script>
            var ATTRIBUTE_UUID = "uuid_live_987";
            window.open("/web/online.do?CSRFHW=csrf_1&wlanuserip=10.2.2.3&ATTRIBUTE_UUID=uuid_live_987");
          </script>
        </body>
      </html>
      """.trimIndent()

    val parsed = HtmlPortalParser.parse(html, "https://secure.etecsa.net:8443/LoginServlet")
    assertEquals(
      "https://secure.etecsa.net:8443/web/online.do?CSRFHW=csrf_1&wlanuserip=10.2.2.3&ATTRIBUTE_UUID=uuid_live_987",
      parsed.queryEndpointCandidate,
    )
    assertEquals("uuid_live_987", parsed.observedParameters["ATTRIBUTE_UUID"]?.value)
    assertEquals(FieldOrigin.OBSERVED_CURRENT_PORTAL, parsed.observedParameters["ATTRIBUTE_UUID"]?.origin)
    assertTrue(parsed.looksLikeActiveSessionPage)
  }

  @Test
  fun `detects errorop servlet rejection and redacts sensitive values in snippet`() {
    val parsed =
      HtmlPortalParser.parse(
        "<html><body>errorop CSRFHW=secret_token_999</body></html>",
        "https://secure.etecsa.net:8443/EtecsaQueryServlet",
      )
    assertTrue(parsed.looksLikeQueryError)
    assertFalse(parsed.looksLikeActiveSessionPage)
    assertFalse(parsed.looksLikeSessionExpiredPage)
    assertFalse(parsed.sanitizedResponseSnippet.orEmpty().contains("secret_token_999"))
  }

  @Test
  fun `extracts JS redirect target and sanitizes script alerts and script URL params`() {
    val html =
      """
      <html><body>
        <script>
          alert("El usuario ya está conectado token=secret_alert_1");
          location.replace("/nauta_etecsa/OnlineURL/pc_index.jsp?ATTRIBUTE_UUID=uuid_hidden_111");
        </script>
      </body></html>
      """.trimIndent()

    val parsed = HtmlPortalParser.parse(html, "https://secure.etecsa.net:8443//LoginServlet")
    assertEquals(
      "https://secure.etecsa.net:8443/nauta_etecsa/OnlineURL/pc_index.jsp?ATTRIBUTE_UUID=uuid_hidden_111",
      parsed.redirectTargetCandidate,
    )
    assertEquals("uuid_hidden_111", parsed.observedParameters["ATTRIBUTE_UUID"]?.value)
    assertTrue(parsed.scriptAlerts.single().contains("El usuario ya está conectado"))
    assertFalse(parsed.scriptAlerts.single().contains("secret_alert_1"))
    assertTrue(parsed.hints.any { it.contains("pc_index.jsp") && !it.contains("uuid_hidden_111") })
  }

  @Test
  fun `captures ATTRIBUTE_UUID from online_do even when bare EtecsaQueryServlet appears earlier in HTML`() {
    val html =
      """
      <html><body>
        <script>
          var queryUrl = "/EtecsaQueryServlet";
          var onlineUrl = "/web/online.do?CSRFHW=csrf_first&wlanuserip=10.212.95.83&ATTRIBUTE_UUID=uuid_second_456";
        </script>
      </body></html>
      """.trimIndent()

    val parsed = HtmlPortalParser.parse(html, "https://secure.etecsa.net:8443//LoginServlet")
    assertEquals("uuid_second_456", parsed.observedParameters["ATTRIBUTE_UUID"]?.value)
    assertEquals("csrf_first", parsed.observedParameters["CSRFHW"]?.value)
    assertEquals("10.212.95.83", parsed.observedParameters["wlanuserip"]?.value)
    assertTrue(parsed.looksLikeActiveSessionPage)
  }

  @Test
  fun `ignores empty or null JS placeholder declarations before real ATTRIBUTE_UUID assignment`() {
    val html =
      """
      <html><body>
        <script>
          var ATTRIBUTE_UUID = "";
          var loggerId = null;
          ATTRIBUTE_UUID = "real_uuid_789";
          loggerId = "log_real_123";
        </script>
      </body></html>
      """.trimIndent()

    val parsed = HtmlPortalParser.parse(html, "https://secure.etecsa.net:8443/online.do")
    assertEquals("real_uuid_789", parsed.observedParameters["ATTRIBUTE_UUID"]?.value)
    assertEquals("log_real_123", parsed.observedParameters["loggerId"]?.value)
    assertTrue(parsed.looksLikeActiveSessionPage)
  }

  @Test
  fun `active online_do page containing errorop inside script handler is not flagged as query error and extracts getLeftTime keys`() {
    val html =
      """
      <html><head><title>Nauta</title></head><body>
        <h2>Usted está conectado</h2>
        <script>
          var uuidToken = "abcdef1234567890abcdef1234567890";
          function updateTime() {
            $.post("/EtecsaQueryServlet", {
              op: "getLeftTime",
              ATTRIBUTE_UUID: uuidToken,
              CSRFHW: "csrf_v",
              wlanuserip: "10.212.95.83",
              username: "secret_user@nauta.com.cu"
            }, function(res) {
              if (res == "errorop") { alert("alert window error!!!"); }
            });
          }
        </script>
      </body></html>
      """.trimIndent()

    val parsed = HtmlPortalParser.parse(html, "https://secure.etecsa.net:8443/web/online.do")
    assertTrue(parsed.looksLikeActiveSessionPage)
    assertFalse(parsed.looksLikeQueryError)
    assertEquals("abcdef1234567890abcdef1234567890", parsed.observedParameters["ATTRIBUTE_UUID"]?.value)
    assertTrue(parsed.hints.any { it.contains("Claves JS getLeftTime:") && it.contains("username") && !it.contains("secret_user") })
    assertTrue(parsed.hints.any { it.contains("UUID observado: len=32, hex=true") })
  }
}
