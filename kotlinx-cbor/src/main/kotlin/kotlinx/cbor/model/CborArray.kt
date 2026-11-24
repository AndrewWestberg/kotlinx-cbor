package kotlinx.cbor.model

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment

/**
 * Mutable array with semantic equality. Parsed encodings remain snapshots: re-encoding
 * preserves the original bytes even if the exposed item list is subsequently changed.
 */
class CborArray
    private constructor(
        private val items: MutableList<CborDataItem>,
        tag: CborTag?,
        cbor: MemorySegment?,
        val chunked: Boolean,
        private val chunkWriterFlow: Flow<CborDataItem>,
        trustedSlice: Boolean,
    ) : CborDataItem(CborMajorType.ARRAY, tag, cbor), MutableList<CborDataItem> by items {
        @JvmOverloads
        constructor(
            items: MutableList<CborDataItem> = mutableListOf(),
            tag: CborTag? = null,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<CborDataItem> = emptyFlow(),
        ) : this(items, tag, null, chunked, chunkWriterFlow, trustedSlice = false)

        internal constructor(
            items: MutableList<CborDataItem> = mutableListOf(),
            tag: CborTag? = null,
            cbor: MemorySegment?,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<CborDataItem> = emptyFlow(),
        ) : this(items, tag, cbor, chunked, chunkWriterFlow, trustedSlice = false)

        internal constructor(
            trusted: TrustedSlice,
            items: MutableList<CborDataItem>,
            tag: CborTag?,
            cbor: MemorySegment,
            chunked: Boolean,
        ) : this(items, tag, cbor, chunked, emptyFlow(), trustedSlice = trusted === TrustedSlice)

        init {
            if (!trustedSlice && cbor != null) {
                validateContainerSlice(cbor, CborMajorType.ARRAY, chunked, "CborArray")
            }
        }

        override val additionalInfo: AdditionalInfo
            get() = if (chunked) AdditionalInfo.INDEFINITE else AdditionalInfo.ofLength(items.size.toULong())

        override fun encodedSize(): ULong =
            encodedItemSize {
                additionalInfo.headerSize(onIndefinite = { 2uL }) + items.sumOf { it.encodedSize() }
            }

        override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
            encodeItem(buffer, requirePreallocatedBuffer = chunked) { buf ->
                if (chunked) {
                    writeIndefinite(buf) {
                        val flow = if (items.isEmpty()) chunkWriterFlow else items.asFlow()
                        flow.collect { cborDataItem -> encodeChild(buf, cborDataItem) }
                    }
                } else {
                    writeDefiniteHeader(buf, items.size.toULong())
                    items.forEach { encodeChild(buf, it) }
                }
            }

        private var flowCollected = false

        @JvmSynthetic
        internal fun streamingFlowOrNull(): Flow<CborDataItem>? =
            if (chunked && cbor == null && items.isEmpty() && !flowCollected) chunkWriterFlow else null

        internal fun copyWithTag(newTag: CborTag?): CborArray =
            CborArray(
                items = items,
                tag = newTag,
                cbor = cbor,
                chunked = chunked,
                chunkWriterFlow = chunkWriterFlow,
                trustedSlice = cbor != null,
            ).also { it.flowCollected = flowCollected }

        internal fun semanticItems(): List<CborDataItem> {
            if (chunked && cbor == null && items.isEmpty() && !flowCollected) {
                runBlocking { chunkWriterFlow.collect { items.add(it) } }
                flowCollected = true
            }
            return items
        }

        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is CborArray && containerEquals(this, other))

        override fun hashCode(): Int = containerHashCode(this)
    }
