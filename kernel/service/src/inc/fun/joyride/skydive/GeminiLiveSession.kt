package inc.`fun`.joyride.skydive

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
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
import org.json.JSONArray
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
    private val wakeWordRequired: Boolean,
    private val permission: Intent,
    initialSize: Pair<Int, Int>,
    private val onConnected: () -> Unit,
    private val onReconnecting: () -> Unit,
    private val onInputTranscript: (String) -> Unit,
    private val onOutputTranscript: (String) -> Unit,
    private val onTurnComplete: () -> Unit,
    private val onExecuteTool: (ToolCallRequest, (JSONObject, Long) -> Unit) -> Unit,
    private val onResized: () -> Unit,
    private val onEnded: (String?) -> Unit
) : AutoCloseable {

    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    @Volatile private var hasConnectedOnce = false
    @Volatile private var connected = false
    @Volatile private var mediaStarted = false
    @Volatile private var executingTools = false
    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var reconnectAttempts = 0
    @Volatile private var lastSpeechEndMs = 0L

    private val wsExecutor = Executors.newSingleThreadExecutor { Thread(it, "Sky-ToolWorker") }
    private val audioOutQueue = LinkedBlockingQueue<ByteArray>(256)
    private val audioProcessor = FarFieldAudioProcessor()
    private var audioOutThread: Thread? = null
    private var audioInThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var autoGainControl: AutomaticGainControl? = null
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
        openWebSocket()
    }

    private fun openWebSocket() {
        if (closed.get()) return
        val request = Request.Builder()
            .url(GeminiKeyVerifier.liveWebSocketUrl(apiKey))
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (closed.get()) {
                    ws.close(1000, "Closed")
                    return
                }
                val setupJson = GeminiLiveProtocol.buildSetupMessage(model, mode, voiceName, wakeWordRequired)
                ws.send(setupJson.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleMessage(ws, text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleMessage(ws, bytes.utf8())
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
                if (ws !== webSocket || closed.get()) return
                if (code == 1000) {
                    finish(null)
                } else {
                    val msg = reason.takeIf { it.isNotBlank() } ?: "Gemini connection closed ($code)"
                    tryReconnectOrFail(msg)
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== webSocket || closed.get()) return
                val safeMsg = response?.message?.takeIf { it.isNotBlank() }
                    ?: t.message?.takeIf { it.isNotBlank() && !it.contains("key=") }
                    ?: "Gemini connection failed (${t.javaClass.simpleName})"
                tryReconnectOrFail(safeMsg)
            }
        })
    }

    private fun tryReconnectOrFail(reason: String) {
        if (closed.get()) return
        connected = false
        if (!hasConnectedOnce || reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            finish(reason)
            return
        }
        val attempt = ++reconnectAttempts
        val delayMs = 800L shl (attempt - 1)
        main.post { if (!closed.get()) onReconnecting() }
        main.postDelayed({
            if (!closed.get()) {
                audioProcessor.reset()
                openWebSocket()
            }
        }, delayMs)
    }

    fun resize(next: Pair<Int, Int>) {
        if (!closed.get()) screen.resize(next.first, next.second)
    }

    fun updateScreenSnapshot(snapshot: SkydiveWindows.ScreenSnapshot?) {
        if (!closed.get()) screen.updateSnapshot(snapshot)
    }

    private fun handleMessage(ws: WebSocket, text: String) {
        if (closed.get() || ws !== webSocket) return
        try {
            handleMessageUnsafe(ws, text)
        } catch (t: Throwable) {
            Log.w("OpenSky", "Gemini message recovered: ${t.javaClass.simpleName}")
        }
    }

    private fun handleMessageUnsafe(ws: WebSocket, text: String) {
        val events = GeminiLiveProtocol.parseServerMessage(text)
        for (event in events) {
            when (event) {
                is ServerEvent.Error -> {
                    finish(event.message)
                    return
                }
                ServerEvent.SetupComplete -> {
                    reconnectAttempts = 0
                    connected = true
                    hasConnectedOnce = true
                    if (!mediaStarted) {
                        mediaStarted = true
                        startMedia()
                    } else {
                        wsExecutor.execute {
                            val latest = screen.grabFrame(afterMs = 0L, waitMs = 400L)
                            if (latest != null && !closed.get()) sendVideoFrame(latest)
                        }
                    }
                    main.post { if (!closed.get()) onConnected() }
                }
                ServerEvent.Interrupted -> {
                    if (mode == AgentMode.TALK) flushPlayback()
                }
                is ServerEvent.AudioChunk -> {
                    if (mode == AgentMode.TALK) enqueuePlayback(event.base64Pcm)
                }
                is ServerEvent.InputTranscript -> {
                    main.post { if (!closed.get()) onInputTranscript(event.text) }
                }
                is ServerEvent.OutputTranscript -> {
                    if (mode == AgentMode.TALK) {
                        main.post { if (!closed.get()) onOutputTranscript(event.text) }
                    }
                }
                is ServerEvent.ToolCalls -> {
                    if (lastSpeechEndMs > 0L) {
                        val delta = SystemClock.uptimeMillis() - lastSpeechEndMs
                        Log.i("OpenSky", "Latency speechEnd->firstToolCall=${delta}ms")
                        lastSpeechEndMs = 0L
                    }
                    handleToolCalls(event.calls)
                }
                ServerEvent.TurnComplete -> {
                    main.post { if (!closed.get()) onTurnComplete() }
                }
            }
        }
    }

    private fun handleToolCalls(calls: List<ToolCallRequest>) {
        wsExecutor.execute {
            executingTools = true
            try {
                for (call in calls) {
                    if (closed.get()) return@execute

                    if (call.name == "zoom_region") {
                        val x1 = call.args.optInt("x1", 0).coerceIn(0, 990)
                        val y1 = call.args.optInt("y1", 0).coerceIn(0, 990)
                        val x2 = call.args.optInt("x2", 1000).coerceIn(x1 + 10, 1000)
                        val y2 = call.args.optInt("y2", 1000).coerceIn(y1 + 10, 1000)
                        val crop = screen.grabZoomCrop(x1, y1, x2, y2)
                        val latch = java.util.concurrent.CountDownLatch(1)
                        var metaJson = JSONObject().put("ok", crop != null)
                        main.post {
                            if (closed.get()) latch.countDown()
                            else onExecuteTool(call) { out, _ ->
                                metaJson = out
                                latch.countDown()
                            }
                        }
                        runCatching { latch.await(4, TimeUnit.SECONDS) }
                        if (crop != null && !closed.get()) {
                            sendVideoFrame(crop)
                            metaJson.put("ok", true)
                                .put("zoomed_box", JSONArray().put(x1).put(y1).put(x2).put(y2))
                                .put("note", "Zoomed crop sent. Use tap_zoomed(zx, zy) in 0..1000 of this cropped image.")
                        } else {
                            metaJson.put("ok", false).put("error", "Could not capture zoomed region")
                        }
                        webSocket?.send(GeminiLiveProtocol.buildToolResponseMessage(call.id, call.name, metaJson))
                        continue
                    }

                    val actionStartedAtMs = SystemClock.uptimeMillis()
                    val latch = java.util.concurrent.CountDownLatch(1)
                    var resultJson = JSONObject().put("ok", false).put("error", "Session ended")
                    var extraWaitMs = 0L
                    main.post {
                        if (closed.get()) {
                            latch.countDown()
                        } else {
                            onExecuteTool(call) { out, delayMs ->
                                resultJson = out
                                extraWaitMs = delayMs
                                latch.countDown()
                            }
                        }
                    }
                    // Allow extra wait when user confirmation overlay is open.
                    val waitSec = if (call.name == "request_confirmation") 45L else 12L
                    runCatching { latch.await(waitSec, TimeUnit.SECONDS) }
                    if (closed.get()) return@execute

                    if (extraWaitMs > 0L) {
                        runCatching { Thread.sleep(extraWaitMs) }
                    }
                    if (closed.get()) return@execute

                    val mutating = call.name != "get_screen" && call.name != "list_apps"
                    val freshFrame = screen.grabFrame(
                        afterMs = if (mutating) actionStartedAtMs + 40L else 0L,
                        waitMs = if (mutating) 70L else 0L
                    )
                    SkyTiming.markStep(call.name, actionStartedAtMs)
                    if (freshFrame != null) {
                        sendVideoFrame(freshFrame)
                        resultJson.put("screenshot_updated", true)
                    }
                    val reply = GeminiLiveProtocol.buildToolResponseMessage(call.id, call.name, resultJson)
                    webSocket?.send(reply)
                }
            } catch (t: Throwable) {
                Log.w("OpenSky", "Tool worker recovered: ${t.javaClass.simpleName}")
            } finally {
                executingTools = false
            }
        }
    }

    private fun sendVideoFrame(jpeg: ByteArray) {
        if (closed.get() || !connected) return
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        webSocket?.send(GeminiLiveProtocol.buildVideoInputMessage(b64))
    }

    private fun sendAudioChunk(pcm: ByteArray) {
        if (closed.get() || !connected || pcm.isEmpty()) return
        val b64 = Base64.encodeToString(pcm, Base64.NO_WRAP)
        webSocket?.send(GeminiLiveProtocol.buildAudioInputMessage(b64))
    }

    private fun startMedia() {
        screen.start()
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

        // Fast Mode has no speaker output, so VOICE_RECOGNITION maximizes far-field pickup.
        // Talk Mode uses VOICE_COMMUNICATION so hardware AEC suppresses speaker echo.
        val preferredSource = if (mode == AgentMode.FAST) {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        } else {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        }
        val recorder = createRecorder(preferredSource)
            ?: createRecorder(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            ?: createRecorder(MediaRecorder.AudioSource.MIC)

        if (recorder == null) {
            finish("Could not initialize microphone.")
            return
        }
        audioRecord = recorder
        val isDebug = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        runCatching {
            if (mode == AgentMode.TALK && AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
            }
            if (AutomaticGainControl.isAvailable()) {
                autoGainControl = AutomaticGainControl.create(recorder.audioSessionId)?.apply { enabled = true }
            }
            if (isDebug) {
                Log.d(
                    "OpenSky",
                    "Audio FX active: AEC=${echoCanceler?.enabled == true}, NS=${noiseSuppressor?.enabled == true}, AGC=${autoGainControl?.enabled == true}"
                )
            }
        }
        runCatching { recorder.startRecording() }.onFailure {
            finish("Could not start microphone recording.")
            return
        }

        audioInThread = Thread({
            val chunk = ByteArray(2560) // 80ms @ 16kHz 16-bit mono
            var wasSpeaking = false
            while (!closed.get()) {
                try {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read > 0 && connected && !closed.get()) {
                        val now = SystemClock.uptimeMillis()
                        val outFrames = audioProcessor.process(chunk, read, now)
                        val nowSpeaking = audioProcessor.isSpeaking
                        if (wasSpeaking && !nowSpeaking) {
                            lastSpeechEndMs = now
                            SkyTiming.markSpeechEnd(now)
                        }
                        wasSpeaking = nowSpeaking
                        for (frame in outFrames) {
                            if (!closed.get() && connected) sendAudioChunk(frame)
                        }
                    } else if (read < 0) {
                        Log.w("OpenSky", "AudioRecord read error: $read")
                        break
                    }
                } catch (t: Throwable) {
                    Log.w("OpenSky", "Mic loop recovered: ${t.javaClass.simpleName}")
                }
            }
        }, "Sky-Mic").apply { start() }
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
                    Log.w("OpenSky", "AudioTrack write error: ${e.javaClass.simpleName}")
                }
            }
        }, "Sky-Speaker").apply { start() }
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
        runCatching { autoGainControl?.release() }
        autoGainControl = null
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

    companion object {
        private const val MAX_RECONNECT_ATTEMPTS = 8
    }
}
