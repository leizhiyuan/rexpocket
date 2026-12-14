package me.leaver.rexpocket.core

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrDecoderTest {
    private val url = "https://jordans-macbook-air-2-rex.tail29b49f.ts.net"

    private fun frame(text: String, size: Int, invert: Boolean, pad: Int = 40): Triple<ByteArray, Int, Int> {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 0))
        val side = size + pad * 2
        val luma = ByteArray(side * side) { (if (invert) 0 else 255).toByte() }
        for (y in 0 until size) for (x in 0 until size) {
            val dark = matrix[x, y]
            luma[(y + pad) * side + x + pad] = (if (dark != invert) 0 else 255).toByte()
        }
        return Triple(luma, side, side)
    }

    @Test
    fun readsADarkCodeOnALightFrame() {
        val (luma, w, h) = frame(url, 300, invert = false)
        assertEquals(url, QrDecoder.decode(luma, w, h))
    }

    @Test
    fun readsALightCodeOnADarkFrame() {
        val (luma, w, h) = frame(url, 300, invert = true)
        assertEquals(url, QrDecoder.decode(luma, w, h))
    }

    @Test
    fun returnsNothingWhenThereIsNoCode() {
        assertNull(QrDecoder.decode(ByteArray(200 * 200) { 128.toByte() }, 200, 200))
    }
}
