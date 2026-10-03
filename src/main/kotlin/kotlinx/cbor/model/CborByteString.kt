package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.ktx.readByte
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment

/** Byte strings compare by content, independently of chunk boundaries and buffer cursors. */
class CborByteString(
    buffer: LongByteBuffer? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
    val chunked: Boolean = false,
    private val chunkWriterFlow: Flow<CborByteString>? = null,
    val chunks: MutableList<CborByteString>? = null,
) : CborDataItem(CborMajorType.BYTE_STRING, tag, cbor) {
    private var cachedBuffer: LongByteBuffer? = buffer
    val longByteBuffer: LongByteBuffer
        get() =
            cachedBuffer ?: run {
                require(!chunked) { "Use chunks for an indefinite-length byte string" }
                val encoded = requireNotNull(cbor) { "buffer or cbor must be non-null" }
                val offset =
                    when (AdditionalInfo.ofByte(encoded.readByte(0))) {
                        AdditionalInfo.DIRECT -> 1L
                        AdditionalInfo.ONE_BYTE -> 2L
                        AdditionalInfo.TWO_BYTES -> 3L
                        AdditionalInfo.FOUR_BYTES -> 5L
                        AdditionalInfo.EIGHT_BYTES -> 9L
                        else -> throw CborException("Invalid byte string header")
                    }
                encoded.asSlice(offset).asLongByteBuffer().also { cachedBuffer = it }
            }

    private var collectedChunks: MutableList<CborByteString>? = null

    private fun semanticChunks(): List<CborByteString> {
        if (chunks != null && (chunks.isNotEmpty() || chunkWriterFlow == null)) return chunks
        return collectedChunks ?: mutableListOf<CborByteString>().also { result ->
            runBlocking { chunkWriterFlow?.collect { result.add(it) } }
            result.forEach { require(!it.chunked && it.tag == null) { "Byte string chunks must be untagged and definite" } }
            collectedChunks = result
            chunks?.addAll(result)
        }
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
            buf.put(0x5f)

            suspend fun writeChunk(chunk: CborByteString) {
                require(!chunk.chunked && chunk.tag == null) { "Byte string chunks must be untagged and definite" }
                chunk.encodeCbor(buf)
                buf.position = buf.limit
                buf.limit = buf.capacity
            }
            val knownChunks = chunks ?: collectedChunks
            if (knownChunks != null && (knownChunks.isNotEmpty() || collectedChunks != null || chunkWriterFlow == null)) {
                for (chunk in knownChunks) writeChunk(chunk)
            } else {
                chunkWriterFlow?.collect { writeChunk(it) }
            }
            buf.put(0xff.toByte())
        } else {
            val length = longByteBuffer.limit
            when (additionalInfo) {
                AdditionalInfo.DIRECT -> buf.put((0x40 or length.toInt()).toByte())
                AdditionalInfo.ONE_BYTE -> {
                    buf.put(0x58)
                    buf.put(length.toByte())
                }
                AdditionalInfo.TWO_BYTES -> {
                    buf.put(0x59)
                    buf.putShort(length.toShort())
                }
                AdditionalInfo.FOUR_BYTES -> {
                    buf.put(0x5a)
                    buf.putInt(length.toInt())
                }
                else -> {
                    buf.put(0x5b)
                    buf.putLong(length)
                }
            }
            buf.put(longByteBuffer.contentSlice().asLongByteBuffer())
        }
        return buf.flip()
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

    override fun toString(): String = "CborByteString(byteBuffer=${if (chunked) chunks else longByteBuffer}, tag=$tag, chunked=$chunked)"
}
