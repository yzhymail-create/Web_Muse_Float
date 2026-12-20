package com.ian.musefloat

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.webkit.WebView

/**
 * 候选 workaround（待真机验证，2026-12-20 悬浮窗开麦克风失效）：
 * 只吞窗口不可见通知，永远向 Chromium 报告 VISIBLE。
 *
 * 问题：切后台/悬浮窗出现时，系统通知 WebView 窗口不可见，Chromium 可能把
 * 页面当隐藏（document.visibilityState=hidden）并停媒体与麦克风采集——
 * 前台服务+唤醒锁保的是进程活着，保不住这一层。用户真机：只要打开悬浮窗，
 * 不切别的 App 也听不到他说话。此为候选根因，未真机验证前不算已修复。
 *
 * 范围（吉米/GPT 审查冲突后用户拍板收窄）：只留 onWindowVisibilityChanged
 * 一层。焦点恒报与 onVisibilityChanged 恒报已删——无证据证明失焦停采集，
 * 伪造焦点还可能让输入法状态不一致。真机若仍听不见，焦点层单独加回再测。
 *
 * 代价：页面在后台也按可见页跑动画/计时器，耗电略增；本 App 本就是
 * 保活通话用途，前台服务+唤醒锁已在耗电，可接受。
 * 注意：只吞窗口可见性，不调 webView.onPause() 的老规矩不变。
 */
class KeepAliveWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : WebView(context, attrs, defStyleAttr) {

    /** 窗口显隐（切后台/锁屏时系统发 GONE）：恒报 VISIBLE。 */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(View.VISIBLE)
    }
}
