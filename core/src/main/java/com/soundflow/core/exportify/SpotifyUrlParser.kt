package com.soundflow.core.exportify

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

object SpotifyUrlParser {

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Tente de récupérer les pistes (titre, artiste, durée_ms) depuis l'URL d'une playlist Spotify.
     */
    suspend fun parseSpotifyUrl(url: String): ParsedExportifyPlaylist? = withContext(Dispatchers.IO) {
        val playlistId = extractPlaylistId(url) ?: return@withContext null

        // 1. Scraping de la page Embed ou Web Player principal
        val embedUrl = "https://open.spotify.com/embed/playlist/$playlistId"
        val request = Request.Builder()
            .url(embedUrl)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36")
            .build()

        val html = runCatching {
            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) response.body?.string() else null
            }
        }.getOrNull() ?: return@withContext null

        parseEmbedHtml(html, playlistId)
    }

    fun extractPlaylistId(url: String): String? {
        val pattern = Pattern.compile("playlist[/:]([a-zA-Z0-9]+)")
        val matcher = pattern.matcher(url)
        return if (matcher.find()) matcher.group(1) else null
    }

    private fun parseEmbedHtml(html: String, playlistId: String): ParsedExportifyPlaylist? {
        val scriptPatterns = listOf(
            Pattern.compile("<script id=\"(?:__NEXT_DATA__|resource|initial-state|session)\"[^>]*>(.*?)</script>", Pattern.DOTALL),
            Pattern.compile("<script type=\"application/json\"[^>]*>(.*?)</script>", Pattern.DOTALL),
            Pattern.compile("window\\.__NEXT_DATA__\\s*=\\s*(\\{.*?\\});", Pattern.DOTALL),
        )

        var jsonString: String? = null
        for (pattern in scriptPatterns) {
            val matcher = pattern.matcher(html)
            while (matcher.find()) {
                val candidate = matcher.group(1)?.trim()
                if (!candidate.isNullOrBlank() && (candidate.contains("tracks") || candidate.contains("entity") || candidate.contains("resource"))) {
                    jsonString = candidate
                    break
                }
            }
            if (jsonString != null) break
        }

        if (jsonString == null) return null

        return runCatching {
            val root = JSONObject(jsonString)
            var resource = root.optJSONObject("props")?.optJSONObject("pageProps")?.optJSONObject("state")?.optJSONObject("data")?.optJSONObject("entity")
            if (resource == null) {
                resource = root.optJSONObject("resource")
            }

            val name = resource?.optString("name") ?: "Playlist Spotify"
            val tracksList = mutableListOf<ExportifyTrack>()

            val tracksObj = resource?.optJSONObject("tracks")
            val totalTracks = tracksObj?.optInt("total", 0) ?: 0
            val tracksArray = tracksObj?.optJSONArray("items")
                ?: resource?.optJSONArray("trackList")

            if (tracksArray != null) {
                for (i in 0 until tracksArray.length()) {
                    val item = tracksArray.optJSONObject(i) ?: continue
                    val trackObj = item.optJSONObject("track") ?: item

                    val title = trackObj.optString("name", trackObj.optString("title"))
                    val durationMs = trackObj.optLong("duration_ms", trackObj.optLong("duration", 0L))

                    var artistName = ""
                    val artistsArray = trackObj.optJSONArray("artists")
                    if (artistsArray != null && artistsArray.length() > 0) {
                        val names = mutableListOf<String>()
                        for (a in 0 until artistsArray.length()) {
                            val aObj = artistsArray.optJSONObject(a)
                            val aName = aObj?.optString("name")
                            if (!aName.isNullOrBlank()) names.add(aName)
                        }
                        artistName = names.joinToString(", ")
                    } else {
                        artistName = trackObj.optString("subtitle", trackObj.optString("artist", ""))
                    }

                    if (title.isNotBlank()) {
                        tracksList.add(
                            ExportifyTrack(
                                title = title,
                                artist = artistName,
                                durationMs = durationMs,
                            ),
                        )
                    }
                }
            }

            // Si la playlist dépasse les 100 morceaux du HTML statique, on pagine via l'API Web avec le jeton de session
            if (tracksList.size >= 100 || totalTracks > tracksList.size) {
                val token = extractAccessToken(html, jsonString) ?: fetchAnonymousToken()
                val clientToken = fetchClientToken()
                if (!token.isNullOrBlank()) {
                    fetchRemainingTracksApi(playlistId, token, clientToken, startOffset = tracksList.size, tracksList)
                }
            }

            ParsedExportifyPlaylist(name, tracksList)
        }.getOrNull()
    }

    private fun extractAccessToken(html: String, jsonString: String): String? {
        val regexes = listOf(
            Regex(""""accessToken"\s*:\s*"([^"]+)""""),
            Regex(""""token"\s*:\s*"([a-zA-Z0-9_-]{20,})""""),
            Regex(""""sessionToken"\s*:\s*"([^"]+)""""),
        )
        for (regex in regexes) {
            regex.find(jsonString)?.groupValues?.get(1)?.let { return it }
            regex.find(html)?.groupValues?.get(1)?.let { return it }
        }
        return null
    }

    private fun fetchAnonymousToken(): String? {
        return runCatching {
            val req = Request.Builder()
                .url("https://open.spotify.com/get_access_token")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36")
                .header("Accept", "application/json")
                .header("App-Platform", "WebPlayer")
                .header("spotify-app-version", "1.2.35.0")
                .header("Referer", "https://open.spotify.com/")
                .build()

            val respStr = httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            } ?: return@runCatching null

            JSONObject(respStr).optString("accessToken").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun fetchClientToken(): String? {
        return runCatching {
            val jsonPayload = JSONObject().apply {
                put(
                    "client_data",
                    JSONObject().apply {
                        put("client_version", "1.2.35.0")
                        put("client_id", "d8a5ed958d274c2e8ee717e6a4b0971d")
                        put(
                            "js_sdk_data",
                            JSONObject().apply {
                                put("device_brand", "Google")
                                put("device_model", "desktop")
                                put("os", "Windows")
                                put("os_version", "NT 10.0")
                            },
                        )
                    },
                )
            }.toString()

            val reqBody = jsonPayload.toRequestBody("application/json".toMediaTypeOrNull())

            val req = Request.Builder()
                .url("https://clienttoken.spotify.com/v1/clienttoken")
                .post(reqBody)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36")
                .header("Accept", "application/json")
                .build()

            val respStr = httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            } ?: return@runCatching null

            JSONObject(respStr).optString("client_token").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private data class PartnerQuerySpec(val operationName: String, val hash: String)

    private fun fetchRemainingTracksApi(
        playlistId: String,
        token: String,
        clientToken: String?,
        startOffset: Int,
        targetList: MutableList<ExportifyTrack>,
    ) {
        runCatching {
            var offset = startOffset
            val limit = 100
            var hasMore = true

            val partnerQueries = listOf(
                PartnerQuerySpec("fetchPlaylistContents", "35825220c4792db8d48db57a0754cd1c40ab505c26b68a834dd945037d6e4313"),
                PartnerQuerySpec("queryPlaylistTracks", "130767e765b40c6b16503c809dd4ebf88e5d07c390ae513f1e9c20a4b64a4d95"),
                PartnerQuerySpec("fetchPlaylist", "73fc4615d5d1230041e159a68a529fe7924e237330089aedbc84cfa9761f1c93"),
            )

            while (hasMore) {
                val sizeBefore = targetList.size
                val reqBuilder = Request.Builder()
                    .url("https://api.spotify.com/v1/playlists/$playlistId/tracks?limit=$limit&offset=$offset&market=from_token")
                    .header("Authorization", "Bearer $token")
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36")
                    .header("Accept", "application/json")
                    .header("App-Platform", "WebPlayer")
                    .header("spotify-app-version", "1.2.35.0")
                    .header("Referer", "https://open.spotify.com/")

                if (!clientToken.isNullOrBlank()) {
                    reqBuilder.header("client-token", clientToken)
                }

                val jsonStr = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string() else null
                }

                if (!jsonStr.isNullOrBlank()) {
                    val rootObj = JSONObject(jsonStr)
                    val itemsArr = rootObj.optJSONArray("items")
                    if (itemsArr != null && itemsArr.length() > 0) {
                        for (i in 0 until itemsArr.length()) {
                            val itemObj = itemsArr.optJSONObject(i) ?: continue
                            val trackObj = itemObj.optJSONObject("track") ?: continue

                            val title = trackObj.optString("name", "")
                            val durationMs = trackObj.optLong("duration_ms", 0L)

                            val artistsArr = trackObj.optJSONArray("artists")
                            val artistNames = mutableListOf<String>()
                            if (artistsArr != null) {
                                for (a in 0 until artistsArr.length()) {
                                    val aObj = artistsArr.optJSONObject(a)
                                    val aName = aObj?.optString("name")
                                    if (!aName.isNullOrBlank()) artistNames.add(aName)
                                }
                            }

                            if (title.isNotBlank()) {
                                targetList.add(
                                    ExportifyTrack(
                                        title = title,
                                        artist = artistNames.joinToString(", "),
                                        durationMs = durationMs,
                                    ),
                                )
                            }
                        }

                        val nextUrl = rootObj.optString("next", "")
                        hasMore = nextUrl.isNotBlank() && itemsArr.length() == limit && targetList.size > sizeBefore
                        offset += limit
                        continue
                    }
                }

                // Fallback direct sur l'API Partner de Spotify si l'API v1 standard rejette le jeton web
                var partnerSuccess = false
                for (pq in partnerQueries) {
                    val partnerReqBuilder = Request.Builder()
                        .url("https://api-partner.spotify.com/pathfinder/v1/query?operationName=${pq.operationName}&variables=%7B%22uri%22%3A%22spotify%3Aplaylist%3A$playlistId%22%2C%22offset%22%3A$offset%2C%22limit%22%3A$limit%7D&extensions=%7B%22persistedQuery%22%3A%7B%22version%22%3A1%2C%22sha256Hash%22%3A%22${pq.hash}%22%7D%7D")
                        .header("Authorization", "Bearer $token")
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36")
                        .header("App-Platform", "WebPlayer")

                    if (!clientToken.isNullOrBlank()) {
                        partnerReqBuilder.header("client-token", clientToken)
                    }

                    val partnerStr = httpClient.newCall(partnerReqBuilder.build()).execute().use { resp ->
                        if (resp.isSuccessful) resp.body?.string() else null
                    }
                    if (!partnerStr.isNullOrBlank() && !partnerStr.contains("PERSISTED_QUERY_NOT_FOUND")) {
                        val addedCount = parsePartnerPlaylistJson(partnerStr, targetList)
                        if (addedCount > 0) {
                            partnerSuccess = true
                            offset += limit
                            break
                        }
                    }
                }

                // Si aucune méthode n'a permis d'ajouter de nouveaux morceaux, arrêter la boucle
                if (!partnerSuccess || targetList.size == sizeBefore) {
                    break
                }
            }
        }
    }

    private fun parsePartnerPlaylistJson(jsonStr: String, targetList: MutableList<ExportifyTrack>): Int {
        var added = 0
        runCatching {
            val root = JSONObject(jsonStr)
            val dataObj = root.optJSONObject("data") ?: return 0
            val playlistData = dataObj.optJSONObject("playlistV2") ?: dataObj.optJSONObject("playlist") ?: dataObj.optJSONObject("playlistContents")
            val itemsArr = playlistData?.optJSONObject("content")?.optJSONArray("items")
                ?: playlistData?.optJSONObject("tracks")?.optJSONArray("items")
                ?: playlistData?.optJSONArray("items")
                ?: return 0

            for (i in 0 until itemsArr.length()) {
                val item = itemsArr.optJSONObject(i) ?: continue
                val itemData = item.optJSONObject("itemV2")?.optJSONObject("data")
                    ?: item.optJSONObject("track")
                    ?: item
                val title = itemData.optString("name", itemData.optString("title"))
                val durationMs = itemData.optJSONObject("trackDuration")?.optLong("totalMilliseconds", 0L)
                    ?: itemData.optLong("duration_ms", 0L)

                val artistsArr = itemData.optJSONObject("artists")?.optJSONArray("items")
                    ?: itemData.optJSONArray("artists")
                val artistNames = mutableListOf<String>()
                if (artistsArr != null) {
                    for (a in 0 until artistsArr.length()) {
                        val aObj = artistsArr.optJSONObject(a)
                        val aName = aObj?.optJSONObject("profile")?.optString("name")
                            ?: aObj?.optString("name")
                        if (!aName.isNullOrBlank()) artistNames.add(aName)
                    }
                }
                if (title.isNotBlank()) {
                    targetList.add(
                        ExportifyTrack(
                            title = title,
                            artist = artistNames.joinToString(", "),
                            durationMs = durationMs,
                        ),
                    )
                    added++
                }
            }
        }
        return added
    }
}
