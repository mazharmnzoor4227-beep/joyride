package inc.`fun`.joyride

import android.app.Application

class SkyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashGuard.install(applicationContext)
    }
}
