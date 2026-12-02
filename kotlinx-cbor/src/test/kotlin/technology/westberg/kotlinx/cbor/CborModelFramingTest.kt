package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.lang.foreign.MemorySegment
import java.lang.reflect.Modifier
import kotlin.test.*

class CborModelFramingTest {
    private fun segment(hex: String): MemorySegment = MemorySegment.ofArray(hex.hexToByteArray())

    private fun LongByteBuffer.hex(): String =
        buildString {
            while (hasRemaining()) append(get().toHexString())
        }

    private suspend fun assertFramingParity(
        item: CborDataItem,
        expectedHex: String,
    ) {
        val expectedBytes = expectedHex.hexToByteArray().size.toULong()
        assertEquals(expectedBytes, item.encodedSize(), "encodedSize mismatch for $item")

        val allocated = item.encodeCbor()
        assertEquals(0L, allocated.position)
        assertEquals(expectedBytes.toLong(), allocated.limit)
        assertEquals(expectedHex, allocated.hex())

        val preallocated = LongByteBuffer.allocate(expectedBytes.toLong() + 16)
        val encoded = item.encodeCbor(preallocated)
        assertSame(preallocated, encoded)
        assertEquals(0L, encoded.position)
        assertEquals(expectedBytes.toLong(), encoded.limit)
        assertEquals(expectedHex, encoded.hex())
    }

    @Test
    fun additionalInfoWidthSelectionAndHeaderSizingFollowRfc8949() {
        val boundaries =
            listOf(
                0uL to AdditionalInfo.DIRECT,
                23uL to AdditionalInfo.DIRECT,
                24uL to AdditionalInfo.ONE_BYTE,
                255uL to AdditionalInfo.ONE_BYTE,
                256uL to AdditionalInfo.TWO_BYTES,
                65535uL to AdditionalInfo.TWO_BYTES,
                65536uL to AdditionalInfo.FOUR_BYTES,
                4294967295uL to AdditionalInfo.FOUR_BYTES,
                4294967296uL to AdditionalInfo.EIGHT_BYTES,
                ULong.MAX_VALUE to AdditionalInfo.EIGHT_BYTES,
            )
        for ((length, expected) in boundaries) {
            assertEquals(expected, AdditionalInfo.ofLength(length), "length=$length")
        }

        assertEquals(1uL, AdditionalInfo.DIRECT.headerSize())
        assertEquals(2uL, AdditionalInfo.ONE_BYTE.headerSize())
        assertEquals(3uL, AdditionalInfo.TWO_BYTES.headerSize())
        assertEquals(5uL, AdditionalInfo.FOUR_BYTES.headerSize())
        assertEquals(9uL, AdditionalInfo.EIGHT_BYTES.headerSize())
        assertEquals(2uL, AdditionalInfo.INDEFINITE.headerSize(onIndefinite = { 2uL }))
        assertEquals(1uL, AdditionalInfo.INDEFINITE.headerSize(onIndefinite = { 1uL }))

        val reservedError = assertFailsWith<CborException> { AdditionalInfo.RESERVED.headerSize() }
        assertEquals("Reserved additional information", reservedError.message)

        for (nonDefinite in listOf(AdditionalInfo.INDEFINITE, AdditionalInfo.RESERVED)) {
            val error = assertFailsWith<CborException> { nonDefinite.definiteHeaderSize("Custom header error") }
            assertEquals("Custom header error", error.message)
        }
    }

    @Test
    fun definiteFramingParityAcrossAllSevenModelClasses() =
        runBlocking {
            // 1. CborDiscreteNumber / CborInteger across all 5 definite widths
            assertFramingParity(CborInteger(23), "17")
            assertFramingParity(CborInteger(24), "1818")
            assertFramingParity(CborInteger(256), "190100")
            assertFramingParity(CborInteger(65536), "1a00010000")
            assertFramingParity(CborInteger(4294967296L), "1b0000000100000000")
            assertFramingParity(CborInteger(-25), "3818")

            // 2. CborTag outer-first iterative chain across all 5 definite widths + snapshot mix
            val tagChain =
                CborTag(
                    4294967296uL,
                    CborTag(
                        65536uL,
                        CborTag(
                            256uL,
                            CborTag(
                                24uL,
                                CborTag(2uL),
                            ),
                        ),
                    ),
                )
            val expectedTagHex = "c2d818d90100da00010000db0000000100000000"
            assertEquals((expectedTagHex.length / 2).toULong(), tagChain.encodedSize())
            assertEquals(expectedTagHex, tagChain.encodeCbor().hex())
            assertFramingParity(CborInteger(1, tagChain), expectedTagHex + "01")

            // 3. CborByteString across direct, 1-byte, and 2-byte lengths
            assertFramingParity(CborByteString(LongByteBuffer.wrap(ByteArray(23) { 0x0a })), "57" + "0a".repeat(23))
            assertFramingParity(CborByteString(LongByteBuffer.wrap(ByteArray(24) { 0x0b })), "5818" + "0b".repeat(24))
            assertFramingParity(CborByteString(LongByteBuffer.wrap(ByteArray(256) { 0x0c })), "590100" + "0c".repeat(256))

            // 4. CborTextString across direct, 1-byte, and 2-byte lengths
            assertFramingParity(CborTextString("a".repeat(23)), "77" + "61".repeat(23))
            assertFramingParity(CborTextString("b".repeat(24)), "7818" + "62".repeat(24))
            assertFramingParity(CborTextString("c".repeat(256)), "790100" + "63".repeat(256))

            // 5. CborArray across direct, 1-byte, and 2-byte lengths + tagged children
            val array24 = CborArray(MutableList(24) { CborInteger(0) })
            assertFramingParity(array24, "9818" + "00".repeat(24))
            val array256 = CborArray(MutableList(256) { CborInteger(1) })
            assertFramingParity(array256, "990100" + "01".repeat(256))
            val taggedChildArray =
                CborArray(
                    mutableListOf(CborInteger(1, CborTag(2uL)), CborTextString("x", CborTag(24uL))),
                    tag = CborTag(3uL),
                )
            assertFramingParity(taggedChildArray, "c382c201d8186178")

            // 6. CborMap across direct, 1-byte, and 2-byte lengths + tagged entries
            val map24 =
                CborMap(
                    LinkedHashMap<CborDataItem, CborDataItem>().apply {
                        repeat(24) { idx -> put(CborInteger(idx.toLong()), CborInteger(0)) }
                    }
                )
            val expectedMap24Entries =
                buildString {
                    repeat(24) { idx ->
                        append(if (idx < 24) idx.toByte().toHexString() else "")
                        append("00")
                    }
                }
            assertFramingParity(map24, "b818$expectedMap24Entries")
            val map256 =
                CborMap(
                    LinkedHashMap<CborDataItem, CborDataItem>().apply {
                        repeat(256) { idx -> put(CborInteger(idx.toLong()), CborSimpleValue.TRUE) }
                    }
                )
            assertEquals(3uL + 24uL * 2uL + (256uL - 24uL) * 3uL, map256.encodedSize())
            assertEquals("b90100", map256.encodeCbor().hex().take(6))

            // 7. CborOther (simple values, floats, and tags)
            assertFramingParity(CborSimpleValue.FALSE, "f4")
            assertFramingParity(CborSimpleValue(true), "f5")
            assertFramingParity(CborSimpleValue(32, tag = CborTag(1uL)), "c1f820")
            assertFramingParity(CborFloat(1.5, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT), "f93e00")
            assertFramingParity(CborFloat(100000.0f), "fa47c35000")
            assertFramingParity(CborFloat(1.1, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT), "fb3ff199999999999a")
        }

    @Test
    fun cborMapAndCborArrayReportOwnTypeOnInvalidAdditionalInfo() =
        runBlocking {
            val buf = LongByteBuffer.allocate(16)
            for (invalid in listOf(AdditionalInfo.INDEFINITE, AdditionalInfo.RESERVED)) {
                val mapError = assertFailsWith<CborException> { CborMap().writeDefiniteHeader(buf, 0uL, invalid) }
                assertEquals("Invalid additional info for CborMap", mapError.message)
                assertFalse(mapError.message!!.contains("CborArray"))

                val arrayError = assertFailsWith<CborException> { CborArray().writeDefiniteHeader(buf, 0uL, invalid) }
                assertEquals("Invalid additional info for CborArray", arrayError.message)
            }

            // Verify 4-byte and 8-byte definite header encoding directly for array/map/byte/text major types
            val headerBuf = LongByteBuffer.allocate(9)
            CborMap().writeDefiniteHeader(headerBuf, 0x01020304uL, AdditionalInfo.FOUR_BYTES)
            assertEquals("ba01020304", headerBuf.flip().hex())

            headerBuf.clear()
            CborMap().writeDefiniteHeader(headerBuf, 0x0102030405060708uL, AdditionalInfo.EIGHT_BYTES)
            assertEquals("bb0102030405060708", headerBuf.flip().hex())
        }

    @Test
    fun chunkedBufferRequirementsAndLazyStringSlicesArePreserved(): Unit =
        runBlocking {
            // Chunked CborArray and CborMap allocate encodedSize() when buffer == null while collecting single-shot flows once
            var arrayFlowCollections = 0
            val chunkedArray =
                CborArray(
                    chunked = true,
                    chunkWriterFlow =
                        kotlinx.coroutines.flow.flow {
                            check(++arrayFlowCollections == 1) { "chunkWriterFlow should only be collected once" }
                            emit(CborInteger(1))
                        },
                    tag = CborTag(1uL),
                )
            assertEquals(4uL, chunkedArray.encodedSize())
            assertEquals("c19f01ff", chunkedArray.encodeCbor(null).hex())
            assertEquals(1, arrayFlowCollections)
            assertEquals("c19f01ff", chunkedArray.encodeCbor(LongByteBuffer.allocate(16)).hex())

            // Pre-allocated buffers continue streaming chunkWriterFlow without materializing container items
            val streamingArray = CborArray(chunked = true, chunkWriterFlow = flowOf(CborInteger(1), CborInteger(2)), tag = CborTag(1uL))
            assertEquals("c19f0102ff", streamingArray.encodeCbor(LongByteBuffer.allocate(16)).hex())
            assertEquals(0, streamingArray.size)
            assertNotNull(streamingArray.streamingFlowOrNull())

            var mapFlowCollections = 0
            val chunkedMap =
                CborMap(
                    chunked = true,
                    chunkWriterFlow =
                        kotlinx.coroutines.flow.flow {
                            check(++mapFlowCollections == 1) { "chunkWriterFlow should only be collected once" }
                            emit(CborTextString("k") to CborInteger(2))
                        },
                    tag = CborTag(1uL),
                )
            assertEquals(6uL, chunkedMap.encodedSize())
            assertEquals("c1bf616b02ff", chunkedMap.encodeCbor(null).hex())
            assertEquals(1, mapFlowCollections)
            assertEquals("c1bf616b02ff", chunkedMap.encodeCbor(LongByteBuffer.allocate(16)).hex())

            val streamingMap =
                CborMap(
                    chunked = true,
                    chunkWriterFlow = flowOf(CborTextString("k") to CborInteger(2)),
                    tag = CborTag(1uL),
                )
            assertEquals("c1bf616b02ff", streamingMap.encodeCbor(LongByteBuffer.allocate(16)).hex())
            assertEquals(0, streamingMap.size)
            assertNotNull(streamingMap.streamingFlowOrNull())

            // Chunked CborByteString and CborTextString allow buffer == null by allocating encodedSize()
            val chunkedBytes =
                CborByteString(
                    chunked = true,
                    chunkWriterFlow =
                        flowOf(
                            CborByteString(LongByteBuffer.wrap(byteArrayOf(0x01))),
                            CborByteString(LongByteBuffer.wrap(byteArrayOf(0x02, 0x03))),
                        ),
                    tag = CborTag(24uL),
                )
            assertEquals(9uL, chunkedBytes.encodedSize())
            assertEquals("d8185f4101420203ff", chunkedBytes.encodeCbor(null).hex())

            val chunkedText =
                CborTextString(
                    chunked = true,
                    chunkWriterFlow = flowOf(CborTextString("ab"), CborTextString("c")),
                    tag = CborTag(24uL),
                )
            assertEquals(9uL, chunkedText.encodedSize())
            assertEquals("d8187f6261626163ff", chunkedText.encodeCbor(null).hex())

            // Direct construction on malformed headers is rejected immediately with CborException,
            // while valid snapshots preserve encodedSize/encodeCbor without eagerly materializing values.
            for (invalidByteHeader in listOf("5f", "5c")) {
                val ex = assertFailsWith<CborException> { CborByteString(cbor = segment(invalidByteHeader)) }
                assertTrue(ex.message!!.contains("CborByteString"))
            }
            for (invalidTextHeader in listOf("7f", "7c")) {
                val ex = assertFailsWith<CborException> { CborTextString(cbor = segment(invalidTextHeader)) }
                assertTrue(ex.message!!.contains("CborTextString"))
            }

            // Definite snapshot offsets across all 5 header widths
            assertEquals("61", CborByteString(cbor = segment("4161")).longByteBuffer.hex())
            assertEquals("61", CborByteString(cbor = segment("580161")).longByteBuffer.hex())
            assertEquals("61", CborByteString(cbor = segment("59000161")).longByteBuffer.hex())
            assertEquals("61", CborByteString(cbor = segment("5a0000000161")).longByteBuffer.hex())
            assertEquals("61", CborByteString(cbor = segment("5b000000000000000161")).longByteBuffer.hex())

            assertEquals("a", CborTextString(cbor = segment("6161")).value)
            assertEquals("a", CborTextString(cbor = segment("780161")).value)
            assertEquals("a", CborTextString(cbor = segment("79000161")).value)
            assertEquals("a", CborTextString(cbor = segment("7a0000000161")).value)
            assertEquals("a", CborTextString(cbor = segment("7b000000000000000161")).value)
        }

    @Test
    fun sealedHierarchyAndAdditionalInfoHeaderSizeContractsArePreserved() {
        assertTrue(CborDataItem::class.java.isSealed)
        assertTrue(CborDiscreteNumber::class.java.isSealed)
        assertTrue(CborOther::class.java.isSealed)
        assertFalse(CborDataItem::class.java.isAssignableFrom(CborTag::class.java))
        assertEquals(listOf<Class<*>>(CborInteger::class.java), CborDiscreteNumber::class.java.permittedSubclasses.toList())
        assertEquals(
            setOf<Class<*>>(CborSimpleValue::class.java, CborFloat::class.java),
            CborOther::class.java.permittedSubclasses.toSet(),
        )

        val indefiniteErr =
            assertFailsWith<CborException> {
                AdditionalInfo.INDEFINITE.headerSize(
                    onIndefinite = { throw CborException("Indefinite length not supported for CborDiscreteNumber") },
                )
            }
        assertEquals("Indefinite length not supported for CborDiscreteNumber", indefiniteErr.message)

        val reservedErr = assertFailsWith<CborException> { AdditionalInfo.RESERVED.headerSize() }
        assertEquals("Reserved additional information", reservedErr.message)
        assertEquals(1uL, AdditionalInfo.INDEFINITE.headerSize(onIndefinite = { 1uL }))
    }

    @Test
    fun publicModelHierarchyAndDelegationRemainUnchanged() {
        assertTrue(MutableList::class.java.isAssignableFrom(CborArray::class.java))
        assertTrue(MutableMap::class.java.isAssignableFrom(CborMap::class.java))

        val publicDataItemMethods =
            CborDataItem::class.java.declaredMethods
                .filter {
                    (Modifier.isPublic(it.modifiers) || Modifier.isProtected(it.modifiers)) &&
                        !it.isSynthetic &&
                        !it.name.contains('$')
                }
                .map { it.name }
                .toSet()
        assertEquals(
            setOf(
                "getMajorType",
                "getTag",
                "encodeCbor",
                "getAdditionalInfo",
                "encodedSize",
                "equals",
                "hashCode",
                "toDiagnosticString",
                "toString",
            ),
            publicDataItemMethods,
        )

        val publicCompanionMethods =
            AdditionalInfo.Companion::class.java.declaredMethods
                .filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && !it.name.contains('$') }
                .map { it.name }
                .toSet()
        assertEquals(setOf("ofByte"), publicCompanionMethods)
    }
}
