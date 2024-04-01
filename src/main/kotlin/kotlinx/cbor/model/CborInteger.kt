package kotlinx.cbor.model

import kotlinx.cbor.ktx.readByte
import java.lang.foreign.MemorySegment
import java.math.BigInteger

/**
 * Represents an integer value either positive or negative.
 */
class CborInteger(
    value: BigInteger? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborDiscreteNumber(
        value?.let {
            if (it.signum() == -1) {
                require(it >= MIN_VALUE) { "NegativeInteger value must be greater than or equal to -18446744073709551616" }
                MINUS_ONE.subtract(it).abs().toLong().toULong()
            } else {
                require(it >= BigInteger.ZERO) { "PositiveInteger value must be positive" }
                require(it <= MAX_VALUE) { "PositiveInteger value must be less than or equal to 18446744073709551615" }
                it.toLong().toULong()
            }
        },
        value?.let {
            if (it.signum() == -1) CborMajorType.NEGATIVE_INTEGER else CborMajorType.POSITIVE_INTEGER
        } ?: run {
            requireNotNull(cbor) { "value or cbor must be non-null" }
            CborMajorType.fromByte(cbor.readByte(0))
        },
        tag,
        cbor
    ) {
    val value: BigInteger by lazy {
        value ?: super.ulongValue.let {
            if (majorType == CborMajorType.NEGATIVE_INTEGER) {
                MINUS_ONE - it.toString().toBigInteger()
            } else {
                it.toString().toBigInteger()
            }
        }
    }

    constructor(value: Long, tag: CborTag? = null, cbor: MemorySegment? = null) : this(value.toBigInteger(), tag, cbor)
    constructor(value: String, tag: CborTag? = null, cbor: MemorySegment? = null) : this(BigInteger(value), tag, cbor)

    override fun toString(): String {
        return "CborInteger(value=$value, tag=$tag)"
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        if (!super.equals(other)) return false

        other as CborInteger

        return value == other.value
    }

    private var hashCode: Int? = null

//    override fun hashCode(): Int {
//        if (hashCode != null) return hashCode!!
//        var result = super.hashCode()
//        result = 31 * result + value.hashCode()
//        hashCode = result
//        return result
//    }

    companion object {
        val MINUS_ONE by lazy { "-1".toBigInteger() }
        val MIN_VALUE by lazy { "-18446744073709551616".toBigInteger() }
        val MAX_VALUE by lazy { "18446744073709551615".toBigInteger() }
    }
}
