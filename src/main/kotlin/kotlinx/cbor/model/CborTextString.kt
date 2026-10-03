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
                                when (AdditionalInfo.ofByte(encoded.readByte(0))) {
                                    AdditionalInfo.DIRECT -> 1L
                                    AdditionalInfo.ONE_BYTE -> 2L
                                    AdditionalInfo.TWO_BYTES -> 3L
                                    AdditionalInfo.FOUR_BYTES -> 5L
                                    AdditionalInfo.EIGHT_BYTES -> 9L
                                    else -> throw CborException("Invalid text string header")
                                }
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
        get() =
            if (chunked) {
                AdditionalInfo.INDEFINITE
            } else {
                when (longByteBuffer.limit.toULong()) {
                    in 0uL..23uL -> AdditionalInfo.DIRECT
                    in 24uL..255uL -> AdditionalInfo.ONE_BYTE
                    in 256uL..65535uL -> AdditionalInfo.TWO_BYTES
                    in 65536uL..4294967295uL -> AdditionalInfo.FOUR_BYTES
                    else -> AdditionalInfo.EIGHT_BYTES
                }
            }

    override fun encodedSize(): ULong {
        val content =
            cbor?.byteSize()?.toULong() ?: if (chunked) {
                2uL + semanticChunks().sumOf { it.encodedSize() }
            } else {
                (
                    when (additionalInfo) {
                        AdditionalInfo.DIRECT -> 1uL
                        AdditionalInfo.ONE_BYTE -> 2uL
                        AdditionalInfo.TWO_BYTES -> 3uL
                        AdditionalInfo.FOUR_BYTES -> 5uL
                        else -> 9uL
                    } + longByteBuffer.limit.toULong()
                )
            }
        return (tag?.encodedSize() ?: 0uL) + content
    }

    override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer {
        val buf = buffer ?: LongByteBuffer.allocate(encodedSize().toLong())
        tag?.encodeCbor(buf)?.let {
            buf.position = buf.limit
            buf.limit = buf.capacity
        }
        if (cbor != null) {
            buf.put(cbor.asLongByteBuffer())
        } else if (chunked) {
            buf.put(0x7f)

            suspend fun writeChunk(chunk: CborTextString) {
                require(!chunk.chunked && chunk.tag == null) { "Text string chunks must be untagged and definite" }
                chunk.encodeCbor(buf)
                buf.position = buf.limit
                buf.limit = buf.capacity
            }
            if (chunks.isNotEmpty() || flowCollected || cbor != null) {
                for (chunk in chunks) writeChunk(chunk)
            } else {
                chunkWriterFlow.collect { writeChunk(it) }
            }
            buf.put(0xff.toByte())
        } else {
            val length = longByteBuffer.limit
            when (additionalInfo) {
                AdditionalInfo.DIRECT -> buf.put((0x60 or length.toInt()).toByte())
                AdditionalInfo.ONE_BYTE -> {
                    buf.put(0x78)
                    buf.put(length.toByte())
                }
                AdditionalInfo.TWO_BYTES -> {
                    buf.put(0x79)
                    buf.putShort(length.toShort())
                }
                AdditionalInfo.FOUR_BYTES -> {
                    buf.put(0x7a)
                    buf.putInt(length.toInt())
                }
                else -> {
                    buf.put(0x7b)
                    buf.putLong(length)
                }
            }
            buf.put(longByteBuffer.contentSlice().asLongByteBuffer())
        }
        return buf.flip()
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
