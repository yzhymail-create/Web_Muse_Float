package com.ian.musefloat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * 前台服务：保活 + 悬浮窗宿主。
 *
 * 这是手动编译版（manual-build），与 Gradle 版功能完全一致，
 * 唯一区别是通知用系统自带的 android.app.Notification.Builder，
 * 不用 androidx 的 NotificationCompat（minSdk 26，系统 Builder 已支持通知渠道）。
 *
 * 保活靠三件套：
 * 1. 前台服务（带常驻通知）：进程优先级提到前台级别，系统内存紧张时最后才杀它。
 *    类型声明为 microphone（Manifest 里也有），因为通话一直在用麦克风。
 * 2. PARTIAL_WAKE_LOCK：屏幕关了 CPU 也不睡，网络不断。
 * 3. 悬浮窗本身是可见窗口：进程带可见窗口时，系统把它当“可见进程”，
 *    比纯后台进程更不容易被回收。
 *
 * 注意：华为 EMUI 还有自己的一套后台管控（应用启动管理），
 * 即使这三件套齐了，也需要在系统设置里把本应用设为“手动管理”并允许自启动，
 * 详见 README 华为专项设置。
 */
class FloatService : Service() {

    companion object {
        const val CHANNEL_ID = "muse_float_keepalive"
        const val NOTIF_ID = 1

        /** MainActivity 前后台切换时调悬浮窗显隐：进前台藏球、出前台现球。只管窗，不管服务。 */
        const val ACTION_SET_FLOAT_VISIBLE = "com.ian.musefloat.SET_FLOAT_VISIBLE"
        const val EXTRA_FLOAT_VISIBLE = "float_visible"


        /** 供 MainActivity 刷新按钮文字用（只反映本进程内的状态） */
        @Volatile
        var isRunning = false
            private set

        /**
         * 保活服务启动被系统拒绝过（Android 14+ 后台重建麦克风类型服务被拦）。
         * MainActivity 状态栏读它提示用户重新点“开悬浮窗”；服务成功启动时清掉。
         */
        @Volatile
        var startFailed = false
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var floatWindow: FloatWindowManager
    // 悬浮球显隐接收器（2026-12-07）：MainActivity 前后台切换时发广播调显隐。
    private val floatVisibilityReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_SET_FLOAT_VISIBLE) return
            if (!::floatWindow.isInitialized) return
            if (intent.getBooleanExtra(EXTRA_FLOAT_VISIBLE, true)) floatWindow.show()
            else floatWindow.hide()
        }
    }


    override fun onCreate() {
        super.onCreate()
        isRunning = true

        // 1. 唤醒锁：屏幕关了 CPU 也继续跑。设 10 小时到期自动放，防万一漏放耗电。
        // 标签用系统白名单名 "LocationManagerService"：华为/荣耀 HwPFWService 会杀
        // 持锁超 60 分钟且标签不在白名单的进程（2026-11-30 同类实现调研查实）。
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LocationManagerService").apply {
            acquire(10 * 60 * 60 * 1000L)
        }

        // 2. 前台通知（Android 8+ 必须先建通知渠道）
        createNotificationChannel()
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // API 29+ 可以在启动时直接传类型；类型必须是 Manifest 里声明过的子集
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
            startFailed = false
        } catch (e: Exception) {
            // Android 14+：App 在后台被杀后，系统重建麦克风类型前台服务可能被拒
            // （后台不许新起需要麦克风的前台服务）。不崩：记下失败，
            // 发一条普通通知提醒用户重新打开 App，然后停掉自己；
            // 用户回到前台点“开悬浮窗”时再启动就能成功。
            startFailed = true
            isRunning = false
            notifyStartFailed()
            stopSelf()
            return
        }

        // 3. 挂悬浮窗。没挂上（权限被撤等）走已有的 startFailed 提示路径，不要崩（冷读审查 🟡4）
        floatWindow = FloatWindowManager(this)
        if (!floatWindow.show()) {
            startFailed = true
            isRunning = false
            notifyStartFailed()
            stopSelf()
            return
        }

        // 4. 悬浮球显隐接收器（2026-12-07）：MainActivity 前后台切换时发广播调显隐。
        //    用广播不用 startService——服务停了 startService 会把它拉起来，广播没人收就丢掉。
        registerFloatVisibilityReceiver()
    }

    // 注册悬浮球显隐接收器。API 33+ 必须声明不导出；低版本没这个重载，走两参版
    //（发送方限定了本包名，别的 App 发不进来）。
    @Suppress("UnspecifiedRegisterReceiverFlag")
    private fun registerFloatVisibilityReceiver() {
        val filter = IntentFilter(ACTION_SET_FLOAT_VISIBLE)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(floatVisibilityReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(floatVisibilityReceiver, filter)
            }
        } catch (e: Exception) {
            android.util.Log.w("MuseFloat", "register float visibility receiver failed", e)
        }
    }


    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 开机恢复（§5.8，冷读 🟡3）：悬浮窗已挂上后试拉页面（有可见悬浮窗时
        // 部分机型 BAL 豁免）；再发一条可点通知兜底——点按拉起是豁免路径，
        // 页面被拦时用户点一下即恢复监听
        if (intent?.getBooleanExtra("boot_restore", false) == true) {
            restorePageAfterBoot()
        }
        // 被系统杀掉后尽量拉起来（START_STICKY：系统会在资源允许时重建服务）
        return START_STICKY
    }

    private fun restorePageAfterBoot() {
        try {
            val act = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(act)
        } catch (e: Exception) {
            android.util.Log.w("MuseFloat", "boot restore activity failed", e)
        }
        try {
            val pi = PendingIntent.getActivity(
                this, 0,
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Muse Float 已恢复保活")
                .setContentText("点按打开，恢复监控监听")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            getSystemService(NotificationManager::class.java).notify(2, n)
        } catch (e: Exception) {
            android.util.Log.w("MuseFloat", "boot restore notify failed", e)
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(floatVisibilityReceiver)
        } catch (_: Exception) {
            // 没注册过（如 onCreate 在注册前就失败返回），忽略
        }
        if (::floatWindow.isInitialized) floatWindow.hide()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        isRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** 保活服务启动被系统拒绝时，发一条普通通知提醒用户重新打开 App。 */
    private fun notifyStartFailed() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        val pending = PendingIntent.getActivity(
            this, 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Muse Float 保活已停止")
            .setContentText("系统拦下了后台重启，点按打开 App 再开悬浮窗")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID + 1, notification)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Muse Float 通话保活", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "保持 Muse 语音通话在切 App 后不断线" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // 注：minSdk 26，通知优先级由通知渠道的 IMPORTANCE_LOW 决定，
        // 不用再调已废弃的 setPriority。
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Muse Float 运行中")
            .setContentText("语音通话保活中，点按回到 Muse")
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }
}
