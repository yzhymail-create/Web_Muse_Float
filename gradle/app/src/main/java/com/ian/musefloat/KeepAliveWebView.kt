package com.ian.musefloat

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.webkit.WebView

/**
 * 永不向 Chromium 报告「不可见」的 WebView（2026-12-20 悬浮窗开麦克风失效修复）。
 *
 * 问题：切后台/悬浮窗出现时，系统通知 WebView 窗口不可见，Chromium 把页面
 * 当隐藏（document.visibilityState=hidden），随即停媒体与麦克风采集——
 * 前台服务+唤醒锁保的是进程活着，保不住这一层。用户真机：只要打开悬浮窗
 * （即切后台现球），不切别的 App 也听不到他说话。
 *
 * 修法：吞掉不可见通知，永远报告 VISIBLE。页面以为自己一直可见，
 * 语音通话的麦克风/播放/JS 计时器不被系统按隐藏页停掉。
 * 同类实证：后台音频 WebView 普遍用此招（onWindowVisibilityChanged 恒报 VISIBLE）。
 *
 * 代价：页面在后台也按可见页跑动画/计时器，耗电略增；本 App 本就是
 * 保活通话用途，前台服务+唤醒锁已在耗电，可接受。
 * 注意：只吞可见性，不调 webView.onPause() 的老规矩不变。
 */
class KeepAliveWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : WebView(context, attrs, defStyleAttr) {

    /** 窗口显隐（切后台/锁屏时系统发 GONE）：恒报 VISIBLE，不让 Chromium 停麦克风。 */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(View.VISIBLE)
    }

    /** 窗口焦点（切后台失焦）：恒报有焦点，防 Chromium 按非激活页停麦克风（吉米审查补）。 */
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(true)
    }

    /** 自身/祖先显隐：同上恒报 VISIBLE（加载页盖住等场景也不误报隐藏）。 */
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, View.VISIBLE)
    }
}
