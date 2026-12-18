# Catch release and review

## Candidate

For Catch 2.0.0 (versionCode 200, tag `v2.0.0`), follow the [owner checklist](GITHUB_SETUP_CHECKLIST.md). Keep local engineering evidence separate from production qualification. Use an isolated full clone with an empty `dist/` for candidate staging. Verification rejects extra assets.

1. Use a clean checkout, Temurin 21, Android SDK 36.1, build tools 36.0.0, Node 22.22.0, Python 3.11, actionlint 1.7.9 and fdroidserver 2.4.6. Run `python scripts/verify_phase3.py`. Inspect the 14 gates and retain revision, logs and digests. The score measures source hygiene. It cannot predict Google's verdict.
2. Compare the installed certificate with the approved production SHA-256 using `apksigner verify --print-certs previous.apk`. Stop on mismatch. Keep encrypted backups outside the checkout. Set the CATCH_CERT_SHA256 repository variable to the trusted public fingerprint and configure protected Actions secrets KEYSTORE_BASE64, STORE_PASSWORD, KEY_ALIAS and KEY_PASSWORD. Never include signing material in logs or artifacts.
3. Qualify a private signed build before pushing a tag. From the audited checkout with external signing credentials set, run `./gradlew :app:assembleRelease :app:collectReleaseApks --no-daemon --no-build-cache --no-configuration-cache`. For a checkout with an existing local tag matching HEAD and versionName, export ANDROID_HOME and CATCH_CERT_SHA256 and run `python scripts/verify_release.py --tag v2.0.0`, then run `sha256sum --check SHA256SUMS.txt` in dist. The release workflow repeats these checks with an ephemeral keystore. Standard verification and a minimum SDK 24 inspection cover v2 and v3. Require v1 off, matching signer, release manifest, DEX, licensed dependencies and expected native libraries. Confirm provenance with `gh attestation verify FILE --repo ahmadZMVD/Catch` for each asset.
4. Global [Android developer verification](https://developer.android.com/blog/posts/android-developer-verification-2027) begins expanding in January 2027 over several months. Verify developer identity, package registration, signing key ownership and applicable distributor deadlines.

## Review and device tests

Install over the previous signed release. Confirm Room history, preferences, encrypted pairing and queued work survive.
Check the tile and Accessibility service, restoring both through Settings if necessary. Complete the [OEM ledger](OEM_ANDROID_15_16.md).
Use an authorized test song. Start from the tile. Catch uses Accessibility to interact with Google search, read visible song text, tap the music control and dismiss the overlay. Google handles recognition. Optional diagnostic snapshots can include visible text and stay in memory. Turn off access, resume Catch and verify the disclosure returns. Never include private screen text in evidence.

Verify publication, indexing, cancellation and interrupted saves on shared and app-specific storage.
Use the isolated F-Droid recipe on a fresh tagged source copy, confirm one unsigned output, and validate downstream signing independently. Never apply its patch to upstream distribution. Import [the Obtainium export](../obtainium/obtainium_catch_config.json) in Obtainium and verify ABI selection. Run authorized relay and Telegram live smoke checks separately and redact credentials.

Record APK SHA-256, signer, UTC, model, firmware, API, locale, installation source and observed Play Protect result. If flagged, pause distribution, preserve exact warning text and review [warning guidance](https://developers.google.com/android/play-protect/warning-dev-guidance) and [Accessibility policy](https://support.google.com/googleplay/android-developer/answer/10964491). Submit the [appeal form](https://support.google.com/googleplay/android-developer/contact/protectappeals) with package, version, APK location, both fingerprints, disclosure and reproducible review steps. Keep protections enabled.

## Publication and recovery

The tag workflow attests and publishes after automated checks. Restrict tag creation and dispatch to authorized maintainers after device and release evidence review. Use a private candidate build for qualification. A local pass alone cannot authorize publication.
For a regression, suspend affected assets, notify users, preserve evidence and prepare a higher version code with the same verified certificate. Re-run all gates. On key exposure stop signing, revoke access, follow distributor recovery procedures and verify certificate continuity before resuming.
