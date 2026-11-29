// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import de.patrick_banholzer.wakepanel.integration.BasicAuth
import de.patrick_banholzer.wakepanel.integration.DeviceInfo
import de.patrick_banholzer.wakepanel.integration.Discovery
import de.patrick_banholzer.wakepanel.integration.HttpHead
import de.patrick_banholzer.wakepanel.integration.Keys
import de.patrick_banholzer.wakepanel.sensing.Nv21
import de.patrick_banholzer.wakepanel.sensing.Nv21Ops
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.util.Base64

class CameraPicturesTest {
    // 4x2 image: Y = 1..8 row by row; one V/U pair per 2x2 block: (V1,U1) (V2,U2).
    private val y = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
    private val img = Nv21(y + byteArrayOf(11, 21, 12, 22), 4, 2)

    @Test
    fun rotation90TurnsClockwise() {
        val r = Nv21Ops.rotate(img, 90)
        assertEquals(2, r.width)
        assertEquals(4, r.height)
        // Left column (5 over 1) becomes the top row, read right to left.
        assertArrayEquals(byteArrayOf(5, 1, 6, 2, 7, 3, 8, 4), r.data.copyOfRange(0, 8))
        assertArrayEquals(byteArrayOf(11, 21, 12, 22), r.data.copyOfRange(8, 12))
    }

    @Test
    fun rotation180And270() {
        val half = Nv21Ops.rotate(img, 180)
        assertArrayEquals(byteArrayOf(8, 7, 6, 5, 4, 3, 2, 1, 12, 22, 11, 21), half.data)
        val r = Nv21Ops.rotate(img, 270)
        assertArrayEquals(byteArrayOf(4, 8, 3, 7, 2, 6, 1, 5, 12, 22, 11, 21), r.data)
        // Four quarter turns are no turn.
        var back = img
        repeat(4) { back = Nv21Ops.rotate(back, 90) }
        assertArrayEquals(img.data, back.data)
    }

    @Test
    fun planesWithPaddingAndInterleavedChroma() {
        // Y rows padded to 6 bytes; U and V share one buffer with pixel stride 2 (the common layout).
        val yb = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 0, 0, 5, 6, 7, 8, 0, 0))
        val vu = ByteBuffer.wrap(byteArrayOf(11, 21, 12, 22))
        val u = ByteBuffer.wrap(byteArrayOf(21, 0, 22, 0))
        val out = Nv21Ops.fromYuv420(
            4, 2,
            Nv21Ops.Plane(yb, 6, 1),
            Nv21Ops.Plane(u, 4, 2),
            Nv21Ops.Plane(vu, 4, 2),
        )
        assertArrayEquals(img.data, out.data)
    }

    @Test
    fun httpHeadAndBasicAuth() {
        val raw = "GET /stream.mjpeg?x=1 HTTP/1.1\r\nHost: panel\r\nAuthorization: Basic " +
            Base64.getEncoder().encodeToString("wakepanel:s3cret".toByteArray()) + "\r\n\r\n"
        val head = HttpHead.read(ByteArrayInputStream(raw.toByteArray()))!!
        assertEquals("GET", head.method)
        assertEquals("/stream.mjpeg", head.path)
        assertTrue(BasicAuth.matches(head.headers["authorization"], "wakepanel", "s3cret"))
        assertFalse(BasicAuth.matches(head.headers["authorization"], "wakepanel", "s3cre"))
        assertFalse(BasicAuth.matches(null, "wakepanel", "s3cret"))
        assertFalse(BasicAuth.matches("Basic !!!", "wakepanel", "s3cret"))
        assertNull(HttpHead.read(ByteArrayInputStream("\u0016\u0003\u0001garbage\r\n\r\n".toByteArray())))
    }

    @Test
    fun cameraEntityOnlyWithPictures() {
        val d = DeviceInfo("wp_1", "P", "M", "X", "1", hasLightSensor = false)
        assertFalse(JSONObject(Discovery.payload(d) { it }).getJSONObject("components").has(Keys.CAMERA))
        val camera = JSONObject(Discovery.payload(d.copy(hasCamera = true)) { it }).getJSONObject("components").getJSONObject(Keys.CAMERA)
        assertEquals("camera", camera.getString("platform"))
        assertEquals("wakepanel/wp_1/camera", camera.getString("topic"))
    }
}
