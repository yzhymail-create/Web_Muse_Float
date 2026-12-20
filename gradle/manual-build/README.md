# 手动编译版（不用 Gradle）

## 这是什么

不用 Gradle、直接调 Android SDK 命令行工具编译的脚本。成品 APK 在 `out/app-debug.apk`。

**单一源码（2026-12-20 合并）**：源码/资源/manifest 全部在 `../app/src/main/`，
本目录只有 build.sh，不再放副本；版本号只在 `../app/build.gradle.kts` 一处，
build.sh 读它生成 manifest。改代码只改 app/src 一处。

## 为什么要它

本虚拟机（Muse 沙箱）拦掉了 Java 进程发起的 TCP 连接，而 Gradle
客户端和守护进程之间必须走本地 TCP 通信——守护进程能启动、能监听，
但客户端一连就被沙箱截住，收到一条 `muse: Other TCP connections is
turned off...` 的提示（首字节 `m`=109，就是 Gradle 报错里的
`Unexpected type tag 109 found`）。实测确认：Python 进程之间本地
TCP 正常，Java 进程发起的本地 TCP 必被截。所以 Gradle 在这里
**跑不起来，不是配置问题**，换堆大小、换 GRADLE_USER_HOME 都没用。

要让 Gradle 能跑，须在 Muse 设置 → Permissions → Direct network
protocols 里把 `other_tcp` 从 Deny 改成 Ask（用户自己在设置里改，
代理改不了）。改完之后用回 Gradle 工程（`../`）正常编译即可。

## 和 Gradle 版的区别（只有这些，功能一致）

| 地方 | Gradle 版 | 手动版 |
|---|---|---|
| Activity 父类 | AppCompatActivity | 系统 android.app.Activity |
| 权限申请 | androidx Activity Result API | 系统 requestPermissions + onRequestPermissionsResult |
| 返回键 | OnBackPressedCallback | onKeyDown |
| 通知 | NotificationCompat | 系统 Notification.Builder |
| 主题 | Theme.AppCompat.Light.NoActionBar | android:Theme.Material.Light.NoActionBar |
| 依赖 | appcompat / core-ktx / activity-ktx | 零依赖，只用系统 API + Kotlin 标准库 |

`FloatWindowManager.kt` 和 Gradle 版一字不差；`AndroidManifest.xml`
和 `res/` 是 `../app/src/main/` 的拷贝，只改了 `themes.xml` 的父主题。

## 怎么编译

本虚拟机里直接跑（工具链都已装好）：

```bash
bash manual-build/build.sh
```

步骤：aapt2 编译资源 → aapt2 链接出 R.java 和 APK 骨架 →
kotlinc 编译源码 → d8 转 dex → zip 塞进 APK → zipalign 对齐 →
apksigner 调试签名 → 校验。脚本最后会打印包名、版本和签名校验结果。

换机器编译时，改 `build.sh` 开头的 `JAVA_HOME` / `ANDROID_HOME` /
`KOTLIN_HOME` 三个路径即可；另需 JDK 17、Android SDK
（platforms/android-34 + build-tools 34.0.0）、Kotlin 独立编译器
1.9.22（kotlin-compiler-1.9.22.zip，GitHub JetBrains/kotlin 发布页下载）。

## 注意

- 签名用的是脚本自动生成的调试 keystore（`debug.keystore`），
  只能自用安装，不能上架应用商店。正式发布要换自己的 release key。
- 这个 APK 只在虚拟机里做了“编出来 + 签名校验通过”的验证，
  **没在真机上装过**。装到华为手机上之后，按主 README 的测试清单
  逐项测（登录、切 App 通话不断、悬浮窗拖动、锁屏再回来）。
