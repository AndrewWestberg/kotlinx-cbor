package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment
import java.math.BigInteger

private class ArrayAux(
    cachedParents: Any? = null,
    var chunkWriterFlow: Flow<CborDataItem>? = null,
    var cachedHash: Int = 0,
) : ContainerAux(cachedParents = cachedParents)

/**
 * Mutable CBOR array with semantic equality. Parsed wire slices are retained on untouched
 * arrays and subtrees, and invalidated across the mutated array and its enclosing ancestors
 * whenever elements are modified.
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
        skipRegisterCachedSubtree: Boolean = false,
    ) : CborDataItem(CborMajorType.ARRAY, tag, rawSlice), MutableList<CborDataItem> {
        @JvmOverloads
        public constructor(
            items: MutableList<CborDataItem> = mutableListOf(),
            tag: CborTag? = null,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<CborDataItem>? = null,
            preserveIndefiniteFraming: Boolean = false,
        ) : this(
            items,
            tag,
            null,
            0,
            -1,
            chunked || preserveIndefiniteFraming,
            if (chunkWriterFlow == null || chunkWriterFlow === emptyFlow<CborDataItem>()) null else chunkWriterFlow,
            trustedSlice = false,
            preserveIndefiniteFraming = preserveIndefiniteFraming,
        )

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

        public val preserveIndefiniteFraming: Boolean
            get() = (flags and FLAG_SUBCLASS_EXTRA) != 0

        private var flowCollected: Boolean
            get() = (flags and FLAG_FLOW_COLLECTED) != 0
            set(value) {
                flags = if (value) flags or FLAG_FLOW_COLLECTED else flags and FLAG_FLOW_COLLECTED.inv()
            }

        init {
            if (chunked) flags = flags or FLAG_CHUNKED
            if (preserveIndefiniteFraming) flags = flags or FLAG_SUBCLASS_EXTRA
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
            get() = (parentState as? ArrayAux)?.cachedHash ?: 0
            set(value) {
                (ensureContainerAux() as ArrayAux).cachedHash = value
            }

        @JvmSynthetic
        internal fun clearCachedHash() {
            (parentState as? ArrayAux)?.cachedHash = 0
        }

        private fun chunkWriterFlowOrNull(): Flow<CborDataItem>? = (parentState as? ArrayAux)?.chunkWriterFlow

        @Suppress("UNCHECKED_CAST")
        @JvmSynthetic
        internal fun rawArrayOrNull(): Array<CborDataItem>? = rawStorage as? Array<CborDataItem>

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
        internal var headerWidthIndicator: Byte = -1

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
        override fun encodedSize(): ULong =
            encodedItemSize {
                ensureFlowMaterialized()
                val arr = rawArrayOrNull()
                val bodySum =
                    if (arr != null) {
                        var sum = 0uL
                        for (i in 0 until arr.size) sum += arr[i].encodedSize()
                        sum
                    } else {
                        val list = rawListOrNull()!!
                        var sum = 0uL
                        for (i in 0 until list.size) sum += list[i].encodedSize()
                        sum
                    }
                additionalInfo.headerSize(onIndefinite = { 2uL }) + bodySum
            }

        @Throws(CborException::class)
        override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
            encodeItem(buffer) { buf ->
                if (chunked) {
                    writeIndefinite(buf) {
                        val flow = chunkWriterFlowOrNull()
                        if (rawSize() == 0 && !flowCollected && flow != null) {
                            flow.collect { cborDataItem -> encodeChild(buf, cborDataItem) }
                        } else {
                            val arr = rawArrayOrNull()
                            if (arr != null) {
                                for (i in 0 until arr.size) encodeChild(buf, arr[i])
                            } else {
                                val list = rawListOrNull()!!
                                for (i in 0 until list.size) encodeChild(buf, list[i])
                            }
                        }
                    }
                } else {
                    val arr = rawArrayOrNull()
                    if (arr != null) {
                        writeDefiniteHeader(buf, arr.size.toULong())
                        for (i in 0 until arr.size) encodeChild(buf, arr[i])
                    } else {
                        val list = rawListOrNull()!!
                        writeDefiniteHeader(buf, list.size.toULong())
                        for (i in 0 until list.size) encodeChild(buf, list[i])
                    }
                }
            }

        @JvmSynthetic
        internal fun streamingFlowOrNull(): Flow<CborDataItem>? =
            if ((flags and (FLAG_CHUNKED or FLAG_FLOW_COLLECTED)) == FLAG_CHUNKED && !hasRawWire && rawSize() == 0) {
                chunkWriterFlowOrNull()
            } else {
                null
            }

        @JvmSynthetic
        internal fun copyWithTag(newTag: CborTag?): CborArray {
            val slice = rawWire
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
            ).also { copy ->
                copy.flowCollected = flowCollected
                copy.headerWidthIndicator = headerWidthIndicator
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

        override val size: Int
            get() = rawSize()

        override fun isEmpty(): Boolean = rawSize() == 0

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

        override fun contains(element: CborDataItem): Boolean = indexOf(element) >= 0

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

        override fun add(element: CborDataItem): Boolean =
            promoteToMutableList().add(element).also { if (it) invalidateCbor() }

        override fun add(
            index: Int,
            element: CborDataItem,
        ) {
            promoteToMutableList().add(index, element)
            invalidateCbor()
        }

        override fun addAll(
            index: Int,
            elements: Collection<CborDataItem>,
        ): Boolean = promoteToMutableList().addAll(index, elements).also { if (it) invalidateCbor() }

        override fun addAll(elements: Collection<CborDataItem>): Boolean =
            promoteToMutableList().addAll(elements).also { if (it) invalidateCbor() }

        override fun removeAt(index: Int): CborDataItem =
            promoteToMutableList().removeAt(index).also { invalidateCbor() }

        override fun remove(element: CborDataItem): Boolean {
            val arr = rawArrayOrNull()
            if (arr != null && indexOf(element) < 0) return false
            return promoteToMutableList().remove(element).also { if (it) invalidateCbor() }
        }

        override fun removeAll(elements: Collection<CborDataItem>): Boolean =
            promoteToMutableList().removeAll(elements).also { if (it) invalidateCbor() }

        override fun retainAll(elements: Collection<CborDataItem>): Boolean =
            promoteToMutableList().retainAll(elements).also { if (it) invalidateCbor() }

        override fun clear() {
            if (rawStorage is Array<*>) {
                rawStorage = EMPTY_DATA_ITEM_ARRAY
            } else {
                rawListOrNull()!!.clear()
            }
            invalidateCbor()
        }

        override fun iterator(): MutableIterator<CborDataItem> {
            val arr = rawArrayOrNull()
            if (arr != null) {
                return FlatArrayListIterator(this, 0)
            }
            return InvalidatingMutableIterator(rawListOrNull()!!.iterator(), ::invalidateCbor)
        }

        override fun listIterator(): MutableListIterator<CborDataItem> = listIterator(0)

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

        public fun add(value: Boolean): Boolean = addMaterialized(CborSimpleValue(value))

        public fun add(value: Byte): Boolean = addMaterialized(CborInteger(value))

        public fun add(value: Short): Boolean = addMaterialized(CborInteger(value))

        public fun add(value: Int): Boolean = addMaterialized(CborInteger(value))

        public fun add(value: Long): Boolean = addMaterialized(CborInteger(value))

        @JvmSynthetic
        public fun add(value: UByte): Boolean = addMaterialized(CborInteger(value))

        @JvmSynthetic
        public fun add(value: UShort): Boolean = addMaterialized(CborInteger(value))

        @JvmSynthetic
        public fun add(value: UInt): Boolean = addMaterialized(CborInteger(value))

        @JvmSynthetic
        public fun add(value: ULong): Boolean = addMaterialized(CborInteger(value))

        public fun add(value: Float): Boolean = addMaterialized(CborFloat(value))

        public fun add(value: Double): Boolean = addMaterialized(CborFloat(value))

        public fun add(value: BigInteger): Boolean = addMaterialized(CborInteger.fromBigInteger(value))

        public fun add(value: String): Boolean = addMaterialized(CborTextString(value))

        public fun add(value: ByteArray): Boolean = addMaterialized(CborByteString(value))

        public fun addNull(): Boolean = addMaterialized(CborSimpleValue.NULL)

        public fun addUndefined(): Boolean = addMaterialized(CborSimpleValue.UNDEFINED)

        // --- Long index convenience and strict + nullable typed element getters ---

        public operator fun get(index: Long): CborDataItem {
            ensureFlowMaterialized()
            val sz = rawSize()
            if (index < 0L || index >= sz.toLong()) {
                throw IndexOutOfBoundsException("Index $index out of bounds for CborArray of size $sz")
            }
            return this[index.toInt()]
        }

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

        @Throws(CborException::class)
        public fun getBoolean(index: Int): Boolean = extractStrictBoolean(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getBoolean(index: Long): Boolean = extractStrictBoolean(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getBooleanOrNull(index: Int): Boolean? =
            optionalElement(index)?.let { extractStrictBoolean(it, "index $index") }

        @Throws(CborException::class)
        public fun getBooleanOrNull(index: Long): Boolean? =
            optionalElement(index)?.let { extractStrictBoolean(it, "index $index") }

        @Throws(CborException::class)
        public fun getByte(index: Int): Byte = extractStrictByte(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getByte(index: Long): Byte = extractStrictByte(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getByteOrNull(index: Int): Byte? =
            optionalElement(index)?.let { extractStrictByte(it, "index $index") }

        @Throws(CborException::class)
        public fun getByteOrNull(index: Long): Byte? =
            optionalElement(index)?.let { extractStrictByte(it, "index $index") }

        @Throws(CborException::class)
        public fun getShort(index: Int): Short = extractStrictShort(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getShort(index: Long): Short = extractStrictShort(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getShortOrNull(index: Int): Short? =
            optionalElement(index)?.let { extractStrictShort(it, "index $index") }

        @Throws(CborException::class)
        public fun getShortOrNull(index: Long): Short? =
            optionalElement(index)?.let { extractStrictShort(it, "index $index") }

        @Throws(CborException::class)
        public fun getInt(index: Int): Int = extractStrictInt(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getInt(index: Long): Int = extractStrictInt(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getIntOrNull(index: Int): Int? =
            optionalElement(index)?.let { extractStrictInt(it, "index $index") }

        @Throws(CborException::class)
        public fun getIntOrNull(index: Long): Int? =
            optionalElement(index)?.let { extractStrictInt(it, "index $index") }

        @Throws(CborException::class)
        public fun getLong(index: Int): Long = extractStrictLong(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getLong(index: Long): Long = extractStrictLong(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getLongOrNull(index: Int): Long? =
            optionalElement(index)?.let { extractStrictLong(it, "index $index") }

        @Throws(CborException::class)
        public fun getLongOrNull(index: Long): Long? =
            optionalElement(index)?.let { extractStrictLong(it, "index $index") }

        @JvmName("getUByte")
        @Throws(CborException::class)
        public fun getUByte(index: Int): UByte = extractStrictUByte(requireElement(index), "index $index")

        @JvmName("getUByte")
        @Throws(CborException::class)
        public fun getUByte(index: Long): UByte = extractStrictUByte(requireElement(index), "index $index")

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUByteOrNull(index: Int): UByte? =
            optionalElement(index)?.let { extractStrictUByte(it, "index $index") }

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUByteOrNull(index: Long): UByte? =
            optionalElement(index)?.let { extractStrictUByte(it, "index $index") }

        @JvmName("getUShort")
        @Throws(CborException::class)
        public fun getUShort(index: Int): UShort = extractStrictUShort(requireElement(index), "index $index")

        @JvmName("getUShort")
        @Throws(CborException::class)
        public fun getUShort(index: Long): UShort = extractStrictUShort(requireElement(index), "index $index")

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUShortOrNull(index: Int): UShort? =
            optionalElement(index)?.let { extractStrictUShort(it, "index $index") }

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUShortOrNull(index: Long): UShort? =
            optionalElement(index)?.let { extractStrictUShort(it, "index $index") }

        @JvmName("getUInt")
        @Throws(CborException::class)
        public fun getUInt(index: Int): UInt = extractStrictUInt(requireElement(index), "index $index")

        @JvmName("getUInt")
        @Throws(CborException::class)
        public fun getUInt(index: Long): UInt = extractStrictUInt(requireElement(index), "index $index")

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUIntOrNull(index: Int): UInt? =
            optionalElement(index)?.let { extractStrictUInt(it, "index $index") }

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getUIntOrNull(index: Long): UInt? =
            optionalElement(index)?.let { extractStrictUInt(it, "index $index") }

        @JvmName("getULong")
        @Throws(CborException::class)
        public fun getULong(index: Int): ULong = extractStrictULong(requireElement(index), "index $index")

        @JvmName("getULong")
        @Throws(CborException::class)
        public fun getULong(index: Long): ULong = extractStrictULong(requireElement(index), "index $index")

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getULongOrNull(index: Int): ULong? =
            optionalElement(index)?.let { extractStrictULong(it, "index $index") }

        @JvmSynthetic
        @Throws(CborException::class)
        public fun getULongOrNull(index: Long): ULong? =
            optionalElement(index)?.let { extractStrictULong(it, "index $index") }

        @Throws(CborException::class)
        public fun getBigInteger(index: Int): BigInteger = extractStrictBigInteger(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getBigInteger(index: Long): BigInteger = extractStrictBigInteger(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getBigIntegerOrNull(index: Int): BigInteger? =
            optionalElement(index)?.let { extractStrictBigInteger(it, "index $index") }

        @Throws(CborException::class)
        public fun getBigIntegerOrNull(index: Long): BigInteger? =
            optionalElement(index)?.let { extractStrictBigInteger(it, "index $index") }

        @Throws(CborException::class)
        public fun getFloat(index: Int): Float = extractStrictFloat(requireElement(index), "index $index").floatValue

        @Throws(CborException::class)
        public fun getFloat(index: Long): Float = extractStrictFloat(requireElement(index), "index $index").floatValue

        @Throws(CborException::class)
        public fun getFloatOrNull(index: Int): Float? =
            optionalElement(index)?.let { extractStrictFloat(it, "index $index").floatValue }

        @Throws(CborException::class)
        public fun getFloatOrNull(index: Long): Float? =
            optionalElement(index)?.let { extractStrictFloat(it, "index $index").floatValue }

        @Throws(CborException::class)
        public fun getDouble(index: Int): Double = extractStrictFloat(requireElement(index), "index $index").doubleValue

        @Throws(CborException::class)
        public fun getDouble(index: Long): Double = extractStrictFloat(requireElement(index), "index $index").doubleValue

        @Throws(CborException::class)
        public fun getDoubleOrNull(index: Int): Double? =
            optionalElement(index)?.let { extractStrictFloat(it, "index $index").doubleValue }

        @Throws(CborException::class)
        public fun getDoubleOrNull(index: Long): Double? =
            optionalElement(index)?.let { extractStrictFloat(it, "index $index").doubleValue }

        @Throws(CborException::class)
        public fun getString(index: Int): String = extractStrictString(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getString(index: Long): String = extractStrictString(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getStringOrNull(index: Int): String? =
            optionalElement(index)?.let { extractStrictString(it, "index $index") }

        @Throws(CborException::class)
        public fun getStringOrNull(index: Long): String? =
            optionalElement(index)?.let { extractStrictString(it, "index $index") }

        @Throws(CborException::class)
        public fun getBytes(index: Int): ByteArray = extractStrictBytes(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getBytes(index: Long): ByteArray = extractStrictBytes(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getBytesOrNull(index: Int): ByteArray? =
            optionalElement(index)?.let { extractStrictBytes(it, "index $index") }

        @Throws(CborException::class)
        public fun getBytesOrNull(index: Long): ByteArray? =
            optionalElement(index)?.let { extractStrictBytes(it, "index $index") }

        @Throws(CborException::class)
        public fun getArray(index: Int): CborArray = extractStrictArray(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getArray(index: Long): CborArray = extractStrictArray(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getArrayOrNull(index: Int): CborArray? =
            optionalElement(index)?.let { extractStrictArray(it, "index $index") }

        @Throws(CborException::class)
        public fun getArrayOrNull(index: Long): CborArray? =
            optionalElement(index)?.let { extractStrictArray(it, "index $index") }

        @Throws(CborException::class)
        public fun getMap(index: Int): CborMap = extractStrictMap(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getMap(index: Long): CborMap = extractStrictMap(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getMapOrNull(index: Int): CborMap? =
            optionalElement(index)?.let { extractStrictMap(it, "index $index") }

        @Throws(CborException::class)
        public fun getMapOrNull(index: Long): CborMap? =
            optionalElement(index)?.let { extractStrictMap(it, "index $index") }

        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is CborArray && containerEquals(this, other))

        override fun hashCode(): Int = containerHashCode(this)

        internal companion object {
            @JvmSynthetic
            internal operator fun invoke(
                items: MutableList<CborDataItem> = mutableListOf(),
                tag: CborTag? = null,
                cbor: MemorySegment?,
                chunked: Boolean = false,
                chunkWriterFlow: Flow<CborDataItem> = emptyFlow(),
            ): CborArray =
                CborArray(
                    rawStorage = items,
                    tag = tag,
                    rawSlice = cbor,
                    rawWireOffset = 0,
                    rawWireLength = -1,
                    chunked = chunked,
                    chunkWriterFlow = if (chunkWriterFlow === emptyFlow<CborDataItem>()) null else chunkWriterFlow,
                    trustedSlice = false,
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
                    skipRegisterCachedSubtree = skipRegisterCachedSubtree,
                )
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
