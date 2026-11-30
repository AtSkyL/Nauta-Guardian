package com.example.core.storage

import com.example.core.nauta.NautaClientConfig
import kotlinx.coroutines.flow.Flow

data class GuardianSettings(
  val targetSsid: String = DEFAULT_TARGET_SSID,
  val autoReconnectEnabled: Boolean = true,
  val checkIntervalSeconds: Int = DEFAULT_CHECK_INTERVAL_SECONDS,
  val notificationsEnabled: Boolean = true,
  val portalEntryUrl: String = NautaClientConfig.DEFAULT_PORTAL_URL,
) {
  companion object {
    const val DEFAULT_TARGET_SSID = "WIFI_ETECSA"
    const val MIN_CHECK_INTERVAL_SECONDS = 30
    const val MAX_CHECK_INTERVAL_SECONDS = 300
    const val DEFAULT_CHECK_INTERVAL_SECONDS = 60

    fun clampInterval(seconds: Int): Int =
      seconds.coerceIn(MIN_CHECK_INTERVAL_SECONDS, MAX_CHECK_INTERVAL_SECONDS)
  }
}

interface SettingsStore {
  val settings: Flow<GuardianSettings>

  suspend fun updateTargetSsid(ssid: String)

  suspend fun updateAutoReconnect(enabled: Boolean)

  suspend fun updateCheckIntervalSeconds(seconds: Int)

  suspend fun updateNotificationsEnabled(enabled: Boolean)

  suspend fun updatePortalEntryUrl(url: String)
}
