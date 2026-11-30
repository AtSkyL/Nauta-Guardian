package com.example.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.InstallMobile
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.update.UpdateInfo
import com.example.core.update.UpdateStatus
import com.example.core.update.UpdateUiState
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.NautaTheme
import java.util.Locale

@Composable
fun AppUpdateSection(
  updateState: UpdateUiState,
  onCheckForUpdates: () -> Unit,
  onDownloadUpdate: () -> Unit,
  onCancelDownload: () -> Unit,
  onInstallUpdate: () -> Unit,
  onOpenUnknownSourcesSettings: () -> Unit,
  onDismissUpdate: () -> Unit,
  onOpenAccessibilitySettings: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val status = updateState.status
  val (pillLabel, pillTone) =
    when (status) {
      is UpdateStatus.Idle -> "Manual" to BadgeTone.NEUTRAL
      is UpdateStatus.Checking -> "Consultando" to BadgeTone.INFO
      is UpdateStatus.UpToDate -> "Al día" to BadgeTone.SUCCESS
      is UpdateStatus.UpdateAvailable -> "Disponible" to BadgeTone.INFO
      is UpdateStatus.Downloading -> "Descargando" to BadgeTone.INFO
      is UpdateStatus.Verifying -> "Verificando" to BadgeTone.INFO
      is UpdateStatus.PermissionRequired -> "Permiso" to BadgeTone.WARNING
      is UpdateStatus.ReadyToInstall -> "Listo" to BadgeTone.SUCCESS
      is UpdateStatus.InstallCancelled -> "Cancelada" to BadgeTone.WARNING
      is UpdateStatus.Error -> "Error" to BadgeTone.ERROR
    }

  TelemetrySectionCard(
    title = stringResource(R.string.update_section_title),
    subtitle =
      "Versión instalada: v${updateState.installedVersionName} (${updateState.installedVersionCode})",
    icon = Icons.Outlined.SystemUpdate,
    headerTrailing = {
      StatusPill(label = pillLabel, tone = pillTone)
    },
    modifier = modifier.testTag("app_update_section"),
  ) {
    TelemetryKeyValueRow(
      label = "Repositorio",
      value = updateState.repositorySlug.ifBlank { "AtSkyL/Nauta-Guardian" },
      monoValue = true,
    )
    Text(
      text =
        "Las actualizaciones se comprueban y descargan únicamente cuando tú lo solicitas. Se verifica SHA-256, applicationId y firma antes de instalar.",
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    // AccessibilityService post-update status (shown only if the app declares an AccessibilityService that is currently disabled)
    val accessibility = updateState.accessibilityDiagnostic
    if (accessibility.hasDisabledServices) {
      val disabledNames =
        accessibility.disabledServices.joinToString(", ") { it.label }
      Surface(
        color = NautaTheme.diagnostic.warningContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().testTag("accessibility_disabled_banner"),
      ) {
        Column(
          modifier = Modifier.padding(12.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
              imageVector = Icons.Outlined.AccessibilityNew,
              contentDescription = null,
              tint = NautaTheme.diagnostic.warning,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
              text =
                if (accessibility.versionUpdatedSinceLastCheck) {
                  "Servicio de accesibilidad desactivado tras actualizar"
                } else {
                  "Servicio de accesibilidad desactivado"
                },
              style = MaterialTheme.typography.titleSmall,
              color = NautaTheme.diagnostic.warning,
            )
          }
          Text(
            text =
              "El servicio ($disabledNames) está desactivado. Android puede detener o deshabilitar servicios de accesibilidad tras una actualización. Para reactivarlo manualmente ve a Ajustes → Accesibilidad → Aplicaciones instaladas → Activar.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
          )
          OutlinedButton(
            onClick = onOpenAccessibilitySettings,
            modifier =
              Modifier.fillMaxWidth()
                .minimumInteractiveComponentSize()
                .testTag("open_accessibility_settings_button"),
          ) {
            Text(stringResource(R.string.accessibility_open_settings_button))
          }
        }
      }
    }

    when (status) {
      is UpdateStatus.Idle -> Unit
      is UpdateStatus.Checking -> {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        ) {
          CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
          Text(
            text = "Consultando última versión en GitHub Releases…",
            style = MaterialTheme.typography.bodySmall,
          )
        }
      }
      is UpdateStatus.UpToDate -> {
        Surface(
          color = NautaTheme.diagnostic.successContainer,
          shape = RoundedCornerShape(10.dp),
          modifier = Modifier.fillMaxWidth().testTag("update_up_to_date_banner"),
        ) {
          Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.CheckCircle,
              contentDescription = null,
              tint = NautaTheme.diagnostic.success,
              modifier = Modifier.size(18.dp),
            )
            Text(
              text =
                "La aplicación está actualizada (v${status.installedVersionName}, código ${status.installedVersionCode}).",
              style = MaterialTheme.typography.bodySmall,
              color = NautaTheme.diagnostic.success,
            )
          }
        }
      }
      is UpdateStatus.UpdateAvailable -> {
        UpdateDetailsBox(info = status.info)
        Button(
          onClick = onDownloadUpdate,
          modifier =
            Modifier.fillMaxWidth()
              .minimumInteractiveComponentSize()
              .testTag("download_update_button"),
        ) {
          Icon(imageVector = Icons.Outlined.Download, contentDescription = null)
          Spacer(modifier = Modifier.width(8.dp))
          Text(stringResource(R.string.update_download_install_button))
        }
      }
      is UpdateStatus.Downloading -> {
        val pct = status.progress.percent
        Surface(
          color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
          shape = RoundedCornerShape(10.dp),
          modifier = Modifier.fillMaxWidth().testTag("update_download_progress_box"),
        ) {
          Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = "Descargando v${status.info.versionName}…",
                style = MaterialTheme.typography.titleSmall,
              )
              Text(
                text = pct?.let { "$it%" } ?: formatBytes(status.progress.bytesDownloaded),
                style = MaterialTheme.typography.labelLarge.copy(fontFamily = JetBrainsMonoFontFamily),
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("update_download_percent"),
              )
            }
            if (pct != null) {
              LinearProgressIndicator(
                progress = { (pct / 100f).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().testTag("update_progress_bar"),
              )
            } else {
              LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().testTag("update_progress_bar"),
              )
            }
            val detailText =
              status.progress.totalBytes?.let { total ->
                "${formatBytes(status.progress.bytesDownloaded)} de ${formatBytes(total)}"
              } ?: "${formatBytes(status.progress.bytesDownloaded)} descargados"
            Text(
              text = detailText,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
              onClick = onCancelDownload,
              modifier =
                Modifier.fillMaxWidth()
                  .minimumInteractiveComponentSize()
                  .testTag("cancel_download_button"),
            ) {
              Text(stringResource(R.string.update_cancel_download_button))
            }
          }
        }
      }
      is UpdateStatus.Verifying -> {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        ) {
          CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
          Text(
            text = "Verificando SHA-256, applicationId y firma de v${status.info.versionName}…",
            style = MaterialTheme.typography.bodySmall,
          )
        }
      }
      is UpdateStatus.PermissionRequired -> {
        Surface(
          color = NautaTheme.diagnostic.warningContainer,
          shape = RoundedCornerShape(10.dp),
          modifier = Modifier.fillMaxWidth().testTag("update_permission_required_banner"),
        ) {
          Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Icon(
                imageVector = Icons.Outlined.Security,
                contentDescription = null,
                tint = NautaTheme.diagnostic.warning,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(8.dp))
              Text(
                text = "Permiso de instalación requerido",
                style = MaterialTheme.typography.titleSmall,
                color = NautaTheme.diagnostic.warning,
              )
            }
            Text(
              text =
                "El APK v${status.info.versionName} fue verificado, pero Android no permite instalar aplicaciones desde esta fuente todavía. Habilita 'Permitir desde esta fuente' en Ajustes y vuelve para instalar.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurface,
            )
            Button(
              onClick = onOpenUnknownSourcesSettings,
              modifier =
                Modifier.fillMaxWidth()
                  .minimumInteractiveComponentSize()
                  .testTag("allow_install_source_button"),
            ) {
              Text(stringResource(R.string.update_allow_install_source_button))
            }
            OutlinedButton(
              onClick = onInstallUpdate,
              modifier =
                Modifier.fillMaxWidth()
                  .minimumInteractiveComponentSize()
                  .testTag("install_update_button"),
            ) {
              Text("Ya lo activé, instalar ahora")
            }
          }
        }
      }
      is UpdateStatus.ReadyToInstall -> {
        Surface(
          color = NautaTheme.diagnostic.successContainer,
          shape = RoundedCornerShape(10.dp),
          modifier = Modifier.fillMaxWidth().testTag("update_ready_to_install_banner"),
        ) {
          Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Icon(
                imageVector = Icons.Outlined.VerifiedUser,
                contentDescription = null,
                tint = NautaTheme.diagnostic.success,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(8.dp))
              Text(
                text = "APK verificado y listo para instalar",
                style = MaterialTheme.typography.titleSmall,
                color = NautaTheme.diagnostic.success,
              )
            }
            Text(
              text =
                "Versión v${status.info.versionName} (${status.info.versionCode}) verificada con SHA-256 y firma compatible.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurface,
            )
            Button(
              onClick = onInstallUpdate,
              modifier =
                Modifier.fillMaxWidth()
                  .minimumInteractiveComponentSize()
                  .testTag("install_update_button"),
            ) {
              Icon(imageVector = Icons.Outlined.InstallMobile, contentDescription = null)
              Spacer(modifier = Modifier.width(8.dp))
              Text(stringResource(R.string.update_install_button))
            }
          }
        }
      }
      is UpdateStatus.InstallCancelled -> {
        Surface(
          color = NautaTheme.diagnostic.warningContainer,
          shape = RoundedCornerShape(10.dp),
          modifier = Modifier.fillMaxWidth().testTag("update_install_cancelled_banner"),
        ) {
          Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Text(
              text = "Instalación cancelada",
              style = MaterialTheme.typography.titleSmall,
              color = NautaTheme.diagnostic.warning,
            )
            Text(
              text =
                "La instalación de v${status.info.versionName} no se completó. El APK verificado sigue disponible si deseas reintentar.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurface,
            )
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              Button(
                onClick = onInstallUpdate,
                modifier =
                  Modifier.weight(1f)
                    .minimumInteractiveComponentSize()
                    .testTag("install_update_button"),
              ) {
                Text("Reintentar")
              }
              OutlinedButton(
                onClick = onDismissUpdate,
                modifier =
                  Modifier.minimumInteractiveComponentSize()
                    .testTag("dismiss_update_button"),
              ) {
                Text("Descartar")
              }
            }
          }
        }
      }
      is UpdateStatus.Error -> {
        Surface(
          color = NautaTheme.diagnostic.errorContainer,
          shape = RoundedCornerShape(10.dp),
          modifier = Modifier.fillMaxWidth().testTag("update_error_banner"),
        ) {
          Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Icon(
                imageVector = Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = NautaTheme.diagnostic.error,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(8.dp))
              Text(
                text = "No se pudo completar la actualización",
                style = MaterialTheme.typography.titleSmall,
                color = NautaTheme.diagnostic.error,
              )
            }
            Text(
              text = status.message,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurface,
            )
            if (status.retryableInfo != null) {
              OutlinedButton(
                onClick = onDownloadUpdate,
                modifier =
                  Modifier.fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("retry_download_button"),
              ) {
                Text("Reintentar descarga")
              }
            }
          }
        }
      }
    }

    val isBusy =
      status is UpdateStatus.Checking ||
        status is UpdateStatus.Downloading ||
        status is UpdateStatus.Verifying
    OutlinedButton(
      onClick = onCheckForUpdates,
      enabled = !isBusy,
      modifier =
        Modifier.fillMaxWidth()
          .minimumInteractiveComponentSize()
          .testTag("check_updates_button"),
    ) {
      Text(stringResource(R.string.update_check_button))
    }
  }
}

@Composable
private fun UpdateDetailsBox(info: UpdateInfo) {
  Surface(
    color = NautaTheme.diagnostic.infoContainer,
    shape = RoundedCornerShape(10.dp),
    modifier = Modifier.fillMaxWidth().testTag("update_available_card"),
  ) {
    Column(
      modifier = Modifier.padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Text(
        text = "Nueva versión disponible: v${info.versionName}",
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = NautaTheme.diagnostic.info,
      )
      TelemetryKeyValueRow(
        label = "VersionCode",
        value = "${info.versionCode} (${info.releaseTag})",
        monoValue = true,
      )
      info.apkSizeBytes?.let { size ->
        TelemetryKeyValueRow(
          label = "Tamaño APK",
          value = formatBytes(size),
          monoValue = true,
        )
      }
      TelemetryKeyValueRow(
        label = "SHA-256",
        value = "${info.sha256.take(16)}…${info.sha256.takeLast(8)}",
        monoValue = true,
      )
      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
      Text(
        text = "Novedades:",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Text(
        text = info.changelog,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface,
      )
    }
  }
}

private fun formatBytes(bytes: Long): String {
  if (bytes < 1024L) return "$bytes B"
  val kb = bytes / 1024.0
  if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
  val mb = kb / 1024.0
  return String.format(Locale.US, "%.2f MB", mb)
}
