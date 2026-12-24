package com.lagradost.cloudstream3.utils

import android.content.Context

actual open class UiText actual constructor() {
    open fun asString(context: Context): String = ""

    open class DynamicString(val value: String) : UiText() {
        override fun asString(context: Context): String = value
    }
}
