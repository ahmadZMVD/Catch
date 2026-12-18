package io.github.ahmadzmvd.catchapp.oem

object OemProfileDetector {
    private val aliases = mapOf(
        "samsung" to OemFamily.SAMSUNG, "xiaomi" to OemFamily.XIAOMI,
        "redmi" to OemFamily.XIAOMI, "poco" to OemFamily.XIAOMI,
        "moto" to OemFamily.MOTOROLA, "motorola" to OemFamily.MOTOROLA,
        "google" to OemFamily.PIXEL, "oneplus" to OemFamily.ONEPLUS,
        "oppo" to OemFamily.OPPO, "realme" to OemFamily.REALME,
        "vivo" to OemFamily.VIVO, "iqoo" to OemFamily.VIVO,
        "honor" to OemFamily.HONOR_HUAWEI, "huawei" to OemFamily.HONOR_HUAWEI,
        "nothing" to OemFamily.NOTHING
    )

    fun detect(build: DeviceBuildInfo, googleAvailable: Boolean): OemDeviceProfile {
        val labels = listOf(build.manufacturer, build.brand).map { it.trim().lowercase() }
        val family = labels.firstNotNullOfOrNull { aliases[it] } ?: OemFamily.GENERIC_AOSP
        val specific = build.api in 35..36 && family != OemFamily.GENERIC_AOSP
        val guide = if (specific) family else OemFamily.GENERIC_AOSP
        val restricted = when {
            build.api < 33 -> null
            guide == OemFamily.XIAOMI -> "In Catch App info, check the bottom or More for Allow restricted settings. A timed warning may appear."
            else -> "In Settings > Apps > Catch > More, look for Allow restricted settings. " +
                if (guide == OemFamily.SAMSUNG)
                    "Auto Blocker and Maximum restrictions under Security and privacy also affect installation." else ""
        }?.plus(" If offered, review the warning and confirm only if you trust Catch.")
        val accessibility = when (guide) {
            OemFamily.SAMSUNG -> "Accessibility > Installed apps"
            OemFamily.XIAOMI -> "Additional settings > Accessibility > Downloaded apps, or Accessibility"
            OemFamily.ONEPLUS, OemFamily.OPPO, OemFamily.REALME ->
                "Accessibility & convenience > Accessibility > Downloaded apps"
            OemFamily.VIVO -> "Shortcuts & accessibility > Accessibility > Downloaded services or Installed apps"
            OemFamily.HONOR_HUAWEI -> "Accessibility features > Accessibility > Installed services"
            OemFamily.MOTOROLA -> "Accessibility or Accessibility > Downloaded apps"
            else -> "Accessibility > Downloaded apps or Installed services"
        }
        val battery = when (guide) {
            OemFamily.SAMSUNG -> "App info > Battery > Unrestricted, or Battery > Background usage limits > Never auto sleeping apps."
            OemFamily.XIAOMI -> "Apps > Permissions > Background autostart > Catch. Battery > Catch > No restrictions."
            OemFamily.MOTOROLA -> "Battery > Manage background apps > Background use > Smart use > Catch > Always allow. Or tap the Allow background usage label for Unrestricted."
            OemFamily.ONEPLUS -> "Apps > App management > Catch > Battery usage > Allow background activity and Allow auto launch."
            OemFamily.OPPO, OemFamily.REALME ->
                "Battery > Power saving settings > App battery management > Catch > Allow background activity." +
                    if (guide == OemFamily.OPPO) " Review Auto launch if available." else ""
            OemFamily.VIVO -> "Battery > Background power consumption management > Catch. Apps > Special app access > Autostart."
            OemFamily.HONOR_HUAWEI -> (if ("huawei" in labels) "Phone Manager" else "Settings > Apps") +
                " > App launch > Catch > Manage manually. Review Auto-launch, Secondary launch and Run in background."
            else -> "Apps > App battery usage > Catch > Allow background usage > Unrestricted."
        }
        val evidence = when (guide) {
            OemFamily.GENERIC_AOSP -> GuideEvidence.GENERIC
            OemFamily.NOTHING, OemFamily.ONEPLUS, OemFamily.VIVO, OemFamily.XIAOMI -> GuideEvidence.COMMUNITY
            else -> GuideEvidence.DOCUMENTED
        }
        return OemDeviceProfile(family, googleAvailable, OemStepGuide(
            restricted, "Settings > $accessibility > Catch", battery, specific, evidence
        ))
    }
}
