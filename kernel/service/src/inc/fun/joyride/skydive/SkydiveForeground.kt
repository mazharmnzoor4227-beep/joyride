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
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import inc.`fun`.joyride.AgentMode
import inc.`fun`.joyride.GeminiConfigStore
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import inc.`fun`.joyride.TaskMemoryStore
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
    private lateinit var memory: TaskMemoryStore
    private var mediaTracker: RecentMediaTracker? = null
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var gemini: GeminiLiveSession? = null
    private var target: SkydiveWindows.Target? = null
    private var mode: AgentMode = AgentMode.FAST
    private var sessionConnected = false

    private var lastSnapshot: SkydiveWindows.ScreenSnapshot? = null
    private var lastZoomBox: IntArray? = null
    private var sessionChatTitle: String? = null
    private var hasInspectedScreen = false
    private var verifiedActionsCount = 0
    private var consecutiveFailures = 0
    private var turnHadInputSpeech = false
    private var turnHadToolAction = false
    private var partialSpeechBuf = StringBuilder()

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
        memory = TaskMemoryStore(applicationContext)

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
            .setContentText("Tap to stop Sky")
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
        turnHadInputSpeech = false
        turnHadToolAction = false
        partialSpeechBuf.clear()
        lastSnapshot = null
        lastZoomBox = null
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)

        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(ax, timing.getJSONObject("overlay").getLong("announcementMs"))
            gesture = SkydiveGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            SkyTiming.reset()
            mediaTracker = RecentMediaTracker(applicationContext, memory) { _ -> }.also { it.start() }

            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            if (ax.foregroundPackage() == packageName) {
                ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            }

            val capSize = ScreenCapture.captureSize(screen.width(), screen.height())
            gemini = GeminiLiveSession(
                context = this,
                apiKey = apiKey,
                model = model,
                mode = mode,
                voiceName = store.voiceName,
                wakeWordRequired = store.wakeWordRequired,
                permission = projection,
                initialSize = capSize,
                onConnected = { connected() },
                onReconnecting = { showStatus("Reconnecting…") },
                onInputTranscript = { chunk -> handleInputTranscript(chunk) },
                onOutputTranscript = { text ->
                    if (mode == AgentMode.TALK && text.isNotBlank()) {
                        MainActivity.update(text.trim().take(80))
                    }
                },
                onTurnComplete = { handleTurnComplete() },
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
            end("Could not start screen sharing. Check Sky Controls and try again.")
        }
        return START_NOT_STICKY
    }

    private fun connected() {
        if (active !== this) return
        val firstConnect = !sessionConnected
        sessionConnected = true
        main.removeCallbacks(deadline)
        val isTalk = mode == AgentMode.TALK
        if (firstConnect) controls?.connected(isTalk)
        val statusText = if (isTalk) getString(R.string.listening) else "Sky ready · Fast Mode"
        MainActivity.update(statusText)
        observe()
        Log.i("OpenSky", "Gemini Live connected in ${SystemClock.elapsedRealtime() - startMs} ms ($mode)")
    }

    private fun handleInputTranscript(chunk: String) {
        if (active !== this || chunk.isBlank()) return
        turnHadInputSpeech = true
        partialSpeechBuf.append(chunk)
        val full = partialSpeechBuf.toString().trim()
        val display = if (full.length > 52) "…${full.takeLast(50)}" else full
        if (WakeWordMatcher.containsWakeWord(full)) {
            MainActivity.update("Sky listening: $display")
        } else {
            MainActivity.update("Heard: $display")
        }
    }

    private fun handleTurnComplete() {
        if (active !== this) return
        val heard = partialSpeechBuf.toString().trim()
        if (turnHadInputSpeech && !turnHadToolAction && heard.isEmpty() && mode == AgentMode.FAST) {
            MainActivity.update(getString(R.string.did_not_catch))
        }
        turnHadInputSpeech = false
        turnHadToolAction = false
        partialSpeechBuf.clear()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        try {
            val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            val resized = bounds != screen
            val sensitive = runCatching { ax.isSensitiveNow() }.getOrDefault(false)
            val next = if (sensitive) null else runCatching { ax.target() }.getOrNull()
            if (!resized && target == next && !sensitive) return
            if (resized) {
                screen.set(bounds)
                gemini?.resize(ScreenCapture.captureSize(screen.width(), screen.height()))
                lastZoomBox = null
            }
            if (sensitive) {
                // Pause silently on real password/OTP/PIN/payment screens. No banner.
                controls?.targetChanged(true)
            } else if (next != null) {
                controls?.targetChanged(true)
                memory.recordAppSwitch(next.app)
            } else {
                val fg = runCatching { ax.foregroundPackage() }.getOrNull()
                if (fg != null && fg != packageName) {
                    // Window transition or temporary tree miss: keep working, never label as sensitive.
                    controls?.targetChanged(true)
                    memory.recordAppSwitch(fg)
                }
            }
            target = next
            if (resized) interruptInput()
        } catch (t: Throwable) {
            Log.w("OpenSky", "observe recovered: ${t.javaClass.simpleName}")
        }
    }

    fun interruptInput() {
        gesture?.cancel()
    }

    private fun showStatus(status: String) {
        val clean = status.trim()
        if (clean.isEmpty()) return
        MainActivity.update(clean)
    }

    private fun inspectAndAttach(out: JSONObject, before: SkydiveWindows.ScreenSnapshot? = null): SkydiveWindows.ScreenSnapshot {
        return try {
            mediaTracker?.refreshLatest(notifyIfNew = true)
            val snap = ax.inspectScreen(screen)
            lastSnapshot = snap
            hasInspectedScreen = true
            gemini?.updateScreenSnapshot(snap)
            if (snap.app != "restricted_or_locked" && snap.app != "sensitive") memory.recordAppSwitch(snap.app)
            if (before != null) {
                val changed = snap.app != before.app || snap.treeHash != before.treeHash
                out.put("screen_changed", changed)
                if (changed) lastZoomBox = null
            }
            val tree = snap.toJson()
            for (k in tree.keys()) out.put(k, tree.get(k))
            val memJson = memory.toContextJson()
            if (memJson.length() > 0) out.put("memory", memJson)
            val timing = SkyTiming.snapshot()
            out.put("speech_to_first_action_ms", timing["speech_to_first_action_ms"] ?: -1L)
            snap
        } catch (t: Throwable) {
            Log.w("OpenSky", "inspect recovered: ${t.javaClass.simpleName}")
            lastSnapshot ?: SkydiveWindows.ScreenSnapshot(
                app = runCatching { ax.foregroundPackage() }.getOrNull() ?: "unknown",
                focusedEditable = false,
                focusedText = "",
                nodes = emptyList(),
                treeHash = 0L
            )
        }
    }

    private fun executeTool(call: ToolCallRequest, reply: (JSONObject, Long) -> Unit) {
        if (active !== this) {
            reply(JSONObject().put("ok", false).put("error", "Session ended"), 0L)
            return
        }

        turnHadToolAction = true
        SkyTiming.markFirstAction(call.name)
        val stepStarted = SystemClock.uptimeMillis()
        observe()
        if (runCatching { ax.isSensitiveNow() }.getOrDefault(false) &&
            call.name !in setOf("get_screen", "press_key", "report_status", "list_apps")
        ) {
            reply(
                JSONObject().put("ok", false).put("error", "Paused on a password, OTP, PIN, or payment screen."),
                0L
            )
            return
        }

        fun respond(
            ok: Boolean,
            detail: String? = null,
            settleMs: Long = 160L,
            before: SkydiveWindows.ScreenSnapshot? = null,
            extra: JSONObject.() -> Unit = {}
        ) {
            if (ok) {
                consecutiveFailures = 0
                if (call.name in setOf(
                        "open_app", "open_app_drawer", "tap_element", "tap_zoomed", "tap",
                        "double_tap", "drag_slider", "swipe", "scroll", "pinch", "type_text", "press_key"
                    )
                ) {
                    verifiedActionsCount++
                }
            } else {
                consecutiveFailures++
            }
            val out = JSONObject().put("ok", ok)
            if (!detail.isNullOrBlank()) out.put(if (ok) "info" else "error", detail)
            out.extra()
            if (settleMs <= 50L) {
                inspectAndAttach(out, before)
                reply(out, 0L)
            } else {
                main.postDelayed({
                    try {
                        if (active !== this) {
                            reply(JSONObject().put("ok", false).put("error", "Session ended"), 0L)
                        } else {
                            inspectAndAttach(out, before)
                            reply(out, 0L)
                        }
                    } catch (t: Throwable) {
                        Log.w("OpenSky", "post-action inspect recovered: ${t.javaClass.simpleName}")
                        reply(out.put("ok", ok), 0L)
                    }
                }, settleMs)
            }
        }

        val sw = screen.width().coerceAtLeast(2)
        val sh = screen.height().coerceAtLeast(2)
        val beforeSnap = try {
            ax.inspectScreen(screen)
        } catch (t: Throwable) {
            Log.w("OpenSky", "pre-action inspect recovered: ${t.javaClass.simpleName}")
            lastSnapshot ?: SkydiveWindows.ScreenSnapshot("unknown", false, "", emptyList(), 0L)
        }
        lastSnapshot = beforeSnap

        try {
            when (call.name) {
                "get_screen" -> {
                    respond(true, "Captured screen and ${beforeSnap.nodes.size} UI elements", settleMs = 40L)
                }

                "update_plan" -> {
                    val goal = call.args.optString("goal").trim()
                    val desc = call.args.optString("step_description").trim()
                    if (goal.isNotEmpty()) memory.recordGoal(goal)
                    if (desc.isNotEmpty()) memory.recordStep(desc)
                    respond(true, "OK", settleMs = 10L)
                }

                "zoom_region" -> {
                    val x1 = call.args.optInt("x1", 0).coerceIn(0, 990)
                    val y1 = call.args.optInt("y1", 0).coerceIn(0, 990)
                    val x2 = call.args.optInt("x2", 1000).coerceIn(x1 + 10, 1000)
                    val y2 = call.args.optInt("y2", 1000).coerceIn(y1 + 10, 1000)
                    lastZoomBox = intArrayOf(x1, y1, x2, y2)
                    val out = JSONObject().put("ok", true)
                    inspectAndAttach(out)
                    reply(out, 20L)
                }

                "tap_zoomed" -> {
                    val box = lastZoomBox
                    if (box == null) {
                        respond(
                            false,
                            "No active zoom_region. Call zoom_region(x1,y1,x2,y2) first.",
                            settleMs = 40L,
                            before = beforeSnap
                        )
                        return
                    }
                    val zx = call.args.optInt("zx", -1)
                    val zy = call.args.optInt("zy", -1)
                    if (zx !in 0..1000 || zy !in 0..1000) {
                        respond(false, "Zoomed coords ($zx,$zy) out of 0..1000", settleMs = 40L, before = beforeSnap)
                        return
                    }
                    val (sx, sy) = GeminiLiveProtocol.mapZoomedToScreen(zx, zy, box)
                    val (px, py) = GeminiLiveProtocol.normalizedToPixels(sx, sy, sw, sh)
                    val doubleTap = call.args.optBoolean("double_tap", false)
                    val longPress = call.args.optBoolean("long_press", false)
                    controls?.dismissGreeting()
                    val method = if (doubleTap) "double_tap" else "click"
                    val params = JSONObject()
                        .put("x", px.coerceIn(1, sw - 2))
                        .put("y", py.coerceIn(1, sh - 2))
                        .put("mouse_button", if (longPress) "right" else "left")
                    gesture!!.apply(method, params, sw, sh) { ok ->
                        memory.recordStep("Tapped zoomed ($sx,$sy)")
                        respond(ok, if (ok) "Tapped zoomed at [$sx,$sy]" else "Zoom tap cancelled", settleMs = 220L, before = beforeSnap) {
                            put("mapped_screen_coords", JSONArray().put(sx).put(sy))
                        }
                    }
                }

                "open_app" -> {
                    val query = call.args.optString("app_name").trim()
                    if (query.isEmpty()) {
                        respond(false, "App name required", settleMs = 40L)
                        return
                    }
                    controls?.dismissGreeting()
                    val installed = installedLauncherApps()
                    val resolution = AppResolver.resolve(query, installed)
                    val match = resolution.match
                    if (match == null || resolution.score < 480) {
                        findAppInDrawer(query, installed, beforeSnap, sw, sh) { found ->
                            if (found != null && launchPackage(found.packageName)) {
                                verifyAppInForeground(found.label, found.packageName, 1, SystemClock.uptimeMillis()) { ok, currentApp ->
                                    if (ok) {
                                        memory.recordAppSwitch(found.packageName, found.label)
                                        memory.recordStep("Opened ${found.label}")
                                        respond(true, "Opened ${found.label} from App Library", settleMs = 90L, before = beforeSnap) {
                                            put("verified_foreground", true)
                                            put("launched_app", found.label)
                                            put("launched_package", found.packageName)
                                        }
                                    } else {
                                        respond(false, "${found.label} did not open (foreground is $currentApp)", settleMs = 60L, before = beforeSnap)
                                    }
                                }
                            } else {
                                val suggestions = JSONArray()
                                resolution.candidates.take(5).forEach { suggestions.put("${it.label} (${it.packageName})") }
                                respond(
                                    false,
                                    "App '$query' was not found in the installed list or App Library.",
                                    settleMs = 60L,
                                    before = beforeSnap
                                ) {
                                    if (suggestions.length() > 0) put("candidates", suggestions)
                                }
                            }
                        }
                        return
                    }
                    if (resolution.ambiguous && resolution.candidates.size > 1) {
                        val suggestions = JSONArray()
                        resolution.candidates.forEach {
                            suggestions.put(JSONObject().put("name", it.label).put("package", it.packageName))
                        }
                        respond(
                            false,
                            "Multiple matching apps found for '$query'. Call `open_app` with the exact full name.",
                            settleMs = 40L,
                            before = beforeSnap
                        ) {
                            put("ambiguous", true)
                            put("candidates", suggestions)
                        }
                        return
                    }
                    val label = match.label
                    val pkg = match.packageName
                    if (!launchPackage(pkg)) {
                        respond(false, "Could not create launch intent for $label", settleMs = 60L, before = beforeSnap)
                        return
                    }
                    verifyAppInForeground(label, pkg, attempt = 1, startedAt = SystemClock.uptimeMillis()) { ok, currentApp ->
                        if (ok) {
                            memory.recordAppSwitch(pkg, label)
                            memory.recordStep("Opened $label")
                            SkyTiming.markStep("open_app", stepStarted)
                            respond(true, "Opened $label. Continue the task inside this app.", settleMs = 90L, before = beforeSnap) {
                                put("verified_foreground", true)
                                put("launched_app", label)
                                put("launched_package", pkg)
                            }
                        } else {
                            respond(
                                false,
                                "$label did not open in foreground (foreground is $currentApp)",
                                settleMs = 80L,
                                before = beforeSnap
                            ) {
                                put("verified_foreground", false)
                                put("expected_package", pkg)
                            }
                        }
                    }
                }

                "list_apps" -> {
                    val filter = call.args.optString("filter").trim()
                    val filtered = AppResolver.filterApps(filter, installedLauncherApps(), limit = 75)
                    val arr = JSONArray()
                    filtered.forEach { app ->
                        arr.put(JSONObject().put("name", app.label).put("package", app.packageName))
                    }
                    respond(
                        true,
                        "Found ${filtered.size} installed apps${if (filter.isNotEmpty()) " matching '$filter'" else ""}",
                        settleMs = 20L,
                        before = beforeSnap
                    ) {
                        put("apps", arr)
                    }
                }

                "open_app_drawer" -> {
                    controls?.dismissGreeting()
                    openAppDrawerLikeHuman(beforeSnap, sw, sh) { ok, detail ->
                        respond(ok, detail, settleMs = 120L, before = beforeSnap)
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
                            "Element '${query.ifEmpty { "#$elemId" }}' not found on current screen. Scroll, search, or use zoom_region.",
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
                        if (!tapped) tapped = clickNodeOrParent(matched.node)
                        val label = matched.primaryLabel.ifEmpty { matched.resId }
                        if (tapped && label.isNotEmpty()) {
                            memory.recordStep("Tapped '$label'")
                            val labels = beforeSnap.nodes.flatMap { listOf(it.text, it.desc) }
                            if (ChatGuard.looksLikeMessenger(beforeSnap.app, labels) && matched.text.isNotEmpty()) {
                                sessionChatTitle = matched.text
                                memory.recordChat(beforeSnap.app, matched.text)
                            }
                        }
                        respond(
                            tapped,
                            if (tapped) "Tapped '$label' at [${matched.cx},${matched.cy}]"
                            else "Tap cancelled on '$label'",
                            settleMs = 150L,
                            before = beforeSnap
                        ) {
                            put("found", true)
                            put("tapped_element", label)
                            put("coords", JSONArray().put(matched.cx).put(matched.cy))
                        }
                    }
                }

                "tap", "double_tap" -> {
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
                    val method = if (call.name == "double_tap") "double_tap" else "click"
                    val params = JSONObject()
                        .put("x", px.coerceIn(1, sw - 2))
                        .put("y", py.coerceIn(1, sh - 2))
                        .put("mouse_button", if (longPress) "right" else "left")
                    gesture!!.apply(method, params, sw, sh) { ok ->
                        if (ok) memory.recordStep("${call.name} ($nx,$ny)")
                        respond(ok, if (ok) "Tapped ($nx,$ny)" else "Tap cancelled by system", settleMs = 150L, before = beforeSnap)
                    }
                }

                "drag_slider", "swipe" -> {
                    val fx = call.args.optInt("from_x", -1)
                    val fy = call.args.optInt("from_y", -1)
                    val tx = call.args.optInt("to_x", -1)
                    val ty = call.args.optInt("to_y", -1)
                    if (fx !in 0..1000 || fy !in 0..1000 || tx !in 0..1000 || ty !in 0..1000) {
                        respond(false, "Coordinates out of 0..1000 bounds", settleMs = 40L, before = beforeSnap)
                        return
                    }
                    val defaultDur = if (call.name == "drag_slider") 480 else 240
                    val dur = call.args.optInt("duration_ms", defaultDur).coerceIn(120, 1100)
                    val controlName = call.args.optString("control_name").trim()
                    val (p1x, p1y) = GeminiLiveProtocol.normalizedToPixels(fx, fy, sw, sh)
                    val (p2x, p2y) = GeminiLiveProtocol.normalizedToPixels(tx, ty, sw, sh)
                    val params = JSONObject()
                        .put("from_x", p1x.coerceIn(1, sw - 2))
                        .put("from_y", p1y.coerceIn(1, sh - 2))
                        .put("to_x", p2x.coerceIn(1, sw - 2))
                        .put("to_y", p2y.coerceIn(1, sh - 2))
                        .put("duration_ms", dur)
                    gesture!!.apply("drag", params, sw, sh) { ok ->
                        if (ok && call.name == "drag_slider") {
                            memory.recordSlider(controlName.ifEmpty { "slider" }, "($fx,$fy)->($tx,$ty)")
                            memory.recordStep("Adjusted ${controlName.ifEmpty { "slider" }}")
                        }
                        respond(ok, if (ok) "Dragged to ($tx,$ty)" else "Drag cancelled", settleMs = 340L, before = beforeSnap)
                    }
                }

                "scroll" -> {
                    val dir = call.args.optString("direction", "down").lowercase()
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
                        .put("duration_ms", 210)
                    gesture!!.apply("drag", params, sw, sh) { ok ->
                        var scrolled = ok
                        if (!scrolled && (dir == "down" || dir == "up")) {
                            val scrollNode = beforeSnap.nodes.firstOrNull { it.scrollable }?.node
                            if (scrollNode != null) {
                                val act = if (dir == "down") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                                scrolled = runCatching { scrollNode.performAction(act) }.getOrDefault(false)
                            }
                        }
                            respond(scrolled, if (scrolled) "Scrolled $dir" else "Scroll cancelled", settleMs = 140L, before = beforeSnap)
                    }
                }

                "pinch" -> {
                    val nx = call.args.optInt("x", 500)
                    val ny = call.args.optInt("y", 500)
                    val zoomIn = call.args.optBoolean("zoom_in", true)
                    val (px, py) = GeminiLiveProtocol.normalizedToPixels(nx, ny, sw, sh)
                    val params = JSONObject()
                        .put("x", px.coerceIn(10, sw - 10))
                        .put("y", py.coerceIn(10, sh - 10))
                        .put("zoom_in", zoomIn)
                    gesture!!.apply("pinch", params, sw, sh) { ok ->
                        respond(ok, if (ok) "Pinched ${if (zoomIn) "in" else "out"}" else "Pinch cancelled", settleMs = 320L, before = beforeSnap)
                    }
                }

                "type_text" -> {
                    val text = call.args.optString("text")
                    if (text.isEmpty()) {
                        respond(false, "Text cannot be empty", settleMs = 40L, before = beforeSnap)
                        return
                    }
                    if (!GeminiLiveProtocol.isRomanOnly(text)) {
                        respond(
                            false,
                            "Non-Roman script rejected! Rewrite the exact spoken Hindi/Urdu words using ONLY Roman English letters (ASCII), e.g. 'main aa raha hoon'. Never use Devanagari or Urdu script.",
                            settleMs = 20L,
                            before = beforeSnap
                        ) { put("roman_violation", true) }
                        return
                    }
                    val fieldQuery = call.args.optString("field_query").trim()
                    val clearFirst = call.args.optBoolean("clear_first", true)
                    val tapSend = call.args.optBoolean("tap_send", false)
                    val chatTitle = call.args.optString("chat_title").trim().ifEmpty { sessionChatTitle.orEmpty() }
                    val screenLabels = beforeSnap.nodes.flatMap { listOf(it.text, it.desc, it.primaryLabel) }
                    val searching = fieldQuery.contains("search", ignoreCase = true) ||
                        beforeSnap.nodes.any { it.editable && (it.desc + it.resId + it.text).contains("search", ignoreCase = true) }
                    if (tapSend && !searching && ChatGuard.looksLikeMessenger(beforeSnap.app, screenLabels)) {
                        if (chatTitle.isEmpty() || !ChatGuard.titleVisible(chatTitle, screenLabels)) {
                            respond(
                                false,
                                "Exact chat title is not verified on screen. Open the named chat and confirm the title before sending.",
                                settleMs = 40L,
                                before = beforeSnap
                            ) {
                                put("chat_verified", false)
                                put("expected_chat", chatTitle)
                            }
                            return
                        }
                    }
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
                        if (!GeminiLiveProtocol.isRomanOnly(verifiedText)) {
                            SkydiveEditor.clearFocused(ax, activeTarget)
                            respond(
                                false,
                                "Typed text contained non-Roman characters and was cleared. Rewrite in Roman English letters only.",
                                settleMs = 40L,
                                before = beforeSnap
                            ) { put("roman_violation", true) }
                            return
                        }
                        memory.recordStep("Typed '${verifiedText.take(30)}'")

                        if (!tapSend) {
                            respond(true, "Typed and verified '$verifiedText'", settleMs = 150L, before = beforeSnap) {
                                put("text_verified", true)
                                put("verified_text", verifiedText)
                            }
                            return
                        }

                        main.postDelayed({
                            if (active !== this) return@postDelayed
                            val postTypeSnap = ax.inspectScreen(screen)
                            val sendNode = findSendButton(postTypeSnap)
                            if (sendNode == null) {
                                val imeSubmitted = SkydiveEditor.submitFocused(ax, activeTarget)
                                if (imeSubmitted) {
                                    main.postDelayed({
                                        if (active !== this) return@postDelayed
                                        val afterSubmit = ax.inspectScreen(screen)
                                        val changed = afterSubmit.treeHash != postTypeSnap.treeHash ||
                                            afterSubmit.focusedText != verifiedText
                                        if (changed) memory.recordStep("Submitted '$verifiedText'")
                                        respond(
                                            true,
                                            if (changed) "Submitted '$verifiedText' via keyboard action"
                                            else "Typed '$verifiedText' and pressed Enter/Search",
                                            settleMs = 240L,
                                            before = beforeSnap
                                        ) {
                                            put("text_verified", true)
                                            put("verified_text", verifiedText)
                                            put("sent_verified", changed)
                                            put("submit_method", "ime_action")
                                        }
                                    }, 260L)
                                } else {
                                    respond(
                                        false,
                                        "Typed '$verifiedText', but Send/Search button not found on screen",
                                        settleMs = 80L,
                                        before = beforeSnap
                                    ) {
                                        put("text_verified", true)
                                        put("verified_text", verifiedText)
                                        put("sent_verified", false)
                                    }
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
                                    respond(false, "Could not tap Send button", settleMs = 100L, before = beforeSnap) {
                                        put("text_verified", true)
                                        put("sent_verified", false)
                                    }
                                    return@apply
                                }
                                main.postDelayed({
                                    if (active !== this) return@postDelayed
                                    val afterSend = ax.inspectScreen(screen)
                                    val cleared = afterSend.focusedText != verifiedText
                                    if (cleared) memory.recordStep("Sent message")
                                    respond(
                                        true,
                                        if (cleared) "Sent '$verifiedText'" else "Tapped Send button",
                                        settleMs = 60L,
                                        before = beforeSnap
                                    ) {
                                        put("text_verified", true)
                                        put("verified_text", verifiedText)
                                        put("sent_verified", cleared)
                                        put("send_button", sendNode.primaryLabel.ifEmpty { sendNode.resId })
                                    }
                                }, 320L)
                            }
                        }, 140L)
                    }

                    if (needsFocusTap && editNode != null) {
                        val (ex, ey) = GeminiLiveProtocol.normalizedToPixels(editNode.cx, editNode.cy, sw, sh)
                        val focusParams = JSONObject()
                            .put("x", ex.coerceIn(1, sw - 2))
                            .put("y", ey.coerceIn(1, sh - 2))
                            .put("mouse_button", "left")
                        gesture!!.apply("click", focusParams, sw, sh) { focusOk ->
                            if (!focusOk) clickNodeOrParent(editNode.node)
                            main.postDelayed({ performTypeAndOptionalSend() }, 220L)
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
                    val audioMgr = getSystemService(AudioManager::class.java)
                    fun sendMediaKey(keyCode: Int): Boolean {
                        if (audioMgr == null) return false
                        val now = SystemClock.uptimeMillis()
                        audioMgr.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
                        audioMgr.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
                        return true
                    }
                    val ok = when (key) {
                        "back", "esc", "escape" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        "home" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                        "recents" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                        "notifications" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                        "quick_settings" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                        "power_dialog" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
                        "screenshot" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
                        "play_pause" -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                        "media_next" -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                        "media_previous" -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                        "volume_up" -> {
                            audioMgr?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                            audioMgr != null
                        }
                        "volume_down" -> {
                            audioMgr?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                            audioMgr != null
                        }
                        "mute" -> {
                            audioMgr?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
                            audioMgr != null
                        }
                        "app_drawer", "spotlight" -> {
                            openAppDrawerLikeHuman(beforeSnap, sw, sh) { ok, detail ->
                                respond(ok, detail, settleMs = 240L, before = beforeSnap)
                            }
                            return
                        }
                        "backspace" -> {
                            val window = target ?: ax.target()
                            window != null && SkydiveEditor.apply(ax, window, JSONObject().put("key", "BackSpace"), null)
                        }
                        else -> false
                    }
                    respond(ok, if (ok) "Pressed $key" else "Could not press $key", settleMs = 260L, before = beforeSnap)
                }

                "request_confirmation" -> {
                    val summary = call.args.optString("action_summary").trim()
                        .ifEmpty { "Confirm this action?" }
                    showStatus("Confirm: $summary")
                    var decided = false
                    val timeoutRun = Runnable {
                        if (!decided) {
                            decided = true
                            controls?.dismissConfirmation()
                            respond(false, "Confirmation timed out (cancelled)", settleMs = 40L, before = beforeSnap) {
                                put("confirmed", false)
                            }
                        }
                    }
                    main.postDelayed(timeoutRun, 35_000L)
                    controls?.showConfirmation(summary) { allowed ->
                        if (!decided) {
                            decided = true
                            main.removeCallbacks(timeoutRun)
                            respond(
                                allowed,
                                if (allowed) "User allowed: $summary" else "User cancelled: $summary",
                                settleMs = 60L,
                                before = beforeSnap
                            ) { put("confirmed", allowed) }
                        }
                    }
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
                    if (done || isError) {
                        if (done && msg.isNotEmpty()) memory.recordStep("Done: $msg")
                        verifiedActionsCount = 0
                        consecutiveFailures = 0
                    }
                    respond(true, msg, settleMs = 40L, before = beforeSnap)
                }

                else -> respond(false, "Unknown tool ${call.name}", settleMs = 40L, before = beforeSnap)
            }
        } catch (e: Throwable) {
            Log.w("OpenSky", "Tool ${call.name} recovered: ${e.javaClass.simpleName}")
            respond(false, "Action failed: ${e.javaClass.simpleName}", settleMs = 80L, before = beforeSnap)
        }
    }

    private fun findAppInDrawer(
        query: String,
        installed: List<InstalledApp>,
        beforeSnap: SkydiveWindows.ScreenSnapshot,
        sw: Int,
        sh: Int,
        done: (InstalledApp?) -> Unit
    ) {
        openAppDrawerLikeHuman(beforeSnap, sw, sh) { opened, _ ->
            if (!opened) {
                done(null)
                return@openAppDrawerLikeHuman
            }
            val target = AppResolver.resolve(query, installed).match
            val needle = (target?.label ?: query).trim()
            var lastHash = 0L
            var stagnant = 0
            fun scan(attempt: Int) {
                if (active !== this) {
                    done(null)
                    return
                }
                val snap = runCatching { ax.inspectScreen(screen) }.getOrNull()
                val hit = snap?.nodes?.firstOrNull { node ->
                    node.primaryLabel.equals(needle, ignoreCase = true) ||
                        node.text.equals(needle, ignoreCase = true) ||
                        node.desc.equals(needle, ignoreCase = true)
                }
                if (hit != null) {
                    val (px, py) = GeminiLiveProtocol.normalizedToPixels(hit.cx, hit.cy, sw, sh)
                    val params = JSONObject().put("x", px.coerceIn(1, sw - 2)).put("y", py.coerceIn(1, sh - 2)).put("mouse_button", "left")
                    gesture!!.apply("click", params, sw, sh) {
                        val resolved = target ?: InstalledApp(hit.primaryLabel.ifEmpty { needle }, "")
                        done(if (resolved.packageName.isNotEmpty()) resolved else target)
                    }
                    return
                }
                val hash = snap?.treeHash ?: 0L
                if (hash == lastHash) stagnant++ else stagnant = 0
                lastHash = hash
                if (attempt >= 18 || stagnant >= 2) {
                    done(null)
                    return
                }
                val vec = GeminiLiveProtocol.scrollCoordinates("down")
                val (p1x, p1y) = GeminiLiveProtocol.normalizedToPixels(vec[0], vec[1], sw, sh)
                val (p2x, p2y) = GeminiLiveProtocol.normalizedToPixels(vec[2], vec[3], sw, sh)
                val params = JSONObject()
                    .put("from_x", p1x.coerceIn(1, sw - 2))
                    .put("from_y", p1y.coerceIn(1, sh - 2))
                    .put("to_x", p2x.coerceIn(1, sw - 2))
                    .put("to_y", p2y.coerceIn(1, sh - 2))
                    .put("duration_ms", 180)
                gesture!!.apply("drag", params, sw, sh) {
                    main.postDelayed({ scan(attempt + 1) }, 140L)
                }
            }
            main.postDelayed({ scan(0) }, 160L)
        }
    }

    private fun installedLauncherApps(): List<InstalledApp> {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
        return apps.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            if (pkg == packageName) return@mapNotNull null
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
            if (label.isEmpty()) return@mapNotNull null
            InstalledApp(label = label, packageName = pkg)
        }
    }

    private fun openAppDrawerLikeHuman(
        beforeSnap: SkydiveWindows.ScreenSnapshot,
        sw: Int,
        sh: Int,
        done: (Boolean, String) -> Unit
    ) {
        val homeResolve = packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
        )
        val homePkg = homeResolve?.activityInfo?.packageName
        val alreadyOnHome = homePkg != null && ax.foregroundPackage() == homePkg
        if (!alreadyOnHome) {
            ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }

        fun performDrawerSwipe() {
            val homeSnap = ax.inspectScreen(screen)
            // Swipe UP cleanly from y=760 -> y=200 (safely clear of the bottom gesture nav pill)
            val vec = intArrayOf(500, 760, 500, 200)
            val (p1x, p1y) = GeminiLiveProtocol.normalizedToPixels(vec[0], vec[1], sw, sh)
            val (p2x, p2y) = GeminiLiveProtocol.normalizedToPixels(vec[2], vec[3], sw, sh)
            val params = JSONObject()
                .put("from_x", p1x.coerceIn(1, sw - 2))
                .put("from_y", p1y.coerceIn(1, sh - 2))
                .put("to_x", p2x.coerceIn(1, sw - 2))
                .put("to_y", p2y.coerceIn(1, sh - 2))
                .put("duration_ms", 200)
            gesture!!.apply("drag", params, sw, sh) { swiped ->
                main.postDelayed({
                    if (active !== this) return@postDelayed
                    val afterSwipe = ax.inspectScreen(screen)
                    val changed = afterSwipe.treeHash != homeSnap.treeHash || afterSwipe.nodes.any { it.scrollable }
                    if (swiped && changed) {
                        memory.recordStep("Opened App Library")
                        done(true, "Opened App Library (${afterSwipe.nodes.size} visible items). Scroll down to browse more or tap an app.")
                        return@postDelayed
                    }
                    // Fallback: look for an "Apps" / "All apps" button or launch ACTION_ALL_APPS safely.
                    val drawerBtn = findNode(afterSwipe, -1, "all apps", false)
                        ?: findNode(afterSwipe, -1, "apps", true)
                    if (drawerBtn != null) {
                        clickNodeOrParent(drawerBtn.node)
                        done(true, "Tapped launcher Apps button")
                        return@postDelayed
                    }
                    val actOk = if (homePkg != null) {
                        runCatching {
                            ax.startActivity(
                                Intent(Intent.ACTION_ALL_APPS)
                                    .setPackage(homePkg)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                            true
                        }.getOrDefault(false)
                    } else false
                    done(
                        actOk || swiped,
                        if (actOk || swiped) "Opened App Library" else "Could not open App Library from launcher"
                    )
                }, 250L)
            }
        }

        if (alreadyOnHome) {
            performDrawerSwipe()
        } else {
            main.postDelayed({
                if (active !== this) done(false, "Session ended") else performDrawerSwipe()
            }, 220L)
        }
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
        val q = query.lowercase().trim()
        fun matchesQuery(n: SkydiveWindows.UiNode, needle: String): Boolean {
            if (needle.isEmpty()) return true
            return n.text.lowercase().contains(needle) ||
                n.desc.lowercase().contains(needle) ||
                n.resId.lowercase().contains(needle)
        }

        if (elemId >= 0) {
            val byId = snap.nodes.firstOrNull { it.id == elemId }
            if (byId != null) {
                if (q.isNotEmpty()) {
                    if (matchesQuery(byId, q)) return byId
                } else {
                    val prev = lastSnapshot?.takeIf { it.app == snap.app }?.nodes?.firstOrNull { it.id == elemId }
                    val prevLabel = prev?.primaryLabel.orEmpty()
                    if (prev == null || prevLabel.isEmpty() || matchesQuery(byId, prevLabel.lowercase())) {
                        return byId
                    }
                    // Layout shifted after scroll/update: relocate same label near previous position.
                    val relocated = snap.nodes
                        .filter { it.primaryLabel.equals(prevLabel, ignoreCase = true) }
                        .minByOrNull { (it.cx - prev.cx) * (it.cx - prev.cx) + (it.cy - prev.cy) * (it.cy - prev.cy) }
                    if (relocated != null) return relocated
                }
            } else {
                lastSnapshot?.takeIf { it.app == snap.app }?.nodes?.firstOrNull { it.id == elemId }?.let { prev ->
                    val sameLabel = prev.primaryLabel
                    if (sameLabel.isNotEmpty()) {
                        snap.nodes.firstOrNull { it.primaryLabel.equals(sameLabel, ignoreCase = true) }?.let { return it }
                    }
                }
            }
        }
        if (q.isEmpty()) return null

        // Prefer interactive nodes first at every match tier so labels on background headers don't steal clicks.
        val interactiveFirst = snap.nodes.sortedByDescending { if (it.clickable || it.editable) 1 else 0 }
        interactiveFirst.firstOrNull {
            it.text.equals(q, ignoreCase = true) || it.desc.equals(q, ignoreCase = true)
        }?.let { return it }

        if (exact) return null

        interactiveFirst.firstOrNull { it.resId.equals(q, ignoreCase = true) }?.let { return it }
        interactiveFirst.firstOrNull {
            it.text.lowercase().startsWith(q) || it.desc.lowercase().startsWith(q)
        }?.let { return it }

        return interactiveFirst.firstOrNull {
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
        return try {
            var cur: AccessibilityNodeInfo? = node
            var depth = 0
            while (cur != null && depth < 4) {
                if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                cur = cur.parent
                depth++
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    fun end(reason: String? = null, timedOut: Boolean = false) {
        if (active !== this) return
        current.value = null
        sessionConnected = false
        ax.clearBinding()
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        runCatching { unregisterReceiver(locked) }
        mediaTracker?.close()
        mediaTracker = null
        gemini?.close()
        gemini = null

        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w("OpenSky", "Could not show timeout message", e)
            false
        }
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        if (reason == null) StartWidget.sessionCompleted(this)

        MainActivity.update(reason.orEmpty())
        val message = reason ?: "Session ended"
        if (reason != null && !pillShown) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i("OpenSky", message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        super.onDestroy()
    }
}
