package io.github.ahmadzmvd.catchapp.ui.components

import android.os.Build
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import io.github.ahmadzmvd.catchapp.music.AcquisitionStage
import io.github.ahmadzmvd.catchapp.ui.*
import io.github.ahmadzmvd.catchapp.ui.theme.LocalBoneTokens
import kotlinx.coroutines.delay

private val local = AcquisitionDestination.LOCAL_DEVICE
private val telegram = AcquisitionDestination.TELEGRAM

internal fun AcquisitionStage.overall(destination: AcquisitionDestination): Int? = when (this) {
    is AcquisitionStage.Downloading -> progressPct
    is AcquisitionStage.Uploading -> progressPct
    AcquisitionStage.Remuxing -> if (destination == local) 82 else 75
    AcquisitionStage.Completed -> 100
    else -> null
}?.coerceIn(0, 100)

internal fun SongAcquisitionProgress.status(destination: AcquisitionDestination): String {
    val current = stage(destination)
    val attempt = if (destination == local) localAttempt else telegramAttempt
    val label = if (destination == local) "Device" else "Telegram"
    val task = when (current) {
        AcquisitionStage.CheckingCache -> "Checking cache"
        AcquisitionStage.SearchingMetadata -> "Searching"
        AcquisitionStage.MatchingCandidate -> "Matching"
        is AcquisitionStage.Downloading -> "Downloading"
        AcquisitionStage.Remuxing -> "Remuxing"
        is AcquisitionStage.Uploading -> if (destination == local) "Saving" else "Uploading"
        AcquisitionStage.Completed -> "Complete"
        is AcquisitionStage.Failed -> when {
            current.authRequired -> "Authorization required"
            current.noMatch || current.reason.contains("no match", true) -> "No match"
            current.reason.contains("unsupported", true) -> "Unsupported audio"
            current.reason.contains("stor", true) -> "Storage error"
            current.retryable -> "Temporary failure"
            else -> "Delivery failed"
        }
        else -> "Ready"
    }
    return listOfNotNull(label, if (attempt > 1) "Attempt $attempt" else null, task,
        current.overall(destination)?.let { "$it%" }).joinToString(" ")
}

@Composable
fun UnifiedRowDownloadAction(
    id: Long, title: String, progress: SongAcquisitionProgress, expanded: Boolean, toggle: () -> Unit
) {
    val tokens = LocalBoneTokens.current
    val active = AcquisitionDestination.entries.filter { progress.stage(it).active }
    val failed = AcquisitionDestination.entries.filter { progress.stage(it) is AcquisitionStage.Failed }
    val complete = progress.localStage == AcquisitionStage.Completed || progress.telegramStage == AcquisitionStage.Completed
    var flash by remember { mutableStateOf(false) }
    LaunchedEffect(complete) {
        flash = complete
        if (complete) delay(600)
        flash = false
    }
    val description = when {
        expanded -> "Close download options"
        active.isNotEmpty() -> active.joinToString(", ") { progress.status(it) } + ". Open status"
        failed.isNotEmpty() -> failed.joinToString(", ") { progress.status(it) } + ". Review options"
        flash -> "Delivery complete"
        else -> "Download with Telegram or save on device"
    }
    val mode = when {
        expanded -> "close"
        active.isNotEmpty() -> "busy"
        flash -> "done"
        failed.isNotEmpty() -> "retry"
        else -> "idle"
    }
    IconButton(onClick = toggle, modifier = Modifier.size(48.dp).testTag("song_row_action_button_$id")
        .semantics { contentDescription = "$description for $title" }) {
        Crossfade(mode, animationSpec = tween(150), label = "Download status") { state ->
            val primary = active.firstOrNull()
            if (state == "busy" && primary != null) {
                val pct = progress.stage(primary).overall(primary)
                Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                    if (pct == null) {
                        CircularProgressIndicator(Modifier.fillMaxSize(), tokens.textPrimary, 3.dp)
                    } else {
                        val fraction by animateFloatAsState(pct / 100f, tween(220), label = "Overall progress")
                        CircularProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxSize()
                            .testTag("ring_$id"), color = tokens.textPrimary, strokeWidth = 3.dp)
                    }
                    Icon(if (primary == local) Icons.Outlined.Download else Icons.AutoMirrored.Outlined.Send,
                        null, Modifier.size(16.dp), tint = tokens.textPrimary)
                    if (active.size == 2) CircularProgressIndicator(
                        Modifier.size(12.dp).align(Alignment.BottomEnd), tokens.statusReady, 2.dp)
                }
            } else {
                Icon(when (state) {
                    "done" -> Icons.Outlined.Check
                    "close" -> Icons.Outlined.Close
                    "retry" -> Icons.Outlined.Refresh
                    else -> Icons.Outlined.Download
                }, null, tint = tokens.textPrimary)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadTray(
    id: Long, expanded: Boolean, configured: Boolean, progress: SongAcquisitionProgress,
    onSelect: (AcquisitionDestination) -> Unit
) {
    val tokens = LocalBoneTokens.current
    AnimatedVisibility(expanded, enter = expandVertically(spring(dampingRatio = Spring.DampingRatioLowBouncy)) +
        fadeIn(), exit = shrinkVertically() + fadeOut()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.End) {
            if (Build.VERSION.SDK_INT == 28) Text("Device music is removed when Catch is uninstalled.",
                color = tokens.textPrimary, style = MaterialTheme.typography.bodySmall)
            AcquisitionDestination.entries.forEach { dest ->
                val stage = progress.stage(dest)
                if (stage.active || stage is AcquisitionStage.Failed) {
                    Text(progress.status(dest), color = tokens.textPrimary, style = MaterialTheme.typography.bodySmall)
                }
            }
            Surface(color = tokens.iconBadgeSurface, shape = MaterialTheme.shapes.large) {
                Row(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AcquisitionDestination.entries.forEach { dest ->
                        val stage = progress.stage(dest)
                        val name = if (dest == local) "device save" else "Telegram"
                        val label = when {
                            stage.active -> "Cancel $name"
                            dest == telegram && (!configured || (stage is AcquisitionStage.Failed && stage.authRequired)) ->
                                "Configure Telegram in Settings"
                            stage is AcquisitionStage.Failed -> "Retry $name"
                            dest == local -> "Save on device"
                            else -> "Send to Telegram"
                        }
                        TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(),
                            tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState()) {
                            IconButton(onClick = { onSelect(dest) }, enabled = expanded,
                                modifier = Modifier.size(48.dp).testTag(if (dest == local) "local_$id" else "telegram_$id")) {
                                Icon(when {
                                    stage.active -> Icons.Outlined.Close
                                    dest == local -> Icons.Outlined.SaveAlt
                                    else -> Icons.AutoMirrored.Outlined.Send
                                }, label, tint = tokens.textPrimary)
                            }
                        }
                    }
                }
            }
        }
    }
}
