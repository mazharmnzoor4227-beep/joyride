package inc.`fun`.joyride

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

sealed class VerificationResult {
    data class Success(val model: String) : VerificationResult()
    data class Failure(val reason: String) : VerificationResult()
}

object GeminiKeyVerifier {
    private const val MODELS_URL = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100"
    private const val WS_BASE =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    private val preferredPrefixes = listOf(
        "gemini-2.5-flash-native-audio-preview-12-2025",
        "gemini-2.5-flash-native-audio-latest",
        "gemini-2.5-flash-native-audio",
        "gemini-live-2.5-flash",
        "gemini-2.0-flash-live",
        "gemini-2.0-flash-exp"
    )

    internal fun liveWebSocketUrl(apiKey: String): String =
        "$WS_BASE?key=${URLEncoder.encode(apiKey.trim(), "UTF-8")}"

    internal fun selectLiveModels(modelsJson: JSONObject): List<String> {
        val array = modelsJson.optJSONArray("models") ?: return emptyList()
        val supported = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
            var hasBidi = false
            for (j in 0 until methods.length()) {
                if (methods.optString(j) == "bidiGenerateContent") {
                    hasBidi = true
                    break
                }
            }
            if (!hasBidi) continue
            val rawName = obj.optString("name").trim()
            if (rawName.isNotEmpty()) {
                supported.add(rawName.removePrefix("models/"))
            }
        }
        return supported.sortedWith(
            compareBy<String> { name ->
                val idx = preferredPrefixes.indexOfFirst { prefix -> name.startsWith(prefix) }
                if (idx >= 0) idx else preferredPrefixes.size
            }.thenByDescending { it.contains("native-audio") }
                .thenBy { it }
        )
    }

    internal fun extractApiError(body: String?, httpCode: Int): String {
        if (!body.isNullOrBlank()) {
            val parsed = runCatching {
                JSONObject(body).optJSONObject("error")?.optString("message")
            }.getOrNull()
            if (!parsed.isNullOrBlank()) return "$parsed (HTTP $httpCode)"
        }
        return when (httpCode) {
            400 -> "Invalid Gemini API key format (HTTP 400)."
            401, 403 -> "Gemini API key was rejected or lacks permission (HTTP $httpCode)."
            429 -> "Gemini API quota exceeded (HTTP 429)."
            else -> "Gemini API returned HTTP $httpCode."
        }
    }

    suspend fun verify(rawKey: String): VerificationResult = withContext(Dispatchers.IO) {
        val key = rawKey.trim()
        if (key.isEmpty()) return@withContext VerificationResult.Failure("Paste a Gemini API key first.")
        if (key.any { it.isWhitespace() || it.isISOControl() }) {
            return@withContext VerificationResult.Failure("API key contains spaces or invalid characters.")
        }

        val modelsRequest = Request.Builder()
            .url(MODELS_URL)
            .header("x-goog-api-key", key)
            .get()
            .build()

        val candidates: List<String> = try {
            client.newCall(modelsRequest).execute().use { response ->
                val body = response.body?.string()
                if (!response.isSuccessful) {
                    return@withContext VerificationResult.Failure(extractApiError(body, response.code))
                }
                val json = JSONObject(body ?: "{}")
                selectLiveModels(json)
            }
        } catch (e: IOException) {
            return@withContext VerificationResult.Failure(
                "Could not reach Google Gemini (${e.javaClass.simpleName}). Check your internet connection."
            )
        } catch (e: Exception) {
            return@withContext VerificationResult.Failure("Could not parse Gemini models response.")
        }

        if (candidates.isEmpty()) {
            return@withContext VerificationResult.Failure(
                "This API key has no Gemini Live API (bidiGenerateContent) models enabled."
            )
        }

        var lastError = "Could not complete Gemini Live handshake."
        for (model in candidates.take(3)) {
            when (val wsCheck = testLiveHandshake(key, model)) {
                is VerificationResult.Success -> return@withContext wsCheck
                is VerificationResult.Failure -> lastError = wsCheck.reason
            }
        }
        VerificationResult.Failure(lastError)
    }

    private suspend fun testLiveHandshake(apiKey: String, model: String): VerificationResult {
        val result = CompletableDeferred<VerificationResult>()
        val request = Request.Builder().url(liveWebSocketUrl(apiKey)).build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setup = JSONObject().put(
                    "setup",
                    JSONObject()
                        .put("model", "models/$model")
                        .put(
                            "generationConfig",
                            JSONObject().put("responseModalities", org.json.JSONArray().put("AUDIO"))
                        )
                )
                webSocket.send(setup.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerText(webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleServerText(webSocket, bytes.utf8())
            }

            private fun handleServerText(webSocket: WebSocket, text: String) {
                val obj = runCatching { JSONObject(text) }.getOrNull()
                if (obj?.has("setupComplete") == true) {
                    result.complete(VerificationResult.Success(model))
                    webSocket.close(1000, "Verified")
                } else if (obj?.has("error") == true) {
                    val msg = obj.optJSONObject("error")?.optString("message")
                        ?.takeIf { it.isNotBlank() } ?: "Gemini Live rejected setup."
                    result.complete(VerificationResult.Failure(msg))
                    webSocket.close(1000, "Error")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!result.isCompleted) {
                    val msg = reason.takeIf { it.isNotBlank() } ?: "Live session closed ($code)."
                    result.complete(VerificationResult.Failure(msg))
                }
                webSocket.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!result.isCompleted) {
                    val msg = response?.message?.takeIf { it.isNotBlank() }
                        ?: t.message?.takeIf { it.isNotBlank() && !it.contains("key=") }
                        ?: "Live API connection failed (${t.javaClass.simpleName})."
                    result.complete(VerificationResult.Failure(msg))
                }
            }
        })

        return try {
            withTimeout(8_000L) { result.await() }
        } catch (_: Exception) {
            ws.cancel()
            VerificationResult.Failure("Gemini Live handshake timed out.")
        }
    }
}
