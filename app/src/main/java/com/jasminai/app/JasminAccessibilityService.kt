package com.jasminai.app

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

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
            return
        }

        val text = StringBuilder()

        try {
            val root = rootInActiveWindow

            if (root != null) {
                collectText(root, text)
            }

            if (text.isEmpty()) {
                event.text.forEach {
                    text.append(it).append("\n")
                }
            }

            if (text.isNotEmpty()) {
                lastScreenText = text.toString().take(12000)
            }

        } catch (_: Exception) {
        }
    }

    private fun collectText(
        node: AccessibilityNodeInfo,
        output: StringBuilder
    ) {
        val text = node.text?.toString()
        val description = node.contentDescription?.toString()

        if (!text.isNullOrBlank()) {
            output.append(text).append("\n")
        }

        if (!description.isNullOrBlank()) {
            output.append(description).append("\n")
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectText(child, output)
        }
    }

    fun readScreen(): String {
        return lastScreenText.ifBlank {
            "স্ক্রিনের কোনো তথ্য পাওয়া যায়নি।"
        }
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
