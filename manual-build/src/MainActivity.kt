package com.ian.musefloat

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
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
 *    提供 copyText（网页复制走原生写系统剪贴板，复制修复）与
 *    onMonitorMessage（监控通知：带【监控提醒】标记的新消息弹系统通知，
 *    见 ~/workspace/muse-float-notify-research/复制失败分析_20261130.md §3.2）。
 */
class MainActivity : Activity() {

    companion object {
        const val MUSE_URL = "https://muse.ai"
        // 监控提醒通知渠道/通知 ID：与保活渠道 muse_float_keepalive、ID 1/2 分开
        const val MONITOR_CHANNEL_ID = "muse_float_messages"
        // 通话中静默渠道（冷读 🟡4）：低重要性不响铃不振动，通话中改走这个渠道
        const val MONITOR_SILENT_CHANNEL_ID = "muse_float_messages_silent"
        const val MONITOR_NOTIF_ID = 1001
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
    // 防重复（v1.5.1）：发送前查到链接已在对话里而跳过的次数
    private var shareSkippedCount = 0
    // 防重复检查只对每条链接的首次填入尝试做一次（重试时输入框里可能已有
    // 本条文字，查了会误判"已发送"）；记下已查过的条目 id
    private var dupCheckedItemId: String? = null
    private var lastShareResult = "暂无"
    // 复制桥的主 frame 令牌：每次页面加载随机生成，只随注入 JS 发给主 frame；
    // 桥在 Binder 线程读它比对，故 @Volatile（见 NotifyBridge 说明）
    @Volatile
    private var copyToken: String = java.util.UUID.randomUUID().toString()

    // 当前页面 URL 缓存：桥在 Binder 线程同步做来源校验时读它，
    // onPageFinished 与 doUpdateVisitedHistory（单页应用切页）更新，故 @Volatile
    @Volatile
    private var currentPageUrl: String? = null

    // ---- 监控通知（工程技术描述 §3–§5，2026-12-01 实施）----
    // Activity 是否在前台：前台时用户正看着对话，不弹通知（§3.5/§5.3）。
    // 桥在 Binder 线程读它，故 @Volatile；onResume/onPause 维护。
    @Volatile
    private var isForeground = false
    // 通知监听 JS 是否已注入成功（诊断栏显示，锚点失效时一眼能看出来）
    @Volatile
    private var notifyListenerInstalled = false
    // 已弹通知计数 + 最近一次时间（诊断栏留痕）；30 秒限流窗口内合并的条数
    private var notifyCount = 0
    private var notifyMergeCount = 0
    private var lastNotifyMs = 0L
    private var lastNotifyTimeText = "暂无"
    private var lastChatSendFailText = ""
    // JS 扫描心跳（onScanReport）：最近一次扫描结果与时间，诊断栏显示
    private var lastScanReportText = ""
    private var lastScanReportTimeText = ""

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

        // 监控提醒的通知渠道先建好（幂等，重复调无副作用）：
        // 渠道独立于保活渠道，保活是 IMPORTANCE_LOW 不弹窗，监控提醒要弹横幅
        createMonitorChannel()

        setupWebView()
        webView.loadUrl(MUSE_URL)
        // 保活解绑（2026-12-01 用户定）：打开 Float 就自动保活，不再绑在悬浮窗按钮上
        startKeepaliveIfNeeded()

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
        if (currentShareItem != null) return
        if (shareQueuePaused) return
        if (!::shareQueue.isInitialized) return
        // 页面来源限制（v1.5.1，ChatGPT 审查问题 1）：只在 muse.ai 页面执行分享任务；
        // 登录跳转等非 Muse 页面不启动，条目留在队列里，回到 Muse 页由
        // onPageFinished 再次调本函数自动恢复，不删任务、不算失败。
        if (!isMusePageUrl(currentPageUrl)) {
            diagFill = "不在 Muse 页面，等回来再发"
            updateDiag()
            return
        }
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
        // 失败条目重试时重查防重复（v1.5.1 冷读 🟢4）：若其实已发送成功
        // （验证误判），重试前查到已在对话里就跳过，不重发
        dupCheckedItemId = null
        shareQueue.markFailed(item.id)
        triedFailedIds.add(item.id)
        currentShareItem = null
        shareFailedCount++
        lastShareResult = reason
        updateDiag()
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        processShareQueue()
    }

    /**
     * 因不在 Muse 页面而暂停当前条目（v1.5.1，ChatGPT 审查问题 1）：
     * 条目退回 PENDING 留在队列（不算失败、不提示），回到 Muse 页后
     * 由 onPageFinished 触发 processShareQueue 自动恢复。
     */
    private fun pauseCurrentItemForPage() {
        val item = currentShareItem ?: return
        cancelShareWatchdog()
        // 递增尝试令牌一次性作废在途回调（v1.5.1 冷读 🟢1），不靠各入口空检查兜底
        shareAttemptToken++
        shareQueue.markPending(item.id)
        currentShareItem = null
        diagFill = "不在 Muse 页面，等回来再发"
        updateDiag()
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
                    // 超时先查页面（v1.5.1 冷读 🟡2）：中途跳去登录页不是发送失败，
                    // 暂停等回来，不标失败、不弹误导提示
                    if (!isMusePageUrl(currentPageUrl)) pauseCurrentItemForPage()
                    else failCurrentShareItem("发送超时没完成，链接已复制，长按粘贴")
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
        val item = currentShareItem ?: return
        if (!::webView.isInitialized) return
        // 页面来源限制（v1.5.1，ChatGPT 审查问题 1）：填入前再查一次，
        // 不在 Muse 页就暂停本条等回来，不往登录页等页面填内容
        if (!isMusePageUrl(currentPageUrl)) { pauseCurrentItemForPage(); return }
        touchShareProgress()
        // 防重复（v1.5.1）：每条链接首次填入尝试前，先查它是否已在当前对话里
        // （可能已发送成功但验证误判失败、或用户已在网页版手动发过）；
        // 已在就跳过不重发。只查首次：重试时输入框里可能已有本条文字，
        // 查了会误判。查完（无论结果）都记下 id，后续重试不再查。
        if (dupCheckedItemId != item.id) {
            dupCheckedItemId = item.id
            checkAlreadyInChat(token, item.url) { already ->
                if (already) skipDuplicateItem() else doFillSharedUrl(token)
            }
            return
        }
        doFillSharedUrl(token)
    }

    /**
     * 查链接是否已出现在当前对话页面里（防重复用）。
     * 数完整 URL 在页面文本+HTML 中的出现次数，计数前先把输入框类元素
     * 从克隆里去掉，避免把输入框里待发的文字算成"已发送"。
     * 查不到/出错时按"不在"处理，宁可照常发送也不误跳过。
     */
    private fun checkAlreadyInChat(token: Int, url: String, done: (Boolean) -> Unit) {
        val js = """
            (function() {
              var url = ${org.json.JSONObject.quote(url)};
              var clone = document.body.cloneNode(true);
              // 裸 contenteditable（空值）也可编辑，选择器不带 ="true"（冷读 🟢2）
              clone.querySelectorAll('textarea, input, [contenteditable], [role="textbox"]')
                .forEach(function(e) { e.remove(); });
              var hay = (clone.textContent || '') + '\n' + (clone.innerHTML || '');
              // URL 带 & 时 innerHTML 里是 &amp; 形式，两种都数（冷读 🟢3）
              var esc = url.replace(/&/g, '&amp;');
              function count(hay, needle) {
                var n = 0, i = 0;
                while ((i = hay.indexOf(needle, i)) >= 0) { n++; i += needle.length; }
                return n;
              }
              return count(hay, url) + (esc === url ? 0 : count(hay, esc));
            })()
        """.trimIndent()
        webView.evaluateJavascript(js) { result ->
            if (token != shareAttemptToken) return@evaluateJavascript // 上一条的残留回调，放弃
            touchShareProgress()
            val n = result?.trim('"')?.toIntOrNull() ?: 0
            done(n > 0)
        }
    }

    /** 防重复命中收尾：链接已在对话里，跳过发送直接出队，诊断栏留痕。 */
    private fun skipDuplicateItem() {
        val item = currentShareItem ?: return
        cancelShareWatchdog()
        shareQueue.markSent(item.id)
        currentShareItem = null
        shareSkippedCount++
        lastShareResult = "已在对话里，跳过重复"
        diagSend = "已在对话里,跳过重复"
        updateDiag()
        processShareQueue()
    }

    private fun doFillSharedUrl(token: Int) {
        if (token != shareAttemptToken) return // 上一条的残留回调，放弃
        val url = currentShareItem?.url ?: return
        if (!::webView.isInitialized) return
        touchShareProgress()
        val message = "读一下这篇：\n$url"
        val js = """
            (function() {
              var text = ${org.json.JSONObject.quote(message)};
              var url = ${org.json.JSONObject.quote(url)};
              // 链接特征串：路径最后一段（如微信文章的短码），页面折叠显示时也能对上
              // token 智能派生（采纳 ChatGPT fix/v1.5.1）：优先取 query 参数
              // sn/mid/article_id/id 中 ≥8 字符的，其次路径最后一段 ≥8 的，
              // 都没有就用完整 URL。保证 token 长且唯一，避免退化成 /s 这类
              // 单字符或日期等常见串导致计数噪声。基线与验证两处必须逐字一致。
              function deriveToken(u) {
                try {
                  var parsed = new URL(u);
                  var keys = ['sn', 'mid', 'article_id', 'id'];
                  for (var i = 0; i < keys.length; i++) {
                    var v = parsed.searchParams.get(keys[i]);
                    if (v && v.length >= 8) return v;
                  }
                  var seg = parsed.pathname.split('/').filter(function(s) { return s; }).pop() || '';
                  if (seg.length >= 8) return seg;
                  return u;
                } catch (e) { return u; }
              }
              var token = deriveToken(url);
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
                // 暂停恢复后重填防重复插入（v1.5.1 冷读 🟡3）：富文本是追加插入，
                // 输入框里已有同一段文字就直接算填好，不再插第二遍
                if ((ce.innerText || '').indexOf(text) >= 0) {
                  return 'ce-ok|' + baseText + '|' + baseHtml;
                }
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
        "分享：收到$shareReceivedCount 成功$shareSentCount 跳过$shareSkippedCount 失败$shareFailedCount / 最近：$lastShareResult"

    /** 把诊断结果写进状态栏，方便用户截图/口述告诉我卡在哪一步。 */
    private fun updateDiag() {
        if (::tvStatus.isInitialized) {
            val pauseNote = if (shareQueuePaused) " / 队列暂停中" else ""
            tvStatus.text = "${shareSummary()} / $diagFill / $diagSend$pauseNote / ${notifySummary()}"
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
        // 页面来源限制（v1.5.1）：点发送前再查一次，页面已跳走就暂停本条，
        // 绝不在非 Muse 页面上点按钮/模拟回车
        if (!isMusePageUrl(currentPageUrl)) { pauseCurrentItemForPage(); return }
        touchShareProgress()
        val js = """
            (function() {
              // 发送结果回传（修冷读审查 🟡2）：clicked/enter/no-input 写到全局变量，
              // Kotlin 侧 3.5 秒后读回来写进诊断栏，不再静默
              window.__museSendResult = '';
              var maxAttempts = 15;
              var attempt = 0;
              // 轮询窗口守卫（采纳 ChatGPT fix/v1.5.1）：JS 轮询约 3 秒找按钮，
              // 期间页面跳走会在新页面误点；每次尝试前先确认还在 muse.ai
              function isMuseHost() {
                return /(^|\.)muse\.ai$/i.test(location.hostname);
              }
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
                        "\"not-muse\"" -> "页面已跳走,已暂停"
                        else -> "发送结果未知"
                    }
                    updateDiag()
                    // 轮询期间页面跳走（isMuseHost 守卫命中）：暂停本条等回来，
                    // 不再走验证（采纳 ChatGPT fix/v1.5.1）
                    if (r == "\"not-muse\"") { pauseCurrentItemForPage(); return@evaluateJavascript }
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
        // 页面来源限制（v1.5.1 冷读 🟡2）：验证窗口约 12 秒，期间跳去登录页
        // 不是发送失败，暂停本条等回来，不在登录页跑验证 JS 误判 lost
        if (!isMusePageUrl(currentPageUrl)) { pauseCurrentItemForPage(); return }
        touchShareProgress()
        val js = """
            (function() {
              var url = ${org.json.JSONObject.quote(url)};
              // token 智能派生（采纳 ChatGPT fix/v1.5.1）：优先取 query 参数
              // sn/mid/article_id/id 中 ≥8 字符的，其次路径最后一段 ≥8 的，
              // 都没有就用完整 URL。保证 token 长且唯一，避免退化成 /s 这类
              // 单字符或日期等常见串导致计数噪声。基线与验证两处必须逐字一致。
              function deriveToken(u) {
                try {
                  var parsed = new URL(u);
                  var keys = ['sn', 'mid', 'article_id', 'id'];
                  for (var i = 0; i < keys.length; i++) {
                    var v = parsed.searchParams.get(keys[i]);
                    if (v && v.length >= 8) return v;
                  }
                  var seg = parsed.pathname.split('/').filter(function(s) { return s; }).pop() || '';
                  if (seg.length >= 8) return seg;
                  return u;
                } catch (e) { return u; }
              }
              var token = deriveToken(url);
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
              // token 太短（如日期、article）时正文计数噪声大，只认完整 URL 的 html 计数
              // （v1.5.1，ChatGPT 审查问题 2 的真弱点小修）
              var grew = htmlCount > $baseHtmlCount ||
                         (token.length >= 6 && textCount > $baseTextCount);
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
                        diagSend = "没发出(记录里没有)"
                        failCurrentShareItem("没发出去，链接已复制，长按粘贴")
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

        // JS 桥（与通知功能共用，见工程技术描述 §3.3）：提供 copyText 与 onMonitorMessage，
        // 网页点“复制”时由注入 JS 把文本转过来，原生写系统剪贴板（复制修复）。
        // 桥对 WebView 内任何页面可见，原生侧做来源校验+截断+限流（见 NotifyBridge）。
        webView.addJavascriptInterface(NotifyBridge(), "MuseFloatNotify")

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                // 主动暂停（采纳 ChatGPT fix/v1.5.1）：导航一离开 Muse 页就暂停
                // 在途条目，不等下一次填入/发送检查点被动发现；
                // pauseCurrentItemForPage 幂等，无在途条目直接返回
                if (!isMusePageUrl(url)) {
                    pauseCurrentItemForPage()
                    // 离开 Muse 页监听 JS 已随旧页面没了，诊断别再显示"已装"（冷读 🟢5）
                    notifyListenerInstalled = false
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // 先更新当前 URL 缓存再处理队列（v1.5.1 冷读 🟡1）：processShareQueue
                // 的页面检查读这个缓存，若在它之后才更新，回到 Muse 页时可能读到
                // 旧的登录页 URL 而误判暂停，之后又没人再触发队列。
                currentPageUrl = url
                // 页面（重新）加载完成：解除 not-sent 造成的队列暂停
                // （输入框内容状态已随页面刷新而改变，不再怕覆盖）
                shareQueuePaused = false
                // 页面加载完：队列里有待发的就开始处理（React 渲染可能稍晚，填入函数内会重试）
                processShareQueue()
                // 注入复制接管 JS（只对 muse.ai 页面，见 injectCopyHook）
                injectCopyHook(url)
                // 注入监控通知监听 JS（只对 muse.ai 页面，见 injectNotifyListener）
                injectNotifyListener(url)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                // 单页应用站内切页不走 onPageFinished，这里跟上当前 URL，
                // 供复制桥的来源校验读缓存（见 NotifyBridge）
                currentPageUrl = url
                // 回到 Muse 页时恢复队列（v1.5.1 冷读 🟡1）：返回键走 bfcache 等
                // 路径不保证触发 onPageFinished；processShareQueue 自带防重入，
                // 重复调用无副作用。
                if (isMusePageUrl(url)) processShareQueue()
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
                    // 崩溃重建后同一条目重试要重查防重复（v1.5.1 冷读 🟢5）
                    dupCheckedItemId = null
                    // WebView 重建后监听 JS 要等新页面 onPageFinished 重注入，
                    // 这期间诊断别显示"已装"（通知冷读 🟢5）
                    notifyListenerInstalled = false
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
     * 提供 copyText（复制修复）与 onMonitorMessage（监控通知，2026-12-01 加）。
     *
     * 安全边界（桥对 WebView 内任何 frame 都可见，含页面内嵌的跨域 iframe）：
     * 1. 主 frame 令牌：copyToken 每次页面加载随机生成，只随注入 JS 发给主 frame
     *    （evaluateJavascript 只在主 frame 执行）；跨域 iframe 拿不到令牌
     *    （同源策略隔离），同源 iframe 与主页面同信任域、可接受（冷读审查 🔴1）；
     * 2. 来源校验：当前页面 URL 必须是 muse.ai（口径同麦克风校验 isMusePageUrl）；
     * 3. 文本截断：最多写 100_000 字符（JS 侧先截、原生侧再截）；
     * 4. 限流：两次写入至少间隔 150ms。
     * 校验同步做并返回 Boolean：页面据返回值走自己的成功/失败提示，不再假成功
     * （冷读审查 🟡2）。不向页面返回任何其他数据。
     */
    inner class NotifyBridge {
        @Volatile
        private var lastCopyMs = 0L
        // onMonitorMessage 桥层限流（冷读 🟡6）：两次接受至少隔 1 秒，
        // Binder 线程用 @Volatile 时间戳比对，超限直接 return，照 copyText 写法
        @Volatile
        private var lastMonitorMs = 0L
        private var lastProbeMs = 0L

        @JavascriptInterface
        fun copyText(text: String?, token: String?): Boolean {
            // 同步校验（Binder 线程）：任一不过返回 false
            if (text.isNullOrEmpty()) return false
            if (token == null || token != copyToken) return false
            if (!isMusePageUrl(currentPageUrl)) return false
            val now = SystemClock.elapsedRealtime()
            if (now - lastCopyMs < 150) return false
            lastCopyMs = now
            val toWrite = text.take(100_000)
            // 同步写入并返回真实结果（v1.5.1，ChatGPT 审查问题 3）：此前切主线程
            // 异步写、提前 return true，写入真失败时网页会假成功。ClipboardManager
            // 是系统服务调用，Binder 线程可直接调；失败返回 false 让页面走失败提示。
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("muse-copy", toWrite))
                true
            } catch (e: Exception) {
                Log.w("MuseFloat", "copyText write failed", e)
                false
            }
        }

        /**
         * 监控通知入口：注入的监听 JS 发现带【监控提醒】标记的新助手消息时调这里，
         * snippet 是已剥掉标记前缀的摘要文本（JS 侧已截断，原生侧再截一次）。
         *
         * 安全边界与 copyText 同一套（自查 🔴1）：必须带主 frame 令牌——
         * @JavascriptInterface 回调不带调用方来源，页面内嵌的跨域 iframe 也能调桥，
         * 光查 webView.url 挡不住 iframe；令牌只随注入发给主 frame，跨域 iframe
         * 拿不到（同源策略隔离），校验不过直接丢弃。再叠加来源校验（当前页必须是
         * muse.ai）、文本截断、原生侧去重+限流（见 handleMonitorMessage）。
         * 记录在案（冷读 🟢6）：令牌放在 window 全局，主 frame 内页面自身脚本
         * 也能读到并伪造监控通知，属已接受风险——令牌防的是跨域 iframe，
         * 不是页面本身，别误以为令牌能防页面自己。
         * 异常全兜住：桥方法抛异常会崩 App，这里不许抛。
         */
        @JavascriptInterface
        /**
         * 返回是否接受（2026-12-01 外部审查）：JS 侧据此决定记不记 seen——
         * 被拒（令牌/来源/限流）不记 seen，留待复查重试，不再一报就永久吞掉。
         * true 只表示"桥已接受并交给主线程处理"，不代表横幅已显示（见诊断栏渠道状态）。
         */
        fun onMonitorMessage(snippet: String?, token: String?): Boolean {
            try {
                if (snippet.isNullOrBlank()) return false
                if (token == null || token != copyToken) return false
                if (!isMusePageUrl(currentPageUrl)) return false
                // 桥层限流（冷读 🟡6）：两次接受至少隔 1 秒，超限拒绝（JS 会重试），
                // 不进主线程做 prefs 读+落盘（30 秒合并只压响铃，不压调用本身）
                val now = SystemClock.elapsedRealtime()
                if (now - lastMonitorMs < 1000) return false
                lastMonitorMs = now
                val text = snippet.replace(Regex("\\s+"), " ").trim().take(200)
                if (text.isEmpty()) return false
                // 桥在 Binder 线程被调用，发通知和改诊断都切回主线程
                runOnUiThread { handleMonitorMessage(text) }
                return true
            } catch (e: Exception) {
                Log.w("MuseFloat", "onMonitorMessage failed", e)
                return false
            }
        }

        /**
         * 扫描心跳（2026-12-01）：JS 每次扫描后把 lastScanInfo 报过来，
         * 诊断栏显示最近一次扫描时间和结果——截图即可判断 JS 是否活着。
         */
        @JavascriptInterface
        fun onScanReport(info: String?) {
            try {
                val text = (info ?: "").take(120)
                runOnUiThread {
                    lastScanReportText = text
                    lastScanReportTimeText = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())
                    updateDiag()
                }
            } catch (e: Exception) {
                Log.w("MuseFloat", "onScanReport failed", e)
            }
        }

        /**
         * 探活应答入口（§5.7）：JS 发现【Float探活】消息时调这里，原生侧不弹通知，
         * 只往对话发一条应答（带 JS 扫描诊断），让助手侧确认 Float 活着且监听在工作。
         * 安全边界同 onMonitorMessage：主 frame 令牌 + 来源校验 + 限流 + 文本截断。
         */
        @JavascriptInterface
        fun onProbeAck(diag: String?, token: String?) {
            try {
                if (token == null || token != copyToken) return
                if (!isMusePageUrl(currentPageUrl)) return
                val now = SystemClock.elapsedRealtime()
                if (now - lastProbeMs < 1000) return
                lastProbeMs = now
                val text = (diag ?: "").replace(Regex("\\s+"), " ").trim().take(300)
                runOnUiThread {
                    val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA)
                        .format(java.util.Date())
                    sendChatText(
                        "【Float回执】探活应答（$time）" +
                            if (text.isNotEmpty()) " 诊断：$text" else ""
                    )
                }
            } catch (e: Exception) {
                Log.w("MuseFloat", "onProbeAck failed", e)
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
        return "https".equals(uri.scheme, true) &&
            (host == "muse.ai" || host.endsWith(".muse.ai")) &&
            (uri.port == -1 || uri.port == 443) &&
            uri.userInfo == null
    }

    /**
     * 注入复制接管 JS（复制修复，见复制失败分析 §3.2）：
     * 安卓 WebView 对 navigator.clipboard.writeText 支持不完整、点了会静默失败，
     * 所以在页面里接管 writeText，把文本转给原生桥写系统剪贴板；另挂 copy
     * 事件兜底（页面走 execCommand('copy') 时，选区文本就是要复制的内容）。
     *
     * 只对 muse.ai 页面注入：外部页面不注入，免得接管了它的复制、又被原生
     * 来源校验丢弃，反把人家的复制弄坏。JS 侧再查一遍 hostname，双保险。
     * 幂等：JS 首行检查 window.__museCopyInstalled，重载/重建后重复注入无副作用。
     * 令牌每次页面加载轮换，只发给主 frame（见 NotifyBridge 说明）。
     */
    private fun injectCopyHook(url: String?) {
        if (!isMusePageUrl(url)) return
        val token = java.util.UUID.randomUUID().toString()
        copyToken = token
        val js = """
            (function() {
              // 令牌先更新再查幂等：同窗二次注入（bfcache 恢复/重复回调）时 shim 已装好，
              // 但原生侧令牌已轮换，必须把新令牌递给已装的 shim（复审 🟡1）
              window.__museCopyToken = '$token';
              if (window.__museCopyInstalled) return 'installed';
              var bridge = window.MuseFloatNotify;
              if (!bridge || typeof bridge.copyText !== 'function') return 'no-bridge';
              window.__museCopyInstalled = true;
              var origClipboard = navigator.clipboard || null;
              var origWriteText = (origClipboard && typeof origClipboard.writeText === 'function')
                ? origClipboard.writeText.bind(origClipboard) : null;
              function isMuseHost() {
                var h = location.hostname || '';
                return h === 'muse.ai' || h.endsWith('.muse.ai');
              }
              var shim = function(text) {
                if (!isMuseHost()) {
                  return origWriteText ? origWriteText(text)
                    : Promise.reject(new Error('clipboard unavailable'));
                }
                var ok = false;
                try { ok = bridge.copyText(String(text).slice(0, 100000), window.__museCopyToken); }
                catch (e) { ok = false; }
                if (ok) return Promise.resolve();
                return origWriteText ? origWriteText(text)
                  : Promise.reject(new Error('copy rejected'));
              };
              try {
                if (origClipboard) {
                  // 直接在原 clipboard 对象上覆写 writeText：换成替身对象会让
                  // read/write/readText 过不了原生 brand check 抛 Illegal
                  // invocation（冷读审查 🟡1 实测）
                  Object.defineProperty(origClipboard, 'writeText', {
                    value: shim, configurable: true, writable: true
                  });
                } else {
                  Object.defineProperty(navigator, 'clipboard', {
                    value: { writeText: shim }, configurable: true
                  });
                }
              } catch (e) { /* 定义失败则只靠下面的 copy 事件兜底 */ }
              // 兜底：页面走 execCommand('copy') 时 copy 事件里能拿到选区文本。
              // 已知边界：若页面在自有 copy 监听里 setData 自定义文本（与选区不同），
              // 我方原生写入可能后到并覆盖页面数据；聊天复制按钮此写法概率低（冷读 🟢5）
              document.addEventListener('copy', function() {
                if (!isMuseHost()) return;
                var sel = String(window.getSelection() || '');
                if (sel) {
                  try { bridge.copyText(sel.slice(0, 100000), window.__museCopyToken); } catch (e) {}
                }
              }, true);
              return 'installed';
            })()
        """.trimIndent()
        webView.evaluateJavascript(js) { result ->
            // 装不上时留个日志，真机排查能分清是没装上还是页面没走 writeText（冷读 🟢3）
            Log.i("MuseFloat", "copy hook inject: $result")
        }
    }

    /**
     * 注入监控通知监听 JS（工程技术描述 §3.1/§3.2/§4.1）：
     * MutationObserver 盯页面 DOM，发现以【监控提醒】开头的新助手消息，
     * 经桥调 onMonitorMessage 弹系统通知；普通回复不带标记、永远不弹。
     *
     * 已知限制（自查 🔴2，写死在案）：JS 只能看到当前打开的对话页面，
     * 监控消息若发在别的对话（Float 正开着其他对话），这里看不到、不会弹；
     * 内容不丢，用户切回主对话能看到。第一版接受此限制，第二步再议。
     *
     * 防误弹（自查 🔴3）：注入后先建基线（页面上已有的带标记消息只记录不弹），
     * 切对话时静默重建基线，流式输出等文本稳定 3 秒再判定（冷读 🟡3）。
     * 历史误弹三件套（冷读 🔴1）：注入后 5 秒基线窗口只记录不上报；
     * 单次新增带标记块 >3 个视为批量渲染只记 seen；新增块位置在已有
     * 消息之前（向上懒加载）只记 seen。
     * JS 独立文件留痕：~/workspace/muse-float-notify-research/notify_listener.js
     * （改 JS 先改该文件过 node --check，再同步嵌入此处，冷读 🟢8）。
     * 只对 muse.ai 页面注入（与 injectCopyHook 同一个域名门）。
     * 令牌不单独发：JS 每次调桥时动态读 window.__museCopyToken，
     * 与 copyText 共用同一套主 frame 令牌（injectCopyHook 每次加载轮换）。
     * JS 先写成独立文件过 node --check 再嵌入（工作区铁律，自查 🟡9）。
     */
    private fun injectNotifyListener(url: String?) {
        if (!isMusePageUrl(url)) return
        val js = """
            (function() {
            if (window.__museNotifyInstalled) return 'installed';
            var bridge = window.MuseFloatNotify;
            if (!bridge || typeof bridge.onMonitorMessage!== 'function') return 'no-bridge';
            window.__museNotifyInstalled = true;

            var MARKER = '【监控提醒】';
            var PROBE = '【Float探活】';
            var probeAcked = [];
            // 已见过的带标记消息哈希：基线（注入时页面上已有的）+ 本会话已上报的，
            // 都记在这里，只对之后新出现的上报（自查 🔴3：切对话/历史加载不误弹）
            // 记录在案（冷读 🟢7）：seen 无界增长，只记带标记消息的哈希、量级小；
            // 原生侧还有一层持久化去重兜底，本轮不改。
            var seen = {};
            var baselineDone = false;
            // 基线窗口（冷读 🔴1①）：注入后 5 秒内只记录不上报，慢渲染迟到的历史消息不误弹
            var baselineUntil = Date.now() + 5000;
            var lastPath = location.pathname;
            var scanTimer = null;
            var baselineTimer = null;
            var recheckTimer = null;
            // 已见块里文档顺序最靠后的一个元素（懒加载方向判定用，冷读 🔴1③）
            var lastSeenEl = null;
            // 流式稳定性待复查表：元素 -> 上次见到的文本长度（冷读 🟡3）
            var pendingLens = [];
            // 文本级稳定性：哈希 -> 长度（页面重渲染换元素时不重置，2026-12-01）
            var pendingTexts = {};
            // 桥拒绝重试计数：哈希 -> 次数（超 5 次放弃，防无限复查）
            var retryCounts = {};
            // 上次扫描结果（探活诊断带出，定位卡在哪一步）
            var lastScanInfo = '无';
            // 防抖最长等待起点（活跃对话里防抖被一直重置会饿死判定）
            var firstMutAt = 0;

            function hashOf(s) {
            var h = 5381;
            for (var i = 0; i < s.length; i++) { h = ((h << 5) + h + s.charCodeAt(i)) | 0;}
            return 'h' + h + '_' + s.length;
            }

            // 找“最深的、以标记开头的元素”：消息正文容器。
            // 不绑死某个选择器（页面结构真机才知道），用文本特征找，页面改版只伤一层。
            // 现状说明（冷读 🟡2，本轮未收紧）：现判定认“任意段落开头”，不认“消息开头”，
            // 普通回复中间某段以标记开头（如讨论本功能时贴示例）也会命中。
            // 收紧到消息级要先在真机上拿到消息容器的结构特征定锚，待真机 DOM 后再改，
            // 不要当成已修。
            // 性能：判定已改为全页扫（2026-12-01，roots 覆盖会漏节点，见 scheduleScan），
            // 本函数按传入 roots 扫（判定/复查都传 document.body）；预筛用 textContent
            // （不触发布局），命中候选才读 innerText。长对话全页扫的开销记录在案（冷读 🟡3），
            // 优化（累积 roots 去重）留下一轮，本轮先保不漏。
            function findMarkerBlocks(roots, marker) {
            var out = [];
            function consider(el) {
            var tag = el.tagName;
            if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'TEXTAREA' || tag === 'INPUT') return;
            // 输入区里的文字不算消息（用户自己打的标记不弹）；
            // 裸 contenteditable（空值）也可编辑，选择器不带 ="true"（冷读 🟡1 部分，
            // 与 v1.5.1 冷读 🟢2 同一教训）。
            // 2026-12-01 放宽：去掉 form——消息列表若在 form 里会被整片挡掉，
            // 输入区靠 textarea/[contenteditable] 已够
            if (el.closest && el.closest('textarea, [contenteditable]')) return;
            // 能识别出是用户消息的跳过。现状（冷读 🟡1 部分）：data-role/data-author
            // 是猜测属性，muse.ai 真实 DOM 未验证过，识别不出时靠标记约定
            // （只有助手发标记）；真实判别特征待真机 DOM 定锚，本轮不动。
            if (el.closest && el.closest('[data-role="user"], [data-author="user"]')) return;
            // 预筛（2026-12-01 放宽）：textContent 含标记才读 innerText——原要求
            // textContent 以标记开头，气泡里若有隐藏标签/头像文字在前会被误杀；
            // 含标记 + innerText 以标记开头（innerText 不含隐藏元素）双条件
            if ((el.textContent || '').indexOf(marker) < 0) return;
            var t = (el.innerText || '').trim();
            if (t.indexOf(marker)!== 0) return;
            // 只留最深的（2026-12-01 改）：子元素带全文时父元素才不算——原文被
            // 拆成多个 span 时没有任何子元素带全文，父元素保留（原规则只要子元素
            // 以标记开头就跳过父元素，拆段时只剩标记段、被长度门槛挡掉，永不报）
            var deeper = false;
            var kids = el.querySelectorAll('*');
            for (var j = 0; j < kids.length; j++) {
            if ((kids[j].innerText || '').trim() === t) { deeper = true; break;}
            }
            if (!deeper) out.push({ el: el, text: t});
            }
            for (var r = 0; r < roots.length; r++) {
            var root = roots[r];
            if (!root || root.nodeType!== 1) continue;
            consider(root);
            var all = root.querySelectorAll('*');
            for (var i = 0; i < all.length; i++) consider(all[i]);
            }
            // 包含过滤（冷读 🟡1）：祖先块与后代块同时入选时丢祖先，防同一条提醒
            // 重复上报、短对话触发 >3 批量守卫整批吞掉；后代文本不够长（拆 span
            // 时只有标记段、过不了长度门槛）时保留祖先，拆段修复不受影响
            out = out.filter(function(b) {
            for (var k = 0; k < out.length; k++) {
            if (out[k]!== b && b.el.contains(out[k].el) && out[k].text.length > marker.length + 2) return false;
            }
            return true;
            });
            return out;
            }

            function markSeen(block) {
            seen[hashOf(block.text)] = true;
            // 维护“最靠后的已见块”：新块在它之后才更新（文档顺序比序）
            if (!lastSeenEl ||!lastSeenEl.isConnected ||
            (lastSeenEl.compareDocumentPosition(block.el) & Node.DOCUMENT_POSITION_FOLLOWING)) {
            lastSeenEl = block.el;
            }
            // 从待复查表里去掉（已定性，不用再等稳定）
            for (var i = pendingLens.length - 1; i >= 0; i--) {
            if (pendingLens[i].el === block.el) pendingLens.splice(i, 1);
            }
            }

            // 懒加载方向判定（冷读 🔴1③）：新增块位置在已有消息之前（向上插入的
            // 历史消息）只记 seen 不上报；真新消息总是追加在列表末尾。
            function isHistoryBlock(el) {
            if (!lastSeenEl ||!lastSeenEl.isConnected || el === lastSeenEl) return false;
            return (lastSeenEl.compareDocumentPosition(el) & Node.DOCUMENT_POSITION_PRECEDING)!== 0;
            }

            function report(block) {
            var snippet = block.text.slice(MARKER.length).replace(/\s+/g, ' ').trim().slice(0, 200);
            if (!snippet) return false;
            // 令牌从 window 全局动态读（冷读 🟢6，记录在案）：主 frame 内页面自身脚本
            // 也能读到并伪造监控通知，属已接受风险——令牌防的是跨域 iframe，不是页面本身。
            // 返回原生侧是否接受（2026-12-01 外部审查）：桥拒绝（令牌/来源/限流）时
            // 不记 seen，留待复查重试，不再一报就永久吞掉
            try { return bridge.onMonitorMessage(snippet, window.__museCopyToken) === true; } catch (e) { return false; }
            }

            function diagnose() {
            var all = document.querySelectorAll('*');
            var contain = 0, startInner = 0, inInput = 0, sample = '';
            for (var i = 0; i < all.length; i++) {
            var el = all[i];
            if ((el.textContent || '').indexOf(MARKER) < 0) continue;
            contain++;
            if (el.closest && el.closest('textarea, [contenteditable]')) { inInput++; continue; }
            var it = (el.innerText || '').trim();
            if (it.indexOf(MARKER) === 0) {
            startInner++;
            if (!sample) {
            var chain = [];
            var n = el;
            for (var d = 0; d < 6 && n; d++) { chain.push(n.tagName); n = n.parentElement; }
            sample = chain.join('>') + '|' + it.slice(0, 40);
            }
            }
            }
            return '含标记' + contain + ' 开头' + startInner + ' 输入区' + inInput + ' 样本:' + sample + ' 上次扫描:' + lastScanInfo;
            }

            function scan(silent, roots) {
            // 清掉已被页面移除的待复查元素（gimi 2026-12-01），免得 pendingLens 滞留
            pendingLens = pendingLens.filter(function(x) { return x.el.isConnected; });
            // 探活（§5.7）：只按元素去重（冷读 🔴1：原按文本哈希去重，相同文本的
            // 探活第二次起永不应答）。基线期只把元素标记为历史、不应答（旧探活不
            // 刷屏）；基线后新元素立即应答并带扫描诊断；不等流式稳定（探活文本
            // 完整出现才匹配到全串）
            probeAcked = probeAcked.filter(function(x) { return x.isConnected; });
            var probes = findMarkerBlocks([document.body], PROBE);
            for (var q = 0; q < probes.length; q++) {
            var pb = probes[q];
            if (probeAcked.indexOf(pb.el) >= 0) continue;
            probeAcked.push(pb.el);
            if (silent || !baselineDone || Date.now() < baselineUntil) continue;
            try { bridge.onProbeAck(diagnose(), window.__museCopyToken); } catch (e) {}
            }
            if (Object.keys(pendingTexts).length > 50) pendingTexts = {};
            var blocks = findMarkerBlocks(roots, MARKER);
            var fresh = [];
            for (var i = 0; i < blocks.length; i++) {
            var b = blocks[i];
            // 流式输出刚冒头时文本可能只有标记本身，等内容出来再判
            if (b.text.length <= MARKER.length + 2) continue;
            if (seen[hashOf(b.text)]) continue;
            fresh.push(b);
            }
            lastScanInfo = '块' + blocks.length + ' 新' + fresh.length + ' [' + fresh.map(function(x) { return x.text.slice(0, 12); }).join('/') + ']';
            // 扫描心跳（2026-12-01）：每次扫描把结果报给原生诊断栏，
            // 不依赖探活往返就能从截图看出 JS 活没活、扫到什么
            function reportScan() { try { bridge.onScanReport(lastScanInfo); } catch (e) {} }
            if (!fresh.length) { lastScanInfo += ' 无新'; reportScan(); return; }
            // 基线期（注入后 5 秒内或切对话静默重扫）：只记录不上报（冷读 🔴1①）
            if (silent ||!baselineDone || Date.now() < baselineUntil) {
            for (var s = 0; s < fresh.length; s++) markSeen(fresh[s]);
            lastScanInfo += ' 基线记seen';
            reportScan();
            return;
            }
            // 历史块先记 seen（向上懒加载/虚拟列表重挂载的旧消息），不计入批量守卫
            var cand = [];
            for (var h = 0; h < fresh.length; h++) {
            if (isHistoryBlock(fresh[h].el)) markSeen(fresh[h]);
            else cand.push(fresh[h]);
            }
            // 批量守卫（冷读 🔴1②，2026-12-01 修）：候选 >3 视为批量渲染，
            // 但保留最新一条继续判定——原整批吞掉，长对话里旧消息重挂载
            // 会把真新消息一起吞掉（真机第五次测试疑似此因）
            if (cand.length > 3) {
            for (var m = 0; m < cand.length - 1; m++) markSeen(cand[m]);
            cand = cand.slice(cand.length - 1);
            lastScanInfo += ' 批量留最新';
            }
            var needRecheck = false;
            for (var n = 0; n < cand.length; n++) {
            var block = cand[n];
            // 流式稳定性（冷读 🟡3，2026-12-01 修）：同元素长度不变，或同文本
            // （哈希+长度）在两次 scan 都出现（页面重渲染换元素时不重置），
            // 避开半截文本先报、全文再报一次，也防元素 churn 永不稳定。
            var stable = false;
            for (var p = 0; p < pendingLens.length; p++) {
            if (pendingLens[p].el === block.el) {
            if (pendingLens[p].len === block.text.length) stable = true;
            else pendingLens[p].len = block.text.length;
            break;
            }
            }
            var th = hashOf(block.text);
            if (!stable && pendingTexts[th] === block.text.length) stable = true;
            if (stable) {
            if (report(block)) {
            markSeen(block);
            delete retryCounts[th];
            lastScanInfo += ' 已上报';
            } else {
            retryCounts[th] = (retryCounts[th] || 0) + 1;
            if (retryCounts[th] > 5) { markSeen(block); lastScanInfo += ' 桥拒绝放弃'; }
            else { needRecheck = true; lastScanInfo += ' 桥拒绝待重试'; }
            }
            } else {
            if (p === pendingLens.length) pendingLens.push({ el: block.el, len: block.text.length});
            pendingTexts[th] = block.text.length;
            needRecheck = true;
            lastScanInfo += ' 待稳定';
            }
            }
            reportScan();
            // 有待稳定的块时主动安排一次复查（文本停住后不会再有 mutation 触发 scan）
            if (needRecheck) {
            if (recheckTimer) clearTimeout(recheckTimer);
            recheckTimer = setTimeout(function() {
            if (document.body) scan(false, [document.body]);
            }, 1000);
            }
            }

            function armBaseline() {
            // DOM 连续 1.5 秒无变动才建基线（gimi #3 并入 🔴1）：每次有变动就重新计时，
            // 不靠固定延时猜渲染完成
            if (baselineTimer) clearTimeout(baselineTimer);
            baselineTimer = setTimeout(function() {
            if (document.body) scan(true, [document.body]);
            baselineDone = true;
            }, 1500);
            }

            function scheduleScan(roots) {
            // 单页应用切了对话：立即置 baselineDone=false 停上报，等 DOM 安静 1.5 秒
            // 再静默重建基线（gimi #3 并入 🔴1），历史里的旧提醒不弹。
            // 只比 pathname（2026-12-01 修）：href 的 hash/query 变化不算切对话，
            // 免得新消息触发 URL 微调就把基线重置、把新消息静默吞掉
            if (location.pathname !== lastPath) {
            lastPath = location.pathname;
            baselineDone = false;
            baselineUntil = Date.now() + 5000;
            armBaseline();
            return;
            }
            // 基线未建完期间：只续基线计时，不做普通判定
            if (!baselineDone) { armBaseline(); return; }
            // 防抖：文本连续 3 秒无变化才判定，避开流式输出半截文本（冷读 🟡3，
            // 原 1.5 秒拉长到 3 秒）。
            // 判定扫全页（2026-12-01 修）：只扫最后一批 mutation 的 roots 会漏掉
            // 消息节点（防抖期间 roots 被后续无关变动覆盖），全页扫靠 textContent
            // 预筛扛得住；roots 参数保留不用
            // 防抖最长等待 10 秒（2026-12-01 修）：活跃对话里 mutation 不断会把
            // 3 秒防抖一直重置、判定饿死；从第一次变动起最多等 10 秒强制判定
            if (!firstMutAt) firstMutAt = Date.now();
            if (scanTimer) clearTimeout(scanTimer);
            var wait = Math.min(3000, Math.max(0, 10000 - (Date.now() - firstMutAt)));
            scanTimer = setTimeout(function() { firstMutAt = 0; if (document.body) scan(false, [document.body]); }, wait);
            }

            var observer = new MutationObserver(function(mutations) {
            // 只收集变化涉及的子树根（addedNodes + characterData 的父元素），
            // 不再每次全量扫（冷读 🟡5）
            var roots = [];
            for (var i = 0; i < mutations.length; i++) {
            var mut = mutations[i];
            if (mut.type === 'characterData') {
            if (mut.target.parentElement) roots.push(mut.target.parentElement);
            } else {
            for (var j = 0; j < mut.addedNodes.length; j++) {
            var an = mut.addedNodes[j];
            // 文本节点也要触发扫描（2026-12-01 外部审查）：页面用文本节点插入/
            // 替换文字时只认元素节点会漏扫，文本节点取父元素
            if (an.nodeType === 1) roots.push(an);
            else if (an.nodeType === 3 && an.parentElement) roots.push(an.parentElement);
            }
            // 节点删除/替换也可能改变消息文本，父容器一并触发
            if (mut.removedNodes.length && mut.target.nodeType === 1) roots.push(mut.target);
            }
            }
            if (roots.length) scheduleScan(roots);
            });
            if (document.body) {
            observer.observe(document.body, { childList: true, subtree: true, characterData: true});
            }
            // 注入后先等页面把历史消息渲染完，再建基线（基线之前的不弹）；
            // 基线窗口 5 秒（冷读 🔴1①），慢渲染迟到的旧消息也只记录不上报。
            // 用 armBaseline 而非裸 setTimeout（gimi 2026-12-01）：裸定时器会在切对话
            // 重置基线后强行置 baselineDone，破坏基线期；armBaseline 只在 DOM 安静
            // 1.5 秒时完成，baselineUntil 5 秒窗口在 scan 里继续兜底
            armBaseline();
            return 'installed';
            })()
        """.trimIndent()
        webView.evaluateJavascript(js) { result ->
            notifyListenerInstalled = result?.contains("installed") == true
            Log.i("MuseFloat", "notify listener inject: $result")
            updateDiag()
        }
    }

    /** 建监控提醒通知渠道（独立渠道、高重要性弹横幅；幂等，可重复调）。 */
    private fun createMonitorChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                MONITOR_CHANNEL_ID, "Muse 消息提醒", NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "监控信息出现波动时提醒（只有带监控标记的消息才弹）"
                enableVibration(true)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            // 通话中静默渠道（冷读 🟡4）：框架 Notification.Builder 没有 setSilent
            // （那是 Compat 的方法，manual 树无 androidx），通话中改投这个
            // 低重要性渠道实现不响铃不振动，通知只进通知栏
            val silentChannel = NotificationChannel(
                MONITOR_SILENT_CHANNEL_ID, "Muse 消息提醒（通话中静默）",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "语音通话中收到监控提醒时静默更新，不打扰通话"
                enableVibration(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(silentChannel)
        }
    }

    /**
     * 原生侧处理一条监控提醒（桥校验通过后在主线程调用）：
     * 去重（摘要哈希持久化，App 重启不重弹旧消息）→ 前台不弹 →
     * 30 秒限流合并（窗口内只更新同一条通知、不重复响铃）→ 发系统通知。
     * 通知入口独立成方法，第二步升级 ntfy 时可直接复用（工程技术描述 §8.4）。
     */
    /** 读已见去重哈希（有序集合，FIFO 淘汰用）。新格式存 JSON 数组字符串；
     *  旧 StringSet 格式存在时迁移过来（gimi #6）。 */
    private fun loadMonitorHashes(
        prefs: android.content.SharedPreferences
    ): LinkedHashSet<String> {
        val out = LinkedHashSet<String>()
        val json = prefs.getString("notify_seen_hashes_json", null)
        if (json != null) {
            try {
                val arr = org.json.JSONArray(json)
                for (i in 0 until arr.length()) out.add(arr.optString(i))
            } catch (e: Exception) {
                Log.w("MuseFloat", "notify_seen_hashes_json parse failed", e)
            }
        } else {
            // 旧格式迁移：StringSet 无序，迁过来顺序任意，之后按 FIFO 维护
            prefs.getStringSet("notify_seen_hashes", emptySet())?.let { out.addAll(it) }
        }
        return out
    }

    /** 把一条提醒的去重哈希落盘：有序淘汰（gimi #6 升级冷读 🟢3），
     *  超 200 条只删最旧的、不再整表清空；持久化存 JSON 数组字符串保顺序。
     *  同步 commit() 不改 apply()（gimi #2 不采纳）：通知频率低、写入小，
     *  同步落盘保去重可靠（冷读 🎉5 亦肯定过）。 */
    private fun persistMonitorHash(hash: String) {
        val prefs = getSharedPreferences("muse_float", MODE_PRIVATE)
        val seen = loadMonitorHashes(prefs)
        seen.add(hash)
        while (seen.size > 200) {
            val it = seen.iterator()
            it.next(); it.remove()
        }
        prefs.edit()
            .putString("notify_seen_hashes_json", org.json.JSONArray(seen).toString())
            .commit()
    }

    private fun handleMonitorMessage(snippet: String) {
        try {
            val prefs = getSharedPreferences("muse_float", MODE_PRIVATE)
            val hash = monitorHash(snippet)
            val seen = loadMonitorHashes(prefs)
            if (hash in seen) return // 同一条已弹过，不重复弹

            // 前台也弹（2026-12-01 用户定：不管前台后台，带标记就弹，取代原 §5.3 前台不弹）
            val nm = getSystemService(NotificationManager::class.java)
            // 通知权限未开时 notify() 会静默无-op（冷读 🟢1）：先查，没开就
            // 诊断留痕、不计数、也不落盘去重哈希（冷读 🟢2：权限开好后还能补弹）
            if (!nm.areNotificationsEnabled()) {
                lastNotifyTimeText = "通知权限未开，未弹"
                updateDiag()
                return
            }

            val now = SystemClock.elapsedRealtime()
            val inWindow = lastNotifyMs > 0 && now - lastNotifyMs < 30_000
            notifyMergeCount = if (inWindow) notifyMergeCount + 1 else 1
            // 通话中静默（冷读 🟡4，选实现路）：用 AudioManager 音频模式判定，
            // 只认 MODE_IN_COMMUNICATION / MODE_IN_CALL 两种通话模式——
            // Float 的语音通话走 WebRTC，音频模式会切到 IN_COMMUNICATION；
            // 普通媒体播放是 MODE_NORMAL，不误伤。通话中改静默更新
            // （投低重要性静默渠道 + setOnlyAlertOnce，不响铃不振动），通知照常进通知栏。
            val audio = getSystemService(AudioManager::class.java)
            val inCall = audio.mode == AudioManager.MODE_IN_COMMUNICATION ||
                audio.mode == AudioManager.MODE_IN_CALL

            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            }
            // requestCode 用 2，与保活通知的 0/1 区分，防 PendingIntent 互相覆盖（自查 🟢1）
            val pending = PendingIntent.getActivity(
                this, 2, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val body = if (notifyMergeCount > 1) "有 $notifyMergeCount 条新提醒：$snippet" else snippet
            // 锁屏只显示“有新提醒”、不露正文（价格等内容不外泄，§3.4）
            val publicVersion = Notification.Builder(this, MONITOR_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Muse")
                .setContentText("有新提醒")
                .build()
            // 通话中投静默渠道，其余投高重要性渠道（冷读 🟡4）
            val channelId = if (inCall) MONITOR_SILENT_CHANNEL_ID else MONITOR_CHANNEL_ID
            val notification = Notification.Builder(this, channelId)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Muse 监控提醒")
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setContentIntent(pending)
                .setAutoCancel(true)
                // 合并窗口内只更新内容、不重复响铃（§5.2）；通话中同样只静默更新
                .setOnlyAlertOnce(inWindow || inCall)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .build()
            nm.notify(MONITOR_NOTIF_ID, notification)
            // 去重哈希在 notify() 成功之后才落盘（冷读 🟢2）：发失败不吞掉这条，
            // 计数也只在真发出去后加（冷读 🟢1）
            persistMonitorHash(hash)
            lastNotifyMs = now
            notifyCount++
            lastNotifyTimeText = java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA)
                .format(java.util.Date()) + if (inCall) "(通话中静默)" else ""
            updateDiag()
            // 闭环回执（2026-12-01 用户要求）：真弹出去后往对话里发一条回执，
            // 助手侧能直接看见"已弹"，不用用户转达；合并/静默时文案带状态（冷读 🟢4）
            val note = when {
                inCall -> "（通话中静默）"
                inWindow -> "（合并更新）"
                else -> ""
            }
            sendReceiptToChat(snippet, note)
        } catch (e: Exception) {
            Log.w("MuseFloat", "handleMonitorMessage failed", e)
        }
    }

    /** 摘要去重哈希：对剥掉标记后的摘要算（自查 🟢9），截 16 位十六进制够用。 */
    private fun monitorHash(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /**
     * 闭环回执（2026-12-01 用户要求）：通知真发出去后，往当前对话自动发一条
     * 【Float回执】消息，助手侧能看见弹没弹，不用用户转达。
     * 回执是用户消息、不带【监控提醒】标记，不会递归触发监听。
     * 输入框里有用户正在打的字时不发（不抢输入框），诊断栏照常留痕。
     * 失败静默（日志留痕），不影响通知本身。
     */
    private fun sendReceiptToChat(snippet: String, statusNote: String = "") {
        val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA)
            .format(java.util.Date())
        sendChatText("【Float回执】监控提醒已弹$statusNote（$time）：$snippet")
    }

    /**
     * 往当前对话自动发一条用户消息（回执/探活应答共用通道）。
     * 输入框忙（用户正在打字）时 5 秒后重试一次（冷读 🟡2）；失败记进诊断栏，
     * 不静默丢失——助手侧探活无应答时能从诊断栏看出是"忙"还是"没活"。
     */
    private fun sendChatText(text: String, retried: Boolean = false) {
        try {
            if (!::webView.isInitialized) return
            // 输入框/发送按钮查找与 clickSendButton 同口径（冷读 🟡1/🟡2）：
            // 输入框优先认分享流程打的 data-muse-target 标记；按钮只在输入框的
            // form/向上 5 层容器内找（不回退全页，防误点侧栏/弹窗按钮），
            // 用指针事件序列触发（裸 .click() 在 React 页可能不触发发送）
            val js = """
                (function() {
                  var text = ${org.json.JSONObject.quote(text)};
                  if (!/(^|\.)muse\.ai${'$'}/i.test(location.hostname)) return 'not-muse';
                  function isVisible(el) {
                    return !!(el && (el.offsetWidth || el.offsetHeight || el.getClientRects().length));
                  }
                  function isEnabled(btn) {
                    return !btn.disabled && btn.getAttribute('aria-disabled') !== 'true';
                  }
                  var input = document.querySelector('[data-muse-target="1"]') ||
                              document.querySelector('textarea') ||
                              document.querySelector('[contenteditable]:not([contenteditable="false"])') ||
                              document.querySelector('[role="textbox"]');
                  if (!input) return 'no-input';
                  var cur = (input.value !== undefined ? input.value : (input.innerText || '')) || '';
                  if (cur.trim()) return 'busy';
                  if (input.tagName === 'TEXTAREA') {
                    var setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set;
                    setter.call(input, text);
                    input.dispatchEvent(new Event('input', { bubbles: true }));
                  } else {
                    input.focus();
                    document.execCommand('insertText', false, text);
                  }
                  var roots = [];
                  var form = input.closest('form');
                  if (form) roots.push(form);
                  var node = input.parentElement;
                  for (var d = 0; d < 5 && node && node !== document.body; d++) {
                    roots.push(node);
                    node = node.parentElement;
                  }
                  var selectors = [
                    'button[type="submit"]',
                    'button[aria-label*="Send" i]',
                    'button[aria-label*="发送"]',
                    'button[data-testid*="send" i]',
                    'button[title*="Send" i]',
                    'button[title*="发送"]'
                  ];
                  var btn = null;
                  for (var r = 0; r < roots.length && !btn; r++) {
                    for (var i = 0; i < selectors.length; i++) {
                      var b = roots[r].querySelector(selectors[i]);
                      if (b && isVisible(b) && isEnabled(b)) { btn = b; break; }
                    }
                  }
                  if (btn) {
                    var PE = window.PointerEvent || MouseEvent;
                    ['pointerdown', 'pointerup'].forEach(function(type) {
                      try {
                        btn.dispatchEvent(new PE(type,
                          { bubbles: true, cancelable: true, view: window, pointerId: 1, isPrimary: true }));
                      } catch (e) {}
                    });
                    btn.click();
                    return 'sent';
                  }
                  var ev = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
                  input.dispatchEvent(new KeyboardEvent('keydown', ev));
                  input.dispatchEvent(new KeyboardEvent('keyup', ev));
                  return 'enter';
                })()
            """.trimIndent()
            webView.evaluateJavascript(js) { r ->
                Log.i("MuseFloat", "chat send: $r")
                val res = (r ?: "").trim('"')
                if (res == "busy" || res == "no-input" || res == "not-muse") {
                    val t = java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA)
                        .format(java.util.Date())
                    lastChatSendFailText = "回执未发（$res）$t"
                    updateDiag()
                    if (res == "busy" && !retried) {
                        webView.postDelayed({ sendChatText(text, true) }, 5000)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("MuseFloat", "sendChatText failed", e)
        }
    }

    /** 诊断栏里的通知状态一段：监听装没装、弹过几次、合并几次、最近一次什么时候。 */
    private fun notifySummary(): String {
        val installed = if (notifyListenerInstalled) "监听已装" else "监听未装"
        val merge = if (notifyMergeCount > 1) "（合并${notifyMergeCount}次）" else ""
        val fail = if (lastChatSendFailText.isNotEmpty()) " $lastChatSendFailText" else ""
        // 渠道状态（2026-12-01 外部审查）：notify() 调了不等于横幅显示，
        // 把渠道重要性带进诊断栏，区分"没上报"和"上报了但渠道不弹"
        val chText = try {
            val imp = getSystemService(NotificationManager::class.java)
                .getNotificationChannel(MONITOR_CHANNEL_ID)?.importance
            when (imp) {
                NotificationManager.IMPORTANCE_HIGH -> "渠道高"
                NotificationManager.IMPORTANCE_DEFAULT -> "渠道中"
                NotificationManager.IMPORTANCE_LOW -> "渠道低"
                NotificationManager.IMPORTANCE_NONE -> "渠道关"
                else -> "渠道?"
            }
        } catch (e: Exception) {
            "渠道?"
        }
        val scan = if (lastScanReportText.isNotEmpty()) " 扫描$lastScanReportTimeText $lastScanReportText" else " 扫描无"
        return "通知:$installed $chText 弹${notifyCount}次$merge 最近$lastNotifyTimeText$fail$scan"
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

    /**
     * 保活解绑（2026-12-01 用户定）：打开 Float 就自动启动保活服务，
     * 不再要求先点"开悬浮窗"。悬浮窗权限/麦克风没授时不自动起
     * （服务挂窗失败会自停并提示），状态栏照常提示用户去开。
     * 悬浮窗按钮仍可手动停/启服务（用户主动关的，靠 float_enabled 偏好记录，
     * 开机自启只在偏好为开时恢复，见 BootReceiver）。
     */
    private fun startKeepaliveIfNeeded() {
        try {
            if (FloatService.isRunning) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                !Settings.canDrawOverlays(this)
            ) return
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) return
            startForegroundService(Intent(this, FloatService::class.java))
            setFloatEnabledPref(true)
        } catch (e: Exception) {
            Log.w("MuseFloat", "auto keepalive failed", e)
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
        isForeground = true
        // 回到前台：撤掉监控提醒通知、合并计数清零（§5.2）
        try {
            getSystemService(NotificationManager::class.java).cancel(MONITOR_NOTIF_ID)
        } catch (e: Exception) {
            Log.w("MuseFloat", "cancel monitor notification failed", e)
        }
        notifyMergeCount = 0
        // 从系统设置页回来时刷新状态（悬浮窗权限可能刚开好）
        updateStatus()
    }

    override fun onPause() {
        isForeground = false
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
            FloatService.startFailed || floatEnabledPref() -> "状态：保活已被系统停掉，重开 Float 自动恢复"
            else -> "状态：就绪，打开 Float 自动保活"
        }
        // 分享计数常驻：有过分享就把计数附在状态后面，刷新状态时不被冲掉；
        // 通知状态一段同样常驻附上，两个写入方都带，互不冲掉（自查 🟡6）
        val text = if (shareReceivedCount > 0) "$base\n${shareSummary()} / ${notifySummary()}"
            else "$base\n${notifySummary()}"
        tvStatus.text = text
    }
}
