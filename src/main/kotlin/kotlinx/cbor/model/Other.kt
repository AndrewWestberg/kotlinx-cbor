package kotlinx.cbor.model

import kotlinx.cbor.CborException
import java.lang.foreign.MemorySegment
import java.nio.ByteBuffer

open class Other(
    val type: OtherType,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborDataItem(CborMajorType.OTHER, tag, cbor) {
    override fun encodeCbor(buffer: ByteBuffer?): ByteBuffer {
        val encodedTagByteBuffer = tag?.encodeCbor(buffer)
        val encodedTagBufferSize = encodedTagByteBuffer?.remaining() ?: 0

        if (buffer != null && encodedTagByteBuffer == buffer) {
            // prepare the buffer for writing
            buffer.position(buffer.limit())
            buffer.limit(buffer.capacity())
        }

        val buf =
            buffer ?: ByteBuffer.allocate(
                encodedTagBufferSize +
                    (
                        cbor?.asByteBuffer()?.remaining()
                            ?: when (type) {
                                OtherType.SIMPLE_VALUE -> 1
                                OtherType.SIMPLE_VALUE_NEXT_BYTE -> 2
                                OtherType.IEEE_754_HALF_PRECISION_FLOAT -> TODO()
                                OtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> TODO()
                                OtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> TODO()
                                OtherType.BREAK -> 1
                            }
                    )
            )

        if (buf != encodedTagByteBuffer) {
            // copy/write the value of any tag(s) first if it's not already written (same buffer)
            encodedTagByteBuffer?.let { buf.put(it) }
        }

        cbor?.let {
            // write the encoded cbor value if it already exists
            buf.put(it.asByteBuffer())
        } ?: run {
            // create the encoded cbor value if it doesn't exist
            when (type) {
                OtherType.SIMPLE_VALUE -> {
                    val simpleValue = this as SimpleValue
                    when (simpleValue.simpleValueType) {
                        SimpleValueType.RESERVED -> throw CborException("Reserved simple value type")
                        else -> buf.put(((7 shl 5) or simpleValue.simpleValueType.value.toInt()).toByte())
                    }
                }

                OtherType.SIMPLE_VALUE_NEXT_BYTE -> {
                    val simpleValueNextByte = this as SimpleValue
                    buf.put(((7 shl 5) or 24).toByte())
                    buf.put(simpleValueNextByte.value.toByte())
                }
                OtherType.IEEE_754_HALF_PRECISION_FLOAT -> TODO()
                OtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> TODO()
                OtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> TODO()
                OtherType.BREAK -> buf.put(((7 shl 5) or 0x1f).toByte())
            }
        }

        return buf.flip()
    }
}
