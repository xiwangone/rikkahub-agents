package me.rerere.rikkahub.ui.pages.setting

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// 新建详情页保存后回列表时，让列表滚到新项：详情页与列表页是两个导航目的地，
// 列表页的 pendingScrollId 够不到，跨页用这个进程内 holder 传一次，用完即清。
internal object NewProviderScrollRequest {
    private val _providerId = MutableStateFlow<String?>(null)
    val providerId: StateFlow<String?> = _providerId

    fun request(providerId: String) {
        _providerId.value = providerId
    }

    fun consume() {
        _providerId.value = null
    }
}
