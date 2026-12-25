package com.example.android.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import com.example.core.update.ApkArchiveMetadata
import com.example.core.update.ApkInspector
import java.io.File
import java.security.MessageDigest

class AndroidApkInspector(
  private val context: Context,
  private val logger: DiagnosticLogger? = null,
) : ApkInspector {

  override fun inspectInstalledApp(): ApkArchiveMetadata? {
    val pm = context.packageManager
    val flags = signingFlags()
    val pkgInfo =
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
          @Suppress("DEPRECATION")
          pm.getPackageInfo(context.packageName, flags)
        }
      }.onFailure { err ->
        logger?.log(
          TAG,
          LogSeverity.ERROR,
          "No se pudo inspeccionar app instalada (${context.packageName}): ${err.javaClass.simpleName}: ${err.message}",
        )
      }.getOrNull() ?: return null
    return extractMetadata(pkgInfo, sourceLabel = "app instalada")
  }

  override fun inspectApkFile(apkFile: File): ApkArchiveMetadata? {
    if (!apkFile.exists() || !apkFile.isFile) {
      logger?.log(TAG, LogSeverity.ERROR, "Archivo APK no encontrado para inspección: ${apkFile.name}")
      return null
    }
    val pm = context.packageManager
    val flags = signingFlags()
    val archiveInfo =
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.getPackageArchiveInfo(
            apkFile.absolutePath,
            PackageManager.PackageInfoFlags.of(flags.toLong()),
          )
        } else {
          @Suppress("DEPRECATION")
          pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
        }
      }.onFailure { err ->
        logger?.log(
          TAG,
          LogSeverity.ERROR,
          "No se pudo leer el archivo APK (${apkFile.name}): ${err.javaClass.simpleName}: ${err.message}",
        )
      }.getOrNull()
    if (archiveInfo == null) {
      logger?.log(
        TAG,
        LogSeverity.ERROR,
        "PackageManager.getPackageArchiveInfo devolvió null para ${apkFile.name} (size=${apkFile.length()} bytes).",
      )
      return null
    }
    return extractMetadata(archiveInfo, sourceLabel = apkFile.name)
  }

  private fun signingFlags(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      PackageManager.GET_SIGNING_CERTIFICATES
    } else {
      @Suppress("DEPRECATION")
      PackageManager.GET_SIGNATURES
    }

  private fun extractMetadata(info: PackageInfo, sourceLabel: String): ApkArchiveMetadata? {
    val packageName = info.packageName.takeIf { it.isNotBlank() } ?: run {
      logger?.log(TAG, LogSeverity.ERROR, "Metadatos sin packageName válido en $sourceLabel.")
      return null
    }
    val versionCode =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        info.longVersionCode
      } else {
        @Suppress("DEPRECATION")
        info.versionCode.toLong()
      }

    val certDigests = mutableSetOf<String>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      val signingInfo = info.signingInfo
      val signatures =
        if (signingInfo != null) {
          if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
          } else {
            signingInfo.signingCertificateHistory
          }
        } else {
          null
        }
      signatures?.forEach { sig ->
        certDigests += sha256Hex(sig.toByteArray())
      }
    }

    if (certDigests.isEmpty()) {
      @Suppress("DEPRECATION")
      info.signatures?.forEach { sig ->
        certDigests += sha256Hex(sig.toByteArray())
      }
    }

    if (certDigests.isEmpty()) {
      logger?.log(
        TAG,
        LogSeverity.WARNING,
        "No se obtuvieron firmas de certificado para $sourceLabel (package=$packageName, versionCode=$versionCode).",
      )
    }

    return ApkArchiveMetadata(
      packageName = packageName,
      versionCode = versionCode,
      versionName = info.versionName,
      signingCertSha256s = certDigests,
    )
  }

  private fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { b -> "%02x".format(b) }
  }

  private companion object {
    const val TAG = "ApkInspector"
  }
}
