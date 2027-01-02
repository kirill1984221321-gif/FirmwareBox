package dev.fwbox

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Linux 32-bit input_event records used by the Android 2.3 guest. */
internal object TouchProtocol {
    data class Point(val x: Int, val y: Int, val id: Int = 0)

    fun mapPoint(
        x: Float, y: Float, viewWidth: Int, viewHeight: Int, guestWidth: Int, guestHeight: Int, pointerId: Int = 0
    ): Point {
        require(viewWidth > 0 && viewHeight > 0 && guestWidth > 0 && guestHeight > 0)
        val scale = minOf(viewWidth / guestWidth.toFloat(), viewHeight / guestHeight.toFloat())
        val left = (viewWidth - guestWidth * scale) / 2f
        val top = (viewHeight - guestHeight * scale) / 2f
        return Point(
            ((x - left) / scale).toInt().coerceIn(0, guestWidth - 1),
            ((y - top) / scale).toInt().coerceIn(0, guestHeight - 1),
            pointerId.coerceIn(0, 31)
        )
    }

    fun encode(points: List<Point>, width: Int, height: Int): ByteArray {
        require(width > 0 && height > 0)
        require(points.size <= 10) { "Android input supports at most 10 contacts" }
        val bytes = ByteBuffer.allocate((points.size * 5 + 1) * 16).order(ByteOrder.LITTLE_ENDIAN)
        fun event(type: Int, code: Int, value: Int) {
            bytes.putInt(0).putInt(0).putShort(type.toShort()).putShort(code.toShort()).putInt(value)
        }
        points.forEach { point ->
            event(3, 0x39, point.id.coerceIn(0, 31)) // ABS_MT_TRACKING_ID (Android 2.3 protocol A)\n            event(3, 0x30, 8) // ABS_MT_TOUCH_MAJOR
            event(3, 0x35, point.x.coerceIn(0, width - 1))
            event(3, 0x36, point.y.coerceIn(0, height - 1))
            event(0, 2, 0) // SYN_MT_REPORT
        }
        event(0, 0, 0) // SYN_REPORT; empty point list releases all contacts
        return bytes.array().copyOf(bytes.position())
    }
}
