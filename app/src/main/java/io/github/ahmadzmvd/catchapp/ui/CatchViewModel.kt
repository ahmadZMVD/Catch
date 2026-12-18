package io.github.ahmadzmvd.catchapp.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.ahmadzmvd.catchapp.CatchApplication
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import io.github.ahmadzmvd.catchapp.data.preferences.AppThemeMode
import io.github.ahmadzmvd.catchapp.data.preferences.UserPreferencesRepository
import io.github.ahmadzmvd.catchapp.data.preferences.UserPreferencesState
import io.github.ahmadzmvd.catchapp.data.repository.BackupExportFormat
import io.github.ahmadzmvd.catchapp.data.repository.SongRepository
import io.github.ahmadzmvd.catchapp.domain.interception.DiagnosticLogEntry
import io.github.ahmadzmvd.catchapp.domain.interception.InterceptionSessionState
import io.github.ahmadzmvd.catchapp.domain.interception.InterceptionStateMachine
import io.github.ahmadzmvd.catchapp.domain.interception.ParsedNodeSnapshot
import io.github.ahmadzmvd.catchapp.domain.interception.TreeSnapshotRecord
import io.github.ahmadzmvd.catchapp.music.AcquisitionStage
import io.github.ahmadzmvd.catchapp.security.EncryptedSecretStore
import io.github.ahmadzmvd.catchapp.service.CircleToSearchInternalAudioEngine
import io.github.ahmadzmvd.catchapp.telegram.PairingOutcome
import io.github.ahmadzmvd.catchapp.music.LocalDownloadWorkScheduler
import androidx.work.WorkManager
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import io.github.ahmadzmvd.catchapp.telegram.TelegramPairingManager
import io.github.ahmadzmvd.catchapp.telegram.TelegramWorkScheduler
import io.github.ahmadzmvd.catchapp.util.SystemHealthStatus
import io.github.ahmadzmvd.catchapp.util.SystemPermissionHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CatchSongUiState(
    val songs: List<CapturedSongEntity> = emptyList(),
    val totalCount: Int = 0,
    val searchQuery: String = "",
    val isSearchVisible: Boolean = false,
    val favoritesOnly: Boolean = false,
    val preferences: UserPreferencesState = UserPreferencesState(),
    val healthStatus: SystemHealthStatus = SystemHealthStatus(),
    val isSetupCardExpanded: Boolean = false,
    val interceptionSession: InterceptionSessionState = InterceptionSessionState(),
    val diagnosticLogs: List<DiagnosticLogEntry> = emptyList(),
    val treeSnapshots: List<TreeSnapshotRecord> = emptyList(),
    val lastDeletedSong: CapturedSongEntity? = null,
    val exportedPayloadPreview: String? = null,
    val exportedFormatLabel: String? = null,
    val statusBannerMessage: String? = null,
    val telegramPaired: Boolean = false,
    val telegramRelayUrl: String = "",
    val telegramBotUsername: String = "",
    val telegramUseOwnBot: Boolean = false,
    val telegramCustomChatId: String = "",
    val hasCustomBotToken: Boolean = false,
    val pairingUiState: PairingOutcome? = null,
    val acquisitions: Map<Long, SongAcquisitionProgress> = emptyMap(),
    val savedIds: Set<Long> = emptySet(),
    val activeAcquisitionStages: Map<Long, AcquisitionStage> = emptyMap()
) {
    val isTelegramDeliveryConfigured: Boolean
        get() = telegramPaired ||
            (telegramUseOwnBot && telegramCustomChatId.isNotBlank() && hasCustomBotToken)
}

@OptIn(ExperimentalCoroutinesApi::class)
class CatchViewModel(
    private val appContext: Context,
    private val songRepository: SongRepository,
    private val preferencesRepository: UserPreferencesRepository,
    private val stateMachine: InterceptionStateMachine = InterceptionStateMachine.sharedInstance,
    private val ctsEngine: CircleToSearchInternalAudioEngine = CircleToSearchInternalAudioEngine.sharedInstance,
    private val secretStore: EncryptedSecretStore? = (appContext.applicationContext as? CatchApplication)?.encryptedSecretStore,
    private val pairingManager: TelegramPairingManager? = (appContext.applicationContext as? CatchApplication)?.telegramPairingManager,
    private val workScheduler: TelegramWorkScheduler? = (appContext.applicationContext as? CatchApplication)?.telegramWorkScheduler,
    private val allowInsecureLocalhostForTest: Boolean = false,
    private val evaluateHealth: suspend (Context, UserPreferencesState) -> SystemHealthStatus = { context, prefs ->
        SystemPermissionHelper.evaluateSystemHealth(
            context, prefs.isTileAddedToQuickSettings,
            prefs.hasVisitedAccessibilitySettings, prefs.hasVisitedAppInfo
        )
    }
) : ViewModel() {

    private val searchQueryFlow = MutableStateFlow("")
    private val isSearchVisibleFlow = MutableStateFlow(false)
    private val favoritesOnlyFlow = MutableStateFlow(false)
    private val setupCardManualExpandFlow = MutableStateFlow<Boolean?>(null)
    private val healthRefreshTrigger = MutableStateFlow(0L)
    private val lastDeletedSongFlow = MutableStateFlow<CapturedSongEntity?>(null)
    private val exportedPreviewFlow = MutableStateFlow<Pair<String, String>?>(null)
    private val bannerMessageFlow = MutableStateFlow<String?>(null)
    private val pairingUiStateFlow = MutableStateFlow<PairingOutcome?>(null)
    private val acquisitions = MutableStateFlow<Map<Long, SongAcquisitionProgress>>(emptyMap())
    private val localScheduler = LocalDownloadWorkScheduler(appContext)
    private val telegram = workScheduler ?: TelegramWorkScheduler(appContext)
    private val saveEpoch = MutableStateFlow(0L)
    private var activePairingJob: Job? = null
    private val deliveryObserverJobs = mutableMapOf<AcquisitionKey, Job>()
    private val workIds = mutableMapOf<AcquisitionKey, UUID>()
    private val pendingCancellation = mutableSetOf<AcquisitionKey>()

    private val filteredSongsFlow = combine(
        searchQueryFlow,
        favoritesOnlyFlow
    ) { query, favOnly ->
        query to favOnly
    }.flatMapLatest { (query, favOnly) ->
        songRepository.observeSongs(query).combine(MutableStateFlow(favOnly)) { list, onlyFav ->
            if (onlyFav) list.filter { it.isFavorite } else list
        }
    }

    // Each evaluation finishes before the next. Conflate bursts, discard stale IPC results.
    private val healthStatusFlow = combine(
        preferencesRepository.preferencesFlow,
        healthRefreshTrigger
    ) { prefs, requestId ->
        val result = evaluateHealth(appContext, prefs)
        result.takeIf { requestId == healthRefreshTrigger.value }
    }.filterNotNull().flowOn(Dispatchers.IO)

    private val savedIds = combine(filteredSongsFlow, healthRefreshTrigger, saveEpoch) { songs, _, _ ->
        songs
    }.mapLatest { songs ->
        (appContext.applicationContext as? CatchApplication)?.localAudio?.savedIds(songs).orEmpty()
    }

    val uiState: StateFlow<CatchSongUiState> = combine(
        filteredSongsFlow,
        songRepository.totalCountFlow,
        preferencesRepository.preferencesFlow,
        healthStatusFlow,
        stateMachine.sessionState
    ) { songs, totalCount, prefs, health, session ->
        Quintuple(songs, totalCount, prefs, health, session)
    }.combine(
        combine(
            searchQueryFlow,
            isSearchVisibleFlow,
            favoritesOnlyFlow,
            setupCardManualExpandFlow,
            stateMachine.diagnosticLogs
        ) { q, sVis, fav, manualExpand, logs ->
            Quintuple(q, sVis, fav, manualExpand, logs)
        }
    ) { part1, part2 ->
        part1 to part2
    }.combine(
        combine(
            stateMachine.treeSnapshots,
            lastDeletedSongFlow,
            exportedPreviewFlow,
            bannerMessageFlow,
            combine(
                pairingUiStateFlow,
                acquisitions.combine(savedIds) { states, saved -> states to saved },
                secretStore?.hasCustomBotTokenFlow ?: flowOf(false)
            ) { p, stages, hasCustomToken ->
                Triple(p, stages, hasCustomToken)
            }
        ) { snapshots, deleted, exported, msg, telegramMeta ->
            Quintuple(snapshots, deleted, exported, msg, telegramMeta)
        }
    ) { (part1, part2), part3 ->
        val (songs, totalCount, prefs, health, session) = part1
        val (query, searchVisible, favOnly, manualExpand, logs) = part2
        val (snapshots, deleted, exported, msg, telegramMeta) = part3
        val (pairingOutcome, stages, hasCustomToken) = telegramMeta

        val shouldExpandSetup = manualExpand ?: !health.isCoreReady

        CatchSongUiState(
            songs = songs,
            totalCount = totalCount,
            searchQuery = query,
            isSearchVisible = searchVisible,
            favoritesOnly = favOnly,
            preferences = prefs,
            healthStatus = health,
            isSetupCardExpanded = shouldExpandSetup,
            interceptionSession = session,
            diagnosticLogs = logs,
            treeSnapshots = if (prefs.treeDebuggerEnabled) snapshots else emptyList(),
            lastDeletedSong = deleted,
            exportedPayloadPreview = exported?.second,
            exportedFormatLabel = exported?.first,
            statusBannerMessage = msg,
            telegramPaired = prefs.telegramPaired,
            telegramRelayUrl = prefs.telegramRelayBaseUrl,
            telegramBotUsername = prefs.telegramBotUsername,
            telegramUseOwnBot = prefs.telegramUseOwnBot,
            telegramCustomChatId = prefs.telegramCustomChatId,
            hasCustomBotToken = hasCustomToken,
            pairingUiState = pairingOutcome,
            acquisitions = stages.first,
            savedIds = stages.second,
            activeAcquisitionStages = stages.first.mapValues { it.value.telegramStage }.filterValues { it.active }
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = CatchSongUiState(isSetupCardExpanded = true)
    )

    fun refreshSystemHealth() {
        healthRefreshTrigger.update { it + 1L }
    }

    fun toggleSetupCardExpanded() {
        val current = uiState.value.isSetupCardExpanded
        setupCardManualExpandFlow.value = !current
    }

    fun setSetupCardExpanded(expanded: Boolean) {
        setupCardManualExpandFlow.value = expanded
    }

    fun toggleSearchVisibility() {
        val next = !isSearchVisibleFlow.value
        isSearchVisibleFlow.value = next
        if (!next) {
            searchQueryFlow.value = ""
        }
    }

    fun dismissSearch() {
        isSearchVisibleFlow.value = false
        searchQueryFlow.value = ""
    }

    fun clearFilters() {
        searchQueryFlow.value = ""
        isSearchVisibleFlow.value = false
        favoritesOnlyFlow.value = false
    }

    fun updateSearchQuery(query: String) {
        searchQueryFlow.value = query
    }

    fun toggleFavoritesOnly() {
        favoritesOnlyFlow.value = !favoritesOnlyFlow.value
    }

    fun setThemeMode(mode: AppThemeMode) {
        viewModelScope.launch {
            preferencesRepository.setThemeMode(mode)
        }
    }

    fun setMergeDuplicates(merge: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setMergeDuplicateCaptures(merge)
        }
    }

    fun setTreeDebuggerEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setTreeDebuggerEnabled(enabled)
        }
    }

    fun setActiveWindowTimeoutSeconds(seconds: Int) {
        viewModelScope.launch {
            preferencesRepository.setActiveWindowTimeoutSeconds(seconds)
        }
    }

    fun markTileAdded() {
        viewModelScope.launch {
            preferencesRepository.setTileAddedToQuickSettings(true)
        }
    }

    fun markVisitedAccessibilitySettings() {
        viewModelScope.launch {
            preferencesRepository.setHasVisitedAccessibilitySettings(true)
        }
    }

    fun markVisitedAppInfo() {
        viewModelScope.launch {
            preferencesRepository.setHasVisitedAppInfo(true)
        }
    }

    fun markVisitedAppInfoSettings() = markVisitedAppInfo()

    /**
     * Triggers the Unified Circle to Search (Internal Audio) pipeline from the 56.dp bottom circular button.
     */
    fun triggerCatchSongNow() {
        val prefs = uiState.value.preferences
        val a11yService = io.github.ahmadzmvd.catchapp.service.CatchAccessibilityService.instance
        if (a11yService != null) {
            a11yService.startCatchSessionFromApp(timeoutSeconds = prefs.activeWindowTimeoutSeconds)
        } else {
            ctsEngine.requestStartFromInAppButton(
                sourceAppPackage = null,
                timeoutSeconds = prefs.activeWindowTimeoutSeconds
            )
        }
    }

    fun cancelActiveListening() {
        ctsEngine.cancelActivePipeline("Cancelled from Home Screen")
    }

    /**
     * Runs a realistic Circle to Search node-tree interception cycle through the real
     * `InterceptionStateMachine` and `GoogleMusicNodeParser` for diagnostics verification.
     */
    fun runDiagnosticSampleCapture() {
        val sampleSongs = listOf(
            Triple("Blinding Lights", "The Weeknd", "com.instagram.android"),
            Triple("Midnight City", "M83", "org.telegram.messenger"),
            Triple("Starboy (feat. Daft Punk)", "The Weeknd", "com.instagram.android"),
            Triple("\u06AF\u0648\u0647\u0631 \u06A9\u0645\u06CC\u0627\u0628", "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC", "org.telegram.messenger"),
            Triple("Veridis Quo", "Daft Punk", "com.google.android.youtube")
        )
        val pick = sampleSongs[(System.currentTimeMillis() % sampleSongs.size).toInt().coerceAtLeast(0)]
        val simulatedTree = ParsedNodeSnapshot(
            packageName = "com.google.android.googlequicksearchbox",
            className = "android.widget.FrameLayout",
            children = listOf(
                ParsedNodeSnapshot(
                    viewIdResourceName = "com.google.android.googlequicksearchbox:id/sound_search_result_title",
                    className = "android.widget.TextView",
                    text = pick.first
                ),
                ParsedNodeSnapshot(
                    viewIdResourceName = "com.google.android.googlequicksearchbox:id/sound_search_result_artist",
                    className = "android.widget.TextView",
                    text = "Song by ${pick.second}"
                )
            )
        )

        stateMachine.armInterception(
            triggerMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
            sourceAppPackage = pick.third,
            timeoutMs = 18_000L
        )
        stateMachine.onAccessibilityTreeSnapshot(
            rootSnapshot = simulatedTree,
            recordTreeSnapshot = uiState.value.preferences.treeDebuggerEnabled
        )
    }

    fun toggleFavorite(song: CapturedSongEntity) {
        viewModelScope.launch {
            songRepository.toggleFavorite(song)
        }
    }

    fun markSongDownloaded(song: CapturedSongEntity, downloaded: Boolean = true) {
        viewModelScope.launch {
            songRepository.markSongDownloaded(song.id, downloaded)
        }
    }

    fun toggleSongDownloaded(song: CapturedSongEntity) {
        viewModelScope.launch {
            songRepository.toggleSongDownloaded(song)
        }
    }

    fun deleteSong(song: CapturedSongEntity) {
        viewModelScope.launch {
            lastDeletedSongFlow.value = song
            songRepository.deleteSong(song)
        }
    }

    fun undoDeleteSong() {
        val deleted = lastDeletedSongFlow.value ?: return
        lastDeletedSongFlow.value = null
        viewModelScope.launch {
            songRepository.insertSongDirect(deleted)
        }
    }

    fun dismissUndoBanner() {
        lastDeletedSongFlow.value = null
    }

    fun clearAllHistory() {
        lastDeletedSongFlow.value = null
        viewModelScope.launch {
            lastDeletedSongFlow.value = null
            songRepository.clearAllHistory()
            bannerMessageFlow.value = "Library history cleared"
        }
    }

    fun exportHistory(format: BackupExportFormat) {
        viewModelScope.launch {
            val payload = songRepository.exportHistory(format)
            exportedPreviewFlow.value = format.label to payload
        }
    }

    fun clearExportPreview() {
        exportedPreviewFlow.value = null
    }

    fun importBackupJson(jsonText: String, onComplete: (Int) -> Unit) {
        viewModelScope.launch {
            try {
                val count = songRepository.importFromJson(jsonText)
                bannerMessageFlow.value = "Imported $count songs into library"
                onComplete(count)
            } catch (_: Exception) {
                bannerMessageFlow.value = "Invalid JSON backup format"
                onComplete(0)
            }
        }
    }

    fun clearStatusBannerMessage() {
        bannerMessageFlow.value = null
    }

    fun clearDiagnosticLogs() {
        stateMachine.clearDiagnosticLogs()
    }

    init {
        // Only restore live jobs. A terminal entry in WorkManager history is not a new request.
        viewModelScope.launch {
            val live = withContext(Dispatchers.IO) {
                val manager = WorkManager.getInstance(appContext)
                (manager.getWorkInfosByTag(TelegramWorkScheduler.TAG_TELEGRAM_DELIVERY).get() +
                    manager.getWorkInfosByTag(LocalDownloadWorkScheduler.TAG).get()).filterNot { it.state.isFinished }
            }
            for (info in live) {
                val local = LocalDownloadWorkScheduler.TAG in info.tags
                val prefix = if (local) "local_download_song_" else "deliver_song_"
                val id = info.tags.firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix)?.toLongOrNull() ?: continue
                val destination = if (local) AcquisitionDestination.LOCAL_DEVICE else AcquisitionDestination.TELEGRAM
                observe(AcquisitionKey(id, destination), info.id)
            }
        }
    }

    fun requestTelegramDelivery(song: CapturedSongEntity) =
        observe(AcquisitionKey(song.id, AcquisitionDestination.TELEGRAM))

    fun requestLocalDownload(song: CapturedSongEntity) =
        observe(AcquisitionKey(song.id, AcquisitionDestination.LOCAL_DEVICE))

    fun cancelAcquisition(key: AcquisitionKey) {
        // The row is busy before enqueueUniqueWork resolves KEEP to an actual ID.
        val id = workIds[key]
        if (id != null) WorkManager.getInstance(appContext).cancelWorkById(id)
        else if (key in deliveryObserverJobs) pendingCancellation.add(key)
    }

    private suspend fun resetCancelledTelegram(id: Long) {
        songRepository.updateTelegramDeliveryState(id, CapturedSongEntity.TELEGRAM_STATE_IDLE, null, null)
        bannerMessageFlow.value = "Telegram delivery cancelled"
    }

    private fun observe(key: AcquisitionKey, restored: UUID? = null) {
        if (key in deliveryObserverJobs) return
        val id = key.songId
        val local = key.destination == AcquisitionDestination.LOCAL_DEVICE
        fun publish(stage: AcquisitionStage, attempt: Int = 0) {
            acquisitions.update { entries ->
                val old = entries[id] ?: SongAcquisitionProgress()
                val next = if (local) old.copy(localStage = stage, localAttempt = attempt)
                    else old.copy(telegramStage = stage, telegramAttempt = attempt)
                if (next == SongAcquisitionProgress()) entries - id else entries + (id to next)
            }
        }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val observer = coroutineContext[Job]
            try {
                publish(AcquisitionStage.CheckingCache)
                if (!local && restored == null) {
                    songRepository.updateTelegramDeliveryState(id, CapturedSongEntity.TELEGRAM_STATE_QUEUED, null, null)
                }
                if (pendingCancellation.remove(key)) {
                    if (!local) resetCancelledTelegram(id)
                    publish(AcquisitionStage.Idle)
                    return@launch
                }
                var owner = restored ?: if (local) localScheduler.enqueue(id) else telegram.enqueueTracked(id)
                owner?.let { workId ->
                    workIds[key] = workId
                    if (pendingCancellation.remove(key)) WorkManager.getInstance(appContext).cancelWorkById(workId)
                }
                val flow = if (local) localScheduler.observe(id) else telegram.observeDeliveryWork(id)
                flow.first { infos ->
                    val info = selectWork(infos, owner) ?: return@first false
                    if (deliveryObserverJobs[key] !== observer) return@first true
                    owner = info.id
                    workIds[key] = info.id
                    if (pendingCancellation.remove(key)) WorkManager.getInstance(appContext).cancelWorkById(info.id)
                    if (info.state == androidx.work.WorkInfo.State.CANCELLED && !local) resetCancelledTelegram(id)
                    publish(info.deliveryStage(), info.runAttemptCount + 1)
                    info.state.isFinished
                }
                if (local) saveEpoch.update { it + 1 }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (deliveryObserverJobs[key] === observer) publish(AcquisitionStage.Failed("Work unavailable", true))
            } finally {
                if (deliveryObserverJobs[key] === observer) {
                    workIds.remove(key)
                    pendingCancellation.remove(key)
                    deliveryObserverJobs.remove(key)
                }
            }
        }
        deliveryObserverJobs[key] = job
        job.start()
    }

    private suspend fun persistTelegramRelayConfig(
        relayUrl: String,
        botUsername: String,
        useOwnBot: Boolean,
        customBotToken: String?,
        customChatId: String
    ): Pair<String, String> {
        val normalizedUrl = UserPreferencesRepository.normalizeRelayBaseUrl(
            rawUrl = relayUrl,
            allowInsecureLocalhostForTest = allowInsecureLocalhostForTest
        )
        val normalizedBot = UserPreferencesRepository.normalizeBotUsername(botUsername)
        preferencesRepository.setTelegramRelayBaseUrl(
            rawUrl = normalizedUrl,
            allowInsecureLocalhostForTest = allowInsecureLocalhostForTest
        )
        preferencesRepository.setTelegramBotUsername(normalizedBot)
        preferencesRepository.setTelegramUseOwnBot(useOwnBot)
        preferencesRepository.setTelegramCustomChatId(customChatId)
        if (!customBotToken.isNullOrBlank()) {
            secretStore?.saveCustomBotToken(customBotToken)
        }
        return normalizedUrl to normalizedBot
    }

    fun saveTelegramRelayConfig(
        relayUrl: String,
        botUsername: String,
        useOwnBot: Boolean = false,
        customBotToken: String? = null,
        customChatId: String = ""
    ) {
        viewModelScope.launch {
            try {
                persistTelegramRelayConfig(
                    relayUrl = relayUrl,
                    botUsername = botUsername,
                    useOwnBot = useOwnBot,
                    customBotToken = customBotToken,
                    customChatId = customChatId
                )
                bannerMessageFlow.value = "Telegram configuration saved"
            } catch (e: IllegalArgumentException) {
                bannerMessageFlow.value = e.message ?: "Invalid Telegram relay settings"
            }
        }
    }

    fun saveAndStartTelegramPairing(
        relayUrl: String,
        botUsername: String,
        useOwnBot: Boolean = false,
        customBotToken: String? = null,
        customChatId: String = "",
        onDeepLinkReady: (String) -> Unit
    ) {
        val manager = pairingManager ?: run {
            pairingUiStateFlow.value = PairingOutcome.Failed(
                errorCode = "UNAVAILABLE",
                message = "Telegram pairing manager is unavailable"
            )
            return
        }

        activePairingJob?.cancel()
        activePairingJob = viewModelScope.launch {
            val (normalizedUrl, normalizedBot) = try {
                persistTelegramRelayConfig(
                    relayUrl = relayUrl,
                    botUsername = botUsername,
                    useOwnBot = useOwnBot,
                    customBotToken = customBotToken,
                    customChatId = customChatId
                )
            } catch (e: IllegalArgumentException) {
                val msg = e.message ?: "Invalid Telegram relay settings"
                pairingUiStateFlow.value = PairingOutcome.Failed(
                    errorCode = "INVALID_CONFIG",
                    message = msg
                )
                bannerMessageFlow.value = msg
                return@launch
            }

            if (normalizedUrl.isBlank() || normalizedBot.isBlank()) {
                val msg = "Enter relay HTTPS URL and bot username first"
                pairingUiStateFlow.value = PairingOutcome.Failed(
                    errorCode = "CONFIG_REQUIRED",
                    message = msg
                )
                bannerMessageFlow.value = msg
                return@launch
            }

            pairingUiStateFlow.value = PairingOutcome.Pending
            try {
                val session = manager.startPairing(normalizedUrl, normalizedBot)
                onDeepLinkReady(session.deepLinkUrl)
                val outcome = manager.pollForToken(normalizedUrl, session)
                pairingUiStateFlow.value = outcome
                if (outcome is PairingOutcome.Paired) {
                    bannerMessageFlow.value = "Telegram bot connected"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pairingUiStateFlow.value = PairingOutcome.Failed(
                    errorCode = "PAIRING_ERROR",
                    message = e.message ?: "Failed to pair with Telegram bot"
                )
            }
        }
    }

    fun startTelegramPairing(onDeepLinkReady: (String) -> Unit) {
        val current = uiState.value
        saveAndStartTelegramPairing(
            relayUrl = current.telegramRelayUrl,
            botUsername = current.telegramBotUsername,
            useOwnBot = current.telegramUseOwnBot,
            customBotToken = null,
            customChatId = current.telegramCustomChatId,
            onDeepLinkReady = onDeepLinkReady
        )
    }

    fun disconnectTelegram() {
        activePairingJob?.cancel()
        activePairingJob = null
        viewModelScope.launch {
            secretStore?.clearDeviceToken()
            secretStore?.clearCustomBotToken()
            preferencesRepository.setTelegramPaired(false)
            preferencesRepository.setTelegramUseOwnBot(false)
            pairingUiStateFlow.value = null
            bannerMessageFlow.value = "Disconnected from Telegram bot"
        }
    }

    override fun onCleared() {
        activePairingJob?.cancel()
        deliveryObserverJobs.values.toList().forEach { it.cancel() }
        deliveryObserverJobs.clear()
        super.onCleared()
    }

    private data class Quintuple<A, B, C, D, E>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E
    )

    private data class Quadruple<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D
    )

    companion object {
        fun provideFactory(application: CatchApplication): ViewModelProvider.Factory {
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return CatchViewModel(
                        appContext = application.applicationContext,
                        songRepository = application.songRepository,
                        preferencesRepository = application.preferencesRepository
                    ) as T
                }
            }
        }
    }
}
