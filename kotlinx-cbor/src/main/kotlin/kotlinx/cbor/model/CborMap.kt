package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment
import java.math.BigInteger

/**
 * Mutable CBOR map with order-independent semantic equality. Parsed wire slices are retained
 * on untouched maps and subtrees, and invalidated across the mutated map and its enclosing
 * ancestors whenever entries are modified.
 */
class CborMap
    private constructor(
        @get:JvmSynthetic
        internal val rawItems: MutableMap<CborDataItem, CborDataItem>,
        private val items: InvalidatingMutableMap<CborDataItem, CborDataItem>,
        tag: CborTag?,
        cbor: MemorySegment?,
        val chunked: Boolean,
        private val chunkWriterFlow: Flow<Pair<CborDataItem, CborDataItem>>,
        trustedSlice: Boolean,
    ) : CborDataItem(CborMajorType.MAP, tag, cbor), MutableMap<CborDataItem, CborDataItem> by items {
        @JvmOverloads
        constructor(
            items: MutableMap<CborDataItem, CborDataItem> = mutableMapOf(),
            tag: CborTag? = null,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<Pair<CborDataItem, CborDataItem>> = emptyFlow(),
        ) : this(items, InvalidatingMutableMap(items), tag, null, chunked, chunkWriterFlow, trustedSlice = false)

        internal constructor(
            items: MutableMap<CborDataItem, CborDataItem> = mutableMapOf(),
            tag: CborTag? = null,
            cbor: MemorySegment?,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<Pair<CborDataItem, CborDataItem>> = emptyFlow(),
        ) : this(items, InvalidatingMutableMap(items), tag, cbor, chunked, chunkWriterFlow, trustedSlice = false)

        internal constructor(
            trusted: TrustedSlice,
            items: MutableMap<CborDataItem, CborDataItem>,
            tag: CborTag?,
            cbor: MemorySegment,
            chunked: Boolean,
        ) : this(items, InvalidatingMutableMap(items), tag, cbor, chunked, emptyFlow(), trustedSlice = trusted === TrustedSlice)

        init {
            items.owner = this
            val initialSlice = cbor
            if (!trustedSlice && initialSlice != null) {
                validateContainerSlice(initialSlice, CborMajorType.MAP, chunked, "CborMap")
            }
            if (initialSlice != null) {
                registerCachedSubtree()
            }
        }

        override val additionalInfo: AdditionalInfo
            get() = if (chunked) AdditionalInfo.INDEFINITE else AdditionalInfo.ofLength(rawItems.size.toULong())

        override fun encodedSize(): ULong =
            encodedItemSize {
                val entries = semanticItems()
                additionalInfo.headerSize(onIndefinite = { 2uL }) +
                    entries.entries.sumOf { (key, value) -> key.encodedSize() + value.encodedSize() }
            }

        override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
            encodeItem(buffer) { buf ->
                if (chunked) {
                    writeIndefinite(buf) {
                        if (rawItems.isEmpty() && !flowCollected) {
                            chunkWriterFlow.collect { (cborDataItemKey, cborDataItemValue) ->
                                encodeChild(buf, cborDataItemKey)
                                encodeChild(buf, cborDataItemValue)
                            }
                        } else {
                            for ((cborDataItemKey, cborDataItemValue) in rawItems) {
                                encodeChild(buf, cborDataItemKey)
                                encodeChild(buf, cborDataItemValue)
                            }
                        }
                    }
                } else {
                    writeDefiniteHeader(buf, rawItems.size.toULong())
                    rawItems.forEach { (key, value) ->
                        encodeChild(buf, key)
                        encodeChild(buf, value)
                    }
                }
            }

        private var flowCollected = false

        @JvmSynthetic
        internal fun streamingFlowOrNull(): Flow<Pair<CborDataItem, CborDataItem>>? =
            if (chunked && cbor == null && rawItems.isEmpty() && !flowCollected) chunkWriterFlow else null

        internal fun copyWithTag(newTag: CborTag?): CborMap {
            val slice = cbor
            return CborMap(
                rawItems = rawItems,
                items = InvalidatingMutableMap(rawItems),
                tag = newTag,
                cbor = slice,
                chunked = chunked,
                chunkWriterFlow = chunkWriterFlow,
                trustedSlice = slice != null,
            ).also { copy ->
                copy.flowCollected = flowCollected
                registerSharedSlicePeer(copy)
            }
        }

        internal fun semanticItems(): Map<CborDataItem, CborDataItem> = materializedItems()

        private fun materializedItems(): MutableMap<CborDataItem, CborDataItem> {
            if (chunked && cbor == null && rawItems.isEmpty() && !flowCollected) {
                runBlocking { chunkWriterFlow.collect { (key, value) -> rawItems[key] = value } }
                flowCollected = true
            }
            return items
        }

        // --- String and Long key lookup, membership, removal, and mutation overloads ---

        operator fun get(key: String): CborDataItem? = materializedItems()[CborTextString(key)]

        operator fun get(key: Long): CborDataItem? = materializedItems()[CborInteger(key)]

        fun containsKey(key: String): Boolean = materializedItems().containsKey(CborTextString(key))

        fun containsKey(key: Long): Boolean = materializedItems().containsKey(CborInteger(key))

        fun remove(key: String): CborDataItem? = materializedItems().remove(CborTextString(key))

        fun remove(key: Long): CborDataItem? = materializedItems().remove(CborInteger(key))

        fun put(
            key: String,
            value: CborDataItem,
        ): CborDataItem? = materializedItems().put(CborTextString(key), value)

        fun put(
            key: Long,
            value: CborDataItem,
        ): CborDataItem? = materializedItems().put(CborInteger(key), value)

        operator fun set(
            key: String,
            value: CborDataItem,
        ) {
            put(key, value)
        }

        operator fun set(
            key: Long,
            value: CborDataItem,
        ) {
            put(key, value)
        }

        // Primitive, String, and ByteArray put / set overloads for CborDataItem, String, and Long keys

        fun put(key: CborDataItem, value: Boolean): CborDataItem? = materializedItems().put(key, CborSimpleValue(value))

        fun put(key: CborDataItem, value: Byte): CborDataItem? = materializedItems().put(key, CborInteger(value))

        fun put(key: CborDataItem, value: Short): CborDataItem? = materializedItems().put(key, CborInteger(value))

        fun put(key: CborDataItem, value: Int): CborDataItem? = materializedItems().put(key, CborInteger(value))

        fun put(key: CborDataItem, value: Long): CborDataItem? = materializedItems().put(key, CborInteger(value))

        fun put(key: CborDataItem, value: UByte): CborDataItem? = materializedItems().put(key, CborInteger(value))

        fun put(key: CborDataItem, value: UShort): CborDataItem? = materializedItems().put(key, CborInteger(value))

        fun put(key: CborDataItem, value: UInt): CborDataItem? = materializedItems().put(key, CborInteger(value))

        fun put(key: CborDataItem, value: ULong): CborDataItem? = materializedItems().put(key, CborInteger(value))

        fun put(key: CborDataItem, value: Float): CborDataItem? = materializedItems().put(key, CborFloat(value))

        fun put(key: CborDataItem, value: Double): CborDataItem? = materializedItems().put(key, CborFloat(value))

        fun put(key: CborDataItem, value: BigInteger): CborDataItem? = materializedItems().put(key, CborInteger.fromBigInteger(value))

        fun put(key: CborDataItem, value: String): CborDataItem? = materializedItems().put(key, CborTextString(value))

        fun put(key: CborDataItem, value: ByteArray): CborDataItem? = materializedItems().put(key, CborByteString(value))

        operator fun set(key: CborDataItem, value: Boolean) {
            put(key, value)
        }

        operator fun set(key: CborDataItem, value: Byte) {
            put(key, value)
        }

        operator fun set(key: CborDataItem, value: Short) {
            put(key, value)
        }

        operator fun set(key: CborDataItem, value: Int) {
            put(key, value)
        }

        operator fun set(key: CborDataItem, value: Long) {
            put(key, value)
        }

        operator fun set(key: CborDataItem, value: UByte) {
            put(key, value)
        }

        operator fun set(key: CborDataItem, value: UShort) {
            put(key, value)
        }

        operator fun set(key: CborDataItem, value: UInt) {
            put(key, value)
        }

        operator fun set(key: CborDataItem, value: ULong) {
            put(key, value)
        }

        operator fun set(key: CborDataItem, value: Float) {
            put(key, value)
        }

        operator fun set(key: CborDataItem, value: Double) {
            put(key, value)
        }

        operator fun set(key: CborDataItem, value: BigInteger) {
            put(key, value)
        }

        operator fun set(key: CborDataItem, value: String) {
            put(key, value)
        }

        operator fun set(key: CborDataItem, value: ByteArray) {
            put(key, value)
        }

        fun put(key: String, value: Boolean): CborDataItem? = put(CborTextString(key), CborSimpleValue(value))

        fun put(key: String, value: Byte): CborDataItem? = put(CborTextString(key), CborInteger(value))

        fun put(key: String, value: Short): CborDataItem? = put(CborTextString(key), CborInteger(value))

        fun put(key: String, value: Int): CborDataItem? = put(CborTextString(key), CborInteger(value))

        fun put(key: String, value: Long): CborDataItem? = put(CborTextString(key), CborInteger(value))

        fun put(key: String, value: UByte): CborDataItem? = put(CborTextString(key), CborInteger(value))

        fun put(key: String, value: UShort): CborDataItem? = put(CborTextString(key), CborInteger(value))

        fun put(key: String, value: UInt): CborDataItem? = put(CborTextString(key), CborInteger(value))

        fun put(key: String, value: ULong): CborDataItem? = put(CborTextString(key), CborInteger(value))

        fun put(key: String, value: Float): CborDataItem? = put(CborTextString(key), CborFloat(value))

        fun put(key: String, value: Double): CborDataItem? = put(CborTextString(key), CborFloat(value))

        fun put(key: String, value: BigInteger): CborDataItem? = put(CborTextString(key), CborInteger.fromBigInteger(value))

        fun put(key: String, value: String): CborDataItem? = put(CborTextString(key), CborTextString(value))

        fun put(key: String, value: ByteArray): CborDataItem? = put(CborTextString(key), CborByteString(value))

        operator fun set(key: String, value: Boolean) {
            put(key, value)
        }

        operator fun set(key: String, value: Byte) {
            put(key, value)
        }

        operator fun set(key: String, value: Short) {
            put(key, value)
        }

        operator fun set(key: String, value: Int) {
            put(key, value)
        }

        operator fun set(key: String, value: Long) {
            put(key, value)
        }

        operator fun set(key: String, value: UByte) {
            put(key, value)
        }

        operator fun set(key: String, value: UShort) {
            put(key, value)
        }

        operator fun set(key: String, value: UInt) {
            put(key, value)
        }

        operator fun set(key: String, value: ULong) {
            put(key, value)
        }

        operator fun set(key: String, value: Float) {
            put(key, value)
        }

        operator fun set(key: String, value: Double) {
            put(key, value)
        }

        operator fun set(key: String, value: BigInteger) {
            put(key, value)
        }

        operator fun set(key: String, value: String) {
            put(key, value)
        }

        operator fun set(key: String, value: ByteArray) {
            put(key, value)
        }

        fun put(key: Long, value: Boolean): CborDataItem? = put(CborInteger(key), CborSimpleValue(value))

        fun put(key: Long, value: Byte): CborDataItem? = put(CborInteger(key), CborInteger(value))

        fun put(key: Long, value: Short): CborDataItem? = put(CborInteger(key), CborInteger(value))

        fun put(key: Long, value: Int): CborDataItem? = put(CborInteger(key), CborInteger(value))

        fun put(key: Long, value: Long): CborDataItem? = put(CborInteger(key), CborInteger(value))

        fun put(key: Long, value: UByte): CborDataItem? = put(CborInteger(key), CborInteger(value))

        fun put(key: Long, value: UShort): CborDataItem? = put(CborInteger(key), CborInteger(value))

        fun put(key: Long, value: UInt): CborDataItem? = put(CborInteger(key), CborInteger(value))

        fun put(key: Long, value: ULong): CborDataItem? = put(CborInteger(key), CborInteger(value))

        fun put(key: Long, value: Float): CborDataItem? = put(CborInteger(key), CborFloat(value))

        fun put(key: Long, value: Double): CborDataItem? = put(CborInteger(key), CborFloat(value))

        fun put(key: Long, value: BigInteger): CborDataItem? = put(CborInteger(key), CborInteger.fromBigInteger(value))

        fun put(key: Long, value: String): CborDataItem? = put(CborInteger(key), CborTextString(value))

        fun put(key: Long, value: ByteArray): CborDataItem? = put(CborInteger(key), CborByteString(value))

        operator fun set(key: Long, value: Boolean) {
            put(key, value)
        }

        operator fun set(key: Long, value: Byte) {
            put(key, value)
        }

        operator fun set(key: Long, value: Short) {
            put(key, value)
        }

        operator fun set(key: Long, value: Int) {
            put(key, value)
        }

        operator fun set(key: Long, value: Long) {
            put(key, value)
        }

        operator fun set(key: Long, value: UByte) {
            put(key, value)
        }

        operator fun set(key: Long, value: UShort) {
            put(key, value)
        }

        operator fun set(key: Long, value: UInt) {
            put(key, value)
        }

        operator fun set(key: Long, value: ULong) {
            put(key, value)
        }

        operator fun set(key: Long, value: Float) {
            put(key, value)
        }

        operator fun set(key: Long, value: Double) {
            put(key, value)
        }

        operator fun set(key: Long, value: BigInteger) {
            put(key, value)
        }

        operator fun set(key: Long, value: String) {
            put(key, value)
        }

        operator fun set(key: Long, value: ByteArray) {
            put(key, value)
        }

        // --- Strict and nullable typed value getters ---

        private fun requireEntry(key: CborDataItem): CborDataItem =
            materializedItems()[key]
                ?: throw CborException("Missing required CBOR map key $key")

        fun getBoolean(key: CborDataItem): Boolean = extractStrictBoolean(requireEntry(key), "key $key")

        fun getBoolean(key: String): Boolean = getBoolean(CborTextString(key))

        fun getBoolean(key: Long): Boolean = getBoolean(CborInteger(key))

        fun getBooleanOrNull(key: CborDataItem): Boolean? = materializedItems()[key]?.let(::extractNullableBoolean)

        fun getBooleanOrNull(key: String): Boolean? = getBooleanOrNull(CborTextString(key))

        fun getBooleanOrNull(key: Long): Boolean? = getBooleanOrNull(CborInteger(key))

        fun getByte(key: CborDataItem): Byte = extractStrictInteger(requireEntry(key), "key $key").byteValueExact()

        fun getByte(key: String): Byte = getByte(CborTextString(key))

        fun getByte(key: Long): Byte = getByte(CborInteger(key))

        fun getByteOrNull(key: CborDataItem): Byte? = (materializedItems()[key] as? CborInteger)?.byteValueOrNull()

        fun getByteOrNull(key: String): Byte? = getByteOrNull(CborTextString(key))

        fun getByteOrNull(key: Long): Byte? = getByteOrNull(CborInteger(key))

        fun getShort(key: CborDataItem): Short = extractStrictInteger(requireEntry(key), "key $key").shortValueExact()

        fun getShort(key: String): Short = getShort(CborTextString(key))

        fun getShort(key: Long): Short = getShort(CborInteger(key))

        fun getShortOrNull(key: CborDataItem): Short? = (materializedItems()[key] as? CborInteger)?.shortValueOrNull()

        fun getShortOrNull(key: String): Short? = getShortOrNull(CborTextString(key))

        fun getShortOrNull(key: Long): Short? = getShortOrNull(CborInteger(key))

        fun getInt(key: CborDataItem): Int = extractStrictInteger(requireEntry(key), "key $key").intValueExact()

        fun getInt(key: String): Int = getInt(CborTextString(key))

        fun getInt(key: Long): Int = getInt(CborInteger(key))

        fun getIntOrNull(key: CborDataItem): Int? = (materializedItems()[key] as? CborInteger)?.intValueOrNull()

        fun getIntOrNull(key: String): Int? = getIntOrNull(CborTextString(key))

        fun getIntOrNull(key: Long): Int? = getIntOrNull(CborInteger(key))

        fun getLong(key: CborDataItem): Long = extractStrictInteger(requireEntry(key), "key $key").longValueExact()

        fun getLong(key: String): Long = getLong(CborTextString(key))

        fun getLong(key: Long): Long = getLong(CborInteger(key))

        fun getLongOrNull(key: CborDataItem): Long? = (materializedItems()[key] as? CborInteger)?.longValueOrNull()

        fun getLongOrNull(key: String): Long? = getLongOrNull(CborTextString(key))

        fun getLongOrNull(key: Long): Long? = getLongOrNull(CborInteger(key))

        fun getUByte(key: CborDataItem): UByte = extractStrictInteger(requireEntry(key), "key $key").ubyteValueExact()

        fun getUByte(key: String): UByte = getUByte(CborTextString(key))

        fun getUByte(key: Long): UByte = getUByte(CborInteger(key))

        fun getUByteOrNull(key: CborDataItem): UByte? = (materializedItems()[key] as? CborInteger)?.ubyteValueOrNull()

        fun getUByteOrNull(key: String): UByte? = getUByteOrNull(CborTextString(key))

        fun getUByteOrNull(key: Long): UByte? = getUByteOrNull(CborInteger(key))

        fun getUShort(key: CborDataItem): UShort = extractStrictInteger(requireEntry(key), "key $key").ushortValueExact()

        fun getUShort(key: String): UShort = getUShort(CborTextString(key))

        fun getUShort(key: Long): UShort = getUShort(CborInteger(key))

        fun getUShortOrNull(key: CborDataItem): UShort? = (materializedItems()[key] as? CborInteger)?.ushortValueOrNull()

        fun getUShortOrNull(key: String): UShort? = getUShortOrNull(CborTextString(key))

        fun getUShortOrNull(key: Long): UShort? = getUShortOrNull(CborInteger(key))

        fun getUInt(key: CborDataItem): UInt = extractStrictInteger(requireEntry(key), "key $key").uintValueExact()

        fun getUInt(key: String): UInt = getUInt(CborTextString(key))

        fun getUInt(key: Long): UInt = getUInt(CborInteger(key))

        fun getUIntOrNull(key: CborDataItem): UInt? = (materializedItems()[key] as? CborInteger)?.uintValueOrNull()

        fun getUIntOrNull(key: String): UInt? = getUIntOrNull(CborTextString(key))

        fun getUIntOrNull(key: Long): UInt? = getUIntOrNull(CborInteger(key))

        fun getULong(key: CborDataItem): ULong = extractStrictInteger(requireEntry(key), "key $key").ulongValueExact()

        fun getULong(key: String): ULong = getULong(CborTextString(key))

        fun getULong(key: Long): ULong = getULong(CborInteger(key))

        fun getULongOrNull(key: CborDataItem): ULong? = (materializedItems()[key] as? CborInteger)?.ulongValueOrNull()

        fun getULongOrNull(key: String): ULong? = getULongOrNull(CborTextString(key))

        fun getULongOrNull(key: Long): ULong? = getULongOrNull(CborInteger(key))

        fun getBigInteger(key: CborDataItem): BigInteger = extractStrictBigInteger(requireEntry(key), "key $key")

        fun getBigInteger(key: String): BigInteger = getBigInteger(CborTextString(key))

        fun getBigInteger(key: Long): BigInteger = getBigInteger(CborInteger(key))

        fun getBigIntegerOrNull(key: CborDataItem): BigInteger? = materializedItems()[key]?.let(::extractNullableBigInteger)

        fun getBigIntegerOrNull(key: String): BigInteger? = getBigIntegerOrNull(CborTextString(key))

        fun getBigIntegerOrNull(key: Long): BigInteger? = getBigIntegerOrNull(CborInteger(key))

        fun getFloat(key: CborDataItem): Float = extractStrictFloat(requireEntry(key), "key $key").floatValue

        fun getFloat(key: String): Float = getFloat(CborTextString(key))

        fun getFloat(key: Long): Float = getFloat(CborInteger(key))

        fun getFloatOrNull(key: CborDataItem): Float? = (materializedItems()[key] as? CborFloat)?.floatValue

        fun getFloatOrNull(key: String): Float? = getFloatOrNull(CborTextString(key))

        fun getFloatOrNull(key: Long): Float? = getFloatOrNull(CborInteger(key))

        fun getDouble(key: CborDataItem): Double = extractStrictFloat(requireEntry(key), "key $key").doubleValue

        fun getDouble(key: String): Double = getDouble(CborTextString(key))

        fun getDouble(key: Long): Double = getDouble(CborInteger(key))

        fun getDoubleOrNull(key: CborDataItem): Double? = (materializedItems()[key] as? CborFloat)?.doubleValue

        fun getDoubleOrNull(key: String): Double? = getDoubleOrNull(CborTextString(key))

        fun getDoubleOrNull(key: Long): Double? = getDoubleOrNull(CborInteger(key))

        fun getString(key: CborDataItem): String = extractStrictString(requireEntry(key), "key $key")

        fun getString(key: String): String = getString(CborTextString(key))

        fun getString(key: Long): String = getString(CborInteger(key))

        fun getStringOrNull(key: CborDataItem): String? = (materializedItems()[key] as? CborTextString)?.value

        fun getStringOrNull(key: String): String? = getStringOrNull(CborTextString(key))

        fun getStringOrNull(key: Long): String? = getStringOrNull(CborInteger(key))

        fun getBytes(key: CborDataItem): ByteArray = extractStrictBytes(requireEntry(key), "key $key")

        fun getBytes(key: String): ByteArray = getBytes(CborTextString(key))

        fun getBytes(key: Long): ByteArray = getBytes(CborInteger(key))

        fun getBytesOrNull(key: CborDataItem): ByteArray? = (materializedItems()[key] as? CborByteString)?.toByteArray()

        fun getBytesOrNull(key: String): ByteArray? = getBytesOrNull(CborTextString(key))

        fun getBytesOrNull(key: Long): ByteArray? = getBytesOrNull(CborInteger(key))

        fun getArray(key: CborDataItem): CborArray = extractStrictArray(requireEntry(key), "key $key")

        fun getArray(key: String): CborArray = getArray(CborTextString(key))

        fun getArray(key: Long): CborArray = getArray(CborInteger(key))

        fun getArrayOrNull(key: CborDataItem): CborArray? = materializedItems()[key] as? CborArray

        fun getArrayOrNull(key: String): CborArray? = getArrayOrNull(CborTextString(key))

        fun getArrayOrNull(key: Long): CborArray? = getArrayOrNull(CborInteger(key))

        fun getMap(key: CborDataItem): CborMap = extractStrictMap(requireEntry(key), "key $key")

        fun getMap(key: String): CborMap = getMap(CborTextString(key))

        fun getMap(key: Long): CborMap = getMap(CborInteger(key))

        fun getMapOrNull(key: CborDataItem): CborMap? = materializedItems()[key] as? CborMap

        fun getMapOrNull(key: String): CborMap? = getMapOrNull(CborTextString(key))

        fun getMapOrNull(key: Long): CborMap? = getMapOrNull(CborInteger(key))

        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is CborMap && containerEquals(this, other))

        override fun hashCode(): Int = containerHashCode(this)
    }

internal fun extractStrictBoolean(
    item: CborDataItem,
    location: String,
): Boolean {
    val sv =
        item as? CborSimpleValue
            ?: throw CborException("Expected CBOR boolean at $location, got ${item.majorType} ($item)")
    return sv.booleanValueOrNull
        ?: throw CborException("Expected CBOR boolean at $location, got $sv")
}

internal fun extractNullableBoolean(item: CborDataItem): Boolean? = (item as? CborSimpleValue)?.booleanValueOrNull

internal fun extractStrictInteger(
    item: CborDataItem,
    location: String,
): CborInteger =
    item as? CborInteger
        ?: throw CborException("Expected CborInteger at $location, got ${item.majorType} ($item)")

internal fun extractStrictBigInteger(
    item: CborDataItem,
    location: String,
): BigInteger =
    when {
        item is CborInteger -> item.value
        CborBignum.isBignum(item) -> CborBignum.decode(item, ignoreOuterTags = true)
        else -> throw CborException("Expected CBOR integer or Tag 2/3 bignum at $location, got ${item.majorType} ($item)")
    }

internal fun extractNullableBigInteger(item: CborDataItem): BigInteger? =
    when {
        item is CborInteger -> item.value
        CborBignum.isBignum(item) ->
            try {
                CborBignum.decode(item, ignoreOuterTags = true)
            } catch (_: CborException) {
                null
            }
        else -> null
    }

internal fun extractStrictFloat(
    item: CborDataItem,
    location: String,
): CborFloat =
    item as? CborFloat
        ?: throw CborException("Expected CborFloat at $location, got ${item.majorType} ($item)")

internal fun extractStrictString(
    item: CborDataItem,
    location: String,
): String =
    (
        item as? CborTextString
            ?: throw CborException("Expected CborTextString at $location, got ${item.majorType} ($item)")
    ).value

internal fun extractStrictBytes(
    item: CborDataItem,
    location: String,
): ByteArray =
    (
        item as? CborByteString
            ?: throw CborException("Expected CborByteString at $location, got ${item.majorType} ($item)")
    ).toByteArray()

internal fun extractStrictArray(
    item: CborDataItem,
    location: String,
): CborArray =
    item as? CborArray
        ?: throw CborException("Expected CborArray at $location, got ${item.majorType} ($item)")

internal fun extractStrictMap(
    item: CborDataItem,
    location: String,
): CborMap =
    item as? CborMap
        ?: throw CborException("Expected CborMap at $location, got ${item.majorType} ($item)")
