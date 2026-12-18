package io.github.ahmadzmvd.catchapp.oem

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

enum class SettingsDestination { APP_INFO, ACCESSIBILITY, BATTERY, EXEMPTION, AUTOSTART }
enum class LaunchResult { LaunchedPrimary, LaunchedFallback, Failed }

object OemIntentRouter {
    fun route(destination: SettingsDestination, launch: (String) -> Boolean): LaunchResult {
        val details = Settings.ACTION_APPLICATION_DETAILS_SETTINGS
        val battery = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
        val actions = when (destination) {
            SettingsDestination.ACCESSIBILITY -> listOf(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            SettingsDestination.BATTERY -> listOf(details, battery)
            SettingsDestination.EXEMPTION -> listOf(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, battery, details)
            SettingsDestination.APP_INFO, SettingsDestination.AUTOSTART -> listOf(details)
        } + Settings.ACTION_SETTINGS
        for ((index, action) in actions.withIndex()) {
            val opened = try {
                launch(action)
            } catch (_: SecurityException) {
                false
            } catch (_: ActivityNotFoundException) {
                false
            }
            if (opened) return if (index == 0) LaunchResult.LaunchedPrimary else LaunchResult.LaunchedFallback
        }
        return LaunchResult.Failed
    }

    fun open(context: Context, destination: SettingsDestination): LaunchResult = route(destination) { action ->
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS ||
            action == Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
        ) intent.data = Uri.fromParts("package", context.packageName, null)
        if (intent.resolveActivity(context.packageManager) == null) false
        else {
            context.startActivity(intent)
            true
        }
    }
}
