package com.indriverradar.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayPointerConfigTest {

    @Test
    fun `resolvedBounds usa dimensiones explicitas o centro legado y respeta pantalla`() {
        val explicit = OverlayPointerState(enabled = true, x = 800, y = 1800, width = 220, height = 140)
        val bounds = explicit.resolvedBounds(
            defaultWidth = 160,
            defaultHeight = 120,
            defaultCenterX = 540,
            defaultCenterY = 1200,
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(800, bounds.left)
        assertEquals(1800, bounds.top)
        assertEquals(1020, bounds.right)
        assertEquals(1940, bounds.bottom)
        assertEquals(220, bounds.width)
        assertEquals(140, bounds.height)

        val legacyCenter = OverlayPointerState(enabled = true, x = 900, y = 1900)
        val legacyBounds = legacyCenter.resolvedBounds(
            defaultWidth = 160,
            defaultHeight = 120,
            defaultCenterX = 540,
            defaultCenterY = 1200,
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(820, legacyBounds.left)
        assertEquals(1840, legacyBounds.top)
        assertEquals(980, legacyBounds.right)
        assertEquals(1960, legacyBounds.bottom)
    }

    @Test
    fun `clampPoint y samplePoint nunca salen del rectangulo y respetan hintY`() {
        val rect = OverlayPointerBounds(left = 700, top = 1600, right = 940, bottom = 1760)
        assertTrue(rect.contains(820, 1680))
        assertFalse(rect.contains(699, 1680))

        val (cx, cy) = rect.clampPoint(px = 1200f, py = 1200f, insetPx = 8)
        assertTrue(cx in 708f..932f)
        assertTrue(cy in 1608f..1752f)

        val (sx0, sy0) = rect.samplePoint(attemptIndex = 0, hintY = 1715f, insetPx = 8)
        assertTrue(sx0 in 708f..932f)
        assertEquals(1715f, sy0, 0.01f)

        val (sxOutHint, syOutHint) = rect.samplePoint(attemptIndex = 0, hintY = 1200f, insetPx = 8)
        assertTrue(sxOutHint in 708f..932f)
        assertEquals(1680f, syOutHint, 0.01f)

        for (attempt in 0..4) {
            val (px, py) = rect.samplePoint(attemptIndex = attempt, hintY = null, insetPx = 8)
            assertTrue(px in 708f..932f)
            assertTrue(py in 1608f..1752f)
        }
    }

    @Test
    fun `sampleSafePoint ignora botones cercanos excluidos aunque el rectangulo los roce o cubra parcialmente`() {
        val rect = OverlayPointerBounds(left = 700, top = 1600, right = 1040, bottom = 1920)
        val acceptBtn = OverlayPointerBounds(left = 40, top = 1520, right = 1030, bottom = 1660)
        val priceChip = OverlayPointerBounds(left = 560, top = 1680, right = 840, bottom = 1810)
        val closeBtn = OverlayPointerBounds(left = 40, top = 1840, right = 1030, bottom = 1960)
        val excluded = listOf(acceptBtn, priceChip, closeBtn)

        for (attempt in 0..5) {
            val pt = rect.sampleSafePoint(
                attemptIndex = attempt,
                hintY = 1745f,
                excludedRects = excluded,
                marginPx = 8,
                insetPx = 4
            )
            assertTrue(pt != null)
            val (px, py) = pt!!
            assertTrue(rect.isPointSafe(px, py, excluded, marginPx = 8))
            assertTrue(px > 848f)
            assertTrue(py in 1669f..1831f)
        }

        val fullyCovered = rect.sampleSafePoint(
            attemptIndex = 0,
            hintY = 1745f,
            excludedRects = listOf(rect),
            marginPx = 8,
            insetPx = 4
        )
        assertEquals(null, fullyCovered)
    }
}
