package kotlinx.cbor.model

import java.lang.foreign.MemorySegment

class CborFloat(
    value: Double? = null,
    type: CborOtherType = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborOther(type, tag, cbor) {
    val value: Double by lazy {
        value ?: 0.0
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CborFloat) return false
        if (value != other.value) return false
        if (!super.equals(other)) return false
        return true
    }

    override fun hashCode(): Int {
        return javaClass.hashCode()
    }

    override fun toString(): String {
        return "CborFloat(value=$value, tag=$tag)"
    }
}
