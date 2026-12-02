package com.lagradost.cloudstream3.utils.downloader

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * Downloads a DASH stream (separate video and audio URLs) and muxes them into one mp4.
 * Used when a plugin supplies a video-only URL plus an audio-only URL.
 */
object DashDownloader {

    /** Ranged download of a single URL to a file. Reports progress 0..100 through [onProgress]. */
    fun downloadRanged(
        client: okhttp3.OkHttpClient,
        url: String,
        dest: File,
        userAgent: String,
        headers: Map<String, String> = emptyMap(),
        shouldStop: () -> Boolean = { false },
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Boolean {
        val chunk = 8L * 1024 * 1024
        dest.parentFile?.mkdirs()
        if (dest.exists()) dest.delete()

        fun request(range: String? = null) = okhttp3.Request.Builder().url(url)
            .header("User-Agent", userAgent)
            .apply { headers.forEach { (key, value) -> header(key, value) } }
            .apply { if (range != null) header("Range", range) }
            .build()

        // Probe whether the server really supports byte ranges. A 200 response to a
        // Range request means it ignored the header; never append that full body as a chunk.
        val total = client.newCall(request("bytes=0-0")).execute().use { response ->
            if (response.code == 206) {
                val contentRange = response.header("Content-Range") ?: return false
                val parts = Regex("^bytes 0-0/(\\d+)$").matchEntire(contentRange)
                    ?: return false
                parts.groupValues[1].toLongOrNull()?.takeIf { it > 0L } ?: return false
            } else if (response.isSuccessful) {
                // Range unsupported: perform one ordinary full download.
                val body = response.body ?: return false
                FileOutputStream(dest).use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var copied = 0L
                        while (true) {
                            if (shouldStop()) return false
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            copied += count
                            val length = response.header("Content-Length")?.toLongOrNull() ?: -1L
                            if (length > 0L) onProgress(copied, length)
                        }
                    }
                }
                return dest.length() > 0L
            } else {
                return false
            }
        }

        FileOutputStream(dest).use { output ->
            var position = 0L
            while (position < total) {
                if (shouldStop()) return false
                val end = minOf(position + chunk - 1, total - 1)
                client.newCall(request("bytes=$position-$end")).execute().use { response ->
                    if (response.code != 206) return false
                    val expectedRange = "bytes $position-$end/$total"
                    if (response.header("Content-Range") != expectedRange) return false
                    val body = response.body ?: return false
                    var received = 0L
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            received += count
                        }
                    }
                    if (received != end - position + 1) return false
                    position += received
                    onProgress(position, total)
                }
            }
        }
        return dest.length() == total
    }

    private fun trackOf(e: MediaExtractor, prefix: String): Int {
        for (i in 0 until e.trackCount) {
            val m = e.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (m.startsWith(prefix)) return i
        }
        return -1
    }

    /**
     * Writes audio and video samples in presentation-time order. Writing all video samples
     * followed by all audio samples can produce broken playback timing in the resulting MP4.
     */
    private fun muxInterleaved(
        video: MediaExtractor,
        audio: MediaExtractor,
        muxer: MediaMuxer,
        videoTrack: Int,
        audioTrack: Int,
    ) {
        val videoBuffer = ByteBuffer.allocate(4 * 1024 * 1024)
        val audioBuffer = ByteBuffer.allocate(4 * 1024 * 1024)
        val info = MediaCodec.BufferInfo()

        while (true) {
            videoBuffer.clear()
            audioBuffer.clear()
            val videoSize = video.readSampleData(videoBuffer, 0)
            val audioSize = audio.readSampleData(audioBuffer, 0)
            if (videoSize < 0 && audioSize < 0) break

            val writeVideo = audioSize < 0 ||
                (videoSize >= 0 && video.sampleTime <= audio.sampleTime)
            val extractor = if (writeVideo) video else audio
            val buffer = if (writeVideo) videoBuffer else audioBuffer
            val size = if (writeVideo) videoSize else audioSize

            info.set(
                0,
                size,
                extractor.sampleTime,
                if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0)
                    MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            )
            muxer.writeSampleData(if (writeVideo) videoTrack else audioTrack, buffer, info)
            extractor.advance()
        }
    }

    /** Muxes a video file and an audio file into one mp4. */
    fun mux(video: File, audio: File, out: File): Boolean {
        val ve = MediaExtractor()
        val ae = MediaExtractor()
        var mx: MediaMuxer? = null
        try {
            ve.setDataSource(video.absolutePath)
            ae.setDataSource(audio.absolutePath)
            val vi = trackOf(ve, "video/")
            val ai = trackOf(ae, "audio/")
            if (vi < 0 || ai < 0) return false
            ve.selectTrack(vi)
            ae.selectTrack(ai)
            if (out.exists()) out.delete()
            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mx = m
            val vt = m.addTrack(ve.getTrackFormat(vi))
            val at = m.addTrack(ae.getTrackFormat(ai))
            m.start()
            muxInterleaved(ve, ae, m, vt, at)
            m.stop()
            return out.exists() && out.length() > 0L
        } catch (e: Exception) {
            return false
        } finally {
            try { mx?.release() } catch (e: Exception) { }
            try { ve.release() } catch (e: Exception) { }
            try { ae.release() } catch (e: Exception) { }
        }
    }

    /** Copies a finished file into Movies/<folder> via MediaStore (Android 10+). Returns the saved location. */
    fun publish(ctx: Context, file: File, name: String, folder: String): String {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues()
                cv.put(MediaStore.Video.Media.DISPLAY_NAME, name)
                cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                cv.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/$folder")
                cv.put(MediaStore.Video.Media.IS_PENDING, 1)
                val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) {
                    ctx.contentResolver.openOutputStream(uri)?.use { o ->
                        file.inputStream().use { it.copyTo(o) }
                    }
                    cv.clear()
                    cv.put(MediaStore.Video.Media.IS_PENDING, 0)
                    ctx.contentResolver.update(uri, cv, null, null)
                    return "Movies/$folder/$name"
                }
            }
        } catch (e: Exception) {
        }
        val d = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, folder)
        d.mkdirs()
        val t = File(d, name)
        file.copyTo(t, true)
        return t.absolutePath
    }
}