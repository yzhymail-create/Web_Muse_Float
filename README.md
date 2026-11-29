# Muse Float

给 Muse 网页版做的安卓外壳 App：WebView 打开 muse.ai + 悬浮窗 + 前台服务保活，解决华为手机上 muse.ai 网页一切换 App 通话就断的问题。

包名 `com.ian.musefloat`，应用名“Muse Float”，最低支持 Android 8.0。

## 两个版本（功能一样，开发工具不同）

| 目录 | 说明 |
|---|---|
| `gradle/` | Gradle / Kotlin 版。用 Android Studio 编译；`gradle/manual-build/` 是不用 Gradle 的手动编译版（Linux 命令行直接编，2026-11-24 已编出 APK 并校验通过）。详见 `gradle/README.md`。 |
| `b4a/` | B4A 版。用 B4A IDE 在 Windows 上编译。详见 `b4a/README.md`。 |

各子目录的 README 里提到的本地路径（`~/workspace/muse-android-gradle/`、`~/workspace/muse-android-b4a/`）对应本仓库的 `gradle/`、`b4a/`。

## 编译前须补的图标文件

推送通道只支持文本文件，下面 13 张 PNG 图标不在仓库里，编译前须放回对应位置（图标另附在发布包里）：

- `gradle/app/src/main/res/mipmap-mdpi/ic_launcher.png`
- `gradle/app/src/main/res/mipmap-hdpi/ic_launcher.png`
- `gradle/app/src/main/res/mipmap-xhdpi/ic_launcher.png`
- `gradle/app/src/main/res/mipmap-xxhdpi/ic_launcher.png`
- `gradle/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png`
- `gradle/app/src/main/res/drawable/ic_notification.png`
- `gradle/manual-build/res/` 下同样 6 个文件（与上面同名同内容）
- `b4a/Files/icon.png`

`gradle/manual-build/debug.keystore` 不用补：`build.sh` 在缺失时会自动生成调试 keystore。

## 真机验证状态

APK 只在虚拟机里做了“编出来 + 签名校验通过”的验证，没在真机上装过。装到华为手机上之后，按 `gradle/README.md` 里的测试清单逐项测（登录、切 App 通话不断、悬浮窗拖动、锁屏再回来）。华为专项设置（应用启动管理手动管理、忽略电池优化、锁后台、悬浮窗权限）见各子目录 README。
