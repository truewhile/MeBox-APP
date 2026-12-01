package app.mebox.android.core.player

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.graphics.SurfaceTexture
import android.net.Uri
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
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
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
import okhttp3.OkHttpClient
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
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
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
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            listener?.onSpeedChanged(playbackParameters.speed)
        }

        override fun onTracksChanged(tracks: Tracks) {
            publishTracks(tracks)
        }

        override fun onCues(cueGroup: CueGroup) {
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
                created.setCues(stackSubtitleCues(player.currentCues.cues))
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
        overlay.setCues(stackSubtitleCues(player.currentCues.cues))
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
        }
        pendingMedia = media
        pendingStartMs = startPositionMs.coerceAtLeast(0L)
        intent.onMediaLoaded(autoPlay)
        mediaLoaded = false
        // 换成新集时旧轨道覆盖不再有效。
        overrides = emptyMap()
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
        listener?.onTracksChanged(
            EngineTracks(video = video, audio = audio, text = text),
        )
    }

    private fun EngineResizeMode.toExoValue(): Int = when (this) {
        EngineResizeMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        EngineResizeMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        EngineResizeMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    }
}

/** 视频采样缓冲上限；见 [ExoVideoPlayerEngine.videoLoadControl]。 */
private const val VIDEO_BUFFER_BYTES = 32 * 1024 * 1024

private fun EngineMedia.toMediaItem(): MediaItem {
    val subtitleConfigurations = subtitles
        .filter { it.url.isNotBlank() || it.assUrl != null }
        .map { subtitle ->
            // ASS/SSA 直接交给 Media3 的 SsaParser：它能还原行内颜色、粗体、
            // 斜体、下划线、删除线和位置；服务端压平的 WebVTT 只剩纯文本。
            val assUrl = subtitle.assUrl
            val source = assUrl ?: subtitle.url
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(source))
                .setMimeType(if (assUrl != null) MimeTypes.TEXT_SSA else MimeTypes.TEXT_VTT)
                .setLanguage(subtitle.language?.takeIf { it.isNotBlank() })
                .setLabel(subtitle.label)
                .build()
        }
    return MediaItem.Builder()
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
        .setSubtitleConfigurations(subtitleConfigurations)
        .build()
}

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
