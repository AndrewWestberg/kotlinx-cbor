package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.ktx.readByte
import java.lang.foreign.MemorySegment

class CborByteString(
    buffer: LongByteBuffer? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborDataItem(CborMajorType.BYTE_STRING, tag, cbor) {
    val longByteBuffer: LongByteBuffer by lazy {
        buffer ?: run {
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

    override fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer {
        val encodedTagByteBuffer = tag?.encodeCbor(buffer)
        val encodedTagBufferSize = encodedTagByteBuffer?.remaining() ?: 0

        if (buffer != null && encodedTagByteBuffer == buffer) {
            // prepare the buffer for writing
            buffer.position(buffer.limit())
            buffer.limit(buffer.capacity())
        }

        val length = longByteBuffer.remaining().toULong()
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
        return buf.flip()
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
        return "CborByteString(byteBuffer=$longByteBuffer, tag=$tag)"
    }
}
