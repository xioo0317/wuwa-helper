package com.wuwa.helper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 鸣潮助手无障碍服务。
 *
 * 在系统「设置 -> 无障碍」中启用后即可获得无障碍权限，
 * 用于界面监听、语义树抓取与手势自动化操作。不含调试脚本或抽象命名通道。
 */
class WuwaAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "WuwaAccessibilityService"

        /** 递归深度上限，防止异常界面导致栈溢出。 */
        private const val MAX_DEPTH = 50

        /** 当前已连接的服务实例，未启用时为 null。 */
        @Volatile
        var instance: WuwaAccessibilityService? = null
            private set

        /** 服务是否已连接（无障碍权限是否已开启）。 */
        val isConnected: Boolean
            get() = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d(TAG, "无障碍服务已连接")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 预留：界面事件监听与自动化逻辑
    }

    override fun onInterrupt() {
        Log.d(TAG, "无障碍服务被中断")
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    /**
     * 通过 getWindows() 采集当前所有窗口的语义树，返回可直接写入文件的文本。
     * 由 UI 按钮调用，抓取结果由调用方写入内部存储。
     */
    fun captureTreeText(): String {
        val sb = StringBuilder()
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        sb.append("===== 语义树快照 $time =====\n")

        val windows: List<AccessibilityWindowInfo> = windows
        sb.append("窗口数量: ${windows.size}\n\n")

        var totalNodes = 0
        for ((index, window) in windows.withIndex()) {
            val winBounds = Rect()
            window.getBoundsInScreen(winBounds)
            sb.append(
                "----- 窗口[$index] type=${window.type} layer=${window.layer} " +
                    "bounds=$winBounds focused=${window.isFocused} -----\n"
            )
            val root = window.root
            if (root == null) {
                sb.append("(无根节点)\n\n")
                continue
            }
            totalNodes += appendNode(root, sb, 0)
            root.recycle()
            sb.append("\n")
        }
        sb.append("节点总数: $totalNodes\n")
        return sb.toString()
    }

    /** 递归把一个节点及其子树写成可读文本，返回写入的节点数。 */
    private fun appendNode(node: AccessibilityNodeInfo, sb: StringBuilder, depth: Int): Int {
        val indent = "  ".repeat(depth)
        val text = node.text?.toString()?.replace("\n", "\\n") ?: ""
        val desc = node.contentDescription?.toString()?.replace("\n", "\\n") ?: ""
        val id = node.viewIdResourceName ?: ""
        val cls = node.className?.toString() ?: ""
        val pkg = node.packageName?.toString() ?: ""
        val b = Rect()
        node.getBoundsInScreen(b)

        sb.append("$indent[$depth] $cls id=$id text=\"$text\" desc=\"$desc\" ")
        sb.append("pkg=$pkg bounds=[${b.left},${b.top}][${b.right},${b.bottom}] ")
        sb.append("click=${node.isClickable} focusable=${node.isFocusable} focused=${node.isFocused} ")
        sb.append("checkable=${node.isCheckable} checked=${node.isChecked} enabled=${node.isEnabled} ")
        sb.append("visible=${node.isVisibleToUser} children=${node.childCount}\n")

        var count = 1
        if (depth >= MAX_DEPTH) return count
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            count += appendNode(child, sb, depth + 1)
            child.recycle()
        }
        return count
    }

    /**
     * 执行点击手势（屏幕绝对坐标）。
     * @param x 横坐标
     * @param y 纵坐标
     * @param durationMs 按压时长，默认 100ms
     * @param onResult 手势完成(true)/取消(false)回调
     */
    fun click(x: Float, y: Float, durationMs: Long = 100L, onResult: (Boolean) -> Unit = {}) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = onResult(true)
            override fun onCancelled(gestureDescription: GestureDescription?) = onResult(false)
        }, null)
    }
}
