package com.example

import com.example.android.network.PortalAwareDns
import com.example.android.network.WifiNetworkContext
import com.example.core.logging.InMemoryDiagnosticLogger
import java.net.InetAddress
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PortalAwareDnsTest {

  @Test
  fun `falls back to same-session cached IP when post-auth live DNS throws UnknownHostException`() {
    val logger = InMemoryDiagnosticLogger()
    var liveDnsBroken = false
    val portalIp = InetAddress.getByAddress("secure.etecsa.net", byteArrayOf(181.toByte(), 225.toByte(), 231.toByte(), 12))
    var currentGeneration = 1L
    var wifiConnected = true

    val dns =
      PortalAwareDns(
        logger = logger,
        contextProvider = {
          WifiNetworkContext(
            network = null,
            generation = currentGeneration,
            isWifiConnected = wifiConnected,
          )
        },
        systemLookup = { host ->
          if (liveDnsBroken) throw UnknownHostException(host)
          listOf(portalIp)
        },
      )

    // Pre-auth / auth lookup resolves and caches IP in memory for generation 1
    val preAuth = dns.lookup("secure.etecsa.net")
    assertEquals(listOf(portalIp), preAuth)

    // Post-auth: Private DNS or system DNS fails with UnknownHostException
    liveDnsBroken = true
    val postAuth = dns.lookup("secure.etecsa.net")
    assertEquals(listOf(portalIp), postAuth)
    assertTrue(logger.entries.value.any { it.tag == "PortalDns" && it.message.contains("secure.etecsa.net") })
  }

  @Test(expected = UnknownHostException::class)
  fun `invalidates cached portal IP when Wi-Fi network generation changes`() {
    val logger = InMemoryDiagnosticLogger()
    var liveDnsBroken = false
    val portalIp = InetAddress.getByAddress("secure.etecsa.net", byteArrayOf(181.toByte(), 225.toByte(), 231.toByte(), 12))
    var currentGeneration = 1L

    val dns =
      PortalAwareDns(
        logger = logger,
        contextProvider = {
          WifiNetworkContext(
            network = null,
            generation = currentGeneration,
            isWifiConnected = true,
          )
        },
        systemLookup = { host ->
          if (liveDnsBroken) throw UnknownHostException(host)
          listOf(portalIp)
        },
      )

    dns.lookup("secure.etecsa.net")

    // Simulate Wi-Fi disconnect / new association + broken live DNS
    currentGeneration = 2L
    liveDnsBroken = true
    dns.lookup("secure.etecsa.net")
  }

  @Test(expected = UnknownHostException::class)
  fun `expires cached portal IP after TTL`() {
    val logger = InMemoryDiagnosticLogger()
    var liveDnsBroken = false
    var nowMs = 1_000L
    val portalIp = InetAddress.getByAddress("secure.etecsa.net", byteArrayOf(181.toByte(), 225.toByte(), 231.toByte(), 12))

    val dns =
      PortalAwareDns(
        logger = logger,
        contextProvider = {
          WifiNetworkContext(network = null, generation = 1L, isWifiConnected = true)
        },
        systemLookup = { host ->
          if (liveDnsBroken) throw UnknownHostException(host)
          listOf(portalIp)
        },
        clock = { nowMs },
        cacheTtlMs = 5_000L,
      )

    dns.lookup("secure.etecsa.net")
    liveDnsBroken = true
    nowMs += 10_000L
    dns.lookup("secure.etecsa.net")
  }
}
