# CHANGELOG

## 2026-12-20（1.5.17/code23，只修麦克风）
- 1.5.16 真机输入框没光标删不了字，用户令回退后只修语音麦克风、其他不动。KeepAlive 改条件恒报：只在悬浮保活运行中吞 GONE，保活没开原样透传；回前台补可见性边沿+requestFocus 重同步光标。

## 2026-12-20（1.5.22/code28）
- 外部链接版：手势外链转 Edge（登录页/身份方/muse 子域留内）；scheme 白名单 tel/mailto/sms/geo；下载兜底提示按实际结果。自查冷读无阻断问题。

## 2026-12-20（1.5.21/code27）
- 诊断版：子资源网络错误与 HTTP>=400 记进状态诊断，不再只写日志。

## 2026-12-20（1.5.20/code26）
- 回退到能用：布局与渲染恢复改回普通 WebView、冷启动只开首页不用恢复 URL、删渲染优先级。先保证进得去能打字，麦克风另查。

## 2026-12-20（1.5.18/code24）
- 在 1.5.17 基础上升版解决问题（用户令不跳过）：恒报改只在语音通话中开（网页放行麦克风置候选+录音回调确认 VOICE_COMMUNICATION/候选期任意录音，录音清空自动关），平时原样透传与普通 WebView 一致修文字输入；删回前台重同步。状态诊断加通话恒报行。未真机验。

## 2026-12-20（1.5.16/code22，待真机验）
- GPT 收窄后复审 REVISE 处置：P1（onCreate 自动保活不查偏好）用户确认有意设计不改，注释写明打开即自动保活、主动关闭只在本次会话有效；P2 manual-build 旧副本标注非构建输入。升 1.5.16/code22 编译真机验麦克风。

## 2026-12-20（未发版，版本号仍 1.5.15/code21）
- GPT 独立复审 REVISE 后收窄（用户拍板）：KeepAliveWebView 删焦点恒报与 onVisibilityChanged 恒报，只留窗口可见一层，注释改候选 workaround 待真机验证（吉米让加焦点、GPT 让删，两边无真机证据，按证据纪律收窄；真机仍听不见再单独加回焦点层测）。修首次授权麦克风后保活不自动启动（用户主动关过则不重开）。README 标注仓库根目录 app/ 为历史遗留非构建源。未编译、未真机验。
- 麦克风修复：新增 KeepAliveWebView，系统报「不可见」时恒报告可见，防悬浮窗/切后台时 Chromium 按隐藏页停麦克风；渲染进程恢复新建的 WebView 同样用 KeepAliveWebView（2026-12-20 自查补）。吉米审查 REVISE（hydrogen 503、flash-lite 审完）：补 onWindowFocusChanged 恒报有焦点、build.sh 版本号正则容错+读不到停、kotlinc 递归收 .kt；onVisibilityChanged 恒报保留（只通知 WebView 内部、无实证副作用）。冷读 REVISE 已修：渲染进程优先级拉满不让步、待放行麦克风请求覆盖先拒绝、文档双写残留清理、恢复 WebView 补 id 且挂不上走错误页、build.sh 遇 assets/.java 停、lowercase 统一 Locale.US、删 manual-build 旧产物。未编译、未真机验（真机加验 visibilityState、切后台回来键盘弹出、渲染恢复后通话）。
- 源码合并（方案 A）：Gradle 目录为唯一源码，内容以手动版（不用 AndroidX、手机实际在跑）为准；manual-build 只剩编译脚本，从 app/src 取文件；版本号只在 app/build.gradle.kts 一处。行为不变，未编译真机验。
- 新增仓库规矩 AGENTS.md、回归清单.md（编码制度 R3/R10 落地）。
