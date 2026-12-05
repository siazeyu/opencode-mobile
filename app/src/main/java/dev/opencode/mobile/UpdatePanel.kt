package dev.opencode.mobile

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * Native update card. It intentionally lives in the activity rather than a
 * system dialog so the download can continue in the background and the same
 * card can be reopened from the floating menu.
 *
 * The actual transfer is delegated to DownloadManager; this view only starts,
 * pauses, verifies and installs.
 */
class UpdatePanel(
    context: Context,
    initialInfo: UpdateInfo?,
    private val autoPrompt: Boolean,
    private val onClose: () -> Unit,
    private val onInstall: (Uri) -> Unit
) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()

    private val prefs = Prefs(context)
    private val downloader = UpdateDownloader(context)
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var versionText: TextView
    private lateinit var metaText: TextView
    private lateinit var notesText: TextView
    private lateinit var releaseLink: TextView
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var progressLabel: TextView
    private lateinit var buttonRow: LinearLayout

    private var info: UpdateInfo? = initialInfo ?: downloader.cachedInfo()
    private var checking = false
    private var checkFailed = false
    private var checkedCurrent = false
    private var verifying = false
    private var verifyError: String? = null
    private var actionError: String? = null
    private var dialog: AlertDialog? = null
    private var closed = false

    private val tick = object : Runnable {
        override fun run() {
            if (closed) return
            render()
        }
    }

    init {
        orientation = VERTICAL
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF151A22.toInt(), 0xFF0B0E14.toInt())
        ).apply {
            cornerRadius = dp(20).toFloat()
            setStroke(dp(1), MonitorTheme.STROKE)
        }
        elevation = dp(20).toFloat()
        setPadding(dp(16), dp(12), dp(16), dp(12))

        addView(header())

        val scroll = ScrollView(context).apply {
            isFillViewport = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
        }
        val body = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        versionText = text("", 18f, MonitorTheme.TEXT, bold = true)
        body.addView(versionText)
        metaText = text("", 10.5f, MonitorTheme.MUTED)
        body.addView(metaText, margin(top = 4))
        notesText = text("", 11.5f, 0xFFD7E2EA.toInt()).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
            setTextIsSelectable(true)
        }
        body.addView(notesText, margin(top = 12))
        releaseLink = text(getString(R.string.update_view_release), 11f, MonitorTheme.BLUE).apply {
            setPadding(0, dp(10), 0, 0)
            isClickable = true
            visibility = View.GONE
            setOnClickListener { openReleasePage() }
        }
        body.addView(releaseLink)
        scroll.addView(
            body,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        progressBar = ProgressBar(
            context,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(MonitorTheme.ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(0x1AFFFFFF)
            visibility = View.GONE
        }
        addView(
            progressBar,
            LayoutParams(LayoutParams.MATCH_PARENT, dp(6)).also { it.topMargin = dp(12) }
        )
        progressLabel = text("", 10f, MonitorTheme.MUTED)
        addView(progressLabel, margin(top = 5))

        statusText = text("", 10.5f, MonitorTheme.MUTED).apply {
            maxLines = 4
        }
        addView(statusText, margin(top = 8))

        buttonRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        addView(buttonRow, margin(top = 10))

        if (info == null) {
            post { if (!closed) startCheck() }
        } else {
            render()
        }
    }

    /** Called by the activity before it closes the panel from Back or the scrim. */
    fun noteUserDismissed() {
        if (!autoPrompt) return
        val current = downloader.state()
        if (current.status == UpdateStatus.NONE) {
            info?.let { prefs.ignoredUpdateVersion = it.versionName }
        }
    }

    fun close() {
        closed = true
        handler.removeCallbacksAndMessages(null)
        dialog?.dismiss()
        dialog = null
    }

    private fun header(): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(
            text(getString(R.string.update_title), 15f, MonitorTheme.TEXT, bold = true),
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        )
        row.addView(
            text("v${BuildConfig.VERSION_NAME}", 9f, MonitorTheme.MUTED).apply {
                gravity = Gravity.CENTER
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = rounded(0x14FFFFFF, 999)
            }
        )
        row.addView(
            text("✕", 18f, MonitorTheme.MUTED).apply {
                gravity = Gravity.CENTER
                minWidth = dp(38)
                minHeight = dp(38)
                isClickable = true
                contentDescription = getString(R.string.update_close)
                setOnClickListener {
                    noteUserDismissed()
                    onClose()
                }
            }
        )
        return row
    }

    private fun render() {
        if (closed) return
        handler.removeCallbacks(tick)
        if (verifying) {
            renderVerifying()
            return
        }
        if (info == null) {
            renderCheck()
            return
        }

        var current = downloader.state()
        val update = info
        // A cached APK for an older release must never be installed as the
        // release currently shown. Drop it before rendering the new card.
        if (update != null && current.status != UpdateStatus.NONE &&
            current.versionName.isNotBlank() && current.versionName != update.versionName
        ) {
            downloader.cancel()
            current = downloader.state()
        }
        when {
            current.status == UpdateStatus.SUCCESSFUL -> renderComplete(current)
            current.active || current.status == UpdateStatus.FAILED -> renderDownload(current)
            else -> renderAvailable()
        }
        if (current.active) handler.postDelayed(tick, POLL_MS)
    }

    private fun renderCheck() {
        versionText.text = when {
            checking -> getString(R.string.update_checking)
            checkFailed -> getString(R.string.update_check_failed_title)
            checkedCurrent -> getString(R.string.update_up_to_date, BuildConfig.VERSION_NAME)
            else -> getString(R.string.update_checking)
        }
        metaText.text = getString(R.string.update_current, BuildConfig.VERSION_NAME)
        notesText.visibility = View.GONE
        releaseLink.visibility = View.GONE
        progressBar.visibility = if (checking) View.VISIBLE else View.GONE
        progressBar.isIndeterminate = checking
        progressLabel.text = ""
        when {
            checkFailed -> setStatus(getString(R.string.update_check_failed), error = true)
            checkedCurrent -> setStatus(getString(R.string.update_latest_hint))
            else -> setStatus("")
        }
        renderCheckActions()
    }

    private fun renderCheckActions() {
        val actions = mutableListOf<PanelAction>()
        if (!checking) {
            actions += PanelAction(
                getString(R.string.update_check_again),
                ActionStyle.PRIMARY,
                ::startCheck
            )
        }
        actions += PanelAction(getString(R.string.close), ActionStyle.SECONDARY, {
            noteUserDismissed()
            onClose()
        })
        setActions(actions)
    }

    private fun renderAvailable() {
        val update = info ?: return
        versionText.text = getString(R.string.update_available, update.versionName)
        metaText.text = updateMeta(update)
        notesText.visibility = View.VISIBLE
        notesText.text = update.notes.take(MAX_NOTES_CHARS)
            .ifBlank { getString(R.string.update_notes_empty) }
        releaseLink.visibility = if (update.releaseUrl.isBlank()) View.GONE else View.VISIBLE
        progressBar.visibility = View.GONE
        progressLabel.text = ""
        val error = verifyError ?: actionError
        if (error != null) {
            setStatus(error, error = true)
        } else {
            setStatus(getString(R.string.update_download_ready))
        }
        setActions(
            listOf(
                PanelAction(getString(R.string.update_download), ActionStyle.PRIMARY, {
                    startDownload(update)
                }),
                PanelAction(getString(R.string.update_later), ActionStyle.SECONDARY, {
                    noteUserDismissed()
                    onClose()
                })
            )
        )
    }

    private fun renderDownload(state: UpdateDownloadState) {
        val update = info ?: return
        versionText.text = getString(R.string.update_available, update.versionName)
        metaText.text = updateMeta(update)
        notesText.visibility = View.VISIBLE
        notesText.text = update.notes.take(MAX_NOTES_CHARS)
            .ifBlank { getString(R.string.update_notes_empty) }
        releaseLink.visibility = if (update.releaseUrl.isBlank()) View.GONE else View.VISIBLE
        progressBar.visibility = View.VISIBLE
        progressBar.isIndeterminate = state.total <= 0L &&
            (state.status == UpdateStatus.PENDING || state.status == UpdateStatus.RUNNING)

        val actions = mutableListOf<PanelAction>()
        when (state.status) {
            UpdateStatus.FAILED -> {
                progressBar.isIndeterminate = false
                progressBar.progress = 0
                progressLabel.text = ""
                setStatus(
                    getString(
                        R.string.update_failed,
                        state.error ?: reasonText(state.reason)
                    ),
                    error = true
                )
                actions += PanelAction(getString(R.string.update_retry), ActionStyle.PRIMARY, {
                    retryDownload(update)
                })
                actions += PanelAction(
                    getString(R.string.update_cancel),
                    ActionStyle.DANGER,
                    ::confirmCancel
                )
            }

            UpdateStatus.PAUSED -> {
                progressBar.isIndeterminate = false
                progressBar.progress = state.percent
                progressLabel.text = progressText(state)
                setStatus(pausedText(state.reason))
                actions += PanelAction(getString(R.string.update_background), ActionStyle.PRIMARY, {
                    onClose()
                })
                actions += PanelAction(
                    getString(R.string.update_cancel),
                    ActionStyle.DANGER,
                    ::confirmCancel
                )
            }

            else -> {
                progressBar.isIndeterminate = false
                progressBar.progress = state.percent
                progressLabel.text = progressText(state)
                setStatus(getString(R.string.update_downloading))
                actions += PanelAction(getString(R.string.update_background), ActionStyle.SECONDARY, {
                    onClose()
                })
                actions += PanelAction(
                    getString(R.string.update_cancel),
                    ActionStyle.DANGER,
                    ::confirmCancel
                )
            }
        }
        setActions(actions)
    }

    private fun renderComplete(state: UpdateDownloadState) {
        val update = info ?: return
        versionText.text = getString(R.string.update_available, update.versionName)
        metaText.text = updateMeta(update)
        notesText.visibility = View.VISIBLE
        notesText.text = update.notes.take(MAX_NOTES_CHARS)
            .ifBlank { getString(R.string.update_notes_empty) }
        releaseLink.visibility = if (update.releaseUrl.isBlank()) View.GONE else View.VISIBLE
        progressBar.visibility = View.VISIBLE
        progressBar.isIndeterminate = false
        progressBar.progress = 100
        progressLabel.text = getString(
            R.string.update_complete_size,
            SystemMonitor.formatBytes(state.total.coerceAtLeast(state.apkSize))
        )
        val error = verifyError
        if (error != null) {
            setStatus(error, error = true)
        } else if (prefs.updateSha256.isBlank()) {
            setStatus(getString(R.string.update_no_sha))
        } else {
            setStatus(getString(R.string.update_complete))
        }
        setActions(
            listOf(
                PanelAction(getString(R.string.update_install), ActionStyle.PRIMARY, {
                    verifyAndInstall(state)
                }),
                PanelAction(getString(R.string.update_later), ActionStyle.SECONDARY, {
                    onClose()
                })
            )
        )
    }

    private fun renderVerifying() {
        progressBar.visibility = View.VISIBLE
        progressBar.isIndeterminate = true
        progressLabel.text = ""
        setStatus(getString(R.string.update_verifying))
        setActions(emptyList())
    }

    private fun startCheck() {
        if (checking || closed) return
        checking = true
        checkFailed = false
        checkedCurrent = false
        verifyError = null
        actionError = null
        info = null
        render()
        Thread({
            val result = runCatching { UpdateChecker.check() }
            handler.post {
                if (closed) return@post
                checking = false
                result.onSuccess { found ->
                    prefs.updateCheckedAt = System.currentTimeMillis()
                    if (found == null) {
                        checkedCurrent = true
                    } else {
                        info = found
                    }
                }.onFailure {
                    checkFailed = true
                }
                render()
            }
        }, "update-check").apply { isDaemon = true }.start()
    }

    private fun startDownload(update: UpdateInfo) {
        if (!hasNetwork()) {
            actionError = getString(R.string.update_no_network)
            render()
            return
        }
        if (!downloader.hasSpace(update.apkSize)) {
            actionError = getString(
                R.string.update_no_space,
                SystemMonitor.formatBytes(update.apkSize)
            )
            render()
            return
        }

        val metered = runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            manager?.isActiveNetworkMetered == true
        }.getOrDefault(false)
        if (!metered) {
            beginDownload(update)
            return
        }

        dialog?.dismiss()
        dialog = AlertDialog.Builder(context)
            .setTitle(R.string.update_metered_title)
            .setMessage(getString(
                R.string.update_metered_message,
                SystemMonitor.formatBytes(update.apkSize)
            ))
            .setPositiveButton(R.string.update_continue) { _, _ -> beginDownload(update) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun beginDownload(update: UpdateInfo) {
        verifyError = null
        actionError = null
        val state = downloader.start(update)
        if (state.status == UpdateStatus.FAILED && state.downloadId < 0L) {
            actionError = state.error
        }
        render()
    }

    private fun retryDownload(update: UpdateInfo) {
        // DownloadManager has no public resume API. Network pauses resume on
        // their own; a hard failure is restarted from the beginning.
        beginDownload(update)
    }

    private fun confirmCancel() {
        dialog?.dismiss()
        dialog = AlertDialog.Builder(context)
            .setTitle(R.string.update_cancel_title)
            .setMessage(R.string.update_cancel_message)
            .setPositiveButton(R.string.update_delete_download) { _, _ ->
                downloader.cancel()
                verifyError = null
                actionError = null
                render()
            }
            .setNegativeButton(R.string.update_keep_download, null)
            .show()
    }

    private fun verifyAndInstall(state: UpdateDownloadState) {
        val update = info ?: return
        val file = state.file
        if (file == null || !file.isFile) {
            verifyError = getString(R.string.update_verify_missing_file)
            render()
            return
        }
        verifying = true
        verifyError = null
        actionError = null
        render()
        Thread({
            val error = UpdateInstaller.verify(
                context,
                file,
                update.versionName,
                prefs.updateSha256.takeIf { it.isNotBlank() }
            )
            handler.post {
                if (closed) return@post
                verifying = false
                if (error != null) {
                    downloader.cancel()
                    verifyError = getString(R.string.update_verify_failed, error)
                    render()
                    return@post
                }
                val uri = downloader.installUri()
                if (uri == null) {
                    verifyError = getString(R.string.update_verify_unreadable)
                    render()
                } else {
                    onInstall(uri)
                }
            }
        }, "update-verify").apply { isDaemon = true }.start()
    }

    private fun openReleasePage() {
        val url = info?.releaseUrl
        if (url.isNullOrBlank()) return
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(context, R.string.update_release_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateMeta(update: UpdateInfo): String =
        if (update.apkSize > 0L) {
            getString(
                R.string.update_meta,
                BuildConfig.VERSION_NAME,
                SystemMonitor.formatBytes(update.apkSize)
            )
        } else {
            getString(R.string.update_current, BuildConfig.VERSION_NAME)
        }

    private fun progressText(state: UpdateDownloadState): String {
        if (state.total <= 0L) {
            return getString(
                R.string.update_progress_unknown,
                SystemMonitor.formatBytes(state.downloaded)
            )
        }
        return getString(
            R.string.update_progress,
            SystemMonitor.formatBytes(state.downloaded),
            SystemMonitor.formatBytes(state.total),
            state.percent
        )
    }

    private fun pausedText(reason: Int): String = when (reason) {
        DownloadManager.PAUSED_WAITING_FOR_NETWORK ->
            getString(R.string.update_waiting_network)
        DownloadManager.PAUSED_QUEUED_FOR_WIFI ->
            getString(R.string.update_waiting_wifi)
        else -> getString(R.string.update_paused)
    }

    private fun reasonText(reason: Int): String = when (reason) {
        DownloadManager.ERROR_INSUFFICIENT_SPACE ->
            getString(R.string.update_error_space)
        DownloadManager.ERROR_FILE_ALREADY_EXISTS ->
            getString(R.string.update_error_exists)
        DownloadManager.ERROR_HTTP_DATA_ERROR,
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE,
        DownloadManager.ERROR_TOO_MANY_REDIRECTS ->
            getString(R.string.update_error_http)
        DownloadManager.ERROR_CANNOT_RESUME,
        DownloadManager.ERROR_DEVICE_NOT_FOUND ->
            getString(R.string.update_error_storage)
        DownloadManager.ERROR_FILE_ERROR ->
            getString(R.string.update_error_file)
        else -> getString(R.string.update_error_unknown)
    }

    private fun hasNetwork(): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    private fun setStatus(value: String, error: Boolean = false) {
        statusText.text = value
        statusText.setTextColor(if (error) MonitorTheme.DANGER else MonitorTheme.MUTED)
    }

    private fun setActions(actions: List<PanelAction>) {
        buttonRow.removeAllViews()
        actions.forEachIndexed { index, action ->
            val view = text(action.label, 12f, action.style.textColor, bold = true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(42)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = rounded(action.style.background, 11)
                isClickable = true
                setOnClickListener { action.onClick() }
            }
            buttonRow.addView(
                view,
                LayoutParams(0, dp(42), 1f).also {
                    if (index > 0) it.marginStart = dp(7)
                }
            )
        }
        buttonRow.visibility = if (actions.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun text(
        value: String,
        size: Float,
        color: Int,
        bold: Boolean = false
    ): TextView = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun rounded(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun margin(top: Int = 0): LayoutParams =
        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).also {
            it.topMargin = dp(top)
        }

    private fun getString(id: Int, vararg args: Any): String = context.getString(id, *args)

    private data class PanelAction(
        val label: String,
        val style: ActionStyle,
        val onClick: () -> Unit
    )

    private enum class ActionStyle(val background: Int, val textColor: Int) {
        PRIMARY(0x1F4ADE80, MonitorTheme.ACCENT),
        SECONDARY(0x14FFFFFF, MonitorTheme.TEXT),
        DANGER(0x1FF87171, MonitorTheme.DANGER)
    }

    companion object {
        private const val POLL_MS = 700L
        private const val MAX_NOTES_CHARS = 12_000
    }
}
