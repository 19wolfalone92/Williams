package com.williamsbot

import java.math.BigDecimal

/** New exposure only: no monetary tolerance can authorize an excess.
 * Does not release an existing reservation or certify an exchange fill.
 */
internal fun futuresStrictQuoteCapBlocker(
    money: List<BigDecimal>, equity: BigDecimal,
    entryLimit: BigDecimal, portfolioLimit: BigDecimal
): String? {
    if (equity.signum() <= 0 || equity.precision() > 128 || equity.scale() !in -128..128)
        return "QUOTE_RISK_LEDGER_EQUITY_UNKNOWN"
    if (entryLimit.signum() <= 0 || entryLimit > BigDecimal("0.0025") ||
        portfolioLimit.signum() <= 0 || portfolioLimit > BigDecimal("0.006"))
        return "QUOTE_RISK_LEDGER_LIMIT_UNPROVEN"
    if (money.isEmpty() || money.any { it.signum() <= 0 || it.precision() > 256 || it.scale() !in -256..256 })
        return "QUOTE_RISK_LEDGER_RESERVATION_UNKNOWN"
    if (money.any { it > equity * entryLimit }) return "QUOTE_RISK_LEDGER_ENTRY_CAP"
    if (money.fold(BigDecimal.ZERO, BigDecimal::add) > equity * portfolioLimit)
        return "QUOTE_RISK_LEDGER_PORTFOLIO_CAP"
    return null
}
