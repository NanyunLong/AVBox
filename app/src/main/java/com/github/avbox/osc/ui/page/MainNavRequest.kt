package com.github.avbox.osc.ui.page

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** 外部（通知栏等）请求 MainScreen 跳转到某个页签。 */
object MainNavRequest {

    const val TARGET_OFFLINE = "offline"
    const val TARGET_RECORDS = "records"
    const val TARGET_HOME = "home"

    private val _requests = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val requests: SharedFlow<String> = _requests

    fun navigate(target: String) {
        _requests.tryEmit(target)
    }
}
