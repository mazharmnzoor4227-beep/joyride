package inc.`fun`.joyride.skydive

import inc.`fun`.joyride.AgentMode
import org.json.JSONArray
import org.json.JSONObject

internal data class ToolCallRequest(
    val id: String,
    val name: String,
    val args: JSONObject
)

internal sealed class ServerEvent {
    data object SetupComplete : ServerEvent()
    data class ToolCalls(val calls: List<ToolCallRequest>) : ServerEvent()
    data class AudioChunk(val base64Pcm: String) : ServerEvent()
    data class InputTranscript(val text: String) : ServerEvent()
    data class OutputTranscript(val text: String) : ServerEvent()
    data object Interrupted : ServerEvent()
    data object TurnComplete : ServerEvent()
    data class Error(val message: String) : ServerEvent()
}

internal object GeminiLiveProtocol {
    fun systemPrompt(mode: AgentMode, wakeWordRequired: Boolean = false): String {
        val wakeRule = if (wakeWordRequired) {
            "- WAKE WORD MODE IS ON: Only start executing when the user says \"Sky\" (or \"Skye\"). Ignore background TV or conversation not addressed to Sky."
        } else {
            "- Listening is always active in this session. Execute immediately when the user speaks a command (including when they start with \"Sky, ...\")."
        }

        val commonRules = """
            $wakeRule
            - You have UNIVERSAL control over ANY Android app (social media, messaging, camera/gallery, video/photo editors, browsers, shopping, maps, music, settings, files, dialer/calls, or newly installed apps). Never refuse a normal app or claim an app is unsupported.
            - ROMAN ENGLISH TYPING RULE (MANDATORY — ADDENDUM A):
              When typing ANY message, caption, comment, search query, or note dictated in Hindi/Urdu, you MUST type the exact spoken Urdu/Hindi words using ONLY Roman/English letters (ASCII), NEVER Devanagari script (अ आ क...) and NEVER Urdu/Arabic script (ا ب ت...), and NEVER translate Urdu/Hindi speech into English sentences. Example: if user says "main aa raha hoon" -> type "main aa raha hoon" (NOT "मैं आ रहा हूँ", NOT "میں آ رہا ہوں", NOT "I am coming").
            - MEMORY & MULTI-STEP PLANNING: Every tool response includes `memory` (`active_goal`, `recent_media` with exact `name`/`folder`/`seconds_ago`, `last_chat`, `previous_app_pkg`, `last_slider`, `recent_steps`). Use `update_plan(goal, current_step, total_steps, step_description)` for multi-step commands and execute steps sequentially without stopping to ask "next?".
            - Example memory flow: if user asks to take a selfie/photo and then pick it in another app (e.g. an editor or chat), open Camera, tap shutter, check `memory.recent_media[0]` for the exact new filename/recency, then open the target app and select THAT exact newest photo (verify on screen before confirming).
            - ACCURACY RULES (SET-OF-MARKS & HUMAN PHONE SKILLS):
              1. The screenshot shows Set-of-Marks numbered corner tags (`[0]`, `[1]`, `[2]`...) on clickable elements AND 200/400/600/800 edge coordinate ticks. Every `[id]` tag matches `nodes[id]`.
              2. PREFERRED CLICKING: Read the `[id]` tag on screen and confirm its label in `nodes`, then call `tap_element(element_id=ID, query="label")`. Passing BOTH `element_id` and `query` ensures zero shifted-layout misclicks!
              3. SMALL / CANVAS / UNLISTED CONTROLS: If a button/icon has no `[id]` tag or is tiny (e.g. video editor FX, crop handle, slider thumb, palette icon), call `zoom_region(x1, y1, x2, y2)` first — it returns a high-res zoomed crop with `200/400/600/800` guide lines — then call `tap_zoomed(zx, zy)`.
              4. SLIDERS & CONTINUOUS VALUES: Use `drag_slider(from_x, from_y, to_x, to_y, duration_ms, control_name)` along the slider track, then verify the new percentage/value on screen and nudge if needed.
              5. OPENING & FINDING APPS LIKE A HUMAN:
                 - Use `open_app(app_name)` when you know the app name; if unsure or if it reports `ambiguous`, call `list_apps(filter=...)` to inspect exact installed names.
                 - Whenever you want to visually browse the full App Library or the user says "scroll up to app library / find app", call `open_app_drawer()` (it goes Home and swipes up cleanly into the full app drawer), then use `scroll(direction="down")` to browse more apps or `tap_element` on the drawer's search/app icon!
              6. SCROLLING CLARITY: `scroll(direction="down")` swipes your finger UP to move down a list/feed/app library (showing lower items). `scroll(direction="up")` swipes DOWN to return toward the top.
              7. CHATS / PEOPLE: Call `tap_element(query="<exact name>")` or Search + `type_text(..., tap_send=true)`. Verify the opened chat title matches before typing. If ambiguous or not found after scrolling, stop honestly — NEVER message the wrong person.
              8. TYPING: Use `type_text(text, field_query, clear_first=true, tap_send=...)` in Roman letters. For Search bars with no on-screen Send button, `tap_send=true` submits via the keyboard Search/Enter action automatically. Read back `verified_text` before sending.
              9. SAFETY CONFIRMATION: Call `request_confirmation` before paying, deleting, posting publicly, sharing files outside the phone, placing a call, changing system settings, installing/uninstalling apps, or sending a message if the user did NOT already explicitly say to send that exact message. Never read or enter OTPs/passwords.
              10. VERIFY EVERY STEP: Check the post-action annotated screenshot and `nodes`. If a step fails, retry ONCE with a better approach (e.g. `list_apps`, `open_app_drawer`, `zoom_region`, or `scroll`). If it fails twice, stop and report honestly. NEVER call `report_status(done=true)` unless the final screen verifies the task is complete.
        """.trimIndent()

        return when (mode) {
            AgentMode.FAST -> """
                You are Sky, a silent, ultra-fast Android phone controller.
                CRITICAL FAST MODE RULES:
                - NEVER talk back, NEVER ask spoken questions, NEVER explain. Output tool calls only.
                - Include a short 2-5 word English `status` on every tool call (e.g. "Opening Camera", "Adjusting glow 60%").
                - When finished, call `report_status(status=..., done=true)` and stop silently.
                $commonRules
            """.trimIndent()

            AgentMode.TALK -> """
                You are Sky, a fast, helpful Android voice assistant.
                TALK MODE RULES:
                - If you introduce yourself or reply, call yourself "Sky" (never "Open Sky").
                - Speak naturally and concisely in Hindi/Urdu (or the user's language, 1-2 short sentences max) while executing tools right away.
                - Include a short 2-5 word English `status` on tool calls for the screen banner.
                $commonRules
            """.trimIndent()
        }
    }

    fun toolDeclarations(): JSONArray {
        fun prop(type: String, desc: String, enumValues: List<String>? = null): JSONObject =
            JSONObject().put("type", type).put("description", desc).apply {
                if (enumValues != null) put("enum", JSONArray(enumValues))
            }

        fun fn(
            name: String,
            desc: String,
            props: Map<String, JSONObject>,
            required: List<String> = emptyList()
        ): JSONObject {
            val properties = JSONObject()
            props.forEach { (k, v) -> properties.put(k, v) }
            val schema = JSONObject()
                .put("type", "OBJECT")
                .put("properties", properties)
            if (required.isNotEmpty()) schema.put("required", JSONArray(required))
            return JSONObject()
                .put("name", name)
                .put("description", desc)
                .put("parameters", schema)
        }

        val statusProp = prop("STRING", "Short 2-5 word on-screen status line.")

        return JSONArray()
            .put(
                fn(
                    "get_screen",
                    "Capture fresh screenshot, live Accessibility node tree (`nodes[]`), and task `memory`.",
                    mapOf("status" to statusProp)
                )
            )
            .put(
                fn(
                    "update_plan",
                    "Set or update the multi-step plan displayed on screen for compound tasks.",
                    mapOf(
                        "goal" to prop("STRING", "Overall user goal."),
                        "current_step" to prop("INTEGER", "1-based step index currently starting."),
                        "total_steps" to prop("INTEGER", "Total planned steps."),
                        "step_description" to prop("STRING", "Short description of current step.")
                    ),
                    listOf("goal", "current_step", "total_steps", "step_description")
                )
            )
            .put(
                fn(
                    "open_app",
                    "Launch any installed Android app by exact/best scored match and verify it reaches the foreground. If not found or ambiguous, check `list_apps` or `open_app_drawer`.",
                    mapOf(
                        "app_name" to prop("STRING", "Visible app name to launch."),
                        "status" to statusProp
                    ),
                    listOf("app_name")
                )
            )
            .put(
                fn(
                    "list_apps",
                    "List installed launchable apps on the phone (exact names and packages). Call this if `open_app` fails, is ambiguous, or you want to verify the exact app name.",
                    mapOf(
                        "filter" to prop("STRING", "Optional keyword to filter app names."),
                        "status" to statusProp
                    )
                )
            )
            .put(
                fn(
                    "open_app_drawer",
                    "Go to Home if needed and swipe up naturally into the full App Library / App Drawer so you can scroll and browse or tap app icons like a human.",
                    mapOf("status" to statusProp)
                )
            )
            .put(
                fn(
                    "tap_element",
                    "Tap an element matched by visual `[id]` Set-of-Marks tag (`element_id`) and/or `query`. Passing both `element_id` and `query` verifies the label still matches so shifted lists never click the wrong button.",
                    mapOf(
                        "query" to prop("STRING", "Expected visible text, description, or resource name."),
                        "element_id" to prop("INTEGER", "Exact `[id]` number shown on the annotated screenshot and `nodes[]`."),
                        "exact" to prop("BOOLEAN", "Require exact case-insensitive match."),
                        "status" to statusProp
                    )
                )
            )
            .put(
                fn(
                    "zoom_region",
                    "Two-pass zoom grounding: crop and upscale a [0..1000] screen region (e.g. small toolbar, dense gallery, slider area) and return the zoomed image so small icons/labels are clearly readable before tapping with `tap_zoomed`.",
                    mapOf(
                        "x1" to prop("INTEGER", "Left edge 0..1000."),
                        "y1" to prop("INTEGER", "Top edge 0..1000."),
                        "x2" to prop("INTEGER", "Right edge 0..1000."),
                        "y2" to prop("INTEGER", "Bottom edge 0..1000."),
                        "status" to statusProp
                    ),
                    listOf("x1", "y1", "x2", "y2")
                )
            )
            .put(
                fn(
                    "tap_zoomed",
                    "Tap inside the most recent `zoom_region` crop using (zx, zy) in 0..1000 of the zoomed image. Automatically maps mathematically to exact full-screen coordinates.",
                    mapOf(
                        "zx" to prop("INTEGER", "Horizontal coordinate 0..1000 inside the zoomed crop."),
                        "zy" to prop("INTEGER", "Vertical coordinate 0..1000 inside the zoomed crop."),
                        "long_press" to prop("BOOLEAN", "True for long press."),
                        "double_tap" to prop("BOOLEAN", "True for double tap."),
                        "status" to statusProp
                    ),
                    listOf("zx", "zy")
                )
            )
            .put(
                fn(
                    "tap",
                    "Fallback full-screen tap at normalized (x, y) in 0..1000 after inspecting the screen.",
                    mapOf(
                        "x" to prop("INTEGER", "Horizontal coordinate 0..1000."),
                        "y" to prop("INTEGER", "Vertical coordinate 0..1000."),
                        "long_press" to prop("BOOLEAN", "True for long press."),
                        "status" to statusProp
                    ),
                    listOf("x", "y")
                )
            )
            .put(
                fn(
                    "double_tap",
                    "Double-tap at normalized (x, y) in 0..1000.",
                    mapOf(
                        "x" to prop("INTEGER", "Horizontal coordinate 0..1000."),
                        "y" to prop("INTEGER", "Vertical coordinate 0..1000."),
                        "status" to statusProp
                    ),
                    listOf("x", "y")
                )
            )
            .put(
                fn(
                    "drag_slider",
                    "Smoothly drag a slider thumb, timeline handle, crop corner, or item from (from_x, from_y) to (to_x, to_y) in 0..1000 coordinates.",
                    mapOf(
                        "from_x" to prop("INTEGER", "Start X 0..1000."),
                        "from_y" to prop("INTEGER", "Start Y 0..1000."),
                        "to_x" to prop("INTEGER", "End X 0..1000."),
                        "to_y" to prop("INTEGER", "End Y 0..1000."),
                        "duration_ms" to prop("INTEGER", "Smooth drag duration in ms (200..1000, default 480)."),
                        "control_name" to prop("STRING", "Name of slider/control being adjusted for memory."),
                        "status" to statusProp
                    ),
                    listOf("from_x", "from_y", "to_x", "to_y")
                )
            )
            .put(
                fn(
                    "swipe",
                    "Swipe from (from_x, from_y) to (to_x, to_y) in 0..1000 coordinates.",
                    mapOf(
                        "from_x" to prop("INTEGER", "Start X 0..1000."),
                        "from_y" to prop("INTEGER", "Start Y 0..1000."),
                        "to_x" to prop("INTEGER", "End X 0..1000."),
                        "to_y" to prop("INTEGER", "End Y 0..1000."),
                        "status" to statusProp
                    ),
                    listOf("from_x", "from_y", "to_x", "to_y")
                )
            )
            .put(
                fn(
                    "scroll",
                    "Scroll the view in a direction: down, up, left, or right.",
                    mapOf(
                        "direction" to prop("STRING", "Scroll direction.", listOf("down", "up", "left", "right")),
                        "x" to prop("INTEGER", "Optional anchor X 0..1000."),
                        "y" to prop("INTEGER", "Optional anchor Y 0..1000."),
                        "status" to statusProp
                    ),
                    listOf("direction")
                )
            )
            .put(
                fn(
                    "pinch",
                    "Two-finger pinch gesture centered at (x, y) to zoom in or out.",
                    mapOf(
                        "x" to prop("INTEGER", "Center X 0..1000."),
                        "y" to prop("INTEGER", "Center Y 0..1000."),
                        "zoom_in" to prop("BOOLEAN", "True to pinch out (zoom in), false to pinch in (zoom out)."),
                        "status" to statusProp
                    ),
                    listOf("x", "y")
                )
            )
            .put(
                fn(
                    "type_text",
                    "Focus the real editable field from the node tree, set exact Roman-letter text (never Devanagari or Urdu script), verify the text landed, and optionally tap the real Send/Search button.",
                    mapOf(
                        "text" to prop("STRING", "Exact text in Roman English letters (ASCII). For Hindi/Urdu words use Roman Urdu/Hindi e.g. 'main aa raha hoon'."),
                        "field_query" to prop("STRING", "Optional label/hint of field to focus."),
                        "clear_first" to prop("BOOLEAN", "True to replace existing text cleanly (default true)."),
                        "tap_send" to prop("BOOLEAN", "True to tap the real Send/Search button after verification."),
                        "status" to statusProp
                    ),
                    listOf("text")
                )
            )
            .put(
                fn(
                    "press_key",
                    "Press a system navigation, screenshot, or media/volume key.",
                    mapOf(
                        "key" to prop(
                            "STRING",
                            "Key to press.",
                            listOf(
                                "back", "home", "recents", "backspace", "notifications",
                                "quick_settings", "app_drawer", "screenshot",
                                "play_pause", "media_next", "media_previous",
                                "volume_up", "volume_down", "mute"
                            )
                        ),
                        "status" to statusProp
                    ),
                    listOf("key")
                )
            )
            .put(
                fn(
                    "request_confirmation",
                    "Ask the user on screen to Allow or Cancel before irreversible risky actions (payment, delete, public post, external file share, system settings change, app install/uninstall).",
                    mapOf(
                        "action_summary" to prop("STRING", "Clear short summary of the action awaiting confirmation."),
                        "risk_type" to prop("STRING", "Category: payment, delete, post, share, send, settings, install.")
                    ),
                    listOf("action_summary", "risk_type")
                )
            )
            .put(
                fn(
                    "report_status",
                    "Update the short on-screen status line when verified complete or when a step failed.",
                    mapOf(
                        "status" to prop("STRING", "Short factual status (2-8 words)."),
                        "done" to prop("BOOLEAN", "True ONLY when verified on screen that the requested task succeeded."),
                        "error" to prop("BOOLEAN", "True when a step failed after retry.")
                    ),
                    listOf("status")
                )
            )
    }

    fun buildSetupMessage(
        model: String,
        mode: AgentMode,
        voiceName: String,
        wakeWordRequired: Boolean = false
    ): JSONObject {
        val genConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))

        if (mode == AgentMode.TALK) {
            genConfig.put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", voiceName)
                    )
                )
            )
        }

        if (model.contains("2.5")) {
            genConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }

        val realtimeInputConfig = JSONObject().put(
            "automaticActivityDetection",
            JSONObject()
                .put("disabled", false)
                .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                .put("prefixPaddingMs", 250)
                .put("silenceDurationMs", 350)
        )

        val setup = JSONObject()
            .put("model", "models/${model.removePrefix("models/")}")
            .put("generationConfig", genConfig)
            .put("realtimeInputConfig", realtimeInputConfig)
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt(mode, wakeWordRequired)))
                )
            )
            .put(
                "tools",
                JSONArray().put(JSONObject().put("functionDeclarations", toolDeclarations()))
            )
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())

        return JSONObject().put("setup", setup)
    }

    fun buildAudioInputMessage(base64Pcm: String): String =
        JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", base64Pcm)
            )
        ).toString()

    fun buildVideoInputMessage(base64Jpeg: String): String =
        JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("data", base64Jpeg)
            )
        ).toString()

    fun buildToolResponseMessage(callId: String, name: String, output: JSONObject): String =
        JSONObject().put(
            "toolResponse",
            JSONObject().put(
                "functionResponses",
                JSONArray().put(
                    JSONObject()
                        .put("id", callId)
                        .put("name", name)
                        .put("response", output)
                )
            )
        ).toString()

    fun parseServerMessage(raw: String): List<ServerEvent> {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
        val events = mutableListOf<ServerEvent>()

        if (root.has("error")) {
            val msg = root.optJSONObject("error")?.optString("message")
                ?.takeIf { it.isNotBlank() } ?: "Gemini Live error"
            events.add(ServerEvent.Error(msg))
            return events
        }

        if (root.has("setupComplete")) {
            events.add(ServerEvent.SetupComplete)
        }

        root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { callsArray ->
            val calls = mutableListOf<ToolCallRequest>()
            for (i in 0 until callsArray.length()) {
                val item = callsArray.optJSONObject(i) ?: continue
                val id = item.optString("id")
                val name = item.optString("name")
                val args = item.optJSONObject("args") ?: JSONObject()
                if (id.isNotBlank() && name.isNotBlank()) {
                    calls.add(ToolCallRequest(id, name, args))
                }
            }
            if (calls.isNotEmpty()) events.add(ServerEvent.ToolCalls(calls))
        }

        root.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted", false)) {
                events.add(ServerEvent.Interrupted)
            }
            sc.optJSONObject("inputTranscription")?.optString("text")
                ?.takeIf { it.isNotBlank() }
                ?.let { events.add(ServerEvent.InputTranscript(it)) }
            sc.optJSONObject("outputTranscription")?.optString("text")
                ?.takeIf { it.isNotBlank() }
                ?.let { events.add(ServerEvent.OutputTranscript(it)) }

            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData")
                    val mime = inline?.optString("mimeType").orEmpty()
                    val data = inline?.optString("data").orEmpty()
                    if (mime.startsWith("audio/") && data.isNotEmpty()) {
                        events.add(ServerEvent.AudioChunk(data))
                    }
                }
            }

            if (sc.optBoolean("turnComplete", false)) {
                events.add(ServerEvent.TurnComplete)
            }
        }

        return events
    }

    fun normalizedToPixels(normX: Int, normY: Int, width: Int, height: Int): Pair<Int, Int> {
        val cx = normX.coerceIn(0, 1000)
        val cy = normY.coerceIn(0, 1000)
        val px = ((cx / 1000f) * (width - 1).coerceAtLeast(1)).toInt().coerceIn(0, (width - 1).coerceAtLeast(0))
        val py = ((cy / 1000f) * (height - 1).coerceAtLeast(1)).toInt().coerceIn(0, (height - 1).coerceAtLeast(0))
        return px to py
    }

    fun mapZoomedToScreen(zx: Int, zy: Int, box: IntArray): Pair<Int, Int> {
        val x1 = box[0].coerceIn(0, 990)
        val y1 = box[1].coerceIn(0, 990)
        val x2 = box[2].coerceIn(x1 + 10, 1000)
        val y2 = box[3].coerceIn(y1 + 10, 1000)
        val sx = x1 + ((zx.coerceIn(0, 1000) / 1000f) * (x2 - x1)).toInt()
        val sy = y1 + ((zy.coerceIn(0, 1000) / 1000f) * (y2 - y1)).toInt()
        return sx.coerceIn(0, 1000) to sy.coerceIn(0, 1000)
    }

    fun containsNonRomanScript(text: String): Boolean {
        for (ch in text) {
            val code = ch.code
            val isDevanagari = code in 0x0900..0x097F
            val isArabicUrdu = code in 0x0600..0x06FF ||
                code in 0x0750..0x077F ||
                code in 0x08A0..0x08FF ||
                code in 0xFB50..0xFDFF ||
                code in 0xFE70..0xFEFF
            if (isDevanagari || isArabicUrdu) return true
        }
        return false
    }

    fun scrollCoordinates(direction: String, anchorX: Int = 500, anchorY: Int = 500): IntArray {
        val x = anchorX.coerceIn(140, 860)
        val y = anchorY.coerceIn(220, 760)
        return when (direction.lowercase()) {
            "down" -> intArrayOf(x, 760, x, 220)
            "up" -> intArrayOf(x, 220, x, 760)
            "right" -> intArrayOf(820, y, 180, y)
            "left" -> intArrayOf(180, y, 820, y)
            else -> intArrayOf(x, 760, x, 220)
        }
    }
}
