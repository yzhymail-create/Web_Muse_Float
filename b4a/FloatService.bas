B4A=true
Group=Default Group
ModulesStructureVersion=1
Type=Service
Version=13.0
@EndOfDesignText@
#Region  Service Attributes
	#StartAtBoot: False
#End Region

'前台服务：保活 + 悬浮窗宿主。
'保活靠三件套：
'1. 前台服务（带常驻通知）：进程优先级提到前台级别，系统内存紧张时最后才杀它。
'   类型声明为 microphone（Manifest 里 SetServiceAttribute），因为通话一直在用麦克风。
'2. PARTIAL_WAKE_LOCK（PhoneWakeState.PartialLock）：屏幕关了 CPU 也不睡，网络不断。
'3. 悬浮窗本身是可见窗口：进程带可见窗口时，系统把它当“可见进程”，更不容易被回收。
'注意：华为 EMUI 还有自己的一套后台管控（应用启动管理），即使三件套齐了，
'也需要在系统设置里把本应用设为“手动管理”并允许自启动，详见 README 华为专项设置。
'
'悬浮窗里没有放第二个 WebView——通话在主界面那个 WebView 的 WebRTC 会话里，
'再开一个 WebView 是另一个会话，保不了第一个的活。保活靠前台服务 + 唤醒锁，
'悬浮窗只负责快捷操作和“让进程保持可见”。

Sub Process_Globals
	'前台通知 id（固定 1）
	Private Const NOTIF_ID As Int = 1
	'唤醒锁：屏幕关了 CPU 也不睡
	Private lock As PhoneWakeState
	'悬浮窗：WindowManager + 布局参数
	Private wm As JavaObject
	Private floatParams As JavaObject
	Private floatPanel As Panel
	Private btnMini As Label
	Private barPanel As Panel
	Private btnBack As Button
	Private btnCollapse As Button
	Private btnClose As Button
	Private lblBarStatus As Label
	Private floatVisible As Boolean = False
	Private expanded As Boolean = False
	'拖动用的临时变量
	Private touchDownX As Float
	Private touchDownY As Float
	Private dragging As Boolean = False
	'触摸动作常量（MotionEvent：按下 0、抬起 1、移动 2）
	Private Const ACTION_DOWN As Int = 0
	Private Const ACTION_UP As Int = 1
	Private Const ACTION_MOVE As Int = 2
End Sub

Sub Service_Create
	'自己管前台状态，不用 B4A 的自动前台
	Service.AutomaticForegroundMode = Service.AUTOMATIC_FOREGROUND_NEVER
	'上唤醒锁（PARTIAL_WAKE_LOCK：CPU 不睡，屏幕可以关）
	lock.PartialLock
End Sub

Sub Service_Start (StartingIntent As Intent)
	'进前台 + 挂悬浮窗
	Service.StartForeground(NOTIF_ID, CreateNotification)
	ShowFloatWindow
	Starter.FloatActive = True
End Sub

Sub Service_Destroy
	HideFloatWindow
	lock.ReleasePartialLock
	Starter.FloatActive = False
End Sub

'前台服务的常驻通知：点按回到主界面
Private Sub CreateNotification As Notification
	Dim n As Notification
	n.Initialize2(n.IMPORTANCE_LOW)
	n.Icon = "icon"
	n.OnGoingEvent = True
	n.SetInfo("Muse Float 运行中", "语音通话保活中，点按回到 Muse", Main)
	Return n
End Sub

'显示悬浮窗：把一个小面板挂到系统 WindowManager 上
Private Sub ShowFloatWindow
	If floatVisible Then Return
	'双保险：Main 里已检查过一次，这里再查一次
	If AppPermissions.CanDrawOverlays = False Then
		Log("没有悬浮窗权限，无法显示悬浮窗")
		Return
	End If
	'1. 拿到 WindowManager
	Dim ctxt As JavaObject
	ctxt.InitializeContext
	wm = ctxt.RunMethod("getSystemService", Array("window"))
	'2. 创建悬浮窗内容（纯代码建 UI）
	BuildFloatViews
	'3. 创建布局参数：TYPE_APPLICATION_OVERLAY + 不抢焦点 + 点外面穿透
	Dim lpClass As JavaObject
	lpClass.InitializeStatic("android.view.WindowManager$LayoutParams")
	Dim overlayType As Int = lpClass.GetField("TYPE_APPLICATION_OVERLAY")
	Dim flagNotFocusable As Int = lpClass.GetField("FLAG_NOT_FOCUSABLE")
	Dim flagNotTouchModal As Int = lpClass.GetField("FLAG_NOT_TOUCH_MODAL")
	Dim pxFormat As JavaObject
	pxFormat.InitializeStatic("android.graphics.PixelFormat")
	Dim translucent As Int = pxFormat.GetField("TRANSLUCENT")
	Dim size As Int = DipToCurrent(64)
	floatParams.InitializeNewInstance("android.view.WindowManager$LayoutParams", _
		Array(size, size, overlayType, Bit.Or(flagNotFocusable, flagNotTouchModal), translucent))
	'位置：屏幕右侧、约 1/3 高度处
	Dim metrics As JavaObject
	metrics.InitializeNewInstance("android.util.DisplayMetrics", Null)
	Dim display As JavaObject = wm.RunMethod("getDefaultDisplay", Null)
	display.RunMethod("getMetrics", Array(metrics))
	Dim screenW As Int = metrics.GetField("widthPixels")
	Dim screenH As Int = metrics.GetField("heightPixels")
	floatParams.SetField("gravity", Bit.Or(Gravity.TOP, Gravity.LEFT))
	floatParams.SetField("x", screenW - DipToCurrent(80))
	floatParams.SetField("y", screenH / 3)
	'4. 挂到 WindowManager 上
	wm.RunMethod("addView", Array(floatPanel, floatParams))
	floatVisible = True
End Sub

'撤掉悬浮窗
Private Sub HideFloatWindow
	If floatVisible = False Then Return
	Try
		wm.RunMethod("removeView", Array(floatPanel))
	Catch
		Log("移除悬浮窗失败（可能已被移除）：" & LastException.Message)
	End Try
	floatVisible = False
	expanded = False
End Sub

'创建悬浮窗里的全部控件（纯代码，不用 .bal）
Private Sub BuildFloatViews
	'根容器：透明，大小由 LayoutParams 定（收起时 64dip 见方，展开时 320x64dip）
	floatPanel.Initialize("floatPanel")
	floatPanel.Color = Colors.Transparent
	'--- 收起状态：小圆钮（显示 M）---
	'注意：btnMini 不设事件名（Initialize("")），这样它不拦截触摸，
	'点按和拖动都由 floatPanel_Touch 统一处理。
	btnMini.Initialize("")
	btnMini.Text = "M"
	btnMini.TextSize = 24
	btnMini.Typeface = Typeface.DEFAULT_BOLD
	btnMini.Gravity = Gravity.CENTER
	btnMini.TextColor = Colors.White
	Dim circle As ColorDrawable
	circle.Initialize(Colors.ARGB(204, 30, 136, 229), 32dip)
	btnMini.Background = circle
	floatPanel.AddView(btnMini, 0, 0, 64dip, 64dip)
	'--- 展开状态：控制条（默认隐藏）---
	barPanel.Initialize("")
	Dim barBg As ColorDrawable
	barBg.Initialize(Colors.ARGB(221, 34, 34, 34), 16dip)
	barPanel.Background = barBg
	barPanel.Visible = False
	floatPanel.AddView(barPanel, 0, 0, 320dip, 64dip)
	'状态文字
	lblBarStatus.Initialize("")
	lblBarStatus.Text = "Muse 通话中"
	lblBarStatus.TextSize = 14
	lblBarStatus.TextColor = Colors.White
	lblBarStatus.Gravity = Gravity.CENTER
	barPanel.AddView(lblBarStatus, 8dip, 0, 96dip, 64dip)
	'回到 Muse
	btnBack.Initialize("btnBack")
	btnBack.Text = "回到 Muse"
	barPanel.AddView(btnBack, 108dip, 12dip, 84dip, 40dip)
	'收起
	btnCollapse.Initialize("btnCollapse")
	btnCollapse.Text = "收起"
	barPanel.AddView(btnCollapse, 196dip, 12dip, 56dip, 40dip)
	'关闭
	btnClose.Initialize("btnClose")
	btnClose.Text = "关闭"
	barPanel.AddView(btnClose, 256dip, 12dip, 56dip, 40dip)
End Sub

'展开控制条
Private Sub ExpandFloat
	If floatVisible = False Or expanded Then Return
	expanded = True
	btnMini.Visible = False
	barPanel.Visible = True
	floatParams.SetField("width", DipToCurrent(320))
	floatParams.SetField("height", DipToCurrent(64))
	wm.RunMethod("updateViewLayout", Array(floatPanel, floatParams))
End Sub

'收起成小圆钮
Private Sub CollapseFloat
	If floatVisible = False Or expanded = False Then Return
	expanded = False
	btnMini.Visible = True
	barPanel.Visible = False
	floatParams.SetField("width", DipToCurrent(64))
	floatParams.SetField("height", DipToCurrent(64))
	wm.RunMethod("updateViewLayout", Array(floatPanel, floatParams))
End Sub

'悬浮窗拖动 + 点按（点按 = 没拖动的一次按下抬起）。
'拖动用的是 B4A 经典写法：每次移动按（当前位置 - 按下位置）累加，
'视图跟着手指走，带一点延迟是正常的。需真机验证手感。
Private Sub floatPanel_Touch (Action As Int, X As Float, Y As Float)
	Select Action
		Case ACTION_DOWN
			touchDownX = X
			touchDownY = Y
			dragging = False
		Case ACTION_MOVE
			Dim dx As Int = X - touchDownX
			Dim dy As Int = Y - touchDownY
			If dragging = False And (Abs(dx) > 5dip Or Abs(dy) > 5dip) Then dragging = True
			If dragging Then
				Dim curX As Int = floatParams.GetField("x")
				Dim curY As Int = floatParams.GetField("y")
				floatParams.SetField("x", curX + dx)
				floatParams.SetField("y", curY + dy)
				wm.RunMethod("updateViewLayout", Array(floatPanel, floatParams))
			End If
		Case ACTION_UP
			If dragging = False And expanded = False Then
				'收起状态下点一下 = 展开
				ExpandFloat
			End If
	End Select
End Sub

'回到全屏主界面
Private Sub btnBack_Click
	'有悬浮窗权限的应用，允许从后台启动 Activity（系统白名单之一），
	'所以这里从服务里启动 Activity 不会被 Android 10+ 的后台启动限制拦住。
	StartActivity(Main)
End Sub

'收起
Private Sub btnCollapse_Click
	CollapseFloat
End Sub

'关闭：撤悬浮窗、停前台、停服务（Service_Destroy 里收尾）
Private Sub btnClose_Click
	StopService(Me)
End Sub
