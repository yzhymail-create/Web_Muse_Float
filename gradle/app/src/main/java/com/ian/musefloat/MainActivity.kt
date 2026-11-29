package com.ian.musefloat

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 主界面：全屏 WebView 打开 muse.ai。
 *
 * 设计要点（都是为了“切 App 通话不断”）：
 * 1. 竖屏锁定 + configChanges（见 Manifest），避免 Activity 重建导致 WebView 重载、通话掉线。
 * 2. onPause 里只 flush Cookie，绝不调 webView.onPause()（那会停掉 JS 计时器和媒体）。
 * 3. WebChromeClient.onPermissionRequest 直接放行网页的麦克风申请
 *    （前提是 App 已拿到 RECORD_AUDIO；没拿到就先存起来，等用户点了允许再放行）。
 * 4. 悬浮窗 + 前台服务（FloatService）让进程保持“可见”级别，
 *    大幅降低被系统回收的概率。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val MUSE_URL = "https://muse.ai"
    }

    private lateinit var webView: WebView
    private lateinit var btnFloat: Button
    private lateinit var btnReload: Button
    private lateinit var tvStatus: TextView

    // 网页申请麦克风时，如果 App 还没拿到权限，先把请求存起来，等用户点了允许再放行
    private var pendingPermissionRequest: PermissionRequest? = null

    private lateinit var requestMicPermission: ActivityResultLauncher<String>
    private lateinit var requestNotificationPermission: ActivityResultLauncher<String>

    // 返回键：网页能回退就回退网页，退到头了才退出
    private val backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            if (::webView.isInitialized && webView.canGoBack()) {
                webView.goBack()
            } else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webview)
        btnFloat = findViewById(R.id.btn_float)
        btnReload = findViewById(R.id.btn_reload)
        tvStatus = findViewById(R.id.tv_status)

        onBackPressedDispatcher.addCallback(this, backCallback)

        // --- 权限申请回调 ---
        requestMicPermission = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                // 之前被挂起的网页麦克风申请，现在可以放行了
                pendingPermissionRequest?.let {
                    grantAudioOnly(it)
                    pendingPermissionRequest = null
                }
            } else {
                Toast.makeText(this, "没有麦克风权限，语音通话用不了", Toast.LENGTH_LONG).show()
            }
            updateStatus()
        }
        requestNotificationPermission = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { updateStatus() }

        setupWebView()
        webView.loadUrl(MUSE_URL)

        btnFloat.setOnClickListener { onFloatButtonClick() }
        btnReload.setOnClickListener { webView.reload() }

        // 首次打开先要麦克风权限（语音通话必须）
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
        // Android 13+ 通知权限（前台服务的通知本身不需要它，申请了也不亏）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        // 语音自动播放，不用每次点一下才出声
        settings.mediaPlaybackRequiresUserGesture = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        // Cookie：登录态就靠它。默认接受 Cookie，这里再显式打开第三方 Cookie，
        // 免得登录跳转（Meta 账号体系）被拦。
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url ?: return false
                // http/https 留在 WebView 里；其他 scheme（tel: 等）交给系统处理
                return if (url.scheme == "http" || url.scheme == "https") {
                    false
                } else {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, url))
                    } catch (_: Exception) {
                        // 没有应用能处理这个链接，忽略
                    }
                    true
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                // 网页（WebRTC getUserMedia）申请麦克风/摄像头。
                // 注意：WebView 默认是全部拒绝，不重写这个方法，网页永远拿不到麦克风。
                val audioGranted = ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (audioGranted) {
                    grantAudioOnly(request)
                } else {
                    // 先存起来，等用户在系统弹窗里点了允许再放行
                    pendingPermissionRequest = request
                    requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingPermissionRequest == request) pendingPermissionRequest = null
            }
        }
    }

    /**
     * 只放行音频，不放行视频。
     * 本 App 不申请摄像头权限；语音通话也只需要麦克风。
     * （以后如果要视频通话，再加 CAMERA 权限并把视频资源也放行。）
     */
    private fun grantAudioOnly(request: PermissionRequest) {
        val audioOnly = request.resources.filter {
            it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
        }.toTypedArray()
        if (audioOnly.isNotEmpty()) {
            request.grant(audioOnly)
        } else {
            request.deny()
        }
    }

    /** “开悬浮窗 / 关闭悬浮窗”按钮：按顺序把三件事办了 */
    private fun onFloatButtonClick() {
        if (FloatService.isRunning) {
            // 已经在跑：点一下就是关闭
            stopService(Intent(this, FloatService::class.java))
            updateStatus()
            return
        }
        // 1. 悬浮窗权限（特殊权限，只能跳系统设置页让用户手动开）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请在设置里打开“在其他应用上层显示”，回来再点一次", Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        // 2. 忽略电池优化（华为杀后台很凶，这一步很重要）
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !pm.isIgnoringBatteryOptimizations(packageName)
        ) {
            try {
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } catch (_: Exception) {
                // 有些华为机型不支持这个跳转，见 README 华为专项设置，手动开也行
            }
            // 不 return：继续启动服务，电池优化可以稍后手动补开
        }
        // 3. 启动前台服务 + 悬浮窗
        ContextCompat.startForegroundService(this, Intent(this, FloatService::class.java))
        updateStatus()
    }

    override fun onResume() {
        super.onResume()
        // 从系统设置页回来时刷新状态（悬浮窗权限可能刚开好）
        updateStatus()
    }

    override fun onPause() {
        // 只把 Cookie 写到磁盘，保证登录态不断。
        // 注意：这里故意不调 webView.onPause()——调了会停掉 JS 计时器和媒体，通话可能断。
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onDestroy() {
        // Activity 真正销毁时才释放 WebView（切后台不走这里，走 onPause）。
        // 如果系统在后台把 Activity 回收了，回来时会重建一个新 WebView、重新加载网页，
        // 通话会断一次——前台服务 + 悬浮窗就是为了让这种回收尽量不发生。
        if (::webView.isInitialized) {
            (webView.parent as? android.view.ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    /** 刷新顶栏状态文字和按钮文字 */
    private fun updateStatus() {
        if (!::btnFloat.isInitialized) return
        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val overlayOk =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
        btnFloat.text = if (FloatService.isRunning) "关闭悬浮窗" else "开悬浮窗"
        tvStatus.text = when {
            !micOk -> "状态：未给麦克风权限，语音通话无法使用"
            !overlayOk -> "状态：未开悬浮窗权限"
            FloatService.isRunning -> "状态：悬浮窗运行中，切 App 通话不断"
            else -> "状态：就绪，点“开悬浮窗”开始保活"
        }
    }
}
