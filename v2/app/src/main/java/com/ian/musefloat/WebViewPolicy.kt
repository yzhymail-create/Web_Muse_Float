package com.ian.musefloat

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat

object WebViewPolicy {
    private val museHosts = setOf("muse.ai", "www.muse.ai")

    private fun isMuseOrigin(uri: Uri): Boolean =
        uri.scheme.equals("https", true) &&
        uri.host?.lowercase() in museHosts &&
        (uri.port == -1 || uri.port == 443) &&
        uri.userInfo == null

    fun configure(
        activity: Activity,
        webView: WebView,
        requestMicPermission: () -> Unit,
        onRendererGone: (WebView) -> Boolean
    ) {
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = false
        webView.settings.allowContentAccess = false
        webView.settings.javaScriptCanOpenWindowsAutomatically = false
        webView.settings.setSupportMultipleWindows(false)
        webView.settings.safeBrowsingEnabled = true

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (isMuseOrigin(uri)) return false
                if (uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null) {
                    runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                }
                return true
            }

            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean =
                onRendererGone(view)
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                val origin = runCatching { Uri.parse(request.origin.toString()) }.getOrNull()
                val allowedOrigin = origin != null && isMuseOrigin(origin)
                val audioOnly = request.resources.isNotEmpty() &&
                    request.resources.all { it == PermissionRequest.RESOURCE_AUDIO_CAPTURE }
                val appGranted = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (allowedOrigin && audioOnly && appGranted) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    request.deny()
                    if (allowedOrigin && !appGranted) requestMicPermission()
                }
            }
        }
    }
}