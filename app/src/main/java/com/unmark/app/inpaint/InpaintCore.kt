package com.unmark.app.inpaint

import java.util.ArrayDeque

/**
 * The actual inpainting algorithms, written against plain ARGB int arrays with no android.*
 * imports so they can be exercised on a desktop JVM. [Inpainter] is the thin Android wrapper.
 *
 * Main algorithm: exemplar-based patch inpainting (Criminisi et al., 2004). Instead of smearing
 * the nearest color into the hole, it repeatedly picks the hole-boundary pixel that sits on the
 * strongest continuing edge with the most known surroundings, finds the most similar fully-known
 * patch nearby, and copies that patch's pixels in. That continues edges and repeats real
 * texture, which nearest-fill + blur cannot do. Pure Kotlin, no ML, no native code.
 */
object InpaintCore {

    private const val PATCH_RADIUS = 4
    private const val SEARCH_RADIUS = 48
    private const val GRADIENT_FLOOR = 0.001f

    /** Grows the mask by [iterations] pixels (8-neighborhood) to swallow antialiased halos. */
    fun dilate(mask: BooleanArray, width: Int, height: Int, iterations: Int): BooleanArray {
        var current = mask
        repeat(iterations) {
            val next = current.copyOf()
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val i = y * width + x
                    if (current[i]) continue
                    var hit = false
                    for (dy in -1..1) {
                        val ny = y + dy
                        if (ny < 0 || ny >= height) continue
                        for (dx in -1..1) {
                            val nx = x + dx
                            if (nx < 0 || nx >= width) continue
                            if (current[ny * width + nx]) hit = true
                        }
                    }
                    if (hit) next[i] = true
                }
            }
            current = next
        }
        return current
    }

    /** Fills every pixel where [mask] is true, in place. */
    fun inpaint(pixels: IntArray, mask: BooleanArray, width: Int, height: Int) {
        val unknown = mask.count { it }
        if (unknown == 0 || unknown == mask.size) return

        val filler = ExemplarFiller(pixels, mask, width, height)
        filler.run()

        // Anything the patch search could not reach (no usable source patch) falls back to
        // the simple nearest-color fill so the result is never left with holes.
        val leftover = BooleanArray(mask.size) { !filler.filled[it] }
        if (leftover.any { it }) {
            nearestFill(pixels, leftover, width, height)
            smooth(pixels, leftover, width, height, 4)
        }

        softenSeam(pixels, mask, width, height)
    }

    /** Old approach, kept for the fallback path: multi-source BFS, every hole pixel takes the nearest known color. */
    fun nearestFill(pixels: IntArray, masked: BooleanArray, width: Int, height: Int) {
        val queue = ArrayDeque<Int>()
        val visited = BooleanArray(pixels.size)
        for (i in pixels.indices) {
            if (!masked[i]) {
                visited[i] = true
                queue.add(i)
            }
        }
        if (queue.isEmpty()) return
        while (queue.isNotEmpty()) {
            val idx = queue.poll()
            val x = idx % width
            val y = idx / width
            val color = pixels[idx]
            for (dy in -1..1) {
                for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    val ny = y + dy
                    if (nx < 0 || nx >= width || ny < 0 || ny >= height) continue
                    val n = ny * width + nx
                    if (!visited[n]) {
                        visited[n] = true
                        if (masked[n]) pixels[n] = color
                        queue.add(n)
                    }
                }
            }
        }
    }

    fun smooth(pixels: IntArray, masked: BooleanArray, width: Int, height: Int, passes: Int) {
        var current = pixels
        repeat(passes) {
            val next = current.copyOf()
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val idx = y * width + x
                    if (!masked[idx]) continue
                    next[idx] = average3x3(current, x, y, width, height)
                }
            }
            current = next
        }
        if (current !== pixels) System.arraycopy(current, 0, pixels, 0, pixels.size)
    }

    /**
     * One light averaging pass on only the hole pixels that touch real image content, so the
     * join between copied patches and the untouched photo doesn't show a hard line.
     */
    private fun softenSeam(pixels: IntArray, mask: BooleanArray, width: Int, height: Int) {
        val out = pixels.copyOf()
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                if (!mask[i]) continue
                var touchesKnown = false
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny < 0 || ny >= height) continue
                    for (dx in -1..1) {
                        val nx = x + dx
                        if (nx < 0 || nx >= width) continue
                        if (!mask[ny * width + nx]) touchesKnown = true
                    }
                }
                if (touchesKnown) out[i] = average3x3(pixels, x, y, width, height)
            }
        }
        System.arraycopy(out, 0, pixels, 0, pixels.size)
    }

    private fun average3x3(src: IntArray, x: Int, y: Int, width: Int, height: Int): Int {
        var a = 0; var r = 0; var g = 0; var b = 0; var count = 0
        for (dy in -1..1) {
            val ny = y + dy
            if (ny < 0 || ny >= height) continue
            for (dx in -1..1) {
                val nx = x + dx
                if (nx < 0 || nx >= width) continue
                val c = src[ny * width + nx]
                a += (c ushr 24) and 0xFF
                r += (c ushr 16) and 0xFF
                g += (c ushr 8) and 0xFF
                b += c and 0xFF
                count++
            }
        }
        return ((a / count) shl 24) or ((r / count) shl 16) or ((g / count) shl 8) or (b / count)
    }

    private class ExemplarFiller(
        val pixels: IntArray,
        mask: BooleanArray,
        val w: Int,
        val h: Int
    ) {
        private val pr = PATCH_RADIUS
        private val n = w * h

        /** Pixels that currently have a color (original known pixels plus already-synthesized ones). */
        val filled = BooleanArray(n) { !mask[it] }

        /** Pixels allowed to act as patch sources: only the original photo, never synthesized pixels. */
        private val source = filled.copyOf()

        /** Integral image counting non-source pixels, to test "is this patch entirely source" in O(1). */
        private val badSum = IntArray((w + 1) * (h + 1))

        private val confidence = FloatArray(n) { if (filled[it]) 1f else 0f }
        private val gray = FloatArray(n)
        private val priority = FloatArray(n)
        private val inFront = BooleanArray(n)
        private var front = IntArray(1024)
        private var frontSize = 0

        // Scratch buffers for the target patch's known pixels.
        private val patchSide = 2 * pr + 1
        private val tDx = IntArray(patchSide * patchSide)
        private val tDy = IntArray(patchSide * patchSide)
        private val tCol = IntArray(patchSide * patchSide)

        init {
            val stride = w + 1
            for (y in 0 until h) {
                var rowBad = 0
                for (x in 0 until w) {
                    if (!source[y * w + x]) rowBad++
                    badSum[(y + 1) * stride + x + 1] = badSum[y * stride + x + 1] + rowBad
                }
            }
            for (i in 0 until n) gray[i] = luma(pixels[i])
            for (i in 0 until n) {
                if (!filled[i] && isFrontPixel(i % w, i / w)) addToFront(i)
            }
            for (j in 0 until frontSize) {
                val i = front[j]
                priority[i] = computePriority(i % w, i / w)
            }
        }

        fun run() {
            while (true) {
                val target = popBestFrontPixel()
                if (target < 0) return
                val px = target % w
                val py = target / w

                val match = findBestSource(px, py)
                if (match < 0) return // nothing usable, leftover handled by the fallback fill
                val qx = match % w
                val qy = match / w

                val patchConfidence = patchConfidence(px, py)
                for (dy in -pr..pr) {
                    val ty = py + dy
                    if (ty < 0 || ty >= h) continue
                    for (dx in -pr..pr) {
                        val tx = px + dx
                        if (tx < 0 || tx >= w) continue
                        val t = ty * w + tx
                        if (filled[t]) continue
                        val color = pixels[(qy + dy) * w + (qx + dx)]
                        pixels[t] = color
                        gray[t] = luma(color)
                        confidence[t] = patchConfidence
                        filled[t] = true
                    }
                }

                // Only pixels near the patch can have changed front status or priority.
                val r = pr + 1
                for (ty in maxOf(0, py - r)..minOf(h - 1, py + r)) {
                    for (tx in maxOf(0, px - r)..minOf(w - 1, px + r)) {
                        val t = ty * w + tx
                        if (filled[t]) continue
                        if (isFrontPixel(tx, ty)) {
                            if (!inFront[t]) addToFront(t)
                            priority[t] = computePriority(tx, ty)
                        }
                    }
                }
            }
        }

        private fun popBestFrontPixel(): Int {
            var best = -1
            var bestPriority = -1f
            var kept = 0
            for (j in 0 until frontSize) {
                val i = front[j]
                if (filled[i]) {
                    inFront[i] = false
                    continue
                }
                front[kept++] = i
                if (priority[i] > bestPriority) {
                    bestPriority = priority[i]
                    best = i
                }
            }
            frontSize = kept
            return best
        }

        private fun addToFront(i: Int) {
            if (frontSize == front.size) front = front.copyOf(front.size * 2)
            front[frontSize++] = i
            inFront[i] = true
        }

        private fun isFrontPixel(x: Int, y: Int): Boolean {
            if (filled[y * w + x]) return false
            return (x > 0 && filled[y * w + x - 1]) ||
                (x < w - 1 && filled[y * w + x + 1]) ||
                (y > 0 && filled[(y - 1) * w + x]) ||
                (y < h - 1 && filled[(y + 1) * w + x])
        }

        private fun patchConfidence(px: Int, py: Int): Float {
            var sum = 0f
            var count = 0
            for (dy in -pr..pr) {
                val y = py + dy
                if (y < 0 || y >= h) continue
                for (dx in -pr..pr) {
                    val x = px + dx
                    if (x < 0 || x >= w) continue
                    sum += confidence[y * w + x]
                    count++
                }
            }
            return if (count == 0) 0f else sum / count
        }

        /** Priority = confidence (how much real data surrounds it) x data (does an edge run into the hole here). */
        private fun computePriority(px: Int, py: Int): Float {
            val c = patchConfidence(px, py)

            // Normal to the fill front, pointing toward the known side.
            val nx = filledValue(px + 1, py) - filledValue(px - 1, py)
            val ny = filledValue(px, py + 1) - filledValue(px, py - 1)
            val nLen = Math.sqrt((nx * nx + ny * ny).toDouble()).toFloat()

            // Strongest gradient among fully-known pixels in the patch gives the isophote direction.
            var bestGx = 0f
            var bestGy = 0f
            var bestMag = 0f
            for (dy in -pr..pr) {
                val y = py + dy
                if (y < 1 || y >= h - 1) continue
                for (dx in -pr..pr) {
                    val x = px + dx
                    if (x < 1 || x >= w - 1) continue
                    val i = y * w + x
                    if (!filled[i] || !filled[i - 1] || !filled[i + 1] || !filled[i - w] || !filled[i + w]) continue
                    val gx = (gray[i + 1] - gray[i - 1]) * 0.5f
                    val gy = (gray[i + w] - gray[i - w]) * 0.5f
                    val mag = gx * gx + gy * gy
                    if (mag > bestMag) {
                        bestMag = mag
                        bestGx = gx
                        bestGy = gy
                    }
                }
            }

            val data = if (nLen == 0f) {
                0f
            } else {
                // isophote = gradient rotated 90 degrees
                Math.abs((-bestGy) * (nx / nLen) + bestGx * (ny / nLen)) / 255f
            }
            return c * (data + GRADIENT_FLOOR)
        }

        private fun filledValue(x: Int, y: Int): Float =
            if (x < 0 || x >= w || y < 0 || y >= h) 0f else if (filled[y * w + x]) 1f else 0f

        /** Index of the center of the best-matching fully-known source patch, or -1. */
        private fun findBestSource(px: Int, py: Int): Int {
            var count = 0
            for (dy in -pr..pr) {
                val y = py + dy
                if (y < 0 || y >= h) continue
                for (dx in -pr..pr) {
                    val x = px + dx
                    if (x < 0 || x >= w) continue
                    if (filled[y * w + x]) {
                        tDx[count] = dx
                        tDy[count] = dy
                        tCol[count] = pixels[y * w + x]
                        count++
                    }
                }
            }
            if (count == 0) return -1

            val radii = intArrayOf(SEARCH_RADIUS, SEARCH_RADIUS * 3, maxOf(w, h))
            val steps = intArrayOf(1, 2, 4)
            for (pass in radii.indices) {
                val best = searchWindow(px, py, radii[pass], steps[pass], count)
                if (best >= 0) return best
            }
            return -1
        }

        private fun searchWindow(px: Int, py: Int, radius: Int, step: Int, count: Int): Int {
            val stride = w + 1
            var bestIndex = -1
            var bestSsd = Int.MAX_VALUE
            val yMin = maxOf(pr, py - radius)
            val yMax = minOf(h - 1 - pr, py + radius)
            val xMin = maxOf(pr, px - radius)
            val xMax = minOf(w - 1 - pr, px + radius)

            var qy = yMin
            while (qy <= yMax) {
                var qx = xMin
                while (qx <= xMax) {
                    // patch [qx-pr, qx+pr] x [qy-pr, qy+pr] must contain no hole/synthesized pixel
                    val x0 = qx - pr
                    val y0 = qy - pr
                    val x1 = qx + pr + 1
                    val y1 = qy + pr + 1
                    val bad = badSum[y1 * stride + x1] - badSum[y0 * stride + x1] -
                        badSum[y1 * stride + x0] + badSum[y0 * stride + x0]
                    if (bad == 0) {
                        var ssd = 0
                        var k = 0
                        while (k < count) {
                            val c = pixels[(qy + tDy[k]) * w + qx + tDx[k]]
                            val t = tCol[k]
                            val dr = ((c ushr 16) and 0xFF) - ((t ushr 16) and 0xFF)
                            val dg = ((c ushr 8) and 0xFF) - ((t ushr 8) and 0xFF)
                            val db = (c and 0xFF) - (t and 0xFF)
                            ssd += dr * dr + dg * dg + db * db
                            if (ssd >= bestSsd) break
                            k++
                        }
                        if (k == count && ssd < bestSsd) {
                            bestSsd = ssd
                            bestIndex = qy * w + qx
                        }
                    }
                    qx += step
                }
                qy += step
            }
            return bestIndex
        }

        private fun luma(c: Int): Float =
            0.299f * ((c ushr 16) and 0xFF) + 0.587f * ((c ushr 8) and 0xFF) + 0.114f * (c and 0xFF)
    }
}
