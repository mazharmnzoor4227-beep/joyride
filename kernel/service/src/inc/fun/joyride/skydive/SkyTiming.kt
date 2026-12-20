package inc.`fun`.joyride.skydive

import android.os.SystemClock
import android.util.Log

/** Honest session timings: speech-end → first action, per-step, and simple-command totals. */
internal object SkyTiming {
    private const val TAG = "OpenSky"

    @Volatile var speechEndedAtMs: Long = 0L
        private set
    @Volatile var firstActionAtMs: Long = 0L
        private set
    @Volatile var commandStartedAtMs: Long = 0L
        private set
    @Volatile var lastSpeechToActionMs: Long = -1L
        private set

    fun reset() {
        speechEndedAtMs = 0L
        firstActionAtMs = 0L
        commandStartedAtMs = 0L
        lastSpeechToActionMs = -1L
    }

    fun markSpeechEnd(nowMs: Long = SystemClock.uptimeMillis()) {
        speechEndedAtMs = nowMs
        firstActionAtMs = 0L
        commandStartedAtMs = nowMs
    }

    fun markFirstAction(tool: String, nowMs: Long = SystemClock.uptimeMillis()) {
        if (speechEndedAtMs <= 0L || firstActionAtMs > 0L) return
        firstActionAtMs = nowMs
        lastSpeechToActionMs = nowMs - speechEndedAtMs
        Log.i(TAG, "Timing speechEnd->firstAction=${lastSpeechToActionMs}ms tool=$tool")
    }

    fun markStep(tool: String, startedAtMs: Long, nowMs: Long = SystemClock.uptimeMillis()) {
        val stepMs = (nowMs - startedAtMs).coerceAtLeast(0L)
        val total = if (commandStartedAtMs > 0L) nowMs - commandStartedAtMs else -1L
        Log.i(TAG, "Timing step=$tool stepMs=$stepMs commandMs=$total")
    }

    fun snapshot(): Map<String, Long> = mapOf(
        "speech_to_first_action_ms" to lastSpeechToActionMs,
        "command_elapsed_ms" to if (commandStartedAtMs > 0L) SystemClock.uptimeMillis() - commandStartedAtMs else -1L
    )
}
