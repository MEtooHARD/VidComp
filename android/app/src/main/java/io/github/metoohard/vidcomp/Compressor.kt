package io.github.metoohard.vidcomp

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.EncoderSelector
import androidx.media3.transformer.EncoderUtil
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppMp4Muxer
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.google.common.collect.ImmutableList
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

class Cancelled : Exception()

/** Compresses one file, or takes out its sound, into the job's folder. [run] blocks, so it belongs on a background thread. */
@UnstableApi
class Compressor(private val context: Context, private val job: Job) {
    private val main = Handler(Looper.getMainLooper())
    private val uri = job.uri!!
    private val asIs = job.targetMb <= 0
    private val limit = if (asIs) Long.MAX_VALUE / 16 else (job.targetMb * 1_000_000).toLong()   // the smaller definition of MB, so it fits whichever one a site uses
    private var target = limit                                 // what to aim for, which a trim can lower

    // The best result so far: the largest that fits, or else the smallest. Kept even when over the limit.
    private var best: File? = null
    private var detail = ""
    private var verb = "Compressing"

    fun run() {
        job.folder.mkdirs()
        val fits = job.size in 1..limit && job.cut == null
        if (fits && !job.extract) return keepAsIs("Already fits")
        var media = probe()
        val wasVideo = media.hasVideo
        val own = Format.holding(media.soundMime)
        if (job.extract) {
            if (!media.hasAudio) throw Exception("No sound in this file that this phone can read")
            val same = job.format == Format.AUTO || (job.format == own && job.name.endsWith("." + own.ending, true))
            if (fits && !wasVideo && same) return keepAsIs(if (!asIs) "Already fits" else if (job.format == Format.AUTO) "Already an audio file" else "Already ${job.format.title}")
            verb = if (wasVideo) "Extracting" else "Converting"
            media = media.copy(hasVideo = false)   // from here on, only the sound counts
        }
        job.cut?.let { cut ->
            val seconds = min(cut.seconds, media.seconds - cut.fromUs / 1e6)
            if (seconds <= 0) throw Exception("The trimmed part is past the end of the file")
            // A short part can have far more room than it needs. Allow some more than the same part of the original had
            // (H.264 needs more for the same look than newer formats), but no more: it would only be a bigger file.
            // (Extracted sound has its own maximum, in sound().)
            if (!job.extract) {
                if (job.size > 0) target = min(target, (job.size * seconds / media.seconds * (if (media.hasVideo) 1.5 else 1.05)).toLong())
                else if (asIs) target = (seconds * 2_000_000).toLong()   // the size is not known: allow 16 Mbps
            }
            media = media.copy(seconds = seconds)
        }
        val copyAs = own.takeIf { (job.extract || (asIs && !wasVideo)) && (job.format == Format.AUTO || job.format == own) }
        var format = if (job.format == Format.AUTO) Format.M4A else job.format
        if (media.hasVideo) video(media)
        else if (copyAs != null && copySound(copyAs, media)) format = copyAs
        else sound(media, format)
        var file = best ?: throw Exception("Could not compress this file")
        val tidy = File(job.folder, "tidy")
        if ((media.hasVideo || format == Format.M4A) && Mp4.indexFirst(file, tidy)) { file.delete(); file = tidy } else tidy.delete()
        val bytes = file.length()
        val over = bytes > limit
        job.mime = if (media.hasVideo) "video/mp4" else format.mime
        val label = when {
            !asIs -> " (${plain(if (over) bytes / 1e6 else job.targetMb)}MB)"
            job.extract && wasVideo -> " (audio)"
            job.cut != null -> " (trimmed)"
            else -> ""
        }
        val name = stem() + label + "." + if (media.hasVideo) "mp4" else format.ending
        finish(file, name, "${size(job.size)} → ${size(bytes)}, " + (if (over) "over the ${plain(job.targetMb)} MB limit, " else "") + detail)
    }

    // Still worth having here: it can be passed on like any other result.
    private fun keepAsIs(why: String) {
        val copy = File(job.folder, "copy")
        context.contentResolver.openInputStream(uri)!!.use { i -> copy.outputStream().use { i.copyTo(it) } }
        job.mime = context.contentResolver.getType(uri) ?: "video/*"
        val ending = job.name.substringAfterLast('.', "").filter { it.isLetterOrDigit() }.take(8)
        finish(copy, stem() + if (ending == "") "" else ".$ending", "$why (${size(job.size)}), not changed")
    }

    private fun finish(file: File, name: String, text: String) {
        val result = File(job.folder, name)
        if (!file.renameTo(result)) throw Exception("Could not keep the result")
        job.text = text
        job.file = result
        job.remember()
        job.state = State.DONE
    }

    // Other apps choose the name, so make it safe for a file. 70 characters fit in any language.
    private fun stem() = job.name.substringBeforeLast('.', job.name).replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").take(70).trim().ifEmpty { "file" }

    private fun probe(): Media {
        var width = 0; var height = 0; var fps = 0.0; var seconds = 0.0
        MediaMetadataRetriever().use { r ->
            r.setDataSource(context, uri)
            fun number(key: Int) = r.extractMetadata(key)?.toDoubleOrNull() ?: 0.0
            seconds = number(MediaMetadataRetriever.METADATA_KEY_DURATION) / 1000
            width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
            height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
            if (number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION).toInt() % 180 != 0) width = height.also { height = width }
            if (seconds > 0) fps = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT) / seconds
        }
        var video = false; var audio = false; var channels = 2; var rate = 48000; var hdr = false
        var soundMime: String? = null; var soundKbps = 0.0
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/") && !video) {
                    video = true
                    hdr = f.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0) in listOf(MediaFormat.COLOR_TRANSFER_HLG, MediaFormat.COLOR_TRANSFER_ST2084)
                    if (fps !in 1.0..1000.0) fps = if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) f.getNumber(MediaFormat.KEY_FRAME_RATE)!!.toDouble() else 30.0
                } else if (mime.startsWith("audio/") && !audio) {
                    audio = true
                    soundMime = mime
                    soundKbps = f.getInteger(MediaFormat.KEY_BIT_RATE, 0) / 1000.0
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                }
            }
        } finally {
            extractor.release()
        }
        if (!video && !audio || seconds <= 0) throw Exception("Not a video or audio file this phone can read")
        // With a changing bitrate, the file only names that of its beginning.
        if (!video) soundKbps = max(soundKbps, job.size * 8 / 1000.0 / seconds)
        return Media(seconds, width, height, fps, video && width > 0 && height > 0, audio, channels, rate, hdr, soundMime, soundKbps)
    }

    private fun video(m: Media) {
        var step = 0
        var maxAudio = Double.MAX_VALUE
        while (true) {
            val plan = Plan.of(m, target, step, maxAudio)
            val hint = if (plan.potato) ", potato quality" else ""
            var kbps = plan.videoKbps
            var previous = 0L
            for (attempt in 1..4) {
                val label = if (best == null) verb else "Adjusting size"
                val size = offer(export(m, plan, kbps, plan.sound, label, hint), "${plan.shortSide}p ${Math.round(plan.fps)}fps$hint")
                if (size <= target && (size >= target * 0.85 || attempt > 1)) return
                if (previous > 0 && size > previous * 0.99) break   // asking for less no longer helps
                if (size > target && kbps <= 1) break
                previous = if (size > target) size else 0
                // One pass only lands near the size asked for, so correct it by how far off it was.
                val got = max(0.5, size * 8 / 1000.0 / m.seconds - plan.otherKbps)
                kbps = max(1.0, kbps * min(2.0, plan.videoKbps / got) * 0.96)
            }
            if (best!!.length() <= target) return
            val sound = plan.sound
            if (!plan.last) step = plan.step + 1
            else if (sound != null && sound.kbps > Sound.LOWEST) {   // the picture cannot shrink any more, but the sound can
                step = plan.lastStep
                maxAudio = Sound.below(sound.kbps)
            } else return
        }
    }

    private fun soundFile(m: Media, open: (MediaExtractor) -> Unit, cut: Cut?) = SoundFile(open, cut) { us ->
        if (job.cancelled) throw Cancelled()
        val p = ((us - (cut?.fromUs ?: 0)) / 1e4 / m.seconds).toInt().coerceIn(0, 100)
        if (p != job.percent) {
            job.percent = p
            job.text = "$verb $p%"
            Jobs.changed()
        }
    }

    /** Takes the sound out as it is: fast, and nothing is lost. False when that is too big or not possible. */
    private fun copySound(format: Format, m: Media): Boolean {
        val out = File(job.folder, "sound")
        try {
            soundFile(m, { it.setDataSource(context, uri, null) }, job.cut).save(format, out)
        } catch (e: Cancelled) {
            throw e
        } catch (e: Exception) {   // converting it may still work, or tells what is wrong
            Log.w("VidComp", "Could not copy the sound", e)
            out.delete()
            return false
        }
        if (out.length() > limit) { out.delete(); return false }
        offer(out, "original sound")
        return true
    }

    private fun sound(m: Media, format: Format) {
        if (format == Format.WAV) {   // has no quality to give up, so it is as big as it is
            val out = File(job.folder, "sound")
            soundFile(m, { it.setDataSource(context, uri, null) }, job.cut).save(format, out)
            offer(out, "WAV")
            return
        }
        val opus = format == Format.OPUS
        val lowest = if (opus) Sound.LOWEST_OPUS else Sound.LOWEST
        // Converting cannot add quality, so allow only somewhat more than the original has.
        val most = if (opus) 192.0 else 256.0
        val worth = if (job.extract && m.soundKbps > 0) (m.soundKbps * 1.5).coerceIn(96.0, most) else most
        val budget = target * 8 / 1000.0 / m.seconds * 0.97
        var kbps = min(worth, max(lowest, budget - 0.6))
        for (attempt in 1..4) {
            val hint = if (kbps < 16) ", potato quality" else ""
            val label = if (best == null) verb else "Adjusting size"
            var file = export(m, null, 0.0, if (opus) Sound.opus(kbps, m) else Sound.of(kbps, m), label, hint)
            if (opus) {   // Media3 only writes MP4. Move the finished sound into an Ogg file, which players expect for Opus
                val ogg = File(job.folder, "ogg")
                SoundFile({ it.setDataSource(file.path) }, null) { if (job.cancelled) throw Cancelled() }.save(format, ogg)
                file.delete()
                file = File(job.folder, "part${SystemClock.elapsedRealtimeNanos()}").also { ogg.renameTo(it) }
            }
            val size = offer(file, "${Math.round(kbps)} kbps ${if (opus) "Opus" else "AAC"}$hint")
            if (size <= target || kbps <= lowest) return
            kbps = max(lowest, kbps * target / size * 0.97)
        }
    }

    private fun offer(file: File, look: String): Long {
        val size = file.length()
        val old = best
        if (old == null || (if (size <= target) old.length() > target || size > old.length() else size < old.length())) {
            old?.delete()
            best = file
            detail = look
        } else file.delete()
        return size
    }

    private var hdrMode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL

    private fun export(m: Media, plan: Plan?, videoKbps: Double, sound: Sound?, label: String, hint: String): File {
        try {
            return exportOnce(m, plan, videoKbps, sound, label, hint)
        } catch (e: ExportException) {
            // Phones differ in how they can turn HDR into normal colours, so try the other way once.
            if (!m.hdr || hdrMode == Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC) throw e
            Log.w("VidComp", "Trying the other HDR conversion", e)
            hdrMode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
            try {
                return exportOnce(m, plan, videoKbps, sound, label, hint)
            } catch (e: ExportException) {
                throw Exception("this phone could not convert the HDR colours", e)
            }
        }
    }

    /** Encodes the whole file once with these settings. */
    private fun exportOnce(m: Media, plan: Plan?, videoKbps: Double, sound: Sound?, label: String, hint: String): File {
        val out = File(job.folder, "part${SystemClock.elapsedRealtimeNanos()}")
        val videoEffects = ArrayList<Effect>()
        if (plan != null) {
            if (plan.fps < m.fps - 0.5) videoEffects += FrameDropEffect.createDefaultFrameDropEffect(plan.fps.toFloat())
            if (plan.shortSide < m.shortSide) videoEffects += Presentation.createForWidthAndHeight(plan.width, plan.height, Presentation.LAYOUT_STRETCH_TO_FIT)
        }
        val audioEffects = ArrayList<AudioProcessor>()
        if (sound != null) {
            if (sound.channels < m.channels) audioEffects += ChannelMixingAudioProcessor().apply { putChannelMixingMatrix(downmix(m.channels, sound.channels)) }
            if (sound.rate != m.sampleRate) audioEffects += SonicAudioProcessor().apply { setOutputSampleRateHz(sound.rate) }
        }
        val source = MediaItem.Builder().setUri(uri)
        job.cut?.let { source.setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionUs(it.fromUs).setEndPositionUs(it.toUs).build()) }
        val item = EditedMediaItem.Builder(source.build())
            .setRemoveVideo(plan == null).setRemoveAudio(sound == null)
            .setEffects(Effects(audioEffects, videoEffects)).build()
        val sequence = when {
            plan == null -> EditedMediaItemSequence.withAudioFrom(listOf(item))
            sound == null -> EditedMediaItemSequence.withVideoFrom(listOf(item))
            else -> EditedMediaItemSequence.withAudioAndVideoFrom(listOf(item))
        }
        val composition = Composition.Builder(sequence)
            .setHdrMode(hdrMode).build()

        val encoders = DefaultEncoderFactory.Builder(context).setEnableFallback(true)
        if (plan != null) {
            encoders.setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate((videoKbps * 1000).toInt())
                .setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR).setiFrameIntervalSeconds((250 / plan.fps).toFloat()).build())
            if (plan.shortSide <= 240) encoders.setVideoEncoderSelector(softwareFirst)
        }
        if (sound != null) encoders.setRequestedAudioEncoderSettings(AudioEncoderSettings.Builder().setBitrate((sound.kbps * 1000).toInt()).build())

        val done = CountDownLatch(1)
        var failure: ExportException? = null
        lateinit var transformer: Transformer
        main.post {
            transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(if (sound?.opus == true) MimeTypes.AUDIO_OPUS else MimeTypes.AUDIO_AAC)
                .setEncoderFactory(encoders.build())
                .setMuxerFactory(InAppMp4Muxer.Factory { it.clear() }   // drops metadata: phone clips can contain location
                    .setAttemptStreamableOutputEnabled(false))          // would add 400 KB of empty space. Mp4.indexFirst does it without
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, result: ExportResult) = done.countDown()
                    override fun onError(composition: Composition, result: ExportResult, e: ExportException) {
                        failure = e
                        done.countDown()
                    }
                }).build()
            transformer.start(composition, out.path)
        }

        val started = SystemClock.elapsedRealtime()
        val holder = ProgressHolder()
        while (!done.await(300, TimeUnit.MILLISECONDS)) {
            if (job.cancelled) {
                val stopped = CountDownLatch(1)
                main.post { transformer.cancel(); stopped.countDown() }
                stopped.await()
                throw Cancelled()
            }
            main.post {
                if (done.count > 0 && transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    val p = holder.progress
                    val left = (SystemClock.elapsedRealtime() - started) / 1000.0 * (100 - p) / max(1, p)
                    job.percent = p
                    job.text = "$label $p%$hint" + if (p < 5) "" else if (left < 60) ", ${max(1, left.toInt())} sec left" else ", ${Math.round(left / 60)} min left"
                    Jobs.changed()
                }
            }
        }
        failure?.let { throw it }
        return out
    }

    private companion object {
        /** Surround sound into stereo or mono: centre and back channels at 70%, the bass channel left out. */
        fun downmix(from: Int, to: Int): ChannelMixingMatrix {
            val left = FloatArray(from)
            val right = FloatArray(from)
            for (c in 0 until from) when {
                c < 2 -> (if (c == 0) left else right)[c] = 1f
                c == 2 && (from == 3 || from >= 5) -> { left[c] = 0.7f; right[c] = 0.7f }
                c == 3 && from >= 6 -> {}
                else -> (if ((c - (if (from == 5) 3 else 4)) % 2 == 0) left else right)[c] = 0.7f
            }
            val loudest = max(left.sum(), right.sum())
            return ChannelMixingMatrix(from, to, FloatArray(from * to) { i ->
                val c = i / to
                (if (to == 1) (left[c] + right[c]) / 2 else if (i % 2 == 0) left[c] else right[c]) / loudest
            })
        }

        // Video chips often refuse very small pictures. Android's own encoder takes them.
        val softwareFirst = EncoderSelector { mime ->
            val found = EncoderUtil.getSupportedEncoders(mime)
            ImmutableList.copyOf(found.filter { it.isSoftwareOnly }.ifEmpty { found })
        }
    }
}
