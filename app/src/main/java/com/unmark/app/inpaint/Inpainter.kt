package com.unmark.app.inpaint

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lightweight, fully on-device inpainting. No native libraries, no bundled ML weights,
 * which keeps the app small and avoids anything F-Droid would need to vet as a binary blob.
 *
 * The algorithm itself lives in [InpaintCore] (exemplar-based patch inpainting: edges and
 * texture from the surrounding photo are copied into the hole, rather than smeared). This
 * wrapper does the Android-specific work:
 *
 * - Only the area around the painted mask (plus some surrounding context to copy from) is
 *   processed, so small marks like corner watermarks are handled at full resolution.
 * - If that area is still large it is processed at a reduced size and scaled back, and only the
 *   painted pixels are replaced, so the rest of the photo keeps its original detail.
 * - The mask is grown a few pixels first, because antialiased logo/text edges otherwise leave a
 *   faint halo of the original watermark.
 */
object Inpainter {

    /** Longest side of the working area; larger areas are shrunk for processing. */
    private const val MAX_WORK_DIMENSION = 720

    /** Extra photo kept around the mask so there is real texture to copy from. */
    private const val CONTEXT_MARGIN = 80

    /** How far (in work-resolution pixels) the mask is grown to cover antialiased edges. */
    private const val DILATE_PIXELS = 3

    private const val MASK_ALPHA_THRESHOLD = 32

    suspend fun inpaint(source: Bitmap, mask: Bitmap): Bitmap = withContext(Dispatchers.Default) {
        require(mask.width == source.width && mask.height == source.height) {
            "Mask dimensions must match the source image"
        }

        val width = source.width
        val height = source.height
        val maskPixels = IntArray(width * height)
        mask.getPixels(maskPixels, 0, width, 0, 0, width, height)

        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (((maskPixels[y * width + x] ushr 24) and 0xFF) > MASK_ALPHA_THRESHOLD) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        val result = source.copy(Bitmap.Config.ARGB_8888, true) ?: return@withContext source
        if (maxX < 0) return@withContext result // nothing painted

        val cropLeft = max(0, minX - CONTEXT_MARGIN)
        val cropTop = max(0, minY - CONTEXT_MARGIN)
        val cropRight = min(width, maxX + 1 + CONTEXT_MARGIN)
        val cropBottom = min(height, maxY + 1 + CONTEXT_MARGIN)
        val cw = cropRight - cropLeft
        val ch = cropBottom - cropTop

        val cropPixels = IntArray(cw * ch)
        result.getPixels(cropPixels, 0, cw, cropLeft, cropTop, cw, ch)
        val cropMask = BooleanArray(cw * ch)
        for (y in 0 until ch) {
            for (x in 0 until cw) {
                val a = (maskPixels[(cropTop + y) * width + cropLeft + x] ushr 24) and 0xFF
                cropMask[y * cw + x] = a > MASK_ALPHA_THRESHOLD
            }
        }

        val scale = min(1f, MAX_WORK_DIMENSION.toFloat() / max(cw, ch))
        if (scale >= 1f) {
            val grown = InpaintCore.dilate(cropMask, cw, ch, DILATE_PIXELS)
            InpaintCore.inpaint(cropPixels, grown, cw, ch)
            result.setPixels(cropPixels, 0, cw, cropLeft, cropTop, cw, ch)
        } else {
            val ww = max(1, (cw * scale).roundToInt())
            val wh = max(1, (ch * scale).roundToInt())

            val cropBitmap = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
            cropBitmap.setPixels(cropPixels, 0, cw, 0, 0, cw, ch)
            val workBitmap = Bitmap.createScaledBitmap(cropBitmap, ww, wh, true)
            val workPixels = IntArray(ww * wh)
            workBitmap.getPixels(workPixels, 0, ww, 0, 0, ww, wh)

            // Every painted source pixel marks its work-resolution pixel, so the hole is never undercovered.
            val workMask = BooleanArray(ww * wh)
            for (y in 0 until ch) {
                for (x in 0 until cw) {
                    if (cropMask[y * cw + x]) {
                        val wx = min(ww - 1, (x * scale).toInt())
                        val wy = min(wh - 1, (y * scale).toInt())
                        workMask[wy * ww + wx] = true
                    }
                }
            }
            val grownWork = InpaintCore.dilate(workMask, ww, wh, DILATE_PIXELS)
            InpaintCore.inpaint(workPixels, grownWork, ww, wh)

            val filledBitmap = Bitmap.createBitmap(ww, wh, Bitmap.Config.ARGB_8888)
            filledBitmap.setPixels(workPixels, 0, ww, 0, 0, ww, wh)
            val upscaled = Bitmap.createScaledBitmap(filledBitmap, cw, ch, true)
            val upPixels = IntArray(cw * ch)
            upscaled.getPixels(upPixels, 0, cw, 0, 0, cw, ch)

            // Only replace pixels the user painted (grown by the same margin at full size).
            val grownFull = InpaintCore.dilate(cropMask, cw, ch, ceil(DILATE_PIXELS / scale).toInt())
            for (i in cropPixels.indices) {
                if (grownFull[i]) cropPixels[i] = upPixels[i]
            }
            result.setPixels(cropPixels, 0, cw, cropLeft, cropTop, cw, ch)
        }

        result
    }
}
