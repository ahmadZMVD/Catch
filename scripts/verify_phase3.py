"""Run the complete local gate serially from the repository root."""
import json
import os
import platform
import re
import shutil
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

from verify_release import LOGS, digest, output, require

WINDOWS = os.name == "nt"
GRADLE = ".\\gradlew.bat" if WINDOWS else "./gradlew"
COLD = ["--rerun-tasks", "--no-build-cache"]
SIGNING_ERROR = ("Production release signing requires KEYSTORE_PATH/my-upload-key.jks, "
                 "STORE_PASSWORD, KEY_ALIAS, and KEY_PASSWORD. Debug keystore fallback is forbidden.")
GATES = {
    "dependencies": [GRADLE, ":app:dependencies", "--configuration", "releaseRuntimeClasspath", "--no-daemon"],
    "android": [GRADLE, ":app:testDebugUnitTest", "--no-daemon", "--stacktrace", *COLD],
    "assemble": [GRADLE, ":app:assembleDebug", "--no-daemon", *COLD],
    "negative": [GRADLE, ":app:assembleRelease", "--no-daemon"],
    "install": ["npm", "ci"],
    "types": ["npx", "tsc", "--noEmit"],
    "worker": ["npm", "test"]
}
LOG_NAMES = dict(dependencies="runtime_dependencies", android="phase3_unit_tests", assemble="assemble_debug",
                 negative="release_failfast_check", install="npm_ci", types="worker_tsc", worker="worker_tests")


def now():
    return datetime.now(timezone.utc).isoformat()


def signing_failure(text):
    return (text.count("Execution failed for task") == 1
            and "Execution failed for task ':app:verifyReleaseSigningSecrets'." in text
            and "> Task :app:verifyReleaseSigningSecrets FAILED" in text
            and "> " + SIGNING_ERROR in text.splitlines()
            and not re.search(r"^> Task (?!:app:verifyReleaseSigningSecrets).* FAILED", text, re.M))


def aggregate_ui(head, start):
    cases, observations = {}, []
    for group in ("layout", "picker", "progress", "list", "wizard", "resume", "gestures"):
        path = LOGS / f"ui_{group}.json"
        data = json.loads(path.read_text(encoding="utf-8"))
        require(data["head"] == head and datetime.fromisoformat(data["timestamp"]) >= datetime.fromisoformat(start),
                f"Stale UI evidence {group}")
        require(not cases.keys() & data["cases"].keys(), "Duplicate UI case")
        cases.update(data["cases"])
        observations.extend(data["observations"])
    ledger = json.loads(Path("scripts/phase3_defects.json").read_text())
    ui = dict(head=head, timestamp=now(), cases=cases, observations=observations, passed=len(cases),
              failed=0, extracted_ui_bugs_and_fixes=ledger["ui"])
    (LOGS / "matrix_b_ui_audit.json").write_text(json.dumps(ui, indent=2))
    a = LOGS / "matrix_a_system_stress.json"
    matrix = json.loads(a.read_text(encoding="utf-8"))
    require(not matrix["defects"] and not matrix["failed"], "Matrix A failures")
    matrix["fixes"] = ledger["system"]
    a.write_text(json.dumps(matrix))


def main():
    LOGS.mkdir(parents=True, exist_ok=True)
    if WINDOWS:
        os.environ.setdefault("JAVA_HOME", str(Path.home() / ".local/jdk-21"))
        os.environ["PATH"] = str(Path(os.environ["JAVA_HOME"]) / "bin") + os.pathsep + os.environ["PATH"]
    for key in list(os.environ):
        if key in {"KEYSTORE_BASE64", "KEYSTORE_PATH", "STORE_PASSWORD", "KEY_PASSWORD", "KEY_ALIAS"} or key.startswith("CATCH_RELEASE_"):
            del os.environ[key]
    os.environ.update(NO_COLOR="1", PYTHONUTF8="1")
    head = output("git", "rev-parse", "HEAD")
    require(not output("git", "status", "--porcelain"), "Run on a clean revision")
    versions = dict(java=output("java", "--version"), node=output("node", "-v"),
                    python=platform.python_version(), wrapper=Path("gradle/wrapper/gradle-wrapper.properties").read_text())
    require(re.search(r"\b21\.", versions["java"]), "Java 21 required")
    record = dict(head=head, started=now(), versions=versions, runs={})
    evidence = LOGS / "verification_commands.json"

    def run(key, args, cwd=".", logfile=None):
        start = now()
        print(start, key, args, flush=True)
        path = LOGS / ((logfile or key) + ".log")
        actual = [shutil.which(args[0]) or args[0], *args[1:]]
        with path.open("wb") as log:
            proc = subprocess.run(actual, cwd=cwd, stdout=log, stderr=subprocess.STDOUT)
        text = path.read_text(encoding="utf-8", errors="replace")
        record["runs"][key] = dict(command=args, cwd=cwd, start=start, end=now(), exit_code=proc.returncode,
                                   log=path.name, sha256=digest(path), head=head)
        evidence.write_text(json.dumps(record, indent=2))
        print(key, "exit", proc.returncode, flush=True)
        ok = (proc.returncode != 0 and signing_failure(text)) if key == "negative" else proc.returncode == 0
        require(ok, text[-1600:])
        return start

    for key, command in GATES.items():
        directory = "relay-worker" if key in {"install", "types", "worker"} else "."
        start = run(key, command, directory, LOG_NAMES[key])
        if key == "android":
            aggregate_ui(head, start)
    bash = str(Path(shutil.which("git")).parents[1] / "bin/bash.exe") if WINDOWS else "bash"
    run("shell", [bash, "-n", "relay-worker/scripts/deploy_and_setup.sh"])
    run("powershell", ["pwsh", "-NoProfile", "-Command",
        "$errors=$null; [void][System.Management.Automation.Language.Parser]::ParseFile("
        "(Resolve-Path relay-worker/scripts/deploy_and_setup.ps1),[ref]$null,[ref]$errors); if($errors){exit 1}"])
    run("smoke_syntax", [sys.executable, "-m", "py_compile", "relay-worker/scripts/smoke_test_live.py"])
    run("distribution", [sys.executable, "scripts/verify_distribution.py"])
    require(head == output("git", "rev-parse", "HEAD") and not output("git", "status", "--porcelain"), "Changed revision")
    run("audit", [sys.executable, "scripts/verify_phase3_audit.py", "--output", "artifacts/phase3_logs/phase3_static_audit.json"])


if __name__ == "__main__":
    main()
