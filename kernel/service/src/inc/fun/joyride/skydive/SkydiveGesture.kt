package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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

    private fun whenHumanIdle(startedAt: Long = SystemClock.uptimeMillis(), run: () -> Unit) {
        if (!ax.isHumanTouchActive() || SystemClock.uptimeMillis() - startedAt >= 480L) {
            run()
        } else {
            main.postDelayed({ whenHumanIdle(startedAt, run) }, 35L)
        }
    }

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
                overlay.glideTo(x, y, 70)
                done(true)
            }
            "click" -> whenHumanIdle {
                val holdMs = if (p.optString("mouse_button") == "right") 550L else 38L
                overlay.glideTo(x, y, 70)
                main.postDelayed({
                    overlay.tapPulse(x, y)
                    dispatch(StrokeDescription(at(x, y), 0, holdMs), done)
                }, 72)
            }
            "double_tap" -> whenHumanIdle {
                overlay.glideTo(x, y, 70)
                main.postDelayed({
                    overlay.tapPulse(x, y)
                    dispatch(StrokeDescription(at(x, y), 0, 35)) { firstOk ->
                        if (!firstOk) {
                            done(false)
                        } else {
                            main.postDelayed({
                                overlay.tapPulse(x, y)
                                dispatch(StrokeDescription(at(x, y), 0, 35), done)
                            }, 55)
                        }
                    }
                }, 72)
            }
            "pinch" -> whenHumanIdle {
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
                overlay.glideTo(x, y, 70)
                main.postDelayed({
                    val gesture = GestureDescription.Builder()
                        .addStroke(StrokeDescription(path1, 0, 260))
                        .addStroke(StrokeDescription(path2, 0, 260))
                        .build()
                    dispatchBuilt(gesture, done)
                }, 72)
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
                "" -> whenHumanIdle {
                    val endX = p.getInt("to_x") * sx
                    val endY = p.getInt("to_y") * sy
                    val durationMs = p.optLong("duration_ms", 210L).coerceIn(100L, 1000L)
                    val path = at(x, y).apply { lineTo(endX, endY) }
                    overlay.glideTo(x, y, 72)
                    main.postDelayed({
                        overlay.glideTo(endX, endY, durationMs)
                        dispatch(StrokeDescription(path, 0, durationMs), done)
                    }, 75)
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
        ax.setInjectingGesture(true)
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(description: GestureDescription) {
                ax.setInjectingGesture(false)
                try { done(true) } catch (t: Throwable) {
                    Log.w("OpenSky", "Gesture completion recovered: ${t.javaClass.simpleName}")
                }
            }
            override fun onCancelled(description: GestureDescription) {
                ax.setInjectingGesture(false)
                try { done(false) } catch (t: Throwable) {
                    Log.w("OpenSky", "Gesture cancel recovered: ${t.javaClass.simpleName}")
                }
            }
        }
        val accepted = try { ax.dispatchGesture(gesture, callback, main) }
        catch (e: RuntimeException) {
            Log.w("OpenSky", "Touch dispatch failed", e)
            false
        }
        if (!accepted) {
            ax.setInjectingGesture(false)
            done(false)
        }
    }
}
