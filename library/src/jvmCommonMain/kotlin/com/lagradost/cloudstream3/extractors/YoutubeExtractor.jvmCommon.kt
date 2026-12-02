package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newAudioFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType

actual open class YoutubeExtractor actual constructor() : ExtractorApi() {

    actual override val mainUrl = "https://www.youtube.com"
    actual override val name = "YouTube"
    actual override val requiresReferer = false

    actual override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val videoId = extractYouTubeId(url)
        val watchUrl = "$mainUrl/watch?v=$videoId"

        val info = StreamInfo.getInfo(watchUrl)
        val isLive = info.streamType == StreamType.LIVE_STREAM
            || info.streamType == StreamType.AUDIO_LIVE_STREAM
            || info.streamType == StreamType.POST_LIVE_STREAM
            || info.streamType == StreamType.POST_LIVE_AUDIO_STREAM

        if (isLive && info.hlsUrl != null) {
            callback(
                newExtractorLink(
                    source = name,
                    name = "YouTube Live",
                    url = info.hlsUrl
                ) {
                    type = ExtractorLinkType.M3U8
                }
            )
        } else {
            processVideo(info, subtitleCallback, callback)
        }
    }

    private suspend fun processVideo(
        info: StreamInfo,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // Keep muxed streams as a fallback, and expose adaptive video-only streams
        // with a companion audio URL for the download manager to mux into one MP4.
        val videoStreams = info.videoStreams.orEmpty()
            .filter { it.content.isNotBlank() && it.height > 0 && it.isUrl }
            .distinctBy { it.content }
            .sortedByDescending { it.height }

        // Android's MP4 muxer needs MP4-compatible AVC + AAC tracks. Prefer those
        // formats for the first adaptive-download implementation.
        val audioStream = info.audioStreams.orEmpty()
            .filter {
                it.content.isNotBlank() && it.isUrl &&
                    (it.codec?.startsWith("mp4a", true) == true ||
                        it.codec?.contains("aac", true) == true ||
                        it.format?.name?.contains("M4A", true) == true)
            }
            .maxByOrNull { it.averageBitrate }

        val adaptiveVideoStreams = if (audioStream != null) {
            info.videoOnlyStreams.orEmpty()
                .filter {
                    it.content.isNotBlank() && it.height > 0 && it.isUrl &&
                        (normalizeCodec(it.codec) == "H264" ||
                            it.codec?.contains("avc", true) == true ||
                            it.format?.name?.contains("MP4", true) == true ||
                            it.format?.name == "MPEG_4")
                }
                .distinctBy { it.content }
                .sortedByDescending { it.height }
        } else {
            emptyList()
        }

        if (videoStreams.isEmpty() && adaptiveVideoStreams.isEmpty()) return false

        videoStreams.forEach { video ->
            val codec = normalizeCodec(video.codec)
            callback(
                newExtractorLink(
                    source = name,
                    name = "YouTube ${video.height}p ${codec}".trim(),
                    url = video.content
                ) {
                    quality = video.height
                }
            )
        }

        adaptiveVideoStreams.forEach { video ->
            val codec = normalizeCodec(video.codec)
            callback(
                newExtractorLink(
                    source = name,
                    name = "YouTube ${video.height}p ${codec} (adaptive + audio)".trim(),
                    url = video.content
                ) {
                    quality = video.height
                    audioTracks = listOf(newAudioFile(audioStream!!.content))
                }
            )
        }

        info.subtitles.forEach { subtitle ->
            subtitleCallback(
                newSubtitleFile(
                    lang = subtitle.displayLanguageName
                        ?: subtitle.languageTag
                        ?: "Unknown",
                    url = subtitle.content
                )
            )
        }

        return true
    }

    private fun extractYouTubeId(url: String): String {
        val regex = Regex(
            "(?:youtu\\.be/|youtube(?:-nocookie)?\\.com/(?:.*v=|v/|u/\\w/|embed/|shorts/|live/))([\\w-]{11})"
        )

        return regex.find(url)?.groupValues?.get(1)
            ?: throw IllegalArgumentException("Invalid YouTube URL: $url")
    }

    private fun normalizeCodec(codec: String?): String {
        if (codec.isNullOrBlank()) return ""
        val c = codec.lowercase()
        return when {
            c.startsWith("av01") -> "AV1"
            c.startsWith("vp9") -> "VP9"
            c.startsWith("avc1") || c.startsWith("h264") -> "H264"
            c.startsWith("hev1") || c.startsWith("hvc1") || c.startsWith("hevc") -> "H265"
            else -> codec.substringBefore('.').uppercase()
        }
    }
}
