package com.example.android.network

import android.net.Network
import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import okhttp3.Dns

/**
 * Resolvedor DNS consciente del enlace Wi-Fi y de la transición cautivo -> Internet validado.
 *
 * Problema real observado en Android (p. ej. nauta_Hogar / WIFI_ETECSA):
 * Antes de autenticar, el DNS local resuelve `secure.etecsa.net`. Tras autenticar y validar la
 * red, Android puede activar DNS Privado (DoT) o cambiar la resolución del sistema y devolver
 * `UnknownHostException` al consultar `secure.etecsa.net:8443/EtecsaQueryServlet`.
 *
 * Estrategia segura (sin relajar TLS ni HostnameVerifier):
 * 1. Intentar resolución explícita sobre el objeto `Network` Wi-Fi activo.
 * 2. Respaldo al DNS del sistema (`Dns.SYSTEM`).
 * 3. Si ambos fallan con red Wi-Fi activa en la misma generación de enlace, usar la caché en
 *    memoria capturada durante esa misma sesión Wi-Fi. La caché se invalida inmediatamente al
 *    perder o cambiar la red Wi-Fi.
 */
class PortalAwareDns(
  private val logger: DiagnosticLogger,
  private val contextProvider: () -> WifiNetworkContext,
  private val networkLookup: (Network, String) -> List<InetAddress> = { network, host ->
    network.getAllByName(host).toList()
  },
  private val systemLookup: (String) -> List<InetAddress> = { host ->
    Dns.SYSTEM.lookup(host)
  },
  private val clock: () -> Long = { System.currentTimeMillis() },
  private val cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
) : Dns {

  private data class CachedDnsEntry(
    val addresses: List<InetAddress>,
    val resolvedAtMs: Long,
  )

  private val lock = Any()
  private var currentGeneration: Long = -1L
  private val cache = mutableMapOf<String, CachedDnsEntry>()
  private val loggedFallbackKeys = mutableSetOf<String>()

  override fun lookup(hostname: String): List<InetAddress> {
    val ctx = contextProvider()
    val hostKey = hostname.trim().lowercase(Locale.US)

    synchronized(lock) {
      if (ctx.generation != currentGeneration || !ctx.isWifiConnected) {
        cache.clear()
        loggedFallbackKeys.clear()
        currentGeneration = ctx.generation
      }
    }

    val fromWifiNetwork =
      ctx.network?.let { wifiNet ->
        runCatching { networkLookup(wifiNet, hostname) }
          .getOrNull()
          ?.takeIf { it.isNotEmpty() }
      }
    if (fromWifiNetwork != null) {
      recordInCache(hostKey, fromWifiNetwork, ctx)
      return fromWifiNetwork
    }

    val fromSystem =
      runCatching { systemLookup(hostname) }
        .getOrNull()
        ?.takeIf { it.isNotEmpty() }
    if (fromSystem != null) {
      recordInCache(hostKey, fromSystem, ctx)
      return fromSystem
    }

    val cachedFallback =
      synchronized(lock) {
        if (!ctx.isWifiConnected || ctx.generation != currentGeneration) {
          null
        } else {
          val entry = cache[hostKey]
          val now = clock()
          if (entry != null && now - entry.resolvedAtMs <= cacheTtlMs) {
            val logKey = "${ctx.generation}:$hostKey"
            val shouldLog = loggedFallbackKeys.add(logKey)
            entry.addresses to shouldLog
          } else {
            cache.remove(hostKey)
            null
          }
        }
      }

    if (cachedFallback != null) {
      val (addresses, shouldLog) = cachedFallback
      if (shouldLog) {
        logger.log(
          "PortalDns",
          LogSeverity.WARNING,
          "DNS en vivo falló para $hostname (posible DNS Privado post-auth); usando IP en caché de la misma sesión Wi-Fi (${addresses.size} dir.).",
        )
      }
      return addresses
    }

    throw UnknownHostException(
      "No se pudo resolver '$hostname' por red Wi-Fi, DNS del sistema ni caché de sesión.",
    )
  }

  private fun recordInCache(
    hostKey: String,
    addresses: List<InetAddress>,
    ctx: WifiNetworkContext,
  ) {
    if (!ctx.isWifiConnected) return
    synchronized(lock) {
      if (ctx.generation == currentGeneration) {
        cache[hostKey] = CachedDnsEntry(addresses = addresses, resolvedAtMs = clock())
      }
    }
  }

  companion object {
    const val DEFAULT_CACHE_TTL_MS = 60L * 60L * 1000L
  }
}
