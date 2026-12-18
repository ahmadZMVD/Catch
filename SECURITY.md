# Catch security policy

This policy covers `io.github.ahmadzmvd.catchapp`, its optional relay and this repository's distribution tooling. We review reports for the current 2.0.x line, including the 2.0.0 candidate, and the default branch. Older versions and third-party builds do not receive separate backports.

## Report privately

Use [Report a vulnerability](https://github.com/ahmadZMVD/Catch/security/advisories/new). If unavailable, open a public issue asking only for a private contact. Keep vulnerability details private while maintainers investigate and coordinate a fix and disclosure date.

Include the affected version, Android build or Worker revision, impact, minimal reproduction with synthetic data and any redacted evidence. Never attach keystores, pairing links, device or bot tokens, chat IDs, screenshots of personal data or unfiltered logs. Test only on systems you control. Revoke any exposed credentials through the owning service.

## Data boundary

Catch includes no analytics or telemetry service. History and preferences are local. Accessibility can inspect Google app screens and act during capture. Optional in-memory diagnostics may include visible text. Review them before sharing. Exports and shared Music files can outlive the app.

Google performs recognition. Searches, metadata lookups and audio retrieval contact external services. If enabled, delivery sends song information and audio to Telegram directly or through the configured relay. The relay uses Cloudflare D1 for pairing, device and chat associations, cache and delivery records. Its operator and the external providers have separate privacy policies. Use a relay you trust.

## Check a GitHub release before installation

Get all five APKs and `SHA256SUMS.txt` from the same [release](https://github.com/ahmadZMVD/Catch/releases). From that directory, using Bash, Android Build Tools 36.0.0 and GitHub CLI, run for 2.0.0

```bash
set -euo pipefail
sha256sum --strict --check SHA256SUMS.txt
for abi in arm64-v8a armeabi-v7a x86_64 x86 universal; do
  apk="Catch-v2.0.0-$abi.apk"
  "$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --verbose --print-certs "$apk"
  "$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --verbose --print-certs --min-sdk-version 24 "$apk"
  gh attestation verify "$apk" --repo ahmadZMVD/Catch
done
gh attestation verify SHA256SUMS.txt --repo ahmadZMVD/Catch
```

Require all five checksums to pass. The second [apksigner](https://developer.android.com/tools/apksigner) invocation inspects v2 as well as v3. Expect v1 false, v2 true and v3 true. Compare each signer certificate SHA-256 with a trusted previous GitHub APK or a fingerprint confirmed independently with the maintainer. Checksums alone cannot establish publisher identity. Stop if any check fails or the signer differs. F-Droid maintains its own signing chain.
