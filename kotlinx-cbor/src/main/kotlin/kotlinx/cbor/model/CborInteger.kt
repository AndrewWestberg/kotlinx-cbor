package kotlinx.cbor.model

import kotlinx.cbor.CborException
import java.lang.foreign.MemorySegment
import java.math.BigInteger

/**
 * An integer in the basic CBOR range `-2^64` through `2^64 - 1`.
 *
 * Constructing from signed or unsigned 8-, 16-, 32-, or 64-bit primitives and reading via
 * [byteValueExact], [shortValueExact], [intValueExact], [longValueExact], [uintValueExact], or
 * [ulongValueExact] operates directly on the 64-bit wire representation without allocating a [BigInteger].
 */
class CborInteger : CborDiscreteNumber {
    private var cachedValue: BigInteger?

    internal constructor(
        value: BigInteger? = null,
        tag: CborTag? = null,
        cbor: MemorySegment?,
    ) : super(
        value?.let {
            require(it >= MIN_VALUE && it <= MAX_VALUE) {
                "Integer outside 64-bit CBOR range [-2^64, 2^64-1]; use CborInteger.fromBigInteger or CborBignum for Tag 2/3 bignums"
            }
            if (it.signum() < 0) it.not().toLong().toULong() else it.toLong().toULong()
        },
        resolveIntegerSliceMajorType(value, cbor),
        tag,
        cbor,
    ) {
        if (majorType != CborMajorType.POSITIVE_INTEGER && majorType != CborMajorType.NEGATIVE_INTEGER) {
            throw CborException("Expected CborInteger major type POSITIVE_INTEGER or NEGATIVE_INTEGER, got $majorType")
        }
        cachedValue = value
    }

    internal constructor(
        trusted: TrustedSlice,
        ulongValue: ULong,
        majorType: CborMajorType,
        tag: CborTag?,
        cbor: MemorySegment?,
        cachedBigInt: BigInteger? = null,
    ) : super(ulongValue, majorType, tag, cbor, trustedSlice = trusted === TrustedSlice) {
        cachedValue = cachedBigInt
    }

    val value: BigInteger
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

    @JvmOverloads
    constructor(value: Byte, tag: CborTag? = null) : this(value.toLong(), tag)

    @JvmOverloads
    constructor(value: Short, tag: CborTag? = null) : this(value.toLong(), tag)

    @JvmOverloads
    constructor(value: Int, tag: CborTag? = null) : this(value.toLong(), tag)

    @JvmOverloads
    constructor(value: Long, tag: CborTag? = null) : super(
        if (value < 0L) value.inv().toULong() else value.toULong(),
        if (value < 0L) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER,
        tag,
        null,
        trustedSlice = true,
    ) {
        cachedValue = null
    }

    private constructor(
        unsignedBits: Long,
        tag: CborTag?,
        unsignedMarker: Boolean,
    ) : super(
        unsignedBits.toULong(),
        CborMajorType.POSITIVE_INTEGER,
        tag,
        null,
        trustedSlice = unsignedMarker,
    ) {
        cachedValue = null
    }

    @JvmOverloads
    constructor(value: BigInteger, tag: CborTag? = null) : this(value, tag, null)

    @JvmOverloads
    constructor(value: String, tag: CborTag? = null) : this(BigInteger(value), tag, null)

    internal constructor(value: Long, tag: CborTag? = null, cbor: MemorySegment?) : super(
        if (value < 0L) value.inv().toULong() else value.toULong(),
        if (cbor != null) {
            resolveIntegerSliceMajorType(null, cbor).also { sliceMajor ->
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
        },
        tag,
        cbor,
    ) {
        if (majorType != CborMajorType.POSITIVE_INTEGER && majorType != CborMajorType.NEGATIVE_INTEGER) {
            throw CborException("Expected CborInteger major type POSITIVE_INTEGER or NEGATIVE_INTEGER, got $majorType")
        }
        cachedValue = null
    }

    internal constructor(value: String, tag: CborTag? = null, cbor: MemorySegment?) : this(BigInteger(value), tag, cbor)

    internal fun copyWithTag(newTag: CborTag?): CborInteger =
        CborInteger(
            trusted = TrustedSlice,
            ulongValue = ulongValue,
            majorType = majorType,
            tag = newTag,
            cbor = cbor,
            cachedBigInt = cachedValue,
        )

    companion object {
        val MINUS_ONE: BigInteger = BigInteger.valueOf(-1)
        val MIN_VALUE: BigInteger = BigInteger.ONE.shiftLeft(64).negate()
        val MAX_VALUE: BigInteger = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)

        operator fun invoke(
            value: UByte,
            tag: CborTag? = null,
        ): CborInteger = CborInteger(value.toULong().toLong(), tag, unsignedMarker = true)

        operator fun invoke(
            value: UShort,
            tag: CborTag? = null,
        ): CborInteger = CborInteger(value.toULong().toLong(), tag, unsignedMarker = true)

        operator fun invoke(
            value: UInt,
            tag: CborTag? = null,
        ): CborInteger = CborInteger(value.toULong().toLong(), tag, unsignedMarker = true)

        operator fun invoke(
            value: ULong,
            tag: CborTag? = null,
        ): CborInteger = CborInteger(value.toLong(), tag, unsignedMarker = true)

        @JvmStatic
        @JvmOverloads
        fun fromBigInteger(
            value: BigInteger,
            tag: CborTag? = null,
        ): CborDataItem = CborBignum.encode(value, enclosingTag = tag, preferBasicInteger = true)
    }
}
