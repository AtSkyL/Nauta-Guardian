package com.example.android.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.example.core.security.EncryptedPayload
import com.example.core.security.SecretCipher
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Cifrado simétrico AES-256-GCM respaldado por Android Keystore.
 * La clave no es exportable fuera del proveedor Keystore del dispositivo.
 */
class AndroidKeystoreCipher(
  private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : SecretCipher {

  override val mechanismLabel: String = "Android Keystore (AES-256-GCM)"
  override val isHardwareOrKeystoreBacked: Boolean = true

  override fun encrypt(plaintext: ByteArray): EncryptedPayload {
    val secretKey = getOrCreateSecretKey()
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, secretKey)
    val iv = cipher.iv
    val ciphertext = cipher.doFinal(plaintext)
    return EncryptedPayload(iv = iv, ciphertext = ciphertext)
  }

  override fun decrypt(payload: EncryptedPayload): ByteArray {
    val secretKey =
      loadExistingSecretKey()
        ?: throw IllegalStateException("Clave Keystore ausente para descifrado.")
    val cipher = Cipher.getInstance(TRANSFORMATION)
    val spec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, payload.iv)
    cipher.init(Cipher.DECRYPT_MODE, secretKey, spec)
    return cipher.doFinal(payload.ciphertext)
  }

  override fun deleteKey() {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    if (keyStore.containsAlias(keyAlias)) {
      keyStore.deleteEntry(keyAlias)
    }
  }

  private fun loadExistingSecretKey(): SecretKey? {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    val entry = keyStore.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
    return entry?.secretKey
  }

  private fun getOrCreateSecretKey(): SecretKey {
    loadExistingSecretKey()?.let { return it }
    val keyGenerator =
      KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
    val spec =
      KeyGenParameterSpec.Builder(
        keyAlias,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
      )
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(KEY_SIZE_BITS)
        .setRandomizedEncryptionRequired(true)
        .build()
    keyGenerator.init(spec)
    return keyGenerator.generateKey()
  }

  companion object {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val DEFAULT_KEY_ALIAS = "nauta_guardian_credentials_aes_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val KEY_SIZE_BITS = 256
    private const val GCM_TAG_LENGTH_BITS = 128
  }
}
