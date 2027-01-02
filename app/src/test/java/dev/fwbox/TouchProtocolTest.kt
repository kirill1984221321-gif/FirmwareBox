package dev.fwbox

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchProtocolTest {
    private fun events(bytes: ByteArray): List<Triple<Int, Int, Int>> {
        assertEquals(0, bytes.size % 16)
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return buildList {
            while (b.remaining() >= 16) {
                b.int; b.int
                add(Triple(b.short.toInt() and 0xffff, b.short.toInt() and 0xffff, b.int))
            }
        }
    }

    @Test fun emptyFrameReleasesAllContacts() {
        val result = events(TouchProtocol.encode(emptyList(), 480, 800))
        assertEquals(listOf(Triple(0, 0, 0)), result)
    }

    @Test fun oneFingerProducesCompleteProtocolAFrame() {
        val result = events(TouchProtocol.encode(listOf(TouchProtocol.Point(12, 34)), 480, 800))
        assertEquals(6, result.size)
        assertEquals(Triple(3, 0x39, 0), result[0])
        assertEquals(Triple(3, 0x30, 8), result[1])
        assertEquals(Triple(3, 0x35, 12), result[2])
        assertEquals(Triple(3, 0x36, 34), result[3])
        assertEquals(Triple(0, 2, 0), result[4])
        assertEquals(Triple(0, 0, 0), result[5])
    }

    @Test fun multipleFingersAreSeparatedAndFrameIsTerminated() {
        val result = events(TouchProtocol.encode(
            listOf(TouchProtocol.Point(20, 30, 0), TouchProtocol.Point(400, 700, 1)), 480, 800
        ))
        assertEquals(11, result.size)
        assertEquals(Triple(0, 2, 0), result[4])
        assertEquals(Triple(3, 0x39, 1), result[5])
        assertEquals(Triple(3, 0x35, 400), result[7])
        assertEquals(Triple(0, 2, 0), result[9])
        assertEquals(Triple(0, 0, 0), result[10])
    }

    @Test fun coordinatesAreClampedToCurrentGuestResolution() {
        val result = events(TouchProtocol.encode(
            listOf(TouchProtocol.Point(-100, 9000)), 320, 480
        ))
        assertEquals(Triple(3, 0x35, 0), result[2])
        assertEquals(Triple(3, 0x36, 479), result[3])
    }

    @Test fun mapsTouchForWideAndTallViewsWithoutStretching() {
        assertEquals(TouchProtocol.Point(0, 0), TouchProtocol.mapPoint(60f, 0f, 600, 800, 480, 800))
        assertEquals(TouchProtocol.Point(479, 799), TouchProtocol.mapPoint(540f, 800f, 600, 800, 480, 800))
        assertEquals(TouchProtocol.Point(240, 400), TouchProtocol.mapPoint(300f, 400f, 600, 800, 480, 800))
        assertEquals(TouchProtocol.Point(0, 0), TouchProtocol.mapPoint(0f, 133f, 320, 800, 480, 800))
        assertEquals(TouchProtocol.Point(479, 799, 7), TouchProtocol.mapPoint(320f, 667f, 320, 800, 480, 800, 7))
    }

    @Test fun mapsMultipleGuestFramebufferResolutions() {
        assertEquals(TouchProtocol.Point(160, 240),
            TouchProtocol.mapPoint(180f, 320f, 360, 640, 320, 480))
        assertEquals(TouchProtocol.Point(270, 480),
            TouchProtocol.mapPoint(180f, 320f, 360, 640, 540, 960))
    }

    @Test fun rejectsInvalidViewDimensions() {
        assertTrue(runCatching { TouchProtocol.mapPoint(0f, 0f, 0, 800, 480, 800) }.isFailure)
        assertTrue(runCatching { TouchProtocol.mapPoint(0f, 0f, 320, 800, 0, 800) }.isFailure)
    }

    @Test fun rejectsInvalidResolutionAndTooManyContacts() {
        assertTrue(runCatching { TouchProtocol.encode(emptyList(), 0, 800) }.isFailure)
        assertTrue(runCatching {
            TouchProtocol.encode(List(11) { TouchProtocol.Point(0, 0) }, 480, 800)
        }.isFailure)
    }
}
