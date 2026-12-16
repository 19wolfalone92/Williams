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

# R95 research policy A. A projection of the existing signed-trade ledger,
# not authority to submit orders, release a campaign or replace protection.
from fractions import Fraction


def entry_commitment(symbol, side, order_id, planned_qty, budget, stop, status,
                     observed_qty, rows, prior=()):
    F = Fraction
    q = F(canonical_decimal(planned_qty, positive=True))
    budget = F(canonical_decimal(budget, positive=True))
    stop = F(canonical_decimal(stop, positive=True))
    observed = F(canonical_decimal(observed_qty))
    order_id = canonical_id(order_id, positive=True)
    if side not in ('BUY', 'SELL') or not re.fullmatch(r'[A-Z0-9]{1,30}', symbol):
        raise ValueError('scope')
    status = status.upper()
    if status == 'CANCELLED': status = 'CANCELED'
    # Retain earlier signed evidence even when a later page is incomplete or
    # contradictory. Never use a contradictory receipt to overwrite an ID.
    known = {}; page = {}; reasons = set()
    for r in prior:
        c = canonical_trade(r, symbol, side, order_id)
        if c['id'] in known and known[c['id']] != c:
            reasons.add('ENTRY_TRADE_ID_CONFLICT')
        else:
            known[c['id']] = c
    if not isinstance(rows, list):
        reasons.add('ENTRY_TRADE_PAGE_MALFORMED'); rows = []
    if len(rows) >= LIMIT:
        reasons.add('ENTRY_TRADE_PAGE_SATURATED')
    for r in rows:
        try:
            c = canonical_trade(r, symbol, side, order_id)
        except LookupError:
            reasons.add('ENTRY_TRADE_IDENTITY_UNPROVEN'); continue
        except (ValueError, ArithmeticError, TypeError):
            reasons.add('ENTRY_TRADE_ROW_UNPROVEN'); continue
        tid = c['id']
        if (tid in known and known[tid] != c) or (tid in page and page[tid] != c):
            reasons.add('ENTRY_TRADE_ID_CONFLICT'); continue
        page[tid] = c
    if known.keys() - page.keys():
        reasons.add('ENTRY_TRADE_PAGE_INCOMPLETE')
    known.update(page)
    qty = F(0); actual = F(0); filled = F(0); pnl = F(0); fees = {}; invalid = False; lots = []
    for r in sorted(known.values(), key=lambda r: (int(r['time']), int(r['id']))):
        size = F(r['qty']); price = F(r['price'])
        allocation = budget * min(size, max(F(0), q-qty))/q
        distance = price-stop if side == 'BUY' else stop-price
        invalid |= distance <= 0
        estimate = size * (max(F(0), distance) + price*F('0.0035'))
        commitment = max(allocation, estimate)
        lots.append(dict(trade_id=r['id'], time=r['time'], quantity=size, commitment=commitment))
        actual += estimate; filled += commitment; qty += size
        pnl += F(r['realizedPnl']); asset = r['commissionAsset']
        fees[asset] = fees.get(asset, F(0)) + F(r['commission'])
    if qty > observed or qty > q or observed > q:
        reasons.add('ENTRY_TRADE_QUANTITY_CONFLICT')
    if qty < observed:
        reasons.add('ENTRY_TRADE_PAGE_INCOMPLETE')
    if status not in ('NEW','PARTIALLY_FILLED','FILLED','CANCELED','EXPIRED','EXPIRED_IN_MATCH','REJECTED') or (status == 'NEW' and observed != 0) or (status == 'FILLED' and observed != q) or (status == 'PARTIALLY_FILLED' and not 0 < observed < q) or (status == 'REJECTED' and observed != 0):
        reasons.add('ENTRY_FILL_STATUS_CONFLICT')
    terminal = status in ('FILLED','CANCELED','EXPIRED','EXPIRED_IN_MATCH','REJECTED')
    # A cumulative matching-engine receipt may prove quantity before a
    # complete trade page proves price/fees. Transfer its planned portion
    # into an explicitly unpriced filled liability, retaining the rest.
    # Never claim exact actual risk for the unpriced part or admit new risk.
    unpriced_qty = max(F(0), observed-qty)
    unpriced = budget * min(unpriced_qty, max(F(0), q-qty))/q
    filled += unpriced
    # Terminal remainder release requires a complete, consistent signed page.
    pending = F(0) if terminal and not reasons else budget*max(F(0),q-max(qty,observed))/q
    if set(fees)-{'USDT'}:
        reasons.add('ENTRY_TRADE_COMMISSION_ASSET_UNVALUED')
    if invalid:
        reasons.add('ENTRY_FILL_STOP_GEOMETRY_INVALID')
    priority = ('ENTRY_TRADE_ID_CONFLICT','ENTRY_TRADE_IDENTITY_UNPROVEN','ENTRY_TRADE_ROW_UNPROVEN',
                'ENTRY_TRADE_PAGE_MALFORMED','ENTRY_TRADE_QUANTITY_CONFLICT','ENTRY_FILL_STATUS_CONFLICT',
                'ENTRY_TRADE_PAGE_SATURATED','ENTRY_TRADE_PAGE_INCOMPLETE','ENTRY_TRADE_COMMISSION_ASSET_UNVALUED',
                'ENTRY_FILL_STOP_GEOMETRY_INVALID')
    return dict(qty=qty,pending=pending,filled=filled,actual=actual,total=pending+filled,
                commissions=fees,realized_pnl=pnl,geometry_invalid=invalid,
                blocker=next((x for x in priority if x in reasons),None),ids=sorted(known,key=int),
                observed_qty=observed,unpriced_qty=unpriced_qty,unpriced_commitment=unpriced,lots=lots)


def commitment_admission(money, equity):
    F = Fraction
    if equity <= 0: return 'QUOTE_RISK_LEDGER_EQUITY_UNKNOWN'
    if not money or any(x<=0 for x in money): return 'QUOTE_RISK_LEDGER_RESERVATION_UNKNOWN'
    if any(x > equity*F('0.0025') for x in money): return 'QUOTE_RISK_LEDGER_ENTRY_CAP'
    if sum(money) > equity*F('0.006'): return 'QUOTE_RISK_LEDGER_PORTFOLIO_CAP'
    return None


def classify_commitment_breach(before, equity_before, after, equity_after, event):
    F = Fraction
    if min(equity_before,equity_after)<=0: return 'DATA_RECONCILIATION_BREACH'
    if after <= equity_after*F('0.006'): return 'CLEAR'
    if event == 'ADMISSION': return 'ADMISSION_BREACH'
    if after > before and equity_after < equity_before: return 'MIXED_BREACH'
    if after > before and event == 'FILL': return 'EXECUTION_INDUCED_BREACH'
    if equity_after < equity_before and after <= before: return 'EQUITY_INDUCED_BREACH'
    return 'BREACH_PERSISTS' if before > equity_before*F('0.006') else 'ACCOUNTING_ERROR'


def exit_allocation_comparison(lots, closed, explicit=None):
    """Exact research comparison of attribution hypotheses, no release authority.

    Each lot is one immutable signed entry fill with homogeneous unit
    commitment, keyed by its already-validated owner/trade ID. Input order is
    the proposed chronological order. An explicit allocation is a hypothetical
    mapping, not proof of exchange attribution. Unknown allocation releases zero
    under the conservative research fence, not an approved production policy.
    """
    F = Fraction
    closed = F(closed)
    normalized = [(str(k), F(q), F(c)) for k, q, c in lots]
    if len({k for k, _, _ in normalized}) != len(normalized) or any(not k or q <= 0 or c < 0 for k,q,c in normalized):
        raise ValueError('invalid lot identity or amount')
    total_qty = sum((q for _,q,_ in normalized),F(0)); total = sum((c for _,_,c in normalized),F(0))
    if total_qty<=0 or not 0<=closed<=total_qty: raise ValueError('invalid close quantity')
    def release(sequence):
        remaining=closed; value=F(0)
        for _,q,c in sequence:
            take=min(remaining,q); value+=take*c/q; remaining-=take
        assert remaining==0
        return value
    low=release(sorted(normalized,key=lambda x:x[2]/x[1])); high=release(sorted(normalized,key=lambda x:x[2]/x[1],reverse=True))
    explicit_value=None
    if explicit is not None:
        amounts={str(k):F(v) for k,v in explicit.items()}; index={k:(q,c) for k,q,c in normalized}
        if set(amounts)-set(index) or any(v<0 or v>index[k][0] for k,v in amounts.items()) or sum(amounts.values(),F(0))!=closed:
            raise ValueError('allocation does not match the confirmed quantity')
        explicit_value=sum((v*index[k][1]/index[k][0] for k,v in amounts.items()),F(0))
    return dict(total=total,closed=closed,remaining_qty=total_qty-closed,min_release=low,max_release=high,
                fifo_release=release(normalized),lifo_release=release(reversed(normalized)),
                proportional_release=total*closed/total_qty,conservative_release=F(0),explicit_release=explicit_value)


def chronological_exit_bounds(events):
    """Research-only exact bounds with interleaved entry/exit and attributed exits.

    Input is a complete, already causally ordered single-owner chronology of
    immutable signed entry lots and confirmed closing quantities. Event IDs
    must be namespaced by the caller; equal duplicates are idempotent, conflicts
    reject. Same-timestamp order must have been established by the caller.
    Fixed per-unit commitments are additive; fees/funding/unknown obligations
    outside those immutable commitments are not valued by this function.
    This is not a release certificate or a production attribution policy.
    """
    F=Fraction; z=F(0); seen={}; ordered=[]; lots={}; reserved={}; total=z; quantity=z; closed=z
    def exact(v):
        if isinstance(v,(float,bool)): raise ValueError('inexact amount')
        return F(v)
    for kind,key,raw_qty,detail in events:
        q=exact(raw_qty)
        if not isinstance(key,str) or not key or q<=0: raise ValueError('invalid event identity or quantity')
        if kind=='ENTRY':
            value=exact(detail)
            if value<0: raise ValueError('negative commitment')
        elif kind=='EXIT':
            value=None if detail is None else {k:exact(v) for k,v in detail.items()}
            if value is not None and (any(v<0 for v in value.values()) or sum(value.values(),z)!=q): raise ValueError('invalid attributed quantity')
        else: raise ValueError('unknown event')
        record=(kind,q,value)
        if key in seen:
            if seen[key]!=record: raise ValueError('conflicting event ID')
            continue
        seen[key]=record;ordered.append((kind,key,q,value))
        if kind=='ENTRY':
            lots[key]=(q,value);reserved[key]=z;total+=value;quantity+=q
        else:
            closed+=q
            if closed>quantity: raise ValueError('close before available entry')
            if value is not None:
                for k,v in value.items():
                    if k not in lots: raise ValueError('attribution before entry')
                    reserved[k]+=v
                    if reserved[k]>lots[k][0]: raise ValueError('attribution exceeds lot')
    def extreme(reverse):
        free={}; held=dict(reserved); released=z
        for kind,key,q,value in ordered:
            if kind=='ENTRY': free[key]=q-held[key];continue
            if value is not None:
                for k,v in value.items():
                    held[k]-=v;released+=v*lots[k][1]/lots[k][0]
            else:
                left=q
                for k in sorted(free,key=lambda k:lots[k][1]/lots[k][0],reverse=reverse):
                    take=min(left,free[k]);free[k]-=take;left-=take;released+=take*lots[k][1]/lots[k][0]
                    if not left:break
                if left: raise ValueError('chronology incompatible with reserved attribution')
        return released
    low,high=extreme(False),extreme(True)
    return dict(total=total,remaining_qty=quantity-closed,min_release=low,max_release=high,
                min_remaining=total-high,max_remaining=total-low)
