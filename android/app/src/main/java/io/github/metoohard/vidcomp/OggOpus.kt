package io.github.metoohard.vidcomp

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Writes Opus packets into an .ogg file, about a second to a page.
 * Android's own writer gives every packet a page, which adds 11 kbps: more than the sound itself at small sizes.
 */
class OggOpus(file: File, head: ByteArray) : Closeable {
    private val out = file.outputStream().buffered()
    private val lengths = ByteArrayOutputStream()   // of the packets in this page, the way Ogg writes them
    private val body = ByteArrayOutputStream()
    private var page = 0
    private var samples = 0L     // at 48 kHz, as Ogg counts Opus, with the few that players skip at the start
    private var waiting = 0      // samples in the page that is being filled

    init {
        add(head); flush(FIRST, 0)
        val maker = "VidComp".toByteArray()
        add(ByteBuffer.allocate(16 + maker.size).order(ByteOrder.LITTLE_ENDIAN).put("OpusTags".toByteArray()).putInt(maker.size).put(maker).putInt(0).array())
        flush(0, 0)
    }

    fun write(data: ByteBuffer) {
        val packet = ByteArray(data.remaining()).also { data.get(it) }
        if (packet.isEmpty()) return
        if (waiting >= 48000 || lengths.size() + packet.size / 255 + 1 > 255) flush(0, samples)
        add(packet)
        duration(packet).let { waiting += it; samples += it }
    }

    override fun close() {
        flush(LAST, samples)
        out.close()
    }

    private fun add(packet: ByteArray) {
        repeat(packet.size / 255) { lengths.write(255) }
        lengths.write(packet.size % 255)
        body.write(packet)
    }

    private fun flush(kind: Int, position: Long) {
        val bytes = ByteBuffer.allocate(27 + lengths.size() + body.size()).order(ByteOrder.LITTLE_ENDIAN)
            .put("OggS".toByteArray()).put(0).put(kind.toByte()).putLong(position).putInt(SERIAL).putInt(page++).putInt(0)
            .put(lengths.size().toByte()).put(lengths.toByteArray()).put(body.toByteArray()).array()
        var crc = 0
        for (b in bytes) crc = (crc shl 8) xor TABLE[(crc ushr 24) xor (b.toInt() and 0xFF)]
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(22, crc)
        out.write(bytes)
        lengths.reset()
        body.reset()
        waiting = 0
    }

    companion object {
        private const val FIRST = 2
        private const val LAST = 4
        private const val SERIAL = 0x56696443
        private val TABLE = IntArray(256) { i -> (0 until 8).fold(i shl 24) { r, _ -> if (r < 0) (r shl 1) xor 0x04C11DB7 else r shl 1 } }

        /** How many samples a packet holds, from its first byte (RFC 6716, section 3.1). */
        private fun duration(packet: ByteArray): Int {
            val first = packet[0].toInt() and 0xFF
            val config = first shr 3
            val frame = when {
                config < 12 -> intArrayOf(480, 960, 1920, 2880)[config and 3]
                config < 16 -> 480 shl (config and 1)
                else -> 120 shl (config and 3)
            }
            return frame * when (first and 3) { 0 -> 1; 3 -> if (packet.size > 1) packet[1].toInt() and 0x3F else 0; else -> 2 }
        }
    }
}
