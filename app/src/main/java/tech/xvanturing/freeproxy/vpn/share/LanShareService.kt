package tech.xvanturing.freeproxy.vpn.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import tech.xvanturing.freeproxy.AppContainer
import tech.xvanturing.freeproxy.R
import tech.xvanturing.freeproxy.ui.MainActivity
import tech.xvanturing.freeproxy.util.formatBytes
import tech.xvanturing.freeproxy.vpn.VpnControlReceiver
import tech.xvanturing.freeproxy.vpn.VpnStateHolder
import tech.xvanturing.freeproxy.vpn.log.LogLevel
import tech.xvanturing.freeproxy.vpn.log.TunnelLog
import java.net.InetSocketAddress

/**
 * 独立运行的局域网代理共享前台服务。
 *
 * 与 [tech.xvanturing.freeproxy.vpn.FreeProxyVpnService] 不同，它不建立 Android VpnService，
 * 因此不会顶掉手机上正在运行的其他 VPN 应用；收到的局域网请求直接经系统默认网络转发
 * （手机开启了其他 VPN 时即自动走该 VPN 隧道）。
 */
class LanShareService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connector = DirectConnector()
    private val serverLock = Any()

    private var server: LanProxyServer? = null
    private var shareJob: Job? = null
    private var notificationJob: Job? = null
    private var stopped = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        synchronized(activeLock) { activeInstance = this }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSharing()
            return START_NOT_STICKY
        }

        // startForegroundService 启动后必须立即进入前台，即使随后决定退出
        enterForeground(port = LanShareStateHolder.state.value.port)

        if (VpnStateHolder.state.value.isActive) {
            Log.i(TAG, "FreeProxy VPN 运行中，跳过独立共享")
            stopSharing()
            return START_NOT_STICKY
        }

        startSharing()
        return START_STICKY
    }

    override fun onDestroy() {
        stopServerLocked()
        synchronized(activeLock) {
            if (activeInstance === this) activeInstance = null
        }
        if (LanShareStateHolder.state.value.status != LanShareStatus.ERROR) {
            LanShareStateHolder.onStopped()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startSharing() {
        synchronized(serverLock) {
            if (shareJob?.isActive == true) return
            stopped = false
            shareJob = serviceScope.launch {
                AppContainer.proxyRepository.settings
                    .map { settings ->
                        LanShareConfig(
                            port = settings.lanSharePort,
                            username = settings.lanShareUsername,
                            password = settings.lanSharePassword,
                        )
                    }
                    .distinctUntilChanged()
                    .collectLatest { config ->
                        val next = LanProxyServer(config, connector::connect, serverEvents)
                        val started = synchronized(serverLock) {
                            if (stopped || !isActive) return@collectLatest
                            runCatching { next.start() }.onSuccess { server = next }
                        }
                        started.onFailure { error ->
                            val message = getString(
                                R.string.lan_share_start_failed,
                                config.port,
                                error.message.orEmpty(),
                            )
                            Log.w(TAG, message)
                            TunnelLog.service("LAN_SHARE_DIRECT :${config.port} ${error.message}", LogLevel.FAILURE)
                            LanShareStateHolder.onError(message)
                            stopSharing()
                            return@collectLatest
                        }

                        if (LanShareStateHolder.state.value.isRunning) {
                            LanShareStateHolder.onPortChanged(config.port)
                        } else {
                            LanShareStateHolder.onStarted(config.port)
                        }
                        TunnelLog.service("LAN_SHARE_DIRECT :${config.port}", LogLevel.SUCCESS)
                        updateNotificationNow()
                        startNotificationUpdates()

                        try {
                            awaitCancellation()
                        } finally {
                            synchronized(serverLock) {
                                if (server === next) server = null
                            }
                            next.close()
                        }
                    }
            }
        }
    }

    private fun stopSharing() {
        val wasRunning = stopServerLocked()
        if (wasRunning) TunnelLog.service("LAN_SHARE_DIRECT_STOPPED")
        if (LanShareStateHolder.state.value.status != LanShareStatus.ERROR) {
            LanShareStateHolder.onStopped()
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** 同步释放监听端口，保证切换到 FreeProxy VPN 时不会撞端口。 */
    private fun stopServerLocked(): Boolean = synchronized(serverLock) {
        stopped = true
        notificationJob?.cancel()
        notificationJob = null
        shareJob?.cancel()
        shareJob = null
        val hadServer = server != null
        server?.close()
        server = null
        hadServer
    }

    private val serverEvents = object : LanProxyServer.Events {
        override fun onUpload(bytes: Int) {
            LanShareStateHolder.uploadCounter.addAndGet(bytes.toLong())
        }

        override fun onDownload(bytes: Int) {
            LanShareStateHolder.downloadCounter.addAndGet(bytes.toLong())
        }

        override fun onConnect(target: InetSocketAddress, error: String?) {
            TunnelLog.connect(
                target = "LAN → ${target.hostString}:${target.port}",
                packageName = null,
                status = error?.take(48) ?: "OK",
                level = if (error == null) LogLevel.SUCCESS else LogLevel.FAILURE,
            )
        }
    }

    // ----------------------------------------------------------- 通知

    private fun enterForeground(port: Int) {
        ensureChannel()
        val notification = buildNotification(LanShareStateHolder.state.value.copy(port = port))
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun startNotificationUpdates() {
        synchronized(serverLock) {
            if (notificationJob?.isActive == true) return
            notificationJob = serviceScope.launch {
                while (isActive) {
                    delay(NOTIFICATION_INTERVAL_MS)
                    LanShareStateHolder.publishCounters()
                    val state = LanShareStateHolder.state.value
                    if (!state.isRunning) break
                    updateNotificationNow(state)
                }
            }
        }
    }

    private fun updateNotificationNow(state: LanShareState = LanShareStateHolder.state.value) {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return
        getSystemService<NotificationManager>()?.notify(NOTIFICATION_ID, buildNotification(state))
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService<NotificationManager>() ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_lan_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_lan_channel_desc)
            setShowBadge(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(state: LanShareState): Notification {
        val title = if (state.port > 0) {
            getString(R.string.notif_lan_running_title, state.port)
        } else {
            getString(R.string.notif_lan_starting_title)
        }
        val text = getString(
            R.string.notif_traffic,
            formatBytes(state.uploadBytes),
            formatBytes(state.downloadBytes),
        )

        val contentIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val stopIntent = PendingIntent.getBroadcast(
            this,
            3,
            Intent(this, VpnControlReceiver::class.java)
                .setAction(VpnControlReceiver.ACTION_STOP_LAN_SHARE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                R.drawable.ic_notification,
                getString(R.string.notif_lan_action_stop),
                stopIntent,
            )
            .build()
    }

    companion object {
        private const val TAG = "LanShareService"
        private const val CHANNEL_ID = "lan_share"
        private const val NOTIFICATION_ID = 1002
        private const val NOTIFICATION_INTERVAL_MS = 2_000L

        const val ACTION_START = "tech.xvanturing.freeproxy.action.LAN_SHARE_START"
        const val ACTION_STOP = "tech.xvanturing.freeproxy.action.LAN_SHARE_STOP"

        private val activeLock = Any()

        @Volatile
        private var activeInstance: LanShareService? = null

        fun start(context: Context) {
            val intent = Intent(context, LanShareService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            stopImmediately(context)
        }

        /** 同步关闭监听端口并停止服务，避免与随后启动的 VPN 共享抢端口。 */
        fun stopImmediately(context: Context) {
            val instance = synchronized(activeLock) { activeInstance }
            val hadServer = instance?.stopServerLocked() ?: false
            if (hadServer) TunnelLog.service("LAN_SHARE_DIRECT_STOPPED")
            if (instance != null || LanShareStateHolder.state.value.isRunning) {
                LanShareStateHolder.onStopped()
                context.stopService(Intent(context, LanShareService::class.java))
            }
        }
    }
}
