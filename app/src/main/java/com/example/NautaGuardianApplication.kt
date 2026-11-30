package com.example

import android.app.Application
import com.example.android.network.NetworkInspector
import com.example.android.network.PortalAwareDns
import com.example.android.notifications.GuardianNotifier
import com.example.android.security.AndroidKeystoreCipher
import com.example.android.storage.DataStoreSettingsStore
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
  val internetChecker = InternetChecker(internetEngine, logger)
  val connectivityChecker = ConnectivityChecker(internetChecker, logger)
  val nautaClient = NautaClient(portalEngine, internetChecker, logger)
  val sessionTracker = SessionTracker()
  val notifier = GuardianNotifier(application)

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
