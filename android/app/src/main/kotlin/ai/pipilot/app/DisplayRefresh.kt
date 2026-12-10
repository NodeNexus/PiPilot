package ai.pipilot.app

import android.app.Activity
import android.os.Build
import android.view.Display

data class RefreshMode(val id: Int, val width: Int, val height: Int, val hz: Float)

/** The fastest mode at the current resolution (never changes resolution); null if already the best. */
fun fastestMode(current: RefreshMode, supported: List<RefreshMode>): RefreshMode? = supported
    .filter { it.width == current.width && it.height == current.height }
    .maxByOrNull { it.hz }
    ?.takeIf { it.hz > current.hz + 1f }

private fun Display.Mode.toRefresh() = RefreshMode(modeId, physicalWidth, physicalHeight, refreshRate)

/**
 * Asks for the panel's highest refresh rate (90/120/144 Hz). Many phones keep third-party apps at 60 Hz unless
 * asked. The system still has the final say (battery saver, a 60 Hz display setting).
 */
fun Activity.preferHighestRefreshRate() {
    @Suppress("DEPRECATION")
    val display = (if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay) ?: return
    val best = fastestMode(display.mode.toRefresh(), display.supportedModes.map { it.toRefresh() }) ?: return
    window.attributes = window.attributes.also { it.preferredDisplayModeId = best.id }
}
