# Contributing to Catch

Use a full Git clone and a short branch such as `fix/relay-timeout` from the default branch. Keep each commit focused and use a subject such as `fix(relay): handle an expired pairing`. Send a pull request to `master` or `main`. Preserve Phase 3 history so the evidence audit can resolve the baseline and regression commits. Use [private reporting](SECURITY.md) for vulnerabilities.

## Environment

Set `JAVA_HOME` to Temurin JDK 21 and put its `bin` directory on PATH. Set `ANDROID_HOME` to an SDK with the latest command-line tools. Use the checked-in Gradle 9.3.1 wrapper, Node 22.22.0 with npm, Python 3.11 or 3.12, Git, Bash and PowerShell 7 (`pwsh`). The wrapper and signing controls are part of the build. No production credentials are needed.

From the repository root in Bash, review the licenses interactively and install the required packages.

```bash
set -euo pipefail
export ANDROID_SDK_ROOT="$ANDROID_HOME"
sdkmanager="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
"$sdkmanager" --licenses
"$sdkmanager" "platform-tools" "build-tools;36.0.0" "platforms;android-36" "platforms;android-36.1"
java -version
node --version
```

## Focused checks

Matrix A reads the release runtime dependency report during unit tests. Keep the command order and use UTF-8 output. On Windows, use Git Bash with `./gradlew.bat` in place of `./gradlew`.

```bash
set -euo pipefail
mkdir -p artifacts/phase3_logs
./gradlew :app:dependencies --configuration releaseRuntimeClasspath --no-daemon > artifacts/phase3_logs/runtime_dependencies.log
./gradlew :app:testDebugUnitTest --no-daemon --stacktrace
./gradlew :app:assembleDebug --no-daemon
(cd relay-worker && npm ci && npx tsc --noEmit && npm test)
python3 scripts/verify_distribution.py contracts
```

For the complete 14-gate audit, use a clean commit and Python 3.11 in a virtual environment. Install Go, make its binary directory available, and use the following commands. The Python scripts use the standard library and call the native validators separately.

```bash
go install github.com/rhysd/actionlint/cmd/actionlint@v1.7.9
export PATH="$(go env GOPATH)/bin:$PATH"
python -m pip install fdroidserver==2.4.6
python scripts/verify_phase3.py
```

Review `artifacts/phase3_logs/phase3_static_audit.json`. The runner checks the exact unsigned release failure, both test matrices and five ABI outputs. Keep Kotlin ASCII, preserve Room and wire hashes, and review any permission changes. Never include signing keys, local settings, relay secrets, dependencies or generated outputs in a commit. A local engineering pass leaves the [production review](docs/PLAY_PROTECT_AND_RELEASE_RUNBOOK.md) open.
