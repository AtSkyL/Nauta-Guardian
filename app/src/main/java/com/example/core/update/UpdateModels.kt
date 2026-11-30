package com.example.core.update

import java.io.File

data class UpdateConfig(
  val owner: String,
  val repo: String,
  val installedPackageName: String,
  val installedVersionCode: Long,
  val installedVersionName: String,
) {
  val repositorySlug: String
    get() = "$owner/$repo"

  companion object {
    fun fromRepositorySlug(
      slug: String,
      installedPackageName: String,
      installedVersionCode: Long,
      installedVersionName: String,
    ): UpdateConfig {
      val parts = slug.trim().split('/', limit = 2)
      val owner = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: "AtSkyL"
      val repo = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "Nauta-Guardian"
      return UpdateConfig(
        owner = owner,
        repo = repo,
        installedPackageName = installedPackageName,
        installedVersionCode = installedVersionCode,
        installedVersionName = installedVersionName,
      )
    }
  }
}

data class UpdateInfo(
  val versionCode: Long,
  val versionName: String,
  val apkName: String,
  val sha256: String,
  val changelog: String,
  val mandatory: Boolean,
  val apkSizeBytes: Long?,
  val apkDownloadUrl: String,
  val releaseTag: String,
  val releaseHtmlUrl: String? = null,
)

data class DownloadProgress(
  val bytesDownloaded: Long = 0L,
  val totalBytes: Long? = null,
  val percent: Int? = null,
)

data class ApkArchiveMetadata(
  val packageName: String,
  val versionCode: Long,
  val versionName: String?,
  val signingCertSha256s: Set<String>,
)

sealed class ApkVerificationResult {
  data class Verified(
    val apkFile: File,
    val metadata: ApkArchiveMetadata,
    val sha256Hex: String,
  ) : ApkVerificationResult()

  data class Failed(
    val reason: String,
  ) : ApkVerificationResult()
}

sealed class ReleaseFetchResult {
  data class Success(
    val updateInfo: UpdateInfo,
  ) : ReleaseFetchResult()

  data class NoReleasePublished(
    val message: String,
  ) : ReleaseFetchResult()

  data class HttpError(
    val statusCode: Int,
    val message: String,
  ) : ReleaseFetchResult()

  data class NetworkError(
    val message: String,
  ) : ReleaseFetchResult()

  data class InvalidMetadata(
    val message: String,
  ) : ReleaseFetchResult()
}

data class AccessibilityServiceItem(
  val componentShortName: String,
  val label: String,
  val isEnabled: Boolean,
)

data class AccessibilityServiceDiagnostic(
  val declaredServices: List<AccessibilityServiceItem> = emptyList(),
  val disabledServices: List<AccessibilityServiceItem> = emptyList(),
  val versionUpdatedSinceLastCheck: Boolean = false,
) {
  val hasDeclaredServices: Boolean
    get() = declaredServices.isNotEmpty()

  val hasDisabledServices: Boolean
    get() = disabledServices.isNotEmpty()
}

sealed class UpdateStatus {
  data object Idle : UpdateStatus()

  data object Checking : UpdateStatus()

  data class UpToDate(
    val installedVersionName: String,
    val installedVersionCode: Long,
    val latestVersionName: String? = null,
  ) : UpdateStatus()

  data class UpdateAvailable(
    val info: UpdateInfo,
  ) : UpdateStatus()

  data class Downloading(
    val info: UpdateInfo,
    val progress: DownloadProgress,
  ) : UpdateStatus()

  data class Verifying(
    val info: UpdateInfo,
  ) : UpdateStatus()

  data class PermissionRequired(
    val info: UpdateInfo,
    val verifiedApkPath: String,
  ) : UpdateStatus()

  data class ReadyToInstall(
    val info: UpdateInfo,
    val verifiedApkPath: String,
  ) : UpdateStatus()

  data class InstallCancelled(
    val info: UpdateInfo,
    val verifiedApkPath: String,
  ) : UpdateStatus()

  data class Error(
    val message: String,
    val retryableInfo: UpdateInfo? = null,
  ) : UpdateStatus()
}

data class UpdateUiState(
  val installedVersionName: String = "",
  val installedVersionCode: Long = 0L,
  val repositorySlug: String = "",
  val status: UpdateStatus = UpdateStatus.Idle,
  val accessibilityDiagnostic: AccessibilityServiceDiagnostic = AccessibilityServiceDiagnostic(),
)
