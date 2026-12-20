package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.Key
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

enum class AgentMode {
    FAST,
    TALK;

    companion object {
        fun fromStored(value: String?): AgentMode =
            entries.firstOrNull { it.name == value } ?: FAST
    }
}

/**
 * Stores the user's Gemini API key encrypted with AndroidKeyStore (on-device only)
 * along with verified live model metadata, mode (Fast/Talk), and voice preference.
 */
class GeminiConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("gemini_config", Context.MODE_PRIVATE)
    private val keyAlias = "joyride.gemini.key"

    val hasVerifiedKey: Boolean
        get() {
            val key = readApiKey() ?: return false
            val model = verifiedModel ?: return false
            val fingerprint = prefs.getString(KEY_FINGERPRINT, null) ?: return false
            return key.isNotBlank() && model.isNotBlank() && fingerprint == sha256Prefix(key)
        }

    val verifiedModel: String?
        get() = prefs.getString(KEY_MODEL, null)?.takeIf { it.isNotBlank() }

    var mode: AgentMode
        get() = AgentMode.fromStored(prefs.getString(KEY_MODE, null))
        set(value) { prefs.edit().putString(KEY_MODE, value.name).apply() }

    var voiceName: String
        get() = prefs.getString(KEY_VOICE, DEFAULT_VOICE)?.takeIf { it in VOICES } ?: DEFAULT_VOICE
        set(value) {
            val chosen = if (value in VOICES) value else DEFAULT_VOICE
            prefs.edit().putString(KEY_VOICE, chosen).apply()
        }

    var wakeWordRequired: Boolean
        get() = prefs.getBoolean(KEY_WAKE_WORD, false)
        set(value) { prefs.edit().putBoolean(KEY_WAKE_WORD, value).apply() }

    fun maskedKeyHint(): String {
        val key = readApiKey() ?: return ""
        return if (key.length <= 8) "••••••••" else "${key.take(4)}••••${key.takeLast(4)}"
    }

    fun readApiKey(): String? {
        val encoded = prefs.getString(KEY_CIPHER, null) ?: return null
        return runCatching {
            val raw = Base64.decode(encoded, Base64.NO_WRAP)
            if (raw.size <= 12) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, raw.copyOf(12)))
            String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    fun saveVerifiedKey(apiKey: String, liveModel: String) {
        val trimmed = apiKey.trim()
        require(trimmed.isNotEmpty() && liveModel.isNotBlank())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.iv + cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
        val encoded = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        check(
            prefs.edit()
                .putString(KEY_CIPHER, encoded)
                .putString(KEY_MODEL, liveModel)
                .putString(KEY_FINGERPRINT, sha256Prefix(trimmed))
                .commit()
        )
    }

    fun clearKey() {
        prefs.edit()
            .remove(KEY_CIPHER)
            .remove(KEY_MODEL)
            .remove(KEY_FINGERPRINT)
            .apply()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(keyAlias)
        }
    }

    private fun getOrCreateKey(): Key {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(keyAlias, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    companion object {
        private const val KEY_CIPHER = "api_key_enc"
        private const val KEY_MODEL = "live_model"
        private const val KEY_FINGERPRINT = "api_key_fp"
        private const val KEY_MODE = "agent_mode"
        private const val KEY_VOICE = "talk_voice"
        private const val KEY_WAKE_WORD = "wake_word_required"
        const val DEFAULT_VOICE = "Aoede"
        val VOICES = listOf("Aoede", "Kore", "Puck", "Charon", "Fenrir", "Zephyr")

        internal fun sha256Prefix(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}
