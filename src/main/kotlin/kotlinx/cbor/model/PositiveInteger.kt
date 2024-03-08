package kotlinx.cbor.model

import java.lang.foreign.MemorySegment

class PositiveInteger(
    value: ULong? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : DiscreteNumber(value, CborMajorType.POSITIVE_INTEGER, tag, cbor) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PositiveInteger) return false
        if (!super.equals(other)) return false
        return true
    }

    override fun hashCode(): Int {
        return javaClass.hashCode()
    }

    override fun toString(): String {
        return "PositiveInteger(value=$value, tag=$tag)"
    }
}
