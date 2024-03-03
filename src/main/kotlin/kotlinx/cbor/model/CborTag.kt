package kotlinx.cbor.model

import java.lang.foreign.MemorySegment

class CborTag(
    value: ULong? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : DiscreteNumber(value, CborMajorType.TAG, tag, cbor) {
    //    companion object {
//        fun fromByte(value: Byte): CborTag {
//            return CborTag(getLength(value).first)
//        }
//
//        val CBOR_DATA_ITEM by lazy { CborTag(24uL) }
//    }
}
