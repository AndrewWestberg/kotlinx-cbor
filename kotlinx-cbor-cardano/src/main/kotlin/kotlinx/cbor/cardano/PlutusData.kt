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

/**
 * Strongly typed Cardano Plutus Core `Data` AST (`PlutusCore.Data` / `plutus_data` CDDL) supporting:
 * - [Constr]: Compact constructor tags `121..127` (`0..6`), extended tags `1280..1400` (`7..127`),
 *   and general constructor tag `102` (`[discriminator, fields]`).
 * - [Map]: Ordered `(PlutusData, PlutusData)` association entries (preserving duplicate keys and wire order).
 * - [List]: Ordered `PlutusData` elements.
 * - [Int]: Arbitrary-precision integers using 64-bit CBOR integers for `-2^64..2^64-1` and `Tag 2`/`Tag 3`
 *   bignums with 64-byte chunking (`bounded_bytes`) for larger magnitudes.
 * - [Bytes]: Bounded byte strings enforcing <= 64-byte chunking (`bounded_bytes`) for payloads > 64 bytes.
 */
sealed class PlutusData {
    /**
     * Converts this [PlutusData] value into a [CborDataItem] iteratively following Plutus Core CBOR rules
     * (including 64-byte chunking for large [Bytes] and [Int] bignum payloads and duplicate-key preservation
     * via [CborMap.fromEntries]).
     */
    @JvmOverloads
    @Throws(CborException::class)
    fun toDataItem(indefiniteNonEmptyLists: Boolean = false): CborDataItem =
        toDataItemIterative(this, indefiniteNonEmptyLists)

    /**
     * Streams this [PlutusData] value directly as CBOR tokens into [generator] without allocating
     * intermediate [CborDataItem] or [CborMap] trees.
     */
    @Throws(CborException::class)
    suspend fun writeTo(
        generator: CborGenerator,
        indefiniteNonEmptyLists: Boolean = false,
    ) {
        writeToSuspendIterative(this, generator, indefiniteNonEmptyLists)
    }

    /**
     * Synchronously streams this [PlutusData] value directly as CBOR tokens into [generator] without
     * allocating intermediate [CborDataItem] or [CborMap] trees.
     */
    @JvmOverloads
    @Throws(CborException::class)
    fun writeToBlocking(
        generator: CborGenerator,
        indefiniteNonEmptyLists: Boolean = false,
    ) {
        writeToBlockingIterative(this, generator, indefiniteNonEmptyLists)
    }

    /** Encodes this [PlutusData] directly to CBOR bytes via [CborGenerator], preserving duplicate [Map] keys. */
    @JvmOverloads
    @Throws(CborException::class)
    fun encodeToByteArray(indefiniteNonEmptyLists: Boolean = false): ByteArray =
        CborGenerator.toByteArray(config = PLUTUS_ENCODER_CONFIG) {
            writeToBlocking(this, indefiniteNonEmptyLists)
        }

    /** Encodes this [PlutusData] into [buffer] (or allocates a new readable [LongByteBuffer] when `null`). */
    @JvmOverloads
    @Throws(CborException::class)
    fun encode(
        buffer: LongByteBuffer? = null,
        indefiniteNonEmptyLists: Boolean = false,
    ): LongByteBuffer {
        if (buffer == null) {
            return LongByteBuffer.wrap(encodeToByteArray(indefiniteNonEmptyLists))
        }
        CborGenerator.toBuffer(buffer, config = PLUTUS_ENCODER_CONFIG).use { gen ->
            writeToBlocking(gen, indefiniteNonEmptyLists)
        }
        return buffer
    }

    /**
     * Plutus sum-type constructor (`Constr alternative [fields]`).
     */
    class Constr private constructor(
        private val rawAlternativeBits: Long,
        fields: kotlin.collections.List<PlutusData>,
        @Suppress("UNUSED_PARAMETER")
        unsignedMarker: Boolean,
    ) : PlutusData() {
        val fields: kotlin.collections.List<PlutusData> = fields.toList()

        /** Signed view of the unsigned 64-bit constructor alternative (`0..Long.MAX_VALUE` for standard indices). */
        val alternative: Long
            get() = rawAlternativeBits

        @get:JvmSynthetic
        val ulongAlternative: ULong
            get() = rawAlternativeBits.toULong()

        /** Unsigned decimal representation of the 64-bit constructor alternative. */
        fun alternativeDecimal(): String = rawAlternativeBits.toULong().toString()

        @JvmOverloads
        constructor(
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
            true,
        )

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Constr) return false
            return plutusEqualsIterative(this, other)
        }

        override fun hashCode(): kotlin.Int = plutusHashCodeIterative(this)

        override fun toString(): String = "PlutusData.Constr(alternative=${rawAlternativeBits.toULong()}, fields=$fields)"

        companion object {
            @JvmSynthetic
            internal fun fromULong(
                alternative: ULong,
                fields: kotlin.collections.List<PlutusData>,
            ): Constr = Constr(alternative.toLong(), fields, true)
        }
    }

    /**
     * Plutus association map (`Map [(PlutusData, PlutusData)]`).
     */
    class Map(
        entries: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
    ) : PlutusData() {
        val entries: kotlin.collections.List<Pair<PlutusData, PlutusData>> = entries.toList()

        constructor(map: kotlin.collections.Map<PlutusData, PlutusData>) : this(map.entries.map { it.key to it.value })

        fun toMap(): kotlin.collections.Map<PlutusData, PlutusData> {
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

        override fun toString(): String = "PlutusData.Map(entries=$entries)"
    }

    /**
     * Plutus list (`List [PlutusData]`).
     */
    class List(
        items: kotlin.collections.List<PlutusData>,
    ) : PlutusData() {
        val items: kotlin.collections.List<PlutusData> = items.toList()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is List) return false
            return plutusEqualsIterative(this, other)
        }

        override fun hashCode(): kotlin.Int = plutusHashCodeIterative(this)

        override fun toString(): String = "PlutusData.List(items=$items)"
    }

    /**
     * Plutus arbitrary-precision integer (`I Integer`) with 64-byte bignum chunking.
     */
    class Int(
        val value: BigInteger,
    ) : PlutusData() {
        constructor(value: Long) : this(BigInteger.valueOf(value))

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
    class Bytes(
        bytes: ByteArray,
    ) : PlutusData() {
        @get:JvmSynthetic
        internal val rawBytes: ByteArray = bytes.copyOf()

        val size: kotlin.Int
            get() = rawBytes.size

        fun toByteArray(): ByteArray = rawBytes.copyOf()

        fun toHex(): String = rawBytes.toHexString()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Bytes) return false
            return rawBytes.contentEquals(other.rawBytes)
        }

        override fun hashCode(): kotlin.Int = rawBytes.contentHashCode()

        override fun toString(): String = "PlutusData.Bytes(hex=${rawBytes.toHexString()})"
    }

    companion object {
        const val MAX_CHUNK_BYTES: kotlin.Int = 64
        const val GENERAL_CONSTR_TAG: Long = 102L

        private val COMPACT_CONSTR_FIRST: ULong = 121uL
        private val COMPACT_CONSTR_LAST: ULong = 127uL
        private val EXTENDED_CONSTR_FIRST: ULong = 1280uL
        private val EXTENDED_CONSTR_LAST: ULong = 1400uL
        private val GENERAL_CONSTR_TAG_ULONG: ULong = 102uL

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
        fun constr(
            alternative: Long,
            fields: kotlin.collections.List<PlutusData> = emptyList(),
        ): Constr = Constr(alternative, fields)

        @JvmStatic
        fun constrUnsigned(
            alternativeDecimal: String,
            fields: kotlin.collections.List<PlutusData>,
        ): Constr = Constr.fromULong(alternativeDecimal.toULong(), fields)

        @JvmStatic
        fun constrOf(
            alternative: Long,
            vararg fields: PlutusData,
        ): Constr = Constr(alternative, fields.toList())

        @JvmStatic
        fun map(entries: kotlin.collections.Map<PlutusData, PlutusData>): Map = Map(entries)

        @JvmStatic
        fun mapOf(vararg entries: Pair<PlutusData, PlutusData>): Map = Map(entries.toList())

        @JvmStatic
        fun list(items: kotlin.collections.List<PlutusData>): List = List(items)

        @JvmStatic
        fun listOf(vararg items: PlutusData): List = List(items.toList())

        @JvmStatic
        fun intOf(value: Long): Int = Int(value)

        @JvmStatic
        fun intOf(value: BigInteger): Int = Int(value)

        @JvmStatic
        @Suppress("FunctionName", "ktlint:standard:function-naming")
        fun I(value: Long): Int = Int(value)

        @JvmStatic
        @Suppress("FunctionName", "ktlint:standard:function-naming")
        fun I(value: BigInteger): Int = Int(value)

        @JvmStatic
        fun bytesOf(bytes: ByteArray): Bytes = Bytes(bytes)

        @JvmStatic
        fun bytesFromHex(hex: String): Bytes = Bytes(if (hex.isEmpty()) ByteArray(0) else hex.hexToByteArray())

        @JvmStatic
        @Suppress("FunctionName", "ktlint:standard:function-naming")
        fun B(bytes: ByteArray): Bytes = Bytes(bytes)

        /**
         * Decodes a complete [PlutusData] payload directly from [bytes] via [CborParser] without
         * allocating intermediate [CborMap] trees, preserving duplicate [Map] keys and wire order.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData = decode(bytes, era.decoderConfig, era, era.decoderConfig.streamConstraints.maxDocumentBytes)

        /**
         * Decodes a complete [PlutusData] payload directly from [bytes] under custom [config] and [maxMessageBytes].
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun decode(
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
        fun decode(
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
        fun decode(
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
         * Reads the next [PlutusData] item from [parser] as a streaming token sequence without building
         * intermediate [CborDataItem] or [CborMap] trees.
         */
        @Throws(CborException::class)
        suspend fun readFrom(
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
        fun readFromBlocking(
            parser: CborParser,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData = readFromBlockingIterative(parser, era)

        /**
         * Converts a [CborDataItem] into a [PlutusData] AST iteratively, reading [CborMap.entryPairs] so
         * maps decoded with [DuplicateMapKeyPolicy.KEEP_ALL] or constructed via [CborMap.fromEntries]
         * retain duplicate keys and exact entry order.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun fromDataItem(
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
            )
        }

        // =========================================================================================
        // Iterative token streaming decode (suspend & blocking)
        // =========================================================================================

        private sealed class StreamDecodeFrame {
            class ListFrame(
                val items: ArrayList<PlutusData>,
            ) : StreamDecodeFrame()

            class ConstrFrame(
                val rawAlternative: Long,
                val generalTag102Outer: Boolean,
                val items: ArrayList<PlutusData>,
            ) : StreamDecodeFrame()

            class MapFrame(
                val entries: ArrayList<Pair<PlutusData, PlutusData>>,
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

                var completed: PlutusData? =
                    when (tok) {
                        CborTokenType.END_ARRAY -> {
                            val top =
                                stack.removeLastOrNull()
                                    ?: throw CborException("Unexpected END_ARRAY in PlutusData", offset = parser.currentOffset)
                            when (top) {
                                is StreamDecodeFrame.ListFrame -> List(top.items)
                                is StreamDecodeFrame.ConstrFrame -> {
                                    if (top.generalTag102Outer) {
                                        val outerEnd = parser.nextToken()
                                        if (outerEnd != CborTokenType.END_ARRAY) {
                                            throw CborException(
                                                "Expected closing END_ARRAY for PlutusData Constr tag 102 pair, got $outerEnd",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                    }
                                    Constr.fromULong(top.rawAlternative.toULong(), top.items)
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
                            Map(top.entries)
                        }
                        CborTokenType.UNSIGNED_INTEGER,
                        CborTokenType.NEGATIVE_INTEGER,
                        -> Int(parser.bigIntegerValue)
                        CborTokenType.BYTE_STRING,
                        CborTokenType.START_INDEFINITE_BYTE_STRING,
                        -> Bytes(readBoundedPlutusBytesSuspend(parser, tok, "PlutusData byte string"))
                        CborTokenType.START_ARRAY -> {
                            stack.addLast(StreamDecodeFrame.ListFrame(ArrayList(preallocateCollectionCapacity(parser))))
                            null
                        }
                        CborTokenType.START_MAP -> {
                            stack.addLast(StreamDecodeFrame.MapFrame(ArrayList(preallocateCollectionCapacity(parser))))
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
                                            generalTag102Outer = false,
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
                                            generalTag102Outer = false,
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
                                    if (parser.isCurrentIndefinite || parser.currentLength != 2L) {
                                        throw CborException(
                                            "PlutusData Constr tag 102 requires a definite 2-element array, got size=${parser.currentLength} chunked=${parser.isCurrentIndefinite}",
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
                                            generalTag102Outer = true,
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
                                is StreamDecodeFrame.ListFrame -> List(top.items)
                                is StreamDecodeFrame.ConstrFrame -> {
                                    if (top.generalTag102Outer) {
                                        val outerEnd = parser.nextTokenBlocking()
                                        if (outerEnd != CborTokenType.END_ARRAY) {
                                            throw CborException(
                                                "Expected closing END_ARRAY for PlutusData Constr tag 102 pair, got $outerEnd",
                                                offset = parser.currentOffset,
                                            )
                                        }
                                    }
                                    Constr.fromULong(top.rawAlternative.toULong(), top.items)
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
                            Map(top.entries)
                        }
                        CborTokenType.UNSIGNED_INTEGER,
                        CborTokenType.NEGATIVE_INTEGER,
                        -> Int(parser.bigIntegerValue)
                        CborTokenType.BYTE_STRING,
                        CborTokenType.START_INDEFINITE_BYTE_STRING,
                        -> Bytes(readBoundedPlutusBytesBlocking(parser, tok, "PlutusData byte string"))
                        CborTokenType.START_ARRAY -> {
                            stack.addLast(StreamDecodeFrame.ListFrame(ArrayList(preallocateCollectionCapacity(parser))))
                            null
                        }
                        CborTokenType.START_MAP -> {
                            stack.addLast(StreamDecodeFrame.MapFrame(ArrayList(preallocateCollectionCapacity(parser))))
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
                                            generalTag102Outer = false,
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
                                            generalTag102Outer = false,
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
                                    if (parser.isCurrentIndefinite || parser.currentLength != 2L) {
                                        throw CborException(
                                            "PlutusData Constr tag 102 requires a definite 2-element array, got size=${parser.currentLength} chunked=${parser.isCurrentIndefinite}",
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
                                            generalTag102Outer = true,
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
            indefiniteNonEmptyLists: Boolean,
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
                            is List -> emitPlutusListStartSuspend(d.items, indefiniteNonEmptyLists, endArraysToClose = 1, generator, stack)
                            is Constr -> {
                                val alt = d.ulongAlternative
                                when {
                                    alt <= 6uL -> {
                                        generator.writeTag(COMPACT_CONSTR_FIRST + alt)
                                        emitPlutusListStartSuspend(d.fields, indefiniteNonEmptyLists, endArraysToClose = 1, generator, stack)
                                    }
                                    alt <= 127uL -> {
                                        generator.writeTag(EXTENDED_CONSTR_FIRST + (alt - 7uL))
                                        emitPlutusListStartSuspend(d.fields, indefiniteNonEmptyLists, endArraysToClose = 1, generator, stack)
                                    }
                                    else -> {
                                        generator.writeTag(GENERAL_CONSTR_TAG_ULONG)
                                        generator.writeStartArray(2L)
                                        generator.writeUnsignedInteger(alt)
                                        emitPlutusListStartSuspend(d.fields, indefiniteNonEmptyLists, endArraysToClose = 2, generator, stack)
                                    }
                                }
                            }
                            is Map -> {
                                generator.writeStartMap(d.entries.size.toLong())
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
            indefiniteNonEmptyLists: Boolean,
            endArraysToClose: kotlin.Int,
            generator: CborGenerator,
            stack: ArrayDeque<StreamWriteTask>,
        ) {
            if (indefiniteNonEmptyLists && items.isNotEmpty()) {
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
            indefiniteNonEmptyLists: Boolean,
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
                            is List -> emitPlutusListStartBlocking(d.items, indefiniteNonEmptyLists, endArraysToClose = 1, generator, stack)
                            is Constr -> {
                                val alt = d.ulongAlternative
                                when {
                                    alt <= 6uL -> {
                                        generator.writeTagBlocking((COMPACT_CONSTR_FIRST + alt).toLong())
                                        emitPlutusListStartBlocking(d.fields, indefiniteNonEmptyLists, endArraysToClose = 1, generator, stack)
                                    }
                                    alt <= 127uL -> {
                                        generator.writeTagBlocking((EXTENDED_CONSTR_FIRST + (alt - 7uL)).toLong())
                                        emitPlutusListStartBlocking(d.fields, indefiniteNonEmptyLists, endArraysToClose = 1, generator, stack)
                                    }
                                    else -> {
                                        generator.writeTagBlocking(GENERAL_CONSTR_TAG)
                                        generator.writeStartArrayBlocking(2L)
                                        generator.writeUnsignedLongBlocking(alt.toLong())
                                        emitPlutusListStartBlocking(d.fields, indefiniteNonEmptyLists, endArraysToClose = 2, generator, stack)
                                    }
                                }
                            }
                            is Map -> {
                                generator.writeStartMapBlocking(d.entries.size.toLong())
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
            indefiniteNonEmptyLists: Boolean,
            endArraysToClose: kotlin.Int,
            generator: CborGenerator,
            stack: ArrayDeque<StreamWriteTask>,
        ) {
            if (indefiniteNonEmptyLists && items.isNotEmpty()) {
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
        // Iterative CborDataItem <-> PlutusData tree conversion (preserving duplicate Map keys)
        // =========================================================================================

        private sealed class ToDataItemFrame {
            class ListFrame(
                val source: kotlin.collections.List<PlutusData>,
                val out: ArrayList<CborDataItem>,
                val tag: CborTag?,
                val generalDisc: CborInteger?,
                var nextIndex: kotlin.Int,
            ) : ToDataItemFrame()

            class MapFrame(
                val source: kotlin.collections.List<Pair<PlutusData, PlutusData>>,
                val out: ArrayList<Pair<CborDataItem, CborDataItem>>,
                var nextIndex: kotlin.Int,
                var pendingKey: CborDataItem? = null,
            ) : ToDataItemFrame()
        }

        private fun toDataItemIterative(
            root: PlutusData,
            indefiniteNonEmptyLists: Boolean,
        ): CborDataItem {
            val stack = ArrayDeque<ToDataItemFrame>()
            var current: PlutusData = root
            while (true) {
                var completed: CborDataItem =
                    when (current) {
                        is Int -> CborBignum.encodeChunked(current.value, maxChunkBytes = MAX_CHUNK_BYTES, preferBasicInteger = true)
                        is Bytes -> encodeBoundedBytes(current.rawBytes)
                        is List -> {
                            if (current.items.isEmpty()) {
                                CborArray(mutableListOf(), chunked = false)
                            } else {
                                stack.addLast(
                                    ToDataItemFrame.ListFrame(
                                        source = current.items,
                                        out = ArrayList(current.items.size),
                                        tag = null,
                                        generalDisc = null,
                                        nextIndex = 1,
                                    ),
                                )
                                current = current.items[0]
                                continue
                            }
                        }
                        is Constr -> {
                            val alt = current.ulongAlternative
                            val (constrTag, generalDisc) =
                                when {
                                    alt <= 6uL -> CborTag(COMPACT_CONSTR_FIRST + alt) to null
                                    alt <= 127uL -> CborTag(EXTENDED_CONSTR_FIRST + (alt - 7uL)) to null
                                    else -> CborTag(GENERAL_CONSTR_TAG_ULONG) to CborInteger(BigInteger(alt.toString()))
                                }
                            if (current.fields.isEmpty()) {
                                if (generalDisc != null) {
                                    CborArray(mutableListOf(generalDisc, CborArray(mutableListOf(), chunked = false)), tag = constrTag)
                                } else {
                                    CborArray(mutableListOf(), tag = constrTag, chunked = false)
                                }
                            } else {
                                stack.addLast(
                                    ToDataItemFrame.ListFrame(
                                        source = current.fields,
                                        out = ArrayList(current.fields.size),
                                        tag = constrTag,
                                        generalDisc = generalDisc,
                                        nextIndex = 1,
                                    ),
                                )
                                current = current.fields[0]
                                continue
                            }
                        }
                        is Map -> {
                            if (current.entries.isEmpty()) {
                                CborMap.fromEntries(emptyList())
                            } else {
                                stack.addLast(
                                    ToDataItemFrame.MapFrame(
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
                        is ToDataItemFrame.ListFrame -> {
                            parent.out.add(completed)
                            if (parent.nextIndex < parent.source.size) {
                                current = parent.source[parent.nextIndex++]
                                break
                            }
                            stack.removeLast()
                            val useIndef = indefiniteNonEmptyLists && parent.out.isNotEmpty()
                            completed =
                                if (parent.generalDisc != null) {
                                    val fieldsArr = CborArray(parent.out, chunked = useIndef)
                                    CborArray(mutableListOf(parent.generalDisc, fieldsArr), tag = parent.tag)
                                } else {
                                    CborArray(parent.out, tag = parent.tag, chunked = useIndef)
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
                                completed = CborMap.fromEntries(parent.out)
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
                var nextIndex: kotlin.Int,
            ) : FromDataItemFrame()

            class MapFrame(
                val source: kotlin.collections.List<Pair<CborDataItem, CborDataItem>>,
                val out: ArrayList<Pair<PlutusData, PlutusData>>,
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
                                completed = Constr.fromULong(alt, emptyList())
                            } else {
                                stack.addLast(FromDataItemFrame.ListFrame(array, ArrayList(array.size), alt.toLong(), nextIndex = 1))
                                current = array[0]
                                continue
                            }
                        }
                        tagNum in EXTENDED_CONSTR_FIRST..EXTENDED_CONSTR_LAST -> {
                            val array = requireArray(current, "PlutusData Constr tag $tagNum")
                            val alt = (tagNum - EXTENDED_CONSTR_FIRST) + 7uL
                            if (array.isEmpty()) {
                                completed = Constr.fromULong(alt, emptyList())
                            } else {
                                stack.addLast(FromDataItemFrame.ListFrame(array, ArrayList(array.size), alt.toLong(), nextIndex = 1))
                                current = array[0]
                                continue
                            }
                        }
                        tagNum == GENERAL_CONSTR_TAG_ULONG -> {
                            val pair = requireArray(current, "PlutusData general Constr tag 102")
                            if (pair.chunked || pair.size != 2) {
                                throw CborException("PlutusData Constr tag 102 requires a definite 2-element array, got size=${pair.size} chunked=${pair.chunked}")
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
                                completed = Constr.fromULong(alt, emptyList())
                            } else {
                                stack.addLast(FromDataItemFrame.ListFrame(fieldsArray, ArrayList(fieldsArray.size), alt.toLong(), nextIndex = 1))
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
                            if (current.isEmpty()) {
                                completed = List(emptyList())
                            } else {
                                stack.addLast(FromDataItemFrame.ListFrame(current, ArrayList(current.size), constrAlternativeBits = null, nextIndex = 1))
                                current = current[0]
                                continue
                            }
                        }
                        is CborMap -> {
                            val pairs = current.entryPairs
                            if (pairs.isEmpty()) {
                                completed = Map(emptyList())
                            } else {
                                stack.addLast(FromDataItemFrame.MapFrame(pairs, ArrayList(pairs.size), nextIndex = 0, pendingKey = null))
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
                                    Constr.fromULong(parent.constrAlternativeBits.toULong(), parent.out)
                                } else {
                                    List(parent.out)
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
                                completed = Map(parent.out)
                            }
                        }
                    }
                }
            }
        }

        // =========================================================================================
        // Iterative equals & hashCode for deep PlutusData ASTs
        // =========================================================================================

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

        private fun requireArray(
            item: CborDataItem,
            context: String,
        ): CborArray =
            item as? CborArray
                ?: throw CborException("$context requires a CBOR array, got ${item.majorType}")

        private fun validateBoundedBytes(
            byteString: CborByteString,
            context: String,
        ) {
            if (!byteString.chunked) {
                val len = byteString.longByteBuffer.remaining()
                if (len > MAX_CHUNK_BYTES) {
                    throw CborException("$context definite length $len exceeds Plutus $MAX_CHUNK_BYTES-byte limit")
                }
            } else {
                val chunks = byteString.chunks.orEmpty()
                for ((index, chunk) in chunks.withIndex()) {
                    val len = chunk.longByteBuffer.remaining()
                    if (len > MAX_CHUNK_BYTES) {
                        throw CborException("$context chunk[$index] length $len exceeds Plutus $MAX_CHUNK_BYTES-byte limit")
                    }
                }
            }
        }

        private fun extractBytes(byteString: CborByteString): ByteArray {
            if (!byteString.chunked) {
                return byteString.longByteBuffer.toByteArray()
            }
            return byteString.unchunked().longByteBuffer.toByteArray()
        }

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
