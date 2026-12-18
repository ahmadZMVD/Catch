"""Check a release candidate before attestation. Never reads signing secrets."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET
from zipfile import ZipFile

APP = "io.github.ahmadzmvd.catchapp"
ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64", "x86", "universal")
LIBS = {"libandroidx.graphics.path.so", "libdatastore_shared_counter.so"}
PERMISSIONS = {"android.permission." + name for name in (
    "ACCESS_NETWORK_STATE", "INTERNET", "POST_NOTIFICATIONS", "VIBRATE",
    "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", "WAKE_LOCK", "RECEIVE_BOOT_COMPLETED"
)} | {APP + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"}
ANDROID = "{http://schemas.android.com/apk/res/android}"
FORBIDDEN = re.compile(r"shizuku|ffmpeg|newpipe|yt[-_]?dlp|hiddenapi[-_]?bypass|libav(codec|format)", re.I)
HIDDEN = re.compile(
    r"L(?:dalvik/system/VMRuntime|android/os/ServiceManager|com/android/internal/app/IVoiceInteraction\w*"
    r"|android/app/IActivity(?:Task)?Manager|android/content/pm/IPackageInstaller|sun/misc/Unsafe"
    r"|jdk/internal/misc/Unsafe);|setHiddenApiExemptions|showSessionFromSession"
)
LOGS = Path("artifacts/phase3_logs")


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def output(*args):
    return subprocess.check_output(args, encoding="utf-8", errors="strict").strip()


def verify_tag(tag):
    n = r"(?:0|[1-9][0-9]*)"
    require(re.fullmatch(fr"v{n}\.{n}\.{n}", tag), "Expected vMAJOR.MINOR.PATCH")
    app = Path("app/build.gradle.kts").read_text(encoding="utf-8")
    require(re.findall(r'(?m)^\s*versionName\s*=\s*"([^"]+)"', app) == [tag[1:]], "Version mismatch")
    code, = re.findall(r"(?m)^\s*versionCode\s*=\s*(\d+)", app)
    commit = output("git", "rev-parse", "--verify", f"refs/tags/{tag}^{{commit}}")
    require(commit == output("git", "rev-parse", "HEAD"), "Tag differs from HEAD")
    require(commit == os.getenv("GITHUB_SHA", commit), "Tag differs from trigger")
    return code


def verify_signer(report, expected):
    require(re.fullmatch("[0-9a-f]{64}", expected), "Set CATCH_CERT_SHA256 to the trusted release fingerprint")
    for version, value in [(1, "false"), (2, "true"), (3, "true")]:
        require(re.search(fr"^Verified using v{version} scheme .*: {value}$", report, re.M), f"Signature v{version}")
    digests = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]+)$", report, re.M)
    require(digests == [expected], "Unexpected signing certificate or signer count")
    require("android debug" not in report.lower(), "Debug signer")


def verify_manifest(xml, tag, code):
    root = ET.fromstring(xml)
    require(root.get("package") == APP and root.get(ANDROID + "versionName") == tag[1:]
            and root.get(ANDROID + "versionCode") == code, "Wrong release identity")
    sdk = root.find("uses-sdk")
    require(sdk is not None and sdk.get(ANDROID + "minSdkVersion") == "28"
            and sdk.get(ANDROID + "targetSdkVersion") == "36", "SDK mismatch")
    declared = {p.get(ANDROID + "name") for p in root if p.tag.startswith("uses-permission")}
    require(declared == PERMISSIONS, f"Unexpected permissions: {declared ^ PERMISSIONS}")
    app = root.find("application")
    require(app is not None and app.get(ANDROID + "debuggable", "false") == "false"
            and app.get(ANDROID + "testOnly", "false") == "false", "Debug or test manifest")
    require(not any(node.get(ANDROID + "name") in {
        "androidx.work.impl.foreground.SystemForegroundService", "androidx.work.WorkManagerInitializer"
    } for node in app.iter()), "Unexpected WorkManager component")
    for component, permission in [("GoogleMusicAccessibilityService", "BIND_ACCESSIBILITY_SERVICE"),
                                  ("SongCatchTileService", "BIND_QUICK_SETTINGS_TILE")]:
        service, = [s for s in app.findall("service") if s.get(ANDROID + "name") == APP + ".service." + component]
        require(service.get(ANDROID + "permission") == "android.permission." + permission
                and service.get(ANDROID + "exported") == "true", "Service permission mismatch")


def verify_archive(apk, abi):
    with ZipFile(apk) as z:
        names = z.namelist()
        require(len(names) == len(set(names)), "Duplicate ZIP entry")
        expected = {f"lib/{a}/{lib}" for a in (ABIS[:-1] if abi == "universal" else [abi]) for lib in LIBS}
        native = {n for n in names if n.startswith("lib/") or n.endswith(".so")}
        require(native == expected, f"Native payload mismatch: {native ^ expected}")
        require(not any(FORBIDDEN.search(n) for n in names), "Forbidden payload")
        for font in ("JetBrainsMono", "PlusJakartaSans"):
            name = f"assets/licenses/{font}-OFL.txt"
            require(z.read(name) == Path("app/src/main", name).read_bytes(), "Missing font license")
        dex = sorted(n for n in names if n.endswith(".dex"))
        require(dex and all(re.fullmatch(r"classes[0-9]*\.dex", n) for n in dex), "Unexpected DEX layout")
        return tuple(hashlib.sha256(z.read(n)).hexdigest() for n in dex)


def verify_disassembly(lines, app_classes):
    """Read SDK dexdump -d class definitions and actual instruction references."""
    ours = False
    found = set()
    for line in lines:
        if "Class descriptor" in line:
            match = re.match(r"\s*Class descriptor\s*:\s*'L([^;]+);'", line)
            require(match, "Malformed dexdump class descriptor")
            name = match[1].replace("/", ".")
            require(not name.startswith("com.example.") and not FORBIDDEN.search(name), f"Forbidden class {name}")
            ours = name.startswith(APP + ".") or name in app_classes
            if ours:
                found.add(name)
        elif ours and HIDDEN.search(line):
            raise ValueError(f"Forbidden framework reference: {line.strip()}")
    require(APP + ".MainActivity" in found and APP + ".service.GoogleMusicAccessibilityService" in found,
            "Missing application classes or incomplete disassembly")
    return len(found)


def verify_dex(apk, dexdump):
    mapping = Path("app/build/outputs/mapping/release/mapping.txt").read_text(encoding="utf-8")
    classes = set(re.findall(r"(?m)^" + re.escape(APP) + r"\.\S+ -> (\S+):$", mapping))
    require(classes, "Missing app classes in R8 mapping")
    with subprocess.Popen([dexdump, "-d", apk], stdout=subprocess.PIPE, encoding="utf-8", errors="replace") as proc:
        try:
            count = verify_disassembly(proc.stdout, classes)
        except Exception:
            proc.kill()
            raise
        require(proc.wait() == 0, "DEX disassembly failed")
    return count


def verify_dependencies(text):
    require("releaseRuntimeClasspath" in text and "androidx.room:room-runtime" in text
            and "com.squareup.okhttp3:okhttp" in text and "BUILD SUCCESSFUL" in text,
            "Missing resolved release dependency report")
    require("FAILED" not in text and not FORBIDDEN.search(text), "Unresolved or forbidden runtime dependency")


def digest(file):
    with file.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def obtainium_filter():
    export = Path("obtainium/obtainium_catch_config.json")
    require(export.read_bytes() == Path("docs", export.name).read_bytes(), "Obtainium export mismatch")
    app, = json.loads(export.read_text(encoding="utf-8"))["apps"]
    require(app["id"] == APP, "Wrong Obtainium package")
    return re.compile(json.loads(app["additionalSettings"])["apkFilterRegEx"])


def verify_outputs(tag, code):
    src = Path("app/build/outputs/apk/release")
    data = json.loads((src / "output-metadata.json").read_text(encoding="utf-8"))
    require(data["applicationId"] == APP and data["variantName"] == "release", "Wrong metadata variant")
    outputs = {}
    hashes = {}
    dist = Path("dist")
    pattern = obtainium_filter()
    for entry in data["elements"]:
        filters = entry["filters"]
        abi = filters[0]["value"] if filters else "universal"
        expected = [] if abi == "universal" else [{"filterType": "ABI", "value": abi}]
        require(abi in ABIS and abi not in outputs and filters == expected, "Invalid ABI metadata")
        require(entry["versionName"] == tag[1:] and str(entry["versionCode"]) == code, "Wrong output version")
        source = src / entry["outputFile"]
        apk = dist / f"Catch-{tag}-{abi}.apk"
        require(source.parent == src and source.suffix == ".apk" and not source.is_symlink()
                and not apk.is_symlink(), "Unexpected APK path")
        require(pattern.fullmatch(apk.name) and apk.stat().st_size > 0, "Empty or unrecognized APK")
        hashes[abi] = digest(apk)
        require(hashes[abi] == digest(source), f"{abi} differs from Gradle output")
        outputs[abi] = apk
    require(set(outputs) == set(ABIS) and len(set(hashes.values())) == 5, "Expected five distinct ABI builds")
    sums = dist / "SHA256SUMS.txt"
    require(not sums.is_symlink() and set(dist.iterdir()) == set(outputs.values()) | {sums}, "Unexpected assets")
    expected = [f"{hashes[a]}  {outputs[a].name}" for a in ABIS]
    require(sums.read_text(encoding="ascii").splitlines() == expected, "Checksum list differs")
    return outputs


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--tag", required=True)
    parser.add_argument("--check-tag-only", action="store_true")
    args = parser.parse_args()
    code = verify_tag(args.tag)
    if args.check_tag_only:
        return
    sdk = Path(os.environ["ANDROID_HOME"])
    tools = sdk / "build-tools/36.0.0"
    suffix = ".bat" if os.name == "nt" else ""
    cert = os.environ["CATCH_CERT_SHA256"].replace(":", "").lower()
    verify_dependencies((LOGS / "runtime_dependencies.log").read_text(encoding="utf-8"))
    inspected = {}
    for abi, apk in verify_outputs(args.tag, code).items():
        output(tools / ("apksigner" + suffix), "verify", apk)
        signer = output(tools / ("apksigner" + suffix), "verify", "--verbose", "--print-certs",
                        "--min-sdk-version", "24", apk)
        verify_signer(signer, cert)
        xml = output(sdk / "cmdline-tools/latest/bin" / ("apkanalyzer" + suffix), "manifest", "print", apk)
        verify_manifest(xml, args.tag, code)
        dex = verify_archive(apk, abi)
        if dex not in inspected:
            inspected[dex] = verify_dex(apk, tools / ("dexdump.exe" if os.name == "nt" else "dexdump"))
        print(f"{apk.name}: sha256={digest(apk)} cert={cert} app_classes={inspected[dex]}")


if __name__ == "__main__":
    main()
