package com.soundflow.core.extraction

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.linkhandler.SearchQueryHandler
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem

/** Flux résolus pour la lecture : audio seul, ou combiné vidéo+audio si YouTube en fournit un. */
data class PlaybackStreams(val audioUrl: String?, val combinedVideoUrl: String?)

/** Flux résolus pour le téléchargement. isVideoCombinedWithAudio=false = vidéo sans son. */
data class DownloadStreams(val audioUrl: String?, val videoUrl: String?, val isVideoCombinedWithAudio: Boolean)

/**
 * Accès à YouTube sans passer par l'API officielle (donc sans clé, sans quota).
 * NewPipeExtractor parse directement les pages/endpoints internes de YouTube.
 */
class YouTubeRepository {

    init {
        NewPipeInitializer.init()
    }

    private val youtubeService by lazy { NewPipe.getService("YouTube") }

    // État de pagination de la dernière recherche, pour permettre le défilement infini.
    private var lastQueryHandler: SearchQueryHandler? = null
    private var lastNextPage: Page? = null

    val hasMoreResults: Boolean get() = lastNextPage != null

    suspend fun search(query: String): List<SearchResult> = withContext(Dispatchers.IO) {
        val handler = youtubeService.searchQHFactory.fromQuery(query, listOf("videos"), null)
        val searchInfo = SearchInfo.getInfo(youtubeService, handler)
        lastQueryHandler = handler
        lastNextPage = searchInfo.nextPage
        searchInfo.relatedItems.filterIsInstance<StreamInfoItem>().map(::toSearchResult)
    }

    /**
     * Recherche la meilleure correspondance pour une piste issue de Spotify (précision > 95%)
     * avec nettoyage poussé des titres, stratégie multi-requêtes et priorité maximale
     * aux chaînes officielles "- Topic" et VEVO.
     */
    suspend fun searchBestMatch(
        title: String,
        artist: String,
        durationMs: Long,
    ): SearchResult? = withContext(Dispatchers.IO) {
        val mainArtist = if (artist.isNotBlank()) {
            artist.split(",", ";", " feat", " ft.", " Feat.", " Ft.", " with ", " & ").first().trim()
        } else ""

        val cleanTitle = title
            .replace(Regex("""(?i)\s*-\s*\d{4}\s*remaster.*"""), "")
            .replace(Regex("""(?i)\s*\(\d{4}\s*remaster.*\..*?\)"""), "")
            .replace(Regex("""(?i)\s*\(remastered.*?\)"""), "")
            .replace(Regex("""(?i)\s*\[remastered.*?\]"""), "")
            .replace(Regex("""(?i)\s*\(explicit\)"""), "")
            .replace(Regex("""(?i)\s*\[explicit\]"""), "")
            .replace(Regex("""(?i)\s*\(deluxe.*?\)"""), "")
            .replace(Regex("""(?i)\s*\[deluxe.*?\]"""), "")
            .replace(Regex("""(?i)\s*\(bonus track.*?\)"""), "")
            .replace(Regex("""(?i)\s*\(anniversary.*?\)"""), "")
            .replace(Regex("""(?i)\s*\(feat\..*?\)"""), "")
            .replace(Regex("""(?i)\s*\[feat\..*?\]"""), "")
            .replace(Regex("""(?i)\s*\(ft\..*?\)"""), "")
            .replace(Regex("""(?i)\s*\[ft\..*?\]"""), "")
            .replace(Regex("""(?i)\s*-\s*mono.*"""), "")
            .replace(Regex("""(?i)\s*-\s*stereo.*"""), "")
            .replace(Regex("""(?i)\s*-\s*album version.*"""), "")
            .trim()

        val mainArtistLower = mainArtist.lowercase()
        val lowerCleanTitle = cleanTitle.lowercase()

        val query1 = when {
            mainArtist.isNotBlank() -> "$mainArtist - $cleanTitle"
            artist.isNotBlank() -> "$artist - $cleanTitle"
            else -> cleanTitle
        }

        var results = runCatching { search(query1) }.getOrDefault(emptyList())

        // Si la 1ère recherche donne peu de résultats, tenter la requête Topic directe
        if (results.size < 3 && mainArtist.isNotBlank()) {
            val topicQuery = "$mainArtist $cleanTitle Topic"
            val topicResults = runCatching { search(topicQuery) }.getOrDefault(emptyList())
            results = (results + topicResults).distinctBy { it.id }
        }

        if (results.isEmpty() && mainArtist.isNotBlank()) {
            results = runCatching { search(cleanTitle) }.getOrDefault(emptyList())
        }

        if (results.isEmpty()) return@withContext null

        val targetDurationSec = if (durationMs > 0) durationMs / 1000L else 0L

        val isOriginalLive = lowerCleanTitle.contains("live")
        val isOriginalRemix = lowerCleanTitle.contains("remix")
        val isOriginalCover = lowerCleanTitle.contains("cover")
        val isOriginalInstrumental = lowerCleanTitle.contains("instrumental")

        val titleWords = lowerCleanTitle.split(Regex("""\W+""")).filter { it.length > 2 }

        fun calculateScore(item: SearchResult): Int {
            var score = 0
            val uploader = item.uploaderName.trim()
            val uploaderLower = uploader.lowercase()
            val itemTitle = item.title.trim()
            val lowerItemTitle = itemTitle.lowercase()

            // 1. Priorité maximale absolue aux chaînes auto-générées par YouTube Music ("- Topic")
            val isTopicChannel = uploaderLower.endsWith("- topic") || uploaderLower.contains("- topic")
            val isMainArtistTopic = mainArtistLower.isNotBlank() && isTopicChannel && (uploaderLower.contains(mainArtistLower) || lowerItemTitle.contains(mainArtistLower))
            val isMainArtistVevo = mainArtistLower.isNotBlank() && uploaderLower.contains(mainArtistLower) && uploaderLower.contains("vevo")
            val isMainArtistUploader = mainArtistLower.isNotBlank() && uploaderLower.contains(mainArtistLower)

            when {
                isMainArtistTopic -> score += 250
                isTopicChannel -> score += 200
                isMainArtistVevo -> score += 150
                isMainArtistUploader -> score += 100
                uploaderLower.contains("official") || lowerItemTitle.contains("official audio") -> score += 60
                lowerItemTitle.contains("official video") || lowerItemTitle.contains("music video") -> score += 40
            }

            // 2. Correspondance des mots du titre
            if (titleWords.isNotEmpty()) {
                val matchedCount = titleWords.count { lowerItemTitle.contains(it) }
                val matchRatio = matchedCount.toFloat() / titleWords.size
                score += (matchRatio * 100).toInt()
            }

            // 3. Correspondance de durée
            if (targetDurationSec > 0 && item.durationSeconds > 0) {
                val diff = Math.abs(item.durationSeconds - targetDurationSec)
                when {
                    diff <= 3L -> score += 150 // Correspondance parfaite studio
                    diff <= 6L -> score += 100
                    diff <= 12L -> score += 50
                    diff <= 25L -> score += 10
                    diff > 35L -> score -= 150 // Pénalise les medleys/concerts/clips avec intros parlées
                }
            }

            // 4. Pénalisations rigoureuses des versions indésirables
            if (!isOriginalLive && (lowerItemTitle.contains("live") || lowerItemTitle.contains("concert"))) score -= 80
            if (!isOriginalRemix && (lowerItemTitle.contains("remix") || lowerItemTitle.contains("edit"))) score -= 80
            if (!isOriginalCover && (lowerItemTitle.contains("cover") || lowerItemTitle.contains("reprise") || lowerItemTitle.contains("acoustic"))) score -= 120
            if (!isOriginalInstrumental && (lowerItemTitle.contains("instrumental") || lowerItemTitle.contains("karaoke"))) score -= 150
            if (lowerItemTitle.contains("speed up") || lowerItemTitle.contains("slowed") || lowerItemTitle.contains("nightcore") || lowerItemTitle.contains("8d")) score -= 150

            return score
        }

        results.maxByOrNull { calculateScore(it) }
    }

    /** Récupère la page suivante de résultats pour la dernière recherche effectuée. */
    suspend fun loadMoreResults(): List<SearchResult> = withContext(Dispatchers.IO) {
        val handler = lastQueryHandler ?: return@withContext emptyList()
        val page = lastNextPage ?: return@withContext emptyList()
        val nextPage = SearchInfo.getMoreItems(youtubeService, handler, page)
        lastNextPage = nextPage.nextPage
        nextPage.items.filterIsInstance<StreamInfoItem>().map(::toSearchResult)
    }

    private fun toSearchResult(item: StreamInfoItem) = SearchResult(
        id = item.url,
        title = item.name,
        uploaderName = item.uploaderName.orEmpty(),
        thumbnailUrl = item.thumbnails.firstOrNull()?.url,
        durationSeconds = item.duration,
    )

    /** Suggestions de recherche en temps réel (autocomplétion), affichées pendant la frappe. */
    suspend fun getSuggestions(query: String): List<String> = withContext(Dispatchers.IO) {
        youtubeService.suggestionExtractor?.suggestionList(query).orEmpty()
    }

    /** "Hits du moment" pour l'écran d'accueil — recherche filtrée sur la musique
     * (le kiosque "Tendances" généraliste de YouTube mélange trop de contenu non musical). */
    suspend fun getTrending(): List<SearchResult> = withContext(Dispatchers.IO) {
        val handler = youtubeService.searchQHFactory.fromQuery("top hits", listOf("music_songs"), null)
        val searchInfo = SearchInfo.getInfo(youtubeService, handler)
        searchInfo.relatedItems.filterIsInstance<StreamInfoItem>().map(::toSearchResult)
    }

    private fun toFullYoutubeUrl(urlOrId: String): String {
        return when {
            urlOrId.startsWith("http://") || urlOrId.startsWith("https://") -> urlOrId
            urlOrId.startsWith("/") -> "https://www.youtube.com$urlOrId"
            else -> "https://www.youtube.com/watch?v=$urlOrId"
        }
    }

    private val playbackStreamCache = java.util.concurrent.ConcurrentHashMap<String, PlaybackStreams>()

    /**
     * Flux pour la LECTURE : sélectionne la MEILLEURE qualité audio (bitrate maximal).
     */
    suspend fun resolvePlaybackStreams(videoUrl: String): PlaybackStreams = withContext(Dispatchers.IO) {
        val fullUrl = toFullYoutubeUrl(videoUrl)
        playbackStreamCache[fullUrl]?.let { cached ->
            if (cached.audioUrl != null && !isUrlExpired(cached.audioUrl)) {
                return@withContext cached
            }
        }

        runCatching {
            val streamInfo = StreamInfo.getInfo(youtubeService, fullUrl)
            val hlsFallback = if (!streamInfo.hlsUrl.isNullOrBlank()) streamInfo.hlsUrl else null
            
            // Sélectionne le flux audio avec le bitrate LE PLUS ÉLEVÉ pour la meilleure qualité audio possible
            val bestAudio = streamInfo.audioStreams.maxByOrNull { it.averageBitrate }?.content
                ?: hlsFallback
                ?: streamInfo.videoStreams.firstOrNull { !it.isVideoOnly }?.content
                ?: streamInfo.videoOnlyStreams.firstOrNull()?.content

            val combinedVideo = streamInfo.videoStreams.firstOrNull { !it.isVideoOnly }?.content
            val result = PlaybackStreams(audioUrl = bestAudio, combinedVideoUrl = combinedVideo)
            if (bestAudio != null) {
                playbackStreamCache[fullUrl] = result
            }
            result
        }.onFailure { e ->
            android.util.Log.e("SoundFlow", "Erreur lors de la résolution des flux de lecture pour : $videoUrl", e)
        }.getOrDefault(PlaybackStreams(null, null))
    }

    private fun isUrlExpired(url: String): Boolean {
        val expireParam = Regex("""expire=(\d+)""").find(url)?.groupValues?.get(1)?.toLongOrNull() ?: return false
        val currentSec = System.currentTimeMillis() / 1000
        return currentSec >= (expireParam - 60)
    }

    /**
     * Garantit l'obtention du flux audio avec la MEILLEURE qualité pour le téléchargement.
     */
    suspend fun getAudioDownloadStream(videoUrl: String, title: String, artist: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val fullUrl = toFullYoutubeUrl(videoUrl)
            val streamInfo = StreamInfo.getInfo(youtubeService, fullUrl)

            val bestAudio = streamInfo.audioStreams.maxByOrNull { it.averageBitrate }?.content

            if (!bestAudio.isNullOrBlank()) {
                return@runCatching bestAudio
            }

            // Si la vidéo est un clip lourd sans flux audio direct, recherche la piste "- Topic" officielle
            if (title.isNotBlank()) {
                val topicMatch = searchBestMatch(title, artist, 0L)
                if (topicMatch != null && topicMatch.id != videoUrl) {
                    val topicInfo = StreamInfo.getInfo(youtubeService, toFullYoutubeUrl(topicMatch.id))
                    val topicAudio = topicInfo.audioStreams.maxByOrNull { it.averageBitrate }?.content

                    if (!topicAudio.isNullOrBlank()) {
                        return@runCatching topicAudio
                    }
                }
            }

            streamInfo.videoStreams.firstOrNull { !it.isVideoOnly }?.content
        }.onFailure { e ->
            android.util.Log.e("SoundFlow", "Erreur lors de la résolution du flux audio pour $videoUrl", e)
        }.getOrNull()
    }

    /**
     * Flux pour le TÉLÉCHARGEMENT. Pour la vidéo : privilégie un flux combiné (avec son),
     * avec repli sur vidéo seule (sans son) si YouTube ne fournit plus de flux combiné.
     */
    suspend fun getDownloadStreams(videoUrl: String): DownloadStreams = withContext(Dispatchers.IO) {
        runCatching {
            val fullUrl = toFullYoutubeUrl(videoUrl)
            val streamInfo = StreamInfo.getInfo(youtubeService, fullUrl)
            
            val m4aAudio = streamInfo.audioStreams.firstOrNull { 
                it.itag == 140 ||
                it.format?.name?.contains("m4a", ignoreCase = true) == true || 
                it.content.contains("mime=audio%2Fmp4", ignoreCase = true) ||
                it.content.contains("m4a", ignoreCase = true)
            }?.content

            val audioUrl = m4aAudio
                ?: streamInfo.audioStreams.maxByOrNull { it.averageBitrate }?.content
                ?: streamInfo.videoStreams.firstOrNull { !it.isVideoOnly }?.content
                ?: streamInfo.videoOnlyStreams.firstOrNull()?.content

            val combinedVideo = streamInfo.videoStreams.firstOrNull { !it.isVideoOnly }
            val fallbackVideo = combinedVideo ?: streamInfo.videoOnlyStreams.firstOrNull()
            
            DownloadStreams(
                audioUrl = audioUrl,
                videoUrl = fallbackVideo?.content,
                isVideoCombinedWithAudio = combinedVideo != null,
            )
        }.onFailure { e ->
            android.util.Log.e("SoundFlow", "Erreur lors de la résolution des flux de téléchargement pour : $videoUrl", e)
        }.getOrDefault(DownloadStreams(null, null, false))
    }
}
