# Catch GitHub setup checklist

The release source is [ahmadZMVD/Catch](https://github.com/ahmadZMVD/Catch), package `io.github.ahmadzmvd.catchapp`, version 2.0.0, code 200. Use the full history. A folder upload omits the Git evidence required by Matrix A and the Phase 3 audit. Commands below are for the owner. Review the target before any push.

## 1. Prepare the repository

- [ ] Create an empty GitHub repository if needed. Leave automatic README, license and ignore-file initialization off. The repository already contains these files.
- [ ] In **Settings → Actions → General**, allow GitHub-owned actions and `gradle/actions/setup-gradle@v5` plus its dependencies. Set **Workflow permissions** to **Read repository contents and packages permissions**. Leave PR creation/approval by Actions off. Ensure organization rules permit the release job to request `contents: write`, `id-token: write` and `attestations: write`. CI needs only read access.
- [ ] Check [artifact attestation availability](https://docs.github.com/en/actions/how-tos/secure-your-work/use-artifact-attestations/use-artifact-attestations). Use a supported public repository or a plan supporting private attestations. Keep the provenance gate enabled.
- [ ] Enable Issues and [private vulnerability reporting](https://docs.github.com/en/code-security/security-advisories/working-with-repository-security-advisories/configuring-private-vulnerability-reporting-for-a-repository). Use **Settings → Rules → Rulesets** to restrict creation, updates and deletion of `v*` tags to authorized release maintainers. Limit write access and review workflow changes before merging.
- [ ] Use a repository permitting mutable assets if you require [replacement with --clobber](https://cli.github.com/manual/gh_release_upload). Replacing an asset deletes its prior copy before uploading. For an immutable published release, prepare a higher version instead.

## 2. Push the engineering branch and check CI

Use Bash or Git Bash at the repository root with Git and authenticated GitHub CLI. This example uses a new HTTPS origin. If an existing origin points elsewhere, stop and resolve it before continuing.

```bash
set -euo pipefail
git switch phase3
test -z "$(git status --porcelain)"
if ! git remote get-url origin >/dev/null 2>&1; then
  git remote add origin https://github.com/ahmadZMVD/Catch.git
fi
git remote get-url --push origin
test "$(git remote get-url --push origin)" = https://github.com/ahmadZMVD/Catch.git
git merge-base --is-ancestor 56223ad5f349bf2316c8edbcedeaf874fb291c2f HEAD
git push -u origin phase3
gh run list --repo ahmadZMVD/Catch --branch phase3 --workflow ci.yml --commit "$(git rev-parse HEAD)" --limit 1
```

Allow GitHub to register the run. Under **Actions → Android CI**, confirm the SHA and both green jobs `android-ci` and `worker-and-contracts`. Inspect JUnit XML and the five debug APKs. A branch push should produce no release. You can also watch the matching push run.

```bash
run=$(gh run list --repo ahmadZMVD/Catch --branch phase3 --event push --commit "$(git rev-parse HEAD)" --workflow ci.yml --limit 1 --json databaseId --jq '.[0].databaseId // empty')
test -n "$run"
gh run watch "$run" --repo ahmadZMVD/Catch --exit-status
```

If `ci.yml` is absent on the existing default branch, find the push under **All workflows** by commit instead.

## 3. Merge and protect the default branch

For an **empty remote** with no default `master` or `main` yet, create the release branch from the verified history once. Set **Settings → General → Default branch** to `master` afterward.

```bash
git switch master
git merge --ff-only phase3
git push -u origin master
```

For an **existing default branch**, create the protection rule first. Replace `master` with `main` throughout if applicable. In **Settings → Branches → Add classic branch protection rule**, target the default branch, require a pull request and require status checks to pass before merging. Select **android-ci** and **worker-and-contracts** from GitHub Actions after their first successful run. Require up-to-date branches and conversation resolution. Disable force pushes and deletions. Protect both branches if both are active.

```bash
git switch phase3
gh pr create --repo ahmadZMVD/Catch --base master --head phase3 --title "Integrate Catch 2.0.0" --body "Preserve the audited history and review both CI jobs."
```

Merge the approved PR with **Create a merge commit**. Squashing or rebasing away Phase 3 commits breaks the audit's ancestry checks. For a fresh branch also enable the protection rule above. Verify both checks again at the exact default-branch commit before tagging.

## 4. Configure production signing

In **Settings → Secrets and variables → Actions → Secrets**, create exactly these four repository secrets. Keep the production key and encrypted backups outside the checkout.

| Name | Value |
| --- | --- |
| `KEYSTORE_BASE64` | Base64 of the production keystore file |
| `STORE_PASSWORD` | Keystore password |
| `KEY_ALIAS` | Approved signing entry alias |
| `KEY_PASSWORD` | Private key password |

Replace the example path with the actual external file. In PowerShell, copy a single line to the clipboard, paste it into the secret field and clear the clipboard. Avoid shared clipboard history.

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("C:\path\to\catch-release.jks")) | Set-Clipboard
```

Under **Actions → Variables**, create the required non-secret repository variable `CATCH_CERT_SHA256`. Use the 64 hexadecimal digits of the trusted signer certificate SHA-256, with no spaces. Compare the SHA256 entry from `keytool` with an independently verified prior release if available. For a first release, independently confirm and securely record the approved fingerprint before pinning it. Never derive this trust decision from the APK being tested.

```powershell
$aliasName = Read-Host 'Production key alias'
keytool -list -v -keystore "C:\path\to\catch-release.jks" -alias $aliasName
```

The runner checks secret presence and the public pin before setup. Only the signing step receives the raw credentials. It sets `KEYSTORE_PATH` itself. No Worker or bot secrets belong in either workflow.

## 5. Qualify and publish

- [ ] Complete the [release runbook](https://github.com/ahmadZMVD/Catch/blob/HEAD/docs/PLAY_PROTECT_AND_RELEASE_RUNBOOK.md) on a private signed candidate at the exact reviewed commit. Retain evidence for physical Android 15 and 16 OEM devices, Play Protect, upgrades, live Cloudflare/Telegram delivery, a real F-Droid build and Obtainium import.
- [ ] Confirm `versionName = "2.0.0"`, `versionCode = 200`, F-Droid metadata and Fastlane changelog 200. A tag push starts automatic production publication. Perform the following only after authorization and the production checks.

```bash
set -euo pipefail
git switch master
git pull --ff-only origin master
test -z "$(git status --porcelain)"
test "$(git rev-parse HEAD)" = "$(git rev-parse origin/master)"
git merge-base --is-ancestor phase3 HEAD
run=$(gh run list --repo ahmadZMVD/Catch --branch master --event push --workflow ci.yml --commit "$(git rev-parse HEAD)" --limit 1 --json databaseId --jq '.[0].databaseId // empty')
test -n "$run"
gh run watch "$run" --repo ahmadZMVD/Catch --exit-status
git tag v2.0.0
git push origin refs/tags/v2.0.0
```

For future releases, use a new `vX.Y.Z` matching the reviewed app and metadata. Monitor **Actions → Release Catch**. Verify the five APKs, `SHA256SUMS.txt` and attestations using [SECURITY.md](https://github.com/ahmadZMVD/Catch/blob/HEAD/SECURITY.md). To retry a mutable release, review the original tag and rerun the failed job. For manual dispatch, use the existing tag as both ref and input, for example `gh workflow run release.yml --repo ahmadZMVD/Catch --ref v2.0.0 -f tag_name=v2.0.0`. Never move a published tag.
