package io.github.ahmadzmvd.catchapp.oem

import android.os.Build

data class DeviceBuildInfo(
    val manufacturer: String, val brand: String, val api: Int,
    val model: String = "", val display: String = ""
) {
    companion object {
        fun current() = DeviceBuildInfo(Build.MANUFACTURER, Build.BRAND, Build.VERSION.SDK_INT, Build.MODEL, Build.DISPLAY)
    }
}

enum class OemFamily {
    SAMSUNG, XIAOMI, MOTOROLA, PIXEL, ONEPLUS, OPPO, REALME, VIVO, HONOR_HUAWEI, NOTHING, GENERIC_AOSP
}

enum class GuideEvidence { DOCUMENTED, COMMUNITY, GENERIC }

data class OemStepGuide(
    val restricted: String?,
    val accessibility: String,
    val battery: String,
    val oemSpecific: Boolean,
    val evidence: GuideEvidence
)

data class OemDeviceProfile(
    val family: OemFamily, val googleAvailable: Boolean, val guide: OemStepGuide
)
