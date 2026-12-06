package com.soundflow.mobile

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.soundflow.core.extraction.YouTubeRepository
import com.soundflow.mobile.data.LocalStore
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request as OkHttpRequest
import java.io.File
import java.util.concurrent.TimeUnit

class YoutubeDownloadWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        // Sémaphore autorisant jusqu'à 3 téléchargements médias simultanés
        // sans risquer de blocage HTTP 429 de YouTube.
        private val downloadSemaphore = Semaphore(3)
    }

    override suspend fun doWork(): Result {
        val trackId = inputData.getString("TRACK_ID") ?: return Result.failure()
        val title = inputData.getString("TITLE") ?: "Unknown"
        val artist = inputData.getString("ARTIST") ?: ""
        val downloadVideo = inputData.getBoolean("DOWNLOAD_VIDEO", false)

        val safeName = title.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(80)
        val extension = if (downloadVideo) "mp4" else "m4a"

        val subDir = if (downloadVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_MUSIC
        val soundFlowDir = File(applicationContext.getExternalFilesDir(subDir), "SoundFlow").apply { mkdirs() }
        val outputFile = File(soundFlowDir, "$safeName.$extension")

        val store = LocalStore(applicationContext)

        return withContext(Dispatchers.IO) {
            runCatching {
                downloadSemaphore.withPermit {
                    // Étalement de 200 à 400ms au démarrage pour éviter les rafales simultanées
                    delay(kotlin.random.Random.nextLong(200L, 400L))
                    store.markDownloadStarted(trackId)

                    val videoUrl = when {
                        trackId.startsWith("http://") || trackId.startsWith("https://") -> trackId
                        trackId.startsWith("/") -> "https://www.youtube.com$trackId"
                        trackId.length == 11 && trackId.matches(Regex("""[a-zA-Z0-9_-]{11}""")) -> "https://www.youtube.com/watch?v=$trackId"
                        else -> {
                            val bestMatch = runCatching { YouTubeRepository().searchBestMatch(title, artist, 0L) }.getOrNull()
                                ?: runCatching { YouTubeRepository().searchBestMatch(title, "", 0L) }.getOrNull()
                            val matchId = bestMatch?.id
                            when {
                                matchId.isNullOrBlank() -> null
                                matchId.startsWith("http://") || matchId.startsWith("https://") -> matchId
                                matchId.startsWith("/") -> "https://www.youtube.com$matchId"
                                else -> "https://www.youtube.com/watch?v=$matchId"
                            }
                        }
                    }

                    if (videoUrl.isNullOrBlank()) {
                        Log.e("SoundFlow", "Impossible de résoudre une URL YouTube valide pour : $title")
                        store.markDownloadFailed(trackId, "URL YouTube introuvable")
                        return@withPermit Result.failure()
                    }

                    var downloadedFile: File? = null
                    var attempt = 0

                    while (attempt < 3 && downloadedFile == null) {
                        attempt++
                        if (attempt > 1) {
                            delay(kotlin.random.Random.nextLong(1500L, 3000L) * attempt)
                        }

                        // 1. Essai ultra-rapide par OkHttp Direct Stream (1-2s par morceau)
                        Log.d("SoundFlow", "Début du téléchargement direct OkHttp pour : $title ($videoUrl) - Essai $attempt")
                        downloadedFile = downloadWithOkHttpFallback(videoUrl, downloadVideo, soundFlowDir, safeName)

                        // 2. Repli vers yt-dlp uniquement si l'extraction directe échoue
                        if (downloadedFile == null) {
                            Log.w("SoundFlow", "OkHttp direct n'a pas réussi, repli vers yt-dlp pour : $title - Essai $attempt")
                            runCatching {
                                val request = YoutubeDLRequest(videoUrl)
                                request.addOption("--user-agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36")
                                request.addOption("--no-mtime")
                                request.addOption("--no-playlist")
                                request.addOption("--no-check-certificates")

                                if (downloadVideo) {
                                    request.addOption("-f", "b[ext=mp4]/best[ext=mp4]/b/best")
                                } else {
                                    request.addOption("-f", "ba[ext=m4a]/ba[ext=aac]/ba/best")
                                }
                                request.addOption("-o", outputFile.absolutePath)

                                YoutubeDL.getInstance().execute(request) { progress, etaInSeconds, _ ->
                                    Log.d("SoundFlow", "Progression yt-dlp $title : $progress% (ETA: ${etaInSeconds}s)")
                                }
                            }
                            downloadedFile = findDownloadedFile(soundFlowDir, safeName, extension)
                        }
                    }

                    val artworkUrl = inputData.getString("ARTWORK_URL")
                    val thumbnailLocalUri = downloadThumbnail(artworkUrl, soundFlowDir, safeName)

                    // Petite pause d'étalement avant de libérer le permis
                    delay(kotlin.random.Random.nextLong(300L, 600L))

                    if (downloadedFile != null) {
                        Log.d("SoundFlow", "Téléchargement réussi pour : $title -> ${downloadedFile.absolutePath}")
                        val fileUri = Uri.fromFile(downloadedFile).toString()
                        store.markDownloadCompleted(trackId, fileUri, thumbnailLocalUri)
                        Result.success()
                    } else {
                        Log.e("SoundFlow", "Téléchargement en échec définitif pour : $title")
                        store.markDownloadFailed(trackId, "Échec du téléchargement")
                        Result.failure()
                    }
                }
            }.getOrElse { error ->
                Log.e("SoundFlow", "Erreur critique pendant le téléchargement de : $title", error)
                store.markDownloadFailed(trackId, error.message ?: "Erreur inconnue")
                Result.failure()
            }
        }
    }

    private fun downloadThumbnail(artworkUrl: String?, soundFlowDir: File, safeName: String): String? {
        if (artworkUrl.isNullOrBlank()) return null
        return runCatching {
            val thumbFile = File(soundFlowDir, "$safeName.jpg")
            if (thumbFile.exists() && thumbFile.length() > 0) {
                return@runCatching Uri.fromFile(thumbFile).toString()
            }
            val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
            val request = OkHttpRequest.Builder().url(artworkUrl).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@runCatching null
                val body = response.body ?: return@runCatching null
                body.byteStream().use { input ->
                    thumbFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
            if (thumbFile.exists() && thumbFile.length() > 0) {
                Uri.fromFile(thumbFile).toString()
            } else {
                null
            }
        }.getOrNull()
    }

    private fun findDownloadedFile(directory: File, safeName: String, extension: String): File? {
        val exact = File(directory, "$safeName.$extension")
        if (exact.exists() && exact.length() > 0) return exact

        return directory.listFiles()?.firstOrNull { file ->
            file.isFile &&
                file.length() > 0 &&
                !file.name.endsWith(".part") &&
                !file.name.endsWith(".jpg") &&
                (file.name.startsWith(safeName) || file.name.contains(safeName))
        }
    }

    private suspend fun downloadWithOkHttpFallback(
        videoUrl: String,
        downloadVideo: Boolean,
        soundFlowDir: File,
        safeName: String,
    ): File? = withContext(Dispatchers.IO) {
        runCatching {
            val repository = YouTubeRepository()
            val streams = repository.getDownloadStreams(videoUrl)
            val streamUrl = if (downloadVideo) {
                streams.videoUrl ?: streams.audioUrl
            } else {
                streams.audioUrl ?: streams.videoUrl
            } ?: return@runCatching null

            val ext = when {
                downloadVideo -> "mp4"
                streamUrl.contains("webm", ignoreCase = true) -> "webm"
                streamUrl.contains("mp4", ignoreCase = true) || streamUrl.contains("m4a", ignoreCase = true) -> "m4a"
                else -> "webm"
            }

            val targetFile = File(soundFlowDir, "$safeName.$ext")

            val client = OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()

            val request = OkHttpRequest.Builder()
                .url(streamUrl)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@runCatching null
                val body = response.body ?: return@runCatching null
                body.byteStream().use { input ->
                    targetFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
            if (targetFile.exists() && targetFile.length() > 0) targetFile else null
        }.getOrNull()
    }
}
