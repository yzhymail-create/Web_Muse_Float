package com.ian.musefloat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 分享队列里的一条待发送链接。
 *
 * state 三种：PENDING 待发送 / SENDING 正在填入发送 / FAILED 发失败了（保留待重试）。
 * 发送验证通过的条目直接从队列删除，不留 SENT 状态。
 */
data class ShareItem(
    val id: String,
    val url: String,
    val createdAt: Long,
    val state: State
) {
    enum class State { PENDING, SENDING, FAILED }
}

/**
 * 分享链接待发送队列（v1.5 合并 2.0 的 ShareQueue 后改造，替代旧的 PendingShareStore）。
 *
 * 为什么要队列：用户可能连续分享好几篇，或者分享时页面还没加载好、进程被系统杀掉。
 * 旧版 PendingShareStore 只存一条、新分享覆盖旧分享，取出来就删、发送失败就丢。
 * 本队列把多条链接持久化存盘，MainActivity 逐条自动填入发送，
 * 验证通过才出队，失败保留待重试——链接不丢、顺序不乱。
 *
 * 与 2.0 原版的差异（按冷读评审修正）：
 * 1. 写入用 commit() 同步落盘，不用 apply()（分享后立刻被杀进程也不丢）；
 * 2. 只收 https（与清单 usesCleartextTraffic=false 一致），校验复用 ShareLinkParser，
 *    不重复实现提取逻辑（名称只在一处定义）；
 * 3. 加了状态字段，出队只发生在发送验证通过之后；
 * 4. 旧版 PendingShareStore 遗留的单条链接会自动迁移进来，升级不丢链接。
 *
 * 并发说明（修 Gemini 审查问题 4）：MainActivity 与 ShareActivity 各建一个
 * ShareQueue 实例，实例锁（@Synchronized）锁不住跨实例的并发读写。
 * 这里改用类锁 synchronized(ShareQueue::class.java)：同进程内所有实例共用一把锁，
 * 改动只在本文件内，不用动调用方；synchronized 可重入，方法间互相调用（add→all→save）安全。
 */
class ShareQueue(context: Context) {

    enum class AddResult { ADDED, DUPLICATE, FULL, RETRY }

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    /**
     * 把一条链接加入队列。同一链接已在队列中（未发完）时不重复加，
     * 返回 DUPLICATE 让调用方提示用户；队列满（20 条）返回 FULL。
     * 例外（修冷读审查 🔴2）：同链接的旧条目已是 FAILED 时，用户重新分享就是
     * 明确的重试信号——把旧条目重置为 PENDING 并返回 RETRY，不要用 DUPLICATE
     * 挡回，否则失败条目永远发不出去、提示还误导用户以为已处理。
     */
    fun add(url: String): AddResult = synchronized(ShareQueue::class.java) {
        val items = all()
        val existing = items.firstOrNull { it.url == url }
        if (existing != null) {
            if (existing.state == ShareItem.State.FAILED) {
                save(items.map {
                    if (it.id == existing.id) it.copy(state = ShareItem.State.PENDING) else it
                })
                return@synchronized AddResult.RETRY
            }
            return@synchronized AddResult.DUPLICATE
        }
        if (items.size >= MAX_ITEMS) return@synchronized AddResult.FULL
        val item = ShareItem(
            id = UUID.randomUUID().toString(),
            url = url,
            createdAt = System.currentTimeMillis(),
            state = ShareItem.State.PENDING
        )
        save(items + item)
        AddResult.ADDED
    }

    /** 队列里全部条目（按加入顺序）。读回时重新校验链接，脏数据直接丢弃。 */
    fun all(): List<ShareItem> = synchronized(ShareQueue::class.java) {
        runCatching {
            val data = JSONArray(prefs.getString(KEY_ITEMS, "[]") ?: "[]")
            (0 until data.length()).mapNotNull { i ->
                val obj = data.optJSONObject(i) ?: return@mapNotNull null
                // 重新校验：只收合法 https 链接，防存盘数据被污染后把脏链接填进聊天框
                val url = ShareLinkParser.extractHttpUrl(obj.optString("url"))
                    ?: return@mapNotNull null
                val state = runCatching {
                    ShareItem.State.valueOf(obj.optString("state"))
                }.getOrDefault(ShareItem.State.PENDING)
                ShareItem(
                    id = obj.optString("id"),
                    url = url,
                    createdAt = obj.optLong("createdAt"),
                    state = state
                )
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 取下一条该处理的：先待发送的（PENDING），没有再取失败过的（FAILED）重试。
     * excludeIds 是本次会话已经试过且失败的条目，跳过它们防止死循环重试同一条。
     * 只看不删——删只发生在 markSent（验证通过后）。
     */
    fun peek(excludeIds: Set<String>): ShareItem? = synchronized(ShareQueue::class.java) {
        val items = all().filter { it.id !in excludeIds }
        items.firstOrNull { it.state == ShareItem.State.PENDING }
            ?: items.firstOrNull { it.state == ShareItem.State.FAILED }
    }

    /** 标记为正在发送（开始填入时调）。 */
    fun markSending(id: String) =
        synchronized(ShareQueue::class.java) { updateState(id, ShareItem.State.SENDING) }

    /** 退回待发送（v1.5.1）：不在 Muse 页面时暂停本条用，不算失败，回来自动恢复。 */
    fun markPending(id: String) =
        synchronized(ShareQueue::class.java) { updateState(id, ShareItem.State.PENDING) }

    /** 发送验证通过：出队删除。 */
    fun markSent(id: String) =
        synchronized(ShareQueue::class.java) { save(all().filterNot { it.id == id }) }

    /** 发送失败：保留在队列里，下次再试。 */
    fun markFailed(id: String) =
        synchronized(ShareQueue::class.java) { updateState(id, ShareItem.State.FAILED) }

    /**
     * 把卡在 SENDING 的条目退回 PENDING。
     * 上次进程在发送中途被杀时条目会停在 SENDING，App 重启后调一次让它能重试。
     */
    fun resetSendingToPending() {
        synchronized(ShareQueue::class.java) {
            val items = all()
            if (items.any { it.state == ShareItem.State.SENDING }) {
                save(items.map {
                    if (it.state == ShareItem.State.SENDING) {
                        it.copy(state = ShareItem.State.PENDING)
                    } else it
                })
            }
        }
    }

    private fun updateState(id: String, state: ShareItem.State) {
        save(all().map { if (it.id == id) it.copy(state = state) else it })
    }

    private fun save(items: List<ShareItem>) {
        val array = JSONArray()
        items.forEach {
            array.put(
                JSONObject()
                    .put("id", it.id)
                    .put("url", it.url)
                    .put("createdAt", it.createdAt)
                    .put("state", it.state.name)
            )
        }
        // commit() 同步落盘：分享后立刻切走、进程被杀，这条也不能丢
        prefs.edit().putString(KEY_ITEMS, array.toString()).commit()
    }

    companion object {
        private const val PREFS_NAME = "muse_float_share_queue"
        private const val KEY_ITEMS = "items"
        private const val MAX_ITEMS = 20

        // 旧版 PendingShareStore 的文件名和键（只用于迁移，迁移后不再使用）
        private const val LEGACY_PREFS_NAME = "muse_float_pending_share"
        private const val LEGACY_KEY = "pending_url"

        /**
         * 把旧版单条待填链接迁进新队列。MainActivity/ShareActivity 在用队列前调一次即可，
         * 迁完删旧键，重复调无副作用。
         */
        fun migrateLegacyIfNeeded(context: Context) {
            // 与实例方法共用同一把类锁：迁移内部会调 add()，synchronized 可重入
            synchronized(ShareQueue::class.java) {
                val oldPrefs = context.applicationContext.getSharedPreferences(
                    LEGACY_PREFS_NAME,
                    Context.MODE_PRIVATE
                )
                val legacyUrl = oldPrefs.getString(LEGACY_KEY, null) ?: return
                oldPrefs.edit().remove(LEGACY_KEY).commit()
                val url = ShareLinkParser.extractHttpUrl(legacyUrl) ?: return
                ShareQueue(context).add(url)
            }
        }
    }
}
