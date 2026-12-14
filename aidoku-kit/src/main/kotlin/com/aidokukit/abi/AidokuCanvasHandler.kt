package com.aidokukit.abi

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import com.aidokukit.runtime.HandleStore
import com.aidokukit.runtime.WamrEngine
import java.io.ByteArrayOutputStream
import java.lang.Float.floatToRawIntBits
import java.lang.Float.intBitsToFloat

/**
 * Implements Aidoku's `canvas` WASM host imports using Android's [Bitmap] and [Canvas].
 */
internal class AidokuCanvasHandler(
    private val handles: HandleStore,
    private val instanceHandleProvider: () -> Long,
) {
    internal data class CanvasState(
        val bitmap: Bitmap,
        val canvas: Canvas,
        val paint: Paint = Paint(Paint.ANTI_ALIAS_FLAG),
    )

    fun handle(func: String, args: IntArray): Int {
        return when (func) {
            "new_context" -> {
                val w = intBitsToFloat(args[0]).toInt().coerceAtLeast(1)
                val h = intBitsToFloat(args[1]).toInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                handles.put(CanvasState(bmp, Canvas(bmp)))
            }
            "set_transform" -> {
                val st = handles.getTyped<CanvasState>(args[0]) ?: return -1
                val tx = intBitsToFloat(args[1])
                val ty = intBitsToFloat(args[2])
                val sx = intBitsToFloat(args[3])
                val sy = intBitsToFloat(args[4])
                val rot = intBitsToFloat(args[5])
                st.canvas.save()
                st.canvas.translate(tx, ty)
                st.canvas.scale(sx, sy)
                st.canvas.rotate(Math.toDegrees(rot.toDouble()).toFloat())
                0
            }
            "copy_image" -> {
                val st = handles.getTyped<CanvasState>(args[0]) ?: return -1
                val img = handles.getTyped<Bitmap>(args[1]) ?: return -3
                val sx = intBitsToFloat(args[2]).toInt()
                val sy = intBitsToFloat(args[3]).toInt()
                val sw = intBitsToFloat(args[4]).toInt()
                val sh = intBitsToFloat(args[5]).toInt()
                val dx = intBitsToFloat(args[6])
                val dy = intBitsToFloat(args[7])
                val dw = intBitsToFloat(args[8])
                val dh = intBitsToFloat(args[9])
                val srcRect = Rect(sx, sy, sx + sw, sy + sh)
                val dstRect = RectF(dx, dy, dx + dw, dy + dh)
                st.canvas.drawBitmap(img, srcRect, dstRect, st.paint)
                0
            }
            "draw_image" -> {
                val st = handles.getTyped<CanvasState>(args[0]) ?: return -1
                val img = handles.getTyped<Bitmap>(args[1]) ?: return -3
                val dx = intBitsToFloat(args[2])
                val dy = intBitsToFloat(args[3])
                val dw = intBitsToFloat(args[4])
                val dh = intBitsToFloat(args[5])
                val dstRect = RectF(dx, dy, dx + dw, dy + dh)
                st.canvas.drawBitmap(img, null, dstRect, st.paint)
                0
            }
            "fill" -> {
                val st = handles.getTyped<CanvasState>(args[0]) ?: return -1
                val r = (intBitsToFloat(args[2]) * 255f).toInt().coerceIn(0, 255)
                val g = (intBitsToFloat(args[3]) * 255f).toInt().coerceIn(0, 255)
                val b = (intBitsToFloat(args[4]) * 255f).toInt().coerceIn(0, 255)
                val a = (intBitsToFloat(args[5]) * 255f).toInt().coerceIn(0, 255)
                st.paint.style = Paint.Style.FILL
                st.paint.color = Color.argb(a, r, g, b)
                st.canvas.drawRect(0f, 0f, st.bitmap.width.toFloat(), st.bitmap.height.toFloat(), st.paint)
                0
            }
            "stroke" -> 0
            "draw_text" -> {
                val st = handles.getTyped<CanvasState>(args[0]) ?: return -1
                val text = readUtf8(args[1], args[2])
                val size = intBitsToFloat(args[3])
                val x = intBitsToFloat(args[4])
                val y = intBitsToFloat(args[5])
                val typeface = handles.getTyped<Typeface>(args[6]) ?: Typeface.DEFAULT
                val r = (intBitsToFloat(args[7]) * 255f).toInt().coerceIn(0, 255)
                val g = (intBitsToFloat(args[8]) * 255f).toInt().coerceIn(0, 255)
                val b = (intBitsToFloat(args[9]) * 255f).toInt().coerceIn(0, 255)
                val a = (intBitsToFloat(args[10]) * 255f).toInt().coerceIn(0, 255)
                st.paint.typeface = typeface
                st.paint.textSize = size
                st.paint.color = Color.argb(a, r, g, b)
                st.canvas.drawText(text, x, y, st.paint)
                0
            }
            "get_image" -> {
                val st = handles.getTyped<CanvasState>(args[0]) ?: return -1
                val copy = st.bitmap.copy(Bitmap.Config.ARGB_8888, false)
                handles.put(copy)
            }
            "new_font" -> handles.put(Typeface.create(readUtf8(args[0], args[1]), Typeface.NORMAL))
            "system_font" -> {
                val style = if (args[0] >= 5) Typeface.BOLD else Typeface.NORMAL
                handles.put(Typeface.defaultFromStyle(style))
            }
            "load_font" -> handles.put(Typeface.DEFAULT)
            "new_image" -> {
                val bytes = WamrEngine.nativeReadMemory(instanceHandleProvider(), args[0], args[1])
                    ?: return -2
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return -3
                handles.put(bmp)
            }
            "get_image_data" -> {
                val img = handles.getTyped<Bitmap>(args[0]) ?: return -3
                val out = ByteArrayOutputStream()
                img.compress(Bitmap.CompressFormat.PNG, 100, out)
                handles.put(out.toByteArray())
            }
            "get_image_width" -> {
                val img = handles.getTyped<Bitmap>(args[0])
                floatToRawIntBits(img?.width?.toFloat() ?: 0f)
            }
            "get_image_height" -> {
                val img = handles.getTyped<Bitmap>(args[0])
                floatToRawIntBits(img?.height?.toFloat() ?: 0f)
            }
            else -> -1
        }
    }

    private fun readUtf8(ptr: Int, len: Int): String {
        if (ptr <= 0 || len <= 0) return ""
        val bytes = WamrEngine.nativeReadMemory(instanceHandleProvider(), ptr, len) ?: return ""
        return bytes.toString(Charsets.UTF_8)
    }
}
