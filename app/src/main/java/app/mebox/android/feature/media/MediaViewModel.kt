package app.mebox.android.feature.media

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.mebox.android.core.log.DiagnosticsLog
import app.mebox.android.core.media.DeviceCodecSupport
import app.mebox.android.core.media.DanmakuComment
import app.mebox.android.core.media.DanmakuParser
import app.mebox.android.core.media.LibraryFilter
import app.mebox.android.core.media.LibraryGrouping
import app.mebox.android.core.media.LibrarySort
import app.mebox.android.core.media.LibrarySortSelection
import app.mebox.android.core.media.LibraryTagTab
import app.mebox.android.core.media.MediaContinue
import app.mebox.android.core.media.MediaImageLoaders
import app.mebox.android.core.media.MediaImageUrls
import app.mebox.android.core.media.MediaRepository
import app.mebox.android.core.media.PlaybackPlan
import app.mebox.android.core.media.PlaybackUrls
import app.mebox.android.core.media.SubtitleLabel
import app.mebox.android.core.media.WatchProgressStore
import app.mebox.android.core.model.AccountScope
import app.mebox.android.core.network.ApiResult
import app.mebox.android.core.network.ContinueWatchingDto
import app.mebox.android.core.network.DanmakuAnimeDto
import app.mebox.android.core.network.DanmakuSettingsPatchDto
import app.mebox.android.core.network.LibraryDto
import app.mebox.android.core.network.LibraryFacetsDto
import app.mebox.android.core.network.LibraryTagDto
import app.mebox.android.core.network.MediaDto
import app.mebox.android.core.network.SeriesCardDto
import app.mebox.android.core.network.SubtitleTrackDto
import app.mebox.android.core.network.WatchHistoryDto
import app.mebox.android.core.security.CredentialStore
import app.mebox.android.feature.ErrorMessages
import coil.ImageLoader
import coil.memory.MemoryCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import kotlin.math.roundToInt

enum class MainTab { HOME, MEDIA, READER, PROFILE }

sealed interface MediaScreen {
    data object Tabs : MediaScreen
    data object Favorites : MediaScreen
    data object History : MediaScreen
    data class Library(val library: LibraryDto) : MediaScreen
    data class Detail(
        val mediaId: String,
        val seriesKey: String? = null,
        val libraryId: String? = null,
    ) : MediaScreen

    data class Player(val mediaId: String, val title: String) : MediaScreen
}

data class PlaybackSubtitle(
    val lang: String,
    val label: String,
    /** 服务端转成 WebVTT 后的字幕地址；不支持 ASS 的内核使用它。 */
    val url: String,
    /**
     * ASS/SSA 原始文件地址。LibVLC 内置 libass，会用这个地址按字幕文件自带的
     * 样式（字体、颜色、描边、定位、特效）渲染；其它内核退回 [url]。
     */
    val assUrl: String? = null,
    /** 服务端识别出的字幕编码，例如 ass、ssa、srt、vtt。 */
    val codec: String = "",
    /**
     * 是否是弹幕转存文件（`xxx[BilibiliID_danmu].ass`）。
     *
     * 这类文件一条弹幕一个事件，动辄几百上千行特效，只适合弹幕渲染器；
     * 当作外挂字幕整份下载并解析会把 Java 堆撑爆，因此不参与字幕加载。
     */
    val danmaku: Boolean = false,
) {
    val key: String
        get() = url

    /** 该字幕是否带可还原的 ASS 样式。 */
    val hasAssStyle: Boolean
        get() = assUrl != null
}

data class PlaybackNext(
    val mediaId: String,
    val title: String,
)

/** 播放页分集条里的一项。图片是由服务器图片代理生成好的封面地址。 */
data class PlaybackEpisode(
    val mediaId: String,
    val label: String,
    val title: String,
    val imageUrl: String? = null,
    val durationMs: Long = 0L,
)

data class PlaybackRequest(
    val mediaId: String,
    val title: String,
    val subtitle: String? = null,
    /** 服务器返回的直链播放地址；App 始终直接播放，不再请求服务端转码。 */
    val streamUrl: String,
    /**
     * 直连被 CDN 403/404 时的兜底：同一节目的服务端同源转发地址
     * （`/api/stream/{id}?token=...&proxy=1`）。为空表示没有可用的中转。
     */
    val proxyUrl: String? = null,
    /**
     * 直连被 CDN 403/404 时的第一层兜底：让服务端丢掉过期直链缓存、重新换链
     * 后再 302 到新直链（`/api/stream/{id}?token=...&refresh=1`）。115 直链只有
     * 30 分钟有效期，换链比把整条流转发回服务器更省带宽，也更接近 Emby 客户端
     * 的「一次 302 拿直链」行为。
     */
    val refreshUrl: String? = null,
    val startPositionMs: Long,
    val durationMs: Long,
    val subtitles: List<PlaybackSubtitle> = emptyList(),
    /** PGS/DVD 等图片字幕：ExoPlayer 不能渲染，只用于在设置面板里说明。 */
    val imageSubtitles: List<String> = emptyList(),
    val nextEpisode: PlaybackNext? = null,
    /** 当前季/系列的全部分集；分集条使用。 */
    val episodes: List<PlaybackEpisode> = emptyList(),
    /** 设备解码能力说明，例如“本机没有 HEVC 解码器”。 */
    val decoderNote: String? = null,
) {
    /** 沿用分集列表顺序；首集或当前媒体不在列表中时，不提供上一集。 */
    val previousEpisode: PlaybackEpisode?
        get() {
            val index = episodes.indexOfFirst { it.mediaId == mediaId }
            return if (index > 0) episodes[index - 1] else null
        }
}

/**
 * 播放页的弹幕状态。渲染参数来自服务端返回的用户偏好；开关和面板调整会
 * 通过 `/api/danmaku/settings` 写回，做到跨设备一致。
 */
data class DanmakuUiState(
    val loading: Boolean = false,
    val enabled: Boolean = true,
    val opacity: Float = 1f,
    /** 相对标准字号（服务端 24）的比例。 */
    val fontScale: Float = 1f,
    /** 弹幕占用画面上部高度的比例（0.1-1）。 */
    val area: Float = 1f,
    val comments: List<DanmakuComment> = emptyList(),
    /** 自动匹配命中多个番剧时，需要用户选择具体弹幕库。 */
    val candidates: List<DanmakuAnimeDto> = emptyList(),
    /** 已自动加载弹幕时，同一集的其它可选来源。 */
    val alternatives: List<DanmakuAnimeDto> = emptyList(),
    /** 已匹配的番剧/单集说明，如“某某番 · 第 1 话”。 */
    val matchLabel: String? = null,
    /**
     * 用户手动搜索弹幕时使用的关键词。为空表示当前结果来自自动匹配；
     * 面板据此显示「恢复自动匹配」入口，并在重新匹配时沿用同一个词。
     */
    val manualKeyword: String? = null,
    val mergedSources: Int = 0,
    val error: String? = null,
    /** 已成功拉取过弹幕的媒体 ID，避免用户重复开关时重复请求。 */
    val loadedMediaId: String? = null,
) {
    val hasLibraryChoices: Boolean
        get() = candidates.isNotEmpty() || alternatives.isNotEmpty()
}

/**
 * 首页的媒体库分区：每个媒体库最近更新的条目。
 *
 * 服务端一次 `with_preview` 请求就能按库返回预览卡片，首页因此可以像
 * Yamby 一样按媒体库铺开横向海报栏，而不是只有一个全局「最近添加」。
 */
data class LibrarySection(
    val library: LibraryDto,
    val cards: List<SeriesCardDto> = emptyList(),
)

data class MediaUiState(
    val tab: MainTab = MainTab.HOME,
    val screen: MediaScreen = MediaScreen.Tabs,
    val libraries: List<LibraryDto> = emptyList(),
    /** 当前用户置顶的媒体库 ID；置顶库整体排在首页与媒体库索引的最前。 */
    val pinnedLibraryIds: List<String> = emptyList(),
    /** 当前用户的媒体库标签分组（与网页端共用）。 */
    val libraryTags: List<LibraryTagDto> = emptyList(),
    /** 选中的标签；`null` 表示「全部」。 */
    val selectedLibraryTag: String? = null,
    val librarySections: List<LibrarySection> = emptyList(),
    val carouselItems: List<SeriesCardDto> = emptyList(),
    val continueItems: List<ContinueWatchingDto> = emptyList(),
    val recentItems: List<SeriesCardDto> = emptyList(),
    val favorites: List<MediaDto> = emptyList(),
    val favoritesLoading: Boolean = false,
    val favoritesError: String? = null,
    val historyItems: List<WatchHistoryDto> = emptyList(),
    val historyLoading: Boolean = false,
    val historyError: String? = null,
    val homeLoading: Boolean = false,
    val homeError: String? = null,
    /** 首页滑轨还有多少个媒体库没有取到预览（0 表示已全部加载）。 */
    val homeSectionsRemaining: Int = 0,
    val libraryCards: List<SeriesCardDto> = emptyList(),
    val libraryTotal: Int = 0,
    val libraryPage: Int = 0,
    val libraryLoading: Boolean = false,
    val libraryError: String? = null,
    val libraryFilter: LibraryFilter = LibraryFilter(),
    val librarySort: LibrarySortSelection = LibrarySortSelection(),
    val libraryFacets: LibraryFacetsDto? = null,
    val libraryFacetsLoading: Boolean = false,
    val libraryRandomLoading: Boolean = false,
    val searchQuery: String = "",
    val searchResults: List<MediaDto> = emptyList(),
    val searchLoading: Boolean = false,
    val searchLoadingMore: Boolean = false,
    val searchError: String? = null,
    val searchPage: Int = 0,
    val searchTotal: Int = 0,
    val detail: MediaDto? = null,
    val episodes: List<MediaDto> = emptyList(),
    val detailLoading: Boolean = false,
    val detailError: String? = null,
    val detailResumeMs: Long = 0L,
    /** 「继续播放」实际指向的剧集（本剧最新观看记录），可能不是详情代表条目。 */
    val detailResumeMedia: MediaDto? = null,
    /** 最新观看记录是否已经看完；看完时按钮回到「播放」并从片头开始。 */
    val detailResumeCompleted: Boolean = false,
    /**
     * 正在确定「继续播放」目标（拉取观看历史）。加载完成前不展示代表条目
     * 的旧进度，用户点继续播放会等结果出来再起播，避免又落到 OVA。
     */
    val detailResumeLoading: Boolean = false,
    val selectedVersionId: String? = null,
    val favorite: Boolean = false,
    val favoriteError: String? = null,
    val playerRequest: PlaybackRequest? = null,
    val playerLoading: Boolean = false,
    val playerError: String? = null,
    val danmaku: DanmakuUiState = DanmakuUiState(),
    val playerReturn: MediaScreen = MediaScreen.Tabs,
    val detailReturn: MediaScreen = MediaScreen.Tabs,
) {
    /** 标签栏：首项「全部」，其后是用户维护的标签；没有标签时只有「全部」。 */
    val libraryTagTabs: List<LibraryTagTab>
        get() = LibraryGrouping.tabs(libraries, libraryTags)

    /** 当前标签下参与展示的媒体库（已按置顶排好序）。 */
    val visibleLibraries: List<LibraryDto>
        get() = LibraryGrouping.filterByTag(libraries, libraryTags, selectedLibraryTag)
}

/**
 * 影视模块状态。所有播放地址都在这里统一拼装：
 * - 播放与字幕 URL 使用当前访问令牌（服务端同源）；
 * - 续播位置合并服务端进度与本地缓存；
 * - 进度按 5 秒本地写入、15 秒服务端同步的节奏节流。
 */
class MediaViewModel(
    private val repo: MediaRepository,
    private val origin: String,
    private val scope: AccountScope,
    private val credentialStore: CredentialStore,
    private val progressStore: WatchProgressStore,
    private val codecSupport: DeviceCodecSupport,
    private val httpClient: OkHttpClient,
) : ViewModel() {

    private val _state = MutableStateFlow(MediaUiState())
    val state: StateFlow<MediaUiState> = _state.asStateFlow()

    private var searchJob: Job? = null
    private var libraryLoadJob: Job? = null
    private var libraryCoverJob: Job? = null
    private var homeSectionsJob: Job? = null
    private var homeSectionLibraries: List<LibraryDto> = emptyList()
    private var homeSectionLoadedCount = 0
    private var danmakuRequestId = 0L
    /** 弹幕开关的写回任务（与渲染参数分开，互不取消）。 */
    private var danmakuToggleJob: Job? = null
    /** 弹幕渲染参数（透明度/字号/区域）的写回任务。 */
    private var danmakuRenderJob: Job? = null
    private var lastPlayedMedia: MediaDto? = null
    private var lastNextMedia: MediaDto? = null
    /**
     * 刚从播放页退出时置为 true：详情页的「继续播放」优先使用本地刚写入的
     * 进度，而不是可能还没收到退出上报的服务端观看历史。
     */
    private var preferLastPlayedOnNextDetail = false
    /** 详情续播解析还没完成时用户点了继续播放，结果出来后自动起播。 */
    private var pendingDetailPlayId: String? = null
    private var detailResumeJob: Job? = null
    /** 最近一次进度回调，用于播放器未及时写本地缓存时兜底。 */
    private var lastProgressMediaId: String? = null
    private var lastProgressPositionMs = 0L
    private var lastProgressDurationMs = 0L
    private var lastServerSyncAt = 0L
    private var playbackRequestId = 0L
    private var detailRequestId = 0L
    private var homeRequestId = 0L

    init {
        refreshHome()
    }

    fun selectTab(tab: MainTab) {
        _state.update { it.copy(tab = tab, screen = MediaScreen.Tabs) }
        if (tab == MainTab.HOME && _state.value.continueItems.isEmpty() &&
            _state.value.recentItems.isEmpty() && !_state.value.homeLoading
        ) {
            refreshHome()
        }
        if (tab == MainTab.MEDIA) {
            if (_state.value.libraries.isEmpty() && !_state.value.homeLoading) {
                refreshHome()
            }
            // 媒体库索引的封面兜底只在用户真正打开这个 Tab 时才需要，
            // 不必放在启动路径上和首页抢带宽。
            loadLibraryCovers()
        }
    }

    fun refreshHome() {
        val requestId = ++homeRequestId
        _state.update { it.copy(homeLoading = true, homeError = null) }
        viewModelScope.launch {
            // 三个来源各自到达就各自渲染。以前要等最慢的那个（服务端的
            // /api/media/recent 在 7k 行库上要 1.6s+），首页会一直空白。
            val jobs = listOf(
                launch { loadHomeLibraries(requestId) },
                launch { loadHomeContinueWatching(requestId) },
                launch { loadHomeRecent(requestId) },
            )
            jobs.joinAll()
            if (requestId == homeRequestId) {
                _state.update { it.copy(homeLoading = false) }
            }
        }
    }

    /**
     * 首页媒体库列表与用户偏好（置顶、标签）并行加载：置顶决定哪些库排在最前，
     * 标签决定标签栏内容。两个偏好接口都是单表读取，通常与库列表同一轮到达；
     * 旧服务端没有这些接口时按空偏好处理，首页仍能正常显示。
     */
    private suspend fun loadHomeLibraries(requestId: Long) {
        val (librariesResult, pinnedResult, tagsResult) = coroutineScope {
            val libraries = async { repo.libraries() }
            val pinned = async { repo.pinnedLibraries() }
            val tags = async { repo.libraryTags() }
            Triple(libraries.await(), pinned.await(), tags.await())
        }
        when (librariesResult) {
            is ApiResult.Success -> {
                if (requestId != homeRequestId) return
                val pinnedIds = if (pinnedResult is ApiResult.Success) {
                    pinnedResult.value
                } else {
                    emptyList()
                }
                val tags = if (tagsResult is ApiResult.Success) {
                    tagsResult.value
                } else {
                    emptyList()
                }
                val ordered = LibraryGrouping.orderByPinned(librariesResult.value, pinnedIds)
                _state.update { current ->
                    current.copy(
                        libraries = ordered,
                        pinnedLibraryIds = pinnedIds,
                        libraryTags = tags,
                        // 标签被网页端删除后，本地选中的旧标签要回落到「全部」。
                        selectedLibraryTag = LibraryGrouping.resolveTag(
                            tags,
                            current.selectedLibraryTag,
                        ),
                    )
                }
                loadHomeSections(requestId, ordered)
            }
            is ApiResult.Failure -> reportHomeError(requestId, ErrorMessages.action(librariesResult))
            is ApiResult.NetworkError -> reportHomeError(requestId, "网络不可用，请稍后重试")
            ApiResult.Stale -> Unit
        }
    }

    private suspend fun loadHomeContinueWatching(requestId: Long) {
        when (val result = repo.continueWatching(12)) {
            is ApiResult.Success -> {
                if (requestId != homeRequestId) return
                _state.update { it.copy(continueItems = result.value) }
            }
            is ApiResult.Failure -> reportHomeError(requestId, ErrorMessages.action(result))
            is ApiResult.NetworkError -> reportHomeError(requestId, "网络不可用，请稍后重试")
            ApiResult.Stale -> Unit
        }
    }

    private suspend fun loadHomeRecent(requestId: Long) {
        when (val result = repo.recent(18)) {
            is ApiResult.Success -> {
                if (requestId != homeRequestId) return
                _state.update { it.copy(recentItems = result.value) }
            }
            is ApiResult.Failure -> reportHomeError(requestId, ErrorMessages.action(result))
            is ApiResult.NetworkError -> reportHomeError(requestId, "网络不可用，请稍后重试")
            ApiResult.Stale -> Unit
        }
    }

    /** 已经有内容时不要把首页整页换成错误页，只在空白时提示。 */
    private fun reportHomeError(requestId: Long, message: String) {
        if (requestId != homeRequestId) return
        _state.update { current ->
            val hasContent = current.continueItems.isNotEmpty() ||
                current.recentItems.isNotEmpty() ||
                current.librarySections.isNotEmpty() ||
                current.libraries.isNotEmpty()
            current.copy(homeError = if (hasContent) current.homeError else message)
        }
    }

    /**
     * 首页滑轨渐进加载（与网页端 HomePage 的 `INITIAL_ROWS` 一致）。
     *
     * 首屏只取前 [HOME_SECTION_BATCH] 个库：以前把全部 70+ 个库塞进一个请求
     * （preview_limit=12），响应接近 2MB，比整个首屏其它请求加起来还大。
     * 其余库在用户滚到底部时按批补齐，也可以从「影视」Tab 直接进入。
     */
    private fun loadHomeSections(requestId: Long, libraries: List<LibraryDto>) {
        homeSectionsJob?.cancel()
        // 标签只筛选参与展示的库，不改变置顶/手动顺序。
        homeSectionLibraries = LibraryGrouping.filterByTag(
            libraries.filter { it.enabled },
            _state.value.libraryTags,
            _state.value.selectedLibraryTag,
        )
        homeSectionLoadedCount = 0
        _state.update { it.copy(homeSectionsRemaining = homeSectionLibraries.size) }
        if (homeSectionLibraries.isEmpty()) return
        loadNextHomeSections(requestId, initial = true)
    }

    /**
     * 切换标签栏。清空当前滑轨与轮播后按新标签重新加载首批预览，
     * 避免短暂显示旧标签下的内容。
     */
    fun selectLibraryTag(name: String?) {
        val current = _state.value
        val resolved = LibraryGrouping.resolveTag(current.libraryTags, name)
        if (resolved == current.selectedLibraryTag) return
        homeSectionsJob?.cancel()
        homeSectionLoadedCount = 0
        homeSectionLibraries = emptyList()
        _state.update {
            it.copy(
                selectedLibraryTag = resolved,
                librarySections = emptyList(),
                carouselItems = emptyList(),
                homeSectionsRemaining = 0,
            )
        }
        loadHomeSections(homeRequestId, current.libraries)
    }

    /** 滚动到首页底部时加载下一批滑轨。 */
    fun loadMoreHomeSections() {
        val requestId = homeRequestId
        loadNextHomeSections(requestId, initial = false)
    }

    private fun loadNextHomeSections(requestId: Long, initial: Boolean) {
        if (homeSectionsJob?.isActive == true) return
        val batch = homeSectionLibraries
            .drop(homeSectionLoadedCount)
            .take(HOME_SECTION_BATCH)
        if (batch.isEmpty()) return
        homeSectionsJob = viewModelScope.launch {
            val previews = repo.libraries(
                ids = batch.map { it.id },
                withPreview = true,
                previewLimit = HOME_PREVIEW_LIMIT,
                // 媒体库总数在第一批列表里已经返回过，预览不需要再 COUNT 一遍。
                includeTotal = false,
            )
            if (requestId != homeRequestId) return@launch
            if (previews !is ApiResult.Success) return@launch
            val previewsById = previews.value.associateBy { it.id }
            homeSectionLoadedCount += batch.size
            val loadedSections = batch.mapNotNull { library ->
                val cards = previewCards(previewsById[library.id]?.cards.orEmpty())
                cards.takeIf { it.isNotEmpty() }?.let { LibrarySection(library, it) }
            }
            _state.update { current ->
                // 同一批可能因为重入被重复追加：按库 id 去重并保持顺序。
                val merged = LinkedHashMap<String, LibrarySection>()
                (current.librarySections + loadedSections).forEach { section ->
                    merged[section.library.id] = section
                }
                val carousel = if (initial) {
                    previewCards(
                        previews.value
                            .filter { it.carouselEnabled }
                            .flatMap { it.cards },
                        limit = CAROUSEL_MAX_ITEMS,
                    )
                } else {
                    emptyList()
                }
                val fallbackCarousel = if (current.selectedLibraryTag == null) {
                    previewCards(current.recentItems, limit = CAROUSEL_MAX_ITEMS)
                } else {
                    // 选中标签时「最近添加」可能来自其它标签，不能拿来补轮播。
                    emptyList()
                }
                current.copy(
                    carouselItems = carousel.ifEmpty { fallbackCarousel }.ifEmpty { current.carouselItems },
                    librarySections = merged.values.toList(),
                    homeSectionsRemaining = (homeSectionLibraries.size - homeSectionLoadedCount)
                        .coerceAtLeast(0),
                    // 预览卡片同时用于媒体库封面：服务端没有自定义 cover_url 时，
                    // 用库内作品的剧照/海报兜底，避免媒体库卡片只剩纯色占位。
                    libraries = current.libraries.map { library ->
                        val cards = previewsById[library.id]?.cards.orEmpty()
                        if (cards.isEmpty()) library else library.copy(cards = cards)
                    },
                )
            }
        }
    }

    /**
     * 为缺少封面的媒体库分批补齐预览卡片（只用于封面兜底，因此每库取更少的
     * 卡片）。分批而不是一次拉全部：单个响应小、失败影响面小，也不会在首页
     * 已经可用之后再阻塞 1-2 秒。
     */
    private fun loadLibraryCovers() {
        if (libraryCoverJob?.isActive == true) return
        val pending = _state.value.libraries.filter { library ->
            library.enabled && library.coverUrl.isBlank() && library.cards.isEmpty()
        }
        if (pending.isEmpty()) return
        libraryCoverJob = viewModelScope.launch {
            pending.chunked(LIBRARY_COVER_BATCH).forEach { batch ->
                val result = repo.libraries(
                    ids = batch.map { it.id },
                    withPreview = true,
                    previewLimit = LIBRARY_COVER_PREVIEW_LIMIT,
                    includeTotal = false,
                )
                if (result !is ApiResult.Success) return@launch
                val byId = result.value.associateBy { it.id }
                _state.update { current ->
                    current.copy(
                        libraries = current.libraries.map { library ->
                            val cards = byId[library.id]?.cards.orEmpty()
                            if (cards.isEmpty()) library else library.copy(cards = cards)
                        },
                    )
                }
            }
        }
    }

    private fun previewCards(
        cards: List<SeriesCardDto>,
        limit: Int = HOME_PREVIEW_LIMIT,
    ): List<SeriesCardDto> =
        cards.asSequence()
            .filter { it.rep.backdropUrl.isNotBlank() || it.rep.posterUrl.isNotBlank() }
            .distinctBy { it.key.ifBlank { it.rep.id } }
            .take(limit)
            .toList()

    private fun refreshContinueWatching() {
        viewModelScope.launch {
            val result = repo.continueWatching(12)
            if (result is ApiResult.Success) {
                _state.update { it.copy(continueItems = result.value) }
            }
        }
    }

    fun openFavorites() {
        _state.update { it.copy(screen = MediaScreen.Favorites, favoritesError = null) }
        refreshFavorites()
    }

    fun refreshFavorites() {
        _state.update { it.copy(favoritesLoading = true, favoritesError = null) }
        viewModelScope.launch {
            when (val result = repo.favorites()) {
                is ApiResult.Success -> _state.update {
                    it.copy(
                        favoritesLoading = false,
                        favorites = result.value.items.distinctBy { media -> media.id },
                    )
                }
                is ApiResult.Failure -> _state.update {
                    it.copy(
                        favoritesLoading = false,
                        favoritesError = ErrorMessages.action(result),
                    )
                }
                is ApiResult.NetworkError -> _state.update {
                    it.copy(favoritesLoading = false, favoritesError = "网络不可用，请稍后重试")
                }
                ApiResult.Stale -> _state.update { it.copy(favoritesLoading = false) }
            }
        }
    }

    fun removeFavorite(media: MediaDto) {
        val previous = _state.value.favorites
        _state.update {
            it.copy(favorites = previous.filterNot { item -> item.id == media.id })
        }
        viewModelScope.launch {
            when (val result = repo.setFavorite(media.id, false)) {
                is ApiResult.Success -> Unit
                is ApiResult.Failure -> _state.update {
                    it.copy(
                        favorites = previous,
                        favoritesError = ErrorMessages.action(result),
                    )
                }
                is ApiResult.NetworkError -> _state.update {
                    it.copy(favorites = previous, favoritesError = "网络不可用，请稍后重试")
                }
                ApiResult.Stale -> Unit
            }
        }
    }

    fun openHistory() {
        _state.update { it.copy(screen = MediaScreen.History, historyError = null) }
        refreshHistory()
    }

    fun refreshHistory() {
        _state.update { it.copy(historyLoading = true, historyError = null) }
        viewModelScope.launch {
            // 这里必须带 media：列表页要渲染封面/标题/时长，服务端不内嵌
            // media 时每条的 media 都是 null，条目会被下面的过滤整片丢掉。
            when (val result = repo.watchHistory(HISTORY_LIMIT, includeMedia = true)) {
                is ApiResult.Success -> {
                    val visible = result.value.filter { item -> item.media != null }
                    _state.update {
                        it.copy(
                            historyLoading = false,
                            historyItems = visible,
                            // 服务端有记录但都没带 media（媒体已删除/不可见）
                            // 时给出原因，而不是让页面停在「还没有观看记录」。
                            historyError = if (visible.isEmpty() && result.value.isNotEmpty()) {
                                "有 ${result.value.size} 条观看记录，但对应的媒体已不可用"
                            } else {
                                null
                            },
                        )
                    }
                }
                is ApiResult.Failure -> _state.update {
                    it.copy(
                        historyLoading = false,
                        historyError = ErrorMessages.action(result),
                    )
                }
                is ApiResult.NetworkError -> _state.update {
                    it.copy(historyLoading = false, historyError = "网络不可用，请稍后重试")
                }
                ApiResult.Stale -> _state.update { it.copy(historyLoading = false) }
            }
        }
    }

    fun playHistory(item: WatchHistoryDto) {
        item.media?.let(::preparePlayback)
    }

    fun removeHistory(item: WatchHistoryDto) {
        // 删除接口按 media_id 工作；缺少 ID 时绝不能退化成“清空全部历史”。
        val mediaId = item.mediaId.ifBlank { item.media?.id.orEmpty() }
        if (mediaId.isBlank()) {
            _state.update { it.copy(historyError = "这条记录缺少媒体信息，无法删除") }
            return
        }
        val previous = _state.value.historyItems
        _state.update {
            it.copy(
                historyItems = previous.filterNot { row ->
                    row.id == item.id || row.mediaId == mediaId
                },
            )
        }
        viewModelScope.launch {
            when (val result = repo.clearWatchHistory(mediaId)) {
                is ApiResult.Success -> refreshContinueWatching()
                is ApiResult.Failure -> _state.update {
                    it.copy(
                        historyItems = previous,
                        historyError = ErrorMessages.action(result),
                    )
                }
                is ApiResult.NetworkError -> _state.update {
                    it.copy(historyItems = previous, historyError = "网络不可用，请稍后重试")
                }
                ApiResult.Stale -> Unit
            }
        }
    }

    fun clearHistory() {
        val previous = _state.value.historyItems
        _state.update { it.copy(historyItems = emptyList()) }
        viewModelScope.launch {
            when (val result = repo.clearWatchHistory(null)) {
                is ApiResult.Success -> {
                    refreshContinueWatching()
                }
                is ApiResult.Failure -> _state.update {
                    it.copy(
                        historyItems = previous,
                        historyError = ErrorMessages.action(result),
                    )
                }
                is ApiResult.NetworkError -> _state.update {
                    it.copy(historyItems = previous, historyError = "网络不可用，请稍后重试")
                }
                ApiResult.Stale -> Unit
            }
        }
    }

    fun openLibrary(library: LibraryDto) {        libraryLoadJob?.cancel()
        _state.update {
            it.copy(
                screen = MediaScreen.Library(library),
                libraryCards = emptyList(),
                libraryTotal = 0,
                libraryPage = 0,
                libraryLoading = false,
                libraryError = null,
                libraryFilter = LibraryFilter(),
                librarySort = LibrarySortSelection(),
                libraryFacets = null,
                libraryFacetsLoading = true,
            )
        }
        loadLibraryFacets(library.id)
        loadMoreLibrary()
    }

    private fun loadLibraryFacets(libraryId: String) {
        viewModelScope.launch {
            when (val result = repo.libraryFacets(libraryId)) {
                is ApiResult.Success -> _state.update {
                    if ((it.screen as? MediaScreen.Library)?.library?.id == libraryId) {
                        it.copy(libraryFacets = result.value, libraryFacetsLoading = false)
                    } else {
                        it
                    }
                }
                else -> _state.update { it.copy(libraryFacetsLoading = false) }
            }
        }
    }

    fun applyLibraryBrowse(filter: LibraryFilter, sort: LibrarySortSelection) {
        libraryLoadJob?.cancel()
        _state.update {
            it.copy(
                libraryFilter = filter,
                librarySort = sort,
                libraryCards = emptyList(),
                libraryTotal = 0,
                libraryPage = 0,
                libraryLoading = false,
                libraryError = null,
            )
        }
        loadMoreLibrary()
    }

    fun resetLibraryBrowse() {
        applyLibraryBrowse(LibraryFilter(), LibrarySortSelection())
    }

    fun toggleLibrarySortDirection() {
        val current = _state.value
        applyLibraryBrowse(
            current.libraryFilter,
            current.librarySort.copy(descending = !current.librarySort.descending),
        )
    }

    fun selectLibrarySort(option: LibrarySort) {
        val current = _state.value
        if (current.librarySort.option == option) {
            toggleLibrarySortDirection()
        } else {
            applyLibraryBrowse(current.libraryFilter, LibrarySortSelection(option, option.defaultDescending))
        }
    }

    fun loadMoreLibrary() {
        val current = _state.value
        val screen = current.screen as? MediaScreen.Library ?: return
        if (current.libraryLoading) return
        if (current.libraryPage > 0 && current.libraryCards.size >= current.libraryTotal) return
        val nextPage = current.libraryPage + 1
        _state.update { it.copy(libraryLoading = true, libraryError = null) }
        libraryLoadJob = viewModelScope.launch {
            val result = repo.librarySeries(
                libraryId = screen.library.id,
                page = nextPage,
                filter = current.libraryFilter,
                sort = current.librarySort,
            )
            if ((_state.value.screen as? MediaScreen.Library)?.library?.id != screen.library.id) {
                return@launch
            }
            when (result) {
                is ApiResult.Success -> {
                    val page = result.value
                    _state.update {
                        it.copy(
                            libraryLoading = false,
                            libraryPage = nextPage,
                            libraryTotal = page.total,
                            libraryCards = if (nextPage == 1) {
                                page.items
                            } else {
                                it.libraryCards + page.items.filterNot { card ->
                                    card.key.isNotBlank() &&
                                        it.libraryCards.any { existing -> existing.key == card.key }
                                }
                            },
                        )
                    }
                }
                is ApiResult.Failure -> _state.update {
                    it.copy(libraryLoading = false, libraryError = ErrorMessages.action(result))
                }
                is ApiResult.NetworkError -> _state.update {
                    it.copy(libraryLoading = false, libraryError = "网络不可用，请稍后重试")
                }
                ApiResult.Stale -> _state.update { it.copy(libraryLoading = false) }
            }
        }
    }

    fun playRandom() {
        val current = _state.value
        val screen = current.screen as? MediaScreen.Library ?: return
        if (current.libraryRandomLoading) return
        _state.update { it.copy(libraryRandomLoading = true, libraryError = null) }
        viewModelScope.launch {
            val result = repo.randomMedia(screen.library.id, current.libraryFilter)
            _state.update { it.copy(libraryRandomLoading = false) }
            when (result) {
                is ApiResult.Success -> preparePlayback(result.value)
                is ApiResult.Failure -> _state.update {
                    it.copy(libraryError = ErrorMessages.action(result))
                }
                is ApiResult.NetworkError -> _state.update {
                    it.copy(libraryError = "网络不可用，请稍后重试")
                }
                ApiResult.Stale -> Unit
            }
        }
    }

    fun onSearchQueryChange(value: String) {
        _state.update {
            it.copy(
                searchQuery = value,
                searchResults = emptyList(),
                searchLoading = value.isNotBlank(),
                searchLoadingMore = false,
                searchError = null,
                searchPage = 0,
                searchTotal = 0,
            )
        }
        searchJob?.cancel()
        if (value.isBlank()) return
        searchJob = viewModelScope.launch {
            delay(350)
            searchNow(value, page = 1, append = false)
        }
    }

    fun submitSearch() {
        searchJob?.cancel()
        val query = _state.value.searchQuery
        if (query.isBlank()) return
        searchJob = viewModelScope.launch { searchNow(query, page = 1, append = false) }
    }

    fun loadMoreSearch() {
        val current = _state.value
        val query = current.searchQuery
        if (query.isBlank() || current.searchLoading || current.searchLoadingMore) return
        if (current.searchPage > 0 && current.searchResults.size >= current.searchTotal) return
        searchJob = viewModelScope.launch {
            searchNow(query, page = current.searchPage + 1, append = true)
        }
    }

    private suspend fun searchNow(query: String, page: Int, append: Boolean) {
        _state.update {
            it.copy(
                searchLoading = !append,
                searchLoadingMore = append,
                searchError = null,
            )
        }
        when (val result = repo.search(query, page)) {
            is ApiResult.Success -> _state.update {
                val merged = if (append) {
                    it.searchResults + result.value.items.filterNot { item ->
                        it.searchResults.any { existing -> existing.id == item.id }
                    }
                } else {
                    result.value.items
                }
                it.copy(
                    searchLoading = false,
                    searchLoadingMore = false,
                    searchResults = merged,
                    searchPage = page,
                    searchTotal = result.value.total,
                )
            }
            is ApiResult.Failure -> _state.update {
                it.copy(searchLoading = false, searchLoadingMore = false, searchError = ErrorMessages.action(result))
            }
            is ApiResult.NetworkError -> _state.update {
                it.copy(searchLoading = false, searchLoadingMore = false, searchError = "网络不可用，请稍后重试")
            }
            ApiResult.Stale -> _state.update {
                it.copy(searchLoading = false, searchLoadingMore = false)
            }
        }
    }

    fun openCard(card: SeriesCardDto) {
        val seriesKey = card.key.takeIf { card.isSeries || card.count > 1 }
        openDetail(card.rep.id, seriesKey, card.libraryId)
    }

    fun openContinue(item: ContinueWatchingDto) {
        preparePlayback(item.media)
    }

    fun openMedia(media: MediaDto) {
        openDetail(media.id, null, media.libraryId)
    }

    fun playMedia(media: MediaDto) {
        preparePlayback(media)
    }

    fun retryDetail() {
        val screen = _state.value.screen as? MediaScreen.Detail ?: return
        loadDetail(screen.mediaId, screen.seriesKey, screen.libraryId)
    }

    private fun openDetail(mediaId: String, seriesKey: String?, libraryId: String?) {
        val returnScreen = _state.value.screen
        pendingDetailPlayId = null
        detailResumeJob?.cancel()
        _state.update {
            it.copy(
                screen = MediaScreen.Detail(mediaId, seriesKey, libraryId),
                detailReturn = returnScreen,
                detail = null,
                episodes = emptyList(),
                favorite = false,
                favoriteError = null,
                detailLoading = true,
                detailError = null,
                detailResumeMs = 0L,
                detailResumeMedia = null,
                detailResumeCompleted = false,
                detailResumeLoading = true,
                selectedVersionId = null,
            )
        }
        loadDetail(mediaId, seriesKey, libraryId)
    }

    private fun loadDetail(mediaId: String, seriesKey: String?, libraryId: String?) {
        val requestId = ++detailRequestId
        detailResumeJob?.cancel()
        // 从播放页返回同一部剧时，pinLocalResumeAfterPlayback() 已经给出了
        // 正确的本地续播目标；不要再用「加载中」把它盖住。
        val pinnedLocal = preferLastPlayedOnNextDetail && lastPlayedMedia?.let { played ->
            played.id == _state.value.detail?.id ||
                _state.value.episodes.any { episode ->
                    episode.id == played.id || episode.versions.any { it.id == played.id }
                }
        } == true
        _state.update {
            it.copy(
                detailLoading = true,
                detailError = null,
                detailResumeLoading = !pinnedLocal,
            )
        }
        viewModelScope.launch {
            // 剧集与观看历史不依赖详情响应，先和 mediaDetail 一起发出去。
            // 以前它们都要等详情回来才启动，慢链路上等于白白多等一个 RTT；
            // 而这三个请求互不依赖，并发才是正常的。
            val episodesDeferred = async {
                if (seriesKey != null && libraryId != null) {
                    repo.seriesEpisodes(libraryId, seriesKey)
                } else {
                    repo.mediaEpisodes(mediaId)
                }
            }
            val historyDeferred = async {
                // 续播只按 media_id 匹配，不需要内嵌 media：300 条带上
                // media 会让响应大出一个数量级，慢链路上直接超时。
                repo.watchHistory(WATCH_HISTORY_SCAN_LIMIT, includeMedia = false)
            }
            val detail = repo.mediaDetail(mediaId)
            if (requestId != detailRequestId) {
                // 已经切到别的详情页：把这两个并发请求一起收掉，别让它们白跑。
                episodesDeferred.cancel()
                historyDeferred.cancel()
                return@launch
            }
            if (detail !is ApiResult.Success) {
                episodesDeferred.cancel()
                historyDeferred.cancel()
                pendingDetailPlayId = null
                _state.update {
                    it.copy(
                        detailLoading = false,
                        detailResumeLoading = false,
                        detailError = when (detail) {
                            is ApiResult.Failure -> ErrorMessages.action(detail)
                            is ApiResult.NetworkError -> "网络不可用，请稍后重试"
                            else -> "加载失败"
                        },
                    )
                }
                return@launch
            }
            // 详情行一到就渲染页面；选集、收藏、续播各自回来再补。
            // 以前要等四个请求全部完成，详情接口偶发 5 秒时整页空白 5 秒。
            _state.update {
                it.copy(
                    detailLoading = false,
                    detail = detail.value,
                )
            }
            val resolvedDetail = detail.value
            coroutineScope {
                launch {
                    val favorite = repo.favoriteStatus(mediaId)
                    if (requestId != detailRequestId) return@launch
                    if (favorite is ApiResult.Success) {
                        _state.update { current ->
                            if (current.detail?.id == resolvedDetail.id) {
                                current.copy(favorite = favorite.value.favourite)
                            } else {
                                current
                            }
                        }
                    }
                }
                val resumeJob = launch {
                    // 剧集与观看历史在详情请求之前就已经发出（见上面两个
                    // async），这里只是等结果。详情页的代表条目可能是 OVA 或
                    // 特别篇，直接读它的 /resume 会把继续播放指到一条旧记录，
                    // 因此要按剧集 ID 集合从历史里挑真正最新的一条。
                    // 剧集接口正常是几百毫秒；卡住时宁可先按「只有代表条目」
                    // 的集合去匹配历史，也不能让「继续播放」跟着一起等。
                    val episodesResult = withTimeoutOrNull(EPISODES_LOOKUP_TIMEOUT_MS) {
                        episodesDeferred.await()
                    }
                    if (requestId != detailRequestId) return@launch
                    val episodes = (episodesResult as? ApiResult.Success)?.value?.items.orEmpty()
                    if (episodesResult is ApiResult.Success) {
                        _state.update { current ->
                            // 用户可能已经切到别的详情页：只更新同一个条目。
                            if (current.detail?.id == resolvedDetail.id) {
                                current.copy(episodes = episodes)
                            } else {
                                current
                            }
                        }
                    }
                    // 观看历史是「整库最近 N 条」的扫描，慢链路上要等服务端
                    // 30 秒读超时才算失败；超过这个上限就按「没有历史」处理，
                    // 后面还有代表条目的 /resume 和本机记录兜底。
                    val historyResult = withTimeoutOrNull(RESUME_LOOKUP_TIMEOUT_MS) {
                        historyDeferred.await()
                    }
                    if (historyResult == null) {
                        DiagnosticsLog.w("Detail", "观看历史解析超时，退回代表条目进度 $mediaId")
                    }
                    if (requestId != detailRequestId) return@launch
                    val episodeIds = buildSet {
                        add(resolvedDetail.id)
                        episodes.forEach { episode ->
                            add(episode.id)
                            episode.versions.forEach { add(it.id) }
                        }
                        resolvedDetail.versions.forEach { add(it.id) }
                    }
                    val latest = (historyResult as? ApiResult.Success)?.value?.let { history ->
                        MediaContinue.latest(history, episodeIds)
                    }
                    // 刚退出播放页时，退出进度上报可能还没到服务端，这次历史
                    // 响应里可能仍是上一集（例如 OVA）。本地缓存是退出时同步
                    // 写入的，只要它属于本剧，就以本地记录为准。
                    val preferLocal = preferLastPlayedOnNextDetail
                    preferLastPlayedOnNextDetail = false
                    val played = if (preferLocal) lastPlayedMedia else null
                    val playedProgress = played?.let { progressStore.read(scope, it.id) }
                    var resumeMedia: MediaDto? = null
                    var resumePositionMs = 0L
                    var resumeCompleted = false
                    if (played != null && played.id in episodeIds) {
                        resumeMedia = episodes.firstOrNull { it.id == played.id } ?: played
                        val duration = playedProgress?.durationMs
                            ?: lastProgressDurationMs.takeIf { lastProgressMediaId == played.id }
                            ?: 0L
                        resumePositionMs = playedProgress?.positionMs
                            ?: _state.value.detailResumeMs.takeIf {
                                _state.value.detailResumeMedia?.id == played.id
                            }
                            ?: lastProgressPositionMs.takeIf { lastProgressMediaId == played.id }
                            ?: 0L
                        resumeCompleted = duration > 0L &&
                            resumePositionMs >= duration - PlaybackPlan.FINISHED_MARGIN_MS
                    } else if (latest != null) {
                        // include_media=false 时历史行没有内嵌 media：先按剧集 ID
                        // 找，再按版本（STRM／不同清晰度）找，最后才退回代表条目。
                        resumeMedia = episodes.firstOrNull { it.id == latest.mediaId }
                            ?: episodes.firstOrNull { episode ->
                                episode.versions.any { it.id == latest.mediaId }
                            }
                            ?: latest.media
                            ?: resolvedDetail
                        resumePositionMs = latest.positionMs
                        resumeCompleted = latest.completed
                    } else {
                        // 历史接口不可用或本剧还没有记录时，退回代表条目自己的进度。
                        val resume = withTimeoutOrNull(RESUME_LOOKUP_TIMEOUT_MS) {
                            repo.resume(mediaId)
                        }
                        if (requestId != detailRequestId) return@launch
                        if (resume is ApiResult.Success) {
                            resumePositionMs = resume.value.positionMs
                            resumeCompleted = resume.value.completed
                            if (resumePositionMs > 0L) resumeMedia = resolvedDetail
                        } else {
                            // 服务端两个接口都拿不到：至少用本机记录的进度，
                            // 按钮仍然显示「继续播放」并能从那里起播。
                            val local = progressStore.read(scope, mediaId)
                            DiagnosticsLog.w(
                                "Detail",
                                "服务端续播不可用，改读本机进度 $mediaId " +
                                    "local=${local?.positionMs ?: -1}",
                            )
                            if (local != null && local.positionMs > 0L) {
                                resumePositionMs = local.positionMs
                                resumeMedia = resolvedDetail
                                val duration = local.durationMs
                                resumeCompleted = duration > 0L &&
                                    local.positionMs >=
                                    duration - PlaybackPlan.FINISHED_MARGIN_MS
                            }
                        }
                    }
                    _state.update { current ->
                        if (current.detail?.id == resolvedDetail.id) {
                            current.copy(
                                detailResumeMs = resumePositionMs,
                                detailResumeMedia = resumeMedia,
                                detailResumeCompleted = resumeCompleted,
                                detailResumeLoading = false,
                            )
                        } else {
                            current
                        }
                    }
                    // 解析期间用户已经点过「继续播放」：现在目标确定了，直接起播。
                    if (pendingDetailPlayId == resolvedDetail.id) {
                        pendingDetailPlayId = null
                        if ((_state.value.screen as? MediaScreen.Detail)?.mediaId ==
                            resolvedDetail.id
                        ) {
                            playDetailNow()
                        }
                    }
                }
                detailResumeJob = resumeJob
                // 上面任何一步提前返回、抛异常或这一轮被新的详情页顶掉，
                // 都不能把「正在获取续播…」留在按钮上：解析一结束就说明
                // 可以用已经拿到的进度起播了。
                resumeJob.invokeOnCompletion {
                    if (requestId != detailRequestId) return@invokeOnCompletion
                    _state.update { current ->
                        if (current.detail?.id == resolvedDetail.id && current.detailResumeLoading) {
                            current.copy(detailResumeLoading = false)
                        } else {
                            current
                        }
                    }
                }
            }
        }
    }

    fun selectVersion(media: MediaDto?) {
        _state.update { it.copy(selectedVersionId = media?.id) }
    }

    fun playDetail() {
        val detail = _state.value.detail ?: return
        if (!_state.value.detailResumeLoading) {
            playDetailNow()
            return
        }
        // 续播目标还在解析：记住这次点击，解析完就按正确的那一集起播。
        // 直接播放代表条目会又回到 OVA，这正是之前的问题。
        if (pendingDetailPlayId == detail.id) return
        pendingDetailPlayId = detail.id
        // 但解析要等「剧集 + 整库观看历史」两个请求回来（慢链路上各有一个
        // RTT，超时上限 8/12 秒），这期间按钮一直显示「正在获取续播…」、
        // 点了也不动，比播放历史页「点一下就播」慢得多。这里只再等一小会儿，
        // 超时就用当前已知的目标（上次本地进度 / 代表条目）起播；解析结果
        // 仍会写回详情页，返回时看到的就是正确的续播集。
        viewModelScope.launch {
            withTimeoutOrNull(RESUME_PLAY_GRACE_MS) { detailResumeJob?.join() }
            if (pendingDetailPlayId != detail.id) return@launch
            pendingDetailPlayId = null
            if ((_state.value.screen as? MediaScreen.Detail)?.mediaId != detail.id) return@launch
            if (_state.value.detail?.id != detail.id) return@launch
            playDetailNow()
        }
    }

    private fun playDetailNow() {
        val detail = _state.value.detail ?: return
        // 「继续播放」指向本剧最新看的那一集，而不是详情代表条目自己。
        val resumeMedia = _state.value.detailResumeMedia
        if (resumeMedia != null && resumeMedia.id != detail.id) {
            preparePlayback(resumeMedia)
            return
        }
        val version = detail.versions.firstOrNull { it.id == _state.value.selectedVersionId }
            ?: resumeMedia
            ?: detail
        preparePlayback(version)
    }

    fun playEpisode(episode: MediaDto) {
        preparePlayback(episode)
    }

    private fun preparePlayback(media: MediaDto) {
        val requestId = ++playbackRequestId
        // 用户已经明确选了某一集：取消等待中的「继续播放」自动起播。
        pendingDetailPlayId = null
        lastPlayedMedia = media
        DiagnosticsLog.i("Play", "准备播放 ${media.id} 《${media.title}》")
        val episodes = _state.value.episodes
        val currentIndex = episodes.indexOfFirst { it.id == media.id }
        val next = if (currentIndex >= 0) episodes.getOrNull(currentIndex + 1) else null
        lastNextMedia = next
        val current = _state.value
        // 从播放页切下一集时保留最初的返回目标，避免返回一个已经不存在的播放页。
        val returnScreen = if (current.screen is MediaScreen.Player) {
            current.playerReturn
        } else {
            current.screen
        }
        _state.update {
            it.copy(
                screen = MediaScreen.Player(media.id, media.title),
                playerReturn = returnScreen,
                playerRequest = null,
                playerLoading = true,
                playerError = null,
                danmaku = it.danmaku.copy(
                    loading = true,
                    comments = emptyList(),
                    candidates = emptyList(),
                    alternatives = emptyList(),
                    matchLabel = null,
                    manualKeyword = null,
                    mergedSources = 0,
                    error = null,
                    loadedMediaId = null,
                ),
            )
        }
        // 弹幕识别最慢（服务端要串行访问上游，冷启动 6-12 秒），与播放地址
        // 并行发起：以前是起播之后才请求，等于把这段延迟整个串在播放后面。
        // 进入播放页属于自动加载：此时服务端返回的开关就是该用户的权威状态。
        loadDanmaku(media.id, syncEnabled = true)
        viewModelScope.launch {
            val accessToken = credentialStore.read(scope)?.accessToken
            val info = repo.playbackInfo(media.id)
            if (requestId != playbackRequestId) return@launch

            if (info !is ApiResult.Success) {
                DiagnosticsLog.w(
                    "Play",
                    "获取播放地址失败 ${media.id} " +
                        when (info) {
                            is ApiResult.Failure -> "HTTP ${info.status} ${info.code}"
                            is ApiResult.NetworkError -> "网络错误：${info.message}"
                            else -> "结果已失效"
                        },
                )
                _state.update {
                    it.copy(
                        playerLoading = false,
                        playerError = when (info) {
                            is ApiResult.Failure -> ErrorMessages.action(info)
                            is ApiResult.NetworkError -> "网络不可用，请稍后重试"
                            else -> "无法获取播放地址"
                        },
                    )
                }
                return@launch
            }

            val infoValue = info.value
            // 新服务端在 /playback/{id}/info 里直接带续播进度和外挂字幕，
            // 起播路径从 3 个请求降到 1 个；老服务端没有这两个字段时再按
            // 原路径补拉，保证兼容。
            val resumeValue = infoValue.resume
                ?: (repo.resume(media.id) as? ApiResult.Success)?.value
            val cached = progressStore.read(scope, media.id)
            val duration = resumeValue?.durationMs
                ?.takeIf { it > 0 }
                ?: (media.durationSec * 1000L)
            val start = PlaybackPlan.startPosition(
                serverPositionMs = resumeValue?.positionMs ?: 0L,
                cachedPositionMs = cached?.positionMs ?: 0L,
                durationMs = duration,
                completed = resumeValue?.completed == true,
            )

            // App 只使用直链：不请求 HLS/转码地址，解码全部交给本机。
            // 服务端已经换好最终直链时优先用它：播放器直接连 CDN，省掉
            // /api/stream 的 302 往返（跨境链路上等于一次完整建连）。
            // 直链是跨域的，绝不能把访问令牌拼进去。
            val directUrl = infoValue.directUrl?.trim()?.takeIf { it.isNotEmpty() }
            val serverStreamUrl = absolute(infoValue.streamUrl)
                ?.let { PlaybackUrls.withAccessToken(it, accessToken) }
            val streamUrl = directUrl ?: serverStreamUrl
            if (streamUrl == null) {
                DiagnosticsLog.w("Play", "服务器没有返回直链 ${media.id}")
                _state.update {
                    it.copy(
                        playerLoading = false,
                        playerError = "服务器没有返回直链播放地址（App 仅使用本机解码）",
                    )
                }
                return@launch
            }
            // 直连被 CDN 403 时的兜底：让服务端把同一条流转发给客户端。
            // 只有走 /api/stream 的服务器条目才有这个入口。
            val proxyUrl = serverStreamUrl?.let { PlaybackUrls.withSameOriginProxy(it) }
            // 比中转更优先的一层：服务端重新换链后 302 到新直链，客户端仍然
            // 直连 CDN。115 直链 30 分钟就过期，缓存里的地址失效时用它兜底。
            val refreshUrl = serverStreamUrl?.let { PlaybackUrls.withFreshLink(it) }

            // 只做能力提示，不再据此切换服务端转码。
            val decodeAssessment = withContext(Dispatchers.Default) {
                codecSupport.assess(media)
            }
            val decoderNote = decodeAssessment.note

            val rawTracks = infoValue.subtitles
                ?: (repo.subtitles(media.id, includeEmbedded = false) as? ApiResult.Success)
                    ?.value
                    ?.tracks
                ?: emptyList()
            val allSubtitles = rawTracks
                .asSequence()
                .mapNotNull { track -> toPlaybackSubtitle(media.id, track, accessToken) }
                .distinctBy { it.key }
                .toList()
            // 弹幕转存的 ASS 一条弹幕一个事件，整份下载加解析会占掉几十 MB
            // Java 堆；App 有自己的弹幕渲染器，这类文件不当作外挂字幕加载。
            val subtitles = allSubtitles.filterNot { it.danmaku }
            val skippedDanmaku = allSubtitles.size - subtitles.size
            val imageSubtitles = imageSubtitleLabels(rawTracks)

            DiagnosticsLog.i(
                "Play",
                "起播 ${media.id} start=${start}ms duration=${duration}ms " +
                    "subtitles=${subtitles.size} danmakuSkipped=$skippedDanmaku " +
                    "decoder=$decoderNote ${DiagnosticsLog.heapSummary()}",
            )

            _state.update {
                it.copy(
                    playerLoading = false,
                    playerRequest = PlaybackRequest(
                        mediaId = media.id,
                        title = media.title,
                        subtitle = listOf(media.displayEpisode, media.episodeTitle)
                            .filter { it.isNotBlank() }
                            .joinToString(" ")
                            .ifBlank { media.title },
                        streamUrl = streamUrl,
                        proxyUrl = proxyUrl,
                        refreshUrl = refreshUrl,
                        startPositionMs = start,
                        durationMs = duration,
                        subtitles = subtitles,
                        imageSubtitles = imageSubtitles,
                        decoderNote = decoderNote,
                        nextEpisode = next?.let { item ->
                            PlaybackNext(
                                mediaId = item.id,
                                title = item.displayEpisode.ifBlank { item.episodeTitle }.ifBlank { item.title },
                            )
                        },
                        episodes = episodes.map { item ->
                            PlaybackEpisode(
                                mediaId = item.id,
                                label = if (item.episodeNum > 0) {
                                    "第 ${item.episodeNum} 集"
                                } else {
                                    item.displayEpisode.ifBlank { item.title }
                                },
                                title = item.episodeTitle.ifBlank { item.title },
                                imageUrl = MediaImageUrls.backdrop(
                                    origin,
                                    item.backdropUrl.ifBlank { item.posterUrl },
                                    width = 480,
                                    height = 270,
                                ),
                                durationMs = item.durationSec.coerceAtLeast(0) * 1_000L,
                            )
                        },
                    ),
                )
            }
        }
    }

    fun playNextEpisode() {
        lastNextMedia?.let(::preparePlayback)
    }

    /** 播放页分集条选择：按 mediaId 在当前剧集列表里重新起播。 */
    fun playEpisodeById(mediaId: String) {
        if (_state.value.playerRequest?.mediaId == mediaId) return
        val target = _state.value.episodes.firstOrNull { it.id == mediaId } ?: return
        preparePlayback(target)
    }

    // ── 弹幕 ──

    /**
     * 通过服务端 `/api/danmaku/:id` 识别并拉取弹幕。服务端会依次尝试
     * 哈希匹配、元数据搜索和文件名搜索；[episodeId] 用于用户从候选里选定
     * 具体弹幕库后直接拉取，[keyword] 则用于手动搜索：服务端会跳过哈希和
     * 文件名识别，只按这个词 + 当前集数查弹幕库。
     *
     * [resetKeyword] 为 true 表示这次是自动匹配，要清掉面板里残留的手动词。
     *
     * [syncEnabled] 为 true 时把服务端返回的 `enabled` 采纳为本地开关。只有
     * 「进入播放页的自动加载」和「手动重新加载」才该这么做：用户刚点过开关
     * 之后，本地状态才是最新的，不能被这次响应覆盖回去（否则一旦回源拿到
     * 旧值，开关会立刻弹回关闭）。
     */
    private fun loadDanmaku(
        mediaId: String,
        episodeId: Long? = null,
        keyword: String? = null,
        resetKeyword: Boolean = false,
        syncEnabled: Boolean = false,
    ) {
        val requestId = ++danmakuRequestId
        val manualKeyword = keyword?.trim()?.takeIf { it.isNotEmpty() }
        _state.update {
            val replacing = episodeId != null || manualKeyword != null || resetKeyword
            it.copy(
                danmaku = it.danmaku.copy(
                    loading = true,
                    error = null,
                    // 手动选库或换关键词时旧的候选列表立即失效，避免面板里重复点击。
                    candidates = if (episodeId != null || manualKeyword != null) {
                        emptyList()
                    } else {
                        it.danmaku.candidates
                    },
                    // 换关键词/换库后旧弹幕已经不对应当前匹配，先清空再加载。
                    comments = if (replacing) emptyList() else it.danmaku.comments,
                    alternatives = if (replacing) emptyList() else it.danmaku.alternatives,
                    matchLabel = if (replacing) null else it.danmaku.matchLabel,
                    mergedSources = if (replacing) 0 else it.danmaku.mergedSources,
                    loadedMediaId = if (replacing) null else it.danmaku.loadedMediaId,
                    manualKeyword = when {
                        manualKeyword != null -> manualKeyword
                        resetKeyword -> null
                        else -> it.danmaku.manualKeyword
                    },
                ),
            )
        }
        viewModelScope.launch {
            val result = repo.danmaku(mediaId, keyword = manualKeyword, episodeId = episodeId)
            if (requestId != danmakuRequestId) return@launch
            if ((_state.value.screen as? MediaScreen.Player)?.mediaId != mediaId) return@launch
            when (result) {
                is ApiResult.Success -> {
                    val payload = result.value
                    // 弹幕原始体积和条数要留痕：合并多来源时这是最容易把堆吃满的一项。
                    val rawChars = payload.raw.length
                    val oversized = rawChars > DanmakuParser.MAX_RAW_CHARS
                    val comments = if (payload.enabled && payload.raw.isNotBlank() && !oversized) {
                        DiagnosticsLog.i(
                            "Danmaku",
                            "解析开始 raw=${rawChars / 1024}K字符 " + DiagnosticsLog.heapSummary(),
                        )
                        withContext(Dispatchers.Default) {
                            DanmakuParser.parse(payload.raw, payload.sourceType)
                        }
                    } else {
                        if (oversized) {
                            DiagnosticsLog.w(
                                "Danmaku",
                                "弹幕原文过大（${rawChars / 1024}K字符，上限 " +
                                    "${DanmakuParser.MAX_RAW_CHARS / 1024}K），已跳过本次弹幕 " +
                                    DiagnosticsLog.heapSummary(),
                            )
                        }
                        emptyList()
                    }
                    DiagnosticsLog.i(
                        "Danmaku",
                        "匹配 ${payload.animeTitle}/${payload.episodeTitle} " +
                            "raw=${rawChars / 1024}K字符 merged=${payload.mergedSources} " +
                            "条数=${comments.size} ${DiagnosticsLog.heapSummary()}",
                    )
                    val label = listOf(payload.animeTitle, payload.episodeTitle)
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                        .ifBlank { null }
                    _state.update { current ->
                        if ((current.screen as? MediaScreen.Player)?.mediaId != mediaId) {
                            current
                        } else {
                            current.copy(
                                danmaku = current.danmaku.copy(
                                    loading = false,
                                    // 只有自动加载/手动重载才采纳服务端的开关；
                                    // 用户刚操作的开关以本地为准，别被响应翻回去。
                                    enabled = if (syncEnabled) {
                                        payload.enabled
                                    } else {
                                        current.danmaku.enabled
                                    },
                                    opacity = payload.opacity.toFloatOrNull()
                                        ?.coerceIn(0.1f, 1f)
                                        ?: current.danmaku.opacity,
                                    fontScale = ((payload.fontSize.toFloatOrNull() ?: 24f) / 24f)
                                        .coerceIn(0.6f, 2f),
                                    area = payload.area.toFloatOrNull()
                                        ?.coerceIn(0.1f, 1f)
                                        ?: current.danmaku.area,
                                    comments = comments,
                                    candidates = payload.candidates,
                                    alternatives = payload.alternatives,
                                    matchLabel = label,
                                    mergedSources = payload.mergedSources,
                                    error = null,
                                    loadedMediaId = mediaId,
                                ),
                            )
                        }
                    }
                }
                is ApiResult.Failure -> _state.update {
                    it.copy(
                        danmaku = it.danmaku.copy(
                            loading = false,
                            error = when {
                                result.status == 404 -> "没有找到匹配的弹幕"
                                result.status == 401 || result.status == 403 ->
                                    "弹幕加载失败，请检查登录状态"
                                else -> "弹幕加载失败（HTTP ${result.status}）"
                            },
                        ),
                    )
                }
                is ApiResult.NetworkError -> _state.update {
                    it.copy(
                        danmaku = it.danmaku.copy(
                            loading = false,
                            error = "网络不可用，弹幕加载失败",
                        ),
                    )
                }
                ApiResult.Stale -> _state.update {
                    it.copy(danmaku = it.danmaku.copy(loading = false))
                }
            }
        }
    }

    /** 重新识别并加载当前视频的弹幕（面板里的“重新加载”）。 */
    fun reloadDanmaku() {
        val mediaId = (_state.value.screen as? MediaScreen.Player)?.mediaId ?: return
        // 手动搜索过就按同一个关键词重试，否则走自动匹配。用户显式要求重载
        // 时以服务端状态为准，把开关同步回本地。
        loadDanmaku(mediaId, keyword = _state.value.danmaku.manualKeyword, syncEnabled = true)
    }

    /** 用用户输入的关键词重新搜索弹幕；空白输入等同于恢复自动匹配。 */
    fun searchDanmaku(keyword: String) {
        val mediaId = (_state.value.screen as? MediaScreen.Player)?.mediaId ?: return
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) {
            resetDanmakuMatch()
            return
        }
        loadDanmaku(mediaId, keyword = trimmed)
    }

    /** 清除手动关键词与手动选库，重新按视频名自动匹配。 */
    fun resetDanmakuMatch() {
        val mediaId = (_state.value.screen as? MediaScreen.Player)?.mediaId ?: return
        loadDanmaku(mediaId, resetKeyword = true)
    }

    /** 用户从候选列表里选定一个具体弹幕库。 */
    fun selectDanmakuLibrary(episodeId: Long) {
        if (episodeId <= 0L) return
        val mediaId = (_state.value.screen as? MediaScreen.Player)?.mediaId ?: return
        loadDanmaku(mediaId, episodeId = episodeId)
    }

    /** 显示/隐藏弹幕；打开时若还没有数据会先保存开关再重新拉取。 */
    fun setDanmakuEnabled(enabled: Boolean) {
        _state.update { it.copy(danmaku = it.danmaku.copy(enabled = enabled)) }
        // 开关与渲染参数各用各的任务。以前两者共用一个 Job 相互 cancel()，
        // 用户在开关后立刻拖透明度时，「启用」这次写回会被直接取消，服务端
        // 收不到请求 —— 与「关掉后 App 打不开」是同一类丢状态问题。
        danmakuToggleJob?.cancel()
        danmakuToggleJob = viewModelScope.launch {
            delay(DANMAKU_TOGGLE_PERSIST_DELAY_MS)
            // 只提交开关：把 opacity/fontSize/area 一起带上会在本地状态被
            // 旧缓存污染时反写覆盖服务端已保存的渲染参数。
            val saved = repo.updateDanmakuSettings(DanmakuSettingsPatchDto(enabled = enabled))
            if (saved !is ApiResult.Success) {
                _state.update {
                    it.copy(
                        danmaku = it.danmaku.copy(
                            error = "弹幕开关保存失败，请稍后重试",
                        ),
                    )
                }
                return@launch
            }
            if (!enabled) return@launch
            val current = _state.value
            val mediaId = (current.screen as? MediaScreen.Player)?.mediaId ?: return@launch
            if (current.danmaku.comments.isEmpty() &&
                current.danmaku.candidates.isEmpty() &&
                !current.danmaku.loading
            ) {
                // 不采纳响应里的 enabled：这次是用户刚把它打开的。
                loadDanmaku(mediaId, keyword = current.danmaku.manualKeyword)
            }
        }
    }

    /** 调整弹幕透明度、字号或显示区域，并节流写回服务端偏好。 */
    fun setDanmakuRenderOptions(opacity: Float, fontScale: Float, area: Float) {
        _state.update {
            it.copy(
                danmaku = it.danmaku.copy(
                    opacity = opacity.coerceIn(0.1f, 1f),
                    fontScale = fontScale.coerceIn(0.6f, 2f),
                    area = area.coerceIn(0.1f, 1f),
                ),
            )
        }
        danmakuRenderJob?.cancel()
        danmakuRenderJob = viewModelScope.launch {
            delay(DANMAKU_RENDER_PERSIST_DELAY_MS)
            // 渲染参数不涉及开关：只提交这三项，避免顺手把 enabled 写回服务端。
            val current = _state.value.danmaku
            repo.updateDanmakuSettings(
                current.toRenderSettingsPatch(),
            )
        }
    }

    private fun DanmakuUiState.toRenderSettingsPatch(): DanmakuSettingsPatchDto =
        DanmakuSettingsPatchDto(
            opacity = opacity,
            fontSize = (STANDARD_DANMAKU_FONT * fontScale).roundToInt().coerceIn(10, 96),
            area = area,
        )

    /**
     * 直连播放模式下只接受文本字幕。普通格式走服务端转出的 WebVTT；
     * ASS/SSA 额外保留原文件地址，让内核按字幕自带样式渲染。
     * PGS/DVD 等图片字幕需要位图渲染器，Media3 不支持，直接忽略。
     */
    private fun toPlaybackSubtitle(
        mediaId: String,
        track: SubtitleTrackDto,
        accessToken: String?,
    ): PlaybackSubtitle? {
        if (track.burnIn) return null
        if (!track.renderable || track.path.isBlank()) return null
        val codec = track.codec.trim().lowercase()
        // ASS/SSA 的样式只存在于原文件里：服务端的 VTT 接口会把标签全部剥掉，
        // 因此额外给出 /ass 地址，交给内置 libass 的 LibVLC 内核渲染。
        val assStyled = codec == "ass" || codec == "ssa" ||
            track.delivery.equals("ass", ignoreCase = true)
        return PlaybackSubtitle(
            lang = track.lang.ifBlank { "und" },
            // 服务端对外挂字幕只给 `chs` 这类文件名后缀，这里折成可读名称。
            label = SubtitleLabel.display(
                rawLabel = track.label,
                lang = track.lang,
                source = track.source,
                assStyled = assStyled,
            ),
            url = PlaybackUrls.subtitleUrl(origin, mediaId, track.path, accessToken),
            assUrl = if (assStyled) {
                PlaybackUrls.assSubtitleUrl(origin, mediaId, track.path, accessToken)
            } else {
                null
            },
            codec = codec,
            // 只看文件名，避免媒体库目录本身叫「弹幕」时把所有字幕都误判。
            danmaku = SubtitleLabel.isDanmaku(
                track.label,
                track.lang,
                track.path.substringAfterLast('/').substringAfterLast('\\'),
            ),
        )
    }

    private fun imageSubtitleLabels(tracks: List<SubtitleTrackDto>): List<String> =
        tracks.asSequence()
            .filter { it.burnIn }
            .map {
                SubtitleLabel.languageName(it.lang)
                    ?: it.label.ifBlank { it.lang }.ifBlank { "图片字幕" }
            }
            .distinct()
            .toList()

    fun retryPlayback() {
        lastPlayedMedia?.let(::preparePlayback)
    }

    fun onPlayerFailed(message: String) {
        DiagnosticsLog.w("Play", "播放器报错：$message")
        _state.update { it.copy(playerError = message) }
    }

    /**
     * 播放进度回调。播放器每 5 秒调用一次，这里先落本地，再按 15 秒节流
     * 同步服务端；暂停、结束、退出时 [force] 为 true 立即同步。
     */
    fun reportProgress(
        mediaId: String,
        positionMs: Long,
        durationMs: Long,
        force: Boolean = false,
    ) {
        if (positionMs <= 0L || mediaId.isBlank()) return
        lastProgressMediaId = mediaId
        lastProgressPositionMs = positionMs
        lastProgressDurationMs = durationMs
        progressStore.save(scope, mediaId, positionMs, durationMs)
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastServerSyncAt < SERVER_SYNC_INTERVAL_MS) return
        lastServerSyncAt = now
        viewModelScope.launch {
            repo.reportProgress(mediaId, positionMs, durationMs)
        }
    }

    fun toggleFavorite() {
        val media = _state.value.detail ?: return
        val target = !_state.value.favorite
        _state.update { it.copy(favorite = target, favoriteError = null) }
        viewModelScope.launch {
            when (val result = repo.setFavorite(media.id, target)) {
                is ApiResult.Success -> {
                    val favorite = result.value.favourite
                    _state.update { current ->
                        current.copy(
                            favorite = favorite,
                            favoriteError = null,
                            favorites = when {
                                favorite && current.favorites.none { it.id == media.id } ->
                                    listOf(media) + current.favorites
                                !favorite ->
                                    current.favorites.filterNot { it.id == media.id }
                                else -> current.favorites
                            },
                        )
                    }
                }
                is ApiResult.Failure -> _state.update {
                    it.copy(
                        favorite = !target,
                        favoriteError = ErrorMessages.action(result),
                    )
                }
                is ApiResult.NetworkError -> _state.update {
                    it.copy(
                        favorite = !target,
                        favoriteError = "网络不可用，请稍后重试",
                    )
                }
                ApiResult.Stale -> _state.update { it.copy(favorite = !target) }
            }
        }
    }

    /**
     * 退出播放页后立刻把「继续播放」指向刚看的那一集。
     *
     * 这一步不依赖服务端：播放器的 leavePlayer() 已同步写入本地进度，而
     * 退出上报的 POST 可能比详情页的观看历史请求更晚到达。先写状态，
     * 后续历史解析也会优先采用这条本地记录（[preferLastPlayedOnNextDetail]）。
     */
    private fun pinLocalResumeAfterPlayback() {
        val played = lastPlayedMedia ?: return
        val cached = progressStore.read(scope, played.id)
        val positionMs = cached?.positionMs
            ?: lastProgressPositionMs.takeIf { lastProgressMediaId == played.id }
            ?: 0L
        if (positionMs <= 0L) return
        val durationMs = cached?.durationMs
            ?: lastProgressDurationMs.takeIf { lastProgressMediaId == played.id }
            ?: 0L
        preferLastPlayedOnNextDetail = true
        _state.update { current ->
            current.copy(
                detailResumeMedia = played,
                detailResumeMs = positionMs,
                detailResumeCompleted = durationMs > 0L &&
                    positionMs >= durationMs - PlaybackPlan.FINISHED_MARGIN_MS,
                detailResumeLoading = false,
            )
        }
    }

    fun back() {
        val current = _state.value
        val leavingPlayer = current.screen is MediaScreen.Player
        if (leavingPlayer) {
            playbackRequestId++
            danmakuRequestId++
            // 播放器已经在 leavePlayer() 里同步写入了本地进度；这里先把
            // 「继续播放」目标切成刚看的那一集，详情页一出现就是对的。
            // 服务端历史可能还在处理退出上报，不能让它抢在前面。
            pinLocalResumeAfterPlayback()
            refreshContinueWatching()
        }
        if (current.screen is MediaScreen.Detail) {
            detailRequestId++
            pendingDetailPlayId = null
            detailResumeJob?.cancel()
        }
        val next = when (current.screen) {
            is MediaScreen.Player -> {
                refreshContinueWatching()
                current.playerReturn
            }
            is MediaScreen.Detail -> current.detailReturn
            is MediaScreen.Library -> MediaScreen.Tabs
            MediaScreen.Favorites -> MediaScreen.Tabs
            MediaScreen.History -> MediaScreen.Tabs
            MediaScreen.Tabs -> MediaScreen.Tabs
        }
        _state.update {
            it.copy(
                screen = next,
                playerRequest = null,
                playerError = null,
                playerLoading = false,
                // 保留用户的开关/外观偏好，清掉属于上一部视频的弹幕内容。
                danmaku = if (leavingPlayer) {
                    it.danmaku.copy(
                        loading = false,
                        comments = emptyList(),
                        candidates = emptyList(),
                        alternatives = emptyList(),
                        matchLabel = null,
                        manualKeyword = null,
                        mergedSources = 0,
                        error = null,
                        loadedMediaId = null,
                    )
                } else {
                    it.danmaku
                },
            )
        }
        // 从详情/播放返回收藏或历史时刷新，保证收藏状态和进度是最新的。
        if (next == MediaScreen.Favorites) refreshFavorites()
        if (next == MediaScreen.History) refreshHistory()
        // 从播放页回到详情页时重新取一次续播：用户刚看完的那一集才是
        // 新的「继续播放」目标，不能沿用进播放页之前的记录。
        if (leavingPlayer) {
            (next as? MediaScreen.Detail)?.let { detail ->
                loadDetail(detail.mediaId, detail.seriesKey, detail.libraryId)
            }
        }
    }

    fun createImageLoader(context: Context): ImageLoader {
        // 派生自共享客户端：复用同一个连接池 / Dispatcher / 缓存，图片请求
        // 不必再单独做一次 DNS + TLS。以前每个页面都会建一个全新客户端，
        // 海报墙第一屏等于多开五六条 TLS 连接。
        val client = httpClient.newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                val token = if (request.url.toString().startsWith(origin)) {
                    credentialStore.read(scope)?.accessToken
                } else {
                    null
                }
                if (token.isNullOrBlank()) {
                    chain.proceed(request)
                } else {
                    chain.proceed(
                        request.newBuilder()
                            .header("Authorization", "Bearer $token")
                            .build()
                    )
                }
            }
            .build()
        return ImageLoader.Builder(context)
            .okHttpClient(client)
            .crossfade(true)
            // Coil 默认用 memory class 的 25%（本机约 64MB）做内存缓存，和
            // ExoPlayer 的采样缓冲、弹幕模型抢同一块 256MB 的 Java 堆；
            // 海报缩略图用不着这么多，固定上限。
            .memoryCache {
                MemoryCache.Builder(context)
                    .maxSizeBytes(IMAGE_CACHE_BYTES)
                    .build()
            }
            .build()
            .also(MediaImageLoaders::register)
    }

    private fun absolute(path: String?): String? {
        val value = path?.trim().orEmpty()
        if (value.isEmpty()) return null
        return if (value.startsWith("http://") || value.startsWith("https://")) {
            value
        } else {
            origin + (if (value.startsWith("/")) value else "/$value")
        }
    }

    class Factory(
        private val repository: MediaRepository,
        private val origin: String,
        private val scope: AccountScope,
        private val credentialStore: CredentialStore,
        private val progressStore: WatchProgressStore,
        private val codecSupport: DeviceCodecSupport,
        private val httpClient: OkHttpClient,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(MediaViewModel::class.java))
            return MediaViewModel(
                repository,
                origin,
                scope,
                credentialStore,
                progressStore,
                codecSupport,
                httpClient,
            ) as T
        }
    }

    private companion object {
        /** 服务端进度同步间隔；播放器按 5 秒回调，这里做节流。 */
        const val SERVER_SYNC_INTERVAL_MS = 15_000L

        /** 首页轮播最多展示的条目数。 */
        const val CAROUSEL_MAX_ITEMS = 10

        /** 首页每个媒体库滑轨的预览条数。 */
        const val HOME_PREVIEW_LIMIT = 12

        /**
         * 首页滑轨每批加载多少个媒体库。
         *
         * 这个数字决定单次预览请求的体积：库越多，一次拉回的卡片越多
         * （70 个库 × 12 张 ≈ 2MB）。网页端首页同样是先检视 3 个库、随滚动
         * 逐步加载（HomePage.tsx 的 INITIAL_ROWS）。
         */
        const val HOME_SECTION_BATCH = 8

        /** 媒体库索引封面兜底：每批请求几个库，以及每库取几张卡片。 */
        const val LIBRARY_COVER_BATCH = 10
        const val LIBRARY_COVER_PREVIEW_LIMIT = 4

        /** 观看历史一次加载的条数；服务端上限为 500。 */
        const val HISTORY_LIMIT = 200

        /**
         * 详情页为「继续播放」扫描的观看历史条数。
         *
         * 必须覆盖用户最近看过的所有剧集，否则很久没看的剧会被误判为
         * 「没有记录」而退回代表条目的旧进度。
         */
        const val WATCH_HISTORY_SCAN_LIMIT = 300

        /**
         * 详情页解析「继续播放」时，单个网络步骤最多等多久。
         *
         * 这两个请求在慢链路上会一路耗到 OkHttp 的 30 秒读超时，按钮就挂着
         * 「正在获取续播…」不动；超过这个上限就按「拿不到」降级处理。
         */
        const val RESUME_LOOKUP_TIMEOUT_MS = 8_000L

        /**
         * 详情页点击播放时，等「续播目标解析」的最长时间。
         *
         * 解析要串上剧集与观看历史两个请求，慢链路上能拖到十几秒；超过这个
         * 上限就先用已知目标起播，不再让按钮停在「正在获取续播…」。
         */
        const val RESUME_PLAY_GRACE_MS = 800L

        /** 选集只影响「最新一集」落在哪一条，超时后按只有代表条目处理。 */
        const val EPISODES_LOOKUP_TIMEOUT_MS = 12_000L

        /** 服务端默认弹幕字号；本地缩放比例以它为基准。 */
        const val STANDARD_DANMAKU_FONT = 24f

        /** 弹幕开关写回服务端的节流窗口（防抖）。 */
        const val DANMAKU_TOGGLE_PERSIST_DELAY_MS = 350L

        /** 弹幕渲染参数（透明度/字号/区域）写回服务端的滑动窗口。 */
        const val DANMAKU_RENDER_PERSIST_DELAY_MS = 700L

        /**
         * Coil 内存缓存上限。
         *
         * 默认策略是 memory class 的 25%（本机约 64MB），与视频播放缓冲、
         * 弹幕模型共用 256MB 的 Java 堆；海报墙缩略图并不需要这么多。
         */
        const val IMAGE_CACHE_BYTES = 24 * 1024 * 1024
    }
}
