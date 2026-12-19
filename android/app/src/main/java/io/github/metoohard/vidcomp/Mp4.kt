package io.github.metoohard.vidcomp

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/** Moves the index of an MP4 to the front, so it can start playing before all of it is downloaded, and drops unused space. */
object Mp4 {
    private class Box(val type: String, val start: Long, val size: Long) { var moved = 0L }

    /** Returns false, leaving [to] useless, when the file is not laid out as expected. The original is fine to use then. */
    fun indexFirst(from: File, to: File): Boolean = RandomAccessFile(from, "r").use { f ->
        val boxes = ArrayList<Box>()
        var at = 0L
        while (at + 8 <= f.length()) {
            f.seek(at)
            var size = f.readInt().toLong() and 0xFFFFFFFFL
            val type = ByteArray(4).also { f.readFully(it) }.toString(Charsets.ISO_8859_1)
            if (size == 1L) size = f.readLong()
            if (size == 0L) size = f.length() - at
            if (size < 8 || at + size > f.length()) return false
            if (type != "free" && type != "skip") boxes += Box(type, at, size)
            at += size
        }
        val index = boxes.singleOrNull { it.type == "moov" } ?: return false
        if (index.size > 50_000_000) return false
        val order = boxes.filter { it.type == "ftyp" } + index + boxes.filter { it.type != "ftyp" && it !== index }
        at = 0
        for (b in order) { b.moved = at - b.start; at += b.size }

        val moov = ByteArray(index.size.toInt())
        f.seek(index.start)
        f.readFully(moov)
        if (!shift(ByteBuffer.wrap(moov), 8, moov.size) { old -> boxes.firstOrNull { old >= it.start && old < it.start + it.size }?.let { old + it.moved } }) return false

        to.outputStream().use { out ->
            for (b in order) {
                if (b === index) { out.write(moov); continue }
                f.seek(b.start)
                val buffer = ByteArray(1 shl 16)
                var left = b.size
                while (left > 0) {
                    val n = f.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                    if (n < 0) return false
                    out.write(buffer, 0, n)
                    left -= n
                }
            }
        }
        true
    }

    // The index lists where in the file every piece of sound and picture is. Those places have moved.
    private fun shift(b: ByteBuffer, start: Int, end: Int, place: (Long) -> Long?): Boolean {
        var at = start
        while (at + 8 <= end) {
            val size = b.getInt(at)
            if (size < 8 || at + size > end) return false
            when (val type = String(b.array(), at + 4, 4, Charsets.ISO_8859_1)) {
                "trak", "mdia", "minf", "stbl" -> if (!shift(b, at + 8, at + size, place)) return false
                "stco", "co64" -> {
                    val width = if (type == "stco") 4 else 8
                    val count = b.getInt(at + 12)
                    if (count < 0 || 16 + count.toLong() * width > size) return false
                    for (i in 0 until count) {
                        val p = at + 16 + i * width
                        val new = place(if (width == 4) b.getInt(p).toLong() and 0xFFFFFFFFL else b.getLong(p)) ?: return false
                        if (width == 8) b.putLong(p, new) else if (new > 0xFFFFFFFFL) return false else b.putInt(p, new.toInt())
                    }
                }
            }
            at += size
        }
        return true
    }
}
