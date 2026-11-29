# Muse Float（B4A 版）

给 Muse 网页版做的一个安卓外壳 App，解决华为手机上 muse.ai 网页一切换 App 通话就断的问题。

官方 Muse 安卓版只在美/加/日/新/墨西哥/澳大利亚六地的 Google Play 上架，国内打不开，也没有官方 APK 可下，所以自己做一个壳。

**这个 B4A 版和 Gradle/Kotlin 版（`~/workspace/muse-android-gradle/`）功能一样、架构一样。**
区别只是开发工具：B4A 版用 B4A IDE 在 Windows 上编译；Gradle 版用 Android Studio 或命令行编译。
本机（Linux 虚拟机）编不出 B4A 的 APK——B4A IDE 是 Windows 程序——所以这个版本只交付源码，
编译要在你自己的 Windows 电脑上做。

## 这个 App 是干什么的

- 打开就是 muse.ai 网页，登录一次后登录态存在手机里，不用每次重登。
- 点“开悬浮窗”后，屏幕上出现一个小圆钮（显示字母 M），可以拖到任意位置。
  - 切到微信、浏览器等别的 App，小圆钮还在，通话不断。
  - 点小圆钮展开控制条：回到 Muse / 收起 / 关闭。
- 后台保活靠三件套：前台服务（常驻通知）+ 唤醒锁 + 悬浮窗本身是可见窗口。
- 语音通话用麦克风：App 会申请麦克风权限，网页申请麦克风时自动放行。

## 文件一览

| 文件 | 作用 |
|---|---|
| `MuseFloat.b4a` | 工程主文件：Main 界面（WebView + 顶栏）+ Manifest（权限、前台服务类型） |
| `Starter.bas` | B4A 入口服务，只放跨模块共享状态（悬浮窗是否在跑） |
| `FloatService.bas` | 前台服务：常驻通知保活 + 唤醒锁 + 悬浮窗（WindowManager 挂载、拖动、展开收起） |
| `AppPermissions.bas` | 权限辅助：悬浮窗权限检查/跳转、电池优化检查/申请 |
| `Files/icon.png` | 应用图标（也是通知图标） |
| `README.md` | 本文件 |

包名 `com.ian.musefloat`，应用名“Muse Float”，最低支持 Android 8.0。
界面全部用代码创建，没有用 `.bal` 布局文件。

用到的 B4A 库（都是 B4A 自带的标准库，不用另外下载）：
Core、JavaObject、Phone、RuntimePermissions。

## 在 Windows 上从零编译

### 第 1 步：装 B4A IDE（免费）

1. 打开 https://www.b4x.com/b4a.html ，按页面上的安装说明，一共三样东西：
   - **OpenJDK 19**：下载 zip，解压到 `C:\java`（不用安装，解压就行）。
   - **Android SDK 命令行工具 + required resources**：两个 zip，都解压到同一个文件夹，比如 `C:\Android`。
   - **B4A Full Version**：下载后安装（免费版就是完整版）。
2. 打开 B4A，点菜单 Tools → Configure Paths：
   - javac.exe 选 `C:\java\jdk-19.x\bin\javac.exe`。
   - android.jar 选 `C:\Android\platforms\android-34\android.jar`。
   - （如果装的是更新的 B4A 版本，页面上的版本号可能不一样，按页面当时的说明来。）
3. 还需要 Microsoft .NET Framework 4.5.2 以上，Windows 10/11 一般自带。

### 第 2 步：打开工程

1. 把整个 `muse-android-b4a` 文件夹拷到 Windows 电脑上。
2. 在 B4A 里点 File → Open，选 `MuseFloat.b4a`。
3. 打开后点左侧 Libs 标签，确认这四个库打了勾：Core、JavaObject、Phone、RuntimePermissions。
   （正常情况下打开工程就自动勾好了；如果有个别没勾，手动勾上再编译。）

### 第 3 步：编译出 APK

1. 手机用数据线连电脑，打开手机的开发者选项 → USB 调试；或者用 B4A-Bridge 无线连（手机上装 B4A-Bridge 应用，国内 Play 打不开的话用 USB 最省事）。
2. B4A 顶部编译模式选 **Release**（不要用 Debug，Release 的包才能直接发给别人装）。
3. 点 Run（F5）或菜单 Project → Compile & Run，第一次编译要一两分钟。
4. 编完后 APK 在工程目录的 `Objects` 文件夹里（`MuseFloat.apk`），拷到手机上安装就行。
   （Release 编译用的签名是 B4A 自动生成的调试签名，只能自己装着用，不能上架应用商店。）

### 常见编译问题

- **提示找不到 android.jar / javac**：回到第 1 步第 2 条，Configure Paths 没配对。
- **提示缺少库（missing library）**：Libs 标签里把上面四个库勾上。
- **提示 `SetServiceAttribute` 找不到服务**：确认 `FloatService.bas` 在工程目录里，
  并且 B4A 左侧模块列表里有 FloatService；重新打开一次工程试试。
- **内联 Java 报错**：确认 B4A 版本是 13.0 或更新（旧版对内联 Java 的支持不一样）。

## 安装到华为手机

1. 把 APK 传到手机，点安装。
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

## 哪些写法是查实的，哪些必须真机验证

**查实的（对照 b4x.com 官方论坛帖子写的）：**

- 内联 Java 加 WebChromeClient、放行麦克风（`onPermissionRequest` + `request.grant`），
  论坛原帖的 `addWCC` 模式，另有用户确认摄像头/麦克风能打开。
- 前台服务写法（`AutomaticForegroundMode = AUTOMATIC_FOREGROUND_NEVER` +
  `Service.StartForeground` + NB6/内置 Notification），多个论坛例程一致。
- `SetServiceAttribute(服务名, android:foregroundServiceType, "microphone")`，
  B4A 13 + targetSdk 34 下的已解决帖子确认不加这行会抛 `MissingForegroundServiceTypeException`。
- 悬浮窗权限检查（`Settings.canDrawOverlays`）与跳转设置页的 Intent 写法，Erel 原帖。
- `.b4a` 工程文件格式、`ManifestCode` 的 `~\n~` 编码、`.bas` 模块文件头，
  对照 GitHub 上真实 B4A 工程文件写的。
- `PhoneWakeState.PartialLock` / `ReleasePartialLock`，论坛例程一致。

**必须真机验证的（本机编不了 B4A，没法提前验证）：**

- **整个工程能不能一次编译通过。** 源码是按查实的格式手写的，B4A IDE 打开后
  仍有可能报个别错（比如某个库名大小写、某个属性拼写），按报错改就行，
  大多是小问题。
- **悬浮窗在服务里的触摸/点击事件。** 面板拖动、按钮点按依赖 B4A 把服务模块里
  创建的视图事件正常派发，模式有论坛先例（SD_FloatingButton 就是这么做的），
  但本工程没跑过，必须真机试。
- **WebRTC 在后台悬浮窗里是否持续不断。** 原理上前台服务 + 唤醒锁 + 可见悬浮窗
  能保住进程和麦克风，但华为 EMUI 的后台策略每个版本都不太一样，只有真机跑过才知道。
- **华为“应用启动管理”如果没设成手动管理**，服务可能在锁屏一段时间后被杀掉，
  悬浮窗跟着消失。这是华为系统行为，不是 App 的 bug，按上面专项设置处理。
- **长时间通话的耗电没测过。** B4A 的 `PartialLock` 没有超时自动释放，
  服务正常停止时会释放；如果服务被系统强杀，进程死了锁也就跟着放了。
- **没测过接电话/微信语音来电打断后**，Muse 通话能不能自动恢复。
- 本工程只申请麦克风，不申请摄像头；如果以后 Muse 网页版要视频通话，
  需要再加 CAMERA 权限，并把内联 Java 里的放行逻辑改成音视频都放行。
