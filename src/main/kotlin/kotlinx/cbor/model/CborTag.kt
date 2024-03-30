package kotlinx.cbor.model

import java.lang.foreign.MemorySegment

/**
 * Represents a CBOR tag. It can be applied to any other data item to provide additional information about the data item.
 */
class CborTag(
    value: ULong? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : CborDiscreteNumber(value, CborMajorType.TAG, tag, cbor) {
    override fun toString(): String {
        return "CborTag(value=$ulongValue, tag=$tag)"
    }
}
