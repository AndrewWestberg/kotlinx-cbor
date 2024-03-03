package kotlinx.cbor.model

import java.lang.foreign.MemorySegment

abstract class CborDataItem(
    val majorType: CborMajorType,
    var tag: CborTag? = null,
    var cbor: MemorySegment? = null,
) {
//    companion object {
//        @JvmStatic
//        fun getLength(
//            initialByte: Byte,
//            buffer: ByteBuffer? = null,
//        ): Pair<ULong, AdditionalInfo> {
//            return when (val additionalInfo = AdditionalInfo.ofByte(initialByte)) {
//                AdditionalInfo.DIRECT -> (initialByte.toULong() and 0x1fUL) to additionalInfo
//                AdditionalInfo.ONE_BYTE -> buffer!!.get().toULong() to additionalInfo
//                AdditionalInfo.TWO_BYTES -> buffer!!.getShort().toULong() to additionalInfo
//                AdditionalInfo.FOUR_BYTES -> buffer!!.getInt().toULong() to additionalInfo
//                AdditionalInfo.EIGHT_BYTES -> buffer!!.getLong().toULong() to additionalInfo
//                AdditionalInfo.INDEFINITE -> ULong.MAX_VALUE to additionalInfo
//                AdditionalInfo.RESERVED -> throw CborException("Reserved additional information")
//            }
//        }
//    }
}
