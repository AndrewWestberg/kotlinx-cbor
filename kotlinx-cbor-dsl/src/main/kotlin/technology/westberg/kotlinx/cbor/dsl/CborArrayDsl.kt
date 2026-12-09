package technology.westberg.kotlinx.cbor.dsl

import technology.westberg.kotlinx.cbor.CanonicalSortOrder
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborDateTime
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborRational
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.CborUri
import java.math.BigInteger
import java.net.URI
import java.time.Instant

/**
 * Builds a [CborArray] using a [CborArrayBuilder] DSL block.
 *
 * @param tag Optional enclosing [CborTag] chain applied to the array.
 * @param chunked Whether to encode the array using indefinite-length CBOR framing.
 * @param block Builder lambda that appends elements to the array.
 * @return Constructed [CborArray].
 */
@JvmOverloads
public fun cborArray(
    tag: CborTag? = null,
    chunked: Boolean = false,
    block: CborArrayBuilder.() -> Unit,
): CborArray {
    val builder = CborArrayBuilder()
    builder.block()
    return builder.build(tag = tag, chunked = chunked)
}

/**
 * Imperative `@CborDsl`-scoped builder for constructing a [CborArray] from Kotlin primitives, strings,
 * byte arrays, domain types ([Instant], [URI], [CborRational]), tagged items, and nested containers.
 *
 * Every builder method returns [Unit] and appends directly to this array, matching [CborStreamWriter]
 * (`int(42)`, `float(1.5)`, `text("hello")`, `array { ... }`, `map { ... }`, `tag(...) { ... }`, `add(...)`).
 */
@CborDsl
public class CborArrayBuilder internal constructor(
    private val items: MutableList<CborDataItem> = mutableListOf(),
) {
    /**
     * Appends [item] to the array being built.
     *
     * @param item [CborDataItem] to append.
     */
    public fun add(item: CborDataItem) {
        items.add(item)
    }

    /**
     * Appends all CBOR items from [elements] to the array being built.
     *
     * @param elements Sequence of [CborDataItem] elements to append.
     */
    public fun addAll(elements: Iterable<CborDataItem>) {
        items.addAll(elements)
    }

    /**
     * Appends [value] as a [CborSimpleValue] with optional [tag] to the array being built.
     *
     * @param value Boolean value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmOverloads
    public fun add(
        value: Boolean,
        tag: CborTag? = null,
    ) {
        items.add(
            if (tag == null) {
                if (value) CborSimpleValue.TRUE else CborSimpleValue.FALSE
            } else {
                CborSimpleValue(value, tag)
            },
        )
    }

    /**
     * Appends [value] as a signed [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Signed 8-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmOverloads
    public fun add(
        value: Byte,
        tag: CborTag? = null,
    ) {
        items.add(CborInteger(value, tag))
    }

    /**
     * Appends [value] as a signed [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Signed 16-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmOverloads
    public fun add(
        value: Short,
        tag: CborTag? = null,
    ) {
        items.add(CborInteger(value, tag))
    }

    /**
     * Appends [value] as a signed [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Signed 32-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmOverloads
    public fun add(
        value: Int,
        tag: CborTag? = null,
    ) {
        items.add(CborInteger(value, tag))
    }

    /**
     * Appends [value] as a signed [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Signed 64-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmOverloads
    public fun add(
        value: Long,
        tag: CborTag? = null,
    ) {
        items.add(CborInteger(value, tag))
    }

    /**
     * Appends [value] as an unsigned [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Unsigned 8-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmSynthetic
    public fun add(
        value: UByte,
        tag: CborTag? = null,
    ) {
        items.add(CborInteger(value, tag))
    }

    /**
     * Appends [value] as an unsigned [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Unsigned 16-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmSynthetic
    public fun add(
        value: UShort,
        tag: CborTag? = null,
    ) {
        items.add(CborInteger(value, tag))
    }

    /**
     * Appends [value] as an unsigned [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Unsigned 32-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmSynthetic
    public fun add(
        value: UInt,
        tag: CborTag? = null,
    ) {
        items.add(CborInteger(value, tag))
    }

    /**
     * Appends [value] as an unsigned [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Unsigned 64-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmSynthetic
    public fun add(
        value: ULong,
        tag: CborTag? = null,
    ) {
        items.add(CborInteger(value, tag))
    }

    /**
     * Appends [value] as a [CborFloat] with optional [tag] to the array being built.
     *
     * @param value 32-bit floating-point value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmOverloads
    public fun add(
        value: Float,
        tag: CborTag? = null,
    ) {
        items.add(CborFloat(value, tag = tag))
    }

    /**
     * Appends [value] as a [CborFloat] with optional [tag] to the array being built.
     *
     * @param value 64-bit floating-point value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmOverloads
    public fun add(
        value: Double,
        tag: CborTag? = null,
    ) {
        items.add(CborFloat(value, tag = tag))
    }

    /**
     * Appends [value] encoded via [CborInteger.fromBigInteger] with optional [tag] to the array being built.
     *
     * @param value Arbitrary-precision integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmOverloads
    public fun add(
        value: BigInteger,
        tag: CborTag? = null,
    ) {
        items.add(CborInteger.fromBigInteger(value, tag))
    }

    /**
     * Appends [value] as a [CborTextString] with optional [tag] to the array being built.
     *
     * @param value UTF-8 text string value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmOverloads
    public fun add(
        value: String,
        tag: CborTag? = null,
    ) {
        items.add(CborTextString(value, tag))
    }

    /**
     * Appends [value] as a [CborByteString] with optional [tag] to the array being built.
     *
     * @param value Byte array value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     */
    @JvmOverloads
    public fun add(
        value: ByteArray,
        tag: CborTag? = null,
    ) {
        items.add(CborByteString(value, tag))
    }

    /**
     * Appends [value] as a CBOR Tag `0` RFC 3339 date/time [CborTextString] with optional enclosing [tag].
     *
     * @param value Timestamp to append.
     * @param tag Optional outer [CborTag] chain enclosing Tag `0`.
     * @throws CborException If [value] cannot be formatted as an RFC 3339 timestamp.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun add(
        value: Instant,
        tag: CborTag? = null,
    ) {
        items.add(CborDateTime.encodeStandardDateTime(value, enclosingTag = tag))
    }

    /**
     * Appends [value] as a CBOR Tag `32` URI [CborTextString] with optional enclosing [tag].
     *
     * @param value [URI] instance to append.
     * @param tag Optional outer [CborTag] chain enclosing Tag `32`.
     * @throws CborException If [value] cannot be encoded as a CBOR URI.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun add(
        value: URI,
        tag: CborTag? = null,
    ) {
        items.add(CborUri.encode(value, enclosingTag = tag))
    }

    /**
     * Appends [value] as a CBOR Tag `30` rational [CborArray] with optional enclosing [tag].
     *
     * @param value [CborRational] value to append.
     * @param tag Optional outer [CborTag] chain enclosing Tag `30`.
     * @throws CborException If encoding [value] fails.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun add(
        value: CborRational,
        tag: CborTag? = null,
    ) {
        val base = value.toDataItem()
        items.add(if (tag == null) base else CborArray(items = base, tag = CborTag(CborTag.RATIONAL, tag)))
    }

    /**
     * Appends a CBOR `null` simple value with optional [tag] to the array being built.
     *
     * @param tag Optional [CborTag] chain applied to the `null` item.
     */
    @JvmOverloads
    public fun addNull(tag: CborTag? = null) {
        items.add(if (tag == null) CborSimpleValue.NULL else CborSimpleValue(CborSimpleValueType.NULL, tag))
    }

    /**
     * Appends a CBOR `undefined` simple value with optional [tag] to the array being built.
     *
     * @param tag Optional [CborTag] chain applied to the `undefined` item.
     */
    @JvmOverloads
    public fun addUndefined(tag: CborTag? = null) {
        items.add(if (tag == null) CborSimpleValue.UNDEFINED else CborSimpleValue(CborSimpleValueType.UNDEFINED, tag))
    }

    /**
     * Builds a nested [CborArray] via [cborArray] and appends it to the array being built.
     *
     * @param tag Optional enclosing [CborTag] chain applied to the nested array.
     * @param chunked Whether to encode the nested array using indefinite-length CBOR framing.
     * @param block Builder lambda that populates the nested array.
     */
    @JvmOverloads
    public fun addArray(
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ) {
        items.add(cborArray(tag = tag, chunked = chunked, block = block))
    }

    /**
     * Builds a nested canonical [CborMap] ([CanonicalSortOrder.CORE_DETERMINISTIC]) via [cborMap] and appends it to the array being built.
     *
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param block Builder lambda that populates the nested map.
     * @throws CborException If any staged key, value, or tag cannot be canonicalized.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun addMap(
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        items.add(cborMap(tag = tag, block = block))
    }

    /**
     * Builds a nested [CborMap] via [cborMap] (canonical when [chunked] is `false`, or non-canonical indefinite-length when `true`) and appends it to the array being built.
     *
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param chunked Whether to encode the nested map using indefinite-length CBOR framing (which disables canonicalization).
     * @param block Builder lambda that populates the nested map.
     * @throws CborException If [chunked] is `false` and any staged key, value, or tag cannot be canonicalized.
     */
    @Throws(CborException::class)
    public fun addMap(
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ) {
        items.add(cborMap(tag = tag, chunked = chunked, block = block))
    }

    /**
     * Builds a nested [CborMap] via [cborMap] with explicit canonicalization and framing flags and appends it to the array being built.
     *
     * @param canonical Whether to canonicalize entries and tags using [CanonicalSortOrder.CORE_DETERMINISTIC].
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param chunked Whether to encode the nested map using indefinite-length CBOR framing.
     * @param block Builder lambda that populates the nested map.
     * @throws IllegalArgumentException If both [canonical] and [chunked] are `true`.
     * @throws CborException If [canonical] is `true` and any staged key, value, or tag cannot be canonicalized.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun addMap(
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ) {
        items.add(cborMap(canonical = canonical, tag = tag, chunked = chunked, block = block))
    }

    /**
     * Builds a nested canonical [CborMap] sorted by [sortOrder] via [cborMap] and appends it to the array being built.
     *
     * @param sortOrder Deterministic key sort order applied to the nested map.
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param block Builder lambda that populates the nested map.
     * @throws CborException If any staged key, value, or tag cannot be canonicalized.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun addMap(
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        items.add(cborMap(sortOrder = sortOrder, tag = tag, block = block))
    }

    // --- Imperative `Unit` statement mutators matching CborStreamWriter ---

    /**
     * Builds a nested [CborArray] and appends it to the array being built.
     *
     * @param tag Optional enclosing [CborTag] chain applied to the nested array.
     * @param chunked Whether to encode the nested array using indefinite-length CBOR framing.
     * @param block Builder lambda that populates the nested array.
     */
    @JvmOverloads
    public fun array(
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): Unit = addArray(tag = tag, chunked = chunked, block = block)

    /**
     * Builds a nested canonical [CborMap] ([CanonicalSortOrder.CORE_DETERMINISTIC]) and appends it to the array being built.
     *
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param block Builder lambda that populates the nested map.
     * @throws CborException If any staged key, value, or tag cannot be canonicalized.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun map(
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): Unit = addMap(tag = tag, block = block)

    /**
     * Builds a nested [CborMap] (canonical when [chunked] is `false`, or non-canonical indefinite-length when `true`) and appends it to the array being built.
     *
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param chunked Whether to encode the nested map using indefinite-length CBOR framing.
     * @param block Builder lambda that populates the nested map.
     * @throws CborException If [chunked] is `false` and any staged key, value, or tag cannot be canonicalized.
     */
    @Throws(CborException::class)
    public fun map(
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): Unit = addMap(tag = tag, chunked = chunked, block = block)

    /**
     * Builds a nested [CborMap] with explicit canonicalization and framing flags and appends it to the array being built.
     *
     * @param canonical Whether to canonicalize entries and tags using [CanonicalSortOrder.CORE_DETERMINISTIC].
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param chunked Whether to encode the nested map using indefinite-length CBOR framing.
     * @param block Builder lambda that populates the nested map.
     * @throws IllegalArgumentException If both [canonical] and [chunked] are `true`.
     * @throws CborException If [canonical] is `true` and any staged key, value, or tag cannot be canonicalized.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun map(
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): Unit = addMap(canonical = canonical, tag = tag, chunked = chunked, block = block)

    /**
     * Builds a nested canonical [CborMap] sorted by [sortOrder] and appends it to the array being built.
     *
     * @param sortOrder Deterministic key sort order applied to the nested map.
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param block Builder lambda that populates the nested map.
     * @throws CborException If any staged key, value, or tag cannot be canonicalized.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun map(
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): Unit = addMap(sortOrder = sortOrder, tag = tag, block = block)

    /**
     * Evaluates [block] inside a [CborTaggedBuilder] scope, wraps the resulting item in outer CBOR tag [tagNumber],
     * and appends it to the array being built.
     *
     * @param tagNumber Unsigned 64-bit outer CBOR tag number.
     * @param block Scoped builder lambda returning the inner [CborDataItem] to tag.
     */
    @JvmSynthetic
    public fun tag(
        tagNumber: ULong,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        items.add(cborTagged(tagNumber, block))
    }

    /**
     * Evaluates [block] inside a [CborTaggedBuilder] scope, wraps the resulting item in outer CBOR tag [tagNumber],
     * and appends it to the array being built.
     *
     * @param tagNumber Non-negative 64-bit outer CBOR tag number.
     * @param block Scoped builder lambda returning the inner [CborDataItem] to tag.
     * @throws IllegalArgumentException If [tagNumber] is negative.
     */
    public fun tag(
        tagNumber: Long,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        items.add(cborTagged(tagNumber, block))
    }

    /**
     * Evaluates [block] inside a [CborTaggedBuilder] scope, encodes the resulting item into a CBOR Tag `24` (`#6.24`)
     * embedded CBOR [CborByteString], and appends it to the array being built.
     *
     * @param config Encoder configuration applied when serializing the embedded item.
     * @param block Scoped builder lambda returning the inner [CborDataItem] to embed.
     * @throws CborException If encoding the embedded item fails.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun embedded(
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        items.add(cborEmbedded(config, block))
    }

    /** Appends signed 8-bit integer [value] with optional [tag]. */
    @JvmOverloads
    public fun int(
        value: Byte,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends signed 16-bit integer [value] with optional [tag]. */
    @JvmOverloads
    public fun int(
        value: Short,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends signed 32-bit integer [value] with optional [tag]. */
    @JvmOverloads
    public fun int(
        value: Int,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends signed 64-bit integer [value] with optional [tag]. */
    @JvmOverloads
    public fun int(
        value: Long,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends arbitrary-precision integer [value] via [CborInteger.fromBigInteger] with optional [tag]. */
    @JvmOverloads
    public fun int(
        value: BigInteger,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends unsigned 8-bit integer [value] with optional [tag]. */
    @JvmSynthetic
    public fun uint(
        value: UByte,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends unsigned 16-bit integer [value] with optional [tag]. */
    @JvmSynthetic
    public fun uint(
        value: UShort,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends unsigned 32-bit integer [value] with optional [tag]. */
    @JvmSynthetic
    public fun uint(
        value: UInt,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends unsigned 64-bit integer [value] with optional [tag]. */
    @JvmSynthetic
    public fun uint(
        value: ULong,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends raw unsigned 64-bit [unsignedBits] as a Major Type 0 unsigned integer with optional [tag]. */
    @JvmOverloads
    public fun uintBits(
        unsignedBits: Long,
        tag: CborTag? = null,
    ) {
        items.add(CborInteger.ofUnsigned(unsignedBits, tag))
    }

    /** Appends UTF-8 text string [value] with optional [tag]. */
    @JvmOverloads
    public fun text(
        value: String,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends definite-length byte string [value] with optional [tag]. */
    @JvmOverloads
    public fun bytes(
        value: ByteArray,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends boolean simple value [value] with optional [tag]. */
    @JvmOverloads
    public fun bool(
        value: Boolean,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends CBOR `null` simple value with optional [tag]. */
    @JvmOverloads
    public fun nullValue(tag: CborTag? = null): Unit = addNull(tag)

    /** Appends CBOR `undefined` simple value with optional [tag]. */
    @JvmOverloads
    public fun undefinedValue(tag: CborTag? = null): Unit = addUndefined(tag)

    /** Appends 32-bit IEEE 754 floating-point [value] with optional [tag]. */
    @JvmOverloads
    public fun float(
        value: Float,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends 64-bit IEEE 754 floating-point [value] with optional [tag]. */
    @JvmOverloads
    public fun float(
        value: Double,
        tag: CborTag? = null,
    ): Unit = add(value, tag)

    /** Appends an explicit IEEE 754 half-precision (16-bit) [CborFloat] with optional [tag]. */
    @JvmOverloads
    public fun float16(
        value: Double,
        tag: CborTag? = null,
    ) {
        items.add(CborFloat(value, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, tag = tag))
    }

    /** Appends an explicit IEEE 754 single-precision (32-bit) [CborFloat] with optional [tag]. */
    @JvmOverloads
    public fun float32(
        value: Float,
        tag: CborTag? = null,
    ) {
        items.add(CborFloat(value, type = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT, tag = tag))
    }

    /** Appends an explicit IEEE 754 double-precision (64-bit) [CborFloat] with optional [tag]. */
    @JvmOverloads
    public fun float64(
        value: Double,
        tag: CborTag? = null,
    ) {
        items.add(CborFloat(value, type = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, tag = tag))
    }

    /** Appends a pre-constructed [CborDataItem] to the array being built. */
    public fun item(value: CborDataItem): Unit = add(value)

    @JvmSynthetic
    internal fun build(
        tag: CborTag?,
        chunked: Boolean,
    ): CborArray = CborArray(items = items, tag = tag, chunked = chunked)
}
