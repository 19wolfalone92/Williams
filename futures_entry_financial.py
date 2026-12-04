"""Exact, fail-closed validation of a signed Binance entry order trade page.

This is NOT a wallet balance, funding allocator, or order authority. The caller
must establish signed transport, account binding and ownership. Never use a
normalized API row that supplies defaults for absent monetary fields.
"""
from decimal import Decimal, localcontext
import re

LIMIT = 1000


def canonical_decimal(raw, *, signed=False, positive=False):
    if isinstance(raw, bool) or raw is None:
        raise ValueError("decimal missing")
    # The exchange sends monetary decimals as strings. Reject binary floats.
    if not isinstance(raw, (str, int)) or len(str(raw)) > 260:
        raise ValueError("decimal type")
    if not re.fullmatch(r"[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?",str(raw)):
        raise ValueError("decimal form")
    value = Decimal(str(raw))
    if not value.is_finite() or (not signed and value < 0) or (positive and value <= 0):
        raise ValueError("decimal value")
    t = value.as_tuple()
    if len(t.digits) > 128 or not -128 <= t.exponent <= 128:
        raise ValueError("decimal bound")
    if value == 0:
        return "0"
    plain = format(value, "f")
    canonical = plain.rstrip("0").rstrip(".") if "." in plain else plain
    t = Decimal(canonical).as_tuple()
    if len(t.digits) > 128 or not -128 <= t.exponent <= 128:
        raise ValueError("canonical decimal bound")
    return canonical


def canonical_id(raw, *, positive=False):
    if isinstance(raw, bool) or not isinstance(raw, (str, int)):
        raise ValueError("id missing")
    raw = str(raw)
    if not re.fullmatch(r"[0-9]{1,19}", raw):
        raise ValueError("id form")
    n = int(raw)
    if n > 9223372036854775807 or (positive and n == 0):
        raise ValueError("id range")
    return str(n)


def canonical_exit_receipt(order):
    """Immutable terminal financial identity, independent of volatile GET fields."""
    return {"symbol":order["symbol"],"side":order["side"],"clientOrderId":str(order["clientOrderId"]),
            "orderId":str(order["orderId"]),"status":str(order["status"]).upper(),
            "actualOrderId":canonical_id(order.get("actualOrderId") or order["orderId"],positive=True),
            "executedQty":canonical_decimal(order["executedQty"],positive=True)}


def canonical_trade(row, symbol, side, order_id):
    if not isinstance(row, dict):
        raise ValueError("trade row shape")
    if (row.get("symbol") != symbol or row.get("side") != side or
            row.get("positionSide") != "BOTH" or
            canonical_id(row.get("orderId"), positive=True) != order_id):
        raise LookupError("trade ownership")
    asset = row.get("commissionAsset")
    if not isinstance(asset, str) or not re.fullmatch(r"[A-Z0-9]{1,20}", asset):
        raise ValueError("commission asset")
    return {"symbol": symbol, "side": side, "positionSide": "BOTH", "orderId": order_id,
            "id": canonical_id(row.get("id")), "time": canonical_id(row.get("time"), positive=True),
            "qty": canonical_decimal(row.get("qty"), positive=True),
            "price": canonical_decimal(row.get("price"), positive=True),
            "commission": canonical_decimal(row.get("commission")), "commissionAsset": asset,
            "realizedPnl": canonical_decimal(row.get("realizedPnl"), signed=True)}


def evaluate_trade_page(symbol, side, order_id, expected_qty, rows, prior=()):
    """Return canonical valid rows and status, preserving every valid observed row.

    Conflicting duplicate IDs never overwrite a first observation. A missing
    row is retryable, but a contradictory row requires external reconciliation.
    Exact duplicate rows are collapsed; pagination saturation never passes.
    """
    reasons = set()
    accepted = {}
    try:
        order_id = canonical_id(order_id, positive=True)
        expected = Decimal(canonical_decimal(expected_qty, positive=True))
        if side not in {"BUY", "SELL"} or not re.fullmatch(r"[A-Z0-9]{1,30}", symbol):
            raise ValueError("scope")
    except (ValueError, ArithmeticError, TypeError):
        return [], "ENTRY_TRADE_SCOPE_UNPROVEN", None
    if not isinstance(rows, list):
        return [], "ENTRY_TRADE_PAGE_MALFORMED", None
    if len(rows) >= LIMIT:
        reasons.add("ENTRY_TRADE_PAGE_SATURATED")
    for row in rows:
        try:
            item = canonical_trade(row, symbol, side, order_id)
        except LookupError:
            reasons.add("ENTRY_TRADE_IDENTITY_UNPROVEN")
            continue
        except (ValueError, ArithmeticError, TypeError):
            reasons.add("ENTRY_TRADE_ROW_UNPROVEN")
            continue
        old = accepted.setdefault(item["id"], item)
        if old != item:
            reasons.add("ENTRY_TRADE_ID_CONFLICT")
    for old in prior:
        if old["id"] not in accepted:
            reasons.add("ENTRY_TRADE_PAGE_INCOMPLETE")
        elif accepted[old["id"]] != old:
            reasons.add("ENTRY_TRADE_ID_CONFLICT")
    ordered = sorted(accepted.values(), key=lambda row: int(row["id"]))
    with localcontext() as ctx:
        ctx.prec = 1000
        quantity = sum((Decimal(row["qty"]) for row in ordered), Decimal(0))
        notional = sum((Decimal(row["qty"]) * Decimal(row["price"]) for row in ordered), Decimal(0))
        pnl = sum((Decimal(row["realizedPnl"]) for row in ordered), Decimal(0))
        fees = {}
        for row in ordered:
            asset = row["commissionAsset"]
            fees[asset] = fees.get(asset, Decimal(0)) + Decimal(row["commission"])
        if quantity > expected:
            reasons.add("ENTRY_TRADE_QUANTITY_CONFLICT")
        elif quantity < expected:
            reasons.add("ENTRY_TRADE_PAGE_INCOMPLETE")
        if set(fees) - {"USDT"}:
            reasons.add("ENTRY_TRADE_COMMISSION_ASSET_UNVALUED")
        # Sums may exceed the input decimal bound; arithmetic is exact.
        def fmt(x):
            if not x:
                return "0"
            s = format(x, "f")
            return s.rstrip("0").rstrip(".") if "." in s else s
        proof = {"quantity": fmt(quantity), "notional": fmt(notional), "realized_pnl": fmt(pnl),
                 "commissions": {k: fmt(v) for k, v in sorted(fees.items())},
                 "trade_ids": [row["id"] for row in ordered]}
    priority = ("ENTRY_TRADE_ID_CONFLICT", "ENTRY_TRADE_IDENTITY_UNPROVEN", "ENTRY_TRADE_ROW_UNPROVEN",
                "ENTRY_TRADE_QUANTITY_CONFLICT", "ENTRY_TRADE_PAGE_SATURATED", "ENTRY_TRADE_PAGE_INCOMPLETE",
                "ENTRY_TRADE_COMMISSION_ASSET_UNVALUED")
    return ordered, next((reason for reason in priority if reason in reasons), ""), proof


# A missing/incomplete/saturated page is retryable, not proof of no obligation.
PERMANENT_CONFLICTS = frozenset({"ENTRY_TRADE_ID_CONFLICT", "ENTRY_TRADE_IDENTITY_UNPROVEN",
    "ENTRY_TRADE_ROW_UNPROVEN", "ENTRY_TRADE_QUANTITY_CONFLICT", "ENTRY_TRADE_SCOPE_UNPROVEN",
    "ENTRY_TRADE_PAGE_MALFORMED", "ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED"})
