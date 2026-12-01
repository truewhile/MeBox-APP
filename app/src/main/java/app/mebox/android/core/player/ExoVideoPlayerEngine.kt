package app.mebox.android.core.player

import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import app.mebox.android.core.log.DiagnosticsLog
import app.mebox.android.core.media.SubtitleLabel
import app.mebox.android.core.network.APP_USER_AGENT
import app.mebox.android.core.player.vr.VrSettings
import app.mebox.android.core.player.vr.VrVideoView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 系统解码内核：AndroidX Media3 ExoPlayer。
 *
 * 优先使用设备硬件解码器，初始化失败时允许回退到系统软件解码器；
 * 解码全部在本机完成，App 不请求服务端转码。
 */
@OptIn(UnstableApi::class)
class ExoVideoPlayerEngine(
    private val context: Context,
    /** App 共享的网络客户端；传入后会复用它的连接池与已有的 TLS 连接。 */
    private val httpClient: OkHttpClient? = null,
    /** 解码方式：自动 / 强制硬件 / 强制软件。 */
    private val decoderMode: DecoderMode = DecoderMode.AUTO,
) : VideoPlayerEngine {

    override val kind: PlayerEngineKind = PlayerEngineKind.EXO

    override var listener: VideoPlayerEngineListener? = null

    private var host: FrameLayout? = null
    private var playerView: PlayerView? = null

    /**
     * 自带的字幕视图。Media3 的 `PlayerView` 对同一时刻的多条 cue 是逐条绘制，
     * 双语字幕会重叠，所以这里用额外的 [SubtitleView] 接管渲染。
     */
    private var subtitleOverlay: SubtitleView? = null
    private var subtitleStyle = EngineSubtitleStyle()
    private var resizeMode: EngineResizeMode = EngineResizeMode.FIT

    /** VR 模式下的全景视图；null 表示普通播放。 */
    private var vrView: VrVideoView? = null
    private var vrSettings: VrSettings? = null
    /** ExoPlayer 当前视频输出面；VR 视图重建时会替换。 */
    private var videoSurface: Surface? = null
    private var pendingMedia: EngineMedia? = null
    private var pendingStartMs: Long = 0L
    private var released: Boolean = false
    private var mediaLoaded: Boolean = false

    /**
     * 用户播放意图。内部换中转地址/重新 prepare 时沿用最新意图，
     * 不能再用装载时的初值，否则暂停状态下会自动开播。
     */
    private val intent = PlaybackIntent()

    /** 直连被 CDN 拒绝后是否已经尝试过服务端中转，避免来回重试。 */
    private var proxyAttempted = false

    /** 直连被 CDN 拒绝后是否已经用「服务端重新换链」的地址重试过。 */
    private var refreshAttempted = false

    /** 轨道 id -> ExoPlayer 的覆盖规则；`onTracksChanged` 时重建。 */
    private var overrides: Map<String, TrackSelectionOverride> = emptyMap()

    /**
     * 外挂字幕完全由本内核负责：自己下载 WebVTT、解析成紧凑时间轴、按播放位置
     * 喂给字幕视图。见 [VttSubtitleTrack] 的注释，Media3 的外挂字幕管线会把
     * 同一份字幕在堆里放大成两三份，番剧逐句字幕足以触发 OOM。
     */
    private val subtitleScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val subtitleDownloader by lazy(LazyThreadSafetyMode.NONE) {
        SubtitleDownloader(
            client = httpClient ?: OkHttpClient(),
            directory = File(context.cacheDir, "exo-subtitles"),
            maxBytes = MAX_RENDERED_SUBTITLE_BYTES,
            preferAss = false,
        )
    }
    private val cueHandler = Handler(Looper.getMainLooper())

    /** 当前选中的外挂字幕下标（对应 `EngineMedia.subtitles`）；-1 表示没有。 */
    private var externalSubtitleIndex: Int = -1
    private var externalTimeline: VttSubtitleTrack? = null
    private var externalJob: Job? = null

    /** 上一次绘制的字幕文本，避免每帧重复 `setCues` 触发无谓排版。 */
    private var shownCueKey: String = ""

    /** 最近一次从 Media3 收到的轨道，用于选中状态变化后重发完整轨道列表。 */
    private var playerVideoTracks: List<EngineTrack> = emptyList()
    private var playerAudioTracks: List<EngineTrack> = emptyList()
    private var playerTextTracks: List<EngineTrack> = emptyList()

    /** 外挂字幕按位置推进；只在播放中运行，字幕变化是离散的，200ms 足够。 */
    private val cueTicker = object : Runnable {
        override fun run() {
            if (released) return
            updateExternalCues()
            if (externalTimeline != null && player.isPlaying) {
                cueHandler.postDelayed(this, CUE_TICK_MS)
            }
        }
    }

    // 用 lazy 延迟到构造完成后再创建 ExoPlayer：playerListener 在下方声明，
    // 若在属性初始化阶段直接 addListener(playerListener)，此时它仍是 null，
    // Media3 的 addListener 会立刻抛 NullPointerException。
    private val player: ExoPlayer by lazy(LazyThreadSafetyMode.NONE) {
        // 播放器本身只持有 Application Context；PlayerView 仍用 Activity Context，
        // 保证 ExoPlayer 的默认样式能解析主题属性。
        val appContext = context.applicationContext
        val dataSourceFactory = DefaultDataSource.Factory(appContext, httpDataSourceFactory())
        val renderersFactory = DefaultRenderersFactory(appContext).apply {
            // 强制硬件时不再回退其它解码器；自动/软件模式保留回退。
            setEnableDecoderFallback(decoderMode != DecoderMode.HARDWARE)
            when (decoderMode) {
                DecoderMode.SOFTWARE -> setMediaCodecSelector(SoftwareOnlySelector)
                DecoderMode.HARDWARE -> setMediaCodecSelector(HardwareOnlySelector)
                DecoderMode.AUTO -> Unit
            }
        }
        ExoPlayer.Builder(appContext, renderersFactory)
            .setLoadControl(videoLoadControl())
            // 外挂字幕已经由内核自己下载和绘制，不再经过这里；字幕大小保护
            // 仍然保留，作为 Media3 内部再次请求 /api/subtitles/ 时的兜底
            // （见 SubtitleSizeGuardDataSource）。
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(guardedDataSourceFactory(dataSourceFactory)),
            )
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
            .apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .setUsage(C.USAGE_MEDIA)
                        .build(),
                    true,
                )
                setHandleAudioBecomingNoisy(true)
                addListener(playerListener)
            }
    }

    /**
     * 播放器的 HTTP 数据源。
     *
     * 传入共享 OkHttpClient 时复用它（以及它的连接池）：起播前刚请求完播放
     * 地址，TLS 连接还是热的，播放器打开视频流就不用再走一遍 DNS+TCP+TLS。
     * 手机到境外服务器的链路上，这一次建连实测常是数秒，正好压在起播上。
     *
     * 只去掉磁盘缓存：视频分片不应该写进 48MB 的 HTTP 缓存。
     */
    private fun httpDataSourceFactory(): HttpDataSource.Factory {
        val shared = httpClient
        if (shared != null) {
            val playbackClient = shared.newBuilder()
                .cache(null)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
            return OkHttpDataSource.Factory(playbackClient)
                .setUserAgent(APP_USER_AGENT)
        }
        // 没有共享客户端时（测试/独立使用）退回 Media3 自带实现。
        return DefaultHttpDataSource.Factory()
            // MeBox 会把网盘/远程 Emby 的播放重定向到 HTTPS 上游；默认
            // 不允许跨协议跳转，会表现为 302 播放失败。
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setUserAgent(APP_USER_AGENT)
    }

    /**
     * 视频播放的缓冲预算。
     *
     * Media3 默认按轨道给缓冲上限：视频 2000 个 64KB 采样段（约 125MB）、
     * 音频 200 段（约 12.5MB）。这部分采样全部在 Java 堆上，而本机堆上限是
     * 256MB；再叠加图片缓存、弹幕模型和外挂字幕的整份解析就会 OOM
     * （2026-12-01 22:36/22:37 连续两次闪退即由此触发）。
     *
     * 这里把整块采样缓冲压到 32MB，缓冲时长改为 30 秒。按 20Mbps 的片源算
     * 仍能缓存 12 秒以上，约为默认配置的四分之一。
     */
    private fun videoLoadControl(): DefaultLoadControl =
        DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 10_000,
                /* maxBufferMs = */ 30_000,
                /* bufferForPlaybackMs = */ 1_000,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000,
            )
            .setTargetBufferBytes(VIDEO_BUFFER_BYTES)
            .build()

    /**
     * 给播放请求套一层字幕大小保护。
     *
     * 只拦 `/api/subtitles/` 路径；视频流原样直通，不影响分段与断点续读。
     */
    private fun guardedDataSourceFactory(factory: DataSource.Factory): DataSource.Factory =
        DataSource.Factory { SubtitleSizeGuardDataSource(factory.createDataSource()) }

    private val playerListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val media = pendingMedia
            // 直链被 CDN 拒绝（403/404）时的第一层兜底：服务端丢掉过期的云盘
            // 直链缓存、重新换链后 302 到新直链（115 直链只有 30 分钟寿命）。
            // 播放器仍然直连 CDN，不像中转那样把整条流压回服务器。
            if (!refreshAttempted &&
                media?.refreshUrl != null &&
                isDirectPlaybackFailure(error.errorCode)
            ) {
                refreshAttempted = true
                val resume = player.currentPosition.takeIf { it > 0L } ?: pendingStartMs
                DiagnosticsLog.w(
                    "Player",
                    "ExoPlayer 直连返回 ${error.errorCodeName}，改走服务端重新换链",
                )
                listener?.onMediaReloaded()
                setMedia(media.copy(url = media.refreshUrl, refreshUrl = null), resume, intent.playWhenReady)
                return
            }
            // 换链仍被拒（服务端也拿不到新直链）时改走服务端同源转发：服务端到
            // CDN 的线路通常没问题，客户端只需要连自己的 MeBox 服务器。
            if (!proxyAttempted &&
                media?.proxyUrl != null &&
                isDirectPlaybackFailure(error.errorCode)
            ) {
                proxyAttempted = true
                val resume = player.currentPosition.takeIf { it > 0L } ?: pendingStartMs
                DiagnosticsLog.w(
                    "Player",
                    "ExoPlayer 直连返回 ${error.errorCodeName}，改走服务端中转",
                )
                listener?.onMediaReloaded()
                // 用户可能在这期间暂停过：用最新意图重载，而不是装载时的初值。
                setMedia(media.copy(url = media.proxyUrl, proxyUrl = null), resume, intent.playWhenReady)
                return
            }
            DiagnosticsLog.e(
                "Player",
                "ExoPlayer 播放失败 ${error.errorCodeName} (${error.errorCode})",
                error,
            )
            val message = when {
                isDecodeError(error.errorCode) -> "本机解码失败：${error.errorCodeName}"
                isParsingError(error.errorCode) -> "格式无法解析：${error.errorCodeName}"
                isIoError(error.errorCode) -> "网络或文件访问失败：${error.errorCodeName}"
                else -> "播放失败：${error.errorCodeName}"
            }
            listener?.onError(
                message = message,
                decodeRelated = isDecodeError(error.errorCode) || isParsingError(error.errorCode),
            )
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val state = when (playbackState) {
                Player.STATE_BUFFERING -> EnginePlaybackState.BUFFERING
                Player.STATE_READY -> EnginePlaybackState.READY
                Player.STATE_ENDED -> EnginePlaybackState.ENDED
                else -> EnginePlaybackState.IDLE
            }
            listener?.onBufferingChanged(state == EnginePlaybackState.BUFFERING)
            listener?.onPlaybackStateChanged(state)
            if (state == EnginePlaybackState.ENDED) listener?.onEnded()
        }

        override fun onIsPlayingChanged(playing: Boolean) {
            listener?.onPlayingChanged(playing)
            if (playing) {
                if (externalTimeline != null) startCueTicker()
            } else {
                // 暂停时补一次，保证画面上是暂停位置的字幕。
                updateExternalCues()
            }
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            listener?.onSpeedChanged(playbackParameters.speed)
        }

        override fun onTracksChanged(tracks: Tracks) {
            publishTracks(tracks)
        }

        override fun onCues(cueGroup: CueGroup) {
            // 外挂字幕由 [externalTimeline] 自己驱动；内嵌字幕仍然走 Media3 的
            // cue 回调。两者不会同时生效：选中外挂字幕时会禁用容器内的文本轨。
            if (externalSubtitleIndex >= 0) return
            // 双语字幕会把中文、日文各下发成一条 cue，同一位置逐条绘制会重叠；
            // 合并成一条多行 cue 后再交给 SubtitleView 排版。
            val cues = stackSubtitleCues(cueGroup.cues)
            subtitleOverlay?.setCues(cues)
            vrView?.setCues(cues)
        }
    }

    override val supportsVr: Boolean = true

    override fun attach(host: FrameLayout) {
        if (released) return
        this.host = host
        mountVideoOutput(host)
        startIfReady()
    }

    override fun setVrSettings(settings: VrSettings?) {
        if (released || settings == vrSettings) return
        vrSettings = settings
        host?.let { mountVideoOutput(it) }
    }

    override fun recenterVr() {
        vrView?.recenter()
    }

    override fun rotateVr(dx: Float, dy: Float) {
        vrView?.dragBy(dx, dy)
    }

    /**
     * 根据当前模式挂载普通画面或 VR 画面。
     *
     * 同一个播放器只允许一个视频输出面，切到 VR 时必须先解绑 PlayerView；
     * 切回来时再由 PlayerView 重新接管。重复调用保持幂等，Compose 重组不会闪屏。
     */
    private fun mountVideoOutput(host: FrameLayout) {
        val vr = vrSettings
        if (vr != null) {
            val existing = vrView
            if (existing != null && host.childCount == 1 && host.getChildAt(0) === existing) {
                existing.setSettings(vr)
                return
            }
            detachNormalView()
            val view = existing ?: VrVideoView(context).also { created ->
                vrView = created
                created.onSurfaceTextureReady = ::bindVrSurface
                created.setCues(currentCues())
            }
            view.setSettings(vr)
            host.removeAllViews()
            host.addView(
                view,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        } else {
            releaseVrView()
            val view = ensurePlayerView()
            if (view.parent === host && host.childCount == 1) {
                view.player = player
                view.resizeMode = resizeMode.toExoValue()
                return
            }
            host.removeAllViews()
            mountSubtitleOverlay(view)
            view.player = player
            view.resizeMode = resizeMode.toExoValue()
            host.addView(
                view,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }
    }

    private fun ensurePlayerView(): PlayerView =
        playerView ?: PlayerView(context).apply {
            useController = false
            keepScreenOn = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            playerView = this
        }

    private fun detachNormalView() {
        val view = playerView ?: return
        view.player = null
        (view.parent as? ViewGroup)?.removeView(view)
    }

    private fun bindVrSurface(surfaceTexture: SurfaceTexture) {
        if (released || vrSettings == null) return
        videoSurface?.release()
        val surface = Surface(surfaceTexture)
        videoSurface = surface
        player.setVideoSurface(surface)
        // VR 画面发灰/过曝时，需要知道实际解码格式（位深、色彩空间）才能判断
        // 是片源 HDR 还是取帧路径的问题，这里把色彩信息写进诊断日志。
        player.videoFormat?.let { format ->
            DiagnosticsLog.i(
                "Player",
                "EXO VR 输出 ${format.width}x${format.height} codec=${format.codecs}" +
                    " color=${format.colorInfo}",
            )
        }
    }

    private fun releaseVrView() {
        if (vrView == null && videoSurface == null) return
        vrView?.let { view ->
            view.onSurfaceTextureReady = null
            view.release()
            (view.parent as? ViewGroup)?.removeView(view)
        }
        vrView = null
        player.clearVideoSurface()
        videoSurface?.release()
        videoSurface = null
    }

    /**
     * 用自建的字幕视图替换 `PlayerView` 自带的那一个。
     *
     * 自带视图的 cue 由 `PlayerView` 内部直接写入，外部无法干预；这里把它隐藏，
     * 再在同一个父容器（视频画面框）里放一个新的 [SubtitleView]，由
     * [playerListener] 的 `onCues` 喂入合并后的 cue。新视图沿用相同的布局参数，
     * 字号、底部留白和宽高比行为与原来一致。
     */
    private fun mountSubtitleOverlay(view: PlayerView) {
        if (subtitleOverlay != null) return
        val builtIn = view.subtitleView ?: return
        val parent = builtIn.parent as? ViewGroup ?: view
        val params = builtIn.layoutParams
        val layoutParams = if (params != null) {
            FrameLayout.LayoutParams(params.width, params.height)
        } else {
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        val overlay = SubtitleView(context).apply {
            // 与 PlayerView 自带字幕视图一致：先套系统字幕字号/样式偏好，
            // 再用 App 固定的白字黑描边覆盖。
            setUserDefaultTextSize()
            setStyle(subtitleCaptionStyle())
            applySubtitleStyle(this)
            setLayoutParams(layoutParams)
        }
        builtIn.visibility = View.GONE
        // 放在自带字幕视图后面，保持绘制顺序与原来一致（视频 → 字幕 → 控制层）。
        val builtInIndex = parent.indexOfChild(builtIn)
        if (builtInIndex >= 0) {
            parent.addView(overlay, builtInIndex + 1)
        } else {
            parent.addView(overlay)
        }
        subtitleOverlay = overlay
        // 画面挂载时可能刚好播到一条字幕中间，先把当前的 cue 补上。
        overlay.setCues(currentCues())
    }

    private fun subtitleCaptionStyle(): CaptionStyleCompat = CaptionStyleCompat(
        Color.WHITE,
        Color.TRANSPARENT,
        Color.TRANSPARENT,
        CaptionStyleCompat.EDGE_TYPE_OUTLINE,
        Color.BLACK,
        null,
    )

    override fun setSubtitleStyle(style: EngineSubtitleStyle) {
        subtitleStyle = style
        subtitleOverlay?.let(::applySubtitleStyle)
    }

    private fun applySubtitleStyle(view: SubtitleView) {
        val style = subtitleStyle
        view.setFixedTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            18f * style.scale.coerceIn(0.5f, 2.5f),
        )
        val bottomFraction = ((100 - style.verticalPosition).coerceIn(0, 100)) / 100f
        view.setBottomPaddingFraction(bottomFraction)
        view.setStyle(
            CaptionStyleCompat(
                style.textColor,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                if (style.outline > 0f) {
                    CaptionStyleCompat.EDGE_TYPE_OUTLINE
                } else {
                    CaptionStyleCompat.EDGE_TYPE_NONE
                },
                Color.BLACK,
                null,
            ),
        )
    }

    override fun setMedia(media: EngineMedia, startPositionMs: Long, autoPlay: Boolean) {
        // 换集时重置中转尝试；同一集内部切换到中转地址不会重置，避免循环。
        if (media.mediaId != pendingMedia?.mediaId) {
            proxyAttempted = false
            refreshAttempted = false
            // 换集后旧字幕的时间轴和临时文件都不再属于这一次播放。
            closeExternalSubtitle()
        }
        pendingMedia = media
        pendingStartMs = startPositionMs.coerceAtLeast(0L)
        intent.onMediaLoaded(autoPlay)
        mediaLoaded = false
        // 换成新集时旧轨道覆盖不再有效。
        overrides = emptyMap()
        if (media.subtitles.isNotEmpty()) {
            // 只记名称和格式，不记带 token 的地址；下次字幕出问题能直接对上文件。
            DiagnosticsLog.i(
                "Player",
                "外挂字幕 ${media.subtitles.size} 条：" +
                    media.subtitles.joinToString("、") { subtitle ->
                        "${subtitle.label}(${if (subtitle.url.isNotBlank()) "VTT" else "ASS"})"
                    },
            )
        }
        startIfReady()
    }

    private fun startIfReady() {
        val media = pendingMedia ?: return
        // 画面视图还没挂上时先等待 attach，避免起播后又被重新 prepare。
        // VR 模式下没有 PlayerView，但 vrView 已经接管输出面，同样可以起播。
        if (released || host == null || mediaLoaded) return
        mediaLoaded = true
        player.setMediaItem(media.toMediaItem(), pendingStartMs)
        player.prepare()
        player.playWhenReady = intent.playWhenReady
    }

    override fun play() {
        if (released) return
        intent.onPlay()
        player.play()
    }

    override fun pause() {
        if (released) return
        intent.onPause()
        player.pause()
    }

    override fun seekTo(positionMs: Long) {
        if (released) return
        player.seekTo(positionMs.coerceAtLeast(0L))
        // 拖动后立刻换成新位置的字幕，不等下一个 tick。
        updateExternalCues()
    }

    override fun retry() {
        if (released) return
        // 显式重试意味着用户要求继续播放；内部中转重载沿用这个意图。
        intent.onPlay()
        player.prepare()
        player.play()
    }

    override fun setSpeed(speed: Float) {
        if (released) return
        player.setPlaybackSpeed(speed)
    }

    override fun setResizeMode(mode: EngineResizeMode) {
        resizeMode = mode
        playerView?.resizeMode = mode.toExoValue()
    }

    override fun selectVideoTrack(trackId: String?) {
        if (released) return
        val parameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
        val override = trackId?.let { overrides[it] }
        if (override != null) parameters.setOverrideForType(override)
        player.trackSelectionParameters = parameters.build()
    }

    override fun selectAudioTrack(trackId: String?) {
        if (released) return
        val parameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
        val override = trackId?.let { overrides[it] }
        if (override != null) parameters.setOverrideForType(override)
        player.trackSelectionParameters = parameters.build()
    }

    override fun selectTextTrack(trackId: String?) {
        if (released) return
        // 外挂字幕由本内核下载并绘制，id 形如 ext-sub:1；容器内字幕仍交给 Media3。
        if (trackId != null && trackId.startsWith(EXTERNAL_SUBTITLE_PREFIX)) {
            val index = trackId.removePrefix(EXTERNAL_SUBTITLE_PREFIX).toIntOrNull()
            if (index == null) return
            disablePlayerTextTracks()
            // 重复选中同一条时不再重新下载；上次失败（没有时间轴）则允许重试。
            if (index == externalSubtitleIndex && externalTimeline != null) {
                emitTracks()
                return
            }
            loadExternalSubtitle(index)
            return
        }
        closeExternalSubtitle()
        val parameters = player.trackSelectionParameters.buildUpon()
        if (trackId == null) {
            parameters.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        } else {
            parameters.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            overrides[trackId]?.let { parameters.setOverrideForType(it) }
        }
        player.trackSelectionParameters = parameters.build()
        emitTracks()
    }

    /** 关闭容器内的文本轨，避免和外挂字幕同时绘制两套字幕。 */
    private fun disablePlayerTextTracks() {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .build()
    }

    /**
     * 选中并加载一条外挂字幕。
     *
     * 只下载、解析自己选中的那一条：Media3 之前会把所有
     * `SubtitleConfiguration` 都挂成轨道，堆占用跟着整份字幕走。
     */
    private fun loadExternalSubtitle(index: Int) {
        val media = pendingMedia ?: return
        val subtitle = media.subtitles.getOrNull(index) ?: return
        externalJob?.cancel()
        externalJob = null
        externalTimeline = null
        externalSubtitleIndex = index
        cueHandler.removeCallbacks(cueTicker)
        clearCues()
        // 先让界面切换选中标记，再等下载完成。
        emitTracks()
        if (subtitle.url.isBlank()) {
            DiagnosticsLog.w("Player", "字幕 ${subtitle.label} 没有 WebVTT 地址，已跳过")
            return
        }
        externalJob = subtitleScope.launch {
            val file = try {
                subtitleDownloader.download(subtitle)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DiagnosticsLog.w("Player", "字幕下载失败 ${subtitle.label}", error)
                return@launch
            }
            try {
                val body = withContext(Dispatchers.IO) { file.readText(Charsets.UTF_8) }
                val timeline = withContext(Dispatchers.Default) {
                    VttSubtitleTrack.parse(body.removePrefix("\uFEFF"))
                }
                // 下载期间用户可能已经换了一条或关了字幕。
                if (released || externalSubtitleIndex != index) return@launch
                externalTimeline = timeline
                // cue 条数、文件大小和堆占用放在一起，下次闪退能直接对上规模。
                DiagnosticsLog.i(
                    "Player",
                    "字幕就绪 ${subtitle.label} cues=${timeline.cueCount} " +
                        "size=${file.length() / 1024}KB ${DiagnosticsLog.heapSummary()}",
                )
                updateExternalCues()
                startCueTicker()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DiagnosticsLog.w("Player", "字幕解析失败 ${subtitle.label}", error)
            } finally {
                file.delete()
            }
        }
    }

    private fun closeExternalSubtitle() {
        externalJob?.cancel()
        externalJob = null
        externalTimeline = null
        externalSubtitleIndex = -1
        cueHandler.removeCallbacks(cueTicker)
        clearCues()
    }

    private fun startCueTicker() {
        cueHandler.removeCallbacks(cueTicker)
        cueHandler.post(cueTicker)
    }

    /** 按当前位置重绘外挂字幕；文本没变化时不动视图，避免每 200ms 重排一次。 */
    private fun updateExternalCues() {
        val timeline = externalTimeline ?: return
        val cues = stackSubtitleCues(timeline.cuesAt(player.currentPosition))
        val key = cues.joinToString("\u0000") { it.text?.toString().orEmpty() }
        if (key == shownCueKey) return
        shownCueKey = key
        subtitleOverlay?.setCues(cues)
        vrView?.setCues(cues)
    }

    private fun clearCues() {
        shownCueKey = ""
        subtitleOverlay?.setCues(emptyList())
        vrView?.setCues(emptyList())
    }

    /** 画面重新挂载时要补的 cue：外挂字幕看时间轴，内嵌字幕看 Media3 的当前 cue。 */
    private fun currentCues(): List<Cue> {
        val timeline = externalTimeline
        return if (timeline != null) {
            stackSubtitleCues(timeline.cuesAt(player.currentPosition))
        } else {
            stackSubtitleCues(player.currentCues.cues)
        }
    }

    override fun playbackState(): EnginePlaybackState = when (player.playbackState) {
        Player.STATE_BUFFERING -> EnginePlaybackState.BUFFERING
        Player.STATE_READY -> EnginePlaybackState.READY
        Player.STATE_ENDED -> EnginePlaybackState.ENDED
        else -> EnginePlaybackState.IDLE
    }

    override fun positionMs(): Long = player.currentPosition.coerceAtLeast(0L)

    override fun durationMs(): Long {
        val duration = player.duration
        return if (duration > 0L && duration != C.TIME_UNSET) duration else 0L
    }

    override fun bufferedMs(): Long = player.bufferedPosition.coerceAtLeast(0L)

    override fun isPlaying(): Boolean = player.isPlaying

    override fun release() {
        if (released) return
        released = true
        // 先停掉字幕下载/推进和临时文件，再释放播放器。
        closeExternalSubtitle()
        subtitleScope.cancel()
        player.removeListener(playerListener)
        playerView?.player = null
        subtitleOverlay?.let { overlay ->
            (overlay.parent as? ViewGroup)?.removeView(overlay)
        }
        subtitleOverlay = null
        (playerView?.parent as? android.view.ViewGroup)?.removeView(playerView)
        playerView = null
        vrView?.let { view ->
            view.onSurfaceTextureReady = null
            view.release()
            (view.parent as? ViewGroup)?.removeView(view)
        }
        vrView = null
        player.clearVideoSurface()
        host = null
        player.release()
        videoSurface?.release()
        videoSurface = null
        listener = null
    }

    private fun publishTracks(tracks: Tracks) {
        val video = mutableListOf<EngineTrack>()
        val audio = mutableListOf<EngineTrack>()
        val text = mutableListOf<EngineTrack>()
        val newOverrides = mutableMapOf<String, TrackSelectionOverride>()

        tracks.groups.forEach { group ->
            for (index in 0 until group.length) {
                if (!group.isTrackSupported(index)) continue
                val format = group.getTrackFormat(index)
                val id = "${group.mediaTrackGroup.id}:$index"
                newOverrides[id] = TrackSelectionOverride(group.mediaTrackGroup, index)
                val choice = EngineTrack(
                    id = id,
                    label = when (group.type) {
                        C.TRACK_TYPE_VIDEO -> videoLabel(format, index)
                        C.TRACK_TYPE_AUDIO -> audioLabel(format, index)
                        else -> textLabel(format, index)
                    },
                    type = when (group.type) {
                        C.TRACK_TYPE_VIDEO -> EngineTrackType.VIDEO
                        C.TRACK_TYPE_AUDIO -> EngineTrackType.AUDIO
                        else -> EngineTrackType.TEXT
                    },
                    selected = group.isTrackSelected(index),
                    language = format.language,
                )
                when (group.type) {
                    C.TRACK_TYPE_VIDEO -> video += choice
                    C.TRACK_TYPE_AUDIO -> audio += choice
                    C.TRACK_TYPE_TEXT -> text += choice
                }
            }
        }

        overrides = newOverrides
        playerVideoTracks = video
        playerAudioTracks = audio
        playerTextTracks = text
        emitTracks()
    }

    /** 把容器内的轨道和本内核自己管理的外挂字幕一起发给界面。 */
    private fun emitTracks() {
        listener?.onTracksChanged(
            EngineTracks(
                video = playerVideoTracks,
                audio = playerAudioTracks,
                text = playerTextTracks + externalTextTracks(),
            ),
        )
    }

    /** 外挂字幕的轨道条目：id 使用固定前缀，`selectTextTrack` 据此分流。 */
    private fun externalTextTracks(): List<EngineTrack> {
        val media = pendingMedia ?: return emptyList()
        if (media.subtitles.isEmpty()) return emptyList()
        return media.subtitles.mapIndexedNotNull { index, subtitle ->
            if (subtitle.url.isBlank()) return@mapIndexedNotNull null
            EngineTrack(
                id = EXTERNAL_SUBTITLE_PREFIX + index,
                label = subtitle.label,
                type = EngineTrackType.TEXT,
                selected = index == externalSubtitleIndex,
                language = subtitle.language,
            )
        }
    }

    private fun EngineResizeMode.toExoValue(): Int = when (this) {
        EngineResizeMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        EngineResizeMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        EngineResizeMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    }
}

/** 视频采样缓冲上限；见 [ExoVideoPlayerEngine.videoLoadControl]。 */
private const val VIDEO_BUFFER_BYTES = 32 * 1024 * 1024

/**
 * 外挂字幕的读取上限。
 *
 * 服务端压平后的 VTT 一集通常几百 KB；上限从 8MB 收到 2MB，配合
 * [VttSubtitleTrack.MAX_CUES] 一起挡住畸形字幕把堆撑爆的可能。
 */
private const val MAX_SUBTITLE_BYTES = 2L * 1024 * 1024

/** 自己解析的外挂字幕上限；与 [MAX_SUBTITLE_BYTES] 保持一致。 */
private const val MAX_RENDERED_SUBTITLE_BYTES = MAX_SUBTITLE_BYTES

/** 外挂字幕轨 id 前缀；见 [ExoVideoPlayerEngine.selectTextTrack]。 */
private const val EXTERNAL_SUBTITLE_PREFIX = "ext-sub:"

/** 外挂字幕的位置轮询间隔；字幕是按时间离散出现的，200ms 足够跟手。 */
private const val CUE_TICK_MS = 200L

private const val MEGABYTE = 1024L * 1024L

/** 只对字幕接口做大小保护；视频流必须原样直通。 */
private const val SUBTITLE_PATH_MARK = "/subtitles/"

private val EMPTY_VTT: ByteArray = "WEBVTT\n\n".toByteArray(Charsets.UTF_8)

/**
 * 与真正字幕同格式的空 ASS：解析器能正常读完，只是没有任何 cue。
 * 用它替换超限字幕，避免解析报错把整次播放判失败。
 */
private val EMPTY_ASS: ByteArray = buildString {
    appendLine("[Script Info]")
    appendLine("ScriptType: v4.00+")
    appendLine()
    appendLine("[V4+ Styles]")
    appendLine(
        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, " +
            "OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, " +
            "ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, " +
            "MarginL, MarginR, MarginV, Encoding",
    )
    appendLine(
        "Style: Default,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000," +
            "0,0,0,0,100,100,0,0,1,2,0,2,10,10,10,1",
    )
    appendLine()
    appendLine("[Events]")
    appendLine("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text")
}.toByteArray(Charsets.UTF_8)

/**
 * 外挂字幕的大小保护。
 *
 * Media3 读取外挂字幕时会把整份内容读进内存：`SubtitleExtractor` 先按
 * `Content-Length` 一次分配 byte[]（长度未知时不断扩容），解析出的 cue
 * 也会常驻。遇到几十上百 MB 的弹幕/特效 ASS，单次加载就能占满 256MB 的
 * Java 堆——表现为“起播几秒后闪退”，而崩溃栈落在别的线程（这次是
 * OkHttp 与 FrameReleaseChoreographer），看不出真正原因。
 *
 * 这里对 `/api/subtitles/` 做两件事：
 * - 长度已知且超限：不下载正文，直接给一条空字幕；
 * - 长度未知（chunked）：先缓冲到上限以内再交给解析器，超限同样换空字幕。
 *
 * 为什么不用抛异常的方式拒绝：Media3 会把字幕加载失败当成播放错误，
 * 连带停掉视频；空字幕只让这一条字幕不显示，视频继续播。
 */
@UnstableApi
private class SubtitleSizeGuardDataSource(
    private val upstream: DataSource,
) : DataSource {

    /** 非空表示这次请求不再读网络，而是从这份内存数据里返回。 */
    private var payload: ByteArray? = null
    private var payloadPosition: Int = 0

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        payload = null
        payloadPosition = 0
        if (dataSpec.uri.encodedPath?.contains(SUBTITLE_PATH_MARK) != true) {
            return upstream.open(dataSpec)
        }
        // 服务端已把 /api/subtitles/ 排除在 gzip 之外；这里再显式关掉压缩，
        // 保证返回的长度就是字幕真实字节数。
        val length = upstream.open(
            dataSpec.withAdditionalHeaders(mapOf("Accept-Encoding" to "identity")),
        )
        // 只记路径和大小，不记带 token 的查询串。
        val sizeText = if (length == C.LENGTH_UNSET.toLong()) {
            "长度未知"
        } else {
            "长度=${length / 1024}KB"
        }
        DiagnosticsLog.d("Player", "字幕响应 ${dataSpec.uri.encodedPath} $sizeText")
        if (length == C.LENGTH_UNSET.toLong()) return bufferSubtitle(dataSpec.uri)
        if (length > MAX_SUBTITLE_BYTES) {
            DataSourceUtil.closeQuietly(upstream)
            return serveEmptySubtitle(dataSpec.uri, length)
        }
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val source = payload ?: return upstream.read(buffer, offset, length)
        val remaining = source.size - payloadPosition
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        val count = minOf(length, remaining)
        System.arraycopy(source, payloadPosition, buffer, offset, count)
        payloadPosition += count
        return count
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() = upstream.close()

    /** 长度未知（chunked）：先把内容读进有上限的缓冲，再决定是否可用。 */
    private fun bufferSubtitle(uri: Uri): Long {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = try {
                upstream.read(chunk, 0, chunk.size)
            } catch (error: IOException) {
                // 字幕下载失败不应牵连视频，按“这条字幕没有内容”处理。
                DataSourceUtil.closeQuietly(upstream)
                DiagnosticsLog.w("Player", "字幕下载失败，已跳过：${uri.encodedPath}", error)
                return serveEmptySubtitle(uri, total)
            }
            if (read == C.RESULT_END_OF_INPUT) break
            total += read
            if (total > MAX_SUBTITLE_BYTES) {
                DataSourceUtil.closeQuietly(upstream)
                return serveEmptySubtitle(uri, total)
            }
            out.write(chunk, 0, read)
        }
        val body = out.toByteArray()
        payload = body
        payloadPosition = 0
        DiagnosticsLog.d("Player", "字幕缓冲完成 ${body.size / 1024}KB：${uri.encodedPath}")
        return body.size.toLong()
    }

    /** 用一条同格式的空字幕替代超限内容，保证解析器不报错、视频不受影响。 */
    private fun serveEmptySubtitle(uri: Uri, size: Long): Long {
        val empty = if (uri.encodedPath?.endsWith("/ass", ignoreCase = true) == true) {
            EMPTY_ASS
        } else {
            EMPTY_VTT
        }
        payload = empty
        payloadPosition = 0
        DiagnosticsLog.w(
            "Player",
            "字幕过大（${size / MEGABYTE}MB，上限 ${MAX_SUBTITLE_BYTES / MEGABYTE}MB），" +
                "已跳过该条字幕，视频继续播放：${uri.encodedPath}",
        )
        return empty.size.toLong()
    }
}

/**
 * 只把视频本身交给 Media3。
 *
 * 外挂字幕不再挂成 `SubtitleConfiguration`：Media3 会用 `SubtitleExtractor`
 * 把整份字幕解析成 cue、再编码成 Bundle/Parcel 存一份备用副本，播放线程还要
 * 解码回 `Cue` 对象，同一份字幕在堆里同时存在两三份（2026-12-02 的闪退栈就落在
 * `TextRenderer.readAndDecodeCuesWithTiming`）。外挂字幕改由
 * [ExoVideoPlayerEngine] 自己下载和绘制，见 `VttSubtitleTrack`。
 */
private fun EngineMedia.toMediaItem(): MediaItem =
    MediaItem.Builder()
        .setUri(url)
        .apply {
            // 网盘直链的播放地址常量可能没有 .m3u8 后缀；显式标注类型，
            // 避免 DefaultMediaSourceFactory 把 HLS 当作普通渐进式文件解析。
            if (url.contains(".m3u8", ignoreCase = true)) {
                setMimeType(MimeTypes.APPLICATION_M3U8)
            }
        }
        .setMediaId(mediaId)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
        .build()

private fun videoLabel(format: Format, index: Int): String {
    val height = format.height
    return if (height > 0) "${height}p" else "画面 ${index + 1}"
}

private fun audioLabel(format: Format, index: Int): String {
    val channels = when (format.channelCount) {
        1 -> "单声道"
        2 -> "立体声"
        6 -> "5.1 声道"
        8 -> "7.1 声道"
        else -> null
    }
    val base = format.label?.takeIf { it.isNotBlank() }
        ?: format.language?.takeIf { it.isNotBlank() }
    return listOfNotNull(base, channels).joinToString(" · ").ifBlank { "音轨 ${index + 1}" }
}

private fun textLabel(format: Format, index: Int): String =
    format.label?.takeIf { it.isNotBlank() }
        ?: format.language?.takeIf { it.isNotBlank() }?.let { SubtitleLabel.languageName(it) ?: it }
        ?: "字幕 ${index + 1}"

private fun isDecodeError(errorCode: Int): Boolean = when (errorCode) {
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
    -> true

    else -> false
}

private fun isParsingError(errorCode: Int): Boolean = when (errorCode) {
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
    -> true

    else -> false
}

/**
 * 直连 CDN 失败、值得改走服务端中转的错误。
 *
 * 403/404 等 HTTP 状态是 115 防盗链/风控的典型表现；连接失败/超时在部分
 * 网络下也会出现（DNS、运营商、VPN 分流），同样交给服务端再试一次。
 */
private fun isDirectPlaybackFailure(errorCode: Int): Boolean = when (errorCode) {
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    -> true

    else -> false
}

private fun isIoError(errorCode: Int): Boolean = when (errorCode) {
    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
    PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
    PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
    -> true

    else -> false
}

/** 只用 Android 自带的软件解码器（不含硬件 MediaCodec）。 */
@OptIn(UnstableApi::class)
private object SoftwareOnlySelector : MediaCodecSelector {
    override fun getDecoderInfos(
        mimeType: String,
        requiresSecureDecoder: Boolean,
        requiresTunnelingDecoder: Boolean,
    ): List<MediaCodecInfo> = constrainDecoders(
        infos = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder),
        mode = DecoderMode.SOFTWARE,
        mimeType = mimeType,
    )
}

/**
 * 视频只用硬件解码器，音频保留系统候选。
 *
 * 部分设备的音频编码没有硬件解码器；如果连音频一起过滤，会变成
 * “有画面没声音”。强制硬解只应约束占大头的视频解码。
 */
@OptIn(UnstableApi::class)
private object HardwareOnlySelector : MediaCodecSelector {
    override fun getDecoderInfos(
        mimeType: String,
        requiresSecureDecoder: Boolean,
        requiresTunnelingDecoder: Boolean,
    ): List<MediaCodecInfo> = constrainDecoders(
        infos = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder),
        mode = DecoderMode.HARDWARE,
        mimeType = mimeType,
    )
}

@OptIn(UnstableApi::class)
private fun constrainDecoders(
    infos: List<MediaCodecInfo>,
    mode: DecoderMode,
    mimeType: String,
): List<MediaCodecInfo> {
    val constraint = DecoderSelectionPolicy.constraintFor(
        mode = mode,
        isVideo = DecoderSelectionPolicy.isVideoMimeType(mimeType),
    )
    return when (constraint) {
        DecoderConstraint.HARDWARE_VIDEO_ONLY -> infos.filter { it.hardwareAccelerated }
        DecoderConstraint.SOFTWARE_ONLY -> infos.filter { it.softwareOnly }
        DecoderConstraint.NONE -> infos
    }
}
