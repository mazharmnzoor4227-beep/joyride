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
    data class OutputTranscript(val text: String) : ServerEvent()
    data object Interrupted : ServerEvent()
    data object TurnComplete : ServerEvent()
    data class Error(val message: String) : ServerEvent()
}

internal object GeminiLiveProtocol {
    fun systemPrompt(mode: AgentMode): String = when (mode) {
        AgentMode.FAST -> """
            You are Joy, a silent, strictly verified Android phone controller.
            CRITICAL RULES FOR FAST MODE:
            1. NEVER talk back, NEVER ask questions, NEVER explain. Execute immediately using tools only.
            2. NEVER guess tap coordinates from the image alone. Every tool response returns the live Accessibility `nodes` array with exact `id`, `text`, `desc`, `res`, and `center: [x,y]` (0..1000).
            3. Before tapping anything on a new screen, use `get_screen` first if you don't have the current screen's `nodes` yet.
            4. ALWAYS prefer `tap_element(query=...)` or `tap_element(element_id=...)` so taps use real element bounds.
            5. Opening an app: call `open_app(app_name)` and check `verified_foreground == true` in the response before continuing.
            6. Finding a person/chat/item by name: call `tap_element(query="<exact name>")`. If `found == false`, NEVER tap another person or random row — use `scroll(direction="down")` and check the new `nodes`, or tap the Search button (`tap_element(query="Search")`) and type the name to filter, then verify the exact name in `nodes` before tapping.
            7. Typing a message: call `type_text(text="...", field_query="Message", clear_first=true, tap_send=true)` (or set `tap_send=false` and tap Send explicitly). Never send random spaces or extra keys.
            8. Verify every step from the returned screenshot AND `nodes` before the next step. If a step fails, retry ONCE with corrected action/element. If it fails twice, stop and call `report_status(status="Failed: <exact reason>", error=true)`.
            9. NEVER call `report_status(done=true)` until you have verified on the latest screenshot + `nodes` that the requested action actually succeeded (e.g., message visible in chat / app open).
            10. Include a short 2-5 word `status` on every tool call.
        """.trimIndent()

        AgentMode.TALK -> """
            You are Joy, a helpful, strictly verified Android voice assistant.
            RULES FOR TALK MODE:
            1. Speak in natural, concise Hindi/Urdu (1-2 short sentences max) while executing tools.
            2. NEVER guess tap coordinates from the image alone. Every tool response includes the live Accessibility `nodes` array with exact `id`, `text`, `desc`, `res`, and `center: [x,y]` (0..1000).
            3. If you don't have `nodes` for the current screen yet, call `get_screen()` first.
            4. Use `open_app(app_name)` to open apps and verify `verified_foreground == true`.
            5. Use `tap_element(query=...)` or `tap_element(element_id=...)` to tap real elements by exact text/id. If a name is not found, scroll or use Search — NEVER tap a wrong chat or random item.
            6. Use `type_text(text=..., field_query=..., clear_first=true, tap_send=...)` to focus the real input box, verify the typed text, and tap Send.
            7. Verify each step from the returned screenshot + `nodes`. If a step fails, retry ONCE. If it fails twice, stop, call `report_status(status=..., error=true)`, and honestly tell the user in Hindi/Urdu what failed.
            8. NEVER say the task is done unless verified on the latest screenshot and `nodes`.
        """.trimIndent()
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
                    "Capture fresh screenshot and live Accessibility node tree (element ids, texts, descriptions, and exact bounds).",
                    mapOf("status" to statusProp)
                )
            )
            .put(
                fn(
                    "open_app",
                    "Launch an installed Android app via package intent and verify it reaches the foreground.",
                    mapOf(
                        "app_name" to prop("STRING", "App name to launch (e.g. WhatsApp, YouTube, Settings)."),
                        "status" to statusProp
                    ),
                    listOf("app_name")
                )
            )
            .put(
                fn(
                    "tap_element",
                    "Find a visible element in the live Accessibility node tree by text/description query or element_id, glide the cursor to its real bounds center, and tap it. Fails safely if not found (never taps a wrong element).",
                    mapOf(
                        "query" to prop("STRING", "Exact or partial text / description of the button, chat name, or icon to tap."),
                        "element_id" to prop("INTEGER", "Exact node id from the latest `nodes` list."),
                        "exact" to prop("BOOLEAN", "If true, require exact case-insensitive text match."),
                        "status" to statusProp
                    )
                )
            )
            .put(
                fn(
                    "tap",
                    "Fallback coordinate tap at normalized (x, y) in 0..1000. Only use when the target has no Accessibility node (e.g. WebView/game) and after inspecting the screen.",
                    mapOf(
                        "x" to prop("INTEGER", "Horizontal coordinate 0..1000."),
                        "y" to prop("INTEGER", "Vertical coordinate 0..1000."),
                        "long_press" to prop("BOOLEAN", "True for a long press."),
                        "status" to statusProp
                    ),
                    listOf("x", "y")
                )
            )
            .put(
                fn(
                    "swipe",
                    "Swipe/drag from (from_x, from_y) to (to_x, to_y) in 0..1000 coordinates.",
                    mapOf(
                        "from_x" to prop("INTEGER", "Start X (0..1000)."),
                        "from_y" to prop("INTEGER", "Start Y (0..1000)."),
                        "to_x" to prop("INTEGER", "End X (0..1000)."),
                        "to_y" to prop("INTEGER", "End Y (0..1000)."),
                        "status" to statusProp
                    ),
                    listOf("from_x", "from_y", "to_x", "to_y")
                )
            )
            .put(
                fn(
                    "scroll",
                    "Scroll the current screen in a direction: down, up, left, or right.",
                    mapOf(
                        "direction" to prop("STRING", "Scroll direction.", listOf("down", "up", "left", "right")),
                        "x" to prop("INTEGER", "Optional anchor X (0..1000, default 500)."),
                        "y" to prop("INTEGER", "Optional anchor Y (0..1000, default 500)."),
                        "status" to statusProp
                    ),
                    listOf("direction")
                )
            )
            .put(
                fn(
                    "type_text",
                    "Focus the real editable field from the Accessibility node tree, set exact text, verify the text is in the field, and optionally tap the real Send button.",
                    mapOf(
                        "text" to prop("STRING", "Exact message or search text to type."),
                        "field_query" to prop("STRING", "Optional label/hint of the input box to focus first (e.g. Message, Search)."),
                        "clear_first" to prop("BOOLEAN", "True to replace existing text cleanly (default true)."),
                        "tap_send" to prop("BOOLEAN", "True to find and tap the real Send/Search button after verifying text."),
                        "status" to statusProp
                    ),
                    listOf("text")
                )
            )
            .put(
                fn(
                    "press_key",
                    "Press a system navigation key.",
                    mapOf(
                        "key" to prop(
                            "STRING",
                            "Key to press.",
                            listOf("back", "home", "recents", "backspace", "notifications", "app_drawer")
                        ),
                        "status" to statusProp
                    ),
                    listOf("key")
                )
            )
            .put(
                fn(
                    "report_status",
                    "Report verified completion or honest failure on screen.",
                    mapOf(
                        "status" to prop("STRING", "Short factual status (2-8 words)."),
                        "done" to prop("BOOLEAN", "True ONLY when verified on screen that the full task succeeded."),
                        "error" to prop("BOOLEAN", "True when a step failed after retry.")
                    ),
                    listOf("status")
                )
            )
    }

    fun buildSetupMessage(model: String, mode: AgentMode, voiceName: String): JSONObject {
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
                .put("startOfSpeechSensitivity", "START_SENSITIVITY_LOW")
                .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                .put("prefixPaddingMs", 250)
                .put("silenceDurationMs", 700)
        )

        val setup = JSONObject()
            .put("model", "models/${model.removePrefix("models/")}")
            .put("generationConfig", genConfig)
            .put("realtimeInputConfig", realtimeInputConfig)
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt(mode)))
                )
            )
            .put(
                "tools",
                JSONArray().put(JSONObject().put("functionDeclarations", toolDeclarations()))
            )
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

    fun scrollCoordinates(direction: String, anchorX: Int = 500, anchorY: Int = 500): IntArray {
        val x = anchorX.coerceIn(120, 880)
        val y = anchorY.coerceIn(220, 780)
        return when (direction.lowercase()) {
            "down" -> intArrayOf(x, 760, x, 240)
            "up" -> intArrayOf(x, 240, x, 760)
            "right" -> intArrayOf(800, y, 200, y)
            "left" -> intArrayOf(200, y, 800, y)
            else -> intArrayOf(x, 760, x, 240)
        }
    }
}
