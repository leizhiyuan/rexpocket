package me.leaver.rexpocket.core

import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val piece = feeds[0] as TerminalFeed.Snapshot
        assertArrayEquals(snapshot(), piece.bytes)
        // Nothing of the snapshot is known to follow it, so this piece is all of it.
        assertTrue("it starts the snapshot", piece.start)
        assertTrue("it ends the snapshot", piece.end)
        assertEquals("hello\r\n", (feeds[1] as TerminalFeed.Output).bytes.decodeToString())
    }

    @Test
    fun aSnapshotInPiecesStartsAtItsFirstPieceAndEndsAtItsLast() {
        val stream = snapshot()
        // Cut inside the FINISH record: the first piece cannot say where the snapshot ends yet.
        val cut = stream.size - 3
        val decoder = StreamDecoder(nonce)
        val pieces = (decoder.feed(stream.copyOfRange(0, cut)) + decoder.feed(stream.copyOfRange(cut, stream.size)))
            .map { it as TerminalFeed.Snapshot }

        assertEquals(2, pieces.size)
        assertTrue("the first piece starts the snapshot", pieces[0].start)
        assertFalse("the snapshot has not ended before FINISH", pieces[0].end)
        assertFalse("the second piece continues the snapshot", pieces[1].start)
        assertTrue("FINISH ends it", pieces[1].end)
        assertArrayEquals(stream, pieces[0].bytes + pieces[1].bytes)
    }

    private fun record(tag: Int, payload: String): ByteArray {
        val body = payload.toByteArray()
        return byteArrayOf(tag.toByte(), 0) + le32(body.size) + byteArrayOf(0, 0, 0, 0) + body
    }

    @Test
    fun everyPieceOfASnapshotIsHandedOnAndNoneOfItIsHeldBack() {
        // Rex sends the pane's whole history up front: hundreds of megabytes for a long pane. None of
        // it is held here. Each piece goes to the pane as it lands, and the pane decodes the screen
        // out of the first of them, so a long pane opens without its history being in memory.
        val ready = record(1, "terminal") + record(2, "screen") + record(5, "")
        val history = record(4, "manifest") + record(3, "x".repeat(200))
        val snapshot = "GHOSTSNP".toByteArray() + byteArrayOf(1, 0) + ready + history + record(6, "")
        val decoder = StreamDecoder(nonce)
        val seen = java.io.ByteArrayOutputStream()

        // One byte at a time: the worst case the network can hand over.
        for (b in snapshot) {
            for (feed in decoder.feed(byteArrayOf(b))) {
                if (feed is TerminalFeed.Snapshot) seen.write(feed.bytes)
            }
        }

        assertArrayEquals(snapshot, seen.toByteArray())
        assertEquals(
            "after\r\n",
            (decoder.feed("after\r\n".toByteArray()).single() as TerminalFeed.Output).bytes.decodeToString(),
        )
    }

    @Test
    fun aStreamSplitAcrossMessagesComesOutTheSame() {
        val stream = snapshot() + "line 1\r\n".toByteArray() + rex("""{"type":"resize","cols":80}""") + "line 2\r\n".toByteArray()
        val decoder = StreamDecoder(nonce)
        val out = java.io.ByteArrayOutputStream()
        val snapshot = java.io.ByteArrayOutputStream()
        // One byte at a time: the worst case a WebSocket can hand over.
        for (b in stream) {
            for (feed in decoder.feed(byteArrayOf(b))) {
                when (feed) {
                    is TerminalFeed.Snapshot -> snapshot.write(feed.bytes)
                    is TerminalFeed.Output -> out.write(feed.bytes)
                }
            }
        }
        // Byte for byte, however the snapshot was cut up on the way in.
        assertArrayEquals(snapshot(), snapshot.toByteArray())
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
    fun outputShorterThanTheMagicIsShownAtOnce() {
        // A prompt is a byte or two: waiting for the eight bytes the magic takes would hold the pane
        // back by a network round trip, and a stream that starts with nothing like it is output.
        val feeds = StreamDecoder(nonce).feed("a".toByteArray())
        assertEquals("a", (feeds.single() as TerminalFeed.Output).bytes.decodeToString())
    }

    @Test
    fun theBytesMatchingTheMagicAreShownWholeAtTheFirstByteThatDiffers() {
        val decoder = StreamDecoder(nonce)
        assertTrue("nothing is shown while the magic still matches", decoder.feed("G".toByteArray()).isEmpty())
        assertTrue(decoder.feed("H".toByteArray()).isEmpty())

        // 'x' is not the magic's third byte, so the three bytes are program output, not a snapshot.
        val feeds = decoder.feed("x".toByteArray())
        assertEquals("GHx", (feeds.single() as TerminalFeed.Output).bytes.decodeToString())
    }

    @Test
    fun aTruncatedSnapshotIsHandedOnAndTheRestCompletesIt() {
        val stream = snapshot()
        val decoder = StreamDecoder(nonce)

        // What has arrived is decoded as it is: a long snapshot is not waited for whole.
        val early = decoder.feed(stream.copyOf(stream.size - 3)).single() as TerminalFeed.Snapshot
        val rest = decoder.feed(stream.copyOfRange(stream.size - 3, stream.size))
            .single() as TerminalFeed.Snapshot

        assertArrayEquals(stream, early.bytes + rest.bytes)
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
