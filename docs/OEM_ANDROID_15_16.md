# Catch setup on Android 15 and 16

The Google app must be available and enabled. Brand detection selects instructions only.
Confirm the service yourself in Android Settings. Review the restricted path only if Android blocks access.
Battery changes are optional. Leave system safeguards enabled. If an intent fails, follow the path manually.
Android 9 through 12 skip the restricted step. Android 13 and 14 and future versions use generic Settings guidance.

The [Android 15](https://source.android.com/docs/compatibility/15/android-15-cdd) and
[Android 16](https://source.android.com/docs/compatibility/16/android-16-cdd) compatibility definitions
cover enhanced confirmation in section 9.8. See [Google guidance](https://support.google.com/android/answer/12623953?hl=en).
The following research comes from the approved assessment of December 18, 2026.
Vendor manuals support individual controls. Community reports describe possible layouts.

**Common restricted-settings path R** means Settings → Apps → Catch → More (⋮) → Allow restricted settings → follow the device confirmation prompt, when available.

**Common accessibility path A** means Settings → Accessibility → Downloaded apps or Installed services → Catch, using the label exposed by the device.

| OEM and target versions | Public detection | Restricted settings and Accessibility | Battery and background management | Evidence |
|---|---|---|---|---|
| **Samsung One UI 7/8** | `samsung` | R where available. Settings → Security and privacy → Auto Blocker. Accessibility → Installed apps → Catch. Explain Maximum restrictions separately. | App info → Battery → Unrestricted where offered. Settings → Battery → Background usage limits → Never auto sleeping apps. | [Samsung Auto Blocker](https://www.samsung.com/us/support/answer/ANS10003636/), [Galaxy Store version history](https://galaxystore.samsung.com/detail/com.samsung.android.rampart?cntyCd=USA), [Samsung battery guide](https://www.samsung.com/us/support/answer/ANS10002534/), [Accessibility guide](https://www.samsung.com/us/support/answer/ANS10002527/). |
| **Xiaomi / Redmi / POCO HyperOS 2/3** | `xiaomi`, `redmi`, `poco` | Look at the bottom of App Info for Allow restricted settings, then check More if absent. Settings → Additional settings → Accessibility → Downloaded apps → Catch, or Settings → Accessibility on newer layouts. Some builds display a timed security warning. | Settings → Apps → Permissions → Background autostart → Catch. Settings → Battery → Catch → No restrictions. | [Xiaomi autostart](https://www.mi.com/sg/support/faq/details/KA-507611/), [HyperOS 2 battery guidance](https://www.mi.com/global/support/faq/details/KA-579104/), [Xiaomi Accessibility](https://www.mi.com/global/support/faq/details/KA-728047/), [illustrated HyperOS App Info](https://snoozecamp.com/en/help/xiaomi/restricted-settings), [countdown discussion, updated March 2026](https://droid.tools/7-things-xiaomi-needs-fix-hyperos-make-it-better). |
| **Motorola Hello UI 15/16** | `motorola`, `moto` | R when offered. Settings → Accessibility → Catch or Downloaded apps → Catch. | Settings → Battery → Manage background apps → Background use → Smart use → Catch → Always allow. Where App battery usage is available, tap the Allow background usage **text label** to reveal Unrestricted. | [Motorola Android 15](https://help.motorola.com/hc/3717/15/global/en-us/CGd0e521.html), [Motorola Android 16](https://help.motorola.com/hc/3656/16/global/en-us/CGd0e521.html), [Motorola Accessibility](https://help.motorola.com/hc/3535/16/global/en-us/CGT1711012319.html), [Don't Kill My App](https://dontkillmyapp.com/motorola). |
| **Pixel / Google Android 15/16** | `google` | R with system authentication when requested. Settings → Accessibility → Downloaded apps → Catch. | Settings → Apps → App battery usage → Catch → Allow background usage → Unrestricted where available. | [Google restricted settings](https://support.google.com/android/answer/12623953?hl=en), [Pixel battery guidance](https://support.google.com/pixelphone/answer/6090599?hl=en), [Google Accessibility example](https://support.google.com/device-usage-study-help/answer/15713321?co=GENIE.Platform%3DAndroid). |
| **OnePlus OxygenOS 15/16** | `oneplus` | R when offered. Settings → Accessibility & convenience → Accessibility → Downloaded apps → Catch. | Settings → Apps → App management → Catch → Battery usage → Allow background activity and Allow auto launch where available. | [OxygenOS 15/16 guide, October 25, 2026](https://llcloud.app/guides/stop-oneplus-killing-apps/), [Accessibility guide](https://phonel.app/en/how/faq), [Don't Kill My App](https://dontkillmyapp.com/oneplus). |
| **OPPO ColorOS 15/16** | `oppo` | R when offered. Accessibility & convenience → Accessibility → Downloaded apps → Catch. | Settings → Battery → Power saving settings → App battery management → Catch → Allow background activity. Show Auto launch guidance only where available. | [Official OPPO battery documentation](https://support.oppo.com/en/answer/?aid=2167255), [Accessibility guide](https://phonel.app/en/how/faq). |
| **realme UI 6/7** | `realme` | R when offered. Settings → Accessibility & convenience → Accessibility → Downloaded apps → Catch. | Settings → Battery → Power saving settings → App battery management → Catch → Allow Background Activity. | [Official realme guide, December 29, 2025](https://www.realme.com/ph/support/kw/doc/2068409), [Accessibility, October 10, 2026](https://www.realme.com/eu/support/kw/doc/2314140). |
| **vivo / iQOO Funtouch 15, OriginOS 5/6** | `vivo`, `iqoo` | R when offered. Settings → Shortcuts & accessibility → Accessibility → Downloaded services or Installed apps → Catch. | Settings → Battery → Background power consumption management → Catch. Settings → Apps → Special app access → Autostart where offered. | [vivo device manual](https://asia-exstatic-vivofs.vivo.com/PSee2l50xoirPK7y/1786937316335/a750af09a331046cb70960bb6fe16eb1.pdf#page=78), [Funtouch/OriginOS guide, October 25, 2026](https://llcloud.app/guides/stop-vivo-killing-apps/). |
| **HONOR MagicOS 9/10 / Huawei EMUI** | `honor`, `huawei`, separate QSB availability | R where Android supports it. Accessibility features → Accessibility → Installed services → Catch. Detect missing Google App independently. | HONOR Settings → Apps → App launch → Catch → Manage manually. Huawei Phone Manager → App launch → Manage manually. Review Auto-launch, Secondary launch and Run in background. | [HONOR support](https://www.honor.com/global/support/content/en-us15820834/), [Huawei background protection](https://consumer.huawei.com/en/support/content/en-us15850065/), [Huawei Accessibility](https://consumer.huawei.com/lk/support/content/en-us16121909/). |
| **Nothing OS 3/4** | `nothing` | R and A as conditional Android guidance. | Settings → Apps → App battery usage → Catch → Allow background usage → Unrestricted where offered. | [Nothing OS 4 Android 16 announcement](https://nothing.community/d/47265-nothing-os-40-general-release/4), [Nothing community battery evidence](https://nothing.community/d/61516-nothing-phone-3-nothing-os-b41-260814-1733-changelog/63), [Google Android guidance](https://support.google.com/android/answer/12623953?hl=en). |

**Evidence limits** No reliable public source establishes every individual path across both OS releases, every region and every firmware build. Evidence is particularly incomplete for Nothing OS, OriginOS 6, MagicOS 10, Samsung's restricted-settings menu placement, and the exact duration of Xiaomi's warning.

Treat these paths as guidance. Firmware and regional differences require physical confirmation.

Samsung's Maximum restrictions feature predates One UI 7. Samsung documents additional restrictions introduced in One UI 7. Auto Blocker can affect installation, while Accessibility authorization remains a separate system decision.

## Physical verification ledger

Every profile above remains pending for both versions. Include both Google-enabled and Google-free
HONOR or Huawei devices. For each run record the following alongside the exact paths observed.

| UTC | Manufacturer and model | API and firmware | Locale | Source and APK SHA-256 | Google enabled | Restriction and confirmation | Access after revoke and resume | Battery and tile after upgrade |
|---|---|---|---|---|---|---|---|---|
| Pending | | | | | | | | |
