package com.example

import android.app.Application
import com.example.android.network.NetworkInspector
import com.example.android.network.PortalAwareDns
import com.example.android.notifications.GuardianNotifier
import com.example.android.security.AndroidKeystoreCipher
import com.example.android.storage.DataStoreSettingsStore
import com.example.android.update.AccessibilityServiceStatusChecker
import com.example.android.update.AndroidAccessibilityServiceStatusChecker
import com.example.android.update.AndroidApkInspector
import com.example.android.update.AndroidApkInstaller
import com.example.android.update.ApkInstaller
import com.example.core.connectivity.ConnectivityChecker
import com.example.core.connectivity.InternetChecker
import com.example.core.coordinator.ConnectionCoordinator
import com.example.core.coordinator.NautaClientPortalGateway
import com.example.core.logging.DiagnosticLogger
import com.example.core.logging.InMemoryDiagnosticLogger
import com.example.core.nauta.NautaClient
import com.example.core.nauta.SessionTracker
import com.example.core.security.CredentialStore
import com.example.core.security.EncryptedFileCredentialStore
import com.example.core.storage.SettingsStore
import com.example.core.update.ApkDownloader
import com.example.core.update.ApkVerifier
import com.example.core.update.GitHubReleaseRepository
import com.example.core.update.KtorApkDownloader
import com.example.core.update.KtorGitHubReleaseRepository
import com.example.core.update.UpdateApkVerifier
import com.example.core.update.UpdateConfig
import com.example.core.update.UpdateManager
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.ConnectionPool

class NautaGuardianAppContainer(
  application: Application,
) {
  val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  val logger: DiagnosticLogger = InMemoryDiagnosticLogger()
  val settingsStore: SettingsStore = DataStoreSettingsStore(application)
  val credentialStore: CredentialStore =
    EncryptedFileCredentialStore(
      storageFile = File(application.filesDir, CREDENTIALS_FILE_NAME),
      cipher = AndroidKeystoreCipher(),
      logger = logger,
    )
  val networkInspector = NetworkInspector(application, logger)
  val internetEngine: HttpClientEngine = OkHttp.create()
  val portalEngine: HttpClientEngine =
    OkHttp.create {
      config {
        connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
        dns(
          PortalAwareDns(
            logger = logger,
            contextProvider = { networkInspector.currentWifiNetworkContext() },
          ),
        )
      }
    }
  val internetChecker =
    InternetChecker(
      engine = internetEngine,
      logger = logger,
      dnsSocketBinder = { socket ->
        val wifiNet = networkInspector.currentWifiNetworkContext().network
        if (wifiNet != null) {
          runCatching { wifiNet.bindSocket(socket) }
        }
      },
    )
  val connectivityChecker = ConnectivityChecker(internetChecker, logger)
  val nautaClient = NautaClient(portalEngine, internetChecker, logger)
  val sessionTracker = SessionTracker()
  val notifier = GuardianNotifier(application)

  val updateConfig =
    UpdateConfig.fromRepositorySlug(
      slug = BuildConfig.GITHUB_REPOSITORY,
      installedPackageName = BuildConfig.APPLICATION_ID,
      installedVersionCode = BuildConfig.VERSION_CODE.toLong(),
      installedVersionName = BuildConfig.VERSION_NAME,
    )
  val releaseRepository: GitHubReleaseRepository =
    KtorGitHubReleaseRepository(internetEngine, logger)
  val apkDownloader: ApkDownloader =
    KtorApkDownloader(internetEngine, logger)
  val apkVerifier: ApkVerifier =
    UpdateApkVerifier(AndroidApkInspector(application, logger), logger)
  val apkInstaller: ApkInstaller =
    AndroidApkInstaller(application, logger)
  val accessibilityChecker: AccessibilityServiceStatusChecker =
    AndroidAccessibilityServiceStatusChecker(application)
  val updateManager =
    UpdateManager(
      config = updateConfig,
      updatesDir = File(application.filesDir, AndroidApkInstaller.UPDATES_DIR_NAME),
      releaseRepository = releaseRepository,
      apkDownloader = apkDownloader,
      apkVerifier = apkVerifier,
      apkInstaller = apkInstaller,
      accessibilityChecker = accessibilityChecker,
      logger = logger,
      scope = appScope,
    )

  val coordinator =
    ConnectionCoordinator(
      wifiMonitor = networkInspector,
      connectivityChecker = connectivityChecker,
      portalGateway = NautaClientPortalGateway(nautaClient),
      settingsStore = settingsStore,
      credentialStore = credentialStore,
      sessionTracker = sessionTracker,
      logger = logger,
      scope = appScope,
      directInternetProbe = { cfg -> internetChecker.check(cfg) },
      onAlert = { alert -> notifier.postAlert(alert) },
    ).apply {
      startObserving()
    }

  companion object {
    const val CREDENTIALS_FILE_NAME = "nauta_credentials.enc"
  }
}

class NautaGuardianApplication : Application() {
  lateinit var container: NautaGuardianAppContainer
    private set

  override fun onCreate() {
    super.onCreate()
    container = NautaGuardianAppContainer(this)
  }
}
