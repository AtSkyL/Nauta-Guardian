package com.example.android.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import java.io.File

interface ApkInstaller {
  fun canRequestPackageInstalls(): Boolean

  fun createUnknownSourcesSettingsIntent(): Intent

  fun createInstallIntent(apkFile: File): Intent?
}

class AndroidApkInstaller(
  private val context: Context,
  private val logger: DiagnosticLogger,
) : ApkInstaller {

  private val updatesDir: File
    get() = File(context.filesDir, UPDATES_DIR_NAME)

  override fun canRequestPackageInstalls(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
    } else {
      true
    }
  }

  override fun createUnknownSourcesSettingsIntent(): Intent {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.parse("package:${context.packageName}"),
      )
    } else {
      Intent(Settings.ACTION_SECURITY_SETTINGS)
    }
  }

  override fun createInstallIntent(apkFile: File): Intent? {
    val canonicalUpdates = updatesDir.canonicalFile
    val canonicalApk = apkFile.canonicalFile
    val boundary = canonicalUpdates.path + File.separator
    if (!canonicalApk.exists() || !canonicalApk.isFile || !canonicalApk.path.startsWith(boundary)) {
      logger.log(TAG, LogSeverity.ERROR, "El APK no está en el directorio privado esperado.")
      return null
    }

    val authority = "${context.packageName}.fileprovider"
    val contentUri =
      runCatching {
        FileProvider.getUriForFile(context, authority, canonicalApk)
      }.onFailure { err ->
        logger.log(
          TAG,
          LogSeverity.ERROR,
          "No se pudo generar URI de FileProvider: ${err.javaClass.simpleName}",
        )
      }.getOrNull() ?: return null

    logger.log(TAG, LogSeverity.INFO, "Preparando solicitud oficial de instalación para ${canonicalApk.name}.")
    return Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(contentUri, APK_MIME_TYPE)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
  }

  companion object {
    private const val TAG = "ApkInstaller"
    const val UPDATES_DIR_NAME = "updates"
    private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
  }
}
