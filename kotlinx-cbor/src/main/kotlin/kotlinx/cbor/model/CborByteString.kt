package kotlinx.cbor.model

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.ktx.readByte
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment

/** Byte strings compare by content, independently of chunk boundaries and buffer cursors. */
class CborByteString
    private constructor(
        buffer: LongByteBuffer?,
        tag: CborTag?,
        cbor: MemorySegment?,
        val chunked: Boolean,
        private val chunkWriterFlow: Flow<CborByteString>?,
        val chunks: MutableList<CborByteString>?,
        trustedSlice: Boolean,
    ) : CborDataItem(CborMajorType.BYTE_STRING, tag, cbor) {
        @JvmOverloads
        constructor(
            buffer: LongByteBuffer? = null,
            tag: CborTag? = null,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<CborByteString>? = null,
            chunks: MutableList<CborByteString>? = null,
        ) : this(buffer, tag, null, chunked, chunkWriterFlow, chunks, trustedSlice = false)

        internal constructor(
            buffer: LongByteBuffer? = null,
            tag: CborTag? = null,
            cbor: MemorySegment?,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<CborByteString>? = null,
            chunks: MutableList<CborByteString>? = null,
        ) : this(buffer, tag, cbor, chunked, chunkWriterFlow, chunks, trustedSlice = false)

        internal constructor(
            trusted: TrustedSlice,
            tag: CborTag?,
            cbor: MemorySegment,
            chunked: Boolean = false,
            chunks: MutableList<CborByteString>? = null,
        ) : this(null, tag, cbor, chunked, null, chunks, trustedSlice = trusted === TrustedSlice)

        init {
            if (!trustedSlice && cbor != null) {
                validateStringSlice(
                    cbor = cbor,
                    expectedMajorType = CborMajorType.BYTE_STRING,
                    chunked = chunked,
                    typeName = "CborByteString",
                    validateUtf8 = false,
                )
            }
        }

        private var cachedBuffer: LongByteBuffer? = buffer
        val longByteBuffer: LongByteBuffer
            get() =
                cachedBuffer ?: run {
                    require(!chunked) { "Use chunks for an indefinite-length byte string" }
                    val encoded = requireNotNull(cbor) { "buffer or cbor must be non-null" }
                    val offset =
                        AdditionalInfo.ofByte(encoded.readByte(0))
                            .definiteHeaderSize("Invalid byte string header")
                            .toLong()
                    encoded.asSlice(offset).asLongByteBuffer().also { cachedBuffer = it }
                }

        private var collectedChunks: MutableList<CborByteString>? = null

        @JvmSynthetic
        internal fun streamingFlowOrNull(): Flow<CborByteString>? =
            if (chunked && cbor == null && (chunks == null || chunks.isEmpty()) && collectedChunks == null) {
                chunkWriterFlow
            } else {
                null
            }

        private fun semanticChunks(): List<CborByteString> {
            if (chunks != null && (chunks.isNotEmpty() || chunkWriterFlow == null)) return chunks
            return collectedChunks ?: mutableListOf<CborByteString>().also { result ->
                runBlocking { chunkWriterFlow?.collect { result.add(it) } }
                result.forEach { require(!it.chunked && it.tag == null) { "Byte string chunks must be untagged and definite" } }
                collectedChunks = result
                chunks?.addAll(result)
            }
        }

        internal fun previewSegments(): Sequence<MemorySegment> =
            if (chunked) {
                semanticChunks().asSequence().map { it.longByteBuffer.contentSlice() }
            } else {
                sequenceOf(longByteBuffer.contentSlice())
            }

        private fun segments(): List<MemorySegment> =
            if (chunked) {
                semanticChunks().map {
                    require(!it.chunked && it.tag == null) { "Byte string chunks must be untagged and definite" }
                    it.longByteBuffer.contentSlice()
                }
            } else {
                listOf(longByteBuffer.contentSlice())
            }

        override val additionalInfo: AdditionalInfo
            get() = if (chunked) AdditionalInfo.INDEFINITE else AdditionalInfo.ofLength(longByteBuffer.limit.toULong())

        override fun encodedSize(): ULong =
            encodedItemSize {
                if (chunked) {
                    2uL + semanticChunks().sumOf { it.encodedSize() }
                } else {
                    additionalInfo.headerSize() + longByteBuffer.limit.toULong()
                }
            }

        override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
            encodeItem(buffer) { buf ->
                if (chunked) {
                    writeIndefinite(buf) {
                        suspend fun writeChunk(chunk: CborByteString) {
                            require(!chunk.chunked && chunk.tag == null) { "Byte string chunks must be untagged and definite" }
                            encodeChild(buf, chunk)
                        }
                        val knownChunks = chunks ?: collectedChunks
                        if (knownChunks != null && (knownChunks.isNotEmpty() || collectedChunks != null || chunkWriterFlow == null)) {
                            for (chunk in knownChunks) writeChunk(chunk)
                        } else {
                            chunkWriterFlow?.collect { writeChunk(it) }
                        }
                    }
                } else {
                    writeDefiniteBytes(buf, longByteBuffer)
                }
            }

        fun unchunked(): CborByteString {
            require(chunked) { "The byte string is already definite-length" }
            val segments = segments()
            val buffer = LongByteBuffer.allocate(segments.sumOf { it.byteSize() })
            for (segment in segments) buffer.put(segment.asLongByteBuffer())
            return CborByteString(buffer.flip(), tag)
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CborByteString || !super.equals(other)) return false
            if (!chunked && !other.chunked) return longByteBuffer.contentEquals(other.longByteBuffer)
            val left = segments()
            val right = other.segments()
            if (left.sumOf { it.byteSize() } != right.sumOf { it.byteSize() }) return false
            var li = 0
            var ri = 0
            var lp = 0L
            var rp = 0L
            while (li < left.size && ri < right.size) {
                val a = left[li]
                val b = right[ri]
                val count = minOf(a.byteSize() - lp, b.byteSize() - rp)
                if (MemorySegment.mismatch(a, lp, lp + count, b, rp, rp + count) >= 0) return false
                lp += count
                rp += count
                if (lp == a.byteSize()) {
                    li++
                    lp = 0
                }
                if (rp == b.byteSize()) {
                    ri++
                    rp = 0
                }
            }
            return true
        }

        override fun hashCode(): Int {
            if (!chunked) return longByteBuffer.contentHashCode(super.hashCode())
            var result = super.hashCode()
            for (chunk in semanticChunks()) {
                require(!chunk.chunked && chunk.tag == null) { "Byte string chunks must be untagged and definite" }
                result = chunk.longByteBuffer.contentHashCode(result)
            }
            return result
        }

        override fun toString(): String =
            "CborByteString(byteBuffer=${if (chunked) chunks else longByteBuffer}, tag=$tag, chunked=$chunked)"
    }
