package com.ian.musefloat

import android.content.Context

/**
 * Activity 间的轻量分享队列（v1.5 借鉴 ChatGPT 参考实现）。
 *
 * 分享 Activity 可能先于 MainActivity 创建，也可能在主界面已存在时被调用。
 * 用私有 SharedPreferences 暂存待填链接：进程被系统杀掉也不丢
 * （旧版靠 Intent 附加数据传，进程死了链接就没了）。
 *
 * 按单条待处理链接设计：新分享覆盖旧分享，避免无界堆积。
 * take() 读完即删，保证同一条链接只处理一次。
 */
class PendingShareStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    fun put(url: String) {
        prefs.edit().putString(KEY_PENDING_URL, url).apply()
    }

    fun take(): String? {
        val value = prefs.getString(KEY_PENDING_URL, null) ?: return null
        prefs.edit().remove(KEY_PENDING_URL).apply()
        return value
    }

    companion object {
        private const val PREFS_NAME = "muse_float_pending_share"
        private const val KEY_PENDING_URL = "pending_url"
    }
}
