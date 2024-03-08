package kotlinx.cbor.model

import java.lang.foreign.MemorySegment

abstract class CborDataItem(
    val majorType: CborMajorType,
    var tag: CborTag? = null,
    protected var _cbor: MemorySegment? = null,
) {
    val cbor: MemorySegment by lazy { _cbor ?: encodeCbor() }

    abstract fun encodeCbor(): MemorySegment

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CborDataItem) return false

        if (majorType != other.majorType) return false
        if (tag != other.tag) return false

        return true
    }

    override fun hashCode(): Int {
        var result = majorType.hashCode()
        result = 31 * result + (tag?.hashCode() ?: 0)
        return result
    }
}
