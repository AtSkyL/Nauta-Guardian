package com.example.core.logging

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class LogSeverity {
  INFO,
  SUCCESS,
  WARNING,
  ERROR,
}

data class SanitizedLogEntry(
  val id: Long,
  val timestampMs: Long,
  val formattedTime: String,
  val tag: String,
  val severity: LogSeverity,
  val message: String,
)

object LogSanitizer {
  private val sensitiveKeyValueRegex =
    Regex(
      pattern =
        """(?i)\b(password|passwd|pass|pwd|cookie|set-cookie|authorization|token|csrf|csrfhw|wlanuserip|attribute_uuid|loggerid|sessionid|jsessionid)\s*[:=]\s*([^\s;,&]+)""",
    )
  private val bearerRegex = Regex("""(?i)\bBearer\s+[A-Za-z0-9\-._~+/]+=*""")

  fun sanitize(input: String, registeredSecrets: Collection<String> = emptyList()): String {
    var result = input
    for (secret in registeredSecrets) {
      if (secret.length >= 2) {
        result = result.replace(secret, "[REDACTED]")
      }
    }
    result = bearerRegex.replace(result, "Bearer [REDACTED]")
    result =
      sensitiveKeyValueRegex.replace(result) { match ->
        val key = match.groupValues[1]
        val separator = if (match.value.contains(':')) ":" else "="
        "$key$separator[REDACTED]"
      }
    return result
  }
}

interface DiagnosticLogger {
  val entries: StateFlow<List<SanitizedLogEntry>>

  fun registerSecret(secret: String)

  fun unregisterSecret(secret: String)

  fun log(tag: String, severity: LogSeverity, message: String)

  fun clear()
}

class InMemoryDiagnosticLogger(
  private val maxEntries: Int = 250,
  private val clock: () -> Long = { System.currentTimeMillis() },
) : DiagnosticLogger {
  private val _entries = MutableStateFlow<List<SanitizedLogEntry>>(emptyList())
  override val entries: StateFlow<List<SanitizedLogEntry>> = _entries.asStateFlow()

  private val secrets = CopyOnWriteArraySet<String>()
  private var nextId = 1L

  override fun registerSecret(secret: String) {
    if (secret.isNotBlank()) {
      secrets.add(secret)
    }
  }

  override fun unregisterSecret(secret: String) {
    secrets.remove(secret)
  }

  override fun log(tag: String, severity: LogSeverity, message: String) {
    val now = clock()
    val sanitized = LogSanitizer.sanitize(message, secrets)
    val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    val entry =
      SanitizedLogEntry(
        id = synchronized(this) { nextId++ },
        timestampMs = now,
        formattedTime = formatter.format(Date(now)),
        tag = tag,
        severity = severity,
        message = sanitized,
      )
    _entries.update { current ->
      val updated = current + entry
      if (updated.size > maxEntries) updated.takeLast(maxEntries) else updated
    }
  }

  override fun clear() {
    _entries.value = emptyList()
  }
}
