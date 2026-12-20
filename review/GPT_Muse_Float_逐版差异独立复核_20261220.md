# Muse Float 1.5.14–1.5.21 逐版独立复核报告（2026-12-20）

- 审查对象：`yzhymail-create/Web_Muse_Float`
- 邮件指定基准：`v1.5` / `3d623494458abec54a7aca07906c28faf199711a`
- 复核分支：`review/gpt-muse-float-version-diff-20261220`
- 本报告只基于远程 Git 源码、提交差异及 Muse 提供的真机记录；没有 APK、设备 logcat、WebView netlog 或抓包数据。
- 边界：未修改 `v1.5`、未修改 `main`、未合并、未编译、未部署、未要求用户继续逐版安装。

## 1. 结论摘要

**结论：REVISE（问题定位尚未闭环；不建议据此发布或合并）。**

目前可以较有把握地确认：

1. 麦克风/输入法回归的第一组高风险改动在 1.5.15–1.5.17 的 `KeepAliveWebView` 可见性覆盖逻辑；1.5.16 的无条件恒报 VISIBLE 是最明确的生命周期风险点。1.5.17 的条件判断并未形成真正的“只在通话时启用”，因为 `startKeepaliveIfNeeded()` 在 Activity 创建时自动启动服务，正常运行时 `FloatService.isRunning` 会一直为 true。
2. 1.5.15 同时做了源码合并、AndroidX 到系统 Activity/API 的迁移、加载遮罩/错误页、恢复 URL、下载和外链处理等多项变更。因此不能把 1.5.15 的麦克风退步单独归因于 KeepAliveWebView；应把该提交视为大范围变更，逐项做差异审查。
3. 1.5.18 code24 没有独立远程提交快照。现有仓库无法证明用户安装的 code24 APK 对应哪一份确切源码，也无法对该版逐行做可靠审查。
4. 1.5.19 的远程代码确实移除了 KeepAliveWebView 的可见性覆盖和 1.5.17 的回前台重同步，但留下 `micCandidateUntilMs`、`recordingCallback` 等无用字段，以及始终为“关”的 `callDiag` 诊断残留。回退意图基本实现，但清理不完整。
5. 网络连接问题尚不能定位到某一段 Android 代码。1.5.15–1.5.21 的 Muse/auth 导航放行主干基本稳定；未发现主动 `stopLoading()` 或明确拦截 `muse.ai` / `auth.muse.ai` 的逻辑。但静态检查不能排除 WebView/Chromium、VPN 分流、DNS、TLS、系统网络栈、服务端或设备策略。
6. Muse 的“分享计数清零=数据被清”推断不成立。分享计数是 Activity 内存字段，Activity/进程重建就会重置；计数清零不能证明 Cookie、DOM Storage 或 App 数据被清除。

## 2. 逐版代码差异复核

### 1.5.14 → 1.5.15：高风险的大范围变更

关键提交：`f910144ad7bf898dbb3d0931209ad728d0bcae2b`（1.5.15/code21 源码合并与麦克风候选修复）。

本次不止增加 KeepAliveWebView，还包括：
- 两套源码合并为 Gradle 目录唯一源码；
- `AppCompatActivity` / AndroidX Activity Result 等迁移到系统 `Activity`、原生权限回调；
- 新增原生加载/错误遮罩、恢复 URL、加载超时、渲染进程恢复；
- 下载处理和外部链接路由；
- WebView 布局改为 FrameLayout + 自定义 KeepAliveWebView。

KeepAliveWebView 初版同时覆盖 `onWindowVisibilityChanged()` 与 `onVisibilityChanged()`，无条件向 WebView/Chromium 报告 VISIBLE。这是一个跨 WebView 生命周期的全局行为改变，且当时未做真机 visibilityState、音轨状态和输入法对照验证。

**判断：** 这是麦克风回归最早出现的版本，也是首要排查点；但同一提交还改了权限/Activity/API 和加载流程，证据不足以把回归唯一归因于自定义 WebView。建议逐项对照 1.5.14 与 1.5.15 的权限请求回调、前台服务启动时机、WebView 实例替换与生命周期。

### 1.5.16：无条件窗口可见性覆盖仍是 P1 风险

关键提交：`b4328d8e9e0d1e90f92529481837e9b8cbea039a`。

KeepAliveWebView 最终收窄为只覆盖 `onWindowVisibilityChanged()`，但仍无条件调用 `super.onWindowVisibilityChanged(View.VISIBLE)`。用户反馈输入框无光标、无法删除文字。

这个回归与“伪造窗口可见性”在时间上吻合，但还没有足够证据证明它是唯一根因。无条件覆盖会让 Chromium 收不到真实窗口可见性变化；它可能影响页面可见性/媒体生命周期，也可能干扰输入法焦点状态。不能将“WebView 仍能显示”当成其生命周期行为正确的证明。

### 1.5.17：条件判断没有实现真正的通话态

关键提交：`4ec9c03ec89cd9c373b8d02081f53d58fe6c22bd`。

逻辑改为：
- `FloatService.isRunning == true` 时仍恒报 VISIBLE；
- 否则透传真实 visibility；
- onResume 手动调用 `resyncVisibility()`，再调用 `webView.requestFocus()`。

问题：
- MainActivity onCreate 会调用 `startKeepaliveIfNeeded()`，所以正常使用时服务通常自动运行；“服务运行中”并不等于“正在语音通话”。因此条件分支实际很可能长期等价于 1.5.16。
- `resyncVisibility()` 直接手动调用 WebView 的窗口可见性回调，不等于 WindowManager 真正发生了一次窗口可见性转换；这不是可靠的 Chromium/IME 恢复接口。
- `webView.requestFocus()` 只请求原生 View 焦点，不能保证网页内部 input/contenteditable 获得 DOM 焦点或恢复光标。

**判断：** 1.5.17 的修复判据不成立，真机结果“输入法仍不可用”与此一致。不要继续在这个条件判断上叠加更多回调。

### 1.5.18：缺失可审查的远程快照

问题总结记载 code24 新增录音回调、候选窗口和 callActive 判断，但明确标记“未推仓时交付”。目前没有 code24 对应的远程 commit/源码快照。

**判断：** 无法根据当前仓库精确指出 1.5.18 哪一行导致 ERR_CONNECTION_ABORTED。任何把故障直接归因于 `registerAudioRecordingCallback` 或 `setCallActive` 的说法都属于猜测。应先补交付 APK 的 SHA-256、源码快照 SHA 和编译时间对应关系；不要让用户重新安装未知源码版本来做定位。

### 1.5.19：回退方向有效，但有残留

关键提交：`958eef0fd9eb722eb2a9f7cc6640be860d424953`。

远程代码将 KeepAliveWebView 改为不覆盖 visibility 的普通 WebView 子类，并移除了 1.5.17 的 resyncVisibility/requestFocus。布局仍通过 KeepAliveWebView 类名创建，但其行为已是普通 WebView 的可见性行为。

同时仍留有：
- `micCandidateUntilMs`；
- `recordingCallback`；
- `callDiag`，并被拼入诊断摘要，但没有完整的活动通话检测逻辑。

这说明回退并非完全清理。它们未必导致网络中断，但增加维护误读风险，应在独立清理提交中删除或补齐真实实现，不能保留看似正在工作的假诊断。

### 1.5.20：有效的组合回退，不是单变量实验

关键提交：`4858d56ca84f682df7da55b2c8805f0bae44586c`。

同时做了三项变化：
- 布局和渲染进程恢复实例改为普通 WebView；
- 冷启动强制加载 `MUSE_URL`，暂时不恢复上次对话 URL；
- 删除 `setRendererPriorityPolicy(RENDERER_PRIORITY_IMPORTANT, false)`。

这能作为组合回退，不能区分三项中哪一项影响了连接。它也没有改变 `cacheMode = LOAD_DEFAULT`，没有清 WebView HTTP 缓存，更没有证明缓存命中/过期。

**判断：** 如果 1.5.20 仍无法连接，能降低“自定义 WebView / 恢复 URL / renderer priority”这组变量的嫌疑，但不能证明缓存、网络或 WebView provider 无关。

### 1.5.21：诊断增强，但记录仍不充分

关键提交：`30cd2b825f9ee7b0df9efcde4a03e10f60896495`。

新增子资源网络错误与 HTTP >=400 的诊断，这是正确方向。但 `lastErrorDiag` 是单一字符串，多次子资源错误会覆盖前一次；如果要定位首个关键失败，单一“最后一次错误”不够。

建议采用有上限的事件列表（例如最近 30 条），分别记录主框架与子资源事件，并包含时间、错误码、资源 host/path 摘要、是否主框架、导航序号。必须剔除 query、fragment、token、完整对话 ID 和用户内容。不要将所有子资源失败直接升级成整页错误。

## 3. 网络路径代码核查

### 已确认的事实

- WebView 设置仍为 `cacheMode = LOAD_DEFAULT`，Cookie 接受与第三方 Cookie 设置持续存在。
- Muse 主域及其子域在 `shouldOverrideUrlLoading()` 中被识别为 Muse host，导航留在 Float 内；`auth.muse.ai` 属于该规则覆盖范围。
- Google/Apple 登录域有单独保留逻辑；服务器重定向和无手势导航也不会被外部浏览器路由拦截。
- `onReceivedSslError()` 对证书校验错误执行 cancel，是安全行为；若设备上出现证书错误，应记录具体 host/错误信息，不应改成无条件 proceed。
- `onReceivedError()` / `onReceivedHttpError()` 是错误回调，本身不会取消正在进行的网络请求。
- 未发现主动调用 `stopLoading()` 的证据。

### 需要纠正的推断

1. `ERR_CONNECTION_ABORTED (-6)` 不能单凭错误码归因于 VPN/DNS/TLS，也不能证明一定不是 App。它是结果信号，不是根因。
2. “Edge 同网络可用”不能完全证明 WebView 网络路径相同。Edge 与 Android System WebView 的进程、网络配置、DNS 缓存、代理/证书行为可能不同。
3. “Edge 与 Muse Float 均加入 ExpressVPN 白名单”只证明用户按界面配置了应用规则，不证明 auth 子域实际走了预期出口。
4. 分享计数清零不是 App 数据清除证据。相关计数在 Activity 内存中；Activity/进程重建就会重置。登录态丢失需要单独检查 Cookie/站点数据是否真的被清理、Cookie 是否过期、auth 是否拒绝或未能完成回跳。

## 4. 最可能的问题范围与优先级

| 优先级 | 范围 | 结论 |
|---|---|---|
| P1 | 1.5.15–1.5.17 WebView 可见性覆盖 | 已确认高风险；与输入法回归时间吻合 |
| P1 | 1.5.15 大范围源码/API 合并 | 同时改动过多，必须审查权限与 Activity 生命周期差异 |
| P1 | 1.5.18 交付物与源码对应关系 | 无远程快照，不能做精确归因 |
| P1 | 1.5.20/1.5.21 auth 网络路径 | 需要网络层证据；静态代码尚未找到明确拦截 |
| P2 | 1.5.21 单字符串错误诊断 | 可能覆盖首个失败事件 |
| P2 | 1.5.19 通话诊断残留 | 清理不完整，易误导维护者 |

## 5. 可执行修复建议

### A. 暂停继续使用 visibility 恒报方案

- 不要再用 `onWindowVisibilityChanged()` 恒报 VISIBLE 作为麦克风保活的发布修复。
- 不要用 `FloatService.isRunning` 代表通话活动状态。
- 不要人工调用 WebView 的生命周期回调模拟系统事件。
- 保持普通 WebView 作为基线。先独立验证 WebRTC 麦克风权限是否已授予、录音是否真实启动、AudioRecord 是否被系统打断，以及切后台前后远端是否收到音轨。
- 若要支持后台通话，优先研究 Android 支持的 Picture-in-Picture/真实可见的小窗或系统认可的媒体/通话架构；前台服务只提高进程存活优先级，不等于保证 WebView 隐藏页继续采集麦克风。不要把 PiP 当成无需改造即可保证 WebRTC 的银弹，必须在目标 Android/Huawei 设备上验证。

### B. 网络问题先做只读诊断，不再叠加麦克风改动

建议独立诊断构建，仅增加观测，不改变导航、缓存、Cookie 或 WebView 生命周期：
1. 用有上限的事件列表记录主框架与子资源错误，按 host/path 摘要去敏。
2. 记录 `onPageStarted` 的 host、时间、导航序号，以及 `onReceivedSslError` 的 host/证书错误类别。
3. 记录主框架是否完成、页面根节点/应用初始化是否就绪；不能把 onPageCommitVisible 或 onPageFinished 当成 Muse SPA 已可用。
4. 分别测试 muse.ai 与 auth.muse.ai；记录失败发生在 DNS/TLS/HTTP/页面初始化哪个阶段。WebView 回调拿不到完整 DNS/TLS 细节时，明确标记“证据不足”，不要伪造根因。
5. Edge 对照要在同一时间、同一网络、同一 VPN 配置下测试同一 host，并记录系统 WebView provider 版本。

### C. 缓存实验必须保持单变量并保留登录态

- A 组保持当前 LOAD_DEFAULT。
- B 组仅清 WebView HTTP resource cache 后重载首页。
- 不清 Cookie、不清 DOM Storage、不清 App 数据、不换 APK、不换 VPN。
- 记录同一关键资源的失败率和页面是否初始化。
- 只有 B 稳定恢复且 A 稳定失败，缓存假设才获得较强支持。

### D. 建立可追溯的 APK/源码映射

每次交付记录：
- versionName/versionCode；
- 源码 commit SHA；
- APK SHA-256；
- 构建脚本 SHA；
- 构建时间与设备测试结果。

未推仓源码不得作为已审查版本交付。对 1.5.18 应明确标注“源码快照缺失、无法独立复核”，不要让它成为逐版根因结论的证据。

## 6. 最终意见

**REVISE。**

目前最清楚的代码风险，是 1.5.15–1.5.17 对 WebView 可见性生命周期的伪造；1.5.16 无条件恒报 VISIBLE 尤其危险，1.5.17 的服务运行条件并没有代表真实通话态。网络错误方面，现有静态证据不足以把根因定为缓存，也不足以定为 VPN/DNS/TLS。1.5.18 缺少远程快照，不能做精确逐行归因。

建议先保持 1.5.20/普通 WebView 作为网络诊断基线，单独补齐网络证据；麦克风问题另开独立实验，不要把可见性、录音回调、网络和缓存改动继续混在同一版。整个过程不修改 v1.5/main，不要求用户反复安装没有源码映射的 APK。
