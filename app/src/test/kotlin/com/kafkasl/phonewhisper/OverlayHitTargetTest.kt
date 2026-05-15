package com.kafkasl.phonewhisper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayHitTargetTest {
    @Test fun `idle touch window is small and centered on visual overlay`() {
        val layout = OverlayWindowLayout.touchRect(
            visualX = 100,
            visualY = 200,
            visualSize = 128,
            touchSize = 60,
            centerOffsetX = 0
        )

        assertEquals(134, layout.x)
        assertEquals(234, layout.y)
        assertEquals(60, layout.size)
    }

    @Test fun `retry touch windows follow translated visual buttons`() {
        val primary = OverlayWindowLayout.touchRect(100, 200, 128, 60, 34)
        val cancel = OverlayWindowLayout.touchRect(100, 200, 128, 60, -34)

        assertEquals(168, primary.x)
        assertEquals(100, cancel.x)
    }

    @Test fun `touch target keeps minimum size when button is small`() {
        assertEquals(
            56,
            OverlayWindowLayout.touchSize(
                buttonSize = 24,
                tolerance = 4,
                minimumTouchSize = 56,
                visualButtonSize = 24,
                maximumTouchSize = 128
            )
        )
    }

    @Test fun `touch target grows with larger visual button`() {
        assertEquals(
            106,
            OverlayWindowLayout.touchSize(
                buttonSize = 44,
                tolerance = 8,
                minimumTouchSize = 56,
                visualButtonSize = 106,
                maximumTouchSize = 128
            )
        )
    }

    @Test fun `right edge retry clamp keeps retry and cancel touch windows onscreen`() {
        val visual = OverlayWindowLayout.clampVisualOrigin(
            proposedX = 986,
            proposedY = 500,
            screenWidth = 1080,
            screenHeight = 2400,
            visualSize = 128,
            touchSpecs = listOf(
                OverlayWindowLayout.TouchSpec(centerOffsetX = 34, size = 60),
                OverlayWindowLayout.TouchSpec(centerOffsetX = -34, size = 60)
            )
        )

        val retry = OverlayWindowLayout.touchRect(visual.x, visual.y, 128, 60, 34)
        val cancel = OverlayWindowLayout.touchRect(visual.x, visual.y, 128, 60, -34)
        assertRectFullyInside(retry, screenWidth = 1080, screenHeight = 2400)
        assertRectFullyInside(cancel, screenWidth = 1080, screenHeight = 2400)
        assertEquals(952, visual.x)
    }

    @Test fun `drag release keeps arbitrary dropped coordinates instead of snapping to edge`() {
        val visual = OverlayWindowLayout.dragReleaseVisualOrigin(
            proposedX = 321,
            proposedY = 654,
            screenWidth = 1080,
            screenHeight = 2400,
            visualSize = 128
        )

        assertEquals(321, visual.x)
        assertEquals(654, visual.y)
    }

    @Test fun `drag release clamps active touch target close to screen edges`() {
        val visual = OverlayWindowLayout.clampVisualOrigin(
            proposedX = 1100,
            proposedY = 2450,
            screenWidth = 1080,
            screenHeight = 2400,
            visualSize = 128,
            touchSpecs = listOf(
                OverlayWindowLayout.TouchSpec(centerOffsetX = 0, size = 60)
            )
        )

        val touch = OverlayWindowLayout.touchRect(visual.x, visual.y, 128, 60, 0)
        assertRectFullyInside(touch, screenWidth = 1080, screenHeight = 2400)
        assertEquals(986, visual.x)
        assertEquals(2306, visual.y)
    }

    @Test fun `left edge retry clamp keeps retry and cancel touch windows onscreen`() {
        val visual = OverlayWindowLayout.clampVisualOrigin(
            proposedX = 8,
            proposedY = 500,
            screenWidth = 1080,
            screenHeight = 2400,
            visualSize = 128,
            touchSpecs = listOf(
                OverlayWindowLayout.TouchSpec(centerOffsetX = 34, size = 60),
                OverlayWindowLayout.TouchSpec(centerOffsetX = -34, size = 60)
            )
        )

        val retry = OverlayWindowLayout.touchRect(visual.x, visual.y, 128, 60, 34)
        val cancel = OverlayWindowLayout.touchRect(visual.x, visual.y, 128, 60, -34)
        assertRectFullyInside(retry, screenWidth = 1080, screenHeight = 2400)
        assertRectFullyInside(cancel, screenWidth = 1080, screenHeight = 2400)
        assertEquals(8, visual.x)
    }

    @Test fun `vertical clamp keeps enlarged recording target onscreen near top edge`() {
        val visual = OverlayWindowLayout.clampVisualOrigin(
            proposedX = 500,
            proposedY = -100,
            screenWidth = 1080,
            screenHeight = 2400,
            visualSize = 128,
            touchSpecs = listOf(
                OverlayWindowLayout.TouchSpec(centerOffsetX = 0, size = 106)
            )
        )

        val recording = OverlayWindowLayout.touchRect(visual.x, visual.y, 128, 106, 0)
        assertRectFullyInside(recording, screenWidth = 1080, screenHeight = 2400)
        assertEquals(-11, visual.y)
    }

    @Test fun `vertical clamp keeps enlarged recording target onscreen near bottom edge`() {
        val visual = OverlayWindowLayout.clampVisualOrigin(
            proposedX = 500,
            proposedY = 2380,
            screenWidth = 1080,
            screenHeight = 2400,
            visualSize = 128,
            touchSpecs = listOf(
                OverlayWindowLayout.TouchSpec(centerOffsetX = 0, size = 106)
            )
        )

        val recording = OverlayWindowLayout.touchRect(visual.x, visual.y, 128, 106, 0)
        assertRectFullyInside(recording, screenWidth = 1080, screenHeight = 2400)
        assertEquals(2283, visual.y)
    }

    @Test fun `touchable flag policy disables primary target only while transcribing`() {
        assertTrue(OverlayWindowLayout.isPrimaryTouchable(isTranscribing = false))
        assertFalse(OverlayWindowLayout.isPrimaryTouchable(isTranscribing = true))
    }

    private fun assertRectFullyInside(
        rect: OverlayWindowLayout.Rect,
        screenWidth: Int,
        screenHeight: Int
    ) {
        assertTrue("left ${rect.x}", rect.x >= 0)
        assertTrue("top ${rect.y}", rect.y >= 0)
        assertTrue("right ${rect.x + rect.size}", rect.x + rect.size <= screenWidth)
        assertTrue("bottom ${rect.y + rect.size}", rect.y + rect.size <= screenHeight)
    }
}
