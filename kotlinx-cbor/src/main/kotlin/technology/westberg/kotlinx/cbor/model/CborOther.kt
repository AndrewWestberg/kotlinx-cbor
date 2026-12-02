package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.doubleToHalfBits
import java.lang.foreign.MemorySegment

/**
 * Sealed base class for CBOR major-type-7 data items ([CborSimpleValue] and [CborFloat]).
 *
 * @constructor Creates a major-type-7 CBOR item with the given wire encoding `type` and optional enclosing `tag`.
 * @param type Major-type-7 wire encoding category.
 * @param tag Optional innermost semantic tag enclosing this item.
 * @param rawSlice Optional retained raw wire slice.
 * @param trustedSlice Whether `rawSlice` has already been validated.
 */
public sealed class CborOther protected constructor(
    type: CborOtherType,
    tag: CborTag?,
    rawSlice: Any?,
    trustedSlice: Boolean,
) : CborDataItem(CborMajorType.OTHER, tag, rawSlice) {
    /** Major-type-7 wire encoding category for this item. */
    public val type: CborOtherType
        get() = CborOtherType.byOrdinal((flags ushr OTHER_TYPE_SHIFT) and 0x7)

    init {
        var f = (flags and OTHER_TYPE_MASK.inv()) or ((type.ordinal and 0x7) shl OTHER_TYPE_SHIFT)
        if (rawSlice != null) {
            val code = wireWidthCodeFromRawSlice(rawSlice)
            if (code != 0) {
                f = (f and WIRE_WIDTH_MASK.inv()) or (code shl WIRE_WIDTH_SHIFT)
            }
        }
        flags = f
        if (!trustedSlice) {
            val slice = rawSlice as? MemorySegment
            if (slice != null) {
                validateOtherSlice(slice, type, cborTypeName("CborOther"))
            }
        }
    }

    @get:JvmSynthetic
    internal val wireWidthCode: Int
        get() = (flags ushr WIRE_WIDTH_SHIFT) and 0x7

    @get:JvmSynthetic
    override val hasRawWire: Boolean
        get() = (flags and WIRE_WIDTH_MASK) != 0

    @JvmSynthetic
    override fun rawByteSizeOrNull(): Long? {
        val c = wireWidthCode
        return if (c == 0) null else wireLenFromWidthCode(c).toLong()
    }

    @JvmSynthetic
    override fun clearRawWire() {
        flags = flags and WIRE_WIDTH_MASK.inv()
    }

    override val additionalInfo: AdditionalInfo
        get() =
            when (type) {
                CborOtherType.SIMPLE_VALUE -> AdditionalInfo.DIRECT
                CborOtherType.SIMPLE_VALUE_NEXT_BYTE -> AdditionalInfo.ONE_BYTE
                CborOtherType.IEEE_754_HALF_PRECISION_FLOAT -> AdditionalInfo.TWO_BYTES
                CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT -> AdditionalInfo.FOUR_BYTES
                CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT -> AdditionalInfo.EIGHT_BYTES
                CborOtherType.BREAK -> AdditionalInfo.DIRECT
            }

    @JvmSynthetic
    override fun encodedSize(): ULong =
        encodedItemSize {
            additionalInfo.headerSize(onIndefinite = { 1uL })
        }

    @Throws(CborException::class)
    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
        encodeItem(buffer) { buf ->
            when (val self = this) {
                is CborSimpleValue -> {
                    if (self.cborSimpleValueType == CborSimpleValueType.RESERVED) {
                        throw CborException("Reserved simple value type")
                    }
                    val info =
                        when (self.type) {
                            CborOtherType.SIMPLE_VALUE -> AdditionalInfo.DIRECT
                            CborOtherType.SIMPLE_VALUE_NEXT_BYTE -> AdditionalInfo.ONE_BYTE
                            else -> throw CborException("Invalid simple value encoding type: ${self.type}")
                        }
                    writeDefiniteHeader(buf, self.unsignedValue.toULong(), info)
                }
                is CborFloat -> {
                    when (self.type) {
                        CborOtherType.IEEE_754_HALF_PRECISION_FLOAT ->
                            writeDefiniteHeader(buf, doubleToHalfBits(self.value).toULong(), AdditionalInfo.TWO_BYTES)
                        CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT ->
                            writeDefiniteHeader(buf, self.floatRawBits().toUInt().toULong(), AdditionalInfo.FOUR_BYTES)
                        CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT ->
                            writeDefiniteHeader(buf, self.value.toRawBits().toULong(), AdditionalInfo.EIGHT_BYTES)
                        else -> throw CborException("Invalid float encoding type: ${self.type}")
                    }
                }
            }
        }

    /**
     * Compares this major-type-7 item with [other] by runtime class, [majorType], and enclosing [tag] chain.
     *
     * Subclasses override this method to also compare their simple value or floating-point payload.
     *
     * @param other Object to compare against.
     * @return `true` if [other] has the same runtime class, [majorType], and [tag] chain.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        return super.equals(other)
    }

    /**
     * Computes a hash code from this item's [majorType] and enclosing [tag] chain.
     *
     * @return Hash code consistent with [equals].
     */
    override fun hashCode(): Int = super.hashCode()
}
