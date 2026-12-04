"""Exercise the real runtime/client/barrier/SQLite chain against a local exchange model."""
import time

import pytest

from campaign_model import SignalRole, SignalSpec, SignalType
from futures_williams_runtime import FuturesCandidate, FuturesWilliamsRuntime
from binance_client import BinanceAPIError


@pytest.fixture(autouse=True)
def isolate_source_for_legacy_transport_fixtures(monkeypatch, request):
    # This file's original cases intentionally supply synthetic SignalSpec
    # objects to exercise transport, margin and recovery, not market analysis.
    # R48 source-gate tests below opt out and use genuine raw candle evidence.
    if request.node.name.startswith("test_r48_real_source_"):
        return
    monkeypatch.setattr(FuturesWilliamsRuntime, "_revalidate_tc2_signal",
        lambda self, owner, intent: {"closed_at_ms":
            int(time.time()*1000+getattr(self.client,"time_offset_ms",0))//3_600_000*3_600_000})


class DemoExchangeModel:
    def __init__(self, symbol="BTCUSDT"):
        self.symbol = symbol
        self.price = 100.0
        self.amount = 0.0
        self.entry_price = 0.0
        self.algos = {}
        self.orders = {}
        self.calls = []
        self.cancel_fill = False
        self.protection_failure = False
        self.leverage = 2
        self.bad_leverage_confirmation = False
        self.bad_brackets = False
        self.liquidation_price = "MODEL"
        self.close_fraction = 1.0
        self.close_status = "FILLED"
        self.market_add_timeout_after_fill = False
        self.market_close_timeout_after_fill=False
        self.account_transform = lambda account:account

    def request(self, method, path, params=None, signed=False):
        p = params or {}
        self.calls.append((method, path, dict(p)))
        if path.endswith("exchangeInfo"):
            return {"symbols": [{"symbol": self.symbol, "filters": [
                {"filterType": "PRICE_FILTER", "tickSize": "0.1"},
                {"filterType": "LOT_SIZE", "stepSize": "0.001", "minQty": "0.001", "maxQty": "1000"},
                {"filterType": "MARKET_LOT_SIZE", "stepSize": "0.001", "minQty": "0.001", "maxQty": "1000"},
            ]}]}
        if path.endswith("leverageBracket"):
            return {} if self.bad_brackets else {"symbol": self.symbol, "brackets": [
                {"notionalFloor": 0, "notionalCap": 1000000, "initialLeverage": 125, "maintMarginRatio": 0.005}
            ]}
        if path.endswith("symbolConfig"):
            return [{"symbol": self.symbol, "marginType": "ISOLATED", "leverage": self.leverage,
                     "maxNotionalValue": "1000000"}]
        if path.endswith("leverage"):
            self.leverage = p["leverage"]
            return {"code": 200} if self.bad_leverage_confirmation else {
                "symbol": p["symbol"], "leverage": self.leverage, "maxNotionalValue": "1000000"
            }
        if path.endswith("marginType"):
            return {"code": 200}
        if path.endswith("premiumIndex"):
            return {"symbol":self.symbol,"markPrice":str(self.price)}
        if path.endswith("bookTicker"):
            return {"symbol":self.symbol,"bidPrice":str(self.price),"askPrice":str(self.price)}
        if path.endswith("ticker/price"):
            return {"symbol": self.symbol, "price": str(self.price)}
        if path == "/fapi/v3/balance":
            assert method=="GET" and signed is True
            return [{"accountAlias":"MODEL_ACCOUNT","asset":"USDT","balance":"10000"}]
        if path.endswith("/account"):
            margin = str(abs(self.amount) * self.price / self.leverage)
            positions = [] if not self.amount else [{"symbol":self.symbol, "positionSide":"BOTH",
                "positionAmt":str(self.amount), "initialMargin":margin, "isolatedWallet":margin,
                "isolatedMargin":margin, "updateTime":100}]
            return self.account_transform({"canTrade": True, "multiAssetsMargin": False, "dualSidePosition": False,
                "totalWalletBalance": "10000", "totalMarginBalance":"10000",
                "totalUnrealizedProfit": "0", "availableBalance": "10000", "totalInitialMargin":margin,
                "totalPositionInitialMargin":margin, "totalOpenOrderInitialMargin":"0", "positions":positions,
                "assets":[{"asset":"USDT", "walletBalance":"10000", "initialMargin":margin,
                           "positionInitialMargin":margin, "openOrderInitialMargin":"0"}]})
        if path.endswith("accountConfig"):
            return {"canTrade":True, "dualSidePosition":False, "multiAssetsMargin":False}
        if path.endswith("positionRisk"):
            return [{"symbol": self.symbol, "positionAmt": str(self.amount), "entryPrice": str(self.entry_price),
                     "liquidationPrice": self.liquidation_price if self.liquidation_price != "MODEL" else ("50" if self.amount > 0 else "200"), "positionSide": "BOTH",
                     "leverage": str(self.leverage), "marginType": "isolated"}]
        if path.endswith("openOrders") or path.endswith("allOrders"):
            return list(self.orders.values()) if path.endswith("allOrders") else [dict(row,price=row.get("price","0"))
                for row in self.orders.values() if row["status"] in {"NEW","PARTIALLY_FILLED"}]
        if path.endswith("openAlgoOrders") or path.endswith("allAlgoOrders"):
            return [dict(row,positionSide=row.get("positionSide","BOTH"),reduceOnly=row.get("reduceOnly",False),
                         closePosition=row.get("closePosition",False),workingType=row.get("workingType","MARK_PRICE"),
                         priceProtect=row.get("priceProtect",False)) for row in self.algos.values()
                    if path.endswith("allAlgoOrders") or row["algoStatus"] == "NEW"]
        if path.endswith("algoOrder"):
            if method == "POST":
                if p.get("closePosition") and self.protection_failure:
                    raise BinanceAPIError("simulated protection rejection", payload={"code": -2015})
                aid = len(self.algos) + 1
                row = {**p, "algoId": aid, "orderType": p["type"], "algoStatus": "NEW", "actualOrderId": "",
                       "positionSide": p.get("positionSide", "BOTH"),
                       "workingType": p.get("workingType", "MARK_PRICE"),
                       "priceProtect": p.get("priceProtect", False),
                       "closePosition": p.get("closePosition", False)}
                self.algos[aid] = row
                return dict(row)
            row = (self.algos[int(p["algoId"])] if "algoId" in p else
                   next(row for row in self.algos.values() if row["clientAlgoId"] == p["clientAlgoId"]))
            if method == "DELETE":
                if self.cancel_fill and not row.get("closePosition"):
                    self.fill_entry()
                else:
                    row["algoStatus"] = "CANCELED"
            return dict(row,positionSide=row.get("positionSide","BOTH"),
                        workingType=row.get("workingType","MARK_PRICE"),
                        priceProtect=row.get("priceProtect",False),
                        closePosition=row.get("closePosition",False),
                        reduceOnly=row.get("reduceOnly",False))
        if path.endswith("/order"):
            if method == "POST":
                oid = len(self.orders) + 100
                if p.get("reduceOnly")!="true":
                    assert p["type"]=="MARKET"
                    assert self.amount==0 or p["side"]==("BUY" if self.amount>0 else "SELL")
                    quantity=float(p["quantity"]);old=abs(self.amount)
                    self.entry_price=(self.entry_price*old+self.price*quantity)/(old+quantity)
                    self.amount+=(quantity if p["side"]=="BUY" else -quantity)
                    self.orders[oid]={**p,"orderId":oid,"clientOrderId":p["newClientOrderId"],"status":"FILLED",
                        "executedQty":str(quantity),"origQty":str(quantity),"avgPrice":str(self.price)}
                    if self.market_add_timeout_after_fill:
                        raise BinanceAPIError("simulated response lost AFTER the MARKET fill")
                    return dict(self.orders[oid])
                quantity = float(p["quantity"])
                assert quantity<=abs(self.amount)
                assert p["reduceOnly"] == "true"
                assert p["side"] == ("SELL" if self.amount > 0 else "BUY")
                from decimal import Decimal
                self.amount=float(Decimal(str(self.amount))-Decimal(str(quantity))*Decimal(str(self.close_fraction))*(1 if self.amount>0 else -1))
                self.orders[oid] = {**p, "orderId": oid, "clientOrderId": p["newClientOrderId"], "status": "FILLED",
                                    "executedQty": str(quantity * self.close_fraction), "origQty": str(quantity), "avgPrice": str(self.price)}
                self.orders[oid]["status"] = self.close_status
                if self.market_close_timeout_after_fill:raise BinanceAPIError("simulated reply lost AFTER reduction fill")
                return dict(self.orders[oid])
            row = self.orders[int(p["orderId"])] if "orderId" in p else next(
                row for row in self.orders.values() if row.get("clientOrderId") == p["origClientOrderId"])
            if method == "DELETE" and row["status"] == "PARTIALLY_FILLED":
                row["status"] = "FILLED"
                row["executedQty"] = row["origQty"]
                self.amount = float(row["origQty"]) * (1 if row["side"] == "BUY" else -1)
            return dict(row)
        if path.endswith("/income"):
            # Transport fixture models no fees, funding or external flows.
            return []
        if path.endswith("userTrades"):
            if "orderId" not in p:
                # Midnight reconstruction in this fixture begins before its first fill.
                if self.orders and p.get("symbol") == self.symbol:
                    raise AssertionError("Transport fixture has no complete historical fill ledger")
                return []
            row = self.orders[int(p["orderId"])]
            qty=float(row["executedQty"]);price=float(row["avgPrice"])
            pnl=qty*(price-self.entry_price)*(1 if row["side"]=="SELL" else -1) if row.get("reduceOnly")=="true" else 0
            return [{"id":int(p["orderId"])*100+1,"orderId":int(p["orderId"]),"symbol":self.symbol,
                "side":row["side"],"positionSide":"BOTH","time":1700000000000+int(p["orderId"]),
                "qty":row["executedQty"],"price":row["avgPrice"],"commission":"0",
                "commissionAsset":"USDT","realizedPnl":str(pnl)}]
        raise AssertionError((method, path, p))

    def fill_entry(self, fraction=1.0):
        row = next(row for row in self.algos.values() if not row.get("closePosition"))
        oid = 42
        self.entry_price = float(row["triggerPrice"])
        quantity = float(row["quantity"])
        self.amount = quantity * fraction * (1 if row["side"] == "BUY" else -1)
        row.update(algoStatus="FINISHED", actualOrderId=str(oid))
        self.orders[oid] = {"orderId": oid, "symbol": self.symbol, "side": row["side"],
                            "clientOrderId":"actual-child-"+str(oid),"reduceOnly":False,"positionSide":"BOTH",
                            "status": "FILLED" if fraction == 1 else "PARTIALLY_FILLED",
                            "origQty": str(quantity), "executedQty": str(quantity * fraction), "avgPrice": str(self.entry_price)}

    def fill_addition(self,client_id,fraction=1.0):
        from decimal import Decimal
        row=next(row for row in self.algos.values() if row.get("clientAlgoId")==client_id)
        old=abs(self.amount);quantity=float(row["quantity"])*fraction;price=float(row["triggerPrice"])
        self.entry_price=(self.entry_price*old+price*quantity)/(old+quantity)
        self.amount=float(Decimal(str(self.amount))+Decimal(str(quantity))*(1 if self.amount>0 else -1))
        self.price=price+(1 if self.amount>0 else -1)
        oid=max([42,*self.orders])+1
        row.update(algoStatus="FINISHED",actualOrderId=str(oid))
        self.orders[oid]={"orderId":oid,"symbol":self.symbol,"side":row["side"],"status":"FILLED" if fraction==1 else "CANCELED",
            "clientOrderId":"actual-child-"+str(oid),"reduceOnly":False,"positionSide":"BOTH",
            "origQty":str(row["quantity"]),"executedQty":str(quantity),"avgPrice":str(price)}


@pytest.fixture
def armed_runtime(monkeypatch, tmp_path, request):
    option=getattr(request,"param","BUY")
    side=option["side"] if isinstance(option,dict) else option
    profile=option.get("profile","TC2_THREE_WISE_MEN") if isinstance(option,dict) else "TC2_THREE_WISE_MEN"
    monkeypatch.setenv("WILLIAMS_DB_PATH", str(tmp_path / "deep-lifecycle.sqlite3"))
    monkeypatch.setenv("DRY_RUN", "false")
    monkeypatch.setenv("FUTURES_LEVERAGE", "2")
    monkeypatch.setenv("FUTURES_SYMBOL_LEVERAGES", "")
    monkeypatch.setenv("WILLIAMS_SIGNAL_PROFILE",profile)
    bot = FuturesWilliamsRuntime("test-key", "test-secret", testnet=True)
    symbol=option.get("legacy_symbol","BTCUSDT") if isinstance(option,dict) else "BTCUSDT"
    exchange = DemoExchangeModel(symbol)
    monkeypatch.setattr(bot.client, "_request", exchange.request)
    now = int(time.time() * 1000)
    signal = SignalSpec.new(symbol=symbol, side=side, signal_type=SignalType.FRACTAL if profile=="NTD_FIVE_DIMENSIONS" else SignalType.REVERSAL, role=SignalRole.ENTRY,
        timeframe="1h", signal_bar_time_ms=now - (7_200_000 if profile=="NTD_FIVE_DIMENSIONS" else 1000), trigger_price=101 if side == "BUY" else 99,
        protective_reference=95 if side == "BUY" else 105, expires_at_ms=now + 3600000,strategy_profile=profile,
        setup_context={"h1_closed_at_ms":now-1000, **({"ntd_initial":{"eligible":True,"sleep_at_ms":now-10*3600000,"reason":"FIXTURE_OBSERVED_SLEEP"}} if profile=="NTD_FIVE_DIMENSIONS" else {})})
    candidate = FuturesCandidate(symbol, "LONG" if side == "BUY" else "SHORT", signal, (signal,), 0.01, 0.001, True, 90)
    # This old NTD transport suite models a LEGACY already-owned NTD
    # campaign. Production now permits NEW risk only for TC2. Narrowly
    # override the release *admission* gate in this offline exchange simulator
    # so the historical NTD fill/restart/protection failure paths stay tested.
    # monkeypatch is reverted after EACH test. Real production never bypasses
    # new_exposure_blocker and has a separate fail-closed regression test.
    if profile=="NTD_FIVE_DIMENSIONS":
        import futures_williams_runtime as runtime_module
        production_policy = runtime_module.new_exposure_blocker
        monkeypatch.setattr(runtime_module, "new_exposure_blocker",
            lambda source: None if source=="NTD_FIVE_DIMENSIONS" else production_policy(source))
        monkeypatch.setattr(bot,"_revalidate_ntd_signal",lambda campaign,intent:None)
    if isinstance(option,dict) and option.get("course_units"):
        # Book-proportion tests need an initial quantity divisible by the
        # actual unit grid. Other transport tests keep their original sizing.
        from decimal import Decimal
        size=bot._size_from_risk
        def size_in_course_units(*args,**kwargs):
            qty,risk,notional=size(*args,**kwargs)
            grid=Decimal("0.001")*option["course_units"]
            admitted=float(Decimal(str(qty))//grid*grid)
            return admitted,risk*admitted/qty,notional*admitted/qty
        monkeypatch.setattr(bot,"_size_from_risk",size_in_course_units)
    # Model a durable intent admitted by the PRE-upgrade fifteen-symbol policy.
    # Restore the CURRENT release admission before any test/recovery executes.
    with monkeypatch.context() as old_admission:
        if symbol != "BTCUSDT":
            import futures_williams_runtime as runtime_module
            import binance_futures_client as client_module
            old_admission.setattr(runtime_module,"new_risk_symbol_blocker",lambda symbol:None)
            old_admission.setattr(client_module,"new_risk_symbol_blocker",lambda symbol:None)
        armed=bot._arm_entry(candidate)
    trace=bot.db.conn.execute("SELECT raw_json FROM events WHERE event='decision_trace_execution' ORDER BY id DESC LIMIT 1").fetchone()
    assert trace and '"stage": "_arm_entry"' in trace[0]
    assert "test-secret" not in trace[0]
    bot.preflight_report = {"ready": True}
    bot.recovered = True
    try:
        yield bot, exchange, armed
    finally:
        bot.client.session.close()
        bot.db.conn.close()


@pytest.mark.parametrize("side", ["BUY", "SELL"])
def test_ntd_production_entry_is_observer_only_before_any_exchange_mutation(monkeypatch, tmp_path, side):
    """The simulator above does not grant NTD new-risk permission in production."""
    monkeypatch.setenv("WILLIAMS_DB_PATH", str(tmp_path / "observer-only.sqlite3"))
    monkeypatch.setenv("DRY_RUN", "false")
    monkeypatch.setenv("FUTURES_LEVERAGE", "2")
    monkeypatch.setenv("FUTURES_SYMBOL_LEVERAGES", "")
    monkeypatch.setenv("WILLIAMS_SIGNAL_PROFILE", "NTD_FIVE_DIMENSIONS")
    bot = FuturesWilliamsRuntime("test-key", "test-secret", testnet=True)
    exchange = DemoExchangeModel()
    monkeypatch.setattr(bot.client, "_request", exchange.request)
    now = int(time.time() * 1000)
    signal = SignalSpec.new(
        symbol="BTCUSDT", side=side, signal_type=SignalType.FRACTAL,
        role=SignalRole.ENTRY, timeframe="1h",
        signal_bar_time_ms=now-7_200_000,
        trigger_price=101 if side=="BUY" else 99,
        protective_reference=95 if side=="BUY" else 105,
        expires_at_ms=now+3_600_000,
        strategy_profile="NTD_FIVE_DIMENSIONS",
        setup_context={"ntd_initial":{"eligible":True,"sleep_at_ms":now-36_000_000}}
    )
    candidate = FuturesCandidate(
        "BTCUSDT", "LONG" if side=="BUY" else "SHORT",
        signal, (signal,), 0.01, 0.001, True, 90
    )
    try:
        with pytest.raises(RuntimeError, match="WILLIAMS_SOURCE_OBSERVATION_ONLY"):
            bot._arm_entry(candidate)
        assert not [call for call in exchange.calls
                    if call[0] in ("POST", "DELETE")]
    finally:
        bot.client.session.close()
        bot.db.conn.close()


@pytest.mark.parametrize("armed_runtime", ["BUY", "SELL"], indirect=True)
@pytest.mark.parametrize("price", ["0", "NaN", None, "malformed"])
def test_unknown_liquidation_protects_the_fill_without_automatic_flatten(armed_runtime, price):
    bot, exchange, armed = armed_runtime
    exchange.fill_entry()
    exchange.liquidation_price = price
    bot._reconcile_pending()
    assert not any(method == "POST" and path.endswith("/order") for method, path, _ in exchange.calls)
    assert any(row.get("closePosition") == "true" and row["algoStatus"] == "NEW" for row in exchange.algos.values())
    assert not bot._pending_entries()
    assert bot.state("BTCUSDT") == "RECONCILE_REQUIRED"
    exchange.liquidation_price = "MODEL"
    assert bot.recover()["ok"]
    assert bot.state("BTCUSDT") == "OPEN"


@pytest.mark.parametrize("armed_runtime", [
    {"side": side, "legacy_symbol": symbol}
    for side in ("BUY", "SELL")
    for symbol in ("SUIUSDT", "NEARUSDT", "DOTUSDT", "TRXUSDT", "BCHUSDT")
], indirect=True)
@pytest.mark.parametrize("mode", ["UNFILLED", "PARTIAL", "TRIGGERING", "UNKNOWN"])
def test_restored_symbol_admission_retains_every_preupgrade_pending_liability_and_its_protection(armed_runtime, monkeypatch, mode):
    bot, exchange, armed = armed_runtime
    symbol = exchange.symbol
    cid = armed["client_order_id"]
    initial = bot.engine.load_campaign(armed["campaign_id"])
    if mode == "PARTIAL":
        exchange.fill_entry(fraction=.5)
    elif mode == "TRIGGERING":
        exchange.algos[1]["algoStatus"] = "TRIGGERING"
    if mode == "UNKNOWN":
        with monkeypatch.context() as lost_reply:
            def unknown(*args, **kwargs):
                raise BinanceAPIError("modeled unknown signed observation", unknown_execution=True)
            lost_reply.setattr(bot.client, "get_order", unknown)
            bot._reconcile_pending()
        assert (symbol, cid) in bot._pending_entries()
        assert bot.state(symbol) == "RECONCILE_REQUIRED"
    else:
        bot._reconcile_pending()
    if mode in {"UNFILLED", "TRIGGERING"}:
        assert (symbol, cid) in bot._pending_entries()
        retained = bot.engine.load_campaign(initial.campaign_id)
        assert retained.tags["pending_order_client_id"] == cid
        assert retained.capital_reserved_quote == initial.capital_reserved_quote
    # Recovered full/partial fills MUST obtain an owned protective STOP;
    # an unfilled or unknown old intent is never rearmed under a new id.
    if mode != "PARTIAL":
        exchange.fill_entry()
    assert bot.recover()["ok"]
    owner = bot.engine.load_campaign(initial.campaign_id)
    assert abs(owner.position_qty) == pytest.approx(abs(exchange.amount))
    assert owner.state.value == "OPEN_INITIAL"
    assert bot.state(symbol) == "OPEN"
    assert any(r.get("symbol") == symbol and r.get("closePosition") == "true"
               and r["algoStatus"] == "NEW" for r in exchange.algos.values())
    assert sum(m == "POST" and p.endswith("algoOrder") and not data.get("closePosition")
               for m, p, data in exchange.calls) == 1
    # The five symbols are now permitted by the symbol gate, but this bare
    # object is not an authenticated NEW H1 TC2 signal. No order may be placed.
    with pytest.raises(RuntimeError, match="FUTURES_ADD_ON_SIGNAL_UNVERIFIED"):
        bot._arm_add_on(owner, type("Signal", (), {"symbol": symbol})())
    assert sum(m == "POST" and p.endswith("algoOrder") and not data.get("closePosition")
               for m, p, data in exchange.calls) == 1


@pytest.mark.parametrize("armed_runtime",[{"side":"BUY","course_units":3},{"side":"SELL","course_units":3}],indirect=True)
@pytest.mark.parametrize("mode",["FULL","PARTIAL_CANCELED","OBSERVATION_LOST","RECEIPT_OBSERVATION_LOST"])
def test_course_initial_unit_is_minted_only_from_the_exact_signed_fill_and_survives_restart(armed_runtime,monkeypatch,mode):
    from williams_course_quantity import course_initial_quantity
    bot,exchange,armed=armed_runtime
    campaign=bot.engine.load_campaign(armed["campaign_id"])
    proposal=course_initial_quantity(str(armed["quantity"]),"0.001")
    assert proposal["quantity"]==str(armed["quantity"])
    # Arrange a legacy Course intent, without enabling new Course exposure.
    # Its wave/source admission is intentionally outside this fill-ledger test.
    campaign.tags.update(strategy_profile="COURSE_PROFITUNITY",course_initial_quantity=proposal,
        course_plan={"stage":"W1","origin_at":10,"unit_is_actual":False})
    bot.db.save_campaign(campaign)
    exchange.fill_entry(fraction=.5 if mode=="PARTIAL_CANCELED" else 1)
    if mode=="PARTIAL_CANCELED":exchange.orders[42]["status"]="CANCELED"
    if mode=="OBSERVATION_LOST":
        query=bot.client.get_order;calls=[]
        def lose_one_query(*a,**k):
            calls.append(1)
            if len(calls)==1:raise BinanceAPIError("modeled lost signed observation")
            return query(*a,**k)
        monkeypatch.setattr(bot.client,"get_order",lose_one_query)
        bot._reconcile_pending()
    if mode=="RECEIPT_OBSERVATION_LOST":
        query=bot.client.get_order;lost=[]
        def lose_receipt_query(*a,**k):
            # Target the receipt read after the real protective order exists.
            if str(k.get("order_id"))=="42" and not lost and any(r.get("closePosition")=="true" and r["algoStatus"]=="NEW" for r in exchange.algos.values()):
                lost.append(1);raise BinanceAPIError("modeled lost receipt observation")
            return query(*a,**k)
        monkeypatch.setattr(bot.client,"get_order",lose_receipt_query)
    bot._reconcile_pending()
    owner=bot.engine.load_campaign(campaign.campaign_id)
    assert any(r.get("closePosition")=="true" and r["algoStatus"]=="NEW" for r in exchange.algos.values())
    initial_posts=sum(m=="POST" and p.endswith("algoOrder") and not data.get("closePosition") for m,p,data in exchange.calls)
    assert initial_posts==1
    if mode=="RECEIPT_OBSERVATION_LOST":
        assert not owner.tags["course_plan"].get("unit_is_actual")
        assert owner.tags["course_quantity_blocker"]=="COURSE_SIGNED_STAGE_FILL_UNAVAILABLE"
        assert bot.recover()["ok"]
        owner=bot.engine.load_campaign(campaign.campaign_id)
    if mode=="PARTIAL_CANCELED":
        assert not owner.tags["course_plan"].get("unit_is_actual")
        assert owner.tags["course_quantity_blocker"]=="COURSE_STAGE_REQUIRES_FULL_TERMINAL_FILL"
        assert not owner.tags.get("course_stage_fills")
    else:
        assert owner.tags["course_plan"]["unit_quantity"]==proposal["unit_quantity"]
        assert owner.tags["course_plan"]["unit_basis"]=="CONFIRMED_INITIAL_FILL"
        assert len(owner.tags["course_stage_fills"])==1
    assert bot.recover()["ok"]
    restarted=bot.engine.load_campaign(campaign.campaign_id)
    assert restarted.tags["course_plan"]==owner.tags["course_plan"]
    assert restarted.tags.get("course_stage_fills")==owner.tags.get("course_stage_fills")
    assert sum(m=="POST" and p.endswith("algoOrder") and not data.get("closePosition") for m,p,data in exchange.calls)==1


@pytest.mark.parametrize("armed_runtime", ["BUY", "SELL"], indirect=True)
def test_unknown_liquidation_during_recovery_retains_existing_protection(armed_runtime):
    bot, exchange, armed = armed_runtime
    exchange.fill_entry()
    bot._reconcile_pending()
    stop = exchange.algos[2]
    exchange.liquidation_price = "0"
    assert not bot.recover()["ok"]
    assert exchange.amount != 0 and stop["algoStatus"] == "NEW"
    assert not any(method == "POST" and path.endswith("/order") for method, path, _ in exchange.calls)


def test_scanner_failure_does_not_skip_position_ownership_reconciliation(armed_runtime):
    bot, exchange, armed = armed_runtime
    exchange.fill_entry()
    bot._reconcile_pending()
    bot.preflight_report = {"ready": True}
    bot.recovered = True
    exchange.amount *= 2
    bot.scanner.scan = lambda: []
    bot.scanner.last_scan_status = {"state": "FAILED", "reason": "model market outage"}
    assert bot.process() == []
    assert bot.state("BTCUSDT") == "RECONCILE_REQUIRED"


def test_tc2_pending_entry_is_not_cancelled_by_six_hour_age_alone(armed_runtime,monkeypatch):
    bot,exchange,_=armed_runtime
    campaign=bot._active_campaign("BTCUSDT")
    observed=time.time()
    pending=campaign.tags["pending_signal"]["signal"]
    pending["expires_at_ms"]=0
    pending.setdefault("setup_context",{})["h1_closed_at_ms"]=int((observed+6*3600)*1000)-1_000
    bot.db.save_campaign(campaign)
    monkeypatch.setattr(time,"time",lambda:observed+6*3600)
    bot._reconcile_pending()
    assert bot._pending_entries()
    assert not any(method=="DELETE" and path.endswith("algoOrder") for method,path,_ in exchange.calls)
    assert bot.db.campaign_risk_reserved_quote()>0


def test_five_bar_protection_still_moves_when_scanner_is_unavailable(armed_runtime,monkeypatch):
    import pandas as pd
    bot,exchange,_=armed_runtime
    exchange.fill_entry()
    bot._reconcile_pending()
    observed=time.time()+2*3600
    monkeypatch.setattr(time,"time",lambda:observed)
    end=pd.Timestamp(observed,unit="s",tz="UTC").floor("h")-pd.Timedelta(hours=1)
    prices=[97+i*.1 for i in range(80)]
    frame=pd.DataFrame({"open":prices,"high":[p+1 for p in prices],"low":[p-1 for p in prices],
                        "close":prices,"volume":[1000]*80},index=pd.date_range(end=end,periods=80,freq="h"))
    monkeypatch.setattr("futures_williams_runtime.fetch_klines",lambda *a,**k:frame)
    exchange.price=110
    bot.scanner.scan=lambda:[]
    bot.scanner.last_scan_status={"state":"FAILED","reason":"model outage"}
    assert bot.process()==[]
    assert bot._active_campaign("BTCUSDT").current_stop_price>95
    assert exchange.algos[2]["algoStatus"]=="CANCELED"
    assert any(o.get("closePosition")=="true" and o["algoStatus"]=="NEW" for o in exchange.algos.values())
    assert not any(method=="POST" and path.endswith("/order") for method,path,_ in exchange.calls)


def test_ntd_close_event_cannot_accidentally_be_sent_as_a_tc2_stop_order(armed_runtime):
    bot,exchange,_=armed_runtime
    campaign=bot._active_campaign("BTCUSDT")
    signal=SignalSpec.new(symbol="BTCUSDT",side="BUY",signal_type=SignalType.ZONE_ADD_ON,
        role=SignalRole.ADD_ON,timeframe="1h",signal_bar_time_ms=int(time.time()*1000),
        trigger_price=100,protective_reference=95,execution_semantics="MARKET_ON_CLOSE")
    before=len(exchange.calls)
    with pytest.raises(RuntimeError,match="execution semantics"):
        bot._arm_add_on(campaign,signal)
    assert len(exchange.calls)==before


def test_expired_in_match_entry_retires_pending_reservation(armed_runtime):
    bot, exchange, armed = armed_runtime
    exchange.algos[1]["algoStatus"] = "EXPIRED_IN_MATCH"
    bot._reconcile_pending()
    assert not bot._pending_entries()
    assert bot.state("BTCUSDT") == "FLAT"
    assert bot.db.campaign_risk_reserved_quote() == 0


def test_emergency_cancel_resolves_an_entry_fill_racing_cancellation(armed_runtime):
    bot, exchange, armed = armed_runtime
    bot.db.state_set("kill_switch_latched", "true")
    exchange.cancel_fill = True
    result = bot.cancel_pending_entries()
    assert result["ok"], result
    assert not bot._pending_entries()
    assert exchange.amount != 0
    assert bot.manual_sell("BTCUSDT")["sold"]
    assert exchange.amount == 0


def test_a_terminal_partial_exit_accounts_for_the_fill_and_preserves_the_owned_remainder(armed_runtime):
    bot, exchange, armed = armed_runtime
    exchange.fill_entry()
    bot._reconcile_pending()
    campaign = bot.engine.load_campaign(armed["campaign_id"])
    original = campaign.position_qty
    exchange.close_fraction = 0.4
    exchange.close_status = "EXPIRED_IN_MATCH"
    with pytest.raises(RuntimeError, match="residual|terminal failure"):
        bot._exit_market(campaign, "MANUAL_EXIT")
    recovered = bot._reconcile_pending_exits()
    assert not any("error" in result for result in recovered), recovered
    remaining = bot.engine.load_campaign(campaign.campaign_id)
    assert remaining.position_qty == pytest.approx(original * 0.6)
    assert not bot._pending_exits()
    assert bot.recover()["ok"]
    partial = [dict(r) for r in bot.db.conn.execute("SELECT * FROM trades WHERE exit_time IS NOT NULL")]
    assert len(partial) == 1 and partial[0]["quantity"] == pytest.approx(original * 0.4)
    assert bot.db.open_trade("BTCUSDT")["quantity"] == pytest.approx(original * 0.6)


def test_a_campaign_exit_cancels_a_still_armed_add_on_before_closing(armed_runtime):
    bot, exchange, armed = armed_runtime
    exchange.fill_entry()
    bot._reconcile_pending()
    campaign = bot.engine.load_campaign(armed["campaign_id"])
    exchange.price=102.0
    bot._replace_protection(campaign,99.0)
    now = int(time.time() * 1000)
    signal = SignalSpec.new(symbol="BTCUSDT", side="BUY", signal_type=SignalType.SUPER_AO,
        role=SignalRole.ADD_ON, timeframe="1h", signal_bar_time_ms=now, trigger_price=103,
        protective_reference=95, expires_at_ms=now + 3600000, setup_context={"h1_closed_at_ms":now-1000})
    bot._arm_add_on(campaign, signal)
    campaign = bot.engine.load_campaign(campaign.campaign_id)
    assert bot._pending_entries()
    assert bot._exit_market(campaign, "MANUAL_EXIT")["state"] == "CLOSED"
    assert not bot._pending_entries()
    assert all(row["algoStatus"] != "NEW" for row in exchange.algos.values())



@pytest.mark.parametrize("side", ["BUY", "SELL"])
@pytest.mark.parametrize("leverage", [1, 2, 5, 10])
@pytest.mark.parametrize("mode", ["fill", "invalidate_race", "partial_cancel", "protection_failure"])
def test_pending_entry_fill_protection_trail_and_exact_manual_close(monkeypatch, tmp_path, side, leverage, mode):
    monkeypatch.setenv("WILLIAMS_DB_PATH", str(tmp_path / "lifecycle.sqlite3"))
    monkeypatch.setenv("DRY_RUN", "false")
    monkeypatch.setenv("TESTNET", "true")
    monkeypatch.setenv("BINANCE_MARKET", "futures_usdt")
    monkeypatch.setenv("FUTURES_LEVERAGE", str(leverage))
    monkeypatch.setenv("FUTURES_SYMBOL_LEVERAGES", "")
    bot = FuturesWilliamsRuntime("test-key", "test-secret")
    exchange = DemoExchangeModel()
    monkeypatch.setattr(bot.client, "_request", exchange.request)
    now = int(time.time() * 1000)
    signal = SignalSpec.new(symbol="BTCUSDT", side=side, signal_type=SignalType.REVERSAL, role=SignalRole.ENTRY,
                            timeframe="1h", signal_bar_time_ms=now - 1000,
                            trigger_price=101 if side == "BUY" else 99,
                            protective_reference=95 if side == "BUY" else 105,
                            expires_at_ms=now + 3_600_000, setup_context={"h1_closed_at_ms":now-1000})
    candidate = FuturesCandidate("BTCUSDT", "LONG" if side == "BUY" else "SHORT", signal, (signal,), 0.01, 0.001, True, 90)
    try:
        armed = bot._arm_entry(candidate)
        assert exchange.leverage == leverage
        campaign = bot.engine.load_campaign(armed["campaign_id"])
        assert campaign.tags["futures_leverage"] == leverage
        assert campaign.capital_reserved_quote == pytest.approx(armed["quantity"] * armed["trigger_price"] / leverage)
        assert armed["order_id"].startswith("algo:")
        assert len(exchange.algos) == 1 and exchange.amount == 0
        if mode == "invalidate_race":
            from williams_scenario_lifecycle import LevelEvent
            monkeypatch.setattr(
                "futures_williams_runtime.fetch_klines", lambda *args, **kwargs: []
            )
            monkeypatch.setattr(
                "futures_williams_runtime.closed_strategy_frame", lambda *args, **kwargs: []
            )
            monkeypatch.setattr(
                "futures_williams_runtime.wave_bars_from_dataframe", lambda *args, **kwargs: []
            )
            monkeypatch.setattr(
                "futures_williams_runtime.pending_tc2_level_event",
                lambda *args, **kwargs: LevelEvent("INVALIDATED", now, "TEST_STRUCTURAL_INVALIDATION"),
            )
            exchange.cancel_fill = True
        else:
            exchange.fill_entry(fraction=0.5 if mode == "partial_cancel" else 1.0)
        exchange.protection_failure = mode == "protection_failure"
        result = bot._reconcile_pending()
        if mode == "protection_failure":
            assert result[0]["flatten"]["state"] == "CLOSED", result
            assert exchange.amount == 0 and bot.state("BTCUSDT") == "RECONCILE_REQUIRED"
            assert not bot._pending_entries() and not bot._pending_exits()
            return
        assert result[0]["state"] == "OPEN", result
        campaign = bot.engine.load_campaign(armed["campaign_id"])
        assert campaign.position_qty == abs(exchange.amount)
        stop = exchange.algos[2]
        assert stop["closePosition"] == "true" and stop["workingType"] == "MARK_PRICE"
        assert "quantity" not in stop and "reduceOnly" not in stop
        assert bot.recover()["ok"]
        exchange.price = 103 if side == "BUY" else 97
        # Recovery advanced durable state. An old caller must not overwrite
        # its confirmed protection, nor leave an unsent pending order record.
        before_algos = dict(exchange.algos)
        before_orders = bot.db.conn.execute("SELECT COUNT(*) FROM campaign_orders").fetchone()[0]
        with pytest.raises(RuntimeError, match="CAMPAIGN_STATE_REVISION_CONFLICT"):
            bot._replace_protection(campaign, 96 if side == "BUY" else 104)
        assert exchange.algos == before_algos
        assert bot.db.conn.execute("SELECT COUNT(*) FROM campaign_orders").fetchone()[0] == before_orders
        campaign = bot.engine.load_campaign(armed["campaign_id"])
        assert bot._replace_protection(campaign, 96 if side == "BUY" else 104)
        assert exchange.algos[2]["algoStatus"] == "CANCELED"
        assert exchange.algos[3]["algoStatus"] == "NEW"
        result = bot._exit_market(campaign, "MANUAL_EXIT")
        assert result["state"] == "CLOSED"
        assert exchange.amount == 0 and not bot._pending_entries() and not bot._pending_exits()
        assert all(row["algoStatus"] != "NEW" for row in exchange.algos.values())
        assert bot.db.campaign_risk_reserved_quote() == 0
    finally:
        bot.client.session.close()
        bot.db.conn.close()


@pytest.mark.parametrize("failure", ["confirmation", "brackets", "excessive_leverage"])
@pytest.mark.parametrize("side", ["BUY", "SELL"])
def test_leverage_failure_never_sends_an_entry(monkeypatch, tmp_path, failure, side):
    monkeypatch.setenv("WILLIAMS_DB_PATH", str(tmp_path / "reject.sqlite3"))
    monkeypatch.setenv("DRY_RUN", "false")
    monkeypatch.setenv("FUTURES_LEVERAGE", "125" if failure == "excessive_leverage" else "5")
    monkeypatch.setenv("FUTURES_SYMBOL_LEVERAGES", "")
    bot = FuturesWilliamsRuntime("test-key", "test-secret", testnet=True)
    exchange = DemoExchangeModel()
    exchange.bad_leverage_confirmation = failure == "confirmation"
    exchange.bad_brackets = failure == "brackets"
    monkeypatch.setattr(bot.client, "_request", exchange.request)
    now = int(time.time() * 1000)
    signal = SignalSpec.new(symbol="BTCUSDT", side=side, signal_type=SignalType.REVERSAL, role=SignalRole.ENTRY,
        timeframe="1h", signal_bar_time_ms=now - 1000, trigger_price=101 if side == "BUY" else 99,
        protective_reference=95 if side == "BUY" else 105, expires_at_ms=now + 3600000, setup_context={"h1_closed_at_ms":now-1000})
    candidate = FuturesCandidate("BTCUSDT", "LONG" if side == "BUY" else "SHORT", signal, (signal,), 0.01, 0.001, True, 90)
    try:
        with pytest.raises((ValueError, RuntimeError)):
            bot._arm_entry(candidate)
        assert not exchange.algos and not exchange.orders and exchange.amount == 0
        assert not bot._pending_entries()
        assert bot.db.campaign_risk_reserved_quote() == 0
    finally:
        bot.client.session.close()
        bot.db.conn.close()


@pytest.mark.parametrize("armed_runtime",[{"side":"BUY","course_units":6},{"side":"SELL","course_units":6}],indirect=True)
@pytest.mark.parametrize("change",["NORMAL","LOST_REPLY","PARTIAL","SOURCE_RACE","PROFIT_RACE","ARBITRARY_REASON"])
def test_course_terminal_exit_uses_real_source_and_grants_handoff_only_after_exact_clean_flat(armed_runtime,monkeypatch,change):
    from copy import deepcopy
    from types import SimpleNamespace
    import pandas as pd
    from tests.test_williams_course_exit import exit_fixture,H
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();bot._reconcile_pending()
    campaign=bot.engine.load_campaign(armed["campaign_id"]);original=campaign.position_qty
    base=int(time.time()*1000)//H*H-153*H
    args=exit_fixture({"kind":"W5"},"LONG" if campaign.side=="BUY" else "SHORT",base,mirror_sum=200)
    monkeypatch.setattr(time,"time",lambda:args["now_ms"]/1000)
    rows=args["bars"]
    frame=pd.DataFrame({"open_time_ms":[b.t for b in rows],"open":[b.o for b in rows],"high":[b.h for b in rows],
        "low":[b.l for b in rows],"close":[b.c for b in rows],"volume":[b.v for b in rows]})
    monkeypatch.setattr("futures_williams_runtime.fetch_klines",lambda *a,**k:frame)
    calls=[]
    def hierarchy(*a,**k):
        calls.append(1);report=deepcopy(args["hierarchy"])
        if change=="SOURCE_RACE" and len(calls)>1:report["scenarios"]=report["scenarios"][:1]
        return SimpleNamespace(to_dict=lambda:report)
    monkeypatch.setattr(bot.scanner,"wave_hierarchy",hierarchy)
    campaign.tags.update(strategy_profile="COURSE_PROFITUNITY",position_open_observed_at_ms=args["opened_at"],
        course_plan={"stage":"W5","origin_at":args["origin_at"],"unit_quantity":str(__import__('decimal').Decimal(str(original))/6),"unit_is_actual":True,
                     "unit_basis":"CONFIRMED_INITIAL_FILL","w3_to_w1_ratio":2.0})
    bot.db.save_campaign(campaign);exchange.price=args["contract"]
    if change=="PROFIT_RACE":
        mark=bot.client.mark_price;reads=[]
        def mark_quote(*a,**k):
            reads.append(1)
            if len(reads)>1:exchange.price=100
            return mark(*a,**k)
        monkeypatch.setattr(bot.client,"mark_price",mark_quote)
    if change=="LOST_REPLY":exchange.market_close_timeout_after_fill=True
    if change=="PARTIAL":exchange.close_fraction=.5
    reason="TAKE_PROFIT" if change=="ARBITRARY_REASON" else "COURSE_W5_TERMINAL_CONFIRMED"
    if change=="NORMAL":assert bot._exit_market(campaign,reason)["state"]=="CLOSED"
    else:
        with pytest.raises(Exception):bot._exit_market(campaign,reason)
    if change in {"NORMAL","LOST_REPLY"}:
        assert bot.recover()["ok"]
        owner=bot.engine.load_campaign(campaign.campaign_id)
        assert exchange.amount==0 and owner.state.value=="CLOSED"
        assert owner.exit_reason=="COURSE_W5_TERMINAL_CONFIRMED"
        handoff=owner.tags["course_flat_handoff"]
        assert handoff["motive_campaign_id"]==owner.campaign_id and not handoff["can_place_orders"]
        assert not bot.client.open_orders(owner.symbol)
        assert len([1 for m,p,_ in exchange.calls if m=="POST" and p.endswith("/order")])==1
    elif change=="PARTIAL":
        bot._reconcile_pending_exits()
        owner=bot.engine.load_campaign(campaign.campaign_id)
        assert abs(exchange.amount)>0 and "course_flat_handoff" not in owner.tags
        assert any(r["algoStatus"]=="NEW" and r.get("closePosition")=="true" for r in exchange.algos.values())
    else:
        assert abs(exchange.amount)==pytest.approx(original)
        assert not any(m=="POST" and p.endswith("/order") for m,p,_ in exchange.calls)
        assert any(r["algoStatus"]=="NEW" and r.get("closePosition")=="true" for r in exchange.algos.values())


@pytest.mark.parametrize("armed_runtime",[{"side":"BUY","profile":"NTD_FIVE_DIMENSIONS"},{"side":"SELL","profile":"NTD_FIVE_DIMENSIONS"}],indirect=True)
@pytest.mark.parametrize("lost_response",[False,True])
def test_ntd_owned_zone_adds_once_and_keeps_protection_after_lost_reply(armed_runtime,monkeypatch,lost_response):
    bot,exchange,_=armed_runtime
    exchange.fill_entry();bot._reconcile_pending()
    campaign=bot.engine.load_campaign(bot.db.open_campaigns()[0]["campaign_id"])
    before=abs(exchange.amount)
    # Advance the exchange/model clock to the next real hourly boundary after
    # the original position exists; this is not a signal predating its entry.
    closed_at=(int(time.time()*1000)//3_600_000+1)*3_600_000
    monkeypatch.setattr(time,"time",lambda:(closed_at+1000)/1000)
    monkeypatch.setattr(bot,"_daily_entry_guard",lambda:(True,"MODEL_TRADING_SESSION"))
    exchange.price=101.1 if campaign.side=="BUY" else 98.9
    exchange.market_add_timeout_after_fill=lost_response
    import pandas as pd
    from williams_profiles import extract_profile_signals
    sign=1 if campaign.side=="BUY" else -1
    prices=[exchange.price-sign*.2]*43+[exchange.price-sign*.1,exchange.price]
    ind=pd.DataFrame({"open_time_ms":[closed_at-(45-i)*3_600_000 for i in range(45)],
        "open":prices,"high":[p+.5 for p in prices],"low":[p-.5 for p in prices],"close":prices,"volume":[1000]*45,
        "ao":[0]*43+[sign,2*sign],"ac":[0]*43+[sign,2*sign],
        "jaw_current":[90 if sign==1 else 110]*45,"teeth_current":[91 if sign==1 else 109]*45,
        "lips_current":[92 if sign==1 else 108]*45,
        "long_fractal_outside":[sign==1]*45,"short_fractal_outside":[sign==-1]*45})
    signal=next(s for s in extract_profile_signals("BTCUSDT",ind,profile="NTD_FIVE_DIMENSIONS",
        side="LONG" if sign==1 else "SHORT",timeframe="1h",tick_size=.1) if s.signal_type==SignalType.ZONE_ADD_ON)
    assert signal.expires_at_ms==closed_at+90_000
    # Exercise the real final source checker against the actual zone detector.
    import futures_williams_runtime as runtime_module
    monkeypatch.setattr(runtime_module,"fetch_klines",lambda *a,**k:ind)
    monkeypatch.setattr(runtime_module,"calculate_indicators",lambda *a,**k:ind)
    monkeypatch.setattr(bot,"_revalidate_ntd_signal",bot.__class__._revalidate_ntd_signal.__get__(bot))
    if lost_response:
        with pytest.raises(Exception):bot._arm_add_on(campaign,signal)
    else:
        bot._arm_add_on(campaign,signal)
    bot._reconcile_pending()
    assert abs(exchange.amount)>before
    assert any(a.get("closePosition")=="true" and a["algoStatus"]=="NEW" for a in exchange.algos.values())
    assert bot.recover()["ok"]
    campaign=bot.engine.load_campaign(campaign.campaign_id)
    with pytest.raises(RuntimeError,match="already admitted"):
        bot._arm_add_on(campaign,signal)
    assert sum(1 for method,path,p in exchange.calls if method=="POST" and path.endswith("/order") and p.get("reduceOnly")!="true")==1



@pytest.mark.parametrize("armed_runtime",[{"side":"BUY","course_units":10},{"side":"SELL","course_units":10}],indirect=True)
@pytest.mark.parametrize("lost",[False,True])
def test_course_intentional_trim_is_attributed_once_and_keeps_its_exchange_stop(armed_runtime,lost,monkeypatch):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();bot._reconcile_pending()
    campaign=bot.engine.load_campaign(armed["campaign_id"])
    # Arrange an already-owned Course position; this test concerns reduction
    # ownership/recovery, whose entry formation has independent source tests.
    from williams_course_quantity import course_stage_quantity
    from decimal import Decimal
    campaign.tags["strategy_profile"]="COURSE_PROFITUNITY"
    original=campaign.position_qty
    unit=str(Decimal(str(original))/10)
    campaign.tags["course_plan"]={"stage":"W3_EXTENSION","unit_quantity":unit,"unit_is_actual":True,"w3_to_w1_ratio":2.0}
    exact=course_stage_quantity(unit,"W3_EXTENSION","W4",str(original),"0.001",w3_to_w1_ratio=2.0)
    campaign.tags["course_pending_trim_quantity"]=exact
    campaign.tags["pending_course_stage"]="W4"
    # Isolate signed fill/recovery here; the real source verifier is exercised
    # independently below with matched parent/child pivot evidence.
    monkeypatch.setattr(bot,"_revalidate_course_trim",lambda *a,**k:None)
    bot.db.save_campaign(campaign)
    quantity=float(exact["quantity"])
    stop=next(row for row in exchange.algos.values() if row.get("closePosition")=="true")
    stopid=stop["clientAlgoId"]
    exchange.market_close_timeout_after_fill=lost
    if lost:
        with pytest.raises(RuntimeError):bot._exit_market(campaign,"COURSE_STAGE_TRIM",partial_quantity=quantity)
        bot._reconcile_pending_exits()
    else:
        result=bot._exit_market(campaign,"COURSE_STAGE_TRIM",partial_quantity=quantity)
        assert result["partial_reduction"]
    assert bot.recover()["ok"]
    updated=bot.engine.load_campaign(campaign.campaign_id)
    assert updated.position_qty==pytest.approx(original-quantity)
    assert updated.tags["course_plan"]["stage"]=="W4"
    assert bot.db.open_trade(campaign.symbol)["quantity"]==pytest.approx(original-quantity)
    assert not bot._pending_exits()
    assert next(row for row in exchange.algos.values() if row["algoStatus"]=="NEW")["clientAlgoId"]==stopid
    assert len([p for method,path,p in exchange.calls if method=="POST" and path.endswith("/order")])==1


@pytest.mark.parametrize("armed_runtime",["BUY","SELL"],indirect=True)
def test_course_management_cannot_trim_on_a_wave_label_alone(armed_runtime,monkeypatch):
    import pandas as pd
    from tests.test_williams_wave_hierarchy import correction_report
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();bot._reconcile_pending()
    campaign=bot.engine.load_campaign(armed["campaign_id"])
    original=campaign.position_qty
    campaign.tags["strategy_profile"]="COURSE_PROFITUNITY"
    campaign.tags["course_plan"]={"stage":"W3_EXTENSION","origin_at":10,"unit_quantity":original/10,"unit_is_actual":True}
    bot.db.save_campaign(campaign)
    now=int(time.time()*1000)
    prices=[100+i*.1 for i in range(80)]
    frame=pd.DataFrame({"open_time_ms":[now-(81-i)*3_600_000 for i in range(80)],"open":prices,
        "high":[p+1 for p in prices],"low":[p-1 for p in prices],"close":prices,"volume":[1000]*80})
    monkeypatch.setattr("futures_williams_runtime.fetch_klines",lambda *a,**k:frame)
    monkeypatch.setattr("futures_williams_runtime.course_active_context",lambda *a,**k:{"phase":"W4"})
    monkeypatch.setattr("futures_williams_runtime.course_airbag_stop",lambda *a,**k:None)
    monkeypatch.setattr("futures_williams_runtime.course_two_fractal_stop",lambda *a,**k:None)
    monkeypatch.setattr(bot,"_triggered_opposite_from_history",lambda *a,**k:None)
    bot.scanner.wave_hierarchy=lambda *a,**k:correction_report()
    bot.db.state_set("entry_admission_paused","true")
    result=bot._trail(campaign)
    assert result["action"]=="COURSE_AIRBAG_AND_TWO_FRACTAL_STOP"
    updated=bot.engine.load_campaign(campaign.campaign_id)
    assert updated.tags["course_plan"]["stage"]=="W3_EXTENSION"
    assert updated.tags["course_stage_admission"]["status"]=="BLOCKED"
    assert updated.position_qty==original
    assert not any(method=="POST" and path.endswith("/order") for method,path,p in exchange.calls)
    assert bot.recover()["ok"]


@pytest.mark.parametrize("armed_runtime",[{"side":"BUY","course_units":3},{"side":"SELL","course_units":3}],indirect=True)
@pytest.mark.parametrize("fault",["VALID","QUANTITY","MISSING_TERMINAL","NOT_PROFITABLE","PROFIT_RACE","PROFIT_POST_RACE"])
def test_course_real_source_verifier_rechecks_the_exact_trim_at_the_financial_door(armed_runtime,monkeypatch,fault):
    from copy import deepcopy
    from types import SimpleNamespace
    import pandas as pd
    from tests.test_williams_course_location import trim_fixture,HOUR
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();bot._reconcile_pending()
    campaign=bot.engine.load_campaign(armed["campaign_id"])
    original=campaign.position_qty
    base=int(time.time()*1000)//HOUR*HOUR-112*HOUR
    args=trim_fixture("W1",campaign.side,base)
    monkeypatch.setattr(time,"time",lambda:args["now_ms"]/1000)
    bars=args["bars"]
    frame=pd.DataFrame({"open_time_ms":[b.t for b in bars],"open":[b.o for b in bars],
        "high":[b.h for b in bars],"low":[b.l for b in bars],"close":[b.c for b in bars],"volume":[b.v for b in bars]})
    monkeypatch.setattr("futures_williams_runtime.fetch_klines",lambda *a,**k:frame)
    report=args["hierarchy"]
    if fault=="MISSING_TERMINAL":report["scenarios"]=report["scenarios"][:1]
    monkeypatch.setattr(bot.scanner,"wave_hierarchy",lambda *a,**k:SimpleNamespace(to_dict=lambda:deepcopy(report)))
    campaign.tags.update(strategy_profile="COURSE_PROFITUNITY",position_open_observed_at_ms=args["opened_at"],pending_course_stage="W2",
        course_plan={"stage":"W1","origin_at":args["origin_at"],"unit_quantity":str(__import__('decimal').Decimal(str(original))/3),
                     "unit_is_actual":True,"unit_basis":"CONFIRMED_INITIAL_FILL"})
    bot.db.save_campaign(campaign)
    exchange.price=104 if campaign.side=="BUY" else 96
    if fault=="NOT_PROFITABLE":exchange.price=100
    if fault in {"PROFIT_RACE","PROFIT_POST_RACE"}:
        original_mark=bot.client.mark_price;reads=[]
        def mark(*a,**k):
            reads.append(1)
            if len(reads)> (1 if fault=="PROFIT_RACE" else 2):exchange.price=100
            return original_mark(*a,**k)
        monkeypatch.setattr(bot.client,"mark_price",mark)
    target=bot._normalize_qty(campaign.symbol,original/3)
    quantity=bot._normalize_qty(campaign.symbol,original-target)
    if fault=="QUANTITY":quantity=bot._normalize_qty(campaign.symbol,quantity-.001)
    stops=[r["clientAlgoId"] for r in exchange.algos.values() if r["algoStatus"]=="NEW"]
    if fault=="VALID":
        assert bot._exit_market(campaign,"COURSE_STAGE_TRIM",partial_quantity=quantity)["partial_reduction"]
        updated=bot.engine.load_campaign(campaign.campaign_id)
        assert updated.tags["course_plan"]["stage"]=="W2"
        assert updated.position_qty==pytest.approx(target)
        assert bot.recover()["ok"]
    else:
        with pytest.raises(RuntimeError,match="COURSE_"):
            bot._exit_market(campaign,"COURSE_STAGE_TRIM",partial_quantity=quantity)
        assert abs(exchange.amount)==pytest.approx(original)
        assert not any(m=="POST" and p.endswith("/order") for m,p,_ in exchange.calls)
    assert [r["clientAlgoId"] for r in exchange.algos.values() if r["algoStatus"]=="NEW"]==stops


@pytest.mark.parametrize("armed_runtime",[{"side":"BUY","profile":"NTD_FIVE_DIMENSIONS"},{"side":"SELL","profile":"NTD_FIVE_DIMENSIONS"}],indirect=True)
@pytest.mark.parametrize("market",[False,True])
def test_ntd_profitable_authenticated_cycle_reenters_once(armed_runtime,monkeypatch,market):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();bot._reconcile_pending()
    previous=bot.engine.load_campaign(armed["campaign_id"])
    exchange.price=104 if previous.side=="BUY" else 96
    assert bot._exit_market(previous,"MANUAL_EXIT")["state"]=="CLOSED"
    previous=bot.engine.load_campaign(previous.campaign_id)
    assert previous.tags.get("verified_trade_result",{}).get("net_pnl",0)>0
    closed_at=(int(time.time()*1000)//3_600_000+3)*3_600_000
    monkeypatch.setattr(time,"time",lambda:(closed_at+1000)/1000)
    monkeypatch.setattr(bot,"_daily_entry_guard",lambda:(True,"MODEL_TRADING_SESSION"))
    signal=SignalSpec.new(symbol="BTCUSDT",side=previous.side,signal_type=SignalType.ZONE_ADD_ON if market else SignalType.AO_SAUCER,
        role=SignalRole.ADD_ON,timeframe="1h",signal_bar_time_ms=closed_at-3_600_000,
        trigger_price=exchange.price if market else exchange.price+(1 if previous.side=="BUY" else -1),
        protective_reference=95 if previous.side=="BUY" else 105,execution_semantics="MARKET_ON_CLOSE" if market else "STOP_ENTRY",
        strategy_profile="NTD_FIVE_DIMENSIONS",expires_at_ms=closed_at+3_600_000)
    assert bot._ntd_reentry_source(signal).campaign_id==previous.campaign_id
    candidate=FuturesCandidate("BTCUSDT","LONG" if previous.side=="BUY" else "SHORT",signal,(signal,),.01,.001,True,90)
    result=bot._arm_entry(candidate)
    assert bot.db.state_get("ntd_reentry_consumed:"+previous.campaign_id)==result["campaign_id"]
    if market:
        assert abs(exchange.amount)>0
        assert any(a.get("closePosition")=="true" and a["algoStatus"]=="NEW" for a in exchange.algos.values())
    else:
        exchange.fill_entry();bot._reconcile_pending()
    assert bot._ntd_reentry_source(signal) is None


@pytest.mark.parametrize("armed_runtime",[{"side":"BUY","profile":"NTD_FIVE_DIMENSIONS"},{"side":"SELL","profile":"NTD_FIVE_DIMENSIONS"}],indirect=True)
@pytest.mark.parametrize("family",[SignalType.FRACTAL,SignalType.AO_SAUCER,SignalType.AO_ZERO_LINE,
                                 SignalType.AO_TWIN_PEAKS,SignalType.AC_SIGNAL,SignalType.BALANCE_LINE])
def test_ntd_each_pending_dimension_fills_into_the_same_protected_cycle_after_restart(armed_runtime,monkeypatch,family):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();bot._reconcile_pending()
    campaign=bot.engine.load_campaign(armed["campaign_id"])
    before=abs(exchange.amount);sign=1 if campaign.side=="BUY" else -1
    exchange.price=exchange.entry_price+3*sign
    now=int(time.time()*1000);h=3_600_000
    signal=SignalSpec.new(symbol=campaign.symbol,side=campaign.side,signal_type=family,role=SignalRole.ADD_ON,
        timeframe="1h",signal_bar_time_ms=(now//h-1)*h,trigger_price=exchange.price+sign,
        protective_reference=exchange.price-2*sign,strategy_profile="NTD_FIVE_DIMENSIONS",expires_at_ms=now+h)
    pending=bot._arm_add_on(campaign,signal)
    exchange.fill_addition(pending["client_order_id"]);bot._reconcile_pending()
    restarted=FuturesWilliamsRuntime("test-key","test-secret",testnet=True)
    monkeypatch.setattr(restarted.client,"_request",exchange.request)
    try:
        assert restarted.recover()["ok"]
        owner=restarted.engine.load_campaign(campaign.campaign_id)
        assert owner.position_qty>before and owner.tags["strategy_profile"]=="NTD_FIVE_DIMENSIONS"
        assert any(a.get("closePosition")=="true" and a["algoStatus"]=="NEW" for a in exchange.algos.values())
        with pytest.raises(RuntimeError,match="already admitted"):
            restarted._arm_add_on(owner,signal)
    finally:
        restarted.client.session.close();restarted.db.conn.close()


@pytest.mark.parametrize("armed_runtime",[{"side":"BUY","profile":"NTD_FIVE_DIMENSIONS"},{"side":"SELL","profile":"NTD_FIVE_DIMENSIONS"}],indirect=True)
@pytest.mark.parametrize("race",[False,True])
def test_ntd_addition_cannot_average_down_even_if_profit_disappears_at_the_final_door(armed_runtime,monkeypatch,race):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();bot._reconcile_pending()
    campaign=bot.engine.load_campaign(armed["campaign_id"])
    sign=1 if campaign.side=="BUY" else -1
    exchange.price=exchange.entry_price+(3*sign if race else 0)
    now=int(time.time()*1000);h=3_600_000
    signal=SignalSpec.new(symbol=campaign.symbol,side=campaign.side,signal_type=SignalType.AO_SAUCER,role=SignalRole.ADD_ON,
        timeframe="1h",signal_bar_time_ms=(now//h-1)*h,trigger_price=exchange.price+sign,
        protective_reference=campaign.current_stop_price,strategy_profile="NTD_FIVE_DIMENSIONS",expires_at_ms=now+h)
    if race:
        original=bot._futures_pre_submit_checks
        def raced(intent):
            if intent.purpose=="CAMPAIGN_ADD_ON":exchange.price=exchange.entry_price
            original(intent)
        monkeypatch.setattr(bot,"_futures_pre_submit_checks",raced)
    before=len(exchange.calls)
    with pytest.raises(RuntimeError,match="PROFITABLE_POSITION"):
        bot._arm_add_on(campaign,signal)
    assert not any(method=="POST" and path.endswith(("/order","algoOrder")) for method,path,_ in exchange.calls[before:])
    assert any(a.get("closePosition")=="true" and a["algoStatus"]=="NEW" for a in exchange.algos.values())



@pytest.mark.parametrize("armed_runtime",["BUY","SELL"],indirect=True)
def test_actual_gap_fill_cannot_reuse_the_planned_risk_reservation(armed_runtime):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry()
    # The first book unit is smaller now. Force a genuine >0.25% actual
    # loss-to-stop instead of relying on the previous larger first order.
    stop=95 if exchange.amount>0 else 105
    actual=stop+(26/abs(exchange.amount))*(1 if exchange.amount>0 else -1)
    exchange.entry_price=actual
    exchange.orders[42]["avgPrice"]=str(actual)
    result=bot._reconcile_pending()
    assert result
    campaign=bot.engine.load_campaign(armed["campaign_id"])
    assert campaign.tags["actual_risk_audit"]["status"]=="BLOCKED"
    assert campaign.tags["actual_risk_audit"]["reason"]=="ACTUAL_ENTRY_RISK_EXCEEDS_0_25_PERCENT"
    assert bot.state(campaign.symbol)=="RECONCILE_REQUIRED"
    assert any(row.get("closePosition")=="true" and row["algoStatus"]=="NEW" for row in exchange.algos.values())
    assert not bot.recover()["ok"]
    assert bot.manual_sell(campaign.symbol)["sold"]


@pytest.mark.parametrize("armed_runtime",["BUY","SELL"],indirect=True)
def test_tc2_book_quantities_survive_fills_and_restart_without_unlimited_additions(armed_runtime):
    from decimal import Decimal
    from williams_tc2_pyramid import next_tranche
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();bot._reconcile_pending()
    campaign=bot.engine.load_campaign(armed["campaign_id"])
    unit=Decimal(campaign.tags["tc2_reverse_pyramid"]["unit_quantity"])
    sign=1 if campaign.side=="BUY" else -1
    now=int(time.time()*1000)
    for i,weight in enumerate((5,4,3,2)):
        exchange.price=exchange.entry_price+3*sign
        campaign=bot.engine.load_campaign(campaign.campaign_id)
        bot._replace_protection(campaign,exchange.price-2*sign)
        signal=SignalSpec.new(symbol=campaign.symbol,side=campaign.side,signal_type=SignalType.SUPER_AO,
            role=SignalRole.ADD_ON,timeframe="1h",signal_bar_time_ms=now-500+i,
            trigger_price=exchange.price+sign,protective_reference=campaign.current_stop_price,expires_at_ms=now+3600000, setup_context={"h1_closed_at_ms":now-1000})
        pending=bot._arm_add_on(campaign,signal)
        assert Decimal(str(pending["quantity"]))==unit*weight
        exchange.fill_addition(pending["client_order_id"])
        bot._reconcile_pending()
        campaign=bot.engine.load_campaign(campaign.campaign_id)
        assert campaign.additions==i+1 and bot.state(campaign.symbol)=="OPEN"
        assert bot.recover()["ok"]
    assert Decimal(str(campaign.position_qty))==unit*15
    with pytest.raises(RuntimeError,match="COMPLETE_15_UNITS"):
        next_tranche(campaign.tags["tc2_reverse_pyramid"],owned_quantity=campaign.position_qty,additions=campaign.additions)


@pytest.mark.parametrize("armed_runtime",["BUY","SELL"],indirect=True)
def test_tc2_loss_or_partial_add_never_authorizes_the_next_book_tranche(armed_runtime):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();bot._reconcile_pending()
    campaign=bot.engine.load_campaign(armed["campaign_id"])
    sign=1 if campaign.side=="BUY" else -1
    now=int(time.time()*1000)
    def signal():return SignalSpec.new(symbol=campaign.symbol,side=campaign.side,signal_type=SignalType.SUPER_AO,
        role=SignalRole.ADD_ON,timeframe="1h",signal_bar_time_ms=now-500,trigger_price=exchange.price+sign,
        protective_reference=campaign.current_stop_price,expires_at_ms=now+3600000, setup_context={"h1_closed_at_ms":now-1000})
    exchange.price=exchange.entry_price
    posts=len(exchange.calls)
    with pytest.raises(RuntimeError,match="PROFITABLE_POSITION"):bot._arm_add_on(campaign,signal())
    assert not any(m=="POST" for m,_,_ in exchange.calls[posts:])
    exchange.price=exchange.entry_price+3*sign
    bot._replace_protection(campaign,exchange.price-2*sign)
    pending=bot._arm_add_on(campaign,signal())
    exchange.fill_addition(pending["client_order_id"],.4);bot._reconcile_pending()
    campaign=bot.engine.load_campaign(campaign.campaign_id)
    from williams_tc2_pyramid import next_tranche
    with pytest.raises(RuntimeError,match="PARTIAL_OR_CHANGED_TRANCHE"):
        next_tranche(campaign.tags["tc2_reverse_pyramid"],owned_quantity=campaign.position_qty,additions=campaign.additions)
    assert any(row.get("closePosition")=="true" and row["algoStatus"]=="NEW" for row in exchange.algos.values())


@pytest.mark.parametrize("armed_runtime",["BUY","SELL"],indirect=True)
@pytest.mark.parametrize("change",["profit_lost","trigger_consumed"])
def test_tc2_addition_revalidates_after_sizing_before_exchange_post(armed_runtime,monkeypatch,change):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();bot._reconcile_pending()
    campaign=bot.engine.load_campaign(armed["campaign_id"])
    sign=1 if campaign.side=="BUY" else -1
    exchange.price=exchange.entry_price+3*sign
    bot._replace_protection(campaign,exchange.price-2*sign)
    now=int(time.time()*1000)
    signal=SignalSpec.new(symbol=campaign.symbol,side=campaign.side,signal_type=SignalType.SUPER_AO,
        role=SignalRole.ADD_ON,timeframe="1h",signal_bar_time_ms=now-500,trigger_price=exchange.price+sign,
        protective_reference=campaign.current_stop_price,expires_at_ms=now+3600000, setup_context={"h1_closed_at_ms":now-1000})
    real_check=bot._futures_pre_submit_checks
    def raced(intent):
        if intent.purpose=="CAMPAIGN_ADD_ON":
            exchange.price=exchange.entry_price if change=="profit_lost" else signal.trigger_price
        return real_check(intent)
    monkeypatch.setattr(bot,"_futures_pre_submit_checks",raced)
    before=sum(m=="POST" and p.endswith("algoOrder") for m,p,_ in exchange.calls)
    expected="PROFITABLE_POSITION|invalidated_before_trigger" if change=="profit_lost" else "already_crossed"
    with pytest.raises(RuntimeError,match=expected):bot._arm_add_on(campaign,signal)
    assert before==sum(m=="POST" and p.endswith("algoOrder") for m,p,_ in exchange.calls)


@pytest.fixture
def half_margin_entry(monkeypatch, tmp_path):
    monkeypatch.setenv('WILLIAMS_DB_PATH', str(tmp_path / 'margin.sqlite3'))
    monkeypatch.setenv('DRY_RUN', 'false')
    monkeypatch.setenv('FUTURES_LEVERAGE', '2')
    monkeypatch.setenv('FUTURES_SYMBOL_LEVERAGES', '')
    monkeypatch.setenv('WILLIAMS_SIGNAL_PROFILE', 'TC2_THREE_WISE_MEN')
    bot = FuturesWilliamsRuntime('test-key', 'test-secret', testnet=True)
    exchange = DemoExchangeModel()
    monkeypatch.setattr(bot.client, '_request', exchange.request)
    def candidate(side):
        now = int(time.time()*1000)
        signal = SignalSpec.new(symbol='BTCUSDT', side=side, signal_type=SignalType.REVERSAL,
            role=SignalRole.ENTRY, timeframe='1h', signal_bar_time_ms=now-1000,
            trigger_price=101 if side=='BUY' else 99, protective_reference=95 if side=='BUY' else 105,
            expires_at_ms=now+3600000, setup_context={"h1_closed_at_ms":now-1000})
        return FuturesCandidate('BTCUSDT', 'LONG' if side=='BUY' else 'SHORT', signal, (signal,), .01, .001, True, 90)
    try:
        yield bot, exchange, candidate
    finally:
        bot.client.session.close()
        bot.db.conn.close()


@pytest.mark.parametrize('side', ['BUY','SELL'])
@pytest.mark.parametrize('fault', ['OVER_HALF','MISSING_MARGIN','MODE_UNKNOWN','POSITION_CHANGED'])
def test_final_half_margin_rejection_never_posts_or_leaves_a_phantom_intent(half_margin_entry, monkeypatch, side, fault):
    bot, exchange, candidate = half_margin_entry
    def corrupt(account):
        if fault=='OVER_HALF': account['totalInitialMargin']='5500'
        elif fault=='MISSING_MARGIN': account.pop('totalInitialMargin')
        elif fault=='POSITION_CHANGED':account['positions']=[{'symbol':'BTCUSDT','positionSide':'BOTH',
            'positionAmt':'1','initialMargin':'50','isolatedWallet':'50','isolatedMargin':'50','updateTime':100}]
        else: account['multiAssetsMargin']='false'
        return account
    # Inject the fault at the final margin assessment, not at the earlier Model B gate.
    assess = bot._assess_half_margin
    def corrupt_at_assessment(intent):
        exchange.account_transform = corrupt
        return assess(intent)
    monkeypatch.setattr(bot, '_assess_half_margin', corrupt_at_assessment)
    with pytest.raises(RuntimeError, match='FUTURES_HALF_MARGIN'):
        bot._arm_entry(candidate(side))
    assert not any(method=='POST' and path in {'/fapi/v1/order','/fapi/v1/algoOrder'}
                   for method,path,_ in exchange.calls)
    assert bot._pending_entries()==[]
    assert bot.db.open_campaigns()==[]
    row=bot.db.conn.execute("SELECT status FROM execution_intents WHERE purpose='CAMPAIGN_ENTRY'").fetchone()
    assert row['status']=='BLOCKED'
    closed=bot.db.conn.execute('SELECT pending_risk_quote,capital_reserved_quote,tags_json FROM campaigns').fetchone()
    assert closed['pending_risk_quote']==closed['capital_reserved_quote']==0
    assert 'entry_not_submitted' in closed['tags_json']


@pytest.mark.parametrize('side', ['BUY','SELL'])
def test_lost_initial_post_keeps_exact_id_and_reserve_and_reconciles_without_repost(half_margin_entry, monkeypatch, side):
    bot, exchange, candidate = half_margin_entry
    actual=exchange.request
    sent=[False]
    def lose_response(method,path,params=None,signed=False):
        if sent[0] and method=='GET' and path.endswith('algoOrder'):
            raise BinanceAPIError('modeled unknown readback', unknown_execution=True)
        result=actual(method,path,params,signed)
        if method=='POST' and path.endswith('algoOrder') and not (params or {}).get('closePosition'):
            sent[0]=True
            raise BinanceAPIError('modeled lost reply after acceptance', unknown_execution=True)
        return result
    monkeypatch.setattr(bot.client,'_request',lose_response)
    with pytest.raises(BinanceAPIError, match='execution UNKNOWN'):
        bot._arm_entry(candidate(side))
    [(symbol,cid)]=bot._pending_entries()
    owner=bot._active_campaign(symbol)
    assert owner.pending_risk_quote>0 and owner.capital_reserved_quote>0
    assert 'entry_not_submitted' not in owner.tags
    assert bot.db.conn.execute("SELECT status FROM execution_intents WHERE purpose='CAMPAIGN_ENTRY'").fetchone()['status']=='AMBIGUOUS'
    monkeypatch.setattr(bot.client,'_request',actual)
    bot._reconcile_pending()
    assert bot._pending_entries()==[(symbol,cid)]
    assert len(exchange.algos)==1 and next(iter(exchange.algos.values()))['clientAlgoId']==cid
    exchange.fill_entry()
    bot._reconcile_pending()
    assert bot._active_campaign(symbol).tags.get('protective_order_id')
    assert len([p for m,path,p in exchange.calls if m=='POST' and path.endswith('algoOrder') and not p.get('closePosition')])==1


@pytest.mark.parametrize('side', ['BUY','SELL'])
@pytest.mark.parametrize('fault', ['STALE_H1','CLIENT_ID','TRIGGER'])
def test_margin_reads_cannot_extend_or_change_bound_intent_at_real_transport(half_margin_entry, monkeypatch, side, fault):
    from binance_futures_client import BinanceFuturesClient
    bot, exchange, candidate=half_margin_entry
    assess=bot._assess_half_margin
    def expire_after_margin(intent):
        started=assess(intent)
        owner=bot.engine.load_campaign(intent.campaign_id)
        if fault=='STALE_H1':
            owner.tags['pending_signal']['signal'].setdefault('setup_context',{})['h1_closed_at_ms']=int(time.time()*1000)-3_600_001
        bot.db.save_campaign(owner)
        return started
    monkeypatch.setattr(bot,'_assess_half_margin',expire_after_margin)
    def request(method,path,params=None,signed=False):
        if method=='POST' and path=='/fapi/v1/algoOrder':
            params=dict(params)
            if fault=='CLIENT_ID':params['clientAlgoId']='UNBOUND_OTHER_INTENT'
            if fault=='TRIGGER':params['triggerPrice']='999'
            return BinanceFuturesClient._request(bot.client,method,path,params,signed)
        return exchange.request(method,path,params,signed)
    monkeypatch.setattr(bot.client,'_request',request)
    monkeypatch.setattr(bot.client.session,'request',lambda *a,**k:pytest.fail('Expired signal reached HTTP POST'))
    with pytest.raises(RuntimeError,match='H1_SNAPSHOT_STALE_BEFORE_TRANSPORT' if fault=='STALE_H1' else 'TRANSPORT_PLAN_CHANGED'):
        bot._arm_entry(candidate(side))
    assert bot._pending_entries()==[] and bot.db.open_campaigns()==[]


@pytest.mark.parametrize("armed_runtime", ["BUY","SELL"], indirect=True)
def test_structurally_invalidated_pending_signal_stays_consumed_after_restart(armed_runtime, monkeypatch):
    from williams_scenario_lifecycle import LevelEvent
    bot, exchange, armed = armed_runtime
    campaign = bot.engine.load_campaign(armed["campaign_id"])
    payload = campaign.tags["pending_signal"]["signal"]
    signal_id = payload["signal_id"]
    now = int(time.time()*1000)
    monkeypatch.setattr("futures_williams_runtime.fetch_klines", lambda *a, **k: [])
    monkeypatch.setattr("futures_williams_runtime.closed_strategy_frame", lambda *a, **k: [])
    monkeypatch.setattr("futures_williams_runtime.wave_bars_from_dataframe", lambda *a, **k: [])
    monkeypatch.setattr("futures_williams_runtime.pending_tc2_level_event",
                        lambda *a, **k: LevelEvent("INVALIDATED", now, "TEST_STRUCTURAL_INVALIDATION"))
    results = bot._reconcile_pending()
    assert results[0]["reason"] == "H1_PARENT_STRUCTURAL_INVALIDATION", results
    assert not bot._pending_entries()
    assert bot.db.campaign_risk_reserved_quote() == 0
    assert bot.db.terminal_campaign_signal_state(signal_id) == "INVALIDATED"
    restarted = FuturesWilliamsRuntime("test-key","test-secret",testnet=True)
    monkeypatch.setattr(restarted.client, "_request", exchange.request)
    try:
        assert restarted.db.terminal_campaign_signal_state(signal_id) == "INVALIDATED"
        owner = restarted.engine.load_campaign(armed["campaign_id"])
        assert owner.tags["tc2_structural_invalidation"]["signal_id"] == signal_id
        signal = SignalSpec.new(symbol=campaign.symbol, side=campaign.side, signal_type=SignalType.REVERSAL,
            role=SignalRole.ENTRY, timeframe="1h", signal_bar_time_ms=int(payload["signal_bar_time_ms"]),
            trigger_price=float(payload["trigger_price"]), protective_reference=float(payload["protective_reference"]),
            setup_context={"h1_closed_at_ms":now-1000})
        assert signal.signal_id == signal_id
        candidate = FuturesCandidate(campaign.symbol,"LONG" if campaign.side=="BUY" else "SHORT",
                                     signal,(signal,),.01,.001,True,90)
        before = len(exchange.calls)
        with pytest.raises(RuntimeError, match="CAMPAIGN_SIGNAL_TERMINAL"):
            restarted._arm_entry(candidate)
        assert not any(m=="POST" for m,_,_ in exchange.calls[before:])
    finally:
        restarted.client.session.close()
        restarted.db.conn.close()


@pytest.mark.parametrize("side", ["BUY","SELL"])
def test_r48_real_source_blocks_fabricated_validated_signal_before_post(monkeypatch,tmp_path,side):
    # No verifier stub for this test: use actual runtime, barrier, DB and raw
    # OHLC with a synthetic (but causally confirmed) source fixture.
    from test_r48_tc2_admission import raw_fractal, candidate as source_candidate
    monkeypatch.setenv("WILLIAMS_DB_PATH",str(tmp_path/"r48.sqlite3"))
    monkeypatch.setenv("DRY_RUN","false")
    monkeypatch.setenv("FUTURES_LEVERAGE","2")
    monkeypatch.setenv("FUTURES_SYMBOL_LEVERAGES","")
    bot=FuturesWilliamsRuntime("test-key","test-secret",testnet=True)
    exchange=DemoExchangeModel()
    monkeypatch.setattr(bot.client,"_request",exchange.request)
    now=int(time.time()*1000)
    raw=raw_fractal(side,now)
    actual=source_candidate(side,raw)
    from dataclasses import replace
    fake=replace(actual,trigger_price=actual.trigger_price+(.1 if side=="BUY" else -.1))
    monkeypatch.setattr(bot.client,"klines",lambda *a,**k:raw)
    c=FuturesCandidate("BTCUSDT","LONG" if side=="BUY" else "SHORT",fake,(fake,),.01,.001,True,90)
    try:
        with pytest.raises(RuntimeError,match="TC2_CANONICAL_ADMISSION"):
            bot._arm_entry(c)
        assert not any(m=="POST" and path.endswith("algoOrder") for m,path,p in exchange.calls)
        assert bot.db.campaign_risk_reserved_quote()==0
        assert not bot._pending_entries()
    finally:
        bot.client.session.close()
        bot.db.conn.close()


@pytest.mark.parametrize("side",["BUY","SELL"])
def test_r53_prepared_intent_and_reserve_commit_before_submission(half_margin_entry, monkeypatch, side):
    bot, exchange, candidate = half_margin_entry
    def interrupt(intent,*args,**kwargs):
        row=bot.db.conn.execute("SELECT status,client_order_id FROM execution_intents WHERE intent_id=?",
                               (intent.intent_id,)).fetchone()
        assert row["status"]=="PREPARED" and row["client_order_id"]==intent.client_order_id
        owner=bot.db.get_campaign(intent.campaign_id)
        assert owner["pending_risk_quote"]>0
        raise RuntimeError("interrupt after durable prepare")
    monkeypatch.setattr(bot,"_submit",interrupt)
    with pytest.raises(RuntimeError,match="interrupt after durable prepare"):
        bot._arm_entry(candidate(side))
    assert bot.db.conn.execute("SELECT COUNT(*) FROM execution_events WHERE event='OUTBOX_PREPARED'").fetchone()[0]==1
    assert not any(m=="POST" and p.endswith("algoOrder") for m,p,_ in exchange.calls)


@pytest.mark.parametrize("side",["BUY","SELL"])
def test_r53_failed_prepared_event_rolls_back_reservation(half_margin_entry, monkeypatch, side):
    bot, exchange, candidate = half_margin_entry
    old=bot.db.save_execution_event
    def fail(intent_id,event,payload=None):
        if event=="OUTBOX_PREPARED":
            raise RuntimeError("outbox disk failure")
        return old(intent_id,event,payload)
    monkeypatch.setattr(bot.db,"save_execution_event",fail)
    with pytest.raises(RuntimeError,match="outbox disk failure"):
        bot._arm_entry(candidate(side))
    assert not bot.db.open_campaigns()
    assert bot.db.campaign_risk_reserved_quote()==0
    assert bot.db.conn.execute("SELECT COUNT(*) FROM execution_intents WHERE purpose='CAMPAIGN_ENTRY'").fetchone()[0]==0
    assert not any(m=="POST" and p.endswith("algoOrder") for m,p,_ in exchange.calls)


@pytest.mark.parametrize("side",["BUY","SELL"])
@pytest.mark.parametrize("phase",["PREPARED","PENDING","DISPATCHING","AMBIGUOUS","CORRUPT"])
def test_r54_recovery_only_retires_proven_undispatched_intents(half_margin_entry,monkeypatch,side,phase):
    bot,exchange,candidate=half_margin_entry
    captured=[]
    def interrupt(intent,*args,**kwargs):
        captured.append(intent)
        if phase in {"PENDING","DISPATCHING","AMBIGUOUS"}:
            assert bot.db.save_execution_intent(intent,"PENDING") is True
        if phase in {"DISPATCHING","AMBIGUOUS"}:
            assert bot.db.save_execution_intent(intent,"DISPATCHING") is True
        if phase=="AMBIGUOUS":
            assert bot.db.save_execution_intent(intent,"AMBIGUOUS") is True
        if phase=="CORRUPT":
            bot.db.conn.execute("UPDATE execution_events SET payload_json='{}' WHERE event='OUTBOX_PREPARED'")
            bot.db.conn.commit()
        raise RuntimeError("modeled interruption before response")
    monkeypatch.setattr(bot,"_submit",interrupt)
    with pytest.raises(RuntimeError,match="modeled interruption"):
        bot._arm_entry(candidate(side))
    intent=captured[0]
    [(symbol,cid)]=bot._pending_entries()
    reserve=bot.db.campaign_risk_reserved_quote()
    assert reserve>0
    from db import Database
    path=bot.db.conn.execute("PRAGMA database_list").fetchone()["file"]
    bot.db.conn.close()
    bot.db=Database(path)
    bot.engine.db=bot.db
    bot.execution_barrier.db=bot.db
    monkeypatch.setattr(time,"time",lambda:(intent.created_at_ms+intent.max_age_ms+1001)/1000)
    def missing(*args,**kwargs):
        raise BinanceAPIError("modeled uncertain lookup",unknown_execution=True)
    monkeypatch.setattr(bot.client,"get_order",missing)
    before=len(exchange.calls)
    results=bot._reconcile_pending()
    assert len(exchange.calls)==before
    assert len(results)==1
    row=bot.db.conn.execute("SELECT status FROM execution_intents WHERE intent_id=?",(intent.intent_id,)).fetchone()
    if phase in {"PREPARED","PENDING"}:
        assert results[0]["reason"]=="R54_RECOVERY_NOT_DISPATCHED"
        assert bot.db.campaign_risk_reserved_quote()==0 and bot._pending_entries()==[]
        assert row["status"]=="BLOCKED" and not bot.db.open_campaigns()
        assert bot.db.save_execution_intent(intent,"PENDING") is False
        assert bot.db.save_execution_intent(intent,"DISPATCHING") is False
        assert bot._reconcile_pending()==[]
    else:
        assert results[0]["state"]=="RECONCILE_REQUIRED"
        assert bot.db.campaign_risk_reserved_quote()==reserve and bot._pending_entries()==[(symbol,cid)]
        assert row["status"]==("PREPARED" if phase=="CORRUPT" else phase)


@pytest.mark.parametrize("side",["BUY","SELL"])
def test_r54_recovery_release_failure_rolls_back_dispatch_claim(half_margin_entry,monkeypatch,side):
    bot,exchange,candidate=half_margin_entry
    captured=[]
    def interrupt(intent,*args,**kwargs):
        captured.append(intent)
        raise RuntimeError("modeled crash")
    monkeypatch.setattr(bot,"_submit",interrupt)
    with pytest.raises(RuntimeError,match="modeled crash"):
        bot._arm_entry(candidate(side))
    intent=captured[0];reserve=bot.db.campaign_risk_reserved_quote()
    monkeypatch.setattr(time,"time",lambda:(intent.created_at_ms+intent.max_age_ms+1001)/1000)
    retire=bot._retire_unsubmitted_exposure
    def fail(*args,**kwargs):
        retire(*args,**kwargs)
        raise RuntimeError("modeled failure before recovery commit")
    monkeypatch.setattr(bot,"_retire_unsubmitted_exposure",fail)
    assert bot._reconcile_pending()[0]["state"]=="RECONCILE_REQUIRED"
    assert bot.db.campaign_risk_reserved_quote()==reserve and bot._pending_entries()
    assert bot.db.conn.execute("SELECT status FROM execution_intents WHERE intent_id=?",(intent.intent_id,)).fetchone()["status"]=="PREPARED"
    monkeypatch.setattr(bot,"_retire_unsubmitted_exposure",retire)
    assert bot._reconcile_pending()[0]["reason"]=="R54_RECOVERY_NOT_DISPATCHED"
    assert bot.db.campaign_risk_reserved_quote()==0 and bot._pending_entries()==[]

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r81_fill_audit_interruption_keeps_receipt_and_resumes_without_second_protection(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry()
    audit=bot._audit_confirmed_futures_risk
    def interrupted(*a,**kw):
        raise RuntimeError('modeled interruption before final risk commit')
    monkeypatch.setattr(bot,'_audit_confirmed_futures_risk',interrupted)
    result=bot._reconcile_pending()
    assert result[0]['state']=='RECONCILE_REQUIRED'
    assert bot._pending_entries()==[(exchange.symbol,armed['client_order_id'])]
    saved=bot.engine.load_campaign(armed['campaign_id'])
    assert saved.tags['verified_entry_risk_components'][0]['client_id']==armed['client_order_id']
    assert bot.db.state_get('entry_fill_audit:'+exchange.symbol)==armed['client_order_id']
    posts=sum(m=='POST' and p.endswith('algoOrder') for m,p,_ in exchange.calls)
    monkeypatch.setattr(bot,'_audit_confirmed_futures_risk',audit)
    assert bot.recover()['ok']
    assert not bot._pending_entries()
    assert bot.db.state_get('entry_fill_audit:'+exchange.symbol) is None
    assert sum(m=='POST' and p.endswith('algoOrder') for m,p,_ in exchange.calls)==posts
    saved=bot.engine.load_campaign(armed['campaign_id'])
    assert len(saved.tags['verified_entry_risk_components'])==1
    assert saved.tags['actual_risk_audit']['status']=='PASS'

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r81_regressive_fill_observation_cannot_retire_pending_risk(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry(fraction=.5)
    def interrupted(*a,**kw): raise RuntimeError('modeled cancellation lost')
    monkeypatch.setattr(bot,'_cancel',interrupted)
    assert bot._reconcile_pending()[0]['state']=='RECONCILE_REQUIRED'
    assert bot.db.state_get('entry_fill_audit:'+exchange.symbol)==armed['client_order_id']
    # Contradictory terminal observation must not erase the earlier partial fill.
    exchange.orders[42].update(status='CANCELED',executedQty='0',avgPrice='0')
    assert bot._reconcile_pending()[0]['state']=='RECONCILE_REQUIRED'
    assert bot._pending_entries()==[(exchange.symbol,armed['client_order_id'])]
    assert bot.db.campaign_risk_reserved_quote()>0
    assert bot.db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE campaign_id=? AND event='ENTRY_FILL_OBSERVATION'",(armed['campaign_id'],)).fetchone()[0]==2

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r81_finalization_commit_rollback_then_new_runtime_recovers(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry()
    bot.db.conn.execute("CREATE TRIGGER fail_finalization BEFORE DELETE ON bot_state WHEN OLD.key GLOB 'entry_fill_audit:*' BEGIN SELECT RAISE(ABORT,'modeled final commit failure'); END")
    bot.db.conn.commit()
    assert bot._reconcile_pending()[0]['state']=='RECONCILE_REQUIRED'
    saved=bot.engine.load_campaign(armed['campaign_id'])
    assert saved.tags['entry_fill_finalize']['client_id']==armed['client_order_id']
    assert saved.tags['actual_risk_audit']['status']=='PENDING'
    assert bot._pending_entries()==[(exchange.symbol,armed['client_order_id'])]
    assert bot.db.state_get('entry_fill_audit:'+exchange.symbol)==armed['client_order_id']
    assert not bot.db.conn.execute("SELECT 1 FROM campaign_events WHERE event='ENTRY_FILL_RISK_FINALIZED'").fetchone()
    bot.db.conn.execute('DROP TRIGGER fail_finalization');bot.db.conn.commit()
    restarted=FuturesWilliamsRuntime('test-key','test-secret',testnet=True)
    monkeypatch.setattr(restarted.client,'_request',exchange.request)
    posts=sum(m=='POST' and p.endswith('algoOrder') for m,p,_ in exchange.calls)
    try:
        assert restarted.recover()['ok']
        assert restarted._pending_entries()==[]
        assert restarted.db.state_get('entry_fill_audit:'+exchange.symbol) is None
        assert restarted.db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE event='ENTRY_FILL_RISK_FINALIZED'").fetchone()[0]==1
        assert sum(m=='POST' and p.endswith('algoOrder') for m,p,_ in exchange.calls)==posts
        assert restarted.recover()['ok']
        assert restarted.db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE event='ENTRY_FILL_RISK_FINALIZED'").fetchone()[0]==1
    finally:
        restarted.client.session.close();restarted.db.conn.close()

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r81_missing_equity_keeps_measured_obligation_and_other_writer_fenced(armed_runtime,monkeypatch):
    from db import Database
    from test_futures_portfolio_risk_ledger import _campaign
    bot,exchange,armed=armed_runtime
    exchange.fill_entry()
    # The account still reports availableBalance, which is not the risk denominator.
    exchange.account_transform=lambda account:{k:v for k,v in account.items() if k!='totalUnrealizedProfit'}
    assert bot._reconcile_pending()[0]['state']=='RECONCILE_REQUIRED'
    saved=bot.engine.load_campaign(armed['campaign_id'])
    assert saved.tags['actual_risk_audit']['status']=='PENDING'
    assert saved.open_risk_quote>0 and saved.pending_risk_quote==0
    path=bot.db.conn.execute('PRAGMA database_list').fetchone()['file']
    other=Database(path)
    try:
        other.state_set('position_state:'+exchange.symbol,'OPEN')  # stale UI/runtime state cannot clear durable latch
        with pytest.raises(RuntimeError,match='QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED'):
            other.reserve_campaign_risk(_campaign('ETHUSDT',1),equity_quote=10000,portfolio_limit_pct=.006)
        assert exchange.symbol in bot.unresolved_symbols()
    finally:other.conn.close()
    exchange.account_transform=lambda account:account
    assert bot.recover()['ok']
    assert not bot._pending_entries()

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r81_passive_cap_crossing_never_discards_fill_or_forces_exit(armed_runtime):
    from decimal import Decimal,localcontext
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();bot._reconcile_pending()
    owner=bot.engine.load_campaign(armed['campaign_id'])
    measured=Decimal(str(owner.open_risk_quote))
    with localcontext() as ctx:
        ctx.prec=70
        equity=measured/Decimal('.006')-Decimal('0.00000000001')
    exchange.account_transform=lambda account:{**account,'totalWalletBalance':str(equity),'totalUnrealizedProfit':'0'}
    assert not bot.recover()['ok']
    owner=bot.engine.load_campaign(armed['campaign_id'])
    assert owner.tags['actual_risk_audit']['reason']=='ACTUAL_PORTFOLIO_RISK_EXCEEDS_0_60_PERCENT'
    assert Decimal(str(owner.open_risk_quote))==measured
    assert exchange.amount!=0
    assert not any(m=='POST' and p.endswith('/order') for m,p,_ in exchange.calls)
    assert any(o.get('closePosition')=='true' and o['algoStatus']=='NEW' for o in exchange.algos.values())
    exchange.account_transform=lambda account:account
    assert bot.recover()['ok']

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r81_terminal_zero_release_atomic_and_later_observation_quarantined(armed_runtime):
    from test_futures_portfolio_risk_ledger import _campaign
    bot,exchange,armed=armed_runtime
    initial=bot.db.campaign_risk_reserved_quote()
    exchange.algos[1]['algoStatus']='CANCELED'
    bot.db.conn.execute("CREATE TRIGGER fail_release BEFORE DELETE ON bot_state WHEN OLD.key GLOB 'entry_client_order_id:*' BEGIN SELECT RAISE(ABORT,'modeled release failure'); END")
    bot.db.conn.commit()
    assert bot._reconcile_pending()[0]['state']=='RECONCILE_REQUIRED'
    assert bot._pending_entries() and bot.db.campaign_risk_reserved_quote()==initial
    bot.db.conn.execute('DROP TRIGGER fail_release');bot.db.conn.commit()
    assert bot._reconcile_pending()[0]['state']=='CLOSED'
    assert not bot._pending_entries() and bot.db.campaign_risk_reserved_quote()==0
    assert bot.db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE event='ENTRY_FILL_OBSERVATION'").fetchone()[0]==1
    # Feed a contradictory *observed* later order after retirement. The test
    # deliberately does not claim that automatic terminal-order polling exists.
    exchange.fill_entry();owner=bot.engine.load_campaign(armed['campaign_id'])
    observed=bot.client.get_order(exchange.symbol,orig_client_order_id=armed['client_order_id'],conditional=True)
    with pytest.raises(RuntimeError,match='ENTRY_FILL_'):
        bot.db.record_entry_fill_observation(owner,armed['client_order_id'],observed)
    assert bot.db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE event='ENTRY_FILL_OBSERVATION'").fetchone()[0]==2
    assert bot.db.state_get('entry_fill_audit:'+exchange.symbol)==armed['client_order_id']
    with pytest.raises(RuntimeError,match='QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED'):
        bot.db.reserve_campaign_risk(_campaign('ETHUSDT',1),equity_quote=10000,portfolio_limit_pct=.006)

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r81_missing_stop_during_final_audit_recovery_is_repaired_before_unlock(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();audit=bot._audit_confirmed_futures_risk
    with monkeypatch.context() as fault:
        def fail(*a,**kw):raise RuntimeError('interrupted final audit')
        fault.setattr(bot,'_audit_confirmed_futures_risk',fail)
        bot._reconcile_pending()
    assert bot._pending_entries()
    for row in exchange.algos.values():
        if row.get('closePosition')=='true': row['algoStatus']='CANCELED'
    assert bot.recover()['ok']
    assert not bot._pending_entries()
    assert len([r for r in exchange.algos.values() if r.get('closePosition')=='true' and r['algoStatus']=='NEW'])==1
    assert len(bot.engine.load_campaign(armed['campaign_id']).tags['verified_entry_risk_components'])==1

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r81_addition_final_audit_retry_does_not_apply_addition_twice(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();bot._reconcile_pending()
    campaign=bot.engine.load_campaign(armed['campaign_id'])
    sign=1 if campaign.side=='BUY' else -1
    exchange.price=exchange.entry_price+3*sign
    bot._replace_protection(campaign,exchange.price-2*sign)
    now=int(time.time()*1000)
    signal=SignalSpec.new(symbol=campaign.symbol,side=campaign.side,signal_type=SignalType.SUPER_AO,
        role=SignalRole.ADD_ON,timeframe='1h',signal_bar_time_ms=now-500,
        trigger_price=exchange.price+sign,protective_reference=campaign.current_stop_price,
        expires_at_ms=now+3600000,setup_context={'h1_closed_at_ms':now-1000})
    pending=bot._arm_add_on(campaign,signal)
    exchange.fill_addition(pending['client_order_id'])
    with monkeypatch.context() as fault:
        def fail(*a,**kw):raise RuntimeError('interrupted addition audit')
        fault.setattr(bot,'_audit_confirmed_futures_risk',fail)
        assert bot._reconcile_pending()[0]['state']=='RECONCILE_REQUIRED'
    saved=bot.engine.load_campaign(armed['campaign_id'])
    assert saved.additions==1 and saved.position_qty==abs(exchange.amount)
    assert bot._pending_entries()==[(exchange.symbol,pending['client_order_id'])]
    assert len(saved.tags['verified_entry_risk_components'])==2
    posts=sum(m=='POST' and p.endswith('algoOrder') for m,p,_ in exchange.calls)
    assert bot.recover()['ok']
    saved=bot.engine.load_campaign(armed['campaign_id'])
    assert saved.additions==1 and saved.position_qty==abs(exchange.amount)
    assert len(saved.tags['verified_entry_risk_components'])==2
    assert sum(m=='POST' and p.endswith('algoOrder') for m,p,_ in exchange.calls)==posts

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r81_cumulative_observation_duplicate_cross_connection_is_idempotent(armed_runtime):
    from db import Database
    from concurrent.futures import ThreadPoolExecutor
    import threading
    bot,exchange,armed=armed_runtime
    exchange.fill_entry(fraction=.5)
    campaign=bot.engine.load_campaign(armed['campaign_id'])
    order=bot.client.get_order(exchange.symbol,orig_client_order_id=armed['client_order_id'],conditional=True)
    path=bot.db.conn.execute('PRAGMA database_list').fetchone()['file']
    dbs=[Database(path) for _ in range(12)]
    barrier=threading.Barrier(len(dbs))
    def observe(i):
        barrier.wait(10)
        return dbs[i].record_entry_fill_observation(campaign,armed['client_order_id'],order)
    try:
        with ThreadPoolExecutor(max_workers=len(dbs)) as pool: observed=list(pool.map(observe,range(len(dbs))))
        assert len(observed)==12 and all(row==observed[0] for row in observed)
        assert bot.db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE event='ENTRY_FILL_OBSERVATION'").fetchone()[0]==1
        assert bot.db.state_get('entry_fill_audit:'+exchange.symbol)==armed['client_order_id']
    finally:
        for db in dbs:db.conn.close()
    assert bot.recover()['ok']
    saved=bot.engine.load_campaign(armed['campaign_id'])
    assert len(saved.tags['verified_entry_risk_components'])==1
    assert saved.position_qty==abs(exchange.amount)

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r81_other_obligation_conflict_cannot_be_erased_by_valid_finalization(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry()
    with monkeypatch.context() as fault:
        def fail(*a,**kw):raise RuntimeError('interrupted final audit')
        fault.setattr(bot,'_audit_confirmed_futures_risk',fail)
        bot._reconcile_pending()
    owner=bot.engine.load_campaign(armed['campaign_id'])
    receipt=bot.client.get_order(exchange.symbol,orig_client_order_id=armed['client_order_id'],conditional=True)
    different={**receipt,'clientOrderId':'OTHER_OBLIGATION','orderId':'algo:999'}
    with pytest.raises(RuntimeError,match='ENTRY_FILL_'):
        bot.db.record_entry_fill_observation(owner,'OTHER_OBLIGATION',different)
    assert bot.db.state_get('entry_fill_audit:'+exchange.symbol)==armed['client_order_id']
    assert bot.db.state_get('entry_fill_conflict:'+exchange.symbol)=='RECONCILIATION_REQUIRED'
    assert not bot.recover()['ok']
    assert bot._pending_entries()==[(exchange.symbol,armed['client_order_id'])]
    assert bot.db.state_get('entry_fill_conflict:'+exchange.symbol)=='RECONCILIATION_REQUIRED'
    assert len(bot.engine.load_campaign(armed['campaign_id']).tags['verified_entry_risk_components'])==1
    assert bot.db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE event='ENTRY_FILL_RISK_FINALIZED'").fetchone()[0]==0
