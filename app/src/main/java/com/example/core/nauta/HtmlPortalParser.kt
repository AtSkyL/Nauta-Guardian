package com.example.core.nauta

import com.example.core.logging.LogSanitizer
import java.net.URI

data class ParsedPortalDocument(
  val forms: List<InspectedForm>,
  val rawHiddenDefaultsByFormIndex: Map<Int, Map<String, String>>,
  val hints: List<String>,
  val looksLikeActiveSessionPage: Boolean,
  val looksLikeSessionExpiredPage: Boolean,
  val looksLikeLoginRejected: Boolean,
  val looksLikeQueryError: Boolean,
  val rejectedReason: String?,
  val verifiedRemainingSeconds: Long?,
  val queryEndpointCandidate: String?,
  val observedParameters: Map<String, CapturedProtocolField>,
  val sanitizedResponseSnippet: String?,
  val redirectTargetCandidate: String? = null,
  val scriptAlerts: List<String> = emptyList(),
)

object HtmlPortalParser {
  private val formRegex = Regex("""(?is)<form\b([^>]*)>(.*?)</form>""")
  private val inputRegex = Regex("""(?is)<input\b([^>]*)/?>""")
  private val attrRegex =
    Regex("""(?is)([a-zA-Z0-9_:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))""")
  private val titleRegex = Regex("""(?is)<title[^>]*>(.*?)</title>""")
  private val exactHmsRegex = Regex("""^\s*(\d{1,3}):([0-5]\d):([0-5]\d)\s*$""")

  // Prioriza endpoints específicos de consulta/sesión antes que URLs genéricas del HTML.
  private val specificQueryServletRegex =
    Regex(
      """(?is)(?:["'(=:\s]|^)((?:https?://[^\s"'<>]+)?/[A-Za-z0-9_./-]*(?:EtecsaQueryServlet|QueryServlet|online\.do|getLeftTime)[^\s"'<>]*)""",
    )
  private val jsNavigationUrlRegex =
    Regex(
      """(?is)(?:window\.open|location\.href|location\.replace|action|url)\s*(?:=|\(|:)\s*["']([^"']*(?:online|status|session|query|lefttime|logout)[^"']*)["']""",
    )
  private val trackedScriptParamNames =
    listOf(
      "ATTRIBUTE_UUID",
      "attributeUuid",
      "CSRFHW",
      "wlanuserip",
      "loggerId",
      "wlanacname",
      "wlanuserfirsturl",
    )
  private val metaRefreshRegex =
    Regex(
      """(?is)<meta\b[^>]*http-equiv\s*=\s*["']?refresh["']?[^>]*content\s*=\s*["'][^"']*?\burl\s*=\s*([^"'\s>]+)["']""",
    )
  private val jsRedirectAssignRegex =
    Regex(
      """(?is)(?:window\.location(?:\.href)?|document\.location(?:\.href)?|location\.href)\s*=\s*["']([^"']+)["']|location\.replace\(\s*["']([^"']+)["']\s*\)|window\.open\(\s*["']([^"']+)["']""",
    )
  private val jsAlertRegex =
    Regex("""(?is)\balert\s*\(\s*(?:"([^"\\]*(?:\\.[^"\\]*)*)"|'([^'\\]*(?:\\.[^'\\]*)*)')\s*\)""")
  private val scriptTagRegex = Regex("""(?is)<script\b[^>]*>(.*?)</script>""")
  private val scriptUrlPathRegex =
    Regex("""(?is)["']((?:https?://[^\s"'<>]+)?/[A-Za-z0-9_./?&=%-]{3,})["']""")
  private val scriptAndStyleBlockRegex = Regex("""(?is)<(script|style)\b[^>]*>.*?</\1>""")
  private val htmlTagRegex = Regex("""(?is)<[^>]+>""")
  private val whitespaceRegex = Regex("""\s+""")
  private val queryErrorTokenRegex = Regex("""(?is)\berrorop\b""")

  private val sensitiveFieldKeywords =
    listOf("pass", "pwd", "token", "csrf", "secret", "uuid", "session", "cookie", "loggerid")

  fun parse(html: String, baseUrl: String): ParsedPortalDocument {
    val forms = mutableListOf<InspectedForm>()
    val rawHiddenByForm = mutableMapOf<Int, Map<String, String>>()
    val observedFields = linkedMapOf<String, CapturedProtocolField>()

    extractQueryParams(baseUrl).forEach { (key, value) ->
      observedFields[key] =
        CapturedProtocolField(
          name = key,
          value = value,
          origin = FieldOrigin.OBSERVED_CURRENT_PORTAL,
          isSensitive = isSensitiveFieldName(key, type = "query"),
        )
    }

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
          val isSensitive = isSensitiveFieldName(name, type)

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
            observedFields[name] =
              CapturedProtocolField(
                name = name,
                value = rawValue,
                origin = FieldOrigin.OBSERVED_CURRENT_PORTAL,
                isSensitive = isSensitive,
              )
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

    // Extrae TODOS los candidatos de endpoint de consulta/estado desde HTML/JS y sus querystrings.
    val allEndpointCandidates =
      (specificQueryServletRegex.findAll(html).mapNotNull { it.groupValues.getOrNull(1)?.trim() } +
        jsNavigationUrlRegex.findAll(html).mapNotNull { it.groupValues.getOrNull(1)?.trim() })
        .filter { candidate ->
          candidate.isNotEmpty() &&
            !candidate.contains("LoginServlet", ignoreCase = true) &&
            !candidate.contains("login.do", ignoreCase = true)
        }
        .mapNotNull { resolveUrl(baseUrl, it) }
        .distinct()
        .toList()

    val redirectTargetCandidate = extractRedirectTargetCandidate(html, baseUrl)

    // Extrae parámetros query de TODOS los candidatos encontrados y del redirectTargetCandidate
    (allEndpointCandidates + listOfNotNull(redirectTargetCandidate)).forEach { candidateUrl ->
      extractQueryParams(candidateUrl).forEach { (key, value) ->
        observedFields.putIfAbsent(
          key,
          CapturedProtocolField(
            name = key,
            value = value,
            origin = FieldOrigin.OBSERVED_CURRENT_PORTAL,
            isSensitive = isSensitiveFieldName(key, type = "query"),
          ),
        )
      }
    }

    val queryEndpointCandidate =
      allEndpointCandidates.firstOrNull {
        it.contains("QueryServlet", ignoreCase = true) && it.contains('?')
      }
        ?: allEndpointCandidates.firstOrNull { it.contains("QueryServlet", ignoreCase = true) }
        ?: allEndpointCandidates.firstOrNull { it.contains("ATTRIBUTE_UUID", ignoreCase = true) }
        ?: allEndpointCandidates.firstOrNull()

    // Extrae parámetros presentes explícitamente en bloques <script> o texto (solo si existen en la respuesta).
    extractScriptAndInlineParams(html).forEach { (key, value) ->
      observedFields.putIfAbsent(
        key,
        CapturedProtocolField(
          name = key,
          value = value,
          origin = FieldOrigin.OBSERVED_CURRENT_PORTAL,
          isSensitive = isSensitiveFieldName(key, type = "script"),
        ),
      )
    }

    val hints = mutableListOf<String>()
    val title = titleRegex.find(html)?.groupValues?.getOrNull(1)?.trim()?.take(80)
    if (!title.isNullOrBlank()) {
      hints.add("Título HTML: $title")
    }

    val lower = html.lowercase()
    val hasLoginForm = forms.any { it.passwordFieldCandidate != null }

    val looksExpired =
      lower.contains("sesión expirada") ||
        lower.contains("sesion expirada") ||
        lower.contains("session expired") ||
        lower.contains("session has expired") ||
        lower.contains("session timeout") ||
        lower.contains("tiempo agotado") ||
        lower.contains("sesión caducada") ||
        lower.contains("sesion caducada") ||
        lower.contains("no está conectado") ||
        lower.contains("no esta conectado") ||
        lower.contains("su sesión ha terminado") ||
        lower.contains("su sesion ha terminado")

    val hasAttributeUuidObserved = observedFields.containsKey("ATTRIBUTE_UUID")
    val looksActive =
      !looksExpired &&
        !hasLoginForm &&
        (lower.contains("sesión iniciada") ||
          lower.contains("sesion iniciada") ||
          lower.contains("already connected") ||
          lower.contains("usuario conectado") ||
          lower.contains("logout") ||
          lower.contains("cerrar sesión") ||
          lower.contains("cerrar sesion") ||
          lower.contains("desconectar") ||
          lower.contains("online.do") ||
          lower.contains("tiempo disponible") ||
          hasAttributeUuidObserved)

    val looksRejected =
      lower.contains("usuario o contraseña incorrect") ||
        lower.contains("usuario o contrasena incorrect") ||
        lower.contains("invalid username") ||
        lower.contains("authentication failed") ||
        (lower.contains("credenciales") && lower.contains("error")) ||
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

    val looksQueryError =
      html.trim().equals("errorop", ignoreCase = true) ||
        queryErrorTokenRegex.containsMatchIn(lower)

    val sanitizedSnippet = buildSanitizedSnippet(html, observedFields)
    val scriptAlerts = extractSanitizedAlerts(html, observedFields)
    val scriptUrlHints = extractSanitizedScriptUrlHints(html)

    if (looksActive) {
      hints.add("Se detectaron indicadores explícitos de sesión activa en la respuesta.")
    }
    if (looksExpired) {
      hints.add("Se detectaron indicadores explícitos de sesión expirada en la respuesta.")
    }
    if (looksQueryError) {
      hints.add("El servlet devolvió 'errorop' (operación o parámetros rechazados).")
    }
    if (redirectTargetCandidate != null) {
      val paramNames = extractQueryParams(redirectTargetCandidate).keys
      val paramSuffix = if (paramNames.isNotEmpty()) " (params=${paramNames.joinToString(",")})" else ""
      hints.add("Redirección HTML/JS detectada: ${redirectTargetCandidate.substringBefore('?')}$paramSuffix")
    }
    if (scriptAlerts.isNotEmpty()) {
      hints.add("Alerta JS: ${scriptAlerts.joinToString(" | ")}")
    }
    if (scriptUrlHints.isNotEmpty()) {
      hints.add("Rutas en <script>: ${scriptUrlHints.joinToString(", ")}")
    }
    if (queryEndpointCandidate != null) {
      hints.add("Candidato de consulta detectado: ${queryEndpointCandidate.substringBefore('?')}")
    }
    if (observedFields.isNotEmpty()) {
      hints.add("Campos observados en respuesta: ${observedFields.keys.joinToString(", ")}")
    }
    if (forms.isEmpty()) {
      hints.add("No se detectaron etiquetas <form> en el documento recibido.")
    } else {
      hints.add("Se detectaron ${forms.size} formulario(s) HTML.")
    }

    val verifiedRemaining =
      extractExactRemainingSeconds(html)
        ?: extractDurationSeconds(
          html,
          listOf("tiempo restante", "tiempo disponible", "remaining time", "disponible", "lefttime", "left time"),
        )

    return ParsedPortalDocument(
      forms = forms,
      rawHiddenDefaultsByFormIndex = rawHiddenByForm,
      hints = hints,
      looksLikeActiveSessionPage = looksActive,
      looksLikeSessionExpiredPage = looksExpired,
      looksLikeLoginRejected = looksRejected,
      looksLikeQueryError = looksQueryError,
      rejectedReason = rejectedReason,
      verifiedRemainingSeconds = verifiedRemaining,
      queryEndpointCandidate = queryEndpointCandidate,
      observedParameters = observedFields,
      sanitizedResponseSnippet = sanitizedSnippet,
      redirectTargetCandidate = redirectTargetCandidate,
      scriptAlerts = scriptAlerts,
    )
  }

  private fun extractRedirectTargetCandidate(html: String, baseUrl: String): String? {
    val metaUrl = metaRefreshRegex.find(html)?.groupValues?.getOrNull(1)?.trim()
    if (!metaUrl.isNullOrBlank() && isNavigableRedirectTarget(metaUrl)) {
      return resolveUrl(baseUrl, metaUrl)
    }

    jsRedirectAssignRegex.findAll(html).forEach { m ->
      val raw =
        m.groupValues[1]
          .ifEmpty { m.groupValues[2] }
          .ifEmpty { m.groupValues[3] }
          .trim()
      if (isNavigableRedirectTarget(raw)) {
        return resolveUrl(baseUrl, raw)
      }
    }
    return null
  }

  private fun isNavigableRedirectTarget(candidate: String): Boolean {
    if (candidate.isBlank() || candidate == "#") return false
    val lower = candidate.lowercase()
    if (lower.startsWith("javascript:") || lower.startsWith("mailto:") || lower.startsWith("tel:")) {
      return false
    }
    if (lower.contains("loginservlet") || lower.contains("notfound.jsp")) return false
    val pathOnly = lower.substringBefore('?')
    if (pathOnly.endsWith(".css") ||
      pathOnly.endsWith(".js") ||
      pathOnly.endsWith(".png") ||
      pathOnly.endsWith(".jpg") ||
      pathOnly.endsWith(".ico") ||
      pathOnly.endsWith(".apk")
    ) {
      return false
    }
    return true
  }

  private fun extractSanitizedAlerts(
    html: String,
    observedFields: Map<String, CapturedProtocolField>,
  ): List<String> {
    val secrets = observedFields.values.filter { it.isSensitive }.map { it.value }
    return jsAlertRegex.findAll(html)
      .mapNotNull { match ->
        val raw = match.groupValues[1].ifEmpty { match.groupValues[2] }.trim()
        if (raw.isEmpty()) null else LogSanitizer.sanitize(raw.take(120), secrets)
      }
      .distinct()
      .take(4)
      .toList()
  }

  private fun extractSanitizedScriptUrlHints(html: String): List<String> {
    val paths = linkedSetOf<String>()
    scriptTagRegex.findAll(html).forEach { scriptMatch ->
      val body = scriptMatch.groupValues[1]
      scriptUrlPathRegex.findAll(body).forEach { urlMatch ->
        val raw = urlMatch.groupValues[1].trim()
        val pathOnly = raw.substringBefore('?')
        val lowerPath = pathOnly.lowercase()
        if (!lowerPath.endsWith(".css") &&
          !lowerPath.endsWith(".js") &&
          !lowerPath.endsWith(".png") &&
          !lowerPath.endsWith(".jpg") &&
          !lowerPath.endsWith(".gif") &&
          !lowerPath.endsWith(".ico") &&
          !lowerPath.endsWith(".apk")
        ) {
          val paramKeys = extractQueryParams(raw).keys
          val label =
            if (paramKeys.isNotEmpty()) "$pathOnly?params=[${paramKeys.joinToString(",")}]"
            else pathOnly
          paths.add(label)
        }
      }
    }
    return paths.take(6).toList()
  }

  private fun buildSanitizedSnippet(
    html: String,
    observedFields: Map<String, CapturedProtocolField>,
  ): String? {
    val secrets = observedFields.values.filter { it.isSensitive }.map { it.value }
    val withoutScripts = scriptAndStyleBlockRegex.replace(html, " ")
    val stripped = htmlTagRegex.replace(withoutScripts, " ")
    val collapsed = whitespaceRegex.replace(stripped, " ").trim()
    if (collapsed.isEmpty()) return null
    return LogSanitizer.sanitize(collapsed.take(140), secrets)
  }

  private fun isSensitiveFieldName(name: String, type: String): Boolean {
    return type == "password" ||
      sensitiveFieldKeywords.any { keyword -> name.contains(keyword, ignoreCase = true) }
  }

  private fun extractScriptAndInlineParams(html: String): Map<String, String> {
    val result = linkedMapOf<String, String>()
    for (param in trackedScriptParamNames) {
      val regex =
        Regex(
          """(?is)(?:[?&]|\bvar\s+|\blet\s+|\bconst\s+|["']?)${Regex.escape(param)}["']?\s*(?:=|:)\s*["']?([^"'\s&;<>(),{}]+)["']?""",
        )
      val value =
        regex.findAll(html)
          .mapNotNull { it.groupValues.getOrNull(1)?.trim() }
          .firstOrNull { candidate ->
            candidate.isNotEmpty() &&
              candidate != "+" &&
              !candidate.equals("null", ignoreCase = true) &&
              !candidate.equals("undefined", ignoreCase = true)
          }
      if (!value.isNullOrEmpty()) {
        result[param] = value
      }
    }
    return result
  }

  private fun extractExactRemainingSeconds(raw: String): Long? {
    val match = exactHmsRegex.matchEntire(raw) ?: return null
    val h = match.groupValues[1].toLongOrNull() ?: return null
    val m = match.groupValues[2].toLongOrNull() ?: return null
    val s = match.groupValues[3].toLongOrNull() ?: return null
    return h * 3600L + m * 60L + s
  }

  private fun extractDurationSeconds(html: String, labels: List<String>): Long? {
    for (label in labels) {
      val regex = Regex("""(?is)${Regex.escape(label)}[^0-9]{0,32}(\d{1,3}):([0-5]\d):([0-5]\d)""")
      val match = regex.find(html) ?: continue
      val h = match.groupValues[1].toLongOrNull() ?: continue
      val m = match.groupValues[2].toLongOrNull() ?: continue
      val s = match.groupValues[3].toLongOrNull() ?: continue
      return h * 3600L + m * 60L + s
    }
    return null
  }

  private fun extractQueryParams(url: String): Map<String, String> {
    val query = url.substringAfter('?', "").trim()
    if (query.isEmpty()) return emptyMap()
    val result = linkedMapOf<String, String>()
    query.split('&').forEach { pair ->
      val idx = pair.indexOf('=')
      if (idx > 0) {
        val k = pair.substring(0, idx).trim()
        val v = pair.substring(idx + 1).trim()
        if (k.isNotEmpty() && v.isNotEmpty()) {
          result[k] = v
        }
      }
    }
    return result
  }

  private fun parseAttributes(raw: String): Map<String, String> {
    val map = linkedMapOf<String, String>()
    attrRegex.findAll(raw).forEach { m ->
      val key = m.groupValues[1].lowercase()
      val value = m.groupValues[2].ifEmpty { m.groupValues[3].ifEmpty { m.groupValues[4] } }
      map[key] = value
    }
    return map
  }

  private fun resolveUrl(baseUrl: String, action: String?): String? {
    if (action == null) return baseUrl
    val trimmed = action.trim()
    if (trimmed.isEmpty()) return baseUrl
    return runCatching { URI(baseUrl).resolve(trimmed).toString() }.getOrElse { trimmed }
  }
}
