package com.ian.musefloat

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Rational
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

/**
 * 主界面：全屏 WebView 打开 muse.ai。
 *
 * 这是手动编译版（manual-build），与 Gradle 版 app/src/main/java 下的 MainActivity
 * 功能完全一致，区别只有两处（为了不用 AndroidX、不依赖 Gradle 下载任何库）：
 * 1. 父类用系统自带的 android.app.Activity，不用 AppCompatActivity；
 * 2. 权限申请用系统原生的 requestPermissions + onRequestPermissionsResult，
 *    返回键用 onKeyDown，不用 androidx 的 Activity Result API 和 OnBackPressedCallback。
 *
 * 设计要点（都是为了“切 App 通话不断”）：
 * 1. 竖屏锁定 + configChanges（见 Manifest），避免 Activity 重建导致 WebView 重载、通话掉线。
 * 2. onPause 里只 flush Cookie，绝不调 webView.onPause()（那会停掉 JS 计时器和媒体）。
 * 3. WebChromeClient.onPermissionRequest 直接放行网页的麦克风申请
 *    （前提是 App 已拿到 RECORD_AUDIO；没拿到就先存起来，等用户点了允许再放行）。
 * 4. 悬浮窗 + 前台服务（FloatService）让进程保持“可见”级别，
 *    大幅降低被系统回收的概率。
 */
class MainActivity : Activity() {

    companion object {
        const val MUSE_URL = "https://muse.ai"
        private const val REQ_MIC = 1
        private const val REQ_NOTIFICATION = 2

        /** 悬浮窗“小窗”按钮带过来的标记：进小窗通话模式 */
        const val EXTRA_ENTER_PIP = "enter_pip"
        private const val ACTION_PIP_MUTE = "com.ian.musefloat.PIP_MUTE"
        private const val ACTION_PIP_HANGUP = "com.ian.musefloat.PIP_HANGUP"
    }

    private lateinit var webView: WebView
    private lateinit var btnFloat: Button
    private lateinit var btnReload: Button
    private lateinit var btnPip: Button
    private lateinit var topBar: View
    private lateinit var tvStatus: TextView

    /** 用户点过“小窗通话”：之后切走 App 自动进小窗，通话界面不消失 */
    private var pipArmed = false
    private var inPip = false

    /** 小窗模式下系统给的两个按钮（静音/挂断）点了以后走这里，去点网页里的对应按钮。 */
    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PIP_MUTE -> clickWebCallButton(mute = true)
                ACTION_PIP_HANGUP -> clickWebCallButton(mute = false)
            }
        }
    }

    // 从分享进来的待填链接（ShareActivity 带过来的）。页面加载完后填进聊天输入框。
    private var pendingSharedUrl: String? = null
    private var lastSharedUrl: String? = null  // 发送后验证用（查聊天记录里有没有这条）
    private var fillAttempts = 0
    // 诊断记录：每一步结果写进状态栏，用户试一次就能看出卡在哪（不再瞎猜 DOM）
    private var diagFill = "未填"
    private var diagSend = "未发"
    // 发送前基线：页面里链接特征串出现次数（防“以前发过同一条”误判成功）
    private var baseTextCount = 0
    private var baseHtmlCount = 0

    // 网页申请麦克风时，如果 App 还没拿到权限，先把请求存起来，等用户点了允许再放行
    private var pendingPermissionRequest: PermissionRequest? = null

    // 返回键：网页能回退就回退网页，退到头了才走系统默认行为（退出）
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && event?.repeatCount == 0
            && ::webView.isInitialized && webView.canGoBack()
        ) {
            webView.goBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webview)
        btnFloat = findViewById(R.id.btn_float)
        btnReload = findViewById(R.id.btn_reload)
        btnPip = findViewById(R.id.btn_pip)
        topBar = findViewById(R.id.top_bar)
        tvStatus = findViewById(R.id.tv_status)

        setupWebView()
        webView.loadUrl(MUSE_URL)

        // 有从分享进来的待填链接就先取出来，等页面加载完再填
        checkPendingShare()

        btnFloat.setOnClickListener { onFloatButtonClick() }
        btnReload.setOnClickListener { webView.reload() }
        btnPip.setOnClickListener { enterCallPip() }

        // 小窗按钮（静音/挂断）的广播接收
        val pipFilter = IntentFilter().apply {
            addAction(ACTION_PIP_MUTE)
            addAction(ACTION_PIP_HANGUP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(pipActionReceiver, pipFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(pipActionReceiver, pipFilter)
        }

        // 悬浮窗“小窗”按钮带进来的：直接进小窗通话
        if (intent?.getBooleanExtra(EXTRA_ENTER_PIP, false) == true) {
            pipArmed = true
            window.decorView.post { enterCallPip() }
        }

        // 首次打开先要麦克风权限（语音通话必须）
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        }
        // Android 13+ 通知权限（前台服务的通知本身不需要它，申请了也不亏）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION)
        }
    }

    /** 已在运行时又从分享进来（ShareActivity 用 SINGLE_TOP 复用本实例）：接住新链接。 */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        checkPendingShare()
        // 页面多半已经加载好了，直接尝试填；没加载好时 onPageFinished 会再触发
        if (pendingSharedUrl != null) tryFillSharedUrl()
        // 悬浮窗“小窗”按钮带进来的：进小窗通话
        if (intent?.getBooleanExtra(EXTRA_ENTER_PIP, false) == true) {
            pipArmed = true
            window.decorView.post { enterCallPip() }
        }
    }

    /** 从分享队列取一条待填链接（ShareActivity 存的，进程被杀也不丢）。 */
    private fun checkPendingShare() {
        if (pendingSharedUrl != null) return
        val url = PendingShareStore(this).take() ?: return
        pendingSharedUrl = url
        lastSharedUrl = url
        fillAttempts = 0
    }

    /**
     * 把分享进来的链接填进 muse.ai 的聊天输入框。
     *
     * 网页是 React 应用，输入框是受控组件：直接改 value 不生效，
     * 必须用原生 setter 赋值再派发 input 事件，React 才会认。
     * 输入框也可能是 contenteditable，用 execCommand 插入。
     * 页面是异步渲染的，找不到输入框就隔 1.5 秒重试，最多 6 次；
     * 实在填不上，链接已在剪贴板里（ShareActivity 复制的），长按粘贴即可。
     */
    private fun tryFillSharedUrl() {
        val url = pendingSharedUrl ?: return
        if (!::webView.isInitialized) return
        val message = "读一下这篇：\n$url"
        val js = """
            (function() {
              var text = ${org.json.JSONObject.quote(message)};
              var url = ${org.json.JSONObject.quote(url)};
              // 链接特征串：路径最后一段（如微信文章的短码），页面折叠显示时也能对上
              var token = url.replace(/\/+$/, '').split('/').pop().split('?')[0];
              function count(hay, needle) {
                if (!needle) return 0;
                var n = 0, i = 0;
                while ((i = hay.indexOf(needle, i)) >= 0) { n++; i += needle.length; }
                return n;
              }
              // 发送前基线（防“以前发过同一条链接”误判成功）
              var baseText = count(document.body.innerText || '', token);
              var baseHtml = count(document.body.innerHTML || '', url);
              // 清掉上次分享留下的旧标记，防连续分享时查到旧节点
              document.querySelectorAll('[data-muse-target]').forEach(function(e) {
                e.removeAttribute('data-muse-target');
              });
              // 优先选看得见的 textarea（避开隐藏的镜像框）
              var tas = document.querySelectorAll('textarea');
              var ta = null;
              for (var k = 0; k < tas.length; k++) {
                if (tas[k].offsetParent !== null) { ta = tas[k]; break; }
              }
              if (!ta && tas.length) ta = tas[0];
              if (ta) {
                ta.setAttribute('data-muse-target', '1');
                var setter = Object.getOwnPropertyDescriptor(
                  window.HTMLTextAreaElement.prototype, 'value').set;
                setter.call(ta, text);
                ta.dispatchEvent(new Event('input', {bubbles: true}));
                ta.dispatchEvent(new Event('change', {bubbles: true}));
                ta.focus();
                return (ta.value.indexOf(text) >= 0 ? 'ta-ok' : 'ta-fail') + '|' + baseText + '|' + baseHtml;
              }
              var ce = document.querySelector('[contenteditable="true"]') ||
                       document.querySelector('[role="textbox"]');
              if (ce) {
                ce.setAttribute('data-muse-target', '1');
                ce.focus();
                document.execCommand('insertText', false, text);
                // 富文本编辑器（ProseMirror/Slate 等）靠 InputEvent 同步内部状态
                try {
                  ce.dispatchEvent(new InputEvent('input',
                    {inputType: 'insertText', data: text, bubbles: true}));
                } catch (e) {
                  ce.dispatchEvent(new Event('input', {bubbles: true}));
                }
                return ((ce.innerText || '').indexOf(text) >= 0 ? 'ce-ok' : 'ce-fail') + '|' + baseText + '|' + baseHtml;
              }
              return 'none|' + baseText + '|' + baseHtml;
            })()
        """.trimIndent()
        webView.evaluateJavascript(js) { result ->
            // 返回格式："ta-ok|基线正文次数|基线HTML次数"（带引号）
            val raw = result?.trim('"') ?: ""
            val parts = raw.split("|")
            val status = parts.getOrNull(0) ?: ""
            if (parts.size == 3) {
                baseTextCount = parts[1].toIntOrNull() ?: 0
                baseHtmlCount = parts[2].toIntOrNull() ?: 0
            }
            when (status) {
                "ta-ok", "ce-ok" -> {
                    diagFill = if (status == "ta-ok") "填入成功(textarea)" else "填入成功(富文本)"
                    updateDiag()
                    pendingSharedUrl = null
                    // 确认填上了才启动自动发送（等待/重试逻辑在 JS 里轮询）
                    webView.postDelayed({ clickSendButton() }, 300)
                }
                "ta-fail", "ce-fail" -> {
                    // 找到输入框但没填进去：多半是编辑器没认，多试几次
                    diagFill = "找到输入框但没填进"
                    updateDiag()
                    if (++fillAttempts < 6) {
                        webView.postDelayed({ tryFillSharedUrl() }, 1500)
                    } else {
                        pendingSharedUrl = null
                        Toast.makeText(this, "没填上，链接已复制，长按输入框粘贴", Toast.LENGTH_LONG).show()
                    }
                }
                else -> {
                    diagFill = "没找到输入框"
                    updateDiag()
                    if (++fillAttempts < 6) {
                        webView.postDelayed({ tryFillSharedUrl() }, 1500)
                    } else {
                        pendingSharedUrl = null
                        Toast.makeText(this, "没找到输入框，链接已复制，长按粘贴", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    /** 把诊断结果写进状态栏，方便用户截图/口述告诉我卡在哪一步。 */
    private fun updateDiag() {
        if (::tvStatus.isInitialized) {
            tvStatus.text = "分享诊断：$diagFill / $diagSend"
        }
    }

    /**
     * 自动发送（Gemini 审查后改稳的版本）。
     *
     * 旧版失败原因：发送按钮多半没有 type=submit、固定等 800ms 时按钮可能还禁用着、
     * 单纯 .click() 不触发指针事件。改法全在 JS 里轮询：
     * 输入框附近智能找可用按钮（submit/aria-label/data-testid/最后一个带 SVG 的按钮）
     * → 完整指针事件序列点击；3 秒内找不到就模拟回车发送兜底。
     * 发送后等 4 秒查输入框是否已清空，清空了才报“已发送”，没清就提示手动点。
     */
    private fun clickSendButton() {
        val js = """
            (function() {
              var maxAttempts = 15;
              var attempt = 0;
              function isVisible(el) {
                return !!(el && (el.offsetWidth || el.offsetHeight || el.getClientRects().length));
              }
              function isEnabled(btn) {
                return !btn.disabled && btn.getAttribute('aria-disabled') !== 'true';
              }
              function findSendButton() {
                var input = document.querySelector('[data-muse-target="1"]') ||
                            document.querySelector('textarea') ||
                            document.querySelector('[contenteditable="true"]') ||
                            document.querySelector('[role="textbox"]');
                if (!input) return null;
                var root = input.closest('form') ||
                  (input.parentElement && input.parentElement.parentElement);
                if (!root) return null;
                var selectors = [
                  'button[type="submit"]',
                  'button[aria-label*="Send" i]',
                  'button[aria-label*="发送"]',
                  'button[data-testid*="send" i]',
                  'button[title*="Send" i]',
                  'button[title*="发送"]'
                ];
                for (var i = 0; i < selectors.length; i++) {
                  // 只在输入框附近找，不回退全页（防误点侧边栏/弹窗的提交按钮）
                  var btn = root.querySelector(selectors[i]);
                  if (btn && isVisible(btn) && isEnabled(btn)) return btn;
                }
                // 兜底：输入框容器里最后一个带 SVG 的可用按钮，
                // 但排除麦克风/附件/搜索等图标按钮（防误触）
                var badWords = ['mic', 'voice', 'attach', 'upload', 'search', 'think',
                  '麦克风', '语音', '附件', '上传', '搜索', '思考'];
                var buttons = root.querySelectorAll('button');
                for (var j = buttons.length - 1; j >= 0; j--) {
                  var b = buttons[j];
                  if (!isVisible(b) || !isEnabled(b) || !b.querySelector('svg')) continue;
                  var label = ((b.getAttribute('aria-label') || '') + ' ' +
                               (b.getAttribute('title') || '')).toLowerCase();
                  var bad = false;
                  for (var k = 0; k < badWords.length; k++) {
                    if (label.indexOf(badWords[k]) >= 0) { bad = true; break; }
                  }
                  if (!bad) return b;
                }
                return null;
              }
              function triggerClick(el) {
                var PE = window.PointerEvent || MouseEvent;
                ['pointerdown', 'pointerup'].forEach(function(type) {
                  try {
                    el.dispatchEvent(new PE(type,
                      { bubbles: true, cancelable: true, view: window,
                        pointerId: 1, pointerType: 'touch', isPrimary: true }));
                  } catch (e) {
                    el.dispatchEvent(new MouseEvent(type,
                      { bubbles: true, cancelable: true, view: window }));
                  }
                });
                ['mousedown', 'mouseup'].forEach(function(type) {
                  el.dispatchEvent(new MouseEvent(type,
                    { bubbles: true, cancelable: true, view: window }));
                });
                el.click();
              }
              function triggerEnterFallback() {
                var input = document.querySelector('[data-muse-target="1"]') ||
                            document.querySelector('textarea') ||
                            document.querySelector('[contenteditable="true"]') ||
                            document.querySelector('[role="textbox"]');
                if (!input) return;
                input.focus();
                var eventInit = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13,
                                  bubbles: true, cancelable: true };
                input.dispatchEvent(new KeyboardEvent('keydown', eventInit));
                input.dispatchEvent(new KeyboardEvent('keypress', eventInit));
                input.dispatchEvent(new KeyboardEvent('keyup', eventInit));
              }
              function trySend() {
                var btn = findSendButton();
                if (btn) { triggerClick(btn); return; }
                if (++attempt < maxAttempts) { setTimeout(trySend, 200); }
                else { triggerEnterFallback(); }
              }
              trySend();
              return 'started';
            })()
        """.trimIndent()
        webView.evaluateJavascript(js) { _ ->
            // JS 内部轮询约 3 秒；等 6 秒后验证（给网络和渲染留时间）
            webView.postDelayed({ verifySent() }, 6000)
        }
    }

    /**
     * 验证是否真的发出去了（修 v1.3 假报成功的漏洞，Gemini 二审后加固）。
     * 旧版只看“输入框空了”就报成功——没填上时输入框也是空的，假报。
     * 新版三个条件都满足才算发出：
     * 1）填入时标记的那个输入框已清空（查同一个元素，不查错框）；
     * 2）页面里链接特征串/完整链接的出现次数比发送前基线增加了
     *    （防“以前发过同一条”误判，也防链接被折叠成卡片时查不到原文）。
     */
    private fun verifySent() {
        verifySentOnce(allowRetry = true)
    }

    /** 验证一次；判“没发出（记录里没有）”时隔 3 秒再验一次，防网络慢/渲染慢误判。 */
    private fun verifySentOnce(allowRetry: Boolean) {
        val url = lastSharedUrl ?: return
        val js = """
            (function() {
              var url = ${org.json.JSONObject.quote(url)};
              var token = url.replace(/\/+$/, '').split('/').pop().split('?')[0];
              function count(hay, needle) {
                if (!needle) return 0;
                var n = 0, i = 0;
                while ((i = hay.indexOf(needle, i)) >= 0) { n++; i += needle.length; }
                return n;
              }
              var inputEmpty = true;
              var target = document.querySelector('[data-muse-target="1"]');
              if (target) {
                inputEmpty = target.tagName === 'TEXTAREA'
                  ? target.value.trim() === ''
                  : (target.innerText || '').trim() === '';
              } else {
                var ta = document.querySelector('textarea');
                if (ta) { inputEmpty = ta.value.trim() === ''; }
                else {
                  var ce = document.querySelector('[contenteditable="true"]') ||
                           document.querySelector('[role="textbox"]');
                  if (ce) inputEmpty = (ce.innerText || '').trim() === '';
                }
              }
              var textCount = count(document.body.innerText || '', token);
              var htmlCount = count(document.body.innerHTML || '', url);
              var grew = textCount > $baseTextCount || htmlCount > $baseHtmlCount;
              if (inputEmpty && grew) return 'sent';
              if (!inputEmpty) return 'not-sent';
              return 'lost';
            })()
        """.trimIndent()
        webView.evaluateJavascript(js) { result ->
            when (result) {
                "\"sent\"" -> {
                    diagSend = "已发送(记录里有)"
                    updateDiag()
                    Toast.makeText(this, "已发送给 Muse", Toast.LENGTH_SHORT).show()
                }
                "\"not-sent\"" -> {
                    diagSend = "没发出(还在输入框)"
                    updateDiag()
                    Toast.makeText(this, "已填好，点发送即可", Toast.LENGTH_SHORT).show()
                }
                else -> {
                    if (allowRetry) {
                        // 可能只是还没渲染出来，3 秒后再验一次再下结论
                        webView.postDelayed({ verifySentOnce(allowRetry = false) }, 3000)
                    } else {
                        diagSend = "没发出(记录里没有)"
                        updateDiag()
                        Toast.makeText(this, "没发出去，链接已复制，长按粘贴", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    /** 系统权限弹窗的结果回调（原生 API，等价于 Gradle 版的 registerForActivityResult） */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_MIC -> {
                if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    // 之前被挂起的网页麦克风申请，现在可以放行了
                    pendingPermissionRequest?.let {
                        grantAudioOnly(it)
                        pendingPermissionRequest = null
                    }
                } else {
                    Toast.makeText(this, "没有麦克风权限，语音通话用不了", Toast.LENGTH_LONG).show()
                }
            }
            REQ_NOTIFICATION -> {
                // 通知权限给不给都不影响保活，只刷新状态
            }
        }
        updateStatus()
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
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // 页面加载完：有待填的分享链接就填（React 渲染可能稍晚，函数内会重试）
                checkPendingShare()
                if (pendingSharedUrl != null) {
                    fillAttempts = 0
                    tryFillSharedUrl()
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                // WebView 渲染进程崩溃/被系统回收：不处理的话系统会杀掉整个 App。
                // 销毁旧 WebView、换一个新的重载 muse.ai；Cookie 还在，登录态不丢，
                // 待填链接在 PendingShareStore 里，也不受影响。
                if (view != null && view == webView) {
                    val parent = view.parent as? ViewGroup
                    val params = view.layoutParams
                    parent?.removeView(view)
                    view.destroy()
                    val fresh = WebView(this@MainActivity)
                    fresh.layoutParams = params
                    parent?.addView(fresh)
                    webView = fresh
                    setupWebView()
                    webView.loadUrl(MUSE_URL)
                }
                return true
            }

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
                // 安全加固（ChatGPT 审查建议）：只允许 muse.ai 域名的页面申请麦克风，
                // 聊天里点开的其他网站一律拒绝，防第三方页面偷偷开麦。
                val host = request.origin?.host ?: ""
                if (host != "muse.ai" && !host.endsWith(".muse.ai")) {
                    request.deny()
                    return
                }
                val audioGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (audioGranted) {
                    grantAudioOnly(request)
                } else {
                    // 先存起来，等用户在系统弹窗里点了允许再放行
                    pendingPermissionRequest = request
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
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
            setFloatEnabledPref(false)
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
        startForegroundService(Intent(this, FloatService::class.java))
        setFloatEnabledPref(true)
        updateStatus()
    }

    /** 记住用户是否开过保活：服务被系统杀掉后，状态栏能提示重新开启（异常恢复提示） */
    private fun setFloatEnabledPref(enabled: Boolean) {
        getSharedPreferences("muse_float", MODE_PRIVATE)
            .edit().putBoolean("float_enabled", enabled).apply()
    }

    private fun floatEnabledPref(): Boolean =
        getSharedPreferences("muse_float", MODE_PRIVATE)
            .getBoolean("float_enabled", false)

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
        try {
            unregisterReceiver(pipActionReceiver)
        } catch (e: Exception) {
            // 没注册上过就算了
        }
        super.onDestroy()
    }

    /**
     * 进小窗通话（画中画）：整个网页（含通话的头像/麦克风/扬声器按钮）缩成一个
     * 浮在其他 App 上面的小窗，不重载页面，通话不断；点小窗回到全屏。
     * 小窗上带两个系统按钮：静音、挂断（点了去点网页里的对应按钮）。
     */
    private fun enterCallPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            tvStatus.text = "状态：这台手机系统太旧，不支持小窗"
            return
        }
        pipArmed = true
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(9, 16))
        if (::webView.isInitialized) {
            val rect = Rect()
            webView.getGlobalVisibleRect(rect)
            builder.setSourceRectHint(rect)
        }
        val muteIntent = PendingIntent.getBroadcast(
            this, 10, Intent(ACTION_PIP_MUTE).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val hangupIntent = PendingIntent.getBroadcast(
            this, 11, Intent(ACTION_PIP_HANGUP).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.setActions(
            listOf(
                RemoteAction(
                    Icon.createWithResource(this, android.R.drawable.ic_btn_speak_now),
                    "静音", "静音或取消静音", muteIntent
                ),
                RemoteAction(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    "挂断", "结束通话", hangupIntent
                )
            )
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+：切走 App 时自动进小窗，缩放不闪
            builder.setAutoEnterEnabled(true)
            builder.setSeamlessResizeEnabled(true)
        }
        try {
            enterPictureInPictureMode(builder.build())
        } catch (e: Exception) {
            tvStatus.text = "状态：小窗启动失败，手机可能不支持"
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // 点过“小窗通话”之后，切走 App 自动缩成小窗，通话界面不消失
        if (pipArmed && !inPip) enterCallPip()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        // 小窗里只留网页本身，顶栏藏掉；悬浮球也先藏起来，免得两个窗叠着
        if (::topBar.isInitialized) {
            topBar.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        }
        setFloatBallVisible(!isInPictureInPictureMode)
    }

    private fun setFloatBallVisible(visible: Boolean) {
        if (!FloatService.isRunning) return
        val intent = Intent(this, FloatService::class.java).apply {
            action = FloatService.ACTION_SET_BALL_VISIBLE
            putExtra(FloatService.EXTRA_BALL_VISIBLE, visible)
        }
        startService(intent)
    }

    /**
     * 小窗按钮（静音/挂断）：去点网页通话界面里对应的按钮。
     * 网页按钮没有固定 id，只能按文字/aria-label 猜，点没点上状态栏会写。
     */
    private fun clickWebCallButton(mute: Boolean) {
        if (!::webView.isInitialized) return
        val words = if (mute) {
            listOf("静音", "取消静音", "麦克风", "mute", "microphone")
        } else {
            listOf("挂断", "结束通话", "结束", "hang up", "end call")
        }
        val wordsJson = org.json.JSONArray(words).toString()
        val js = """
            (function() {
              var words = $wordsJson;
              var btns = document.querySelectorAll('button, [role="button"]');
              for (var i = 0; i < btns.length; i++) {
                var b = btns[i];
                var label = ((b.getAttribute('aria-label') || '') + ' ' +
                             (b.getAttribute('title') || '') + ' ' +
                             (b.textContent || '')).toLowerCase();
                for (var j = 0; j < words.length; j++) {
                  if (label.indexOf(words[j].toLowerCase()) >= 0) { b.click(); return 'clicked'; }
                }
              }
              return 'notfound';
            })()
        """.trimIndent()
        webView.evaluateJavascript(js) { result ->
            val ok = result?.contains("clicked") == true
            val what = if (mute) "静音" else "挂断"
            tvStatus.text = if (ok) "状态：小窗已点$what" else "状态：小窗没找到网页的${what}按钮"
        }
    }

    /** 刷新顶栏状态文字和按钮文字 */
    private fun updateStatus() {
        if (!::btnFloat.isInitialized) return
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val overlayOk =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
        btnFloat.text = if (FloatService.isRunning) "关闭悬浮窗" else "开悬浮窗"
        tvStatus.text = when {
            !micOk -> "状态：未给麦克风权限，语音通话无法使用"
            !overlayOk -> "状态：未开悬浮窗权限"
            FloatService.isRunning -> "状态：悬浮窗运行中，切 App 通话不断"
            FloatService.startFailed || floatEnabledPref() -> "状态：保活已被系统停掉，点“开悬浮窗”重新开启"
            else -> "状态：就绪，点“开悬浮窗”开始保活"
        }
    }
}
