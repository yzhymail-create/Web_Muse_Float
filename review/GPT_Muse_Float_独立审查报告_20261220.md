# Muse Float v1.5 独立代码审查报告

- 日期：2026-12-20
- 审查基准：`c3416047cd55d2f810f470b411bba369c31591b8`（邮件指定）
- 审查分支：`review/gpt-muse-float-audit-20261220`
- 结论：**REVISE，不具备发布条件**
- 范围：静态审查源码、提交差异、逐版记录、Manifest、构建脚本；未改 v1.5、未碰 main、未编译、未真机验证。

## 0. 基准说明

审查时发现 v1.5 已继续前进到 `4858d56`（1.5.20 回退普通 WebView+首页），但本报告严格以邮件指定的 `c3416047` 为基准，不混入后续提交，也不以 main 代替。

## 1. 1.5.19 白板 / ERR_CONNECTION_ABORTED

### 裁定

**当前源码不足以证明具体哪一行代码中止了连接。不能把 1.5.18 录音回调认定为 1.5.19 白板的根因。**

证据：
1. 1.5.18 加入录音回调和通话态可见性切换；逐版记录称 1.5.19 已撤销该组逻辑、恢复普通 WebView。
2. 1.5.19 真机仍白板、低流量。因此 1.5.18 录音回调 / setCallActive 不是解释持续故障的充分原因。
3. 指定 head 的 `KeepAliveWebView.kt` 只是 WebView 空子类，没有网络或生命周期覆盖。
4. `setRendererPriorityPolicy(RENDERER_PRIORITY_IMPORTANT, false)` 调整渲染进程优先级，不是网络代理、DNS、TLS 或 socket 配置；目前没有证据证明它会主动中止 HTTPS 连接。
5. `onReceivedError()` / `onReceivedHttpError()` 是错误观察与 UI 反馈，不是发起请求或关闭连接的代码。
6. `shouldOverrideUrlLoading()` 主要分流用户手势触发的外部链接；初始 `loadMusePage()` 直接调用 `webView.loadUrl()`，不经过用户点击外链分流。

### 排查范围（候选，不是已证实根因）

- 1.5.15 新增的冷启动恢复 URL、超时/错误页、导航状态管理：先确认启动时实际请求的是首页还是上次会话地址，是否误恢复了失效 URL。
- 1.5.15 之后的 WebView provider / Android 系统 WebView / VPN 路径差异：需设备上的 WebView provider 版本、DNS/TLS/Chromium net 日志。
- 1.5.16 新增渲染优先级策略：可以作为单变量 A/B 项，但现有证据不足以定罪。
- 1.5.14→1.5.15 改动跨度大，同时加入加载遮罩、URL 恢复、错误分流、渲染恢复、外链和下载处理、源码合并；不能仅凭“从 1.5.15 起出问题”推定其中某项是根因。

### 下一轮先加诊断，不先改行为

同一次真机启动记录：
- WebView provider 包名与版本；
- 初始请求 URL 的 host/path 摘要（不得记录 Cookie、会话 token、完整查询参数）；
- `onPageStarted` / `onReceivedError` 时间戳、主 frame 标志、错误码与 description；
- Android / Chromium 日志中的 DNS、TCP、TLS 失败阶段；
- VPN 分应用白名单状态及 Edge 同时段对照；
- 保活服务启动成功/失败及异常类型。

严格单变量对照：同一 APK、同一网络，分别加载首页与上次会话 URL；再对照 1.5.14 与 1.5.19。缺少这些证据前，不建议随机改 WebView 设置。

## 2. 输入框无光标 / 输入法失效

**高置信度定位到 WebView 可见性伪报策略。**

`KeepAliveWebView.onWindowVisibilityChanged()` 把系统传入的 visibility 无条件替换为 `View.VISIBLE`。1.5.17 虽加 `FloatService.isRunning` 条件，但项目在 `MainActivity.onCreate()` 自动启动保活，服务运行期间条件长期为真，效果与 1.5.16 基本相同。

这会让 WebView/Chromium 收到与 Android 窗口真实状态不一致的可见性信息。输入法连接、焦点、页面可见性是不同状态；伪造窗口可见不是可靠的输入法修复。1.5.17 的 `resyncVisibility()` 人工发送 GONE→VISIBLE 再 `requestFocus()`，不能抵消持续伪报。

建议：
1. 删除 `onWindowVisibilityChanged` 恒报覆盖，先恢复系统真实可见性。
2. 不用 `requestFocus()` 代替通话保活；焦点属于用户输入状态。
3. 分别记录真实 `document.visibilityState`、窗口焦点、输入框 focus/selection、IME show/hide；不能只看光标截图。
4. “保麦克风”与“输入法/窗口可见性”分开试验，一次只改一个系统层变量。

## 3. 切后台后麦克风的正确方向

前台服务、唤醒锁和悬浮窗能提高进程存活概率，但不能保证 Chromium WebView 在系统认定窗口不可见后继续采集麦克风；也不能靠把 WebView 谎报为 VISIBLE 保证媒体运行。

建议按风险从低到高：
1. 保留真实 WebView 生命周期；在前台服务启动成功且有真实录音会话时记录 WebRTC/AudioRecord 状态，不改窗口可见性。
2. 验证 PiP（画中画）作为可见承载：PiP 可能让 Activity 保持可见形态，但必须实机确认 Muse 网页是否允许媒体会话持续，不能预先承诺有效。
3. 若必须在普通后台、悬浮窗覆盖且 WebView 不可见时稳定通话，评估原生 WebRTC 音频会话/独立通话组件。microphone 类型前台服务只解决 Android 的前台服务权限与生命周期约束，不会自动让网页 WebRTC 后台运行。
4. 不建议把第二个 WebView 放进悬浮窗：它是另一套页面和 JS/WebRTC 会话，不会继承原 WebView 的活动通话。

## 4. “保活未运行”独立问题

指定 head 中 `startKeepaliveIfNeeded()` 有两个静默返回路径：没有悬浮窗权限或没有 RECORD_AUDIO 权限。调用 `startForegroundService()` 的异常只写 Log，UI 不展示原因。`FloatService.onCreate()` 若前台服务启动异常或悬浮窗挂载失败，会设置失败状态并 stopSelf。

Android 14+ 对 microphone 类型前台服务有 while-in-use / 后台启动限制，开机或后台重建尤其需要区分。邮件确认 ExpressVPN 白名单，不等于 Android “显示在其他应用上层”权限已确认。

建议状态诊断拆成：`MISSING_OVERLAY_PERMISSION`、`MISSING_RECORD_AUDIO`、`START_REQUEST_REJECTED`、`FOREGROUND_START_FAILED`、`OVERLAY_ATTACH_FAILED`、`RUNNING`；记录异常类型和启动来源。不要把服务未运行与网页连接失败混成一个根因。

## 5. 源码 / APK 管理

已确认：
1. `gradle/AGENTS.md` 声明唯一源码在 `gradle/app/src/main`、版本号在 `gradle/app/build.gradle.kts`；但仓库仍有根目录 `app/`，其 build.gradle 是 1.5.9/code15 旧副本。
2. `gradle/manual-build/` 仍保留旧 `src/`、`res/`、`AndroidManifest.xml`；当前 `build.sh` 确实只读 `../app/src/main`，所以这些是非构建输入，但容易被人工误用。根目录 `manual-build/` 也仍存在。
3. `build.sh` 使用固定本机绝对路径，依赖特定虚拟机环境，换机器不可直接复现。
4. APK 使用自动生成的 debug keystore，不是正式发布签名；若密钥被删除重建，旧安装包与新包可能无法覆盖安装。
5. 1.5.18 曾先编译交付、后续 1.5.19 才推代码，与新制度“先提交/推仓，再从该提交构建”冲突。
6. 当前没有 CI 构建、自动测试或 APK 元数据与源码提交号的强制绑定。

建议：
- 只保留一个活跃构建入口 `gradle/`；根目录旧 `app/` 和 `manual-build/` 移入明确的 archive/legacy 目录或从活跃树移除。
- 构建脚本结束时读取 APK 实际 applicationId/versionCode/versionName，与 Gradle 配置逐项比较，不一致即失败。
- 每个 APK 旁生成 build-info：Git SHA、branch、版本号、构建工具版本、时间、APK SHA-256、签名证书 SHA-256。
- 先 commit + push，再构建；构建记录的 commit 必须等于远程指定分支 head。
- 一逻辑一提交；代码、CHANGELOG、回归清单同批；未编译/未真机验明确标记。
- CI 编译成功不能替代麦克风、输入法的真机验收。

## 6. 证据缺口与最终裁定

| 项目 | 本轮结果 |
|---|---|
| 指定 head 与逐版总结 | 已读取 |
| MainActivity / WebViewClient / WebChromeClient | 已静态检查 |
| FloatService / FloatWindowManager / Manifest | 已静态检查 |
| Gradle 配置 / manual-build / AGENTS / 回归清单 | 已静态检查 |
| 1.5.18 源码 | 指定 head 中没有可审计提交；记录称当时未推仓 |
| APK 二进制 / 签名 | 未取得，未验证 |
| 真机网络 / 输入法 / 麦克风 | 未执行 |
| 编译 / 自动化测试 | 未执行 |

**最终：REVISE。** 可以高置信度否定“1.5.18 录音回调是 1.5.19 持续白板的唯一根因”；可以高置信度定位输入法风险来自伪造 WebView 窗口可见性；但网络中止的具体触发代码仍缺真机网络诊断证据。下一轮先加诊断并做单变量对照，不再一次性叠加多个系统层改动。
