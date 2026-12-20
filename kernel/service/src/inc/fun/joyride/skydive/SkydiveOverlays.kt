package inc.`fun`.joyride.skydive

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.view.WindowManager.LayoutParams.*
import android.widget.*
import inc.`fun`.joyride.R
import org.json.JSONObject
import kotlin.math.roundToInt

/** The cursor, ink and messages never intercept user touches. */
internal class SkydiveOverlays(private val ax: SkydiveWindows, announcementMs: Long) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private fun dp(v: Int) = (v * ax.resources.displayMetrics.density).roundToInt()
    private fun layout(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(w, h, TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or flags, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    private val topInset = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
    private val ink = SkydiveInk(ax)
    private val pointer = SkydivePointer(ax)
    private val layer = FrameLayout(ax).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(ink, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
    }
    init {
        pointer.connecting()
        runCatching {
            wm.addView(layer, layout(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or FLAG_NOT_FOCUSABLE or FLAG_KEEP_SCREEN_ON))
        }
    }

    fun connected(voice: Boolean) {
        if (voice) pointer.greet() else pointer.finishConnecting()
    }

    fun dismissGreeting() = pointer.dismissGreeting()

    fun announce(value: String) = false

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            ink.clear()
            return true
        }
        return ink.add(params, width, height)
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 70) {
        pointer.point(x, y, press, travelMs)
    }

    fun glideTo(x: Float, y: Float, travelMs: Long = 70) {
        pointer.glideTo(x, y, travelMs)
    }

    fun tapPulse(x: Float, y: Float) {
        pointer.tapPulse(x, y)
    }

    fun targetChanged(available: Boolean) {
        ink.clear()
        pointer.targetChanged(available)
    }

    private var confirmPanel: View? = null

    fun showConfirmation(summary: String, onDecision: (Boolean) -> Unit) {
        dismissConfirmation()
        val panel = LinearLayout(ax).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(0xf0141418.toInt())
                cornerRadius = dp(20).toFloat()
                setStroke(maxOf(1, dp(1)), 0x6667b3ff)
            }
            addView(TextView(ax).apply {
                text = summary
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Color.WHITE)
            })
            val row = LinearLayout(ax).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(10), 0, 0)
            }
            fun btn(label: String, primary: Boolean, decision: Boolean) = Button(ax).apply {
                text = label
                isAllCaps = false
                textSize = 13f
                stateListAnimator = null
                setTextColor(if (primary) Color.BLACK else Color.WHITE)
                setPadding(dp(16), 0, dp(16), 0)
                minWidth = 0
                minHeight = dp(36)
                background = GradientDrawable().apply {
                    cornerRadius = dp(100).toFloat()
                    setColor(if (primary) Color.WHITE else 0xff2b2b33.toInt())
                }
                setOnClickListener {
                    dismissConfirmation()
                    onDecision(decision)
                }
            }
            row.addView(btn("Cancel", false, false))
            row.addView(btn("Allow", true, true), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = dp(8)
            })
            addView(row)
        }
        confirmPanel = panel
        val params = layout(WRAP_CONTENT, WRAP_CONTENT, 0).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(48)
            title = "Sky confirmation"
        }
        runCatching { wm.addView(panel, params) }
    }

    fun dismissConfirmation() {
        val panel = confirmPanel ?: return
        confirmPanel = null
        if (panel.parent != null) runCatching { wm.removeViewImmediate(panel) }
    }

    fun showEndPill(message: String): Boolean = false

    override fun close() {
        dismissConfirmation()
        targetChanged(false)
        if (layer.parent != null) runCatching { wm.removeViewImmediate(layer) }
    }
}
