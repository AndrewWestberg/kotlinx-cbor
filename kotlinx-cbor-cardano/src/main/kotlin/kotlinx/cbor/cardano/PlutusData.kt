package kotlinx.cbor.cardano

import kotlinx.cbor.CanonicalMode
import kotlinx.cbor.CborDecoderConfig
import kotlinx.cbor.CborEncoderConfig
import kotlinx.cbor.CborException
import kotlinx.cbor.CborGenerator
import kotlinx.cbor.CborParser
import kotlinx.cbor.CborTokenType
import kotlinx.cbor.DuplicateMapKeyPolicy
import kotlinx.cbor.MapKeyTracking
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborBignum
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborMajorType
import kotlinx.cbor.model.CborMap
import kotlinx.cbor.model.CborTag
import java.math.BigInteger
import java.util.Arrays

/**
 * Strongly typed Cardano Plutus Core `Data` AST (`PlutusCore.Data` / `plutus_data` CDDL) supporting:
 * - [Constr]: Compact constructor tags `121..127` (`0..6`), extended tags `1280..1400` (`7..127`),
 *   and general constructor tag `102` (`[discriminator, fields]`).
 * - [Map]: Ordered `(PlutusData, PlutusData)` association entries (preserving duplicate keys and wire order).
 * - [List]: Ordered `PlutusData` elements.
 * - [Int]: Arbitrary-precision integers using 64-bit CBOR integers for `-2^64..2^64-1` and `Tag 2`/`Tag 3`
 *   bignums with 64-byte chunking (`bounded_bytes`) for larger magnitudes.
 * - [Bytes]: Bounded byte strings enforcing <= 64-byte chunking (`bounded_bytes`) for payloads > 64 bytes.
 *
 * Freshly constructed instances default to canonical Plutus Core CBOR container rules (`0x80` for empty
 * lists/fields and `0x9f..0xff` for non-empty lists/fields), while instances decoded from CBOR retain their
 * exact container wire forms (array chunking, map indefiniteness, and Tag `102` wrapper/outer-pair forms)
 * unless re-encoded with explicit `indefiniteNonEmptyLists` or [toCanonical] / [encodeCanonicalToByteArray].
 */
public sealed class PlutusData : Comparable<PlutusData> {
    /**
     * Converts this [PlutusData] value into a [CborDataItem] iteratively, preserving decoded container
     * wire forms (and using canonical Plutus Core `0x80` / `0x9f..0xff` array rules on newly built nodes).
     */
    @Throws(CborException::class)
    public fun toDataItem(): CborDataItem = toDataItemIterative(this, WireMode.PRESERVE_WIRE)

    /**
     * Converts this [PlutusData] value into a [CborDataItem] iteratively, explicitly forcing canonical
     * Plutus Core container rules when [indefiniteNonEmptyLists] is `true` or definite-length containers
     * when [indefiniteNonEmptyLists] is `false`.
     */
    @Throws(CborException::class)
    public fun toDataItem(indefiniteNonEmptyLists: Boolean): CborDataItem =
        toDataItemIterative(this, if (indefiniteNonEmptyLists) WireMode.CANONICAL else WireMode.DEFINITE)

    /**
     * Returns an equivalent [PlutusData] tree normalized to canonical Plutus Core wire container flags
     * (`0x80` empty lists/fields, `0x9f..0xff` non-empty lists/fields, definite maps, and canonical Constr tags).
     */
    public fun toCanonical(): PlutusData = plutusToCanonicalIterative(this)

    /**
     * Streams this [PlutusData] value directly as CBOR tokens into [generator], preserving decoded container
     * wire forms (and emitting canonical Plutus Core `0x80` / `0x9f..0xff` lists on newly built nodes).
     */
    @Throws(CborException::class)
    public suspend fun writeTo(generator: CborGenerator) {
        writeToSuspendIterative(this, generator, WireMode.PRESERVE_WIRE)
    }

    /**
     * Streams this [PlutusData] value directly as CBOR tokens into [generator], explicitly forcing canonical
     * Plutus Core container rules (`indefiniteNonEmptyLists = true`) or definite containers (`false`).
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
     * decoded container wire forms (and emitting canonical `0x80` / `0x9f..0xff` lists on newly built nodes).
     */
    @Throws(CborException::class)
    public fun writeToBlocking(generator: CborGenerator) {
        writeToBlockingIterative(this, generator, WireMode.PRESERVE_WIRE)
    }

    /**
     * Synchronously streams this [PlutusData] value directly as CBOR tokens into [generator], explicitly
     * forcing canonical Plutus Core container rules (`indefiniteNonEmptyLists = true`) or definite containers (`false`).
     */
    @Throws(CborException::class)
    public fun writeToBlocking(
        generator: CborGenerator,
        indefiniteNonEmptyLists: Boolean,
    ) {
        writeToBlockingIterative(this, generator, if (indefiniteNonEmptyLists) WireMode.CANONICAL else WireMode.DEFINITE)
    }

    /**
     * Encodes this [PlutusData] directly to CBOR bytes via [CborGenerator], preserving decoded container wire
     * forms (and emitting canonical Plutus Core `0x80` / `0x9f..0xff` lists on newly built nodes) as well as
     * duplicate [Map] keys.
     */
    @Throws(CborException::class)
    public fun encodeToByteArray(): ByteArray =
        CborGenerator.toByteArray(config = PLUTUS_ENCODER_CONFIG) {
            writeToBlockingIterative(this@PlutusData, this, WireMode.PRESERVE_WIRE)
        }

    /**
     * Encodes this [PlutusData] directly to CBOR bytes via [CborGenerator], explicitly forcing canonical
     * Plutus Core container rules (`indefiniteNonEmptyLists = true`) or definite containers (`false`).
     */
    @Throws(CborException::class)
    public fun encodeToByteArray(indefiniteNonEmptyLists: Boolean): ByteArray =
        CborGenerator.toByteArray(config = PLUTUS_ENCODER_CONFIG) {
            writeToBlocking(this, indefiniteNonEmptyLists)
        }

    /**
     * Encodes this [PlutusData] using canonical Plutus Core CBOR rules (`0x80` empty lists/fields,
     * `0x9f..0xff` non-empty lists/fields, definite maps, and canonical constructor tags), ignoring
     * any non-canonical container flags retained from decoding.
     */
    @Throws(CborException::class)
    public fun encodeCanonicalToByteArray(): ByteArray = encodeToByteArray(indefiniteNonEmptyLists = true)

    /**
     * Encodes this [PlutusData] into [buffer] (or allocates a new readable [LongByteBuffer] when `null`),
     * preserving decoded container wire forms and emitting canonical `0x80` / `0x9f..0xff` lists on newly built nodes.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(buffer: LongByteBuffer? = null): LongByteBuffer = encodeWithMode(buffer, WireMode.PRESERVE_WIRE)

    /**
     * Encodes this [PlutusData] into [buffer] (or allocates a new readable [LongByteBuffer] when `null`),
     * explicitly forcing canonical Plutus Core container rules (`indefiniteNonEmptyLists = true`) or
     * definite containers (`false`).
     */
    @Throws(CborException::class)
    public fun encode(
        buffer: LongByteBuffer? = null,
        indefiniteNonEmptyLists: Boolean,
    ): LongByteBuffer = encodeWithMode(buffer, if (indefiniteNonEmptyLists) WireMode.CANONICAL else WireMode.DEFINITE)

    private fun encodeWithMode(
        buffer: LongByteBuffer?,
        mode: WireMode,
    ): LongByteBuffer {
        if (buffer == null) {
            val bytes =
                CborGenerator.toByteArray(config = PLUTUS_ENCODER_CONFIG) {
                    writeToBlockingIterative(this@PlutusData, this, mode)
                }
            return LongByteBuffer.wrap(bytes)
        }
        CborGenerator.toBuffer(buffer, config = PLUTUS_ENCODER_CONFIG).use { gen ->
            writeToBlockingIterative(this, gen, mode)
        }
        return buffer
    }

    /**
     * Formats this [PlutusData] iteratively in Cardano detailed-schema JSON (`{"constructor":...,"fields":[...]}`,
     * `{"map":[{"k":...,"v":...}]}`, `{"list":[...]}`, `{"int":...}`, `{"bytes":"..."}`).
     */
    @JvmOverloads
    public fun toJson(pretty: Boolean = false): String = plutusToJsonIterative(this, pretty)

    /**
     * Canonical Plutus Core `Ord` ordering: `Constr < Map < List < Int < Bytes`, comparing constructor
     * alternatives as unsigned 64-bit integers, sequences and maps lexicographically, integers numerically,
     * and byte strings unsigned lexicographically while ignoring wire-encoding container flags.
     */
    override fun compareTo(other: PlutusData): kotlin.Int = plutusCompareIterative(this, other)

    /**
     * Plutus sum-type constructor (`Constr alternative [fields]`).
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
    ) : PlutusData() {
        public val fields: kotlin.collections.List<PlutusData> = fields.toList()

        /** Signed view of the unsigned 64-bit constructor alternative (`0..Long.MAX_VALUE` for standard indices). */
        public val alternative: Long
            get() = rawAlternativeBits

        @get:JvmSynthetic
        public val ulongAlternative: ULong
            get() = rawAlternativeBits.toULong()

        /** Unsigned decimal representation of the 64-bit constructor alternative. */
        public fun alternativeDecimal(): String = rawAlternativeBits.toULong().toString()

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

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Constr) return false
            return plutusEqualsIterative(this, other)
        }

        override fun hashCode(): kotlin.Int = plutusHashCodeIterative(this)

        override fun toString(): String = plutusToStringIterative(this)

        internal companion object {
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
            ): Constr =
                Constr(
                    rawAlternativeBits = alternative.toLong(),
                    fields = fields,
                    useGeneralTag102 = useGeneralTag102 || alternative > 127uL,
                    generalOuterChunked = generalOuterChunked && (useGeneralTag102 || alternative > 127uL),
                    fieldsChunked = fieldsChunked,
                    unsignedMarker = true,
                )
        }
    }

    /**
     * Plutus association map (`Map [(PlutusData, PlutusData)]`).
     */
    public class Map private constructor(
        entries: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
        @get:JvmSynthetic
        internal val chunked: Boolean,
        @Suppress("UNUSED_PARAMETER")
        wireMarker: Boolean,
    ) : PlutusData() {
        public val entries: kotlin.collections.List<Pair<PlutusData, PlutusData>> = entries.toList()

        public constructor(entries: kotlin.collections.List<Pair<PlutusData, PlutusData>>) : this(
            entries = entries,
            chunked = false,
            wireMarker = true,
        )

        public constructor(map: kotlin.collections.Map<PlutusData, PlutusData>) : this(map.entries.map { it.key to it.value })

        public fun toMap(): kotlin.collections.Map<PlutusData, PlutusData> {
            val map = LinkedHashMap<PlutusData, PlutusData>(entries.size)
            for ((k, v) in entries) map[k] = v
            return map
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Map) return false
            return plutusEqualsIterative(this, other)
        }

        override fun hashCode(): kotlin.Int = plutusHashCodeIterative(this)

        override fun toString(): String = plutusToStringIterative(this)

        internal companion object {
            @JvmSynthetic
            internal fun fromDecoded(
                entries: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
                chunked: Boolean,
            ): Map = Map(entries = entries, chunked = chunked, wireMarker = true)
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
    ) : PlutusData() {
        public val items: kotlin.collections.List<PlutusData> = items.toList()

        public constructor(items: kotlin.collections.List<PlutusData>) : this(
            items = items,
            chunked = items.isNotEmpty(),
            wireMarker = true,
        )

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is List) return false
            return plutusEqualsIterative(this, other)
        }

        override fun hashCode(): kotlin.Int = plutusHashCodeIterative(this)

        override fun toString(): String = plutusToStringIterative(this)

        internal companion object {
            @JvmSynthetic
            internal fun fromDecoded(
                items: kotlin.collections.List<PlutusData>,
                chunked: Boolean,
            ): List = List(items = items, chunked = chunked, wireMarker = true)
        }
    }

    /**
     * Plutus arbitrary-precision integer (`I Integer`) with 64-byte bignum chunking.
     */
    public class Int(
        public val value: BigInteger,
    ) : PlutusData() {
        public constructor(value: Long) : this(BigInteger.valueOf(value))

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Int) return false
            return value == other.value
        }

        override fun hashCode(): kotlin.Int = value.hashCode()

        override fun toString(): String = "PlutusData.Int(value=$value)"
    }

    /**
     * Plutus byte string (`B ByteString`) with 64-byte chunking (`bounded_bytes`).
     */
    public class Bytes(
        bytes: ByteArray,
    ) : PlutusData() {
        @get:JvmSynthetic
        internal val rawBytes: ByteArray = bytes.copyOf()

        public val size: kotlin.Int
            get() = rawBytes.size

        public fun toByteArray(): ByteArray = rawBytes.copyOf()

        public fun toHex(): String = rawBytes.toHexString()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Bytes) return false
            return rawBytes.contentEquals(other.rawBytes)
        }

        override fun hashCode(): kotlin.Int = rawBytes.contentHashCode()

        override fun toString(): String = "PlutusData.Bytes(hex=${rawBytes.toHexString()})"
    }

    private enum class WireMode {
        PRESERVE_WIRE,
        CANONICAL,
        DEFINITE,
    }

    public companion object {
        public const val MAX_CHUNK_BYTES: kotlin.Int = 64
        public const val GENERAL_CONSTR_TAG: Long = 102L

        private val COMPACT_CONSTR_FIRST: ULong = 121uL
        private val COMPACT_CONSTR_LAST: ULong = 127uL
        private val EXTENDED_CONSTR_FIRST: ULong = 1280uL
        private val EXTENDED_CONSTR_LAST: ULong = 1400uL
        private val GENERAL_CONSTR_TAG_ULONG: ULong = 102uL
        private val MAX_UINT64_BIGINT: BigInteger = CborInteger.MAX_VALUE

        private val PLUTUS_ENCODER_CONFIG: CborEncoderConfig =
            CborEncoderConfig(
                canonicalMode = CanonicalMode.NONE,
                narrowFloats = false,
                definiteLengthsOnly = false,
                normalizeBignums = false,
                allowDuplicateMapKeys = true,
            )

        @JvmStatic
        @JvmOverloads
        public fun constr(
            alternative: Long,
            fields: kotlin.collections.List<PlutusData> = emptyList(),
        ): Constr = Constr(alternative, fields)

        @JvmStatic
        public fun constrUnsigned(
            alternativeDecimal: String,
            fields: kotlin.collections.List<PlutusData>,
        ): Constr = Constr.fromULong(alternativeDecimal.toULong(), fields)

        @JvmStatic
        public fun constrOf(
            alternative: Long,
            vararg fields: PlutusData,
        ): Constr = Constr(alternative, fields.toList())

        @JvmStatic
        public fun map(entries: kotlin.collections.Map<PlutusData, PlutusData>): Map = Map(entries)

        @JvmStatic
        @SafeVarargs
        public fun mapOf(vararg entries: Pair<PlutusData, PlutusData>): Map = Map(entries.toList())

        @JvmStatic
        public fun list(items: kotlin.collections.List<PlutusData>): List = List(items)

        @JvmStatic
        public fun listOf(vararg items: PlutusData): List = List(items.toList())

        @JvmStatic
        public fun intOf(value: Long): Int = Int(value)

        @JvmStatic
        public fun intOf(value: BigInteger): Int = Int(value)

        @JvmStatic
        @Suppress("FunctionName", "ktlint:standard:function-naming")
        public fun I(value: Long): Int = Int(value)

        @JvmStatic
        @Suppress("FunctionName", "ktlint:standard:function-naming")
        public fun I(value: BigInteger): Int = Int(value)

        @JvmStatic
        public fun bytesOf(bytes: ByteArray): Bytes = Bytes(bytes)

        @JvmStatic
        public fun bytesFromHex(hex: String): Bytes = Bytes(if (hex.isEmpty()) ByteArray(0) else hex.hexToByteArray())

        @JvmStatic
        @Suppress("FunctionName", "ktlint:standard:function-naming")
        public fun B(bytes: ByteArray): Bytes = Bytes(bytes)

        /**
         * Parses Cardano detailed-schema JSON (`{"constructor":<u64>,"fields":[...]}`,
         * `{"map":[{"k":...,"v":...}]}`, `{"list":[...]}`, `{"int":<integer>}`, `{"bytes":"<even-hex>"}`)
         * iteratively without recursion or external JSON dependencies.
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
         * allocating intermediate [CborMap] trees, preserving duplicate [Map] keys, wire order, and
         * container wire forms.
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
            val effectiveConfig = plutusDecoderConfig(config, maxMessageBytes)
            if (bytes.size.toLong() > maxMessageBytes) {
                throw CborException("PlutusData CBOR payload length (${bytes.size} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            val parser = CborParser.fromBytes(bytes, config = effectiveConfig)
            val result = readFromBlocking(parser, era)
            if (parser.nextTokenBlocking() != null) {
                throw CborException(
                    "Trailing bytes after PlutusData item at offset ${parser.currentOffset}",
                    offset = parser.currentOffset,
                    containerPath = "$",
                )
            }
            return result
        }

        /**
         * Decodes a complete [PlutusData] payload from [buffer] under [era] rules, advancing `buffer.position` to `buffer.limit`.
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
         * advancing `buffer.position` to `buffer.limit`.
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
            val effectiveConfig = plutusDecoderConfig(config, maxMessageBytes)
            val remaining = buffer.remaining()
            if (remaining > maxMessageBytes) {
                throw CborException("PlutusData CBOR payload length ($remaining bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            val parser = CborParser.fromBuffer(buffer, config = effectiveConfig)
            val result = readFromBlocking(parser, era)
            if (parser.nextTokenBlocking() != null) {
                throw CborException(
                    "Trailing bytes after PlutusData item at offset ${parser.currentOffset}",
                    offset = parser.currentOffset,
                    containerPath = "$",
                )
            }
            buffer.position(buffer.limit())
            return result
        }

        /**
         * Decodes the first [PlutusData] item from [bytes] under [era] rules, ignoring trailing bytes.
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
            val effectiveConfig = plutusDecoderConfig(config, maxMessageBytes)
            val parser = CborParser.fromBytes(bytes, config = effectiveConfig)
            val result = readFromBlocking(parser, era)
            val consumed = parser.streamOffset
            if (consumed > maxMessageBytes) {
                throw CborException("PlutusData CBOR item length ($consumed bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            return result
        }

        /**
         * Decodes the first [PlutusData] item from [buffer] under [era] rules, advancing `buffer.position`
         * past the consumed item.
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
         * advancing `buffer.position` past the consumed item.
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
            val effectiveConfig = plutusDecoderConfig(config, maxMessageBytes)
            val startPos = buffer.position()
            try {
                val parser = CborParser.fromBuffer(buffer, config = effectiveConfig)
                val result = readFromBlocking(parser, era)
                val consumed = parser.streamOffset
                if (consumed > maxMessageBytes) {
                    throw CborException("PlutusData CBOR item length ($consumed bytes) exceeds maxMessageBytes ($maxMessageBytes)")
                }
                buffer.position(startPos + consumed)
                return result
            } catch (t: Throwable) {
                buffer.position(startPos)
                throw t
            }
        }

        /**
         * Reads the next [PlutusData] item from [parser] as a streaming token sequence without building
         * intermediate [CborDataItem] or [CborMap] trees.
         */
        @Throws(CborException::class)
        public suspend fun readFrom(
            parser: CborParser,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData = readFromSuspendIterative(parser, era)

        /**
         * Synchronously reads the next [PlutusData] item from [parser] as a streaming token sequence without
         * building intermediate [CborDataItem] or [CborMap] trees.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun readFromBlocking(
            parser: CborParser,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData = readFromBlockingIterative(parser, era)

        /**
         * Converts a [CborDataItem] into a [PlutusData] AST iteratively, reading [CborMap.entryPairs] so
         * maps decoded with [DuplicateMapKeyPolicy.KEEP_ALL] or constructed via [CborMap.fromEntries]
         * retain duplicate keys, exact entry order, and container wire forms.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            @Suppress("UNUSED_PARAMETER")
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData = fromDataItemIterative(item)

        private fun plutusDecoderConfig(
            base: CborDecoderConfig,
            maxMessageBytes: Long,
        ): CborDecoderConfig {
            val constrained = KeepRaw.constrainMaxMessageBytes(base, maxMessageBytes)
            return constrained.copy(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
                mapKeyTracking = MapKeyTracking.NONE,
                validateBignumTags = false,
            )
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
            @Suppress("UNUSED_PARAMETER")
            era: CardanoEra,
        ): PlutusData {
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
                        CborTokenType.UNSIGNED_INTEGER,
                        CborTokenType.NEGATIVE_INTEGER,
                        -> Int(parser.bigIntegerValue)
                        CborTokenType.BYTE_STRING,
                        CborTokenType.START_INDEFINITE_BYTE_STRING,
                        -> Bytes(readBoundedPlutusBytesSuspend(parser, tok, "PlutusData byte string"))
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
                                    val unsigned = if (mag.isEmpty()) BigInteger.ZERO else BigInteger(1, mag)
                                    Int(if (tagNum == 3uL) unsigned.not() else unsigned)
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
        }

        private fun readFromBlockingIterative(
            parser: CborParser,
            @Suppress("UNUSED_PARAMETER")
            era: CardanoEra,
        ): PlutusData {
            val stack = ArrayDeque<StreamDecodeFrame>()
            while (true) {
                val tok =
                    parser.nextTokenBlocking()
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
                                        val outerEnd = parser.nextTokenBlocking()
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
                        CborTokenType.UNSIGNED_INTEGER,
                        CborTokenType.NEGATIVE_INTEGER,
                        -> Int(parser.bigIntegerValue)
                        CborTokenType.BYTE_STRING,
                        CborTokenType.START_INDEFINITE_BYTE_STRING,
                        -> Bytes(readBoundedPlutusBytesBlocking(parser, tok, "PlutusData byte string"))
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
                                    val mag = readBoundedPlutusBytesBlocking(parser, innerTok, "PlutusData bignum (tag $tagNum)")
                                    val unsigned = if (mag.isEmpty()) BigInteger.ZERO else BigInteger(1, mag)
                                    Int(if (tagNum == 3uL) unsigned.not() else unsigned)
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

        private sealed class StreamWriteTask {
            class Node(
                val data: PlutusData,
            ) : StreamWriteTask()

            class EndArray(
                val count: kotlin.Int = 1,
            ) : StreamWriteTask()

            object EndMap : StreamWriteTask()

            class ListRemaining(
                val items: kotlin.collections.List<PlutusData>,
                var nextIndex: kotlin.Int,
            ) : StreamWriteTask()

            class MapRemaining(
                val entries: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
                var nextIndex: kotlin.Int,
            ) : StreamWriteTask()
        }

        private suspend fun writeToSuspendIterative(
            root: PlutusData,
            generator: CborGenerator,
            mode: WireMode,
        ) {
            val stack = ArrayDeque<StreamWriteTask>()
            stack.addLast(StreamWriteTask.Node(root))
            while (stack.isNotEmpty()) {
                when (val task = stack.removeLast()) {
                    is StreamWriteTask.EndArray -> {
                        repeat(task.count) { generator.writeEndArray() }
                    }
                    StreamWriteTask.EndMap -> generator.writeEndMap()
                    is StreamWriteTask.ListRemaining -> {
                        val idx = task.nextIndex++
                        if (task.nextIndex < task.items.size) {
                            stack.addLast(task)
                        }
                        stack.addLast(StreamWriteTask.Node(task.items[idx]))
                    }
                    is StreamWriteTask.MapRemaining -> {
                        val idx = task.nextIndex++
                        if (task.nextIndex < task.entries.size) {
                            stack.addLast(task)
                        }
                        val (k, v) = task.entries[idx]
                        stack.addLast(StreamWriteTask.Node(v))
                        stack.addLast(StreamWriteTask.Node(k))
                    }
                    is StreamWriteTask.Node -> {
                        when (val d = task.data) {
                            is Int -> emitPlutusIntSuspend(d.value, generator)
                            is Bytes -> emitBoundedBytesSuspend(d.rawBytes, generator)
                            is List -> emitPlutusListStartSuspend(d.items, d.effectiveChunked(mode), endArraysToClose = 1, generator, stack)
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
                                        emitPlutusListStartSuspend(d.fields, fieldsIndef, endArraysToClose = 2, generator, stack)
                                    }
                                    alt <= 6uL -> {
                                        generator.writeTag(COMPACT_CONSTR_FIRST + alt)
                                        emitPlutusListStartSuspend(d.fields, fieldsIndef, endArraysToClose = 1, generator, stack)
                                    }
                                    else -> {
                                        generator.writeTag(EXTENDED_CONSTR_FIRST + (alt - 7uL))
                                        emitPlutusListStartSuspend(d.fields, fieldsIndef, endArraysToClose = 1, generator, stack)
                                    }
                                }
                            }
                            is Map -> {
                                if (d.effectiveChunked(mode)) {
                                    generator.writeStartIndefiniteMap()
                                } else {
                                    generator.writeStartMap(d.entries.size.toLong())
                                }
                                stack.addLast(StreamWriteTask.EndMap)
                                if (d.entries.isNotEmpty()) {
                                    stack.addLast(StreamWriteTask.MapRemaining(d.entries, 0))
                                }
                            }
                        }
                    }
                }
            }
        }

        private suspend fun emitPlutusListStartSuspend(
            items: kotlin.collections.List<PlutusData>,
            chunked: Boolean,
            endArraysToClose: kotlin.Int,
            generator: CborGenerator,
            stack: ArrayDeque<StreamWriteTask>,
        ) {
            if (chunked) {
                generator.writeStartIndefiniteArray()
            } else {
                generator.writeStartArray(items.size.toLong())
            }
            stack.addLast(StreamWriteTask.EndArray(endArraysToClose))
            if (items.isNotEmpty()) {
                stack.addLast(StreamWriteTask.ListRemaining(items, 0))
            }
        }

        private suspend fun emitPlutusIntSuspend(
            value: BigInteger,
            generator: CborGenerator,
        ) {
            if (value >= CborInteger.MIN_VALUE && value <= CborInteger.MAX_VALUE) {
                generator.writeBigInteger(value)
                return
            }
            val negative = value.signum() < 0
            val magnitude = unsignedMagnitudeBytes(if (negative) value.not() else value)
            generator.writeTag((if (negative) CborBignum.NEGATIVE_TAG else CborBignum.UNSIGNED_TAG).toULong())
            emitBoundedBytesSuspend(magnitude, generator)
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
            val stack = ArrayDeque<StreamWriteTask>()
            stack.addLast(StreamWriteTask.Node(root))
            while (stack.isNotEmpty()) {
                when (val task = stack.removeLast()) {
                    is StreamWriteTask.EndArray -> {
                        repeat(task.count) { generator.writeEndArrayBlocking() }
                    }
                    StreamWriteTask.EndMap -> generator.writeEndMapBlocking()
                    is StreamWriteTask.ListRemaining -> {
                        val idx = task.nextIndex++
                        if (task.nextIndex < task.items.size) {
                            stack.addLast(task)
                        }
                        stack.addLast(StreamWriteTask.Node(task.items[idx]))
                    }
                    is StreamWriteTask.MapRemaining -> {
                        val idx = task.nextIndex++
                        if (task.nextIndex < task.entries.size) {
                            stack.addLast(task)
                        }
                        val (k, v) = task.entries[idx]
                        stack.addLast(StreamWriteTask.Node(v))
                        stack.addLast(StreamWriteTask.Node(k))
                    }
                    is StreamWriteTask.Node -> {
                        when (val d = task.data) {
                            is Int -> emitPlutusIntBlocking(d.value, generator)
                            is Bytes -> emitBoundedBytesBlocking(d.rawBytes, generator)
                            is List -> emitPlutusListStartBlocking(d.items, d.effectiveChunked(mode), endArraysToClose = 1, generator, stack)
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
                                        emitPlutusListStartBlocking(d.fields, fieldsIndef, endArraysToClose = 2, generator, stack)
                                    }
                                    alt <= 6uL -> {
                                        generator.writeTagBlocking((COMPACT_CONSTR_FIRST + alt).toLong())
                                        emitPlutusListStartBlocking(d.fields, fieldsIndef, endArraysToClose = 1, generator, stack)
                                    }
                                    else -> {
                                        generator.writeTagBlocking((EXTENDED_CONSTR_FIRST + (alt - 7uL)).toLong())
                                        emitPlutusListStartBlocking(d.fields, fieldsIndef, endArraysToClose = 1, generator, stack)
                                    }
                                }
                            }
                            is Map -> {
                                if (d.effectiveChunked(mode)) {
                                    generator.writeStartIndefiniteMapBlocking()
                                } else {
                                    generator.writeStartMapBlocking(d.entries.size.toLong())
                                }
                                stack.addLast(StreamWriteTask.EndMap)
                                if (d.entries.isNotEmpty()) {
                                    stack.addLast(StreamWriteTask.MapRemaining(d.entries, 0))
                                }
                            }
                        }
                    }
                }
            }
        }

        private fun emitPlutusListStartBlocking(
            items: kotlin.collections.List<PlutusData>,
            chunked: Boolean,
            endArraysToClose: kotlin.Int,
            generator: CborGenerator,
            stack: ArrayDeque<StreamWriteTask>,
        ) {
            if (chunked) {
                generator.writeStartIndefiniteArrayBlocking()
            } else {
                generator.writeStartArrayBlocking(items.size.toLong())
            }
            stack.addLast(StreamWriteTask.EndArray(endArraysToClose))
            if (items.isNotEmpty()) {
                stack.addLast(StreamWriteTask.ListRemaining(items, 0))
            }
        }

        private fun emitPlutusIntBlocking(
            value: BigInteger,
            generator: CborGenerator,
        ) {
            if (value >= CborInteger.MIN_VALUE && value <= CborInteger.MAX_VALUE) {
                generator.writeBigIntegerBlocking(value)
                return
            }
            val negative = value.signum() < 0
            val magnitude = unsignedMagnitudeBytes(if (negative) value.not() else value)
            generator.writeTagBlocking(if (negative) CborBignum.NEGATIVE_TAG else CborBignum.UNSIGNED_TAG)
            emitBoundedBytesBlocking(magnitude, generator)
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
        // Iterative CborDataItem <-> PlutusData tree conversion (preserving duplicate Map keys & wire forms)
        // =========================================================================================

        private sealed class ToDataItemFrame {
            class ListFrame(
                val source: kotlin.collections.List<PlutusData>,
                val out: ArrayList<CborDataItem>,
                val tag: CborTag?,
                val generalDisc: CborInteger?,
                val generalOuterChunked: Boolean,
                val chunked: Boolean,
                var nextIndex: kotlin.Int,
            ) : ToDataItemFrame()

            class MapFrame(
                val source: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
                val out: ArrayList<Pair<CborDataItem, CborDataItem>>,
                val chunked: Boolean,
                var nextIndex: kotlin.Int,
                var pendingKey: CborDataItem? = null,
            ) : ToDataItemFrame()
        }

        private fun toDataItemIterative(
            root: PlutusData,
            mode: WireMode,
        ): CborDataItem {
            val stack = ArrayDeque<ToDataItemFrame>()
            var current: PlutusData = root
            while (true) {
                var completed: CborDataItem =
                    when (current) {
                        is Int -> CborBignum.encodeChunked(current.value, maxChunkBytes = MAX_CHUNK_BYTES, preferBasicInteger = true)
                        is Bytes -> encodeBoundedBytes(current.rawBytes)
                        is List -> {
                            val listChunked = current.effectiveChunked(mode)
                            if (current.items.isEmpty()) {
                                CborArray(mutableListOf(), chunked = listChunked)
                            } else {
                                stack.addLast(
                                    ToDataItemFrame.ListFrame(
                                        source = current.items,
                                        out = ArrayList(current.items.size),
                                        tag = null,
                                        generalDisc = null,
                                        generalOuterChunked = false,
                                        chunked = listChunked,
                                        nextIndex = 1,
                                    ),
                                )
                                current = current.items[0]
                                continue
                            }
                        }
                        is Constr -> {
                            val alt = current.ulongAlternative
                            val use102 = current.effectiveUseGeneralTag102(mode)
                            val outerChunked = current.effectiveGeneralOuterChunked(mode)
                            val fieldsChunked = current.effectiveFieldsChunked(mode)
                            val (constrTag, generalDisc) =
                                when {
                                    use102 -> CborTag(GENERAL_CONSTR_TAG_ULONG) to CborInteger(BigInteger(alt.toString()))
                                    alt <= 6uL -> CborTag(COMPACT_CONSTR_FIRST + alt) to null
                                    else -> CborTag(EXTENDED_CONSTR_FIRST + (alt - 7uL)) to null
                                }
                            if (current.fields.isEmpty()) {
                                if (generalDisc != null) {
                                    CborArray(
                                        mutableListOf(generalDisc, CborArray(mutableListOf(), chunked = fieldsChunked)),
                                        tag = constrTag,
                                        chunked = outerChunked,
                                    )
                                } else {
                                    CborArray(mutableListOf(), tag = constrTag, chunked = fieldsChunked)
                                }
                            } else {
                                stack.addLast(
                                    ToDataItemFrame.ListFrame(
                                        source = current.fields,
                                        out = ArrayList(current.fields.size),
                                        tag = constrTag,
                                        generalDisc = generalDisc,
                                        generalOuterChunked = outerChunked,
                                        chunked = fieldsChunked,
                                        nextIndex = 1,
                                    ),
                                )
                                current = current.fields[0]
                                continue
                            }
                        }
                        is Map -> {
                            val mapChunked = current.effectiveChunked(mode)
                            if (current.entries.isEmpty()) {
                                CborMap.fromEntries(emptyList(), chunked = mapChunked)
                            } else {
                                stack.addLast(
                                    ToDataItemFrame.MapFrame(
                                        source = current.entries,
                                        out = ArrayList(current.entries.size),
                                        chunked = mapChunked,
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
                        is ToDataItemFrame.ListFrame -> {
                            parent.out.add(completed)
                            if (parent.nextIndex < parent.source.size) {
                                current = parent.source[parent.nextIndex++]
                                break
                            }
                            stack.removeLast()
                            completed =
                                if (parent.generalDisc != null) {
                                    val fieldsArr = CborArray(parent.out, chunked = parent.chunked)
                                    CborArray(
                                        mutableListOf(parent.generalDisc, fieldsArr),
                                        tag = parent.tag,
                                        chunked = parent.generalOuterChunked,
                                    )
                                } else {
                                    CborArray(parent.out, tag = parent.tag, chunked = parent.chunked)
                                }
                        }
                        is ToDataItemFrame.MapFrame -> {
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
                                completed = CborMap.fromEntries(parent.out, chunked = parent.chunked)
                            }
                        }
                    }
                }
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

        private fun fromDataItemIterative(root: CborDataItem): PlutusData {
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
                            completed = Int(CborBignum.decode(current))
                        }
                        else -> throw CborException("Unsupported CBOR tag $tagNum in PlutusData")
                    }
                } else {
                    when (current) {
                        is CborInteger -> completed = Int(current.value)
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
                    a is Int && b is Int -> if (a.value != b.value) return false
                    a is Bytes && b is Bytes -> if (!a.rawBytes.contentEquals(b.rawBytes)) return false
                    else -> return false
                }
            }
            return true
        }

        private sealed class HashFrame {
            class ListHashFrame(
                val items: kotlin.collections.List<PlutusData>,
                val constrAltHash: kotlin.Int?,
                var nextIndex: kotlin.Int,
                var acc: kotlin.Int = 1,
            ) : HashFrame()

            class MapHashFrame(
                val entries: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
                var nextIndex: kotlin.Int,
                var keyHash: kotlin.Int = 0,
                var awaitingValue: Boolean = false,
                var acc: kotlin.Int = 1,
            ) : HashFrame()
        }

        @JvmSynthetic
        internal fun plutusHashCodeIterative(root: PlutusData): kotlin.Int {
            val stack = ArrayDeque<HashFrame>()
            var current: PlutusData = root
            while (true) {
                var completedHash: kotlin.Int =
                    when (current) {
                        is Int -> current.value.hashCode()
                        is Bytes -> current.rawBytes.contentHashCode()
                        is List -> {
                            if (current.items.isEmpty()) {
                                1
                            } else {
                                stack.addLast(HashFrame.ListHashFrame(current.items, constrAltHash = null, nextIndex = 1))
                                current = current.items[0]
                                continue
                            }
                        }
                        is Constr -> {
                            val altHash = current.ulongAlternative.hashCode()
                            if (current.fields.isEmpty()) {
                                31 * altHash + 1
                            } else {
                                stack.addLast(HashFrame.ListHashFrame(current.fields, constrAltHash = altHash, nextIndex = 1))
                                current = current.fields[0]
                                continue
                            }
                        }
                        is Map -> {
                            if (current.entries.isEmpty()) {
                                1
                            } else {
                                stack.addLast(HashFrame.MapHashFrame(current.entries, nextIndex = 0))
                                current = current.entries[0].first
                                continue
                            }
                        }
                    }

                while (true) {
                    if (stack.isEmpty()) return completedHash
                    when (val parent = stack.last()) {
                        is HashFrame.ListHashFrame -> {
                            parent.acc = 31 * parent.acc + completedHash
                            if (parent.nextIndex < parent.items.size) {
                                current = parent.items[parent.nextIndex++]
                                break
                            }
                            stack.removeLast()
                            completedHash =
                                if (parent.constrAltHash != null) {
                                    31 * parent.constrAltHash + parent.acc
                                } else {
                                    parent.acc
                                }
                        }
                        is HashFrame.MapHashFrame -> {
                            if (!parent.awaitingValue) {
                                parent.keyHash = completedHash
                                parent.awaitingValue = true
                                current = parent.entries[parent.nextIndex].second
                                break
                            } else {
                                val pairHash = 31 * parent.keyHash + completedHash
                                parent.acc = 31 * parent.acc + pairHash
                                parent.awaitingValue = false
                                parent.nextIndex++
                                if (parent.nextIndex < parent.entries.size) {
                                    current = parent.entries[parent.nextIndex].first
                                    break
                                }
                                stack.removeLast()
                                completedHash = parent.acc
                            }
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
                            val cmp = a.value.compareTo((b as Int).value)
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
                    is Int -> sb.append("PlutusData.Int(value=").append(current.value).append(')')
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
                        sb.append(current.value)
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

            fun readBigInteger(): BigInteger {
                skipWhitespace()
                val start = pos
                if (pos >= input.length) {
                    throw CborException("Expected JSON integer at offset $pos")
                }
                if (input[pos] == '-') {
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
                val slice = input.substring(start, pos)
                return if (slice == "-0") BigInteger.ZERO else BigInteger(slice)
            }

            fun readUnsignedLong(): ULong {
                val start = pos
                val big = readBigInteger()
                if (big.signum() < 0 || big > MAX_UINT64_BIGINT) {
                    throw CborException("PlutusData JSON constructor alternative must be in 0..2^64-1, got $big at offset $start")
                }
                return big.toLong().toULong()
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
                            val v = reader.readBigInteger()
                            reader.expectChar('}')
                            Int(v)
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

        private fun extractBytes(byteString: CborByteString): ByteArray = byteString.toByteArray()

        private fun unsignedMagnitudeBytes(nonNegative: BigInteger): ByteArray {
            if (nonNegative.signum() == 0) return ByteArray(0)
            val raw = nonNegative.toByteArray()
            return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        }

        private fun encodeBoundedBytes(bytes: ByteArray): CborByteString {
            if (bytes.size <= MAX_CHUNK_BYTES) {
                return CborByteString(LongByteBuffer.wrap(bytes))
            }
            val chunks = ArrayList<CborByteString>((bytes.size + MAX_CHUNK_BYTES - 1) / MAX_CHUNK_BYTES)
            var offset = 0
            while (offset < bytes.size) {
                val end = minOf(offset + MAX_CHUNK_BYTES, bytes.size)
                chunks.add(CborByteString(LongByteBuffer.wrap(bytes.copyOfRange(offset, end))))
                offset = end
            }
            return CborByteString(chunked = true, chunks = chunks)
        }
    }
}
