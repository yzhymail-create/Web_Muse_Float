# Muse Float 仓库规矩（AI 进仓先读，2026-12-20 定）

全文制度：~/workspace/编码制度_20261220.md（R1–R11）。本文件是本仓库落地版。

## 单一事实源（R4）
- 唯一源码：`app/src/main/java/com/ian/musefloat/`（8 个 .kt）+ `app/src/main/res/` + `app/src/main/AndroidManifest.xml`。
- `manual-build/` 只有编译脚本 build.sh、README 和调试 keystore，从 app/src 取源码/资源，**禁止在 manual-build 下再放源码副本**。
- 版本号只在 `app/build.gradle.kts` 一处定义（versionCode/versionName）；build.sh 读它生成 manifest，不许手写第二处。
- 不依赖 AndroidX（手动编译路线无 Gradle 下载库）：父类用 android.app.Activity，通知用 android.app.Notification.Builder，主题用 android:Theme.Material。引入 AndroidX 依赖前必须先解决手动编译能拿到库，并经用户点头。

## 改代码流程（R1/R2/R3/R7）
1. 一句话说明只改一件事；说明里有「和/顺便」就拆。重构与功能分开。
2. 范围契约：先列允许动的文件清单，清单外不动；动函数/字段先 grep 全部调用方。
3. 改前按 `回归清单.md` 留基线，改后同清单对比，报告附两列。
4. 系统层改动（生命周期/权限/可见性/音频/悬浮窗）先写影响分析三行：功能靠哪层活着、这次碰哪几层、没碰的为什么不受影响。

## 审查（R8）
- 顺序写死（2026-12-20 用户令）：改完先自家冷检查（独立冷读、真打开代码、grep 全部调用方/创建点），属实问题修完，再送吉米/GPT 外审；不许没自查就送外审。发现机制：交付报告缺自查栏、或外审抓到自查范围内的真问题，即判定没执行退回补自查。
- 吉米与 GPT 无先后顺序：自查修完后同时送审、同时反馈，互不看对方结果（2026-12-20 用户纠正）。
- 吉米不可用（503 等）：重试一次，仍不行明说「吉米未审」，报用户二选一（等吉米 / 先真机验后补审），不许默默跳过、不许冒充已审。
- 审查通过 ≠ 做出来好，真机结果为准。

## 提交与交付（R5/R9/R11）
- 一逻辑一提交，说明写改什么+为什么；CHANGELOG.md 随改动同批更新。
- 版本号/提交号/产物文件名三对齐；未推仓明说。推仓攒批一次一张卡，推前算字节、查 .github/workflows/，推后远程回读。
- 旧版 APK 保留可退回，交付说清退回方法。
- 未经用户点头不编译、不推仓、不合 main。v1.5 分支未合 main（main 是 v1.4），合 main 须用户点头。

## 模块化低耦合（R12，验收标准）
- 用户原话：一改不能整个代码都得改。改一处只动一个模块，接口不变上下游零改动；diff 跨多个功能模块且非接口变更，即退回先抽接口。
- 现状：MainActivity.kt 3391 行一家独大是病灶。拆分方案（等用户点头单独做，本次不拆）：同模块按功能分包 webview/call/share/download/external-link，先抽接口再搬家，一次搬一个、行为不变、回归对比；MainActivity 只留组装与界面。
- 依赖单向：功能之间不许互相依赖实现，共享抽公共层；模块内部 private/internal 藏住，对外只露接口。

## Git（R13/R14）
- main 随时可交付，一件事一短命分支合完即删；发版打标签 v版本号不许挪；回滚用 revert 不 force-push；.gitignore 挡构建产物/密钥/local.properties。
