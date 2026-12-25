package com.example.core.update

import android.content.Intent
import com.example.android.update.AccessibilityServiceStatusChecker
import com.example.android.update.ApkInstaller
import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.LogSeverity
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Coordina el flujo manual de actualización desde GitHub Releases.
 * Nunca ejecuta comprobaciones, descargas ni instalaciones automáticas al iniciar o en segundo plano.
 */
class UpdateManager(
  private val config: UpdateConfig,
  private val updatesDir: File,
  private val releaseRepository: GitHubReleaseRepository,
  private val apkDownloader: ApkDownloader,
  private val apkVerifier: ApkVerifier,
  private val apkInstaller: ApkInstaller,
  private val accessibilityChecker: AccessibilityServiceStatusChecker,
  private val logger: DiagnosticLogger,
  private val scope: CoroutineScope,
) {
  private val _state =
    MutableStateFlow(
      UpdateUiState(
        installedVersionName = config.installedVersionName,
        installedVersionCode = config.installedVersionCode,
        repositorySlug = config.repositorySlug,
        status = UpdateStatus.Idle,
        accessibilityDiagnostic = accessibilityChecker.inspectStatus(),
      ),
    )
  val state: StateFlow<UpdateUiState> = _state.asStateFlow()

  private var checkJob: Job? = null
  private var downloadJob: Job? = null

  fun refreshLocalStatus() {
    val accessibilityDiag = accessibilityChecker.inspectStatus()
    _state.update { current ->
      val updatedStatus =
        when (val st = current.status) {
          is UpdateStatus.PermissionRequired -> {
            val file = File(st.verifiedApkPath)
            if (!file.exists()) {
              UpdateStatus.UpdateAvailable(st.info)
            } else if (apkInstaller.canRequestPackageInstalls()) {
              UpdateStatus.ReadyToInstall(st.info, st.verifiedApkPath)
            } else {
              st
            }
          }
          else -> st
        }
      current.copy(
        status = updatedStatus,
        accessibilityDiagnostic = accessibilityDiag,
      )
    }
  }

  fun checkForUpdates() {
    if (checkJob?.isActive == true || downloadJob?.isActive == true) {
      return
    }
    val currentStatus = _state.value.status
    if (currentStatus is UpdateStatus.Checking ||
      currentStatus is UpdateStatus.Downloading ||
      currentStatus is UpdateStatus.Verifying
    ) {
      return
    }

    logger.log(
      TAG,
      LogSeverity.INFO,
      "Comprobando actualizaciones manualmente (instalada=v${config.installedVersionName}/${config.installedVersionCode}, repo=${config.repositorySlug}).",
    )
    _state.update { it.copy(status = UpdateStatus.Checking) }
    checkJob =
      scope.launch {
        try {
          when (val res = releaseRepository.fetchLatestRelease(config)) {
            is ReleaseFetchResult.Success -> {
              val remote = res.updateInfo
              if (remote.versionCode > config.installedVersionCode) {
                logger.log(
                  TAG,
                  LogSeverity.INFO,
                  "Nueva versión disponible: v${remote.versionName} (code=${remote.versionCode}).",
                )
                _state.update { it.copy(status = UpdateStatus.UpdateAvailable(remote)) }
              } else {
                logger.log(
                  TAG,
                  LogSeverity.INFO,
                  "La aplicación ya está actualizada (instalada=${config.installedVersionCode}, remota=${remote.versionCode}).",
                )
                _state.update {
                  it.copy(
                    status =
                      UpdateStatus.UpToDate(
                        installedVersionName = config.installedVersionName,
                        installedVersionCode = config.installedVersionCode,
                        latestVersionName = remote.versionName,
                      ),
                  )
                }
              }
            }
            is ReleaseFetchResult.NoReleasePublished -> {
              logger.log(TAG, LogSeverity.INFO, "Sin release publicada: ${res.message}")
              _state.update {
                it.copy(
                  status =
                    UpdateStatus.UpToDate(
                      installedVersionName = config.installedVersionName,
                      installedVersionCode = config.installedVersionCode,
                      latestVersionName = null,
                    ),
                )
              }
            }
            is ReleaseFetchResult.NetworkError -> {
              logger.log(TAG, LogSeverity.ERROR, "Error de red comprobando actualización: ${res.message}")
              _state.update { it.copy(status = UpdateStatus.Error(message = res.message)) }
            }
            is ReleaseFetchResult.HttpError -> {
              logger.log(
                TAG,
                LogSeverity.ERROR,
                "Error HTTP comprobando actualización (status=${res.statusCode}): ${res.message}",
              )
              _state.update { it.copy(status = UpdateStatus.Error(message = res.message)) }
            }
            is ReleaseFetchResult.InvalidMetadata -> {
              logger.log(TAG, LogSeverity.ERROR, "Metadatos inválidos en actualización: ${res.message}")
              _state.update { it.copy(status = UpdateStatus.Error(message = res.message)) }
            }
          }
        } catch (ce: CancellationException) {
          throw ce
        } catch (e: Exception) {
          val detail = "${e.javaClass.simpleName}${e.message?.let { ": $it" }.orEmpty()}"
          logger.log(TAG, LogSeverity.ERROR, "Excepción inesperada comprobando actualización: $detail")
          _state.update {
            it.copy(
              status =
                UpdateStatus.Error(
                  message = "Error inesperado al comprobar actualizaciones ($detail).",
                ),
            )
          }
        }
      }
  }

  fun downloadAndVerifyUpdate() {
    if (downloadJob?.isActive == true || checkJob?.isActive == true) {
      return
    }
    val info =
      when (val st = _state.value.status) {
        is UpdateStatus.UpdateAvailable -> st.info
        is UpdateStatus.Error -> st.retryableInfo
        is UpdateStatus.InstallCancelled -> {
          val existing = File(st.verifiedApkPath)
          if (existing.exists()) {
            _state.update { it.copy(status = UpdateStatus.ReadyToInstall(st.info, st.verifiedApkPath)) }
            return
          }
          st.info
        }
        else -> null
      } ?: return

    logger.log(
      TAG,
      LogSeverity.INFO,
      "Iniciando flujo de descarga y verificación para v${info.versionName} (code=${info.versionCode}).",
    )
    _state.update {
      it.copy(
        status =
          UpdateStatus.Downloading(
            info = info,
            progress = DownloadProgress(bytesDownloaded = 0L, totalBytes = info.apkSizeBytes, percent = 0),
          ),
      )
    }

    downloadJob =
      scope.launch {
        try {
          when (
            val downloadResult =
              apkDownloader.download(
                updateInfo = info,
                destinationDir = updatesDir,
                onProgress = { progress ->
                  _state.update { current ->
                    if (current.status is UpdateStatus.Downloading) {
                      current.copy(status = UpdateStatus.Downloading(info, progress))
                    } else {
                      current
                    }
                  }
                },
              )
          ) {
            is ApkDownloadResult.Failed -> {
              logger.log(
                TAG,
                LogSeverity.ERROR,
                "Descarga de v${info.versionName} fallida: ${downloadResult.reason}",
              )
              _state.update {
                it.copy(
                  status = UpdateStatus.Error(message = downloadResult.reason, retryableInfo = info),
                )
              }
            }
            is ApkDownloadResult.Success -> {
              logger.log(
                TAG,
                LogSeverity.INFO,
                "Descarga completada; iniciando verificación SHA-256 y firma de ${downloadResult.apkFile.name}.",
              )
              _state.update { it.copy(status = UpdateStatus.Verifying(info)) }
              when (
                val verification =
                  apkVerifier.verifyDownloadedApk(
                    apkFile = downloadResult.apkFile,
                    updateInfo = info,
                    config = config,
                  )
              ) {
                is ApkVerificationResult.Failed -> {
                  logger.log(
                    TAG,
                    LogSeverity.ERROR,
                    "Verificación de v${info.versionName} rechazada: ${verification.reason}",
                  )
                  _state.update {
                    it.copy(
                      status =
                        UpdateStatus.Error(
                          message = verification.reason,
                          retryableInfo = info,
                        ),
                    )
                  }
                }
                is ApkVerificationResult.Verified -> {
                  val path = verification.apkFile.absolutePath
                  val canInstall = apkInstaller.canRequestPackageInstalls()
                  val nextStatus =
                    if (canInstall) {
                      logger.log(
                        TAG,
                        LogSeverity.SUCCESS,
                        "Actualización v${info.versionName} lista para instalar.",
                      )
                      UpdateStatus.ReadyToInstall(info, path)
                    } else {
                      logger.log(
                        TAG,
                        LogSeverity.WARNING,
                        "Actualización v${info.versionName} verificada; falta permiso 'Instalar apps desconocidas'.",
                      )
                      UpdateStatus.PermissionRequired(info, path)
                    }
                  _state.update { it.copy(status = nextStatus) }
                }
              }
            }
          }
        } catch (ce: CancellationException) {
          _state.update { it.copy(status = UpdateStatus.UpdateAvailable(info)) }
          throw ce
        } catch (e: Exception) {
          val detail = "${e.javaClass.simpleName}${e.message?.let { ": $it" }.orEmpty()}"
          logger.log(TAG, LogSeverity.ERROR, "Excepción inesperada descargando/verificando APK: $detail")
          _state.update {
            it.copy(
              status =
                UpdateStatus.Error(
                  message = "Error inesperado al descargar o verificar la actualización ($detail).",
                  retryableInfo = info,
                ),
            )
          }
        }
      }
  }

  fun cancelDownload() {
    val active = downloadJob ?: return
    if (active.isActive) {
      active.cancel()
      downloadJob = null
      logger.log(TAG, LogSeverity.INFO, "Descarga de actualización cancelada por el usuario.")
    }
  }

  fun requestInstall(onLaunchInstallIntent: (Intent) -> Unit) {
    val (info, apkPath) =
      when (val st = _state.value.status) {
        is UpdateStatus.ReadyToInstall -> st.info to st.verifiedApkPath
        is UpdateStatus.InstallCancelled -> st.info to st.verifiedApkPath
        is UpdateStatus.PermissionRequired -> st.info to st.verifiedApkPath
        else -> return
      }

    val apkFile = File(apkPath)
    if (!apkFile.exists()) {
      val msg = "El archivo APK verificado ya no está disponible. Descárgalo nuevamente."
      logger.log(TAG, LogSeverity.ERROR, msg)
      _state.update {
        it.copy(
          status = UpdateStatus.Error(message = msg, retryableInfo = info),
        )
      }
      return
    }

    if (!apkInstaller.canRequestPackageInstalls()) {
      logger.log(
        TAG,
        LogSeverity.WARNING,
        "Android no permite instalar desde esta fuente; se requiere permiso del usuario.",
      )
      _state.update {
        it.copy(status = UpdateStatus.PermissionRequired(info, apkPath))
      }
      return
    }

    val installIntent = apkInstaller.createInstallIntent(apkFile)
    if (installIntent == null) {
      val msg = "No se pudo preparar el instalador del sistema para el APK."
      logger.log(TAG, LogSeverity.ERROR, msg)
      _state.update {
        it.copy(
          status = UpdateStatus.Error(message = msg, retryableInfo = info),
        )
      }
      return
    }

    logger.log(
      TAG,
      LogSeverity.INFO,
      "Lanzando instalador oficial de Android para v${info.versionName} (${apkFile.name}).",
    )
    _state.update { it.copy(status = UpdateStatus.ReadyToInstall(info, apkPath)) }
    onLaunchInstallIntent(installIntent)
  }

  fun createUnknownSourcesSettingsIntent(): Intent =
    apkInstaller.createUnknownSourcesSettingsIntent()

  fun createAccessibilitySettingsIntent(): Intent =
    accessibilityChecker.createAccessibilitySettingsIntent()

  fun onUnknownSourcesSettingsReturned() {
    val allowed = apkInstaller.canRequestPackageInstalls()
    logger.log(
      TAG,
      if (allowed) LogSeverity.SUCCESS else LogSeverity.WARNING,
      if (allowed) "Regreso de ajustes: permiso para instalar desde esta fuente concedido."
      else "Regreso de ajustes: permiso para instalar desde esta fuente aún no concedido.",
    )
    refreshLocalStatus()
  }

  fun onInstallFlowReturned() {
    _state.update { current ->
      when (val st = current.status) {
        is UpdateStatus.ReadyToInstall -> {
          logger.log(
            TAG,
            LogSeverity.INFO,
            "La pantalla de instalación finalizó sin completar el reemplazo (posible cancelación del usuario).",
          )
          current.copy(status = UpdateStatus.InstallCancelled(st.info, st.verifiedApkPath))
        }
        else -> current
      }
    }
  }

  fun onInstallLaunchFailed(reason: String) {
    logger.log(TAG, LogSeverity.ERROR, "Fallo al abrir el instalador de paquetes: $reason")
    _state.update { current ->
      val retryInfo =
        when (val st = current.status) {
          is UpdateStatus.ReadyToInstall -> st.info
          is UpdateStatus.InstallCancelled -> st.info
          is UpdateStatus.PermissionRequired -> st.info
          else -> null
        }
      current.copy(status = UpdateStatus.Error(message = reason, retryableInfo = retryInfo))
    }
  }

  fun clearDownloadedUpdate() {
    runCatching {
      updatesDir.listFiles()?.forEach { file ->
        if (file.isFile) file.delete()
      }
    }
    logger.log(TAG, LogSeverity.INFO, "Actualización descargada descartada y archivos temporales eliminados.")
    _state.update { it.copy(status = UpdateStatus.Idle) }
  }

  companion object {
    private const val TAG = "UpdateManager"
  }
}
