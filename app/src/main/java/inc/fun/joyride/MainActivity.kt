package inc.`fun`.joyride

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import inc.`fun`.joyride.art.AboutView
import inc.`fun`.joyride.art.HomeView
import inc.`fun`.joyride.art.SettingsView
import inc.`fun`.joyride.art.SetupView
import inc.`fun`.joyride.art.WelcomeView
import inc.`fun`.joyride.art.dp
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private enum class Page { WELCOME, KEY_SETUP, ACCESS, HOME, SETTINGS, ABOUT }

    private val store by lazy { GeminiConfigStore(applicationContext) }
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = SkydiveForeground.active != null
    private val connected get() = SkydiveWindows.instance != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }
    private val accessGuide = AccessGuide.current()
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    private val controlsWait = ControlsWait()
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back = OnBackInvokedCallback { goBack() }

    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var settingsReturnPage = Page.HOME

    private var unwrapped = false
    private enum class AccessStep { INTRO, GUIDE, RETRY }
    private var accessStep = AccessStep.INTRO
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    private var verifyingKey = false
    private var keyStatusText: String? = null
    private var keyStatusError = false
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        CrashLogStore.install(applicationContext)

        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout() or
                        WindowInsets.Type.ime()
                )
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2)
                    .coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top + dp(4), safe.right + pad, safe.bottom)
                insets
            }
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)

        unwrapped = state?.getBoolean("unwrapped") == true
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        pendingStart = state?.getBoolean("pendingStart") == true
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        settingsReturnPage = state?.getString("settingsReturn")?.let(Page::valueOf) ?: Page.HOME

        val saved = state?.getString("page")?.let(Page::valueOf)
        show(
            when {
                live -> Page.HOME
                saved != null -> saved
                !setup.getBoolean("welcomed", false) -> Page.WELCOME
                !store.hasVerifiedKey -> Page.KEY_SETUP
                !setup.getBoolean("finished", false) -> Page.ACCESS
                else -> Page.HOME
            }
        )
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putString("settingsReturn", settingsReturnPage.name)
        out.putBoolean("unwrapped", (current as? WelcomeView)?.unwrapped ?: unwrapped)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
        out.putLong("controlsDeadline", controlsWait.deadline)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        val intro = (current as? WelcomeView)?.takeIf {
            next == Page.KEY_SETUP && it.width > 0 && ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) pages.removeAllViews()
        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0.2.0"
        }.getOrDefault("0.2.0")

        val screen: View = when (next) {
            Page.WELCOME -> WelcomeView(this, unwrapped) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                show(Page.KEY_SETUP)
            }
            Page.KEY_SETUP -> SetupView(this, false, ::goBack, {
                if (store.hasVerifiedKey) show(Page.ACCESS) else openSettings(Page.KEY_SETUP)
            }) {}
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(
                context = this,
                start = {
                    if (live) SkydiveForeground.active?.end() else startVoice()
                },
                options = ::options,
                initialMode = store.mode,
                onModeChange = { mode ->
                    store.mode = mode
                    message = ""
                    refresh()
                },
                onInstagramClick = ::openInstagram
            )
            Page.SETTINGS -> SettingsView(
                context = this,
                store = store,
                back = ::goBack,
                onGetKey = { browse(Uri.parse("https://aistudio.google.com/apikey")) },
                onVerifyAndSave = ::verifyAndSaveKey,
                onClearKey = {
                    store.clearKey()
                    keyStatusText = "API key cleared."
                    keyStatusError = false
                    message = ""
                    refresh()
                },
                onModeChanged = { refresh() },
                onVoiceChanged = { refresh() },
                onOpenAccessibility = ::openAccessibilitySettingsOnly,
                onOpenAppInfo = ::openAppInfoSettingsOnly,
                onClearMemory = {
                    TaskMemoryStore(applicationContext).clear()
                    Toast.makeText(this, "Task memory cleared.", Toast.LENGTH_SHORT).show()
                },
                onViewCrashLogs = ::showCrashLogsDialog
            )
            Page.ABOUT -> AboutView(
                context = this,
                versionName = versionName,
                back = ::goBack,
                onInstagramClick = ::openInstagram
            )
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        if (intro != null) {
            intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            screen.setBackgroundColor(Color.BLACK)
            screen.translationX = intro.width.toFloat()
            screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                .withEndAction { pages.removeView(intro) }.start()
        }
        container.scrollTo(0, 0)
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        if (next != Page.WELCOME && next != Page.HOME) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        }
        refresh()
    }

    private fun openSettings(returnTo: Page) {
        settingsReturnPage = returnTo
        keyStatusText = null
        keyStatusError = false
        show(Page.SETTINGS)
    }

    private fun verifyAndSaveKey(rawKey: String) {
        if (verifyingKey) return
        verifyingKey = true
        keyStatusText = "Testing key against Gemini Live API…"
        keyStatusError = false
        refresh()
        ioScope.launch {
            val result = GeminiKeyVerifier.verify(rawKey)
            main.post {
                verifyingKey = false
                when (result) {
                    is VerificationResult.Success -> {
                        store.saveVerifiedKey(rawKey, result.model)
                        keyStatusText = "Verified and saved · Model: ${result.model}"
                        keyStatusError = false
                        message = ""
                        if (settingsReturnPage == Page.KEY_SETUP) {
                            show(if (setup.getBoolean("finished", false)) Page.HOME else Page.ACCESS)
                            return@post
                        }
                    }
                    is VerificationResult.Failure -> {
                        keyStatusText = result.reason
                        keyStatusError = true
                    }
                }
                refresh()
            }
        }
    }

    private fun goBack() {
        when (page) {
            Page.KEY_SETUP -> {
                unwrapped = true
                show(Page.WELCOME)
            }
            Page.ACCESS -> {
                if (accessStep != AccessStep.INTRO && controlsEnabled) return finishSetup()
                when (accessStep) {
                    AccessStep.RETRY -> showAccessGuide()
                    AccessStep.GUIDE -> {
                        accessStep = AccessStep.INTRO
                        show(Page.ACCESS, rebuild = true)
                    }
                    AccessStep.INTRO -> if (pendingStart) skip() else show(Page.KEY_SETUP)
                }
            }
            Page.SETTINGS -> {
                if (settingsReturnPage == Page.KEY_SETUP && store.hasVerifiedKey) {
                    show(if (setup.getBoolean("finished", false)) Page.HOME else Page.ACCESS)
                } else {
                    show(settingsReturnPage)
                }
            }
            Page.ABOUT -> show(Page.HOME)
            else -> Unit
        }
    }

    private fun refresh() {
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) {
            return finishSetup()
        }
        when (val view = current) {
            is SetupView -> if (page == Page.KEY_SETUP) {
                view.show(
                    "Sky is powered by Google Gemini",
                    getString(R.string.sharing_notice),
                    if (store.hasVerifiedKey) "Continue" else "Set Gemini API Key"
                )
            } else {
                val title = "Sky can use any app you ask"
                val controls = getString(R.string.controls_name)
                if (controlsEnabled) {
                    view.show(title, "You can turn off $controls in Accessibility at any time.", "Continue")
                } else if (accessStep != AccessStep.INTRO) {
                    view.showAccessHelp(accessStep == AccessStep.RETRY, ::openAppInfo, ::showAccessGuide, accessGuide)
                } else {
                    view.show(
                        title,
                        getString(R.string.enable_controls, controls),
                        "Enable app access",
                        canSkip = true
                    )
                }
            }

            is SettingsView -> view.renderState(verifyingKey, keyStatusText, keyStatusError)

            is HomeView -> {
                view.setMode(store.mode)
                if (controlsWait.deadline != 0L && visible.value === this) {
                    main.removeCallbacks(reconnectTimeout)
                    when (controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)) {
                        ControlsWait.Result.ENABLE -> return show(Page.ACCESS)
                        ControlsWait.Result.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        ControlsWait.Result.READY -> requestVoicePermissions()
                        ControlsWait.Result.TIMEOUT -> {
                            pendingStart = false
                            message = getString(R.string.controls_timeout)
                        }
                        ControlsWait.Result.IDLE -> Unit
                    }
                }
                if (!widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                val status = if (controlsWait.deadline != 0L) getString(R.string.controls_wait) else message
                view.show(live, pendingStart, status, if (offerWidget) ::addWidget else null)
            }
        }
    }

    private fun openInstagram() {
        val uri = Uri.parse(getString(R.string.creator_instagram_url))
        val appIntent = Intent(Intent.ACTION_VIEW, uri).setPackage("com.instagram.android")
        try {
            startActivity(appIntent)
        } catch (_: ActivityNotFoundException) {
            browse(uri)
        }
    }

    private fun browse(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
        }
    }

    private fun showCrashLogsDialog() {
        dialog?.dismiss()
        val text = CrashLogStore.readFormatted(applicationContext).ifEmpty { "No crashes recorded." }
        dialog = AlertDialog.Builder(this)
            .setTitle("Crash Logs")
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton("Clear") { _, _ ->
                CrashLogStore.clear(applicationContext)
                Toast.makeText(this, "Crash logs cleared.", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showAccessGuide() {
        accessStep = AccessStep.GUIDE
        refresh()
    }

    private fun openAppInfoSettingsOnly() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Touch and hold Open Sky, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openAccessibilitySettingsOnly() {
        try {
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .putExtra(":settings:fragment_args_key", controls.flattenToString())
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openAppInfo() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
            accessStep = AccessStep.RETRY
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Touch and hold Open Sky, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        try {
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .putExtra(":settings:fragment_args_key", controls.flattenToString())
            )
            accessStep = AccessStep.GUIDE
            val hint = if (accessGuide == AccessGuide.ANDROID) R.string.controls_hint else R.string.galaxy_hint
            Toast.makeText(this, getString(hint, getString(R.string.controls_name)), Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun skip() {
        pendingStart = false
        finishSetup()
    }

    private fun finishSetup() {
        accessStep = AccessStep.INTRO
        setup.edit().putBoolean("finished", true).apply()
        val resumeStart = pendingStart
        pendingStart = false
        show(Page.HOME)
        if (resumeStart) startVoice()
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog = AlertDialog.Builder(this)
                .setTitle(R.string.add_widget)
                .setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun addTile() {
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun options(anchor: View) {
        if (live || pendingStart || popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        options.menu.add(R.string.settings).setOnMenuItemClickListener {
            openSettings(Page.HOME)
            true
        }
        options.menu.add(R.string.add_widget).setOnMenuItemClickListener {
            addWidget()
            true
        }
        options.menu.add(R.string.add_tile).setOnMenuItemClickListener {
            addTile()
            true
        }
        options.menu.add(R.string.about).setOnMenuItemClickListener {
            show(Page.ABOUT)
            true
        }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            options.menu.add(R.string.replay_setup).setOnMenuItemClickListener {
                unwrapped = false
                show(Page.WELCOME)
                true
            }
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun startVoice() {
        if (page != Page.HOME || live || pendingStart) return
        offerWidget = false
        if (!store.hasVerifiedKey) {
            message = getString(R.string.key_missing_error)
            Toast.makeText(this, R.string.key_missing_error, Toast.LENGTH_LONG).show()
            refresh()
            return
        }
        message = ""
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun requestVoicePermissions() {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (!setup.getBoolean("asked_media_perm", false)) {
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_IMAGES)
            }
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_VIDEO)
            }
        }
        if (needed.isNotEmpty()) {
            setup.edit().putBoolean("asked_media_perm", true).apply()
            requestPermissions(needed.toTypedArray(), MICROPHONE)
        } else {
            share()
        }
    }

    private fun share() {
        val manager = getSystemService(MediaProjectionManager::class.java)!!
        val prompt = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(prompt, SCREEN)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code != MICROPHONE || !pendingStart) return
        val micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            share()
        } else {
            pendingStart = false
            message = "Allow microphone access so Sky can hear your commands."
            refresh()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SCREEN || !pendingStart) return
        pendingStart = false
        if (result == RESULT_OK && data != null && store.hasVerifiedKey && !live) {
            if (!connected) {
                message = getString(R.string.controls_timeout)
            } else {
                startForegroundService(
                    Intent(this, SkydiveForeground::class.java)
                        .putExtra("projection", data)
                )
            }
        }
        refresh()
    }

    private fun isWidgetStart(source: Intent) =
        source.component?.className == "$packageName.WidgetStart" &&
            source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        refresh()
        if (widgetStart) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                startVoice()
            }
        }
    }

    override fun onPause() {
        main.removeCallbacks(reconnectTimeout)
        popup?.dismiss()
        offerWidget = false
        visible.compareAndSet(this, null)
        super.onPause()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        private const val MICROPHONE = 1
        private const val SCREEN = 2
        private val visible = MutableStateFlow<MainActivity?>(null)
        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("Gemini-Verify"))
        private var message = ""

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }
    }
}
