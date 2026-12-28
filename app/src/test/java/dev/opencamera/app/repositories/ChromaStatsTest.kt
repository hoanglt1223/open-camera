/*
 * SPDX-FileCopyrightText: Open Camera contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.opencamera.app.repositories

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ChromaStatsTest {
    private fun bytes(n: Int, f: (Int) -> Int) = ByteArray(n) { f(it).coerceIn(0, 255).toByte() }

    @Test
    fun monoFrameHasNoChroma() {
        val neutral = bytes(1000) { 128 }
        assertEquals(0f, ChromaStats.chroma(neutral, neutral))
        assertFalse(StopResult("1x", "0", 1f, true, chroma = 0f).colour!!)
    }

    @Test
    fun noisyGreySceneFromColourSensorCountsAsColour() {
        val r = Random(1)
        val u = bytes(1000) { 128 + r.nextInt(-3, 4) }
        val v = bytes(1000) { 128 + r.nextInt(-3, 4) }
        assertTrue(ChromaStats.chroma(u, v) >= ChromaStats.COLOUR_THRESHOLD)
    }

    @Test
    fun saturatedSceneIsStronglyColoured() {
        val u = bytes(1000) { 90 }
        val v = bytes(1000) { 180 }
        assertEquals(90f, ChromaStats.chroma(u, v), 0.1f)
    }

    @Test
    fun emptyPlanesAndMissingFrames() {
        assertEquals(0f, ChromaStats.chroma(ByteArray(0), ByteArray(0)))
        assertEquals(0f, ChromaStats.mean(ByteArray(0)))
        assertNull(StopResult("2", "0", 2f, false, error = "camera error 3").colour)
    }

    @Test
    fun resultJsonCarriesVerdict() {
        val json = StopResult("0.6", "3", 1f, true, chroma = 5.2f, luma = 101f, millis = 900).toJson()
        assertEquals("3", json.getString("cameraId"))
        assertTrue(json.getBoolean("colour"))
        assertFalse(json.has("error"))
    }
}
