// Adapted for Skydroid from nOS setup. Copyright 2026 Fun Limited Liability Company.
// SPDX-License-Identifier: Apache-2.0
package inc.`fun`.joyride.art

import android.animation.ValueAnimator
import android.app.ActivityManager
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.text.LineBreaker
import android.media.AudioManager
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.CharacterStyle
import android.view.Gravity
import android.view.accessibility.AccessibilityNodeInfo
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.core.net.toUri
import inc.`fun`.joyride.AccessGuide
import inc.`fun`.joyride.AgentMode
import inc.`fun`.joyride.GeminiConfigStore
import inc.`fun`.joyride.R
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlin.math.roundToInt

internal fun Context.dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()
private val ink = 0xffe6e6e6.toInt()
private val muted = 0xffa1a1a6.toInt()

// MainActivity already accounts for the system bars and display cutout.
private fun View.setPagePadding(top: Int = 0) {
    val side = context.dp(30)
    setPadding(side, top, side, context.dp(24))
}

private fun Context.label(words: CharSequence, size: Int = 15, color: Int = muted, weight: Int = 500) =
    TextView(this).apply {
        text = words
        textSize = size.toFloat()
        gravity = Gravity.CENTER
        includeFontPadding = false
        setTextColor(color)
        setLineSpacing(dp(2).toFloat(), 1f)
        typeface = Typeface.create(Typeface.DEFAULT, weight, false)
        breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
    }

private fun Context.title(words: CharSequence) = label(words, 24, ink).apply {
    letterSpacing = -.008f
    isAccessibilityHeading = true
    minimumHeight = lineHeight
}

private fun Context.pill(words: String, primary: Boolean = true, tap: () -> Unit) =
    object : Button(this) {
        override fun setPressed(pressed: Boolean) {
            super.setPressed(pressed)
            val scale = if (pressed) .97f else 1f
            animate().scaleX(scale).scaleY(scale).alpha(if (pressed) .85f else 1f)
                .setInterpolator(if (pressed) null else OvershootInterpolator())
                .setDuration(if (pressed) 80 else 200).start()
        }
    }.apply {
        text = words
        isAllCaps = false
        textSize = 17f
        letterSpacing = 0f
        includeFontPadding = false
        gravity = Gravity.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        minimumHeight = dp(60)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        filterTouchesWhenObscured = true
        stateListAnimator = null
        setTextColor(if (primary) Color.BLACK else ink)
        background = GradientDrawable().apply {
            cornerRadius = dp(100).toFloat()
            setColor(if (primary) Color.WHITE else 0xff262626.toInt())
        }
        setOnClickListener { tap() }
    }

private fun Context.supportsArt() =
    getSystemService(ActivityManager::class.java)!!.deviceConfigurationInfo.reqGlEsVersion >= 0x30000

private fun Context.still() = ImageView(this).apply {
    setImageResource(R.drawable.cursor)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

/** Keep the pouch, floor and landing point fixed while Joy's introduction fades in. */
internal class WelcomeView(context: Context, opened: Boolean, private val next: () -> Unit) :
    LinearLayout(context), SkyView.Listener {
    private fun introLine(text: CharSequence) = context.title(text).apply {
        visibility = INVISIBLE
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }

    // The nOS “Take me home.” highlight breathes from the tear dot's blue toward white.
    private val glow = object : CharacterStyle() {
        var light = 1f

        override fun updateDrawState(paint: TextPaint) {
            val blue = SetupTokens.COLOR_TEAR_DOT
            fun tint(channel: Int) = (channel + (255 - channel) * .38f * light).toInt()
            paint.color = Color.rgb(tint(Color.red(blue)), tint(Color.green(blue)), tint(Color.blue(blue)))
            val shadow = Color.argb((145 * light).toInt(), Color.red(blue), Color.green(blue), Color.blue(blue))
            paint.setShadowLayer(.16f * paint.textSize, 0f, 0f, shadow)
        }
    }
    private val greeting = introLine(context.getString(R.string.greeting))
    private val description = introLine(SpannableStringBuilder()
        .append("You can ask me to do anything on your phone and I can do it ")
        .append("really, really fast.", glow, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE))
    private val pulse = ValueAnimator.ofFloat(1f, 0f).apply {
        duration = 1600L
        repeatMode = ValueAnimator.REVERSE
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener {
            glow.light = it.animatedValue as Float
            description.invalidate()
        }
    }
    private val copy = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(context.dp(20), 0, context.dp(20), 0)
        addView(greeting, MATCH_PARENT, WRAP_CONTENT)
        addView(description, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(24) })
    }
    private val words = ScrollView(context).apply {
        visibility = INVISIBLE
        addView(copy)
    }
    private val hint = context.label("Drag the blue dot to open the package").apply {
        minimumHeight = context.dp(48)
        gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
    }
    private val action = context.pill("Next", tap = next).apply { visibility = INVISIBLE }
    private val still = context.still()
    private var art: SkyView? = null
    private var ready = false
    var unwrapped = opened
        private set

    private val stage = object : FrameLayout(context) {
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            val gap = minOf(height / 10, context.dp(37))
            val y = maxOf(height / 4 + gap, minOf((this@WelcomeView.height - greeting.lineHeight) / 2,
                height - copy.height - gap))
            words.layout(0, y, width, minOf(height - context.dp(10), y + copy.height))
            val size = minOf(context.dp(179), width / 2, y - gap)
            val bottom = y - gap
            art?.position(bottom - size * .5f, size.toFloat())
            val x = (width - size) / 2
            still.layout(x, bottom - size, x + size, bottom)
        }
    }

    init {
        orientation = VERTICAL
        addView(stage, LayoutParams(MATCH_PARENT, context.dp(180), 1f))
        val foot = FrameLayout(context)
        foot.setPagePadding()
        foot.addView(hint, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        foot.addView(action, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        addView(foot, MATCH_PARENT, WRAP_CONTENT)
        stage.addView(words, MATCH_PARENT, MATCH_PARENT)
        if (context.supportsArt()) {
            val surface = SkyView(context, SkyView.Scene.WELCOME, this)
            art = surface
            stage.addView(surface, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            hint.setOnClickListener { surface.performClick() }
            if (opened) surface.rest()
        } else failed()
        for (target in listOf(stage, copy)) {
            target.setOnClickListener { if (ready) next() else art?.advanceIntro() }
            target.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    override fun failed() {
        art?.let(stage::removeView)
        art = null
        stage.addView(still, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        unwrapped = true
        reveal(UnwrapMotion.READ)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) startGlow() else pulse.cancel()
    }

    private fun startGlow() {
        if (description.isShown && !pulse.isStarted && ValueAnimator.areAnimatorsEnabled()) pulse.start()
    }

    override fun progress(motion: UnwrapMotion) {
        if (!unwrapped) {
            unwrapped = true
            hint.animate().alpha(0f).setDuration(210).start()
        }
        if (motion.introTime() >= 0) reveal(motion.introTime())
    }

    private fun reveal(ms: Float) {
        fun fade(v: View, cue: Float) {
            v.alpha = UnwrapMotion.ease(cue, cue + SetupTokens.REVEAL_MS, ms)
            if (v.alpha > 0) v.visibility = VISIBLE
        }
        hint.visibility = INVISIBLE
        words.visibility = VISIBLE
        fade(greeting, UnwrapMotion.HI)
        fade(description, UnwrapMotion.DESCRIPTION)
        startGlow()
        fade(action, UnwrapMotion.BUTTON)
        ready = ms >= UnwrapMotion.BUTTON
    }

    override fun onDetachedFromWindow() {
        pulse.cancel()
        super.onDetachedFromWindow()
    }
}

private fun Context.illustration(scene: SkyView.Scene) = FrameLayout(this).apply {
    fun fallback() {
        removeAllViews()
        if (scene == SkyView.Scene.HOME) setBackgroundResource(R.drawable.widget_button)
        val size = dp(if (scene == SkyView.Scene.HOME) 104 else 150)
        val gravity = if (scene == SkyView.Scene.HOME) Gravity.TOP or Gravity.CENTER_HORIZONTAL else Gravity.CENTER
        addView(still(), FrameLayout.LayoutParams(size, size, gravity).apply {
            if (scene == SkyView.Scene.HOME) topMargin = dp(32)
        })
    }
    if (supportsArt()) {
        addView(SkyView(context, scene, object : SkyView.Listener {
            override fun progress(motion: UnwrapMotion) {}
            override fun failed() = fallback()
        }), MATCH_PARENT, MATCH_PARENT)
    } else fallback()
}

/** The two account and access steps share nOS's title, interactive stage and footer. */
internal class SetupView(
    context: Context, access: Boolean, back: () -> Unit, private val primary: () -> Unit, skip: () -> Unit
) : LinearLayout(context) {
    private val heading = context.title("")
    private val detail = context.label("").apply { accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE }
    private val action = context.pill("", tap = primary)
    private val later = context.pill("Skip for now", false, skip)
    private val center: FrameLayout

    init {
        orientation = VERTICAL
        setPagePadding(top = context.dp(12))
        addView(ImageButton(context).apply {
            setImageResource(R.drawable.back)
            contentDescription = "Back"
            background = null
            setOnClickListener { back() }
        }, LayoutParams(context.dp(48), context.dp(48)).apply { marginStart = -context.dp(18) })
        addView(heading, MATCH_PARENT, WRAP_CONTENT)
        val kind = if (access) SkyView.Scene.ACCESS else SkyView.Scene.SIGN_IN
        center = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                if (getChildAt(0) is VideoView || getChildAt(0) is GalaxyGuideView) return
                val side = minOf(context.dp(if (access) 344 else 280), measuredWidth, measuredHeight)
                val exact = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY)
                getChildAt(0).measure(exact, exact)
            }
        }
        center.addView(context.illustration(kind), FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        addView(center, LayoutParams(MATCH_PARENT, context.dp(180), 1f))
        addView(detail, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(20) })
        addView(action, MATCH_PARENT, WRAP_CONTENT)
        addView(later, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
    }

    fun showAccessHelp(retrying: Boolean, appInfo: () -> Unit, guide: () -> Unit,
                       profile: AccessGuide = AccessGuide.ANDROID) {
        detail.setTextColor(ink)
        detail.textSize = 17f
        val galaxy = profile != AccessGuide.ANDROID
        val artwork = center.getChildAt(0)
        val controls = context.getString(R.string.controls_name)
        if (retrying || galaxy) {
            later.background = null
            later.setTextColor(muted)
            later.textSize = 15f
        }
        if (retrying) {
            if (artwork is VideoView || artwork is GalaxyGuideView) {
                center.removeAllViews()
                center.addView(context.illustration(SkyView.Scene.ACCESS),
                    FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
            }
            val retry = if (galaxy) context.getString(R.string.galaxy_retry, controls)
                else TextUtils.expandTemplate(context.getText(R.string.retry_help), controls)
            show(context.getString(R.string.retry_title), retry,
                context.getString(R.string.open_accessibility), canSkip = true)
            action.setOnClickListener { primary() }
            later.setText(R.string.still_blocked)
            later.setOnClickListener { guide() }
        } else if (galaxy) {
            if (artwork !is GalaxyGuideView) {
                center.removeAllViews()
                center.addView(GalaxyGuideView(context, profile), MATCH_PARENT, MATCH_PARENT)
            }
            show(context.getString(R.string.access_help_title), context.getString(R.string.galaxy_help, controls),
                context.getString(R.string.open_app_info), canSkip = true)
            action.setOnClickListener { appInfo() }
            later.setText(R.string.open_accessibility)
            later.setOnClickListener { primary() }
        } else {
            if (artwork !is VideoView) addGuideVideo()
            show(context.getString(R.string.access_help_title), context.getText(R.string.access_help),
                context.getString(R.string.open_app_info))
            action.setOnClickListener { appInfo() }
        }
    }

    private fun addGuideVideo() {
        center.removeAllViews()
        center.addView(object : VideoView(context) {
            override fun onVisibilityAggregated(isVisible: Boolean) {
                super.onVisibilityAggregated(isVisible)
                if (isVisible) start() else pause()
            }
        }.apply {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, context.dp(20).toFloat())
                }
            }
            clipToOutline = true
            setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE)
            setOnPreparedListener { it.isLooping = true }
            setOnErrorListener { _, _, _ ->
                // Keep the written instructions and Settings shortcut usable.
                visibility = GONE
                true
            }
            setVideoURI("android.resource://${context.packageName}/${R.raw.allow_restricted_settings}".toUri())
        }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
    }

    fun show(title: String, body: CharSequence, button: String, canSkip: Boolean = false, busy: Boolean = false) {
        heading.text = title
        detail.text = body
        action.text = button
        action.isEnabled = !busy
        action.alpha = if (busy) .6f else 1f
        later.visibility = if (canSkip) VISIBLE else GONE
    }
}

private fun Context.instagramRow(onClick: () -> Unit): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER
    minimumHeight = dp(48)
    setPadding(dp(16), dp(8), dp(16), dp(8))
    isClickable = true
    isFocusable = true
    addView(ImageView(this@instagramRow).apply {
        setImageResource(R.drawable.ic_instagram_bw)
        contentDescription = "Instagram"
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, LinearLayout.LayoutParams(dp(18), dp(18)))
    addView(label(getString(R.string.creator_name), size = 14, color = ink, weight = 600).apply {
        setPadding(dp(8), 0, 0, 0)
    }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    setOnClickListener { onClick() }
}

internal class HomeView(
    context: Context,
    start: () -> Unit,
    options: (View) -> Unit,
    initialMode: AgentMode = AgentMode.FAST,
    private val onModeChange: (AgentMode) -> Unit = {},
    onInstagramClick: () -> Unit = {}
) : FrameLayout(context) {
    private val art = context.illustration(SkyView.Scene.HOME)
    private val control = FrameLayout(context)
    private val footer = LinearLayout(context)
    private val status = context.label("").apply { accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE }
    private var currentMode = initialMode
    private val fastTab = modeTab(context.getString(R.string.mode_fast_short)) { selectMode(AgentMode.FAST) }
    private val talkTab = modeTab(context.getString(R.string.mode_talk_short)) { selectMode(AgentMode.TALK) }
    private val modeSwitch = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
        background = GradientDrawable().apply {
            cornerRadius = context.dp(100).toFloat()
            setColor(0xff16161a.toInt())
            setStroke(maxOf(1, context.dp(1)), 0xff2b2b33.toInt())
        }
        addView(fastTab, LinearLayout.LayoutParams(WRAP_CONTENT, context.dp(36)))
        addView(talkTab, LinearLayout.LayoutParams(WRAP_CONTENT, context.dp(36)).apply {
            marginStart = context.dp(2)
        })
    }
    private val title = context.label(context.getString(R.string.app_name), size = 18, color = ink, weight = 600)
    private val menu = ImageButton(context).apply {
        setImageResource(R.drawable.more)
        setBackgroundResource(R.drawable.more_background)
        contentDescription = context.getString(R.string.more_options)
        filterTouchesWhenObscured = true
        setOnClickListener { options(it) }
    }
    private val button = object : Button(context) {
        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            if (isLongClickable) info.addAction(AccessibilityNodeInfo.AccessibilityAction(
                AccessibilityNodeInfo.ACTION_LONG_CLICK, context.getString(R.string.more_options)))
        }

        override fun setPressed(pressed: Boolean) {
            super.setPressed(pressed)
            val scale = if (pressed) .94f else 1f
            (parent as? View)?.animate()?.scaleX(scale)?.scaleY(scale)
                ?.setInterpolator(if (pressed) null else OvershootInterpolator())
                ?.setDuration(if (pressed) 80 else 240)?.start()
        }
    }.apply {
        background = null
        isAllCaps = false
        letterSpacing = -.02f
        includeFontPadding = false
        stateListAnimator = null
        setTextColor(Color.WHITE)
        textSize = 23f
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
        setPadding(0, 0, 0, context.dp(32))
        filterTouchesWhenObscured = true
        setOnClickListener { start() }
        setOnLongClickListener { options(menu); true }
    }

    init {
        val size = context.dp(204)
        addView(modeSwitch, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            topMargin = context.dp(14)
            marginStart = context.dp(16)
        })
        addView(title, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = context.dp(64)
        })
        addView(menu, LayoutParams(context.dp(48), context.dp(48), Gravity.TOP or Gravity.END).apply {
            topMargin = context.dp(12)
            marginEnd = context.dp(14)
        })
        control.addView(art, MATCH_PARENT, MATCH_PARENT)
        control.addView(button, MATCH_PARENT, MATCH_PARENT)
        addView(control, LayoutParams(size, size, Gravity.CENTER))
        status.setPadding(context.dp(20), 0, context.dp(20), 0)
        addView(status, MATCH_PARENT, WRAP_CONTENT)
        footer.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPagePadding()
            addView(context.instagramRow(onInstagramClick), WRAP_CONTENT, WRAP_CONTENT)
        }
        addView(footer, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        renderMode()
    }

    private fun modeTab(label: String, tap: () -> Unit) = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        includeFontPadding = false
        stateListAnimator = null
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        setPadding(context.dp(16), 0, context.dp(16), 0)
        minWidth = 0
        minHeight = 0
        setOnClickListener { tap() }
    }

    private fun selectMode(mode: AgentMode) {
        if (currentMode == mode) return
        currentMode = mode
        renderMode()
        onModeChange(mode)
    }

    fun setMode(mode: AgentMode) {
        currentMode = mode
        renderMode()
    }

    private fun renderMode() {
        fun style(tab: Button, active: Boolean) {
            tab.setTextColor(if (active) Color.BLACK else muted)
            tab.background = if (active) GradientDrawable().apply {
                cornerRadius = context.dp(100).toFloat()
                setColor(Color.WHITE)
            } else null
        }
        style(fastTab, currentMode == AgentMode.FAST)
        style(talkTab, currentMode == AgentMode.TALK)
    }

    // Keep the button centered unless the footer or a multi-line error would overlap it.
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        super.onMeasure(widthSpec, heightSpec)
        val required = control.measuredHeight + status.measuredHeight + footer.measuredHeight + context.dp(120)
        if (measuredHeight < required) super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(required, MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val room = footer.top - status.measuredHeight - context.dp(32)
        control.offsetTopAndBottom(minOf(0, room - control.bottom))
        status.offsetTopAndBottom(control.bottom + context.dp(16) - status.top)
    }

    fun show(live: Boolean, pending: Boolean, message: String, addWidget: (() -> Unit)? = null) {
        (art.getChildAt(0) as? SkyView)?.setLive(live)
        button.text = if (live) "Stop" else "Start"
        button.contentDescription = context.getString(if (live) R.string.stop_session else R.string.start_voice)
        button.isEnabled = live || !pending
        button.isLongClickable = !live && !pending
        menu.visibility = if (live || pending) INVISIBLE else VISIBLE
        val locked = live || pending
        fastTab.isEnabled = !locked
        talkTab.isEnabled = !locked
        modeSwitch.alpha = if (locked) .55f else 1f
        if (addWidget != null && !live && !pending && message.isEmpty()) {
            status.setText(R.string.add_widget)
            status.setTextColor(0xff67b3ff.toInt())
            status.minimumHeight = context.dp(48)
            status.setOnClickListener { addWidget() }
            status.isFocusable = true
            status.visibility = VISIBLE
        } else {
            status.setOnClickListener(null)
            status.isClickable = false
            status.isFocusable = false
            status.minimumHeight = 0
            status.setTextColor(muted)
            status.text = message
            status.visibility = if (message.isEmpty()) GONE else VISIBLE
        }
    }
}

internal class SettingsView(
    context: Context,
    private val store: GeminiConfigStore,
    private val back: () -> Unit,
    private val onGetKey: () -> Unit,
    private val onVerifyAndSave: (String) -> Unit,
    private val onClearKey: () -> Unit,
    private val onModeChanged: (AgentMode) -> Unit,
    private val onVoiceChanged: (String) -> Unit,
    private val onOpenAccessibility: () -> Unit,
    private val onOpenAppInfo: () -> Unit,
    private val onClearMemory: () -> Unit,
    private val onViewCrashLogs: () -> Unit
) : LinearLayout(context) {
    private val keyInput = EditText(context).apply {
        hint = "Paste Gemini API key (AIza...)"
        setHintTextColor(0xff6e6e73.toInt())
        setTextColor(ink)
        textSize = 15f
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
        background = GradientDrawable().apply {
            cornerRadius = context.dp(14).toFloat()
            setColor(0xff16161a.toInt())
            setStroke(maxOf(1, context.dp(1)), 0xff2c2c34.toInt())
        }
    }
    private var keyVisible = false
    private val toggleReveal = smallAction("Show") {
        keyVisible = !keyVisible
        val sel = keyInput.selectionEnd
        keyInput.inputType = if (keyVisible) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        if (sel >= 0) keyInput.setSelection(minOf(sel, keyInput.text.length))
        it.text = if (keyVisible) "Hide" else "Show"
    }
    private val pasteButton = smallAction("Paste") {
        val clip = context.getSystemService(ClipboardManager::class.java)
        val pasted = clip?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
        if (pasted.isNotEmpty()) {
            keyInput.setText(pasted)
            keyInput.setSelection(pasted.length)
        } else {
            Toast.makeText(context, "Clipboard is empty.", Toast.LENGTH_SHORT).show()
        }
    }
    private val keyStatus = context.label("", size = 14).apply {
        gravity = Gravity.START
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val verifyBtn = context.pill("Test & Save Key") {
        onVerifyAndSave(keyInput.text?.toString().orEmpty())
    }
    private val clearBtn = context.pill(context.getString(R.string.clear_key), primary = false) {
        keyInput.setText("")
        onClearKey()
    }
    private val fastCard = modeCard(context.getString(R.string.mode_fast), context.getString(R.string.mode_fast_desc)) {
        store.mode = AgentMode.FAST
        onModeChanged(AgentMode.FAST)
        renderState(busy = false, statusText = null, isError = false)
    }
    private val talkCard = modeCard(context.getString(R.string.mode_talk), context.getString(R.string.mode_talk_desc)) {
        store.mode = AgentMode.TALK
        onModeChanged(AgentMode.TALK)
        renderState(busy = false, statusText = null, isError = false)
    }
    private val wakeCard = modeCard(
        "Wake Word: \"Sky\"",
        "Require saying \"Sky\" before acting inside a session. Idle background listening when stopped is disabled on Android 13+."
    ) {
        store.wakeWordRequired = !store.wakeWordRequired
        renderState(busy = false, statusText = null, isError = false)
    }
    private val voiceHeader = sectionLabel("Talk Mode Voice (Hindi / Urdu)")
    private val voiceRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.START
    }
    private val voiceScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(voiceRow)
    }
    private val voiceChips = mutableMapOf<String, Button>()
    private val accessPermLabel = context.label("", size = 13, color = muted).apply { gravity = Gravity.START }
    private val micPermLabel = context.label("", size = 13, color = muted).apply { gravity = Gravity.START }
    private val mediaPermLabel = context.label("", size = 13, color = muted).apply { gravity = Gravity.START }

    init {
        orientation = VERTICAL
        setPagePadding(top = context.dp(12))

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageButton(context).apply {
                setImageResource(R.drawable.back)
                contentDescription = "Back"
                background = null
                setOnClickListener { back() }
            }, LayoutParams(context.dp(48), context.dp(48)).apply { marginStart = -context.dp(18) })
            addView(context.title(context.getString(R.string.settings)).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(context.dp(4), 0, 0, 0)
            }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        addView(header, MATCH_PARENT, WRAP_CONTENT)

        addView(sectionLabel("Gemini API Key").apply {
            topMargin(context.dp(18))
        })
        addView(context.label("Your key is encrypted on this phone and never leaves your device except to talk directly to Google Gemini.", size = 14).apply {
            gravity = Gravity.START
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })

        addView(keyInput, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })

        val getKeyButton = smallAction("Get Key") { onGetKey() }.apply {
            setTextColor(0xff67b3ff.toInt())
            background = GradientDrawable().apply {
                cornerRadius = context.dp(100).toFloat()
                setColor(0xff1c2433.toInt())
                setStroke(maxOf(1, context.dp(1)), 0xff67b3ff.toInt())
            }
        }
        val inputActions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(getKeyButton, LayoutParams(WRAP_CONTENT, context.dp(38)))
            addView(pasteButton, LayoutParams(WRAP_CONTENT, context.dp(38)).apply { marginStart = context.dp(8) })
            addView(toggleReveal, LayoutParams(WRAP_CONTENT, context.dp(38)).apply { marginStart = context.dp(8) })
        }
        addView(inputActions, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(keyStatus, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(verifyBtn, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) })
        addView(clearBtn, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })

        addView(sectionLabel("Execution Mode").apply { topMargin(context.dp(24)) })
        addView(fastCard.root, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(talkCard.root, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(wakeCard.root, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })

        addView(voiceHeader.apply { topMargin(context.dp(20)) })
        for (voice in GeminiConfigStore.VOICES) {
            val chip = smallAction(voice) {
                store.voiceName = voice
                onVoiceChanged(voice)
                renderState(busy = false, statusText = null, isError = false)
            }
            voiceChips[voice] = chip
            voiceRow.addView(chip, LayoutParams(WRAP_CONTENT, context.dp(36)).apply {
                marginEnd = context.dp(8)
            })
        }
        addView(voiceScroll, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })

        addView(sectionLabel("Permissions").apply { topMargin(context.dp(24)) })
        val permCard = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
            background = GradientDrawable().apply {
                cornerRadius = context.dp(16).toFloat()
                setColor(0xff16161a.toInt())
                setStroke(maxOf(1, context.dp(1)), 0xff2b2b33.toInt())
            }
            addView(accessPermLabel, MATCH_PARENT, WRAP_CONTENT)
            addView(micPermLabel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
            addView(mediaPermLabel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
            val permButtons = LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(smallAction("Accessibility") { onOpenAccessibility() }, LayoutParams(WRAP_CONTENT, context.dp(36)))
                addView(smallAction("App Permissions") { onOpenAppInfo() }, LayoutParams(WRAP_CONTENT, context.dp(36)).apply {
                    marginStart = context.dp(8)
                })
            }
            addView(permButtons, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        }
        addView(permCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })

        addView(sectionLabel("Memory & Diagnostics").apply { topMargin(context.dp(24)) })
        val diagRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(smallAction("Clear Task Memory") { onClearMemory() }, LayoutParams(WRAP_CONTENT, context.dp(38)))
            addView(smallAction("Crash Logs") { onViewCrashLogs() }, LayoutParams(WRAP_CONTENT, context.dp(38)).apply {
                marginStart = context.dp(8)
            })
        }
        addView(diagRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })

        store.readApiKey()?.let { keyInput.setText(it) }
        renderState(busy = false, statusText = null, isError = false)
    }

    private fun View.topMargin(px: Int) {
        layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px }
    }

    private fun sectionLabel(words: String) = context.label(words, size = 15, color = ink, weight = 600).apply {
        gravity = Gravity.START
    }

    private fun smallAction(label: String, onClick: (Button) -> Unit) = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        includeFontPadding = false
        stateListAnimator = null
        setTextColor(ink)
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        setPadding(context.dp(14), 0, context.dp(14), 0)
        minWidth = 0
        minHeight = 0
        background = GradientDrawable().apply {
            cornerRadius = context.dp(100).toFloat()
            setColor(0xff232329.toInt())
        }
        setOnClickListener { onClick(this) }
    }

    private class ModeCard(val root: LinearLayout, val title: TextView, val desc: TextView)

    private fun modeCard(heading: String, summary: String, tap: () -> Unit): ModeCard {
        val t = context.label(heading, size = 15, color = ink, weight = 600).apply { gravity = Gravity.START }
        val d = context.label(summary, size = 13, color = muted).apply { gravity = Gravity.START }
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
            addView(t, MATCH_PARENT, WRAP_CONTENT)
            addView(d, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
            setOnClickListener { tap() }
        }
        return ModeCard(box, t, d)
    }

    fun renderState(busy: Boolean, statusText: String?, isError: Boolean) {
        verifyBtn.isEnabled = !busy
        verifyBtn.text = if (busy) "Testing with Gemini…" else "Test & Save Key"
        verifyBtn.alpha = if (busy) .6f else 1f
        keyInput.isEnabled = !busy
        pasteButton.isEnabled = !busy

        val hasSaved = store.hasVerifiedKey
        clearBtn.visibility = if (hasSaved && !busy) VISIBLE else GONE

        when {
            !statusText.isNullOrBlank() -> {
                keyStatus.text = statusText
                keyStatus.setTextColor(if (isError) 0xffff6b6b.toInt() else 0xff4ade80.toInt())
            }
            hasSaved -> {
                keyStatus.text = "Connected (${store.maskedKeyHint()}) · Model: ${store.verifiedModel}"
                keyStatus.setTextColor(0xff4ade80.toInt())
            }
            else -> {
                keyStatus.text = "No verified Gemini API key saved yet."
                keyStatus.setTextColor(muted)
            }
        }

        val mode = store.mode
        fun styleCard(card: ModeCard, selected: Boolean) {
            card.root.background = GradientDrawable().apply {
                cornerRadius = context.dp(16).toFloat()
                setColor(if (selected) 0xff1c2433.toInt() else 0xff16161a.toInt())
                setStroke(maxOf(1, context.dp(if (selected) 2 else 1)),
                    if (selected) 0xff67b3ff.toInt() else 0xff2b2b33.toInt())
            }
        }
        styleCard(fastCard, mode == AgentMode.FAST)
        styleCard(talkCard, mode == AgentMode.TALK)
        styleCard(wakeCard, store.wakeWordRequired)

        val showVoice = mode == AgentMode.TALK
        voiceHeader.visibility = if (showVoice) VISIBLE else GONE
        voiceScroll.visibility = if (showVoice) VISIBLE else GONE
        val selectedVoice = store.voiceName
        voiceChips.forEach { (voice, chip) ->
            val selected = voice == selectedVoice
            chip.setTextColor(if (selected) Color.BLACK else ink)
            chip.background = GradientDrawable().apply {
                cornerRadius = context.dp(100).toFloat()
                setColor(if (selected) Color.WHITE else 0xff232329.toInt())
            }
        }

        val accessOn = SkydiveWindows.instance != null
        val micOn = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val mediaOn = context.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        accessPermLabel.text = "Sky Controls (Accessibility): ${if (accessOn) "Connected" else "Off"}"
        micPermLabel.text = "Microphone: ${if (micOn) "Granted" else "Not granted"}"
        mediaPermLabel.text = "Photos / Recent Media (for selfie tasks): ${if (mediaOn) "Granted" else "Not granted"}"
    }
}

internal class AboutView(
    context: Context,
    versionName: String,
    back: () -> Unit,
    onInstagramClick: () -> Unit
) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        setPagePadding(top = context.dp(12))

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageButton(context).apply {
                setImageResource(R.drawable.back)
                contentDescription = "Back"
                background = null
                setOnClickListener { back() }
            }, LayoutParams(context.dp(48), context.dp(48)).apply { marginStart = -context.dp(18) })
            addView(context.title(context.getString(R.string.about_title)).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(context.dp(4), 0, 0, 0)
            }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        addView(header, MATCH_PARENT, WRAP_CONTENT)

        addView(context.label("Version $versionName", size = 14, color = 0xff67b3ff.toInt(), weight = 600).apply {
            gravity = Gravity.START
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })

        addView(context.label(context.getString(R.string.about_body), size = 15, color = ink).apply {
            gravity = Gravity.START
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) })

        val creatorCard = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.START
            setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
            background = GradientDrawable().apply {
                cornerRadius = context.dp(16).toFloat()
                setColor(0xff16161a.toInt())
                setStroke(maxOf(1, context.dp(1)), 0xff2b2b33.toInt())
            }
            addView(context.label("Creator", size = 13, color = muted).apply { gravity = Gravity.START })
            addView(context.instagramRow(onInstagramClick), LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                topMargin = context.dp(4)
                marginStart = -context.dp(16)
            })
        }
        addView(creatorCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(24) })
    }
}
