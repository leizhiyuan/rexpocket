package me.leaver.rexpocket.core

import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamDecoderTest {
    private val nonce = 17907718046957349611uL

    private fun snapshot(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write("GHOSTSNP".toByteArray())
        out.write(byteArrayOf(1, 0))
        for ((tag, payload) in listOf(1 to "terminal", 2 to "screen", 5 to "", 6 to "")) {
            val body = payload.toByteArray()
            out.write(byteArrayOf(tag.toByte(), 0))
            out.write(le32(body.size))
            out.write(byteArrayOf(0, 0, 0, 0)) // the CRC is the decoder's business, not the splitter's
            out.write(body)
        }
        return out.toByteArray()
    }

    private fun le32(n: Int) = byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte())

    private fun rex(json: String, nonce: ULong = this.nonce) =
        "\u001b_rex1;$nonce;$json\u001b\\".toByteArray()

    @Test
    fun theSnapshotIsSplitOffAndTheOutputAfterItIsKept() {
        val stream = snapshot() + "hello\r\n".toByteArray()
        val feeds = StreamDecoder(nonce).feed(stream)
        assertEquals(2, feeds.size)
        assertArrayEquals(snapshot(), (feeds[0] as TerminalFeed.Snapshot).bytes)
        assertEquals("hello\r\n", (feeds[1] as TerminalFeed.Output).bytes.decodeToString())
    }

    @Test
    fun anOversizedSnapshotKeepsItsRenderableStateAndDropsTheScrollback() {
        // Rex sends the pane's whole history, and one of those reached 127 MB: enough to take the
        // process down. Everything up to READY restores the pane; the pages after it are scrollback.
        val ready = record(1, "terminal") + record(2, "screen") + record(5, "")
        val history = record(4, "manifest") + record(3, "x".repeat(200))
        val stream = "GHOSTSNP".toByteArray() + byteArrayOf(1, 0) + ready + history + record(6, "") +
            "after\r\n".toByteArray()

        val feeds = StreamDecoder(nonce, maxSnapshot = 64).feed(stream)

        val snapshot = (feeds.first() as TerminalFeed.Snapshot).bytes
        // Cut at READY: no FINISH behind it, because the records after it were dropped.
        assertArrayEquals("GHOSTSNP".toByteArray() + byteArrayOf(1, 0) + ready, snapshot)
        assertEquals("after\r\n", (feeds.last() as TerminalFeed.Output).bytes.decodeToString())
    }

    private fun record(tag: Int, payload: String): ByteArray {
        val body = payload.toByteArray()
        return byteArrayOf(tag.toByte(), 0) + le32(body.size) + byteArrayOf(0, 0, 0, 0) + body
    }

    private fun List<TerminalFeed>.outputText(): String =
        filterIsInstance<TerminalFeed.Output>().joinToString("") { it.bytes.decodeToString() }

    /** A snapshot that outgrows the phone before READY arrives: no pane, only framing to drop. */
    private fun snapshotWithoutReady(): ByteArray =
        "GHOSTSNP".toByteArray() + byteArrayOf(1, 0) +
            record(1, "x".repeat(200)) + record(4, "manifest") + record(3, "page") + record(6, "")

    @Test
    fun anOversizedSnapshotDroppedBeforeReadyShowsNothingAndSkipsItsFraming() {
        // READY never arrives within what a phone holds, so there is no pane to show at all. The
        // framing behind it is Rex's, not the program's, and must not reach the screen as bytes.
        val feeds = StreamDecoder(nonce, maxSnapshot = 64).feed(snapshotWithoutReady() + "after\r\n".toByteArray())

        assertTrue(feeds.none { it is TerminalFeed.Snapshot })
        assertEquals("after\r\n", feeds.outputText())
    }

    @Test
    fun anOversizedSnapshotWhoseReadyArrivesTooLateIsDroppedWithoutPainting() {
        // READY is there, but only past what the phone holds: the prefix cannot be shown either.
        val stream = "GHOSTSNP".toByteArray() + byteArrayOf(1, 0) + record(1, "x".repeat(200)) +
            record(5, "") + record(4, "manifest") + record(6, "") + "after\r\n".toByteArray()

        val feeds = StreamDecoder(nonce, maxSnapshot = 64).feed(stream)

        assertTrue(feeds.none { it is TerminalFeed.Snapshot })
        assertEquals("after\r\n", feeds.outputText())
    }

    @Test
    fun anOversizedSnapshotDroppedBeforeReadyComesOutTheSameOneByteAtATime() {
        val stream = snapshotWithoutReady() + "after\r\n".toByteArray()
        val decoder = StreamDecoder(nonce, maxSnapshot = 64)
        val text = StringBuilder()
        var snapshots = 0
        for (b in stream) {
            for (feed in decoder.feed(byteArrayOf(b))) {
                when (feed) {
                    is TerminalFeed.Snapshot -> snapshots++
                    is TerminalFeed.Output -> text.append(feed.bytes.decodeToString())
                }
            }
        }

        assertEquals(0, snapshots)
        assertEquals("after\r\n", text.toString())
    }

    @Test
    fun theFinishRecordAndTheOutputBehindItCanArriveTogether() {
        val before = snapshotWithoutReady()
        val decoder = StreamDecoder(nonce, maxSnapshot = 64)
        assertTrue(decoder.feed(before.copyOfRange(0, before.size - 5)).isEmpty())

        val feeds = decoder.feed(before.copyOfRange(before.size - 5, before.size) + "after\r\n".toByteArray())

        assertEquals("after\r\n", feeds.outputText())
    }

    @Test
    fun theFinishRecordAloneEndsTheSkippedScrollback() {
        val before = snapshotWithoutReady()
        val decoder = StreamDecoder(nonce, maxSnapshot = 64)
        assertTrue(decoder.feed(before).isEmpty())

        assertEquals("after\r\n", decoder.feed("after\r\n".toByteArray()).outputText())
    }

    @Test
    fun aSnapshotPaintedEarlyIsNotPaintedAgainWhenItsHistoryTurnsOutTooLarge() {
        // The pane was painted from its renderable prefix already; the scrollback that follows it
        // outgrew the phone, so it is dropped rather than painted again.
        val ready = record(1, "terminal") + record(2, "screen") + record(5, "")
        val history = record(4, "manifest") + record(3, "x".repeat(300)) + record(6, "")
        val head = "GHOSTSNP".toByteArray() + byteArrayOf(1, 0) + ready
        val decoder = StreamDecoder(nonce, maxSnapshot = 300, earlyPaint = 64)

        val early = decoder.feed(head + history.copyOfRange(0, 80))

        assertArrayEquals(head, (early.single() as TerminalFeed.Snapshot).bytes)

        val rest = decoder.feed(history.copyOfRange(80, history.size) + "after\r\n".toByteArray())

        assertTrue(rest.none { it is TerminalFeed.Snapshot })
        assertEquals("after\r\n", rest.outputText())
    }

    @Test
    fun aLongHistoryPaintsThePaneBeforeAllOfItArrives() {
        // Rex sends the pane's whole history up front. Waiting for it is what makes a long pane slow
        // to open, so the renderable prefix is painted as soon as enough history is behind it.
        val ready = record(1, "terminal") + record(2, "screen") + record(5, "")
        val history = record(4, "manifest") + record(3, "x".repeat(200)) + record(6, "")
        val head = "GHOSTSNP".toByteArray() + byteArrayOf(1, 0) + ready
        val decoder = StreamDecoder(nonce, earlyPaint = 64)

        val early = decoder.feed(head + history.copyOfRange(0, 80))

        assertArrayEquals(head, (early.single() as TerminalFeed.Snapshot).bytes)

        val rest = decoder.feed(history.copyOfRange(80, history.size))

        assertArrayEquals(head + history, (rest.single() as TerminalFeed.Snapshot).bytes)
    }

    @Test
    fun aStreamSplitAcrossMessagesComesOutTheSame() {
        val stream = snapshot() + "line 1\r\n".toByteArray() + rex("""{"type":"resize","cols":80}""") + "line 2\r\n".toByteArray()
        val decoder = StreamDecoder(nonce)
        val out = java.io.ByteArrayOutputStream()
        var snapshots = 0
        // One byte at a time: the worst case a WebSocket can hand over.
        for (b in stream) {
            for (feed in decoder.feed(byteArrayOf(b))) {
                when (feed) {
                    is TerminalFeed.Snapshot -> snapshots++
                    is TerminalFeed.Output -> out.write(feed.bytes)
                }
            }
        }
        assertEquals(1, snapshots)
        assertEquals("line 1\r\nline 2\r\n", out.toString())
    }

    @Test
    fun rexOwnMessagesAreDropped() {
        val stream = snapshot() + "a".toByteArray() + rex("""{"type":"theme"}""") + "b".toByteArray()
        val feeds = StreamDecoder(nonce).feed(stream)
        assertEquals("ab", (feeds.last() as TerminalFeed.Output).bytes.decodeToString())
    }

    @Test
    fun aMessageAProgramPrintedIsKept() {
        // Another client's message: the nonce differs, so it is program output and must reach the screen.
        val printed = rex("""{"type":"resize"}""", nonce = nonce + 1uL)
        val feeds = StreamDecoder(nonce).feed(snapshot() + printed)
        assertArrayEquals(printed, (feeds.last() as TerminalFeed.Output).bytes)
    }

    @Test
    fun anOrdinaryApcSequenceIsUntouched() {
        val kitty = "\u001b_Gi=1;AAAA\u001b\\".toByteArray()
        val feeds = StreamDecoder(nonce).feed(snapshot() + kitty)
        assertArrayEquals(kitty, (feeds.last() as TerminalFeed.Output).bytes)
    }

    @Test
    fun bytesThatCannotBeASnapshotAreShownAsOutput() {
        val feeds = StreamDecoder(nonce).feed("plain output".toByteArray())
        assertEquals("plain output", (feeds.single() as TerminalFeed.Output).bytes.decodeToString())
    }

    @Test
    fun aTruncatedSnapshotWaitsForTheRest() {
        val stream = snapshot()
        val decoder = StreamDecoder(nonce)
        assertTrue(decoder.feed(stream.copyOf(stream.size - 3)).isEmpty())
        val feeds = decoder.feed(stream.copyOfRange(stream.size - 3, stream.size))
        assertEquals(1, feeds.size)
        assertTrue(feeds.single() is TerminalFeed.Snapshot)
    }

    @Test
    fun anUnfinishedRexMessageHoldsBackOnlyItsOwnBytes() {
        val decoder = StreamDecoder(nonce)
        val first = decoder.feed(snapshot() + "before".toByteArray() + "\u001b_rex1;${nonce};{\"ty".toByteArray())
        assertEquals("before", (first.last() as TerminalFeed.Output).bytes.decodeToString())
        val second = decoder.feed("pe\":\"resize\"}\u001b\\after".toByteArray())
        assertEquals("after", (second.single() as TerminalFeed.Output).bytes.decodeToString())
    }
}

/** The two handshakes a data connection can open with, byte for byte. */
class HandshakeTest {
    @Test
    fun aHelloCarriesTheOpcodeAndTheTicket() {
        val ticket = ByteArray(16) { it.toByte() }
        val bytes = TerminalStream.helloHandshake(ticket)
        assertEquals(17, bytes.size)
        assertEquals(0x01, bytes[0].toInt())
        assertArrayEquals(ticket, bytes.copyOfRange(1, 17))
    }

    @Test
    fun aResumeCarriesTheTokenAndHowManyBytesWereUsed() {
        val token = ByteArray(16) { (it + 100).toByte() }.toByteString()
        val bytes = TerminalStream.resumeHandshake(token, received = 0x0102030405L)
        assertEquals(25, bytes.size)
        assertEquals(0x02, bytes[0].toInt())
        assertArrayEquals(token.toByteArray(), bytes.copyOfRange(1, 17))
        // Little-endian, so the low byte comes first.
        assertArrayEquals(byteArrayOf(5, 4, 3, 2, 1, 0, 0, 0), bytes.copyOfRange(17, 25))
    }
}
