package kotlinx.cbor.model

import java.lang.foreign.MemorySegment

class SimpleValue(
    val value: UByte,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : Other(
        if (value <= 23.toUByte()) {
            OtherType.SIMPLE_VALUE
        } else {
            OtherType.SIMPLE_VALUE_NEXT_BYTE
        },
        tag,
        cbor,
    ) {
    constructor(
        simpleValueType: SimpleValueType,
        tag: CborTag? = null,
        cbor: MemorySegment? = null
    ) : this(simpleValueType.value, tag, cbor)

    val simpleValueType: SimpleValueType by lazy {
        if (super.type == OtherType.SIMPLE_VALUE) {
            SimpleValueType.ofByte(value)
        } else {
            SimpleValueType.UNALLOCATED
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SimpleValue) return false
        if (!super.equals(other)) return false

        if (value != other.value) return false
        if (simpleValueType != other.simpleValueType) return false

        return true
    }

    override fun hashCode(): Int {
        var result = super.hashCode()
        result = 31 * result + value.toInt()
        result = 31 * result + simpleValueType.hashCode()
        return result
    }

    override fun toString(): String {
        return "SimpleValue(value=$value, simpleValueType=$simpleValueType, tag=$tag)"
    }

    companion object {
        val FALSE by lazy { SimpleValue(SimpleValueType.FALSE) }
        val TRUE by lazy { SimpleValue(SimpleValueType.TRUE) }
        val NULL by lazy { SimpleValue(SimpleValueType.NULL) }
        val UNDEFINED by lazy { SimpleValue(SimpleValueType.UNDEFINED) }
        val RESERVED by lazy { SimpleValue(SimpleValueType.RESERVED) }
    }
}
