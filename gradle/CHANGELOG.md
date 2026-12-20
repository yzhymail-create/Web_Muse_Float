# CHANGELOG

## 2026-12-20（未发版，版本号仍 1.5.15/code21）
- 麦克风修复：新增 KeepAliveWebView，系统报「不可见」时恒报告可见，防悬浮窗/切后台时 Chromium 按隐藏页停麦克风；渲染进程恢复新建的 WebView 同样用 KeepAliveWebView（2026-12-20 自查补）。吉米审查 REVISE（hydrogen 503、flash-lite 审完）：补 onWindowFocusChanged 恒报有焦点、build.sh 版本号正则容错+读不到停、kotlinc 递归收 .kt；onVisibilityChanged 恒报保留（只通知 WebView 内部、无实证副作用）。冷读 REVISE 已修：渲染进程优先级拉满不让步、待放行麦克风请求覆盖先拒绝、文档双写残留清理、恢复 WebView 补 id 且挂不上走错误页、build.sh 遇 assets/.java 停、lowercase 统一 Locale.US、删 manual-build 旧产物。未编译、未真机验（真机加验 visibilityState、切后台回来键盘弹出、渲染恢复后通话）。
- 源码合并（方案 A）：Gradle 目录为唯一源码，内容以手动版（不用 AndroidX、手机实际在跑）为准；manual-build 只剩编译脚本，从 app/src 取文件；版本号只在 app/build.gradle.kts 一处。行为不变，未编译真机验。
- 新增仓库规矩 AGENTS.md、回归清单.md（编码制度 R3/R10 落地）。
