package io.github.mangi.eta.ui.screens.scheduled

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 定时任务页的视觉规格集中在这里，列表页与详情页共用同一套边距、圆角与字号，
 * 避免两个页面各写一份魔法数字后慢慢跑偏。
 */
internal object ScheduledTaskVisuals {
    /** 卡片左右外边距，与全 App 二级页保持一致。 */
    val PageSidePadding = 16.dp

    /** 卡片内左右内边距；上游截图里文字墨迹起点距卡片边缘约 16dp。 */
    val CardInsidePadding = 16.dp

    /** 相邻卡片之间的竖向间距；上游截图两张任务卡之间实测 16dp。 */
    val CardSpacing = 16.dp

    /** 顶栏圆形按钮直径。 */
    val CircleButtonSize = 40.dp

    /** 状态圆点直径。 */
    val StatusDotSize = 8.dp

    /** 分组大标题比卡片再右移的缩进量（上游实测墨迹起点 24.7dp）。 */
    val SectionTitleIndent = 8.dp

    /** 小号灰标签比卡片再右移的缩进量（上游实测墨迹起点 32.7dp）。 */
    val CaptionIndent = 16.dp

    /** 详情页主按钮高度；上游蓝色按钮实测 44dp。 */
    val RunButtonHeight = 44.dp

    /** 详情页主按钮圆角；与高度一致，即完全胶囊。 */
    val RunButtonCornerRadius = 22.dp
}

/**
 * 顶栏圆形图标按钮：返回、新建、编辑都用它，保证三个页面的顶栏手感一致。
 *
 * 上游用的是玻璃拟态圆钮，本项目的 Miuix 版本没有对应组件，
 * 这里用带背景色的 IconButton 叠加一层柔和投影复刻同样的层次。
 */
@Composable
internal fun ScheduledCircleIconButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    IconButton(
        onClick = onClick,
        modifier = modifier
            .size(ScheduledTaskVisuals.CircleButtonSize)
            .shadow(elevation = 2.dp, shape = CircleShape, clip = false),
        enabled = enabled,
        backgroundColor = MiuixTheme.colorScheme.surfaceContainerHigh,
        cornerRadius = ScheduledTaskVisuals.CircleButtonSize / 2,
        minWidth = ScheduledTaskVisuals.CircleButtonSize,
        minHeight = ScheduledTaskVisuals.CircleButtonSize,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(22.dp),
            tint = MiuixTheme.colorScheme.onSurface,
        )
    }
}

/** 详情页的分组大标题：加粗、比正文大一号，比卡片边缘再右移一点。 */
@Composable
internal fun ScheduledSectionTitle(text: String) {
    Text(
        text = text,
        fontSize = 18.sp,
        fontWeight = FontWeight.SemiBold,
        color = MiuixTheme.colorScheme.onBackground,
        modifier = Modifier.padding(
            start = ScheduledTaskVisuals.PageSidePadding + ScheduledTaskVisuals.SectionTitleIndent,
            end = ScheduledTaskVisuals.PageSidePadding,
            top = 4.dp,
            bottom = 10.dp,
        ),
    )
}

/**
 * 小号灰标签：「运行时间线」用的就是这个。
 *
 * 上游详情页里它是 12sp 上下的灰字，比「任务指令与配置」那类分组标题小一号，
 * 且比分组标题再右移 8dp，所以单独一个组件，不能与 [ScheduledSectionTitle] 混用。
 */
@Composable
internal fun ScheduledCaptionTitle(text: String) {
    Text(
        text = text,
        fontSize = 12.sp,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(
            start = ScheduledTaskVisuals.PageSidePadding + ScheduledTaskVisuals.CaptionIndent,
            end = ScheduledTaskVisuals.PageSidePadding,
            top = 4.dp,
            bottom = 8.dp,
        ),
    )
}

/** 卡片内分割线：两侧留出内边距，与上游「行与行之间细线」的观感一致。 */
@Composable
internal fun ScheduledCardDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = ScheduledTaskVisuals.CardInsidePadding),
        thickness = 0.5.dp,
        color = MiuixTheme.colorScheme.dividerLine,
    )
}

/**
 * 左标题 + 右灰值的配置行（执行模型、通知与会话）。
 *
 * 值可能较长（通知与会话要拼三段），所以给它 [valueMaxLines] 控制折行，
 * 折行后仍然右对齐，避免把标题挤成两行。
 */
@Composable
internal fun ScheduledValueRow(
    title: String,
    value: String,
    valueMaxLines: Int = 1,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = ScheduledTaskVisuals.CardInsidePadding,
                vertical = 14.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            fontSize = 17.sp,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.width(16.dp))
        Text(
            text = value,
            fontSize = 15.sp,
            lineHeight = 20.sp,
            textAlign = TextAlign.End,
            maxLines = valueMaxLines,
            overflow = TextOverflow.Ellipsis,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * 标题在上、灰值在下的配置行（能力范围）。
 *
 * 能力列表是「网页与浏览器 · 设备信息读取 · …」这种长串，塞到右侧会挤成三行，
 * 上游也是放在标题下方，所以单独一个布局。
 */
@Composable
internal fun ScheduledStackedValueRow(
    title: String,
    value: String,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = ScheduledTaskVisuals.CardInsidePadding,
                vertical = 14.dp,
            ),
    ) {
        Text(
            text = title,
            fontSize = 17.sp,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.size(4.dp))
        Text(
            text = value,
            fontSize = 15.sp,
            lineHeight = 20.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}
