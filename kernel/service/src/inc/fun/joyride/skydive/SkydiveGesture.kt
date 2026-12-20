package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject

/** A continued stroke keeps one Android pointer down across separate commands. Main thread only. */
internal class SkydiveGesture(private val ax: SkydiveWindows, private val screen: Rect,
    private val overlay: SkydiveOverlays, private val holdLimitMs: Long) {
    private val main = Handler(Looper.getMainLooper())
    private var held: Touch? = null
    private var lastId = 0L

    private inner class Touch(val id: Long, var x: Float, var y: Float) {
        var stroke = StrokeDescription(at(x, y), 0, 16, true)
        var pending = false
        var cancelled = false
        val expiry = Runnable { if (held === this) cancel() }

        fun send(done: (Boolean) -> Unit) {
            pending = true
            dispatch(stroke) { ok ->
                pending = false
                if (!ok) clear()
                if (cancelled && ok) release {}
                done(ok && !cancelled)
            }
        }

        fun clear() {
            main.removeCallbacks(expiry)
            if (held === this) held = null
        }

        fun release(done: (Boolean) -> Unit) {
            clear()
            // Only continue the original pointer. Never retry a failed release as a new tap.
            dispatch(stroke.continueStroke(at(x, y), 0, 1, false), done)
        }
    }

    fun cancel(id: Long? = null) {
        // A cancel may arrive before its down, or after a later gesture has begun.
        if (id != null) {
            if (id < lastId) return
            lastId = id
        }
        val touch = held ?: return
        if (touch.cancelled) return
        touch.cancelled = true
        main.removeCallbacks(touch.expiry)
        if (!touch.pending) touch.release {}
    }

    private fun at(x: Float, y: Float) = Path().apply { moveTo(x, y) }

    fun apply(method: String, p: JSONObject, width: Int, height: Int, done: (Boolean) -> Unit) {
        val sx = screen.width().toFloat() / width
        val sy = screen.height().toFloat() / height
        val x = p.optInt("x", p.optInt("from_x", -1)) * sx
        val y = p.optInt("y", p.optInt("from_y", -1)) * sy
        if (!screen.contains(x.toInt(), y.toInt())) return done(false)
        val phase = p.optString("phase")
        val id = p.optLong("gesture_id", -1)
        val touch = held
        if (touch != null && (touch.pending || touch.cancelled || method != "drag" ||
                id != touch.id || id <= 0 || (phase != "move" && phase != "up"))) return done(false)
        if (phase == "down" && id <= lastId) return done(false)
        when (method) {
            "skydive_cursor" -> {
                overlay.glideTo(x, y, 140)
                done(true)
            }
            "click" -> {
                val holdMs = if (p.optString("mouse_button") == "right") 650L else 60L
                overlay.glideTo(x, y, 140)
                main.postDelayed({
                    overlay.tapPulse(x, y)
                    dispatch(StrokeDescription(at(x, y), 0, holdMs), done)
                }, 145)
            }
            "double_tap" -> {
                overlay.glideTo(x, y, 140)
                main.postDelayed({
                    overlay.tapPulse(x, y)
                    dispatch(StrokeDescription(at(x, y), 0, 45)) { firstOk ->
                        if (!firstOk) {
                            done(false)
                        } else {
                            main.postDelayed({
                                overlay.tapPulse(x, y)
                                dispatch(StrokeDescription(at(x, y), 0, 45), done)
                            }, 75)
                        }
                    }
                }, 145)
            }
            "pinch" -> {
                val zoomIn = p.optBoolean("zoom_in", true)
                val span = minOf(screen.width(), screen.height()) * 0.22f
                val startOffset = if (zoomIn) span * 0.25f else span
                val endOffset = if (zoomIn) span else span * 0.25f
                val x1Start = (x - startOffset).coerceIn(10f, screen.width() - 10f)
                val x1End = (x - endOffset).coerceIn(10f, screen.width() - 10f)
                val x2Start = (x + startOffset).coerceIn(10f, screen.width() - 10f)
                val x2End = (x + endOffset).coerceIn(10f, screen.width() - 10f)
                val path1 = Path().apply { moveTo(x1Start, y); lineTo(x1End, y) }
                val path2 = Path().apply { moveTo(x2Start, y); lineTo(x2End, y) }
                overlay.glideTo(x, y, 100)
                main.postDelayed({
                    val gesture = GestureDescription.Builder()
                        .addStroke(StrokeDescription(path1, 0, 320))
                        .addStroke(StrokeDescription(path2, 0, 320))
                        .build()
                    dispatchBuilt(gesture, done)
                }, 110)
            }
            "drag" -> when (phase) {
                "down" -> {
                    overlay.point(x, y, true)
                    lastId = id
                    val next = Touch(id, x, y)
                    held = next
                    main.postDelayed(next.expiry, holdLimitMs)
                    next.send(done)
                }
                "move" -> {
                    if (touch == null) return done(false)
                    // Android rejects an empty continuation. Keep the existing pointer instead.
                    if (x == touch.x && y == touch.y) return done(true)
                    overlay.point(x, y, false)
                    val path = at(touch.x, touch.y).apply { lineTo(x, y) }
                    touch.stroke = touch.stroke.continueStroke(path, 0, 32, true)
                    touch.x = x
                    touch.y = y
                    touch.send(done)
                }
                "up" -> if (touch != null && touch.x == x && touch.y == y) touch.release(done) else done(false)
                "" -> {
                    val endX = p.getInt("to_x") * sx
                    val endY = p.getInt("to_y") * sy
                    val durationMs = p.optLong("duration_ms", 240L).coerceIn(120L, 1200L)
                    val path = at(x, y).apply { lineTo(endX, endY) }
                    overlay.glideTo(x, y, 110)
                    main.postDelayed({
                        overlay.glideTo(endX, endY, durationMs)
                        dispatch(StrokeDescription(path, 0, durationMs), done)
                    }, 115)
                }
                else -> done(false)
            }
            else -> done(false)
        }
    }

    private fun dispatch(stroke: StrokeDescription, done: (Boolean) -> Unit) {
        dispatchBuilt(GestureDescription.Builder().addStroke(stroke).build(), done)
    }

    private fun dispatchBuilt(gesture: GestureDescription, done: (Boolean) -> Unit) {
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(description: GestureDescription) = done(true)
            override fun onCancelled(description: GestureDescription) = done(false)
        }
        val accepted = try { ax.dispatchGesture(gesture, callback, main) }
        catch (e: RuntimeException) {
            Log.w("OpenSky", "Touch dispatch failed", e)
            false
        }
        if (!accepted) done(false)
    }
}
