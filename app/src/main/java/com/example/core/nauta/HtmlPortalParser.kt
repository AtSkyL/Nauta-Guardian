package com.example.core.nauta

import java.net.URI

data class ParsedPortalDocument(
  val forms: List<InspectedForm>,
  val rawHiddenDefaultsByFormIndex: Map<Int, Map<String, String>>,
  val hints: List<String>,
  val looksLikeActiveSessionPage: Boolean,
  val looksLikeLoginRejected: Boolean,
  val rejectedReason: String?,
  val verifiedRemainingSeconds: Long?,
  val verifiedElapsedSeconds: Long?,
)

object HtmlPortalParser {
  private val formRegex =
    Regex("""(?is)<form\b([^>]*)>(.*?)</form>""")
  private val inputRegex =
    Regex("""(?is)<input\b([^>]*)/?>""")
  private val attrRegex =
    Regex("""(?is)([a-zA-Z0-9_:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))""")
  private val titleRegex = Regex("""(?is)<title[^>]*>(.*?)</title>""")

  private val sensitiveFieldKeywords =
    listOf("pass", "pwd", "token", "csrf", "secret", "uuid", "session")

  fun parse(html: String, baseUrl: String): ParsedPortalDocument {
    val forms = mutableListOf<InspectedForm>()
    val rawHiddenByForm = mutableMapOf<Int, Map<String, String>>()

    formRegex.findAll(html).forEachIndexed { index, match ->
      val formAttrs = parseAttributes(match.groupValues[1])
      val formBody = match.groupValues[2]
      val rawAction = formAttrs["action"]
      val resolvedAction = resolveUrl(baseUrl, rawAction)
      val method = (formAttrs["method"] ?: "GET").uppercase()

      val fields = mutableListOf<InspectedField>()
      val safeHiddenDefaults = linkedMapOf<String, String>()
      val rawHiddenDefaults = linkedMapOf<String, String>()

      inputRegex.findAll(formBody).forEach { inputMatch ->
        val inputAttrs = parseAttributes(inputMatch.groupValues[1])
        val name = inputAttrs["name"]?.trim().orEmpty()
        if (name.isNotEmpty()) {
          val type = (inputAttrs["type"] ?: "text").lowercase()
          val rawValue = inputAttrs["value"].orEmpty()
          val isSensitive =
            type == "password" ||
              sensitiveFieldKeywords.any { keyword -> name.contains(keyword, ignoreCase = true) }

          val preview =
            when {
              rawValue.isEmpty() -> null
              isSensitive -> "[REDACTED]"
              else -> rawValue.take(40)
            }

          fields.add(
            InspectedField(
              name = name,
              type = type,
              hasNonEmptyDefault = rawValue.isNotEmpty(),
              sanitizedDefaultPreview = preview,
            )
          )

          if (type == "hidden" && rawValue.isNotEmpty()) {
            rawHiddenDefaults[name] = rawValue
            if (!isSensitive) {
              safeHiddenDefaults[name] = rawValue
            }
          }
        }
      }

      val usernameCandidate =
        fields.firstOrNull {
          it.type != "hidden" &&
            it.type != "password" &&
            it.type != "submit" &&
            it.type != "button" &&
            (it.name.contains("user", ignoreCase = true) ||
              it.name.contains("nombre", ignoreCase = true) ||
              it.name.contains("login", ignoreCase = true) ||
              it.name.contains("email", ignoreCase = true) ||
              it.type == "text" ||
              it.type == "email")
        }?.name

      val passwordCandidate =
        fields.firstOrNull {
          it.type == "password" ||
            it.name.contains("pass", ignoreCase = true) ||
            it.name.contains("clave", ignoreCase = true)
        }?.name

      rawHiddenByForm[index] = rawHiddenDefaults
      forms.add(
        InspectedForm(
          actionUrl = resolvedAction,
          method = method,
          fields = fields,
          usernameFieldCandidate = usernameCandidate,
          passwordFieldCandidate = passwordCandidate,
          nonSensitiveHiddenDefaults = safeHiddenDefaults,
        )
      )
    }

    val hints = mutableListOf<String>()
    val title = titleRegex.find(html)?.groupValues?.getOrNull(1)?.trim()?.take(80)
    if (!title.isNullOrBlank()) {
      hints.add("Título HTML: $title")
    }

    val lower = html.lowercase()
    val looksActive =
      (lower.contains("sesión iniciada") ||
        lower.contains("sesion iniciada") ||
        lower.contains("already connected") ||
        lower.contains("usuario conectado") ||
        lower.contains("logout") ||
        lower.contains("cerrar sesión") ||
        lower.contains("cerrar sesion")) &&
        forms.none { it.passwordFieldCandidate != null }

    val looksRejected =
      lower.contains("usuario o contraseña incorrect") ||
        lower.contains("usuario o contrasena incorrect") ||
        lower.contains("invalid username") ||
        lower.contains("authentication failed") ||
        lower.contains("credenciales") && lower.contains("error") ||
        lower.contains("no se pudo autenticar") ||
        lower.contains("el usuario no existe") ||
        lower.contains("saldo insuficiente") ||
        lower.contains("sin saldo")

    val rejectedReason =
      when {
        lower.contains("saldo insuficiente") || lower.contains("sin saldo") ->
          "El portal indica saldo o tiempo insuficiente."
        looksRejected -> "El portal rechazó las credenciales o el usuario."
        else -> null
      }

    if (looksActive) {
      hints.add("Se detectaron indicadores de sesión activa en la respuesta HTML.")
    }
    if (forms.isEmpty()) {
      hints.add("No se detectaron etiquetas <form> en el documento recibido.")
    } else {
      hints.add("Se detectaron ${forms.size} formulario(s) HTML.")
    }

    return ParsedPortalDocument(
      forms = forms,
      rawHiddenDefaultsByFormIndex = rawHiddenByForm,
      hints = hints,
      looksLikeActiveSessionPage = looksActive,
      looksLikeLoginRejected = looksRejected,
      rejectedReason = rejectedReason,
      verifiedRemainingSeconds = extractDurationSeconds(html, listOf("tiempo restante", "remaining time", "disponible")),
      verifiedElapsedSeconds = extractDurationSeconds(html, listOf("tiempo conectado", "elapsed", "tiempo de conexión")),
    )
  }

  private fun extractDurationSeconds(html: String, labels: List<String>): Long? {
    for (label in labels) {
      val regex = Regex("""(?is)${Regex.escape(label)}[^0-9]{0,24}(\d{1,3}):(\d{2}):(\d{2})""")
      val match = regex.find(html) ?: continue
      val h = match.groupValues[1].toLongOrNull() ?: continue
      val m = match.groupValues[2].toLongOrNull() ?: continue
      val s = match.groupValues[3].toLongOrNull() ?: continue
      return h * 3600L + m * 60L + s
    }
    return null
  }

  private fun parseAttributes(raw: String): Map<String, String> {
    val map = linkedMapOf<String, String>()
    attrRegex.findAll(raw).forEach { m ->
      val key = m.groupValues[1].lowercase()
      val value =
        m.groupValues[2].ifEmpty { m.groupValues[3].ifEmpty { m.groupValues[4] } }
      map[key] = value
    }
    return map
  }

  private fun resolveUrl(baseUrl: String, action: String?): String? {
    if (action == null) return baseUrl
    val trimmed = action.trim()
    if (trimmed.isEmpty()) return baseUrl
    return runCatching {
      URI(baseUrl).resolve(trimmed).toString()
    }.getOrElse { trimmed }
  }
}
