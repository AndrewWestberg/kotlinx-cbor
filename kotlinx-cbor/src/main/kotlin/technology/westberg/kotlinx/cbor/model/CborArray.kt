package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment
import java.math.BigInteger

private const val ARRAY_WIDTH_INDICATOR_SHIFT: Int = 12
private const val ARRAY_WIDTH_INDICATOR_MASK: Int = 0x7 shl ARRAY_WIDTH_INDICATOR_SHIFT

private val DEFAULT_ARRAY_ITEMS_SENTINEL: MutableList<CborDataItem> =
    java.util.Collections.emptyList()

private class ArrayAux(
    cachedParents: Any? = null,
    var chunkWriterFlow: Flow<CborDataItem>? = null,
) : ContainerAux(cachedParents = cachedParents)

/**
 * Mutable CBOR array data item (major type 4) with semantic equality and [MutableList] support.
 *
 * Parsed wire slices are retained on untouched arrays and subtrees, and invalidated across the
 * mutated array and its enclosing ancestors whenever elements are modified. When constructed as an
 * indefinite-length array (`chunked = true`) with an empty initial list and a `chunkWriterFlow`,
 * encoding streams directly from the flow unless already materialized; calling [encodedSize],
 * [equals], [hashCode], typed `add*` overloads, [get]`(Long)`, [getOrNull]`(Long)`, or any typed
 * `get*` / `get*OrNull` getter materializes the flow once via `runBlocking` into the backing list.
 *
 * Element access contracts:
 * - [get]`(Int)` and [get]`(Long)` throw [IndexOutOfBoundsException] for negative or out-of-range indices.
 * - [getOrNull]`(Long)` returns `null` for negative or out-of-range indices.
 * - Strict typed getters (`getBoolean`, `getInt`, `getString`, and peers) throw [CborException] on
 *   out-of-bounds indices, type mismatches, or numeric range overflows.
 * - Nullable typed getters (`getBooleanOrNull`, `getIntOrNull`, and peers) return `null` when
 *   `index >= size` or when the element is untagged CBOR `null` or `undefined`, and throw
 *   [CborException] on negative indices, type mismatches, or numeric range overflows.
 */
public class CborArray
    private constructor(
        // Either Array<CborDataItem> (exact-size parsed/empty array) or MutableList<CborDataItem>.
        private var rawStorage: Any,
        tag: CborTag?,
        rawSlice: Any?,
        rawWireOffset: Int,
        rawWireLength: Int,
        chunked: Boolean,
        chunkWriterFlow: Flow<CborDataItem>?,
        trustedSlice: Boolean,
        preserveIndefiniteFraming: Boolean = false,
        exclusiveRawItems: Boolean = false,
        skipRegisterCachedSubtree: Boolean = false,
    ) : CborDataItem(CborMajorType.ARRAY, tag, rawSlice), MutableList<CborDataItem> {
        /**
         * Creates a definite-length or indefinite-length [CborArray] with optional streaming `chunkWriterFlow`.
         *
         * Passing `preserveIndefiniteFraming = true` forces `chunked` to `true`. When `chunked` is
         * `true` and `items` is empty, `chunkWriterFlow` is streamed lazily on encode or materialized
         * once on demand by size, equality, typed `add*`, or typed `get*` operations.
         *
         * @param items Initial mutable backing list of array elements.
         * @param tag Optional innermost semantic [CborTag] enclosing this array.
         * @param chunked Whether to encode this array using CBOR indefinite-length framing.
         * @param chunkWriterFlow Optional streaming [Flow] of elements for empty indefinite-length arrays.
         * @param preserveIndefiniteFraming Whether to preserve indefinite-length framing when encoding (forces `chunked` to `true`).
         */
        @JvmOverloads
        public constructor(
            items: MutableList<CborDataItem> = DEFAULT_ARRAY_ITEMS_SENTINEL,
            tag: CborTag? = null,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<CborDataItem>? = null,
            preserveIndefiniteFraming: Boolean = false,
        ) : this(
            if (items === DEFAULT_ARRAY_ITEMS_SENTINEL) ArrayList() else items,
            tag,
            null,
            0,
            -1,
            chunked || preserveIndefiniteFraming,
            if (chunkWriterFlow == null || chunkWriterFlow === emptyFlow<CborDataItem>()) null else chunkWriterFlow,
            trustedSlice = false,
            preserveIndefiniteFraming = preserveIndefiniteFraming,
            exclusiveRawItems = items === DEFAULT_ARRAY_ITEMS_SENTINEL,
        )

        /**
         * Creates a definite-length or indefinite-length [CborArray] without a streaming flow.
         *
         * Passing `preserveIndefiniteFraming = true` forces `chunked` to `true`.
         *
         * @param items Initial mutable backing list of array elements.
         * @param tag Optional innermost semantic [CborTag] enclosing this array.
         * @param chunked Whether to encode this array using CBOR indefinite-length framing.
         * @param preserveIndefiniteFraming Whether to preserve indefinite-length framing when encoding (forces `chunked` to `true`).
         */
        public constructor(
            items: MutableList<CborDataItem>,
            tag: CborTag?,
            chunked: Boolean,
            preserveIndefiniteFraming: Boolean,
        ) : this(
            items = items,
            tag = tag,
            chunked = chunked,
            chunkWriterFlow = null,
            preserveIndefiniteFraming = preserveIndefiniteFraming,
        )

        private var rawWire: Any? = sanitizeRawWire(rawSlice)
        private var wireOffset: Int = rawWireOffset
        private var wireLength: Int = rawWireLength
        private var parentState: Any? = null
        private var cachedHashCode: Int = 0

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
            val sanitized = sanitizeRawWire(wire)
            rawWire = sanitized
            wireOffset = offset
            wireLength = length
            val lazy = rawStorage as? LazySliceMutableList
            if (lazy != null && !lazy.isMaterialized && sanitized != null) {
                lazy.rebaseRawWire(sanitized, offset, length)
            }
        }

        @JvmSynthetic
        internal fun rebaseHeapSlice(
            wire: ByteArray,
            offsetDelta: Int,
        ): Boolean {
            if (rawWire === wire || rawWire == null) return false
            rawWire = wire
            wireOffset += offsetDelta
            val lazy = rawStorage as? LazySliceMutableList
            if (lazy != null && !lazy.isMaterialized) {
                lazy.rebaseHeapSlice(wire, offsetDelta)
                return false
            }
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

        /**
         * Whether this array uses CBOR indefinite-length framing.
         *
         * Indefinite-length arrays are framed with initial byte `0x9f` and terminated by the break
         * stop code `0xff`. Automatically `true` whenever [preserveIndefiniteFraming] is `true`.
         */
        public val chunked: Boolean
            get() = (flags and FLAG_CHUNKED) != 0

        /**
         * Whether encoders must preserve indefinite-length framing on this array (forcing [chunked] to `true`).
         */
        public val preserveIndefiniteFraming: Boolean
            get() = (flags and FLAG_SUBCLASS_EXTRA) != 0

        @get:JvmSynthetic
        internal val exclusiveRawItems: Boolean
            get() = (flags and FLAG_EXCLUSIVE_RAW_ITEMS) != 0

        @JvmSynthetic
        internal fun canCacheHashStorage(): Boolean = exclusiveRawItems

        private var flowCollected: Boolean
            get() = (flags and FLAG_FLOW_COLLECTED) != 0
            set(value) {
                flags = if (value) flags or FLAG_FLOW_COLLECTED else flags and FLAG_FLOW_COLLECTED.inv()
            }

        init {
            var f = flags
            if (chunked) f = f or FLAG_CHUNKED
            if (preserveIndefiniteFraming) f = f or FLAG_SUBCLASS_EXTRA
            if (exclusiveRawItems) f = f or FLAG_EXCLUSIVE_RAW_ITEMS
            flags = f
            if (chunkWriterFlow != null) {
                parentState = ArrayAux(chunkWriterFlow = chunkWriterFlow)
            }
            if (!trustedSlice) {
                val initialSlice = cbor
                if (initialSlice != null) {
                    validateContainerSlice(initialSlice, CborMajorType.ARRAY, chunked, "CborArray")
                }
            }
            if (hasRawWire && !skipRegisterCachedSubtree) {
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
            if (existing is ArrayAux) return existing
            val aux = ArrayAux(cachedParents = existing)
            parentState = aux
            return aux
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
            get() = cachedHashCode
            set(value) {
                cachedHashCode = value
            }

        @JvmSynthetic
        internal fun clearCachedHash() {
            cachedHashCode = 0
        }

        private fun chunkWriterFlowOrNull(): Flow<CborDataItem>? = (parentState as? ArrayAux)?.chunkWriterFlow

        @Suppress("UNCHECKED_CAST")
        @JvmSynthetic
        internal fun rawArrayOrNull(): Array<CborDataItem>? = rawStorage as? Array<CborDataItem>

        @JvmSynthetic
        internal fun lazyStorageOrNull(): LazySliceMutableList? = rawStorage as? LazySliceMutableList

        @Suppress("UNCHECKED_CAST")
        @JvmSynthetic
        internal fun rawListOrNull(): MutableList<CborDataItem>? = rawStorage as? MutableList<CborDataItem>

        @Suppress("UNCHECKED_CAST")
        private fun promoteToMutableList(): MutableList<CborDataItem> {
            val s = rawStorage
            if (s is MutableList<*>) return s as MutableList<CborDataItem>
            val arr = s as Array<CborDataItem>
            val list = ArrayList<CborDataItem>(maxOf(4, arr.size))
            for (i in 0 until arr.size) {
                list.add(arr[i])
            }
            rawStorage = list
            return list
        }

        @get:JvmSynthetic
        internal val rawItems: MutableList<CborDataItem>
            get() = promoteToMutableList()

        private fun ensureFlowMaterialized() {
            if ((flags and (FLAG_CHUNKED or FLAG_FLOW_COLLECTED)) == FLAG_CHUNKED && !hasRawWire) {
                materializeFlowSlow()
            }
        }

        private fun materializeFlowSlow() {
            val emptyNow =
                when (val s = rawStorage) {
                    is Array<*> -> s.isEmpty()
                    else -> (s as List<*>).isEmpty()
                }
            if (emptyNow) {
                val flow = chunkWriterFlowOrNull()
                if (flow != null) {
                    val list = promoteToMutableList()
                    runBlocking { flow.collect { list.add(it) } }
                }
                flowCollected = true
            }
        }

        @JvmSynthetic
        internal fun ensureMaterializedForRead() {
            ensureFlowMaterialized()
        }

        @get:JvmSynthetic
        @set:JvmSynthetic
        internal var headerWidthIndicator: Byte
            get() = (((flags and ARRAY_WIDTH_INDICATOR_MASK) ushr ARRAY_WIDTH_INDICATOR_SHIFT) - 1).toByte()
            set(value) {
                val encoded = ((value.toInt() + 1) and 0x7) shl ARRAY_WIDTH_INDICATOR_SHIFT
                flags = (flags and ARRAY_WIDTH_INDICATOR_MASK.inv()) or encoded
            }

        override val additionalInfo: AdditionalInfo
            get() =
                if (chunked) {
                    AdditionalInfo.INDEFINITE
                } else {
                    AdditionalInfo.ofWidthIndicator(headerWidthIndicator.toInt(), rawSize().toULong())
                }

        private fun rawSize(): Int =
            when (val s = rawStorage) {
                is Array<*> -> s.size
                else -> (s as List<*>).size
            }

        @JvmSynthetic
        override fun encodedSize(): ULong = CborModelBufferEncoder.computeContainerEncodedSize(this)

        @Throws(CborException::class)
        override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
            CborModelBufferEncoder.encodeDataItem(this, buffer)

        @JvmSynthetic
        internal fun streamingFlowOrNull(): Flow<CborDataItem>? =
            if ((flags and (FLAG_CHUNKED or FLAG_FLOW_COLLECTED)) == FLAG_CHUNKED && !hasRawWire && rawSize() == 0) {
                chunkWriterFlowOrNull()
            } else {
                null
            }

        @JvmSynthetic
        internal fun copyWithTag(newTag: CborTag?): CborArray {
            val hasDroppedDupHazard = resolveDroppedDuplicateSliceHazard()
            val slice = rawWire
            val wasExclusive = exclusiveRawItems
            // Ensure both original and copy share the same MutableList so structural mutations stay in sync.
            val sharedList = promoteToMutableList()
            return CborArray(
                rawStorage = sharedList,
                tag = newTag,
                rawSlice = slice,
                rawWireOffset = wireOffset,
                rawWireLength = wireLength,
                chunked = chunked,
                chunkWriterFlow = chunkWriterFlowOrNull(),
                trustedSlice = slice != null,
                preserveIndefiniteFraming = preserveIndefiniteFraming,
                exclusiveRawItems = wasExclusive,
            ).also { copy ->
                copy.flowCollected = flowCollected
                copy.headerWidthIndicator = headerWidthIndicator
                if (hasDroppedDupHazard) {
                    copy.droppedDuplicateSliceHazard = true
                }
                registerSharedSlicePeer(copy)
            }
        }

        @JvmSynthetic
        internal fun semanticItems(): List<CborDataItem> {
            ensureFlowMaterialized()
            return this
        }

        @JvmSynthetic
        internal fun readOnlyItems(): List<CborDataItem> {
            ensureFlowMaterialized()
            return this
        }

        // --- Direct MutableList<CborDataItem> implementation (zero InvalidatingMutableList wrapper) ---

        /** Number of elements currently stored in this array. */
        override val size: Int
            get() = rawSize()

        /**
         * Returns whether this array currently contains no elements.
         *
         * @return `true` if [size] is `0`, or `false` otherwise.
         */
        override fun isEmpty(): Boolean = rawSize() == 0

        /**
         * Returns the [CborDataItem] at the specified zero-based [index].
         *
         * @param index Zero-based element index.
         * @return The [CborDataItem] at [index].
         * @throws IndexOutOfBoundsException If [index] is negative or greater than or equal to [size].
         */
        override fun get(index: Int): CborDataItem {
            val arr = rawArrayOrNull()
            if (arr != null) {
                if (index < 0 || index >= arr.size) {
                    throw IndexOutOfBoundsException("Index $index out of bounds for length ${arr.size}")
                }
                return arr[index]
            }
            return rawListOrNull()!![index]
        }

        /**
         * Returns the index of the first occurrence of [element] using semantic CBOR equality, or `-1` if absent.
         *
         * @param element CBOR data item to search for.
         * @return Zero-based index of the first matching element, or `-1` if not found.
         */
        override fun indexOf(element: CborDataItem): Int {
            val arr = rawArrayOrNull()
            if (arr != null) {
                for (i in 0 until arr.size) {
                    if (arr[i] == element) return i
                }
                return -1
            }
            return rawListOrNull()!!.indexOf(element)
        }

        /**
         * Returns the index of the last occurrence of [element] using semantic CBOR equality, or `-1` if absent.
         *
         * @param element CBOR data item to search for.
         * @return Zero-based index of the last matching element, or `-1` if not found.
         */
        override fun lastIndexOf(element: CborDataItem): Int {
            val arr = rawArrayOrNull()
            if (arr != null) {
                for (i in arr.size - 1 downTo 0) {
                    if (arr[i] == element) return i
                }
                return -1
            }
            return rawListOrNull()!!.lastIndexOf(element)
        }

        /**
         * Returns whether this array contains an element semantically equal to [element].
         *
         * @param element CBOR data item to check for membership.
         * @return `true` if a matching element is present, or `false` otherwise.
         */
        override fun contains(element: CborDataItem): Boolean = indexOf(element) >= 0

        /**
         * Returns whether this array contains every item in [elements] using semantic CBOR equality.
         *
         * @param elements Collection of CBOR data items to check for membership.
         * @return `true` if all items in [elements] are present in this array, or `false` otherwise.
         */
        override fun containsAll(elements: Collection<CborDataItem>): Boolean {
            val arr = rawArrayOrNull()
            if (arr != null) {
                for (e in elements) {
                    if (indexOf(e) < 0) return false
                }
                return true
            }
            return rawListOrNull()!!.containsAll(elements)
        }

        /**
         * Replaces the element at [index] with [element], invalidating cached wire slices.
         *
         * @param index Zero-based index of the element to replace.
         * @param element Replacement CBOR data item.
         * @return The element previously stored at [index].
         * @throws IndexOutOfBoundsException If [index] is negative or greater than or equal to [size].
         */
        override fun set(
            index: Int,
            element: CborDataItem,
        ): CborDataItem {
            val arr = rawArrayOrNull()
            if (arr != null) {
                if (index < 0 || index >= arr.size) {
                    throw IndexOutOfBoundsException("Index $index out of bounds for length ${arr.size}")
                }
                val prev = arr[index]
                arr[index] = element
                invalidateCbor()
                return prev
            }
            return rawListOrNull()!!.set(index, element).also { invalidateCbor() }
        }

        /**
         * Appends [element] to the end of this array, invalidating cached wire slices.
         *
         * @param element CBOR data item to append.
         * @return `true` if this array was modified.
         */
        override fun add(element: CborDataItem): Boolean =
            promoteToMutableList().add(element).also { if (it) invalidateCbor() }

        /**
         * Inserts [element] at [index], shifting subsequent elements to the right and invalidating cached wire slices.
         *
         * @param index Zero-based insertion index from `0` through [size].
         * @param element CBOR data item to insert.
         * @throws IndexOutOfBoundsException If [index] is negative or greater than [size].
         */
        override fun add(
            index: Int,
            element: CborDataItem,
        ) {
            promoteToMutableList().add(index, element)
            invalidateCbor()
        }

        /**
         * Inserts all items from [elements] starting at [index], invalidating cached wire slices if modified.
         *
         * @param index Zero-based insertion index from `0` through [size].
         * @param elements Collection of CBOR data items to insert.
         * @return `true` if this array was modified.
         * @throws IndexOutOfBoundsException If [index] is negative or greater than [size].
         */
        override fun addAll(
            index: Int,
            elements: Collection<CborDataItem>,
        ): Boolean = promoteToMutableList().addAll(index, elements).also { if (it) invalidateCbor() }

        /**
         * Appends all items from [elements] to the end of this array, invalidating cached wire slices if modified.
         *
         * @param elements Collection of CBOR data items to append.
         * @return `true` if this array was modified.
         */
        override fun addAll(elements: Collection<CborDataItem>): Boolean =
            promoteToMutableList().addAll(elements).also { if (it) invalidateCbor() }

        /**
         * Removes and returns the element at [index], invalidating cached wire slices.
         *
         * @param index Zero-based index of the element to remove.
         * @return The removed [CborDataItem].
         * @throws IndexOutOfBoundsException If [index] is negative or greater than or equal to [size].
         */
        override fun removeAt(index: Int): CborDataItem =
            promoteToMutableList().removeAt(index).also { invalidateCbor() }

        /**
         * Removes the first occurrence of [element] from this array, invalidating cached wire slices if removed.
         *
         * @param element CBOR data item to remove.
         * @return `true` if a matching element was found and removed, or `false` otherwise.
         */
        override fun remove(element: CborDataItem): Boolean {
            val arr = rawArrayOrNull()
            if (arr != null && indexOf(element) < 0) return false
            return promoteToMutableList().remove(element).also { if (it) invalidateCbor() }
        }

        /**
         * Removes all elements contained in [elements] from this array, invalidating cached wire slices if modified.
         *
         * @param elements Collection of CBOR data items to remove.
         * @return `true` if this array was modified.
         */
        override fun removeAll(elements: Collection<CborDataItem>): Boolean =
            promoteToMutableList().removeAll(elements).also { if (it) invalidateCbor() }

        /**
         * Retains only elements contained in [elements], invalidating cached wire slices if modified.
         *
         * @param elements Collection of CBOR data items to retain.
         * @return `true` if this array was modified.
         */
        override fun retainAll(elements: Collection<CborDataItem>): Boolean =
            promoteToMutableList().retainAll(elements).also { if (it) invalidateCbor() }

        /**
         * Removes all elements from this array and invalidates cached wire slices.
         */
        override fun clear() {
            if (rawStorage is Array<*>) {
                rawStorage = EMPTY_DATA_ITEM_ARRAY
            } else {
                rawListOrNull()!!.clear()
            }
            invalidateCbor()
        }

        /**
         * Returns a [MutableIterator] over the elements in this array that invalidates cached wire slices on mutation.
         *
         * @return Mutable iterator positioned before the first element.
         */
        override fun iterator(): MutableIterator<CborDataItem> {
            val arr = rawArrayOrNull()
            if (arr != null) {
                return FlatArrayListIterator(this, 0)
            }
            return InvalidatingMutableIterator(rawListOrNull()!!.iterator(), ::invalidateCbor)
        }

        /**
         * Returns a [MutableListIterator] starting at index `0` that invalidates cached wire slices on mutation.
         *
         * @return Mutable list iterator positioned at the beginning of this array.
         */
        override fun listIterator(): MutableListIterator<CborDataItem> = listIterator(0)

        /**
         * Returns a [MutableListIterator] starting at [index] that invalidates cached wire slices on mutation.
         *
         * @param index Initial zero-based cursor index from `0` through [size].
         * @return Mutable list iterator positioned at [index].
         * @throws IndexOutOfBoundsException If [index] is negative or greater than [size].
         */
        override fun listIterator(index: Int): MutableListIterator<CborDataItem> {
            val arr = rawArrayOrNull()
            if (arr != null) {
                if (index < 0 || index > arr.size) {
                    throw IndexOutOfBoundsException("Index: $index, Size: ${arr.size}")
                }
                return FlatArrayListIterator(this, index)
            }
            return InvalidatingMutableListIterator(rawListOrNull()!!.listIterator(index), ::invalidateCbor)
        }

        /**
         * Returns a live [MutableList] view of the slice between [fromIndex] (inclusive) and [toIndex] (exclusive).
         *
         * Mutations through the returned view invalidate cached wire slices on this array and its enclosing ancestors.
         *
         * @param fromIndex Inclusive start index.
         * @param toIndex Exclusive end index.
         * @return Live mutable sublist view backed by this array.
         * @throws IndexOutOfBoundsException If [fromIndex] or [toIndex] is out of bounds.
         * @throws IllegalArgumentException If [fromIndex] is greater than [toIndex].
         */
        override fun subList(
            fromIndex: Int,
            toIndex: Int,
        ): MutableList<CborDataItem> =
            InvalidatingMutableList(promoteToMutableList().subList(fromIndex, toIndex)).also {
                it.owner = this
            }

        private fun addMaterialized(element: CborDataItem): Boolean {
            ensureFlowMaterialized()
            return add(element)
        }

        // --- Primitive, String, and ByteArray element addition overloads ---

        /**
         * Appends a CBOR boolean ([CborSimpleValue]) to this array after materializing any pending flow.
         *
         * @param value Boolean value to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        public fun add(value: Boolean): Boolean = addMaterialized(CborSimpleValue(value))

        /**
         * Appends a signed 8-bit integer ([CborInteger]) to this array after materializing any pending flow.
         *
         * @param value Signed byte value to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        public fun add(value: Byte): Boolean = addMaterialized(CborInteger(value))

        /**
         * Appends a signed 16-bit integer ([CborInteger]) to this array after materializing any pending flow.
         *
         * @param value Signed short value to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        public fun add(value: Short): Boolean = addMaterialized(CborInteger(value))

        /**
         * Appends a signed 32-bit integer ([CborInteger]) to this array after materializing any pending flow.
         *
         * @param value Signed int value to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        public fun add(value: Int): Boolean = addMaterialized(CborInteger(value))

        /**
         * Appends a signed 64-bit integer ([CborInteger]) to this array after materializing any pending flow.
         *
         * @param value Signed long value to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        public fun add(value: Long): Boolean = addMaterialized(CborInteger(value))

        /**
         * Appends an unsigned 8-bit integer ([CborInteger]) to this array after materializing any pending flow.
         *
         * @param value Unsigned byte value to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        @JvmSynthetic
        public fun add(value: UByte): Boolean = addMaterialized(CborInteger(value))

        /**
         * Appends an unsigned 16-bit integer ([CborInteger]) to this array after materializing any pending flow.
         *
         * @param value Unsigned short value to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        @JvmSynthetic
        public fun add(value: UShort): Boolean = addMaterialized(CborInteger(value))

        /**
         * Appends an unsigned 32-bit integer ([CborInteger]) to this array after materializing any pending flow.
         *
         * @param value Unsigned int value to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        @JvmSynthetic
        public fun add(value: UInt): Boolean = addMaterialized(CborInteger(value))

        /**
         * Appends an unsigned 64-bit integer ([CborInteger]) to this array after materializing any pending flow.
         *
         * @param value Unsigned long value to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        @JvmSynthetic
        public fun add(value: ULong): Boolean = addMaterialized(CborInteger(value))

        /**
         * Appends a single-precision floating-point number ([CborFloat]) to this array after materializing any pending flow.
         *
         * @param value Single-precision float value to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        public fun add(value: Float): Boolean = addMaterialized(CborFloat(value))

        /**
         * Appends a double-precision floating-point number ([CborFloat]) to this array after materializing any pending flow.
         *
         * @param value Double-precision float value to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        public fun add(value: Double): Boolean = addMaterialized(CborFloat(value))

        /**
         * Appends an arbitrary-precision integer via [CborInteger.fromBigInteger] after materializing any pending flow.
         *
         * Encodes values within `[-2^64, 2^64 - 1]` as [CborInteger] and larger magnitudes as `Tag 2`/`Tag 3` bignums.
         *
         * @param value Arbitrary-precision integer to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        public fun add(value: BigInteger): Boolean = addMaterialized(CborInteger.fromBigInteger(value))

        /**
         * Appends a UTF-8 text string ([CborTextString]) to this array after materializing any pending flow.
         *
         * @param value Text string to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        public fun add(value: String): Boolean = addMaterialized(CborTextString(value))

        /**
         * Appends a byte string ([CborByteString] wrapping a defensive copy of [value]) after materializing any pending flow.
         *
         * @param value Byte array payload to append.
         * @return Always `true` (per [MutableCollection.add]).
         */
        public fun add(value: ByteArray): Boolean = addMaterialized(CborByteString(value))

        /**
         * Appends CBOR `null` ([CborSimpleValue.NULL]) to this array after materializing any pending flow.
         *
         * @return Always `true` (per [MutableCollection.add]).
         */
        public fun addNull(): Boolean = addMaterialized(CborSimpleValue.NULL)

        /**
         * Appends CBOR `undefined` ([CborSimpleValue.UNDEFINED]) to this array after materializing any pending flow.
         *
         * @return Always `true` (per [MutableCollection.add]).
         */
        public fun addUndefined(): Boolean = addMaterialized(CborSimpleValue.UNDEFINED)

        // --- Long index convenience and strict + nullable typed element getters ---

        /**
         * Returns the [CborDataItem] at the given 64-bit [index], materializing any pending flow first.
         *
         * @param index Zero-based element index.
         * @return The [CborDataItem] at [index].
         * @throws IndexOutOfBoundsException If [index] is negative or greater than or equal to [size].
         */
        public operator fun get(index: Long): CborDataItem {
            ensureFlowMaterialized()
            val sz = rawSize()
            if (index < 0L || index >= sz.toLong()) {
                throw IndexOutOfBoundsException("Index $index out of bounds for CborArray of size $sz")
            }
            return this[index.toInt()]
        }

        /**
         * Returns the [CborDataItem] at [index], or `null` if [index] is negative or out of bounds.
         *
         * Materializes any pending `chunkWriterFlow` before checking bounds.
         *
         * @param index Zero-based element index.
         * @return The [CborDataItem] at [index], or `null` if out of bounds.
         */
        public fun getOrNull(index: Long): CborDataItem? {
            ensureFlowMaterialized()
            val sz = rawSize()
            return if (index >= 0L && index < sz.toLong()) this[index.toInt()] else null
        }

        private fun requireElement(index: Int): CborDataItem {
            ensureFlowMaterialized()
            val sz = rawSize()
            if (index < 0 || index >= sz) {
                throw CborException("Index $index out of bounds for CborArray of size $sz")
            }
            return this[index]
        }

        private fun requireElement(index: Long): CborDataItem {
            ensureFlowMaterialized()
            val sz = rawSize()
            if (index < 0L || index >= sz.toLong()) {
                throw CborException("Index $index out of bounds for CborArray of size $sz")
            }
            return this[index.toInt()]
        }

        private fun optionalElement(index: Int): CborDataItem? {
            ensureFlowMaterialized()
            val sz = rawSize()
            if (index < 0) {
                throw CborException("Negative index $index out of bounds for CborArray of size $sz")
            }
            if (index >= sz) return null
            val item = this[index]
            return if (isUntaggedNullOrUndefined(item)) null else item
        }

        private fun optionalElement(index: Long): CborDataItem? {
            ensureFlowMaterialized()
            val sz = rawSize()
            if (index < 0L) {
                throw CborException("Negative index $index out of bounds for CborArray of size $sz")
            }
            if (index >= sz.toLong()) return null
            val item = this[index.toInt()]
            return if (isUntaggedNullOrUndefined(item)) null else item
        }

        /**
         * Returns the CBOR boolean element at [index].
         *
         * @param index Zero-based element index.
         * @return Extracted [Boolean] value.
         * @throws CborException If [index] is out of bounds or the element is not a CBOR boolean simple value.
         */
        @Throws(CborException::class)
        public fun getBoolean(index: Int): Boolean = extractStrictBoolean(requireElement(index), "index $index")

        /**
         * Returns the CBOR boolean element at [index].
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [Boolean] value.
         * @throws CborException If [index] is out of bounds or the element is not a CBOR boolean simple value.
         */
        @Throws(CborException::class)
        public fun getBoolean(index: Long): Boolean = extractStrictBoolean(requireElement(index), "index $index")

        /**
         * Returns the CBOR boolean element at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted [Boolean] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative or the element is not a CBOR boolean.
         */
        @Throws(CborException::class)
        public fun getBooleanOrNull(index: Int): Boolean? =
            optionalElement(index)?.let { extractStrictBoolean(it, "index $index") }

        /**
         * Returns the CBOR boolean element at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [Boolean] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative or the element is not a CBOR boolean.
         */
        @Throws(CborException::class)
        public fun getBooleanOrNull(index: Long): Boolean? =
            optionalElement(index)?.let { extractStrictBoolean(it, "index $index") }

        /**
         * Returns the signed [Byte] integer (or `Tag 2`/`Tag 3` bignum within `Byte` range) at [index].
         *
         * @param index Zero-based element index.
         * @return Extracted signed [Byte] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value overflows [Byte].
         */
        @Throws(CborException::class)
        public fun getByte(index: Int): Byte = extractStrictByte(requireElement(index), "index $index")

        /**
         * Returns the signed [Byte] integer (or `Tag 2`/`Tag 3` bignum within `Byte` range) at [index].
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted signed [Byte] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value overflows [Byte].
         */
        @Throws(CborException::class)
        public fun getByte(index: Long): Byte = extractStrictByte(requireElement(index), "index $index")

        /**
         * Returns the signed [Byte] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted signed [Byte] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value overflows [Byte].
         */
        @Throws(CborException::class)
        public fun getByteOrNull(index: Int): Byte? =
            optionalElement(index)?.let { extractStrictByte(it, "index $index") }

        /**
         * Returns the signed [Byte] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted signed [Byte] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value overflows [Byte].
         */
        @Throws(CborException::class)
        public fun getByteOrNull(index: Long): Byte? =
            optionalElement(index)?.let { extractStrictByte(it, "index $index") }

        /**
         * Returns the signed [Short] integer (or `Tag 2`/`Tag 3` bignum within `Short` range) at [index].
         *
         * @param index Zero-based element index.
         * @return Extracted signed [Short] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value overflows [Short].
         */
        @Throws(CborException::class)
        public fun getShort(index: Int): Short = extractStrictShort(requireElement(index), "index $index")

        /**
         * Returns the signed [Short] integer (or `Tag 2`/`Tag 3` bignum within `Short` range) at [index].
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted signed [Short] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value overflows [Short].
         */
        @Throws(CborException::class)
        public fun getShort(index: Long): Short = extractStrictShort(requireElement(index), "index $index")

        /**
         * Returns the signed [Short] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted signed [Short] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value overflows [Short].
         */
        @Throws(CborException::class)
        public fun getShortOrNull(index: Int): Short? =
            optionalElement(index)?.let { extractStrictShort(it, "index $index") }

        /**
         * Returns the signed [Short] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted signed [Short] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value overflows [Short].
         */
        @Throws(CborException::class)
        public fun getShortOrNull(index: Long): Short? =
            optionalElement(index)?.let { extractStrictShort(it, "index $index") }

        /**
         * Returns the signed [Int] integer (or `Tag 2`/`Tag 3` bignum within `Int` range) at [index].
         *
         * @param index Zero-based element index.
         * @return Extracted signed [Int] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value overflows [Int].
         */
        @Throws(CborException::class)
        public fun getInt(index: Int): Int = extractStrictInt(requireElement(index), "index $index")

        /**
         * Returns the signed [Int] integer (or `Tag 2`/`Tag 3` bignum within `Int` range) at [index].
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted signed [Int] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value overflows [Int].
         */
        @Throws(CborException::class)
        public fun getInt(index: Long): Int = extractStrictInt(requireElement(index), "index $index")

        /**
         * Returns the signed [Int] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted signed [Int] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value overflows [Int].
         */
        @Throws(CborException::class)
        public fun getIntOrNull(index: Int): Int? =
            optionalElement(index)?.let { extractStrictInt(it, "index $index") }

        /**
         * Returns the signed [Int] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted signed [Int] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value overflows [Int].
         */
        @Throws(CborException::class)
        public fun getIntOrNull(index: Long): Int? =
            optionalElement(index)?.let { extractStrictInt(it, "index $index") }

        /**
         * Returns the signed [Long] integer (or `Tag 2`/`Tag 3` bignum within `Long` range) at [index].
         *
         * @param index Zero-based element index.
         * @return Extracted signed [Long] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value overflows [Long].
         */
        @Throws(CborException::class)
        public fun getLong(index: Int): Long = extractStrictLong(requireElement(index), "index $index")

        /**
         * Returns the signed [Long] integer (or `Tag 2`/`Tag 3` bignum within `Long` range) at [index].
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted signed [Long] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value overflows [Long].
         */
        @Throws(CborException::class)
        public fun getLong(index: Long): Long = extractStrictLong(requireElement(index), "index $index")

        /**
         * Returns the signed [Long] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted signed [Long] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value overflows [Long].
         */
        @Throws(CborException::class)
        public fun getLongOrNull(index: Int): Long? =
            optionalElement(index)?.let { extractStrictLong(it, "index $index") }

        /**
         * Returns the signed [Long] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted signed [Long] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value overflows [Long].
         */
        @Throws(CborException::class)
        public fun getLongOrNull(index: Long): Long? =
            optionalElement(index)?.let { extractStrictLong(it, "index $index") }

        /**
         * Returns the unsigned [UByte] integer (or `Tag 2`/`Tag 3` bignum within `UByte` range) at [index].
         *
         * For Java callers, `getUByte(int)` returns a signed `byte` whose 8 bits represent the unsigned value (`value & 0xff`).
         *
         * @param index Zero-based element index.
         * @return Extracted unsigned [UByte] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value is negative or greater than `255`.
         */
        @JvmName("getUByte")
        @Throws(CborException::class)
        public fun getUByte(index: Int): UByte = extractStrictUByte(requireElement(index), "index $index")

        /**
         * Returns the unsigned [UByte] integer (or `Tag 2`/`Tag 3` bignum within `UByte` range) at [index].
         *
         * For Java callers, `getUByte(long)` returns a signed `byte` whose 8 bits represent the unsigned value (`value & 0xff`).
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted unsigned [UByte] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value is negative or greater than `255`.
         */
        @JvmName("getUByte")
        @Throws(CborException::class)
        public fun getUByte(index: Long): UByte = extractStrictUByte(requireElement(index), "index $index")

        /**
         * Returns the unsigned [UByte] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted unsigned [UByte] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value is outside `UByte` range.
         */
        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUByteOrNull(index: Int): UByte? =
            optionalElement(index)?.let { extractStrictUByte(it, "index $index") }

        /**
         * Returns the unsigned [UByte] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted unsigned [UByte] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value is outside `UByte` range.
         */
        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUByteOrNull(index: Long): UByte? =
            optionalElement(index)?.let { extractStrictUByte(it, "index $index") }

        /**
         * Returns the unsigned [UShort] integer (or `Tag 2`/`Tag 3` bignum within `UShort` range) at [index].
         *
         * For Java callers, `getUShort(int)` returns a signed `short` whose 16 bits represent the unsigned value (`value & 0xffff`).
         *
         * @param index Zero-based element index.
         * @return Extracted unsigned [UShort] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value is negative or greater than `65535`.
         */
        @JvmName("getUShort")
        @Throws(CborException::class)
        public fun getUShort(index: Int): UShort = extractStrictUShort(requireElement(index), "index $index")

        /**
         * Returns the unsigned [UShort] integer (or `Tag 2`/`Tag 3` bignum within `UShort` range) at [index].
         *
         * For Java callers, `getUShort(long)` returns a signed `short` whose 16 bits represent the unsigned value (`value & 0xffff`).
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted unsigned [UShort] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value is negative or greater than `65535`.
         */
        @JvmName("getUShort")
        @Throws(CborException::class)
        public fun getUShort(index: Long): UShort = extractStrictUShort(requireElement(index), "index $index")

        /**
         * Returns the unsigned [UShort] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted unsigned [UShort] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value is outside `UShort` range.
         */
        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUShortOrNull(index: Int): UShort? =
            optionalElement(index)?.let { extractStrictUShort(it, "index $index") }

        /**
         * Returns the unsigned [UShort] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted unsigned [UShort] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value is outside `UShort` range.
         */
        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUShortOrNull(index: Long): UShort? =
            optionalElement(index)?.let { extractStrictUShort(it, "index $index") }

        /**
         * Returns the unsigned [UInt] integer (or `Tag 2`/`Tag 3` bignum within `UInt` range) at [index].
         *
         * For Java callers, `getUInt(int)` returns a signed `int` whose 32 bits represent the unsigned value (`Integer.toUnsignedLong(value)`).
         *
         * @param index Zero-based element index.
         * @return Extracted unsigned [UInt] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value is negative or greater than `UInt.MAX_VALUE`.
         */
        @JvmName("getUInt")
        @Throws(CborException::class)
        public fun getUInt(index: Int): UInt = extractStrictUInt(requireElement(index), "index $index")

        /**
         * Returns the unsigned [UInt] integer (or `Tag 2`/`Tag 3` bignum within `UInt` range) at [index].
         *
         * For Java callers, `getUInt(long)` returns a signed `int` whose 32 bits represent the unsigned value (`Integer.toUnsignedLong(value)`).
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted unsigned [UInt] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value is negative or greater than `UInt.MAX_VALUE`.
         */
        @JvmName("getUInt")
        @Throws(CborException::class)
        public fun getUInt(index: Long): UInt = extractStrictUInt(requireElement(index), "index $index")

        /**
         * Returns the unsigned [UInt] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted unsigned [UInt] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value is outside `UInt` range.
         */
        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUIntOrNull(index: Int): UInt? =
            optionalElement(index)?.let { extractStrictUInt(it, "index $index") }

        /**
         * Returns the unsigned [UInt] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted unsigned [UInt] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value is outside `UInt` range.
         */
        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUIntOrNull(index: Long): UInt? =
            optionalElement(index)?.let { extractStrictUInt(it, "index $index") }

        /**
         * Returns the unsigned [ULong] integer (or `Tag 2`/`Tag 3` bignum within `ULong` range) at [index].
         *
         * For Java callers, `getULong(int)` returns a signed `long` whose 64 bits represent the unsigned value (`Long.compareUnsigned` / `Long.toUnsignedString`).
         *
         * @param index Zero-based element index.
         * @return Extracted unsigned [ULong] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value is negative or greater than `ULong.MAX_VALUE`.
         */
        @JvmName("getULong")
        @Throws(CborException::class)
        public fun getULong(index: Int): ULong = extractStrictULong(requireElement(index), "index $index")

        /**
         * Returns the unsigned [ULong] integer (or `Tag 2`/`Tag 3` bignum within `ULong` range) at [index].
         *
         * For Java callers, `getULong(long)` returns a signed `long` whose 64 bits represent the unsigned value (`Long.compareUnsigned` / `Long.toUnsignedString`).
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted unsigned [ULong] value.
         * @throws CborException If [index] is out of bounds, the element is not an integer/bignum, or its value is negative or greater than `ULong.MAX_VALUE`.
         */
        @JvmName("getULong")
        @Throws(CborException::class)
        public fun getULong(index: Long): ULong = extractStrictULong(requireElement(index), "index $index")

        /**
         * Returns the unsigned [ULong] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted unsigned [ULong] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value is outside `ULong` range.
         */
        @JvmSynthetic
        @Throws(CborException::class)
        public fun getULongOrNull(index: Int): ULong? =
            optionalElement(index)?.let { extractStrictULong(it, "index $index") }

        /**
         * Returns the unsigned [ULong] integer at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted unsigned [ULong] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not an integer/bignum, or its value is outside `ULong` range.
         */
        @JvmSynthetic
        @Throws(CborException::class)
        public fun getULongOrNull(index: Long): ULong? =
            optionalElement(index)?.let { extractStrictULong(it, "index $index") }

        /**
         * Returns the [BigInteger] value of the [CborInteger] or `Tag 2`/`Tag 3` bignum element at [index].
         *
         * @param index Zero-based element index.
         * @return Extracted [BigInteger] value.
         * @throws CborException If [index] is out of bounds or the element is neither a valid [CborInteger] nor a `Tag 2`/`Tag 3` bignum.
         */
        @Throws(CborException::class)
        public fun getBigInteger(index: Int): BigInteger = extractStrictBigInteger(requireElement(index), "index $index")

        /**
         * Returns the [BigInteger] value of the [CborInteger] or `Tag 2`/`Tag 3` bignum element at [index].
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [BigInteger] value.
         * @throws CborException If [index] is out of bounds or the element is neither a valid [CborInteger] nor a `Tag 2`/`Tag 3` bignum.
         */
        @Throws(CborException::class)
        public fun getBigInteger(index: Long): BigInteger = extractStrictBigInteger(requireElement(index), "index $index")

        /**
         * Returns the [BigInteger] value at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted [BigInteger] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative or the element is not an integer or `Tag 2`/`Tag 3` bignum.
         */
        @Throws(CborException::class)
        public fun getBigIntegerOrNull(index: Int): BigInteger? =
            optionalElement(index)?.let { extractStrictBigInteger(it, "index $index") }

        /**
         * Returns the [BigInteger] value at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [BigInteger] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative or the element is not an integer or `Tag 2`/`Tag 3` bignum.
         */
        @Throws(CborException::class)
        public fun getBigIntegerOrNull(index: Long): BigInteger? =
            optionalElement(index)?.let { extractStrictBigInteger(it, "index $index") }

        /**
         * Returns the single-precision [Float] value of the [CborFloat] element at [index].
         *
         * @param index Zero-based element index.
         * @return Extracted [Float] value via [CborFloat.floatValue].
         * @throws CborException If [index] is out of bounds or the element is not a [CborFloat].
         */
        @Throws(CborException::class)
        public fun getFloat(index: Int): Float = extractStrictFloat(requireElement(index), "index $index").floatValue

        /**
         * Returns the single-precision [Float] value of the [CborFloat] element at [index].
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [Float] value via [CborFloat.floatValue].
         * @throws CborException If [index] is out of bounds or the element is not a [CborFloat].
         */
        @Throws(CborException::class)
        public fun getFloat(index: Long): Float = extractStrictFloat(requireElement(index), "index $index").floatValue

        /**
         * Returns the [Float] value at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted [Float] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative or the element is not a [CborFloat].
         */
        @Throws(CborException::class)
        public fun getFloatOrNull(index: Int): Float? =
            optionalElement(index)?.let { extractStrictFloat(it, "index $index").floatValue }

        /**
         * Returns the [Float] value at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [Float] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative or the element is not a [CborFloat].
         */
        @Throws(CborException::class)
        public fun getFloatOrNull(index: Long): Float? =
            optionalElement(index)?.let { extractStrictFloat(it, "index $index").floatValue }

        /**
         * Returns the double-precision [Double] value of the [CborFloat] element at [index].
         *
         * @param index Zero-based element index.
         * @return Extracted [Double] value via [CborFloat.doubleValue].
         * @throws CborException If [index] is out of bounds or the element is not a [CborFloat].
         */
        @Throws(CborException::class)
        public fun getDouble(index: Int): Double = extractStrictFloat(requireElement(index), "index $index").doubleValue

        /**
         * Returns the double-precision [Double] value of the [CborFloat] element at [index].
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [Double] value via [CborFloat.doubleValue].
         * @throws CborException If [index] is out of bounds or the element is not a [CborFloat].
         */
        @Throws(CborException::class)
        public fun getDouble(index: Long): Double = extractStrictFloat(requireElement(index), "index $index").doubleValue

        /**
         * Returns the [Double] value at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted [Double] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative or the element is not a [CborFloat].
         */
        @Throws(CborException::class)
        public fun getDoubleOrNull(index: Int): Double? =
            optionalElement(index)?.let { extractStrictFloat(it, "index $index").doubleValue }

        /**
         * Returns the [Double] value at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [Double] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative or the element is not a [CborFloat].
         */
        @Throws(CborException::class)
        public fun getDoubleOrNull(index: Long): Double? =
            optionalElement(index)?.let { extractStrictFloat(it, "index $index").doubleValue }

        /**
         * Returns the UTF-8 [String] content of the [CborTextString] element at [index].
         *
         * @param index Zero-based element index.
         * @return Extracted [String] value.
         * @throws CborException If [index] is out of bounds, the element is not a [CborTextString], or UTF-8 decoding fails.
         */
        @Throws(CborException::class)
        public fun getString(index: Int): String = extractStrictString(requireElement(index), "index $index")

        /**
         * Returns the UTF-8 [String] content of the [CborTextString] element at [index].
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [String] value.
         * @throws CborException If [index] is out of bounds, the element is not a [CborTextString], or UTF-8 decoding fails.
         */
        @Throws(CborException::class)
        public fun getString(index: Long): String = extractStrictString(requireElement(index), "index $index")

        /**
         * Returns the [String] value at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted [String] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not a [CborTextString], or UTF-8 decoding fails.
         */
        @Throws(CborException::class)
        public fun getStringOrNull(index: Int): String? =
            optionalElement(index)?.let { extractStrictString(it, "index $index") }

        /**
         * Returns the [String] value at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [String] value, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not a [CborTextString], or UTF-8 decoding fails.
         */
        @Throws(CborException::class)
        public fun getStringOrNull(index: Long): String? =
            optionalElement(index)?.let { extractStrictString(it, "index $index") }

        /**
         * Returns a newly allocated [ByteArray] copied from the [CborByteString] element at [index].
         *
         * Rejects `Tag 2`/`Tag 3` bignum byte strings.
         *
         * @param index Zero-based element index.
         * @return Extracted [ByteArray] payload.
         * @throws CborException If [index] is out of bounds, the element is not a non-bignum [CborByteString], or its length exceeds [Int.MAX_VALUE].
         */
        @Throws(CborException::class)
        public fun getBytes(index: Int): ByteArray = extractStrictBytes(requireElement(index), "index $index")

        /**
         * Returns a newly allocated [ByteArray] copied from the [CborByteString] element at [index].
         *
         * Rejects `Tag 2`/`Tag 3` bignum byte strings.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [ByteArray] payload.
         * @throws CborException If [index] is out of bounds, the element is not a non-bignum [CborByteString], or its length exceeds [Int.MAX_VALUE].
         */
        @Throws(CborException::class)
        public fun getBytes(index: Long): ByteArray = extractStrictBytes(requireElement(index), "index $index")

        /**
         * Returns the [ByteArray] payload at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * Rejects `Tag 2`/`Tag 3` bignum byte strings.
         *
         * @param index Zero-based element index.
         * @return Extracted [ByteArray] payload, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not a non-bignum [CborByteString], or its length exceeds [Int.MAX_VALUE].
         */
        @Throws(CborException::class)
        public fun getBytesOrNull(index: Int): ByteArray? =
            optionalElement(index)?.let { extractStrictBytes(it, "index $index") }

        /**
         * Returns the [ByteArray] payload at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * Rejects `Tag 2`/`Tag 3` bignum byte strings.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [ByteArray] payload, or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative, the element is not a non-bignum [CborByteString], or its length exceeds [Int.MAX_VALUE].
         */
        @Throws(CborException::class)
        public fun getBytesOrNull(index: Long): ByteArray? =
            optionalElement(index)?.let { extractStrictBytes(it, "index $index") }

        /**
         * Returns the nested [CborArray] element at [index].
         *
         * @param index Zero-based element index.
         * @return Extracted [CborArray].
         * @throws CborException If [index] is out of bounds or the element is not a [CborArray].
         */
        @Throws(CborException::class)
        public fun getArray(index: Int): CborArray = extractStrictArray(requireElement(index), "index $index")

        /**
         * Returns the nested [CborArray] element at [index].
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [CborArray].
         * @throws CborException If [index] is out of bounds or the element is not a [CborArray].
         */
        @Throws(CborException::class)
        public fun getArray(index: Long): CborArray = extractStrictArray(requireElement(index), "index $index")

        /**
         * Returns the nested [CborArray] at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted [CborArray], or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative or the element is not a [CborArray].
         */
        @Throws(CborException::class)
        public fun getArrayOrNull(index: Int): CborArray? =
            optionalElement(index)?.let { extractStrictArray(it, "index $index") }

        /**
         * Returns the nested [CborArray] at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [CborArray], or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative or the element is not a [CborArray].
         */
        @Throws(CborException::class)
        public fun getArrayOrNull(index: Long): CborArray? =
            optionalElement(index)?.let { extractStrictArray(it, "index $index") }

        /**
         * Returns the nested [CborMap] element at [index].
         *
         * @param index Zero-based element index.
         * @return Extracted [CborMap].
         * @throws CborException If [index] is out of bounds or the element is not a [CborMap].
         */
        @Throws(CborException::class)
        public fun getMap(index: Int): CborMap = extractStrictMap(requireElement(index), "index $index")

        /**
         * Returns the nested [CborMap] element at [index].
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [CborMap].
         * @throws CborException If [index] is out of bounds or the element is not a [CborMap].
         */
        @Throws(CborException::class)
        public fun getMap(index: Long): CborMap = extractStrictMap(requireElement(index), "index $index")

        /**
         * Returns the nested [CborMap] at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based element index.
         * @return Extracted [CborMap], or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative or the element is not a [CborMap].
         */
        @Throws(CborException::class)
        public fun getMapOrNull(index: Int): CborMap? =
            optionalElement(index)?.let { extractStrictMap(it, "index $index") }

        /**
         * Returns the nested [CborMap] at [index], or `null` if [index] is past the end or the element is untagged CBOR `null` or `undefined`.
         *
         * @param index Zero-based 64-bit element index.
         * @return Extracted [CborMap], or `null` when absent, `null`, or `undefined`.
         * @throws CborException If [index] is negative or the element is not a [CborMap].
         */
        @Throws(CborException::class)
        public fun getMapOrNull(index: Long): CborMap? =
            optionalElement(index)?.let { extractStrictMap(it, "index $index") }

        /**
         * Compares this array with [other] by [tag] chain and element sequence using cycle-safe semantic equality.
         *
         * Materializes any pending streaming flow before comparison and ignores framing differences
         * between definite-length and indefinite-length encodings.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [CborArray] with an equal [tag] chain and equal elements in order.
         */
        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is CborArray && containerEquals(this, other))

        /**
         * Computes a cycle-safe semantic hash code from this array's [tag] chain and elements.
         *
         * @return Hash code consistent with [equals].
         */
        override fun hashCode(): Int = containerHashCode(this)

        internal companion object {
            @JvmSynthetic
            internal operator fun invoke(
                items: MutableList<CborDataItem> = DEFAULT_ARRAY_ITEMS_SENTINEL,
                tag: CborTag? = null,
                cbor: MemorySegment?,
                chunked: Boolean = false,
                chunkWriterFlow: Flow<CborDataItem> = emptyFlow(),
            ): CborArray =
                CborArray(
                    rawStorage = if (items === DEFAULT_ARRAY_ITEMS_SENTINEL) ArrayList() else items,
                    tag = tag,
                    rawSlice = cbor,
                    rawWireOffset = 0,
                    rawWireLength = -1,
                    chunked = chunked,
                    chunkWriterFlow = if (chunkWriterFlow === emptyFlow<CborDataItem>()) null else chunkWriterFlow,
                    trustedSlice = false,
                    exclusiveRawItems = items === DEFAULT_ARRAY_ITEMS_SENTINEL,
                )

            @JvmSynthetic
            internal fun owned(
                items: MutableList<CborDataItem>,
                tag: CborTag? = null,
                chunked: Boolean = false,
                chunkWriterFlow: Flow<CborDataItem>? = null,
                preserveIndefiniteFraming: Boolean = false,
            ): CborArray =
                CborArray(
                    rawStorage = items,
                    tag = tag,
                    rawSlice = null,
                    rawWireOffset = 0,
                    rawWireLength = -1,
                    chunked = chunked || preserveIndefiniteFraming,
                    chunkWriterFlow = if (chunkWriterFlow == null || chunkWriterFlow === emptyFlow<CborDataItem>()) null else chunkWriterFlow,
                    trustedSlice = false,
                    preserveIndefiniteFraming = preserveIndefiniteFraming,
                    exclusiveRawItems = true,
                )

            @JvmSynthetic
            internal fun trusted(
                items: MutableList<CborDataItem>,
                tag: CborTag?,
                cbor: Any?,
                chunked: Boolean,
                preserveIndefiniteFraming: Boolean = false,
                skipRegisterCachedSubtree: Boolean = false,
                wireOffset: Int = 0,
                wireLength: Int = -1,
            ): CborArray =
                CborArray(
                    rawStorage = items,
                    tag = tag,
                    rawSlice = cbor,
                    rawWireOffset = wireOffset,
                    rawWireLength = wireLength,
                    chunked = chunked || preserveIndefiniteFraming,
                    chunkWriterFlow = null,
                    trustedSlice = true,
                    preserveIndefiniteFraming = preserveIndefiniteFraming,
                    exclusiveRawItems = true,
                    skipRegisterCachedSubtree = skipRegisterCachedSubtree,
                )

            @JvmSynthetic
            internal fun trustedArray(
                items: Array<CborDataItem>,
                tag: CborTag?,
                cbor: Any?,
                chunked: Boolean = false,
                preserveIndefiniteFraming: Boolean = false,
                skipRegisterCachedSubtree: Boolean = false,
                wireOffset: Int = 0,
                wireLength: Int = -1,
            ): CborArray =
                CborArray(
                    rawStorage = items,
                    tag = tag,
                    rawSlice = cbor,
                    rawWireOffset = wireOffset,
                    rawWireLength = wireLength,
                    chunked = chunked || preserveIndefiniteFraming,
                    chunkWriterFlow = null,
                    trustedSlice = true,
                    preserveIndefiniteFraming = preserveIndefiniteFraming,
                    exclusiveRawItems = true,
                    skipRegisterCachedSubtree = skipRegisterCachedSubtree,
                )

            @JvmSynthetic
            internal fun trustedLazy(
                lazyItems: LazySliceMutableList,
                tag: CborTag?,
                cbor: Any,
                chunked: Boolean,
                preserveIndefiniteFraming: Boolean = false,
                wireOffset: Int = 0,
                wireLength: Int = -1,
            ): CborArray =
                CborArray(
                    rawStorage = lazyItems,
                    tag = tag,
                    rawSlice = cbor,
                    rawWireOffset = wireOffset,
                    rawWireLength = wireLength,
                    chunked = chunked,
                    chunkWriterFlow = null,
                    trustedSlice = true,
                    preserveIndefiniteFraming = preserveIndefiniteFraming,
                    exclusiveRawItems = true,
                    skipRegisterCachedSubtree = true,
                ).also { lazyItems.owner = it }
        }
    }

private class FlatArrayListIterator(
    private val owner: CborArray,
    private var cursor: Int,
) : MutableListIterator<CborDataItem> {
    private var lastRet: Int = -1

    override fun hasNext(): Boolean = cursor < owner.size

    override fun next(): CborDataItem {
        if (cursor >= owner.size) throw NoSuchElementException()
        val item = owner[cursor]
        lastRet = cursor++
        return item
    }

    override fun hasPrevious(): Boolean = cursor > 0

    override fun previous(): CborDataItem {
        if (cursor <= 0) throw NoSuchElementException()
        lastRet = --cursor
        return owner[lastRet]
    }

    override fun nextIndex(): Int = cursor

    override fun previousIndex(): Int = cursor - 1

    override fun remove() {
        if (lastRet < 0) throw IllegalStateException()
        owner.removeAt(lastRet)
        if (lastRet < cursor) cursor--
        lastRet = -1
    }

    override fun set(element: CborDataItem) {
        if (lastRet < 0) throw IllegalStateException()
        owner[lastRet] = element
    }

    override fun add(element: CborDataItem) {
        owner.add(cursor++, element)
        lastRet = -1
    }
}
