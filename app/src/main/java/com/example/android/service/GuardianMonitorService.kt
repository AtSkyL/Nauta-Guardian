package com.example.android.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.example.NautaGuardianApplication
import com.example.core.coordinator.AutomationStatus
import com.example.core.logging.LogSeverity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Servicio en primer plano (`dataSync`) que acompaña la automatización mientras está activa.
 * Respeta las restricciones del sistema operativo Android (incluyendo `onTimeout` en Android 15+)
 * y no afirma ejecución indefinida en segundo plano.
 */
class GuardianMonitorService : Service() {
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    val app = application as? NautaGuardianApplication ?: return
    val container = app.container
    val notification =
      container.notifier.buildOngoingMonitorNotification(container.coordinator.state.value)
    runCatching {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(
          com.example.android.notifications.GuardianNotifier.MONITOR_NOTIFICATION_ID,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
      } else {
        startForeground(
          com.example.android.notifications.GuardianNotifier.MONITOR_NOTIFICATION_ID,
          notification,
        )
      }
    }.onFailure { err ->
      container.logger.log(
        "MonitorService",
        LogSeverity.ERROR,
        "Fallo al iniciar servicio en primer plano: ${err.javaClass.simpleName}: ${err.message}",
      )
    }

    serviceScope.launch {
      container.coordinator.state.collectLatest { coordState ->
        if (coordState.automationStatus == AutomationStatus.STOPPED) {
          stopSelf()
        } else {
          container.notifier.updateOngoingMonitorNotification(coordState)
        }
      }
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val app = application as? NautaGuardianApplication
    val logger = app?.container?.logger
    when (intent?.action) {
      ACTION_PAUSE -> {
        logger?.log("MonitorService", LogSeverity.INFO, "Acción rápida desde notificación: Pausar.")
        app?.container?.coordinator?.pauseAutomation()
      }
      ACTION_RESUME -> {
        logger?.log("MonitorService", LogSeverity.INFO, "Acción rápida desde notificación: Reanudar.")
        app?.container?.coordinator?.startAutomation()
      }
      ACTION_STOP -> {
        logger?.log("MonitorService", LogSeverity.INFO, "Acción rápida desde notificación: Detener.")
        app?.container?.coordinator?.stopAutomation()
        stopSelf()
      }
    }
    return START_NOT_STICKY
  }

  override fun onTimeout(startId: Int, fgsType: Int) {
    val app = application as? NautaGuardianApplication
    app?.container?.logger?.log(
      "MonitorService",
      LogSeverity.WARNING,
      "El sistema Android detuvo el servicio en primer plano por cuota/límite de tiempo (fgsType=$fgsType).",
    )
    app?.container?.coordinator?.pauseAutomation()
    stopSelf()
    super.onTimeout(startId, fgsType)
  }

  override fun onDestroy() {
    serviceScope.cancel()
    super.onDestroy()
  }

  companion object {
    const val ACTION_PAUSE = "com.example.action.PAUSE_MONITOR_SERVICE"
    const val ACTION_RESUME = "com.example.action.RESUME_MONITOR_SERVICE"
    const val ACTION_STOP = "com.example.action.STOP_MONITOR_SERVICE"

    fun buildActionIntent(context: Context, action: String): Intent =
      Intent(context, GuardianMonitorService::class.java).apply { this.action = action }

    fun start(context: Context): Boolean {
      return runCatching {
        val intent = Intent(context, GuardianMonitorService::class.java)
        ContextCompat.startForegroundService(context, intent)
      }.onFailure { err ->
        (context.applicationContext as? NautaGuardianApplication)?.container?.logger?.log(
          "MonitorService",
          LogSeverity.ERROR,
          "No se pudo invocar startForegroundService: ${err.javaClass.simpleName}: ${err.message}",
        )
      }.isSuccess
    }

    fun stop(context: Context) {
      runCatching {
        context.stopService(Intent(context, GuardianMonitorService::class.java))
      }
    }
  }
}
