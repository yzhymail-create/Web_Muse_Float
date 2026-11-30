package com.ian.musefloat

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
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
 * 5. JS 桥 MuseFloatNotify（与通知功能共用，见工程技术描述 §3.3）：
 *    本版只提供 copyText——网页复制走原生写系统剪贴板（复制修复，
 *    见 ~/workspace/muse-float-notify-research/复制失败分析_20261130.md §3.2）。
 */
class MainActivity : Activity() {

    companion object {
        const val MUSE_URL = "https://muse.ai"
        private const val REQ_MIC = 1
        private const val REQ_NOTIFICATION = 2
    }

    private lateinit var webView: WebView
    private lateinit var btnFloat: Button
    private lateinit var btnReload: Button
    private lateinit var tvStatus: TextView

    // 分享待发送队列（ShareActivity 入队，进程被杀也不丢）
    private lateinit var shareQueue: ShareQueue
    // 正在处理的那一条（填入/发送/验证期间不为 null，防重入）
    private var currentShareItem: ShareItem? = null
    // 每次开始处理一条新分享就递增的尝试令牌：投递延迟回调（填入重试/点击发送/
    // 发送验证）时捕获当前值，回调执行时比对，不一致说明已是上一条（或页面已重建）
    // 的残留回调，直接放弃，防旧回调串台到新条目上误判/重发（双审残余问题）
    private var shareAttemptToken = 0
    // 本次会话已试过且失败的条目 id：不再自动重试，防死循环（下次打开 App 可再试）
    private val triedFailedIds = mutableSetOf<String>()
    // 队列暂停标志：验证判“没发出（还在输入框）”时置位，把输入框留给用户手动点发送，
    // 防止下一条填入把没发出的文字覆盖掉。解除时机：页面加载完成（onPageFinished），
    // 或新分享进来时查到输入框已空（checkInputEmptyThenResume，修冷读审查 🔴1：
    // muse.ai 是单页应用，只靠 onPageFinished 解锁会永久锁死）。
    private var shareQueuePaused = false
    private var fillAttempts = 0
    // 诊断记录：每一步结果写进状态栏，用户试一次就能看出卡在哪（不再瞎猜 DOM）
    private var diagFill = "未填"
    private var diagSend = "未发"
    // 分享结果计数（诊断栏常驻显示）：收到/成功/失败各几次 + 最近一次结果，
    // 让用户随时能看到自己发了几次、成没成；每一次分享都必须有明确反馈，绝不静默
    private var shareReceivedCount = 0
    private var shareSentCount = 0
    private var shareFailedCount = 0
    private var lastShareResult = "暂无"
    // 页面忙等待的截止时间（通话中输入区被替换时用，见 tryFillSharedUrl 的 busy 分支）
    private var busyDeadlineMs = 0L
    // 看门狗（修冷读审查 🟡3）：分享链路最后一次有进展的时间 + 看门狗 Runnable 本体
    private var lastShareProgressMs = 0L
    private var shareWatchdog: Runnable? = null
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
        tvStatus = findViewById(R.id.tv_status)

        setupWebView()
        webView.loadUrl(MUSE_URL)

        // 分享队列：先迁旧版遗留链接，再把上次卡在“发送中”的退回待发送。
        // 这里不直接开始填入——页面还没加载好，填入重试会白烧；
        // 等 onPageFinished 触发 processShareQueue（与旧版行为一致）。
        shareQueue = ShareQueue(this)
        ShareQueue.migrateLegacyIfNeeded(this)
        shareQueue.resetSendingToPending()
        // 诊断计数：队列里已有的条目是之前收到还没发完的，先计入“收到”
        shareReceivedCount = shareQueue.all().size

        btnFloat.setOnClickListener { onFloatButtonClick() }
        btnReload.setOnClickListener {
            // 手动刷新 = “再试一次”的明确信号：清掉本次会话的失败记录，
            // 让失败条目在页面重载后自动重试（修 Gemini 审查问题 2：
            // 之前失败条目只能杀进程重启才能重试）
            triedFailedIds.clear()
            webView.reload()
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
        shareReceivedCount++
        // 用户又分享了一条 = 明确的重试信号：清掉本次会话的失败记录，
        // 让之前失败的条目也能重新自动发送（修冷读审查 🔴2）
        triedFailedIds.clear()
        if (shareQueuePaused) {
            // 队列暂停中（上一条没发出去）：先查输入框里还有没有没发出的文字，
            // 没有才解除暂停——直接解会把用户正准备手动发送的文字顶掉（原 🟡3 的顾虑）；
            // 还没发出就保持暂停并明确告诉用户，不再静默（修冷读审查 🔴1）
            checkInputEmptyThenResume()
        } else {
            processShareQueue()
        }
        updateDiag()
    }

    /**
     * 暂停状态下收到新分享时调用：JS 查当前输入框是否已空。
     * 空（或页面上已无输入框，说明没发出的文字不在了）→ 解除暂停继续发；
     * 输入框里还有文字 → 保持暂停并 Toast 说明原因，绝不静默。
     */
    private fun checkInputEmptyThenResume() {
        if (!::webView.isInitialized) { processShareQueue(); return }
        val js = """
            (function() {
              function visible(el) { return !!(el && el.getClientRects().length > 0 && (el.offsetWidth > 0 || el.offsetHeight > 0)); }
              var tas = document.querySelectorAll('textarea');
              for (var i = 0; i < tas.length; i++) {
                if (visible(tas[i])) return tas[i].value.trim() === '' ? 'empty' : 'has-text';
              }
              var ce = document.querySelector('[contenteditable="true"]');
              if (ce && visible(ce)) return (ce.innerText || '').trim() === '' ? 'empty' : 'has-text';
              // 可见输入框没有时，再查上次填入标记的那个框（可能被通话 UI 盖住了）
              var t = document.querySelector('[data-muse-target="1"]');
              if (t) {
                var v = t.tagName === 'TEXTAREA' ? t.value : (t.innerText || '');
                if (v.trim() !== '') return 'has-text';
              }
              return 'no-input';
            })()
        """.trimIndent()
        webView.evaluateJavascript(js) { result ->
            when (result) {
                "\"empty\"", "\"no-input\"" -> {
                    shareQueuePaused = false
                    updateDiag()
                    processShareQueue()
                }
                else -> {
                    diagSend = "队列暂停中(上一条还没发出去)"
                    updateDiag()
                    Toast.makeText(this, "上一条还没发出去，队列暂停中：先点发送，或点刷新重试", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /**
     * 从分享队列取下一条开始处理（ShareActivity 入队的，进程被杀也不丢）。
     * 正在处理一条时直接返回防重入；取到就标记为发送中并开始填入。
     * 本次会话失败过的条目跳过，防死循环；验证通过才出队（见 verifySentOnce）。
     */
    private fun processShareQueue() {
        // 自动分享只允许在 Muse 页面执行；OAuth/外部网页期间绝不碰表单。
        if (!::webView.isInitialized || !isMusePageUrl(webView.url)) {
            diagSend = "等待返回 Muse 页面"
            updateDiag()
            return
        }
        if (currentShareItem != null) return
        if (shareQueuePaused) return
        if (!::shareQueue.isInitialized) return
        val item = shareQueue.peek(triedFailedIds) ?: return
        currentShareItem = item
        fillAttempts = 0
        // 页面忙（通话中输入区被替换）时最长等 3 分钟，见 tryFillSharedUrl 的 busy 分支
        busyDeadlineMs = System.currentTimeMillis() + 180_000
        shareQueue.markSending(item.id)
        touchShareProgress()
        armShareWatchdog(item.id, ++shareAttemptToken)
        tryFillSharedUrl(shareAttemptToken)
    }

    /**
     * 当前条目处理失败收尾：标记失败保留待重试，本次会话不再自动试，接着处理下一条。
     * reason 是给用户看的失败原因：每次分享失败都必须明确提示，绝不静默。
     */
    private fun failCurrentShareItem(reason: String) {
        val item = currentShareItem ?: return
        cancelShareWatchdog()
        shareQueue.markFailed(item.id)
        triedFailedIds.add(item.id)
        currentShareItem = null
        shareFailedCount++
        lastShareResult = reason
        updateDiag()
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        processShareQueue()
    }

    /** 页面离开 Muse（如 Meta OAuth）时撤销异步发送并把 SENDING 退回 PENDING。 */
    private fun deferShareUntilMuseReturns() {
        if (currentShareItem == null) return
        cancelShareWatchdog()
        shareQueue.resetSendingToPending()
        currentShareItem = null
        shareAttemptToken++
        diagSend = "等待返回 Muse 页面"
        updateDiag()
    }

    /** 结果不明确时保留条目并暂停队列，不误报成功也不覆盖用户输入。 */
    private fun holdCurrentShareForVerification(reason: String) {
        val item = currentShareItem ?: return
        cancelShareWatchdog()
        shareQueue.markFailed(item.id)
        triedFailedIds.add(item.id)
        currentShareItem = null
        shareQueuePaused = true
        shareFailedCount++
        lastShareResult = reason
        diagSend = "发送状态待确认"
        updateDiag()
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
    }

    /** 分享链路有进展时调用（填入/发送/验证任一步有回调），看门狗据此判断是否卡死。 */
    private fun touchShareProgress() {
        lastShareProgressMs = System.currentTimeMillis()
    }

    /**
     * 看门狗（修冷读审查 🟡3）：开始处理一条时启动。
     * 任一 evaluateJavascript 回调丢失时 currentShareItem 永远不清、队列整会话卡死；
     * 这里每 30 秒查一次：超过 30 秒没有任何进展就强制按失败收尾。
     * 页面忙等待期间每 10 秒有一次重查（有进展），不会误杀。
     */
    private fun armShareWatchdog(itemId: String, token: Int) {
        cancelShareWatchdog()
        val r = object : Runnable {
            override fun run() {
                if (currentShareItem?.id != itemId || token != shareAttemptToken) return
                if (System.currentTimeMillis() - lastShareProgressMs >= 30_000) {
                    failCurrentShareItem("发送超时没完成，链接已复制，长按粘贴")
                } else {
                    webView.postDelayed(this, 10_000)
                }
            }
        }
        shareWatchdog = r
        webView.postDelayed(r, 30_000)
    }

    private fun cancelShareWatchdog() {
        if (::webView.isInitialized) shareWatchdog?.let { webView.removeCallbacks(it) }
        shareWatchdog = null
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
    private fun tryFillSharedUrl(token: Int) {
        if (token != shareAttemptToken) return // 上一条的残留回调，放弃
        val url = currentShareItem?.url ?: return
        if (!::webView.isInitialized) return
        if (!isMusePageUrl(webView.url)) {
            deferShareUntilMuseReturns()
            return
        }
        touchShareProgress()
        val message = "读一下这篇：\n$url"
        val js = """
            (function() {
              var text = ${org.json.JSONObject.quote(message)};
              var url = ${org.json.JSONObject.quote(url)};
              // 链接特征串：优先使用文章唯一标识，避免微信文章 /s 这种单字符路径
              var token = (function() {
                try {
                  var parsed = new URL(url);
                  var keys = ['sn', 'mid', 'article_id', 'id'];
                  for (var i = 0; i < keys.length; i++) {
                    var value = parsed.searchParams.get(keys[i]) || '';
                    if (value.length >= 8) return value;
                  }
                  var path = parsed.pathname.replace(/\/+$/, '').split('/').pop() || '';
                  if (path.length >= 8) return path;
                } catch (e) {}
                // 无可靠长标识时使用完整 URL，不能退化成微信文章常见的单字符 /s。
                return url;
              })();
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
              // 只选看得见的 textarea（避开隐藏的镜像框）：
              // 通话中 composer 被通话条替换时，隐藏镜像框写值能过 value 检查但 React 不认，
              // 会假报填入成功再连锁锁死队列（冷读审查 🟡1），所以绝不回退到隐藏框
              var tas = document.querySelectorAll('textarea');
              var ta = null;
              for (var k = 0; k < tas.length; k++) {
                if (tas[k].getClientRects().length > 0 &&
                    (tas[k].offsetWidth > 0 || tas[k].offsetHeight > 0)) { ta = tas[k]; break; }
              }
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
              if (ce && !(ce.getClientRects().length > 0 && (ce.offsetWidth > 0 || ce.offsetHeight > 0))) ce = null; // 隐藏的富文本框同样不认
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
              // 有输入框但全被隐藏（多半在通话）→ busy，延后重查不算失败；
              // DOM 里压根没有输入框（页面还在加载）→ none，走快速重试
              var anyInput = tas.length > 0 ||
                document.querySelector('[contenteditable="true"]') ||
                document.querySelector('[role="textbox"]');
              return (anyInput ? 'busy' : 'none') + '|' + baseText + '|' + baseHtml;
            })()
        """.trimIndent()
        webView.evaluateJavascript(js) { result ->
            if (token != shareAttemptToken) return@evaluateJavascript // 上一条的残留回调，放弃
            touchShareProgress()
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
                    // 确认填上了才启动自动发送（等待/重试逻辑在 JS 里轮询）；
                    // currentShareItem 先不清，验证通过才出队
                    webView.postDelayed({ clickSendButton(token) }, 300)
                }
                "ta-fail", "ce-fail" -> {
                    // 找到输入框但没填进去：多半是编辑器没认，多试几次
                    diagFill = "找到输入框但没填进"
                    updateDiag()
                    if (++fillAttempts < 6) {
                        webView.postDelayed({ tryFillSharedUrl(token) }, 1500)
                    } else {
                        failCurrentShareItem("没填上，链接已复制，长按输入框粘贴")
                    }
                }
                "busy" -> {
                    // 页面忙（多半在通话，输入区被替换）：不算失败、不烧重试次数，
                    // 每 10 秒重查一次，最长等 3 分钟（busyDeadlineMs），超时才判失败
                    diagFill = "页面忙(可能在通话),等输入框回来"
                    updateDiag()
                    if (System.currentTimeMillis() < busyDeadlineMs) {
                        webView.postDelayed({ tryFillSharedUrl(token) }, 10_000)
                    } else {
                        failCurrentShareItem("页面忙（可能在通话），没发出去，链接已复制，长按粘贴")
                    }
                }
                else -> {
                    diagFill = "没找到输入框"
                    updateDiag()
                    if (++fillAttempts < 6) {
                        webView.postDelayed({ tryFillSharedUrl(token) }, 1500)
                    } else {
                        failCurrentShareItem("没找到输入框，链接已复制，长按粘贴")
                    }
                }
            }
        }
    }

    /** 分享计数摘要：收到/成功/失败各几次 + 最近一次结果，诊断栏常驻显示。 */
    private fun shareSummary(): String =
        "分享：收到$shareReceivedCount 成功$shareSentCount 失败$shareFailedCount / 最近：$lastShareResult"

    /** 把诊断结果写进状态栏，方便用户截图/口述告诉我卡在哪一步。 */
    private fun updateDiag() {
        if (::tvStatus.isInitialized) {
            val pauseNote = if (shareQueuePaused) " / 队列暂停中" else ""
            tvStatus.text = "${shareSummary()} / $diagFill / $diagSend$pauseNote"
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
    private fun clickSendButton(token: Int) {
        if (currentShareItem == null) return // 已不在处理任何条目（页面重建等），别乱点
        if (token != shareAttemptToken) return // 上一条的残留回调，放弃
        if (!::webView.isInitialized || !isMusePageUrl(webView.url)) {
            deferShareUntilMuseReturns()
            return
        }
        touchShareProgress()
        val js = """
            (function() {
              // 发送结果回传（修冷读审查 🟡2）：clicked/enter/no-input 写到全局变量，
              // Kotlin 侧 3.5 秒后读回来写进诊断栏，不再静默
              window.__museSendResult = '';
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
                // 查找范围（Gemini 审查）：form 优先；没有 form 时从输入框向上最多找 5 层
                // 容器——现代 React 聊天框按钮与输入框之间常隔 3~4 层 div，只找 2 层会漏；
                // 但不回退全页，防误点侧边栏/弹窗的提交按钮
                var roots = [];
                var form = input.closest('form');
                if (form) roots.push(form);
                var node = input.parentElement;
                for (var d = 0; d < 5 && node && node !== document.body; d++) {
                  roots.push(node);
                  node = node.parentElement;
                }
                if (!roots.length) return null;
                var selectors = [
                  'button[type="submit"]',
                  'button[aria-label*="Send" i]',
                  'button[aria-label*="发送"]',
                  'button[data-testid*="send" i]',
                  'button[title*="Send" i]',
                  'button[title*="发送"]'
                ];
                for (var r = 0; r < roots.length; r++) {
                  for (var i = 0; i < selectors.length; i++) {
                    var btn = roots[r].querySelector(selectors[i]);
                    if (btn && isVisible(btn) && isEnabled(btn)) return btn;
                  }
                }
                // 兜底：输入框容器里最后一个带 SVG 的可用按钮，
                // 但排除麦克风/附件/搜索等图标按钮（防误触）
                var badWords = ['mic', 'voice', 'attach', 'upload', 'search', 'think',
                  '麦克风', '语音', '附件', '上传', '搜索', '思考'];
                var buttons = roots[roots.length - 1].querySelectorAll('button');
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
                if (!isMuseHost()) { window.__museSendResult = 'not-muse'; return; }
                var input = document.querySelector('[data-muse-target="1"]') ||
                            document.querySelector('textarea') ||
                            document.querySelector('[contenteditable="true"]') ||
                            document.querySelector('[role="textbox"]');
                if (!input) { window.__museSendResult = 'no-input'; return; }
                input.focus();
                var eventInit = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13,
                                  bubbles: true, cancelable: true };
                input.dispatchEvent(new KeyboardEvent('keydown', eventInit));
                input.dispatchEvent(new KeyboardEvent('keypress', eventInit));
                input.dispatchEvent(new KeyboardEvent('keyup', eventInit));
                window.__museSendResult = 'enter';
              }
              function trySend() {
                if (!isMuseHost()) { window.__museSendResult = 'not-muse'; return; }
                var btn = findSendButton();
                if (btn) { window.__museSendResult = 'clicked'; triggerClick(btn); return; }
                if (++attempt < maxAttempts) { setTimeout(trySend, 200); }
                else { triggerEnterFallback(); }
              }
              trySend();
              return 'started';
            })()
        """.trimIndent()
        webView.evaluateJavascript(js) { _ ->
            if (token != shareAttemptToken) return@evaluateJavascript // 上一条的残留回调，放弃
            touchShareProgress()
            // JS 内部轮询约 3 秒找按钮；3.5 秒后读它回传的结果写进诊断栏（修冷读审查 🟡2，
            // 不再丢弃返回值静默），再等 2.5 秒验证（总等待与旧版 6 秒一致，给网络和渲染留时间）
            webView.postDelayed({
                if (token != shareAttemptToken) return@postDelayed
                webView.evaluateJavascript("window.__museSendResult || ''") { r ->
                    if (token != shareAttemptToken) return@evaluateJavascript
                    touchShareProgress()
                    diagSend = when (r) {
                        "\"clicked\"" -> "已点发送按钮"
                        "\"enter\"" -> "没找到按钮,已模拟回车"
                        "\"no-input\"" -> "没找到输入框和按钮"
                        else -> "发送结果未知"
                    }
                    updateDiag()
                    webView.postDelayed({ verifySent(token) }, 2500)
                }
            }, 3500)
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
    private fun verifySent(token: Int) {
        verifySentOnce(token, allowRetry = true)
    }

    /** 验证一次；判“没发出（记录里没有）”时隔 3 秒再验一次，防网络慢/渲染慢误判。 */
    private fun verifySentOnce(token: Int, allowRetry: Boolean) {
        if (token != shareAttemptToken) return // 上一条的残留回调，放弃
        val url = currentShareItem?.url ?: return
        if (!::webView.isInitialized || !isMusePageUrl(webView.url)) {
            deferShareUntilMuseReturns()
            return
        }
        touchShareProgress()
        val js = """
            (function() {
              var url = ${org.json.JSONObject.quote(url)};
              var token = (function() {
                try {
                  var parsed = new URL(url);
                  var keys = ['sn', 'mid', 'article_id', 'id'];
                  for (var i = 0; i < keys.length; i++) {
                    var value = parsed.searchParams.get(keys[i]) || '';
                    if (value.length >= 8) return value;
                  }
                  var path = parsed.pathname.replace(/\/+$/, '').split('/').pop() || '';
                  if (path.length >= 8) return path;
                } catch (e) {}
                // 无可靠长标识时使用完整 URL，不能退化成微信文章常见的单字符 /s。
                return url;
              })();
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
            if (token != shareAttemptToken) return@evaluateJavascript // 上一条的残留回调，放弃
            touchShareProgress()
            when (result) {
                "\"sent\"" -> {
                    cancelShareWatchdog()
                    diagSend = "已发送(记录里有)"
                    shareSentCount++
                    lastShareResult = "已发送"
                    updateDiag()
                    Toast.makeText(this, "已发送", Toast.LENGTH_SHORT).show()
                    // 验证通过才出队，然后接着发下一条
                    currentShareItem?.let { shareQueue.markSent(it.id) }
                    currentShareItem = null
                    processShareQueue()
                }
                "\"not-sent\"" -> {
                    cancelShareWatchdog()
                    diagSend = "没发出(还在输入框)"
                    shareFailedCount++
                    lastShareResult = "没发出去(还在输入框)"
                    // 修 Gemini 审查问题 3：只标失败并暂停队列，不立刻处理下一条——
                    // 下一条填入会把用户正准备手动发送的文字覆盖掉。
                    // 恢复时机：页面重载（onPageFinished），或下次分享进来时查到输入框已空
                    // （checkInputEmptyThenResume，修冷读审查 🔴1）；暂停状态在诊断栏可见。
                    currentShareItem?.let {
                        shareQueue.markFailed(it.id)
                        triedFailedIds.add(it.id)
                    }
                    currentShareItem = null
                    shareQueuePaused = true
                    updateDiag()
                    Toast.makeText(this, "没发出去，已填在输入框里，点发送即可（队列暂停中）", Toast.LENGTH_LONG).show()
                }
                else -> {
                    if (allowRetry) {
                        // 可能只是还没渲染出来，3 秒后再验一次再下结论
                        webView.postDelayed({ verifySentOnce(token, allowRetry = false) }, 3000)
                    } else {
                        // 证据不足不等于发送失败：保留条目并暂停，避免误删或连续发送。
                        holdCurrentShareForVerification("发送结果暂时无法确认，队列已暂停，请检查 Muse 对话记录")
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
                    // 被拒也要回复网页的权限请求：不 deny 的话网页 getUserMedia
                    // 会一直挂着等超时（冷读审查 🟡1）
                    pendingPermissionRequest?.deny()
                    pendingPermissionRequest = null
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

        // JS 桥（与通知功能共用，见工程技术描述 §3.3）：本版只提供 copyText，
        // 网页点“复制”时由注入 JS 把文本转过来，原生写系统剪贴板（复制修复）。
        // 桥对 WebView 内任何页面可见，原生侧做来源校验+截断+限流（见 NotifyBridge）。
        webView.addJavascriptInterface(NotifyBridge(), "MuseFloatNotify")

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!isMusePageUrl(url)) {
                    deferShareUntilMuseReturns()
                    diagSend = "登录/外部页面中，分享队列暂停"
                    updateDiag()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!isMusePageUrl(url)) {
                    diagSend = "登录/外部页面中，分享队列暂停"
                    updateDiag()
                    return
                }
                // Muse 页面（重新）加载完成：解除 not-sent 造成的队列暂停
                // （输入框内容状态已随页面刷新而改变，不再怕覆盖）
                shareQueuePaused = false
                // 页面加载完：队列里有待发的就开始处理（React 渲染可能稍晚，填入函数内会重试）
                processShareQueue()
                // 注入复制接管 JS（只对 muse.ai 页面，见 injectCopyHook）
                injectCopyHook(url)
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                // WebView 渲染进程崩溃/被系统回收：不处理的话系统会杀掉整个 App。
                // 销毁旧 WebView、换一个新的重载 muse.ai；Cookie 还在，登录态不丢，
                // 待发链接在 ShareQueue 队列里，也不受影响。
                if (view != null && view == webView) {
                    // 修 Gemini 审查问题 1：重建前先重置分享队列的“正在处理”状态。
                    // 若 currentShareItem 不清，processShareQueue 会被防重入拦住，
                    // 队列永久卡死；卡在 SENDING 的条目也要退回待发送才能重试。
                    currentShareItem = null
                    cancelShareWatchdog()
                    if (::shareQueue.isInitialized) shareQueue.resetSendingToPending()
                    // 递增尝试令牌：旧 WebView 上已投递的延迟回调（填入重试/点击发送/
                    // 发送验证）仍会在主线程触发，靠令牌比对在回调入口直接放弃，
                    // 不会串台到重建后开始处理的新条目上（双审残余问题；修冷读审查 🟡4，
                    // 此前注释写了要递增但代码没做）。
                    // （removeCallbacksAndMessages 是 Handler 的方法、View 上没有，
                    //  曾误加一行导致编译失败，冷读审查 🔴1 已删）
                    shareAttemptToken++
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
                // 来源校验（合并 2.0 WebViewPolicy.isMuseOrigin 的完整判断）：
                // 必须 https、host 在 muse.ai 及其子域名内、端口默认、且不带 userInfo，
                // 防钓鱼域名/仿冒来源骗麦克风。导航不拦（登录跳转要放行），只拦麦克风。
                val origin = request.origin
                val host = origin?.host?.lowercase() ?: ""
                val isMuseOrigin = origin != null &&
                    origin.scheme.equals("https", true) &&
                    (host == "muse.ai" || host.endsWith(".muse.ai")) &&
                    (origin.port == -1 || origin.port == 443) &&
                    origin.userInfo == null
                if (!isMuseOrigin) {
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
     * 网页→原生的桥（与通知功能共用同一个桥对象，见工程技术描述 §3.3）。
     * 本版只提供 copyText（复制修复）；通知的 onNewMessage 后续加在这里。
     *
     * 安全边界三件套（桥对 WebView 内任何页面/iframe 都可见）：
     * 1. 来源校验：当前页面必须是 muse.ai（口径同麦克风校验 isMusePageUrl），
     *    不是就丢弃——聊天里点开的外部网页也能看到桥，不能让它往剪贴板塞东西；
     * 2. 文本截断：最多写 100_000 字符；
     * 3. 限流：两次写入至少间隔 0.5 秒。
     * 方法返回 void，不向页面返回任何数据，页面无法通过桥探测原生状态。
     */
    inner class NotifyBridge {
        private var lastCopyMs = 0L

        @JavascriptInterface
        fun copyText(text: String, requestId: String) {
            // Binder 线程只投递任务；在主线程完成真实写入后回传成功/失败。
            runOnUiThread {
                val id = requestId.filter { it in '0'..'9' }.take(16)
                fun reply(success: Boolean) {
                    if (id.isNotEmpty() && ::webView.isInitialized) {
                        val value = if (success) "true" else "false"
                        webView.evaluateJavascript(
                            "window.__museCopyResolve && window.__museCopyResolve('$id', $value)",
                            null
                        )
                    }
                }
                if (!::webView.isInitialized || !isMusePageUrl(webView.url)) {
                    reply(false)
                    return@runOnUiThread
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastCopyMs < 500) {
                    reply(false)
                    return@runOnUiThread
                }
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("muse-copy", text.take(100_000)))
                    lastCopyMs = now
                    reply(true)
                } catch (_: Exception) {
                    reply(false)
                }
            }
        }
    }

    /**
     * 判断一个页面 URL 是不是 muse.ai（来源校验口径与麦克风校验一致）：
     * 必须 https、host 为 muse.ai 或其子域、端口默认、且不带 userInfo。
     */
    private fun isMusePageUrl(url: String?): Boolean {
        val uri = try {
            Uri.parse(url)
        } catch (e: Exception) {
            return false
        }
        val host = uri.host?.lowercase() ?: return false
        return uri.scheme.equals("https", true) &&
            (host == "muse.ai" || host.endsWith(".muse.ai")) &&
            (uri.port == -1 || uri.port == 443) &&
            uri.userInfo == null
    }

    /**
     * 注入复制接管 JS（复制修复，见复制失败分析 §3.2）：
     * 安卓 WebView 对 navigator.clipboard.writeText 支持不完整、点了会静默失败，
     * 所以在页面里接管 writeText，把文本转给原生桥写系统剪贴板，再返回成功
     * 让页面以为复制成功；另挂 copy 事件兜底（页面走 execCommand('copy') 时，
     * 选区文本就是要复制的内容）。
     *
     * 只对 muse.ai 页面注入：外部页面不注入，免得接管了它的复制、又被原生
     * 来源校验丢弃，反把人家的复制弄坏。JS 侧再查一遍 hostname，双保险。
     * 幂等：JS 首行检查 window.__museCopyInstalled，重载/重建后重复注入无副作用。
     */
    private fun injectCopyHook(url: String?) {
        if (!isMusePageUrl(url)) return
        val js = """
            (function() {
              if (window.__museCopyInstalled) return 'installed';
              window.__museCopyInstalled = true;
              var bridge = window.MuseFloatNotify;
              if (!bridge || typeof bridge.copyText !== 'function') return 'no-bridge';
              var origClipboard = navigator.clipboard || null;
              var origWriteText = (origClipboard && typeof origClipboard.writeText === 'function')
                ? origClipboard.writeText.bind(origClipboard) : null;
              function isMuseHost() {
                var h = location.hostname || '';
                return h === 'muse.ai' || h.endsWith('.muse.ai');
              }
              var nextCopyId = 0;
              var pendingCopies = Object.create(null);
              window.__museCopyResolve = function(id, success) {
                var pending = pendingCopies[String(id)];
                if (!pending) return;
                delete pendingCopies[String(id)];
                if (success) pending.resolve();
                else pending.reject(new Error('native clipboard write failed'));
              };
              function nativeCopy(text) {
                return new Promise(function(resolve, reject) {
                  var id = String(++nextCopyId);
                  pendingCopies[id] = { resolve: resolve, reject: reject };
                  try { bridge.copyText(String(text), id); }
                  catch (e) { delete pendingCopies[id]; reject(e); }
                });
              }
              var shim = function(text) {
                if (!isMuseHost()) {
                  return origWriteText ? origWriteText(text)
                    : Promise.reject(new Error('clipboard unavailable'));
                }
                return nativeCopy(text);
              };
              try {
                // 以原 clipboard 对象为原型建替身：只覆写 writeText，
                // read/write/readText 等其他方法仍走原对象，不把页面弄坏
                var shimClipboard = origClipboard ? Object.create(origClipboard) : {};
                shimClipboard.writeText = shim;
                Object.defineProperty(navigator, 'clipboard', {
                  value: shimClipboard,
                  configurable: true
                });
              } catch (e) { /* 定义失败则只靠下面的 copy 事件兜底 */ }
              document.addEventListener('copy', function() {
                if (!isMuseHost()) return;
                var sel = String(window.getSelection() || '');
                if (sel) { nativeCopy(sel).catch(function() {}); }
              }, true);
              return 'installed';
            })()
        """.trimIndent()
        // 结果不处理：注入装不上也不影响页面本身（页面自己的复制该怎样还怎样）
        webView.evaluateJavascript(js) { }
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
        // 3. 麦克风权限：服务要用 microphone 类型前台服务，API 34 没授麦克风
        //    调 startForeground 会抛 SecurityException，还可能撞 startForegroundService
        //    的 5 秒契约被判 ANR（冷读审查 🟡2）。没授先走权限申请，授了再点一次。
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, "先给麦克风权限，才能开悬浮窗保活", Toast.LENGTH_LONG).show()
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        // 4. 启动前台服务 + 悬浮窗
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
        // 分享队列收尾：卡在 SENDING 的退回待发送，下次打开能重试（冷读审查 🟡3）
        cancelShareWatchdog()
        currentShareItem = null
        if (::shareQueue.isInitialized) shareQueue.resetSendingToPending()
        if (::webView.isInitialized) {
            (webView.parent as? android.view.ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    /** 刷新顶栏状态文字和按钮文字 */
    private fun updateStatus() {
        if (!::btnFloat.isInitialized) return
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val overlayOk =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
        btnFloat.text = if (FloatService.isRunning) "关闭悬浮窗" else "开悬浮窗"
        val base = when {
            !micOk -> "状态：未给麦克风权限，语音通话无法使用"
            !overlayOk -> "状态：未开悬浮窗权限"
            FloatService.isRunning -> "状态：悬浮窗运行中，切 App 通话不断"
            FloatService.startFailed || floatEnabledPref() -> "状态：保活已被系统停掉，点“开悬浮窗”重新开启"
            else -> "状态：就绪，点“开悬浮窗”开始保活"
        }
        // 分享计数常驻：有过分享就把计数附在状态后面，刷新状态时不被冲掉
        val text = if (shareReceivedCount > 0) "$base\n${shareSummary()}" else base
        tvStatus.text = text
    }
}
