package technology.westberg.kotlinx.cbor.dsl

import technology.westberg.kotlinx.cbor.CanonicalSortOrder
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborDateTime
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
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
 * Scoped builder for constructing a [CborArray] from Kotlin primitives, strings, byte arrays,
 * domain types ([Instant], [URI], [CborRational]), tagged items, and nested containers.
 *
 * Supports both explicit `add*` mutators and concise unary `+` expressions (`+"hello"`, `+42`,
 * `+array { ... }`, `+map { ... }`, `+hex("deadbeef")`).
 */
@CborDsl
public class CborArrayBuilder internal constructor(
    private val items: MutableList<CborDataItem> = mutableListOf(),
) : CborValueScope() {
    /**
     * Appends [item] to the array being built.
     *
     * @param item [CborDataItem] to append.
     * @return Always `true`.
     */
    public fun add(item: CborDataItem): Boolean = items.add(item)

    /**
     * Appends all CBOR items from [elements] to the array being built.
     *
     * @param elements Sequence of [CborDataItem] elements to append.
     * @return `true` if the array changed as a result of the call.
     */
    public fun addAll(elements: Iterable<CborDataItem>): Boolean = items.addAll(elements)

    /**
     * Appends [value] as a [CborSimpleValue] with optional [tag] to the array being built.
     *
     * @param value Boolean value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmOverloads
    public fun add(
        value: Boolean,
        tag: CborTag? = null,
    ): Boolean =
        items.add(
            if (tag == null) {
                if (value) CborSimpleValue.TRUE else CborSimpleValue.FALSE
            } else {
                CborSimpleValue(value, tag)
            },
        )

    /**
     * Appends [value] as a signed [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Signed 8-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmOverloads
    public fun add(
        value: Byte,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    /**
     * Appends [value] as a signed [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Signed 16-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmOverloads
    public fun add(
        value: Short,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    /**
     * Appends [value] as a signed [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Signed 32-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmOverloads
    public fun add(
        value: Int,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    /**
     * Appends [value] as a signed [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Signed 64-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmOverloads
    public fun add(
        value: Long,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    /**
     * Appends [value] as an unsigned [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Unsigned 8-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmSynthetic
    public fun add(
        value: UByte,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    /**
     * Appends [value] as an unsigned [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Unsigned 16-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmSynthetic
    public fun add(
        value: UShort,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    /**
     * Appends [value] as an unsigned [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Unsigned 32-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmSynthetic
    public fun add(
        value: UInt,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    /**
     * Appends [value] as an unsigned [CborInteger] with optional [tag] to the array being built.
     *
     * @param value Unsigned 64-bit integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmSynthetic
    public fun add(
        value: ULong,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    /**
     * Appends [value] as a [CborFloat] with optional [tag] to the array being built.
     *
     * @param value 32-bit floating-point value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmOverloads
    public fun add(
        value: Float,
        tag: CborTag? = null,
    ): Boolean = items.add(CborFloat(value, tag = tag))

    /**
     * Appends [value] as a [CborFloat] with optional [tag] to the array being built.
     *
     * @param value 64-bit floating-point value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmOverloads
    public fun add(
        value: Double,
        tag: CborTag? = null,
    ): Boolean = items.add(CborFloat(value, tag = tag))

    /**
     * Appends [value] encoded via [CborInteger.fromBigInteger] with optional [tag] to the array being built.
     *
     * @param value Arbitrary-precision integer value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmOverloads
    public fun add(
        value: BigInteger,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger.fromBigInteger(value, tag))

    /**
     * Appends [value] as a [CborTextString] with optional [tag] to the array being built.
     *
     * @param value UTF-8 text string value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmOverloads
    public fun add(
        value: String,
        tag: CborTag? = null,
    ): Boolean = items.add(CborTextString(value, tag))

    /**
     * Appends [value] as a [CborByteString] with optional [tag] to the array being built.
     *
     * @param value Byte array value to append.
     * @param tag Optional [CborTag] chain applied to the item.
     * @return Always `true`.
     */
    @JvmOverloads
    public fun add(
        value: ByteArray,
        tag: CborTag? = null,
    ): Boolean = items.add(CborByteString(value, tag))

    /**
     * Appends [value] as a CBOR Tag `0` RFC 3339 date/time [CborTextString] with optional enclosing [tag].
     *
     * @param value Timestamp to append.
     * @param tag Optional outer [CborTag] chain enclosing Tag `0`.
     * @return Always `true`.
     * @throws CborException If [value] cannot be formatted as an RFC 3339 timestamp.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun add(
        value: Instant,
        tag: CborTag? = null,
    ): Boolean = items.add(CborDateTime.encodeStandardDateTime(value, enclosingTag = tag))

    /**
     * Appends [value] as a CBOR Tag `32` URI [CborTextString] with optional enclosing [tag].
     *
     * @param value [URI] instance to append.
     * @param tag Optional outer [CborTag] chain enclosing Tag `32`.
     * @return Always `true`.
     * @throws CborException If [value] cannot be encoded as a CBOR URI.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun add(
        value: URI,
        tag: CborTag? = null,
    ): Boolean = items.add(CborUri.encode(value, enclosingTag = tag))

    /**
     * Appends [value] as a CBOR Tag `30` rational [CborArray] with optional enclosing [tag].
     *
     * @param value [CborRational] value to append.
     * @param tag Optional outer [CborTag] chain enclosing Tag `30`.
     * @return Always `true`.
     * @throws CborException If encoding [value] fails.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun add(
        value: CborRational,
        tag: CborTag? = null,
    ): Boolean {
        val base = value.toDataItem()
        return items.add(if (tag == null) base else CborArray(items = base, tag = CborTag(CborTag.RATIONAL, tag)))
    }

    /**
     * Appends a CBOR `null` simple value with optional [tag] to the array being built.
     *
     * @param tag Optional [CborTag] chain applied to the `null` item.
     * @return Always `true`.
     */
    @JvmOverloads
    public fun addNull(tag: CborTag? = null): Boolean =
        items.add(if (tag == null) CborSimpleValue.NULL else CborSimpleValue(CborSimpleValueType.NULL, tag))

    /**
     * Appends a CBOR `undefined` simple value with optional [tag] to the array being built.
     *
     * @param tag Optional [CborTag] chain applied to the `undefined` item.
     * @return Always `true`.
     */
    @JvmOverloads
    public fun addUndefined(tag: CborTag? = null): Boolean =
        items.add(if (tag == null) CborSimpleValue.UNDEFINED else CborSimpleValue(CborSimpleValueType.UNDEFINED, tag))

    /**
     * Builds a nested [CborArray] via [cborArray] and appends it to the array being built.
     *
     * @param tag Optional enclosing [CborTag] chain applied to the nested array.
     * @param chunked Whether to encode the nested array using indefinite-length CBOR framing.
     * @param block Builder lambda that populates the nested array.
     * @return Always `true`.
     */
    @JvmOverloads
    public fun addArray(
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): Boolean = items.add(cborArray(tag = tag, chunked = chunked, block = block))

    /**
     * Builds a nested canonical [CborMap] ([CanonicalSortOrder.CORE_DETERMINISTIC]) via [cborMap] and appends it to the array being built.
     *
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param block Builder lambda that populates the nested map.
     * @return Always `true`.
     * @throws CborException If any staged key, value, or tag cannot be canonicalized.
     */
    @JvmOverloads
    public fun addMap(
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): Boolean = items.add(cborMap(tag = tag, block = block))

    /**
     * Builds a nested [CborMap] via [cborMap] (canonical when [chunked] is `false`, or non-canonical indefinite-length when `true`) and appends it to the array being built.
     *
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param chunked Whether to encode the nested map using indefinite-length CBOR framing (which disables canonicalization).
     * @param block Builder lambda that populates the nested map.
     * @return Always `true`.
     * @throws CborException If [chunked] is `false` and any staged key, value, or tag cannot be canonicalized.
     */
    public fun addMap(
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): Boolean = items.add(cborMap(tag = tag, chunked = chunked, block = block))

    /**
     * Builds a nested [CborMap] via [cborMap] with explicit canonicalization and framing flags and appends it to the array being built.
     *
     * @param canonical Whether to canonicalize entries and tags using [CanonicalSortOrder.CORE_DETERMINISTIC].
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param chunked Whether to encode the nested map using indefinite-length CBOR framing.
     * @param block Builder lambda that populates the nested map.
     * @return Always `true`.
     * @throws IllegalArgumentException If both [canonical] and [chunked] are `true`.
     * @throws CborException If [canonical] is `true` and any staged key, value, or tag cannot be canonicalized.
     */
    @JvmOverloads
    public fun addMap(
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): Boolean = items.add(cborMap(canonical = canonical, tag = tag, chunked = chunked, block = block))

    /**
     * Builds a nested canonical [CborMap] sorted by [sortOrder] via [cborMap] and appends it to the array being built.
     *
     * @param sortOrder Deterministic key sort order applied to the nested map.
     * @param tag Optional enclosing [CborTag] chain applied to the nested map.
     * @param block Builder lambda that populates the nested map.
     * @return Always `true`.
     * @throws CborException If any staged key, value, or tag cannot be canonicalized.
     */
    public fun addMap(
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): Boolean = items.add(cborMap(sortOrder = sortOrder, tag = tag, block = block))

    // --- Unary `+` DSL operators ---

    /**
     * Appends this [CborDataItem] to the enclosing [CborArrayBuilder].
     *
     * @return Always `true`.
     */
    public operator fun CborDataItem.unaryPlus(): Boolean = add(this)

    /**
     * Appends this UTF-8 [String] as a [CborTextString] to the enclosing [CborArrayBuilder].
     *
     * @return Always `true`.
     */
    public operator fun String.unaryPlus(): Boolean = add(this)

    /**
     * Appends this [Boolean] as a [CborSimpleValue] to the enclosing [CborArrayBuilder].
     *
     * @return Always `true`.
     */
    public operator fun Boolean.unaryPlus(): Boolean = add(this)

    /**
     * Appends this signed 8-bit [Byte] as a [CborInteger] to the enclosing [CborArrayBuilder].
     *
     * Note: Kotlin's built-in member `Byte.unaryPlus()` shadows prefix `+` syntax on signed primitive bytes;
     * prefer `add(value)` or `+int(value.toInt())` for signed primitives.
     *
     * @return Always `true`.
     */
    @Suppress("EXTENSION_SHADOWED_BY_MEMBER")
    public operator fun Byte.unaryPlus(): Boolean = add(this)

    /**
     * Appends this signed 16-bit [Short] as a [CborInteger] to the enclosing [CborArrayBuilder].
     *
     * Note: Kotlin's built-in member `Short.unaryPlus()` shadows prefix `+` syntax on signed primitive shorts;
     * prefer `add(value)` or `+int(value.toInt())` for signed primitives.
     *
     * @return Always `true`.
     */
    @Suppress("EXTENSION_SHADOWED_BY_MEMBER")
    public operator fun Short.unaryPlus(): Boolean = add(this)

    /**
     * Appends this signed 32-bit [Int] as a [CborInteger] to the enclosing [CborArrayBuilder].
     *
     * Note: Kotlin's built-in member `Int.unaryPlus()` shadows prefix `+42` syntax on signed `Int` expressions;
     * prefer `+42u`, `+int(42)`, or `add(42)`.
     *
     * @return Always `true`.
     */
    @Suppress("EXTENSION_SHADOWED_BY_MEMBER")
    public operator fun Int.unaryPlus(): Boolean = add(this)

    /**
     * Appends this signed 64-bit [Long] as a [CborInteger] to the enclosing [CborArrayBuilder].
     *
     * Note: Kotlin's built-in member `Long.unaryPlus()` shadows prefix `+42L` syntax on signed `Long` expressions;
     * prefer `+42uL`, `+int(42L)`, or `add(42L)`.
     *
     * @return Always `true`.
     */
    @Suppress("EXTENSION_SHADOWED_BY_MEMBER")
    public operator fun Long.unaryPlus(): Boolean = add(this)

    /**
     * Appends this unsigned 8-bit [UByte] as a [CborInteger] to the enclosing [CborArrayBuilder].
     *
     * @return Always `true`.
     */
    @JvmSynthetic
    public operator fun UByte.unaryPlus(): Boolean = add(this)

    /**
     * Appends this unsigned 16-bit [UShort] as a [CborInteger] to the enclosing [CborArrayBuilder].
     *
     * @return Always `true`.
     */
    @JvmSynthetic
    public operator fun UShort.unaryPlus(): Boolean = add(this)

    /**
     * Appends this unsigned 32-bit [UInt] as a [CborInteger] to the enclosing [CborArrayBuilder].
     *
     * @return Always `true`.
     */
    @JvmSynthetic
    public operator fun UInt.unaryPlus(): Boolean = add(this)

    /**
     * Appends this unsigned 64-bit [ULong] as a [CborInteger] to the enclosing [CborArrayBuilder].
     *
     * @return Always `true`.
     */
    @JvmSynthetic
    public operator fun ULong.unaryPlus(): Boolean = add(this)

    /**
     * Appends this 32-bit [Float] as a [CborFloat] to the enclosing [CborArrayBuilder].
     *
     * Note: Kotlin's built-in member `Float.unaryPlus()` shadows prefix `+` syntax on `Float` expressions;
     * prefer `+float32(value)` or `add(value)`.
     *
     * @return Always `true`.
     */
    @Suppress("EXTENSION_SHADOWED_BY_MEMBER")
    public operator fun Float.unaryPlus(): Boolean = add(this)

    /**
     * Appends this 64-bit [Double] as a [CborFloat] to the enclosing [CborArrayBuilder].
     *
     * Note: Kotlin's built-in member `Double.unaryPlus()` shadows prefix `+` syntax on `Double` expressions;
     * prefer `+float(value)` or `add(value)`.
     *
     * @return Always `true`.
     */
    @Suppress("EXTENSION_SHADOWED_BY_MEMBER")
    public operator fun Double.unaryPlus(): Boolean = add(this)

    /**
     * Appends this [BigInteger] via [CborInteger.fromBigInteger] to the enclosing [CborArrayBuilder].
     *
     * @return Always `true`.
     */
    public operator fun BigInteger.unaryPlus(): Boolean = this@CborArrayBuilder.add(this)

    /**
     * Appends this [ByteArray] as a [CborByteString] to the enclosing [CborArrayBuilder].
     *
     * @return Always `true`.
     */
    public operator fun ByteArray.unaryPlus(): Boolean = add(this)

    /**
     * Appends this [Instant] as a CBOR Tag `0` RFC 3339 date/time [CborTextString] to the enclosing [CborArrayBuilder].
     *
     * @return Always `true`.
     * @throws CborException If this [Instant] cannot be formatted as an RFC 3339 timestamp.
     */
    @Throws(CborException::class)
    public operator fun Instant.unaryPlus(): Boolean = add(this)

    /**
     * Appends this [URI] as a CBOR Tag `32` URI [CborTextString] to the enclosing [CborArrayBuilder].
     *
     * @return Always `true`.
     * @throws CborException If this [URI] cannot be encoded as a CBOR URI.
     */
    @Throws(CborException::class)
    public operator fun URI.unaryPlus(): Boolean = add(this)

    /**
     * Appends this [CborRational] as a CBOR Tag `30` rational [CborArray] to the enclosing [CborArrayBuilder].
     *
     * @return Always `true`.
     * @throws CborException If encoding this [CborRational] fails.
     */
    @Throws(CborException::class)
    public operator fun CborRational.unaryPlus(): Boolean = add(this)

    @JvmSynthetic
    internal fun build(
        tag: CborTag?,
        chunked: Boolean,
    ): CborArray = CborArray(items = items, tag = tag, chunked = chunked)
}
