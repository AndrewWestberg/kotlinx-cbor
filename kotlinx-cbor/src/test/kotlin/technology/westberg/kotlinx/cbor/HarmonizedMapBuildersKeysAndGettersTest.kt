package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.ktx.cborArray
import technology.westberg.kotlinx.cbor.ktx.cborMap
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMajorType
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.runBlocking
import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalStdlibApi::class)
class HarmonizedMapBuildersKeysAndGettersTest {
    @Test
    fun `chunked map builders preserve insertion order emit indefinite framing and reject canonical true with chunked true`() =
        runBlocking<Unit> {
            val topChunked =
                cborMap(chunked = true) {
                    put("zz", 1)
                    put("a", 2)
                }
            assertTrue(topChunked.chunked)
            assertEquals(listOf(CborTextString("zz"), CborTextString("a")), topChunked.keys.toList())
            assertEquals("bf627a7a01616102ff", Cbor.encodeToByteArray(topChunked).toHexString())
            assertEquals("bf627a7a01616102ff", topChunked.encodeCbor().toByteArray().toHexString())

            val taggedChunked =
                cborMap(tag = CborTag(CborTag.SELF_DESCRIBED_CBOR), chunked = true) {
                    put(10, "ten")
                    put(1, "one")
                }
            assertTrue(taggedChunked.chunked)
            assertEquals(CborTag(CborTag.SELF_DESCRIBED_CBOR), taggedChunked.tag)
            assertEquals("d9d9f7bf0a6374656e01636f6e65ff", Cbor.encodeToByteArray(taggedChunked).toHexString())

            val definiteDefault =
                cborMap {
                    put("zz", 1)
                    put("a", 2)
                }
            assertFalse(definiteDefault.chunked)
            assertEquals("a2616102627a7a01", Cbor.encodeToByteArray(definiteDefault).toHexString())

            val explicitChunkedFalse =
                cborMap(chunked = false) {
                    put("zz", 1)
                    put("a", 2)
                }
            assertFalse(explicitChunkedFalse.chunked)
            assertEquals("a2616102627a7a01", Cbor.encodeToByteArray(explicitChunkedFalse).toHexString())

            val arrayWithChunkedMap =
                cborArray {
                    addMap(chunked = true) {
                        put("b", 1)
                        put("a", 2)
                    }
                }
            assertEquals("81bf616201616102ff", Cbor.encodeToByteArray(arrayWithChunkedMap).toHexString())

            val nestedPutMaps =
                cborMap(canonical = false) {
                    putMap("str", chunked = true) {
                        put("zz", 1)
                    }
                    putMap(1, chunked = true) {
                        put(2, 3)
                    }
                    putMap(2L, chunked = true) {
                        put(4L, 5L)
                    }
                    putMap(3u, chunked = true) {
                        put(6u, 7u)
                    }
                    putMap(4uL, chunked = true) {
                        put(8uL, 9uL)
                    }
                    putMap(CborInteger(5), chunked = true) {
                        put(10, 11)
                    }
                }
            assertTrue(nestedPutMaps.getMap("str").chunked)
            assertTrue(nestedPutMaps.getMap(1).chunked)
            assertTrue(nestedPutMaps.getMap(2L).chunked)
            assertTrue(nestedPutMaps.getMap(3u).chunked)
            assertTrue(nestedPutMaps.getMap(4uL).chunked)
            assertTrue(nestedPutMaps.getMap(CborInteger(5)).chunked)
            assertEquals("bf627a7a01ff", Cbor.encodeToByteArray(nestedPutMaps.getMap("str")).toHexString())

            assertFailsWith<IllegalArgumentException> {
                cborMap(canonical = true, chunked = true) {
                    put("a", 1)
                }
            }
            assertFailsWith<IllegalArgumentException> {
                cborArray {
                    addMap(canonical = true, chunked = true) {
                        put("a", 1)
                    }
                }
            }
            assertFailsWith<IllegalArgumentException> {
                cborMap {
                    putMap("nested", canonical = true, chunked = true) {
                        put("a", 1)
                    }
                }
            }
            assertFailsWith<IllegalArgumentException> {
                cborMap {
                    putMap(1, canonical = true, chunked = true) {
                        put("a", 1)
                    }
                }
            }
            assertFailsWith<IllegalArgumentException> {
                cborMap {
                    putMap(1u, canonical = true, chunked = true) {
                        put("a", 1)
                    }
                }
            }
            assertFailsWith<IllegalArgumentException> {
                cborMap {
                    putMap(1uL, canonical = true, chunked = true) {
                        put("a", 1)
                    }
                }
            }
        }

    @Test
    fun `Int UInt and ULong keys work across CborMapBuilder and CborMap and keep ULong MAX_VALUE positive`() {
        val singleMaxKeyMap =
            cborMap {
                put(ULong.MAX_VALUE, 1)
            }
        assertEquals("a11bffffffffffffffff01", Cbor.encodeToByteArray(singleMaxKeyMap).toHexString())
        val onlyKey = singleMaxKeyMap.keys.single() as CborInteger
        assertEquals(CborMajorType.POSITIVE_INTEGER, onlyKey.majorType)
        assertEquals(ULong.MAX_VALUE, onlyKey.ulongValueExact())

        val built =
            cborMap {
                // Int key operations
                put(1, CborTextString("item"))
                put(2, true)
                put(3, (-8).toByte())
                put(4, (-200).toShort())
                put(5, -123_456)
                put(6, -9_000_000_000L)
                put(7, 250u.toUByte())
                put(8, 65_000u.toUShort())
                put(9, 4_000_000_000u)
                put(10, ULong.MAX_VALUE)
                put(11, 1.5f)
                put(12, -2.5)
                put(13, BigInteger.ONE.shiftLeft(72))
                put(14, "cose-alg")
                put(15, byteArrayOf(0x0a, 0x0b))
                putNull(16)
                putUndefined(17)
                putArray(18) { add(42) }
                putMap(19) { this[-7] = "es256" }
                this[-1] = "neg-int-key"

                // UInt key operations
                put(101u, CborTextString("uitem"))
                this[102u] = true
                this[103u] = 7.toByte()
                this[104u] = 300.toShort()
                this[105u] = 99_999
                this[106u] = 5_000_000_000L
                this[107u] = 200u.toUByte()
                this[108u] = 50_000u.toUShort()
                this[109u] = UInt.MAX_VALUE
                this[110u] = ULong.MAX_VALUE
                this[111u] = 2.25f
                this[112u] = 4.75
                this[113u] = BigInteger.ONE.shiftLeft(68)
                this[114u] = "uint-str"
                this[115u] = byteArrayOf(0x01, 0x02)
                putNull(116u)
                putUndefined(117u)
                putArray(118u) { add("elem") }
                putMap(119u) { put(1u, "nested-uint") }
                this[UInt.MAX_VALUE] = "uint-max"

                // ULong key operations
                put(201uL, CborTextString("ulitem"))
                this[202uL] = false
                this[203uL] = 9.toByte()
                this[204uL] = 400.toShort()
                this[205uL] = 88_888
                this[206uL] = 7_000_000_000L
                this[207uL] = 210u.toUByte()
                this[208uL] = 55_000u.toUShort()
                this[209uL] = 3_500_000_000u
                this[210uL] = ULong.MAX_VALUE
                this[211uL] = 3.5f
                this[212uL] = 6.5
                this[213uL] = BigInteger.ONE.shiftLeft(70).negate()
                this[214uL] = "ulong-str"
                this[215uL] = byteArrayOf(0x03, 0x04)
                putNull(216uL)
                putUndefined(217uL)
                putArray(218uL) { add(true) }
                putMap(219uL) { put(ULong.MAX_VALUE, "nested-ulong-max") }
                this[ULong.MAX_VALUE] = "ulong-max"
            }

        val decoded = Cbor.decodeFull(Cbor.encodeToByteArray(built)) as CborMap

        // Verify all 16 getter families across Int, UInt, and ULong keys
        assertEquals("item", decoded.getString(1))
        assertTrue(decoded.getBoolean(2))
        assertEquals((-8).toByte(), decoded.getByte(3))
        assertEquals((-200).toShort(), decoded.getShort(4))
        assertEquals(-123_456, decoded.getInt(5))
        assertEquals(-9_000_000_000L, decoded.getLong(6))
        assertEquals(250u.toUByte(), decoded.getUByte(7))
        assertEquals(65_000u.toUShort(), decoded.getUShort(8))
        assertEquals(4_000_000_000u, decoded.getUInt(9))
        assertEquals(ULong.MAX_VALUE, decoded.getULong(10))
        assertEquals(1.5f, decoded.getFloat(11))
        assertEquals(-2.5, decoded.getDouble(12))
        assertEquals(BigInteger.ONE.shiftLeft(72), decoded.getBigInteger(13))
        assertEquals("cose-alg", decoded.getString(14))
        assertContentEquals(byteArrayOf(0x0a, 0x0b), decoded.getBytes(15))
        assertNull(decoded.getStringOrNull(16))
        assertNull(decoded.getIntOrNull(17))
        assertEquals(42, decoded.getArray(18).getInt(0))
        assertEquals("es256", decoded.getMap(19).getString(-7))
        assertEquals("neg-int-key", decoded.getString(-1))
        assertNull(decoded.getBooleanOrNull(9999))

        assertEquals("uitem", decoded.getString(101u))
        assertEquals(true, decoded.getBooleanOrNull(102u))
        assertEquals(7.toByte(), decoded.getByte(103u))
        assertEquals(300.toShort(), decoded.getShort(104u))
        assertEquals(99_999, decoded.getInt(105u))
        assertEquals(5_000_000_000L, decoded.getLong(106u))
        assertEquals(200u.toUByte(), decoded.getUByte(107u))
        assertEquals(50_000u.toUShort(), decoded.getUShort(108u))
        assertEquals(UInt.MAX_VALUE, decoded.getUInt(109u))
        assertEquals(ULong.MAX_VALUE, decoded.getULong(110u))
        assertEquals(2.25f, decoded.getFloat(111u))
        assertEquals(4.75, decoded.getDouble(112u))
        assertEquals(BigInteger.ONE.shiftLeft(68), decoded.getBigInteger(113u))
        assertEquals("uint-str", decoded.getString(114u))
        assertContentEquals(byteArrayOf(0x01, 0x02), decoded.getBytes(115u))
        assertNull(decoded.getBytesOrNull(116u))
        assertNull(decoded.getArrayOrNull(117u))
        assertEquals("elem", decoded.getArrayOrNull(118u)!!.getString(0))
        assertEquals("nested-uint", decoded.getMapOrNull(119u)!!.getString(1u))
        assertEquals("uint-max", decoded.getString(UInt.MAX_VALUE))
        assertFalse(decoded.containsKey((-1).toLong().let { CborInteger(it) }.also { assertTrue(decoded.containsKey(-1)) }.let { 888_888u }))

        assertEquals("ulitem", decoded.getString(201uL))
        assertEquals(false, decoded.getBoolean(202uL))
        assertEquals(9.toByte(), decoded.getByteOrNull(203uL))
        assertEquals(400.toShort(), decoded.getShortOrNull(204uL))
        assertEquals(88_888, decoded.getIntOrNull(205uL))
        assertEquals(7_000_000_000L, decoded.getLongOrNull(206uL))
        assertEquals(210u.toUByte(), decoded.getUByteOrNull(207uL))
        assertEquals(55_000u.toUShort(), decoded.getUShortOrNull(208uL))
        assertEquals(3_500_000_000u, decoded.getUIntOrNull(209uL))
        assertEquals(ULong.MAX_VALUE, decoded.getULongOrNull(210uL))
        assertEquals(3.5f, decoded.getFloatOrNull(211uL))
        assertEquals(6.5, decoded.getDoubleOrNull(212uL))
        assertEquals(BigInteger.ONE.shiftLeft(70).negate(), decoded.getBigIntegerOrNull(213uL))
        assertEquals("ulong-str", decoded.getStringOrNull(214uL))
        assertContentEquals(byteArrayOf(0x03, 0x04), decoded.getBytesOrNull(215uL))
        assertNull(decoded.getMapOrNull(216uL))
        assertNull(decoded.getDoubleOrNull(217uL))
        assertTrue(decoded.getArray(218uL).getBoolean(0))
        assertEquals("nested-ulong-max", decoded.getMap(219uL).getString(ULong.MAX_VALUE))
        assertEquals("ulong-max", decoded.getString(ULong.MAX_VALUE))
        assertFalse(decoded.containsKey(-2L))

        // Direct CborMap mutation, containsKey, get, and remove across Int, UInt, and ULong
        val mutable = CborMap()
        mutable[42] = "forty-two"
        mutable[UInt.MAX_VALUE] = 123
        mutable[ULong.MAX_VALUE] = byteArrayOf(0x7f)
        assertTrue(mutable.containsKey(42))
        assertTrue(mutable.containsKey(UInt.MAX_VALUE))
        assertTrue(mutable.containsKey(ULong.MAX_VALUE))
        assertEquals(CborTextString("forty-two"), mutable[42])
        assertEquals(CborInteger(123), mutable[UInt.MAX_VALUE])
        assertContentEquals(byteArrayOf(0x7f), mutable.getBytes(ULong.MAX_VALUE))
        assertEquals(CborTextString("forty-two"), mutable.remove(42))
        assertEquals(CborInteger(123), mutable.remove(UInt.MAX_VALUE))
        assertNotNull(mutable.remove(ULong.MAX_VALUE))
        assertTrue(mutable.isEmpty())
    }

    @Test
    fun `CborInteger ofUnsigned unsigned key helpers Number lookups and asLooseKeyMap work seamlessly`() {
        val maxUnsigned = CborInteger.ofUnsigned(-1L)
        assertEquals(CborMajorType.POSITIVE_INTEGER, maxUnsigned.majorType)
        assertEquals(ULong.MAX_VALUE, maxUnsigned.ulongValueExact())
        assertNull(maxUnsigned.cachedBigIntegerOrNull())
        assertEquals("1bffffffffffffffff", Cbor.encodeToByteArray(maxUnsigned).toHexString())

        val taggedUnsigned = CborInteger.ofUnsigned(Long.MIN_VALUE, CborTag(55799))
        assertEquals(CborTag(55799), taggedUnsigned.tag)
        assertEquals(1uL shl 63, taggedUnsigned.ulongValueExact())

        val map =
            cborMap {
                putUnsignedKey(-1L, "max-u64")
                putUnsignedKey(Long.MIN_VALUE, 2026)
                put(7, "seven")
                put(-3, "minus-three")
                put(CborBignum.encode(BigInteger.ONE.shiftLeft(80)), "huge-key")
                put("label", "text-key")
            }

        assertTrue(map.containsUnsignedKey(-1L))
        assertTrue(map.containsUnsignedKey(Long.MIN_VALUE))
        assertFalse(map.containsKey(-1L))
        assertEquals(CborTextString("max-u64"), map.getByUnsignedKey(-1L))
        assertEquals(CborInteger(2026), map.getByUnsignedKey(Long.MIN_VALUE))

        // Number key lookups, containsKey, and remove
        val byteSeven: Number = 7.toByte()
        val shortSeven: Number = 7.toShort()
        val intSeven: Number = Integer.valueOf(7)
        val longSeven: Number = java.lang.Long.valueOf(7L)
        val atomicSeven: Number = AtomicInteger(7)
        val atomicMinusThree: Number = AtomicLong(-3L)
        val bigMaxU64: Number = BigInteger("18446744073709551615")
        val bigHuge: Number = BigInteger.ONE.shiftLeft(80)
        val unsupportedDecimal: Number = BigDecimal("7.0")

        for (numKey in listOf(byteSeven, shortSeven, intSeven, longSeven, atomicSeven)) {
            assertTrue(map.containsKey(numKey))
            assertEquals(CborTextString("seven"), map[numKey])
        }
        assertTrue(map.containsKey(atomicMinusThree))
        assertEquals(CborTextString("minus-three"), map[atomicMinusThree])
        assertTrue(map.containsKey(bigMaxU64))
        assertEquals(CborTextString("max-u64"), map[bigMaxU64])
        assertTrue(map.containsKey(bigHuge))
        assertEquals(CborTextString("huge-key"), map[bigHuge])
        assertFalse(map.containsKey(unsupportedDecimal))
        assertNull(map[unsupportedDecimal])
        assertNull(map.remove(unsupportedDecimal))

        // Loose key view resolves String, signed/unsigned integers, BigInteger, and CborDataItem without copying
        val loose: Map<Any, CborDataItem> = map.asLooseKeyMap()
        assertEquals(map.size, loose.size)
        assertEquals(CborTextString("seven"), loose[7])
        assertEquals(CborTextString("seven"), loose[7L])
        assertEquals(CborTextString("seven"), loose[7.toShort()])
        assertEquals(CborTextString("seven"), loose[7.toByte()])
        assertEquals(CborTextString("seven"), loose[7u])
        assertEquals(CborTextString("seven"), loose[7uL])
        assertEquals(CborTextString("max-u64"), loose[ULong.MAX_VALUE])
        assertEquals(CborTextString("max-u64"), loose[BigInteger("18446744073709551615")])
        assertEquals(CborTextString("huge-key"), loose[BigInteger.ONE.shiftLeft(80)])
        assertEquals(CborTextString("text-key"), loose["label"])
        assertTrue(loose.containsKey(ULong.MAX_VALUE))
        assertFalse((loose as Map<*, *>).containsKey(null))
        assertNull((loose as Map<*, *>)[null])

        assertEquals(CborTextString("seven"), map.remove(intSeven))
        assertFalse(loose.containsKey(7))
        assertEquals(CborTextString("max-u64"), map.removeUnsignedKey(-1L))
        assertFalse(map.containsUnsignedKey(-1L))
    }

    @Test
    fun `Tag 2 and Tag 3 bignums work in integer getters and are rejected in getBytes and getBytesOrNull`() {
        val posBignumSmall = CborBignum.encode(BigInteger.valueOf(42), preferBasicInteger = false)
        val negBignumSmall = CborBignum.encode(BigInteger.valueOf(-42), preferBasicInteger = false)
        val posBignumMaxU64 = CborBignum.encode(CborInteger.MAX_VALUE, preferBasicInteger = false)
        val posBignumTooBig = CborBignum.encode(BigInteger.ONE.shiftLeft(64), preferBasicInteger = false)
        val negBignumMinI64 = CborBignum.encode(BigInteger.valueOf(Long.MIN_VALUE), preferBasicInteger = false)
        val negBignumTooSmall = CborBignum.encode(BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.ONE), preferBasicInteger = false)
        val plainBytes = CborByteString(byteArrayOf(0x2a))
        val taggedNull = CborSimpleValue(CborSimpleValueType.NULL, CborTag(99))
        val taggedUndefined = CborSimpleValue(CborSimpleValueType.UNDEFINED, CborTag(99))
        val fastInt = CborInteger(123L)

        val map =
            CborMap.fromEntries(
                listOf(
                    CborTextString("posSmall") to posBignumSmall,
                    CborTextString("negSmall") to negBignumSmall,
                    CborTextString("maxU64") to posBignumMaxU64,
                    CborTextString("tooBig") to posBignumTooBig,
                    CborTextString("minI64") to negBignumMinI64,
                    CborTextString("tooSmall") to negBignumTooSmall,
                    CborTextString("plainBytes") to plainBytes,
                    CborTextString("null") to CborSimpleValue.NULL,
                    CborTextString("undef") to CborSimpleValue.UNDEFINED,
                    CborTextString("taggedNull") to taggedNull,
                    CborTextString("taggedUndef") to taggedUndefined,
                    CborTextString("fastInt") to fastInt,
                ),
            )
        val arr =
            CborArray(
                mutableListOf(
                    posBignumSmall,
                    negBignumSmall,
                    posBignumMaxU64,
                    posBignumTooBig,
                    plainBytes,
                    CborSimpleValue.NULL,
                    CborSimpleValue.UNDEFINED,
                    taggedNull,
                ),
            )

        // Tag 2 and Tag 3 in-range bignums decode across all integer widths
        assertEquals(42.toByte(), map.getByte("posSmall"))
        assertEquals(42.toShort(), map.getShort("posSmall"))
        assertEquals(42, map.getInt("posSmall"))
        assertEquals(42L, map.getLong("posSmall"))
        assertEquals(42u.toUByte(), map.getUByte("posSmall"))
        assertEquals(42u.toUShort(), map.getUShort("posSmall"))
        assertEquals(42u, map.getUInt("posSmall"))
        assertEquals(42uL, map.getULong("posSmall"))
        assertEquals(42, map.getIntOrNull("posSmall"))
        assertEquals((-42).toByte(), map.getByte("negSmall"))
        assertEquals(-42, map.getInt("negSmall"))
        assertEquals(-42L, map.getLongOrNull("negSmall"))
        assertEquals(ULong.MAX_VALUE, map.getULong("maxU64"))
        assertEquals(ULong.MAX_VALUE, map.getULongOrNull("maxU64"))
        assertEquals(Long.MIN_VALUE, map.getLong("minI64"))
        assertEquals(42, arr.getInt(0))
        assertEquals(-42, arr.getIntOrNull(1L))
        assertEquals(ULong.MAX_VALUE, arr.getULong(2))

        // Out-of-range bignums throw CborException in both strict and *OrNull getters
        assertFailsWith<CborException> { map.getUByte("negSmall") }
        assertFailsWith<CborException> { map.getUByteOrNull("negSmall") }
        assertFailsWith<CborException> { map.getLong("maxU64") }
        assertFailsWith<CborException> { map.getLongOrNull("maxU64") }
        assertFailsWith<CborException> { map.getULong("tooBig") }
        assertFailsWith<CborException> { map.getULongOrNull("tooBig") }
        assertFailsWith<CborException> { map.getLong("tooSmall") }
        assertFailsWith<CborException> { map.getLongOrNull("tooSmall") }
        assertFailsWith<CborException> { arr.getULong(3) }
        assertFailsWith<CborException> { arr.getULongOrNull(3L) }

        // Reject Tag 2 and Tag 3 bignums in getBytes and getBytesOrNull while accepting plain CborByteString
        assertContentEquals(byteArrayOf(0x2a), map.getBytes("plainBytes"))
        assertContentEquals(byteArrayOf(0x2a), map.getBytesOrNull("plainBytes"))
        assertContentEquals(byteArrayOf(0x2a), arr.getBytes(4))
        assertContentEquals(byteArrayOf(0x2a), arr.getBytesOrNull(4L))
        assertFailsWith<CborException> { map.getBytes("posSmall") }
        assertFailsWith<CborException> { map.getBytesOrNull("posSmall") }
        assertFailsWith<CborException> { map.getBytes("negSmall") }
        assertFailsWith<CborException> { map.getBytesOrNull("negSmall") }
        assertFailsWith<CborException> { arr.getBytes(0) }
        assertFailsWith<CborException> { arr.getBytesOrNull(1L) }

        // Untagged NULL and UNDEFINED return null in *OrNull; tagged NULL and UNDEFINED throw CborException
        assertNull(map.getIntOrNull("null"))
        assertNull(map.getBytesOrNull("undef"))
        assertNull(arr.getIntOrNull(5))
        assertNull(arr.getBytesOrNull(6L))
        assertFailsWith<CborException> { map.getIntOrNull("taggedNull") }
        assertFailsWith<CborException> { map.getStringOrNull("taggedUndef") }
        assertFailsWith<CborException> { arr.getIntOrNull(7) }

        // Array bounds: Long and Int indices throw CborException on strict OOB and negative *OrNull, null on index >= size
        assertFailsWith<CborException> { arr.getInt(99L) }
        assertFailsWith<CborException> { arr.getInt(-1L) }
        assertFailsWith<CborException> { arr.getIntOrNull(-1L) }
        assertNull(arr.getIntOrNull(99L))

        // Zero BigInteger allocation on 64-bit CborInteger fast path and public *ValueOrNull() helpers
        assertNull(fastInt.cachedBigIntegerOrNull())
        assertEquals(123.toByte(), map.getByte("fastInt"))
        assertEquals(123.toShort(), map.getShort("fastInt"))
        assertEquals(123, map.getInt("fastInt"))
        assertEquals(123L, map.getLong("fastInt"))
        assertEquals(123u.toUByte(), map.getUByte("fastInt"))
        assertEquals(123u.toUShort(), map.getUShort("fastInt"))
        assertEquals(123u, map.getUInt("fastInt"))
        assertEquals(123uL, map.getULong("fastInt"))
        assertNull(fastInt.cachedBigIntegerOrNull())

        assertEquals(123.toByte(), fastInt.byteValueOrNull())
        assertEquals(123.toShort(), fastInt.shortValueOrNull())
        assertEquals(123, fastInt.intValueOrNull())
        assertEquals(123L, fastInt.longValueOrNull())
        assertEquals(123u.toUByte(), fastInt.ubyteValueOrNull())
        assertEquals(123u.toUShort(), fastInt.ushortValueOrNull())
        assertEquals(123u, fastInt.uintValueOrNull())
        assertEquals(123uL, fastInt.ulongValueOrNull())
        assertNull(CborInteger(1000).byteValueOrNull())
        assertNull(CborInteger(-1).ulongValueOrNull())
        assertNull(CborInteger(ULong.MAX_VALUE).longValueOrNull())
    }
}
