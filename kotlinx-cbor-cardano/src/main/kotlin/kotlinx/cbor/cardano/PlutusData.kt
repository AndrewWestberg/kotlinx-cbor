package kotlinx.cbor.cardano

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborEncoderConfig
import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.*
import java.math.BigInteger

/**
 * Strongly typed Cardano Plutus Core `Data` AST (`PlutusCore.Data` / `plutus_data` CDDL) supporting:
 * - [Constr]: Compact constructor tags `121..127` (`0..6`), extended tags `1280..1400` (`7..127`),
 *   and general constructor tag `102` (`[discriminator, fields]`).
 * - [Map]: Ordered `(PlutusData, PlutusData)` association entries.
 * - [List]: Ordered `PlutusData` elements.
 * - [Int]: Arbitrary-precision integers using 64-bit CBOR integers for `-2^64..2^64-1` and `Tag 2`/`Tag 3`
 *   bignums with 64-byte chunking (`bounded_bytes`) for larger magnitudes.
 * - [Bytes]: Bounded byte strings enforcing <= 64-byte chunking (`bounded_bytes`) for payloads > 64 bytes.
 */
sealed class PlutusData {
    /**
     * Converts this [PlutusData] value into a [CborDataItem] following Plutus Core CBOR rules
     * (including 64-byte chunking for large [Bytes] and [Int] bignum payloads).
     */
    @JvmOverloads
    @Throws(CborException::class)
    fun toDataItem(indefiniteNonEmptyLists: Boolean = false): CborDataItem =
        when (this) {
            is Constr -> encodeConstr(this, indefiniteNonEmptyLists)
            is Map -> {
                val cborMap = LinkedHashMap<CborDataItem, CborDataItem>(entries.size)
                for ((k, v) in entries) {
                    val keyItem = k.toDataItem(indefiniteNonEmptyLists)
                    val valItem = v.toDataItem(indefiniteNonEmptyLists)
                    cborMap[keyItem] = valItem
                }
                CborMap(cborMap)
            }
            is List -> encodePlutusList(items, indefiniteNonEmptyLists)
            is Int -> CborBignum.encodeChunked(value, maxChunkBytes = MAX_CHUNK_BYTES, preferBasicInteger = true)
            is Bytes -> encodeBoundedBytes(rawBytes)
        }

    /** Encodes this [PlutusData] to CBOR bytes. */
    @JvmOverloads
    @Throws(CborException::class)
    fun encodeToByteArray(indefiniteNonEmptyLists: Boolean = false): ByteArray =
        Cbor.encodeToByteArray(toDataItem(indefiniteNonEmptyLists), CborEncoderConfig.DEFAULT)

    /** Encodes this [PlutusData] into [buffer] (or allocates a new [LongByteBuffer] when `null`). */
    @JvmOverloads
    @Throws(CborException::class)
    fun encode(
        buffer: LongByteBuffer? = null,
        indefiniteNonEmptyLists: Boolean = false,
    ): LongByteBuffer = Cbor.encode(toDataItem(indefiniteNonEmptyLists), CborEncoderConfig.DEFAULT, buffer)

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
            return rawAlternativeBits == other.rawAlternativeBits && fields == other.fields
        }

        override fun hashCode(): kotlin.Int = 31 * rawAlternativeBits.hashCode() + fields.hashCode()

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
            return entries == other.entries
        }

        override fun hashCode(): kotlin.Int = entries.hashCode()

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
            return items == other.items
        }

        override fun hashCode(): kotlin.Int = items.hashCode()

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

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData = fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig), era)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
        ): PlutusData {
            val innerTag = item.tag
            if (innerTag != null) {
                if (innerTag.tag != null) {
                    throw CborException("PlutusData does not allow nested enclosing tags (${innerTag.tag!!.ulongValue}(${innerTag.ulongValue}))")
                }
                val tagNum = innerTag.ulongValue
                return when {
                    tagNum in COMPACT_CONSTR_FIRST..COMPACT_CONSTR_LAST -> {
                        val array = requireArray(item, "PlutusData Constr tag $tagNum")
                        Constr.fromULong(tagNum - COMPACT_CONSTR_FIRST, array.map { fromDataItem(it, era) })
                    }
                    tagNum in EXTENDED_CONSTR_FIRST..EXTENDED_CONSTR_LAST -> {
                        val array = requireArray(item, "PlutusData Constr tag $tagNum")
                        Constr.fromULong((tagNum - EXTENDED_CONSTR_FIRST) + 7uL, array.map { fromDataItem(it, era) })
                    }
                    tagNum == GENERAL_CONSTR_TAG_ULONG -> {
                        val pair = requireArray(item, "PlutusData general Constr tag 102")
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
                        Constr.fromULong(discItem.ulongValue, fieldsArray.map { fromDataItem(it, era) })
                    }
                    tagNum == 2uL || tagNum == 3uL -> {
                        if (item !is CborByteString) {
                            throw CborException("PlutusData bignum tag $tagNum requires a byte string, got ${item.majorType}")
                        }
                        validateBoundedBytes(item, "PlutusData bignum (tag $tagNum)")
                        Int(CborBignum.decode(item))
                    }
                    else -> throw CborException("Unsupported CBOR tag $tagNum in PlutusData")
                }
            }

            return when (item) {
                is CborInteger -> Int(item.value)
                is CborByteString -> {
                    validateBoundedBytes(item, "PlutusData byte string")
                    Bytes(extractBytes(item))
                }
                is CborArray -> List(item.map { fromDataItem(it, era) })
                is CborMap -> {
                    val pairs = ArrayList<Pair<PlutusData, PlutusData>>(item.size)
                    for ((k, v) in item) {
                        pairs.add(fromDataItem(k, era) to fromDataItem(v, era))
                    }
                    Map(pairs)
                }
                else -> throw CborException("Unsupported CBOR item ${item.majorType} in PlutusData (text strings, floats, and simple values are invalid)")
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

        private fun encodePlutusList(
            elements: kotlin.collections.List<PlutusData>,
            indefiniteNonEmptyLists: Boolean,
            tag: CborTag? = null,
        ): CborArray {
            val encodedItems = elements.mapTo(ArrayList(elements.size)) { it.toDataItem(indefiniteNonEmptyLists) }
            val useIndefinite = indefiniteNonEmptyLists && encodedItems.isNotEmpty()
            return CborArray(encodedItems, tag = tag, chunked = useIndefinite)
        }

        private fun encodeConstr(
            constr: Constr,
            indefiniteNonEmptyLists: Boolean,
        ): CborDataItem {
            val alt = constr.ulongAlternative
            return when {
                alt <= 6uL -> encodePlutusList(constr.fields, indefiniteNonEmptyLists, tag = CborTag(COMPACT_CONSTR_FIRST + alt))
                alt <= 127uL ->
                    encodePlutusList(
                        constr.fields,
                        indefiniteNonEmptyLists,
                        tag = CborTag(EXTENDED_CONSTR_FIRST + (alt - 7uL)),
                    )
                else -> {
                    val disc = CborInteger(BigInteger(alt.toString()))
                    val fieldsArr = encodePlutusList(constr.fields, indefiniteNonEmptyLists)
                    CborArray(mutableListOf(disc, fieldsArr), tag = CborTag(GENERAL_CONSTR_TAG_ULONG))
                }
            }
        }
    }
}
