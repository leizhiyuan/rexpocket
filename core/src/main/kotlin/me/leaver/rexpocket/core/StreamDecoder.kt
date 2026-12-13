package me.leaver.rexpocket.core

/** A record of the snapshot's framing: a u16 tag, a u32 payload length, a u32 CRC, then the payload. */
private const val HEADER_BYTES = 10

/** Ends the record sequence: past it the stream is ordinary program output again. */
private const val TAG_FINISH = 6

/** The first bytes of a Rex terminal stream: they are a `GHOSTSNP` snapshot of the pane. */
private val SNAPSHOT_MAGIC = "GHOSTSNP".toByteArray(Charsets.US_ASCII)

/** The magic is followed by a u16 version; the records begin after both. */
private val SNAPSHOT_PREFIX = SNAPSHOT_MAGIC.size + 2

/** Something to put into the terminal's emulator, in the order it arrived. */
sealed interface TerminalFeed {
    /**
     * A piece of the pane's snapshot, in the order it arrived. Rex sends the whole pane up front, so
     * the pieces are handed on as they land: the screen is decoded from the first of them, and the
     * scrollback follows behind it.
     */
    class Snapshot(
        val bytes: ByteArray,
        /** Whether this piece opens a snapshot, rather than continuing the one before it. */
        val start: Boolean = false,
        /** Whether the snapshot ends with this piece: nothing more of it is to come. */
        val end: Boolean = false,
    ) : TerminalFeed

    /** Program output, with Rex's own messages taken out. */
    class Output(val bytes: ByteArray) : TerminalFeed
}

/**
 * Turns the bytes of a terminal data stream into what the emulator takes. A stream begins with a
 * `GHOSTSNP` snapshot, which is passed on in the pieces it arrives in: nothing here holds it, so a
 * pane whose history is hundreds of megabytes costs nothing to open. After it, program output
 * arrives with Rex's own messages in it, each an `ESC _ rex1;<nonce>;<json> ESC \` carrying a resize
 * or a theme. Those are the client's own business, and are dropped here; one whose nonce differs was
 * printed by a program and is kept.
 *
 * Not thread-safe: one reader feeds it in order.
 */
internal class StreamDecoder(private val nonce: ULong) {
    private val nonceText = nonce.toString()

    /**
     * The output bytes not decoded yet, and how many of [buffer] they occupy. A Rex message can be
     * split by the end of a piece any way the network likes, so its start waits here.
     */
    private var buffer = ByteArray(0)
    private var size = 0

    // Whether the stream opens with a snapshot: settled by the first byte that does not match the
    // magic, or once all of the magic has arrived.
    private var decided = false
    private var held = ByteArray(0)
    private var snapshotDone = false

    // Walking the snapshot's record headers to find where it ends, a piece at a time.
    private var seen = 0L
    private var snapshotEnd = -1L
    private val header = ByteArray(HEADER_BYTES)
    private var headerHave = 0
    private var payloadLeft = 0L
    private var finishing = false

    /** Takes the next bytes of the stream and returns what is ready to be shown. */
    fun feed(bytes: ByteArray): List<TerminalFeed> {
        if (bytes.isEmpty()) return emptyList()
        if (snapshotDone) return output(bytes)
        val out = ArrayList<TerminalFeed>(2)
        val left = snapshot(bytes, out)
        if (left.isNotEmpty()) out += output(left)
        return out
    }

    /**
     * Hands on the snapshot bytes that arrived, and says where the snapshot ends: the bytes after it
     * are program output. Empty while the snapshot lasts, and everything when the stream turns out
     * not to start with one.
     */
    private fun snapshot(chunk: ByteArray, out: MutableList<TerminalFeed>): ByteArray {
        var data = chunk
        if (!decided) {
            held += data
            // What has arrived is compared as it arrives: a stream that does not open with the magic
            // is program output from the first byte that differs, so it is shown at once instead of
            // waiting for the eight bytes the magic takes - a prompt is fewer than eight.
            for (i in 0 until minOf(held.size, SNAPSHOT_MAGIC.size)) {
                if (held[i] != SNAPSHOT_MAGIC[i]) {
                    decided = true
                    snapshotDone = true
                    val output = held
                    held = EMPTY
                    return output
                }
            }
            if (held.size < SNAPSHOT_MAGIC.size) return EMPTY
            decided = true
            data = held
            held = EMPTY
        }
        val start = seen
        var i = 0
        // The magic and the version in front of it are not a record: the walk starts behind them.
        if (seen < SNAPSHOT_PREFIX) {
            val n = minOf(SNAPSHOT_PREFIX - seen, data.size.toLong()).toInt()
            seen += n
            i = n
        }
        while (i < data.size && snapshotEnd < 0) {
            if (payloadLeft > 0) {
                val n = minOf(payloadLeft, (data.size - i).toLong())
                payloadLeft -= n
                seen += n
                i += n.toInt()
                if (payloadLeft == 0L && finishing) snapshotEnd = seen
                continue
            }
            header[headerHave++] = data[i++]
            seen++
            if (headerHave < HEADER_BYTES) continue
            val tag = readShort(header, 0)
            val payload = readInt(header, 2)
            headerHave = 0
            if (payload < 0 || payload > MAX_RECORD) {
                // The framing is not what it claimed to be: what follows is shown as output.
                snapshotEnd = seen
                break
            }
            if (tag == TAG_FINISH) finishing = true
            payloadLeft = payload.toLong()
            if (payloadLeft == 0L && finishing) snapshotEnd = seen
        }
        val split = if (snapshotEnd >= 0) (snapshotEnd - start).toInt() else data.size
        if (split > 0) {
            out += TerminalFeed.Snapshot(
                data.copyOfRange(0, split),
                start = start == 0L,
                end = snapshotEnd >= 0,
            )
        }
        if (snapshotEnd < 0) return EMPTY
        snapshotDone = true
        return if (split < data.size) data.copyOfRange(split, data.size) else EMPTY
    }

    /** Program output from [bytes], with Rex's own messages taken out and one split in two held back. */
    private fun output(bytes: ByteArray): List<TerminalFeed> {
        append(bytes)
        val text = stripRexMessages(buffer, 0, size)
        consume(text.second)
        return if (text.first.isEmpty()) emptyList() else listOf(TerminalFeed.Output(text.first))
    }

    /** Appends without copying the old bytes every time: Rex messages can be large. */
    private fun append(bytes: ByteArray) {
        val needed = size + bytes.size
        if (needed > buffer.size) {
            var capacity = if (buffer.isEmpty()) 256 else buffer.size
            while (capacity < needed) capacity = maxOf(capacity * 2, needed)
            buffer = buffer.copyOf(capacity)
        }
        bytes.copyInto(buffer, size)
        size = needed
    }

    /** Keeps [rest] as the start of the next message, in the same array when there is room. */
    private fun consume(rest: ByteArray) {
        // A buffer grown for a large message is released once what is left of the stream is small again.
        if (rest.size > buffer.size || buffer.size > LARGE_APPEND) buffer = rest.copyOf() else rest.copyInto(buffer, 0)
        size = rest.size
    }

    /** Output from [from], up to [end], and the unfinished message held back (if any). */
    private fun stripRexMessages(buffer: ByteArray, from: Int, end: Int): Pair<ByteArray, ByteArray> {
        val out = java.io.ByteArrayOutputStream(end - from)
        var i = from
        while (i < end) {
            // An escape sequence split by the end of this message: the next byte says whether it is
            // one of Rex's, so it waits.
            if (buffer[i] == ESC && i + 1 >= end) {
                return out.toByteArray() to buffer.copyOfRange(i, end)
            }
            if (buffer[i] == ESC && buffer[i + 1] == APC) {
                when (val match = matchRexMessage(buffer, i, end)) {
                    is RexMatch.Mine -> i = match.end
                    RexMatch.Partial -> {
                        if (end - i <= MAX_HELD) return out.toByteArray() to buffer.copyOfRange(i, end)
                        out.write(buffer[i].toInt())
                        i++
                    }
                    RexMatch.NotMine -> {
                        out.write(buffer[i].toInt())
                        i++
                    }
                }
                continue
            }
            out.write(buffer[i].toInt())
            i++
        }
        return out.toByteArray() to EMPTY
    }

    /** Whether the APC at [start] is one of Rex's, complete ([RexMatch.Mine]) or still arriving. */
    private fun matchRexMessage(buffer: ByteArray, start: Int, end: Int): RexMatch {
        var i = start + 2
        for (c in PREFIX) {
            if (i >= end) return RexMatch.Partial
            if (buffer[i] != c) return RexMatch.NotMine
            i++
        }
        for (c in nonceText) {
            if (i >= end) return RexMatch.Partial
            if (buffer[i] != c.code.toByte()) return RexMatch.NotMine
            i++
        }
        if (i >= end) return RexMatch.Partial
        if (buffer[i] != SEMICOLON) return RexMatch.NotMine
        i++
        while (i < end) {
            if (buffer[i] == ESC && i + 1 < end && buffer[i + 1] == ST) return RexMatch.Mine(i + 2)
            i++
        }
        return RexMatch.Partial
    }

    private fun readShort(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8)

    private fun readInt(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xff) or
            ((bytes[at + 1].toInt() and 0xff) shl 8) or
            ((bytes[at + 2].toInt() and 0xff) shl 16) or
            ((bytes[at + 3].toInt() and 0xff) shl 24)

    private sealed interface RexMatch {
        class Mine(val end: Int) : RexMatch
        data object Partial : RexMatch
        data object NotMine : RexMatch
    }

    private companion object {
        val EMPTY = ByteArray(0)
        val PREFIX = "rex1;".toByteArray(Charsets.US_ASCII)
        const val ESC = 0x1b.toByte()
        const val APC = '_'.code.toByte()
        const val ST = '\\'.code.toByte()
        const val SEMICOLON = ';'.code.toByte()

        /** A program that prints the start of a Rex message and never ends it must not stall the screen. */
        const val MAX_HELD = 64 * 1024

        /** Longest record the framing can describe; the format's pages are far smaller. */
        const val MAX_RECORD = 64 * 1024 * 1024

        /** Above this size, a buffer kept for later messages is released rather than reused. */
        const val LARGE_APPEND = 4 * 1024 * 1024
    }
}
