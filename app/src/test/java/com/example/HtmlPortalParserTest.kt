package com.example

import com.example.core.nauta.HtmlPortalParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlPortalParserTest {

  @Test
  fun `extracts form fields and redacts sensitive hidden or password values`() {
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
  }

  @Test
  fun `detects active session cue when no password field exists`() {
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
    assertEquals(5100L, parsed.verifiedRemainingSeconds)
  }
}
