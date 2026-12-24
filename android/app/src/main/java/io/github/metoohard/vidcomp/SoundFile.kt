package io.github.metoohard.vidcomp

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/** What sound can be saved as. Android has no MP3 encoder, but MP3 sound can be taken out as it is. */
enum class Format(val title: String, val ending: String, val mime: String) {
    AUTO("Automatic", "", ""), M4A("M4A", "m4a", "audio/mp4"), OPUS("Opus", "ogg", "audio/ogg"),
    WAV("WAV", "wav", "audio/x-wav"), MP3("MP3", "mp3", "audio/mpeg");

    companion object {
        val choices = listOf(AUTO, M4A, OPUS, WAV)

        /** The file type that holds this kind of sound unchanged, or null when it has to be converted. */
        fun holding(mime: String?) = when (mime) {
            MediaFormat.MIMETYPE_AUDIO_AAC -> M4A
            MediaFormat.MIMETYPE_AUDIO_OPUS -> OPUS
            MediaFormat.MIMETYPE_AUDIO_MPEG -> MP3
            MediaFormat.MIMETYPE_AUDIO_RAW -> WAV
            else -> null
        }
    }
}

/**
 * Takes the first sound track out of a file without encoding it again.
 * [step] is called along the way with the position in microseconds, and may throw to stop.
 */
class SoundFile(private val open: (MediaExtractor) -> Unit, private val cut: Cut?, private val step: (Long) -> Unit) {
    private val from = cut?.fromUs ?: 0L
    private val to = cut?.toUs ?: Long.MAX_VALUE

    fun save(format: Format, out: File) = read { extractor, track ->
        when (format) {
            Format.WAV -> decode(extractor, track, out)
            Format.MP3 -> out.outputStream().channel.use { file -> samples(extractor, track) { data, _ -> file.write(data) } }
            Format.OPUS -> {
                val head = track.getByteBuffer("csd-0")?.let { b -> ByteArray(b.remaining()).also { b.duplicate().get(it) } }
                if (head == null || head.size < 19 || !head.decodeToString(0, 8).startsWith("OpusHead")) throw Exception("Unknown kind of Opus sound")
                OggOpus(out, head).use { file -> samples(extractor, track) { data, _ -> file.write(data) } }
            }
            else -> mux(extractor, track, out)
        }
    }

    private fun read(use: (MediaExtractor, MediaFormat) -> Unit) {
        val extractor = MediaExtractor()
        try {
            open(extractor)
            val index = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
            extractor.selectTrack(index)
            if (from > 0) extractor.seekTo(from, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            use(extractor, extractor.getTrackFormat(index))
        } finally {
            extractor.release()
        }
    }

    // The packets of the part to keep, which can start or end a few hundredths of a second off.
    private fun samples(extractor: MediaExtractor, track: MediaFormat, each: (ByteBuffer, Long) -> Unit) {
        val data = ByteBuffer.allocateDirect(max(1 shl 20, track.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 0)))
        var first = -1L
        while (true) {
            val size = extractor.readSampleData(data, 0)
            val time = extractor.sampleTime
            if (size < 0 || time >= to) break
            if (time >= from) {
                if (first < 0) first = time
                data.position(0).limit(size)
                each(data, time - first)
                data.clear()
            }
            step(time)
            extractor.advance()
        }
        if (first < 0) throw Exception("No sound in this part")
    }

    private fun mux(extractor: MediaExtractor, track: MediaFormat, out: File) {
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val index = muxer.addTrack(track)
            muxer.start()
            val info = MediaCodec.BufferInfo()
            samples(extractor, track) { data, time ->
                info.set(0, data.limit(), time, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                muxer.writeSampleData(index, data, info)
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
    }

    private fun decode(extractor: MediaExtractor, track: MediaFormat, out: File) {
        val codec = MediaCodec.createDecoderByType(track.getString(MediaFormat.KEY_MIME)!!)
        try {
            codec.configure(track, null, null, 0)
            codec.start()
            RandomAccessFile(out, "rw").use { file ->
                file.setLength(0)
                file.write(ByteArray(44))   // the header, once the size is known
                var rate = track.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                var channels = track.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                var encoding = track.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                val info = MediaCodec.BufferInfo()
                var fed = false
                var ended = false
                while (!ended) {
                    if (!fed) {
                        val i = codec.dequeueInputBuffer(5000)
                        if (i >= 0) {
                            val size = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                            fed = size < 0 || extractor.sampleTime >= to
                            if (fed) codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            else { codec.queueInputBuffer(i, 0, size, extractor.sampleTime, 0); extractor.advance() }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 5000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) codec.outputFormat.let {
                        rate = it.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = it.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        encoding = it.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    } else if (o >= 0) {
                        if (info.size > 0) {
                            val pcm = to16Bit(codec.getOutputBuffer(o)!!.apply { position(info.offset); limit(info.offset + info.size) }, encoding)
                            // Decoded sound can be cut anywhere, so keep exactly the part that was chosen.
                            val frames = pcm.size / 2 / channels
                            fun at(us: Long) = ((us - info.presentationTimeUs) * rate / 1e6).coerceIn(0.0, frames.toDouble()).toInt() * 2 * channels
                            val start = if (cut == null) 0 else at(from)
                            val end = if (cut == null) pcm.size else at(to)
                            if (end > start) file.write(pcm, start, end - start)
                        }
                        codec.releaseOutputBuffer(o, false)
                        step(info.presentationTimeUs)
                        ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    }
                }
                val bytes = file.length() - 44
                if (bytes <= 0) throw Exception("No sound in this part")
                if (bytes > 0xFFFFFFFFL - 44) throw Exception("Too long for a WAV file")
                file.seek(0)
                file.write(ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).put("RIFF".toByteArray()).putInt((bytes + 36).toInt()).put("WAVEfmt ".toByteArray())
                    .putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * channels * 2).putShort((channels * 2).toShort()).putShort(16)
                    .put("data".toByteArray()).putInt(bytes.toInt()).array())
            }
        } finally {
            codec.release()
        }
    }

    private fun to16Bit(data: ByteBuffer, encoding: Int): ByteArray {
        data.order(ByteOrder.LITTLE_ENDIAN)
        val width = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            AudioFormat.ENCODING_PCM_16BIT -> return ByteArray(data.remaining()).also { data.get(it) }
            else -> throw Exception("This kind of sound cannot be converted")
        }
        val out = ByteBuffer.allocate(data.remaining() / width * 2).order(ByteOrder.LITTLE_ENDIAN)
        while (data.remaining() >= width) {
            if (encoding == AudioFormat.ENCODING_PCM_FLOAT) out.putShort((data.getFloat() * 32768).coerceIn(-32768f, 32767f).toInt().toShort())
            else { data.position(data.position() + width - 2); out.putShort(data.getShort()) }   // the two highest bytes
        }
        return out.array()
    }
}
