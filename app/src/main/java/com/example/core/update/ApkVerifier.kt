package com.example.core.update

import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object ApkDigest {
  fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    FileInputStream(file).use { input ->
      while (true) {
        val read = input.read(buffer)
        if (read <= 0) break
        digest.update(buffer, 0, read)
      }
    }
    return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
  }
}

interface ApkInspector {
  fun inspectInstalledApp(): ApkArchiveMetadata?

  fun inspectApkFile(apkFile: File): ApkArchiveMetadata?
}

interface ApkVerifier {
  suspend fun verifyDownloadedApk(
    apkFile: File,
    updateInfo: UpdateInfo,
    config: UpdateConfig,
  ): ApkVerificationResult
}

class UpdateApkVerifier(
  private val apkInspector: ApkInspector,
  private val logger: DiagnosticLogger,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ApkVerifier {

  override suspend fun verifyDownloadedApk(
    apkFile: File,
    updateInfo: UpdateInfo,
    config: UpdateConfig,
  ): ApkVerificationResult =
    withContext(ioDispatcher) {
      if (!apkFile.exists() || !apkFile.isFile || apkFile.length() <= 0L) {
        deleteSafely(apkFile)
        return@withContext fail("El archivo APK descargado no existe o está vacío.")
      }

      if (updateInfo.apkSizeBytes != null && updateInfo.apkSizeBytes > 0L && apkFile.length() != updateInfo.apkSizeBytes) {
        deleteSafely(apkFile)
        return@withContext fail(
          "El tamaño del APK (${apkFile.length()} bytes) no coincide con el publicado (${updateInfo.apkSizeBytes} bytes).",
        )
      }

      val actualSha256 =
        runCatching { ApkDigest.sha256Hex(apkFile) }.getOrNull()
          ?: run {
            deleteSafely(apkFile)
            return@withContext fail("No se pudo calcular el hash SHA-256 del APK.")
          }

      val expectedSha256 = updateInfo.sha256.trim().lowercase()
      if (!constantTimeEquals(actualSha256, expectedSha256)) {
        deleteSafely(apkFile)
        return@withContext fail(
          "La verificación SHA-256 falló. El archivo descargado fue eliminado por seguridad.",
        )
      }

      val archiveMetadata = apkInspector.inspectApkFile(apkFile)
      if (archiveMetadata == null) {
        deleteSafely(apkFile)
        return@withContext fail(
          "El archivo APK está corrupto o incompleto; no se pudo leer su manifiesto.",
        )
      }

      if (archiveMetadata.packageName != config.installedPackageName) {
        deleteSafely(apkFile)
        return@withContext fail(
          "El applicationId del APK ('${archiveMetadata.packageName}') no coincide con la app instalada.",
        )
      }

      if (archiveMetadata.versionCode <= config.installedVersionCode) {
        deleteSafely(apkFile)
        return@withContext fail(
          "El versionCode del APK (${archiveMetadata.versionCode}) no es superior al instalado (${config.installedVersionCode}).",
        )
      }

      if (archiveMetadata.versionCode != updateInfo.versionCode) {
        deleteSafely(apkFile)
        return@withContext fail(
          "El versionCode real del APK (${archiveMetadata.versionCode}) no coincide con update.json (${updateInfo.versionCode}).",
        )
      }

      val installedMetadata = apkInspector.inspectInstalledApp()
      if (installedMetadata != null) {
        if (installedMetadata.signingCertSha256s.isEmpty() || archiveMetadata.signingCertSha256s.isEmpty()) {
          deleteSafely(apkFile)
          return@withContext fail("No se pudieron verificar los certificados de firma del APK.")
        }
        val compatibleSignature =
          installedMetadata.signingCertSha256s.any { it in archiveMetadata.signingCertSha256s }
        if (!compatibleSignature) {
          deleteSafely(apkFile)
          return@withContext fail(
            "La firma digital del APK no es compatible con la versión instalada.",
          )
        }
      } else {
        if (archiveMetadata.signingCertSha256s.isEmpty()) {
          deleteSafely(apkFile)
          return@withContext fail("El APK descargado no contiene firma digital válida.")
        }
      }

      logger.log(
        TAG,
        LogSeverity.SUCCESS,
        "APK verificado: SHA-256 válido, package=${archiveMetadata.packageName}, versionCode=${archiveMetadata.versionCode}.",
      )
      ApkVerificationResult.Verified(
        apkFile = apkFile,
        metadata = archiveMetadata,
        sha256Hex = actualSha256,
      )
    }

  private fun fail(reason: String): ApkVerificationResult.Failed {
    logger.log(TAG, LogSeverity.ERROR, "Verificación de APK rechazada: $reason")
    return ApkVerificationResult.Failed(reason)
  }

  private fun deleteSafely(file: File) {
    runCatching {
      if (file.exists()) {
        file.delete()
      }
    }
  }

  private fun constantTimeEquals(a: String, b: String): Boolean {
    if (a.length != b.length) return false
    var diff = 0
    for (i in a.indices) {
      diff = diff or (a[i].code xor b[i].code)
    }
    return diff == 0
  }

  companion object {
    private const val TAG = "ApkVerifier"
  }
}
