package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.ktx.readByte
import kotlinx.cbor.ktx.readInt
import kotlinx.cbor.ktx.readLong
import kotlinx.cbor.ktx.readShort
import kotlinx.cbor.model.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import kotlin.test.*

class CborModelSemanticsTest {
    private fun segment(hex: String) = MemorySegment.ofArray(hex.hexToByteArray())

    private fun integer(hex: String) = CborInteger(cbor = segment(hex))

    private fun float(
        hex: String,
        type: CborOtherType
    ) = CborFloat(type = type, cbor = segment(hex))

    @Test
    fun decodedKeysUseSemanticEquality() {
        val map =
            CborMap(
                mutableMapOf(
                    integer("190001") to CborTextString("integer"),
                    CborTextString(cbor = segment("780161")) to CborTextString("text"),
                    CborByteString(cbor = segment("580161")) to CborTextString("bytes"),
                    CborInteger(1, CborTag(42uL)) to CborTextString("tagged"),
                    CborSimpleValue(1) to CborTextString("simple"),
                    CborFloat(1.0) to CborTextString("float"),
                )
            )
        assertEquals(CborTextString("integer"), map[CborInteger(1)])
        assertEquals(CborTextString("text"), map[CborTextString("a")])
        assertEquals(CborTextString("bytes"), map[CborByteString(LongByteBuffer.wrap(byteArrayOf(97)))])
        assertEquals(CborTextString("tagged"), map[CborInteger(1, CborTag(42uL))])
        assertEquals(CborTextString("simple"), map[CborSimpleValue(1)])
        assertEquals(CborTextString("float"), map[CborFloat(1.0)])
        assertEquals(6, map.size)
        assertNull(map[CborInteger(1, CborTag(43uL))])
    }

    @Test
    fun integerAndTagRangesDoNotLoseBits() {
        for ((hex, expected) in listOf(
            "1980ff" to "33023",
            "1a80ff80ff" to "2164228351",
            "1bffffffffffffffff" to "18446744073709551615",
            "3bffffffffffffffff" to "-18446744073709551616",
        )) {
            val decoded = integer(hex)
            assertEquals(expected.toBigInteger(), decoded.value)
            assertEquals(CborInteger(expected), decoded)
            assertEquals(CborInteger(expected).hashCode(), decoded.hashCode())
        }
        assertEquals(ULong.MAX_VALUE, CborTag(cbor = segment("dbffffffffffffffff")).ulongValue)
        assertEquals(0x80ff.toShort(), LongByteBuffer.wrap("80ff".hexToByteArray()).getShort())
        assertEquals(0x80ff80ff.toInt(), LongByteBuffer.wrap("80ff80ff".hexToByteArray()).getInt())
        assertEquals(0x80ff80ff80ff80ffuL.toLong(), LongByteBuffer.wrap("80ff80ff80ff80ff".hexToByteArray()).getLong())

        Arena.ofConfined().use { arena ->
            val heap = segment("1b80ff80ff80ff80ff80ff80ff80ff")
            val native = arena.allocate(heap.byteSize()).copyFrom(heap)
            for (seg in listOf(heap, native)) {
                assertEquals(0x1b.toByte(), seg.readByte(0L))
                assertEquals(0x80ffuL, seg.readShort(1L))
                assertEquals(0x80ff80ffuL, seg.readInt(3L))
                assertEquals(0x80ff80ff80ff80ffuL, seg.readLong(7L))
            }
        }
    }

    @Test
    fun floatWidthsZerosAndNanPayloadsUseGenericEquivalence() {
        val half = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT
        val single = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT
        val double = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT
        assertEquals(CborFloat(1.5), float("f93e00", half))
        assertEquals(CborFloat(1.5), float("fa3fc00000", single))
        assertEquals(0L, float("f90000", half).value.toRawBits())
        assertEquals(Long.MIN_VALUE, float("f98000", half).value.toRawBits())
        assertEquals(CborFloat(0.0), CborFloat(-0.0))
        assertEquals(CborFloat(0.0).hashCode(), CborFloat(-0.0).hashCode())
        assertEquals(5.9604644775390625e-8, float("f90001", half).value)
        assertEquals(Double.POSITIVE_INFINITY, float("f97c00", half).value)
        assertEquals(Double.NEGATIVE_INFINITY, float("f9fc00", half).value)
        val nan = float("f97e01", half)
        assertTrue(nan.value.isNaN())
        assertEquals(nan, float("fa7fc02000", single))
        assertEquals(nan, float("fb7ff8040000000000", double))
        assertNotEquals(nan, float("fbfff8040000000000", double))
        assertEquals(nan.hashCode(), float("fb7ff8040000000000", double).hashCode())
        assertNotEquals(nan, float("f97e00", half))
        assertEquals(CborInteger(7), CborMap(mutableMapOf(nan to CborInteger(7)))[float("fa7fc02000", single)])
    }

    @Test
    fun chunkingAndMapOrderAreNotValues() {
        val text = CborTextString(chunked = true, chunks = mutableListOf(CborTextString("a"), CborTextString("ü")))
        assertEquals("aü", text.value)
        assertEquals(CborTextString("aü"), text)
        assertEquals(CborTextString("aü").hashCode(), text.hashCode())
        val bytes =
            CborByteString(
                chunked = true,
                chunks =
                    mutableListOf(
                        CborByteString(LongByteBuffer.wrap(byteArrayOf(1))),
                        CborByteString(LongByteBuffer.wrap(byteArrayOf(2, 3))),
                    )
            )
        val flat = CborByteString(LongByteBuffer.wrap(byteArrayOf(1, 2, 3)))
        assertEquals(flat, bytes)
        assertEquals(flat.hashCode(), bytes.hashCode())
        val a = CborMap(linkedMapOf(CborInteger(1) to text, CborInteger(2) to bytes))
        val b = CborMap(linkedMapOf(CborInteger(2) to flat, CborInteger(1) to CborTextString("aü")), chunked = true)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals(CborArray(mutableListOf(CborInteger(1))), CborArray(mutableListOf(integer("1801")), chunked = true))
        val hashBefore = a.hashCode()
        a[CborInteger(3)] = CborInteger(4)
        assertNotEquals(hashBefore, a.hashCode())
        assertNotEquals(CborArray(tag = CborTag(1uL)), CborArray(tag = CborTag(2uL)))
    }

    @Test
    fun parsedAndConstructedValuesEncodeWithoutChangingContent() =
        runBlocking {
            val tag = CborTag(2uL, CborTag(1uL))
            assertEquals("c1c200", CborInteger(0, tag).encodeCbor().hex())
            val text = CborTextString("ü")
            assertEquals("62c3bc", text.encodeCbor().hex())
            assertEquals("ü", text.value)
            assertEquals("62c3bc", text.encodeCbor().hex())
            val chunks =
                CborByteString(
                    chunked = true,
                    chunkWriterFlow =
                        flowOf(
                            CborByteString(LongByteBuffer.wrap(byteArrayOf(1))),
                            CborByteString(LongByteBuffer.wrap(byteArrayOf(2))),
                        )
                )
            assertEquals("5f41014102ff", chunks.encodeCbor(LongByteBuffer.allocate(32)).hex())
            assertEquals("f90000", CborFloat(0.0, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT).encodeCbor().hex())
            assertEquals("f98000", CborFloat(-0.0, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT).encodeCbor().hex())
            assertEquals("f93c00", CborFloat(1.00048828125, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT).encodeCbor().hex())
            assertEquals("f90000", CborFloat(2.98023223876953125e-8, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT).encodeCbor().hex())
            assertEquals("f90002", CborFloat(8.94069671630859375e-8, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT).encodeCbor().hex())
            val array = CborArray(mutableListOf(CborInteger(1)))
            array.add(CborInteger(2))
            assertEquals("820102", array.encodeCbor().hex())
            assertEquals("f8ff", CborSimpleValue(255.toByte()).encodeCbor().hex())
            assertEquals(255.toUByte(), CborSimpleValue(255.toByte()).unsignedValue)
            assertEquals(CborSimpleValueType.UNALLOCATED, CborSimpleValue(255.toByte()).cborSimpleValueType)
            assertEquals(CborSimpleValueType.UNALLOCATED, CborSimpleValueType.ofByte(0))
            assertEquals(CborSimpleValueType.RESERVED, CborSimpleValue.RESERVED.cborSimpleValueType)
            assertNotEquals(CborSimpleValue(0), CborSimpleValue.RESERVED)
            assertFailsWith<CborException> { CborSimpleValue.RESERVED.encodeCbor() }
            assertNotEquals(CborSimpleValue.FALSE, CborSimpleValue.TRUE)
            assertNotEquals(CborSimpleValue(16), CborSimpleValue(17))
            assertNotEquals(CborSimpleValue(16), CborSimpleValue(16, CborTag(1uL)))
            for (reserved in 24..31) {
                assertEquals(CborSimpleValueType.RESERVED, CborSimpleValueType.ofByte(reserved.toByte()))
                assertFailsWith<IllegalArgumentException> { CborSimpleValue(reserved.toByte()) }
            }

            val chunkedTextFromList =
                CborTextString(
                    chunked = true,
                    chunks = mutableListOf(CborTextString("hel"), CborTextString("lo")),
                )
            assertEquals("7f6368656c626c6fff", chunkedTextFromList.encodeCbor().hex())
            val chunkedTextFromFlow =
                CborTextString(
                    chunked = true,
                    chunkWriterFlow = flowOf(CborTextString("hel"), CborTextString("lo")),
                )
            assertEquals("7f6368656c626c6fff", chunkedTextFromFlow.encodeCbor(LongByteBuffer.allocate(32)).hex())

            assertEquals(
                listOf("ulongValue"),
                CborDiscreteNumber::class.java.declaredFields.map { it.name },
            )
        }

    @Test
    fun chunkedByteStringMutationsSharedParentsAndDeepTreesInvalidateSlices(): Unit =
        runBlocking {
            // Outer array [ (_ h'aa'_0, h'bb'_0), h'cc'_0 ] with non-preferred chunk headers
            val nestedHex = "98025f5801aa5801bbff5801cc"
            val outer = Cbor.decodeFull(nestedHex.hexToByteArray()) as CborArray
            val chunkedBytes = outer[0] as CborByteString
            val siblingBytes = outer[1] as CborByteString

            // Append a new chunk and remove the second chunk via subList
            chunkedBytes.chunks!!.subList(1, 2).clear()
            chunkedBytes.chunks.add(CborByteString(byteArrayOf(0xdd.toByte())))

            assertNull(Cbor.rawBytesOrNull(chunkedBytes))
            assertNull(Cbor.rawBytesOrNull(outer))
            assertEquals("5801cc", Cbor.rawBytesOrNull(siblingBytes)?.toHexString())
            assertContentEquals(byteArrayOf(0xaa.toByte(), 0xdd.toByte()), chunkedBytes.toByteArray())

            // Untouched first chunk keeps 5801aa and untouched sibling keeps 5801cc across all encoders
            val expectedRetained = "825f5801aa41ddff5801cc"
            assertEquals(expectedRetained, outer.encodeCbor().hex())
            assertEquals(expectedRetained, Cbor.encodeToByteArray(outer).toHexString())
            assertEquals(
                "825f41aa41ddff41cc",
                Cbor.encodeToByteArray(outer, CborEncoderConfig(retainParsedSlices = false)).toHexString(),
            )

            val syncOut = java.io.ByteArrayOutputStream()
            val gen = CborGenerator(syncOut)
            gen.writeDataItemBlocking(outer)
            gen.flushBlocking()
            assertEquals(expectedRetained, syncOut.toByteArray().toHexString())

            val ch = CborChannel(256L)
            ch.write(outer)
            assertEquals(expectedRetained, Cbor.encodeToByteArray(ch.read()).toHexString())

            // Flow-backed chunked CborByteString preserves chunk boundaries in Cbor.encodeToByteArray
            val flowChunked =
                CborByteString(
                    chunked = true,
                    chunkWriterFlow =
                        flowOf(
                            CborByteString(byteArrayOf(0x01)),
                            CborByteString(byteArrayOf(0x02, 0x03)),
                        ),
                )
            assertEquals("5f4101420203ff", Cbor.encodeToByteArray(flowChunked).toHexString())

            // Shared child container referenced in multiple cached parents clears every parent slice
            val sharedChild = Cbor.decodeFull("98011801".hexToByteArray()) as CborArray
            val parentA = CborArray(items = mutableListOf(sharedChild), cbor = segment("980198011801"))
            val parentB = CborMap(items = mutableMapOf(CborTextString("k") to sharedChild), cbor = segment("b801616b98011801"))
            assertNotNull(Cbor.rawBytesOrNull(parentA))
            assertNotNull(Cbor.rawBytesOrNull(parentB))

            sharedChild.add(2)
            assertNull(Cbor.rawBytesOrNull(sharedChild))
            assertNull(Cbor.rawBytesOrNull(parentA))
            assertNull(Cbor.rawBytesOrNull(parentB))
            assertEquals("8182180102", parentA.encodeCbor().hex())
            assertEquals("a1616b82180102", parentB.encodeCbor().hex())

            // untag() / copyWithTag shares backing collection and invalidates both peers and enclosing parents
            val enclosing = Cbor.decodeFull("9801c198011801".hexToByteArray()) as CborArray
            val taggedChild = enclosing.getArray(0)
            val untaggedView = CborTags.untag(taggedChild) as CborArray
            assertNotNull(Cbor.rawBytesOrNull(taggedChild))
            assertNotNull(Cbor.rawBytesOrNull(untaggedView))

            untaggedView.add(7)
            assertNull(Cbor.rawBytesOrNull(untaggedView))
            assertNull(Cbor.rawBytesOrNull(taggedChild))
            assertNull(Cbor.rawBytesOrNull(enclosing))
            assertEquals("81c182180107", enclosing.encodeCbor().hex())

            // Iterative ArrayDeque invalidation handles 20,000-deep trees without StackOverflowError
            val depth = 20_000
            val deepBytes = ByteArray(depth + 1) { idx -> if (idx < depth) 0x81.toByte() else 0x00 }
            val deepRoot = Cbor.decodeFull(deepBytes, CborDecoderConfig(maxNestingDepth = depth + 5)) as CborArray
            var cursor = deepRoot
            repeat(depth - 1) {
                cursor = cursor.getArray(0)
            }
            assertNotNull(Cbor.rawBytesOrNull(deepRoot))
            assertNotNull(Cbor.rawBytesOrNull(cursor))

            cursor[0] = CborInteger(1)
            assertNull(Cbor.rawBytesOrNull(cursor))
            assertNull(Cbor.rawBytesOrNull(deepRoot))
            val reencodedDeep = Cbor.encodeToByteArray(deepRoot)
            assertEquals(depth + 1, reencodedDeep.size)
            assertEquals(0x01.toByte(), reencodedDeep.last())
        }
}
