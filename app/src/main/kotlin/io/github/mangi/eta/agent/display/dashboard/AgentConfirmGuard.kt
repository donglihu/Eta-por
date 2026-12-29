package io.github.mangi.eta.agent.display.dashboard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.AgentRuntimeClient
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.EtaTrace
import io.github.mangi.eta.core.safeLogType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * 一次待用户裁决的拦截：会话内审批卡与通知共用同一份，避免两个入口口径分裂。
 *
 * [token] 是唯一凭据：批准/拒绝必须带它回来，过期或不匹配一律作废，
 * 防止用户点开旧通知时误批了后面那一单。
 */
internal data class PendingApproval(
    val token: String,
    /** 来源：拦截产生（guard）还是模型主动提问（ask）。决定用户选完怎么继续。 */
    val source: String = SOURCE_GUARD,
    val risk: ConfirmRisk,
    val title: String,
    val fields: List<ConfirmField>,
    /** 静默档：只在聊天页留卡，不发通知、不振动、不抢焦点。 */
    val quiet: Boolean,
    /** 主体签名：同一主体在宽限期内不再重复询问。 */
    val subject: String = "",
    /** 同一主体被重复拦截的次数（>1 时卡上提示，不再重复通知）。 */
    val repeatCount: Int = 1,
    /** 卡片正文：说明「这一步要做什么、为什么问你」。 */
    val body: String = "",
    /** 可选项，至少两个。空表示用默认的批准/拒绝。 */
    val options: List<PromptOption> = emptyList(),
    /** 是否允许多选（当前 UI 只做单选，字段先留着给多选批次）。 */
    val allowMultiple: Boolean = false,
    /** 归属会话：新开会话不再继承上一会话的卡。 */
    val conversationKey: String = "",
    /** 被拦下的工具名与原始参数（JSON 文本）：批准后原样回灌，避免模型改参数导致再次拦截。 */
    val toolName: String = "",
    val toolArgs: String = "",
    /**
     * 发起这次拦截 / 提问的运行 id：用户裁决后优先 steer 回灌这个 run，
     * run 已结束时才退回「作为新消息发出」。
     */
    val runId: String = "",
    val createdAt: Long = System.currentTimeMillis(),
) {
    val riskLabel: String
        get() = when (risk) {
            ConfirmRisk.MONEY -> "资金"
            ConfirmRisk.PRIVACY -> "个人信息"
            ConfirmRisk.IRREVERSIBLE -> "不可撤销"
        }

    /** 资金类不提供「以后不问」：钱每次都该人批。 */
    val canRemember: Boolean get() = risk != ConfirmRisk.MONEY

    fun expired(now: Long = System.currentTimeMillis()): Boolean = now - createdAt > LIFETIME_MS

    companion object {
        /**
         * 卡片寿命：必须与工具线程的等待窗口同一个值。
         *
         * 早先硬编码 10 分钟，而 [AgentConfirmGuard] 的等待窗口是 30 分钟，中间 20 分钟是
         * 「卡已经算过期、线程还在等」的死区：卡被 UI 的 `!it.expired()` 过滤掉看不见，
         * 用户从通知进来点它又被 [AgentConfirmGuard.takeIfCurrent] 判过期直接丢弃，
         * 于是「回复完毫无反应、只能手动停止」（2026-12-14 实测两例）。
         * 现在两边共用一个常量：看得见的卡一定还在等，还在等的一定看得见。
         */
        const val LIFETIME_MS = AgentConfirmGuard.VERDICT_WAIT_MS

        const val SOURCE_GUARD = "guard"
        const val SOURCE_ASK = "ask"
    }
}

/**
 * 决策拦截器的执行侧：把 [ConfirmRiskDetector] 的判定结果变成「拦下来 + 等用户裁决」。
 *
 * 判定本身是纯函数，这里只负责四件事：
 * 1. 记住最近一次的屏上文本，供判定当上下文；
 * 2. 命中时生成 [PendingApproval]，交给聊天页内联卡与（按风险档位的）通知；
 * 3. 给调用方一个可直接返回给模型的 `NEED_CONFIRM` 结果，**不执行这次注入**；
 * 4. 用户裁决后，把结论通过 steering 通道回灌给运行中的 AI。
 *
 * 为什么批准不「重放旧坐标」：拦截到批准之间可能过了几十秒，快照早过期，
 * 盲目注入正是最危险的来源。正确语义是「给 AI 一个可以继续的许可」，
 * 由它自己重新观察再走一步——Muse / Grok Bot 也是这个模型。
 *
 * 取舍：宁可多拦一次，也不放行一次扣款。误拦的代价是模型多问一句，
 * 漏拦的代价是钱已经花出去。
 */

/**
 * 用户裁决结果：回复文案 + 是否拒绝/手动接管。
 *
 * rejected=true 时工具侧必须以失败语义（ok=false USER_REJECTED）收尾，
 * 避免模型拿到「成功」继续尝试同一操作从而反复挂卡（2026-11-25 修复）。
 */
data class VerdictOutcome(
    val reply: String?,
    val rejected: Boolean = false,
)

internal object AgentConfirmGuard {

    private const val CHANNEL = "eta_confirm_required"
    /** 静默渠道：IMPORTANCE_LOW，不响不振动不抬头，只在通知栏里等着被翻到。 */
    private const val CHANNEL_QUIET = "eta_confirm_quiet"
    private const val NOTIFICATION_ID = 8891

    /** 批准后同一主体在宽限期内直接放行：同一个按钮不该被连着问三遍。 */
    private const val MAX_TOOL_ARGS = 1200
    private const val GRANT_WINDOW_MS = 30 * 60 * 1000L

    /** 用户显式选择「24 小时内不再问」时的宽限期。同样只在内存里，重启即失效。 */
    private const val GRANT_LONG_MS = 24 * 60 * 60 * 1000L

    /** 强打扰预算：一小时内最多几条审批通知，超出降级为静默卡（卡仍在会话里）。 */
    private const val MAX_NOTIFY_PER_HOUR = 2

    /** subject -> 放行截止时间。纯内存，进程重启即失效，不需要撤销入口。 */
    private val grants = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** [0]=窗口起点，[1]=窗口内已发通知数。 */
    private val notifyWindow = LongArray(2)

    /**
     * 每个会话各挂一张卡，互不覆盖。
     *
     * 早先是全局单个 pending：A 会话有卡在等时，B 会话连提问都调不动
     * （`ask` 直接返回 PROMPT_PENDING），等于一张卡锁死全部对话。
     */
    private val mutablePendings = MutableStateFlow<List<PendingApproval>>(emptyList())

    /**
     * 裁决等待表：token -> 用户选完后的回灌文本（或空 = 会话被丢弃 / 超时）。
     *
     * reverse 3.4.4 里是 `Luf` 的 LinkedHashMap + Condition.signalAll/await 轮询：
     * 工具线程注册 pending 后阻塞等待，UI 通知/卡片点选时写结果唤醒，原 run 继续。
     * 这里用 CountDownLatch 实现同样的「工具线程阻塞等裁决」语义，兼容现有 UI 回调。
     */
    private val verdictResults = java.util.concurrent.ConcurrentHashMap<String, VerdictSlot>()

    private class VerdictSlot {
        val latch = java.util.concurrent.CountDownLatch(1)
        @Volatile
        var reply: String? = null
        /** 用户拒绝/手动接管：true 时工具侧应以失败语义收尾，避免模型拿到成功继续重试。 */
        @Volatile
        var rejected = false
        var consumed = false
    }

    /** 全部待答卡。 */
    val pendings: StateFlow<List<PendingApproval>> = mutablePendings.asStateFlow()

    /**
     * 待答卡的读改写必须原子。
     *
     * 早先是「读 value → 算新值 → 整体赋值」，两个会话并发拦截时会互相覆盖，
     * 内存和盘上一起丢卡（2026-11-08 审核发现）。这里统一走锁 + 单点落盘。
     */
    private val pendingLock = Any()

    private fun mutatePendings(block: (List<PendingApproval>) -> List<PendingApproval>): List<PendingApproval> =
        synchronized(pendingLock) {
            val next = block(mutablePendings.value)
            mutablePendings.value = next
            PendingPromptStore.save(next)
            next
        }

    /** 指定会话的待答卡（同一会话最多一张）。 */
    fun pendingFor(conversationKey: String): PendingApproval? =
        mutablePendings.value.firstOrNull {
            !it.expired() && (it.conversationKey.isBlank() || it.conversationKey == conversationKey)
        }

    /** 别的会话还挂着的卡：用来在当前会话里提示「那边有一条在等你」。 */
    fun pendingElsewhere(conversationKey: String): List<PendingApproval> =
        mutablePendings.value.filter {
            !it.expired() && it.conversationKey.isNotBlank() && it.conversationKey != conversationKey
        }

    private var tokenSeed = 0L

    /** 当前会话 key：由 UI 层在切换会话时写入，用来做卡片的会话归属。 */
    @Volatile
    private var currentConversation: String = ""

    /**
     * 启动时恢复未答的卡。
     *
     * 之前 pending 只在内存里，进程被 LMK 杀掉后卡片直接消失，用户回来什么也看不到。
     * 重启后把落盘那条读回来，过期（>10 分钟）的直接丢掉。
     */
    fun init(context: Context) {
        PendingPromptStore.init(context)
        val restored = PendingPromptStore.load().filter { !it.expired() }
        if (restored.isEmpty()) {
            PendingPromptStore.clear()
            return
        }
        if (mutablePendings.value.isEmpty()) mutablePendings.value = restored
    }

    /** UI 切会话时调用：只记录「现在看的是哪个」，卡的取舍交给 [pendingFor]/[pendingElsewhere]。 */
    fun bindConversation(conversationKey: String) {
        currentConversation = conversationKey
    }

    /**
     * 由 runId 反查它属于哪个会话。
     *
     * 卡片的归属必须是「发起这次调用/提问的会话」，不是「UI 现在正在看的会话」。
     * 之前用 currentConversation 当归属，A 会话弹卡时如果你正看着 B，
     * 卡就被打上 B 的标签、显示在 B、选完也发去 B（实测踩到）。
     */
    private fun conversationOfRun(runId: String): String {
        if (runId.isBlank()) return ""
        return runCatching {
            io.github.mangi.eta.agent.runtime.RunControl.state.value.conversationOfRun[runId].orEmpty()
        }.getOrDefault("")
    }

    /** 用户此刻正在看的会话（由 UI 的 bindConversation 写入）。 */
    val viewedConversation: String get() = currentConversation

    /** 卡片是否该在当前会话显示。 */
    fun visibleIn(conversationKey: String): Boolean = pendingFor(conversationKey) != null

    /** 屏上一个可点区域：文本 + 中心坐标。 */
    data class Spot(val label: String, val x: Int, val y: Int)

    /** 最近一次观测到的可点区域。只在内存里，不出进程。 */
    @Volatile
    private var spots: List<Spot> = emptyList()

    /** 最近一次观测到的全部可见文本。 */
    @Volatile
    private var texts: List<String> = emptyList()

    /** 这些动作会真的落到 App 上，注入前必须过一遍判定。 */
    private val GUARDED_ACTIONS = setOf(
        "tap", "tap_area", "long_press", "tap_smart", "tap_element", "long_press_element", "touch",
    )

    fun remember(nodes: List<Spot>, visible: List<String>) {
        spots = nodes
        texts = visible
    }

    fun shouldGuard(action: String): Boolean = action in GUARDED_ACTIONS

    /** 纯坐标点击：按最近的节点缓存反查这一下落在哪个控件文本上。 */
    fun labelAt(x: Int, y: Int): String? = spots.lastOrNull { spot ->
        kotlin.math.abs(spot.x - x) <= 48 && kotlin.math.abs(spot.y - y) <= 48
    }?.label

    /**
     * 判定并提醒。返回 null 表示放行；非 null 表示必须拦下，
     * 调用方应当直接把它作为工具结果返回，不要执行注入。
     */
    fun inspect(context: Context?, target: String?, action: String, runId: String = ""): ConfirmDraft? {
        // 先按控件文本判；判不出来再看整屏是不是收银台——
        // 拼多多/淘宝这类 App 的支付按钮常在自定义 View 里，无障碍拿到的 text 是空的，
        // 只靠控件文本会漏掉最关键的那一下（实测：点「立即支付」没拦，钱真扣了）。
        val draft = ConfirmRiskDetector.inspect(target, texts) ?: checkoutFallback() ?: return null
        EtaTrace.log("confirm.block", "action=$action risk=${draft.risk} target=${target?.take(40)}")
        // 个人信息类降级为静默：卡留在会话里，但不弹通知、不振动。
        // 资金与不可撤销仍然要高优先级喊人——这两类漏一次的代价不可挽回。
        return register(context, draft, target, action, runId)
    }

    /**
     * 严格档审查：非只读工具一律先问，不做风险判定（用户选择了「严格」就默认全部可疑）。
     *
     * 与 [inspectTool] 的区别：后者按 [ConfirmRiskDetector] 的规则只拦高风险；
     * 这里跳过判定，只要工具会改状态就弹卡。
     */
    fun requestReview(
        context: Context?,
        toolName: String,
        args: org.json.JSONObject,
        runId: String = "",
    ): ConfirmDraft? {
        // 免批签名用完整命令/路径：截断会让「前 N 字符相同」的不同操作共用一次批准。
        val target = when (toolName) {
            "terminal", "terminal_job", "terminal_daemon" -> args.optString("command")
            else -> args.optString("path")
        }
        return register(
            context = context,
            draft = ConfirmDraft(
                risk = ConfirmRisk.IRREVERSIBLE,
                title = "确认执行 $toolName",
                fields = listOf(ConfirmField("工具", toolName)),
            ),
            target = target,
            action = toolName,
            runId = runId,
            toolName = toolName,
            toolArgs = args.toString().take(MAX_TOOL_ARGS),
        )
    }

    /**
     * 非 GUI 工具（terminal / write_file …）的拦截入口。
     *
     * 与 GUI 共用同一张卡、同一套 grant 与回灌，只是判定换成
     * [ConfirmRiskDetector.inspectTool]：命令与参数就是证据，没有屏幕可看。
     */
    fun inspectTool(
        context: Context?,
        toolName: String,
        args: org.json.JSONObject,
        runId: String = "",
    ): ConfirmDraft? {
        val draft = ConfirmRiskDetector.inspectTool(toolName, args) ?: return null
        // 免批签名要用完整命令/路径：截断会让「前 N 字符相同」的不同操作共用一次批准。
        // 卡片显示那边自己会截断，这里只负责判定身份。
        val target = when (toolName) {
            "terminal", "terminal_job", "terminal_daemon" -> args.optString("command")
            else -> args.optString("path")
        }
        return register(
            context = context,
            draft = draft,
            target = target,
            action = toolName,
            runId = runId,
            toolName = toolName,
            toolArgs = args.toString().take(MAX_TOOL_ARGS),
        )
    }

    /**
     * 直接登记一份已经判好的草稿。
     *
     * 供工具调用审查档位（严格档 / 智能档）使用：这两档的判定结论已经在策略层产生了，
     * 再跑一遍 [inspectTool] 会得到不同结果（严格档本就没有规则依据），
     * 所以这里提供「拿着草稿直接挂卡」的入口，与 [register] 同一套宽限期 / 去重 / 落卡逻辑。
     */
    fun registerDraft(
        context: Context?,
        draft: ConfirmDraft,
        target: String?,
        action: String,
        runId: String = "",
        toolName: String = "",
        toolArgs: String = "",
        /** 挂卡时间：默认现在。单测用它构造「已经挂很久的过期卡」。 */
        createdAt: Long = System.currentTimeMillis(),
    ): ConfirmDraft? = register(
        context = context,
        draft = draft,
        target = target,
        action = action,
        runId = runId,
        toolName = toolName,
        toolArgs = toolArgs.take(MAX_TOOL_ARGS),
        createdAt = createdAt,
    )

    /** GUI 与非 GUI 共用的登记路径：宽限期、去重、落卡、通知、暂停。 */
    private fun register(
        context: Context?,
        draft: ConfirmDraft,
        target: String?,
        action: String,
        runId: String = "",
        toolName: String = "",
        toolArgs: String = "",
        /** 挂卡时间：默认现在。单测用它构造「已经挂很久的过期卡」。 */
        createdAt: Long = System.currentTimeMillis(),
    ): ConfirmDraft? {
        val subject = subjectOf(draft, target)
        // 归属优先取 run 自己的会话；查不到才退回 UI 当前会话（单会话场景下等价）。
        val owner = conversationOfRun(runId).ifBlank { currentConversation }
        val now = System.currentTimeMillis()
        // 刚批准过同一主体：宽限期内直接放行，模型可以继续，不再问第二遍。
        val grantedUntil = grants[subject]
        if (grantedUntil != null && grantedUntil > now) {
            EtaTrace.log("confirm.granted", "subject=$subject")
            return null
        }
        if (grantedUntil != null) grants.remove(subject)

        val quiet = draft.risk == ConfirmRisk.PRIVACY
        val options = buildList {
            add(PromptOption(PromptOptionId.APPROVE, "批准这一步", "按它说的做"))
            add(PromptOption(PromptOptionId.REJECT, "拒绝", "停下，让它换个做法"))
            add(PromptOption(PromptOptionId.MANUAL, "我自己来", "停下，你接管手动完成"))
            if (draft.risk != ConfirmRisk.MONEY) {
                add(PromptOption(PromptOptionId.REMEMBER, "这类以后不问", "24 小时内同一操作直接放行"))
            }
        }
        val body = when (draft.risk) {
            ConfirmRisk.MONEY -> "它准备付钱，这一步花出去就收不回来。"
            ConfirmRisk.PRIVACY -> "它准备提交你的个人信息。"
            ConfirmRisk.IRREVERSIBLE -> "这一步提交后无法撤销。"
        }
        // 同一会话里同一主体重复拦：不刷新卡片、不重复通知，只累加次数。
        // 别的会话的卡一律保留，不能因为这边又拦了一次就把它们冲掉。
        val previous = mutablePendings.value.firstOrNull { it.conversationKey == owner && !it.expired() }
        val pending = if (previous != null && previous.subject == subject) {
            previous.copy(repeatCount = previous.repeatCount + 1)
        } else {
            PendingApproval(
                token = nextToken(),
                risk = draft.risk,
                title = draft.title,
                fields = draft.fields,
                quiet = quiet,
                subject = subject,
                body = body,
                options = options,
                conversationKey = owner,
                toolName = toolName,
                toolArgs = toolArgs,
                runId = runId,
                createdAt = createdAt,
            )
        }
        // 裁决 slot 必须先于卡片可见创建：工具线程 awaitVerdict 与 UI 点选都可能立即发生，
        // 若 UI 先 completeVerdict 而 slot 不存在会返回 false，裁决就丢了。
        verdictResults.putIfAbsent(pending.token, VerdictSlot())
        // 同会话换卡时，旧卡会从列表里消失，但它的工具线程还挂在 awaitVerdict 上。
        // 早先只把旧卡从列表过滤掉，旧 token 的 slot 仍在 → 卡看不见、takeIfCurrent
        // 永远找不到 → 只能等 30 分钟超时（2026-11-26 审核）。
        // 这里给被顶掉的旧 token 写一条 superseded 结果并唤醒，让它立刻以失败语义收尾。
        val evicted = mutablePendings.value.filter { it.conversationKey == owner && it.token != pending.token }
        mutatePendings { current ->
            current.filter { it.conversationKey != owner && !it.expired() } + pending
        }
        evicted.forEach { old ->
            EtaTrace.log("confirm.superseded", "token=${old.token} title=${old.title.take(40)}")
            val slot = verdictResults[old.token] ?: return@forEach
            slot.reply = "这一单已被同一会话里更新的确认请求取代，本次没有执行。" +
                "请不要重试，先看最新的那张卡。"
            slot.rejected = true
            slot.latch.countDown()
        }
        // 这里不设 pauseRun() 标记（早先命中即 pause 实测翻车：模型拿到 NEED_CONFIRM 收尾、
        // run 变 terminal，resumeRun() 找不到活动 run，界面卡死）。改为：run 不结束，
        // 工具线程在下方 awaitVerdict 上阻塞等用户裁决（reverse 的 Condition.await 语义），
        // 只要用户点选就会唤醒同一 run 继续，不需要 resume/新发消息。
        if (pending.repeatCount == 1) {
            context?.let { runCatching { notify(it, pending) } }
        } else {
            PendingPromptStore.save(mutablePendings.value)
            EtaTrace.log("confirm.repeat", "subject=$subject count=${pending.repeatCount}")
        }
        // 回填 token：工具线程随后用它 awaitVerdict 阻塞等用户裁决。
        // reverse 3.4.4 的 Luf 用 Condition.await 挂起原 run，裁决后同一 run 继续；
        // 这里保持同样的「挂起等待，不结束 run、不新发消息」语义。
        return draft.copy(token = pending.token)
    }

    /**
     * 工具线程阻塞等待用户裁决。
     *
     * reverse 3.4.4 的 `Luf` 里工具线程 `Condition.await()` 轮询取裁决，用户按钮
     * `signalAll()` 唤醒——审批结果回到**同一个** run 的挂起点继续执行，而不是
     * 结束 run 后由 UI 另发一条新消息。
     *
     * 这里用 CountDownLatch 等价实现：
     * - 用户在会话卡 / 通知 / 全屏确认页点选 → [completeVerdict] 写结果并 countDown；
     * - 本方法返回裁决文案，工具侧把它作为工具结果交给模型，run 继续；
     * - 等待期间 run 被取消（cancelRun）、或超过 [VERDICT_WAIT_MS] 仍未裁决 →
     *   返回 null，调用方应在发现 null 时以 NEED_CONFIRM 收尾，不强推。
     */
    fun awaitVerdict(
        token: String,
        timeoutMs: Long = VERDICT_WAIT_MS,
        isCancelled: () -> Boolean = { false },
    ): VerdictOutcome? {
        if (token.isBlank()) return null
        val slot = verdictResults[token] ?: return null
        val deadline = System.currentTimeMillis() + timeoutMs
        // 轮询 + 每 500ms 检查一次取消：用户点「停止」时 run 的取消标志会置位，
        // 工具线程必须能感知并退出阻塞，否则会一直挂到超时（30 分钟）。
        while (System.currentTimeMillis() < deadline) {
            if (isCancelled()) break
            try {
                if (slot.latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)) break
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        // 等待方放弃了：把卡一并收掉。
        // 早先只 remove 掉 slot，卡还留在 pendings 里（UI 继续提示「还有一张在等你」），
        // 用户点它只会命中 takeIfCurrent 然后什么也不发生——又一条「点了没反应」的来源。
        val delivered = slot.reply != null
        verdictResults.remove(token)
        if (!delivered) releasePending(token, reason = if (isCancelled()) "cancelled" else "timeout")
        return VerdictOutcome(reply = slot.reply, rejected = slot.rejected)
    }

    /**
     * 主动收卡：等待方已经放弃（超时 / run 被取消），这张卡不再有任何人在等。
     *
     * 只摘列表 + 撤通知，不写裁决——没有等待者时写裁决也没有意义。
     */
    private fun releasePending(token: String, reason: String) {
        if (mutablePendings.value.none { it.token == token }) return
        mutatePendings { current -> current.filter { it.token != token } }
        EtaTrace.log("confirm.release", "token=$token reason=$reason")
        clearNotification(io.github.mangi.eta.agent.runtime.AgentAppContext.resolve(), token)
    }

    /** 便捷读法：只要回复文本（不关心拒绝标记）。等不到裁决或超时返回 null。 */
    fun awaitVerdictText(
        token: String,
        timeoutMs: Long = VERDICT_WAIT_MS,
        isCancelled: () -> Boolean = { false },
    ): String? = awaitVerdict(token, timeoutMs, isCancelled)?.reply

    /**
     * 用户裁决完成：写入回灌文案并唤醒等待中的工具线程。
     *
     * 由 [choose] / [chooseMany] / [chooseFreeform] / [skip] 统一调用——
     * 这些方法把「用户选了什么」翻译成给模型的回灌文本（已含「请继续/不要重复问」语义），
     * 工具线程拿到后作为工具结果返回，模型在同一 run 里继续执行。
     *
     * @return true = 工具线程仍在该 token 上等待并已唤醒（不需要 UI 兜底）；
     *         false = 没有等待者（工具线程已超时放弃 / run 已结束），调用方应回退到
     *                旧逻辑（steer / 新发消息）兜底，以免裁决丢失。
     */
    private fun completeVerdict(token: String, reply: String, rejected: Boolean = false): Boolean {
        val slot = verdictResults[token] ?: return false
        slot.reply = reply
        slot.rejected = rejected
        slot.latch.countDown()
        return true
    }

    /**
     * 工具线程从等待中醒来后读取裁决结果（rejected=true 时为失败语义）。
     */
    fun awaitVerdictResult(token: String): Pair<String?, Boolean> {
        val slot = verdictResults[token] ?: return null to false
        return slot.reply to slot.rejected
    }

    /**
     * 把用户裁决装配成工具结果。
     *
     * @param rejected 用户拒绝/手动接管：结果必须是失败语义（ok=false），
     *                 否则模型拿到「成功」会继续尝试同一操作，又被拦截挂新卡，
     *                 视觉上就是「一直卡在读秒」（2026-11-25 修复）。
     */
    fun verdictResult(reply: String, draft: ConfirmDraft? = null, rejected: Boolean = false): String =
        JSONObject()
            .put("ok", !rejected)
            .put("code", if (rejected) "USER_REJECTED" else "USER_VERDICT")
            .put("message", reply)
            .put("title", draft?.title.orEmpty())
            .toString()

    /**
     * 等待裁决超时（或 run 已取消 / 卡被收走）仍无有效裁决时的回执。
     *
     * 必须是失败语义（ok=false + CONFIRM_TIMEOUT）：早先 ask 超时回
     * ok=true / AWAITING_USER，模型读到「成功」又没拿到答案，容易自己猜答案、
     * 重复提问或把同一操作再发起一遍。文案明说不要自动重试、不要重复提问、
     * 不要换方式重试，停下来说明进度等用户下一步指示。
     */
    fun timeoutResult(token: String, title: String = ""): String =
        JSONObject()
            .put("ok", false)
            .put("code", "CONFIRM_TIMEOUT")
            .put("token", token)
            .put("title", title)
            .put(
                "message",
                "等待用户确认/回答已超时（或本轮已取消），没有拿到用户裁决，本次没有执行、也没有答案。" +
                    "不要自动重试，不要重复提问，不要换方式重试，也不要自己猜答案；" +
                    "请说明当前进度，等待用户下一步指示。",
            )
            .toString()

    /**
     * 工具线程等待用户裁决的最长时长：超过则放弃阻塞，以免 run 被永久挂死。
     *
     * 卡片寿命 [PendingApproval.LIFETIME_MS] 直接引用这个值，两边不允许再各写一个数：
     * 寿命比等待短 → 卡看得见但答复已被判过期（黑洞）；寿命比等待长 → 留下一张没人等的死卡。
     */
    internal const val VERDICT_WAIT_MS = 30 * 60 * 1000L

    /**
     * 用户批准。返回 false 表示这次裁决无效（token 过期/已被别的入口处理）。
     *
     * [conversationId] 用于把许可回灌到对应会话；留空则由运行时自行路由。
     */
    /**
     * 用户选了某个选项。
     *
     * 所有出口都收敛到这里：批准、拒绝、自己来、以后不问、以及 AI 主动提问的任意自定义选项，
     * 不允许各写一套回灌文案，否则「卡上说的」和「模型收到的」迟早对不上。
     */
    fun choose(context: Context?, token: String, optionId: String, conversationId: String = ""): String? {
        val current = takeIfCurrent(token) ?: return null
        clearNotification(context, token)
        val chosen = current.options.firstOrNull { it.id == optionId }
        val label = chosen?.label ?: optionId
        val detail = chosen?.description?.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: ""

        // 两种来源现在走同一条路：拦截与提问都不再依赖 steer/resume，
        // 而是把「用户选了什么」作为一条新用户消息交给会话，由它开下一轮。
        // 这样既不会卡在暂停态，也不怕那一轮已经结束。

        // 迟到答复（卡片已过寿命）也可能被点：此时多半已经没有线程在等了。
        // 裁决照样交出去（下面 completeVerdict 失败就 return reply，让 UI 当新消息补发），
        // 但不再顺手写「以后不问」的授权窗口——一张过期卡换 24 小时免问，不是用户此刻的意思。
        val late = current.expired()
        if (late) EtaTrace.log("confirm.late", "token=$token option=$optionId")

        val reply = when (optionId) {
            PromptOptionId.APPROVE -> {
                if (!late) grantFor(current, remember = false)
                approvalText(current)
            }

            PromptOptionId.REMEMBER -> {
                if (!late) grantFor(current, remember = true)
                approvalText(current)
            }

            PromptOptionId.REJECT ->
                "用户拒绝了「${current.title}」，本次调用已中止、没有执行。请停止这个操作，" +
                    "不要换方式重试、不要用相同参数再次发起；说明当前进度和接下来可行的替代做法等你。"

            PromptOptionId.MANUAL ->
                "用户选择自己手动完成「${current.title}」。请立刻停下所有操作，" +
                    "说明当前进度和已经做过的改动，等他做完再继续。"

            else ->
                "用户对「${current.title}」选择了「$label」$detail。请按这个选择继续，不要再问一遍。"
        }
        // 只为清掉历史残留的暂停标记；已经没有 run 需要恢复。
        resume(context)
        AndroidAgentLogger.info("Confirm chose token=$token option=$optionId")
        EtaTrace.log("confirm.choose", "option=$optionId title=${current.title.take(40)}")
        // 打点：这张卡从挂出到用户裁决等了多久——「会话几分钟不动」很多时候就是在等这一步。
        val waited = System.currentTimeMillis() - current.createdAt
        EtaTrace.log(
            "perf.confirm.wait",
            "option=$optionId source=${current.source} risk=${current.risk} " +
                "tool=${current.toolName.ifBlank { "-" }} " +
                "waited_ms=$waited",
        )
        // 裁决交付：工具线程还在 awaitVerdict 上等待（= run 仍活着、同一 run 继续）→
        // 返回 null，UI 不再新发消息；工具线程已超时放弃 / run 已结束 → 返回 reply，
        // UI 复用旧逻辑（新发消息）兜底，保证裁决不丢。
        // 拒绝 / 手动接管：以失败语义收尾（rejected=true），模型收到 USER_REJECTED 后
        // 不再尝试重试同一操作，避免反复挂新卡造成「一直卡在读秒」（2026-11-25 修复）。
        val denied = optionId == PromptOptionId.REJECT || optionId == PromptOptionId.MANUAL
        return if (completeVerdict(token, reply, rejected = denied)) null else reply
    }

    /**
     * 多选提交：一次把勾中的几项一起回灌。
     *
     * 单选走的 [choose] 会立刻结束这张卡；多选必须等用户按「确认」，
     * 否则勾第一项就把卡收了，后面的选项没机会选。
     */
    fun chooseMany(
        context: Context?,
        token: String,
        optionIds: List<String>,
        conversationId: String = "",
    ): String? {
        val current = takeIfCurrent(token) ?: return null
        clearNotification(context, token)
        val labels = optionIds.mapNotNull { id ->
            current.options.firstOrNull { it.id == id }?.label
        }.distinct()
        if (labels.isEmpty()) return null
        val joined = labels.joinToString("、")
        val others = current.options.map { it.label }.filter { it !in labels }
        val hint = if (others.isEmpty()) "" else {
            "（未选：${others.joinToString("、")}。用户之后如果说要改，以他最新的说法为准。）"
        }
        val text = "用户对「${current.title}」选择了：$joined。请按这些选择继续，不要再问一遍。$hint"
        // 同一类 fail-open 的兜底（[ApprovalVerdictPolicy.manyRejects]）：
        // guard 卡只有勾中「批准」类选项才算放行；只勾拒绝类必须以失败语义收尾。
        // 当前 guard 卡不开放多选（allowMultiple 恒为 false），这里不改变已有行为，
        // 只是将来放开多选时不必再回来补一次。
        val rejected = ApprovalVerdictPolicy.manyRejects(current.source, optionIds)
        AndroidAgentLogger.info("Prompt chosen many token=$token count=${labels.size} rejected=$rejected")
        EtaTrace.log(
            "confirm.chooseMany",
            "count=${labels.size} title=${current.title.take(40)} rejected=$rejected",
        )
        resume(context)
        return if (completeVerdict(token, text, rejected = rejected)) null else text
    }

    /**
     * 自由输入：用户不选给好的选项，自己写答案。
     *
     * 选项卡永远只能覆盖模型想到的那几种；「其他」是它的兜底出口，
     * 没有它，用户遇到「都不合适」就只能关掉卡片重新打字，等于把选择白做了。
     */
    fun chooseFreeform(
        context: Context?,
        token: String,
        text: String,
        /** 多选时已勾中的项：自由输入是**补充**，不是把勾选覆盖掉。 */
        extraIds: List<String> = emptyList(),
        conversationId: String = "",
    ): String? {
        val current = takeIfCurrent(token) ?: return null
        clearNotification(context, token)
        val answer = text.trim().take(500)
        if (answer.isEmpty()) return null
        val extraLabels = extraIds.mapNotNull { id ->
            current.options.firstOrNull { it.id == id }?.label
        }.distinct()
        // 来源决定语义（见 [ApprovalVerdictPolicy.freeformRejects]）：
        // - guard 卡：用户写的是「怎么改」，不是「批准」→ 原工具仍然拒绝，模型按意见重新规划；
        // - ask 卡：用户写的是答案 → 保持放行，按答案继续。
        // 早先这里不带 rejected，于是 guard 卡上写一句「改成 /sdcard」照样让被拦的命令执行（P0-2）。
        val rejected = ApprovalVerdictPolicy.freeformRejects(current.source)
        val reply = ApprovalVerdictPolicy.freeformReply(
            source = current.source,
            title = current.title,
            answer = answer,
            extraLabels = extraLabels,
        )
        AndroidAgentLogger.info("Prompt freeform token=$token rejected=$rejected")
        EtaTrace.log("confirm.freeform", "title=${current.title.take(40)} rejected=$rejected")
        resume(context)
        return if (completeVerdict(token, reply, rejected = rejected)) null else reply
    }

    /**
     * 跳过：用户不想在这张卡上做选择。
     *
     * 两种来源语义不同，不能一刀切（[ApprovalVerdictPolicy.skipRejects]）：
     * - guard 卡（系统拦下的危险动作）：「跳过」= 我不同意做这一步 → `rejected = true`，
     *   工具侧以 `USER_REJECTED` 收尾、绝不执行。早先不传 rejected，用户点「跳过」反而
     *   让被拦的 `cp /sdcard/x /system/y` 真跑了一遍（2026-11-26 审核 P0-2 fail-open）。
     * - ask 卡（模型自己拿不准的提问）：「跳过」= 这题我不答，你自己往下走 → 保持放行。
     */
    fun skip(context: Context?, token: String, conversationId: String = ""): String? {
        val current = takeIfCurrent(token) ?: return null
        clearNotification(context, token)
        val rejected = ApprovalVerdictPolicy.skipRejects(current.source)
        val reply = ApprovalVerdictPolicy.skipReply(current.source, current.title)
        AndroidAgentLogger.info("Prompt skipped token=$token source=${current.source} rejected=$rejected")
        EtaTrace.log(
            "confirm.skip",
            "title=${current.title.take(40)} source=${current.source} rejected=$rejected",
        )
        resume(context)
        return if (completeVerdict(token, reply, rejected = rejected)) null else reply
    }

    /**
     * 批准/拒绝必须把 [choose] 的回灌文案交出去。
     *
     * 早先返回 Boolean 把文案丢了：半屏确认页点「确认」后模型收不到许可，
     * 但 [grantFor] 已经写了 30 分钟放行窗口（2026-11-08 审核发现）。
     */
    fun approve(context: Context?, token: String, conversationId: String = "", remember: Boolean = false): String? =
        choose(context, token, if (remember) PromptOptionId.REMEMBER else PromptOptionId.APPROVE, conversationId)

    fun reject(context: Context?, token: String, conversationId: String = ""): String? =
        choose(context, token, PromptOptionId.REJECT, conversationId)

    /** 该会话是否已挂着一张提问卡（审批卡不算占用，见 [ask] 的说明）。 */
    private fun hasPendingAsk(owner: String): Boolean = mutablePendings.value.any {
        it.conversationKey == owner && !it.expired() && it.source == PendingApproval.SOURCE_ASK
    }

    /**
     * 挂一张提问卡（不含等待）：`ask()` 用它挂卡，单测用它构造 ask 来源的卡。
     *
     * 返回值是 token；同会话已有提问卡时返回 null（由调用方回 PROMPT_PENDING）。
     * 抽出来是为了让「ask 卡的跳过 / 自由输入语义没被 guard 的修复误伤」能在纯 JVM 里测到，
     * 不必为了一张卡去跑整条 ask → awaitVerdict 阻塞链路。
     */
    internal fun registerAsk(
        context: Context?,
        question: String,
        body: String,
        options: List<PromptOption>,
        allowMultiple: Boolean = false,
        runId: String = "",
        createdAt: Long = System.currentTimeMillis(),
    ): String? {
        // 前置条件由调用方保证（[ask] 负责校验并回 PROMPT_PENDING / INVALID_ASK）：
        // 校验放在两处会各自长出一套错误码，最终界面和模型读到两种说法。
        if (question.isBlank() || options.count { it.label.isNotBlank() } < 2) return null
        val clean = options.filter { it.label.isNotBlank() }
        val owner = conversationOfRun(runId).ifBlank { currentConversation }
        val pending = PendingApproval(
            token = nextToken(),
            risk = ConfirmRisk.IRREVERSIBLE,
            title = question.take(60),
            fields = emptyList(),
            // 不再强制静默：用户不在 App 里时必须能收到提醒，否则他根本不知道有人在等回答。
            // 在不在前台由 notify 用 AppForeground 判断。
            quiet = false,
            subject = "",
            body = body,
            options = clean,
            allowMultiple = allowMultiple,
            conversationKey = owner,
            source = PendingApproval.SOURCE_ASK,
            runId = runId,
            createdAt = createdAt,
        )
        // 同会话换卡时旧卡会从列表消失：给它的工具线程写一条 superseded 结果并唤醒，
        // 否则那条线程只能等 30 分钟超时（与 register() 同一处理，2026-11-26 审核）。
        val evictedAsks = mutablePendings.value
            .filter { it.conversationKey == owner && it.token != pending.token }
        mutatePendings { current ->
            current.filter { it.conversationKey != owner && !it.expired() } + pending
        }
        // 同样预建裁决 slot，避免 UI 先裁决时 slot 不存在导致丢失。
        verdictResults.putIfAbsent(pending.token, VerdictSlot())
        evictedAsks.forEach { old ->
            EtaTrace.log("confirm.superseded", "token=${old.token} title=${old.title.take(40)}")
            val slot = verdictResults[old.token] ?: return@forEach
            slot.reply = "这个问题已经被同一会话里更新的确认请求取代，本轮不需要回答了。"
            slot.rejected = true
            slot.latch.countDown()
        }
        // 提问也要发通知：用户可能正在别的应用里，不提醒他根本不知道有人在等。
        // （早先只有拦截路径调了 notify，提问这条线一直是静默的。）
        context?.let { runCatching { notify(it, pending) } }
        AndroidAgentLogger.info("Ask user: ${question.take(40)} options=${clean.size}")
        return pending.token
    }

    /**
     * AI 主动提问：带选项、暂停 run、等用户选。
     *
     * 与拦截的区别只在来源：拦截是系统判定的「危险动作」，这里是模型自己觉得
     * 「我拿不准，需要人来定」。两者共用同一张卡和同一套回灌。
     */
    fun ask(
        context: Context?,
        question: String,
        body: String,
        options: List<PromptOption>,
        allowMultiple: Boolean = false,
        runId: String = "",
        isCancelled: () -> Boolean = { false },
    ): String {
        // 一次只留一张**提问**卡：直接覆盖会让上一问凭空消失，用户还没答就丢了。
        // 但审批卡（资金 / 隐私 / 不可撤销）不算占用：它和「向用户提问」是两件事，
        // 之前只要有任何待答卡就返回 PROMPT_PENDING，导致模型在有待审批时永远问不出问题，
        // 用户只看到审批弹窗、看不到带选项的提问（实测踩到）。
        if (hasPendingAsk(conversationOfRun(runId).ifBlank { currentConversation })) {
            return JSONObject()
                .put("ok", false)
                .put("code", "PROMPT_PENDING")
                .put("message", "已经有一张卡在等用户回答，不要重复提问；等他答完再问下一题。")
                .toString()
        }

        val clean = options.filter { it.label.isNotBlank() }
        if (question.isBlank() || clean.size < 2) {
            return JSONObject()
                .put("ok", false)
                .put("code", "INVALID_ASK")
                .put("message", "ask_user 至少需要一句问题和两个选项。")
                .toString()
        }
        val token = registerAsk(
            context = context,
            question = question,
            body = body,
            options = clean,
            allowMultiple = allowMultiple,
            runId = runId,
        ) ?: return JSONObject()
            .put("ok", false)
            .put("code", "PROMPT_PENDING")
            .put("message", "已经有一张卡在等用户回答，不要重复提问；等他答完再问下一题。")
            .toString()
        // 提问也走 awaitVerdict 阻塞：工具线程挂起等用户裁决（reverse 的 Condition.await 语义），
        // 不设 pauseRun 标记、不结束 run、不新发消息；用户点选后同一 run 继续。
        // run 若被取消会经 isCancelled 中断等待（ask 的调用方传入 isRunCancelled）。
        val outcome = awaitVerdict(token, isCancelled = isCancelled)
        val pending = mutablePendings.value.firstOrNull { it.token == token }
            ?: PendingApproval(
                token = token,
                risk = ConfirmRisk.IRREVERSIBLE,
                title = question.take(60),
                fields = emptyList(),
                quiet = false,
                source = PendingApproval.SOURCE_ASK,
            )
        val verdict = outcome?.reply
        if (verdict.isNullOrBlank()) {
            // 超时（默认 30 分钟）仍无人应答 / run 被取消 / 回灌为空：没有答案就是失败语义，
            // 回 CONFIRM_TIMEOUT 并明说勿自动重试。早先回 ok=true / AWAITING_USER，
            // 模型会把「没人答」读成「已成功暂停」，进而猜答案或重复提问。
            EtaTrace.log("confirm.ask.timeout", "token=${pending.token}")
            return timeoutResult(pending.token, pending.title)
        }
        return if (outcome?.rejected == true) {
            JSONObject()
                .put("ok", false)
                .put("code", "USER_REJECTED")
                .put("token", pending.token)
                .put("message", verdict)
                .toString()
        } else {
            JSONObject()
                .put("ok", true)
                .put("code", "USER_VERDICT")
                .put("token", pending.token)
                .put("message", verdict)
                .toString()
        }
    }

    /** 批准回灌文案：字段带上，模型才知道批的是哪一单。 */
    private fun approvalText(current: PendingApproval): String {
        val detail = current.fields.joinToString(" · ") { "${it.label} ${it.value}" }.take(160)
        val suffix = if (detail.isBlank()) "" else "（$detail）"
        // 批准后：原调用已在工具线程上行，不需要模型重发。回灌只传达「已获许可、继续」，
        // 显式禁止再用相同工具与参数重新发起——否则每次批准都会重复执行同一操作（实测踩到）。
        // 若模型这一轮已经走到别处、原调用确未执行，它应基于自身上下文判断是否继续，而不是照抄参数重发。
        return "用户已批准「${current.title}」$suffix，该操作已获许可并继续执行。" +
            "不要重复发起同一操作，不要用相同参数重试；直接按当前进度继续下一步。"
    }

    private fun grantFor(current: PendingApproval, remember: Boolean) {
        if (current.subject.isBlank() || current.risk == ConfirmRisk.MONEY) return
        val window = if (remember) GRANT_LONG_MS else GRANT_WINDOW_MS
        grants[current.subject] = System.currentTimeMillis() + window
    }

    private fun pause(context: Context?) {
        context ?: return
        runCatching {
            AgentRuntimeClient(context.applicationContext, AndroidAgentLogger).pauseRun()
        }.onFailure { AndroidAgentLogger.warn("Confirm pause failed: ${it.message}") }
    }

    private fun resume(context: Context?) {
        // 1) 让还活着的 run 继续执行
        context?.let {
            runCatching {
                AgentRuntimeClient(it.applicationContext, AndroidAgentLogger).resumeRun()
            }.onFailure { e -> AndroidAgentLogger.warn("Confirm resume failed: ${e.message}") }
        }
        // 2) 无条件清掉暂停标记：那一轮很可能已经结束，
        //    requestResume 找不到活动 run 就不会回调 setPaused(false)，
        //    UI 会永远停在「已暂停」。
        io.github.mangi.eta.agent.runtime.RunControl.clearAllPaused("confirm.resolve")
    }

    /** 只把卡收起来（用户划掉/会话切走），不产生任何许可；通知要一起撤掉，否则点了是死链。 */
    fun dismiss(context: Context?, token: String) {
        clearNotification(context, token)
        takeIfCurrent(token)
        // 唤醒仍在等待的工具线程：以「无裁决」收尾，工具侧回退为 NEED_CONFIRM 结果，
        // 不让 run 挂死在 awaitVerdict 上。
        verdictResults.remove(token)?.latch?.countDown()
    }

    /** 会话卡与通知共用：token 对得上、没过期，才允许消费，消费即清空。 */
    private fun takeIfCurrent(token: String): PendingApproval? {
        val current = mutablePendings.value.firstOrNull { it.token == token }
        if (current == null) {
            EtaTrace.log("confirm.stale", "token=$token")
            return null
        }
        // 不管成不成功，先把它从列表里摘掉（同一个锁，避免并发覆盖）
        mutatePendings { current -> current.filter { it.token != token } }
        if (current.expired()) {
            // 过期只说明「这张卡挂太久了」，不等于「用户的答案不算数」。
            // 早先这里直接 return null：既不唤醒还在等的线程，也不把文案交回 UI，
            // 用户点了卡等于把答复丢进黑洞，界面一直停在「正在执行」（2026-12-14 实测两例）。
            // 现在照常交给调用方：线程还在等 → completeVerdict 唤醒它；线程已走 → 返回文案让 UI 兜底新发。
            EtaTrace.log(
                "confirm.late",
                "token=$token age_ms=" + (System.currentTimeMillis() - current.createdAt),
            )
        }
        return current
    }

    private fun steer(context: Context?, text: String, conversationId: String) {
        val app = context?.applicationContext ?: return
        runCatching {
            AgentRuntimeClient(app, AndroidAgentLogger).steerByConversation(text, conversationId)
        }.onFailure {
            AndroidAgentLogger.warn("Confirm steer failed: type=${it.safeLogType()}")
        }
        EtaTrace.log("confirm.steer", "len=${text.length}")
    }

    /** 每张卡一个通知 id：多会话时不能互相覆盖。 */
    private fun notificationIdOf(token: String): Int = NOTIFICATION_ID + (token.hashCode() and 0x7FFF)

    private fun clearNotification(context: Context?, token: String = "") {
        val app = context?.applicationContext ?: return
        runCatching {
            val manager = app.getSystemService(NotificationManager::class.java)
            if (token.isBlank()) manager?.cancel(NOTIFICATION_ID)
            else manager?.cancel(notificationIdOf(token))
        }
    }

    /**
     * 主体签名：风险 + 卡片标题 + 控件文本。
     *
     * `target` 必须用**完整**内容，不能截断：早先取前 24 字符当键，于是用户批准过一次
     * `su -c 'rm -rf /data/local/tmp/eta/build'`，24 小时内所有前 24 字符相同、后缀任意的
     * 命令都免确认——把「同一次操作」放大成「同一类前缀」（2026-11-26 审核）。
     * 截断位置已经由调用方按需控制（[inspectTool] 给的是整条命令，不截断）。
     */
    private fun subjectOf(draft: ConfirmDraft, target: String?): String {
        val text = target.orEmpty().trim()
        // 归一化空白：`rm  -rf   /` 与 `rm -rf /` 是同一件事，不该因为空格不同就各拦一次。
        val normalized = text.replace(Regex("""\s+"""), " ")
        return draft.risk.name + "|" + draft.title + "|" + normalized
    }

    /** 一小时窗口内的通知预算；超出就只留会话卡，不再响人。 */
    private fun takeNotifyBudget(): Boolean = synchronized(notifyWindow) {
        val now = System.currentTimeMillis()
        if (now - notifyWindow[0] > 3_600_000L) {
            notifyWindow[0] = now
            notifyWindow[1] = 0
        }
        if (notifyWindow[1] >= MAX_NOTIFY_PER_HOUR) return@synchronized false
        notifyWindow[1] += 1
        true
    }

    /** 清空宽限期（设置页「撤销批准记忆」用；当前没有 UI 入口）。 */
    fun clearGrants() {
        grants.clear()
    }

    private fun nextToken(): String {
        tokenSeed += 1
        return "guard-" + System.currentTimeMillis() + "-" + tokenSeed
    }

    private val amountPattern = Regex("""(?:¥|￥)\s?\d+(?:[.,]\d{1,2})?|\d+(?:[.,]\d{1,2})?\s?元""")

    /**
     * 页面级兜底：拿不到控件文本时，用整屏特征判。
     * 只在「金额 + 支付动作词」同时出现时成立，避免把普通浏览页也拦下来。
     */
    private fun checkoutFallback(): ConfirmDraft? {
        val all = texts.joinToString(" ")
        if (all.isBlank()) return null
        val amount = amountPattern.find(all)?.value ?: return null
        val payWord = ConfirmRiskDetector.irreversibleWords.firstOrNull { all.contains(it) } ?: return null
        val fields = buildList {
            add(ConfirmField("动作", payWord))
            add(ConfirmField("金额", amount))
            texts.firstOrNull { it.contains("实付") || it.contains("应付") || it.contains("合计") }
                ?.take(40)?.let { add(ConfirmField("订单", it)) }
            texts.firstOrNull { it.contains("收货") || it.contains("地址") }
                ?.take(40)?.let { add(ConfirmField("收货", it)) }
        }
        EtaTrace.log("confirm.checkout", "页面级命中 word=$payWord amount=$amount")
        return ConfirmDraft(ConfirmRisk.MONEY, "确认支付", fields)
    }

    /** 组装成给模型的回执：明确「没点」以及为什么没点，避免它换个坐标硬来。 */
    fun blockedResult(draft: ConfirmDraft): String = JSONObject()
        .put("ok", false)
        .put("code", "NEED_CONFIRM")
        .put("risk", draft.risk.name)
        .put("title", draft.title)
        .put(
            "message",
            "这一步涉及" + when (draft.risk) {
                ConfirmRisk.MONEY -> "资金支出"
                ConfirmRisk.PRIVACY -> "个人信息"
                ConfirmRisk.IRREVERSIBLE -> "不可撤销的提交"
            } + "，已拦下，没有执行。已给用户发提醒：请让用户自己确认或接管，不要换坐标重试。",
        )
        .put(
            "fields",
            JSONArray().apply {
                draft.fields.forEach { field ->
                    put(JSONObject().put("label", field.label).put("value", field.value))
                }
            },
        )
        .toString()

    private fun notify(context: Context, pending: PendingApproval) {
        // 静默档不打扰人，也就不必要求通知权限：没有权限时直接跳过，会话卡还在。
        if (pending.quiet) {
            AndroidAgentLogger.info("Confirm pending (quiet) risk=${pending.risk} title=${pending.title}")
            return
        }
        // 人就在 App 里：审批卡已经在会话末尾，再叠一条通知只是噪音。
        if (io.github.mangi.eta.core.AppForeground.isForeground) {
            AndroidAgentLogger.info("Confirm pending (in-app) risk=${pending.risk} title=${pending.title}")
            return
        }
        // 打扰预算只约束「拦截类」：那类可能一分钟内连拦好几次。
        // 提问类（ask_user）是模型等你拍板才发起的，一小时内本来就没几条，
        // 用预算把它静默掉等于让对话卡死——实测确实会被前面的拦截把额度吃光。
        if (pending.source != PendingApproval.SOURCE_ASK && !takeNotifyBudget()) {
            AndroidAgentLogger.info("Confirm notify budget exhausted risk=${pending.risk} title=${pending.title}")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            AndroidAgentLogger.warn("Confirm notification skipped: POST_NOTIFICATIONS not granted")
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.confirm_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.confirm_channel_desc)
                enableVibration(true)
            },
        )
        val token = pending.token
        // 通知正文要能看懂「在等什么」：有字段列字段，纯提问就列选项。
        val summary = if (pending.fields.isNotEmpty()) {
            pending.fields.joinToString(" · ") { "${it.label} ${it.value}" }.take(120)
        } else {
            pending.options.joinToString(" / ") { it.label }.take(120)
        }
        val title = if (pending.source == PendingApproval.SOURCE_ASK) {
            "Eta 有问题要问你"
        } else {
            context.getString(R.string.confirm_notify_title, pending.title)
        }
        // 证据图：从当前灵屏真帧裁一块，确认页展示真实画面而不是生成式卡片。
        val preview = runCatching { AgentConfirmActivity.capturePreview(context, token) }.getOrDefault("")
        // 提问的答案只能在会话卡上选，半屏确认页帮不上忙：直接进**那一张卡所属的会话**。
        // 带着会话 id 走 ACTION_OPEN_CONVERSATION_ID，MainActivity 会切到对应会话；
        // 用户在通知上长按/下拉进小窗，就能一边看别的应用一边把这一题答了。
        val askIntent = Intent(context, io.github.mangi.eta.ui.MainActivity::class.java)
            .setAction(io.github.mangi.eta.ui.MainActivity.ACTION_OPEN_CONVERSATION_ID)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(
                io.github.mangi.eta.ui.MainActivity.EXTRA_CONVERSATION_ID,
                pending.conversationKey,
            )
        val confirmIntent = Intent(context, AgentConfirmActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val open = PendingIntent.getActivity(
            context,
            notificationIdOf(token),
            (if (pending.source == PendingApproval.SOURCE_ASK) askIntent else confirmIntent)
                // 跳转必须带上归属会话：不然只会停在上次那个会话，
                // 卡片按 conversationKey 过滤后就消失，用户看到「跳了但没东西」。
                .putExtra(io.github.mangi.eta.ui.MainActivity.EXTRA_CONVERSATION_KEY, pending.conversationKey)
                .putExtra(AgentConfirmActivity.EXTRA_TOKEN, token)
                .putExtra(AgentConfirmActivity.EXTRA_TITLE, pending.title)
                .putExtra(AgentConfirmActivity.EXTRA_RISK, pending.risk.name)
                .putExtra(
                    AgentConfirmActivity.EXTRA_FIELDS,
                    pending.fields.joinToString("|") { "${it.label}=${it.value}" },
                )
                .putExtra(AgentConfirmActivity.EXTRA_PREVIEW_PATH, preview),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        manager.notify(
            notificationIdOf(token),
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(summary.ifBlank { context.getString(R.string.confirm_notify_body) })
                .setStyle(Notification.BigTextStyle().bigText(summary))
                .setCategory(Notification.CATEGORY_REMINDER)
                // heads-up（悬浮通知）：不锁屏也能直接看到，且不会把当前应用顶走。
                .setPriority(Notification.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build(),
        )
        AndroidAgentLogger.info("Confirm required risk=${pending.risk} fields=${pending.fields.size}")
    }
}
