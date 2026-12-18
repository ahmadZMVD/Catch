package io.github.ahmadzmvd.catchapp

import io.github.ahmadzmvd.catchapp.oem.*
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import io.github.ahmadzmvd.catchapp.util.SystemPermissionHelper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase3OemAndSettingsTest {
    @Test fun disabledGoogleAppCannotProvideCapture() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.packageManager
        val name = SystemPermissionHelper.GOOGLE_QSB_PACKAGE
        val info = android.content.pm.PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply { packageName = name }
        }
        shadowOf(manager).installPackage(info)
        assertTrue(SystemPermissionHelper.isGoogleAppInstalled(context))
        manager.setApplicationEnabledSetting(name, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, 0)
        assertFalse(SystemPermissionHelper.isGoogleAppInstalled(context))
    }
    @Test fun profileBoundariesAreIndependentOfCaptureAvailability() {
        val aliases = mapOf("ReDmI" to OemFamily.XIAOMI, " POCO " to OemFamily.XIAOMI,
            "iQOO" to OemFamily.VIVO, "moto" to OemFamily.MOTOROLA, "huawei" to OemFamily.HONOR_HUAWEI,
            "unknown" to OemFamily.GENERIC_AOSP)
        for ((alias, expected) in aliases) {
            for (api in listOf(28, 32, 33, 34, 35, 36, 37)) {
                val profile = OemProfileDetector.detect(DeviceBuildInfo("", alias, api, "Samsung", ""), false)
                assertEquals(expected, profile.family)
                assertEquals(api >= 33, profile.guide.restricted != null)
                assertFalse(profile.googleAvailable)
                assertTrue(profile.guide.accessibility.isNotBlank())
                assertEquals(api in 35..36 && expected != OemFamily.GENERIC_AOSP, profile.guide.oemSpecific)
            }
        }
    }

    @Test fun routesRecoverFromUnavailableAndDeniedActivities() {
        for (destination in SettingsDestination.entries) {
            val attempts = mutableListOf<String>()
            assertEquals(LaunchResult.Failed, OemIntentRouter.route(destination) {
                attempts.add(it)
                throw SecurityException()
            })
            assertEquals(android.provider.Settings.ACTION_SETTINGS, attempts.last())
            assertTrue(attempts.distinct().size == attempts.size)
            assertEquals(LaunchResult.LaunchedFallback, OemIntentRouter.route(destination) {
                if (it == attempts.first()) throw android.content.ActivityNotFoundException()
                true
            })
            assertEquals(LaunchResult.Failed, OemIntentRouter.route(destination) { false })
        }
    }
}
