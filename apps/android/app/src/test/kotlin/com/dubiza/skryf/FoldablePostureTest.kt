package com.dubiza.skryf

import android.graphics.Rect
import androidx.window.layout.FoldingFeature
import com.dubiza.skryf.ui.adaptive.DevicePosture
import com.dubiza.skryf.ui.adaptive.classifyDevicePosture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeFoldingFeature(
    override val bounds: Rect,
    override val isSeparating: Boolean,
    override val occlusionType: FoldingFeature.OcclusionType,
    override val orientation: FoldingFeature.Orientation,
    override val state: FoldingFeature.State,
) : FoldingFeature

private fun makeRect(l: Int, t: Int, r: Int, b: Int): Rect = Rect().apply {
    left = l
    top = t
    right = r
    bottom = b
}

class FoldablePostureTest {

    @Test
    fun compactPhoneWithoutFoldReturnsNormalCompact() {
        val posture = classifyDevicePosture(windowWidthDp = 411, foldingFeature = null)
        assertEquals(DevicePosture.NormalCompact, posture)
    }

    @Test
    fun expandedTabletWithoutFoldReturnsExpandedLandscape() {
        val posture = classifyDevicePosture(windowWidthDp = 1024, foldingFeature = null)
        assertEquals(DevicePosture.ExpandedLandscape, posture)
    }

    @Test
    fun verticalFoldReturnsBookPostureWithHingeBounds() {
        val fold = FakeFoldingFeature(
            bounds = makeRect(900, 0, 924, 1800),
            isSeparating = true,
            occlusionType = FoldingFeature.OcclusionType.FULL,
            orientation = FoldingFeature.Orientation.VERTICAL,
            state = FoldingFeature.State.HALF_OPENED,
        )
        val posture = classifyDevicePosture(windowWidthDp = 840, foldingFeature = fold)
        assertTrue(posture is DevicePosture.BookPosture)
        val book = posture as DevicePosture.BookPosture
        assertEquals(900, book.hingeBoundsPx.left)
        assertEquals(24, book.hingeBoundsPx.width)
        assertTrue(book.isSeparating)
        assertTrue(book.isOccluding)
    }

    @Test
    fun horizontalHalfOpenedFoldReturnsTabletopPosture() {
        val fold = FakeFoldingFeature(
            bounds = makeRect(0, 900, 1800, 920),
            isSeparating = true,
            occlusionType = FoldingFeature.OcclusionType.NONE,
            orientation = FoldingFeature.Orientation.HORIZONTAL,
            state = FoldingFeature.State.HALF_OPENED,
        )
        val posture = classifyDevicePosture(windowWidthDp = 840, foldingFeature = fold)
        assertTrue(posture is DevicePosture.TabletopPosture)
        assertEquals(900, (posture as DevicePosture.TabletopPosture).hingeBoundsPx.top)
    }

    @Test
    fun horizontalFlatFoldFallsBackToExpandedLandscape() {
        val fold = FakeFoldingFeature(
            bounds = makeRect(0, 900, 1800, 900),
            isSeparating = false,
            occlusionType = FoldingFeature.OcclusionType.NONE,
            orientation = FoldingFeature.Orientation.HORIZONTAL,
            state = FoldingFeature.State.FLAT,
        )
        val posture = classifyDevicePosture(windowWidthDp = 840, foldingFeature = fold)
        assertEquals(DevicePosture.ExpandedLandscape, posture)
    }
}
