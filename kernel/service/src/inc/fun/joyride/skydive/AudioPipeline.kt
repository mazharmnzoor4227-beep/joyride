package inc.`fun`.joyride.skydive

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin far-field PCM16 audio processor:
 * - Adaptive ambient noise floor tracking
 * - 400 ms pre-roll ring buffer (5 x 80 ms frames) so the first word is never clipped
 * - 180 ms hangover so end-of-speech is detected quickly without clipping words
 * - Smooth software AGC + soft limiter (raises distant quiet speech without clipping near speech)
 */
internal class FarFieldAudioProcessor(
    private val preRollFrames: Int = 5,
    private val hangoverMs: Long = 180L
) {
    private val ring = ArrayDeque<ByteArray>(preRollFrames + 1)
    private var noiseFloor = 90.0
    private var smoothedGain = 1.0
    private var lastVoiceMs = -10_000L
    private var speaking = false
    private var trailingSilenceFrames = 0

    val isSpeaking: Boolean get() = speaking

    fun reset() {
        ring.clear()
        noiseFloor = 90.0
        smoothedGain = 1.0
        lastVoiceMs = -10_000L
        speaking = false
        trailingSilenceFrames = 0
    }

    /**
     * Processes one 16-bit little-endian PCM chunk.
     * Flushes 400 ms pre-roll when speech starts, and emits explicit digital silence
     * right after the short hangover so Gemini's end-of-speech VAD triggers immediately (< 1s).
     */
    fun process(pcm: ByteArray, length: Int, nowMs: Long): List<ByteArray> {
        if (length <= 1) return emptyList()
        val rawRms = computeRms(pcm, length)

        if (!speaking || rawRms < noiseFloor * 1.4) {
            val alpha = if (rawRms < noiseFloor) 0.15 else 0.02
            noiseFloor = (noiseFloor * (1.0 - alpha) + rawRms * alpha).coerceIn(45.0, 260.0)
        }

        val triggerRms = maxOf(105.0, noiseFloor * 1.85)
        val normalized = normalizeGain(pcm, length, rawRms)

        if (rawRms >= triggerRms) {
            val wasSpeaking = speaking
            speaking = true
            lastVoiceMs = nowMs
            trailingSilenceFrames = 0
            if (!wasSpeaking && ring.isNotEmpty()) {
                val flushed = ArrayList<ByteArray>(ring.size + 1)
                while (ring.isNotEmpty()) flushed.add(ring.removeFirst())
                flushed.add(normalized)
                return flushed
            }
            ring.clear()
            return listOf(normalized)
        }

        if (speaking && nowMs - lastVoiceMs <= hangoverMs) {
            return listOf(normalized)
        }

        if (speaking) {
            speaking = false
            trailingSilenceFrames = 5 // 400 ms of clean digital 0x00 to trigger server VAD immediately
        }

        if (trailingSilenceFrames > 0) {
            trailingSilenceFrames--
            return listOf(ByteArray(length))
        }

        if (ring.size >= preRollFrames) ring.removeFirst()
        ring.addLast(normalized)
        return emptyList()
    }

    private fun normalizeGain(pcm: ByteArray, length: Int, rawRms: Double): ByteArray {
        val targetRms = 2200.0
        val desiredGain = if (rawRms > 45.0) (targetRms / rawRms).coerceIn(1.0, 4.5) else 1.0
        val alpha = if (desiredGain < smoothedGain) 0.25 else 0.06
        smoothedGain = smoothedGain * (1.0 - alpha) + desiredGain * alpha

        if (smoothedGain <= 1.05) {
            return pcm.copyOf(length)
        }

        val out = ByteArray(length)
        var i = 0
        while (i + 1 < length) {
            val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)).toShort().toDouble()
            var scaled = sample * smoothedGain
            // Soft-knee limiter above 26,000 to prevent harsh digital clipping on close speech.
            val absVal = abs(scaled)
            if (absVal > 26_000.0) {
                val sign = if (scaled >= 0.0) 1.0 else -1.0
                val excess = absVal - 26_000.0
                scaled = sign * (26_000.0 + (excess / (1.0 + excess / 6_700.0)))
            }
            val clamped = scaled.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i] = (clamped and 0xff).toByte()
            out[i + 1] = ((clamped ushr 8) and 0xff).toByte()
            i += 2
        }
        return out
    }

    companion object {
        fun computeRms(buf: ByteArray, length: Int): Double {
            val samples = length / 2
            if (samples <= 0) return 0.0
            var sumSq = 0.0
            var i = 0
            while (i + 1 < length) {
                val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)).toShort().toDouble()
                sumSq += s * s
                i += 2
            }
            return sqrt(sumSq / samples)
        }
    }
}

internal object WakeWordMatcher {
    private val variants = setOf("sky", "skye", "skai", "ski", "स्काई", "سکائی", "اسکائی")

    fun containsWakeWord(transcript: String): Boolean {
        if (transcript.isBlank()) return false
        val tokens = transcript.lowercase()
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        return tokens.any { it in variants }
    }
}
