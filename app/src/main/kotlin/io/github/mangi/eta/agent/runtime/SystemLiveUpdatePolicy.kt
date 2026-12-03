package io.github.mangi.eta.agent.runtime

/**
 * 是否允许把运行通知提升为系统 Live Update（灵动岛 / 流体云胶囊）。
 *
 * 关掉的理由与上游 6a695d4a 同一结论：系统胶囊的位置由 ROM 决定、应用无法移动，
 * 而 Eta 自己的悬浮胶囊（[AgentRuntimeService] 里的 AgentOverlayCapsule）展示的是同一句话，
 * 于是「虚拟屏开启后切到后台」会同时出现两条胶囊：黑色系统胶囊 + 白色 Eta 胶囊。
 *
 * 关掉提升后，通知退回普通常驻卡片：不进灵动岛、不占顶部视觉位，
 * 展开态仍保留 暂停/插入/停止 三个动作（见 [AgentExecutionService] 与 [RunProgressNotifier]）。
 */
internal object SystemLiveUpdatePolicy {
    /** 单一真源：改这一处即可整体切换（测试断言也读它）。 */
    const val ENABLED: Boolean = false
}
