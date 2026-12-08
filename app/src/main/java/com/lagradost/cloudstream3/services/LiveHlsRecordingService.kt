package com.lagradost.cloudstream3.services

import com.lagradost.cloudstream3.R

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.DocumentsContract
import androidx.preference.PreferenceManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Records a non-encrypted, MPEG-TS HLS live playlist by polling its sliding window
 * and appending each newly observed segment. It intentionally does not decrypt
 * encrypted HLS, handle DRM, byte-range playlists, or fragmented-MP4 playlists.
 */
class LiveHlsRecordingService : Service() {
    companion object {
        const val ACTION_START = "com.lagradost.cloudstream3.action.START_LIVE_RECORDING"
        const val ACTION_STOP = "com.lagradost.cloudstream3.action.STOP_LIVE_RECORDING"
        const val EXTRA_URL = "live_recording_url"
        const val EXTRA_HEADERS = "live_recording_headers"
        const val EXTRA_REFERER = "live_recording_referer"
        const val EXTRA_TITLE = "live_recording_title"

        private const val CHANNEL_ID = "live_hls_recording"
        private const val NOTIFICATION_ID = 7341

        @Volatile
        var isRecording: Boolean = false
            private set
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var recordingJob: Job? = null
    private val stopRequested = AtomicBoolean(false)
    private var outputLocation: String? = null
    private var displayTitle: String = "Live stream"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRequested.set(true)
                recordingJob?.cancel()
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (recordingJob?.isActive == true) return START_NOT_STICKY
                val url = intent.getStringExtra(EXTRA_URL)?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    ?: run {
                        stopSelf(startId)
                        return START_NOT_STICKY
                    }
                val headers = intent.getStringExtra(EXTRA_HEADERS).orEmpty()
                val referer = intent.getStringExtra(EXTRA_REFERER).orEmpty()
                displayTitle = intent.getStringExtra(EXTRA_TITLE)?.take(100)?.ifBlank { null } ?: "Live stream"
                stopRequested.set(false)
                outputLocation = null
                isRecording = true
                startForeground(NOTIFICATION_ID, buildNotification("Connecting to live stream…", true))
                recordingJob = serviceScope.launch {
                    var failure: String? = null
                    try {
                        recordLive(url, headers, referer)
                    } catch (cancelled: CancellationException) {
                        // User pressed Stop; the output stream is closed by use{}.
                    } catch (error: Throwable) {
                        failure = error.message?.take(180) ?: "Recording failed"
                    } finally {
                        isRecording = false
                        val location = outputLocation
                        val message = when {
                            failure != null -> failure!!
                            location != null -> "Saved: $location"
                            else -> "Recording stopped"
                        }
                        val notification = buildNotification(message, false)
                        val manager = getSystemService(NotificationManager::class.java)
                        manager.notify(NOTIFICATION_ID, notification)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            stopForeground(STOP_FOREGROUND_DETACH)
                        } else {
                            @Suppress("DEPRECATION")
                            stopForeground(false)
                        }
                        stopSelf()
                    }
                }
            }
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }


    private fun createRecordingOutput(fileName: String): Pair<OutputStream, String> {
        val preferences = PreferenceManager.getDefaultSharedPreferences(this)
        val selectedFolder = preferences.getString(getString(R.string.live_recording_folder_key), null)

        if (!selectedFolder.isNullOrBlank()) {
            val treeUri = Uri.parse(selectedFolder)
            val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocumentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocumentId)
            val documentUri = DocumentsContract.createDocument(
                contentResolver,
                parentDocumentUri,
                "video/mp2t",
                fileName
            ) ?: error("Cannot create recording in the selected folder")
            val stream = contentResolver.openOutputStream(documentUri, "w")
                ?: error("Cannot open recording file in the selected folder")
            return stream to fileName
        }

        val folder = File(
            getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir,
            "CloudStream Recordings"
        )
        if (!folder.exists() && !folder.mkdirs()) error("Cannot create recordings folder")
        val file = File(folder, fileName)
        return FileOutputStream(file, true) to file.absolutePath
    }

    private suspend fun recordLive(startUrl: String, headersJson: String, referer: String) {
        val headers = parseHeaders(headersJson).toMutableMap()
        if (referer.isNotBlank() && headers.keys.none { it.equals("referer", true) }) {
            headers["Referer"] = referer
        }
        if (headers.keys.none { it.equals("user-agent", true) }) {
            headers["User-Agent"] = "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
        }

        val safeTitle = displayTitle.replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().take(70).ifBlank { "Live stream" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "${safeTitle}_${stamp}.ts"
        val (recordingStream, savedLocation) = createRecordingOutput(fileName)
        outputLocation = savedLocation

        val seenSegments = HashSet<String>()
        var playlistUrl = resolveMediaPlaylist(startUrl, headers)
        var downloadedSegments = 0

        recordingStream.buffered().use { output ->
            while (serviceScope.isActive && !stopRequested.get()) {
                val body = fetchText(playlistUrl, headers)
                validatePlaylist(body)
                val targetDuration = Regex("(?m)^#EXT-X-TARGETDURATION:(\\d+)")
                    .find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 6L
                val mediaSequence = Regex("(?m)^#EXT-X-MEDIA-SEQUENCE:(\\d+)")
                    .find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val segmentUrls = body.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .toList()

                for ((index, segment) in segmentUrls.withIndex()) {
                    if (stopRequested.get() || !serviceScope.isActive) break
                    val absolute = resolveUrl(playlistUrl, segment)
                    val identity = "${mediaSequence + index}|${absolute}"
                    if (identity in seenSegments) continue
                    downloadSegment(absolute, headers, output)
                    output.flush()
                    seenSegments.add(identity)
                    downloadedSegments++
                    if (downloadedSegments % 5 == 0) {
                        updateNotification("Recorded ${downloadedSegments} segments")
                    }
                }

                if (body.contains("#EXT-X-ENDLIST")) break
                delay((targetDuration * 500L).coerceIn(1500L, 8000L))
            }
        }
    }

    private fun validatePlaylist(body: String) {
        if (!body.trimStart().startsWith("#EXTM3U")) error("The server did not return an HLS playlist")
        val encryption = body.lineSequence().firstOrNull {
            it.startsWith("#EXT-X-KEY:") || it.startsWith("#EXT-X-SESSION-KEY:")
        }
        if (encryption != null && !encryption.contains("METHOD=NONE")) {
            error("Encrypted HLS/DRM streams are not supported by the recorder")
        }
        if (body.contains("#EXT-X-MAP:")) error("Fragmented MP4 HLS is not supported yet")
        if (body.contains("#EXT-X-BYTERANGE:")) error("Byte-range HLS is not supported yet")
    }

    private fun resolveMediaPlaylist(startUrl: String, headers: Map<String, String>): String {
        var current = startUrl
        repeat(4) {
            val body = fetchText(current, headers)
            if (!body.trimStart().startsWith("#EXTM3U")) error("Invalid HLS playlist")
            val variants = ArrayList<Pair<Long, String>>()
            var bandwidth: Long? = null
            val lines = body.lines()
            for (line in lines) {
                val value = line.trim()
                if (value.startsWith("#EXT-X-STREAM-INF:")) {
                    bandwidth = Regex("BANDWIDTH=(\\d+)")
                        .find(value)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                } else if (value.isNotEmpty() && !value.startsWith("#") && bandwidth != null) {
                    variants += (bandwidth ?: 0L) to resolveUrl(current, value)
                    bandwidth = null
                }
            }
            if (variants.isEmpty()) {
                validatePlaylist(body)
                return current
            }
            current = variants.maxByOrNull { it.first }!!.second
        }
        error("HLS master playlist nesting is too deep")
    }

    private fun parseHeaders(json: String): Map<String, String> {
        if (json.isBlank()) return emptyMap()
        return try {
            val obj = org.json.JSONObject(json)
            obj.keys().asSequence().associateWith { obj.optString(it) }
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    private fun fetchText(url: String, headers: Map<String, String>): String {
        val connection = openConnection(url, headers)
        return try {
            if (connection.responseCode !in 200..299) error("Playlist HTTP ${connection.responseCode}")
            BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadSegment(url: String, headers: Map<String, String>, output: java.io.OutputStream) {
        val connection = openConnection(url, headers)
        try {
            if (connection.responseCode !in 200..299) error("Segment HTTP ${connection.responseCode}")
            BufferedInputStream(connection.inputStream).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (stopRequested.get() || !serviceScope.isActive) break
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: String, headers: Map<String, String>): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("Accept", "*/*")
        headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        connection.connect()
        return connection
    }

    private fun resolveUrl(base: String, relative: String): String =
        URI(base).resolve(relative).toString()

    private fun buildNotification(message: String, ongoing: Boolean): Notification {
        val stopIntent = Intent(this, LiveHlsRecordingService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 7342, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(if (ongoing) "Recording live: $displayTitle" else "Live recording")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (ongoing) builder.addAction(android.R.drawable.ic_media_pause, "Stop", stopPending)
        return builder.build()
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(message, true))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Live recording",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Progress and controls for live HLS recordings" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        stopRequested.set(true)
        recordingJob?.cancel()
        serviceScope.cancel()
        isRecording = false
        super.onDestroy()
    }
}
