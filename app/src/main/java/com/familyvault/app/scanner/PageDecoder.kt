package com.familyvault.app.scanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import java.io.Closeable
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Memory-safe decoding of user files into OCR-ready bitmaps:
 *  - images are down-sampled while decoding (a 48 MP photo never becomes a 190 MB bitmap),
 *    then rotated according to their EXIF orientation;
 *  - PDFs are rendered page by page on a white background at roughly 250 DPI.
 */
object PageDecoder {

    const val TARGET_MAX_DIMENSION = 2400

    fun decodeImage(context: Context, uri: Uri, maxDim: Int = TARGET_MAX_DIMENSION): Bitmap? {
        val cr = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds); Unit } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null

        val orientation = try {
            cr.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
                ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Throwable) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            else -> return bmp
        }
        val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (out !== bmp) bmp.recycle()
        return out
    }

    /** Open PDF; render pages lazily with [render]. Close when done. Throws SecurityException for password-protected files. */
    class PdfPages(context: Context, uri: Uri, private val maxPages: Int) : Closeable {
        private val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("Cannot open PDF")
        private val renderer: PdfRenderer = try {
            PdfRenderer(pfd)
        } catch (t: Throwable) {
            pfd.close()
            throw t
        }
        val totalPages: Int get() = renderer.pageCount
        val pageCount: Int get() = minOf(renderer.pageCount, maxPages)

        fun render(index: Int, maxDim: Int = TARGET_MAX_DIMENSION): Bitmap? {
            if (index !in 0 until pageCount) return null
            renderer.openPage(index).use { page ->
                // PDF units are points (1/72"). ~250 DPI, capped to maxDim on the long side.
                val scale = minOf(250f / 72f, maxDim.toFloat() / max(page.width, page.height).coerceAtLeast(1))
                val w = (page.width * scale).roundToInt().coerceAtLeast(1)
                val h = (page.height * scale).roundToInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                return bmp
            }
        }

        override fun close() {
            try { renderer.close() } catch (_: Throwable) {}
            try { pfd.close() } catch (_: Throwable) {}
        }
    }
}
