package dev.opencode.mobile

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.roundToInt

/** Shared palette for the native chrome around the WebView. */
object MonitorTheme {
    val BG = Color.rgb(7, 9, 13)
    val SURFACE = Color.rgb(17, 20, 27)
    val SURFACE_HIGH = Color.rgb(23, 27, 36)
    val TEXT = Color.rgb(245, 247, 250)
    val MUTED = Color.rgb(154, 164, 178)
    val ACCENT = Color.rgb(74, 222, 128)
    val BLUE = Color.rgb(96, 165, 250)
    val WARNING = Color.rgb(251, 191, 36)
    val DANGER = Color.rgb(248, 113, 113)
    val STROKE = 0x33FFFFFF
}

data class SystemSnapshot(
    val cpuPercent: Float?,
    val memoryUsed: Long,
    val memoryTotal: Long,
    val storageUsed: Long,
    val storageTotal: Long,
    val batteryPercent: Int?,
    val charging: Boolean,
    val batteryTempC: Float?,
    val network: String,
    val phase: RuntimeState.Phase,
    val runtimeMessage: String,
    val uptimeMs: Long
)

/**
 * Small, permission-free device monitor. CPU comes from /proc/stat deltas,
 * memory from ActivityManager, storage from StatFs, battery from the sticky
 * BATTERY_CHANGED broadcast and the network from ConnectivityManager.
 */
class SystemMonitor(private val context: Context) {

    private var lastCpuTotal = 0L
    private var lastCpuIdle = 0L

    fun snapshot(): SystemSnapshot {
        val memory = memory()
        val storage = storage()
        val battery = battery()
        return SystemSnapshot(
            cpuPercent = cpu(),
            memoryUsed = memory.first,
            memoryTotal = memory.second,
            storageUsed = storage.first,
            storageTotal = storage.second,
            batteryPercent = battery.first,
            charging = battery.second,
            batteryTempC = battery.third,
            network = network(),
            phase = RuntimeState.phase,
            runtimeMessage = RuntimeState.message,
            uptimeMs = SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()
        )
    }

    private fun cpu(): Float? = runCatching {
        val line = File("/proc/stat").bufferedReader().use { it.readLine() } ?: return null
        val parts = line.trim().split(Regex("\\s+")).drop(1)
            .mapNotNull { it.toLongOrNull() }
        if (parts.size < 4) return null
        val idle = parts[3] + (parts.getOrNull(4) ?: 0L)
        val total = parts.sum()
        val deltaTotal = total - lastCpuTotal
        val deltaIdle = idle - lastCpuIdle
        lastCpuTotal = total
        lastCpuIdle = idle
        if (deltaTotal <= 0L) return null
        ((deltaTotal - deltaIdle).toFloat() / deltaTotal * 100f).coerceIn(0f, 100f)
    }.getOrNull()

    private fun memory(): Pair<Long, Long> = runCatching {
        val manager = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        (info.totalMem - info.availMem) to info.totalMem
    }.getOrDefault(0L to 0L)

    private fun storage(): Pair<Long, Long> = runCatching {
        val stat = android.os.StatFs(context.filesDir.absolutePath)
        val total = stat.totalBytes
        (total - stat.availableBytes) to total
    }.getOrDefault(0L to 0L)

    /** percent, charging, temperature °C */
    private fun battery(): Triple<Int?, Boolean, Float?> {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return Triple(null, false, null)
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else null
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val tempRaw = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val temp = if (tempRaw == Int.MIN_VALUE) null else tempRaw / 10f
        return Triple(percent, charging, temp)
    }

    private fun network(): String = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return "离线"
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return "离线"
        when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "已连接"
        }
    }.getOrDefault("离线")

    companion object {
        fun phaseLabel(phase: RuntimeState.Phase): String = when (phase) {
            RuntimeState.Phase.IDLE -> "空闲"
            RuntimeState.Phase.INSTALLING -> "准备中"
            RuntimeState.Phase.STARTING -> "启动中"
            RuntimeState.Phase.READY -> "运行中"
            RuntimeState.Phase.ERROR -> "异常"
        }

        fun phaseColor(phase: RuntimeState.Phase): Int = when (phase) {
            RuntimeState.Phase.READY -> MonitorTheme.ACCENT
            RuntimeState.Phase.ERROR -> MonitorTheme.DANGER
            RuntimeState.Phase.INSTALLING, RuntimeState.Phase.STARTING -> MonitorTheme.WARNING
            RuntimeState.Phase.IDLE -> MonitorTheme.MUTED
        }

        fun formatBytes(bytes: Long): String {
            if (bytes <= 0L) return "0 B"
            val units = arrayOf("B", "KB", "MB", "GB", "TB")
            var value = bytes.toDouble()
            var index = 0
            while (value >= 1024 && index < units.lastIndex) {
                value /= 1024
                index += 1
            }
            return if (index == 0) {
                "${value.toLong()} ${units[index]}"
            } else {
                String.format(Locale.US, "%.1f %s", value, units[index])
            }
        }

        fun formatDuration(ms: Long): String {
            val totalMinutes = (ms / 60_000L).coerceAtLeast(0L)
            val hours = totalMinutes / 60
            val minutes = totalMinutes % 60
            return if (hours > 0) "${hours} 小时 ${minutes} 分" else "${minutes} 分"
        }
    }
}

/**
 * Live monitor card. It is a plain view (no Dialog) so it can float next to the
 * bubble and share the activity's window.
 */
class MonitorPanel(
    context: Context,
    private val monitor: SystemMonitor,
    private val onClose: () -> Unit
) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()

    private val statusDot = View(context)
    private val statusText = TextView(context)
    private val statusDetail = TextView(context)
    private val cpuValue = TextView(context)
    private val memoryValue = TextView(context)
    private val storageValue = TextView(context)
    private val batteryValue = TextView(context)
    private val networkValue = TextView(context)
    private val uptimeValue = TextView(context)
    private val sparkline = SparklineView(context)
    private val memoryBar = MeterView(context)
    private val storageBar = MeterView(context)

    init {
        orientation = VERTICAL
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xF211141B.toInt(), 0xF20B0E14.toInt())
        ).apply {
            cornerRadius = dp(22).toFloat()
            setStroke(dp(1), MonitorTheme.STROKE)
        }
        elevation = dp(20).toFloat()
        setPadding(dp(18), dp(16), dp(18), dp(14))

        addView(header())
        addView(statusCard(), margin(top = 12))
        addView(metricHeader("CPU", cpuValue), margin(top = 16))
        addView(sparkline, LayoutParams(LayoutParams.MATCH_PARENT, dp(46)).also {
            it.topMargin = dp(6)
        })
        addView(metricHeader("内存", memoryValue), margin(top = 14))
        addView(memoryBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(6)).also {
            it.topMargin = dp(7)
        })
        addView(metricHeader("存储", storageValue), margin(top = 14))
        addView(storageBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(6)).also {
            it.topMargin = dp(7)
        })

        val grid = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        grid.addView(metricCard("电池", batteryValue), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).also {
            it.marginEnd = dp(6)
        })
        grid.addView(metricCard("网络", networkValue), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(grid, margin(top = 12))

        addView(metricHeader("运行时长", uptimeValue), margin(top = 12))
        addView(text("每 1 秒刷新 · 仅统计本机", 10f, MonitorTheme.MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        })
    }

    fun refresh(snapshot: SystemSnapshot = monitor.snapshot()) {
        statusDot.background = oval(SystemMonitor.phaseColor(snapshot.phase))
        statusText.text = SystemMonitor.phaseLabel(snapshot.phase)
        statusDetail.text = when {
            snapshot.phase == RuntimeState.Phase.READY -> "本地服务已就绪"
            snapshot.runtimeMessage.isNotBlank() -> snapshot.runtimeMessage
            else -> "本地运行时"
        }

        cpuValue.text = snapshot.cpuPercent?.let { "${it.roundToInt()}%" } ?: "—"
        sparkline.push(snapshot.cpuPercent)

        memoryValue.text = if (snapshot.memoryTotal > 0) {
            "${SystemMonitor.formatBytes(snapshot.memoryUsed)} / ${SystemMonitor.formatBytes(snapshot.memoryTotal)}"
        } else {
            "—"
        }
        memoryBar.set(fraction(snapshot.memoryUsed, snapshot.memoryTotal))

        storageValue.text = if (snapshot.storageTotal > 0) {
            "${SystemMonitor.formatBytes(snapshot.storageUsed)} / ${SystemMonitor.formatBytes(snapshot.storageTotal)}"
        } else {
            "—"
        }
        storageBar.set(fraction(snapshot.storageUsed, snapshot.storageTotal))

        val battery = snapshot.batteryPercent?.let { percent ->
            buildString {
                append(percent).append('%')
                if (snapshot.charging) append(" · 充电中")
                snapshot.batteryTempC?.let {
                    append(" · ").append(String.format(Locale.US, "%.1f°C", it))
                }
            }
        } ?: "—"
        batteryValue.text = battery
        networkValue.text = snapshot.network
        uptimeValue.text = SystemMonitor.formatDuration(snapshot.uptimeMs)
    }

    private fun fraction(used: Long, total: Long): Float =
        if (total <= 0L) 0f else (used.toFloat() / total).coerceIn(0f, 1f)

    private fun header(): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(text("系统监控", 16f, MonitorTheme.TEXT, bold = true), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        row.addView(text("LIVE", 9f, MonitorTheme.ACCENT).apply {
            gravity = Gravity.CENTER
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = rounded(0x1F4ADE80, 999)
        })
        row.addView(text("✕", 18f, MonitorTheme.MUTED).apply {
            gravity = Gravity.CENTER
            minWidth = dp(40)
            minHeight = dp(40)
            isClickable = true
            contentDescription = "关闭系统监控"
            setOnClickListener { onClose() }
        })
        return row
    }

    private fun statusCard(): View {
        val card = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(9), dp(11), dp(9))
            background = rounded(MonitorTheme.SURFACE_HIGH, 14)
        }
        statusDot.background = oval(MonitorTheme.MUTED)
        card.addView(statusDot, LayoutParams(dp(8), dp(8)))
        val column = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        statusText.setTextColor(MonitorTheme.TEXT)
        statusText.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        statusDetail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        statusDetail.setTextColor(MonitorTheme.MUTED)
        statusDetail.maxLines = 2
        statusDetail.ellipsize = android.text.TextUtils.TruncateAt.END
        column.addView(statusText)
        column.addView(statusDetail, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).also {
            it.topMargin = dp(2)
        })
        card.addView(column, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).also {
            it.marginStart = dp(9)
        })
        return card
    }

    private fun metricHeader(label: String, value: TextView): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(text(label, 11f, MonitorTheme.MUTED), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        value.setTextColor(MonitorTheme.TEXT)
        value.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        row.addView(value)
        return row
    }

    private fun metricCard(label: String, value: TextView): View {
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = rounded(MonitorTheme.SURFACE, 12)
        }
        card.addView(text(label, 10f, MonitorTheme.MUTED))
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        value.setTextColor(MonitorTheme.TEXT)
        value.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        value.maxLines = 1
        value.ellipsize = android.text.TextUtils.TruncateAt.END
        card.addView(value, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).also {
            it.topMargin = dp(3)
        })
        return card
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false): TextView =
        TextView(context).apply {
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

    private fun oval(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun margin(top: Int = 0, bottom: Int = 0): LayoutParams =
        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).also {
            it.topMargin = dp(top)
            it.bottomMargin = dp(bottom)
        }
}

/** Rounded usage bar with a colour that follows the load. */
class MeterView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x1AFFFFFF
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private var fraction = 0f
    private var fillColor = MonitorTheme.ACCENT

    fun set(value: Float) {
        fraction = value.coerceIn(0f, 1f)
        fillColor = when {
            fraction >= 0.88f -> MonitorTheme.DANGER
            fraction >= 0.7f -> MonitorTheme.WARNING
            else -> MonitorTheme.ACCENT
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val radius = h / 2f
        canvas.drawRoundRect(0f, 0f, width.toFloat(), h, radius, radius, track)
        if (fraction > 0f) {
            val w = (width * fraction).coerceAtLeast(h)
            fill.color = fillColor
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, fill)
        }
    }
}

/** Compact CPU history graph with a soft gradient fill. */
class SparklineView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val values = ArrayDeque<Float>()
    private val maxPoints = 64
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.7f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val area = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
        color = 0x14FFFFFF
    }
    private val rect = RectF()

    fun push(percent: Float?) {
        if (percent == null) return
        if (values.size >= maxPoints) values.removeFirst()
        values.addLast(percent.coerceIn(0f, 100f))
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val top = h * 0.12f
        val bottom = h * 0.88f
        canvas.drawLine(0f, top, w, top, grid)
        canvas.drawLine(0f, (top + bottom) / 2f, w, (top + bottom) / 2f, grid)
        canvas.drawLine(0f, bottom, w, bottom, grid)

        if (values.isEmpty()) return
        val step = if (values.size <= 1) w else w / (values.size - 1)
        val path = Path()
        values.forEachIndexed { index, value ->
            val x = index * step
            val y = bottom - (bottom - top) * (value / 100f)
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }

        val shader = LinearGradient(0f, 0f, w, 0f, MonitorTheme.BLUE, MonitorTheme.ACCENT, Shader.TileMode.CLAMP)
        line.shader = shader
        canvas.drawPath(path, line)

        val lastX = (values.size - 1) * step
        val lastY = bottom - (bottom - top) * (values.last() / 100f)
        val fillPath = Path(path).apply {
            lineTo(lastX, bottom)
            lineTo(0f, bottom)
            close()
        }
        area.shader = LinearGradient(
            0f, top, 0f, bottom,
            intArrayOf(0x334ADE80, 0x004ADE80),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(fillPath, area)
        line.shader = null
        canvas.drawCircle(lastX, lastY, 2.4f * density, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = MonitorTheme.ACCENT
        })
    }
}
