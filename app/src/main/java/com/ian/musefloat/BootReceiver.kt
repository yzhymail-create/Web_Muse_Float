package com.ian.musefloat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * 开机/更新自启（需求 §5.8）：手机重启或应用更新后，自动恢复保活服务并拉起页面，
 * 不用用户手动打开 Float。前提：用户开过保活（float_enabled 偏好为开）
 * 且系统自启动设置允许（荣耀启动管理手动+自启动开）。
 *
 * 硬边界：用户在系统设置里对 Float 点了"强制停止"后，安卓不投递任何广播，
 * 必须手动打开一次（微信同理，绕不过）。
 * 后台启动 Activity 可能被系统拦（BAL）：拦了至少保活服务在跑，
 * 下次手动打开 Float 即恢复页面与监听。真机验证待做。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        try {
            val enabled = context.getSharedPreferences("muse_float", Context.MODE_PRIVATE)
                .getBoolean("float_enabled", false)
            if (!enabled) return
            val svc = Intent(context, FloatService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc)
            } else {
                context.startService(svc)
            }
            val act = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(act)
            Log.i("MuseFloat", "boot receiver: keepalive restarted (${intent?.action})")
        } catch (e: Exception) {
            Log.w("MuseFloat", "boot receiver failed", e)
        }
    }
}
