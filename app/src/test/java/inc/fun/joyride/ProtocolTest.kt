package inc.`fun`.joyride.skydive

import inc.`fun`.joyride.AgentMode
import inc.`fun`.joyride.CrashLogStore
import inc.`fun`.joyride.GeminiKeyVerifier
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test fun rotationPreservesCaptureBudgetAndEvenDimensions() {
        assertEquals(1080 to 2426, ScreenCapture.captureSize(1080, 2426))
        assertEquals(2426 to 1080, ScreenCapture.captureSize(2426, 1080))
        assertEquals(1080 to 1080, ScreenCapture.captureSize(1080, 1080))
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

    @Test fun setupPayloadUsesSkyNameAndAllTools() {
        val fast = GeminiLiveProtocol.buildSetupMessage(
            "gemini-2.5-flash-native-audio-preview-12-2025",
            AgentMode.FAST,
            "Aoede",
            wakeWordRequired = true
        ).getJSONObject("setup")
        assertEquals("models/gemini-2.5-flash-native-audio-preview-12-2025", fast.getString("model"))
        val fastGen = fast.getJSONObject("generationConfig")
        assertFalse(fastGen.has("speechConfig"))
        assertEquals(0, fastGen.getJSONObject("thinkingConfig").getInt("thinkingBudget"))
        val fastSys = fast.getJSONObject("systemInstruction").toString()
        assertTrue(fastSys.contains("You are Sky"))
        assertFalse(fastSys.contains("Open Sky"))
        assertTrue(fastSys.contains("WAKE WORD MODE IS ON"))
        assertTrue(fast.has("inputAudioTranscription"))
        assertTrue(fast.has("outputAudioTranscription"))

        val talk = GeminiLiveProtocol.buildSetupMessage("gemini-2.0-flash-live-001", AgentMode.TALK, "Kore")
            .getJSONObject("setup")
        val talkGen = talk.getJSONObject("generationConfig")
        assertFalse(talkGen.has("thinkingConfig"))
        assertEquals(
            "Kore",
            talkGen.getJSONObject("speechConfig").getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig").getString("voiceName")
        )
        val talkSys = talk.getJSONObject("systemInstruction").toString()
        assertTrue(talkSys.contains("Hindi/Urdu"))
        assertTrue(talkSys.contains("Sky"))

        val declarations = talk.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertEquals(17, declarations.length())
        val names = (0 until declarations.length()).map { declarations.getJSONObject(it).getString("name") }
        assertFalse("update_plan" in names)
        assertTrue(
            listOf(
                "get_screen", "open_app", "list_apps", "open_app_drawer",
                "tap_element", "zoom_region", "tap_zoomed", "drag_slider", "double_tap",
                "pinch", "request_confirmation", "report_status"
            ).all { it in names }
        )
        val vad = talk.getJSONObject("realtimeInputConfig").getJSONObject("automaticActivityDetection")
        assertEquals("START_SENSITIVITY_HIGH", vad.getString("startOfSpeechSensitivity"))
        assertEquals("END_SENSITIVITY_HIGH", vad.getString("endOfSpeechSensitivity"))
        assertEquals(250, vad.getInt("prefixPaddingMs"))
        assertEquals(350, vad.getInt("silenceDurationMs"))

        val pressKeyDecl = (0 until declarations.length())
            .map { declarations.getJSONObject(it) }
            .first { it.getString("name") == "press_key" }
        val keyEnum = pressKeyDecl.getJSONObject("parameters").getJSONObject("properties")
            .getJSONObject("key").getJSONArray("enum")
        val keys = (0 until keyEnum.length()).map { keyEnum.getString(it) }
        assertTrue(
            listOf("quick_settings", "screenshot", "play_pause", "media_next", "media_previous", "volume_up", "volume_down", "mute")
                .all { it in keys }
        )
    }

    @Test fun romanScriptGuardRejectsDevanagariAndUrdu() {
        assertFalse(GeminiLiveProtocol.containsNonRomanScript("main aa raha hoon! 10 min mein."))
        assertFalse(GeminiLiveProtocol.containsNonRomanScript("Assalam o alaikum, ghar aa jao."))
        assertTrue(GeminiLiveProtocol.containsNonRomanScript("मैं आ रहा हूँ"))
        assertTrue(GeminiLiveProtocol.containsNonRomanScript("میں آ رہا ہوں"))
    }

    @Test fun parsesServerEventsIncludingInputTranscript() {
        assertEquals(
            listOf(ServerEvent.SetupComplete),
            GeminiLiveProtocol.parseServerMessage("""{"setupComplete":{}}""")
        )
        val toolMsg = """{"toolCall":{"functionCalls":[{"id":"c1","name":"tap_element","args":{"query":"Send"}}]}}"""
        val toolEvents = GeminiLiveProtocol.parseServerMessage(toolMsg)
        val calls = (toolEvents[0] as ServerEvent.ToolCalls).calls
        assertEquals("tap_element", calls[0].name)
        assertEquals("Send", calls[0].args.getString("query"))

        val mediaMsg = """{"serverContent":{"interrupted":true,"inputTranscription":{"text":"Sky WhatsApp kholo"},"outputTranscription":{"text":"Theek hai"},"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AAAA"}}]}}}"""
        val mediaEvents = GeminiLiveProtocol.parseServerMessage(mediaMsg)
        assertTrue(mediaEvents.any { it is ServerEvent.Interrupted })
        assertTrue(mediaEvents.any { it is ServerEvent.InputTranscript && it.text == "Sky WhatsApp kholo" })
        assertTrue(mediaEvents.any { it is ServerEvent.OutputTranscript && it.text == "Theek hai" })
        assertTrue(mediaEvents.any { it is ServerEvent.AudioChunk && it.base64Pcm == "AAAA" })
    }

    @Test fun zoomMappingAndCoordinateClampingAreExact() {
        assertEquals(0 to 0, GeminiLiveProtocol.normalizedToPixels(-20, -5, 1080, 2400))
        assertEquals(1079 to 2399, GeminiLiveProtocol.normalizedToPixels(1200, 1000, 1080, 2400))
        val mapped = GeminiLiveProtocol.mapZoomedToScreen(500, 500, intArrayOf(200, 800, 400, 1000))
        assertEquals(300 to 900, mapped)
        val down = GeminiLiveProtocol.scrollCoordinates("down")
        assertTrue(down[1] > down[3])
    }

    @Test fun farFieldProcessorPreservesPreRollAndBoostsQuietSpeech() {
        val processor = FarFieldAudioProcessor(preRollFrames = 3, hangoverMs = 500L)
        fun pcmWithAmplitude(amp: Int): ByteArray {
            val buf = ByteArray(160) // 80 samples
            var i = 0
            while (i + 1 < buf.size) {
                val s = if ((i / 2) % 2 == 0) amp else -amp
                buf[i] = (s and 0xff).toByte()
                buf[i + 1] = ((s ushr 8) and 0xff).toByte()
                i += 2
            }
            return buf
        }

        // Ambient silence buffers go into pre-roll ring without sending.
        assertTrue(processor.process(pcmWithAmplitude(30), 160, 100L).isEmpty())
        assertTrue(processor.process(pcmWithAmplitude(35), 160, 180L).isEmpty())

        // Quiet distant speech (amp=400) flushes pre-roll + current chunk and amplifies toward target.
        val out = processor.process(pcmWithAmplitude(400), 160, 260L)
        assertEquals(3, out.size)
        val boostedRms = FarFieldAudioProcessor.computeRms(out.last(), 160)
        assertTrue("Expected boosted RMS > 400, got $boostedRms", boostedRms > 420.0)

        // After hangover expires, emits explicit digital zero silence frame to trigger end-of-speech.
        val silenceOut = processor.process(pcmWithAmplitude(0), 160, 900L)
        assertEquals(1, silenceOut.size)
        assertEquals(0.0, FarFieldAudioProcessor.computeRms(silenceOut[0], 160), 0.001)
    }

    @Test fun wakeWordMatcherHandlesHindiEnglishVariants() {
        assertTrue(WakeWordMatcher.containsWakeWord("Sky, WhatsApp kholo"))
        assertTrue(WakeWordMatcher.containsWakeWord("hey skye open capcut"))
        assertTrue(WakeWordMatcher.containsWakeWord("स्काई यूट्यूब खोलो"))
        assertFalse(WakeWordMatcher.containsWakeWord("chai bana do please"))
    }

    @Test fun crashLogScrubberRedactsApiKeys() {
        val raw = "Failed calling wss://host?key=AIzaSyDummySecretKey1234567890"
        val cleaned = CrashLogStore.scrub(raw)
        assertFalse(cleaned.contains("AIza"))
        assertTrue(cleaned.contains("[REDACTED]"))
    }

    @Test fun appResolverPicksExactAppOverShortOrPartialTraps() {
        val apps = listOf(
            InstalledApp("X", "com.twitter.android"),
            InstalledApp("Go", "com.example.go"),
            InstalledApp("WhatsApp Business", "com.whatsapp.w4b"),
            InstalledApp("WhatsApp", "com.whatsapp"),
            InstalledApp("YouTube Music", "com.google.android.apps.youtube.music"),
            InstalledApp("YouTube", "com.google.android.youtube"),
            InstalledApp("CapCut", "com.lemon.lvoverseas"),
            InstalledApp("AI Gallery", "com.gallery.os")
        )
        assertEquals("com.whatsapp", AppResolver.resolve("WhatsApp", apps).match?.packageName)
        assertEquals("com.whatsapp.w4b", AppResolver.resolve("WhatsApp Business", apps).match?.packageName)
        assertEquals("com.google.android.youtube", AppResolver.resolve("YouTube", apps).match?.packageName)
        assertEquals("com.lemon.lvoverseas", AppResolver.resolve("open cap cut app", apps).match?.packageName)
        assertEquals("com.gallery.os", AppResolver.resolve("gallery", apps).match?.packageName)
        val missing = AppResolver.resolve("SomeNonexistentToolXYZ", apps)
        assertTrue(missing.score < 480)
    }

    @Test fun somDeduplicatorDropsRedundantOverlappingWrapper() {
        val outer = ScreenAnnotator.MarkBox(0, 100, 200, 900, 320, interactive = false, hasLabel = false)
        val innerClickable = ScreenAnnotator.MarkBox(1, 104, 204, 896, 316, interactive = true, hasLabel = true)
        val otherButton = ScreenAnnotator.MarkBox(2, 100, 500, 900, 620, interactive = true, hasLabel = true)
        val deduped = ScreenAnnotator.deduplicate(listOf(outer, innerClickable, otherButton))
        assertEquals(listOf(1, 2), deduped.map { it.id })
    }

    @Test fun defaultModeIsFast() {
        assertEquals(AgentMode.FAST, AgentMode.fromStored(null))
        assertEquals(AgentMode.FAST, AgentMode.fromStored("UNKNOWN"))
        assertEquals(AgentMode.TALK, AgentMode.fromStored("TALK"))
    }
}
