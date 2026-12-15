package com.soundflow.mobile

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.soundflow.core.download.AudioExtractor
import com.soundflow.core.extraction.NewPipeInitializer
import com.soundflow.core.extraction.YouTubeRepository
import com.soundflow.mobile.data.LocalStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request as OkHttpRequest
import java.io.File
import java.util.concurrent.TimeUnit

@OptIn(UnstableApi::class)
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

        val subDir = if (downloadVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_MUSIC
        val baseDir = applicationContext.getExternalFilesDir(subDir) ?: applicationContext.filesDir
        val soundFlowDir = File(baseDir, "SoundFlow").apply { mkdirs() }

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

                        Log.d("SoundFlow", "Début du téléchargement direct OkHttp pour : $title ($videoUrl) - Essai $attempt")
                        downloadedFile = downloadWithOkHttpStream(videoUrl, downloadVideo, soundFlowDir, safeName, title, artist)
                    }

                    val artworkUrl = inputData.getString("ARTWORK_URL")
                    val thumbnailLocalUri = downloadThumbnail(artworkUrl, soundFlowDir, safeName)

                    // Petite pause d'étalement avant de libérer le permis
                    delay(kotlin.random.Random.nextLong(300L, 600L))

                    if (downloadedFile != null && downloadedFile.exists() && downloadedFile.length() > 0) {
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

    private suspend fun downloadWithOkHttpStream(
        videoUrl: String,
        downloadVideo: Boolean,
        soundFlowDir: File,
        safeName: String,
        title: String,
        artist: String,
    ): File? = withContext(Dispatchers.IO) {
        runCatching {
            val repository = YouTubeRepository()
            val streamUrl = if (downloadVideo) {
                val streams = repository.getDownloadStreams(videoUrl)
                streams.videoUrl ?: streams.audioUrl
            } else {
                repository.getAudioDownloadStream(videoUrl, title, artist)
            } ?: return@runCatching null

            val isAudioOnlyStream = !downloadVideo

            val ext = when {
                downloadVideo -> "mp4"
                isAudioOnlyStream && (streamUrl.contains("m4a", ignoreCase = true) || streamUrl.contains("mp4", ignoreCase = true)) -> "m4a"
                isAudioOnlyStream && streamUrl.contains("webm", ignoreCase = true) -> "webm"
                isAudioOnlyStream -> "m4a"
                else -> "mp4"
            }

            val targetFile = File(soundFlowDir, "$safeName.$ext")

            val client = NewPipeInitializer.sharedOkHttpClient

            val request = OkHttpRequest.Builder()
                .url(streamUrl)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Mobile Safari/537.36")
                .header("Range", "bytes=0-")
                .build()

            val downloadedRawFile = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@runCatching null
                val body = response.body ?: return@runCatching null
                body.byteStream().use { input ->
                    targetFile.outputStream().use { output ->
                        val buffer = ByteArray(128 * 1024)
                        var bytesRead: Int
                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            output.write(buffer, 0, bytesRead)
                        }
                        output.flush()
                    }
                }
                if (targetFile.exists() && targetFile.length() > 0) targetFile else null
            } ?: return@runCatching null

            // Si l'utilisateur voulait un audio et qu'on a dû télécharger une vidéo combinée
            if (!downloadVideo && !isAudioOnlyStream && downloadedRawFile.name.endsWith(".mp4")) {
                val extractedAudioFile = File(soundFlowDir, "$safeName.m4a")
                val success = AudioExtractor(applicationContext).extractAudio(
                    sourceUri = Uri.fromFile(downloadedRawFile).toString(),
                    outputFilePath = extractedAudioFile.absolutePath,
                )
                if (success && extractedAudioFile.exists() && extractedAudioFile.length() > 0) {
                    downloadedRawFile.delete()
                    return@runCatching extractedAudioFile
                }
            }

            downloadedRawFile
        }.getOrNull()
    }
}
