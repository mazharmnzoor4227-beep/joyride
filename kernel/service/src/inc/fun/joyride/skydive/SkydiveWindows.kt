package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Rect
import android.os.PowerManager
import android.os.SystemClock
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
    @Volatile private var humanTouching = false
    @Volatile private var humanTouchStartMs = 0L
    @Volatile var lastHumanEventMs = 0L
        private set
    @Volatile private var injectingGesture = false
    @Volatile private var lastGestureEndedMs = 0L

    internal fun setInjectingGesture(active: Boolean) {
        injectingGesture = active
        if (!active) lastGestureEndedMs = SystemClock.uptimeMillis()
    }

    internal fun isHumanTouchActive(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (!humanTouching) return false
        if (nowMs - humanTouchStartMs > 900L) {
            humanTouching = false
            return false
        }
        return true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        try {
            val active = SkydiveForeground.active ?: return
            val now = SystemClock.uptimeMillis()
            val fromOwnGesture = injectingGesture || (now - lastGestureEndedMs < 140L)
            if (!fromOwnGesture) {
                when (event.eventType) {
                    AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> {
                        humanTouching = true
                        humanTouchStartMs = now
                        lastHumanEventMs = now
                        active.interruptInput()
                    }
                    AccessibilityEvent.TYPE_TOUCH_INTERACTION_END -> {
                        humanTouching = false
                        lastHumanEventMs = now
                    }
                    AccessibilityEvent.TYPE_VIEW_CLICKED,
                    AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                        lastHumanEventMs = now
                    }
                }
            }
            active.observe()
        } catch (_: Throwable) {
            // WhatsApp and other large lists can emit stale-node events during switches.
        }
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
        val checked: Boolean = false,
        val selected: Boolean = false,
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
            if (checked) put("checked", true)
            if (selected) put("selected", true)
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
        return try {
            val all = windows
            val win = all.firstOrNull {
                it.isFocused && it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                    it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
            } ?: all.firstOrNull {
                it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    runCatching { it.root }.getOrNull() != null
            }
            runCatching { win?.root?.packageName?.toString() }.getOrNull()
                ?: runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
                ?: target()?.app
        } catch (_: Throwable) {
            runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        }
    }

    fun isSensitiveNow(): Boolean {
        return try {
            val fields = ArrayList<SensitiveScreen.Field>()
            val labels = ArrayList<String>()
            val roots = ArrayList<AccessibilityNodeInfo>()
            runCatching { windows }.getOrNull()?.forEach { win ->
                runCatching { win.root }.getOrNull()?.let(roots::add)
            }
            if (roots.isEmpty()) runCatching { rootInActiveWindow }.getOrNull()?.let(roots::add)
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            roots.forEach { queue.addLast(it) }
            var visited = 0
            while (queue.isNotEmpty() && visited < 400) {
                val node = queue.removeFirst()
                visited++
                try {
                    if (node.isVisibleToUser) {
                        val hint = (node.hintText ?: node.contentDescription)?.toString().orEmpty()
                        val desc = node.contentDescription?.toString().orEmpty()
                        val text = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
                        if (text.isNotBlank()) labels.add(text.take(48))
                        if (hint.isNotBlank()) labels.add(hint.take(48))
                        if (node.isEditable || node.isPassword) {
                            fields.add(
                                SensitiveScreen.Field(
                                    password = node.isPassword,
                                    inputType = node.inputType,
                                    hint = hint,
                                    description = desc,
                                    resourceId = node.viewIdResourceName.orEmpty(),
                                    maxLength = node.maxTextLength,
                                    visible = true
                                )
                            )
                        }
                    }
                    for (i in 0 until node.childCount) {
                        node.getChild(i)?.let(queue::addLast)
                    }
                } catch (_: Throwable) {
                    continue
                }
            }
            SensitiveScreen.isSensitive(fields, labels)
        } catch (_: Throwable) {
            false
        }
    }

    fun target(): Target? {
        return try {
            targetUnsafe()
        } catch (_: Throwable) {
            null
        }
    }

    private fun targetUnsafe(): Target? {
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
        val field = runCatching { root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        val passwordFocused = field != null && runCatching {
            field.isPassword || SkydiveEditor.sensitive(field.inputType)
        }.getOrDefault(false)
        if (passwordFocused) return null
        return Target(focused.id, pkg, all.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.id,
            field?.takeIf { runCatching { it.isEditable }.getOrDefault(false) }, input)
    }

    private fun hasClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        return try {
            if (node.isClickable) return true
            var p = node.parent
            var depth = 0
            while (p != null && depth < 2) {
                if (p.isClickable) return true
                p = p.parent
                depth++
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    /** Aggregates brief visible labels from direct descendants when a clickable wrapper lacks text. */
    private fun extractDescendantLabel(node: AccessibilityNodeInfo): String {
        val parts = ArrayList<String>(3)
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        val childCount = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until minOf(childCount, 8)) {
            runCatching { node.getChild(i) }.getOrNull()?.let(stack::addLast)
        }
        var steps = 0
        while (stack.isNotEmpty() && steps < 18 && parts.size < 3) {
            val child = stack.removeFirst()
            steps++
            if (child.isPassword || SkydiveEditor.sensitive(child.inputType)) continue
            val t = (if (child.isShowingHintText) "" else child.text?.toString()).orEmpty()
                .trim().replace(Regex("\\s+"), " ")
            val d = (child.contentDescription ?: child.hintText)?.toString().orEmpty()
                .trim().replace(Regex("\\s+"), " ")
            val piece = t.ifEmpty { d }
            if (piece.isNotEmpty() && piece !in parts) {
                parts.add(piece.take(40))
            } else {
                val nested = runCatching { child.childCount }.getOrDefault(0)
                for (i in 0 until minOf(nested, 6)) {
                    runCatching { child.getChild(i) }.getOrNull()?.let(stack::addLast)
                }
            }
        }
        return parts.joinToString(" · ").take(64)
    }

    /**
     * Captures a full privacy-safe, spatially deduplicated Accessibility node snapshot across
     * the foreground window (and companion popups/sheets) with normalized [0..1000] bounds/centers.
     */
    fun inspectScreen(screen: Rect): ScreenSnapshot {
        return try {
            inspectScreenUnsafe(screen)
        } catch (_: Throwable) {
            ScreenSnapshot(
                app = foregroundPackage() ?: "unknown",
                focusedEditable = false,
                focusedText = "",
                nodes = emptyList(),
                treeHash = 0L
            )
        }
    }

    private fun inspectScreenUnsafe(screen: Rect): ScreenSnapshot {
        if (isSensitiveNow()) {
            return ScreenSnapshot(
                app = foregroundPackage() ?: "sensitive",
                focusedEditable = false,
                focusedText = "",
                nodes = emptyList(),
                treeHash = 1L
            )
        }
        val current = target() ?: return inspectFallback(screen)
        val focusedField = current.editor
        val focusedText = if (focusedField != null && runCatching { !focusedField.isShowingHintText }.getOrDefault(false)) {
            runCatching { focusedField.text?.toString().orEmpty().take(120) }.getOrDefault("")
        } else ""

        // Gather main target window plus any visible companion popups/sheets from the same package.
        val roots = ArrayList<AccessibilityNodeInfo>(3)
        runCatching { windows }.getOrNull()?.filter { win ->
            runCatching {
                win.displayId == 0 &&
                    win.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                    win.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                    win.root != null &&
                    (win.id == current.id || win.root?.packageName?.toString() == current.app) &&
                    navigationAllowed(win.type, win.root?.packageName?.toString().orEmpty(), win.root)
            }.getOrDefault(false)
        }?.sortedByDescending { if (it.id == current.id || it.isFocused) 1 else 0 }
            ?.mapNotNullTo(roots) { runCatching { it.root }.getOrNull() }

        if (roots.isEmpty()) {
            runCatching { rootInActiveWindow }.getOrNull()
                ?.takeIf { it.packageName?.toString() == current.app }?.let(roots::add)
        }
        if (roots.isEmpty()) {
            return ScreenSnapshot(
                current.app,
                current.editor != null || current.input != null,
                focusedText,
                emptyList(),
                current.app.hashCode().toLong()
            )
        }
        return inspectFromRoots(screen, current, roots, focusedText)
    }

    private fun inspectFallback(screen: Rect): ScreenSnapshot {
        val pkg = foregroundPackage() ?: "unknown"
        val root = runCatching { rootInActiveWindow }.getOrNull()
        if (root == null || pkg == packageName) {
            return ScreenSnapshot(pkg, false, "", emptyList(), pkg.hashCode().toLong())
        }
        return try {
            inspectFromRoots(screen, Target(0, pkg, null, null, null), listOf(root), "")
        } catch (_: Throwable) {
            ScreenSnapshot(pkg, false, "", emptyList(), pkg.hashCode().toLong())
        }
    }

    private fun inspectFromRoots(
        screen: Rect,
        current: Target,
        roots: List<AccessibilityNodeInfo>,
        focusedText: String
    ): ScreenSnapshot {
        val sw = screen.width().coerceAtLeast(1)
        val sh = screen.height().coerceAtLeast(1)
        val rawItems = mutableListOf<UiNode>()
        val rawBoxes = mutableListOf<ScreenAnnotator.MarkBox>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        roots.forEach { queue.addLast(it) }
        val bounds = Rect()
        val clipped = Rect()
        var visited = 0

        while (queue.isNotEmpty() && visited < 2400 && rawItems.size < 180) {
            val node = queue.removeFirst()
            visited++
            try {
                if (node.isPassword || SkydiveEditor.sensitive(node.inputType)) continue

                if (node.isVisibleToUser) {
                    var text = (if (node.isShowingHintText) "" else node.text?.toString()).orEmpty()
                        .trim().replace(Regex("\\s+"), " ").take(64)
                    val desc = (node.contentDescription ?: node.hintText)?.toString().orEmpty()
                        .trim().replace(Regex("\\s+"), " ").take(64)
                    val resId = node.viewIdResourceName?.substringAfter('/')?.take(40).orEmpty()
                    val cls = node.className?.toString()?.substringAfterLast('.')?.take(24).orEmpty()
                    val ownClick = node.isClickable || node.isLongClickable
                    val isClick = ownClick || hasClickableAncestor(node)
                    val isEdit = node.isEditable
                    val isScroll = node.isScrollable

                    node.getBoundsInScreen(bounds)
                    val onScreen = clipped.setIntersect(bounds, screen) && clipped.width() >= 8 && clipped.height() >= 8
                    if (onScreen) {
                        val isHugeWrapper = clipped.width() > sw * 0.90f && clipped.height() > sh * 0.72f
                        if (ownClick && text.isEmpty() && desc.isEmpty() && !isHugeWrapper) {
                            text = extractDescendantLabel(node)
                        }

                        val hasLabel = text.isNotEmpty() || desc.isNotEmpty()
                        val meaningful = isEdit ||
                            hasLabel ||
                            (ownClick && !isHugeWrapper) ||
                            (isClick && resId.isNotEmpty() && !isHugeWrapper) ||
                            (isScroll && clipped.height() > sh * 0.2f)

                        if (meaningful && (!isHugeWrapper || isEdit || isScroll)) {
                            val x1 = (((clipped.left - screen.left).toFloat() / sw) * 1000f).toInt().coerceIn(0, 1000)
                            val y1 = (((clipped.top - screen.top).toFloat() / sh) * 1000f).toInt().coerceIn(0, 1000)
                            val x2 = (((clipped.right - screen.left).toFloat() / sw) * 1000f).toInt().coerceIn(0, 1000)
                            val y2 = (((clipped.bottom - screen.top).toFloat() / sh) * 1000f).toInt().coerceIn(0, 1000)
                            val cx = (((clipped.centerX() - screen.left).toFloat() / sw) * 1000f).toInt().coerceIn(0, 1000)
                            val cy = (((clipped.centerY() - screen.top).toFloat() / sh) * 1000f).toInt().coerceIn(0, 1000)
                            val rawIdx = rawItems.size
                            rawItems.add(
                                UiNode(
                                    id = rawIdx,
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
                                    clickable = isClick && !isHugeWrapper,
                                    editable = isEdit,
                                    scrollable = isScroll,
                                    focused = node.isFocused,
                                    checked = node.isChecked,
                                    selected = node.isSelected,
                                    node = node
                                )
                            )
                            rawBoxes.add(
                                ScreenAnnotator.MarkBox(
                                    id = rawIdx,
                                    x1 = x1,
                                    y1 = y1,
                                    x2 = x2,
                                    y2 = y2,
                                    interactive = (isClick && !isHugeWrapper) || isEdit,
                                    hasLabel = hasLabel || resId.isNotEmpty()
                                )
                            )
                        }
                    }
                }
                val childCount = runCatching { node.childCount }.getOrDefault(0)
                for (i in 0 until childCount) {
                    runCatching { node.getChild(i) }.getOrNull()?.let(queue::addLast)
                }
            } catch (_: Throwable) {
                continue
            }
        }

        val keptBoxes = ScreenAnnotator.deduplicate(rawBoxes).take(85)
        val items = ArrayList<UiNode>(keptBoxes.size)
        var hash = current.app.hashCode().toLong()
        keptBoxes.forEachIndexed { newIdx, box ->
            val orig = rawItems[box.id]
            items.add(orig.copy(id = newIdx))
            hash = hash * 31L + orig.text.hashCode() + orig.desc.hashCode() + orig.cx * 17L + orig.cy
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
