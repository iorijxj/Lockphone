package com.lockphone.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * 常驻悬浮告警条。
 *
 * 存在的原因：lock task 没开 `LOCK_TASK_FEATURE_NOTIFICATIONS`（开了就能长按通知进应用信息页
 * 强停应用），系统因此禁掉整个通知栏——连 heads-up 都不弹。于是「使用情况访问权限被关闭」
 * 那条本该起威慢作用的常驻通知实际上谁都看不到，`areNotificationsEnabled()` 还返回 true
 * （抑制发生在 lock task / StatusBar 层，不是通知权限层），原有的 Toast 降级分支也永远不触发。
 *
 * 用悬浮窗顶在最上层是唯一能在锁定态下必然可见的手段（SYSTEM_ALERT_WINDOW 本来就为悬浮
 * 返回键授过）。未授予权限时静默降级，与 [FloatingHomeButton] 一致。
 */
class AlertBanner(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private var view: TextView? = null
    private var currentText: String? = null

    /** text 为 null 时隐藏；重复传同一段文案不重建视图（守护每 tick 都会调） */
    fun show(text: String?) {
        if (text == null) {
            hide()
            return
        }
        if (view != null && text == currentText) return
        hide()
        if (!Settings.canDrawOverlays(context)) return
        val density = context.resources.displayMetrics.density
        val banner = TextView(context).apply {
            this.text = text
            textSize = TEXT_SP
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            val padH = (density * PADDING_H_DP).toInt()
            val padV = (density * PADDING_V_DP).toInt()
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                cornerRadius = density * CORNER_DP
                setColor(BACKGROUND_COLOR)
            }
        }
        runCatching { wm.addView(banner, layoutParams(density)) }
            .onSuccess { view = banner; currentText = text }
            .onFailure { android.util.Log.w(TAG, "告警条添加失败", it) }
    }

    private fun layoutParams(density: Float) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        },
        // 不可聚焦、不可触摸：告警条只是提示，绝不能吃掉孩子/家长的点击，
        // 否则挡在屏幕顶部会让下面的界面点不动
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        android.graphics.PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP
        y = (density * TOP_MARGIN_DP).toInt()
    }

    private fun hide() {
        val current = view ?: return
        runCatching { wm.removeView(current) }
        view = null
        currentText = null
    }

    private companion object {
        const val TAG = "AlertBanner"
        const val TEXT_SP = 14f
        const val PADDING_H_DP = 12f
        const val PADDING_V_DP = 10f
        const val CORNER_DP = 8f
        const val TOP_MARGIN_DP = 28f
        const val BACKGROUND_COLOR = 0xF2D32F2F.toInt()
    }
}
