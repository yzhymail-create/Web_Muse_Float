# Muse Float（Gradle / Kotlin 版）

给 Muse 网页版做的一个安卓外壳 App，解决华为手机上 muse.ai 网页一切换 App 通话就断的问题。

官方 Muse 安卓版只在美/加/日/新/墨西哥/澳大利亚六地的 Google Play 上架，国内打不开，也没有官方 APK 可下，所以自己做一个壳。

## 这个 App 是干什么的

- 打开就是 muse.ai 网页，登录一次后登录态存在手机里，不用每次重登。
- 点“开悬浮窗”后，屏幕上出现一个小圆钮（显示字母 M），可以拖到任意位置。
  - 切到微信、浏览器等别的 App，小圆钮还在，通话不断。
  - 点小圆钮展开控制条：回到 Muse / 收起 / 关闭。
- 后台保活靠三件套：前台服务（常驻通知）+ 唤醒锁 + 悬浮窗本身是可见窗口。
- 语音通话用麦克风：App 会申请麦克风权限，网页申请麦克风时自动放行。
- 冷启动先显示原生品牌加载页，不再露白板；会恢复上次打开的 Muse 对话。网络、服务器、证书或页面进程出错时，本地错误页会说明类别并给重试按钮。缓存固定用 WebView 默认策略，不自动切离线强缓存，也不保存网页截图。对话里点的外部链接转到外部浏览器打开（优先 Edge），不占用 Float 当前页；muse.ai 站内页和登录跳转仍留在 Float 里。点下载会在 Float 内下载并存到系统下载文件夹（带登录 Cookie，blob 内容也支持），完成或失败都有提示。

## 源码位置（单一事实源）

唯一源码在本目录 `app/src/main/`（仓库里是 `gradle/app/src/main/`），手动构建与 Gradle 都用它。仓库根目录的 `app/` 是历史遗留副本，非构建源、禁止修改，改了不生效。

## 文件一览

| 文件 | 作用 |
|---|---|
| `app/src/main/java/com/ian/musefloat/MainActivity.kt` | 主界面：WebView 打开 muse.ai、麦克风授权、悬浮窗开关 |
| `app/src/main/java/com/ian/musefloat/FloatService.kt` | 前台服务：常驻通知保活 + 唤醒锁 + 挂悬浮窗 |
| `app/src/main/java/com/ian/musefloat/FloatWindowManager.kt` | 悬浮窗：小圆钮/控制条、拖动、展开收起、回到全屏 |
| `app/src/main/AndroidManifest.xml` | 权限 + 前台服务类型（microphone）声明 |
| `app/src/main/res/layout/activity_main.xml` | 主界面布局 |
| `app/src/main/res/layout/float_window.xml` | 悬浮窗布局 |
| `gradle.properties` | 编译配置（堆内存故意设小，见下） |
| `manual-build/` | 不用 Gradle 的手动编译版（源码与上面功能一致，零 AndroidX 依赖）+ `build.sh`，本虚拟机里就是用它编出的 APK |

包名 `com.ian.musefloat`，应用名“Muse Float”，最低支持 Android 8.0。

## 在这台虚拟机上编译（已验证的路子：手动编译）

**先说清楚：Gradle 在这台虚拟机上跑不起来。** 本沙箱拦掉了 Java 进程
发起的 TCP 连接，而 Gradle 客户端和守护进程之间必须走本地 TCP 通信——
守护进程能启动，但客户端一连就被截住，报错 `Could not receive a message
from the daemon / Unexpected type tag 109`。实测确认过：Python 进程之间
本地 TCP 正常，Java 进程发起的本地 TCP 必被截，换堆大小、换目录都没用。
要让 Gradle 能跑，须在 Muse 设置 → Permissions → Direct network
protocols 里把 `other_tcp` 从 Deny 改成 Ask（用户自己在设置里改）。
在那之前，用手动编译版：

```bash
bash ~/workspace/muse-android-gradle/manual-build/build.sh
```

它直接调 aapt2 / kotlinc / d8 / zipalign / apksigner，一步步编出 APK，
不走 Gradle。编完的 APK 在：

```
manual-build/out/app-debug.apk
```

2026-11-24 已编出并校验通过：709,819 字节，包名 com.ian.musefloat，
版本 1.0（versionCode 1），minSdk 26 / targetSdk 34，v2+v3 签名验证通过，
三位源码类都在 dex 里。工具链位置：JDK Temurin 17 在
`~/workspace/android-build/jdk-17`，Android SDK 在 `~/workspace/android-sdk`，
Kotlin 独立编译器 1.9.22 在 `~/workspace/android-build/kotlin-1.9.22`。
单一源码（2026-12-20 合并）：源码只在 `app/src/main/`，手动编译与 Gradle 共用一份，见 `manual-build/README.md`。

在内存充裕的电脑上用 Gradle 编时，可以把 `gradle.properties` 里的
`-Xmx1g` 改成 `-Xmx2g`，编译会快不少。

## 在 Windows 电脑上编译（Android Studio）

1. 装 Android Studio（官网免费下），第一次打开让它自己把 SDK 装好。
2. 打开这个文件夹（File → Open，选 `muse-android-gradle`）。
3. 等右下角 Gradle 同步完成。
4. 点 Build → Build App Bundle(s) / APK(s) → Build APK(s)。
5. 编完点通知里的 locate，拿到 `app-debug.apk`，传到手机上安装。

## 安装到华为手机

1. 把 `app-debug.apk` 传到手机（微信发给自己、数据线、网盘都行），点安装。
2. 首次打开会弹麦克风权限，点“允许”。
3. 点“开悬浮窗”，按提示去系统设置里打开“在其他应用上层显示”，回来再点一次。
4. 再按提示允许“忽略电池优化”（如果没弹提示，见下面华为专项设置手动开）。

## 华为手机专项设置（很重要）

华为 EMUI 杀后台很凶，只靠 App 自己的保活可能不够，下面几项建议都开：

1. **应用启动管理**：设置 → 电池 → 应用启动管理 → 找到“Muse Float”→ 关掉“自动管理”，改成手动管理，三个开关（自启动、关联启动、后台活动）全打开。
2. **忽略电池优化**：设置 → 电池 → 更多电池设置 → 受保护应用（或“忽略电池优化”）→ 把本应用加进去。不同 EMUI 版本入口名字可能不一样，在设置里搜“电池优化”能找到。
3. **锁后台**：打开多任务界面（方形导航键或上滑停顿），找到本应用，下拉一下锁定（卡片上方出现小锁图标）。
4. **悬浮窗权限**：设置 → 应用和服务 → 应用管理 → Muse Float → 权限 → 悬浮窗 → 允许。也可以在设置里直接搜“悬浮窗”。

## 测试清单（装好后逐项试）

1. 打开 App，能正常显示 muse.ai 登录页；登录后关掉重开，不用重新登录。
2. 开始语音通话，按 Home 键回桌面，通话不断；小圆钮还在屏幕上。
3. 打开微信聊几句，再点小圆钮 → 回到 Muse，通话还在继续。
4. 拖动小圆钮到屏幕另一边，位置跟手；点一下展开控制条，三个按钮都能用。
5. 锁屏 1 分钟再回来，通话不断，悬浮窗还在。
6. 点控制条的“关闭”，悬浮窗消失、通知栏的常驻通知消失。

## 没验证过的地方（实话）

- **WebRTC 在后台悬浮窗里是否持续不断，必须真机实测。** 原理上前台服务 + 唤醒锁 + 可见悬浮窗能保住进程和麦克风，但华为 EMUI 的后台策略每个版本都不太一样，只有在用户自己的手机上跑过才知道。
- **华为“应用启动管理”如果没设成手动管理**，服务可能在锁屏一段时间后被杀掉，悬浮窗跟着消失。这是华为系统行为，不是 App 的 bug，按上面专项设置处理。
- **长时间通话的耗电没测过。** 唤醒锁最长 10 小时自动释放，通话本身也耗电，属于正常开销。
- **没测过接电话/微信语音来电打断后**，Muse 通话能不能自动恢复。系统来电会抢麦克风，恢复情况要实测。
- 本工程只申请麦克风，不申请摄像头；如果以后 Muse 网页版要视频通话，需要再加摄像头权限。

## 另一个版本

同一功能还有 B4A 版源码在 `~/workspace/muse-android-b4a/`（给 Windows 上 B4A IDE 编译用）。
两个版本功能一样，架构也一样（WebView 在主界面 + 前台服务保活 + 悬浮窗控制条）。
本机编出的 APK 走的是 Gradle 这一版的代码（手动编译工具链，见上面）。
