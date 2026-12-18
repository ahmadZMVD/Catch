package io.github.ahmadzmvd.catchapp.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.ahmadzmvd.catchapp.ui.CatchSongUiState
import io.github.ahmadzmvd.catchapp.ui.theme.LocalBoneTokens
import io.github.ahmadzmvd.catchapp.oem.*
import androidx.compose.material3.TextButton
import androidx.compose.runtime.saveable.rememberSaveable
import io.github.ahmadzmvd.catchapp.util.SystemHealthStatus

/**
 * Warning banner displayed when an older prototype build (`com.aistudio.catchsong.kxmpzq`)
 * is still installed alongside the production release (`io.github.ahmadzmvd.catchapp`),
 * preventing user confusion in Android's Accessibility -> Installed apps list.
 */
@Composable
fun LegacyPrototypeWarningCard(
    onUninstallLegacyPrototype: () -> Unit
) {
    val tokens = LocalBoneTokens.current
    Surface(
        color = tokens.cardSurface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, tokens.accentInteractive),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("legacy_prototype_warning_card")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "Duplicate Old Version Detected",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    color = tokens.accentInteractive
                )
                Text(
                    text = "Remove the old test build so only one Catch entry appears in Accessibility.",
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 11.sp,
                        lineHeight = 14.sp
                    ),
                    color = tokens.textSecondary
                )
            }
            Surface(
                color = tokens.accentInteractive,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onUninstallLegacyPrototype)
                    .testTag("uninstall_legacy_prototype_button")
            ) {
                Text(
                    text = "Uninstall Old",
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = tokens.accentOnPrimary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                )
            }
        }
    }
}

/**
 * Setup with conditional restriction help, service disclosure and battery guidance.
 */
@Composable
fun SystemSetupWizardCard(
    uiState: CatchSongUiState,
    onRequestAddTile: () -> Unit,
    onOpenAppInfoForRestrictedSettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit,
    onDismissSetupCard: () -> Unit
) {
    val tokens = LocalBoneTokens.current
    val health = uiState.healthStatus
    val profile = OemProfileDetector.detect(DeviceBuildInfo.current(), health.isGoogleQuickSearchInstalled)

    Surface(
        color = tokens.cardSurface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(0.75.dp, tokens.borderHairline),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("system_setup_wizard_card")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "SYSTEM PERMISSIONS & SETUP",
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.accentInteractive
                    )
                    Text(
                        text = if (health.isFullyOptimized) {
                            "All Recognition Services Active"
                        } else {
                            "Complete 60-Second Recognition Setup"
                        },
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp),
                        color = tokens.textPrimary
                    )
                }
                if (health.isCoreReady) {
                    IconButton(
                        onClick = onDismissSetupCard,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "Collapse setup guide",
                            tint = tokens.textSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            SetupStepRow(
                stepNumber = "1",
                title = "Quick Settings Tile (\"Catch\")",
                subtitle = if (health.isQuickSettingsTileAdded) {
                    "Added to Quick Settings panel"
                } else {
                    "Add tile to Quick Settings for 1-tap catching"
                },
                isComplete = health.isQuickSettingsTileAdded,
                actionLabel = if (health.isQuickSettingsTileAdded) "Re-Add" else "Add Tile",
                testTag = "setup_add_tile_button",
                onActionClick = onRequestAddTile
            )

            HorizontalDivider(thickness = 0.75.dp, color = tokens.borderHairline)

            RestrictedSettingsUnlockCard(health, profile.guide, onOpenAccessibilitySettings,
                onOpenAppInfoForRestrictedSettings, onRequestBatteryUnrestricted)

            HorizontalDivider(thickness = 0.75.dp, color = tokens.borderHairline)

            SetupStepRow(
                stepNumber = "3",
                title = "Heads-Up Confirmation Banner",
                subtitle = if (health.isNotificationPermissionGranted) {
                    "Enabled \u2022 Alerts you immediately when a song is saved"
                } else {
                    "Required on Android 13+ for 'Song Saved' banner"
                },
                isComplete = health.isNotificationPermissionGranted,
                actionLabel = if (health.isNotificationPermissionGranted) "Granted" else "Allow",
                testTag = "setup_notification_permission_button",
                onActionClick = onRequestNotificationPermission
            )
        }
    }
}

@Composable
fun RestrictedSettingsUnlockCard(
    health: SystemHealthStatus,
    guide: OemStepGuide,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenAppInfoForRestrictedSettings: () -> Unit,
    onReviewBattery: () -> Unit
) {
    val enabled = health.isAccessibilityServiceEnabled
    var reported by rememberSaveable(enabled) { mutableStateOf(false) }
    Column(Modifier.testTag("restricted_settings_unlock_card"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!enabled && guide.restricted != null) {
            TextButton(modifier = Modifier.testTag("report_restriction"), onClick = { reported = !reported }) {
                Text(if (reported) "Hide restriction help" else "Android blocked access?")
            }
            if (reported) {
                SetupStepRow("2A", "Review restricted settings", guide.restricted, false,
                    "App info", "open_app_info_restricted_button", onOpenAppInfoForRestrictedSettings)
            }
        }
        SetupStepRow("2B", "Catch Accessibility",
            "When you start capture, Catch reads Google app screen text, taps Music, " +
                "saves song details and dismisses the overlay. You control access in " + guide.accessibility,
            enabled, if (enabled) "Enabled" else "Enable", "setup_enable_accessibility_button",
            onOpenAccessibilitySettings)
        SetupStepRow("2C", "Review background activity",
            "Optional. If available, review " + guide.battery,
            health.isBatteryOptimizationIgnored, "Review", "setup_battery_unrestricted_button", onReviewBattery)
    }
}

@Composable
private fun SetupStepRow(
    stepNumber: String,
    title: String,
    subtitle: String,
    isComplete: Boolean,
    actionLabel: String,
    testTag: String,
    onActionClick: () -> Unit
) {
    val tokens = LocalBoneTokens.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(if (isComplete) tokens.statusReadyBg else tokens.iconBadgeSurface),
            contentAlignment = Alignment.Center
        ) {
            if (isComplete) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = "Completed",
                    tint = tokens.statusReady,
                    modifier = Modifier.size(14.dp)
                )
            } else {
                Text(
                    text = stepNumber,
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.textPrimary
                )
            }
        }

        Spacer(modifier = Modifier.width(10.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 13.sp),
                color = tokens.textPrimary
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 11.sp,
                    lineHeight = 13.sp
                ),
                color = tokens.textSecondary
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        Surface(
            color = if (isComplete) tokens.backgroundPrimary else tokens.accentPrimary,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(0.75.dp, if (isComplete) tokens.borderHairline else tokens.accentPrimary),
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onActionClick)
                .testTag(testTag)
        ) {
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                ),
                color = if (isComplete) tokens.textSecondary else tokens.accentOnPrimary,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }
    }
}
