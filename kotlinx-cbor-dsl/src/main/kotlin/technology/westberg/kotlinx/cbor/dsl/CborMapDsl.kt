package technology.westberg.kotlinx.cbor.dsl

import technology.westberg.kotlinx.cbor.CanonicalSortOrder
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.canonical.CanonicalMapBuilder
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
 * Builds a canonical definite-length [CborMap] ordered by [CanonicalSortOrder.CORE_DETERMINISTIC].
 *
 * @param tag Optional enclosing [CborTag] chain applied to the map.
 * @param block Builder lambda that populates the map.
 * @return Constructed canonical [CborMap].
 * @throws CborException If any staged key, value, or tag cannot be canonicalized.
 */
@JvmOverloads
@Throws(CborException::class)
public fun cborMap(
    tag: CborTag? = null,
    block: CborMapBuilder.() -> Unit,
): CborMap = cborMap(canonical = true, tag = tag, chunked = false, block = block)

/**
 * Builds a [CborMap], disabling canonicalization automatically when [chunked] is `true`.
 *
 * @param tag Optional enclosing [CborTag] chain applied to the map.
 * @param chunked Whether to encode the map using indefinite-length CBOR framing (`true` disables canonicalization).
 * @param block Builder lambda that populates the map.
 * @return Constructed [CborMap].
 * @throws CborException If [chunked] is `false` and any staged key, value, or tag cannot be canonicalized.
 */
@Throws(CborException::class)
public fun cborMap(
    tag: CborTag? = null,
    chunked: Boolean,
    block: CborMapBuilder.() -> Unit,
): CborMap = cborMap(canonical = !chunked, tag = tag, chunked = chunked, block = block)

/**
 * Builds a [CborMap] with explicit [canonical] and [chunked] flags.
 *
 * @param canonical Whether to canonicalize entries and tags using [CanonicalSortOrder.CORE_DETERMINISTIC].
 * @param tag Optional enclosing [CborTag] chain applied to the map.
 * @param chunked Whether to encode the map using indefinite-length CBOR framing.
 * @param block Builder lambda that populates the map.
 * @return Constructed [CborMap].
 * @throws IllegalArgumentException If both [canonical] and [chunked] are `true`.
 * @throws CborException If [canonical] is `true` and any staged key, value, or tag cannot be canonicalized.
 */
@JvmOverloads
@Throws(CborException::class)
public fun cborMap(
    canonical: Boolean,
    tag: CborTag? = null,
    chunked: Boolean = false,
    block: CborMapBuilder.() -> Unit,
): CborMap {
    require(!(canonical && chunked)) {
        "Canonical CBOR maps cannot use indefinite-length (chunked) encoding"
    }
    val builder = CborMapBuilder(canonical = canonical, sortOrder = CanonicalSortOrder.CORE_DETERMINISTIC)
    builder.block()
    return builder.build(tag = tag, chunked = chunked)
}

/**
 * Builds a canonical definite-length [CborMap] ordered by [sortOrder].
 *
 * @param sortOrder Deterministic key sort order applied to map entries.
 * @param tag Optional enclosing [CborTag] chain applied to the map.
 * @param block Builder lambda that populates the map.
 * @return Constructed canonical [CborMap].
 * @throws CborException If any staged key, value, or tag cannot be canonicalized.
 */
@JvmOverloads
@Throws(CborException::class)
public fun cborMap(
    sortOrder: CanonicalSortOrder,
    tag: CborTag? = null,
    block: CborMapBuilder.() -> Unit,
): CborMap {
    val builder = CborMapBuilder(canonical = true, sortOrder = sortOrder)
    builder.block()
    return builder.build(tag = tag, chunked = false)
}

/**
 * Imperative `@CborDsl`-scoped builder for constructing a [CborMap] with canonical sorting or insertion-order preservation.
 *
 * Every mutator returns [Unit] and stages entries directly via `put`, `entry`, `putArray`, `putMap`, `putTag`,
 * `putNull`, `putUndefined`, indexed `this[key] = value` assignments, and `putUnsignedKey*` methods across
 * `String`, `Int`, `Long`, `UInt`, `ULong`, and [CborDataItem] keys.
 */
@CborDsl
public class CborMapBuilder private constructor(
    private val canonicalStager: CanonicalMapBuilder?,
    private val items: LinkedHashMap<CborDataItem, CborDataItem>?,
) {
    internal constructor(
        canonical: Boolean,
        sortOrder: CanonicalSortOrder,
    ) : this(
        canonicalStager = if (canonical) CanonicalMapBuilder(sortOrder) else null,
        items = if (canonical) null else LinkedHashMap(),
    )

    private fun stage(
        key: CborDataItem,
        value: CborDataItem,
    ) {
        if (canonicalStager != null) {
            canonicalStager.put(key, value)
        } else {
            items!![key] = value
        }
    }

    private fun booleanItem(
        value: Boolean,
        tag: CborTag?,
    ): CborSimpleValue =
        if (tag == null) {
            if (value) CborSimpleValue.TRUE else CborSimpleValue.FALSE
        } else {
            CborSimpleValue(value, tag)
        }

    private fun nullItem(tag: CborTag?): CborSimpleValue =
        if (tag == null) CborSimpleValue.NULL else CborSimpleValue(CborSimpleValueType.NULL, tag)

    private fun undefinedItem(tag: CborTag?): CborSimpleValue =
        if (tag == null) CborSimpleValue.UNDEFINED else CborSimpleValue(CborSimpleValueType.UNDEFINED, tag)

    private fun rationalItem(
        value: CborRational,
        tag: CborTag?,
    ): CborArray {
        val base = value.toDataItem()
        return if (tag == null) base else CborArray(items = base, tag = CborTag(CborTag.RATIONAL, tag))
    }

    /**
     * Stages a single key-value [entry] pair into this map builder.
     *
     * @param entry Pair of [CborDataItem] key and value.
     */
    public fun add(entry: Pair<CborDataItem, CborDataItem>) {
        stage(entry.first, entry.second)
    }

    /**
     * Stages all key-value pairs from [entries] into this map builder atomically when canonical.
     *
     * @param entries Sequence of key-value pairs to insert.
     */
    public fun putAll(entries: Iterable<Pair<CborDataItem, CborDataItem>>) {
        val materialized = entries as? Collection<Pair<CborDataItem, CborDataItem>> ?: entries.toList()
        if (canonicalStager != null) {
            canonicalStager.putAll(materialized)
        } else {
            val target = items!!
            for ((k, v) in materialized) {
                target[k] = v
            }
        }
    }

    /**
     * Stages all entries from [map] into this map builder atomically when canonical.
     *
     * @param map Source map of [CborDataItem] keys and values.
     */
    public fun putAll(map: Map<out CborDataItem, CborDataItem>) {
        if (canonicalStager != null) {
            canonicalStager.putAll(map)
        } else {
            items!!.putAll(map)
        }
    }

    // =========================================================================
    // CborDataItem keys: put / entry / set / putNull / putUndefined / putArray / putMap / putTag
    // =========================================================================

    /** Associates [CborDataItem] key [key] with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    public fun put(
        key: CborDataItem,
        value: CborDataItem?,
    ) {
        stage(key, value ?: CborSimpleValue.NULL)
    }

    /** Associates [CborDataItem] key [key] with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    public fun entry(
        key: CborDataItem,
        value: CborDataItem?,
    ): Unit = put(key, value)

    /** Associates [CborDataItem] key [key] with a value produced by [valueBlock] inside a pure [CborValueScope]. */
    public fun entry(
        key: CborDataItem,
        valueBlock: CborValueScope.() -> CborDataItem,
    ) {
        stage(key, cborValue(valueBlock))
    }

    /** Associates [CborDataItem] key [key] with [value] via indexed assignment syntax (mapping `null` to [CborSimpleValue.NULL]). */
    public operator fun set(
        key: CborDataItem,
        value: CborDataItem?,
    ) {
        stage(key, value ?: CborSimpleValue.NULL)
    }

    /** Associates [CborDataItem] key [key] with boolean value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Boolean,
        tag: CborTag? = null,
    ) {
        stage(key, booleanItem(value, tag))
    }

    /** Associates [CborDataItem] key [key] with boolean value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: CborDataItem,
        value: Boolean,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with boolean value [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Boolean,
    ) {
        stage(key, booleanItem(value, null))
    }

    /** Associates [CborDataItem] key [key] with signed 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Byte,
        tag: CborTag? = null,
    ) {
        stage(key, CborInteger(value, tag))
    }

    /** Associates [CborDataItem] key [key] with signed 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: CborDataItem,
        value: Byte,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with signed 8-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Byte,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [CborDataItem] key [key] with signed 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Short,
        tag: CborTag? = null,
    ) {
        stage(key, CborInteger(value, tag))
    }

    /** Associates [CborDataItem] key [key] with signed 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: CborDataItem,
        value: Short,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with signed 16-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Short,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [CborDataItem] key [key] with signed 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Int,
        tag: CborTag? = null,
    ) {
        stage(key, CborInteger(value, tag))
    }

    /** Associates [CborDataItem] key [key] with signed 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: CborDataItem,
        value: Int,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with signed 32-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Int,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [CborDataItem] key [key] with signed 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Long,
        tag: CborTag? = null,
    ) {
        stage(key, CborInteger(value, tag))
    }

    /** Associates [CborDataItem] key [key] with signed 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: CborDataItem,
        value: Long,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with signed 64-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Long,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [CborDataItem] key [key] with unsigned 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: CborDataItem,
        value: UByte,
        tag: CborTag? = null,
    ) {
        stage(key, CborInteger(value, tag))
    }

    /** Associates [CborDataItem] key [key] with unsigned 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: CborDataItem,
        value: UByte,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with unsigned 8-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: CborDataItem,
        value: UByte,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [CborDataItem] key [key] with unsigned 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: CborDataItem,
        value: UShort,
        tag: CborTag? = null,
    ) {
        stage(key, CborInteger(value, tag))
    }

    /** Associates [CborDataItem] key [key] with unsigned 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: CborDataItem,
        value: UShort,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with unsigned 16-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: CborDataItem,
        value: UShort,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [CborDataItem] key [key] with unsigned 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: CborDataItem,
        value: UInt,
        tag: CborTag? = null,
    ) {
        stage(key, CborInteger(value, tag))
    }

    /** Associates [CborDataItem] key [key] with unsigned 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: CborDataItem,
        value: UInt,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with unsigned 32-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: CborDataItem,
        value: UInt,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [CborDataItem] key [key] with unsigned 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: CborDataItem,
        value: ULong,
        tag: CborTag? = null,
    ) {
        stage(key, CborInteger(value, tag))
    }

    /** Associates [CborDataItem] key [key] with unsigned 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: CborDataItem,
        value: ULong,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with unsigned 64-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: CborDataItem,
        value: ULong,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [CborDataItem] key [key] with 32-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Float,
        tag: CborTag? = null,
    ) {
        stage(key, CborFloat(value, tag = tag))
    }

    /** Associates [CborDataItem] key [key] with 32-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: CborDataItem,
        value: Float,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with 32-bit floating-point value [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Float,
    ) {
        stage(key, CborFloat(value))
    }

    /** Associates [CborDataItem] key [key] with 64-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Double,
        tag: CborTag? = null,
    ) {
        stage(key, CborFloat(value, tag = tag))
    }

    /** Associates [CborDataItem] key [key] with 64-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: CborDataItem,
        value: Double,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with 64-bit floating-point value [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Double,
    ) {
        stage(key, CborFloat(value))
    }

    /** Associates [CborDataItem] key [key] with arbitrary-precision integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: BigInteger,
        tag: CborTag? = null,
    ) {
        stage(key, CborInteger.fromBigInteger(value, tag))
    }

    /** Associates [CborDataItem] key [key] with arbitrary-precision integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: CborDataItem,
        value: BigInteger,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with arbitrary-precision integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: BigInteger,
    ) {
        stage(key, CborInteger.fromBigInteger(value))
    }

    /** Associates [CborDataItem] key [key] with UTF-8 text value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: String,
        tag: CborTag? = null,
    ) {
        stage(key, CborTextString(value, tag))
    }

    /** Associates [CborDataItem] key [key] with UTF-8 text value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: CborDataItem,
        value: String,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with UTF-8 text value [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: String,
    ) {
        stage(key, CborTextString(value))
    }

    /** Associates [CborDataItem] key [key] with byte string value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: ByteArray,
        tag: CborTag? = null,
    ) {
        stage(key, CborByteString(value, tag))
    }

    /** Associates [CborDataItem] key [key] with byte string value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: CborDataItem,
        value: ByteArray,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with byte string value [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: ByteArray,
    ) {
        stage(key, CborByteString(value))
    }

    /** Associates [CborDataItem] key [key] with Tag `0` RFC 3339 timestamp value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: Instant,
        tag: CborTag? = null,
    ) {
        stage(key, CborDateTime.encodeStandardDateTime(value, enclosingTag = tag))
    }

    /** Associates [CborDataItem] key [key] with Tag `0` RFC 3339 timestamp value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: Instant,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with Tag `0` RFC 3339 timestamp value [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: CborDataItem,
        value: Instant,
    ) {
        stage(key, CborDateTime.encodeStandardDateTime(value))
    }

    /** Associates [CborDataItem] key [key] with Tag `32` URI value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: URI,
        tag: CborTag? = null,
    ) {
        stage(key, CborUri.encode(value, enclosingTag = tag))
    }

    /** Associates [CborDataItem] key [key] with Tag `32` URI value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: URI,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with Tag `32` URI value [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: CborDataItem,
        value: URI,
    ) {
        stage(key, CborUri.encode(value))
    }

    /** Associates [CborDataItem] key [key] with Tag `30` rational value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: CborRational,
        tag: CborTag? = null,
    ) {
        stage(key, rationalItem(value, tag))
    }

    /** Associates [CborDataItem] key [key] with Tag `30` rational value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: CborRational,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates [CborDataItem] key [key] with Tag `30` rational value [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: CborDataItem,
        value: CborRational,
    ) {
        stage(key, value.toDataItem())
    }

    /** Associates [CborDataItem] key [key] with CBOR `null` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putNull(
        key: CborDataItem,
        tag: CborTag? = null,
    ) {
        stage(key, nullItem(tag))
    }

    /** Associates [CborDataItem] key [key] with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUndefined(
        key: CborDataItem,
        tag: CborTag? = null,
    ) {
        stage(key, undefinedItem(tag))
    }

    /** Associates [CborDataItem] key [key] with a nested [CborArray] built by [block]. */
    @JvmOverloads
    public fun putArray(
        key: CborDataItem,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ) {
        stage(key, cborArray(tag = tag, chunked = chunked, block = block))
    }

    /** Associates [CborDataItem] key [key] with a nested canonical [CborMap] built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: CborDataItem,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(key, cborMap(tag = tag, block = block))
    }

    /** Associates [CborDataItem] key [key] with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @Throws(CborException::class)
    public fun putMap(
        key: CborDataItem,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(key, cborMap(tag = tag, chunked = chunked, block = block))
    }

    /** Associates [CborDataItem] key [key] with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: CborDataItem,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(key, cborMap(canonical = canonical, tag = tag, chunked = chunked, block = block))
    }

    /** Associates [CborDataItem] key [key] with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: CborDataItem,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(key, cborMap(sortOrder = sortOrder, tag = tag, block = block))
    }

    /** Associates [CborDataItem] key [key] with a tagged [CborDataItem] built by [block] under non-negative [tagNumber]. */
    public fun putTag(
        key: CborDataItem,
        tagNumber: Long,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        stage(key, cborTagged(tagNumber, block))
    }

    /** Associates [CborDataItem] key [key] with a tagged [CborDataItem] built by [block] under unsigned 64-bit [tagNumber]. */
    @JvmSynthetic
    public fun putTag(
        key: CborDataItem,
        tagNumber: ULong,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        stage(key, cborTagged(tagNumber, block))
    }

    // =========================================================================
    // String keys: put / entry / set / putNull / putUndefined / putArray / putMap / putTag
    // =========================================================================

    /** Associates UTF-8 text key [key] with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    public fun put(
        key: String,
        value: CborDataItem?,
    ) {
        stage(CborTextString(key), value ?: CborSimpleValue.NULL)
    }

    /** Associates UTF-8 text key [key] with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    public fun entry(
        key: String,
        value: CborDataItem?,
    ): Unit = put(key, value)

    /** Associates UTF-8 text key [key] with a value produced by [valueBlock] inside a pure [CborValueScope]. */
    public fun entry(
        key: String,
        valueBlock: CborValueScope.() -> CborDataItem,
    ) {
        stage(CborTextString(key), cborValue(valueBlock))
    }

    /** Associates UTF-8 text key [key] with [value] via indexed assignment syntax (mapping `null` to [CborSimpleValue.NULL]). */
    public operator fun set(
        key: String,
        value: CborDataItem?,
    ) {
        stage(CborTextString(key), value ?: CborSimpleValue.NULL)
    }

    /** Associates UTF-8 text key [key] with boolean value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Boolean,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), booleanItem(value, tag))
    }

    /** Associates UTF-8 text key [key] with boolean value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: String,
        value: Boolean,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with boolean value [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Boolean,
    ) {
        stage(CborTextString(key), booleanItem(value, null))
    }

    /** Associates UTF-8 text key [key] with signed 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Byte,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborInteger(value, tag))
    }

    /** Associates UTF-8 text key [key] with signed 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: String,
        value: Byte,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with signed 8-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Byte,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates UTF-8 text key [key] with signed 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Short,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborInteger(value, tag))
    }

    /** Associates UTF-8 text key [key] with signed 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: String,
        value: Short,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with signed 16-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Short,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates UTF-8 text key [key] with signed 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Int,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborInteger(value, tag))
    }

    /** Associates UTF-8 text key [key] with signed 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: String,
        value: Int,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with signed 32-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Int,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates UTF-8 text key [key] with signed 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Long,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborInteger(value, tag))
    }

    /** Associates UTF-8 text key [key] with signed 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: String,
        value: Long,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with signed 64-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Long,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates UTF-8 text key [key] with unsigned 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: String,
        value: UByte,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborInteger(value, tag))
    }

    /** Associates UTF-8 text key [key] with unsigned 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: String,
        value: UByte,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with unsigned 8-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: String,
        value: UByte,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates UTF-8 text key [key] with unsigned 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: String,
        value: UShort,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborInteger(value, tag))
    }

    /** Associates UTF-8 text key [key] with unsigned 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: String,
        value: UShort,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with unsigned 16-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: String,
        value: UShort,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates UTF-8 text key [key] with unsigned 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: String,
        value: UInt,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborInteger(value, tag))
    }

    /** Associates UTF-8 text key [key] with unsigned 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: String,
        value: UInt,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with unsigned 32-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: String,
        value: UInt,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates UTF-8 text key [key] with unsigned 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: String,
        value: ULong,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborInteger(value, tag))
    }

    /** Associates UTF-8 text key [key] with unsigned 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: String,
        value: ULong,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with unsigned 64-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: String,
        value: ULong,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates UTF-8 text key [key] with 32-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Float,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborFloat(value, tag = tag))
    }

    /** Associates UTF-8 text key [key] with 32-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: String,
        value: Float,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with 32-bit floating-point value [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Float,
    ) {
        stage(CborTextString(key), CborFloat(value))
    }

    /** Associates UTF-8 text key [key] with 64-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Double,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborFloat(value, tag = tag))
    }

    /** Associates UTF-8 text key [key] with 64-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: String,
        value: Double,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with 64-bit floating-point value [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Double,
    ) {
        stage(CborTextString(key), CborFloat(value))
    }

    /** Associates UTF-8 text key [key] with arbitrary-precision integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: BigInteger,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborInteger.fromBigInteger(value, tag))
    }

    /** Associates UTF-8 text key [key] with arbitrary-precision integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: String,
        value: BigInteger,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with arbitrary-precision integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: BigInteger,
    ) {
        stage(CborTextString(key), CborInteger.fromBigInteger(value))
    }

    /** Associates UTF-8 text key [key] with UTF-8 text value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: String,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborTextString(value, tag))
    }

    /** Associates UTF-8 text key [key] with UTF-8 text value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: String,
        value: String,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with UTF-8 text value [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: String,
    ) {
        stage(CborTextString(key), CborTextString(value))
    }

    /** Associates UTF-8 text key [key] with byte string value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: ByteArray,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborByteString(value, tag))
    }

    /** Associates UTF-8 text key [key] with byte string value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: String,
        value: ByteArray,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with byte string value [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: ByteArray,
    ) {
        stage(CborTextString(key), CborByteString(value))
    }

    /** Associates UTF-8 text key [key] with Tag `0` RFC 3339 timestamp value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: Instant,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborDateTime.encodeStandardDateTime(value, enclosingTag = tag))
    }

    /** Associates UTF-8 text key [key] with Tag `0` RFC 3339 timestamp value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Instant,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with Tag `0` RFC 3339 timestamp value [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: String,
        value: Instant,
    ) {
        stage(CborTextString(key), CborDateTime.encodeStandardDateTime(value))
    }

    /** Associates UTF-8 text key [key] with Tag `32` URI value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: URI,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), CborUri.encode(value, enclosingTag = tag))
    }

    /** Associates UTF-8 text key [key] with Tag `32` URI value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: URI,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with Tag `32` URI value [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: String,
        value: URI,
    ) {
        stage(CborTextString(key), CborUri.encode(value))
    }

    /** Associates UTF-8 text key [key] with Tag `30` rational value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: CborRational,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), rationalItem(value, tag))
    }

    /** Associates UTF-8 text key [key] with Tag `30` rational value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: CborRational,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates UTF-8 text key [key] with Tag `30` rational value [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: String,
        value: CborRational,
    ) {
        stage(CborTextString(key), value.toDataItem())
    }

    /** Associates UTF-8 text key [key] with CBOR `null` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putNull(
        key: String,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), nullItem(tag))
    }

    /** Associates UTF-8 text key [key] with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUndefined(
        key: String,
        tag: CborTag? = null,
    ) {
        stage(CborTextString(key), undefinedItem(tag))
    }

    /** Associates UTF-8 text key [key] with a nested [CborArray] built by [block]. */
    @JvmOverloads
    public fun putArray(
        key: String,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ) {
        stage(CborTextString(key), cborArray(tag = tag, chunked = chunked, block = block))
    }

    /** Associates UTF-8 text key [key] with a nested canonical [CborMap] built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: String,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborTextString(key), cborMap(tag = tag, block = block))
    }

    /** Associates UTF-8 text key [key] with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @Throws(CborException::class)
    public fun putMap(
        key: String,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborTextString(key), cborMap(tag = tag, chunked = chunked, block = block))
    }

    /** Associates UTF-8 text key [key] with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: String,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborTextString(key), cborMap(canonical = canonical, tag = tag, chunked = chunked, block = block))
    }

    /** Associates UTF-8 text key [key] with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: String,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborTextString(key), cborMap(sortOrder = sortOrder, tag = tag, block = block))
    }

    /** Associates UTF-8 text key [key] with a tagged [CborDataItem] built by [block] under non-negative [tagNumber]. */
    public fun putTag(
        key: String,
        tagNumber: Long,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        stage(CborTextString(key), cborTagged(tagNumber, block))
    }

    /** Associates UTF-8 text key [key] with a tagged [CborDataItem] built by [block] under unsigned 64-bit [tagNumber]. */
    @JvmSynthetic
    public fun putTag(
        key: String,
        tagNumber: ULong,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        stage(CborTextString(key), cborTagged(tagNumber, block))
    }

    // =========================================================================
    // Int keys: put / entry / set / putNull / putUndefined / putArray / putMap / putTag
    // =========================================================================

    /** Associates signed 32-bit integer key [key] with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    public fun put(
        key: Int,
        value: CborDataItem?,
    ) {
        stage(CborInteger(key), value ?: CborSimpleValue.NULL)
    }

    /** Associates signed 32-bit integer key [key] with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    public fun entry(
        key: Int,
        value: CborDataItem?,
    ): Unit = put(key, value)

    /** Associates signed 32-bit integer key [key] with a value produced by [valueBlock] inside a pure [CborValueScope]. */
    public fun entry(
        key: Int,
        valueBlock: CborValueScope.() -> CborDataItem,
    ) {
        stage(CborInteger(key), cborValue(valueBlock))
    }

    /** Associates signed 32-bit integer key [key] with [value] via indexed assignment syntax (mapping `null` to [CborSimpleValue.NULL]). */
    public operator fun set(
        key: Int,
        value: CborDataItem?,
    ) {
        stage(CborInteger(key), value ?: CborSimpleValue.NULL)
    }

    /** Associates signed 32-bit integer key [key] with boolean value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Boolean,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), booleanItem(value, tag))
    }

    /** Associates signed 32-bit integer key [key] with boolean value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Int,
        value: Boolean,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with boolean value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Boolean,
    ) {
        stage(CborInteger(key), booleanItem(value, null))
    }

    /** Associates signed 32-bit integer key [key] with signed 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Byte,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 32-bit integer key [key] with signed 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Int,
        value: Byte,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with signed 8-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Byte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer key [key] with signed 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Short,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 32-bit integer key [key] with signed 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Int,
        value: Short,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with signed 16-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Short,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer key [key] with signed 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Int,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 32-bit integer key [key] with signed 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Int,
        value: Int,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with signed 32-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Int,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer key [key] with signed 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Long,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 32-bit integer key [key] with signed 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Int,
        value: Long,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with signed 64-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Long,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer key [key] with unsigned 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Int,
        value: UByte,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 32-bit integer key [key] with unsigned 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: Int,
        value: UByte,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with unsigned 8-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Int,
        value: UByte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer key [key] with unsigned 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Int,
        value: UShort,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 32-bit integer key [key] with unsigned 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: Int,
        value: UShort,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with unsigned 16-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Int,
        value: UShort,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer key [key] with unsigned 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Int,
        value: UInt,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 32-bit integer key [key] with unsigned 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: Int,
        value: UInt,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with unsigned 32-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Int,
        value: UInt,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer key [key] with unsigned 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Int,
        value: ULong,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 32-bit integer key [key] with unsigned 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: Int,
        value: ULong,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with unsigned 64-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Int,
        value: ULong,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer key [key] with 32-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Float,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborFloat(value, tag = tag))
    }

    /** Associates signed 32-bit integer key [key] with 32-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Int,
        value: Float,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with 32-bit floating-point value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Float,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates signed 32-bit integer key [key] with 64-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Double,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborFloat(value, tag = tag))
    }

    /** Associates signed 32-bit integer key [key] with 64-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Int,
        value: Double,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with 64-bit floating-point value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Double,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates signed 32-bit integer key [key] with arbitrary-precision integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: BigInteger,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger.fromBigInteger(value, tag))
    }

    /** Associates signed 32-bit integer key [key] with arbitrary-precision integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Int,
        value: BigInteger,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with arbitrary-precision integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: BigInteger,
    ) {
        stage(CborInteger(key), CborInteger.fromBigInteger(value))
    }

    /** Associates signed 32-bit integer key [key] with UTF-8 text value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: String,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborTextString(value, tag))
    }

    /** Associates signed 32-bit integer key [key] with UTF-8 text value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Int,
        value: String,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with UTF-8 text value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: String,
    ) {
        stage(CborInteger(key), CborTextString(value))
    }

    /** Associates signed 32-bit integer key [key] with byte string value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: ByteArray,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborByteString(value, tag))
    }

    /** Associates signed 32-bit integer key [key] with byte string value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Int,
        value: ByteArray,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with byte string value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: ByteArray,
    ) {
        stage(CborInteger(key), CborByteString(value))
    }

    /** Associates signed 32-bit integer key [key] with Tag `0` RFC 3339 timestamp value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: Instant,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborDateTime.encodeStandardDateTime(value, enclosingTag = tag))
    }

    /** Associates signed 32-bit integer key [key] with Tag `0` RFC 3339 timestamp value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: Instant,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with Tag `0` RFC 3339 timestamp value [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: Int,
        value: Instant,
    ) {
        stage(CborInteger(key), CborDateTime.encodeStandardDateTime(value))
    }

    /** Associates signed 32-bit integer key [key] with Tag `32` URI value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: URI,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborUri.encode(value, enclosingTag = tag))
    }

    /** Associates signed 32-bit integer key [key] with Tag `32` URI value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: URI,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with Tag `32` URI value [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: Int,
        value: URI,
    ) {
        stage(CborInteger(key), CborUri.encode(value))
    }

    /** Associates signed 32-bit integer key [key] with Tag `30` rational value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: CborRational,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), rationalItem(value, tag))
    }

    /** Associates signed 32-bit integer key [key] with Tag `30` rational value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: CborRational,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 32-bit integer key [key] with Tag `30` rational value [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: Int,
        value: CborRational,
    ) {
        stage(CborInteger(key), value.toDataItem())
    }

    /** Associates signed 32-bit integer key [key] with CBOR `null` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putNull(
        key: Int,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), nullItem(tag))
    }

    /** Associates signed 32-bit integer key [key] with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUndefined(
        key: Int,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), undefinedItem(tag))
    }

    /** Associates signed 32-bit integer key [key] with a nested [CborArray] built by [block]. */
    @JvmOverloads
    public fun putArray(
        key: Int,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborArray(tag = tag, chunked = chunked, block = block))
    }

    /** Associates signed 32-bit integer key [key] with a nested canonical [CborMap] built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Int,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(tag = tag, block = block))
    }

    /** Associates signed 32-bit integer key [key] with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @Throws(CborException::class)
    public fun putMap(
        key: Int,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(tag = tag, chunked = chunked, block = block))
    }

    /** Associates signed 32-bit integer key [key] with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Int,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(canonical = canonical, tag = tag, chunked = chunked, block = block))
    }

    /** Associates signed 32-bit integer key [key] with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Int,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(sortOrder = sortOrder, tag = tag, block = block))
    }

    /** Associates signed 32-bit integer key [key] with a tagged [CborDataItem] built by [block] under non-negative [tagNumber]. */
    public fun putTag(
        key: Int,
        tagNumber: Long,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        stage(CborInteger(key), cborTagged(tagNumber, block))
    }

    /** Associates signed 32-bit integer key [key] with a tagged [CborDataItem] built by [block] under unsigned 64-bit [tagNumber]. */
    @JvmSynthetic
    public fun putTag(
        key: Int,
        tagNumber: ULong,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        stage(CborInteger(key), cborTagged(tagNumber, block))
    }

    // =========================================================================
    // Long keys: put / entry / set / putNull / putUndefined / putArray / putMap / putTag
    // =========================================================================

    /** Associates signed 64-bit integer key [key] with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    public fun put(
        key: Long,
        value: CborDataItem?,
    ) {
        stage(CborInteger(key), value ?: CborSimpleValue.NULL)
    }

    /** Associates signed 64-bit integer key [key] with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    public fun entry(
        key: Long,
        value: CborDataItem?,
    ): Unit = put(key, value)

    /** Associates signed 64-bit integer key [key] with a value produced by [valueBlock] inside a pure [CborValueScope]. */
    public fun entry(
        key: Long,
        valueBlock: CborValueScope.() -> CborDataItem,
    ) {
        stage(CborInteger(key), cborValue(valueBlock))
    }

    /** Associates signed 64-bit integer key [key] with [value] via indexed assignment syntax (mapping `null` to [CborSimpleValue.NULL]). */
    public operator fun set(
        key: Long,
        value: CborDataItem?,
    ) {
        stage(CborInteger(key), value ?: CborSimpleValue.NULL)
    }

    /** Associates signed 64-bit integer key [key] with boolean value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Boolean,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), booleanItem(value, tag))
    }

    /** Associates signed 64-bit integer key [key] with boolean value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Long,
        value: Boolean,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with boolean value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Boolean,
    ) {
        stage(CborInteger(key), booleanItem(value, null))
    }

    /** Associates signed 64-bit integer key [key] with signed 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Byte,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 64-bit integer key [key] with signed 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Long,
        value: Byte,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with signed 8-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Byte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer key [key] with signed 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Short,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 64-bit integer key [key] with signed 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Long,
        value: Short,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with signed 16-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Short,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer key [key] with signed 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Int,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 64-bit integer key [key] with signed 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Long,
        value: Int,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with signed 32-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Int,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer key [key] with signed 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Long,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 64-bit integer key [key] with signed 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Long,
        value: Long,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with signed 64-bit integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Long,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer key [key] with unsigned 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Long,
        value: UByte,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 64-bit integer key [key] with unsigned 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: Long,
        value: UByte,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with unsigned 8-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Long,
        value: UByte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer key [key] with unsigned 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Long,
        value: UShort,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 64-bit integer key [key] with unsigned 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: Long,
        value: UShort,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with unsigned 16-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Long,
        value: UShort,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer key [key] with unsigned 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Long,
        value: UInt,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 64-bit integer key [key] with unsigned 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: Long,
        value: UInt,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with unsigned 32-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Long,
        value: UInt,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer key [key] with unsigned 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Long,
        value: ULong,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates signed 64-bit integer key [key] with unsigned 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: Long,
        value: ULong,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with unsigned 64-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Long,
        value: ULong,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer key [key] with 32-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Float,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborFloat(value, tag = tag))
    }

    /** Associates signed 64-bit integer key [key] with 32-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Long,
        value: Float,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with 32-bit floating-point value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Float,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates signed 64-bit integer key [key] with 64-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Double,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborFloat(value, tag = tag))
    }

    /** Associates signed 64-bit integer key [key] with 64-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Long,
        value: Double,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with 64-bit floating-point value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Double,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates signed 64-bit integer key [key] with arbitrary-precision integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: BigInteger,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger.fromBigInteger(value, tag))
    }

    /** Associates signed 64-bit integer key [key] with arbitrary-precision integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Long,
        value: BigInteger,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with arbitrary-precision integer value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: BigInteger,
    ) {
        stage(CborInteger(key), CborInteger.fromBigInteger(value))
    }

    /** Associates signed 64-bit integer key [key] with UTF-8 text value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: String,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborTextString(value, tag))
    }

    /** Associates signed 64-bit integer key [key] with UTF-8 text value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Long,
        value: String,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with UTF-8 text value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: String,
    ) {
        stage(CborInteger(key), CborTextString(value))
    }

    /** Associates signed 64-bit integer key [key] with byte string value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: ByteArray,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborByteString(value, tag))
    }

    /** Associates signed 64-bit integer key [key] with byte string value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun entry(
        key: Long,
        value: ByteArray,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with byte string value [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: ByteArray,
    ) {
        stage(CborInteger(key), CborByteString(value))
    }

    /** Associates signed 64-bit integer key [key] with Tag `0` RFC 3339 timestamp value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: Instant,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborDateTime.encodeStandardDateTime(value, enclosingTag = tag))
    }

    /** Associates signed 64-bit integer key [key] with Tag `0` RFC 3339 timestamp value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: Instant,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with Tag `0` RFC 3339 timestamp value [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: Long,
        value: Instant,
    ) {
        stage(CborInteger(key), CborDateTime.encodeStandardDateTime(value))
    }

    /** Associates signed 64-bit integer key [key] with Tag `32` URI value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: URI,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborUri.encode(value, enclosingTag = tag))
    }

    /** Associates signed 64-bit integer key [key] with Tag `32` URI value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: URI,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with Tag `32` URI value [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: Long,
        value: URI,
    ) {
        stage(CborInteger(key), CborUri.encode(value))
    }

    /** Associates signed 64-bit integer key [key] with Tag `30` rational value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: CborRational,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), rationalItem(value, tag))
    }

    /** Associates signed 64-bit integer key [key] with Tag `30` rational value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: CborRational,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates signed 64-bit integer key [key] with Tag `30` rational value [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: Long,
        value: CborRational,
    ) {
        stage(CborInteger(key), value.toDataItem())
    }

    /** Associates signed 64-bit integer key [key] with CBOR `null` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putNull(
        key: Long,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), nullItem(tag))
    }

    /** Associates signed 64-bit integer key [key] with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUndefined(
        key: Long,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), undefinedItem(tag))
    }

    /** Associates signed 64-bit integer key [key] with a nested [CborArray] built by [block]. */
    @JvmOverloads
    public fun putArray(
        key: Long,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborArray(tag = tag, chunked = chunked, block = block))
    }

    /** Associates signed 64-bit integer key [key] with a nested canonical [CborMap] built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Long,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(tag = tag, block = block))
    }

    /** Associates signed 64-bit integer key [key] with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @Throws(CborException::class)
    public fun putMap(
        key: Long,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(tag = tag, chunked = chunked, block = block))
    }

    /** Associates signed 64-bit integer key [key] with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Long,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(canonical = canonical, tag = tag, chunked = chunked, block = block))
    }

    /** Associates signed 64-bit integer key [key] with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Long,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(sortOrder = sortOrder, tag = tag, block = block))
    }

    /** Associates signed 64-bit integer key [key] with a tagged [CborDataItem] built by [block] under non-negative [tagNumber]. */
    public fun putTag(
        key: Long,
        tagNumber: Long,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        stage(CborInteger(key), cborTagged(tagNumber, block))
    }

    /** Associates signed 64-bit integer key [key] with a tagged [CborDataItem] built by [block] under unsigned 64-bit [tagNumber]. */
    @JvmSynthetic
    public fun putTag(
        key: Long,
        tagNumber: ULong,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        stage(CborInteger(key), cborTagged(tagNumber, block))
    }

    // =========================================================================
    // UInt keys: put / entry / set / putNull / putUndefined / putArray / putMap / putTag
    // =========================================================================

    /** Associates unsigned 32-bit integer key [key] with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: CborDataItem?,
    ) {
        stage(CborInteger(key), value ?: CborSimpleValue.NULL)
    }

    /** Associates unsigned 32-bit integer key [key] with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: CborDataItem?,
    ): Unit = put(key, value)

    /** Associates unsigned 32-bit integer key [key] with a value produced by [valueBlock] inside a pure [CborValueScope]. */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        valueBlock: CborValueScope.() -> CborDataItem,
    ) {
        stage(CborInteger(key), cborValue(valueBlock))
    }

    /** Associates unsigned 32-bit integer key [key] with [value] via indexed assignment syntax (mapping `null` to [CborSimpleValue.NULL]). */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: CborDataItem?,
    ) {
        stage(CborInteger(key), value ?: CborSimpleValue.NULL)
    }

    /** Associates unsigned 32-bit integer key [key] with boolean value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Boolean,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), booleanItem(value, tag))
    }

    /** Associates unsigned 32-bit integer key [key] with boolean value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: Boolean,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with boolean value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Boolean,
    ) {
        stage(CborInteger(key), booleanItem(value, null))
    }

    /** Associates unsigned 32-bit integer key [key] with signed 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Byte,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 32-bit integer key [key] with signed 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: Byte,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with signed 8-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Byte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer key [key] with signed 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Short,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 32-bit integer key [key] with signed 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: Short,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with signed 16-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Short,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer key [key] with signed 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Int,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 32-bit integer key [key] with signed 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: Int,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with signed 32-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Int,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer key [key] with signed 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Long,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 32-bit integer key [key] with signed 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: Long,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with signed 64-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Long,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer key [key] with unsigned 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: UByte,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 32-bit integer key [key] with unsigned 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: UByte,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with unsigned 8-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: UByte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer key [key] with unsigned 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: UShort,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 32-bit integer key [key] with unsigned 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: UShort,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with unsigned 16-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: UShort,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer key [key] with unsigned 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: UInt,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 32-bit integer key [key] with unsigned 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: UInt,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with unsigned 32-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: UInt,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer key [key] with unsigned 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: ULong,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 32-bit integer key [key] with unsigned 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: ULong,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with unsigned 64-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: ULong,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer key [key] with 32-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Float,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborFloat(value, tag = tag))
    }

    /** Associates unsigned 32-bit integer key [key] with 32-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: Float,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with 32-bit floating-point value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Float,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates unsigned 32-bit integer key [key] with 64-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Double,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborFloat(value, tag = tag))
    }

    /** Associates unsigned 32-bit integer key [key] with 64-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: Double,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with 64-bit floating-point value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Double,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates unsigned 32-bit integer key [key] with arbitrary-precision integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: BigInteger,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger.fromBigInteger(value, tag))
    }

    /** Associates unsigned 32-bit integer key [key] with arbitrary-precision integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: BigInteger,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with arbitrary-precision integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: BigInteger,
    ) {
        stage(CborInteger(key), CborInteger.fromBigInteger(value))
    }

    /** Associates unsigned 32-bit integer key [key] with UTF-8 text value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: String,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborTextString(value, tag))
    }

    /** Associates unsigned 32-bit integer key [key] with UTF-8 text value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: String,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with UTF-8 text value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: String,
    ) {
        stage(CborInteger(key), CborTextString(value))
    }

    /** Associates unsigned 32-bit integer key [key] with byte string value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: ByteArray,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborByteString(value, tag))
    }

    /** Associates unsigned 32-bit integer key [key] with byte string value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: UInt,
        value: ByteArray,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with byte string value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: ByteArray,
    ) {
        stage(CborInteger(key), CborByteString(value))
    }

    /** Associates unsigned 32-bit integer key [key] with Tag `0` RFC 3339 timestamp value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: Instant,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborDateTime.encodeStandardDateTime(value, enclosingTag = tag))
    }

    /** Associates unsigned 32-bit integer key [key] with Tag `0` RFC 3339 timestamp value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: Instant,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with Tag `0` RFC 3339 timestamp value [value] via indexed assignment syntax. */
    @JvmSynthetic
    @Throws(CborException::class)
    public operator fun set(
        key: UInt,
        value: Instant,
    ) {
        stage(CborInteger(key), CborDateTime.encodeStandardDateTime(value))
    }

    /** Associates unsigned 32-bit integer key [key] with Tag `32` URI value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: URI,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborUri.encode(value, enclosingTag = tag))
    }

    /** Associates unsigned 32-bit integer key [key] with Tag `32` URI value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: URI,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with Tag `32` URI value [value] via indexed assignment syntax. */
    @JvmSynthetic
    @Throws(CborException::class)
    public operator fun set(
        key: UInt,
        value: URI,
    ) {
        stage(CborInteger(key), CborUri.encode(value))
    }

    /** Associates unsigned 32-bit integer key [key] with Tag `30` rational value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: CborRational,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), rationalItem(value, tag))
    }

    /** Associates unsigned 32-bit integer key [key] with Tag `30` rational value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: CborRational,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 32-bit integer key [key] with Tag `30` rational value [value] via indexed assignment syntax. */
    @JvmSynthetic
    @Throws(CborException::class)
    public operator fun set(
        key: UInt,
        value: CborRational,
    ) {
        stage(CborInteger(key), value.toDataItem())
    }

    /** Associates unsigned 32-bit integer key [key] with CBOR `null` (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun putNull(
        key: UInt,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), nullItem(tag))
    }

    /** Associates unsigned 32-bit integer key [key] with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun putUndefined(
        key: UInt,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), undefinedItem(tag))
    }

    /** Associates unsigned 32-bit integer key [key] with a nested [CborArray] built by [block]. */
    @JvmSynthetic
    public fun putArray(
        key: UInt,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborArray(tag = tag, chunked = chunked, block = block))
    }

    /** Associates unsigned 32-bit integer key [key] with a nested canonical [CborMap] built by [block]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: UInt,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(tag = tag, block = block))
    }

    /** Associates unsigned 32-bit integer key [key] with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: UInt,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(tag = tag, chunked = chunked, block = block))
    }

    /** Associates unsigned 32-bit integer key [key] with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: UInt,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(canonical = canonical, tag = tag, chunked = chunked, block = block))
    }

    /** Associates unsigned 32-bit integer key [key] with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: UInt,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(sortOrder = sortOrder, tag = tag, block = block))
    }

    /** Associates unsigned 32-bit integer key [key] with a tagged [CborDataItem] built by [block] under non-negative [tagNumber]. */
    @JvmSynthetic
    public fun putTag(
        key: UInt,
        tagNumber: Long,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        stage(CborInteger(key), cborTagged(tagNumber, block))
    }

    /** Associates unsigned 32-bit integer key [key] with a tagged [CborDataItem] built by [block] under unsigned 64-bit [tagNumber]. */
    @JvmSynthetic
    public fun putTag(
        key: UInt,
        tagNumber: ULong,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        stage(CborInteger(key), cborTagged(tagNumber, block))
    }

    // =========================================================================
    // ULong keys: put / entry / set / putNull / putUndefined / putArray / putMap / putTag
    // =========================================================================

    /** Associates unsigned 64-bit integer key [key] with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: CborDataItem?,
    ) {
        stage(CborInteger(key), value ?: CborSimpleValue.NULL)
    }

    /** Associates unsigned 64-bit integer key [key] with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: CborDataItem?,
    ): Unit = put(key, value)

    /** Associates unsigned 64-bit integer key [key] with a value produced by [valueBlock] inside a pure [CborValueScope]. */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        valueBlock: CborValueScope.() -> CborDataItem,
    ) {
        stage(CborInteger(key), cborValue(valueBlock))
    }

    /** Associates unsigned 64-bit integer key [key] with [value] via indexed assignment syntax (mapping `null` to [CborSimpleValue.NULL]). */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: CborDataItem?,
    ) {
        stage(CborInteger(key), value ?: CborSimpleValue.NULL)
    }

    /** Associates unsigned 64-bit integer key [key] with boolean value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Boolean,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), booleanItem(value, tag))
    }

    /** Associates unsigned 64-bit integer key [key] with boolean value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: Boolean,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with boolean value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Boolean,
    ) {
        stage(CborInteger(key), booleanItem(value, null))
    }

    /** Associates unsigned 64-bit integer key [key] with signed 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Byte,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 64-bit integer key [key] with signed 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: Byte,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with signed 8-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Byte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer key [key] with signed 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Short,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 64-bit integer key [key] with signed 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: Short,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with signed 16-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Short,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer key [key] with signed 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Int,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 64-bit integer key [key] with signed 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: Int,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with signed 32-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Int,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer key [key] with signed 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Long,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 64-bit integer key [key] with signed 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: Long,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with signed 64-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Long,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer key [key] with unsigned 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: UByte,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 64-bit integer key [key] with unsigned 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: UByte,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with unsigned 8-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: UByte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer key [key] with unsigned 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: UShort,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 64-bit integer key [key] with unsigned 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: UShort,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with unsigned 16-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: UShort,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer key [key] with unsigned 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: UInt,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 64-bit integer key [key] with unsigned 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: UInt,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with unsigned 32-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: UInt,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer key [key] with unsigned 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: ULong,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger(value, tag))
    }

    /** Associates unsigned 64-bit integer key [key] with unsigned 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: ULong,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with unsigned 64-bit integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: ULong,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer key [key] with 32-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Float,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborFloat(value, tag = tag))
    }

    /** Associates unsigned 64-bit integer key [key] with 32-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: Float,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with 32-bit floating-point value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Float,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates unsigned 64-bit integer key [key] with 64-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Double,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborFloat(value, tag = tag))
    }

    /** Associates unsigned 64-bit integer key [key] with 64-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: Double,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with 64-bit floating-point value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Double,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates unsigned 64-bit integer key [key] with arbitrary-precision integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: BigInteger,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborInteger.fromBigInteger(value, tag))
    }

    /** Associates unsigned 64-bit integer key [key] with arbitrary-precision integer value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: BigInteger,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with arbitrary-precision integer value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: BigInteger,
    ) {
        stage(CborInteger(key), CborInteger.fromBigInteger(value))
    }

    /** Associates unsigned 64-bit integer key [key] with UTF-8 text value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: String,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborTextString(value, tag))
    }

    /** Associates unsigned 64-bit integer key [key] with UTF-8 text value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: String,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with UTF-8 text value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: String,
    ) {
        stage(CborInteger(key), CborTextString(value))
    }

    /** Associates unsigned 64-bit integer key [key] with byte string value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: ByteArray,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborByteString(value, tag))
    }

    /** Associates unsigned 64-bit integer key [key] with byte string value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun entry(
        key: ULong,
        value: ByteArray,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with byte string value [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: ByteArray,
    ) {
        stage(CborInteger(key), CborByteString(value))
    }

    /** Associates unsigned 64-bit integer key [key] with Tag `0` RFC 3339 timestamp value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: Instant,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborDateTime.encodeStandardDateTime(value, enclosingTag = tag))
    }

    /** Associates unsigned 64-bit integer key [key] with Tag `0` RFC 3339 timestamp value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: Instant,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with Tag `0` RFC 3339 timestamp value [value] via indexed assignment syntax. */
    @JvmSynthetic
    @Throws(CborException::class)
    public operator fun set(
        key: ULong,
        value: Instant,
    ) {
        stage(CborInteger(key), CborDateTime.encodeStandardDateTime(value))
    }

    /** Associates unsigned 64-bit integer key [key] with Tag `32` URI value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: URI,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), CborUri.encode(value, enclosingTag = tag))
    }

    /** Associates unsigned 64-bit integer key [key] with Tag `32` URI value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: URI,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with Tag `32` URI value [value] via indexed assignment syntax. */
    @JvmSynthetic
    @Throws(CborException::class)
    public operator fun set(
        key: ULong,
        value: URI,
    ) {
        stage(CborInteger(key), CborUri.encode(value))
    }

    /** Associates unsigned 64-bit integer key [key] with Tag `30` rational value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: CborRational,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), rationalItem(value, tag))
    }

    /** Associates unsigned 64-bit integer key [key] with Tag `30` rational value [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: CborRational,
        tag: CborTag? = null,
    ): Unit = put(key, value, tag)

    /** Associates unsigned 64-bit integer key [key] with Tag `30` rational value [value] via indexed assignment syntax. */
    @JvmSynthetic
    @Throws(CborException::class)
    public operator fun set(
        key: ULong,
        value: CborRational,
    ) {
        stage(CborInteger(key), value.toDataItem())
    }

    /** Associates unsigned 64-bit integer key [key] with CBOR `null` (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun putNull(
        key: ULong,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), nullItem(tag))
    }

    /** Associates unsigned 64-bit integer key [key] with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun putUndefined(
        key: ULong,
        tag: CborTag? = null,
    ) {
        stage(CborInteger(key), undefinedItem(tag))
    }

    /** Associates unsigned 64-bit integer key [key] with a nested [CborArray] built by [block]. */
    @JvmSynthetic
    public fun putArray(
        key: ULong,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborArray(tag = tag, chunked = chunked, block = block))
    }

    /** Associates unsigned 64-bit integer key [key] with a nested canonical [CborMap] built by [block]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: ULong,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(tag = tag, block = block))
    }

    /** Associates unsigned 64-bit integer key [key] with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: ULong,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(tag = tag, chunked = chunked, block = block))
    }

    /** Associates unsigned 64-bit integer key [key] with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: ULong,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(canonical = canonical, tag = tag, chunked = chunked, block = block))
    }

    /** Associates unsigned 64-bit integer key [key] with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: ULong,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ) {
        stage(CborInteger(key), cborMap(sortOrder = sortOrder, tag = tag, block = block))
    }

    /** Associates unsigned 64-bit integer key [key] with a tagged [CborDataItem] built by [block] under non-negative [tagNumber]. */
    @JvmSynthetic
    public fun putTag(
        key: ULong,
        tagNumber: Long,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        stage(CborInteger(key), cborTagged(tagNumber, block))
    }

    /** Associates unsigned 64-bit integer key [key] with a tagged [CborDataItem] built by [block] under unsigned 64-bit [tagNumber]. */
    @JvmSynthetic
    public fun putTag(
        key: ULong,
        tagNumber: ULong,
        block: CborTaggedBuilder.() -> CborDataItem,
    ) {
        stage(CborInteger(key), cborTagged(tagNumber, block))
    }

    // =========================================================================
    // Java-friendly raw unsigned 64-bit key overloads
    // =========================================================================

    /** Associates raw unsigned 64-bit [key] bits with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    public fun putUnsignedKey(
        key: Long,
        value: CborDataItem?,
    ): Unit = put(CborInteger.ofUnsigned(key), value)

    /** Associates raw unsigned 64-bit [key] bits with boolean value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Boolean,
        tag: CborTag? = null,
    ): Unit = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with signed 8-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Byte,
        tag: CborTag? = null,
    ): Unit = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with signed 16-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Short,
        tag: CborTag? = null,
    ): Unit = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with signed 32-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Int,
        tag: CborTag? = null,
    ): Unit = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with signed 64-bit integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Long,
        tag: CborTag? = null,
    ): Unit = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with 32-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Float,
        tag: CborTag? = null,
    ): Unit = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with 64-bit floating-point value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Double,
        tag: CborTag? = null,
    ): Unit = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with arbitrary-precision integer value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: BigInteger,
        tag: CborTag? = null,
    ): Unit = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with UTF-8 text value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: String,
        tag: CborTag? = null,
    ): Unit = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with byte string value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: ByteArray,
        tag: CborTag? = null,
    ): Unit = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with Tag `0` RFC 3339 timestamp value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putUnsignedKey(
        key: Long,
        value: Instant,
        tag: CborTag? = null,
    ): Unit = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with Tag `32` URI value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putUnsignedKey(
        key: Long,
        value: URI,
        tag: CborTag? = null,
    ): Unit = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with Tag `30` rational value [value] (optionally tagged with [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putUnsignedKey(
        key: Long,
        value: CborRational,
        tag: CborTag? = null,
    ): Unit = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with CBOR `null` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKeyNull(
        key: Long,
        tag: CborTag? = null,
    ): Unit = putNull(CborInteger.ofUnsigned(key), tag)

    /** Associates raw unsigned 64-bit [key] bits with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKeyUndefined(
        key: Long,
        tag: CborTag? = null,
    ): Unit = putUndefined(CborInteger.ofUnsigned(key), tag)

    /** Associates raw unsigned 64-bit [key] bits with a nested [CborArray] built by [block]. */
    @JvmOverloads
    public fun putUnsignedKeyArray(
        key: Long,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): Unit = putArray(CborInteger.ofUnsigned(key), tag, chunked, block)

    /** Associates raw unsigned 64-bit [key] bits with a nested canonical [CborMap] built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putUnsignedKeyMap(
        key: Long,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): Unit = putMap(CborInteger.ofUnsigned(key), tag, block)

    /** Associates raw unsigned 64-bit [key] bits with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @Throws(CborException::class)
    public fun putUnsignedKeyMap(
        key: Long,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): Unit = putMap(CborInteger.ofUnsigned(key), tag, chunked, block)

    /** Associates raw unsigned 64-bit [key] bits with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putUnsignedKeyMap(
        key: Long,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): Unit = putMap(CborInteger.ofUnsigned(key), canonical, tag, chunked, block)

    /** Associates raw unsigned 64-bit [key] bits with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putUnsignedKeyMap(
        key: Long,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): Unit = putMap(CborInteger.ofUnsigned(key), sortOrder, tag, block)

    /** Associates raw unsigned 64-bit [key] bits with a tagged [CborDataItem] built by [block] under non-negative [tagNumber]. */
    public fun putUnsignedKeyTag(
        key: Long,
        tagNumber: Long,
        block: CborTaggedBuilder.() -> CborDataItem,
    ): Unit = putTag(CborInteger.ofUnsigned(key), tagNumber, block)

    /**
     * Disallows infix `to` inside [CborMapBuilder] so stray `key to value` statements fail compilation
     * instead of silently creating and discarding `kotlin.Pair` instances.
     *
     * @param K Key type.
     * @param V Value type.
     * @param value Unused right-hand value.
     * @return Never returns.
     */
    @Deprecated(
        message = "Infix 'to' is not supported inside CborMapBuilder; use put(key, value), entry(key, value), or this[key] = value instead.",
        level = DeprecationLevel.ERROR,
    )
    @JvmSynthetic
    public infix fun <K, V> K.to(value: V): Nothing =
        throw UnsupportedOperationException("Use put(key, value) or entry(key, value) instead of infix 'to'")

    /**
     * Finalizes and returns the [CborMap] containing all staged entries.
     *
     * @param tag Optional enclosing [CborTag] chain applied to the map.
     * @param chunked Whether to encode the map using indefinite-length CBOR framing.
     * @return Constructed [CborMap].
     * @throws IllegalArgumentException If [chunked] is `true` on a canonical map builder.
     * @throws CborException If canonicalizing [tag] fails on a canonical map builder.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun build(
        tag: CborTag? = null,
        chunked: Boolean = false,
    ): CborMap {
        require(!(canonicalStager != null && chunked)) {
            "Canonical CBOR maps cannot use indefinite-length (chunked) encoding"
        }
        val backing: MutableMap<CborDataItem, CborDataItem> =
            canonicalStager?.build() ?: LinkedHashMap(items!!)
        return CborMap.wrapExclusive(
            items = backing,
            tag = tag,
            chunked = chunked,
            normalizeTagChain = canonicalStager != null,
        )
    }
}
