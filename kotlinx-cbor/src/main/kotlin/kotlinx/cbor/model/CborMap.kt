package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment
import java.math.BigInteger

internal const val PLAIN_KEYS_BASIC: Int = 1
internal const val PLAIN_KEYS_NORMALIZED: Int = 2

private val DEFAULT_ITEMS_SENTINEL: MutableMap<CborDataItem, CborDataItem> =
    java.util.Collections.emptyMap()

private class MapAux(
    cachedParents: Any? = null,
    var rawEntryPairs: MutableList<Pair<CborDataItem, CborDataItem>>? = null,
    var chunkWriterFlow: Flow<Pair<CborDataItem, CborDataItem>>? = null,
) : ContainerAux(cachedParents = cachedParents)

/**
 * Mutable CBOR map with order-independent semantic equality. Parsed wire slices are retained
 * on untouched maps and subtrees, and invalidated across the mutated map and its enclosing
 * ancestors whenever entries are modified.
 */
public class CborMap
    private constructor(
        // Either Array<CborDataItem> (flat [k0, v0, k1, v1, ...] for empty/small maps) or MutableMap<CborDataItem, CborDataItem>.
        private var rawStorage: Any,
        tag: CborTag?,
        rawSlice: Any?,
        rawWireOffset: Int,
        rawWireLength: Int,
        chunked: Boolean,
        chunkWriterFlow: Flow<Pair<CborDataItem, CborDataItem>>?,
        trustedSlice: Boolean,
        rawEntryPairs: MutableList<Pair<CborDataItem, CborDataItem>>? = null,
        preserveEntryOrder: Boolean = false,
        exclusiveRawItems: Boolean = false,
        unmodifiable: Boolean = false,
        skipRegisterCachedSubtree: Boolean = false,
    ) : CborDataItem(CborMajorType.MAP, tag, rawSlice), MutableMap<CborDataItem, CborDataItem> {
        private var rawWire: Any? = sanitizeRawWire(rawSlice)
        private var wireOffset: Int = rawWireOffset
        private var wireLength: Int = rawWireLength
        private var parentState: Any? = null

        @get:JvmSynthetic
        override val hasRawWire: Boolean
            get() = rawWire != null

        @JvmSynthetic
        override fun isMultiSlabRawWire(): Boolean = rawWire is MultiSlabSlice

        @JvmSynthetic
        override fun rawWireOrNull(): Any? = rawWire

        @JvmSynthetic
        override fun rawWireOffset(): Int = wireOffset

        @JvmSynthetic
        override fun rawWireLength(): Int = wireLength

        @JvmSynthetic
        override fun rawByteSizeOrNull(): Long? = compactWireByteSizeOrNull(rawWire, wireLength)

        @JvmSynthetic
        override fun rawFirstByteOrNull(): Byte? = compactWireFirstByteOrNull(rawWire, wireOffset, wireLength)

        @get:JvmSynthetic
        override val cbor: MemorySegment?
            get() =
                when (val w = rawWire) {
                    is MultiSlabSlice ->
                        w.coalesce().also { coalesced ->
                            if (rawWire === w) {
                                rawWire = coalesced
                                wireOffset = 0
                                wireLength = -1
                            }
                        }
                    else -> compactWireToSegment(w, wireOffset, wireLength)
                }

        @JvmSynthetic
        override fun clearRawWire() {
            rawWire = null
            wireOffset = 0
            wireLength = -1
        }

        @JvmSynthetic
        override fun writeRawWireToByteArray(
            dst: ByteArray,
            startPos: Int,
        ): Int = writeCompactWireToByteArray(rawWire, wireOffset, wireLength, dst, startPos)

        @JvmSynthetic
        override fun writeRawWireToSegment(
            dst: MemorySegment,
            startPos: Long,
        ): Long = writeCompactWireToSegment(rawWire, wireOffset, wireLength, dst, startPos)

        public val chunked: Boolean
            get() = (flags and FLAG_CHUNKED) != 0

        public val preserveEntryOrder: Boolean
            get() = (flags and FLAG_SUBCLASS_EXTRA) != 0

        @get:JvmSynthetic
        internal val isUnmodifiable: Boolean
            get() = (flags and FLAG_UNMODIFIABLE) != 0

        @get:JvmSynthetic
        internal val exclusiveRawItems: Boolean
            get() = (flags and FLAG_EXCLUSIVE_RAW_ITEMS) != 0

        @Volatile
        private var plainKeyCacheState: Int = 0

        @JvmSynthetic
        internal fun hasVerifiedPlainKeys(
            normalizeBignums: Boolean,
            canonicalizeNaN: Boolean,
        ): Boolean {
            if (!exclusiveRawItems) return false
            val requiredBit = if (normalizeBignums || canonicalizeNaN) PLAIN_KEYS_NORMALIZED else PLAIN_KEYS_BASIC
            return (plainKeyCacheState and requiredBit) != 0
        }

        @JvmSynthetic
        internal fun markPlainKeysVerified(mask: Int) {
            if (exclusiveRawItems) {
                plainKeyCacheState = plainKeyCacheState or mask
            }
        }

        @JvmSynthetic
        internal fun clearPlainKeyCache() {
            if (plainKeyCacheState != 0) {
                plainKeyCacheState = 0
            }
        }

        private var updatingRawPairs: Boolean
            get() = (flags and FLAG_UPDATING_RAW_PAIRS) != 0
            set(value) {
                flags = if (value) flags or FLAG_UPDATING_RAW_PAIRS else flags and FLAG_UPDATING_RAW_PAIRS.inv()
            }

        private var flowCollected: Boolean
            get() = (flags and FLAG_FLOW_COLLECTED) != 0
            set(value) {
                flags = if (value) flags or FLAG_FLOW_COLLECTED else flags and FLAG_FLOW_COLLECTED.inv()
            }

        @JvmOverloads
        public constructor(
            items: MutableMap<CborDataItem, CborDataItem> = DEFAULT_ITEMS_SENTINEL,
            tag: CborTag? = null,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<Pair<CborDataItem, CborDataItem>>? = null,
            preserveEntryOrder: Boolean = false,
        ) : this(
            if (items === DEFAULT_ITEMS_SENTINEL) LinkedHashMap() else items,
            tag,
            null,
            0,
            -1,
            chunked,
            if (chunkWriterFlow == null || chunkWriterFlow === emptyFlow<Pair<CborDataItem, CborDataItem>>()) null else chunkWriterFlow,
            trustedSlice = false,
            rawEntryPairs = null,
            preserveEntryOrder = preserveEntryOrder,
            exclusiveRawItems = items === DEFAULT_ITEMS_SENTINEL,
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
            var f = flags
            if (chunked) f = f or FLAG_CHUNKED
            if (preserveEntryOrder) f = f or FLAG_SUBCLASS_EXTRA
            if (unmodifiable) f = f or FLAG_UNMODIFIABLE
            if (exclusiveRawItems) f = f or FLAG_EXCLUSIVE_RAW_ITEMS
            flags = f
            if (rawEntryPairs != null || chunkWriterFlow != null) {
                parentState = MapAux(rawEntryPairs = rawEntryPairs, chunkWriterFlow = chunkWriterFlow)
            }
            if (!trustedSlice) {
                val initialSlice = cbor
                if (initialSlice != null) {
                    validateContainerSlice(initialSlice, CborMajorType.MAP, chunked, "CborMap")
                }
            }
            if (!unmodifiable && hasRawWire && !skipRegisterCachedSubtree) {
                registerCachedSubtree()
            }
        }

        @JvmSynthetic
        override fun parentStateOrNull(): Any? = parentState

        @JvmSynthetic
        override fun setParentState(state: Any?) {
            parentState = state
        }

        @JvmSynthetic
        override fun ensureContainerAux(): ContainerAux {
            val existing = parentState
            if (existing is MapAux) return existing
            val aux = MapAux(cachedParents = existing)
            parentState = aux
            return aux
        }

        private fun ensureMapAux(): MapAux = ensureContainerAux() as MapAux

        private fun chunkWriterFlowOrNull(): Flow<Pair<CborDataItem, CborDataItem>>? =
            (parentState as? MapAux)?.chunkWriterFlow

        private fun rawEntryPairsOrNull(): MutableList<Pair<CborDataItem, CborDataItem>>? =
            (parentState as? MapAux)?.rawEntryPairs

        private fun setRawEntryPairs(pairs: MutableList<Pair<CborDataItem, CborDataItem>>?) {
            if (pairs == null) {
                (parentState as? MapAux)?.rawEntryPairs = null
            } else {
                ensureMapAux().rawEntryPairs = pairs
            }
        }

        @Suppress("UNCHECKED_CAST")
        @JvmSynthetic
        internal fun flatKvsOrNull(): Array<CborDataItem>? = rawStorage as? Array<CborDataItem>

        @Suppress("UNCHECKED_CAST")
        @JvmSynthetic
        internal fun mapStorageOrNull(): MutableMap<CborDataItem, CborDataItem>? =
            rawStorage as? MutableMap<CborDataItem, CborDataItem>

        @Suppress("UNCHECKED_CAST")
        private fun promoteToMutableMap(): MutableMap<CborDataItem, CborDataItem> {
            val s = rawStorage
            if (s is MutableMap<*, *>) return s as MutableMap<CborDataItem, CborDataItem>
            val kvs = s as Array<CborDataItem>
            val entryCount = kvs.size ushr 1
            val map = LinkedHashMap<CborDataItem, CborDataItem>(maxOf(8, entryCount * 2))
            var i = 0
            while (i < kvs.size) {
                map[kvs[i]] = kvs[i + 1]
                i += 2
            }
            val result: MutableMap<CborDataItem, CborDataItem> =
                if (isUnmodifiable) {
                    java.util.Collections.unmodifiableMap(map) as MutableMap<CborDataItem, CborDataItem>
                } else {
                    map
                }
            rawStorage = result
            return result
        }

        @get:JvmSynthetic
        internal val rawItems: MutableMap<CborDataItem, CborDataItem>
            get() = promoteToMutableMap()

        private fun rawSize(): Int =
            when (val s = rawStorage) {
                is Array<*> -> s.size ushr 1
                else -> (s as Map<*, *>).size
            }

        private fun ensureFlowMaterialized() {
            if ((flags and (FLAG_CHUNKED or FLAG_FLOW_COLLECTED)) == FLAG_CHUNKED && !hasRawWire) {
                materializeFlowSlow()
            }
        }

        private fun materializeFlowSlow() {
            if (rawSize() == 0) {
                val flow = chunkWriterFlowOrNull()
                if (flow != null) {
                    val map = promoteToMutableMap()
                    runBlocking { flow.collect { (k, v) -> map[k] = v } }
                }
                flowCollected = true
            }
        }

        @JvmSynthetic
        internal fun onMapMutate() {
            clearPlainKeyCache()
            if (!updatingRawPairs) {
                setRawEntryPairs(null)
            }
            invalidateCbor()
        }

        /**
         * Ordered key-value pairs in this map, preserving duplicate keys and exact wire/insertion order
         * when decoded with [kotlinx.cbor.DuplicateMapKeyPolicy.KEEP_ALL] or built via [fromEntries].
         */
        public val entryPairs: List<Pair<CborDataItem, CborDataItem>>
            get() {
                val pairs = rawEntryPairsOrNull()
                if (pairs != null) return pairs.toList()
                ensureFlowMaterialized()
                val kvs = flatKvsOrNull()
                if (kvs != null) {
                    val out = ArrayList<Pair<CborDataItem, CborDataItem>>(kvs.size ushr 1)
                    var i = 0
                    while (i < kvs.size) {
                        out.add(kvs[i] to kvs[i + 1])
                        i += 2
                    }
                    return out
                }
                return mapStorageOrNull()!!.entries.map { it.key to it.value }
            }

        @JvmSynthetic
        internal fun internalEntryPairs(): List<Pair<CborDataItem, CborDataItem>>? = rawEntryPairsOrNull()

        override val additionalInfo: AdditionalInfo
            get() {
                if (chunked) return AdditionalInfo.INDEFINITE
                val count = rawEntryPairsOrNull()?.size ?: rawSize()
                return AdditionalInfo.ofLength(count.toULong())
            }

        @JvmSynthetic
        override fun encodedSize(): ULong =
            encodedItemSize {
                val pairs = rawEntryPairsOrNull()
                val entriesBytes =
                    if (pairs != null) {
                        var sum = 0uL
                        for (i in 0 until pairs.size) {
                            val (key, value) = pairs[i]
                            sum += key.encodedSize() + value.encodedSize()
                        }
                        sum
                    } else {
                        ensureFlowMaterialized()
                        val kvs = flatKvsOrNull()
                        if (kvs != null) {
                            var sum = 0uL
                            var i = 0
                            while (i < kvs.size) {
                                sum += kvs[i].encodedSize() + kvs[i + 1].encodedSize()
                                i += 2
                            }
                            sum
                        } else {
                            var sum = 0uL
                            for ((key, value) in mapStorageOrNull()!!) {
                                sum += key.encodedSize() + value.encodedSize()
                            }
                            sum
                        }
                    }
                additionalInfo.headerSize(onIndefinite = { 2uL }) + entriesBytes
            }

        @Throws(CborException::class)
        override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
            encodeItem(buffer) { buf ->
                val pairs = rawEntryPairsOrNull()
                if (chunked) {
                    writeIndefinite(buf) {
                        val flow = chunkWriterFlowOrNull()
                        when {
                            pairs != null -> {
                                for ((key, value) in pairs) {
                                    encodeChild(buf, key)
                                    encodeChild(buf, value)
                                }
                            }
                            rawSize() == 0 && !flowCollected && flow != null -> {
                                flow.collect { (k, v) ->
                                    encodeChild(buf, k)
                                    encodeChild(buf, v)
                                }
                            }
                            else -> {
                                val kvs = flatKvsOrNull()
                                if (kvs != null) {
                                    var i = 0
                                    while (i < kvs.size) {
                                        encodeChild(buf, kvs[i])
                                        encodeChild(buf, kvs[i + 1])
                                        i += 2
                                    }
                                } else {
                                    for ((k, v) in mapStorageOrNull()!!) {
                                        encodeChild(buf, k)
                                        encodeChild(buf, v)
                                    }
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
                    val kvs = flatKvsOrNull()
                    if (kvs != null) {
                        writeDefiniteHeader(buf, (kvs.size ushr 1).toULong())
                        var i = 0
                        while (i < kvs.size) {
                            encodeChild(buf, kvs[i])
                            encodeChild(buf, kvs[i + 1])
                            i += 2
                        }
                    } else {
                        val map = mapStorageOrNull()!!
                        writeDefiniteHeader(buf, map.size.toULong())
                        for ((key, value) in map) {
                            encodeChild(buf, key)
                            encodeChild(buf, value)
                        }
                    }
                }
            }

        @JvmSynthetic
        internal fun streamingFlowOrNull(): Flow<Pair<CborDataItem, CborDataItem>>? =
            if (
                (flags and (FLAG_CHUNKED or FLAG_FLOW_COLLECTED)) == FLAG_CHUNKED &&
                !hasRawWire &&
                rawEntryPairsOrNull() == null &&
                rawSize() == 0
            ) {
                chunkWriterFlowOrNull()
            } else {
                null
            }

        @JvmSynthetic
        internal fun copyWithTag(newTag: CborTag?): CborMap {
            val slice = rawWire
            val pairs = rawEntryPairsOrNull()
            val flow = chunkWriterFlowOrNull()
            if (isUnmodifiable) {
                return CborMap(
                    rawStorage = rawStorage,
                    tag = newTag,
                    rawSlice = slice,
                    rawWireOffset = wireOffset,
                    rawWireLength = wireLength,
                    chunked = chunked,
                    chunkWriterFlow = flow,
                    trustedSlice = slice != null,
                    rawEntryPairs = pairs,
                    preserveEntryOrder = preserveEntryOrder,
                    unmodifiable = true,
                ).also { copy ->
                    copy.flowCollected = flowCollected
                    registerSharedSlicePeer(copy)
                }
            }
            // Share the same MutableMap so structural mutations on either copy stay in sync.
            flags = flags and FLAG_EXCLUSIVE_RAW_ITEMS.inv()
            clearPlainKeyCache()
            val sharedMap = promoteToMutableMap()
            return CborMap(
                rawStorage = sharedMap,
                tag = newTag,
                rawSlice = slice,
                rawWireOffset = wireOffset,
                rawWireLength = wireLength,
                chunked = chunked,
                chunkWriterFlow = flow,
                trustedSlice = slice != null,
                rawEntryPairs = pairs?.toMutableList(),
                preserveEntryOrder = preserveEntryOrder,
            ).also { copy ->
                copy.flowCollected = flowCollected
                registerSharedSlicePeer(copy)
            }
        }

        // --- Direct MutableMap<CborDataItem, CborDataItem> implementation ---

        override val size: Int
            get() = rawSize()

        override fun isEmpty(): Boolean = rawSize() == 0

        override fun get(key: CborDataItem): CborDataItem? {
            val kvs = flatKvsOrNull()
            if (kvs != null) {
                var i = 0
                while (i < kvs.size) {
                    if (kvs[i] == key) return kvs[i + 1]
                    i += 2
                }
                return null
            }
            return mapStorageOrNull()!![key]
        }

        override fun containsKey(key: CborDataItem): Boolean {
            val kvs = flatKvsOrNull()
            if (kvs != null) {
                var i = 0
                while (i < kvs.size) {
                    if (kvs[i] == key) return true
                    i += 2
                }
                return false
            }
            return mapStorageOrNull()!!.containsKey(key)
        }

        override fun containsValue(value: CborDataItem): Boolean {
            val kvs = flatKvsOrNull()
            if (kvs != null) {
                var i = 1
                while (i < kvs.size) {
                    if (kvs[i] == value) return true
                    i += 2
                }
                return false
            }
            return mapStorageOrNull()!!.containsValue(value)
        }

        override fun put(
            key: CborDataItem,
            value: CborDataItem,
        ): CborDataItem? {
            if (isUnmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
            updatingRawPairs = true
            return try {
                ensureFlowMaterialized()
                val kvs = flatKvsOrNull()
                val prev: CborDataItem?
                if (kvs != null) {
                    var foundIdx = -1
                    var i = 0
                    while (i < kvs.size) {
                        if (kvs[i] == key) {
                            foundIdx = i
                            break
                        }
                        i += 2
                    }
                    if (foundIdx >= 0) {
                        prev = kvs[foundIdx + 1]
                        kvs[foundIdx + 1] = value
                    } else {
                        prev = promoteToMutableMap().put(key, value)
                    }
                } else {
                    prev = mapStorageOrNull()!!.put(key, value)
                }
                onMapMutate()
                val pairs = rawEntryPairsOrNull()
                if (pairs != null) {
                    pairs.removeAll { it.first == key }
                    pairs.add(key to value)
                    if (pairs.size == rawSize()) setRawEntryPairs(null)
                }
                prev
            } finally {
                updatingRawPairs = false
            }
        }

        override fun remove(key: CborDataItem): CborDataItem? {
            if (isUnmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
            updatingRawPairs = true
            return try {
                ensureFlowMaterialized()
                val kvs = flatKvsOrNull()
                val prev: CborDataItem?
                var changed = false
                if (kvs != null) {
                    var foundIdx = -1
                    var i = 0
                    while (i < kvs.size) {
                        if (kvs[i] == key) {
                            foundIdx = i
                            break
                        }
                        i += 2
                    }
                    if (foundIdx < 0) {
                        prev = null
                    } else {
                        prev = kvs[foundIdx + 1]
                        changed = true
                        if (kvs.size == 2) {
                            rawStorage = EMPTY_DATA_ITEM_ARRAY
                        } else {
                            @Suppress("UNCHECKED_CAST")
                            val next = arrayOfNulls<CborDataItem>(kvs.size - 2) as Array<CborDataItem>
                            if (foundIdx > 0) System.arraycopy(kvs, 0, next, 0, foundIdx)
                            val tailLen = kvs.size - foundIdx - 2
                            if (tailLen > 0) System.arraycopy(kvs, foundIdx + 2, next, foundIdx, tailLen)
                            rawStorage = next
                        }
                    }
                } else {
                    val map = mapStorageOrNull()!!
                    val sizeBefore = map.size
                    prev = map.remove(key)
                    changed = prev != null || map.size != sizeBefore
                }
                if (changed) {
                    onMapMutate()
                }
                val pairs = rawEntryPairsOrNull()
                if (pairs != null) {
                    pairs.removeAll { it.first == key }
                    if (pairs.size == rawSize()) setRawEntryPairs(null)
                }
                prev
            } finally {
                updatingRawPairs = false
            }
        }

        override fun putAll(from: Map<out CborDataItem, CborDataItem>) {
            if (isUnmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
            for ((k, v) in from) {
                put(k, v)
            }
        }

        override fun clear() {
            if (isUnmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
            updatingRawPairs = true
            try {
                if (rawStorage is Array<*>) {
                    rawStorage = EMPTY_DATA_ITEM_ARRAY
                } else {
                    mapStorageOrNull()!!.clear()
                }
                setRawEntryPairs(null)
                onMapMutate()
            } finally {
                updatingRawPairs = false
            }
        }

        override val keys: MutableSet<CborDataItem>
            get() {
                if (rawStorage is Array<*>) {
                    return FlatMapKeySet(this)
                }
                val map = mapStorageOrNull()!!
                if (isUnmodifiable) {
                    @Suppress("UNCHECKED_CAST")
                    return java.util.Collections.unmodifiableSet(map.keys) as MutableSet<CborDataItem>
                }
                return InvalidatingMutableSet(map.keys, ::onMapMutate)
            }

        override val values: MutableCollection<CborDataItem>
            get() {
                if (rawStorage is Array<*>) {
                    return FlatMapValues(this)
                }
                val map = mapStorageOrNull()!!
                if (isUnmodifiable) {
                    @Suppress("UNCHECKED_CAST")
                    return java.util.Collections.unmodifiableCollection(map.values) as MutableCollection<CborDataItem>
                }
                return InvalidatingMutableCollection(map.values, ::onMapMutate)
            }

        override val entries: MutableSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>
            get() {
                if (rawStorage is Array<*>) {
                    return FlatMapEntrySet(this)
                }
                val map = mapStorageOrNull()!!
                if (isUnmodifiable) {
                    @Suppress("UNCHECKED_CAST")
                    return java.util.Collections.unmodifiableSet(map.entries)
                        as MutableSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>
                }
                return InvalidatingEntrySet(map.entries, ::onMapMutate)
            }

        @JvmSynthetic
        internal fun semanticItems(): Map<CborDataItem, CborDataItem> {
            ensureFlowMaterialized()
            return this
        }

        @JvmSynthetic
        internal fun readOnlyItems(): Map<CborDataItem, CborDataItem> {
            ensureFlowMaterialized()
            return this
        }

        @JvmSynthetic
        internal fun ensureMaterializedForRead() {
            ensureFlowMaterialized()
        }

        @JvmSynthetic
        internal fun materializeStreamingPairsForEncoding(): List<Pair<CborDataItem, CborDataItem>>? {
            val flow = streamingFlowOrNull() ?: return internalEntryPairs()
            val pairs = ArrayList<Pair<CborDataItem, CborDataItem>>()
            val map = promoteToMutableMap()
            runBlocking {
                flow.collect { pair ->
                    pairs.add(pair)
                    map[pair.first] = pair.second
                }
            }
            flowCollected = true
            if (pairs.size != map.size) {
                setRawEntryPairs(pairs)
                return pairs
            }
            return null
        }

        private fun getMaterialized(key: CborDataItem): CborDataItem? {
            ensureFlowMaterialized()
            return this[key]
        }

        // --- String and Long key lookup, membership, removal, and mutation overloads ---

        public operator fun get(key: String): CborDataItem? = getMaterialized(CborTextString(key))

        public operator fun get(key: Long): CborDataItem? = getMaterialized(CborInteger(key))

        public fun containsKey(key: String): Boolean {
            ensureFlowMaterialized()
            return containsKey(CborTextString(key))
        }

        public fun containsKey(key: Long): Boolean {
            ensureFlowMaterialized()
            return containsKey(CborInteger(key))
        }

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
            getMaterialized(key) ?: throw CborException("Missing required CBOR map key $key")

        @Throws(CborException::class)
        public fun getBoolean(key: CborDataItem): Boolean = extractStrictBoolean(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getBoolean(key: String): Boolean = getBoolean(CborTextString(key))

        @Throws(CborException::class)
        public fun getBoolean(key: Long): Boolean = getBoolean(CborInteger(key))

        public fun getBooleanOrNull(key: CborDataItem): Boolean? = this[key]?.let(::extractNullableBoolean)

        public fun getBooleanOrNull(key: String): Boolean? = getBooleanOrNull(CborTextString(key))

        public fun getBooleanOrNull(key: Long): Boolean? = getBooleanOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getByte(key: CborDataItem): Byte = extractStrictInteger(requireEntry(key), "key $key").byteValueExact()

        @Throws(CborException::class)
        public fun getByte(key: String): Byte = getByte(CborTextString(key))

        @Throws(CborException::class)
        public fun getByte(key: Long): Byte = getByte(CborInteger(key))

        public fun getByteOrNull(key: CborDataItem): Byte? = (this[key] as? CborInteger)?.byteValueOrNull()

        public fun getByteOrNull(key: String): Byte? = getByteOrNull(CborTextString(key))

        public fun getByteOrNull(key: Long): Byte? = getByteOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getShort(key: CborDataItem): Short = extractStrictInteger(requireEntry(key), "key $key").shortValueExact()

        @Throws(CborException::class)
        public fun getShort(key: String): Short = getShort(CborTextString(key))

        @Throws(CborException::class)
        public fun getShort(key: Long): Short = getShort(CborInteger(key))

        public fun getShortOrNull(key: CborDataItem): Short? = (this[key] as? CborInteger)?.shortValueOrNull()

        public fun getShortOrNull(key: String): Short? = getShortOrNull(CborTextString(key))

        public fun getShortOrNull(key: Long): Short? = getShortOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getInt(key: CborDataItem): Int = extractStrictInteger(requireEntry(key), "key $key").intValueExact()

        @Throws(CborException::class)
        public fun getInt(key: String): Int = getInt(CborTextString(key))

        @Throws(CborException::class)
        public fun getInt(key: Long): Int = getInt(CborInteger(key))

        public fun getIntOrNull(key: CborDataItem): Int? = (this[key] as? CborInteger)?.intValueOrNull()

        public fun getIntOrNull(key: String): Int? = getIntOrNull(CborTextString(key))

        public fun getIntOrNull(key: Long): Int? = getIntOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getLong(key: CborDataItem): Long = extractStrictInteger(requireEntry(key), "key $key").longValueExact()

        @Throws(CborException::class)
        public fun getLong(key: String): Long = getLong(CborTextString(key))

        @Throws(CborException::class)
        public fun getLong(key: Long): Long = getLong(CborInteger(key))

        public fun getLongOrNull(key: CborDataItem): Long? = (this[key] as? CborInteger)?.longValueOrNull()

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
        public fun getUByteOrNull(key: CborDataItem): UByte? = (this[key] as? CborInteger)?.ubyteValueOrNull()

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
        public fun getUShortOrNull(key: CborDataItem): UShort? = (this[key] as? CborInteger)?.ushortValueOrNull()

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
        public fun getUIntOrNull(key: CborDataItem): UInt? = (this[key] as? CborInteger)?.uintValueOrNull()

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
        public fun getULongOrNull(key: CborDataItem): ULong? = (this[key] as? CborInteger)?.ulongValueOrNull()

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

        public fun getBigIntegerOrNull(key: CborDataItem): BigInteger? = this[key]?.let(::extractNullableBigInteger)

        public fun getBigIntegerOrNull(key: String): BigInteger? = getBigIntegerOrNull(CborTextString(key))

        public fun getBigIntegerOrNull(key: Long): BigInteger? = getBigIntegerOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getFloat(key: CborDataItem): Float = extractStrictFloat(requireEntry(key), "key $key").floatValue

        @Throws(CborException::class)
        public fun getFloat(key: String): Float = getFloat(CborTextString(key))

        @Throws(CborException::class)
        public fun getFloat(key: Long): Float = getFloat(CborInteger(key))

        public fun getFloatOrNull(key: CborDataItem): Float? = (this[key] as? CborFloat)?.floatValue

        public fun getFloatOrNull(key: String): Float? = getFloatOrNull(CborTextString(key))

        public fun getFloatOrNull(key: Long): Float? = getFloatOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getDouble(key: CborDataItem): Double = extractStrictFloat(requireEntry(key), "key $key").doubleValue

        @Throws(CborException::class)
        public fun getDouble(key: String): Double = getDouble(CborTextString(key))

        @Throws(CborException::class)
        public fun getDouble(key: Long): Double = getDouble(CborInteger(key))

        public fun getDoubleOrNull(key: CborDataItem): Double? = (this[key] as? CborFloat)?.doubleValue

        public fun getDoubleOrNull(key: String): Double? = getDoubleOrNull(CborTextString(key))

        public fun getDoubleOrNull(key: Long): Double? = getDoubleOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getString(key: CborDataItem): String = extractStrictString(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getString(key: String): String = getString(CborTextString(key))

        @Throws(CborException::class)
        public fun getString(key: Long): String = getString(CborInteger(key))

        @Throws(CborException::class)
        public fun getStringOrNull(key: CborDataItem): String? = (this[key] as? CborTextString)?.value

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
        public fun getBytesOrNull(key: CborDataItem): ByteArray? = (this[key] as? CborByteString)?.toByteArray()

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

        public fun getArrayOrNull(key: CborDataItem): CborArray? = this[key] as? CborArray

        public fun getArrayOrNull(key: String): CborArray? = getArrayOrNull(CborTextString(key))

        public fun getArrayOrNull(key: Long): CborArray? = getArrayOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getMap(key: CborDataItem): CborMap = extractStrictMap(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getMap(key: String): CborMap = getMap(CborTextString(key))

        @Throws(CborException::class)
        public fun getMap(key: Long): CborMap = getMap(CborInteger(key))

        public fun getMapOrNull(key: CborDataItem): CborMap? = this[key] as? CborMap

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
                    rawStorage = linked,
                    tag = tag,
                    rawSlice = null,
                    rawWireOffset = 0,
                    rawWireLength = -1,
                    chunked = chunked,
                    chunkWriterFlow = null,
                    trustedSlice = false,
                    rawEntryPairs = preserved,
                    preserveEntryOrder = preserveEntryOrder,
                    exclusiveRawItems = true,
                )
            }

            @JvmSynthetic
            internal fun owned(
                items: MutableMap<CborDataItem, CborDataItem>,
                tag: CborTag? = null,
                chunked: Boolean = false,
            ): CborMap =
                CborMap(
                    rawStorage = items,
                    tag = tag,
                    rawSlice = null,
                    rawWireOffset = 0,
                    rawWireLength = -1,
                    chunked = chunked,
                    chunkWriterFlow = null,
                    trustedSlice = false,
                    exclusiveRawItems = true,
                )

            @JvmSynthetic
            internal operator fun invoke(
                items: MutableMap<CborDataItem, CborDataItem> = mutableMapOf(),
                tag: CborTag? = null,
                cbor: MemorySegment?,
                chunked: Boolean = false,
                chunkWriterFlow: Flow<Pair<CborDataItem, CborDataItem>> = emptyFlow(),
            ): CborMap =
                CborMap(
                    rawStorage = items,
                    tag = tag,
                    rawSlice = cbor,
                    rawWireOffset = 0,
                    rawWireLength = -1,
                    chunked = chunked,
                    chunkWriterFlow = if (chunkWriterFlow === emptyFlow<Pair<CborDataItem, CborDataItem>>()) null else chunkWriterFlow,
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
                skipRegisterCachedSubtree: Boolean = false,
                wireOffset: Int = 0,
                wireLength: Int = -1,
            ): CborMap =
                CborMap(
                    rawStorage = items,
                    tag = tag,
                    rawSlice = cbor,
                    rawWireOffset = wireOffset,
                    rawWireLength = wireLength,
                    chunked = chunked,
                    chunkWriterFlow = null,
                    trustedSlice = true,
                    rawEntryPairs = rawEntryPairs,
                    preserveEntryOrder = preserveEntryOrder,
                    exclusiveRawItems = true,
                    skipRegisterCachedSubtree = skipRegisterCachedSubtree,
                )

            @JvmSynthetic
            internal fun trustedFlat(
                kvs: Array<CborDataItem>,
                tag: CborTag?,
                cbor: Any?,
                chunked: Boolean,
                rawEntryPairs: MutableList<Pair<CborDataItem, CborDataItem>>? = null,
                preserveEntryOrder: Boolean = false,
                unmodifiable: Boolean = false,
                skipRegisterCachedSubtree: Boolean = false,
                wireOffset: Int = 0,
                wireLength: Int = -1,
            ): CborMap {
                @Suppress("UNCHECKED_CAST")
                val finalPairs =
                    if (unmodifiable && rawEntryPairs != null) {
                        java.util.Collections.unmodifiableList(rawEntryPairs) as MutableList<Pair<CborDataItem, CborDataItem>>
                    } else {
                        rawEntryPairs
                    }
                return CborMap(
                    rawStorage = kvs,
                    tag = tag,
                    rawSlice = cbor,
                    rawWireOffset = wireOffset,
                    rawWireLength = wireLength,
                    chunked = chunked,
                    chunkWriterFlow = null,
                    trustedSlice = true,
                    rawEntryPairs = finalPairs,
                    preserveEntryOrder = preserveEntryOrder,
                    exclusiveRawItems = !unmodifiable,
                    unmodifiable = unmodifiable,
                    skipRegisterCachedSubtree = skipRegisterCachedSubtree,
                )
            }

            @JvmSynthetic
            internal fun trustedSmallUnmodifiable(
                kvs: Array<CborDataItem>,
                tag: CborTag?,
                cbor: Any?,
                chunked: Boolean,
                rawEntryPairs: List<Pair<CborDataItem, CborDataItem>>? = null,
                preserveEntryOrder: Boolean = false,
                wireOffset: Int = 0,
                wireLength: Int = -1,
            ): CborMap {
                @Suppress("UNCHECKED_CAST")
                val unmodPairs =
                    rawEntryPairs?.let {
                        java.util.Collections.unmodifiableList(it) as MutableList<Pair<CborDataItem, CborDataItem>>
                    }
                return CborMap(
                    rawStorage = kvs,
                    tag = tag,
                    rawSlice = cbor,
                    rawWireOffset = wireOffset,
                    rawWireLength = wireLength,
                    chunked = chunked,
                    chunkWriterFlow = null,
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
                wireOffset: Int = 0,
                wireLength: Int = -1,
            ): CborMap {
                if (!alreadyUnmodifiable && items.size <= 8) {
                    if (items.isEmpty()) {
                        return trustedSmallUnmodifiable(
                            EMPTY_DATA_ITEM_ARRAY,
                            tag,
                            cbor,
                            chunked,
                            rawEntryPairs,
                            preserveEntryOrder,
                            wireOffset,
                            wireLength,
                        )
                    }
                    val kvs = arrayOfNulls<CborDataItem>(items.size * 2)
                    var pos = 0
                    for ((k, v) in items) {
                        kvs[pos++] = k
                        kvs[pos++] = v
                    }
                    @Suppress("UNCHECKED_CAST")
                    return trustedSmallUnmodifiable(
                        kvs as Array<CborDataItem>,
                        tag,
                        cbor,
                        chunked,
                        rawEntryPairs,
                        preserveEntryOrder,
                        wireOffset,
                        wireLength,
                    )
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
                    rawStorage = unmod,
                    tag = tag,
                    rawSlice = cbor,
                    rawWireOffset = wireOffset,
                    rawWireLength = wireLength,
                    chunked = chunked,
                    chunkWriterFlow = null,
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

private class FlatMapKeySet(
    private val owner: CborMap,
) : AbstractMutableSet<CborDataItem>() {
    override val size: Int
        get() = owner.size

    override fun contains(element: CborDataItem): Boolean = owner.containsKey(element)

    override fun add(element: CborDataItem): Boolean = throw UnsupportedOperationException()

    override fun remove(element: CborDataItem): Boolean {
        if (owner.isUnmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
        if (!owner.containsKey(element)) return false
        owner.remove(element)
        return true
    }

    override fun clear() {
        owner.clear()
    }

    override fun iterator(): MutableIterator<CborDataItem> {
        val kvs = owner.flatKvsOrNull() ?: return owner.keys.iterator()
        return object : MutableIterator<CborDataItem> {
            private var cursor = 0
            private var lastKey: CborDataItem? = null

            override fun hasNext(): Boolean = cursor < kvs.size

            override fun next(): CborDataItem {
                if (cursor >= kvs.size) throw NoSuchElementException()
                val k = kvs[cursor]
                cursor += 2
                lastKey = k
                return k
            }

            override fun remove() {
                if (owner.isUnmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
                val k = lastKey ?: throw IllegalStateException()
                lastKey = null
                owner.remove(k)
            }
        }
    }
}

private class FlatMapValues(
    private val owner: CborMap,
) : AbstractMutableCollection<CborDataItem>() {
    override val size: Int
        get() = owner.size

    override fun contains(element: CborDataItem): Boolean = owner.containsValue(element)

    override fun add(element: CborDataItem): Boolean = throw UnsupportedOperationException()

    override fun clear() {
        owner.clear()
    }

    override fun iterator(): MutableIterator<CborDataItem> {
        val kvs = owner.flatKvsOrNull() ?: return owner.values.iterator()
        return object : MutableIterator<CborDataItem> {
            private var cursor = 0
            private var lastKey: CborDataItem? = null

            override fun hasNext(): Boolean = cursor < kvs.size

            override fun next(): CborDataItem {
                if (cursor >= kvs.size) throw NoSuchElementException()
                lastKey = kvs[cursor]
                val v = kvs[cursor + 1]
                cursor += 2
                return v
            }

            override fun remove() {
                if (owner.isUnmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
                val k = lastKey ?: throw IllegalStateException()
                lastKey = null
                owner.remove(k)
            }
        }
    }
}

private class FlatMapEntrySet(
    private val owner: CborMap,
) : AbstractMutableSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>() {
    override val size: Int
        get() = owner.size

    override fun contains(element: MutableMap.MutableEntry<CborDataItem, CborDataItem>): Boolean {
        val v = owner[element.key] ?: return false
        return v == element.value
    }

    override fun add(element: MutableMap.MutableEntry<CborDataItem, CborDataItem>): Boolean =
        throw UnsupportedOperationException()

    override fun remove(element: MutableMap.MutableEntry<CborDataItem, CborDataItem>): Boolean {
        if (owner.isUnmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
        val v = owner[element.key] ?: return false
        if (v != element.value) return false
        owner.remove(element.key)
        return true
    }

    override fun clear() {
        owner.clear()
    }

    override fun iterator(): MutableIterator<MutableMap.MutableEntry<CborDataItem, CborDataItem>> {
        val kvs = owner.flatKvsOrNull() ?: return owner.entries.iterator()
        return object : MutableIterator<MutableMap.MutableEntry<CborDataItem, CborDataItem>> {
            private var cursor = 0
            private var lastKey: CborDataItem? = null

            override fun hasNext(): Boolean = cursor < kvs.size

            override fun next(): MutableMap.MutableEntry<CborDataItem, CborDataItem> {
                if (cursor >= kvs.size) throw NoSuchElementException()
                val idx = cursor
                val k = kvs[idx]
                val v = kvs[idx + 1]
                cursor += 2
                lastKey = k
                return FlatMapEntry(owner, kvs, idx, k, v)
            }

            override fun remove() {
                if (owner.isUnmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
                val k = lastKey ?: throw IllegalStateException()
                lastKey = null
                owner.remove(k)
            }
        }
    }
}

private class FlatMapEntry(
    private val owner: CborMap,
    private val snapshotKvs: Array<CborDataItem>,
    private val keyIdx: Int,
    override val key: CborDataItem,
    private var currentValue: CborDataItem,
) : MutableMap.MutableEntry<CborDataItem, CborDataItem> {
    override val value: CborDataItem
        get() {
            val cur = owner.flatKvsOrNull()
            return if (cur === snapshotKvs && keyIdx + 1 < cur.size) cur[keyIdx + 1] else currentValue
        }

    override fun setValue(newValue: CborDataItem): CborDataItem {
        if (owner.isUnmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
        val cur = owner.flatKvsOrNull()
        val prev: CborDataItem
        if (cur === snapshotKvs && keyIdx + 1 < cur.size && cur[keyIdx] == key) {
            prev = cur[keyIdx + 1]
            cur[keyIdx + 1] = newValue
            currentValue = newValue
            owner.onMapMutate()
        } else {
            prev = owner.put(key, newValue) ?: currentValue
            currentValue = newValue
        }
        return prev
    }

    override fun equals(other: Any?): Boolean {
        if (other !is Map.Entry<*, *>) return false
        return key == other.key && value == other.value
    }

    override fun hashCode(): Int = key.hashCode() xor value.hashCode()

    override fun toString(): String = "$key=$value"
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
