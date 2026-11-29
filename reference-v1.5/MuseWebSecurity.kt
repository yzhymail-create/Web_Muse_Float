package com.ian.musefloat

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat

/**
 * WebView 的最小安全策略。
 *
 * 注意：登录可能跳转到第三方身份提供方。不要猜测并放开所有域名；
 * 应先从真实登录流程记录 origin，再把确有必要的 HTTPS origin 加入白名单。
 */
object MuseWebSecurity {

    private val trustedOrigins = setOf(
        "https://muse.ai",
        "https://www.muse.ai"
    )

    fun isTrustedOrigin(uri: Uri): Boolean {
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.userInfo != null) return false
        val normalizedHost = uri.host?.lowercase() ?: return false
        val origin = "https://$normalizedHost"
        return origin in trustedOrigins && (uri.port == -1 || uri.port == 443)
    }

    fun install(
        activity: Activity,
        webView: WebView,
        onMicPermissionMissing: () -> Unit
    ) {
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val uri = request.url
                if (isTrustedOrigin(uri)) return false

                // 外部 HTTPS 页面交给系统浏览器，不在持有麦克风能力的 WebView 中打开。
                if (uri.scheme.equals("https", ignoreCase = true) &&
                    uri.host != null && uri.userInfo == null
                ) {
                    runCatching {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
                    }
                    return true
                }

                // 非 HTTPS scheme 不允许进入 WebView；不在这里自动执行未知 Intent。
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                val requestOrigin = runCatching { Uri.parse(request.origin.toString()) }
                    .getOrNull()

                val originAllowed = requestOrigin != null &&
                    isTrustedOrigin(requestOrigin)

                val appMicGranted = ContextCompat.checkSelfPermission(
                    activity,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED

                val asksOnlyForAudio = request.resources.isNotEmpty() &&
                    request.resources.all {
                        it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
                    }

                if (originAllowed && appMicGranted && asksOnlyForAudio) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    // 不缓存 PermissionRequest：它可能在 Activity 权限流程结束前失效。
                    request.deny()
                    if (originAllowed && !appMicGranted) {
                        onMicPermissionMissing()
                    }
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                // 没有持久化请求对象，无需额外处理。
            }
        }
    }
}
