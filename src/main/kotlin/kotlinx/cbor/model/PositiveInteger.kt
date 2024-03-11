package kotlinx.cbor.model

import java.lang.foreign.MemorySegment
import java.math.BigInteger

class PositiveInteger(
    value: BigInteger? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : DiscreteNumber(
        value?.let {
            require(it >= BigInteger.ZERO) { "PositiveInteger value must be positive" }
            require(it <= MAX_VALUE) { "PositiveInteger value must be less than or equal to 18446744073709551615" }
            it.toLong().toULong()
        },
        CborMajorType.POSITIVE_INTEGER,
        tag,
        cbor
    ) {
    val value: BigInteger by lazy {
        value ?: super.ulongValue.let {
            if (it <= Long.MAX_VALUE.toULong()) {
                it.toLong().toBigInteger()
            } else {
                it.toString().toBigInteger()
            }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PositiveInteger) return false
        if (value != other.value) return false
        if (!super.equals(other)) return false
        return true
    }

    override fun hashCode(): Int {
        return javaClass.hashCode()
    }

    override fun toString(): String {
        return "PositiveInteger(value=$value, tag=$tag)"
    }

    companion object {
        val MAX_VALUE = "18446744073709551615".toBigInteger()
    }
}
