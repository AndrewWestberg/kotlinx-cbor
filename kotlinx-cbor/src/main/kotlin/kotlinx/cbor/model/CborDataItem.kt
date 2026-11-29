package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.ktx.readByte
import java.lang.foreign.MemorySegment

/**
 * Represents a CBOR data item. This class is the base class for all CBOR data items. It contains the major type and
 * tag of the data item. The [encodeCbor] method is used to encode the data item to a CBOR byte array.
 */
public sealed class CborDataItem protected constructor(
    public val majorType: CborMajorType,
    public val tag: CborTag? = null,
    rawSlice: Any? = null,
) {
    private var rawWire: Any? = sanitizeRawWire(rawSlice)

    @get:JvmSynthetic
    internal val hasRawWire: Boolean
        get() = rawWire != null

    @JvmSynthetic
    internal fun isMultiSlabRawWire(): Boolean = rawWire is MultiSlabSlice

    @JvmSynthetic
    internal fun rawWireOrNull(): Any? = rawWire

    @JvmSynthetic
    internal fun rawByteSizeOrNull(): Long? =
        when (val w = rawWire) {
            is MemorySegment -> w.byteSize()
            is MultiSlabSlice -> w.byteLength
            else -> null
        }

    @JvmSynthetic
    internal fun rawFirstByteOrNull(): Byte? =
        when (val w = rawWire) {
            is MemorySegment -> if (w.byteSize() > 0L) w.readByte(0L) else null
            is MultiSlabSlice -> if (w.byteLength > 0L) w.firstByte else null
            else -> null
        }

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var cbor: MemorySegment?
        get() =
            when (val w = rawWire) {
                null -> null
                is MemorySegment -> w
                is MultiSlabSlice ->
                    w.coalesce().also { coalesced ->
                        if (rawWire === w) {
                            rawWire = coalesced
                        }
                    }
                else -> null
            }
        set(value) {
            rawWire = value
        }

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var rawSliceLocked: Boolean = false

    private var cachedParents: Any? = null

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
    internal fun addCachedParent(parent: CborDataItem): Boolean =
        when (val existing = cachedParents) {
            null -> {
                cachedParents = parent
                true
            }
            is CborDataItem -> {
                if (existing === parent) {
                    false
                } else {
                    val list = ArrayList<CborDataItem>(2)
                    list.add(existing)
                    list.add(parent)
                    cachedParents = list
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

    @JvmSynthetic
    internal fun registerSharedSlicePeer(peer: CborDataItem) {
        if (this === peer) return
        if (hasRawWire || cachedParents != null) {
            peer.addCachedParent(this)
        }
        if (peer.hasRawWire || peer.cachedParents != null) {
            addCachedParent(peer)
        }
    }

    @JvmSynthetic
    internal fun registerCachedSubtree() {
        val root = this
        var pending: ArrayDeque<CborDataItem>? = null

        fun inspectChild(child: CborDataItem) {
            if (child.isMutableContainer() && child.addCachedParent(root) && !child.hasRawWire) {
                val queue = pending ?: ArrayDeque<CborDataItem>().also { pending = it }
                queue.addLast(child)
            }
        }

        fun inspectChildrenOf(container: CborDataItem) {
            when (container) {
                is CborArray -> {
                    val children = container.rawItems
                    for (i in 0 until children.size) {
                        inspectChild(children[i])
                    }
                }
                is CborMap -> {
                    val pairs = container.internalEntryPairs()
                    if (pairs != null) {
                        for (i in 0 until pairs.size) {
                            val (key, value) = pairs[i]
                            inspectChild(key)
                            inspectChild(value)
                        }
                    } else {
                        for ((key, value) in container.rawItems) {
                            inspectChild(key)
                            inspectChild(value)
                        }
                    }
                }
                is CborByteString -> {
                    val children = container.rawChunks
                    if (children != null) {
                        for (i in 0 until children.size) {
                            inspectChild(children[i])
                        }
                    }
                }
                else -> {}
            }
        }

        inspectChildrenOf(root)
        val queue = pending ?: return
        while (queue.isNotEmpty()) {
            inspectChildrenOf(queue.removeFirst())
        }
    }

    @JvmSynthetic
    internal fun invalidateCbor() {
        rawSliceLocked = false
        if (!hasRawWire && cachedParents == null) return
        rawWire = null
        val firstParents = cachedParents ?: return
        cachedParents = null
        if (firstParents is CborDataItem) {
            if (!firstParents.hasRawWire && firstParents.cachedParents == null && !firstParents.rawSliceLocked) return
            val queue = ArrayDeque<CborDataItem>()
            queue.addLast(firstParents)
            drainInvalidationQueue(queue)
            return
        }
        @Suppress("UNCHECKED_CAST")
        val initialList = firstParents as ArrayList<CborDataItem>
        val queue = ArrayDeque<CborDataItem>(initialList.size)
        for (i in 0 until initialList.size) {
            val parent = initialList[i]
            if (parent.hasRawWire || parent.cachedParents != null || parent.rawSliceLocked) {
                queue.addLast(parent)
            }
        }
        if (queue.isNotEmpty()) {
            drainInvalidationQueue(queue)
        }
    }

    private fun drainInvalidationQueue(queue: ArrayDeque<CborDataItem>) {
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val parents = current.cachedParents
            current.rawSliceLocked = false
            current.rawWire = null
            current.cachedParents = null
            when (parents) {
                null -> {}
                is CborDataItem -> {
                    if (parents.hasRawWire || parents.cachedParents != null || parents.rawSliceLocked) {
                        queue.addLast(parents)
                    }
                }
                is ArrayList<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    val list = parents as ArrayList<CborDataItem>
                    for (i in 0 until list.size) {
                        val parent = list[i]
                        if (parent.hasRawWire || parent.cachedParents != null || parent.rawSliceLocked) {
                            queue.addLast(parent)
                        }
                    }
                }
            }
        }
    }

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var parsedDepth: Int = 0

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
