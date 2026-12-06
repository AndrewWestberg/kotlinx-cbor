package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.CborTokenType
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.MapKeyTracking
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMajorType
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import java.math.BigInteger
import java.util.Arrays
import java.util.Collections

/**
 * Strongly typed Cardano Plutus Core `Data` AST matching `PlutusCore.Data` and the `plutus_data` CDDL.
 *
 * Represents the five Plutus `Data` constructors:
 * - [Constr]: Compact constructor tags `121` through `127` (alternatives `0` through `6`), extended tags
 *   `1280` through `1400` (alternatives `7` through `127`), and general constructor tag `102`
 *   (`#6.102([discriminator, fields])`).
 * - [Map]: Ordered `(PlutusData, PlutusData)` association entries preserving duplicate keys and wire order.
 * - [List]: Ordered `PlutusData` elements.
 * - [Int]: Arbitrary-precision integers using 64-bit CBOR integers for `-2^64` through `2^64 - 1` and
 *   Tag `2` or Tag `3` bignums with 64-byte chunking (`bounded_bytes`) for larger magnitudes.
 * - [Bytes]: Bounded byte strings enforcing at most 64-byte chunking (`bounded_bytes`) for payloads over 64 bytes.
 *
 * Freshly constructed instances default to canonical Plutus Core CBOR container rules (`0x80` for empty
 * lists and constructor fields, `0x9f` through `0xff` for non-empty lists and constructor fields), while
 * instances decoded from CBOR retain their exact container wire forms (array chunking, map indefiniteness,
 * and Tag `102` wrapper or outer-pair forms) unless re-encoded with explicit `indefiniteNonEmptyLists` or
 * normalized via [toCanonical] or [encodeCanonicalToByteArray].
 *
 * **Equality and ordering:** [equals], [hashCode], and [compareTo] compare semantic Plutus values only and
 * ignore decoded wire-encoding container flags (such as indefinite vs. definite framing or general Tag `102`
 * vs. compact constructor tags).
 */
public sealed class PlutusData : Comparable<PlutusData> {
    /**
     * Converts this [PlutusData] value into a slice-locked [CborDataItem] shell, preserving decoded container
     * wire forms, 64-byte `bounded_bytes` chunks, map entry order, and duplicate map keys even when re-encoded
     * under canonical era configurations.
     *
     * Child [CborDataItem] nodes materialize lazily only when callers inspect or mutate container elements.
     *
     * @return Slice-locked [CborDataItem] wrapping the encoded Plutus CBOR wire bytes.
     * @throws CborException If converting any nested node to CBOR wire bytes fails.
     */
    @Throws(CborException::class)
    public fun toDataItem(): CborDataItem = toSliceLockedDataItem(this, WireMode.PRESERVE_WIRE)

    /**
     * Converts this [PlutusData] value into a slice-locked [CborDataItem] shell with explicit container framing control.
     *
     * Forces canonical Plutus Core container rules when [indefiniteNonEmptyLists] is `true`, or definite-length
     * containers when [indefiniteNonEmptyLists] is `false`. Child [CborDataItem] nodes materialize lazily only
     * when callers inspect or mutate container elements.
     *
     * @param indefiniteNonEmptyLists When `true`, encodes non-empty lists and constructor fields as indefinite-length arrays; when `false`, encodes all containers as definite-length.
     * @return Slice-locked [CborDataItem] wrapping the encoded Plutus CBOR wire bytes.
     * @throws CborException If converting any nested node to CBOR wire bytes fails.
     */
    @Throws(CborException::class)
    public fun toDataItem(indefiniteNonEmptyLists: Boolean): CborDataItem =
        toSliceLockedDataItem(this, if (indefiniteNonEmptyLists) WireMode.CANONICAL else WireMode.DEFINITE)

    /**
     * Returns an equivalent [PlutusData] tree normalized to canonical Plutus Core wire container flags.
     *
     * Normalization uses `0x80` for empty lists and constructor fields, indefinite `0x9f` arrays for non-empty
     * lists and constructor fields, definite maps, and compact or extended constructor tags where representable.
     *
     * @return Semantically equal [PlutusData] tree with canonical wire container flags.
     */
    public fun toCanonical(): PlutusData = plutusToCanonicalIterative(this)

    /**
     * Streams this [PlutusData] value directly as CBOR tokens into [generator], preserving decoded container
     * wire forms and emitting canonical Plutus Core lists on newly constructed nodes.
     *
     * @param generator Destination streaming CBOR generator.
     * @throws CborException If writing CBOR tokens fails.
     */
    @Throws(CborException::class)
    public suspend fun writeTo(generator: CborGenerator) {
        writeToSuspendIterative(this, generator, WireMode.PRESERVE_WIRE)
    }

    /**
     * Streams this [PlutusData] value directly as CBOR tokens into [generator] with explicit container framing control.
     *
     * @param generator Destination streaming CBOR generator.
     * @param indefiniteNonEmptyLists When `true`, forces canonical Plutus Core container rules; when `false`, forces definite-length containers.
     * @throws CborException If writing CBOR tokens fails.
     */
    @Throws(CborException::class)
    public suspend fun writeTo(
        generator: CborGenerator,
        indefiniteNonEmptyLists: Boolean,
    ) {
        writeToSuspendIterative(this, generator, if (indefiniteNonEmptyLists) WireMode.CANONICAL else WireMode.DEFINITE)
    }

    /**
     * Synchronously streams this [PlutusData] value directly as CBOR tokens into [generator], preserving
     * decoded container wire forms and emitting canonical Plutus Core lists on newly constructed nodes.
     *
     * @param generator Destination streaming CBOR generator.
     * @throws CborException If writing CBOR tokens fails.
     */
    @Throws(CborException::class)
    public fun writeToBlocking(generator: CborGenerator) {
        writeToBlockingIterative(this, generator, WireMode.PRESERVE_WIRE)
    }

    /**
     * Synchronously streams this [PlutusData] value directly as CBOR tokens into [generator] with explicit
     * container framing control.
     *
     * @param generator Destination streaming CBOR generator.
     * @param indefiniteNonEmptyLists When `true`, forces canonical Plutus Core container rules; when `false`, forces definite-length containers.
     * @throws CborException If writing CBOR tokens fails.
     */
    @Throws(CborException::class)
    public fun writeToBlocking(
        generator: CborGenerator,
        indefiniteNonEmptyLists: Boolean,
    ) {
        writeToBlockingIterative(this, generator, if (indefiniteNonEmptyLists) WireMode.CANONICAL else WireMode.DEFINITE)
    }

    /**
     * Encodes this [PlutusData] directly to CBOR bytes using an exact-length two-pass iterative writer,
     * preserving decoded container wire forms and duplicate [Map] keys.
     *
     * Newly constructed nodes emit canonical Plutus Core `0x80` empty lists and `0x9f` indefinite non-empty lists.
     *
     * @return Encoded CBOR byte array.
     * @throws CborException If CBOR serialization fails or the encoded size exceeds `Int.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun encodeToByteArray(): ByteArray = encodeToByteArrayDirect(this, WireMode.PRESERVE_WIRE)

    /**
     * Encodes this [PlutusData] directly to CBOR bytes using an exact-length two-pass iterative writer
     * with explicit container framing control.
     *
     * @param indefiniteNonEmptyLists When `true`, forces canonical Plutus Core container rules; when `false`, forces definite-length containers.
     * @return Encoded CBOR byte array.
     * @throws CborException If CBOR serialization fails or the encoded size exceeds `Int.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun encodeToByteArray(indefiniteNonEmptyLists: Boolean): ByteArray =
        encodeToByteArrayDirect(this, if (indefiniteNonEmptyLists) WireMode.CANONICAL else WireMode.DEFINITE)

    /**
     * Encodes this [PlutusData] using canonical Plutus Core CBOR rules, ignoring any non-canonical container
     * flags retained from decoding.
     *
     * Uses `0x80` for empty lists and constructor fields, indefinite `0x9f` arrays for non-empty lists and
     * constructor fields, definite maps, and canonical constructor tags.
     *
     * @return Canonically encoded CBOR byte array.
     * @throws CborException If CBOR serialization fails.
     */
    @Throws(CborException::class)
    public fun encodeCanonicalToByteArray(): ByteArray = encodeToByteArray(indefiniteNonEmptyLists = true)

    /**
     * Encodes this [PlutusData] into [buffer] without flipping its cursor, preserving decoded container wire forms.
     *
     * If [buffer] is `null`, allocates and returns a new readable [LongByteBuffer] containing the encoded bytes.
     * Newly constructed nodes emit canonical Plutus Core list framing.
     *
     * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
     * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
     * @throws UnsupportedOperationException If [buffer] is read-only.
     * @throws CborException If CBOR serialization fails or [buffer] has insufficient remaining space.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(buffer: LongByteBuffer? = null): LongByteBuffer = encodeToBufferDirect(this, buffer, WireMode.PRESERVE_WIRE)

    /**
     * Encodes this [PlutusData] into [buffer] without flipping its cursor with explicit container framing control.
     *
     * If [buffer] is `null`, allocates and returns a new readable [LongByteBuffer] containing the encoded bytes.
     *
     * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
     * @param indefiniteNonEmptyLists When `true`, forces canonical Plutus Core container rules; when `false`, forces definite-length containers.
     * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
     * @throws UnsupportedOperationException If [buffer] is read-only.
     * @throws CborException If CBOR serialization fails or [buffer] has insufficient remaining space.
     */
    @Throws(CborException::class)
    public fun encode(
        buffer: LongByteBuffer? = null,
        indefiniteNonEmptyLists: Boolean,
    ): LongByteBuffer =
        encodeToBufferDirect(this, buffer, if (indefiniteNonEmptyLists) WireMode.CANONICAL else WireMode.DEFINITE)

    /**
     * Formats this [PlutusData] iteratively in the Cardano `cardano-api` detailed-schema Plutus JSON format.
     *
     * Produces strictly the Cardano detailed-schema Plutus JSON representation
     * (`{"constructor":<u64>,"fields":[...]}`, `{"map":[{"k":...,"v":...}]}`, `{"list":[...]}`,
     * `{"int":<integer>}`, and `{"bytes":"<hex>"}`); this helper is specific to [PlutusData] and is not
     * a general-purpose CBOR-to-JSON encoder.
     *
     * @param pretty When `true`, formats output with multi-line indentation; when `false`, emits compact JSON.
     * @return Detailed-schema Plutus JSON string.
     */
    @JvmOverloads
    public fun toJson(pretty: Boolean = false): String = plutusToJsonIterative(this, pretty)

    /**
     * Compares this value to [other] using canonical Plutus Core `Ord` ordering while ignoring wire container flags.
     *
     * Orders constructors as `Constr < Map < List < Int < Bytes`, comparing constructor alternatives as
     * unsigned 64-bit integers, lists and map entry sequences lexicographically, integers numerically, and
     * byte strings unsigned lexicographically.
     *
     * @param other [PlutusData] value to compare against.
     * @return Negative, zero, or positive integer according to Plutus Core `Ord` ordering.
     */
    override fun compareTo(other: PlutusData): kotlin.Int = plutusCompareIterative(this, other)

    /**
     * Plutus sum-type constructor (`Constr alternative `fields``).
     */
    public class Constr private constructor(
        @get:JvmSynthetic
        internal val rawAlternativeBits: Long,
        fields: kotlin.collections.List<PlutusData>,
        @get:JvmSynthetic
        internal val useGeneralTag102: Boolean,
        @get:JvmSynthetic
        internal val generalOuterChunked: Boolean,
        @get:JvmSynthetic
        internal val fieldsChunked: Boolean,
        @Suppress("UNUSED_PARAMETER")
        unsignedMarker: Boolean,
        copyFields: Boolean = true,
        alreadyImmutable: Boolean = false,
    ) : PlutusData() {
        /**
         * Immutable ordered list of constructor field arguments.
         */
        public val fields: kotlin.collections.List<PlutusData> =
            when {
                alreadyImmutable -> fields
                copyFields -> fields.toList()
                else -> wrapOwnedList(fields)
            }

        private var cachedHash: kotlin.Int = 0
        private var hashIsZero: Boolean = false

        @JvmSynthetic
        internal fun hasCachedHash(): Boolean = cachedHash != 0 || hashIsZero

        @JvmSynthetic
        internal fun rawCachedHash(): kotlin.Int = cachedHash

        @JvmSynthetic
        internal fun storeCachedHash(h: kotlin.Int): kotlin.Int {
            if (h == 0) {
                hashIsZero = true
            } else {
                cachedHash = h
            }
            return h
        }

        /**
         * Signed 64-bit view of the unsigned 64-bit constructor alternative.
         *
         * Standard indices (`0` through `Long.MAX_VALUE`) are non-negative; unsigned 64-bit alternatives
         * `>= 2^63` appear negative in signed two's-complement form (use `ulongAlternative` in Kotlin or
         * [alternativeDecimal] in Java for the unsigned value).
         */
        public val alternative: Long
            get() = rawAlternativeBits

        /**
         * Unsigned 64-bit constructor alternative index (`0` through `2^64 - 1`).
         */
        @get:JvmSynthetic
        public val ulongAlternative: ULong
            get() = rawAlternativeBits.toULong()

        /**
         * Arbitrary-precision view of the unsigned 64-bit constructor alternative (`0` through `2^64 - 1`).
         */
        public val bigIntegerAlternative: BigInteger
            get() =
                if (rawAlternativeBits >= 0L) {
                    BigInteger.valueOf(rawAlternativeBits)
                } else {
                    BigInteger.valueOf(rawAlternativeBits ushr 1).shiftLeft(1)
                        .or(BigInteger.valueOf(rawAlternativeBits and 1L))
                }

        /**
         * Returns the unsigned decimal string representation of the 64-bit constructor alternative.
         *
         * @return Unsigned decimal string for this constructor's alternative index.
         */
        public fun alternativeDecimal(): String = rawAlternativeBits.toULong().toString()

        /**
         * Returns a copy of this [Constr] node retaining its exact unsigned 64-bit alternative and
         * general Tag `102` preference while replacing [fields] with a defensive copy of [newFields].
         *
         * @param newFields Replacement ordered constructor field arguments.
         * @return New [Constr] with the same unsigned 64-bit alternative and [newFields].
         */
        public fun withFields(newFields: kotlin.collections.List<PlutusData>): Constr =
            Constr(
                rawAlternativeBits = rawAlternativeBits,
                fields = newFields,
                useGeneralTag102 = useGeneralTag102,
                generalOuterChunked = generalOuterChunked,
                fieldsChunked =
                    when {
                        newFields.isEmpty() -> false
                        fields.isEmpty() -> true
                        else -> fieldsChunked
                    },
                unsignedMarker = true,
                copyFields = true,
            )

        /**
         * Returns a copy of this [Constr] node retaining its exact unsigned 64-bit alternative and
         * general Tag `102` preference while replacing [fields] with [newFields].
         *
         * @param newFields Replacement ordered constructor field arguments.
         * @return New [Constr] with the same unsigned 64-bit alternative and [newFields].
         */
        public fun withFields(vararg newFields: PlutusData): Constr = withFields(newFields.toList())

        /**
         * Creates a [Constr] node with a non-negative `alternative` and a defensive copy of `fields`.
         *
         * Defaults to compact/extended CBOR constructor tags for alternatives `0` through `127`, general
         * Tag `102` above `127`, and canonical Plutus Core array framing for `fields`.
         *
         * @param alternative Non-negative constructor alternative index (`>= 0`).
         * @param fields Ordered constructor field arguments (defaults to an empty list).
         * @throws IllegalArgumentException If `alternative` is negative.
         */
        @JvmOverloads
        public constructor(
            alternative: Long,
            fields: kotlin.collections.List<PlutusData> = emptyList(),
        ) : this(
            run {
                require(alternative >= 0L) {
                    "PlutusData.Constr alternative must be non-negative, got $alternative"
                }
                alternative
            },
            fields,
            useGeneralTag102 = alternative.toULong() > 127uL,
            generalOuterChunked = false,
            fieldsChunked = fields.isNotEmpty(),
            unsignedMarker = true,
        )

        /**
         * Creates a [Constr] node from an unsigned 64-bit [BigInteger] `alternative` (`0` through `2^64 - 1`)
         * and a defensive copy of `fields`.
         *
         * Defaults to compact/extended CBOR constructor tags for alternatives `0` through `127`, general
         * Tag `102` above `127`, and canonical Plutus Core array framing for `fields`.
         *
         * @param alternative Unsigned 64-bit constructor alternative index (`0` through `18446744073709551615`).
         * @param fields Ordered constructor field arguments (defaults to an empty list).
         * @throws IllegalArgumentException If `alternative` is negative or exceeds `2^64 - 1`.
         */
        @JvmOverloads
        public constructor(
            alternative: BigInteger,
            fields: kotlin.collections.List<PlutusData> = emptyList(),
        ) : this(
            parseUnsigned64Alternative(alternative),
            fields,
            useGeneralTag102 = parseUnsigned64Alternative(alternative).toULong() > 127uL,
            generalOuterChunked = false,
            fieldsChunked = fields.isNotEmpty(),
            unsignedMarker = true,
        )

        /**
         * Compares this constructor to [other] by `alternative` and `fields`, ignoring wire container flags.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [Constr] with the same alternative and semantically equal fields, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Constr) return false
            if (rawAlternativeBits != other.rawAlternativeBits || fields.size != other.fields.size) return false
            if (hasCachedHash() && other.hasCachedHash() && cachedHash != other.cachedHash) return false
            return plutusEqualsIterative(this, other)
        }

        /**
         * Computes a container-flag-insensitive hash code over `alternative` and `fields`.
         *
         * @return Cached semantic hash code consistent with [equals].
         */
        override fun hashCode(): kotlin.Int {
            val h = cachedHash
            if (h != 0 || hashIsZero) return h
            return plutusHashCodeIterative(this)
        }

        /**
         * Returns a human-readable string representation of this constructor node.
         *
         * @return String representation of this [Constr] value.
         */
        override fun toString(): String = plutusToStringIterative(this)

        /**
         * Kotlin-idiomatic unsigned 64-bit factory helpers for [Constr].
         */
        public companion object {
            private val MAX_UINT64_BIG_INTEGER: BigInteger =
                BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)

            private fun parseUnsigned64Alternative(alternative: BigInteger): Long {
                require(alternative >= BigInteger.ZERO && alternative <= MAX_UINT64_BIG_INTEGER) {
                    "PlutusData.Constr alternative must be in 0..18446744073709551615, got $alternative"
                }
                return alternative.toLong()
            }

            /**
             * Creates an empty-field [Constr] node with unsigned 64-bit [alternative] (`0uL` through `ULong.MAX_VALUE`).
             *
             * @param alternative Unsigned 64-bit constructor alternative index.
             * @return New [Constr] node with empty fields.
             */
            @JvmSynthetic
            public operator fun invoke(alternative: ULong): Constr = fromULong(alternative, emptyList())

            /**
             * Creates a [Constr] node with unsigned 64-bit [alternative] (`0uL` through `ULong.MAX_VALUE`)
             * and a defensive copy of [fields].
             *
             * @param alternative Unsigned 64-bit constructor alternative index.
             * @param fields Ordered constructor field arguments.
             * @return New [Constr] node.
             */
            @JvmSynthetic
            public operator fun invoke(
                alternative: ULong,
                fields: kotlin.collections.List<PlutusData>,
            ): Constr = fromULong(alternative, fields)

            @JvmSynthetic
            internal fun fromULong(
                alternative: ULong,
                fields: kotlin.collections.List<PlutusData>,
            ): Constr =
                Constr(
                    rawAlternativeBits = alternative.toLong(),
                    fields = fields,
                    useGeneralTag102 = alternative > 127uL,
                    generalOuterChunked = false,
                    fieldsChunked = fields.isNotEmpty(),
                    unsignedMarker = true,
                )

            @JvmSynthetic
            internal fun fromDecoded(
                alternative: ULong,
                fields: kotlin.collections.List<PlutusData>,
                useGeneralTag102: Boolean,
                generalOuterChunked: Boolean,
                fieldsChunked: Boolean,
                alreadyImmutable: Boolean = false,
            ): Constr =
                Constr(
                    rawAlternativeBits = alternative.toLong(),
                    fields = fields,
                    useGeneralTag102 = useGeneralTag102 || alternative > 127uL,
                    generalOuterChunked = generalOuterChunked && (useGeneralTag102 || alternative > 127uL),
                    fieldsChunked = fieldsChunked,
                    unsignedMarker = true,
                    copyFields = false,
                    alreadyImmutable = alreadyImmutable,
                )
        }
    }

    /**
     * Plutus association map (`Map [(PlutusData, PlutusData)]`) preserving duplicate keys and entry order.
     */
    public class Map private constructor(
        entries: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
        @get:JvmSynthetic
        internal val chunked: Boolean,
        @Suppress("UNUSED_PARAMETER")
        wireMarker: Boolean,
        copyEntries: Boolean = true,
        alreadyImmutable: Boolean = false,
    ) : PlutusData() {
        /**
         * Immutable ordered list of `(key, value)` association entries, preserving duplicates and wire order.
         */
        public val entries: kotlin.collections.List<Pair<PlutusData, PlutusData>> =
            when {
                alreadyImmutable -> entries
                copyEntries -> entries.toList()
                else -> wrapOwnedList(entries)
            }

        private var cachedHash: kotlin.Int = 0
        private var hashIsZero: Boolean = false

        @JvmSynthetic
        internal fun hasCachedHash(): Boolean = cachedHash != 0 || hashIsZero

        @JvmSynthetic
        internal fun rawCachedHash(): kotlin.Int = cachedHash

        @JvmSynthetic
        internal fun storeCachedHash(h: kotlin.Int): kotlin.Int {
            if (h == 0) {
                hashIsZero = true
            } else {
                cachedHash = h
            }
            return h
        }

        /**
         * Creates a [Map] node from an ordered list of `(key, value)` pairs, preserving duplicate keys and order.
         *
         * @param entries Ordered association entries (defensively copied).
         */
        public constructor(entries: kotlin.collections.List<Pair<PlutusData, PlutusData>>) : this(
            entries = entries,
            chunked = false,
            wireMarker = true,
        )

        /**
         * Creates a [Map] node from a Kotlin or Java map in its iteration order.
         *
         * @param map Source map whose entries are copied in iteration order.
         */
        public constructor(map: kotlin.collections.Map<PlutusData, PlutusData>) : this(map.entries.map { it.key to it.value })

        /**
         * Converts [entries] into a `LinkedHashMap` using last-wins semantics for duplicate keys.
         *
         * When [entries] contains multiple pairs with equal keys, later entries overwrite earlier ones while
         * retaining the key's first-encountered insertion position.
         *
         * @return Map view of [entries] with duplicate keys collapsed using last-wins semantics.
         */
        public fun toMap(): kotlin.collections.Map<PlutusData, PlutusData> {
            val map = LinkedHashMap<PlutusData, PlutusData>(entries.size)
            for ((k, v) in entries) map[k] = v
            return map
        }

        /**
         * Compares this map to [other] by exact ordered [entries] sequence while ignoring wire container flags.
         *
         * Indefinite-length and definite-length CBOR maps with identical ordered [entries] compare equal.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [Map] with identical ordered `(key, value)` entries, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Map) return false
            if (entries.size != other.entries.size) return false
            if (hasCachedHash() && other.hasCachedHash() && cachedHash != other.cachedHash) return false
            return plutusEqualsIterative(this, other)
        }

        /**
         * Computes a container-flag-insensitive hash code over the ordered [entries] sequence.
         *
         * @return Cached semantic hash code consistent with [equals].
         */
        override fun hashCode(): kotlin.Int {
            val h = cachedHash
            if (h != 0 || hashIsZero) return h
            return plutusHashCodeIterative(this)
        }

        /**
         * Returns a human-readable string representation of this Plutus map.
         *
         * @return String representation of this [Map] value.
         */
        override fun toString(): String = plutusToStringIterative(this)

        internal companion object {
            @JvmSynthetic
            internal fun fromDecoded(
                entries: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
                chunked: Boolean,
                alreadyImmutable: Boolean = false,
            ): Map = Map(entries = entries, chunked = chunked, wireMarker = true, copyEntries = false, alreadyImmutable = alreadyImmutable)
        }
    }

    /**
     * Plutus list (`List [PlutusData]`).
     */
    public class List private constructor(
        items: kotlin.collections.List<PlutusData>,
        @get:JvmSynthetic
        internal val chunked: Boolean,
        @Suppress("UNUSED_PARAMETER")
        wireMarker: Boolean,
        copyItems: Boolean = true,
        alreadyImmutable: Boolean = false,
    ) : PlutusData() {
        /**
         * Immutable ordered list of element values.
         */
        public val items: kotlin.collections.List<PlutusData> =
            when {
                alreadyImmutable -> items
                copyItems -> items.toList()
                else -> wrapOwnedList(items)
            }

        private var cachedHash: kotlin.Int = 0
        private var hashIsZero: Boolean = false

        @JvmSynthetic
        internal fun hasCachedHash(): Boolean = cachedHash != 0 || hashIsZero

        @JvmSynthetic
        internal fun rawCachedHash(): kotlin.Int = cachedHash

        @JvmSynthetic
        internal fun storeCachedHash(h: kotlin.Int): kotlin.Int {
            if (h == 0) {
                hashIsZero = true
            } else {
                cachedHash = h
            }
            return h
        }

        /**
         * Creates a [List] node containing a defensive copy of `items` with canonical Plutus Core array framing.
         *
         * Empty lists default to definite-length `0x80`; non-empty lists default to indefinite-length `0x9f`.
         *
         * @param items Ordered list elements (defensively copied).
         */
        public constructor(items: kotlin.collections.List<PlutusData>) : this(
            items = items,
            chunked = items.isNotEmpty(),
            wireMarker = true,
        )

        /**
         * Compares this list to [other] by element sequence while ignoring wire container flags.
         *
         * Indefinite-length and definite-length CBOR arrays with identical `items` compare equal.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [List] with semantically equal `items` in the same order, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is List) return false
            if (items.size != other.items.size) return false
            if (hasCachedHash() && other.hasCachedHash() && cachedHash != other.cachedHash) return false
            return plutusEqualsIterative(this, other)
        }

        /**
         * Computes a container-flag-insensitive hash code over `items`.
         *
         * @return Cached semantic hash code consistent with [equals].
         */
        override fun hashCode(): kotlin.Int {
            val h = cachedHash
            if (h != 0 || hashIsZero) return h
            return plutusHashCodeIterative(this)
        }

        /**
         * Returns a human-readable string representation of this Plutus list.
         *
         * @return String representation of this [List] value.
         */
        override fun toString(): String = plutusToStringIterative(this)

        internal companion object {
            @JvmSynthetic
            internal fun fromDecoded(
                items: kotlin.collections.List<PlutusData>,
                chunked: Boolean,
                alreadyImmutable: Boolean = false,
            ): List = List(items = items, chunked = chunked, wireMarker = true, copyItems = false, alreadyImmutable = alreadyImmutable)
        }
    }

    /**
     * Plutus arbitrary-precision integer (`I Integer`) with 64-byte bignum chunking.
     *
     * Values in the basic CBOR 64-bit range (`-2^64` through `2^64 - 1`) are stored as unboxed 64-bit
     * primitives and materialize [value] lazily only if accessed.
     */
    public class Int private constructor(
        @get:JvmSynthetic
        internal val rawKind: Byte,
        @get:JvmSynthetic
        internal val rawUnsignedBits: Long,
        initialBigInt: BigInteger?,
    ) : PlutusData() {
        private var cachedValue: BigInteger? = initialBigInt

        /**
         * Arbitrary-precision integer value as a [BigInteger], materialized lazily for unboxed 64-bit values.
         */
        public val value: BigInteger
            get() = cachedValue ?: materializeBigInteger().also { cachedValue = it }

        /**
         * Creates an [Int] node backed by an unboxed signed 64-bit integer.
         *
         * @param value Signed 64-bit integer value.
         */
        public constructor(value: Long) : this(
            rawKind = if (value >= 0L) KIND_UNSIGNED else KIND_NEGATIVE,
            rawUnsignedBits = if (value >= 0L) value else value.inv(),
            initialBigInt = null,
        )

        /**
         * Creates an [Int] node from an arbitrary-precision [BigInteger].
         *
         * @param value Arbitrary-precision integer value.
         */
        public constructor(value: BigInteger) : this(
            rawKind =
                when {
                    value.bitLength() > 64 -> KIND_BIGNUM
                    value.signum() >= 0 -> KIND_UNSIGNED
                    else -> KIND_NEGATIVE
                },
            rawUnsignedBits =
                when {
                    value.bitLength() > 64 -> 0L
                    value.signum() >= 0 -> value.toLong()
                    else -> value.toLong().inv()
                },
            initialBigInt = value,
        )

        private fun materializeBigInteger(): BigInteger =
            when (rawKind) {
                KIND_UNSIGNED -> {
                    if (rawUnsignedBits >= 0L) {
                        BigInteger.valueOf(rawUnsignedBits)
                    } else {
                        BigInteger.valueOf(rawUnsignedBits and Long.MAX_VALUE).setBit(63)
                    }
                }
                else -> {
                    if (rawUnsignedBits >= 0L) {
                        BigInteger.valueOf(rawUnsignedBits.inv())
                    } else {
                        BigInteger.valueOf(rawUnsignedBits and Long.MAX_VALUE).setBit(63).not()
                    }
                }
            }

        @JvmSynthetic
        internal fun appendDecimalTo(sb: StringBuilder) {
            when (rawKind) {
                KIND_UNSIGNED -> {
                    if (rawUnsignedBits >= 0L) {
                        sb.append(rawUnsignedBits)
                    } else {
                        sb.append(java.lang.Long.toUnsignedString(rawUnsignedBits))
                    }
                }
                KIND_NEGATIVE -> {
                    if (rawUnsignedBits >= 0L) {
                        sb.append(rawUnsignedBits.inv())
                    } else if (rawUnsignedBits != -1L) {
                        sb.append('-').append(java.lang.Long.toUnsignedString(rawUnsignedBits + 1L))
                    } else {
                        sb.append("-18446744073709551616")
                    }
                }
                else -> sb.append(value)
            }
        }

        /**
         * Compares this integer node to [other] by exact numerical value.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is an [Int] representing the same integer value, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Int) return false
            if (rawKind != other.rawKind) return false
            return if (rawKind != KIND_BIGNUM) {
                rawUnsignedBits == other.rawUnsignedBits
            } else {
                value == other.value
            }
        }

        /**
         * Computes a hash code matching `BigInteger.hashCode` for this integer's numerical value.
         *
         * @return Hash code consistent with [equals].
         */
        override fun hashCode(): kotlin.Int =
            when (rawKind) {
                KIND_UNSIGNED -> {
                    val u = rawUnsignedBits
                    if (u == 0L) {
                        0
                    } else {
                        val hi = (u ushr 32).toInt()
                        val lo = u.toInt()
                        if (hi == 0) lo else 31 * hi + lo
                    }
                }
                KIND_NEGATIVE -> {
                    val u = rawUnsignedBits
                    if (u == -1L) {
                        -961
                    } else {
                        val mag64 = u + 1L
                        val hi = (mag64 ushr 32).toInt()
                        val lo = mag64.toInt()
                        if (hi == 0) -lo else -(31 * hi + lo)
                    }
                }
                else -> value.hashCode()
            }

        /**
         * Returns a human-readable string representation of this Plutus integer.
         *
         * @return String representation in `PlutusData.Int(value=...)` form.
         */
        override fun toString(): String =
            buildString(32) {
                append("PlutusData.Int(value=")
                appendDecimalTo(this)
                append(')')
            }

        internal companion object {
            internal const val KIND_UNSIGNED: Byte = 0
            internal const val KIND_NEGATIVE: Byte = 1
            internal const val KIND_BIGNUM: Byte = 2

            @JvmSynthetic
            internal fun fromUnsignedBits(
                kind: Byte,
                unsignedBits: Long,
            ): Int = Int(rawKind = kind, rawUnsignedBits = unsignedBits, initialBigInt = null)
        }
    }

    /**
     * Plutus byte string (`B ByteString`) with 64-byte chunking (`bounded_bytes`).
     */
    public class Bytes private constructor(
        @get:JvmSynthetic
        internal val rawBytes: ByteArray,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : PlutusData() {
        private var cachedHash: kotlin.Int = 0
        private var hashIsZero: Boolean = false

        /**
         * Creates a [Bytes] node holding a defensive copy of `bytes`.
         *
         * @param bytes Raw byte payload (defensively copied).
         */
        public constructor(bytes: ByteArray) : this(bytes.copyOf(), true)

        /**
         * Length of this byte string in bytes.
         */
        public val size: kotlin.Int
            get() = rawBytes.size

        /**
         * Returns a defensive copy of the underlying byte payload.
         *
         * @return Newly allocated byte array copy.
         */
        public fun toByteArray(): ByteArray = rawBytes.copyOf()

        /**
         * Returns the lowercase hexadecimal string encoding of this byte string.
         *
         * @return Lowercase hex string.
         */
        public fun toHex(): String = rawBytes.toHexString()

        @JvmSynthetic
        internal fun hasCachedHash(): Boolean = cachedHash != 0 || hashIsZero

        /**
         * Compares this byte string to [other] by exact byte content.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [Bytes] with identical byte content, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Bytes) return false
            if (rawBytes.size != other.rawBytes.size) return false
            if (hasCachedHash() && other.hasCachedHash() && cachedHash != other.cachedHash) return false
            return rawBytes.contentEquals(other.rawBytes)
        }

        /**
         * Computes a content-based hash code over the underlying bytes.
         *
         * @return Cached content hash code consistent with [equals].
         */
        override fun hashCode(): kotlin.Int {
            val h = cachedHash
            if (h != 0 || hashIsZero) return h
            val computed = rawBytes.contentHashCode()
            if (computed == 0) {
                hashIsZero = true
            } else {
                cachedHash = computed
            }
            return computed
        }

        /**
         * Returns a human-readable string representation of this Plutus byte string in hexadecimal form.
         *
         * @return String representation in `PlutusData.Bytes(hex=...)` form.
         */
        override fun toString(): String = "PlutusData.Bytes(hex=${rawBytes.toHexString()})"

        internal companion object {
            @JvmSynthetic
            internal fun trusted(ownedBytes: ByteArray): Bytes = Bytes(ownedBytes, true)
        }
    }

    private enum class WireMode {
        PRESERVE_WIRE,
        CANONICAL,
        DEFINITE,
    }

    /**
     * Constants, factory builders, detailed-schema JSON codecs, and CBOR decoders for [PlutusData].
     */
    public companion object {
        /**
         * Maximum CBOR byte-string chunk size (`64` bytes) mandated by Cardano `bounded_bytes` for
         * Plutus byte strings and bignums.
         */
        public const val MAX_CHUNK_BYTES: kotlin.Int = 64

        /**
         * General CBOR constructor tag (`102`, `#6.102([discriminator, fields])`) used for Plutus
         * constructor alternatives greater than `127`.
         */
        public const val GENERAL_CONSTR_TAG: Long = 102L

        private val COMPACT_CONSTR_FIRST: ULong = 121uL
        private val COMPACT_CONSTR_LAST: ULong = 127uL
        private val EXTENDED_CONSTR_FIRST: ULong = 1280uL
        private val EXTENDED_CONSTR_LAST: ULong = 1400uL
        private val GENERAL_CONSTR_TAG_ULONG: ULong = 102uL
        private val MAX_UINT64_BIGINT: BigInteger = CborInteger.MAX_VALUE
        private val SMALL_UINT_CACHE: Array<Int> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            Array(256) { Int.fromUnsignedBits(Int.KIND_UNSIGNED, it.toLong()) }
        }

        private val PLUTUS_LAZY_DATA_ITEM_CONFIG: CborDecoderConfig =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
                allowIndefiniteLength = true,
                validateBignumTags = false,
                maxNestingDepth = kotlin.Int.MAX_VALUE,
                mapKeyTracking = MapKeyTracking.NONE,
                streamConstraints = CborStreamConstraints.UNBOUNDED,
            )

        @JvmSynthetic
        internal fun requirePlutusEra(era: CardanoEra) {
            if (!era.supportsPlutus) {
                throw CborException("Cardano era $era does not support PlutusData (requires ALONZO or later)")
            }
        }

        private class PlutusStreamingCodec(
            private val boundEra: CardanoEra?,
        ) : StreamingCborItemCodec<PlutusData> {
            override fun decode(item: CborDataItem): PlutusData = fromDataItem(item, boundEra ?: CardanoEra.CONWAY)

            override fun encode(value: PlutusData): CborDataItem = value.toDataItem()

            override fun streamingDecoderConfig(
                base: CborDecoderConfig,
                maxMessageBytes: Long,
            ): CborDecoderConfig = plutusDecoderConfig(base, maxMessageBytes)

            override fun readStreamingBlocking(
                parser: CborParser,
                eraOverride: CardanoEra?,
            ): PlutusData = readFromBlocking(parser, boundEra ?: eraOverride ?: CardanoEra.CONWAY)

            override fun encodeDirectToByteArray(
                value: PlutusData,
                era: CardanoEra,
            ): ByteArray {
                requirePlutusEra(boundEra ?: era)
                requirePlutusEra(era)
                return value.encodeToByteArray()
            }
        }

        private val ERA_CODECS: Array<CborItemCodec<PlutusData>> =
            Array(CardanoEra.entries.size) { ordinal -> PlutusStreamingCodec(CardanoEra.entries[ordinal]) }

        /**
         * Shared streaming [CborItemCodec] for [PlutusData] that decodes tokens directly via [CborParser]
         * (retaining duplicate map keys and wire container forms across Plutus-supporting eras) and encodes wire bytes directly
         * without intermediate [CborDataItem] allocation when used with [KeepRaw] and [CardanoCbor].
         */
        @JvmField
        public val CODEC: CborItemCodec<PlutusData> = PlutusStreamingCodec(null)

        /**
         * Returns a streaming [CborItemCodec] for [PlutusData] bound to [era].
         *
         * @param era Target Cardano ledger era (must support Plutus: [CardanoEra.ALONZO] or later).
         * @return Preallocated streaming [CborItemCodec] for [PlutusData].
         * @throws CborException If [era] does not support Plutus.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun codecFor(era: CardanoEra): CborItemCodec<PlutusData> {
            requirePlutusEra(era)
            return ERA_CODECS[era.ordinal]
        }

        /**
         * Creates a [Constr] node with a non-negative constructor [alternative] and optional [fields].
         *
         * @param alternative Non-negative constructor alternative index (`>= 0`).
         * @param fields Ordered constructor field arguments (defaults to an empty list).
         * @return New [Constr] node.
         * @throws IllegalArgumentException If [alternative] is negative.
         */
        @JvmStatic
        @JvmOverloads
        public fun constr(
            alternative: Long,
            fields: kotlin.collections.List<PlutusData> = emptyList(),
        ): Constr = Constr(alternative, fields)

        /**
         * Creates a [Constr] node from an unsigned 64-bit decimal [alternativeDecimal] string.
         *
         * Supports the full unsigned 64-bit range (`0` through `18446744073709551615`), including values
         * above `Long.MAX_VALUE`.
         *
         * @param alternativeDecimal Unsigned 64-bit decimal constructor alternative string.
         * @param fields Ordered constructor field arguments.
         * @return New [Constr] node.
         * @throws NumberFormatException If [alternativeDecimal] is not a valid unsigned 64-bit decimal integer.
         */
        @JvmStatic
        public fun constrUnsigned(
            alternativeDecimal: String,
            fields: kotlin.collections.List<PlutusData>,
        ): Constr = Constr.fromULong(alternativeDecimal.toULong(), fields)

        /**
         * Creates a [Constr] node with a non-negative [alternative] and vararg [fields].
         *
         * @param alternative Non-negative constructor alternative index (`>= 0`).
         * @param fields Ordered constructor field arguments.
         * @return New [Constr] node.
         * @throws IllegalArgumentException If [alternative] is negative.
         */
        @JvmStatic
        public fun constrOf(
            alternative: Long,
            vararg fields: PlutusData,
        ): Constr = Constr(alternative, fields.toList())

        /**
         * Creates a [Constr] node with an unsigned 64-bit [BigInteger] [alternative] (`0` through `2^64 - 1`)
         * and optional [fields].
         *
         * @param alternative Unsigned 64-bit constructor alternative index (`0` through `18446744073709551615`).
         * @param fields Ordered constructor field arguments (defaults to an empty list).
         * @return New [Constr] node.
         * @throws IllegalArgumentException If [alternative] is negative or exceeds `2^64 - 1`.
         */
        @JvmStatic
        @JvmOverloads
        public fun constr(
            alternative: BigInteger,
            fields: kotlin.collections.List<PlutusData> = emptyList(),
        ): Constr = Constr(alternative, fields)

        /**
         * Creates a [Constr] node with an unsigned 64-bit [BigInteger] [alternative] (`0` through `2^64 - 1`)
         * and vararg [fields].
         *
         * @param alternative Unsigned 64-bit constructor alternative index (`0` through `18446744073709551615`).
         * @param fields Ordered constructor field arguments.
         * @return New [Constr] node.
         * @throws IllegalArgumentException If [alternative] is negative or exceeds `2^64 - 1`.
         */
        @JvmStatic
        public fun constrOf(
            alternative: BigInteger,
            vararg fields: PlutusData,
        ): Constr = Constr(alternative, fields.toList())

        /**
         * Creates an empty-field [Constr] node with unsigned 64-bit [alternative] (`0uL` through `ULong.MAX_VALUE`).
         *
         * @param alternative Unsigned 64-bit constructor alternative index.
         * @return New [Constr] node with empty fields.
         */
        @JvmSynthetic
        public fun constr(alternative: ULong): Constr = Constr.fromULong(alternative, emptyList())

        /**
         * Creates a [Constr] node with unsigned 64-bit [alternative] (`0uL` through `ULong.MAX_VALUE`)
         * and [fields].
         *
         * @param alternative Unsigned 64-bit constructor alternative index.
         * @param fields Ordered constructor field arguments.
         * @return New [Constr] node.
         */
        @JvmSynthetic
        public fun constr(
            alternative: ULong,
            fields: kotlin.collections.List<PlutusData>,
        ): Constr = Constr.fromULong(alternative, fields)

        /**
         * Creates a [Constr] node with unsigned 64-bit [alternative] (`0uL` through `ULong.MAX_VALUE`)
         * and vararg [fields].
         *
         * @param alternative Unsigned 64-bit constructor alternative index.
         * @param fields Ordered constructor field arguments.
         * @return New [Constr] node.
         */
        @JvmSynthetic
        public fun constrOf(
            alternative: ULong,
            vararg fields: PlutusData,
        ): Constr = Constr.fromULong(alternative, fields.toList())

        /**
         * Creates a [Map] node from a Kotlin or Java map in its iteration order.
         *
         * @param entries Source map whose entries are copied in iteration order.
         * @return New [Map] node.
         */
        @JvmStatic
        public fun map(entries: kotlin.collections.Map<PlutusData, PlutusData>): Map = Map(entries)

        /**
         * Creates a [Map] node from ordered `(key, value)` pairs, preserving duplicate keys and entry order.
         *
         * @param entries Ordered `(key, value)` association pairs.
         * @return New [Map] node.
         */
        @JvmStatic
        @SafeVarargs
        public fun mapOf(vararg entries: Pair<PlutusData, PlutusData>): Map = Map(entries.toList())

        /**
         * Creates a [List] node containing a defensive copy of [items].
         *
         * @param items Ordered list elements.
         * @return New [List] node.
         */
        @JvmStatic
        public fun list(items: kotlin.collections.List<PlutusData>): List = List(items)

        /**
         * Creates a [List] node from vararg [items].
         *
         * @param items Ordered list elements.
         * @return New [List] node.
         */
        @JvmStatic
        public fun listOf(vararg items: PlutusData): List = List(items.toList())

        /**
         * Creates an [Int] node from a signed 64-bit integer.
         *
         * @param value Signed 64-bit integer value.
         * @return New [Int] node.
         */
        @JvmStatic
        public fun intOf(value: Long): Int = Int(value)

        /**
         * Creates an [Int] node from an arbitrary-precision [BigInteger].
         *
         * @param value Arbitrary-precision integer value.
         * @return New [Int] node.
         */
        @JvmStatic
        public fun intOf(value: BigInteger): Int = Int(value)

        /**
         * Shorthand Plutus Core `I` factory creating an [Int] node from a signed 64-bit integer.
         *
         * @param value Signed 64-bit integer value.
         * @return New [Int] node.
         */
        @JvmStatic
        @Suppress("FunctionName", "ktlint:standard:function-naming")
        public fun I(value: Long): Int = Int(value)

        /**
         * Shorthand Plutus Core `I` factory creating an [Int] node from an arbitrary-precision [BigInteger].
         *
         * @param value Arbitrary-precision integer value.
         * @return New [Int] node.
         */
        @JvmStatic
        @Suppress("FunctionName", "ktlint:standard:function-naming")
        public fun I(value: BigInteger): Int = Int(value)

        /**
         * Creates a [Bytes] node holding a defensive copy of [bytes].
         *
         * @param bytes Raw byte payload.
         * @return New [Bytes] node.
         */
        @JvmStatic
        public fun bytesOf(bytes: ByteArray): Bytes = Bytes(bytes)

        /**
         * Creates a [Bytes] node by decoding an even-length hexadecimal string [hex].
         *
         * An empty string produces an empty [Bytes] node.
         *
         * @param hex Even-length hexadecimal string (case-insensitive).
         * @return New [Bytes] node containing the decoded bytes.
         * @throws IllegalArgumentException If [hex] has odd length or contains non-hexadecimal characters.
         */
        @JvmStatic
        public fun bytesFromHex(hex: String): Bytes = Bytes(if (hex.isEmpty()) ByteArray(0) else hex.hexToByteArray())

        /**
         * Shorthand Plutus Core `B` factory creating a [Bytes] node holding a defensive copy of [bytes].
         *
         * @param bytes Raw byte payload.
         * @return New [Bytes] node.
         */
        @JvmStatic
        @Suppress("FunctionName", "ktlint:standard:function-naming")
        public fun B(bytes: ByteArray): Bytes = Bytes(bytes)

        /**
         * Parses Cardano `cardano-api` detailed-schema Plutus JSON iteratively without recursion or external
         * JSON dependencies.
         *
         * Accepts strictly the Cardano detailed-schema Plutus JSON representation
         * (`{"constructor":<u64>,"fields":[...]}`, `{"map":[{"k":...,"v":...}]}`, `{"list":[...]}`,
         * `{"int":<integer>}`, and `{"bytes":"<even-hex>"}`); this helper is specific to [PlutusData]
         * and is not a general-purpose JSON-to-CBOR parser.
         *
         * @param json Detailed-schema Plutus JSON string.
         * @param maxNestingDepth Maximum permitted [PlutusData] container nesting depth (must be `>= 0`).
         * @return Parsed [PlutusData] AST with canonical default container flags.
         * @throws CborException If [maxNestingDepth] is negative, nesting depth is exceeded, or [json] does not conform to the detailed-schema Plutus JSON grammar.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromJson(
            json: String,
            maxNestingDepth: kotlin.Int = kotlin.Int.MAX_VALUE,
        ): PlutusData = plutusFromJsonIterative(json, maxNestingDepth)

        /**
         * Decodes a complete [PlutusData] payload directly from [bytes] via [CborParser] without
         * allocating intermediate [CborMap] trees.
         *
         * Preserves duplicate [Map] keys, wire order, and container wire forms. [era] supplies the default
         * [CborDecoderConfig] and maximum message size only (duplicate map keys and non-minimal bignums are
         * always permitted for Plutus data).
         *
         * @param bytes Complete CBOR-encoded [PlutusData] payload.
         * @param era Cardano era supplying default decoder configuration and size constraints.
         * @return Decoded [PlutusData] AST retaining wire container forms.
         * @throws CborException If [bytes] is malformed, has trailing bytes, exceeds limits, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData = decode(bytes, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes)

        /**
         * Decodes a complete [PlutusData] payload directly from [bytes] under custom [config] and [maxMessageBytes].
         *
         * Preserves duplicate [Map] keys, wire order, and container wire forms. When an explicit [config] is
         * supplied, [era] is retained for API symmetry and is unused during decoding.
         *
         * @param bytes Complete CBOR-encoded [PlutusData] payload.
         * @param config Custom CBOR decoder configuration (adjusted internally for Plutus duplicate-key and bignum rules).
         * @param era Unused when [config] is explicitly supplied; retained for API symmetry.
         * @param maxMessageBytes Maximum permitted payload length in bytes (must be `>= 0`).
         * @return Decoded [PlutusData] AST retaining wire container forms.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): PlutusData {
            requirePlutusEra(era)
            val effectiveConfig = plutusDecoderConfig(config, maxMessageBytes)
            if (bytes.size.toLong() > maxMessageBytes) {
                throw CborException("PlutusData CBOR payload length (${bytes.size} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            return CardanoParserPool.withBorrowedParser(bytes, 0, bytes.size, effectiveConfig) { parser ->
                val result = readFromBlocking(parser, era)
                if (parser.nextTokenBlocking() != null) {
                    throw CborException(
                        "Trailing bytes after PlutusData item at offset ${parser.currentOffset}",
                        offset = parser.currentOffset,
                        containerPath = "$",
                    )
                }
                result
            }
        }

        /**
         * Decodes a complete [PlutusData] payload from [buffer], advancing `buffer.position()` to `buffer.limit()`.
         *
         * Restores `buffer.position()` and `buffer.limit()` to their pre-call values if decoding fails.
         * [era] supplies the default [CborDecoderConfig] and maximum message size only.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded [PlutusData] payload.
         * @param era Cardano era supplying default decoder configuration and size constraints.
         * @return Decoded [PlutusData] AST retaining wire container forms.
         * @throws CborException If [buffer] is malformed, has trailing bytes, exceeds limits, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData = decode(buffer, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes)

        /**
         * Decodes a complete [PlutusData] payload from [buffer] under custom [config] and [maxMessageBytes],
         * advancing `buffer.position()` to `buffer.limit()`.
         *
         * Restores `buffer.position()` and `buffer.limit()` to their pre-call values if decoding fails.
         * When an explicit [config] is supplied, [era] is retained for API symmetry and is unused during decoding.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded [PlutusData] payload.
         * @param config Custom CBOR decoder configuration (adjusted internally for Plutus duplicate-key and bignum rules).
         * @param era Unused when [config] is explicitly supplied; retained for API symmetry.
         * @param maxMessageBytes Maximum permitted payload length in bytes (must be `>= 0`).
         * @return Decoded [PlutusData] AST retaining wire container forms.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [buffer] exceeds [maxMessageBytes], is malformed, has trailing bytes, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): PlutusData {
            requirePlutusEra(era)
            val effectiveConfig = plutusDecoderConfig(config, maxMessageBytes)
            buffer.validateCursorBounds()
            val startPos = buffer.position()
            val oldLimit = buffer.limit()
            val remaining = buffer.remaining()
            if (remaining > maxMessageBytes) {
                throw CborException("PlutusData CBOR payload length ($remaining bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            try {
                return CardanoParserPool.withBorrowedParser(buffer, effectiveConfig) { parser ->
                    val result = readFromBlocking(parser, era)
                    if (parser.nextTokenBlocking() != null) {
                        throw CborException(
                            "Trailing bytes after PlutusData item at offset ${parser.currentOffset}",
                            offset = parser.currentOffset,
                            containerPath = "$",
                        )
                    }
                    result
                }
            } catch (t: Throwable) {
                buffer.limit(oldLimit)
                buffer.position(startPos)
                throw t
            }
        }

        /**
         * Decodes the first [PlutusData] item from [bytes], ignoring trailing bytes.
         *
         * [era] supplies the default [CborDecoderConfig] and maximum message size only.
         *
         * @param bytes CBOR bytes starting with a [PlutusData] item.
         * @param era Cardano era supplying default decoder configuration and size constraints.
         * @return Decoded [PlutusData] AST retaining wire container forms.
         * @throws CborException If the leading item is malformed, exceeds limits, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData = decodeFirst(bytes, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes)

        /**
         * Decodes the first [PlutusData] item from [bytes] under custom [config] and [maxMessageBytes],
         * ignoring trailing bytes.
         *
         * When an explicit [config] is supplied, [era] is retained for API symmetry and is unused during decoding.
         *
         * @param bytes CBOR bytes starting with a [PlutusData] item.
         * @param config Custom CBOR decoder configuration (adjusted internally for Plutus duplicate-key and bignum rules).
         * @param era Unused when [config] is explicitly supplied; retained for API symmetry.
         * @param maxMessageBytes Maximum permitted item byte length (must be `>= 0`).
         * @return Decoded [PlutusData] AST retaining wire container forms.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item is malformed, exceeds [maxMessageBytes], or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): PlutusData {
            requirePlutusEra(era)
            val effectiveConfig = plutusDecoderConfig(config, maxMessageBytes)
            return CardanoParserPool.withBorrowedParser(bytes, 0, bytes.size, effectiveConfig) { parser ->
                val result = readFromBlocking(parser, era)
                val consumed = parser.streamOffset
                if (consumed > maxMessageBytes) {
                    throw CborException("PlutusData CBOR item length ($consumed bytes) exceeds maxMessageBytes ($maxMessageBytes)")
                }
                result
            }
        }

        /**
         * Decodes the first [PlutusData] item from [buffer], advancing `buffer.position()` past the consumed item.
         *
         * Restores `buffer.position()` and `buffer.limit()` to their pre-call values if decoding fails.
         * [era] supplies the default [CborDecoderConfig] and maximum message size only.
         *
         * @param buffer Readable buffer starting with a [PlutusData] item.
         * @param era Cardano era supplying default decoder configuration and size constraints.
         * @return Decoded [PlutusData] AST retaining wire container forms.
         * @throws CborException If the leading item is malformed, exceeds limits, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData = decodeFirst(buffer, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes)

        /**
         * Decodes the first [PlutusData] item from [buffer] under custom [config] and [maxMessageBytes],
         * advancing `buffer.position()` past the consumed item.
         *
         * Restores `buffer.position()` and `buffer.limit()` to their pre-call values if decoding fails.
         * When an explicit [config] is supplied, [era] is retained for API symmetry and is unused during decoding.
         *
         * @param buffer Readable buffer starting with a [PlutusData] item.
         * @param config Custom CBOR decoder configuration (adjusted internally for Plutus duplicate-key and bignum rules).
         * @param era Unused when [config] is explicitly supplied; retained for API symmetry.
         * @param maxMessageBytes Maximum permitted item byte length (must be `>= 0`).
         * @return Decoded [PlutusData] AST retaining wire container forms.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item is malformed, exceeds [maxMessageBytes], or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): PlutusData {
            requirePlutusEra(era)
            val effectiveConfig = plutusDecoderConfig(config, maxMessageBytes)
            buffer.validateCursorBounds()
            val startPos = buffer.position()
            val oldLimit = buffer.limit()
            try {
                return CardanoParserPool.withBorrowedParser(buffer, effectiveConfig) { parser ->
                    val result = readFromBlocking(parser, era)
                    val consumed = parser.streamOffset
                    if (consumed > maxMessageBytes) {
                        throw CborException("PlutusData CBOR item length ($consumed bytes) exceeds maxMessageBytes ($maxMessageBytes)")
                    }
                    buffer.limit(oldLimit)
                    buffer.position(startPos + consumed)
                    result
                }
            } catch (t: Throwable) {
                buffer.limit(oldLimit)
                buffer.position(startPos)
                throw t
            }
        }

        /**
         * Decodes a complete [PlutusData] payload from [bytes] while retaining the exact wire slice in [KeepRaw].
         *
         * Streams tokens directly via [CODEC] without intermediate [CborDataItem] allocation, preserving duplicate
         * [Map] keys, wire order, and container wire forms across all eras.
         *
         * @param bytes Complete CBOR-encoded [PlutusData] payload.
         * @param era Cardano era supplying default decoder configuration and size constraints.
         * @return [KeepRaw] holding the decoded [PlutusData] and a defensive copy of [bytes].
         * @throws CborException If [bytes] is malformed, has trailing bytes, exceeds limits, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): KeepRaw<PlutusData> = KeepRaw.decodeFull(bytes, era, codecFor(era))

        /**
         * Decodes a complete [PlutusData] payload from [bytes] under custom [config] and [maxMessageBytes],
         * retaining the exact wire slice in [KeepRaw].
         *
         * @param bytes Complete CBOR-encoded [PlutusData] payload.
         * @param config Custom CBOR decoder configuration (adjusted internally for Plutus duplicate-key and bignum rules).
         * @param era Cardano era retained for API symmetry.
         * @param maxMessageBytes Maximum permitted payload length in bytes (must be `>= 0`).
         * @return [KeepRaw] holding the decoded [PlutusData] and a defensive copy of [bytes].
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<PlutusData> = KeepRaw.decodeFull(bytes, config, maxMessageBytes, codecFor(era))

        /**
         * Decodes a complete [PlutusData] payload from [buffer] while retaining the exact consumed wire slice in [KeepRaw].
         *
         * Advances `buffer.position()` to `buffer.limit()` on success and restores the cursor on failure.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded [PlutusData] payload.
         * @param era Cardano era supplying default decoder configuration and size constraints.
         * @return [KeepRaw] holding the decoded [PlutusData] and the consumed wire bytes.
         * @throws CborException If [buffer] is malformed, has trailing bytes, exceeds limits or `Int.MAX_VALUE`, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): KeepRaw<PlutusData> = KeepRaw.decodeFull(buffer, era, codecFor(era))

        /**
         * Decodes a complete [PlutusData] payload from [buffer] under custom [config] and [maxMessageBytes],
         * retaining the exact consumed wire slice in [KeepRaw].
         *
         * Advances `buffer.position()` to `buffer.limit()` on success and restores the cursor on failure.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded [PlutusData] payload.
         * @param config Custom CBOR decoder configuration (adjusted internally for Plutus duplicate-key and bignum rules).
         * @param era Cardano era retained for API symmetry.
         * @param maxMessageBytes Maximum permitted payload length in bytes (must be `>= 0`).
         * @return [KeepRaw] holding the decoded [PlutusData] and the consumed wire bytes.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [buffer] exceeds [maxMessageBytes] or `Int.MAX_VALUE`, is malformed, has trailing bytes, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<PlutusData> = KeepRaw.decodeFull(buffer, config, maxMessageBytes, codecFor(era))

        /**
         * Decodes the first [PlutusData] item from [bytes], ignoring trailing bytes and retaining the consumed prefix in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with a [PlutusData] item.
         * @param era Cardano era supplying default decoder configuration and size constraints.
         * @return [KeepRaw] holding the decoded [PlutusData] and the consumed wire prefix.
         * @throws CborException If the leading item is malformed, exceeds limits, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): KeepRaw<PlutusData> = KeepRaw.decodeFirst(bytes, era, codecFor(era))

        /**
         * Decodes the first [PlutusData] item from [bytes] under custom [config] and [maxMessageBytes],
         * ignoring trailing bytes and retaining the consumed prefix in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with a [PlutusData] item.
         * @param config Custom CBOR decoder configuration (adjusted internally for Plutus duplicate-key and bignum rules).
         * @param era Cardano era retained for API symmetry.
         * @param maxMessageBytes Maximum permitted item byte length (must be `>= 0`).
         * @return [KeepRaw] holding the decoded [PlutusData] and the consumed wire prefix.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item is malformed, exceeds [maxMessageBytes] or `Int.MAX_VALUE`, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<PlutusData> = KeepRaw.decodeFirst(bytes, config, maxMessageBytes, codecFor(era))

        /**
         * Decodes the first [PlutusData] item from [buffer], advancing `buffer.position()` past the consumed item
         * and retaining the consumed slice in [KeepRaw].
         *
         * Restores `buffer.position()` and `buffer.limit()` on failure.
         *
         * @param buffer Readable buffer starting with a [PlutusData] item.
         * @param era Cardano era supplying default decoder configuration and size constraints.
         * @return [KeepRaw] holding the decoded [PlutusData] and the consumed wire slice.
         * @throws CborException If the leading item is malformed, exceeds limits or `Int.MAX_VALUE`, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): KeepRaw<PlutusData> = KeepRaw.decodeFirst(buffer, era, codecFor(era))

        /**
         * Decodes the first [PlutusData] item from [buffer] under custom [config] and [maxMessageBytes],
         * advancing `buffer.position()` past the consumed item and retaining the consumed slice in [KeepRaw].
         *
         * Restores `buffer.position()` and `buffer.limit()` on failure.
         *
         * @param buffer Readable buffer starting with a [PlutusData] item.
         * @param config Custom CBOR decoder configuration (adjusted internally for Plutus duplicate-key and bignum rules).
         * @param era Cardano era retained for API symmetry.
         * @param maxMessageBytes Maximum permitted item byte length (must be `>= 0`).
         * @return [KeepRaw] holding the decoded [PlutusData] and the consumed wire slice.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item is malformed, exceeds [maxMessageBytes] or `Int.MAX_VALUE`, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<PlutusData> = KeepRaw.decodeFirst(buffer, config, maxMessageBytes, codecFor(era))

        /**
         * Reads the next [PlutusData] item from [parser] as a streaming token sequence without building
         * intermediate [CborDataItem] or [CborMap] trees.
         *
         * [era] is retained for API symmetry and is currently unused during streaming token reads.
         *
         * @param parser Streaming CBOR token parser positioned at the start of a [PlutusData] item.
         * @param era Unused during streaming token reads; retained for API symmetry.
         * @return Decoded [PlutusData] AST retaining wire container forms.
         * @throws CborException If the token stream is empty, truncated, malformed, or violates Plutus CBOR constraints.
         */
        @Throws(CborException::class)
        public suspend fun readFrom(
            parser: CborParser,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData = readFromSuspendIterative(parser, era)

        /**
         * Synchronously reads the next [PlutusData] item from [parser] as a streaming token sequence without
         * building intermediate [CborDataItem] or [CborMap] trees.
         *
         * [era] is retained for API symmetry and is currently unused during streaming token reads.
         *
         * @param parser Streaming CBOR token parser positioned at the start of a [PlutusData] item.
         * @param era Unused during streaming token reads; retained for API symmetry.
         * @return Decoded [PlutusData] AST retaining wire container forms.
         * @throws CborException If the token stream is empty, truncated, malformed, or violates Plutus CBOR constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun readFromBlocking(
            parser: CborParser,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData = readFromBlockingIterative(parser, era, consumeCurrentToken = false)

        @JvmSynthetic
        internal fun readCurrentFromBlocking(
            parser: CborParser,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData = readFromBlockingIterative(parser, era, consumeCurrentToken = true)

        /**
         * Converts a [CborDataItem] into a [PlutusData] AST iteratively, reading [CborMap.entryPairs] when
         * duplicate pairs are retained and reparsing unmutated wire slices via [Cbor.rawSliceOrNull] when a
         * [CborMap] was decoded earlier without retaining duplicate pairs.
         *
         * @param item Parsed CBOR data item representing a Plutus `Data` value.
         * @param era Target Cardano ledger era (must support Plutus: [CardanoEra.ALONZO] or later) supplying
         * stream constraints when reparsing retained wire slices.
         * @return Converted [PlutusData] AST retaining container wire forms and duplicate map entries.
         * @throws CborException If [era] does not support Plutus, or [item] contains unsupported CBOR types, invalid constructor tags, nested tags, or byte chunks exceeding [MAX_CHUNK_BYTES].
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData {
            requirePlutusEra(era)
            return fromDataItemIterative(item, era)
        }

        /**
         * Streams a complete CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item from [bytes] directly into
         * [PlutusData] via [readFromBlocking], retaining the exact inner CBOR bytes in [KeepRaw].
         *
         * Preserves duplicate [Map] keys, wire entry order, and container wire forms across all eras.
         * When [era] is [CardanoEra.CONWAY], indefinite-length (chunked) Tag 24 byte strings are rejected.
         *
         * @param bytes Complete CBOR bytes encoding a Tag 24 [PlutusData] item.
         * @param era Cardano era supplying default decoder limits and Conway definite-length Tag 24 enforcement.
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws CborException If [bytes] is malformed, has trailing bytes, is not a valid Tag 24 byte string for [era], exceeds limits, or violates Plutus CBOR rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeTag24(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): KeepRaw<PlutusData> = decodeTag24(bytes, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes)

        /**
         * Streams a complete CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item from [bytes] under custom [config]
         * and [maxMessageBytes] via [readFromBlocking], retaining the inner CBOR bytes in [KeepRaw].
         *
         * @param bytes Complete CBOR bytes encoding a Tag 24 [PlutusData] item.
         * @param config Custom CBOR decoder configuration.
         * @param era Cardano era controlling Conway definite-length Tag 24 validation.
         * @param maxMessageBytes Maximum permitted outer and inner payload length in bytes (must be `>= 0`).
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [bytes] is malformed, has trailing bytes, is not a valid Tag 24 byte string for [era], exceeds [maxMessageBytes], or violates Plutus CBOR rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeTag24(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<PlutusData> {
            requirePlutusEra(era)
            val effectiveConfig = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
            if (bytes.size.toLong() > maxMessageBytes) {
                throw CborException("CBOR Tag 24 outer payload length (${bytes.size} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            val innerBytes = KeepRaw.unwrapTag24Bytes(bytes, effectiveConfig, era, maxMessageBytes, requireFullInput = true)
            val innerConfig = KeepRaw.reduceNestingDepth(effectiveConfig, 1)
            val decoded = decodeOwnedSlice(innerBytes, 0, innerBytes.size, innerConfig, era, maxMessageBytes)
            return KeepRaw.trustedFromOwnedBytes(decoded, innerBytes)
        }

        /**
         * Streams a complete CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item from [buffer] via
         * [readFromBlocking], advancing `buffer.position()` to `buffer.limit()` and retaining the inner CBOR bytes.
         *
         * Restores `buffer.position()` and `buffer.limit()` on failure.
         *
         * @param buffer Readable buffer containing a complete Tag 24 [PlutusData] item.
         * @param era Cardano era supplying default decoder limits and Conway definite-length Tag 24 enforcement.
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws CborException If [buffer] is malformed, has trailing bytes, is not a valid Tag 24 byte string for [era], exceeds limits, or violates Plutus CBOR rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeTag24(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): KeepRaw<PlutusData> = decodeTag24(buffer, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes)

        /**
         * Streams a complete CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item from [buffer] under custom [config]
         * and [maxMessageBytes] via [readFromBlocking], advancing `buffer.position()` to `buffer.limit()`.
         *
         * Restores `buffer.position()` and `buffer.limit()` on failure.
         *
         * @param buffer Readable buffer containing a complete Tag 24 [PlutusData] item.
         * @param config Custom CBOR decoder configuration.
         * @param era Cardano era controlling Conway definite-length Tag 24 validation.
         * @param maxMessageBytes Maximum permitted outer and inner payload length in bytes (must be `>= 0`).
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [buffer] is malformed, has trailing bytes, is not a valid Tag 24 byte string for [era], exceeds [maxMessageBytes], or violates Plutus CBOR rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeTag24(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<PlutusData> {
            requirePlutusEra(era)
            val effectiveConfig = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
            buffer.validateCursorBounds()
            val startPos = buffer.position()
            val oldLimit = buffer.limit()
            try {
                val innerBytes = KeepRaw.unwrapTag24Buffer(buffer, effectiveConfig, era, maxMessageBytes, requireFullInput = true)
                val innerConfig = KeepRaw.reduceNestingDepth(effectiveConfig, 1)
                val decoded = decodeOwnedSlice(innerBytes, 0, innerBytes.size, innerConfig, era, maxMessageBytes)
                return KeepRaw.trustedFromOwnedBytes(decoded, innerBytes)
            } catch (t: Throwable) {
                buffer.limit(oldLimit)
                buffer.position(startPos)
                throw t
            }
        }

        /**
         * Streams the first CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item from [bytes] via
         * [readFromBlocking], ignoring trailing bytes and retaining the inner CBOR bytes in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with a Tag 24 [PlutusData] item.
         * @param era Cardano era supplying default decoder limits and Conway definite-length Tag 24 enforcement.
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws CborException If the leading item is malformed, is not a valid Tag 24 byte string for [era], exceeds limits, or violates Plutus CBOR rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstTag24(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): KeepRaw<PlutusData> = decodeFirstTag24(bytes, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes)

        /**
         * Streams the first CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item from [bytes] under custom [config]
         * and [maxMessageBytes] via [readFromBlocking], ignoring trailing bytes.
         *
         * @param bytes CBOR bytes starting with a Tag 24 [PlutusData] item.
         * @param config Custom CBOR decoder configuration.
         * @param era Cardano era controlling Conway definite-length Tag 24 validation.
         * @param maxMessageBytes Maximum permitted outer and inner payload length in bytes (must be `>= 0`).
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item is malformed, is not a valid Tag 24 byte string for [era], exceeds [maxMessageBytes], or violates Plutus CBOR rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstTag24(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<PlutusData> {
            requirePlutusEra(era)
            val effectiveConfig = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
            val innerBytes = KeepRaw.unwrapTag24Bytes(bytes, effectiveConfig, era, maxMessageBytes, requireFullInput = false)
            val innerConfig = KeepRaw.reduceNestingDepth(effectiveConfig, 1)
            val decoded = decodeOwnedSlice(innerBytes, 0, innerBytes.size, innerConfig, era, maxMessageBytes)
            return KeepRaw.trustedFromOwnedBytes(decoded, innerBytes)
        }

        /**
         * Streams the first CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item from [buffer] via
         * [readFromBlocking], advancing `buffer.position()` past the consumed item.
         *
         * Restores `buffer.position()` and `buffer.limit()` on failure.
         *
         * @param buffer Readable buffer starting with a Tag 24 [PlutusData] item.
         * @param era Cardano era supplying default decoder limits and Conway definite-length Tag 24 enforcement.
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws CborException If the leading item is malformed, is not a valid Tag 24 byte string for [era], exceeds limits, or violates Plutus CBOR rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstTag24(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): KeepRaw<PlutusData> = decodeFirstTag24(buffer, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes)

        /**
         * Streams the first CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item from [buffer] under custom [config]
         * and [maxMessageBytes] via [readFromBlocking], advancing `buffer.position()` past the consumed item.
         *
         * Restores `buffer.position()` and `buffer.limit()` on failure.
         *
         * @param buffer Readable buffer starting with a Tag 24 [PlutusData] item.
         * @param config Custom CBOR decoder configuration.
         * @param era Cardano era controlling Conway definite-length Tag 24 validation.
         * @param maxMessageBytes Maximum permitted outer and inner payload length in bytes (must be `>= 0`).
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item is malformed, is not a valid Tag 24 byte string for [era], exceeds [maxMessageBytes], or violates Plutus CBOR rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstTag24(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<PlutusData> {
            requirePlutusEra(era)
            val effectiveConfig = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
            buffer.validateCursorBounds()
            val startPos = buffer.position()
            val oldLimit = buffer.limit()
            try {
                val innerBytes = KeepRaw.unwrapTag24Buffer(buffer, effectiveConfig, era, maxMessageBytes, requireFullInput = false)
                val innerConfig = KeepRaw.reduceNestingDepth(effectiveConfig, 1)
                val decoded = decodeOwnedSlice(innerBytes, 0, innerBytes.size, innerConfig, era, maxMessageBytes)
                return KeepRaw.trustedFromOwnedBytes(decoded, innerBytes)
            } catch (t: Throwable) {
                buffer.limit(oldLimit)
                buffer.position(startPos)
                throw t
            }
        }

        /**
         * Streams a parsed CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item directly into [PlutusData] via
         * [readFromBlocking], retaining the exact inner CBOR bytes in [KeepRaw].
         *
         * @param item Parsed [CborByteString] tagged with [CborTag.ENCODED_CBOR].
         * @param era Cardano era supplying default decoder limits and Conway definite-length Tag 24 enforcement.
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws CborException If [item] is not a valid Tag 24 byte string for [era], exceeds limits, or violates Plutus CBOR rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeEmbeddedTag24(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
        ): KeepRaw<PlutusData> = decodeEmbeddedTag24(item, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes)

        /**
         * Streams a parsed CBOR Tag 24 (`#6.24(bstr .cbor plutus_data)`) item under custom [config] and
         * [maxMessageBytes] via [readFromBlocking], retaining the inner CBOR bytes in [KeepRaw].
         *
         * @param item Parsed [CborByteString] tagged with [CborTag.ENCODED_CBOR].
         * @param config Custom CBOR decoder configuration.
         * @param era Cardano era controlling Conway definite-length Tag 24 validation.
         * @param maxMessageBytes Maximum permitted embedded payload length in bytes (must be `>= 0`).
         * @return [KeepRaw] holding the streamed [PlutusData] value and exact inner CBOR bytes.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [item] is not a valid Tag 24 byte string for [era], exceeds [maxMessageBytes], or violates Plutus CBOR rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeEmbeddedTag24(
            item: CborDataItem,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<PlutusData> {
            requirePlutusEra(era)
            val effectiveConfig = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
            val tag = item.tag
            if (tag == null || tag.ulongValue != CborTag.ENCODED_CBOR.toULong() || tag.tag != null) {
                throw CborException("Expected CBOR Tag 24 (#6.24) embedded CBOR byte string, got tag=$tag on ${item.majorType}")
            }
            val bstr =
                item as? CborByteString
                    ?: throw CborException("CBOR Tag 24 (#6.24) must wrap a byte string, got ${item.majorType}")
            if (bstr.chunked && (era.requireDefiniteTag24Bytes || !effectiveConfig.allowIndefiniteLength)) {
                throw CborException(
                    if (era.requireDefiniteTag24Bytes) {
                        "$era embedded CBOR (#6.24) requires a definite-length byte string"
                    } else {
                        "Indefinite-length CBOR Tag 24 (#6.24) byte string is not allowed when allowIndefiniteLength=false"
                    },
                )
            }
            val innerLen = bstr.byteLength
            if (innerLen > maxMessageBytes) {
                throw CborException("Embedded CBOR Tag 24 payload length ($innerLen bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            if (innerLen > kotlin.Int.MAX_VALUE.toLong()) {
                throw CborException("KeepRaw retained slice length ($innerLen bytes) exceeds ByteArray capacity (${kotlin.Int.MAX_VALUE})")
            }
            val innerBytes = bstr.toByteArray()
            val decoded = decodeOwnedSlice(innerBytes, 0, innerBytes.size, effectiveConfig, era, maxMessageBytes)
            return KeepRaw.trustedFromOwnedBytes(decoded, innerBytes)
        }

        @JvmSynthetic
        internal fun decodeOwnedSlice(
            bytes: ByteArray,
            offset: kotlin.Int,
            length: kotlin.Int,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): PlutusData {
            requirePlutusEra(era)
            val effectiveConfig = plutusDecoderConfig(config, maxMessageBytes)
            if (length.toLong() > maxMessageBytes) {
                throw CborException("PlutusData CBOR payload length ($length bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            return decodePreconfiguredSlice(bytes, offset, length, effectiveConfig, era)
        }

        @JvmSynthetic
        internal fun decodePreconfiguredSlice(
            bytes: ByteArray,
            offset: kotlin.Int,
            length: kotlin.Int,
            preconfiguredPlutusConfig: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData {
            requirePlutusEra(era)
            val maxMsgBytes = preconfiguredPlutusConfig.streamConstraints.maxDocumentBytes
            if (length.toLong() > maxMsgBytes) {
                throw CborException("PlutusData CBOR payload length ($length bytes) exceeds maxMessageBytes ($maxMsgBytes)")
            }
            return CardanoParserPool.withBorrowedParser(bytes, offset, length, preconfiguredPlutusConfig) { parser ->
                val result = readFromBlocking(parser, era)
                if (parser.nextTokenBlocking() != null) {
                    throw CborException(
                        "Trailing bytes after PlutusData item at offset ${parser.currentOffset}",
                        offset = parser.currentOffset,
                        containerPath = "$",
                    )
                }
                result
            }
        }

        private val UNBOUNDED_PLUTUS_SLICE_CONFIG: CborDecoderConfig =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
                allowIndefiniteLength = true,
                validateBignumTags = false,
                maxNestingDepth = kotlin.Int.MAX_VALUE,
                mapKeyTracking = MapKeyTracking.NONE,
                streamConstraints = CborStreamConstraints.UNBOUNDED,
            )

        @JvmSynthetic
        internal fun plutusDecoderConfig(
            base: CborDecoderConfig,
            maxMessageBytes: Long,
        ): CborDecoderConfig {
            CardanoConfigCache.plutusConfigOrNull(base, maxMessageBytes)?.let { return it }
            val constrained = KeepRaw.constrainMaxMessageBytes(base, maxMessageBytes)
            if (constrained.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL &&
                constrained.mapKeyTracking == MapKeyTracking.NONE &&
                !constrained.validateBignumTags
            ) {
                return constrained
            }
            return constrained.copy(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
                mapKeyTracking = MapKeyTracking.NONE,
                validateBignumTags = false,
            )
        }

        private fun <T> wrapOwnedList(items: kotlin.collections.List<T>): kotlin.collections.List<T> =
            when (items.size) {
                0 -> emptyList()
                1 -> Collections.singletonList(items[0])
                else -> Collections.unmodifiableList(items)
            }

        private fun List.effectiveChunked(mode: WireMode): Boolean =
            when (mode) {
                WireMode.PRESERVE_WIRE -> chunked
                WireMode.CANONICAL -> items.isNotEmpty()
                WireMode.DEFINITE -> false
            }

        private fun Map.effectiveChunked(mode: WireMode): Boolean =
            when (mode) {
                WireMode.PRESERVE_WIRE -> chunked
                WireMode.CANONICAL, WireMode.DEFINITE -> false
            }

        private fun Constr.effectiveUseGeneralTag102(mode: WireMode): Boolean =
            ulongAlternative > 127uL || (mode == WireMode.PRESERVE_WIRE && useGeneralTag102)

        private fun Constr.effectiveGeneralOuterChunked(mode: WireMode): Boolean =
            mode == WireMode.PRESERVE_WIRE && effectiveUseGeneralTag102(mode) && generalOuterChunked

        private fun Constr.effectiveFieldsChunked(mode: WireMode): Boolean =
            when (mode) {
                WireMode.PRESERVE_WIRE -> fieldsChunked
                WireMode.CANONICAL -> fields.isNotEmpty()
                WireMode.DEFINITE -> false
            }

        // =========================================================================================
        // Iterative token streaming decode (suspend & blocking)
        // =========================================================================================

        private sealed class StreamDecodeFrame {
            class ListFrame(
                val items: ArrayList<PlutusData>,
                val chunked: Boolean,
            ) : StreamDecodeFrame()

            class ConstrFrame(
                val rawAlternative: Long,
                val useGeneralTag102: Boolean,
                val generalOuterChunked: Boolean,
                val fieldsChunked: Boolean,
                val items: ArrayList<PlutusData>,
            ) : StreamDecodeFrame()

            class MapFrame(
                val entries: ArrayList<Pair<PlutusData, PlutusData>>,
                val chunked: Boolean,
                var pendingKey: PlutusData? = null,
            ) : StreamDecodeFrame()
        }

        private fun preallocateCollectionCapacity(parser: CborParser): kotlin.Int {
            if (parser.isCurrentIndefinite) return 16
            val declared = parser.currentLength
            val maxPreallocItems = (parser.config.streamConstraints.maxPreallocationBytes / 8).coerceAtLeast(16).toLong()
            return minOf(declared, maxPreallocItems).toInt()
        }

        private suspend fun readFromSuspendIterative(
            parser: CborParser,
            era: CardanoEra,
        ): PlutusData {
            requirePlutusEra(era)
            val savedSubtreeDepth = parser.enterUnvalidatedSubtree(includeCurrentToken = false)
            try {
                val stack = ArrayDeque<StreamDecodeFrame>()
                while (true) {
                    val tok =
                        parser.nextToken()
                            ?: throw CborException(
                                if (stack.isEmpty()) "Empty CBOR input for PlutusData" else "Truncated PlutusData stream",
                                offset = parser.streamOffset,
                            )

                    val completed: PlutusData? =
                        when (tok) {
                            CborTokenType.END_ARRAY -> {
                                val top =
                                    stack.removeLastOrNull()
                                        ?: throw CborException("Unexpected END_ARRAY in PlutusData", offset = parser.currentOffset)
                                when (top) {
                                    is StreamDecodeFrame.ListFrame -> List.fromDecoded(top.items, chunked = top.chunked)
                                    is StreamDecodeFrame.ConstrFrame -> {
                                        if (top.useGeneralTag102) {
                                            val outerEnd = parser.nextToken()
                                            if (outerEnd != CborTokenType.END_ARRAY) {
                                                throw CborException(
                                                    "Expected closing END_ARRAY for PlutusData Constr tag 102 pair, got $outerEnd",
                                                    offset = parser.currentOffset,
                                                )
                                            }
                                        }
                                        Constr.fromDecoded(
                                            alternative = top.rawAlternative.toULong(),
                                            fields = top.items,
                                            useGeneralTag102 = top.useGeneralTag102,
                                            generalOuterChunked = top.generalOuterChunked,
                                            fieldsChunked = top.fieldsChunked,
                                        )
                                    }
                                    is StreamDecodeFrame.MapFrame ->
                                        throw CborException("Mismatched END_ARRAY inside PlutusData Map", offset = parser.currentOffset)
                                }
                            }
                            CborTokenType.END_MAP -> {
                                val top =
                                    stack.removeLastOrNull() as? StreamDecodeFrame.MapFrame
                                        ?: throw CborException("Unexpected END_MAP in PlutusData", offset = parser.currentOffset)
                                if (top.pendingKey != null) {
                                    throw CborException("Odd element count in PlutusData Map", offset = parser.currentOffset)
                                }
                                Map.fromDecoded(top.entries, chunked = top.chunked)
                            }
                            CborTokenType.UNSIGNED_INTEGER ->
                                Int.fromUnsignedBits(Int.KIND_UNSIGNED, parser.ulongValue.toLong())
                            CborTokenType.NEGATIVE_INTEGER ->
                                Int.fromUnsignedBits(Int.KIND_NEGATIVE, parser.ulongValue.toLong())
                            CborTokenType.BYTE_STRING,
                            CborTokenType.START_INDEFINITE_BYTE_STRING,
                            -> Bytes.trusted(readBoundedPlutusBytesSuspend(parser, tok, "PlutusData byte string"))
                            CborTokenType.START_ARRAY -> {
                                stack.addLast(
                                    StreamDecodeFrame.ListFrame(
                                        items = ArrayList(preallocateCollectionCapacity(parser)),
                                        chunked = parser.isCurrentIndefinite,
                                    ),
                                )
                                null
                            }
                            CborTokenType.START_MAP -> {
                                stack.addLast(
                                    StreamDecodeFrame.MapFrame(
                                        entries = ArrayList(preallocateCollectionCapacity(parser)),
                                        chunked = parser.isCurrentIndefinite,
                                    ),
                                )
                                null
                            }
                            CborTokenType.TAG -> {
                                val tagNum = parser.tagValue
                                val innerTok =
                                    parser.nextToken()
                                        ?: throw CborException("Truncated tagged PlutusData item", offset = parser.streamOffset)
                                if (innerTok == CborTokenType.TAG) {
                                    throw CborException(
                                        "PlutusData does not allow nested enclosing tags ($tagNum(${parser.tagValue}))",
                                        offset = parser.currentOffset,
                                    )
                                }
                                when {
                                    tagNum in COMPACT_CONSTR_FIRST..COMPACT_CONSTR_LAST -> {
                                        if (innerTok != CborTokenType.START_ARRAY) {
                                            throw CborException(
                                                "PlutusData Constr tag $tagNum requires a CBOR array, got $innerTok",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        stack.addLast(
                                            StreamDecodeFrame.ConstrFrame(
                                                rawAlternative = (tagNum - COMPACT_CONSTR_FIRST).toLong(),
                                                useGeneralTag102 = false,
                                                generalOuterChunked = false,
                                                fieldsChunked = parser.isCurrentIndefinite,
                                                items = ArrayList(preallocateCollectionCapacity(parser)),
                                            ),
                                        )
                                        null
                                    }
                                    tagNum in EXTENDED_CONSTR_FIRST..EXTENDED_CONSTR_LAST -> {
                                        if (innerTok != CborTokenType.START_ARRAY) {
                                            throw CborException(
                                                "PlutusData Constr tag $tagNum requires a CBOR array, got $innerTok",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        stack.addLast(
                                            StreamDecodeFrame.ConstrFrame(
                                                rawAlternative = ((tagNum - EXTENDED_CONSTR_FIRST) + 7uL).toLong(),
                                                useGeneralTag102 = false,
                                                generalOuterChunked = false,
                                                fieldsChunked = parser.isCurrentIndefinite,
                                                items = ArrayList(preallocateCollectionCapacity(parser)),
                                            ),
                                        )
                                        null
                                    }
                                    tagNum == GENERAL_CONSTR_TAG_ULONG -> {
                                        if (innerTok != CborTokenType.START_ARRAY) {
                                            throw CborException(
                                                "PlutusData general Constr tag 102 requires a CBOR array, got $innerTok",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        val outerChunked = parser.isCurrentIndefinite
                                        if (!outerChunked && parser.currentLength != 2L) {
                                            throw CborException(
                                                "PlutusData Constr tag 102 requires a 2-element array, got size=${parser.currentLength}",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        val discTok =
                                            parser.nextToken()
                                                ?: throw CborException("Truncated Constr tag 102 discriminator", offset = parser.streamOffset)
                                        if (discTok != CborTokenType.UNSIGNED_INTEGER) {
                                            throw CborException(
                                                "PlutusData Constr tag 102 discriminator must be an untagged unsigned 64-bit integer, got $discTok",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        val disc = parser.ulongValue
                                        val fieldsTok =
                                            parser.nextToken()
                                                ?: throw CborException("Truncated Constr tag 102 fields", offset = parser.streamOffset)
                                        if (fieldsTok == CborTokenType.TAG) {
                                            throw CborException(
                                                "PlutusData Constr tag 102 fields list must be untagged, got tag ${parser.tagValue}",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        if (fieldsTok != CborTokenType.START_ARRAY) {
                                            throw CborException(
                                                "PlutusData Constr tag 102 fields requires a CBOR array, got $fieldsTok",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        stack.addLast(
                                            StreamDecodeFrame.ConstrFrame(
                                                rawAlternative = disc.toLong(),
                                                useGeneralTag102 = true,
                                                generalOuterChunked = outerChunked,
                                                fieldsChunked = parser.isCurrentIndefinite,
                                                items = ArrayList(preallocateCollectionCapacity(parser)),
                                            ),
                                        )
                                        null
                                    }
                                    tagNum == 2uL || tagNum == 3uL -> {
                                        if (innerTok != CborTokenType.BYTE_STRING && innerTok != CborTokenType.START_INDEFINITE_BYTE_STRING) {
                                            throw CborException(
                                                "PlutusData bignum tag $tagNum requires a byte string, got $innerTok",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        val mag = readBoundedPlutusBytesSuspend(parser, innerTok, "PlutusData bignum (tag $tagNum)")
                                        decodePlutusBignum(tagNum, mag)
                                    }
                                    else -> throw CborException("Unsupported CBOR tag $tagNum in PlutusData", offset = parser.currentOffset)
                                }
                            }
                            else ->
                                throw CborException(
                                    "Unsupported CBOR token $tok in PlutusData (text strings, floats, and simple values are invalid)",
                                    offset = parser.currentOffset,
                                )
                        }

                    if (completed != null) {
                        if (stack.isEmpty()) return completed
                        when (val parent = stack.last()) {
                            is StreamDecodeFrame.ListFrame -> parent.items.add(completed)
                            is StreamDecodeFrame.ConstrFrame -> parent.items.add(completed)
                            is StreamDecodeFrame.MapFrame -> {
                                val k = parent.pendingKey
                                if (k == null) {
                                    parent.pendingKey = completed
                                } else {
                                    parent.entries.add(k to completed)
                                    parent.pendingKey = null
                                }
                            }
                        }
                    }
                }
            } finally {
                parser.exitUnvalidatedSubtree(savedSubtreeDepth)
            }
        }

        private const val PLUTUS_FRAME_LIST: kotlin.Int = 1
        private const val PLUTUS_FRAME_CONSTR: kotlin.Int = 2
        private const val PLUTUS_FRAME_MAP: kotlin.Int = 3
        private const val PLUTUS_FLAG_CHUNKED: kotlin.Int = 1
        private const val PLUTUS_FLAG_TAG102: kotlin.Int = 2
        private const val PLUTUS_FLAG_OUTER_CHUNKED: kotlin.Int = 4
        private const val MAX_RETAINED_PLUTUS_STACK: kotlin.Int = 4096

        private class PlutusDecodeScratch {
            var frameKinds = IntArray(16)
            var frameFlags = IntArray(16)
            var frameStarts = IntArray(16)
            var frameAlts = LongArray(16)
            var pendingKeys = arrayOfNulls<PlutusData>(16)
            var depth: kotlin.Int = 0
            val items = ArrayList<PlutusData>(32)
            val pairs = ArrayList<Pair<PlutusData, PlutusData>>(16)

            fun push(
                kind: kotlin.Int,
                flags: kotlin.Int,
                startIdx: kotlin.Int,
                alt: Long = 0L,
            ) {
                val d = depth
                if (d == frameKinds.size) {
                    val newCap = d * 2
                    frameKinds = frameKinds.copyOf(newCap)
                    frameFlags = frameFlags.copyOf(newCap)
                    frameStarts = frameStarts.copyOf(newCap)
                    frameAlts = frameAlts.copyOf(newCap)
                    pendingKeys = pendingKeys.copyOf(newCap)
                }
                frameKinds[d] = kind
                frameFlags[d] = flags
                frameStarts[d] = startIdx
                frameAlts[d] = alt
                pendingKeys[d] = null
                depth = d + 1
            }

            fun resetAfterUse() {
                for (i in 0 until depth) {
                    pendingKeys[i] = null
                }
                depth = 0
                items.clear()
                pairs.clear()
                if (frameKinds.size > MAX_RETAINED_PLUTUS_STACK) {
                    frameKinds = IntArray(16)
                    frameFlags = IntArray(16)
                    frameStarts = IntArray(16)
                    frameAlts = LongArray(16)
                    pendingKeys = arrayOfNulls(16)
                }
                if (items.size > MAX_RETAINED_PLUTUS_STACK) {
                    items.trimToSize()
                }
                if (pairs.size > MAX_RETAINED_PLUTUS_STACK) {
                    pairs.trimToSize()
                }
            }
        }

        private class PlutusScratchPool {
            val slots = arrayOfNulls<PlutusDecodeScratch>(8)
            var count: kotlin.Int = 0
        }

        private val plutusScratchThreadPool = ThreadLocal.withInitial { PlutusScratchPool() }

        private fun <T : Any> popImmutableList(
            stackList: ArrayList<T>,
            start: kotlin.Int,
            count: kotlin.Int,
        ): kotlin.collections.List<T> =
            when (count) {
                0 -> emptyList()
                1 -> java.util.List.of(stackList.removeAt(start))
                2 -> {
                    val e1 = stackList.removeAt(start + 1)
                    val e0 = stackList.removeAt(start)
                    java.util.List.of(e0, e1)
                }
                3 -> {
                    val e2 = stackList.removeAt(start + 2)
                    val e1 = stackList.removeAt(start + 1)
                    val e0 = stackList.removeAt(start)
                    java.util.List.of(e0, e1, e2)
                }
                4 -> {
                    val e3 = stackList.removeAt(start + 3)
                    val e2 = stackList.removeAt(start + 2)
                    val e1 = stackList.removeAt(start + 1)
                    val e0 = stackList.removeAt(start)
                    java.util.List.of(e0, e1, e2, e3)
                }
                else -> {
                    val arr = arrayOfNulls<Any>(count)
                    for (i in count - 1 downTo 0) {
                        arr[i] = stackList.removeAt(start + i)
                    }
                    @Suppress("UNCHECKED_CAST")
                    Collections.unmodifiableList(java.util.Arrays.asList(*arr) as kotlin.collections.List<T>)
                }
            }

        private fun readFromBlockingIterative(
            parser: CborParser,
            era: CardanoEra,
            consumeCurrentToken: Boolean = false,
        ): PlutusData {
            requirePlutusEra(era)
            val savedSubtreeDepth = parser.enterUnvalidatedSubtree(includeCurrentToken = consumeCurrentToken)
            val pool = plutusScratchThreadPool.get()
            val scratch =
                if (pool.count > 0) {
                    val idx = --pool.count
                    val s = pool.slots[idx]!!
                    pool.slots[idx] = null
                    s
                } else {
                    PlutusDecodeScratch()
                }
            try {
                var useCurrent = consumeCurrentToken
                while (true) {
                    val tok =
                        (
                            if (useCurrent) {
                                useCurrent = false
                                parser.currentToken
                            } else {
                                parser.nextTokenBlocking()
                            }
                        )
                            ?: throw CborException(
                                if (scratch.depth == 0) "Empty CBOR input for PlutusData" else "Truncated PlutusData stream",
                                offset = parser.streamOffset,
                            )

                    val completed: PlutusData? =
                        when (tok) {
                            CborTokenType.END_ARRAY -> {
                                if (scratch.depth == 0) {
                                    throw CborException("Unexpected END_ARRAY in PlutusData", offset = parser.currentOffset)
                                }
                                val topIdx = scratch.depth - 1
                                val kind = scratch.frameKinds[topIdx]
                                if (kind == PLUTUS_FRAME_MAP) {
                                    throw CborException("Mismatched END_ARRAY inside PlutusData Map", offset = parser.currentOffset)
                                }
                                scratch.depth = topIdx
                                val flags = scratch.frameFlags[topIdx]
                                val start = scratch.frameStarts[topIdx]
                                val count = scratch.items.size - start
                                val ownedItems = popImmutableList(scratch.items, start, count)
                                if (kind == PLUTUS_FRAME_LIST) {
                                    List.fromDecoded(ownedItems, chunked = (flags and PLUTUS_FLAG_CHUNKED) != 0, alreadyImmutable = true)
                                } else {
                                    val useTag102 = (flags and PLUTUS_FLAG_TAG102) != 0
                                    if (useTag102) {
                                        val outerEnd = parser.nextTokenBlocking()
                                        if (outerEnd != CborTokenType.END_ARRAY) {
                                            throw CborException(
                                                "Expected closing END_ARRAY for PlutusData Constr tag 102 pair, got $outerEnd",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                    }
                                    Constr.fromDecoded(
                                        alternative = scratch.frameAlts[topIdx].toULong(),
                                        fields = ownedItems,
                                        useGeneralTag102 = useTag102,
                                        generalOuterChunked = (flags and PLUTUS_FLAG_OUTER_CHUNKED) != 0,
                                        fieldsChunked = (flags and PLUTUS_FLAG_CHUNKED) != 0,
                                        alreadyImmutable = true,
                                    )
                                }
                            }
                            CborTokenType.END_MAP -> {
                                if (scratch.depth == 0 || scratch.frameKinds[scratch.depth - 1] != PLUTUS_FRAME_MAP) {
                                    throw CborException("Unexpected END_MAP in PlutusData", offset = parser.currentOffset)
                                }
                                val topIdx = scratch.depth - 1
                                if (scratch.pendingKeys[topIdx] != null) {
                                    throw CborException("Odd element count in PlutusData Map", offset = parser.currentOffset)
                                }
                                scratch.depth = topIdx
                                val flags = scratch.frameFlags[topIdx]
                                val start = scratch.frameStarts[topIdx]
                                val count = scratch.pairs.size - start
                                val ownedEntries = popImmutableList(scratch.pairs, start, count)
                                Map.fromDecoded(ownedEntries, chunked = (flags and PLUTUS_FLAG_CHUNKED) != 0, alreadyImmutable = true)
                            }
                            CborTokenType.UNSIGNED_INTEGER -> {
                                val u = parser.ulongValue
                                if (u <= 255uL) SMALL_UINT_CACHE[u.toInt()] else Int.fromUnsignedBits(Int.KIND_UNSIGNED, u.toLong())
                            }
                            CborTokenType.NEGATIVE_INTEGER -> Int.fromUnsignedBits(Int.KIND_NEGATIVE, parser.ulongValue.toLong())
                            CborTokenType.BYTE_STRING,
                            CborTokenType.START_INDEFINITE_BYTE_STRING,
                            -> Bytes.trusted(readBoundedPlutusBytesBlocking(parser, tok, "PlutusData byte string"))
                            CborTokenType.START_ARRAY -> {
                                scratch.push(
                                    kind = PLUTUS_FRAME_LIST,
                                    flags = if (parser.isCurrentIndefinite) PLUTUS_FLAG_CHUNKED else 0,
                                    startIdx = scratch.items.size,
                                )
                                null
                            }
                            CborTokenType.START_MAP -> {
                                scratch.push(
                                    kind = PLUTUS_FRAME_MAP,
                                    flags = if (parser.isCurrentIndefinite) PLUTUS_FLAG_CHUNKED else 0,
                                    startIdx = scratch.pairs.size,
                                )
                                null
                            }
                            CborTokenType.TAG -> {
                                val tagNum = parser.tagValue
                                val innerTok =
                                    parser.nextTokenBlocking()
                                        ?: throw CborException("Truncated tagged PlutusData item", offset = parser.streamOffset)
                                if (innerTok == CborTokenType.TAG) {
                                    throw CborException(
                                        "PlutusData does not allow nested enclosing tags ($tagNum(${parser.tagValue}))",
                                        offset = parser.currentOffset,
                                    )
                                }
                                when {
                                    tagNum in COMPACT_CONSTR_FIRST..COMPACT_CONSTR_LAST -> {
                                        if (innerTok != CborTokenType.START_ARRAY) {
                                            throw CborException(
                                                "PlutusData Constr tag $tagNum requires a CBOR array, got $innerTok",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        scratch.push(
                                            kind = PLUTUS_FRAME_CONSTR,
                                            flags = if (parser.isCurrentIndefinite) PLUTUS_FLAG_CHUNKED else 0,
                                            startIdx = scratch.items.size,
                                            alt = (tagNum - COMPACT_CONSTR_FIRST).toLong(),
                                        )
                                        null
                                    }
                                    tagNum in EXTENDED_CONSTR_FIRST..EXTENDED_CONSTR_LAST -> {
                                        if (innerTok != CborTokenType.START_ARRAY) {
                                            throw CborException(
                                                "PlutusData Constr tag $tagNum requires a CBOR array, got $innerTok",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        scratch.push(
                                            kind = PLUTUS_FRAME_CONSTR,
                                            flags = if (parser.isCurrentIndefinite) PLUTUS_FLAG_CHUNKED else 0,
                                            startIdx = scratch.items.size,
                                            alt = ((tagNum - EXTENDED_CONSTR_FIRST) + 7uL).toLong(),
                                        )
                                        null
                                    }
                                    tagNum == GENERAL_CONSTR_TAG_ULONG -> {
                                        if (innerTok != CborTokenType.START_ARRAY) {
                                            throw CborException(
                                                "PlutusData general Constr tag 102 requires a CBOR array, got $innerTok",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        val outerChunked = parser.isCurrentIndefinite
                                        if (!outerChunked && parser.currentLength != 2L) {
                                            throw CborException(
                                                "PlutusData Constr tag 102 requires a 2-element array, got size=${parser.currentLength}",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        val discTok =
                                            parser.nextTokenBlocking()
                                                ?: throw CborException("Truncated Constr tag 102 discriminator", offset = parser.streamOffset)
                                        if (discTok != CborTokenType.UNSIGNED_INTEGER) {
                                            throw CborException(
                                                "PlutusData Constr tag 102 discriminator must be an untagged unsigned 64-bit integer, got $discTok",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        val disc = parser.ulongValue
                                        val fieldsTok =
                                            parser.nextTokenBlocking()
                                                ?: throw CborException("Truncated Constr tag 102 fields", offset = parser.streamOffset)
                                        if (fieldsTok == CborTokenType.TAG) {
                                            throw CborException(
                                                "PlutusData Constr tag 102 fields list must be untagged, got tag ${parser.tagValue}",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        if (fieldsTok != CborTokenType.START_ARRAY) {
                                            throw CborException(
                                                "PlutusData Constr tag 102 fields requires a CBOR array, got $fieldsTok",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        var flags = PLUTUS_FLAG_TAG102
                                        if (outerChunked) flags = flags or PLUTUS_FLAG_OUTER_CHUNKED
                                        if (parser.isCurrentIndefinite) flags = flags or PLUTUS_FLAG_CHUNKED
                                        scratch.push(
                                            kind = PLUTUS_FRAME_CONSTR,
                                            flags = flags,
                                            startIdx = scratch.items.size,
                                            alt = disc.toLong(),
                                        )
                                        null
                                    }
                                    tagNum == 2uL || tagNum == 3uL -> {
                                        if (innerTok != CborTokenType.BYTE_STRING && innerTok != CborTokenType.START_INDEFINITE_BYTE_STRING) {
                                            throw CborException(
                                                "PlutusData bignum tag $tagNum requires a byte string, got $innerTok",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                        val mag = readBoundedPlutusBytesBlocking(parser, innerTok, "PlutusData bignum (tag $tagNum)")
                                        decodePlutusBignum(tagNum, mag)
                                    }
                                    else -> throw CborException("Unsupported CBOR tag $tagNum in PlutusData", offset = parser.currentOffset)
                                }
                            }
                            else ->
                                throw CborException(
                                    "Unsupported CBOR token $tok in PlutusData (text strings, floats, and simple values are invalid)",
                                    offset = parser.currentOffset,
                                )
                        }

                    if (completed != null) {
                        if (scratch.depth == 0) return completed
                        val parentIdx = scratch.depth - 1
                        if (scratch.frameKinds[parentIdx] != PLUTUS_FRAME_MAP) {
                            scratch.items.add(completed)
                        } else {
                            val k = scratch.pendingKeys[parentIdx]
                            if (k == null) {
                                scratch.pendingKeys[parentIdx] = completed
                            } else {
                                scratch.pairs.add(k to completed)
                                scratch.pendingKeys[parentIdx] = null
                            }
                        }
                    }
                }
            } finally {
                parser.exitUnvalidatedSubtree(savedSubtreeDepth)
                scratch.resetAfterUse()
                if (pool.count < pool.slots.size) {
                    pool.slots[pool.count++] = scratch
                }
            }
        }

        private suspend fun readBoundedPlutusBytesSuspend(
            parser: CborParser,
            tok: CborTokenType,
            context: String,
        ): ByteArray {
            if (tok == CborTokenType.BYTE_STRING) {
                val len = parser.currentLength
                if (len > MAX_CHUNK_BYTES) {
                    throw CborException(
                        "$context definite length $len exceeds Plutus $MAX_CHUNK_BYTES-byte limit",
                        offset = parser.currentOffset,
                    )
                }
                return parser.readBytes()
            }
            var buffer = ByteArray(MAX_CHUNK_BYTES)
            var written = 0
            var chunkIndex = 0
            while (true) {
                val chunkTok =
                    parser.nextToken()
                        ?: throw CborException("Truncated indefinite $context", offset = parser.streamOffset)
                if (chunkTok == CborTokenType.END_INDEFINITE_BYTE_STRING) {
                    return if (written == buffer.size) buffer else buffer.copyOf(written)
                }
                if (chunkTok != CborTokenType.BYTE_STRING) {
                    throw CborException("Unexpected token $chunkTok inside $context", offset = parser.currentOffset)
                }
                val chunkLen = parser.currentLength
                if (chunkLen > MAX_CHUNK_BYTES) {
                    throw CborException(
                        "$context chunk[$chunkIndex] length $chunkLen exceeds Plutus $MAX_CHUNK_BYTES-byte limit",
                        offset = parser.currentOffset,
                    )
                }
                val chunkBytes = parser.readBytes()
                if (written > kotlin.Int.MAX_VALUE - chunkBytes.size) {
                    throw CborException("$context total length exceeds ByteArray capacity", offset = parser.currentOffset)
                }
                val needed = written + chunkBytes.size
                if (needed > buffer.size) {
                    val doubled = (buffer.size.toLong() * 2L).coerceAtMost(kotlin.Int.MAX_VALUE.toLong()).toInt()
                    buffer = buffer.copyOf(maxOf(doubled, needed))
                }
                System.arraycopy(chunkBytes, 0, buffer, written, chunkBytes.size)
                written = needed
                chunkIndex++
            }
        }

        private fun readBoundedPlutusBytesBlocking(
            parser: CborParser,
            tok: CborTokenType,
            context: String,
        ): ByteArray {
            if (tok == CborTokenType.BYTE_STRING) {
                val len = parser.currentLength
                if (len > MAX_CHUNK_BYTES) {
                    throw CborException(
                        "$context definite length $len exceeds Plutus $MAX_CHUNK_BYTES-byte limit",
                        offset = parser.currentOffset,
                    )
                }
                return parser.readBytesBlocking()
            }
            var buffer = ByteArray(MAX_CHUNK_BYTES)
            var written = 0
            var chunkIndex = 0
            while (true) {
                val chunkTok =
                    parser.nextTokenBlocking()
                        ?: throw CborException("Truncated indefinite $context", offset = parser.streamOffset)
                if (chunkTok == CborTokenType.END_INDEFINITE_BYTE_STRING) {
                    return if (written == buffer.size) buffer else buffer.copyOf(written)
                }
                if (chunkTok != CborTokenType.BYTE_STRING) {
                    throw CborException("Unexpected token $chunkTok inside $context", offset = parser.currentOffset)
                }
                val chunkLen = parser.currentLength
                if (chunkLen > MAX_CHUNK_BYTES) {
                    throw CborException(
                        "$context chunk[$chunkIndex] length $chunkLen exceeds Plutus $MAX_CHUNK_BYTES-byte limit",
                        offset = parser.currentOffset,
                    )
                }
                val chunkBytes = parser.readBytesBlocking()
                if (written > kotlin.Int.MAX_VALUE - chunkBytes.size) {
                    throw CborException("$context total length exceeds ByteArray capacity", offset = parser.currentOffset)
                }
                val needed = written + chunkBytes.size
                if (needed > buffer.size) {
                    val doubled = (buffer.size.toLong() * 2L).coerceAtMost(kotlin.Int.MAX_VALUE.toLong()).toInt()
                    buffer = buffer.copyOf(maxOf(doubled, needed))
                }
                System.arraycopy(chunkBytes, 0, buffer, written, chunkBytes.size)
                written = needed
                chunkIndex++
            }
        }

        // =========================================================================================
        // Iterative token streaming encode (suspend & blocking)
        // =========================================================================================

        private const val PLUTUS_CURSOR_LIST_1: Byte = 1
        private const val PLUTUS_CURSOR_LIST_2: Byte = 2
        private const val PLUTUS_CURSOR_MAP_KEY: Byte = 3
        private const val PLUTUS_CURSOR_MAP_VAL: Byte = 4

        private class PlutusWriteCursor {
            var containers: Array<Any?> = arrayOfNulls(16)
            var indices: IntArray = IntArray(16)
            var flags: ByteArray = ByteArray(16)
            var top: kotlin.Int = 0
            var bufferStaging: ByteArray? = null

            fun ensureBufferStaging(): ByteArray {
                var s = bufferStaging
                if (s == null) {
                    s = ByteArray(DIRECT_BUFFER_STAGING_SIZE)
                    bufferStaging = s
                }
                return s
            }

            fun push(
                container: Any,
                index: kotlin.Int,
                flag: Byte,
            ) {
                val idx = top
                if (idx == containers.size) {
                    val newCap = idx shl 1
                    containers = containers.copyOf(newCap)
                    indices = indices.copyOf(newCap)
                    flags = flags.copyOf(newCap)
                }
                containers[idx] = container
                indices[idx] = index
                flags[idx] = flag
                top = idx + 1
            }

            fun pop(slot: kotlin.Int) {
                containers[slot] = null
                top = slot
            }

            fun reset() {
                for (i in 0 until top) {
                    containers[i] = null
                }
                top = 0
            }
        }

        private val plutusWriteCursorPool = ThreadLocal<PlutusWriteCursor>()

        private fun acquirePlutusWriteCursor(): PlutusWriteCursor {
            val pooled = plutusWriteCursorPool.get()
            if (pooled != null) {
                plutusWriteCursorPool.set(null)
                return pooled
            }
            return PlutusWriteCursor()
        }

        private fun releasePlutusWriteCursor(cursor: PlutusWriteCursor) {
            cursor.reset()
            if (cursor.containers.size <= 256) {
                plutusWriteCursorPool.set(cursor)
            }
        }

        private suspend fun writeToSuspendIterative(
            root: PlutusData,
            generator: CborGenerator,
            mode: WireMode,
        ) {
            val cursor = PlutusWriteCursor()
            emitOrPushPlutusSuspend(cursor, root, generator, mode)
            while (cursor.top > 0) {
                val slot = cursor.top - 1
                when (cursor.flags[slot]) {
                    PLUTUS_CURSOR_LIST_1 -> {
                        @Suppress("UNCHECKED_CAST")
                        val items = cursor.containers[slot] as kotlin.collections.List<PlutusData>
                        val idx = cursor.indices[slot]
                        if (idx < items.size) {
                            cursor.indices[slot] = idx + 1
                            emitOrPushPlutusSuspend(cursor, items[idx], generator, mode)
                        } else {
                            cursor.pop(slot)
                            generator.writeEndArray()
                        }
                    }
                    PLUTUS_CURSOR_LIST_2 -> {
                        @Suppress("UNCHECKED_CAST")
                        val items = cursor.containers[slot] as kotlin.collections.List<PlutusData>
                        val idx = cursor.indices[slot]
                        if (idx < items.size) {
                            cursor.indices[slot] = idx + 1
                            emitOrPushPlutusSuspend(cursor, items[idx], generator, mode)
                        } else {
                            cursor.pop(slot)
                            generator.writeEndArray()
                            generator.writeEndArray()
                        }
                    }
                    PLUTUS_CURSOR_MAP_KEY -> {
                        @Suppress("UNCHECKED_CAST")
                        val entries = cursor.containers[slot] as kotlin.collections.List<Pair<PlutusData, PlutusData>>
                        val idx = cursor.indices[slot]
                        if (idx < entries.size) {
                            cursor.flags[slot] = PLUTUS_CURSOR_MAP_VAL
                            emitOrPushPlutusSuspend(cursor, entries[idx].first, generator, mode)
                        } else {
                            cursor.pop(slot)
                            generator.writeEndMap()
                        }
                    }
                    else -> {
                        @Suppress("UNCHECKED_CAST")
                        val entries = cursor.containers[slot] as kotlin.collections.List<Pair<PlutusData, PlutusData>>
                        val idx = cursor.indices[slot]
                        cursor.indices[slot] = idx + 1
                        cursor.flags[slot] = PLUTUS_CURSOR_MAP_KEY
                        emitOrPushPlutusSuspend(cursor, entries[idx].second, generator, mode)
                    }
                }
            }
        }

        private suspend fun emitOrPushPlutusSuspend(
            cursor: PlutusWriteCursor,
            d: PlutusData,
            generator: CborGenerator,
            mode: WireMode,
        ) {
            when (d) {
                is Int -> emitPlutusIntSuspend(d, generator)
                is Bytes -> emitBoundedBytesSuspend(d.rawBytes, generator)
                is List -> emitPlutusListStartSuspend(cursor, d.items, d.effectiveChunked(mode), PLUTUS_CURSOR_LIST_1, generator)
                is Constr -> {
                    val alt = d.ulongAlternative
                    val use102 = d.effectiveUseGeneralTag102(mode)
                    val fieldsIndef = d.effectiveFieldsChunked(mode)
                    when {
                        use102 -> {
                            generator.writeTag(GENERAL_CONSTR_TAG_ULONG)
                            if (d.effectiveGeneralOuterChunked(mode)) {
                                generator.writeStartIndefiniteArray()
                            } else {
                                generator.writeStartArray(2L)
                            }
                            generator.writeUnsignedInteger(alt)
                            emitPlutusListStartSuspend(cursor, d.fields, fieldsIndef, PLUTUS_CURSOR_LIST_2, generator)
                        }
                        alt <= 6uL -> {
                            generator.writeTag(COMPACT_CONSTR_FIRST + alt)
                            emitPlutusListStartSuspend(cursor, d.fields, fieldsIndef, PLUTUS_CURSOR_LIST_1, generator)
                        }
                        else -> {
                            generator.writeTag(EXTENDED_CONSTR_FIRST + (alt - 7uL))
                            emitPlutusListStartSuspend(cursor, d.fields, fieldsIndef, PLUTUS_CURSOR_LIST_1, generator)
                        }
                    }
                }
                is Map -> {
                    if (d.effectiveChunked(mode)) {
                        generator.writeStartIndefiniteMap()
                    } else {
                        generator.writeStartMap(d.entries.size.toLong())
                    }
                    if (d.entries.isEmpty()) {
                        generator.writeEndMap()
                    } else {
                        cursor.push(d.entries, 0, PLUTUS_CURSOR_MAP_KEY)
                    }
                }
            }
        }

        private suspend fun emitPlutusListStartSuspend(
            cursor: PlutusWriteCursor,
            items: kotlin.collections.List<PlutusData>,
            chunked: Boolean,
            listFlag: Byte,
            generator: CborGenerator,
        ) {
            if (chunked) {
                generator.writeStartIndefiniteArray()
            } else {
                generator.writeStartArray(items.size.toLong())
            }
            if (items.isEmpty()) {
                generator.writeEndArray()
                if (listFlag == PLUTUS_CURSOR_LIST_2) {
                    generator.writeEndArray()
                }
            } else {
                cursor.push(items, 0, listFlag)
            }
        }

        private suspend fun emitPlutusIntSuspend(
            item: Int,
            generator: CborGenerator,
        ) {
            when (item.rawKind) {
                Int.KIND_UNSIGNED -> generator.writeUnsignedInteger(item.rawUnsignedBits.toULong())
                Int.KIND_NEGATIVE -> generator.writeNegativeInteger(item.rawUnsignedBits.toULong())
                else -> {
                    val big = item.value
                    val negative = big.signum() < 0
                    val magnitude = unsignedMagnitudeBytes(if (negative) big.not() else big)
                    generator.writeTag((if (negative) CborBignum.NEGATIVE_TAG else CborBignum.UNSIGNED_TAG).toULong())
                    emitBoundedBytesSuspend(magnitude, generator)
                }
            }
        }

        private suspend fun emitBoundedBytesSuspend(
            bytes: ByteArray,
            generator: CborGenerator,
        ) {
            if (bytes.size <= MAX_CHUNK_BYTES) {
                generator.writeByteString(bytes)
                return
            }
            generator.writeStartIndefiniteByteString()
            var offset = 0
            while (offset < bytes.size) {
                val len = minOf(MAX_CHUNK_BYTES, bytes.size - offset)
                generator.writeByteString(bytes, offset, len)
                offset += len
            }
            generator.writeEndIndefiniteByteString()
        }

        private fun writeToBlockingIterative(
            root: PlutusData,
            generator: CborGenerator,
            mode: WireMode,
        ) {
            val cursor = acquirePlutusWriteCursor()
            try {
                emitOrPushPlutusBlocking(cursor, root, generator, mode)
                while (cursor.top > 0) {
                    val slot = cursor.top - 1
                    when (cursor.flags[slot]) {
                        PLUTUS_CURSOR_LIST_1 -> {
                            @Suppress("UNCHECKED_CAST")
                            val items = cursor.containers[slot] as kotlin.collections.List<PlutusData>
                            val idx = cursor.indices[slot]
                            if (idx < items.size) {
                                cursor.indices[slot] = idx + 1
                                emitOrPushPlutusBlocking(cursor, items[idx], generator, mode)
                            } else {
                                cursor.pop(slot)
                                generator.writeEndArrayBlocking()
                            }
                        }
                        PLUTUS_CURSOR_LIST_2 -> {
                            @Suppress("UNCHECKED_CAST")
                            val items = cursor.containers[slot] as kotlin.collections.List<PlutusData>
                            val idx = cursor.indices[slot]
                            if (idx < items.size) {
                                cursor.indices[slot] = idx + 1
                                emitOrPushPlutusBlocking(cursor, items[idx], generator, mode)
                            } else {
                                cursor.pop(slot)
                                generator.writeEndArrayBlocking()
                                generator.writeEndArrayBlocking()
                            }
                        }
                        PLUTUS_CURSOR_MAP_KEY -> {
                            @Suppress("UNCHECKED_CAST")
                            val entries = cursor.containers[slot] as kotlin.collections.List<Pair<PlutusData, PlutusData>>
                            val idx = cursor.indices[slot]
                            if (idx < entries.size) {
                                cursor.flags[slot] = PLUTUS_CURSOR_MAP_VAL
                                emitOrPushPlutusBlocking(cursor, entries[idx].first, generator, mode)
                            } else {
                                cursor.pop(slot)
                                generator.writeEndMapBlocking()
                            }
                        }
                        else -> {
                            @Suppress("UNCHECKED_CAST")
                            val entries = cursor.containers[slot] as kotlin.collections.List<Pair<PlutusData, PlutusData>>
                            val idx = cursor.indices[slot]
                            cursor.indices[slot] = idx + 1
                            cursor.flags[slot] = PLUTUS_CURSOR_MAP_KEY
                            emitOrPushPlutusBlocking(cursor, entries[idx].second, generator, mode)
                        }
                    }
                }
            } finally {
                releasePlutusWriteCursor(cursor)
            }
        }

        private fun emitOrPushPlutusBlocking(
            cursor: PlutusWriteCursor,
            d: PlutusData,
            generator: CborGenerator,
            mode: WireMode,
        ) {
            when (d) {
                is Int -> emitPlutusIntBlocking(d, generator)
                is Bytes -> emitBoundedBytesBlocking(d.rawBytes, generator)
                is List -> emitPlutusListStartBlocking(cursor, d.items, d.effectiveChunked(mode), PLUTUS_CURSOR_LIST_1, generator)
                is Constr -> {
                    val alt = d.ulongAlternative
                    val use102 = d.effectiveUseGeneralTag102(mode)
                    val fieldsIndef = d.effectiveFieldsChunked(mode)
                    when {
                        use102 -> {
                            generator.writeTagBlocking(GENERAL_CONSTR_TAG)
                            if (d.effectiveGeneralOuterChunked(mode)) {
                                generator.writeStartIndefiniteArrayBlocking()
                            } else {
                                generator.writeStartArrayBlocking(2L)
                            }
                            generator.writeUnsignedLongBlocking(alt.toLong())
                            emitPlutusListStartBlocking(cursor, d.fields, fieldsIndef, PLUTUS_CURSOR_LIST_2, generator)
                        }
                        alt <= 6uL -> {
                            generator.writeTagBlocking((COMPACT_CONSTR_FIRST + alt).toLong())
                            emitPlutusListStartBlocking(cursor, d.fields, fieldsIndef, PLUTUS_CURSOR_LIST_1, generator)
                        }
                        else -> {
                            generator.writeTagBlocking((EXTENDED_CONSTR_FIRST + (alt - 7uL)).toLong())
                            emitPlutusListStartBlocking(cursor, d.fields, fieldsIndef, PLUTUS_CURSOR_LIST_1, generator)
                        }
                    }
                }
                is Map -> {
                    if (d.effectiveChunked(mode)) {
                        generator.writeStartIndefiniteMapBlocking()
                    } else {
                        generator.writeStartMapBlocking(d.entries.size.toLong())
                    }
                    if (d.entries.isEmpty()) {
                        generator.writeEndMapBlocking()
                    } else {
                        cursor.push(d.entries, 0, PLUTUS_CURSOR_MAP_KEY)
                    }
                }
            }
        }

        private fun emitPlutusListStartBlocking(
            cursor: PlutusWriteCursor,
            items: kotlin.collections.List<PlutusData>,
            chunked: Boolean,
            listFlag: Byte,
            generator: CborGenerator,
        ) {
            if (chunked) {
                generator.writeStartIndefiniteArrayBlocking()
            } else {
                generator.writeStartArrayBlocking(items.size.toLong())
            }
            if (items.isEmpty()) {
                generator.writeEndArrayBlocking()
                if (listFlag == PLUTUS_CURSOR_LIST_2) {
                    generator.writeEndArrayBlocking()
                }
            } else {
                cursor.push(items, 0, listFlag)
            }
        }

        private fun emitPlutusIntBlocking(
            item: Int,
            generator: CborGenerator,
        ) {
            when (item.rawKind) {
                Int.KIND_UNSIGNED -> generator.writeUnsignedLongBlocking(item.rawUnsignedBits)
                Int.KIND_NEGATIVE -> generator.writeNegativeIntegerBlocking(item.rawUnsignedBits)
                else -> {
                    val big = item.value
                    val negative = big.signum() < 0
                    val magnitude = unsignedMagnitudeBytes(if (negative) big.not() else big)
                    generator.writeTagBlocking(if (negative) CborBignum.NEGATIVE_TAG else CborBignum.UNSIGNED_TAG)
                    emitBoundedBytesBlocking(magnitude, generator)
                }
            }
        }

        private fun emitBoundedBytesBlocking(
            bytes: ByteArray,
            generator: CborGenerator,
        ) {
            if (bytes.size <= MAX_CHUNK_BYTES) {
                generator.writeByteStringBlocking(bytes)
                return
            }
            generator.writeStartIndefiniteByteStringBlocking()
            var offset = 0
            while (offset < bytes.size) {
                val len = minOf(MAX_CHUNK_BYTES, bytes.size - offset)
                generator.writeByteStringBlocking(bytes, offset, len)
                offset += len
            }
            generator.writeEndIndefiniteByteStringBlocking()
        }

        // =========================================================================================
        // Exact-length two-pass iterative ByteArray & LongByteBuffer writer + slice-locked bridge
        // =========================================================================================

        private const val DIRECT_BUFFER_STAGING_SIZE: kotlin.Int = 8192
        private const val DIRECT_LIST_BREAKS_0: Byte = 10
        private const val DIRECT_LIST_BREAKS_1: Byte = 11
        private const val DIRECT_LIST_BREAKS_2: Byte = 12
        private const val DIRECT_MAP_KEY_DEF: Byte = 13
        private const val DIRECT_MAP_VAL_DEF: Byte = 14
        private const val DIRECT_MAP_KEY_INDEF: Byte = 15
        private const val DIRECT_MAP_VAL_INDEF: Byte = 16

        private fun toSliceLockedDataItem(
            root: PlutusData,
            mode: WireMode,
        ): CborDataItem {
            val wireBytes = encodeToByteArrayDirect(root, mode)
            return Cbor.decodeLazyFull(wireBytes, PLUTUS_LAZY_DATA_ITEM_CONFIG, preserveAstFidelity = true)
        }

        private fun encodeToByteArrayDirect(
            root: PlutusData,
            mode: WireMode,
        ): ByteArray {
            val cursor = acquirePlutusWriteCursor()
            try {
                val exactBytes = computeEncodedSizeWithCursor(cursor, root, mode)
                if (exactBytes > kotlin.Int.MAX_VALUE.toLong()) {
                    throw CborException("Encoded PlutusData length ($exactBytes bytes) exceeds ByteArray capacity (${kotlin.Int.MAX_VALUE})")
                }
                val out = ByteArray(exactBytes.toInt())
                writeDirectToByteArrayWithCursor(cursor, root, mode, out)
                return out
            } finally {
                releasePlutusWriteCursor(cursor)
            }
        }

        private fun encodeToBufferDirect(
            root: PlutusData,
            buffer: LongByteBuffer?,
            mode: WireMode,
        ): LongByteBuffer {
            if (buffer == null) {
                return LongByteBuffer.wrap(encodeToByteArrayDirect(root, mode))
            }
            if (buffer.isReadOnly) {
                throw UnsupportedOperationException("LongByteBuffer is read-only")
            }
            buffer.validateCursorBounds()
            val cursor = acquirePlutusWriteCursor()
            try {
                val exactBytes = computeEncodedSizeWithCursor(cursor, root, mode)
                if (buffer.remaining() < exactBytes) {
                    throw CborException(
                        "LongByteBuffer overflow: attempted to write $exactBytes byte(s) with ${buffer.remaining()} byte(s) remaining (position=${buffer.position()}, limit=${buffer.limit()})",
                    )
                }
                if (exactBytes <= DIRECT_BUFFER_STAGING_SIZE.toLong()) {
                    val staging = cursor.ensureBufferStaging()
                    val written = writeDirectToByteArrayWithCursor(cursor, root, mode, staging)
                    buffer.put(staging, 0, written)
                } else {
                    writeDirectToBufferWithCursor(cursor, root, mode, buffer)
                }
                return buffer
            } finally {
                releasePlutusWriteCursor(cursor)
            }
        }

        private fun cborHeaderByteCount(uBits: Long): kotlin.Int =
            when {
                uBits in 0L..23L -> 1
                uBits in 24L..0xffL -> 2
                uBits in 0x100L..0xffffL -> 3
                uBits in 0x10000L..0xffffffffL -> 5
                else -> 9
            }

        private fun boundedBytesEncodedSize(length: kotlin.Int): Long {
            if (length <= MAX_CHUNK_BYTES) {
                return cborHeaderByteCount(length.toLong()).toLong() + length.toLong()
            }
            val fullChunks = length / MAX_CHUNK_BYTES
            val rem = length % MAX_CHUNK_BYTES
            var total = 2L + fullChunks.toLong() * (2L + MAX_CHUNK_BYTES.toLong())
            if (rem > 0) {
                total += cborHeaderByteCount(rem.toLong()).toLong() + rem.toLong()
            }
            return total
        }

        private fun plutusIntEncodedSize(item: Int): Long =
            when (item.rawKind) {
                Int.KIND_UNSIGNED, Int.KIND_NEGATIVE -> cborHeaderByteCount(item.rawUnsignedBits).toLong()
                else -> {
                    val big = item.value
                    val negative = big.signum() < 0
                    val magnitude = unsignedMagnitudeBytes(if (negative) big.not() else big)
                    1L + boundedBytesEncodedSize(magnitude.size)
                }
            }

        private fun computeEncodedSizeWithCursor(
            cursor: PlutusWriteCursor,
            root: PlutusData,
            mode: WireMode,
        ): Long {
            var total = addNodeSizeAndPushChildren(cursor, root, mode)
            while (cursor.top > 0) {
                val slot = cursor.top - 1
                when (cursor.flags[slot]) {
                    PLUTUS_CURSOR_LIST_1 -> {
                        @Suppress("UNCHECKED_CAST")
                        val items = cursor.containers[slot] as kotlin.collections.List<PlutusData>
                        val idx = cursor.indices[slot]
                        val elem = items[idx]
                        if (idx + 1 < items.size) {
                            cursor.indices[slot] = idx + 1
                        } else {
                            cursor.pop(slot)
                        }
                        total += addNodeSizeAndPushChildren(cursor, elem, mode)
                    }
                    else -> {
                        @Suppress("UNCHECKED_CAST")
                        val entries = cursor.containers[slot] as kotlin.collections.List<Pair<PlutusData, PlutusData>>
                        val idx = cursor.indices[slot]
                        val pair = entries[idx]
                        if (cursor.flags[slot] == PLUTUS_CURSOR_MAP_KEY) {
                            cursor.flags[slot] = PLUTUS_CURSOR_MAP_VAL
                            total += addNodeSizeAndPushChildren(cursor, pair.first, mode)
                        } else {
                            if (idx + 1 < entries.size) {
                                cursor.indices[slot] = idx + 1
                                cursor.flags[slot] = PLUTUS_CURSOR_MAP_KEY
                            } else {
                                cursor.pop(slot)
                            }
                            total += addNodeSizeAndPushChildren(cursor, pair.second, mode)
                        }
                    }
                }
            }
            return total
        }

        private fun addNodeSizeAndPushChildren(
            cursor: PlutusWriteCursor,
            d: PlutusData,
            mode: WireMode,
        ): Long =
            when (d) {
                is Int -> plutusIntEncodedSize(d)
                is Bytes -> boundedBytesEncodedSize(d.rawBytes.size)
                is List -> {
                    val items = d.items
                    val hdr = if (d.effectiveChunked(mode)) 2L else cborHeaderByteCount(items.size.toLong()).toLong()
                    if (items.isNotEmpty()) {
                        cursor.push(items, 0, PLUTUS_CURSOR_LIST_1)
                    }
                    hdr
                }
                is Constr -> {
                    val alt = d.ulongAlternative
                    val altBits = d.rawAlternativeBits
                    val use102 = d.effectiveUseGeneralTag102(mode)
                    val fields = d.fields
                    val fieldsHdr = if (d.effectiveFieldsChunked(mode)) 2L else cborHeaderByteCount(fields.size.toLong()).toLong()
                    val prefix =
                        when {
                            use102 -> {
                                val outerHdr = if (d.effectiveGeneralOuterChunked(mode)) 2L else 1L
                                2L + outerHdr + cborHeaderByteCount(altBits).toLong()
                            }
                            alt <= 6uL -> 2L
                            else -> 3L
                        }
                    if (fields.isNotEmpty()) {
                        cursor.push(fields, 0, PLUTUS_CURSOR_LIST_1)
                    }
                    prefix + fieldsHdr
                }
                is Map -> {
                    val entries = d.entries
                    val hdr = if (d.effectiveChunked(mode)) 2L else cborHeaderByteCount(entries.size.toLong()).toLong()
                    if (entries.isNotEmpty()) {
                        cursor.push(entries, 0, PLUTUS_CURSOR_MAP_KEY)
                    }
                    hdr
                }
            }

        private fun writeCborHeaderToArray(
            out: ByteArray,
            pos: kotlin.Int,
            majorShift: kotlin.Int,
            uBits: Long,
        ): kotlin.Int =
            when {
                uBits in 0L..23L -> {
                    out[pos] = (majorShift or uBits.toInt()).toByte()
                    pos + 1
                }
                uBits in 24L..0xffL -> {
                    out[pos] = (majorShift or 24).toByte()
                    out[pos + 1] = uBits.toByte()
                    pos + 2
                }
                uBits in 0x100L..0xffffL -> {
                    out[pos] = (majorShift or 25).toByte()
                    out[pos + 1] = (uBits ushr 8).toByte()
                    out[pos + 2] = uBits.toByte()
                    pos + 3
                }
                uBits in 0x10000L..0xffffffffL -> {
                    out[pos] = (majorShift or 26).toByte()
                    val v = uBits.toInt()
                    out[pos + 1] = (v ushr 24).toByte()
                    out[pos + 2] = (v ushr 16).toByte()
                    out[pos + 3] = (v ushr 8).toByte()
                    out[pos + 4] = v.toByte()
                    pos + 5
                }
                else -> {
                    out[pos] = (majorShift or 27).toByte()
                    out[pos + 1] = (uBits ushr 56).toByte()
                    out[pos + 2] = (uBits ushr 48).toByte()
                    out[pos + 3] = (uBits ushr 40).toByte()
                    out[pos + 4] = (uBits ushr 32).toByte()
                    out[pos + 5] = (uBits ushr 24).toByte()
                    out[pos + 6] = (uBits ushr 16).toByte()
                    out[pos + 7] = (uBits ushr 8).toByte()
                    out[pos + 8] = uBits.toByte()
                    pos + 9
                }
            }

        private fun writeBoundedBytesToArray(
            out: ByteArray,
            startPos: kotlin.Int,
            bytes: ByteArray,
        ): kotlin.Int {
            val len = bytes.size
            if (len <= MAX_CHUNK_BYTES) {
                val p = writeCborHeaderToArray(out, startPos, 0x40, len.toLong())
                if (len > 0) {
                    System.arraycopy(bytes, 0, out, p, len)
                }
                return p + len
            }
            var pos = startPos
            out[pos++] = 0x5f
            var offset = 0
            while (len - offset >= MAX_CHUNK_BYTES) {
                out[pos] = 0x58
                out[pos + 1] = 0x40
                System.arraycopy(bytes, offset, out, pos + 2, MAX_CHUNK_BYTES)
                pos += 2 + MAX_CHUNK_BYTES
                offset += MAX_CHUNK_BYTES
            }
            val rem = len - offset
            if (rem > 0) {
                pos = writeCborHeaderToArray(out, pos, 0x40, rem.toLong())
                System.arraycopy(bytes, offset, out, pos, rem)
                pos += rem
            }
            out[pos++] = 0xff.toByte()
            return pos
        }

        private fun writeDirectToByteArrayWithCursor(
            cursor: PlutusWriteCursor,
            root: PlutusData,
            mode: WireMode,
            out: ByteArray,
        ): kotlin.Int {
            var pos = writeOrPushArrayNode(cursor, root, mode, out, 0)
            while (cursor.top > 0) {
                val slot = cursor.top - 1
                when (val f = cursor.flags[slot]) {
                    DIRECT_LIST_BREAKS_0, DIRECT_LIST_BREAKS_1, DIRECT_LIST_BREAKS_2 -> {
                        @Suppress("UNCHECKED_CAST")
                        val items = cursor.containers[slot] as kotlin.collections.List<PlutusData>
                        val idx = cursor.indices[slot]
                        if (idx < items.size) {
                            cursor.indices[slot] = idx + 1
                            pos = writeOrPushArrayNode(cursor, items[idx], mode, out, pos)
                        } else {
                            cursor.pop(slot)
                            if (f >= DIRECT_LIST_BREAKS_1) {
                                out[pos++] = 0xff.toByte()
                                if (f == DIRECT_LIST_BREAKS_2) {
                                    out[pos++] = 0xff.toByte()
                                }
                            }
                        }
                    }
                    DIRECT_MAP_KEY_DEF, DIRECT_MAP_KEY_INDEF -> {
                        @Suppress("UNCHECKED_CAST")
                        val entries = cursor.containers[slot] as kotlin.collections.List<Pair<PlutusData, PlutusData>>
                        val idx = cursor.indices[slot]
                        if (idx < entries.size) {
                            cursor.flags[slot] = if (f == DIRECT_MAP_KEY_INDEF) DIRECT_MAP_VAL_INDEF else DIRECT_MAP_VAL_DEF
                            pos = writeOrPushArrayNode(cursor, entries[idx].first, mode, out, pos)
                        } else {
                            cursor.pop(slot)
                            if (f == DIRECT_MAP_KEY_INDEF) {
                                out[pos++] = 0xff.toByte()
                            }
                        }
                    }
                    else -> {
                        @Suppress("UNCHECKED_CAST")
                        val entries = cursor.containers[slot] as kotlin.collections.List<Pair<PlutusData, PlutusData>>
                        val idx = cursor.indices[slot]
                        cursor.indices[slot] = idx + 1
                        cursor.flags[slot] = if (f == DIRECT_MAP_VAL_INDEF) DIRECT_MAP_KEY_INDEF else DIRECT_MAP_KEY_DEF
                        pos = writeOrPushArrayNode(cursor, entries[idx].second, mode, out, pos)
                    }
                }
            }
            return pos
        }

        private fun writeOrPushArrayNode(
            cursor: PlutusWriteCursor,
            d: PlutusData,
            mode: WireMode,
            out: ByteArray,
            startPos: kotlin.Int,
        ): kotlin.Int {
            var pos = startPos
            when (d) {
                is Int -> {
                    pos =
                        when (d.rawKind) {
                            Int.KIND_UNSIGNED -> writeCborHeaderToArray(out, pos, 0x00, d.rawUnsignedBits)
                            Int.KIND_NEGATIVE -> writeCborHeaderToArray(out, pos, 0x20, d.rawUnsignedBits)
                            else -> {
                                val big = d.value
                                val negative = big.signum() < 0
                                val magnitude = unsignedMagnitudeBytes(if (negative) big.not() else big)
                                out[pos++] = if (negative) 0xc3.toByte() else 0xc2.toByte()
                                writeBoundedBytesToArray(out, pos, magnitude)
                            }
                        }
                }
                is Bytes -> pos = writeBoundedBytesToArray(out, pos, d.rawBytes)
                is List -> {
                    val items = d.items
                    val chunked = d.effectiveChunked(mode)
                    pos = writeListOpenToArray(cursor, items, chunked, outerChunked = false, out, pos)
                }
                is Constr -> {
                    val alt = d.ulongAlternative
                    val use102 = d.effectiveUseGeneralTag102(mode)
                    val fieldsIndef = d.effectiveFieldsChunked(mode)
                    when {
                        use102 -> {
                            out[pos] = 0xd8.toByte()
                            out[pos + 1] = 0x66
                            pos += 2
                            val outerIndef = d.effectiveGeneralOuterChunked(mode)
                            out[pos++] = if (outerIndef) 0x9f.toByte() else 0x82.toByte()
                            pos = writeCborHeaderToArray(out, pos, 0x00, d.rawAlternativeBits)
                            pos = writeListOpenToArray(cursor, d.fields, fieldsIndef, outerChunked = outerIndef, out, pos)
                        }
                        alt <= 6uL -> {
                            out[pos] = 0xd8.toByte()
                            out[pos + 1] = (121 + d.rawAlternativeBits.toInt()).toByte()
                            pos += 2
                            pos = writeListOpenToArray(cursor, d.fields, fieldsIndef, outerChunked = false, out, pos)
                        }
                        else -> {
                            val tagVal = 1280 + (d.rawAlternativeBits.toInt() - 7)
                            out[pos] = 0xd9.toByte()
                            out[pos + 1] = (tagVal ushr 8).toByte()
                            out[pos + 2] = tagVal.toByte()
                            pos += 3
                            pos = writeListOpenToArray(cursor, d.fields, fieldsIndef, outerChunked = false, out, pos)
                        }
                    }
                }
                is Map -> {
                    val entries = d.entries
                    val chunked = d.effectiveChunked(mode)
                    if (chunked) {
                        out[pos++] = 0xbf.toByte()
                        if (entries.isEmpty()) {
                            out[pos++] = 0xff.toByte()
                        } else {
                            cursor.push(entries, 0, DIRECT_MAP_KEY_INDEF)
                        }
                    } else {
                        pos = writeCborHeaderToArray(out, pos, 0xa0, entries.size.toLong())
                        if (entries.isNotEmpty()) {
                            cursor.push(entries, 0, DIRECT_MAP_KEY_DEF)
                        }
                    }
                }
            }
            return pos
        }

        private fun writeListOpenToArray(
            cursor: PlutusWriteCursor,
            items: kotlin.collections.List<PlutusData>,
            chunked: Boolean,
            outerChunked: Boolean,
            out: ByteArray,
            startPos: kotlin.Int,
        ): kotlin.Int {
            var pos = startPos
            if (chunked) {
                out[pos++] = 0x9f.toByte()
            } else {
                pos = writeCborHeaderToArray(out, pos, 0x80, items.size.toLong())
            }
            if (items.isEmpty()) {
                if (chunked) out[pos++] = 0xff.toByte()
                if (outerChunked) out[pos++] = 0xff.toByte()
            } else {
                val listFlag =
                    when ((if (chunked) 1 else 0) + (if (outerChunked) 1 else 0)) {
                        0 -> DIRECT_LIST_BREAKS_0
                        1 -> DIRECT_LIST_BREAKS_1
                        else -> DIRECT_LIST_BREAKS_2
                    }
                cursor.push(items, 0, listFlag)
            }
            return pos
        }

        private fun writeCborHeaderToBuffer(
            buffer: LongByteBuffer,
            majorShift: kotlin.Int,
            uBits: Long,
        ) {
            when {
                uBits in 0L..23L -> buffer.put((majorShift or uBits.toInt()).toByte())
                uBits in 24L..0xffL -> {
                    buffer.put((majorShift or 24).toByte())
                    buffer.put(uBits.toByte())
                }
                uBits in 0x100L..0xffffL -> {
                    buffer.put((majorShift or 25).toByte())
                    buffer.putShort(uBits.toShort())
                }
                uBits in 0x10000L..0xffffffffL -> {
                    buffer.put((majorShift or 26).toByte())
                    buffer.putInt(uBits.toInt())
                }
                else -> {
                    buffer.put((majorShift or 27).toByte())
                    buffer.putLong(uBits)
                }
            }
        }

        private fun writeBoundedBytesToBuffer(
            buffer: LongByteBuffer,
            bytes: ByteArray,
        ) {
            val len = bytes.size
            if (len <= MAX_CHUNK_BYTES) {
                writeCborHeaderToBuffer(buffer, 0x40, len.toLong())
                if (len > 0) buffer.put(bytes, 0, len)
                return
            }
            buffer.put(0x5f)
            var offset = 0
            while (len - offset >= MAX_CHUNK_BYTES) {
                buffer.put(0x58)
                buffer.put(0x40)
                buffer.put(bytes, offset, MAX_CHUNK_BYTES)
                offset += MAX_CHUNK_BYTES
            }
            val rem = len - offset
            if (rem > 0) {
                writeCborHeaderToBuffer(buffer, 0x40, rem.toLong())
                buffer.put(bytes, offset, rem)
            }
            buffer.put(0xff.toByte())
        }

        private fun writeDirectToBufferWithCursor(
            cursor: PlutusWriteCursor,
            root: PlutusData,
            mode: WireMode,
            buffer: LongByteBuffer,
        ) {
            writeOrPushBufferNode(cursor, root, mode, buffer)
            while (cursor.top > 0) {
                val slot = cursor.top - 1
                when (val f = cursor.flags[slot]) {
                    DIRECT_LIST_BREAKS_0, DIRECT_LIST_BREAKS_1, DIRECT_LIST_BREAKS_2 -> {
                        @Suppress("UNCHECKED_CAST")
                        val items = cursor.containers[slot] as kotlin.collections.List<PlutusData>
                        val idx = cursor.indices[slot]
                        if (idx < items.size) {
                            cursor.indices[slot] = idx + 1
                            writeOrPushBufferNode(cursor, items[idx], mode, buffer)
                        } else {
                            cursor.pop(slot)
                            if (f >= DIRECT_LIST_BREAKS_1) {
                                buffer.put(0xff.toByte())
                                if (f == DIRECT_LIST_BREAKS_2) {
                                    buffer.put(0xff.toByte())
                                }
                            }
                        }
                    }
                    DIRECT_MAP_KEY_DEF, DIRECT_MAP_KEY_INDEF -> {
                        @Suppress("UNCHECKED_CAST")
                        val entries = cursor.containers[slot] as kotlin.collections.List<Pair<PlutusData, PlutusData>>
                        val idx = cursor.indices[slot]
                        if (idx < entries.size) {
                            cursor.flags[slot] = if (f == DIRECT_MAP_KEY_INDEF) DIRECT_MAP_VAL_INDEF else DIRECT_MAP_VAL_DEF
                            writeOrPushBufferNode(cursor, entries[idx].first, mode, buffer)
                        } else {
                            cursor.pop(slot)
                            if (f == DIRECT_MAP_KEY_INDEF) {
                                buffer.put(0xff.toByte())
                            }
                        }
                    }
                    else -> {
                        @Suppress("UNCHECKED_CAST")
                        val entries = cursor.containers[slot] as kotlin.collections.List<Pair<PlutusData, PlutusData>>
                        val idx = cursor.indices[slot]
                        cursor.indices[slot] = idx + 1
                        cursor.flags[slot] = if (f == DIRECT_MAP_VAL_INDEF) DIRECT_MAP_KEY_INDEF else DIRECT_MAP_KEY_DEF
                        writeOrPushBufferNode(cursor, entries[idx].second, mode, buffer)
                    }
                }
            }
        }

        private fun writeOrPushBufferNode(
            cursor: PlutusWriteCursor,
            d: PlutusData,
            mode: WireMode,
            buffer: LongByteBuffer,
        ) {
            when (d) {
                is Int -> {
                    when (d.rawKind) {
                        Int.KIND_UNSIGNED -> writeCborHeaderToBuffer(buffer, 0x00, d.rawUnsignedBits)
                        Int.KIND_NEGATIVE -> writeCborHeaderToBuffer(buffer, 0x20, d.rawUnsignedBits)
                        else -> {
                            val big = d.value
                            val negative = big.signum() < 0
                            val magnitude = unsignedMagnitudeBytes(if (negative) big.not() else big)
                            buffer.put(if (negative) 0xc3.toByte() else 0xc2.toByte())
                            writeBoundedBytesToBuffer(buffer, magnitude)
                        }
                    }
                }
                is Bytes -> writeBoundedBytesToBuffer(buffer, d.rawBytes)
                is List -> writeListOpenToBuffer(cursor, d.items, d.effectiveChunked(mode), outerChunked = false, buffer)
                is Constr -> {
                    val alt = d.ulongAlternative
                    val use102 = d.effectiveUseGeneralTag102(mode)
                    val fieldsIndef = d.effectiveFieldsChunked(mode)
                    when {
                        use102 -> {
                            buffer.put(0xd8.toByte())
                            buffer.put(0x66)
                            val outerIndef = d.effectiveGeneralOuterChunked(mode)
                            buffer.put(if (outerIndef) 0x9f.toByte() else 0x82.toByte())
                            writeCborHeaderToBuffer(buffer, 0x00, d.rawAlternativeBits)
                            writeListOpenToBuffer(cursor, d.fields, fieldsIndef, outerChunked = outerIndef, buffer)
                        }
                        alt <= 6uL -> {
                            buffer.put(0xd8.toByte())
                            buffer.put((121 + d.rawAlternativeBits.toInt()).toByte())
                            writeListOpenToBuffer(cursor, d.fields, fieldsIndef, outerChunked = false, buffer)
                        }
                        else -> {
                            val tagVal = 1280 + (d.rawAlternativeBits.toInt() - 7)
                            buffer.put(0xd9.toByte())
                            buffer.putShort(tagVal.toShort())
                            writeListOpenToBuffer(cursor, d.fields, fieldsIndef, outerChunked = false, buffer)
                        }
                    }
                }
                is Map -> {
                    val entries = d.entries
                    val chunked = d.effectiveChunked(mode)
                    if (chunked) {
                        buffer.put(0xbf.toByte())
                        if (entries.isEmpty()) {
                            buffer.put(0xff.toByte())
                        } else {
                            cursor.push(entries, 0, DIRECT_MAP_KEY_INDEF)
                        }
                    } else {
                        writeCborHeaderToBuffer(buffer, 0xa0, entries.size.toLong())
                        if (entries.isNotEmpty()) {
                            cursor.push(entries, 0, DIRECT_MAP_KEY_DEF)
                        }
                    }
                }
            }
        }

        private fun writeListOpenToBuffer(
            cursor: PlutusWriteCursor,
            items: kotlin.collections.List<PlutusData>,
            chunked: Boolean,
            outerChunked: Boolean,
            buffer: LongByteBuffer,
        ) {
            if (chunked) {
                buffer.put(0x9f.toByte())
            } else {
                writeCborHeaderToBuffer(buffer, 0x80, items.size.toLong())
            }
            if (items.isEmpty()) {
                if (chunked) buffer.put(0xff.toByte())
                if (outerChunked) buffer.put(0xff.toByte())
            } else {
                val listFlag =
                    when ((if (chunked) 1 else 0) + (if (outerChunked) 1 else 0)) {
                        0 -> DIRECT_LIST_BREAKS_0
                        1 -> DIRECT_LIST_BREAKS_1
                        else -> DIRECT_LIST_BREAKS_2
                    }
                cursor.push(items, 0, listFlag)
            }
        }

        private sealed class FromDataItemFrame {
            class ListFrame(
                val source: CborArray,
                val out: ArrayList<PlutusData>,
                val constrAlternativeBits: Long?,
                val useGeneralTag102: Boolean,
                val generalOuterChunked: Boolean,
                val chunked: Boolean,
                var nextIndex: kotlin.Int,
            ) : FromDataItemFrame()

            class MapFrame(
                val source: kotlin.collections.List<Pair<CborDataItem, CborDataItem>>,
                val out: ArrayList<Pair<PlutusData, PlutusData>>,
                val chunked: Boolean,
                var nextIndex: kotlin.Int,
                var pendingKey: PlutusData? = null,
            ) : FromDataItemFrame()
        }

        private fun readDefiniteMapHeaderCountOrNegative(slice: LongByteBuffer): Long {
            val rem = slice.remaining()
            if (rem < 1L) return -1L
            val pos = slice.position()
            val b0 = slice.get(pos).toInt() and 0xff
            if ((b0 ushr 5) != 5) return -1L
            return when (val info = b0 and 31) {
                in 0..23 -> info.toLong()
                24 -> if (rem < 2L) -1L else (slice.get(pos + 1L).toInt() and 0xff).toLong()
                25 -> {
                    if (rem < 3L) {
                        -1L
                    } else {
                        (
                            ((slice.get(pos + 1L).toInt() and 0xff) shl 8) or
                                (slice.get(pos + 2L).toInt() and 0xff)
                        ).toLong()
                    }
                }
                26 -> {
                    if (rem < 5L) {
                        -1L
                    } else {
                        ((slice.get(pos + 1L).toLong() and 0xffL) shl 24) or
                            ((slice.get(pos + 2L).toLong() and 0xffL) shl 16) or
                            ((slice.get(pos + 3L).toLong() and 0xffL) shl 8) or
                            (slice.get(pos + 4L).toLong() and 0xffL)
                    }
                }
                27 -> {
                    if (rem < 9L) {
                        -1L
                    } else {
                        val v =
                            ((slice.get(pos + 1L).toLong() and 0xffL) shl 56) or
                                ((slice.get(pos + 2L).toLong() and 0xffL) shl 48) or
                                ((slice.get(pos + 3L).toLong() and 0xffL) shl 40) or
                                ((slice.get(pos + 4L).toLong() and 0xffL) shl 32) or
                                ((slice.get(pos + 5L).toLong() and 0xffL) shl 24) or
                                ((slice.get(pos + 6L).toLong() and 0xffL) shl 16) or
                                ((slice.get(pos + 7L).toLong() and 0xffL) shl 8) or
                                (slice.get(pos + 8L).toLong() and 0xffL)
                        if (v < 0L) -1L else v
                    }
                }
                else -> -1L
            }
        }

        private fun tryReparseCollapsedMapSlice(
            map: CborMap,
            era: CardanoEra,
        ): PlutusData? {
            if (Cbor.hasRetainedDuplicatePairs(map)) return null
            val rawSlice = Cbor.rawSliceOrNull(map) ?: return null
            val rem = rawSlice.remaining()
            if (rem < 5L) return null
            val declaredEntries = readDefiniteMapHeaderCountOrNegative(rawSlice)
            if (declaredEntries >= 0L && declaredEntries == map.size.toLong()) return null
            val sliceCfg = plutusDecoderConfig(era.decoderConfig, era.decoderConfig.streamConstraints.maxDocumentBytes)
            val maxBytes = sliceCfg.streamConstraints.maxDocumentBytes
            if (rem > maxBytes) {
                throw CborException("PlutusData CBOR payload length ($rem bytes) exceeds maxMessageBytes ($maxBytes)")
            }
            return CardanoParserPool.withBorrowedParser(rawSlice, sliceCfg) { parser ->
                val decoded = readFromBlocking(parser, era)
                if (parser.nextTokenBlocking() != null) {
                    throw CborException(
                        "Trailing bytes after PlutusData item at offset ${parser.currentOffset}",
                        offset = parser.currentOffset,
                        containerPath = "$",
                    )
                }
                decoded
            }
        }

        private fun fromDataItemIterative(
            root: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData {
            val stack = ArrayDeque<FromDataItemFrame>()
            var current: CborDataItem = root
            while (true) {
                var completed: PlutusData
                val innerTag = current.tag
                if (innerTag != null) {
                    if (innerTag.tag != null) {
                        throw CborException("PlutusData does not allow nested enclosing tags (${innerTag.tag!!.ulongValue}(${innerTag.ulongValue}))")
                    }
                    val tagNum = innerTag.ulongValue
                    when {
                        tagNum in COMPACT_CONSTR_FIRST..COMPACT_CONSTR_LAST -> {
                            val array = requireArray(current, "PlutusData Constr tag $tagNum")
                            val alt = tagNum - COMPACT_CONSTR_FIRST
                            if (array.isEmpty()) {
                                completed =
                                    Constr.fromDecoded(
                                        alternative = alt,
                                        fields = emptyList(),
                                        useGeneralTag102 = false,
                                        generalOuterChunked = false,
                                        fieldsChunked = array.chunked,
                                    )
                            } else {
                                stack.addLast(
                                    FromDataItemFrame.ListFrame(
                                        source = array,
                                        out = ArrayList(array.size),
                                        constrAlternativeBits = alt.toLong(),
                                        useGeneralTag102 = false,
                                        generalOuterChunked = false,
                                        chunked = array.chunked,
                                        nextIndex = 1,
                                    ),
                                )
                                current = array[0]
                                continue
                            }
                        }
                        tagNum in EXTENDED_CONSTR_FIRST..EXTENDED_CONSTR_LAST -> {
                            val array = requireArray(current, "PlutusData Constr tag $tagNum")
                            val alt = (tagNum - EXTENDED_CONSTR_FIRST) + 7uL
                            if (array.isEmpty()) {
                                completed =
                                    Constr.fromDecoded(
                                        alternative = alt,
                                        fields = emptyList(),
                                        useGeneralTag102 = false,
                                        generalOuterChunked = false,
                                        fieldsChunked = array.chunked,
                                    )
                            } else {
                                stack.addLast(
                                    FromDataItemFrame.ListFrame(
                                        source = array,
                                        out = ArrayList(array.size),
                                        constrAlternativeBits = alt.toLong(),
                                        useGeneralTag102 = false,
                                        generalOuterChunked = false,
                                        chunked = array.chunked,
                                        nextIndex = 1,
                                    ),
                                )
                                current = array[0]
                                continue
                            }
                        }
                        tagNum == GENERAL_CONSTR_TAG_ULONG -> {
                            val pair = requireArray(current, "PlutusData general Constr tag 102")
                            if (pair.size != 2) {
                                throw CborException("PlutusData Constr tag 102 requires a 2-element array, got size=${pair.size} chunked=${pair.chunked}")
                            }
                            val discItem = pair[0]
                            if (discItem !is CborInteger || discItem.tag != null || discItem.majorType != CborMajorType.POSITIVE_INTEGER) {
                                throw CborException("PlutusData Constr tag 102 discriminator must be an untagged unsigned 64-bit integer, got $discItem")
                            }
                            val fieldsArray = requireArray(pair[1], "PlutusData Constr tag 102 fields")
                            if (fieldsArray.tag != null) {
                                throw CborException("PlutusData Constr tag 102 fields list must be untagged, got tag ${fieldsArray.tag!!.ulongValue}")
                            }
                            val alt = discItem.ulongValue
                            if (fieldsArray.isEmpty()) {
                                completed =
                                    Constr.fromDecoded(
                                        alternative = alt,
                                        fields = emptyList(),
                                        useGeneralTag102 = true,
                                        generalOuterChunked = pair.chunked,
                                        fieldsChunked = fieldsArray.chunked,
                                    )
                            } else {
                                stack.addLast(
                                    FromDataItemFrame.ListFrame(
                                        source = fieldsArray,
                                        out = ArrayList(fieldsArray.size),
                                        constrAlternativeBits = alt.toLong(),
                                        useGeneralTag102 = true,
                                        generalOuterChunked = pair.chunked,
                                        chunked = fieldsArray.chunked,
                                        nextIndex = 1,
                                    ),
                                )
                                current = fieldsArray[0]
                                continue
                            }
                        }
                        tagNum == 2uL || tagNum == 3uL -> {
                            if (current !is CborByteString) {
                                throw CborException("PlutusData bignum tag $tagNum requires a byte string, got ${current.majorType}")
                            }
                            validateBoundedBytes(current, "PlutusData bignum (tag $tagNum)")
                            completed = decodePlutusBignum(tagNum, extractBytes(current))
                        }
                        else -> throw CborException("Unsupported CBOR tag $tagNum in PlutusData")
                    }
                } else {
                    when (current) {
                        is CborInteger -> {
                            val kind = if (current.majorType == CborMajorType.NEGATIVE_INTEGER) Int.KIND_NEGATIVE else Int.KIND_UNSIGNED
                            completed = Int.fromUnsignedBits(kind, current.ulongValue.toLong())
                        }
                        is CborByteString -> {
                            validateBoundedBytes(current, "PlutusData byte string")
                            completed = Bytes(extractBytes(current))
                        }
                        is CborArray -> {
                            current.getOrNull(0L)
                            if (current.isEmpty()) {
                                completed = List.fromDecoded(emptyList(), chunked = current.chunked)
                            } else {
                                stack.addLast(
                                    FromDataItemFrame.ListFrame(
                                        source = current,
                                        out = ArrayList(current.size),
                                        constrAlternativeBits = null,
                                        useGeneralTag102 = false,
                                        generalOuterChunked = false,
                                        chunked = current.chunked,
                                        nextIndex = 1,
                                    ),
                                )
                                current = current[0]
                                continue
                            }
                        }
                        is CborMap -> {
                            val reparsed = tryReparseCollapsedMapSlice(current, era)
                            if (reparsed != null) {
                                completed = reparsed
                            } else {
                                val pairs = current.entryPairs
                                if (pairs.isEmpty()) {
                                    completed = Map.fromDecoded(emptyList(), chunked = current.chunked)
                                } else {
                                    stack.addLast(
                                        FromDataItemFrame.MapFrame(
                                            source = pairs,
                                            out = ArrayList(pairs.size),
                                            chunked = current.chunked,
                                            nextIndex = 0,
                                            pendingKey = null,
                                        ),
                                    )
                                    current = pairs[0].first
                                    continue
                                }
                            }
                        }
                        else -> throw CborException("Unsupported CBOR item ${current.majorType} in PlutusData (text strings, floats, and simple values are invalid)")
                    }
                }

                while (true) {
                    if (stack.isEmpty()) return completed
                    when (val parent = stack.last()) {
                        is FromDataItemFrame.ListFrame -> {
                            parent.out.add(completed)
                            if (parent.nextIndex < parent.source.size) {
                                current = parent.source[parent.nextIndex++]
                                break
                            }
                            stack.removeLast()
                            completed =
                                if (parent.constrAlternativeBits != null) {
                                    Constr.fromDecoded(
                                        alternative = parent.constrAlternativeBits.toULong(),
                                        fields = parent.out,
                                        useGeneralTag102 = parent.useGeneralTag102,
                                        generalOuterChunked = parent.generalOuterChunked,
                                        fieldsChunked = parent.chunked,
                                    )
                                } else {
                                    List.fromDecoded(parent.out, chunked = parent.chunked)
                                }
                        }
                        is FromDataItemFrame.MapFrame -> {
                            val k = parent.pendingKey
                            if (k == null) {
                                parent.pendingKey = completed
                                current = parent.source[parent.nextIndex].second
                                break
                            } else {
                                parent.out.add(k to completed)
                                parent.pendingKey = null
                                parent.nextIndex++
                                if (parent.nextIndex < parent.source.size) {
                                    current = parent.source[parent.nextIndex].first
                                    break
                                }
                                stack.removeLast()
                                completed = Map.fromDecoded(parent.out, chunked = parent.chunked)
                            }
                        }
                    }
                }
            }
        }

        // =========================================================================================
        // Iterative toCanonical, equals, hashCode, compareTo, and toString for deep PlutusData ASTs
        // =========================================================================================

        private sealed class CanonicalFrame {
            class SeqCanonicalFrame(
                val source: kotlin.collections.List<PlutusData>,
                val out: ArrayList<PlutusData>,
                val constrAlternativeBits: Long?,
                var nextIndex: kotlin.Int,
            ) : CanonicalFrame()

            class MapCanonicalFrame(
                val source: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
                val out: ArrayList<Pair<PlutusData, PlutusData>>,
                var nextIndex: kotlin.Int,
                var pendingKey: PlutusData? = null,
            ) : CanonicalFrame()
        }

        private fun plutusToCanonicalIterative(root: PlutusData): PlutusData {
            val stack = ArrayDeque<CanonicalFrame>()
            var current: PlutusData = root
            while (true) {
                var completed: PlutusData =
                    when (current) {
                        is Int, is Bytes -> current
                        is List -> {
                            if (current.items.isEmpty()) {
                                List(emptyList())
                            } else {
                                stack.addLast(
                                    CanonicalFrame.SeqCanonicalFrame(
                                        source = current.items,
                                        out = ArrayList(current.items.size),
                                        constrAlternativeBits = null,
                                        nextIndex = 1,
                                    ),
                                )
                                current = current.items[0]
                                continue
                            }
                        }
                        is Constr -> {
                            if (current.fields.isEmpty()) {
                                Constr.fromULong(current.ulongAlternative, emptyList())
                            } else {
                                stack.addLast(
                                    CanonicalFrame.SeqCanonicalFrame(
                                        source = current.fields,
                                        out = ArrayList(current.fields.size),
                                        constrAlternativeBits = current.rawAlternativeBits,
                                        nextIndex = 1,
                                    ),
                                )
                                current = current.fields[0]
                                continue
                            }
                        }
                        is Map -> {
                            if (current.entries.isEmpty()) {
                                Map(emptyList())
                            } else {
                                stack.addLast(
                                    CanonicalFrame.MapCanonicalFrame(
                                        source = current.entries,
                                        out = ArrayList(current.entries.size),
                                        nextIndex = 0,
                                        pendingKey = null,
                                    ),
                                )
                                current = current.entries[0].first
                                continue
                            }
                        }
                    }

                while (true) {
                    if (stack.isEmpty()) return completed
                    when (val parent = stack.last()) {
                        is CanonicalFrame.SeqCanonicalFrame -> {
                            parent.out.add(completed)
                            if (parent.nextIndex < parent.source.size) {
                                current = parent.source[parent.nextIndex++]
                                break
                            }
                            stack.removeLast()
                            completed =
                                if (parent.constrAlternativeBits != null) {
                                    Constr.fromULong(parent.constrAlternativeBits.toULong(), parent.out)
                                } else {
                                    List(parent.out)
                                }
                        }
                        is CanonicalFrame.MapCanonicalFrame -> {
                            val k = parent.pendingKey
                            if (k == null) {
                                parent.pendingKey = completed
                                current = parent.source[parent.nextIndex].second
                                break
                            } else {
                                parent.out.add(k to completed)
                                parent.pendingKey = null
                                parent.nextIndex++
                                if (parent.nextIndex < parent.source.size) {
                                    current = parent.source[parent.nextIndex].first
                                    break
                                }
                                stack.removeLast()
                                completed = Map(parent.out)
                            }
                        }
                    }
                }
            }
        }

        @JvmSynthetic
        internal fun plutusEqualsIterative(
            left: PlutusData,
            right: PlutusData,
        ): Boolean {
            val stack = ArrayDeque<Pair<PlutusData, PlutusData>>()
            stack.addLast(left to right)
            while (stack.isNotEmpty()) {
                val (a, b) = stack.removeLast()
                if (a === b) continue
                when {
                    a is Constr && b is Constr -> {
                        if (a.ulongAlternative != b.ulongAlternative || a.fields.size != b.fields.size) return false
                        for (i in a.fields.lastIndex downTo 0) {
                            stack.addLast(a.fields[i] to b.fields[i])
                        }
                    }
                    a is List && b is List -> {
                        if (a.items.size != b.items.size) return false
                        for (i in a.items.lastIndex downTo 0) {
                            stack.addLast(a.items[i] to b.items[i])
                        }
                    }
                    a is Map && b is Map -> {
                        if (a.entries.size != b.entries.size) return false
                        for (i in a.entries.lastIndex downTo 0) {
                            val (ak, av) = a.entries[i]
                            val (bk, bv) = b.entries[i]
                            stack.addLast(av to bv)
                            stack.addLast(ak to bk)
                        }
                    }
                    a is Int && b is Int -> if (a != b) return false
                    a is Bytes && b is Bytes -> if (!a.rawBytes.contentEquals(b.rawBytes)) return false
                    else -> return false
                }
            }
            return true
        }

        private sealed class HashFrame {
            class ListHashFrame(
                val owner: PlutusData,
                val items: kotlin.collections.List<PlutusData>,
                val constrAltHash: kotlin.Int?,
                var nextIndex: kotlin.Int,
                var acc: kotlin.Int = 1,
            ) : HashFrame()

            class MapHashFrame(
                val owner: Map,
                val entries: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
                var nextIndex: kotlin.Int,
                var keyHash: kotlin.Int = 0,
                var awaitingValue: Boolean = false,
                var acc: kotlin.Int = 1,
            ) : HashFrame()
        }

        private const val UNRESOLVED_HASH_PACKED: Long = 0L

        private fun packResolvedHash(h: kotlin.Int): Long = (1L shl 32) or (h.toLong() and 0xffffffffL)

        private fun fastLeafOrCachedHash(item: PlutusData): Long =
            when (item) {
                is Int -> packResolvedHash(item.hashCode())
                is Bytes -> packResolvedHash(item.hashCode())
                is List -> {
                    if (item.hasCachedHash()) {
                        packResolvedHash(item.rawCachedHash())
                    } else if (item.items.isEmpty()) {
                        packResolvedHash(item.storeCachedHash(1))
                    } else {
                        UNRESOLVED_HASH_PACKED
                    }
                }
                is Constr -> {
                    if (item.hasCachedHash()) {
                        packResolvedHash(item.rawCachedHash())
                    } else if (item.fields.isEmpty()) {
                        packResolvedHash(item.storeCachedHash(31 * java.lang.Long.hashCode(item.rawAlternativeBits) + 1))
                    } else {
                        UNRESOLVED_HASH_PACKED
                    }
                }
                is Map -> {
                    if (item.hasCachedHash()) {
                        packResolvedHash(item.rawCachedHash())
                    } else if (item.entries.isEmpty()) {
                        packResolvedHash(item.storeCachedHash(1))
                    } else {
                        UNRESOLVED_HASH_PACKED
                    }
                }
            }

        @JvmSynthetic
        internal fun plutusHashCodeIterative(root: PlutusData): kotlin.Int {
            val immediate = fastLeafOrCachedHash(root)
            if (immediate != UNRESOLVED_HASH_PACKED) return immediate.toInt()

            var stack: ArrayDeque<HashFrame>? = null
            var current: PlutusData = root
            while (true) {
                var completedHash: kotlin.Int =
                    when (current) {
                        is Int -> current.hashCode()
                        is Bytes -> current.hashCode()
                        is List -> {
                            if (current.hasCachedHash()) {
                                current.rawCachedHash()
                            } else {
                                val items = current.items
                                var acc = 1
                                var idx = 0
                                var pushedChild: PlutusData? = null
                                while (idx < items.size) {
                                    val child = items[idx++]
                                    val ch = fastLeafOrCachedHash(child)
                                    if (ch != UNRESOLVED_HASH_PACKED) {
                                        acc = 31 * acc + ch.toInt()
                                    } else {
                                        val s = stack ?: ArrayDeque<HashFrame>().also { stack = it }
                                        s.addLast(
                                            HashFrame.ListHashFrame(
                                                owner = current,
                                                items = items,
                                                constrAltHash = null,
                                                nextIndex = idx,
                                                acc = acc,
                                            ),
                                        )
                                        pushedChild = child
                                        break
                                    }
                                }
                                if (pushedChild != null) {
                                    current = pushedChild
                                    continue
                                }
                                current.storeCachedHash(acc)
                            }
                        }
                        is Constr -> {
                            if (current.hasCachedHash()) {
                                current.rawCachedHash()
                            } else {
                                val altHash = java.lang.Long.hashCode(current.rawAlternativeBits)
                                val fields = current.fields
                                var acc = 1
                                var idx = 0
                                var pushedChild: PlutusData? = null
                                while (idx < fields.size) {
                                    val child = fields[idx++]
                                    val ch = fastLeafOrCachedHash(child)
                                    if (ch != UNRESOLVED_HASH_PACKED) {
                                        acc = 31 * acc + ch.toInt()
                                    } else {
                                        val s = stack ?: ArrayDeque<HashFrame>().also { stack = it }
                                        s.addLast(
                                            HashFrame.ListHashFrame(
                                                owner = current,
                                                items = fields,
                                                constrAltHash = altHash,
                                                nextIndex = idx,
                                                acc = acc,
                                            ),
                                        )
                                        pushedChild = child
                                        break
                                    }
                                }
                                if (pushedChild != null) {
                                    current = pushedChild
                                    continue
                                }
                                current.storeCachedHash(31 * altHash + acc)
                            }
                        }
                        is Map -> {
                            if (current.hasCachedHash()) {
                                current.rawCachedHash()
                            } else {
                                val entries = current.entries
                                var acc = 1
                                var idx = 0
                                var pushedChild: PlutusData? = null
                                while (idx < entries.size) {
                                    val pair = entries[idx]
                                    val kh = fastLeafOrCachedHash(pair.first)
                                    if (kh == UNRESOLVED_HASH_PACKED) {
                                        val s = stack ?: ArrayDeque<HashFrame>().also { stack = it }
                                        s.addLast(
                                            HashFrame.MapHashFrame(
                                                owner = current,
                                                entries = entries,
                                                nextIndex = idx,
                                                keyHash = 0,
                                                awaitingValue = false,
                                                acc = acc,
                                            ),
                                        )
                                        pushedChild = pair.first
                                        break
                                    }
                                    val vh = fastLeafOrCachedHash(pair.second)
                                    if (vh == UNRESOLVED_HASH_PACKED) {
                                        val s = stack ?: ArrayDeque<HashFrame>().also { stack = it }
                                        s.addLast(
                                            HashFrame.MapHashFrame(
                                                owner = current,
                                                entries = entries,
                                                nextIndex = idx,
                                                keyHash = kh.toInt(),
                                                awaitingValue = true,
                                                acc = acc,
                                            ),
                                        )
                                        pushedChild = pair.second
                                        break
                                    }
                                    acc = 31 * acc + (31 * kh.toInt() + vh.toInt())
                                    idx++
                                }
                                if (pushedChild != null) {
                                    current = pushedChild
                                    continue
                                }
                                current.storeCachedHash(acc)
                            }
                        }
                    }

                while (true) {
                    val s = stack
                    if (s == null || s.isEmpty()) return completedHash
                    when (val parent = s.last()) {
                        is HashFrame.ListHashFrame -> {
                            parent.acc = 31 * parent.acc + completedHash
                            var pushedNext: PlutusData? = null
                            while (parent.nextIndex < parent.items.size) {
                                val nextItem = parent.items[parent.nextIndex++]
                                val ch = fastLeafOrCachedHash(nextItem)
                                if (ch != UNRESOLVED_HASH_PACKED) {
                                    parent.acc = 31 * parent.acc + ch.toInt()
                                } else {
                                    pushedNext = nextItem
                                    break
                                }
                            }
                            if (pushedNext != null) {
                                current = pushedNext
                                break
                            }
                            s.removeLast()
                            completedHash =
                                if (parent.constrAltHash != null) {
                                    (parent.owner as Constr).storeCachedHash(31 * parent.constrAltHash + parent.acc)
                                } else {
                                    (parent.owner as List).storeCachedHash(parent.acc)
                                }
                        }
                        is HashFrame.MapHashFrame -> {
                            if (!parent.awaitingValue) {
                                val valItem = parent.entries[parent.nextIndex].second
                                val vh = fastLeafOrCachedHash(valItem)
                                if (vh == UNRESOLVED_HASH_PACKED) {
                                    parent.keyHash = completedHash
                                    parent.awaitingValue = true
                                    current = valItem
                                    break
                                }
                                parent.acc = 31 * parent.acc + (31 * completedHash + vh.toInt())
                                parent.nextIndex++
                            } else {
                                val pairHash = 31 * parent.keyHash + completedHash
                                parent.acc = 31 * parent.acc + pairHash
                                parent.awaitingValue = false
                                parent.nextIndex++
                            }
                            var pushedNext: PlutusData? = null
                            while (parent.nextIndex < parent.entries.size) {
                                val pair = parent.entries[parent.nextIndex]
                                val kh = fastLeafOrCachedHash(pair.first)
                                if (kh == UNRESOLVED_HASH_PACKED) {
                                    pushedNext = pair.first
                                    break
                                }
                                val vh = fastLeafOrCachedHash(pair.second)
                                if (vh == UNRESOLVED_HASH_PACKED) {
                                    parent.keyHash = kh.toInt()
                                    parent.awaitingValue = true
                                    pushedNext = pair.second
                                    break
                                }
                                parent.acc = 31 * parent.acc + (31 * kh.toInt() + vh.toInt())
                                parent.nextIndex++
                            }
                            if (pushedNext != null) {
                                current = pushedNext
                                break
                            }
                            s.removeLast()
                            completedHash = parent.owner.storeCachedHash(parent.acc)
                        }
                    }
                }
            }
        }

        private fun variantOrdinal(data: PlutusData): kotlin.Int =
            when (data) {
                is Constr -> 0
                is Map -> 1
                is List -> 2
                is Int -> 3
                is Bytes -> 4
            }

        private sealed class CompareFrame {
            class SeqFrame(
                val leftItems: kotlin.collections.List<PlutusData>,
                val rightItems: kotlin.collections.List<PlutusData>,
                var nextIndex: kotlin.Int,
            ) : CompareFrame()

            class MapCompareFrame(
                val leftEntries: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
                val rightEntries: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
                var nextIndex: kotlin.Int,
                var comparingValue: Boolean,
            ) : CompareFrame()
        }

        @JvmSynthetic
        internal fun plutusCompareIterative(
            left: PlutusData,
            right: PlutusData,
        ): kotlin.Int {
            val stack = ArrayDeque<CompareFrame>()
            var a: PlutusData = left
            var b: PlutusData = right
            while (true) {
                if (a !== b) {
                    val ordA = variantOrdinal(a)
                    val ordB = variantOrdinal(b)
                    if (ordA != ordB) return ordA.compareTo(ordB)
                    when (a) {
                        is Int -> {
                            val cmp = comparePlutusInts(a, b as Int)
                            if (cmp != 0) return cmp
                        }
                        is Bytes -> {
                            val cmp = Arrays.compareUnsigned(a.rawBytes, (b as Bytes).rawBytes)
                            if (cmp != 0) return cmp
                        }
                        is Constr -> {
                            val bc = b as Constr
                            val altCmp = java.lang.Long.compareUnsigned(a.rawAlternativeBits, bc.rawAlternativeBits)
                            if (altCmp != 0) return altCmp
                            if (a.fields.isEmpty() || bc.fields.isEmpty()) {
                                val lenCmp = a.fields.size.compareTo(bc.fields.size)
                                if (lenCmp != 0) return lenCmp
                            } else {
                                stack.addLast(CompareFrame.SeqFrame(a.fields, bc.fields, nextIndex = 1))
                                a = a.fields[0]
                                b = bc.fields[0]
                                continue
                            }
                        }
                        is List -> {
                            val bl = b as List
                            if (a.items.isEmpty() || bl.items.isEmpty()) {
                                val lenCmp = a.items.size.compareTo(bl.items.size)
                                if (lenCmp != 0) return lenCmp
                            } else {
                                stack.addLast(CompareFrame.SeqFrame(a.items, bl.items, nextIndex = 1))
                                a = a.items[0]
                                b = bl.items[0]
                                continue
                            }
                        }
                        is Map -> {
                            val bm = b as Map
                            if (a.entries.isEmpty() || bm.entries.isEmpty()) {
                                val lenCmp = a.entries.size.compareTo(bm.entries.size)
                                if (lenCmp != 0) return lenCmp
                            } else {
                                stack.addLast(CompareFrame.MapCompareFrame(a.entries, bm.entries, nextIndex = 0, comparingValue = false))
                                a = a.entries[0].first
                                b = bm.entries[0].first
                                continue
                            }
                        }
                    }
                }

                var advanced = false
                while (stack.isNotEmpty()) {
                    when (val top = stack.last()) {
                        is CompareFrame.SeqFrame -> {
                            val minLen = minOf(top.leftItems.size, top.rightItems.size)
                            if (top.nextIndex < minLen) {
                                val idx = top.nextIndex++
                                a = top.leftItems[idx]
                                b = top.rightItems[idx]
                                advanced = true
                                break
                            }
                            stack.removeLast()
                            val lenCmp = top.leftItems.size.compareTo(top.rightItems.size)
                            if (lenCmp != 0) return lenCmp
                        }
                        is CompareFrame.MapCompareFrame -> {
                            if (!top.comparingValue) {
                                top.comparingValue = true
                                a = top.leftEntries[top.nextIndex].second
                                b = top.rightEntries[top.nextIndex].second
                                advanced = true
                                break
                            }
                            top.comparingValue = false
                            top.nextIndex++
                            val minLen = minOf(top.leftEntries.size, top.rightEntries.size)
                            if (top.nextIndex < minLen) {
                                a = top.leftEntries[top.nextIndex].first
                                b = top.rightEntries[top.nextIndex].first
                                advanced = true
                                break
                            }
                            stack.removeLast()
                            val lenCmp = top.leftEntries.size.compareTo(top.rightEntries.size)
                            if (lenCmp != 0) return lenCmp
                        }
                    }
                }
                if (!advanced) return 0
            }
        }

        private sealed class ToStringFrame {
            class SeqStringFrame(
                val items: kotlin.collections.List<PlutusData>,
                var nextIndex: kotlin.Int,
            ) : ToStringFrame()

            class MapStringFrame(
                val entries: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
                var nextIndex: kotlin.Int,
                var awaitingValue: Boolean,
            ) : ToStringFrame()
        }

        @JvmSynthetic
        internal fun plutusToStringIterative(root: PlutusData): String {
            val sb = StringBuilder(64)
            val stack = ArrayDeque<ToStringFrame>()
            var current: PlutusData = root
            while (true) {
                when (current) {
                    is Int -> {
                        sb.append("PlutusData.Int(value=")
                        current.appendDecimalTo(sb)
                        sb.append(')')
                    }
                    is Bytes -> sb.append("PlutusData.Bytes(hex=").append(current.rawBytes.toHexString()).append(')')
                    is Constr -> {
                        sb.append("PlutusData.Constr(alternative=").append(current.ulongAlternative).append(", fields=[")
                        if (current.fields.isEmpty()) {
                            sb.append("])")
                        } else {
                            stack.addLast(ToStringFrame.SeqStringFrame(current.fields, nextIndex = 1))
                            current = current.fields[0]
                            continue
                        }
                    }
                    is List -> {
                        sb.append("PlutusData.List(items=[")
                        if (current.items.isEmpty()) {
                            sb.append("])")
                        } else {
                            stack.addLast(ToStringFrame.SeqStringFrame(current.items, nextIndex = 1))
                            current = current.items[0]
                            continue
                        }
                    }
                    is Map -> {
                        sb.append("PlutusData.Map(entries=[")
                        if (current.entries.isEmpty()) {
                            sb.append("])")
                        } else {
                            sb.append('(')
                            stack.addLast(ToStringFrame.MapStringFrame(current.entries, nextIndex = 0, awaitingValue = false))
                            current = current.entries[0].first
                            continue
                        }
                    }
                }

                while (true) {
                    if (stack.isEmpty()) return sb.toString()
                    when (val top = stack.last()) {
                        is ToStringFrame.SeqStringFrame -> {
                            if (top.nextIndex < top.items.size) {
                                sb.append(", ")
                                current = top.items[top.nextIndex++]
                                break
                            }
                            stack.removeLast()
                            sb.append("])")
                        }
                        is ToStringFrame.MapStringFrame -> {
                            if (!top.awaitingValue) {
                                top.awaitingValue = true
                                sb.append(", ")
                                current = top.entries[top.nextIndex].second
                                break
                            } else {
                                sb.append(')')
                                top.awaitingValue = false
                                top.nextIndex++
                                if (top.nextIndex < top.entries.size) {
                                    sb.append(", (")
                                    current = top.entries[top.nextIndex].first
                                    break
                                }
                                stack.removeLast()
                                sb.append("])")
                            }
                        }
                    }
                }
            }
        }

        // =========================================================================================
        // Zero-dependency iterative Cardano Detailed-Schema JSON codecs (toJson & fromJson)
        // =========================================================================================

        private sealed class JsonWriteFrame {
            class SeqJsonFrame(
                val items: kotlin.collections.List<PlutusData>,
                var nextIndex: kotlin.Int,
                val outerIndent: kotlin.Int,
            ) : JsonWriteFrame()

            class MapJsonFrame(
                val entries: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
                var nextIndex: kotlin.Int,
                var awaitingValue: Boolean,
                val outerIndent: kotlin.Int,
            ) : JsonWriteFrame()
        }

        private fun appendJsonIndent(
            sb: StringBuilder,
            levels: kotlin.Int,
        ) {
            repeat(levels * 2) { sb.append(' ') }
        }

        private fun plutusToJsonIterative(
            root: PlutusData,
            pretty: Boolean,
        ): String {
            val sb = StringBuilder(64)
            val stack = ArrayDeque<JsonWriteFrame>()
            var current: PlutusData = root
            var currentIndent = 0
            while (true) {
                when (current) {
                    is Int -> {
                        sb.append(if (pretty) "{\"int\": " else "{\"int\":")
                        current.appendDecimalTo(sb)
                        sb.append('}')
                    }
                    is Bytes -> {
                        sb.append(if (pretty) "{\"bytes\": \"" else "{\"bytes\":\"")
                        sb.append(current.rawBytes.toHexString())
                        sb.append("\"}")
                    }
                    is List -> {
                        if (current.items.isEmpty()) {
                            sb.append(if (pretty) "{\"list\": []}" else "{\"list\":[]}")
                        } else {
                            if (pretty) {
                                sb.append("{\n")
                                appendJsonIndent(sb, currentIndent + 1)
                                sb.append("\"list\": [\n")
                                appendJsonIndent(sb, currentIndent + 2)
                            } else {
                                sb.append("{\"list\":[")
                            }
                            stack.addLast(JsonWriteFrame.SeqJsonFrame(current.items, nextIndex = 1, outerIndent = currentIndent))
                            current = current.items[0]
                            currentIndent += 2
                            continue
                        }
                    }
                    is Constr -> {
                        if (current.fields.isEmpty()) {
                            if (pretty) {
                                sb.append("{\"constructor\": ").append(current.ulongAlternative).append(", \"fields\": []}")
                            } else {
                                sb.append("{\"constructor\":").append(current.ulongAlternative).append(",\"fields\":[]}")
                            }
                        } else {
                            if (pretty) {
                                sb.append("{\n")
                                appendJsonIndent(sb, currentIndent + 1)
                                sb.append("\"constructor\": ").append(current.ulongAlternative).append(",\n")
                                appendJsonIndent(sb, currentIndent + 1)
                                sb.append("\"fields\": [\n")
                                appendJsonIndent(sb, currentIndent + 2)
                            } else {
                                sb.append("{\"constructor\":").append(current.ulongAlternative).append(",\"fields\":[")
                            }
                            stack.addLast(JsonWriteFrame.SeqJsonFrame(current.fields, nextIndex = 1, outerIndent = currentIndent))
                            current = current.fields[0]
                            currentIndent += 2
                            continue
                        }
                    }
                    is Map -> {
                        if (current.entries.isEmpty()) {
                            sb.append(if (pretty) "{\"map\": []}" else "{\"map\":[]}")
                        } else {
                            if (pretty) {
                                sb.append("{\n")
                                appendJsonIndent(sb, currentIndent + 1)
                                sb.append("\"map\": [\n")
                                appendJsonIndent(sb, currentIndent + 2)
                                sb.append("{\n")
                                appendJsonIndent(sb, currentIndent + 3)
                                sb.append("\"k\": ")
                            } else {
                                sb.append("{\"map\":[{\"k\":")
                            }
                            stack.addLast(
                                JsonWriteFrame.MapJsonFrame(
                                    entries = current.entries,
                                    nextIndex = 0,
                                    awaitingValue = false,
                                    outerIndent = currentIndent,
                                ),
                            )
                            current = current.entries[0].first
                            currentIndent += 3
                            continue
                        }
                    }
                }

                while (true) {
                    if (stack.isEmpty()) return sb.toString()
                    when (val top = stack.last()) {
                        is JsonWriteFrame.SeqJsonFrame -> {
                            if (top.nextIndex < top.items.size) {
                                if (pretty) {
                                    sb.append(",\n")
                                    appendJsonIndent(sb, top.outerIndent + 2)
                                } else {
                                    sb.append(',')
                                }
                                current = top.items[top.nextIndex++]
                                currentIndent = top.outerIndent + 2
                                break
                            }
                            stack.removeLast()
                            if (pretty) {
                                sb.append('\n')
                                appendJsonIndent(sb, top.outerIndent + 1)
                                sb.append("]\n")
                                appendJsonIndent(sb, top.outerIndent)
                                sb.append('}')
                            } else {
                                sb.append("]}")
                            }
                        }
                        is JsonWriteFrame.MapJsonFrame -> {
                            if (!top.awaitingValue) {
                                top.awaitingValue = true
                                if (pretty) {
                                    sb.append(",\n")
                                    appendJsonIndent(sb, top.outerIndent + 3)
                                    sb.append("\"v\": ")
                                } else {
                                    sb.append(",\"v\":")
                                }
                                current = top.entries[top.nextIndex].second
                                currentIndent = top.outerIndent + 3
                                break
                            } else {
                                top.awaitingValue = false
                                top.nextIndex++
                                if (top.nextIndex < top.entries.size) {
                                    if (pretty) {
                                        sb.append('\n')
                                        appendJsonIndent(sb, top.outerIndent + 2)
                                        sb.append("},\n")
                                        appendJsonIndent(sb, top.outerIndent + 2)
                                        sb.append("{\n")
                                        appendJsonIndent(sb, top.outerIndent + 3)
                                        sb.append("\"k\": ")
                                    } else {
                                        sb.append("},{\"k\":")
                                    }
                                    current = top.entries[top.nextIndex].first
                                    currentIndent = top.outerIndent + 3
                                    break
                                }
                                stack.removeLast()
                                if (pretty) {
                                    sb.append('\n')
                                    appendJsonIndent(sb, top.outerIndent + 2)
                                    sb.append("}\n")
                                    appendJsonIndent(sb, top.outerIndent + 1)
                                    sb.append("]\n")
                                    appendJsonIndent(sb, top.outerIndent)
                                    sb.append('}')
                                } else {
                                    sb.append("}]}")
                                }
                            }
                        }
                    }
                }
            }
        }

        private sealed class JsonReadFrame {
            class ListObjectFrame(
                val items: ArrayList<PlutusData>,
            ) : JsonReadFrame()

            class ConstrFieldsFrame(
                val altBits: Long,
                val needTrailingConstructor: Boolean,
                val items: ArrayList<PlutusData>,
            ) : JsonReadFrame()

            class MapObjectFrame(
                val entries: ArrayList<Pair<PlutusData, PlutusData>>,
            ) : JsonReadFrame()

            class MapEntryFrame(
                val firstWasKey: Boolean,
                var k: PlutusData? = null,
                var v: PlutusData? = null,
                var onSecondField: Boolean = false,
            ) : JsonReadFrame()
        }

        private class DetailedJsonReader(
            private val input: String,
        ) {
            var pos: kotlin.Int = 0

            fun skipWhitespace() {
                while (pos < input.length) {
                    when (input[pos]) {
                        ' ', '\t', '\r', '\n' -> pos++
                        else -> return
                    }
                }
            }

            fun peekChar(): Char {
                skipWhitespace()
                if (pos >= input.length) {
                    throw CborException("Unexpected end of PlutusData JSON at offset $pos")
                }
                return input[pos]
            }

            fun nextChar(): Char {
                val c = peekChar()
                pos++
                return c
            }

            fun expectChar(expected: Char) {
                val actual = nextChar()
                if (actual != expected) {
                    throw CborException("Expected '$expected' in PlutusData JSON at offset ${pos - 1}, got '$actual'")
                }
            }

            fun ensureEof() {
                skipWhitespace()
                if (pos != input.length) {
                    throw CborException("Trailing content after PlutusData JSON value at offset $pos")
                }
            }

            fun readString(): String {
                expectChar('"')
                val start = pos
                var sb: StringBuilder? = null
                var chunkStart = start
                while (pos < input.length) {
                    val c = input[pos]
                    if (c == '"') {
                        val end = pos
                        pos++
                        return if (sb == null) {
                            input.substring(start, end)
                        } else {
                            sb.append(input, chunkStart, end).toString()
                        }
                    }
                    if (c.code < 0x20) {
                        throw CborException("Unescaped control character (0x${c.code.toString(16)}) in JSON string at offset $pos")
                    }
                    if (c == '\\') {
                        if (sb == null) sb = StringBuilder(maxOf(16, (pos - start) + 16))
                        sb.append(input, chunkStart, pos)
                        pos++
                        if (pos >= input.length) {
                            throw CborException("Unterminated escape sequence in JSON string at offset $pos")
                        }
                        when (val esc = input[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) {
                                    throw CborException("Truncated \\uXXXX escape in JSON string at offset $pos")
                                }
                                var codeUnit = 0
                                repeat(4) {
                                    val hexVal = hexDigitValue(input[pos++])
                                    if (hexVal < 0) {
                                        throw CborException("Invalid hex digit in \\uXXXX escape at offset ${pos - 1}")
                                    }
                                    codeUnit = (codeUnit shl 4) or hexVal
                                }
                                sb.append(codeUnit.toChar())
                            }
                            else -> throw CborException("Invalid escape '\\$esc' in JSON string at offset ${pos - 1}")
                        }
                        chunkStart = pos
                    } else {
                        pos++
                    }
                }
                throw CborException("Unterminated JSON string starting at offset ${start - 1}")
            }

            fun readPlutusInt(): Int {
                skipWhitespace()
                val start = pos
                if (pos >= input.length) {
                    throw CborException("Expected JSON integer at offset $pos")
                }
                var negative = false
                if (input[pos] == '-') {
                    negative = true
                    pos++
                    if (pos >= input.length) {
                        throw CborException("Invalid JSON integer '-' at offset $start")
                    }
                }
                val firstDigitPos = pos
                val first = input[pos]
                if (first !in '0'..'9') {
                    throw CborException("Expected JSON integer at offset $start, got '$first'")
                }
                pos++
                if (first == '0') {
                    if (pos < input.length && input[pos] in '0'..'9') {
                        throw CborException("Leading zeros are not permitted in JSON integers at offset $firstDigitPos")
                    }
                } else {
                    while (pos < input.length && input[pos] in '0'..'9') {
                        pos++
                    }
                }
                if (pos < input.length && (input[pos] == '.' || input[pos] == 'e' || input[pos] == 'E')) {
                    throw CborException("Fractional or exponential JSON numbers are invalid in PlutusData at offset $start")
                }
                val digitCount = pos - firstDigitPos
                if (digitCount <= 18) {
                    var acc = 0L
                    for (i in firstDigitPos until pos) {
                        acc = acc * 10L + (input[i] - '0').toLong()
                    }
                    if (acc == 0L) return Int.fromUnsignedBits(Int.KIND_UNSIGNED, 0L)
                    return if (negative) Int(-acc) else Int(acc)
                }
                if (digitCount <= 20) {
                    var u = 0uL
                    var fitsU64 = true
                    var isExactTwoPow64 = false
                    for (i in firstDigitPos until pos) {
                        val d = (input[i] - '0').toULong()
                        if (u < 1844674407370955161uL || (u == 1844674407370955161uL && d <= 5uL)) {
                            u = u * 10uL + d
                        } else if (negative && i == pos - 1 && u == 1844674407370955161uL && d == 6uL) {
                            isExactTwoPow64 = true
                        } else {
                            fitsU64 = false
                            break
                        }
                    }
                    if (isExactTwoPow64) {
                        return Int.fromUnsignedBits(Int.KIND_NEGATIVE, -1L)
                    }
                    if (fitsU64) {
                        return if (!negative) {
                            Int.fromUnsignedBits(Int.KIND_UNSIGNED, u.toLong())
                        } else {
                            Int.fromUnsignedBits(Int.KIND_NEGATIVE, (u - 1uL).toLong())
                        }
                    }
                }
                val slice = input.substring(start, pos)
                return Int(BigInteger(slice))
            }

            fun readUnsignedLong(): ULong {
                skipWhitespace()
                val start = pos
                val parsed = readPlutusInt()
                if (parsed.rawKind != Int.KIND_UNSIGNED) {
                    throw CborException("PlutusData JSON constructor alternative must be in 0..2^64-1, got ${parsed.value} at offset $start")
                }
                return parsed.rawUnsignedBits.toULong()
            }

            fun readHexBytes(): ByteArray {
                val start = pos
                val hex = readString()
                if ((hex.length and 1) != 0) {
                    throw CborException("PlutusData JSON 'bytes' hex string must have even length, got length ${hex.length} at offset $start")
                }
                if (hex.isEmpty()) return ByteArray(0)
                val out = ByteArray(hex.length ushr 1)
                var i = 0
                var outIdx = 0
                while (i < hex.length) {
                    val hi = hexDigitValue(hex[i])
                    val lo = hexDigitValue(hex[i + 1])
                    if (hi < 0 || lo < 0) {
                        throw CborException("Invalid hex character in PlutusData JSON 'bytes' at offset $start")
                    }
                    out[outIdx++] = ((hi shl 4) or lo).toByte()
                    i += 2
                }
                return out
            }

            private fun hexDigitValue(ch: Char): kotlin.Int =
                when (ch) {
                    in '0'..'9' -> ch - '0'
                    in 'a'..'f' -> ch - 'a' + 10
                    in 'A'..'F' -> ch - 'A' + 10
                    else -> -1
                }
        }

        private fun plutusFromJsonIterative(
            json: String,
            maxNestingDepth: kotlin.Int,
        ): PlutusData {
            if (maxNestingDepth < 0) {
                throw CborException("maxNestingDepth must be non-negative, got $maxNestingDepth")
            }
            val reader = DetailedJsonReader(json)
            val stack = ArrayDeque<JsonReadFrame>()
            var plutusDepth = 0
            var startingMapEntry = false

            fun pushDepth() {
                plutusDepth++
                if (plutusDepth > maxNestingDepth) {
                    throw CborException("PlutusData JSON nesting depth ($plutusDepth) exceeds maxNestingDepth ($maxNestingDepth)")
                }
            }

            while (true) {
                if (startingMapEntry) {
                    startingMapEntry = false
                    reader.expectChar('{')
                    if (reader.peekChar() == '}') {
                        throw CborException("PlutusData JSON map entry must contain 'k' and 'v' at offset ${reader.pos}")
                    }
                    val entryKey = reader.readString()
                    if (entryKey != "k" && entryKey != "v") {
                        throw CborException("Expected 'k' or 'v' in PlutusData JSON map entry, got '$entryKey' at offset ${reader.pos}")
                    }
                    reader.expectChar(':')
                    stack.addLast(JsonReadFrame.MapEntryFrame(firstWasKey = entryKey == "k"))
                }

                reader.expectChar('{')
                if (reader.peekChar() == '}') {
                    throw CborException("Empty JSON object is not valid PlutusData at offset ${reader.pos}")
                }
                val firstKey = reader.readString()
                reader.expectChar(':')

                var completed: PlutusData =
                    when (firstKey) {
                        "int" -> {
                            val v = reader.readPlutusInt()
                            reader.expectChar('}')
                            v
                        }
                        "bytes" -> {
                            val b = reader.readHexBytes()
                            reader.expectChar('}')
                            Bytes(b)
                        }
                        "list" -> {
                            pushDepth()
                            reader.expectChar('[')
                            if (reader.peekChar() == ']') {
                                reader.nextChar()
                                reader.expectChar('}')
                                plutusDepth--
                                List(emptyList())
                            } else {
                                stack.addLast(JsonReadFrame.ListObjectFrame(ArrayList()))
                                continue
                            }
                        }
                        "map" -> {
                            pushDepth()
                            reader.expectChar('[')
                            if (reader.peekChar() == ']') {
                                reader.nextChar()
                                reader.expectChar('}')
                                plutusDepth--
                                Map(emptyList())
                            } else {
                                stack.addLast(JsonReadFrame.MapObjectFrame(ArrayList()))
                                startingMapEntry = true
                                continue
                            }
                        }
                        "constructor" -> {
                            pushDepth()
                            val alt = reader.readUnsignedLong()
                            reader.expectChar(',')
                            val secondKey = reader.readString()
                            if (secondKey != "fields") {
                                throw CborException("Expected 'fields' key in PlutusData JSON Constr object, got '$secondKey' at offset ${reader.pos}")
                            }
                            reader.expectChar(':')
                            reader.expectChar('[')
                            if (reader.peekChar() == ']') {
                                reader.nextChar()
                                reader.expectChar('}')
                                plutusDepth--
                                Constr.fromULong(alt, emptyList())
                            } else {
                                stack.addLast(
                                    JsonReadFrame.ConstrFieldsFrame(
                                        altBits = alt.toLong(),
                                        needTrailingConstructor = false,
                                        items = ArrayList(),
                                    ),
                                )
                                continue
                            }
                        }
                        "fields" -> {
                            pushDepth()
                            reader.expectChar('[')
                            if (reader.peekChar() == ']') {
                                reader.nextChar()
                                reader.expectChar(',')
                                val secondKey = reader.readString()
                                if (secondKey != "constructor") {
                                    throw CborException("Expected 'constructor' key in PlutusData JSON Constr object, got '$secondKey' at offset ${reader.pos}")
                                }
                                reader.expectChar(':')
                                val alt = reader.readUnsignedLong()
                                reader.expectChar('}')
                                plutusDepth--
                                Constr.fromULong(alt, emptyList())
                            } else {
                                stack.addLast(
                                    JsonReadFrame.ConstrFieldsFrame(
                                        altBits = 0L,
                                        needTrailingConstructor = true,
                                        items = ArrayList(),
                                    ),
                                )
                                continue
                            }
                        }
                        else -> throw CborException("Unknown PlutusData JSON key '$firstKey' at offset ${reader.pos}")
                    }

                while (true) {
                    if (stack.isEmpty()) {
                        reader.ensureEof()
                        return completed
                    }
                    when (val top = stack.last()) {
                        is JsonReadFrame.ListObjectFrame -> {
                            top.items.add(completed)
                            when (val sep = reader.nextChar()) {
                                ',' -> break
                                ']' -> {
                                    reader.expectChar('}')
                                    stack.removeLast()
                                    plutusDepth--
                                    completed = List(top.items)
                                }
                                else -> throw CborException("Expected ',' or ']' in PlutusData JSON list at offset ${reader.pos - 1}, got '$sep'")
                            }
                        }
                        is JsonReadFrame.ConstrFieldsFrame -> {
                            top.items.add(completed)
                            when (val sep = reader.nextChar()) {
                                ',' -> break
                                ']' -> {
                                    val alt =
                                        if (top.needTrailingConstructor) {
                                            reader.expectChar(',')
                                            val secondKey = reader.readString()
                                            if (secondKey != "constructor") {
                                                throw CborException("Expected 'constructor' key in PlutusData JSON Constr object, got '$secondKey' at offset ${reader.pos}")
                                            }
                                            reader.expectChar(':')
                                            reader.readUnsignedLong()
                                        } else {
                                            top.altBits.toULong()
                                        }
                                    reader.expectChar('}')
                                    stack.removeLast()
                                    plutusDepth--
                                    completed = Constr.fromULong(alt, top.items)
                                }
                                else -> throw CborException("Expected ',' or ']' in PlutusData JSON fields at offset ${reader.pos - 1}, got '$sep'")
                            }
                        }
                        is JsonReadFrame.MapEntryFrame -> {
                            if (!top.onSecondField) {
                                if (top.firstWasKey) top.k = completed else top.v = completed
                                reader.expectChar(',')
                                val expectedKey = if (top.firstWasKey) "v" else "k"
                                val actualKey = reader.readString()
                                if (actualKey != expectedKey) {
                                    throw CborException("Expected '$expectedKey' in PlutusData JSON map entry, got '$actualKey' at offset ${reader.pos}")
                                }
                                reader.expectChar(':')
                                top.onSecondField = true
                                break
                            } else {
                                if (top.firstWasKey) top.v = completed else top.k = completed
                                reader.expectChar('}')
                                stack.removeLast()
                                val mapFrame = stack.last() as JsonReadFrame.MapObjectFrame
                                mapFrame.entries.add(top.k!! to top.v!!)
                                when (val sep = reader.nextChar()) {
                                    ',' -> {
                                        startingMapEntry = true
                                        break
                                    }
                                    ']' -> {
                                        reader.expectChar('}')
                                        stack.removeLast()
                                        plutusDepth--
                                        completed = Map(mapFrame.entries)
                                    }
                                    else -> throw CborException("Expected ',' or ']' in PlutusData JSON map at offset ${reader.pos - 1}, got '$sep'")
                                }
                            }
                        }
                        is JsonReadFrame.MapObjectFrame ->
                            throw CborException("Internal parser state error: bare MapObjectFrame on top of JSON stack")
                    }
                }
            }
        }

        private fun requireArray(
            item: CborDataItem,
            context: String,
        ): CborArray {
            val array =
                item as? CborArray
                    ?: throw CborException("$context requires a CBOR array, got ${item.majorType}")
            array.getOrNull(0L)
            return array
        }

        private fun validateBoundedBytes(
            byteString: CborByteString,
            context: String,
        ) {
            if (!byteString.chunked) {
                val len = byteString.byteLength
                if (len > MAX_CHUNK_BYTES) {
                    throw CborException("$context definite length $len exceeds Plutus $MAX_CHUNK_BYTES-byte limit")
                }
            } else {
                val chunks = byteString.chunkItems()
                for ((index, chunk) in chunks.withIndex()) {
                    val len = chunk.byteLength
                    if (len > MAX_CHUNK_BYTES) {
                        throw CborException("$context chunk[$index] length $len exceeds Plutus $MAX_CHUNK_BYTES-byte limit")
                    }
                }
            }
        }

        private fun decodePlutusBignum(
            tagNum: ULong,
            mag: ByteArray,
        ): Int {
            var firstNonZero = 0
            while (firstNonZero < mag.size && mag[firstNonZero] == 0.toByte()) {
                firstNonZero++
            }
            val minLen = mag.size - firstNonZero
            if (minLen <= 8) {
                var uBits = 0L
                for (i in firstNonZero until mag.size) {
                    uBits = (uBits shl 8) or (mag[i].toLong() and 0xffL)
                }
                return Int.fromUnsignedBits(
                    if (tagNum == 3uL) Int.KIND_NEGATIVE else Int.KIND_UNSIGNED,
                    uBits,
                )
            }
            val unsigned = BigInteger(1, mag)
            return Int(if (tagNum == 3uL) unsigned.not() else unsigned)
        }

        private fun comparePlutusInts(
            a: Int,
            b: Int,
        ): kotlin.Int =
            when (a.rawKind) {
                Int.KIND_UNSIGNED ->
                    when (b.rawKind) {
                        Int.KIND_UNSIGNED -> java.lang.Long.compareUnsigned(a.rawUnsignedBits, b.rawUnsignedBits)
                        Int.KIND_NEGATIVE -> 1
                        else -> if (b.value.signum() > 0) -1 else 1
                    }
                Int.KIND_NEGATIVE ->
                    when (b.rawKind) {
                        Int.KIND_UNSIGNED -> -1
                        Int.KIND_NEGATIVE -> java.lang.Long.compareUnsigned(b.rawUnsignedBits, a.rawUnsignedBits)
                        else -> if (b.value.signum() > 0) -1 else 1
                    }
                else ->
                    when (b.rawKind) {
                        Int.KIND_BIGNUM -> a.value.compareTo(b.value)
                        else -> if (a.value.signum() > 0) 1 else -1
                    }
            }

        private fun extractBytes(byteString: CborByteString): ByteArray = byteString.toByteArray()

        private fun unsignedMagnitudeBytes(nonNegative: BigInteger): ByteArray {
            if (nonNegative.signum() == 0) return ByteArray(0)
            val raw = nonNegative.toByteArray()
            return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        }
    }
}

internal object CardanoParserPool {
    private const val MAX_POOLED_PARSERS: Int = 8
    private val EMPTY_BYTES = ByteArray(0)

    private class ThreadSlots {
        val slots = arrayOfNulls<CborParser>(MAX_POOLED_PARSERS)
        var count: Int = 0
    }

    private val threadPool = ThreadLocal.withInitial { ThreadSlots() }

    @JvmSynthetic
    internal fun acquire(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        config: CborDecoderConfig,
    ): CborParser {
        val pool = threadPool.get()
        return if (pool.count > 0) {
            val idx = --pool.count
            val parser = pool.slots[idx]!!
            pool.slots[idx] = null
            parser.reset(bytes, offset, length, config)
            parser
        } else {
            CborParser.fromBytes(bytes, offset, length, config)
        }
    }

    @JvmSynthetic
    internal fun acquire(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
    ): CborParser {
        buffer.validateCursorBounds()
        val pool = threadPool.get()
        return if (pool.count > 0) {
            val idx = --pool.count
            val parser = pool.slots[idx]!!
            pool.slots[idx] = null
            parser.reset(buffer, config)
            parser
        } else {
            CborParser.fromBuffer(buffer, config)
        }
    }

    @JvmSynthetic
    internal fun acquireSlice(
        buffer: LongByteBuffer,
        offset: Long,
        length: Long,
        config: CborDecoderConfig,
    ): CborParser {
        buffer.validateCursorBounds()
        val savedPos = buffer.position()
        val savedLimit = buffer.limit()
        val cap = buffer.capacity()
        if (offset < 0L || length < 0L || offset > cap - length) {
            throw CborException("Buffer slice (offset=$offset, length=$length) out of bounds for capacity $cap")
        }
        try {
            buffer.limit(cap)
            buffer.position(offset)
            buffer.limit(offset + length)
            return acquire(buffer, config)
        } finally {
            buffer.limit(cap)
            buffer.position(savedPos)
            buffer.limit(savedLimit)
        }
    }

    @JvmSynthetic
    internal fun release(parser: CborParser) {
        parser.reset(EMPTY_BYTES, 0, 0, parser.config)
        val pool = threadPool.get()
        if (pool.count < MAX_POOLED_PARSERS) {
            pool.slots[pool.count++] = parser
        }
    }

    @JvmSynthetic
    internal inline fun <T> withBorrowedParser(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        config: CborDecoderConfig,
        block: (CborParser) -> T,
    ): T {
        val parser = acquire(bytes, offset, length, config)
        try {
            return block(parser)
        } finally {
            release(parser)
        }
    }

    @JvmSynthetic
    internal inline fun <T> withBorrowedParser(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
        block: (CborParser) -> T,
    ): T {
        val parser = acquire(buffer, config)
        try {
            return block(parser)
        } finally {
            release(parser)
        }
    }

    @JvmSynthetic
    internal inline fun <T> withBorrowedParser(
        buffer: LongByteBuffer,
        offset: Long,
        length: Long,
        config: CborDecoderConfig,
        block: (CborParser) -> T,
    ): T {
        val parser = acquireSlice(buffer, offset, length, config)
        try {
            return block(parser)
        } finally {
            release(parser)
        }
    }
}
