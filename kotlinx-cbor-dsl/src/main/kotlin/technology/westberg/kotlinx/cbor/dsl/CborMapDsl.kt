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
import java.util.Collections
import java.util.IdentityHashMap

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
 * Scoped builder for constructing a [CborMap] with canonical sorting or insertion-order preservation.
 *
 * Supports concise Kotlin `key to value` infix syntax (`"name" to "Ada"`, `0 to array { +1; +2 }`,
 * `"meta" to map { "ok" to true }`, `"empty" to null`), indexed `builder[key] = value` assignments,
 * and explicit `put*` / `putUnsignedKey*` methods across `String`, `Int`, `Long`, `UInt`, `ULong`,
 * and [CborDataItem] keys.
 */
@CborDsl
public class CborMapBuilder private constructor(
    private val canonicalStager: CanonicalMapBuilder?,
    private val items: LinkedHashMap<CborDataItem, CborDataItem>?,
) : CborValueScope() {
    internal constructor(
        canonical: Boolean,
        sortOrder: CanonicalSortOrder,
    ) : this(
        canonicalStager = if (canonical) CanonicalMapBuilder(sortOrder) else null,
        items = if (canonical) null else LinkedHashMap(),
    )

    private val deferredToPairs: ArrayList<Pair<CborDataItem, CborDataItem>> = ArrayList()
    private var prunedContainers: MutableSet<CborDataItem>? = null

    private fun removeLastDeferredPairMatch(
        key: CborDataItem,
        value: CborDataItem,
    ): Boolean {
        val idx = deferredToPairs.indexOfLast { it.first === key && it.second === value }
        if (idx >= 0) {
            deferredToPairs.removeAt(idx)
            return true
        }
        return false
    }

    private fun pruneNestedDeferredPairs(root: CborDataItem) {
        if (deferredToPairs.isEmpty()) return
        if (root !is CborMap && root !is CborArray) return
        val seen =
            prunedContainers
                ?: Collections.newSetFromMap(IdentityHashMap<CborDataItem, Boolean>()).also {
                    prunedContainers = it
                }
        if (!seen.add(root)) return
        val stack = ArrayDeque<CborDataItem>()
        stack.addLast(root)
        while (stack.isNotEmpty() && deferredToPairs.isNotEmpty()) {
            when (val current = stack.removeLast()) {
                is CborMap -> {
                    for ((entryKey, entryValue) in current.entryPairs) {
                        removeLastDeferredPairMatch(entryKey, entryValue)
                        if ((entryValue is CborMap || entryValue is CborArray) && seen.add(entryValue)) {
                            stack.addLast(entryValue)
                        }
                        if ((entryKey is CborMap || entryKey is CborArray) && seen.add(entryKey)) {
                            stack.addLast(entryKey)
                        }
                    }
                }
                is CborArray -> {
                    for (element in current) {
                        if ((element is CborMap || element is CborArray) && seen.add(element)) {
                            stack.addLast(element)
                        }
                    }
                }
                else -> {}
            }
        }
    }

    private fun flushDeferredToPairs() {
        if (deferredToPairs.isEmpty()) return
        val pending = ArrayList(deferredToPairs)
        deferredToPairs.clear()
        for (pair in pending) {
            if (canonicalStager != null) {
                canonicalStager.put(pair.first, pair.second)
            } else {
                items!![pair.first] = pair.second
            }
        }
    }

    private fun stage(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? {
        if (deferredToPairs.isNotEmpty()) {
            pruneNestedDeferredPairs(key)
            pruneNestedDeferredPairs(value)
            flushDeferredToPairs()
        }
        return if (canonicalStager != null) {
            canonicalStager.put(key, value)
        } else {
            items!!.put(key, value)
        }
    }

    private fun stageDeferredTo(
        key: CborDataItem,
        value: CborDataItem,
    ): Pair<CborDataItem, CborDataItem> {
        if (deferredToPairs.isNotEmpty()) {
            pruneNestedDeferredPairs(key)
            pruneNestedDeferredPairs(value)
        }
        val pair = Pair(key, value)
        deferredToPairs.add(pair)
        return pair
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

    /**
     * Stages a single key-value [entry] pair into this map builder.
     *
     * @param entry Pair of [CborDataItem] key and value.
     */
    public fun add(entry: Pair<CborDataItem, CborDataItem>) {
        if (deferredToPairs.isNotEmpty()) {
            val idx = deferredToPairs.indexOfLast { it === entry }
            if (idx >= 0) {
                deferredToPairs.removeAt(idx)
            } else {
                pruneNestedDeferredPairs(entry.first)
                pruneNestedDeferredPairs(entry.second)
            }
            flushDeferredToPairs()
        }
        if (canonicalStager != null) {
            canonicalStager.put(entry.first, entry.second)
        } else {
            items!!.put(entry.first, entry.second)
        }
    }

    /**
     * Stages all key-value pairs from [entries] into this map builder atomically when canonical.
     *
     * @param entries Sequence of key-value pairs to insert.
     */
    public fun putAll(entries: Iterable<Pair<CborDataItem, CborDataItem>>) {
        val materialized = entries as? Collection<Pair<CborDataItem, CborDataItem>> ?: entries.toList()
        if (deferredToPairs.isNotEmpty()) {
            for (entry in materialized) {
                val idx = deferredToPairs.indexOfLast { it === entry }
                if (idx >= 0) {
                    deferredToPairs.removeAt(idx)
                } else {
                    pruneNestedDeferredPairs(entry.first)
                    pruneNestedDeferredPairs(entry.second)
                }
            }
            flushDeferredToPairs()
        }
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
        if (deferredToPairs.isNotEmpty()) {
            for ((entryKey, entryValue) in map.entries) {
                if (!removeLastDeferredPairMatch(entryKey, entryValue)) {
                    pruneNestedDeferredPairs(entryKey)
                    pruneNestedDeferredPairs(entryValue)
                }
            }
            flushDeferredToPairs()
        }
        if (canonicalStager != null) {
            canonicalStager.putAll(map)
        } else {
            items!!.putAll(map)
        }
    }

    // =========================================================================
    // CborDataItem keys: put / set / putNull / putUndefined / putArray / putMap
    // =========================================================================

    /**
     * Associates [key] with [value] in this map builder.
     *
     * @param key [CborDataItem] map key.
     * @param value [CborDataItem] map value.
     * @return Previous [CborDataItem] associated with [key], or `null` if none existed.
     */
    public fun put(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? = stage(key, value)

    /**
     * Associates [key] with [value] via indexed assignment syntax (`this[key] = value`).
     *
     * @param key [CborDataItem] map key.
     * @param value [CborDataItem] map value.
     */
    public operator fun set(
        key: CborDataItem,
        value: CborDataItem,
    ) {
        stage(key, value)
    }

    /** Associates [key] with boolean [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Boolean,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, booleanItem(value, tag))

    /** Associates [key] with boolean [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Boolean,
    ) {
        stage(key, booleanItem(value, null))
    }

    /** Associates [key] with signed 8-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Byte,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborInteger(value, tag))

    /** Associates [key] with signed 8-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Byte,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [key] with signed 16-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Short,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborInteger(value, tag))

    /** Associates [key] with signed 16-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Short,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [key] with signed 32-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Int,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborInteger(value, tag))

    /** Associates [key] with signed 32-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Int,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [key] with signed 64-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Long,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborInteger(value, tag))

    /** Associates [key] with signed 64-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Long,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [key] with unsigned 8-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: CborDataItem,
        value: UByte,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborInteger(value, tag))

    /** Associates [key] with unsigned 8-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: CborDataItem,
        value: UByte,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [key] with unsigned 16-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: CborDataItem,
        value: UShort,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborInteger(value, tag))

    /** Associates [key] with unsigned 16-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: CborDataItem,
        value: UShort,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [key] with unsigned 32-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: CborDataItem,
        value: UInt,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborInteger(value, tag))

    /** Associates [key] with unsigned 32-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: CborDataItem,
        value: UInt,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [key] with unsigned 64-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: CborDataItem,
        value: ULong,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborInteger(value, tag))

    /** Associates [key] with unsigned 64-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: CborDataItem,
        value: ULong,
    ) {
        stage(key, CborInteger(value))
    }

    /** Associates [key] with 32-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Float,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborFloat(value, tag = tag))

    /** Associates [key] with 32-bit floating-point [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Float,
    ) {
        stage(key, CborFloat(value))
    }

    /** Associates [key] with 64-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Double,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborFloat(value, tag = tag))

    /** Associates [key] with 64-bit floating-point [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: Double,
    ) {
        stage(key, CborFloat(value))
    }

    /** Associates [key] with arbitrary-precision integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: BigInteger,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborInteger.fromBigInteger(value, tag))

    /** Associates [key] with arbitrary-precision integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: BigInteger,
    ) {
        stage(key, CborInteger.fromBigInteger(value))
    }

    /** Associates [key] with UTF-8 text [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: String,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborTextString(value, tag))

    /** Associates [key] with UTF-8 text [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: String,
    ) {
        stage(key, CborTextString(value))
    }

    /** Associates [key] with byte string [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: ByteArray,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborByteString(value, tag))

    /** Associates [key] with byte string [value] via indexed assignment syntax. */
    public operator fun set(
        key: CborDataItem,
        value: ByteArray,
    ) {
        stage(key, CborByteString(value))
    }

    /** Associates [key] with Tag `0` RFC 3339 timestamp [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: Instant,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborDateTime.encodeStandardDateTime(value, enclosingTag = tag))

    /** Associates [key] with Tag `0` RFC 3339 timestamp [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: CborDataItem,
        value: Instant,
    ) {
        stage(key, CborDateTime.encodeStandardDateTime(value))
    }

    /** Associates [key] with Tag `32` URI [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: URI,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, CborUri.encode(value, enclosingTag = tag))

    /** Associates [key] with Tag `32` URI [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: CborDataItem,
        value: URI,
    ) {
        stage(key, CborUri.encode(value))
    }

    /** Associates [key] with Tag `30` rational [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: CborRational,
        tag: CborTag? = null,
    ): CborDataItem? {
        val base = value.toDataItem()
        return stage(key, if (tag == null) base else CborArray(items = base, tag = CborTag(CborTag.RATIONAL, tag)))
    }

    /** Associates [key] with Tag `30` rational [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: CborDataItem,
        value: CborRational,
    ) {
        stage(key, value.toDataItem())
    }

    /** Associates [key] with CBOR `null` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putNull(
        key: CborDataItem,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, nullItem(tag))

    /** Associates [key] with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUndefined(
        key: CborDataItem,
        tag: CborTag? = null,
    ): CborDataItem? = stage(key, undefinedItem(tag))

    /** Associates [key] with a nested [CborArray][technology.westberg.kotlinx.cbor.model.CborArray] built by [block]. */
    @JvmOverloads
    public fun putArray(
        key: CborDataItem,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborDataItem? = stage(key, cborArray(tag = tag, chunked = chunked, block = block))

    /** Associates [key] with a nested canonical [CborMap] built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: CborDataItem,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = stage(key, cborMap(tag = tag, block = block))

    /** Associates [key] with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @Throws(CborException::class)
    public fun putMap(
        key: CborDataItem,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = stage(key, cborMap(tag = tag, chunked = chunked, block = block))

    /** Associates [key] with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: CborDataItem,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = stage(key, cborMap(canonical = canonical, tag = tag, chunked = chunked, block = block))

    /** Associates [key] with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: CborDataItem,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = stage(key, cborMap(sortOrder = sortOrder, tag = tag, block = block))

    // =========================================================================
    // String keys: put / set / putNull / putUndefined / putArray / putMap
    // =========================================================================

    /** Associates text [key] with [value]. */
    public fun put(
        key: String,
        value: CborDataItem,
    ): CborDataItem? = put(CborTextString(key), value)

    /** Associates text [key] with [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: CborDataItem,
    ) {
        stage(CborTextString(key), value)
    }

    /** Associates text [key] with boolean [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Boolean,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with boolean [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Boolean,
    ) {
        stage(CborTextString(key), booleanItem(value, null))
    }

    /** Associates text [key] with signed 8-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Byte,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with signed 8-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Byte,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates text [key] with signed 16-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Short,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with signed 16-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Short,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates text [key] with signed 32-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Int,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with signed 32-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Int,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates text [key] with signed 64-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Long,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with signed 64-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Long,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates text [key] with unsigned 8-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: String,
        value: UByte,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with unsigned 8-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: String,
        value: UByte,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates text [key] with unsigned 16-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: String,
        value: UShort,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with unsigned 16-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: String,
        value: UShort,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates text [key] with unsigned 32-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: String,
        value: UInt,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with unsigned 32-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: String,
        value: UInt,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates text [key] with unsigned 64-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: String,
        value: ULong,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with unsigned 64-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: String,
        value: ULong,
    ) {
        stage(CborTextString(key), CborInteger(value))
    }

    /** Associates text [key] with 32-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Float,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with 32-bit floating-point [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Float,
    ) {
        stage(CborTextString(key), CborFloat(value))
    }

    /** Associates text [key] with 64-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: Double,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with 64-bit floating-point [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: Double,
    ) {
        stage(CborTextString(key), CborFloat(value))
    }

    /** Associates text [key] with arbitrary-precision integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: BigInteger,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with arbitrary-precision integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: BigInteger,
    ) {
        stage(CborTextString(key), CborInteger.fromBigInteger(value))
    }

    /** Associates text [key] with UTF-8 text [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: String,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with UTF-8 text [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: String,
    ) {
        stage(CborTextString(key), CborTextString(value))
    }

    /** Associates text [key] with byte string [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: String,
        value: ByteArray,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with byte string [value] via indexed assignment syntax. */
    public operator fun set(
        key: String,
        value: ByteArray,
    ) {
        stage(CborTextString(key), CborByteString(value))
    }

    /** Associates text [key] with Tag `0` RFC 3339 timestamp [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: Instant,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with Tag `0` RFC 3339 timestamp [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: String,
        value: Instant,
    ) {
        stage(CborTextString(key), CborDateTime.encodeStandardDateTime(value))
    }

    /** Associates text [key] with Tag `32` URI [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: URI,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with Tag `32` URI [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: String,
        value: URI,
    ) {
        stage(CborTextString(key), CborUri.encode(value))
    }

    /** Associates text [key] with Tag `30` rational [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: CborRational,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborTextString(key), value, tag)

    /** Associates text [key] with Tag `30` rational [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: String,
        value: CborRational,
    ) {
        stage(CborTextString(key), value.toDataItem())
    }

    /** Associates text [key] with CBOR `null` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putNull(
        key: String,
        tag: CborTag? = null,
    ): CborDataItem? = putNull(CborTextString(key), tag)

    /** Associates text [key] with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUndefined(
        key: String,
        tag: CborTag? = null,
    ): CborDataItem? = putUndefined(CborTextString(key), tag)

    /** Associates text [key] with a nested [CborArray][technology.westberg.kotlinx.cbor.model.CborArray] built by [block]. */
    @JvmOverloads
    public fun putArray(
        key: String,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborDataItem? = putArray(CborTextString(key), tag, chunked, block)

    /** Associates text [key] with a nested canonical [CborMap] built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: String,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborTextString(key), tag, block)

    /** Associates text [key] with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @Throws(CborException::class)
    public fun putMap(
        key: String,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborTextString(key), tag, chunked, block)

    /** Associates text [key] with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: String,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborTextString(key), canonical, tag, chunked, block)

    /** Associates text [key] with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: String,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborTextString(key), sortOrder, tag, block)

    // =========================================================================
    // Int keys: put / set / putNull / putUndefined / putArray / putMap
    // =========================================================================

    /** Associates signed 32-bit integer [key] with [value]. */
    public fun put(
        key: Int,
        value: CborDataItem,
    ): CborDataItem? = put(CborInteger(key), value)

    /** Associates signed 32-bit integer [key] with [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: CborDataItem,
    ) {
        stage(CborInteger(key), value)
    }

    /** Associates signed 32-bit integer [key] with boolean [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Boolean,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with boolean [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Boolean,
    ) {
        stage(CborInteger(key), booleanItem(value, null))
    }

    /** Associates signed 32-bit integer [key] with signed 8-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Byte,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with signed 8-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Byte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer [key] with signed 16-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Short,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with signed 16-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Short,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer [key] with signed 32-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Int,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with signed 32-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Int,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer [key] with signed 64-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Long,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with signed 64-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Long,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer [key] with unsigned 8-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Int,
        value: UByte,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with unsigned 8-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Int,
        value: UByte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer [key] with unsigned 16-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Int,
        value: UShort,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with unsigned 16-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Int,
        value: UShort,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer [key] with unsigned 32-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Int,
        value: UInt,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with unsigned 32-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Int,
        value: UInt,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer [key] with unsigned 64-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Int,
        value: ULong,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with unsigned 64-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Int,
        value: ULong,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 32-bit integer [key] with 32-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Float,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with 32-bit floating-point [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Float,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates signed 32-bit integer [key] with 64-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: Double,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with 64-bit floating-point [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: Double,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates signed 32-bit integer [key] with arbitrary-precision integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: BigInteger,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with arbitrary-precision integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: BigInteger,
    ) {
        stage(CborInteger(key), CborInteger.fromBigInteger(value))
    }

    /** Associates signed 32-bit integer [key] with UTF-8 text [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: String,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with UTF-8 text [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: String,
    ) {
        stage(CborInteger(key), CborTextString(value))
    }

    /** Associates signed 32-bit integer [key] with byte string [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Int,
        value: ByteArray,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with byte string [value] via indexed assignment syntax. */
    public operator fun set(
        key: Int,
        value: ByteArray,
    ) {
        stage(CborInteger(key), CborByteString(value))
    }

    /** Associates signed 32-bit integer [key] with Tag `0` RFC 3339 timestamp [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: Instant,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with Tag `0` RFC 3339 timestamp [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: Int,
        value: Instant,
    ) {
        stage(CborInteger(key), CborDateTime.encodeStandardDateTime(value))
    }

    /** Associates signed 32-bit integer [key] with Tag `32` URI [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: URI,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with Tag `32` URI [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: Int,
        value: URI,
    ) {
        stage(CborInteger(key), CborUri.encode(value))
    }

    /** Associates signed 32-bit integer [key] with Tag `30` rational [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: CborRational,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 32-bit integer [key] with Tag `30` rational [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: Int,
        value: CborRational,
    ) {
        stage(CborInteger(key), value.toDataItem())
    }

    /** Associates signed 32-bit integer [key] with CBOR `null` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putNull(
        key: Int,
        tag: CborTag? = null,
    ): CborDataItem? = putNull(CborInteger(key), tag)

    /** Associates signed 32-bit integer [key] with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUndefined(
        key: Int,
        tag: CborTag? = null,
    ): CborDataItem? = putUndefined(CborInteger(key), tag)

    /** Associates signed 32-bit integer [key] with a nested [CborArray][technology.westberg.kotlinx.cbor.model.CborArray] built by [block]. */
    @JvmOverloads
    public fun putArray(
        key: Int,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborDataItem? = putArray(CborInteger(key), tag, chunked, block)

    /** Associates signed 32-bit integer [key] with a nested canonical [CborMap] built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Int,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag, block)

    /** Associates signed 32-bit integer [key] with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @Throws(CborException::class)
    public fun putMap(
        key: Int,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag, chunked, block)

    /** Associates signed 32-bit integer [key] with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Int,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), canonical, tag, chunked, block)

    /** Associates signed 32-bit integer [key] with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Int,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), sortOrder, tag, block)

    // =========================================================================
    // Long keys: put / set / putNull / putUndefined / putArray / putMap
    // =========================================================================

    /** Associates signed 64-bit integer [key] with [value]. */
    public fun put(
        key: Long,
        value: CborDataItem,
    ): CborDataItem? = put(CborInteger(key), value)

    /** Associates signed 64-bit integer [key] with [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: CborDataItem,
    ) {
        stage(CborInteger(key), value)
    }

    /** Associates signed 64-bit integer [key] with boolean [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Boolean,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with boolean [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Boolean,
    ) {
        stage(CborInteger(key), booleanItem(value, null))
    }

    /** Associates signed 64-bit integer [key] with signed 8-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Byte,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with signed 8-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Byte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer [key] with signed 16-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Short,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with signed 16-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Short,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer [key] with signed 32-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Int,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with signed 32-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Int,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer [key] with signed 64-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Long,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with signed 64-bit integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Long,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer [key] with unsigned 8-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Long,
        value: UByte,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with unsigned 8-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Long,
        value: UByte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer [key] with unsigned 16-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Long,
        value: UShort,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with unsigned 16-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Long,
        value: UShort,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer [key] with unsigned 32-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Long,
        value: UInt,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with unsigned 32-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Long,
        value: UInt,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer [key] with unsigned 64-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: Long,
        value: ULong,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with unsigned 64-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: Long,
        value: ULong,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates signed 64-bit integer [key] with 32-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Float,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with 32-bit floating-point [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Float,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates signed 64-bit integer [key] with 64-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: Double,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with 64-bit floating-point [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: Double,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates signed 64-bit integer [key] with arbitrary-precision integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: BigInteger,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with arbitrary-precision integer [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: BigInteger,
    ) {
        stage(CborInteger(key), CborInteger.fromBigInteger(value))
    }

    /** Associates signed 64-bit integer [key] with UTF-8 text [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: String,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with UTF-8 text [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: String,
    ) {
        stage(CborInteger(key), CborTextString(value))
    }

    /** Associates signed 64-bit integer [key] with byte string [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun put(
        key: Long,
        value: ByteArray,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with byte string [value] via indexed assignment syntax. */
    public operator fun set(
        key: Long,
        value: ByteArray,
    ) {
        stage(CborInteger(key), CborByteString(value))
    }

    /** Associates signed 64-bit integer [key] with Tag `0` RFC 3339 timestamp [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: Instant,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with Tag `0` RFC 3339 timestamp [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: Long,
        value: Instant,
    ) {
        stage(CborInteger(key), CborDateTime.encodeStandardDateTime(value))
    }

    /** Associates signed 64-bit integer [key] with Tag `32` URI [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: URI,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with Tag `32` URI [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: Long,
        value: URI,
    ) {
        stage(CborInteger(key), CborUri.encode(value))
    }

    /** Associates signed 64-bit integer [key] with Tag `30` rational [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: CborRational,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates signed 64-bit integer [key] with Tag `30` rational [value] via indexed assignment syntax. */
    @Throws(CborException::class)
    public operator fun set(
        key: Long,
        value: CborRational,
    ) {
        stage(CborInteger(key), value.toDataItem())
    }

    /** Associates signed 64-bit integer [key] with CBOR `null` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putNull(
        key: Long,
        tag: CborTag? = null,
    ): CborDataItem? = putNull(CborInteger(key), tag)

    /** Associates signed 64-bit integer [key] with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUndefined(
        key: Long,
        tag: CborTag? = null,
    ): CborDataItem? = putUndefined(CborInteger(key), tag)

    /** Associates signed 64-bit integer [key] with a nested [CborArray][technology.westberg.kotlinx.cbor.model.CborArray] built by [block]. */
    @JvmOverloads
    public fun putArray(
        key: Long,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborDataItem? = putArray(CborInteger(key), tag, chunked, block)

    /** Associates signed 64-bit integer [key] with a nested canonical [CborMap] built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Long,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag, block)

    /** Associates signed 64-bit integer [key] with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @Throws(CborException::class)
    public fun putMap(
        key: Long,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag, chunked, block)

    /** Associates signed 64-bit integer [key] with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Long,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), canonical, tag, chunked, block)

    /** Associates signed 64-bit integer [key] with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Long,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), sortOrder, tag, block)

    // =========================================================================
    // UInt keys (@JvmSynthetic): put / set / putNull / putUndefined / putArray / putMap
    // =========================================================================

    /** Associates unsigned 32-bit integer [key] with [value]. */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: CborDataItem,
    ): CborDataItem? = put(CborInteger(key), value)

    /** Associates unsigned 32-bit integer [key] with [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: CborDataItem,
    ) {
        stage(CborInteger(key), value)
    }

    /** Associates unsigned 32-bit integer [key] with boolean [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Boolean,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with boolean [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Boolean,
    ) {
        stage(CborInteger(key), booleanItem(value, null))
    }

    /** Associates unsigned 32-bit integer [key] with signed 8-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Byte,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with signed 8-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Byte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer [key] with signed 16-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Short,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with signed 16-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Short,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer [key] with signed 32-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Int,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with signed 32-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Int,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer [key] with signed 64-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Long,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with signed 64-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Long,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer [key] with unsigned 8-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: UByte,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with unsigned 8-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: UByte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer [key] with unsigned 16-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: UShort,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with unsigned 16-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: UShort,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer [key] with unsigned 32-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: UInt,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with unsigned 32-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: UInt,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer [key] with unsigned 64-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: ULong,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with unsigned 64-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: ULong,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 32-bit integer [key] with 32-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Float,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with 32-bit floating-point [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Float,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates unsigned 32-bit integer [key] with 64-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: Double,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with 64-bit floating-point [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: Double,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates unsigned 32-bit integer [key] with arbitrary-precision integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: BigInteger,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with arbitrary-precision integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: BigInteger,
    ) {
        stage(CborInteger(key), CborInteger.fromBigInteger(value))
    }

    /** Associates unsigned 32-bit integer [key] with UTF-8 text [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: String,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with UTF-8 text [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: String,
    ) {
        stage(CborInteger(key), CborTextString(value))
    }

    /** Associates unsigned 32-bit integer [key] with byte string [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: UInt,
        value: ByteArray,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with byte string [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: UInt,
        value: ByteArray,
    ) {
        stage(CborInteger(key), CborByteString(value))
    }

    /** Associates unsigned 32-bit integer [key] with Tag `0` RFC 3339 timestamp [value] (optionally enclosed by [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: Instant,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with Tag `0` RFC 3339 timestamp [value] via indexed assignment syntax. */
    @JvmSynthetic
    @Throws(CborException::class)
    public operator fun set(
        key: UInt,
        value: Instant,
    ) {
        stage(CborInteger(key), CborDateTime.encodeStandardDateTime(value))
    }

    /** Associates unsigned 32-bit integer [key] with Tag `32` URI [value] (optionally enclosed by [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: URI,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with Tag `32` URI [value] via indexed assignment syntax. */
    @JvmSynthetic
    @Throws(CborException::class)
    public operator fun set(
        key: UInt,
        value: URI,
    ) {
        stage(CborInteger(key), CborUri.encode(value))
    }

    /** Associates unsigned 32-bit integer [key] with Tag `30` rational [value] (optionally enclosed by [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: CborRational,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 32-bit integer [key] with Tag `30` rational [value] via indexed assignment syntax. */
    @JvmSynthetic
    @Throws(CborException::class)
    public operator fun set(
        key: UInt,
        value: CborRational,
    ) {
        stage(CborInteger(key), value.toDataItem())
    }

    /** Associates unsigned 32-bit integer [key] with CBOR `null` (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun putNull(
        key: UInt,
        tag: CborTag? = null,
    ): CborDataItem? = putNull(CborInteger(key), tag)

    /** Associates unsigned 32-bit integer [key] with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun putUndefined(
        key: UInt,
        tag: CborTag? = null,
    ): CborDataItem? = putUndefined(CborInteger(key), tag)

    /** Associates unsigned 32-bit integer [key] with a nested [CborArray][technology.westberg.kotlinx.cbor.model.CborArray] built by [block]. */
    @JvmSynthetic
    public fun putArray(
        key: UInt,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborDataItem? = putArray(CborInteger(key), tag, chunked, block)

    /** Associates unsigned 32-bit integer [key] with a nested canonical [CborMap] built by [block]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: UInt,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag, block)

    /** Associates unsigned 32-bit integer [key] with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: UInt,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag, chunked, block)

    /** Associates unsigned 32-bit integer [key] with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: UInt,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), canonical, tag, chunked, block)

    /** Associates unsigned 32-bit integer [key] with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: UInt,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), sortOrder, tag, block)

    // =========================================================================
    // ULong keys (@JvmSynthetic): put / set / putNull / putUndefined / putArray / putMap
    // =========================================================================

    /** Associates unsigned 64-bit integer [key] with [value]. */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: CborDataItem,
    ): CborDataItem? = put(CborInteger(key), value)

    /** Associates unsigned 64-bit integer [key] with [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: CborDataItem,
    ) {
        stage(CborInteger(key), value)
    }

    /** Associates unsigned 64-bit integer [key] with boolean [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Boolean,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with boolean [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Boolean,
    ) {
        stage(CborInteger(key), booleanItem(value, null))
    }

    /** Associates unsigned 64-bit integer [key] with signed 8-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Byte,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with signed 8-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Byte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer [key] with signed 16-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Short,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with signed 16-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Short,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer [key] with signed 32-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Int,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with signed 32-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Int,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer [key] with signed 64-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Long,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with signed 64-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Long,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer [key] with unsigned 8-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: UByte,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with unsigned 8-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: UByte,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer [key] with unsigned 16-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: UShort,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with unsigned 16-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: UShort,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer [key] with unsigned 32-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: UInt,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with unsigned 32-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: UInt,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer [key] with unsigned 64-bit integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: ULong,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with unsigned 64-bit integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: ULong,
    ) {
        stage(CborInteger(key), CborInteger(value))
    }

    /** Associates unsigned 64-bit integer [key] with 32-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Float,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with 32-bit floating-point [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Float,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates unsigned 64-bit integer [key] with 64-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: Double,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with 64-bit floating-point [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: Double,
    ) {
        stage(CborInteger(key), CborFloat(value))
    }

    /** Associates unsigned 64-bit integer [key] with arbitrary-precision integer [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: BigInteger,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with arbitrary-precision integer [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: BigInteger,
    ) {
        stage(CborInteger(key), CborInteger.fromBigInteger(value))
    }

    /** Associates unsigned 64-bit integer [key] with UTF-8 text [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: String,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with UTF-8 text [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: String,
    ) {
        stage(CborInteger(key), CborTextString(value))
    }

    /** Associates unsigned 64-bit integer [key] with byte string [value] (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun put(
        key: ULong,
        value: ByteArray,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with byte string [value] via indexed assignment syntax. */
    @JvmSynthetic
    public operator fun set(
        key: ULong,
        value: ByteArray,
    ) {
        stage(CborInteger(key), CborByteString(value))
    }

    /** Associates unsigned 64-bit integer [key] with Tag `0` RFC 3339 timestamp [value] (optionally enclosed by [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: Instant,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with Tag `0` RFC 3339 timestamp [value] via indexed assignment syntax. */
    @JvmSynthetic
    @Throws(CborException::class)
    public operator fun set(
        key: ULong,
        value: Instant,
    ) {
        stage(CborInteger(key), CborDateTime.encodeStandardDateTime(value))
    }

    /** Associates unsigned 64-bit integer [key] with Tag `32` URI [value] (optionally enclosed by [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: URI,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with Tag `32` URI [value] via indexed assignment syntax. */
    @JvmSynthetic
    @Throws(CborException::class)
    public operator fun set(
        key: ULong,
        value: URI,
    ) {
        stage(CborInteger(key), CborUri.encode(value))
    }

    /** Associates unsigned 64-bit integer [key] with Tag `30` rational [value] (optionally enclosed by [tag]). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: CborRational,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger(key), value, tag)

    /** Associates unsigned 64-bit integer [key] with Tag `30` rational [value] via indexed assignment syntax. */
    @JvmSynthetic
    @Throws(CborException::class)
    public operator fun set(
        key: ULong,
        value: CborRational,
    ) {
        stage(CborInteger(key), value.toDataItem())
    }

    /** Associates unsigned 64-bit integer [key] with CBOR `null` (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun putNull(
        key: ULong,
        tag: CborTag? = null,
    ): CborDataItem? = putNull(CborInteger(key), tag)

    /** Associates unsigned 64-bit integer [key] with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmSynthetic
    public fun putUndefined(
        key: ULong,
        tag: CborTag? = null,
    ): CborDataItem? = putUndefined(CborInteger(key), tag)

    /** Associates unsigned 64-bit integer [key] with a nested [CborArray][technology.westberg.kotlinx.cbor.model.CborArray] built by [block]. */
    @JvmSynthetic
    public fun putArray(
        key: ULong,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborDataItem? = putArray(CborInteger(key), tag, chunked, block)

    /** Associates unsigned 64-bit integer [key] with a nested canonical [CborMap] built by [block]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: ULong,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag, block)

    /** Associates unsigned 64-bit integer [key] with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: ULong,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag, chunked, block)

    /** Associates unsigned 64-bit integer [key] with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: ULong,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), canonical, tag, chunked, block)

    /** Associates unsigned 64-bit integer [key] with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: ULong,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), sortOrder, tag, block)

    // =========================================================================
    // Java-friendly raw unsigned 64-bit Long keys: putUnsignedKey*
    // =========================================================================

    /** Associates raw unsigned 64-bit [key] bits (`CborInteger.ofUnsigned(key)`) with [value]. */
    public fun putUnsignedKey(
        key: Long,
        value: CborDataItem,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value)

    /** Associates raw unsigned 64-bit [key] bits with boolean [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Boolean,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with signed 8-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Byte,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with signed 16-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Short,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with signed 32-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Int,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with signed 64-bit integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Long,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with 32-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Float,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with 64-bit floating-point [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: Double,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with arbitrary-precision integer [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: BigInteger,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with UTF-8 text [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: String,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with byte string [value] (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKey(
        key: Long,
        value: ByteArray,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with Tag `0` RFC 3339 timestamp [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putUnsignedKey(
        key: Long,
        value: Instant,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with Tag `32` URI [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putUnsignedKey(
        key: Long,
        value: URI,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with Tag `30` rational [value] (optionally enclosed by [tag]). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putUnsignedKey(
        key: Long,
        value: CborRational,
        tag: CborTag? = null,
    ): CborDataItem? = put(CborInteger.ofUnsigned(key), value, tag)

    /** Associates raw unsigned 64-bit [key] bits with CBOR `null` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKeyNull(
        key: Long,
        tag: CborTag? = null,
    ): CborDataItem? = putNull(CborInteger.ofUnsigned(key), tag)

    /** Associates raw unsigned 64-bit [key] bits with CBOR `undefined` (optionally tagged with [tag]). */
    @JvmOverloads
    public fun putUnsignedKeyUndefined(
        key: Long,
        tag: CborTag? = null,
    ): CborDataItem? = putUndefined(CborInteger.ofUnsigned(key), tag)

    /** Associates raw unsigned 64-bit [key] bits with a nested [CborArray][technology.westberg.kotlinx.cbor.model.CborArray] built by [block]. */
    @JvmOverloads
    public fun putUnsignedKeyArray(
        key: Long,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborDataItem? = putArray(CborInteger.ofUnsigned(key), tag, chunked, block)

    /** Associates raw unsigned 64-bit [key] bits with a nested canonical [CborMap] built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putUnsignedKeyMap(
        key: Long,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger.ofUnsigned(key), tag, block)

    /** Associates raw unsigned 64-bit [key] bits with a nested [CborMap] built by [block], disabling canonicalization when [chunked] is `true`. */
    @Throws(CborException::class)
    public fun putUnsignedKeyMap(
        key: Long,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger.ofUnsigned(key), tag, chunked, block)

    /** Associates raw unsigned 64-bit [key] bits with a nested [CborMap] built by [block] using explicit [canonical] and [chunked] flags. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putUnsignedKeyMap(
        key: Long,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger.ofUnsigned(key), canonical, tag, chunked, block)

    /** Associates raw unsigned 64-bit [key] bits with a nested canonical [CborMap] ordered by [sortOrder]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putUnsignedKeyMap(
        key: Long,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger.ofUnsigned(key), sortOrder, tag, block)

    // =========================================================================
    // Idiomatic `to` infix operators (String, Int, Long, UInt, ULong, CborDataItem)
    // =========================================================================

    /** Associates this text key with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    public infix fun String.to(value: CborDataItem?): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), value ?: CborSimpleValue.NULL)

    /** Associates this text key with boolean [value]. */
    public infix fun String.to(value: Boolean): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), booleanItem(value, null))

    /** Associates this text key with signed 8-bit integer [value]. */
    public infix fun String.to(value: Byte): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborInteger(value))

    /** Associates this text key with signed 16-bit integer [value]. */
    public infix fun String.to(value: Short): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborInteger(value))

    /** Associates this text key with signed 32-bit integer [value]. */
    public infix fun String.to(value: Int): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborInteger(value))

    /** Associates this text key with signed 64-bit integer [value]. */
    public infix fun String.to(value: Long): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborInteger(value))

    /** Associates this text key with unsigned 8-bit integer [value]. */
    @JvmSynthetic
    public infix fun String.to(value: UByte): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborInteger(value))

    /** Associates this text key with unsigned 16-bit integer [value]. */
    @JvmSynthetic
    public infix fun String.to(value: UShort): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborInteger(value))

    /** Associates this text key with unsigned 32-bit integer [value]. */
    @JvmSynthetic
    public infix fun String.to(value: UInt): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborInteger(value))

    /** Associates this text key with unsigned 64-bit integer [value]. */
    @JvmSynthetic
    public infix fun String.to(value: ULong): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborInteger(value))

    /** Associates this text key with 32-bit floating-point [value]. */
    public infix fun String.to(value: Float): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborFloat(value))

    /** Associates this text key with 64-bit floating-point [value]. */
    public infix fun String.to(value: Double): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborFloat(value))

    /** Associates this text key with arbitrary-precision integer [value]. */
    public infix fun String.to(value: BigInteger): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborInteger.fromBigInteger(value))

    /** Associates this text key with UTF-8 text [value]. */
    public infix fun String.to(value: String): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborTextString(value))

    /** Associates this text key with byte string [value]. */
    public infix fun String.to(value: ByteArray): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborByteString(value))

    /** Associates this text key with Tag `0` RFC 3339 timestamp [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: Instant): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborDateTime.encodeStandardDateTime(value))

    /** Associates this text key with Tag `32` URI [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: URI): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), CborUri.encode(value))

    /** Associates this text key with Tag `30` rational [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: CborRational): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborTextString(this), value.toDataItem())

    /** Associates this signed 32-bit integer key with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    public infix fun Int.to(value: CborDataItem?): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), value ?: CborSimpleValue.NULL)

    /** Associates this signed 32-bit integer key with boolean [value]. */
    public infix fun Int.to(value: Boolean): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), booleanItem(value, null))

    /** Associates this signed 32-bit integer key with signed 8-bit integer [value]. */
    public infix fun Int.to(value: Byte): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 32-bit integer key with signed 16-bit integer [value]. */
    public infix fun Int.to(value: Short): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 32-bit integer key with signed 32-bit integer [value]. */
    public infix fun Int.to(value: Int): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 32-bit integer key with signed 64-bit integer [value]. */
    public infix fun Int.to(value: Long): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 32-bit integer key with unsigned 8-bit integer [value]. */
    @JvmSynthetic
    public infix fun Int.to(value: UByte): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 32-bit integer key with unsigned 16-bit integer [value]. */
    @JvmSynthetic
    public infix fun Int.to(value: UShort): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 32-bit integer key with unsigned 32-bit integer [value]. */
    @JvmSynthetic
    public infix fun Int.to(value: UInt): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 32-bit integer key with unsigned 64-bit integer [value]. */
    @JvmSynthetic
    public infix fun Int.to(value: ULong): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 32-bit integer key with 32-bit floating-point [value]. */
    public infix fun Int.to(value: Float): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborFloat(value))

    /** Associates this signed 32-bit integer key with 64-bit floating-point [value]. */
    public infix fun Int.to(value: Double): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborFloat(value))

    /** Associates this signed 32-bit integer key with arbitrary-precision integer [value]. */
    public infix fun Int.to(value: BigInteger): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger.fromBigInteger(value))

    /** Associates this signed 32-bit integer key with UTF-8 text [value]. */
    public infix fun Int.to(value: String): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborTextString(value))

    /** Associates this signed 32-bit integer key with byte string [value]. */
    public infix fun Int.to(value: ByteArray): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborByteString(value))

    /** Associates this signed 32-bit integer key with Tag `0` RFC 3339 timestamp [value]. */
    @Throws(CborException::class)
    public infix fun Int.to(value: Instant): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborDateTime.encodeStandardDateTime(value))

    /** Associates this signed 32-bit integer key with Tag `32` URI [value]. */
    @Throws(CborException::class)
    public infix fun Int.to(value: URI): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborUri.encode(value))

    /** Associates this signed 32-bit integer key with Tag `30` rational [value]. */
    @Throws(CborException::class)
    public infix fun Int.to(value: CborRational): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), value.toDataItem())

    /** Associates this signed 64-bit integer key with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    public infix fun Long.to(value: CborDataItem?): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), value ?: CborSimpleValue.NULL)

    /** Associates this signed 64-bit integer key with boolean [value]. */
    public infix fun Long.to(value: Boolean): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), booleanItem(value, null))

    /** Associates this signed 64-bit integer key with signed 8-bit integer [value]. */
    public infix fun Long.to(value: Byte): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 64-bit integer key with signed 16-bit integer [value]. */
    public infix fun Long.to(value: Short): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 64-bit integer key with signed 32-bit integer [value]. */
    public infix fun Long.to(value: Int): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 64-bit integer key with signed 64-bit integer [value]. */
    public infix fun Long.to(value: Long): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 64-bit integer key with unsigned 8-bit integer [value]. */
    @JvmSynthetic
    public infix fun Long.to(value: UByte): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 64-bit integer key with unsigned 16-bit integer [value]. */
    @JvmSynthetic
    public infix fun Long.to(value: UShort): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 64-bit integer key with unsigned 32-bit integer [value]. */
    @JvmSynthetic
    public infix fun Long.to(value: UInt): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 64-bit integer key with unsigned 64-bit integer [value]. */
    @JvmSynthetic
    public infix fun Long.to(value: ULong): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this signed 64-bit integer key with 32-bit floating-point [value]. */
    public infix fun Long.to(value: Float): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborFloat(value))

    /** Associates this signed 64-bit integer key with 64-bit floating-point [value]. */
    public infix fun Long.to(value: Double): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborFloat(value))

    /** Associates this signed 64-bit integer key with arbitrary-precision integer [value]. */
    public infix fun Long.to(value: BigInteger): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger.fromBigInteger(value))

    /** Associates this signed 64-bit integer key with UTF-8 text [value]. */
    public infix fun Long.to(value: String): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborTextString(value))

    /** Associates this signed 64-bit integer key with byte string [value]. */
    public infix fun Long.to(value: ByteArray): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborByteString(value))

    /** Associates this signed 64-bit integer key with Tag `0` RFC 3339 timestamp [value]. */
    @Throws(CborException::class)
    public infix fun Long.to(value: Instant): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborDateTime.encodeStandardDateTime(value))

    /** Associates this signed 64-bit integer key with Tag `32` URI [value]. */
    @Throws(CborException::class)
    public infix fun Long.to(value: URI): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborUri.encode(value))

    /** Associates this signed 64-bit integer key with Tag `30` rational [value]. */
    @Throws(CborException::class)
    public infix fun Long.to(value: CborRational): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), value.toDataItem())

    /** Associates this unsigned 32-bit integer key with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    @JvmSynthetic
    public infix fun UInt.to(value: CborDataItem?): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), value ?: CborSimpleValue.NULL)

    /** Associates this unsigned 32-bit integer key with boolean [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: Boolean): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), booleanItem(value, null))

    /** Associates this unsigned 32-bit integer key with signed 8-bit integer [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: Byte): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 32-bit integer key with signed 16-bit integer [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: Short): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 32-bit integer key with signed 32-bit integer [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: Int): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 32-bit integer key with signed 64-bit integer [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: Long): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 32-bit integer key with unsigned 8-bit integer [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: UByte): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 32-bit integer key with unsigned 16-bit integer [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: UShort): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 32-bit integer key with unsigned 32-bit integer [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: UInt): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 32-bit integer key with unsigned 64-bit integer [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: ULong): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 32-bit integer key with 32-bit floating-point [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: Float): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborFloat(value))

    /** Associates this unsigned 32-bit integer key with 64-bit floating-point [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: Double): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborFloat(value))

    /** Associates this unsigned 32-bit integer key with arbitrary-precision integer [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: BigInteger): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger.fromBigInteger(value))

    /** Associates this unsigned 32-bit integer key with UTF-8 text [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: String): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborTextString(value))

    /** Associates this unsigned 32-bit integer key with byte string [value]. */
    @JvmSynthetic
    public infix fun UInt.to(value: ByteArray): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborByteString(value))

    /** Associates this unsigned 32-bit integer key with Tag `0` RFC 3339 timestamp [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun UInt.to(value: Instant): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborDateTime.encodeStandardDateTime(value))

    /** Associates this unsigned 32-bit integer key with Tag `32` URI [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun UInt.to(value: URI): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborUri.encode(value))

    /** Associates this unsigned 32-bit integer key with Tag `30` rational [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun UInt.to(value: CborRational): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), value.toDataItem())

    /** Associates this unsigned 64-bit integer key with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    @JvmSynthetic
    public infix fun ULong.to(value: CborDataItem?): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), value ?: CborSimpleValue.NULL)

    /** Associates this unsigned 64-bit integer key with boolean [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: Boolean): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), booleanItem(value, null))

    /** Associates this unsigned 64-bit integer key with signed 8-bit integer [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: Byte): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 64-bit integer key with signed 16-bit integer [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: Short): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 64-bit integer key with signed 32-bit integer [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: Int): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 64-bit integer key with signed 64-bit integer [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: Long): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 64-bit integer key with unsigned 8-bit integer [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: UByte): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 64-bit integer key with unsigned 16-bit integer [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: UShort): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 64-bit integer key with unsigned 32-bit integer [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: UInt): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 64-bit integer key with unsigned 64-bit integer [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: ULong): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger(value))

    /** Associates this unsigned 64-bit integer key with 32-bit floating-point [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: Float): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborFloat(value))

    /** Associates this unsigned 64-bit integer key with 64-bit floating-point [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: Double): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborFloat(value))

    /** Associates this unsigned 64-bit integer key with arbitrary-precision integer [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: BigInteger): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborInteger.fromBigInteger(value))

    /** Associates this unsigned 64-bit integer key with UTF-8 text [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: String): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborTextString(value))

    /** Associates this unsigned 64-bit integer key with byte string [value]. */
    @JvmSynthetic
    public infix fun ULong.to(value: ByteArray): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborByteString(value))

    /** Associates this unsigned 64-bit integer key with Tag `0` RFC 3339 timestamp [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun ULong.to(value: Instant): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborDateTime.encodeStandardDateTime(value))

    /** Associates this unsigned 64-bit integer key with Tag `32` URI [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun ULong.to(value: URI): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), CborUri.encode(value))

    /** Associates this unsigned 64-bit integer key with Tag `30` rational [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun ULong.to(value: CborRational): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(CborInteger(this), value.toDataItem())

    /** Associates this [CborDataItem] key with [value] (mapping `null` to [CborSimpleValue.NULL]). */
    public infix fun CborDataItem.to(value: CborDataItem?): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, value ?: CborSimpleValue.NULL)

    /** Associates this [CborDataItem] key with boolean [value]. */
    public infix fun CborDataItem.to(value: Boolean): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, booleanItem(value, null))

    /** Associates this [CborDataItem] key with signed 8-bit integer [value]. */
    public infix fun CborDataItem.to(value: Byte): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborInteger(value))

    /** Associates this [CborDataItem] key with signed 16-bit integer [value]. */
    public infix fun CborDataItem.to(value: Short): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborInteger(value))

    /** Associates this [CborDataItem] key with signed 32-bit integer [value]. */
    public infix fun CborDataItem.to(value: Int): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborInteger(value))

    /** Associates this [CborDataItem] key with signed 64-bit integer [value]. */
    public infix fun CborDataItem.to(value: Long): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborInteger(value))

    /** Associates this [CborDataItem] key with unsigned 8-bit integer [value]. */
    @JvmSynthetic
    public infix fun CborDataItem.to(value: UByte): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborInteger(value))

    /** Associates this [CborDataItem] key with unsigned 16-bit integer [value]. */
    @JvmSynthetic
    public infix fun CborDataItem.to(value: UShort): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborInteger(value))

    /** Associates this [CborDataItem] key with unsigned 32-bit integer [value]. */
    @JvmSynthetic
    public infix fun CborDataItem.to(value: UInt): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborInteger(value))

    /** Associates this [CborDataItem] key with unsigned 64-bit integer [value]. */
    @JvmSynthetic
    public infix fun CborDataItem.to(value: ULong): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborInteger(value))

    /** Associates this [CborDataItem] key with 32-bit floating-point [value]. */
    public infix fun CborDataItem.to(value: Float): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborFloat(value))

    /** Associates this [CborDataItem] key with 64-bit floating-point [value]. */
    public infix fun CborDataItem.to(value: Double): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborFloat(value))

    /** Associates this [CborDataItem] key with arbitrary-precision integer [value]. */
    public infix fun CborDataItem.to(value: BigInteger): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborInteger.fromBigInteger(value))

    /** Associates this [CborDataItem] key with UTF-8 text [value]. */
    public infix fun CborDataItem.to(value: String): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborTextString(value))

    /** Associates this [CborDataItem] key with byte string [value]. */
    public infix fun CborDataItem.to(value: ByteArray): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborByteString(value))

    /** Associates this [CborDataItem] key with Tag `0` RFC 3339 timestamp [value]. */
    @Throws(CborException::class)
    public infix fun CborDataItem.to(value: Instant): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborDateTime.encodeStandardDateTime(value))

    /** Associates this [CborDataItem] key with Tag `32` URI [value]. */
    @Throws(CborException::class)
    public infix fun CborDataItem.to(value: URI): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, CborUri.encode(value))

    /** Associates this [CborDataItem] key with Tag `30` rational [value]. */
    @Throws(CborException::class)
    public infix fun CborDataItem.to(value: CborRational): Pair<CborDataItem, CborDataItem> =
        stageDeferredTo(this, value.toDataItem())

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
        flushDeferredToPairs()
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
