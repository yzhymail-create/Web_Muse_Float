# GPT 独立复核：Muse Float 快速启动、缓存与白板（2026-12-16）

审查仓库：`yzhymail-create/Web_Muse_Float`  
审查基线：`main` = `21fc90d173cfe2cd8bf28e25f734ec6c95921d80`  
另核对：`rewrite/muse-float-v2.0`  
结论：**REVISE**。先修复恢复与错误可观测性，不要先做截图缓存、cache-first 或静态资源代理缓存。

> 本文是独立审查材料和实现样例，不是已合并的生产补丁。按本次邮件要求，不修改 main、不合并、不声称已在真机验证。

## 0. 重要的基线差异：邮件事实与仓库代码不一致

我读取了以下实际文件：

- `gradle/manual-build/src/MainActivity.kt`，blob SHA `bb19bf10ee44173fd46b71f5247a8ed5f95be744`
- `gradle/app/src/main/java/com/ian/musefloat/MainActivity.kt`，blob SHA `8e16894419f51a6b64ea310e80a72b191011ae14`
- `b4a/MuseFloat.b4a`，blob SHA `39636de59d352815db0bb947f9b451d16ecb59b6`

在上述读取到的代码中：

1. 两份 Kotlin 主界面均在 `onCreate` 直接 `loadUrl(MUSE_URL)`，没有持久化最后访问的对话 URL，也没有 `saveState/restoreState`。
2. Kotlin 的 `WebViewClient` 目前只有 `onPageFinished` 和 `shouldOverrideUrlLoading`，未见主框架 `onReceivedError`、`onReceivedHttpError`、`onReceivedSslError` 或 `onPageCommitVisible`。
3. 这两份 Kotlin 文件中未见 `onRenderProcessGone`。B4A 主界面摘录中也未见等价的渲染进程死亡处理。
4. Kotlin `onDestroy()` 会移除并销毁 WebView；如果 Activity/进程被系统回收，重建时当前代码会重新加载首页。
5. 因此，邮件所称“已有 onRenderProcessGone”与我读取的仓库基线不一致。请 Muse 确认实际安装 APK 对应的 commit、源码分支和构建产物，排除邮件描述的是未推送本地代码的可能。

这项差异是 P1：在统一代码基线前，不应把“已有渲染进程恢复”列为已实现能力。

## 1. 推荐 MVP：先做四件事

### P1-A：恢复目标 URL，但不要保存任意 URL

- 只在主框架成功提交到可信 Muse 页面后更新“最后成功页面”。
- 只接受 HTTPS、精确主机 `muse.ai`（如实际登录流程需要其他域名，逐个实测后加白名单）、默认端口或 443；拒绝 userinfo、非 HTTPS、非白名单主机。
- 对持久化数据做最小化：优先保存页面路径；不要记录对话正文、Cookie、Authorization、完整查询参数或 fragment。若 Muse 的路由确实依赖某个 query 参数，先确认其必要性，再只允许该参数。
- 失效 URL、登录跳转或 404 时回退到首页/登录页，并更新状态；不要反复重试旧地址。
- `saveState/restoreState` 可作为同一 Activity 生命周期内的辅助恢复，不作为离线缓存，也不能替代持久化恢复目标。

Kotlin 校验样例（需要结合实际路由白名单调整）：

```kotlin
private fun isAllowedMuseUrl(raw: String?): Boolean {
    if (raw.isNullOrBlank()) return false
    return try {
        val u = android.net.Uri.parse(raw)
        u.scheme == "https" &&
            u.host.equals("muse.ai", ignoreCase = true) &&
            (u.port == -1 || u.port == 443) &&
            u.userInfo == null
    } catch (_: Exception) {
        false
    }
}
```

不要直接把 `webView.url` 无条件写入偏好设置；应在通过白名单校验、确认是主框架且不是登录/错误页后才保存。

### P1-B：加主框架错误分类和本地错误状态

Kotlin WebViewClient 最小回调样例：

```kotlin
override fun onReceivedError(
    view: WebView,
    request: WebResourceRequest,
    error: android.webkit.WebResourceError
) {
    if (!request.isForMainFrame) return
    // 记录 error.errorCode、简化后的描述、时间和是否主框架。
    // 保留最后成功 URL；展示本地错误状态与“重试”操作。
}

override fun onReceivedHttpError(
    view: WebView,
    request: WebResourceRequest,
    response: android.webkit.WebResourceResponse
) {
    if (!request.isForMainFrame) return
    // 记录 HTTP statusCode；不要把子资源 404 当成整页故障。
}

override fun onReceivedSslError(
    view: WebView,
    handler: android.webkit.SslErrorHandler,
    error: android.net.http.SslError
) {
    // 必须 fail closed；绝不为自动恢复而 proceed。
    handler.cancel()
    // 记录 primaryError、证书主机和时间；避免记录证书/会话敏感内容。
}

override fun onPageCommitVisible(view: WebView, url: String) {
    // 新页面内容开始可见的信号；不等于 SPA 已完成或业务已可交互。
    // 关闭“正在连接”外壳，但保留超时与错误兜底。
}
```

注意：`onPageFinished`、进度 100% 都不等于页面已绘制完成或 SPA 已可交互；`onPageCommitVisible` 也只能作为“新页面开始可见”的信号，不能宣称业务可用。

### P1-C：渲染进程死亡有限恢复

API 26+ 的回调至少记录 `didCrash`、时间、恢复次数、当前页面主机/路径摘要和设备/API 级别。回调里必须销毁旧 WebView，并在父容器中创建新实例；不能复用已死亡实例。

策略建议：同一短时间窗口最多自动恢复 2 次，间隔约 1 秒、3 秒；再失败就停止自动重载，显示本地错误页与手动重试。次数和窗口须在华为/荣耀真机上调参。不要把 Activity/进程被系统回收与 WebView renderer crash 混为一谈。

### P1-D：诊断只记元数据

建议事件：`APP_START`、`ACTIVITY_RECREATED`、`MAIN_FRAME_START`、`PAGE_COMMIT_VISIBLE`、`PAGE_FINISHED`、`MAIN_FRAME_ERROR`、`MAIN_FRAME_HTTP_ERROR`、`SSL_ERROR`、`RENDERER_GONE`、`RECOVERY_ATTEMPT`、`RECOVERY_GIVE_UP`。

每条记录：UTC 时间、事件、网络能力摘要（仅提示，不当作网站可达性结论）、主框架错误码/HTTP 状态、renderer didCrash、重试计数、App 版本、Android API、设备厂商/型号、URL 主机和脱敏路径摘要。禁止记录正文、Cookie、token、完整 query、剪贴板内容。

## 2. 明确推迟/删除的事项

- **删除默认截图遮盖**：对话截图可能含私人信息、弹窗、键盘或语音界面；冷启动时截图还可能是白屏。先用原生品牌加载页/错误页。
- **推迟动态 cacheMode 切换**：VPN/DNS/短时丢包会让在线判断失真；cache-first 可能混用过期 HTML 与当前脚本。首版固定 `LOAD_DEFAULT`。
- **推迟 Jetpack WebKit**：先证明 WebView 初始化是主要耗时，再做最小 AAR 打包验证；不要同时上 start-up、preconnect、prefetch 和 prerender。
- **排除 prerender**：对带登录、语音/媒体和第三方 SPA 的页面，复杂度和中断风险高。
- **不做自建静态资源缓存**：先通过同机同网性能记录证明静态资源重复下载是主要瓶颈；不碰 HTML、登录、API、POST、WebSocket、语音。

## 3. 最小验收矩阵

每种场景至少重复 10 次，记录首次出现本地界面时间、页面首次可见时间、页面可交互时间（如无法可靠检测，明确标记“未测得”），计算中位数和 P90：

1. 正常冷启动、已登录。
2. 杀进程后重开，验证恢复到最后成功页面。
3. 飞行模式启动：显示明确离线提示，不假装旧页面可聊天。
4. VPN 断开、重连、弱网、DNS/TLS 失败。
5. Muse 返回 HTTP 错误、登录过期、失效对话路径。
6. 模拟 renderer crash，确认最多两次自动恢复，不循环白屏。
7. 后台切回、屏幕旋转（如允许）、语音通话、系统来电打断后恢复。
8. 分享接收功能回归。

回滚条件：登录态丢失、语音中断率上升、分享功能退化、renderer 恢复循环、错误页覆盖正常页面，或 P90 启动/可见时间明显恶化。

## 4. 给 Muse 的实施要求

1. 先回复实际 APK 的版本号、构建分支、commit SHA，以及该 APK 是否包含未推送的 renderer 回调。
2. 统一实际出包源码：Gradle Kotlin、manual-build Kotlin、B4A 三份实现要逐项对照；不能只改 Gradle 版而漏掉实际出包版。
3. 第一轮只实现 URL 恢复、主框架错误处理、本地加载/错误页、renderer 有限恢复和元数据日志。
4. 先做静态检查/构建，再由用户在华为/荣耀手机上实测；没有真机结果不得标记 SHIP。
5. 本分支只提供审查材料；未经用户明确决定，不合并、不改 main、不生成或发布 APK。

## 5. 参考文件

- [Gradle Kotlin MainActivity](https://github.com/yzhymail-create/Web_Muse_Float/blob/main/gradle/app/src/main/java/com/ian/musefloat/MainActivity.kt)
- [手动编译版 MainActivity](https://github.com/yzhymail-create/Web_Muse_Float/blob/main/gradle/manual-build/src/MainActivity.kt)
- [B4A 主界面](https://github.com/yzhymail-create/Web_Muse_Float/blob/main/b4a/MuseFloat.b4a)
- [项目 README](https://github.com/yzhymail-create/Web_Muse_Float/blob/main/README.md)
