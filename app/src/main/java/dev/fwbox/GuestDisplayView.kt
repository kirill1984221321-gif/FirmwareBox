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
    @Volatile private var renderGeneration = 0L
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
        val token = ++renderGeneration
        renderThread = thread(name = "FirmwareBox-SurfaceView", isDaemon = true) {
            while (rendering && renderGeneration == token) {
                var canvas: Canvas? = null
                try {
                    canvas = holder.lockCanvas()
                    if (canvas != null) {
                        canvas.drawColor(Color.BLACK)
                        val w = width
                        val h = height
                        if (w > 0 && h > 0) {
                            val scale = minOf(w / Guest23.FRAME_WIDTH.toFloat(), h / Guest23.FRAME_HEIGHT.toFloat())
                            val dw = (Guest23.FRAME_WIDTH * scale).toInt()
                            val dh = (Guest23.FRAME_HEIGHT * scale).toInt()
                            val left = (w - dw) / 2
                            val top = (h - dh) / 2
                            destination.set(left, top, left + dw, top + dh)
                            Guest23.drawFrame(canvas, destination, paint)
                        }
                    }
                } catch (_: Exception) {
                    // Surface can be recreated or temporarily run out of graphics resources.
                } finally {
                    val posted = canvas
                    if (posted != null) runCatching { holder.unlockCanvasAndPost(posted) }
                }
                try { Thread.sleep(16) } catch (_: InterruptedException) { break }
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        rendering = false
        renderGeneration++
        renderThread?.interrupt()
        if (Thread.currentThread() !== renderThread) runCatching { renderThread?.join(500) }
        renderThread = null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!Guest23.booted) return true
        val pointerLimit = minOf(event.pointerCount, 10)
        val points = ArrayList<TouchProtocol.Point>(pointerLimit)
        when (event.actionMasked) {
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> Unit
            MotionEvent.ACTION_POINTER_UP -> {
                for (i in 0 until pointerLimit) if (i != event.actionIndex) points += point(event, i)
            }
            else -> for (i in 0 until pointerLimit) points += point(event, i)
        }
        Guest23.touch(points, Guest23.FRAME_WIDTH, Guest23.FRAME_HEIGHT)
        return true
    }

    private fun point(event: MotionEvent, index: Int): TouchProtocol.Point {
        val x0 = (event.getX(index) - paddingLeft).coerceAtLeast(0f)
        val y0 = (event.getY(index) - paddingTop).coerceAtLeast(0f)
        val contentWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        val contentHeight = (height - paddingTop - paddingBottom).coerceAtLeast(1)
        return TouchProtocol.mapPoint(x0, y0, contentWidth, contentHeight, Guest23.FRAME_WIDTH, Guest23.FRAME_HEIGHT, event.getPointerId(index))
    }
}
