package io.github.mangi.eta.ui.state.composer

/** Stateless trigger detection shared by the composer and JVM tests. Ranges are UTF-16 offsets. */
internal object ComposerTriggerDetector {
    enum class Kind { COMMAND, REFERENCE }
    data class Hit(val kind: Kind, val start: Int, val queryStart: Int, val end: Int, val query: String, val leading: Boolean)

    /** Detect the active token immediately before the cursor; never crosses whitespace/newlines. */
    fun detect(text: String, cursor: Int = text.length): Hit? {
        if (cursor !in 1..text.length) return null
        var index = cursor - 1
        while (index >= 0 && !text[index].isWhitespace()) {
            val marker = text[index]
            if (marker == '/' || marker == '／' || marker == '@' || marker == '＠') {
                val kind = if (marker == '/' || marker == '／') Kind.COMMAND else Kind.REFERENCE
                if (index > 0 && !text[index - 1].isWhitespace() && !isPunctuation(text[index - 1])) return null
                if (kind == Kind.COMMAND && index + 1 < cursor && (text[index + 1] == '/' || text[index + 1] == '／')) return null
                if (kind == Kind.COMMAND && index > 0 && text[index - 1] == ':') return null
                return Hit(kind, index, index + 1, cursor, text.substring(index + 1, cursor), text.substring(0, index).isBlank())
            }
            if (isPunctuation(text[index])) return null
            index--
        }
        return null
    }

    /** Replace only the detected token so suggestion selection preserves surrounding draft text. */
    fun apply(text: String, hit: Hit, replacement: String): String {
        require(hit.start in 0..text.length && hit.end in hit.start..text.length)
        return text.replaceRange(hit.start, hit.end, replacement)
    }

    private fun isPunctuation(ch: Char): Boolean = ch in "([<{`,;!?\"'，。、；：！？（）【】《》「」『』“”‘’"
}
