package com.mobicareapp.ui.quickplay

import android.media.MediaCodecList
import android.media.MediaFormat
import com.mobicareapp.extract.MediaOption

/**
 * Picks the best-quality DASH video-only option this device's hardware decoder can actually
 * initialize, instead of always taking the highest resolution NewPipeExtractor reports.
 *
 * Found from a real failure: ERROR_CODE_DECODER_INIT_FAILED, "c2.mtk.vp9.decoder", Format(...,
 * video/x-vnd.on2.vp9, ..., [3840, 2160, ...]) — this phone's MediaTek VP9 hardware decoder
 * flatly refuses 4K. The video had no progressive (pre-muxed, almost always AVC, capped well
 * below 4K) stream at all, so Watch fell through to the single highest-resolution video-only
 * option there was, a 4K VP9/WebM stream, with no check that this device could decode it.
 *
 * NewPipeExtractor's own MediaOption.mimeType is a CONTAINER mime ("video/webm"/"video/mp4"), not
 * the elementary codec MediaCodecList needs — YouTube's convention (not something the extractor
 * exposes directly) is close enough to rely on: its mp4 video-only streams are AVC, its webm ones
 * VP9 or AV1. Querying against VP9 is a safe proxy for both, since a decoder that cannot do a
 * resolution in VP9 essentially never does it in the rarer AV1 either.
 *
 * [options] must already be sorted highest resolution first (as YoutubeStreamFetcher provides).
 */
object DecoderCapability {

    fun pickSupported(options: List<MediaOption>): MediaOption {
        return options.firstOrNull { isSupported(it) } ?: options.last()
    }

    private fun isSupported(option: MediaOption): Boolean {
        val height = option.label.takeWhile { it.isDigit() }.toIntOrNull() ?: return true
        // NewPipeExtractor's resolution label never carries width, and every video this was built
        // to guard is ordinary widescreen content — a 16:9 guess here only ever costs a slightly
        // too-cautious width, never one that reads as supported when the real one isn't.
        val width = (height * 16 / 9 / 2) * 2
        val elementaryMime = if (option.mimeType.contains("webm", ignoreCase = true)) {
            "video/x-vnd.on2.vp9"
        } else {
            "video/avc"
        }
        return try {
            val format = MediaFormat.createVideoFormat(elementaryMime, width, height)
            MediaCodecList(MediaCodecList.REGISTRY_MODE_ALL_CODECS).findDecoderForFormat(format) != null
        } catch (e: Exception) {
            // Couldn't ask the platform at all (an unrecognized format, or a lookup failure) —
            // treat it the same as "not supported" so the caller moves on to a lower candidate
            // instead of risking the exact crash this exists to avoid.
            false
        }
    }
}
