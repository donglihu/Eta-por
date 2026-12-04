package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.data.datastore.SettingsDataStore
import kotlinx.coroutines.runBlocking

/**
 * 「运行通知大图标」开关的进程内快照（与上游 mariusarva/Eta 同名同义）。
 *
 * 为什么这个开关决定灵动岛小窗有没有按钮：系统 Live Update 卡片只有拿到
 * `setLargeIcon` 才会走「大图标 + 标题 + 正文 + action 行」这套模板；
 * 没有大图标时卡片退化成紧凑单行，ROM 直接不渲染 action 行——
 * 用户看到的就是「点开灵动岛只有文字、没有暂停/插入/停止」。
 *
 * 通知在状态变化时重建，不能每次都读 DataStore；这里缓存一份，设置页切换时同步写入。
 */
internal object ExecutionNotificationPolicy {

    @Volatile
    private var largeIconEnabled = true

    @Volatile
    private var loaded = false

    fun isLargeIconEnabled(): Boolean {
        if (!loaded) refresh()
        return largeIconEnabled
    }

    fun refresh(): Boolean {
        largeIconEnabled = runCatching {
            runBlocking { SettingsDataStore.executionNotificationLargeIcon() }
        }.getOrDefault(true)
        loaded = true
        return largeIconEnabled
    }

    fun set(value: Boolean) {
        largeIconEnabled = value
        loaded = true
    }
}
