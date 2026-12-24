package io.github.metoohard.vidcomp

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** What has to be known about a file to choose settings for it. */
data class Media(
    val seconds: Double, val width: Int, val height: Int, val fps: Double,
    val hasVideo: Boolean, val hasAudio: Boolean, val channels: Int, val sampleRate: Int, val hdr: Boolean,
    val soundMime: String?, val soundKbps: Double,   // 0 when the file does not say
) {
    val shortSide get() = min(width, height)
}

class Sound(val kbps: Double, val channels: Int, val rate: Int, val opus: Boolean = false) {
    companion object {
        // The least Android's AAC encoder does. Its Opus encoder stops at 5 kbps and needs as much again for packing, so it is no smaller.
        const val LOWEST = 8.0
        const val LOWEST_OPUS = 6.0
        fun opus(kbps: Double, m: Media) = Sound(kbps, if (kbps < 32) 1 else min(m.channels, 2), 48000, true)
        private val ladder = doubleArrayOf(128.0, 96.0, 64.0, 48.0, 32.0, 24.0, 16.0, LOWEST)
        fun below(kbps: Double) = ladder.first { it < kbps }

        fun of(kbps: Double, m: Media): Sound {
            val rate = when {
                kbps >= 48 -> m.sampleRate
                kbps >= 32 -> 32000
                kbps >= 24 -> 22050
                kbps >= 16 -> 16000
                else -> 8000
            }
            return Sound(kbps, if (kbps < 64) 1 else min(m.channels, 2), min(rate, m.sampleRate))
        }
    }
}

class Plan(
    val videoKbps: Double, val sound: Sound?, val width: Int, val height: Int, val shortSide: Int, val fps: Double,
    val step: Int, val lastStep: Int, val potato: Boolean, val otherKbps: Double,
) {
    val last get() = step == lastStep

    companion object {
        // Below 720p: picture height and highest frame rate, in the order they are given up.
        private val small = listOf(720 to 30, 540 to 30, 480 to 30, 360 to 30, 240 to 30, 144 to 30, 144 to 15, 96 to 15, 96 to 10, 64 to 10, 48 to 5)

        /**
         * Spend the size budget: take out container and sound, then pick the largest picture the rest can carry.
         * [firstStep] skips the larger pictures, and [maxAudio] the better sound, when those have already turned out too big.
         */
        fun of(m: Media, target: Long, firstStep: Int, maxAudio: Double): Plan {
            val total = target * 8 / 1000.0 / m.seconds
            val sound = if (!m.hasAudio) null else Sound.of(min(maxAudio, when {
                total >= 1500 -> 128.0
                total >= 700 -> 96.0
                total >= 350 -> 64.0
                total >= 150 -> 48.0
                total >= 90 -> 32.0
                total >= 50 -> 24.0
                total >= 30 -> 16.0
                else -> Sound.LOWEST
            }), m)

            val src = m.shortSide
            val options = buildList {
                add(src to m.fps)
                for (h in listOf(1440, 1080, 900, 720)) if (h < src) add(h to m.fps)
                if (src < 720) add(src to min(m.fps, 30.0))
                for ((h, fps) in small) if (h <= src) add(h to min(m.fps, fps.toDouble()))
            }.distinct()

            var step = min(firstStep, options.size - 1)
            while (true) {
                val (side, fps) = options[step]
                val scale = side.toDouble() / src
                val packets = if (sound == null) 0.0 else sound.rate / 1024.0
                val other = (fps * 16 + packets * 13) * 8 / 1000 + (sound?.kbps ?: 0.0)
                val video = total * 0.985 - other
                // Rough H.264 "looks fine" line: 4500 kbps at 1080p60, scaled by pixel rate.
                val fine = video >= 4500 * (m.width * scale * m.height * scale * fps / (1920.0 * 1080 * 60)).pow(0.75)
                if (fine || step == options.size - 1)
                    return Plan(max(1.0, video), sound, even(m.width * scale), even(m.height * scale), side, fps,
                        step, options.size - 1, !fine || side < min(src, 360), other)
                step++
            }
        }

        private fun even(x: Double) = max(16, Math.round(x / 2).toInt() * 2)
    }
}
