package com.example.android.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.example.core.update.ApkArchiveMetadata
import com.example.core.update.ApkInspector
import java.io.File
import java.security.MessageDigest

class AndroidApkInspector(
  private val context: Context,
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
      }.getOrNull() ?: return null
    return extractMetadata(pkgInfo)
  }

  override fun inspectApkFile(apkFile: File): ApkArchiveMetadata? {
    if (!apkFile.exists() || !apkFile.isFile) return null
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
      }.getOrNull() ?: return null
    return extractMetadata(archiveInfo)
  }

  private fun signingFlags(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      PackageManager.GET_SIGNING_CERTIFICATES
    } else {
      @Suppress("DEPRECATION")
      PackageManager.GET_SIGNATURES
    }

  private fun extractMetadata(info: PackageInfo): ApkArchiveMetadata? {
    val packageName = info.packageName?.takeIf { it.isNotBlank() } ?: return null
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
}
