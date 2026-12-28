package com.dubiza.skryf.ui.adaptive

import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.IntRect
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.flow.map

/**
 * High-level posture classification driving Skryf's hinge-aware foldable layouts.
 */
sealed interface DevicePosture {
    /** Phone or folded outer cover screen. */
    data object NormalCompact : DevicePosture

    /** Unfolded book-style inner display with a vertical fold/hinge dividing left and right panes. */
    data class BookPosture(
        val hingeBoundsPx: IntRect,
        val isSeparating: Boolean,
        val isOccluding: Boolean,
    ) : DevicePosture

    /** Half-opened horizontal fold (flex / tabletop posture on desk). */
    data class TabletopPosture(
        val hingeBoundsPx: IntRect,
    ) : DevicePosture

    /** Wide tablet/desktop window without an active separating fold. */
    data object ExpandedLandscape : DevicePosture
}

/**
 * Pure classification logic separated from Android framework listeners for deterministic unit testing.
 */
fun classifyDevicePosture(
    windowWidthDp: Int,
    foldingFeature: FoldingFeature?,
): DevicePosture {
    if (foldingFeature != null) {
        val b = foldingFeature.bounds
        val rect = IntRect(left = b.left, top = b.top, right = b.right, bottom = b.bottom)
        if (
            foldingFeature.orientation == FoldingFeature.Orientation.HORIZONTAL &&
            foldingFeature.state == FoldingFeature.State.HALF_OPENED
        ) {
            return DevicePosture.TabletopPosture(hingeBoundsPx = rect)
        }
        if (foldingFeature.orientation == FoldingFeature.Orientation.VERTICAL) {
            return DevicePosture.BookPosture(
                hingeBoundsPx = rect,
                isSeparating = foldingFeature.isSeparating,
                isOccluding = foldingFeature.occlusionType == FoldingFeature.OcclusionType.FULL,
            )
        }
    }
    return if (windowWidthDp >= 600) {
        DevicePosture.ExpandedLandscape
    } else {
        DevicePosture.NormalCompact
    }
}

@Composable
fun rememberDevicePosture(activity: Activity): State<DevicePosture> {
    val widthDp = LocalConfiguration.current.screenWidthDp
    val postureFlow = remember(activity, widthDp) {
        WindowInfoTracker.getOrCreate(activity)
            .windowLayoutInfo(activity)
            .map { layoutInfo ->
                val fold = layoutInfo.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull()
                classifyDevicePosture(widthDp, fold)
            }
    }
    return postureFlow.collectAsState(initial = classifyDevicePosture(widthDp, null))
}
