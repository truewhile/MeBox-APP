package app.mebox.android.feature.media.player

import android.content.pm.ActivityInfo
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import app.mebox.android.core.player.PlayerUiSettings

/**
 * 仅 debug 构建存在的播放页外壳预览。
 *
 * 目的：不依赖真实服务器，也能在模拟器上核对顶栏 / 底栏 / 浮层的图标尺寸与
 * 排版。数据全部是假的，点击一律是空操作。
 *
 * 启动方式：
 * ```
 * adb shell am start -n app.mebox.android/.feature.media.player.PlayerChromePreviewActivity
 * ```
 */
class PlayerChromePreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 模拟器上强制横屏，避免和参考截图的方向对不上。
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        setContent {
            CompositionLocalProvider(LocalPlayerIsTv provides false) {
                PlayerChromePreview()
            }
        }
    }
}

@Composable
private fun PlayerChromePreview() {
    val settings = PlayerUiSettings.Default
    // 点画面轮换浮层，一次跑完就能看到几种状态的排版。
    var menu by remember { mutableStateOf<PlayerQuickMenu?>(null) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.linearGradient(
                    listOf(Color(0xFF2D3E50), Color(0xFF6E7F8D), Color(0xFFB8C4CB)),
                ),
            )
            .pointerInput(Unit) {
                detectTapGestures {
                    menu = when (menu) {
                        null -> PlayerQuickMenu.SUBTITLE
                        PlayerQuickMenu.SUBTITLE -> PlayerQuickMenu.SPEED
                        PlayerQuickMenu.SPEED -> PlayerQuickMenu.AUDIO
                        PlayerQuickMenu.AUDIO -> PlayerQuickMenu.ENGINE
                        else -> null
                    }
                }
            },
    ) {
        PlayerTopChrome(
            landscape = true,
            title = "魔法少女☆伊莉雅",
            serverLabel = "MeBox · 家庭服务器",
            settings = settings,
            pictureInPictureAvailable = true,
            danmakuEnabled = true,
            onBack = {},
            onPictureInPicture = {},
            onEngine = { menu = PlayerQuickMenu.ENGINE },
            onOpenDanmaku = { menu = PlayerQuickMenu.DANMAKU },
            onOpenScale = {},
            onSettings = {},
            onInfo = {},
            onCast = {},
            modifier = Modifier.align(Alignment.TopCenter),
        )

        PlayerSideChrome(
            landscape = true,
            settings = settings,
            locked = false,
            onLock = {},
            onRotate = {},
        )

        PlayerBottomChrome(
            landscape = true,
            seriesTitle = "魔法少女☆伊莉雅",
            episodeTitle = "S01E01 诞生!魔法少女!",
            techInfo = "EXO STRM",
            positionMs = 262_000L,
            durationMs = 1_631_000L,
            bufferedMs = 320_000L,
            isPlaying = false,
            hasPrevious = true,
            hasNext = true,
            speedLabel = "1.0×",
            settings = settings.copy(showQualityButton = true, showDownloadButton = true),
            onSeek = {},
            onSeekDragStateChange = {},
            onTogglePlay = {},
            onSeekBack = {},
            onSeekForward = {},
            onPlayPrevious = {},
            onPlayNext = {},
            onOpenSpeed = { menu = PlayerQuickMenu.SPEED },
            onOpenQuality = {},
            onOpenAudio = { menu = PlayerQuickMenu.AUDIO },
            onOpenSubtitle = { menu = PlayerQuickMenu.SUBTITLE },
            onOpenEpisodes = {},
            onDownload = {},
            modifier = Modifier.align(Alignment.BottomCenter),
        )

        menu?.let { current ->
            PlayerQuickMenuCard(
                menu = current,
                engineLabel = "EXO",
                speed = 1f,
                audioTracks = listOf(
                    PlayerQuickTrack(id = "a1", label = "日语 2.0", selected = true, detail = "jpn"),
                    PlayerQuickTrack(id = "a2", label = "中文 2.0", selected = false, detail = "chi"),
                ),
                subtitleOff = false,
                subtitleTracks = listOf(
                    PlayerQuickTrack(
                        id = "s1",
                        label = "简体中文(ASS)（外挂）· ASS 样式",
                        selected = true,
                        detail = "zh-CN",
                    ),
                    PlayerQuickTrack(
                        id = "s2",
                        label = "繁体中文(ASS)（外挂）· ASS 样式",
                        selected = false,
                        detail = "zh-TW",
                    ),
                    PlayerQuickTrack(
                        id = "s3",
                        label = "内嵌字幕（日本語）",
                        selected = false,
                        detail = "jpn",
                    ),
                ),
                danmakuEnabled = true,
                danmakuLoading = false,
                danmakuMatchLabel = "魔法少女☆伊莉雅 · 第 1 话",
                danmakuCount = 1286,
                osdVisible = false,
                vrEnabled = false,
                onSelectSpeed = {},
                onSelectAudio = {},
                onSelectSubtitle = {},
                onOpenSubtitleSearch = { menu = null },
                onOpenSubtitleSettings = { menu = null },
                onToggleDanmaku = {},
                onOpenDanmakuSearch = {},
                onOpenDanmakuSettings = {},
                onOpenEngine = {},
                onToggleVr = {},
                onToggleOsd = {},
                modifier = Modifier
                    .align(
                        if (current == PlayerQuickMenu.ENGINE) Alignment.TopEnd else Alignment.BottomEnd,
                    )
                    .padding(
                        end = 64.dp,
                        top = if (current == PlayerQuickMenu.ENGINE) 84.dp else 0.dp,
                        bottom = if (current == PlayerQuickMenu.ENGINE) 0.dp else 132.dp,
                    ),
            )
            // 浮层之外的遮罩：点一下收起，和真实播放页一致。
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(current) {
                        detectTapGestures { menu = null }
                    },
            )
        }
    }
}
