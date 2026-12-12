package com.galiais.agent.engine.fs

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

data class ImageExifInfo(
    val make: String?, val model: String?, val dateTimeOriginal: String?, val exposureTime: String?,
    val fNumber: String?, val iso: String?, val focalLength: String?, val width: Int?, val height: Int?,
    val orientation: Int?, val gpsLatitude: Double?, val gpsLongitude: Double?, val extraTags: Map<String, String>,
)

object ExifReader {
    private val signature = byteArrayOf(69, 120, 105, 102, 0, 0)
    private val date = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT)

    fun formatExifDateToken(info: ImageExifInfo?): String? = info?.dateTimeOriginal?.let {
        try {
            LocalDateTime.parse(it, date).format(DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss"))
        } catch (_: DateTimeParseException) { null }
    }

    fun readExif(file: File): ImageExifInfo? = try {
        DataInputStream(file.inputStream().buffered()).use(::readJpeg)
    } catch (_: EOFException) { null }

    private fun readJpeg(input: DataInputStream): ImageExifInfo? {
        if (input.readUnsignedShort() != 0xffd8) return null
        while (input.read() == 0xff) {
            var marker = input.readUnsignedByte()
            while (marker == 0xff) marker = input.readUnsignedByte()
            if (marker == 0xda || marker == 0xd9) break
            if (marker == 1 || marker in 0xd0..0xd8) continue
            val length = input.readUnsignedShort() - 2
            if (length < 0) return null
            val bytes = ByteArray(length)
            input.readFully(bytes)
            if (marker == 0xe1 && length >= 14 && signature.indices.all { bytes[it] == signature[it] }) {
                val tiff = ByteBuffer.wrap(bytes, 6, length - 6).slice()
                val result = parseTiff(tiff)
                if (result != null) return result
            }
        }
        return null
    }

    private data class Field(val data: ByteBuffer, val type: Int, val count: Int) {
        fun ascii() = if (type == 2) String(data.array(), data.arrayOffset(), count, Charsets.US_ASCII)
            .substringBefore('\u0000').trim().takeIf { it.isNotEmpty() } else null

        fun integer(): Int? = when (type) {
            1 -> data.get(0).toInt() and 255
            3 -> data.getShort(0).toInt() and 65535
            4 -> data.getInt(0).takeIf { it >= 0 }
            else -> null
        }

        fun fraction(index: Int = 0): Pair<Long, Long>? {
            if (index !in 0 until count || type != 5 && type != 10) return null
            fun word(pos: Int): Long = data.getInt(index * 8 + pos).toLong().let { if (type == 5) it and 0xffffffffL else it }
            val divisor = word(4)
            return if (divisor == 0L) null else word(0) to divisor
        }

        fun decimal(index: Int = 0) = fraction(index)?.let { (a, b) -> a.toDouble() / b }
    }

    private fun ifd(tiff: ByteBuffer, offset: Int?): Map<Int, Field> {
        if (offset == null || offset !in 8..tiff.limit() - 2) return emptyMap()
        val count = tiff.getShort(offset).toInt() and 65535
        if (count > (tiff.limit() - offset - 2) / 12) return emptyMap()
        return buildMap {
            for (i in 0 until count) {
                val pos = offset + 2 + i * 12
                val type = tiff.getShort(pos + 2).toInt()
                val unit = when (type) { 1, 2, 7 -> 1; 3 -> 2; 4, 9 -> 4; 5, 10 -> 8; else -> continue }
                val n = tiff.getInt(pos + 4)
                if (n !in 1..tiff.limit() / unit) continue
                val size = n * unit
                val start = if (size <= 4) pos + 8 else tiff.getInt(pos + 8)
                if (start !in 0..tiff.limit() - size) continue
                val data = tiff.duplicate().apply { position(start); limit(start + size) }.slice().order(tiff.order())
                put(tiff.getShort(pos).toInt() and 65535, Field(data, type, n))
            }
        }
    }

    private fun coordinate(fields: Map<Int, Field>, tag: Int, positive: String, negative: String): Double? {
        val field = fields[tag] ?: return null
        val degrees = field.decimal(0) ?: return null
        val minutes = field.decimal(1) ?: return null
        val seconds = field.decimal(2) ?: return null
        val value = degrees + minutes / 60 + seconds / 3600
        if (minutes !in 0.0..<60.0 || seconds !in 0.0..<60.0 || value !in 0.0..(if (tag == 2) 90.0 else 180.0)) return null
        return when (fields[tag - 1]?.ascii()) { positive -> value; negative -> -value; else -> null }
    }

    private fun parseTiff(tiff: ByteBuffer): ImageExifInfo? {
        when (tiff.getShort(0).toInt()) {
            0x4949 -> tiff.order(ByteOrder.LITTLE_ENDIAN)
            0x4d4d -> tiff.order(ByteOrder.BIG_ENDIAN)
            else -> return null
        }
        if (tiff.getShort(2).toInt() != 42) return null
        val root = ifd(tiff, tiff.getInt(4))
        if (root.isEmpty()) return null
        val exif = ifd(tiff, root[0x8769]?.integer())
        val gps = ifd(tiff, root[0x8825]?.integer())
        val extra = (root + exif).mapNotNull { (tag, field) ->
            val value = field.ascii() ?: field.integer()?.toString() ?: field.decimal()?.toString()
            value?.let { "0x" + tag.toString(16).padStart(4, '0') to it }
        }.toMap()
        return ImageExifInfo(root[0x10f]?.ascii(), root[0x110]?.ascii(), exif[0x9003]?.ascii() ?: root[0x132]?.ascii(),
            exif[0x829a]?.fraction()?.let { (a, b) -> "$a/$b" }, exif[0x829d]?.decimal()?.toString(),
            (exif[0x8827] ?: exif[0x8833])?.integer()?.toString(), exif[0x920a]?.decimal()?.toString(),
            (exif[0xa002] ?: root[0x100])?.integer(), (exif[0xa003] ?: root[0x101])?.integer(),
            root[0x112]?.integer(), coordinate(gps, 2, "N", "S"), coordinate(gps, 4, "E", "W"), extra)
    }
}
