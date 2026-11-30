package com.example.android.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class NetworkSnapshot(
  val isWifiConnected: Boolean = false,
  val targetSsid: String = "WIFI_ETECSA",
  val ssidState: SsidState = SsidState.Unknown("Inicializando monitor Wi-Fi"),
  val ssidMatch: SsidMatchResult = SsidMatchResult.UNKNOWN_CURRENT_SSID,
  val hasInternetCapability: Boolean = false,
  val isSystemValidated: Boolean = false,
  val isSystemCaptivePortal: Boolean = false,
  val localLinkSummary: String = "Sin enlace activo",
  val hasLocationPermission: Boolean = false,
  val isLocationServiceEnabled: Boolean = false,
  val isPrivateDnsActive: Boolean = false,
  val privateDnsServerName: String? = null,
  val lastEvent: String = "Monitor detenido",
  val updatedAtEpochMs: Long = System.currentTimeMillis(),
)

data class WifiNetworkContext(
  val network: Network?,
  val generation: Long,
  val isWifiConnected: Boolean,
)

class NetworkInspector(
  context: Context,
  private val logger: DiagnosticLogger,
) : WifiMonitor {
  private val appContext = context.applicationContext
  private val connectivityManager =
    appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
  private val wifiManager =
    appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
  private val locationManager =
    appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

  private val _snapshot = MutableStateFlow(NetworkSnapshot())
  override val snapshot: StateFlow<NetworkSnapshot> = _snapshot.asStateFlow()

  private var targetSsid: String = "WIFI_ETECSA"
  private var registeredCallback: ConnectivityManager.NetworkCallback? = null
  private var activeWifiNetwork: Network? = null
  @Volatile private var networkGeneration: Long = 0L
  private var latestWifiInfo: WifiInfo? = null
  private var latestCapabilities: NetworkCapabilities? = null
  private var latestLinkProperties: LinkProperties? = null

  override fun currentWifiNetworkContext(): WifiNetworkContext {
    val wifiNet = findCurrentWifiNetwork() ?: activeWifiNetwork
    return WifiNetworkContext(
      network = wifiNet,
      generation = networkGeneration,
      isWifiConnected = _snapshot.value.isWifiConnected || wifiNet != null,
    )
  }

  override fun setTargetSsid(newTarget: String) {
    targetSsid = newTarget.trim()
    refreshSnapshot(eventNote = "SSID objetivo actualizado a '${targetSsid.ifEmpty { "(vacío)" }}'")
  }

  override fun startMonitoring() {
    if (registeredCallback != null) {
      refreshSnapshot(eventNote = "Monitor Wi-Fi ya activo")
      return
    }
    val request =
      NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .build()

    val callback = createNetworkCallback()
    registeredCallback = callback
    runCatching {
      connectivityManager.registerNetworkCallback(request, callback)
      logger.log("NetworkInspector", LogSeverity.INFO, "Callback de red Wi-Fi registrado (API ${Build.VERSION.SDK_INT}).")
    }.onFailure { err ->
      registeredCallback = null
      logger.log("NetworkInspector", LogSeverity.ERROR, "Error registrando callback Wi-Fi: ${err.javaClass.simpleName}")
    }
    refreshSnapshot(eventNote = "Monitorización Wi-Fi iniciada")
  }

  override fun stopMonitoring() {
    val callback = registeredCallback ?: return
    runCatching { connectivityManager.unregisterNetworkCallback(callback) }
    registeredCallback = null
    logger.log("NetworkInspector", LogSeverity.INFO, "Monitorización Wi-Fi detenida.")
  }

  override fun refreshSnapshot(eventNote: String) {
    val hasPermission = checkLocationPermission()
    val locationEnabled = checkLocationServiceEnabled()
    val wifiNetwork = findCurrentWifiNetwork() ?: activeWifiNetwork

    val caps =
      if (wifiNetwork != null) {
        connectivityManager.getNetworkCapabilities(wifiNetwork) ?: latestCapabilities
      } else {
        null
      }
    val links =
      if (wifiNetwork != null) {
        connectivityManager.getLinkProperties(wifiNetwork) ?: latestLinkProperties
      } else {
        null
      }

    val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    val rawSsid = extractRawSsid(caps, hasPermission)
    val ssidState =
      SsidUtils.resolveState(
        rawSsid = rawSsid,
        isWifiConnected = isWifi,
        hasLocationPermission = hasPermission,
        isLocationEnabled = locationEnabled,
      )
    val matchResult = SsidUtils.compare(ssidState, targetSsid)

    val hasInternetCap = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    val isValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    val isCaptive = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true

    val linkSummary = formatLinkSummary(isWifi, links)
    val privateDnsActive =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        links?.isPrivateDnsActive == true
      } else {
        false
      }
    val privateDnsServer =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && privateDnsActive) {
        links?.privateDnsServerName
      } else {
        null
      }

    _snapshot.update {
      NetworkSnapshot(
        isWifiConnected = isWifi,
        targetSsid = targetSsid,
        ssidState = ssidState,
        ssidMatch = matchResult,
        hasInternetCapability = hasInternetCap,
        isSystemValidated = isValidated,
        isSystemCaptivePortal = isCaptive,
        localLinkSummary = linkSummary,
        hasLocationPermission = hasPermission,
        isLocationServiceEnabled = locationEnabled,
        isPrivateDnsActive = privateDnsActive,
        privateDnsServerName = privateDnsServer,
        lastEvent = eventNote,
        updatedAtEpochMs = System.currentTimeMillis(),
      )
    }
  }

  private fun createNetworkCallback(): ConnectivityManager.NetworkCallback {
    val flags =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO
      } else {
        0
      }

    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      object : ConnectivityManager.NetworkCallback(flags) {
        override fun onAvailable(network: Network) {
          if (activeWifiNetwork != network) {
            networkGeneration++
          }
          activeWifiNetwork = network
          logger.log("NetworkInspector", LogSeverity.INFO, "Red Wi-Fi disponible.")
          refreshSnapshot("Evento: Red Wi-Fi disponible")
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
          if (activeWifiNetwork != network) {
            networkGeneration++
          }
          activeWifiNetwork = network
          latestCapabilities = networkCapabilities
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            latestWifiInfo = networkCapabilities.transportInfo as? WifiInfo
          }
          refreshSnapshot("Evento: Capacidades Wi-Fi actualizadas")
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
          if (activeWifiNetwork != network) {
            networkGeneration++
          }
          activeWifiNetwork = network
          latestLinkProperties = linkProperties
          refreshSnapshot("Evento: Propiedades de enlace actualizadas")
        }

        override fun onLost(network: Network) {
          if (activeWifiNetwork == network) {
            networkGeneration++
            activeWifiNetwork = null
            latestWifiInfo = null
            latestCapabilities = null
            latestLinkProperties = null
          }
          logger.log("NetworkInspector", LogSeverity.WARNING, "Conexión Wi-Fi perdida (onLost).")
          refreshSnapshot("Evento: Desconexión Wi-Fi (onLost)")
        }
      }
    } else {
      object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
          if (activeWifiNetwork != network) {
            networkGeneration++
          }
          activeWifiNetwork = network
          logger.log("NetworkInspector", LogSeverity.INFO, "Red Wi-Fi disponible.")
          refreshSnapshot("Evento: Red Wi-Fi disponible")
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
          if (activeWifiNetwork != network) {
            networkGeneration++
          }
          activeWifiNetwork = network
          latestCapabilities = networkCapabilities
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            latestWifiInfo = networkCapabilities.transportInfo as? WifiInfo
          }
          refreshSnapshot("Evento: Capacidades Wi-Fi actualizadas")
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
          if (activeWifiNetwork != network) {
            networkGeneration++
          }
          activeWifiNetwork = network
          latestLinkProperties = linkProperties
          refreshSnapshot("Evento: Propiedades de enlace actualizadas")
        }

        override fun onLost(network: Network) {
          if (activeWifiNetwork == network) {
            networkGeneration++
            activeWifiNetwork = null
            latestWifiInfo = null
            latestCapabilities = null
            latestLinkProperties = null
          }
          logger.log("NetworkInspector", LogSeverity.WARNING, "Conexión Wi-Fi perdida (onLost).")
          refreshSnapshot("Evento: Desconexión Wi-Fi (onLost)")
        }
      }
    }
  }

  private fun findCurrentWifiNetwork(): Network? {
    val active = connectivityManager.activeNetwork
    if (active != null) {
      val caps = connectivityManager.getNetworkCapabilities(active)
      if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
        return active
      }
    }
    return null
  }

  @SuppressLint("MissingPermission")
  @Suppress("DEPRECATION")
  private fun extractRawSsid(caps: NetworkCapabilities?, hasPermission: Boolean): String? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val infoFromCaps = (caps?.transportInfo as? WifiInfo) ?: latestWifiInfo
      if (infoFromCaps != null) {
        val ssid = infoFromCaps.ssid
        if (!ssid.isNullOrBlank() && !ssid.equals("<unknown ssid>", ignoreCase = true)) {
          return ssid
        }
      }
    }
    if (hasPermission || Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
      return runCatching { wifiManager?.connectionInfo?.ssid }.getOrNull()
    }
    return null
  }

  private fun checkLocationPermission(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
      return true
    }
    val fineGranted =
      ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    val coarseGranted =
      ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    return fineGranted || (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && coarseGranted)
  }

  private fun checkLocationServiceEnabled(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
      return true
    }
    return runCatching { locationManager?.isLocationEnabled == true }.getOrDefault(false)
  }

  private fun formatLinkSummary(isWifi: Boolean, links: LinkProperties?): String {
    if (!isWifi) return "Sin interfaz Wi-Fi asociada"
    if (links == null) return "Wi-Fi activa (sin LinkProperties)"
    val iface = links.interfaceName ?: "wlan"
    val ipv4 =
      links.linkAddresses
        .firstOrNull { it.address.address.size == 4 }
        ?.address
        ?.hostAddress
        ?: "sin IPv4"
    val dnsCount = links.dnsServers.size
    return "$iface • IP $ipv4 • $dnsCount DNS"
  }

  companion object {
    fun permissionDocumentationSummary(): String =
      "Android 8.1+ (API 27+) exige ubicación para leer SSID; Android 10+ (API 29+) exige ACCESS_FINE_LOCATION y servicios de ubicación activos; Android 12+ (API 31+) usa NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) con transportInfo."
  }
}
