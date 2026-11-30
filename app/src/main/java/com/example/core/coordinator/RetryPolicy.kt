package com.example.core.coordinator

/**
 * Política determinista de reintentos con backoff exponencial acotado y tiempo mínimo entre
 * intentos de autenticación para evitar ráfagas contra el portal NAUTA.
 */
data class RetryPolicy(
  val baseDelayMs: Long = 15_000L,
  val maxDelayMs: Long = 300_000L,
  val minAuthIntervalMs: Long = 20_000L,
  val maxConsecutiveFailures: Int = 5,
) {
  fun nextBackoffDelayMs(attemptNumber: Int): Long {
    val safeAttempt = attemptNumber.coerceAtLeast(1)
    val shift = (safeAttempt - 1).coerceAtMost(10)
    val multiplied = baseDelayMs * (1L shl shift)
    return multiplied.coerceAtMost(maxDelayMs)
  }

  fun remainingCooldownMs(lastAuthAttemptMonotonicMs: Long?, nowMonotonicMs: Long): Long {
    val last = lastAuthAttemptMonotonicMs ?: return 0L
    val elapsed = (nowMonotonicMs - last).coerceAtLeast(0L)
    return (minAuthIntervalMs - elapsed).coerceAtLeast(0L)
  }

  fun hasExceededMaxFailures(consecutiveFailures: Int): Boolean =
    consecutiveFailures >= maxConsecutiveFailures
}
