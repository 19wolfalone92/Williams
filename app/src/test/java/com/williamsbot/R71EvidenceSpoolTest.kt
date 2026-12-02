package com.williamsbot

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.StringWriter

class R71EvidenceSpoolTest {
    @Test fun exactRowsIndexedPrefixAndNoFutureEvidence() {
        val f=File.createTempFile("r71-spool", ".jsonl")
        try {
            val spool=R71EvidenceSpool(f)
            val a="""{"id":1,"text":"проверка"}"""
            val b="""{"id":2}"""
            val c="""{"id":3}"""
            spool.append(a,"signed");spool.append(b,"public")
            val watermark=spool.count
            spool.append(c,"signed")
            assertEquals(listOf(a),spool.readIndexed("signed",watermark){it.toList()})
            assertEquals(listOf(a,c),spool.readIndexed("signed",spool.count){it.toList()})
            assertEquals(listOf(b),spool.readIndexed("public",spool.count){it.toList()})
            assertEquals(emptyList<String>(),spool.readIndexed("missing",spool.count){it.toList()})
            val out=StringWriter();spool.writeArray(out)
            assertEquals("[$a,$b,$c]",out.toString())
        } finally { f.delete() }
    }
    @Test fun explicitDurationAndExactDeadline() {
        for(seconds in listOf(900L,1800L,7200L,11400L,86400L)) {
            val duration=seconds*1000
            assertEquals(duration,R71ObservationControl.parse(duration.toString(),true))
            val end=R71ObservationControl.deadline(12345,duration)
            assertFalse(R71ObservationControl.horizonReached(12345,end-1,duration))
            assertTrue(R71ObservationControl.horizonReached(12345,end,duration))
        }
        assertEquals(180000L,R71ObservationControl.parse(null,false))
        for(value in listOf(null,"", "junk", "0", "-1", "999", "86400001", "9223372036854775808")) {
            try { R71ObservationControl.parse(value,true); fail("accepted $value") }
            catch(_:IllegalArgumentException) {}
        }
    }
}
