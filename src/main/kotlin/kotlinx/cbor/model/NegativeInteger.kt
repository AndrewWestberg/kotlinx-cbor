package kotlinx.cbor.model

import java.lang.foreign.MemorySegment
import java.math.BigInteger

class NegativeInteger(
    value: BigInteger? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : DiscreteNumber(
        value?.let {
            require(it < BigInteger.ZERO) { "NegativeInteger value must be negative bug was $it" }
            require(it >= MIN_VALUE) { "NegativeInteger value must be greater than or equal to -18446744073709551616" }

            MINUS_ONE.subtract(it).abs().toLong().toULong()
        },
        CborMajorType.NEGATIVE_INTEGER,
        tag,
        cbor
    ) {
    val value: BigInteger by lazy {
        value ?: super.ulongValue.let {
            MINUS_ONE - it.toString().toBigInteger()
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NegativeInteger) return false
        if (value != other.value) return false
        if (!super.equals(other)) return false
        return true
    }

    override fun hashCode(): Int {
        return javaClass.hashCode()
    }

    override fun toString(): String {
        return "NegativeInteger(value=$value, tag=$tag)"
    }

    companion object {
        val MINUS_ONE = "-1".toBigInteger()
        val MIN_VALUE = "-18446744073709551616".toBigInteger()
    }
}
