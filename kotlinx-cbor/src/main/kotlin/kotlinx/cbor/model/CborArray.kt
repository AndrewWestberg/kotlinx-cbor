package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.lang.foreign.MemorySegment
import java.math.BigInteger

/**
 * Mutable CBOR array with semantic equality. Parsed wire slices are retained on untouched
 * arrays and subtrees, and invalidated across the mutated array and its enclosing ancestors
 * whenever elements are modified.
 */
class CborArray
    private constructor(
        @get:JvmSynthetic
        internal val rawItems: MutableList<CborDataItem>,
        private val items: InvalidatingMutableList<CborDataItem>,
        tag: CborTag?,
        rawSlice: Any?,
        val chunked: Boolean,
        private val chunkWriterFlow: Flow<CborDataItem>,
        trustedSlice: Boolean,
        val preserveIndefiniteFraming: Boolean = false,
    ) : CborDataItem(CborMajorType.ARRAY, tag, rawSlice), MutableList<CborDataItem> by items {
        @JvmOverloads
        constructor(
            items: MutableList<CborDataItem> = mutableListOf(),
            tag: CborTag? = null,
            chunked: Boolean = false,
            chunkWriterFlow: Flow<CborDataItem>? = null,
            preserveIndefiniteFraming: Boolean = false,
        ) : this(
            items,
            InvalidatingMutableList(items),
            tag,
            null,
            chunked || preserveIndefiniteFraming,
            chunkWriterFlow ?: emptyFlow(),
            trustedSlice = false,
            preserveIndefiniteFraming = preserveIndefiniteFraming,
        )

        constructor(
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

        init {
            items.owner = this
            val initialSlice = cbor
            if (!trustedSlice && initialSlice != null) {
                validateContainerSlice(initialSlice, CborMajorType.ARRAY, chunked, "CborArray")
            }
            if (initialSlice != null) {
                registerCachedSubtree()
            }
        }

        override val additionalInfo: AdditionalInfo
            get() = if (chunked) AdditionalInfo.INDEFINITE else AdditionalInfo.ofLength(rawItems.size.toULong())

        @JvmSynthetic
        override fun encodedSize(): ULong =
            encodedItemSize {
                val elements = semanticItems()
                additionalInfo.headerSize(onIndefinite = { 2uL }) + elements.sumOf { it.encodedSize() }
            }

        @Throws(CborException::class)
        override suspend fun encodeCbor(buffer: LongByteBuffer?): LongByteBuffer =
            encodeItem(buffer) { buf ->
                if (chunked) {
                    writeIndefinite(buf) {
                        if (rawItems.isEmpty() && !flowCollected) {
                            chunkWriterFlow.collect { cborDataItem -> encodeChild(buf, cborDataItem) }
                        } else {
                            for (cborDataItem in rawItems) {
                                encodeChild(buf, cborDataItem)
                            }
                        }
                    }
                } else {
                    writeDefiniteHeader(buf, rawItems.size.toULong())
                    rawItems.forEach { encodeChild(buf, it) }
                }
            }

        private var flowCollected = false

        @JvmSynthetic
        internal fun streamingFlowOrNull(): Flow<CborDataItem>? =
            if (chunked && cbor == null && rawItems.isEmpty() && !flowCollected) chunkWriterFlow else null

        @JvmSynthetic
        internal fun copyWithTag(newTag: CborTag?): CborArray {
            val slice = cbor
            return CborArray(
                rawItems = rawItems,
                items = InvalidatingMutableList(rawItems),
                tag = newTag,
                rawSlice = slice,
                chunked = chunked,
                chunkWriterFlow = chunkWriterFlow,
                trustedSlice = slice != null,
                preserveIndefiniteFraming = preserveIndefiniteFraming,
            ).also { copy ->
                copy.flowCollected = flowCollected
                registerSharedSlicePeer(copy)
            }
        }

        @JvmSynthetic
        internal fun semanticItems(): List<CborDataItem> = materializedItems()

        private fun materializedItems(): MutableList<CborDataItem> {
            if (chunked && cbor == null && rawItems.isEmpty() && !flowCollected) {
                runBlocking { chunkWriterFlow.collect { rawItems.add(it) } }
                flowCollected = true
            }
            return items
        }

        // --- Primitive, String, and ByteArray element addition overloads ---

        fun add(value: Boolean): Boolean = materializedItems().add(CborSimpleValue(value))

        fun add(value: Byte): Boolean = materializedItems().add(CborInteger(value))

        fun add(value: Short): Boolean = materializedItems().add(CborInteger(value))

        fun add(value: Int): Boolean = materializedItems().add(CborInteger(value))

        fun add(value: Long): Boolean = materializedItems().add(CborInteger(value))

        @JvmSynthetic
        fun add(value: UByte): Boolean = materializedItems().add(CborInteger(value))

        @JvmSynthetic
        fun add(value: UShort): Boolean = materializedItems().add(CborInteger(value))

        @JvmSynthetic
        fun add(value: UInt): Boolean = materializedItems().add(CborInteger(value))

        @JvmSynthetic
        fun add(value: ULong): Boolean = materializedItems().add(CborInteger(value))

        fun add(value: Float): Boolean = materializedItems().add(CborFloat(value))

        fun add(value: Double): Boolean = materializedItems().add(CborFloat(value))

        fun add(value: BigInteger): Boolean = materializedItems().add(CborInteger.fromBigInteger(value))

        fun add(value: String): Boolean = materializedItems().add(CborTextString(value))

        fun add(value: ByteArray): Boolean = materializedItems().add(CborByteString(value))

        fun addNull(): Boolean = materializedItems().add(CborSimpleValue.NULL)

        fun addUndefined(): Boolean = materializedItems().add(CborSimpleValue.UNDEFINED)

        // --- Long index convenience and strict + nullable typed element getters ---

        operator fun get(index: Long): CborDataItem {
            if (index < 0L || index >= materializedItems().size.toLong()) {
                throw IndexOutOfBoundsException("Index $index out of bounds for CborArray of size ${materializedItems().size}")
            }
            return materializedItems()[index.toInt()]
        }

        fun getOrNull(index: Long): CborDataItem? =
            if (index >= 0L && index < materializedItems().size.toLong()) materializedItems()[index.toInt()] else null

        private fun requireElement(index: Int): CborDataItem {
            val list = materializedItems()
            if (index < 0 || index >= list.size) {
                throw IndexOutOfBoundsException("Index $index out of bounds for CborArray of size ${list.size}")
            }
            return list[index]
        }

        private fun elementOrNull(index: Int): CborDataItem? = materializedItems().getOrNull(index)

        @Throws(CborException::class)
        fun getBoolean(index: Int): Boolean = extractStrictBoolean(requireElement(index), "index $index")

        @Throws(CborException::class)
        fun getBoolean(index: Long): Boolean = extractStrictBoolean(this[index], "index $index")

        fun getBooleanOrNull(index: Int): Boolean? = elementOrNull(index)?.let(::extractNullableBoolean)

        fun getBooleanOrNull(index: Long): Boolean? = getOrNull(index)?.let(::extractNullableBoolean)

        @Throws(CborException::class)
        fun getByte(index: Int): Byte = extractStrictInteger(requireElement(index), "index $index").byteValueExact()

        @Throws(CborException::class)
        fun getByte(index: Long): Byte = extractStrictInteger(this[index], "index $index").byteValueExact()

        fun getByteOrNull(index: Int): Byte? = (elementOrNull(index) as? CborInteger)?.byteValueOrNull()

        fun getByteOrNull(index: Long): Byte? = (getOrNull(index) as? CborInteger)?.byteValueOrNull()

        @Throws(CborException::class)
        fun getShort(index: Int): Short = extractStrictInteger(requireElement(index), "index $index").shortValueExact()

        @Throws(CborException::class)
        fun getShort(index: Long): Short = extractStrictInteger(this[index], "index $index").shortValueExact()

        fun getShortOrNull(index: Int): Short? = (elementOrNull(index) as? CborInteger)?.shortValueOrNull()

        fun getShortOrNull(index: Long): Short? = (getOrNull(index) as? CborInteger)?.shortValueOrNull()

        @Throws(CborException::class)
        fun getInt(index: Int): Int = extractStrictInteger(requireElement(index), "index $index").intValueExact()

        @Throws(CborException::class)
        fun getInt(index: Long): Int = extractStrictInteger(this[index], "index $index").intValueExact()

        fun getIntOrNull(index: Int): Int? = (elementOrNull(index) as? CborInteger)?.intValueOrNull()

        fun getIntOrNull(index: Long): Int? = (getOrNull(index) as? CborInteger)?.intValueOrNull()

        @Throws(CborException::class)
        fun getLong(index: Int): Long = extractStrictInteger(requireElement(index), "index $index").longValueExact()

        @Throws(CborException::class)
        fun getLong(index: Long): Long = extractStrictInteger(this[index], "index $index").longValueExact()

        fun getLongOrNull(index: Int): Long? = (elementOrNull(index) as? CborInteger)?.longValueOrNull()

        fun getLongOrNull(index: Long): Long? = (getOrNull(index) as? CborInteger)?.longValueOrNull()

        @JvmName("getUByte")
        @Throws(CborException::class)
        fun getUByte(index: Int): UByte = extractStrictInteger(requireElement(index), "index $index").ubyteValueExact()

        @JvmName("getUByte")
        @Throws(CborException::class)
        fun getUByte(index: Long): UByte = extractStrictInteger(this[index], "index $index").ubyteValueExact()

        @JvmSynthetic
        fun getUByteOrNull(index: Int): UByte? = (elementOrNull(index) as? CborInteger)?.ubyteValueOrNull()

        @JvmSynthetic
        fun getUByteOrNull(index: Long): UByte? = (getOrNull(index) as? CborInteger)?.ubyteValueOrNull()

        @JvmName("getUShort")
        @Throws(CborException::class)
        fun getUShort(index: Int): UShort = extractStrictInteger(requireElement(index), "index $index").ushortValueExact()

        @JvmName("getUShort")
        @Throws(CborException::class)
        fun getUShort(index: Long): UShort = extractStrictInteger(this[index], "index $index").ushortValueExact()

        @JvmSynthetic
        fun getUShortOrNull(index: Int): UShort? = (elementOrNull(index) as? CborInteger)?.ushortValueOrNull()

        @JvmSynthetic
        fun getUShortOrNull(index: Long): UShort? = (getOrNull(index) as? CborInteger)?.ushortValueOrNull()

        @JvmName("getUInt")
        @Throws(CborException::class)
        fun getUInt(index: Int): UInt = extractStrictInteger(requireElement(index), "index $index").uintValueExact()

        @JvmName("getUInt")
        @Throws(CborException::class)
        fun getUInt(index: Long): UInt = extractStrictInteger(this[index], "index $index").uintValueExact()

        @JvmSynthetic
        fun getUIntOrNull(index: Int): UInt? = (elementOrNull(index) as? CborInteger)?.uintValueOrNull()

        @JvmSynthetic
        fun getUIntOrNull(index: Long): UInt? = (getOrNull(index) as? CborInteger)?.uintValueOrNull()

        @JvmName("getULong")
        @Throws(CborException::class)
        fun getULong(index: Int): ULong = extractStrictInteger(requireElement(index), "index $index").ulongValueExact()

        @JvmName("getULong")
        @Throws(CborException::class)
        fun getULong(index: Long): ULong = extractStrictInteger(this[index], "index $index").ulongValueExact()

        @JvmSynthetic
        fun getULongOrNull(index: Int): ULong? = (elementOrNull(index) as? CborInteger)?.ulongValueOrNull()

        @JvmSynthetic
        fun getULongOrNull(index: Long): ULong? = (getOrNull(index) as? CborInteger)?.ulongValueOrNull()

        @Throws(CborException::class)
        fun getBigInteger(index: Int): BigInteger = extractStrictBigInteger(requireElement(index), "index $index")

        @Throws(CborException::class)
        fun getBigInteger(index: Long): BigInteger = extractStrictBigInteger(this[index], "index $index")

        fun getBigIntegerOrNull(index: Int): BigInteger? = elementOrNull(index)?.let(::extractNullableBigInteger)

        fun getBigIntegerOrNull(index: Long): BigInteger? = getOrNull(index)?.let(::extractNullableBigInteger)

        @Throws(CborException::class)
        fun getFloat(index: Int): Float = extractStrictFloat(requireElement(index), "index $index").floatValue

        @Throws(CborException::class)
        fun getFloat(index: Long): Float = extractStrictFloat(this[index], "index $index").floatValue

        fun getFloatOrNull(index: Int): Float? = (elementOrNull(index) as? CborFloat)?.floatValue

        fun getFloatOrNull(index: Long): Float? = (getOrNull(index) as? CborFloat)?.floatValue

        @Throws(CborException::class)
        fun getDouble(index: Int): Double = extractStrictFloat(requireElement(index), "index $index").doubleValue

        @Throws(CborException::class)
        fun getDouble(index: Long): Double = extractStrictFloat(this[index], "index $index").doubleValue

        fun getDoubleOrNull(index: Int): Double? = (elementOrNull(index) as? CborFloat)?.doubleValue

        fun getDoubleOrNull(index: Long): Double? = (getOrNull(index) as? CborFloat)?.doubleValue

        @Throws(CborException::class)
        fun getString(index: Int): String = extractStrictString(requireElement(index), "index $index")

        @Throws(CborException::class)
        fun getString(index: Long): String = extractStrictString(this[index], "index $index")

        @Throws(CborException::class)
        fun getStringOrNull(index: Int): String? = (elementOrNull(index) as? CborTextString)?.value

        @Throws(CborException::class)
        fun getStringOrNull(index: Long): String? = (getOrNull(index) as? CborTextString)?.value

        @Throws(CborException::class)
        fun getBytes(index: Int): ByteArray = extractStrictBytes(requireElement(index), "index $index")

        @Throws(CborException::class)
        fun getBytes(index: Long): ByteArray = extractStrictBytes(this[index], "index $index")

        @Throws(CborException::class)
        fun getBytesOrNull(index: Int): ByteArray? = (elementOrNull(index) as? CborByteString)?.toByteArray()

        @Throws(CborException::class)
        fun getBytesOrNull(index: Long): ByteArray? = (getOrNull(index) as? CborByteString)?.toByteArray()

        @Throws(CborException::class)
        fun getArray(index: Int): CborArray = extractStrictArray(requireElement(index), "index $index")

        @Throws(CborException::class)
        fun getArray(index: Long): CborArray = extractStrictArray(this[index], "index $index")

        fun getArrayOrNull(index: Int): CborArray? = elementOrNull(index) as? CborArray

        fun getArrayOrNull(index: Long): CborArray? = getOrNull(index) as? CborArray

        @Throws(CborException::class)
        fun getMap(index: Int): CborMap = extractStrictMap(requireElement(index), "index $index")

        @Throws(CborException::class)
        fun getMap(index: Long): CborMap = extractStrictMap(this[index], "index $index")

        fun getMapOrNull(index: Int): CborMap? = elementOrNull(index) as? CborMap

        fun getMapOrNull(index: Long): CborMap? = getOrNull(index) as? CborMap

        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is CborArray && containerEquals(this, other))

        override fun hashCode(): Int = containerHashCode(this)

        companion object {
            @JvmSynthetic
            internal operator fun invoke(
                items: MutableList<CborDataItem> = mutableListOf(),
                tag: CborTag? = null,
                cbor: MemorySegment?,
                chunked: Boolean = false,
                chunkWriterFlow: Flow<CborDataItem> = emptyFlow(),
            ): CborArray = CborArray(items, InvalidatingMutableList(items), tag, cbor, chunked, chunkWriterFlow, trustedSlice = false)

            @JvmSynthetic
            internal fun trusted(
                items: MutableList<CborDataItem>,
                tag: CborTag?,
                cbor: MemorySegment,
                chunked: Boolean,
            ): CborArray = CborArray(items, InvalidatingMutableList(items), tag, cbor, chunked, emptyFlow(), trustedSlice = true)
        }
    }
