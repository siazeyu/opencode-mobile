package dev.opencode.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.SecureRandom

/**
 * Owns the guest runtime process (proot + Ubuntu + OpenChamber).
 *
 * The service is started when the UI opens and keeps the agent alive while the
 * app is in the background, with a persistent notification that can stop it.
 */
class RuntimeService : Service() {

    @Volatile
    private var process: Process? = null

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var stopping = false

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var lastDnsRefresh = 0L

    private val prefs by lazy { Prefs(this) }
    private val launcher by lazy { ProotLauncher(this) }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // Long model streams are the most fragile part of a phone-hosted agent:
        // the CPU may be suspended and Android may switch DNS servers under us
        // when the screen turns off or the phone moves between Wi-Fi/cellular.
        acquireLocks()
        watchNetwork()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRuntime()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_RESTART -> {
                startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.status_starting)))
                // Stop + join off the main thread; proot may need a moment to die.
                Thread {
                    stopRuntime()
                    startWorker(force = true)
                }.start()
                return START_STICKY
            }
        }

        startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.status_starting)))
        startWorker()
        return START_STICKY
    }

    override fun onDestroy() {
        stopRuntime()
        releaseLocks()
        unwatchNetwork()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    // ---- keep the stream alive ----

    private fun acquireLocks() {
        if (wakeLock == null) {
            wakeLock = runCatching {
                getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:runtime")
                    ?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }.getOrNull()
        }
        if (wifiLock == null) {
            wifiLock = runCatching {
                applicationContext.getSystemService(WifiManager::class.java)
                    ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "$packageName:runtime")
                    ?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }.getOrNull()
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.release() }
        wakeLock = null
        runCatching { wifiLock?.release() }
        wifiLock = null
    }

    /**
     * Android rewrites the resolver whenever the default network changes; the
     * guest keeps its own /etc/resolv.conf, so copy the new servers across as
     * soon as the switch happens. Without this a phone that moved from Wi-Fi to
     * cellular keeps querying the old DNS and model requests fail mid-stream.
     */
    private fun watchNetwork() {
        if (networkCallback != null) return
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refreshGuestDns()

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities
            ) {
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    refreshGuestDns()
                }
            }
        }
        runCatching { manager.registerDefaultNetworkCallback(callback) }
            .onSuccess { networkCallback = callback }
    }

    private fun unwatchNetwork() {
        val callback = networkCallback ?: return
        networkCallback = null
        runCatching {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback)
        }
    }

    /** Cheap and idempotent; throttled because callbacks can fire in bursts. */
    private fun refreshGuestDns() {
        val now = System.currentTimeMillis()
        if (now - lastDnsRefresh < DNS_REFRESH_INTERVAL_MS) return
        lastDnsRefresh = now
        Thread {
            runCatching { RuntimeInstaller(this).refreshNetwork() }
        }.apply { isDaemon = true }.start()
    }

    private fun startWorker(force: Boolean = false) {
        synchronized(this) {
            val current = worker
            if (current != null && current.isAlive) {
                if (!force) return
                runCatching { current.join(5000) }
                if (current.isAlive) return // never stack a second runtime
            }
            stopping = false
            worker = Thread({ runRuntime() }, "runtime-supervisor").also { it.start() }
        }
    }

    private fun runRuntime() {
        try {
            val installer = RuntimeInstaller(this)
            RuntimeState.update(RuntimeState.Phase.INSTALLING, getString(R.string.status_preparing))
            installer.ensure { message ->
                RuntimeState.update(RuntimeState.Phase.INSTALLING, message)
                updateNotification(message)
            }

            // The resolver must follow the phone's current network.
            installer.refreshNetwork()

            var port = prefs.port
            val password = prefs.password

            // A previous service instance may still own a healthy server, but a
            // random loopback port can also belong to some other app: only reuse
            // it when /health proves it is OpenChamber.
            if (isServerUp(port)) {
                if (isOpenChamber(port)) {
                    markReady(port)
                    return
                }
                port = rerollPort()
            }

            RuntimeState.update(RuntimeState.Phase.STARTING, getString(R.string.status_starting))
            updateNotification(getString(R.string.status_starting))

            val logFile = logFile()
            val builder = ProcessBuilder(launcher.command(port, password))
            builder.directory(filesDir)
            builder.redirectErrorStream(true)
            builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
            builder.environment().apply {
                clear()
                putAll(launcher.environment(port, password))
            }

            val started = builder.start()
            process = started

            val deadline = System.currentTimeMillis() + STARTUP_TIMEOUT_MS
            var ready = false
            while (System.currentTimeMillis() < deadline) {
                if (!started.isAlive) break
                if (isServerUp(port)) {
                    ready = true
                    break
                }
                Thread.sleep(400)
            }

            if (ready) {
                markReady(port)
            } else if (started.isAlive) {
                fail("启动超时，请查看日志：${logFile.absolutePath}")
                process = null
                runCatching { started.destroyForcibly() }
                return
            }

            val exit = started.waitFor()
            if (!stopping) {
                fail("运行时已退出（code=$exit），日志：${logFile.absolutePath}")
            }
        } catch (t: Throwable) {
            fail(t.message ?: t.javaClass.simpleName)
        }
    }

    private fun markReady(port: Int) {
        val url = "http://127.0.0.1:$port/"
        RuntimeState.update(RuntimeState.Phase.READY, url)
        updateNotification(getString(R.string.status_ready))
    }

    private fun fail(message: String) {
        RuntimeState.update(RuntimeState.Phase.ERROR, message)
        updateNotification(getString(R.string.status_error))
    }

    private fun stopRuntime() {
        stopping = true
        val p = process ?: return
        process = null
        runCatching {
            p.destroy()
            if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly()
        }
    }

    private fun isServerUp(port: Int): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 300)
            true
        }
    }.getOrDefault(false)

    /** Distinguishes our UI from an unrelated app that happens to hold the port. */
    private fun isOpenChamber(port: Int): Boolean = runCatching {
        val connection = URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection
        connection.connectTimeout = 800
        connection.readTimeout = 800
        connection.requestMethod = "GET"
        try {
            if (connection.responseCode != 200) return@runCatching false
            connection.inputStream.bufferedReader().use { it.readText() }
                .contains("openchamberVersion")
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)

    private fun rerollPort(): Int {
        val current = prefs.port
        repeat(16) {
            val candidate = 30000 + SecureRandom().nextInt(15000)
            if (candidate != current && !isServerUp(candidate)) {
                prefs.port = candidate
                return candidate
            }
        }
        return current
    }

    private fun logFile(): File {
        val dir = File(filesDir, "logs").apply { mkdirs() }
        val file = File(dir, "runtime.log")
        if (file.length() > MAX_LOG_BYTES) file.delete()
        return file
    }

    // ---- notification ----

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_runtime),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.channel_runtime_desc)
                setShowBadge(false)
            }
        )
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, RuntimeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
        return builder
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(0, getString(R.string.stop), stop)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        const val ACTION_STOP = "dev.opencode.mobile.STOP_RUNTIME"
        const val ACTION_RESTART = "dev.opencode.mobile.RESTART_RUNTIME"
        private const val CHANNEL_ID = "runtime"
        private const val NOTIFICATION_ID = 1001
        private const val STARTUP_TIMEOUT_MS = 180_000L
        private const val MAX_LOG_BYTES = 2L * 1024 * 1024
        private const val DNS_REFRESH_INTERVAL_MS = 3_000L

        fun start(context: Context) {
            val intent = Intent(context, RuntimeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun restart(context: Context) {
            val intent = Intent(context, RuntimeService::class.java).setAction(ACTION_RESTART)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RuntimeService::class.java))
        }
    }
}
