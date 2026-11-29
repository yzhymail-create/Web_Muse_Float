B4A=true
Group=Default Group
ModulesStructureVersion=1
Type=StaticCode
Version=13.0
@EndOfDesignText@
'权限辅助模块：悬浮窗权限、电池优化（Main 和 FloatService 都用它）。
'悬浮窗权限和电池优化都是“特殊权限”，不能用 RuntimePermissions 弹框申请，
'只能跳系统设置页让用户手动开。

Sub Process_Globals
End Sub

'有没有悬浮窗权限（Settings.canDrawOverlays，b4x 论坛验证过的写法）
Public Sub CanDrawOverlays As Boolean
	Dim p As Phone
	If p.SdkVersion < 23 Then Return True
	Dim settings As JavaObject
	settings.InitializeStatic("android.provider.Settings")
	Dim ctxt As JavaObject
	ctxt.InitializeContext
	Return settings.RunMethod("canDrawOverlays", Array(ctxt))
End Sub

'跳到系统设置页，让用户手动开悬浮窗权限。
'用户开好后按返回回到 App，Main 的 Activity_Resume 会重新检查状态。
Public Sub OpenOverlaySettings
	Dim i As Intent
	i.Initialize("android.settings.action.MANAGE_OVERLAY_PERMISSION", "package:" & Application.PackageName)
	StartActivity(i)
End Sub

'有没有被忽略电池优化（PowerManager.isIgnoringBatteryOptimizations）
Public Sub IsIgnoringBatteryOptimizations As Boolean
	Dim p As Phone
	If p.SdkVersion < 23 Then Return True
	Dim ctxt As JavaObject
	ctxt.InitializeContext
	Dim pm As JavaObject = ctxt.RunMethod("getSystemService", Array("power"))
	Return pm.RunMethod("isIgnoringBatteryOptimizations", Array(Application.PackageName))
End Sub

'申请忽略电池优化（弹系统对话框让用户确认）。
'注意：有些华为机型不支持这个跳转（点了没反应），那就按 README 华为专项设置手动开。
Public Sub RequestIgnoreBatteryOptimizations
	Dim i As Intent
	i.Initialize("android.settings.action.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", "package:" & Application.PackageName)
	StartActivity(i)
End Sub
