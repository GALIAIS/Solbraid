package com.galiais.agent.engine.fs

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class HexSearchHit(val offset: Long, val length: Int)
data class HexDataInspection(
    val int8: Byte, val uint8: Int, val int16Le: Short?, val int16Be: Short?,
    val int32Le: Int?, val int32Be: Int?, val int64Le: Long?, val float32Le: Float?,
    val float64Le: Double?, val utf8Preview: String,
)

object HexEditorEngine {
    fun parseHexString(input: String): ByteArray {
        val digits = input.filterNot(Char::isWhitespace)
        require(digits.length % 2 == 0 && digits.all { it.digitToIntOrNull(16) != null }) { "Invalid hex byte sequence" }
        return ByteArray(digits.length / 2) { digits.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    /** Carry the matched prefix between buffers, including overlapping matches. */
    fun searchHexPattern(file: File, pattern: ByteArray, startOffset: Long = 0L, maxHits: Int = 500): List<HexSearchHit> {
        require(pattern.isNotEmpty() && startOffset >= 0 && maxHits >= 0)
        val prefix = IntArray(pattern.size)
        fun advance(matched: Int, byte: Byte): Int {
            var n = matched
            while (n > 0 && byte != pattern[n]) n = prefix[n - 1]
            return if (byte == pattern[n]) n + 1 else n
        }
        for (i in 1 until pattern.size) prefix[i] = advance(prefix[i - 1], pattern[i])
        val hits = mutableListOf<HexSearchHit>()
        RandomAccessFile(file, "r").use { input ->
            input.seek(startOffset)
            var offset = startOffset
            var matched = 0
            val buffer = ByteArray(65536)
            while (hits.size < maxHits) {
                val count = input.read(buffer)
                if (count < 0) break
                for (i in 0 until count) {
                    matched = advance(matched, buffer[i])
                    offset++
                    if (matched == pattern.size) {
                        hits += HexSearchHit(offset - matched, matched)
                        matched = prefix[matched - 1]
                        if (hits.size == maxHits) break
                    }
                }
            }
        }
        return hits
    }

    @Synchronized
    fun patchBytes(file: File, offset: Long, newBytes: ByteArray, createBackup: Boolean = true) {
        require(file.isFile && offset >= 0 && offset <= file.length() - newBytes.size)
        if (newBytes.isEmpty()) return
        if (createBackup) writeFsAtomically(File(file.path + ".bak")) { file.copyTo(it, overwrite = true) }
        RandomAccessFile(file, "rw").use {
            it.seek(offset)
            it.write(newBytes)
            it.fd.sync()
        }
    }

    fun inspectBytesAt(bytes: ByteArray, offsetInBuf: Int): HexDataInspection {
        require(offsetInBuf in bytes.indices)
        val le = ByteBuffer.wrap(bytes, offsetInBuf, bytes.size - offsetInBuf).slice().order(ByteOrder.LITTLE_ENDIAN)
        val be = le.duplicate().order(ByteOrder.BIG_ENDIAN)
        val n = le.remaining()
        val b = le.get(0)
        return HexDataInspection(b, b.toInt() and 255,
            if (n >= 2) le.getShort(0) else null, if (n >= 2) be.getShort(0) else null,
            if (n >= 4) le.getInt(0) else null, if (n >= 4) be.getInt(0) else null,
            if (n >= 8) le.getLong(0) else null, if (n >= 4) le.getFloat(0) else null,
            if (n >= 8) le.getDouble(0) else null, String(bytes, offsetInBuf, minOf(32, n), Charsets.UTF_8))
    }
}
