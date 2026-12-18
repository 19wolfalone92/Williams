package com.williamsbot

import android.app.Activity
import android.app.Instrumentation
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle

/**
 * Device-only, isolated test APK. Uses a separately named disposable database,
 * never the operator's application database, credentials or exchange.
 */
class HistoryStoreInstrumentation : Instrumentation() {
    private var testArguments = Bundle()
    override fun onCreate(arguments: Bundle?) {
        testArguments = arguments ?: Bundle()
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result=Bundle()
        try {
            if(testArguments.getString("r83_mode")=="financial_sqlite") {
                exerciseFinancialSqlite()
                result.putString("stream","\nR83_FINANCIAL_SQLITE_PASS\n")
                finish(Activity.RESULT_OK,result)
                return
            }
            if(testArguments.getString("r7_mode") in setOf("continuous","checkpoint","resume")) {
                val digests=listOf("r65-synchronized-tape-24h.json","r63-original-history.json","original-mark1m-15-symbols.json","original-funding-15-symbols.json")
                    .associateWith { requireNotNull(testArguments.getString("r70_"+it)) }
                RuntimeNetworkQualification(this,"WB-R7-20251110",true,600_000L,null,true,digests,r7Mode=testArguments.getString("r7_mode")).run()
                error("R7 expected host-controlled process termination")
            }
            if(testArguments.getString("r67_mode")=="causal_lifecycle_probe") {
                val caseId=requireNotNull(testArguments.getString("case_id"))
                check(caseId in setOf("R44-079","R44-119","R44-053","R44-125"))
                val extendedDigests=if(caseId in setOf("R44-053","R44-125"))
                    listOf("r65-synchronized-tape-24h.json","r63-original-history.json","original-mark1m-15-symbols.json","original-funding-15-symbols.json")
                        .associateWith { requireNotNull(testArguments.getString("r70_"+it)) }
                    else null
                val observationMs=R71ObservationControl.parse(testArguments.getString("observation_ms"),extendedDigests!=null)
                val replayStartMs=testArguments.getString("start_ms")?.toLongOrNull()
                val clockHandshake=testArguments.getString("clock_handshake")=="true"
                RuntimeNetworkQualification(this,caseId,true,observationMs,replayStartMs,clockHandshake,extendedDigests).run()
                result.putString("stream","\nR67_CORE_CAMPAIGN_OBSERVED $caseId\n")
                finish(Activity.RESULT_OK,result)
                return
            }
            if(testArguments.getString("r65_mode")=="admission_observation") {
                val caseId=requireNotNull(testArguments.getString("case_id"))
                check(caseId in setOf("R44-079","R44-119"))
                RuntimeNetworkQualification(this,caseId).run()
                result.putString("stream","\nR65_PENDING_ACK_CANCEL_OBSERVED $caseId\n")
                finish(Activity.RESULT_OK,result)
                return
            }
            if (testArguments.getString("r63_mode") == "runtime_extended") {
                RuntimeNetworkQualification(this,extendedRuntime=true).run()
                result.putString("stream", "\nR63_EXTENDED_RUNTIME_OBSERVED\n")
                finish(Activity.RESULT_OK,result)
                return
            }
            if (testArguments.getString("r63_mode") == "runtime") {
                RuntimeNetworkQualification(this).run()
                result.putString("stream", "\nR63_RUNTIME_NETWORK_OBSERVED\n")
                finish(Activity.RESULT_OK,result)
                return
            }
            if (testArguments.getString("r62_mode") == "writer_recovery") {
                val direction = NativeFuturesCampaignCoordinator.Direction.valueOf(
                    requireNotNull(testArguments.getString("direction")))
                val report = NativeReconciliationQualification(targetContext,direction).runWriter()
                result.putString("stream", "\nR62_NATIVE_WRITER_PASS " + report.getString("direction") + "\n")
                finish(Activity.RESULT_OK, result)
                return
            }
            if (testArguments.getString("r61_mode") == "native_reconciliation") {
                val report = NativeReconciliationQualification(targetContext).run()
                result.putString("stream", "\nR61_NATIVE_RECONCILIATION_PASS " + report.getJSONArray("cases").length() + "\n")
                finish(Activity.RESULT_OK, result)
                return
            }
            if (testArguments.getString("r60_mode") == "historical_scanner") {
                val report=NativeScannerQualification(targetContext).run()
                result.putString("stream","\nR60_NATIVE_SCANNER_OBSERVED "+report.getString("case_id")+"\n")
                finish(Activity.RESULT_OK,result)
                return
            }
            if (testArguments.containsKey("r58_mode")) {
                val report = OutboxCrashQualification(targetContext, testArguments).run()
                result.putString("stream", "\nR58_CRASH_RECOVERY_PASS\n" + report.toString() + "\n")
                finish(Activity.RESULT_OK, result)
                return
            }
            exerciseHistory()
            exerciseExecutionRevision()
            exerciseRecursiveChartCheckpoint()
            exerciseScannerHistoryRecovery()
            result.putString("history_result","HISTORY_SQLITE_PASS")
            result.putString("stream","\nHISTORY_SQLITE_PASS\n")
            finish(Activity.RESULT_OK,result)
        } catch(failure:Throwable) {
            result.putString("stream","\nHISTORY_SQLITE_FAIL: "+failure.stackTraceToString()+"\n")
            finish(Activity.RESULT_CANCELED,result)
        }
    }

    /** Same durable store and readiness loader used by NativeEngine, with a bounded
     * offline data source. This does not claim network or process-kill coverage. */
    private fun exerciseScannerHistoryRecovery() {
        val app = targetContext
        val name = "williams_scanner_r55_instrumentation.db"
        val symbol = "BTCUSDT"
        val hour = 3_600_000L
        val cutoff = 1001L * hour
        fun candle(n: Long) = MarketHistoryStore.Candle(n*hour,100.0,101.0,99.0,100.0,1.0,(n+1)*hour-1)
        fun rows(store: MarketHistoryStore): List<CandleN> {
            val snapshot = store.loadRecentSnapshot(symbol,"1h",500)
            check(snapshot.continuous)
            return snapshot.candles.map { CandleN(it.openTime,it.open,it.high,it.low,it.close,it.volume) }
        }
        app.deleteDatabase(name)
        try {
            val reads = mutableListOf<Int>()
            MarketHistoryStore(app,name).use { store ->
                store.upsertBatch(symbol,"1h",(502L..1000L).map { candle(it) })
                check(rows(store).size == 499)
                val recovered = loadScannerH1History({ limit ->
                    reads += limit
                    if (limit == 1000) store.upsertBatch(symbol,"1h",listOf(candle(501)))
                    rows(store)
                }, { cutoff })
                check(recovered.size == 500 && reads == listOf(502,1000))
                check(store.count(symbol,"1h") == 500L)
            }
            MarketHistoryStore(app,name).use { reopened ->
                val restarted = loadScannerH1History({ limit ->
                    check(limit == 502)
                    rows(reopened)
                }, { cutoff })
                check(restarted.size == 500)
                check(scannerH1HistoryBlocker(restarted, cutoff+hour) == "H1_SNAPSHOT_STALE")
            }
        } finally { app.deleteDatabase(name) }
    }

    /** Device-only test of the actual SQLite-backed financial state store. */
    private fun exerciseFinancialSqlite() {
        val app=targetContext
        val name="williams_r83_finance_"+java.util.UUID.randomUUID()+".db"
        val scope=FuturesEntryFinancialLedger.Scope("a".repeat(64),"BTCUSDT","SELL","WILLF_EXIT_TEST","321","0.1")
        val row=mapOf("symbol" to "BTCUSDT","side" to "SELL","positionSide" to "BOTH",
            "orderId" to "321","id" to "42","time" to "123456","qty" to "0.1","price" to "100",
            "commission" to "0.01","commissionAsset" to "USDT","realizedPnl" to "-0.2")
        try {
            FuturesExecutionStore(app,name).use { first ->
                val ledger=FuturesEntryFinancialLedger(first)
                check(ledger.begin(scope)=="ENTRY_TRADE_PAGE_INCOMPLETE")
                val stale=ledger.snapshot()
                FuturesExecutionStore(app,name).use { second ->
                    val writer=FuturesEntryFinancialLedger(second)
                    check(writer.record(scope,listOf(row),"signed-fixture").isEmpty())
                    check(first.compareAndSwapState("futures_entry_financial_ledger_v1",stale,stale.value.orEmpty())==null)
                    check(ledger.proven(scope))
                }
            }
            FuturesExecutionStore(app,name).use { reopened ->
                val ledger=FuturesEntryFinancialLedger(reopened)
                check(ledger.proven(scope))
                val snapshot=ledger.snapshot()
                check(ledger.record(scope,listOf(row),"signed-fixture").isEmpty())
                check(ledger.snapshot()==snapshot)
                check(ledger.record(scope,emptyList(),"incomplete-fixture")=="ENTRY_TRADE_PAGE_INCOMPLETE")
                check(!ledger.proven(scope))
                check(ledger.record(scope,listOf(row),"signed-fixture").isEmpty())
                check(ledger.proven(scope))
                check(ledger.record(scope,listOf(row+("commission" to "0.02")),"conflicting-fixture")=="ENTRY_TRADE_ID_CONFLICT")
            }
            FuturesExecutionStore(app,name).use { reopened ->
                val ledger=FuturesEntryFinancialLedger(reopened)
                check(!ledger.proven(scope))
                check(ledger.blocker(scope.account)=="ENTRY_TRADE_ID_CONFLICT")
                check(ledger.record(scope,listOf(row),"signed-fixture")=="ENTRY_TRADE_ID_CONFLICT")
                check(reopened.healthSnapshot().getBoolean("ok"))
            }
        } finally { app.deleteDatabase(name) }
    }

    private fun exerciseExecutionRevision() {
        val app = targetContext
        val name = "williams_execution_revision_instrumentation.db"
        val key = "futures_campaign_intents_v2"
        app.deleteDatabase(name)
        try {
            // Actual v2 schema with an existing intent journal, then upgrade in place.
            app.openOrCreateDatabase(name, 0, null).use { db ->
                db.execSQL("CREATE TABLE runtime_state(state_key TEXT PRIMARY KEY NOT NULL,state_value TEXT NOT NULL,updated_at_ms INTEGER NOT NULL)")
                db.execSQL("INSERT INTO runtime_state VALUES(?,?,?)", arrayOf<Any>(key,"[]",1L))
                db.version = 2
            }
            FuturesExecutionStore(app,name).use { first ->
                val base = first.readVersionedState(key)
                check(base.value == "[]" && base.revision == 1L)
                FuturesExecutionStore(app,name).use { second ->
                    check(second.compareAndSwapState(key,base,"[]")?.revision == 2L)
                    check(first.compareAndSwapState(key,base,"[]") == null)
                    val current = first.readVersionedState(key)
                    check(current.value == "[]" && current.revision == 2L)
                    // Invalid intent projection must roll back both bytes and revision.
                    check(first.compareAndSwapState(key,current,"not-json") == null)
                    check(second.readVersionedState(key) == current)
                    check(first.compareAndSwapState(key,current,"[]")?.revision == 3L)
                }
            }
            FuturesExecutionStore(app,name).use { restarted ->
                check(restarted.readVersionedState(key) == FuturesStateSnapshot("[]",3L))
            }
        } finally {
            app.deleteDatabase(name)
        }
    }

    private fun exerciseRecursiveChartCheckpoint() {
        val app=targetContext
        val name="williams_recursive_chart_instrumentation.db"
        val symbol="BTCUSDT"
        val frame="1h"
        val h=3_600_000L
        fun candle(n:Long,price:Double=100.0+n/10.0)=MarketHistoryStore.Candle(
            n*h,price,price+1.0,price-1.0,price,5.0,(n+1)*h-1L)
        fun med(snapshot:MarketHistoryStore.CandleSnapshot)=snapshot.candles.map {
            ClosedMedianBar(it.openTime,(it.high+it.low)/2.0)
        }
        app.deleteDatabase(name)
        try {
            // Simulate v6-to-v7 migration on the existing history database.
            MarketHistoryStore(app,name).use { store ->
                store.upsertBatch(symbol,frame,(1L..500L).map { candle(it) })
            }
            SQLiteDatabase.openDatabase(app.getDatabasePath(name).path,null,
                SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("DROP TABLE recursive_chart_checkpoint")
                db.version=6
            }
            val initial=MathStateProbe()
            MarketHistoryStore(app,name).use { store ->
                val snapshot=store.loadRecentSnapshot(symbol,frame,500)
                val key="$symbol:$frame:seed=${snapshot.seedRevision}"
                val state=IncrementalWilliamsMath()
                initial.seed=state.update(key,med(snapshot))
                initial.revision=snapshot.seedRevision
                val payload=requireNotNull(state.checkpoint())
                check(store.saveRecursiveChartCheckpoint(snapshot,payload))
                store.upsertBatch(symbol,frame,listOf(candle(501)))
                check(!store.saveRecursiveChartCheckpoint(snapshot,payload))
            }
            MarketHistoryStore(app,name).use { store ->
                val snapshot=store.loadRecentSnapshot(symbol,frame,500)
                check(snapshot.seedRevision==initial.revision)
                val key="$symbol:$frame:seed=${snapshot.seedRevision}"
                val bytes=checkNotNull(store.loadRecursiveChartCheckpoint(symbol,frame,
                    snapshot.seedRevision,snapshot.revision,snapshot.candles.last().openTime))
                val state=IncrementalWilliamsMath()
                check(state.restore(key,bytes))
                val full=store.loadRecentSnapshot(symbol,frame,501)
                val expected=IncrementalWilliamsMath().update(key,med(full)).takeLast(500)
                check(state.update(key,med(snapshot))==expected)
                check(state.appendedPoints==1L)
                check(store.saveRecursiveChartCheckpoint(snapshot,checkNotNull(state.checkpoint())))
                store.upsertBatch(symbol,frame,listOf(candle(10,102.0)))
                val corrected=store.loadRecentSnapshot(symbol,frame,500)
                check(corrected.seedRevision==initial.revision+1L)
                check(store.loadRecursiveChartCheckpoint(symbol,frame,corrected.seedRevision,
                    corrected.revision,corrected.candles.last().openTime)==null)
            }
        } finally { app.deleteDatabase(name) }
    }

    private class MathStateProbe {
        var seed:List<WilliamsMathPoint> = emptyList()
        var revision:Long=0L
    }

    private fun exerciseHistory() {
        val app=targetContext
        val dbName="williams_history_instrumentation_test.db"
        app.deleteDatabase(dbName)
        val h=3_600_000L
        val symbol="BTCUSDT"
        val frame="1h"
        fun candle(hour:Long,close:Double=10.0)=MarketHistoryStore.Candle(
            hour*h,10.0,12.0,9.0,close,5.0,(hour+1)*h-1L)
        try {
            MarketHistoryStore(app,dbName).use { store ->
                store.upsertBatch(symbol,frame,listOf(candle(10),candle(11),candle(15)))
                check(store.firstMissingRange(symbol,frame)==MarketHistoryStore.MissingRange(12*h,15*h))
                check(store.historySeedRevision(symbol,frame)==0L)
                val rev=store.indicatorCacheRevision(symbol,frame)
                store.upsertBatch(symbol,frame,listOf(candle(11)))
                check(store.indicatorCacheRevision(symbol,frame)==rev)
                check(store.historySeedRevision(symbol,frame)==0L)
                store.upsertBatch(symbol,frame,listOf(candle(11,11.0)))
                check(store.historySeedRevision(symbol,frame)==1L)
                store.upsertBatch(symbol,frame,listOf(candle(11,10.0),candle(13)),expectedRevision=rev)
                check(store.loadRecent(symbol,frame,10).first { it.openTime==11*h }.close==11.0)
                check(store.historySeedRevision(symbol,frame)==2L)
                check(store.firstMissingRange(symbol,frame)==MarketHistoryStore.MissingRange(12*h,13*h))
                check(!store.loadRecentSnapshot(symbol,frame,10).continuous)
                store.markComplete(symbol,frame)
                check(store.historySeedRevision(symbol,frame)==2L)
                store.setError(symbol,frame,"instrumentation")
                check(store.historySeedRevision(symbol,frame)==2L)
            }
            // Reconstruct a v4 sync_state and gap schema in the same disposable
            // database. Upgrade must add both the gap journal and v6 seed revision.
            SQLiteDatabase.openDatabase(app.getDatabasePath(dbName).path,null,
                SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("DROP TRIGGER history_gap_after_insert")
                db.execSQL("DROP TABLE history_gap")
                db.execSQL("DROP TABLE history_gap_audit")
                db.execSQL("DROP TABLE history_invalid_grid")
                db.execSQL("ALTER TABLE sync_state RENAME TO sync_state_v6")
                db.execSQL("""CREATE TABLE sync_state(
                    symbol TEXT NOT NULL, interval TEXT NOT NULL,
                    oldest_open_time INTEGER NOT NULL DEFAULT 0,
                    newest_open_time INTEGER NOT NULL DEFAULT 0,
                    candle_count INTEGER NOT NULL DEFAULT 0,
                    complete INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL DEFAULT 0,
                    last_error TEXT,
                    PRIMARY KEY(symbol,interval))""")
                db.execSQL("""INSERT INTO sync_state(
                    symbol,interval,oldest_open_time,newest_open_time,candle_count,complete,updated_at,last_error)
                    SELECT symbol,interval,oldest_open_time,newest_open_time,candle_count,complete,updated_at,last_error
                    FROM sync_state_v6""")
                db.execSQL("DROP TABLE sync_state_v6")
                db.version=4
            }
            MarketHistoryStore(app,dbName).use { store ->
                check(store.count(symbol,frame)==4L)
                check(store.historySeedRevision(symbol,frame)==0L)
                check(!store.historyContinuityAudited(symbol,frame))
                store.auditHistoryGapPage(symbol,frame,2)
                check(!store.historyContinuityAudited(symbol,frame))
                store.auditHistoryGapPage(symbol,frame,2)
                check(store.firstMissingRange(symbol,frame)==MarketHistoryStore.MissingRange(12*h,13*h))
                store.upsertBatch(symbol,frame,listOf(candle(14),candle(12)),missingOnly=true)
                check(store.firstMissingRange(symbol,frame)==null)
                check(store.historyContinuityAudited(symbol,frame))
                val snapshot=store.loadRecentSnapshot(symbol,frame,10)
                check(snapshot.continuous && snapshot.candles.size==6)
                check(snapshot.seedRevision==1L)
                check(snapshot.candles.first { it.openTime==11*h }.close==11.0)
                check(store.isComplete(symbol,frame))
                val seedBeforeTail=store.historySeedRevision(symbol,frame)
                store.upsertBatch(symbol,frame,listOf(candle(16)))
                check(store.historySeedRevision(symbol,frame)==seedBeforeTail)
                store.upsertBatch(symbol,frame,listOf(candle(16,11.0)))
                check(store.historySeedRevision(symbol,frame)==seedBeforeTail+1L)
                store.markComplete(symbol,frame)
                store.setError(symbol,frame,null)
                check(store.historySeedRevision(symbol,frame)==seedBeforeTail+1L)
                val oldRevision=store.indicatorCacheRevision(symbol,frame)
                val bad=candle(17).copy(closeTime=18*h)
                check(runCatching { store.upsertBatch(symbol,frame,listOf(candle(17),bad)) }.isFailure)
                check(store.count(symbol,frame)==7L)
                check(store.indicatorCacheRevision(symbol,frame)==oldRevision)
                check(store.historySeedRevision(symbol,frame)==seedBeforeTail+1L)
            }
        } finally {
            app.deleteDatabase(dbName)
        }
    }
}
