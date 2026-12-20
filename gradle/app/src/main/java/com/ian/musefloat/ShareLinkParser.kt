package com.ian.musefloat

import java.util.Locale

import android.content.Intent
import android.net.Uri
import android.util.Patterns

/**
 * 从 Android 分享文本中提取一个 HTTP(S) 链接（v1.5 借鉴 ChatGPT 参考实现后加固）。
 *
 * 不信任 ACTION_SEND 的输入：微信、浏览器或其他应用都可以传入任意文本。
 * 只接受明确的 https URL（与清单 usesCleartextTraffic=false 一致，http 明文一律拒），
 * 拒绝带 userinfo（账号信息，钓鱼常用手法）、
 * 空 host 和超长文本/链接。先找 EXTRA_TEXT，找不到再找 EXTRA_SUBJECT
 * （微信分享有时把链接放在标题里）。
 */
object ShareLinkParser {

    private const val MAX_TEXT_LENGTH = 16_384
    private const val MAX_URL_LENGTH = 8_192

    fun fromIntent(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        // 放宽类型判断（Gemini 审查）：部分 App 分享时 type 带 charset 参数
        // （如 "text/plain; charset=utf-8"），严格等于 "text/plain" 会误拒
        if (intent.type?.lowercase(Locale.US)?.startsWith("text/") != true) return null

        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        extractHttpUrl(text)?.let { return it }
        val subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()
        return extractHttpUrl(subject)
    }

    fun extractHttpUrl(text: String?): String? {
        if (text.isNullOrEmpty()) return null
        val raw = text.take(MAX_TEXT_LENGTH)
        val matcher = Patterns.WEB_URL.matcher(raw)
        while (matcher.find()) {
            val candidate = matcher.group()?.trim()
                ?.trimEnd('.', ',', ';', ')', ']', '}',
                    '。', '，', '、', '；', '：', '）', '】', '」', '』')
                ?: continue
            if (candidate.length > MAX_URL_LENGTH) continue

            val uri = runCatching { Uri.parse(candidate) }.getOrNull() ?: continue
            val scheme = uri.scheme?.lowercase(Locale.US) ?: continue
            if (scheme != "https") continue
            if (uri.host.isNullOrBlank()) continue
            if (uri.userInfo != null) continue

            return candidate
        }
        return null
    }
}
