package com.ian.musefloat

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/**
 * Android 系统分享入口。
 *
 * 该 Activity 不加载网页、不申请权限、不执行 JavaScript；
 * 只校验分享内容、暂存 URL，然后把用户带回主界面。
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
            Toast.makeText(this, "没有找到有效的网页链接", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        PendingShareStore(this).put(url)

        val main = Intent(this, MainActivity::class.java).apply {
            action = ACTION_OPEN_SHARED_LINK
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(main)
        finish()
    }

    companion object {
        const val ACTION_OPEN_SHARED_LINK =
            "com.ian.musefloat.action.OPEN_SHARED_LINK"
    }
}
