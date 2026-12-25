package com.example.android.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.android.network.SsidLocationBlockReason
import com.example.core.coordinator.AutomationStatus
import com.example.core.coordinator.CoordinatorAlert
import com.example.core.coordinator.CoordinatorAlertType
import com.example.core.coordinator.CoordinatorState
import com.example.core.coordinator.GuardianConnectionState

class GuardianNotifier(
  context: Context,
) {
  private val appContext = context.applicationContext
  private val notificationManager =
    appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

  init {
    createChannels()
  }

  fun hasNotificationPermission(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
    return ContextCompat.checkSelfPermission(
      appContext,
      Manifest.permission.POST_NOTIFICATIONS,
    ) == PackageManager.PERMISSION_GRANTED
  }

  fun createChannels() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val monitorChannel =
        NotificationChannel(
          CHANNEL_MONITOR,
          appContext.getString(R.string.notification_channel_monitor_name),
          NotificationManager.IMPORTANCE_LOW,
        ).apply {
          description = appContext.getString(R.string.notification_channel_monitor_desc)
          setShowBadge(false)
        }
      val alertsChannel =
        NotificationChannel(
          CHANNEL_ALERTS,
          appContext.getString(R.string.notification_channel_alerts_name),
          NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
          description = appContext.getString(R.string.notification_channel_alerts_desc)
        }
      notificationManager.createNotificationChannel(monitorChannel)
      notificationManager.createNotificationChannel(alertsChannel)
    }
  }

  fun buildOngoingMonitorNotification(state: CoordinatorState): Notification {
    val openAppIntent =
      PendingIntent.getActivity(
        appContext,
        0,
        Intent(appContext, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val stateLabel =
      when (state.connectionState) {
        GuardianConnectionState.WIFI_DISCONNECTED -> "Wi-Fi desconectada"
        GuardianConnectionState.WRONG_SSID ->
          when (state.wifiSnapshot.ssidLocationBlockReason()) {
            SsidLocationBlockReason.PERMISSION_DENIED -> "Permiso de ubicación requerido para SSID"
            SsidLocationBlockReason.LOCATION_SERVICES_DISABLED -> "Ubicación desactivada: no se lee el SSID"
            SsidLocationBlockReason.NONE -> "SSID distinto al objetivo"
          }
        GuardianConnectionState.CHECKING_CONNECTIVITY -> "Comprobando conectividad"
        GuardianConnectionState.CONNECTED_NO_INTERNET -> "Sin salida a Internet"
        GuardianConnectionState.CAPTIVE_PORTAL_DETECTED -> "Portal cautivo detectado"
        GuardianConnectionState.AUTHENTICATING -> "Autenticando en NAUTA"
        GuardianConnectionState.CONNECTED -> "Conectado"
        GuardianConnectionState.SESSION_EXPIRED -> "Sesión expirada"
        GuardianConnectionState.RETRY_WAIT -> "Esperando reintento"
        GuardianConnectionState.ERROR -> "Error recuperable"
      }

    val automationSuffix =
      if (state.automationStatus == AutomationStatus.PAUSED) " (En pausa)" else ""

    val builder =
      NotificationCompat.Builder(appContext, CHANNEL_MONITOR)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle("Nauta Guardian • $stateLabel$automationSuffix")
        .setContentText("Red objetivo: ${state.settings.targetSsid} • ${state.statusMessage}")
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(openAppIntent)

    if (state.automationStatus == AutomationStatus.RUNNING) {
      val pauseIntent =
        PendingIntent.getService(
          appContext,
          10,
          com.example.android.service.GuardianMonitorService.buildActionIntent(
            appContext,
            com.example.android.service.GuardianMonitorService.ACTION_PAUSE,
          ),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      builder.addAction(0, "Pausar", pauseIntent)
    } else if (state.automationStatus == AutomationStatus.PAUSED) {
      val resumeIntent =
        PendingIntent.getService(
          appContext,
          11,
          com.example.android.service.GuardianMonitorService.buildActionIntent(
            appContext,
            com.example.android.service.GuardianMonitorService.ACTION_RESUME,
          ),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      builder.addAction(0, "Reanudar", resumeIntent)
    }

    val stopIntent =
      PendingIntent.getService(
        appContext,
        12,
        com.example.android.service.GuardianMonitorService.buildActionIntent(
          appContext,
          com.example.android.service.GuardianMonitorService.ACTION_STOP,
        ),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    builder.addAction(0, "Detener", stopIntent)

    return builder.build()
  }

  fun updateOngoingMonitorNotification(state: CoordinatorState) {
    if (!hasNotificationPermission()) return
    runCatching {
      NotificationManagerCompat.from(appContext)
        .notify(MONITOR_NOTIFICATION_ID, buildOngoingMonitorNotification(state))
    }
  }

  fun postAlert(alert: CoordinatorAlert) {
    if (!hasNotificationPermission()) return
    val openAppIntent =
      PendingIntent.getActivity(
        appContext,
        1,
        Intent(appContext, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val builder =
      NotificationCompat.Builder(appContext, CHANNEL_ALERTS)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(alert.title)
        .setContentText(alert.message)
        .setStyle(NotificationCompat.BigTextStyle().bigText(alert.message))
        .setAutoCancel(true)
        .setContentIntent(openAppIntent)

    if (alert.type == CoordinatorAlertType.SSID_LOCATION_REQUIRED) {
      builder.setPriority(NotificationCompat.PRIORITY_HIGH)
      when (alert.locationBlockReason) {
        SsidLocationBlockReason.LOCATION_SERVICES_DISABLED -> {
          val locationPendingIntent =
            PendingIntent.getActivity(
              appContext,
              2,
              Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
              PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
          builder.addAction(0, "Activar ubicación", locationPendingIntent)
        }
        SsidLocationBlockReason.PERMISSION_DENIED -> {
          val appSettingsPendingIntent =
            PendingIntent.getActivity(
              appContext,
              3,
              Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", appContext.packageName, null),
              ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
              PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
          builder.addAction(0, "Permisos", appSettingsPendingIntent)
        }
        SsidLocationBlockReason.NONE -> Unit
      }
    }

    runCatching {
      NotificationManagerCompat.from(appContext)
        .notify(ALERT_NOTIFICATION_BASE_ID + alert.type.ordinal, builder.build())
    }
  }

  companion object {
    const val CHANNEL_MONITOR = "nauta_monitor_channel"
    const val CHANNEL_ALERTS = "nauta_alerts_channel"
    const val MONITOR_NOTIFICATION_ID = 1001
    private const val ALERT_NOTIFICATION_BASE_ID = 2000
  }
}
