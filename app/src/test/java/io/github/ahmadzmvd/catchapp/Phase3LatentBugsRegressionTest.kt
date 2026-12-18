package io.github.ahmadzmvd.catchapp

import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import io.github.ahmadzmvd.catchapp.data.preferences.UserPreferencesState
import io.github.ahmadzmvd.catchapp.domain.interception.GoogleMusicNodeParser
import io.github.ahmadzmvd.catchapp.domain.interception.InterceptionPhase
import io.github.ahmadzmvd.catchapp.domain.interception.InterceptionStateMachine
import io.github.ahmadzmvd.catchapp.domain.interception.NodeParseOutcome
import io.github.ahmadzmvd.catchapp.domain.interception.ParsedNodeSnapshot
import io.github.ahmadzmvd.catchapp.service.CircleToSearchInternalAudioEngine
import io.github.ahmadzmvd.catchapp.service.GoogleMusicAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [CaptureNodeShadow::class, CaptureWindowShadow::class, CaptureServiceShadow::class])
class Phase3LatentBugsRegressionTest {
    private val machine = InterceptionStateMachine.sharedInstance
    private val engine = CircleToSearchInternalAudioEngine.sharedInstance
    private lateinit var service: GoogleMusicAccessibilityService
    private val dispatcher = StandardTestDispatcher()
    private val foreground = CaptureWindow(ParsedFixture("Listening..."))
    private val stale = CaptureWindow(ParsedFixture("Background"), active = false)

    @Before
    fun prepare() {
        Dispatchers.setMain(dispatcher)
        machine.cancelInterception()
        machine.clearDiagnosticLogs()
        service = Robolectric.setupService(GoogleMusicAccessibilityService::class.java)
        engine.platformBridge = service
        service.surface.layers = listOf(foreground)
    }

    @After
    fun cleanup() {
        service.onDestroy()
        machine.cancelInterception()
        machine.clearDiagnosticLogs()
        Dispatchers.resetMain()
    }

    @Test
    fun rejectedRootsBrokenChildrenAndDepthLimitReleaseEveryAcquisition() = withCaptureApi(32) {
        var deep = ParsedFixture("Unreachable")
        repeat(41) { deep = ParsedFixture(children = listOf(deep)) }
        val root = ParsedFixture(children = listOf(null, ParsedFixture(broken = true), deep, ParsedFixture("Visible")))
        service.surface.layers = listOf(
            CaptureWindow(ParsedFixture(pkg = "media.player"), active = false),
            CaptureWindow(null, active = false),
            CaptureWindow(root)
        )
        val result = service.inspectWindowEnvironment().googleOverlaySnapshot
        assertEquals("Visible", result?.children?.last()?.text)
        with(service.surface.handles) {
            assertTrue(acquired > 40)
            assertEquals(acquired, released)
            assertEquals(3, windowsReleased)
            assertEquals(0, doubleReleases)
        }
    }

    @Test
    fun activeWindowFallbackReleasesItsRoot() = withCaptureApi(28) {
        service.surface.layers = emptyList()
        service.surface.activeRoot = ParsedFixture("Listening...")
        assertEquals("Listening...", service.inspectWindowEnvironment().googleOverlaySnapshot?.text)
        assertEquals(1, service.surface.handles.released)
    }

    @Test
    fun successfulClickReleasesDuplicateActiveRootChildParentAndRejectedPackage() = withCaptureApi(32) {
        val target = ParsedFixture(clickable = true, children = listOf(ParsedFixture("Search a song")))
        service.surface.layers = listOf(
            CaptureWindow(ParsedFixture(pkg = "media.player"), active = false),
            CaptureWindow(target)
        )
        service.surface.activeRoot = target
        assertTrue(service.clickCircleToSearchMusicButton(null, "Search a song"))
        assertEquals(1, target.clicks)
        with(service.surface.handles) {
            assertEquals(5, acquired)
            assertEquals(acquired, released)
            assertEquals(2, windowsReleased)
            assertEquals(0, doubleReleases)
        }
    }

    @Test
    fun modernAndroidSkipsRecycling() = withCaptureApi(33) {
        assertEquals("Listening...", service.inspectWindowEnvironment().googleOverlaySnapshot?.text)
        assertEquals(1, service.surface.handles.acquired)
        assertEquals(0, service.surface.handles.released)
        assertEquals(0, service.surface.handles.windowsReleased)
    }

    @Test
    fun hiddenGroupCannotSupplyStaleSongButInvisibleOuterContainerCanHaveVisibleChildren() {
        fun title(value: String) = ParsedNodeSnapshot(viewIdResourceName = "song_title", text = value)
        val hidden = ParsedNodeSnapshot(isVisibleToUser = false, children = listOf(title("Stale")))
        val root = title("Outer").copy(isVisibleToUser = false, children = listOf(hidden, title("Current")))
        val outcome = GoogleMusicNodeParser.parseTree(root) as NodeParseOutcome.SongMatched
        assertEquals("Current", outcome.candidate.songTitle)
    }

    @Test
    fun clickTraversalSkipsHiddenGroupsAndOuterContainerText() {
        val staleTarget = ParsedFixture("Search a song", clickable = true)
        val realTarget = ParsedFixture("Search a song", clickable = true)
        val hidden = ParsedFixture(visible = false, children = listOf(staleTarget))
        val root = ParsedFixture(visible = false, children = listOf(hidden, realTarget))
        service.surface.layers = listOf(CaptureWindow(root))
        assertTrue(service.clickCircleToSearchMusicButton(null, "Search a song"))
        assertEquals(0, staleTarget.clicks)
        assertEquals(1, realTarget.clicks)
    }

    @Test
    fun debuggerRequiresAffirmativeOptIn() {
        assertFalse(UserPreferencesState().treeDebuggerEnabled)
        val app = service.application as CatchApplication
        assertFalse(runBlocking { app.preferencesRepository.preferencesFlow.first().treeDebuggerEnabled })
        machine.beginHandshakeSession(InterceptionPhase.LISTENING_FOR_SONG)
        service.onAccessibilityEvent(event())
        assertEquals(0, service.surface.handles.acquired)
        assertTrue(machine.treeSnapshots.value.isEmpty())
    }

    @Test
    fun liveBridgeRecordsExactlyOneForegroundTreePerEventWithoutTriggeringRecognition() {
        val app = service.application as CatchApplication
        runBlocking {
            app.preferencesRepository.setTreeDebuggerEnabled(true)
            withTimeout(3000) { while (!app.isTreeDebuggerEnabledCached) delay(10) }
        }
        val button = ParsedFixture("Search a song", clickable = true)
        service.surface.layers = listOf(stale, CaptureWindow(button))
        machine.beginHandshakeSession(InterceptionPhase.TRIGGERING_CIRCLE_TO_SEARCH)
        repeat(18) { index ->
            service.onAccessibilityEvent(event())
            assertEquals((index + 1).coerceAtMost(15), machine.treeSnapshots.value.size)
        }
        assertTrue(machine.treeSnapshots.value.all { it.serializedTreeJson.contains("Search a song") })
        assertEquals(InterceptionPhase.TRIGGERING_CIRCLE_TO_SEARCH, machine.sessionState.value.phase)
        assertEquals(0, button.clicks)
        assertEquals(0, service.surface.backs)
    }

    @Test
    fun inactiveOrAmbiguousGoogleWindowCannotReceiveImmediateBack() = runTest(dispatcher) {
        for (layers in listOf(
            emptyList(),
            listOf(stale),
            listOf(foreground, CaptureWindow(ParsedFixture(pkg = "media.player"), active = false, focused = true))
        )) {
            service.surface.layers = layers
            service.dismissGoogleOverlayImmediately()
            runCurrent()
            assertEquals(0, service.surface.backs)
        }
    }

    @Test
    fun pendingBackRechecksOwnershipEvenWithoutAnEvent() = runTest(dispatcher) {
        service.dismissGoogleOverlayImmediately()
        runCurrent()
        assertEquals(1, service.surface.backs)
        service.surface.layers = listOf(stale)
        advanceTimeBy(181)
        assertEquals(1, service.surface.backs)
    }

    @Test
    fun closingAfterCaptureCancelsBackEvenWhenGoogleReappearsBeforeSettling() = runTest(dispatcher) {
        for (ms in listOf(50L, 100L, 175L)) {
            val before = service.surface.backs
            service.dismissGoogleOverlayImmediately()
            runCurrent()
            advanceTimeBy(ms)
            service.surface.layers = listOf(stale)
            service.onAccessibilityEvent(event())
            service.surface.layers = listOf(foreground)
            advanceTimeBy(181 - ms)
            assertEquals("closed at $ms", before + 1, service.surface.backs)
        }
    }

    @Test
    fun acceptingAnotherSessionCancelsSettlingBack() = runTest(dispatcher) {
        val localEngine = CircleToSearchInternalAudioEngine(machine, backgroundScope)
        localEngine.platformBridge = service
        for (ms in listOf(20L, 50L, 100L)) {
            val before = service.surface.backs
            service.dismissGoogleOverlayImmediately()
            runCurrent()
            advanceTimeBy(ms)
            assertTrue(localEngine.requestStartFromInAppButton())
            localEngine.cancelActivePipeline()
            advanceTimeBy(181 - ms)
            assertEquals("restarted at $ms", before + 1, service.surface.backs)
        }
    }

    @Test
    fun interruptionCancelsPendingBack() = verifyTeardown { service.onInterrupt() }

    @Test
    fun unbindingCancelsPendingBack() = verifyTeardown { service.onUnbind(Intent()) }

    @Test
    fun destructionCancelsPendingBack() = verifyTeardown { service.onDestroy() }

    private fun verifyTeardown(close: () -> Unit) = runTest(dispatcher) {
        service.dismissGoogleOverlayImmediately()
        advanceTimeBy(80)
        close()
        advanceTimeBy(101)
        assertEquals(1, service.surface.backs)
    }

    @Test
    fun stableForegroundGetsOnlyOneSettlingBackAt180ms() = runTest(dispatcher) {
        service.dismissGoogleOverlayImmediately()
        advanceTimeBy(180)
        assertEquals(1, service.surface.backs)
        runCurrent()
        assertEquals(2, service.surface.backs)
        advanceTimeBy(500)
        assertEquals(2, service.surface.backs)
    }

    private fun event() = AccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
        packageName = GoogleMusicNodeParser.GOOGLE_QSB_PACKAGE
    }
}
