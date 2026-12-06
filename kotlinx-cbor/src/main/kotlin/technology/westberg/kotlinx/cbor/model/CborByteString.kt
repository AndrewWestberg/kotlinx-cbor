package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import technology.westberg.kotlinx.cbor.ktx.readByte
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.nio.ByteOrder
import java.util.Arrays

private const val BYTE_STRING_DEPTH_SHIFT: Int = 8
private const val BYTE_STRING_LOW_FLAGS_MASK: Int = (1 shl BYTE_STRING_DEPTH_SHIFT) - 1
private const val BYTE_STRING_DEPTH_MAX_INLINE: Int = 0xFF_FFFF

private class ByteStringChunkState(
    var cachedBuffer: LongByteBuffer?,
    val chunkWriterFlow: Flow<CborByteString>?,
    val rawChunks: MutableList<CborByteString>?,
    var collectedChunks: MutableList<CborByteString>? = null,
    var overflowParsedDepth: Int = 0,
) : ContainerAux()

/**
 * Represents a CBOR byte string data item (major type 2), supporting definite-length and chunked indefinite-length encodings.
 *
 * Equality compares payload bytes independently of chunk boundaries, header encoding widths, and
 * [LongByteBuffer] cursor positions.
 */
public class CborByteString
    private constructor(
        buffer: LongByteBuffer?,
        tag: CborTag?,
        rawSlice: Any?,
        rawWireOffset: Int,
        rawWireLength: Int,
        chunked: Boolean,
        chunkWriterFlow: Flow<CborByteString>?,
        rawChunks: MutableList<CborByteString>?,
        trustedSlice: Boolean,
        bufferEscaped: Boolean = false,
        skipRegisterCachedSubtree: Boolean = false,
        preserveChunkedFraming: Boolean = false,
        normalizeBuffer: Boolean = true,
    ) : CborDataItem(CborMajorType.BYTE_STRING, tag, rawSlice) {
        /**
         * Creates a definite-length or chunked indefinite-length [CborByteString].
         *
         * Passing `preserveChunkedFraming = true` when `buffer` is `null` enables `chunked` framing and prevents
         * deterministic encoders from unchunking this byte string or collapsing a chunked bignum.
         *
         * @param buffer Optional payload [LongByteBuffer] for definite-length byte strings.
         * @param tag Optional innermost semantic [CborTag] enclosing this byte string.
         * @param chunked Whether to encode this byte string using CBOR indefinite-length chunked framing.
         * @param chunkWriterFlow Optional streaming [Flow] of definite-length untagged [CborByteString] chunks.
         * @param chunks Optional mutable list of definite-length untagged [CborByteString] chunks.
         * @param preserveChunkedFraming Whether deterministic encoders should keep chunked framing and bypass bignum collapse.
         */
        @JvmOverloads
        public constructor(
            buffer: LongByteBuffer? = null,
            tag: CborTag? = null,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<CborByteString>? = null,
            chunks: MutableList<CborByteString>? = null,
            preserveChunkedFraming: Boolean = false,
        ) : this(
            buffer = buffer,
            tag = tag,
            rawSlice = null,
            rawWireOffset = 0,
            rawWireLength = -1,
            chunked = chunked || (preserveChunkedFraming && buffer == null),
            chunkWriterFlow = chunkWriterFlow,
            rawChunks = chunks,
            trustedSlice = false,
            bufferEscaped = buffer != null || chunked || preserveChunkedFraming || chunkWriterFlow != null || chunks != null,
            preserveChunkedFraming = preserveChunkedFraming,
        )

        /**
         * Creates a definite-length [CborByteString] wrapping a defensive copy of `bytes`.
         *
         * @param bytes Payload bytes to copy.
         * @param tag Optional innermost semantic [CborTag] enclosing this byte string.
         */
        @JvmOverloads
        public constructor(
            bytes: ByteArray,
            tag: CborTag? = null,
        ) : this(
            buffer = LongByteBuffer.wrap(bytes.copyOf()),
            tag = tag,
            rawSlice = null,
            rawWireOffset = 0,
            rawWireLength = -1,
            chunked = false,
            chunkWriterFlow = null,
            rawChunks = null,
            trustedSlice = false,
            bufferEscaped = false,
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
                is ByteStringChunkState -> {
                    s.cachedBuffer = null
                    val lazy = s.rawChunks as? LazySliceByteChunkList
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
                is ByteStringChunkState -> {
                    s.cachedBuffer = null
                    val lazy = s.rawChunks as? LazySliceByteChunkList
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
            val hdr = definiteHeaderLengthFromFirstByte(arr[wireOffset], "Invalid byte string header").toInt()
            return wireOffset + hdr
        }

        @JvmSynthetic
        internal fun rawPayloadByteArrayLength(): Int {
            val arr = rawWire as ByteArray
            val hdr = definiteHeaderLengthFromFirstByte(arr[wireOffset], "Invalid byte string header").toInt()
            return wireLength - hdr
        }

        /** Whether this byte string uses CBOR indefinite-length chunked encoding. */
        public val chunked: Boolean
            get() = (flags and FLAG_CHUNKED) != 0

        /**
         * Whether deterministic encoders should preserve this byte string's chunked indefinite-length framing
         * instead of unchunking it or collapsing an enclosing `Tag 2`/`Tag 3` bignum.
         */
        public val preserveChunkedFraming: Boolean
            get() = (flags and FLAG_SUBCLASS_EXTRA) != 0

        @get:JvmSynthetic
        @set:JvmSynthetic
        internal var parsedDepth: Int
            get() {
                val inlineDepth = flags ushr BYTE_STRING_DEPTH_SHIFT
                return if (inlineDepth == BYTE_STRING_DEPTH_MAX_INLINE) {
                    (payloadState as? ByteStringChunkState)?.overflowParsedDepth ?: BYTE_STRING_DEPTH_MAX_INLINE
                } else {
                    inlineDepth
                }
            }
            set(value) {
                val nonNeg = if (value < 0) 0 else value
                if (nonNeg < BYTE_STRING_DEPTH_MAX_INLINE) {
                    flags = (flags and BYTE_STRING_LOW_FLAGS_MASK) or (nonNeg shl BYTE_STRING_DEPTH_SHIFT)
                } else {
                    flags = (flags and BYTE_STRING_LOW_FLAGS_MASK) or (BYTE_STRING_DEPTH_MAX_INLINE shl BYTE_STRING_DEPTH_SHIFT)
                    (ensureContainerAux() as ByteStringChunkState).overflowParsedDepth = nonNeg
                }
            }

        // Either null, LongByteBuffer (definite cached buffer), CborDataItem/CanonicalMap (single parent when cachedBuffer == null),
        // or ByteStringChunkState (chunked/flow/chunks/peers/multiple parents/buffer+parent).
        private var payloadState: Any? = null
        private var cachedHashCode: Int = 0

        @Volatile
        private var bufferEscaped: Boolean = bufferEscaped

        @get:JvmSynthetic
        internal val hasUnescapedBuffer: Boolean
            get() = !bufferEscaped

        private fun chunksHaveUnescapedBuffers(): Boolean {
            val list = rawChunks ?: return false
            if (list is LazySliceByteChunkList && !list.isMaterialized) {
                return true
            }
            for (i in 0 until list.size) {
                val c = list[i]
                if (c.bufferEscaped && c.cachedBufferOrNull()?.isReadOnly != true) {
                    clearCachedHash()
                    return false
                }
            }
            return true
        }

        @get:JvmSynthetic
        internal val hasCachedHash: Boolean
            get() = (flags and FLAG_HAS_CACHED_HASH) != 0 && (!chunked || chunksHaveUnescapedBuffers())

        @get:JvmSynthetic
        @set:JvmSynthetic
        internal var cachedHash: Int
            get() = cachedHashCode
            set(value) {
                cachedHashCode = value
                flags = flags or FLAG_HAS_CACHED_HASH
            }

        @JvmSynthetic
        internal fun clearCachedHash() {
            cachedHashCode = 0
            flags = flags and FLAG_HAS_CACHED_HASH.inv()
        }

        @get:JvmSynthetic
        internal val rawChunks: MutableList<CborByteString>?
            get() = (payloadState as? ByteStringChunkState)?.rawChunks

        @JvmSynthetic
        internal fun cachedBufferOrNull(): LongByteBuffer? =
            when (val s = payloadState) {
                is LongByteBuffer -> s
                is ByteStringChunkState -> s.cachedBuffer
                else -> null
            }

        private fun setCachedBuffer(buf: LongByteBuffer) {
            when (val s = payloadState) {
                is ByteStringChunkState -> s.cachedBuffer = buf
                is CborDataItem, is CanonicalMap -> {
                    payloadState = ByteStringChunkState(buf, null, null).also { it.cachedParents = s }
                }
                else -> payloadState = buf
            }
        }

        @JvmSynthetic
        override fun parentStateOrNull(): Any? =
            when (val s = payloadState) {
                is ContainerAux, is CborDataItem, is CanonicalMap -> s
                else -> null
            }

        @JvmSynthetic
        override fun setParentState(state: Any?) {
            when (val s = payloadState) {
                is ByteStringChunkState -> s.cachedParents = state
                is LongByteBuffer -> {
                    if (state != null) {
                        payloadState = ByteStringChunkState(s, null, null).also { it.cachedParents = state }
                    }
                }
                else -> payloadState = state
            }
        }

        @JvmSynthetic
        override fun ensureContainerAux(): ContainerAux =
            when (val s = payloadState) {
                is ByteStringChunkState -> s
                is LongByteBuffer -> ByteStringChunkState(s, null, null).also { payloadState = it }
                is CborDataItem, is CanonicalMap ->
                    ByteStringChunkState(null, null, null).also {
                        it.cachedParents = s
                        payloadState = it
                    }
                else -> ByteStringChunkState(null, null, null).also { payloadState = it }
            }

        @JvmSynthetic
        internal fun markBufferEscapedFromPeer() {
            bufferEscaped = true
            clearCachedHash()
        }

        @Throws(CborException::class)
        private fun internalLongByteBuffer(): LongByteBuffer =
            cachedBufferOrNull() ?: run {
                require(!chunked) { "Use chunks for an indefinite-length byte string" }
                val wire = rawWire
                val buf =
                    if (wire is ByteArray) {
                        val hdr = definiteHeaderLengthFromFirstByte(wire[wireOffset], "Invalid byte string header").toInt()
                        MemorySegment.ofArray(wire)
                            .asSlice((wireOffset + hdr).toLong(), (wireLength - hdr).toLong())
                            .asLongByteBuffer()
                    } else {
                        val encoded = requireNotNull(cbor) { "buffer or cbor must be non-null" }
                        val offset =
                            AdditionalInfo.ofByte(encoded.readByte(0))
                                .definiteHeaderSize("Invalid byte string header")
                                .toLong()
                        encoded.asSlice(offset).asLongByteBuffer()
                    }
                buf.also { setCachedBuffer(it) }
            }

        /**
         * Lazily materialized [LongByteBuffer] backed by the payload bytes of a definite-length byte string.
         *
         * For chunked byte strings, use [chunks], [chunkItems], [toByteArray], or [toLongByteBuffer] instead.
         *
         * @throws IllegalArgumentException If [chunked] is `true` or neither a buffer nor a raw wire slice is present.
         * @throws CborException If a retained wire header is malformed.
         */
        @get:Throws(CborException::class)
        public val longByteBuffer: LongByteBuffer
            get() {
                val buf = internalLongByteBuffer()
                bufferEscaped = true
                if (!buf.isReadOnly) {
                    clearCachedHash()
                    invalidateCachedHashesAndCanonicalKeys()
                }
                return buf
            }

        /**
         * Mutable list of definite-length chunks when this byte string was constructed or parsed with chunk storage, or `null` otherwise.
         *
         * Mutating this list invalidates any retained parsed wire slices on this byte string and its
         * enclosing ancestors.
         */
        public val chunks: MutableList<CborByteString>? =
            rawChunks?.let { list ->
                InvalidatingMutableList(
                    list,
                    if (!chunked) {
                        {
                            if (!this.chunked && cachedBufferOrNull() == null && hasRawWire) {
                                internalLongByteBuffer()
                            }
                        }
                    } else {
                        null
                    },
                ).also { it.owner = this }
            }

        init {
            var f = flags
            if (chunked) f = f or FLAG_CHUNKED
            if (preserveChunkedFraming) f = f or FLAG_SUBCLASS_EXTRA
            flags = f
            val normalizedBuf = if (normalizeBuffer) buffer?.normalizedSliceOrSelf() else buffer
            if (chunked || chunkWriterFlow != null || rawChunks != null) {
                payloadState = ByteStringChunkState(normalizedBuf, chunkWriterFlow, rawChunks)
            } else {
                payloadState = normalizedBuf
            }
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
            if (hasRawWire && rawChunks != null && !skipRegisterCachedSubtree && rawChunks !is LazySliceByteChunkList) {
                registerCachedSubtree()
            }
        }

        @JvmSynthetic
        internal fun streamingFlowOrNull(): Flow<CborByteString>? {
            val s = payloadState as? ByteStringChunkState ?: return null
            return if (chunked && !hasRawWire && (s.rawChunks == null || s.rawChunks.isEmpty()) && s.collectedChunks == null) {
                s.chunkWriterFlow
            } else {
                null
            }
        }

        private fun semanticChunks(): List<CborByteString> {
            val s = payloadState as? ByteStringChunkState ?: return emptyList()
            val rc = s.rawChunks
            if (rc != null && (rc.isNotEmpty() || s.collectedChunks != null || s.chunkWriterFlow == null)) {
                for (i in 0 until rc.size) {
                    val chunk = rc[i]
                    if (chunk.chunked || chunk.tag != null) {
                        throw CborException("Byte string chunks must be untagged and definite")
                    }
                }
                return rc
            }
            return s.collectedChunks ?: mutableListOf<CborByteString>().also { result ->
                runBlocking { s.chunkWriterFlow?.collect { result.add(it) } }
                for (i in 0 until result.size) {
                    val chunk = result[i]
                    if (chunk.chunked || chunk.tag != null) {
                        throw CborException("Byte string chunks must be untagged and definite")
                    }
                }
                s.collectedChunks = result
                rc?.addAll(result)
            }
        }

        @JvmSynthetic
        internal fun previewChunks(): List<CborByteString> = semanticChunks()

        @JvmSynthetic
        internal fun previewSegments(): Sequence<MemorySegment> =
            if (chunked) {
                semanticChunks().asSequence().map { it.internalLongByteBuffer().contentSlice() }
            } else {
                sequenceOf(internalLongByteBuffer().contentSlice())
            }

        private fun segments(): List<MemorySegment> =
            if (chunked) {
                semanticChunks().map {
                    if (it.chunked || it.tag != null) {
                        throw CborException("Byte string chunks must be untagged and definite")
                    }
                    it.internalLongByteBuffer().contentSlice()
                }
            } else {
                listOf(internalLongByteBuffer().contentSlice())
            }

        override val additionalInfo: AdditionalInfo
            get() = if (chunked) AdditionalInfo.INDEFINITE else AdditionalInfo.ofLength(internalLongByteBuffer().limit.toULong())

        @JvmSynthetic
        override fun encodedSize(): ULong =
            encodedItemSize {
                if (chunked) {
                    2uL + semanticChunks().sumOf { it.encodedSize() }
                } else {
                    additionalInfo.headerSize() + internalLongByteBuffer().limit.toULong()
                }
            }

        @JvmSynthetic
        internal fun nonStreamingChunksOrNull(): List<CborByteString>? {
            val s = payloadState as? ByteStringChunkState ?: return null
            val rc = s.rawChunks
            if (rc != null && rc.isNotEmpty()) return rc
            return s.collectedChunks ?: rc
        }

        @Throws(CborException::class)
        override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
            CborModelBufferEncoder.encodeDataItem(this, buffer)

        /**
         * Total byte length of this byte string across definite or chunked segments.
         *
         * @throws CborException If a retained wire header is malformed, or if a chunk is tagged or chunked.
         * @throws IllegalArgumentException If a definite-length item lacks payload data.
         */
        @get:Throws(CborException::class)
        public val byteLength: Long
            get() =
                if (chunked) {
                    segments().sumOf { it.byteSize() }
                } else {
                    cachedBufferOrNull()?.limit ?: rawPayloadLengthOrNull() ?: internalLongByteBuffer().limit
                }

        @JvmSynthetic
        internal fun rawPayloadLengthOrNull(): Long? {
            if (chunked) return null
            val wire = rawWire ?: return null
            return when (wire) {
                is ByteArray -> {
                    val hdr = definiteHeaderLengthFromFirstByte(wire[wireOffset], "Invalid byte string header").toInt()
                    (wireLength - hdr).toLong()
                }
                is MemorySegment -> {
                    val baseOff = wireOffset.toLong()
                    val totalLen = if (wireLength >= 0) wireLength.toLong() else wire.byteSize()
                    val hdr = definiteHeaderLengthFromFirstByte(wire.readByte(baseOff), "Invalid byte string header")
                    totalLen - hdr
                }
                is MultiSlabSlice -> {
                    val hdr = definiteHeaderLengthFromFirstByte(wire.firstByte, "Invalid byte string header")
                    wire.byteLength - hdr
                }
                else -> null
            }
        }

        private fun hashDefinitePayload(seed: Int): Int {
            val cached = cachedBufferOrNull()
            if (cached != null) return cached.contentHashCode(seed)
            return when (val wire = rawWire) {
                is ByteArray -> {
                    val hdr = definiteHeaderLengthFromFirstByte(wire[wireOffset], "Invalid byte string header").toInt()
                    hashByteArrayPolynomial(wire, wireOffset + hdr, wireOffset + wireLength, seed)
                }
                is MemorySegment -> {
                    val baseOff = wireOffset.toLong()
                    val totalLen = if (wireLength >= 0) wireLength.toLong() else wire.byteSize()
                    val hdr = definiteHeaderLengthFromFirstByte(wire.readByte(baseOff), "Invalid byte string header")
                    hashMemorySegmentRange(wire, baseOff + hdr, baseOff + totalLen, seed)
                }
                is MultiSlabSlice -> {
                    var skip = definiteHeaderLengthFromFirstByte(wire.firstByte, "Invalid byte string header")
                    var result = seed
                    for (seg in wire.segments) {
                        val size = seg.byteSize()
                        if (skip >= size) {
                            skip -= size
                            continue
                        }
                        result = hashMemorySegmentRange(seg, skip, size, result)
                        skip = 0L
                    }
                    result
                }
                else -> internalLongByteBuffer().contentHashCode(seed)
            }
        }

        private fun equalsDefinitePayload(other: CborByteString): Boolean {
            val cachedA = cachedBufferOrNull()
            val cachedB = other.cachedBufferOrNull()
            if (cachedA != null && cachedB != null) {
                return cachedA.contentEquals(cachedB)
            }
            val rawA = if (cachedA == null) rawWire else null
            val rawB = if (cachedB == null) other.rawWire else null
            if (rawA is ByteArray && rawB is ByteArray) {
                val offA = wireOffset
                val hdrA = definiteHeaderLengthFromFirstByte(rawA[offA], "Invalid byte string header").toInt()
                val payStartA = offA + hdrA
                val payEndA = offA + wireLength
                val offB = other.wireOffset
                val hdrB = definiteHeaderLengthFromFirstByte(rawB[offB], "Invalid byte string header").toInt()
                val payStartB = offB + hdrB
                val payEndB = offB + other.wireLength
                return (payEndA - payStartA) == (payEndB - payStartB) &&
                    Arrays.equals(rawA, payStartA, payEndA, rawB, payStartB, payEndB)
            }
            if (rawA is MultiSlabSlice || rawB is MultiSlabSlice) {
                return equalsMultiSlabDefinitePayload(other, cachedA, rawA, cachedB, rawB)
            }
            if (rawA is ByteArray) {
                val hdrA = definiteHeaderLengthFromFirstByte(rawA[wireOffset], "Invalid byte string header").toInt()
                val payOffA = wireOffset + hdrA
                val lenA = wireLength - hdrA
                val segB: MemorySegment
                val offB: Long
                val lenB: Long
                if (cachedB != null) {
                    segB = cachedB.internalSegment()
                    offB = 0L
                    lenB = cachedB.limit
                } else if (rawB is MemorySegment) {
                    val baseOff = other.wireOffset.toLong()
                    val totalLen = if (other.wireLength >= 0) other.wireLength.toLong() else rawB.byteSize()
                    val hdr = definiteHeaderLengthFromFirstByte(rawB.readByte(baseOff), "Invalid byte string header")
                    segB = rawB
                    offB = baseOff + hdr
                    lenB = totalLen - hdr
                } else {
                    val bufB = other.internalLongByteBuffer()
                    segB = bufB.internalSegment()
                    offB = 0L
                    lenB = bufB.limit
                }
                return lenA.toLong() == lenB && equalsByteArrayAndSegment(rawA, payOffA, segB, offB, lenA)
            }
            if (rawB is ByteArray) {
                val hdrB = definiteHeaderLengthFromFirstByte(rawB[other.wireOffset], "Invalid byte string header").toInt()
                val payOffB = other.wireOffset + hdrB
                val lenB = other.wireLength - hdrB
                val segA: MemorySegment
                val offA: Long
                val lenA: Long
                if (cachedA != null) {
                    segA = cachedA.internalSegment()
                    offA = 0L
                    lenA = cachedA.limit
                } else if (rawA is MemorySegment) {
                    val baseOff = wireOffset.toLong()
                    val totalLen = if (wireLength >= 0) wireLength.toLong() else rawA.byteSize()
                    val hdr = definiteHeaderLengthFromFirstByte(rawA.readByte(baseOff), "Invalid byte string header")
                    segA = rawA
                    offA = baseOff + hdr
                    lenA = totalLen - hdr
                } else {
                    val bufA = internalLongByteBuffer()
                    segA = bufA.internalSegment()
                    offA = 0L
                    lenA = bufA.limit
                }
                return lenA == lenB.toLong() && equalsByteArrayAndSegment(rawB, payOffB, segA, offA, lenB)
            }
            val segA: MemorySegment
            val offA: Long
            val lenA: Long
            if (cachedA != null) {
                segA = cachedA.internalSegment()
                offA = 0L
                lenA = cachedA.limit
            } else if (rawA is MemorySegment) {
                val baseOff = wireOffset.toLong()
                val totalLen = if (wireLength >= 0) wireLength.toLong() else rawA.byteSize()
                val hdr = definiteHeaderLengthFromFirstByte(rawA.readByte(baseOff), "Invalid byte string header")
                segA = rawA
                offA = baseOff + hdr
                lenA = totalLen - hdr
            } else {
                val bufA = internalLongByteBuffer()
                segA = bufA.internalSegment()
                offA = 0L
                lenA = bufA.limit
            }
            val segB: MemorySegment
            val offB: Long
            val lenB: Long
            if (cachedB != null) {
                segB = cachedB.internalSegment()
                offB = 0L
                lenB = cachedB.limit
            } else if (rawB is MemorySegment) {
                val baseOff = other.wireOffset.toLong()
                val totalLen = if (other.wireLength >= 0) other.wireLength.toLong() else rawB.byteSize()
                val hdr = definiteHeaderLengthFromFirstByte(rawB.readByte(baseOff), "Invalid byte string header")
                segB = rawB
                offB = baseOff + hdr
                lenB = totalLen - hdr
            } else {
                val bufB = other.internalLongByteBuffer()
                segB = bufB.internalSegment()
                offB = 0L
                lenB = bufB.limit
            }
            return lenA == lenB && MemorySegment.mismatch(segA, offA, offA + lenA, segB, offB, offB + lenB) < 0L
        }

        private fun equalsMultiSlabDefinitePayload(
            other: CborByteString,
            cachedA: LongByteBuffer?,
            rawA: Any?,
            cachedB: LongByteBuffer?,
            rawB: Any?,
        ): Boolean {
            if (rawA is MultiSlabSlice && rawB is MultiSlabSlice) {
                val hdrA = definiteHeaderLengthFromFirstByte(rawA.firstByte, "Invalid byte string header")
                val hdrB = definiteHeaderLengthFromFirstByte(rawB.firstByte, "Invalid byte string header")
                val lenA = rawA.byteLength - hdrA
                val lenB = rawB.byteLength - hdrB
                if (lenA != lenB) return false
                val segsA = rawA.segments
                val segsB = rawB.segments
                var skipA = hdrA
                var skipB = hdrB
                var ia = 0
                var ib = 0
                while (ia < segsA.size && skipA >= segsA[ia].byteSize()) {
                    skipA -= segsA[ia].byteSize()
                    ia++
                }
                while (ib < segsB.size && skipB >= segsB[ib].byteSize()) {
                    skipB -= segsB[ib].byteSize()
                    ib++
                }
                var pa = skipA
                var pb = skipB
                var rem = lenA
                while (rem > 0L) {
                    val sa = segsA[ia]
                    val sb = segsB[ib]
                    val step = minOf(rem, minOf(sa.byteSize() - pa, sb.byteSize() - pb))
                    if (MemorySegment.mismatch(sa, pa, pa + step, sb, pb, pb + step) >= 0L) return false
                    pa += step
                    pb += step
                    rem -= step
                    if (pa == sa.byteSize()) {
                        ia++
                        pa = 0L
                    }
                    if (pb == sb.byteSize()) {
                        ib++
                        pb = 0L
                    }
                }
                return true
            }
            if (rawA is MultiSlabSlice) {
                return equalsMultiSlabAgainstSingle(rawA, other, cachedB, rawB)
            }
            return equalsMultiSlabAgainstSingle(rawB as MultiSlabSlice, this, cachedA, rawA)
        }

        private fun equalsMultiSlabAgainstSingle(
            multi: MultiSlabSlice,
            singleOwner: CborByteString,
            singleCached: LongByteBuffer?,
            singleRaw: Any?,
        ): Boolean {
            val hdrM = definiteHeaderLengthFromFirstByte(multi.firstByte, "Invalid byte string header")
            val lenM = multi.byteLength - hdrM
            val segs = multi.segments
            var skipM = hdrM
            var im = 0
            while (im < segs.size && skipM >= segs[im].byteSize()) {
                skipM -= segs[im].byteSize()
                im++
            }
            if (singleCached == null && singleRaw is ByteArray) {
                val hdrS = definiteHeaderLengthFromFirstByte(singleRaw[singleOwner.wireOffset], "Invalid byte string header").toInt()
                val lenS = singleOwner.wireLength - hdrS
                if (lenM != lenS.toLong()) return false
                var arrOff = singleOwner.wireOffset + hdrS
                var pm = skipM
                var rem = lenS
                while (rem > 0) {
                    val sm = segs[im]
                    val step = minOf(rem.toLong(), sm.byteSize() - pm).toInt()
                    if (!equalsByteArrayAndSegment(singleRaw, arrOff, sm, pm, step)) return false
                    pm += step.toLong()
                    arrOff += step
                    rem -= step
                    if (pm == sm.byteSize()) {
                        im++
                        pm = 0L
                    }
                }
                return true
            }
            val segS: MemorySegment
            var offS: Long
            val lenS: Long
            if (singleCached != null) {
                segS = singleCached.internalSegment()
                offS = 0L
                lenS = singleCached.limit
            } else if (singleRaw is MemorySegment) {
                val baseOff = singleOwner.wireOffset.toLong()
                val totalLen = if (singleOwner.wireLength >= 0) singleOwner.wireLength.toLong() else singleRaw.byteSize()
                val hdr = definiteHeaderLengthFromFirstByte(singleRaw.readByte(baseOff), "Invalid byte string header")
                segS = singleRaw
                offS = baseOff + hdr
                lenS = totalLen - hdr
            } else {
                val buf = singleOwner.internalLongByteBuffer()
                segS = buf.internalSegment()
                offS = 0L
                lenS = buf.limit
            }
            if (lenM != lenS) return false
            var pm = skipM
            var rem = lenM
            while (rem > 0L) {
                val sm = segs[im]
                val step = minOf(rem, sm.byteSize() - pm)
                if (MemorySegment.mismatch(sm, pm, pm + step, segS, offS, offS + step) >= 0L) return false
                pm += step
                offS += step
                rem -= step
                if (pm == sm.byteSize()) {
                    im++
                    pm = 0L
                }
            }
            return true
        }

        /**
         * Returns a live unmodifiable view of the definite-length chunks when [chunked] is `true`, or an empty list when [chunked] is `false`.
         *
         * Materializes any streaming `chunkWriterFlow` once into the backing chunk list. Because the
         * returned list is a live unmodifiable view rather than a detached snapshot, subsequent
         * mutations through [chunks] are reflected in it.
         *
         * @return Live unmodifiable [List] of definite-length untagged [CborByteString] chunks, or an empty list if definite-length.
         * @throws CborException If any chunk is itself chunked or tagged, or if chunk validation fails.
         */
        @Throws(CborException::class)
        public fun chunkItems(): List<CborByteString> {
            if (!chunked) return emptyList()
            val list = semanticChunks()
            for (chunk in list) {
                if (chunk.chunked || chunk.tag != null) {
                    throw CborException("Byte string chunks must be untagged and definite")
                }
            }
            return java.util.Collections.unmodifiableList(list)
        }

        /**
         * Extracts the payload bytes of this byte string into a newly allocated [ByteArray].
         *
         * Concatenates chunks when [chunked] is `true` without mutating any [LongByteBuffer] cursors.
         *
         * @return Newly allocated [ByteArray] containing the payload bytes.
         * @throws CborException If the byte string exceeds [Int.MAX_VALUE] bytes, has a malformed header, or contains a tagged or chunked chunk.
         * @throws IllegalArgumentException If a definite-length item lacks payload data.
         */
        @Throws(CborException::class)
        public fun toByteArray(): ByteArray {
            if (!chunked) {
                val cached = cachedBufferOrNull()
                if (cached != null) {
                    val lenLong = cached.limit
                    if (lenLong > Int.MAX_VALUE) {
                        throw CborException("Byte string length $lenLong exceeds JVM array limit")
                    }
                    val len = lenLong.toInt()
                    val result = ByteArray(len)
                    if (len > 0) {
                        MemorySegment.copy(cached.internalSegment(), ValueLayout.JAVA_BYTE, 0L, result, 0, len)
                    }
                    return result
                }
                val wire = rawWire
                if (wire is ByteArray) {
                    val hdr = definiteHeaderLengthFromFirstByte(wire[wireOffset], "Invalid byte string header").toInt()
                    return wire.copyOfRange(wireOffset + hdr, wireOffset + wireLength)
                }
                if (wire is MemorySegment) {
                    val baseOff = wireOffset.toLong()
                    val totalLen = if (wireLength >= 0) wireLength.toLong() else wire.byteSize()
                    val hdr = definiteHeaderLengthFromFirstByte(wire.readByte(baseOff), "Invalid byte string header")
                    val lenLong = totalLen - hdr
                    if (lenLong > Int.MAX_VALUE) {
                        throw CborException("Byte string length $lenLong exceeds JVM array limit")
                    }
                    val len = lenLong.toInt()
                    val result = ByteArray(len)
                    if (len > 0) {
                        MemorySegment.copy(wire, ValueLayout.JAVA_BYTE, baseOff + hdr, result, 0, len)
                    }
                    return result
                }
            }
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
         * Returns a [LongByteBuffer] (`position = 0`, `limit = byteLength`) over the payload bytes of this byte string.
         *
         * For definite-length byte strings, returns a fresh cursor wrapper sharing the underlying
         * memory segment without copying payload bytes. For chunked byte strings, allocates a new
         * contiguous buffer (heap-backed up to [Int.MAX_VALUE] bytes, or off-heap above it) and
         * concatenates all chunks into it.
         *
         * @return A [LongByteBuffer] positioned at `0` with `limit = byteLength`.
         * @throws CborException If a retained wire header is malformed, or if a chunk is tagged or chunked.
         * @throws IllegalArgumentException If a definite-length item lacks payload data.
         */
        @Throws(CborException::class)
        public fun toLongByteBuffer(): LongByteBuffer {
            if (!chunked) {
                return internalLongByteBuffer().contentSlice().asLongByteBuffer()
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
            val slice = rawWire
            val chunkState = payloadState as? ByteStringChunkState
            val copiedBuffer = cachedBufferOrNull()?.contentSlice()?.asLongByteBuffer()
            return CborByteString(
                buffer = copiedBuffer,
                tag = newTag,
                rawSlice = slice,
                rawWireOffset = wireOffset,
                rawWireLength = wireLength,
                chunked = chunked,
                chunkWriterFlow = chunkState?.chunkWriterFlow,
                rawChunks = chunkState?.rawChunks,
                trustedSlice = slice != null,
                bufferEscaped = bufferEscaped || chunked,
                preserveChunkedFraming = preserveChunkedFraming,
                normalizeBuffer = false,
            ).also { copy ->
                copy.parsedDepth = parsedDepth
                if (chunkState != null) {
                    (copy.payloadState as? ByteStringChunkState)?.collectedChunks = chunkState.collectedChunks
                }
                if (!chunked || chunkState?.rawChunks != null) {
                    registerSharedSlicePeer(copy)
                }
            }
        }

        /**
         * Concatenates a chunked indefinite-length byte string into a single definite-length [CborByteString] preserving [tag].
         *
         * @return A definite-length [CborByteString] containing all concatenated chunk bytes and the same [tag].
         * @throws IllegalArgumentException If [chunked] is `false`.
         * @throws CborException If any chunk is tagged or chunked, or if reading any chunk fails.
         */
        @Throws(CborException::class)
        public fun unchunked(): CborByteString {
            require(chunked) { "The byte string is already definite-length" }
            val segments = segments()
            val buffer = LongByteBuffer.allocate(segments.sumOf { it.byteSize() })
            for (segment in segments) buffer.put(segment.asLongByteBuffer())
            return fromOwnedBuffer(buffer.flip(), tag)
        }

        /**
         * Compares this byte string with [other] by [tag] chain and payload bytes independently of chunking and header widths.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [CborByteString] with an equal [tag] chain and identical payload bytes.
         */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CborByteString) return false
            if (hasCachedHash && other.hasCachedHash && cachedHash != other.cachedHash) return false
            if (!super.equals(other)) return false
            if (!chunked && !other.chunked) return equalsDefinitePayload(other)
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

        /**
         * Computes a hash code from this byte string's [tag] chain and payload bytes independently of chunk boundaries.
         *
         * @return Hash code consistent with [equals].
         */
        override fun hashCode(): Int {
            if (hasCachedHash) return cachedHashCode
            if (!chunked) {
                val computed = hashDefinitePayload(super.hashCode())
                if (rawChunks == null && (!bufferEscaped || cachedBufferOrNull()?.isReadOnly == true)) {
                    cachedHash = computed
                }
                return computed
            }
            var result = super.hashCode()
            var canCacheChunks = hasRawWire && rawChunks != null
            for (chunk in semanticChunks()) {
                if (chunk.chunked || chunk.tag != null) {
                    throw CborException("Byte string chunks must be untagged and definite")
                }
                if (chunk.bufferEscaped && chunk.cachedBufferOrNull()?.isReadOnly != true) {
                    canCacheChunks = false
                } else if (canCacheChunks) {
                    chunk.addCachedParent(this)
                }
                result = chunk.hashDefinitePayload(result)
            }
            if (canCacheChunks) {
                cachedHash = result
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
            ): CborByteString =
                CborByteString(
                    buffer = buffer,
                    tag = tag,
                    rawSlice = cbor,
                    rawWireOffset = 0,
                    rawWireLength = -1,
                    chunked = chunked,
                    chunkWriterFlow = chunkWriterFlow,
                    rawChunks = chunks,
                    trustedSlice = false,
                    bufferEscaped = buffer != null || chunked || chunkWriterFlow != null || chunks != null,
                )

            @JvmSynthetic
            internal fun fromOwnedBuffer(
                buffer: LongByteBuffer,
                tag: CborTag? = null,
            ): CborByteString =
                CborByteString(
                    buffer = buffer,
                    tag = tag,
                    rawSlice = null,
                    rawWireOffset = 0,
                    rawWireLength = -1,
                    chunked = false,
                    chunkWriterFlow = null,
                    rawChunks = null,
                    trustedSlice = false,
                    bufferEscaped = false,
                )

            @JvmSynthetic
            internal fun trusted(
                tag: CborTag?,
                cbor: Any,
                chunked: Boolean = false,
                chunks: MutableList<CborByteString>? = null,
                skipRegisterCachedSubtree: Boolean = false,
                preserveChunkedFraming: Boolean = false,
            ): CborByteString =
                CborByteString(
                    buffer = null,
                    tag = tag,
                    rawSlice = cbor,
                    rawWireOffset = 0,
                    rawWireLength = -1,
                    chunked = chunked,
                    chunkWriterFlow = null,
                    rawChunks = chunks,
                    trustedSlice = true,
                    bufferEscaped = chunked || chunks != null,
                    skipRegisterCachedSubtree = skipRegisterCachedSubtree,
                    preserveChunkedFraming = preserveChunkedFraming,
                )

            @JvmSynthetic
            internal fun trustedSlice(
                tag: CborTag?,
                wire: Any,
                offset: Int,
                length: Int,
                chunked: Boolean = false,
                chunks: MutableList<CborByteString>? = null,
                skipRegisterCachedSubtree: Boolean = false,
                preserveChunkedFraming: Boolean = false,
            ): CborByteString =
                CborByteString(
                    buffer = null,
                    tag = tag,
                    rawSlice = wire,
                    rawWireOffset = offset,
                    rawWireLength = length,
                    chunked = chunked,
                    chunkWriterFlow = null,
                    rawChunks = chunks,
                    trustedSlice = true,
                    bufferEscaped = chunked || chunks != null,
                    skipRegisterCachedSubtree = skipRegisterCachedSubtree,
                    preserveChunkedFraming = preserveChunkedFraming,
                )
        }
    }

private val BYTE_ARRAY_BE_LONG: VarHandle =
    MethodHandles.byteArrayViewVarHandle(LongArray::class.java, ByteOrder.BIG_ENDIAN)

private val SEGMENT_BE_LONG: ValueLayout.OfLong =
    ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)

@JvmSynthetic
internal fun definiteHeaderLengthFromFirstByte(
    firstByte: Byte,
    invalidMessage: String,
): Long =
    when (firstByte.toInt() and 0x1f) {
        in 0..23 -> 1L
        24 -> 2L
        25 -> 3L
        26 -> 5L
        27 -> 9L
        else -> throw CborException(invalidMessage)
    }

@JvmSynthetic
internal fun hashByteArrayPolynomial(
    arr: ByteArray,
    startOffset: Int,
    endOffset: Int,
    seed: Int,
): Int {
    var result = seed
    var pos = startOffset
    val fastLimit = endOffset - 8
    while (pos <= fastLimit) {
        val word = BYTE_ARRAY_BE_LONG.get(arr, pos) as Long
        result =
            -1_807_454_463 * result +
            1_742_810_335 * (word shr 56).toInt() +
            887_503_681 * word.shr(48).toByte().toInt() +
            28_629_151 * word.shr(40).toByte().toInt() +
            923_521 * word.shr(32).toByte().toInt() +
            29_791 * word.shr(24).toByte().toInt() +
            961 * word.shr(16).toByte().toInt() +
            31 * word.shr(8).toByte().toInt() +
            word.toByte().toInt()
        pos += 8
    }
    while (pos < endOffset) {
        result = 31 * result + arr[pos].toInt()
        pos++
    }
    return result
}

@JvmSynthetic
internal fun equalsByteArrayAndSegment(
    arr: ByteArray,
    arrOff: Int,
    seg: MemorySegment,
    segOff: Long,
    len: Int,
): Boolean {
    var i = 0
    val fastLimit = len - 8
    while (i <= fastLimit) {
        val aWord = BYTE_ARRAY_BE_LONG.get(arr, arrOff + i) as Long
        val bWord = seg.get(SEGMENT_BE_LONG, segOff + i.toLong())
        if (aWord != bWord) return false
        i += 8
    }
    while (i < len) {
        if (arr[arrOff + i] != seg.get(ValueLayout.JAVA_BYTE, segOff + i.toLong())) return false
        i++
    }
    return true
}

@JvmSynthetic
internal fun hashMemorySegmentRange(
    segment: MemorySegment,
    startOffset: Long,
    endOffset: Long,
    seed: Int,
): Int = LongByteBuffer.hashSegmentPolynomial(segment, startOffset, endOffset, seed)
