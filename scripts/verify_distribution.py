"""Offline policy and native metadata checks. Never creates a tag or signs an APK."""
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from datetime import datetime, timezone
from pathlib import Path
from unittest.mock import patch

import verify_release as release
from verify_release import ABIS, APP, LOGS, digest, output, require

TOOLS = Path("artifacts/distribution-tools")
META = Path("metadata")
WORKFLOWS = [".github/workflows/ci.yml", ".github/workflows/release.yml"]


def obtainium():
    # Obtainium apps_provider_import_export.dart and app.dart at 9f0bb2c82a4d91361f5c2f709a3f730cd9d39629.
    data = json.loads(Path("docs/obtainium_catch_config.json").read_text())
    require(data["schemaVersion"] == 2 and data["settings"] is None, "Unexpected export format")
    datetime.fromisoformat(data["exportedAt"])
    app, = data["apps"]
    require(app["id"] == APP and app["name"] == "Catch" and app["author"] == "ahmadZMVD"
            and app["url"] == "https://github.com/ahmadZMVD/Catch", "Wrong GitHub source")
    for field in ("apkUrls", "otherAssetUrls"):
        require(json.loads(app[field]) == [], "Unexpected cached assets")
    options = json.loads(app["additionalSettings"])
    require(options["autoApkFilterByArch"] is True and all(options[k] is False for k in
            ("includePrereleases", "includeDrafts", "trackOnly", "invertAPKFilter")), "Unsafe filters")
    check = re.compile(options["apkFilterRegEx"]).search
    for abi in ABIS:
        require(check(f"Catch-v2.0.0-{abi}.apk"), abi)
    for other in ("Catch-v2.0.0-x86.apk.zip", "Catch-v2.0.0-debug.apk", "other-v2.0.0-x86.apk", "SHA256SUMS.txt"):
        require(not check(other), other)


def tag_policy():
    with patch.object(release, "output", return_value="a" * 40), patch.dict(os.environ, GITHUB_SHA="a" * 40):
        require(release.verify_tag("v2.0.0") == "200", "Version")
        for tag in ["v2.0.1", "2.0.0", "v2.0.0-alpha", "v02.0.0", "v2.0.0\n"]:
            try:
                release.verify_tag(tag)
            except ValueError:
                continue
            raise ValueError("Accepted invalid tag")
    cert = "a" * 64
    sample = "\n".join(f"Verified using v{i} scheme (simulation): {flag}"
                       for i, flag in enumerate(["false", "true", "true"], 1))
    sample += "\nSigner #1 certificate SHA-256 digest: " + cert
    release.verify_signer(sample, cert)
    for wrong in (sample.replace("true", "false"), sample.replace(cert, "b" * 64), sample + "\nAndroid Debug"):
        try:
            release.verify_signer(wrong, cert)
        except ValueError:
            continue
        raise ValueError("Invalid signer simulation accepted")


def native(name, fallback):
    path = TOOLS / fallback
    return str(path.resolve()) if path.exists() else shutil.which(name) or name


def main():
    LOGS.mkdir(parents=True, exist_ok=True)
    results = {}

    def run(label, cmd, cwd=None):
        proc = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, errors="replace")
        results[label] = dict(command=cmd, exit_code=proc.returncode, output=proc.stdout + proc.stderr)
        print(label, proc.returncode, proc.stdout, proc.stderr)
        proc.check_returncode()

    run("actionlint", [native("actionlint", "actionlint.exe"), *WORKFLOWS])
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        shutil.copytree(META, root / "metadata")
        (root / "config").mkdir()
        # Keys from fdroidserver 2.4.6 tests/config/categories.yml and fdroiddata antiFeatures.yml.
        # Lint needs the vocabulary, not repository graphics or translations.
        for kind, names in {
            "categories": ["Time", "Development", "GuardianProject", "Multimedia", "Phone & SMS", "Security", "System"],
            "antiFeatures": "Ads DisabledAlgorithm KnownVuln NoSourceSince NonFreeAdd NonFreeAssets NonFreeDep NonFreeNet Tracking TetheredNet".split()
        }.items():
            (root / "config" / (kind + ".yml")).write_text("".join(f"{n}:\n  name: {n}\n" for n in names))
        run("fdroid", [native("fdroid", "fdroid-env/Scripts/fdroid.exe"), "lint", APP], root)
        (root / "app").mkdir()
        gradle = Path("app/build.gradle.kts")
        shutil.copyfile(gradle, root / gradle)
        recipe = str(META / APP / "unsigned.patch")
        run("patch", ["git", "apply", "--check", recipe], root)
        run("apply", ["git", "apply", recipe], root)
        patched = (root / gradle).read_text()
        require(not re.search("signingConfig|verifyReleaseSigningSecrets|productionKey|splits", patched)
                and "isMinifyEnabled = true" in patched and "verifyReleaseSigningSecrets" in gradle.read_text(),
                "Signing isolation")
    for label in ("obtainium", "tag_policy"):
        run(label, [sys.executable, __file__, label])
    files = [Path(p) for p in WORKFLOWS] + [META / (APP + ".yml"), META / APP / "unsigned.patch",
                                             Path("docs/obtainium_catch_config.json")]
    record = dict(head=output("git", "rev-parse", "HEAD"), timestamp=datetime.now(timezone.utc).isoformat(),
                  checks=results, hashes={p.as_posix(): digest(p) for p in files})
    (LOGS / "distribution.json").write_text(json.dumps(record, indent=2))


if __name__ == "__main__":
    if len(sys.argv) > 1:
        {"obtainium": obtainium, "tag_policy": tag_policy}[sys.argv[1]]()
    else:
        main()
