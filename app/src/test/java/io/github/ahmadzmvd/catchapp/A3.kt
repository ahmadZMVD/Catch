package io.github.ahmadzmvd.catchapp

import android.view.accessibility.AccessibilityEvent
import io.github.ahmadzmvd.catchapp.domain.interception.ExtractedSongCandidate
import io.github.ahmadzmvd.catchapp.domain.interception.GoogleMusicNodeParser
import io.github.ahmadzmvd.catchapp.domain.interception.InterceptionPhase
import io.github.ahmadzmvd.catchapp.domain.interception.InterceptionStateMachine
import io.github.ahmadzmvd.catchapp.service.CircleToSearchInternalAudioEngine
import io.github.ahmadzmvd.catchapp.service.GoogleMusicAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.robolectric.Robolectric

private class CaptureObserver(val service: GoogleMusicAccessibilityService) : InterceptionStateMachine.Listener {
    var extraClicks = 0
    val captures = mutableListOf<ExtractedSongCandidate>()
    var dismissals = 0
    var failures = 0

    override fun onClickCircleToSearchMusicButton(
        viewId: String?, label: String, fallbackTapX: Int?, fallbackTapY: Int?
    ) { extraClicks++ }

    override fun onSongCapturedAndStabilized(candidate: ExtractedSongCandidate, triggerMode: String, sourceAppPackage: String?) {
        captures.add(candidate)
    }

    override fun onDismissGoogleOverlayRequested(sessionId: Long) {
        dismissals++
        service.dismissGoogleOverlay(sessionId)
    }

    override fun onRecognitionFailedOrTimedOut(reason: String, wasExplicitFailure: Boolean) { failures++ }
}

private fun resultFixture(topology: String): ParsedFixture {
    val current = ParsedFixture("Current", id = "song_title")
    val stale = ParsedFixture("Stale", id = "song_title")
    return when (topology) {
        "hidden" -> ParsedFixture(children = listOf(ParsedFixture(visible = false, children = listOf(stale)), current))
        "depth" -> {
            var nested = stale
            repeat(41) { nested = ParsedFixture(children = listOf(nested)) }
            ParsedFixture(children = listOf(nested, current))
        }
        else -> ParsedFixture(children = listOf(current))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun runA3(matrix: MatrixRecorder) {
    val machine = InterceptionStateMachine.sharedInstance
    val shared = CircleToSearchInternalAudioEngine.sharedInstance
    val savedListener = machine.listener
    val savedBridge = shared.platformBridge
    val savedService = GoogleMusicAccessibilityService.activeInstance
    val dispatcher = StandardTestDispatcher()
    Dispatchers.setMain(dispatcher)
    val service = Robolectric.setupService(GoogleMusicAccessibilityService::class.java)
    val app = service.application as CatchApplication
    val debugger = app.isTreeDebuggerEnabledCached
    try {
        runBlocking {
            app.preferencesRepository.setTreeDebuggerEnabled(true)
            withTimeout(3000) { while (!app.isTreeDebuggerEnabledCached) delay(10) }
        }
        GoogleMusicAccessibilityService.activeInstance = service
        for (api in listOf(28, 32, 33, 35, 36))
            for (topology in listOf("hidden", "depth", "duplicate", "loading", "multi"))
                for (schedule in listOf("settle", "close", "restart", "interrupt"))
                    for (bound in listOf(true, false)) {
                        val bridge = if (bound) "bound" else "fallback"
                        matrix.vector("A3-$api-$topology-$schedule-$bridge") {
                            withCaptureApi(api) {
                                runTest(dispatcher) {
                                    machine.cancelInterception()
                                    machine.clearDiagnosticLogs()
                                    val observer = CaptureObserver(service)
                                    machine.listener = observer
                                    val engine = CircleToSearchInternalAudioEngine(
                                        machine, backgroundScope, ctsBarAnimationSettleMs = 0
                                    )
                                    shared.platformBridge = if (bound) service else null
                                    engine.platformBridge = shared.platformBridge
                                    val surface = service.surface
                                    val counts = CaptureHandles()
                                    surface.handles = counts
                                    val initialBacks = surface.backs
                                    val button = ParsedFixture("Search a song", clickable = true)
                                    surface.layers = listOf(CaptureWindow(button))
                                    expect(engine.requestStartFromInAppButton(), "session accepted")
                                    runCurrent()
                                    expect(button.clicks == 1, "only the poller clicks")
                                    expect(machine.sessionState.value.phase == InterceptionPhase.LISTENING_FOR_SONG, "listening")
                                    if (topology == "loading") {
                                        surface.layers = listOf(CaptureWindow(ParsedFixture("Listening...")))
                                        advanceTimeBy(300)
                                        runCurrent()
                                        expect(observer.captures.isEmpty(), "loading is transient")
                                    }
                                    val result = CaptureWindow(resultFixture(topology))
                                    val inactive = CaptureWindow(ParsedFixture("Background"), active = false)
                                    surface.layers = if (topology == "multi") listOf(inactive, result) else listOf(result)
                                    val event = AccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
                                        packageName = GoogleMusicNodeParser.GOOGLE_QSB_PACKAGE
                                    }
                                    val events = if (topology == "duplicate") 5 else 1
                                    repeat(events) { service.onAccessibilityEvent(event) }
                                    val records = machine.treeSnapshots.value
                                    expect(records.size == events, "one insertion per event")
                                    expect(records.all { "Current" in it.serializedTreeJson }, "foreground diagnostic")
                                    expect(machine.sessionState.value.phase == InterceptionPhase.LISTENING_FOR_SONG, "events passive")
                                    advanceTimeBy(150)
                                    runCurrent()
                                    expect(machine.sessionState.value.phase == InterceptionPhase.RESULT_STABILIZING, "poll found result")
                                    advanceTimeBy(249)
                                    expect(observer.captures.isEmpty(), "no early capture")
                                    advanceTimeBy(1)
                                    runCurrent()
                                    expect(observer.captures.singleOrNull()?.songTitle == "Current", "single visible capture")
                                    expect(observer.dismissals == 1 && observer.extraClicks == 0, "no duplicate actions")
                                    expect(observer.failures == 0, "no failure")
                                    expect(surface.backs == initialBacks + 1, "one immediate Back")
                                    val boundary = when (schedule) {
                                        "close" -> listOf(50L, 100L, 175L)[api % 3]
                                        "restart" -> listOf(20L, 50L, 100L)[api % 3]
                                        else -> if (bound) 50L else 175L
                                    }
                                    advanceTimeBy(boundary)
                                    when (schedule) {
                                        "close" -> {
                                            surface.layers = listOf(inactive)
                                            service.onAccessibilityEvent(event)
                                            surface.layers = listOf(result)
                                        }
                                        "restart" -> {
                                            expect(engine.requestStartFromInAppButton(), "restart accepted")
                                            engine.cancelActivePipeline()
                                        }
                                        "interrupt" -> service.onInterrupt()
                                    }
                                    advanceTimeBy(180 - boundary)
                                    expect(surface.backs == initialBacks + 1, "no Back before 180ms")
                                    runCurrent()
                                    val expected = if (schedule == "settle") 2 else 1
                                    expect(surface.backs - initialBacks == expected, "settling action count")
                                    expect(machine.sessionState.value.phase == InterceptionPhase.IDLE, "idle")
                                    expect(counts.acquired > 0 && counts.windowsAcquired > 0, "live traversal")
                                    expect(counts.doubleReleases == 0, "no double release")
                                    expect(counts.released == (if (api < 33) counts.acquired else 0), "node ownership")
                                    expect(counts.windowsReleased == (if (api < 33) counts.windowsAcquired else 0), "window ownership")
                                    reached("nodes-${counts.acquired}-released-${counts.released}")
                                    reached("windows-${counts.windowsAcquired}-released-${counts.windowsReleased}")
                                    reached("diagnostics-${records.size}")
                                    reached("boundary-${boundary}ms")
                                }
                            }
                        }
                    }
    } finally {
        service.onDestroy()
        machine.cancelInterception()
        machine.clearDiagnosticLogs()
        machine.listener = savedListener
        shared.platformBridge = savedBridge
        GoogleMusicAccessibilityService.activeInstance = savedService
        Dispatchers.resetMain()
        runBlocking { app.preferencesRepository.setTreeDebuggerEnabled(debugger) }
    }
}
