package com.ian.musefloat

import android.content.Context
import android.util.AttributeSet
import android.webkit.WebView

/** 普通 WebView，行为与 1.5.15 一致（1.5.19 回退通话恒报，查网络问题）。 */
class KeepAliveWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : WebView(context, attrs, defStyleAttr)
