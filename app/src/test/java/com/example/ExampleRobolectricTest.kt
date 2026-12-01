package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.android.network.NetworkInspector
import com.example.android.storage.DataStoreSettingsStore
import com.example.core.logging.InMemoryDiagnosticLogger
import com.example.core.storage.GuardianSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExampleRobolectricTest {

  @get:Rule
  val composeTestRule = createAndroidComposeRule<MainActivity>()

  @Test
  fun `app name matches Nauta Guardian`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("Nauta Guardian", appName)
  }

  @Test
  fun `network inspector updates target SSID safely without crashing`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val inspector = NetworkInspector(context, InMemoryDiagnosticLogger())
    inspector.setTargetSsid("WIFI_ETECSA")
    assertEquals("WIFI_ETECSA", inspector.snapshot.value.targetSsid)
    assertFalse(inspector.snapshot.value.isSystemValidated)
  }

  @Test
  fun `main screen navigates across Phase 2 tabs`() {
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("dashboard_connection_state").assertIsDisplayed()
    composeTestRule.onNodeWithTag("automation_primary_button").performScrollTo().assertIsDisplayed()

    composeTestRule.onNodeWithTag("nav_tab_settings").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("settings_ssid_input").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("auto_reconnect_switch").performScrollTo().assertIsDisplayed()

    composeTestRule.onNodeWithText("Avanzado").assertIsDisplayed()
    composeTestRule.onNodeWithTag("nav_tab_portal").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("run_configured_flow_button").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("manual_ssid_input").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("verify_manual_ssid_button").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("custom_dns_input").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("run_manual_internet_check_button").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("inspect_portal_button").performScrollTo().assertIsDisplayed()

    composeTestRule.onNodeWithTag("nav_tab_diagnostics").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("copy_report_button").performScrollTo().assertIsDisplayed()
  }

  @Test
  fun `datastore settings store persists and clamps monitoring interval`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val store = DataStoreSettingsStore(context)
    store.updateTargetSsid("nauta_HogarA9C33E")
    store.updateAutoReconnect(false)
    store.updateCheckIntervalSeconds(5) // below minimum 30s

    val loaded = store.settings.first()
    assertEquals("nauta_HogarA9C33E", loaded.targetSsid)
    assertFalse(loaded.autoReconnectEnabled)
    assertEquals(GuardianSettings.MIN_CHECK_INTERVAL_SECONDS, loaded.checkIntervalSeconds)

    store.updateCheckIntervalSeconds(999) // above maximum 300s
    assertEquals(
      GuardianSettings.MAX_CHECK_INTERVAL_SECONDS,
      store.settings.first().checkIntervalSeconds,
    )
    assertTrue(store.settings.first().notificationsEnabled)
  }
}
