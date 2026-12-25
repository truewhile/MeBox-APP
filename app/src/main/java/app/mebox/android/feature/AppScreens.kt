package app.mebox.android.feature

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mebox.android.core.network.ServerAddress
import app.mebox.android.core.network.ServerInfo
import app.mebox.android.core.player.DecoderMode
import app.mebox.android.core.player.PlayerEngineKind
import app.mebox.android.core.player.SubtitlePreference
import app.mebox.android.core.player.SubtitlePriority
import app.mebox.android.core.ui.MeBoxButton
import app.mebox.android.core.ui.MeBoxCard
import app.mebox.android.core.ui.MeBoxColor
import app.mebox.android.core.ui.MeBoxDimens
import app.mebox.android.core.ui.MeBoxDivider
import app.mebox.android.core.ui.MeBoxEmptyState
import app.mebox.android.core.ui.MeBoxOutlinedButton
import app.mebox.android.core.ui.MeBoxSegmentedBar
import app.mebox.android.core.ui.MeBoxTextField
import app.mebox.android.core.ui.MeBoxTopBar
import app.mebox.android.feature.cache.ReaderStorageDialog
import app.mebox.android.feature.diagnostics.LogShareDialog
import app.mebox.android.feature.diagnostics.rememberLogExport
import app.mebox.android.feature.media.AccountHost

@Composable
fun MeBoxRoot(viewModel: MainViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val canOpenOffline by viewModel.canOpenOffline.collectAsStateWithLifecycle()
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        when (val current = state) {
            AppUiState.Loading -> {
                Box(Modifier.fillMaxSize()) {
                    LoadingScreen()
                    if (canOpenOffline) TextButton(
                        onClick = viewModel::openOfflineReader,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 36.dp),
                    ) { Text("直接进入离线书架") }
                }
            }
            is AppUiState.Offline -> app.mebox.android.feature.reader.OfflineReaderHost(current, viewModel)
            is AppUiState.Connection -> ConnectionScreen(current, viewModel)
            is AppUiState.Login -> LoginScreen(current, viewModel)
            is AppUiState.Account -> AccountHost(current, viewModel)
        }
    }
}

@Composable
private fun BrandMark(size: androidx.compose.ui.unit.Dp = 56.dp) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.3f))
            .background(
                Brush.linearGradient(
                    listOf(MeBoxColor.Accent, Color(0xFF58B5FF)),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "M",
            color = Color.White,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun LoadingScreen() {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BrandMark()
        Spacer(Modifier.height(18.dp))
        CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            "正在恢复会话…",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ConnectionScreen(state: AppUiState.Connection, viewModel: MainViewModel) {
    val exportLogs = rememberLogExport()
    var showLogShare by remember { mutableStateOf(false) }
    val logShareUrl by viewModel.logShare.url.collectAsStateWithLifecycle()
    val canOpenOffline by viewModel.canOpenOffline.collectAsStateWithLifecycle()
    LaunchedEffect(showLogShare) {
        if (showLogShare) viewModel.logShare.start() else viewModel.logShare.stop()
    }
    DisposableEffect(Unit) {
        onDispose { viewModel.logShare.stop() }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BrandMark(size = 52.dp)
            Spacer(Modifier.width(14.dp))
            Column {
                Text("MeBox", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "连接你的私人媒体库",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(28.dp))

        MeBoxCard {
            Column(Modifier.padding(18.dp)) {
                Text("连接服务器", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(16.dp))
                MeBoxTextField(
                    value = state.addressText,
                    onValueChange = viewModel::onAddressChange,
                    label = "服务器地址",
                    placeholder = "https://example.com:8443",
                    enabled = !state.testing,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "无协议时默认 HTTPS；首版只支持根路径部署（不支持 https://host/mebox 这类子路径）。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                state.error?.let { message ->
                    Spacer(Modifier.height(12.dp))
                    Text(
                        message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                state.notice?.let { message ->
                    Spacer(Modifier.height(12.dp))
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(18.dp))
                MeBoxButton(
                    onClick = viewModel::connect,
                    enabled = !state.testing,
                    loading = state.testing,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("测试连接")
                }
                if (canOpenOffline) {
                    TextButton(onClick = viewModel::openOfflineReader, modifier = Modifier.fillMaxWidth()) {
                        Text("进入离线书架")
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
        ) {
            TextButton(onClick = exportLogs) {
                Text(
                    "导出日志",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = { showLogShare = true }) {
                Text(
                    "局域网下载日志",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        Text(
            "账号密码只在本次登录中使用，不会写入手机存储。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    val pending = state.pendingCleartext
    if (pending != null) {
        CleartextRiskDialog(
            address = pending,
            onConfirm = viewModel::confirmCleartext,
            onDismiss = viewModel::dismissCleartext,
        )
    }

    if (showLogShare) {
        LogShareDialog(
            url = logShareUrl,
            onRefresh = { viewModel.logShare.restart() },
            onDismiss = { showLogShare = false },
        )
    }
}

@Composable
private fun CleartextRiskDialog(
    address: ServerAddress,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        shape = RoundedCornerShape(16.dp),
        onDismissRequest = onDismiss,
        title = { Text("使用 HTTP 连接？", style = MaterialTheme.typography.titleMedium) },
        text = {
            Text(
                "你输入的地址使用明文 HTTP（${address.origin}）。" +
                    "同一网络中的其他人可能看到你的账号、密码和播放内容。" +
                    "只有在信任该局域网时才继续。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("我了解风险，继续") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun LoginScreen(state: AppUiState.Login, viewModel: MainViewModel) {
    // 密码只保留在内存中，不写入 ViewModel 或 saved state。
    var password by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BrandMark(size = 52.dp)
            Spacer(Modifier.width(14.dp))
            Column {
                Text(
                    state.serverInfo.name,
                    style = MaterialTheme.typography.headlineSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${state.address.origin} · ${state.serverInfo.serverVersion}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(Modifier.height(28.dp))

        MeBoxCard {
            Column(Modifier.padding(18.dp)) {
                Text("登录账号", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(16.dp))
                MeBoxTextField(
                    value = state.username,
                    onValueChange = viewModel::onUsernameChange,
                    label = "用户名",
                    enabled = !state.submitting,
                )
                Spacer(Modifier.height(12.dp))
                MeBoxTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = "密码",
                    placeholder = "输入登录密码",
                    enabled = !state.submitting,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                state.error?.let { message ->
                    Spacer(Modifier.height(12.dp))
                    Text(
                        message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Spacer(Modifier.height(18.dp))
                MeBoxButton(
                    onClick = { viewModel.login(password) },
                    enabled = !state.submitting,
                    loading = state.submitting,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("登录")
                }
                Spacer(Modifier.height(6.dp))
                TextButton(
                    onClick = viewModel::backToConnection,
                    enabled = !state.submitting,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "更换服务器",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        Text(
            "密码只用于本次登录，不会保存在手机上。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private enum class ProfilePage { MAIN, PLAYBACK, ACCOUNT, DIAGNOSTICS }

@Composable
internal fun ProfileContent(
    state: AppUiState.Account,
    viewModel: MainViewModel,
    onOpenFavorites: (() -> Unit)? = null,
    onOpenHistory: (() -> Unit)? = null,
    onSubpageChange: (Boolean) -> Unit = {},
) {
    val currentEngine by viewModel.playerEngine.collectAsStateWithLifecycle()
    val decoderMode by viewModel.decoderMode.collectAsStateWithLifecycle()
    val subtitlePreference by viewModel.subtitlePreference.collectAsStateWithLifecycle()
    val homeReadingBar by viewModel.homeReadingBar.collectAsStateWithLifecycle()
    val exportLogs = rememberLogExport()
    val mainScrollState = rememberScrollState()
    var page by rememberSaveable { mutableStateOf(ProfilePage.MAIN) }
    var showLogShare by remember { mutableStateOf(false) }
    var showReaderStorage by remember(state.scope) { mutableStateOf(false) }
    val logShareUrl by viewModel.logShare.url.collectAsStateWithLifecycle()

    BackHandler(enabled = page != ProfilePage.MAIN) { page = ProfilePage.MAIN }
    LaunchedEffect(page) { onSubpageChange(page != ProfilePage.MAIN) }
    LaunchedEffect(showLogShare) {
        if (showLogShare) viewModel.logShare.start() else viewModel.logShare.stop()
    }
    DisposableEffect(Unit) {
        onDispose { viewModel.logShare.stop() }
    }

    when (page) {
        ProfilePage.MAIN -> ProfileMainPage(
            state = state,
            scrollState = mainScrollState,
            currentEngine = currentEngine,
            decoderMode = decoderMode,
            subtitlePreference = subtitlePreference,
            homeReadingBar = homeReadingBar,
            onOpenAccount = { page = ProfilePage.ACCOUNT },
            onOpenPlayback = { page = ProfilePage.PLAYBACK },
            onOpenDiagnostics = { page = ProfilePage.DIAGNOSTICS },
            onOpenFavorites = onOpenFavorites,
            onOpenHistory = onOpenHistory,
            onOpenReaderStorage = { showReaderStorage = true },
            onHomeReadingBarChange = viewModel::setHomeReadingBar,
        )
        ProfilePage.PLAYBACK -> ProfilePlaybackPage(
            currentEngine = currentEngine,
            decoderMode = decoderMode,
            subtitlePreference = subtitlePreference,
            onSelectEngine = viewModel::selectPlayerEngine,
            onSelectDecoder = viewModel::selectDecoderMode,
            onSubtitlesAutoLoadChange = viewModel::setSubtitlesAutoLoad,
            onSubtitlePrioritySelect = viewModel::setSubtitlePriority,
            onBack = { page = ProfilePage.MAIN },
        )
        ProfilePage.ACCOUNT -> ProfileAccountPage(
            state = state,
            onLogout = viewModel::logout,
            onBack = { page = ProfilePage.MAIN },
        )
        ProfilePage.DIAGNOSTICS -> ProfileDiagnosticsPage(
            onExportLogs = exportLogs,
            onOpenLogShare = { showLogShare = true },
            onBack = { page = ProfilePage.MAIN },
        )
    }

    if (showReaderStorage) {
        ReaderStorageDialog(
            mainViewModel = viewModel,
            onDismiss = { showReaderStorage = false },
        )
    }

    if (showLogShare) {
        LogShareDialog(
            url = logShareUrl,
            onRefresh = { viewModel.logShare.restart() },
            onDismiss = { showLogShare = false },
        )
    }
}

@Composable
private fun ProfileMainPage(
    state: AppUiState.Account,
    scrollState: ScrollState,
    currentEngine: PlayerEngineKind,
    decoderMode: DecoderMode,
    subtitlePreference: SubtitlePreference,
    homeReadingBar: Boolean,
    onOpenAccount: () -> Unit,
    onOpenPlayback: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenFavorites: (() -> Unit)?,
    onOpenHistory: (() -> Unit)?,
    onOpenReaderStorage: () -> Unit,
    onHomeReadingBarChange: (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = MeBoxDimens.ScreenPadding),
    ) {
        Spacer(Modifier.height(24.dp))
        Text("我的", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))

        ProfileAccountCard(state = state, onClick = onOpenAccount)

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (onOpenFavorites != null) {
                ProfileShortcut(
                    icon = Icons.Default.Favorite,
                    title = "我的收藏",
                    onClick = onOpenFavorites,
                    modifier = Modifier.weight(1f),
                )
            }
            if (onOpenHistory != null) {
                ProfileShortcut(
                    icon = Icons.Default.History,
                    title = "观看历史",
                    onClick = onOpenHistory,
                    modifier = Modifier.weight(1f),
                )
            }
            ProfileShortcut(
                icon = Icons.Default.Download,
                title = "缓存下载",
                onClick = onOpenReaderStorage,
                modifier = Modifier.weight(1f),
            )
        }

        ProfileSectionLabel("播放")
        MeBoxCard {
            ProfileMenuRow(
                icon = Icons.Default.PlayArrow,
                title = "播放内核",
                value = currentEngine.shortLabel,
                onClick = onOpenPlayback,
            )
            MeBoxDivider(modifier = Modifier.padding(start = 58.dp))
            ProfileMenuRow(
                icon = Icons.Default.Memory,
                title = "解码方式",
                value = decoderMode.label,
                onClick = onOpenPlayback,
            )
            MeBoxDivider(modifier = Modifier.padding(start = 58.dp))
            ProfileMenuRow(
                icon = Icons.Default.Subtitles,
                title = "字幕",
                value = subtitleSummary(subtitlePreference),
                onClick = onOpenPlayback,
            )
        }

        ProfileSectionLabel("阅读")
        MeBoxCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ProfileIconBadge(Icons.AutoMirrored.Filled.MenuBook)
                Spacer(Modifier.width(12.dp))
                Text(
                    "首页阅读悬浮条",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = homeReadingBar,
                    onCheckedChange = onHomeReadingBarChange,
                )
            }
        }

        ProfileSectionLabel("其他")
        MeBoxCard {
            ProfileMenuRow(
                icon = Icons.Default.Description,
                title = "诊断与日志",
                onClick = onOpenDiagnostics,
            )
            MeBoxDivider(modifier = Modifier.padding(start = 58.dp))
            ProfileMenuRow(
                icon = Icons.Default.Info,
                title = "关于 MeBox",
                value = "服务端 ${state.serverInfo.serverVersion}",
            )
        }

        state.notice?.let { notice ->
            Spacer(Modifier.height(16.dp))
            MeBoxCard {
                Text(
                    notice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(14.dp),
                )
            }
        }

        Spacer(Modifier.height(MeBoxDimens.ContentBottomPadding))
    }
}

@Composable
private fun ProfileAccountCard(state: AppUiState.Account, onClick: () -> Unit) {
    MeBoxCard(onClick = onClick) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ProfileAvatar(displayName(state))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        displayName(state),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(6.dp))
                    ProfileBadge(state.user.role.ifBlank { "用户" })
                    state.user.tier.takeIf { it.isNotBlank() }?.let { tier ->
                        Spacer(Modifier.width(4.dp))
                        ProfileBadge(tier)
                    }
                }
                Spacer(Modifier.height(5.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(MeBoxColor.Success),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        "已连接 · ${state.serverInfo.name}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun ProfileShortcut(
    icon: ImageVector,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    MeBoxCard(modifier = modifier, onClick = onClick) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 13.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.height(7.dp))
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ProfilePlaybackPage(
    currentEngine: PlayerEngineKind,
    decoderMode: DecoderMode,
    subtitlePreference: SubtitlePreference,
    onSelectEngine: (PlayerEngineKind) -> Unit,
    onSelectDecoder: (DecoderMode) -> Unit,
    onSubtitlesAutoLoadChange: (Boolean) -> Unit,
    onSubtitlePrioritySelect: (SubtitlePriority) -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        MeBoxTopBar(title = "播放与字幕", onBack = onBack)
        Column(Modifier.padding(horizontal = MeBoxDimens.ScreenPadding)) {
            ProfileSectionLabel("播放内核")
            MeBoxCard {
                Column(Modifier.padding(12.dp)) {
                    MeBoxSegmentedBar(
                        labels = PlayerEngineKind.entries.map { it.shortLabel },
                        selectedIndex = PlayerEngineKind.entries.indexOf(currentEngine),
                        onSelect = { onSelectEngine(PlayerEngineKind.entries[it]) },
                        modifier = Modifier.fillMaxWidth(),
                        fillWidth = true,
                    )
                    Spacer(Modifier.height(10.dp))
                    ProfileSettingHint(currentEngine.description)
                }
            }

            ProfileSectionLabel("解码方式")
            MeBoxCard {
                Column(Modifier.padding(12.dp)) {
                    MeBoxSegmentedBar(
                        labels = DecoderMode.entries.map { it.label },
                        selectedIndex = DecoderMode.entries.indexOf(decoderMode),
                        onSelect = { onSelectDecoder(DecoderMode.entries[it]) },
                        modifier = Modifier.fillMaxWidth(),
                        fillWidth = true,
                    )
                    Spacer(Modifier.height(10.dp))
                    ProfileSettingHint(decoderMode.description)
                }
            }

            ProfileSectionLabel("字幕")
            MeBoxCard {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("自动加载字幕", style = MaterialTheme.typography.bodyLarge)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (subtitlePreference.autoLoad) {
                                    "开播时按优先语言自动选中字幕"
                                } else {
                                    "起播不选字幕，需要时在播放页手动打开"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = subtitlePreference.autoLoad,
                            onCheckedChange = onSubtitlesAutoLoadChange,
                        )
                    }
                    if (subtitlePreference.autoLoad) {
                        MeBoxDivider()
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                            Text(
                                "优先语言",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(8.dp))
                            MeBoxSegmentedBar(
                                labels = SubtitlePriority.entries.map { it.label },
                                selectedIndex = SubtitlePriority.entries.indexOf(
                                    subtitlePreference.priority,
                                ),
                                onSelect = { onSubtitlePrioritySelect(SubtitlePriority.entries[it]) },
                                modifier = Modifier.fillMaxWidth(),
                                fillWidth = true,
                            )
                            Spacer(Modifier.height(10.dp))
                            ProfileSettingHint(subtitlePreference.priority.description)
                        }
                    }
                }
            }
            Spacer(Modifier.height(MeBoxDimens.ContentBottomPadding))
        }
    }
}

@Composable
private fun ProfileSettingHint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 2.dp),
    )
}

@Composable
private fun ProfileAccountPage(
    state: AppUiState.Account,
    onLogout: () -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        MeBoxTopBar(title = "账号与服务器", onBack = onBack)
        Column(Modifier.padding(horizontal = MeBoxDimens.ScreenPadding)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ProfileAvatar(name = displayName(state), large = true)
                Spacer(Modifier.height(10.dp))
                Text(
                    displayName(state),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    accountSubtitle(state),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            ProfileSectionLabel("服务器")
            MeBoxCard {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    InfoRow("名称", state.serverInfo.name)
                    MeBoxDivider()
                    InfoRow("地址", state.address.origin)
                    MeBoxDivider()
                    InfoRow("版本", state.serverInfo.serverVersion)
                    MeBoxDivider()
                    InfoRow("状态", "已连接", connected = true)
                }
            }

            ProfileSectionLabel("本机")
            MeBoxCard {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    InfoRow("设备名称", state.deviceLabel)
                }
            }

            Spacer(Modifier.height(24.dp))
            MeBoxOutlinedButton(
                onClick = onLogout,
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (state.busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Icon(
                        Icons.AutoMirrored.Filled.ExitToApp,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("退出登录", color = MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.height(28.dp))
        }
    }
}

@Composable
private fun ProfileDiagnosticsPage(
    onExportLogs: () -> Unit,
    onOpenLogShare: () -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        MeBoxTopBar(title = "诊断与日志", onBack = onBack)
        Column(Modifier.padding(horizontal = MeBoxDimens.ScreenPadding)) {
            Spacer(Modifier.height(8.dp))
            MeBoxCard {
                ProfileMenuRow(
                    icon = Icons.Default.Description,
                    title = "导出日志到文件夹",
                    subtitle = "生成 ZIP，保存到你选择的文件夹",
                    onClick = onExportLogs,
                )
                MeBoxDivider(modifier = Modifier.padding(start = 58.dp))
                ProfileMenuRow(
                    icon = Icons.Default.Wifi,
                    title = "局域网下载日志",
                    subtitle = "同一网络下用手机或电脑扫码下载",
                    onClick = onOpenLogShare,
                )
            }
            Spacer(Modifier.height(MeBoxDimens.ContentBottomPadding))
        }
    }
}

@Composable
private fun ProfileSectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, top = 16.dp, bottom = 7.dp),
    )
}

@Composable
private fun ProfileAvatar(name: String, large: Boolean = false) {
    val avatarSize = if (large) 72.dp else 52.dp
    Box(
        modifier = Modifier
            .size(avatarSize)
            .clip(CircleShape)
            .background(
                Brush.linearGradient(
                    listOf(MeBoxColor.Accent, Color(0xFF58B5FF)),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            name.trim().uppercase().take(1).ifBlank { "M" },
            color = Color.White,
            style = if (large) {
                MaterialTheme.typography.headlineMedium
            } else {
                MaterialTheme.typography.titleLarge
            },
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun ProfileIconBadge(icon: ImageVector) {
    Box(
        modifier = Modifier
            .size(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(17.dp),
        )
    }
}

private fun displayName(state: AppUiState.Account): String =
    state.user.nickname.ifBlank { state.user.username }.ifBlank { "MeBox 用户" }

private fun accountSubtitle(state: AppUiState.Account): String = buildList {
    if (state.user.username.isNotBlank()) add("@${state.user.username}")
    add(state.user.role.ifBlank { "用户" })
    if (state.user.tier.isNotBlank()) add(state.user.tier)
}.joinToString(" · ")

private fun subtitleSummary(preference: SubtitlePreference): String =
    if (preference.autoLoad) preference.priority.label else "关闭"

@Composable
private fun ProfileBadge(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shape = RoundedCornerShape(6.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun ProfileMenuRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    value: String? = null,
    onClick: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ProfileIconBadge(icon)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (!value.isNullOrBlank()) {
            Spacer(Modifier.width(10.dp))
            Text(
                value,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onClick != null) {
            Spacer(Modifier.width(2.dp))
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String, connected: Boolean = false) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(72.dp),
        )
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (connected) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(MeBoxColor.Success),
                )
                Spacer(Modifier.width(5.dp))
            }
            Text(
                value,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.End,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Suppress("unused")
private fun previewInfo(): ServerInfo = ServerInfo(
    name = "MeBox",
    serverId = "preview",
    serverVersion = "MeBox-v1.0.0",
)
