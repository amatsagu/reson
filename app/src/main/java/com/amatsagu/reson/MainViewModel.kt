package com.amatsagu.reson

import android.app.Application
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.amatsagu.reson.core.coroutines.ResonDispatchers
import com.amatsagu.reson.core.network.NetworkMonitor
import com.amatsagu.reson.core.player.AudioPlayerManager
import com.amatsagu.reson.data.ChannelRssClient
import com.amatsagu.reson.data.RssFetchResult
import com.amatsagu.reson.data.SearchSuggestClient
import com.amatsagu.reson.data.local.AvatarManager
import com.amatsagu.reson.data.local.DatabaseManager
import com.amatsagu.reson.data.local.DatabaseStats
import com.amatsagu.reson.data.local.ThemeColor
import com.amatsagu.reson.data.local.UserPreferences
import com.amatsagu.reson.model.Channel
import com.amatsagu.reson.model.ResonTab
import com.amatsagu.reson.model.SearchResultItem
import com.amatsagu.reson.model.Video
import com.yausername.youtubedl_android.YoutubeDL.UpdateChannel
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel as KChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Immutable
data class MainUiState(
    val isAppLoading: Boolean = true,
    @StringRes val loadingStatusRes: Int = R.string.loading_starting_engine,
    val loadingStatusArg: String? = null,

    val selectedTab: ResonTab = ResonTab.Feed,

    val searchQuery: String = "",
    val isSearchActive: Boolean = false,
    val suggestions: List<String> = emptyList(),
    val searchResults: List<SearchResultItem> = emptyList(),
    val isSearching: Boolean = false,
    @StringRes val searchErrorRes: Int? = null,
    val searchErrorArg: String? = null,

    val followedChannels: Set<String> = emptySet(),
    val followedChannelList: List<Channel> = emptyList(),
    val selectedChannelId: String? = null,
    val channelVideos: List<Video> = emptyList(),
    val isSyncingChannels: Boolean = false,

    val continueVideos: List<Video> = emptyList(),
    val feedVideos: List<Video> = emptyList(),
    val lastFeedSyncedAt: Long = 0L,
    val lastChannelsSyncedAt: Long = 0L,

    val historyVideos: List<Video> = emptyList(),
    val downloadedVideos: List<Video> = emptyList(),

    val isFeedRefreshing: Boolean = false,
    val isFeedLoadingMore: Boolean = false,
    val canLoadMoreFeed: Boolean = true,
    val isContinueLoadingMore: Boolean = false,
    val canLoadMoreContinue: Boolean = true,
    val isChannelLoading: Boolean = false,
    val isChannelLoadingMore: Boolean = false,
    val canLoadMoreChannelVideos: Boolean = true,
    val isSearchLoadingMore: Boolean = false,
    val canLoadMoreSearch: Boolean = true,

    val currentPlayingVideo: Video? = null,
    val isPlaying: Boolean = false,
    val isAudioBuffering: Boolean = false,
    val playbackPositionMs: Long = 0L,
    val playbackDurationMs: Long = 0L,
    val playbackProgress: Float = 0f,

    val isOffline: Boolean = false,
    val isRateLimitBlocked: Boolean = false,
    val rateLimitBlockedMessage: String? = null,
    val networkHintMessage: String? = null,
    val playbackErrorMessage: String? = null,
    val isNetworkBannerDismissed: Boolean = false,

    val queuedDownloadIds: Set<String> = emptySet(),
    val downloadingProgressMap: Map<String, Float> = emptyMap(),
) {
    val playerStatusHint: String?
        get() = playbackErrorMessage
            ?: networkHintMessage
            ?: if (isOffline) "No connection • Offline" else null
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val ytDlpManager = YtDlpManager.getInstance(application)
    private val databaseManager = DatabaseManager.getInstance(application)
    val ytDlpState: StateFlow<YtDlpState> = ytDlpManager.state

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    // Internal conflated worker queue for persisting playback progress without allocating coroutines per tick
    private data class ProgressUpdate(val videoId: String, val positionMs: Long, val durationMs: Long)
    private val progressChannel = KChannel<ProgressUpdate>(KChannel.CONFLATED)

    // Strict internal worker tracking: guarantees only 1 active job per task type and cancels stale jobs
    private var suggestJob: Job? = null
    private var searchJob: Job? = null
    private var playJob: Job? = null
    private var playWatchdogJob: Job? = null
    private var channelFilterJob: Job? = null
    private var feedPaginationJob: Job? = null
    private var continuePaginationJob: Job? = null
    private var channelPaginationJob: Job? = null
    private var searchPaginationJob: Job? = null
    private var updateJob: Job? = null
    private var selfRepairJob: Job? = null
    private var syncJob: Job? = null
    private var postSyncJob: Job? = null

    private val channelRssClient = ChannelRssClient()
    private val userPreferences = UserPreferences.getInstance(application)
    val themeColor: StateFlow<ThemeColor> = userPreferences.themeColor
    val showRecommended: StateFlow<Boolean> = userPreferences.showRecommended
    val language: StateFlow<String> = userPreferences.language
    val totalListeningTimeMs: StateFlow<Long> = userPreferences.totalListeningTimeMs

    private val _channelSyncStatus = MutableStateFlow<ChannelSyncStatus>(ChannelSyncStatus.RssHealthy)
    val channelSyncStatus: StateFlow<ChannelSyncStatus> = _channelSyncStatus.asStateFlow()
    val fastSearchStatus: StateFlow<FastSearchStatus> = ytDlpManager.fastSearchStatus

    private val _playbackSpeed = MutableStateFlow(1.0f)
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    private val audioPlayerManager: AudioPlayerManager = AudioPlayerManager(
        context = application,
        initialSpeed = 1.0f,
        onProgressUpdate = { video, positionMs, durationMs ->
            progressChannel.trySend(ProgressUpdate(video.id, positionMs, durationMs))
        },
        onListeningTimeDelta = { deltaMs, sync ->
            userPreferences.addListeningTime(deltaMs, sync)
        },
        onStreamRecoveryRequested = { video, positionMs ->
            addLog("Stream recovery requested for ${video.title} at $positionMs ms")
            ytDlpManager.invalidateStreamCache(video.id)
            val freshResult = ytDlpManager.getAudioStreamUrl(
                videoId = video.id,
                forceRefresh = true,
                priority = TaskPriority.IMMEDIATE,
            )
            if (freshResult is Result.Success) {
                audioPlayerManager.resumeWithFreshUrl(freshResult.data, positionMs)
                addLog("Stream recovered successfully on new connection")
            } else {
                addLog("Stream recovery failed: ${(freshResult as Result.Failure).message}")
            }
        },
    )

    private val _databaseStats = MutableStateFlow<DatabaseStats?>(null)
    val databaseStats: StateFlow<DatabaseStats?> = _databaseStats.asStateFlow()

    // In-memory sequential download queue & active execution
    private val downloadQueueList = mutableListOf<Video>()
    private val activeVideoOperations = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private var activeDownloadJob: Job? = null
    private var activeDownloadVideo: Video? = null

    init {
        addLog("App started. Initializing...")

        _uiState.update {
            it.copy(
                lastFeedSyncedAt = userPreferences.lastFeedSyncTime.value,
                lastChannelsSyncedAt = userPreferences.lastChannelsSyncTime.value
            )
        }

        refreshDatabaseStats()
        viewModelScope.launch {
            NetworkMonitor.getInstance(application).transitions.collect {
                channelRssClient.resetCooldown()
            }
        }
        // Kick off RSS sync immediately without waiting for yt-dlp init/update.
        syncFollowedChannels(force = false)
        viewModelScope.launch(ResonDispatchers.Database) {
            databaseManager.syncDownloadedState()
            databaseManager.deleteShortVideos()
        }

        viewModelScope.launch(ResonDispatchers.Database) {
            for (update in progressChannel) {
                databaseManager.savePlaybackProgress(update.videoId, update.positionMs, update.durationMs, notify = false)
            }
        }

        viewModelScope.launch {
            com.amatsagu.reson.core.network.NetworkMonitor.getInstance(application).networkState.collect { netState ->
                val offline = !netState.isConnected || !netState.isValidated
                _uiState.update { it.copy(isOffline = offline) }
            }
        }

        viewModelScope.launch {
            ytDlpManager.rateLimitStatus.collect { status ->
                when (status) {
                    is RateLimitStatus.Blocked -> {
                        addLog("YouTube persistent block detected: ${status.message}")
                        _uiState.update {
                            it.copy(
                                isRateLimitBlocked = true,
                                rateLimitBlockedMessage = status.message,
                                isNetworkBannerDismissed = false
                            )
                        }
                    }
                    is RateLimitStatus.Throttled -> {
                        addLog("YouTube gentle cooldown active (${status.backoffSeconds}s)")
                        _uiState.update {
                            it.copy(
                                isRateLimitBlocked = false,
                                rateLimitBlockedMessage = null
                            )
                        }
                    }
                    is RateLimitStatus.Normal -> {
                        _uiState.update {
                            it.copy(
                                isRateLimitBlocked = false,
                                rateLimitBlockedMessage = null,
                                isNetworkBannerDismissed = false
                            )
                        }
                    }
                }
            }
        }

        viewModelScope.launch {
            com.amatsagu.reson.core.network.NetworkMonitor.getInstance(application).transitions.collect { transition ->
                when (transition) {
                    is com.amatsagu.reson.core.network.NetworkTransition.Lost -> {
                        addLog("Network connection lost (${transition.lastState.displayName})")
                        _uiState.update { it.copy(isNetworkBannerDismissed = false) }
                    }
                    is com.amatsagu.reson.core.network.NetworkTransition.Switched -> {
                        addLog("Network switched: ${transition.from.displayName} -> ${transition.to.displayName}")
                        _uiState.update { it.copy(isNetworkBannerDismissed = false) }
                    }
                    is com.amatsagu.reson.core.network.NetworkTransition.Restored -> {
                        addLog("Network restored: ${transition.to.displayName}")
                        _uiState.update { it.copy(isNetworkBannerDismissed = false) }
                    }
                }
            }
        }

        viewModelScope.launch {
            databaseManager.observeFollowedChannels().collect { channels ->
                _uiState.update { it.copy(followedChannelList = channels) }
                ensureFollowedChannelAvatars(channels)
            }
        }

        viewModelScope.launch {
            databaseManager.observeFollowedChannelIds().collect { ids ->
                _uiState.update { current ->
                    val updatedSearch = current.searchResults.map { item ->
                        if (item is SearchResultItem.Creator) {
                            SearchResultItem.Creator(item.channel.copy(isFollowed = ids.contains(item.channel.id)))
                        } else item
                    }
                    current.copy(
                        followedChannels = ids,
                        searchResults = updatedSearch
                    )
                }
            }
        }

        viewModelScope.launch {
            databaseManager.observeFeedVideos(limit = PAGE_SIZE).collect { videos ->
                _uiState.update { current ->
                    val continueIds = current.continueVideos.map { it.id }.toSet()
                    val historyIds = current.historyVideos.map { it.id }.toSet()
                    val excluded = continueIds + historyIds
                    val filtered = videos.filterNot { it.id in excluded }
                    current.copy(feedVideos = filtered)
                }
            }
        }

        viewModelScope.launch {
            replenishDiscoveryFeedIfNeeded(force = false)
        }

        viewModelScope.launch {
            databaseManager.observeVideosFromFollowedWithinMonth(limit = PAGE_SIZE).collect { videos ->
                _uiState.update { current ->
                    if (current.selectedChannelId == null) {
                        current.copy(
                            channelVideos = videos,
                            canLoadMoreChannelVideos = videos.size >= PAGE_SIZE
                        )
                    } else {
                        current
                    }
                }
            }
        }

        viewModelScope.launch {
            databaseManager.observeContinueListening().collect { continueVids ->
                _uiState.update { current ->
                    val continueIds = continueVids.map { it.id }.toSet()
                    val historyIds = current.historyVideos.map { it.id }.toSet()
                    val excluded = continueIds + historyIds
                    current.copy(
                        continueVideos = continueVids,
                        feedVideos = current.feedVideos.filterNot { it.id in excluded }
                    )
                }
            }
        }

        viewModelScope.launch {
            databaseManager.observePlaybackHistory().collect { histVids ->
                _uiState.update { current ->
                    val historyIds = histVids.map { it.id }.toSet()
                    val continueIds = current.continueVideos.map { it.id }.toSet()
                    val excluded = continueIds + historyIds
                    current.copy(
                        historyVideos = histVids,
                        feedVideos = current.feedVideos.filterNot { it.id in excluded }
                    )
                }
            }
        }

        viewModelScope.launch {
            databaseManager.observeDownloadedVideos().collect { videos ->
                _uiState.update { it.copy(downloadedVideos = videos) }
            }
        }

        // High-frequency position ticks are isolated to audioPlaybackState to maintain rock-solid 120 FPS
        // on the main screen and avoid unnecessary whole-screen recompositions during scrolling.
        viewModelScope.launch {
            audioPlayerManager.playbackState.collect { playback ->
                _playbackSpeed.value = playback.playbackSpeed
                _uiState.update { current ->
                    if (current.isPlaying != playback.isPlaying ||
                        current.isAudioBuffering != playback.isBuffering ||
                        current.playbackDurationMs != playback.durationMs ||
                        current.playbackErrorMessage != playback.errorMessage
                    ) {
                        current.copy(
                            isPlaying = playback.isPlaying,
                            isAudioBuffering = playback.isBuffering,
                            playbackDurationMs = playback.durationMs,
                            playbackErrorMessage = playback.errorMessage
                        )
                    } else {
                        current
                    }
                }
                if (playback.isPlaying) {
                    playWatchdogJob?.cancel()
                    _uiState.update { it.copy(networkHintMessage = null) }
                }
            }
        }

        // Observe yt-dlp initialization & update
        viewModelScope.launch {
            ytDlpState.collect { state ->
                when (state) {
                    is YtDlpState.Uninitialized -> {
                        _uiState.update {
                            it.copy(
                                loadingStatusRes = R.string.loading_connecting_engine,
                                loadingStatusArg = null
                            )
                        }
                    }
                    is YtDlpState.Initializing -> {
                        _uiState.update {
                            it.copy(
                                loadingStatusRes = R.string.loading_initializing_runtime,
                                loadingStatusArg = null
                            )
                        }
                        addLog("yt-dlp initializing runtime...")
                    }
                    is YtDlpState.Updating -> {
                        _uiState.update {
                            it.copy(
                                loadingStatusRes = R.string.loading_updating_upstream,
                                loadingStatusArg = null
                            )
                        }
                        addLog("yt-dlp updating to latest upstream release...")
                    }
                    is YtDlpState.Ready -> {
                        addLog("yt-dlp is ready (version: ${state.version})")
                        _uiState.update {
                            it.copy(
                                loadingStatusRes = R.string.status_ready,
                                loadingStatusArg = state.version
                            )
                        }
                        delay(600)
                        _uiState.update { it.copy(isAppLoading = false) }
                        syncFollowedChannels()
                    }
                    is YtDlpState.Error -> {
                        addLog("yt-dlp error: ${state.message}")
                        _uiState.update {
                            it.copy(
                                loadingStatusRes = R.string.status_offline_mode,
                                loadingStatusArg = state.message,
                                isAppLoading = false
                            )
                        }
                    }
                }
            }
        }
    }

    fun bypassLoading() {
        addLog("User bypassed startup loading (continuing offline)")
        _uiState.update { it.copy(isAppLoading = false) }
    }

    fun selectTab(tab: ResonTab) {
        _uiState.update { it.copy(selectedTab = tab) }
        if (tab == ResonTab.Settings) {
            refreshDatabaseStats()
        }
    }

    fun openSearch() {
        _uiState.update { it.copy(isSearchActive = true) }
    }

    fun closeSearch() {
        _uiState.update {
            it.copy(
                isSearchActive = false,
                suggestions = emptyList(),
                searchErrorRes = null,
                searchErrorArg = null
            )
        }
    }

    fun onSearchQueryChange(newQuery: String) {
        val queryChanged = newQuery != _uiState.value.searchQuery
        _uiState.update {
            it.copy(
                searchQuery = newQuery,
                searchResults = if (queryChanged) emptyList() else it.searchResults,
                canLoadMoreSearch = !queryChanged && it.canLoadMoreSearch,
                isSearchLoadingMore = !queryChanged && it.isSearchLoadingMore,
                searchErrorRes = null,
                searchErrorArg = null
            )
        }

        suggestJob?.cancel()
        if (newQuery.trim().length >= 2) {
            suggestJob = viewModelScope.launch {
                delay(250.milliseconds)
                val suggestions = SearchSuggestClient.getSuggestions(newQuery)
                _uiState.update { it.copy(suggestions = suggestions) }
            }
        } else {
            _uiState.update { it.copy(suggestions = emptyList()) }
        }
    }

    fun executeSearch(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return

        suggestJob?.cancel()
        searchJob?.cancel()
        _uiState.update {
            it.copy(
                searchQuery = trimmed,
                isSearching = true,
                isSearchLoadingMore = false,
                canLoadMoreSearch = true,
                suggestions = emptyList(),
                searchErrorRes = null,
                searchErrorArg = null
            )
        }

        addLog("Executing unified search for: '$trimmed'...")

        searchJob = viewModelScope.launch(ResonDispatchers.Network) {
            val videoDeferred = async { ytDlpManager.searchContent(trimmed, maxResults = 30) }
            val channelDeferred = async { ytDlpManager.searchChannels(trimmed, maxResults = 8) }

            val videoResult = videoDeferred.await()
            val channelResult = channelDeferred.await()

            when (videoResult) {
                is Result.Success -> {
                    val rawVideos = videoResult.data
                    val rawChannels = ((channelResult as? Result.Success)?.data ?: emptyList()).toMutableList()

                    val existingChannelIds = rawChannels.map { it.id }.toMutableSet()
                    for (v in rawVideos) {
                        if (v.channelId.isNotBlank() && !existingChannelIds.contains(v.channelId) && v.channelTitle.isNotBlank()) {
                            val sim = YtDlpManager.calculateSimilarity(trimmed, v.channelTitle, "")
                            if (sim >= 0.60) {
                                existingChannelIds.add(v.channelId)
                                val matched = rawChannels.find { it.title.equals(v.channelTitle, ignoreCase = true) }
                                rawChannels.add(
                                    Channel(
                                        id = v.channelId,
                                        title = v.channelTitle,
                                        handle = matched?.handle.orEmpty(),
                                        avatarUrl = matched?.avatarUrl.orEmpty(),
                                        subscriberCount = matched?.subscriberCount ?: 0L,
                                        subscriberCountText = matched?.subscriberCountText.orEmpty()
                                    )
                                )
                            }
                        }
                    }

                    val followed = _uiState.value.followedChannels
                    val followedChannelsList = databaseManager.getFollowedChannels()
                    val followedTitles = followedChannelsList.map { it.title.lowercase().trim() }.toSet()

                    // Filter out random channels and rank by similarity, subs & activity on Default dispatcher
                    val (filteredChannels, mergedResults) = withContext(ResonDispatchers.Computation) {
                        val filtered = YtDlpManager.filterAndRankChannels(
                            query = trimmed,
                            channels = rawChannels,
                            videos = rawVideos,
                            followedIds = followed
                        ).map { ch ->
                            ch.copy(isFollowed = followed.contains(ch.id))
                        }

                        val merged = YtDlpManager.mergeSearchResults(
                            videos = rawVideos,
                            channels = filtered,
                            maxTotal = 30,
                            followedChannelIds = followed,
                            followedChannelTitles = followedTitles
                        )
                        filtered to merged
                    }

                    addLog("Search completed. Found ${rawVideos.size} videos and ${filteredChannels.size} matching channels.")
                    _uiState.update {
                        it.copy(
                            isSearching = false,
                            searchResults = mergedResults,
                            searchErrorRes = if (mergedResults.isEmpty()) R.string.search_no_results else null,
                            searchErrorArg = if (mergedResults.isEmpty()) trimmed else null
                        )
                    }
                }
                is Result.Failure -> {
                    addLog("Search failed: ${videoResult.message}")
                    _uiState.update {
                        it.copy(
                            isSearching = false,
                            searchErrorRes = R.string.search_failed,
                            searchErrorArg = videoResult.message
                        )
                    }
                }
            }
        }
    }

    /**
     * Filters the channels section:
     * - When channelId is null (All channels): shows all videos from all followed channels within the last 1 month, ordered by release date.
     * - When channelId is specified: shows all videos from that specific channel with full infinite scroll catalog.
     */
    fun selectChannelFilter(channelId: String?) {
        _uiState.update {
            it.copy(
                selectedChannelId = channelId,
                canLoadMoreChannelVideos = true,
                isChannelLoadingMore = false,
                isChannelLoading = true
            )
        }
        channelFilterJob?.cancel()
        channelFilterJob = viewModelScope.launch(ResonDispatchers.Database) {
            try {
                val videos = if (channelId == null) {
                    val list = databaseManager.getVideosFromFollowedWithinMonth(limit = PAGE_SIZE, offset = 0)
                    if (list.isEmpty() && !_uiState.value.isSyncingChannels) {
                        syncFollowedChannels(force = false)
                    }
                    list
                } else {
                    val cached = databaseManager.getVideosForChannel(channelId, limit = PAGE_SIZE, offset = 0)
                    val needsDurationEnrichment = cached.isNotEmpty() && cached.any { it.durationText.isBlank() || it.durationSeconds <= 60 }
                    if (cached.size < PAGE_SIZE || needsDurationEnrichment) {
                        val ch = _uiState.value.followedChannelList.find { it.id == channelId }
                            ?: databaseManager.getFollowedChannels().find { it.id == channelId }
                        val result = withContext(ResonDispatchers.Network) {
                            ytDlpManager.fetchChannelVideos(
                                channelId = channelId,
                                handle = ch?.handle.orEmpty(),
                                channelTitle = ch?.title.orEmpty(),
                                startIndex = 1,
                                maxResults = PAGE_SIZE,
                                onAvatarExtracted = { avatarUrl ->
                                    if (ch?.avatarBase64.isNullOrBlank()) {
                                        viewModelScope.launch {
                                            val base64 = AvatarManager.downloadAvatarAsBase64(avatarUrl)
                                            if (!base64.isNullOrBlank()) {
                                                databaseManager.updateChannelAvatarUrlAndBase64(channelId, avatarUrl, base64)
                                            }
                                        }
                                    }
                                }
                            )
                        }
                        if ((result is Result.Success) && result.data.isNotEmpty()) {
                            databaseManager.upsertVideos(result.data, defaultChannelId = channelId)
                            databaseManager.getVideosForChannel(channelId, limit = PAGE_SIZE, offset = 0)
                        } else {
                            cached
                        }
                    } else {
                        cached
                    }
                }
                val cleanVideos = videos.filterNot { YtDlpManager.isShortVideo(it) }
                val canLoadMore = if (channelId == null) {
                    cleanVideos.size >= PAGE_SIZE
                } else {
                    cleanVideos.isNotEmpty()
                }
                _uiState.update { it.copy(channelVideos = cleanVideos, canLoadMoreChannelVideos = canLoadMore) }
            } finally {
                _uiState.update { it.copy(isChannelLoading = false) }
            }
        }
    }

    fun refreshFeed() {
        if (_uiState.value.isFeedRefreshing) return
        viewModelScope.launch {
            _uiState.update { it.copy(isFeedRefreshing = true) }
            if (showRecommended.value) {
                replenishDiscoveryFeedIfNeeded(force = true)
            }
            val continueIds = _uiState.value.continueVideos.map { it.id }.toSet()
            val historyIds = _uiState.value.historyVideos.map { it.id }.toSet()
            val freshFeed = databaseManager.getFeedVideos(
                limit = PAGE_SIZE,
                offset = 0,
                excludeIds = continueIds + historyIds
            ).filterNot { YtDlpManager.isShortVideo(it) }
            val now = System.currentTimeMillis()
            userPreferences.updateLastFeedSyncTime(now)
            _uiState.update {
                it.copy(
                    feedVideos = freshFeed,
                    isFeedRefreshing = false,
                    canLoadMoreFeed = freshFeed.size >= PAGE_SIZE,
                    lastFeedSyncedAt = now
                )
            }
        }
    }

    fun loadMoreFeedVideos() {
        val state = _uiState.value
        if (state.isFeedLoadingMore || !state.canLoadMoreFeed || state.feedVideos.isEmpty() || feedPaginationJob?.isActive == true) return

        feedPaginationJob = viewModelScope.launch(ResonDispatchers.Database) {
            _uiState.update { it.copy(isFeedLoadingMore = true) }
            val currentFeedIds = _uiState.value.feedVideos.map { it.id }.toSet()
            val continueIds = _uiState.value.continueVideos.map { it.id }.toSet()
            val historyIds = _uiState.value.historyVideos.map { it.id }.toSet()
            val excludeIds = currentFeedIds + continueIds + historyIds

            var nextBatch = databaseManager.getFeedVideos(limit = PAGE_SIZE, offset = currentFeedIds.size, excludeIds = excludeIds)

            if (nextBatch.size < PAGE_SIZE) {
                replenishDiscoveryFeedIfNeeded(force = true)
                nextBatch = databaseManager.getFeedVideos(limit = PAGE_SIZE, offset = currentFeedIds.size, excludeIds = excludeIds)
            }

            _uiState.update { current ->
                val existingIds = current.feedVideos.map { it.id }.toSet()
                val newUnique = nextBatch.filter {
                    !existingIds.contains(it.id) && !continueIds.contains(it.id) && !historyIds.contains(it.id) && !YtDlpManager.isShortVideo(it)
                }
                current.copy(
                    feedVideos = current.feedVideos + newUnique,
                    isFeedLoadingMore = false,
                    canLoadMoreFeed = newUnique.isNotEmpty()
                )
            }
        }
    }

    fun loadMoreContinueVideos() {
        val state = _uiState.value
        if (state.isContinueLoadingMore || !state.canLoadMoreContinue || state.continueVideos.isEmpty() || (continuePaginationJob?.isActive == true)) return

        continuePaginationJob = viewModelScope.launch(ResonDispatchers.Database) {
            _uiState.update { it.copy(isContinueLoadingMore = true) }
            val currentOffset = _uiState.value.continueVideos.size
            val nextBatch = databaseManager.getContinueListeningVideos(limit = 10, offset = currentOffset)

            _uiState.update { current ->
                val existingIds = current.continueVideos.asSequence().map { it.id }.toSet()
                val newUnique = nextBatch.filter { !existingIds.contains(it.id) }
                val updatedContinue = current.continueVideos + newUnique
                val continueIds = updatedContinue.asSequence().map { it.id }.toSet()

                current.copy(
                    continueVideos = updatedContinue,
                    feedVideos = current.feedVideos.filterNot { it.id in continueIds },
                    isContinueLoadingMore = false,
                    canLoadMoreContinue = nextBatch.size >= 10
                )
            }
        }
    }

    fun loadMoreChannelVideos() {
        val state = _uiState.value
        if (state.isChannelLoadingMore || !state.canLoadMoreChannelVideos || state.channelVideos.isEmpty() || channelPaginationJob?.isActive == true) return

        channelPaginationJob = viewModelScope.launch(ResonDispatchers.Database) {
            _uiState.update { it.copy(isChannelLoadingMore = true) }
            val currentOffset = _uiState.value.channelVideos.size
            val selectedId = _uiState.value.selectedChannelId

            val nextBatch = if (selectedId == null) {
                databaseManager.getVideosFromFollowedWithinMonth(limit = PAGE_SIZE, offset = currentOffset)
            } else {
                var localBatch = databaseManager.getVideosForChannel(selectedId, limit = PAGE_SIZE, offset = currentOffset)
                if (localBatch.isEmpty()) {
                    val ch = _uiState.value.followedChannelList.find { it.id == selectedId }
                        ?: databaseManager.getFollowedChannels().find { it.id == selectedId }
                    val result = withContext(ResonDispatchers.Network) {
                        ytDlpManager.fetchChannelVideos(
                            channelId = selectedId,
                            handle = ch?.handle.orEmpty(),
                            channelTitle = ch?.title.orEmpty(),
                            startIndex = currentOffset + 1,
                            maxResults = PAGE_SIZE
                        )
                    }
                    if (result is Result.Success && result.data.isNotEmpty()) {
                        databaseManager.upsertVideos(result.data, defaultChannelId = selectedId)
                        localBatch = databaseManager.getVideosForChannel(selectedId, limit = PAGE_SIZE, offset = currentOffset)
                        localBatch.ifEmpty { result.data }
                    } else {
                        emptyList()
                    }
                } else {
                    localBatch
                }
            }

            _uiState.update { current ->
                val existingIds = current.channelVideos.asSequence().map { it.id }.toSet()
                val newUnique = nextBatch.filter { !existingIds.contains(it.id) && !YtDlpManager.isShortVideo(it) }
                current.copy(
                    channelVideos = current.channelVideos + newUnique,
                    isChannelLoadingMore = false,
                    canLoadMoreChannelVideos = nextBatch.size >= PAGE_SIZE
                )
            }
        }
    }

    fun loadMoreSearchResults() {
        val state = _uiState.value
        if (state.isSearchLoadingMore || !state.canLoadMoreSearch || state.isSearching || state.searchQuery.isBlank() || searchPaginationJob?.isActive == true) return

        searchPaginationJob = viewModelScope.launch(ResonDispatchers.Network) {
            _uiState.update { it.copy(isSearchLoadingMore = true) }
            val currentVideoCount = _uiState.value.searchResults.count { it is SearchResultItem.Video }
            val nextStartIndex = currentVideoCount + 1

            val result = ytDlpManager.searchContent(
                query = state.searchQuery,
                maxResults = PAGE_SIZE,
                startIndex = nextStartIndex
            )

            when (result) {
                is Result.Success -> {
                    val newVideos = result.data
                    _uiState.update { current ->
                        val existingIds = current.searchResults.map { it.id }.toSet()
                        val followed = current.followedChannels
                        val cleanVideos = newVideos.filterNot { 
                            existingIds.contains("video_${it.id}") || YtDlpManager.isShortVideo(it) 
                        }
                        val (unbiasedVideos, biasedVideos) = cleanVideos.partition { v ->
                            val isFollowed = followed.contains(v.channelId)
                            isFollowed || !YtDlpManager.hasNewsOrAmericaBias(v.title, v.channelTitle)
                        }
                        val newUniqueItems = (unbiasedVideos + biasedVideos).map { SearchResultItem.Video(it) }

                        current.copy(
                            searchResults = current.searchResults + newUniqueItems,
                            isSearchLoadingMore = false,
                            canLoadMoreSearch = newVideos.size >= PAGE_SIZE
                        )
                    }
                }
                is Result.Failure -> {
                    _uiState.update {
                        it.copy(
                            isSearchLoadingMore = false,
                            canLoadMoreSearch = false
                        )
                    }
                }
            }
        }
    }

    /**
     * Toggles follow/unfollow status for a creator channel.
     * Persisted in SQLite with background avatar caching and recent uploads sync.
     */
    fun toggleFollowChannel(channel: Channel) {
        val isCurrentlyFollowed = _uiState.value.followedChannels.contains(channel.id)

        // Optimistically update search results immediately for instant UI feedback
        _uiState.update { current ->
            val updatedSearchResults = current.searchResults.map { item ->
                if (item is SearchResultItem.Creator && (item.channel.id == channel.id)) {
                    SearchResultItem.Creator(item.channel.copy(isFollowed = !isCurrentlyFollowed))
                } else {
                    item
                }
            }
            current.copy(searchResults = updatedSearchResults)
        }

        viewModelScope.launch {
            if (isCurrentlyFollowed) {
                addLog("Unfollowing channel: ${channel.title}")
                databaseManager.unfollowChannel(channel.id)
                if (_uiState.value.selectedChannelId == channel.id) {
                    selectChannelFilter(null)
                }
            } else {
                addLog("Following channel: ${channel.title}")
                val followTimestamp = System.currentTimeMillis()
                databaseManager.followChannel(channel.copy(isFollowed = true, followedAt = followTimestamp))
                syncChannelInBackground(channel)
            }
        }
    }

    /**
     * Idempotently unfollows a creator channel so hold-to-unfollow can never accidentally re-follow.
     */
    fun unfollowChannel(channel: Channel) {
        if (!_uiState.value.followedChannels.contains(channel.id)) return

        _uiState.update { current ->
            val updatedSearchResults = current.searchResults.map { item ->
                if (item is SearchResultItem.Creator && item.channel.id == channel.id) {
                    SearchResultItem.Creator(item.channel.copy(isFollowed = false))
                } else {
                    item
                }
            }
            current.copy(searchResults = updatedSearchResults)
        }

        viewModelScope.launch {
            addLog("Unfollowing channel: ${channel.title}")
            databaseManager.unfollowChannel(channel.id)
            if (_uiState.value.selectedChannelId == channel.id) {
                selectChannelFilter(null)
            }
        }
    }

    private var avatarSyncJob: Job? = null

    private fun ensureFollowedChannelAvatars(channels: List<Channel>) {
        val missing = channels.filter { it.avatarBase64.isBlank() }
        if (missing.isEmpty() || avatarSyncJob?.isActive == true) return

        avatarSyncJob = viewModelScope.launch(ResonDispatchers.Network) {
            for (ch in missing) {
                if (!isActive) break

                if (ch.avatarUrl.isNotBlank()) {
                    val base64 = AvatarManager.downloadAvatarAsBase64(ch.avatarUrl)
                    if (!base64.isNullOrBlank()) {
                        databaseManager.updateChannelAvatarBase64(ch.id, base64)
                        continue
                    }
                }

                val webAvatarUrl = AvatarManager.fetchChannelAvatarUrl(ch.id, ch.handle)
                if (!webAvatarUrl.isNullOrBlank()) {
                    val base64 = AvatarManager.downloadAvatarAsBase64(webAvatarUrl)
                    if (!base64.isNullOrBlank()) {
                        databaseManager.updateChannelAvatarUrlAndBase64(ch.id, webAvatarUrl, base64)
                        continue
                    }
                }

                val ytdlAvatarUrl = ytDlpManager.fetchChannelAvatarOnly(ch.id, ch.handle)
                if (!ytdlAvatarUrl.isNullOrBlank()) {
                    val base64 = AvatarManager.downloadAvatarAsBase64(ytdlAvatarUrl)
                    if (!base64.isNullOrBlank()) {
                        databaseManager.updateChannelAvatarUrlAndBase64(ch.id, ytdlAvatarUrl, base64)
                    }
                }
            }
        }
    }

    private fun syncChannelInBackground(channel: Channel) {
        viewModelScope.launch {
            var hasAvatar = channel.avatarBase64.isNotBlank()

            if (!hasAvatar && channel.avatarUrl.isNotBlank()) {
                val base64 = AvatarManager.downloadAvatarAsBase64(channel.avatarUrl)
                if (!base64.isNullOrBlank()) {
                    databaseManager.updateChannelAvatarBase64(channel.id, base64)
                    hasAvatar = true
                    addLog("Cached offline avatar for ${channel.title}")
                }
            }

            val result = ytDlpManager.fetchChannelVideos(
                channelId = channel.id,
                handle = channel.handle,
                channelTitle = channel.title,
                maxResults = 20,
                onAvatarExtracted = { avatarUrl ->
                    if (!hasAvatar) {
                        viewModelScope.launch {
                            val base64 = AvatarManager.downloadAvatarAsBase64(avatarUrl)
                            if (!base64.isNullOrBlank()) {
                                databaseManager.updateChannelAvatarUrlAndBase64(channel.id, avatarUrl, base64)
                                hasAvatar = true
                                addLog("Cached offline avatar from feed for ${channel.title}")
                            }
                        }
                    }
                }
            )
            when (result) {
                is Result.Success -> {
                    if (result.data.isNotEmpty()) {
                        databaseManager.upsertVideos(result.data, defaultChannelId = channel.id)
                        addLog("Synced ${result.data.size} uploads for ${channel.title}")
                    }
                }
                is Result.Failure -> {
                    addLog("Could not fetch uploads for ${channel.title}: ${result.message}")
                }
            }

            if (!hasAvatar) {
                val webUrl = AvatarManager.fetchChannelAvatarUrl(channel.id, channel.handle)
                if (!webUrl.isNullOrBlank()) {
                    val base64 = AvatarManager.downloadAvatarAsBase64(webUrl)
                    if (!base64.isNullOrBlank()) {
                        databaseManager.updateChannelAvatarUrlAndBase64(channel.id, webUrl, base64)
                        hasAvatar = true
                        addLog("Cached avatar via web fallback for ${channel.title}")
                    }
                }
                if (!hasAvatar) {
                    val ytdlUrl = ytDlpManager.fetchChannelAvatarOnly(channel.id, channel.handle)
                    if (!ytdlUrl.isNullOrBlank()) {
                        val base64 = AvatarManager.downloadAvatarAsBase64(ytdlUrl)
                        if (!base64.isNullOrBlank()) {
                            databaseManager.updateChannelAvatarUrlAndBase64(channel.id, ytdlUrl, base64)
                            addLog("Cached avatar via yt-dlp fallback for ${channel.title}")
                        }
                    }
                }
            }
        }
    }

    fun syncFollowedChannels(force: Boolean = false) {
        if (_uiState.value.isSyncingChannels) return

        syncJob = viewModelScope.launch {
            val channels = databaseManager.getFollowedChannels()
            if (channels.isEmpty()) return@launch

            val now = System.currentTimeMillis()
            val latestByChannel = databaseManager.getLatestReleaseTimestampByChannel()

            val channelsToSync = if (force) {
                channels
            } else {
                channels.filter { ch ->
                    val ttlMillis = ChannelRssClient.computeAdaptiveSyncTtlMs(
                        latestReleaseTimestampSec = latestByChannel[ch.id] ?: 0L,
                        nowMs = now,
                        rssFailCount = ch.rssFailCount,
                    )
                    (now - ch.lastSyncAt) > ttlMillis
                }
            }

            if (channelsToSync.isEmpty()) {
                addLog("All ${channels.size} followed channels are fresh within adaptive TTL. Skipping network sync.")
                return@launch
            }

            _uiState.update { it.copy(isSyncingChannels = true) }
            val syncStartMs = android.os.SystemClock.elapsedRealtime()
            addLog("Checking updates for ${channelsToSync.size}/${channels.size} followed channels (RSS-first)...")

            databaseManager.deleteShortVideos()

            val channelsNeedingEnrichment = mutableListOf<Pair<Channel, List<Video>>>()
            val channelsNeedingYtDlpFallback = mutableListOf<Channel>()
            var notModifiedCount = 0
            var newVideosFound = 0
            var rateLimitedCount = 0

            // Tier 1: fast parallel Atom RSS check across 8 lightweight HTTP workers.
            val rssSemaphore = Semaphore(8)
            val rssOutcomes = withContext(ResonDispatchers.Rss) {
                coroutineScope {
                    channelsToSync.map { ch ->
                        async {
                            rssSemaphore.withPermit {
                                if (!isActive) return@withPermit null
                                delay(Random.nextLong(15L, 45L))
                                ch to channelRssClient.fetchLatestVideos(ch, forceRetryRss = force)
                            }
                        }
                    }.awaitAll().filterNotNull()
                }
            }

            for ((ch, rssResult) in rssOutcomes) {
                val syncTime = System.currentTimeMillis()
                when (rssResult) {
                    is RssFetchResult.NotModified -> {
                        notModifiedCount++
                        databaseManager.updateChannelRssState(
                            channelId = ch.id,
                            etag = rssResult.etag,
                            lastModified = rssResult.lastModified,
                            source = rssResult.source,
                            failCount = 0,
                            lastSyncAt = syncTime,
                        )
                    }
                    is RssFetchResult.Success -> {
                        databaseManager.updateChannelRssState(
                            channelId = ch.id,
                            etag = rssResult.etag,
                            lastModified = rssResult.lastModified,
                            source = rssResult.source,
                            failCount = 0,
                            lastSyncAt = syncTime,
                        )
                        if (rssResult.videos.isNotEmpty()) {
                            val existingIds = databaseManager.getExistingVideoIds(rssResult.videos.map { it.id })
                            val unseen = rssResult.videos.filterNot { it.id in existingIds }
                            if (unseen.isNotEmpty()) {
                                // Persist unseen RSS uploads immediately so the feed updates in <5s.
                                databaseManager.upsertVideos(unseen, defaultChannelId = ch.id)
                                newVideosFound += unseen.size
                                channelsNeedingEnrichment.add(ch to unseen)
                            }
                        }
                    }
                    is RssFetchResult.FallbackToYtDlp -> {
                        val nextSource = if (rssResult.markChannelAsYtDlp) {
                            ChannelRssClient.SOURCE_YTDLP
                        } else {
                            ch.rssSource
                        }
                        databaseManager.updateChannelRssState(
                            channelId = ch.id,
                            etag = ch.rssEtag,
                            lastModified = ch.rssLastModified,
                            source = nextSource,
                            failCount = ch.rssFailCount + 1,
                            lastSyncAt = ch.lastSyncAt,
                        )
                        channelsNeedingYtDlpFallback.add(ch)
                    }
                    is RssFetchResult.RateLimited -> {
                        rateLimitedCount++
                    }
                }
            }

            val rssElapsedMs = android.os.SystemClock.elapsedRealtime() - syncStartMs
            _channelSyncStatus.value = when {
                rateLimitedCount > 0 -> ChannelSyncStatus.RateLimited
                channelsNeedingYtDlpFallback.isNotEmpty() -> ChannelSyncStatus.FallingBack(channelsNeedingYtDlpFallback.size)
                else -> ChannelSyncStatus.RssHealthy
            }
            addLog(
                "RSS pass done in ${rssElapsedMs}ms: $notModifiedCount unchanged, $newVideosFound new across " +
                    "${channelsNeedingEnrichment.size} channels, ${channelsNeedingYtDlpFallback.size} yt-dlp fallback" +
                    if (rateLimitedCount > 0) ", $rateLimitedCount rate-limited" else ""
            )

            val finishedTime = System.currentTimeMillis()
            userPreferences.updateLastChannelsSyncTime(finishedTime)
            userPreferences.updateLastFeedSyncTime(finishedTime)

            _uiState.update {
                it.copy(
                    isSyncingChannels = false,
                    lastChannelsSyncedAt = finishedTime,
                    lastFeedSyncedAt = finishedTime
                )
            }
            val totalElapsedMs = android.os.SystemClock.elapsedRealtime() - syncStartMs
            addLog("Channels sync completed for ${channelsToSync.size} channels in ${totalElapsedMs}ms.")

            // Tier 2 enrichment, RSS fallbacks, discovery, and missing avatars run non-blocking after sync completes.
            schedulePostSyncWork(
                allChannels = channels,
                channelsNeedingEnrichment = channelsNeedingEnrichment,
                channelsNeedingYtDlpFallback = channelsNeedingYtDlpFallback,
                force = force,
            )
        }
    }

    private fun schedulePostSyncWork(
        allChannels: List<Channel>,
        channelsNeedingEnrichment: List<Pair<Channel, List<Video>>>,
        channelsNeedingYtDlpFallback: List<Channel>,
        force: Boolean,
    ) {
        val hasYtDlpWork = channelsNeedingEnrichment.isNotEmpty() || channelsNeedingYtDlpFallback.isNotEmpty()
        if (postSyncJob?.isActive == true && !force && !hasYtDlpWork) return
        postSyncJob?.cancel()
        postSyncJob = viewModelScope.launch(ResonDispatchers.Network) {
            if (hasYtDlpWork) {
                val readyState = ytDlpState.first { it is YtDlpState.Ready || it is YtDlpState.Error }
                if (readyState is YtDlpState.Ready) {
                    // Use --flat-playlist per channel (no QuickJS watch?v= solving) to enrich durations & drop shorts.
                    for ((ch, unseenVideos) in channelsNeedingEnrichment) {
                        if (!isActive) break
                        val maxFetch = (unseenVideos.size + 4).coerceIn(5, 20)
                        val ytResult = ytDlpManager.fetchChannelVideos(
                            channelId = ch.id,
                            handle = ch.handle,
                            channelTitle = ch.title,
                            maxResults = maxFetch,
                            priority = TaskPriority.BACKGROUND,
                        )
                        if (ytResult is Result.Success && ytResult.data.isNotEmpty()) {
                            databaseManager.upsertVideos(ytResult.data, defaultChannelId = ch.id)
                        }
                    }

                    for (ch in channelsNeedingYtDlpFallback) {
                        if (!isActive) break
                        val ytResult = ytDlpManager.fetchChannelVideos(
                            channelId = ch.id,
                            handle = ch.handle,
                            channelTitle = ch.title,
                            maxResults = 20,
                            priority = TaskPriority.BACKGROUND,
                            onAvatarExtracted = { avatarUrl ->
                                if (ch.avatarBase64.isBlank()) {
                                    viewModelScope.launch {
                                        val base64 = AvatarManager.downloadAvatarAsBase64(avatarUrl)
                                        if (!base64.isNullOrBlank()) {
                                            databaseManager.updateChannelAvatarUrlAndBase64(ch.id, avatarUrl, base64)
                                        }
                                    }
                                }
                            }
                        )
                        if (ytResult is Result.Success && ytResult.data.isNotEmpty()) {
                            databaseManager.upsertVideos(ytResult.data, defaultChannelId = ch.id)
                        }
                        databaseManager.updateChannelLastSyncTime(ch.id, System.currentTimeMillis())
                    }

                    if (channelsNeedingEnrichment.isNotEmpty() || channelsNeedingYtDlpFallback.isNotEmpty()) {
                        databaseManager.deleteShortVideos()
                        addLog("Background metadata enrichment finished.")
                    }
                }
            }

            if (showRecommended.value) {
                replenishDiscoveryFeedIfNeeded(force = force)
            }

            val missingAvatars = allChannels.filter { it.avatarBase64.isBlank() }
            for (ch in missingAvatars) {
                if (!isActive) break
                val currentCh = databaseManager.getFollowedChannels().find { it.id == ch.id }
                if (currentCh != null && currentCh.avatarBase64.isNotBlank()) continue
                val avatarUrl = ch.avatarUrl.ifBlank {
                    AvatarManager.fetchChannelAvatarUrl(ch.id, ch.handle)
                } ?: ytDlpManager.fetchChannelAvatarOnly(ch.id, ch.handle)
                if (!avatarUrl.isNullOrBlank()) {
                    val base64 = AvatarManager.downloadAvatarAsBase64(avatarUrl)
                    if (!base64.isNullOrBlank()) {
                        databaseManager.updateChannelAvatarUrlAndBase64(ch.id, avatarUrl, base64)
                    }
                }
            }
        }
    }

    private var discoverySeedIndex = 0
    private var discoveryVariant = 0

    /**
     * Replenishes the discovery video pool in SQLite using dynamically extracted topic keywords
     * and exact creator references from followed channels and watch history.
     */
    suspend fun replenishDiscoveryFeedIfNeeded(force: Boolean = false) = withContext(ResonDispatchers.Database) {
        if (!showRecommended.value) return@withContext
        if (force) {
            databaseManager.clearUnplayedDiscoveryVideos()
        }

        val unplayedDiscoveryCount = databaseManager.getRecommendedDiscoveryVideos(limit = 40, offset = 0).size
        if (!force && unplayedDiscoveryCount >= 30) return@withContext

        val followedChannels = databaseManager.getFollowedChannels()
        if (followedChannels.isEmpty()) return@withContext

        val seed1 = followedChannels[discoverySeedIndex % followedChannels.size]
        val seed2 = if (followedChannels.size > 1) {
            followedChannels[(discoverySeedIndex + 1) % followedChannels.size]
        } else {
            seed1
        }
        discoverySeedIndex = (discoverySeedIndex + 1) % followedChannels.size
        val currentVariant = discoveryVariant++

        // 1. Fetch recent videos from watch history and followed seeds to derive dynamic topics
        val historyVideos = databaseManager.getPlaybackHistory(limit = 10)
        val seed1Videos = databaseManager.getVideosForChannel(seed1.id, limit = 5, offset = 0)
        val seed2Videos = if (seed1.id != seed2.id) {
            databaseManager.getVideosForChannel(seed2.id, limit = 5, offset = 0)
        } else {
            emptyList()
        }

        val topicFromHistory = historyVideos.firstNotNullOfOrNull { video -> DynamicTopicExtractor.extractSearchQuery(video) }
        val topicFromSeed1 = seed1Videos.firstNotNullOfOrNull { video -> DynamicTopicExtractor.extractSearchQuery(video, seed1) }
        val topicFromSeed2 = seed2Videos.firstNotNullOfOrNull { video -> DynamicTopicExtractor.extractSearchQuery(video, seed2) }

        val query1: String
        val query2: String

        when (currentVariant % 3) {
            0 -> {
                query1 = topicFromHistory ?: topicFromSeed1 ?: "\"${seed1.title}\""
                query2 = topicFromSeed2 ?: topicFromSeed1 ?: "\"${seed2.title}\""
            }
            1 -> {
                query1 = topicFromSeed1 ?: topicFromHistory ?: "\"${seed1.title}\""
                query2 = if (seed2.title.isNotBlank()) "\"${seed2.title}\" interview" else "\"${seed1.title}\""
            }
            else -> {
                query1 = if (seed1.title.isNotBlank()) "\"${seed1.title}\" guest" else "\"${seed2.title}\""
                query2 = topicFromSeed2 ?: topicFromHistory ?: "\"${seed2.title}\""
            }
        }

        withContext(ResonDispatchers.Network) {
            val followedIds = followedChannels.asSequence().map { it.id }.toSet()
            val followedTitles = followedChannels.asSequence().map { it.title.lowercase().trim() }.toSet()

            val d1 = async {
                ytDlpManager.searchContent(query1, maxResults = 20, priority = TaskPriority.BACKGROUND)
            }
            val d2 = async {
                ytDlpManager.searchContent(query2, maxResults = 20, priority = TaskPriority.BACKGROUND)
            }

            val res1 = (d1.await() as? Result.Success)?.data.orEmpty()
            val res2 = (d2.await() as? Result.Success)?.data.orEmpty()

            fun filterRelevant(candidates: List<Video>, query: String): List<Video> {
                val queryTokens = query.replace("\"", "")
                    .split(Regex("\\s+"))
                    .map { it.lowercase().trim() }
                    .filter { it.length >= 3 && it !in setOf("collab", "interview", "guest", "with", "podcast") }

                return candidates.filterNot {
                    it.channelId in followedIds ||
                    it.channelTitle.lowercase().trim() in followedTitles ||
                    YtDlpManager.isLockedVideoTitle(it.title) ||
                    YtDlpManager.isShortVideo(it)
                }.filter { candidate ->
                    if (queryTokens.isEmpty()) true
                    else {
                        val candidateText = (candidate.title + " " + candidate.channelTitle).lowercase()
                        queryTokens.any { token -> candidateText.contains(token) }
                    }
                }
            }

            val candidates1 = filterRelevant(res1, query1)
            val candidates2 = filterRelevant(res2, query2)
            val allCandidates = (candidates1 + candidates2).distinctBy { it.id }

            // Hidden bias: prioritize unbiased discovery videos before biased ones
            val (unbiasedDiscovery, biasedDiscovery) = allCandidates.partition {
                !YtDlpManager.hasNewsOrAmericaBias(it.title, it.channelTitle)
            }
            val candidates = unbiasedDiscovery + biasedDiscovery

            if (candidates.isNotEmpty()) {
                databaseManager.upsertVideos(candidates)
                databaseManager.pruneOldDiscoveryVideos(300)
                addLog("Stocked ${candidates.size} new dynamic discovery videos from queries: '$query1', '$query2'")
            }
        }
    }

    fun refreshChannelsSection() {
        val selectedId = _uiState.value.selectedChannelId
        if (selectedId == null) {
            syncFollowedChannels(force = true)
        } else {
            viewModelScope.launch {
                _uiState.update { it.copy(isSyncingChannels = true) }
                val ch = _uiState.value.followedChannelList.find { it.id == selectedId }
                    ?: databaseManager.getFollowedChannels().find { it.id == selectedId }

                val result = withContext(ResonDispatchers.Network) {
                    ytDlpManager.fetchChannelVideos(
                        channelId = selectedId,
                        handle = ch?.handle.orEmpty(),
                        channelTitle = ch?.title.orEmpty(),
                        startIndex = 1,
                        maxResults = PAGE_SIZE,
                        priority = TaskPriority.INTERACTIVE,
                        onAvatarExtracted = { avatarUrl ->
                            if (ch?.avatarBase64.isNullOrBlank()) {
                                viewModelScope.launch {
                                    val base64 = AvatarManager.downloadAvatarAsBase64(avatarUrl)
                                    if (!base64.isNullOrBlank()) {
                                        databaseManager.updateChannelAvatarUrlAndBase64(selectedId, avatarUrl, base64)
                                    }
                                }
                            }
                        }
                    )
                }

                if (result is Result.Success && result.data.isNotEmpty()) {
                    databaseManager.upsertVideos(result.data, defaultChannelId = selectedId)
                    databaseManager.updateChannelLastSyncTime(selectedId, System.currentTimeMillis())
                    val updated = databaseManager.getVideosForChannel(selectedId, limit = PAGE_SIZE, offset = 0)
                    val now = System.currentTimeMillis()
                    userPreferences.updateLastChannelsSyncTime(now)
                    _uiState.update {
                        it.copy(
                            channelVideos = updated,
                            canLoadMoreChannelVideos = updated.size >= PAGE_SIZE,
                            lastChannelsSyncedAt = now
                        )
                    }
                } else {
                    val updated = databaseManager.getVideosForChannel(selectedId, limit = PAGE_SIZE, offset = 0)
                    _uiState.update {
                        it.copy(
                            channelVideos = updated,
                            canLoadMoreChannelVideos = updated.size >= PAGE_SIZE
                        )
                    }
                }
                _uiState.update { it.copy(isSyncingChannels = false) }
            }
        }
    }

    fun playVideo(video: Video) {
        if (_uiState.value.currentPlayingVideo?.id == video.id) {
            togglePlayPause()
            return
        }

        addLog("Playing video: ${video.title}")
        val effectiveDuration = if (video.playbackDurationMs > 0) video.playbackDurationMs else (video.durationSeconds * 1000L)

        playJob?.cancel()
        playWatchdogJob?.cancel()

        val localFile = databaseManager.getDownloadedFile(video.id)
        if (localFile != null && localFile.exists() && localFile.length() > 0) {
            addLog("Prioritizing local offline audio for: ${video.title} (${localFile.length() / 1024} KB)")
            val localVideo = video.copy(
                isDownloaded = true,
                downloadFilePath = localFile.absolutePath,
                playbackDurationMs = effectiveDuration
            )
            _uiState.update {
                it.copy(
                    currentPlayingVideo = localVideo,
                    isPlaying = false,
                    isAudioBuffering = true,
                    playbackPositionMs = video.playbackPositionMs,
                    playbackDurationMs = effectiveDuration,
                    playbackProgress = video.playbackProgress,
                    networkHintMessage = null,
                    playbackErrorMessage = null
                )
            }
            viewModelScope.launch(ResonDispatchers.Database) {
                databaseManager.upsertVideo(localVideo)
            }
            audioPlayerManager.play(
                video = localVideo,
                mediaUri = android.net.Uri.fromFile(localFile).toString(),
                isLocal = true,
                initialPositionMs = video.playbackPositionMs
            )
            return
        }

        val isOffline = !com.amatsagu.reson.core.network.NetworkMonitor.getInstance(getApplication()).isOnline()
        val initialHint = if (isOffline) "No internet connection. Waiting for network…" else null

        _uiState.update {
            it.copy(
                currentPlayingVideo = video,
                isPlaying = false,
                isAudioBuffering = true,
                playbackPositionMs = video.playbackPositionMs,
                playbackDurationMs = effectiveDuration,
                playbackProgress = video.playbackProgress,
                networkHintMessage = initialHint,
                playbackErrorMessage = null
            )
        }

        playWatchdogJob = viewModelScope.launch {
            delay(20.seconds)
            if (_uiState.value.isAudioBuffering && _uiState.value.currentPlayingVideo?.id == video.id && !_uiState.value.isPlaying) {
                _uiState.update { current ->
                    if (current.currentPlayingVideo?.id == video.id && current.isAudioBuffering && !current.isPlaying) {
                        current.copy(
                            networkHintMessage = if (current.isOffline) {
                                "No internet connection. Waiting for network…"
                            } else if (current.isRateLimitBlocked) {
                                "YouTube is blocking requests (429). Retrying…"
                            } else {
                                "Slow connection. Still loading audio…"
                            }
                        )
                    } else current
                }
            }
        }

        playJob = viewModelScope.launch(ResonDispatchers.Network) {
            try {
                databaseManager.upsertVideo(video)
            } catch (e: Exception) {
                addLog("Failed to upsert video on play: ${e.message}")
            }
            addLog("Extracting audio stream for: ${video.title}...")
            when (val streamResult = ytDlpManager.getAudioStreamUrl(video.id)) {
                is Result.Success -> {
                    addLog("Stream URL obtained. Starting playback...")
                    audioPlayerManager.play(
                        video = video,
                        mediaUri = streamResult.data,
                        isLocal = false,
                        initialPositionMs = video.playbackPositionMs
                    )
                }
                is Result.Failure -> {
                    addLog("Audio stream extraction failed: ${streamResult.message}")
                    playWatchdogJob?.cancel()
                    _uiState.update {
                        it.copy(
                            isAudioBuffering = false,
                            isPlaying = false,
                            playbackErrorMessage = streamResult.message
                        )
                    }
                }
            }
        }
    }

    fun togglePlayPause() {
        audioPlayerManager.togglePlayPause()
    }

    fun getCurrentPlaybackPositionMs(): Long = audioPlayerManager.getCurrentPositionMs()

    fun seekTo(positionMs: Long) {
        audioPlayerManager.seekTo(positionMs)
        val video = _uiState.value.currentPlayingVideo
        if (video != null) {
            val duration = _uiState.value.playbackDurationMs
            progressChannel.trySend(ProgressUpdate(video.id, positionMs, duration))
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        _playbackSpeed.value = speed
        audioPlayerManager.setPlaybackSpeed(speed)
    }

    fun closePlayer() {
        playJob?.cancel()
        playWatchdogJob?.cancel()
        audioPlayerManager.stop()
        _playbackSpeed.value = 1.0f
        _uiState.update {
            it.copy(
                currentPlayingVideo = null,
                isPlaying = false,
                isAudioBuffering = false,
                playbackPositionMs = 0L,
                playbackProgress = 0f,
                networkHintMessage = null,
                playbackErrorMessage = null
            )
        }
    }

    fun dismissNetworkBanner() {
        _uiState.update { it.copy(isNetworkBannerDismissed = true) }
    }

    fun flushPlaybackProgressAndListeningTime(sync: Boolean = true) {
        audioPlayerManager.flushListeningTime(sync = sync)
        audioPlayerManager.saveCurrentProgress()
    }

    override fun onCleared() {
        syncJob?.cancel()
        searchJob?.cancel()
        suggestJob?.cancel()
        playJob?.cancel()
        playWatchdogJob?.cancel()
        channelFilterJob?.cancel()
        feedPaginationJob?.cancel()
        continuePaginationJob?.cancel()
        channelPaginationJob?.cancel()
        searchPaginationJob?.cancel()
        updateJob?.cancel()
        selfRepairJob?.cancel()
        flushPlaybackProgressAndListeningTime(sync = true)
        progressChannel.close()
        activeDownloadJob?.cancel()
        activeDownloadVideo?.let { ytDlpManager.cancelDownload(it.id) }
        synchronized(downloadQueueList) {
            downloadQueueList.clear()
        }
        audioPlayerManager.release()
    }

    fun downloadVideo(video: Video) {
        val videoId = video.id

        if (activeDownloadVideo?.id == videoId) {
            addLog("Cancelling active download: ${video.title}")
            activeDownloadJob?.cancel()
            ytDlpManager.cancelDownload(videoId)
            _uiState.update {
                it.copy(downloadingProgressMap = it.downloadingProgressMap - videoId)
            }
            activeDownloadJob = null
            activeDownloadVideo = null
            activeVideoOperations.remove(videoId)
            triggerNextDownload()
            return
        }

        synchronized(downloadQueueList) {
            val removed = downloadQueueList.removeAll { it.id == videoId }
            if (removed) {
                _uiState.update {
                    it.copy(queuedDownloadIds = it.queuedDownloadIds - videoId)
                }
                activeVideoOperations.remove(videoId)
                addLog("Removed from download queue: ${video.title}")
                return
            }
        }

        if (activeVideoOperations.contains(videoId)) return

        if (video.isDownloaded || databaseManager.getDownloadedFile(videoId) != null) {
            activeVideoOperations.add(videoId)
            _uiState.update { current ->
                current.copy(
                    downloadedVideos = current.downloadedVideos.filter { it.id != videoId },
                    continueVideos = current.continueVideos.map { if (it.id == videoId) it.copy(isDownloaded = false, downloadFilePath = null) else it },
                    feedVideos = current.feedVideos.map { if (it.id == videoId) it.copy(isDownloaded = false, downloadFilePath = null) else it },
                    channelVideos = current.channelVideos.map { if (it.id == videoId) it.copy(isDownloaded = false, downloadFilePath = null) else it },
                    historyVideos = current.historyVideos.map { if (it.id == videoId) it.copy(isDownloaded = false, downloadFilePath = null) else it },
                    searchResults = current.searchResults.map { item ->
                        if (item is SearchResultItem.Video && item.video.id == videoId) {
                            SearchResultItem.Video(item.video.copy(isDownloaded = false, downloadFilePath = null))
                        } else item
                    },
                    currentPlayingVideo = if (current.currentPlayingVideo?.id == videoId) {
                        current.currentPlayingVideo.copy(isDownloaded = false, downloadFilePath = null)
                    } else current.currentPlayingVideo
                )
            }
            viewModelScope.launch(ResonDispatchers.Database) {
                try {
                    databaseManager.deleteDownloadedFile(videoId)
                    addLog("Deleted offline download for: ${video.title}")
                    refreshDatabaseStats()
                } finally {
                    activeVideoOperations.remove(videoId)
                }
            }
            return
        }

        activeVideoOperations.add(videoId)
        synchronized(downloadQueueList) {
            if (activeDownloadVideo == null) {
                startDownload(video)
            } else {
                if (!downloadQueueList.any { it.id == videoId }) {
                    downloadQueueList.add(video)
                    _uiState.update {
                        it.copy(queuedDownloadIds = it.queuedDownloadIds + videoId)
                    }
                    addLog("Queued for download (#${downloadQueueList.size}): ${video.title}")
                }
                activeVideoOperations.remove(videoId)
            }
        }
    }

    private fun startDownload(video: Video) {
        val videoId = video.id
        activeDownloadVideo = video
        activeVideoOperations.add(videoId)
        _uiState.update {
            it.copy(
                queuedDownloadIds = it.queuedDownloadIds - videoId,
                downloadingProgressMap = it.downloadingProgressMap + (videoId to 0.01f)
            )
        }
        addLog("Starting download: ${video.title}...")

        activeDownloadJob = viewModelScope.launch(ResonDispatchers.Network) {
            try {
                val result = ytDlpManager.downloadAudio(videoId) { progress ->
                    _uiState.update {
                        it.copy(downloadingProgressMap = it.downloadingProgressMap + (videoId to progress))
                    }
                }
                when (result) {
                    is Result.Success -> {
                        val file = result.data
                        val updatedVideo = video.copy(isDownloaded = true, downloadFilePath = file.absolutePath)
                        // ONLY commit to SQLite upon complete, verified disk write
                        databaseManager.upsertVideo(updatedVideo)
                        databaseManager.updateDownloadStatus(videoId, isDownloaded = true, filePath = file.absolutePath)
                        _uiState.update { current ->
                            val existsInDownloaded = current.downloadedVideos.any { it.id == videoId }
                            val newDownloadedList = if (existsInDownloaded) {
                                current.downloadedVideos.map { if (it.id == videoId) updatedVideo else it }
                            } else {
                                listOf(updatedVideo) + current.downloadedVideos
                            }
                            current.copy(
                                downloadedVideos = newDownloadedList,
                                continueVideos = current.continueVideos.map { if (it.id == videoId) updatedVideo else it },
                                feedVideos = current.feedVideos.map { if (it.id == videoId) updatedVideo else it },
                                channelVideos = current.channelVideos.map { if (it.id == videoId) updatedVideo else it },
                                historyVideos = current.historyVideos.map { if (it.id == videoId) updatedVideo else it },
                                searchResults = current.searchResults.map { item ->
                                    if (item is SearchResultItem.Video && item.video.id == videoId) {
                                        SearchResultItem.Video(updatedVideo)
                                    } else item
                                },
                                currentPlayingVideo = if (current.currentPlayingVideo?.id == videoId) updatedVideo else current.currentPlayingVideo
                            )
                        }
                        addLog("Downloaded ${video.title} (${file.length() / 1024} KB)")
                        refreshDatabaseStats()
                    }
                    is Result.Failure -> {
                        addLog("Download failed for ${video.title}: ${result.message}")
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                addLog("Download cancelled: ${video.title}")
                ytDlpManager.cancelDownload(videoId)
                throw e
            } catch (e: Throwable) {
                addLog("Download error for ${video.title}: ${e.message}")
            } finally {
                _uiState.update {
                    it.copy(downloadingProgressMap = it.downloadingProgressMap - videoId)
                }
                activeDownloadVideo = null
                activeDownloadJob = null
                activeVideoOperations.remove(videoId)
                triggerNextDownload()
            }
        }
    }

    private fun triggerNextDownload() {
        if (activeDownloadVideo != null) return
        val nextVideo = synchronized(downloadQueueList) {
            if (downloadQueueList.isNotEmpty()) downloadQueueList.removeAt(0) else null
        }
        nextVideo?.let { startDownload(it) }
    }

    fun clearPlaybackHistory() {
        _uiState.update { current ->
            current.copy(
                historyVideos = emptyList(),
                continueVideos = emptyList(),
                feedVideos = current.feedVideos.map { v -> v.copy(playbackProgress = 0f, playbackPositionMs = 0L) },
                channelVideos = current.channelVideos.map { v -> v.copy(playbackProgress = 0f, playbackPositionMs = 0L) }
            )
        }
        viewModelScope.launch(ResonDispatchers.Database) {
            databaseManager.clearPlaybackHistory()
            refreshDatabaseStats()
            addLog("Cleared listening history.")
        }
    }

    fun checkUpdate(onResult: (String) -> Unit = {}) {
        if (updateJob?.isActive == true) return
        updateJob = viewModelScope.launch(ResonDispatchers.Network) {
            addLog("Triggered manual update check...")
            channelRssClient.resetCooldown()
            ytDlpManager.resetRateLimitCooldown()
            val message = when (val result = ytDlpManager.update(UpdateChannel.STABLE, force = true)) {
                is Result.Success -> {
                    addLog("Update result: ${result.data}")
                    result.data
                }
                is Result.Failure -> {
                    addLog("Update failed: ${result.message}")
                    result.message
                }
            }
            withContext(ResonDispatchers.Main) {
                onResult(message)
            }
        }
    }

    fun selfRepair(onResult: (String) -> Unit = {}) {
        if (selfRepairJob?.isActive == true) return
        selfRepairJob = viewModelScope.launch(ResonDispatchers.Network) {
            addLog("Triggered clean self-repair / recovery...")
            channelRssClient.resetCooldown()
            ytDlpManager.resetRateLimitCooldown()
            ytDlpManager.resetFastSearchStatus()
            ytDlpManager.clearStreamCache()
            databaseManager.resetAllChannelRssState()
            _channelSyncStatus.value = ChannelSyncStatus.RssHealthy

            val recovered = ytDlpManager.performSelfRecovery()
            var updateMessage = ""
            if (recovered) {
                when (val stable = ytDlpManager.update(UpdateChannel.STABLE, force = true)) {
                    is Result.Success -> {
                        updateMessage = stable.data
                        // If stable is already current, pull nightly to grab same-day YouTube fixes.
                        if (stable.data.contains("Already up to date", ignoreCase = true)) {
                            when (val nightly = ytDlpManager.update(UpdateChannel.NIGHTLY, force = true)) {
                                is Result.Success -> updateMessage = nightly.data
                                is Result.Failure -> addLog("Nightly fallback update skipped: ${nightly.message}")
                            }
                        }
                    }
                    is Result.Failure -> {
                        updateMessage = stable.message
                        addLog("Stable update failed during repair: ${stable.message}")
                    }
                }
            }

            withContext(ResonDispatchers.Database) {
                databaseManager.syncDownloadedState()
            }
            refreshDatabaseStats()

            val summary = if (recovered) {
                addLog("Self-repair completed ($updateMessage).")
                "Self-repair done: $updateMessage"
            } else {
                addLog("Self-repair failed. Check permissions or network.")
                "Self-repair failed. Check network or storage."
            }
            withContext(ResonDispatchers.Main) {
                onResult(summary)
            }
        }
    }

    fun setThemeColor(color: ThemeColor) = userPreferences.setThemeColor(color)
    fun setShowRecommended(show: Boolean) {
        userPreferences.setShowRecommended(show)
        if (show) {
            viewModelScope.launch {
                replenishDiscoveryFeedIfNeeded(force = false)
            }
        }
    }
    fun setLanguage(lang: String) = userPreferences.setLanguage(lang)

    fun refreshDatabaseStats() {
        viewModelScope.launch(ResonDispatchers.Database) {
            _databaseStats.value = databaseManager.getStats()
        }
    }

    fun exportDatabase(outputStream: OutputStream, onResult: (Boolean, String?) -> Unit) {
        viewModelScope.launch(ResonDispatchers.Database) {
            val result = databaseManager.exportDatabase(outputStream)
            withContext(ResonDispatchers.Main) {
                if (result.isSuccess) {
                    onResult(true, null)
                } else {
                    onResult(false, result.exceptionOrNull()?.message)
                }
            }
        }
    }

    fun importDatabase(inputStream: InputStream, onResult: (Boolean, String?) -> Unit) {
        viewModelScope.launch(ResonDispatchers.Database) {
            val result = databaseManager.importDatabase(inputStream)
            withContext(ResonDispatchers.Main) {
                if (result.isSuccess) {
                    refreshDatabaseStats()
                    onResult(true, null)
                } else {
                    onResult(false, result.exceptionOrNull()?.message)
                }
            }
        }
    }

    fun deleteAllData(onComplete: () -> Unit) {
        viewModelScope.launch(ResonDispatchers.Database) {
            closePlayer()
            databaseManager.clearAll()
            userPreferences.resetPreferences()
            withContext(ResonDispatchers.Main) {
                _uiState.update {
                    it.copy(
                        continueVideos = emptyList(),
                        feedVideos = emptyList(),
                        channelVideos = emptyList(),
                        followedChannels = emptySet(),
                        followedChannelList = emptyList(),
                        searchResults = emptyList(),
                        currentPlayingVideo = null
                    )
                }
                refreshDatabaseStats()
                onComplete()
            }
        }
    }

    private fun addLog(message: String) {
        val timestamp = timeFormat.format(Date())
        Log.i("Reson:VM", "[$timestamp] $message")
    }

    companion object {
        private const val PAGE_SIZE = 25
    }
}

sealed interface ChannelSyncStatus {
    data object RssHealthy : ChannelSyncStatus
    data class FallingBack(val count: Int) : ChannelSyncStatus
    data object RateLimited : ChannelSyncStatus
}
