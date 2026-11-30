package com.example

import com.example.android.network.NetworkInspector
import com.example.android.network.SsidMatchResult
import com.example.android.network.SsidState
import com.example.android.network.SsidUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SsidUtilsTest {

  @Test
  fun `normalize strips surrounding quotes and trims`() {
    assertEquals("WIFI_ETECSA", SsidUtils.normalize("\"WIFI_ETECSA\""))
    assertEquals("Nauta_Home", SsidUtils.normalize("  \"Nauta_Home\"  "))
  }

  @Test
  fun `normalize rejects unknown and blank SSIDs`() {
    assertNull(SsidUtils.normalize(null))
    assertNull(SsidUtils.normalize(""))
    assertNull(SsidUtils.normalize("   "))
    assertNull(SsidUtils.normalize("<unknown ssid>"))
    assertNull(SsidUtils.normalize("\"<UNKNOWN SSID>\""))
    assertNull(SsidUtils.normalize("0x"))
  }

  @Test
  fun `compare accepts exact match and rejects different SSID`() {
    val state =
      SsidUtils.resolveState(
        rawSsid = "\"WIFI_ETECSA\"",
        isWifiConnected = true,
        hasLocationPermission = true,
        isLocationEnabled = true,
      )
    assertTrue(state is SsidState.Resolved)
    assertEquals(SsidMatchResult.MATCH, SsidUtils.compare(state, "WIFI_ETECSA"))
    assertEquals(SsidMatchResult.MISMATCH, SsidUtils.compare(state, "OTRA_RED_WIFI"))
  }

  @Test
  fun `compare never matches when SSID is unknown`() {
    val state =
      SsidUtils.resolveState(
        rawSsid = "<unknown ssid>",
        isWifiConnected = true,
        hasLocationPermission = false,
        isLocationEnabled = true,
      )
    assertTrue(state is SsidState.Unknown)
    assertEquals(SsidMatchResult.UNKNOWN_CURRENT_SSID, SsidUtils.compare(state, "WIFI_ETECSA"))
  }

  @Test
  fun `selectFirstValidRawSsid ignores redacted unknown ssid and uses valid callback candidate`() {
    val selected =
      NetworkInspector.selectFirstValidRawSsid(
        listOf(null, "<unknown ssid>", "\"WIFI_ETECSA\"", "\"OTHER\""),
      )
    assertEquals("\"WIFI_ETECSA\"", selected)
  }
}
