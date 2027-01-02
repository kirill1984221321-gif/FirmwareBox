package dev.fwbox

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.concurrent.thread

/** Dedicated SurfaceView renderer: no per-frame Compose recomposition or ImageBitmap conversion. */
internal class GuestDisplayView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {
    @Volatile private var rendering = false
    private var renderThread: Thread? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val destination = Rect()

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (rendering) return
        rendering = true
        renderThread = thread(name = "FirmwareBox-SurfaceView", isDaemon = true) {
            while (rendering) {
                var canvas: Canvas? = null
                try {
                    canvas = holder.lockCanvas()
                    if (canvas != null) {
                        canvas.drawColor(Color.BLACK)
                        val w = width
                        val h = height
                        if (w > 0 && h > 0) {
                            val scale = minOf(w / 480f, h / 800f)
                            val dw = (480 * scale).toInt()
                            val dh = (800 * scale).toInt()
                            val left = (w - dw) / 2
                            val top = (h - dh) / 2
                            destination.set(left, top, left + dw, top + dh)
                            Guest23.drawFrame(canvas, destination, paint)
                        }
                    }
                } catch (_: IllegalArgumentException) {
                    // Surface can be recreated while a frame is being posted.
                } finally {
                    if (canvas != null) runCatching { holder.unlockCanvasAndPost(canvas) }
                }
                try { Thread.sleep(16) } catch (_: InterruptedException) { break }
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        rendering = false
        renderThread?.interrupt()
        if (Thread.currentThread() !== renderThread) runCatching { renderThread?.join(500) }
        renderThread = null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!Guest23.booted) return true
        val points = ArrayList<TouchProtocol.Point>(event.pointerCount)
        when (event.actionMasked) {
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> Unit
            MotionEvent.ACTION_POINTER_UP -> {
                for (i in 0 until event.pointerCount) if (i != event.actionIndex) points += point(event, i)
            }
            else -> for (i in 0 until event.pointerCount) points += point(event, i)
        }
        Guest23.touch(points, 480, 800)
        return true
    }

    private fun point(event: MotionEvent, index: Int): TouchProtocol.Point {
        val x0 = (event.getX(index) - paddingLeft).coerceAtLeast(0f)
        val y0 = (event.getY(index) - paddingTop).coerceAtLeast(0f)
        val contentWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        val contentHeight = (height - paddingTop - paddingBottom).coerceAtLeast(1)
        val scale = minOf(contentWidth / 480f, contentHeight / 800f)
        val renderedWidth = 480f * scale
        val renderedHeight = 800f * scale
        val left = (contentWidth - renderedWidth) / 2f
        val top = (contentHeight - renderedHeight) / 2f
        return TouchProtocol.Point(
            ((x0 - left) / scale).toInt().coerceIn(0, 479),
            ((y0 - top) / scale).toInt().coerceIn(0, 799)
        )
    }
}
