package com.example.android.network

sealed class SsidState {
  data class Resolved(val rawSsid: String, val normalizedSsid: String) : SsidState()

  data class Unknown(val reason: String) : SsidState()
}

enum class SsidMatchResult {
  MATCH,
  MISMATCH,
  UNKNOWN_CURRENT_SSID,
  NO_TARGET_CONFIGURED,
}

object SsidUtils {
  private val unknownTokens = setOf("<unknown ssid>", "0x", "")

  fun normalize(rawSsid: String?): String? {
    if (rawSsid == null) return null
    var trimmed = rawSsid.trim()
    if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
      trimmed = trimmed.substring(1, trimmed.length - 1).trim()
    }
    if (trimmed.lowercase() in unknownTokens) {
      return null
    }
    return trimmed
  }

  fun resolveState(
    rawSsid: String?,
    isWifiConnected: Boolean,
    hasLocationPermission: Boolean,
    isLocationEnabled: Boolean,
  ): SsidState {
    if (!isWifiConnected) {
      return SsidState.Unknown("Sin conexión Wi-Fi activa")
    }
    val normalized = normalize(rawSsid)
    if (normalized != null) {
      return SsidState.Resolved(rawSsid = rawSsid.orEmpty(), normalizedSsid = normalized)
    }
    val reason =
      when {
        !hasLocationPermission -> "Permiso de ubicación requerido por Android para leer SSID"
        !isLocationEnabled -> "Servicios de ubicación desactivados en el dispositivo"
        else -> "Android devolvió <unknown ssid>"
      }
    return SsidState.Unknown(reason)
  }

  fun compare(currentState: SsidState, targetSsid: String): SsidMatchResult {
    val normalizedTarget = normalize(targetSsid) ?: return SsidMatchResult.NO_TARGET_CONFIGURED
    return when (currentState) {
      is SsidState.Unknown -> SsidMatchResult.UNKNOWN_CURRENT_SSID
      is SsidState.Resolved ->
        if (currentState.normalizedSsid == normalizedTarget) {
          SsidMatchResult.MATCH
        } else {
          SsidMatchResult.MISMATCH
        }
    }
  }
}
