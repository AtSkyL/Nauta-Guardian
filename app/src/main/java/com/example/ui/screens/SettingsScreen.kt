package com.example.ui.screens

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.core.storage.GuardianSettings
import com.example.ui.NautaGuardianUiState
import com.example.ui.components.AppUpdateSection
import com.example.ui.components.BadgeTone
import com.example.ui.components.StatusPill
import com.example.ui.components.TelemetryKeyValueRow
import com.example.ui.components.TelemetrySectionCard
import com.example.ui.theme.NautaTheme
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
  uiState: NautaGuardianUiState,
  onTargetSsidDraftChanged: (String) -> Unit,
  onSaveTargetSsid: () -> Unit,
  onPortalEntryUrlDraftChanged: (String) -> Unit = {},
  onSavePortalEntryUrl: () -> Unit = {},
  onResetPortalEntryUrl: () -> Unit = {},
  onUsernameDraftChanged: (String) -> Unit,
  onPasswordDraftChanged: (String) -> Unit,
  onUnlockCredentialEditing: () -> Unit,
  onCancelCredentialEditing: () -> Unit,
  onSaveCredentials: () -> Unit,
  onDeleteCredentials: () -> Unit,
  onAutoReconnectChanged: (Boolean) -> Unit,
  onCheckIntervalChanged: (Int) -> Unit,
  onNotificationsEnabledChanged: (Boolean) -> Unit,
  onRequestLocationPermission: () -> Unit,
  onRequestNotificationPermission: () -> Unit,
  onOpenLocationSettings: () -> Unit = {},
  onOpenBatteryOptimizationSettings: () -> Unit = {},
  onCheckForUpdates: () -> Unit = {},
  onDownloadUpdate: () -> Unit = {},
  onCancelUpdateDownload: () -> Unit = {},
  onInstallUpdate: () -> Unit = {},
  onOpenUnknownSourcesSettings: () -> Unit = {},
  onDismissUpdate: () -> Unit = {},
  onOpenAccessibilitySettings: () -> Unit = {},
  modifier: Modifier = Modifier,
) {
  val scrollState = rememberScrollState()
  val coord = uiState.coordinatorState
  val credStatus = coord.credentialStatus
  var passwordVisible by rememberSaveable { mutableStateOf(false) }

  Column(
    modifier = modifier.fillMaxSize().verticalScroll(scrollState).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    uiState.settingsFeedbackMessage?.let { msg ->
      Surface(
        color =
          if (uiState.settingsFeedbackIsError) NautaTheme.diagnostic.errorContainer
          else NautaTheme.diagnostic.successContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().testTag("settings_feedback_banner"),
      ) {
        Text(
          text = msg,
          style = MaterialTheme.typography.bodySmall,
          color =
            if (uiState.settingsFeedbackIsError) NautaTheme.diagnostic.error
            else NautaTheme.diagnostic.success,
          modifier = Modifier.padding(12.dp),
        )
      }
    }

    // 1. Target Wi-Fi SSID
    TelemetrySectionCard(
      title = "1. Red Wi-Fi Objetivo",
      subtitle = "La aplicación nunca autenticará en un SSID distinto al guardado",
      icon = Icons.Outlined.Wifi,
    ) {
      OutlinedTextField(
        value = uiState.targetSsidDraft,
        onValueChange = onTargetSsidDraftChanged,
        label = { Text("SSID objetivo (ej. WIFI_ETECSA o nauta_Hogar...)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("settings_ssid_input"),
      )
      Button(
        onClick = onSaveTargetSsid,
        modifier =
          Modifier.fillMaxWidth()
            .minimumInteractiveComponentSize()
            .testTag("save_ssid_button"),
      ) {
        Text("Guardar SSID objetivo")
      }

      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))

      OutlinedTextField(
        value = uiState.portalEntryUrlDraft,
        onValueChange = onPortalEntryUrlDraftChanged,
        label = { Text("URL del portal NAUTA (HTTPS)") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth().testTag("settings_portal_url_input"),
      )
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Button(
          onClick = onSavePortalEntryUrl,
          modifier =
            Modifier.weight(1f)
              .minimumInteractiveComponentSize()
              .testTag("save_portal_url_button"),
        ) {
          Text("Guardar URL")
        }
        OutlinedButton(
          onClick = onResetPortalEntryUrl,
          modifier =
            Modifier.minimumInteractiveComponentSize()
              .testTag("reset_portal_url_button"),
        ) {
          Text("Restaurar")
        }
      }
    }

    // 2. Encrypted NAUTA Credentials (Android Keystore)
    TelemetrySectionCard(
      title = "2. Credenciales NAUTA",
      subtitle = credStatus.storageMechanism,
      icon = Icons.Outlined.Key,
      headerTrailing = {
        StatusPill(
          label = if (credStatus.hasStoredCredentials) "Cifradas" else "Sin guardar",
          tone = if (credStatus.hasStoredCredentials) BadgeTone.SUCCESS else BadgeTone.WARNING,
          icon = Icons.Outlined.Lock,
        )
      },
    ) {
      if (credStatus.hasStoredCredentials && !uiState.credentialsEditingUnlocked) {
        TelemetryKeyValueRow(
          label = "Usuario guardado",
          value = credStatus.maskedUsername ?: "***",
          monoValue = true,
        )
        TelemetryKeyValueRow(
          label = "Contraseña",
          value = "Protegida y oculta en almacén cifrado",
        )
        Text(
          text =
            "El acceso de edición está bloqueado para evitar sobrescrituras accidentales y nunca se exportan credenciales en texto plano.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Button(
            onClick = onUnlockCredentialEditing,
            modifier =
              Modifier.weight(1f)
                .minimumInteractiveComponentSize()
                .testTag("unlock_credentials_button"),
          ) {
            Text("Cambiar credenciales")
          }
          OutlinedButton(
            onClick = onDeleteCredentials,
            modifier =
              Modifier.minimumInteractiveComponentSize().testTag("delete_credentials_button"),
          ) {
            Text("Borrar")
          }
        }
      } else {
        OutlinedTextField(
          value = uiState.settingsUsernameDraft,
          onValueChange = onUsernameDraftChanged,
          label = { Text("Usuario NAUTA (ej. usuario@nauta.com.cu)") },
          singleLine = true,
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
          modifier = Modifier.fillMaxWidth().testTag("settings_username_input"),
        )
        OutlinedTextField(
          value = uiState.settingsPasswordDraft,
          onValueChange = onPasswordDraftChanged,
          label = { Text("Contraseña NAUTA") },
          singleLine = true,
          visualTransformation =
            if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
          trailingIcon = {
            IconButton(
              onClick = { passwordVisible = !passwordVisible },
              modifier = Modifier.minimumInteractiveComponentSize(),
            ) {
              Icon(
                imageVector =
                  if (passwordVisible) Icons.Outlined.VisibilityOff
                  else Icons.Outlined.Visibility,
                contentDescription =
                  if (passwordVisible) "Ocultar contraseña" else "Mostrar contraseña",
              )
            }
          },
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
          modifier = Modifier.fillMaxWidth().testTag("settings_password_input"),
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Button(
            onClick = onSaveCredentials,
            enabled = !uiState.isSavingCredentials,
            modifier =
              Modifier.weight(1f)
                .minimumInteractiveComponentSize()
                .testTag("save_credentials_button"),
          ) {
            if (uiState.isSavingCredentials) {
              CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
              )
              Spacer(modifier = Modifier.width(8.dp))
              Text("Cifrando…")
            } else {
              Text("Guardar cifradas")
            }
          }
          if (credStatus.hasStoredCredentials) {
            OutlinedButton(
              onClick = onCancelCredentialEditing,
              modifier = Modifier.minimumInteractiveComponentSize(),
            ) {
              Text("Cancelar")
            }
          }
        }
      }
    }

    // 3. Automation & Polling Interval
    TelemetrySectionCard(
      title = "3. Monitorización y Reconexión",
      subtitle = "Límites razonables para cuidar batería y evitar ráfagas al portal",
      icon = Icons.Outlined.Settings,
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
          Text(
            text = "Reconexión automática",
            style = MaterialTheme.typography.titleSmall,
          )
          Text(
            text =
              "Si se detecta portal cautivo en el SSID objetivo, intenta autenticar con backoff exponencial.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Switch(
          checked = coord.settings.autoReconnectEnabled,
          onCheckedChange = onAutoReconnectChanged,
          modifier = Modifier.testTag("auto_reconnect_switch"),
        )
      }

      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))

      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = "Intervalo de comprobación",
            style = MaterialTheme.typography.titleSmall,
          )
          Text(
            text = "${coord.settings.checkIntervalSeconds}s",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
          )
        }
        Slider(
          value = coord.settings.checkIntervalSeconds.toFloat(),
          onValueChange = { onCheckIntervalChanged(it.roundToInt()) },
          valueRange =
            GuardianSettings.MIN_CHECK_INTERVAL_SECONDS.toFloat()..
              GuardianSettings.MAX_CHECK_INTERVAL_SECONDS.toFloat(),
          steps = 8,
          modifier = Modifier.fillMaxWidth().testTag("check_interval_slider"),
        )
        Text(
          text =
            "Rango permitido: ${GuardianSettings.MIN_CHECK_INTERVAL_SECONDS}s – ${GuardianSettings.MAX_CHECK_INTERVAL_SECONDS}s.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }

    // 4. Notifications & Android Permissions Rationale
    TelemetrySectionCard(
      title = "4. Notificaciones y Permisos",
      subtitle = "Transparencia sobre cada permiso requerido por Android",
      icon = Icons.Outlined.Notifications,
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
          Text(
            text = "Alertas de estado y sesión",
            style = MaterialTheme.typography.titleSmall,
          )
          Text(
            text = "Notifica cuando la sesión se conecta, expira o surge un error recuperable.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Switch(
          checked = coord.settings.notificationsEnabled,
          onCheckedChange = onNotificationsEnabledChanged,
          modifier = Modifier.testTag("notifications_switch"),
        )
      }

      Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Column(
          modifier = Modifier.padding(12.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          TelemetryKeyValueRow(
            label = "Permiso Ubicación",
            value =
              if (uiState.networkSnapshot.hasLocationPermission) "Concedido"
              else "Pendiente (exigido por Android 8.1+ para leer el SSID)",
          )
          if (!uiState.networkSnapshot.hasLocationPermission) {
            OutlinedButton(
              onClick = onRequestLocationPermission,
              modifier =
                Modifier.fillMaxWidth()
                  .minimumInteractiveComponentSize()
                  .testTag("grant_location_permission_button"),
            ) {
              Text("Conceder ubicación para leer SSID")
            }
          }

          TelemetryKeyValueRow(
            label = "Servicios ubicación",
            value =
              if (uiState.networkSnapshot.isLocationServiceEnabled) "Activados"
              else "Desactivados (Android bloquea el SSID sin ubicación activa)",
          )
          if (!uiState.networkSnapshot.isLocationServiceEnabled) {
            OutlinedButton(
              onClick = onOpenLocationSettings,
              modifier =
                Modifier.fillMaxWidth()
                  .minimumInteractiveComponentSize()
                  .testTag("open_location_settings_button"),
            ) {
              Text("Activar servicios de ubicación")
            }
          }

          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            TelemetryKeyValueRow(
              label = "Permiso Notificaciones",
              value =
                if (uiState.hasNotificationPermission) "Concedido"
                else "Pendiente (exigido en Android 13+ para mostrar avisos)",
            )
            if (!uiState.hasNotificationPermission) {
              OutlinedButton(
                onClick = onRequestNotificationPermission,
                modifier =
                  Modifier.fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("grant_notification_permission_button"),
              ) {
                Text("Conceder permiso de notificaciones")
              }
            }
          }

          HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

          TelemetryKeyValueRow(
            label = "Batería / Doze",
            value =
              if (uiState.isIgnoringBatteryOptimizations) "Sin restricciones"
              else "Optimizada (Android puede pausar el servicio)",
          )
          OutlinedButton(
            onClick = onOpenBatteryOptimizationSettings,
            modifier =
              Modifier.fillMaxWidth()
                .minimumInteractiveComponentSize()
                .testTag("open_battery_settings_button"),
          ) {
            Text(
              if (uiState.isIgnoringBatteryOptimizations) "Revisar ajustes de batería"
              else "Abrir ajustes de batería",
            )
          }
        }
      }
    }

    // 5. Manual App Updates (GitHub Releases)
    AppUpdateSection(
      updateState = uiState.updateState,
      onCheckForUpdates = onCheckForUpdates,
      onDownloadUpdate = onDownloadUpdate,
      onCancelDownload = onCancelUpdateDownload,
      onInstallUpdate = onInstallUpdate,
      onOpenUnknownSourcesSettings = onOpenUnknownSourcesSettings,
      onDismissUpdate = onDismissUpdate,
      onOpenAccessibilitySettings = onOpenAccessibilitySettings,
    )

    Spacer(modifier = Modifier.height(12.dp))
  }
}
