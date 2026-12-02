package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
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
internal const val FLAG_UPDATING_RAW_PAIRS: Int = 1 shl 11

internal open class ContainerAux(
    var cachedParents: Any? = null,
    var sharedPeers: ArrayList<CborDataItem>? = null,
)

/**
 * Represents a CBOR data item. This class is the base class for all CBOR data items. It contains the major type and
 * tag of the data item. The [encodeCbor] method is used to encode the data item to a CBOR byte array.
 */
public sealed class CborDataItem protected constructor(
    majorType: CborMajorType,
    public val tag: CborTag? = null,
    @Suppress("UNUSED_PARAMETER") rawSlice: Any? = null,
) {
    @JvmField
    @JvmSynthetic
    internal var flags: Int = majorType.value and MAJOR_TYPE_MASK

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
     * Encodes the data item to a CBOR byte array. If a buffer is provided, the data item will be encoded into
     * that buffer. If no buffer is provided, a new one will be allocated and re-allocated as needed. There
     * are performance benefits to providing a memory segment, so it is recommended to provide one if possible.
     */
    @Throws(CborException::class)
    public abstract suspend fun encodeCbor(buffer: LongByteBuffer? = null): LongByteBuffer

    /**
     * Returns the additional information for the data item. This method is used to calculate the additional information
     * in the cbor item header. Usually used to determine how many bytes are needed to encode the length of the data item.
     */
    protected abstract val additionalInfo: AdditionalInfo

    /**
     * Returns the length of the data item in bytes. This method is used to calculate the length of the data item when
     * encoding it to a CBOR byte array.
     */
    @JvmSynthetic
    public abstract fun encodedSize(): ULong

    /**
     * Java-friendly bridge returning the encoded CBOR byte length as a signed 64-bit [Long],
     * or throwing [CborException] if the encoded length exceeds [Long.MAX_VALUE].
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
        this is CborArray || this is CborMap || (this is CborByteString && rawChunks != null)

    private fun hasLocalOrParentState(): Boolean {
        if (hasRawWire || (flags and (FLAG_RAW_SLICE_LOCKED or FLAG_HAS_CACHED_HASH)) != 0) return true
        if ((this is CborArray && headerWidthIndicator >= 0) || (this is CborMap && headerWidthIndicator >= 0)) {
            return true
        }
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
        if (child.canPropagateInvalidation() && child.addCachedParent(root) && !child.hasRawWire && !child.hasHeaderWidthIndicator()) {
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
        var pending: ArrayDeque<CborDataItem>? = null
        var singleNext: CborDataItem? = null
        var current: CborDataItem = this
        while (true) {
            when (current) {
                is CborArray -> {
                    val arr = current.rawArrayOrNull()
                    if (arr != null) {
                        for (i in 0 until arr.size) {
                            val child = arr[i]
                            if (child.canPropagateInvalidation() && child.addCachedParent(current)) {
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
                            if (child.canPropagateInvalidation() && child.addCachedParent(current)) {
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
                is CborMap -> {
                    val backing = current.mapStorageOrNull()
                    if (backing is CanonicalMap) {
                        backing.addEnclosingWrapper(current)
                    }
                    val pairs = current.internalEntryPairs()
                    if (pairs != null) {
                        for (i in 0 until pairs.size) {
                            val (k, v) = pairs[i]
                            if (k.canPropagateInvalidation() && k.addCachedParent(current)) {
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
                            if (v.canPropagateInvalidation() && v.addCachedParent(current)) {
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
                                if (child.canPropagateInvalidation() && child.addCachedParent(current)) {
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
                                if (k.canPropagateInvalidation() && k.addCachedParent(current)) {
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
                                if (v.canPropagateInvalidation() && v.addCachedParent(current)) {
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
                                if (k.canPropagateInvalidation() && k.addCachedParent(current)) {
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
                                if (v.canPropagateInvalidation() && v.addCachedParent(current)) {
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
                is CborByteString -> {
                    val children = current.rawChunks
                    if (children != null) {
                        for (i in 0 until children.size) {
                            val child = children[i]
                            if (child.canPropagateInvalidation() && child.addCachedParent(current)) {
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
        node.flags = node.flags and (FLAG_RAW_SLICE_LOCKED or FLAG_HAS_CACHED_HASH).inv()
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
    internal suspend inline fun encodeItem(
        buffer: LongByteBuffer?,
        encodeBody: (LongByteBuffer) -> Unit,
    ): LongByteBuffer {
        val buf = buffer ?: LongByteBuffer.allocate(encodedSize().toLong())
        tag?.encodeCbor(buf)?.let { advanceWriteCursor(buf) }
        val snapshot = cborSnapshot()
        if (snapshot != null) {
            buf.put(snapshot.asLongByteBuffer())
        } else {
            encodeBody(buf)
        }
        return buf.flip()
    }

    @JvmSynthetic
    internal fun writeDefiniteHeader(
        buf: LongByteBuffer,
        argument: ULong,
        info: AdditionalInfo = additionalInfo,
    ) {
        val majorBits = majorType.value shl 5
        when (info) {
            AdditionalInfo.DIRECT -> buf.put((majorBits or (argument.toInt() and 0x1f)).toByte())
            AdditionalInfo.ONE_BYTE -> {
                buf.put((majorBits or AdditionalInfo.ONE_BYTE.value).toByte())
                buf.put(argument.toByte())
            }
            AdditionalInfo.TWO_BYTES -> {
                buf.put((majorBits or AdditionalInfo.TWO_BYTES.value).toByte())
                buf.putShort(argument.toShort())
            }
            AdditionalInfo.FOUR_BYTES -> {
                buf.put((majorBits or AdditionalInfo.FOUR_BYTES.value).toByte())
                buf.putInt(argument.toInt())
            }
            AdditionalInfo.EIGHT_BYTES -> {
                buf.put((majorBits or AdditionalInfo.EIGHT_BYTES.value).toByte())
                buf.putLong(argument.toLong())
            }
            AdditionalInfo.INDEFINITE,
            AdditionalInfo.RESERVED -> {
                val typeName = javaClass.simpleName.ifEmpty { javaClass.superclass?.simpleName ?: "CborDataItem" }
                throw CborException("Invalid additional info for $typeName")
            }
        }
    }

    @JvmSynthetic
    internal fun writeDefiniteBytes(
        buf: LongByteBuffer,
        payload: LongByteBuffer,
    ) {
        writeDefiniteHeader(buf, payload.limit.toULong())
        buf.put(payload.contentSlice().asLongByteBuffer())
    }

    @JvmSynthetic
    internal fun advanceWriteCursor(buf: LongByteBuffer) {
        buf.position = buf.limit
        buf.limit = buf.capacity
    }

    @JvmSynthetic
    internal suspend fun encodeChild(
        buf: LongByteBuffer,
        child: CborDataItem,
    ) {
        child.encodeCbor(buf)
        advanceWriteCursor(buf)
    }

    @JvmSynthetic
    internal fun writeIndefiniteStart(buf: LongByteBuffer) {
        buf.put(((majorType.value shl 5) or AdditionalInfo.INDEFINITE.value).toByte())
    }

    @JvmSynthetic
    internal fun writeBreak(buf: LongByteBuffer) {
        buf.put(((CborMajorType.OTHER.value shl 5) or AdditionalInfo.INDEFINITE.value).toByte())
    }

    @JvmSynthetic
    internal inline fun writeIndefinite(
        buf: LongByteBuffer,
        writeItems: () -> Unit,
    ) {
        writeIndefiniteStart(buf)
        writeItems()
        writeBreak(buf)
    }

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

    override fun hashCode(): Int = headerHashCode()

    /**
     * Formats this CBOR data item in RFC 8949 Section 8 diagnostic notation.
     *
     * When [includeEncodingIndicators] is `true`, emits RFC 8949 Section 8.1 encoding indicators
     * (`_0`..`_3` for non-preferred definite widths and `_1`..`_3` for IEEE 754 float widths).
     */
    @JvmOverloads
    public fun toDiagnosticString(includeEncodingIndicators: Boolean = true): String =
        formatCborDiagnostic(this, includeEncodingIndicators = includeEncodingIndicators)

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
 * Whether this item's parsed wire slice is locked for verbatim emission across all encoder configurations
 * (including `retainParsedSlices = false` and canonical modes) until invalidated by container mutation.
 */
public val CborDataItem.isRawSliceLocked: Boolean
    get() = checkRawSliceLocked()

/**
 * Locks this item's retained wire slice so encoders emit its exact parsed CBOR bytes verbatim
 * until this item or one of its mutable descendants is modified, and returns this item.
 *
 * Has no effect if this item was constructed in memory without a complete parsed wire slice.
 */
public fun <T : CborDataItem> T.lockRawSlice(): T {
    markRawSliceLocked()
    return this
}
