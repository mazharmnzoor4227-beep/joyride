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
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import inc.`fun`.joyride.AgentMode
import inc.`fun`.joyride.GeminiConfigStore
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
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

    private var lastSnapshot: SkydiveWindows.ScreenSnapshot? = null
    private var hasInspectedScreen = false
    private var verifiedActionsCount = 0
    private var consecutiveFailures = 0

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
        hasInspectedScreen = false
        verifiedActionsCount = 0
        consecutiveFailures = 0
        lastSnapshot = null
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
        if (next != null) controls?.targetChanged(true)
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

    private fun inspectAndAttach(out: JSONObject, before: SkydiveWindows.ScreenSnapshot? = null): SkydiveWindows.ScreenSnapshot {
        val snap = ax.inspectScreen(screen)
        lastSnapshot = snap
        hasInspectedScreen = true
        if (before != null) {
            val changed = snap.app != before.app || snap.treeHash != before.treeHash
            out.put("screen_changed", changed)
        }
        val tree = snap.toJson()
        for (k in tree.keys()) out.put(k, tree.get(k))
        return snap
    }

    private fun executeTool(call: ToolCallRequest, reply: (JSONObject, Long) -> Unit) {
        if (active !== this) {
            reply(JSONObject().put("ok", false).put("error", "Session ended"), 0L)
            return
        }

        val statusArg = call.args.optString("status").trim()
        if (statusArg.isNotEmpty() && call.name != "report_status") showStatus(statusArg)

        observe()

        fun respond(
            ok: Boolean,
            detail: String? = null,
            settleMs: Long = 260L,
            before: SkydiveWindows.ScreenSnapshot? = null,
            extra: JSONObject.() -> Unit = {}
        ) {
            if (ok) {
                consecutiveFailures = 0
                if (call.name in setOf("open_app", "tap_element", "tap", "type_text", "scroll", "swipe", "press_key")) {
                    verifiedActionsCount++
                }
            } else {
                consecutiveFailures++
            }
            val out = JSONObject().put("ok", ok)
            if (!detail.isNullOrBlank()) out.put(if (ok) "info" else "error", detail)
            out.extra()
            if (settleMs <= 60L) {
                inspectAndAttach(out, before)
                reply(out, settleMs)
            } else {
                // Reply now with settle delay; GeminiLiveSession sleeps settleMs and captures fresh JPEG,
                // OR we wait settleMs on main first so the node tree itself is also post-settle!
                main.postDelayed({
                    if (active !== this) {
                        reply(JSONObject().put("ok", false).put("error", "Session ended"), 0L)
                    } else {
                        inspectAndAttach(out, before)
                        reply(out, 60L)
                    }
                }, settleMs)
            }
        }

        val sw = screen.width().coerceAtLeast(2)
        val sh = screen.height().coerceAtLeast(2)
        val beforeSnap = ax.inspectScreen(screen)
        lastSnapshot = beforeSnap

        try {
            when (call.name) {
                "get_screen" -> {
                    respond(true, "Captured screen and ${beforeSnap.nodes.size} UI elements", settleMs = 40L)
                }

                "open_app" -> {
                    val query = call.args.optString("app_name").trim()
                    if (query.isEmpty()) {
                        respond(false, "App name required", settleMs = 40L)
                        return
                    }
                    controls?.dismissGreeting()
                    val match = resolveApp(query)
                    if (match == null) {
                        respond(false, "App '$query' is not installed on this phone", settleMs = 60L, before = beforeSnap)
                        return
                    }
                    val (label, pkg) = match
                    if (!launchPackage(pkg)) {
                        respond(false, "Could not create launch intent for $label", settleMs = 60L, before = beforeSnap)
                        return
                    }
                    // Poll until app is actually in foreground (retry launch once at 1300ms if slow).
                    verifyAppInForeground(label, pkg, attempt = 1, startedAt = SystemClock.uptimeMillis()) { ok, currentApp ->
                        if (ok) {
                            respond(true, "Opened $label", settleMs = 200L, before = beforeSnap) {
                                put("verified_foreground", true)
                                put("launched_package", pkg)
                            }
                        } else {
                            showStatus("Failed to open $label")
                            respond(
                                false,
                                "$label did not open in foreground (foreground is $currentApp)",
                                settleMs = 100L,
                                before = beforeSnap
                            ) {
                                put("verified_foreground", false)
                                put("expected_package", pkg)
                            }
                        }
                    }
                }

                "tap_element" -> {
                    val elemId = if (call.args.has("element_id")) call.args.optInt("element_id", -1) else -1
                    val query = call.args.optString("query").trim()
                    val exact = call.args.optBoolean("exact", false)

                    val matched = findNode(beforeSnap, elemId, query, exact)
                    if (matched == null) {
                        respond(
                            false,
                            "Element '${query.ifEmpty { "#$elemId" }}' not found on current screen. Scroll or search instead.",
                            settleMs = 40L,
                            before = beforeSnap
                        ) { put("found", false) }
                        return
                    }

                    val (px, py) = GeminiLiveProtocol.normalizedToPixels(matched.cx, matched.cy, sw, sh)
                    controls?.dismissGreeting()
                    val params = JSONObject()
                        .put("x", px.coerceIn(1, sw - 2))
                        .put("y", py.coerceIn(1, sh - 2))
                        .put("mouse_button", "left")
                    gesture!!.apply("click", params, sw, sh) { gestureOk ->
                        var tapped = gestureOk
                        if (!tapped) {
                            tapped = clickNodeOrParent(matched.node)
                        }
                        respond(
                            tapped,
                            if (tapped) "Tapped '${matched.primaryLabel.ifEmpty { matched.resId }}' at [${matched.cx},${matched.cy}]"
                            else "Tap cancelled on '${matched.primaryLabel}'",
                            settleMs = 340L,
                            before = beforeSnap
                        ) {
                            put("found", true)
                            put("tapped_element", matched.primaryLabel.ifEmpty { matched.resId })
                            put("coords", JSONArray().put(matched.cx).put(matched.cy))
                        }
                    }
                }

                "tap" -> {
                    if (!hasInspectedScreen) {
                        respond(
                            false,
                            "Inspect screen first before tapping coordinates. Use the returned `nodes` or `tap_element`.",
                            settleMs = 40L,
                            before = beforeSnap
                        )
                        return
                    }
                    val nx = call.args.optInt("x", -1)
                    val ny = call.args.optInt("y", -1)
                    if (nx !in 0..1000 || ny !in 0..1000) {
                        respond(false, "Coordinates ($nx,$ny) out of 0..1000 bounds", settleMs = 40L, before = beforeSnap)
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
                        respond(ok, if (ok) "Tapped ($nx,$ny)" else "Tap cancelled by system", settleMs = 320L, before = beforeSnap)
                    }
                }

                "swipe" -> {
                    val fx = call.args.optInt("from_x", -1)
                    val fy = call.args.optInt("from_y", -1)
                    val tx = call.args.optInt("to_x", -1)
                    val ty = call.args.optInt("to_y", -1)
                    if (fx !in 0..1000 || fy !in 0..1000 || tx !in 0..1000 || ty !in 0..1000) {
                        respond(false, "Swipe coordinates out of 0..1000 bounds", settleMs = 40L, before = beforeSnap)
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
                        respond(ok, if (ok) "Swiped" else "Swipe cancelled", settleMs = 300L, before = beforeSnap)
                    }
                }

                "scroll" -> {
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
                        respond(ok, if (ok) "Scrolled $dir" else "Scroll cancelled", settleMs = 320L, before = beforeSnap)
                    }
                }

                "type_text" -> {
                    val text = call.args.optString("text")
                    if (text.isEmpty()) {
                        respond(false, "Text cannot be empty", settleMs = 40L, before = beforeSnap)
                        return
                    }
                    val fieldQuery = call.args.optString("field_query").trim()
                    val clearFirst = call.args.optBoolean("clear_first", true)
                    val tapSend = call.args.optBoolean("tap_send", false)
                    controls?.dismissGreeting()

                    val window = target ?: ax.target()
                    val editNode = findEditableNode(beforeSnap, fieldQuery)

                    val needsFocusTap = (window?.editor == null && window?.input == null) ||
                        (fieldQuery.isNotEmpty() && editNode != null && !editNode.focused)

                    fun performTypeAndOptionalSend() {
                        val activeTarget = ax.target()
                        if (activeTarget == null) {
                            respond(false, "No active app window to type into", settleMs = 60L, before = beforeSnap)
                            return
                        }
                        val latestSnap = ax.inspectScreen(screen)
                        val fallbackNode = findEditableNode(latestSnap, fieldQuery)?.node
                        var (typedOk, verifiedText) = SkydiveEditor.setAndVerifyText(
                            ax, activeTarget, fallbackNode, text, clearFirst
                        )
                        if (!typedOk) {
                            // Retry once after brief settle.
                            val retryNode = findEditableNode(ax.inspectScreen(screen), fieldQuery)?.node
                            val retry = SkydiveEditor.setAndVerifyText(ax, activeTarget, retryNode, text, clearFirst)
                            typedOk = retry.first
                            verifiedText = retry.second
                        }
                        if (!typedOk) {
                            respond(
                                false,
                                "Text verification failed (field text: '$verifiedText')",
                                settleMs = 80L,
                                before = beforeSnap
                            ) { put("text_verified", false) }
                            return
                        }

                        if (!tapSend) {
                            respond(true, "Typed and verified '$verifiedText'", settleMs = 200L, before = beforeSnap) {
                                put("text_verified", true)
                                put("verified_text", verifiedText)
                            }
                            return
                        }

                        // Wait briefly so WhatsApp/apps reveal the Send button once text is entered.
                        main.postDelayed({
                            if (active !== this) return@postDelayed
                            val postTypeSnap = ax.inspectScreen(screen)
                            val sendNode = findSendButton(postTypeSnap)
                            if (sendNode == null) {
                                respond(
                                    false,
                                    "Typed '$verifiedText', but Send button not found on screen",
                                    settleMs = 80L,
                                    before = beforeSnap
                                ) {
                                    put("text_verified", true)
                                    put("verified_text", verifiedText)
                                    put("sent_verified", false)
                                }
                                return@postDelayed
                            }
                            val (sx, sy) = GeminiLiveProtocol.normalizedToPixels(sendNode.cx, sendNode.cy, sw, sh)
                            val sendParams = JSONObject()
                                .put("x", sx.coerceIn(1, sw - 2))
                                .put("y", sy.coerceIn(1, sh - 2))
                                .put("mouse_button", "left")
                            gesture!!.apply("click", sendParams, sw, sh) { sendClickOk ->
                                val clicked = sendClickOk || clickNodeOrParent(sendNode.node)
                                if (!clicked) {
                                    respond(false, "Could not tap Send button", settleMs = 120L, before = beforeSnap) {
                                        put("text_verified", true)
                                        put("sent_verified", false)
                                    }
                                    return@apply
                                }
                                main.postDelayed({
                                    if (active !== this) return@postDelayed
                                    val afterSend = ax.inspectScreen(screen)
                                    val cleared = afterSend.focusedText != verifiedText
                                    respond(
                                        true,
                                        if (cleared) "Sent '$verifiedText'" else "Tapped Send button",
                                        settleMs = 80L,
                                        before = beforeSnap
                                    ) {
                                        put("text_verified", true)
                                        put("verified_text", verifiedText)
                                        put("sent_verified", cleared)
                                        put("send_button", sendNode.primaryLabel.ifEmpty { sendNode.resId })
                                    }
                                }, 400L)
                            }
                        }, 180L)
                    }

                    if (needsFocusTap && editNode != null) {
                        val (ex, ey) = GeminiLiveProtocol.normalizedToPixels(editNode.cx, editNode.cy, sw, sh)
                        val focusParams = JSONObject()
                            .put("x", ex.coerceIn(1, sw - 2))
                            .put("y", ey.coerceIn(1, sh - 2))
                            .put("mouse_button", "left")
                        gesture!!.apply("click", focusParams, sw, sh) { focusOk ->
                            if (!focusOk) clickNodeOrParent(editNode.node)
                            main.postDelayed({ performTypeAndOptionalSend() }, 280L)
                        }
                    } else if (window?.editor == null && window?.input == null) {
                        respond(
                            false,
                            "No editable text field visible on screen. Tap the input field first.",
                            settleMs = 60L,
                            before = beforeSnap
                        )
                    } else {
                        performTypeAndOptionalSend()
                    }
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
                        "backspace" -> {
                            val window = target ?: ax.target()
                            window != null && SkydiveEditor.apply(ax, window, JSONObject().put("key", "BackSpace"), null)
                        }
                        else -> false
                    }
                    respond(ok, if (ok) "Pressed $key" else "Could not press $key", settleMs = 340L, before = beforeSnap)
                }

                "report_status" -> {
                    val msg = call.args.optString("status").trim()
                    val done = call.args.optBoolean("done", false)
                    val isError = call.args.optBoolean("error", false)
                    if (done && verifiedActionsCount == 0) {
                        respond(
                            false,
                            "Cannot mark done: zero actions were verified on screen yet. Inspect screen with get_screen and perform the requested steps first.",
                            settleMs = 40L,
                            before = beforeSnap
                        )
                        return
                    }
                    if (msg.isNotEmpty()) showStatus(msg)
                    if (done || isError) {
                        verifiedActionsCount = 0
                        consecutiveFailures = 0
                    }
                    respond(true, msg, settleMs = 40L, before = beforeSnap)
                }

                else -> respond(false, "Unknown tool ${call.name}", settleMs = 40L, before = beforeSnap)
            }
        } catch (e: Exception) {
            respond(false, "Action failed: ${e.message ?: e.javaClass.simpleName}", settleMs = 80L, before = beforeSnap)
        }
    }

    private fun resolveApp(query: String): Pair<String, String>? {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
        val targetNorm = query.lowercase().trim()

        val candidates = apps.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            if (pkg == packageName) return@mapNotNull null
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
            if (label.isEmpty()) return@mapNotNull null
            label to pkg
        }

        return candidates.firstOrNull { it.first.equals(targetNorm, ignoreCase = true) }
            ?: candidates.firstOrNull { it.first.lowercase().startsWith(targetNorm) }
            ?: candidates.firstOrNull { it.first.lowercase().contains(targetNorm) }
            ?: candidates.firstOrNull { targetNorm.contains(it.first.lowercase()) }
            ?: candidates.firstOrNull { it.second.equals(targetNorm, ignoreCase = true) }
    }

    private fun launchPackage(pkg: String): Boolean {
        val launch = packageManager.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        } ?: return false
        ax.startActivity(launch)
        return true
    }

    private fun verifyAppInForeground(
        label: String,
        targetPkg: String,
        attempt: Int,
        startedAt: Long,
        done: (Boolean, String) -> Unit
    ) {
        if (active !== this) return done(false, "stopped")
        val currentPkg = ax.foregroundPackage().orEmpty()
        if (currentPkg == targetPkg) return done(true, currentPkg)
        val elapsed = SystemClock.uptimeMillis() - startedAt
        if (attempt == 1 && elapsed >= 1300L) {
            launchPackage(targetPkg)
            main.postDelayed({ verifyAppInForeground(label, targetPkg, 2, startedAt, done) }, 200L)
            return
        }
        if (elapsed >= 2800L) return done(false, currentPkg.ifEmpty { "unknown" })
        main.postDelayed({ verifyAppInForeground(label, targetPkg, attempt, startedAt, done) }, 160L)
    }

    private fun findNode(
        snap: SkydiveWindows.ScreenSnapshot,
        elemId: Int,
        query: String,
        exact: Boolean
    ): SkydiveWindows.UiNode? {
        if (elemId >= 0) {
            snap.nodes.firstOrNull { it.id == elemId }?.let { return it }
            lastSnapshot?.nodes?.firstOrNull { it.id == elemId }?.let { prev ->
                val sameLabel = prev.primaryLabel
                if (sameLabel.isNotEmpty()) {
                    snap.nodes.firstOrNull { it.primaryLabel.equals(sameLabel, ignoreCase = true) }?.let { return it }
                }
            }
        }
        if (query.isEmpty()) return null
        val q = query.lowercase().trim()

        // Rank 1: exact text or desc match
        snap.nodes.firstOrNull {
            it.text.equals(q, ignoreCase = true) || it.desc.equals(q, ignoreCase = true)
        }?.let { return it }

        if (exact) return null

        // Rank 2: exact resId match or word-prefix match on text/desc
        snap.nodes.firstOrNull { it.resId.equals(q, ignoreCase = true) }?.let { return it }
        snap.nodes.firstOrNull {
            it.text.lowercase().startsWith(q) || it.desc.lowercase().startsWith(q)
        }?.let { return it }

        // Rank 3: substring match on text, desc, or resId
        return snap.nodes.firstOrNull {
            it.text.lowercase().contains(q) ||
                it.desc.lowercase().contains(q) ||
                it.resId.lowercase().contains(q)
        }
    }

    private fun findEditableNode(
        snap: SkydiveWindows.ScreenSnapshot,
        fieldQuery: String
    ): SkydiveWindows.UiNode? {
        val editables = snap.nodes.filter { it.editable }
        if (editables.isEmpty()) return null
        if (fieldQuery.isNotEmpty()) {
            val q = fieldQuery.lowercase()
            editables.firstOrNull {
                it.text.lowercase().contains(q) ||
                    it.desc.lowercase().contains(q) ||
                    it.resId.lowercase().contains(q)
            }?.let { return it }
        }
        return editables.firstOrNull { it.focused } ?: editables.firstOrNull()
    }

    private fun findSendButton(snap: SkydiveWindows.ScreenSnapshot): SkydiveWindows.UiNode? {
        val clickable = snap.nodes.filter { it.clickable && !it.editable }
        val sendResIds = listOf("send", "send_button", "ib_send", "search_go_btn")
        clickable.firstOrNull { n -> sendResIds.any { n.resId.equals(it, ignoreCase = true) } }?.let { return it }
        clickable.firstOrNull { n -> n.resId.lowercase().contains("send") }?.let { return it }
        return clickable.firstOrNull { n ->
            val label = n.primaryLabel.lowercase()
            label == "send" || label == "send message" || label == "search" || label == "submit"
        }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 4) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent
            depth++
        }
        return false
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
