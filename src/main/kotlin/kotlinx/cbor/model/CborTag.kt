package kotlinx.cbor.model

import java.lang.foreign.MemorySegment

class CborTag(
    value: ULong? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborDiscreteNumber(value, CborMajorType.TAG, tag, cbor) {
    //    companion object {
//        fun fromByte(value: Byte): CborTag {
//            return CborTag(getLength(value).first)
//        }
//
//        val CBOR_DATA_ITEM by lazy { CborTag(24uL) }
//    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CborTag) return false
        if (!super.equals(other)) return false
        return true
    }

    override fun hashCode(): Int {
        return javaClass.hashCode()
    }

    override fun toString(): String {
        return "CborTag(value=$ulongValue, tag=$tag)"
    }
}
