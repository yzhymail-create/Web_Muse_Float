B4A=true
Group=Default Group
ModulesStructureVersion=1
Type=Service
Version=13.0
@EndOfDesignText@
#Region  Service Attributes
	#StartAtBoot: False
#End Region

'Starter 服务：B4A 应用的入口服务，应用启动时系统会自动启动它。
'这里只放跨模块共享的状态，不做保活（保活靠 FloatService 前台服务）。

Sub Process_Globals
	'跨模块共享的状态（所有模块都能用 Starter.xxx 访问）
	'悬浮窗当前是否在跑（FloatService 在启动/销毁时更新它）
	Public FloatActive As Boolean = False
End Sub

Sub Service_Create
	'程序入口之一：应用启动时系统会自动启动 Starter 服务。
	'这里只放初始化代码，不做耗时操作。
End Sub

Sub Service_Start (StartingIntent As Intent)
	'Starter 服务在某些情况下会以自动前台状态启动，这里把它降回普通状态。
	Service.StopAutomaticForeground
End Sub

Sub Service_TaskRemoved
	'用户从最近任务列表划掉应用时触发。
	'注意：这里不做任何事——保活靠 FloatService 前台服务，不是 Starter。
End Sub

'Return true to allow the OS default exceptions handler to handle the uncaught exception.
Sub Application_Error (Error As Exception, StackTrace As String) As Boolean
	Return True
End Sub

Sub Service_Destroy

End Sub
