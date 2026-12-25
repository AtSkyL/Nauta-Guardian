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

enum class SsidLocationBlockReason {
  NONE,
  PERMISSION_DENIED,
  LOCATION_SERVICES_DISABLED,
}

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
) {
  fun ssidLocationBlockReason(): SsidLocationBlockReason =
    when {
      !isWifiConnected || ssidMatch != SsidMatchResult.UNKNOWN_CURRENT_SSID ->
        SsidLocationBlockReason.NONE
      !hasLocationPermission -> SsidLocationBlockReason.PERMISSION_DENIED
      !isLocationServiceEnabled -> SsidLocationBlockReason.LOCATION_SERVICES_DISABLED
      else -> SsidLocationBlockReason.NONE
    }
}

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

  private val stateLock = Any()
  @Volatile private var targetSsid: String = "WIFI_ETECSA"
  @Volatile private var registeredCallback: ConnectivityManager.NetworkCallback? = null
  @Volatile private var activeWifiNetwork: Network? = null
  @Volatile private var networkGeneration: Long = 0L
  @Volatile private var latestWifiInfo: WifiInfo? = null
  @Volatile private var latestCapabilities: NetworkCapabilities? = null
  @Volatile private var latestLinkProperties: LinkProperties? = null
  @Volatile private var lastLocationReadyForSsid: Boolean? = null
  @Volatile private var reRegisteredWhileReady: Boolean = false

  override fun currentWifiNetworkContext(): WifiNetworkContext {
    val wifiNet = findCurrentWifiNetwork()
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
    val alreadyRegistered = synchronized(stateLock) { registeredCallback != null }
    if (alreadyRegistered) {
      refreshSnapshot(eventNote = "Monitor Wi-Fi ya activo")
      return
    }
    registerWifiCallbackLocked()
    refreshSnapshot(eventNote = "Monitorización Wi-Fi iniciada")
  }

  override fun stopMonitoring() {
    val callback =
      synchronized(stateLock) {
        val existing = registeredCallback
        registeredCallback = null
        existing
      } ?: return
    runCatching { connectivityManager.unregisterNetworkCallback(callback) }
    logger.log("NetworkInspector", LogSeverity.INFO, "Monitorización Wi-Fi detenida.")
  }

  private fun registerWifiCallbackLocked() {
    val request =
      NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .build()

    val callback = createNetworkCallback()
    synchronized(stateLock) {
      registeredCallback?.let { old ->
        runCatching { connectivityManager.unregisterNetworkCallback(old) }
      }
      registeredCallback = callback
    }
    runCatching {
      connectivityManager.registerNetworkCallback(request, callback)
      logger.log("NetworkInspector", LogSeverity.INFO, "Callback de red Wi-Fi registrado (API ${Build.VERSION.SDK_INT}).")
    }.onFailure { err ->
      synchronized(stateLock) {
        if (registeredCallback === callback) {
          registeredCallback = null
        }
      }
      logger.log("NetworkInspector", LogSeverity.ERROR, "Error registrando callback Wi-Fi: ${err.javaClass.simpleName}")
    }
  }

  override fun refreshSnapshot(eventNote: String) {
    val hasPermission = checkLocationPermission()
    val locationEnabled = checkLocationServiceEnabled()
    val wifiNetwork = findCurrentWifiNetwork()

    val (callbackNet, callbackWifiInfo, callbackCaps, callbackLinks) =
      synchronized(stateLock) {
        Quad(activeWifiNetwork, latestWifiInfo, latestCapabilities, latestLinkProperties)
      }

    val sameNetworkAsCallback = wifiNetwork != null && wifiNetwork == callbackNet
    val systemCaps =
      if (wifiNetwork != null) {
        runCatching { connectivityManager.getNetworkCapabilities(wifiNetwork) }.getOrNull()
      } else {
        null
      }
    val caps = systemCaps ?: if (sameNetworkAsCallback) callbackCaps else null
    val links =
      if (wifiNetwork != null) {
        runCatching { connectivityManager.getLinkProperties(wifiNetwork) }.getOrNull()
          ?: if (sameNetworkAsCallback) callbackLinks else null
      } else {
        null
      }

    val isWifi =
      caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
        (sameNetworkAsCallback && callbackCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)

    val rawSsid =
      if (isWifi) {
        extractRawSsid(
          systemCaps = systemCaps,
          callbackCaps = if (sameNetworkAsCallback) callbackCaps else null,
          callbackWifiInfo = if (sameNetworkAsCallback) callbackWifiInfo else null,
          hasPermission = hasPermission,
        )
      } else {
        null
      }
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

    val locationReadyNow = hasPermission && locationEnabled
    val becameLocationReady = lastLocationReadyForSsid == false && locationReadyNow
    lastLocationReadyForSsid = locationReadyNow
    if (!locationReadyNow) {
      reRegisteredWhileReady = false
    } else if (
      registeredCallback != null &&
        isWifi &&
        ssidState is SsidState.Unknown &&
        (becameLocationReady || !reRegisteredWhileReady)
    ) {
      reRegisteredWhileReady = true
      logger.log(
        "NetworkInspector",
        LogSeverity.INFO,
        "Ubicación lista para SSID; re-registrando callback Wi-Fi para obtener WifiInfo completo.",
      )
      registerWifiCallbackLocked()
    }
  }

  private fun createNetworkCallback(): ConnectivityManager.NetworkCallback {
    val flags =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO
      } else {
        0
      }

    val onNetworkAvailable: (Network) -> Unit = { network ->
      synchronized(stateLock) {
        if (activeWifiNetwork != network) {
          networkGeneration++
          activeWifiNetwork = network
          latestWifiInfo = null
          latestCapabilities = null
          latestLinkProperties = null
          reRegisteredWhileReady = false
        }
      }
      logger.log("NetworkInspector", LogSeverity.INFO, "Red Wi-Fi disponible.")
      refreshSnapshot("Evento: Red Wi-Fi disponible")
    }

    val onNetworkCapsChanged: (Network, NetworkCapabilities) -> Unit = { network, networkCapabilities ->
      synchronized(stateLock) {
        if (activeWifiNetwork != network) {
          networkGeneration++
          activeWifiNetwork = network
          latestWifiInfo = null
          latestLinkProperties = null
          reRegisteredWhileReady = false
        }
        latestCapabilities = networkCapabilities
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          val incomingWifiInfo = networkCapabilities.transportInfo as? WifiInfo
          if (incomingWifiInfo != null) {
            val normalizedIncoming = SsidUtils.normalize(incomingWifiInfo.ssid)
            if (normalizedIncoming != null || latestWifiInfo == null) {
              latestWifiInfo = incomingWifiInfo
            }
          }
        }
      }
      refreshSnapshot("Evento: Capacidades Wi-Fi actualizadas")
    }

    val onNetworkLinksChanged: (Network, LinkProperties) -> Unit = { network, linkProperties ->
      synchronized(stateLock) {
        if (activeWifiNetwork != network) {
          networkGeneration++
          activeWifiNetwork = network
          latestWifiInfo = null
          latestCapabilities = null
          reRegisteredWhileReady = false
        }
        latestLinkProperties = linkProperties
      }
      refreshSnapshot("Evento: Propiedades de enlace actualizadas")
    }

    val onNetworkLost: (Network) -> Unit = { network ->
      synchronized(stateLock) {
        if (activeWifiNetwork == network) {
          networkGeneration++
          activeWifiNetwork = null
          latestWifiInfo = null
          latestCapabilities = null
          latestLinkProperties = null
          reRegisteredWhileReady = false
        }
      }
      logger.log("NetworkInspector", LogSeverity.WARNING, "Conexión Wi-Fi perdida (onLost).")
      refreshSnapshot("Evento: Desconexión Wi-Fi (onLost)")
    }

    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      object : ConnectivityManager.NetworkCallback(flags) {
        override fun onAvailable(network: Network) = onNetworkAvailable(network)
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
          onNetworkCapsChanged(network, networkCapabilities)
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
          onNetworkLinksChanged(network, linkProperties)
        override fun onLost(network: Network) = onNetworkLost(network)
      }
    } else {
      object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onNetworkAvailable(network)
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
          onNetworkCapsChanged(network, networkCapabilities)
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
          onNetworkLinksChanged(network, linkProperties)
        override fun onLost(network: Network) = onNetworkLost(network)
      }
    }
  }

  @Suppress("DEPRECATION")
  private fun findCurrentWifiNetwork(): Network? {
    val active = connectivityManager.activeNetwork
    if (active != null) {
      val caps = runCatching { connectivityManager.getNetworkCapabilities(active) }.getOrNull()
      if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
        return active
      }
    }
    val callbackNet = synchronized(stateLock) { activeWifiNetwork }
    if (callbackNet != null) {
      val caps =
        runCatching { connectivityManager.getNetworkCapabilities(callbackNet) }.getOrNull()
          ?: synchronized(stateLock) { latestCapabilities }
      if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
        return callbackNet
      }
    }
    val allNets = runCatching { connectivityManager.allNetworks }.getOrNull().orEmpty()
    return allNets.firstOrNull { net ->
      runCatching {
        connectivityManager.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
      }.getOrDefault(false)
    }
  }

  @SuppressLint("MissingPermission")
  @Suppress("DEPRECATION")
  private fun extractRawSsid(
    systemCaps: NetworkCapabilities?,
    callbackCaps: NetworkCapabilities?,
    callbackWifiInfo: WifiInfo?,
    hasPermission: Boolean,
  ): String? {
    val candidates = buildList {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        add(callbackWifiInfo?.ssid)
        add((callbackCaps?.transportInfo as? WifiInfo)?.ssid)
        add((systemCaps?.transportInfo as? WifiInfo)?.ssid)
      }
      if (hasPermission || Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
        add(runCatching { wifiManager?.connectionInfo?.ssid }.getOrNull())
      }
    }
    return selectFirstValidRawSsid(candidates)
  }

  private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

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
    fun selectFirstValidRawSsid(candidates: List<String?>): String? =
      candidates.firstOrNull { SsidUtils.normalize(it) != null }

    fun permissionDocumentationSummary(): String =
      "Android 8.1+ (API 27+) exige ubicación para leer SSID; Android 10+ (API 29+) exige ACCESS_FINE_LOCATION y servicios de ubicación activos; Android 12+ (API 31+) usa NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) con transportInfo."
  }
}
