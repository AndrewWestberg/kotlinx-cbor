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
public class CborMap
    private constructor(
        @get:JvmSynthetic
        internal val rawItems: MutableMap<CborDataItem, CborDataItem>,
        private val items: MutableMap<CborDataItem, CborDataItem>,
        tag: CborTag?,
        rawSlice: Any?,
        public val chunked: Boolean,
        private val chunkWriterFlow: Flow<Pair<CborDataItem, CborDataItem>>,
        trustedSlice: Boolean,
        private var rawEntryPairs: MutableList<Pair<CborDataItem, CborDataItem>>? = null,
        public val preserveEntryOrder: Boolean = false,
        @get:JvmSynthetic
        internal val exclusiveRawItems: Boolean = false,
        private val unmodifiable: Boolean = false,
    ) : CborDataItem(CborMajorType.MAP, tag, rawSlice), MutableMap<CborDataItem, CborDataItem> by items {
        @get:JvmSynthetic
        internal val isUnmodifiable: Boolean
            get() = unmodifiable

        private var updatingRawPairs: Boolean = false

        @get:JvmSynthetic
        @set:JvmSynthetic
        internal var verifiedImmutablePlainKeys: Boolean = false

        @JvmOverloads
        public constructor(
            items: MutableMap<CborDataItem, CborDataItem> = mutableMapOf(),
            tag: CborTag? = null,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<Pair<CborDataItem, CborDataItem>>? = null,
            preserveEntryOrder: Boolean = false,
        ) : this(
            items,
            InvalidatingMutableMap(items),
            tag,
            null,
            chunked,
            chunkWriterFlow ?: emptyFlow(),
            trustedSlice = false,
            rawEntryPairs = null,
            preserveEntryOrder = preserveEntryOrder,
        )

        public constructor(
            items: MutableMap<CborDataItem, CborDataItem>,
            tag: CborTag?,
            chunked: Boolean,
            preserveEntryOrder: Boolean,
        ) : this(
            items = items,
            tag = tag,
            chunked = chunked,
            chunkWriterFlow = null,
            preserveEntryOrder = preserveEntryOrder,
        )

        init {
            if (items is InvalidatingMutableMap<*, *>) {
                items.owner = this
                items.beforeInvalidate = {
                    verifiedImmutablePlainKeys = false
                    if (!updatingRawPairs) {
                        rawEntryPairs = null
                    }
                }
            }
            if (!trustedSlice) {
                val initialSlice = cbor
                if (initialSlice != null) {
                    validateContainerSlice(initialSlice, CborMajorType.MAP, chunked, "CborMap")
                }
            }
            if (!unmodifiable && hasRawWire) {
                registerCachedSubtree()
            }
        }

        /**
         * Ordered key-value pairs in this map, preserving duplicate keys and exact wire/insertion order
         * when decoded with [kotlinx.cbor.DuplicateMapKeyPolicy.KEEP_ALL] or built via [fromEntries].
         */
        public val entryPairs: List<Pair<CborDataItem, CborDataItem>>
            get() {
                val pairs = rawEntryPairs
                if (pairs != null) return pairs.toList()
                return materializedItems().entries.map { it.key to it.value }
            }

        @JvmSynthetic
        internal fun internalEntryPairs(): List<Pair<CborDataItem, CborDataItem>>? = rawEntryPairs

        override val additionalInfo: AdditionalInfo
            get() {
                if (chunked) return AdditionalInfo.INDEFINITE
                val count = rawEntryPairs?.size ?: rawItems.size
                return AdditionalInfo.ofLength(count.toULong())
            }

        @JvmSynthetic
        override fun encodedSize(): ULong =
            encodedItemSize {
                val pairs = rawEntryPairs
                val entriesBytes =
                    if (pairs != null) {
                        pairs.sumOf { (key, value) -> key.encodedSize() + value.encodedSize() }
                    } else {
                        val entries = semanticItems()
                        entries.entries.sumOf { (key, value) -> key.encodedSize() + value.encodedSize() }
                    }
                additionalInfo.headerSize(onIndefinite = { 2uL }) + entriesBytes
            }

        @Throws(CborException::class)
        override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
            encodeItem(buffer) { buf ->
                val pairs = rawEntryPairs
                if (chunked) {
                    writeIndefinite(buf) {
                        when {
                            pairs != null -> {
                                for ((key, value) in pairs) {
                                    encodeChild(buf, key)
                                    encodeChild(buf, value)
                                }
                            }
                            rawItems.isEmpty() && !flowCollected -> {
                                chunkWriterFlow.collect { (cborDataItemKey, cborDataItemValue) ->
                                    encodeChild(buf, cborDataItemKey)
                                    encodeChild(buf, cborDataItemValue)
                                }
                            }
                            else -> {
                                for ((cborDataItemKey, cborDataItemValue) in rawItems) {
                                    encodeChild(buf, cborDataItemKey)
                                    encodeChild(buf, cborDataItemValue)
                                }
                            }
                        }
                    }
                } else if (pairs != null) {
                    writeDefiniteHeader(buf, pairs.size.toULong())
                    for ((key, value) in pairs) {
                        encodeChild(buf, key)
                        encodeChild(buf, value)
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
            if (
                chunked &&
                !hasRawWire &&
                rawEntryPairs == null &&
                rawItems.isEmpty() &&
                !flowCollected &&
                chunkWriterFlow !== emptyFlow<Pair<CborDataItem, CborDataItem>>()
            ) {
                chunkWriterFlow
            } else {
                null
            }

        @JvmSynthetic
        internal fun copyWithTag(newTag: CborTag?): CborMap {
            val slice = rawWireOrNull()
            if (unmodifiable) {
                return CborMap(
                    rawItems = rawItems,
                    items = items,
                    tag = newTag,
                    rawSlice = slice,
                    chunked = chunked,
                    chunkWriterFlow = chunkWriterFlow,
                    trustedSlice = slice != null,
                    rawEntryPairs = rawEntryPairs,
                    preserveEntryOrder = preserveEntryOrder,
                    unmodifiable = true,
                ).also { copy ->
                    copy.flowCollected = flowCollected
                    registerSharedSlicePeer(copy)
                }
            }
            return CborMap(
                rawItems = rawItems,
                items = InvalidatingMutableMap(rawItems),
                tag = newTag,
                rawSlice = slice,
                chunked = chunked,
                chunkWriterFlow = chunkWriterFlow,
                trustedSlice = slice != null,
                rawEntryPairs = rawEntryPairs?.toMutableList(),
                preserveEntryOrder = preserveEntryOrder,
            ).also { copy ->
                copy.flowCollected = flowCollected
                registerSharedSlicePeer(copy)
            }
        }

        override fun put(
            key: CborDataItem,
            value: CborDataItem,
        ): CborDataItem? {
            if (unmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
            updatingRawPairs = true
            return try {
                val prev = materializedItems().put(key, value)
                val pairs = rawEntryPairs
                if (pairs != null) {
                    pairs.removeAll { it.first == key }
                    pairs.add(key to value)
                    if (pairs.size == rawItems.size) rawEntryPairs = null
                }
                prev
            } finally {
                updatingRawPairs = false
            }
        }

        override fun remove(key: CborDataItem): CborDataItem? {
            if (unmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
            updatingRawPairs = true
            return try {
                val prev = materializedItems().remove(key)
                val pairs = rawEntryPairs
                if (pairs != null) {
                    pairs.removeAll { it.first == key }
                    if (pairs.size == rawItems.size) rawEntryPairs = null
                }
                prev
            } finally {
                updatingRawPairs = false
            }
        }

        override fun putAll(from: Map<out CborDataItem, CborDataItem>) {
            if (unmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
            for ((k, v) in from) {
                put(k, v)
            }
        }

        override fun clear() {
            if (unmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
            updatingRawPairs = true
            try {
                items.clear()
                rawEntryPairs = null
            } finally {
                updatingRawPairs = false
            }
        }

        @JvmSynthetic
        internal fun semanticItems(): Map<CborDataItem, CborDataItem> = materializedItems()

        @JvmSynthetic
        internal fun readOnlyItems(): Map<CborDataItem, CborDataItem> {
            if (chunked && !hasRawWire && rawItems.isEmpty() && !flowCollected) {
                if (chunkWriterFlow !== emptyFlow<Pair<CborDataItem, CborDataItem>>()) {
                    runBlocking { chunkWriterFlow.collect { (key, value) -> rawItems[key] = value } }
                }
                flowCollected = true
            }
            return rawItems
        }

        @JvmSynthetic
        internal fun materializeStreamingPairsForEncoding(): List<Pair<CborDataItem, CborDataItem>>? {
            val flow = streamingFlowOrNull() ?: return internalEntryPairs()
            val pairs = ArrayList<Pair<CborDataItem, CborDataItem>>()
            runBlocking {
                flow.collect { pair ->
                    pairs.add(pair)
                    rawItems[pair.first] = pair.second
                }
            }
            flowCollected = true
            if (pairs.size != rawItems.size) {
                rawEntryPairs = pairs
                return pairs
            }
            return null
        }

        private fun materializedItems(): MutableMap<CborDataItem, CborDataItem> {
            if (chunked && !hasRawWire && rawItems.isEmpty() && !flowCollected) {
                if (chunkWriterFlow !== emptyFlow<Pair<CborDataItem, CborDataItem>>()) {
                    runBlocking { chunkWriterFlow.collect { (key, value) -> rawItems[key] = value } }
                }
                flowCollected = true
            }
            return items
        }

        // --- String and Long key lookup, membership, removal, and mutation overloads ---

        public operator fun get(key: String): CborDataItem? = materializedItems()[CborTextString(key)]

        public operator fun get(key: Long): CborDataItem? = materializedItems()[CborInteger(key)]

        public fun containsKey(key: String): Boolean = materializedItems().containsKey(CborTextString(key))

        public fun containsKey(key: Long): Boolean = materializedItems().containsKey(CborInteger(key))

        public fun remove(key: String): CborDataItem? = remove(CborTextString(key))

        public fun remove(key: Long): CborDataItem? = remove(CborInteger(key))

        public fun put(
            key: String,
            value: CborDataItem,
        ): CborDataItem? = put(CborTextString(key), value)

        public fun put(
            key: Long,
            value: CborDataItem,
        ): CborDataItem? = put(CborInteger(key), value)

        public operator fun set(
            key: String,
            value: CborDataItem,
        ) {
            put(key, value)
        }

        public operator fun set(
            key: Long,
            value: CborDataItem,
        ) {
            put(key, value)
        }

        // Primitive, String, and ByteArray put / set overloads for CborDataItem, String, and Long keys

        public fun put(key: CborDataItem, value: Boolean): CborDataItem? = put(key, CborSimpleValue(value))

        public fun put(key: CborDataItem, value: Byte): CborDataItem? = put(key, CborInteger(value))

        public fun put(key: CborDataItem, value: Short): CborDataItem? = put(key, CborInteger(value))

        public fun put(key: CborDataItem, value: Int): CborDataItem? = put(key, CborInteger(value))

        public fun put(key: CborDataItem, value: Long): CborDataItem? = put(key, CborInteger(value))

        @JvmSynthetic
        public fun put(key: CborDataItem, value: UByte): CborDataItem? = put(key, CborInteger(value))

        @JvmSynthetic
        public fun put(key: CborDataItem, value: UShort): CborDataItem? = put(key, CborInteger(value))

        @JvmSynthetic
        public fun put(key: CborDataItem, value: UInt): CborDataItem? = put(key, CborInteger(value))

        @JvmSynthetic
        public fun put(key: CborDataItem, value: ULong): CborDataItem? = put(key, CborInteger(value))

        public fun put(key: CborDataItem, value: Float): CborDataItem? = put(key, CborFloat(value))

        public fun put(key: CborDataItem, value: Double): CborDataItem? = put(key, CborFloat(value))

        public fun put(key: CborDataItem, value: BigInteger): CborDataItem? = put(key, CborInteger.fromBigInteger(value))

        public fun put(key: CborDataItem, value: String): CborDataItem? = put(key, CborTextString(value))

        public fun put(key: CborDataItem, value: ByteArray): CborDataItem? = put(key, CborByteString(value))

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

        public fun put(key: String, value: Boolean): CborDataItem? = put(CborTextString(key), CborSimpleValue(value))

        public fun put(key: String, value: Byte): CborDataItem? = put(CborTextString(key), CborInteger(value))

        public fun put(key: String, value: Short): CborDataItem? = put(CborTextString(key), CborInteger(value))

        public fun put(key: String, value: Int): CborDataItem? = put(CborTextString(key), CborInteger(value))

        public fun put(key: String, value: Long): CborDataItem? = put(CborTextString(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: String, value: UByte): CborDataItem? = put(CborTextString(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: String, value: UShort): CborDataItem? = put(CborTextString(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: String, value: UInt): CborDataItem? = put(CborTextString(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: String, value: ULong): CborDataItem? = put(CborTextString(key), CborInteger(value))

        public fun put(key: String, value: Float): CborDataItem? = put(CborTextString(key), CborFloat(value))

        public fun put(key: String, value: Double): CborDataItem? = put(CborTextString(key), CborFloat(value))

        public fun put(key: String, value: BigInteger): CborDataItem? = put(CborTextString(key), CborInteger.fromBigInteger(value))

        public fun put(key: String, value: String): CborDataItem? = put(CborTextString(key), CborTextString(value))

        public fun put(key: String, value: ByteArray): CborDataItem? = put(CborTextString(key), CborByteString(value))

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

        public fun put(key: Long, value: Boolean): CborDataItem? = put(CborInteger(key), CborSimpleValue(value))

        public fun put(key: Long, value: Byte): CborDataItem? = put(CborInteger(key), CborInteger(value))

        public fun put(key: Long, value: Short): CborDataItem? = put(CborInteger(key), CborInteger(value))

        public fun put(key: Long, value: Int): CborDataItem? = put(CborInteger(key), CborInteger(value))

        public fun put(key: Long, value: Long): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: Long, value: UByte): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: Long, value: UShort): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: Long, value: UInt): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: Long, value: ULong): CborDataItem? = put(CborInteger(key), CborInteger(value))

        public fun put(key: Long, value: Float): CborDataItem? = put(CborInteger(key), CborFloat(value))

        public fun put(key: Long, value: Double): CborDataItem? = put(CborInteger(key), CborFloat(value))

        public fun put(key: Long, value: BigInteger): CborDataItem? = put(CborInteger(key), CborInteger.fromBigInteger(value))

        public fun put(key: Long, value: String): CborDataItem? = put(CborInteger(key), CborTextString(value))

        public fun put(key: Long, value: ByteArray): CborDataItem? = put(CborInteger(key), CborByteString(value))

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

        // --- Strict and nullable typed value getters ---

        private fun requireEntry(key: CborDataItem): CborDataItem =
            materializedItems()[key]
                ?: throw CborException("Missing required CBOR map key $key")

        @Throws(CborException::class)
        public fun getBoolean(key: CborDataItem): Boolean = extractStrictBoolean(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getBoolean(key: String): Boolean = getBoolean(CborTextString(key))

        @Throws(CborException::class)
        public fun getBoolean(key: Long): Boolean = getBoolean(CborInteger(key))

        public fun getBooleanOrNull(key: CborDataItem): Boolean? = materializedItems()[key]?.let(::extractNullableBoolean)

        public fun getBooleanOrNull(key: String): Boolean? = getBooleanOrNull(CborTextString(key))

        public fun getBooleanOrNull(key: Long): Boolean? = getBooleanOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getByte(key: CborDataItem): Byte = extractStrictInteger(requireEntry(key), "key $key").byteValueExact()

        @Throws(CborException::class)
        public fun getByte(key: String): Byte = getByte(CborTextString(key))

        @Throws(CborException::class)
        public fun getByte(key: Long): Byte = getByte(CborInteger(key))

        public fun getByteOrNull(key: CborDataItem): Byte? = (materializedItems()[key] as? CborInteger)?.byteValueOrNull()

        public fun getByteOrNull(key: String): Byte? = getByteOrNull(CborTextString(key))

        public fun getByteOrNull(key: Long): Byte? = getByteOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getShort(key: CborDataItem): Short = extractStrictInteger(requireEntry(key), "key $key").shortValueExact()

        @Throws(CborException::class)
        public fun getShort(key: String): Short = getShort(CborTextString(key))

        @Throws(CborException::class)
        public fun getShort(key: Long): Short = getShort(CborInteger(key))

        public fun getShortOrNull(key: CborDataItem): Short? = (materializedItems()[key] as? CborInteger)?.shortValueOrNull()

        public fun getShortOrNull(key: String): Short? = getShortOrNull(CborTextString(key))

        public fun getShortOrNull(key: Long): Short? = getShortOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getInt(key: CborDataItem): Int = extractStrictInteger(requireEntry(key), "key $key").intValueExact()

        @Throws(CborException::class)
        public fun getInt(key: String): Int = getInt(CborTextString(key))

        @Throws(CborException::class)
        public fun getInt(key: Long): Int = getInt(CborInteger(key))

        public fun getIntOrNull(key: CborDataItem): Int? = (materializedItems()[key] as? CborInteger)?.intValueOrNull()

        public fun getIntOrNull(key: String): Int? = getIntOrNull(CborTextString(key))

        public fun getIntOrNull(key: Long): Int? = getIntOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getLong(key: CborDataItem): Long = extractStrictInteger(requireEntry(key), "key $key").longValueExact()

        @Throws(CborException::class)
        public fun getLong(key: String): Long = getLong(CborTextString(key))

        @Throws(CborException::class)
        public fun getLong(key: Long): Long = getLong(CborInteger(key))

        public fun getLongOrNull(key: CborDataItem): Long? = (materializedItems()[key] as? CborInteger)?.longValueOrNull()

        public fun getLongOrNull(key: String): Long? = getLongOrNull(CborTextString(key))

        public fun getLongOrNull(key: Long): Long? = getLongOrNull(CborInteger(key))

        @JvmName("getUByte")
        @Throws(CborException::class)
        public fun getUByte(key: CborDataItem): UByte = extractStrictInteger(requireEntry(key), "key $key").ubyteValueExact()

        @JvmName("getUByte")
        @Throws(CborException::class)
        public fun getUByte(key: String): UByte = getUByte(CborTextString(key))

        @JvmName("getUByte")
        @Throws(CborException::class)
        public fun getUByte(key: Long): UByte = getUByte(CborInteger(key))

        @JvmSynthetic
        public fun getUByteOrNull(key: CborDataItem): UByte? = (materializedItems()[key] as? CborInteger)?.ubyteValueOrNull()

        @JvmSynthetic
        public fun getUByteOrNull(key: String): UByte? = getUByteOrNull(CborTextString(key))

        @JvmSynthetic
        public fun getUByteOrNull(key: Long): UByte? = getUByteOrNull(CborInteger(key))

        @JvmName("getUShort")
        @Throws(CborException::class)
        public fun getUShort(key: CborDataItem): UShort = extractStrictInteger(requireEntry(key), "key $key").ushortValueExact()

        @JvmName("getUShort")
        @Throws(CborException::class)
        public fun getUShort(key: String): UShort = getUShort(CborTextString(key))

        @JvmName("getUShort")
        @Throws(CborException::class)
        public fun getUShort(key: Long): UShort = getUShort(CborInteger(key))

        @JvmSynthetic
        public fun getUShortOrNull(key: CborDataItem): UShort? = (materializedItems()[key] as? CborInteger)?.ushortValueOrNull()

        @JvmSynthetic
        public fun getUShortOrNull(key: String): UShort? = getUShortOrNull(CborTextString(key))

        @JvmSynthetic
        public fun getUShortOrNull(key: Long): UShort? = getUShortOrNull(CborInteger(key))

        @JvmName("getUInt")
        @Throws(CborException::class)
        public fun getUInt(key: CborDataItem): UInt = extractStrictInteger(requireEntry(key), "key $key").uintValueExact()

        @JvmName("getUInt")
        @Throws(CborException::class)
        public fun getUInt(key: String): UInt = getUInt(CborTextString(key))

        @JvmName("getUInt")
        @Throws(CborException::class)
        public fun getUInt(key: Long): UInt = getUInt(CborInteger(key))

        @JvmSynthetic
        public fun getUIntOrNull(key: CborDataItem): UInt? = (materializedItems()[key] as? CborInteger)?.uintValueOrNull()

        @JvmSynthetic
        public fun getUIntOrNull(key: String): UInt? = getUIntOrNull(CborTextString(key))

        @JvmSynthetic
        public fun getUIntOrNull(key: Long): UInt? = getUIntOrNull(CborInteger(key))

        @JvmName("getULong")
        @Throws(CborException::class)
        public fun getULong(key: CborDataItem): ULong = extractStrictInteger(requireEntry(key), "key $key").ulongValueExact()

        @JvmName("getULong")
        @Throws(CborException::class)
        public fun getULong(key: String): ULong = getULong(CborTextString(key))

        @JvmName("getULong")
        @Throws(CborException::class)
        public fun getULong(key: Long): ULong = getULong(CborInteger(key))

        @JvmSynthetic
        public fun getULongOrNull(key: CborDataItem): ULong? = (materializedItems()[key] as? CborInteger)?.ulongValueOrNull()

        @JvmSynthetic
        public fun getULongOrNull(key: String): ULong? = getULongOrNull(CborTextString(key))

        @JvmSynthetic
        public fun getULongOrNull(key: Long): ULong? = getULongOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getBigInteger(key: CborDataItem): BigInteger = extractStrictBigInteger(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getBigInteger(key: String): BigInteger = getBigInteger(CborTextString(key))

        @Throws(CborException::class)
        public fun getBigInteger(key: Long): BigInteger = getBigInteger(CborInteger(key))

        public fun getBigIntegerOrNull(key: CborDataItem): BigInteger? = materializedItems()[key]?.let(::extractNullableBigInteger)

        public fun getBigIntegerOrNull(key: String): BigInteger? = getBigIntegerOrNull(CborTextString(key))

        public fun getBigIntegerOrNull(key: Long): BigInteger? = getBigIntegerOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getFloat(key: CborDataItem): Float = extractStrictFloat(requireEntry(key), "key $key").floatValue

        @Throws(CborException::class)
        public fun getFloat(key: String): Float = getFloat(CborTextString(key))

        @Throws(CborException::class)
        public fun getFloat(key: Long): Float = getFloat(CborInteger(key))

        public fun getFloatOrNull(key: CborDataItem): Float? = (materializedItems()[key] as? CborFloat)?.floatValue

        public fun getFloatOrNull(key: String): Float? = getFloatOrNull(CborTextString(key))

        public fun getFloatOrNull(key: Long): Float? = getFloatOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getDouble(key: CborDataItem): Double = extractStrictFloat(requireEntry(key), "key $key").doubleValue

        @Throws(CborException::class)
        public fun getDouble(key: String): Double = getDouble(CborTextString(key))

        @Throws(CborException::class)
        public fun getDouble(key: Long): Double = getDouble(CborInteger(key))

        public fun getDoubleOrNull(key: CborDataItem): Double? = (materializedItems()[key] as? CborFloat)?.doubleValue

        public fun getDoubleOrNull(key: String): Double? = getDoubleOrNull(CborTextString(key))

        public fun getDoubleOrNull(key: Long): Double? = getDoubleOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getString(key: CborDataItem): String = extractStrictString(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getString(key: String): String = getString(CborTextString(key))

        @Throws(CborException::class)
        public fun getString(key: Long): String = getString(CborInteger(key))

        @Throws(CborException::class)
        public fun getStringOrNull(key: CborDataItem): String? = (materializedItems()[key] as? CborTextString)?.value

        @Throws(CborException::class)
        public fun getStringOrNull(key: String): String? = getStringOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getStringOrNull(key: Long): String? = getStringOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getBytes(key: CborDataItem): ByteArray = extractStrictBytes(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getBytes(key: String): ByteArray = getBytes(CborTextString(key))

        @Throws(CborException::class)
        public fun getBytes(key: Long): ByteArray = getBytes(CborInteger(key))

        @Throws(CborException::class)
        public fun getBytesOrNull(key: CborDataItem): ByteArray? = (materializedItems()[key] as? CborByteString)?.toByteArray()

        @Throws(CborException::class)
        public fun getBytesOrNull(key: String): ByteArray? = getBytesOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getBytesOrNull(key: Long): ByteArray? = getBytesOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getArray(key: CborDataItem): CborArray = extractStrictArray(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getArray(key: String): CborArray = getArray(CborTextString(key))

        @Throws(CborException::class)
        public fun getArray(key: Long): CborArray = getArray(CborInteger(key))

        public fun getArrayOrNull(key: CborDataItem): CborArray? = materializedItems()[key] as? CborArray

        public fun getArrayOrNull(key: String): CborArray? = getArrayOrNull(CborTextString(key))

        public fun getArrayOrNull(key: Long): CborArray? = getArrayOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getMap(key: CborDataItem): CborMap = extractStrictMap(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getMap(key: String): CborMap = getMap(CborTextString(key))

        @Throws(CborException::class)
        public fun getMap(key: Long): CborMap = getMap(CborInteger(key))

        public fun getMapOrNull(key: CborDataItem): CborMap? = materializedItems()[key] as? CborMap

        public fun getMapOrNull(key: String): CborMap? = getMapOrNull(CborTextString(key))

        public fun getMapOrNull(key: Long): CborMap? = getMapOrNull(CborInteger(key))

        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is CborMap && containerEquals(this, other))

        override fun hashCode(): Int = containerHashCode(this)

        public companion object {
            /**
             * Creates a [CborMap] from ordered [entries], retaining duplicate keys and wire order on [entryPairs].
             */
            @JvmStatic
            @JvmOverloads
            public fun fromEntries(
                entries: List<Pair<CborDataItem, CborDataItem>>,
                tag: CborTag? = null,
                chunked: Boolean = false,
                preserveEntryOrder: Boolean = false,
            ): CborMap {
                val linked = LinkedHashMap<CborDataItem, CborDataItem>(entries.size)
                for ((k, v) in entries) {
                    linked[k] = v
                }
                val preserved = if (linked.size == entries.size) null else entries.toMutableList()
                return CborMap(
                    rawItems = linked,
                    items = InvalidatingMutableMap(linked),
                    tag = tag,
                    rawSlice = null,
                    chunked = chunked,
                    chunkWriterFlow = emptyFlow(),
                    trustedSlice = false,
                    rawEntryPairs = preserved,
                    preserveEntryOrder = preserveEntryOrder,
                    exclusiveRawItems = true,
                )
            }

            @JvmSynthetic
            internal operator fun invoke(
                items: MutableMap<CborDataItem, CborDataItem> = mutableMapOf(),
                tag: CborTag? = null,
                cbor: MemorySegment?,
                chunked: Boolean = false,
                chunkWriterFlow: Flow<Pair<CborDataItem, CborDataItem>> = emptyFlow(),
            ): CborMap =
                CborMap(
                    items,
                    InvalidatingMutableMap(items),
                    tag,
                    cbor,
                    chunked,
                    chunkWriterFlow,
                    trustedSlice = false,
                    exclusiveRawItems = true,
                )

            @JvmSynthetic
            internal fun trusted(
                items: MutableMap<CborDataItem, CborDataItem>,
                tag: CborTag?,
                cbor: Any?,
                chunked: Boolean,
                rawEntryPairs: MutableList<Pair<CborDataItem, CborDataItem>>? = null,
                preserveEntryOrder: Boolean = false,
            ): CborMap =
                CborMap(
                    rawItems = items,
                    items = InvalidatingMutableMap(items),
                    tag = tag,
                    rawSlice = cbor,
                    chunked = chunked,
                    chunkWriterFlow = emptyFlow(),
                    trustedSlice = true,
                    rawEntryPairs = rawEntryPairs,
                    preserveEntryOrder = preserveEntryOrder,
                    exclusiveRawItems = true,
                )

            @JvmSynthetic
            internal fun trustedSmallUnmodifiable(
                kvs: Array<CborDataItem>,
                tag: CborTag?,
                cbor: Any?,
                chunked: Boolean,
                rawEntryPairs: List<Pair<CborDataItem, CborDataItem>>? = null,
                preserveEntryOrder: Boolean = false,
            ): CborMap {
                @Suppress("UNCHECKED_CAST")
                val unmod: MutableMap<CborDataItem, CborDataItem> =
                    if (kvs.isEmpty()) {
                        java.util.Collections.emptyMap<CborDataItem, CborDataItem>() as MutableMap<CborDataItem, CborDataItem>
                    } else {
                        SmallUnmodifiableCborMap(kvs) as MutableMap<CborDataItem, CborDataItem>
                    }

                @Suppress("UNCHECKED_CAST")
                val unmodPairs =
                    rawEntryPairs?.let {
                        java.util.Collections.unmodifiableList(it) as MutableList<Pair<CborDataItem, CborDataItem>>
                    }
                return CborMap(
                    rawItems = unmod,
                    items = unmod,
                    tag = tag,
                    rawSlice = cbor,
                    chunked = chunked,
                    chunkWriterFlow = emptyFlow(),
                    trustedSlice = true,
                    rawEntryPairs = unmodPairs,
                    preserveEntryOrder = preserveEntryOrder,
                    unmodifiable = true,
                )
            }

            @JvmSynthetic
            internal fun trustedUnmodifiable(
                items: Map<CborDataItem, CborDataItem>,
                tag: CborTag?,
                cbor: Any?,
                chunked: Boolean,
                rawEntryPairs: List<Pair<CborDataItem, CborDataItem>>? = null,
                preserveEntryOrder: Boolean = false,
                alreadyUnmodifiable: Boolean = false,
            ): CborMap {
                if (!alreadyUnmodifiable && items.size <= 8) {
                    if (items.isEmpty()) {
                        return trustedSmallUnmodifiable(EMPTY_DATA_ITEM_ARRAY, tag, cbor, chunked, rawEntryPairs, preserveEntryOrder)
                    }
                    val kvs = arrayOfNulls<CborDataItem>(items.size * 2)
                    var pos = 0
                    for ((k, v) in items) {
                        kvs[pos++] = k
                        kvs[pos++] = v
                    }
                    @Suppress("UNCHECKED_CAST")
                    return trustedSmallUnmodifiable(kvs as Array<CborDataItem>, tag, cbor, chunked, rawEntryPairs, preserveEntryOrder)
                }
                @Suppress("UNCHECKED_CAST")
                val unmod =
                    if (alreadyUnmodifiable) {
                        items as MutableMap<CborDataItem, CborDataItem>
                    } else {
                        java.util.Collections.unmodifiableMap(items) as MutableMap<CborDataItem, CborDataItem>
                    }

                @Suppress("UNCHECKED_CAST")
                val unmodPairs =
                    rawEntryPairs?.let {
                        java.util.Collections.unmodifiableList(it) as MutableList<Pair<CborDataItem, CborDataItem>>
                    }
                return CborMap(
                    rawItems = unmod,
                    items = unmod,
                    tag = tag,
                    rawSlice = cbor,
                    chunked = chunked,
                    chunkWriterFlow = emptyFlow(),
                    trustedSlice = true,
                    rawEntryPairs = unmodPairs,
                    preserveEntryOrder = preserveEntryOrder,
                    unmodifiable = true,
                )
            }
        }
    }

@JvmSynthetic
internal val EMPTY_DATA_ITEM_ARRAY: Array<CborDataItem> = emptyArray()

internal class SmallUnmodifiableCborMap(
    @get:JvmSynthetic
    internal val kvs: Array<CborDataItem>,
) : java.util.AbstractMap<CborDataItem, CborDataItem>() {
    override val size: Int
        get() = kvs.size ushr 1

    override fun isEmpty(): Boolean = kvs.isEmpty()

    override fun containsKey(key: CborDataItem): Boolean {
        var i = 0
        while (i < kvs.size) {
            if (kvs[i] == key) return true
            i += 2
        }
        return false
    }

    override fun get(key: CborDataItem): CborDataItem? {
        var i = 0
        while (i < kvs.size) {
            if (kvs[i] == key) return kvs[i + 1]
            i += 2
        }
        return null
    }

    override val entries: MutableSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>
        get() =
            object : java.util.AbstractSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>() {
                override val size: Int
                    get() = kvs.size ushr 1

                override fun iterator(): MutableIterator<MutableMap.MutableEntry<CborDataItem, CborDataItem>> =
                    object : MutableIterator<MutableMap.MutableEntry<CborDataItem, CborDataItem>> {
                        private var cursor = 0

                        override fun hasNext(): Boolean = cursor < kvs.size

                        override fun next(): MutableMap.MutableEntry<CborDataItem, CborDataItem> {
                            if (cursor >= kvs.size) throw NoSuchElementException()
                            val k = kvs[cursor]
                            val v = kvs[cursor + 1]
                            cursor += 2
                            @Suppress("UNCHECKED_CAST")
                            return SimpleImmutableEntry(k, v) as MutableMap.MutableEntry<CborDataItem, CborDataItem>
                        }

                        override fun remove(): Nothing = throw UnsupportedOperationException("CborMap is unmodifiable")
                    }
            }
}

@JvmSynthetic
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

@JvmSynthetic
internal fun extractNullableBoolean(item: CborDataItem): Boolean? = (item as? CborSimpleValue)?.booleanValueOrNull

@JvmSynthetic
internal fun extractStrictInteger(
    item: CborDataItem,
    location: String,
): CborInteger =
    item as? CborInteger
        ?: throw CborException("Expected CborInteger at $location, got ${item.majorType} ($item)")

@JvmSynthetic
internal fun extractStrictBigInteger(
    item: CborDataItem,
    location: String,
): BigInteger =
    when {
        item is CborInteger ->
            if (CborBignum.hasBignumTag(item.tag)) {
                throw CborException("Bignum tag 2 or 3 requires a byte string payload at $location, got $item")
            } else {
                item.value
            }
        CborBignum.isBignum(item) -> CborBignum.decode(item, ignoreOuterTags = true)
        else -> throw CborException("Expected CBOR integer or Tag 2/3 bignum at $location, got ${item.majorType} ($item)")
    }

@JvmSynthetic
internal fun extractNullableBigInteger(item: CborDataItem): BigInteger? =
    when {
        item is CborInteger -> if (CborBignum.hasBignumTag(item.tag)) null else item.value
        CborBignum.isBignum(item) -> CborBignum.decodeOrNull(item, ignoreOuterTags = true)
        else -> null
    }

@JvmSynthetic
internal fun extractStrictFloat(
    item: CborDataItem,
    location: String,
): CborFloat =
    item as? CborFloat
        ?: throw CborException("Expected CborFloat at $location, got ${item.majorType} ($item)")

@JvmSynthetic
internal fun extractStrictString(
    item: CborDataItem,
    location: String,
): String =
    (
        item as? CborTextString
            ?: throw CborException("Expected CborTextString at $location, got ${item.majorType} ($item)")
    ).value

@JvmSynthetic
internal fun extractStrictBytes(
    item: CborDataItem,
    location: String,
): ByteArray =
    (
        item as? CborByteString
            ?: throw CborException("Expected CborByteString at $location, got ${item.majorType} ($item)")
    ).toByteArray()

@JvmSynthetic
internal fun extractStrictArray(
    item: CborDataItem,
    location: String,
): CborArray =
    item as? CborArray
        ?: throw CborException("Expected CborArray at $location, got ${item.majorType} ($item)")

@JvmSynthetic
internal fun extractStrictMap(
    item: CborDataItem,
    location: String,
): CborMap =
    item as? CborMap
        ?: throw CborException("Expected CborMap at $location, got ${item.majorType} ($item)")
