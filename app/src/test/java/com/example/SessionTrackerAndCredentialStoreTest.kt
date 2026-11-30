package com.example

import com.example.core.logging.InMemoryDiagnosticLogger
import com.example.core.nauta.RemainingTimeResult
import com.example.core.nauta.SessionOrigin
import com.example.core.nauta.SessionTracker
import com.example.core.security.CredentialSaveResult
import com.example.core.security.EncryptedFileCredentialStore
import com.example.core.security.EncryptedPayload
import com.example.core.security.SecretCipher
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionTrackerAndCredentialStoreTest {

  @get:Rule
  val tempFolder = TemporaryFolder()

  private class InMemoryAesGcmTestCipher : SecretCipher {
    override val mechanismLabel: String = "Test AES-256-GCM"
    override val isHardwareOrKeystoreBacked: Boolean = false
    private var key: SecretKey? = generateKey()

    private fun generateKey(): SecretKey =
      KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    override fun encrypt(plaintext: ByteArray): EncryptedPayload {
      val activeKey = key ?: generateKey().also { key = it }
      val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, activeKey, GCMParameterSpec(128, iv))
      return EncryptedPayload(iv = iv, ciphertext = cipher.doFinal(plaintext))
    }

    override fun decrypt(payload: EncryptedPayload): ByteArray {
      val activeKey = key ?: throw IllegalStateException("Key deleted")
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, activeKey, GCMParameterSpec(128, payload.iv))
      return cipher.doFinal(payload.ciphertext)
    }

    override fun deleteKey() {
      key = null
    }
  }

  @Test
  fun `session tracker uses monotonic clock, never invents remaining time, and resets on restart`() {
    var monoNow = 100_000L
    var wallNow = 500_000L
    val tracker = SessionTracker({ monoNow }, { wallNow })

    tracker.markUnknownAfterRestart(hasSavedConfig = true)
    assertEquals(SessionOrigin.UNKNOWN_AFTER_RESTART, tracker.current().origin)
    assertNull(tracker.current().computeElapsedSeconds(monoNow))
    assertTrue(tracker.current().remainingTime is RemainingTimeResult.Unavailable)

    tracker.markConnectedByAppAuth(sessionInfo = null, dataSession = null)
    monoNow += 65_000L
    assertEquals(65L, tracker.current().computeElapsedSeconds(monoNow))
    assertEquals("00:01:05", SessionTracker.formatDuration(65L))
    assertTrue(tracker.current().remainingTime is RemainingTimeResult.Unavailable)

    tracker.markDisconnectedOrExpired(clearValidSnapshot = true, reason = "Expirada")
    assertNull(tracker.current().computeElapsedSeconds(monoNow))
  }

  @Test
  fun `credential store encrypts credentials on disk without plaintext or log leaks`() = runTest {
    val logger = InMemoryDiagnosticLogger()
    val storageFile = File(tempFolder.root, "nauta_credentials.enc")
    val store = EncryptedFileCredentialStore(storageFile, InMemoryAesGcmTestCipher(), logger)

    val blankRes = store.save("", "secret")
    assertTrue(blankRes is CredentialSaveResult.ValidationError)

    val saveRes = store.save("miusuario@nauta.com.cu", "MiClaveUltraSecreta99")
    assertTrue(saveRes is CredentialSaveResult.Saved)
    assertTrue(store.status.value.hasStoredCredentials)
    assertEquals("mi***@nauta.com.cu", store.status.value.maskedUsername)

    // Disk file must NOT contain plaintext username or password
    val rawBytesText = storageFile.readBytes().toString(Charsets.ISO_8859_1)
    assertFalse(rawBytesText.contains("miusuario@nauta.com.cu"))
    assertFalse(rawBytesText.contains("MiClaveUltraSecreta99"))

    // Logs must NOT contain secrets
    assertFalse(logger.entries.value.any { it.message.contains("MiClaveUltraSecreta99") })
    assertFalse(logger.entries.value.any { it.message.contains("miusuario@nauta.com.cu") })

    val loaded = store.load()
    assertNotNull(loaded)
    assertEquals("miusuario@nauta.com.cu", loaded!!.username)
    assertEquals("MiClaveUltraSecreta99", loaded.password)
    assertFalse(loaded.toString().contains("MiClaveUltraSecreta99"))

    // Clear removes file and resets status
    store.clear()
    assertFalse(storageFile.exists())
    assertFalse(store.status.value.hasStoredCredentials)
    assertNull(store.load())
  }

  @Test
  fun `credential store handles corrupted ciphertext safely by deleting and returning null`() = runTest {
    val logger = InMemoryDiagnosticLogger()
    val storageFile = File(tempFolder.root, "nauta_credentials.enc")
    storageFile.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6))
    val store = EncryptedFileCredentialStore(storageFile, InMemoryAesGcmTestCipher(), logger)

    assertNull(store.load())
    assertFalse(storageFile.exists())
  }
}
