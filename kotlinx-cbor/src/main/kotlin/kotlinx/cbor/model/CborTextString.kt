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
class CborTextString
    private constructor(
        value: String?,
        tag: CborTag?,
        cbor: MemorySegment?,
        val chunked: Boolean,
        private val chunkWriterFlow: Flow<CborTextString>,
        internal val chunks: MutableList<CborTextString>,
        trustedSlice: Boolean,
    ) : CborDataItem(CborMajorType.TEXT_STRING, tag, cbor) {
        @JvmOverloads
        constructor(
            value: String? = null,
            tag: CborTag? = null,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<CborTextString> = emptyFlow(),
            chunks: MutableList<CborTextString> = mutableListOf(),
        ) : this(value, tag, null, chunked, chunkWriterFlow, chunks, trustedSlice = false)

        internal constructor(
            value: String? = null,
            tag: CborTag? = null,
            cbor: MemorySegment?,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<CborTextString> = emptyFlow(),
            chunks: MutableList<CborTextString> = mutableListOf(),
        ) : this(value, tag, cbor, chunked, chunkWriterFlow, chunks, trustedSlice = false)

        internal constructor(
            trusted: TrustedSlice,
            tag: CborTag?,
            cbor: MemorySegment,
            chunked: Boolean = false,
            chunks: MutableList<CborTextString> = mutableListOf(),
        ) : this(null, tag, cbor, chunked, emptyFlow(), chunks, trustedSlice = trusted === TrustedSlice)

        init {
            if (!trustedSlice && cbor != null) {
                validateStringSlice(
                    cbor = cbor,
                    expectedMajorType = CborMajorType.TEXT_STRING,
                    chunked = chunked,
                    typeName = "CborTextString",
                    validateUtf8 = true,
                )
            }
        }

        private var cachedValue: String? = value
        private var cachedBuffer: LongByteBuffer? = null

        internal fun cachedValueOrNull(): String? = cachedValue

        internal fun previewChunks(): List<CborTextString> = semanticChunks()

        val longByteBuffer: LongByteBuffer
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
            if (chunked && cbor == null && chunks.isEmpty() && !flowCollected) chunkWriterFlow else null

        private fun semanticChunks(): List<CborTextString> {
            if (chunks.isEmpty() && cbor == null && !flowCollected) {
                runBlocking { chunkWriterFlow.collect { chunks.add(it) } }
                flowCollected = true
            }
            chunks.forEach { require(!it.chunked && it.tag == null) { "Text string chunks must be untagged and definite" } }
            return chunks
        }

        val value: String
            get() =
                if (chunked) {
                    buildString { for (chunk in semanticChunks()) append(chunk.value) }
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

        internal fun copyWithTag(newTag: CborTag?): CborTextString =
            CborTextString(
                value = cachedValue,
                tag = newTag,
                cbor = cbor,
                chunked = chunked,
                chunkWriterFlow = chunkWriterFlow,
                chunks = chunks,
                trustedSlice = cbor != null,
            ).also { it.flowCollected = flowCollected }

        fun unchunked(): CborTextString {
            require(chunked) { "The text string is already definite-length" }
            return CborTextString(value, tag)
        }

        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is CborTextString && super.equals(other) && value == other.value)

        override fun hashCode(): Int = 31 * super.hashCode() + value.hashCode()
    }
