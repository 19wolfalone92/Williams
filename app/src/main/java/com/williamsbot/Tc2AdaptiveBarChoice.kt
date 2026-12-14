package com.williamsbot

import org.json.JSONObject

internal fun Tc2AdaptiveBarChoice.evidence():JSONObject=JSONObject()
        .put("schema","TC2_ADAPTIVE_3_4_5_H1_BOOK_CHOICE_V1")
        .put("chosen_window",window)
        .put("choice_reason",reason)
        .put("median_h1_closed_range",medianH1Range)
        .put("h4_price_context_favorable",favorableH4)
        .put("h1_consecutive_directional_bars",consecutiveH1Bars)
        .put("h1_impulse_move_in_median_ranges",h1MoveInRanges)
        .put("post_entry_closed_h1_bars",postEntryClosedH1Bars)
        .put("automatic_window_selection_is_engineering_not_book_quote",true)
        .put("window_3_4_5_options_are_tc2_book_rules",true)
        .put("uses_only_verified_closed_h1_h4",true)
        .put("can_authorize_exchange_order_by_itself",false)
