package inc.`fun`.joyride

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local-only anonymized crash logger viewable in Settings.
 * Scrubs API keys or query secrets before saving. Never loses saved user settings.
 */
object CrashLogStore {
    private const val PREFS = "sky_crash_logs"
    private const val KEY_LOGS = "logs"
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { record(appContext, thread.name, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    internal fun scrub(raw: String): String =
        raw.replace(Regex("AIza[0-9A-Za-z_-]{10,}"), "[REDACTED_KEY]")
            .replace(Regex("key=[^&\\s]+"), "key=[REDACTED]")

    fun record(context: Context, threadName: String, error: Throwable) {
        val sw = StringWriter()
        error.printStackTrace(PrintWriter(sw))
        val trace = scrub(sw.toString()).lineSequence().take(14).joinToString("\n")
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_LOGS, "[]")) }.getOrElse { JSONArray() }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val entry = JSONObject()
            .put("time", fmt.format(Date()))
            .put("thread", threadName)
            .put("summary", "${error.javaClass.simpleName}: ${scrub(error.message.orEmpty())}")
            .put("trace", trace)
        val out = JSONArray().put(entry)
        for (i in 0 until minOf(4, arr.length())) out.put(arr.get(i))
        prefs.edit().putString(KEY_LOGS, out.toString()).commit()
    }

    fun readFormatted(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_LOGS, "[]")) }.getOrNull() ?: return ""
        if (arr.length() == 0) return ""
        return buildString {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                append("[").append(obj.optString("time")).append("] ")
                append(obj.optString("summary")).append("\n")
                append(obj.optString("trace")).append("\n\n")
            }
        }.trim()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
