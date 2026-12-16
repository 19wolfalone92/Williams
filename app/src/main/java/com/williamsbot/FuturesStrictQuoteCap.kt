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

/** Reservation adjustment uses the exact monetary amount that will be stored,
 * and the signed equity observation. No positive numerical tolerance is a permit. */
internal fun actualRiskReservationAdjustmentQuoteBlocker(
    actualQuote: BigDecimal?, otherQuotes: Iterable<BigDecimal?>, equity: BigDecimal?,
    entryLimit: BigDecimal = BigDecimal("0.0025"), portfolioLimit: BigDecimal = BigDecimal("0.006")
): String? {
    if (actualQuote == null || actualQuote.signum() <= 0 || actualQuote.precision() > 256 || actualQuote.scale() !in -256..256)
        return "Actual Futures risk is invalid; reservation cannot be reconciled"
    if (equity == null || equity.signum() <= 0 || equity.precision() > 128 || equity.scale() !in -128..128 ||
        entryLimit.signum() <= 0 || entryLimit > BigDecimal("0.0025") ||
        portfolioLimit.signum() <= 0 || portfolioLimit > BigDecimal("0.006"))
        return "Futures risk limits or equity are invalid; reservation cannot be reconciled"
    if (actualQuote > equity * entryLimit)
        return "ACTUAL_FUTURES_RISK_EXCEEDS_ENTRY_CAP: actual all-in risk exceeds the 0.25% per-entry cap"
    val others = otherQuotes.toList()
    if (others.any { it == null || it.signum() <= 0 || it.precision() > 256 || it.scale() !in -256..256 || it > equity * entryLimit })
        return "ACTUAL_FUTURES_RISK_ADJUSTMENT_BLOCKED: another active campaign has an unknown or invalid risk reservation"
    val blocker = futuresStrictQuoteCapBlocker(listOf(actualQuote) + others.filterNotNull(), equity, entryLimit, portfolioLimit)
    return when (blocker) {
        null -> null
        "QUOTE_RISK_LEDGER_PORTFOLIO_CAP" -> "ACTUAL_FUTURES_RISK_EXCEEDS_PORTFOLIO_CAP: measured risk cannot be reserved without exceeding the 0.60% portfolio cap"
        else -> "ACTUAL_FUTURES_RISK_ADJUSTMENT_BLOCKED: $blocker"
    }
}

/** Exact signed position geometry and the original stored monetary reservation. */
internal data class FuturesActualRiskMoney(val quantity:BigDecimal,val entry:BigDecimal,val stop:BigDecimal,
    val equity:BigDecimal,val reservation:BigDecimal) {
    fun valid():Boolean = listOf(quantity,entry,stop,equity,reservation).all {
        it.signum()>0 && it.precision()<=256 && it.scale() in -256..256 && it.toDouble().isFinite() && it.toDouble()>0
    }
}
internal fun futuresActualRiskMoneyFromRaw(quantity:String,entry:String,stop:String,equity:BigDecimal?,reservation:BigDecimal?):FuturesActualRiskMoney? {
    val q=quantity.toBigDecimalOrNull()?.abs() ?: return null
    val p=entry.toBigDecimalOrNull() ?: return null
    val s=stop.toBigDecimalOrNull() ?: return null
    return FuturesActualRiskMoney(q,p,s,equity ?: return null,reservation ?: return null).takeIf { it.valid() }
}

/** Existing monetary obligations: an external equity change may create a breach.
 * Fence new exposure; never release money, place an exit or round away excess. */
internal fun futuresContinuousQuoteCapBlocker(money: List<BigDecimal?>, equity: BigDecimal?): String? {
    if (money.isEmpty()) return null
    if (equity == null || equity.signum() <= 0 || equity.precision() > 128 || equity.scale() !in -128..128)
        return "QUOTE_RISK_LEDGER_EQUITY_UNKNOWN"
    if (money.any { it == null || it.signum() <= 0 || it.precision() > 256 || it.scale() !in -256..256 })
        return "QUOTE_RISK_LEDGER_RESERVATION_UNKNOWN"
    if (money.filterNotNull().fold(BigDecimal.ZERO, BigDecimal::add) > equity * BigDecimal("0.006"))
        return "ACTUAL_FUTURES_RISK_EXCEEDS_PORTFOLIO_CAP: retained monetary risk exceeds 0.60% of confirmed equity"
    return null
}
