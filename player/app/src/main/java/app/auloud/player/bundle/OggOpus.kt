package app.auloud.player.bundle

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.round

/** Scribe's single-stream profile. One reusable page, including its 255 lacing values. */
internal object OggOpus {
    private const val HEADER = 27
    private const val PACKET = 80 // 32,000 bits/s at 20 ms
    private const val SAMPLES = 960L // 48 kHz at 20 ms

    // Ogg uses the non-reflected polynomial with no initial or final XOR.
    private val crcTable = IntArray(256) { index ->
        var value = index shl 24
        repeat(8) { value = (value shl 1) xor if (value < 0) 0x04c11db7 else 0 }
        value
    }

    fun durationMs(stream: InputStream): Long {
        val input = DataInputStream(stream.buffered())
        val page = ByteArray(HEADER + 255 + 255 * 255)
        val header = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN)
        var serial = 0
        var sequence = 0
        var preSkip = 0
        var samples = 0L
        while (true) {
            input.readFully(page, 0, HEADER)
            require(header.getInt(0) == 0x5367674f && page[4].toInt() == 0) { "invalid Ogg header" }
            if (sequence == 0) serial = header.getInt(14)
            require(header.getInt(14) == serial && header.getInt(18) == sequence) { "discontinuous Ogg stream" }
            val flags = page[5].toInt()
            val granule = header.getLong(6)
            val segments = page[26].toInt() and 255
            require(segments > 0) { "empty Ogg page" }
            input.readFully(page, HEADER, segments)
            val start = HEADER + segments
            var size = 0
            for (i in HEADER until start) size += page[i].toInt() and 255
            input.readFully(page, start, size)
            val expected = header.getInt(22)
            header.putInt(22, 0)
            var crc = 0
            for (i in 0 until start + size) {
                crc = (crc shl 8) xor crcTable[(crc ushr 24) xor (page[i].toInt() and 255)]
            }
            require(crc == expected) { "Ogg checksum mismatch" }
            when (sequence) {
                0 -> {
                    require(flags == 2 && granule == 0L && segments == 1 && size == 19 &&
                        String(page, start, 8, Charsets.US_ASCII) == "OpusHead" &&
                        page[start + 8].toInt() == 1 && page[start + 9].toInt() == 1 &&
                        page[start + 18].toInt() == 0
                    ) { "expected mono OpusHead" }
                    preSkip = header.getShort(start + 10).toInt() and 65535
                }
                1 -> require(flags == 0 && granule == 0L && size >= 16 &&
                    String(page, start, 8, Charsets.US_ASCII) == "OpusTags" &&
                    (HEADER until start - 1).all { page[it].toInt() == -1 } &&
                    page[start - 1].toInt() != -1
                ) { "invalid OpusTags" }
                else -> {
                    require(flags == 0 || flags == 4) { "unexpected Ogg page flags" }
                    for (i in 0 until segments) {
                        require(page[HEADER + i].toInt() == PACKET) { "expected 32 kbps CBR packets" }
                        val offset = start + i * PACKET
                        val toc = page[offset].toInt() and 255
                        // RFC 6716 section 3.1. Code 3 can carry one padded frame.
                        val single = (toc and 3) == 0 ||
                            ((toc and 3) == 3 && (page[offset + 1].toInt() and 63) == 1)
                        val twentyMs = when (toc ushr 3) {
                            1, 5, 9, 13, 15, 19, 23, 27, 31 -> true
                            else -> false
                        }
                        require(single && (toc and 4) == 0 && twentyMs) { "expected mono 20 ms Opus frames" }
                    }
                    samples += segments * SAMPLES
                    if (flags == 4) {
                        require(granule > samples - SAMPLES && granule <= samples && granule > preSkip) {
                            "invalid final Opus granule"
                        }
                        require(input.read() == -1) { "trailing data after Ogg stream" }
                        return round((granule - preSkip) / 48.0).toLong()
                    }
                    require(granule == samples) { "invalid Opus granule" }
                }
            }
            sequence++
        }
    }
}
