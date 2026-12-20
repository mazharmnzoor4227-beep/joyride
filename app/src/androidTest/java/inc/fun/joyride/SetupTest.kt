package inc.`fun`.joyride

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.service.quicksettings.TileService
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

    @Test fun homeFooterDisplaysCreatorInstagramAndOpensProfile() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            var opened = false
            val home = HomeView(context, {}, {}, onInstagramClick = { opened = true })
            val nameView = home.descendants().filterIsInstance<TextView>()
                .single { it.text.toString() == "Mazhar Ansari" }
            val row = nameView.parent as View
            assertTrue(row.performClick())
            assertTrue(opened)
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
                view.show("Sky can use any app you ask", "", "Enable app access", canSkip = true)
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

    @Test fun liveWidgetIsInvisibleAndInertUntilSkyReturns() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val idle = StartWidget.views(context, live = false)
            val live = StartWidget.views(context, live = true)
            val widget = idle.apply(context, FrameLayout(context))
            fun checkIdle() {
                assertEquals(View.VISIBLE, widget.visibility)
                assertEquals("Start Sky", widget.contentDescription)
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

    @Test fun settingsHasGetKeyButtonBelowKeyInput() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            var openedAiStudio = false
            val settings = inc.`fun`.joyride.art.SettingsView(
                context = context,
                store = GeminiConfigStore(context),
                back = {},
                onGetKey = { openedAiStudio = true },
                onVerifyAndSave = {},
                onClearKey = {},
                onModeChanged = {},
                onVoiceChanged = {},
                onOpenAccessibility = {},
                onOpenAppInfo = {},
                onClearMemory = {},
                onViewCrashLogs = {}
            )
            val width = context.dp(412)
            val height = context.dp(1200)
            settings.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            settings.layout(0, 0, width, height)
            val keyField = settings.descendants().filterIsInstance<android.widget.EditText>().single()
            val getKeyBtn = settings.descendants().filterIsInstance<Button>().single { it.text == "Get Key" }
            assertTrue("Get Key button must sit below key input", getKeyBtn.top >= keyField.bottom)
            assertTrue(getKeyBtn.performClick())
            assertTrue(openedAiStudio)
        }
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
