package kotlinx.cbor.model

import kotlinx.cbor.CborException
import java.lang.foreign.MemorySegment
import java.math.BigInteger

/** An integer in the CBOR range -2^64 through 2^64-1. */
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
        cbor: MemorySegment,
    ) : super(trusted, ulongValue, majorType, tag, cbor) {
        cachedValue = null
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
    constructor(value: BigInteger, tag: CborTag? = null) : this(value, tag, null)

    @JvmOverloads
    constructor(value: Long, tag: CborTag? = null) : this(BigInteger.valueOf(value), tag, null)

    @JvmOverloads
    constructor(value: String, tag: CborTag? = null) : this(BigInteger(value), tag, null)

    internal constructor(value: Long, tag: CborTag? = null, cbor: MemorySegment?) : this(BigInteger.valueOf(value), tag, cbor)
    internal constructor(value: String, tag: CborTag? = null, cbor: MemorySegment?) : this(BigInteger(value), tag, cbor)

    override fun toString(): String = "CborInteger(value=$value, tag=$tag)"

    companion object {
        val MINUS_ONE: BigInteger = BigInteger.valueOf(-1)
        val MIN_VALUE: BigInteger = BigInteger.ONE.shiftLeft(64).negate()
        val MAX_VALUE: BigInteger = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)

        @JvmStatic
        @JvmOverloads
        fun fromBigInteger(
            value: BigInteger,
            tag: CborTag? = null,
        ): CborDataItem = CborBignum.encode(value, enclosingTag = tag, preferBasicInteger = true)
    }
}
