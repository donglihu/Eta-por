package io.github.mangi.eta.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.model.PlanPanelState
import io.github.mangi.eta.ui.model.PlanStepUi
import io.github.mangi.eta.ui.model.planFocusStep
import io.github.mangi.eta.ui.model.planPanelState
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 标题行图标按钮的触控边长。
 *
 * 取 40dp：既明显大于原来的 26dp（原写法只有 20dp 图标 + 3dp 内边距，
 * 手感上「看得见按不中」），又不至于把标题行撑到 48dp 那么高、破坏设计图的紧凑比例。
 */
private val HeaderIconTouchTarget = 40.dp

/**
 * 展开态步骤列表的最大高度。
 *
 * 面板停靠在会话框输入框的正上方，展开时会长高；步骤一多就把消息区挤没，
 * 表现就是「待办列表超长时看不到后面的步骤」。
 *
 * 这里给展开列表一个高度上限并让它自己滚：超出上限的部分在面板内部滑动，
 * 输入框与面板始终留在屏幕上，步骤一条都不丢。
 */
private val PlanExpandedMaxHeight = 320.dp

/** 展开列表最多占屏幕高度的比例：矮屏上不能把消息区挤没。 */
private const val PlanExpandedMaxScreenRatio = 0.42f

/**
 * 步骤序号的占位宽度。
 *
 * 序号是「1.」这种右对齐文本，个位数比「10.」窄；给一个最小宽度并右对齐，
 * 个位数与两位数的圆点才不会错位，清单排到 10 条以上左缘仍是一条直线。
 */
private val StepIndexMinWidth = 20.dp

/**
 * 会话输入框正上方的任务清单：标题行常驻，展开才是完整步骤。
 *
 * 位置：贴在输入框上方（同一列内、输入栏之上），不是浮在屏幕顶部也不是盖住会话。
 * 用户始终能同时看到「待办」和「输入框」，两者是一条连续的底部区域。
 *
 * 两种模式共用这一个面板，靠 [goal] 切换语义而不是复制一份组件：
 * 计划模式传 null（标题「任务待办」，右上角叉号清计划清单）；
 * 目标模式传目标描述（标题换成目标那一句、下面再挂一行进度），叉号清目标。
 * 复制一份的好处只有「互不影响」，代价是折叠动画、嵌套滑动拦截、高度上限这些
 * 反复调过的细节要维护两遍——这正是把两种模式做成同一个面板的原因。
 *
 * 标题固定，状态不写进标题：
 * 进度胶囊给总账（0/8 完成），行内的「进行中」胶囊给当前那一步，
 * 两处合起来已经说清状态，标题再挂一个「执行中／已结束」只会和二者打架。
 *
 * 折叠态把正在执行的那一步挂在标题行（见 [planFocusStep]），
 * 折起来也知道在干什么；展开态由用户自己按，不跟 run 状态跳。
 *
 * 版式：卡片纵向顺序是「展开列表 → 1dp 分隔线 → 标题行」，标题行坐最下面。
 * 面板底部对齐输入框，因此标题行位置固定，列表变长只向上生长。
 *
 * 目标模式的一个例外：还没有步骤但已有目标时也要出面板——用户选了目标，
 * 模型可能还在第一轮思考，「目标已经钉住」本身就是要立刻可见的反馈，
 * 不能因为 steps 为空就把整张卡藏掉。这种状态下只出标题行，不画展开箭头。
 */
@Composable
internal fun AgentPlanPanel(
    steps: List<PlanStepUi>,
    isRunning: Boolean,
    modifier: Modifier = Modifier,
    expandedKey: String? = null,
    /** 目标模式的目标描述；null＝计划模式（标题用「任务待办」）。 */
    goal: String? = null,
    /** 目标模式：还没设定目标也要出面板——面板本身就是「写下目标」的入口。 */
    goalMode: Boolean = false,
    /** 目标模式验收条件：与步骤同构，done 逐条打勾。 */
    criteria: List<PlanStepUi> = emptyList(),
    /** 右上角叉号：清空本会话的任务清单（计划模式）或目标（目标模式）。默认非空，保证按钮始终在。 */
    onClear: () -> Unit = {},
    /** 标题行铅笔：打开目标编辑弹窗，改目标描述与验收条件。 */
    onEditGoal: () -> Unit = {},
) {
    val goalText = goal?.trim().orEmpty()
    val hasGoal = goalText.isNotEmpty()
    // 计划模式：没有步骤就没有内容可画，直接不出（不画空态提示卡）。
    // 目标模式是唯一例外：面板本身就是「写下目标」的入口，空着也必须出现，
    // 否则选了目标模式却一张卡都看不到，连标题行的铅笔都点不到（2026-12-14 用户反馈）。
    if (!hasGoal && steps.isEmpty() && !goalMode) return
    // 目标在、步骤还没来：只有标题行可画，箭头没有可展开的东西，收起它。
    val hasSteps = steps.isNotEmpty()
    var expanded by rememberSaveable(expandedKey) { mutableStateOf(false) }
    // 可展开内容不再只算步骤：目标模式下「目标正文 + 验收条件」本身就够一屏，
    // 没有步骤时也要能展开看，否则折叠后这些内容永远看不见（2026-12-14 用户反馈「无法完全折叠」）。
    val expandable = hasSteps || hasGoal || (goalMode && criteria.isNotEmpty())
    val planScrollState = rememberScrollState()
    // 拦截面板的嵌套滑动：面板可滚时全部自己吃掉；到顶/到底后也不再往下传，
    // 避免会话列表被面板的滑动带着跑。
    // 拦截面板的嵌套滑动，锁住手势不让下层会话列表跟着滚。
    //
    // 写法和项目既有的 EtaVoicePanel 一致（onPreScroll + onPostScroll 双段）：
    // onPreScroll 拦「还没到边界」的部分，onPostScroll 补拦「面板已经吃不动」的剩余位移，
    // 两段合起来才不会出现「滑到尽头后手指一松，会话列表突然跟着跳一下」。
    val planScrollConnection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                val state = planScrollState
                val delta = available.y
                // 已经到对应方向的边界：整段吃掉，下层列表就不动。
                val atTop = state.value <= 0f
                val atBottom = state.value >= state.maxValue
                if ((delta > 0f && atTop) || (delta < 0f && atBottom)) {
                    return Offset(0f, delta)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                val state = planScrollState
                val remaining = available.y
                if (remaining == 0f) return Offset.Zero
                // 面板已经吃不动了：把剩余位移也吃掉，绝不传给下层的会话列表。
                val atTop = state.value <= 0f
                val atBottom = state.value >= state.maxValue
                if ((remaining > 0f && atTop) || (remaining < 0f && atBottom)) {
                    return Offset(0f, remaining)
                }
                return Offset.Zero
            }
        }
    }
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val maxExpandedHeight = minOf(PlanExpandedMaxHeight, screenHeight * PlanExpandedMaxScreenRatio)
    val done = steps.count { it.isDone }
    val state = planPanelState(steps, isRunning)
    // 目标正文最多两行：标题行是常驻的，目标写成一段就会把输入框顶下去。
    val goalLines = remember(goalText) { if (goalText.length > 40) 2 else 1 }
    Column(
        modifier = modifier
            .fillMaxWidth()
            // 卡片感：描边 + 浅底色，让它读起来是「贴在输入框上方的卡片」，
            // 而不是浮在会话顶部的一块遮罩。投影已经由外层 Box 提供。
            //
            // 这里刻意不挂 animateContentSize：高度变化已经由内层 AnimatedVisibility 的
            // expand/shrink(120/160ms) 逐帧驱动，外层再叠一层高度动画等于同一段高度被插值两次，
            // 两层曲线不一致时标题行会先被顶开再回落（瞬态位移）。单一动画源也便于排查。
            .squircleBorder(width = 1.dp, color = MiuixTheme.colorScheme.dividerLine, cornerRadius = 18.dp)
            .squircleSurface(color = MiuixTheme.colorScheme.surfaceContainer, cornerRadius = 18.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // 顺序：内容在上、标题行在下；展开区里的内容随展开/收起进出。
        // 面板停在输入框上沿，整张卡是底部对齐的，标题行作为最后一个子项被钉在原地：
        // 列表长高时只往上顶，标题行不动，视线锚点始终贴着输入框。
        // 反过来（标题在前）一展开就会把标题推离输入框，折叠／展开两次视线都要重新找位置。
        // 目标还没写时，这行入口必须常驻（折叠态也得看得见），不能塞进展开区。
        if (goalMode && !hasGoal) {
            // 目标还没写：卡片只剩一个标题和图标，用户看不出这里能点（2026-12-14 用户反馈「目标为空」）。
            // 给一行弱色入口，点整行就打开编辑弹窗，和标题行铅笔同一动作。
            Text(
                text = stringResource(R.string.chat_goal_empty_set),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { onEditGoal() }
                    .padding(vertical = 2.dp),
            )
        }
        AnimatedVisibility(
            visible = expanded && expandable,
            // 从下沿往上铺，收起时也从下沿往下缩。默认的 Top 方向在底部停靠的布局里
            // 看起来是「内容往下掉」，和「点击向上展开」的直觉相反。
            //
            // 换成「列表在上、标题在下」后参数不变、语义仍成立，原因：
            // 列表下方只剩分隔线与标题行，两者高度固定且整张卡底部对齐，
            // 所以 AnimatedVisibility 自己的下沿恒等于标题行上沿（屏幕坐标不动）。
            // Bottom 对齐＝把内容钉在这个固定下沿上，高度从 0 长起来时只在顶部开窗，
            // 表现正是「从标题上沿往上铺开」，收起则向标题方向缩回。
            enter = expandVertically(animationSpec = tween(160), expandFrom = Alignment.Bottom),
            exit = shrinkVertically(animationSpec = tween(120), shrinkTowards = Alignment.Bottom),
        ) {
            // 上限 + 内部滚动：步骤再多也只占固定高度，超出的在面板里滑动查看。
            // heightIn 在 verticalScroll 外层：内容短时按内容高度，长时封顶到上限并可滚动。
            // 不用 weight：面板本身是 wrap-content 高度，weight 在这种父容器里拿不到剩余空间。
            //
            // nestedScroll 把滑动**锁在面板内**：面板就贴在输入框上方，
            // 不加这个拦截的话，手指在面板上滑到尽头后会把剩余位移交给上面的 LazyColumn，
            // 表现为「在待办面板上滑动，会话信息也跟着滚」（2026-11-20 用户反馈）。
            Column(
                modifier = Modifier
                    .heightIn(max = maxExpandedHeight)
                    .nestedScroll(planScrollConnection)
                    .verticalScroll(planScrollState),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // 顺序：目标 → 验收条件 → 步骤。全部收在展开区里，
                // 折叠态只留标题行一行摘要，卡片高度不随内容膨胀（2026-12-14 用户反馈）。
                // 目标正文：展开区最上面（列表之上）。顺序是「目标 → 验收条件 → 步骤」，
                // 因为目标是这张卡存在的理由，步骤只是它的拆解；反过来读起来像「一堆待办在追一个没人说的目标」。
                // 目标正文放在展开区最上面：折叠态的信息由标题行那一行摘要承担。
                if (hasGoal) {
                    Text(
                        text = goalText,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface,
                        maxLines = goalLines,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (goalMode && hasGoal && criteria.isEmpty()) {
                    // 目标有了、验收条件一条都没有（旧数据或模型只给了目标）：给可点入口补齐。
                    // Nexo 里不存在这种状态——目标建立时 completion_criteria 就必须非空。
                    Text(
                        text = stringResource(R.string.chat_goal_criteria_add),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onEditGoal() }
                            .padding(vertical = 2.dp),
                    )
                }
                // 验收条件排在目标之下、步骤之上：先看「要交付什么」，再看「怎么算通过」，最后才是推进步骤。
                if (goalMode && criteria.isNotEmpty()) {
                    GoalCriteriaSection(criteria = criteria)
                }
                // 序号按步骤在计划里的原始位置给（index + 1），已完成的行保留原号、
                // 不重新编号：用户对照上面的消息记录时序号才对得上，不会因为做完一步就跳号。
                steps.forEachIndexed { index, step ->
                    PlanStepRow(
                        index = index + 1,
                        step = step,
                        isRunning = isRunning,
                        state = state,
                    )
                }
            }
        }
        // 列表与标题行同处一张卡，中间补一条 1dp 分隔线把两段读开；
        // 只在展开时画，折叠态不画——列表隐藏后这条线没有对应内容，
        // 会变成标题上方一条莫名其妙的横线。
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(animationSpec = tween(160)),
            // 与上方列表的 shrinkVertically(120ms) 对齐：分隔线自带 1dp 高度 + 6dp 间距 = 7dp，
            // 淡出若仍是 100ms，它会比列表早 20ms 结束、7dp 先瞬间塌掉，而列表还在缩，
            // 末帧下沿就跳一下（本处为底部锚定）。两者同时归零，末帧下沿不动。
            exit = fadeOut(animationSpec = tween(120)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(MiuixTheme.colorScheme.dividerLine),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 图标与标题一起当作展开／收起开关，和图示一致；右侧箭头同理。
            //
            // 按压反馈不用默认 ripple：整行一按一块浅色圆角矩形，观感生硬（用户反馈「太丑」）。
            // 改成自绘的软高亮：按压时底色淡入到 6% 前景色，松手 120ms 淡出，
            // 无涟漪扩散，视觉上只是整行轻轻「沉」了一下。
            val toggleInteraction = remember { MutableInteractionSource() }
            val togglePressed by toggleInteraction.collectIsPressedAsState()
            val highlightAlpha by animateFloatAsState(
                targetValue = if (togglePressed) 1f else 0f,
                animationSpec = tween(durationMillis = 120),
                label = "planToggleHighlight",
            )
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        MiuixTheme.colorScheme.onSurface.copy(
                            alpha = 0.06f * highlightAlpha,
                        ),
                    )
                    .clickable(
                        interactionSource = toggleInteraction,
                        indication = null,
                    ) { expanded = !expanded }
                    // padding 放在 clickable 之后：扩出来的部分同样响应点击。
                    // 上下各 6dp 后整行约 36dp 高，点标题、点徽章、点行间空白都能命中，
                    // 不再只认文字那一行（用户反馈「点击生效区域只在字体一行」）。
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 标题图标用「空心选中复选框」：方框描边、勾是描边，不填底色。
                // 不用实心 CheckBox——标题行是常驻装饰，实心色块会和右侧的主色进度胶囊抢视觉。
                // 目标模式换成「目标/准星」语义的图标，并把着色改成第三色，和计划胶囊的主色区分开。
                Icon(
                    imageVector = if (goalMode) Icons.Outlined.Flag else Icons.Outlined.CheckBox,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = if (goalMode) {
                        MiuixTheme.colorScheme.onTertiaryContainer
                    } else {
                        MiuixTheme.colorScheme.primary
                    },
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (goalMode) {
                        stringResource(R.string.chat_goal_title)
                    } else {
                        stringResource(R.string.chat_plan_title_tasks)
                    },
                    style = MiuixTheme.textStyles.headline2,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
                // 目标模式且还没有步骤：没有可统计的总账，进度胶囊会显示 0/0，读起来像 bug。
                if (hasSteps) {
                    Spacer(modifier = Modifier.width(10.dp))
                    ProgressBadge(done = done, total = steps.size)
                }
                // run 已结束但验收没全过：标题行显式标未完成 x/y，折叠态也看得见，
                // 不能让模型一句「已完成」把没验收的条目盖过去。跳过视为已了结不计。
                if (goalMode && !isRunning && criteria.isNotEmpty() &&
                    criteria.any { !it.isSettled }
                ) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(
                            R.string.chat_goal_criteria_unfinished,
                            criteria.count { it.isDone },
                            criteria.size,
                        ),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.error,
                        maxLines = 1,
                    )
                }
                if (!expanded) {
                    // 折叠态只留一行摘要：目标模式显示目标本身（这轮到底在冲什么），
                    // 计划模式显示当前步骤。去掉「有步骤才显示」的限制——目标模式下
                    // 就算还没拆步，折叠后也要让人看见目标（2026-12-14 用户反馈）。
                    val summary = if (goalMode && hasGoal) goalText else planFocusStep(steps)?.text
                    summary?.let { text ->
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = text,
                            modifier = Modifier.weight(1f, fill = false),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.width(6.dp))
            // 没有步骤就没有可展开的内容：箭头点了只会让分隔线闪一下，直接不画。
            if (expandable) {
                PlanHeaderIconButton(
                    // 面板停在底部：折叠时箭头朝上（点了向上展开），展开时箭头朝下（点了收回去）。
                    icon = if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ExpandLess,
                    contentDescription = stringResource(
                        if (expanded) R.string.chat_plan_collapse else R.string.chat_plan_expand,
                    ),
                    onClick = { expanded = !expanded },
                )
                Spacer(modifier = Modifier.width(2.dp))
            }
            if (goalMode) {
                PlanHeaderIconButton(
                    icon = Icons.Outlined.Edit,
                    contentDescription = stringResource(R.string.chat_goal_edit),
                    onClick = onEditGoal,
                )
                Spacer(modifier = Modifier.width(2.dp))
            }
            PlanHeaderIconButton(
                icon = Icons.Rounded.Close,
                contentDescription = stringResource(
                    if (goalMode) R.string.chat_goal_clear else R.string.chat_plan_clear,
                ),
                onClick = onClear,
            )
        }
    }
}

/**
 * 标题行右侧的图标按钮：图形本身 20dp，外面套 [HeaderIconTouchTarget] 的触控区。
 *
 * 之前的写法只有 `20dp + padding(3dp)` ≈ 26dp 的点击范围，低于 48dp 最小触控目标，
 * 手感上是「看得见但按不中」；这里把图形与点击范围分开，
 * 图标仍是 20dp 保持设计图的视觉比例，变大的只是那圈可点区域。
 */
@Composable
private fun PlanHeaderIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(HeaderIconTouchTarget)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(20.dp),
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

/** 进度胶囊：`0/8 完成`，浅底圆角，和行内的「进行中」胶囊同一套视觉。 */@Composable
private fun ProgressBadge(done: Int, total: Int) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(MiuixTheme.colorScheme.secondaryContainer)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = stringResource(R.string.chat_plan_progress_done, done, total),
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

/**
 * 一行步骤。
 *
 * 三种状态的视觉分工（对应 `PlanPanelState`）：
 * - 已完成：实心圆点，文字降为次级色
 * - 进行中：空心圆环 + 主色，右侧挂「进行中」胶囊
 * - 未开始：空心圆环 + 分隔线色
 *
 * 全部步骤完成（[PlanPanelState.DONE]）时不再补画「进行中」胶囊，
 * 避免模型没把最后一步标成 done 时，面板一边写「已完成」一边挂「进行中」。
 */
@Composable
private fun PlanStepRow(
    /** 行首序号，从 1 开始：按步骤在计划里的原始位置给，不随状态重排。 */
    index: Int,
    step: PlanStepUi,
    isRunning: Boolean,
    state: PlanPanelState,
) {
    val finished = state == PlanPanelState.DONE
    val showActiveBadge = step.isActive && isRunning && !finished
    val markerColor = when {
        step.isDone -> MiuixTheme.colorScheme.primary
        step.isActive -> MiuixTheme.colorScheme.primary
        step.isBlocked -> MiuixTheme.colorScheme.error
        else -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.45f)
    }
    val textColor = when {
        step.isDone || step.isSkipped -> MiuixTheme.colorScheme.onSurfaceVariantSummary
        else -> MiuixTheme.colorScheme.onSurface
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        // 序号在前、状态圆点在后；字号跟正文一致（body2），
        // 颜色直接复用 textColor，已完成的步骤整体降为次级色时序号一起退后。
        // 数字右对齐 + 最小宽度：个位数与两位数的圆点不会错位。
        Text(
            text = "$index.",
            modifier = Modifier.widthIn(min = StepIndexMinWidth),
            style = MiuixTheme.textStyles.body2,
            color = textColor,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
        )
        Spacer(modifier = Modifier.width(6.dp))
        // 已完成用实心、其余用空心环：形状本身就区分了「做完」和「没做完」。
        Box(
            modifier = Modifier
                .padding(top = 5.dp)
                .size(10.dp)
                .clip(CircleShape)
                .then(
                    if (step.isDone) {
                        Modifier.background(markerColor)
                    } else {
                        Modifier.squircleBorder(
                            width = 1.5.dp,
                            color = markerColor,
                            cornerRadius = 5.dp,
                        )
                    },
                ),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = step.text,
            modifier = Modifier.weight(1f),
            style = MiuixTheme.textStyles.body2,
            color = textColor,
        )
        val badgeText = when {
            showActiveBadge -> stringResource(R.string.chat_plan_step_active)
            step.isBlocked -> stringResource(R.string.chat_plan_step_blocked)
            step.isSkipped -> stringResource(R.string.chat_plan_step_skipped)
            else -> null
        }
        if (badgeText != null) {
            Spacer(modifier = Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .padding(top = 1.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MiuixTheme.colorScheme.secondaryContainer)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = badgeText,
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (step.isBlocked) {
                        MiuixTheme.colorScheme.error
                    } else {
                        MiuixTheme.colorScheme.primary
                    },
                )
            }
        }
    }
}

/**
 * 验收条件区块：小标题 + 逐条勾选。
 *
 * 不复用步骤列表的行：步骤有「进行中」这一档，验收条件只有「通过 / 没通过」两态；
 * 借 PlanPanelState 渲染会让未验收的条目被画成「执行中」，语义直接错位。
 * 高度封顶并内部滚动，条数多时不把输入框顶出屏幕。
 */
@Composable
private fun GoalCriteriaSection(criteria: List<PlanStepUi>) {
    val passed = criteria.count { it.isDone }
    val criteriaScrollState = rememberScrollState()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.chat_goal_criteria_title),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.chat_goal_criteria_progress, passed, criteria.size),
                style = MiuixTheme.textStyles.footnote2,
                color = if (passed == criteria.size) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        Column(
            modifier = Modifier
                .heightIn(max = 150.dp)
                .verticalScroll(criteriaScrollState),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            criteria.forEachIndexed { index, item -> GoalCriteriaRow(index = index + 1, item = item) }
        }
    }
}

/** 一条验收条件：通过＝实心点 + 降色，未通过＝空心环 + 正文色；受阻/跳过带文字标。 */
@Composable
private fun GoalCriteriaRow(index: Int, item: PlanStepUi) {
    val passed = item.isDone
    val markerColor = when {
        passed -> MiuixTheme.colorScheme.primary
        item.isBlocked -> MiuixTheme.colorScheme.error
        else -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.45f)
    }
    val textColor = if (passed || item.isSkipped) {
        MiuixTheme.colorScheme.onSurfaceVariantSummary
    } else {
        MiuixTheme.colorScheme.onSurface
    }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(
            text = "$index.",
            modifier = Modifier.widthIn(min = StepIndexMinWidth),
            style = MiuixTheme.textStyles.body2,
            color = textColor,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
        )
        Spacer(modifier = Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .padding(top = 5.dp)
                .size(10.dp)
                .clip(CircleShape)
                .then(
                    if (passed) {
                        Modifier.background(markerColor)
                    } else {
                        Modifier.squircleBorder(width = 1.5.dp, color = markerColor, cornerRadius = 5.dp)
                    },
                ),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = item.text,
            modifier = Modifier.weight(1f),
            style = MiuixTheme.textStyles.body2,
            color = textColor,
        )
        if (item.isBlocked || item.isSkipped) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(
                    if (item.isBlocked) R.string.chat_plan_step_blocked
                    else R.string.chat_plan_step_skipped,
                ),
                style = MiuixTheme.textStyles.footnote2,
                color = if (item.isBlocked) {
                    MiuixTheme.colorScheme.error
                } else {
                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                },
            )
        }
    }
}
