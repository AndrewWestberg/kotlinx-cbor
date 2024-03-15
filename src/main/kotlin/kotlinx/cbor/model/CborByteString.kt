package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.ktx.readByte
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.lang.foreign.MemorySegment

/**
 * Represents a CBOR byte string. This class can be used to represent a byte string that is chunked. If the byte string is
 * chunked, then the [chunkReaderFlow] and [chunkWriterFlow] properties should be used to read and write the chunks.
 * Otherwise, the [longByteBuffer] property should be used to access the byte string.
 * The [chunkReaderFlow] must be consumed manually or by using the [unchunked] method before continuing to read from the
 * [CborChannel].
 */
class CborByteString(
    buffer: LongByteBuffer? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
    val chunked: Boolean = false,
    val chunkReaderFlow: Flow<CborByteString> = flow {},
    val chunkWriterFlow: Flow<CborByteString> = flow {},
) : CborDataItem(CborMajorType.BYTE_STRING, tag, cbor) {
    /**
     * The unchunked byte string as a [LongByteBuffer]. This property is lazy and will only be computed if it is accessed.
     */
    val longByteBuffer: LongByteBuffer by lazy {
        buffer ?: run {
            require(!chunked) { "Chunked encoding should not access longByteBuffer and should use chunkFlow" }
            requireNotNull(cbor) { "buffer or cbor must be non-null" }
            val initialByte = cbor.readByte(0L)
            val additionalInfo = AdditionalInfo.ofByte(initialByte)
            val offset: Long =
                when (additionalInfo) {
                    AdditionalInfo.DIRECT -> 1
                    AdditionalInfo.ONE_BYTE -> 2
                    AdditionalInfo.TWO_BYTES -> 3
                    AdditionalInfo.FOUR_BYTES -> 5
                    AdditionalInfo.EIGHT_BYTES -> 9
                    AdditionalInfo.INDEFINITE -> TODO()
                    AdditionalInfo.RESERVED -> throw CborException("Reserved additional information")
                }
            cbor.asSlice(offset).asLongByteBuffer()
        }
    }

    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer {
        val encodedTagByteBuffer = tag?.encodeCbor(buffer)
        val encodedTagBufferSize = encodedTagByteBuffer?.remaining() ?: 0

        if (buffer != null && encodedTagByteBuffer == buffer) {
            // prepare the buffer for writing
            buffer.position(buffer.limit())
            buffer.limit(buffer.capacity())
        }

        if (chunked) {
            requireNotNull(buffer) { "You must provide a pre-allocated buffer for chunked encoding" }
        }

        val length = if (chunked) 0uL else longByteBuffer.remaining().toULong()
        val additionalInfo =
            when (length) {
                in 0uL..23uL -> AdditionalInfo.DIRECT
                in 24uL..255uL -> AdditionalInfo.ONE_BYTE
                in 256uL..65535uL -> AdditionalInfo.TWO_BYTES
                in 65536uL..4294967295uL -> AdditionalInfo.FOUR_BYTES
                else -> AdditionalInfo.EIGHT_BYTES
            }

        val buf =
            buffer ?: LongByteBuffer.allocate(
                encodedTagBufferSize +
                    (
                        cbor?.asLongByteBuffer()?.remaining()
                            ?: run {
                                when (additionalInfo) {
                                    AdditionalInfo.DIRECT -> 1uL
                                    AdditionalInfo.ONE_BYTE -> 2uL
                                    AdditionalInfo.TWO_BYTES -> 3uL
                                    AdditionalInfo.FOUR_BYTES -> 5uL
                                    // AdditionalInfo.EIGHT_BYTES
                                    else -> 9uL
                                } + length
                            }.toLong()
                    )
            )

        if (buf != encodedTagByteBuffer) {
            // copy/write the value of any tag(s) first if it's not already written (same buffer)
            encodedTagByteBuffer?.let { buf.put(it) }
        }

        cbor?.let {
            // write the encoded cbor value if it already exists
            buf.put(it.asLongByteBuffer())
        } ?: run {
            if (chunked) {
                buf.put(((majorType.value shl 5) or AdditionalInfo.INDEFINITE.value).toByte())
                chunkWriterFlow.collect { cborByteString ->
                    require(
                        !cborByteString.chunked
                    ) { "You cannot nest chunked CborByteStrings. Only top level should be flagged as chunked." }
                    cborByteString.encodeCbor(buf)
                    // prepare the buffer for continued writing
                    buf.position(buf.limit())
                    buf.limit(buf.capacity())
                }
                // BREAK character to mark end of the chunks
                buf.put(((CborMajorType.OTHER.value shl 5) or AdditionalInfo.INDEFINITE.value).toByte())
            } else {
                // create the encoded cbor value if it doesn't exist
                when (additionalInfo) {
                    AdditionalInfo.DIRECT -> {
                        buf.put(((majorType.value shl 5) or (length and 0x1fuL)).toByte())
                    }

                    AdditionalInfo.ONE_BYTE -> {
                        buf.put(((majorType.value shl 5) or AdditionalInfo.ONE_BYTE.value).toByte())
                        buf.put(length.toByte())
                    }

                    AdditionalInfo.TWO_BYTES -> {
                        buf.put(((majorType.value shl 5) or AdditionalInfo.TWO_BYTES.value).toByte())
                        buf.putShort(length.toShort())
                    }

                    AdditionalInfo.FOUR_BYTES -> {
                        buf.put(((majorType.value shl 5) or AdditionalInfo.FOUR_BYTES.value).toByte())
                        buf.putInt(length.toInt())
                    }

                    AdditionalInfo.EIGHT_BYTES -> {
                        buf.put(((majorType.value shl 5) or AdditionalInfo.EIGHT_BYTES.value).toByte())
                        buf.putLong(length.toLong())
                    }

                    else -> throw CborException("Invalid additional info for CborByteString")
                }
                buf.put(longByteBuffer)
            }
        }
        return buf.flip()
    }

    /**
     * Unchunks a CborByteString that is chunked. This will consume the chunkReaderFlow and return a new CborByteString
     * that is deterministic (not chunked).
     */
    suspend fun unchunked(): CborByteString {
        require(chunked) { "You cannot unchunk a CborByteString that is not chunked." }
        val chunks = mutableListOf<CborByteString>()
        chunkReaderFlow.collect {
            chunks.add(it)
        }
        val longByteBuffer = LongByteBuffer.allocate(chunks.sumOf { it.longByteBuffer.remaining() })
        chunks.forEach {
            longByteBuffer.put(it.longByteBuffer)
        }
        return CborByteString(buffer = longByteBuffer.flip(), tag = tag)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CborByteString) return false
        if (longByteBuffer != other.longByteBuffer) return false
        if (!super.equals(other)) return false
        return true
    }

    override fun hashCode(): Int {
        return javaClass.hashCode()
    }

    override fun toString(): String {
        val byteBufferString =
            if (!chunked) {
                longByteBuffer.toString()
            } else {
                ""
            }
        return "CborByteString(byteBuffer=$byteBufferString, tag=$tag, chunked=$chunked)"
    }
}
