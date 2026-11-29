# Muse Float v1.5 — 独立参考实现

本目录是供主工程维护者 / Muse Agent 对照审查的参考代码，不会替换 `gradle/` 或 `b4a/` 中的现有源码，也不代表已通过 Android Studio 编译或华为真机验证。

## 这版优先解决什么

1. 分享入口：统一接收 Android `ACTION_SEND` 的文本/链接，严格提取 HTTP(S) URL，拒绝 `javascript:`、`file:`、`content:` 等非网页 scheme。
2. 分享暂存：通过私有 SharedPreferences 暂存链接，避免透明分享 Activity 启动主 Activity 时因进程/Activity 时序导致内容丢失。
3. WebView 权限：麦克风授权必须同时满足 Android 运行时权限已授予、请求来源是明确允许的 HTTPS origin、请求资源仅包含音频采集。
4. 导航边界：只在可信 Muse origin 内继续使用 WebView；外部 HTTPS 页面交给系统浏览器；非 HTTPS scheme 不直接放进 WebView。
5. 明确边界：网页 DOM 自动发送属于易变适配层，不能把“输入框清空”当作服务端已收到消息。必须单独做页面适配和发送结果验证。

## 文件

- `ShareLinkParser.kt`：分享文本中提取一个合法 HTTP(S) 链接。
- `PendingShareStore.kt`：跨 Activity 暂存待处理链接。
- `ShareActivity.kt`：Android 系统分享入口。
- `MuseWebSecurity.kt`：WebView 导航与麦克风权限策略。

## 接入方式

1. 将 Kotlin 文件放进 Gradle 工程的 `app/src/main/java/com/ian/musefloat/`。
2. 将 `ShareActivity` 注册到 Manifest（示例见下方）。
3. 在 `MainActivity.onCreate()` 和 `onNewIntent()` 中调用 `consumePendingShare()`。
4. 把 `MuseWebSecurity.install(...)` 接到现有 WebView。不要同时保留旧的、无来源校验的 `WebChromeClient.onPermissionRequest`。
5. 最后再实现 Muse 页面专用的 DOM 发送适配器；必须通过真机验证页面加载、输入、发送和失败反馈。

Manifest 注册示例：

```xml
<activity
    android:name=".ShareActivity"
    android:exported="true"
    android:theme="@android:style/Theme.Translucent.NoTitleBar"
    android:excludeFromRecents="true"
    android:noHistory="true">
    <intent-filter>
        <action android:name="android.intent.action.SEND" />
        <category android:name="android.intent.category.DEFAULT" />
        <data android:mimeType="text/plain" />
    </intent-filter>
</activity>
```

MainActivity 接收分享的最小接入示例：

```kotlin
private fun consumePendingShare() {
    PendingShareStore(this).take()?.let { sharedUrl ->
        // 此处只把链接交给“页面适配层”，不要直接假定 Muse DOM 选择器永远不变。
        museShareAdapter.enqueue(sharedUrl)
    }
}

override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    consumePendingShare()
}
```

## 安全与验证说明

- 当前允许的页面 origin 默认只有 `https://muse.ai` 和 `https://www.muse.ai`。如果登录流程实际跳转到其他域名，应先人工确认域名用途，再逐个加入白名单；不要为了“能登录”直接放开所有 HTTPS 网站的麦克风权限。
- Android 的麦克风运行时权限应由主 Activity 在前台向用户申请。网页请求到来时若尚未授权，拒绝本次网页请求并提示用户回到主界面授权；不要长期持有可能已失效的 `PermissionRequest`。
- 这组文件没有擅自修改前台服务、WakeLock、悬浮窗布局或 WebRTC 生命周期，避免参考分支对当前通话能力作未经验证的改变。
- 没有在本分支声称编译通过或真机通过。应在 Android Studio 构建后，至少验证：Muse 登录、麦克风请求、微信分享文章、分享重复触发、分享非法链接、外部网页跳转、后台通话。
