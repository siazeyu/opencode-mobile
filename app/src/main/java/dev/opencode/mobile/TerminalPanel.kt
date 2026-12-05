package dev.opencode.mobile

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * A compact debug console that runs commands inside the proot guest or, until
 * the first install finishes, in an Android shell.
 *
 * This exists because the Web UI terminal is only usable after the whole
 * OpenChamber server and React shell have booted. The native panel can run a
 * guest command as soon as the rootfs is on disk, which makes it useful while
 * diagnosing a slow or broken startup.
 *
 * One command runs at a time. A small wrapper prints the working directory and
 * exit status after the command, so `cd` survives between submissions.
 */
class TerminalPanel(
    context: Context,
    private val onClose: () -> Unit,
    private val isGuestReady: () -> Boolean
) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()

    private val prefs = Prefs(context)
    private val launcher = ProotLauncher(context)

    private val output = TextView(context)
    private val outputScroll = ScrollView(context)
    private val input = EditText(context)
    private val runButton = TextView(context)
    private val stopButton = TextView(context)
    private val modeBadge = TextView(context)
    private val statusText = TextView(context)

    private val transcript = StringBuilder()

    @Volatile
    private var closed = false

    @Volatile
    private var running = false

    @Volatile
    private var active: Process? = null

    @Volatile
    private var guestCwd = ProotLauncher.RUNTIME_WORKDIR

    @Volatile
    private var hostCwd = context.filesDir.absolutePath

    private var guestMode = false

    /** True until the user picks a mode by hand. */
    private var followRuntime = true

    /** Set when the runtime became ready while a host command was running. */
    private var pendingGuestSwitch = false

    init {
        orientation = VERTICAL
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF151A22.toInt(), 0xFF0B0E14.toInt())
        ).apply {
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), MonitorTheme.STROKE)
        }
        elevation = dp(20).toFloat()
        setPadding(dp(14), dp(12), dp(14), dp(10))

        addView(header())
        addView(statusRow(), margin(top = 8))

        output.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        output.setTextColor(0xFFD7E2EA.toInt())
        output.typeface = Typeface.MONOSPACE
        output.setTextIsSelectable(true)
        output.setLineSpacing(dp(2).toFloat(), 1f)
        output.setPadding(dp(10), dp(9), dp(10), dp(9))
        outputScroll.setBackground(rounded(0xFF07090D.toInt(), 12))
        outputScroll.isFillViewport = true
        outputScroll.addView(
            output,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        addView(
            outputScroll,
            LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).also {
                it.topMargin = dp(8)
            }
        )

        addView(inputRow(), margin(top = 8))

        guestMode = isGuestReady()
        refreshMode()
        append(getString(R.string.terminal_welcome))
        append(getString(if (guestMode) R.string.terminal_guest_intro else R.string.terminal_host_intro))
        appendPrompt()
    }

    private fun header(): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(
            text(getString(R.string.terminal_title), 15f, MonitorTheme.TEXT, bold = true),
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        )

        modeBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
        modeBadge.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        modeBadge.gravity = Gravity.CENTER
        modeBadge.setPadding(dp(7), dp(2), dp(7), dp(2))
        modeBadge.isClickable = true
        modeBadge.contentDescription = getString(R.string.terminal_switch)
        modeBadge.setOnClickListener { toggleMode() }
        row.addView(modeBadge)

        row.addView(
            text(getString(R.string.terminal_switch), 11f, MonitorTheme.BLUE).apply {
                gravity = Gravity.CENTER
                minWidth = dp(38)
                minHeight = dp(38)
                isClickable = true
                contentDescription = getString(R.string.terminal_switch)
                setOnClickListener { toggleMode() }
            }
        )

        row.addView(
            text("✕", 18f, MonitorTheme.MUTED).apply {
                gravity = Gravity.CENTER
                minWidth = dp(38)
                minHeight = dp(38)
                isClickable = true
                contentDescription = getString(R.string.terminal_close)
                setOnClickListener { onClose() }
            }
        )
        return row
    }

    private fun statusRow(): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        statusText.setTextColor(MonitorTheme.MUTED)
        statusText.maxLines = 2
        row.addView(statusText, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        row.addView(
            text(getString(R.string.terminal_clear), 11f, MonitorTheme.MUTED).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(5), 0, dp(5))
                isClickable = true
                contentDescription = getString(R.string.terminal_clear)
                setOnClickListener { clear() }
            }
        )
        return row
    }

    private fun inputRow(): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        input.setTextColor(MonitorTheme.TEXT)
        input.setHintTextColor(MonitorTheme.MUTED)
        input.typeface = Typeface.MONOSPACE
        input.hint = getString(R.string.terminal_input_hint)
        input.setTextIsSelectable(true)
        input.setSingleLine(true)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        input.imeOptions = EditorInfo.IME_ACTION_SEND
        input.setPadding(dp(10), dp(8), dp(10), dp(8))
        input.background = rounded(MonitorTheme.SURFACE_HIGH, 10)
        input.setOnEditorActionListener { _, actionId, event ->
            val enter = event != null &&
                event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEND || enter) {
                submit()
                true
            } else {
                false
            }
        }
        row.addView(
            input,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).also {
                it.marginEnd = dp(6)
            }
        )

        runButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        runButton.setTextColor(MonitorTheme.ACCENT)
        runButton.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        runButton.gravity = Gravity.CENTER
        runButton.text = getString(R.string.terminal_run)
        runButton.setPadding(dp(10), dp(8), dp(10), dp(8))
        runButton.background = rounded(0x1F4ADE80, 10)
        runButton.isClickable = true
        runButton.setOnClickListener { submit() }
        row.addView(runButton)

        stopButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        stopButton.setTextColor(MonitorTheme.DANGER)
        stopButton.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        stopButton.gravity = Gravity.CENTER
        stopButton.text = getString(R.string.terminal_stop)
        stopButton.setPadding(dp(10), dp(8), dp(10), dp(8))
        stopButton.background = rounded(0x1FF87171, 10)
        stopButton.isClickable = true
        stopButton.visibility = View.GONE
        stopButton.setOnClickListener { stop() }
        row.addView(stopButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).also {
            it.marginStart = dp(6)
        })
        return row
    }

    /** Called by the activity when the runtime becomes ready. */
    fun refreshRuntime() {
        if (guestMode || !followRuntime) return
        if (running) {
            pendingGuestSwitch = true
            return
        }
        if (!isGuestReady()) return
        guestMode = true
        refreshMode()
        append("\n[" + getString(R.string.terminal_ready_switch) + "]\n")
        appendPrompt()
    }

    /** Stops a command without closing the panel. */
    fun stop() {
        val process = active ?: return
        runCatching { process.destroy() }
        Thread({
            runCatching {
                if (!process.waitFor(1_200, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                }
            }
        }, "terminal-stop").apply { isDaemon = true }.start()
    }

    /** Stops the current command and ignores any late output. */
    fun close() {
        closed = true
        stop()
    }

    private fun submit() {
        if (running) return
        val command = input.text.toString().trim()
        if (command.isEmpty()) return
        if (guestMode && !isGuestReady()) {
            append("\n[" + getString(R.string.terminal_guest_missing) + "]\n")
            appendPrompt()
            return
        }

        input.setText("")
        append(command + "\n")
        val useGuest = guestMode
        running = true
        setRunningUi(true)

        Thread({ run(command, useGuest) }, "terminal-command").start()
    }

    private fun run(command: String, useGuest: Boolean) {
        try {
            val builder = if (useGuest) guestBuilder(command) else hostBuilder(command)
            val process = builder.start()
            active = process
            // Commands that read stdin (`cat`, `read`, …) must see EOF instead
            // of blocking a worker thread until the panel is closed.
            runCatching { process.outputStream.close() }

            var nextCwd: String? = null
            var status: Int? = null
            BufferedReader(
                InputStreamReader(process.inputStream, StandardCharsets.UTF_8)
            ).use { reader ->
                for (line in reader.lineSequence()) {
                    val clean = line.replace("\r", "")
                    when {
                        clean.startsWith(ProotLauncher.SHELL_PWD_MARKER) ->
                            nextCwd = clean.removePrefix(ProotLauncher.SHELL_PWD_MARKER).trim()

                        clean.startsWith(ProotLauncher.SHELL_STATUS_MARKER) ->
                            status = clean.removePrefix(ProotLauncher.SHELL_STATUS_MARKER)
                                .trim().toIntOrNull()

                        else -> postOutput(clean + "\n")
                    }
                }
            }

            val exit = status ?: runCatching { process.waitFor() }.getOrDefault(-1)
            runCatching { process.waitFor(1, TimeUnit.SECONDS) }
            nextCwd?.takeIf { it.startsWith("/") }?.let { cwd ->
                if (useGuest) guestCwd = cwd else hostCwd = cwd
            }
            ui { finishCommand(exit) }
        } catch (t: Throwable) {
            postOutput("[" + (t.message ?: t.javaClass.simpleName) + "]\n")
            ui { finishCommand(-1) }
        } finally {
            active = null
        }
    }

    private fun guestBuilder(command: String): ProcessBuilder {
        val builder = ProcessBuilder(launcher.shellCommand(command, guestCwd))
        builder.directory(context.filesDir)
        builder.redirectErrorStream(true)
        builder.environment().apply {
            clear()
            putAll(launcher.environment(prefs.port, prefs.password))
        }
        return builder
    }

    private fun hostBuilder(command: String): ProcessBuilder {
        val root = context.filesDir.absolutePath
        val script = buildString {
            append("cd ").append(ProotLauncher.shellQuote(hostCwd))
                .append(" 2>/dev/null || cd ").append(ProotLauncher.shellQuote(root)).append('\n')
            append("{\n")
            append(command)
            append("\n}\n")
            append("__ocm_status=\$?\n")
            append("printf '\\n").append(ProotLauncher.SHELL_PWD_MARKER).append("%s\\n' \"\$PWD\"\n")
            append("printf '").append(ProotLauncher.SHELL_STATUS_MARKER).append("%s\\n' \"\$__ocm_status\"\n")
        }
        val builder = ProcessBuilder("/system/bin/sh", "-c", script)
        builder.directory(context.filesDir)
        builder.redirectErrorStream(true)
        builder.environment().apply {
            put("HOME", root)
            put("TMPDIR", context.cacheDir.absolutePath)
        }
        return builder
    }

    private fun finishCommand(exit: Int) {
        running = false
        setRunningUi(false)
        if (exit != 0) {
            append("[" + getString(R.string.terminal_exit_code, exit) + "]\n")
        }
        if (pendingGuestSwitch) {
            pendingGuestSwitch = false
            refreshRuntime()
            if (!guestMode) appendPrompt()
            return
        }
        appendPrompt()
    }

    private fun setRunningUi(activeNow: Boolean) {
        runButton.isEnabled = !activeNow
        runButton.alpha = if (activeNow) 0.45f else 1f
        stopButton.visibility = if (activeNow) View.VISIBLE else View.GONE
    }

    private fun toggleMode() {
        if (!guestMode && !isGuestReady()) {
            append("\n[" + getString(R.string.terminal_guest_missing) + "]\n")
            appendPrompt()
            return
        }
        guestMode = !guestMode
        followRuntime = false
        refreshMode()
        val message = if (guestMode) {
            R.string.terminal_switched_guest
        } else {
            R.string.terminal_switched_host
        }
        append("\n[" + getString(message) + "]\n")
        appendPrompt()
    }

    private fun refreshMode() {
        if (guestMode) {
            modeBadge.text = getString(R.string.terminal_mode_guest)
            modeBadge.setTextColor(MonitorTheme.ACCENT)
            modeBadge.background = rounded(0x1F4ADE80, 999)
            statusText.text = getString(R.string.terminal_guest_status)
        } else {
            modeBadge.text = getString(R.string.terminal_mode_host)
            modeBadge.setTextColor(MonitorTheme.BLUE)
            modeBadge.background = rounded(0x1F60A5FA, 999)
            statusText.text = getString(
                if (isGuestReady()) R.string.terminal_host_ready_status
                else R.string.terminal_host_status
            )
        }
    }

    private fun appendPrompt() {
        val prompt = if (guestMode) {
            "root@opencode:$guestCwd# "
        } else {
            "android@device:$hostCwd$ "
        }
        append(prompt)
    }

    private fun append(value: String) {
        transcript.append(value)
        if (transcript.length > MAX_TRANSCRIPT_CHARS) {
            val overflow = transcript.length - MAX_TRANSCRIPT_CHARS
            val cut = transcript.indexOf("\n", overflow)
            transcript.delete(0, if (cut >= 0) cut + 1 else overflow)
        }
        output.text = transcript
        outputScroll.post { outputScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun clear() {
        transcript.setLength(0)
        output.text = ""
        appendPrompt()
    }

    private fun getString(id: Int, vararg args: Any): String = context.getString(id, *args)

    private fun postOutput(value: String) {
        post { if (!closed) append(stripAnsi(value)) }
    }

    /** Removes CSI/OSC colour and cursor sequences so plain output stays readable. */
    private fun stripAnsi(value: String): String {
        if (value.indexOf('\u001B') < 0) return value
        return value
            .replace(ANSI_CSI, "")
            .replace(ANSI_OSC, "")
    }

    private fun ui(block: () -> Unit) {
        post { if (!closed) block() }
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

    companion object {
        private const val MAX_TRANSCRIPT_CHARS = 120_000
        private val ANSI_CSI = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
        private val ANSI_OSC = Regex("\u001B\\][^\u0007]*(?:\u0007|\u001B\\\\)")
    }
}
