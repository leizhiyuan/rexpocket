package me.leaver.rexpocket.scan

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import me.leaver.rexpocket.core.QrDecoder

/** Reads each camera frame's brightness plane for a QR code and hands its text to [onCode]. */
internal class QrAnalyzer(private val onCode: (String) -> Unit) : ImageAnalysis.Analyzer {
    override fun analyze(image: ImageProxy) {
        try {
            val width = image.width
            val height = image.height
            val plane = image.planes[0]
            val rowStride = plane.rowStride
            val buffer = plane.buffer
            val luma = ByteArray(width * height)
            for (row in 0 until height) {
                buffer.position(row * rowStride)
                buffer.get(luma, row * width, width)
            }
            QrDecoder.decode(luma, width, height)?.let(onCode)
        } finally {
            image.close()
        }
    }
}
