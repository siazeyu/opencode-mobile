package dev.opencode.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Hosts the OpenChamber web UI.
 *
 * The WebView is deliberately kept "dumb": no layout or font-size rewriting.
 * OpenChamber already handles the soft keyboard through visualViewport and CSS
 * variables, so the terminal no longer oscillates between compact and full
 * layouts when the IME opens in landscape.
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var overlay: View
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var pageProgress: ProgressBar
    private lateinit var retry: Button
    private lateinit var root: FrameLayout
    private lateinit var floating: FloatingMenu

    private val prefs by lazy { Prefs(this) }
    private val mounts by lazy { MountStore(this) }
    private val systemMonitor by lazy { SystemMonitor(this) }
    private var speechBridge: SpeechBridge? = null

    private var monitorPanel: MonitorPanel? = null
    private var monitorScrim: View? = null
    private var terminalPanel: TerminalPanel? = null
    private var terminalScrim: View? = null
    private var terminalLayoutListener: View.OnLayoutChangeListener? = null
    private var updatePanel: UpdatePanel? = null
    private var updateScrim: View? = null

    /** Keeps the daily automatic lookup from running again in the same process. */
    private var autoUpdateCheckScheduled = false
    private val monitorHandler = Handler(Looper.getMainLooper())
    private val monitorTick = object : Runnable {
        override fun run() {
            monitorPanel?.refresh()
            monitorHandler.postDelayed(this, 1_000L)
        }
    }

    /**
     * Capability token for the speech bridge. addJavascriptInterface exposes the
     * object to every frame, so an external iframe could otherwise call it
     * directly. Only the injected main-document shim learns this value; a
     * cross-origin frame cannot read it.
     */
    private val speechToken: String =
        java.util.UUID.randomUUID().toString().replace("-", "")

    @Volatile
    private var loaded = false

    @Volatile
    private var pageShown = false

    /** Bumped on every main-frame navigation so a stale first-paint poll stops. */
    private var paintWatch = 0
    private var paintingFor = -1

    /** Set when the runtime restarts, so READY reloads instead of leaving a dead page. */
    @Volatile
    private var pageStale = false

    @Volatile
    private var currentUrl: String? = null
    private var loadRetries = 0
    private var loginRetries = 0
    private var lastRecoveryAt = 0L
    private var awaitingStorage = false

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermissionRequest: PermissionRequest? = null
    private var pendingSpeechId: String? = null
    private var pendingSpeechLang: String? = null

    @Volatile
    private var runtimeStarted = false

    private val stateListener: (RuntimeState.Phase, String) -> Unit = { phase, message ->
        runOnUiThread {
            render(phase, message)
            // The debug console only needs to react when the guest becomes
            // usable; install-progress ticks must not touch the disk on the UI
            // thread.
            if (phase == RuntimeState.Phase.READY) terminalPanel?.refreshRuntime()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        overlay = findViewById(R.id.overlay)
        status = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        pageProgress = findViewById(R.id.page_progress)
        retry = findViewById(R.id.retry)
        root = findViewById(R.id.root)

        configureWebView()
        pruneStaleUpdateDownload()
        floating = FloatingMenu(
            this,
            root,
            listOf(
                FloatingMenu.Action(getString(R.string.fab_terminal)) { toggleTerminal() },
                FloatingMenu.Action(getString(R.string.fab_monitor)) { toggleMonitor() },
                FloatingMenu.Action(getString(R.string.fab_update)) { openUpdatePanel(null) },
                FloatingMenu.Action(getString(R.string.fab_mounts)) { showMounts() },
                FloatingMenu.Action(getString(R.string.fab_permissions)) { showPermissions() },
                FloatingMenu.Action(getString(R.string.fab_logs)) { showLogs() },
                FloatingMenu.Action(getString(R.string.fab_reload)) { reloadUi() },
                FloatingMenu.Action(getString(R.string.fab_restart)) { RuntimeService.restart(this) },
                FloatingMenu.Action(getString(R.string.fab_exit)) { confirmExit() }
            )
        )

        retry.setOnClickListener {
            loaded = false
            pageShown = false
            pageStale = false
            render(RuntimeState.Phase.INSTALLING, getString(R.string.status_preparing))
            RuntimeService.restart(this)
        }

        RuntimeState.addListener(stateListener)
        render(RuntimeState.phase, RuntimeState.message)

        // Ask for shared storage before the guest starts, because the bind mount
        // is decided when proot is launched.
        if (shouldAskForStorage()) {
            askForStorage()
        } else {
            startRuntime()
        }
    }

    /**
     * True on the first launch and once more after a plain denial. A permanent
     * denial is respected: the runtime starts without /sdcard and the user can
     * still grant it from the system settings (picked up in onResume).
     */
    private fun shouldAskForStorage(): Boolean {
        if (StorageAccess.hasPermission(this)) return false
        if (!prefs.storageAsked) return true
        return shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) {
            webView.onResume()
            webView.resumeTimers()
        }
        if (monitorPanel != null) {
            monitorHandler.removeCallbacks(monitorTick)
            monitorHandler.post(monitorTick)
        }
        if (prefs.updateAwaitingInstall) resumePendingInstall()

        // The user may have granted storage from the system settings and come
        // back before the runtime was ever started. If the permission is still
        // missing (settings was left without granting, or the system dialog was
        // dismissed), ask again instead of waiting forever on "preparing".
        if (!runtimeStarted) {
            if (awaitingStorage) return
            if (shouldAskForStorage()) askForStorage() else startRuntime()
            return
        }

        // The permission can be granted or revoked while the app sits in the
        // background; remount /sdcard so the guest matches the system state.
        // Only the permission itself counts: whether the volume is mounted at
        // this instant can flap (media scan, boot) and would restart the whole
        // runtime on every resume, which is exactly what makes the WebView
        // flash black and lose its state.
        if (StorageAccess.hasPermission(this) != prefs.storageMounted) {
            prefs.storageMounted = StorageAccess.hasPermission(this)
            RuntimeService.restart(this)
        }
    }

    override fun onPause() {
        // The terminal polls the server continuously; stopping its timers while
        // the app is in the background avoids waking the CPU for a page nobody
        // is looking at. onResume() reverses this. Only pause once the page is
        // on screen, so a load started during the transition is not held back.
        if (::webView.isInitialized && pageShown) {
            webView.onPause()
            webView.pauseTimers()
        }
        if (monitorPanel != null) monitorHandler.removeCallbacks(monitorTick)
        super.onPause()
    }

    private fun storageExpected(): Boolean = StorageAccess.hasPermission(this)

    private fun startRuntime() {
        if (runtimeStarted) return
        runtimeStarted = true
        prefs.storageMounted = storageExpected()
        RuntimeService.start(this)
        askForBackground()
    }

    private fun askForStorage() {
        awaitingStorage = true
        prefs.storageAsked = true
        AlertDialog.Builder(this)
            .setTitle(R.string.storage_title)
            .setMessage(R.string.storage_message)
            .setPositiveButton(R.string.allow) { _, _ ->
                requestPermissions(StorageAccess.permissions, REQUEST_STORAGE)
            }
            .setNegativeButton(R.string.later) { _, _ ->
                awaitingStorage = false
                startRuntime()
            }
            .setCancelable(false)
            .show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        if (requestCode == REQUEST_MIC) {
            val granted = grantResults.isNotEmpty() &&
                grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            val request = pendingPermissionRequest
            pendingPermissionRequest = null
            if (request != null) {
                if (granted) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    request.deny()
                }
            }
            // The native speech bridge asks for the same permission the first
            // time dictation starts, so it can continue once the user answers.
            val speechId = pendingSpeechId
            val speechLang = pendingSpeechLang
            pendingSpeechId = null
            pendingSpeechLang = null
            if (speechId != null) {
                if (granted) {
                    ensureSpeechBridge().beginRecognition(speechId, speechLang ?: "en-US")
                } else {
                    ensureSpeechBridge().onMicPermissionDenied(speechId)
                }
            }
            return
        }
        if (requestCode != REQUEST_STORAGE) {
            super.onRequestPermissionsResult(requestCode, permissions, grantResults)
            return
        }
        awaitingStorage = false
        val granted = grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        if (granted) {
            if (!runtimeStarted) {
                startRuntime()
            } else if (!prefs.storageMounted) {
                // Granted from the permissions menu after the runtime started:
                // the bind mount is decided at launch, so restart to add it.
                prefs.storageMounted = true
                RuntimeService.restart(this)
            }
        } else {
            AlertDialog.Builder(this)
                .setTitle(R.string.storage_denied_title)
                .setMessage(R.string.storage_denied_message)
                .setPositiveButton(R.string.open_settings) { _, _ -> openAppSettings() }
                .setNegativeButton(R.string.continue_without) { _, _ -> startRuntime() }
                .setCancelable(false)
                .show()
        }
    }

    /** Battery optimisation freezes background processes; ask for an exemption. */
    private fun askForBackground() {
        val power = getSystemService(PowerManager::class.java) ?: return
        if (power.isIgnoringBatteryOptimizations(packageName)) return
        AlertDialog.Builder(this)
            .setTitle(R.string.battery_title)
            .setMessage(R.string.battery_message)
            .setPositiveButton(R.string.open_settings) { _, _ -> requestBatteryExemption() }
            .setNegativeButton(R.string.later, null)
            .show()
    }

    private fun requestBatteryExemption() {
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        val opened = runCatching { startActivity(direct) }.isSuccess
        if (!opened) {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun openAppSettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }

    override fun onDestroy() {
        speechBridge?.destroy()
        speechBridge = null
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        pendingPermissionRequest?.deny()
        pendingPermissionRequest = null
        pendingSpeechId = null
        pendingSpeechLang = null
        RuntimeState.removeListener(stateListener)

        monitorHandler.removeCallbacks(monitorTick)
        monitorPanel?.let { root.removeView(it) }
        monitorPanel = null
        monitorScrim?.let { root.removeView(it) }
        monitorScrim = null

        terminalPanel?.close()
        terminalPanel?.let { root.removeView(it) }
        terminalPanel = null
        terminalScrim?.let { root.removeView(it) }
        terminalScrim = null
        terminalLayoutListener?.let { root.removeOnLayoutChangeListener(it) }
        terminalLayoutListener = null

        updatePanel?.close()
        updatePanel?.let { root.removeView(it) }
        updatePanel = null
        updateScrim?.let { root.removeView(it) }
        updateScrim = null

        // A destroyed activity must not leave its renderer and JS bridge alive:
        // the native WebView outlives the Java object and keeps the Activity
        // (and its handlers) reachable.
        if (::webView.isInitialized) {
            runCatching {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.clearHistory()
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.removeAllViews()
                webView.destroy()
            }
        }
        super.onDestroy()
    }

    /**
     * Created on first use so a session that never touches voice does not start
     * a TTS engine. The WebView JavaScript interface needs an instance, so in
     * practice this happens while configuring the view.
     */
    private fun ensureSpeechBridge(): SpeechBridge =
        speechBridge ?: SpeechBridge(this, { speechToken }) { webView }.also { speechBridge = it }

    /**
     * SpeechRecognizer needs RECORD_AUDIO even though dictation never calls
     * getUserMedia(). The bridge calls this the first time the user taps the
     * microphone; the permission result continues in onRequestPermissionsResult.
     */
    fun requestMicrophoneForSpeech(id: String, lang: String) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            ensureSpeechBridge().beginRecognition(id, lang)
            return
        }
        pendingSpeechId = id
        pendingSpeechLang = lang
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (updatePanel != null) {
            closeUpdatePanel(userDismissed = true)
            return
        }
        if (terminalPanel != null) {
            closeTerminal()
            return
        }
        if (monitorPanel != null) {
            closeMonitor()
            return
        }
        if (floating.isOpen) {
            floating.close()
            return
        }
        if (webView.canGoBack()) {
            webView.goBack()
            return
        }
        confirmExit()
    }

    // ---- exit ----

    private fun confirmExit() {
        AlertDialog.Builder(this)
            .setTitle(R.string.exit_title)
            .setMessage(R.string.exit_message)
            .setPositiveButton(R.string.exit_background) { _, _ -> finishAndRemoveTask() }
            .setNegativeButton(R.string.exit_stop) { _, _ ->
                RuntimeService.stop(this)
                finishAndRemoveTask()
            }
            .setNeutralButton(R.string.cancel, null)
            .show()
    }

    // ---- disk mapping ----

    private fun showMounts() {
        val list = mounts.all()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }

        if (list.isEmpty()) {
            content.addView(hintText(getString(R.string.mounts_empty)))
        }

        var dialog: AlertDialog? = null
        list.forEach { mount ->
            content.addView(TextView(this).apply {
                text = getString(R.string.mount_row, mount.name, mount.hostPath, mount.guestPath)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.WHITE)
                setPadding(0, dp(10), 0, 0)
            })
            content.addView(TextView(this).apply {
                text = getString(R.string.mount_remove)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.parseColor("#FF7B72"))
                setPadding(0, dp(4), 0, dp(6))
                setOnClickListener {
                    mounts.remove(mount.name)
                    dialog?.dismiss()
                    showMounts()
                    offerRuntimeRestart(R.string.mount_removed_hint)
                }
            })
        }

        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.mounts_title)
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton(R.string.mount_add) { _, _ -> pickMountFolder() }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun pickMountFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        val opened = runCatching { startActivityForResult(intent, REQUEST_MOUNT_TREE) }.isSuccess
        if (!opened) toast(R.string.mount_no_picker)
    }

    /**
     * SAF returns a tree URI; proot needs a real path. Primary storage maps to
     * /storage/emulated/0, other volumes expose their UUID as /storage/<uuid>.
     * With targetSdk 28 both are reachable through ordinary file paths once the
     * storage permission is granted.
     */
    private fun treePath(uri: Uri): String? {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        val parts = docId.split(':', limit = 2)
        val volume = parts[0]
        val relative = parts.getOrElse(1) { "" }.trim('/')
        val base = when (volume) {
            "primary", "home" -> Environment.getExternalStorageDirectory().absolutePath
            else -> "/storage/$volume"
        }
        val path = if (relative.isEmpty()) File(base) else File(base, relative)
        // Resolve ".." from a hostile document id before trusting the path, and
        // reject read-only volumes: proot binds them read-write.
        val canonical = runCatching { path.canonicalFile }.getOrNull() ?: return null
        val baseCanonical = runCatching { File(base).canonicalFile }.getOrNull() ?: return null
        val insideBase = canonical == baseCanonical ||
            canonical.path.startsWith(baseCanonical.path + File.separator)
        return canonical.takeIf {
            insideBase && it.isDirectory && it.canRead() && it.canWrite()
        }?.absolutePath
    }

    private fun askMountName(path: String) {
        val suggested = (File(path).name.ifEmpty { "disk" })
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(32)
            .ifEmpty { "disk" }

        val input = EditText(this).apply {
            setText(suggested)
            setSelection(text.length)
            setSingleLine()
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.mount_name_title)
            .setMessage(getString(R.string.mount_name_message, path))
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                when {
                    !DiskMount.isValidName(name) -> toast(R.string.mount_name_invalid)
                    mounts.all().any { it.name == name } -> toast(R.string.mount_name_taken)
                    else -> {
                        mounts.put(DiskMount(name, path))
                        offerRuntimeRestart(R.string.mount_added_hint)
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun offerRuntimeRestart(messageRes: Int) {
        AlertDialog.Builder(this)
            .setMessage(messageRes)
            .setPositiveButton(R.string.restart_now) { _, _ -> RuntimeService.restart(this) }
            .setNegativeButton(R.string.later, null)
            .show()
    }

    // ---- logs ----

    /** Tail of proot / OpenChamber output, for support without adb. */
    private fun showLogs() {
        val file = File(filesDir, "logs/runtime.log")
        val text = runCatching {
            if (file.isFile) file.readText().takeLast(LOG_TAIL_CHARS) else ""
        }.getOrDefault("")

        val body = TextView(this).apply {
            this.text = text.ifEmpty { getString(R.string.logs_empty) }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextIsSelectable(true)
            setTypeface(android.graphics.Typeface.MONOSPACE)
            setTextColor(Color.parseColor("#D0D0D0"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.logs_title)
            .setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton(R.string.close, null)
            .show()
    }

    // ---- permissions ----

    private fun showPermissions() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }

        permissionRow(
            content,
            getString(R.string.permission_storage),
            StorageAccess.hasPermission(this)
        ) { requestPermissions(StorageAccess.permissions, REQUEST_STORAGE) }

        val power = getSystemService(PowerManager::class.java)
        permissionRow(
            content,
            getString(R.string.permission_battery),
            power?.isIgnoringBatteryOptimizations(packageName) == true
        ) { requestBatteryExemption() }

        permissionRow(
            content,
            getString(R.string.permission_mic),
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
        }

        if (Build.VERSION.SDK_INT >= 33) {
            permissionRow(
                content,
                getString(R.string.permission_notifications),
                checkSelfPermission("android.permission.POST_NOTIFICATIONS") ==
                    PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(
                    arrayOf("android.permission.POST_NOTIFICATIONS"),
                    REQUEST_NOTIFICATIONS
                )
            }
        }

        content.addView(hintText(getString(R.string.permission_note)))

        AlertDialog.Builder(this)
            .setTitle(R.string.permissions_title)
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun permissionRow(
        parent: LinearLayout,
        title: String,
        granted: Boolean,
        onGrant: () -> Unit
    ) {
        parent.addView(TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.WHITE)
            setPadding(0, dp(12), 0, 0)
        })
        if (granted) {
            parent.addView(TextView(this).apply {
                text = getString(R.string.permission_granted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#7FD1A0"))
                setPadding(0, dp(2), 0, 0)
            })
        } else {
            parent.addView(TextView(this).apply {
                text = getString(R.string.permission_grant)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.parseColor("#7BC6FF"))
                setPadding(0, dp(4), 0, 0)
                setOnClickListener { onGrant() }
            })
        }
    }

    private fun hintText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(Color.parseColor("#9E9E9E"))
        setPadding(0, dp(12), 0, 0)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: Int) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun render(phase: RuntimeState.Phase, message: String) {
        when (phase) {
            RuntimeState.Phase.READY -> {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val url = message.trimEnd('/').ifBlank { currentUrl ?: return }
                when {
                    !loaded -> {
                        loaded = true
                        connect(url)
                    }
                    // The runtime came back (permission change, crash, manual
                    // restart): the page is still on screen but its socket is
                    // gone, so reload it instead of leaving a dead view.
                    pageStale || currentUrl != url -> {
                        pageStale = false
                        connect(url)
                    }
                    // Never lift the splash just because the runtime is ready:
                    // the page may still be booting, and its own loading screen
                    // is an empty dark rectangle. Only a painted page may win.
                    else -> if (pageShown) overlay.visibility = View.GONE
                }
            }

            RuntimeState.Phase.ERROR -> {
                loaded = false
                pageStale = false
                cancelPaintWatch()
                showOverlay(showError = true)
                status.text = message.ifBlank { getString(R.string.status_error) }
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            else -> {
                // The service reports INSTALLING/STARTING again on every
                // restart. Covering a page that is already visible with this
                // full-screen overlay is exactly the "black screen" users see,
                // so only show it before the first paint.
                pageStale = pageStale || pageShown
                if (!pageShown) {
                    showOverlay(showError = false)
                    status.text = message.ifBlank { getString(R.string.status_preparing) }
                }
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun showOverlay(showError: Boolean) {
        overlay.visibility = View.VISIBLE
        progress.visibility = if (showError) View.GONE else View.VISIBLE
        retry.visibility = if (showError) View.VISIBLE else View.GONE
        if (showError) pageProgress.visibility = View.GONE
    }

    /**
     * The monitor is an in-activity card rather than a dialog so it keeps the
     * same elevation and typography as the rest of the native chrome.
     */
    private fun toggleMonitor() {
        if (monitorPanel != null) {
            closeMonitor()
            return
        }
        if (terminalPanel != null) closeTerminal()
        if (updatePanel != null) closeUpdatePanel()
        if (root.width == 0) {
            root.post { if (monitorPanel == null) toggleMonitor() }
            return
        }

        val scrimView = View(this).apply {
            setBackgroundColor(0x99000000.toInt())
            setOnClickListener { closeMonitor() }
        }
        root.addView(
            scrimView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        monitorScrim = scrimView

        val panel = MonitorPanel(this, systemMonitor) { closeMonitor() }
        panel.refresh()
        val available = (root.width - dp(32)).coerceAtLeast(dp(240))
        root.addView(
            panel,
            FrameLayout.LayoutParams(
                minOf(dp(320), available),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        panel.alpha = 0f
        panel.translationY = dp(14).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(170).start()
        monitorPanel = panel

        monitorHandler.removeCallbacks(monitorTick)
        monitorHandler.post(monitorTick)
    }

    private fun closeMonitor() {
        monitorHandler.removeCallbacks(monitorTick)
        monitorScrim?.let { root.removeView(it) }
        monitorScrim = null
        val panel = monitorPanel ?: return
        monitorPanel = null
        panel.animate().alpha(0f).translationY(dp(10).toFloat()).setDuration(120)
            .withEndAction { root.removeView(panel) }
            .start()
    }

    /**
     * The native console is deliberately independent of the WebView: it can
     * inspect the guest as soon as the rootfs exists, instead of waiting for
     * OpenChamber to boot.
     */
    private fun toggleTerminal() {
        if (terminalPanel != null) {
            closeTerminal()
            return
        }
        if (root.width == 0 || root.height == 0) {
            root.post { if (terminalPanel == null) toggleTerminal() }
            return
        }
        if (monitorPanel != null) closeMonitor()
        if (updatePanel != null) closeUpdatePanel()

        val scrimView = View(this).apply {
            setBackgroundColor(0x99000000.toInt())
            setOnClickListener { closeTerminal() }
        }
        root.addView(
            scrimView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        terminalScrim = scrimView

        val panel = TerminalPanel(
            this,
            onClose = { closeTerminal() },
            isGuestReady = { RuntimeInstaller(this).isReady() }
        )
        val width = minOf(dp(440), (root.width - dp(24)).coerceAtLeast(dp(240)))
        val height = minOf(dp(520), (root.height - dp(32)).coerceAtLeast(dp(260)))
        root.addView(
            panel,
            FrameLayout.LayoutParams(width, height, Gravity.CENTER)
        )
        panel.alpha = 0f
        panel.translationY = dp(16).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(170).start()
        terminalPanel = panel

        // adjustResize shrinks the window when the keyboard opens. Keep the
        // console inside it so the input row never ends up behind the IME.
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val current = terminalPanel ?: return@OnLayoutChangeListener
            val params = current.layoutParams as? FrameLayout.LayoutParams
                ?: return@OnLayoutChangeListener
            val targetWidth = minOf(dp(440), (root.width - dp(24)).coerceAtLeast(dp(200)))
            val targetHeight = minOf(dp(520), (root.height - dp(32)).coerceAtLeast(dp(180)))
            if (params.width != targetWidth || params.height != targetHeight) {
                params.width = targetWidth
                params.height = targetHeight
                current.layoutParams = params
            }
        }
        root.addOnLayoutChangeListener(listener)
        terminalLayoutListener = listener
    }

    private fun closeTerminal() {
        terminalLayoutListener?.let { root.removeOnLayoutChangeListener(it) }
        terminalLayoutListener = null
        terminalScrim?.let { root.removeView(it) }
        terminalScrim = null
        val panel = terminalPanel ?: return
        terminalPanel = null
        panel.close()
        panel.animate().alpha(0f).translationY(dp(12).toFloat()).setDuration(120)
            .withEndAction { root.removeView(panel) }
            .start()
    }

    /**
     * A download from a previous build is useless after the user installed the
     * update through another path. Drop it instead of offering a downgrade and
     * wasting hundreds of megabytes in the app's external directory.
     */
    private fun pruneStaleUpdateDownload() {
        if (prefs.updateDownloadId < 0L) return
        val version = prefs.updateVersionName
        if (version.isNotBlank() && AppVersion.isNewer(version, BuildConfig.VERSION_NAME)) return
        UpdateDownloader(this).cancel()
    }

    /**
     * The update card is deliberately non-modal: closing it only hides the
     * progress view, and DownloadManager keeps transferring in the background.
     */
    private fun openUpdatePanel(info: UpdateInfo?, autoPrompt: Boolean = false) {
        if (updatePanel != null || isFinishing || isDestroyed) return
        if (root.width == 0 || root.height == 0) {
            root.post { openUpdatePanel(info, autoPrompt) }
            return
        }
        if (terminalPanel != null) closeTerminal()
        if (monitorPanel != null) closeMonitor()

        val scrimView = View(this).apply {
            setBackgroundColor(0x99000000.toInt())
            setOnClickListener { closeUpdatePanel(userDismissed = true) }
        }
        root.addView(
            scrimView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        updateScrim = scrimView

        val panel = UpdatePanel(
            this,
            info,
            autoPrompt,
            onClose = { closeUpdatePanel() },
            onInstall = { uri -> startInstaller(uri) }
        )
        val width = minOf(dp(440), (root.width - dp(24)).coerceAtLeast(dp(240)))
        val height = minOf(dp(500), (root.height - dp(24)).coerceAtLeast(dp(160)))
        root.addView(panel, FrameLayout.LayoutParams(width, height, Gravity.CENTER))
        panel.alpha = 0f
        panel.translationY = dp(14).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(170).start()
        updatePanel = panel
    }

    private fun closeUpdatePanel(userDismissed: Boolean = false) {
        val panel = updatePanel
        if (panel != null && userDismissed) panel.noteUserDismissed()
        updateScrim?.let { root.removeView(it) }
        updateScrim = null
        if (panel == null) return
        updatePanel = null
        panel.close()
        panel.animate().alpha(0f).translationY(dp(10).toFloat()).setDuration(120)
            .withEndAction { root.removeView(panel) }
            .start()
    }

    /**
     * The user may have granted "install unknown apps" while this activity was
     * in the background. Finish the install only if the permission is now
     * present; otherwise show why nothing happened instead of bouncing back to
     * Settings in a loop.
     */
    private fun resumePendingInstall() {
        prefs.updateAwaitingInstall = false
        if (!packageManager.canRequestPackageInstalls()) {
            toast(R.string.update_install_permission_denied)
            return
        }
        val uri = UpdateDownloader(this).installUri()
        if (uri == null) {
            toast(R.string.update_install_failed)
            return
        }
        root.post { startInstaller(uri) }
    }

    private fun startInstaller(uri: Uri) {
        if (!packageManager.canRequestPackageInstalls()) {
            prefs.updateAwaitingInstall = true
            val settings = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            Toast.makeText(
                this,
                R.string.update_install_permission,
                Toast.LENGTH_LONG
            ).show()
            val opened = runCatching { startActivity(settings) }.isSuccess
            if (!opened) {
                prefs.updateAwaitingInstall = false
                toast(R.string.update_install_permission_failed)
            }
            return
        }
        prefs.updateAwaitingInstall = false
        val install = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK
            )
            clipData = ClipData.newRawUri("apk", uri)
        }
        val opened = runCatching { startActivity(install) }.isSuccess
        if (!opened) toast(R.string.update_install_failed)
    }

    /**
     * Daily update lookup. It runs only after the Web UI has painted, never
     * blocks the terminal/runtime, and stays silent when GitHub or the network
     * is unavailable. A version dismissed from an automatic prompt is ignored
     * until a manual check.
     */
    private fun maybeCheckForUpdates() {
        if (autoUpdateCheckScheduled || isFinishing || isDestroyed) return
        autoUpdateCheckScheduled = true
        if (System.currentTimeMillis() - prefs.updateCheckedAt < UPDATE_CHECK_INTERVAL_MS) {
            return
        }
        Thread({
            val result = runCatching { UpdateChecker.check() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { info ->
                    val canPrompt = info != null &&
                        info.versionName != prefs.ignoredUpdateVersion
                    val panelOpen = updatePanel != null ||
                        terminalPanel != null || monitorPanel != null
                    // Do not consume the daily slot when another panel was in
                    // the way: the next launch gets another chance to prompt.
                    if (canPrompt && panelOpen) return@onSuccess
                    prefs.updateCheckedAt = System.currentTimeMillis()
                    if (canPrompt) openUpdatePanel(info, autoPrompt = true)
                }
            }
        }, "update-check").apply { isDaemon = true }.start()
    }

    /** Signs the WebView in against the loopback server, then loads the UI. */
    private fun connect(baseUrl: String) {
        val url = baseUrl.trimEnd('/')
        currentUrl = url
        cancelPaintWatch()
        syncRuntimeCache()
        val password = prefs.password

        if (!pageShown) {
            showOverlay(showError = false)
            status.text = getString(R.string.status_starting)
        }

        Thread {
            val cookies = runCatching { login(url, password) }.getOrElse { emptyList() }
            runOnUiThread {
                // The login round trip can outlive the activity (rotate, back).
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (cookies.isEmpty()) {
                    // A restarting server refuses the login for a moment. READY
                    // is emitted when /health answers, but the auth route can
                    // lag a few hundred milliseconds behind it.
                    if (loginRetries < MAX_LOGIN_RETRIES) {
                        loginRetries++
                        webView.postDelayed({ connect(url) }, 800L * loginRetries)
                    } else {
                        loginRetries = 0
                        render(RuntimeState.Phase.ERROR, getString(R.string.status_login_failed))
                    }
                    return@runOnUiThread
                }
                loginRetries = 0
                // Pass the whole Set-Cookie value: trimming at the first ';'
                // drops HttpOnly/Path/SameSite, and the session cookie then
                // disappears on the next navigation.
                val manager = CookieManager.getInstance()
                cookies.forEach { manager.setCookie(url, it) }
                manager.flush()
                webView.loadUrl("$url/")
            }
        }.start()
    }

    private fun login(baseUrl: String, password: String): List<String> {
        val body = JSONObject()
            .put("password", password)
            .put("trustDevice", true)
            .toString()

        val connection = URL("$baseUrl/auth/session").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toByteArray()) }

            if (connection.responseCode !in 200..299) {
                throw IOException("login failed: HTTP ${connection.responseCode}")
            }
            return connection.headerFields
                .filterKeys { it.equals("Set-Cookie", ignoreCase = true) }
                .values
                .flatten()
                .filter { it.contains('=') }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * A plain WebView reload drops to the login page because the session cookie
     * is not re-issued. Re-run the loopback login instead.
     */
    private fun reloadUi() {
        val url = currentUrl
        if (url == null) {
            webView.reload()
            return
        }
        connect(url)
    }

    /** Drop the WebView cache once per runtime asset so an upgrade shows the new UI. */
    private fun syncRuntimeCache() {
        val version = runCatching { RuntimeInstaller(this).assetVersion() }.getOrDefault("")
        if (version.isBlank() || version == prefs.assetVersion) return
        prefs.assetVersion = version
        runCatching { webView.clearCache(true) }
    }

    private fun enqueueDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        val scheme = runCatching { Uri.parse(url).scheme?.lowercase() }.getOrNull()
        if (scheme != "http" && scheme != "https") {
            toast(R.string.download_failed)
            return
        }
        val started = runCatching {
            val request = DownloadManager.Request(Uri.parse(url))
            if (!mimeType.isNullOrBlank()) request.setMimeType(mimeType)
            if (!userAgent.isNullOrBlank()) request.addRequestHeader("User-Agent", userAgent)
            CookieManager.getInstance().getCookie(url)
                ?.takeIf { it.isNotBlank() }
                ?.let { request.addRequestHeader("Cookie", it) }
            val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
            request.setTitle(name)
            request.setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            )
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            getSystemService(DownloadManager::class.java).enqueue(request)
            true
        }.getOrDefault(false)
        toast(if (started) R.string.download_started else R.string.download_failed)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            // File uploads come back from the chooser as content:// URIs; the
            // WebView cannot read them with content access disabled.
            allowContentAccess = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            userAgentString = "$userAgentString OpenCodeMobile/${BuildConfig.VERSION_NAME}"
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)

        // The system WebView does not reliably expose the Web Speech API on
        // Android. The injected JS layer uses this bridge for dictation and
        // reading messages aloud.
        webView.addJavascriptInterface(ensureSpeechBridge(), "OpenCodeMobileSpeech")

        // Downloads triggered by the web UI otherwise do nothing in a WebView.
        // DownloadManager gets the loopback session cookie so authenticated
        // file routes keep working.
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            enqueueDownload(url, userAgent, contentDisposition, mimeType)
        }

        // The page is dark; matching the native background removes the white
        // flash between surface creation and the first frame.
        webView.setBackgroundColor(MonitorTheme.BG)

        webView.webViewClient = object : WebViewClient() {
            /**
             * Inject the speech shim into the app shell before its scripts run.
             * evaluateJavascript() in onPageStarted is too early: it can still
             * execute in the previous document, after React has already checked
             * whether Web Speech is supported.
             */
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                if (view !== webView || !request.isForMainFrame || request.method != "GET") {
                    return null
                }
                val base = currentUrl ?: return null
                val url = request.url.toString()
                if (url != base && url != "$base/") return null
                return injectSpeechShim(url, request.requestHeaders)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val uri = request.url
                val scheme = uri.scheme?.lowercase()
                // Web content must not be able to fire arbitrary intents
                // (intent://, market://, tel:, file:// ...). Only normal web
                // links and mailto leave the WebView.
                if (scheme != "http" && scheme != "https") {
                    if (scheme == "mailto") {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                    }
                    return true
                }
                val host = uri.host ?: return false
                // Only the currently configured runtime port is ours. Any other
                // loopback service on the phone belongs to someone else.
                val current = currentUrl?.let { Uri.parse(it) }
                val allowedPort = current?.let { if (it.port != -1) it.port else 80 }
                val targetPort = if (uri.port != -1) uri.port else 80
                if ((host == "127.0.0.1" || host == "localhost") &&
                    allowedPort != null && targetPort == allowedPort
                ) {
                    return false
                }
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                Log.i(TAG, "page started: $url")
                paintWatch++
                pageProgress.animate().cancel()
                pageProgress.alpha = 1f
                pageProgress.progress = 0
                pageProgress.visibility = View.VISIBLE
                if (!pageShown) {
                    showOverlay(showError = false)
                    status.text = getString(R.string.status_starting)
                }
            }

            override fun onPageCommitVisible(view: WebView, url: String?) {
                // A commit only means the response body reached the DOM. The
                // runtime UI commits OpenChamber's own #initial-loading first,
                // which is an empty dark block: hiding the native splash here
                // is exactly the black screen users see while the UI boots.
                // Keep the splash up until the document actually draws.
                if (!isRuntimeDocument(url)) return
                injectSpeechShimFallback(view)
                waitForFirstPaint(view, url!!, showSplash = true)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                loadRetries = 0
                // about:blank and outside documents must not dismiss the splash.
                if (!isRuntimeDocument(url)) return
                injectSpeechShimFallback(view)
                watchForBlankPage(view, url)
                // Some WebView versions skip onPageCommitVisible; make sure the
                // splash still yields to a painted page.
                waitForFirstPaint(view, url!!, showSplash = false)
            }

            /**
             * The renderer is a separate process and Android kills it under
             * memory pressure; the view then stays black forever. Destroy it and
             * build a fresh one instead of leaving the user with a dead screen.
             */
            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail
            ): Boolean {
                if (view !== webView) return true
                // Tearing the view down inside this callback crashes on some
                // ROMs; let the current frame finish first.
                root.post { rebuildWebView() }
                return true // we handled it; do not let the app crash
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (!request.isForMainFrame) return
                if (error.errorCode == -3) return // ERR_ABORTED: navigation replaced
                if (loadRetries >= MAX_LOAD_RETRIES) return
                val url = currentUrl ?: return
                loadRetries++
                view.postDelayed(
                    { if (currentUrl == url) view.loadUrl("$url/") },
                    600L * loadRetries
                )
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                if (newProgress >= 100) {
                    pageProgress.progress = 100
                    pageProgress.postDelayed({
                        if (pageProgress.progress >= 100) {
                            pageProgress.animate().alpha(0f).setDuration(220)
                                .withEndAction { pageProgress.visibility = View.GONE }
                                .start()
                        }
                    }, 260L)
                } else {
                    pageProgress.animate().cancel()
                    pageProgress.alpha = 1f
                    pageProgress.visibility = View.VISIBLE
                    pageProgress.progress = newProgress
                }
            }

            /**
             * The runtime UI can use the microphone for local dictation. Grant
             * it only when the page asks for audio, and only after the Android
             * runtime permission was granted.
             */
            override fun onPermissionRequest(request: PermissionRequest) {
                // Only the runtime page may use the microphone. A third-party
                // iframe inside it must not inherit the grant.
                if (!isRuntimeOrigin(request.origin)) {
                    request.deny()
                    return
                }
                if (!request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
                    request.deny()
                    return
                }
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    pendingPermissionRequest?.deny()
                    pendingPermissionRequest = request
                    requestPermissions(
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        REQUEST_MIC
                    )
                }
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                return try {
                    startActivityForResult(params.createIntent(), FILE_PICKER_REQUEST)
                    true
                } catch (e: Exception) {
                    filePathCallback = null
                    false
                }
            }
        }
    }

    private fun insertAfterFirst(text: String, pattern: Regex, insertion: String): String {
        val match = pattern.find(text) ?: return text
        val end = match.range.last + 1
        return text.substring(0, end) + insertion + text.substring(end)
    }

    /**
     * True only for the loopback origin the runtime currently serves. Used to
     * keep microphone grants and other privileged calls away from third-party
     * frames.
     */
    private fun isRuntimeOrigin(origin: Uri?): Boolean {
        if (origin == null) return false
        val current = currentUrl?.let { Uri.parse(it) } ?: return false
        val scheme = origin.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = origin.host ?: return false
        if (host != "127.0.0.1" && host != "localhost") return false
        val currentHost = current.host ?: return false
        if (currentHost != "127.0.0.1" && currentHost != "localhost") return false
        val currentPort = if (current.port != -1) current.port else 80
        val originPort = if (origin.port != -1) origin.port else 80
        return currentPort == originPort
    }

    /**
     * Adds a nonce to the script directives of a Content-Security-Policy so the
     * inline speech shim is allowed. Without this a future `script-src` policy
     * would silently block the shim (the page-level fallback still runs, but
     * too late for the UI's feature detection).
     *
     * A policy without any script directive must be left alone: it does not
     * restrict scripts, and adding a fresh `script-src 'nonce-…'` would block
     * every external module of the UI. The runtime currently sends only
     * `frame-ancestors`, so that mistake left the page stuck on its loading
     * screen.
     */
    private fun cspWithNonce(policy: String, nonce: String): String {
        val token = "'nonce-$nonce'"
        return policy.split(',').joinToString(",") { part ->
            val directives = part.split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableList()
            val scriptDirectives = setOf("script-src", "script-src-elem", "default-src")
            for (index in directives.indices) {
                val name = directives[index].substringBefore(' ').lowercase(Locale.ROOT)
                if (name in scriptDirectives) {
                    directives[index] = directives[index] + " " + token
                }
            }
            directives.joinToString("; ")
        }
    }

    /** Reads the injected shim once; it is small and must stay identical everywhere. */
    private fun speechShim(): String? = runCatching {
        val body = assets.open("speech-shim.js").use {
            it.readBytes().toString(StandardCharsets.UTF_8)
        }
        // The token is part of the document, not the bridge, so only scripts
        // running in the runtime page can pass the bridge's capability check.
        "window.__ocMobileSpeechToken=\"$speechToken\";\n$body"
    }.getOrNull()

    /** Second chance for pages where the main-document interception was skipped. */
    private fun injectSpeechShimFallback(view: WebView) {
        if (view !== webView) return
        val script = speechShim() ?: return
        view.evaluateJavascript(script, null)
    }

    /**
     * Serves the shell ourselves only to add <script> before its own scripts.
     * The request keeps the loopback session cookie; all other resources are
     * fetched by the WebView as usual.
     */
    private fun injectSpeechShim(
        url: String,
        headers: Map<String, String>
    ): WebResourceResponse? {
        val script = speechShim() ?: return null
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "GET"
            // This runs on the WebView's interception thread, so it must never
            // hold up the first paint for long.
            connection.connectTimeout = 3_000
            connection.readTimeout = 5_000
            // A redirect (usually to /login) must reach the WebView: returning
            // the body here would keep the old base URL.
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "text/html,application/xhtml+xml")
            // Read the raw body so the injected bytes are valid UTF-8 HTML.
            connection.setRequestProperty("Accept-Encoding", "identity")
            headers.forEach { (key, value) ->
                if (key.equals("User-Agent", ignoreCase = true) ||
                    key.equals("Accept-Language", ignoreCase = true)
                ) {
                    connection.setRequestProperty(key, value)
                }
            }
            CookieManager.getInstance().getCookie(url)
                ?.takeIf { it.isNotBlank() }
                ?.let { connection.setRequestProperty("Cookie", it) }

            val code = connection.responseCode
            if (code !in 200..299) return null

            val fields = connection.headerFields
            // A Set-Cookie on the shell would be lost by returning our own
            // response; let the WebView perform this request itself and inject
            // from onPageFinished instead.
            if (fields.keys.any { it?.equals("Set-Cookie", ignoreCase = true) == true }) {
                return null
            }
            val encoding = fields.entries.firstOrNull {
                it.key?.equals("Content-Encoding", ignoreCase = true) == true
            }?.value?.firstOrNull()
            if (encoding != null && !encoding.equals("identity", ignoreCase = true)) {
                // The server compressed the body; let the WebView decode it and
                // rely on the page-finished fallback for the shim.
                return null
            }

            val body = connection.inputStream.use { it.readBytes() }
            if (body.size >= 2 && body[0] == 0x1f.toByte() && body[1] == 0x8b.toByte()) return null

            val html = body.toString(StandardCharsets.UTF_8)
            // A nonce keeps the inline shim compatible with a CSP that allows
            // only scripts with a nonce or a hash.
            val nonce = java.util.UUID.randomUUID().toString().replace("-", "")
            val tag = "<script nonce=\"$nonce\">$script</script>"
            val injected = when {
                SPEECH_HEAD_TAG.containsMatchIn(html) ->
                    insertAfterFirst(html, SPEECH_HEAD_TAG, tag)
                SPEECH_HTML_TAG.containsMatchIn(html) ->
                    insertAfterFirst(html, SPEECH_HTML_TAG, "<head>$tag</head>")
                else -> tag + html
            }

            val responseHeaders = mutableMapOf<String, String>()
            fields.forEach { (name, values) ->
                if (name == null || values.isNullOrEmpty()) return@forEach
                val lower = name.lowercase(Locale.ROOT)
                if (lower in DROPPED_RESPONSE_HEADERS) return@forEach
                responseHeaders[name] = if (lower == "content-security-policy") {
                    cspWithNonce(values.joinToString(", "), nonce)
                } else {
                    values.joinToString(", ")
                }
            }
            WebResourceResponse(
                "text/html",
                "UTF-8",
                code,
                connection.responseMessage ?: "OK",
                responseHeaders,
                ByteArrayInputStream(injected.toByteArray(StandardCharsets.UTF_8))
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not inject speech shim; voice features may be unavailable", e)
            null
        } finally {
            connection.disconnect()
        }
    }

    /**
     * True when a navigation target is a document of the running runtime (the
     * UI, its login page or an API page). `about:blank`, error pages and
     * outside documents must never dismiss the startup splash.
     */
    private fun isRuntimeDocument(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return isRuntimeOrigin(Uri.parse(url))
    }

    /** Stops any first-paint poll; a new navigation or a failure supersedes it. */
    private fun cancelPaintWatch() {
        paintWatch++
        paintingFor = -1
    }

    /**
     * Keeps the native splash up until the runtime page really draws.
     *
     * OpenChamber's own `#initial-loading` is an empty, near-black rectangle,
     * so the page is visually indistinguishable from a dead WebView between
     * the document commit and React's first render. Dismissing the splash at
     * commit therefore showed users a black screen for the whole UI boot.
     */
    private fun waitForFirstPaint(view: WebView, url: String, showSplash: Boolean) {
        if (view !== webView) return
        val token = paintWatch
        if (showSplash) {
            showOverlay(showError = false)
            status.text = getString(R.string.status_loading_ui)
        }
        if (paintingFor == token) return
        paintingFor = token
        pollForFirstPaint(view, token, url, 0L)
    }

    private fun pollForFirstPaint(view: WebView, token: Int, url: String, waited: Long) {
        if (view !== webView || token != paintWatch || isFinishing || isDestroyed) return
        val script = "(function(){" +
            "var s=document.getElementById('initial-loading');" +
            "var splash=!!s&&!s.classList.contains('fade-out')" +
            "&&getComputedStyle(s).display!=='none'&&s.getBoundingClientRect().height>0;" +
            "var b=document.body;" +
            "var text=b&&b.innerText?b.innerText.trim().length:0;" +
            "var media=document.querySelectorAll('img,svg,canvas,video,iframe').length;" +
            "var r=document.getElementById('root');" +
            "var mounted=0;" +
            "if(r){for(var i=0;i<r.children.length;i++){" +
            "if(r.children[i].id!=='initial-loading'){mounted=1;break;}}}" +
            "return JSON.stringify({splash:splash?1:0,text:text,media:media,mounted:mounted});})()"
        view.evaluateJavascript(script) { raw ->
            if (token != paintWatch) return@evaluateJavascript
            val inner = runCatching { JSONTokener(raw).nextValue().toString() }.getOrNull()
            val obj = runCatching { JSONObject(inner ?: "") }.getOrNull()
                ?: return@evaluateJavascript
            val splash = obj.optInt("splash", 0) == 1
            val text = obj.optInt("text", 0)
            val media = obj.optInt("media", 0)
            val mounted = obj.optInt("mounted", 0) == 1
            // Only a page that left its loading state and shows real content
            // counts as painted; a dark empty body does not. A mounted React
            // root counts even while its first screen has no text or images
            // yet (a spinner, a connection form with CSS-only chrome).
            if (!splash && (text > 0 || media > 0 || mounted)) {
                Log.i(TAG, "first paint at $url (text=$text media=$media mounted=$mounted)")
                paintingFor = -1
                pageShown = true
                overlay.visibility = View.GONE
                root.postDelayed({ maybeCheckForUpdates() }, 1_500L)
            }
        }
        val next = waited + FIRST_PAINT_POLL_MS
        if (next >= FIRST_PAINT_TIMEOUT_MS) {
            view.postDelayed({
                if (token != paintWatch || paintingFor != token) return@postDelayed
                paintingFor = -1
                if (!pageShown) {
                    Log.w(TAG, "runtime UI never painted at $url — offering a retry")
                    showOverlay(showError = true)
                    status.text = getString(R.string.status_ui_timeout)
                }
            }, FIRST_PAINT_POLL_MS)
        } else {
            view.postDelayed(
                { pollForFirstPaint(view, token, url, next) },
                FIRST_PAINT_POLL_MS
            )
        }
    }

    /**
     * Some links inside the UI navigate to a document the app does not
     * own (a bare API/download URL, a route the server answers with an empty
     * shell). When that happens the WebView shows nothing but its black
     * background and the user's only way out is the Back key. Detect it and
     * take the same way out automatically.
     */
    private fun watchForBlankPage(view: WebView, url: String?) {
        val target = url ?: return
        val base = currentUrl ?: return
        val isShell = target == base || target == "$base/"
        // The shell has a 10 s splash fallback of its own, so look at it twice:
        // once while it is still booting and once after the splash would have
        // been removed.
        val delays = if (isShell) longArrayOf(8_000L, 15_000L) else longArrayOf(4_000L, 13_000L)
        delays.forEach { delay ->
            view.postDelayed({ probePage(view, target, isShell) }, delay)
        }
    }

    private fun probePage(view: WebView, url: String, isShell: Boolean) {
        if (view !== webView || isFinishing || isDestroyed) return
        // A shell that is still booting is covered by the startup splash and
        // watched by pollForFirstPaint; reloading it here would restart the
        // UI boot instead of letting it finish.
        if (isShell && paintingFor == paintWatch) return
        if (view.url != url) return // the user navigated again in the meantime
        val script = "(function(){" +
            "var r=document.getElementById('root');" +
            "var s=document.getElementById('initial-loading');" +
            "var b=document.body;" +
            "var splash=!!s&&getComputedStyle(s).display!=='none'&&s.getBoundingClientRect().height>0;" +
            "var media=document.querySelectorAll('img,video,canvas,iframe,embed,object').length;" +
            "return JSON.stringify({root:r?r.childElementCount:-1," +
            "bodyChildren:b?b.childElementCount:-1,splash:splash?1:0," +
            "text:(b&&b.innerText?b.innerText.trim().length:0),media:media});})()"

        view.evaluateJavascript(script) { raw ->
            val inner = runCatching { JSONTokener(raw).nextValue().toString() }.getOrNull()
                ?: return@evaluateJavascript
            val obj = runCatching { JSONObject(inner) }.getOrNull() ?: return@evaluateJavascript
            val root = obj.optInt("root", -1)
            val bodyChildren = obj.optInt("bodyChildren", -1)
            val splash = obj.optInt("splash", 0) == 1
            val text = obj.optInt("text", 0)
            val media = obj.optInt("media", 0)
            // Do not hinge on a specific DOM id: OpenChamber may rename #root.
            val emptyBody = bodyChildren == 0
            val blank = media == 0 && text < 200 && !splash &&
                (root == 0 || (root < 0 && emptyBody))
            Log.i(TAG, "probe $url root=$root body=$bodyChildren splash=$splash text=$text media=$media blank=$blank")
            if (!blank) return@evaluateJavascript

            val now = System.currentTimeMillis()
            if (now - lastRecoveryAt < RECOVERY_COOLDOWN_MS) return@evaluateJavascript
            lastRecoveryAt = now
            if (!isShell && view.canGoBack()) {
                Log.w(TAG, "blank document at $url — stepping back")
                view.goBack()
            } else {
                Log.w(TAG, "blank shell at $url — reconnecting")
                val base = currentUrl
                if (base != null) connect(base) else view.reload()
            }
        }
    }

    /**
     * Replaces a WebView whose renderer was killed. The old view cannot be
     * reused once onRenderProcessGone fires; without this the user is left
     * staring at a black rectangle until the app is restarted.
     */
    private fun rebuildWebView() {
        val parent = webView.parent as? ViewGroup ?: return
        val index = parent.indexOfChild(webView)
        parent.removeView(webView)
        runCatching { webView.destroy() }

        val fresh = WebView(this)
        fresh.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        parent.addView(fresh, index)
        webView = fresh

        pageShown = false
        pageStale = false
        loaded = false
        configureWebView()

        val url = currentUrl ?: return
        loaded = true
        showOverlay(showError = false)
        status.text = getString(R.string.status_starting)
        connect(url)
    }

    @Deprecated("Activity#onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQUEST_MOUNT_TREE) {
            val uri = data?.data
            if (resultCode != RESULT_OK || uri == null) return
            // Keep the SAF grant across restarts. The bind mount still uses the
            // raw path, but a persisted grant stops the provider from revoking
            // access to a secondary volume after a reboot.
            val granted = data.flags and (
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            if (granted != 0) {
                runCatching { contentResolver.takePersistableUriPermission(uri, granted) }
                    .onFailure { Log.w(TAG, "could not persist mount permission", it) }
            }
            val path = treePath(uri)
            if (path == null) {
                toast(R.string.mount_path_failed)
                return
            }
            askMountName(path)
            return
        }

        if (requestCode != FILE_PICKER_REQUEST) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        val callback = filePathCallback ?: return
        filePathCallback = null
        val result = if (resultCode == RESULT_OK && data != null) {
            WebChromeClient.FileChooserParams.parseResult(resultCode, data)
        } else {
            null
        }
        callback.onReceiveValue(result)
    }

    companion object {
        private const val FILE_PICKER_REQUEST = 1001
        private const val REQUEST_STORAGE = 1002
        private const val REQUEST_MOUNT_TREE = 1003
        private const val REQUEST_NOTIFICATIONS = 1004
        private const val REQUEST_MIC = 1005
        private const val LOG_TAIL_CHARS = 40_000
        private const val MAX_LOAD_RETRIES = 5
        private const val MAX_LOGIN_RETRIES = 3
        private const val RECOVERY_COOLDOWN_MS = 60_000L

        /** First-paint watchdog: the splash yields only to a page that draws. */
        private const val FIRST_PAINT_POLL_MS = 300L
        private const val FIRST_PAINT_TIMEOUT_MS = 60_000L
        private const val UPDATE_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
        private const val TAG = "OpenCodeMobile"
        private val SPEECH_HEAD_TAG = Regex("<head[^>]*>", RegexOption.IGNORE_CASE)
        private val SPEECH_HTML_TAG = Regex("<html[^>]*>", RegexOption.IGNORE_CASE)

        /** The body is re-encoded, so transfer length and encoding no longer apply. */
        private val DROPPED_RESPONSE_HEADERS = setOf(
            "content-encoding",
            "content-length",
            "transfer-encoding",
            "connection",
            "keep-alive",
            "set-cookie"
        )
    }
}
