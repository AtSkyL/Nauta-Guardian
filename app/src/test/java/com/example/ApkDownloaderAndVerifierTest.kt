package com.example

import com.example.core.logging.InMemoryDiagnosticLogger
import com.example.core.update.ApkArchiveMetadata
import com.example.core.update.ApkDigest
import com.example.core.update.ApkDownloadResult
import com.example.core.update.ApkInspector
import com.example.core.update.ApkVerificationResult
import com.example.core.update.KtorApkDownloader
import com.example.core.update.UpdateApkVerifier
import com.example.core.update.UpdateConfig
import com.example.core.update.UpdateInfo
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ApkDownloaderAndVerifierTest {

  @get:Rule
  val tempFolder = TemporaryFolder()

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

  private fun sampleUpdateInfo(bytes: ByteArray, shaOverride: String? = null) =
    UpdateInfo(
      versionCode = 7L,
      versionName = "2.1.0",
      apkName = "app-release.apk",
      sha256 = shaOverride ?: sha256Of(bytes),
      changelog = "Mejoras",
      mandatory = false,
      apkSizeBytes = bytes.size.toLong(),
      apkDownloadUrl = "https://github.com/AtSkyL/Nauta-Guardian/releases/download/v2.1.0/app-release.apk",
      releaseTag = "v2.1.0",
    )

  @Test
  fun `downloads apk into private directory and reports progress`() = runTest {
    val payload = ByteArray(32_768) { (it % 251).toByte() }
    val info = sampleUpdateInfo(payload)
    val updatesDir = tempFolder.newFolder("updates")
    val engine =
      MockEngine {
        respond(
          content = payload,
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentLength, payload.size.toString()),
        )
      }

    val downloader = KtorApkDownloader(engine, InMemoryDiagnosticLogger())
    val progressEvents = mutableListOf<Int?>()
    val result = downloader.download(info, updatesDir) { p -> progressEvents += p.percent }

    assertTrue(result is ApkDownloadResult.Success)
    val file = (result as ApkDownloadResult.Success).apkFile
    assertTrue(file.exists())
    assertEquals(payload.size.toLong(), file.length())
    assertEquals(sha256Of(payload), ApkDigest.sha256Hex(file))
    assertTrue(progressEvents.contains(100))
  }

  @Test
  fun `download HTTP failure deletes partial files and returns error`() = runTest {
    val payload = ByteArray(1024)
    val info = sampleUpdateInfo(payload)
    val updatesDir = tempFolder.newFolder("updates")
    val engine = MockEngine { respond("Server Error", HttpStatusCode.InternalServerError) }

    val downloader = KtorApkDownloader(engine, InMemoryDiagnosticLogger())
    val result = downloader.download(info, updatesDir) {}

    assertTrue(result is ApkDownloadResult.Failed)
    assertEquals(0, updatesDir.listFiles()?.size ?: 0)
  }

  @Test
  fun `verifier deletes apk when SHA-256 does not match`() = runTest {
    val payload = "valid-apk-bytes".encodeToByteArray()
    val info = sampleUpdateInfo(payload, shaOverride = "b".repeat(64))
    val updatesDir = tempFolder.newFolder("updates")
    val apkFile = File(updatesDir, "app-release.apk").apply { writeBytes(payload) }

    val verifier =
      UpdateApkVerifier(
        apkInspector =
          FakeApkInspector(
            installed = ApkArchiveMetadata(config.installedPackageName, 6L, "2.0.1", setOf("cert1")),
            archive = ApkArchiveMetadata(config.installedPackageName, 7L, "2.1.0", setOf("cert1")),
          ),
        logger = InMemoryDiagnosticLogger(),
      )

    val result = verifier.verifyDownloadedApk(apkFile, info, config)
    assertTrue(result is ApkVerificationResult.Failed)
    assertFalse(apkFile.exists())
  }

  @Test
  fun `verifier deletes apk when applicationId or signing cert mismatches`() = runTest {
    val payload = "apk-bytes".encodeToByteArray()
    val info = sampleUpdateInfo(payload)
    val updatesDir = tempFolder.newFolder("updates")

    // Wrong applicationId
    val apkWrongPkg = File(updatesDir, "wrong-pkg.apk").apply { writeBytes(payload) }
    val verifierWrongPkg =
      UpdateApkVerifier(
        apkInspector =
          FakeApkInspector(
            installed = ApkArchiveMetadata(config.installedPackageName, 6L, "2.0.1", setOf("cert1")),
            archive = ApkArchiveMetadata("com.evil.otherapp", 7L, "2.1.0", setOf("cert1")),
          ),
        logger = InMemoryDiagnosticLogger(),
      )
    assertTrue(verifierWrongPkg.verifyDownloadedApk(apkWrongPkg, info, config) is ApkVerificationResult.Failed)
    assertFalse(apkWrongPkg.exists())

    // Wrong signing certificate
    val apkWrongSig = File(updatesDir, "wrong-sig.apk").apply { writeBytes(payload) }
    val verifierWrongSig =
      UpdateApkVerifier(
        apkInspector =
          FakeApkInspector(
            installed = ApkArchiveMetadata(config.installedPackageName, 6L, "2.0.1", setOf("cert1")),
            archive = ApkArchiveMetadata(config.installedPackageName, 7L, "2.1.0", setOf("different_cert")),
          ),
        logger = InMemoryDiagnosticLogger(),
      )
    assertTrue(verifierWrongSig.verifyDownloadedApk(apkWrongSig, info, config) is ApkVerificationResult.Failed)
    assertFalse(apkWrongSig.exists())
  }

  @Test
  fun `verifier deletes apk when versionCode is not higher than installed`() = runTest {
    val payload = "apk-bytes".encodeToByteArray()
    val info = sampleUpdateInfo(payload).copy(versionCode = 6L)
    val updatesDir = tempFolder.newFolder("updates")
    val apkFile = File(updatesDir, "downgrade.apk").apply { writeBytes(payload) }

    val verifier =
      UpdateApkVerifier(
        apkInspector =
          FakeApkInspector(
            installed = ApkArchiveMetadata(config.installedPackageName, 6L, "2.0.1", setOf("cert1")),
            archive = ApkArchiveMetadata(config.installedPackageName, 6L, "2.0.1", setOf("cert1")),
          ),
        logger = InMemoryDiagnosticLogger(),
      )
    assertTrue(verifier.verifyDownloadedApk(apkFile, info, config) is ApkVerificationResult.Failed)
    assertFalse(apkFile.exists())
  }

  @Test
  fun `verifier succeeds when SHA-256, packageName, versionCode, and signature match`() = runTest {
    val payload = "apk-bytes-ok".encodeToByteArray()
    val info = sampleUpdateInfo(payload)
    val updatesDir = tempFolder.newFolder("updates")
    val apkFile = File(updatesDir, "app-release.apk").apply { writeBytes(payload) }

    val verifier =
      UpdateApkVerifier(
        apkInspector =
          FakeApkInspector(
            installed = ApkArchiveMetadata(config.installedPackageName, 6L, "2.0.1", setOf("cert1")),
            archive = ApkArchiveMetadata(config.installedPackageName, 7L, "2.1.0", setOf("cert1")),
          ),
        logger = InMemoryDiagnosticLogger(),
      )
    val result = verifier.verifyDownloadedApk(apkFile, info, config)
    assertTrue(result is ApkVerificationResult.Verified)
    assertTrue(apkFile.exists())
  }

  private class FakeApkInspector(
    private val installed: ApkArchiveMetadata?,
    private val archive: ApkArchiveMetadata?,
  ) : ApkInspector {
    override fun inspectInstalledApp(): ApkArchiveMetadata? = installed

    override fun inspectApkFile(apkFile: File): ApkArchiveMetadata? = archive
  }
}
