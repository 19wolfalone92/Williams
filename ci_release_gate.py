#!/usr/bin/env python3
"""Fast, stdlib-only release contract gate for Williams Futures."""
from __future__ import annotations

import ast
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent
EXPECTED_VERSION = (ROOT / "VERSION").read_text(encoding="utf-8").strip()


def read(path: str) -> str:
    p = ROOT / path
    assert p.is_file(), f"missing required file: {path}"
    return p.read_text(encoding="utf-8", errors="replace")


def must(text: str, needle: str, where: str) -> None:
    assert needle in text, f"{where}: missing {needle!r}"


def must_not(text: str, needle: str, where: str) -> None:
    assert needle not in text, f"{where}: forbidden {needle!r}"


def main() -> None:
    assert re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", EXPECTED_VERSION), "invalid release VERSION"
    gradle_version = re.search(r'versionName\s*=\s*"([^"]+)"', read("app/build.gradle.kts"))
    assert gradle_version and gradle_version.group(1) == EXPECTED_VERSION, "Android release version mismatch"
    server_versions = [ast.literal_eval(node.value) for node in ast.parse(read("server.py")).body
                       if isinstance(node, ast.Assign) and any(isinstance(t, ast.Name) and t.id == "VERSION"
                                                               for t in node.targets)]
    assert server_versions == [EXPECTED_VERSION], "Python API release version mismatch"
    core_files = (
        "trading_config.py",
        "campaign_model.py",
        "campaign_engine.py",
        "futures_williams_runtime.py",
        "binance_futures_client.py",
        "server.py",
        "db.py",
        "execution_barrier.py",
        "williams_signals.py",
        "test_williams_causality_contract.py",
        "test_testnet_release_gate.py",
        "risk_engine.py",
        "test_risk_engine.py",
    )
    for path in core_files:
        ast.parse(read(path), filename=path)

    # P09 must execute real authenticated market-data checks, not be represented
    # only by an offline checklist label.
    testnet_gate = read("test_testnet_release_gate.py")
    for needle in (
        "def _validate_h1_market_snapshot",
        'client.mark_price(item)',
        'client.klines(item, "1h", limit=3)',
        "market_data_checked",
        "test_read_only_market_gate_rejects_stale_mark_price",
        "test_read_only_market_gate_rejects_stale_closed_h1_candle",
        "test_read_only_market_gate_rejects_inconsistent_ohlc",
    ):
        must(testnet_gate, needle, "test_testnet_release_gate.py")

    env = read(".env.example")
    for needle in (
        "TESTNET=true",
        "ALLOW_LIVE=false",
        "DRY_RUN=true",
        "MAX_DAILY_LOSS_PCT=0.03",
        "RISK_PER_TRADE_PCT=0.0025",
        "MAX_CONSECUTIVE_LOSSES=3",
        "MAX_TRADES_PER_DAY=0",
        "COOLDOWN_MINUTES=0",
        "BINANCE_MARKET=futures_usdt",
        "FUTURES_LEVERAGE=2",
        "FUTURES_MARGIN_TYPE=ISOLATED",
        "FUTURES_FORCE_ONE_WAY=true",
        "FUTURES_APPROVED_SYMBOLS=BTCUSDT,ETHUSDT,BNBUSDT,SOLUSDT,XRPUSDT,DOGEUSDT,ADAUSDT,LINKUSDT,AVAXUSDT,LTCUSDT,SUIUSDT,NEARUSDT,DOTUSDT,TRXUSDT,BCHUSDT",
        "WILLIAMS_SYMBOLS=BTCUSDT,ETHUSDT,BNBUSDT,SOLUSDT,XRPUSDT,DOGEUSDT,ADAUSDT,LINKUSDT,AVAXUSDT,LTCUSDT,SUIUSDT,NEARUSDT,DOTUSDT,TRXUSDT,BCHUSDT",
        "EXECUTION_TIMEFRAME=1h",
        "STRUCTURAL_TIMEFRAMES=1d,4h,1h,15m",
        "ALLOW_LONG=true",
        "ALLOW_SHORT=true",
        "TAKE_PROFIT_PCT=0.0",
        "CAMPAIGN_TRAIL_BARS=5",
        "MAX_OPEN_POSITIONS=10",
        "MAX_TOTAL_RISK_PCT=0.006",
        "MAX_RISK_PER_TRADE_PCT=0.0025",
    ):
        must(env, needle, ".env.example")

    cfg = read("trading_config.py")
    must(cfg, "WILLIAMS_SYMBOLS must match the approved fifteen-symbol Futures universe", "trading_config.py")
    must(cfg, "AUTO_SCAN_SYMBOLS cannot override the fixed Futures universe", "trading_config.py")
    must(cfg, "EXECUTION_TIMEFRAME must be H1", "trading_config.py")
    must(cfg, "STRUCTURAL_TIMEFRAMES must be D1,H4,H1,M15", "trading_config.py")
    must(cfg, 'parse_leverage(source.get("FUTURES_LEVERAGE", "2"))', "trading_config.py")
    must(cfg, 'FUTURES_SYMBOL_LEVERAGES', "trading_config.py")
    must(cfg, 'FUTURES_MARGIN_TYPE must be ISOLATED', "trading_config.py")
    must(cfg, 'FUTURES_FORCE_ONE_WAY must remain enabled', "trading_config.py")
    must(cfg, 'max_daily_loss_pct=max(0.0, min(0.03,', "trading_config.py")
    must(cfg, "futures_leverage=futures_leverage", "trading_config.py")
    must(cfg, "futures_margin_type=futures_margin_type", "trading_config.py")
    must(cfg, "futures_force_one_way=futures_force_one_way", "trading_config.py")
    must(cfg, "max_consecutive_losses=3,", "trading_config.py")
    for needle in (
        'market: str = "futures_usdt"',
        "futures_leverage: int = 2",
        'futures_margin_type: str = "ISOLATED"',
        "futures_force_one_way: bool = True",
        "allow_long: bool = True",
        "allow_short: bool = True",
        'market = str(source.get("BINANCE_MARKET", "futures_usdt"))',
        'risk_key = "MAX_RISK_PER_TRADE_PCT"',
        "min(0.0025",
        "min(0.03",
    ):
        must(cfg, needle, "trading_config.py")

    model = read("campaign_model.py")
    for needle in (
        "class PendingSignal",
        "class CampaignState",
        "class SignalState",
        "RECONCILE_REQUIRED =",
        "TRIGGERED =",
        "FILLED =",
    ):
        must(model, needle, "campaign_model.py")

    engine = read("campaign_engine.py")
    for needle in (
        "def choose_initial_signal",
        's.side in {"BUY", "SELL"}',
        "def arm_entry",
        "def arm_add_on",
    ):
        must(engine, needle, "campaign_engine.py")

    risk = read("risk_engine.py")
    must(
        risk,
        "structural invalidation stop is required; ATR fallback is forbidden",
        "risk_engine.py",
    )
    must(risk, "stop_price = structural_stop", "risk_engine.py")
    must(risk, "max_daily_loss_pct: float = 0.03", "risk_engine.py")
    must(risk, "min(0.03, raw_daily_loss)", "risk_engine.py")
    must_not(risk, "entry - fallback_stop_distance", "risk_engine.py")
    must_not(risk, "entry + fallback_stop_distance", "risk_engine.py")

    causality_test = read("test_williams_causality_contract.py")
    for needle in (
        "def test_executable_indicator_values_are_prefix_causal",
        "def test_fractal_confirmation_is_not_backdated_to_the_pivot",
        "def test_canonical_futures_contract_keeps_both_directions_and_exact_universe",
        "confirmed_up_level",
        "confirmed_down_level",
    ):
        must(causality_test, needle, "test_williams_causality_contract.py")

    strategy = read("strategy.py")
    for needle in (
        "def canonical_indicator_config_from_env(env=os.environ)",
        "CANONICAL_WILLIAMS_INDICATOR_PARAMS",
        "Non-canonical Williams indicator parameters are blocked",
        "def _profitunity_window(volume_up, mfi_up, valid=None, *, volume_down, mfi_down)",
        '"fractal_up_confirmed"',
        '"confirmed_up_center_index"',
        '"confirmed_up_group_start_index"',
        '"mfi_proxy_valid"',
        '"profitunity_macd_line"',
        '"profitunity_macd_signal"',
        '"profitunity_macd_histogram"',
        '"gator_upper"',
        '"gator_lower"',
        '"gator_state"',
        '"balance_line"',
        '"balance_line_side"',
        '"UNKNOWN"',
    ):
        must(strategy, needle, "strategy.py")

    signals = read("williams_signals.py")
    for needle in (
        "def extract_long_signal_specs",
        "def extract_short_signal_specs",
        "def _latest_super_ao",
        "def _latest_reversal",
        "confirmed_up_center_index",
        "confirmed_up_group_start_index",
        "fractal_up_confirmed",
        "trigger <= float(current_teeth)",
        "trigger >= float(current_teeth)",
        'levels = _tc2_exact_price_bar_levels("LONG", trigger_base, protective, tick)',
        'levels = _tc2_exact_price_bar_levels("SHORT", trigger_base, protective, tick)',
        "levels[0] > max(current_teeth, 0.0)",
        "levels[0] < current_teeth",
        "tick = _verified_exchange_tick(tick_size)",
        'trigger = _source_exact_one_tick(trigger_base, tick, above=direction == "LONG")',
        "trigger<=current_teeth if is_long else trigger>=current_teeth",
        "side=side",
    ):
        must(signals, needle, "williams_signals.py")

    geometry=read("williams_market_geometry.py")
    for needle in ("def angulation_evidence", "def alligator_phases", "def ntd_initial_context",
                   "MOUTH_ANCHORED_EDGE_SLOPES", "PRICE_PATH_NOT_STEEPER"):
        must(geometry,needle,"williams_market_geometry.py")
    # Original TC2/NTD texts compare the executed fractal STOP price against Teeth.
    # Prevent a reintroduction of Python/Android false-blocking on the pivot alone.
    must(geometry, "sign*(trigger-teeth[i])>0", "williams_market_geometry.py")
    must_not(signals, "trigger_base <= float(current_teeth)", "williams_signals.py")
    must_not(signals, "trigger_base >= float(current_teeth)", "williams_signals.py")
    futures = read("futures_williams_runtime.py")
    must(futures, "canonical_indicator_config_from_env()", "futures_williams_runtime.py")
    must(futures, "_signal_profile_entry_block_reason(profile)", "futures_williams_runtime.py")
    must(futures, "def _signal_profile_entry_block_reason(profile: str) -> str", "futures_williams_runtime.py")
    must(futures, 'payload.get("strategy_profile",TC2)!=campaign.tags.get("strategy_profile",TC2)', "futures_williams_runtime.py")
    must(futures, 'market_on_close_reason(', "futures_williams_runtime.py")
    coordinator_editions=read("app/src/main/java/com/williamsbot/NativeFuturesCampaignCoordinator.kt")
    must(coordinator_editions,'Addition campaign/profile identity mismatch',"NativeFuturesCampaignCoordinator.kt")
    must(coordinator_editions,'Market exposure requires an owned NTD close event or TC2 confirmed-flat reversal',"NativeFuturesCampaignCoordinator.kt")
    must(coordinator_editions,'if(isReversal) checkBookReversalDoor(plan,currentIntents,adapter,true)',"TC2 reversal final exchange door")
    must(coordinator_editions,'"TC2_REVERSAL_OLD_ORDERS_NOT_CLEANED_UP"',"TC2 reversal cleanup fence")
    reversal=read("app/src/main/java/com/williamsbot/WilliamsTc2Reversal.kt")
    for proof in ('"EXIT_CONFIRMED"','"FILLED"','"executed_qty"','"position_before_qty"',
                  '"reversal_owner_id"','"TC2_REVERSAL_TRIGGER_TOO_FAR_NO_CHASING"'):
        must(reversal,proof,"TC2 confirmed-flat reversal contract")
    must(coordinator_editions,'exchange quantity cannot be attributed',"NativeFuturesCampaignCoordinator.kt")
    must(futures, "default_symbols = DEFAULT_FUTURES_SYMBOLS", "futures_williams_runtime.py")
    must(futures, "tuple(approved) != DEFAULT_FUTURES_SYMBOLS", "futures_williams_runtime.py")
    must(futures, '("LONG",long_specs,long_htf)', "futures_williams_runtime.py")
    must(futures, '("SHORT",short_specs,short_htf)', "futures_williams_runtime.py")
    must(futures, '_env_bool("ALLOW_LONG", True)', "futures_williams_runtime.py")
    must(futures, '_env_bool("ALLOW_SHORT", True)', "futures_williams_runtime.py")
    must(futures, 'result.sort(key=lambda c: (-c.score, -c.signal.signal_bar_time_ms, c.symbol, c.side))', "futures_williams_runtime.py")
    must(futures, "self.config.futures_leverage", "futures_williams_runtime.py")
    must(futures, "self.config.futures_margin_type", "futures_williams_runtime.py")
    must(futures, "portfolio_risk_limit_pct=self.config.max_total_risk_pct", "futures_williams_runtime.py")
    must(futures, "campaign_risk_limit_pct=self.config.campaign_risk_limit_pct", "futures_williams_runtime.py")
    must(futures, "self.max_open_positions = self.config.max_open_positions", "futures_williams_runtime.py")
    must(futures, 'self.htf_interval = os.getenv("HTF_INTERVAL", "4h").strip().lower()', "futures_williams_runtime.py")
    must(futures, 'HTF_INTERVAL must be H4 for the canonical Williams campaign', "futures_williams_runtime.py")
    must_not(futures, 'int(os.getenv("MAX_OPEN_POSITIONS"', "futures_williams_runtime.py")
    must_not(futures, 'os.getenv("FUTURES_LEVERAGE"', "futures_williams_runtime.py")
    must_not(futures, 'os.getenv("FUTURES_MARGIN_TYPE"', "futures_williams_runtime.py")
    for needle in (
        "class FuturesWilliamsScanner",
        "class FuturesWilliamsRuntime",
        "PendingSignal",
        "SignalState.VALIDATED",
        'order_type="STOP_MARKET"',
        "reduce_only=True",
        "def _replace_protection",
        "def _reconcile_pending",
        "def _finalize_confirmed_exchange_exit",
        "def recover",
        "def process",
        "FUTURES_LIQUIDATION_BUFFER_PCT",
    ):
        must(futures, needle, "futures_williams_runtime.py")
    must_not(futures, "client.cancel_replace(", "futures_williams_runtime.py")

    client = read("binance_futures_client.py")
    for needle in (
        "/fapi/v1/order",
        "/fapi/v3/account",
        "/fapi/v3/positionRisk",
        "positionAmt",
        "reduceOnly",
        "STOP_MARKET",
    ):
        must(client, needle, "binance_futures_client.py")

    server = read("server.py")
    must(server, '"symbols_configured": int(scanner_cache["symbols_configured"])', "server.py")
    must(server, "'scanner_universe': list(t.config.symbols)", "server.py")
    must(server, '"long_candidates": int(scanner_cache["long_candidates"])', "server.py")
    must(server, '"short_candidates": int(scanner_cache["short_candidates"])', "server.py")
    must(server, "'futures_leverage': t.config.futures_leverage", "server.py")
    must(server, "'futures_margin_type': t.config.futures_margin_type", "server.py")
    must(server, "'allow_long': t.config.allow_long", "server.py")
    must(server, "'allow_short': t.config.allow_short", "server.py")
    for needle in (
        "FuturesWilliamsRuntime",
        "BinanceFuturesClient",
        "BINANCE_MARKET",
        "USDⓈ-M Futures",
    ):
        must(server, needle, "server.py")

    legacy_runtime = read("app/src/main/java/com/williamsbot/StandaloneRuntime.kt")
    futures_market_data = read("app/src/main/java/com/williamsbot/BinanceUsdMFuturesMarketData.kt")
    must(futures_market_data, '"SUIUSDT", "NEARUSDT", "DOTUSDT", "TRXUSDT", "BCHUSDT"', "BinanceUsdMFuturesMarketData.kt")
    must(futures_market_data, "internal const val MAX_FUTURES_CAMPAIGNS = 10", "BinanceUsdMFuturesMarketData.kt position-slot contract")
    must(legacy_runtime, "private val coreSymbols = APPROVED_FUTURES_SYMBOLS", "StandaloneRuntime.kt one-source universe")
    must(legacy_runtime, "private val maxScanSymbols = coreSymbols.size", "StandaloneRuntime.kt 15-symbol scanner")
    must(legacy_runtime, "get() = MAX_FUTURES_CAMPAIGNS", "StandaloneRuntime.kt unchanged 10-position ceiling")
    must(coordinator_editions, "maxPositions = MAX_FUTURES_CAMPAIGNS", "NativeFuturesCampaignCoordinator.kt unchanged 10-position ceiling")
    must(cfg, "MAX_FUTURES_OPEN_POSITIONS = 10", "trading_config.py unchanged position ceiling")
    must(legacy_runtime, "in-process Futures Runtime API; no remote execution dependency", "StandaloneRuntime.kt")
    must(legacy_runtime, "private val executionStore = FuturesExecutionStore(context)", "StandaloneRuntime.kt")
    must(legacy_runtime, "wss://demo-fstream.binance.com/market/stream?streams=", "StandaloneRuntime.kt")
    must(legacy_runtime, "wss://demo-fstream.binance.com/public/stream?streams=", "StandaloneRuntime.kt")
    must(legacy_runtime, "wss://demo-fstream.binance.com/private/ws", "StandaloneRuntime.kt")
    must(read("app/src/main/java/com/williamsbot/BinanceUserDataStream.kt"), '&events=" + EVENT_TYPES', "BinanceUserDataStream.kt")
    futures_user_stream_contract = read("app/src/main/java/com/williamsbot/BinanceUserDataStream.kt")
    must(futures_user_stream_contract, "FUTURES_USER_STREAM_EVENT_FILTER", "BinanceUserDataStream.kt")
    must(futures_user_stream_contract, "ORDER_TRADE_UPDATE/ACCOUNT_UPDATE/ALGO_UPDATE/ACCOUNT_CONFIG_UPDATE/CONDITIONAL_ORDER_TRIGGER_REJECT/TRADE_LITE/MARGIN_CALL/STRATEGY_UPDATE/GRID_UPDATE/listenKeyExpired/serverShutdown", "BinanceUserDataStream.kt")
    must(futures_user_stream_contract, "recognizedFuturesPrivateEventType", "BinanceUserDataStream.kt known protocol")
    for known_private_event in ("TRADE_LITE", "MARGIN_CALL", "STRATEGY_UPDATE", "GRID_UPDATE"):
        must(futures_user_stream_contract, known_private_event, "BinanceUserDataStream.kt known event")
    must(futures_user_stream_contract, "PRIVATE_STREAM_UNRECOGNIZED_EVENT_ENVELOPE", "BinanceUserDataStream.kt fail-closed unknown")
    must_not(futures_user_stream_contract, "ORDER_TRADE_UPDATE,ACCOUNT_UPDATE,ALGO_UPDATE", "BinanceUserDataStream.kt")
    must(legacy_runtime, "marketWebSocketFresh()", "StandaloneRuntime.kt")
    must(legacy_runtime, "publicWebSocketFresh()", "StandaloneRuntime.kt")
    must(legacy_runtime, "userStreamConnected &&", "StandaloneRuntime.kt")
    must(legacy_runtime, "!userStreamSyncRequired", "StandaloneRuntime.kt")
    futures_user_stream = read("app/src/main/java/com/williamsbot/BinanceUserDataStream.kt")
    must(futures_user_stream, '"/fapi/v1/listenKey"', "BinanceUserDataStream.kt")
    must_not(futures_user_stream, "userDataStream.subscribe.signature", "BinanceUserDataStream.kt")
    must(futures_user_stream, 'webSocket.close(1011, "event_handler_failed")', "BinanceUserDataStream.kt")
    must(futures_user_stream, "closed.countDown()", "BinanceUserDataStream.kt")
    must(futures_user_stream, "private val restartRequested = AtomicBoolean(false)", "BinanceUserDataStream.kt")
    must(futures_user_stream, "private fun workerExited(finishedWorker: Thread)", "BinanceUserDataStream.kt")
    must(futures_user_stream, "if (stopping.get()) restartRequested.set(true)", "BinanceUserDataStream.kt")

    # OkHttp Kotlin accessors are compiler errors under the current Kotlin toolchain.
    for path in (
        "app/src/main/java/com/williamsbot/BinanceUsdMFuturesMarketData.kt",
        "app/src/main/java/com/williamsbot/BinanceUsdMFuturesTestnetAdapter.kt",
        "app/src/test/java/com/williamsbot/BinanceUsdMFuturesMarketDataTest.kt",
    ):
        source = read(path)
        for obsolete in ("HttpUrl.parse(", "response.body()", "response.code()", "MediaType.parse(", "ResponseBody.create(", "chain.request().url()"):
            must_not(source, obsolete, path)

    runtime_source = read("app/src/main/java/com/williamsbot/StandaloneRuntime.kt")
    # Public reads are allow-listed and the legacy signed transport is gone.
    # All signed account/order mutations use the dedicated USD-M Futures adapter.
    must(runtime_source, "normalizeFuturesPublicPath(path)", "StandaloneRuntime.kt Futures public route allowlist")
    must_not(runtime_source, "private fun signedRequest(", "StandaloneRuntime.kt legacy signed transport removed")
    must_not(runtime_source, "private fun signedAccount()", "StandaloneRuntime.kt legacy account transport removed")
    must_not(runtime_source, "/api/v3/", "StandaloneRuntime.kt must not contain Spot API routes")
    must_not(runtime_source, 'getBody("/api/v3/', "StandaloneRuntime.kt public reads must not use Spot routes")
    adapter_source = read("app/src/main/java/com/williamsbot/BinanceUsdMFuturesTestnetAdapter.kt")
    must(adapter_source, 'request("GET", "/fapi/v3/account"', "Futures adapter account endpoint")
    must(adapter_source, '"/fapi/v1/algoOrder"', "Futures adapter conditional order endpoint")
    must(adapter_source, '"/fapi/v1/order"', "Futures adapter regular order endpoint")
    route_test = read("app/src/test/java/com/williamsbot/BinanceUsdMFuturesMarketDataTest.kt")
    must(route_test, "legacySpotPublicRoutesAreRejectedInsteadOfTranslated", "Futures route allowlist regression test")
    must(runtime_source, "internal fun conservativeRiskReservation", "StandaloneRuntime.kt")
    must(runtime_source, "futuresMarketData.isCandleClosed(closeTime, exchangeNowMs)", "StandaloneRuntime.kt")
    must(runtime_source, "futuresMarketData.isKlineOpenTimeClosed(it.t, frame, exchangeNowMs)", "StandaloneRuntime.kt")
    must(runtime_source, "futuresMarketData.klineCloseTimeMs(candle.t, frame)", "StandaloneRuntime.kt")
    market_data_source = read("app/src/main/java/com/williamsbot/BinanceUsdMFuturesMarketData.kt")
    must(market_data_source, "internal fun klineCloseTimeMs(openTimeMs: Long, interval: String)", "BinanceUsdMFuturesMarketData.kt")
    must(market_data_source, 'if (interval == "1M")', "BinanceUsdMFuturesMarketData.kt")
    must(market_data_source, "Calendar.MONTH", "BinanceUsdMFuturesMarketData.kt")
    must(market_data_source, "internal fun isLastClosedCandleCurrent", "BinanceUsdMFuturesMarketData.kt")
    must(runtime_source, "futuresMarketData.isLastClosedCandleCurrent(last.t, frame, nowMs)", "StandaloneRuntime.kt interval-aware cache freshness")
    must(runtime_source, "APPROVED_FUTURES_KLINE_INTERVALS", "StandaloneRuntime.kt chart interval contract")
    # Old implementation restarted backward pagination at 'now' on every boot,
    # repeatedly downloading the same pages. Resumable archival data must use
    # the oldest DURABLY saved candle as a strict backward cursor.
    must(runtime_source, "val previousOldest = historyStore.oldest(normalizedSymbol, frame)", "StandaloneRuntime.kt resumable history cursor")
    must(runtime_source, "else futuresMarketData.exchangeNowMs()", "StandaloneRuntime.kt first history fetch")
    must(runtime_source, "endTime = oldestPageTime - 1L", "StandaloneRuntime.kt backward pagination")
    must(runtime_source, "startTime = newest + 1L", "StandaloneRuntime.kt forward gap catch-up")
    must(runtime_source, "private fun schedulePersistentHistoryBackfill", "StandaloneRuntime.kt asynchronous phone archival")
    must_not(
        runtime_source,
        "((it.entry - it.stop) / it.entry).coerceAtLeast(0.0)",
        "StandaloneRuntime.kt",
    )
    must_not(
        runtime_source,
        "((p.entry - p.stop) / p.entry).coerceAtLeast(0.0)",
        "StandaloneRuntime.kt",
    )
    must_not(
        runtime_source,
        "if (closeTime >= System.currentTimeMillis())",
        "StandaloneRuntime.kt",
    )
    market_test = read("app/src/test/java/com/williamsbot/BinanceUsdMFuturesMarketDataTest.kt")
    must(market_test, "signalFreshnessUsesExchangeNowNotDecisionCandleOpen", "BinanceUsdMFuturesMarketDataTest.kt")
    must(market_test, "closedCandleBoundaryUsesExchangeTimeAndNeverAdmitsTheFormingCandle", "BinanceUsdMFuturesMarketDataTest.kt")
    must(market_test, "liveCandleOpenTimeFilterNeverReturnsFormingOrFutureCandles", "BinanceUsdMFuturesMarketDataTest.kt")
    risk_test = read("app/src/test/java/com/williamsbot/ReservedRiskBudgetTest.kt")
    for needle in (
        "validStoredRiskReservationIsPreservedWithinPortfolioCap",
        "missingOrInvalidRiskReservationConsumesTheRemainingCampaignBudget",
        "invalidPortfolioCapFailsClosed",
    ):
        must(risk_test, needle, "ReservedRiskBudgetTest.kt")
    must(runtime_source, "FUTURES_DAILY_BASELINE_UNKNOWN", "StandaloneRuntime.kt")
    must(runtime_source, "canInitializeDailyRiskBaseline", "StandaloneRuntime.kt")
    must(runtime_source, "observeFuturesEquityFromPersistedBaseline", "StandaloneRuntime.kt")
    must(runtime_source, "AUTOMATIC FUTURES EQUITY CIRCUIT BREAKER", "StandaloneRuntime.kt")
    must(runtime_source, 'persistSafetyFlag("kill_latched", true)', "StandaloneRuntime.kt")
    must(runtime_source, "5% Futures equity circuit breaker tripped", "StandaloneRuntime.kt")
    must(runtime_source, "internal fun futuresAccountEquity", "StandaloneRuntime.kt")
    must(runtime_source, "internal fun isSignalFresh", "StandaloneRuntime.kt")
    must(runtime_source, "internal fun smmaSeededValues", "StandaloneRuntime.kt")
    must(runtime_source, "internal fun awesomeOscillatorAt", "StandaloneRuntime.kt")
    must(runtime_source, "williamsAlligatorLine(candles, 13, 8)", "StandaloneRuntime.kt")
    must(runtime_source, "williamsAlligatorLine(candles, 8, 5)", "StandaloneRuntime.kt")
    must(runtime_source, "williamsAlligatorLine(candles, 5, 3)", "StandaloneRuntime.kt")
    must_not(runtime_source, "williamsAlligatorCurrentLine", "StandaloneRuntime.kt")
    # Super AO (WM2) is independent of the WM3/fractal filter; verify that
    # Android uses the actual third rising AO bar and rejects already-consumed
    # stop triggers instead of allowing a late entry after a scanner gap.
    must(runtime_source, "val signalIndex = candles.lastIndex - (streak - 3)", "StandaloneRuntime.kt WM2")
    must(runtime_source, "fun triggerStillPending(signalIndex: Int, trigger: Double): Boolean", "StandaloneRuntime.kt trigger chronology")
    must(runtime_source, "triggerStillPending(signalIndex, trigger)", "StandaloneRuntime.kt WM2 trigger")
    must(runtime_source, 'selectWilliamsPendingFractal("LONG",waveBars,teethS,tick)', "StandaloneRuntime.kt WM3 trigger")
    must(runtime_source, "triggerStillPending(i, trigger)", "StandaloneRuntime.kt WM1 trigger")
    must_not(runtime_source, "priorFractalValid", "StandaloneRuntime.kt WM2")
    must(runtime_source, "val rawWorkCandles = candles", "StandaloneRuntime.kt H1 decision series")
    must_not(runtime_source, "getOrElse { candles }", "StandaloneRuntime.kt H1 fallback")
    must(runtime_source, '.put("take_profit_pct", 0.0)', "StandaloneRuntime.kt canonical Futures settings")
    setup_source=read("app/src/main/java/com/williamsbot/WilliamsSetupRules.kt")
    # TC2 chapter 11 (PDF pp.147-149): validate the triggered price beyond
    # red Teeth, not the raw pivot before its +1/-1 tick breakout buffer.
    # The older pivot-based release string check incorrectly forbade this fix.
    for needle in ("trigger<=teeth.last()", "trigger>=teeth.last()", "if (value==p) { start=j;count=0 }",
                   "val trigger=williamsBookExactPriceTick(p,tick,above=long)",
                   "val protective=williamsBookExactPriceTick(opposite,tick,above=!long)",
                   "val confirmation=next-1", "bars[it].h>=trigger", "bar.h<mouth.min()"):
        must(setup_source,needle,"WilliamsSetupRules.kt confirmed book setup")
    must_not(setup_source, "p<=teeth.last()", "TC2 breakout-vs-formation book contract")
    teeth_source=read("app/src/main/java/com/williamsbot/WilliamsBookH1EntryPolicy.kt")
    must(teeth_source, "if(entry>teeth)", "WM3 actual LONG breakout beyond current Teeth")
    must(teeth_source, "if(entry<teeth)", "WM3 actual SHORT breakout beyond current Teeth")
    # R104/R105 moved the exact AO arithmetic to a shared core. Verify
    # both production delegation and the original 5/34-window semantics.
    must(runtime_source, "return exactMedianAoAt(medianPrices,index)", "StandaloneRuntime.kt median AO delegation")
    must(runtime_source, "exactAoAt(candles, index)", "StandaloneRuntime.kt source AO delegation")
    exact_ao = read("app/src/main/java/com/williamsbot/WilliamsExactAo.kt")
    for needle in ("if (index < 33 || index >= candles.size)",
                   "for (i in index - 33..index)",
                   "if (i >= index - 4) fast = fast.add(sum)",
                   "fast.multiply(BigDecimal.valueOf(34)).subtract(slow.multiply(BigDecimal.valueOf(5)))",
                   ".divide(BigDecimal.valueOf(340)",
                   "val window=values.subList(index-33,index+1)",
                   "window.takeLast(5)"):
        must(exact_ao, needle, "Canonical exact AO 5/34 period contract")
    must_not(runtime_source, "medians.subList(index - 34, index + 1).average()", "StandaloneRuntime.kt")
    indicator_test = read("app/src/test/java/com/williamsbot/WilliamsIndicatorParityTest.kt")
    for needle in (
        "smmaUsesTheFirstPeriodSmaAsItsSeed",
        "displayedLineAtCurrentCandleUsesOnlyPastSmmaValue",
        "awesomeOscillatorUsesExactlyThirtyFourAndFiveMedianPrices",
        "invalidPeriodIsRejectedAndNonFiniteWindowsFailClosed",
    ):
        must(indicator_test, needle, "WilliamsIndicatorParityTest.kt")

    hierarchy_source = read("app/src/main/java/com/williamsbot/WilliamsWaveHierarchy.kt")
    must(hierarchy_source, 'williamsRequiredWaveFrames = listOf("1d", "4h", "1h", "15m")',
         "Wave hierarchy must require all D1/H4/H1/M15 market degrees")
    must(hierarchy_source, "closedWilliamsWaveBars(frames[frame].orEmpty(),frame,asOf)",
         "Every wave passport delegates to the canonical closed-bar policy")
    closed_bar_policy = read("app/src/main/java/com/williamsbot/WilliamsClosedBarPolicy.kt")
    must(closed_bar_policy, "val closed = bars.filter { it.t <= asOf - duration }",
         "Every wave passport excludes unclosed bars")
    must(closed_bar_policy, 'asOf - (closed.last().t + duration) < duration',
         "Every wave passport must use latest genuinely closed bar")
    must(closed_bar_policy, '"STALE_CLOSED_HISTORY"', "Missing latest closed bar is rejected")
    must(runtime_source,'for (frame in (williamsRequiredWaveFrames + "6h").distinct())',
         "Preserve 6h as independent context, not 4h parent")
    must(runtime_source,'.put("wm1_ao_color_is_mandatory",true)',
         "TC2 PDF125 expects old-trend AO; PDF131 makes this a qualified countertrend signal")
    must(runtime_source,"if (wm1AoBlocker==null &&",
         "WM1 must retain prior-trend AO and price/angulation source gates")
    python_signals=read("williams_signals.py")
    must(python_signals,'first_wise_man_ao_blocker(',
         "TC2 PDF131 AO countertrend qualification must match Kotlin/Python")
    wm1_tests=read("tests/test_williams_market_geometry.py")
    must(wm1_tests,"test_tc2_first_wise_man_reversal_extractor_rejects_nonopposite_ao",
         "Python TC2 WM1 source-qualified AO tests")
    must(read("app/src/test/java/com/williamsbot/WilliamsWaveHierarchyTest.kt"),
         "allFourRequiredFramesRejectMissingLatestClosedBarAndIgnoreUnclosedFuture",
         "D1/H4/H1/M15 no-lookahead freshness tests")
    must(read("app/src/test/java/com/williamsbot/WilliamsMarketGeometryTest.kt"),
         "tc2Wm1Pdf125And131RequireOldTrendAoForCountertrendEntry",
         "Kotlin TC2 WM1 PDF131 source qualification")
    for needle in ("TIME_AND_PRICE_CONTAINMENT", "COMPETING_SENIOR_IMPULSE_UNRESOLVED",
                   "CORRECTION_HISTORY_INCOMPLETE", "MOMENTUM_FADE_BEFORE_PIVOT"):
        must(hierarchy_source, needle, "WilliamsWaveHierarchy.kt")
    for needle in ("reviewWilliamsTc2StopTightening(", "triggeredOpposingSignal(",
                   "CORRECTION_PARENT_INVALIDATED", "williamsCorrectionPriceAllowed("):
        must(runtime_source, needle, "StandaloneRuntime.kt causal wave/management integration")
    trail_review = read("app/src/main/java/com/williamsbot/WilliamsStopTrailReview.kt")
    for needle in ("planWilliamsCampaignStop(", "FIVE_CLOSED_H1_BARS_AFTER_ENTRY_NOT_YET_AVAILABLE",
                   "H4_CORRECTION_CAUTION_RETAIN_EXCHANGE_STOP", "CANDIDATE_STOP_INSIDE_H1_PRICE_NOISE",
                   "wave_hypotheses_can_authorize_orders", "closedWilliamsWaveBars("):
        must(trail_review,needle,"TC2 H1/H4 evidence for voluntary stop tightening")
    # Real 25 Oct BTC/SOL/DOGE regressions: do not promote a fresh adverse
    # last-H1 shock into a same-candle trailing STOP. Audit must remain durable.
    for needle in (
        "UNCONFIRMED_H1_COUNTER_IMPULSE_RETAIN_SIGNED_STOP",
        "H1_ADVERSE_FIVE_BAR_CORRECTION_RETAIN_SIGNED_STOP",
        "h1_full_closed_source",
        "h4_full_closed_source",
        "full_source_is_exclusively_closed_at_asof",
    ):
        must(trail_review, needle, "TC2 causal H1 stop quality gate")
    # The numerical filters were extracted into Tc2StopDecisionCore. The
    # same multipliers, two-tick floor and shock veto must remain operative.
    stop_core = read("app/src/main/java/com/williamsbot/Tc2StopDecisionCore.kt")
    for needle in ('val bar=candidate.reason.startsWith("TC2_LAST_")',
                   "val fullRangeGuard=if(bar) 1.1 else 0.5",
                   "max(2.0*tick,med*fullRangeGuard)",
                   "williamsH1CounterImpulseVeto(direction,lastFive,last12H1)"):
        must(stop_core, needle, "TC2 causal H1 stop quality gate: shared core")
    for needle in ("val filters=tc2StopReviewFilters(direction,openedAtMs,mark,tick,h1,h4,barChoice.window,candidate)",
                   "val minDistance=filters.minDistance", "val h1Shock=filters.shock",
                   "distance<=minDistance", "h1Shock.block"):
        must(trail_review, needle, "TC2 causal H1 stop quality gate: production delegation")
    for source in (trail_review, stop_core):
        must_not(source, "minOf(med*0.5, mark*0.0015)",
                 "Unsafe 0.15% cap on H1 noise guard")
    for needle in (
        "auditStore.recordStopTrailDecision(",
        "\"PROPOSED_BEFORE_MUTATION\"",
        "\"EXCHANGE_NOT_CONFIRMED\"",
        "\"EXCHANGE_EXCEPTION_UNVERIFIED\"",
        "\"submitted_stop_price\"",
    ):
        must(runtime_source, needle, "Durable TC2 stop preflight / signed outcome")
    store = read("app/src/main/java/com/williamsbot/TradingAuditStore.kt")
    for needle in (
        "WILLIAMS_STOP_TRAIL_DECISION_V1",
        "stopTrailDecisionAuditEvent(",
        "stopTrailDeferredFingerprint(",
        "recentStopTrailDecisionEvents(",
        "stop.optString(\"clientAlgoId\")",
    ):
        must(store, needle, "Lossless signed stop audit contract")
    archive = read("app/src/main/java/com/williamsbot/DiagnosticsArchive.kt")
    must(archive, "stop_trail_decisions_full.json", "Complete TC2 diagnostic export")
    test_case = read("app/src/test/java/com/williamsbot/WilliamsStopTrailReviewTest.kt")
    must(test_case, "observedBtcSolDogeAdverseH1ImpulseIsNotPromotedToFreshStructuralStop",
         "Signed BTC/SOL/DOGE causal H1 regression")
    must(test_case, "actualTc2VoluntaryReviewDefersAdverseImpulseButNotRecoveredClose",
         "End-to-end TC2 review shock guard")
    must(test_case, "diag15FiveBarNearNoiseStopIsDeferredEvenWhenCampaignProfitable",
         "DIAG15 signed SL too-close regression")
    must(test_case, "fullH1RangeGuardIsDirectionSymmetricAndDoesNotDisableConfirmedStructure",
         "DIAG15 profitable LONG/SHORT H1 buffer safety")
    must(read("app/src/main/java/com/williamsbot/FuturesStopTrailPolicy.kt"),
         "window !in listOf(3,4,5)",
         "TC2 live stop executor must NEVER silently veto four-bar book method")
    adaptive_selector = read("app/src/main/java/com/williamsbot/Tc2AdaptiveBarChoice.kt")
    adaptive_core = read("app/src/main/java/com/williamsbot/Tc2AdaptiveBarChoiceCore.kt")
    for needle in ("chooseTc2AdaptiveBarWindow(", "STRONG_ORDERLY_H1_H4_IMPULSE_USE_THREE",
                   "MODERATE_ORDERLY_H1_H4_IMPULSE_USE_FOUR",
                   "UNCONFIRMED_OR_CORRECTING_MOMENTUM_KEEP_FIVE"):
        must(adaptive_core, needle, "TC2 adaptive 3/4/5 closed H1 bar policy")
    must(adaptive_selector, "automatic_window_selection_is_engineering_not_book_quote",
         "TC2 adaptive selection evidence is not a book quote")
    for needle in ("val barChoice=chooseTc2AdaptiveBarWindow(",
                   "window=barChoice.window",
                   "tc2_live_345_bar_choice",
                   "chosen_window_full_h1_bars_after_entry"):
        must(trail_review, needle, "TC2 3/4/5 live execution integration")
    adaptive_tests = read("app/src/test/java/com/williamsbot/Tc2AdaptiveBarChoiceTest.kt")
    for needle in ("strongH1AndAlignedH4ActuallyExecuteThreeBarBookWindowForLongAndShort",
                   "moderateH1AndAlignedH4ActuallyExecuteFourBarBookWindowForBothSides",
                   "slowWeakOrOpposingH4KeepsWiderFiveBarModeWithoutFakingBookRules",
                   "missingPostEntryBarsOrTamperedCandlesCannotPromoteThreeOrFour",
                   "eachBookBarWindowUsesClosedExtremesAndNeverWidensSignedStop"):
        must(adaptive_tests, needle, "TC2 verified 3/4/5 live stop regressions")
    must(read("app/src/test/java/com/williamsbot/StopTrailDecisionAuditEventTest.kt"),
         "signedStopIsMatchedAgainstActualSubmittedTickPriceNotFloatArtifacts",
         "Tick-exact signed Binance stop audit test")
    must(runtime_source, "TC2_STOP_REVIEW_DEFERRED",
         "Retain existing Binance STOP when H1/H4 evidence is insufficient")
    must(runtime_source,'exchangeClosed=k.optBoolean("x",false)',"StandaloneRuntime.kt final WS close proof")
    must(runtime_source,"val closed = closedNativeStrategyCandles(live)","StandaloneRuntime.kt closed-only strategy cache")
    must(runtime_source, "val freshSignals = candidate.campaignSignals.filter", "StandaloneRuntime.kt directional hypotheses")
    must(runtime_source, "williamsH1SignalTimeEligible(it.signalBarTimeMs,it.type,it.strategyProfile,contextNow)", "StandaloneRuntime.kt source-specific H1 validity")
    execution_policy = read("app/src/main/java/com/williamsbot/WilliamsExecutionPolicy.kt")
    must(execution_policy, "WILLIAMS_SOURCE_OBSERVATION_ONLY", "Source lifecycle admission policy")
    must(execution_policy, "H1_SNAPSHOT_STALE", "Structural validity still requires fresh H1 data")
    must(execution_policy, 'williamsExecutionProfiles = listOf(williamsTc2Profile)', 'TC2-only new exposure authority')
    must(execution_policy, 'williamsObserverProfiles = listOf(williamsNtdProfile,williamsCourseProfile)',
         'NTD and Course observation only')
    must(execution_policy, 'TC2_ONLY_NEW_EXPOSURE_V3', 'Source ownership policy version must revoke old NTD admission')
    must(coordinator_editions, 'williamsNewExposureBlocker(plan.strategyProfile)==null',
         'Exchange mutation door must reject NTD and Course entry plans')
    policy_py = read("williams_execution_policy.py")
    must(policy_py, 'EXECUTION_PROFILES = (TC2,)', 'Python new-risk policy must match Android')
    must(policy_py, 'OBSERVER_PROFILES = (NTD, COURSE)', 'NTD and Course must only observe in Python')
    must(policy_py, 'OWNED_LIFECYCLE_PROFILES = (TC2, NTD)',
         'Legacy NTD campaign safety management is distinct from admission')
    must(futures, 'if profile in OWNED_LIFECYCLE_PROFILES:',
         'Legacy NTD add-on preflight still enforces profit requirement')
    ntd_execution = read("app/src/main/java/com/williamsbot/WilliamsNtdExecution.kt")
    for needle in ("NTD_CLOSE_BOUND_CHANGED", "NTD_CLOSE_EXECUTABLE_QUOTE_OUTSIDE_BOUND", "NTD_FIRST_EXTERNAL_FRACTAL_REQUIRED"):
        must(ntd_execution, needle, "NTD final execution evidence")
    must(coordinator_editions, 'ntdCloseEntryDoor(plan,adapter)?.let { error(it) }', 'NTD final quote/bound guard')
    must(futures, 'self._revalidate_ntd_signal(campaign,intent)', 'Python NTD final closed-H1 source guard')
    must(runtime_source, 'sourceEvidence.filter { it.profile==signal.strategyProfile }', 'No cross-source opposition hybrid')

    must(runtime_source, "williamsBookInitialContextRank(", "StandaloneRuntime.kt TC2 H1 book-native initial-entry selection")
    must(runtime_source, "H1_CONTEXT_EVIDENCE_NOT_DURABLE", "StandaloneRuntime.kt source-context provenance")
    must(runtime_source, "private fun estimateManagedEquity(): Double =\n        liveFuturesEquity", "StandaloneRuntime.kt")
    equity_test = read("app/src/test/java/com/williamsbot/FuturesAccountEquityTest.kt")
    for needle in (
        "prefersAuthoritativeTotalMarginBalance",
        "fallsBackToWalletBalancePlusUnrealizedPnlWhenMarginBalanceMissing",
        "rejectsMissingNonFiniteOrNegativeEquity",
    ):
        must(equity_test, needle, "FuturesAccountEquityTest.kt")
    must_not(runtime_source, "private fun checkAutomaticCircuitBreaker()", "StandaloneRuntime.kt")
    coordinator_source = read("app/src/main/java/com/williamsbot/NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "fun incomeHistory(startTimeMs: Long, endTimeMs: Long): JSONArray", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "isOwnedProtectionClientId(cid, currentProtectionId, previousProtectionId)", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "internal fun isManagedOpenPositionIntent", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "fun isManagedOpenPosition(symbol: String, direction: Direction)", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, 'intent.put("campaign_status", "CLOSED_OR_STOPPED")', "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "campaignLifecycleStatus(intent)", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "status in setOf(\"OPEN_PROTECTED\", \"POSITION_OPEN\", \"EXIT_PENDING\")", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, '.put("order_status", exchangeStatus)', "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "isOwnedClientOrderForSymbol", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "if (finalOrderStatus != \"FILLED\")", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, 'val manualExit = reason == "MANUAL_EXIT" || reason == "KILL_SWITCH"', "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "manual close remains available, new entries blocked", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "strategy ownership is unverified; new entries remain blocked", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "EXCHANGE_POSITION_PLUS_FIVE_CLOSED_H1_BARS", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "without a recoverable protective H1 stop; manual close remains available, new entries blocked", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, '"strategy_ownership_verified", false', "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, '"flat_confirmed", flatConfirmed', "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, '"protection_cleanup_pending", flatConfirmed', "NativeFuturesCampaignCoordinator.kt")
    must(runtime_source, "allowReconcileRequired = true", "StandaloneRuntime.kt")
    must(coordinator_source, "existing exit intent is active/ambiguous; reconcile before any new close request", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "entryTimePolicyProvider().allows(clock())", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "safePreflightRejection(blocker: String)", "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "marketOrder = plan.kind != EntryKind.LIMIT", "NativeFuturesCampaignCoordinator.kt")
    execution_math = read("app/src/main/java/com/williamsbot/ExecutionMath.kt")
    must(execution_math, "exactFullMarketCloseQuantity(", "ExecutionMath.kt")
    must(execution_math, "refusing a rounded partial close", "ExecutionMath.kt")
    adapter_source = read("app/src/main/java/com/williamsbot/BinanceUsdMFuturesTestnetAdapter.kt")
    must(adapter_source, '"priceProtect" to "false"', "BinanceUsdMFuturesTestnetAdapter.kt")
    must(adapter_source, 'params["closePosition"] = "true"', "BinanceUsdMFuturesTestnetAdapter.kt")
    must(adapter_source, 'fun placeReplacementProtectiveStop(', "BinanceUsdMFuturesTestnetAdapter.kt")
    must(adapter_source, 'params["reduceOnly"] = "true"', "BinanceUsdMFuturesTestnetAdapter.kt")
    must(runtime_source, "cancelPendingEntriesOutsideWilliamsSession()", "StandaloneRuntime.kt")
    must(runtime_source, "OUTSIDE_CONFIGURED_ENTRY_TIME", "StandaloneRuntime.kt")
    must(coordinator_source, "Live " , "NativeFuturesCampaignCoordinator.kt")
    must(coordinator_source, "Unmanaged close-position protective stop remains open", "NativeFuturesCampaignCoordinator.kt")
    protection_test = read("app/src/test/java/com/williamsbot/ProtectionOwnershipTest.kt")
    must(protection_test, "onlyCurrentOrExplicitlyTrackedPredecessorProtectionIsBotOwned", "ProtectionOwnershipTest.kt")
    must(protection_test, "emergencyCloseRequiresCurrentProtectedCampaignAndMatchingDirection", "ProtectionOwnershipTest.kt")
    baseline_test = read("app/src/test/java/com/williamsbot/DailyRiskBaselineTest.kt")
    for needle in (
        "baselineCanBeInitializedForFlatIdleAccountWithNoTradingIncome",
        "baselineCannotResetAfterOpenPositionPendingExecutionOrTradingPnl",
    ):
        must(baseline_test, needle, "DailyRiskBaselineTest.kt")
    must(legacy_runtime, '.put("ok", running && !reconcileRequired && !killLatched &&', "StandaloneRuntime.kt")
    must(legacy_runtime, 'coordinator.optString("state") in setOf("READY", "OPEN_PROTECTED", "ENTRY_PENDING")', "StandaloneRuntime.kt")
    must(legacy_runtime, 'userStreamSyncRequired = true', "StandaloneRuntime.kt")
    must(legacy_runtime, "calculateFuturesDailyRiskModelB(", "StandaloneRuntime.kt")
    must(legacy_runtime, "val dailyHaltSaved = !calculation.entryBlocked", "StandaloneRuntime.kt")
    must(legacy_runtime, "futures_daily_risk_model_b_snapshot_", "StandaloneRuntime.kt")
    must(legacy_runtime, "completeUserTrades(", "StandaloneRuntime.kt")
    must(legacy_runtime, "markPriceAtUtcDayStart(", "StandaloneRuntime.kt")
    must(legacy_runtime, 'FUTURES_DAILY_LOSS_LIMIT: 3% Model B limit reached; new entries blocked', "StandaloneRuntime.kt")
    must(legacy_runtime, "calculation.emergencyBreakerTripped", "StandaloneRuntime.kt")
    must(legacy_runtime, "equityCircuitBreaker.observeVerifiedModelB(", "StandaloneRuntime.kt")
    must(legacy_runtime, 'persistSafetyFlag("kill_latched", true)', "StandaloneRuntime.kt")
    must(read("futures_williams_runtime.py"), "FUTURES_DAILY_EMERGENCY_BREAKER_5PCT_LATCHED", "futures_williams_runtime.py")
    model_b_android = read("app/src/main/java/com/williamsbot/FuturesDailyRiskModel.kt")
    for needle in (
        "calculateFuturesDailyRiskModelB(",
        'MODEL_B_ENTRY_LIMIT = BigDecimal("0.03")',
        'MODEL_B_EMERGENCY_LIMIT = BigDecimal("0.05")',
        "summarizeFuturesDailyIncomeModelB(",
        "reverseFuturesPositionAtMidnightB(",
        "futuresDailyRiskModelBSnapshotEstablished(",
    ):
        must(model_b_android, needle, "FuturesDailyRiskModel.kt")
    model_b_python = read("daily_risk_accounting.py")
    must(model_b_python, "def calculate_daily_risk_model_b(", "daily_risk_accounting.py")
    must(model_b_python, 'DAILY_ENTRY_LOSS_LIMIT = Decimal("0.03")', "daily_risk_accounting.py")
    must(model_b_python, 'EMERGENCY_BREAKER_LIMIT = Decimal("0.05")', "daily_risk_accounting.py")
    must(read("futures_williams_runtime.py"), "_daily_model_b_entry_guard(", "futures_williams_runtime.py")
    must(read("tests/test_daily_risk_model_b.py"), "test_replay_exact_previous_21_daily_risk_scenarios_under_model_b", "Model B Python tests")
    must(read("app/src/test/java/com/williamsbot/FuturesDailyRiskModelBTest.kt"),
         "replaysTheExactPreviousTwentyOneCasesAgainstModelB", "Model B Android tests")

    # UI single-source diagnosis and forced-order retirement are safety
    # contracts, not merely cosmetic requests. Preserve these through merges.
    ui = read("app/src/main/java/com/williamsbot/MainActivity.kt")
    must_not(ui,"TestnetForceTradingCard(","No manual forced order entry UI")
    must_not(ui,"submitForcedTestnetEntry(","No UI forced entry submission")
    must_not(ui,"onRunDiagnostics: () -> Unit","No second diagnostics action in Settings")
    must(ui,"CockpitDiagnosticScreen(","Exactly one full diagnostics workflow")
    must_not(runtime_source,"fun forceTestnetEntry(","Retire callable forced order mutation")
    must_not(runtime_source,"fun testnetForceMode(","Retire callable override arming")
    must(runtime_source,"OPERATOR_FORCED_TRADING_REMOVED","Old clients fail closed")
    must(runtime_source,'putBoolean("operator_entries_paused", true)',
         "Migration of persisted forced mode must pause automatic entries")
    must(runtime_source,"williamsDiagnosticTriage(tests,",
         "Runtime diagnoses must expose causal prioritized triage")
    diagnostic_ui = read("app/src/main/java/com/williamsbot/CockpitScreens.kt")
    must(diagnostic_ui,'CockpitCard("Что требует внимания"', "Diagnostic prioritized UX")
    must(diagnostic_ui,"execution_allowed", "Triage visible source")
    diagnostic_zip = read("app/src/main/java/com/williamsbot/DiagnosticsArchive.kt")
    must(diagnostic_zip,'START_HERE_RU.txt',"Human-readable diagnosis ZIP")
    must(diagnostic_zip,'diagnostic_triage.json',"Forensic triage JSON")
    must(diagnostic_zip,'diagnostic_comparison.json',"Cross-run comparison preserved")
    must(diagnostic_zip,'archive_metadata.json',"ZIP freshness metadata")
    must(diagnostic_zip,'AtomicMoveNotSupportedException',"Android-safe filesystem fallback")
    must(ui,'DiagnosticsArchive.compareWithLatest(context,report)',
         "Compare fresh diagnostic results against saved prior evidence")
    must(ui,'DiagnosticsArchive.latestReportAtMs(context)==reportAt',
         "Never export a previous snapshot after archive-write failure")
    must(diagnostic_ui,'confirmRecovery=true',"Self-heal requires explicit operator confirmation")
    must(diagnostic_ui,'snapshotFresh',"Stale diagnostic cannot show green execution readiness")
    must(read("app/src/main/java/com/williamsbot/WilliamsDiagnosticComparison.kt"),
         "no_longer_reported","Cross-run diagnostics cannot claim auto-repair")
    must(read("app/src/test/java/com/williamsbot/WilliamsDiagnosticComparisonTest.kt"),
         "unknownHistoryOrClockRollbackNeverPretendsToRepairChecks",
         "Missing reports/clock rollback must never fabricate recovery")
    must(read("app/src/test/java/com/williamsbot/WilliamsDiagnosticTriageTest.kt"),
         "failsBeforeWarningsAndDoesNotCertifyBooksOrTrading","Triage negative controls")

    android = read("app/src/main/java/com/williamsbot/MainActivity.kt")
    for needle in (
        "BuildConfig.VERSION_NAME",
        "class LocalRuntimeApi",
        "StandaloneRuntime.request",
        "TradingForegroundService.ACTION_START",
    ):
        must(android, needle, "MainActivity.kt")
    must_not(android, "class BackendApi", "MainActivity.kt")
    must_not(android, "https://", "MainActivity.kt")
    must_not(android, 'putString("api_key"', "MainActivity.kt")
    must_not(android, 'putString("api_secret"', "MainActivity.kt")
    must_not(android, "Backend URL", "MainActivity.kt")
    must(android, "isIgnoringBatteryOptimizations", "MainActivity.kt")
    must(android, "ACTION_APPLICATION_DETAILS_SETTINGS", "MainActivity.kt")
    for needle in (
        "val riskPerTrade: Double = 0.0025",
        "val maxDailyLoss: Double = 0.03",
        "val maxOpenPositions: Int = MAX_FUTURES_CAMPAIGNS",
        "val maxTotalRiskPct: Double = 0.006",
    ):
        must(android, needle, "MainActivity.kt")

    service = read("app/src/main/java/com/williamsbot/TradingForegroundService.kt")
    for needle in (
        "StandaloneRuntime.start(applicationContext)",
        "StandaloneRuntime.autostart(applicationContext)",
        "if (StandaloneRuntime.stop()) stopSelf()",
        "BackgroundRuntimePolicy.WAKE_TIMEOUT_MS",
        "RuntimeContinuityEvidence.refreshProcessExits",
    ):
        must(service, needle, "TradingForegroundService.kt")
    must_not(service, "remote Futures backend", "TradingForegroundService.kt")
    must_not(service, "legacy native Spot runtime", "TradingForegroundService.kt")
    must_not(service, "StandaloneRuntime.stopTrading()", "TradingForegroundService.kt")

    # Device reboot/update recovery must respect the user's persisted opt-in.
    manifest = read("app/src/main/AndroidManifest.xml")
    for needle in ('android.permission.WAKE_LOCK', 'android:stopWithTask="false"'):
        must(manifest, needle, "AndroidManifest.xml")
    for needle in (
        "android.permission.RECEIVE_BOOT_COMPLETED",
        'android:name=".TradingBootReceiver"',
        "android.intent.action.BOOT_COMPLETED",
        "android.intent.action.MY_PACKAGE_REPLACED",
        'android:exported="false"',
    ):
        must(manifest, needle, "AndroidManifest.xml boot recovery")
    boot_receiver = read("app/src/main/java/com/williamsbot/TradingBootReceiver.kt")
    for needle in (
        "Intent.ACTION_BOOT_COMPLETED",
        "Intent.ACTION_MY_PACKAGE_REPLACED",
        'getBoolean("auto_run", false)',
        "ContextCompat.startForegroundService",
        "TradingForegroundService.ACTION_START",
        "Fail closed: do not resume trading if the persisted opt-in cannot be read",
    ):
        must(boot_receiver, needle, "TradingBootReceiver.kt")

    android_contract = read("test_android_remote_only.py")
    for needle in (
        "test_android_starts_native_futures_runtime_from_foreground_service",
        "test_android_boot_recovery_is_opt_in_and_keeps_reconciliation_gate",
        "test_android_exposes_battery_policy_diagnostic",
        "test_android_ui_routes_directly_to_local_runtime_without_remote_backend",
        "test_android_market_socket_uses_futures_demo_endpoint_and_gates_entries",
        "test_android_campaign_and_intents_are_sqlite_backed",
        "test_android_reconcile_and_kill_latches_are_sqlite_durable",
        "test_android_corrupt_persisted_campaign_state_fails_closed",
        "test_android_and_python_tc2_h1_entries_do_not_require_independent_htf_confirmation",
        "test_android_daily_loss_is_rechecked_at_order_admission",
        "test_android_signed_execution_boundary_rejects_legacy_spot_routes",
        "test_android_user_stream_is_not_the_spot_signed_subscription_protocol",
        "test_android_private_futures_stream_uses_supported_event_query_delimiters",
        "test_android_campaign_lifecycle_is_separate_from_exchange_order_status",
        "test_android_exit_requires_exchange_position_protection_and_filled_order_confirmation",
        "test_android_protection_must_match_owner_id_exact_trigger_direction_and_active_exchange_status",
        "test_android_trailing_stop_retains_confirmed_protection_after_ambiguous_replacement",
        "test_android_trailing_stops_are_mark_relative_not_entry_relative",
        "test_android_diagnostics_do_not_fake_self_heal_readiness",
    ):
        must(android_contract, needle, "Android autonomous runtime contract")

    testnet = read("test_testnet_release_gate.py")
    for needle in (
        "BinanceFuturesClient",
        "demo-fapi.binance.com",
        "USD-M Futures Demo",
        "reduce-only",
    ):
        must(testnet, needle, "Futures Testnet release gate")
    must_not(testnet, "BinanceSpotClient", "Futures Testnet release gate")
    must_not(testnet, "Spot Testnet", "Futures Testnet release gate")

    for path in (
        ".github/workflows/python-ci.yml",
        ".github/workflows/campaign-ci.yml",
        ".github/workflows/android-apk.yml",
    ):
        workflow = read(path)
        must(workflow, "ci_release_gate.py", path)

    # The authenticated preflight is read-only and runs on campaign-branch pushes,
    # as well as retaining the explicit manual dispatch option.
    testnet_workflow = read(".github/workflows/testnet-readonly.yml")
    must(testnet_workflow, "push:", ".github/workflows/testnet-readonly.yml")
    # Retain the original permitted Futures campaign branch while allowing
    # an isolated review branch to prove public Demo connectivity before merge.
    # This gate verifies an actual branch token, not a brittle full YAML line.
    demo_branch_line = re.search(r"(?m)^\s*branches:\s*\[([^]]+)\]", testnet_workflow)
    assert demo_branch_line, "Demo read-only workflow must declare explicit push branches"
    demo_branches = {part.strip().strip("'\\\"") for part in demo_branch_line.group(1).split(",")}
    assert "futures-williams-campaign" in demo_branches, (
        "Authenticated Demo read-only workflow lost its canonical campaign branch"
    )
    must(testnet_workflow, "tools/verify_public_futures_demo.py", ".github/workflows/testnet-readonly.yml")
    must(testnet_workflow, "workflow_dispatch:", ".github/workflows/testnet-readonly.yml")
    must(testnet_workflow, "WILLIAMS_TESTNET_API_KEY", ".github/workflows/testnet-readonly.yml")
    must(testnet_workflow, "WILLIAMS_TESTNET_API_SECRET", ".github/workflows/testnet-readonly.yml")
    must(testnet_workflow, "WILLIAMS_TESTNET_E2E: \"1\"", ".github/workflows/testnet-readonly.yml")
    must(testnet_workflow, "inputs.symbol || 'BTCUSDT'", ".github/workflows/testnet-readonly.yml")
    must(testnet_workflow, "python test_testnet_release_gate.py --read-only", ".github/workflows/testnet-readonly.yml")
    must_not(testnet_workflow, "python test_testnet_release_gate.py --trade", ".github/workflows/testnet-readonly.yml")
    must(testnet_workflow, "Fail explicit signed Demo acceptance when credentials are missing",
         "Authenticated manual Testnet gate must not pass with unsigned data")
    must(testnet_workflow, "github.event_name == 'workflow_dispatch'",
         "Manual Testnet acceptance requires a separate fail-closed credentials check")

    for path in (".github/workflows/python-ci.yml", ".github/workflows/campaign-ci.yml"):
        workflow = read(path)
        must(workflow, "python -m pytest -q 2>&1", path)
        must(workflow, "python -m ruff check --select F821,F822,F823,E9", path)
    # All deterministic tests are discovered; diagnostic CLIs cannot hide these suites.
    collection_config = ast.parse(read("conftest.py"))
    ignored = set()
    for node in collection_config.body:
        if isinstance(node, ast.Assign) and any(isinstance(t, ast.Name) and t.id == "collect_ignore" for t in node.targets):
            ignored = set(ast.literal_eval(node.value))
    for required in (
        "test_binance_futures_client.py", "test_futures_endpoint_pinning.py",
        "test_futures_williams_runtime.py", "test_four_echelons.py", "test_wave_engine_integration.py",
        "tests/test_futures_audit_regressions.py", "tests/test_futures_campaign_risk_defaults.py",
        "tests/test_futures_risk_policy_contract.py", "tests/test_risk_engine_daily_loss_cap.py",
    ):
        read(required)
        assert required not in ignored, f"required deterministic suite excluded: {required}"
    workflow = read(".github/workflows/python-ci.yml")
    must(workflow, "futures_williams_runtime.py", ".github/workflows/python-ci.yml")
    must(workflow, "python -m py_compile", ".github/workflows/python-ci.yml")

    # Hard safety conditions are part of every debug/release Android build.
    # APK compilation is necessary, NEVER a substitute for signed device E2E.
    leverage_src = read("app/src/main/java/com/williamsbot/FuturesLeveragePolicy.kt")
    coordinator_src = read("app/src/main/java/com/williamsbot/NativeFuturesCampaignCoordinator.kt")
    settings_src = read("app/src/main/java/com/williamsbot/StandaloneRuntime.kt")
    ntd_src = read("app/src/main/java/com/williamsbot/WilliamsEditionRules.kt")
    must(leverage_src, "MAX_CONFIGURED_FUTURES_LEVERAGE = 125",
         "Operator-selected Futures leverage must not be silently capped at 2x")
    must(leverage_src, "futuresLeverageBlocker(",
         "Exchange tiers and isolated stop margin must remain in force")
    must(coordinator_src, "parseFuturesLeverage(plan.leverage)",
         "Execution coordinator must reject invalid leverage")
    must(coordinator_src, "futuresLeverageBlocker(",
         "Execution coordinator must independently check signed Binance brackets")
    must_not(coordinator_src, "WILLIAMS_NEW_ENTRY_LEVERAGE_EXCEEDS_2X",
         "No unauthorized 2x strategy-only leverage cap")
    must(settings_src, "new_entry_leverage_preflight",
         "Android cockpit must explain exchange bracket and structural stop verification")
    must(settings_src, "new_entry_leverage_cap_x",
         "Android cockpit must display the actual configuration range")
    for token in (
        "HISTORICAL_BOOK_STOP_TOUCHED_RECONCILE_EXCHANGE",
        "NTD_H1_HISTORY_GAP",
        "NTD_ZONE_HISTORY_WINDOW_UNVERIFIED",
        "zone_book_last_checked_ohlcv",
        "zone_book_stop_authorized_order",
    ):
        must(ntd_src, token, "NTD book-only STOP recovery evidence")
    must(settings_src, "NTD_BOOK_EXIT_EVIDENCE_QUARANTINED",
         "Historical book stop must NOT silently invent Binance fill")
    book_tests = read("app/src/test/java/com/williamsbot/WilliamsEditionRulesTest.kt")
    must(book_tests, "ntdFiveZoneRollingHistoryRequiresDurableMatchingCheckpoint",
         "NTD rolling historical checkpoint regression")
    coord_tests = read("app/src/test/java/com/williamsbot/NativeFuturesCoordinatorLifecycleTest.kt")
    must(coord_tests, "selectableTenXLeverageAllowsProtectedPositionWithVerifiedMarginForBothDirections",
         "User-configured 10x must be available when Binance brackets and stop margin allow it")
    must(coord_tests, "unsafe125xInitialMarginAndInvalid126xAreRejectedBeforeBinanceOrder",
         "Even user-selected leverage must be rejected when exchange risk is unsafe")
    must(read("docs/WILLIAMS_TESTNET_APK_RELEASE_HOLD_2026-10-28_RU.md"),
         "RELEASE HOLD", "physical Demo acceptance hold must be documented")
    publish = read(".github/workflows/publish-demo-apk.yml")
    must(publish, "vars.WILLIAMS_DEMO_RELEASE_APPROVED == 'true'",
         "Direct APK publication MUST remain disabled without explicit release approval")
    must(publish, "github.event.workflow_run.conclusion == 'success'",
         "Only a successful main build may be considered for publication")
    must(publish, "github.event.workflow_run.head_branch == 'main'",
         "Never publish a review APK")
    evidence = read("williams_demo_evidence_gate.py")
    must(evidence, "def validate_demo_both_directions(",
         "Real Android/Futures Demo release must require BOTH LONG and SHORT cycles")
    for requirement in (
        "LONG_AND_SHORT_BOTH_REQUIRED",
        "POSITION_CAMPAIGN_OWNERSHIP_UNPROVED",
        "STOP_REPLACEMENT_UNPROVED",
        "TRADE_JOURNAL_MISSING",
        "STRUCTURAL_PASS_REQUIRES_INDEPENDENT_PHYSICAL_BINANCE_ATTESTATION",
        '"release_approved": False',
    ):
        must(evidence, requirement, "Dual direction contract cannot claim signed exchange authenticity")
    tests = read("tests/test_williams_demo_dual_side_evidence.py")
    for test in ("test_two_artificial_timelines_only_pass_structure_and_not_a_real_release",
                 "test_only_long_is_not_full_book_trading_acceptance",
                 "test_recovery_cannot_replace_protection_silently",
                 "test_position_from_another_campaign_cannot_be_adopted"):
        must(tests, test, "Dual Demo safety negatives")

    print("WILLIAMS FUTURES RELEASE CONTRACT GATE: PASS")


if __name__ == "__main__":
    main()
