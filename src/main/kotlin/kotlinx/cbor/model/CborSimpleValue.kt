package kotlinx.cbor.model

import java.lang.foreign.MemorySegment

/**
 * Represents a CBOR simple value. Simple values are used to represent the values true, false, null, and undefined, as
 * well as a range of unassigned values.
 */
class CborSimpleValue(
    val value: Byte,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborOther(
        if (value.toUByte() <= 23.toUByte()) {
            CborOtherType.SIMPLE_VALUE
        } else {
            CborOtherType.SIMPLE_VALUE_NEXT_BYTE
        },
        tag,
        cbor,
    ) {
    constructor(
        cborSimpleValueType: CborSimpleValueType,
        tag: CborTag? = null,
        cbor: MemorySegment? = null
    ) : this(cborSimpleValueType.value.toByte(), tag, cbor)

    val cborSimpleValueType: CborSimpleValueType by lazy {
        if (super.type == CborOtherType.SIMPLE_VALUE) {
            CborSimpleValueType.ofByte(value)
        } else {
            CborSimpleValueType.UNALLOCATED
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        if (!super.equals(other)) return false

        other as CborSimpleValue

        if (value != other.value) return false
        if (cborSimpleValueType != other.cborSimpleValueType) return false

        return true
    }

    private var hashCode: Int? = null

//    override fun hashCode(): Int {
//        if (hashCode != null) return hashCode!!
//        var result = super.hashCode()
//        result = 31 * result + value
//        result = 31 * result + cborSimpleValueType.hashCode()
//        hashCode = result
//        return result
//    }

    override fun toString(): String {
        return "SimpleValue(value=$value, simpleValueType=$cborSimpleValueType, tag=$tag)"
    }

    companion object {
        val FALSE by lazy { CborSimpleValue(CborSimpleValueType.FALSE) }
        val TRUE by lazy { CborSimpleValue(CborSimpleValueType.TRUE) }
        val NULL by lazy { CborSimpleValue(CborSimpleValueType.NULL) }
        val UNDEFINED by lazy { CborSimpleValue(CborSimpleValueType.UNDEFINED) }
        val RESERVED by lazy { CborSimpleValue(CborSimpleValueType.RESERVED) }
    }
}
