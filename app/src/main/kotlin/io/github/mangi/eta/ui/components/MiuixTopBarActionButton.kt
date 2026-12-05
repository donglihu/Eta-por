package io.github.mangi.eta.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 二级页顶栏动作按钮。
 *
 * 与上游 `mariusarva/Eta` 的同名组件保持同样的规格：图标 28dp、
 * 禁用态改用 `disabledOnSecondaryVariant` 并补齐无障碍 disabled 语义。
 *
 * 上游外层是 Miuix 玻璃拟态按钮 `GlassIconButton`；本项目 Miuix 版本没有 glass 包，
 * 这里用同尺寸的 `IconButton`（圆角取直径一半即胶囊圆钮）复刻同样的点击区与层次。
 */
@Composable
internal fun MiuixTopBarActionButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = MiuixTheme.colorScheme.onSurface,
) {
    val resolvedTint = if (enabled) tint else MiuixTheme.colorScheme.disabledOnSecondaryVariant
    IconButton(
        onClick = { if (enabled) onClick() },
        modifier = modifier.then(if (!enabled) Modifier.semantics { disabled() } else Modifier),
        enabled = enabled,
        backgroundColor = MiuixTheme.colorScheme.surfaceContainerHigh,
        cornerRadius = TopBarActionButtonSize / 2,
        minWidth = TopBarActionButtonSize,
        minHeight = TopBarActionButtonSize,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(28.dp),
            tint = resolvedTint,
        )
    }
}

/** 顶栏动作按钮的点击区直径。 */
private val TopBarActionButtonSize = 40.dp
