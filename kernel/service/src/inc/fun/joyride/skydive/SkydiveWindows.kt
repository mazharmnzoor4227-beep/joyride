package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Rect
import android.os.PowerManager
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.accessibility.*
import android.view.inputmethod.EditorInfo
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.StartWidget
import org.json.JSONArray
import org.json.JSONObject

class SkydiveWindows : AccessibilityService() {
    companion object {
        var instance: SkydiveWindows? = null
            private set
    }
    override fun onServiceConnected() {
        instance = this
        // Restore Joy if Android killed the previous process before the session could end.
        StartWidget.refresh(this)
        MainActivity.update()
    }
    override fun onUnbind(intent: Intent): Boolean {
        dismissEndAlert()
        binding = null
        instance = null
        SkydiveForeground.active?.end()
        MainActivity.update()
        return super.onUnbind(intent)
    }
    override fun onInterrupt() { SkydiveForeground.active?.end() }
    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val active = SkydiveForeground.active ?: return
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) active.interruptInput()
        active.observe()
    }

    // The non-interactive pill outlives the foreground session.
    private var endAlert: View? = null

    internal fun dismissEndAlert() {
        val banner = endAlert ?: return
        endAlert = null
        if (banner.parent != null) getSystemService(WindowManager::class.java)?.removeViewImmediate(banner)
    }

    internal fun keepEndPill(pill: View, durationMs: Long) {
        dismissEndAlert()
        endAlert = pill
        pill.postDelayed({ if (endAlert === pill) dismissEndAlert() }, durationMs)
    }

    // Some editors offer an Android input connection without exposing a view tree.
    // A new input session retires old pictures, even for two fields in the same window.
    class Binding(val window: Int, val app: String) {
        fun matches(id: Int, pkg: String?, type: Int) =
            window == id && app.isNotBlank() && app == pkg &&
                type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT && !SkydiveEditor.sensitive(type)
    }
    private var binding: Binding? = null

    internal fun clearBinding() { binding = null }

    override fun onCreateInputMethod() = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            val active = SkydiveForeground.active ?: return
            val window = windows.firstOrNull { it.isFocused }
            binding = if (window != null && window.isActive && attribute.packageName != null)
                Binding(window.id, attribute.packageName) else null
            active.observe()
        }
        override fun onFinishInput() {
            super.onFinishInput()
            binding = null
            SkydiveForeground.active?.observe()
        }
    }

    data class Target(val id: Int, val app: String, val keyboard: Int?, val editor: AccessibilityNodeInfo?,
                      val input: Binding? = null)

    data class UiNode(
        val id: Int,
        val text: String,
        val desc: String,
        val resId: String,
        val cls: String,
        val cx: Int,
        val cy: Int,
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val focused: Boolean,
        val node: AccessibilityNodeInfo
    ) {
        val primaryLabel: String
            get() = text.ifEmpty { desc }

        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            if (text.isNotEmpty()) put("text", text)
            if (desc.isNotEmpty() && desc != text) put("desc", desc)
            if (resId.isNotEmpty()) put("res", resId)
            if (cls.isNotEmpty()) put("cls", cls)
            put("center", JSONArray().put(cx).put(cy))
            put("bounds", JSONArray().put(x1).put(y1).put(x2).put(y2))
            if (clickable) put("clickable", true)
            if (editable) put("editable", true)
            if (scrollable) put("scrollable", true)
            if (focused) put("focused", true)
        }
    }

    data class ScreenSnapshot(
        val app: String,
        val focusedEditable: Boolean,
        val focusedText: String,
        val nodes: List<UiNode>,
        val treeHash: Long
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("current_app", app)
            put("focused_editable", focusedEditable)
            if (focusedText.isNotEmpty()) put("focused_text", focusedText)
            put("element_count", nodes.size)
            val arr = JSONArray()
            nodes.forEach { arr.put(it.toJson()) }
            put("nodes", arr)
        }
    }

    fun foregroundPackage(): String? {
        if (instance !== this) return null
        val all = windows
        val win = all.firstOrNull {
            it.isFocused && it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
        } ?: all.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root != null }
        return win?.root?.packageName?.toString()
            ?: rootInActiveWindow?.packageName?.toString()
            ?: target()?.app
    }

    fun target(): Target? {
        if (instance !== this || getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked ||
            !getSystemService(PowerManager::class.java)!!.isInteractive) return null
        val all = windows
        val focused = all.firstOrNull {
            it.isFocused && it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
        } ?: all.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?: return null
        if (focused.displayId != 0) return null
        if (binding?.window != focused.id) binding = null
        val root = focused.root ?: if (focused.type == AccessibilityWindowInfo.TYPE_APPLICATION) rootInActiveWindow else null
        // A system window must identify itself through its tree, never a stale editor binding.
        if (focused.type != AccessibilityWindowInfo.TYPE_APPLICATION && root == null) return null
        val input = if (root == null) {
            val bound = binding ?: return null
            val ime = inputMethod ?: return null
            val info = ime.currentInputEditorInfo ?: return null
            if (!focused.isActive || !ime.currentInputStarted || ime.currentInputConnection == null ||
                !bound.matches(focused.id, info.packageName, info.inputType)) return null
            bound
        } else null
        val pkg = root?.packageName?.toString() ?: input?.app ?: return null
        if (pkg == packageName || !navigationAllowed(focused.type, pkg, root)) return null
        val field = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (field != null && (field.isPassword || SkydiveEditor.sensitive(field.inputType))) return null
        return Target(focused.id, pkg, all.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.id,
            field?.takeIf { it.isEditable }, input)
    }

    private fun hasClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable) return true
        var p = node.parent
        var depth = 0
        while (p != null && depth < 2) {
            if (p.isClickable) return true
            p = p.parent
            depth++
        }
        return false
    }

    /**
     * Captures a full privacy-safe Accessibility node snapshot of the current allowed window
     * with normalized [0..1000] bounds and centers.
     */
    fun inspectScreen(screen: Rect): ScreenSnapshot {
        val current = target() ?: return ScreenSnapshot(
            app = foregroundPackage() ?: "restricted_or_locked",
            focusedEditable = false,
            focusedText = "",
            nodes = emptyList(),
            treeHash = 0L
        )
        val focusedField = current.editor
        val focusedText = if (focusedField != null && !focusedField.isShowingHintText) {
            focusedField.text?.toString().orEmpty().take(120)
        } else ""

        val winRoot = windows.firstOrNull { it.id == current.id }?.root
            ?: rootInActiveWindow?.takeIf { it.packageName?.toString() == current.app }
            ?: return ScreenSnapshot(current.app, current.editor != null || current.input != null, focusedText, emptyList(), current.app.hashCode().toLong())

        val sw = screen.width().coerceAtLeast(1)
        val sh = screen.height().coerceAtLeast(1)
        val items = mutableListOf<UiNode>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(winRoot)
        val bounds = Rect()
        var visited = 0
        var hash = current.app.hashCode().toLong()

        while (queue.isNotEmpty() && visited < 500 && items.size < 55) {
            val node = queue.removeFirst()
            visited++
            if (node.isPassword || SkydiveEditor.sensitive(node.inputType)) continue

            if (node.isVisibleToUser) {
                val text = (if (node.isShowingHintText) "" else node.text?.toString()).orEmpty()
                    .trim().replace(Regex("\\s+"), " ").take(64)
                val desc = (node.contentDescription ?: node.hintText)?.toString().orEmpty()
                    .trim().replace(Regex("\\s+"), " ").take(64)
                val resId = node.viewIdResourceName?.substringAfter('/')?.take(40).orEmpty()
                val cls = node.className?.toString()?.substringAfterLast('.')?.take(24).orEmpty()
                val isClick = hasClickableAncestor(node)
                val isEdit = node.isEditable
                val isScroll = node.isScrollable

                val meaningful = isEdit || text.isNotEmpty() || desc.isNotEmpty() ||
                    (isClick && resId.isNotEmpty())
                if (meaningful) {
                    node.getBoundsInScreen(bounds)
                    if (bounds.width() > 6 && bounds.height() > 6 && Rect.intersects(bounds, screen)) {
                        val x1 = ((bounds.left.toFloat() / sw) * 1000f).toInt().coerceIn(0, 1000)
                        val y1 = ((bounds.top.toFloat() / sh) * 1000f).toInt().coerceIn(0, 1000)
                        val x2 = ((bounds.right.toFloat() / sw) * 1000f).toInt().coerceIn(0, 1000)
                        val y2 = ((bounds.bottom.toFloat() / sh) * 1000f).toInt().coerceIn(0, 1000)
                        val cx = ((bounds.centerX().toFloat() / sw) * 1000f).toInt().coerceIn(0, 1000)
                        val cy = ((bounds.centerY().toFloat() / sh) * 1000f).toInt().coerceIn(0, 1000)
                        val idx = items.size
                        items.add(
                            UiNode(
                                id = idx,
                                text = text,
                                desc = desc,
                                resId = resId,
                                cls = cls,
                                cx = cx,
                                cy = cy,
                                x1 = x1,
                                y1 = y1,
                                x2 = x2,
                                y2 = y2,
                                clickable = isClick,
                                editable = isEdit,
                                scrollable = isScroll,
                                focused = node.isFocused,
                                node = node
                            )
                        )
                        hash = hash * 31L + text.hashCode() + desc.hashCode() + cx * 17L + cy
                    }
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
        }
        return ScreenSnapshot(
            app = current.app,
            focusedEditable = current.editor != null || current.input != null,
            focusedText = focusedText,
            nodes = items,
            treeHash = hash
        )
    }

    fun screenSummary(screen: Rect): JSONObject = inspectScreen(screen).toJson()
}

// Match specific panel contents because System UI also owns confirmation dialogs.
private val systemPanelIds = listOf(
    "notification_stack_scroller", "qs_panel", "quick_settings_panel",
    "volume_panel_expand_view_contents"
)

private fun AccessibilityNodeInfo.isNavigationPanel(): Boolean {
    if (systemPanelIds.any { findAccessibilityNodeInfosByViewId("com.android.systemui:id/$it").isNotEmpty() })
        return true

    // Compose exposes VolumePanel on a virtual node that Android's ID search can miss.
    // Look only near the root so unrelated dialogs never require a full tree walk.
    val pending = ArrayDeque<AccessibilityNodeInfo>()
    pending.add(this)
    var remaining = 24
    while (pending.isNotEmpty()) {
        val node = pending.removeFirst()
        if (node.viewIdResourceName == "com.android.systemui:id/VolumePanel") return true
        for (i in 0 until minOf(node.childCount, remaining)) {
            remaining--
            node.getChild(i)?.let(pending::addLast)
        }
    }
    return false
}

internal fun navigationAllowed(type: Int, pkg: String, root: AccessibilityNodeInfo?): Boolean {
    if (type != AccessibilityWindowInfo.TYPE_APPLICATION && type != AccessibilityWindowInfo.TYPE_SYSTEM) return false
    return when (pkg) {
        "com.android.systemui" -> root?.isNavigationPanel() == true
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller" -> false
        else -> type == AccessibilityWindowInfo.TYPE_APPLICATION
    }
}
