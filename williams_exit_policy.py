"""Edition-specific, tightening-only Williams exits (no exchange mutations)."""
from decimal import Decimal, InvalidOperation
from math import isfinite
from numbers import Integral


def zone_trailing_activation(ind, side, opened_at=0):
    """NTD ch7 PDF91-96: AO+AC colours, independent of candle body colour.

    Detect an earlier fifth zone bar after an offline interval as well. The
    caller persists activation; a later grey/opposite zone does not reset it.
    """
    if not {"ao", "ac"}.issubset(ind.columns):
        return None
    streak = 0
    sign = 1 if side in {"BUY", "LONG"} else -1
    for i in range(1, len(ind)):
        a, b = ind.iloc[i-1], ind.iloc[i]
        stamp = b.get("open_time", ind.index[i])
        when = int(stamp.timestamp()*1000) if hasattr(stamp, "timestamp") else int(stamp or 0)
        if opened_at and when + 3_600_000 <= opened_at:
            streak = 0
            continue
        values = [float(a["ao"]), float(b["ao"]), float(a["ac"]), float(b["ac"])]
        good = all(isfinite(v) for v in values) and sign*(values[1]-values[0]) > 0 and sign*(values[3]-values[2]) > 0
        streak = streak + 1 if good else 0
        if streak == 5:
            return {"index": i, "bar_time_ms": when}
    return None



def tc2_exact_structural_stop(side, source_extreme, tick):
    """TC2 chapter 12 PDF165: EXACTLY one exchange tick beyond a real bar.

    Same contract as Android tc2ExactStructuralStop: the SOURCE candle
    extremum must already lie on the Binance PRICE_FILTER tick grid.
    No float divide/floor/ceil heuristics, implicit round-to-grid, or
    replacement order from invented off-grid source data.
    """
    if side not in {"LONG", "SHORT", "BUY", "SELL"}:
        return None
    try:
        if not all(isfinite(float(v)) and float(v) > 0 for v in (source_extreme, tick)):
            return None
        source = Decimal(str(source_extreme))
        step = Decimal(str(tick))
        if step <= 0 or source % step != 0:
            return None
        stop = source + (-step if side in {"LONG", "BUY"} else step)
        return float(stop) if stop > 0 and isfinite(float(stop)) else None
    except (InvalidOperation, ValueError, TypeError, OverflowError):
        return None


def plan_williams_stop(side, old_stop, entry, initial_stop, mark, tick, opened_at, bars,
                       *, window=5, fee_allowance=.0035, break_even=True, basis_priority="BAR_FIRST", include_fractal_time=False):
    """TC2 PDF158/163/165: verified 3/4/5-bar and confirmed fractal stops only.

    window=None selects only the confirmed-fractal component of this policy.
    Legacy keyword arguments remain accepted, but *never* authorize automatic
    1R/break-even. A favorable mark move without a book structure does nothing.
    """
    if side not in {"LONG", "SHORT", "BUY", "SELL"}:
        return None
    long = side in {"LONG", "BUY"}
    if not all(isfinite(v) and v > 0 for v in (old_stop, mark, tick)):
        return None
    if basis_priority not in ("BAR_FIRST", "FRACTAL_FIRST"):
        return None
    if window not in (None, 3, 4, 5) or not isfinite(fee_allowance) or fee_allowance < 0:
        return None
    if any(not all(isfinite(v) and v > 0 for v in (b.h, b.l)) or b.h < b.l for b in bars):
        return None
    if opened_at <= 0 or any(
        not isinstance(b.t, Integral) or int(b.t) < 0 or int(b.t) % 3_600_000
        for b in bars
    ) or any(b.t-a.t != 3_600_000 for a,b in zip(bars,bars[1:])):
        return None
    gap = max(2*tick, mark*.00025)
    proposals = []

    def offer(source_extreme, reason, fractal_at=None):
        price = tc2_exact_structural_stop(side, source_extreme, tick)
        if price is not None and (
            price > old_stop + tick*.5 and price+gap < mark if long
            else price < old_stop-tick*.5 and price-gap > mark
        ):
            proposals.append({"stop": price, "reason": reason, **({"fractal_at_ms": fractal_at} if include_fractal_time else {})})

    if window is not None and len(bars) >= window and (opened_at <= 0 or bars[-1].t + 3_600_000 > opened_at):
        offer(min(b.l for b in bars[-window:]) if long else max(b.h for b in bars[-window:]),
              f"TC2_LAST_{window}_CLOSED_BARS")
    for i in range(len(bars)-3, 1, -1):
        if bars[i].t < opened_at or opened_at <= 0:
            break
        extreme = bars[i].l if long else bars[i].h
        start = i
        value = lambda j: bars[j].l if long else bars[j].h
        if value(i+1) == extreme:
            continue
        count, j = 0, i-1
        while j >= 0 and count < 2:
            if value(j)==extreme:
                start=j
                count=0  # group ownership begins at its first equal extreme
            elif value(j)>extreme if long else value(j)<extreme:
                count+=1
            else:
                break
            j-=1
        if count<2 or bars[start].t < opened_at:
            continue
        if all((value(j)>extreme if long else value(j)<extreme) for j in (i+1,i+2)):
            before = len(proposals)
            offer(extreme,"CONFIRMED_H1_FRACTAL", int(bars[i].t))
            if len(proposals) > before:
                break
    # R95 research option only. Existing production callers retain BAR_FIRST.
    return max(proposals, key=lambda p: (p["stop"] if long else -p["stop"],
        basis_priority == "FRACTAL_FIRST" and p["reason"] == "CONFIRMED_H1_FRACTAL")) if proposals else None


# Research-only adaptive reviewer. Existing Python execution callers retain their
# original planner; this function is not an exchange/order authority.
_H1_MS = 3_600_000


def _verified_closed_review_bars(bars, duration, asof):
    closed = [b for b in bars if b.t <= asof-duration]
    if len(closed)<40 or asof-(closed[-1].t+duration)>=duration:
        return None
    if any(not isinstance(b.t, Integral) or b.t<0 or b.t%duration or
           not all(isfinite(x) for x in (b.o,b.h,b.l,b.c,b.v)) or
           min(b.o,b.l,b.c)<=0 or b.h<max(b.o,b.c,b.l) or b.l>min(b.o,b.c) or b.v<0
           for b in closed):
        return None
    if any(b.t-a.t!=duration for a,b in zip(closed,closed[1:])):
        return None
    return closed


def choose_tc2_adaptive_window_research(direction, opened_at, h1, h4):
    """Independent port of existing engineering chooser, not an author rule."""
    if len(h1)<12 or len(h4)<2 or direction not in ('LONG','SHORT') or opened_at<=0:
        return 5, 'CONTEXT_NOT_VERIFIED_KEEP_FIVE'
    h1=h1[-12:]; h4=h4[-2:]
    def valid(b):
        return b.t>0 and all(isfinite(x) for x in (b.o,b.h,b.l,b.c)) and b.o>0 and b.l>0 and b.h>=max(b.o,b.c,b.l) and b.l<=min(b.o,b.c)
    if any(not valid(b) for b in h1+h4) or any(b.t-a.t!=_H1_MS for a,b in zip(h1,h1[1:])) or h4[1].t-h4[0].t!=4*_H1_MS:
        return 5,'H1_H4_CONTINUITY_NOT_VERIFIED_KEEP_FIVE'
    if not 0<=h1[-1].t+_H1_MS-h4[-1].t-4*_H1_MS<4*_H1_MS:
        return 5,'LATEST_CLOSED_H4_NOT_ALIGNED_WITH_H1_KEEP_FIVE'
    ranges=sorted(b.h-b.l for b in h1); median=(ranges[5]+ranges[6])/2
    if not isfinite(median) or median<=0: return 5,'H1_MEDIAN_RANGE_UNKNOWN_KEEP_FIVE'
    a,b=h4;long=direction=='LONG'
    aligned=b.l>a.l and b.h>=a.h and b.c>a.c if long else b.h<a.h and b.l<=a.l and b.c<a.c
    recent=h1[-5:];run=1
    for a,b in zip(reversed(recent[:-1]),reversed(recent[1:])):
        if not (b.c>a.c and b.l>a.l and b.h>a.h if long else b.c<a.c and b.h<a.h and b.l<a.l): break
        run+=1
    norm=(recent[-1].c-recent[-3].c if long else recent[-3].c-recent[-1].c)/median
    post=sum(b.t>=opened_at for b in recent)
    if not aligned:return 5,'H4_NOT_ALIGNED_PREFER_WIDER_FIVE'
    if run>=3 and norm>=1.25 and post>=3:return 3,'STRONG_ORDERLY_H1_H4_IMPULSE_USE_THREE'
    if run>=2 and norm>=.60 and post>=4:return 4,'MODERATE_ORDERLY_H1_H4_IMPULSE_USE_FOUR'
    return 5,'UNCONFIRMED_OR_CORRECTING_MOMENTUM_KEEP_FIVE'


def review_tc2_stop_research(direction,old_stop,entry,initial_stop,mark,tick,opened_at,asof,h1,h4,*,basis_priority='FRACTAL_FIRST',fee=.0035,campaign_qty=None):
    """Frozen-state review; earliest post-entry close is a lower bound, not a future authorization."""
    result=dict(window=None,choice=None,candidate=None,blocker=None,known_at=None,earliest=None)
    def refuse(reason):
        result['blocker']=reason;return result
    if direction not in ('LONG','SHORT') or opened_at<=0 or asof<=0 or not all(isfinite(x) and x>0 for x in (old_stop,entry,mark,tick)) or not isfinite(fee) or not 0<=fee<=.1:
        return refuse('INVALID_STOP_REVIEW_INPUT')
    if campaign_qty is not None and (not isfinite(campaign_qty) or campaign_qty<=0):return refuse('INVALID_EXCHANGE_CAMPAIGN_QUANTITY')
    h1=_verified_closed_review_bars(h1,_H1_MS,asof)
    if h1 is None:return refuse('CLOSED_H1_HISTORY_NOT_VERIFIED')
    h4=_verified_closed_review_bars(h4,4*_H1_MS,asof)
    if h4 is None:return refuse('CLOSED_H4_HISTORY_NOT_VERIFIED')
    window,choice=choose_tc2_adaptive_window_research(direction,opened_at,h1,h4)
    result.update(window=window,choice=choice)
    candidate=plan_williams_stop(direction,old_stop,entry,initial_stop,mark,tick,opened_at,h1,window=window,fee_allowance=fee,basis_priority=basis_priority,include_fractal_time=True)
    if candidate is None:return refuse('NO_NEW_CONFIRMED_H1_PROTECTION_STRUCTURE')
    bar=candidate['reason'].startswith('TC2_LAST_');pivot=candidate['fractal_at_ms'];known=pivot+3*_H1_MS if pivot is not None else h1[-1].t+_H1_MS
    earliest=((opened_at+_H1_MS-1)//_H1_MS+window)*_H1_MS if bar else known
    result.update(candidate=candidate,known_at=known,earliest=earliest)
    if bar and not all(b.t>=opened_at for b in h1[-window:]):return refuse('FIVE_CLOSED_H1_BARS_AFTER_ENTRY_NOT_YET_AVAILABLE' if window==5 else f'SELECTED_{window}_CLOSED_H1_BARS_AFTER_ENTRY_NOT_YET_AVAILABLE')
    long=direction=='LONG';a,b=h4[-2:];adverse=b.l<a.l and b.c<a.c if long else b.h>a.h and b.c>a.c
    if bar and adverse:return refuse('H4_CORRECTION_CAUTION_RETAIN_EXCHANGE_STOP')
    last5=h1[-5:];ranges=sorted(b.h-b.l for b in h1[-12:]);med=(ranges[5]+ranges[6])/2
    gap=max(2*tick,med*(1.1 if bar else .5));distance=mark-candidate['stop'] if long else candidate['stop']-mark
    if not isfinite(med) or med<=0 or distance<=gap:return refuse('CANDIDATE_STOP_INSIDE_H1_PRICE_NOISE')
    recent=last5[-1];previous=last5[:-1];range_=recent.h-recent.l;loc=min(1.,max(0.,(recent.c-recent.l)/range_)) if range_>0 else .5
    fresh=recent.l<min(b.l for b in previous) if long else recent.h>max(b.h for b in previous)
    shock=fresh and range_/med>=1.5 and (loc<=.25 if long else loc>=.75)
    if bar and shock:return refuse('UNCONFIRMED_H1_COUNTER_IMPULSE_RETAIN_SIGNED_STOP')
    med_close=sorted(b.c for b in last5)[2];last=last5[-1].c;prior=last5[-2].c
    if bar and (last<=med_close and last<prior if long else last>=med_close and last>prior):return refuse('H1_ADVERSE_FIVE_BAR_CORRECTION_RETAIN_SIGNED_STOP')
    sign=1 if long else -1
    if sign*(candidate['stop']-entry)-entry*fee+1e-12<sign*(old_stop-entry)-entry*fee:return refuse('STOP_MUST_NEVER_WIDEN_TOTAL_CAMPAIGN_RISK')
    return result
