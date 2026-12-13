package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import java.lang.foreign.MemorySegment

internal const val MAJOR_TYPE_MASK: Int = 0x7
internal const val FLAG_RAW_SLICE_LOCKED: Int = 1 shl 3
internal const val FLAG_HAS_CACHED_HASH: Int = 1 shl 4
internal const val WIRE_WIDTH_SHIFT: Int = 5
internal const val WIRE_WIDTH_MASK: Int = 0x7 shl WIRE_WIDTH_SHIFT
internal const val OTHER_TYPE_SHIFT: Int = 8
internal const val OTHER_TYPE_MASK: Int = 0x7 shl OTHER_TYPE_SHIFT
internal const val FLAG_CHUNKED: Int = 1 shl 5
internal const val FLAG_FLOW_COLLECTED: Int = 1 shl 6
internal const val FLAG_SUBCLASS_EXTRA: Int = 1 shl 7
internal const val FLAG_UNMODIFIABLE: Int = 1 shl 8
internal const val FLAG_EXCLUSIVE_RAW_ITEMS: Int = 1 shl 9
internal const val FLAG_MAP_ALLOW_DUPLICATE_KEYS: Int = 1 shl 10
internal const val FLAG_UPDATING_RAW_PAIRS: Int = 1 shl 11
internal const val FLAG_DROPPED_DUPLICATE_SLICE_HAZARD: Int = 1 shl 12

internal open class ContainerAux(
    var cachedParents: Any? = null,
    var sharedPeers: ArrayList<CborDataItem>? = null,
)

/**
 * Sealed base class for all RFC 8949 CBOR data items.
 *
 * Each item carries its `majorType` and optional semantic `tag` chain. Use [encodeCbor] or
 * [technology.westberg.kotlinx.cbor.Cbor] encoders to serialize items into CBOR wire bytes.
 *
 * @property tag Optional innermost semantic [CborTag] enclosing this item, or `null` if untagged.
 * @constructor Creates a CBOR data item with the specified `majorType` and optional enclosing `tag`.
 * @param majorType High-order 3-bit CBOR major type.
 * @param tag Optional innermost semantic [CborTag] enclosing this item.
 * @param rawSlice Optional retained raw wire slice.
 */
public sealed class CborDataItem protected constructor(
    majorType: CborMajorType,
    public val tag: CborTag? = null,
    @Suppress("UNUSED_PARAMETER") rawSlice: Any? = null,
) {
    @JvmField
    @JvmSynthetic
    internal var flags: Int = majorType.value and MAJOR_TYPE_MASK

    /** High-order 3-bit RFC 8949 [CborMajorType] of this data item. */
    public val majorType: CborMajorType
        get() = CborMajorType.byValue(flags and MAJOR_TYPE_MASK)

    @get:JvmSynthetic
    internal open val hasRawWire: Boolean
        get() = false

    @get:JvmSynthetic
    internal val hasBackingWireSlice: Boolean
        get() = (flags and MAJOR_TYPE_MASK) in 2..5 && hasRawWire

    @JvmSynthetic
    internal open fun isMultiSlabRawWire(): Boolean = false

    @JvmSynthetic
    internal open fun rawWireOrNull(): Any? = null

    @JvmSynthetic
    internal open fun rawWireOffset(): Int = 0

    @JvmSynthetic
    internal open fun rawWireLength(): Int = -1

    @JvmSynthetic
    internal open fun rawByteSizeOrNull(): Long? = null

    @JvmSynthetic
    internal open fun rawFirstByteOrNull(): Byte? = null

    @get:JvmSynthetic
    internal open val cbor: MemorySegment?
        get() = null

    @JvmSynthetic
    internal open fun clearRawWire() {}

    @JvmSynthetic
    internal open fun rebaseRawWire(
        wire: Any?,
        offset: Int,
        length: Int,
    ) {}

    @JvmSynthetic
    internal open fun writeRawWireToByteArray(
        dst: ByteArray,
        startPos: Int,
    ): Int = startPos

    @JvmSynthetic
    internal open fun writeRawWireToSegment(
        dst: MemorySegment,
        startPos: Long,
    ): Long = startPos

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var rawSliceLocked: Boolean
        get() = (flags and FLAG_RAW_SLICE_LOCKED) != 0
        set(value) {
            flags = if (value) flags or FLAG_RAW_SLICE_LOCKED else flags and FLAG_RAW_SLICE_LOCKED.inv()
        }

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var droppedDuplicateSliceHazard: Boolean
        get() = (flags and FLAG_DROPPED_DUPLICATE_SLICE_HAZARD) != 0
        set(value) {
            flags =
                if (value) {
                    flags or FLAG_DROPPED_DUPLICATE_SLICE_HAZARD
                } else {
                    flags and FLAG_DROPPED_DUPLICATE_SLICE_HAZARD.inv()
                }
        }

    @JvmSynthetic
    internal fun markDroppedDuplicateSliceHazard() {
        if ((flags and FLAG_DROPPED_DUPLICATE_SLICE_HAZARD) != 0) return
        flags = flags or FLAG_DROPPED_DUPLICATE_SLICE_HAZARD
        propagateDroppedDuplicateSliceHazard()
    }

    @JvmSynthetic
    internal open fun parentStateOrNull(): Any? = null

    @JvmSynthetic
    internal open fun setParentState(state: Any?) {}

    @JvmSynthetic
    internal open fun ensureContainerAux(): ContainerAux {
        error("ContainerAux not supported on ${javaClass.simpleName}")
    }

    private fun sharedPeersOrNull(): ArrayList<CborDataItem>? = (parentStateOrNull() as? ContainerAux)?.sharedPeers

    /**
     * Encodes this data item into CBOR wire format and returns a flipped [LongByteBuffer].
     *
     * If [buffer] is provided, bytes are written into it starting at its current position and the
     * buffer is flipped before returning. If [buffer] is `null`, an exact-size [LongByteBuffer]
     * is pre-allocated using [encodedSize]. Retained raw wire slices are copied verbatim, bypassing
     * [technology.westberg.kotlinx.cbor.CborEncoderConfig] formatting options.
     *
     * @param buffer Optional target [LongByteBuffer] to write into, or `null` to pre-allocate an exact-size buffer.
     * @return Flipped [LongByteBuffer] containing the encoded CBOR bytes.
     * @throws CborException If this item or any of its children cannot be encoded.
     */
    @Throws(CborException::class)
    public abstract suspend fun encodeCbor(buffer: LongByteBuffer? = null): LongByteBuffer

    /**
     * Low-order 5-bit [AdditionalInfo] header category for this data item.
     *
     * This property determines the header width needed for definite-length items, returns
     * [AdditionalInfo.INDEFINITE] for chunked strings and containers, and reflects the simple-value
     * or IEEE 754 floating-point header width on [CborOther] items.
     */
    protected abstract val additionalInfo: AdditionalInfo

    /**
     * Returns the encoded CBOR wire byte length of this data item.
     *
     * Includes the retained raw wire byte size when present, plus the encoded byte length of any
     * enclosing [tag] chain.
     *
     * @return Total encoded CBOR wire byte length as an unsigned 64-bit integer.
     * @throws CborException If the encoded length cannot be calculated.
     */
    @JvmSynthetic
    public abstract fun encodedSize(): ULong

    /**
     * Java-friendly bridge returning the encoded CBOR wire byte length as a signed 64-bit [Long].
     *
     * @return Encoded CBOR wire byte length.
     * @throws CborException If the encoded length cannot be calculated or exceeds [Long.MAX_VALUE].
     */
    @JvmName("encodedSize")
    @Throws(CborException::class)
    public fun encodedSizeJvm(): Long {
        val size = encodedSize()
        if (size > Long.MAX_VALUE.toULong()) {
            throw CborException("Encoded CBOR size $size exceeds Long.MAX_VALUE")
        }
        return size.toLong()
    }

    @JvmSynthetic
    internal fun checkRawSliceLocked(): Boolean = rawSliceLocked && hasCompleteRawSlice()

    @JvmSynthetic
    internal fun markRawSliceLocked() {
        if (hasCompleteRawSlice() && !rawSliceLocked) {
            rawSliceLocked = true
            notifyEnclosingCanonicalMapsOnLock()
        }
    }

    @JvmSynthetic
    internal fun hasCompleteRawSlice(): Boolean {
        if (!hasRawWire) return false
        var current = tag
        while (current != null) {
            if (!current.hasRawWire) return false
            current = current.tag
        }
        return true
    }

    @JvmSynthetic
    internal fun cborSnapshot(): MemorySegment? = cbor

    @JvmSynthetic
    internal fun isMutableContainer(): Boolean =
        this is CborArray || (this is CborMap && !this.isUnmodifiable) || (this is CborByteString && rawChunks != null)

    @JvmSynthetic
    internal fun canPropagateInvalidation(): Boolean =
        this is CborArray || this is CborMap || this is CborByteString

    @JvmSynthetic
    internal fun hasPropagatingChildren(): Boolean =
        this is CborArray || this is CborMap || (this is CborByteString && rawChunks != null)

    private fun hasLocalOrParentState(): Boolean {
        if (hasRawWire || (flags and (FLAG_RAW_SLICE_LOCKED or FLAG_HAS_CACHED_HASH or FLAG_DROPPED_DUPLICATE_SLICE_HAZARD)) != 0) return true
        if (this is CborArray && headerWidthIndicator >= 0) return true
        if (this is CborMap && (headerWidthIndicator >= 0 || hasAnyPlainKeyCache())) return true
        val state = parentStateOrNull() ?: return false
        return state is CborDataItem || state is CanonicalMap || (state is ContainerAux && state.cachedParents != null)
    }

    @JvmSynthetic
    internal fun addCachedParent(parent: CborDataItem): Boolean = addParentTarget(parent)

    @JvmSynthetic
    internal fun addCanonicalMapParent(owner: CanonicalMap): Boolean = addParentTarget(owner)

    private fun addParentTarget(target: Any): Boolean =
        when (val state = parentStateOrNull()) {
            null -> {
                setParentState(target)
                true
            }
            is CborDataItem, is CanonicalMap -> {
                if (state === target) {
                    false
                } else {
                    val list = ArrayList<Any>(2)
                    list.add(state)
                    list.add(target)
                    val aux = ensureContainerAux()
                    aux.cachedParents = list
                    true
                }
            }
            is ContainerAux -> {
                when (val existing = state.cachedParents) {
                    null -> {
                        state.cachedParents = target
                        true
                    }
                    is CborDataItem, is CanonicalMap -> {
                        if (existing === target) {
                            false
                        } else {
                            val list = ArrayList<Any>(2)
                            list.add(existing)
                            list.add(target)
                            state.cachedParents = list
                            true
                        }
                    }
                    is ArrayList<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        val list = existing as ArrayList<Any>
                        var duplicate = false
                        for (i in 0 until list.size) {
                            if (list[i] === target) {
                                duplicate = true
                                break
                            }
                        }
                        if (duplicate) {
                            false
                        } else {
                            list.add(target)
                            true
                        }
                    }
                    else -> false
                }
            }
            else -> false
        }

    @JvmSynthetic
    internal fun registerSharedSlicePeer(peer: CborDataItem) {
        if (this === peer) return
        val myAux = ensureContainerAux()
        val peerAux = peer.ensureContainerAux()
        val myGroup = myAux.sharedPeers
        val peerGroup = peerAux.sharedPeers
        when {
            myGroup == null && peerGroup == null -> {
                val group = ArrayList<CborDataItem>(2)
                group.add(this)
                group.add(peer)
                myAux.sharedPeers = group
                peerAux.sharedPeers = group
            }
            myGroup != null && peerGroup == null -> {
                myGroup.add(peer)
                peerAux.sharedPeers = myGroup
            }
            myGroup == null && peerGroup != null -> {
                peerGroup.add(this)
                myAux.sharedPeers = peerGroup
            }
            myGroup !== peerGroup -> {
                for (i in 0 until peerGroup!!.size) {
                    val member = peerGroup[i]
                    myGroup!!.add(member)
                    member.ensureContainerAux().sharedPeers = myGroup
                }
            }
        }
    }

    @JvmSynthetic
    internal fun registerCachedSubtree() {
        val root = this
        var pending: ArrayDeque<CborDataItem>? = null
        var current: CborDataItem = root
        while (true) {
            when (current) {
                is CborArray -> {
                    val arr = current.rawArrayOrNull()
                    if (arr != null) {
                        for (i in 0 until arr.size) {
                            pending = inspectSubtreeChild(root, arr[i], pending)
                        }
                    } else {
                        val children = current.rawListOrNull()!!
                        for (i in 0 until children.size) {
                            pending = inspectSubtreeChild(root, children[i], pending)
                        }
                    }
                }
                is CborMap -> {
                    val pairs = current.internalEntryPairs()
                    if (pairs != null) {
                        for (i in 0 until pairs.size) {
                            val (key, value) = pairs[i]
                            pending = inspectSubtreeChild(root, key, pending)
                            pending = inspectSubtreeChild(root, value, pending)
                        }
                    } else {
                        val kvs = current.flatKvsOrNull()
                        if (kvs != null) {
                            var i = 0
                            while (i < kvs.size) {
                                pending = inspectSubtreeChild(root, kvs[i], pending)
                                pending = inspectSubtreeChild(root, kvs[i + 1], pending)
                                i += 2
                            }
                        } else {
                            val map = current.mapStorageOrNull()!!
                            if (map.isNotEmpty()) {
                                for ((key, value) in map) {
                                    pending = inspectSubtreeChild(root, key, pending)
                                    pending = inspectSubtreeChild(root, value, pending)
                                }
                            }
                        }
                    }
                }
                is CborByteString -> {
                    val children = current.rawChunks
                    if (children != null) {
                        for (i in 0 until children.size) {
                            pending = inspectSubtreeChild(root, children[i], pending)
                        }
                    }
                }
                else -> {}
            }
            val queue = pending
            if (queue == null || queue.isEmpty()) break
            current = queue.removeFirst()
        }
    }

    private fun hasHeaderWidthIndicator(): Boolean =
        when (this) {
            is CborArray -> headerWidthIndicator >= 0
            is CborMap -> headerWidthIndicator >= 0
            else -> false
        }

    private fun inspectSubtreeChild(
        root: CborDataItem,
        child: CborDataItem,
        pending: ArrayDeque<CborDataItem>?,
    ): ArrayDeque<CborDataItem>? {
        if (
            child.canPropagateInvalidation() &&
            child.addCachedParent(root) &&
            child.hasPropagatingChildren() &&
            !child.hasRawWire &&
            !child.hasHeaderWidthIndicator()
        ) {
            val queue = pending ?: ArrayDeque()
            queue.addLast(child)
            return queue
        }
        return pending
    }

    @JvmSynthetic
    internal fun registerCanonicalKeySubtree(owner: CanonicalMap) {
        if (!canPropagateInvalidation()) return
        addCanonicalMapParent(owner)
        if (!hasPropagatingChildren()) return
        var pending: ArrayDeque<CborDataItem>? = null
        var singleNext: CborDataItem? = null
        var current: CborDataItem = this
        while (true) {
            when (current) {
                is CborArray -> {
                    val lazy = current.lazyStorageOrNull()
                    if (lazy == null || lazy.isMaterialized) {
                        val arr = current.rawArrayOrNull()
                        if (arr != null) {
                            for (i in 0 until arr.size) {
                                val child = arr[i]
                                if (child.canPropagateInvalidation() && child.addCachedParent(current) && child.hasPropagatingChildren()) {
                                    if (singleNext == null && pending == null) {
                                        singleNext = child
                                    } else {
                                        val q =
                                            pending ?: ArrayDeque<CborDataItem>(4).also {
                                                val prev = singleNext
                                                if (prev != null) {
                                                    it.addLast(prev)
                                                    singleNext = null
                                                }
                                                pending = it
                                            }
                                        q.addLast(child)
                                    }
                                }
                            }
                        } else {
                            val children = current.rawListOrNull()!!
                            for (i in 0 until children.size) {
                                val child = children[i]
                                if (child.canPropagateInvalidation() && child.addCachedParent(current) && child.hasPropagatingChildren()) {
                                    if (singleNext == null && pending == null) {
                                        singleNext = child
                                    } else {
                                        val q =
                                            pending ?: ArrayDeque<CborDataItem>(4).also {
                                                val prev = singleNext
                                                if (prev != null) {
                                                    it.addLast(prev)
                                                    singleNext = null
                                                }
                                                pending = it
                                            }
                                        q.addLast(child)
                                    }
                                }
                            }
                        }
                    }
                }
                is CborMap -> {
                    val lazy = current.lazyStorageOrNull()
                    if (lazy == null || lazy.isMaterialized) {
                        val backing = current.mapStorageOrNull()
                        if (backing is CanonicalMap) {
                            backing.addEnclosingWrapper(current)
                        }
                        val pairs = current.internalEntryPairs()
                        if (pairs != null) {
                            for (i in 0 until pairs.size) {
                                val (k, v) = pairs[i]
                                if (k.canPropagateInvalidation() && k.addCachedParent(current) && k.hasPropagatingChildren()) {
                                    if (singleNext == null && pending == null) {
                                        singleNext = k
                                    } else {
                                        val q =
                                            pending ?: ArrayDeque<CborDataItem>(4).also {
                                                val prev = singleNext
                                                if (prev != null) {
                                                    it.addLast(prev)
                                                    singleNext = null
                                                }
                                                pending = it
                                            }
                                        q.addLast(k)
                                    }
                                }
                                if (v.canPropagateInvalidation() && v.addCachedParent(current) && v.hasPropagatingChildren()) {
                                    if (singleNext == null && pending == null) {
                                        singleNext = v
                                    } else {
                                        val q =
                                            pending ?: ArrayDeque<CborDataItem>(4).also {
                                                val prev = singleNext
                                                if (prev != null) {
                                                    it.addLast(prev)
                                                    singleNext = null
                                                }
                                                pending = it
                                            }
                                        q.addLast(v)
                                    }
                                }
                            }
                        } else {
                            val kvs = current.flatKvsOrNull()
                            if (kvs != null) {
                                var i = 0
                                while (i < kvs.size) {
                                    val child = kvs[i]
                                    if (child.canPropagateInvalidation() && child.addCachedParent(current) && child.hasPropagatingChildren()) {
                                        if (singleNext == null && pending == null) {
                                            singleNext = child
                                        } else {
                                            val q =
                                                pending ?: ArrayDeque<CborDataItem>(4).also {
                                                    val prev = singleNext
                                                    if (prev != null) {
                                                        it.addLast(prev)
                                                        singleNext = null
                                                    }
                                                    pending = it
                                                }
                                            q.addLast(child)
                                        }
                                    }
                                    i++
                                }
                            } else if (backing is CanonicalMap && backing.hasCleanSnapshot()) {
                                val snapKeys = backing.cleanSnapshotKeysOrNull()!!
                                val snapVals = backing.cleanSnapshotValuesOrNull()!!
                                val snapCount = backing.cleanSnapshotCount()
                                for (i in 0 until snapCount) {
                                    val k = snapKeys[i]!!
                                    val v = snapVals[i]!!
                                    if (k.canPropagateInvalidation() && k.addCachedParent(current) && k.hasPropagatingChildren()) {
                                        if (singleNext == null && pending == null) {
                                            singleNext = k
                                        } else {
                                            val q =
                                                pending ?: ArrayDeque<CborDataItem>(4).also {
                                                    val prev = singleNext
                                                    if (prev != null) {
                                                        it.addLast(prev)
                                                        singleNext = null
                                                    }
                                                    pending = it
                                                }
                                            q.addLast(k)
                                        }
                                    }
                                    if (v.canPropagateInvalidation() && v.addCachedParent(current) && v.hasPropagatingChildren()) {
                                        if (singleNext == null && pending == null) {
                                            singleNext = v
                                        } else {
                                            val q =
                                                pending ?: ArrayDeque<CborDataItem>(4).also {
                                                    val prev = singleNext
                                                    if (prev != null) {
                                                        it.addLast(prev)
                                                        singleNext = null
                                                    }
                                                    pending = it
                                                }
                                            q.addLast(v)
                                        }
                                    }
                                }
                            } else if (backing != null && backing.isNotEmpty()) {
                                for ((k, v) in backing) {
                                    if (k.canPropagateInvalidation() && k.addCachedParent(current) && k.hasPropagatingChildren()) {
                                        if (singleNext == null && pending == null) {
                                            singleNext = k
                                        } else {
                                            val q =
                                                pending ?: ArrayDeque<CborDataItem>(4).also {
                                                    val prev = singleNext
                                                    if (prev != null) {
                                                        it.addLast(prev)
                                                        singleNext = null
                                                    }
                                                    pending = it
                                                }
                                            q.addLast(k)
                                        }
                                    }
                                    if (v.canPropagateInvalidation() && v.addCachedParent(current) && v.hasPropagatingChildren()) {
                                        if (singleNext == null && pending == null) {
                                            singleNext = v
                                        } else {
                                            val q =
                                                pending ?: ArrayDeque<CborDataItem>(4).also {
                                                    val prev = singleNext
                                                    if (prev != null) {
                                                        it.addLast(prev)
                                                        singleNext = null
                                                    }
                                                    pending = it
                                                }
                                            q.addLast(v)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                is CborByteString -> {
                    val children = current.rawChunks
                    if (children != null && (children !is LazySliceByteChunkList || children.isMaterialized)) {
                        for (i in 0 until children.size) {
                            val child = children[i]
                            if (child.canPropagateInvalidation() && child.addCachedParent(current) && child.hasPropagatingChildren()) {
                                if (singleNext == null && pending == null) {
                                    singleNext = child
                                } else {
                                    val q =
                                        pending ?: ArrayDeque<CborDataItem>(4).also {
                                            val prev = singleNext
                                            if (prev != null) {
                                                it.addLast(prev)
                                                singleNext = null
                                            }
                                            pending = it
                                        }
                                    q.addLast(child)
                                }
                            }
                        }
                    }
                }
                else -> {}
            }
            val next = singleNext
            if (next != null) {
                current = next
                singleNext = null
            } else {
                val queue = pending
                if (queue == null || queue.isEmpty()) break
                current = queue.removeFirst()
            }
        }
    }

    private fun propagateDroppedDuplicateSliceHazard() {
        var queue: ArrayDeque<CborDataItem>? = null
        val selfPeers = sharedPeersOrNull()
        if (selfPeers != null) {
            for (i in 0 until selfPeers.size) {
                val peer = selfPeers[i]
                if ((peer.flags and FLAG_DROPPED_DUPLICATE_SLICE_HAZARD) == 0) {
                    peer.flags = peer.flags or FLAG_DROPPED_DUPLICATE_SLICE_HAZARD
                    val q = queue ?: ArrayDeque<CborDataItem>(selfPeers.size).also { queue = it }
                    q.addLast(peer)
                }
            }
        }
        val initial = parentStateOrNull()
        if (initial != null) {
            queue = collectDroppedDuplicateHazardParents(initial, queue)
        }
        while (queue != null && queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val peers = cur.sharedPeersOrNull()
            if (peers != null) {
                for (i in 0 until peers.size) {
                    val peer = peers[i]
                    if ((peer.flags and FLAG_DROPPED_DUPLICATE_SLICE_HAZARD) == 0) {
                        peer.flags = peer.flags or FLAG_DROPPED_DUPLICATE_SLICE_HAZARD
                        queue.addLast(peer)
                    }
                }
            }
            val st = cur.parentStateOrNull()
            if (st != null) {
                queue = collectDroppedDuplicateHazardParents(st, queue)
            }
        }
    }

    private fun collectDroppedDuplicateHazardParents(
        state: Any,
        queue: ArrayDeque<CborDataItem>?,
    ): ArrayDeque<CborDataItem>? {
        val parents: Any? = if (state is ContainerAux) state.cachedParents else state
        var q = queue
        when (parents) {
            is CanonicalMap -> parents.markKeysDirty()
            is CborDataItem -> {
                if ((parents.flags and FLAG_DROPPED_DUPLICATE_SLICE_HAZARD) == 0) {
                    parents.flags = parents.flags or FLAG_DROPPED_DUPLICATE_SLICE_HAZARD
                    val targetQueue = q ?: ArrayDeque<CborDataItem>(4).also { q = it }
                    targetQueue.addLast(parents)
                }
            }
            is ArrayList<*> -> {
                for (i in 0 until parents.size) {
                    when (val p = parents[i]) {
                        is CanonicalMap -> p.markKeysDirty()
                        is CborDataItem -> {
                            if ((p.flags and FLAG_DROPPED_DUPLICATE_SLICE_HAZARD) == 0) {
                                p.flags = p.flags or FLAG_DROPPED_DUPLICATE_SLICE_HAZARD
                                val targetQueue = q ?: ArrayDeque<CborDataItem>(parents.size).also { q = it }
                                targetQueue.addLast(p)
                            }
                        }
                    }
                }
            }
        }
        return q
    }

    private fun notifyEnclosingCanonicalMapsOnLock() {
        val initial = parentStateOrNull() ?: return
        var queue: ArrayDeque<CborDataItem>? = null
        queue = collectLockNotificationParents(initial, queue)
        while (queue != null && queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val st = cur.parentStateOrNull()
            if (st != null) {
                queue = collectLockNotificationParents(st, queue)
            }
        }
    }

    private fun collectLockNotificationParents(
        state: Any,
        queue: ArrayDeque<CborDataItem>?,
    ): ArrayDeque<CborDataItem>? {
        val parents: Any? = if (state is ContainerAux) state.cachedParents else state
        var q = queue
        when (parents) {
            is CanonicalMap -> parents.markKeysDirty()
            is CborDataItem -> {
                val targetQueue = q ?: ArrayDeque<CborDataItem>(4).also { q = it }
                targetQueue.addLast(parents)
            }
            is ArrayList<*> -> {
                for (i in 0 until parents.size) {
                    when (val p = parents[i]) {
                        is CanonicalMap -> p.markKeysDirty()
                        is CborDataItem -> {
                            val targetQueue = q ?: ArrayDeque<CborDataItem>(parents.size).also { q = it }
                            targetQueue.addLast(p)
                        }
                    }
                }
            }
        }
        return q
    }

    @JvmSynthetic
    internal fun invalidateCachedHashesAndCanonicalKeys() {
        val peers = sharedPeersOrNull()
        if (peers == null) {
            val firstState = parentStateOrNull() ?: return
            var curParents: Any? = if (firstState is ContainerAux) firstState.cachedParents else firstState
            if (curParents == null) return
            var hops = 0
            while (curParents != null && hops < 64) {
                when (curParents) {
                    is CanonicalMap -> {
                        curParents.markKeysDirty()
                        return
                    }
                    is CborDataItem -> {
                        if (curParents.sharedPeersOrNull() != null) break
                        clearHashStateOnly(curParents)
                        val nextState = curParents.parentStateOrNull()
                        curParents = if (nextState is ContainerAux) nextState.cachedParents else nextState
                        hops++
                    }
                    else -> break
                }
            }
            if (curParents == null) return
        }
        invalidateCachedHashesSlow()
    }

    private fun clearHashStateOnly(node: CborDataItem) {
        node.flags = node.flags and FLAG_HAS_CACHED_HASH.inv()
        when (node) {
            is CborArray -> node.clearCachedHash()
            is CborMap -> {
                node.clearCachedHash()
                node.clearPlainKeyCache()
            }
            is CborByteString -> node.clearCachedHash()
            else -> {}
        }
    }

    private fun invalidateCachedHashesSlow() {
        val visited = java.util.IdentityHashMap<CborDataItem, Boolean>(8)
        val queue = ArrayDeque<CborDataItem>(8)
        visited[this] = java.lang.Boolean.TRUE
        queue.addLast(this)
        val selfPeers = sharedPeersOrNull()
        if (selfPeers != null) {
            for (i in 0 until selfPeers.size) {
                val peer = selfPeers[i]
                if (peer !== this) {
                    if (peer is CborByteString && !peer.chunked) {
                        peer.markBufferEscapedFromPeer()
                    }
                    if (visited.put(peer, java.lang.Boolean.TRUE) == null) {
                        queue.addLast(peer)
                    }
                }
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            clearHashStateOnly(current)
            val peers = current.sharedPeersOrNull()
            if (peers != null) {
                for (i in 0 until peers.size) {
                    val peer = peers[i]
                    if (visited.put(peer, java.lang.Boolean.TRUE) == null) {
                        queue.addLast(peer)
                    }
                }
            }
            val state = current.parentStateOrNull()
            val parents: Any? = if (state is ContainerAux) state.cachedParents else state
            when (parents) {
                null -> {}
                is CanonicalMap -> parents.markKeysDirty()
                is CborDataItem -> {
                    if (visited.put(parents, java.lang.Boolean.TRUE) == null) {
                        queue.addLast(parents)
                    }
                }
                is ArrayList<*> -> {
                    for (i in 0 until parents.size) {
                        when (val p = parents[i]) {
                            is CanonicalMap -> p.markKeysDirty()
                            is CborDataItem -> {
                                if (visited.put(p, java.lang.Boolean.TRUE) == null) {
                                    queue.addLast(p)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @JvmSynthetic
    internal fun invalidateCbor() {
        val peers = sharedPeersOrNull()
        if (!hasLocalOrParentState() && peers == null) return
        var queue: ArrayDeque<CborDataItem>? = null
        queue = clearNodeAndCollect(this, queue)
        if (peers != null) {
            for (i in 0 until peers.size) {
                val peer = peers[i]
                if (peer !== this && peer.hasLocalOrParentState()) {
                    queue = clearNodeAndCollect(peer, queue)
                }
            }
        }
        if (queue != null) {
            drainInvalidationQueue(queue)
        }
    }

    private fun clearNodeAndCollect(
        node: CborDataItem,
        queue: ArrayDeque<CborDataItem>?,
    ): ArrayDeque<CborDataItem>? {
        val state = node.parentStateOrNull()
        val parents: Any? =
            when (state) {
                is CborDataItem, is CanonicalMap -> {
                    node.setParentState(null)
                    state
                }
                is ContainerAux -> {
                    val p = state.cachedParents
                    state.cachedParents = null
                    p
                }
                else -> null
            }
        node.flags = node.flags and (FLAG_RAW_SLICE_LOCKED or FLAG_HAS_CACHED_HASH or FLAG_DROPPED_DUPLICATE_SLICE_HAZARD).inv()
        node.clearRawWire()
        when (node) {
            is CborArray -> {
                node.clearCachedHash()
                node.headerWidthIndicator = -1
            }
            is CborMap -> {
                node.clearCachedHash()
                node.clearPlainKeyCache()
                node.headerWidthIndicator = -1
            }
            is CborByteString -> {
                node.clearCachedHash()
            }
            else -> {}
        }
        var q = queue
        when (parents) {
            null -> {}
            is CanonicalMap -> parents.markKeysDirty()
            is CborDataItem -> {
                if (parents.hasLocalOrParentState() || parents.sharedPeersOrNull() != null) {
                    val targetQueue = q ?: ArrayDeque<CborDataItem>(4).also { q = it }
                    targetQueue.addLast(parents)
                }
            }
            is ArrayList<*> -> {
                for (i in 0 until parents.size) {
                    when (val parent = parents[i]) {
                        is CanonicalMap -> parent.markKeysDirty()
                        is CborDataItem -> {
                            if (parent.hasLocalOrParentState() || parent.sharedPeersOrNull() != null) {
                                val targetQueue = q ?: ArrayDeque<CborDataItem>(parents.size).also { q = it }
                                targetQueue.addLast(parent)
                            }
                        }
                    }
                }
            }
        }
        return q
    }

    private fun drainInvalidationQueue(queue: ArrayDeque<CborDataItem>) {
        var q: ArrayDeque<CborDataItem>? = queue
        while (q != null && q.isNotEmpty()) {
            val current = q.removeFirst()
            if (current.hasLocalOrParentState()) {
                q = clearNodeAndCollect(current, q)
            }
            val peers = current.sharedPeersOrNull()
            if (peers != null) {
                for (i in 0 until peers.size) {
                    val peer = peers[i]
                    if (peer.hasLocalOrParentState()) {
                        q = clearNodeAndCollect(peer, q)
                    }
                }
            }
        }
    }

    @JvmSynthetic
    internal fun headerAdditionalInfo(): AdditionalInfo = additionalInfo

    @JvmSynthetic
    internal inline fun encodedItemSize(bodySize: () -> ULong): ULong {
        val tagLength = tag?.encodedSize() ?: 0uL
        return (rawByteSizeOrNull()?.toULong() ?: bodySize()) + tagLength
    }

    @JvmSynthetic
    internal fun writeDefiniteHeader(
        buf: LongByteBuffer,
        argument: ULong,
        info: AdditionalInfo = additionalInfo,
    ) {
        CborModelBufferEncoder.writeDefiniteHeaderToBuffer(buf, majorType.value, argument, info, this)
    }

    /**
     * Compares this data item with [other] by runtime type, [majorType], and enclosing [tag] chain.
     *
     * Subclasses override this method to also compare their payload values.
     *
     * @param other Object to compare against.
     * @return `true` if [other] has the same runtime class, [majorType], and [tag] chain.
     */
    override fun equals(other: Any?): Boolean = this === other || (other is CborDataItem && headerEquals(other))

    @JvmSynthetic
    internal fun headerEquals(other: CborDataItem): Boolean {
        if (javaClass != other.javaClass || majorType != other.majorType) return false
        var left = tag
        var right = other.tag
        while (left != null && right != null) {
            if (left.ulongValue != right.ulongValue) return false
            left = left.tag
            right = right.tag
        }
        return left == null && right == null
    }

    /**
     * Computes a hash code from this data item's [majorType] and enclosing [tag] chain.
     *
     * Subclasses override this method to also incorporate their payload values.
     *
     * @return Hash code consistent with [equals].
     */
    override fun hashCode(): Int = headerHashCode()

    /**
     * Formats this CBOR data item in RFC 8949 Section 8 diagnostic notation without interpreting bignums (`interpretBignums = false`).
     *
     * Unlike [toDiagnosticNotation] (which defaults to `interpretBignums = true` and formats minimal
     * `Tag 2`/`Tag 3` bignums as decimal integers), this method renders bignums explicitly as tagged
     * byte strings. When [includeEncodingIndicators] is `true`, emits RFC 8949 Section 8.1 encoding
     * indicators (`_0` through `_3` for non-preferred definite widths and `_1` through `_3` for IEEE
     * 754 float widths). Non-canonical NaN payloads render as `float'...'`, cyclic container references
     * render as `[...]` or `{...}`, and empty indefinite-length strings render as `''_` or `""_`.
     *
     * @param includeEncodingIndicators Whether to emit RFC 8949 Section 8.1 encoding width indicators.
     * @return RFC 8949 diagnostic notation string for this item.
     */
    @JvmOverloads
    public fun toDiagnosticString(includeEncodingIndicators: Boolean = true): String =
        formatCborDiagnostic(this, includeEncodingIndicators = includeEncodingIndicators)

    /**
     * Formats this data item in RFC 8949 Section 8 diagnostic notation via [toDiagnosticString] with encoding indicators enabled.
     *
     * @return Diagnostic notation string for this item.
     */
    override fun toString(): String = toDiagnosticString(includeEncodingIndicators = true)

    @JvmSynthetic
    internal fun headerHashCode(): Int {
        var result = majorType.value
        var current = tag
        while (current != null) {
            result = 31 * result + current.ulongValue.hashCode()
            current = current.tag
        }
        return result
    }
}

/**
 * Whether this item's parsed wire slice is locked for verbatim emission across all encoder configurations.
 *
 * When `true`, encoders emit the retained wire bytes verbatim even when
 * [technology.westberg.kotlinx.cbor.CborEncoderConfig.retainParsedSlices] is `false` or a canonical
 * mode is active, until invalidated by container mutation.
 */
public val CborDataItem.isRawSliceLocked: Boolean
    get() = checkRawSliceLocked()

/**
 * Locks this item's retained wire slice so encoders emit its exact parsed CBOR bytes verbatim until mutation.
 *
 * Has no effect if this item was constructed in memory without a complete parsed wire slice.
 *
 * @return This item instance.
 */
public fun <T : CborDataItem> T.lockRawSlice(): T {
    markRawSliceLocked()
    return this
}

@JvmSynthetic
internal fun CborDataItem.hasDroppedDuplicateSliceHazard(): Boolean {
    if ((flags and FLAG_DROPPED_DUPLICATE_SLICE_HAZARD) != 0) return true
    return when (this) {
        is CborArray -> lazyStorageOrNull()?.mayContainDroppedDuplicates == true
        is CborMap -> lazyStorageOrNull()?.mayContainDroppedDuplicates == true
        else -> false
    }
}

@JvmSynthetic
internal fun CborDataItem.resolveDroppedDuplicateSliceHazard(): Boolean {
    if ((flags and FLAG_DROPPED_DUPLICATE_SLICE_HAZARD) != 0) return true
    val needsCheck =
        when (this) {
            is CborArray -> {
                val lazy = lazyStorageOrNull()
                lazy != null && lazy.tracksDroppedDuplicatePolicy && !lazy.droppedDuplicateChecked
            }
            is CborMap -> {
                val lazy = lazyStorageOrNull()
                lazy != null && lazy.tracksDroppedDuplicatePolicy && !lazy.droppedDuplicateChecked
            }
            else -> false
        }
    if (!needsCheck) return false
    return resolveDroppedDuplicateSubtreeSlow(this)
}

private class DroppedDupResolveFrame(
    val container: CborDataItem,
    val lazyList: LazySliceMutableList?,
    val lazyMap: LazySliceMutableMap?,
    val arrayItems: List<CborDataItem>?,
    val mapEntries: Iterator<Map.Entry<CborDataItem, CborDataItem>>?,
) {
    var index: Int = 0
    var pendingValue: CborDataItem? = null
    var hasHazard: Boolean = (container.flags and FLAG_DROPPED_DUPLICATE_SLICE_HAZARD) != 0
}

private fun createDroppedDupResolveFrame(container: CborDataItem): DroppedDupResolveFrame =
    when (container) {
        is CborArray -> {
            val lazy = container.lazyStorageOrNull()
            val items = lazy?.ensureMaterialized() ?: container.rawListOrNull()
            DroppedDupResolveFrame(container, lazy, null, items, null)
        }
        is CborMap -> {
            val lazy = container.lazyStorageOrNull()
            val map = lazy?.ensureMaterialized() ?: container.mapStorageOrNull()
            DroppedDupResolveFrame(container, null, lazy, null, map?.entries?.iterator())
        }
        else -> error("Unexpected non-container in createDroppedDupResolveFrame")
    }

private fun resolveDroppedDuplicateSubtreeSlow(root: CborDataItem): Boolean {
    val stack = ArrayDeque<DroppedDupResolveFrame>()
    stack.addLast(createDroppedDupResolveFrame(root))
    while (stack.isNotEmpty()) {
        val top = stack.last()
        val nextChild: CborDataItem? =
            if (top.pendingValue != null) {
                val v = top.pendingValue
                top.pendingValue = null
                v
            } else if (top.arrayItems != null) {
                val idx = top.index
                if (idx < top.arrayItems.size) {
                    top.index = idx + 1
                    top.arrayItems[idx]
                } else {
                    null
                }
            } else if (top.mapEntries != null && top.mapEntries.hasNext()) {
                val entry = top.mapEntries.next()
                top.pendingValue = entry.value
                entry.key
            } else {
                null
            }
        if (nextChild == null) {
            stack.removeLast()
            top.lazyList?.droppedDuplicateChecked = true
            top.lazyMap?.droppedDuplicateChecked = true
            if (top.hasHazard) {
                top.container.droppedDuplicateSliceHazard = true
                if (stack.isNotEmpty()) {
                    stack.last().hasHazard = true
                }
            }
            continue
        }
        if ((nextChild.flags and FLAG_DROPPED_DUPLICATE_SLICE_HAZARD) != 0) {
            top.hasHazard = true
            continue
        }
        when (nextChild) {
            is CborArray -> {
                val lazy = nextChild.lazyStorageOrNull()
                if (lazy != null && lazy.tracksDroppedDuplicatePolicy && !lazy.droppedDuplicateChecked) {
                    stack.addLast(createDroppedDupResolveFrame(nextChild))
                }
            }
            is CborMap -> {
                val lazy = nextChild.lazyStorageOrNull()
                if (lazy != null && lazy.tracksDroppedDuplicatePolicy && !lazy.droppedDuplicateChecked) {
                    stack.addLast(createDroppedDupResolveFrame(nextChild))
                }
            }
            else -> {}
        }
    }
    return (root.flags and FLAG_DROPPED_DUPLICATE_SLICE_HAZARD) != 0
}

@JvmSynthetic
internal fun CborDataItem.canEmitLockedRawSlice(): Boolean =
    isRawSliceLocked && !resolveDroppedDuplicateSliceHazard()
