package com.williamsbot

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.io.File

class ScannerH1ReadinessR55Test {
    private val h = 3_600_000L
    private val now = 1_731_949_200_000L
    private fun bars(n: Int, end: Long = now) = List(n) { i ->
        CandleN(end - (n-i)*h, 100.0, 101.0, 99.0, 100.0, 1.0)
    }

    @Test fun readyHistoryNeedsNoRecovery() {
        val reads = mutableListOf<Int>()
        val expected = bars(500)
        assertEquals(expected, loadScannerH1History({ reads += it; expected }, { now }))
        assertEquals(listOf(502), reads)
    }
    @Test fun shortHistoryGetsOneBoundedRecovery() {
        val reads = mutableListOf<Int>()
        val expected = bars(500)
        assertEquals(expected, loadScannerH1History({ limit ->
            reads += limit
            if (reads.size == 1) bars(499) else expected
        }, { now }))
        assertEquals(listOf(502, 1000), reads)
    }
    @Test fun shortHistoryAfterRecoveryNeverReachesAnalysis() {
        val reads = mutableListOf<Int>()
        val result = runCatching { loadScannerH1History({ reads += it; bars(499) }, { now }) }
        assertEquals("H1_HISTORY_WARMUP_INSUFFICIENT", scannerH1FailureReason(result.exceptionOrNull()!!))
        assertEquals(listOf(502, 1000), reads)
    }
    @Test fun emptyResponseGetsOnlyOneRecovery() {
        val reads = mutableListOf<Int>()
        val result = runCatching { loadScannerH1History({ reads += it; emptyList() }, { now }) }
        assertEquals("H1_HISTORY_WARMUP_INSUFFICIENT", scannerH1FailureReason(result.exceptionOrNull()!!))
        assertEquals(listOf(502, 1000), reads)
    }
    @Test fun gapStaleInvalidAndFormingAreDistinct() {
        val good = bars(500)
        val gap = bars(501).filterIndexed { i, _ -> i != 200 }
        assertEquals("H1_HISTORY_GAP", scannerH1HistoryBlocker(gap, now))
        assertEquals("H1_HISTORY_GAP", scannerH1HistoryBlocker(good.map { it.copy(t=it.t+1) }, now+1))
        assertEquals("H1_SNAPSHOT_STALE", scannerH1HistoryBlocker(bars(500, now-h), now))
        assertEquals("H1_OHLC_UNVERIFIED", scannerH1HistoryBlocker(good.dropLast(1)+good.last().copy(v=-1.0), now))
        assertEquals("CLOSED_H1_HISTORY_NOT_PROVEN", scannerH1HistoryBlocker(good.dropLast(1)+good.last().copy(exchangeClosed=false), now))
        assertEquals("CLOSED_H1_HISTORY_NOT_PROVEN", scannerH1HistoryBlocker(bars(500, now+h), now))
        assertNull(scannerH1HistoryBlocker(good, now+h-1))
        assertEquals("H1_SNAPSHOT_STALE", scannerH1HistoryBlocker(good, now+h))
    }
    @Test fun fetchFailureDoesNotMasqueradeAsNoSignal() {
        var reads = 0
        val result = runCatching { loadScannerH1History({ reads++; error("network unavailable") }, { now }) }
        assertEquals("HISTORY_FETCH_FAILED", scannerH1FailureReason(result.exceptionOrNull()!!))
        assertEquals(1, reads)
    }
    @Test fun independentSymbolCanProceedAfterAnotherFails() {
        assertTrue(runCatching { loadScannerH1History({ bars(499) }, { now }) }.isFailure)
        assertEquals(500, loadScannerH1History({ bars(500) }, { now }).size)
    }
    @Test fun restoredR54CasesUseTheProductionReadinessLoader() {
        val root = listOf(File("research/r54"), File("../research/r54"))
            .first { File(it, "case-manifest.json").isFile }
        val cases = JSONObject(File(root, "case-manifest.json").readText()).getJSONArray("cases")
        val histories = mutableMapOf<String, List<CandleN>>()
        val ids = mutableSetOf<String>()
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val symbol = case.getString("symbol")
            val cutoff = case.getLong("cutoff_ms")
            assertTrue(ids.add(case.getString("case_id")))
            val history = histories.getOrPut(symbol) {
                val rows = JSONObject(File(root, "data/$symbol-1h.json").readText()).getJSONArray("rows")
                List(rows.length()) { j ->
                    val row = rows.getJSONArray(j)
                    val at = row.getLong(0)
                    assertEquals(at+h-1, row.getLong(6))
                    CandleN(at,row.getDouble(1),row.getDouble(2),row.getDouble(3),row.getDouble(4),row.getDouble(5))
                }
            }
            val closed = history.filter { it.t <= cutoff-h }.takeLast(500)
            var reads = 0
            assertEquals(case.getString("case_id"), closed,
                loadScannerH1History({ reads++; closed }, { cutoff }))
            assertEquals(500, closed.size)
            assertEquals(1, reads)
        }
        assertEquals(198, ids.size)
        assertEquals(15, histories.size)
    }

}
