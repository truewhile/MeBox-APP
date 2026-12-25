package app.mebox.android.feature

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.mebox.android.BuildConfig
import app.mebox.android.core.auth.MobileSessionRepository
import app.mebox.android.core.input.PhoneInputEvent
import app.mebox.android.core.log.DiagnosticsLog
import app.mebox.android.core.model.AccountScope
import app.mebox.android.core.network.ApiResult
import app.mebox.android.core.network.MeBoxApiClient
import app.mebox.android.core.network.MobileUser
import app.mebox.android.core.network.ServerAddress
import app.mebox.android.core.network.ServerAddressError
import app.mebox.android.core.network.ServerAddressResult
import app.mebox.android.core.network.ServerCompatibility
import app.mebox.android.core.network.ServerInfo
import app.mebox.android.core.player.DecoderMode
import app.mebox.android.core.player.PlayerEngineKind
import app.mebox.android.core.player.PlayerUiSettings
import app.mebox.android.core.player.SubtitlePreference
import app.mebox.android.core.player.SubtitlePriority
import app.mebox.android.core.player.vr.VrDisplayMode
import app.mebox.android.core.player.vr.VrProjection
import app.mebox.android.core.player.vr.VrSettings
import app.mebox.android.core.player.vr.VrStereo
import app.mebox.android.di.AppContainer
import app.mebox.android.core.reader.ReaderBookStorage
import app.mebox.android.core.reader.ReaderCacheKind
import app.mebox.android.core.reader.enrichReaderBookStorage
import app.mebox.android.core.reader.mergeReaderBookStorage
import app.mebox.android.feature.cache.ReaderStorageUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface AppUiState {
    data object Loading : AppUiState

    data class Connection(
        val addressText: String,
        val testing: Boolean = false,
        val error: String? = null,
        val notice: String? = null,
        val pendingCleartext: ServerAddress? = null,
    ) : AppUiState

    data class Login(
        val address: ServerAddress,
        val serverInfo: ServerInfo,
        val username: String = "",
        val submitting: Boolean = false,
        val error: String? = null,
    ) : AppUiState

    data class Offline(val address: ServerAddress, val scope: AccountScope) : AppUiState

    data class Account(
        val address: ServerAddress,
        val serverInfo: ServerInfo,
        val scope: AccountScope,
        val user: MobileUser,
        val deviceLabel: String,
        val busy: Boolean = false,
        val notice: String? = null,
    ) : AppUiState
}

/**
 * 单 Activity 的顶层状态机：连接 → 登录 → 账号。
 *
 * 会话恢复在启动时执行；只有明确的会话撤销/账号状态才会清除本地凭证，
 * 临时网络故障保留凭证并提示重试。
 */
class MainViewModel(private val container: AppContainer) : ViewModel() {

    private val _state = MutableStateFlow<AppUiState>(AppUiState.Loading)
    val state: StateFlow<AppUiState> = _state.asStateFlow()

    /**
     * 「能否进入离线书架」只从内存读取：凭证和服务器快照的校验在 IO 上完成，
     * 组合期间不触碰磁盘或 Keystore。
     */
    private val _canOpenOffline = MutableStateFlow(false)
    val canOpenOffline: StateFlow<Boolean> = _canOpenOffline.asStateFlow()

    /** 离线宿主与它的 ViewModel 工厂；进入离线时一次性构建，组合期间不再读盘。 */
    @Volatile
    private var offlineEntry: Pair<AppUiState.Offline, ViewModelProvider.Factory>? = null

    /**
     * 当前选择的播放内核。选择结果保存在本机，玩家在「我的 → 播放设置」
     * 或播放页的「更多」面板里切换后立即生效。
     */
    private val _playerEngine = MutableStateFlow(
        PlayerEngineKind.fromKey(container.preferences.playerEngine),
    )
    val playerEngine: StateFlow<PlayerEngineKind> = _playerEngine.asStateFlow()

    /**
     * 解码方式：自动 / 强制硬件 / 强制软件。和内核选择一起保存在本机，
     * 下次起播时生效；电视端和手机端共用。
     */
    private val _decoderMode = MutableStateFlow(
        DecoderMode.fromKey(container.preferences.decoderMode),
    )
    val decoderMode: StateFlow<DecoderMode> = _decoderMode.asStateFlow()

    /**
     * 字幕自动加载与优先语言。播放页起播时按它自动选一条字幕；
     * 结果同样只保存在本机，不上传服务端。
     */
    private val _subtitlePreference = MutableStateFlow(loadSubtitlePreference())
    val subtitlePreference: StateFlow<SubtitlePreference> = _subtitlePreference.asStateFlow()

    /**
     * VR 参数（投影/立体/显示方式/镜头校正）。
     *
     * 是否进入 VR 由播放页按本次播放决定，不在这里持久化；这里只保存用户
     * 上一次选择的观看方式，下次打开 VR 面板时直接沿用。
     */
    private val _vrSettings = MutableStateFlow(loadVrSettings())
    val vrSettings: StateFlow<VrSettings> = _vrSettings.asStateFlow()

    /**
     * 首页底部「继续阅读/收听」悬浮条的显示开关。
     * 与播放设置一样只保存在本机，不写入服务端账号配置。
     */
    private val _homeReadingBar = MutableStateFlow(container.preferences.homeReadingBar)
    val homeReadingBar: StateFlow<Boolean> = _homeReadingBar.asStateFlow()

    /**
     * 播放器界面与手势偏好（双击/长按动作、按钮显隐、方向、连续播放等）。
     * 播放页直接读取；修改后立即写回本机并驱动界面重组。
     */
    private val _playerUiSettings = MutableStateFlow(container.preferences.playerUiSettings)
    val playerUiSettings: StateFlow<PlayerUiSettings> = _playerUiSettings.asStateFlow()

    fun selectPlayerEngine(kind: PlayerEngineKind) {
        container.preferences.playerEngine = kind.key
        _playerEngine.value = kind
        DiagnosticsLog.i("Play", "切换播放内核为 ${kind.key}")
    }

    fun setHomeReadingBar(enabled: Boolean) {
        container.preferences.homeReadingBar = enabled
        _homeReadingBar.value = enabled
        DiagnosticsLog.i("Reader", "首页阅读悬浮条: $enabled")
    }

    fun selectDecoderMode(mode: DecoderMode) {
        container.preferences.decoderMode = mode.key
        _decoderMode.value = mode
        DiagnosticsLog.i("Play", "切换解码方式为 ${mode.key}")
    }

    fun setSubtitlesAutoLoad(enabled: Boolean) {
        container.preferences.subtitlesAutoLoad = enabled
        _subtitlePreference.value = _subtitlePreference.value.copy(autoLoad = enabled)
        DiagnosticsLog.i("Play", "字幕自动加载: $enabled")
    }

    fun setSubtitlePriority(priority: SubtitlePriority) {
        container.preferences.subtitlePriority = priority.key
        _subtitlePreference.value = _subtitlePreference.value.copy(priority = priority)
        DiagnosticsLog.i("Play", "字幕优先语言: ${priority.key}")
    }

    fun updatePlayerUiSettings(settings: PlayerUiSettings) {
        container.preferences.playerUiSettings = settings
        _playerUiSettings.value = settings
    }

    fun setVrSettings(settings: VrSettings) {
        container.preferences.vrProjection = settings.projection.key
        container.preferences.vrStereo = settings.stereo.key
        container.preferences.vrDisplay = settings.display.key
        container.preferences.vrLensCorrection = settings.lensCorrection
        _vrSettings.value = settings
    }

    private fun loadVrSettings(): VrSettings = VrSettings(
        projection = VrProjection.fromKey(container.preferences.vrProjection),
        stereo = VrStereo.fromKey(container.preferences.vrStereo),
        display = VrDisplayMode.fromKey(container.preferences.vrDisplay),
        lensCorrection = container.preferences.vrLensCorrection,
    )

    private fun loadSubtitlePreference(): SubtitlePreference = SubtitlePreference(
        autoLoad = container.preferences.subtitlesAutoLoad,
        priority = SubtitlePriority.fromKey(container.preferences.subtitlePriority),
    )

    private val _readerStorage = MutableStateFlow(ReaderStorageUiState())
    val readerStorage: StateFlow<ReaderStorageUiState> = _readerStorage.asStateFlow()
    private var storageJob: Job? = null
    private var storageRequest = 0L

    fun refreshReaderStorage() {
        if (_readerStorage.value.busy) return
        val account = (_state.value as? AppUiState.Account)?.scope ?: return
        val token = ++storageRequest
        storageJob?.cancel()
        _readerStorage.value = app.mebox.android.feature.cache.ReaderStorageUiState(loading = true)
        storageJob = viewModelScope.launch {
            try {
                val books = withContext(Dispatchers.IO) { loadReaderStorage(account) }
                if (token == storageRequest && (_state.value as? AppUiState.Account)?.scope == account) {
                    _readerStorage.value = app.mebox.android.feature.cache.ReaderStorageUiState(books = books)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (token == storageRequest && (_state.value as? AppUiState.Account)?.scope == account) {
                    _readerStorage.value = app.mebox.android.feature.cache.ReaderStorageUiState(error = "无法读取本机存储，请重试")
                }
            }
        }
    }

    /** 仅在 IO 线程调用：合并主缓存、本地软解音频，并用本机书架快照补充封面等展示信息。 */
    private fun loadReaderStorage(account: AccountScope): List<ReaderBookStorage> {
        val main = container.readerCache.listBookStorage(account)
        val local = container.readerAudioLocalSource.listBookStorage(account)
        val catalog = container.readerCache.readShelf(account).orEmpty()
        return enrichReaderBookStorage(mergeReaderBookStorage(main, local), catalog)
    }

    fun clearReaderBookStorage(bookId: String, kind: ReaderCacheKind) {
        val account = (_state.value as? AppUiState.Account)?.scope ?: return
        if (_readerStorage.value.busy || _readerStorage.value.books.none { it.bookId == bookId }) return
        val token = ++storageRequest
        storageJob?.cancel()
        _readerStorage.value = _readerStorage.value.copy(busy = true, error = null, notice = null)
        // 删除当前音轨前解除文件占用；不影响其它书正在播放的内容。
        if (container.readerAudio.storageContext()?.let { it.first == account && it.second.id == bookId } == true) {
            container.readerAudio.stop()
        }
        storageJob = viewModelScope.launch {
            try {
                val (success, books) = withContext(Dispatchers.IO) {
                    val mainCleared = container.readerCache.clearContent(account, bookId, kind)
                    val localCleared = if (kind != app.mebox.android.core.reader.ReaderCacheKind.DOWNLOAD) {
                        container.readerAudioLocalSource.clearBook(account, bookId)
                    } else true
                    (mainCleared && localCleared) to loadReaderStorage(account)
                }
                if (token == storageRequest && (_state.value as? AppUiState.Account)?.scope == account) {
                    _readerStorage.value = app.mebox.android.feature.cache.ReaderStorageUiState(
                        books = books, notice = if (success) "已清理所选内容" else null,
                        error = if (success) null else "部分文件未能删除，请重试",
                    )
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (token == storageRequest && (_state.value as? AppUiState.Account)?.scope == account) {
                    _readerStorage.value = _readerStorage.value.copy(busy = false, error = "清理未完成，请重试")
                }
            }
        }
    }

    /** 电视端手机扫码输入服务；手机端不启动，但保留同一个入口方便共用 ViewModel。 */
    val phoneInput get() = container.phoneInput

    /** 日志局域网下载服务，由「我的 → 诊断与日志」打开。 */
    val logShare get() = container.logShare

    private var repository: MobileSessionRepository? = null

    /** 冷启动网络失败后的自动重试任务；同一时间只保留一个。 */
    private var restoreRetryJob: Job? = null
    private var sessionJob: Job? = null
    private var connectionJob: Job? = null

    init {
        sessionJob = viewModelScope.launch { restoreSession() }
        viewModelScope.launch {
            // 只在从登录/账号页回到连接页时校验一次离线入口条件。
            var checked = false
            _state.collect { current ->
                val canEnter = current is AppUiState.Loading || current is AppUiState.Connection
                if (!canEnter) {
                    checked = false
                    _canOpenOffline.value = false
                } else if (!checked) {
                    checked = true
                    _canOpenOffline.value = withContext(Dispatchers.IO) { offlineIdentity() != null }
                }
            }
        }
        viewModelScope.launch {
            container.phoneInput.events.collect { event ->
                when (event) {
                    is PhoneInputEvent.Server -> {
                        when (val current = _state.value) {
                            is AppUiState.Connection -> {
                                if (!current.testing) {
                                    _state.value = current.copy(addressText = event.address, error = null)
                                    connect()
                                }
                            }

                            is AppUiState.Login -> {
                                // 登录页也允许从手机换服务器：先退回连接状态再测试。
                                if (!current.submitting) {
                                    _state.value = AppUiState.Connection(addressText = event.address)
                                    connect()
                                }
                            }

                            is AppUiState.Account, is AppUiState.Offline, AppUiState.Loading -> Unit
                        }
                    }

                    is PhoneInputEvent.Login -> {
                        val current = _state.value
                        if (current is AppUiState.Login && !current.submitting) {
                            if (event.username.isNotBlank()) {
                                _state.value = current.copy(username = event.username, error = null)
                            }
                            login(event.password)
                        }
                    }

                    // 搜索由电视界面自己消费，顶层状态机不处理。
                    is PhoneInputEvent.Search -> Unit
                }
            }
        }
    }

    fun onAddressChange(value: String) {
        val current = _state.value as? AppUiState.Connection ?: return
        _state.value = current.copy(addressText = value, error = null)
    }

    fun onUsernameChange(value: String) {
        val current = _state.value as? AppUiState.Login ?: return
        _state.value = current.copy(username = value, error = null)
    }

    fun connect() {
        val current = _state.value as? AppUiState.Connection ?: return
        val parsed = ServerAddress.parse(current.addressText)
        if (parsed is ServerAddressResult.Invalid) {
            _state.value = current.copy(error = addressErrorMessage(parsed.error))
            return
        }
        val address = (parsed as ServerAddressResult.Valid).address
        // 先记下地址再发起网络请求：电视端首次连接常因 Wi-Fi 还没就绪而失败，
        // 地址如果只在成功后保存，用户下次启动又得重新输入。
        container.preferences.lastAddress = address.origin
        if (address.isCleartext && !container.preferences.cleartextRiskAccepted) {
            _state.value = current.copy(pendingCleartext = address, error = null)
            return
        }
        DiagnosticsLog.i("Session", "测试连接 ${address.origin}")
        testConnection(address)
    }

    fun confirmCleartext() {
        val current = _state.value as? AppUiState.Connection ?: return
        val pending = current.pendingCleartext ?: return
        container.preferences.cleartextRiskAccepted = true
        _state.value = current.copy(pendingCleartext = null)
        testConnection(pending)
    }

    fun dismissCleartext() {
        val current = _state.value as? AppUiState.Connection ?: return
        _state.value = current.copy(pendingCleartext = null)
    }

    fun login(password: String) {
        val current = _state.value as? AppUiState.Login ?: return
        val repo = repository ?: return
        val username = current.username.trim()
        if (username.isEmpty() || password.isEmpty()) {
            _state.value = current.copy(error = "请输入用户名和密码")
            return
        }
        DiagnosticsLog.i("Auth", "登录 ${current.address.origin} user=$username")
        _state.value = current.copy(submitting = true, error = null)
        viewModelScope.launch {
            val result = repo.login(
                username = username,
                password = password,
                deviceId = container.preferences.deviceId(),
                deviceName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android",
                clientVersion = BuildConfig.VERSION_NAME,
            )
            when (result) {
                is ApiResult.Success -> {
                    DiagnosticsLog.i("Auth", "登录成功 user=$username")
                    val scope = AccountScope(repo.serverInfo.serverId, result.value.user.id)
                    container.preferences.lastUsername = username
                    container.preferences.saveAccount(scope.serverId, scope.userId)
                    showAccount(current.address, repo, scope, result.value.user, fallbackDevice = Build.MODEL)
                }
                is ApiResult.Failure -> {
                    DiagnosticsLog.w(
                        "Auth",
                        "登录失败 HTTP ${result.status} ${result.code} user=$username",
                    )
                    _state.value = current.copy(submitting = false, error = failureMessage(result))
                }
                is ApiResult.NetworkError -> {
                    DiagnosticsLog.e("Auth", "登录网络错误 user=$username", result.cause)
                    _state.value = current.copy(
                        submitting = false,
                        error = "无法连接服务器，请检查网络后重试",
                    )
                }
                ApiResult.Stale -> {
                    _state.value = current.copy(submitting = false, error = "请求已失效，请重试")
                }
            }
        }
    }

    fun logout() {
        val current = _state.value as? AppUiState.Account ?: return
        val repo = repository ?: return
        DiagnosticsLog.i("Auth", "退出登录 user=${current.user.username}")
        _state.value = current.copy(busy = true, notice = null)
        viewModelScope.launch {
            val remote = repo.logout(current.scope)
            container.watchProgress.clear(current.scope)
            container.readerAudio.stop()
            storageRequest++
            storageJob?.cancel()
            _readerStorage.value = app.mebox.android.feature.cache.ReaderStorageUiState()
            container.readerAudioCheckpoints.clearAccount(current.scope)
            withContext(Dispatchers.IO) {
                // 磁盘清理放到 IO：缓存目录删除与进度文件清理都不应阻塞界面。
                container.readerCache.clearAccount(current.scope)
                container.readerAudioLocalSource.clearAccount(current.scope)
                container.readerProgress.clearAccount(current.scope)
            }
            container.preferences.clearAccount()
            // 主动退出时不再在登录页带出用户名。
            container.preferences.lastUsername = null
            // 缓存里可能还有上一个账号的媒体列表与详情。
            container.clearHttpCache()
            val unconfirmed = remote is ApiResult.Failure || remote is ApiResult.NetworkError
            DiagnosticsLog.i(
                "Auth",
                if (unconfirmed) "本地已退出登录，远端未确认" else "已退出登录",
            )
            _state.value = AppUiState.Connection(
                addressText = current.address.origin,
                notice = if (unconfirmed) "本机已退出，远端未确认" else "已退出登录",
            )
        }
    }

    fun backToConnection() {
        val current = _state.value as? AppUiState.Login ?: return
        _state.value = AppUiState.Connection(addressText = current.address.origin)
    }

    fun clearMessages() {
        when (val current = _state.value) {
            is AppUiState.Connection -> _state.value = current.copy(error = null, notice = null)
            is AppUiState.Login -> _state.value = current.copy(error = null)
            is AppUiState.Account -> _state.value = current.copy(notice = null)
            is AppUiState.Offline, AppUiState.Loading -> Unit
        }
    }

    private suspend fun restoreSession(retryAttempt: Int = 0) {
        DiagnosticsLog.i("Session", "恢复上次会话")
        val savedAddress = container.preferences.lastAddress
        if (savedAddress.isNullOrBlank()) {
            DiagnosticsLog.i("Session", "没有保存的服务器地址")
            _state.value = AppUiState.Connection(addressText = "")
            return
        }
        val parsed = ServerAddress.parse(savedAddress)
        if (parsed is ServerAddressResult.Invalid) {
            _state.value = AppUiState.Connection(
                addressText = savedAddress,
                notice = "上次保存的服务器地址无效，请重新填写",
            )
            return
        }
        val address = (parsed as ServerAddressResult.Valid).address
        if (address.isCleartext && !container.preferences.cleartextRiskAccepted) {
            _state.value = AppUiState.Connection(
                addressText = address.origin,
                notice = "需要重新确认局域网 HTTP 风险",
            )
            return
        }
        val serverId = container.preferences.accountServerId
        val userId = container.preferences.accountUserId
        if (serverId.isNullOrBlank() || userId.isNullOrBlank()) {
            testConnection(address, showLoginOnSuccess = true)
            return
        }

        val api = container.apiFor(address)
        // 冷启动的关键路径只应该有一次网络往返。`server-info` 的作用是
        // 「确认地址还指向同一台实例 + 版本够新」，在跨境链路上这一步经常
        // 要 5 秒以上（实测 5.6s，而接口本身只要 0.15s）。有上次确认过的
        // 快照时先用快照进入界面，把这步校验放到后台。
        val snapshot = cachedServerInfo(address)?.takeIf { it.serverId == serverId }
        val info: ServerInfo = snapshot ?: when (val result = api.serverInfo()) {
            is ApiResult.Success -> {
                saveServerInfoSnapshot(address, result.value)
                result.value
            }
            is ApiResult.Failure -> {
                DiagnosticsLog.w(
                    "Session",
                    "读取服务器信息失败 ${address.origin} HTTP ${result.status} ${result.code}",
                )
                _state.value = AppUiState.Connection(
                    addressText = address.origin,
                    notice = connectionFailureMessage(result),
                )
                return
            }
            is ApiResult.NetworkError -> {
                DiagnosticsLog.e(
                    "Session",
                    "读取服务器信息网络错误 ${address.origin}",
                    result.cause,
                )
                _state.value = AppUiState.Connection(
                    addressText = address.origin,
                    notice = "暂时无法连接服务器，登录状态已保留",
                )
                // 电视端开机时应用常比 Wi-Fi 先就绪：这里自动重试几次，
                // 网络恢复后不需要用户按任何键就能回到账号界面。
                scheduleRestoreRetry(retryAttempt + 1)
                return
            }
            ApiResult.Stale -> {
                _state.value = AppUiState.Connection(addressText = address.origin)
                return
            }
        }

        if (ServerCompatibility.requiresUpgrade(info, BuildConfig.VERSION_CODE)) {
            DiagnosticsLog.w(
                "Session",
                "服务器版本过低 version=${info.serverVersion}",
            )
            _state.value = AppUiState.Connection(
                addressText = address.origin,
                error = ServerCompatibility.upgradeMessage(
                    info,
                    BuildConfig.VERSION_CODE,
                ),
            )
            return
        }

        val repo = MobileSessionRepository(info, api, container.credentialStore)
        repository = repo
        if (info.serverId != serverId) {
            // 地址指向了另一台实例：旧凭证不属于它，必须重新登录。
            container.credentialStore.clear(AccountScope(serverId, userId))
            container.preferences.clearAccount()
            container.clearHttpCache()
            _state.value = loginState(address, info, error = "服务器实例已变化，请重新登录")
            return
        }
        val scope = AccountScope(serverId, userId)
        when (val session = repo.loadSession(scope)) {
            is ApiResult.Success -> {
                DiagnosticsLog.i(
                    "Session",
                    "会话已恢复 user=${session.value.user.username}",
                )
                _state.value = AppUiState.Account(
                    address = address,
                    serverInfo = info,
                    scope = scope,
                    user = session.value.user,
                    deviceLabel = session.value.session?.deviceName
                        ?.takeIf { it.isNotBlank() } ?: "Android",
                )
                if (snapshot != null) {
                    verifyServerInfoInBackground(address, api, serverId, userId)
                }
            }
            is ApiResult.Failure -> {
                DiagnosticsLog.w(
                    "Session",
                    "会话恢复失败 HTTP ${session.status} ${session.code}",
                )
                if (session.status == 401) {
                    repo.coordinator.onAccountChanged()
                    container.credentialStore.clear(scope)
                    container.watchProgress.clear(scope)
                    container.preferences.clearAccount()
                    container.clearHttpCache()
                    _state.value = loginState(
                        address = address,
                        info = info,
                        error = "登录已失效，请重新登录",
                    )
                } else {
                    _state.value = AppUiState.Connection(
                        addressText = address.origin,
                        notice = failureMessage(session),
                    )
                }
            }
            is ApiResult.NetworkError -> {
                DiagnosticsLog.e(
                    "Session",
                    "会话恢复网络错误 ${address.origin}",
                    session.cause,
                )
                _state.value = AppUiState.Connection(
                    addressText = address.origin,
                    notice = "暂时无法连接，登录状态已保留，请稍后重试",
                )
                scheduleRestoreRetry(retryAttempt + 1)
            }
            ApiResult.Stale -> {
                _state.value = AppUiState.Connection(addressText = address.origin)
            }
        }
    }

    /**
     * 冷启动网络失败后的自动重试。
     *
     * 电视端应用经常比 Wi-Fi 先启动；只在「本机存有账号 + 界面仍停在同一个
     * 已保存地址的连接页」时重跑恢复，避免打断用户手动输入或覆盖登录页。
     */
    private fun scheduleRestoreRetry(attempt: Int) {
        if (attempt > MAX_RESTORE_RETRIES) return
        if (container.preferences.accountUserId.isNullOrBlank()) return
        restoreRetryJob?.cancel()
        restoreRetryJob = viewModelScope.launch {
            delay(RESTORE_RETRY_DELAY_MS)
            val current = _state.value
            val saved = container.preferences.lastAddress
            if (current !is AppUiState.Connection ||
                saved.isNullOrBlank() ||
                current.addressText.trim() != saved.trim()
            ) {
                return@launch
            }
            DiagnosticsLog.i("Session", "网络恢复后自动重试 $attempt/$MAX_RESTORE_RETRIES")
            restoreSession(retryAttempt = attempt)
        }
    }

    /** 上次确认过的服务器身份快照；按地址隔离，换地址后自动失效。 */
    private fun cachedServerInfo(address: ServerAddress): ServerInfo? {
        val raw = container.preferences.serverInfoSnapshot(address.origin) ?: return null
        return runCatching {
            container.json.decodeFromString(ServerInfo.serializer(), raw)
        }.getOrNull()
    }

    private fun saveServerInfoSnapshot(address: ServerAddress, info: ServerInfo) {
        runCatching {
            container.preferences.saveServerInfoSnapshot(
                address.origin,
                container.json.encodeToString(ServerInfo.serializer(), info),
            )
        }
    }

    /**
     * 后台确认服务器身份：正常情况只是刷新快照；地址被指到另一台实例时
     * 立即退回登录页，避免继续用旧凭证访问别的服务器。
     */
    private fun verifyServerInfoInBackground(
        address: ServerAddress,
        api: MeBoxApiClient,
        serverId: String,
        userId: String,
    ) {
        viewModelScope.launch {
            when (val result = api.serverInfo()) {
                is ApiResult.Success -> {
                    saveServerInfoSnapshot(address, result.value)
                    val current = _state.value as? AppUiState.Account ?: return@launch
                    if (result.value.serverId != serverId) {
                        DiagnosticsLog.w(
                            "Session",
                            "服务器实例已变化 ${address.origin}",
                        )
                        container.credentialStore.clear(AccountScope(serverId, userId))
                        container.preferences.clearAccount()
                        container.clearHttpCache()
                        _state.value = loginState(
                            address = address,
                            info = result.value,
                            error = "服务器实例已变化，请重新登录",
                        )
                        return@launch
                    }
                    if (ServerCompatibility.requiresUpgrade(result.value, BuildConfig.VERSION_CODE)) {
                        _state.value = AppUiState.Connection(
                            addressText = address.origin,
                            error = ServerCompatibility.upgradeMessage(
                                result.value,
                                BuildConfig.VERSION_CODE,
                            ),
                        )
                        return@launch
                    }
                    if (current.address == address) {
                        _state.value = current.copy(serverInfo = result.value)
                    }
                }
                // 网络错误不影响已经恢复的界面，下次启动继续用快照。
                else -> Unit
            }
        }
    }

    private fun testConnection(address: ServerAddress, showLoginOnSuccess: Boolean = true) {
        val previous = _state.value as? AppUiState.Connection
        if (previous != null) {
            _state.value = previous.copy(
                addressText = address.origin,
                testing = true,
                error = null,
                notice = null,
            )
        } else {
            _state.value = AppUiState.Connection(addressText = address.origin, testing = true)
        }
        connectionJob?.cancel()
        connectionJob = viewModelScope.launch {
            val api = container.apiFor(address)
            when (val result = api.serverInfo()) {
                is ApiResult.Success -> {
                    val info = result.value
                    DiagnosticsLog.i(
                        "Session",
                        "服务器可用 ${address.origin} name=${info.name} version=${info.serverVersion}",
                    )
                    if (ServerCompatibility.requiresUpgrade(info, BuildConfig.VERSION_CODE)) {
                        DiagnosticsLog.w("Session", "服务器版本需要升级 ${info.serverVersion}")
                        _state.value = AppUiState.Connection(
                            addressText = address.origin,
                            error = ServerCompatibility.upgradeMessage(info, BuildConfig.VERSION_CODE),
                        )
                        return@launch
                    }
                    container.preferences.lastAddress = address.origin
                    saveServerInfoSnapshot(address, info)
                    val repo = MobileSessionRepository(info, api, container.credentialStore)
                    repository = repo
                    if (showLoginOnSuccess) {
                        // 地址可达时先尝试恢复本机已有会话。
                        //
                        // 电视端冷启动经常遇到「网络还没就绪 → 恢复失败 → 回到连接页」，
                        // 如果这里无条件跳到登录页，用户即使本机凭证仍然有效也要
                        // 重新输入账号密码；这正是「电视每次都要重新登录」的来源。
                        _state.value = resumeSavedSession(address, info, repo)
                            ?: loginState(address, info)
                    }
                }
                is ApiResult.Failure -> {
                    DiagnosticsLog.w(
                        "Session",
                        "服务器不可用 ${address.origin} HTTP ${result.status} ${result.code}",
                    )
                    _state.value = AppUiState.Connection(
                        addressText = address.origin,
                        error = connectionFailureMessage(result),
                    )
                }
                is ApiResult.NetworkError -> {
                    DiagnosticsLog.e(
                        "Session",
                        "无法连接 ${address.origin}",
                        result.cause,
                    )
                    _state.value = AppUiState.Connection(
                        addressText = address.origin,
                        error = "无法连接服务器，请检查地址、证书和网络",
                    )
                }
                ApiResult.Stale -> {
                    _state.value = AppUiState.Connection(addressText = address.origin)
                }
            }
        }
    }

    /**
     * 登录页的状态构造函数：自动带出上次登录的用户名（不保存密码）。
     * 电视端恢复会话失败时，用户至少不用再输一遍用户名。
     */
    private fun loginState(
        address: ServerAddress,
        info: ServerInfo,
        error: String? = null,
    ): AppUiState.Login = AppUiState.Login(
        address = address,
        serverInfo = info,
        username = container.preferences.lastUsername.orEmpty(),
        error = error,
    )

    /**
     * 连接成功且本机存有该服务器的账号时，直接恢复会话。
     *
     * 返回 `null` 表示没有可用会话、需要用户手动登录。网络错误不在这里
     * 清除凭证；只有服务端明确返回 401 才清理并要求重新登录。
     */
    private suspend fun resumeSavedSession(
        address: ServerAddress,
        info: ServerInfo,
        repo: MobileSessionRepository,
    ): AppUiState? {
        val serverId = container.preferences.accountServerId?.takeIf { it.isNotBlank() }
            ?: return null
        val userId = container.preferences.accountUserId?.takeIf { it.isNotBlank() }
            ?: return null
        // 地址指向了另一台实例：旧凭证不属于它。这里不清除，用户退回原地址
        // 时仍可以恢复。
        if (info.serverId != serverId) return null
        val scope = AccountScope(serverId, userId)
        return when (val session = repo.loadSession(scope)) {
            is ApiResult.Success -> {
                DiagnosticsLog.i(
                    "Session",
                    "连接后恢复会话 user=${session.value.user.username}",
                )
                AppUiState.Account(
                    address = address,
                    serverInfo = info,
                    scope = scope,
                    user = session.value.user,
                    deviceLabel = session.value.session?.deviceName
                        ?.takeIf { it.isNotBlank() } ?: "Android",
                )
            }
            is ApiResult.Failure -> {
                if (session.status == 401) {
                    DiagnosticsLog.w("Session", "本机会话已失效，需要重新登录")
                    repo.coordinator.onAccountChanged()
                    container.credentialStore.clear(scope)
                    container.watchProgress.clear(scope)
                    container.preferences.clearAccount()
                    container.clearHttpCache()
                    loginState(address, info, error = "登录已失效，请重新登录")
                } else {
                    null
                }
            }
            is ApiResult.NetworkError -> null
            ApiResult.Stale -> null
        }
    }

    private suspend fun showAccount(
        address: ServerAddress,
        repo: MobileSessionRepository,
        scope: AccountScope,
        user: MobileUser,
        fallbackDevice: String?,
    ) {
        when (val session = repo.loadSession(scope)) {
            is ApiResult.Success -> {
                _state.value = AppUiState.Account(
                    address = address,
                    serverInfo = repo.serverInfo,
                    scope = scope,
                    user = session.value.user,
                    deviceLabel = session.value.session?.deviceName
                        ?.takeIf { it.isNotBlank() } ?: fallbackDevice ?: "Android",
                )
            }
            else -> {
                // 登录本身已成功：会话详情拉取失败不把用户退回登录页。
                _state.value = AppUiState.Account(
                    address = address,
                    serverInfo = repo.serverInfo,
                    scope = scope,
                    user = user,
                    deviceLabel = fallbackDevice ?: "Android",
                    notice = "会话详情暂不可用",
                )
            }
        }
    }

    private fun connectionFailureMessage(failure: ApiResult.Failure): String =
        ErrorMessages.connection(failure)

    private fun failureMessage(failure: ApiResult.Failure): String =
        ErrorMessages.action(failure)

    private fun addressErrorMessage(error: ServerAddressError): String = when (error) {
        ServerAddressError.EMPTY -> "请输入服务器地址"
        ServerAddressError.INVALID_ADDRESS -> "地址格式不正确"
        ServerAddressError.UNSUPPORTED_SCHEME -> "只支持 http 或 https 地址"
        ServerAddressError.INVALID_HOST -> "服务器主机名或 IP 不正确"
        ServerAddressError.INVALID_PORT -> "端口必须在 1—65535 之间"
        ServerAddressError.EMBEDDED_CREDENTIALS -> "请不要把用户名或密码写进地址"
        ServerAddressError.QUERY_OR_FRAGMENT -> "地址不能包含查询参数或锚点"
        ServerAddressError.SUBPATH_UNSUPPORTED -> "首版只支持根路径部署，不能包含子路径"
    }

    fun mediaFactory(scope: AccountScope, address: ServerAddress): ViewModelProvider.Factory? {
        val repo = repository ?: return null
        return app.mebox.android.feature.media.MediaViewModel.Factory(
            repository = repo.mediaRepository(scope),
            origin = address.origin,
            scope = scope,
            credentialStore = container.credentialStore,
            progressStore = container.watchProgress,
            codecSupport = container.deviceCodecSupport,
            httpClient = container.httpClient,
        )
    }

    private fun offlineIdentity(): Pair<ServerAddress, AccountScope>? {
        val raw = container.preferences.lastAddress ?: return null
        val address = (ServerAddress.parse(raw) as? ServerAddressResult.Valid)?.address ?: return null
        val serverId = container.preferences.accountServerId ?: return null
        val userId = container.preferences.accountUserId ?: return null
        val info = cachedServerInfo(address) ?: return null
        if (info.serverId != serverId) return null
        val scope = AccountScope(serverId, userId)
        if (container.credentialStore.read(scope) == null) return null
        return address to scope
    }

    fun openOfflineReader() {
        val state = _state.value
        if (state is AppUiState.Account || state is AppUiState.Login || state is AppUiState.Offline) return
        viewModelScope.launch {
            val prepared = withContext(Dispatchers.IO) {
                val (address, scope) = offlineIdentity() ?: return@withContext null
                val info = cachedServerInfo(address) ?: return@withContext null
                val repo = MobileSessionRepository(info, container.apiFor(address), container.credentialStore)
                val factory = app.mebox.android.feature.reader.ReaderViewModel.Factory(
                    repository = repo.readerRepository(scope, offlineOnly = true),
                    scope = scope, preferences = container.readerPreferences,
                    cache = container.readerCache, audio = container.readerAudio,
                    checkpoints = container.readerAudioCheckpoints, origin = address.origin,
                    progressStore = container.readerProgress, offlineOnly = true,
                )
                AppUiState.Offline(address, scope) to factory
            }
            if (prepared == null) {
                _canOpenOffline.value = false
                return@launch
            }
            restoreRetryJob?.cancel()
            sessionJob?.cancel()
            connectionJob?.cancel()
            container.readerAudio.stop()
            offlineEntry = prepared
            _state.value = prepared.first
        }
    }

    fun leaveOfflineReader() {
        val current = _state.value as? AppUiState.Offline ?: return
        offlineEntry = null
        _state.value = AppUiState.Connection(current.address.origin, notice = "离线进度已保留，可测试连接恢复在线使用")
    }

    /**
     * 阅读 ViewModel 的键必须跟随「当前会话 + 本地进度代次」：
     * Activity 级 ViewModelStore 会跨退出登录保留实例，键不变就会复用已被撤销的会话。
     * 两项都取自内存，组合期间无磁盘读取。
     */
    fun readerSessionKey(scope: AccountScope): String =
        "${System.identityHashCode(repository?.coordinator)}:${container.readerProgress.generation(scope)}"

    fun offlineReaderFactory(current: AppUiState.Offline): ViewModelProvider.Factory? =
        offlineEntry?.takeIf { it.first == current }?.second

    fun readerFactory(scope: AccountScope, address: ServerAddress): ViewModelProvider.Factory? {
        val repo = repository ?: return null
        return app.mebox.android.feature.reader.ReaderViewModel.Factory(
            repository = repo.readerRepository(scope),
            scope = scope,
            preferences = container.readerPreferences,
            cache = container.readerCache,
            audio = container.readerAudio,
            checkpoints = container.readerAudioCheckpoints,
            origin = address.origin,
            progressStore = container.readerProgress,
        )
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(MainViewModel::class.java)) {
                "unsupported view model: ${modelClass.name}"
            }
            return MainViewModel(container) as T
        }
    }

    private companion object {
        /** 冷启动网络失败时最多自动重试几次（每次间隔见 [RESTORE_RETRY_DELAY_MS]）。 */
        const val MAX_RESTORE_RETRIES = 3
        const val RESTORE_RETRY_DELAY_MS = 4_000L
    }
}
