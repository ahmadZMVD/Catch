"""Fail-closed local Phase 3 evidence audit. Standard library only."""
import argparse
from datetime import datetime, timezone
import itertools
import json
from pathlib import Path
import re
import xml.etree.ElementTree as ET

from verify_distribution import obtainium, schema, tracked_files
from verify_phase3 import GATES, signing_failure
from verify_release import (ABIS, ANDROID, APP, FORBIDDEN, LOGS, PERMISSIONS, digest, output,
                            require, verify_archive, verify_dependencies)

BASE = "56223ad5f349bf2316c8edbcedeaf874fb291c2f"
HEAD = output("git", "rev-parse", "HEAD")
GRADLE = Path("app/build.gradle.kts").read_text()
MANIFEST = Path("app/src/main/AndroidManifest.xml")
PRODUCTION = Path("app/src/main/java")
SOURCE = "\n".join(f.read_text(encoding="utf-8") for f in PRODUCTION.rglob("*.kt"))
CI = Path(".github/workflows/ci.yml")
RELEASE = Path(".github/workflows/release.yml")
RESULTS = {}


def read(path):
    return json.loads(Path(path).read_text(encoding="utf-8"), parse_constant=lambda s: require(False, s))


def yaml(path):
    """Only the project's two-space maps, sequences, scalar strings and literal blocks."""
    lines = path.read_text(encoding="utf-8").splitlines()
    records = []
    i = 0
    while i < len(lines):
        raw = lines[i]
        i += 1
        if not raw.strip():
            continue
        depth = len(raw) - len(raw.lstrip())
        require("\t" not in raw and depth % 2 == 0, "Bad indentation")
        value = raw.strip()
        if value.startswith("- "):
            records.append((depth, "-", None))
            depth += 2
            value = value[2:]
        m = re.fullmatch(r"([\w-]+):(?: (.+))?", value)
        key, field = m.groups() if m else ("", value)
        if field == "|":
            body = []
            while i < len(lines) and lines[i].startswith(" " * (depth + 2)):
                body.append(lines[i][depth + 2:])
                i += 1
            require(body, "Empty literal")
            field = "\n".join(body)
        elif field == "{}":
            field = {}
        elif field:
            require(field[0] not in "*!&[{>#|%" and ": " not in field and " #" not in field, "Unsupported YAML")
            if field.startswith("'"):
                require(field.endswith("'") and "'" not in field[1:-1], "Bad literal")
                field = field[1:-1]
        records.append((depth, key, field))

    def parse(pos, indent):
        require(pos < len(records) and records[pos][0] == indent, "Missing YAML value")
        if not records[pos][1]:
            require(pos and records[pos-1][1] == "-", "Unexpected scalar")
            return records[pos][2], pos+1
        sequence = records[pos][1] == "-"
        obj = [] if sequence else {}
        while pos < len(records) and records[pos][0] == indent:
            _, key, value = records[pos]
            require(key and (key == "-") == sequence, "Mixed map and list")
            pos += 1
            if value is None:
                value, pos = parse(pos, indent+2)
            if sequence:
                obj.append(value)
            else:
                require(key not in obj, "Duplicate key " + key)
                obj[key] = value
        return obj, pos

    doc, end = parse(0, 0)
    require(end == len(records) and isinstance(doc, dict), "Incomplete document")
    return doc


def permissions(root):
    return {p.get(ANDROID + "name") for p in root if p.tag.startswith("uses-permission")
            and p.get("{http://schemas.android.com/tools}node") != "remove"}


def namespace():
    require(f'namespace = "{APP}"' in GRADLE and f'applicationId = "{APP}"' in GRADLE, "App ID")
    for tree in ("test", "main"):
        root = Path("app/src", tree, "java")
        require(not (root / "com/example").exists(), "Old source tree")
        for file in root.rglob("*.kt"):
            pkg = ".".join(file.parent.relative_to(root).parts)
            require(pkg.startswith(APP) and file.read_text().splitlines()[0] == "package " + pkg, str(file))
    require("com.example" not in Path("app/proguard-rules.pro").read_text(), "Obsolete keep")
    require(SOURCE.count("com.example.") == 1 and
            'LEGACY_TELEGRAM = "com.example.telegram.TelegramDeliveryWorker"' in SOURCE, "Legacy mapping")
    require("Migration(1, 2)" in SOURCE, "Room migration")
    return APP


def manifests():
    direct = permissions(ET.parse(MANIFEST).getroot())
    expected = PERMISSIONS - {APP + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
                              "android.permission.WAKE_LOCK", "android.permission.RECEIVE_BOOT_COMPLETED"}
    require(direct == expected, "Direct permissions")
    for abi in ABIS:
        path = Path("app/build/intermediates/merged_manifests/debug/processDebugManifest", abi, "AndroidManifest.xml")
        require(permissions(ET.parse(path).getroot()) == PERMISSIONS, "Merged permissions " + abi)
        text = path.read_text()
        require("SystemForegroundService" not in text and "androidx.work.WorkManagerInitializer" not in text
                and "androidx.startup.InitializationProvider" in text, "WorkManager startup")
    return sorted(PERMISSIONS)


def hygiene():
    tracked = tracked_files()
    require(not any(p.startswith((".aistudio/", "public/assets/aistudio/")) or p == "metadata.json"
                    or p.endswith((".keystore", ".jks", ".p12")) for p in tracked), "Repository assets")
    require(not list(Path(".").glob("debug.keystore*")), "Root keystore")
    for value in ("includeInBundle = false", "includeInApk = false", "enableV1Signing = false",
                  "enableV2Signing = true", "enableV3Signing = true", "dependsOn(verifyReleaseSigningSecrets)"):
        require(value in GRADLE, value)
    require(not re.search("debugKeystore|debug[.]keystore|androiddebugkey", GRADLE, re.I), "Fallback")
    return "Strict production signing"


def implementation():
    require(not FORBIDDEN.search(SOURCE + GRADLE) and not re.search(
        r"showSessionFromSession|VMRuntime|setHiddenApiExemptions|android\.os\.ServiceManager|sun\.misc\.Unsafe|ANDROID_VR", SOURCE),
        "Prohibited source")
    deps = command("dependencies")
    verify_dependencies(deps)
    groups = set(re.findall(r"[+\\]--- (\S+?):", deps))
    for group in groups:
        require(group.startswith("androidx.") or group in {"com.google.guava", "com.squareup.okhttp3",
                "com.squareup.okio", "org.jetbrains", "org.jetbrains.kotlin", "org.jetbrains.kotlinx",
                "org.jspecify"}, "Unreviewed dependency " + group)
    worker = "\n".join(p.read_text(encoding="utf-8") for p in Path("relay-worker/src").rglob("*.ts"))
    require("upload_audio" not in worker and "upload_document" in worker, "Chat action")
    for abi, path in debug_apks().items():
        verify_archive(path, abi)
    return sorted(groups)


def ascii_files():
    files = list(Path("app/src").rglob("*.kt"))
    require(files and all(p.read_bytes().isascii() for p in files), "Kotlin encoding")
    return len(files)


def native():
    data = read(LOGS / "distribution.json")
    require(data["head"] == HEAD, "Native evidence revision")
    fresh(LOGS / "distribution.json", "distribution")
    command("distribution")
    for name in ("actionlint", "fdroid", "patch", "apply", "obtainium", "tag_policy"):
        result = data["checks"][name]
        require(result["command"] and result["exit_code"] == 0, name)
    require(len(data["hashes"]) == 6 and all(digest(Path(k)) == v for k, v in data["hashes"].items()), "Metadata changed")


def workflow_policy():
    ci, release = yaml(CI), yaml(RELEASE)
    require(ci["on"] == {"push": {"branches": ["main", "master", "phase3"]},
                         "pull_request": {"branches": ["main", "master"]}, "workflow_dispatch": {}}, "CI trigger")
    require(ci["permissions"] == {"contents": "read"} and set(ci["jobs"]) == {"android-ci", "worker-and-contracts"},
            "CI permissions or checks")
    worker_steps = ci["jobs"]["worker-and-contracts"]["steps"]
    require(any(s.get("working-directory") == "relay-worker" and
                s.get("run") == "npm ci\nnpx tsc --noEmit\nnpm test" for s in worker_steps), "Worker checks")
    require(any(s.get("run") == "python3 scripts/verify_distribution.py contracts" for s in worker_steps), "Contracts")
    require(":app:verifyReleaseSigningSecrets" in CI.read_text() and "signing_failure(" in CI.read_text(), "D4")
    triggers = release["on"]
    require(set(triggers) == {"push", "workflow_dispatch"} and triggers["push"] == {"tags": ["v*.*.*"]}
            and triggers["workflow_dispatch"]["inputs"]["tag_name"]["required"] == "true", "Release trigger")
    require(release["permissions"] == {"contents": "write"} and release["jobs"]["release"]["permissions"] ==
            {"contents": "write", "attestations": "write", "id-token": "write"}, "Permissions")
    for doc, job in [(ci, "android-ci"), (release, "release")]:
        steps = doc["jobs"][job]["steps"]
        require(any(s.get("run") == "python scripts/verify_phase3.py" for s in steps), "Cold gates")
    require("secrets." not in CI.read_text() and "assembleRelease" not in CI.read_text(), "CI signing")
    runs = [s.get("run", s.get("uses","")) for s in steps]
    indices = [next(i for i, step in enumerate(runs) if token in step) for token in (
        "--check-tag-only", "verify_phase3.py", "collectReleaseApks", "sha256sum --strict",
        "actions/attest-build-provenance@v2", "gh release create")]
    require(indices == sorted(set(indices)) and "--verify-tag" in runs[indices[-1]], "Release order")
    keys = {"KEYSTORE_BASE64", "STORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD"}
    presence = {k: "${{ secrets." + k + " != '' }}" for k in keys}
    require(steps[0]["env"] == {**presence, "CATCH_CERT_SHA256": "${{ vars.CATCH_CERT_SHA256 }}"}
            and 'exit "$missing"' in runs[0], "Signing preflight")
    require(steps[indices[2]]["env"] == {k: "${{ secrets." + k + " }}" for k in keys}, "Signing credentials")
    require(all("secrets." not in str(s) for i, s in enumerate(steps) if i != indices[2] and i != 0)
            and "secrets." not in runs[0], "Secret scope")
    require("gh release upload" in runs[indices[-1]] and "--clobber" in runs[indices[-1]], "Release update")
    return indices


def workflows():
    indices = workflow_policy()
    native()
    return indices


def metadata():
    native()
    obtainium()
    data = yaml(Path("metadata", APP + ".yml"))
    build, = data["Builds"]
    require(build["versionCode"] == data["CurrentVersionCode"] == "200" and
            build["versionName"] == data["CurrentVersion"] == "2.0.0" and build["commit"] == "v2.0.0" and
            build["patch"] == ["unsigned.patch"] and build["gradle"] == ["yes"] and data["License"] == "MIT", "Recipe")
    root = Path("fastlane/metadata/android/en-US")
    for name in ("title", "short_description", "full_description", "changelogs/200"):
        value = (root / (name + ".txt")).read_text(encoding="utf-8").strip()
        limit = {"title": 30, "short_description": 80, "full_description": 4000, "changelogs/200": 500}[name]
        require(0 < len(value) <= limit and (name != "title" or value == "Catch"), name)
    return "Native lint, isolated patch, Obtainium v2 structure and filter"

def command(key):
    data = read(LOGS / "verification_commands.json")
    run = data["runs"][key]
    require(run["head"] == data["head"] == HEAD, "Wrong revision " + key)
    require(datetime.fromisoformat(data["started"]) <= datetime.fromisoformat(run["start"]) <=
            datetime.fromisoformat(run["end"]) <= datetime.now(timezone.utc), "Command time")
    if key in GATES:
        require(run["command"] == GATES[key], "Wrong invocation " + key)
    path = LOGS / run["log"]
    require(path.parent == LOGS and digest(path) == run["sha256"], "Log digest " + key)
    text = path.read_text(encoding="utf-8", errors="replace")
    if key == "negative":
        require(run["exit_code"] != 0 and signing_failure(text), "Negative signing")
    else:
        require(run["exit_code"] == 0, key + " failed")
    if key in ("android", "assemble"):
        require("BUILD SUCCESSFUL" in text and not re.search(r"^> Task .* FROM-CACHE", text, re.M), "Cold build")
    return text


def fresh(name, key="android"):
    run = read(LOGS / "verification_commands.json")["runs"][key]
    require(datetime.fromisoformat(run["start"]).timestamp() <= name.stat().st_mtime <=
            datetime.fromisoformat(run["end"]).timestamp()+2, "Stale " + str(name))


def tests():
    command("android")
    command("negative")
    total = 0
    methods = set()
    for path in Path("app/build/test-results/testDebugUnitTest").glob("TEST-*.xml"):
        fresh(path)
        root = ET.parse(path).getroot()
        count = int(root.attrib["tests"])
        require(count > 0 and count == len(root.findall("testcase")) and
                all(int(root.attrib[k]) == 0 for k in ("failures","errors","skipped")), path.name)
        for test in root.findall("testcase"):
            require(not any(test.find(k) is not None for k in ("failure","error","skipped")), "Invalid test")
            methods.add((test.attrib["classname"], test.attrib["name"]))
        total += count
    expected = sum(len(re.findall(r"(?m)^\s*@Test\b", path.read_text()))
                   for path in Path("app/src/test").rglob("*.kt"))
    require(total == len(methods) == expected and total >= 115, "Missing or duplicate tests")
    require(any(m.startswith("TC-P2-37") for _,m in methods), "Atomic pairing test")
    for name in ("cancelWhileTelegramEnqueueIsSuspended","layoutGrid","pickerAndQueue","progressAndFeedback","thousandRows","wizardVariants",
                 "lifecycleAndSettings","swipeSearchAndContext","systemMatrix"):
        require(any(m == name and c.startswith(APP + ".Phase3") for c,m in methods), "Missing " + name)
    return total


def debug_apks():
    root = Path("app/build/outputs/apk/debug")
    data = read(root / "output-metadata.json")
    require(data["applicationId"] == APP and data["variantName"] == "debug", "Wrong variant")
    outputs = {}
    for entry in data["elements"]:
        abi = entry["filters"][0]["value"] if entry["filters"] else "universal"
        require(abi not in outputs and entry["filters"] == ([] if abi == "universal" else
                [{"filterType":"ABI","value":abi}]), "Ambiguous ABI")
        require(entry["versionCode"] == 200 and entry["versionName"] == "2.0.0" and
                entry["outputFile"] == f"app-{abi}-debug.apk", "Wrong APK name or version")
        outputs[abi] = root / entry["outputFile"]
    require(set(outputs) == set(ABIS) and set(outputs.values()) == set(root.glob("*.apk")), "Exact debug ABI set")
    return outputs


def apks():
    command("assemble")
    values = {}
    for abi,path in debug_apks().items():
        fresh(path, "assemble")
        values[abi] = digest(path)
    require(len(set(values.values())) == 5, "Identical ABI files")
    return values


def worker():
    for key in ("install","types","shell","powershell","smoke_syntax"):
        command(key)
    text = re.sub(r"\x1b\[[0-9;]*m", "", command("worker"))
    require(re.search(r"Tests\s+9 passed \(9\)", text), "Worker suite")
    for suffix in ("ps1","sh"):
        source = Path("relay-worker/scripts/deploy_and_setup." + suffix).read_text(encoding="utf-8")
        require(re.search(r'allowed_updates"?\s*[:=]\s*(?:@\("message"\)|\["message"\])',source) and
                re.search(r'drop_pending_updates"?\s*[:=]\s*\$?true', source, re.I), "Webhook policy")
    return 9


def matrix(name):
    command("android")
    doc = read(LOGS / name)
    run = read(LOGS / "verification_commands.json")["runs"]["android"]
    stamp = datetime.fromisoformat(doc["timestamp"])
    require(stamp <= datetime.now(timezone.utc), "Future matrix")
    require(doc["head"] == HEAD and doc["failed"] == 0 and stamp >=
            datetime.fromisoformat(run["start"]), "Stale or failed matrix")
    return doc


def system():
    data = matrix("matrix_a_system_stress.json")
    vectors = data["vectors"]
    require(len({v["id"] for v in vectors}) == data["executed"] == data["generated"] == data["passed"] ==
            len(vectors) >= 1224 and data["baseline"] == BASE and not data["defects"], "Vector identity")
    require(all(v["passed"] is True and v["reached"] and type(v["assertions"]) is int and v["assertions"] > 0
                for v in vectors), "Incomplete execution")
    require(sum(v["assertions"] for v in vectors) == data["assertions"] >= 10212, "Measured assertions")
    for i,(size,minimum) in enumerate([(264,2112),(300,3000),(200,1600),(200,1600),(200,1600),(60,300)],1):
        group = data["groups"][f"A{i}"]
        rows = [v for v in vectors if v["id"].startswith(f"A{i}-")]
        require(len(rows) == group["executed"] >= size and group["duration_ms"] > 0 and
                sum(v["assertions"] for v in rows) == group["assertions"] >= minimum, f"A{i}")
    return data["groups"]


def ui():
    data = matrix("matrix_b_ui_audit.json")
    require(set(data["cases"]) == {f"TC-UI-{n:02}" for n in range(1,41)} and data["passed"] == 40, "UI IDs")
    ledger = data["extracted_ui_bugs_and_fixes"]
    require(ledger == read("scripts/phase3_defects.json")["ui"], "UI ledger mismatch")
    for issue in ledger:
        require(issue["status"] == "fixed" and all(issue[k] for k in ("severity", "configuration", "root_cause",
                "baseline_location", "reproduction", "fix_commit")), "Unresolved defect")
        require(output("git", "merge-base", issue["fix_commit"], HEAD) == issue["fix_commit"], "Fix outside HEAD")
    grid = data["observations"]
    dims = {(r["width"],round(r["scale"],3),r["dark"],r["profile"],r["expanded"]) for r in grid}
    require(len(grid) == 256 and dims == set(itertools.product([320,360,411,800],[1,1.3,1.5,2],
            [False,True],range(4),[False,True])), "Layout coverage")
    for row in grid:
        require(row["text_contrast"] >= 4.5 and row["icon_contrast"] >= 3 and row["title_width"] > 0 and
                all(row[k] for k in ("card","action","title","header")) and
                (not row["expanded"] or row["telegram"] and row["local"]), "Layout evidence")
    return dict(cases=40, observations=len(grid))

def score(baseline):
    def source(path):
        return output("git", "show", BASE + ":" + path) if baseline else Path(path).read_text(encoding="utf-8")
    manifest = ET.fromstring(source(MANIFEST.as_posix()))
    permissions_used = permissions(manifest)
    access = any(s.get(ANDROID + "permission") == "android.permission.BIND_ACCESSIBILITY_SERVICE"
                 for s in manifest.iter("service"))
    def has(name):
        return "android.permission." + name in permissions_used
    install, internet = has("REQUEST_INSTALL_PACKAGES"), has("INTERNET")
    points = 12*access + 10*install + 3*has("REQUEST_IGNORE_BATTERY_OPTIMIZATIONS") + 2*has("FOREGROUND_SERVICE") + 3*internet
    multiplier = (1.35 if internet else 1.15) if access and install else 1
    permissions_score = min(35, round(points * multiplier))
    code = SOURCE
    if baseline:
        files = output("git", "ls-tree", "-r", "--name-only", BASE, "app/src/main/java").splitlines()
        code = "\n".join(source(f) for f in files if f.endswith(".kt"))
    dex = 18 * bool(re.search("showSessionFromSession|c2hvd1Nlc3Npb25Gcm9tU2Vzc2lvbg|ServiceManager",code))
    dex += 14 * bool(re.search(r"VMRuntime|sun\.misc\.Unsafe|setHiddenApiExemptions",code))
    build = source("app/build.gradle.kts")
    metadata_score = (14 * ("storeFile = debugKeystoreFile" in build) + 6 * ('namespace = "com.example"' in build)
                      + 3 * ("actions/attest-build-provenance@" not in source(RELEASE.as_posix()))
                      + int("useLegacyPackaging = true" in build))
    return dict(dex=dex, manifest=permissions_score, signing=metadata_score, total=dex+permissions_score+metadata_score)


def hygiene_score():
    scores = dict(baseline=score(True), candidate=score(False), basis="Phase 0 source heuristic, no Google verdict")
    require(scores["candidate"]["total"] <= 19 and all(x["pass"] for x in RESULTS.values()), "Score or open gates")
    return scores


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    for number, gate in enumerate((namespace, manifests, hygiene, implementation, schema, ascii_files, workflows,
                                   metadata, tests, apks, worker, system, ui, hygiene_score), 1):
        try:
            info = gate()
            result = {"pass": True, "evidence": info}
        except Exception as exc:
            result = {"pass": False, "error": str(exc)}
        RESULTS[str(number)] = dict(name=gate.__name__, **result)
        print(number, gate.__name__, result.get("error","PASS"))
    passed = sum(r["pass"] for r in RESULTS.values())
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(dict(timestamp=datetime.now(timezone.utc).isoformat(), head=HEAD,
                                           baseline=BASE, gates=RESULTS, passed=passed), indent=2))
    raise SystemExit(0 if passed == 14 else 1)


if __name__ == "__main__":
    main()
