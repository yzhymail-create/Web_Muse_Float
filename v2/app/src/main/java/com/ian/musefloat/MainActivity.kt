package com.ian.musefloat

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var root: LinearLayout
    private lateinit var queue: ShareQueue
    private lateinit var queueText: TextView
    private val micPermissionRequest = 701
    private val notificationPermissionRequest = 702

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        queue = ShareQueue(this)
        buildUi()
        handleShareIntent(intent)
        configureWebView()
        webView.loadUrl(MUSE_URL)
        refreshQueue()
        requestNotificationPermission()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
        refreshQueue()
    }

    private fun buildUi() {
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(4, 4, 4, 4) }
        fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; setOnClickListener { action() } }
        controls.addView(button("Muse") { webView.loadUrl(MUSE_URL) }, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(button("复制下一条") { copyNext() }, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(button("悬浮球") { enableOverlay() }, LinearLayout.LayoutParams(0, -2, 1f))
        queueText = TextView(this).apply { setTextColor(Color.DKGRAY); setPadding(12, 6, 12, 6); textSize = 12f }
        root.addView(controls)
        root.addView(queueText)
        root.addView(button("完成当前条") { completeNext() })
        root.addView(button("清空待发送") { queue.clear(); refreshQueue() })
        webView = WebView(this)
        root.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun configureWebView() {
        WebViewPolicy.configure(
            activity = this,
            webView = webView,
            requestMicPermission = { requestMicPermission() },
            onRendererGone = { failedView ->
                (failedView.parent as? ViewGroup)?.removeView(failedView)
                failedView.destroy()
                webView = WebView(this)
                configureWebView()
                root.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))
                webView.loadUrl(MUSE_URL)
                Toast.makeText(this, "Muse 页面异常，已尝试重新加载", Toast.LENGTH_LONG).show()
                true
            }
        )
    }

    private fun requestMicPermission() {
        if (Build.VERSION.SDK_INT >= 23 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), micPermissionRequest)
    }

    private fun handleShareIntent(source: Intent?) {
        if (source?.action != Intent.ACTION_SEND) return
        val item = queue.addFromIntent(source)
        Toast.makeText(this, if (item == null) "未识别到有效网页链接" else "已加入待发送队列", Toast.LENGTH_SHORT).show()
    }

    private fun refreshQueue() {
        if (!::queueText.isInitialized) return
        val items = queue.all()
        queueText.text = "待发送：${items.size}\n" + items.take(3).joinToString("\n") { it.url }
    }

    private fun copyNext() {
        val item = queue.first()
        if (item == null) {
            Toast.makeText(this, "队列为空", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Muse shared link", item.url))
        Toast.makeText(this, "已复制。粘贴并发送成功后，再点击“完成当前条”。", Toast.LENGTH_LONG).show()
    }

    private fun completeNext() {
        val item = queue.first()
        if (item == null) {
            Toast.makeText(this, "队列为空", Toast.LENGTH_SHORT).show()
            return
        }
        queue.remove(item.id)
        refreshQueue()
        Toast.makeText(this, "已从队列移除", Toast.LENGTH_SHORT).show()
    }

    private fun enableOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java))
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), notificationPermissionRequest)
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object { private const val MUSE_URL = "https://muse.ai" }
}