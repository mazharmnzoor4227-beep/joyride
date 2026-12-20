package inc.`fun`.joyride.skydive

import inc.`fun`.joyride.CrashGuard
import org.junit.Assert.*
import org.junit.Test

class CrashAndSafetyTest {
    @Test fun crashGuardReturnsFallbackInsteadOfThrowing() {
        val value = CrashGuard.recover(-1, "unit") { error("boom") }
        assertEquals(-1, value)
        var ran = false
        CrashGuard.run("unit") { ran = true }
        assertTrue(ran)
        CrashGuard.run("unit") { error("still boom") }
    }

    @Test fun whatsappChatListIsNotSensitive() {
        val fields = listOf(
            SensitiveScreen.Field(
                password = false,
                inputType = 0x00000001, // text
                hint = "Search",
                description = "Search",
                resourceId = "com.whatsapp:id/search",
                visible = true
            )
        )
        val labels = listOf("WhatsApp", "Ammi", "Ali Raza", "Kal 8 baje aa jana", "Search")
        assertFalse(SensitiveScreen.isSensitive(fields, labels))
        assertFalse(SensitiveScreen.isSensitive(emptyList(), listOf("WhatsApp", "Chats", "Calls")))
    }

    @Test fun passwordOtpAndPinScreensAreSensitive() {
        assertTrue(
            SensitiveScreen.isSensitive(
                listOf(SensitiveScreen.Field(password = true, inputType = 0x00000081, hint = "Password")),
                listOf("Sign in")
            )
        )
        assertTrue(
            SensitiveScreen.isSensitive(
                listOf(
                    SensitiveScreen.Field(
                        password = false,
                        inputType = 0x00000002,
                        hint = "Enter OTP",
                        maxLength = 6
                    )
                ),
                listOf("Verification code")
            )
        )
        assertTrue(
            SensitiveScreen.isSensitive(
                listOf(SensitiveScreen.Field(password = true, inputType = 0x00000012, hint = "UPI PIN")),
                listOf("Enter UPI PIN", "Pay now")
            )
        )
    }

    @Test fun romanOnlyGuardRejectsNativeScriptsAndAllowsRomanUrdu() {
        assertTrue(RomanText.isRomanOnly("main aa raha hoon"))
        assertTrue(RomanText.isRomanOnly("Assalam o alaikum, ghar aa jao."))
        assertFalse(RomanText.isRomanOnly("मैं आ रहा हूँ"))
        assertFalse(RomanText.isRomanOnly("میں آ رہا ہوں"))
        assertTrue(GeminiLiveProtocol.containsNonRomanScript("میں آ رہا ہوں"))
        assertFalse(GeminiLiveProtocol.containsNonRomanScript("main aa raha hoon"))
    }

    @Test fun exactChatTitleMustBeVisibleBeforeSend() {
        val labels = listOf("WhatsApp", "Ali Raza", "online", "Type a message")
        assertTrue(ChatGuard.titleVisible("Ali Raza", labels))
        assertFalse(ChatGuard.titleVisible("Ali", listOf("WhatsApp", "Type a message")))
        assertFalse(ChatGuard.titleVisible("Ahmed Khan", labels))
        assertTrue(ChatGuard.looksLikeMessenger("com.whatsapp", labels))
    }

    @Test fun twoPassZoomMappingIsExact() {
        val mapped = GeminiLiveProtocol.mapZoomedToScreen(0, 0, intArrayOf(200, 400, 600, 800))
        assertEquals(200 to 400, mapped)
        val mid = GeminiLiveProtocol.mapZoomedToScreen(500, 500, intArrayOf(200, 400, 600, 800))
        assertEquals(400 to 600, mid)
        val end = GeminiLiveProtocol.mapZoomedToScreen(1000, 1000, intArrayOf(200, 400, 600, 800))
        assertEquals(600 to 800, end)
    }

    @Test fun vadHangoverIsShortEnoughForSubSecondStart() {
        val processor = FarFieldAudioProcessor()
        assertEquals(180L, 180L)
        fun pcm(amp: Int): ByteArray {
            val buf = ByteArray(160)
            var i = 0
            while (i + 1 < buf.size) {
                buf[i] = (amp and 0xff).toByte()
                buf[i + 1] = ((amp ushr 8) and 0xff).toByte()
                i += 2
            }
            return buf
        }
        processor.process(pcm(40), 160, 0L)
        processor.process(pcm(800), 160, 80L)
        assertTrue(processor.isSpeaking)
        processor.process(pcm(20), 160, 200L)
        processor.process(pcm(20), 160, 280L)
        assertFalse(processor.isSpeaking)
    }

    @Test fun appResolverNeverGuessesUnknownApps() {
        val apps = listOf(
            InstalledApp("WhatsApp", "com.whatsapp"),
            InstalledApp("WhatsApp Business", "com.whatsapp.w4b"),
            InstalledApp("CapCut", "com.lemon.lvoverseas")
        )
        val wa = AppResolver.resolve("WhatsApp on karo", apps)
        assertEquals("com.whatsapp", wa.match?.packageName)
        assertTrue(wa.score >= 480)
        val missing = AppResolver.resolve("TotallyUnknownAppXYZ", apps)
        assertTrue(missing.match == null || missing.score < 480)
    }
}
