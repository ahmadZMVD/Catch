package io.github.ahmadzmvd.catchapp

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.ahmadzmvd.catchapp.domain.interception.GoogleMusicNodeParser.GOOGLE_QSB_PACKAGE
import io.github.ahmadzmvd.catchapp.service.GoogleMusicAccessibilityService
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.util.ReflectionHelpers

// A fresh handle per acquisition, including the same logical root queried twice.
class CaptureHandles {
    var acquired = 0
    var released = 0
    var windowsAcquired = 0
    var windowsReleased = 0
    var doubleReleases = 0

    fun node(data: ParsedFixture, parent: ParsedFixture? = null): AccessibilityNodeInfo {
        acquired++
        return AccessibilityNodeInfo().also {
            val shadow = Shadow.extract<CaptureNodeShadow>(it)
            shadow.handles = this
            shadow.data = data
            shadow.owner = parent
        }
    }
}

class ParsedFixture(
    val label: String = "",
    val id: String? = null,
    val visible: Boolean = true,
    val clickable: Boolean = false,
    val pkg: String = GOOGLE_QSB_PACKAGE,
    val broken: Boolean = false,
    val children: List<ParsedFixture?> = emptyList()
) {
    var clicks = 0
}

class CaptureWindow(val root: ParsedFixture?, val active: Boolean = true, val focused: Boolean = active)

@Implements(AccessibilityService::class)
class CaptureServiceShadow : ShadowAccessibilityService() {
    var handles = CaptureHandles()
    var layers = emptyList<CaptureWindow>()
    var activeRoot: ParsedFixture? = null

    @Implementation
    override fun getWindows(): List<AccessibilityWindowInfo> = layers.map { layer ->
        handles.windowsAcquired++
        AccessibilityWindowInfo().also {
            val shadow = Shadow.extract<CaptureWindowShadow>(it)
            shadow.handles = handles
            shadow.layer = layer
        }
    }

    @Implementation
    override fun getRootInActiveWindow(): AccessibilityNodeInfo? = activeRoot?.let { handles.node(it) }

    val backs get() = globalActionsPerformed.count { it == AccessibilityService.GLOBAL_ACTION_BACK }
}

@Implements(AccessibilityWindowInfo::class)
class CaptureWindowShadow {
    lateinit var handles: CaptureHandles
    lateinit var layer: CaptureWindow
    private var released = false

    @Implementation fun getRoot(): AccessibilityNodeInfo? = layer.root?.let { handles.node(it) }
    @Implementation fun isActive() = layer.active
    @Implementation fun isFocused() = layer.focused
    @Implementation fun getType() = AccessibilityWindowInfo.TYPE_APPLICATION

    @Implementation
    fun recycle() {
        if (released) handles.doubleReleases++
        released = true
        handles.windowsReleased++
    }
}

@Implements(AccessibilityNodeInfo::class)
class CaptureNodeShadow {
    lateinit var handles: CaptureHandles
    lateinit var data: ParsedFixture
    var owner: ParsedFixture? = null
    private var released = false

    @Implementation fun getPackageName(): CharSequence = data.pkg
    @Implementation fun getViewIdResourceName(): String? = data.id
    @Implementation fun isVisibleToUser() = data.visible
    @Implementation fun isClickable() = data.clickable
    @Implementation fun getChildCount() = data.children.size
    @Implementation fun getChild(index: Int) = data.children[index]?.let { handles.node(it, data) }
    @Implementation fun getParent() = owner?.let { handles.node(it) }

    @Implementation
    fun getText(): CharSequence {
        check(!data.broken) { "Revoked node" }
        return data.label
    }

    @Implementation
    fun performAction(action: Int): Boolean {
        if (action != AccessibilityNodeInfo.ACTION_CLICK || !data.clickable) return false
        data.clicks++
        return true
    }

    @Implementation
    fun recycle() {
        if (released) handles.doubleReleases++
        released = true
        handles.released++
    }
}

internal val GoogleMusicAccessibilityService.surface: CaptureServiceShadow
    get() = Shadow.extract(this)

// Only the ownership policy is varied. The test runner stays on the repository's API 36 image.
internal inline fun <T> withCaptureApi(api: Int, block: () -> T): T {
    val actual = Build.VERSION.SDK_INT
    ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", api)
    return try {
        block()
    } finally {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", actual)
    }
}
