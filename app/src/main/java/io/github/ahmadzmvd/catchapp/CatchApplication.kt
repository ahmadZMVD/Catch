package io.github.ahmadzmvd.catchapp

import android.app.Application
import io.github.ahmadzmvd.catchapp.music.*
import androidx.work.Configuration
import androidx.work.DelegatingWorkerFactory
import io.github.ahmadzmvd.catchapp.work.CatchWorkerFactory
import io.github.ahmadzmvd.catchapp.data.local.AppDatabase
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import io.github.ahmadzmvd.catchapp.data.preferences.UserPreferencesRepository
import io.github.ahmadzmvd.catchapp.data.preferences.catchSongDataStore
import io.github.ahmadzmvd.catchapp.data.repository.SongRepository
import io.github.ahmadzmvd.catchapp.domain.interception.ExtractedSongCandidate
import io.github.ahmadzmvd.catchapp.domain.interception.InterceptionStateMachine
import io.github.ahmadzmvd.catchapp.notification.SongNotificationDispatcher
import io.github.ahmadzmvd.catchapp.security.EncryptedSecretStore
import io.github.ahmadzmvd.catchapp.service.GoogleMusicAccessibilityService
import io.github.ahmadzmvd.catchapp.telegram.TelegramPairingManager
import io.github.ahmadzmvd.catchapp.telegram.TelegramRelayClient
import io.github.ahmadzmvd.catchapp.telegram.TelegramWorkScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * Application singleton coordinating the Room Database, DataStore Preferences,
 * InterceptionStateMachine, Confirmation Notifications, and Accessibility Service callbacks.
 */
class CatchApplication : Application(), Configuration.Provider {

    override val workManagerConfiguration: Configuration by lazy {
        Configuration.Builder()
            .setWorkerFactory(DelegatingWorkerFactory().apply { addFactory(CatchWorkerFactory()) })
            .build()
    }

    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val database: AppDatabase by lazy {
        AppDatabase.getInstance(this)
    }

    val songRepository: SongRepository by lazy {
        SongRepository(database.capturedSongDao())
    }

    val preferencesRepository: UserPreferencesRepository by lazy {
        UserPreferencesRepository(applicationContext.catchSongDataStore)
    }

    val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder().build()
    }

    val encryptedSecretStore: EncryptedSecretStore by lazy {
        EncryptedSecretStore(applicationContext.catchSongDataStore)
    }

    val telegramRelayClient: TelegramRelayClient by lazy {
        TelegramRelayClient(okHttpClient)
    }

    val telegramPairingManager: TelegramPairingManager by lazy {
        TelegramPairingManager(
            okHttpClient = okHttpClient,
            secretStore = encryptedSecretStore,
            preferencesRepository = preferencesRepository
        )
    }

    val localAudio by lazy { LocalMediaStoreSink(applicationContext) }
    private val innerTube by lazy { InnerTubeClient(okHttpClient) }

    fun acquisitionEngine(sink: AudioDeliverySink) = AudioAcquisitionEngine(
        MetadataResolver(okHttpClient, innerTube), AudioStreamExtractor(okHttpClient, innerTube),
        AudioRemuxer(), ThumbnailProcessor(okHttpClient), sink, cacheDir
    )

    val telegramWorkScheduler: TelegramWorkScheduler by lazy {
        TelegramWorkScheduler(applicationContext)
    }

    @Volatile
    var mergeDuplicateCapturesCached: Boolean = false
        private set

    @Volatile
    var isTreeDebuggerEnabledCached: Boolean = false
        private set

    override fun onCreate() {
        super.onCreate()
        applicationScope.launch(Dispatchers.IO) { localAudio.recoverPending() }
        SongNotificationDispatcher.ensureNotificationChannel(this)

        applicationScope.launch {
            preferencesRepository.preferencesFlow.collectLatest { prefs ->
                mergeDuplicateCapturesCached = prefs.mergeDuplicateCaptures
                isTreeDebuggerEnabledCached = prefs.treeDebuggerEnabled
                if (!prefs.treeDebuggerEnabled) InterceptionStateMachine.sharedInstance.clearTreeSnapshots()
            }
        }

        wireInterceptionStateMachine()
    }

    private fun wireInterceptionStateMachine() {
        val stateMachine = InterceptionStateMachine.sharedInstance
        stateMachine.listener = object : InterceptionStateMachine.Listener {

            override fun onClickCircleToSearchMusicButton(
                viewId: String?,
                label: String,
                fallbackTapX: Int?,
                fallbackTapY: Int?
            ) {
                GoogleMusicAccessibilityService.activeInstance?.clickMusicSearchButton(
                    viewId = viewId,
                    label = label,
                    fallbackTapX = fallbackTapX,
                    fallbackTapY = fallbackTapY
                )
            }

            override fun onSongCapturedAndStabilized(
                candidate: ExtractedSongCandidate,
                triggerMode: String,
                sourceAppPackage: String?
            ) {
                applicationScope.launch {
                    val savedEntity = songRepository.recordCapturedSong(
                        fullRawTitle = candidate.fullRawTitle,
                        songTitle = candidate.songTitle,
                        artistName = candidate.artistName,
                        captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                        sourceAppPackage = sourceAppPackage,
                        mergeDuplicates = mergeDuplicateCapturesCached
                    )
                    SongNotificationDispatcher.dispatchCapturedSongNotification(
                        context = this@CatchApplication,
                        song = savedEntity
                    )
                }
            }

            override fun onDismissGoogleOverlayRequested(sessionId: Long) {
                GoogleMusicAccessibilityService.activeInstance?.dismissGoogleOverlay(sessionId)
            }

            override fun onRecognitionFailedOrTimedOut(
                reason: String,
                wasExplicitFailure: Boolean
            ) {
                if (wasExplicitFailure) {
                    SongNotificationDispatcher.dispatchNoMatchNotification(
                        context = this@CatchApplication,
                        reason = reason
                    )
                }
            }

            override fun onSessionResetToIdle() {
                io.github.ahmadzmvd.catchapp.service.SongCatchTileService.requestTileSync(this@CatchApplication)
            }
        }
    }
}
