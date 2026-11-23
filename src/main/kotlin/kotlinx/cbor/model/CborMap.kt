package kotlinx.cbor.model

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment

/**
 * Mutable map with order-independent semantic equality. Parsed encodings remain
 * snapshots; mutations affect lookup/equality, not the retained encoded bytes.
 */
class CborMap(
    private val items: MutableMap<CborDataItem, CborDataItem> = mutableMapOf(),
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
    val chunked: Boolean = false,
    private val chunkWriterFlow: Flow<Pair<CborDataItem, CborDataItem>> = emptyFlow(),
) : CborDataItem(CborMajorType.MAP, tag, cbor), MutableMap<CborDataItem, CborDataItem> by items {
    override val additionalInfo: AdditionalInfo
        get() = if (chunked) AdditionalInfo.INDEFINITE else AdditionalInfo.ofLength(items.size.toULong())

    override fun encodedSize(): ULong =
        encodedItemSize {
            additionalInfo.headerSize(onIndefinite = { 2uL }) +
                items.entries.sumOf { (key, value) -> key.encodedSize() + value.encodedSize() }
        }

    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
        encodeItem(buffer, requirePreallocatedBuffer = chunked) { buf ->
            if (chunked) {
                writeIndefinite(buf) {
                    val flow =
                        if (items.isEmpty()) {
                            chunkWriterFlow
                        } else {
                            items.entries.map { it.key to it.value }.asFlow()
                        }
                    flow.collect { (cborDataItemKey, cborDataItemValue) ->
                        encodeChild(buf, cborDataItemKey)
                        encodeChild(buf, cborDataItemValue)
                    }
                }
            } else {
                writeDefiniteHeader(buf, items.size.toULong())
                items.forEach { (key, value) ->
                    encodeChild(buf, key)
                    encodeChild(buf, value)
                }
            }
        }

    private var flowCollected = false

    internal fun semanticItems(): Map<CborDataItem, CborDataItem> {
        if (chunked && cbor == null && items.isEmpty() && !flowCollected) {
            runBlocking { chunkWriterFlow.collect { (key, value) -> items[key] = value } }
            flowCollected = true
        }
        return items
    }

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is CborMap && containerEquals(this, other))

    override fun hashCode(): Int = containerHashCode(this)

    override fun toString(): String {
        return "CborMap(items=$items, tag=$tag, chunked=$chunked)"
    }
}
