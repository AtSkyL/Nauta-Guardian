package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.android.network.NetworkInspector
import com.example.core.logging.InMemoryDiagnosticLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
  fun `main screen navigates across Fase 1 tabs`() {
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("target_ssid_input").performScrollTo().assertIsDisplayed()

    composeTestRule.onNodeWithTag("nav_tab_portal").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("inspect_portal_button").performScrollTo().assertIsDisplayed()

    composeTestRule.onNodeWithTag("nav_tab_report").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("copy_report_button").performScrollTo().assertIsDisplayed()
  }
}
