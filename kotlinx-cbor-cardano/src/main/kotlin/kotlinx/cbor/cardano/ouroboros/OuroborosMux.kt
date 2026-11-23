package kotlinx.cbor.cardano.ouroboros

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.cardano.CardanoEra
import kotlinx.cbor.cardano.KeepRaw
import kotlinx.cbor.model.CborDataItem
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Standard Ouroboros Node-to-Node (N2N) and Node-to-Client (N2C) mini-protocol numbers.
 */
object OuroborosMiniProtocol {
    const val HANDSHAKE: Int = 0
    const val N2N_CHAIN_SYNC: Int = 2
    const val N2N_BLOCK_FETCH: Int = 3
    const val N2N_TX_SUBMISSION2: Int = 4
    const val N2C_CHAIN_SYNC: Int = 5
    const val N2C_LOCAL_TX_SUBMISSION: Int = 6
    const val N2C_LOCAL_STATE_QUERY: Int = 7
    const val N2N_KEEP_ALIVE: Int = 8
    const val N2N_PEER_SHARING: Int = 9
    const val N2C_LOCAL_TX_MONITOR: Int = 9
}

/**
 * 8-byte Ouroboros network multiplexer segment header:
 * - Bytes `0..3`: unsigned 32-bit big-endian transmission timestamp in microseconds (`0..0xffffffffL`).
 * - Bytes `4..5`: bit 15 = direction (`0` initiator, `1` responder), bits `14..0` = `miniProtocolId` (`0..0x7fff`).
 * - Bytes `6..7`: unsigned 16-bit big-endian `payloadLength` (`0..65535`).
 */
data class OuroborosMuxHeader(
    val transmissionTimeMicros: Long,
    val miniProtocolId: Int,
    val isResponder: Boolean,
    val payloadLength: Int,
) {
    init {
        require(transmissionTimeMicros in 0L..0xffffffffL) {
            "transmissionTimeMicros must fit in unsigned 32 bits, got $transmissionTimeMicros"
        }
        require(miniProtocolId in 0..0x7fff) {
            "miniProtocolId must be in 0..32767, got $miniProtocolId"
        }
        require(payloadLength in 0..MAX_PAYLOAD_BYTES) {
            "payloadLength must be in 0..$MAX_PAYLOAD_BYTES, got $payloadLength"
        }
    }

    fun toByteArray(): ByteArray {
        val bytes = ByteArray(HEADER_BYTES)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(transmissionTimeMicros.toInt())
        val modeAndId = (if (isResponder) 0x8000 else 0) or miniProtocolId
        buf.putShort(modeAndId.toShort())
        buf.putShort(payloadLength.toShort())
        return bytes
    }

    companion object {
        const val HEADER_BYTES: Int = 8
        const val MAX_PAYLOAD_BYTES: Int = 65_535

        @JvmStatic
        @JvmOverloads
        fun decode(
            bytes: ByteArray,
            offset: Int = 0,
        ): OuroborosMuxHeader {
            if (offset < 0 || bytes.size - offset < HEADER_BYTES) {
                throw CborException(
                    "Truncated Ouroboros mux header: needed $HEADER_BYTES bytes at offset $offset, got ${bytes.size - offset}",
                    offset = offset.toLong(),
                )
            }
            val buf = ByteBuffer.wrap(bytes, offset, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
            val timestamp = buf.int.toLong() and 0xffffffffL
            val modeAndId = buf.short.toInt() and 0xffff
            val responder = (modeAndId and 0x8000) != 0
            val protoId = modeAndId and 0x7fff
            val length = buf.short.toInt() and 0xffff
            return OuroborosMuxHeader(timestamp, protoId, responder, length)
        }
    }
}

/**
 * Single framed Ouroboros multiplexer segment (`8`-byte [header] + [payload] bytes).
 */
class OuroborosMuxSegment(
    val header: OuroborosMuxHeader,
    payload: ByteArray,
) {
    private val payloadBytes = payload.copyOf()

    init {
        require(payloadBytes.size == header.payloadLength) {
            "Segment payload size (${payloadBytes.size}) does not match header payloadLength (${header.payloadLength})"
        }
    }

    fun payload(): ByteArray = payloadBytes.copyOf()

    fun toWireBytes(): ByteArray {
        val out = ByteArray(OuroborosMuxHeader.HEADER_BYTES + payloadBytes.size)
        System.arraycopy(header.toByteArray(), 0, out, 0, OuroborosMuxHeader.HEADER_BYTES)
        System.arraycopy(payloadBytes, 0, out, OuroborosMuxHeader.HEADER_BYTES, payloadBytes.size)
        return out
    }
}

/**
 * Decoded Ouroboros mini-protocol CBOR message paired with its originating channel and exact [KeepRaw] slice.
 */
data class OuroborosMuxMessage(
    val miniProtocolId: Int,
    val isResponder: Boolean,
    val payload: KeepRaw<CborDataItem>,
)

/**
 * Stateful Ouroboros N2N / N2C multiplexer encoder & demultiplexer supporting:
 * - Coalesced CBOR Sequences (multiple back-to-back CBOR messages inside one mux segment), and
 * - Cross-segment CBOR message fragmentation interleaved across concurrent mini-protocols.
 */
class OuroborosMuxDemuxer
    @JvmOverloads
    constructor(
        val era: CardanoEra = CardanoEra.CONWAY,
    ) {
        private data class ChannelKey(
            val miniProtocolId: Int,
            val isResponder: Boolean,
        )

        private val pendingByChannel = HashMap<ChannelKey, ByteArray>()

        /**
         * Feeds one or more concatenated 8-byte-framed multiplexer segments from [wireBytes] and returns
         * all complete [OuroborosMuxMessage] items in arrival order while retaining incomplete fragments.
         */
        fun feedWireBytes(wireBytes: ByteArray): List<OuroborosMuxMessage> {
            val emitted = ArrayList<OuroborosMuxMessage>()
            var offset = 0
            while (offset < wireBytes.size) {
                val header = OuroborosMuxHeader.decode(wireBytes, offset)
                offset += OuroborosMuxHeader.HEADER_BYTES
                if (wireBytes.size - offset < header.payloadLength) {
                    throw CborException(
                        "Truncated Ouroboros mux segment payload for protocol ${header.miniProtocolId}: " +
                            "declared ${header.payloadLength} bytes, got ${wireBytes.size - offset}",
                        offset = offset.toLong(),
                    )
                }
                val slice = wireBytes.copyOfRange(offset, offset + header.payloadLength)
                offset += header.payloadLength
                emitted.addAll(feedSegment(OuroborosMuxSegment(header, slice)))
            }
            return emitted
        }

        /**
         * Feeds a single [segment] into its `(miniProtocolId, isResponder)` reassembly buffer and drains all
         * complete CBOR messages from the sequence prefix via [Cbor.decodeFirst].
         */
        fun feedSegment(segment: OuroborosMuxSegment): List<OuroborosMuxMessage> {
            val key = ChannelKey(segment.header.miniProtocolId, segment.header.isResponder)
            val chunk = segment.payload()
            if (chunk.isEmpty()) return emptyList()
            val previous = pendingByChannel[key]
            val combined =
                if (previous == null || previous.isEmpty()) {
                    chunk
                } else {
                    ByteArray(previous.size + chunk.size).also {
                        System.arraycopy(previous, 0, it, 0, previous.size)
                        System.arraycopy(chunk, 0, it, previous.size, chunk.size)
                    }
                }

            val messages = ArrayList<OuroborosMuxMessage>()
            val cursorBuffer = LongByteBuffer.wrap(combined)
            while (cursorBuffer.hasRemaining()) {
                val itemStart = cursorBuffer.position()
                val decoded =
                    try {
                        KeepRaw.decodeFirst(cursorBuffer, era) { it }
                    } catch (e: CborException) {
                        // Distinguish incomplete trailing fragment from genuine CBOR syntax corruption.
                        if (isTruncatedInputError(e)) {
                            cursorBuffer.position(itemStart)
                            break
                        }
                        throw e
                    }
                messages.add(OuroborosMuxMessage(key.miniProtocolId, key.isResponder, decoded))
            }

            if (cursorBuffer.hasRemaining()) {
                pendingByChannel[key] = cursorBuffer.toByteArray()
            } else {
                pendingByChannel.remove(key)
            }
            return messages
        }

        /** Returns the number of buffered incomplete bytes currently awaiting continuation on `(miniProtocolId, isResponder)`. */
        fun bufferedBytes(
            miniProtocolId: Int,
            isResponder: Boolean,
        ): Int = pendingByChannel[ChannelKey(miniProtocolId, isResponder)]?.size ?: 0

        /** Asserts that no incomplete fragments remain buffered on any mini-protocol channel. */
        fun finish() {
            val leftover = pendingByChannel.entries.firstOrNull { it.value.isNotEmpty() }
            if (leftover != null) {
                throw CborException(
                    "Incomplete CBOR message (${leftover.value.size} unread bytes) on Ouroboros mini-protocol " +
                        "${leftover.key.miniProtocolId} (responder=${leftover.key.isResponder})",
                )
            }
        }

        private fun isTruncatedInputError(e: CborException): Boolean {
            val msg = e.message ?: return false
            return msg.startsWith("Truncated CBOR input") || msg.startsWith("End of CBOR input")
        }

        companion object {
            /**
             * Encodes a sequence of [messages] into one or more framed [OuroborosMuxSegment]s, coalescing
             * consecutive messages up to [maxSegmentPayloadBytes] and splitting oversized payloads across segments.
             */
            @JvmStatic
            @JvmOverloads
            fun encodeSequence(
                miniProtocolId: Int,
                isResponder: Boolean,
                messages: List<CborDataItem>,
                era: CardanoEra = CardanoEra.CONWAY,
                transmissionTimeMicros: Long = 0L,
                maxSegmentPayloadBytes: Int = OuroborosMuxHeader.MAX_PAYLOAD_BYTES,
            ): List<OuroborosMuxSegment> {
                require(maxSegmentPayloadBytes in 1..OuroborosMuxHeader.MAX_PAYLOAD_BYTES) {
                    "maxSegmentPayloadBytes must be in 1..${OuroborosMuxHeader.MAX_PAYLOAD_BYTES}, got $maxSegmentPayloadBytes"
                }
                val stream = ByteArrayOutputStream()
                for (msg in messages) {
                    stream.write(Cbor.encodeToByteArray(msg, era.encoderConfig))
                }
                val payload = stream.toByteArray()
                if (payload.isEmpty()) return emptyList()
                val segments = ArrayList<OuroborosMuxSegment>((payload.size + maxSegmentPayloadBytes - 1) / maxSegmentPayloadBytes)
                var offset = 0
                var seqIndex = 0
                while (offset < payload.size) {
                    val end = minOf(offset + maxSegmentPayloadBytes, payload.size)
                    val slice = payload.copyOfRange(offset, end)
                    val header =
                        OuroborosMuxHeader(
                            transmissionTimeMicros = (transmissionTimeMicros + seqIndex) and 0xffffffffL,
                            miniProtocolId = miniProtocolId,
                            isResponder = isResponder,
                            payloadLength = slice.size,
                        )
                    segments.add(OuroborosMuxSegment(header, slice))
                    offset = end
                    seqIndex++
                }
                return segments
            }
        }
    }
