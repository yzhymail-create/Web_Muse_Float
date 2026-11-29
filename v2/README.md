# Muse Float 2.0

Independent Android Gradle rewrite. Open this `v2/` directory in Android Studio (JDK 17, Android SDK 35). Package: `com.ian.musefloat`.

Features: Muse WebView, HTTPS URL sharing via Android Sharesheet, persistent FIFO share queue, copy-next action, strict microphone origin check, user-started overlay shortcut service.

Safety limits: this version does not auto-click Muse's send button. Muse DOM is not a stable public API; links are queued and copied to clipboard for manual paste/send. The overlay service is not a microphone/WebRTC keep-alive. Android 14+ background microphone restrictions mean background call continuity is not guaranteed. Only Muse origins can request microphone; unknown login-provider origins open externally and may require a future reviewed allowlist change.

Build with Android Studio or `gradle :app:assembleDebug`. Validate on real Android devices before daily use. Test WeChat sharing, rapid multi-share, malformed URLs, microphone denial, overlay start/stop, rotation, process death, Android 10-15 and OEM battery restrictions. No build or device test is claimed by this commit.