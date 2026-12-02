package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.ktx.readByte
import java.lang.foreign.MemorySegment

/**
 * Base class for discrete CBOR integer data items ([CborInteger], major types 0 and 1).
 *
 * Note that [ulongValue] (also aliased as [rawWireArgument]) exposes the **raw unsigned 64-bit
 * RFC 8949 header argument** (`n` for major type 0 where the numeric value is `n`, and `n` for
 * major type 1 where the numeric value is `-1 - n`, so `CborInteger(-1L).ulongValue == 0uL`).
 * To read the mathematical numeric value with range checking, use [byteValueExact],
 * [shortValueExact], [intValueExact], [longValueExact], [uintValueExact], or [ulongValueExact].
 */
public sealed class CborDiscreteNumber protected constructor(
    explicitBits: Long,
    hasExplicitValue: Boolean,
    majorType: CborMajorType,
    tag: CborTag?,
    rawSlice: Any?,
    trustedSlice: Boolean,
) : CborDataItem(majorType, tag, rawSlice) {
    /**
     * Raw unsigned 64-bit CBOR header argument (`n` in RFC 8949 Section 3.1).
     *
     * For [CborMajorType.POSITIVE_INTEGER] (major type 0), the numeric value equals `n`.
     * For [CborMajorType.NEGATIVE_INTEGER] (major type 1), the numeric value is `-1 - n`
     * (for example, `0uL` encodes `-1` and `ULong.MAX_VALUE` encodes `-2^64`).
     *
     * Prefer [ulongValueExact] or [longValueExact] when reading mathematical integer values.
     */
    @get:JvmName("getUlongValue")
    public val ulongValue: ULong =
        if (trustedSlice) {
            explicitBits.toULong()
        } else {
            decodeOrValidate(if (hasExplicitValue) explicitBits.toULong() else null, rawSlice as? MemorySegment)
        }

    init {
        if (rawSlice != null) {
            val code = wireWidthCodeFromRawSlice(rawSlice)
            if (code != 0) {
                flags = (flags and WIRE_WIDTH_MASK.inv()) or (code shl WIRE_WIDTH_SHIFT)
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
    override fun rawFirstByteOrNull(): Byte? {
        val c = wireWidthCode
        return if (c == 0) null else wireHeaderFirstByte(majorType.value, ulongValue, c)
    }

    @get:JvmSynthetic
    override val cbor: MemorySegment?
        get() {
            val c = wireWidthCode
            return if (c == 0) null else synthesizeHeaderSegment(majorType.value, ulongValue, c)
        }

    @JvmSynthetic
    override fun clearRawWire() {
        flags = flags and WIRE_WIDTH_MASK.inv()
    }

    @JvmSynthetic
    override fun writeRawWireToByteArray(
        dst: ByteArray,
        startPos: Int,
    ): Int = writeHeaderByWidthCodeToByteArray(majorType.value, ulongValue, wireWidthCode, dst, startPos)

    @JvmSynthetic
    override fun writeRawWireToSegment(
        dst: MemorySegment,
        startPos: Long,
    ): Long = writeHeaderByWidthCodeToSegment(majorType.value, ulongValue, wireWidthCode, dst, startPos)

    /**
     * Explicit alias for [ulongValue] returning the raw unsigned 64-bit CBOR wire header argument
     * (`n` for major type 0, or `-1 - value` for major type 1).
     */
    @get:JvmName("getRawWireArgument")
    public val rawWireArgument: ULong
        get() = ulongValue

    override val additionalInfo: AdditionalInfo
        get() = AdditionalInfo.ofLength(ulongValue)

    /** Extracts this integer as a signed [Byte], or throws [ArithmeticException] if outside `[-128, 127]`. */
    public fun byteValueExact(): Byte =
        byteValueOrNull()
            ?: throw ArithmeticException("CBOR integer ${toDecimalString()} out of Byte range")

    /** Extracts this integer as a signed [Short], or throws [ArithmeticException] if outside `[-32768, 32767]`. */
    public fun shortValueExact(): Short =
        shortValueOrNull()
            ?: throw ArithmeticException("CBOR integer ${toDecimalString()} out of Short range")

    /** Extracts this integer as a signed [Int], or throws [ArithmeticException] if outside `[Int.MIN_VALUE, Int.MAX_VALUE]`. */
    public fun intValueExact(): Int =
        intValueOrNull()
            ?: throw ArithmeticException("CBOR integer ${toDecimalString()} out of Int range")

    /** Extracts this integer as a signed [Long], or throws [ArithmeticException] if outside `[Long.MIN_VALUE, Long.MAX_VALUE]`. */
    public fun longValueExact(): Long =
        longValueOrNull()
            ?: throw ArithmeticException("CBOR integer ${toDecimalString()} out of Long range")

    /** Extracts this integer as an unsigned [UByte], or throws [ArithmeticException] if negative or `> 255`. */
    @JvmName("ubyteValueExact")
    public fun ubyteValueExact(): UByte =
        ubyteValueOrNull()
            ?: throw ArithmeticException("CBOR integer ${toDecimalString()} out of UByte range")

    /** Extracts this integer as an unsigned [UShort], or throws [ArithmeticException] if negative or `> 65535`. */
    @JvmName("ushortValueExact")
    public fun ushortValueExact(): UShort =
        ushortValueOrNull()
            ?: throw ArithmeticException("CBOR integer ${toDecimalString()} out of UShort range")

    /** Extracts this integer as an unsigned [UInt], or throws [ArithmeticException] if negative or `> UInt.MAX_VALUE`. */
    @JvmName("uintValueExact")
    public fun uintValueExact(): UInt =
        uintValueOrNull()
            ?: throw ArithmeticException("CBOR integer ${toDecimalString()} out of UInt range")

    /**
     * Extracts the mathematical unsigned [ULong] value of this integer, or throws [ArithmeticException]
     * if this integer is negative (`majorType == CborMajorType.NEGATIVE_INTEGER`).
     */
    @JvmName("ulongValueExact")
    public fun ulongValueExact(): ULong =
        ulongValueOrNull()
            ?: throw ArithmeticException("Negative CBOR integer ${toDecimalString()} out of ULong range")

    /** Returns this integer as a signed [Byte] if within `[-128, 127]`, or `null` otherwise. */
    public fun byteValueOrNull(): Byte? =
        if (majorType == CborMajorType.NEGATIVE_INTEGER) {
            if (ulongValue <= 127uL) ulongValue.toLong().inv().toByte() else null
        } else {
            if (ulongValue <= 127uL) ulongValue.toByte() else null
        }

    /** Returns this integer as a signed [Short] if within `[-32768, 32767]`, or `null` otherwise. */
    public fun shortValueOrNull(): Short? =
        if (majorType == CborMajorType.NEGATIVE_INTEGER) {
            if (ulongValue <= 32767uL) ulongValue.toLong().inv().toShort() else null
        } else {
            if (ulongValue <= 32767uL) ulongValue.toShort() else null
        }

    /** Returns this integer as a signed [Int] if within `[Int.MIN_VALUE, Int.MAX_VALUE]`, or `null` otherwise. */
    public fun intValueOrNull(): Int? =
        if (majorType == CborMajorType.NEGATIVE_INTEGER) {
            if (ulongValue <= Int.MAX_VALUE.toULong()) ulongValue.toLong().inv().toInt() else null
        } else {
            if (ulongValue <= Int.MAX_VALUE.toULong()) ulongValue.toInt() else null
        }

    /** Returns this integer as a signed [Long] if within `[Long.MIN_VALUE, Long.MAX_VALUE]`, or `null` otherwise. */
    public fun longValueOrNull(): Long? =
        if (majorType == CborMajorType.NEGATIVE_INTEGER) {
            if (ulongValue <= Long.MAX_VALUE.toULong()) ulongValue.toLong().inv() else null
        } else {
            if (ulongValue <= Long.MAX_VALUE.toULong()) ulongValue.toLong() else null
        }

    /** Returns this integer as an unsigned `UByte` if within `0 .. 255`, or `null` otherwise. */
    @JvmSynthetic
    public fun ubyteValueOrNull(): UByte? =
        if (majorType == CborMajorType.POSITIVE_INTEGER && ulongValue <= UByte.MAX_VALUE.toULong()) {
            ulongValue.toUByte()
        } else {
            null
        }

    /** Returns this integer as an unsigned `UShort` if within `0 .. 65535`, or `null` otherwise. */
    @JvmSynthetic
    public fun ushortValueOrNull(): UShort? =
        if (majorType == CborMajorType.POSITIVE_INTEGER && ulongValue <= UShort.MAX_VALUE.toULong()) {
            ulongValue.toUShort()
        } else {
            null
        }

    /** Returns this integer as an unsigned `UInt` if within `0 .. UInt.MAX_VALUE`, or `null` otherwise. */
    @JvmSynthetic
    public fun uintValueOrNull(): UInt? =
        if (majorType == CborMajorType.POSITIVE_INTEGER && ulongValue <= UInt.MAX_VALUE.toULong()) {
            ulongValue.toUInt()
        } else {
            null
        }

    /** Returns this integer as an unsigned `ULong` if non-negative, or `null` if negative. */
    @JvmSynthetic
    public fun ulongValueOrNull(): ULong? =
        if (majorType == CborMajorType.POSITIVE_INTEGER) ulongValue else null

    @JvmSynthetic
    internal fun toDecimalString(): String =
        if (majorType == CborMajorType.NEGATIVE_INTEGER) {
            if (ulongValue == ULong.MAX_VALUE) {
                "-18446744073709551616"
            } else {
                "-${ulongValue + 1uL}"
            }
        } else {
            ulongValue.toString()
        }

    @JvmSynthetic
    override fun encodedSize(): ULong =
        encodedItemSize {
            val typeName = cborTypeName("CborDiscreteNumber")
            additionalInfo.headerSize(
                onIndefinite = { throw CborException("Indefinite length not supported for $typeName") },
            )
        }

    private fun decodeOrValidate(
        explicitValue: ULong?,
        slice: MemorySegment?,
    ): ULong {
        val typeName = cborTypeName("CborDiscreteNumber")
        if (slice != null) {
            val decoded = validateDiscreteNumberSlice(slice, majorType, typeName)
            if (explicitValue != null && explicitValue != decoded) {
                val initial = slice.readByte(0L).toInt() and 0xff
                throw CborException(
                    "$typeName value ($explicitValue) does not match CBOR slice value ($decoded)",
                    offset = 0L,
                    offendingByte = initial,
                )
            }
            return explicitValue ?: decoded
        }
        return explicitValue ?: throw CborException("No CBOR slice provided for $typeName")
    }

    @Throws(CborException::class)
    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
        encodeItem(buffer) { buf ->
            writeDefiniteHeader(buf, ulongValue)
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        if (!super.equals(other)) return false

        other as CborDiscreteNumber

        return ulongValue == other.ulongValue
    }

    override fun hashCode(): Int = 31 * super.hashCode() + ulongValue.hashCode()
}
