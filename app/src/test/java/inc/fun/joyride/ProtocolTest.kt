package inc.`fun`.joyride.skydive

import inc.`fun`.joyride.AgentMode
import inc.`fun`.joyride.GeminiKeyVerifier
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test fun rotationPreservesCaptureBudgetAndEvenDimensions() {
        assertEquals(540 to 1212, ScreenCapture.captureSize(1080, 2426))
        assertEquals(1212 to 540, ScreenCapture.captureSize(2426, 1080))
        assertEquals(540 to 540, ScreenCapture.captureSize(1080, 1080))
    }

    @Test fun liveModelSelectionPrefersNativeAudioBidiModels() {
        val json = JSONObject().put(
            "models",
            JSONArray()
                .put(
                    JSONObject().put("name", "models/gemini-2.5-flash")
                        .put("supportedGenerationMethods", JSONArray().put("generateContent"))
                )
                .put(
                    JSONObject().put("name", "models/gemini-2.0-flash-exp")
                        .put("supportedGenerationMethods", JSONArray().put("generateContent").put("bidiGenerateContent"))
                )
                .put(
                    JSONObject().put("name", "models/gemini-2.5-flash-native-audio-preview-12-2025")
                        .put("supportedGenerationMethods", JSONArray().put("bidiGenerateContent"))
                )
        )
        val picked = GeminiKeyVerifier.selectLiveModels(json)
        assertEquals(
            listOf("gemini-2.5-flash-native-audio-preview-12-2025", "gemini-2.0-flash-exp"),
            picked
        )
    }

    @Test fun apiErrorParsingDoesNotLeakKey() {
        val msg = GeminiKeyVerifier.extractApiError(
            """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key."}}""",
            400
        )
        assertTrue(msg.contains("API key not valid"))
        assertTrue(msg.contains("HTTP 400"))
        assertEquals(
            "Gemini API quota exceeded (HTTP 429).",
            GeminiKeyVerifier.extractApiError(null, 429)
        )
    }

    @Test fun setupPayloadRespectsFastAndTalkModes() {
        val fast = GeminiLiveProtocol.buildSetupMessage(
            "gemini-2.5-flash-native-audio-preview-12-2025",
            AgentMode.FAST,
            "Aoede"
        ).getJSONObject("setup")
        assertEquals("models/gemini-2.5-flash-native-audio-preview-12-2025", fast.getString("model"))
        val fastGen = fast.getJSONObject("generationConfig")
        assertFalse(fastGen.has("speechConfig"))
        assertEquals(0, fastGen.getJSONObject("thinkingConfig").getInt("thinkingBudget"))
        assertTrue(fast.getJSONObject("systemInstruction").toString().contains("FAST MODE"))

        val talk = GeminiLiveProtocol.buildSetupMessage("gemini-2.0-flash-live-001", AgentMode.TALK, "Kore")
            .getJSONObject("setup")
        val talkGen = talk.getJSONObject("generationConfig")
        assertFalse(talkGen.has("thinkingConfig"))
        assertEquals(
            "Kore",
            talkGen.getJSONObject("speechConfig").getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig").getString("voiceName")
        )
        assertTrue(talk.getJSONObject("systemInstruction").toString().contains("Hindi/Urdu"))

        val declarations = talk.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertEquals(9, declarations.length())
        val names = (0 until declarations.length()).map { declarations.getJSONObject(it).getString("name") }
        assertTrue("tap_element" in names)
        assertTrue("get_screen" in names)
        val vad = talk.getJSONObject("realtimeInputConfig").getJSONObject("automaticActivityDetection")
        assertEquals("START_SENSITIVITY_LOW", vad.getString("startOfSpeechSensitivity"))
        assertEquals(700, vad.getInt("silenceDurationMs"))
    }

    @Test fun parsesServerSetupToolCallAudioAndError() {
        assertEquals(
            listOf(ServerEvent.SetupComplete),
            GeminiLiveProtocol.parseServerMessage("""{"setupComplete":{}}""")
        )
        val toolMsg = """{"toolCall":{"functionCalls":[{"id":"c1","name":"tap","args":{"x":500,"y":250}}]}}"""
        val toolEvents = GeminiLiveProtocol.parseServerMessage(toolMsg)
        assertEquals(1, toolEvents.size)
        val calls = (toolEvents[0] as ServerEvent.ToolCalls).calls
        assertEquals("c1", calls[0].id)
        assertEquals("tap", calls[0].name)
        assertEquals(500, calls[0].args.getInt("x"))

        val mediaMsg = """{"serverContent":{"interrupted":true,"outputTranscription":{"text":"Theek hai"},"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AAAA"}}]}}}"""
        val mediaEvents = GeminiLiveProtocol.parseServerMessage(mediaMsg)
        assertTrue(mediaEvents.any { it is ServerEvent.Interrupted })
        assertTrue(mediaEvents.any { it is ServerEvent.OutputTranscript && it.text == "Theek hai" })
        assertTrue(mediaEvents.any { it is ServerEvent.AudioChunk && it.base64Pcm == "AAAA" })

        val err = GeminiLiveProtocol.parseServerMessage("""{"error":{"message":"Quota exceeded"}}""")
        assertEquals(listOf(ServerEvent.Error("Quota exceeded")), err)
    }

    @Test fun coordinateConversionClampsSafely() {
        assertEquals(0 to 0, GeminiLiveProtocol.normalizedToPixels(-20, -5, 1080, 2400))
        assertEquals(1079 to 2399, GeminiLiveProtocol.normalizedToPixels(1200, 1000, 1080, 2400))
        val down = GeminiLiveProtocol.scrollCoordinates("down")
        assertTrue(down[1] > down[3])
        val up = GeminiLiveProtocol.scrollCoordinates("up")
        assertTrue(up[1] < up[3])
    }

    @Test fun defaultModeIsFast() {
        assertEquals(AgentMode.FAST, AgentMode.fromStored(null))
        assertEquals(AgentMode.FAST, AgentMode.fromStored("UNKNOWN"))
        assertEquals(AgentMode.TALK, AgentMode.fromStored("TALK"))
    }
}
