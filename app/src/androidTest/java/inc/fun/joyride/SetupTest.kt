package inc.`fun`.joyride

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.service.quicksettings.TileService
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.VideoView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import inc.`fun`.joyride.art.GalaxyGuideView
import inc.`fun`.joyride.art.HomeView
import inc.`fun`.joyride.art.SetupView
import inc.`fun`.joyride.art.WelcomeView
import inc.`fun`.joyride.art.dp
import inc.`fun`.joyride.skydive.SkydiveWindows
import java.util.Locale
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test

class SetupTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val setup = context.getSharedPreferences("setup", Context.MODE_PRIVATE)

    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (i in 0 until childCount) yieldAll(getChildAt(i).descendants())
        }
    }

    private fun MainActivity.controls() = window.decorView.descendants().filter { it.isShown }
    private fun MainActivity.button(name: String) = controls().filterIsInstance<Button>().single { it.text == name }

    @Test fun bottomButtonsAndCaptionBaselinesMatchAcrossPages() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val width = context.dp(412)
            val height = context.dp(860)
            fun ViewGroup.footer(label: String): Rect {
                measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
                )
                layout(0, 0, width, height)
                val view = descendants().filterIsInstance<TextView>().single { it.text.toString() == label }
                val lastBaseline = view.baseline + view.layout.getLineBaseline(view.lineCount - 1) -
                    view.layout.getLineBaseline(0)
                return Rect(0, lastBaseline, view.width, view.height).also { offsetDescendantRectToMyCoords(view, it) }
            }
            val welcome = WelcomeView(context, false) {}
            val keySetup = SetupView(context, false, {}, {}, {}).apply { show("Gemini", "", "Set Gemini API Key") }
            val access = SetupView(context, true, {}, {}, {}).apply { show("Apps", "", "Enable app access", true) }
            val home = HomeView(context, {}, {})
            val next = welcome.footer("Next")
            assertEquals(height - context.dp(24), next.bottom)
            assertEquals(next, keySetup.footer("Set Gemini API Key"))
            assertEquals(next, access.footer("Skip for now"))
            assertEquals(
                welcome.footer("Drag the blue dot to open the package").top,
                home.footer(context.getText(R.string.home_credit).toString()).top
            )
        }
    }

    @Test fun galaxyGuideKeepsSettingsAndRetryActionsDistinct() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            for (profile in AccessGuide.entries.filter { it != AccessGuide.ANDROID }) {
                val config = Configuration(context.resources.configuration).apply { setLocale(Locale.KOREA) }
                val korean = context.createConfigurationContext(config)
                val taps = mutableListOf<String>()
                val view = SetupView(korean, true, {}, { taps.add("access") }, { taps.add("skip") })
                fun press(label: String) {
                    val button = view.descendants().filterIsInstance<Button>().single { it.text == label }
                    assertEquals(View.VISIBLE, button.visibility)
                    assertTrue(button.performClick())
                }
                fun help(retry: Boolean) = view.showAccessHelp(retry, { taps.add("info") }, { taps.add("guide") }, profile)
                view.show("I can use any app you ask me to", "", "Enable app access", canSkip = true)
                assertTrue(view.descendants().none { it is GalaxyGuideView || it is VideoView })
                press("Skip for now")
                press("Enable app access")
                help(false)
                val animation = view.descendants().filterIsInstance<GalaxyGuideView>().single()
                help(false)
                assertSame(animation, view.descendants().filterIsInstance<GalaxyGuideView>().single())
                assertTrue(view.descendants().none { it is VideoView })
                press("Open Accessibility")
                press("Open App info")
                help(true)
                assertTrue(view.descendants().none { it is GalaxyGuideView || it is VideoView })
                assertTrue(view.descendants().filterIsInstance<TextView>().any { "Scroll to Installed apps" in it.text })
                press("Open Accessibility")
                press("Still blocked?")
                help(false)
                press("Open App info")
                assertEquals(1, view.descendants().count { it is GalaxyGuideView })
                assertEquals(listOf("skip", "access", "access", "info", "access", "guide", "info"), taps)
            }
        }
    }

    @Test fun stockGuideStillUsesVideoOnlyForRestrictedSettings() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = SetupView(context, true, {}, {}, {})
            assertTrue(view.descendants().none { it is GalaxyGuideView || it is VideoView })
            view.showAccessHelp(false, {}, {})
            assertEquals(1, view.descendants().count { it is VideoView })
            view.showAccessHelp(true, {}, {})
            assertTrue(view.descendants().none { it is VideoView })
        }
    }

    @Test fun homeCreditLinksOriginalRepository() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            var opened: Intent? = null
            val host = object : ContextWrapper(context) {
                override fun startActivity(intent: Intent) { opened = intent }
            }
            val credit = HomeView(host, {}, {}).descendants().filterIsInstance<TextView>()
                .single { it.text.toString() == context.getText(R.string.home_credit).toString() }
            val text = credit.text as Spanned
            val link = credit.urls.single()
            assertEquals("Joyride by fun.inc", text.toString().substring(text.getSpanStart(link), text.getSpanEnd(link)))
            assertTrue(credit.movementMethod is LinkMovementMethod)
            link.onClick(credit)
            assertEquals(Intent.ACTION_VIEW, opened?.action)
            assertEquals("https://github.com/fundotinc/joyride", opened?.dataString)
        }
    }

    @Test fun quickSettingsTileIsDiscoverableAndSystemProtected() {
        val query = Intent(TileService.ACTION_QS_TILE).setPackage(context.packageName)
        val service = context.packageManager.queryIntentServices(query, PackageManager.GET_META_DATA).single().serviceInfo
        assertTrue(service.metaData.getBoolean(TileService.META_DATA_TOGGLEABLE_TILE))
        assertEquals(StartTile::class.java.name, service.name)
        assertTrue(service.exported)
        assertEquals(android.Manifest.permission.BIND_QUICK_SETTINGS_TILE, service.permission)
        val start = StartWidget.startIntent(context)
        assertTrue(start.isActivity)
        assertTrue(start.isImmutable)
    }

    @Test fun liveWidgetIsInvisibleAndInertUntilJoyReturns() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val idle = StartWidget.views(context, live = false)
            val live = StartWidget.views(context, live = true)
            val widget = idle.apply(context, FrameLayout(context))
            fun checkIdle() {
                assertEquals(View.VISIBLE, widget.visibility)
                assertEquals("Start Joyride", widget.contentDescription)
                assertTrue(widget.hasOnClickListeners())
            }
            checkIdle()
            live.reapply(context, widget)
            assertEquals(View.INVISIBLE, widget.visibility)
            assertNull(widget.contentDescription)
            assertFalse(widget.hasOnClickListeners())
            assertFalse(widget.performClick())
            idle.reapply(context, widget)
            checkIdle()
        }
    }

    @Test fun widgetOfferAppearsAtMostOnceAndSkipsExistingWidgets() {
        setup.edit().remove("widget_offer").commit()
        val manager = AppWidgetManager.getInstance(context)
        val provider = android.content.ComponentName(context, StartWidget::class.java)
        assertFalse(StartWidget.takeOffer(context, setup))
        StartWidget.sessionCompleted(context)
        assertEquals(
            manager.isRequestPinAppWidgetSupported && manager.getAppWidgetIds(provider).isEmpty(),
            StartWidget.takeOffer(context, setup)
        )
        StartWidget.sessionCompleted(context)
        assertFalse(StartWidget.takeOffer(context, setup))
    }

    @Test fun menuShowsSettingsAndAbout() {
        assumeFalse(SkydiveWindows.instance != null)
        setup.edit().putBoolean("welcomed", true).putBoolean("finished", true).commit()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { a ->
                val anchor = a.controls().singleOrNull { it.contentDescription == "More options" } ?: return@onActivity
                assertTrue(anchor.performClick())
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                val list = WindowInspector.getGlobalWindowViews().asSequence()
                    .flatMap { it.descendants() }.filterIsInstance<ListView>().single { it.isShown }
                val labels = (0 until list.count).map { (list.getItemAtPosition(it) as MenuItem).title }
                assertTrue("Settings" in labels)
                assertTrue("About" in labels)
            }
        }
    }
}
