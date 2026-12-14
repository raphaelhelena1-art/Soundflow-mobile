package com.soundflow.core.player

import android.content.ComponentName
import android.content.Context
import android.media.audiofx.Equalizer
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import com.soundflow.core.extraction.YouTubeRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File

enum class EqualizerPreset { FLAT, BASS_BOOST, TREBLE_BOOST, VOCAL }

/**
 * Point d'entrée unique pour l'UI : joue un morceau ou une file (playlist), met en pause,
 * gère le mode de lecture (aléatoire / répétition toutes / répétition une seule — sans mode vide)
 * et garantit la ré-obtention dynamique des flux expirés et l'enchaînement fluide.
 */
@UnstableApi
class PlayerController(private val context: Context) {

    private val youtubeRepository = YouTubeRepository()
    private var mediaController: MediaController? = null
    private var controllerDeferred = CompletableDeferred<MediaController>()

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var positionUpdateJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var playJob: Job? = null
    private var preloadJob: Job? = null
    private var equalizer: Equalizer? = null

    private val preloadedTracks = java.util.concurrent.ConcurrentHashMap<String, Track>()
    private val failedRetries = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    var localResolver: (suspend (String) -> String?)? = null

    private var queue: List<Track> = emptyList()
    private var currentIndex: Int = 0
    private var shuffleOrder: List<Int> = emptyList()

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private val _player = MutableStateFlow<Player?>(null)
    val player: StateFlow<Player?> = _player.asStateFlow()

    private val _playbackMode = MutableStateFlow(PlaybackMode.SHUFFLE)
    val playbackMode: StateFlow<PlaybackMode> = _playbackMode.asStateFlow()

    private var previousPlaybackMode: PlaybackMode = PlaybackMode.SHUFFLE
    private var lastBackClickTime = 0L

    private val broadcastReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: android.content.Intent?) {
            when (intent?.action) {
                "com.soundflow.mobile.ACTION_SKIP_PREVIOUS" -> skipToPrevious()
                "com.soundflow.mobile.ACTION_SKIP_NEXT" -> skipToNext()
                "com.soundflow.mobile.ACTION_PLAY_PAUSE" -> togglePlayPause()
                "com.soundflow.mobile.ACTION_REFRESH_TRACK" -> {
                    mediaController?.seekTo(0L)
                    _state.update { it.copy(positionMs = 0L) }
                }
            }
        }
    }

    init {
        val filter = android.content.IntentFilter().apply {
            addAction("com.soundflow.mobile.ACTION_SKIP_PREVIOUS")
            addAction("com.soundflow.mobile.ACTION_SKIP_NEXT")
            addAction("com.soundflow.mobile.ACTION_PLAY_PAUSE")
            addAction("com.soundflow.mobile.ACTION_REFRESH_TRACK")
        }
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(broadcastReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(broadcastReceiver, filter)
            }
        }
    }

    fun handleBackAction() {
        val now = System.currentTimeMillis()
        val delta = now - lastBackClickTime
        lastBackClickTime = now

        if ((delta >= 1L) && (delta <= 1200L)) {
            skipToPrevious()
        } else {
            mediaController?.seekTo(0L)
            _state.update { it.copy(positionMs = 0L) }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.update { it.copy(isPlaying = isPlaying) }
            if (isPlaying) {
                startPositionUpdates()
                setupEqualizerIfNeeded()
            } else {
                positionUpdateJob?.cancel()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val duration = mediaController?.duration ?: 0L
            _state.update {
                it.copy(
                    durationMs = duration.coerceAtLeast(0),
                    isBuffering = playbackState == Player.STATE_BUFFERING,
                )
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val controller = mediaController ?: return
            val newIndex = controller.currentMediaItemIndex
            if (newIndex !in queue.indices) return
            currentIndex = newIndex

            val track = queue.getOrNull(currentIndex) ?: return
            _state.update { it.copy(currentTrack = track) }

            // Si la piste nécessite une résolution réseau immédiate à la transition
            if (needsStreamResolution(track)) {
                scope.launch(Dispatchers.IO) {
                    val resolved = resolvePlayableTrack(track)
                    if (resolved != null && resolved.mediaUrl != track.mediaUrl) {
                        preloadedTracks[track.id] = resolved
                        queue = queue.toMutableList().apply { set(currentIndex, resolved) }
                        withContext(Dispatchers.Main) {
                            _state.update { it.copy(currentTrack = resolved) }
                            if (controller.currentMediaItemIndex == currentIndex) {
                                controller.replaceMediaItem(currentIndex, buildMediaItem(resolved))
                            }
                        }
                    }
                }
            }

            prefetchNextTrack(currentIndex + 1)
        }

        override fun onPlayerError(error: PlaybackException) {
            val currentTrack = _state.value.currentTrack
            val trackId = currentTrack?.id

            if (currentTrack != null && !failedRetries.contains(trackId)) {
                failedRetries.add(trackId)
                // Tentative automatique de ré-obtention d'URL fraîche
                scope.launch(Dispatchers.IO) {
                    val freshTrack = resolvePlayableTrack(currentTrack.copy(mediaUrl = currentTrack.id))
                    if (freshTrack != null && freshTrack.mediaUrl != currentTrack.mediaUrl) {
                        withContext(Dispatchers.Main) {
                            val controller = mediaController ?: return@withContext
                            val idx = controller.currentMediaItemIndex
                            if (idx in queue.indices) {
                                preloadedTracks[freshTrack.id] = freshTrack
                                queue = queue.toMutableList().apply { set(idx, freshTrack) }
                                _state.update { it.copy(currentTrack = freshTrack, isBuffering = true) }
                                controller.replaceMediaItem(idx, buildMediaItem(freshTrack))
                                controller.prepare()
                                controller.play()
                                return@withContext
                            }
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            handleUnplayableTrack(currentTrack, error)
                        }
                    }
                }
            } else {
                handleUnplayableTrack(currentTrack, error)
            }
        }
    }

    private fun handleUnplayableTrack(track: Track?, error: PlaybackException) {
        val message = "Lecture impossible : ${track?.title ?: error.errorCodeName}"
        _state.update { it.copy(isPlaying = false, isBuffering = false, errorMessage = message) }

        // Avance automatiquement vers la piste suivante au lieu de bloquer et de vider la file d'attente
        scope.launch(Dispatchers.Main) {
            delay(1200)
            skipToNext()
        }
    }

    fun connect() {
        if (mediaController?.isConnected == true) return
        if (controllerDeferred.isCompleted) {
            controllerDeferred = CompletableDeferred()
        }
        val sessionToken = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val controllerFuture = MediaController.Builder(context, sessionToken).buildAsync()
        controllerFuture.addListener(
            {
                runCatching {
                    val controller = controllerFuture.get()
                    controller.addListener(playerListener)
                    mediaController = controller
                    _player.update { controller }
                    controllerDeferred.complete(controller)
                }.onFailure {
                    android.util.Log.e("SoundFlow", "Erreur lors de la connexion MediaController", it)
                }
            },
            MoreExecutors.directExecutor(),
        )
    }

    private suspend fun getController(): MediaController? {
        val controller = mediaController
        if (controller != null && controller.isConnected) return controller

        connect()
        return runCatching {
            withContext(Dispatchers.IO) {
                withTimeout(3000L) {
                    controllerDeferred.await()
                }
            }
        }.getOrNull() ?: mediaController
    }

    fun skipToNext() {
        scope.launch(Dispatchers.Main) {
            val controller = getController() ?: return@launch
            if (_playbackMode.value == PlaybackMode.SHUFFLE && queue.size > 1) {
                val nextIndices = queue.indices.filterNot { it == currentIndex }
                val nextIndex = nextIndices.random()
                controller.seekTo(nextIndex, 0L)
                controller.play()
            } else if (controller.hasNextMediaItem()) {
                controller.seekToNextMediaItem()
                controller.play()
            } else if (queue.isNotEmpty()) {
                controller.seekTo(0, 0L)
                controller.play()
            }
        }
    }

    fun skipToPrevious() {
        scope.launch(Dispatchers.Main) {
            val controller = getController() ?: return@launch
            if (_playbackMode.value == PlaybackMode.SHUFFLE && queue.size > 1) {
                val prevIndices = queue.indices.filterNot { it == currentIndex }
                val prevIndex = prevIndices.random()
                controller.seekTo(prevIndex, 0L)
                controller.play()
            } else if (controller.hasPreviousMediaItem()) {
                controller.seekToPreviousMediaItem()
                controller.play()
            } else if (queue.isNotEmpty()) {
                controller.seekTo(queue.size - 1, 0L)
                controller.play()
            }
        }
    }

    fun playTrack(track: Track) {
        playQueue(listOf(track), 0)
    }

    fun playQueue(tracks: List<Track>, startIndex: Int = 0) {
        if (tracks.isEmpty()) return
        playJob?.cancel()
        preloadJob?.cancel()
        preloadedTracks.clear()
        failedRetries.clear()

        queue = tracks
        currentIndex = startIndex.coerceIn(tracks.indices)
        if (_playbackMode.value == PlaybackMode.SHUFFLE) regenerateShuffleOrder()

        _state.update {
            it.copy(
                isBuffering = true,
                errorMessage = null,
            )
        }

        playJob = scope.launch(Dispatchers.Main) {
            val controller = getController()
            if (controller == null) {
                _state.update { it.copy(isBuffering = false, errorMessage = "Service de lecture indisponible") }
                return@launch
            }

            if (controller.isPlaying) {
                controller.pause()
            }

            val targetTrack = queue[currentIndex]

            // 1. Résolution immédiate du morceau sélectionné uniquement (< 1s)
            val resolvedTarget = withContext(Dispatchers.IO) {
                preloadedTracks[targetTrack.id] ?: resolvePlayableTrack(targetTrack) ?: targetTrack
            }
            preloadedTracks[resolvedTarget.id] = resolvedTarget

            val updatedQueue = queue.toMutableList().apply { set(currentIndex, resolvedTarget) }
            queue = updatedQueue

            _state.update { it.copy(currentTrack = resolvedTarget, isBuffering = false) }

            val mediaItems = queue.map { buildMediaItem(it) }
            controller.setMediaItems(mediaItems, currentIndex, 0L)
            updateExoPlayerRepeatMode(_playbackMode.value)
            controller.prepare()
            controller.play()

            // 2. Chargement différé en tâche de fond pour la piste suivante
            prefetchNextTrack(currentIndex + 1)
        }
    }

    private fun prefetchNextTrack(nextIndex: Int) {
        val targetIndex = if (nextIndex in queue.indices) nextIndex else if (queue.isNotEmpty()) 0 else return
        val nextTrack = queue.getOrNull(targetIndex) ?: return
        if (!needsStreamResolution(nextTrack) || preloadedTracks.containsKey(nextTrack.id)) return

        preloadJob?.cancel()
        preloadJob = scope.launch(Dispatchers.IO) {
            val resolved = resolvePlayableTrack(nextTrack)
            if (resolved != null) {
                preloadedTracks[resolved.id] = resolved
                val controller = mediaController
                if (controller != null && targetIndex in queue.indices) {
                    queue = queue.toMutableList().apply { set(targetIndex, resolved) }
                    withContext(Dispatchers.Main) {
                        controller.replaceMediaItem(targetIndex, buildMediaItem(resolved))
                    }
                }
            }
        }
    }

    private fun uriToFile(uriString: String): File? {
        if (uriString.isBlank()) return null
        val uri = Uri.parse(uriString)
        val path = if (uri.scheme == "file") uri.path else uriString
        if (path.isNullOrBlank()) return null
        val decodedPath = Uri.decode(path) ?: path
        return File(decodedPath)
    }

    private fun needsStreamResolution(track: Track): Boolean {
        if (track.isDownloaded) return false
        val url = track.mediaUrl
        if (url.startsWith("file:", ignoreCase = true) || url.startsWith("content:", ignoreCase = true)) return false
        if (url.contains("googlevideo.com") && !isUrlExpired(url)) return false
        return true
    }

    private fun isUrlExpired(url: String): Boolean {
        val expireParam = Regex("""expire=(\d+)""").find(url)?.groupValues?.get(1)?.toLongOrNull() ?: return false
        val currentSec = System.currentTimeMillis() / 1000
        return currentSec >= (expireParam - 60)
    }

    private suspend fun resolvePlayableTrack(track: Track): Track? = withContext(Dispatchers.IO) {
        val isFileScheme = track.mediaUrl.startsWith("file:", ignoreCase = true)
        val isContentScheme = track.mediaUrl.startsWith("content:", ignoreCase = true)

        if (isFileScheme) {
            val file = uriToFile(track.mediaUrl)
            if (file != null && file.exists() && file.length() > 0) {
                return@withContext track
            }
        } else if (isContentScheme) {
            return@withContext track
        } else if (track.isDownloaded) {
            val file = uriToFile(track.mediaUrl)
            if (file != null && file.exists() && file.length() > 0) {
                return@withContext track
            }
        }

        // Tente la résolution via le résolveur local (si téléchargé sur le téléphone)
        val resolvedLocalUri = localResolver?.invoke(track.id) ?: localResolver?.invoke(track.mediaUrl)
        if (!resolvedLocalUri.isNullOrBlank()) {
            val file = uriToFile(resolvedLocalUri)
            if (file != null && file.exists() && file.length() > 0) {
                return@withContext track.copy(
                    mediaUrl = resolvedLocalUri,
                    isDownloaded = true,
                )
            }
        }

        if (track.mediaUrl.contains("googlevideo.com") && !isUrlExpired(track.mediaUrl)) {
            return@withContext track
        }

        val rawUrl = when {
            track.mediaUrl.isNotBlank() && track.mediaUrl != track.id -> track.mediaUrl
            track.id.isNotBlank() -> track.id
            else -> ""
        }

        val videoUrl = when {
            rawUrl.contains("youtube.com") || rawUrl.contains("youtu.be") -> rawUrl
            rawUrl.startsWith("/") -> "https://www.youtube.com$rawUrl"
            rawUrl.startsWith("http") -> rawUrl
            rawUrl.length in 10..12 && !rawUrl.contains(" ") -> "https://www.youtube.com/watch?v=$rawUrl"
            else -> null
        }

        if (videoUrl != null) {
            val resolved = runCatching {
                val streams = youtubeRepository.resolvePlaybackStreams(videoUrl)
                val playableUrl = streams.combinedVideoUrl ?: streams.audioUrl
                if (playableUrl != null) {
                    track.copy(
                        mediaUrl = playableUrl,
                        hasVideo = streams.combinedVideoUrl != null,
                    )
                } else null
            }.getOrNull()

            if (resolved != null) return@withContext resolved
        }

        runCatching {
            val bestMatch = youtubeRepository.searchBestMatch(
                title = track.title,
                artist = track.artist,
                durationMs = 0L,
            ) ?: youtubeRepository.searchBestMatch(
                title = track.title,
                artist = "",
                durationMs = 0L,
            )
            if (bestMatch != null) {
                val streams = youtubeRepository.resolvePlaybackStreams(bestMatch.id)
                val playableUrl = streams.combinedVideoUrl ?: streams.audioUrl
                if (playableUrl != null) {
                    track.copy(
                        id = bestMatch.id,
                        mediaUrl = playableUrl,
                        hasVideo = streams.combinedVideoUrl != null,
                    )
                } else null
            } else null
        }.getOrNull()
    }

    private fun buildMediaItem(track: Track): MediaItem {
        val builder = MediaItem.Builder()
            .setUri(track.mediaUrl)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    .apply { track.artworkUrl?.let { setArtworkUri(Uri.parse(it)) } }
                    .build(),
            )

        if (track.mediaUrl.contains(".m3u8", ignoreCase = true) || track.mediaUrl.contains("manifest/hls", ignoreCase = true)) {
            builder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
        }

        return builder.build()
    }

    fun togglePlayPause() {
        scope.launch(Dispatchers.Main) {
            val controller = getController() ?: return@launch
            if (controller.isPlaying) controller.pause() else controller.play()
        }
    }

    fun seekTo(positionMs: Long) {
        mediaController?.seekTo(positionMs)
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    /**
     * Bascule aléatoire : active SHUFFLE sans passer par un mode vide.
     * Si déjà en SHUFFLE, repasse au mode de répétition précédent (REPEAT_ALL par défaut).
     */
    fun toggleShuffle() {
        _playbackMode.update { current ->
            val next = if (current == PlaybackMode.SHUFFLE) {
                if (previousPlaybackMode != PlaybackMode.SHUFFLE && previousPlaybackMode != PlaybackMode.SEQUENTIAL) {
                    previousPlaybackMode
                } else {
                    PlaybackMode.REPEAT_ALL
                }
            } else {
                previousPlaybackMode = current
                PlaybackMode.SHUFFLE
            }
            updateExoPlayerRepeatMode(next)
            next
        }
    }

    /**
     * Cycle les modes : SHUFFLE -> REPEAT_ALL -> REPEAT_ONE -> SHUFFLE.
     * Il est impossible de sélectionner un mode vide.
     */
    fun cycleRepeatMode() {
        _playbackMode.update { current ->
            val next = when (current) {
                PlaybackMode.SHUFFLE -> PlaybackMode.REPEAT_ALL
                PlaybackMode.REPEAT_ALL -> PlaybackMode.REPEAT_ONE
                PlaybackMode.REPEAT_ONE -> PlaybackMode.SHUFFLE
                PlaybackMode.SEQUENTIAL -> PlaybackMode.SHUFFLE
            }
            updateExoPlayerRepeatMode(next)
            next
        }
    }

    private fun updateExoPlayerRepeatMode(mode: PlaybackMode) {
        val controller = mediaController ?: return
        when (mode) {
            PlaybackMode.REPEAT_ONE -> {
                controller.shuffleModeEnabled = false
                controller.repeatMode = Player.REPEAT_MODE_ONE
            }
            PlaybackMode.REPEAT_ALL -> {
                controller.shuffleModeEnabled = false
                controller.repeatMode = Player.REPEAT_MODE_ALL
            }
            PlaybackMode.SHUFFLE, PlaybackMode.SEQUENTIAL -> {
                controller.shuffleModeEnabled = true
                controller.repeatMode = Player.REPEAT_MODE_ALL
            }
        }
    }

    private fun regenerateShuffleOrder() {
        if (queue.isEmpty()) {
            shuffleOrder = emptyList()
            return
        }
        if (currentIndex in queue.indices) {
            val remaining = queue.indices.filterNot { it == currentIndex }.shuffled()
            shuffleOrder = listOf(currentIndex) + remaining
        } else {
            shuffleOrder = queue.indices.shuffled()
        }
    }

    fun setSleepTimer(durationMs: Long?) {
        sleepTimerJob?.cancel()
        if (durationMs == null) return
        sleepTimerJob = scope.launch {
            delay(durationMs)
            mediaController?.pause()
        }
    }

    fun applyEqualizerPreset(preset: EqualizerPreset) {
        val eq = equalizer ?: return
        runCatching {
            val levels = when (preset) {
                EqualizerPreset.FLAT -> shortArrayOf(0, 0, 0, 0, 0)
                EqualizerPreset.BASS_BOOST -> shortArrayOf(1200, 800, 0, 0, 0)
                EqualizerPreset.TREBLE_BOOST -> shortArrayOf(0, 0, 0, 800, 1200)
                EqualizerPreset.VOCAL -> shortArrayOf(-200, 200, 600, 200, -200)
            }
            val range = eq.bandLevelRange
            val bandCount = eq.numberOfBands.toInt()
            for (band in 0 until bandCount) {
                val targetLevel = levels.getOrElse(band) { 0.toShort() }
                val safeLevel = targetLevel.coerceIn(range[0], range[1])
                eq.setBandLevel(band.toShort(), safeLevel)
            }
        }
    }

    private fun setupEqualizerIfNeeded() {
        if (equalizer != null) return
        equalizer = runCatching { Equalizer(0, 0).apply { enabled = true } }.getOrNull()
    }

    private fun startPositionUpdates() {
        positionUpdateJob?.cancel()
        positionUpdateJob = scope.launch {
            while (true) {
                val controller = mediaController
                val pos = controller?.currentPosition ?: 0L
                _state.update { it.copy(positionMs = pos) }
                delay(200)
            }
        }
    }

    fun release() {
        runCatching { context.unregisterReceiver(broadcastReceiver) }
        playJob?.cancel()
        preloadJob?.cancel()
        preloadedTracks.clear()
        failedRetries.clear()
        positionUpdateJob?.cancel()
        sleepTimerJob?.cancel()
        equalizer?.release()
        mediaController?.release()
        mediaController = null
    }
}
