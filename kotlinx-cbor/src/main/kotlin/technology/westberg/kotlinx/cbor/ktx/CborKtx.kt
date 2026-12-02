package technology.westberg.kotlinx.cbor.ktx

import technology.westberg.kotlinx.cbor.CanonicalSortOrder
import technology.westberg.kotlinx.cbor.canonical.CanonicalMapStager
import technology.westberg.kotlinx.cbor.canonical.normalizeTagChain
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import java.math.BigInteger

/**
 * Scope marker for CBOR container builders ([cborArray] and [cborMap]), preventing nested
 * builder blocks from accidentally invoking mutators on enclosing builders.
 */
@DslMarker
@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE)
public annotation class CborDsl

/**
 * Scoped builder for constructing a [CborArray] from Kotlin primitives, strings, byte arrays,
 * tagged items, and nested containers.
 */
@CborDsl
public class CborArrayBuilder internal constructor(
    private val items: MutableList<CborDataItem> = mutableListOf(),
) {
    public fun add(item: CborDataItem): Boolean = items.add(item)

    public fun addAll(elements: Iterable<CborDataItem>): Boolean = items.addAll(elements)

    @JvmOverloads
    public fun add(
        value: Boolean,
        tag: CborTag? = null,
    ): Boolean =
        items.add(
            if (tag == null) {
                if (value) {
                    CborSimpleValue.TRUE
                } else {
                    CborSimpleValue.FALSE
                }
            } else {
                CborSimpleValue(value, tag)
            }
        )

    @JvmOverloads
    public fun add(
        value: Byte,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    @JvmOverloads
    public fun add(
        value: Short,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    @JvmOverloads
    public fun add(
        value: Int,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    @JvmOverloads
    public fun add(
        value: Long,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    @JvmSynthetic
    public fun add(
        value: UByte,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    @JvmSynthetic
    public fun add(
        value: UShort,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    @JvmSynthetic
    public fun add(
        value: UInt,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    @JvmSynthetic
    public fun add(
        value: ULong,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger(value, tag))

    @JvmOverloads
    public fun add(
        value: Float,
        tag: CborTag? = null,
    ): Boolean = items.add(CborFloat(value, tag = tag))

    @JvmOverloads
    public fun add(
        value: Double,
        tag: CborTag? = null,
    ): Boolean = items.add(CborFloat(value, tag = tag))

    @JvmOverloads
    public fun add(
        value: BigInteger,
        tag: CborTag? = null,
    ): Boolean = items.add(CborInteger.fromBigInteger(value, tag))

    @JvmOverloads
    public fun add(
        value: String,
        tag: CborTag? = null,
    ): Boolean = items.add(CborTextString(value, tag))

    @JvmOverloads
    public fun add(
        value: ByteArray,
        tag: CborTag? = null,
    ): Boolean = items.add(CborByteString(value, tag))

    @JvmOverloads
    public fun addNull(tag: CborTag? = null): Boolean =
        items.add(if (tag == null) CborSimpleValue.NULL else CborSimpleValue(CborSimpleValueType.NULL, tag))

    @JvmOverloads
    public fun addUndefined(tag: CborTag? = null): Boolean =
        items.add(if (tag == null) CborSimpleValue.UNDEFINED else CborSimpleValue(CborSimpleValueType.UNDEFINED, tag))

    @JvmOverloads
    public fun addArray(
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): Boolean = items.add(cborArray(tag = tag, chunked = chunked, block = block))

    @JvmOverloads
    public fun addMap(
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): Boolean = items.add(cborMap(tag = tag, block = block))

    public fun addMap(
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): Boolean = items.add(cborMap(tag = tag, chunked = chunked, block = block))

    @JvmOverloads
    public fun addMap(
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): Boolean = items.add(cborMap(canonical = canonical, tag = tag, chunked = chunked, block = block))

    public fun addMap(
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): Boolean = items.add(cborMap(sortOrder = sortOrder, tag = tag, block = block))

    @JvmSynthetic
    internal fun build(
        tag: CborTag?,
        chunked: Boolean,
    ): CborArray = CborArray(items = items, tag = tag, chunked = chunked)
}

/**
 * Scoped builder for constructing a [CborMap] from `CborDataItem`, `String`, or `Long` keys and
 * Kotlin primitives, strings, byte arrays, nested containers, or `Pair<CborDataItem, CborDataItem>` entries.
 */
@CborDsl
public class CborMapBuilder private constructor(
    private val plainItems: MutableMap<CborDataItem, CborDataItem>?,
    private val canonicalStager: CanonicalMapStager?,
) {
    internal constructor(plainItems: MutableMap<CborDataItem, CborDataItem>) : this(
        plainItems = plainItems,
        canonicalStager = null,
    )

    internal constructor(sortOrder: CanonicalSortOrder) : this(
        plainItems = null,
        canonicalStager = CanonicalMapStager(sortOrder),
    )

    /** Adds a `(key, value)` pair to this map, preserving compatibility with pair-based builder call sites. */
    public fun add(entry: Pair<CborDataItem, CborDataItem>) {
        put(entry.first, entry.second)
    }

    public fun putAll(entries: Iterable<Pair<CborDataItem, CborDataItem>>) {
        val stager = canonicalStager
        if (stager != null) {
            stager.putAll(entries)
            return
        }
        val target = plainItems!!
        for ((k, v) in entries) {
            target[k] = v
        }
    }

    public fun putAll(map: Map<out CborDataItem, CborDataItem>) {
        val stager = canonicalStager
        if (stager != null) {
            stager.putAll(map)
            return
        }
        plainItems!!.putAll(map)
    }

    // --- CborDataItem keys ---

    public fun put(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? =
        if (canonicalStager != null) {
            canonicalStager.put(key, value)
        } else {
            plainItems!!.put(key, value)
        }

    @JvmOverloads
    public fun put(
        key: CborDataItem,
        value: Boolean,
        tag: CborTag? = null,
    ): CborDataItem? =
        put(
            key,
            if (tag == null) {
                if (value) {
                    CborSimpleValue.TRUE
                } else {
                    CborSimpleValue.FALSE
                }
            } else {
                CborSimpleValue(value, tag)
            },
        )

    @JvmOverloads
    public fun put(key: CborDataItem, value: Byte, tag: CborTag? = null): CborDataItem? = put(key, CborInteger(value, tag))

    @JvmOverloads
    public fun put(key: CborDataItem, value: Short, tag: CborTag? = null): CborDataItem? = put(key, CborInteger(value, tag))

    @JvmOverloads
    public fun put(key: CborDataItem, value: Int, tag: CborTag? = null): CborDataItem? = put(key, CborInteger(value, tag))

    @JvmOverloads
    public fun put(key: CborDataItem, value: Long, tag: CborTag? = null): CborDataItem? = put(key, CborInteger(value, tag))

    @JvmSynthetic
    public fun put(key: CborDataItem, value: UByte, tag: CborTag? = null): CborDataItem? = put(key, CborInteger(value, tag))

    @JvmSynthetic
    public fun put(key: CborDataItem, value: UShort, tag: CborTag? = null): CborDataItem? = put(key, CborInteger(value, tag))

    @JvmSynthetic
    public fun put(key: CborDataItem, value: UInt, tag: CborTag? = null): CborDataItem? = put(key, CborInteger(value, tag))

    @JvmSynthetic
    public fun put(key: CborDataItem, value: ULong, tag: CborTag? = null): CborDataItem? = put(key, CborInteger(value, tag))

    @JvmOverloads
    public fun put(key: CborDataItem, value: Float, tag: CborTag? = null): CborDataItem? = put(key, CborFloat(value, tag = tag))

    @JvmOverloads
    public fun put(key: CborDataItem, value: Double, tag: CborTag? = null): CborDataItem? = put(key, CborFloat(value, tag = tag))

    @JvmOverloads
    public fun put(key: CborDataItem, value: BigInteger, tag: CborTag? = null): CborDataItem? =
        put(key, CborInteger.fromBigInteger(value, tag))

    @JvmOverloads
    public fun put(key: CborDataItem, value: String, tag: CborTag? = null): CborDataItem? = put(key, CborTextString(value, tag))

    @JvmOverloads
    public fun put(key: CborDataItem, value: ByteArray, tag: CborTag? = null): CborDataItem? = put(key, CborByteString(value, tag))

    @JvmOverloads
    public fun putNull(key: CborDataItem, tag: CborTag? = null): CborDataItem? =
        put(key, if (tag == null) CborSimpleValue.NULL else CborSimpleValue(CborSimpleValueType.NULL, tag))

    @JvmOverloads
    public fun putUndefined(key: CborDataItem, tag: CborTag? = null): CborDataItem? =
        put(key, if (tag == null) CborSimpleValue.UNDEFINED else CborSimpleValue(CborSimpleValueType.UNDEFINED, tag))

    public operator fun set(key: CborDataItem, value: CborDataItem) {
        put(key, value)
    }

    public operator fun set(key: CborDataItem, value: Boolean) {
        put(key, value)
    }

    public operator fun set(key: CborDataItem, value: Byte) {
        put(key, value)
    }

    public operator fun set(key: CborDataItem, value: Short) {
        put(key, value)
    }

    public operator fun set(key: CborDataItem, value: Int) {
        put(key, value)
    }

    public operator fun set(key: CborDataItem, value: Long) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: CborDataItem, value: UByte) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: CborDataItem, value: UShort) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: CborDataItem, value: UInt) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: CborDataItem, value: ULong) {
        put(key, value)
    }

    public operator fun set(key: CborDataItem, value: Float) {
        put(key, value)
    }

    public operator fun set(key: CborDataItem, value: Double) {
        put(key, value)
    }

    public operator fun set(key: CborDataItem, value: BigInteger) {
        put(key, value)
    }

    public operator fun set(key: CborDataItem, value: String) {
        put(key, value)
    }

    public operator fun set(key: CborDataItem, value: ByteArray) {
        put(key, value)
    }

    // --- String keys ---

    public fun put(key: String, value: CborDataItem): CborDataItem? = put(CborTextString(key), value)

    @JvmOverloads
    public fun put(key: String, value: Boolean, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmOverloads
    public fun put(key: String, value: Byte, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmOverloads
    public fun put(key: String, value: Short, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmOverloads
    public fun put(key: String, value: Int, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmOverloads
    public fun put(key: String, value: Long, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmSynthetic
    public fun put(key: String, value: UByte, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmSynthetic
    public fun put(key: String, value: UShort, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmSynthetic
    public fun put(key: String, value: UInt, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmSynthetic
    public fun put(key: String, value: ULong, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmOverloads
    public fun put(key: String, value: Float, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmOverloads
    public fun put(key: String, value: Double, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmOverloads
    public fun put(key: String, value: BigInteger, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmOverloads
    public fun put(key: String, value: String, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmOverloads
    public fun put(key: String, value: ByteArray, tag: CborTag? = null): CborDataItem? = put(CborTextString(key), value, tag)

    @JvmOverloads
    public fun putNull(key: String, tag: CborTag? = null): CborDataItem? = putNull(CborTextString(key), tag)

    @JvmOverloads
    public fun putUndefined(key: String, tag: CborTag? = null): CborDataItem? = putUndefined(CborTextString(key), tag)

    public operator fun set(key: String, value: CborDataItem) {
        put(key, value)
    }

    public operator fun set(key: String, value: Boolean) {
        put(key, value)
    }

    public operator fun set(key: String, value: Byte) {
        put(key, value)
    }

    public operator fun set(key: String, value: Short) {
        put(key, value)
    }

    public operator fun set(key: String, value: Int) {
        put(key, value)
    }

    public operator fun set(key: String, value: Long) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: String, value: UByte) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: String, value: UShort) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: String, value: UInt) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: String, value: ULong) {
        put(key, value)
    }

    public operator fun set(key: String, value: Float) {
        put(key, value)
    }

    public operator fun set(key: String, value: Double) {
        put(key, value)
    }

    public operator fun set(key: String, value: BigInteger) {
        put(key, value)
    }

    public operator fun set(key: String, value: String) {
        put(key, value)
    }

    public operator fun set(key: String, value: ByteArray) {
        put(key, value)
    }

    // --- Long keys ---

    public fun put(key: Long, value: CborDataItem): CborDataItem? = put(CborInteger(key), value)

    @JvmOverloads
    public fun put(key: Long, value: Boolean, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Long, value: Byte, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Long, value: Short, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Long, value: Int, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Long, value: Long, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: Long, value: UByte, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: Long, value: UShort, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: Long, value: UInt, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: Long, value: ULong, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Long, value: Float, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Long, value: Double, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Long, value: BigInteger, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Long, value: String, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Long, value: ByteArray, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun putNull(key: Long, tag: CborTag? = null): CborDataItem? = putNull(CborInteger(key), tag)

    @JvmOverloads
    public fun putUndefined(key: Long, tag: CborTag? = null): CborDataItem? = putUndefined(CborInteger(key), tag)

    public operator fun set(key: Long, value: CborDataItem) {
        put(key, value)
    }

    public operator fun set(key: Long, value: Boolean) {
        put(key, value)
    }

    public operator fun set(key: Long, value: Byte) {
        put(key, value)
    }

    public operator fun set(key: Long, value: Short) {
        put(key, value)
    }

    public operator fun set(key: Long, value: Int) {
        put(key, value)
    }

    public operator fun set(key: Long, value: Long) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: Long, value: UByte) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: Long, value: UShort) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: Long, value: UInt) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: Long, value: ULong) {
        put(key, value)
    }

    public operator fun set(key: Long, value: Float) {
        put(key, value)
    }

    public operator fun set(key: Long, value: Double) {
        put(key, value)
    }

    public operator fun set(key: Long, value: BigInteger) {
        put(key, value)
    }

    public operator fun set(key: Long, value: String) {
        put(key, value)
    }

    public operator fun set(key: Long, value: ByteArray) {
        put(key, value)
    }

    // --- Int keys ---

    public fun put(key: Int, value: CborDataItem): CborDataItem? = put(CborInteger(key), value)

    @JvmOverloads
    public fun put(key: Int, value: Boolean, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Int, value: Byte, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Int, value: Short, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Int, value: Int, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Int, value: Long, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: Int, value: UByte, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: Int, value: UShort, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: Int, value: UInt, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: Int, value: ULong, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Int, value: Float, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Int, value: Double, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Int, value: BigInteger, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Int, value: String, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun put(key: Int, value: ByteArray, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmOverloads
    public fun putNull(key: Int, tag: CborTag? = null): CborDataItem? = putNull(CborInteger(key), tag)

    @JvmOverloads
    public fun putUndefined(key: Int, tag: CborTag? = null): CborDataItem? = putUndefined(CborInteger(key), tag)

    public operator fun set(key: Int, value: CborDataItem) {
        put(key, value)
    }

    public operator fun set(key: Int, value: Boolean) {
        put(key, value)
    }

    public operator fun set(key: Int, value: Byte) {
        put(key, value)
    }

    public operator fun set(key: Int, value: Short) {
        put(key, value)
    }

    public operator fun set(key: Int, value: Int) {
        put(key, value)
    }

    public operator fun set(key: Int, value: Long) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: Int, value: UByte) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: Int, value: UShort) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: Int, value: UInt) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: Int, value: ULong) {
        put(key, value)
    }

    public operator fun set(key: Int, value: Float) {
        put(key, value)
    }

    public operator fun set(key: Int, value: Double) {
        put(key, value)
    }

    public operator fun set(key: Int, value: BigInteger) {
        put(key, value)
    }

    public operator fun set(key: Int, value: String) {
        put(key, value)
    }

    public operator fun set(key: Int, value: ByteArray) {
        put(key, value)
    }

    // --- UInt keys ---

    @JvmSynthetic
    public fun put(key: UInt, value: CborDataItem): CborDataItem? = put(CborInteger(key), value)

    @JvmSynthetic
    public fun put(key: UInt, value: Boolean, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: UInt, value: Byte, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: UInt, value: Short, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: UInt, value: Int, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: UInt, value: Long, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: UInt, value: UByte, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: UInt, value: UShort, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: UInt, value: UInt, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: UInt, value: ULong, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: UInt, value: Float, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: UInt, value: Double, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: UInt, value: BigInteger, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: UInt, value: String, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: UInt, value: ByteArray, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun putNull(key: UInt, tag: CborTag? = null): CborDataItem? = putNull(CborInteger(key), tag)

    @JvmSynthetic
    public fun putUndefined(key: UInt, tag: CborTag? = null): CborDataItem? = putUndefined(CborInteger(key), tag)

    @JvmSynthetic
    public operator fun set(key: UInt, value: CborDataItem) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: Boolean) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: Byte) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: Short) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: Int) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: Long) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: UByte) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: UShort) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: UInt) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: ULong) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: Float) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: Double) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: BigInteger) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: String) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: UInt, value: ByteArray) {
        put(key, value)
    }

    // --- ULong keys ---

    @JvmSynthetic
    public fun put(key: ULong, value: CborDataItem): CborDataItem? = put(CborInteger(key), value)

    @JvmSynthetic
    public fun put(key: ULong, value: Boolean, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: ULong, value: Byte, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: ULong, value: Short, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: ULong, value: Int, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: ULong, value: Long, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: ULong, value: UByte, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: ULong, value: UShort, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: ULong, value: UInt, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: ULong, value: ULong, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: ULong, value: Float, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: ULong, value: Double, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: ULong, value: BigInteger, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: ULong, value: String, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun put(key: ULong, value: ByteArray, tag: CborTag? = null): CborDataItem? = put(CborInteger(key), value, tag)

    @JvmSynthetic
    public fun putNull(key: ULong, tag: CborTag? = null): CborDataItem? = putNull(CborInteger(key), tag)

    @JvmSynthetic
    public fun putUndefined(key: ULong, tag: CborTag? = null): CborDataItem? = putUndefined(CborInteger(key), tag)

    @JvmSynthetic
    public operator fun set(key: ULong, value: CborDataItem) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: Boolean) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: Byte) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: Short) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: Int) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: Long) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: UByte) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: UShort) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: UInt) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: ULong) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: Float) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: Double) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: BigInteger) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: String) {
        put(key, value)
    }

    @JvmSynthetic
    public operator fun set(key: ULong, value: ByteArray) {
        put(key, value)
    }

    // --- Unsigned 64-bit Java long key helpers ---

    public fun putUnsignedKey(key: Long, value: CborDataItem): CborDataItem? =
        put(CborInteger.ofUnsigned(key), value)

    @JvmOverloads
    public fun putUnsignedKey(key: Long, value: Boolean, tag: CborTag? = null): CborDataItem? =
        put(CborInteger.ofUnsigned(key), value, tag)

    @JvmOverloads
    public fun putUnsignedKey(key: Long, value: Byte, tag: CborTag? = null): CborDataItem? =
        put(CborInteger.ofUnsigned(key), value, tag)

    @JvmOverloads
    public fun putUnsignedKey(key: Long, value: Short, tag: CborTag? = null): CborDataItem? =
        put(CborInteger.ofUnsigned(key), value, tag)

    @JvmOverloads
    public fun putUnsignedKey(key: Long, value: Int, tag: CborTag? = null): CborDataItem? =
        put(CborInteger.ofUnsigned(key), value, tag)

    @JvmOverloads
    public fun putUnsignedKey(key: Long, value: Long, tag: CborTag? = null): CborDataItem? =
        put(CborInteger.ofUnsigned(key), value, tag)

    @JvmOverloads
    public fun putUnsignedKey(key: Long, value: Float, tag: CborTag? = null): CborDataItem? =
        put(CborInteger.ofUnsigned(key), value, tag)

    @JvmOverloads
    public fun putUnsignedKey(key: Long, value: Double, tag: CborTag? = null): CborDataItem? =
        put(CborInteger.ofUnsigned(key), value, tag)

    @JvmOverloads
    public fun putUnsignedKey(key: Long, value: BigInteger, tag: CborTag? = null): CborDataItem? =
        put(CborInteger.ofUnsigned(key), value, tag)

    @JvmOverloads
    public fun putUnsignedKey(key: Long, value: String, tag: CborTag? = null): CborDataItem? =
        put(CborInteger.ofUnsigned(key), value, tag)

    @JvmOverloads
    public fun putUnsignedKey(key: Long, value: ByteArray, tag: CborTag? = null): CborDataItem? =
        put(CborInteger.ofUnsigned(key), value, tag)

    // --- Nested container builders ---

    @JvmOverloads
    public fun putArray(
        key: CborDataItem,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborDataItem? = put(key, cborArray(tag = tag, chunked = chunked, block = block))

    @JvmOverloads
    public fun putArray(
        key: String,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborDataItem? = putArray(CborTextString(key), tag = tag, chunked = chunked, block = block)

    @JvmOverloads
    public fun putArray(
        key: Int,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborDataItem? = putArray(CborInteger(key), tag = tag, chunked = chunked, block = block)

    @JvmOverloads
    public fun putArray(
        key: Long,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborDataItem? = putArray(CborInteger(key), tag = tag, chunked = chunked, block = block)

    @JvmSynthetic
    public fun putArray(
        key: UInt,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborDataItem? = putArray(CborInteger(key), tag = tag, chunked = chunked, block = block)

    @JvmSynthetic
    public fun putArray(
        key: ULong,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborArrayBuilder.() -> Unit,
    ): CborDataItem? = putArray(CborInteger(key), tag = tag, chunked = chunked, block = block)

    @JvmOverloads
    public fun putMap(
        key: CborDataItem,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = put(key, cborMap(tag = tag, block = block))

    public fun putMap(
        key: CborDataItem,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = put(key, cborMap(tag = tag, chunked = chunked, block = block))

    @JvmOverloads
    public fun putMap(
        key: CborDataItem,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = put(key, cborMap(canonical = canonical, tag = tag, chunked = chunked, block = block))

    @JvmOverloads
    public fun putMap(
        key: String,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborTextString(key), tag = tag, block = block)

    public fun putMap(
        key: String,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborTextString(key), tag = tag, chunked = chunked, block = block)

    @JvmOverloads
    public fun putMap(
        key: String,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborTextString(key), canonical = canonical, tag = tag, chunked = chunked, block = block)

    @JvmOverloads
    public fun putMap(
        key: Int,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag = tag, block = block)

    public fun putMap(
        key: Int,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag = tag, chunked = chunked, block = block)

    @JvmOverloads
    public fun putMap(
        key: Int,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), canonical = canonical, tag = tag, chunked = chunked, block = block)

    @JvmOverloads
    public fun putMap(
        key: Long,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag = tag, block = block)

    public fun putMap(
        key: Long,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag = tag, chunked = chunked, block = block)

    @JvmOverloads
    public fun putMap(
        key: Long,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), canonical = canonical, tag = tag, chunked = chunked, block = block)

    @JvmSynthetic
    public fun putMap(
        key: UInt,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag = tag, block = block)

    @JvmSynthetic
    public fun putMap(
        key: UInt,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag = tag, chunked = chunked, block = block)

    @JvmSynthetic
    public fun putMap(
        key: UInt,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), canonical = canonical, tag = tag, chunked = chunked, block = block)

    @JvmSynthetic
    public fun putMap(
        key: ULong,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag = tag, block = block)

    @JvmSynthetic
    public fun putMap(
        key: ULong,
        tag: CborTag? = null,
        chunked: Boolean,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), tag = tag, chunked = chunked, block = block)

    @JvmSynthetic
    public fun putMap(
        key: ULong,
        canonical: Boolean,
        tag: CborTag? = null,
        chunked: Boolean = false,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), canonical = canonical, tag = tag, chunked = chunked, block = block)

    public fun putMap(
        key: CborDataItem,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = put(key, cborMap(sortOrder = sortOrder, tag = tag, block = block))

    public fun putMap(
        key: String,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborTextString(key), sortOrder = sortOrder, tag = tag, block = block)

    public fun putMap(
        key: Int,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), sortOrder = sortOrder, tag = tag, block = block)

    public fun putMap(
        key: Long,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), sortOrder = sortOrder, tag = tag, block = block)

    @JvmSynthetic
    public fun putMap(
        key: UInt,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), sortOrder = sortOrder, tag = tag, block = block)

    @JvmSynthetic
    public fun putMap(
        key: ULong,
        sortOrder: CanonicalSortOrder,
        tag: CborTag? = null,
        block: CborMapBuilder.() -> Unit,
    ): CborDataItem? = putMap(CborInteger(key), sortOrder = sortOrder, tag = tag, block = block)

    @JvmSynthetic
    internal fun build(
        tag: CborTag?,
        chunked: Boolean,
    ): CborMap {
        val backing: MutableMap<CborDataItem, CborDataItem> =
            canonicalStager?.build() ?: plainItems!!
        return CborMap.owned(items = backing, tag = tag, chunked = chunked)
    }
}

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

@JvmOverloads
public fun cborMap(
    tag: CborTag? = null,
    block: CborMapBuilder.() -> Unit,
): CborMap = cborMap(canonical = true, tag = tag, chunked = false, block = block)

public fun cborMap(
    tag: CborTag? = null,
    chunked: Boolean,
    block: CborMapBuilder.() -> Unit,
): CborMap = cborMap(canonical = !chunked, tag = tag, chunked = chunked, block = block)

@JvmOverloads
public fun cborMap(
    canonical: Boolean,
    tag: CborTag? = null,
    chunked: Boolean = false,
    block: CborMapBuilder.() -> Unit,
): CborMap {
    require(!(canonical && chunked)) {
        "Canonical CBOR maps cannot use indefinite-length (chunked) encoding"
    }
    val builder =
        if (canonical) {
            CborMapBuilder(CanonicalSortOrder.CORE_DETERMINISTIC)
        } else {
            CborMapBuilder(mutableMapOf())
        }
    builder.block()
    return builder.build(
        tag = if (canonical) normalizeTagChain(tag) else tag,
        chunked = chunked,
    )
}

@JvmOverloads
public fun cborMap(
    sortOrder: CanonicalSortOrder,
    tag: CborTag? = null,
    block: CborMapBuilder.() -> Unit,
): CborMap {
    val builder = CborMapBuilder(sortOrder)
    builder.block()
    return builder.build(tag = normalizeTagChain(tag), chunked = false)
}
