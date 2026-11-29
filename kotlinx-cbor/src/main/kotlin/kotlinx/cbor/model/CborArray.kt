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
public class CborArray
    private constructor(
        @get:JvmSynthetic
        internal val rawItems: MutableList<CborDataItem>,
        private val items: InvalidatingMutableList<CborDataItem>,
        tag: CborTag?,
        rawSlice: Any?,
        public val chunked: Boolean,
        private val chunkWriterFlow: Flow<CborDataItem>,
        trustedSlice: Boolean,
        public val preserveIndefiniteFraming: Boolean = false,
    ) : CborDataItem(CborMajorType.ARRAY, tag, rawSlice), MutableList<CborDataItem> by items {
        @JvmOverloads
        public constructor(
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

        init {
            items.owner = this
            if (!trustedSlice) {
                val initialSlice = cbor
                if (initialSlice != null) {
                    validateContainerSlice(initialSlice, CborMajorType.ARRAY, chunked, "CborArray")
                }
            }
            if (hasRawWire) {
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
            if (chunked && !hasRawWire && rawItems.isEmpty() && !flowCollected && chunkWriterFlow !== emptyFlow<CborDataItem>()) {
                chunkWriterFlow
            } else {
                null
            }

        @JvmSynthetic
        internal fun copyWithTag(newTag: CborTag?): CborArray {
            val slice = rawWireOrNull()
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

        @JvmSynthetic
        internal fun readOnlyItems(): List<CborDataItem> {
            if (chunked && cbor == null && rawItems.isEmpty() && !flowCollected) {
                if (chunkWriterFlow !== emptyFlow<CborDataItem>()) {
                    runBlocking { chunkWriterFlow.collect { rawItems.add(it) } }
                }
                flowCollected = true
            }
            return rawItems
        }

        private fun materializedItems(): MutableList<CborDataItem> {
            if (chunked && !hasRawWire && rawItems.isEmpty() && !flowCollected) {
                if (chunkWriterFlow !== emptyFlow<CborDataItem>()) {
                    runBlocking { chunkWriterFlow.collect { rawItems.add(it) } }
                }
                flowCollected = true
            }
            return items
        }

        // --- Primitive, String, and ByteArray element addition overloads ---

        public fun add(value: Boolean): Boolean = materializedItems().add(CborSimpleValue(value))

        public fun add(value: Byte): Boolean = materializedItems().add(CborInteger(value))

        public fun add(value: Short): Boolean = materializedItems().add(CborInteger(value))

        public fun add(value: Int): Boolean = materializedItems().add(CborInteger(value))

        public fun add(value: Long): Boolean = materializedItems().add(CborInteger(value))

        @JvmSynthetic
        public fun add(value: UByte): Boolean = materializedItems().add(CborInteger(value))

        @JvmSynthetic
        public fun add(value: UShort): Boolean = materializedItems().add(CborInteger(value))

        @JvmSynthetic
        public fun add(value: UInt): Boolean = materializedItems().add(CborInteger(value))

        @JvmSynthetic
        public fun add(value: ULong): Boolean = materializedItems().add(CborInteger(value))

        public fun add(value: Float): Boolean = materializedItems().add(CborFloat(value))

        public fun add(value: Double): Boolean = materializedItems().add(CborFloat(value))

        public fun add(value: BigInteger): Boolean = materializedItems().add(CborInteger.fromBigInteger(value))

        public fun add(value: String): Boolean = materializedItems().add(CborTextString(value))

        public fun add(value: ByteArray): Boolean = materializedItems().add(CborByteString(value))

        public fun addNull(): Boolean = materializedItems().add(CborSimpleValue.NULL)

        public fun addUndefined(): Boolean = materializedItems().add(CborSimpleValue.UNDEFINED)

        // --- Long index convenience and strict + nullable typed element getters ---

        public operator fun get(index: Long): CborDataItem {
            if (index < 0L || index >= materializedItems().size.toLong()) {
                throw IndexOutOfBoundsException("Index $index out of bounds for CborArray of size ${materializedItems().size}")
            }
            return materializedItems()[index.toInt()]
        }

        public fun getOrNull(index: Long): CborDataItem? =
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
        public fun getBoolean(index: Int): Boolean = extractStrictBoolean(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getBoolean(index: Long): Boolean = extractStrictBoolean(this[index], "index $index")

        public fun getBooleanOrNull(index: Int): Boolean? = elementOrNull(index)?.let(::extractNullableBoolean)

        public fun getBooleanOrNull(index: Long): Boolean? = getOrNull(index)?.let(::extractNullableBoolean)

        @Throws(CborException::class)
        public fun getByte(index: Int): Byte = extractStrictInteger(requireElement(index), "index $index").byteValueExact()

        @Throws(CborException::class)
        public fun getByte(index: Long): Byte = extractStrictInteger(this[index], "index $index").byteValueExact()

        public fun getByteOrNull(index: Int): Byte? = (elementOrNull(index) as? CborInteger)?.byteValueOrNull()

        public fun getByteOrNull(index: Long): Byte? = (getOrNull(index) as? CborInteger)?.byteValueOrNull()

        @Throws(CborException::class)
        public fun getShort(index: Int): Short = extractStrictInteger(requireElement(index), "index $index").shortValueExact()

        @Throws(CborException::class)
        public fun getShort(index: Long): Short = extractStrictInteger(this[index], "index $index").shortValueExact()

        public fun getShortOrNull(index: Int): Short? = (elementOrNull(index) as? CborInteger)?.shortValueOrNull()

        public fun getShortOrNull(index: Long): Short? = (getOrNull(index) as? CborInteger)?.shortValueOrNull()

        @Throws(CborException::class)
        public fun getInt(index: Int): Int = extractStrictInteger(requireElement(index), "index $index").intValueExact()

        @Throws(CborException::class)
        public fun getInt(index: Long): Int = extractStrictInteger(this[index], "index $index").intValueExact()

        public fun getIntOrNull(index: Int): Int? = (elementOrNull(index) as? CborInteger)?.intValueOrNull()

        public fun getIntOrNull(index: Long): Int? = (getOrNull(index) as? CborInteger)?.intValueOrNull()

        @Throws(CborException::class)
        public fun getLong(index: Int): Long = extractStrictInteger(requireElement(index), "index $index").longValueExact()

        @Throws(CborException::class)
        public fun getLong(index: Long): Long = extractStrictInteger(this[index], "index $index").longValueExact()

        public fun getLongOrNull(index: Int): Long? = (elementOrNull(index) as? CborInteger)?.longValueOrNull()

        public fun getLongOrNull(index: Long): Long? = (getOrNull(index) as? CborInteger)?.longValueOrNull()

        @JvmName("getUByte")
        @Throws(CborException::class)
        public fun getUByte(index: Int): UByte = extractStrictInteger(requireElement(index), "index $index").ubyteValueExact()

        @JvmName("getUByte")
        @Throws(CborException::class)
        public fun getUByte(index: Long): UByte = extractStrictInteger(this[index], "index $index").ubyteValueExact()

        @JvmSynthetic
        public fun getUByteOrNull(index: Int): UByte? = (elementOrNull(index) as? CborInteger)?.ubyteValueOrNull()

        @JvmSynthetic
        public fun getUByteOrNull(index: Long): UByte? = (getOrNull(index) as? CborInteger)?.ubyteValueOrNull()

        @JvmName("getUShort")
        @Throws(CborException::class)
        public fun getUShort(index: Int): UShort = extractStrictInteger(requireElement(index), "index $index").ushortValueExact()

        @JvmName("getUShort")
        @Throws(CborException::class)
        public fun getUShort(index: Long): UShort = extractStrictInteger(this[index], "index $index").ushortValueExact()

        @JvmSynthetic
        public fun getUShortOrNull(index: Int): UShort? = (elementOrNull(index) as? CborInteger)?.ushortValueOrNull()

        @JvmSynthetic
        public fun getUShortOrNull(index: Long): UShort? = (getOrNull(index) as? CborInteger)?.ushortValueOrNull()

        @JvmName("getUInt")
        @Throws(CborException::class)
        public fun getUInt(index: Int): UInt = extractStrictInteger(requireElement(index), "index $index").uintValueExact()

        @JvmName("getUInt")
        @Throws(CborException::class)
        public fun getUInt(index: Long): UInt = extractStrictInteger(this[index], "index $index").uintValueExact()

        @JvmSynthetic
        public fun getUIntOrNull(index: Int): UInt? = (elementOrNull(index) as? CborInteger)?.uintValueOrNull()

        @JvmSynthetic
        public fun getUIntOrNull(index: Long): UInt? = (getOrNull(index) as? CborInteger)?.uintValueOrNull()

        @JvmName("getULong")
        @Throws(CborException::class)
        public fun getULong(index: Int): ULong = extractStrictInteger(requireElement(index), "index $index").ulongValueExact()

        @JvmName("getULong")
        @Throws(CborException::class)
        public fun getULong(index: Long): ULong = extractStrictInteger(this[index], "index $index").ulongValueExact()

        @JvmSynthetic
        public fun getULongOrNull(index: Int): ULong? = (elementOrNull(index) as? CborInteger)?.ulongValueOrNull()

        @JvmSynthetic
        public fun getULongOrNull(index: Long): ULong? = (getOrNull(index) as? CborInteger)?.ulongValueOrNull()

        @Throws(CborException::class)
        public fun getBigInteger(index: Int): BigInteger = extractStrictBigInteger(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getBigInteger(index: Long): BigInteger = extractStrictBigInteger(this[index], "index $index")

        public fun getBigIntegerOrNull(index: Int): BigInteger? = elementOrNull(index)?.let(::extractNullableBigInteger)

        public fun getBigIntegerOrNull(index: Long): BigInteger? = getOrNull(index)?.let(::extractNullableBigInteger)

        @Throws(CborException::class)
        public fun getFloat(index: Int): Float = extractStrictFloat(requireElement(index), "index $index").floatValue

        @Throws(CborException::class)
        public fun getFloat(index: Long): Float = extractStrictFloat(this[index], "index $index").floatValue

        public fun getFloatOrNull(index: Int): Float? = (elementOrNull(index) as? CborFloat)?.floatValue

        public fun getFloatOrNull(index: Long): Float? = (getOrNull(index) as? CborFloat)?.floatValue

        @Throws(CborException::class)
        public fun getDouble(index: Int): Double = extractStrictFloat(requireElement(index), "index $index").doubleValue

        @Throws(CborException::class)
        public fun getDouble(index: Long): Double = extractStrictFloat(this[index], "index $index").doubleValue

        public fun getDoubleOrNull(index: Int): Double? = (elementOrNull(index) as? CborFloat)?.doubleValue

        public fun getDoubleOrNull(index: Long): Double? = (getOrNull(index) as? CborFloat)?.doubleValue

        @Throws(CborException::class)
        public fun getString(index: Int): String = extractStrictString(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getString(index: Long): String = extractStrictString(this[index], "index $index")

        @Throws(CborException::class)
        public fun getStringOrNull(index: Int): String? = (elementOrNull(index) as? CborTextString)?.value

        @Throws(CborException::class)
        public fun getStringOrNull(index: Long): String? = (getOrNull(index) as? CborTextString)?.value

        @Throws(CborException::class)
        public fun getBytes(index: Int): ByteArray = extractStrictBytes(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getBytes(index: Long): ByteArray = extractStrictBytes(this[index], "index $index")

        @Throws(CborException::class)
        public fun getBytesOrNull(index: Int): ByteArray? = (elementOrNull(index) as? CborByteString)?.toByteArray()

        @Throws(CborException::class)
        public fun getBytesOrNull(index: Long): ByteArray? = (getOrNull(index) as? CborByteString)?.toByteArray()

        @Throws(CborException::class)
        public fun getArray(index: Int): CborArray = extractStrictArray(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getArray(index: Long): CborArray = extractStrictArray(this[index], "index $index")

        public fun getArrayOrNull(index: Int): CborArray? = elementOrNull(index) as? CborArray

        public fun getArrayOrNull(index: Long): CborArray? = getOrNull(index) as? CborArray

        @Throws(CborException::class)
        public fun getMap(index: Int): CborMap = extractStrictMap(requireElement(index), "index $index")

        @Throws(CborException::class)
        public fun getMap(index: Long): CborMap = extractStrictMap(this[index], "index $index")

        public fun getMapOrNull(index: Int): CborMap? = elementOrNull(index) as? CborMap

        public fun getMapOrNull(index: Long): CborMap? = getOrNull(index) as? CborMap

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
            ): CborArray = CborArray(items, InvalidatingMutableList(items), tag, cbor, chunked, chunkWriterFlow, trustedSlice = false)

            @JvmSynthetic
            internal fun trusted(
                items: MutableList<CborDataItem>,
                tag: CborTag?,
                cbor: Any?,
                chunked: Boolean,
                preserveIndefiniteFraming: Boolean = false,
            ): CborArray =
                CborArray(
                    rawItems = items,
                    items = InvalidatingMutableList(items),
                    tag = tag,
                    rawSlice = cbor,
                    chunked = chunked || preserveIndefiniteFraming,
                    chunkWriterFlow = emptyFlow(),
                    trustedSlice = true,
                    preserveIndefiniteFraming = preserveIndefiniteFraming,
                )
        }
    }
