package me.leaver.rexpocket.core

// Record framing of a `GHOSTSNP` snapshot: a u16 tag, a u32 payload length, a u32 CRC, then the payload.
private const val HEADER_BYTES = 10

/** The terminal is renderable once this record has arrived; the scrollback follows it. */
private const val TAG_READY = 5

/** Ends the record sequence. */
private const val TAG_FINISH = 6

/** Splits the first bytes of a Rex terminal stream off: they are a `GHOSTSNP` snapshot of the pane. */
internal object SnapshotFrame {
    private val MAGIC = "GHOSTSNP".toByteArray(Charsets.US_ASCII)
    private const val VERSION_BYTES = 2
    private const val RECORD_HEADER = 10

    /** Longest record this accepts; the format's pages are far smaller, and a wrong guess must not wait forever. */
    private const val MAX_RECORD = 64 * 1024 * 1024

    /**
     * Length of the snapshot at the start of [bytes], or null while more bytes are needed. Malformed
     * input returns -1: the caller then treats it as program output rather than losing it.
     */
    fun length(bytes: ByteArray, size: Int = bytes.size): Int {
        for (i in 0 until minOf(size, MAGIC.size)) if (bytes[i] != MAGIC[i]) return -1
        if (size < MAGIC.size + VERSION_BYTES) return 0
        var at = MAGIC.size + VERSION_BYTES
        while (true) {
            if (at + RECORD_HEADER > size) return 0
            val tag = readShort(bytes, at)
            val payload = readInt(bytes, at + 2)
            if (payload < 0 || payload > MAX_RECORD) return -1
            val end = at + RECORD_HEADER + payload
            if (end > size) return 0
            if (tag == TAG_FINISH) return end
            at = end
        }
    }

    /**
     * End offset of the READY record, or -1 while it has not arrived. Everything up to it is the
     * terminal as it is now; only the scrollback that follows it makes a snapshot huge.
     */
    fun renderableLength(bytes: ByteArray, size: Int = bytes.size): Int {
        for (i in 0 until minOf(size, MAGIC.size)) if (bytes[i] != MAGIC[i]) return -1
        if (size < MAGIC.size + VERSION_BYTES) return -1
        var at = MAGIC.size + VERSION_BYTES
        while (true) {
            if (at + RECORD_HEADER > size) return -1
            val payload = readInt(bytes, at + 2)
            if (payload < 0 || payload > MAX_RECORD) return -1
            val end = at + RECORD_HEADER + payload
            if (end > size) return -1
            if (readShort(bytes, at) == TAG_READY) return end
            at = end
        }
    }

    /** The empty FINISH record, with the CRC32C the format requires, that closes a cut snapshot. */
    fun finishRecord(): ByteArray {
        val prefix = byteArrayOf(TAG_FINISH.toByte(), 0, 0, 0, 0, 0)
        val crc = crc32c(prefix)
        return prefix + byteArrayOf(
            crc.toByte(),
            (crc shr 8).toByte(),
            (crc shr 16).toByte(),
            (crc shr 24).toByte(),
        )
    }

    /** CRCs cover a record's tag and length, then its payload. */
    private fun crc32c(bytes: ByteArray): Int {
        var crc = -1
        for (b in bytes) {
            crc = crc xor (b.toInt() and 0xff)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x82F63B78.toInt() else crc ushr 1 }
        }
        return crc.inv()
    }

    private fun readShort(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8)

    private fun readInt(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xff) or
            ((bytes[at + 1].toInt() and 0xff) shl 8) or
            ((bytes[at + 2].toInt() and 0xff) shl 16) or
            ((bytes[at + 3].toInt() and 0xff) shl 24)
}

/** Something to put into the terminal's emulator, in the order it arrived. */
sealed interface TerminalFeed {
    /** The whole pane as Rex has it: the start of every stream, and again after a reconnect. */
    class Snapshot(val bytes: ByteArray) : TerminalFeed

    /** Program output, with Rex's own messages taken out. */
    class Output(val bytes: ByteArray) : TerminalFeed
}

/**
 * Turns the bytes of a terminal data stream into what the emulator takes. A stream begins with a
 * `GHOSTSNP` snapshot; after it, program output arrives with Rex's own messages in it, each an
 * `ESC _ rex1;<nonce>;<json> ESC \` carrying a resize or a theme. Those are the client's own
 * business, and are dropped here; one whose nonce differs was printed by a program and is kept.
 *
 * Not thread-safe: one reader feeds it in order.
 */
internal class StreamDecoder(
    private val nonce: ULong,
    /** Longest snapshot to hold; tests use a small one. */
    private val maxSnapshot: Int = MAX_SNAPSHOT,
    /** History bytes to take before painting the pane without the rest of it; tests use a small one. */
    private val earlyPaint: Int = EARLY_PAINT,
) {
    private val nonceText = nonce.toString()

    /**
     * The bytes of the stream not decoded yet, and how many of [buffer] they occupy. A large
     * snapshot arrives in whatever pieces the network hands over - many small ones over SSH - so
     * appending grows the array geometrically instead of copying all of it on every piece.
     */
    private var buffer = ByteArray(0)
    private var size = 0
    private var snapshotDone = false
    // The pane has been painted from the renderable prefix; a snapshot with its history may follow.
    private var painted = false
    // Skipping the scrollback of a snapshot too large to hold: state for the record framing.
    private var skipping = false
    private val header = ByteArray(HEADER_BYTES)
    private var headerHave = 0
    private var payloadLeft = 0

    /** Takes the next bytes of the stream and returns what is ready to be shown. */
    fun feed(bytes: ByteArray): List<TerminalFeed> {
        if (bytes.isEmpty()) return emptyList()
        val out = ArrayList<TerminalFeed>(2)
        var fresh = bytes
        if (skipping) {
            val resumeAt = skipHistory(fresh)
            if (resumeAt < 0) return out
            fresh = fresh.copyOfRange(resumeAt, fresh.size)
            if (fresh.isEmpty()) return out
        }
        append(fresh)
        var at = 0
        if (!snapshotDone) {
            val length = SnapshotFrame.length(buffer, size)
            val head = SnapshotFrame.renderableLength(buffer, size)
            val tooLarge = (length == 0 && size > maxSnapshot) || length > maxSnapshot
            if (length == -1) {
                // Not a snapshot after all: the bytes are program output.
                snapshotDone = true
            } else if (tooLarge) {
                // The history outgrew what a phone holds, so it is not coming: the state up to READY
                // is all the pane can show.
                if (head <= 0) {
                    dropSnapshot()
                    return out
                }
                if (!painted) {
                    out += TerminalFeed.Snapshot(buffer.copyOfRange(0, head) + SnapshotFrame.finishRecord())
                    painted = true
                }
                at = head
                snapshotDone = true
                startSkipping()
            } else if (length > 0) {
                // The whole snapshot: painted again, now with the scrollback behind it.
                out += TerminalFeed.Snapshot(buffer.copyOfRange(0, length))
                at = length
                snapshotDone = true
            } else {
                // Still arriving. Painting from the prefix as soon as enough history has piled up
                // behind it keeps a long scrollback from holding the pane back.
                if (!painted && head > 0 && size - head > earlyPaint) {
                    out += TerminalFeed.Snapshot(buffer.copyOfRange(0, head) + SnapshotFrame.finishRecord())
                    painted = true
                }
                return out
            }
        }
        if (skipping) {
            // What is left in the buffer belongs to the scrollback being dropped, up to the FINISH
            // record; past it the stream is ordinary output again.
            val leftover = buffer.copyOfRange(at, size)
            size = 0
            buffer = ByteArray(0)
            val resumeAt = skipHistory(leftover)
            if (resumeAt < 0) return out
            append(leftover.copyOfRange(resumeAt, leftover.size))
            at = 0
        }
        val text = stripRexMessages(buffer, at, size)
        if (text != null) {
            if (text.first.isNotEmpty()) out += TerminalFeed.Output(text.first)
            consume(text.second)
        } else {
            size = 0
        }
        return out
    }

    /** Appends without copying the old bytes every time: a snapshot can be megabytes. */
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
        // A buffer grown to hold a snapshot is released once what is left of the stream is small again.
        if (rest.size > buffer.size || buffer.size > LARGE_APPEND) buffer = rest.copyOf() else rest.copyInto(buffer, 0)
        size = rest.size
    }

    /** Drops a snapshot too large to use, so the stream carries on as plain output. */
    private fun dropSnapshot() {
        snapshotDone = true
        size = 0
        buffer = ByteArray(0)
    }

    private fun startSkipping() {
        skipping = true
        headerHave = 0
        payloadLeft = 0
    }

    /**
     * Drops whole records until FINISH, reading only their headers: the scrollback of a snapshot
     * never lands in the buffer. Returns where ordinary output starts in [bytes], or -1 if the
     * FINISH record is still to come.
     */
    private fun skipHistory(bytes: ByteArray): Int {
        var i = 0
        while (i < bytes.size) {
            if (payloadLeft > 0) {
                val n = minOf(payloadLeft, bytes.size - i)
                payloadLeft -= n
                i += n
                continue
            }
            header[headerHave++] = bytes[i++]
            if (headerHave == HEADER_BYTES) {
                val tag = (header[0].toInt() and 0xff) or ((header[1].toInt() and 0xff) shl 8)
                val length = (header[2].toInt() and 0xff) or
                    ((header[3].toInt() and 0xff) shl 8) or
                    ((header[4].toInt() and 0xff) shl 16) or
                    ((header[5].toInt() and 0xff) shl 24)
                headerHave = 0
                if (length < 0) {
                    // The framing is not what it claimed to be: stop dropping and show what comes.
                    skipping = false
                    return i
                }
                if (tag == TAG_FINISH) {
                    skipping = false
                    return i
                }
                payloadLeft = length
            }
        }
        return -1
    }

    /** Output from [from], up to [end], and the unfinished message held back (if any). */
    private fun stripRexMessages(buffer: ByteArray, from: Int, end: Int): Pair<ByteArray, ByteArray>? {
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
                        if (end - i <= MAX_HELD) {
                            return out.toByteArray() to buffer.copyOfRange(i, end)
                        }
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
        return out.toByteArray() to ByteArray(0)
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

    private sealed interface RexMatch {
        class Mine(val end: Int) : RexMatch
        data object Partial : RexMatch
        data object NotMine : RexMatch
    }

    private companion object {
        val PREFIX = "rex1;".toByteArray(Charsets.US_ASCII)
        const val ESC = 0x1b.toByte()
        const val APC = '_'.code.toByte()
        const val ST = '\\'.code.toByte()
        const val SEMICOLON = ';'.code.toByte()

        /** A program that prints the start of a Rex message and never ends it must not stall the screen. */
        const val MAX_HELD = 64 * 1024

        /**
         * Longest snapshot buffered before its scrollback is dropped. Rex sends the pane's whole
         * history: 127 MB arrived for a long-lived agent pane, which no phone can allocate. Panes
         * under this keep every history page, so the limit is what decides how far back a pane can
         * be scrolled; the copy that hands the snapshot to libghostty doubles it while it is live.
         */
        const val MAX_SNAPSHOT = 48 * 1024 * 1024

        /**
         * History bytes to take before the pane is painted without the rest of the scrollback. Rex
         * sends the whole history up front, so waiting for it is what makes a long pane slow to open.
         */
        const val EARLY_PAINT = 512 * 1024

        /** Above this size, a buffer kept for later messages is released rather than reused. */
        const val LARGE_APPEND = 4 * 1024 * 1024
    }
}
