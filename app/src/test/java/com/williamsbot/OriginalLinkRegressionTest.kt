package com.williamsbot

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import org.junit.Assert.*
import org.junit.Test

/** Exact original archive from R59, frozen SHA-256; no seed fitting or network. */
class OriginalLinkRegressionTest {
    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) {
                    check(!result.containsKey(entry.name))
                    result[entry.name] = zip.readBytes()
                }
                zip.closeEntry()
            }
        }
        return result
    }

    @Test fun original5934LinkTeethFullAndRestoredIncremental() {
        val raw = requireNotNull(javaClass.getResourceAsStream("/r62-link-original.zip")).use { it.readBytes() }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals("714b0028cfd0ec23eb4e43edc9b21d5d18df16db9e59fe9767525425b501aab6", digest)
        val entries = unzip(raw).filterKeys { it.endsWith(".zip") }.toSortedMap()
        assertEquals(9, entries.size)
        val bars = entries.values.flatMap { monthly ->
            val csv = unzip(monthly).values.single().decodeToString().lineSequence().filter { it.isNotBlank() }.toList()
            val header = csv.first().trimEnd('\r').split(",")
            val t = header.indexOf("open_time")
            val c = header.indexOf("close_time")
            val hi = header.indexOf("high")
            val lo = header.indexOf("low")
            check(listOf(t,c,hi,lo).all { it >= 0 })
            csv.drop(1).map { line ->
                val row = line.trimEnd('\r').split(",")
                val open = row[t].toLong()
                assertEquals(open + 3599999L, row[c].toLong())
                ClosedMedianBar(open,(row[hi].toDouble()+row[lo].toDouble())/2.0)
            }
        }.filter { it.openMs <= 1730610000000L }.sortedBy { it.openMs }
        assertEquals(5934,bars.size)
        bars.forEachIndexed { index, bar -> assertEquals(1709251200000L+3600000L*index,bar.openMs) }
        val expected = 11.189509591228251
        val key = "LINKUSDT:1h:original-r59"
        val full = shiftAlligatorForDisplay(smmaSeededValues(bars.map { it.median },8),5)
        assertEquals(expected,requireNotNull(full.last()),1e-10)
        val points = IncrementalWilliamsMath().update(key,bars)
        assertEquals(expected,requireNotNull(points.last().teeth),1e-10)
        val first = IncrementalWilliamsMath()
        first.update(key,bars.take(5500))
        val recovered = IncrementalWilliamsMath()
        assertTrue(recovered.restore(key,requireNotNull(first.checkpoint())))
        assertEquals(points.takeLast(500),recovered.update(key,bars.takeLast(500)))
        assertEquals(expected,requireNotNull(recovered.update(key,bars.takeLast(500)).last().teeth),1e-10)
        assertEquals(bars.first().openMs,recovered.seedOpenMs)
    }
}
