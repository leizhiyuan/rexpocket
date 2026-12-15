package me.leaver.rexpocket.core

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/** Reads a QR code out of one camera frame's brightness plane. Not thread-safe per instance. */
class QrDecoder {
    private val reader = QRCodeReader()

    /** The text of the code in [luma] (one byte per pixel, [width] by [height]), or null when none reads. */
    fun decode(luma: ByteArray, width: Int, height: Int): String? {
        require(width > 0 && height > 0) { "frame dimensions must be positive" }
        require(luma.size.toLong() >= width.toLong() * height.toLong()) { "luma is smaller than the frame" }
        val source = PlanarYUVLuminanceSource(luma, width, height, 0, 0, width, height, false)
        // A light code on a dark screen reads only inverted.
        return read(source) ?: read(source.invert())
    }

    private fun read(source: LuminanceSource): String? =
        try {
            reader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text
        } catch (_: ReaderException) {
            null
        } finally {
            reader.reset()
        }

    companion object {
        private val hints = mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
        )

        fun decode(luma: ByteArray, width: Int, height: Int): String? = QrDecoder().decode(luma, width, height)
    }
}
