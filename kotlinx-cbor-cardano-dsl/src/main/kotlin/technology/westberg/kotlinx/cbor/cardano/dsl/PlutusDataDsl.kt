package technology.westberg.kotlinx.cbor.cardano.dsl

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.cardano.PlutusData
import technology.westberg.kotlinx.cbor.dsl.CborDsl
import java.math.BigInteger

/**
 * Builds a [PlutusData] value using a pure `@CborDsl`-scoped [PlutusDataScope] block.
 *
 * @param block Pure value factory lambda returning the root [PlutusData] node.
 * @return Constructed [PlutusData] instance.
 */
public fun plutusData(block: PlutusDataScope.() -> PlutusData): PlutusData =
    PlutusDataScope.INSTANCE.block()

/**
 * Encodes this [PlutusData] node into CBOR bytes, defaulting to canonical Plutus Core CBOR encoding
 * (`encodeCanonicalToByteArray()`) when [canonical] is `true` or definite-list Plutus encoding when `false`.
 *
 * Note: 0-argument `data.encodeToByteArray()` calls resolve to the member method [PlutusData.encodeToByteArray]
 * (which preserves original wire framing on decoded instances); pass `canonical = true` or `canonical = false`
 * explicitly to select canonical vs. non-canonical definite encoding.
 *
 * @param canonical `true` (default) to emit canonical Plutus Core CBOR bytes (definite-length containers, sorted canonical maps, and 64-byte chunked >64-byte byte strings), or `false` to preserve insertion order with definite-length lists.
 * @return Serialized Plutus CBOR byte array.
 * @throws CborException If encoding fails.
 */
@Suppress("EXTENSION_SHADOWED_BY_MEMBER")
@Throws(CborException::class)
public fun PlutusData.encodeToByteArray(canonical: Boolean = true): ByteArray =
    if (canonical) {
        encodeCanonicalToByteArray()
    } else {
        encodeToByteArray(indefiniteNonEmptyLists = false)
    }

/**
 * Pure `@CborDsl` value factory scope for constructing standalone [PlutusData] nodes
 * (`constr`, `list`, `map`, `int`, `bytes`, `hexBytes`) without mutating any enclosing builder.
 */
@CborDsl
public class PlutusDataScope internal constructor() {
    /**
     * Builds a [PlutusData.Constr] node with non-negative 64-bit constructor [alternative] and optional fields populated by [block].
     *
     * @param alternative Non-negative constructor alternative index (`0` through `Long.MAX_VALUE`; use the [ULong] overload for full unsigned 64-bit alternatives).
     * @param block Optional list builder lambda appending constructor fields.
     * @return Constructed [PlutusData.Constr].
     * @throws IllegalArgumentException If [alternative] is negative.
     */
    @JvmOverloads
    public fun constr(
        alternative: Long,
        block: PlutusListBuilder.() -> Unit = {},
    ): PlutusData.Constr {
        require(alternative >= 0L) { "PlutusData.Constr alternative must be non-negative, got $alternative" }
        val builder = PlutusListBuilder()
        builder.block()
        return PlutusData.Constr(alternative, builder.buildElements())
    }

    /**
     * Builds a [PlutusData.Constr] node with unsigned 64-bit constructor [alternative] and optional fields populated by [block].
     *
     * @param alternative Unsigned 64-bit constructor alternative index.
     * @param block Optional list builder lambda appending constructor fields.
     * @return Constructed [PlutusData.Constr].
     */
    @JvmSynthetic
    public fun constr(
        alternative: ULong,
        block: PlutusListBuilder.() -> Unit = {},
    ): PlutusData.Constr {
        val builder = PlutusListBuilder()
        builder.block()
        val builtFields = builder.buildElements()
        return if (alternative <= Long.MAX_VALUE.toULong()) {
            PlutusData.Constr(alternative.toLong(), builtFields)
        } else {
            PlutusData.constrUnsigned(alternative.toString(), builtFields)
        }
    }

    /**
     * Builds a [PlutusData.Constr] node with unsigned 64-bit [BigInteger] constructor [alternative] (`0` through `2^64 - 1`)
     * and optional fields populated by [block].
     *
     * @param alternative Unsigned 64-bit constructor alternative index (`0` through `18446744073709551615`).
     * @param block Optional list builder lambda appending constructor fields.
     * @return Constructed [PlutusData.Constr].
     * @throws IllegalArgumentException If [alternative] is negative or exceeds `2^64 - 1`.
     */
    @JvmOverloads
    public fun constr(
        alternative: BigInteger,
        block: PlutusListBuilder.() -> Unit = {},
    ): PlutusData.Constr {
        val builder = PlutusListBuilder()
        builder.block()
        return PlutusData.Constr(alternative, builder.buildElements())
    }

    /**
     * Builds a [PlutusData.List] node whose elements are populated by [block].
     *
     * @param block List builder lambda appending [PlutusData] elements.
     * @return Constructed [PlutusData.List].
     */
    public fun list(block: PlutusListBuilder.() -> Unit): PlutusData.List {
        val builder = PlutusListBuilder()
        builder.block()
        return PlutusData.List(builder.buildElements())
    }

    /**
     * Builds a [PlutusData.Map] node whose ordered key-value pairs are populated by [block].
     *
     * Preserves exact insertion order and duplicate keys per [PlutusData.Map].
     *
     * @param block Map builder lambda appending key-value pairs.
     * @return Constructed [PlutusData.Map].
     */
    public fun map(block: PlutusMapBuilder.() -> Unit): PlutusData.Map {
        val builder = PlutusMapBuilder()
        builder.block()
        return PlutusData.Map(builder.buildEntries())
    }

    /**
     * Creates a [PlutusData.Int] from signed 64-bit [value].
     *
     * @param value Signed 64-bit integer value.
     * @return Constructed [PlutusData.Int].
     */
    public fun int(value: Long): PlutusData.Int = PlutusData.Int(value)

    /**
     * Creates a [PlutusData.Int] from signed 32-bit [value].
     *
     * @param value Signed 32-bit integer value.
     * @return Constructed [PlutusData.Int].
     */
    public fun int(value: Int): PlutusData.Int = PlutusData.Int(value.toLong())

    /**
     * Creates an arbitrary-precision [PlutusData.Int] from [value].
     *
     * @param value Arbitrary-precision integer value.
     * @return Constructed [PlutusData.Int].
     */
    public fun int(value: BigInteger): PlutusData.Int = PlutusData.Int(value)

    /**
     * Creates a [PlutusData.Bytes] wrapping [value] (automatically chunked into `<= 64`-byte segments when encoded on the wire).
     *
     * @param value Raw byte array payload.
     * @return Constructed [PlutusData.Bytes].
     */
    public fun bytes(value: ByteArray): PlutusData.Bytes = PlutusData.Bytes(value)

    /**
     * Encodes [utf8] as UTF-8 bytes into a [PlutusData.Bytes] node.
     *
     * @param utf8 UTF-8 string to encode.
     * @return Constructed [PlutusData.Bytes].
     */
    public fun bytes(utf8: String): PlutusData.Bytes = PlutusData.Bytes(utf8.encodeToByteArray())

    /**
     * Decodes even-length hexadecimal string [hex] into a [PlutusData.Bytes] node.
     *
     * @param hex Even-length hexadecimal string (without `0x` prefix).
     * @return Constructed [PlutusData.Bytes].
     * @throws IllegalArgumentException If [hex] has odd length or contains non-hexadecimal characters.
     */
    @OptIn(ExperimentalStdlibApi::class)
    public fun hexBytes(hex: String): PlutusData.Bytes = PlutusData.Bytes(hex.hexToByteArray())

    internal companion object {
        internal val INSTANCE: PlutusDataScope = PlutusDataScope()
    }
}

/**
 * Imperative `@CborDsl` list builder used inside [PlutusDataScope.constr] and [PlutusDataScope.list].
 *
 * Every method returns [Unit] and appends directly to this list (`int(42)`, `bytes("abc")`, `hexBytes("deadbeef")`,
 * `constr(0L) { ... }`, `list { ... }`, `map { ... }`, `add(node)`, `addAll(nodes)`). To construct reusable
 * standalone nodes without mutating this list, use top-level [plutusData].
 */
@CborDsl
public class PlutusListBuilder internal constructor() {
    private val elements: MutableList<PlutusData> = mutableListOf()

    /**
     * Appends [node] to this Plutus list.
     *
     * @param node [PlutusData] element to append.
     */
    public fun add(node: PlutusData) {
        elements.add(node)
    }

    /**
     * Appends all [PlutusData] items from [nodes] to this Plutus list.
     *
     * @param nodes Sequence of [PlutusData] elements to append.
     */
    public fun addAll(nodes: Iterable<PlutusData>) {
        elements.addAll(nodes)
    }

    /**
     * Builds a [PlutusData.Constr] with non-negative 64-bit [alternative] and appends it to this list.
     *
     * @param alternative Non-negative constructor alternative index (`0` through `Long.MAX_VALUE`).
     * @param block Optional list builder lambda appending constructor fields.
     * @throws IllegalArgumentException If [alternative] is negative.
     */
    @JvmOverloads
    public fun constr(
        alternative: Long,
        block: PlutusListBuilder.() -> Unit = {},
    ) {
        elements.add(PlutusDataScope.INSTANCE.constr(alternative, block))
    }

    /**
     * Builds a [PlutusData.Constr] with unsigned 64-bit [alternative] and appends it to this list.
     *
     * @param alternative Unsigned 64-bit constructor alternative index.
     * @param block Optional list builder lambda appending constructor fields.
     */
    @JvmSynthetic
    public fun constr(
        alternative: ULong,
        block: PlutusListBuilder.() -> Unit = {},
    ) {
        elements.add(PlutusDataScope.INSTANCE.constr(alternative, block))
    }

    /**
     * Builds a [PlutusData.Constr] with unsigned 64-bit [BigInteger] [alternative] and appends it to this list.
     *
     * @param alternative Unsigned 64-bit constructor alternative index (`0` through `2^64 - 1`).
     * @param block Optional list builder lambda appending constructor fields.
     * @throws IllegalArgumentException If [alternative] is negative or exceeds `2^64 - 1`.
     */
    @JvmOverloads
    public fun constr(
        alternative: BigInteger,
        block: PlutusListBuilder.() -> Unit = {},
    ) {
        elements.add(PlutusDataScope.INSTANCE.constr(alternative, block))
    }

    /**
     * Builds a nested [PlutusData.List] and appends it to this list.
     *
     * @param block List builder lambda appending nested [PlutusData] elements.
     */
    public fun list(block: PlutusListBuilder.() -> Unit) {
        elements.add(PlutusDataScope.INSTANCE.list(block))
    }

    /**
     * Builds a nested [PlutusData.Map] and appends it to this list.
     *
     * @param block Map builder lambda appending nested key-value entries.
     */
    public fun map(block: PlutusMapBuilder.() -> Unit) {
        elements.add(PlutusDataScope.INSTANCE.map(block))
    }

    /** Appends signed 64-bit [value] as a [PlutusData.Int]. */
    public fun int(value: Long) {
        elements.add(PlutusData.Int(value))
    }

    /** Appends signed 32-bit [value] as a [PlutusData.Int]. */
    public fun int(value: Int) {
        elements.add(PlutusData.Int(value.toLong()))
    }

    /** Appends arbitrary-precision [value] as a [PlutusData.Int]. */
    public fun int(value: BigInteger) {
        elements.add(PlutusData.Int(value))
    }

    /** Appends raw byte array [value] as a [PlutusData.Bytes]. */
    public fun bytes(value: ByteArray) {
        elements.add(PlutusData.Bytes(value))
    }

    /** Appends UTF-8 string [utf8] as a [PlutusData.Bytes]. */
    public fun bytes(utf8: String) {
        elements.add(PlutusData.Bytes(utf8.encodeToByteArray()))
    }

    /** Decodes even-length hexadecimal string [hex] and appends it as a [PlutusData.Bytes]. */
    @OptIn(ExperimentalStdlibApi::class)
    public fun hexBytes(hex: String) {
        elements.add(PlutusData.Bytes(hex.hexToByteArray()))
    }

    internal fun buildElements(): List<PlutusData> = elements.toList()
}

/**
 * Imperative `@CborDsl` map builder used inside [PlutusDataScope.map] and [PlutusListBuilder.map].
 *
 * Preserves exact insertion order and duplicate keys per [PlutusData.Map]. Every mutator returns [Unit];
 * use `put(key, value)` with standalone [plutusData] values or `entry({ ... }, { ... })` with scoped value blocks.
 */
@CborDsl
public class PlutusMapBuilder internal constructor() {
    private val entries: MutableList<Pair<PlutusData, PlutusData>> = mutableListOf()

    /**
     * Appends `(key, value)` to this Plutus map, preserving insertion order and duplicate keys.
     *
     * @param key [PlutusData] entry key.
     * @param value [PlutusData] entry value.
     */
    public fun put(
        key: PlutusData,
        value: PlutusData,
    ) {
        entries.add(Pair(key, value))
    }

    /**
     * Appends all `(key, value)` pairs from [pairs] to this Plutus map in iteration order.
     *
     * @param pairs Sequence of [PlutusData] key-value pairs.
     */
    public fun putAll(pairs: Iterable<Pair<PlutusData, PlutusData>>) {
        entries.addAll(pairs)
    }

    /**
     * Appends `(key, value)` to this Plutus map, preserving insertion order and duplicate keys.
     *
     * @param key [PlutusData] entry key.
     * @param value [PlutusData] entry value.
     */
    public fun entry(
        key: PlutusData,
        value: PlutusData,
    ) {
        entries.add(Pair(key, value))
    }

    /**
     * Appends an entry whose key is [key] and whose value is constructed inside a pure [PlutusDataScope].
     *
     * @param key [PlutusData] entry key.
     * @param valueBlock Pure [PlutusDataScope] lambda producing the entry value.
     */
    public fun entry(
        key: PlutusData,
        valueBlock: PlutusDataScope.() -> PlutusData,
    ) {
        entries.add(Pair(key, PlutusDataScope.INSTANCE.valueBlock()))
    }

    /**
     * Appends an entry whose key and value are constructed inside pure [PlutusDataScope] blocks.
     *
     * @param keyBlock Pure [PlutusDataScope] lambda producing the entry key.
     * @param valueBlock Pure [PlutusDataScope] lambda producing the entry value.
     */
    public fun entry(
        keyBlock: PlutusDataScope.() -> PlutusData,
        valueBlock: PlutusDataScope.() -> PlutusData,
    ) {
        entries.add(Pair(PlutusDataScope.INSTANCE.keyBlock(), PlutusDataScope.INSTANCE.valueBlock()))
    }

    /**
     * Disallows infix `to` inside [PlutusMapBuilder] so stray `key to value` statements fail compilation
     * instead of silently creating and discarding `kotlin.Pair` instances.
     *
     * @param K Key type.
     * @param V Value type.
     * @param value Unused right-hand value.
     * @return Never returns.
     */
    @Deprecated(
        message = "Infix 'to' is not supported inside PlutusMapBuilder; use put(key, value) or entry({ ... }, { ... }) instead.",
        level = DeprecationLevel.ERROR,
    )
    @JvmSynthetic
    public infix fun <K, V> K.to(value: V): Nothing =
        throw UnsupportedOperationException("Use put(key, value) or entry({ ... }, { ... }) instead of infix 'to'")

    internal fun buildEntries(): List<Pair<PlutusData, PlutusData>> = entries.toList()
}
