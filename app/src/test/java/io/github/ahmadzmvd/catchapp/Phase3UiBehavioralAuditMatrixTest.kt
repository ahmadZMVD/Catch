package io.github.ahmadzmvd.catchapp

import android.os.Looper
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.OnBackPressedDispatcher
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import androidx.work.*
import androidx.work.testing.*
import io.github.ahmadzmvd.catchapp.data.local.*
import io.github.ahmadzmvd.catchapp.data.preferences.AppThemeMode
import io.github.ahmadzmvd.catchapp.data.repository.SongRepository
import io.github.ahmadzmvd.catchapp.music.*
import io.github.ahmadzmvd.catchapp.oem.*
import io.github.ahmadzmvd.catchapp.ui.*
import io.github.ahmadzmvd.catchapp.ui.components.*
import io.github.ahmadzmvd.catchapp.ui.theme.*
import io.github.ahmadzmvd.catchapp.util.SystemHealthStatus
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w840dp-h1280dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase3UiBehavioralAuditMatrixTest {
    @get:Rule val ui = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<CatchApplication>()
    private val ready = SystemHealthStatus(isAccessibilityServiceEnabled = true)
    private val song = CapturedSongEntity(1, "Track", "Track", "Band")
    private val initial = CatchSongUiState(songs = listOf(song), totalCount = 1, healthStatus = ready)
    private val db by lazy { AppDatabase.createInMemory(app) }
    private val repo by lazy { SongRepository(db.capturedSongDao()) }
    private val access = AtomicBoolean(true)
    private val vm by lazy {
        CatchViewModel(app, repo, app.preferencesRepository, evaluateHealth = { _, _ ->
            ready.copy(isAccessibilityServiceEnabled = access.get())
        })
    }
    private lateinit var back: OnBackPressedDispatcher
    private fun tag(name: String) = ui.onNodeWithTag(name, useUnmergedTree = true)
    private fun action(id: Int = 1) = tag("song_row_action_button_$id")
    private fun waitFor(condition: () -> Boolean) = ui.waitUntil(15000) {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    private fun report(group: String, cases: Map<Int, String>, grid: JSONArray = JSONArray()) {
        val results = JSONObject()
        cases.forEach { (id, description) -> results.put("TC-UI-" + id.toString().padStart(2,'0'), description) }
        File(evidenceDir, "ui_$group.json").writeText(evidence().put("cases", results)
            .put("observations", grid).toString())
    }
    private fun contrast(a: Color, b: Color): Float {
        val x = a.luminance()
        val y = b.luminance()
        return (maxOf(x,y) + 0.05f) / (minOf(x,y) + 0.05f)
    }
    private fun bounds(node: SemanticsNodeInteraction, icon: Boolean = true): androidx.compose.ui.geometry.Rect {
        val actual = node.assertIsDisplayed().fetchSemanticsNode()
        val rect = actual.boundsInRoot
        check(rect.width >= (if (icon) 48f else 1f) && rect.height >= (if (icon) 48f else 1f) &&
            rect.width == actual.size.width.toFloat() && rect.height == actual.size.height.toFloat()) {
            "Clipping or target size $rect / " + actual.size
        }
        return rect
    }

    private data class Layout(val width: Int, val scale: Float, val dark: Boolean, val profile: Int)
    @Test fun layoutGrid() {
        val grid = JSONArray()
        val titles = listOf("Music", "W".repeat(180), "\u0622\u0648\u0627\u0632 \u0645\u0646", "ABC \u0645\u0646 123 \u0627")
        var layout by mutableStateOf(Layout(320, 1f, false, 0))
        ui.setContent {
            val config = layout
            val track = song.copy(songTitle = titles[config.profile], isDownloaded = config.profile != 0,
                telegramDeliveryState = if (config.profile == 3) "DELIVERED" else "IDLE")
            CompositionLocalProvider(LocalDensity provides Density(1f, config.scale),
                LocalLayoutDirection provides if (config.profile >= 2) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                CatchSongBoneTheme(if (config.dark) AppThemeMode.DARK_OBSIDIAN else AppThemeMode.LIGHT_BONE) {
                    Box(Modifier.size(config.width.dp, 1000.dp)) {
                        SongHistoryScreen(initial.copy(songs = listOf(track)), vm)
                    }
                }
            }
        }
        for (width in listOf(320,360,411,800)) for (scale in listOf(1f,1.3f,1.5f,2f))
            for (dark in listOf(false,true)) for (profile in titles.indices) {
                ui.runOnIdle { layout = Layout(width, scale, dark, profile) }
                val tokens = if (dark) DarkObsidianTokens else LightBoneTokens
                val bg = if (profile == 0) tokens.cardSurface else tokens.cardDownloadedSurface
                val primary = if (profile == 0) tokens.textPrimary else tokens.textDownloadedPrimary
                val secondary = if (profile == 0) tokens.textSecondary else tokens.textDownloadedSecondary
                val text = minOf(contrast(primary,bg),contrast(secondary,bg))
                val icon = minOf(contrast(tokens.textPrimary,bg),contrast(tokens.textPrimary,tokens.iconBadgeSurface),
                    contrast(tokens.statusReady,bg))
                for (expanded in listOf(false,true)) {
                    ui.waitForIdle()
                    val title = bounds(tag("title_1"), false)
                    val button = bounds(action())
                    val card = bounds(tag("song_item_card_1"), false)
                    check(card.left >= 0 && card.right <= width && !title.overlaps(button)) { layout.toString() }
                    check(if (profile >= 2) button.right <= title.left else title.right <= button.left)
                    val top = listOf("search_toggle_button","filter_favorites_chip","open_settings_button")
                        .map { bounds(tag(it)) }
                    check(top.all { it.left >= 0 && it.right <= width } && top.zipWithNext().none { it.first.overlaps(it.second) })
                    val record = JSONObject().put("width",width).put("scale",scale.toDouble()).put("dark",dark)
                        .put("profile",profile).put("rtl",profile >= 2).put("expanded",expanded)
                        .put("title_width",title.width.toDouble()).put("action",button.toString())
                        .put("title",title.toString()).put("card",card.toString()).put("header",top.toString())
                        .put("text_contrast",text.toDouble()).put("icon_contrast",icon.toDouble())
                    if (expanded) {
                        val device = bounds(tag("local_1"))
                        val relay = bounds(tag("telegram_1"))
                        check(!device.overlaps(relay) && minOf(device.top,relay.top) >= button.bottom)
                        check(device.left >= card.left && relay.left >= card.left &&
                            maxOf(device.right,relay.right) <= card.right)
                        record.put("local",device.toString()).put("telegram",relay.toString())
                    } else tag("local_1").assertDoesNotExist()
                    grid.put(record)
                    action().performClick()
                }
                ui.waitForIdle()
            }
        File(evidenceDir, "grid_diagnostic.json").writeText(grid.toString())
        check(grid.length() == 256)
        for (i in 0 until grid.length()) {
            val r = grid.getJSONObject(i)
            check(r.getDouble("text_contrast") >= 4.5 && r.getDouble("icon_contrast") >= 3) { r.toString() }
        }
        report("layout", mapOf(1 to "320dp",2 to "360dp",3 to "411dp",4 to "800dp",
            5 to "Unbroken title at 2x",6 to "Mixed BiDi at 2x",7 to "Light contrast",
            8 to "Dark marked and delivered contrast",9 to "RTL trailing edge",
            11 to "Header targets",12 to "Header nonoverlap"), grid)
    }

    private fun workSetup() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
    }
    private fun live(name: String) = WorkManager.getInstance(app).getWorkInfosForUniqueWork(name)
        .get().filterNot { it.state.isFinished }

    @Test fun cancelWhileTelegramEnqueueIsSuspended() {
        workSetup()
        runBlocking { repo.insertSongDirect(song) }
        ui.setContent {
            val state by vm.uiState.collectAsState()
            CatchSongBoneTheme { SongHistoryScreen(state, vm) }
        }
        waitFor { vm.uiState.value.songs.size == 1 }
        ui.runOnIdle {
            vm.requestTelegramDelivery(song)
            vm.cancelAcquisition(AcquisitionKey(song.id, AcquisitionDestination.TELEGRAM))
        }
        waitFor { vm.uiState.value.statusBannerMessage == "Telegram delivery cancelled" }
        // A cancellation before submit must not send the request to WorkManager at all.
        check(WorkManager.getInstance(app).getWorkInfosForUniqueWork("deliver_song_1").get().isEmpty())
        waitFor { vm.uiState.value.songs.single().telegramDeliveryState == "IDLE" }
        check(live("deliver_song_1").isEmpty())
    }

    @Test fun pickerAndQueue() {
        workSetup()
        val songs = (1L..30L).map { song.copy(id = it, songTitle = "Song $it") }
        runBlocking { db.capturedSongDao().insertSongs(songs) }
        var state by mutableStateOf(initial.copy(songs = songs, totalCount = songs.size, isSearchVisible = true))
        ui.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            CatchSongBoneTheme { Box(Modifier.size(411.dp,850.dp)) { SongHistoryScreen(state, vm) } }
        }
        action().performClick()
        tag("local_1").assertIsDisplayed()
        action(2).performClick()
        tag("local_1").assertDoesNotExist()
        tag("telegram_2").assertIsDisplayed()
        ui.runOnIdle { back.onBackPressed() }
        tag("telegram_2").assertDoesNotExist()
        tag("song_search_input").assertIsDisplayed()
        action().performClick()
        tag("home_top_header").performTouchInput { click() }
        tag("local_1").assertDoesNotExist()
        action().performClick()
        tag("song_history_lazy_column").performTouchInput { swipeUp() }
        ui.waitForIdle()
        tag("song_history_lazy_column").performScrollToIndex(0)
        tag("local_1").assertDoesNotExist()
        action().performClick()
        tag("telegram_1").performClick()
        tag("settings_bottom_sheet").assertIsDisplayed()
        check(live("deliver_song_1").isEmpty())
        // ModalBottomSheet owns a separate window and dispatcher.
        ui.runOnIdle {
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
            (dialog as androidx.activity.ComponentDialog).onBackPressedDispatcher.onBackPressed()
        }
        ui.waitForIdle()
        tag("settings_bottom_sheet").assertDoesNotExist()
        ui.runOnIdle { state = state.copy(telegramPaired = true) }
        action().performClick()
        tag("telegram_1").performClick()
        waitFor { live("deliver_song_1").size == 1 }
        ui.runOnIdle { state = state.copy(telegramPaired = false, telegramUseOwnBot = true,
            telegramCustomChatId = "123", hasCustomBotToken = true) }
        action(2).performClick()
        tag("telegram_2").performClick()
        waitFor { live("deliver_song_2").size == 1 }
        action().performClick()
        tag("local_1").performClick()
        ui.runOnIdle { repeat(10) { vm.requestLocalDownload(song) } }
        waitFor { live("local_download_song_1").size == 1 }
        check(live("deliver_song_1").size == 1)
        check(ui.onAllNodesWithTag("song_row_action_button_1", true).fetchSemanticsNodes().size == 1)
        ui.runOnIdle { state = state.copy(acquisitions = mapOf(1L to
            SongAcquisitionProgress(AcquisitionStage.Downloading(55), AcquisitionStage.Uploading(90)))) }
        action().performClick()
        tag("local_1").performClick()
        waitFor { live("local_download_song_1").isEmpty() }
        check(live("deliver_song_1").size == 1)
        WorkManager.getInstance(app).cancelAllWork().result.get()
        report("picker", mapOf(13 to "Two rows and one picker",14 to "Outside tap and scroll",
            15 to "Back before search",16 to "Unpaired opens Settings",17 to "Relay queue",
            18 to "Own bot queue",19 to "Local queue and independent cancellation",22 to "Rapid repeat KEEP"))
    }

    @Test fun progressAndFeedback() {
        var state by mutableStateOf(initial)
        ui.setContent { CatchSongBoneTheme { SongHistoryScreen(state, vm) } }
        fun progress(tg: AcquisitionStage, device: AcquisitionStage = AcquisitionStage.Idle) {
            ui.runOnIdle { state = state.copy(acquisitions = mapOf(1L to SongAcquisitionProgress(tg, device))) }
        }
        fun description() = action().fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString()
        fun fraction() = tag("ring_1").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        progress(AcquisitionStage.SearchingMetadata)
        check("Searching" in description())
        progress(AcquisitionStage.Downloading(55))
        ui.waitForIdle()
        check(fraction() == 0.55f && "55%" in description())
        ui.mainClock.autoAdvance = false
        progress(AcquisitionStage.Uploading(90))
        val samples = List(21) {
            ui.mainClock.advanceTimeByFrame()
            fraction()
        }
        check(samples.any { it > 0.55f && it < 0.9f } && samples == samples.sorted()) { samples.toString() }
        check(samples.last() == 0.9f) { samples.toString() }
        ui.mainClock.autoAdvance = true
        progress(AcquisitionStage.Uploading(90),AcquisitionStage.Uploading(95))
        check("Telegram Uploading 90%" in description() && "Device Saving 95%" in description())
        progress(AcquisitionStage.Idle, AcquisitionStage.Remuxing)
        check("82%" in description())
        for ((failure, expected) in listOf(
            AcquisitionStage.Failed("offline",true) to "Temporary",
            AcquisitionStage.Failed("denied",false,authRequired = true) to "Authorization",
            AcquisitionStage.Failed("missing",false,noMatch = true) to "No match",
            AcquisitionStage.Failed("Unsupported",false) to "Unsupported",
            AcquisitionStage.Failed("Storage",false) to "Storage")) {
            progress(failure)
            check(expected in description())
        }
        ui.runOnIdle { state = initial.copy(songs = listOf(song.copy(isDownloaded = true))) }
        ui.onNodeWithText("Marked", substring = true, useUnmergedTree = true).assertExists()
        ui.onNodeWithText("Saved", substring = true, useUnmergedTree = true).assertDoesNotExist()
        progress(AcquisitionStage.Completed, AcquisitionStage.Uploading(87))
        check("Saving 87%" in description())
        ui.runOnIdle { state = state.copy(songs = listOf(song.copy(telegramDeliveryState = "DELIVERED")),
            savedIds = setOf(1L), acquisitions = mapOf(1L to
                SongAcquisitionProgress(AcquisitionStage.Completed, AcquisitionStage.Completed))) }
        ui.onNodeWithText("Saved", true, true, true).assertExists()
        ui.onNodeWithText("Telegram delivered", true, true, true).assertExists()
        report("progress", mapOf(23 to "Searching and remux",24 to "55 and 90 percent",
            25 to "Intermediate frame",26 to "TalkBack simultaneous stages",27 to "Five errors",
            28 to "Telegram completes independently",29 to "Saved requires verification"))
    }

    @Test fun thousandRows() {
        val songs = (1..1000).map { song.copy(id = it.toLong(), songTitle = "Title $it") }
        val ids = listOf(2,500,998)
        val state = initial.copy(songs = songs, totalCount = songs.size, acquisitions = ids.associate {
            it.toLong() to SongAcquisitionProgress(localStage = AcquisitionStage.Downloading(40 + it % 30))
        })
        ui.setContent { CatchSongBoneTheme { SongHistoryScreen(state, vm) } }
        for (id in ids) {
            tag("song_history_lazy_column").performScrollToIndex(id - 1)
            action(id).assertIsDisplayed()
            tag("ring_$id").assertIsDisplayed()
            action(id+1).assertIsDisplayed()
            tag("ring_" + (id+1)).assertDoesNotExist()
        }
        report("list", mapOf(30 to "1000 rows with isolated active state at 2, 500 and 998"))
    }

    @Test fun wizardVariants() {
        val families = listOf("samsung","xiaomi","motorola","honor","google","oneplus","oppo","realme","vivo","nothing")
        var brand by mutableStateOf(families.first())
        var api by mutableIntStateOf(36)
        ui.setContent {
            val guide = OemProfileDetector.detect(DeviceBuildInfo(brand,"",api), brand != "honor").guide
            CatchSongBoneTheme {
                Box(Modifier.width(411.dp)) {
                    RestrictedSettingsUnlockCard(SystemHealthStatus(), guide, {}, {}, {})
                }
            }
        }
        tag("open_app_info_restricted_button").assertDoesNotExist()
        tag("report_restriction").performClick()
        val hints = listOf("Never auto sleeping","Background autostart","Smart use","Secondary launch",
            "App battery usage","App management","Auto launch","App battery management",
            "Background power consumption","App battery usage")
        for ((i, maker) in families.withIndex()) {
            ui.runOnIdle { brand = maker }
            ui.onNodeWithText(hints[i],substring = true).assertIsDisplayed()
            ui.onNodeWithText("reads Google app screen text",substring = true).assertIsDisplayed()
            tag("open_app_info_restricted_button").assertIsDisplayed()
            tag("store_session_auto_unlock_button").assertDoesNotExist()
            if (i == 0) ui.onNodeWithText("Auto Blocker",substring = true).assertIsDisplayed()
            if (i == 1) ui.onNodeWithText("timed warning",substring = true).assertIsDisplayed()
        }
        ui.runOnIdle { api = 28 }
        tag("report_restriction").assertDoesNotExist()
        tag("open_app_info_restricted_button").assertDoesNotExist()
        tag("setup_enable_accessibility_button").assertIsDisplayed()
        tag("setup_battery_unrestricted_button").assertIsDisplayed()
        report("wizard", mapOf(31 to "Samsung",32 to "Xiaomi",33 to "Motorola",34 to "HONOR plus seven variants",
            35 to "API 28",36 to "Public settings and disclosure"))
    }

    @Test fun lifecycleAndSettings() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        ui.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        var state by mutableStateOf(initial)
        ui.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val current by vm.uiState.collectAsState()
                CatchSongBoneTheme {
                    SongHistoryScreen(state.copy(healthStatus = current.healthStatus.copy(isGoogleQuickSearchInstalled = false)), vm)
                }
            }
        }
        waitFor { vm.uiState.value.healthStatus.isAccessibilityServiceEnabled }
        tag("google_unavailable").assertIsDisplayed()
        tag("setup_enable_accessibility_button").assertDoesNotExist()
        ui.runOnIdle {
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            access.set(false)
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        waitFor { !vm.uiState.value.healthStatus.isAccessibilityServiceEnabled }
        tag("setup_enable_accessibility_button").assertIsDisplayed()
        tag("google_unavailable").assertIsDisplayed()
        tag("open_settings_button").performClick()
        for ((input,label) in listOf(initial to "Not Connected", initial.copy(telegramPaired = true) to "Connected via Relay",
            initial.copy(telegramUseOwnBot = true, hasCustomBotToken = true, telegramCustomChatId = "100") to "Own Bot Configured")) {
            ui.runOnIdle { state = input }
            ui.onNodeWithText(label, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        }
        ui.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.DESTROYED }
        report("resume", mapOf(37 to "Resume after revocation and independent missing Google banner",
            38 to "Three badge states with TC-P2-37 atomic pairing regression"))
    }

    @Test fun swipeSearchAndContext() {
        runBlocking { repo.insertSongDirect(song) }
        var rtl by mutableStateOf(false)
        ui.setContent {
            val state by vm.uiState.collectAsState()
            CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                CatchSongBoneTheme { Box(Modifier.size(411.dp,900.dp)) { SongHistoryScreen(state, vm) } }
            }
        }
        waitFor { vm.uiState.value.totalCount == 1 && vm.uiState.value.healthStatus.isCoreReady }
        val card = tag("song_item_card_1")
        card.performTouchInput { longClick() }
        tag("song_context_sheet").assertIsDisplayed()
        ui.onNodeWithText("Mark as handled").assertExists()
        runBlocking { repo.markSongDownloaded(1,true) }
        waitFor { vm.uiState.value.songs.single().isDownloaded }
        ui.onNodeWithText("Remove manual mark").assertExists()
        tag("context_action_toggle_downloaded").performClick()
        waitFor { !vm.uiState.value.songs.single().isDownloaded }
        for (expanded in listOf(false,true)) {
            ui.runOnIdle { rtl = expanded }
            if (expanded) action().performClick()
            card.performTouchInput { if (expanded) swipeRight() else swipeLeft() }
            waitFor { vm.uiState.value.totalCount == 0 }
            tag("undo_delete_button").performClick()
            waitFor { vm.uiState.value.totalCount == 1 }
            card.assertIsDisplayed()
            tag("local_1").assertDoesNotExist()
        }
        ui.runOnIdle { vm.toggleSearchVisibility() }
        waitFor { vm.uiState.value.isSearchVisible }
        tag("song_search_input").performTextInput("Track")
        waitFor { vm.uiState.value.searchQuery == "Track" }
        ui.runOnIdle { vm.deleteSong(vm.uiState.value.songs.single()) }
        waitFor { vm.uiState.value.totalCount == 0 }
        tag("song_search_input").assertIsDisplayed()
        ui.runOnIdle { vm.clearAllHistory(); vm.undoDeleteSong() }
        waitFor { vm.uiState.value.lastDeletedSong == null && vm.uiState.value.statusBannerMessage != null }
        check(runBlocking { repo.getSongById(1) } == null)
        report("gestures",mapOf(10 to "RTL EndToStart",20 to "Swipe and undo",21 to "Expanded swipe",
            39 to "Delete final search item and clear undo",40 to "Live sheet updates"))
    }
}
