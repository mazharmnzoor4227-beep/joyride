package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import inc.`fun`.joyride.AgentMode
import inc.`fun`.joyride.GeminiConfigStore
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

class SkydiveForeground : android.app.Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }

    private val main = Handler(Looper.getMainLooper())
    private val timing by lazy {
        JSONObject(assets.open("skydive/timing.json").bufferedReader().use { it.readText() })
    }
    private val transport get() = timing.getJSONObject("transport")
    private val handshakeMs get() = transport.getInt("skydiveHandshakeMs")
    private val deadline = Runnable { end("Gemini connection timed out") }
    private val startMs = SystemClock.elapsedRealtime()

    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var gemini: GeminiLiveSession? = null
    private var target: SkydiveWindows.Target? = null
    private var mode: AgentMode = AgentMode.FAST
    private var sessionConnected = false

    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("Screen locked")
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            end()
            stopSelf()
            return START_NOT_STICKY
        }
        if (active != null) return START_NOT_STICKY

        val projection = intent?.getParcelableExtra("projection", Intent::class.java)
        val access = SkydiveWindows.instance
        if (access == null || projection == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val store = GeminiConfigStore(applicationContext)
        val apiKey = store.readApiKey()
        val model = store.verifiedModel
        if (!store.hasVerifiedKey || apiKey == null || model == null) {
            MainActivity.update(getString(R.string.key_missing_error))
            stopSelf()
            return START_NOT_STICKY
        }
        mode = store.mode

        ax = access
        ax.dismissEndAlert()

        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(
            NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this,
            0,
            Intent(this, javaClass).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE
        )
        val note = Notification.Builder(this, "session")
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active))
            .setContentText("Tap to stop sharing and control")
            .setContentIntent(stop)
            .setOngoing(true)
            .build()

        startForeground(
            1,
            note,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )

        current.value = this
        sessionConnected = false
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)

        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(ax, timing.getJSONObject("overlay").getLong("announcementMs"))
            gesture = SkydiveGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            check(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))

            val capSize = ScreenCapture.captureSize(screen.width(), screen.height())
            gemini = GeminiLiveSession(
                context = this,
                apiKey = apiKey,
                model = model,
                mode = mode,
                voiceName = store.voiceName,
                permission = projection,
                initialSize = capSize,
                onConnected = { connected() },
                onTranscript = { text ->
                    if (mode == AgentMode.TALK && text.isNotBlank()) {
                        MainActivity.update(text.trim().take(80))
                    }
                },
                onExecuteTool = { call, reply -> executeTool(call, reply) },
                onResized = { observe() },
                onEnded = { reason -> end(reason) }
            ).also { it.start() }

            main.postDelayed(deadline, handshakeMs.toLong())
            main.postDelayed(
                { end(getString(R.string.pill_timeout), timedOut = true) },
                transport.getLong("skydiveCallMs")
            )
        } catch (_: Exception) {
            end("Could not start screen sharing. Check app control and try again.")
        }
        return START_NOT_STICKY
    }

    private fun connected() {
        if (active !== this || sessionConnected) return
        sessionConnected = true
        main.removeCallbacks(deadline)
        val isTalk = mode == AgentMode.TALK
        controls?.connected(isTalk)
        val statusText = if (isTalk) getString(R.string.listening) else "Ready · Fast Mode"
        MainActivity.update(statusText)
        observe()
        Log.i("Joyride", "Gemini Live connected in ${SystemClock.elapsedRealtime() - startMs} ms ($mode)")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (!resized && target == next) return
        if (resized) {
            screen.set(bounds)
            gemini?.resize(ScreenCapture.captureSize(screen.width(), screen.height()))
        }
        controls?.targetChanged(next != null)
        target = next
        if (resized) interruptInput()
    }

    fun interruptInput() {
        gesture?.cancel()
    }

    private fun showStatus(status: String) {
        val clean = status.trim()
        if (clean.isEmpty()) return
        controls?.announce(clean)
        MainActivity.update(clean)
    }

    private fun executeTool(call: ToolCallRequest, reply: (JSONObject, Long) -> Unit) {
        if (active !== this) {
            reply(JSONObject().put("ok", false).put("error", "Session ended"), 0L)
            return
        }

        val statusArg = call.args.optString("status").trim()
        if (statusArg.isNotEmpty()) showStatus(statusArg)

        observe()

        fun finishTool(ok: Boolean, detail: String? = null, settleMs: Long = 260L) {
            val out = JSONObject().put("ok", ok)
            if (!detail.isNullOrBlank()) {
                out.put(if (ok) "info" else "error", detail)
            }
            val summary = ax.screenSummary(screen)
            for (k in summary.keys()) out.put(k, summary.get(k))
            reply(out, settleMs)
        }

        val sw = screen.width().coerceAtLeast(2)
        val sh = screen.height().coerceAtLeast(2)

        try {
            when (call.name) {
                "tap" -> {
                    val window = target ?: ax.target()
                    if (window == null) {
                        finishTool(false, "Current window cannot be controlled", 120L)
                        return
                    }
                    val nx = call.args.optInt("x", -1)
                    val ny = call.args.optInt("y", -1)
                    if (nx !in 0..1000 || ny !in 0..1000) {
                        finishTool(false, "Coordinates out of 0..1000 bounds", 50L)
                        return
                    }
                    val (px, py) = GeminiLiveProtocol.normalizedToPixels(nx, ny, sw, sh)
                    val longPress = call.args.optBoolean("long_press", false)
                    controls?.dismissGreeting()
                    val params = JSONObject()
                        .put("x", px.coerceIn(1, sw - 2))
                        .put("y", py.coerceIn(1, sh - 2))
                        .put("mouse_button", if (longPress) "right" else "left")
                    gesture!!.apply("click", params, sw, sh) { ok ->
                        finishTool(ok, if (ok) "Tapped ($nx,$ny)" else "Tap cancelled by system", 280L)
                    }
                }

                "swipe" -> {
                    val window = target ?: ax.target()
                    if (window == null) {
                        finishTool(false, "Current window cannot be controlled", 120L)
                        return
                    }
                    val fx = call.args.optInt("from_x", -1)
                    val fy = call.args.optInt("from_y", -1)
                    val tx = call.args.optInt("to_x", -1)
                    val ty = call.args.optInt("to_y", -1)
                    if (fx !in 0..1000 || fy !in 0..1000 || tx !in 0..1000 || ty !in 0..1000) {
                        finishTool(false, "Swipe coordinates out of 0..1000 bounds", 50L)
                        return
                    }
                    val (p1x, p1y) = GeminiLiveProtocol.normalizedToPixels(fx, fy, sw, sh)
                    val (p2x, p2y) = GeminiLiveProtocol.normalizedToPixels(tx, ty, sw, sh)
                    val params = JSONObject()
                        .put("from_x", p1x.coerceIn(1, sw - 2))
                        .put("from_y", p1y.coerceIn(1, sh - 2))
                        .put("to_x", p2x.coerceIn(1, sw - 2))
                        .put("to_y", p2y.coerceIn(1, sh - 2))
                    gesture!!.apply("drag", params, sw, sh) { ok ->
                        finishTool(ok, if (ok) "Swiped" else "Swipe cancelled", 280L)
                    }
                }

                "scroll" -> {
                    val window = target ?: ax.target()
                    if (window == null) {
                        finishTool(false, "Current window cannot be controlled", 120L)
                        return
                    }
                    val dir = call.args.optString("direction", "down")
                    val axNorm = call.args.optInt("x", 500)
                    val ayNorm = call.args.optInt("y", 500)
                    val vec = GeminiLiveProtocol.scrollCoordinates(dir, axNorm, ayNorm)
                    val (p1x, p1y) = GeminiLiveProtocol.normalizedToPixels(vec[0], vec[1], sw, sh)
                    val (p2x, p2y) = GeminiLiveProtocol.normalizedToPixels(vec[2], vec[3], sw, sh)
                    val params = JSONObject()
                        .put("from_x", p1x.coerceIn(1, sw - 2))
                        .put("from_y", p1y.coerceIn(1, sh - 2))
                        .put("to_x", p2x.coerceIn(1, sw - 2))
                        .put("to_y", p2y.coerceIn(1, sh - 2))
                    gesture!!.apply("drag", params, sw, sh) { ok ->
                        finishTool(ok, if (ok) "Scrolled $dir" else "Scroll cancelled", 280L)
                    }
                }

                "type_text" -> {
                    val window = target ?: ax.target()
                    if (window == null) {
                        finishTool(false, "No editable window focused", 120L)
                        return
                    }
                    if (window.editor == null && window.input == null) {
                        finishTool(false, "No text field focused. Tap the input field first.", 120L)
                        return
                    }
                    val text = call.args.optString("text")
                    if (text.isEmpty()) {
                        finishTool(false, "Empty text", 50L)
                        return
                    }
                    controls?.dismissGreeting()
                    if (call.args.optBoolean("clear_first", false)) {
                        SkydiveEditor.clearFocused(ax, window)
                    }
                    var ok = SkydiveEditor.apply(ax, window, JSONObject(), text)
                    if (ok && call.args.optBoolean("submit", false)) {
                        SkydiveEditor.submitFocused(ax, window)
                    }
                    finishTool(ok, if (ok) "Typed text" else "Could not type into field", 260L)
                }

                "press_key" -> {
                    val key = call.args.optString("key").lowercase()
                    controls?.dismissGreeting()
                    val ok = when (key) {
                        "back", "esc", "escape" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        "home" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                        "recents" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                        "notifications" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                        "app_drawer", "spotlight" -> {
                            val home = packageManager.resolveActivity(
                                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                                0
                            )
                            val pkg = home?.activityInfo?.packageName
                            if (pkg != null) {
                                ax.startActivity(
                                    Intent(Intent.ACTION_ALL_APPS)
                                        .setPackage(pkg)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                                true
                            } else false
                        }
                        "enter", "return" -> {
                            val window = target ?: ax.target()
                            window != null && SkydiveEditor.submitFocused(ax, window)
                        }
                        "backspace" -> {
                            val window = target ?: ax.target()
                            window != null && SkydiveEditor.apply(ax, window, JSONObject().put("key", "BackSpace"), null)
                        }
                        else -> false
                    }
                    finishTool(ok, if (ok) "Pressed $key" else "Could not press $key", 340L)
                }

                "open_app" -> {
                    val query = call.args.optString("app_name").trim()
                    if (query.isEmpty()) {
                        finishTool(false, "App name required", 50L)
                        return
                    }
                    controls?.dismissGreeting()
                    val launched = launchAppByName(query)
                    if (launched != null) {
                        finishTool(true, "Opened $launched", 550L)
                    } else {
                        finishTool(false, "App '$query' not found on phone", 120L)
                    }
                }

                "get_screen" -> {
                    finishTool(true, "Screen captured", 80L)
                }

                "report_status" -> {
                    val msg = call.args.optString("status").trim()
                    if (msg.isNotEmpty()) showStatus(msg)
                    finishTool(true, msg, 40L)
                }

                else -> {
                    finishTool(false, "Unknown tool ${call.name}", 50L)
                }
            }
        } catch (e: Exception) {
            finishTool(false, "Action failed: ${e.message ?: e.javaClass.simpleName}", 120L)
        }
    }

    private fun launchAppByName(query: String): String? {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
        val targetNorm = query.lowercase().trim()

        val candidates = apps.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            if (pkg == packageName) return@mapNotNull null
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
            if (label.isEmpty()) return@mapNotNull null
            Triple(label, pkg, info.activityInfo.name)
        }

        val match = candidates.firstOrNull { it.first.equals(targetNorm, ignoreCase = true) }
            ?: candidates.firstOrNull { it.first.lowercase().startsWith(targetNorm) }
            ?: candidates.firstOrNull { it.first.lowercase().contains(targetNorm) }
            ?: candidates.firstOrNull { targetNorm.contains(it.first.lowercase()) }
            ?: return null

        val launch = pm.getLaunchIntentForPackage(match.second)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return null
        ax.startActivity(launch)
        return match.first
    }

    fun end(reason: String? = null, timedOut: Boolean = false) {
        if (active !== this) return
        current.value = null
        sessionConnected = false
        ax.clearBinding()
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        runCatching { unregisterReceiver(locked) }
        gemini?.close()
        gemini = null

        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w("Joyride", "Could not show timeout message", e)
            false
        }
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        if (reason == null) StartWidget.sessionCompleted(this)

        MainActivity.update(reason.orEmpty())
        val message = reason ?: "Session ended"
        if (reason != null && !pillShown) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i("Joyride", message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        super.onDestroy()
    }
}
