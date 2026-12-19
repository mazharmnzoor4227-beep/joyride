package inc.`fun`.joyride.skydive

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import inc.`fun`.joyride.AgentMode
import inc.`fun`.joyride.GeminiKeyVerifier
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class GeminiLiveSession(
    private val context: Context,
    private val apiKey: String,
    private val model: String,
    private val mode: AgentMode,
    private val voiceName: String,
    private val permission: Intent,
    initialSize: Pair<Int, Int>,
    private val onConnected: () -> Unit,
    private val onTranscript: (String) -> Unit,
    private val onExecuteTool: (ToolCallRequest, (JSONObject, Long) -> Unit) -> Unit,
    private val onResized: () -> Unit,
    private val onEnded: (String?) -> Unit
) : AutoCloseable {

    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    @Volatile private var connected = false
    @Volatile private var executingTools = false
    @Volatile private var webSocket: WebSocket? = null

    private val wsExecutor = Executors.newSingleThreadExecutor { Thread(it, "Gemini-ToolWorker") }
    private val audioOutQueue = LinkedBlockingQueue<ByteArray>(256)
    private var audioOutThread: Thread? = null
    private var audioInThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var audioTrack: AudioTrack? = null

    private val screen = ScreenCapture(
        context = context,
        permission = permission,
        width = initialSize.first,
        height = initialSize.second,
        onStopped = { finish(null) },
        onResized = onResized,
        onPassiveFrame = { jpeg ->
            if (connected && !executingTools && !closed.get()) sendVideoFrame(jpeg)
        }
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    fun start() {
        val request = Request.Builder()
            .url(GeminiKeyVerifier.liveWebSocketUrl(apiKey))
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (closed.get()) {
                    ws.close(1000, "Closed")
                    return
                }
                val setupJson = GeminiLiveProtocol.buildSetupMessage(model, mode, voiceName)
                ws.send(setupJson.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleMessage(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleMessage(bytes.utf8())
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
                if (!closed.get()) {
                    val msg = reason.takeIf { it.isNotBlank() } ?: "Gemini connection closed ($code)"
                    finish(if (code == 1000) null else msg)
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (!closed.get()) {
                    val safeMsg = response?.message?.takeIf { it.isNotBlank() }
                        ?: t.message?.takeIf { it.isNotBlank() && !it.contains("key=") }
                        ?: "Gemini connection failed (${t.javaClass.simpleName})"
                    finish(safeMsg)
                }
            }
        })
    }

    fun resize(next: Pair<Int, Int>) {
        if (!closed.get()) screen.resize(next.first, next.second)
    }

    private fun handleMessage(text: String) {
        if (closed.get()) return
        val events = GeminiLiveProtocol.parseServerMessage(text)
        for (event in events) {
            when (event) {
                is ServerEvent.Error -> {
                    finish(event.message)
                    return
                }
                ServerEvent.SetupComplete -> {
                    if (!connected) {
                        connected = true
                        startMedia()
                        main.post { if (!closed.get()) onConnected() }
                    }
                }
                ServerEvent.Interrupted -> {
                    if (mode == AgentMode.TALK) flushPlayback()
                }
                is ServerEvent.AudioChunk -> {
                    if (mode == AgentMode.TALK) enqueuePlayback(event.base64Pcm)
                }
                is ServerEvent.OutputTranscript -> {
                    if (mode == AgentMode.TALK) {
                        main.post { if (!closed.get()) onTranscript(event.text) }
                    }
                }
                is ServerEvent.ToolCalls -> {
                    handleToolCalls(event.calls)
                }
                ServerEvent.TurnComplete -> Unit
            }
        }
    }

    private fun handleToolCalls(calls: List<ToolCallRequest>) {
        wsExecutor.execute {
            executingTools = true
            try {
                for (call in calls) {
                    if (closed.get()) return@execute
                    val latch = java.util.concurrent.CountDownLatch(1)
                    var resultJson = JSONObject().put("ok", false).put("error", "Session ended")
                    var settleMs = 80L
                    main.post {
                        if (closed.get()) {
                            latch.countDown()
                        } else {
                            onExecuteTool(call) { out, delayMs ->
                                resultJson = out
                                settleMs = delayMs
                                latch.countDown()
                            }
                        }
                    }
                    runCatching { latch.await(10, TimeUnit.SECONDS) }
                    if (closed.get()) return@execute

                    if (settleMs > 0L) {
                        runCatching { Thread.sleep(settleMs) }
                    }
                    if (closed.get()) return@execute

                    val freshFrame = screen.grabFrame(
                        afterMs = SystemClock.uptimeMillis() - 120L,
                        waitMs = 350L
                    )
                    if (freshFrame != null) {
                        sendVideoFrame(freshFrame)
                        resultJson.put("screenshot_updated", true)
                    }
                    val reply = GeminiLiveProtocol.buildToolResponseMessage(call.id, call.name, resultJson)
                    webSocket?.send(reply)
                }
            } finally {
                executingTools = false
            }
        }
    }

    private fun sendVideoFrame(jpeg: ByteArray) {
        if (closed.get()) return
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        webSocket?.send(GeminiLiveProtocol.buildVideoInputMessage(b64))
    }

    private fun sendAudioChunk(pcm: ByteArray, length: Int) {
        if (closed.get() || length <= 0) return
        val b64 = Base64.encodeToString(pcm, 0, length, Base64.NO_WRAP)
        webSocket?.send(GeminiLiveProtocol.buildAudioInputMessage(b64))
    }

    private fun startMedia() {
        screen.start()
        // Send an initial frame shortly after screen capture starts so Gemini sees the Home screen immediately.
        wsExecutor.execute {
            val initial = screen.grabFrame(afterMs = SystemClock.uptimeMillis(), waitMs = 1000L)
            if (initial != null && !closed.get()) sendVideoFrame(initial)
        }
        startAudioInput()
        if (mode == AgentMode.TALK) startAudioOutput()
    }

    @SuppressLint("MissingPermission")
    private fun startAudioInput() {
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        fun createRecorder(source: Int): AudioRecord? = runCatching {
            AudioRecord(
                source,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.getOrNull()

        val recorder = createRecorder(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            ?: createRecorder(MediaRecorder.AudioSource.MIC)
        if (recorder == null) {
            finish("Could not initialize microphone.")
            return
        }
        audioRecord = recorder
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
            }
        }
        runCatching { recorder.startRecording() }.onFailure {
            finish("Could not start microphone recording.")
            return
        }

        audioInThread = Thread({
            val chunk = ByteArray(2560) // 80ms @ 16kHz 16-bit mono
            val silence = ByteArray(2560)
            var lastVoiceMs = 0L
            while (!closed.get()) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read > 0 && connected && !closed.get()) {
                    val now = SystemClock.uptimeMillis()
                    val rms = pcmRms(chunk, read)
                    if (rms >= 160.0) {
                        lastVoiceMs = now
                        sendAudioChunk(chunk, read)
                    } else if (lastVoiceMs > 0L && now - lastVoiceMs <= 1200L) {
                        sendAudioChunk(silence, read)
                    }
                } else if (read < 0) {
                    Log.w("Joyride", "AudioRecord read error: $read")
                    break
                }
            }
        }, "Gemini-Mic").apply { start() }
    }

    private fun pcmRms(buf: ByteArray, length: Int): Double {
        var sumSq = 0.0
        val samples = length / 2
        if (samples <= 0) return 0.0
        var i = 0
        while (i + 1 < length) {
            val sample = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)).toDouble()
            sumSq += sample * sample
            i += 2
        }
        return kotlin.math.sqrt(sumSq / samples)
    }

    private fun startAudioOutput() {
        val sampleRate = 24_000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4800)

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return

        audioTrack = track
        runCatching { track.play() }

        audioOutThread = Thread({
            while (!closed.get()) {
                try {
                    val data = audioOutQueue.take()
                    if (closed.get() || data.isEmpty()) continue
                    track.write(data, 0, data.size)
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.w("Joyride", "AudioTrack write error: ${e.javaClass.simpleName}")
                }
            }
        }, "Gemini-Speaker").apply { start() }
    }

    private fun enqueuePlayback(base64Pcm: String) {
        if (closed.get() || mode != AgentMode.TALK) return
        val bytes = runCatching { Base64.decode(base64Pcm, Base64.DEFAULT) }.getOrNull() ?: return
        if (bytes.isNotEmpty() && !audioOutQueue.offer(bytes)) {
            audioOutQueue.poll()
            audioOutQueue.offer(bytes)
        }
    }

    private fun flushPlayback() {
        audioOutQueue.clear()
        audioTrack?.let { track ->
            runCatching {
                track.pause()
                track.flush()
                track.play()
            }
        }
    }

    private fun finish(reason: String?) {
        if (closed.get()) return
        main.post { onEnded(reason) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        connected = false
        runCatching { webSocket?.close(1000, "Session ended") }
        webSocket = null
        screen.close()

        audioInThread?.interrupt()
        audioOutThread?.interrupt()
        audioOutQueue.clear()
        runCatching { audioOutQueue.offer(ByteArray(0)) }

        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching {
            audioRecord?.stop()
            audioRecord?.release()
        }
        audioRecord = null
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
            audioTrack?.release()
        }
        audioTrack = null

        wsExecutor.shutdownNow()
        client.dispatcher.executorService.shutdown()
    }
}
