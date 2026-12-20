package inc.`fun`.joyride

import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Process-wide recovery so a single node-tree, screenshot, overlay, network, or
 * parser failure cannot take down Open Sky with the system "has stopped" dialog.
 */
object CrashGuard {
    private const val TAG = "OpenSky"
    @Volatile private var installed = false

    fun <T> recover(fallback: T, label: String = "operation", block: () -> T): T {
        return try {
            block()
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "Recovered from $label: ${t.javaClass.simpleName}") }
            fallback
        }
    }

    fun run(label: String = "operation", block: () -> Unit) {
        recover(Unit, label, block)
    }

    fun install(appContext: android.content.Context) {
        if (installed) return
        installed = true
        CrashLogStore.install(appContext)
        val main = Looper.getMainLooper().thread
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { CrashLogStore.record(appContext, thread.name, throwable) }
            if (thread !== main) {
                Log.e(TAG, "Background thread ${thread.name} failed; session continues", throwable)
                return@setDefaultUncaughtExceptionHandler
            }
            previous?.uncaughtException(thread, throwable)
        }
        Handler(Looper.getMainLooper()).post {
            while (true) {
                try {
                    Looper.loop()
                    return@post
                } catch (t: Throwable) {
                    runCatching { CrashLogStore.record(appContext, "main", t) }
                    Log.e(TAG, "Main thread recovered from ${t.javaClass.simpleName}", t)
                }
            }
        }
    }
}
