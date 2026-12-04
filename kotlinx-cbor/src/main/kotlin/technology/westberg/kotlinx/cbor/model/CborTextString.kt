package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import technology.westberg.kotlinx.cbor.ktx.readByte
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.charset.CharacterCodingException

private class TextStringChunkState(
    var cachedBuffer: LongByteBuffer?,
    val chunkWriterFlow: Flow<CborTextString>,
    val chunks: MutableList<CborTextString>,
)

/**
 * Represents a CBOR UTF-8 text string data item (major type 3), supporting definite-length and chunked indefinite-length encodings.
 *
 * Equality compares decoded UTF-8 string contents independently of chunk boundaries and header encoding widths.
 */
public class CborTextString
    private constructor(
        value: String?,
        tag: CborTag?,
        rawSlice: Any?,
        rawWireOffset: Int,
        rawWireLength: Int,
        chunked: Boolean,
        chunkWriterFlow: Flow<CborTextString>?,
        chunks: MutableList<CborTextString>?,
        trustedSlice: Boolean,
    ) : CborDataItem(CborMajorType.TEXT_STRING, tag, rawSlice) {
        /**
         * Creates a definite-length or chunked indefinite-length [CborTextString].
         *
         * @param value Optional UTF-8 string content for definite-length text strings.
         * @param tag Optional innermost semantic [CborTag] enclosing this text string.
         * @param chunked Whether to encode this text string using CBOR indefinite-length chunked framing.
         * @param chunkWriterFlow Optional streaming [Flow] of definite-length untagged [CborTextString] chunks.
         * @param chunks Optional mutable list of definite-length untagged [CborTextString] chunks.
         */
        @JvmOverloads
        public constructor(
            value: String? = null,
            tag: CborTag? = null,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<CborTextString> = emptyFlow(),
            chunks: MutableList<CborTextString> = mutableListOf(),
        ) : this(
            value,
            tag,
            null,
            0,
            -1,
            chunked,
            if (chunkWriterFlow === emptyFlow<CborTextString>()) null else chunkWriterFlow,
            if (!chunked && chunks.isEmpty()) null else chunks,
            trustedSlice = false,
        )

        private var rawWire: Any? = sanitizeRawWire(rawSlice)
        private var wireOffset: Int = rawWireOffset
        private var wireLength: Int = rawWireLength

        @get:JvmSynthetic
        override val hasRawWire: Boolean
            get() = rawWire != null

        @JvmSynthetic
        override fun isMultiSlabRawWire(): Boolean = rawWire is MultiSlabSlice

        @JvmSynthetic
        override fun rawWireOrNull(): Any? = rawWire

        @JvmSynthetic
        override fun rawWireOffset(): Int = wireOffset

        @JvmSynthetic
        override fun rawWireLength(): Int = wireLength

        @JvmSynthetic
        override fun rawByteSizeOrNull(): Long? = compactWireByteSizeOrNull(rawWire, wireLength)

        @JvmSynthetic
        override fun rawFirstByteOrNull(): Byte? = compactWireFirstByteOrNull(rawWire, wireOffset, wireLength)

        @get:JvmSynthetic
        override val cbor: MemorySegment?
            get() =
                when (val w = rawWire) {
                    is MultiSlabSlice ->
                        w.coalesce().also { coalesced ->
                            if (rawWire === w) {
                                rawWire = coalesced
                                wireOffset = 0
                                wireLength = -1
                            }
                        }
                    else -> compactWireToSegment(w, wireOffset, wireLength)
                }

        @JvmSynthetic
        override fun clearRawWire() {
            rawWire = null
            wireOffset = 0
            wireLength = -1
        }

        @JvmSynthetic
        override fun rebaseRawWire(
            wire: Any?,
            offset: Int,
            length: Int,
        ) {
            val sanitized = sanitizeRawWire(wire)
            rawWire = sanitized
            wireOffset = offset
            wireLength = length
            when (val s = payloadState) {
                is LongByteBuffer -> payloadState = null
                is TextStringChunkState -> {
                    s.cachedBuffer = null
                    val lazy = s.chunks as? LazySliceTextChunkList
                    if (lazy != null && !lazy.isMaterialized && sanitized != null) {
                        lazy.rebaseRawWire(sanitized, offset, length)
                    }
                }
            }
        }

        @JvmSynthetic
        internal fun rebaseHeapSlice(
            wire: ByteArray,
            offsetDelta: Int,
        ): Boolean {
            if (rawWire === wire || rawWire == null) return false
            rawWire = wire
            wireOffset += offsetDelta
            when (val s = payloadState) {
                is LongByteBuffer -> payloadState = null
                is TextStringChunkState -> {
                    s.cachedBuffer = null
                    val lazy = s.chunks as? LazySliceTextChunkList
                    if (lazy != null && !lazy.isMaterialized) {
                        lazy.rebaseHeapSlice(wire, offsetDelta)
                        return false
                    }
                }
            }
            return true
        }

        @JvmSynthetic
        override fun writeRawWireToByteArray(
            dst: ByteArray,
            startPos: Int,
        ): Int = writeCompactWireToByteArray(rawWire, wireOffset, wireLength, dst, startPos)

        @JvmSynthetic
        override fun writeRawWireToSegment(
            dst: MemorySegment,
            startPos: Long,
        ): Long = writeCompactWireToSegment(rawWire, wireOffset, wireLength, dst, startPos)

        @JvmSynthetic
        internal fun rawPayloadByteArrayOrNull(): ByteArray? =
            if (!chunked) rawWire as? ByteArray else null

        @JvmSynthetic
        internal fun rawPayloadByteArrayOffset(): Int {
            val arr = rawWire as ByteArray
            val hdr = definiteHeaderLengthFromFirstByte(arr[wireOffset], "Invalid text string header").toInt()
            return wireOffset + hdr
        }

        @JvmSynthetic
        internal fun rawPayloadByteArrayLength(): Int {
            val arr = rawWire as ByteArray
            val hdr = definiteHeaderLengthFromFirstByte(arr[wireOffset], "Invalid text string header").toInt()
            return wireLength - hdr
        }

        /** Whether this text string uses CBOR indefinite-length chunked encoding. */
        public val chunked: Boolean
            get() = (flags and FLAG_CHUNKED) != 0

        private var flowCollected: Boolean
            get() = (flags and FLAG_FLOW_COLLECTED) != 0
            set(value) {
                flags = if (value) flags or FLAG_FLOW_COLLECTED else flags and FLAG_FLOW_COLLECTED.inv()
            }

        private val trustedSlice: Boolean
            get() = (flags and FLAG_SUBCLASS_EXTRA) != 0

        private var cachedValue: String? = value

        @Volatile
        private var cachedUtf8Length: Long = -1L

        // Either null, LongByteBuffer (definite cached buffer), or TextStringChunkState (chunked/flow/chunks).
        private var payloadState: Any? = null

        @get:JvmSynthetic
        internal val rawChunksOrNull: MutableList<CborTextString>?
            get() = (payloadState as? TextStringChunkState)?.chunks

        @get:JvmSynthetic
        internal val chunks: MutableList<CborTextString>
            get() {
                val s = payloadState as? TextStringChunkState
                if (s != null) return s.chunks
                val created = TextStringChunkState(payloadState as? LongByteBuffer, emptyFlow(), mutableListOf())
                payloadState = created
                return created.chunks
            }

        init {
            if (chunked) flags = flags or FLAG_CHUNKED
            if (trustedSlice) flags = flags or FLAG_SUBCLASS_EXTRA
            if (chunked || chunkWriterFlow != null || chunks != null) {
                payloadState =
                    TextStringChunkState(
                        cachedBuffer = null,
                        chunkWriterFlow = chunkWriterFlow ?: emptyFlow(),
                        chunks = chunks ?: mutableListOf(),
                    )
            }
            if (!trustedSlice) {
                val slice = cbor
                if (slice != null) {
                    validateStringSlice(
                        cbor = slice,
                        expectedMajorType = CborMajorType.TEXT_STRING,
                        chunked = chunked,
                        typeName = "CborTextString",
                        validateUtf8 = true,
                    )
                }
            }
        }

        @JvmSynthetic
        internal fun cachedValueOrNull(): String? = cachedValue

        @JvmSynthetic
        internal fun cachedUtf8LengthOrNegative(): Long = cachedUtf8Length

        @JvmSynthetic
        internal fun cacheUtf8Length(length: Long) {
            cachedUtf8Length = length
        }

        @JvmSynthetic
        internal fun cachedBufferOrNull(): LongByteBuffer? =
            when (val s = payloadState) {
                is LongByteBuffer -> s
                is TextStringChunkState -> s.cachedBuffer
                else -> null
            }

        private fun setCachedBuffer(buf: LongByteBuffer) {
            val s = payloadState
            if (s is TextStringChunkState) {
                s.cachedBuffer = buf
            } else {
                payloadState = buf
            }
        }

        @JvmSynthetic
        internal fun previewChunks(): List<CborTextString> = semanticChunks()

        /**
         * Lazily materialized [LongByteBuffer] containing the raw UTF-8 payload bytes of a definite-length text string.
         *
         * @throws IllegalArgumentException If [chunked] is `true` or neither a string value nor a raw wire slice is present.
         * @throws CborException If UTF-8 encoding fails on invalid surrogate sequences or if a retained header is malformed.
         */
        @get:Throws(CborException::class)
        public val longByteBuffer: LongByteBuffer
            get() =
                cachedBufferOrNull() ?: run {
                    require(!chunked) { "Use chunks for an indefinite-length text string" }
                    val buffer =
                        cachedValue?.let { text ->
                            val utf8 =
                                try {
                                    text.encodeToByteArray(throwOnInvalidSequence = true)
                                } catch (e: CharacterCodingException) {
                                    throw CborException("Invalid UTF-8 string in CborTextString", e)
                                }
                            cachedUtf8Length = utf8.size.toLong()
                            LongByteBuffer.wrap(utf8)
                        }
                            ?: run {
                                val wire = rawWire
                                if (wire is ByteArray) {
                                    val hdr = definiteHeaderLengthFromFirstByte(wire[wireOffset], "Invalid text string header").toInt()
                                    MemorySegment.ofArray(wire)
                                        .asSlice((wireOffset + hdr).toLong(), (wireLength - hdr).toLong())
                                        .asLongByteBuffer()
                                } else {
                                    val encoded = requireNotNull(cbor) { "value or cbor must be non-null" }
                                    val offset =
                                        AdditionalInfo.ofByte(encoded.readByte(0))
                                            .definiteHeaderSize("Invalid text string header")
                                            .toLong()
                                    encoded.asSlice(offset).asLongByteBuffer()
                                }
                            }
                    buffer.also { setCachedBuffer(it) }
                }

        @JvmSynthetic
        internal fun streamingFlowOrNull(): Flow<CborTextString>? {
            val s = payloadState as? TextStringChunkState ?: return null
            return if (chunked && !hasRawWire && s.chunks.isEmpty() && !flowCollected && s.chunkWriterFlow !== emptyFlow<CborTextString>()) {
                s.chunkWriterFlow
            } else {
                null
            }
        }

        private fun semanticChunks(): List<CborTextString> {
            val s = payloadState as? TextStringChunkState ?: return emptyList()
            if (s.chunks.isEmpty() && !hasRawWire && !flowCollected) {
                runBlocking { s.chunkWriterFlow.collect { s.chunks.add(it) } }
                flowCollected = true
            }
            s.chunks.forEach { require(!it.chunked && it.tag == null) { "Text string chunks must be untagged and definite" } }
            return s.chunks
        }

        /**
         * Decoded UTF-8 [String] content of this text string, concatenating chunks when [chunked] is `true`.
         *
         * For definite-length items and parsed chunked items, the decoded string is cached after first access.
         *
         * @throws CborException If UTF-8 decoding fails, a header is malformed, or the payload exceeds [Int.MAX_VALUE] bytes.
         * @throws IllegalArgumentException If [chunked] is `true` and a chunk is tagged or chunked, or if a definite-length item lacks content.
         */
        @get:Throws(CborException::class)
        public val value: String
            get() =
                if (chunked) {
                    if (trustedSlice) {
                        cachedValue ?: buildString { for (chunk in semanticChunks()) append(chunk.value) }.also { cachedValue = it }
                    } else {
                        buildString { for (chunk in semanticChunks()) append(chunk.value) }
                    }
                } else {
                    cachedValue ?: try {
                        val decoded: String =
                            cachedBufferOrNull()?.let {
                                it.contentSlice().toArray(ValueLayout.JAVA_BYTE).decodeToString(throwOnInvalidSequence = true)
                            }
                                ?: when (val wire = rawWire) {
                                    is ByteArray -> {
                                        val hdr = definiteHeaderLengthFromFirstByte(wire[wireOffset], "Invalid text string header").toInt()
                                        wire.decodeToString(
                                            startIndex = wireOffset + hdr,
                                            endIndex = wireOffset + wireLength,
                                            throwOnInvalidSequence = true,
                                        )
                                    }
                                    is MemorySegment -> {
                                        val baseOff = wireOffset.toLong()
                                        val totalLen = if (wireLength >= 0) wireLength.toLong() else wire.byteSize()
                                        val hdr = definiteHeaderLengthFromFirstByte(wire.readByte(baseOff), "Invalid text string header")
                                        val lenLong = totalLen - hdr
                                        if (lenLong > Int.MAX_VALUE) {
                                            throw CborException("Text string length $lenLong exceeds JVM array limit")
                                        }
                                        val len = lenLong.toInt()
                                        ByteArray(len).also { out ->
                                            if (len > 0) {
                                                MemorySegment.copy(wire, ValueLayout.JAVA_BYTE, baseOff + hdr, out, 0, len)
                                            }
                                        }.decodeToString(throwOnInvalidSequence = true)
                                    }
                                    else ->
                                        longByteBuffer.contentSlice().toArray(ValueLayout.JAVA_BYTE)
                                            .decodeToString(throwOnInvalidSequence = true)
                                }
                        decoded.also { cachedValue = it }
                    } catch (e: CharacterCodingException) {
                        throw CborException("Invalid UTF-8 in CborTextString", e)
                    }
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
                        suspend fun writeChunk(chunk: CborTextString) {
                            require(!chunk.chunked && chunk.tag == null) { "Text string chunks must be untagged and definite" }
                            encodeChild(buf, chunk)
                        }
                        val s = payloadState as? TextStringChunkState
                        if (s != null) {
                            if (s.chunks.isNotEmpty() || flowCollected) {
                                for (chunk in s.chunks) writeChunk(chunk)
                            } else {
                                s.chunkWriterFlow.collect { writeChunk(it) }
                            }
                        }
                    }
                } else {
                    writeDefiniteBytes(buf, longByteBuffer)
                }
            }

        @JvmSynthetic
        internal fun copyWithTag(newTag: CborTag?): CborTextString {
            val slice = rawWire
            val s = payloadState as? TextStringChunkState
            return CborTextString(
                value = cachedValue,
                tag = newTag,
                rawSlice = slice,
                rawWireOffset = wireOffset,
                rawWireLength = wireLength,
                chunked = chunked,
                chunkWriterFlow = s?.chunkWriterFlow,
                chunks = s?.chunks,
                trustedSlice = slice != null,
            ).also { copy ->
                cachedBufferOrNull()?.let { copy.setCachedBuffer(it) }
                copy.cachedUtf8Length = cachedUtf8Length
                copy.flowCollected = flowCollected
            }
        }

        /**
         * Materializes a chunked indefinite-length text string into a single definite-length [CborTextString] preserving [tag].
         *
         * @return A definite-length [CborTextString] containing the concatenated UTF-8 text and the same [tag].
         * @throws IllegalArgumentException If [chunked] is `false`, or if any chunk is tagged or chunked.
         * @throws CborException If UTF-8 decoding of any chunk fails.
         */
        @Throws(CborException::class)
        public fun unchunked(): CborTextString {
            require(chunked) { "The text string is already definite-length" }
            return CborTextString(value, tag)
        }

        /**
         * Compares this text string with [other] by [tag] chain and decoded UTF-8 [value] independently of chunking and header widths.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [CborTextString] with an equal [tag] chain and identical UTF-8 text.
         */
        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is CborTextString && super.equals(other) && value == other.value)

        /**
         * Computes a hash code from this text string's [tag] chain and decoded UTF-8 [value].
         *
         * @return Hash code consistent with [equals].
         */
        override fun hashCode(): Int = 31 * super.hashCode() + value.hashCode()

        internal companion object {
            @JvmSynthetic
            internal operator fun invoke(
                value: String? = null,
                tag: CborTag? = null,
                cbor: MemorySegment?,
                chunked: Boolean = false,
                chunkWriterFlow: Flow<CborTextString> = emptyFlow(),
                chunks: MutableList<CborTextString> = mutableListOf(),
            ): CborTextString =
                CborTextString(
                    value,
                    tag,
                    cbor,
                    0,
                    -1,
                    chunked,
                    if (chunkWriterFlow === emptyFlow<CborTextString>()) null else chunkWriterFlow,
                    if (!chunked && chunks.isEmpty()) null else chunks,
                    trustedSlice = false,
                )

            @JvmSynthetic
            internal fun trusted(
                tag: CborTag?,
                cbor: Any,
                chunked: Boolean = false,
                chunks: MutableList<CborTextString>? = null,
                value: String? = null,
            ): CborTextString = CborTextString(value, tag, cbor, 0, -1, chunked, null, chunks, trustedSlice = true)

            @JvmSynthetic
            internal fun trustedSlice(
                tag: CborTag?,
                wire: Any,
                offset: Int,
                length: Int,
                chunked: Boolean = false,
                chunks: MutableList<CborTextString>? = null,
                value: String? = null,
            ): CborTextString = CborTextString(value, tag, wire, offset, length, chunked, null, chunks, trustedSlice = true)
        }
    }
