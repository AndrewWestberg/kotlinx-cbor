package technology.westberg.kotlinx.cbor.cardano.dsl

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.cardano.PlutusData
import java.math.BigInteger

/**
 * Builds a [PlutusData] value using a `@CardanoCborDsl`-scoped [PlutusDataScope] block.
 *
 * @param block Scoped builder lambda returning the root [PlutusData] node.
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
 * `@CardanoCborDsl` factory scope for constructing [PlutusData] nodes (`constr`, `list`, `map`, `int`, `bytes`, `hexBytes`).
 */
@CardanoCborDsl
public open class PlutusDataScope internal constructor() {
    /**
     * Builds a [PlutusData.Constr] node with non-negative 64-bit constructor [alternative] and optional fields populated by [block].
     *
     * @param alternative Non-negative constructor alternative index (`0` through `Long.MAX_VALUE`; use the [ULong] overload for full unsigned 64-bit alternatives).
     * @param block Optional list builder lambda appending constructor fields.
     * @return Constructed [PlutusData.Constr].
     * @throws IllegalArgumentException If [alternative] is negative.
     */
    @JvmOverloads
    public open fun constr(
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
    public open fun constr(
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
    public open fun constr(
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
    public open fun list(block: PlutusListBuilder.() -> Unit): PlutusData.List {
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
    public open fun map(block: PlutusMapBuilder.() -> Unit): PlutusData.Map {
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
    public open fun int(value: Long): PlutusData.Int = PlutusData.Int(value)

    /**
     * Creates a [PlutusData.Int] from signed 32-bit [value].
     *
     * @param value Signed 32-bit integer value.
     * @return Constructed [PlutusData.Int].
     */
    public open fun int(value: Int): PlutusData.Int = PlutusData.Int(value.toLong())

    /**
     * Creates an arbitrary-precision [PlutusData.Int] from [value].
     *
     * @param value Arbitrary-precision integer value.
     * @return Constructed [PlutusData.Int].
     */
    public open fun int(value: BigInteger): PlutusData.Int = PlutusData.Int(value)

    /**
     * Creates a [PlutusData.Bytes] wrapping [value] (automatically chunked into `<= 64`-byte segments when encoded on the wire).
     *
     * @param value Raw byte array payload.
     * @return Constructed [PlutusData.Bytes].
     */
    public open fun bytes(value: ByteArray): PlutusData.Bytes = PlutusData.Bytes(value)

    /**
     * Encodes [utf8] as UTF-8 bytes into a [PlutusData.Bytes] node.
     *
     * @param utf8 UTF-8 string to encode.
     * @return Constructed [PlutusData.Bytes].
     */
    public open fun bytes(utf8: String): PlutusData.Bytes = PlutusData.Bytes(utf8.encodeToByteArray())

    /**
     * Decodes even-length hexadecimal string [hex] into a [PlutusData.Bytes] node.
     *
     * @param hex Even-length hexadecimal string (without `0x` prefix).
     * @return Constructed [PlutusData.Bytes].
     * @throws IllegalArgumentException If [hex] has odd length or contains non-hexadecimal characters.
     */
    @OptIn(ExperimentalStdlibApi::class)
    public open fun hexBytes(hex: String): PlutusData.Bytes = PlutusData.Bytes(hex.hexToByteArray())

    internal companion object {
        internal val INSTANCE: PlutusDataScope = PlutusDataScope()
    }
}

/**
 * `@CardanoCborDsl` list builder used inside [PlutusDataScope.constr] and [PlutusDataScope.list].
 *
 * Factory methods ([constr], [list], [map], [int], [bytes], [hexBytes]) append the newly created node
 * to this list AND return it. Applying unary `+` to a node just created by one of this builder's own
 * factory methods (`+int(42)`) is deduplicated by reference identity so both `int(42)` and `+int(42)`
 * insert exactly once, while `+existingNode` on a pre-existing [PlutusData] reference appends it on every call.
 */
@CardanoCborDsl
public class PlutusListBuilder internal constructor() : PlutusDataScope() {
    private val elements: MutableList<PlutusData> = mutableListOf()
    private var lastAutoAdded: PlutusData? = null

    private fun <T : PlutusData> recordAutoAdded(node: T): T {
        elements.add(node)
        lastAutoAdded = node
        return node
    }

    /**
     * Appends [node] to this Plutus list.
     *
     * @param node [PlutusData] element to append.
     * @return [node] for chaining or inspection.
     */
    public fun add(node: PlutusData): PlutusData {
        lastAutoAdded = null
        elements.add(node)
        return node
    }

    /**
     * Appends all [PlutusData] items from [nodes] to this Plutus list.
     *
     * @param nodes Sequence of [PlutusData] elements to append.
     */
    public fun addAll(nodes: Iterable<PlutusData>) {
        lastAutoAdded = null
        elements.addAll(nodes)
    }

    /**
     * Appends this [PlutusData] node to the enclosing list (deduplicating `+int(...)` when the receiver was just auto-added).
     *
     * @return This [PlutusData] node.
     */
    public operator fun PlutusData.unaryPlus(): PlutusData {
        if (this === lastAutoAdded) {
            lastAutoAdded = null
            return this
        }
        lastAutoAdded = null
        elements.add(this)
        return this
    }

    /**
     * Appends this signed 64-bit integer as a [PlutusData.Int] element.
     *
     * Note: Kotlin's built-in member `Long.unaryPlus()` shadows prefix `+42L` syntax; prefer `int(42L)` or `+int(42L)`.
     */
    @Suppress("EXTENSION_SHADOWED_BY_MEMBER")
    public operator fun Long.unaryPlus(): PlutusData.Int {
        lastAutoAdded = null
        return PlutusData.Int(this).also { elements.add(it) }
    }

    /**
     * Appends this signed 32-bit integer as a [PlutusData.Int] element.
     *
     * Note: Kotlin's built-in member `Int.unaryPlus()` shadows prefix `+42` syntax; prefer `int(42)` or `+int(42)`.
     */
    @Suppress("EXTENSION_SHADOWED_BY_MEMBER")
    public operator fun Int.unaryPlus(): PlutusData.Int {
        lastAutoAdded = null
        return PlutusData.Int(this.toLong()).also { elements.add(it) }
    }

    /** Appends this arbitrary-precision integer as a [PlutusData.Int] element. */
    public operator fun BigInteger.unaryPlus(): PlutusData.Int {
        lastAutoAdded = null
        return PlutusData.Int(this).also { elements.add(it) }
    }

    /** Appends this byte array as a [PlutusData.Bytes] element. */
    public operator fun ByteArray.unaryPlus(): PlutusData.Bytes {
        lastAutoAdded = null
        return PlutusData.Bytes(this).also { elements.add(it) }
    }

    /** Appends this UTF-8 string encoded as a [PlutusData.Bytes] element. */
    public operator fun String.unaryPlus(): PlutusData.Bytes {
        lastAutoAdded = null
        return PlutusData.Bytes(this.encodeToByteArray()).also { elements.add(it) }
    }

    /** Builds a [PlutusData.Constr], appends it to this list, and returns it. */
    override fun constr(
        alternative: Long,
        block: PlutusListBuilder.() -> Unit,
    ): PlutusData.Constr = recordAutoAdded(super.constr(alternative, block))

    /** Builds a [PlutusData.Constr] with unsigned 64-bit [alternative], appends it to this list, and returns it. */
    @JvmSynthetic
    override fun constr(
        alternative: ULong,
        block: PlutusListBuilder.() -> Unit,
    ): PlutusData.Constr = recordAutoAdded(super.constr(alternative, block))

    /** Builds a [PlutusData.Constr] with unsigned 64-bit [BigInteger] [alternative], appends it to this list, and returns it. */
    override fun constr(
        alternative: BigInteger,
        block: PlutusListBuilder.() -> Unit,
    ): PlutusData.Constr = recordAutoAdded(super.constr(alternative, block))

    /** Builds a nested [PlutusData.List], appends it to this list, and returns it. */
    override fun list(block: PlutusListBuilder.() -> Unit): PlutusData.List =
        recordAutoAdded(super.list(block))

    /** Builds a nested [PlutusData.Map], appends it to this list, and returns it. */
    override fun map(block: PlutusMapBuilder.() -> Unit): PlutusData.Map =
        recordAutoAdded(super.map(block))

    /** Creates a [PlutusData.Int] from [value], appends it to this list, and returns it. */
    override fun int(value: Long): PlutusData.Int = recordAutoAdded(super.int(value))

    /** Creates a [PlutusData.Int] from [value], appends it to this list, and returns it. */
    override fun int(value: Int): PlutusData.Int = recordAutoAdded(super.int(value))

    /** Creates a [PlutusData.Int] from [value], appends it to this list, and returns it. */
    override fun int(value: BigInteger): PlutusData.Int = recordAutoAdded(super.int(value))

    /** Creates a [PlutusData.Bytes] from [value], appends it to this list, and returns it. */
    override fun bytes(value: ByteArray): PlutusData.Bytes = recordAutoAdded(super.bytes(value))

    /** Creates a UTF-8 [PlutusData.Bytes] from [utf8], appends it to this list, and returns it. */
    override fun bytes(utf8: String): PlutusData.Bytes = recordAutoAdded(super.bytes(utf8))

    /** Decodes [hex] into a [PlutusData.Bytes], appends it to this list, and returns it. */
    override fun hexBytes(hex: String): PlutusData.Bytes = recordAutoAdded(super.hexBytes(hex))

    internal fun buildElements(): List<PlutusData> = elements.toList()
}

/**
 * `@CardanoCborDsl` map builder used inside [PlutusDataScope.map].
 *
 * Inherits [PlutusDataScope] so keys and values can be constructed inline (`bytes("token") to int(100)`)
 * while preserving exact insertion order and duplicate keys per [PlutusData.Map].
 */
@CardanoCborDsl
public class PlutusMapBuilder internal constructor() : PlutusDataScope() {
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
     * Associates this [PlutusData] key with [value], appending the pair in insertion order (preserving duplicate keys).
     *
     * @param value [PlutusData] entry value.
     */
    public infix fun PlutusData.to(value: PlutusData) {
        entries.add(Pair(this@to, value))
    }

    internal fun buildEntries(): List<Pair<PlutusData, PlutusData>> = entries.toList()
}
