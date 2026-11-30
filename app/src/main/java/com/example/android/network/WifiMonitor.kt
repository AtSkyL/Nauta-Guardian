package com.example.android.network

import kotlinx.coroutines.flow.StateFlow

interface WifiMonitor {
  val snapshot: StateFlow<NetworkSnapshot>

  fun currentWifiNetworkContext(): WifiNetworkContext

  fun setTargetSsid(newTarget: String)

  fun startMonitoring()

  fun stopMonitoring()

  fun refreshSnapshot(eventNote: String = "Estado actualizado manualmente")
}
