package io.github.ahmadzmvd.catchapp

import android.provider.Settings
import androidx.room.Room
import androidx.work.*
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.ahmadzmvd.catchapp.data.local.*
import io.github.ahmadzmvd.catchapp.music.*
import io.github.ahmadzmvd.catchapp.oem.*
import io.github.ahmadzmvd.catchapp.telegram.*
import io.github.ahmadzmvd.catchapp.ui.*
import io.github.ahmadzmvd.catchapp.util.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.UUID

internal val evidenceDir get() = File("../artifacts/phase3_logs").apply { mkdirs() }
internal fun evidence(): JSONObject {
    val head = ProcessBuilder("git", "rev-parse", "HEAD").start()
    val revision = head.inputStream.bufferedReader().readText().trim()
    check(head.waitFor() == 0 && revision.length == 40)
    return JSONObject().put("timestamp", Instant.now().toString()).put("head", revision)
        .put("baseline", "56223ad5f349bf2316c8edbcedeaf874fb291c2f").put("seed", 200)
}

internal class MatrixRecorder {
    private val vectors = linkedMapOf<String, JSONObject>()
    private val faults = mutableListOf<String>()
    private val groups = JSONObject()
    private var assertions = 0
    private val start = System.nanoTime()

    class Probe {
        val stages = JSONArray()
        var count = 0
        fun reached(stage: String) { stages.put(stage) }
        fun expect(condition: Boolean, reason: String) {
            count++
            if (!condition) throw AssertionError(reason)
        }
    }

    fun vector(id: String, body: Probe.() -> Unit) {
        check(id !in vectors)
        val probe = Probe()
        val record = JSONObject().put("id", id)
        vectors[id] = record
        try {
            probe.body()
            check(probe.count > 0)
            record.put("passed", true)
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e
            val reason = e.toString().take(240)
            faults.add("$id $reason")
            record.put("passed", false).put("error", reason)
            if (faults.size <= 3) e.printStackTrace()
        }
        assertions += probe.count
        record.put("assertions", probe.count).put("reached", probe.stages)
    }

    fun group(name: String, body: (MatrixRecorder) -> Unit) {
        val count = vectors.size
        val measured = assertions
        val before = System.nanoTime()
        body(this)
        groups.put(name, JSONObject().put("executed", vectors.size - count)
            .put("assertions", assertions - measured).put("duration_ms", (System.nanoTime() - before) / 1e6))
    }

    fun finish() {
        val elapsed = (System.nanoTime() - start) / 1e6
        val report = evidence().put("groups", groups).put("vectors", JSONArray(vectors.values))
            .put("generated", vectors.size).put("executed", vectors.size).put("passed", vectors.size - faults.size)
            .put("failed", faults.size).put("assertions", assertions).put("duration_ms", elapsed)
            .put("defects", JSONArray(faults))
        File(evidenceDir, "matrix_a_system_stress.json").writeText(report.toString())
        check(faults.isEmpty()) { faults.take(10).joinToString() }
        check(vectors.size >= 1224 && assertions >= 10212)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [CaptureNodeShadow::class, CaptureWindowShadow::class, CaptureServiceShadow::class])
class Phase3SystemMatrixStressTest {
    @Test fun systemMatrix() {
        MatrixRecorder().apply {
            group("A1", ::runA1)
            group("A2", ::runA2)
            group("A3", ::runA3)
            group("A4", ::runA4)
            group("A5", ::runA5)
            group("A6", ::runA6)
            finish()
        }
    }
}

private fun runA1(matrix: MatrixRecorder) {
    val devices = listOf("Samsung", "Redmi", "Motorola", "Google", "OnePlus", "OPPO", "realme", "vivo",
        "HONOR", "Huawei", "Nothing")
    val families = listOf("SAMSUNG","XIAOMI","MOTOROLA","PIXEL","ONEPLUS","OPPO","REALME","VIVO",
        "HONOR_HUAWEI","HONOR_HUAWEI","NOTHING")
    for ((index, brand) in devices.withIndex()) for (api in listOf(28, 33, 35, 36))
        for (route in listOf("primary", "missing", "denied")) for (enabled in listOf(false, true)) {
            matrix.vector("A1-$brand-$api-$route-$enabled") {
                val profile = OemProfileDetector.detect(DeviceBuildInfo(brand, "", api), brand != "Huawei")
                val health = SystemHealthStatus(isAccessibilityServiceEnabled = enabled,
                    isGoogleQuickSearchInstalled = profile.googleAvailable, hasVisitedAppInfoSettings = true)
                val dest = if (enabled) SettingsDestination.BATTERY else SettingsDestination.ACCESSIBILITY
                val calls = mutableListOf<String>()
                val result = OemIntentRouter.route(dest) { action ->
                    calls.add(action)
                    reached(action)
                    if (calls.size == 1 && route == "denied") throw SecurityException()
                    calls.size > 1 || route == "primary"
                }
                expect(profile.family.name == families[index], "brand")
                expect(health.isGoogleQuickSearchInstalled == (brand != "Huawei"), "QSB")
                expect(health.isCoreReady == enabled, "visit cannot authorize")
                expect(profile.guide.oemSpecific == (api >= 35), "tier")
                expect((profile.guide.restricted != null) == (api >= 33), "restriction tier")
                expect(PlatformCompat.isTilePlacementRequestSupported(api) == (api >= 33), "tile API")
                expect(calls.first() == if (enabled) Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                    else Settings.ACTION_ACCESSIBILITY_SETTINGS, "primary intent")
                expect(result == if (route == "primary") LaunchResult.LaunchedPrimary
                    else LaunchResult.LaunchedFallback, "launch result")
                expect(calls.size == if (route == "primary") 1 else 2, "calls")
                if (calls.size > 1) expect(calls.last() == if (enabled) Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                    else Settings.ACTION_SETTINGS, "public fallback")
            }
        }
}

private fun runA4(matrix: MatrixRecorder) {
    val app = RuntimeEnvironment.getApplication()
    WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
    val manager = WorkManager.getInstance(app)
    val telegram = TelegramWorkScheduler(app)
    val local = LocalDownloadWorkScheduler(app)
    val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    val dao = db.capturedSongDao()
    fun info(name: String) = manager.getWorkInfosForUniqueWork(name).get()
    try {
        val ids = (1L..50L).toList()
        runBlocking {
            dao.insertSongs(ids.map { CapturedSongEntity(it, "Test $it", "Title $it", "Artist") })
            val requests = ids.map { id ->
                async(Dispatchers.IO) {
                    coroutineScope {
                        val tg = async { telegram.enqueueTracked(id) }
                        val device = async { local.enqueue(id) }
                        tg.await() to device.await()
                    }
                }
            }.awaitAll()
            for (id in ids) {
                val (tg, device) = requests[id.toInt() - 1]
                val a = "deliver_song_$id"
                val b = "local_download_song_$id"
                matrix.vector("A4-$id-dual") {
                    reached("connected-queue")
                    val first = info(a).single()
                    val second = info(b).single()
                    expect(first.id == tg, "Telegram owner")
                    expect(second.id == device, "local owner")
                    expect(tg != device, "separate work")
                    expect(a in first.tags && b !in first.tags, "Telegram tag")
                    expect(b in second.tags && a !in second.tags, "local tag")
                    expect(!first.state.isFinished && !second.state.isFinished, "waiting")
                    expect(first.constraints.requiredNetworkType == NetworkType.CONNECTED, "Telegram network")
                    expect(second.constraints.requiredNetworkType == NetworkType.CONNECTED, "local network")
                }
                matrix.vector("A4-$id-repeat") {
                    reached("KEEP")
                    runBlocking {
                        expect(telegram.enqueueTracked(id) == tg, "Telegram repeat")
                        expect(local.enqueue(id) == device, "device repeat")
                    }
                    expect(info(a).size == 1, "single Telegram")
                    expect(info(b).size == 1, "single local")
                    local.cancel(id).result.get()
                    reached("cancel-local")
                    expect(info(b).single().state == WorkInfo.State.CANCELLED, "cancelled")
                    expect(info(a).single().id == tg, "other owner")
                    expect(!info(a).single().state.isFinished, "other live")
                    expect(selectWork(info(b), device)?.deliveryStage() == AcquisitionStage.Idle, "idle")
                }
                matrix.vector("A4-$id-recreate") {
                    val old = info(b).single()
                    val next = runBlocking { LocalDownloadWorkScheduler(app).enqueue(id) }
                    val current = info(b).single { it.id == next }
                    reached("stale-first")
                    expect(next != old.id, "new ID")
                    expect(selectWork(listOf(old, current), old.id) == current, "active over terminal")
                    expect(selectWork(listOf(current, old), next) == current, "retained owner")
                    expect(selectWork(listOf(old), next) == null, "old cleanup ignored")
                    expect(selectWork(listOf(old), old.id) == old, "matching cleanup")
                    expect(current.deliveryStage() == AcquisitionStage.CheckingCache, "attempt reset")
                    expect(current.runAttemptCount == 0, "fresh attempt")
                    expect(info(a).single().id == tg, "independent Telegram")
                }
                matrix.vector("A4-$id-undo") {
                    runBlocking {
                        val row = requireNotNull(dao.getSongById(id))
                        dao.deleteSong(row)
                        reached("deleted")
                        expect(dao.getSongById(id) == null, "delete")
                        dao.updateDownloadedState(id, true, 20)
                        expect(dao.getSongById(id) == null, "late update cannot insert")
                        dao.insertSong(row)
                        expect(dao.getSongById(id) == row, "restore")
                        val localWrite = async(Dispatchers.IO) { dao.updateDownloadedState(id, true, 40) }
                        val remoteWrite = async(Dispatchers.IO) { dao.updateTelegramDeliveryState(id, "DELIVERED", 50, null) }
                        val refresh = dao.getAllSongsSnapshot()
                        localWrite.await()
                        remoteWrite.await()
                        reached("parallel-column-updates")
                        val final = requireNotNull(dao.getSongById(id))
                        expect(refresh.count { it.id == id } == 1, "refresh unique")
                        expect(final.isDownloaded, "local flag")
                        expect(final.downloadedAtEpochMillis == 40L, "local time")
                        expect(final.telegramDeliveryState == "DELIVERED", "telegram state")
                        expect(final.telegramDeliveredAtEpochMillis == 50L, "telegram time")
                        expect(final.songTitle == row.songTitle, "no replacement")
                    }
                }
            }
        }
    } finally {
        manager.cancelAllWork().result.get()
        db.close()
    }
}
