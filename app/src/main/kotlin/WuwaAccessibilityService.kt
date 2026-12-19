package com.wuwa.helper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * 鸣潮助手无障碍服务。
 *
 * 在系统「设置 -> 无障碍」中启用后即可获得无障碍权限，
 * 供应用执行界面监听与手势自动化操作。本类只负责权限注册与基础能力封装，
 * 不含任何 UI 逻辑。
 */
class WuwaAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "WuwaAccessibilityService"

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
