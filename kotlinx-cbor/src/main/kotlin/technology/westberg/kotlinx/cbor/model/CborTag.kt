package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.ktx.readByte
import java.lang.foreign.MemorySegment

/**
 * Represents an RFC 8949 major-type-6 semantic tag wrapper attached to a [CborDataItem].
 *
 * `CborTag` stands outside [CborDataItem] so bare tags cannot be added directly to containers.
 * [tag] points outward to any enclosing tag; encoding therefore visits outermost tags first.
 *
 * @property tag Optional outer enclosing [CborTag], or `null` if this tag is outermost.
 */
public class CborTag private constructor(
    rawBits: Long,
    public val tag: CborTag?,
    private val wireWidthCode: Byte,
) {
    @get:JvmSynthetic
    internal val hasRawWire: Boolean
        get() = wireWidthCode != 0.toByte()

    @JvmSynthetic
    internal fun isMultiSlabRawWire(): Boolean = false

    @JvmSynthetic
    internal fun wireWidthCodeInt(): Int = wireWidthCode.toInt()

    @JvmSynthetic
    internal fun rawByteSizeOrNull(): Long? {
        val c = wireWidthCode.toInt()
        return if (c == 0) null else wireLenFromWidthCode(c).toLong()
    }

    @JvmSynthetic
    internal fun rawFirstByteOrNull(): Byte? {
        val c = wireWidthCode.toInt()
        return if (c == 0) null else wireHeaderFirstByte(CborMajorType.TAG.value, ulongValue, c)
    }

    @get:JvmSynthetic
    internal val cbor: MemorySegment?
        get() {
            val c = wireWidthCode.toInt()
            return if (c == 0) null else synthesizeHeaderSegment(CborMajorType.TAG.value, ulongValue, c)
        }

    @JvmSynthetic
    internal fun writeRawWireToByteArray(
        dst: ByteArray,
        startPos: Int,
    ): Int = writeHeaderByWidthCodeToByteArray(CborMajorType.TAG.value, ulongValue, wireWidthCode.toInt(), dst, startPos)

    @JvmSynthetic
    internal fun writeRawWireToSegment(
        dst: MemorySegment,
        startPos: Long,
    ): Long = writeHeaderByWidthCodeToSegment(CborMajorType.TAG.value, ulongValue, wireWidthCode.toInt(), dst, startPos)

    /**
     * Creates a [CborTag] interpreting the 64 two's-complement bits of `value` as an unsigned tag number.
     *
     * @param value Signed 64-bit integer whose raw bit pattern is interpreted as an unsigned CBOR tag number.
     * @param tag Optional outer enclosing [CborTag].
     */
    @JvmOverloads
    public constructor(
        value: Long,
        tag: CborTag? = null,
    ) : this(value, tag, 0)

    /**
     * Creates a [CborTag] from an [Int] sign-extended to 64 bits and interpreted as an unsigned tag number.
     *
     * @param value Integer tag number.
     * @param tag Optional outer enclosing [CborTag].
     */
    @JvmOverloads
    public constructor(
        value: Int,
        tag: CborTag? = null,
    ) : this(value.toLong(), tag, 0)

    /**
     * Unsigned 64-bit CBOR tag number from `0` through `2^64 - 1`.
     *
     * For Java callers, `getUlongValue()` returns the underlying signed `long` bit pattern; see [tagNumber].
     */
    @get:JvmName("getUlongValue")
    public val ulongValue: ULong = rawBits.toULong()

    /** Signed 64-bit bit-pattern representation of [ulongValue] for Java interoperability (`Long.compareUnsigned` and `Long.toUnsignedString`). */
    public val tagNumber: Long
        get() = ulongValue.toLong()

    @get:JvmSynthetic
    internal val additionalInfo: AdditionalInfo
        get() = AdditionalInfo.ofLength(ulongValue)

    private fun ownEncodedSize(): ULong =
        rawByteSizeOrNull()?.toULong()
            ?: additionalInfo.headerSize(
                onIndefinite = { throw CborException("Indefinite length not supported for CborTag") },
            )

    /**
     * Calculates the total encoded CBOR wire byte length of this tag and all enclosing tags in its [tag] chain.
     *
     * Uses retained parsed header widths when present and minimal RFC 8949 header widths otherwise.
     * For Java callers, `encodedSize()` returns the underlying 64-bit `long` bit pattern representing the unsigned byte count.
     *
     * @return Total encoded byte length of the tag chain.
     * @throws CborException If a tag header cannot be encoded.
     */
    @JvmName("encodedSize")
    @Throws(CborException::class)
    public fun encodedSize(): ULong {
        var length = 0uL
        var current: CborTag? = this
        while (current != null) {
            length += current.ownEncodedSize()
            current = current.tag
        }
        return length
    }

    /**
     * Encodes this tag chain from outermost to innermost into [buffer] and returns a flipped [LongByteBuffer].
     *
     * If [buffer] is `null`, allocates an exact-size [LongByteBuffer] using [encodedSize].
     * Retained parsed header widths are preserved verbatim.
     *
     * @param buffer Optional target buffer to write into, or `null` to allocate an exact-size buffer.
     * @return Flipped [LongByteBuffer] containing the encoded tag headers.
     * @throws CborException If a tag header cannot be encoded.
     */
    @Throws(CborException::class)
    public suspend fun encodeCbor(buffer: LongByteBuffer? = null): LongByteBuffer {
        val buf = buffer ?: LongByteBuffer.allocate(encodedSize().toLong())
        val tags = ArrayList<CborTag>()
        var current: CborTag? = this
        while (current != null) {
            tags.add(current)
            current = current.tag
        }
        for (i in tags.lastIndex downTo 0) {
            val item = tags[i]
            val code = item.wireWidthCode.toInt()
            if (code != 0) {
                writeTagHeaderByWidthCode(buf, item.ulongValue, code)
            } else {
                writeTagDefiniteHeader(buf, item.ulongValue, item.additionalInfo)
            }
        }
        return buf.flip()
    }

    private fun writeTagHeaderByWidthCode(
        buf: LongByteBuffer,
        argument: ULong,
        widthCode: Int,
    ) {
        val majorBits = CborMajorType.TAG.value shl 5
        when (widthCode) {
            1 -> buf.put((majorBits or (argument.toInt() and 0x1f)).toByte())
            2 -> {
                buf.put((majorBits or AdditionalInfo.ONE_BYTE.value).toByte())
                buf.put(argument.toByte())
            }
            3 -> {
                buf.put((majorBits or AdditionalInfo.TWO_BYTES.value).toByte())
                buf.putShort(argument.toShort())
            }
            4 -> {
                buf.put((majorBits or AdditionalInfo.FOUR_BYTES.value).toByte())
                buf.putInt(argument.toInt())
            }
            5 -> {
                buf.put((majorBits or AdditionalInfo.EIGHT_BYTES.value).toByte())
                buf.putLong(argument.toLong())
            }
            else -> writeTagDefiniteHeader(buf, argument, AdditionalInfo.ofLength(argument))
        }
    }

    private fun writeTagDefiniteHeader(
        buf: LongByteBuffer,
        argument: ULong,
        info: AdditionalInfo,
    ) {
        val majorBits = CborMajorType.TAG.value shl 5
        when (info) {
            AdditionalInfo.DIRECT -> buf.put((majorBits or (argument.toInt() and 0x1f)).toByte())
            AdditionalInfo.ONE_BYTE -> {
                buf.put((majorBits or AdditionalInfo.ONE_BYTE.value).toByte())
                buf.put(argument.toByte())
            }
            AdditionalInfo.TWO_BYTES -> {
                buf.put((majorBits or AdditionalInfo.TWO_BYTES.value).toByte())
                buf.putShort(argument.toShort())
            }
            AdditionalInfo.FOUR_BYTES -> {
                buf.put((majorBits or AdditionalInfo.FOUR_BYTES.value).toByte())
                buf.putInt(argument.toInt())
            }
            AdditionalInfo.EIGHT_BYTES -> {
                buf.put((majorBits or AdditionalInfo.EIGHT_BYTES.value).toByte())
                buf.putLong(argument.toLong())
            }
            AdditionalInfo.INDEFINITE,
            AdditionalInfo.RESERVED,
            -> throw CborException("Invalid additional info for CborTag")
        }
    }

    /**
     * Formats this tag chain in RFC 8949 Section 8 diagnostic notation with an empty body (`outer(inner())`).
     *
     * @param includeEncodingIndicators Whether to emit RFC 8949 Section 8.1 width indicators for non-preferred tag headers.
     * @return Diagnostic notation string representing this tag chain.
     */
    @JvmOverloads
    public fun toDiagnosticString(includeEncodingIndicators: Boolean = true): String =
        formatCborTagDiagnostic(this, includeEncodingIndicators = includeEncodingIndicators)

    /**
     * Formats this tag chain in RFC 8949 Section 8 diagnostic notation via [toDiagnosticString] with encoding indicators enabled.
     *
     * @return Diagnostic notation string for this tag chain.
     */
    override fun toString(): String = toDiagnosticString(includeEncodingIndicators = true)

    /**
     * Compares this tag with [other] by [ulongValue] and outer enclosing [tag] chain, independent of wire header width.
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [CborTag] with the same tag number and enclosing [tag] chain.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CborTag) return false
        if (ulongValue != other.ulongValue) return false
        var left = tag
        var right = other.tag
        while (left != null && right != null) {
            if (left.ulongValue != right.ulongValue) return false
            left = left.tag
            right = right.tag
        }
        return left == null && right == null
    }

    /**
     * Computes a hash code from [ulongValue] and any outer enclosing [tag] chain.
     *
     * @return Hash code consistent with [equals].
     */
    override fun hashCode(): Int {
        var headerHash = CborMajorType.TAG.value
        var current = tag
        while (current != null) {
            headerHash = 31 * headerHash + current.ulongValue.hashCode()
            current = current.tag
        }
        return 31 * headerHash + ulongValue.hashCode()
    }

    /** Well-known RFC 8949 and IANA CBOR tag constants, unsigned factories, and tag chain inspection helpers. */
    public companion object {
        private val CANONICAL_OUTER_SMALL: Array<CborTag> =
            Array(64) { i ->
                CborTag(i.toLong(), null, if (i < 24) 1 else 2)
            }

        private val PROGRAMMATIC_OUTER_SMALL: Array<CborTag> =
            Array(64) { i ->
                CborTag(i.toLong(), null, 0)
            }

        private val CANONICAL_OUTER_96: CborTag = CborTag(96L, null, 2)
        private val CANONICAL_OUTER_97: CborTag = CborTag(97L, null, 2)
        private val CANONICAL_OUTER_98: CborTag = CborTag(98L, null, 2)
        private val CANONICAL_OUTER_100: CborTag = CborTag(100L, null, 2)
        private val CANONICAL_OUTER_121: CborTag = CborTag(121L, null, 2)
        private val CANONICAL_OUTER_122: CborTag = CborTag(122L, null, 2)
        private val CANONICAL_OUTER_123: CborTag = CborTag(123L, null, 2)
        private val CANONICAL_OUTER_124: CborTag = CborTag(124L, null, 2)
        private val CANONICAL_OUTER_125: CborTag = CborTag(125L, null, 2)
        private val CANONICAL_OUTER_126: CborTag = CborTag(126L, null, 2)
        private val CANONICAL_OUTER_127: CborTag = CborTag(127L, null, 2)
        private val CANONICAL_OUTER_258: CborTag = CborTag(FINITE_SET, null, 3)
        private val CANONICAL_OUTER_259: CborTag = CborTag(EXPLICIT_MAP, null, 3)
        private val CANONICAL_OUTER_260: CborTag = CborTag(260L, null, 3)
        private val CANONICAL_OUTER_261: CborTag = CborTag(261L, null, 3)
        private val CANONICAL_OUTER_1004: CborTag = CborTag(1004L, null, 3)
        private val CANONICAL_OUTER_55799: CborTag = CborTag(SELF_DESCRIBED_CBOR, null, 3)

        private val PROGRAMMATIC_OUTER_258: CborTag = CborTag(FINITE_SET, null, 0)
        private val PROGRAMMATIC_OUTER_259: CborTag = CborTag(EXPLICIT_MAP, null, 0)
        private val PROGRAMMATIC_OUTER_55799: CborTag = CborTag(SELF_DESCRIBED_CBOR, null, 0)

        private fun canonicalOuterFlyweightOrNull(
            ulongValue: ULong,
            widthCode: Int,
        ): CborTag? {
            if (ulongValue < 64uL) {
                val expectedCode = if (ulongValue < 24uL) 1 else 2
                return if (widthCode == expectedCode) CANONICAL_OUTER_SMALL[ulongValue.toInt()] else null
            }
            return when (widthCode) {
                2 ->
                    when (ulongValue) {
                        96uL -> CANONICAL_OUTER_96
                        97uL -> CANONICAL_OUTER_97
                        98uL -> CANONICAL_OUTER_98
                        100uL -> CANONICAL_OUTER_100
                        121uL -> CANONICAL_OUTER_121
                        122uL -> CANONICAL_OUTER_122
                        123uL -> CANONICAL_OUTER_123
                        124uL -> CANONICAL_OUTER_124
                        125uL -> CANONICAL_OUTER_125
                        126uL -> CANONICAL_OUTER_126
                        127uL -> CANONICAL_OUTER_127
                        else -> null
                    }
                3 ->
                    when (ulongValue) {
                        258uL -> CANONICAL_OUTER_258
                        259uL -> CANONICAL_OUTER_259
                        260uL -> CANONICAL_OUTER_260
                        261uL -> CANONICAL_OUTER_261
                        1004uL -> CANONICAL_OUTER_1004
                        55799uL -> CANONICAL_OUTER_55799
                        else -> null
                    }
                else -> null
            }
        }

        private fun programmaticOuterFlyweightOrNull(ulongValue: ULong): CborTag? {
            if (ulongValue < 64uL) {
                return PROGRAMMATIC_OUTER_SMALL[ulongValue.toInt()]
            }
            return when (ulongValue) {
                258uL -> PROGRAMMATIC_OUTER_258
                259uL -> PROGRAMMATIC_OUTER_259
                55799uL -> PROGRAMMATIC_OUTER_55799
                else -> null
            }
        }

        @JvmSynthetic
        internal fun programmatic(
            ulongValue: ULong,
            tag: CborTag? = null,
        ): CborTag {
            if (tag == null) {
                programmaticOuterFlyweightOrNull(ulongValue)?.let { return it }
            }
            return CborTag(ulongValue.toLong(), tag, 0)
        }

        /**
         * Creates a [CborTag] from an unsigned 64-bit tag number.
         *
         * @param value Unsigned 64-bit CBOR tag number.
         * @param tag Optional outer enclosing [CborTag].
         * @return A [CborTag] for [value] and [tag].
         */
        @JvmSynthetic
        public operator fun invoke(
            value: ULong,
            tag: CborTag? = null,
        ): CborTag = programmatic(value, tag)

        /**
         * Creates a [CborTag] from an unsigned 32-bit tag number.
         *
         * @param value Unsigned 32-bit CBOR tag number.
         * @param tag Optional outer enclosing [CborTag].
         * @return A [CborTag] for [value] and [tag].
         */
        @JvmSynthetic
        public operator fun invoke(
            value: UInt,
            tag: CborTag? = null,
        ): CborTag = programmatic(value.toULong(), tag)

        @JvmSynthetic
        internal operator fun invoke(
            value: ULong? = null,
            tag: CborTag? = null,
            cbor: MemorySegment?,
        ): CborTag {
            val resolved: ULong =
                if (cbor != null) {
                    val decoded = validateDiscreteNumberSlice(cbor, CborMajorType.TAG, "CborTag")
                    if (value != null && value != decoded) {
                        val initial = cbor.readByte(0L).toInt() and 0xff
                        throw CborException(
                            "CborTag value ($value) does not match CBOR slice value ($decoded)",
                            offset = 0L,
                            offendingByte = initial,
                        )
                    }
                    value ?: decoded
                } else {
                    value ?: throw CborException("No CBOR slice provided for CborTag")
                }
            val code = wireWidthCodeFromRawSlice(cbor)
            return if (code != 0) trustedWithWidthCode(resolved, tag, code) else programmatic(resolved, tag)
        }

        @JvmSynthetic
        internal fun trusted(
            ulongValue: ULong,
            tag: CborTag?,
            cbor: Any,
        ): CborTag = trustedWithWidthCode(ulongValue, tag, wireWidthCodeFromRawSlice(cbor))

        @JvmSynthetic
        internal fun trusted(
            ulongValue: ULong,
            tag: CborTag?,
            wireLen: Int,
        ): CborTag = trustedWithWidthCode(ulongValue, tag, wireWidthCodeFromLen(wireLen))

        @JvmSynthetic
        internal fun trustedWithWidthCode(
            ulongValue: ULong,
            tag: CborTag?,
            widthCode: Int,
        ): CborTag {
            if (tag == null) {
                canonicalOuterFlyweightOrNull(ulongValue, widthCode)?.let { return it }
            }
            return CborTag(ulongValue.toLong(), tag, widthCode.toByte())
        }

        /** CBOR Tag `0`: standard RFC 3339 date/time text string (RFC 8949 Section 3.4.1). */
        public const val STANDARD_DATE_TIME: Long = 0L

        /** CBOR Tag `1`: epoch-based numerical date/time (RFC 8949 Section 3.4.2). */
        public const val EPOCH_DATE_TIME: Long = 1L

        /** CBOR Tag `2`: unsigned arbitrary-precision integer bignum (RFC 8949 Section 3.4.3). */
        public const val UNSIGNED_BIGNUM: Long = 2L

        /** CBOR Tag `3`: negative arbitrary-precision integer bignum (RFC 8949 Section 3.4.3). */
        public const val NEGATIVE_BIGNUM: Long = 3L

        /** CBOR Tag `4`: base-10 decimal fraction `[exponent, mantissa]` (RFC 8949 Section 3.4.4). */
        public const val DECIMAL_FRACTION: Long = 4L

        /** CBOR Tag `5`: base-2 bigfloat `[exponent, mantissa]` (RFC 8949 Section 3.4.4). */
        public const val BIGFLOAT: Long = 5L

        /** CBOR Tag `24`: byte string containing an encoded CBOR data item (RFC 8949 Section 3.4.5.1). */
        public const val ENCODED_CBOR: Long = 24L

        /** CBOR Tag `30`: rational number `[numerator, denominator]` (IANA CBOR Tags Registry). */
        public const val RATIONAL: Long = 30L

        /** CBOR Tag `32`: RFC 3986 URI text string (RFC 8949 Section 3.4.5.3). */
        public const val URI: Long = 32L

        /** CBOR Tag `258`: mathematical finite set represented as an array (IANA CBOR Tags Registry). */
        public const val FINITE_SET: Long = 258L

        /** CBOR Tag `259`: explicit key-value map with non-string or structured keys (IANA CBOR Tags Registry). */
        public const val EXPLICIT_MAP: Long = 259L

        /** CBOR Tag `55799`: self-described CBOR magic header (`0xd9d9f7`, RFC 8949 Section 3.4.6). */
        public const val SELF_DESCRIBED_CBOR: Long = 55799L

        /**
         * Returns the outermost tag number on [item], or `null` if [item] is untagged.
         *
         * Delegates to [CborTags.outermostTag].
         *
         * @param item CBOR data item to inspect.
         * @return Outermost tag number (as raw 64-bit unsigned bits in a [Long]), or `null` if untagged.
         */
        @JvmStatic
        public fun outermostTag(item: CborDataItem): Long? = CborTags.outermostTag(item)

        /**
         * Returns the innermost tag number on [item], or `null` if [item] is untagged.
         *
         * Delegates to [CborTags.innermostTag].
         *
         * @param item CBOR data item to inspect.
         * @return Innermost tag number (as raw 64-bit unsigned bits in a [Long]), or `null` if untagged.
         */
        @JvmStatic
        public fun innermostTag(item: CborDataItem): Long? = CborTags.innermostTag(item)

        /**
         * Returns all tag numbers enclosing [item] ordered from outermost to innermost.
         *
         * Delegates to [CborTags.allTags].
         *
         * @param item CBOR data item to inspect.
         * @return List of enclosing tag numbers from outermost to innermost, or an empty list if untagged.
         */
        @JvmStatic
        public fun allTags(item: CborDataItem): List<Long> = CborTags.allTags(item)

        /**
         * Returns `true` if [item] is enclosed by [tagValue] anywhere in its tag chain.
         *
         * Delegates to [CborTags.hasTag].
         *
         * @param item CBOR data item to inspect.
         * @param tagValue Tag number (raw 64-bit unsigned bits) to search for.
         * @return `true` if [tagValue] appears anywhere in [item]'s tag chain.
         */
        @JvmStatic
        public fun hasTag(
            item: CborDataItem,
            tagValue: Long,
        ): Boolean = CborTags.hasTag(item, tagValue)

        /**
         * Returns `true` if [item] is tagged and its outermost tag equals [tagValue].
         *
         * Delegates to [CborTags.hasOutermostTag].
         *
         * @param item CBOR data item to inspect.
         * @param tagValue Expected outermost tag number (raw 64-bit unsigned bits).
         * @return `true` if [item] is tagged and its outermost tag matches [tagValue].
         */
        @JvmStatic
        public fun hasOutermostTag(
            item: CborDataItem,
            tagValue: Long,
        ): Boolean = CborTags.hasOutermostTag(item, tagValue)

        /**
         * Removes the single outermost tag from [item] while preserving remaining inner tags and retained wire slices.
         *
         * Delegates to [CborTags.untag].
         *
         * @param item CBOR data item to untag.
         * @return A copy without the outermost tag, or [item] unchanged if untagged.
         */
        @JvmStatic
        public fun untag(item: CborDataItem): CborDataItem = CborTags.untag(item)

        /**
         * Removes the single outermost tag from [item] if it equals [tagValue].
         *
         * Delegates to [CborTags.untag].
         *
         * @param item CBOR data item to untag.
         * @param tagValue Outermost tag number (raw 64-bit unsigned bits) to remove.
         * @return A copy without the matching outermost tag, or [item] unchanged otherwise.
         */
        @JvmStatic
        public fun untag(
            item: CborDataItem,
            tagValue: Long,
        ): CborDataItem = CborTags.untag(item, tagValue)

        /**
         * Removes all tags from [item] while preserving the body item's retained wire slice.
         *
         * Delegates to [CborTags.untagAll].
         *
         * @param item CBOR data item to untag.
         * @return An untagged copy of [item], or [item] unchanged if already untagged.
         */
        @JvmStatic
        public fun untagAll(item: CborDataItem): CborDataItem = CborTags.untagAll(item)

        /**
         * Removes all occurrences of [tagValue] from [item]'s tag chain.
         *
         * Delegates to [CborTags.untagAll].
         *
         * @param item CBOR data item to untag.
         * @param tagValue Tag number (raw 64-bit unsigned bits) to remove throughout the tag chain.
         * @return A copy with every occurrence of [tagValue] removed, or [item] unchanged if absent.
         */
        @JvmStatic
        public fun untagAll(
            item: CborDataItem,
            tagValue: Long,
        ): CborDataItem = CborTags.untagAll(item, tagValue)
    }
}
