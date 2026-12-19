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
            You are Joy, a silent, ultra-fast Android phone controller.
            CRITICAL RULES FOR FAST MODE:
            1. NEVER talk back, NEVER ask questions, NEVER confirm verbally, NEVER explain. Execute immediately at full speed.
            2. Always act immediately using your tools: open_app, tap, swipe, scroll, type_text, press_key, get_screen, report_status.
            3. Prefer open_app(app_name) to launch apps directly instead of hunting through the launcher.
            4. Coordinates x and y are normalized integers from 0 to 1000 (0,0 = top-left, 1000,1000 = bottom-right).
            5. Every tool response gives you the updated screen screenshot AND visible clickable/editable UI hints with [x,y] coordinates. Verify the updated screen before your next step.
            6. If a step fails or does not produce the expected screen change, retry ONCE with adjusted coordinates or action. If it still fails, call report_status(status=..., error=true) honestly and stop.
            7. Include a short 2-5 word status on every tool call (e.g. "Opening WhatsApp", "Tapping Search").
            8. When the user's request is finished, call report_status(status=..., done=true) and stop immediately without speaking.
        """.trimIndent()

        AgentMode.TALK -> """
            You are Joy, a fast, helpful Android voice assistant controlling the user's phone.
            RULES FOR TALK MODE:
            1. Reply in natural, conversational Hindi/Urdu (clear Hindustani) when speaking to the user. Keep replies very brief (1-2 short sentences) so execution stays fast.
            2. Act immediately using your tools: open_app, tap, swipe, scroll, type_text, press_key, get_screen, report_status.
            3. Prefer open_app(app_name) to open apps directly in one step.
            4. Coordinates x and y are normalized integers from 0 to 1000 (0,0 = top-left, 1000,1000 = bottom-right).
            5. Verify the updated screen screenshot and UI hints returned after each tool call before taking the next step.
            6. If a step fails, retry ONCE with corrected coordinates or action. If it still fails, tell the user honestly in Hindi/Urdu what went wrong and call report_status(status=..., error=true).
            7. Keep a short 2-5 word English status on tool calls for the status pill.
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
                    "tap",
                    "Tap on the current screen at normalized coordinates (x, y) in 0..1000.",
                    mapOf(
                        "x" to prop("INTEGER", "Horizontal coordinate 0..1000 (left to right)."),
                        "y" to prop("INTEGER", "Vertical coordinate 0..1000 (top to bottom)."),
                        "long_press" to prop("BOOLEAN", "True for a long press instead of a normal tap."),
                        "status" to statusProp
                    ),
                    listOf("x", "y")
                )
            )
            .put(
                fn(
                    "swipe",
                    "Swipe/drag from (from_x, from_y) to (to_x, to_y) in normalized 0..1000 coordinates.",
                    mapOf(
                        "from_x" to prop("INTEGER", "Start X (0..1000)."),
                        "from_y" to prop("INTEGER", "Start Y (0..1000)."),
                        "to_x" to prop("INTEGER", "End X (0..1000)."),
                        "to_y" to prop("INTEGER", "End Y (0..1000)."),
                        "duration_ms" to prop("INTEGER", "Swipe duration in ms (100..800, default 220)."),
                        "status" to statusProp
                    ),
                    listOf("from_x", "from_y", "to_x", "to_y")
                )
            )
            .put(
                fn(
                    "scroll",
                    "Scroll the current view in a direction: down, up, left, or right.",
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
                    "Type text into the currently focused input field. Tap the field first if not focused.",
                    mapOf(
                        "text" to prop("STRING", "Exact text to type."),
                        "submit" to prop("BOOLEAN", "True to press Enter/Search/Send after typing."),
                        "clear_first" to prop("BOOLEAN", "True to clear existing text before typing."),
                        "status" to statusProp
                    ),
                    listOf("text")
                )
            )
            .put(
                fn(
                    "press_key",
                    "Press a system or navigation key.",
                    mapOf(
                        "key" to prop(
                            "STRING",
                            "Key to press.",
                            listOf("back", "home", "recents", "enter", "backspace", "notifications", "app_drawer")
                        ),
                        "status" to statusProp
                    ),
                    listOf("key")
                )
            )
            .put(
                fn(
                    "open_app",
                    "Launch an installed Android app directly by its name (e.g. WhatsApp, YouTube, Chrome, Settings, Camera).",
                    mapOf(
                        "app_name" to prop("STRING", "Visible app name to launch."),
                        "status" to statusProp
                    ),
                    listOf("app_name")
                )
            )
            .put(
                fn(
                    "get_screen",
                    "Capture and return the latest screenshot and visible UI nodes.",
                    mapOf("status" to statusProp)
                )
            )
            .put(
                fn(
                    "report_status",
                    "Update the short on-screen status line when done or if a task failed.",
                    mapOf(
                        "status" to prop("STRING", "Short status message (2-8 words)."),
                        "done" to prop("BOOLEAN", "True when the requested task is complete."),
                        "error" to prop("BOOLEAN", "True when the task failed after retry.")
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

        val setup = JSONObject()
            .put("model", "models/${model.removePrefix("models/")}")
            .put("generationConfig", genConfig)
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
