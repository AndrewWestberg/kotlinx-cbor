package kotlinx.cbor.model

import kotlinx.cbor.ktx.readByte
import java.lang.foreign.MemorySegment
import java.math.BigInteger

/** An integer in the CBOR range -2^64 through 2^64-1. */
class CborInteger(
    value: BigInteger? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborDiscreteNumber(
        value?.let {
            require(it >= MIN_VALUE && it <= MAX_VALUE) { "Integer outside CBOR range" }
            if (it.signum() < 0) it.not().toLong().toULong() else it.toLong().toULong()
        },
        value?.let { if (it.signum() < 0) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER }
            ?: CborMajorType.fromByte(requireNotNull(cbor) { "value or cbor must be non-null" }.readByte(0)),
        tag,
        cbor,
    ) {
    init {
        require(majorType == CborMajorType.POSITIVE_INTEGER || majorType == CborMajorType.NEGATIVE_INTEGER) {
            "Expected an integer encoding"
        }
    }

    private var cachedValue: BigInteger? = value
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

    constructor(value: Long, tag: CborTag? = null, cbor: MemorySegment? = null) : this(BigInteger.valueOf(value), tag, cbor)
    constructor(value: String, tag: CborTag? = null, cbor: MemorySegment? = null) : this(BigInteger(value), tag, cbor)

    override fun toString(): String = "CborInteger(value=$value, tag=$tag)"

    companion object {
        val MINUS_ONE: BigInteger = BigInteger.valueOf(-1)
        val MIN_VALUE: BigInteger = BigInteger.ONE.shiftLeft(64).negate()
        val MAX_VALUE: BigInteger = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)
    }
}
