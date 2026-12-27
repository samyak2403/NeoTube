package com.samyak.neotube.data.repository

import com.samyak.neotube.data.model.Video
import com.samyak.neotube.utils.PerformanceDispatcher
import android.util.Log
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.kiosk.KioskExtractor
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.stream.StreamInfo
import com.samyak.neotube.data.local.PlayerPreferences
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class YouTubeRepository @Inject constructor(
    private val playerPreferences: PlayerPreferences
) {
    private val TAG = "YouTubeRepository"
    private val service = ServiceList.YouTube

    // Cache for channel avatar URLs to avoid redundant network calls
    private val channelAvatarCache = LruCache<String, String>(300)

    /**
     * Fetch channel avatar by channelId, with in-memory caching.
     * Returns empty string on failure.
     */
    suspend fun fetchChannelAvatarById(channelId: String): String = withContext(Dispatchers.IO) {
        if (channelId.isBlank()) return@withContext ""
        channelAvatarCache[channelId]?.let { return@withContext it }
        val info = getChannelInfo(channelId) ?: return@withContext ""
        val url = info.avatars.maxByOrNull { it.height }?.url ?: ""
        if (url.isNotEmpty()) channelAvatarCache.put(channelId, url)
        url
    }

    /**
     * Enrich a list of [Video] objects that are missing [Video.channelThumbnailUrl]
     * by fetching avatar URLs in parallel (max 5 concurrent channel fetches).
     */
    suspend fun enrichVideosWithAvatars(videos: List<Video>): List<Video> = supervisorScope {
        val channelIds = videos
            .filter { it.channelThumbnailUrl.isEmpty() && it.channelId.isNotEmpty() }
            .map { it.channelId }
            .distinct()

        if (channelIds.isEmpty()) return@supervisorScope videos

        Log.d(TAG, "enrichVideosWithAvatars: fetching avatars for ${channelIds.size} channels")
        val avatarMap = mutableMapOf<String, String>()
        channelIds.chunked(5).forEach { batch ->
            batch.map { id ->
                async(Dispatchers.IO) { withTimeoutOrNull(6_000L) { id to fetchChannelAvatarById(id) } }
            }.awaitAll().forEach { pair ->
                pair?.let { (id, url) -> if (url.isNotEmpty()) avatarMap[id] = url }
            }
        }
        Log.d(TAG, "enrichVideosWithAvatars: resolved ${avatarMap.size}/${channelIds.size} avatars")
        if (avatarMap.isEmpty()) return@supervisorScope videos
        videos.map { video ->
            if (video.channelThumbnailUrl.isEmpty())
                avatarMap[video.channelId]?.let { video.copy(channelThumbnailUrl = it) } ?: video
            else video
        }
    }

    /**
     * Fetch trending videos
     */
    suspend fun getTrendingVideos(
        region: String = "",
        nextPage: Page? = null
    ): Pair<List<Video>, Page?> = withContext(Dispatchers.IO) {
        try {
            val effectiveRegion = region.ifBlank { playerPreferences.trendingRegion.first() }
            // Update localization based on region
            val country = ContentCountry(effectiveRegion)
            val localization = Localization.fromLocale(java.util.Locale.ENGLISH)
            NewPipe.init(NewPipe.getDownloader(), localization, country)

            val kioskList = service.kioskList
            val trendingExtractor = kioskList.getExtractorById("Trending", null) as KioskExtractor<*>
            
            // FIX: ALWAYS call fetchPage to initialize the extractor state
            trendingExtractor.fetchPage()
            
            val infoItems = if (nextPage != null) {
                trendingExtractor.getPage(nextPage)
            } else {
                trendingExtractor.initialPage
            }
            
            val videos = infoItems.items
                .filterIsInstance<StreamInfoItem>()
                .map { item -> item.toVideo() }
            
            Pair(videos, infoItems.nextPage)
        } catch (e: Exception) {
            Log.w(TAG, "Trending unavailable: ${e.message}")
            Pair(emptyList(), null)
        }
    }

    /**
     * Fetch YouTube Shorts specifically
     * Uses search with #shorts and duration filtering
     */
    suspend fun getShorts(
        nextPage: Page? = null
    ): Pair<List<Video>, Page?> = withContext(Dispatchers.IO) {
        try {
            // Search for #shorts which often returns actual shorts
            val searchExtractor = service.getSearchExtractor("#shorts")
            searchExtractor.fetchPage()
            
            // FIX: Correct Pagination Logic
            val infoItems = if (nextPage != null) {
                searchExtractor.getPage(nextPage)
            } else {
                searchExtractor.initialPage
            }
            
            val shorts = infoItems.items
                .filterIsInstance<StreamInfoItem>()
                .map { it.toVideo() }
                .filter { it.duration in 1..60 } // Actual shorts are <= 60s
            
            Pair(shorts, infoItems.nextPage)
        } catch (e: Exception) {
            Log.w(TAG, "${e::class.simpleName}: ${e.message}")
            Pair(emptyList(), null)
        }
    }
    
    /**
     * Search for videos
     */
    suspend fun searchVideos(
        query: String,
        nextPage: Page? = null
    ): Pair<List<Video>, Page?> = withContext(Dispatchers.IO) {
        try {
            val searchExtractor = service.getSearchExtractor(query)
            searchExtractor.fetchPage()
            
            // FIX: Correct Pagination Logic
            val infoItems = if (nextPage != null) {
                searchExtractor.getPage(nextPage)
            } else {
                searchExtractor.initialPage
            }
            
            val videos = infoItems.items
                .filterIsInstance<StreamInfoItem>()
                .map { item -> item.toVideo() }
            
            Pair(videos, infoItems.nextPage)
        } catch (e: Exception) {
            Log.w(TAG, "${e::class.simpleName}: ${e.message}")
            Pair(emptyList(), null)
        }
    }
    
    /**
     * Search with support for different content types (videos, channels, playlists)
     */
    suspend fun search(
        query: String,
        contentFilters: List<String> = emptyList(),
        nextPage: Page? = null
    ): com.samyak.neotube.data.model.SearchResult = withContext(Dispatchers.IO) {
        try {
            val searchExtractor = service.getSearchExtractor(query, contentFilters, "")
            searchExtractor.fetchPage()
            
            // FIX: Correct Pagination Logic
            val infoItems = if (nextPage != null) {
                searchExtractor.getPage(nextPage)
            } else {
                searchExtractor.initialPage
            }
            
            val videos = mutableListOf<Video>()
            val channels = mutableListOf<com.samyak.neotube.data.model.Channel>()
            val playlists = mutableListOf<com.samyak.neotube.data.model.Playlist>()
            
            infoItems.items.forEach { item ->
                when (item) {
                    is StreamInfoItem -> {
                        videos.add(item.toVideo())
                    }
                    is org.schabi.newpipe.extractor.channel.ChannelInfoItem -> {
                        channels.add(item.toChannel())
                    }
                    is org.schabi.newpipe.extractor.playlist.PlaylistInfoItem -> {
                        playlists.add(item.toPlaylist())
                    }
                }
            }
            
            com.samyak.neotube.data.model.SearchResult(
                videos = videos,
                channels = channels,
                playlists = playlists
            )
        } catch (e: Exception) {
            Log.w(TAG, "${e::class.simpleName}: ${e.message}")
            com.samyak.neotube.data.model.SearchResult()
        }
    }
    
    /**
     * Get search suggestions from YouTube
     */
    suspend fun getSearchSuggestions(query: String): List<String> = withContext(Dispatchers.IO) {
        try {
            if (query.length < 2) return@withContext emptyList()
            
            val suggestionExtractor = service.suggestionExtractor
            suggestionExtractor.suggestionList(query)
        } catch (e: Exception) {
            Log.w(TAG, "${e::class.simpleName}: ${e.message}")
            emptyList()
        }
    }
    
    /**
     * Get video stream info for playback.
     *
     * Throws the original exception on failure so callers can display specific, accurate
     * error messages (age restriction, geo-block, private video, etc.) instead of a
     * generic "unknown error".  Callers that want null-on-failure should wrap in
     * try/catch themselves.
     */
    suspend fun getVideoStreamInfo(videoId: String): StreamInfo? = withContext(Dispatchers.IO) {
        try {
            val url = "https://www.youtube.com/watch?v=$videoId"
            StreamInfo.getInfo(service, url)
        } catch (e: Exception) {
            val isReloadError = e.message?.contains("page needs to be reloaded", ignoreCase = true) == true ||
                               (e is org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException && e.message?.contains("reloaded") == true)
            val isRetryableUnavailable =
                e is org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException ||
                (e is org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException &&
                    e !is org.schabi.newpipe.extractor.exceptions.PrivateContentException &&
                    e !is org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException &&
                    e !is org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException &&
                    e !is org.schabi.newpipe.extractor.exceptions.PaidContentException &&
                    e !is org.schabi.newpipe.extractor.exceptions.YoutubeMusicPremiumContentException &&
                    e !is org.schabi.newpipe.extractor.exceptions.AccountTerminatedException)

            // NewPipe v0.27+ only queries VISIONOS, which returns UNPLAYABLE for Kids and some other videos.
            if (isReloadError || isRetryableUnavailable) {
                Log.w(TAG, "Primary extraction failed for $videoId (${e.javaClass.simpleName}: ${e.message}). Trying IOS fallback...")
                fetchStreamInfoViaIosFallback(videoId)?.let { fallbackInfo ->
                    Log.d(TAG, "IOS fallback succeeded for $videoId")
                    return@withContext fallbackInfo
                }
            }

            if (isReloadError) {
                Log.w("YouTubeRepository", "Hit 'page needs to be reloaded' error for $videoId. Retrying with fresh state...")

                // Re-init NewPipe to potentially clear internal state
                try {
                     val country = ContentCountry("US")
                     val localization = Localization.fromLocale(java.util.Locale.ENGLISH)
                     NewPipe.init(NewPipe.getDownloader(), localization, country)
                } catch (initEx: Exception) {
                     Log.e("YouTubeRepository", "Failed to re-init NewPipe", initEx)
                }

                // Retry with alternate URL format which works as a cache buster sometimes
                try {
                    val altUrl = "https://youtu.be/$videoId"
                    Log.d("YouTubeRepository", "Retrying with alternate URL: $altUrl")
                    return@withContext StreamInfo.getInfo(service, altUrl)
                } catch (retryEx: Exception) {
                    Log.e("YouTubeRepository", "Retry failed for $videoId: ${retryEx.message}", retryEx)
                    throw retryEx
                }
            } else {
                Log.e("YouTubeRepository", "Error getting stream info for $videoId: ${e.message}", e)
                throw e
            }
        }
    }

    private fun fetchStreamInfoViaIosFallback(videoId: String): StreamInfo? {
        return try {
            val downloader = NewPipe.getDownloader() ?: return null
            val clientObj = com.google.gson.JsonObject().apply {
                addProperty("clientName", IOS_CLIENT_NAME)
                addProperty("clientVersion", IOS_CLIENT_VERSION)
                addProperty("deviceMake", "Apple")
                addProperty("deviceModel", "iPhone16,2")
                addProperty("osName", "iPhone")
                addProperty("osVersion", "18.2.22C152")
                addProperty("hl", "en")
                addProperty("gl", "US")
            }
            val headers = mapOf(
                "Content-Type" to listOf("application/json"),
                "X-Goog-Api-Format-Version" to listOf("2"),
                "User-Agent" to listOf(IOS_USER_AGENT)
            )
            // Fetch visitorData to avoid LOGIN_REQUIRED bot checks on the player endpoint.
            try {
                val vdBody = com.google.gson.JsonObject().apply {
                    add("context", com.google.gson.JsonObject().apply { add("client", clientObj.deepCopy()) })
                }.toString().toByteArray(Charsets.UTF_8)
                val vdResponse = downloader.postWithContentTypeJson(
                    "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false",
                    mapOf("User-Agent" to listOf(IOS_USER_AGENT)),
                    vdBody
                )
                val vdJson = com.google.gson.JsonParser.parseString(vdResponse.responseBody()).asJsonObject
                val visitorData = vdJson.getAsJsonObject("responseContext")?.get("visitorData")?.asString
                if (!visitorData.isNullOrBlank()) {
                    clientObj.addProperty("visitorData", visitorData)
                }
            } catch (vdEx: Exception) {
                Log.w(TAG, "IOS fallback visitorData fetch failed for $videoId: ${vdEx.message}")
            }

            val body = com.google.gson.JsonObject().apply {
                add("context", com.google.gson.JsonObject().apply { add("client", clientObj) })
                addProperty("videoId", videoId)
                addProperty("contentCheckOk", true)
                addProperty("racyCheckOk", true)
            }.toString().toByteArray(Charsets.UTF_8)

            val response = downloader.post(
                "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false&id=$videoId",
                headers,
                body
            )
            if (response.responseCode() !in 200..299) {
                Log.w(TAG, "IOS fallback HTTP ${response.responseCode()} for $videoId")
                return null
            }
            parsePlayerResponseToStreamInfo(response.responseBody(), videoId, service.serviceId)
        } catch (e: Exception) {
            Log.w(TAG, "IOS fallback failed for $videoId: ${e.message}")
            null
        }
    }

    /**
     * Get a single video object by ID
     */
    suspend fun getVideo(videoId: String): Video? = withContext(Dispatchers.IO) {
        try {
            val info = getVideoStreamInfo(videoId) ?: return@withContext null
            
            val bestThumbnail = info.thumbnails
                .sortedByDescending { it.height }
                .map { it.url }
                .firstOrNull()?.let { url ->
                    if (url.contains("i.ytimg.com/vi/") || url.contains("img.youtube.com/vi/")) {
                        when {
                            url.endsWith("/mqdefault.jpg") -> url.replace("/mqdefault.jpg", "/hq720.jpg")
                            url.endsWith("/default.jpg") -> url.replace("/default.jpg", "/hq720.jpg")
                            url.endsWith("/hqdefault.jpg") -> url.replace("/hqdefault.jpg", "/hq720.jpg")
                            else -> url
                        }
                    } else url
                } ?: ""
            
            val bestAvatar = info.uploaderAvatars
                .sortedByDescending { it.height }
                .firstOrNull()?.url ?: ""
            
            Video(
                id = videoId,
                title = info.name ?: "Unknown Title",
                channelName = info.uploaderName ?: "Unknown Channel",
                channelId = info.uploaderUrl?.substringAfterLast("/") ?: "",
                thumbnailUrl = bestThumbnail,
                duration = info.duration.toInt(),
                viewCount = info.viewCount,
                uploadDate = info.textualUploadDate ?: "Unknown",
                timestamp = System.currentTimeMillis(), // Best effort for single video fetch
                channelThumbnailUrl = bestAvatar
            )
        } catch (e: Exception) {
            Log.w(TAG, "${e::class.simpleName}: ${e.message}")
            null
        }
    }
    
    /**
     * Get related videos
     */
    suspend fun getRelatedVideos(videoId: String): List<Video> = withContext(Dispatchers.IO) {
        try {
            val url = "https://www.youtube.com/watch?v=$videoId"
            val streamInfo = StreamInfo.getInfo(service, url)
            
            streamInfo.relatedItems.filterIsInstance<StreamInfoItem>().map { item ->
                item.toVideo()
            }
        } catch (e: Exception) {
            Log.w(TAG, "${e::class.simpleName}: ${e.message}")
            emptyList()
        }
    }

    /**
     * Fetch recent uploads for a single channel (by channelId or channel URL).
     * Limits to `limitPerChannel` videos per channel to avoid OOM and long runs.
     */
    suspend fun getChannelUploads(
        channelIdOrUrl: String,
        limitPerChannel: Int = 6
    ): List<Video> = withContext(Dispatchers.IO) {
        try {
            // Try to extract a channelId (UC...) from the input
            val channelId = when {
                channelIdOrUrl.startsWith("UC") -> channelIdOrUrl
                channelIdOrUrl.contains("/channel/") -> channelIdOrUrl.substringAfter("/channel/").substringBefore("/").substringBefore("?")
                else -> null
            }

            // If we have a channelId (starts with UC) we can use the uploads playlist which is more reliable
            if (channelId != null && channelId.startsWith("UC")) {
                val uploadsId = "UU" + channelId.removePrefix("UC")
                val playlistUrl = "https://www.youtube.com/playlist?list=$uploadsId"
                val playlistExtractor = service.getPlaylistExtractor(playlistUrl)
                playlistExtractor.fetchPage()
                val page = playlistExtractor.initialPage
                val items = page.items.filterIsInstance<StreamInfoItem>()
                    .take(limitPerChannel)
                    .map { it.toVideo() }
                return@withContext items
            }

            // Fallback: attempt to use channel extractor directly (best-effort)
            val channelUrl = if (channelIdOrUrl.startsWith("http")) channelIdOrUrl else "https://www.youtube.com/channel/$channelIdOrUrl"
            val extractor = service.getChannelExtractor(channelUrl)
            extractor.fetchPage()
            
            // Many ChannelExtractor implementations expose page items via getPage/getInitialPage; try to access a first page safely
            val pageItems = try {
                // Use reflection-safe approach: call getPage on extractor with null if available
                val method = extractor::class.java.methods.firstOrNull { it.name == "getInitialPage" || it.name == "getInitialItems" }
                if (method != null) {
                    val result = method.invoke(extractor)
                    // Best-effort: if result is a Page-like object with 'items' field
                    val itemsField = result!!::class.java.getMethod("getItems")
                    @Suppress("UNCHECKED_CAST")
                    (itemsField.invoke(result) as? List<*>)?.filterIsInstance<StreamInfoItem>() ?: emptyList()
                } else {
                    emptyList()
                }
            } catch (e: Exception) {
                Log.w(TAG, "${e::class.simpleName}: ${e.message}")
                emptyList()
            }

            pageItems.take(limitPerChannel).map { it.toVideo() }
        } catch (e: Exception) {
            Log.w(TAG, "${e::class.simpleName}: ${e.message}")
            emptyList()
        }
    }

    /**
     * Fetch channel info (best-effort) using NewPipe's channel extractor.
     */
    suspend fun getChannelInfo(channelIdOrUrl: String): org.schabi.newpipe.extractor.channel.ChannelInfo? = withContext(Dispatchers.IO) {
        try {
            val channelUrl = if (channelIdOrUrl.startsWith("http")) channelIdOrUrl else "https://www.youtube.com/channel/$channelIdOrUrl"
            org.schabi.newpipe.extractor.channel.ChannelInfo.getInfo(service, channelUrl)
        } catch (e: Exception) {
            Log.w(TAG, "${e::class.simpleName}: ${e.message}")
            null
        }
    }

    /**
     * PERFORMANCE OPTIMIZED: Aggregate uploads from multiple channels
     * Uses SupervisorScope for error isolation - one failed channel doesn't break others
     * Implements chunked parallel fetching to prevent overwhelming the network
     */
    suspend fun getVideosForChannels(
        channelIdsOrUrls: List<String>,
        perChannelLimit: Int = 5,
        totalLimit: Int = 50
    ): List<Video> = withContext(PerformanceDispatcher.networkIO) {
        try {
            // Use supervisorScope for error isolation
            // If one channel fails, others continue fetching
            supervisorScope {
                // Process in chunks of 5 for optimal parallelism
                // This prevents overwhelming the network while maintaining speed
                val chunkSize = 5
                val combined = mutableListOf<Video>()
                
                channelIdsOrUrls.chunked(chunkSize).forEach { chunk ->
                    val chunkResults = chunk.map { id ->
                        async(PerformanceDispatcher.networkIO) {
                            withTimeoutOrNull(15_000L) { // 15 second timeout per channel
                                try {
                                    getChannelUploads(id, perChannelLimit)
                                } catch (e: Exception) {
                                    Log.w("YouTubeRepository", "Channel fetch failed: ${e.message}")
                                    emptyList()
                                }
                            } ?: emptyList()
                        }
                    }.awaitAll()
                    
                    chunkResults.forEach { combined.addAll(it) }
                }
                
                // Shuffle to mix channels and then limit
                combined.shuffled().take(totalLimit)
            }
        } catch (e: Exception) {
            Log.e("YouTubeRepository", "getVideosForChannels failed: ${e.message}")
            emptyList()
        }
    }
    
    /**
     * NEW: Parallel fetch of multiple search queries
     * Executes all queries simultaneously for faster feed generation
     */
    suspend fun parallelSearchQueries(
        queries: List<String>,
        limitPerQuery: Int = 15
    ): List<Video> = withContext(PerformanceDispatcher.networkIO) {
        supervisorScope {
            val results = queries.map { query ->
                async(PerformanceDispatcher.networkIO) {
                    withTimeoutOrNull(10_000L) {
                        try {
                            searchVideos(query).first.take(limitPerQuery)
                        } catch (e: Exception) {
                            Log.w("YouTubeRepository", "Search query '$query' failed: ${e.message}")
                            emptyList()
                        }
                    } ?: emptyList()
                }
            }.awaitAll()
            
            results.flatten().distinctBy { it.id }
        }
    }
    
    /**
     * Fetch trending videos for a specific category.
     * Categories map to YouTube kiosk IDs used by NewPipe.
     * For ALL, fetches from all non-live categories in parallel and interleaves them.
     */
    suspend fun getTrendingByCategory(
        category: TrendingCategory,
        region: String = ""
    ): List<Video> = withContext(Dispatchers.IO) {
        val effectiveRegion = region.ifBlank { playerPreferences.trendingRegion.first() }
        val country = ContentCountry(effectiveRegion)
        val localization = Localization.fromLocale(java.util.Locale.ENGLISH)
        NewPipe.init(NewPipe.getDownloader(), localization, country)

        when (category) {
            TrendingCategory.ALL -> {
                supervisorScope {
                    val deferreds = listOf(
                        TrendingCategory.TRENDING,
                        TrendingCategory.GAMING,
                        TrendingCategory.MUSIC,
                        TrendingCategory.MOVIES,
                    ).map { cat ->
                        async {
                            try {
                                fetchKiosk(cat.kioskId, country)
                            } catch (e: Exception) {
                                emptyList()
                            }
                        }
                    }
                    val results = deferreds.map { it.await() }
                    interleaveRoundRobin(results)
                }
            }
            else -> fetchKiosk(category.kioskId, country)
        }
    }

    private fun fetchKiosk(kioskId: String, country: ContentCountry): List<Video> {
        val kioskList = service.kioskList
        kioskList.forceContentCountry(country)
        val extractor = kioskList.getExtractorById(kioskId, null) as KioskExtractor<*>
        extractor.fetchPage()
        return extractor.initialPage.items
            .filterIsInstance<StreamInfoItem>()
            .map { it.toVideo() }
    }

    private fun <T> interleaveRoundRobin(lists: List<List<T>>): List<T> {
        val result = mutableListOf<T>()
        val iterators = lists.map { it.iterator() }.toMutableList()
        while (iterators.any { it.hasNext() }) {
            val iter = iterators.iterator()
            while (iter.hasNext()) {
                val it = iter.next()
                if (it.hasNext()) result.add(it.next()) else iter.remove()
            }
        }
        return result
    }

    /**
     * Trending categories supported by NewPipe kiosk extractors.
     */
    enum class TrendingCategory(val kioskId: String, val displayName: String) {
        ALL("Trending", "All"),
        TRENDING("Trending", "Trending"),
        GAMING("trending_gaming", "Gaming"),
        MUSIC("trending_music", "Music"),
        MOVIES("trending_movies_and_shows", "Movies"),
        LIVE("live", "Live")
    }
    
    suspend fun prefetchTrendingAndShorts(
        region: String = ""
    ): Pair<List<Video>, List<Video>> = withContext(PerformanceDispatcher.networkIO) {
        supervisorScope {
            val trendingDeferred = async { 
                withTimeoutOrNull(12_000L) { getTrendingVideos(region).first } ?: emptyList() 
            }
            val shortsDeferred = async { 
                withTimeoutOrNull(10_000L) { getShorts().first } ?: emptyList() 
            }
            
            Pair(trendingDeferred.await(), shortsDeferred.await())
        }
    }

    /**
     * Fetch a "Lite" Subscription Feed
     * Randomly picks 10 subscribed channels and fetches their latest videos.
     */
    suspend fun getSubscriptionFeed(
        allChannelIds: List<String>
    ): List<Video> = withContext(Dispatchers.IO) {
        if (allChannelIds.isEmpty()) return@withContext emptyList()
        
        // Pick 10 random subs to get more variety
        val randomBatch = allChannelIds.shuffled().take(10)
        
        getVideosForChannels(randomBatch, perChannelLimit = 5, totalLimit = 40)
    }
    
    /**
     * Fetch the first page of comments for a video.
     * Returns the comments and a next-page token (null if no more pages).
     */
    suspend fun getComments(videoId: String): Pair<List<com.samyak.neotube.data.model.Comment>, org.schabi.newpipe.extractor.Page?> = withContext(Dispatchers.IO) {
        try {
            val url = "https://www.youtube.com/watch?v=$videoId"
            val commentsInfo = org.schabi.newpipe.extractor.comments.CommentsInfo.getInfo(service, url)
            val comments = commentsInfo.relatedItems.map { item ->
                com.samyak.neotube.data.model.Comment(
                    id = item.commentId ?: "",
                    author = item.uploaderName ?: "Unknown",
                    authorThumbnail = item.uploaderAvatars.firstOrNull()?.url ?: "",
                    text = item.commentText?.content ?: "",
                    likeCount = item.likeCount.toInt(),
                    publishedTime = item.textualUploadDate ?: "",
                    replyCount = item.replyCount.toInt(),
                    repliesPage = item.replies,
                    isPinned = item.isPinned
                )
            }
            Pair(comments, commentsInfo.nextPage)
        } catch (e: Exception) {
            Log.w(TAG, "${e::class.simpleName}: ${e.message}")
            Pair(emptyList(), null)
        }
    }

    /**
     * Fetch the next page of top-level comments for a video.
     * Returns the new comments and an updated next-page token.
     */
    suspend fun getMoreComments(
        videoId: String,
        nextPage: org.schabi.newpipe.extractor.Page
    ): Pair<List<com.samyak.neotube.data.model.Comment>, org.schabi.newpipe.extractor.Page?> = withContext(Dispatchers.IO) {
        try {
            val url = "https://www.youtube.com/watch?v=$videoId"
            val moreItems = org.schabi.newpipe.extractor.comments.CommentsInfo.getMoreItems(service, url, nextPage)
            val comments = moreItems.items.map { item ->
                com.samyak.neotube.data.model.Comment(
                    id = item.commentId ?: "",
                    author = item.uploaderName ?: "Unknown",
                    authorThumbnail = item.uploaderAvatars.firstOrNull()?.url ?: "",
                    text = item.commentText?.content ?: "",
                    likeCount = item.likeCount.toInt(),
                    publishedTime = item.textualUploadDate ?: "",
                    replyCount = item.replyCount.toInt(),
                    repliesPage = item.replies,
                    isPinned = item.isPinned
                )
            }
            Pair(comments, moreItems.nextPage)
        } catch (e: Exception) {
            Log.w(TAG, "${e::class.simpleName}: ${e.message}")
            Pair(emptyList(), null)
        }
    }

    /**
     * Fetch replies for a comment
     */
    suspend fun getCommentReplies(
        url: String,
        repliesPage: Page
    ): Pair<List<com.samyak.neotube.data.model.Comment>, Page?> = withContext(Dispatchers.IO) {
        try {
            val moreItems = org.schabi.newpipe.extractor.comments.CommentsInfo.getMoreItems(service, url, repliesPage)
            val replies = moreItems.items.map { item ->
                com.samyak.neotube.data.model.Comment(
                    id = item.commentId ?: "",
                    author = item.uploaderName ?: "Unknown",
                    authorThumbnail = item.uploaderAvatars.firstOrNull()?.url ?: "",
                    text = item.commentText?.content ?: "",
                    likeCount = item.likeCount.toInt(),
                    publishedTime = item.textualUploadDate ?: "",
                    replyCount = item.replyCount.toInt(),
                    repliesPage = item.replies
                )
            }
            Pair(replies, moreItems.nextPage)
        } catch (e: Exception) {
            Log.w(TAG, "${e::class.simpleName}: ${e.message}")
            Pair(emptyList(), null)
        }
    }

    /**
     * Fetch playlist details
     */
    suspend fun getPlaylistDetails(playlistId: String): com.samyak.neotube.data.model.Playlist? = withContext(Dispatchers.IO) {
        try {
            val playlistUrl = "https://www.youtube.com/playlist?list=$playlistId"
            val playlistInfo = org.schabi.newpipe.extractor.playlist.PlaylistInfo.getInfo(service, playlistUrl)
            
            val videos = playlistInfo.relatedItems
                .filterIsInstance<StreamInfoItem>()
                .map { it.toVideo() }
                
            val bestThumbnail = playlistInfo.thumbnails
                .sortedByDescending { it.height }
                .firstOrNull()?.url ?: videos.firstOrNull()?.thumbnailUrl ?: ""

            com.samyak.neotube.data.model.Playlist(
                id = playlistId,
                name = playlistInfo.name ?: "Unknown Playlist",
                thumbnailUrl = bestThumbnail,
                videoCount = videos.size,
                description = playlistInfo.description?.content ?: "",
                videos = videos,
                isLocal = false
            )
        } catch (e: Exception) {
            Log.w(TAG, "${e::class.simpleName}: ${e.message}")
            null
        }
    }

    /**
     * Helper to extract related videos directly from a StreamInfo object
     * This avoids a redundant network call when we already have the stream info.
     */
    fun getRelatedVideosFromStreamInfo(info: StreamInfo): List<Video> {
        return try {
            info.relatedItems.filterIsInstance<StreamInfoItem>().map { it.toVideo() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Extension function to convert StreamInfoItem to our Video model
     */
    private fun StreamInfoItem.toVideo(): Video {
        val rawUrl = url ?: ""
        val videoId = when {
            rawUrl.contains("watch?v=") -> rawUrl.substringAfter("watch?v=").substringBefore("&")
            rawUrl.contains("youtu.be/") -> rawUrl.substringAfter("youtu.be/").substringBefore("?")
            rawUrl.contains("/shorts/") -> rawUrl.substringAfter("/shorts/").substringBefore("?")
            else -> rawUrl.substringAfterLast("/") 
        }

        val bestThumbnail = thumbnails
            .sortedByDescending { it.height }
            .map { it.url }
            .firstOrNull()?.let { url ->
                // YouTube thumbnail quality promotion logic
                if (url.contains("i.ytimg.com/vi/") || url.contains("img.youtube.com/vi/")) {
                    when {
                        url.endsWith("/mqdefault.jpg") -> url.replace("/mqdefault.jpg", "/hq720.jpg")
                        url.endsWith("/default.jpg") -> url.replace("/default.jpg", "/hq720.jpg")
                        url.endsWith("/hqdefault.jpg") -> url.replace("/hqdefault.jpg", "/hq720.jpg")
                        else -> url
                    }
                } else url
            } ?: ""
        
        val bestAvatar = uploaderAvatars
            .sortedByDescending { it.height }
            .firstOrNull()?.url ?: ""
        
        var durationSecs = if (duration > 0) duration.toInt() else 0
        
        val isShortUrl = rawUrl.contains("/shorts/")
        
        if (isShortUrl && durationSecs == 0) {
            durationSecs = 60 
        }
        
        val isLiveStream = streamType == StreamType.LIVE_STREAM
        if (isLiveStream) {
            durationSecs = 0 
        }

        // Logic to detect if it's a music video
        val nameLower = name?.lowercase() ?: ""
        val uploaderLower = uploaderName?.lowercase() ?: ""
        val isMusicCandidate = uploaderLower.contains("vevo") || 
                             uploaderLower.contains(" - topic") ||
                             nameLower.contains("official music video") ||
                             nameLower.contains("official video") ||
                             nameLower.contains("official audio") ||
                             nameLower.contains("(official)")
        
        return Video(
            id = videoId,
            title = name ?: "Unknown Title",
            channelName = uploaderName ?: "Unknown Channel",
            channelId = uploaderUrl?.substringAfterLast("/") ?: "",
            thumbnailUrl = bestThumbnail,
            duration = durationSecs,
            viewCount = viewCount,
            uploadDate = run {
                val date = uploadDate
                when {
                    textualUploadDate != null -> textualUploadDate!!
                    date != null -> try {
                        val d = java.util.Date.from(date.offsetDateTime().toInstant())
                        val sdf = java.text.SimpleDateFormat("MMM dd, yyyy", java.util.Locale.getDefault())
                        sdf.format(d)
                    } catch (e: Exception) {
                        "Unknown"
                    }
                    else -> "Unknown"
                }
            },
            timestamp = System.currentTimeMillis(), // Best effort, refined by parser if needed
            channelThumbnailUrl = bestAvatar,
            isUpcoming = streamType == StreamType.NONE,
            isLive = isLiveStream,
            isShort = isShortUrl,
            isMusic = isMusicCandidate
        )
    }
    
    /**
     * Extension function to convert ChannelInfoItem to our Channel model
     */
    private fun org.schabi.newpipe.extractor.channel.ChannelInfoItem.toChannel(): com.samyak.neotube.data.model.Channel {
        val bestThumbnail = thumbnails
            .sortedByDescending { it.height }
            .firstOrNull()?.url ?: ""
        
        // Extract the channel ID properly from the URL
        val channelId = when {
            url.contains("/channel/") -> url.substringAfter("/channel/").substringBefore("/").substringBefore("?")
            url.contains("/@") -> url.substringAfter("/@").substringBefore("/").substringBefore("?")
            url.contains("/c/") -> url.substringAfter("/c/").substringBefore("/").substringBefore("?")
            url.contains("/user/") -> url.substringAfter("/user/").substringBefore("/").substringBefore("?")
            else -> url.substringAfterLast("/").substringBefore("?")
        }
        
        return com.samyak.neotube.data.model.Channel(
            id = channelId,
            name = name ?: "Unknown Channel",
            thumbnailUrl = bestThumbnail,
            subscriberCount = subscriberCount,
            description = description ?: "",
            url = url
        )
    }
    
    /**
     * Extension function to convert PlaylistInfoItem to our Playlist model
     */
    private fun org.schabi.newpipe.extractor.playlist.PlaylistInfoItem.toPlaylist(): com.samyak.neotube.data.model.Playlist {
        val bestThumbnail = thumbnails
            .sortedByDescending { it.height }
            .map { it.url }
            .firstOrNull()?.let { url ->
                if (url.contains("i.ytimg.com/vi/") || url.contains("img.youtube.com/vi/")) {
                    when {
                        url.endsWith("/mqdefault.jpg") -> url.replace("/mqdefault.jpg", "/hq720.jpg")
                        url.endsWith("/default.jpg") -> url.replace("/default.jpg", "/hq720.jpg")
                        url.endsWith("/hqdefault.jpg") -> url.replace("/hqdefault.jpg", "/hq720.jpg")
                        else -> url
                    }
                } else url
            } ?: ""
        
        return com.samyak.neotube.data.model.Playlist(
            id = url.substringAfterLast("="),
            name = name ?: "Unknown Playlist",
            thumbnailUrl = bestThumbnail,
            videoCount = streamCount.toInt(),
            isLocal = false
        )
    }
    
    companion object {
        private const val IOS_CLIENT_NAME = "IOS"
        private const val IOS_CLIENT_VERSION = "20.51.39"
        private const val IOS_USER_AGENT = "com.google.ios.youtube/20.51.39 (iPhone16,2; U; CPU iOS 18_2 like Mac OS X;)"

        @Volatile
        private var instance: YouTubeRepository? = null

        fun getInstance(playerPreferences: com.samyak.neotube.data.local.PlayerPreferences): YouTubeRepository {
            return instance ?: synchronized(this) {
                instance ?: YouTubeRepository(playerPreferences).also { instance = it }
            }
        }

        fun getInstance(): YouTubeRepository {
            return instance ?: error("YouTubeRepository not initialized. Call getInstance(playerPreferences) first.")
        }

        internal fun parsePlayerResponseToStreamInfo(
            json: String,
            videoId: String,
            serviceId: Int = 0
        ): StreamInfo? {
            val root = try {
                com.google.gson.JsonParser.parseString(json).asJsonObject
            } catch (_: Exception) {
                return null
            }

            val status = root.getAsJsonObject("playabilityStatus")?.get("status")?.asString
            if (!status.equals("OK", ignoreCase = true)) return null

            val streamingData = root.getAsJsonObject("streamingData") ?: return null
            val videoDetails = root.getAsJsonObject("videoDetails")
            val isLive = videoDetails?.get("isLive")?.asBoolean == true ||
                (videoDetails?.get("isLiveContent")?.asBoolean == true &&
                    (videoDetails.get("lengthSeconds")?.asString?.toLongOrNull() ?: 0L) == 0L)

            val videoStreams = mutableListOf<org.schabi.newpipe.extractor.stream.VideoStream>()
            val videoOnlyStreams = mutableListOf<org.schabi.newpipe.extractor.stream.VideoStream>()
            val audioStreams = mutableListOf<org.schabi.newpipe.extractor.stream.AudioStream>()

            fun parseFormat(obj: com.google.gson.JsonObject, isMuxed: Boolean) {
                val streamUrl = obj.get("url")?.asString?.takeIf { it.isNotBlank() } ?: return
                val itag = obj.get("itag")?.asInt ?: return
                val mimeFull = obj.get("mimeType")?.asString ?: return
                val baseMime = mimeFull.substringBefore(';').trim()
                val codec = Regex("""codecs="([^"]+)"""").find(mimeFull)?.groupValues?.getOrNull(1)
                val mediaFormat = org.schabi.newpipe.extractor.MediaFormat.getFromMimeType(baseMime)
                val itagItem = try {
                    org.schabi.newpipe.extractor.services.youtube.ItagItem.getItag(itag)
                } catch (_: Exception) {
                    null
                }
                val bitrate = obj.get("bitrate")?.asInt ?: 0
                val contentLength = obj.get("contentLength")?.asString?.toLongOrNull() ?: -1L
                val approxDurationMs = obj.get("approxDurationMs")?.asString?.toLongOrNull() ?: -1L
                val initRange = obj.getAsJsonObject("initRange")
                val indexRange = obj.getAsJsonObject("indexRange")

                fun populateCommonItag(it: org.schabi.newpipe.extractor.services.youtube.ItagItem) {
                    if (!codec.isNullOrBlank()) it.codec = codec
                    if (bitrate > 0) it.bitrate = bitrate
                    if (contentLength > 0) it.contentLength = contentLength
                    if (approxDurationMs > 0) it.approxDurationMs = approxDurationMs
                    initRange?.get("start")?.asString?.toIntOrNull()?.let { s -> it.initStart = s }
                    initRange?.get("end")?.asString?.toIntOrNull()?.let { e -> it.initEnd = e }
                    indexRange?.get("start")?.asString?.toIntOrNull()?.let { s -> it.indexStart = s }
                    indexRange?.get("end")?.asString?.toIntOrNull()?.let { e -> it.indexEnd = e }
                }

                if (baseMime.startsWith("video/")) {
                    val height = obj.get("height")?.asInt ?: 0
                    val resolution = obj.get("qualityLabel")?.asString?.takeIf { it.isNotBlank() }
                        ?: if (height > 0) "${height}p" else ""
                    val stream = org.schabi.newpipe.extractor.stream.VideoStream.Builder()
                        .setId(itag.toString())
                        .setContent(streamUrl, true)
                        .setMediaFormat(mediaFormat)
                        .setDeliveryMethod(org.schabi.newpipe.extractor.stream.DeliveryMethod.PROGRESSIVE_HTTP)
                        .setIsVideoOnly(!isMuxed)
                        .setResolution(resolution)
                        .apply {
                            itagItem?.let {
                                populateCommonItag(it)
                                if (height > 0) it.height = height
                                obj.get("width")?.asInt?.let { w -> it.width = w }
                                obj.get("fps")?.asInt?.let { f -> it.fps = f }
                                setItagItem(it)
                            }
                        }
                        .build()
                    if (isMuxed) videoStreams.add(stream) else videoOnlyStreams.add(stream)
                } else if (baseMime.startsWith("audio/")) {
                    val avgBitrate = (obj.get("averageBitrate")?.asInt ?: bitrate) / 1000
                    val audioTrack = obj.getAsJsonObject("audioTrack")
                    val trackId = audioTrack?.get("id")?.asString
                    val trackName = audioTrack?.get("displayName")?.asString
                    val audioFormat = if (baseMime.equals("audio/mp4", ignoreCase = true)) {
                        org.schabi.newpipe.extractor.MediaFormat.M4A
                    } else mediaFormat
                    val stream = org.schabi.newpipe.extractor.stream.AudioStream.Builder()
                        .setId(itag.toString())
                        .setContent(streamUrl, true)
                        .setMediaFormat(audioFormat)
                        .setDeliveryMethod(org.schabi.newpipe.extractor.stream.DeliveryMethod.PROGRESSIVE_HTTP)
                        .setAverageBitrate(avgBitrate)
                        .apply {
                            if (!trackId.isNullOrBlank()) setAudioTrackId(trackId)
                            if (!trackName.isNullOrBlank()) setAudioTrackName(trackName)
                            if (audioTrack?.get("audioIsDefault")?.asBoolean == true) {
                                setAudioTrackType(org.schabi.newpipe.extractor.stream.AudioTrackType.ORIGINAL)
                            }
                            itagItem?.let {
                                populateCommonItag(it)
                                obj.get("audioSampleRate")?.asString?.toIntOrNull()?.let { sr -> it.sampleRate = sr }
                                obj.get("audioChannels")?.asInt?.let { ch -> it.audioChannels = ch }
                                setItagItem(it)
                            }
                        }
                        .build()
                    audioStreams.add(stream)
                }
            }

            streamingData.getAsJsonArray("formats")?.forEach { el ->
                if (el.isJsonObject) parseFormat(el.asJsonObject, isMuxed = true)
            }
            streamingData.getAsJsonArray("adaptiveFormats")?.forEach { el ->
                if (el.isJsonObject) parseFormat(el.asJsonObject, isMuxed = false)
            }

            val hlsUrl = streamingData.get("hlsManifestUrl")?.asString?.takeIf { it.isNotBlank() }
            if (videoStreams.isEmpty() && videoOnlyStreams.isEmpty() && audioStreams.isEmpty() && hlsUrl == null) {
                return null
            }

            val watchUrl = "https://www.youtube.com/watch?v=$videoId"
            val title = videoDetails?.get("title")?.asString ?: ""
            val info = StreamInfo(
                serviceId,
                watchUrl,
                watchUrl,
                if (isLive) StreamType.LIVE_STREAM else StreamType.VIDEO_STREAM,
                videoId,
                title,
                0
            )
            info.setVideoStreams(videoStreams)
            info.setVideoOnlyStreams(videoOnlyStreams)
            info.setAudioStreams(audioStreams)
            // Only attach hlsUrl for live streams or when no adaptive/muxed streams exist;
            // otherwise VideoPlaybackResolver treats VOD videos as live HLS streams.
            if (isLive || (videoStreams.isEmpty() && videoOnlyStreams.isEmpty() && audioStreams.isEmpty())) {
                hlsUrl?.let { info.setHlsUrl(it) }
            }
            info.setDuration(videoDetails?.get("lengthSeconds")?.asString?.toLongOrNull() ?: 0L)
            info.setViewCount(videoDetails?.get("viewCount")?.asString?.toLongOrNull() ?: -1L)
            info.setUploaderName(videoDetails?.get("author")?.asString ?: "")
            videoDetails?.get("channelId")?.asString?.takeIf { it.isNotBlank() }?.let { chId ->
                info.setUploaderUrl("https://www.youtube.com/channel/$chId")
            }
            val descText = videoDetails?.get("shortDescription")?.asString ?: ""
            info.setDescription(
                org.schabi.newpipe.extractor.stream.Description(
                    descText,
                    org.schabi.newpipe.extractor.stream.Description.Type.PLAIN_TEXT
                )
            )
            val thumbs = mutableListOf<org.schabi.newpipe.extractor.Image>()
            videoDetails?.getAsJsonObject("thumbnail")?.getAsJsonArray("thumbnails")?.forEach { el ->
                if (el.isJsonObject) {
                    val t = el.asJsonObject
                    val tUrl = t.get("url")?.asString ?: return@forEach
                    val h = t.get("height")?.asInt ?: -1
                    val w = t.get("width")?.asInt ?: -1
                    val level = when {
                        h >= 720 -> org.schabi.newpipe.extractor.Image.ResolutionLevel.HIGH
                        h >= 360 -> org.schabi.newpipe.extractor.Image.ResolutionLevel.MEDIUM
                        else -> org.schabi.newpipe.extractor.Image.ResolutionLevel.LOW
                    }
                    thumbs.add(org.schabi.newpipe.extractor.Image(tUrl, h, w, level))
                }
            }
            info.setThumbnails(thumbs)
            return info
        }
    }
}