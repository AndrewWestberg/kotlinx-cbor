package kotlinx.cbor.model

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.cbor.CborException
import kotlinx.cbor.ktx.readByte
import kotlinx.cbor.ktx.readInt
import kotlinx.cbor.ktx.readLong
import kotlinx.cbor.ktx.readShort
import kotlinx.cbor.ktx.writeByte
import kotlinx.cbor.ktx.writeInt
import kotlinx.cbor.ktx.writeLong
import kotlinx.cbor.ktx.writeShort
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment

/**
 * Represents an integer value either positive or negative. It mostsly exists as a holder for value so math can be done..
 */
abstract class DiscreteNumber(
    value: ULong? = null,
    majorType: CborMajorType,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborDataItem(majorType, tag, cbor) {
    private val log by lazy { KotlinLogging.logger { } }
    val value: ULong by lazy { value ?: decodeCbor() }

    private fun decodeCbor(): ULong {
        _cbor?.let { buffer ->
            log.trace {
                // dump buffer to log
                val bytes = ByteArray(buffer.asByteBuffer().remaining())
                buffer.asByteBuffer().get(bytes)
                "buffer: ${bytes.toHexString()}"
            }

            val initialByte = buffer.readByte(0L)
            val additionalInfo = AdditionalInfo.ofByte(initialByte)
            return when (additionalInfo) {
                AdditionalInfo.DIRECT -> (initialByte.toULong() and 0x1fuL)
                AdditionalInfo.ONE_BYTE -> buffer.readByte(1L).toULong()
                AdditionalInfo.TWO_BYTES -> buffer.readShort(1L)
                AdditionalInfo.FOUR_BYTES -> buffer.readInt(1L)
                AdditionalInfo.EIGHT_BYTES -> buffer.readLong(1L)
                AdditionalInfo.INDEFINITE -> throw CborException("Indefinite length not supported for positive integers")
                AdditionalInfo.RESERVED -> throw CborException("Reserved additional information")
            }
        } ?: throw CborException("No cbor buffer to read from")
    }

    override fun encodeCbor(): MemorySegment {
        val encodedTagMemorySegment = tag?.cbor
        val encodedTagMemorySegmentSize = encodedTagMemorySegment?.byteSize() ?: 0

        val additionalInfo =
            when (value) {
                in 0uL..23uL -> AdditionalInfo.DIRECT
                in 24uL..255uL -> AdditionalInfo.ONE_BYTE
                in 256uL..65535uL -> AdditionalInfo.TWO_BYTES
                in 65536uL..4294967295uL -> AdditionalInfo.FOUR_BYTES
                else -> AdditionalInfo.EIGHT_BYTES
            }
        val buffer =
            Arena.ofAuto().allocate(
                when (additionalInfo) {
                    AdditionalInfo.DIRECT -> 1
                    AdditionalInfo.ONE_BYTE -> 2
                    AdditionalInfo.TWO_BYTES -> 3
                    AdditionalInfo.FOUR_BYTES -> 5
                    AdditionalInfo.EIGHT_BYTES -> 9
                    else -> throw CborException("Unreachable code")
                } + encodedTagMemorySegmentSize
            )

        // write the value of any tag(s) first
        val writePos =
            encodedTagMemorySegment?.let {
                buffer.copyFrom(it)
                encodedTagMemorySegmentSize
            } ?: 0L

        when (additionalInfo) {
            AdditionalInfo.DIRECT -> {
                buffer.writeByte(writePos, ((majorType.value shl 5) or (value and 0x1fuL)).toByte())
            }
            AdditionalInfo.ONE_BYTE -> {
                buffer.writeByte(writePos, ((majorType.value shl 5) or AdditionalInfo.ONE_BYTE.value).toByte())
                buffer.writeByte(writePos + 1, value.toByte())
            }
            AdditionalInfo.TWO_BYTES -> {
                buffer.writeByte(writePos, ((majorType.value shl 5) or AdditionalInfo.TWO_BYTES.value).toByte())
                buffer.writeShort(writePos + 1, value)
            }
            AdditionalInfo.FOUR_BYTES -> {
                buffer.writeByte(writePos, ((majorType.value shl 5) or AdditionalInfo.FOUR_BYTES.value).toByte())
                buffer.writeInt(writePos + 1, value)
            }
            AdditionalInfo.EIGHT_BYTES -> {
                buffer.writeByte(writePos, ((majorType.value shl 5) or AdditionalInfo.EIGHT_BYTES.value).toByte())
                buffer.writeLong(writePos + 1, value)
            }
            else -> throw CborException("Unreachable code")
        }
        return buffer
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DiscreteNumber) return false
        if (value != other.value) return false
        if (!super.equals(other)) return false

        return true
    }

    override fun hashCode(): Int {
        return javaClass.hashCode()
    }
}
