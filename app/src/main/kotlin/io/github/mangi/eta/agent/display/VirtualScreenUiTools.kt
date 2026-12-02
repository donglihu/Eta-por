package io.github.mangi.eta.agent.display

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard
import io.github.mangi.eta.agent.device.ScrollAmount
import io.github.mangi.eta.agent.device.ScrollDirection
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.model.AgentScreenObservationContract
import io.github.mangi.eta.data.datastore.SettingsDataStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.random.Random

/** Normal GUI tool names keep their contract, but are bound to one owned secondary display. */
internal class VirtualScreenUiTools(
    private val context: Context,
    private val owner: String,
    private val isCancelled: () -> Boolean,
    private val launchApp: (JSONObject) -> AgentModelClient.ToolResult,
    private val openUri: (JSONObject) -> AgentModelClient.ToolResult,
    private val runId: String = owner,
) {
    private var snapshot: AgentAccessibilityService.NodeSnapshot? = null
    private var observedSession: String? = null
    private var observedManualGeneration = -1L
    private var clipboard = ""
    private val uiTreeAvailability = VirtualScreenUiTreeAvailability(SystemClock::elapsedRealtime)
    val uiTreeUnavailable: Boolean get() =
        uiTreeAvailability.unavailableFor(VirtualScreenSession.state.value.display)

    fun execute(name: String, args: JSONObject): AgentModelClient.ToolResult = try {
        // 决策拦截：这一下会不会花钱 / 泄隐私 / 不可逆。命中就不注入，直接回 NEED_CONFIRM。
        // 按文本点的动作（tap_element）在 nodeAction 里判，那里才拿得到控件文本。
        if (AgentConfirmGuard.shouldGuard(name) && name != "tap_element" && name != "long_press_element") {
            val target = when (name) {
                "tap_smart" -> args.optString("text").ifBlank { args.optString("desc") }
                // tap_area 给的是矩形，取中心再反查；其余给单点。
                "tap_area" -> {
                    val cx = (args.optInt("x1", 0) + args.optInt("x2", 0)) / 2
                    val cy = (args.optInt("y1", 0) + args.optInt("y2", 0)) / 2
                    AgentConfirmGuard.labelAt(cx, cy)
                }
                else -> AgentConfirmGuard.labelAt(args.optInt("x", 0), args.optInt("y", 0))
            }
            AgentConfirmGuard.inspect(context, target, name, runId)?.let { draft ->
                // 同一 run 阻塞等用户裁决：
                // - 批准：grant 已写入，放行继续执行 GUI 原动作（不 return 裁决文本）；
                // - 拒绝 / 手动接管：以失败语义收尾，模型不再重试同一动作；
                // - 无有效裁决（超时 / 取消）：以 NEED_CONFIRM 收尾。
                val outcome = AgentConfirmGuard.awaitVerdict(draft.token, isCancelled = isCancelled)
                val reply = outcome?.reply
                if (outcome != null && reply.isNullOrBlank()) {
                    return AgentModelClient.ToolResult(AgentConfirmGuard.blockedResult(draft))
                }
                if (outcome != null && outcome.rejected) {
                    return AgentModelClient.ToolResult(
                        AgentConfirmGuard.verdictResult(reply.orEmpty(), draft, rejected = true)
                    )
                }
                if (outcome == null) {
                    return AgentModelClient.ToolResult(AgentConfirmGuard.blockedResult(draft))
                }
                // 批准：flow-through 继续执行原工具。
            }
        }
        if (name in VirtualScreenRoutingPolicy.unavailableTools) {
            failure(
                "VIRTUAL_ACTION_UNSUPPORTED",
                "此 UI 工具不能在灵屏执行；请使用灵屏内的应用，不会操作主屏。"
            )
        } else when (name) {
            "launch_app" -> launchApp(args)
            "open_uri" -> openUri(args)
            "wait" -> {
                waitCancellable(args.optInt("duration_ms", 1000).coerceIn(100, 30000))
                success(name)
            }

            "wait_for_text", "wait_for_package" -> waitFor(name, args)
            else -> withDisplay { info ->
                val before = snapshot
                val result = dispatch(name, args, info)
                if (name in AFTER_ACTION_TOOLS) afterAction(result, before) else result
            }
        }
    } catch (error: Exception) {
        val code = if (error is IllegalArgumentException || error is IllegalStateException) {
            error.message ?: "VIRTUAL_UI_FAILED"
        } else "VIRTUAL_UI_FAILED"
        // 失败必须留痕：早前这里只返回失败码不写日志，vscr.log 里 VIRTUAL_UI_FAILED 零命中，
        // 「点了没反应」完全无法归因。
        VscrDiag.line(
            "UI 工具失败 tool=" + name + " code=" + code +
                " type=" + error.javaClass.simpleName + " owner=" + owner.take(8)
        )
        failure(code, "灵屏操作未完成；请重新观察，不会回退到主屏。")
    }

    fun launchComponent(component: String, uri: String = ""): AgentModelClient.ToolResult =
        withDisplay {
            snapshot = null
            VirtualScreenSession.execute(
                context, owner, JSONObject().put("action", "launch")
                    .put("component", component).put("uri", uri), isCancelled
            )
        }

    private fun withDisplay(block: (VirtualDisplayInfo) -> AgentModelClient.ToolResult): AgentModelClient.ToolResult {
        check(!isCancelled()) { "DISPLAY_CANCELLED" }
        val settings = runBlocking { SettingsDataStore.settings() }
        require(settings.virtualScreenEnabled) { "VIRTUAL_SCREEN_DISABLED" }
        // prepareForRun 现在区分「别的 run 占着屏」和「内存不够」：
        // 以前两者都报 DISPLAY_BUSY，内存不足被说成「正被其他任务使用」，用户按提示等也没用。
        when (VirtualScreenSession.prepareForRun(owner, runId)) {
            VirtualScreenSession.PrepareOutcome.OK -> Unit
            VirtualScreenSession.PrepareOutcome.NO_MEMORY -> error("INSUFFICIENT_MEMORY")
            VirtualScreenSession.PrepareOutcome.RUN_BUSY -> error("DISPLAY_BUSY")
        }
        if (!VirtualScreenSession.isActive(owner)) {
            val created = VirtualScreenSession.execute(
                context, owner, JSONObject().put("action", "create")
                    .put("allowScreenOff", settings.virtualScreenOffEnabled), isCancelled, runId
            )
            if (!JSONObject(created.content).optBoolean("ok")) return created
        }
        return VirtualScreenSession.withDisplay(context, owner, isCancelled) { info ->
            uiTreeAvailability.updateScope(info)
            block(info)
        }
    }

    private fun dispatch(
        name: String,
        args: JSONObject,
        info: VirtualDisplayInfo
    ): AgentModelClient.ToolResult = when (name) {
        "observe_screen" -> observe(args, info)
        "tap_smart" -> tapSmart(args, info)
        "tap", "tap_area", "long_press", "swipe", "scroll" -> coordinateAction(name, args, info)
        "tap_element", "long_press_element", "scroll_element" -> nodeAction(name, args, info)
        "type_text" -> typeText(args, info)
        "input_text", "replace_text", "clear_text", "paste_text" -> textAction(name, args, info)
        "set_clipboard" -> {
            val text = args.getString("text")
            require(text.length <= 20000) { "TEXT_TOO_LONG" }
            clipboard = text
            AgentModelClient.ToolResult(
                JSONObject().put("ok", true).put("tool", name).put("scope", "virtual_run")
                    .toString()
            )
        }

        "get_clipboard" -> AgentModelClient.ToolResult(
            JSONObject().put("ok", true).put("text", clipboard)
                .put("scope", "virtual_run").toString(), sensitive = true
        )

        "press_key" -> {
            if (args.optString("button").equals("PASTE", true)) textAction(
                "paste_text",
                JSONObject().put("text", clipboard),
                info
            )
            else VirtualScreenSession.execute(
                context, owner, JSONObject().put("action", "key")
                    .put("button", args.getString("button").uppercase()), isCancelled
            )
        }

        else -> failure("VIRTUAL_ACTION_UNSUPPORTED", "此 UI 操作不支持灵屏")
    }

    private fun observe(args: JSONObject, info: VirtualDisplayInfo): AgentModelClient.ToolResult {
        snapshot = null
        observedSession = null
        val options = AgentScreenObservationContract.resolve(args)
        val service = AgentAccessibilityService.current()
        fun captureTree() = service?.captureNodeSnapshot(options.maxNodes, info.displayId)?.takeIf {
            it.displayId == info.displayId && it.packageName == info.focusedPackage
        }
        var candidate = if (options.includeUiTree) {
            captureTree()
        } else null
        var nodes = candidate?.takeIf { it.nodes.isNotEmpty() }
        // Every requested observation probes again, including a previously empty window. Startup
        // retries count as one observation; only spaced empty observations hide node tools.
        var retry = 0
        while (options.includeUiTree && nodes == null && candidate != null &&
            !uiTreeAvailability.unavailableFor(info) && retry++ < 2) {
            waitCancellable(250)
            candidate = captureTree()
            nodes = candidate?.takeIf { it.nodes.isNotEmpty() }
        }
        if (options.includeUiTree) uiTreeAvailability.record(info, candidate?.windowId, nodes != null)
        val treeUnavailable = uiTreeAvailability.unavailableFor(info)
        val screen = JSONObject().put("width", info.width).put("height", info.height)
            .put("display_id", info.displayId)
        val json = JSONObject().put("ok", true).put("tool", "observe_screen")
            .put("display_id", info.displayId)
            .put("screen", screen).put(
                "focus",
                JSONObject().put("package", info.focusedPackage).put("display_id", info.displayId)
            )
            .put(
                "execution_scope",
                JSONObject().put("type", "virtual_display").put("display_id", info.displayId)
                    .put("main_screen_locked", context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true)
                    .put("note", "观察和输入仅针对这个灵屏。主屏的锁屏、指纹窗口（如 UDfinger）和全局 mCurrentFocus 不代表此灵屏被遮挡；依据本次观察和此灵屏工具的实际结果判断。")
            )
            .put("observation_id", nodes?.id ?: JSONObject.NULL)
            .put("observation_source", if (nodes != null) "accessibility" else JSONObject.NULL)
            .put("window_id", nodes?.windowId ?: JSONObject.NULL)
            .put("ui_tree_truncated", nodes?.truncated ?: false)
            .put("node_limit", options.maxNodes.coerceIn(1, 120))
            .put("ui_nodes", JSONArray(nodes?.nodes.orEmpty().map(::nodeJson)))
            .put(
                "accessibility", JSONObject().put("available", nodes != null)
                    .put("ui_tree_disabled", treeUnavailable)
                    .put("ui_tree_pending", options.includeUiTree && nodes == null && !treeUnavailable)
                    .put("note", if (!options.includeUiTree)
                        "本次未请求 UI 树。"
                        else if (treeUnavailable)
                            "当前应用窗口多次返回空 UI 树，暂时停用节点工具；后续观察仍会探测，节点恢复或切换应用窗口后解除限制。使用截图与坐标工具；焦点文本可使用 Root 输入。"
                        else if (nodes == null)
                            "当前窗口尚无有效 UI 树，可能仍在加载；后续观察会重新探测。"
                        else "仅查询此灵屏窗口，不读取主屏窗口。")
            )
            .put(
                "coordinate_contract",
                JSONObject().put("coordinate_space_required", true)
                    .put("supported_coordinate_spaces", JSONArray(listOf("normalized", "screen", "screenshot")))
                    .put("screen", screen)
                    .put("note", "screen 与截图均为灵屏原始像素；所有 GUI 工具均针对该 display。")
            )
        val captureScreenshot = options.includeScreenshot ||
            (nodes == null && options.includeUiTree && !args.has("include_screenshot"))
        val capture = if (captureScreenshot) VirtualScreenSession.execute(
            context,
            owner,
            JSONObject().put("action", "observe"),
            isCancelled
        ) else null
        val images = capture?.images.orEmpty()
        json.put(
            "screenshot",
            JSONObject().put("attached", images.isNotEmpty()).put("width", info.width)
                .put("height", info.height)
        )
        if (capture != null && !JSONObject(capture.content).optBoolean("ok")) {
            json.put("screenshot_error", JSONObject(capture.content).optString("code"))
            if (nodes == null) return capture
        }
        snapshot = nodes
        observedSession = info.sessionId
        observedManualGeneration = info.manualInputGeneration
        // 每次观察都刷新拦截缓存：坐标类点击要靠它反查「点到了什么」。
        nodes?.let { rememberForConfirmGuard(it) }
        // 撞上人机验证就当场摊牌，别让模型继续点「关闭」按钮浪费轮次。
        detectHumanVerification(nodes)?.let { hit ->
            json.put("human_verification_required", true)
            json.put("human_verification_hint", hit)
            json.put(
                "next_step",
                "当前页面在要求本人完成人机验证（滑块/短信等）。停止自动点击：把这一页交给用户，或改用主屏模式；验证通过后本会话通常会放行一段时间。",
            )
        }
        return AgentModelClient.ToolResult(json.toString(), images, sensitive = true)
    }

    private fun coordinateAction(
        name: String,
        args: JSONObject,
        info: VirtualDisplayInfo
    ): AgentModelClient.ToolResult {
        require(
            info.manualInputGeneration == 0L ||
                    (observedSession == info.sessionId && observedManualGeneration == info.manualInputGeneration)
        ) { "STALE_OBSERVATION" }
        // 坐标每次微抖 ±3px：风控对「精确到同一个像素点」非常敏感，人手指点不到这么准。
        // 已经停在验证页就不要再点了：继续点「关闭」既过不去，还会抬高风控分。
        detectHumanVerification(snapshot)?.let { hit ->
            return failure(
                "HUMAN_VERIFICATION_REQUIRED",
                "当前页面要求本人完成人机验证（命中：$hit）。已停止自动点击：请用户接管这一页，或在主屏完成验证后继续。",
            )
        }
        // 连续动作间隔随机化：固定节律是最容易被行为模型抓的特征之一。
        SystemClock.sleep(90L + Random.nextLong(180L))
        fun point(x: String, y: String): Pair<Int, Int> {
            val base = coordinatePoint(integer(args, x), integer(args, y), args.optString("coordinate_space"), info.width, info.height)
            return Pair(
                (base.first + Random.nextInt(-3, 4)).coerceIn(0, (info.width - 1).coerceAtLeast(0)),
                (base.second + Random.nextInt(-3, 4)).coerceIn(0, (info.height - 1).coerceAtLeast(0)),
            )
        }

        val action = JSONObject().put(
            "action", when (name) {
                "scroll" -> "swipe"; "tap_area" -> "tap"; else -> name
            }
        )
        when (name) {
            "tap", "long_press" -> point("x", "y").let { (x, y) -> action.put("x", x).put("y", y) }
            "tap_area" -> {
                val first = point("x1", "y1");
                val second = point("x2", "y2")
                action.put("x", (first.first + second.first) / 2)
                    .put("y", (first.second + second.second) / 2)
            }

            "swipe" -> {
                val first = point("x1", "y1");
                val second = point("x2", "y2")
                action.put("x1", first.first).put("y1", first.second).put("x2", second.first)
                    .put("y2", second.second)
            }

            "scroll" -> {
                val direction =
                    requireNotNull(ScrollDirection.parse(args.optString("direction"))) { "INVALID_DIRECTION" }
                val gesture = requireNotNull(
                    direction.gestureWithin(
                        Rect(
                            0,
                            0,
                            info.width,
                            info.height
                        ),
                        requireNotNull(ScrollAmount.parse(args.optString("amount"))) { "INVALID_AMOUNT" }
                    )
                ) { "INVALID_COORDINATES" }
                action.put("x1", gesture.start.x).put("y1", gesture.start.y)
                    .put("x2", gesture.end.x).put("y2", gesture.end.y)
            }
        }
        val baseDuration = args.optInt("duration_ms", if (name == "long_press") 800 else 500)
        action.put(
            "durationMs", (baseDuration + Random.nextInt(-40, 41))
                .coerceIn(
                    if (name == "long_press") 300 else 100,
                    if (name == "long_press") 3000 else 2000
                )
        )
        return VirtualScreenSession.execute(context, owner, action, isCancelled)
    }

    private fun requiredSnapshot(
        args: JSONObject,
        info: VirtualDisplayInfo
    ): AgentAccessibilityService.NodeSnapshot {
        if (uiTreeAvailability.unavailableFor(info)) error("VIRTUAL_UI_TREE_UNAVAILABLE")
        val current = snapshot ?: error("NO_OBSERVATION")
        require(
            observedSession == info.sessionId && observedManualGeneration == info.manualInputGeneration &&
                    current.displayId == info.displayId && current.packageName == info.focusedPackage &&
                    current.id == args.optString("observation_id")
        ) { "STALE_OBSERVATION" }
        rememberForConfirmGuard(current)
        return current
    }

    /** 把一次快照的控件文本与坐标交给判定器：坐标类点击靠它反查「点到了什么」。 */
    private fun rememberForConfirmGuard(snap: AgentAccessibilityService.NodeSnapshot) {
        val labels = snap.nodes.map { it.text.ifBlank { it.desc }.trim() }
        AgentConfirmGuard.remember(
            snap.nodes.mapIndexed { i, node ->
                AgentConfirmGuard.Spot(labels[i], node.bounds.centerX(), node.bounds.centerY())
            }.filter { it.label.isNotEmpty() },
            labels.filter { it.isNotEmpty() },
        )
    }

    private fun nodeAction(
        name: String,
        args: JSONObject,
        info: VirtualDisplayInfo
    ): AgentModelClient.ToolResult {
        val nodes = requiredSnapshot(args, info)
        val index = integer(args, "index")
        val node = nodes.nodes.firstOrNull { it.index == index } ?: error("INVALID_NODE_INDEX")
        if (name == "tap_element" || name == "long_press_element") {
            val label = node.text.ifBlank { node.desc }
            AgentConfirmGuard.inspect(context, label, name, runId)?.let { draft ->
                // 同一 run 阻塞等用户裁决：
                // - 批准：grant 已写入，放行继续执行 GUI 原动作（不 return 裁决文本）；
                // - 拒绝 / 手动接管：以失败语义收尾，模型不再重试同一动作；
                // - 无有效裁决（超时 / 取消）：以 NEED_CONFIRM 收尾。
                val outcome = AgentConfirmGuard.awaitVerdict(draft.token, isCancelled = isCancelled)
                val reply = outcome?.reply
                if (outcome != null && reply.isNullOrBlank()) {
                    return AgentModelClient.ToolResult(AgentConfirmGuard.blockedResult(draft))
                }
                if (outcome != null && outcome.rejected) {
                    return AgentModelClient.ToolResult(
                        AgentConfirmGuard.verdictResult(reply.orEmpty(), draft, rejected = true)
                    )
                }
                if (outcome == null) {
                    return AgentModelClient.ToolResult(AgentConfirmGuard.blockedResult(draft))
                }
                // 批准：flow-through 继续执行原工具。
            }
        }
        val service = AgentAccessibilityService.current() ?: error("ACCESSIBILITY_UNAVAILABLE")
        val duration = args.optInt("duration_ms", 800).coerceIn(300, 3000)
        if (name == "scroll_element") {
            val direction =
                requireNotNull(ScrollDirection.parse(args.optString("direction"))) { "INVALID_DIRECTION" }
            val amount = requireNotNull(ScrollAmount.parse(args.optString("amount"))) { "INVALID_AMOUNT" }
            direction.gestureWithin(node.bounds, amount)?.let { gesture ->
                VirtualScreenSession.showNodeGesture(
                    info, "swipe", gesture.start.x, gesture.start.y, 500,
                    gesture.end.x, gesture.end.y
                )
            }
            val result = service.scrollNode(nodes, index, direction, amount)
            return AgentModelClient.ToolResult(
                JSONObject().put("ok", result.ok).put("code", result.code)
                    .put("message", result.message).put("display_id", info.displayId)
                    .put("at_boundary", result.atBoundary)
                    .put("moved", result.moved).put("verified_by", result.verifiedBy).toString()
            )
        }
        VirtualScreenSession.showNodeGesture(
            info, if (name == "long_press_element") "long_press" else "tap",
            node.bounds.centerX(), node.bounds.centerY(), duration
        )
        val result =
            if (name == "tap_element") service.clickNode(nodes, index) else service.longClickNode(
                nodes,
                index,
                duration.toLong()
            )
        return actionResult(result, info)
    }


    /**
     * 智能点击：先按无障碍节点点，失败按节点中心坐标点，最后才用调用方给的坐标。
     * 目的是让模型不必自己判断"该用节点还是坐标"，减少盲点与反复试探。
     */
    private fun tapSmart(args: JSONObject, info: VirtualDisplayInfo): AgentModelClient.ToolResult {
        val text = args.optString("text").trim()
        val desc = args.optString("desc").trim()
        val hasCoords = args.has("x") && args.has("y")
        if (text.isBlank() && desc.isBlank() && !hasCoords) {
            return failure("INVALID_ARGUMENTS", "至少提供 text、desc 或 x/y 之一")
        }
        val service = AgentAccessibilityService.current()
        val options = AgentScreenObservationContract.resolve(args)
        val snap = service?.captureNodeSnapshot(options.maxNodes, info.displayId)
            ?.takeIf { it.displayId == info.displayId && it.packageName == info.focusedPackage }
        if (snap != null && service != null) {
            snapshot = snap
            observedSession = info.sessionId
            observedManualGeneration = info.manualInputGeneration
            rememberForConfirmGuard(snap)
            val matched = snap.nodes.firstOrNull { node ->
                (text.isNotBlank() && node.text.contains(text, true)) ||
                    (desc.isNotBlank() && node.desc.contains(desc, true))
            }
            if (matched != null) {
                VirtualScreenSession.showNodeGesture(
                    info, "tap", matched.bounds.centerX(), matched.bounds.centerY(), 0
                )
                val click = service.clickNode(snap, matched.index)
                if (click.ok) {
                    return AgentModelClient.ToolResult(
                        JSONObject().put("ok", true).put("tool", "tap_smart")
                            .put("method", "accessibility").put("display_id", info.displayId)
                            .put("matched", matched.text.ifBlank { matched.desc })
                            .toString()
                    )
                }
                // 无障碍点不动：用该节点中心坐标再点一次
                if (!matched.bounds.isEmpty) {
                    val coords = JSONObject()
                        .put("x", matched.bounds.centerX())
                        .put("y", matched.bounds.centerY())
                        .put("coordinate_space", "screen")
                    val byBounds = coordinateAction("tap", coords, info)
                    return withMethod(byBounds, "bounds_tap")
                }
            }
        }
        if (hasCoords) {
            val raw = JSONObject(args.toString())
            if (!raw.has("coordinate_space")) raw.put("coordinate_space", "screen")
            return withMethod(coordinateAction("tap", raw, info), "coordinate")
        }
        return failure(
            "NODE_NOT_FOUND",
            "没有找到文本/描述匹配的可点控件；请先 observe_screen（必要时 include_screenshot=true），再用 tap_area 指定坐标",
        )
    }

    /** 给坐标点击结果补一个 method 字段，便于回看是哪条路径生效。 */
    private fun withMethod(result: AgentModelClient.ToolResult, method: String): AgentModelClient.ToolResult =
        runCatching {
            val json = JSONObject(result.content ?: "{}")
            json.put("method", method)
            AgentModelClient.ToolResult(json.toString())
        }.getOrDefault(result)

    private fun typeText(args: JSONObject, info: VirtualDisplayInfo): AgentModelClient.ToolResult {
        val mode = args.optString("mode", "replace").trim().lowercase(Locale.ROOT).ifBlank { "replace" }
        require(mode in setOf("replace", "append")) { "INVALID_ARGUMENT" }
        if (mode == "append") {
            require(args.getString("text").isNotEmpty() && (!args.has("index") || args.isNull("index"))) { "INVALID_ARGUMENT" }
        }
        val written = textAction(if (mode == "replace") "replace_text" else "paste_text", args, info)
        val json = JSONObject(written.content).put("tool", "type_text").put("mode", mode)
        if (json.optBoolean("ok") && args.optBoolean("submit")) {
            val submitted = VirtualScreenSession.execute(context, owner,
                JSONObject().put("action", "key").put("button", "ENTER"), isCancelled)
            val response = JSONObject(submitted.content)
            json.put("submitted", response.optBoolean("ok"))
            if (!response.optBoolean("ok")) json.put("submit_error", response.optString("code", "SUBMIT_FAILED"))
        }
        return written.copy(content = json.toString())
    }

    private fun afterAction(
        result: AgentModelClient.ToolResult,
        before: AgentAccessibilityService.NodeSnapshot?,
    ): AgentModelClient.ToolResult {
        val json = JSONObject(result.content)
        if (!json.optBoolean("ok")) return result
        snapshot = null
        val after = runCatching {
            // 动作刚落地时界面常还没重绘完：直接抓 after 会拿到动作前的画面，
            // screen_changed 因此频繁误报 false，模型就会以为「点了没生效」而重复点。
            // 先等界面稳定（连续两次树一致，最多约 420ms）再取快照。
            val observation = withDisplay { info ->
                awaitSettled(info)
                observe(JSONObject().put("include_screenshot", false)
                    .put("include_ui_tree", true).put("max_nodes", 30), info)
            }
            snapshot.takeIf { JSONObject(observation.content).optBoolean("ok") }
        }.getOrNull() ?: return result
        val changed = before == null || before.nodes != after.nodes || before.packageName != after.packageName
        json.put("after", JSONObject().put("observation_id", after.id).put("display_id", after.displayId)
            .put("package", after.packageName).put("screen_changed", changed)
            .put("package_changed", before != null && before.packageName != after.packageName)
            .put("window_changed", before != null && before.windowId != after.windowId)
            .put("ui_tree_truncated", after.truncated).put("ui_nodes", JSONArray(after.nodes.map(::nodeJson))))
        return result.copy(content = json.toString(), sensitive = true)
    }

    /** 点下去就会真花钱/真提交的按钮；命中就先挂起，等用户在流体云上点「确认」。 */
    private val riskyClickKeywords = listOf(
        "确认支付", "立即支付", "确认付款", "提交订单", "确认下单",
        "立即购买", "确认购买", "确认转账", "立即付款",
    )

    /** 人机验证页的关键词：只认强特征，避免把聊天里的「验证码」误判成风控页。 */
    private val humanVerificationKeywords = listOf(
        "拖动下方滑块", "拖动滑块", "请完成拼图", "完成拼图", "滑动验证",
        "人机验证", "安全验证", "请验证身份", "身份验证", "请输入验证码", "验证码已发送",
    )

    private fun detectHumanVerification(nodes: AgentAccessibilityService.NodeSnapshot?): String? {
        val snapshot = nodes ?: return null
        for (node in snapshot.nodes) {
            val haystack = node.text + " " + node.desc
            humanVerificationKeywords.firstOrNull { haystack.contains(it) }?.let { return it }
        }
        return null
    }

    /** 等界面稳定：连续两次节点树一致就返回，最多等 [maxMs]。 */
    private fun awaitSettled(info: VirtualDisplayInfo, maxMs: Long = 420) {
        val service = AgentAccessibilityService.current() ?: return
        val deadline = SystemClock.elapsedRealtime() + maxMs
        var previous: AgentAccessibilityService.NodeSnapshot? = null
        while (true) {
            val current = runCatching { service.captureNodeSnapshot(30, info.displayId) }.getOrNull()
            if (current != null && previous != null &&
                current.packageName == previous.packageName && current.nodes == previous.nodes
            ) return
            previous = current
            if (SystemClock.elapsedRealtime() >= deadline) return
            SystemClock.sleep(120)
        }
    }

    private fun textAction(
        name: String,
        args: JSONObject,
        info: VirtualDisplayInfo
    ): AgentModelClient.ToolResult {
        val text = if (name == "clear_text") "" else args.getString("text")
        require(
            text.length <= when (name) {
                "input_text" -> 1000; "paste_text" -> 20000; else -> 4000
            }
        ) { "TEXT_TOO_LONG" }
        val replace = name in setOf(
            "replace_text",
            "clear_text"
        ) || (name == "input_text" && args.optString("mode") == "replace")
        val index = if (replace && args.has("index") && !args.isNull("index")) integer(
            args,
            "index"
        ) else null
        val nodes = if (index != null) requiredSnapshot(args, info) else null
        // 不带 index 时写当前焦点输入框：
        // 先用无障碍在本 display 的焦点节点上做 ACTION_SET_TEXT（QQ、美团这类自绘输入框都认），
        // 只有它明确失败（如输入框拒绝 SET_TEXT）才退回 root 粘贴（KEYCODE_PASTE）。
        // 之前一律走 root 粘贴，遇到不响应 KEYCODE_PASTE 的输入框就会「调用成功但一个字没进去」。
        if (index == null) {
            val focused = AgentAccessibilityService.current()
            if (focused != null) {
                val direct = focused.setTextNode(null, null, text, info.displayId)
                if (direct.ok) return actionResult(direct, info)
            }
            return VirtualScreenSession.execute(context, owner, JSONObject().put("action", "text")
                .put("text", text).put("replace", replace), isCancelled)
        }
        val service = AgentAccessibilityService.current()
            ?: return failure("ACCESSIBILITY_UNAVAILABLE", "节点输入不可用，请重新观察截图并定位输入框")
        return actionResult(service.setTextNode(nodes, index, text, info.displayId), info)
    }

    private fun waitFor(name: String, args: JSONObject): AgentModelClient.ToolResult {
        val timeout = args.optInt("timeout_ms", 10000).coerceIn(500, 60000)
        val deadline = SystemClock.elapsedRealtime() + timeout
        val needle = args.optString(if (name == "wait_for_package") "package_name" else "text")
        require(needle.isNotBlank()) { "INVALID_ARGUMENT" }
        val regex = if (args.optString("match") == "regex") Regex(needle) else null
        /*
         * 轮询前先过一次 withDisplay：确保会话就绪、拿到 display 快照。
         *
         * 循环里**不能**再重入 withDisplay —— 它内部 prepareForRun + probe 全程持 ownerLock，
         * AI 等文本 60s 就等于把屏锁 60s，用户的点击全部 VIRTUAL_SCREEN_BUSY
         * （与 P0-3 同一条链路）。
         * 后续轮次改用 [VirtualScreenSession.probeForViewer]（150ms tryLock，拿不到就跳过本轮），
         * 拿不到锁不再排队，也不会把整块屏锁住。
         */
        var pinnedInfo: VirtualDisplayInfo? = null
        val pinnedResult = withDisplay { info ->
            pinnedInfo = info
            AgentModelClient.ToolResult(
                JSONObject().put("ok", true)
                    .put("display_id", info.displayId)
                    .put("width", info.width).put("height", info.height)
                    .put("focused", info.focusedPackage)
                    .put("session", info.sessionId)
                    .toString()
            )
        }
        val pinnedJson = JSONObject(pinnedResult.content)
        if (!pinnedJson.optBoolean("ok")) return pinnedResult
        val pinned = pinnedInfo ?: return failure("NO_VIRTUAL_SCREEN", "灵屏会话已失效")
        var rounds = 0
        do {
            rounds++
            val result = if (rounds == 1) {
                // 第一轮沿用 withDisplay 的完整语义（含 probe），保持与原行为一致。
                waitOnceWithDisplay(name, args, needle, regex)
            } else {
                waitOnceLight(name, args, needle, regex, pinned)
            }
            val json = JSONObject(result.content)
            if (!json.optBoolean("ok") || json.optBoolean("matched")) return result
            waitCancellable(WAIT_POLL_INTERVAL_MS)
        } while (SystemClock.elapsedRealtime() < deadline)
        return failure("TIMEOUT", "等待灵屏目标超时")
    }

    /** 第一轮：完整语义（会 probe 前台包），与改动前行为一致。 */
    private fun waitOnceWithDisplay(
        name: String,
        args: JSONObject,
        needle: String,
        regex: Regex?,
    ): AgentModelClient.ToolResult = withDisplay { info ->
                val service = AgentAccessibilityService.current()
                val matched = if (name == "wait_for_package") {
                    val probe = VirtualScreenSession.execute(
                        context,
                        owner,
                        JSONObject().put("action", "probe"),
                        isCancelled
                    )
                    val json = JSONObject(probe.content)
                    if (!json.optBoolean("ok")) return@withDisplay probe
                    json.optString("packageName") == needle
                } else {
                    val candidate = requireNotNull(service) { "ACCESSIBILITY_UNAVAILABLE" }
                        .captureNodeSnapshot(120, info.displayId)?.takeIf {
                            it.displayId == info.displayId && it.packageName == info.focusedPackage
                        }
                    uiTreeAvailability.record(info, candidate?.windowId, candidate?.nodes?.isNotEmpty() == true)
                    require(!uiTreeAvailability.unavailableFor(info)) { "VIRTUAL_UI_TREE_UNAVAILABLE" }
                    candidate?.nodes.orEmpty().any { node ->
                        (listOf(node.text) + if (args.optBoolean(
                                "include_desc",
                                true
                            )
                        ) listOf(node.desc) else emptyList()).any {
                            matchesNeedle(it, needle, args.optString("match", "contains"), regex)
                        }
                    }
                }
                AgentModelClient.ToolResult(
                    JSONObject().put("ok", true).put("matched", matched).toString()
                )
    }

    /**
     * 后续轮询：不重入 withDisplay，不排队等屏锁。
     *
     * probe 走 [VirtualScreenSession.probeForViewer]（150ms tryLock，拿不到回 VIRTUAL_SCREEN_BUSY），
     * 拿不到就跳过本轮、等下一次轮询，绝不阻塞人工输入。
     * 节点轮用第一轮 pin 下来的完整 [VirtualDisplayInfo]（含真实 width/height/focusedPackage/
     * manualInputGeneration），每轮若能读到更新的快照就换用它，不再构造 width=0 的残缺对象 ——
     * 残缺 scope 会让 [uiTreeAvailability] 的证据被误清空，出现「明明没节点却说可用」的误报。
     */
    private fun waitOnceLight(
        name: String,
        args: JSONObject,
        needle: String,
        regex: Regex?,
        pinned: VirtualDisplayInfo,
    ): AgentModelClient.ToolResult {
        if (isCancelled()) return failure("DISPLAY_CANCELLED", "任务已取消")
        if (name == "wait_for_package") {
            val probe = VirtualScreenSession.probeForViewer(context, owner)
            val json = JSONObject(probe.content)
            if (!json.optBoolean("ok")) {
                // 拿不到屏锁（AI 正在用这块屏）不算等待失败：跳过本轮，下一轮再来。
                if (json.optString("code") == "VIRTUAL_SCREEN_BUSY") {
                    return AgentModelClient.ToolResult(
                        JSONObject().put("ok", true).put("matched", false)
                            .put("skipped", "VIRTUAL_SCREEN_BUSY").toString()
                    )
                }
                return probe
            }
            val matched = json.optString("packageName") == needle
            return AgentModelClient.ToolResult(
                JSONObject().put("ok", true).put("matched", matched).toString()
            )
        }
        val service = AgentAccessibilityService.current()
            ?: return failure("ACCESSIBILITY_UNAVAILABLE", "节点读取不可用")
        /*
         * 节点轮必须自己再轻 probe 一次拿前台包。
         *
         * displayForOwner 只是 viewer 快照的镜像，focusedPackage 仅在 execute 的 `probe` 分支
         * 被回写（VirtualScreenSession.kt 的 `"probe" -> result.optString("packageName")`），
         * observe 等动作一律保留旧值。等待期间用户切了 App，这里就会拿**进等待前**的旧包名
         * 去过滤节点快照的 packageName —— 恒不相等 → candidate 恒 null → matched 恒 false，
         * 一直等到 TIMEOUT。所以每轮自己 probe（150ms tryLock，不阻塞人工输入）。
         *
         * probe 拿不到屏锁（VIRTUAL_SCREEN_BUSY / 无会话）或探到空包名（该 display 上暂无
         * 顶层任务，helper 回的是空串）时退回 pin 的旧值：空包名会让下面的 `it.packageName == focused`
         * 恒 false，等于把「探到了但没任务」误判成「跨 App 等待」。
         */
        val probed = VirtualScreenSession.probeForViewer(context, owner)
        val probeJson = JSONObject(probed.content)
        val focused = resolveWaitFocusedPackage(
            probeOk = probeJson.optBoolean("ok"),
            probedPackage = probeJson.optString("packageName"),
            pinnedPackage = pinned.focusedPackage,
        )
        // 优先用当前真实快照；读不到（屏已回收或换了会话）才退回第一轮 pin 的那份。
        val live = VirtualScreenSession.displayForOwner(owner)
            ?.takeIf { it.sessionId == pinned.sessionId && it.displayId == pinned.displayId }
        val info = (live ?: pinned).copy(focusedPackage = focused)
        val candidate = service.captureNodeSnapshot(120, info.displayId)?.takeIf {
            it.displayId == info.displayId && it.packageName == focused
        }
        uiTreeAvailability.record(info, candidate?.windowId, candidate?.nodes?.isNotEmpty() == true)
        require(!uiTreeAvailability.unavailableFor(info)) { "VIRTUAL_UI_TREE_UNAVAILABLE" }
        val matched = candidate?.nodes.orEmpty().any { node ->
            val values = listOf(node.text) +
                if (args.optBoolean("include_desc", true)) listOf(node.desc) else emptyList()
            values.any { matchesNeedle(it, needle, args.optString("match", "contains"), regex) }
        }
        return AgentModelClient.ToolResult(
            JSONObject().put("ok", true).put("matched", matched).toString()
        )
    }

    /** 文本匹配：regex 模式缺 pattern 属于调用方错误，用 requireNotNull 带明确信息抛出，不用 !! 掩盖。 */
    private fun matchesNeedle(value: String, needle: String, mode: String, regex: Regex?): Boolean =
        when (mode) {
            "exact" -> value == needle
            "prefix" -> value.startsWith(needle)
            "regex" -> requireNotNull(regex) { "match=regex 缺少 pattern" }.containsMatchIn(value)
            "contains" -> value.contains(needle)
            else -> error("INVALID_MATCH_MODE")
        }

    private fun waitCancellable(duration: Int) {
        var remaining = duration
        while (remaining > 0) {
            check(!isCancelled()) { "DISPLAY_CANCELLED" }
            Thread.sleep(minOf(remaining, 100).toLong())
            remaining -= 100
        }
    }

    private fun nodeJson(node: AgentAccessibilityService.UiNode): JSONObject = JSONObject()
        .put("index", node.index).put("text", node.text).put("desc", node.desc)
        .put("class", node.className)
        .put("package", node.packageName).put("view_id", node.viewId)
        .put(
            "bounds",
            JSONArray(
                listOf(
                    node.bounds.left,
                    node.bounds.top,
                    node.bounds.right,
                    node.bounds.bottom
                )
            )
        )
        .put("center", JSONObject().put("x", node.bounds.centerX()).put("y", node.bounds.centerY()))
        .put("clickable", node.clickable).put("long_clickable", node.longClickable)
        .put("scrollable", node.scrollable)
        .put("focused", node.focused).put("editable", node.editable).put("password", node.password)
        .put("enabled", node.enabled)
        .put("checked", node.checked ?: JSONObject.NULL).put("selected", node.selected).put("hint", node.hint)

    private fun actionResult(
        result: AgentAccessibilityService.NodeActionResult,
        info: VirtualDisplayInfo
    ) =
        AgentModelClient.ToolResult(
            JSONObject().put("ok", result.ok).put("code", result.code)
                .put("message", result.message)
                .put("method", result.method).put("verified", result.verified)
                .put("display_id", info.displayId).toString(), sensitive = true
        )

    private fun integer(args: JSONObject, key: String): Int {
        val value = args.get(key)
        require(
            value is Number && value.toDouble() == value.toInt().toDouble()
        ) { "INVALID_ARGUMENT" }
        return value.toInt()
    }

    companion object {
        /** wait_for_text / wait_for_package 的轮询间隔：原来 200ms 太密，退到 500ms。 */
        private const val WAIT_POLL_INTERVAL_MS = 500

        private val AFTER_ACTION_TOOLS = setOf("tap", "tap_area", "tap_element", "long_press", "long_press_element",
            "swipe", "scroll", "scroll_element", "type_text", "input_text", "replace_text", "clear_text", "paste_text", "press_key")

        internal fun coordinatePoint(x: Int, y: Int, coordinateSpace: String, width: Int, height: Int): Pair<Int, Int> {
            require(width > 0 && height > 0) { "INVALID_COORDINATES" }
            return when (coordinateSpace.trim().lowercase(Locale.ROOT)) {
                "normalized" -> {
                    require(x in 0..999 && y in 0..999) { "INVALID_COORDINATES" }
                    (x.toLong() * (width - 1) / 999).toInt() to (y.toLong() * (height - 1) / 999).toInt()
                }
                "screen", "screenshot" -> {
                    require(x in 0 until width && y in 0 until height) { "INVALID_COORDINATES" }
                    x to y
                }
                else -> error("INVALID_COORDINATE_SPACE")
            }
        }
    }

    private fun success(name: String) = AgentModelClient.ToolResult(
        JSONObject().put("ok", true).put("tool", name)
            .put("scope", "virtual_screen").toString()
    )

    private fun failure(code: String, message: String) = AgentModelClient.ToolResult(
        JSONObject().put("ok", false)
            .put("code", code).put("message", message).toString(), sensitive = true
    )
}

/**
 * 等待工具本轮该用哪个前台包名做节点过滤。
 *
 * 取 probe 的新值，probe 失败（拿不到屏锁／无会话）或探到空串时退回 pin 的旧值：
 * - 空串会让 `snapshot.packageName == focused` 恒 false，把「探到了但该 display 上暂无顶层任务」
 *   误判成「跨 App 等待」，一直等到 TIMEOUT；
 * - 退回旧值至少保持改动前的过滤语义，本轮按旧口径判一次，下一轮再来。
 */
internal fun resolveWaitFocusedPackage(probeOk: Boolean, probedPackage: String, pinnedPackage: String): String =
    if (probeOk && probedPackage.isNotBlank()) probedPackage else pinnedPackage
