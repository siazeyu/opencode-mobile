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
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Owns the guest runtime process (proot + Ubuntu + OpenChamber).
 *
 * The service is started when the UI opens and keeps the agent alive while the
 * app is in the background, with a persistent notification that can stop it.
 */
class RuntimeService : Service() {

    @Volatile
    private var process: Process? = null

    /**
     * proot adopted from a previous app process. Android kills the app but not
     * its child proot, so the replacement service has no [Process] handle for
     * it; the pid is what makes Stop work again.
     */
    @Volatile
    private var orphanPid: Int? = null

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var stopping = false

    @Volatile
    private var destroyed = false

    /**
     * Bumped for every start and stop. A worker or orphan monitor captures the
     * value it was created with and exits once it changes, so a restart cannot
     * leave an old monitor reporting the previous runtime as stopped.
     */
    private val generation = AtomicInteger(0)

    /**
     * True while the rootfs is being deleted or re-extracted. DNS refreshes are
     * dropped during that window: writing into a tree that is being replaced
     * would race the extractor for the same paths.
     */
    @Volatile
    private var installing = false

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var lastDnsRefresh = 0L

    private val prefs by lazy { Prefs(this) }
    private val launcher by lazy { ProotLauncher(this) }

    /**
     * The rootfs path is in the proot command line (`-r <rootfs>`) and, unlike
     * nativeLibraryDir, does not change when the APK is updated: an orphan left
     * by the previous version must still be recognized and stopped.
     */
    private val prootMarker: String by lazy {
        File(filesDir, "runtime/rootfs").absolutePath
    }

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
                // Stop + join off the main thread; proot may need a moment to
                // die. The blocking variant waits for the old proot and any
                // adopted orphan to disappear, otherwise the new worker could
                // adopt the runtime that is still shutting down.
                Thread {
                    stopRuntime(join = true)
                    startWorker(force = true)
                }.start()
                return START_STICKY
            }
        }

        // Opening the app again must not overwrite "ready" with "starting": the
        // worker is already alive, so nothing would replace that text.
        val text = when (RuntimeState.phase) {
            RuntimeState.Phase.READY -> getString(R.string.status_ready)
            RuntimeState.Phase.ERROR -> getString(R.string.status_error)
            else -> getString(R.string.status_starting)
        }
        startForeground(NOTIFICATION_ID, buildNotification(text))
        startWorker()
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        stopRuntime()
        releaseLocks()
        unwatchNetwork()
        stopForeground(STOP_FOREGROUND_REMOVE)
        // The UI keeps showing the last page when the runtime is stopped from
        // the notification; tell it so it can offer a retry.
        if (RuntimeState.phase != RuntimeState.Phase.ERROR &&
            RuntimeState.phase != RuntimeState.Phase.IDLE
        ) {
            RuntimeState.update(RuntimeState.Phase.ERROR, getString(R.string.status_stopped))
        }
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
        // The rootfs is being deleted/re-extracted; writing into it now would
        // race the extractor. ensure() refreshes the resolver itself once done.
        if (installing) return
        val now = System.currentTimeMillis()
        if (now - lastDnsRefresh < DNS_REFRESH_INTERVAL_MS) return
        lastDnsRefresh = now
        Thread {
            if (installing) return@Thread
            runCatching { RuntimeInstaller(this).refreshNetwork() }
        }.apply { isDaemon = true }.start()
    }

    private fun startWorker(force: Boolean = false) {
        synchronized(this) {
            if (destroyed) return
            // An adopted runtime has no worker thread; its monitor owns the
            // lifecycle. Starting another worker would adopt it a second time
            // and stack monitor threads. A forced restart clears orphanPid in
            // stopRuntime() before it gets here.
            if (!force && orphanPid != null) return
            val current = worker
            if (current != null && current.isAlive) {
                if (!force) return
                // Cancel whatever it is doing (install or waiting for the
                // server) and give proot a moment to die before starting the
                // replacement; stacking two runtimes would fight over the port.
                current.interrupt()
                runCatching { current.join(STOP_JOIN_MS) }
                if (current.isAlive) {
                    // A non-interruptible step (a large delete, a blocked asset
                    // read) is still running. Starting a second proot now would
                    // fight over the port, so wait for it in the background
                    // instead of leaving the runtime dead.
                    Thread({
                        runCatching { current.join() }
                        startWorker()
                    }, "runtime-restart-wait").apply { isDaemon = true }.start()
                    return
                }
            }
            stopping = false
            generation.incrementAndGet()
            worker = Thread({ runRuntime() }, "runtime-supervisor").also { it.start() }
        }
    }

    private fun runRuntime() {
        try {
            acquireLocks()
            val installer = RuntimeInstaller(this)
            RuntimeState.update(RuntimeState.Phase.INSTALLING, getString(R.string.status_preparing))
            // A proot left behind by a previous app process still owns the
            // rootfs. Kill it before ensure() deletes/re-extracts that tree,
            // otherwise the delete can fail or corrupt the live runtime.
            if (!installer.isReady()) {
                findOrphanRuntimes().forEach { terminateRuntimeProcess(it) }
            }
            installing = true
            try {
                installer.ensure(
                    onProgress = { message ->
                        RuntimeState.update(RuntimeState.Phase.INSTALLING, message)
                        updateNotification(message)
                    },
                    isCancelled = { stopping || Thread.currentThread().isInterrupted }
                )
            } finally {
                installing = false
            }
            if (stopping) return

            // The resolver must follow the phone's current network.
            installer.refreshNetwork()
            if (stopping) return

            var port = prefs.port
            val password = prefs.password

            // A previous service instance may still own a healthy server, but a
            // random loopback port can also belong to some other app: only reuse
            // it when /health proves it is OpenChamber.
            val leftovers = findOrphanRuntimes()
            if (isServerUp(port)) {
                // Adopting requires a live proot: a bare node process whose
                // tracer died cannot resolve guest paths and will fail later.
                // Only adopt when exactly one proot is left: with several we
                // cannot tell which one serves the port, so kill them all and
                // start a fresh runtime instead of monitoring the wrong pid.
                if (leftovers.size == 1 && isOpenChamber(port)) {
                    val adopted = leftovers.first()
                    orphanPid = adopted
                    markReady(port)
                    startOrphanMonitor(port, generation.get())
                    return
                }
                port = rerollPort() ?: run {
                    fail(getString(R.string.status_no_port))
                    return
                }
            }
            // Any other leftover would compete with the runtime started below.
            if (leftovers.isNotEmpty()) {
                leftovers.forEach { terminateRuntimeProcess(it) }
                // A guest process may outlive its proot and keep the port for a
                // moment; wait it out, then move to another port if it stays.
                val until = System.currentTimeMillis() + ORPHAN_KILL_GRACE_MS
                while (System.currentTimeMillis() < until && isServerUp(port)) {
                    Thread.sleep(100)
                }
                if (isServerUp(port)) {
                    port = rerollPort() ?: run {
                        fail(getString(R.string.status_no_port))
                        return
                    }
                }
            }

            RuntimeState.update(RuntimeState.Phase.STARTING, getString(R.string.status_starting))
            updateNotification(getString(R.string.status_starting))

            val logFile = logFile()
            val builder = ProcessBuilder(launcher.command(port, password))
            builder.directory(filesDir)
            builder.redirectErrorStream(true)
            builder.environment().apply {
                clear()
                putAll(launcher.environment(port, password))
            }

            // Check once more right before start: the stop button may have been
            // pressed while the runtime was installing.
            if (stopping) return
            val started = builder.start()
            process = started
            if (stopping) {
                process = null
                runCatching { started.destroyForcibly() }
                return
            }
            startLogPump(started.inputStream, logFile)

            val deadline = System.currentTimeMillis() + STARTUP_TIMEOUT_MS
            var ready = false
            while (System.currentTimeMillis() < deadline) {
                if (stopping || !started.isAlive) break
                // A bare listening socket is not enough: another app may have
                // grabbed the port while proot was starting.
                if (isServerUp(port) && isOpenChamber(port)) {
                    ready = true
                    break
                }
                Thread.sleep(400)
            }

            if (stopping) {
                process = null
                runCatching { started.destroyForcibly() }
                return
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
        } catch (e: CancellationException) {
            // Normal stop while the runtime was still being installed.
        } catch (e: InterruptedException) {
            // Normal stop while waiting for the server.
            Thread.currentThread().interrupt()
        } catch (t: Throwable) {
            if (!stopping) fail(t.message ?: t.javaClass.simpleName)
        } finally {
            // An unexpected exit must not leave a started proot behind with no
            // worker to watch it. A READY runtime keeps running (waitFor blocks
            // until it exits or the service stops it).
            if (!stopping && RuntimeState.phase != RuntimeState.Phase.READY) {
                process?.let { runCatching { it.destroyForcibly() } }
                process = null
            }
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
        // Nothing is running any more; keeping the CPU/Wi-Fi awake would only
        // drain the battery until the user retries.
        releaseLocks()
    }

    /**
     * @param join true when a background thread is about to start a
     *   replacement: wait for the old proot and any adopted orphan to
     *   disappear. The default is non-blocking, so the notification's Stop
     *   action and onDestroy() cannot stall the main thread.
     */
    private fun stopRuntime(join: Boolean = false) {
        stopping = true
        generation.incrementAndGet()
        val current = worker
        if (current != null && current !== Thread.currentThread()) {
            runCatching { current.interrupt() }
        }
        val p = process
        process = null
        if (p != null) {
            runCatching { p.destroy() }
            if (join) {
                runCatching { if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly() }
            } else {
                Thread({
                    runCatching { if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly() }
                }, "runtime-stop").apply { isDaemon = true }.start()
            }
        }
        // An adopted runtime has no Process handle; kill it by pid.
        val adopted = orphanPid
        orphanPid = null
        if (join) {
            adopted?.let { terminateRuntimeProcess(it) }
        } else {
            killOrphanRuntime(adopted)
        }
    }

    /**
     * proot keeps running when Android kills the app process, and the new
     * service instance cannot reach it through a Process handle. Find it by
     * looking for our rootfs in the command line of this uid's /proc entries.
     */
    private fun findOrphanRuntimes(): List<Int> = runCatching {
        val self = android.os.Process.myPid()
        File("/proc").listFiles()
            ?.mapNotNull { entry ->
                val pid = entry.name.toIntOrNull() ?: return@mapNotNull null
                if (pid == self) null else pid.takeIf { isRuntimeProcess(it) }
            }
            ?.sorted()
            ?: emptyList()
    }.getOrDefault(emptyList())

    /**
     * Guards against signalling a recycled pid. Both the rootfs and the entry
     * point must be exact command-line arguments: the floating debug terminal
     * also runs proot against the same rootfs, and its `bash -lc ...` argument
     * may even contain the entry-point path as text.
     */
    private fun isRuntimeProcess(pid: Int): Boolean = runCatching {
        val args = File("/proc/$pid/cmdline")
            .readBytes()
            .toString(Charsets.UTF_8)
            .split('\u0000')
        args.contains(prootMarker) && args.contains(ProotLauncher.RUNTIME_ENTRYPOINT)
    }.getOrDefault(false)

    /**
     * Stops one orphan and waits for it to disappear. SIGTERM lets proot's
     * --kill-on-exit take the guest processes with it; SIGKILL is only the
     * fallback after a short grace period.
     */
    private fun terminateRuntimeProcess(pid: Int) {
        if (!isRuntimeProcess(pid)) return
        runCatching { android.os.Process.sendSignal(pid, 15) }
        val deadline = System.currentTimeMillis() + ORPHAN_KILL_GRACE_MS
        while (System.currentTimeMillis() < deadline && isRuntimeProcess(pid)) {
            try {
                Thread.sleep(50)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
        if (!isRuntimeProcess(pid)) return
        runCatching { android.os.Process.sendSignal(pid, 9) }
        val hard = System.currentTimeMillis() + 1_000
        while (System.currentTimeMillis() < hard && isRuntimeProcess(pid)) {
            try {
                Thread.sleep(50)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    /** Fire-and-forget variant for onDestroy, where blocking is not acceptable. */
    private fun killOrphanRuntime(pid: Int?) {
        if (pid == null || !isRuntimeProcess(pid)) return
        Thread({ terminateRuntimeProcess(pid) }, "runtime-orphan-kill")
            .apply { isDaemon = true }
            .start()
    }

    /**
     * An adopted proot has no [Process] handle, so nothing notices when it
     * dies. Poll the health endpoint and surface an error so the UI can retry.
     *
     * The monitor is bound to the generation and port it was created for: a
     * restart bumps the generation and may pick another port, and without that
     * check an old monitor would report the new, healthy runtime as stopped.
     */
    private fun startOrphanMonitor(port: Int, generationAtStart: Int) {
        Thread({
            var healthy = true
            var downSince = 0L
            fun stillMine(): Boolean = !stopping && !destroyed &&
                generation.get() == generationAtStart && prefs.port == port
            while (stillMine()) {
                try {
                    Thread.sleep(ORPHAN_MONITOR_MS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (!stillMine()) return@Thread
                // The proot is what owns the whole guest. A server that is
                // temporarily gone (the supervisor restarts it after an in-app
                // update) is not a dead runtime, so only give up when the
                // tracer itself disappears, or when the restart never finishes.
                val pid = orphanPid
                if (pid == null || !isRuntimeProcess(pid)) {
                    orphanPid = null
                    fail(getString(R.string.status_stopped))
                    return@Thread
                }
                if (isServerUp(port) && isOpenChamber(port)) {
                    downSince = 0L
                    if (!healthy) {
                        healthy = true
                        markReady(port)
                    }
                } else {
                    val now = System.currentTimeMillis()
                    if (healthy) {
                        healthy = false
                        downSince = now
                        RuntimeState.update(RuntimeState.Phase.STARTING, getString(R.string.status_restarting))
                        updateNotification(getString(R.string.status_restarting))
                    } else if (now - downSince > RESTART_TIMEOUT_MS) {
                        // The supervisor keeps retrying, but a server that
                        // never comes back should surface an error instead of
                        // leaving the splash on "restarting" forever.
                        fail(getString(R.string.status_stopped))
                        return@Thread
                    }
                }
            }
        }, "runtime-orphan-monitor").apply { isDaemon = true }.start()
    }

    /**
     * Copies proot/OpenChamber output into the log file and rotates it when it
     * grows too large. A direct `redirectOutput(appendTo)` would keep writing at
     * the old offset after a truncate, producing a sparse file.
     */
    private fun startLogPump(source: InputStream, logFile: File) {
        Thread({
            try {
                var written = 0L
                var sink = openLog(logFile)
                val buffer = ByteArray(LOG_BUFFER_BYTES)
                while (true) {
                    val n = source.read(buffer)
                    if (n < 0) break
                    sink.write(buffer, 0, n)
                    sink.flush()
                    written += n
                    if (written >= MAX_LOG_BYTES) {
                        sink.close()
                        rotateLog(logFile)
                        sink = openLog(logFile)
                        written = 0L
                    }
                }
                sink.close()
            } catch (_: Throwable) {
                // The process died or the service is stopping; nothing to copy.
            } finally {
                runCatching { source.close() }
            }
        }, "runtime-log").apply { isDaemon = true }.start()
    }

    private fun openLog(file: File): BufferedOutputStream =
        BufferedOutputStream(FileOutputStream(file, false), LOG_BUFFER_BYTES)

    private fun rotateLog(logFile: File) {
        val dir = logFile.parentFile ?: return
        val previous = File(dir, "runtime.log.1")
        runCatching { previous.delete() }
        runCatching { logFile.renameTo(previous) }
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

    private fun rerollPort(): Int? {
        val current = prefs.port
        repeat(16) {
            val candidate = 30000 + SecureRandom().nextInt(15000)
            if (candidate != current && !isServerUp(candidate)) {
                prefs.port = candidate
                return candidate
            }
        }
        // Every candidate is occupied. Reusing the known-busy port would only
        // turn into a startup timeout, so let the caller report the failure.
        return null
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
        private const val STOP_JOIN_MS = 5_000L
        private const val ORPHAN_KILL_GRACE_MS = 2_000L
        private const val ORPHAN_MONITOR_MS = 5_000L
        private const val RESTART_TIMEOUT_MS = 10 * 60_000L
        private const val MAX_LOG_BYTES = 4L * 1024 * 1024
        private const val LOG_BUFFER_BYTES = 64 * 1024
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
