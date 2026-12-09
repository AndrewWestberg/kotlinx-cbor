package technology.westberg.kotlinx.cbor.dsl

import technology.westberg.kotlinx.cbor.CanonicalSortOrder
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborCodec
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborDateTime
import technology.westberg.kotlinx.cbor.model.CborEmbedded
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborRational
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTags
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.CborUri
import java.math.BigInteger
import java.net.URI
import java.time.Instant
import java.util.Base64

/**
 * Shared CBOR `null` simple value constant ([CborSimpleValue.NULL]).
 */
public val nullValue: CborSimpleValue = CborSimpleValue.NULL

/**
 * Shared CBOR `undefined` simple value constant ([CborSimpleValue.UNDEFINED]).
 */
public val undefinedValue: CborSimpleValue = CborSimpleValue.UNDEFINED

/**
 * Builds a single unsigned 64-bit [CborTag].
 *
 * @param tagNumber Unsigned 64-bit CBOR tag number.
 * @return [CborTag] for [tagNumber].
 */
@JvmSynthetic
public fun tag(tagNumber: ULong): CborTag = CborTag(tagNumber)

/**
 * Builds a 2-level chained [CborTag] sequence with [outerTag] enclosing [innerTag].
 *
 * @param outerTag Outermost unsigned 64-bit CBOR tag number.
 * @param innerTag Innermost unsigned 64-bit CBOR tag number.
 * @return Innermost [CborTag] linked to [outerTag].
 */
@JvmSynthetic
public fun tag(
    outerTag: ULong,
    innerTag: ULong,
): CborTag = CborTag(innerTag, CborTag(outerTag))

/**
 * Builds a 3-level chained [CborTag] sequence ordered from outermost to innermost.
 *
 * @param outerTag Outermost unsigned 64-bit CBOR tag number.
 * @param middleTag Middle unsigned 64-bit CBOR tag number.
 * @param innerTag Innermost unsigned 64-bit CBOR tag number.
 * @return Innermost [CborTag] linked to [middleTag] and [outerTag].
 */
@JvmSynthetic
public fun tag(
    outerTag: ULong,
    middleTag: ULong,
    innerTag: ULong,
): CborTag = CborTag(innerTag, CborTag(middleTag, CborTag(outerTag)))

/**
 * Builds a chained [CborTag] sequence from outermost to innermost unsigned 64-bit [tagNumbers].
 *
 * For example, `tag(1uL, 2uL, 3uL)` produces a tag chain that encodes on the wire as `1(2(3(item)))`.
 *
 * @param tagNumbers One or more unsigned 64-bit CBOR tag numbers ordered from outermost to innermost.
 * @return Innermost [CborTag] linked to all enclosing outer tags.
 * @throws IllegalArgumentException If [tagNumbers] is empty.
 */
@OptIn(ExperimentalUnsignedTypes::class)
@JvmSynthetic
public fun tag(vararg tagNumbers: ULong): CborTag {
    require(tagNumbers.isNotEmpty()) { "At least one CBOR tag number is required" }
    var current: CborTag? = null
    for (tagNumber in tagNumbers) {
        current = CborTag(tagNumber, current)
    }
    return current!!
}

/**
 * Builds a chained [CborTag] sequence from outermost to innermost non-negative 64-bit [tagNumbers].
 *
 * For example, `tag(1L, 2L)` produces a tag chain that encodes on the wire as `1(2(item))` (`0xc1 0xc2 ...`).
 *
 * @param tagNumbers One or more non-negative 64-bit CBOR tag numbers ordered from outermost to innermost.
 * @return Innermost [CborTag] linked to all enclosing outer tags.
 * @throws IllegalArgumentException If [tagNumbers] is empty or any tag number is negative.
 */
public fun tag(vararg tagNumbers: Long): CborTag {
    require(tagNumbers.isNotEmpty()) { "At least one CBOR tag number is required" }
    var current: CborTag? = null
    for (tagNumber in tagNumbers) {
        require(tagNumber >= 0L) { "CBOR tag number must be non-negative, got $tagNumber" }
        current = CborTag(tagNumber, current)
    }
    return current!!
}

/**
 * Evaluates [block] inside a pure `@CborDsl` [CborValueScope] and returns the constructed [CborDataItem].
 *
 * Ideal for constructing standalone or reusable CBOR values without mutating any enclosing container builder.
 *
 * @param T Concrete [CborDataItem] subtype returned by [block].
 * @param block Pure value factory lambda returning a [CborDataItem].
 * @return Constructed [CborDataItem].
 */
public fun <T : CborDataItem> cborValue(block: CborValueScope.() -> T): T =
    CborTaggedBuilder.INSTANCE.block()

/**
 * Evaluates [block] inside a [CborTaggedBuilder] scope and wraps the resulting [CborDataItem] in an outer CBOR tag [tagNumber].
 *
 * Existing inner tags on the item returned by [block] are preserved inside [tagNumber].
 *
 * @param tagNumber Non-negative outer CBOR tag number (`0` through `Long.MAX_VALUE`; use the [ULong] overload for full unsigned 64-bit tags).
 * @param block Scoped builder lambda returning the inner [CborDataItem] to tag.
 * @return Copy of the inner [CborDataItem] enclosed by [tagNumber].
 * @throws IllegalArgumentException If [tagNumber] is negative.
 */
public fun cborTagged(
    tagNumber: Long,
    block: CborTaggedBuilder.() -> CborDataItem,
): CborDataItem {
    require(tagNumber >= 0L) { "CBOR tag number must be non-negative, got $tagNumber" }
    val inner = CborTaggedBuilder.INSTANCE.block()
    return CborTags.withOuterTag(inner, tagNumber)
}

/**
 * Evaluates [block] inside a [CborTaggedBuilder] scope and wraps the resulting [CborDataItem] in an unsigned 64-bit outer CBOR tag [tagNumber].
 *
 * Existing inner tags on the item returned by [block] are preserved inside [tagNumber].
 *
 * @param tagNumber Unsigned 64-bit outer CBOR tag number.
 * @param block Scoped builder lambda returning the inner [CborDataItem] to tag.
 * @return Copy of the inner [CborDataItem] enclosed by [tagNumber].
 */
@JvmSynthetic
public fun cborTagged(
    tagNumber: ULong,
    block: CborTaggedBuilder.() -> CborDataItem,
): CborDataItem {
    val inner = CborTaggedBuilder.INSTANCE.block()
    return CborTags.withOuterTagULong(inner, tagNumber)
}

/**
 * Evaluates [block] inside a [CborTaggedBuilder] scope and encodes the resulting [CborDataItem] into a CBOR Tag `24` (`#6.24`) embedded CBOR [CborByteString].
 *
 * @param config Encoder configuration applied when serializing the embedded item.
 * @param block Scoped builder lambda returning the inner [CborDataItem] to embed.
 * @return Definite-length [CborByteString] tagged with [CborTag.ENCODED_CBOR] (`24`).
 * @throws CborException If encoding the embedded item fails.
 */
@JvmOverloads
@Throws(CborException::class)
public fun cborEmbedded(
    config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    block: CborTaggedBuilder.() -> CborDataItem,
): CborByteString = CborEmbedded.encode(CborTaggedBuilder.INSTANCE.block(), config)

/**
 * Decodes [hexString] (even-length hexadecimal digits without `0x` prefix) into a definite-length [CborByteString].
 *
 * @param hexString Hexadecimal string to decode.
 * @param tag Optional enclosing [CborTag] chain applied to the byte string.
 * @return Decoded [CborByteString].
 * @throws IllegalArgumentException If [hexString] has odd length or contains non-hexadecimal characters.
 */
@OptIn(ExperimentalStdlibApi::class)
@JvmOverloads
public fun hex(
    hexString: String,
    tag: CborTag? = null,
): CborByteString = CborByteString(LongByteBuffer.wrap(hexString.hexToByteArray()), tag = tag)

/**
 * Decodes standard RFC 4648 Base64 [base64String] into a definite-length [CborByteString].
 *
 * @param base64String Standard Base64 string to decode.
 * @param tag Optional enclosing [CborTag] chain applied to the byte string.
 * @return Decoded [CborByteString].
 * @throws IllegalArgumentException If [base64String] is not valid Base64.
 */
@JvmOverloads
public fun base64(
    base64String: String,
    tag: CborTag? = null,
): CborByteString = CborByteString(LongByteBuffer.wrap(Base64.getDecoder().decode(base64String)), tag = tag)

/**
 * Encodes [instant] as a CBOR Tag `0` RFC 3339 date/time text string (when [useEpoch] is `false`)
 * or CBOR Tag `1` epoch-based integer/float timestamp (when [useEpoch] is `true`).
 *
 * @param instant Timestamp to encode.
 * @param useEpoch `true` to emit Tag `1` epoch seconds via [CborDateTime.encodeEpochDateTime], or `false` to emit Tag `0` RFC 3339 text via [CborDateTime.encodeStandardDateTime].
 * @return Tagged CBOR date/time item.
 * @throws CborException If [instant] cannot be represented in the selected CBOR date/time format.
 */
@JvmOverloads
@Throws(CborException::class)
public fun dateTime(
    instant: Instant,
    useEpoch: Boolean = false,
): CborDataItem =
    if (useEpoch) {
        CborDateTime.encodeEpochDateTime(instant)
    } else {
        CborDateTime.encodeStandardDateTime(instant)
    }

/**
 * Encodes [value] as a CBOR Tag `32` URI [CborTextString] after RFC 3986 syntax validation.
 *
 * @param value RFC 3986 URI string.
 * @return [CborTextString] tagged with [CborTag.URI] (`32`).
 * @throws CborException If [value] is not a valid URI reference.
 */
@Throws(CborException::class)
public fun uri(value: String): CborTextString = CborUri.encode(value)

/**
 * Encodes [value] as a CBOR Tag `32` URI [CborTextString].
 *
 * @param value [URI] instance to encode.
 * @return [CborTextString] tagged with [CborTag.URI] (`32`).
 * @throws CborException If [value] cannot be encoded as a CBOR URI.
 */
@Throws(CborException::class)
public fun uri(value: URI): CborTextString = CborUri.encode(value)

/**
 * Encodes arbitrary-precision [value] as a CBOR Tag `2` (unsigned) or Tag `3` (negative) bignum via [CborBignum],
 * or narrows 64-bit values to [CborInteger] when [preferBasicInteger] is `true`.
 *
 * @param value Arbitrary-precision integer value.
 * @param preferBasicInteger When `true`, values fitting in basic CBOR 64-bit integers (`-2^64` through `2^64 - 1`) are returned as untagged [CborInteger]; when `false` (default), always emits a Tag `2` or Tag `3` bignum [CborByteString].
 * @return CBOR bignum [CborByteString] (or [CborInteger] when [preferBasicInteger] is `true` and [value] fits).
 */
@JvmOverloads
public fun bignum(
    value: BigInteger,
    preferBasicInteger: Boolean = false,
): CborDataItem = CborBignum.encode(value, preferBasicInteger = preferBasicInteger)

/**
 * Encodes `numerator / denominator` as an unreduced CBOR Tag `30` (`#6.30`) rational [CborArray] via [CborRational].
 *
 * Exact [numerator] and [denominator] values are preserved without reducing fractions.
 *
 * @param numerator Arbitrary-precision rational numerator.
 * @param denominator Positive arbitrary-precision rational denominator.
 * @return 2-element [CborArray] tagged with [CborTag.RATIONAL] (`30`).
 * @throws CborException If [denominator] is zero or negative.
 */
@Throws(CborException::class)
public fun rational(
    numerator: BigInteger,
    denominator: BigInteger,
): CborArray = CborRational(numerator, denominator).toDataItem()

/**
 * Encodes `numerator / denominator` as an unreduced CBOR Tag `30` (`#6.30`) rational [CborArray] via [CborRational.of].
 *
 * Exact [numerator] and [denominator] values are preserved without reducing fractions.
 *
 * @param numerator Signed 64-bit rational numerator.
 * @param denominator Positive signed 64-bit rational denominator.
 * @return 2-element [CborArray] tagged with [CborTag.RATIONAL] (`30`).
 * @throws CborException If [denominator] is zero or negative.
 */
@Throws(CborException::class)
public fun rational(
    numerator: Long,
    denominator: Long,
): CborArray = CborRational.of(numerator, denominator).toDataItem()

/**
 * Creates an explicit IEEE 754 half-precision (16-bit) [CborFloat] with optional [tag].
 *
 * @param value Numeric value converted to IEEE 754 binary16 precision on encoding.
 * @param tag Optional enclosing [CborTag] chain.
 * @return Half-precision [CborFloat].
 */
@JvmOverloads
public fun float16(
    value: Double,
    tag: CborTag? = null,
): CborFloat = CborFloat(value, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, tag = tag)

/**
 * Creates an explicit IEEE 754 single-precision (32-bit) [CborFloat] with optional [tag].
 *
 * @param value 32-bit floating-point value.
 * @param tag Optional enclosing [CborTag] chain.
 * @return Single-precision [CborFloat].
 */
@JvmOverloads
public fun float32(
    value: Float,
    tag: CborTag? = null,
): CborFloat = CborFloat(value, type = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT, tag = tag)

/**
 * Encodes this [CborDataItem] into a CBOR [ByteArray] using [codec] (defaults to [Cbor.DEFAULT]).
 *
 * @param codec [CborCodec] supplying encoder configuration.
 * @return Serialized CBOR byte array.
 * @throws CborException If encoding fails under [codec]'s rules.
 */
@JvmOverloads
@Throws(CborException::class)
public fun CborDataItem.encodeToByteArray(codec: CborCodec = Cbor.DEFAULT): ByteArray = codec.encodeToByteArray(this)

/**
 * Formats this [CborDataItem] into RFC 8949 Section 8 extended diagnostic notation.
 *
 * @param interpretBignums Whether Tag `2` and Tag `3` bignums are rendered as decimal integers rather than tagged byte strings.
 * @return Diagnostic string representation of this [CborDataItem].
 */
@JvmOverloads
public fun CborDataItem.toDiagnostic(interpretBignums: Boolean = true): String =
    Cbor.formatDiagnostic(this, interpretBignums = interpretBignums)

/**
 * Pure `@CborDsl` value factory scope used by standalone [cborValue], [cborTagged], and [cborEmbedded] blocks.
 *
 * Exposes nested container factories ([array], [map], [tagged], [embedded]) and scalar/domain value helpers
 * ([nullValue], [undefinedValue], [hex], [base64], [dateTime], [uri], [bignum], [rational], [float16], [float32])
 * without mutating any enclosing container builder.
 */
@CborDsl
public abstract class CborValueScope internal constructor() {
    /**
     * CBOR `null` simple value ([CborSimpleValue.NULL]) usable inside pure value expressions.
     */
    public val nullValue: CborSimpleValue
        get() = CborSimpleValue.NULL

    /**
     * CBOR `undefined` simple value ([CborSimpleValue.UNDEFINED]) usable inside pure value expressions.
     */
    public val undefinedValue: CborSimpleValue
        get() = CborSimpleValue.UNDEFINED

    /**
     * Builds a nested [CborArray] value without mutating any enclosing container.
     *
     * @param tag Optional enclosing [CborTag] chain applied to the nested array.
     * @param chunked Whether to encode the nested array using indefinite-length CBOR framing.
     * @param block Builder lambda that populates the nested array.
     * @return Newly constructed [CborArray].
     */
    @JvmOverloads
    public fun array(
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborArray = cborArray(tag = tag, chunked = chunked, block = block)

    /**
     * Builds a nested canonical definite-length [CborMap] ordered by [CanonicalSortOrder.CORE_DETERMINISTIC].
     *
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param block Builder lambda that populates the nested map.
     * @return Newly constructed canonical [CborMap].
     * @throws CborException If any staged key, value, or tag cannot be canonicalized.
     */
    @JvmOverloads
    public fun map(
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborMap = cborMap(tag = tag, block = block)

    /**
     * Builds a nested [CborMap], disabling canonicalization automatically when [chunked] is `true`.
     *
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param chunked Whether to encode the nested map using indefinite-length CBOR framing.
     * @param block Builder lambda that populates the nested map.
     * @return Newly constructed [CborMap].
     * @throws CborException If [chunked] is `false` and any staged key, value, or tag cannot be canonicalized.
     */
    public fun map(
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborMap = cborMap(tag = tag, chunked = chunked, block = block)

    /**
     * Builds a nested [CborMap] with explicit [canonical], [chunked], and [sortOrder] settings.
     *
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param canonical Whether to canonicalize entries and tags according to [sortOrder].
     * @param chunked Whether to encode the nested map using indefinite-length CBOR framing.
     * @param sortOrder Deterministic key sort order applied when [canonical] is `true`.
     * @param block Builder lambda that populates the nested map.
     * @return Newly constructed [CborMap].
     * @throws IllegalArgumentException If both [canonical] and [chunked] are `true`.
     * @throws CborException If [canonical] is `true` and any staged key, value, or tag cannot be canonicalized.
     */
    public fun map(
        tag: CborTag? = null,
        canonical: Boolean,
        chunked: Boolean = false,
        sortOrder: CanonicalSortOrder = CanonicalSortOrder.CORE_DETERMINISTIC,
        block: CborMapBuilder.() -> Unit,
    ): CborMap {
        require(!(canonical && chunked)) {
            "Canonical CBOR maps cannot use indefinite-length (chunked) encoding"
        }
        return if (canonical) {
            cborMap(sortOrder = sortOrder, tag = tag, block = block)
        } else {
            cborMap(canonical = false, tag = tag, chunked = chunked, block = block)
        }
    }

    /**
     * Builds a nested canonical definite-length [CborMap] ordered by [sortOrder].
     *
     * @param sortOrder Deterministic key sort order applied to the nested map.
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param block Builder lambda that populates the nested map.
     * @return Newly constructed canonical [CborMap].
     * @throws CborException If any staged key, value, or tag cannot be canonicalized.
     */
    @JvmOverloads
    public fun map(
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborMap = cborMap(sortOrder = sortOrder, tag = tag, block = block)

    /**
     * Evaluates [block] inside a [CborTaggedBuilder] scope and wraps the resulting item in outer CBOR tag [tagNumber].
     *
     * @param tagNumber Non-negative outer CBOR tag number.
     * @param block Builder lambda returning the inner [CborDataItem].
     * @return Copy of the inner [CborDataItem] enclosed by [tagNumber].
     * @throws IllegalArgumentException If [tagNumber] is negative.
     */
    public fun tagged(
        tagNumber: Long,
        block: CborTaggedBuilder.() -> CborDataItem,
    ): CborDataItem = cborTagged(tagNumber, block)

    /**
     * Evaluates [block] inside a [CborTaggedBuilder] scope and wraps the resulting item in unsigned 64-bit outer CBOR tag [tagNumber].
     *
     * @param tagNumber Unsigned 64-bit outer CBOR tag number.
     * @param block Builder lambda returning the inner [CborDataItem].
     * @return Copy of the inner [CborDataItem] enclosed by [tagNumber].
     */
    @JvmSynthetic
    public fun tagged(
        tagNumber: ULong,
        block: CborTaggedBuilder.() -> CborDataItem,
    ): CborDataItem = cborTagged(tagNumber, block)

    /**
     * Evaluates [block] inside a [CborTaggedBuilder] scope and encodes the resulting item into a CBOR Tag `24` (`#6.24`) [CborByteString].
     *
     * @param config Encoder configuration applied when serializing the embedded item.
     * @param block Builder lambda returning the inner [CborDataItem] to embed.
     * @return Definite-length [CborByteString] tagged with [CborTag.ENCODED_CBOR] (`24`).
     * @throws CborException If encoding the embedded item fails.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun embedded(
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        block: CborTaggedBuilder.() -> CborDataItem,
    ): CborByteString = cborEmbedded(config, block)

    /**
     * Builds a chained [CborTag] sequence from outermost to innermost unsigned 64-bit [tagNumbers].
     *
     * @param tagNumbers One or more unsigned 64-bit CBOR tag numbers ordered from outermost to innermost.
     * @return Innermost [CborTag] linked to all enclosing outer tags.
     * @throws IllegalArgumentException If [tagNumbers] is empty.
     */
    @OptIn(ExperimentalUnsignedTypes::class)
    @JvmSynthetic
    public fun tagChain(vararg tagNumbers: ULong): CborTag = tag(*tagNumbers)

    /** Creates a signed [CborInteger] from 32-bit [value] with optional [tag]. */
    @JvmOverloads
    public fun int(
        value: Int,
        tag: CborTag? = null,
    ): CborInteger = CborInteger(value, tag)

    /** Creates a signed [CborInteger] from 64-bit [value] with optional [tag]. */
    @JvmOverloads
    public fun int(
        value: Long,
        tag: CborTag? = null,
    ): CborInteger = CborInteger(value, tag)

    /** Encodes arbitrary-precision [value] via [CborInteger.fromBigInteger] with optional [tag]. */
    @JvmOverloads
    public fun int(
        value: BigInteger,
        tag: CborTag? = null,
    ): CborDataItem = CborInteger.fromBigInteger(value, tag)

    /** Creates an unsigned [CborInteger] from 32-bit [value] with optional [tag]. */
    @JvmSynthetic
    public fun uint(
        value: UInt,
        tag: CborTag? = null,
    ): CborInteger = CborInteger(value, tag)

    /** Creates an unsigned [CborInteger] from 64-bit [value] with optional [tag]. */
    @JvmSynthetic
    public fun uint(
        value: ULong,
        tag: CborTag? = null,
    ): CborInteger = CborInteger(value, tag)

    /** Creates a UTF-8 [CborTextString] from [value] with optional [tag]. */
    @JvmOverloads
    public fun text(
        value: String,
        tag: CborTag? = null,
    ): CborTextString = CborTextString(value, tag)

    /** Creates a definite-length [CborByteString] from [value] with optional [tag]. */
    @JvmOverloads
    public fun bytes(
        value: ByteArray,
        tag: CborTag? = null,
    ): CborByteString = CborByteString(value, tag)

    /** Creates a boolean [CborSimpleValue] from [value] with optional [tag]. */
    @JvmOverloads
    public fun bool(
        value: Boolean,
        tag: CborTag? = null,
    ): CborSimpleValue =
        if (tag == null) {
            if (value) CborSimpleValue.TRUE else CborSimpleValue.FALSE
        } else {
            CborSimpleValue(value, tag)
        }

    /** Creates an IEEE 754 [CborFloat] from 64-bit [value] with optional [tag]. */
    @JvmOverloads
    public fun float(
        value: Double,
        tag: CborTag? = null,
    ): CborFloat = CborFloat(value, tag = tag)

    /** Creates an explicit IEEE 754 double-precision (64-bit) [CborFloat] from [value] with optional [tag]. */
    @JvmOverloads
    public fun float64(
        value: Double,
        tag: CborTag? = null,
    ): CborFloat = CborFloat(value, tag = tag)

    /**
     * Decodes [hexString] into a definite-length [CborByteString].
     *
     * @param hexString Even-length hexadecimal string without `0x` prefix.
     * @param tag Optional enclosing [CborTag] chain.
     * @return Decoded [CborByteString].
     */
    @JvmOverloads
    public fun hex(
        hexString: String,
        tag: CborTag? = null,
    ): CborByteString = technology.westberg.kotlinx.cbor.dsl.hex(hexString, tag)

    /**
     * Decodes standard Base64 [base64String] into a definite-length [CborByteString].
     *
     * @param base64String Standard Base64 string.
     * @param tag Optional enclosing [CborTag] chain.
     * @return Decoded [CborByteString].
     */
    @JvmOverloads
    public fun base64(
        base64String: String,
        tag: CborTag? = null,
    ): CborByteString = technology.westberg.kotlinx.cbor.dsl.base64(base64String, tag)

    /**
     * Encodes [instant] as a CBOR Tag `0` RFC 3339 text string or Tag `1` epoch timestamp.
     *
     * @param instant Timestamp to encode.
     * @param useEpoch `true` for Tag `1` epoch seconds, `false` for Tag `0` RFC 3339 text.
     * @return Tagged CBOR date/time item.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun dateTime(
        instant: Instant,
        useEpoch: Boolean = false,
    ): CborDataItem = technology.westberg.kotlinx.cbor.dsl.dateTime(instant, useEpoch)

    /**
     * Encodes [value] as a CBOR Tag `32` URI [CborTextString].
     *
     * @param value RFC 3986 URI string.
     * @return [CborTextString] tagged with [CborTag.URI].
     */
    @Throws(CborException::class)
    public fun uri(value: String): CborTextString = technology.westberg.kotlinx.cbor.dsl.uri(value)

    /**
     * Encodes [value] as a CBOR Tag `32` URI [CborTextString].
     *
     * @param value [URI] instance.
     * @return [CborTextString] tagged with [CborTag.URI].
     */
    @Throws(CborException::class)
    public fun uri(value: URI): CborTextString = technology.westberg.kotlinx.cbor.dsl.uri(value)

    /**
     * Encodes [value] as a CBOR Tag `2` or Tag `3` bignum (or basic [CborInteger] when [preferBasicInteger] is `true`).
     *
     * @param value Arbitrary-precision integer.
     * @param preferBasicInteger Whether 64-bit values should narrow to untagged [CborInteger].
     * @return Encoded CBOR bignum or integer item.
     */
    @JvmOverloads
    public fun bignum(
        value: BigInteger,
        preferBasicInteger: Boolean = false,
    ): CborDataItem = technology.westberg.kotlinx.cbor.dsl.bignum(value, preferBasicInteger)

    /**
     * Encodes `numerator / denominator` as an unreduced CBOR Tag `30` rational [CborArray] via [CborRational].
     *
     * @param numerator Arbitrary-precision numerator.
     * @param denominator Positive arbitrary-precision denominator.
     * @return Tagged rational [CborArray] preserving exact [numerator] and [denominator] values.
     * @throws CborException If [denominator] is zero or negative.
     */
    @Throws(CborException::class)
    public fun rational(
        numerator: BigInteger,
        denominator: BigInteger,
    ): CborArray = technology.westberg.kotlinx.cbor.dsl.rational(numerator, denominator)

    /**
     * Encodes `numerator / denominator` as an unreduced CBOR Tag `30` rational [CborArray] via [CborRational.of].
     *
     * @param numerator Signed 64-bit numerator.
     * @param denominator Positive signed 64-bit denominator.
     * @return Tagged rational [CborArray] preserving exact [numerator] and [denominator] values.
     * @throws CborException If [denominator] is zero or negative.
     */
    @Throws(CborException::class)
    public fun rational(
        numerator: Long,
        denominator: Long,
    ): CborArray = technology.westberg.kotlinx.cbor.dsl.rational(numerator, denominator)

    /**
     * Creates an explicit IEEE 754 half-precision (16-bit) [CborFloat].
     *
     * @param value Numeric value converted to binary16 precision on encoding.
     * @param tag Optional enclosing [CborTag] chain.
     * @return Half-precision [CborFloat].
     */
    @JvmOverloads
    public fun float16(
        value: Double,
        tag: CborTag? = null,
    ): CborFloat = technology.westberg.kotlinx.cbor.dsl.float16(value, tag)

    /**
     * Creates an explicit IEEE 754 single-precision (32-bit) [CborFloat].
     *
     * @param value 32-bit floating-point value.
     * @param tag Optional enclosing [CborTag] chain.
     * @return Single-precision [CborFloat].
     */
    @JvmOverloads
    public fun float32(
        value: Float,
        tag: CborTag? = null,
    ): CborFloat = technology.westberg.kotlinx.cbor.dsl.float32(value, tag)
}

/**
 * Scoped receiver for [cborTagged], [CborValueScope.tagged], and [CborValueScope.embedded] builder blocks.
 *
 * Inherits all nested container, scalar, and domain value factories ([int], [uint], [text], [bytes], [bool],
 * [float], [float16], [float32], [float64], [array], [map], [tagged], [embedded], etc.) from [CborValueScope].
 */
@CborDsl
public class CborTaggedBuilder internal constructor() : CborValueScope() {
    internal companion object {
        internal val INSTANCE: CborTaggedBuilder = CborTaggedBuilder()
    }
}
