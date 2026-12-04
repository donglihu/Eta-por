package io.github.mangi.eta.agent.runtime

/**
 * 胶囊目标解析：决定「胶囊上的输入/暂停/停止」作用于哪一次 run。
 *
 * 抽成纯函数是为了能被单测直接钉住——这段逻辑曾经写错一次，且错误只在
 * 多会话并发时才显形，靠手测很难复现：
 *
 * 早前的实现是「按 sessions 插入顺序取第一个活跃 run」。用户在 A 会话的虚拟屏栈
 * 里输入时，如果另一个更早启动的 run 还活着，那句输入就被投给了它，
 * 界面表现为「A 会话的输入出现在别的会话里」。
 *
 * 正确判据只有一个：**虚拟屏自己记录的 activeRunId**。胶囊是虚拟屏的控制条，
 * 它没有任何理由去操作别的会话的 run。拿不到就不给目标——调用方会走各自的
 * 「无目标」分支（不投递 / 不操作），宁可什么都不做，也不猜。
 */
internal object CapsuleTargetResolver {

    /**
     * @param virtualScreenRunId 虚拟屏当前绑定的 run；null 表示虚拟屏没有在跑任务。
     * @param isLive 该 run 在运行时服务里是否还活着（未终结）。
     * @return 可以安全投递的目标 runId；null 表示没有明确目标。
     */
    fun resolve(virtualScreenRunId: String?, isLive: (String) -> Boolean): String? {
        val runId = virtualScreenRunId?.takeIf { it.isNotBlank() } ?: return null
        // 虚拟屏状态可能比 sessions 晚一拍回收：run 已经终结时不再当作目标，
        // 否则暂停/插入会打到一个已经结束的运行上（静默无效或投错）。
        return runId.takeIf(isLive)
    }
}
