package com.example

import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.android.update.AccessibilityServiceStatusChecker
import com.example.android.update.AndroidApkInstaller
import com.example.android.update.ApkInstaller
import com.example.core.logging.InMemoryDiagnosticLogger
import com.example.core.update.AccessibilityServiceDiagnostic
import com.example.core.update.AccessibilityServiceItem
import com.example.core.update.ApkArchiveMetadata
import com.example.core.update.ApkDownloadResult
import com.example.core.update.ApkDownloader
import com.example.core.update.ApkInspector
import com.example.core.update.DownloadProgress
import com.example.core.update.GitHubReleaseRepository
import com.example.core.update.ReleaseFetchResult
import com.example.core.update.UpdateApkVerifier
import com.example.core.update.UpdateConfig
import com.example.core.update.UpdateInfo
import com.example.core.update.UpdateManager
import com.example.core.update.UpdateStatus
import com.example.ui.NautaGuardianUiState
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.NautaGuardianTheme
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateManagerAndUiTest {

  @get:Rule
  val tempFolder = TemporaryFolder()

  @get:Rule
  val composeTestRule = createComposeRule()

  private val config =
    UpdateConfig(
      owner = "AtSkyL",
      repo = "Nauta-Guardian",
      installedPackageName = "com.aistudio.nautaguardian.qxmvkt",
      installedVersionCode = 6L,
      installedVersionName = "2.0.1",
    )

  private fun sha256Of(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

  private fun createUpdateInfo(
    versionCode: Long = 7L,
    versionName: String = "2.1.0",
    payload: ByteArray = "fake-apk-payload".encodeToByteArray(),
    shaOverride: String? = null,
  ) =
    UpdateInfo(
      versionCode = versionCode,
      versionName = versionName,
      apkName = "app-release.apk",
      sha256 = shaOverride ?: sha256Of(payload),
      changelog = "- Mejoras de estabilidad",
      mandatory = false,
      apkSizeBytes = payload.size.toLong(),
      apkDownloadUrl = "https://github.com/AtSkyL/Nauta-Guardian/releases/download/v$versionName/app-release.apk",
      releaseTag = "v$versionName",
    )

  private fun buildManager(
    scope: TestScope,
    updatesDir: File,
    repo: FakeReleaseRepository,
    downloader: ApkDownloader,
    inspector: ApkInspector,
    installer: FakeApkInstaller,
    accessibilityChecker: FakeAccessibilityChecker = FakeAccessibilityChecker(),
  ): UpdateManager {
    val logger = InMemoryDiagnosticLogger()
    return UpdateManager(
      config = config,
      updatesDir = updatesDir,
      releaseRepository = repo,
      apkDownloader = downloader,
      apkVerifier = UpdateApkVerifier(inspector, logger, StandardTestDispatcher(scope.testScheduler)),
      apkInstaller = installer,
      accessibilityChecker = accessibilityChecker,
      logger = logger,
      scope = scope,
    )
  }

  @Test
  fun `does NOT perform automatic update check on initialization`() = runTest {
    val repo = FakeReleaseRepository(ReleaseFetchResult.NoReleasePublished("none"))
    val manager =
      buildManager(
        scope = this,
        updatesDir = tempFolder.newFolder("updates"),
        repo = repo,
        downloader = FakeDownloader(),
        inspector = defaultInspector(),
        installer = FakeApkInstaller(),
      )

    advanceUntilIdle()
    assertEquals(0, repo.fetchCalls)
    assertTrue(manager.state.value.status is UpdateStatus.Idle)
  }

  @Test
  fun `scenario 1 - app is already up to date`() = runTest {
    val info = createUpdateInfo(versionCode = 6L, versionName = "2.0.1")
    val repo = FakeReleaseRepository(ReleaseFetchResult.Success(info))
    val manager =
      buildManager(
        scope = this,
        updatesDir = tempFolder.newFolder("updates"),
        repo = repo,
        downloader = FakeDownloader(),
        inspector = defaultInspector(),
        installer = FakeApkInstaller(),
      )

    manager.checkForUpdates()
    advanceUntilIdle()

    assertTrue(manager.state.value.status is UpdateStatus.UpToDate)
  }

  @Test
  fun `scenario 2 - new version available exposes details`() = runTest {
    val info = createUpdateInfo(versionCode = 7L, versionName = "2.1.0")
    val repo = FakeReleaseRepository(ReleaseFetchResult.Success(info))
    val manager =
      buildManager(
        scope = this,
        updatesDir = tempFolder.newFolder("updates"),
        repo = repo,
        downloader = FakeDownloader(),
        inspector = defaultInspector(),
        installer = FakeApkInstaller(),
      )

    manager.checkForUpdates()
    advanceUntilIdle()

    val status = manager.state.value.status
    assertTrue(status is UpdateStatus.UpdateAvailable)
    assertEquals("2.1.0", (status as UpdateStatus.UpdateAvailable).info.versionName)
  }

  @Test
  fun `scenario 3 and 4 - offline and GitHub HTTP error produce understandable errors`() = runTest {
    val updatesDir = tempFolder.newFolder("updates")
    val offlineRepo =
      FakeReleaseRepository(ReleaseFetchResult.NetworkError("No hay conexión a Internet."))
    val offlineManager =
      buildManager(this, updatesDir, offlineRepo, FakeDownloader(), defaultInspector(), FakeApkInstaller())
    offlineManager.checkForUpdates()
    advanceUntilIdle()
    assertTrue(offlineManager.state.value.status is UpdateStatus.Error)
    assertTrue((offlineManager.state.value.status as UpdateStatus.Error).message.contains("conexión"))

    val httpErrorRepo =
      FakeReleaseRepository(ReleaseFetchResult.HttpError(502, "GitHub devolvió HTTP 502."))
    val httpManager =
      buildManager(this, updatesDir, httpErrorRepo, FakeDownloader(), defaultInspector(), FakeApkInstaller())
    httpManager.checkForUpdates()
    advanceUntilIdle()
    assertTrue(httpManager.state.value.status is UpdateStatus.Error)
    assertTrue((httpManager.state.value.status as UpdateStatus.Error).message.contains("502"))
  }

  @Test
  fun `scenario 5 - APK download failure transitions to retryable error`() = runTest {
    val info = createUpdateInfo()
    val repo = FakeReleaseRepository(ReleaseFetchResult.Success(info))
    val downloader = FakeDownloader(failWith = "Error de red descargando APK.")
    val manager =
      buildManager(this, tempFolder.newFolder("updates"), repo, downloader, defaultInspector(), FakeApkInstaller())

    manager.checkForUpdates()
    advanceUntilIdle()
    manager.downloadAndVerifyUpdate()
    advanceUntilIdle()

    val status = manager.state.value.status
    assertTrue(status is UpdateStatus.Error)
    assertNotNull((status as UpdateStatus.Error).retryableInfo)
  }

  @Test
  fun `scenario 6 - SHA-256 mismatch deletes file and cancels installation`() = runTest {
    val payload = "real-payload".encodeToByteArray()
    val info = createUpdateInfo(payload = payload, shaOverride = "f".repeat(64))
    val repo = FakeReleaseRepository(ReleaseFetchResult.Success(info))
    val updatesDir = tempFolder.newFolder("updates")
    val downloader = FakeDownloader(payload = payload)
    val installer = FakeApkInstaller(canInstall = true)
    val manager =
      buildManager(this, updatesDir, repo, downloader, defaultInspector(), installer)

    manager.checkForUpdates()
    advanceUntilIdle()
    manager.downloadAndVerifyUpdate()
    advanceUntilIdle()

    val status = manager.state.value.status
    assertTrue(status is UpdateStatus.Error)
    assertTrue((status as UpdateStatus.Error).message.contains("SHA-256"))
    assertFalse(File(updatesDir, "app-release.apk").exists())
  }

  @Test
  fun `scenario 7 - user cancels download cleanly`() = runTest(StandardTestDispatcher()) {
    val info = createUpdateInfo()
    val repo = FakeReleaseRepository(ReleaseFetchResult.Success(info))
    val updatesDir = tempFolder.newFolder("updates")
    val gate = CompletableDeferred<Unit>()
    val downloader = FakeDownloader(suspendGate = gate)
    val manager =
      buildManager(this, updatesDir, repo, downloader, defaultInspector(), FakeApkInstaller())

    manager.checkForUpdates()
    advanceUntilIdle()
    manager.downloadAndVerifyUpdate()
    runCurrent()
    assertTrue(manager.state.value.status is UpdateStatus.Downloading)

    manager.cancelDownload()
    advanceUntilIdle()
    assertTrue(manager.state.value.status is UpdateStatus.UpdateAvailable)
    assertFalse(File(updatesDir, "app-release.apk").exists())
  }

  @Test
  fun `scenario 8, 9 and 10 - permission required, install cancelled, and install launched`() = runTest {
    val payload = "verified-apk-content".encodeToByteArray()
    val info = createUpdateInfo(payload = payload)
    val repo = FakeReleaseRepository(ReleaseFetchResult.Success(info))
    val updatesDir = tempFolder.newFolder("updates")
    val downloader = FakeDownloader(payload = payload)
    val installer = FakeApkInstaller(canInstall = false)
    val manager =
      buildManager(this, updatesDir, repo, downloader, defaultInspector(), installer)

    manager.checkForUpdates()
    advanceUntilIdle()
    manager.downloadAndVerifyUpdate()
    advanceUntilIdle()

    // Scenario 8: Android denies unknown sources initially
    assertTrue(manager.state.value.status is UpdateStatus.PermissionRequired)
    var launched = false
    manager.requestInstall { launched = true }
    assertFalse(launched)

    // User grants unknown sources permission and returns
    installer.canInstall = true
    manager.onUnknownSourcesSettingsReturned()
    assertTrue(manager.state.value.status is UpdateStatus.ReadyToInstall)

    // Scenario 10: Ready to launch official install Intent
    var launchedIntent: Intent? = null
    manager.requestInstall { intent -> launchedIntent = intent }
    assertNotNull(launchedIntent)
    assertEquals(Intent.ACTION_VIEW, launchedIntent?.action)

    // Scenario 9: User cancels installation in system dialog
    manager.onInstallFlowReturned()
    assertTrue(manager.state.value.status is UpdateStatus.InstallCancelled)
  }

  @Test
  fun `real AndroidApkInstaller builds FileProvider URI strictly inside filesDir updates`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val installer = AndroidApkInstaller(context, InMemoryDiagnosticLogger())
    val updatesDir = File(context.filesDir, AndroidApkInstaller.UPDATES_DIR_NAME).apply { mkdirs() }
    val apk = File(updatesDir, "app-release.apk").apply { writeText("apk") }

    val intent = installer.createInstallIntent(apk)
    assertNotNull(intent)
    assertEquals(Intent.ACTION_VIEW, intent?.action)
    assertEquals("application/vnd.android.package-archive", intent?.type)
    assertTrue((intent?.flags ?: 0) and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    assertEquals("content", intent?.data?.scheme)
    assertTrue(intent?.data?.authority?.endsWith(".fileprovider") == true)
    apk.delete()
  }

  @Test
  fun `scenario 11 - AccessibilityService enabled and disabled post-update diagnostics`() = runTest {
    val updatesDir = tempFolder.newFolder("updates")
    val repo = FakeReleaseRepository(ReleaseFetchResult.NoReleasePublished("none"))

    // 11a: AccessibilityService remains enabled after update -> no warning banner
    val enabledChecker =
      FakeAccessibilityChecker(
        AccessibilityServiceDiagnostic(
          declaredServices = listOf(AccessibilityServiceItem(".AutoService", "Auto", isEnabled = true)),
          disabledServices = emptyList(),
          versionUpdatedSinceLastCheck = false,
        ),
      )
    val managerEnabled =
      buildManager(this, updatesDir, repo, FakeDownloader(), defaultInspector(), FakeApkInstaller(), enabledChecker)
    assertFalse(managerEnabled.state.value.accessibilityDiagnostic.hasDisabledServices)

    // 11b: AccessibilityService disabled after update -> banner with manual guidance shown in UI
    val disabledDiag =
      AccessibilityServiceDiagnostic(
        declaredServices = listOf(AccessibilityServiceItem(".AutoService", "Nauta Auto", isEnabled = false)),
        disabledServices = listOf(AccessibilityServiceItem(".AutoService", "Nauta Auto", isEnabled = false)),
        versionUpdatedSinceLastCheck = true,
      )
    val disabledChecker = FakeAccessibilityChecker(disabledDiag)
    val managerDisabled =
      buildManager(this, updatesDir, repo, FakeDownloader(), defaultInspector(), FakeApkInstaller(), disabledChecker)
    assertTrue(managerDisabled.state.value.accessibilityDiagnostic.hasDisabledServices)

    var settingsOpened = false
    composeTestRule.setContent {
      NautaGuardianTheme {
        SettingsScreen(
          uiState = NautaGuardianUiState(updateState = managerDisabled.state.value),
          onTargetSsidDraftChanged = {},
          onSaveTargetSsid = {},
          onUsernameDraftChanged = {},
          onPasswordDraftChanged = {},
          onUnlockCredentialEditing = {},
          onCancelCredentialEditing = {},
          onSaveCredentials = {},
          onDeleteCredentials = {},
          onAutoReconnectChanged = {},
          onCheckIntervalChanged = {},
          onNotificationsEnabledChanged = {},
          onRequestLocationPermission = {},
          onRequestNotificationPermission = {},
          onOpenAccessibilitySettings = { settingsOpened = true },
        )
      }
    }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("accessibility_disabled_banner").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("open_accessibility_settings_button").performScrollTo().performClick()
    assertTrue(settingsOpened)
  }

  @Test
  fun `SettingsScreen renders manual update button and update available state`() {
    val info = createUpdateInfo()
    var checkClicked = false
    var downloadClicked = false

    composeTestRule.setContent {
      NautaGuardianTheme {
        SettingsScreen(
          uiState =
            NautaGuardianUiState(
              updateState =
                com.example.core.update.UpdateUiState(
                  installedVersionName = "2.0.1",
                  installedVersionCode = 6L,
                  repositorySlug = "AtSkyL/Nauta-Guardian",
                  status = UpdateStatus.UpdateAvailable(info),
                ),
            ),
          onTargetSsidDraftChanged = {},
          onSaveTargetSsid = {},
          onUsernameDraftChanged = {},
          onPasswordDraftChanged = {},
          onUnlockCredentialEditing = {},
          onCancelCredentialEditing = {},
          onSaveCredentials = {},
          onDeleteCredentials = {},
          onAutoReconnectChanged = {},
          onCheckIntervalChanged = {},
          onNotificationsEnabledChanged = {},
          onRequestLocationPermission = {},
          onRequestNotificationPermission = {},
          onCheckForUpdates = { checkClicked = true },
          onDownloadUpdate = { downloadClicked = true },
        )
      }
    }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("update_available_card").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("download_update_button").performScrollTo().performClick()
    composeTestRule.onNodeWithTag("check_updates_button").performScrollTo().performClick()

    assertTrue(downloadClicked)
    assertTrue(checkClicked)
  }

  private fun defaultInspector() =
    object : ApkInspector {
      override fun inspectInstalledApp() =
        ApkArchiveMetadata(config.installedPackageName, 6L, "2.0.1", setOf("cert1"))

      override fun inspectApkFile(apkFile: File) =
        ApkArchiveMetadata(config.installedPackageName, 7L, "2.1.0", setOf("cert1"))
    }

  private class FakeReleaseRepository(
    private val result: ReleaseFetchResult,
  ) : GitHubReleaseRepository {
    var fetchCalls = 0

    override suspend fun fetchLatestRelease(config: UpdateConfig): ReleaseFetchResult {
      fetchCalls++
      return result
    }
  }

  private class FakeDownloader(
    private val payload: ByteArray = "fake-apk-payload".encodeToByteArray(),
    private val failWith: String? = null,
    private val suspendGate: CompletableDeferred<Unit>? = null,
  ) : ApkDownloader {
    override suspend fun download(
      updateInfo: UpdateInfo,
      destinationDir: File,
      onProgress: (DownloadProgress) -> Unit,
    ): ApkDownloadResult {
      onProgress(DownloadProgress(0L, payload.size.toLong(), 0))
      if (suspendGate != null) {
        delay(50)
        suspendGate.await()
      }
      if (failWith != null) {
        return ApkDownloadResult.Failed(failWith)
      }
      val file = File(destinationDir, updateInfo.apkName).apply { writeBytes(payload) }
      onProgress(DownloadProgress(payload.size.toLong(), payload.size.toLong(), 100))
      return ApkDownloadResult.Success(file)
    }
  }

  private class FakeApkInstaller(
    var canInstall: Boolean = true,
  ) : ApkInstaller {
    override fun canRequestPackageInstalls(): Boolean = canInstall

    override fun createUnknownSourcesSettingsIntent(): Intent =
      Intent("android.settings.MANAGE_UNKNOWN_APP_SOURCES")

    override fun createInstallIntent(apkFile: File): Intent =
      Intent(Intent.ACTION_VIEW).setType("application/vnd.android.package-archive")
  }

  private class FakeAccessibilityChecker(
    private val diag: AccessibilityServiceDiagnostic = AccessibilityServiceDiagnostic(),
  ) : AccessibilityServiceStatusChecker {
    override fun inspectStatus(): AccessibilityServiceDiagnostic = diag

    override fun createAccessibilitySettingsIntent(): Intent =
      Intent("android.settings.ACCESSIBILITY_SETTINGS")
  }
}
