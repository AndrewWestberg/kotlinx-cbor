package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.ktx.readByte
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/** Byte strings compare by content, independently of chunk boundaries and buffer cursors. */
public class CborByteString
    private constructor(
        buffer: LongByteBuffer?,
        tag: CborTag?,
        rawSlice: Any?,
        public val chunked: Boolean,
        private val chunkWriterFlow: Flow<CborByteString>?,
        @get:JvmSynthetic
        internal val rawChunks: MutableList<CborByteString>?,
        trustedSlice: Boolean,
    ) : CborDataItem(CborMajorType.BYTE_STRING, tag, rawSlice) {
        @JvmOverloads
        public constructor(
            buffer: LongByteBuffer? = null,
            tag: CborTag? = null,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<CborByteString>? = null,
            chunks: MutableList<CborByteString>? = null,
        ) : this(buffer, tag, null, chunked, chunkWriterFlow, chunks, trustedSlice = false)

        @JvmOverloads
        public constructor(
            bytes: ByteArray,
            tag: CborTag? = null,
        ) : this(LongByteBuffer.wrap(bytes.copyOf()), tag, null, false, null, null, trustedSlice = false)

        private var cachedBuffer: LongByteBuffer? =
            buffer?.normalizedSliceOrSelf()

        @JvmSynthetic
        internal fun cachedBufferOrNull(): LongByteBuffer? = cachedBuffer

        @get:Throws(CborException::class)
        public val longByteBuffer: LongByteBuffer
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

        public val chunks: MutableList<CborByteString>? =
            rawChunks?.let { list ->
                InvalidatingMutableList(list) {
                    if (!chunked && cachedBuffer == null && hasRawWire) {
                        longByteBuffer
                    }
                }.also { it.owner = this }
            }

        init {
            if (!trustedSlice) {
                val initialSlice = cbor
                if (initialSlice != null) {
                    validateStringSlice(
                        cbor = initialSlice,
                        expectedMajorType = CborMajorType.BYTE_STRING,
                        chunked = chunked,
                        typeName = "CborByteString",
                        validateUtf8 = false,
                    )
                }
            }
            if (hasRawWire && rawChunks != null) {
                registerCachedSubtree()
            }
        }

        private var collectedChunks: MutableList<CborByteString>? = null

        @JvmSynthetic
        internal fun streamingFlowOrNull(): Flow<CborByteString>? =
            if (chunked && !hasRawWire && (rawChunks == null || rawChunks.isEmpty()) && collectedChunks == null) {
                chunkWriterFlow
            } else {
                null
            }

        private fun semanticChunks(): List<CborByteString> {
            if (rawChunks != null && (rawChunks.isNotEmpty() || collectedChunks != null || chunkWriterFlow == null)) {
                return rawChunks
            }
            return collectedChunks ?: mutableListOf<CborByteString>().also { result ->
                runBlocking { chunkWriterFlow?.collect { result.add(it) } }
                result.forEach { require(!it.chunked && it.tag == null) { "Byte string chunks must be untagged and definite" } }
                collectedChunks = result
                rawChunks?.addAll(result)
            }
        }

        @JvmSynthetic
        internal fun previewChunks(): List<CborByteString> = semanticChunks()

        @JvmSynthetic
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

        @JvmSynthetic
        override fun encodedSize(): ULong =
            encodedItemSize {
                if (chunked) {
                    2uL + semanticChunks().sumOf { it.encodedSize() }
                } else {
                    additionalInfo.headerSize() + longByteBuffer.limit.toULong()
                }
            }

        @Throws(CborException::class)
        override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
            encodeItem(buffer) { buf ->
                if (chunked) {
                    writeIndefinite(buf) {
                        suspend fun writeChunk(chunk: CborByteString) {
                            require(!chunk.chunked && chunk.tag == null) { "Byte string chunks must be untagged and definite" }
                            encodeChild(buf, chunk)
                        }
                        val knownChunks = rawChunks ?: collectedChunks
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

        /** Total byte length of this byte string across definite or chunked segments. */
        @get:Throws(CborException::class)
        public val byteLength: Long
            get() = if (chunked) segments().sumOf { it.byteSize() } else longByteBuffer.limit

        /**
         * Returns an unmodifiable snapshot of the definite-length chunks when [chunked] is `true`
         * (materializing any streaming `chunkWriterFlow` once), or an empty list when [chunked] is `false`.
         */
        @Throws(CborException::class)
        public fun chunkItems(): List<CborByteString> {
            if (!chunked) return emptyList()
            val list =
                try {
                    semanticChunks()
                } catch (e: CborException) {
                    throw e
                } catch (e: IllegalArgumentException) {
                    throw CborException(e.message ?: "Invalid chunked CborByteString", cause = e)
                }
            for (chunk in list) {
                if (chunk.chunked || chunk.tag != null) {
                    throw CborException("Byte string chunks must be untagged and definite")
                }
            }
            return java.util.Collections.unmodifiableList(list)
        }

        /**
         * Extracts the payload bytes of this byte string into a newly allocated [ByteArray],
         * concatenating chunks if [chunked] is `true` without mutating buffer cursors.
         */
        @Throws(CborException::class)
        public fun toByteArray(): ByteArray {
            val segs = segments()
            val totalLong = segs.sumOf { it.byteSize() }
            if (totalLong > Int.MAX_VALUE) {
                throw CborException("Byte string length $totalLong exceeds JVM array limit")
            }
            val result = ByteArray(totalLong.toInt())
            var offset = 0
            for (segment in segs) {
                val len = segment.byteSize().toInt()
                if (len > 0) {
                    MemorySegment.copy(segment, ValueLayout.JAVA_BYTE, 0L, result, offset, len)
                    offset += len
                }
            }
            return result
        }

        /**
         * Returns a fresh [LongByteBuffer] (`position = 0`, `limit = byteLength`) over the payload bytes
         * of this byte string, handling both definite-length and chunked encodings without failing.
         */
        @Throws(CborException::class)
        public fun toLongByteBuffer(): LongByteBuffer {
            if (!chunked) {
                return longByteBuffer.contentSlice().asLongByteBuffer()
            }
            val segs = segments()
            val totalLong = segs.sumOf { it.byteSize() }
            if (totalLong <= Int.MAX_VALUE) {
                return LongByteBuffer.wrap(toByteArray())
            }
            val combined = Arena.ofAuto().allocate(totalLong)
            var offset = 0L
            for (segment in segs) {
                val len = segment.byteSize()
                if (len > 0L) {
                    MemorySegment.copy(segment, 0L, combined, offset, len)
                    offset += len
                }
            }
            return combined.asLongByteBuffer()
        }

        @JvmSynthetic
        internal fun copyWithTag(newTag: CborTag?): CborByteString {
            val slice = rawWireOrNull()
            return CborByteString(
                buffer = cachedBuffer,
                tag = newTag,
                rawSlice = slice,
                chunked = chunked,
                chunkWriterFlow = chunkWriterFlow,
                rawChunks = rawChunks,
                trustedSlice = slice != null,
            ).also { copy ->
                copy.collectedChunks = collectedChunks
                if (rawChunks != null) {
                    registerSharedSlicePeer(copy)
                }
            }
        }

        @Throws(CborException::class)
        public fun unchunked(): CborByteString {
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

        internal companion object {
            @JvmSynthetic
            internal operator fun invoke(
                buffer: LongByteBuffer? = null,
                tag: CborTag? = null,
                cbor: MemorySegment?,
                chunked: Boolean = false,
                chunkWriterFlow: Flow<CborByteString>? = null,
                chunks: MutableList<CborByteString>? = null,
            ): CborByteString = CborByteString(buffer, tag, cbor, chunked, chunkWriterFlow, chunks, trustedSlice = false)

            @JvmSynthetic
            internal fun trusted(
                tag: CborTag?,
                cbor: Any,
                chunked: Boolean = false,
                chunks: MutableList<CborByteString>? = null,
            ): CborByteString = CborByteString(null, tag, cbor, chunked, null, chunks, trustedSlice = true)
        }
    }
