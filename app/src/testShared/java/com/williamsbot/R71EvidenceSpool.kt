package com.williamsbot

import java.io.File
import java.io.Writer
import java.io.RandomAccessFile

/** Test-only, lossless JSON-lines spool. A record is committed after its fields
 * are final. Only individual rows, never the entire diagnostic trace, are
 * materialized. Callers serialize related transport events under their lock.
 */
internal class R71EvidenceSpool(val file: File) {
    @Volatile var count: Long = 0
        private set
    private data class IndexEntry(val ordinal:Long,val offset:Long,val bytes:Int)
    private val offsets=mutableMapOf<String,MutableList<IndexEntry>>()
    init { file.writeText("") }

    @Synchronized fun append(raw: String, key:String?=null) {
        require(raw.startsWith("{") && raw.endsWith("}") && '\n' !in raw && '\r' !in raw)
        val offset=file.length()
        val bytes=(raw+"\n").toByteArray(Charsets.UTF_8)
        file.appendBytes(bytes)
        if(key!=null) offsets.getOrPut(key){mutableListOf()}.add(IndexEntry(count,offset,bytes.size-1))
        count++
    }

    /** Read a committed prefix by route without holding the transport lock.
     * Future appends cannot enter a previously captured observation watermark.
     */
    fun <T> readIndexed(key:String, watermark:Long, block:(Sequence<String>)->T):T {
        val positions=synchronized(this) {
            require(watermark in 0L..count)
            offsets[key].orEmpty().takeWhile { it.ordinal<watermark }
        }
        return RandomAccessFile(file,"r").use { reader ->
            block(positions.asSequence().map { entry ->
                reader.seek(entry.offset)
                val bytes=ByteArray(entry.bytes)
                reader.readFully(bytes)
                check(reader.read()==10) { "R71_EVIDENCE_RECORD_BOUNDARY" }
                bytes.toString(Charsets.UTF_8)
            })
        }
    }

    fun <T> read(block: (Sequence<String>) -> T): T = file.useLines(Charsets.UTF_8, block)

    fun writeArray(writer: Writer) {
        writer.write("[")
        var seen = 0L
        read { lines -> lines.forEach { raw ->
            if (seen++ > 0) writer.write(",")
            writer.write(raw)
        } }
        check(seen == count) { "R71_EVIDENCE_RECORD_COUNT" }
        writer.write("]")
    }
}

/** Duration is test control only, not a production clock or order lifetime. */
internal object R71ObservationControl {
    fun parse(raw: String?, extended: Boolean): Long {
        if (raw == null) {
            require(!extended) { "R71_MISSING_OBSERVATION_MS" }
            return 180_000L // existing legacy instrumentation default
        }
        val value = requireNotNull(raw.toLongOrNull()) { "R71_INVALID_OBSERVATION_MS" }
        require(value in 1_000L..86_400_000L) { "R71_OBSERVATION_MS_RANGE" }
        return value
    }

    fun deadline(start: Long, duration: Long): Long {
        require(start >= 0L && duration in 1_000L..86_400_000L)
        return Math.addExact(start, duration)
    }

    fun horizonReached(start: Long, end: Long, duration: Long): Boolean = end >= deadline(start, duration)
}
