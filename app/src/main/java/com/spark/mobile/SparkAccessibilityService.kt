package com.spark.mobile

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

data class UiElement(
    val id: Int,
    val label: String,
    val cx: Int,
    val cy: Int,
    val clickable: Boolean,
    val editable: Boolean
)

data class ScreenSnapshot(
    val packageName: String,
    val width: Int,
    val height: Int,
    val elements: List<UiElement>,
    val summary: String
)

class SparkAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: SparkAccessibilityService? = null
            private set

        @Volatile
        var currentPackage: String = "unknown"
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.packageName?.toString()?.let { currentPackage = it }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun observeScreen(): ScreenSnapshot {
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        val root = rootInActiveWindow
        val list = mutableListOf<UiElement>()

        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || list.size >= 45) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val validBounds = rect.width() > 4 && rect.height() > 4 &&
                rect.right > 0 && rect.bottom > 0 && rect.left < w && rect.top < h

            val txt = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.substringAfterLast("/")?.trim().orEmpty()
            val label = when {
                txt.isNotEmpty() -> txt
                desc.isNotEmpty() -> desc
                viewId.isNotEmpty() -> viewId
                else -> ""
            }
            val clickable = node.isClickable
            val editable = node.isEditable

            if (validBounds && (label.isNotEmpty() || clickable || editable)) {
                list += UiElement(
                    id = list.size + 1,
                    label = if (label.isNotEmpty()) label.take(60) else "<${node.className?.toString()?.substringAfterLast('.') ?: "View"}>",
                    cx = rect.centerX().coerceIn(0, w),
                    cy = rect.centerY().coerceIn(0, h),
                    clickable = clickable || editable,
                    editable = editable
                )
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i))
            }
        }

        walk(root)
        val pkg = root?.packageName?.toString() ?: currentPackage
        val lines = buildString {
            appendLine("App: $pkg | Screen: ${w}x${h}")
            list.forEach { el ->
                val tag = when {
                    el.editable -> "[INPUT]"
                    el.clickable -> "[TAP]"
                    else -> "[TXT]"
                }
                appendLine("[${el.id}] $tag ${el.label} @(${el.cx},${el.cy})")
            }
        }
        return ScreenSnapshot(pkg, w, h, list, lines.trim())
    }

    fun tap(x: Int, y: Int) {
        val p = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(p, 0L, 60L)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Long = 280L) {
        val p = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(p, 0L, ms.coerceIn(100L, 1200L))
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val target = focused ?: findFirstEditable(root) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            findFirstEditable(node.getChild(i))?.let { return it }
        }
        return null
    }

    fun pressBack() = performGlobalAction(GLOBAL_ACTION_BACK)
    fun pressHome() = performGlobalAction(GLOBAL_ACTION_HOME)

    fun openApp(packageName: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        return true
    }
}
