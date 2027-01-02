package dev.fwbox

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Linux 32-bit input_event records used by the Android 2.3 guest. */
internal object TouchProtocol {
    data class Point(val x: Int, val y: Int)

    fun encode(points: List<Point>, width: Int, height: Int): ByteArray {
        require(width > 0 && height > 0)
        require(points.size <= 10) { "Android input supports at most 10 contacts" }
        val bytes = ByteBuffer.allocate((points.size * 4 + 1) * 16).order(ByteOrder.LITTLE_ENDIAN)
        fun event(type: Int, code: Int, value: Int) {
            bytes.putInt(0).putInt(0).putShort(type.toShort()).putShort(code.toShort()).putInt(value)
        }
        points.forEach { point ->
            event(3, 0x30, 8) // ABS_MT_TOUCH_MAJOR
            event(3, 0x35, point.x.coerceIn(0, width - 1))
            event(3, 0x36, point.y.coerceIn(0, height - 1))
            event(0, 2, 0) // SYN_MT_REPORT
        }
        event(0, 0, 0) // SYN_REPORT; empty point list releases all contacts
        return bytes.array().copyOf(bytes.position())
    }
}
