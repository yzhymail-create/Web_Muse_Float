package com.ian.musefloat

import android.content.Intent
import android.net.Uri
import android.util.Patterns

/**
 * 从 Android 分享文本中提取一个 HTTP(S) 链接。
 *
 * 不信任 ACTION_SEND 的输入：微信、浏览器或其他应用都可以传入任意文本。
 * 这里只接受明确的 http/https URL，不接受自定义 scheme、userinfo 或空 host。
 */
object ShareLinkParser {

    private const val MAX_TEXT_LENGTH = 16_384
    private const val MAX_URL_LENGTH = 8_192

    fun fromIntent(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        if (intent.type != "text/plain") return null

        val raw = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
            ?.toString()
            ?.take(MAX_TEXT_LENGTH)
            ?: return null

        return extractHttpUrl(raw)
    }

    fun extractHttpUrl(text: String): String? {
        val matcher = Patterns.WEB_URL.matcher(text)
        while (matcher.find()) {
            val candidate = matcher.group()?.trim()?.trimEnd('.', ',', ';', ')', ']', '}')
                ?: continue
            if (candidate.length > MAX_URL_LENGTH) continue

            val uri = runCatching { Uri.parse(candidate) }.getOrNull() ?: continue
            val scheme = uri.scheme?.lowercase() ?: continue
            if (scheme != "https" && scheme != "http") continue
            if (uri.host.isNullOrBlank()) continue
            if (uri.userInfo != null) continue

            return candidate
        }
        return null
    }
}
