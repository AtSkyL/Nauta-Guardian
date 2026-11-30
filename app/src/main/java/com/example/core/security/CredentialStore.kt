package com.example.core.security

import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class StoredCredentials(
  val username: String,
  val password: String,
) {
  override fun toString(): String = "StoredCredentials(username=[REDACTED], password=[REDACTED])"
}

data class CredentialStatus(
  val hasStoredCredentials: Boolean = false,
  val maskedUsername: String? = null,
  val storageMechanism: String = "Android Keystore (AES-256-GCM)",
  val isKeystoreBacked: Boolean = true,
)

data class EncryptedPayload(
  val iv: ByteArray,
  val ciphertext: ByteArray,
)

interface SecretCipher {
  val mechanismLabel: String
  val isHardwareOrKeystoreBacked: Boolean

  fun encrypt(plaintext: ByteArray): EncryptedPayload

  fun decrypt(payload: EncryptedPayload): ByteArray

  fun deleteKey()
}

sealed class CredentialSaveResult {
  data object Saved : CredentialSaveResult()

  data class ValidationError(val reason: String) : CredentialSaveResult()

  data class StorageError(val reason: String) : CredentialSaveResult()
}

interface CredentialStore {
  val status: StateFlow<CredentialStatus>

  suspend fun refreshStatus()

  suspend fun save(username: String, password: String): CredentialSaveResult

  suspend fun load(): StoredCredentials?

  suspend fun clear()
}

/**
 * Almacena credenciales cifradas en disco usando únicamente una clave administrada por `SecretCipher`
 * (en producción: `AndroidKeystoreCipher` AES-256-GCM). Nunca escribe texto plano en disco ni
 * registra secretos en logs.
 */
class EncryptedFileCredentialStore(
  private val storageFile: File,
  private val cipher: SecretCipher,
  private val logger: DiagnosticLogger,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : CredentialStore {

  private val mutex = Mutex()
  private val _status =
    MutableStateFlow(
      CredentialStatus(
        hasStoredCredentials = false,
        maskedUsername = null,
        storageMechanism = cipher.mechanismLabel,
        isKeystoreBacked = cipher.isHardwareOrKeystoreBacked,
      ),
    )
  override val status: StateFlow<CredentialStatus> = _status.asStateFlow()

  override suspend fun refreshStatus() {
    val loaded = load()
    _status.value =
      CredentialStatus(
        hasStoredCredentials = loaded != null,
        maskedUsername = loaded?.let { maskUsername(it.username) },
        storageMechanism = cipher.mechanismLabel,
        isKeystoreBacked = cipher.isHardwareOrKeystoreBacked,
      )
  }

  override suspend fun save(username: String, password: String): CredentialSaveResult {
    val trimmedUser = username.trim()
    if (trimmedUser.isEmpty() || password.isEmpty()) {
      return CredentialSaveResult.ValidationError(
        "El usuario y la contraseña NAUTA son obligatorios.",
      )
    }

    logger.registerSecret(trimmedUser)
    logger.registerSecret(password)
    return try {
      mutex.withLock {
        withContext(ioDispatcher) {
          val encoded = encodeCredentials(trimmedUser, password)
          val encrypted = cipher.encrypt(encoded)
          encoded.fill(0)

          storageFile.parentFile?.mkdirs()
          val baos = ByteArrayOutputStream()
          DataOutputStream(baos).use { dos ->
            dos.writeByte(FORMAT_VERSION)
            dos.writeInt(encrypted.iv.size)
            dos.write(encrypted.iv)
            dos.writeInt(encrypted.ciphertext.size)
            dos.write(encrypted.ciphertext)
          }
          storageFile.writeBytes(baos.toByteArray())
        }
      }
      _status.value =
        CredentialStatus(
          hasStoredCredentials = true,
          maskedUsername = maskUsername(trimmedUser),
          storageMechanism = cipher.mechanismLabel,
          isKeystoreBacked = cipher.isHardwareOrKeystoreBacked,
        )
      logger.log(
        "CredentialStore",
        LogSeverity.SUCCESS,
        "Credenciales NAUTA guardadas de forma cifrada (${cipher.mechanismLabel}).",
      )
      CredentialSaveResult.Saved
    } catch (e: Exception) {
      logger.log(
        "CredentialStore",
        LogSeverity.ERROR,
        "No se pudieron cifrar/guardar las credenciales (${e.javaClass.simpleName}).",
      )
      CredentialSaveResult.StorageError(
        "Error cifrando credenciales con Keystore (${e.javaClass.simpleName}).",
      )
    } finally {
      logger.unregisterSecret(trimmedUser)
      logger.unregisterSecret(password)
    }
  }

  override suspend fun load(): StoredCredentials? {
    return mutex.withLock {
      withContext(ioDispatcher) {
        if (!storageFile.exists()) {
          return@withContext null
        }
        try {
          val raw = storageFile.readBytes()
          val payload =
            DataInputStream(ByteArrayInputStream(raw)).use { dis ->
              val version = dis.readByte().toInt()
              if (version != FORMAT_VERSION) {
                throw IllegalStateException("Versión de almacén no soportada: $version")
              }
              val ivLen = dis.readInt()
              require(ivLen in 8..64) { "IV inválido" }
              val iv = ByteArray(ivLen)
              dis.readFully(iv)
              val cipherLen = dis.readInt()
              require(cipherLen in 1..65536) { "Ciphertext inválido" }
              val ciphertext = ByteArray(cipherLen)
              dis.readFully(ciphertext)
              EncryptedPayload(iv = iv, ciphertext = ciphertext)
            }
          val decrypted = cipher.decrypt(payload)
          val credentials = decodeCredentials(decrypted)
          decrypted.fill(0)
          credentials
        } catch (e: Exception) {
          logger.log(
            "CredentialStore",
            LogSeverity.WARNING,
            "No se pudieron descifrar las credenciales almacenadas (${e.javaClass.simpleName}); se requiere reconfigurar.",
          )
          runCatching { storageFile.delete() }
          null
        }
      }
    }
  }

  override suspend fun clear() {
    mutex.withLock {
      withContext(ioDispatcher) {
        runCatching { storageFile.delete() }
        runCatching { cipher.deleteKey() }
      }
    }
    _status.value =
      CredentialStatus(
        hasStoredCredentials = false,
        maskedUsername = null,
        storageMechanism = cipher.mechanismLabel,
        isKeystoreBacked = cipher.isHardwareOrKeystoreBacked,
      )
    logger.log("CredentialStore", LogSeverity.INFO, "Credenciales cifradas eliminadas del dispositivo.")
  }

  private fun encodeCredentials(username: String, password: String): ByteArray {
    val userBytes = username.toByteArray(Charsets.UTF_8)
    val passBytes = password.toByteArray(Charsets.UTF_8)
    val baos = ByteArrayOutputStream()
    DataOutputStream(baos).use { dos ->
      dos.writeInt(userBytes.size)
      dos.write(userBytes)
      dos.writeInt(passBytes.size)
      dos.write(passBytes)
    }
    userBytes.fill(0)
    passBytes.fill(0)
    return baos.toByteArray()
  }

  private fun decodeCredentials(bytes: ByteArray): StoredCredentials {
    DataInputStream(ByteArrayInputStream(bytes)).use { dis ->
      val userLen = dis.readInt()
      require(userLen in 1..4096) { "Longitud de usuario inválida" }
      val userBytes = ByteArray(userLen)
      dis.readFully(userBytes)
      val passLen = dis.readInt()
      require(passLen in 1..4096) { "Longitud de contraseña inválida" }
      val passBytes = ByteArray(passLen)
      dis.readFully(passBytes)
      val username = String(userBytes, Charsets.UTF_8)
      val password = String(passBytes, Charsets.UTF_8)
      userBytes.fill(0)
      passBytes.fill(0)
      return StoredCredentials(username = username, password = password)
    }
  }

  companion object {
    private const val FORMAT_VERSION = 1

    fun maskUsername(username: String): String {
      val trimmed = username.trim()
      if (trimmed.isEmpty()) return "***"
      val atIndex = trimmed.indexOf('@')
      return if (atIndex > 1) {
        val prefix = trimmed.take(2)
        val domain = trimmed.substring(atIndex)
        "$prefix***$domain"
      } else if (trimmed.length > 2) {
        "${trimmed.take(2)}***"
      } else {
        "***"
      }
    }
  }
}
