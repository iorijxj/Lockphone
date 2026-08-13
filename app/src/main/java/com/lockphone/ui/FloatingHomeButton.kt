package com.lockphone.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.TextView
import com.lockphone.MainActivity

/**
 * 可拖动的悬浮返回按钮：vivo 在 lock task 下吞掉 HOME 键，且不给第三方无障碍派发按键事件
 * （实测服务已绑定但零事件），软件层无法接管导航键。改用悬浮按钮提供等效入口——
 * 点击回锁定桌面，长按拖动可挪位（位置持久化）。需 SYSTEM_ALERT_WINDOW 权限，未授予时静默降级。
 */
class FloatingHomeButton(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var view: TextView? = null

    fun setVisible(visible: Boolean) {
        if (visible) show() else hide()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun show() {
        if (view != null || !Settings.canDrawOverlays(context)) return
        val size = (context.resources.displayMetrics.density * BUTTON_DP).toInt()
        val params = layoutParams(size)
        val button = TextView(context).apply {
            text = "⌂"
            textSize = TEXT_SP
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            alpha = IDLE_ALPHA
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(BACKGROUND_COLOR)
            }
            setOnTouchListener(DragHandler(params))
        }
        runCatching { wm.addView(button, params) }
            .onSuccess { view = button }
            .onFailure { android.util.Log.w(TAG, "悬浮按钮添加失败", it) }
    }

    private fun layoutParams(size: Int): WindowManager.LayoutParams {
        val metrics = context.resources.displayMetrics
        return WindowManager.LayoutParams(
            size,
            size,
            if (Build.VERSION.SDK_INT >= 26) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt(KEY_X, metrics.widthPixels - size - MARGIN_PX)
            y = prefs.getInt(KEY_Y, (metrics.heightPixels * DEFAULT_Y_FRACTION).toInt())
        }
    }

    /** 按下即拖动（位移超过 touchSlop 才算拖），未超过则视为点击回锁定桌面 */
    private inner class DragHandler(
        private val params: WindowManager.LayoutParams,
    ) : android.view.View.OnTouchListener {
        private var startX = 0
        private var startY = 0
        private var touchX = 0f
        private var touchY = 0f
        private var dragging = false

        override fun onTouch(v: android.view.View, event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragging = false
                    v.alpha = ACTIVE_ALPHA
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (!dragging && kotlin.math.hypot(dx.toFloat(), dy.toFloat()) < touchSlop) {
                        return true
                    }
                    dragging = true
                    val metrics = context.resources.displayMetrics
                    params.x = (startX + dx).coerceIn(0, metrics.widthPixels - v.width)
                    params.y = (startY + dy).coerceIn(0, metrics.heightPixels - v.height)
                    runCatching { wm.updateViewLayout(v, params) }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.alpha = IDLE_ALPHA
                    if (dragging) {
                        prefs.edit().putInt(KEY_X, params.x).putInt(KEY_Y, params.y).apply()
                    } else {
                        context.startActivity(
                            Intent(context, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
            }
            return true
        }
    }

    private fun hide() {
        val current = view ?: return
        runCatching { wm.removeView(current) }
        view = null
    }

    companion object {
        private const val TAG = "FloatHome"
        private const val PREFS_NAME = "float_home"
        private const val KEY_X = "x"
        private const val KEY_Y = "y"
        private const val BUTTON_DP = 44f
        private const val TEXT_SP = 22f
        private const val MARGIN_PX = 24
        private const val DEFAULT_Y_FRACTION = 0.7f
        private const val IDLE_ALPHA = 0.55f
        private const val ACTIVE_ALPHA = 0.95f
        private const val BACKGROUND_COLOR = 0xB3000000.toInt()
    }
}
