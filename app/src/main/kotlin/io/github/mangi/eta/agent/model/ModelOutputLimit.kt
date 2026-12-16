package io.github.mangi.eta.agent.model

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * 输出上限裁剪（移植上游 ProtocolCompat 的 clampMaxTokensToContext / resolveMaxOutputTokens）。
 *
 * 部分网关按自建分词器预检 `input + max_tokens <= context_window`，长会话里原样下发固定大预算会
 * 触发 400；这里按估算输入长度动态收缩，并给「目录误把输出写成不小于窗口」做半窗保护。
 */
internal object ModelOutputLimit {
    private const val CONTEXT_SAFETY_TOKENS = 4_096
    private const val CONTEXT_SAFETY_RATIO = 0.15
    private const val MIN_OUTPUT_WITH_RATIO_MARGIN = 32_768
    private const val MIN_CLAMPED_MAX_TOKENS = 1_024

    /** OpenAI Responses 协议要求的最小输出上限。 */
    const val OPENAI_RESPONSES_MIN_OUTPUT_TOKENS = 16

    fun resolve(
        requestedMaxTokens: Int?,
        contextWindow: Int?,
        estimatedInputChars: Int,
        minFloor: Int = 1,
    ): Int? {
        val raw = requestedMaxTokens?.takeIf { it > 0 } ?: return null
        val window = contextWindow?.takeIf { it > 0 }
        val capped = if (window != null && raw >= window) {
            (window / 2).coerceAtLeast(minFloor)
        } else {
            raw
        }
        val estimatedInputTokens = (estimatedInputChars / 4).coerceAtLeast(0)
        return clampToContextWindow(capped, window, estimatedInputTokens).coerceAtLeast(minFloor)
    }

    fun clampToContextWindow(
        requestedMaxTokens: Int,
        contextWindow: Int?,
        estimatedInputTokens: Int,
    ): Int {
        val window = contextWindow?.takeIf { it > 0 } ?: return requestedMaxTokens.coerceAtLeast(1)
        val input = estimatedInputTokens.coerceAtLeast(0)
        val ratioMargin = max(CONTEXT_SAFETY_TOKENS, ceil(input * CONTEXT_SAFETY_RATIO).toInt())
        var room = window - input - ratioMargin
        if (room < MIN_OUTPUT_WITH_RATIO_MARGIN) {
            room = min(MIN_OUTPUT_WITH_RATIO_MARGIN, window - input - CONTEXT_SAFETY_TOKENS)
        }
        val floor = min(MIN_CLAMPED_MAX_TOKENS, requestedMaxTokens).coerceAtLeast(1)
        return min(requestedMaxTokens, max(floor, room))
    }
}
