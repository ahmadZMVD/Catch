package io.github.ahmadzmvd.catchapp

import android.content.ComponentName
import androidx.work.*
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import io.github.ahmadzmvd.catchapp.music.*
import io.github.ahmadzmvd.catchapp.ui.*
import io.github.ahmadzmvd.catchapp.ui.components.*
import org.json.JSONObject
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.UUID

internal fun runA6(matrix: MatrixRecorder) {
    val wire = JSONObject(File("src/test/resources/wire_contracts.json").readText()).getJSONObject("endpoints")
    val peer = JSONObject(File("../relay-worker/test/fixtures/wire_contracts.json").readText()).getJSONObject("endpoints")
    val router = File("../relay-worker/src/index.ts").readText()
    val codes = mapOf("CREATED" to 201, "PENDING" to 202, "EXPIRED" to 410, "INVALID_SECRET" to 401,
        "UNAUTHORIZED" to 401, "BOT_BLOCKED" to 403, "RATE_LIMITED" to 429, "PAYLOAD_TOO_LARGE" to 413)
    for (endpoint in wire.keys()) {
        val api = wire.getJSONObject(endpoint)
        val cases = api.getJSONObject("cases")
        val method = if (endpoint == "health" || endpoint == "pair_poll") "GET" else "POST"
        for (name in cases.keys()) matrix.vector("A6-wire-$endpoint-$name") {
            val other = peer.getJSONObject(endpoint).getJSONObject("cases").getJSONObject(name)
            val fixture = cases.getJSONObject(name)
            val path = api.getString("path")
            reached(path)
            expect(api.getString("method") == method, "HTTP verb")
            expect("method === \"$method\" && pathname === \"$path\"" in router, "live route")
            expect(fixture.getInt("status") == (codes[name] ?: 200), "HTTP status")
            expect(fixture.getJSONObject("response").length() > 0, "response fields")
            expect(fixture.toString() == other.toString(), "client and Worker")
        }
    }
    val db = JSONObject(File("schemas/io.github.ahmadzmvd.catchapp.data.local.AppDatabase/2.json").readText())
        .getJSONObject("database")
    val table = db.getJSONArray("entities").getJSONObject(0)
    val fields = table.getJSONArray("fields")
    for (i in 0 until fields.length()) {
        val field = fields.getJSONObject(i)
        val name = field.getString("columnName")
        matrix.vector("A6-room-$name") {
            reached("Room-v2")
            val type = CapturedSongEntity::class.java.getDeclaredField(name).type
            val affinity = if (type == String::class.java) "TEXT" else "INTEGER"
            val nullable = name in listOf("sourceAppPackage","telegramDeliveredAtEpochMillis","telegramErrorReason","downloadedAtEpochMillis")
            expect(field.getString("fieldPath") == name, "property")
            expect(field.getString("affinity") == affinity, "SQLite storage")
            expect(field.optBoolean("notNull", false) != nullable, "nullability")
            expect(type.isPrimitive == (!nullable && affinity == "INTEGER"), "JVM representation")
            expect("\u0060$name\u0060 $affinity" in table.getString("createSql"), "DDL")
            if (name == "id") expect(table.getJSONObject("primaryKey").getBoolean("autoGenerate"), "auto key")
        }
    }
    val gradle = File("build.gradle.kts").readText()
    val app = JSONObject(File("../docs/obtainium_catch_config.json").readText()).getJSONArray("apps").getJSONObject(0)
    val options = JSONObject(app.getString("additionalSettings"))
    val pattern = Regex(options.getString("apkFilterRegEx"))
    val release = File("../scripts/verify_release.py").readText()
    for (abi in listOf("arm64-v8a","armeabi-v7a","x86_64","x86","universal")) matrix.vector("A6-abi-$abi") {
        reached("Obtainium")
        val artifact = "Catch-v2.0.0-$abi.apk"
        expect(pattern.matches(artifact), "release accepted")
        expect(!pattern.matches(artifact + ".idsig"), "sidecar excluded")
        expect(!pattern.matches("Catch-v2.0.0-$abi-debug.apk"), "debug excluded")
        expect("\"$abi\"" in gradle, "collector")
        expect("\"$abi\"" in release, "verifier")
    }
    for (local in listOf(true, false)) {
        val destination = if (local) AcquisitionDestination.LOCAL_DEVICE else AcquisitionDestination.TELEGRAM
        val samples = listOf(AcquisitionStage.Downloading(0), AcquisitionStage.Downloading(100),
            AcquisitionStage.Remuxing, AcquisitionStage.Uploading(0), AcquisitionStage.Uploading(100))
        val percentages = if (local) listOf(35,78,82,85,98) else listOf(40,70,75,80,98)
        for ((i, raw) in samples.withIndex()) matrix.vector("A6-stage-$destination-$i") {
            val progress = requireNotNull(workerProgress(raw, local))
            val info = WorkInfo(UUID.randomUUID(), WorkInfo.State.RUNNING, emptySet(), progress = progress)
            val parsed = info.deliveryStage()
            reached(parsed.javaClass.simpleName)
            expect(progress.getInt("pct", -1) == percentages[i], "worker percentage")
            expect(parsed.javaClass == raw.javaClass, "stage")
            expect(parsed.active, "busy")
            expect(parsed.overall(destination) == percentages[i], "row percentage")
            val row = SongAcquisitionProgress(parsed, parsed)
            expect(row.status(destination).contains("${percentages[i]}%"), "TalkBack percentage")
        }
    }
    val context = RuntimeEnvironment.getApplication()
    val pm = context.packageManager
    for ((name, permission) in mapOf("GoogleMusicAccessibilityService" to "BIND_ACCESSIBILITY_SERVICE",
        "SongCatchTileService" to "BIND_QUICK_SETTINGS_TILE")) matrix.vector("A6-service-$name") {
        val component = ComponentName(context, context.packageName + ".service." + name)
        val info = pm.getServiceInfo(component, 0)
        reached("package-manager")
        expect(info.exported, "exported")
        expect(info.enabled, "enabled")
        expect(info.permission == "android.permission.$permission", "binding")
        expect(info.packageName == BuildConfig.APPLICATION_ID, "installed package")
        expect(android.app.Service::class.java.isAssignableFrom(Class.forName(info.name)), "loadable")
    }
    val deps = File(evidenceDir, "runtime_dependencies.log").readText()
    val workflow = File("../.github/workflows/release.yml").readText()
    val ci = File("../.github/workflows/ci.yml").readText()
    val metadata = File("../metadata/io.github.ahmadzmvd.catchapp.yml").readText()
    fun contract(name: String, source: String, vararg items: String) {
        matrix.vector("A6-$name") {
            reached(name)
            for (item in items) expect(item in source, "missing $item")
        }
    }
    contract("dependencies", deps, "releaseRuntimeClasspath", "androidx.room:room-runtime:2.7.0",
        "androidx.work:work-runtime:2.12.0", "com.squareup.okhttp3:okhttp", "BUILD SUCCESSFUL")
    contract("ci", ci, "pull_request:", "- master", "- main", "verify_phase3.py", "failure()")
    contract("release", workflow, "workflow_dispatch:", "tags:", "v*.*.*", "--check-tag-only", "--verify-tag")
    contract("secrets", workflow, "KEYSTORE_BASE64:","KEY_PASSWORD:","KEY_ALIAS:","STORE_PASSWORD:","if: always()")
    contract("provenance", workflow, "attest-build-provenance@v2", "id-token: write", "attestations: write",
        "dist/Catch-*.apk", "dist/SHA256SUMS.txt")
    contract("fdroid", metadata, "versionCode: 200", "commit: v2.0.0", "unsigned.patch", "NonFreeDep", "NonFreeNet")
    contract("sdk", gradle, "minSdk = 28", "targetSdk = 36", "minorApiLevel = 1", "versionCode = 200", "versionName = \"2.0.0\"")
    contract("sign", gradle, "enableV1Signing = false", "enableV2Signing = true", "enableV3Signing = true",
        "includeInApk = false", "includeInBundle = false")
    contract("permissions", File("src/main/AndroidManifest.xml").readText(), ".INTERNET", ".POST_NOTIFICATIONS",
        ".REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", ".ACCESS_NETWORK_STATE", ".VIBRATE")
    contract("worker", router, "/tg-webhook", "upload_document", "/api/deliver-upload", "/api/deliver-check", "/api/pair/init")
    contract("storage", File("../fastlane/metadata/android/en-US/full_description.txt").readText(),
        "Accessibility","Music","Google","Telegram","Network")
    matrix.vector("A6-schema") {
        reached("identity")
        expect(db.getInt("version") == 2, "Room version")
        expect(db.getString("identityHash") == "6b928e198bc788793443839b6c4fc6b0", "Room identity")
        expect(table.getString("tableName") == "captured_songs", "table")
        expect(fields.length() == 14, "columns")
        expect(table.getJSONArray("indices").length() == 2, "indices")
    }
}
