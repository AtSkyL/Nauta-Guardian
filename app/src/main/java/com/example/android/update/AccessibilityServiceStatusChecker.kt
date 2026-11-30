package com.example.android.update

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import com.example.core.update.AccessibilityServiceDiagnostic
import com.example.core.update.AccessibilityServiceItem

interface AccessibilityServiceStatusChecker {
  fun inspectStatus(): AccessibilityServiceDiagnostic

  fun createAccessibilitySettingsIntent(): Intent
}

class AndroidAccessibilityServiceStatusChecker(
  private val context: Context,
  private val currentVersionCodeProvider: () -> Long = { resolveInstalledVersionCode(context) },
) : AccessibilityServiceStatusChecker {

  private val prefs by lazy {
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  }

  override fun inspectStatus(): AccessibilityServiceDiagnostic {
    val currentVersionCode = currentVersionCodeProvider()
    val previousVersionCode = prefs.getLong(KEY_LAST_VERSION_CODE, -1L)
    val versionUpdated = previousVersionCode > 0L && currentVersionCode > previousVersionCode
    if (currentVersionCode > 0L && currentVersionCode != previousVersionCode) {
      prefs.edit().putLong(KEY_LAST_VERSION_CODE, currentVersionCode).apply()
    }
    if (versionUpdated) {
      prefs.edit().putBoolean(KEY_POST_UPDATE_ALERT, true).apply()
    }

    val declared = queryDeclaredAccessibilityServices()
    if (declared.isEmpty()) {
      prefs.edit().putBoolean(KEY_POST_UPDATE_ALERT, false).apply()
      return AccessibilityServiceDiagnostic(
        declaredServices = emptyList(),
        disabledServices = emptyList(),
        versionUpdatedSinceLastCheck = false,
      )
    }

    val enabledComponents = readEnabledAccessibilityComponents()
    val items =
      declared.map { component ->
        val enabled = component in enabledComponents
        AccessibilityServiceItem(
          componentShortName = component.shortClassName,
          label = resolveServiceLabel(component),
          isEnabled = enabled,
        )
      }
    val disabled = items.filterNot { it.isEnabled }
    if (disabled.isEmpty()) {
      prefs.edit().putBoolean(KEY_POST_UPDATE_ALERT, false).apply()
    }

    return AccessibilityServiceDiagnostic(
      declaredServices = items,
      disabledServices = disabled,
      versionUpdatedSinceLastCheck =
        disabled.isNotEmpty() && (versionUpdated || prefs.getBoolean(KEY_POST_UPDATE_ALERT, false)),
    )
  }

  override fun createAccessibilitySettingsIntent(): Intent =
    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

  private fun queryDeclaredAccessibilityServices(): List<ComponentName> {
    val pm = context.packageManager
    val intent =
      Intent(AccessibilityService.SERVICE_INTERFACE).apply {
        setPackage(context.packageName)
      }
    val resolved =
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
          @Suppress("DEPRECATION")
          pm.queryIntentServices(intent, 0)
        }
      }.getOrDefault(emptyList())

    return resolved.mapNotNull { ri ->
      val si = ri.serviceInfo ?: return@mapNotNull null
      ComponentName(si.packageName, si.name)
    }.distinct()
  }

  private fun readEnabledAccessibilityComponents(): Set<ComponentName> {
    val result = mutableSetOf<ComponentName>()
    val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    if (am != null) {
      runCatching {
        am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
      }.getOrNull()?.forEach { info ->
        val si = info.resolveInfo?.serviceInfo
        if (si != null) {
          result += ComponentName(si.packageName, si.name)
        } else {
          ComponentName.unflattenFromString(info.id)?.let { result += it }
        }
      }
    }

    val rawSetting =
      runCatching {
        Settings.Secure.getString(
          context.contentResolver,
          Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        )
      }.getOrNull().orEmpty()
    rawSetting.split(':').forEach { token ->
      val trimmed = token.trim()
      if (trimmed.isNotEmpty()) {
        ComponentName.unflattenFromString(trimmed)?.let { result += it }
      }
    }
    return result
  }

  private fun resolveServiceLabel(component: ComponentName): String {
    val pm = context.packageManager
    val serviceInfo =
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.getServiceInfo(component, PackageManager.ComponentInfoFlags.of(0L))
        } else {
          @Suppress("DEPRECATION")
          pm.getServiceInfo(component, 0)
        }
      }.getOrNull()
    return serviceInfo?.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() }
      ?: component.shortClassName
  }

  companion object {
    private const val PREFS_NAME = "nauta_update_state"
    private const val KEY_LAST_VERSION_CODE = "last_observed_version_code"
    private const val KEY_POST_UPDATE_ALERT = "post_update_accessibility_alert"

    private fun resolveInstalledVersionCode(context: Context): Long {
      val pm = context.packageManager
      val info =
        runCatching {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
          } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, 0)
          }
        }.getOrNull() ?: return 0L
      return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        info.longVersionCode
      } else {
        @Suppress("DEPRECATION")
        info.versionCode.toLong()
      }
    }
  }
}
