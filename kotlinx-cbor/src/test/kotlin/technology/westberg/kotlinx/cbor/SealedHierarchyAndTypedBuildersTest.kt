package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.dsl.cborArray
import technology.westberg.kotlinx.cbor.dsl.cborMap
import technology.westberg.kotlinx.cbor.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.math.BigInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SealedHierarchyAndTypedBuildersTest {
    private val cachedValueField =
        CborInteger::class.java.getDeclaredField("cachedValue").apply {
            isAccessible = true
        }

    private fun assertNoCachedBigInteger(item: CborInteger) {
        assertNull(cachedValueField.get(item), "Expected zero BigInteger allocation on $item")
    }

    @Test
    fun `CborInteger constructs from all signed and unsigned primitives without allocating BigInteger`() {
        val tag = CborTag(42)

        val fromByteMin = CborInteger(Byte.MIN_VALUE)
        val fromByteMax = CborInteger(Byte.MAX_VALUE, tag)
        val fromShortMin = CborInteger(Short.MIN_VALUE)
        val fromShortMax = CborInteger(Short.MAX_VALUE, tag)
        val fromIntMin = CborInteger(Int.MIN_VALUE)
        val fromIntMax = CborInteger(Int.MAX_VALUE, tag)
        val fromLongMin = CborInteger(Long.MIN_VALUE)
        val fromLongMax = CborInteger(Long.MAX_VALUE, tag)
        val fromUByte = CborInteger(UByte.MAX_VALUE, tag)
        val fromUShort = CborInteger(UShort.MAX_VALUE)
        val fromUInt = CborInteger(UInt.MAX_VALUE, tag)
        val fromULong = CborInteger(ULong.MAX_VALUE)

        val allItems =
            listOf(
                fromByteMin,
                fromByteMax,
                fromShortMin,
                fromShortMax,
                fromIntMin,
                fromIntMax,
                fromLongMin,
                fromLongMax,
                fromUByte,
                fromUShort,
                fromUInt,
                fromULong,
            )
        allItems.forEach(::assertNoCachedBigInteger)

        // Exact primitive extraction, diagnostic formatting, and untagging also avoid BigInteger allocation
        assertEquals(Byte.MIN_VALUE, fromByteMin.byteValueExact())
        assertEquals(Byte.MAX_VALUE, fromByteMax.byteValueExact())
        assertEquals(Short.MIN_VALUE, fromShortMin.shortValueExact())
        assertEquals(Short.MAX_VALUE, fromShortMax.shortValueExact())
        assertEquals(Int.MIN_VALUE, fromIntMin.intValueExact())
        assertEquals(Int.MAX_VALUE, fromIntMax.intValueExact())
        assertEquals(Long.MIN_VALUE, fromLongMin.longValueExact())
        assertEquals(Long.MAX_VALUE, fromLongMax.longValueExact())
        assertEquals(UByte.MAX_VALUE, fromUByte.ubyteValueExact())
        assertEquals(255, fromUByte.intValueExact())
        assertEquals(UShort.MAX_VALUE, fromUShort.ushortValueExact())
        assertEquals(65535, fromUShort.intValueExact())
        assertEquals(UInt.MAX_VALUE, fromUInt.uintValueExact())
        assertEquals(4294967295L, fromUInt.longValueExact())
        assertEquals(ULong.MAX_VALUE, fromULong.ulongValueExact())

        assertEquals("-9223372036854775808", fromLongMin.toString())
        assertEquals("18446744073709551615", fromULong.toString())
        val untaggedMax = fromLongMax.untag() as CborInteger
        assertEquals(Long.MAX_VALUE, untaggedMax.longValueExact())

        allItems.forEach(::assertNoCachedBigInteger)
        assertNoCachedBigInteger(untaggedMax)

        // Round-trip through Cbor codec and verify semantic equality with BigInteger-constructed items
        for (item in allItems) {
            val encoded = Cbor.encodeToByteArray(item)
            val decoded = Cbor.decodeFull(encoded) as CborInteger
            assertNoCachedBigInteger(decoded)
            assertEquals(item, decoded)
            assertEquals(item.hashCode(), decoded.hashCode())
        }

        // Lazy .value still produces the exact BigInteger when explicitly requested
        assertEquals(BigInteger.valueOf(Long.MIN_VALUE), fromLongMin.value)
        assertEquals(BigInteger("18446744073709551615"), fromULong.value)
    }

    @Test
    fun `CborInteger exact extractors enforce boundaries and distinguish raw wire argument on negatives`() {
        val minusOne = CborInteger(-1L)
        assertEquals(CborMajorType.NEGATIVE_INTEGER, minusOne.majorType)
        assertEquals(0uL, minusOne.rawWireArgument)
        assertEquals(0uL, minusOne.ulongValue)
        assertEquals((-1).toByte(), minusOne.byteValueExact())
        assertEquals((-1).toShort(), minusOne.shortValueExact())
        assertEquals(-1, minusOne.intValueExact())
        assertEquals(-1L, minusOne.longValueExact())
        assertFailsWith<ArithmeticException> { minusOne.ubyteValueExact() }
        assertFailsWith<ArithmeticException> { minusOne.ushortValueExact() }
        assertFailsWith<ArithmeticException> { minusOne.uintValueExact() }
        assertFailsWith<ArithmeticException> { minusOne.ulongValueExact() }
        assertNoCachedBigInteger(minusOne)

        // Signed boundaries
        assertEquals(Byte.MIN_VALUE, CborInteger(-128).byteValueExact())
        assertEquals(Byte.MAX_VALUE, CborInteger(127).byteValueExact())
        assertFailsWith<ArithmeticException> { CborInteger(-129).byteValueExact() }
        assertFailsWith<ArithmeticException> { CborInteger(128).byteValueExact() }

        assertEquals(Short.MIN_VALUE, CborInteger(-32768).shortValueExact())
        assertEquals(Short.MAX_VALUE, CborInteger(32767).shortValueExact())
        assertFailsWith<ArithmeticException> { CborInteger(-32769).shortValueExact() }
        assertFailsWith<ArithmeticException> { CborInteger(32768).shortValueExact() }

        assertEquals(Int.MIN_VALUE, CborInteger(Int.MIN_VALUE.toLong()).intValueExact())
        assertEquals(Int.MAX_VALUE, CborInteger(Int.MAX_VALUE.toLong()).intValueExact())
        assertFailsWith<ArithmeticException> { CborInteger(Int.MIN_VALUE.toLong() - 1L).intValueExact() }
        assertFailsWith<ArithmeticException> { CborInteger(Int.MAX_VALUE.toLong() + 1L).intValueExact() }

        val aboveLongMax = CborInteger(Long.MAX_VALUE.toULong() + 1uL)
        assertEquals(Long.MAX_VALUE.toULong() + 1uL, aboveLongMax.ulongValueExact())
        assertFailsWith<ArithmeticException> { aboveLongMax.longValueExact() }
        assertFailsWith<ArithmeticException> { aboveLongMax.uintValueExact() }

        val minCborInt = Cbor.decodeFull("3bffffffffffffffff".hexToByteArray()) as CborInteger
        assertNoCachedBigInteger(minCborInt)
        assertEquals(ULong.MAX_VALUE, minCborInt.rawWireArgument)
        assertEquals("-18446744073709551616", minCborInt.toString())
        assertFailsWith<ArithmeticException> { minCborInt.longValueExact() }
        assertFailsWith<ArithmeticException> { minCborInt.ulongValueExact() }
        assertEquals(CborInteger.MIN_VALUE, minCborInt.value)

        // Unsigned boundaries
        assertEquals(255u.toUByte(), CborInteger(255).ubyteValueExact())
        assertFailsWith<ArithmeticException> { CborInteger(256).ubyteValueExact() }
        assertEquals(65535u.toUShort(), CborInteger(65535).ushortValueExact())
        assertFailsWith<ArithmeticException> { CborInteger(65536).ushortValueExact() }
        assertEquals(UInt.MAX_VALUE, CborInteger(UInt.MAX_VALUE).uintValueExact())
        assertFailsWith<ArithmeticException> { CborInteger(UInt.MAX_VALUE.toULong() + 1uL).uintValueExact() }
    }

    @Test
    fun `CborFloat Float constructor and CborSimpleValue Boolean and UByte constructors round-trip`() {
        val single = CborFloat(1.5f)
        assertEquals(CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT, single.type)
        assertEquals(1.5f, single.floatValue)
        assertEquals(1.5, single.doubleValue)
        assertContentEquals("fa3fc00000".hexToByteArray(), Cbor.encodeToByteArray(single))

        // Distinct NaN payload round-trips in Float constructor
        val customNanBits = 0x7fc00123
        val customNan = CborFloat(Float.fromBits(customNanBits))
        assertEquals(customNanBits, customNan.floatValue.toRawBits())
        val decodedNan = Cbor.decodeFull(Cbor.encodeToByteArray(customNan)) as CborFloat
        assertEquals(customNan, decodedNan)
        assertEquals(customNanBits, decodedNan.floatValue.toRawBits())

        val boolTrue = CborSimpleValue(true)
        val boolFalse = CborSimpleValue(false, CborTag(1))
        assertTrue(boolTrue.booleanValue)
        assertEquals(true, boolTrue.booleanValueOrNull)
        assertFalse(boolFalse.booleanValue)
        assertEquals(false, boolFalse.booleanValueOrNull)
        assertEquals(1L, boolFalse.outermostTag())

        val simpleLow = CborSimpleValue(19u.toUByte())
        val simpleHigh = CborSimpleValue(200u.toUByte(), CborTag(2u))
        assertEquals(CborOtherType.SIMPLE_VALUE, simpleLow.type)
        assertEquals(19u.toUByte(), simpleLow.unsignedValue)
        assertNull(simpleLow.booleanValueOrNull)
        assertFailsWith<CborException> { simpleLow.booleanValue }
        assertNull(CborSimpleValue.NULL.booleanValueOrNull)
        assertFailsWith<CborException> { CborSimpleValue.NULL.booleanValue }

        assertEquals(CborOtherType.SIMPLE_VALUE_NEXT_BYTE, simpleHigh.type)
        assertEquals(200u.toUByte(), simpleHigh.unsignedValue)
        assertEquals(2L, simpleHigh.outermostTag())
        assertContentEquals("c2f8c8".hexToByteArray(), Cbor.encodeToByteArray(simpleHigh))

        for (reserved in 24u..31u) {
            assertFailsWith<IllegalArgumentException> { CborSimpleValue(reserved.toUByte()) }
        }
    }

    @Test
    fun `CborMap and CborArray support String and Long key operations and strict and nullable typed getters`() {
        val map = CborMap()
        map["flag"] = true
        map["byte"] = (-42).toByte()
        map["short"] = 1234.toShort()
        map["int"] = -99_999
        map["long"] = Long.MIN_VALUE
        map["ubyte"] = 250u.toUByte()
        map["ushort"] = 60_000u.toUShort()
        map["uint"] = 4_000_000_000u
        map["ulong"] = ULong.MAX_VALUE
        map["big"] = BigInteger.ONE.shiftLeft(80)
        map["float"] = 3.25f
        map["double"] = -0.125
        map["text"] = "hello"
        map["bytes"] = byteArrayOf(0xde.toByte(), 0xad.toByte())
        map[1L] = "by-long-key"
        map[-5L] = 777
        map["nullVal"] = CborSimpleValue.NULL

        val nestedArr = CborArray()
        nestedArr.add(true)
        nestedArr.add(12.toByte())
        nestedArr.add(300.toShort())
        nestedArr.add(100_000)
        nestedArr.add(-5_000_000_000L)
        nestedArr.add(200u.toUByte())
        nestedArr.add(50_000u.toUShort())
        nestedArr.add(3_000_000_000u)
        nestedArr.add(ULong.MAX_VALUE)
        nestedArr.add(BigInteger.ONE.shiftLeft(70).negate())
        nestedArr.add(2.5f)
        nestedArr.add(6.25)
        nestedArr.add("elem")
        nestedArr.add(byteArrayOf(1, 2, 3))
        nestedArr.addNull()
        nestedArr.addUndefined()
        map["arr"] = nestedArr

        val subMap = CborMap()
        subMap.put(42L, 99uL)
        map["sub"] = subMap

        val decoded = Cbor.decodeFull(Cbor.encodeToByteArray(map)) as CborMap

        assertTrue(decoded.containsKey("flag"))
        assertTrue(decoded.containsKey(1L))
        assertTrue(decoded.containsKey(-5L))
        assertFalse(decoded.containsKey("missing"))
        assertFalse(decoded.containsKey(999L))

        assertTrue(decoded.getBoolean("flag"))
        assertEquals((-42).toByte(), decoded.getByte("byte"))
        assertEquals(1234.toShort(), decoded.getShort("short"))
        assertEquals(-99_999, decoded.getInt("int"))
        assertEquals(Long.MIN_VALUE, decoded.getLong("long"))
        assertEquals(250u.toUByte(), decoded.getUByte("ubyte"))
        assertEquals(60_000u.toUShort(), decoded.getUShort("ushort"))
        assertEquals(4_000_000_000u, decoded.getUInt("uint"))
        assertEquals(ULong.MAX_VALUE, decoded.getULong("ulong"))
        assertEquals(BigInteger.ONE.shiftLeft(80), decoded.getBigInteger("big"))
        assertEquals(3.25f, decoded.getFloat("float"))
        assertEquals(-0.125, decoded.getDouble("double"))
        assertEquals("hello", decoded.getString("text"))
        assertContentEquals(byteArrayOf(0xde.toByte(), 0xad.toByte()), decoded.getBytes("bytes"))
        assertEquals("by-long-key", decoded.getString(1L))
        assertEquals(777, decoded.getInt(-5L))
        assertEquals(99uL, decoded.getMap("sub").getULong(42L))

        // Nullable getters return null only for missing keys, indices >= size, or untagged NULL / UNDEFINED
        assertNull(decoded.getIntOrNull("missing"))
        assertNull(decoded.getStringOrNull("nullVal"))
        assertNull(decoded.getBooleanOrNull("nullVal"))
        assertFailsWith<CborException> { decoded.getIntOrNull("text") }
        assertFailsWith<CborException> { decoded.getIntOrNull("ulong") }
        assertFailsWith<CborException> { decoded.getULongOrNull("long") }
        assertNull(decoded.getStringOrNull(999L))

        // Strict getters throw CborException on missing/wrong-type and numeric overflow; *ValueExact() keeps ArithmeticException
        assertFailsWith<CborException> { decoded.getInt("missing") }
        assertFailsWith<CborException> { decoded.getInt("nullVal") }
        assertFailsWith<CborException> { decoded.getInt("text") }
        assertFailsWith<CborException> { decoded.getInt("ulong") }
        assertFailsWith<CborException> { decoded.getULong("long") }
        assertFailsWith<ArithmeticException> { (decoded["ulong"] as CborInteger).intValueExact() }
        assertFailsWith<ArithmeticException> { (decoded["long"] as CborInteger).ulongValueExact() }

        val arr = decoded.getArray("arr")
        assertTrue(arr.getBoolean(0))
        assertEquals(12.toByte(), arr.getByte(1))
        assertEquals(300.toShort(), arr.getShort(2))
        assertEquals(100_000, arr.getInt(3))
        assertEquals(-5_000_000_000L, arr.getLong(4L))
        assertEquals(200u.toUByte(), arr.getUByte(5))
        assertEquals(50_000u.toUShort(), arr.getUShort(6))
        assertEquals(3_000_000_000u, arr.getUInt(7))
        assertEquals(ULong.MAX_VALUE, arr.getULong(8L))
        assertEquals(BigInteger.ONE.shiftLeft(70).negate(), arr.getBigInteger(9))
        assertEquals(2.5f, arr.getFloat(10))
        assertEquals(6.25, arr.getDouble(11))
        assertEquals("elem", arr.getString(12))
        assertContentEquals(byteArrayOf(1, 2, 3), arr.getBytes(13))
        assertNull(arr.getStringOrNull(14))
        assertNull(arr.getBooleanOrNull(15))
        assertNull(arr.getIntOrNull(99))
        assertFailsWith<CborException> { arr.getIntOrNull(-1) }
        assertFailsWith<CborException> { arr.getInt(99) }
        assertFailsWith<IndexOutOfBoundsException> { arr[99] }
        assertFailsWith<CborException> { arr.getInt(12) }
        assertFailsWith<CborException> { arr.getInt(8) }

        // Remove by String and Long keys
        assertEquals(CborTextString("by-long-key"), decoded.remove(1L))
        assertFalse(decoded.containsKey(1L))
        assertEquals(CborTextString("hello"), decoded.remove("text"))
        assertFalse(decoded.containsKey("text"))
    }

    @Test
    fun `cborMap and cborArray @CborDsl builders preserve canonical order wire slices and exhaustive matching`() =
        runBlocking {
            val built =
                cborMap(sortOrder = CanonicalSortOrder.CORE_DETERMINISTIC, tag = CborTag(CborTag.SELF_DESCRIBED_CBOR)) {
                    put("zz", 1)
                    put("a", true)
                    this[2L] = "two"
                    put("float32", 1.25f)
                    put("bytes", byteArrayOf(0x01, 0x02))
                    putNull("nothing")
                    putUndefined("undef")
                    putArray("items", tag = CborTag(99)) {
                        add(false)
                        add(10.toByte())
                        add(20.toShort())
                        add(30)
                        add(40L)
                        add(50u.toUByte())
                        add(60u.toUShort())
                        add(70u)
                        add(80uL)
                        add(BigInteger.ONE.shiftLeft(66))
                        add("nested")
                        add(byteArrayOf(0x0a))
                        addNull()
                        addUndefined()
                        addMap {
                            put("inner", 7)
                        }
                        addArray {
                            add(1)
                        }
                    }
                    putMap("meta") {
                        add(Pair(CborTextString("pairKey"), CborInteger(123)))
                    }
                }

            // Canonical key ordering puts integer key 2 before shorter text key "a" before longer text key "zz"
            val keys = built.keys.toList()
            assertEquals(CborInteger(2), keys[0])
            assertEquals(CborTextString("a"), keys[1])

            val bytes = Cbor.encodeToByteArray(built)
            val roundTripped = Cbor.decodeFull(bytes) as CborMap
            assertEquals(built, roundTripped)
            assertEquals(built.hashCode(), roundTripped.hashCode())
            assertEquals("two", roundTripped.getString(2L))
            assertEquals(123, roundTripped.getMap("meta").getInt("pairKey"))
            assertEquals(7, roundTripped.getArray("items").getMap(14).getInt("inner"))

            // Non-preferred wire slices on decoded items and tags still round-trip losslessly
            val nonPreferredWire = "d8181805".hexToByteArray() // non-preferred tag 24 (d818) + non-preferred uint 5 (1805)
            val decodedSliceItem = Cbor.decodeFull(nonPreferredWire)
            assertContentEquals(nonPreferredWire, Cbor.encodeToByteArray(decodedSliceItem))
            assertContentEquals("1805".hexToByteArray(), Cbor.encodeToByteArray(decodedSliceItem.untag()))

            val standaloneTag = CborTag(2uL, CborTag(1uL))
            assertContentEquals("c1c2".hexToByteArray(), standaloneTag.encodeCbor().toByteArray())
            assertSame(decodedSliceItem, decodedSliceItem.untag(999L))

            // Exhaustive when over CborDataItem, CborDiscreteNumber, and CborOther without else branches
            fun classify(item: CborDataItem): String =
                when (item) {
                    is CborDiscreteNumber ->
                        when (item) {
                            is CborInteger -> "int"
                        }
                    is CborByteString -> "bstr"
                    is CborTextString -> "tstr"
                    is CborArray -> "arr"
                    is CborMap -> "map"
                    is CborOther ->
                        when (item) {
                            is CborSimpleValue -> "simple"
                            is CborFloat -> "float"
                        }
                }

            assertEquals("map", classify(roundTripped))
            assertEquals("arr", classify(roundTripped.getArray("items")))
            assertEquals("int", classify(roundTripped["zz"]!!))
            assertEquals("simple", classify(roundTripped["a"]!!))
            assertEquals("float", classify(roundTripped["float32"]!!))
            assertEquals("bstr", classify(roundTripped["bytes"]!!))
            assertEquals("tstr", classify(roundTripped[2L]!!))
        }
}
