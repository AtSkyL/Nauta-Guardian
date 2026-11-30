package com.example

import com.example.core.logging.InMemoryDiagnosticLogger
import com.example.core.update.KtorGitHubReleaseRepository
import com.example.core.update.ReleaseFetchResult
import com.example.core.update.UpdateConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.net.UnknownHostException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GitHubReleaseRepositoryTest {

  private val config =
    UpdateConfig(
      owner = "AtSkyL",
      repo = "Nauta-Guardian",
      installedPackageName = "com.aistudio.nautaguardian.qxmvkt",
      installedVersionCode = 6L,
      installedVersionName = "2.0.1",
    )

  private val validSha = "a".repeat(64)

  @Test
  fun `fetches valid latest release and update json`() = runTest {
    val engine =
      MockEngine { request ->
        when (request.url.encodedPath) {
          "/repos/AtSkyL/Nauta-Guardian/releases/latest" ->
            respond(
              content =
                """
                {
                  "tag_name": "v2.1.0",
                  "draft": false,
                  "prerelease": false,
                  "html_url": "https://github.com/AtSkyL/Nauta-Guardian/releases/tag/v2.1.0",
                  "body": "Release notes fallback",
                  "assets": [
                    {
                      "name": "update.json",
                      "size": 210,
                      "browser_download_url": "https://github.com/AtSkyL/Nauta-Guardian/releases/download/v2.1.0/update.json"
                    },
                    {
                      "name": "app-release.apk",
                      "size": 4567890,
                      "browser_download_url": "https://github.com/AtSkyL/Nauta-Guardian/releases/download/v2.1.0/app-release.apk"
                    }
                  ]
                }
                """.trimIndent(),
              status = HttpStatusCode.OK,
              headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
          "/AtSkyL/Nauta-Guardian/releases/download/v2.1.0/update.json" ->
            respond(
              content =
                """
                {
                  "versionCode": 7,
                  "versionName": "2.1.0",
                  "apkName": "app-release.apk",
                  "sha256": "$validSha",
                  "changelog": "- Soporte de actualizaciones manuales",
                  "mandatory": false
                }
                """.trimIndent(),
              status = HttpStatusCode.OK,
              headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
          else -> respond("Not found", HttpStatusCode.NotFound)
        }
      }

    val repo = KtorGitHubReleaseRepository(engine, InMemoryDiagnosticLogger())
    val result = repo.fetchLatestRelease(config)

    assertTrue(result is ReleaseFetchResult.Success)
    val info = (result as ReleaseFetchResult.Success).updateInfo
    assertEquals(7L, info.versionCode)
    assertEquals("2.1.0", info.versionName)
    assertEquals("app-release.apk", info.apkName)
    assertEquals(validSha, info.sha256)
    assertEquals(4567890L, info.apkSizeBytes)
    assertEquals("- Soporte de actualizaciones manuales", info.changelog)
    assertEquals(
      "https://github.com/AtSkyL/Nauta-Guardian/releases/download/v2.1.0/app-release.apk",
      info.apkDownloadUrl,
    )
  }

  @Test
  fun `returns NetworkError when offline`() = runTest {
    val engine = MockEngine { throw UnknownHostException("api.github.com") }
    val repo = KtorGitHubReleaseRepository(engine, InMemoryDiagnosticLogger())

    val result = repo.fetchLatestRelease(config)
    assertTrue(result is ReleaseFetchResult.NetworkError)
  }

  @Test
  fun `returns HttpError on GitHub rate limit or server error`() = runTest {
    val engine =
      MockEngine {
        respond(
          content = """{"message":"API rate limit exceeded"}""",
          status = HttpStatusCode.Forbidden,
        )
      }
    val repo = KtorGitHubReleaseRepository(engine, InMemoryDiagnosticLogger())

    val result = repo.fetchLatestRelease(config)
    assertTrue(result is ReleaseFetchResult.HttpError)
    assertEquals(403, (result as ReleaseFetchResult.HttpError).statusCode)
  }

  @Test
  fun `rejects invalid sha256 or path traversal apkName in update json`() = runTest {
    val engine =
      MockEngine { request ->
        when (request.url.encodedPath) {
          "/repos/AtSkyL/Nauta-Guardian/releases/latest" ->
            respond(
              content =
                """
                {
                  "tag_name": "v2.1.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "name": "update.json",
                      "size": 100,
                      "browser_download_url": "https://github.com/AtSkyL/Nauta-Guardian/releases/download/v2.1.0/update.json"
                    },
                    {
                      "name": "app-release.apk",
                      "size": 1000,
                      "browser_download_url": "https://github.com/AtSkyL/Nauta-Guardian/releases/download/v2.1.0/app-release.apk"
                    }
                  ]
                }
                """.trimIndent(),
              status = HttpStatusCode.OK,
            )
          else ->
            respond(
              content =
                """
                {
                  "versionCode": 7,
                  "versionName": "2.1.0",
                  "apkName": "../evil.apk",
                  "sha256": "not-a-sha",
                  "changelog": "x",
                  "mandatory": false
                }
                """.trimIndent(),
              status = HttpStatusCode.OK,
            )
        }
      }

    val repo = KtorGitHubReleaseRepository(engine, InMemoryDiagnosticLogger())
    val result = repo.fetchLatestRelease(config)
    assertTrue(result is ReleaseFetchResult.InvalidMetadata)
  }

  @Test
  fun `rejects non-HTTPS download URL from release asset`() = runTest {
    val engine =
      MockEngine { request ->
        when (request.url.encodedPath) {
          "/repos/AtSkyL/Nauta-Guardian/releases/latest" ->
            respond(
              content =
                """
                {
                  "tag_name": "v2.1.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "name": "update.json",
                      "size": 100,
                      "browser_download_url": "https://github.com/AtSkyL/Nauta-Guardian/releases/download/v2.1.0/update.json"
                    },
                    {
                      "name": "app-release.apk",
                      "size": 1000,
                      "browser_download_url": "http://insecure.example.com/app-release.apk"
                    }
                  ]
                }
                """.trimIndent(),
              status = HttpStatusCode.OK,
            )
          else ->
            respond(
              content =
                """
                {
                  "versionCode": 7,
                  "versionName": "2.1.0",
                  "apkName": "app-release.apk",
                  "sha256": "$validSha",
                  "changelog": "x",
                  "mandatory": false
                }
                """.trimIndent(),
              status = HttpStatusCode.OK,
            )
        }
      }

    val repo = KtorGitHubReleaseRepository(engine, InMemoryDiagnosticLogger())
    val result = repo.fetchLatestRelease(config)
    assertTrue(result is ReleaseFetchResult.InvalidMetadata)
  }
}
