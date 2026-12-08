package com.ian.musefloat

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import kotlin.math.abs

/**
 * 悬浮窗管理：用 WindowManager 在所有应用上层挂一个小窗。
 *
 * 两种状态：
 * - 收起：64dp 小圆钮（显示字母 M），点一下回到 Muse（全屏对话页），
 *   按住约 0.5 秒展开控制条，拖动可以移动位置。
 * - 展开：控制条——“回到 Muse”（回到全屏）/“收起”/“关闭”（停服务、撤悬浮窗）。
 *
 * 关键参数：
 * - TYPE_APPLICATION_OVERLAY：Android 8+ 唯一可用的悬浮窗类型，
 *   需要用户在设置里授予 SYSTEM_ALERT_WINDOW 权限。
 * - FLAG_NOT_FOCUSABLE：悬浮窗不抢输入焦点，下面的应用照常用；
 *   但按钮点按不受影响（点按走触摸事件，不走焦点）。
 * - FLAG_NOT_TOUCH_MODAL：点悬浮窗外面时，事件穿透给下面的应用。
 *
 * 悬浮窗里没有放第二个 WebView——通话在主界面那个 WebView 的 WebRTC 会话里，
 * 再开一个 WebView 是另一个会话，保不了第一个的活。保活靠前台服务 + 唤醒锁，
 * 悬浮窗只负责快捷操作和“让进程保持可见”。
 */
class FloatWindowManager(private val context: Context) {

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val inflater = LayoutInflater.from(context)

    private var rootView: View? = null
    private var collapsedView: View? = null
    private var expandedView: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    var isShowing = false
        private set

    // 拖动用的临时变量
    private var downX = 0f
    private var downY = 0f
    private var downParamsX = 0
    private var downParamsY = 0
    private var dragging = false

    // 点按与长按：点一下 = 回到 Muse；按住约 0.5 秒 = 展开控制条。
    // 拖动（移动 >10px）取消长按计时。
    private var longPressRunnable: Runnable? = null
    private var longPressed = false

    // 展开前圆钮的横坐标：控制条比圆钮宽，靠右时要把窗口左移才能整条显示；
    // 收起时把圆钮放回原来的横坐标。-1 = 没在展开状态。
    private var ballXBeforeExpand = -1

    /**
     * 显示悬浮窗（默认收起状态）。
     * 返回 false = 没挂上（如悬浮窗权限被撤销时 addView 抛 BadTokenException），
     * 调用方（FloatService）应走 startFailed 提示路径，不要让服务崩掉（冷读审查 🟡4）。
     */
    fun show(): Boolean {
        if (isShowing) return true
        rootView = inflater.inflate(R.layout.float_window, null)
        collapsedView = rootView?.findViewById(R.id.float_collapsed)
        expandedView = rootView?.findViewById(R.id.float_expanded)
        // 刚 inflate 出来的布局永远是收起状态，标志必须跟着复位。
        // 不复位会出死锁：上次展开着 hide()（比如点了“回到 Muse”回主界面），
        // expanded 还留着 true，下次 show() 球看着是收起、标志却是展开，
        // 点球时 !expanded 为假，什么都不做，球彻底没反应（2026-12-07 用户报的 bug）。
        expanded = false
        ballXBeforeExpand = -1

        // 展开状态下的三个按钮
        expandedView?.findViewById<Button>(R.id.btn_back)?.setOnClickListener {
            openMainActivity()
        }
        expandedView?.findViewById<Button>(R.id.btn_collapse)?.setOnClickListener { collapse() }
        expandedView?.findViewById<Button>(R.id.btn_close)?.setOnClickListener {
            context.stopService(Intent(context, FloatService::class.java))
        }

        // 拖动 + 点按 + 长按（点按 = 没拖动、没按住的一次按下抬起）
        // - 点一下：收起状态 = 回到 Muse；展开状态 = 不动（按钮自己处理点按）
        // - 按住约 0.5 秒不动：展开控制条（回到 Muse / 收起 / 关闭）
        // - 拖动：移动悬浮窗，抬手记住位置
        rootView?.setOnTouchListener { _, event ->
            val p = params ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    downParamsX = p.x
                    downParamsY = p.y
                    dragging = false
                    longPressed = false
                    longPressRunnable = Runnable {
                        if (!dragging) {
                            longPressed = true
                            expand()
                        }
                    }
                    rootView?.postDelayed(longPressRunnable, 500)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (!dragging && (abs(dx) > 10 || abs(dy) > 10)) {
                        dragging = true
                        longPressRunnable?.let { rootView?.removeCallbacks(it) }
                    }
                    if (dragging) {
                        p.x = downParamsX + dx
                        p.y = downParamsY + dy
                        windowManager.updateViewLayout(rootView, p)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    longPressRunnable?.let { rootView?.removeCallbacks(it) }
                    if (dragging) {
                        // 拖完记住位置，下次打开还在原处
                        savePosition(p.x, p.y)
                    } else if (!longPressed && !expanded) {
                        // 收起状态下点一下 = 回到 Muse
                        openMainActivity()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    longPressRunnable?.let { rootView?.removeCallbacks(it) }
                    dragging = false
                    longPressed = false
                    true
                }
                else -> false
            }
        }

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 初始位置：优先用上次拖到的位置（并夹回屏幕内，防横竖屏/分辨率变化后跑出屏幕）；
            // 没存过就用默认：屏幕右侧、约 1/3 高度处
            val metrics = context.resources.displayMetrics
            val prefs = context.getSharedPreferences("muse_float", Context.MODE_PRIVATE)
            val savedX = prefs.getInt("float_x", -1)
            val savedY = prefs.getInt("float_y", -1)
            if (savedX >= 0 && savedY >= 0) {
                x = savedX.coerceIn(0, (metrics.widthPixels - dp(64)).coerceAtLeast(0))
                y = savedY.coerceIn(0, (metrics.heightPixels - dp(64)).coerceAtLeast(0))
            } else {
                x = metrics.widthPixels - dp(80)
                y = metrics.heightPixels / 3
            }
        }
        try {
            windowManager.addView(rootView, params)
        } catch (_: Exception) {
            // 悬浮窗权限被撤销等情况下 addView 会抛 BadTokenException：
            // 清掉残留、报失败，让 FloatService 走 startFailed 提示路径，不要崩服务
            isShowing = false
            rootView = null
            collapsedView = null
            expandedView = null
            return false
        }
        isShowing = true
        return true
    }

    /** 回到全屏主界面（球点按与展开条里的“回到 Muse”同一个动作，只定义一次）。
     * 有悬浮窗权限的应用，允许从后台启动 Activity（系统白名单之一），
     * 所以这里从服务里启动 Activity 不会被 Android 10+ 的后台启动限制拦住。 */
    private fun openMainActivity() {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        context.startActivity(intent)
    }

    /** 撤掉悬浮窗 */
    fun hide() {
        longPressRunnable?.let { rootView?.removeCallbacks(it) }
        longPressRunnable = null
        longPressed = false
        expanded = false
        ballXBeforeExpand = -1
        rootView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
                // 已经被移除了，忽略
            }
        }
        rootView = null
        collapsedView = null
        expandedView = null
        params = null
        isShowing = false
    }

    /** 展开控制条 */
    fun expand() {
        if (!isShowing) return
        expanded = true
        val p = params ?: return
        if (ballXBeforeExpand < 0) ballXBeforeExpand = p.x
        collapsedView?.visibility = View.GONE
        expandedView?.visibility = View.VISIBLE
        windowManager.updateViewLayout(rootView, params)
        // 控制条比圆钮宽得多：球在屏幕右侧（默认位置就在右侧）时，条会伸出右边缘，
        // “回到 Muse”按钮落在屏幕外，用户点球只见球消失、不见按钮。
        // 等布局完量一下实际宽度，把窗口左缘夹回屏幕内，整条都看得见。
        rootView?.post {
            val pp = params ?: return@post
            val w = rootView?.width ?: 0
            if (w <= 0) return@post
            val maxX = (context.resources.displayMetrics.widthPixels - w).coerceAtLeast(0)
            if (pp.x > maxX) {
                pp.x = maxX
                windowManager.updateViewLayout(rootView, pp)
            }
        }
    }

    /** 收起成小圆钮 */
    fun collapse() {
        if (!isShowing) return
        expanded = false
        collapsedView?.visibility = View.VISIBLE
        expandedView?.visibility = View.GONE
        val p = params
        if (p != null && ballXBeforeExpand >= 0) {
            // 圆钮放回展开前的横坐标，不留在控制条的左缘
            p.x = ballXBeforeExpand
            ballXBeforeExpand = -1
        }
        windowManager.updateViewLayout(rootView, params)
    }

    /** 把悬浮窗位置存下来，下次打开恢复 */
    private fun savePosition(x: Int, y: Int) {
        context.getSharedPreferences("muse_float", Context.MODE_PRIVATE)
            .edit().putInt("float_x", x).putInt("float_y", y).apply()
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
