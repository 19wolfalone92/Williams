"""Contracts: losing execution permission must not terminate H1 market research.
These are source integration tests, not a claim of phone/REST availability.
"""
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]
RUNTIME=(ROOT/"app/src/main/java/com/williamsbot/StandaloneRuntime.kt").read_text(encoding="utf-8")
JOURNAL=(ROOT/"app/src/main/java/com/williamsbot/TradeJournal.kt").read_text(encoding="utf-8")

def test_h1_scan_has_independent_read_only_startup_gate():
    # Prioritized H1 startup still gates ONLY H1, with M5 added as optional
    # persistent diagnostic context rather than another entry filter.
    assert 'private val startupFrames = listOf("1h", "4h", "1d", "6h", "15m", "5m")' in RUNTIME
    assert 'readOnlyH1Ready' in RUNTIME
    assert 'historyReady = h1ReadyNow==coreSymbols.size' in RUNTIME
    assert 'if(readOnlyH1Ready) {' in RUNTIME
    assert '"H1_READY_CONTEXT_LOADING"' in RUNTIME
    assert 'val gateState = scannerDataReadinessState(' in RUNTIME
    assert 'historyReady = readOnlyH1Ready' in RUNTIME
    assert '!marketDataFresh -> "WAITING_FOR_MARKET_DATA"' not in RUNTIME.split(
        'internal fun scannerDataReadinessState(',1)[1].split('internal fun scannerExecutionBlocker(',1)[0]

def test_ticker_or_book_metadata_outage_only_blocks_entries_not_scanning():
    universe=RUNTIME.split('private fun loadUniverse(',1)[1].split(
        'private fun markScanProgress(',1)[0]
    assert 'runCatching { futuresMarketData.ticker24h() }' in universe
    assert 'runCatching { futuresMarketData.bookTickers() }' in universe
    assert '"READ_ONLY_MARKET_METADATA_PARTIAL:' in universe
    assert 'require(missing.isEmpty())' not in universe
    # Current book spread cannot veto registration of a future H1 STOP_MARKET.
    # Immediate MARKET is still checked with a fresh live top-of-book.
    entry=RUNTIME.split('private fun submitNativeFuturesCampaignEntryChecked(',1)[1]
    assert 'SPREAD_LIMIT' not in entry
    assert 'if(marketReentry)' in entry
    assert 'futuresMarketData.topOfBook(symbol)' in entry
    assert 'futuresEntryQuoteBlocker(' in entry

def test_chart_refetches_nonempty_but_stale_candles():
    chart=RUNTIME.split('fun klines(',1)[1].split('fun marketQuote(',1)[0]
    assert 'primaryCandles' not in chart
    assert 'historyStore.loadRecentSnapshot(symbol,selectedInterval,' in chart
    assert 'chartExchangeNowMs>0L' in chart
    assert 'chartInput.candles.last().openTime,selectedInterval,chartExchangeNowMs' in chart
    assert 'fetchCandles(symbol, selectedInterval, 150)' in chart
    assert 'if(!current) return JSONObject()' in chart
    assert '.put("candles_fresh",false)' in chart
    # Live chart freshness is computed from the same verified exchange UTC
    # at the reusable envelope boundary, not from elapsed Android wall time.
    assert 'return liveChartEnvelope(symbol,selectedInterval,output,indicatorSnapshot,' in chart
    envelope=RUNTIME.split('private fun liveChartEnvelope(',1)[1].split('fun klines(',1)[0]
    assert 'futuresMarketData.isLastClosedCandleCurrent(' in envelope
    assert '.put("candles_fresh",' in envelope
    assert 'cached.sourceRevision==historyStore.indicatorCacheRevision(symbol,selectedInterval)' in chart

def test_next_day_hard_pause_is_utc_and_does_not_block_read_only_scan():
    guard=RUNTIME.split('private fun futuresLossStreakGuard():',1)[1].split(
        'private fun dailyRiskBaselineReady(',1)[0]
    assert 'futuresMarketData.cachedExchangeNowMs()' in guard
    assert 'FUTURES_LOSS_STREAK_UTC_CLOCK_UNVERIFIED' in guard
    assert 'futuresUtcDayStartMs(nowMs)' in JOURNAL
    assert 'UTC_00_00_AUTOMATIC_IF_EXCHANGE_CLOCK_VERIFIED' in RUNTIME


def test_scan_uses_verified_warmup_and_bounded_recovery_not_arbitrary_rest_reads():
    # The scanner now requires the existing canonical 500-closed-bar warm-up;
    # 150 is only the compact UI projection. A current complete durable cache
    # must return before any REST read, and only insufficient history can cause
    # one bounded larger fetch. No extra per-symbol 180-bar request.
    scanner = RUNTIME.split('private fun performCampaignScan()', 1)[1].split(
        'private fun ', 1)[0]
    readiness = (ROOT / 'app/src/main/java/com/williamsbot/WilliamsScannerH1Readiness.kt').read_text(encoding='utf-8')
    math = (ROOT / 'app/src/main/java/com/williamsbot/IncrementalWilliamsMath.kt').read_text(encoding='utf-8')
    fetch = RUNTIME.split('private fun fetchCandles(', 1)[1].split('private fun ', 1)[0]
    assert 'val candles = loadScannerH1History(' in scanner
    assert 'fetchCandles(symbol, "1h", WILLIAMS_ALLIGATOR_WARMUP_BARS, rawLimit)' in scanner
    assert 'WILLIAMS_ALLIGATOR_WARMUP_BARS = 500' in math
    assert 'fetch(WILLIAMS_ALLIGATOR_WARMUP_BARS + 2)' in readiness
    assert 'if (!canonicalAlligatorWarmupReady(candles.size)) candles = fetch(1000)' in readiness
    assert readiness.count('fetch(1000)') == 1
    assert 'check(reason == null)' in readiness
    assert 'candleSeriesCurrent(' in fetch
    assert 'durable.continuous' in fetch
    assert 'closed.size>=effectiveLimit' in fetch.replace(' ', '')
    assert fetch.index('return closed') < fetch.index('val sourceLimit')
    # Compact chart projection must not become the full scanner input.
    assert 'primary.size >= 150' in RUNTIME
    assert 'candleSeriesCurrent(primary, "1h", futuresMarketData.exchangeNowMs())' in RUNTIME
    assert 'primary.takeLast(150) else fetchCandles(primarySymbol, "1h", 150)' in RUNTIME
    assert 'primaryCandles = if (primary != null' in RUNTIME
    assert 'val candles = fetchCandles(symbol, "1h", 180)' not in scanner
