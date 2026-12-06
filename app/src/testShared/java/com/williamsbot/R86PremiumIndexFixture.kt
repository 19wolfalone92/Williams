package com.williamsbot

/** Test-only projection. All rows use one caller-pinned causal observation.
 * No symbol may borrow another symbol's quote or be silently omitted. */
internal fun r86PremiumIndexRows(
    requested: String?, approved: List<String>, markAt: (String) -> String
): List<Map<String, String>> {
    require(approved.isNotEmpty() && approved.toSet().size == approved.size)
    require(requested == null || requested in approved)
    val selected = if (requested == null) approved else listOf(requested)
    return selected.map { symbol ->
        val mark = markAt(symbol)
        check(mark.toBigDecimalOrNull()?.signum() == 1) { "R86_INVALID_MARK $symbol" }
        mapOf("symbol" to symbol, "markPrice" to mark)
    }
}
