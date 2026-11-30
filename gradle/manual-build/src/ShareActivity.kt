package com.ian.musefloat

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/**
 * 接收系统分享的入口（透明、无界面）。
 *
 * 为什么要有它：微信文章的分享菜单里能选 DeepSeek，是因为 DeepSeek 的 App
 * 在清单里声明了“我能接收分享”（ACTION_SEND）。Muse Float 没声明，所以不出现。
 * 这个 Activity 就是那份声明的落点：系统把分享的文字交给它，它把链接校验出来，
 * 存进 ShareQueue 待发送队列（进程被杀也不丢），复制一份到剪贴板兜底，
 * 再打开主界面让 MainActivity 把链接逐条填进聊天输入框自动发送。
 *
 * 它自己不显示任何界面，干完立刻 finish，用户只会看到主界面打开。
 */
class ShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(source: Intent?) {
        val url = ShareLinkParser.fromIntent(source)
        if (url == null) {
            Toast.makeText(this, "没找到链接", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // 存进待发送队列：MainActivity 加载完页面后逐条自动发送，进程被杀也不丢。
        // 先把旧版单条遗留链接迁进队列（只迁一次），再加新链接。
        ShareQueue.migrateLegacyIfNeeded(this)
        // 每一次分享都要有明确反馈，绝不静默：收到就先提示，结果（已发送/失败原因）
        // 由 MainActivity 发送后 Toast + 诊断栏计数常驻显示
        when (ShareQueue(this).add(url)) {
            ShareQueue.AddResult.ADDED ->
                Toast.makeText(this, "已收到，正在处理", Toast.LENGTH_SHORT).show()
            ShareQueue.AddResult.RETRY ->
                Toast.makeText(this, "上次没发出去，已重新排队发送", Toast.LENGTH_SHORT).show()
            ShareQueue.AddResult.DUPLICATE ->
                Toast.makeText(this, "这条已经在待发送队列里了", Toast.LENGTH_SHORT).show()
            ShareQueue.AddResult.FULL ->
                Toast.makeText(this, "待发送队列满了，先等前面的发完", Toast.LENGTH_LONG).show()
        }

        // 兜底：先复制到剪贴板，万一自动填输入框失败，用户长按粘贴即可
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("muse-link", url))

        // 打开主界面（已有实例就复用，走 onNewIntent）
        val main = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        startActivity(main)
        finish()
    }
}
