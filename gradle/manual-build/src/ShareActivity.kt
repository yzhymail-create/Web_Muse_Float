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
 * 这个 Activity 就是那份声明的落点：系统把分享的文字交给它，它把链接抠出来，
 * 复制到剪贴板（兜底），再打开主界面让 MainActivity 把链接填进聊天输入框。
 *
 * 它自己不显示任何界面，干完立刻 finish，用户只会看到主界面打开。
 */
class ShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 分享过来的文字：正文在 EXTRA_TEXT，标题在 EXTRA_SUBJECT，都拼上一起找链接
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val subject = intent?.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
        val combined = (subject + "\n" + text).trim()
        val url = extractUrl(combined)

        if (url == null) {
            Toast.makeText(this, "没找到链接", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // 兜底：先复制到剪贴板，万一自动填输入框失败，用户长按粘贴即可
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("muse-link", url))

        // 打开主界面（已有实例就复用，走 onNewIntent），把链接带过去
        val main = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_SHARED_URL, url)
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        startActivity(main)
        finish()
    }

    /** 从分享文字里抠第一个 http/https 链接。微信分享的文字通常是“标题 + 链接”。 */
    private fun extractUrl(text: String): String? {
        val match = Regex("""https?://[^\s"'<>]+""").find(text) ?: return null
        // 去掉链接尾部可能粘上的中文标点
        return match.value.trimEnd('。', '，', '、', '；', '：', '）', '】', '」', '』')
    }
}
