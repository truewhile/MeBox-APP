package app.mebox.android.feature.cache

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mebox.android.core.reader.ReaderBookStorage
import app.mebox.android.core.reader.ReaderCacheKind
import app.mebox.android.core.reader.ReaderCachePolicy
import app.mebox.android.core.ui.MeBoxCard
import app.mebox.android.core.ui.MeBoxColor
import app.mebox.android.core.ui.MeBoxDimens
import app.mebox.android.core.ui.MeBoxIconButton
import app.mebox.android.feature.AppUiState
import app.mebox.android.feature.MainViewModel
import app.mebox.android.feature.reader.ReaderCover
import java.util.Locale

/** 手机和电视共用的阅读存储管理；扫描和清理的生命周期均由 ViewModel 管理。 */
@Composable
fun ReaderStorageDialog(
    mainViewModel: MainViewModel,
    onDismiss: () -> Unit,
) {
    val state by mainViewModel.readerStorage.collectAsStateWithLifecycle()
    val appState by mainViewModel.state.collectAsStateWithLifecycle()
    val origin = (appState as? AppUiState.Account)?.address?.origin.orEmpty()
    LaunchedEffect(mainViewModel) { mainViewModel.refreshReaderStorage() }
    ReaderStorageContent(
        state = state,
        onRefresh = mainViewModel::refreshReaderStorage,
        onClear = mainViewModel::clearReaderBookStorage,
        onDismiss = onDismiss,
        origin = origin,
    )
}

/** 独立状态入口用于界面测试；不依赖登录、不直接访问存储。 */
@Composable
internal fun ReaderStorageContent(
    state: ReaderStorageUiState,
    onRefresh: () -> Unit,
    onClear: (String, ReaderCacheKind) -> Unit,
    onDismiss: () -> Unit,
    origin: String = "",
) {
    var selection by remember { mutableStateOf<StorageSelection?>(null) }
    var showRules by remember { mutableStateOf(false) }
    val backFocus = remember { FocusRequester() }
    val enabled = !state.loading && !state.busy
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { backFocus.requestFocus() }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxHeight()
                        .widthIn(max = 840.dp)
                        .fillMaxWidth(),
                ) {
                    ReaderStorageHeader(
                        enabled = enabled,
                        onRefresh = onRefresh,
                        onBack = onDismiss,
                        backFocus = backFocus,
                    )
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = MeBoxDimens.ScreenPadding,
                            end = MeBoxDimens.ScreenPadding,
                            top = 6.dp,
                            bottom = 24.dp,
                        ),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (state.books.isNotEmpty()) {
                            item(key = "summary") { ReaderStorageSummary(state.books) }
                        }
                        if (state.loading || state.busy) {
                            item(key = "progress") { ReaderStorageProgress(busy = state.busy) }
                        }
                        state.error?.let { message ->
                            item(key = "error") {
                                ReaderStorageBanner(
                                    message = message,
                                    error = true,
                                    actionLabel = "重试",
                                    enabled = enabled,
                                    onAction = onRefresh,
                                )
                            }
                        }
                        state.notice?.let { message ->
                            item(key = "notice") {
                                ReaderStorageBanner(message = message, error = false)
                            }
                        }
                        if (state.books.isEmpty() && !state.loading && !state.busy && state.error == null) {
                            item(key = "empty") { ReaderStorageEmptyState() }
                        }
                        items(state.books, key = { "book-${it.bookId}" }) { book ->
                            ReaderStorageBook(
                                book = book,
                                origin = origin,
                                enabled = enabled,
                                onSelect = { kind -> selection = StorageSelection(book, kind) },
                            )
                        }
                        if (state.books.isNotEmpty()) {
                            item(key = "rules") {
                                ReaderStorageRules(
                                    expanded = showRules,
                                    onToggle = { showRules = !showRules },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    selection?.let { pending ->
        ReaderStorageConfirmation(
            selection = pending,
            origin = origin,
            enabled = enabled && state.books.any { it.bookId == pending.book.bookId },
            onDismiss = { selection = null },
            onConfirm = {
                selection = null
                onClear(pending.book.bookId, pending.kind)
            },
        )
    }
}

@Composable
private fun ReaderStorageHeader(
    enabled: Boolean,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
    backFocus: FocusRequester,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 8.dp, top = 10.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MeBoxIconButton(
            icon = Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = "返回",
            onClick = onBack,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.focusRequester(backFocus),
        )
        Column(Modifier.weight(1f)) {
            Text(
                "缓存下载",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "自动缓存与手动下载",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(
            onClick = onRefresh,
            enabled = enabled,
        ) { Text("刷新") }
    }
}

@Composable
private fun ReaderStorageSummary(books: List<ReaderBookStorage>) {
    val automaticBytes = books.sumOf { it.automaticBytes }
    val downloadBytes = books.sumOf { it.downloadBytes }
    val automaticChapters = books.sumOf { it.automaticChapters }
    val downloadChapters = books.sumOf { it.downloadChapters }
    val totalChapters = automaticChapters + downloadChapters
    MeBoxCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "总占用",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        storageBytes(automaticBytes + downloadBytes),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        "${books.size} 本书",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        if (totalChapters > 0) "$totalChapters 项内容" else "暂无章节内容",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            StorageUsageBar(automaticBytes, downloadBytes)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StorageMetric(
                    modifier = Modifier.weight(1f),
                    dotColor = MaterialTheme.colorScheme.primary,
                    label = "自动缓存",
                    bytes = automaticBytes,
                    detail = storageDetail(automaticBytes, automaticChapters, "仅书目信息"),
                )
                StorageMetric(
                    modifier = Modifier.weight(1f),
                    dotColor = MeBoxColor.Success,
                    label = "手动下载",
                    bytes = downloadBytes,
                    detail = storageDetail(downloadBytes, downloadChapters, null),
                )
            }
        }
    }
}

@Composable
private fun StorageMetric(
    modifier: Modifier,
    dotColor: Color,
    label: String,
    bytes: Long,
    detail: String,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 10.dp, vertical = 9.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            storageBytes(bytes),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
        Text(
            detail,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StorageUsageBar(
    automaticBytes: Long,
    downloadBytes: Long,
    modifier: Modifier = Modifier,
    height: Dp = 6.dp,
) {
    if (automaticBytes + downloadBytes <= 0) return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(percent = 50))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        if (automaticBytes > 0) {
            Box(
                modifier = Modifier
                    .weight(automaticBytes.toFloat())
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
        if (downloadBytes > 0) {
            Box(
                modifier = Modifier
                    .weight(downloadBytes.toFloat())
                    .fillMaxHeight()
                    .background(MeBoxColor.Success),
            )
        }
    }
}

@Composable
private fun ReaderStorageProgress(busy: Boolean) {
    MeBoxCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                if (busy) "正在清理，请稍候…" else "正在统计阅读存储…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ReaderStorageBanner(
    message: String,
    error: Boolean,
    actionLabel: String? = null,
    enabled: Boolean = true,
    onAction: (() -> Unit)? = null,
) {
    val container = if (error) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }
    val content = if (error) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onPrimaryContainer
    }
    Surface(
        color = container,
        contentColor = content,
        shape = RoundedCornerShape(MeBoxDimens.CardRadius),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                if (error) Icons.Default.Info else Icons.Default.CheckCircle,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            if (actionLabel != null && onAction != null) {
                Spacer(Modifier.width(8.dp))
                TextButton(
                    onClick = onAction,
                    enabled = enabled,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = content,
                        disabledContentColor = content.copy(alpha = 0.38f),
                    ),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) { Text(actionLabel) }
            }
        }
    }
}

@Composable
private fun ReaderStorageEmptyState() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.Storage,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(26.dp),
            )
        }
        Text(
            "暂无阅读缓存或下载。阅读时的自动缓存和手动下载会显示在这里。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ReaderStorageBook(
    book: ReaderBookStorage,
    origin: String,
    enabled: Boolean,
    onSelect: (ReaderCacheKind) -> Unit,
) {
    val title = book.name.ifBlank { book.bookId }
    val hasAutomatic = book.automaticBytes > 0 || book.automaticChapters > 0
    val hasDownload = book.downloadBytes > 0 || book.downloadChapters > 0
    val hasAny = hasAutomatic || hasDownload
    MeBoxCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                ReaderCover(
                    url = book.coverUrl,
                    origin = origin,
                    title = title,
                    modifier = Modifier
                        .width(56.dp)
                        .height(76.dp),
                    radius = 8.dp,
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        book.bookTypeLabel()?.let { label ->
                            Spacer(Modifier.width(8.dp))
                            ReaderBookTypeTag(label)
                        }
                    }
                    if (book.author.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            book.author,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    StorageKindLine(
                        color = MaterialTheme.colorScheme.primary,
                        label = "自动缓存",
                        bytes = book.automaticBytes,
                        chapters = book.automaticChapters,
                        metadataNote = "仅书目信息",
                    )
                    Spacer(Modifier.height(3.dp))
                    StorageKindLine(
                        color = MeBoxColor.Success,
                        label = "手动下载",
                        bytes = book.downloadBytes,
                        chapters = book.downloadChapters,
                    )
                }
            }
            StorageUsageBar(book.automaticBytes, book.downloadBytes, height = 4.dp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { onSelect(ReaderCacheKind.AUTOMATIC) },
                    enabled = enabled && hasAutomatic,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) { Text("清除自动缓存", maxLines = 1) }
                OutlinedButton(
                    onClick = { onSelect(ReaderCacheKind.DOWNLOAD) },
                    enabled = enabled && hasDownload,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) { Text("删除下载", maxLines = 1) }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = { onSelect(ReaderCacheKind.ALL) },
                    enabled = enabled && hasAny,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) { Text("清空全部") }
            }
        }
    }
}

@Composable
private fun ReaderBookTypeTag(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shape = RoundedCornerShape(6.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            maxLines = 1,
        )
    }
}

@Composable
private fun StorageKindLine(
    color: Color,
    label: String,
    bytes: Long,
    chapters: Int,
    metadataNote: String? = null,
) {
    val active = bytes > 0 || chapters > 0
    val summary = when {
        chapters > 0 -> "$label ${storageBytes(bytes)} · $chapters 项"
        bytes > 0 && metadataNote != null -> "$label ${storageBytes(bytes)} · $metadataNote"
        else -> "$label ${storageBytes(bytes)}"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (active) color else color.copy(alpha = 0.35f)),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            summary,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (active) 1f else 0.6f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ReaderStorageRules(
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "自动缓存上限 ${ReaderCachePolicy.AUTOMATIC_MAX_BYTES / (1024L * 1024L)} MiB，手动下载受保护",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onToggle,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) { Text(if (expanded) "收起规则" else "清理规则") }
        }
        if (expanded) {
            Spacer(Modifier.height(4.dp))
            MeBoxCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "自动缓存保留每本书前 5 章、当前章和后 5 章；达到上限后自动淘汰旧缓存。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "手动下载不计入自动缓存上限，也不会被自动淘汰；只有选择“删除下载”或“清空全部”才会删除。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "旧版本未分类内容按历史下载保护。统计项包含未完成资源，同一章可能同时有预加载和软解音源。清理正在收听的书会先停止播放。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun ReaderStorageConfirmation(
    selection: StorageSelection,
    origin: String,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { cancelFocus.requestFocus() }
    }
    val book = selection.book
    val title = book.name.ifBlank { book.bookId }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("确认${selection.kind.actionLabel()}？") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ReaderCover(
                        url = book.coverUrl,
                        origin = origin,
                        title = title,
                        modifier = Modifier
                            .width(44.dp)
                            .height(60.dp),
                        radius = 6.dp,
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (book.author.isNotBlank()) {
                            Text(
                                book.author,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            "书籍 ID：${book.bookId}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Text(
                    when (selection.kind) {
                        ReaderCacheKind.AUTOMATIC ->
                            "将清除这本书的自动缓存：${storageBytes(book.automaticBytes)}，${book.automaticChapters} 项。手动下载会保留。"
                        ReaderCacheKind.DOWNLOAD ->
                            "将删除这本书的手动下载：${storageBytes(book.downloadBytes)}，${book.downloadChapters} 项。自动缓存会保留。"
                        ReaderCacheKind.ALL ->
                            "将清空这本书的全部自动缓存和手动下载：${storageBytes(book.totalBytes)}。\n" +
                                "自动缓存：${storageBytes(book.automaticBytes)}，${book.automaticChapters} 项\n" +
                                "手动下载：${storageBytes(book.downloadBytes)}，${book.downloadChapters} 项"
                    },
                )
                Text(
                    "如果正在播放（听书）这本书，会先停止播放。删除后不可撤销，离线时这些章节不可用。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = enabled) {
                Text(
                    "确认${selection.kind.actionLabel()}",
                    color = if (enabled) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    },
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.focusRequester(cancelFocus)) {
                Text("取消")
            }
        },
    )
}

private data class StorageSelection(val book: ReaderBookStorage, val kind: ReaderCacheKind)

private fun ReaderCacheKind.actionLabel(): String = when (this) {
    ReaderCacheKind.AUTOMATIC -> "清除自动缓存"
    ReaderCacheKind.DOWNLOAD -> "删除下载"
    ReaderCacheKind.ALL -> "清空全部"
}

private fun storageDetail(bytes: Long, chapters: Int, metadataOnlyLabel: String?): String = when {
    chapters > 0 -> "$chapters 项"
    bytes > 0 -> metadataOnlyLabel ?: "未分类文件"
    else -> "0 项"
}

private fun ReaderBookStorage.bookTypeLabel(): String? = when (bookType) {
    0 -> "文本"
    1 -> "音频"
    2 -> "漫画"
    3 -> "视频"
    else -> null
}

private fun storageBytes(bytes: Long): String {
    val safeBytes = bytes.coerceAtLeast(0)
    val unit = when {
        safeBytes >= 1024L * 1024 * 1024 -> "GiB" to (1024L * 1024 * 1024)
        safeBytes >= 1024L * 1024 -> "MiB" to (1024L * 1024)
        safeBytes >= 1024L -> "KiB" to 1024L
        else -> return "$safeBytes B"
    }
    return String.format(Locale.ROOT, "%.1f %s", safeBytes.toDouble() / unit.second, unit.first)
}
