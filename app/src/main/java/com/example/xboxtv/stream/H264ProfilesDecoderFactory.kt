package com.example.xboxtv.stream

import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoDecoder
import org.webrtc.VideoDecoderFactory

/**
 * libwebrtc only advertises H.264 High profile for Qualcomm/Exynos decoders, so on the Bravia's
 * MediaTek chip the offer contained Constrained Baseline only (no CABAC, no 8x8 transform: more
 * blocking at the same bitrate). The MediaTek hardware decoder handles Main/High fine, and the
 * decoder itself is chosen by MIME type only, so we just add those profiles to the offer.
 */
class H264ProfilesDecoderFactory(eglContext: EglBase.Context) : VideoDecoderFactory {
    private val delegate = DefaultVideoDecoderFactory(eglContext)

    override fun createDecoder(info: VideoCodecInfo): VideoDecoder? = delegate.createDecoder(info)

    override fun getSupportedCodecs(): Array<VideoCodecInfo> {
        val base = delegate.supportedCodecs.toList()
        if (base.none { it.name.equals("H264", true) }) return base.toTypedArray()
        val have = base.mapNotNull { it.params["profile-level-id"]?.lowercase()?.take(2) }.toSet()
        val extra = listOf("64001f", "4d001f")
            .filter { it.take(2) !in have }
            .map {
                VideoCodecInfo("H264", mapOf(
                    "level-asymmetry-allowed" to "1",
                    "packetization-mode" to "1",
                    "profile-level-id" to it,
                ))
            }
        return (base + extra).toTypedArray()
    }
}
