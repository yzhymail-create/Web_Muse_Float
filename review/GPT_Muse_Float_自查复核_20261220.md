# Muse Float 自查结论复核（GPT 补充审查）

- 日期：2026-12-20
- 审查对象：`v1.5`，head `476fc9cc598b651065c601c6001a501396808379`
- 对照代码提交：`4858d56ca84f682df7da55b2c8805f0bae44586c`（1.5.20）
- 本报告性质：只读审查与建议；未修改 v1.5、未合并 main、未编译、未做真机验证。
- 结论：**自查方向大体正确，但“缓存最可能”证据不足；更明确的代码缺口是子资源错误观测不完整、页面过早判为可见/完成。**

## 1. 对 Muse 自查排序的复核

### 1.1 “缓存/站点数据过期 + 子资源错误被吞”——机制成立，缓存根因未证实

源码证据：
- `settings.cacheMode = WebSettings.LOAD_DEFAULT`（MainActivity.kt setupWebView）。
- `onReceivedError()` 遇到 `request.isForMainFrame != true` 时只 Log 后 return。
- `onReceivedHttpError()` 一开始就用 `request?.isForMainFrame != true` return，因此脚本、样式、图片、XHR/fetch 等子资源的 HTTP 4xx/5xx 没有统一诊断记录。
- `onPageCommitVisible()` 在主框架首帧可见时调用 `hideLoadingOverlay()`。
- `onPageFinished()` 也无条件在主框架未被判错时 `hideLoadingOverlay()`，不代表页面应用已初始化成功，更不代表关键子资源成功。

因此，“HTML 到达、关键脚本/API 失败、加载遮罩撤掉、最终白板”的链路确实可能发生。这个问题比泛泛说缓存更确定。

但不能把 `LOAD_DEFAULT` 直接等同于“使用过期缓存”。它遵循 WebView/HTTP 缓存语义，实际是否复用旧资源取决于响应缓存头、验证结果和资源 URL。现有代码没有缓存命中/重验证证据，也没有设备日志。因此建议把排序改为：

1. **最高优先级：补齐子资源网络诊断，并检查页面初始化是否成功。** 这是代码中已确认的可观测性缺口。
2. **并行做缓存对照：** 1.5.20 正常启动首页后，在保留登录态前提下单独清 WebView HTTP 资源缓存，再对照普通刷新；不要清 App 数据、Cookie 或 DOM Storage，以免引入登录态变量。
3. **再检查 VPN / DNS / WebView provider：** 对比 Edge 与 WebView 同网络、同时间的失败域名与错误码。

### 1.2 “恢复 URL 丢 query/fragment”——真实风险，但 1.5.20 已隔离启动路径

`validatedRestoreUrl()` 只保留 `https://muse.ai` + encodedPath，确实丢弃 query 与 fragment。如果 Muse 的对话状态由 query/fragment 承载，恢复出来的地址可能不是原状态。

不过 1.5.20 的 `onCreate()` 已将初始 URL 固定为 `MUSE_URL`，因此本次冷启动不再使用恢复 URL。这个改动适合作为对照。注意：保存 URL 的逻辑仍存在，只是启动时暂时不消费；不要把“首页启动不复现”直接解释成 query/fragment 已修复。

### 1.3 “ERR_CONNECTION_ABORTED 非 App 代码拦截”——目前基本成立，但措辞应保留边界

已检查：
- `shouldOverrideUrlLoading()` 对 Muse 主域/子域、服务器重定向、无手势导航均放行。
- `onReceivedSslError()` 只在证书错误时 cancel，是安全策略，不是普通连接中止的证据。
- 未发现 `stopLoading()` 调用。
- `onReceivedError()` 是错误回调，不会主动取消原请求。
- `onRenderProcessGone()` 会销毁旧 WebView 并重建，但没有证据表明 1.5.19 的 -6 就由它触发。

因此“没有发现 App 主动拦截 Muse 主页面请求的代码”是准确表述；但 WebView/Chromium、系统网络栈、VPN、DNS、TLS、服务端或进程重建都仍可能导致 -6。不能仅凭静态代码把原因断言为“肯定不是 App”。

## 2. 1.5.20 是否是有效对照

1.5.20（code26）确实一次移除了三个干扰项：
- `KeepAliveWebView` 替换为普通 `WebView`（布局和渲染恢复重建处均改）。
- 冷启动固定打开 `MUSE_URL`，不恢复上次对话路径。
- 删除 `setRendererPriorityPolicy(RENDERER_PRIORITY_IMPORTANT, false)`。

这是合理的隔离实验，但它**不是缓存修复版本**：
- 没有清理 WebView HTTP 资源缓存；
- 没有改变 `cacheMode = LOAD_DEFAULT`；
- 没有记录子资源 HTTP 状态码；
- 没有验证页面 JS 初始化是否成功。

所以 1.5.20 的结果可以帮助排除“自定义 WebView / 恢复 URL / 渲染优先级”这三类变量，却不能单独证明或否定缓存与子资源失败假设。

## 3. 代码侧下一步建议（在拿到真机对照结果前）

建议先做一个独立诊断提交，不混入麦克风、窗口可见性或缓存清理行为。

### A. 完整记录资源失败

在 `onReceivedError()` 对所有资源记录：
- `isForMainFrame`；
- `errorCode`、`description`；
- URL 的 host + path（剔除 query、fragment、token 和敏感 ID）；
- method、时间戳、当前导航代号。

在 `onReceivedHttpError()` 中先记录所有 4xx/5xx，再对主框架错误执行现有错误页逻辑。当前直接过滤非主框架请求，会漏掉关键 JS/CSS/API 的 HTTP 错误。

不要把所有子资源失败都升级成整页错误：第三方分析、广告或非关键图片失败不应挡住页面。先收集证据，按关键域名/资源类型分类。

### B. 区分“主框架提交”与“应用真正可用”

`onPageCommitVisible()` 只能证明主框架内容已提交可见，不是 SPA 初始化成功。建议不要仅凭它就把状态栏标记成“页面可用”；可以将状态分为：
- 主框架已提交；
- 页面加载回调完成；
- Muse DOM/应用根节点已就绪；
- 关键 API/JS 失败（若可从安全、稳定的页面信号判断）。

加载遮罩是否继续覆盖应避免仅依赖一个弱信号。先通过诊断确认关键资源问题，再决定是否延后撤罩或展示局部错误提示。

### C. 缓存实验要可回退、单变量

建议做一个独立诊断开关或临时实验构建：
- A：当前默认缓存行为；
- B：只调用 WebView `clearCache(true)` 后再加载首页；
- 两组保持同 APK、同网络、同账号、同 WebView provider。
- 不调用 `CookieManager.removeAllCookies`、不清 DOM Storage、不清 App 数据。
- 记录两组关键资源失败率、页面根节点就绪时间和最终是否白板。

如果 B 恢复而 A 失败，缓存假设才明显增强；若两组都失败，应转向 VPN/网络/服务端资源请求路径。

## 4. 另外两个需要注意的工程问题

1. 逐版总结记录 1.5.20 已交付待真机，但当前回归清单要求每项区分改前/改后，实际仍未看到 1.5.20 的真机回归结果。请将“未验”保留，不能以编译/提交代替。
2. 1.5.20 的提交把普通 WebView 回退、首页启动、删除渲染优先级三个变量放在同一提交。作为紧急恢复可理解，但实验结果只能说明这组三项组合的效果，无法区分哪一项产生影响。后续应一次只变一个变量，避免再次叠加。

## 5. 最终结论

**REVISE（自查补充，不是对 1.5.20 代码的发布批准）。**

Muse 自查第 2、3 点基本正确；第 1 点机制合理，但把“缓存”排在最前尚缺证据。更直接、确定的代码问题是：子资源网络错误被降级为 Log 或完全忽略，而主页面在首帧提交/主框架结束时就撤掉遮罩，可能把“主 HTML 成功、应用资源失败”呈现成白板。

1.5.20 是有价值的三变量回退对照，但不是缓存验证。下一步优先加无敏感信息的子资源错误诊断，再做保留登录态的单变量缓存实验；麦克风路线暂时不要混入本轮。
