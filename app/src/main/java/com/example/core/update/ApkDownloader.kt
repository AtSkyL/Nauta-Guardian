package com.example.core.update

import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.utils.io.readAvailable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

sealed class ApkDownloadResult {
  data class Success(
    val apkFile: File,
  ) : ApkDownloadResult()

  data class Failed(
    val reason: String,
  ) : ApkDownloadResult()
}

interface ApkDownloader {
  suspend fun download(
    updateInfo: UpdateInfo,
    destinationDir: File,
    onProgress: (DownloadProgress) -> Unit,
  ): ApkDownloadResult

  fun close() {}
}

class KtorApkDownloader(
  engine: HttpClientEngine,
  private val logger: DiagnosticLogger,
) : ApkDownloader {

  private val httpClient =
    HttpClient(engine) {
      followRedirects = true
      expectSuccess = false
      install(HttpTimeout) {
        connectTimeoutMillis = 15_000L
        requestTimeoutMillis = 180_000L
        socketTimeoutMillis = 30_000L
      }
    }

  override suspend fun download(
    updateInfo: UpdateInfo,
    destinationDir: File,
    onProgress: (DownloadProgress) -> Unit,
  ): ApkDownloadResult =
    withContext(Dispatchers.IO) {
      if (!KtorGitHubReleaseRepository.isValidHttpsUrl(updateInfo.apkDownloadUrl)) {
        val msg = "La URL de descarga del APK no es HTTPS válida."
        logger.log(TAG, LogSeverity.ERROR, msg)
        return@withContext ApkDownloadResult.Failed(msg)
      }
      if (!KtorGitHubReleaseRepository.isSafeApkFileName(updateInfo.apkName)) {
        val msg = "Nombre de APK inválido: '${updateInfo.apkName}'."
        logger.log(TAG, LogSeverity.ERROR, msg)
        return@withContext ApkDownloadResult.Failed(msg)
      }

      if (!destinationDir.exists() && !destinationDir.mkdirs()) {
        val msg = "No se pudo preparar el directorio privado para la descarga."
        logger.log(TAG, LogSeverity.ERROR, msg)
        return@withContext ApkDownloadResult.Failed(msg)
      }

      // Clean up stale update APKs or partial downloads before starting a new download.
      cleanupDirectory(destinationDir)

      val baseCanonical = destinationDir.canonicalFile
      val finalFile = File(baseCanonical, updateInfo.apkName).canonicalFile
      val partialFile = File(baseCanonical, "${updateInfo.apkName}.part").canonicalFile
      val boundaryPrefix = baseCanonical.path + File.separator
      if (!finalFile.path.startsWith(boundaryPrefix) || !partialFile.path.startsWith(boundaryPrefix)) {
        val msg = "Ruta de descarga fuera del almacenamiento privado."
        logger.log(TAG, LogSeverity.ERROR, msg)
        return@withContext ApkDownloadResult.Failed(msg)
      }

      logger.log(
        TAG,
        LogSeverity.INFO,
        "Iniciando descarga privada de ${updateInfo.apkName} (v${updateInfo.versionName}, esperado=${updateInfo.apkSizeBytes ?: -1} bytes)…",
      )

      try {
        httpClient.prepareGet(updateInfo.apkDownloadUrl) {
          header(HttpHeaders.UserAgent, "NautaGuardian-Android")
        }.execute { response ->
          val status = response.status.value
          if (status != 200) {
            logger.log(TAG, LogSeverity.ERROR, "Error HTTP $status al descargar APK.")
            return@execute ApkDownloadResult.Failed(
              "No se pudo descargar el APK desde GitHub (HTTP $status).",
            )
          }

          val finalUrl = response.call.request.url.toString()
          if (!KtorGitHubReleaseRepository.isValidHttpsUrl(finalUrl)) {
            val msg = "La redirección de descarga no usó HTTPS seguro."
            logger.log(TAG, LogSeverity.ERROR, msg)
            return@execute ApkDownloadResult.Failed(msg)
          }

          val contentLength = response.contentLength()?.takeIf { it > 0L }
          val expectedTotal = contentLength ?: updateInfo.apkSizeBytes?.takeIf { it > 0L }
          logger.log(
            TAG,
            LogSeverity.INFO,
            "Descarga HTTP 200 iniciada (contentLength=${contentLength ?: -1}, esperado=${updateInfo.apkSizeBytes ?: -1}).",
          )

          val channel = response.bodyAsChannel()
          val buffer = ByteArray(DEFAULT_CHUNK_SIZE)
          var totalRead = 0L
          var lastReportedPercent = -1

          onProgress(DownloadProgress(bytesDownloaded = 0L, totalBytes = expectedTotal, percent = 0))

          FileOutputStream(partialFile).use { output ->
            while (!channel.isClosedForRead) {
              currentCoroutineContext().ensureActive()
              val read = channel.readAvailable(buffer, 0, buffer.size)
              if (read < 0) break
              if (read > 0) {
                output.write(buffer, 0, read)
                totalRead += read
                val pct =
                  expectedTotal?.let { total ->
                    ((totalRead * 100L) / total).toInt().coerceIn(0, 100)
                  }
                if (pct == null || pct != lastReportedPercent) {
                  lastReportedPercent = pct ?: -1
                  onProgress(
                    DownloadProgress(
                      bytesDownloaded = totalRead,
                      totalBytes = expectedTotal,
                      percent = pct,
                    ),
                  )
                }
              }
            }
            output.flush()
          }

          if (totalRead <= 0L) {
            partialFile.delete()
            val msg = "El archivo descargado está vacío."
            logger.log(TAG, LogSeverity.ERROR, msg)
            return@execute ApkDownloadResult.Failed(msg)
          }

          if (contentLength != null && totalRead != contentLength) {
            partialFile.delete()
            val msg = "Descarga incompleta ($totalRead de $contentLength bytes)."
            logger.log(TAG, LogSeverity.ERROR, msg)
            return@execute ApkDownloadResult.Failed(msg)
          }

          if (updateInfo.apkSizeBytes != null && updateInfo.apkSizeBytes > 0L && totalRead != updateInfo.apkSizeBytes) {
            partialFile.delete()
            val msg =
              "El tamaño descargado ($totalRead bytes) no coincide con el esperado (${updateInfo.apkSizeBytes} bytes)."
            logger.log(TAG, LogSeverity.ERROR, msg)
            return@execute ApkDownloadResult.Failed(msg)
          }

          if (finalFile.exists()) {
            finalFile.delete()
          }
          if (!partialFile.renameTo(finalFile)) {
            partialFile.delete()
            val msg = "No se pudo finalizar el guardado del APK descargado."
            logger.log(TAG, LogSeverity.ERROR, msg)
            return@execute ApkDownloadResult.Failed(msg)
          }

          onProgress(
            DownloadProgress(
              bytesDownloaded = totalRead,
              totalBytes = expectedTotal ?: totalRead,
              percent = 100,
            ),
          )
          logger.log(TAG, LogSeverity.SUCCESS, "APK descargado ($totalRead bytes). Listo para verificar.")
          ApkDownloadResult.Success(finalFile)
        }
      } catch (ce: CancellationException) {
        partialFile.delete()
        finalFile.delete()
        logger.log(TAG, LogSeverity.INFO, "Descarga cancelada por el usuario; archivo temporal eliminado.")
        throw ce
      } catch (e: UnknownHostException) {
        partialFile.delete()
        val detail = formatThrowable(e)
        logger.log(TAG, LogSeverity.ERROR, "Sin conexión durante la descarga: $detail")
        ApkDownloadResult.Failed("Se perdió la conexión a Internet durante la descarga ($detail).")
      } catch (e: SocketTimeoutException) {
        partialFile.delete()
        val detail = formatThrowable(e)
        logger.log(TAG, LogSeverity.ERROR, "Timeout durante la descarga: $detail")
        ApkDownloadResult.Failed("Tiempo de espera agotado durante la descarga del APK ($detail).")
      } catch (e: SSLException) {
        partialFile.delete()
        val detail = formatThrowable(e)
        logger.log(TAG, LogSeverity.ERROR, "Error TLS durante la descarga: $detail")
        ApkDownloadResult.Failed("Error TLS al descargar el APK desde GitHub ($detail).")
      } catch (e: IOException) {
        partialFile.delete()
        val detail = formatThrowable(e)
        logger.log(TAG, LogSeverity.ERROR, "Error de E/S durante la descarga: $detail")
        ApkDownloadResult.Failed("Error de red o almacenamiento al descargar el APK ($detail).")
      } catch (e: Exception) {
        partialFile.delete()
        val detail = formatThrowable(e)
        logger.log(TAG, LogSeverity.ERROR, "Error inesperado en descarga: $detail")
        ApkDownloadResult.Failed("No se pudo completar la descarga del APK ($detail).")
      }
    }

  private fun formatThrowable(t: Throwable): String {
    val msg = t.message?.replace('\n', ' ')?.trim()?.take(140)
    return if (msg.isNullOrBlank()) t.javaClass.simpleName else "${t.javaClass.simpleName}: $msg"
  }

  private fun cleanupDirectory(dir: File) {
    dir.listFiles()?.forEach { file ->
      if (file.isFile && (file.name.endsWith(".apk") || file.name.endsWith(".part"))) {
        file.delete()
      }
    }
  }

  override fun close() {
    httpClient.close()
  }

  companion object {
    private const val TAG = "ApkDownloader"
    private const val DEFAULT_CHUNK_SIZE = 16 * 1024
  }
}
