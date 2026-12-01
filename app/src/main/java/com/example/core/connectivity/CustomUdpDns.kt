package com.example.core.connectivity

import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Dns

data class DnsServerEndpoint(
  val address: InetAddress,
  val hostText: String,
  val port: Int = 53,
) {
  fun displayLabel(): String = if (port == 53) hostText else "$hostText:$port"
}

class CustomUdpDns(
  private val endpoint: DnsServerEndpoint,
  private val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
  private val socketBinder: ((DatagramSocket) -> Unit)? = null,
  private val logger: DiagnosticLogger? = null,
) : Dns {

  private val resolvedByHost = ConcurrentHashMap<String, List<String>>()
  private val txSeq = AtomicInteger((System.nanoTime() and 0xFFFFL).toInt())

  fun resolvedAddressesForHost(hostname: String): List<String> =
    resolvedByHost[hostname.lowercase()].orEmpty()

  override fun lookup(hostname: String): List<InetAddress> {
    val cleanHost = hostname.trim()
    if (cleanHost.isEmpty()) {
      throw UnknownHostException("Hostname vacío para resolución DNS.")
    }
    if (isNumericIpLiteral(cleanHost)) {
      val literal = InetAddress.getByName(cleanHost)
      resolvedByHost[cleanHost.lowercase()] = listOfNotNull(literal.hostAddress)
      return listOf(literal)
    }

    val addressesA = queryTypeWithErrorTracking(cleanHost, QTYPE_A)
    val resolved =
      if (addressesA.addresses.isNotEmpty()) {
        addressesA.addresses
      } else {
        val addressesAaaa = queryTypeWithErrorTracking(cleanHost, QTYPE_AAAA)
        if (addressesAaaa.addresses.isNotEmpty()) {
          addressesAaaa.addresses
        } else {
          val reason = addressesA.failureDetail ?: addressesAaaa.failureDetail ?: "Sin registros A/AAAA"
          logger?.log(
            "CustomDns",
            LogSeverity.WARNING,
            "DNS ${endpoint.displayLabel()} no resolvió $cleanHost: $reason",
          )
          throw UnknownHostException("DNS ${endpoint.displayLabel()}: $reason ($cleanHost)")
        }
      }

    val ipStrings = resolved.mapNotNull { it.hostAddress }
    resolvedByHost[cleanHost.lowercase()] = ipStrings
    logger?.log(
      "CustomDns",
      LogSeverity.INFO,
      "DNS ${endpoint.displayLabel()} resolvió $cleanHost -> ${ipStrings.joinToString(", ")}",
    )
    return resolved
  }

  private data class QueryOutcome(
    val addresses: List<InetAddress>,
    val failureDetail: String? = null,
  )

  private fun queryTypeWithErrorTracking(hostname: String, qType: Int): QueryOutcome {
    return try {
      val addrs = sendUdpQuery(hostname, qType)
      QueryOutcome(addresses = addrs, failureDetail = if (addrs.isEmpty()) "Respuesta sin registros" else null)
    } catch (e: UnknownHostException) {
      QueryOutcome(addresses = emptyList(), failureDetail = e.message ?: "Error DNS")
    } catch (e: Exception) {
      QueryOutcome(addresses = emptyList(), failureDetail = "${e.javaClass.simpleName}: ${e.message ?: "fallo UDP"}")
    }
  }

  private fun sendUdpQuery(hostname: String, qType: Int): List<InetAddress> {
    val txId = txSeq.incrementAndGet() and 0xFFFF
    val queryBytes = buildDnsQueryPacket(transactionId = txId, hostname = hostname, qType = qType)
    val buffer = ByteArray(1500)
    DatagramSocket().use { socket ->
      socket.soTimeout = timeoutMs
      socketBinder?.invoke(socket)
      val target = InetSocketAddress(endpoint.address, endpoint.port)
      socket.send(DatagramPacket(queryBytes, queryBytes.size, target))
      val responsePacket = DatagramPacket(buffer, buffer.size)
      socket.receive(responsePacket)
      return parseDnsResponse(
        packet = responsePacket.data,
        length = responsePacket.length,
        expectedTransactionId = txId,
        hostname = hostname,
      )
    }
  }

  companion object {
    const val DEFAULT_TIMEOUT_MS = 2_500
    const val QTYPE_A = 1
    const val QTYPE_AAAA = 28

    private val IPV4_REGEX =
      Regex("^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$")
    private val IPV6_CHARS_REGEX = Regex("^[0-9a-fA-F:]+(%[0-9a-zA-Z._-]+)?$")

    fun isNumericIpLiteral(raw: String): Boolean {
      val trimmed = raw.trim().removePrefix("[").removeSuffix("]")
      if (IPV4_REGEX.matches(trimmed)) return true
      if (trimmed.contains(':') && IPV6_CHARS_REGEX.matches(trimmed)) {
        return runCatching { InetAddress.getByName(trimmed) }.isSuccess
      }
      return false
    }

    fun parseDnsServerEndpoint(raw: String): DnsServerEndpoint? {
      val trimmed = raw.trim()
      if (trimmed.isEmpty()) return null

      val hostPart: String
      val portPart: Int

      if (trimmed.startsWith("[")) {
        val closeIdx = trimmed.indexOf(']')
        if (closeIdx <= 1) return null
        hostPart = trimmed.substring(1, closeIdx)
        val remainder = trimmed.substring(closeIdx + 1)
        portPart =
          if (remainder.isEmpty()) {
            53
          } else if (remainder.startsWith(":")) {
            remainder.substring(1).toIntOrNull() ?: return null
          } else {
            return null
          }
      } else {
        val colonCount = trimmed.count { it == ':' }
        if (colonCount == 1) {
          val idx = trimmed.indexOf(':')
          hostPart = trimmed.substring(0, idx)
          portPart = trimmed.substring(idx + 1).toIntOrNull() ?: return null
        } else {
          hostPart = trimmed
          portPart = 53
        }
      }

      if (portPart !in 1..65535) return null
      if (!isNumericIpLiteral(hostPart)) return null

      val inet = runCatching { InetAddress.getByName(hostPart) }.getOrNull() ?: return null
      return DnsServerEndpoint(address = inet, hostText = hostPart, port = portPart)
    }

    fun buildDnsQueryPacket(
      transactionId: Int,
      hostname: String,
      qType: Int = QTYPE_A,
    ): ByteArray {
      val out = ByteArrayOutputStream(64)
      // Header (12 bytes)
      out.write((transactionId ushr 8) and 0xFF)
      out.write(transactionId and 0xFF)
      // Flags: standard query + Recursion Desired (0x0100)
      out.write(0x01)
      out.write(0x00)
      // QDCOUNT = 1
      out.write(0x00)
      out.write(0x01)
      // ANCOUNT = 0, NSCOUNT = 0, ARCOUNT = 0
      repeat(6) { out.write(0x00) }

      val labels = hostname.trim().trimEnd('.').split('.')
      if (labels.isEmpty() || labels.any { it.isEmpty() }) {
        throw UnknownHostException("Nombre de host inválido: $hostname")
      }
      for (label in labels) {
        val bytes = label.toByteArray(Charsets.US_ASCII)
        if (bytes.isEmpty() || bytes.size > 63) {
          throw UnknownHostException("Etiqueta DNS inválida en: $hostname")
        }
        out.write(bytes.size)
        out.write(bytes)
      }
      out.write(0x00) // Root terminator
      // QTYPE
      out.write((qType ushr 8) and 0xFF)
      out.write(qType and 0xFF)
      // QCLASS = IN (1)
      out.write(0x00)
      out.write(0x01)
      return out.toByteArray()
    }

    fun parseDnsResponse(
      packet: ByteArray,
      length: Int,
      expectedTransactionId: Int,
      hostname: String,
    ): List<InetAddress> {
      if (length < 12) {
        throw UnknownHostException("Respuesta DNS truncada (<12 bytes)")
      }
      val rxId = readUInt16(packet, 0)
      if (rxId != expectedTransactionId) {
        throw UnknownHostException("ID de transacción DNS inesperado")
      }
      val flags = readUInt16(packet, 2)
      val isResponse = (flags and 0x8000) != 0
      if (!isResponse) {
        throw UnknownHostException("Paquete recibido no es una respuesta DNS")
      }
      val rcode = flags and 0x000F
      when (rcode) {
        0 -> Unit
        3 -> throw UnknownHostException("NXDOMAIN: dominio inexistente")
        2 -> throw UnknownHostException("SERVFAIL del servidor DNS")
        5 -> throw UnknownHostException("Consulta rechazada (REFUSED) por el DNS")
        else -> throw UnknownHostException("Error DNS RCODE=$rcode")
      }

      val qdCount = readUInt16(packet, 4)
      val anCount = readUInt16(packet, 6)
      var offset = 12

      repeat(qdCount) {
        offset = skipDnsName(packet, offset, length)
        if (offset + 4 > length) {
          throw UnknownHostException("Sección Question DNS truncada")
        }
        offset += 4 // QTYPE + QCLASS
      }

      val resolved = mutableListOf<InetAddress>()
      repeat(anCount) {
        offset = skipDnsName(packet, offset, length)
        if (offset + 10 > length) {
          throw UnknownHostException("Registro Answer DNS truncado")
        }
        val rrType = readUInt16(packet, offset)
        val rrClass = readUInt16(packet, offset + 2)
        // offset + 4..7 is TTL
        val rdLength = readUInt16(packet, offset + 8)
        offset += 10
        if (offset + rdLength > length) {
          throw UnknownHostException("RDATA DNS excede tamaño del paquete")
        }
        if (rrClass == 1) {
          if (rrType == QTYPE_A && rdLength == 4) {
            val addrBytes = packet.copyOfRange(offset, offset + 4)
            resolved.add(InetAddress.getByAddress(hostname, addrBytes))
          } else if (rrType == QTYPE_AAAA && rdLength == 16) {
            val addrBytes = packet.copyOfRange(offset, offset + 16)
            resolved.add(InetAddress.getByAddress(hostname, addrBytes))
          }
        }
        offset += rdLength
      }
      return resolved
    }

    private fun readUInt16(buf: ByteArray, offset: Int): Int =
      ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun skipDnsName(packet: ByteArray, startOffset: Int, length: Int): Int {
      var pos = startOffset
      var steps = 0
      while (pos < length && steps < 128) {
        val len = packet[pos].toInt() and 0xFF
        if (len == 0) {
          return pos + 1
        }
        if ((len and 0xC0) == 0xC0) {
          if (pos + 1 >= length) {
            throw UnknownHostException("Puntero de compresión DNS truncado")
          }
          return pos + 2
        }
        pos += 1 + len
        steps++
      }
      throw UnknownHostException("Nombre DNS malformado en respuesta")
    }
  }
}
