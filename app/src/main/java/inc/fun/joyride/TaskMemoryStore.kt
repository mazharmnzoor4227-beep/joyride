package inc.`fun`.joyride

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent local session & task memory for Sky.
 * Remembers recent apps, chats, captured photos/files, slider values, and completed steps
 * across multi-step tasks and app restarts. Never stores API keys, passwords, or OTPs.
 */
class TaskMemoryStore(context: Context) {
    private val prefs = context.getSharedPreferences("sky_memory", Context.MODE_PRIVATE)

    @Synchronized
    fun recordAppSwitch(pkg: String, label: String = "") {
        val current = prefs.getString(KEY_CURRENT_APP, "").orEmpty()
        if (pkg.isBlank() || pkg == "restricted_or_locked") return
        val editor = prefs.edit()
        if (current.isNotBlank() && current != pkg) {
            editor.putString(KEY_PREV_APP, current)
        }
        editor.putString(KEY_CURRENT_APP, pkg)
        if (label.isNotBlank()) editor.putString(KEY_CURRENT_APP_LABEL, label)
        editor.apply()
    }

    @Synchronized
    fun recordGoal(goal: String) {
        if (goal.isBlank()) return
        prefs.edit().putString(KEY_GOAL, goal.take(240)).apply()
    }

    @Synchronized
    fun recordStep(step: String) {
        if (step.isBlank()) return
        val arr = runCatching { JSONArray(prefs.getString(KEY_STEPS, "[]")) }.getOrElse { JSONArray() }
        arr.put(step.take(140))
        val trimmed = JSONArray()
        val start = maxOf(0, arr.length() - 12)
        for (i in start until arr.length()) trimmed.put(arr.getString(i))
        prefs.edit().putString(KEY_STEPS, trimmed.toString()).apply()
    }

    @Synchronized
    fun recordChat(app: String, chatTitle: String) {
        if (chatTitle.isBlank()) return
        prefs.edit()
            .putString(KEY_LAST_CHAT_APP, app)
            .putString(KEY_LAST_CHAT_NAME, chatTitle.take(100))
            .apply()
    }

    @Synchronized
    fun recordSlider(controlName: String, valueHint: String) {
        if (controlName.isBlank() && valueHint.isBlank()) return
        prefs.edit().putString(KEY_LAST_SLIDER, "$controlName=$valueHint".take(100)).apply()
    }

    @Synchronized
    fun recordMedia(uri: String, displayName: String, relativePath: String, timestampMs: Long, source: String) {
        if (displayName.isBlank() && uri.isBlank()) return
        val arr = runCatching { JSONArray(prefs.getString(KEY_MEDIA, "[]")) }.getOrElse { JSONArray() }
        val filtered = JSONArray()
        val item = JSONObject()
            .put("uri", uri)
            .put("name", displayName)
            .put("folder", relativePath)
            .put("taken_at_ms", timestampMs)
            .put("source", source)
        filtered.put(item)
        for (i in 0 until arr.length()) {
            if (filtered.length() >= 6) break
            val prev = arr.optJSONObject(i) ?: continue
            if (prev.optString("uri") != uri) filtered.put(prev)
        }
        prefs.edit().putString(KEY_MEDIA, filtered.toString()).apply()
    }

    @Synchronized
    fun previousApp(): String? = prefs.getString(KEY_PREV_APP, null)?.takeIf { it.isNotBlank() }

    @Synchronized
    fun lastChat(): Pair<String, String>? {
        val name = prefs.getString(KEY_LAST_CHAT_NAME, null)?.takeIf { it.isNotBlank() } ?: return null
        val app = prefs.getString(KEY_LAST_CHAT_APP, "").orEmpty()
        return app to name
    }

    @Synchronized
    fun latestMedia(): JSONObject? {
        val arr = runCatching { JSONArray(prefs.getString(KEY_MEDIA, "[]")) }.getOrNull() ?: return null
        return arr.optJSONObject(0)
    }

    @Synchronized
    fun toContextJson(nowMs: Long = System.currentTimeMillis()): JSONObject {
        val out = JSONObject()
        prefs.getString(KEY_GOAL, null)?.takeIf { it.isNotBlank() }?.let { out.put("active_goal", it) }
        prefs.getString(KEY_CURRENT_APP, null)?.takeIf { it.isNotBlank() }?.let { out.put("current_app_pkg", it) }
        prefs.getString(KEY_CURRENT_APP_LABEL, null)?.takeIf { it.isNotBlank() }?.let { out.put("current_app_name", it) }
        prefs.getString(KEY_PREV_APP, null)?.takeIf { it.isNotBlank() }?.let { out.put("previous_app_pkg", it) }
        prefs.getString(KEY_LAST_CHAT_NAME, null)?.takeIf { it.isNotBlank() }?.let {
            out.put("last_chat", "$it (${prefs.getString(KEY_LAST_CHAT_APP, "")})")
        }
        prefs.getString(KEY_LAST_SLIDER, null)?.takeIf { it.isNotBlank() }?.let { out.put("last_slider", it) }

        val mediaArr = runCatching { JSONArray(prefs.getString(KEY_MEDIA, "[]")) }.getOrNull()
        if (mediaArr != null && mediaArr.length() > 0) {
            val annotated = JSONArray()
            for (i in 0 until minOf(3, mediaArr.length())) {
                val obj = mediaArr.optJSONObject(i) ?: continue
                val copy = JSONObject(obj.toString())
                val taken = obj.optLong("taken_at_ms", 0L)
                if (taken > 0L) {
                    copy.put("seconds_ago", ((nowMs - taken) / 1000L).coerceAtLeast(0L))
                }
                annotated.put(copy)
            }
            out.put("recent_media", annotated)
        }

        val steps = runCatching { JSONArray(prefs.getString(KEY_STEPS, "[]")) }.getOrNull()
        if (steps != null && steps.length() > 0) out.put("recent_steps", steps)
        return out
    }

    @Synchronized
    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val KEY_GOAL = "goal"
        private const val KEY_CURRENT_APP = "current_app"
        private const val KEY_CURRENT_APP_LABEL = "current_app_label"
        private const val KEY_PREV_APP = "prev_app"
        private const val KEY_LAST_CHAT_APP = "last_chat_app"
        private const val KEY_LAST_CHAT_NAME = "last_chat_name"
        private const val KEY_LAST_SLIDER = "last_slider"
        private const val KEY_MEDIA = "media"
        private const val KEY_STEPS = "steps"
    }
}
