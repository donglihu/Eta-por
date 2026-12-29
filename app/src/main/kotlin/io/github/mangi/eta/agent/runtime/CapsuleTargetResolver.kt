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
 * 后来改成只认虚拟屏自己记录的 activeRunId，又踩了另一个坑：灵屏
 * （VirtualScreenSession）已经下线，当前工具路径走上游后台画布
 * （VirtualDisplayController），再没有任何活代码给 activeRunId 赋值
 * （prepareForRun 的唯一调用方 VirtualScreenUiTools 已无人实例化，
 * 手动建屏传的 runId 也是 null）。于是 activeRunId 恒为 null，
 * 胶囊的停止/暂停/插话全部解析不到目标、静默无操作——用户看到的就是
 * 「点停止没反应」，且没有任何反馈。
 *
 * 现在的判据按可信度从高到低，任何一档拿不准就返回 null，绝不猜：
 * 1. 虚拟屏绑定的 run（灵屏若恢复接线，仍是最强判据）；
 * 2. GUI 操作权持有者：画布只有一个，谁持有操作权，胶囊就控制谁。
 *    持有者不在运行时 sessions 里（Eta MCP 外部会话）时直接返回 null：
 *    画布归外部会话，拿本进程的某个 run 顶替只会停错任务；
 * 3. 唯一一个还活着的已绑定 run：只有一个候选时不存在串台问题，
 *    这也是当前单任务画布场景的常态。多个候选并存时返回 null，
 *    等运行时把「胶囊正在展示的 run」显式传进来（见四参重载的
 *    boundRunIds，运行时可传 sessions 的活 run 集合）。
 */
internal object CapsuleTargetResolver {

    /**
     * 运行时现有调用形态：候选从进程内注册表取
     * （GUI 操作权持有者 + RunControl 里绑了会话的 run）。
     *
     * @param virtualScreenRunId 虚拟屏当前绑定的 run；null 表示虚拟屏没有在跑任务。
     * @param isLive 该 run 在运行时服务里是否还活着（未终结）。
     * @return 可以安全投递的目标 runId；null 表示没有明确目标。
     */
    fun resolve(virtualScreenRunId: String?, isLive: (String) -> Boolean): String? =
        resolve(
            virtualScreenRunId = virtualScreenRunId,
            guiOwnerRunId = GuiControlCoordinator.shared.state.value.ownerRunId,
            boundRunIds = RunControl.state.value.conversationOfRun.keys,
            isLive = isLive,
        )

    /**
     * 纯函数形态：候选全部由调用方给出，便于单测，也便于运行时日后
     * 把 boundRunIds 换成 sessions 里全部活 run（覆盖未绑会话的 run）。
     */
    fun resolve(
        virtualScreenRunId: String?,
        guiOwnerRunId: String?,
        boundRunIds: Collection<String>,
        isLive: (String) -> Boolean,
    ): String? {
        // 虚拟屏状态可能比 sessions 晚一拍回收：run 已经终结时不再当作目标，
        // 否则暂停/插入会打到一个已经结束的运行上（静默无效或投错）。
        virtualScreenRunId?.takeIf { it.isNotBlank() }?.takeIf(isLive)?.let { return it }

        val guiOwner = guiOwnerRunId?.takeIf { it.isNotBlank() }
        if (guiOwner != null) {
            // 画布归操作权持有者；持有者不是运行时会话（MCP 外部会话）时
            // 本进程没有能取消它的入口，宁可无目标，也不能回落到别的 run。
            return guiOwner.takeIf(isLive)
        }

        // 只有一个活候选才选：多候选时选任何一个都可能串台。
        return boundRunIds
            .filter { it.isNotBlank() }
            .distinct()
            .filter(isLive)
            .singleOrNull()
    }
}
