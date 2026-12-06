package com.myassistant.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * The "hands" of Teju: reads what's on screen, taps, swipes and types.
 * Turned on by the user in Settings > Accessibility.
 */
class PhoneControlService : AccessibilityService() {

    companion object {
        @Volatile var instance: PhoneControlService? = null
    }

    enum class Match { EXACT, START, CONTAINS }

    /** Last app that came to the front (ignores keyboard, system UI and Teju itself). */
    var lastPackage: String = ""
        private set

    override fun onServiceConnected() { instance = this }
    override fun onUnbind(intent: Intent?): Boolean { instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val p = event.packageName?.toString() ?: return
        if (p != packageName && p != "com.android.systemui" && !p.contains("inputmethod") && !p.contains("keyboard"))
            lastPackage = p
    }

    /** Package of the app on screen right now. */
    fun foreground(): String {
        val p = rootInActiveWindow?.packageName?.toString()
        return if (p == null || p == packageName || p == "com.android.systemui") lastPackage else p
    }

    // ---------- finding things on screen ----------

    private fun roots(): List<AccessibilityNodeInfo> {
        val list = mutableListOf<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { list += it }
        try {
            for (w in windows) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val r = w.root ?: continue
                if (list.none { it == r }) list += r
            }
        } catch (_: Exception) {}
        return list
    }

    fun labelsOf(n: AccessibilityNodeInfo): List<String> = listOfNotNull(
        n.text?.toString(), n.contentDescription?.toString(), n.hintText?.toString()
    ).map { it.trim() }.filter { it.isNotEmpty() }

    fun findAll(limit: Int = 50, pred: (AccessibilityNodeInfo) -> Boolean): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        for (root in roots()) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var seen = 0
            while (queue.isNotEmpty() && seen < 5000) {
                val n = queue.removeFirst()
                seen++
                try {
                    if (pred(n)) { out += n; if (out.size >= limit) return out }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                } catch (_: Exception) {}
            }
        }
        return out
    }

    private fun matches(n: AccessibilityNodeInfo, label: String, match: Match): Boolean {
        val l = label.lowercase()
        return labelsOf(n).any {
            val s = it.lowercase()
            when (match) {
                Match.EXACT -> s == l
                Match.START -> s.startsWith(l)
                Match.CONTAINS -> s.contains(l)
            }
        }
    }

    /** First node whose text/description matches one of [labels] (checked in order). */
    fun find(labels: Array<out String>, match: Match, allowEditable: Boolean = false): AccessibilityNodeInfo? {
        for (label in labels) {
            if (label.isBlank()) continue
            val hit = findAll(1) { n -> (allowEditable || !n.isEditable) && n.isVisibleToUser && matches(n, label, match) }
                .firstOrNull()
            if (hit != null) return hit
        }
        return null
    }

    fun findEditable(): AccessibilityNodeInfo? {
        val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) return focused
        return findAll(1) { it.isEditable && it.isVisibleToUser }.firstOrNull()
    }

    fun screenText(max: Int = 600): String {
        val parts = LinkedHashSet<String>()
        findAll(400) { it.isVisibleToUser && (it.text != null || it.contentDescription != null) }
            .forEach { n -> labelsOf(n).firstOrNull()?.let { parts += it } }
        return parts.joinToString(". ").take(max)
    }

    // ---------- acting ----------

    /** Clicks the node (or its nearest clickable parent); falls back to tapping its centre. */
    fun click(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        while (n != null && !n.isClickable) n = n.parent
        if (n?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return true
        return tapNode(node)
    }

    fun tapNode(node: AccessibilityNodeInfo): Boolean {
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return false
        return tap(r.exactCenterX(), r.exactCenterY())
    }

    fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun gesture(vararg strokes: GestureDescription.StrokeDescription): Boolean {
        val b = GestureDescription.Builder()
        strokes.forEach { b.addStroke(it) }
        return dispatchGesture(b.build(), null, null)
    }

    fun tap(x: Float, y: Float): Boolean {
        val p = Path().apply { moveTo(x, y) }
        return gesture(GestureDescription.StrokeDescription(p, 0, 60))
    }

    fun doubleTap(x: Float, y: Float): Boolean {
        val p = Path().apply { moveTo(x, y) }
        return gesture(
            GestureDescription.StrokeDescription(p, 0, 50),
            GestureDescription.StrokeDescription(p, 150, 50),
        )
    }

    fun longPress(x: Float, y: Float): Boolean {
        val p = Path().apply { moveTo(x, y) }
        return gesture(GestureDescription.StrokeDescription(p, 0, 800))
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long = 300): Boolean {
        val p = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        return gesture(GestureDescription.StrokeDescription(p, 0, ms))
    }

    /** next = finger moves up (next reel / scroll down the page). */
    fun swipeVertical(next: Boolean): Boolean {
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val h = dm.heightPixels.toFloat()
        return if (next) swipe(x, h * 0.75f, x, h * 0.25f, 250) else swipe(x, h * 0.25f, x, h * 0.75f, 250)
    }

    fun tapCenter(): Boolean {
        val dm = resources.displayMetrics
        return tap(dm.widthPixels / 2f, dm.heightPixels * 0.45f)
    }

    fun doubleTapCenter(): Boolean {
        val dm = resources.displayMetrics
        return doubleTap(dm.widthPixels / 2f, dm.heightPixels * 0.45f)
    }
}
