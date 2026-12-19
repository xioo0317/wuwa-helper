package com.wuwa.helper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.graphics.Path
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 鸣潮助手无障碍服务。
 *
 * 在系统「设置 -> 无障碍」中启用后即可获得无障碍权限，
 * 供应用执行界面监听与手势自动化操作。本类只负责权限注册与基础能力封装，
 * 不含任何 UI 逻辑。
 *
 * 调试通道：通过一组「抽象命名」常量对外暴露能力，外部脚本只需按约定名称
 * 发送广播即可触发 getWindows() 语义树导出，无需了解内部实现。
 */
class WuwaAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "WuwaAccessibilityService"

        /** 抽象命名：语义树导出通道的统一标识（服务与调试脚本共用）。 */
        const val TREE_CHANNEL = "wuwa_a11y_tree"

        /** 抽象命名：触发导出的广播 action。 */
        const val ACTION_DUMP = "com.wuwa.helper.action.DUMP_A11Y_TREE"

        /** 抽象命名：导出完成的广播 action。 */
        const val ACTION_DUMPED = "com.wuwa.helper.action.A11Y_TREE_DUMPED"

        /** 抽象命名：完成广播携带的结果路径 key。 */
        const val EXTRA_FILE_PATH = "a11y_tree_file_path"

        /** 抽象命名：完成广播携带的节点数量 key。 */
        const val EXTRA_NODE_COUNT = "a11y_tree_node_count"

        /** 抽象命名：导出文件名（落在 getExternalFilesDir 下）。 */
        const val DUMP_FILE_NAME = "wuwa_a11y_tree.txt"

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

    private var dumpReceiver: BroadcastReceiver? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        registerDumpReceiver()
        Log.d(TAG, "无障碍服务已连接，调试通道=$TREE_CHANNEL")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 预留：界面事件监听与自动化逻辑
    }

    override fun onInterrupt() {
        Log.d(TAG, "无障碍服务被中断")
    }

    override fun onDestroy() {
        unregisterDumpReceiver()
        instance = null
        super.onDestroy()
    }

    /** 注册抽象命名通道的触发接收器（动态注册，随服务生命周期）。 */
    private fun registerDumpReceiver() {
        if (dumpReceiver != null) return
        dumpReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == ACTION_DUMP) {
                    Log.d(TAG, "收到语义树导出请求")
                    dumpWindowsToStorage()
                }
            }
        }
        val filter = IntentFilter(ACTION_DUMP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(dumpReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(dumpReceiver, filter)
        }
    }

    private fun unregisterDumpReceiver() {
        dumpReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
                // 未注册或已注销，忽略
            }
        }
        dumpReceiver = null
    }

    /**
     * 通过 getWindows() 采集所有窗口的语义树，序列化后写入设备内部存储，
     * 并以抽象命名广播回传结果路径，方便调试脚本获取。
     */
    private fun dumpWindowsToStorage() {
        try {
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

            val dir = getExternalFilesDir(null)
            if (dir == null) {
                Log.e(TAG, "无法获取外部文件目录，导出失败")
                return
            }
            val file = File(dir, DUMP_FILE_NAME)
            file.writeText(sb.toString(), Charsets.UTF_8)
            Log.d(TAG, "语义树已导出: ${file.absolutePath}，节点数=$totalNodes")

            val done = Intent(ACTION_DUMPED).setPackage(packageName)
            done.putExtra(EXTRA_FILE_PATH, file.absolutePath)
            done.putExtra(EXTRA_NODE_COUNT, totalNodes)
            sendBroadcast(done)
        } catch (e: Exception) {
            Log.e(TAG, "导出语义树失败", e)
        }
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
