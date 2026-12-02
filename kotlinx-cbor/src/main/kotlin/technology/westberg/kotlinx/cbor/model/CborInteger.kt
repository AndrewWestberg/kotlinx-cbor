package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import java.lang.foreign.MemorySegment
import java.math.BigInteger

/**
 * Represents an integer in the basic CBOR range `-2^64` through `2^64 - 1` (major types 0 and 1).
 *
 * Constructing from signed or unsigned 8-, 16-, 32-, or 64-bit primitives and reading via
 * [byteValueExact], [shortValueExact], [intValueExact], [longValueExact], [ubyteValueExact],
 * [ushortValueExact], [uintValueExact], or [ulongValueExact] operates directly on the 64-bit wire
 * representation without allocating a [BigInteger]. For arbitrary-precision integers outside this
 * range, use [fromBigInteger] or [CborBignum].
 */
public class CborInteger : CborDiscreteNumber {
    private var cachedValue: BigInteger?

    private constructor(
        value: BigInteger?,
        tag: CborTag?,
        rawSlice: Any?,
    ) : super(
        value?.let {
            require(it >= MIN_VALUE && it <= MAX_VALUE) {
                "Integer outside 64-bit CBOR range [-2^64, 2^64-1]; use CborInteger.fromBigInteger or CborBignum for Tag 2/3 bignums"
            }
            if (it.signum() < 0) it.not().toLong() else it.toLong()
        } ?: 0L,
        value != null,
        resolveIntegerSliceMajorType(value, rawSlice as? MemorySegment),
        tag,
        rawSlice,
        trustedSlice = false,
    ) {
        if (majorType != CborMajorType.POSITIVE_INTEGER && majorType != CborMajorType.NEGATIVE_INTEGER) {
            throw CborException("Expected CborInteger major type POSITIVE_INTEGER or NEGATIVE_INTEGER, got $majorType")
        }
        cachedValue = value
    }

    private constructor(
        rawBits: Long,
        majorType: CborMajorType,
        tag: CborTag?,
        rawSlice: Any?,
        wireWidthCode: Int,
        cachedBigInt: BigInteger?,
        trustedSlice: Boolean,
    ) : super(rawBits, true, majorType, tag, rawSlice, trustedSlice = trustedSlice) {
        if (wireWidthCode != 0) {
            flags = (flags and WIRE_WIDTH_MASK.inv()) or (wireWidthCode shl WIRE_WIDTH_SHIFT)
        }
        cachedValue = cachedBigInt
    }

    /** Lazily materialized arbitrary-precision [BigInteger] value of this CBOR integer. */
    public val value: BigInteger
        get() =
            cachedValue ?: run {
                val unsigned =
                    if (ulongValue <= Long.MAX_VALUE.toULong()) {
                        BigInteger.valueOf(ulongValue.toLong())
                    } else {
                        BigInteger.valueOf(ulongValue.toLong() and Long.MAX_VALUE).setBit(63)
                    }
                (if (majorType == CborMajorType.NEGATIVE_INTEGER) unsigned.not() else unsigned).also { cachedValue = it }
            }

    /**
     * Creates a [CborInteger] from a signed [Byte].
     *
     * @param value Signed 8-bit integer value.
     * @param tag Optional innermost semantic [CborTag] enclosing this integer.
     */
    @JvmOverloads
    public constructor(value: Byte, tag: CborTag? = null) : this(value.toLong(), tag)

    /**
     * Creates a [CborInteger] from a signed [Short].
     *
     * @param value Signed 16-bit integer value.
     * @param tag Optional innermost semantic [CborTag] enclosing this integer.
     */
    @JvmOverloads
    public constructor(value: Short, tag: CborTag? = null) : this(value.toLong(), tag)

    /**
     * Creates a [CborInteger] from a signed [Int].
     *
     * @param value Signed 32-bit integer value.
     * @param tag Optional innermost semantic [CborTag] enclosing this integer.
     */
    @JvmOverloads
    public constructor(value: Int, tag: CborTag? = null) : this(value.toLong(), tag)

    /**
     * Creates a [CborInteger] from a signed [Long] without allocating a [BigInteger].
     *
     * @param value Signed 64-bit integer value.
     * @param tag Optional innermost semantic [CborTag] enclosing this integer.
     */
    @JvmOverloads
    public constructor(value: Long, tag: CborTag? = null) : super(
        if (value < 0L) value.inv() else value,
        true,
        if (value < 0L) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER,
        tag,
        null,
        trustedSlice = true,
    ) {
        cachedValue = null
    }

    /**
     * Creates a [CborInteger] from a [BigInteger] within the 64-bit CBOR range `[MIN_VALUE, MAX_VALUE]`.
     *
     * @param value Integer value from `-2^64` through `2^64 - 1`.
     * @param tag Optional innermost semantic [CborTag] enclosing this integer.
     * @throws IllegalArgumentException If `value` is outside `[MIN_VALUE, MAX_VALUE]`; use [fromBigInteger]
     * or [CborBignum.encode] for larger magnitudes.
     */
    @JvmOverloads
    public constructor(value: BigInteger, tag: CborTag? = null) : super(
        run {
            require(value >= MIN_VALUE && value <= MAX_VALUE) {
                "Integer outside 64-bit CBOR range [-2^64, 2^64-1]; use CborInteger.fromBigInteger or CborBignum for Tag 2/3 bignums"
            }
            if (value.signum() < 0) value.not().toLong() else value.toLong()
        },
        true,
        if (value.signum() < 0) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER,
        tag,
        null,
        trustedSlice = true,
    ) {
        cachedValue = value
    }

    /**
     * Creates a [CborInteger] by parsing a base-10 decimal [String] via [BigInteger].
     *
     * @param value Decimal integer string representing a value within `[MIN_VALUE, MAX_VALUE]`.
     * @param tag Optional innermost semantic [CborTag] enclosing this integer.
     * @throws NumberFormatException If `value` is not a valid base-10 integer string.
     * @throws IllegalArgumentException If the parsed value lies outside `[MIN_VALUE, MAX_VALUE]`.
     */
    @JvmOverloads
    public constructor(value: String, tag: CborTag? = null) : this(BigInteger(value), tag)

    private constructor(
        value: Long,
        tag: CborTag?,
        rawSlice: Any?,
        validateLongSlice: Boolean,
    ) : super(
        if (value < 0L) value.inv() else value,
        validateLongSlice,
        run {
            val seg = rawSlice as? MemorySegment
            if (seg != null) {
                resolveIntegerSliceMajorType(null, seg).also { sliceMajor ->
                    val expectedMajor = if (value < 0L) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER
                    if ((sliceMajor == CborMajorType.POSITIVE_INTEGER || sliceMajor == CborMajorType.NEGATIVE_INTEGER) &&
                        sliceMajor != expectedMajor
                    ) {
                        throw CborException("CborInteger value ($value) sign does not match CBOR slice major type ($sliceMajor)")
                    }
                }
            } else if (value < 0L) {
                CborMajorType.NEGATIVE_INTEGER
            } else {
                CborMajorType.POSITIVE_INTEGER
            }
        },
        tag,
        rawSlice,
        trustedSlice = false,
    ) {
        if (majorType != CborMajorType.POSITIVE_INTEGER && majorType != CborMajorType.NEGATIVE_INTEGER) {
            throw CborException("Expected CborInteger major type POSITIVE_INTEGER or NEGATIVE_INTEGER, got $majorType")
        }
        cachedValue = null
    }

    @JvmSynthetic
    internal fun cachedBigIntegerOrNull(): BigInteger? = cachedValue

    @JvmSynthetic
    internal fun copyWithTag(newTag: CborTag?): CborInteger =
        CborInteger(
            rawBits = ulongValue.toLong(),
            majorType = majorType,
            tag = newTag,
            rawSlice = null,
            wireWidthCode = wireWidthCode,
            cachedBigInt = cachedValue,
            trustedSlice = true,
        )

    /** Range constants and unsigned or arbitrary-precision factories for [CborInteger]. */
    public companion object {
        /** Constant [BigInteger] value `-1` used in major-type-1 negative integer calculations. */
        public val MINUS_ONE: BigInteger = BigInteger.valueOf(-1)

        /** Minimum basic 64-bit CBOR integer value (`-2^64`, `-18446744073709551616`). */
        public val MIN_VALUE: BigInteger = BigInteger.ONE.shiftLeft(64).negate()

        /** Maximum basic 64-bit CBOR integer value (`2^64 - 1`, `18446744073709551615`). */
        public val MAX_VALUE: BigInteger = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)

        /**
         * Creates an unsigned [CborInteger] from a [UByte] without allocating a [BigInteger].
         *
         * @param value Unsigned 8-bit integer value.
         * @param tag Optional innermost semantic [CborTag] enclosing this integer.
         * @return A [CborInteger] with [CborMajorType.POSITIVE_INTEGER].
         */
        @JvmSynthetic
        public operator fun invoke(
            value: UByte,
            tag: CborTag? = null,
        ): CborInteger = CborInteger(value.toULong().toLong(), CborMajorType.POSITIVE_INTEGER, tag, null, 0, null, trustedSlice = true)

        /**
         * Creates an unsigned [CborInteger] from a [UShort] without allocating a [BigInteger].
         *
         * @param value Unsigned 16-bit integer value.
         * @param tag Optional innermost semantic [CborTag] enclosing this integer.
         * @return A [CborInteger] with [CborMajorType.POSITIVE_INTEGER].
         */
        @JvmSynthetic
        public operator fun invoke(
            value: UShort,
            tag: CborTag? = null,
        ): CborInteger = CborInteger(value.toULong().toLong(), CborMajorType.POSITIVE_INTEGER, tag, null, 0, null, trustedSlice = true)

        /**
         * Creates an unsigned [CborInteger] from a [UInt] without allocating a [BigInteger].
         *
         * @param value Unsigned 32-bit integer value.
         * @param tag Optional innermost semantic [CborTag] enclosing this integer.
         * @return A [CborInteger] with [CborMajorType.POSITIVE_INTEGER].
         */
        @JvmSynthetic
        public operator fun invoke(
            value: UInt,
            tag: CborTag? = null,
        ): CborInteger = CborInteger(value.toULong().toLong(), CborMajorType.POSITIVE_INTEGER, tag, null, 0, null, trustedSlice = true)

        /**
         * Creates an unsigned [CborInteger] from a [ULong] without allocating a [BigInteger].
         *
         * @param value Unsigned 64-bit integer value.
         * @param tag Optional innermost semantic [CborTag] enclosing this integer.
         * @return A [CborInteger] with [CborMajorType.POSITIVE_INTEGER].
         */
        @JvmSynthetic
        public operator fun invoke(
            value: ULong,
            tag: CborTag? = null,
        ): CborInteger = CborInteger(value.toLong(), CborMajorType.POSITIVE_INTEGER, tag, null, 0, null, trustedSlice = true)

        @JvmSynthetic
        internal operator fun invoke(
            value: BigInteger? = null,
            tag: CborTag? = null,
            cbor: MemorySegment?,
        ): CborInteger = CborInteger(value, tag, cbor as Any?)

        @JvmSynthetic
        internal operator fun invoke(
            value: Long,
            tag: CborTag? = null,
            cbor: MemorySegment?,
        ): CborInteger = CborInteger(value, tag, cbor as Any?, validateLongSlice = true)

        @JvmSynthetic
        internal operator fun invoke(
            value: String,
            tag: CborTag? = null,
            cbor: MemorySegment?,
        ): CborInteger = CborInteger(BigInteger(value), tag, cbor as Any?)

        @JvmSynthetic
        internal fun trusted(
            ulongValue: ULong,
            majorType: CborMajorType,
            tag: CborTag?,
            cbor: Any?,
            cachedBigInt: BigInteger? = null,
        ): CborInteger = CborInteger(ulongValue.toLong(), majorType, tag, cbor, 0, cachedBigInt, trustedSlice = true)

        @JvmSynthetic
        internal fun trusted(
            ulongValue: ULong,
            majorType: CborMajorType,
            tag: CborTag?,
            wireLen: Int,
            cachedBigInt: BigInteger? = null,
        ): CborInteger =
            CborInteger(
                rawBits = ulongValue.toLong(),
                majorType = majorType,
                tag = tag,
                rawSlice = null,
                wireWidthCode = wireWidthCodeFromLen(wireLen),
                cachedBigInt = cachedBigInt,
                trustedSlice = true,
            )

        @JvmSynthetic
        internal fun trustedWithWidthCode(
            ulongValue: ULong,
            majorType: CborMajorType,
            tag: CborTag?,
            widthCode: Int,
            cachedBigInt: BigInteger? = null,
        ): CborInteger =
            CborInteger(
                rawBits = ulongValue.toLong(),
                majorType = majorType,
                tag = tag,
                rawSlice = null,
                wireWidthCode = widthCode,
                cachedBigInt = cachedBigInt,
                trustedSlice = true,
            )

        /**
         * Creates an unsigned [CborInteger] ([CborMajorType.POSITIVE_INTEGER]) from the raw 64 unsigned bits of [value].
         *
         * Interprets the 64 two's-complement bits of [value] as an unsigned integer from `0` through
         * `2^64 - 1` without allocating a [BigInteger] (for example, `-1L` encodes
         * `18446744073709551615`, `0x1bffffffffffffffff`).
         *
         * @param value Signed 64-bit integer whose raw bit pattern is interpreted as an unsigned integer.
         * @param tag Optional innermost semantic [CborTag] enclosing this integer.
         * @return A [CborInteger] with [CborMajorType.POSITIVE_INTEGER].
         */
        @JvmStatic
        @JvmOverloads
        public fun ofUnsigned(
            value: Long,
            tag: CborTag? = null,
        ): CborInteger = CborInteger(value, CborMajorType.POSITIVE_INTEGER, tag, null, 0, null, trustedSlice = true)

        /**
         * Encodes an arbitrary-precision [BigInteger] as a [CborInteger] when in `[MIN_VALUE, MAX_VALUE]`, or as a `Tag 2`/`Tag 3` bignum otherwise.
         *
         * Delegates to [CborBignum.encode] with `preferBasicInteger = true`.
         *
         * @param value Arbitrary-precision integer to encode.
         * @param tag Optional enclosing [CborTag].
         * @return A [CborInteger] or tagged [CborByteString] bignum representing [value].
         */
        @JvmStatic
        @JvmOverloads
        public fun fromBigInteger(
            value: BigInteger,
            tag: CborTag? = null,
        ): CborDataItem = CborBignum.encode(value, enclosingTag = tag, preferBasicInteger = true)
    }
}
