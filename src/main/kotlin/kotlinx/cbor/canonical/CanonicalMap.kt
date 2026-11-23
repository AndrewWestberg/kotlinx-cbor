package kotlinx.cbor.canonical

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborDataItem
import kotlinx.coroutines.runBlocking
import java.util.SortedMap
import java.util.TreeMap

/**
 * Represents a MutableMap that is used to store canonical sorted CBOR data items.
 */
class CanonicalMap() : TreeMap<CborDataItem, CborDataItem>(CanonicalComparator) {
    constructor(m: MutableMap<out CborDataItem, out CborDataItem>) : this() {
        putAll(m)
    }

    constructor(m: SortedMap<CborDataItem, out CborDataItem>) : this() {
        putAll(m)
    }
}

fun canonicalMapOf(vararg pairs: Pair<CborDataItem, CborDataItem>): MutableMap<CborDataItem, CborDataItem> =
    CanonicalMap().apply { putAll(pairs) }

object CanonicalComparator : Comparator<CborDataItem> {
    private var buf1: LongByteBuffer? = null
    private var buf2: LongByteBuffer? = null

    override fun compare(
        o1: CborDataItem,
        o2: CborDataItem
    ): Int {
        val o1UnsignedSize = o1.encodedSize()
        val o2UnsignedSize = o2.encodedSize()
        val o1Size = o1UnsignedSize.toLong()
        val o2Size = o2UnsignedSize.toLong()
        require(o1Size >= 0 && o2Size >= 0) {
            val invalidSize = if (o1Size < 0) o1UnsignedSize else o2UnsignedSize
            "CanonicalComparator key encodedSize() ($invalidSize) must not exceed Long.MAX_VALUE (${Long.MAX_VALUE})"
        }
        if (o1Size < o2Size) {
            return -1
        }
        if (o1Size > o2Size) {
            return 1
        }
        // byte lengths match, compare byte values
        buf1 =
            if ((buf1?.rewind()?.remaining() ?: -1L) < o1Size) {
                LongByteBuffer.allocate(o1Size)
            } else {
                buf1
            }
        buf2 =
            if ((buf2?.rewind()?.remaining() ?: -1L) < o2Size) {
                LongByteBuffer.allocate(o2Size)
            } else {
                buf2
            }

        runBlocking {
            o1.encodeCbor(buf1)
            o2.encodeCbor(buf2)
        }

        while (buf1!!.hasRemaining()) {
            val b1 = buf1!!.get().toUByte()
            val b2 = buf2!!.get().toUByte()
            if (b1 < b2) {
                return -1
            }
            if (b1 > b2) {
                return 1
            }
        }

        return 0
    }
}
