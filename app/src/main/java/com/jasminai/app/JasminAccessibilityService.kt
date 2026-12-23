
package com.jasminai.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.os.Bundle

class JasminAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: JasminAccessibilityService? = null

        @Volatile
        var lastScreenText: String = ""
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.packageName?.toString() == packageName) {
            lastScreenText = ""
            return
        }

        try {
            val text = StringBuilder()
            val root = rootInActiveWindow

            if (root != null) {
                collectText(root, text)
            }

            if (text.isEmpty()) {
                event.text.forEach {
                    text.append(it).append("\n")
                }
            }

            lastScreenText = text.toString().trim().take(12000)
        } catch (_: Exception) {
        }
    }

    private fun collectText(
        node: AccessibilityNodeInfo,
        output: StringBuilder
    ) {
        node.text?.toString()?.let {
            if (it.isNotBlank()) output.append(it).append("\n")
        }

        node.contentDescription?.toString()?.let {
            if (it.isNotBlank()) output.append(it).append("\n")
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectText(child, output)
        }
    }


    fun launchJasminVoice(): Boolean {
        return try {
            val intent = android.content.Intent(
                this,
                MainActivity::class.java
            ).apply {
                flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(JasminWakeService.EXTRA_START_VOICE, true)
            }
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun readScreen(): String {
        return try {
            val root = rootInActiveWindow
                ?: return "স্ক্রিনের কোনো তথ্য পাওয়া যায়নি।"
            val output = StringBuilder()
            collectText(root, output)
            val current = output.toString().trim().take(12000)
            lastScreenText = current
            current.ifBlank { "স্ক্রিনের কোনো তথ্য পাওয়া যায়নি।" }
        } catch (_: Exception) {
            "স্ক্রিনের কোনো তথ্য পাওয়া যায়নি।"
        }
    }

    fun tapScreen(x: Float, y: Float): Boolean {
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }

        val gesture = GestureDescription.Builder()
            .addStroke(
                GestureDescription.StrokeDescription(
                    path, 0, 100
                )
            )
            .build()

        return dispatchGesture(gesture, null, null)
    }

    fun scrollDown(): Boolean {
        val root = rootInActiveWindow
        if (root != null && performScrollableAction(root, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            return true
        }
        return performSwipe(0.5f, 0.78f, 0.5f, 0.28f)
    }

    fun scrollUp(): Boolean {
        val root = rootInActiveWindow
        if (root != null && performScrollableAction(root, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            return true
        }
        return performSwipe(0.5f, 0.28f, 0.5f, 0.78f)
    }

    // Prefer the app's own scrollable accessibility node (works better with
    // nested feeds such as YouTube); use a screen swipe only as a fallback.
    private fun performScrollableAction(
        node: AccessibilityNodeInfo,
        action: Int
    ): Boolean {
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (performScrollableAction(child, action)) return true
        }
        return node.isScrollable && node.performAction(action)
    }

    private fun performSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float
    ): Boolean {
        val metrics = resources.displayMetrics

        val path = Path().apply {
            moveTo(
                metrics.widthPixels * startX,
                metrics.heightPixels * startY
            )
            lineTo(
                metrics.widthPixels * endX,
                metrics.heightPixels * endY
            )
        }

        val gesture = GestureDescription.Builder()
            .addStroke(
                GestureDescription.StrokeDescription(
                    path, 0, 450
                )
            )
            .build()

        return dispatchGesture(gesture, null, null)
    }


    fun clickText(target: String): Boolean {
        val root = rootInActiveWindow ?: return false
        return try {
            val matches = root.findAccessibilityNodeInfosByText(target)
            for (match in matches) {
                if (!match.isVisibleToUser) continue
                var candidate: AccessibilityNodeInfo? = match
                var depth = 0
                while (candidate != null && depth < 8) {
                    if (candidate.isVisibleToUser && candidate.isEnabled && candidate.isClickable) {
                        if (candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                    }
                    candidate = candidate.parent
                    depth++
                }
            }
            false
        } catch (_: Exception) { false }
    }

    fun setTextOnFocusedField(value: String): Boolean {
        val root = rootInActiveWindow ?: return false
        return try {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Exception) { false }
    }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun openQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

    fun longPressScreen(x: Float, y: Float): Boolean {
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 900))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }
}

