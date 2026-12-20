# CHANGELOG

## 2026-12-20（未发版，版本号仍 1.5.15/code21）
- 麦克风修复：新增 KeepAliveWebView，系统报「不可见」时恒报告可见，防悬浮窗/切后台时 Chromium 按隐藏页停麦克风。未编译、未真机验、吉米未审（503）。
- 源码合并（方案 A）：Gradle 目录为唯一源码，内容以手动版（不用 AndroidX、手机实际在跑）为准；manual-build 只剩编译脚本，从 app/src 取文件；版本号只在 app/build.gradle.kts 一处。行为不变，未编译真机验。
- 新增仓库规矩 AGENTS.md、回归清单.md（编码制度 R3/R10 落地）。
