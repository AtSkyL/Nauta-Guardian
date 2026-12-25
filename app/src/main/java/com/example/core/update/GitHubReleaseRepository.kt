package com.example.core.update

import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

interface GitHubReleaseRepository {
  suspend fun fetchLatestRelease(config: UpdateConfig): ReleaseFetchResult

  fun close() {}
}

class KtorGitHubReleaseRepository(
  engine: HttpClientEngine,
  private val logger: DiagnosticLogger,
  private val apiBaseUrl: String = GITHUB_API_BASE_URL,
) : GitHubReleaseRepository {

  private val httpClient =
    HttpClient(engine) {
      followRedirects = true
      expectSuccess = false
      install(HttpTimeout) {
        connectTimeoutMillis = 10_000L
        requestTimeoutMillis = 15_000L
        socketTimeoutMillis = 15_000L
      }
    }

  override suspend fun fetchLatestRelease(config: UpdateConfig): ReleaseFetchResult {
    val endpoint = "${apiBaseUrl.trimEnd('/')}/repos/${config.owner}/${config.repo}/releases/latest"
    if (!isValidHttpsUrl(endpoint)) {
      return ReleaseFetchResult.InvalidMetadata("URL de repositorio GitHub no válida o no segura.")
    }

    logger.log(
      TAG,
      LogSeverity.INFO,
      "Consultando última release en GitHub (${config.repositorySlug})…",
    )

    return try {
      val releaseResp =
        httpClient.get(endpoint) {
          header(HttpHeaders.Accept, "application/vnd.github+json")
          header("X-GitHub-Api-Version", "2022-11-28")
          header(HttpHeaders.UserAgent, "NautaGuardian-Android/${config.installedVersionName}")
        }

      val status = releaseResp.status.value
      val bodyText = runCatching { releaseResp.bodyAsText() }.getOrDefault("")
      when (status) {
        200 -> parseReleaseAndFetchUpdateJson(bodyText, config)
        404 -> {
          logger.log(TAG, LogSeverity.INFO, "No hay releases publicadas aún en ${config.repositorySlug}.")
          ReleaseFetchResult.NoReleasePublished(
            "No hay versiones publicadas todavía en el repositorio.",
          )
        }
        403,
        429, -> {
          logger.log(TAG, LogSeverity.WARNING, "Límite de consultas de GitHub API alcanzado (HTTP $status).")
          ReleaseFetchResult.HttpError(
            statusCode = status,
            message = "GitHub rechazó temporalmente la consulta (HTTP $status, límite de peticiones). Inténtalo más tarde.",
          )
        }
        else -> {
          logger.log(TAG, LogSeverity.ERROR, "Error HTTP $status al consultar GitHub Releases.")
          ReleaseFetchResult.HttpError(
            statusCode = status,
            message = "GitHub devolvió un error inesperado (HTTP $status).",
          )
        }
      }
    } catch (ce: CancellationException) {
      throw ce
    } catch (_: UnknownHostException) {
      logger.log(TAG, LogSeverity.WARNING, "Sin conexión o DNS inaccesible al consultar GitHub.")
      ReleaseFetchResult.NetworkError(
        "No hay conexión a Internet o no se pudo resolver GitHub.",
      )
    } catch (_: SocketTimeoutException) {
      logger.log(TAG, LogSeverity.WARNING, "Tiempo de espera agotado al consultar GitHub.")
      ReleaseFetchResult.NetworkError(
        "Tiempo de espera agotado al conectar con GitHub.",
      )
    } catch (e: SSLException) {
      val detail = formatThrowable(e)
      logger.log(TAG, LogSeverity.ERROR, "Error TLS al conectar con GitHub: $detail")
      ReleaseFetchResult.NetworkError(
        "No se pudo verificar la conexión segura TLS con GitHub ($detail).",
      )
    } catch (e: IOException) {
      val detail = formatThrowable(e)
      logger.log(TAG, LogSeverity.WARNING, "Error de red al consultar GitHub: $detail")
      ReleaseFetchResult.NetworkError(
        "No se pudo conectar con GitHub ($detail). Comprueba tu conexión a Internet.",
      )
    } catch (e: Exception) {
      val detail = formatThrowable(e)
      logger.log(TAG, LogSeverity.ERROR, "Fallo inesperado consultando GitHub: $detail")
      ReleaseFetchResult.InvalidMetadata(
        "No se pudo procesar la respuesta de GitHub ($detail).",
      )
    }
  }

  private suspend fun parseReleaseAndFetchUpdateJson(
    releaseJsonText: String,
    config: UpdateConfig,
  ): ReleaseFetchResult {
    val releaseObj =
      runCatching { JSONObject(releaseJsonText) }.getOrElse { err ->
        val detail = formatThrowable(err)
        logger.log(TAG, LogSeverity.ERROR, "Respuesta de GitHub Release no es JSON válido: $detail")
        return ReleaseFetchResult.InvalidMetadata("La respuesta de GitHub Release no es un JSON válido ($detail).")
      }

    if (releaseObj.optBoolean("draft", false) || releaseObj.optBoolean("prerelease", false)) {
      logger.log(
        TAG,
        LogSeverity.INFO,
        "Última release marcada como draft/prerelease; sin release estable publicada.",
      )
      return ReleaseFetchResult.NoReleasePublished("No hay ninguna release estable publicada.")
    }

    val releaseTag = releaseObj.optString("tag_name", "").trim()
    val releaseHtmlUrl = releaseObj.optString("html_url", "").trim().takeIf { isValidHttpsUrl(it) }
    val releaseBody = releaseObj.optString("body", "").trim()
    val assets = releaseObj.optJSONArray("assets") ?: JSONArray()
    val assetNames =
      (0 until assets.length()).mapNotNull { idx ->
        assets.optJSONObject(idx)?.optString("name", "")?.trim()?.takeIf { it.isNotEmpty() }
      }

    val updateAsset = findAssetByName(assets, UPDATE_METADATA_ASSET_NAME)
    if (updateAsset == null) {
      val msg =
        "La release '$releaseTag' no incluye el archivo $UPDATE_METADATA_ASSET_NAME (assets=[${assetNames.joinToString()}])."
      logger.log(TAG, LogSeverity.ERROR, msg)
      return ReleaseFetchResult.InvalidMetadata(msg)
    }

    val metadataUrl = updateAsset.downloadUrl
    if (!isValidHttpsUrl(metadataUrl)) {
      val msg = "La URL de $UPDATE_METADATA_ASSET_NAME no usa HTTPS válido."
      logger.log(TAG, LogSeverity.ERROR, msg)
      return ReleaseFetchResult.InvalidMetadata(msg)
    }

    logger.log(TAG, LogSeverity.INFO, "Descargando $UPDATE_METADATA_ASSET_NAME de la release '$releaseTag'…")
    val metadataResp =
      httpClient.get(metadataUrl) {
        header(HttpHeaders.Accept, "application/json")
        header(HttpHeaders.UserAgent, "NautaGuardian-Android/${config.installedVersionName}")
      }

    if (metadataResp.status.value != 200) {
      val msg = "No se pudo descargar $UPDATE_METADATA_ASSET_NAME (HTTP ${metadataResp.status.value})."
      logger.log(TAG, LogSeverity.ERROR, msg)
      return ReleaseFetchResult.HttpError(
        statusCode = metadataResp.status.value,
        message = msg,
      )
    }

    val metadataText = runCatching { metadataResp.bodyAsText() }.getOrDefault("")
    val metaObj =
      runCatching { JSONObject(metadataText) }.getOrElse { err ->
        val detail = formatThrowable(err)
        logger.log(TAG, LogSeverity.ERROR, "$UPDATE_METADATA_ASSET_NAME no contiene JSON válido: $detail")
        return ReleaseFetchResult.InvalidMetadata("El archivo $UPDATE_METADATA_ASSET_NAME no contiene JSON válido ($detail).")
      }

    val versionCode = metaObj.optLong("versionCode", -1L)
    val versionName = metaObj.optString("versionName", "").trim()
    val apkName = metaObj.optString("apkName", "").trim()
    val sha256 = metaObj.optString("sha256", "").trim().lowercase()
    val changelog = metaObj.optString("changelog", "").trim().ifBlank { releaseBody }
    val mandatory = metaObj.optBoolean("mandatory", false)

    if (versionCode <= 0L || versionName.isBlank()) {
      val msg =
        "Metadatos de actualización incompletos (versionCode=$versionCode, versionName='$versionName')."
      logger.log(TAG, LogSeverity.ERROR, msg)
      return ReleaseFetchResult.InvalidMetadata(msg)
    }

    if (!isSafeApkFileName(apkName)) {
      val msg = "Nombre de archivo APK inválido en $UPDATE_METADATA_ASSET_NAME: '$apkName'."
      logger.log(TAG, LogSeverity.ERROR, msg)
      return ReleaseFetchResult.InvalidMetadata(msg)
    }

    if (!SHA256_REGEX.matches(sha256)) {
      val msg = "El hash SHA-256 publicado en $UPDATE_METADATA_ASSET_NAME no tiene un formato válido."
      logger.log(TAG, LogSeverity.ERROR, msg)
      return ReleaseFetchResult.InvalidMetadata(msg)
    }

    val apkAsset = findAssetByName(assets, apkName)
    if (apkAsset == null) {
      val msg =
        "La release '$releaseTag' no adjunta el archivo '$apkName' (assets=[${assetNames.joinToString()}])."
      logger.log(TAG, LogSeverity.ERROR, msg)
      return ReleaseFetchResult.InvalidMetadata(msg)
    }

    if (!isValidHttpsUrl(apkAsset.downloadUrl)) {
      val msg = "La URL de descarga del APK no usa HTTPS válido."
      logger.log(TAG, LogSeverity.ERROR, msg)
      return ReleaseFetchResult.InvalidMetadata(msg)
    }

    val info =
      UpdateInfo(
        versionCode = versionCode,
        versionName = versionName,
        apkName = apkName,
        sha256 = sha256,
        changelog = changelog.ifBlank { "Mejoras generales y correcciones." },
        mandatory = mandatory,
        apkSizeBytes = apkAsset.sizeBytes?.takeIf { it > 0L },
        apkDownloadUrl = apkAsset.downloadUrl,
        releaseTag = releaseTag,
        releaseHtmlUrl = releaseHtmlUrl,
      )

    logger.log(
      TAG,
      LogSeverity.SUCCESS,
      "Release '$releaseTag' consultada: versionCode=${info.versionCode}, versionName=${info.versionName}, size=${info.apkSizeBytes ?: -1}.",
    )
    return ReleaseFetchResult.Success(info)
  }

  private fun formatThrowable(t: Throwable): String {
    val msg = t.message?.replace('\n', ' ')?.trim()?.take(140)
    return if (msg.isNullOrBlank()) t.javaClass.simpleName else "${t.javaClass.simpleName}: $msg"
  }

  private data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long?,
  )

  private fun findAssetByName(assets: JSONArray, targetName: String): ReleaseAsset? {
    for (i in 0 until assets.length()) {
      val obj = assets.optJSONObject(i) ?: continue
      val name = obj.optString("name", "").trim()
      if (name == targetName) {
        val url = obj.optString("browser_download_url", "").trim()
        val size = if (obj.has("size")) obj.optLong("size", -1L).takeIf { it >= 0L } else null
        return ReleaseAsset(name = name, downloadUrl = url, sizeBytes = size)
      }
    }
    return null
  }

  override fun close() {
    httpClient.close()
  }

  companion object {
    private const val TAG = "GitHubReleaseRepo"
    const val GITHUB_API_BASE_URL = "https://api.github.com"
    const val UPDATE_METADATA_ASSET_NAME = "update.json"
    private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
    private val SAFE_APK_NAME_REGEX = Regex("^[A-Za-z0-9._-]+\\.apk$")

    fun isSafeApkFileName(name: String): Boolean {
      if (!SAFE_APK_NAME_REGEX.matches(name)) return false
      if (name.contains("..")) return false
      return true
    }

    fun isValidHttpsUrl(rawUrl: String?): Boolean {
      if (rawUrl.isNullOrBlank()) return false
      val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
      val scheme = uri.scheme?.lowercase() ?: return false
      val host = uri.host?.lowercase() ?: return false
      return scheme == "https" && host.isNotBlank()
    }
  }
}
