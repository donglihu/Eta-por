package io.github.mangi.eta.agent.runtime

/**
 * 系统 Live Update（灵动岛 / 流体云胶囊）与 Eta 自绘悬浮胶囊的分流策略。
 *
 * 语义（用户 2026-12-04 明确）：
 * - **只有普通消息**（无后台虚拟屏在跑）→ 只显示灵动岛，不建自绘胶囊；
 * - **只有虚拟屏消息**（画布激活、胶囊里带微缩镜）→ 只显示自绘胶囊，不提灵动岛；
 * - **两类消息同时存在**（并发：一路在虚拟屏、一路普通）→ 前台与后台都只显示胶囊，
 *   灵动岛不提升，避免顶部同时挂两条。
 *
 * 早前这里是一个 `ENABLED=false` 常量，把四处提升点一刀切关掉，
 * 结果是「灵动岛被砍掉、只剩自绘胶囊」——那是对双胶囊问题的过度修正。
 * 现在改回「按消息类型判定」，并把判定收敛在这一个对象里，四处调用点只问它。
 */
internal object SystemLiveUpdatePolicy {

    /** 本次运行是否有后台虚拟屏在承载画面（胶囊里的微缩镜就是它）。 */
    fun hasVirtualDisplayMessage(virtualDisplayActive: Boolean): Boolean = virtualDisplayActive

    /**
     * 是否有「普通消息」需要顶到灵动岛：没有虚拟屏在跑，且确实有运行中的会话。
     *
     * 普通消息指纯对话 / 终端 / 检索这类不占画布的运行；有虚拟屏时它的进度
     * 已经由胶囊的微缩镜表达，再提升一条系统胶囊就是两条并挂。
     */
    fun hasPlainMessage(virtualDisplayActive: Boolean, activeRunCount: Int): Boolean =
        !virtualDisplayActive && activeRunCount > 0

    /**
     * 是否允许提升为系统 Live Update。
     *
     * - 只有普通消息 → true（灵动岛承担后台状态）；
     * - 只有虚拟屏消息 → false（自绘胶囊承担）；
     * - 两类并存 → false（用户要求前后台都只显示胶囊）。
     *
     * 这正好是 `hasPlainMessage` 的语义，但保留独立函数名，让调用点读起来是「要不要提升」，
     * 而不是「是不是普通消息」。
     */
    fun allowsPromotion(virtualDisplayActive: Boolean, activeRunCount: Int): Boolean =
        hasPlainMessage(virtualDisplayActive, activeRunCount)

    /**
     * 是否要建 Eta 自绘悬浮胶囊。
     *
     * 虚拟屏消息必须由胶囊承载（微缩镜、画廊、接管入口都在里面）；
     * 只有普通消息时交给灵动岛，胶囊不建，避免两条并存。
     */
    fun wantsSelfDrawnCapsule(virtualDisplayActive: Boolean, activeRunCount: Int): Boolean =
        virtualDisplayActive || activeRunCount > 0

    /**
     * 兼容旧调用点的常量视图：**不再**是「全局开关」。
     *
     * 早前它是 `false` 并被四处 `&&` 短路，等价于「永远不提升」。
     * 现在它只表示「这个构建允许系统胶囊参与分流」；真正要不要提升由
     * [allowsPromotion] 按消息类型判定。保留常量是为了不改测试与既有调用的读法。
     */
    const val ENABLED: Boolean = true
}
