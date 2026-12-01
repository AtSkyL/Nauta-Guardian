package com.example

import com.example.core.connectivity.CustomUdpDns
import com.example.core.connectivity.InternetCheckResult
import com.example.core.connectivity.InternetChecker
import com.example.core.connectivity.InternetCheckerConfig
import com.example.core.connectivity.ProbeEndpoint
import com.example.core.logging.InMemoryDiagnosticLogger
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.ByteArrayOutputStream
import java.io.IOException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InternetCheckerTest {

  private val testConfig =
    InternetCheckerConfig(
      endpoints =
        listOf(
          ProbeEndpoint("probe1", "https://connectivitycheck.gstatic.com/generate_204", 204),
          ProbeEndpoint("probe2", "https://cp.cloudflare.com/generate_204", 204),
        ),
      maxRetriesPerEndpoint = 0,
    )

  @Test
  fun `returns InternetAvailable when probes respond with 204 empty body`() = runTest {
    val engine =
      MockEngine {
        respond(
          content = "",
          status = HttpStatusCode.NoContent,
        )
      }
    val checker = InternetChecker(engine, InMemoryDiagnosticLogger())
    val result = checker.check(testConfig)
    assertTrue(result is InternetCheckResult.InternetAvailable)
  }

  @Test
  fun `never treats HTTP 200 HTML response on 204 probe as InternetAvailable`() = runTest {
    val engine =
      MockEngine {
        respond(
          content = "<html><body><form action='https://secure.etecsa.net:8443/'>Login</form></body></html>",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, "text/html"),
        )
      }
    val checker = InternetChecker(engine, InMemoryDiagnosticLogger())
    val result = checker.check(testConfig)
    assertTrue(result is InternetCheckResult.CaptivePortalDetected)
  }

  @Test
  fun `detects captive portal on HTTP 302 redirect`() = runTest {
    val engine =
      MockEngine {
        respond(
          content = "",
          status = HttpStatusCode.Found,
          headers = headersOf(HttpHeaders.Location, "https://secure.etecsa.net:8443/"),
        )
      }
    val checker = InternetChecker(engine, InMemoryDiagnosticLogger())
    val result = checker.check(testConfig)
    assertTrue(result is InternetCheckResult.CaptivePortalDetected)
  }

  @Test
  fun `detects captive TLS interception on SSLPeerUnverifiedException`() = runTest {
    val engine = MockEngine { throw SSLPeerUnverifiedException("Hostname mismatch") }
    val checker = InternetChecker(engine, InMemoryDiagnosticLogger())
    val result = checker.check(testConfig)
    assertTrue(result is InternetCheckResult.CaptivePortalDetected)
  }

  @Test
  fun `returns NoInternet when all probes fail with IOException`() = runTest {
    val engine = MockEngine { throw IOException("Network unreachable") }
    val checker = InternetChecker(engine, InMemoryDiagnosticLogger())
    val result = checker.check(testConfig)
    assertTrue(result is InternetCheckResult.NoInternet)
  }

  @Test
  fun `rejects invalid custom DNS server without falling back to system DNS`() = runTest {
    val engine = MockEngine { respond("", HttpStatusCode.NoContent) }
    val checker = InternetChecker(engine, InMemoryDiagnosticLogger())
    val result =
      checker.check(
        testConfig.copy(customDnsServer = "not-an-ip.invalid"),
      )
    assertTrue(result is InternetCheckResult.Inconclusive)
    assertTrue((result as InternetCheckResult.Inconclusive).reason.contains("inválido"))
  }

  @Test
  fun `uses custom DNS engine when valid custom DNS IP is provided`() = runTest {
    val systemEngine = MockEngine { throw AssertionError("System engine must not be called") }
    val customEngine = MockEngine { respond("", HttpStatusCode.NoContent) }
    val checker =
      InternetChecker(
        engine = systemEngine,
        logger = InMemoryDiagnosticLogger(),
        customDnsEngineFactory = { customEngine },
      )
    val result = checker.check(testConfig.copy(customDnsServer = "1.1.1.1"))
    assertTrue(result is InternetCheckResult.InternetAvailable)
    assertEquals("1.1.1.1", result.dnsServerUsed)
  }

  @Test
  fun `parses valid DNS endpoints and rejects hostnames`() {
    val v4 = CustomUdpDns.parseDnsServerEndpoint("8.8.8.8")
    assertNotNull(v4)
    assertEquals(53, v4!!.port)
    assertEquals("8.8.8.8", v4.displayLabel())

    val v4Port = CustomUdpDns.parseDnsServerEndpoint("192.168.1.1:5353")
    assertNotNull(v4Port)
    assertEquals(5353, v4Port!!.port)

    assertNull(CustomUdpDns.parseDnsServerEndpoint("dns.google"))
    assertNull(CustomUdpDns.parseDnsServerEndpoint("999.1.1.1"))
    assertNull(CustomUdpDns.parseDnsServerEndpoint("1.1.1.1:99999"))
  }

  @Test
  fun `encodes DNS query and parses compressed A record response`() {
    val txId = 0x1234
    val query = CustomUdpDns.buildDnsQueryPacket(txId, "example.com", CustomUdpDns.QTYPE_A)
    assertEquals(0x12, query[0].toInt() and 0xFF)
    assertEquals(0x34, query[1].toInt() and 0xFF)

    // Construct a minimal DNS response echoing the question + 1 compressed A record (93.184.216.34)
    val resp = ByteArrayOutputStream()
    resp.write(byteArrayOf(0x12, 0x34)) // ID
    resp.write(byteArrayOf(0x81.toByte(), 0x80.toByte())) // Flags: Response, RD, RA, NOERROR
    resp.write(byteArrayOf(0x00, 0x01)) // QDCOUNT=1
    resp.write(byteArrayOf(0x00, 0x01)) // ANCOUNT=1
    resp.write(byteArrayOf(0x00, 0x00, 0x00, 0x00)) // NSCOUNT=0, ARCOUNT=0
    // Question: copy from query offset 12 to end
    resp.write(query, 12, query.size - 12)
    // Answer: compressed pointer to offset 12 (0xC0 0x0C)
    resp.write(byteArrayOf(0xC0.toByte(), 0x0C))
    resp.write(byteArrayOf(0x00, 0x01)) // TYPE A
    resp.write(byteArrayOf(0x00, 0x01)) // CLASS IN
    resp.write(byteArrayOf(0x00, 0x00, 0x01, 0x2C)) // TTL 300s
    resp.write(byteArrayOf(0x00, 0x04)) // RDLENGTH 4
    resp.write(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)) // 93.184.216.34

    val bytes = resp.toByteArray()
    val parsed = CustomUdpDns.parseDnsResponse(bytes, bytes.size, txId, "example.com")
    assertEquals(1, parsed.size)
    assertEquals("93.184.216.34", parsed.first().hostAddress)
  }
}
