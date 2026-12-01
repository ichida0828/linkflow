package app.linkflow.android

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.FileReceiver
import app.linkflow.android.data.MediaRepository
import app.linkflow.android.data.NetworkMonitor
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.TlsHelper
import app.linkflow.android.service.LinkFlowService

/**
 * アプリ全体の共有コンポーネントを保持する Application クラス。
 */
class LinkFlowApp : Application() {

    lateinit var authStore: AuthStore
        private set
    lateinit var networkMonitor: NetworkMonitor
        private set
    lateinit var mediaRepository: MediaRepository
        private set
    lateinit var fileReceiver: FileReceiver
        private set
    lateinit var pcClient: PcClient
        private set

    val tlsIdentity: TlsHelper.DeviceTlsIdentity by lazy {
        TlsHelper.loadOrCreateIdentity(this)
    }

    override fun onCreate() {
        super.onCreate()
        authStore = AuthStore(this)
        networkMonitor = NetworkMonitor(this)
        mediaRepository = MediaRepository(this)
        fileReceiver = FileReceiver(this)
        pcClient = PcClient(
            authStore = authStore,
            networkMonitor = networkMonitor,
            tlsIdentityProvider = { tlsIdentity },
            onOpenUrlFromPc = { url -> openUrlOnDevice(url) },
        )
    }

    fun openUrlOnDevice(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            startActivity(intent)
        }
    }

    fun syncForegroundServiceState() {
        val serviceIntent = Intent(this, LinkFlowService::class.java)
        if (authStore.serviceEnabled) {
            runCatching {
                ContextCompat.startForegroundService(this, serviceIntent)
            }
        } else {
            stopService(serviceIntent)
        }
    }
}
