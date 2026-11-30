package com.example.android.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.core.nauta.NautaClientConfig
import com.example.core.storage.GuardianSettings
import com.example.core.storage.SettingsStore
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private val Context.nautaSettingsDataStore: DataStore<Preferences> by
  preferencesDataStore(name = "nauta_guardian_settings")

class DataStoreSettingsStore(
  private val dataStore: DataStore<Preferences>,
) : SettingsStore {

  constructor(context: Context) : this(context.applicationContext.nautaSettingsDataStore)

  override val settings: Flow<GuardianSettings> =
    dataStore.data
      .catch { exception ->
        if (exception is IOException) {
          emit(emptyPreferences())
        } else {
          throw exception
        }
      }
      .map { prefs ->
        GuardianSettings(
          targetSsid = prefs[KEY_TARGET_SSID] ?: GuardianSettings.DEFAULT_TARGET_SSID,
          autoReconnectEnabled = prefs[KEY_AUTO_RECONNECT] ?: true,
          checkIntervalSeconds =
            GuardianSettings.clampInterval(
              prefs[KEY_CHECK_INTERVAL_SECONDS] ?: GuardianSettings.DEFAULT_CHECK_INTERVAL_SECONDS,
            ),
          notificationsEnabled = prefs[KEY_NOTIFICATIONS_ENABLED] ?: true,
          portalEntryUrl =
            prefs[KEY_PORTAL_ENTRY_URL]
              ?.takeIf { it.isNotBlank() }
              ?: NautaClientConfig.DEFAULT_PORTAL_URL,
        )
      }

  override suspend fun updateTargetSsid(ssid: String) {
    dataStore.edit { prefs -> prefs[KEY_TARGET_SSID] = ssid.trim() }
  }

  override suspend fun updateAutoReconnect(enabled: Boolean) {
    dataStore.edit { prefs -> prefs[KEY_AUTO_RECONNECT] = enabled }
  }

  override suspend fun updateCheckIntervalSeconds(seconds: Int) {
    dataStore.edit { prefs ->
      prefs[KEY_CHECK_INTERVAL_SECONDS] = GuardianSettings.clampInterval(seconds)
    }
  }

  override suspend fun updateNotificationsEnabled(enabled: Boolean) {
    dataStore.edit { prefs -> prefs[KEY_NOTIFICATIONS_ENABLED] = enabled }
  }

  override suspend fun updatePortalEntryUrl(url: String) {
    val sanitized = url.trim().ifEmpty { NautaClientConfig.DEFAULT_PORTAL_URL }
    dataStore.edit { prefs -> prefs[KEY_PORTAL_ENTRY_URL] = sanitized }
  }

  companion object {
    private val KEY_TARGET_SSID = stringPreferencesKey("target_ssid")
    private val KEY_AUTO_RECONNECT = booleanPreferencesKey("auto_reconnect")
    private val KEY_CHECK_INTERVAL_SECONDS = intPreferencesKey("check_interval_seconds")
    private val KEY_NOTIFICATIONS_ENABLED = booleanPreferencesKey("notifications_enabled")
    private val KEY_PORTAL_ENTRY_URL = stringPreferencesKey("portal_entry_url")
  }
}
