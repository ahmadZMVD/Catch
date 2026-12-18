package io.github.ahmadzmvd.catchapp.ui

import androidx.work.WorkInfo
import io.github.ahmadzmvd.catchapp.music.AcquisitionStage
import java.util.UUID

enum class AcquisitionDestination { TELEGRAM, LOCAL_DEVICE }
data class AcquisitionKey(val songId: Long, val destination: AcquisitionDestination)

data class SongAcquisitionProgress(
    val telegramStage: AcquisitionStage = AcquisitionStage.Idle,
    val localStage: AcquisitionStage = AcquisitionStage.Idle,
    val telegramAttempt: Int = 0,
    val localAttempt: Int = 0
) {
    fun stage(destination: AcquisitionDestination) =
        if (destination == AcquisitionDestination.TELEGRAM) telegramStage else localStage
}

data class RowAcquisitionUiState(
    val progress: SongAcquisitionProgress = SongAcquisitionProgress(),
    val saved: Boolean = false
)

internal val AcquisitionStage.active get() =
    this !is AcquisitionStage.Failed && this != AcquisitionStage.Idle && this != AcquisitionStage.Completed

internal fun selectWork(infos: List<WorkInfo>, owner: UUID?): WorkInfo? =
    infos.firstOrNull { !it.state.isFinished && it.id == owner }
        ?: infos.firstOrNull { !it.state.isFinished }
        ?: infos.firstOrNull { it.id == owner }

internal fun WorkInfo.deliveryStage(): AcquisitionStage {
    when (state) {
        WorkInfo.State.CANCELLED -> return AcquisitionStage.Idle
        WorkInfo.State.SUCCEEDED -> return AcquisitionStage.Completed
        WorkInfo.State.FAILED -> {
            val reason = outputData.getString("error") ?: "Delivery failed"
            return AcquisitionStage.Failed(reason, outputData.getBoolean("retry", false),
                outputData.getBoolean("auth", false), outputData.getBoolean("no_match", false))
        }
        else -> Unit
    }
    val pct = progress.getInt("pct", -1).takeIf { it >= 0 }
    return when (progress.getString("stage")) {
        "RESOLVING", "SEARCHING_METADATA", "RESOLVING_METADATA" -> AcquisitionStage.SearchingMetadata
        "MATCHING_CANDIDATE" -> AcquisitionStage.MatchingCandidate
        "DOWNLOADING" -> AcquisitionStage.Downloading(pct)
        "REMUXING" -> AcquisitionStage.Remuxing
        "UPLOADING", "SAVING" -> AcquisitionStage.Uploading(pct)
        else -> AcquisitionStage.CheckingCache
    }
}
