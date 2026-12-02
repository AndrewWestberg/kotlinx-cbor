package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment
import java.math.BigInteger
import java.util.AbstractMap.SimpleImmutableEntry
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal const val PLAIN_KEYS_BASIC: Int = 1
internal const val PLAIN_KEYS_NORMALIZED: Int = 2

private val DEFAULT_ITEMS_SENTINEL: MutableMap<CborDataItem, CborDataItem> =
    java.util.Collections.emptyMap()

private class MapAux(
    cachedParents: Any? = null,
    var rawEntryPairs: MutableList<Pair<CborDataItem, CborDataItem>>? = null,
    var chunkWriterFlow: Flow<Pair<CborDataItem, CborDataItem>>? = null,
    var cachedHash: Int = 0,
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
        override fun rebaseRawWire(
            wire: Any?,
            offset: Int,
            length: Int,
        ) {
            rawWire = sanitizeRawWire(wire)
            wireOffset = offset
            wireLength = length
        }

        @JvmSynthetic
        internal fun rebaseHeapSlice(
            wire: ByteArray,
            offsetDelta: Int,
        ): Boolean {
            if (rawWire === wire || rawWire == null) return false
            rawWire = wire
            wireOffset += offsetDelta
            return true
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
            if (!unmodifiable) {
                (rawStorage as? CanonicalMap)?.addEnclosingWrapper(this)
                if (hasRawWire && !skipRegisterCachedSubtree) {
                    registerCachedSubtree()
                }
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

        @get:JvmSynthetic
        @set:JvmSynthetic
        internal var hasCachedHash: Boolean
            get() = (flags and FLAG_HAS_CACHED_HASH) != 0
            set(value) {
                flags = if (value) flags or FLAG_HAS_CACHED_HASH else flags and FLAG_HAS_CACHED_HASH.inv()
            }

        @get:JvmSynthetic
        @set:JvmSynthetic
        internal var cachedHash: Int
            get() = (parentState as? MapAux)?.cachedHash ?: 0
            set(value) {
                ensureMapAux().cachedHash = value
            }

        @JvmSynthetic
        internal fun clearCachedHash() {
            (parentState as? MapAux)?.cachedHash = 0
        }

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
            (rawStorage as? CanonicalMap)?.onWrapperMutated()
            invalidateCbor()
        }

        /**
         * Ordered key-value pairs in this map, preserving duplicate keys and exact wire/insertion order
         * when decoded with [technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.KEEP_ALL] or built via [fromEntries].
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

        @get:JvmSynthetic
        @set:JvmSynthetic
        internal var headerWidthIndicator: Byte = -1

        override val additionalInfo: AdditionalInfo
            get() {
                if (chunked) return AdditionalInfo.INDEFINITE
                val count = rawEntryPairsOrNull()?.size ?: rawSize()
                return AdditionalInfo.ofWidthIndicator(headerWidthIndicator.toInt(), count.toULong())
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
                    copy.headerWidthIndicator = headerWidthIndicator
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
                copy.headerWidthIndicator = headerWidthIndicator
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

        // --- String, Int, Long, UInt, ULong, Number, and unsigned Long key lookup, membership, removal, and mutation overloads ---

        public operator fun get(key: String): CborDataItem? = getMaterialized(CborTextString(key))

        public operator fun get(key: Int): CborDataItem? = getMaterialized(CborInteger(key))

        public operator fun get(key: Long): CborDataItem? = getMaterialized(CborInteger(key))

        @JvmSynthetic
        public operator fun get(key: UInt): CborDataItem? = getMaterialized(CborInteger(key))

        @JvmSynthetic
        public operator fun get(key: ULong): CborDataItem? = getMaterialized(CborInteger(key))

        public operator fun get(key: Number): CborDataItem? = numberToKeyOrNull(key)?.let(::getMaterialized)

        public fun getByUnsignedKey(key: Long): CborDataItem? = getMaterialized(CborInteger.ofUnsigned(key))

        public fun containsKey(key: String): Boolean {
            ensureFlowMaterialized()
            return containsKey(CborTextString(key))
        }

        public fun containsKey(key: Int): Boolean {
            ensureFlowMaterialized()
            return containsKey(CborInteger(key))
        }

        public fun containsKey(key: Long): Boolean {
            ensureFlowMaterialized()
            return containsKey(CborInteger(key))
        }

        @JvmSynthetic
        public fun containsKey(key: UInt): Boolean {
            ensureFlowMaterialized()
            return containsKey(CborInteger(key))
        }

        @JvmSynthetic
        public fun containsKey(key: ULong): Boolean {
            ensureFlowMaterialized()
            return containsKey(CborInteger(key))
        }

        public fun containsKey(key: Number): Boolean {
            val resolved = numberToKeyOrNull(key) ?: return false
            ensureFlowMaterialized()
            return containsKey(resolved)
        }

        public fun containsUnsignedKey(key: Long): Boolean {
            ensureFlowMaterialized()
            return containsKey(CborInteger.ofUnsigned(key))
        }

        public fun remove(key: String): CborDataItem? = remove(CborTextString(key))

        public fun remove(key: Int): CborDataItem? = remove(CborInteger(key))

        public fun remove(key: Long): CborDataItem? = remove(CborInteger(key))

        @JvmSynthetic
        public fun remove(key: UInt): CborDataItem? = remove(CborInteger(key))

        @JvmSynthetic
        public fun remove(key: ULong): CborDataItem? = remove(CborInteger(key))

        public fun remove(key: Number): CborDataItem? {
            if (isUnmodifiable) throw UnsupportedOperationException("CborMap is unmodifiable")
            val resolved = numberToKeyOrNull(key) ?: return null
            return remove(resolved)
        }

        public fun removeUnsignedKey(key: Long): CborDataItem? = remove(CborInteger.ofUnsigned(key))

        /**
         * Returns an unmodifiable live [Map] view over this [CborMap] that resolves [CborDataItem],
         * [String], [Number] (`Byte`, `Short`, `Int`, `Long`, `BigInteger`, `Float`, `Double`),
         * Kotlin unsigned integer (`UByte`, `UShort`, `UInt`, `ULong`), [Boolean], and [ByteArray]
         * keys to their corresponding CBOR data items.
         */
        public fun asLooseKeyMap(): Map<Any, CborDataItem> = LooseKeyMapView(this)

        public fun put(
            key: String,
            value: CborDataItem,
        ): CborDataItem? = put(CborTextString(key), value)

        public fun put(
            key: Int,
            value: CborDataItem,
        ): CborDataItem? = put(CborInteger(key), value)

        public fun put(
            key: Long,
            value: CborDataItem,
        ): CborDataItem? = put(CborInteger(key), value)

        @JvmSynthetic
        public fun put(
            key: UInt,
            value: CborDataItem,
        ): CborDataItem? = put(CborInteger(key), value)

        @JvmSynthetic
        public fun put(
            key: ULong,
            value: CborDataItem,
        ): CborDataItem? = put(CborInteger(key), value)

        public fun putUnsignedKey(
            key: Long,
            value: CborDataItem,
        ): CborDataItem? = put(CborInteger.ofUnsigned(key), value)

        public operator fun set(
            key: String,
            value: CborDataItem,
        ) {
            put(key, value)
        }

        public operator fun set(
            key: Int,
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

        @JvmSynthetic
        public operator fun set(
            key: UInt,
            value: CborDataItem,
        ) {
            put(key, value)
        }

        @JvmSynthetic
        public operator fun set(
            key: ULong,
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

        public fun put(key: Int, value: Boolean): CborDataItem? = put(CborInteger(key), CborSimpleValue(value))

        public fun put(key: Int, value: Byte): CborDataItem? = put(CborInteger(key), CborInteger(value))

        public fun put(key: Int, value: Short): CborDataItem? = put(CborInteger(key), CborInteger(value))

        public fun put(key: Int, value: Int): CborDataItem? = put(CborInteger(key), CborInteger(value))

        public fun put(key: Int, value: Long): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: Int, value: UByte): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: Int, value: UShort): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: Int, value: UInt): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: Int, value: ULong): CborDataItem? = put(CborInteger(key), CborInteger(value))

        public fun put(key: Int, value: Float): CborDataItem? = put(CborInteger(key), CborFloat(value))

        public fun put(key: Int, value: Double): CborDataItem? = put(CborInteger(key), CborFloat(value))

        public fun put(key: Int, value: BigInteger): CborDataItem? = put(CborInteger(key), CborInteger.fromBigInteger(value))

        public fun put(key: Int, value: String): CborDataItem? = put(CborInteger(key), CborTextString(value))

        public fun put(key: Int, value: ByteArray): CborDataItem? = put(CborInteger(key), CborByteString(value))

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

        @JvmSynthetic
        public fun put(key: UInt, value: Boolean): CborDataItem? = put(CborInteger(key), CborSimpleValue(value))

        @JvmSynthetic
        public fun put(key: UInt, value: Byte): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: UInt, value: Short): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: UInt, value: Int): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: UInt, value: Long): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: UInt, value: UByte): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: UInt, value: UShort): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: UInt, value: UInt): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: UInt, value: ULong): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: UInt, value: Float): CborDataItem? = put(CborInteger(key), CborFloat(value))

        @JvmSynthetic
        public fun put(key: UInt, value: Double): CborDataItem? = put(CborInteger(key), CborFloat(value))

        @JvmSynthetic
        public fun put(key: UInt, value: BigInteger): CborDataItem? = put(CborInteger(key), CborInteger.fromBigInteger(value))

        @JvmSynthetic
        public fun put(key: UInt, value: String): CborDataItem? = put(CborInteger(key), CborTextString(value))

        @JvmSynthetic
        public fun put(key: UInt, value: ByteArray): CborDataItem? = put(CborInteger(key), CborByteString(value))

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

        @JvmSynthetic
        public fun put(key: ULong, value: Boolean): CborDataItem? = put(CborInteger(key), CborSimpleValue(value))

        @JvmSynthetic
        public fun put(key: ULong, value: Byte): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: ULong, value: Short): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: ULong, value: Int): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: ULong, value: Long): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: ULong, value: UByte): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: ULong, value: UShort): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: ULong, value: UInt): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: ULong, value: ULong): CborDataItem? = put(CborInteger(key), CborInteger(value))

        @JvmSynthetic
        public fun put(key: ULong, value: Float): CborDataItem? = put(CborInteger(key), CborFloat(value))

        @JvmSynthetic
        public fun put(key: ULong, value: Double): CborDataItem? = put(CborInteger(key), CborFloat(value))

        @JvmSynthetic
        public fun put(key: ULong, value: BigInteger): CborDataItem? = put(CborInteger(key), CborInteger.fromBigInteger(value))

        @JvmSynthetic
        public fun put(key: ULong, value: String): CborDataItem? = put(CborInteger(key), CborTextString(value))

        @JvmSynthetic
        public fun put(key: ULong, value: ByteArray): CborDataItem? = put(CborInteger(key), CborByteString(value))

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

        public fun putUnsignedKey(key: Long, value: Boolean): CborDataItem? =
            put(CborInteger.ofUnsigned(key), CborSimpleValue(value))

        public fun putUnsignedKey(key: Long, value: Byte): CborDataItem? =
            put(CborInteger.ofUnsigned(key), CborInteger(value))

        public fun putUnsignedKey(key: Long, value: Short): CborDataItem? =
            put(CborInteger.ofUnsigned(key), CborInteger(value))

        public fun putUnsignedKey(key: Long, value: Int): CborDataItem? =
            put(CborInteger.ofUnsigned(key), CborInteger(value))

        public fun putUnsignedKey(key: Long, value: Long): CborDataItem? =
            put(CborInteger.ofUnsigned(key), CborInteger(value))

        public fun putUnsignedKey(key: Long, value: Float): CborDataItem? =
            put(CborInteger.ofUnsigned(key), CborFloat(value))

        public fun putUnsignedKey(key: Long, value: Double): CborDataItem? =
            put(CborInteger.ofUnsigned(key), CborFloat(value))

        public fun putUnsignedKey(key: Long, value: BigInteger): CborDataItem? =
            put(CborInteger.ofUnsigned(key), CborInteger.fromBigInteger(value))

        public fun putUnsignedKey(key: Long, value: String): CborDataItem? =
            put(CborInteger.ofUnsigned(key), CborTextString(value))

        public fun putUnsignedKey(key: Long, value: ByteArray): CborDataItem? =
            put(CborInteger.ofUnsigned(key), CborByteString(value))

        // --- Strict and nullable typed value getters ---

        private fun requireEntry(key: CborDataItem): CborDataItem =
            getMaterialized(key) ?: throw CborException("Missing required CBOR map key $key")

        private fun optionalEntry(key: CborDataItem): CborDataItem? {
            val item = getMaterialized(key) ?: return null
            return if (isUntaggedNullOrUndefined(item)) null else item
        }

        @Throws(CborException::class)
        public fun getBoolean(key: CborDataItem): Boolean = extractStrictBoolean(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getBoolean(key: String): Boolean = getBoolean(CborTextString(key))

        @Throws(CborException::class)
        public fun getBoolean(key: Int): Boolean = getBoolean(CborInteger(key))

        @Throws(CborException::class)
        public fun getBoolean(key: Long): Boolean = getBoolean(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getBoolean(key: UInt): Boolean = getBoolean(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getBoolean(key: ULong): Boolean = getBoolean(CborInteger(key))

        @Throws(CborException::class)
        public fun getBooleanOrNull(key: CborDataItem): Boolean? =
            optionalEntry(key)?.let { extractStrictBoolean(it, "key $key") }

        @Throws(CborException::class)
        public fun getBooleanOrNull(key: String): Boolean? = getBooleanOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getBooleanOrNull(key: Int): Boolean? = getBooleanOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getBooleanOrNull(key: Long): Boolean? = getBooleanOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getBooleanOrNull(key: UInt): Boolean? = getBooleanOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getBooleanOrNull(key: ULong): Boolean? = getBooleanOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getByte(key: CborDataItem): Byte = extractStrictByte(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getByte(key: String): Byte = getByte(CborTextString(key))

        @Throws(CborException::class)
        public fun getByte(key: Int): Byte = getByte(CborInteger(key))

        @Throws(CborException::class)
        public fun getByte(key: Long): Byte = getByte(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getByte(key: UInt): Byte = getByte(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getByte(key: ULong): Byte = getByte(CborInteger(key))

        @Throws(CborException::class)
        public fun getByteOrNull(key: CborDataItem): Byte? =
            optionalEntry(key)?.let { extractStrictByte(it, "key $key") }

        @Throws(CborException::class)
        public fun getByteOrNull(key: String): Byte? = getByteOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getByteOrNull(key: Int): Byte? = getByteOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getByteOrNull(key: Long): Byte? = getByteOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getByteOrNull(key: UInt): Byte? = getByteOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getByteOrNull(key: ULong): Byte? = getByteOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getShort(key: CborDataItem): Short = extractStrictShort(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getShort(key: String): Short = getShort(CborTextString(key))

        @Throws(CborException::class)
        public fun getShort(key: Int): Short = getShort(CborInteger(key))

        @Throws(CborException::class)
        public fun getShort(key: Long): Short = getShort(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getShort(key: UInt): Short = getShort(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getShort(key: ULong): Short = getShort(CborInteger(key))

        @Throws(CborException::class)
        public fun getShortOrNull(key: CborDataItem): Short? =
            optionalEntry(key)?.let { extractStrictShort(it, "key $key") }

        @Throws(CborException::class)
        public fun getShortOrNull(key: String): Short? = getShortOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getShortOrNull(key: Int): Short? = getShortOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getShortOrNull(key: Long): Short? = getShortOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getShortOrNull(key: UInt): Short? = getShortOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getShortOrNull(key: ULong): Short? = getShortOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getInt(key: CborDataItem): Int = extractStrictInt(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getInt(key: String): Int = getInt(CborTextString(key))

        @Throws(CborException::class)
        public fun getInt(key: Int): Int = getInt(CborInteger(key))

        @Throws(CborException::class)
        public fun getInt(key: Long): Int = getInt(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getInt(key: UInt): Int = getInt(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getInt(key: ULong): Int = getInt(CborInteger(key))

        @Throws(CborException::class)
        public fun getIntOrNull(key: CborDataItem): Int? =
            optionalEntry(key)?.let { extractStrictInt(it, "key $key") }

        @Throws(CborException::class)
        public fun getIntOrNull(key: String): Int? = getIntOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getIntOrNull(key: Int): Int? = getIntOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getIntOrNull(key: Long): Int? = getIntOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getIntOrNull(key: UInt): Int? = getIntOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getIntOrNull(key: ULong): Int? = getIntOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getLong(key: CborDataItem): Long = extractStrictLong(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getLong(key: String): Long = getLong(CborTextString(key))

        @Throws(CborException::class)
        public fun getLong(key: Int): Long = getLong(CborInteger(key))

        @Throws(CborException::class)
        public fun getLong(key: Long): Long = getLong(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getLong(key: UInt): Long = getLong(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getLong(key: ULong): Long = getLong(CborInteger(key))

        @Throws(CborException::class)
        public fun getLongOrNull(key: CborDataItem): Long? =
            optionalEntry(key)?.let { extractStrictLong(it, "key $key") }

        @Throws(CborException::class)
        public fun getLongOrNull(key: String): Long? = getLongOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getLongOrNull(key: Int): Long? = getLongOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getLongOrNull(key: Long): Long? = getLongOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getLongOrNull(key: UInt): Long? = getLongOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getLongOrNull(key: ULong): Long? = getLongOrNull(CborInteger(key))

        @JvmName("getUByte")
        @Throws(CborException::class)
        public fun getUByte(key: CborDataItem): UByte = extractStrictUByte(requireEntry(key), "key $key")

        @JvmName("getUByte")
        @Throws(CborException::class)
        public fun getUByte(key: String): UByte = getUByte(CborTextString(key))

        @JvmName("getUByte")
        @Throws(CborException::class)
        public fun getUByte(key: Int): UByte = getUByte(CborInteger(key))

        @JvmName("getUByte")
        @Throws(CborException::class)
        public fun getUByte(key: Long): UByte = getUByte(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUByte(key: UInt): UByte = getUByte(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUByte(key: ULong): UByte = getUByte(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUByteOrNull(key: CborDataItem): UByte? =
            optionalEntry(key)?.let { extractStrictUByte(it, "key $key") }

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUByteOrNull(key: String): UByte? = getUByteOrNull(CborTextString(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUByteOrNull(key: Int): UByte? = getUByteOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUByteOrNull(key: Long): UByte? = getUByteOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUByteOrNull(key: UInt): UByte? = getUByteOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUByteOrNull(key: ULong): UByte? = getUByteOrNull(CborInteger(key))

        @JvmName("getUShort")
        @Throws(CborException::class)
        public fun getUShort(key: CborDataItem): UShort = extractStrictUShort(requireEntry(key), "key $key")

        @JvmName("getUShort")
        @Throws(CborException::class)
        public fun getUShort(key: String): UShort = getUShort(CborTextString(key))

        @JvmName("getUShort")
        @Throws(CborException::class)
        public fun getUShort(key: Int): UShort = getUShort(CborInteger(key))

        @JvmName("getUShort")
        @Throws(CborException::class)
        public fun getUShort(key: Long): UShort = getUShort(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUShort(key: UInt): UShort = getUShort(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUShort(key: ULong): UShort = getUShort(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUShortOrNull(key: CborDataItem): UShort? =
            optionalEntry(key)?.let { extractStrictUShort(it, "key $key") }

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUShortOrNull(key: String): UShort? = getUShortOrNull(CborTextString(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUShortOrNull(key: Int): UShort? = getUShortOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUShortOrNull(key: Long): UShort? = getUShortOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUShortOrNull(key: UInt): UShort? = getUShortOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUShortOrNull(key: ULong): UShort? = getUShortOrNull(CborInteger(key))

        @JvmName("getUInt")
        @Throws(CborException::class)
        public fun getUInt(key: CborDataItem): UInt = extractStrictUInt(requireEntry(key), "key $key")

        @JvmName("getUInt")
        @Throws(CborException::class)
        public fun getUInt(key: String): UInt = getUInt(CborTextString(key))

        @JvmName("getUInt")
        @Throws(CborException::class)
        public fun getUInt(key: Int): UInt = getUInt(CborInteger(key))

        @JvmName("getUInt")
        @Throws(CborException::class)
        public fun getUInt(key: Long): UInt = getUInt(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUInt(key: UInt): UInt = getUInt(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUInt(key: ULong): UInt = getUInt(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUIntOrNull(key: CborDataItem): UInt? =
            optionalEntry(key)?.let { extractStrictUInt(it, "key $key") }

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUIntOrNull(key: String): UInt? = getUIntOrNull(CborTextString(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUIntOrNull(key: Int): UInt? = getUIntOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUIntOrNull(key: Long): UInt? = getUIntOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUIntOrNull(key: UInt): UInt? = getUIntOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUIntOrNull(key: ULong): UInt? = getUIntOrNull(CborInteger(key))

        @JvmName("getULong")
        @Throws(CborException::class)
        public fun getULong(key: CborDataItem): ULong = extractStrictULong(requireEntry(key), "key $key")

        @JvmName("getULong")
        @Throws(CborException::class)
        public fun getULong(key: String): ULong = getULong(CborTextString(key))

        @JvmName("getULong")
        @Throws(CborException::class)
        public fun getULong(key: Int): ULong = getULong(CborInteger(key))

        @JvmName("getULong")
        @Throws(CborException::class)
        public fun getULong(key: Long): ULong = getULong(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getULong(key: UInt): ULong = getULong(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getULong(key: ULong): ULong = getULong(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getULongOrNull(key: CborDataItem): ULong? =
            optionalEntry(key)?.let { extractStrictULong(it, "key $key") }

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getULongOrNull(key: String): ULong? = getULongOrNull(CborTextString(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getULongOrNull(key: Int): ULong? = getULongOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getULongOrNull(key: Long): ULong? = getULongOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getULongOrNull(key: UInt): ULong? = getULongOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getULongOrNull(key: ULong): ULong? = getULongOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getBigInteger(key: CborDataItem): BigInteger = extractStrictBigInteger(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getBigInteger(key: String): BigInteger = getBigInteger(CborTextString(key))

        @Throws(CborException::class)
        public fun getBigInteger(key: Int): BigInteger = getBigInteger(CborInteger(key))

        @Throws(CborException::class)
        public fun getBigInteger(key: Long): BigInteger = getBigInteger(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getBigInteger(key: UInt): BigInteger = getBigInteger(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getBigInteger(key: ULong): BigInteger = getBigInteger(CborInteger(key))

        @Throws(CborException::class)
        public fun getBigIntegerOrNull(key: CborDataItem): BigInteger? =
            optionalEntry(key)?.let { extractStrictBigInteger(it, "key $key") }

        @Throws(CborException::class)
        public fun getBigIntegerOrNull(key: String): BigInteger? = getBigIntegerOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getBigIntegerOrNull(key: Int): BigInteger? = getBigIntegerOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getBigIntegerOrNull(key: Long): BigInteger? = getBigIntegerOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getBigIntegerOrNull(key: UInt): BigInteger? = getBigIntegerOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getBigIntegerOrNull(key: ULong): BigInteger? = getBigIntegerOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getFloat(key: CborDataItem): Float = extractStrictFloat(requireEntry(key), "key $key").floatValue

        @Throws(CborException::class)
        public fun getFloat(key: String): Float = getFloat(CborTextString(key))

        @Throws(CborException::class)
        public fun getFloat(key: Int): Float = getFloat(CborInteger(key))

        @Throws(CborException::class)
        public fun getFloat(key: Long): Float = getFloat(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getFloat(key: UInt): Float = getFloat(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getFloat(key: ULong): Float = getFloat(CborInteger(key))

        @Throws(CborException::class)
        public fun getFloatOrNull(key: CborDataItem): Float? =
            optionalEntry(key)?.let { extractStrictFloat(it, "key $key").floatValue }

        @Throws(CborException::class)
        public fun getFloatOrNull(key: String): Float? = getFloatOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getFloatOrNull(key: Int): Float? = getFloatOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getFloatOrNull(key: Long): Float? = getFloatOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getFloatOrNull(key: UInt): Float? = getFloatOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getFloatOrNull(key: ULong): Float? = getFloatOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getDouble(key: CborDataItem): Double = extractStrictFloat(requireEntry(key), "key $key").doubleValue

        @Throws(CborException::class)
        public fun getDouble(key: String): Double = getDouble(CborTextString(key))

        @Throws(CborException::class)
        public fun getDouble(key: Int): Double = getDouble(CborInteger(key))

        @Throws(CborException::class)
        public fun getDouble(key: Long): Double = getDouble(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getDouble(key: UInt): Double = getDouble(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getDouble(key: ULong): Double = getDouble(CborInteger(key))

        @Throws(CborException::class)
        public fun getDoubleOrNull(key: CborDataItem): Double? =
            optionalEntry(key)?.let { extractStrictFloat(it, "key $key").doubleValue }

        @Throws(CborException::class)
        public fun getDoubleOrNull(key: String): Double? = getDoubleOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getDoubleOrNull(key: Int): Double? = getDoubleOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getDoubleOrNull(key: Long): Double? = getDoubleOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getDoubleOrNull(key: UInt): Double? = getDoubleOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getDoubleOrNull(key: ULong): Double? = getDoubleOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getString(key: CborDataItem): String = extractStrictString(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getString(key: String): String = getString(CborTextString(key))

        @Throws(CborException::class)
        public fun getString(key: Int): String = getString(CborInteger(key))

        @Throws(CborException::class)
        public fun getString(key: Long): String = getString(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getString(key: UInt): String = getString(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getString(key: ULong): String = getString(CborInteger(key))

        @Throws(CborException::class)
        public fun getStringOrNull(key: CborDataItem): String? =
            optionalEntry(key)?.let { extractStrictString(it, "key $key") }

        @Throws(CborException::class)
        public fun getStringOrNull(key: String): String? = getStringOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getStringOrNull(key: Int): String? = getStringOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getStringOrNull(key: Long): String? = getStringOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getStringOrNull(key: UInt): String? = getStringOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getStringOrNull(key: ULong): String? = getStringOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getBytes(key: CborDataItem): ByteArray = extractStrictBytes(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getBytes(key: String): ByteArray = getBytes(CborTextString(key))

        @Throws(CborException::class)
        public fun getBytes(key: Int): ByteArray = getBytes(CborInteger(key))

        @Throws(CborException::class)
        public fun getBytes(key: Long): ByteArray = getBytes(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getBytes(key: UInt): ByteArray = getBytes(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getBytes(key: ULong): ByteArray = getBytes(CborInteger(key))

        @Throws(CborException::class)
        public fun getBytesOrNull(key: CborDataItem): ByteArray? =
            optionalEntry(key)?.let { extractStrictBytes(it, "key $key") }

        @Throws(CborException::class)
        public fun getBytesOrNull(key: String): ByteArray? = getBytesOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getBytesOrNull(key: Int): ByteArray? = getBytesOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getBytesOrNull(key: Long): ByteArray? = getBytesOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getBytesOrNull(key: UInt): ByteArray? = getBytesOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getBytesOrNull(key: ULong): ByteArray? = getBytesOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getArray(key: CborDataItem): CborArray = extractStrictArray(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getArray(key: String): CborArray = getArray(CborTextString(key))

        @Throws(CborException::class)
        public fun getArray(key: Int): CborArray = getArray(CborInteger(key))

        @Throws(CborException::class)
        public fun getArray(key: Long): CborArray = getArray(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getArray(key: UInt): CborArray = getArray(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getArray(key: ULong): CborArray = getArray(CborInteger(key))

        @Throws(CborException::class)
        public fun getArrayOrNull(key: CborDataItem): CborArray? =
            optionalEntry(key)?.let { extractStrictArray(it, "key $key") }

        @Throws(CborException::class)
        public fun getArrayOrNull(key: String): CborArray? = getArrayOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getArrayOrNull(key: Int): CborArray? = getArrayOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getArrayOrNull(key: Long): CborArray? = getArrayOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getArrayOrNull(key: UInt): CborArray? = getArrayOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getArrayOrNull(key: ULong): CborArray? = getArrayOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getMap(key: CborDataItem): CborMap = extractStrictMap(requireEntry(key), "key $key")

        @Throws(CborException::class)
        public fun getMap(key: String): CborMap = getMap(CborTextString(key))

        @Throws(CborException::class)
        public fun getMap(key: Int): CborMap = getMap(CborInteger(key))

        @Throws(CborException::class)
        public fun getMap(key: Long): CborMap = getMap(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getMap(key: UInt): CborMap = getMap(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getMap(key: ULong): CborMap = getMap(CborInteger(key))

        @Throws(CborException::class)
        public fun getMapOrNull(key: CborDataItem): CborMap? =
            optionalEntry(key)?.let { extractStrictMap(it, "key $key") }

        @Throws(CborException::class)
        public fun getMapOrNull(key: String): CborMap? = getMapOrNull(CborTextString(key))

        @Throws(CborException::class)
        public fun getMapOrNull(key: Int): CborMap? = getMapOrNull(CborInteger(key))

        @Throws(CborException::class)
        public fun getMapOrNull(key: Long): CborMap? = getMapOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getMapOrNull(key: UInt): CborMap? = getMapOrNull(CborInteger(key))

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getMapOrNull(key: ULong): CborMap? = getMapOrNull(CborInteger(key))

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

private fun numberToKeyOrNull(key: Number): CborDataItem? =
    when (key) {
        is Byte -> CborInteger(key.toLong())
        is Short -> CborInteger(key.toLong())
        is Int -> CborInteger(key.toLong())
        is Long -> CborInteger(key)
        is BigInteger -> CborInteger.fromBigInteger(key)
        is Float -> CborFloat(key)
        is Double -> CborFloat(key)
        is AtomicInteger -> CborInteger(key.toLong())
        is AtomicLong -> CborInteger(key.get())
        else -> null
    }

private fun looseKeyToDataItemOrNull(key: Any?): CborDataItem? =
    when (key) {
        null -> null
        is CborDataItem -> key
        is String -> CborTextString(key)
        is UByte -> CborInteger(key)
        is UShort -> CborInteger(key)
        is UInt -> CborInteger(key)
        is ULong -> CborInteger(key)
        is Number -> numberToKeyOrNull(key)
        is Boolean -> CborSimpleValue(key)
        is ByteArray -> CborByteString(key)
        else -> null
    }

private class LooseKeyMapView(
    private val owner: CborMap,
) : AbstractMap<Any, CborDataItem>() {
    override val size: Int
        get() {
            owner.ensureMaterializedForRead()
            return owner.size
        }

    override fun isEmpty(): Boolean {
        owner.ensureMaterializedForRead()
        return owner.isEmpty()
    }

    override fun containsKey(key: Any): Boolean {
        val resolved = looseKeyToDataItemOrNull(key) ?: return false
        owner.ensureMaterializedForRead()
        return owner.containsKey(resolved)
    }

    override fun get(key: Any): CborDataItem? {
        val resolved = looseKeyToDataItemOrNull(key) ?: return null
        owner.ensureMaterializedForRead()
        return owner[resolved]
    }

    override fun containsValue(value: CborDataItem): Boolean {
        owner.ensureMaterializedForRead()
        return owner.containsValue(value)
    }

    override val entries: Set<Map.Entry<Any, CborDataItem>>
        get() = LooseKeyEntrySet(owner)
}

private class LooseKeyEntrySet(
    private val owner: CborMap,
) : AbstractSet<Map.Entry<Any, CborDataItem>>() {
    override val size: Int
        get() {
            owner.ensureMaterializedForRead()
            return owner.size
        }

    override fun contains(element: Map.Entry<Any, CborDataItem>): Boolean {
        val resolved = looseKeyToDataItemOrNull(element.key) ?: return false
        owner.ensureMaterializedForRead()
        val existing = owner[resolved] ?: return false
        return existing == element.value
    }

    override fun iterator(): Iterator<Map.Entry<Any, CborDataItem>> {
        val backing = owner.readOnlyItems().entries.iterator()
        return object : Iterator<Map.Entry<Any, CborDataItem>> {
            override fun hasNext(): Boolean = backing.hasNext()

            override fun next(): Map.Entry<Any, CborDataItem> {
                val entry = backing.next()
                return SimpleImmutableEntry(entry.key, entry.value)
            }
        }
    }
}

private val BIG_BYTE_MIN: BigInteger = BigInteger.valueOf(Byte.MIN_VALUE.toLong())
private val BIG_BYTE_MAX: BigInteger = BigInteger.valueOf(Byte.MAX_VALUE.toLong())
private val BIG_SHORT_MIN: BigInteger = BigInteger.valueOf(Short.MIN_VALUE.toLong())
private val BIG_SHORT_MAX: BigInteger = BigInteger.valueOf(Short.MAX_VALUE.toLong())
private val BIG_INT_MIN: BigInteger = BigInteger.valueOf(Int.MIN_VALUE.toLong())
private val BIG_INT_MAX: BigInteger = BigInteger.valueOf(Int.MAX_VALUE.toLong())
private val BIG_LONG_MIN: BigInteger = BigInteger.valueOf(Long.MIN_VALUE)
private val BIG_LONG_MAX: BigInteger = BigInteger.valueOf(Long.MAX_VALUE)
private val BIG_UBYTE_MAX: BigInteger = BigInteger.valueOf(UByte.MAX_VALUE.toLong())
private val BIG_USHORT_MAX: BigInteger = BigInteger.valueOf(UShort.MAX_VALUE.toLong())
private val BIG_UINT_MAX: BigInteger = BigInteger.valueOf(UInt.MAX_VALUE.toLong())

@JvmSynthetic
internal fun isUntaggedNullOrUndefined(item: CborDataItem): Boolean =
    item is CborSimpleValue &&
        item.tag == null &&
        (
            item.cborSimpleValueType == CborSimpleValueType.NULL ||
                item.cborSimpleValueType == CborSimpleValueType.UNDEFINED
        )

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

private fun validateIntegerNotBignumTagged(
    item: CborInteger,
    location: String,
) {
    if (CborBignum.hasBignumTag(item.tag)) {
        throw CborException("Bignum tag 2 or 3 requires a byte string payload at $location, got $item")
    }
}

@JvmSynthetic
internal fun extractStrictByte(
    item: CborDataItem,
    location: String,
): Byte {
    if (item is CborInteger) {
        validateIntegerNotBignumTagged(item, location)
        return item.byteValueOrNull()
            ?: throw CborException("CBOR integer ${item.toDecimalString()} out of Byte range at $location")
    }
    if (CborBignum.isBignum(item)) {
        val big = CborBignum.decode(item, ignoreOuterTags = true)
        if (big < BIG_BYTE_MIN || big > BIG_BYTE_MAX) {
            throw CborException("CBOR bignum $big out of Byte range at $location")
        }
        return big.toByte()
    }
    throw CborException("Expected CBOR integer or Tag 2/3 bignum at $location, got ${item.majorType} ($item)")
}

@JvmSynthetic
internal fun extractStrictShort(
    item: CborDataItem,
    location: String,
): Short {
    if (item is CborInteger) {
        validateIntegerNotBignumTagged(item, location)
        return item.shortValueOrNull()
            ?: throw CborException("CBOR integer ${item.toDecimalString()} out of Short range at $location")
    }
    if (CborBignum.isBignum(item)) {
        val big = CborBignum.decode(item, ignoreOuterTags = true)
        if (big < BIG_SHORT_MIN || big > BIG_SHORT_MAX) {
            throw CborException("CBOR bignum $big out of Short range at $location")
        }
        return big.toShort()
    }
    throw CborException("Expected CBOR integer or Tag 2/3 bignum at $location, got ${item.majorType} ($item)")
}

@JvmSynthetic
internal fun extractStrictInt(
    item: CborDataItem,
    location: String,
): Int {
    if (item is CborInteger) {
        validateIntegerNotBignumTagged(item, location)
        return item.intValueOrNull()
            ?: throw CborException("CBOR integer ${item.toDecimalString()} out of Int range at $location")
    }
    if (CborBignum.isBignum(item)) {
        val big = CborBignum.decode(item, ignoreOuterTags = true)
        if (big < BIG_INT_MIN || big > BIG_INT_MAX) {
            throw CborException("CBOR bignum $big out of Int range at $location")
        }
        return big.toInt()
    }
    throw CborException("Expected CBOR integer or Tag 2/3 bignum at $location, got ${item.majorType} ($item)")
}

@JvmSynthetic
internal fun extractStrictLong(
    item: CborDataItem,
    location: String,
): Long {
    if (item is CborInteger) {
        validateIntegerNotBignumTagged(item, location)
        return item.longValueOrNull()
            ?: throw CborException("CBOR integer ${item.toDecimalString()} out of Long range at $location")
    }
    if (CborBignum.isBignum(item)) {
        val big = CborBignum.decode(item, ignoreOuterTags = true)
        if (big < BIG_LONG_MIN || big > BIG_LONG_MAX) {
            throw CborException("CBOR bignum $big out of Long range at $location")
        }
        return big.toLong()
    }
    throw CborException("Expected CBOR integer or Tag 2/3 bignum at $location, got ${item.majorType} ($item)")
}

@JvmSynthetic
internal fun extractStrictUByte(
    item: CborDataItem,
    location: String,
): UByte {
    if (item is CborInteger) {
        validateIntegerNotBignumTagged(item, location)
        return item.ubyteValueOrNull()
            ?: throw CborException("CBOR integer ${item.toDecimalString()} out of UByte range at $location")
    }
    if (CborBignum.isBignum(item)) {
        val big = CborBignum.decode(item, ignoreOuterTags = true)
        if (big.signum() < 0 || big > BIG_UBYTE_MAX) {
            throw CborException("CBOR bignum $big out of UByte range at $location")
        }
        return big.toInt().toUByte()
    }
    throw CborException("Expected CBOR integer or Tag 2/3 bignum at $location, got ${item.majorType} ($item)")
}

@JvmSynthetic
internal fun extractStrictUShort(
    item: CborDataItem,
    location: String,
): UShort {
    if (item is CborInteger) {
        validateIntegerNotBignumTagged(item, location)
        return item.ushortValueOrNull()
            ?: throw CborException("CBOR integer ${item.toDecimalString()} out of UShort range at $location")
    }
    if (CborBignum.isBignum(item)) {
        val big = CborBignum.decode(item, ignoreOuterTags = true)
        if (big.signum() < 0 || big > BIG_USHORT_MAX) {
            throw CborException("CBOR bignum $big out of UShort range at $location")
        }
        return big.toInt().toUShort()
    }
    throw CborException("Expected CBOR integer or Tag 2/3 bignum at $location, got ${item.majorType} ($item)")
}

@JvmSynthetic
internal fun extractStrictUInt(
    item: CborDataItem,
    location: String,
): UInt {
    if (item is CborInteger) {
        validateIntegerNotBignumTagged(item, location)
        return item.uintValueOrNull()
            ?: throw CborException("CBOR integer ${item.toDecimalString()} out of UInt range at $location")
    }
    if (CborBignum.isBignum(item)) {
        val big = CborBignum.decode(item, ignoreOuterTags = true)
        if (big.signum() < 0 || big > BIG_UINT_MAX) {
            throw CborException("CBOR bignum $big out of UInt range at $location")
        }
        return big.toLong().toUInt()
    }
    throw CborException("Expected CBOR integer or Tag 2/3 bignum at $location, got ${item.majorType} ($item)")
}

@JvmSynthetic
internal fun extractStrictULong(
    item: CborDataItem,
    location: String,
): ULong {
    if (item is CborInteger) {
        validateIntegerNotBignumTagged(item, location)
        return item.ulongValueOrNull()
            ?: throw CborException("CBOR integer ${item.toDecimalString()} out of ULong range at $location")
    }
    if (CborBignum.isBignum(item)) {
        val big = CborBignum.decode(item, ignoreOuterTags = true)
        if (big.signum() < 0 || big > CborInteger.MAX_VALUE) {
            throw CborException("CBOR bignum $big out of ULong range at $location")
        }
        return big.toLong().toULong()
    }
    throw CborException("Expected CBOR integer or Tag 2/3 bignum at $location, got ${item.majorType} ($item)")
}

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
): ByteArray {
    val bytes =
        item as? CborByteString
            ?: throw CborException("Expected CborByteString at $location, got ${item.majorType} ($item)")
    if (CborBignum.isBignum(bytes) || CborBignum.hasBignumTag(bytes.tag)) {
        throw CborException("Expected CborByteString at $location, got Tag 2/3 bignum ($bytes)")
    }
    return bytes.toByteArray()
}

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
