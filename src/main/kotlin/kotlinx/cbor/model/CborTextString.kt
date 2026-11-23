package kotlinx.cbor.model

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.ktx.readByte
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/** UTF-8 text; chunk boundaries and encoding widths do not participate in equality. */
class CborTextString(
    value: String? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
    val chunked: Boolean = false,
    private val chunkWriterFlow: Flow<CborTextString> = emptyFlow(),
    internal val chunks: MutableList<CborTextString> = mutableListOf(),
) : CborDataItem(CborMajorType.TEXT_STRING, tag, cbor) {
    private var cachedValue: String? = value
    private var cachedBuffer: LongByteBuffer? = null
    val longByteBuffer: LongByteBuffer
        get() =
            cachedBuffer ?: run {
                require(!chunked) { "Use chunks for an indefinite-length text string" }
                val buffer =
                    cachedValue?.let { LongByteBuffer.wrap(it.encodeToByteArray(throwOnInvalidSequence = true)) }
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
                cachedValue ?: longByteBuffer.contentSlice().toArray(ValueLayout.JAVA_BYTE)
                    .decodeToString(throwOnInvalidSequence = true).also { cachedValue = it }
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

    fun unchunked(): CborTextString {
        require(chunked) { "The text string is already definite-length" }
        return CborTextString(value, tag)
    }

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is CborTextString && super.equals(other) && value == other.value)

    override fun hashCode(): Int = 31 * super.hashCode() + value.hashCode()

    override fun toString(): String = "CborTextString(value=$value, tag=$tag, chunked=$chunked)"
}
