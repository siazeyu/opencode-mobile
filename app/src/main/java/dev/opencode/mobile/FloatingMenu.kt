package dev.opencode.mobile

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * In-app floating button with an edge-dock ("hidden") state and a small action
 * menu.
 *
 * It is a normal view inside the activity's FrameLayout, not a system overlay,
 * so it needs no SYSTEM_ALERT_WINDOW permission and disappears with the app.
 * Dragging it near an edge snaps it half off-screen with reduced alpha; tapping
 * a docked bubble pulls it back in and opens the menu.
 */
class FloatingMenu(
    private val activity: Activity,
    private val root: FrameLayout,
    actions: List<Action>
) {

    data class Action(val label: String, val onSelect: () -> Unit)

    private val density = activity.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()

    private val slop = ViewConfiguration.get(activity).scaledTouchSlop

    private val bubble = TextView(activity).apply {
        text = "≡"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
        setTextColor(MonitorTheme.TEXT)
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        gravity = Gravity.CENTER
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF1B2433.toInt(), 0xFF0B0E14.toInt())
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(1), 0x804ADE80.toInt())
        }
        elevation = dp(12).toFloat()
        alpha = 0.95f
        contentDescription = activity.getString(R.string.fab_menu)
    }

    private val menu = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xF2161B24.toInt(), 0xF20B0E14.toInt())
        ).apply {
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), 0x33FFFFFF)
        }
        elevation = dp(16).toFloat()
        setPadding(dp(8), dp(8), dp(8), dp(8))
        visibility = View.GONE
    }

    var isOpen = false
        private set

    private var scrim: View? = null
    private var docked = false
    private var dockLeft = false

    init {
        root.addView(
            bubble,
            FrameLayout.LayoutParams(dp(52), dp(52), Gravity.TOP or Gravity.START)
        )
        root.addView(
            menu,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            )
        )
        menu.addView(menuHeader())
        actions.forEach { menu.addView(itemView(it)) }
        bubble.setOnTouchListener(Drag())

        bubble.post {
            bubble.x = (root.width - bubble.width).toFloat()
            bubble.y = (root.height * 0.34f)
        }

        // The IME resizes the window; keep the bubble inside the visible area
        // without closing the menu.
        root.addOnLayoutChangeListener { _, _, _, right, bottom, _, _, oldRight, oldBottom ->
            if (right != oldRight || bottom != oldBottom) clamp()
        }
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        scrim?.let { root.removeView(it) }
        scrim = null
        menu.animate().alpha(0f).setDuration(120).withEndAction {
            // open() may have run during the fade; only hide if still closed.
            if (!isOpen) menu.visibility = View.GONE
        }.start()
    }

    private fun menuHeader(): TextView = TextView(activity).apply {
        text = activity.getString(R.string.fab_menu_title)
        setTextColor(MonitorTheme.MUTED)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        letterSpacing = 0.08f
        setPadding(dp(12), dp(6), dp(12), dp(8))
    }

    private fun itemView(action: Action): TextView = TextView(activity).apply {
        text = action.label
        setTextColor(0xFFE8ECF2.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setPadding(dp(14), dp(11), dp(14), dp(11))
        background = itemBackground()
        isClickable = true
        isFocusable = true
        setOnClickListener {
            close()
            action.onSelect()
        }
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.alpha = 0.6f
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.alpha = 1f
            }
            false
        }
    }

    /** Rounded pressed highlight without pulling in a theme-dependent ripple. */
    private fun itemBackground(): StateListDrawable {
        val pressed = GradientDrawable().apply {
            setColor(0x1F4ADE80)
            cornerRadius = dp(12).toFloat()
        }
        val normal = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dp(12).toFloat()
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    private fun open() {
        // The bubble animates in from the dock edge; lay the menu out against
        // where it will end up, not against the half-off-screen start position.
        var anchorX = bubble.x
        if (docked) {
            anchorX = if (dockLeft) {
                dp(8).toFloat()
            } else {
                (root.width - bubble.width - dp(8)).toFloat()
            }
            bubble.animate()
                .x(anchorX)
                .alpha(0.95f)
                .setDuration(160)
                .start()
            docked = false
        }
        isOpen = true

        val scrimView = View(activity).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { close() }
        }
        root.addView(
            scrimView,
            root.indexOfChild(bubble),
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        scrim = scrimView

        menu.animate().cancel()
        menu.visibility = View.VISIBLE
        menu.alpha = 0f
        menu.post {
            positionMenu(anchorX)
            menu.animate().alpha(1f).setDuration(120).start()
        }
    }

    private fun positionMenu(anchorX: Float = bubble.x) {
        val margin = dp(8).toFloat()
        val gap = dp(10).toFloat()
        val width = menu.width
        val height = menu.height

        var x = if (anchorX + bubble.width / 2f < root.width / 2f) {
            anchorX + bubble.width + gap
        } else {
            anchorX - width - gap
        }
        x = x.coerceIn(margin, (root.width - width - margin).coerceAtLeast(margin))

        var y = bubble.y + (bubble.height - height) / 2f
        y = y.coerceIn(margin, (root.height - height - margin).coerceAtLeast(margin))

        menu.x = x
        menu.y = y
    }

    private fun dock() {
        dockLeft = bubble.x + bubble.width / 2f < root.width / 2f
        val target = if (dockLeft) {
            -bubble.width * 0.45f
        } else {
            root.width - bubble.width * 0.55f
        }
        bubble.animate().x(target).alpha(0.55f).setDuration(180).start()
        docked = true
    }

    private fun clamp() {
        if (bubble.width == 0) return
        bubble.x = bubble.x.coerceIn(
            -bubble.width * 0.45f,
            (root.width - bubble.width * 0.55f).coerceAtLeast(0f)
        )
        bubble.y = bubble.y.coerceIn(
            0f,
            (root.height - bubble.height).toFloat().coerceAtLeast(0f)
        )
        if (isOpen && menu.visibility == View.VISIBLE) positionMenu()
    }

    private inner class Drag : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0f
        private var startY = 0f
        private var moved = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = bubble.x
                    startY = bubble.y
                    moved = false
                    bubble.animate().cancel()
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) {
                        moved = true
                        if (isOpen) close()
                    }
                    if (moved) {
                        bubble.x = (startX + dx).coerceIn(
                            -bubble.width * 0.45f,
                            (root.width - bubble.width * 0.55f).coerceAtLeast(0f)
                        )
                        bubble.y = (startY + dy).coerceIn(
                            0f,
                            (root.height - bubble.height).toFloat().coerceAtLeast(0f)
                        )
                        bubble.alpha = 0.95f
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        dock()
                    } else if (isOpen) {
                        close()
                    } else {
                        open()
                    }
                }
            }
            return true
        }
    }
}
