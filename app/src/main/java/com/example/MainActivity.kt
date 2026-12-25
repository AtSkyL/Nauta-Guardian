package com.example

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Http
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Assessment
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Http
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.android.network.SsidLocationBlockReason
import com.example.core.logging.LogSeverity
import com.example.ui.GuardianTab
import com.example.ui.NautaGuardianViewModel
import com.example.ui.screens.DashboardScreen
import com.example.ui.screens.DiagnosticReportScreen
import com.example.ui.screens.PortalTestScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.NautaGuardianTheme

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      NautaGuardianTheme {
        NautaGuardianApp()
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NautaGuardianApp(
  viewModel: NautaGuardianViewModel = viewModel(),
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current

  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        viewModel.refreshNetworkState()
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose {
      lifecycleOwner.lifecycle.removeObserver(observer)
    }
  }

  val locationPermissionLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
      val fineGranted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
      val coarseGranted = grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
      val granted =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          fineGranted
        } else {
          fineGranted || coarseGranted
        }
      viewModel.onLocationPermissionResult(granted)
    }

  val notificationPermissionLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
      viewModel.onNotificationPermissionResult(granted)
    }

  val requestLocationPermissions = {
    locationPermissionLauncher.launch(
      arrayOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
      ),
    )
  }

  val openLocationSettings = {
    viewModel.logSystemActionEvent(
      "SystemUI",
      LogSeverity.INFO,
      "Abriendo ajustes de Ubicación del sistema.",
    )
    runCatching {
      context.startActivity(
        Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
      )
    }.onFailure { err ->
      viewModel.logSystemActionEvent(
        "SystemUI",
        LogSeverity.ERROR,
        "No se pudieron abrir los ajustes de Ubicación: ${err.javaClass.simpleName}: ${err.message}",
      )
    }
    Unit
  }

  val openAppPermissionSettings = {
    viewModel.logSystemActionEvent(
      "SystemUI",
      LogSeverity.INFO,
      "Abriendo detalles y permisos de la app en Ajustes.",
    )
    runCatching {
      context.startActivity(
        Intent(
          Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
          Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
      )
    }.onFailure { err ->
      viewModel.logSystemActionEvent(
        "SystemUI",
        LogSeverity.ERROR,
        "No se pudieron abrir los detalles de la app: ${err.javaClass.simpleName}: ${err.message}",
      )
    }
    Unit
  }

  val openBatteryOptimizationSettings = {
    viewModel.logSystemActionEvent(
      "Battery",
      LogSeverity.INFO,
      "Abriendo ajustes de optimización de batería del sistema.",
    )
    runCatching {
      context.startActivity(
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
      )
    }.onFailure { err ->
      viewModel.logSystemActionEvent(
        "Battery",
        LogSeverity.WARNING,
        "No se abrió pantalla de batería (${err.javaClass.simpleName}: ${err.message}); abriendo detalles de la app.",
      )
      openAppPermissionSettings()
    }
    Unit
  }

  val requestNotificationPermission = {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    } else {
      viewModel.onNotificationPermissionResult(true)
    }
  }

  val unknownSourcesLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.StartActivityForResult(),
    ) {
      viewModel.onUnknownSourcesSettingsReturned()
    }

  val apkInstallLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.StartActivityForResult(),
    ) {
      viewModel.onInstallFlowReturned()
    }

  val openUnknownSourcesSettings = {
    viewModel.logSystemActionEvent(
      "Update",
      LogSeverity.INFO,
      "Abriendo ajustes de instalación de orígenes desconocidos.",
    )
    runCatching {
      unknownSourcesLauncher.launch(viewModel.createUnknownSourcesSettingsIntent())
    }.onFailure { err ->
      val detail = "${err.javaClass.simpleName}: ${err.message ?: "sin detalle"}"
      viewModel.logSystemActionEvent(
        "Update",
        LogSeverity.ERROR,
        "Fallo al abrir ajustes de orígenes desconocidos ($detail).",
      )
      viewModel.onInstallLaunchFailed(
        "No se pudieron abrir los ajustes de origen de instalación ($detail).",
      )
    }
    Unit
  }

  val launchApkInstall = {
    viewModel.requestUpdateInstall { installIntent ->
      runCatching {
        apkInstallLauncher.launch(installIntent)
      }.onFailure { err ->
        val detail = "${err.javaClass.simpleName}: ${err.message ?: "sin detalle"}"
        viewModel.logSystemActionEvent(
          "Update",
          LogSeverity.ERROR,
          "Fallo al lanzar instalador de APK ($detail).",
        )
        viewModel.onInstallLaunchFailed(
          "No se encontró un instalador de paquetes compatible en este dispositivo ($detail).",
        )
      }
    }
  }

  val openAccessibilitySettings = {
    viewModel.logSystemActionEvent(
      "Update",
      LogSeverity.INFO,
      "Abriendo ajustes de Accesibilidad.",
    )
    runCatching {
      context.startActivity(
        viewModel.createAccessibilitySettingsIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
      )
    }.onFailure { err ->
      viewModel.logSystemActionEvent(
        "Update",
        LogSeverity.ERROR,
        "No se pudieron abrir los ajustes de Accesibilidad: ${err.javaClass.simpleName}: ${err.message}",
      )
    }
    Unit
  }

  val snackbarHostState = remember { SnackbarHostState() }

  LaunchedEffect(viewModel) {
    viewModel.locationAlertEvents.collect { event ->
      val actionLabel =
        when (event.reason) {
          SsidLocationBlockReason.PERMISSION_DENIED -> "Conceder"
          SsidLocationBlockReason.LOCATION_SERVICES_DISABLED -> "Activar"
          SsidLocationBlockReason.NONE -> null
        }
      snackbarHostState.currentSnackbarData?.dismiss()
      val result =
        snackbarHostState.showSnackbar(
          message = event.message,
          actionLabel = actionLabel,
          duration = SnackbarDuration.Long,
        )
      if (result == SnackbarResult.ActionPerformed) {
        when (event.reason) {
          SsidLocationBlockReason.PERMISSION_DENIED -> requestLocationPermissions()
          SsidLocationBlockReason.LOCATION_SERVICES_DISABLED -> openLocationSettings()
          SsidLocationBlockReason.NONE -> Unit
        }
      }
    }
  }

  if (uiState.activeTab != GuardianTab.PANEL) {
    BackHandler {
      viewModel.selectTab(GuardianTab.PANEL)
    }
  }

  BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
    val useNavigationRail = maxWidth >= 600.dp

    Scaffold(
      modifier = Modifier.fillMaxSize(),
      contentWindowInsets = WindowInsets.safeDrawing,
      snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
      topBar = {
        CenterAlignedTopAppBar(
          title = {
            Text(
              text = "Nauta Guardian",
              style = MaterialTheme.typography.titleLarge,
            )
          },
          colors =
            TopAppBarDefaults.centerAlignedTopAppBarColors(
              containerColor = MaterialTheme.colorScheme.background,
              titleContentColor = MaterialTheme.colorScheme.onBackground,
            ),
        )
      },
      bottomBar = {
        if (!useNavigationRail) {
          NavigationBar(
            containerColor = MaterialTheme.colorScheme.surface,
          ) {
            GuardianTab.entries.forEach { tab ->
              val selected = uiState.activeTab == tab
              NavigationBarItem(
                selected = selected,
                onClick = { viewModel.selectTab(tab) },
                icon = {
                  Icon(
                    imageVector = tabIcon(tab, selected),
                    contentDescription = tabLabel(tab),
                  )
                },
                label = { Text(tabLabel(tab)) },
                modifier = Modifier.testTag("nav_tab_${tab.name.lowercase()}"),
              )
            }
          }
        }
      },
    ) { innerPadding ->
      Row(
        modifier = Modifier.fillMaxSize().padding(innerPadding),
      ) {
        if (useNavigationRail) {
          NavigationRail(
            containerColor = MaterialTheme.colorScheme.surface,
          ) {
            GuardianTab.entries.forEach { tab ->
              val selected = uiState.activeTab == tab
              NavigationRailItem(
                selected = selected,
                onClick = { viewModel.selectTab(tab) },
                icon = {
                  Icon(
                    imageVector = tabIcon(tab, selected),
                    contentDescription = tabLabel(tab),
                  )
                },
                label = { Text(tabLabel(tab)) },
                modifier = Modifier.testTag("nav_rail_${tab.name.lowercase()}"),
              )
            }
          }
        }

        Box(
          contentAlignment = Alignment.TopCenter,
          modifier = Modifier.weight(1f).fillMaxSize(),
        ) {
          val contentModifier = Modifier.fillMaxWidth().widthIn(max = 720.dp)
          when (uiState.activeTab) {
            GuardianTab.PANEL ->
              DashboardScreen(
                uiState = uiState,
                onStartAutomation = viewModel::startAutomation,
                onPauseAutomation = viewModel::pauseAutomation,
                onStopAutomation = viewModel::stopAutomation,
                onCheckNow = viewModel::checkConnectivityNow,
                onReconnectNow = viewModel::reconnectNow,
                onRequestLocationPermission = requestLocationPermissions,
                onOpenLocationSettings = openLocationSettings,
                onOpenAppSettings = openAppPermissionSettings,
                onOpenSettings = { viewModel.selectTab(GuardianTab.SETTINGS) },
                onLogoutSession = viewModel::logoutSession,
                modifier = contentModifier,
              )
            GuardianTab.SETTINGS ->
              SettingsScreen(
                uiState = uiState,
                onTargetSsidDraftChanged = viewModel::updateTargetSsidDraft,
                onSaveTargetSsid = viewModel::saveTargetSsid,
                onPortalEntryUrlDraftChanged = viewModel::updatePortalEntryUrlDraft,
                onSavePortalEntryUrl = viewModel::savePortalEntryUrl,
                onResetPortalEntryUrl = viewModel::resetPortalEntryUrlToDefault,
                onUsernameDraftChanged = viewModel::updateSettingsUsernameDraft,
                onPasswordDraftChanged = viewModel::updateSettingsPasswordDraft,
                onUnlockCredentialEditing = viewModel::unlockCredentialEditing,
                onCancelCredentialEditing = viewModel::cancelCredentialEditing,
                onSaveCredentials = viewModel::saveEncryptedCredentials,
                onDeleteCredentials = viewModel::deleteEncryptedCredentials,
                onAutoReconnectChanged = viewModel::setAutoReconnectEnabled,
                onCheckIntervalChanged = viewModel::setCheckIntervalSeconds,
                onNotificationsEnabledChanged = viewModel::setNotificationsEnabled,
                onRequestLocationPermission = requestLocationPermissions,
                onRequestNotificationPermission = requestNotificationPermission,
                onOpenLocationSettings = openLocationSettings,
                onOpenBatteryOptimizationSettings = openBatteryOptimizationSettings,
                onCheckForUpdates = viewModel::checkForUpdates,
                onDownloadUpdate = viewModel::downloadUpdate,
                onCancelUpdateDownload = viewModel::cancelUpdateDownload,
                onInstallUpdate = launchApkInstall,
                onOpenUnknownSourcesSettings = openUnknownSourcesSettings,
                onDismissUpdate = viewModel::dismissUpdate,
                onOpenAccessibilitySettings = openAccessibilitySettings,
                modifier = contentModifier,
              )
            GuardianTab.PORTAL ->
              PortalTestScreen(
                uiState = uiState,
                onPortalUrlChanged = viewModel::updatePortalUrl,
                onInspectPortal = viewModel::inspectPortal,
                onInspectViaCaptiveRedirect = viewModel::inspectPortalViaCaptiveRedirect,
                onUsernameChanged = viewModel::updateUsername,
                onPasswordChanged = viewModel::updatePassword,
                onClearCredentials = viewModel::clearCredentials,
                onRunAuthTest = viewModel::runAuthenticationTest,
                onQueryEndpointChanged = viewModel::updateQueryEndpoint,
                onQuerySession = viewModel::querySessionStatus,
                onRunAllConfiguredSteps = viewModel::runAllConfiguredAutomationSteps,
                onRunConfiguredStep = viewModel::runConfiguredAutomationStep,
                onManualSsidChanged = viewModel::updateManualSsidInput,
                onVerifyManualSsid = viewModel::verifyManualSsid,
                onRequestLocationPermission = requestLocationPermissions,
                onOpenLocationSettings = openLocationSettings,
                onOpenAppSettings = openAppPermissionSettings,
                onCustomDnsChanged = viewModel::updateCustomDnsInput,
                onCustomEndpointChanged = viewModel::updateCustomEndpointInput,
                onAddProbeEndpoint = viewModel::addProbeEndpoint,
                onResetProbeEndpoints = viewModel::resetProbeEndpoints,
                onRunInternetCheck = viewModel::runInternetCheck,
                onLogoutSession = viewModel::logoutSession,
                modifier = contentModifier,
              )
            GuardianTab.DIAGNOSTICS ->
              DiagnosticReportScreen(
                uiState = uiState,
                onClearLogs = viewModel::clearLogs,
                buildReportText = viewModel::buildSanitizedReportText,
                modifier = contentModifier,
              )
          }
        }
      }
    }
  }
}

private fun tabLabel(tab: GuardianTab): String =
  when (tab) {
    GuardianTab.PANEL -> "Panel"
    GuardianTab.SETTINGS -> "Config"
    GuardianTab.PORTAL -> "Avanzado"
    GuardianTab.DIAGNOSTICS -> "Diagnóstico"
  }

private fun tabIcon(tab: GuardianTab, selected: Boolean) =
  when (tab) {
    GuardianTab.PANEL -> if (selected) Icons.Filled.Dashboard else Icons.Outlined.Dashboard
    GuardianTab.SETTINGS -> if (selected) Icons.Filled.Settings else Icons.Outlined.Settings
    GuardianTab.PORTAL -> if (selected) Icons.Filled.Http else Icons.Outlined.Http
    GuardianTab.DIAGNOSTICS -> if (selected) Icons.Filled.Assessment else Icons.Outlined.Assessment
  }
