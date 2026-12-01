package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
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
internal const val FLAG_VERIFIED_IMMUTABLE_PLAIN_KEYS: Int = 1 shl 10
internal const val FLAG_UPDATING_RAW_PAIRS: Int = 1 shl 11
internal const val PARSED_DEPTH_SHIFT: Int = 12
internal const val PARSED_DEPTH_MASK: Int = 0xFFFFF

internal open class ContainerAux(
    var cachedParents: Any? = null,
    var sharedPeers: ArrayList<CborDataItem>? = null,
    var cachedHash: Int = 0,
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
        get() = (parentStateOrNull() as? ContainerAux)?.cachedHash ?: 0
        set(value) {
            ensureContainerAux().cachedHash = value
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
        if (hasCompleteRawSlice()) {
            rawSliceLocked = true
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
        return state is CborDataItem || (state is ContainerAux && state.cachedParents != null)
    }

    @JvmSynthetic
    internal fun addCachedParent(parent: CborDataItem): Boolean =
        when (val state = parentStateOrNull()) {
            null -> {
                setParentState(parent)
                true
            }
            is CborDataItem -> {
                if (state === parent) {
                    false
                } else {
                    val list = ArrayList<CborDataItem>(2)
                    list.add(state)
                    list.add(parent)
                    val aux = ensureContainerAux()
                    aux.cachedParents = list
                    true
                }
            }
            is ContainerAux -> {
                when (val existing = state.cachedParents) {
                    null -> {
                        state.cachedParents = parent
                        true
                    }
                    is CborDataItem -> {
                        if (existing === parent) {
                            false
                        } else {
                            val list = ArrayList<CborDataItem>(2)
                            list.add(existing)
                            list.add(parent)
                            state.cachedParents = list
                            true
                        }
                    }
                    is ArrayList<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        val list = existing as ArrayList<CborDataItem>
                        var duplicate = false
                        for (i in 0 until list.size) {
                            if (list[i] === parent) {
                                duplicate = true
                                break
                            }
                        }
                        if (duplicate) {
                            false
                        } else {
                            list.add(parent)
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
                is CborDataItem -> {
                    node.setParentState(null)
                    state
                }
                is ContainerAux -> {
                    val p = state.cachedParents
                    state.cachedParents = null
                    state.cachedHash = 0
                    p
                }
                else -> null
            }
        node.flags = node.flags and (FLAG_RAW_SLICE_LOCKED or FLAG_HAS_CACHED_HASH).inv()
        node.clearRawWire()
        if (node is CborArray) {
            node.headerWidthIndicator = -1
        } else if (node is CborMap) {
            node.verifiedImmutablePlainKeys = false
            node.headerWidthIndicator = -1
        }
        var q = queue
        when (parents) {
            null -> {}
            is CborDataItem -> {
                if (parents.hasLocalOrParentState() || parents.sharedPeersOrNull() != null) {
                    val targetQueue = q ?: ArrayDeque<CborDataItem>(4).also { q = it }
                    targetQueue.addLast(parents)
                }
            }
            is ArrayList<*> -> {
                @Suppress("UNCHECKED_CAST")
                val list = parents as ArrayList<CborDataItem>
                for (i in 0 until list.size) {
                    val parent = list[i]
                    if (parent.hasLocalOrParentState() || parent.sharedPeersOrNull() != null) {
                        val targetQueue = q ?: ArrayDeque<CborDataItem>(list.size).also { q = it }
                        targetQueue.addLast(parent)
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

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var parsedDepth: Int
        get() = (flags ushr PARSED_DEPTH_SHIFT) and PARSED_DEPTH_MASK
        set(value) {
            val clamped = value.coerceIn(0, PARSED_DEPTH_MASK)
            flags = (flags and (PARSED_DEPTH_MASK shl PARSED_DEPTH_SHIFT).inv()) or (clamped shl PARSED_DEPTH_SHIFT)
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
