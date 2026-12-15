package me.leaver.rexpocket.scan

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class QrAnalyzerTest {
    @Test
    fun extractsTightPaddedAndPixelStridedLumaPlanes() {
        val expected = byteArrayOf(1, 2, 3, 4, 5, 6)

        // Tight: width=3, height=2, rowStride=3, pixelStride=1
        val tightOut = ByteArray(6)
        QrAnalyzer.extractLuma(ByteBuffer.wrap(expected), 3, 2, rowStride = 3, pixelStride = 1, dest = tightOut)
        assertArrayEquals(expected, tightOut)

        // Row-padded: width=3, height=2, rowStride=5, pixelStride=1
        val padded = byteArrayOf(1, 2, 3, 99, 99, 4, 5, 6, 99, 99)
        val paddedOut = ByteArray(6)
        QrAnalyzer.extractLuma(ByteBuffer.wrap(padded), 3, 2, rowStride = 5, pixelStride = 1, dest = paddedOut)
        assertArrayEquals(expected, paddedOut)

        // Pixel-strided: width=3, height=2, rowStride=8, pixelStride=2
        val strided = byteArrayOf(
            1, 90, 2, 90, 3, 90, 99, 99,
            4, 90, 5, 90, 6, 90, 99, 99,
        )
        val stridedOut = ByteArray(6)
        QrAnalyzer.extractLuma(ByteBuffer.wrap(strided), 3, 2, rowStride = 8, pixelStride = 2, dest = stridedOut)
        assertArrayEquals(expected, stridedOut)
    }

    @Test
    fun reusesLumaBufferAcrossFramesAndSkipsTruncatedBuffers() {
        val seenBuffers = mutableListOf<ByteArray>()
        val analyzer = QrAnalyzer(
            onResult = {},
            decode = { luma, _, _ ->
                seenBuffers += luma
                null
            },
        )
        val frame = ByteBuffer.wrap(ByteArray(12))
        analyzer.analyzePlane(frame, width = 4, height = 3, rowStride = 4, pixelStride = 1)
        analyzer.analyzePlane(frame, width = 4, height = 3, rowStride = 4, pixelStride = 1)
        // Truncated buffer for declared dimensions must be ignored without throwing.
        analyzer.analyzePlane(ByteBuffer.wrap(ByteArray(5)), width = 4, height = 3, rowStride = 4, pixelStride = 1)

        assertEquals(2, seenBuffers.size)
        assertSame(seenBuffers[0], seenBuffers[1])
    }

    @Test
    fun stopsDecodingAfterAValidPairingCodeButContinuesAfterInvalidOnes() {
        val payloads = ArrayDeque(listOf("https://example.com/not-rex", "https://mac.tail1.ts.net/", "https://second.tail1.ts.net"))
        var decodeCalls = 0
        val results = mutableListOf<QrScanResult>()
        val analyzer = QrAnalyzer(
            onResult = { results += it },
            decode = { _, _, _ ->
                decodeCalls++
                payloads.removeFirstOrNull()
            },
        )
        val frame = ByteBuffer.wrap(ByteArray(4))
        analyzer.analyzePlane(frame, 2, 2, rowStride = 2, pixelStride = 1)
        analyzer.analyzePlane(frame, 2, 2, rowStride = 2, pixelStride = 1)
        analyzer.analyzePlane(frame, 2, 2, rowStride = 2, pixelStride = 1)

        assertEquals(2, decodeCalls)
        assertEquals(
            listOf(QrScanResult.Invalid, QrScanResult.Valid("https://mac.tail1.ts.net")),
            results,
        )
    }

    @Test
    fun stopPreventsAnyFurtherDecoding() {
        var decodeCalls = 0
        val analyzer = QrAnalyzer(
            onResult = {},
            decode = { _, _, _ ->
                decodeCalls++
                "https://mac.tail1.ts.net"
            },
        )
        analyzer.stop()
        analyzer.analyzePlane(ByteBuffer.wrap(ByteArray(4)), 2, 2, rowStride = 2, pixelStride = 1)
        assertEquals(0, decodeCalls)
    }
}
