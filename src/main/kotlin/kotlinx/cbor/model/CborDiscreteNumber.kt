package kotlinx.cbor.model

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.ktx.readByte
import kotlinx.cbor.ktx.readInt
import kotlinx.cbor.ktx.readLong
import kotlinx.cbor.ktx.readShort
import java.lang.foreign.MemorySegment

/**
 * Represents an integer value either positive or negative.
 */
abstract class CborDiscreteNumber(
    private val value: ULong? = null,
    majorType: CborMajorType,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborDataItem(majorType, tag, cbor) {
    private val log by lazy { KotlinLogging.logger { } }
    val ulongValue: ULong by lazy { value ?: decodeCbor() }

    override val additionalInfo: AdditionalInfo by lazy {
        when (ulongValue) {
            in 0uL..23uL -> AdditionalInfo.DIRECT
            in 24uL..255uL -> AdditionalInfo.ONE_BYTE
            in 256uL..65535uL -> AdditionalInfo.TWO_BYTES
            in 65536uL..4294967295uL -> AdditionalInfo.FOUR_BYTES
            else -> AdditionalInfo.EIGHT_BYTES
        }
    }

    override fun encodedSize(): ULong {
        val tagLength = tag?.encodedSize() ?: 0uL
        return (
            cbor?.asLongByteBuffer()?.remaining()?.toULong() ?: run {
                val headerAndEncodedValueLength =
                    when (additionalInfo) {
                        AdditionalInfo.DIRECT -> 1uL
                        AdditionalInfo.ONE_BYTE -> 2uL
                        AdditionalInfo.TWO_BYTES -> 3uL
                        AdditionalInfo.FOUR_BYTES -> 5uL
                        AdditionalInfo.EIGHT_BYTES -> 9uL
                        AdditionalInfo.INDEFINITE -> throw CborException("Indefinite length not supported for positive integers")
                        AdditionalInfo.RESERVED -> throw CborException("Reserved additional information")
                    }
                headerAndEncodedValueLength
            }
        ) + tagLength
    }

    private fun decodeCbor(): ULong {
        cbor?.let { buffer ->
//            log.trace {
//                // dump buffer to log
//                val bytes = ByteArray(buffer.asByteBuffer().remaining())
//                buffer.asByteBuffer().get(bytes)
//                "buffer: ${bytes.toHexString()}"
//            }

            val initialByte = buffer.readByte(0L)
            val additionalInfo = AdditionalInfo.ofByte(initialByte)
            return when (additionalInfo) {
                AdditionalInfo.DIRECT -> (initialByte.toUByte().toULong() and 0x1fuL)
                AdditionalInfo.ONE_BYTE -> buffer.readByte(1L).toUByte().toULong()
                AdditionalInfo.TWO_BYTES -> buffer.readShort(1L)
                AdditionalInfo.FOUR_BYTES -> buffer.readInt(1L)
                AdditionalInfo.EIGHT_BYTES -> buffer.readLong(1L)
                AdditionalInfo.INDEFINITE -> throw CborException("Indefinite length not supported for positive integers")
                AdditionalInfo.RESERVED -> throw CborException("Reserved additional information")
            }
        } ?: throw CborException("No cbor buffer to read from")
    }

    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer {
        val encodedTagByteBuffer = tag?.encodeCbor(buffer)

        if (buffer != null && encodedTagByteBuffer == buffer) {
            // prepare the buffer for writing
            buffer.position(buffer.limit())
            buffer.limit(buffer.capacity())
        }

        val buf =
            buffer ?: LongByteBuffer.allocate(encodedSize().toLong())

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
                    buf.put(((majorType.value shl 5) or (ulongValue and 0x1fuL).toInt()).toByte())
                }

                AdditionalInfo.ONE_BYTE -> {
                    buf.put(((majorType.value shl 5) or AdditionalInfo.ONE_BYTE.value).toByte())
                    buf.put(ulongValue.toByte())
                }

                AdditionalInfo.TWO_BYTES -> {
                    buf.put(((majorType.value shl 5) or AdditionalInfo.TWO_BYTES.value).toByte())
                    buf.putShort(ulongValue.toShort())
                }

                AdditionalInfo.FOUR_BYTES -> {
                    buf.put(((majorType.value shl 5) or AdditionalInfo.FOUR_BYTES.value).toByte())
                    buf.putInt(ulongValue.toInt())
                }

                // AdditionalInfo.EIGHT_BYTES
                else -> {
                    buf.put(((majorType.value shl 5) or AdditionalInfo.EIGHT_BYTES.value).toByte())
                    buf.putLong(ulongValue.toLong())
                }
            }
        }
        return buf.flip()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        if (!super.equals(other)) return false

        other as CborDiscreteNumber

        return ulongValue == other.ulongValue
    }

    private var hashCode: Int? = null

    override fun hashCode(): Int {
        if (hashCode != null) return hashCode!!
        var result = super.hashCode()
        result = 31 * result + ulongValue.hashCode()
        return result.also { hashCode = it }
    }
}
