package me.leaver.rexpocket.scan

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import me.leaver.rexpocket.core.PairingCode
import me.leaver.rexpocket.core.QrDecoder

internal sealed interface QrScanResult {
    data class Valid(val address: String) : QrScanResult
    data object Invalid : QrScanResult
}

/**
 * Reads each camera frame's brightness plane for a Rex pairing QR code and hands the result to
 * [onResult]. Reuses one luma buffer and one [QrDecoder] on the analyzer thread, and stops
 * decoding immediately once a valid server address is found or [stop] is called.
 */
internal class QrAnalyzer(
    private val decode: (ByteArray, Int, Int) -> String? = QrDecoder()::decode,
    private val onResult: (QrScanResult) -> Unit,
) : ImageAnalysis.Analyzer {
    private val stopped = AtomicBoolean(false)
    private var luma = ByteArray(0)

    fun stop() {
        stopped.set(true)
    }

    override fun analyze(image: ImageProxy) {
        try {
            if (stopped.get()) return
            val planes = image.planes
            if (planes.isEmpty()) return
            val plane = planes[0]
            analyzePlane(plane.buffer, image.width, image.height, plane.rowStride, plane.pixelStride)
        } finally {
            image.close()
        }
    }

    internal fun analyzePlane(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
    ) {
        if (stopped.get()) return
        if (width <= 0 || height <= 0 || rowStride < width || pixelStride <= 0) return
        val needed = width.toLong() * height.toLong()
        if (needed > Int.MAX_VALUE) return
        val requiredBufferEnd = (height - 1).toLong() * rowStride + (width - 1).toLong() * pixelStride + 1L
        if (buffer.limit().toLong() < requiredBufferEnd) return
        if (luma.size < needed.toInt()) luma = ByteArray(needed.toInt())
        extractLuma(buffer, width, height, rowStride, pixelStride, luma)
        val text = decode(luma, width, height) ?: return
        val address = PairingCode.address(text)
        if (address != null) {
            if (stopped.compareAndSet(false, true)) onResult(QrScanResult.Valid(address))
        } else if (!stopped.get()) {
            onResult(QrScanResult.Invalid)
        }
    }

    internal companion object {
        internal fun extractLuma(
            buffer: ByteBuffer,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int,
            dest: ByteArray,
        ) {
            val src = buffer.duplicate()
            if (pixelStride == 1 && rowStride == width) {
                src.position(0)
                src.get(dest, 0, width * height)
                return
            }
            if (pixelStride == 1) {
                for (row in 0 until height) {
                    src.position(row * rowStride)
                    src.get(dest, row * width, width)
                }
                return
            }
            for (row in 0 until height) {
                val rowBase = row * rowStride
                val destBase = row * width
                for (col in 0 until width) {
                    dest[destBase + col] = src.get(rowBase + col * pixelStride)
                }
            }
        }
    }
}
