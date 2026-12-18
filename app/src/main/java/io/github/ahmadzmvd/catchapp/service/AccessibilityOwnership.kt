package io.github.ahmadzmvd.catchapp.service

import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** Each call owns its argument. The block borrows it only until the call returns. */
@Suppress("DEPRECATION")
internal fun AccessibilityNodeInfo.releaseOwned() {
    if (Build.VERSION.SDK_INT < 33) recycle()
}

internal inline fun <T> AccessibilityNodeInfo.useOwned(block: (AccessibilityNodeInfo) -> T): T =
    try {
        block(this)
    } finally {
        releaseOwned()
    }

// getWindows returns all the handles at once, including windows we never visit.
internal inline fun <T> List<AccessibilityWindowInfo>.useOwnedWindows(
    block: (List<AccessibilityWindowInfo>) -> T
): T = try {
    block(this)
} finally {
    if (Build.VERSION.SDK_INT < 33) forEach { it.recycle() }
}
