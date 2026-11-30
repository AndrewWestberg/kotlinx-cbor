package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.ktx.readByte
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.charset.CharacterCodingException

/** UTF-8 text; chunk boundaries and encoding widths do not participate in equality. */
public class CborTextString
    private constructor(
        value: String?,
        tag: CborTag?,
        rawSlice: Any?,
        public val chunked: Boolean,
        private val chunkWriterFlow: Flow<CborTextString>,
        @get:JvmSynthetic
        internal val chunks: MutableList<CborTextString>,
        private val trustedSlice: Boolean,
    ) : CborDataItem(CborMajorType.TEXT_STRING, tag, rawSlice) {
        @JvmOverloads
        public constructor(
            value: String? = null,
            tag: CborTag? = null,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<CborTextString> = emptyFlow(),
            chunks: MutableList<CborTextString> = mutableListOf(),
        ) : this(value, tag, null, chunked, chunkWriterFlow, chunks, trustedSlice = false)

        init {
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

        private var cachedValue: String? = value
        private var cachedBuffer: LongByteBuffer? = null

        @JvmSynthetic
        internal fun cachedValueOrNull(): String? = cachedValue

        @JvmSynthetic
        internal fun cachedBufferOrNull(): LongByteBuffer? = cachedBuffer

        @JvmSynthetic
        internal fun previewChunks(): List<CborTextString> = semanticChunks()

        @get:Throws(CborException::class)
        public val longByteBuffer: LongByteBuffer
            get() =
                cachedBuffer ?: run {
                    require(!chunked) { "Use chunks for an indefinite-length text string" }
                    val buffer =
                        cachedValue?.let { text ->
                            val utf8 =
                                try {
                                    text.encodeToByteArray(throwOnInvalidSequence = true)
                                } catch (e: CharacterCodingException) {
                                    throw CborException("Invalid UTF-8 string in CborTextString", e)
                                }
                            LongByteBuffer.wrap(utf8)
                        }
                            ?: run {
                                val encoded = requireNotNull(cbor) { "value or cbor must be non-null" }
                                val offset =
                                    AdditionalInfo.ofByte(encoded.readByte(0))
                                        .definiteHeaderSize("Invalid text string header")
                                        .toLong()
                                encoded.asSlice(offset).asLongByteBuffer()
                            }
                    buffer.also { cachedBuffer = it }
                }

        private var flowCollected = false

        @JvmSynthetic
        internal fun streamingFlowOrNull(): Flow<CborTextString>? =
            if (chunked && !hasRawWire && chunks.isEmpty() && !flowCollected && chunkWriterFlow !== emptyFlow<CborTextString>()) {
                chunkWriterFlow
            } else {
                null
            }

        private fun semanticChunks(): List<CborTextString> {
            if (chunks.isEmpty() && !hasRawWire && !flowCollected) {
                runBlocking { chunkWriterFlow.collect { chunks.add(it) } }
                flowCollected = true
            }
            chunks.forEach { require(!it.chunked && it.tag == null) { "Text string chunks must be untagged and definite" } }
            return chunks
        }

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
                        longByteBuffer.contentSlice().toArray(ValueLayout.JAVA_BYTE)
                            .decodeToString(throwOnInvalidSequence = true)
                            .also { cachedValue = it }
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
                        if (chunks.isNotEmpty() || flowCollected) {
                            for (chunk in chunks) writeChunk(chunk)
                        } else {
                            chunkWriterFlow.collect { writeChunk(it) }
                        }
                    }
                } else {
                    writeDefiniteBytes(buf, longByteBuffer)
                }
            }

        @JvmSynthetic
        internal fun copyWithTag(newTag: CborTag?): CborTextString {
            val slice = rawWireOrNull()
            return CborTextString(
                value = cachedValue,
                tag = newTag,
                rawSlice = slice,
                chunked = chunked,
                chunkWriterFlow = chunkWriterFlow,
                chunks = chunks,
                trustedSlice = slice != null,
            ).also {
                it.cachedBuffer = cachedBuffer
                it.flowCollected = flowCollected
            }
        }

        @Throws(CborException::class)
        public fun unchunked(): CborTextString {
            require(chunked) { "The text string is already definite-length" }
            return CborTextString(value, tag)
        }

        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is CborTextString && super.equals(other) && value == other.value)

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
            ): CborTextString = CborTextString(value, tag, cbor, chunked, chunkWriterFlow, chunks, trustedSlice = false)

            @JvmSynthetic
            internal fun trusted(
                tag: CborTag?,
                cbor: Any,
                chunked: Boolean = false,
                chunks: MutableList<CborTextString> = mutableListOf(),
                value: String? = null,
            ): CborTextString = CborTextString(value, tag, cbor, chunked, emptyFlow(), chunks, trustedSlice = true)
        }
    }
