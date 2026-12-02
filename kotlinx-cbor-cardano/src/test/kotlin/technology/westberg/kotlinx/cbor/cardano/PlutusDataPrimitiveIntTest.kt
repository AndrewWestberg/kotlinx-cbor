package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.CborBytePipe
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborTag
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.lang.reflect.Field
import java.math.BigInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlutusDataPrimitiveIntTest {
    private val cachedValueField: Field =
        PlutusData.Int::class.java.getDeclaredField("cachedValue").apply {
            isAccessible = true
        }

    private fun isBigIntegerMaterialized(item: PlutusData.Int): Boolean = cachedValueField.get(item) != null

    private val boundaryBigIntegers: List<BigInteger> =
        listOf(
            BigInteger.ZERO,
            BigInteger.ONE,
            BigInteger.valueOf(-1L),
            BigInteger.valueOf(23L),
            BigInteger.valueOf(24L),
            BigInteger.valueOf(-24L),
            BigInteger.valueOf(255L),
            BigInteger.valueOf(256L),
            BigInteger.valueOf(-256L),
            BigInteger.valueOf(-257L),
            BigInteger.valueOf(65535L),
            BigInteger.valueOf(65536L),
            BigInteger.valueOf(-65536L),
            BigInteger.valueOf(-65537L),
            BigInteger.valueOf(Int.MAX_VALUE.toLong()),
            BigInteger.valueOf(Int.MAX_VALUE.toLong() + 1L),
            BigInteger.valueOf(Int.MIN_VALUE.toLong()),
            BigInteger.valueOf(Int.MIN_VALUE.toLong() - 1L),
            BigInteger.valueOf(0xffff_ffffL),
            BigInteger.valueOf(0x1_0000_0000L),
            BigInteger.valueOf(-0x1_0000_0000L),
            BigInteger.valueOf(-0x1_0000_0001L),
            BigInteger.valueOf(Long.MAX_VALUE - 1L),
            BigInteger.valueOf(Long.MAX_VALUE),
            BigInteger.ONE.shiftLeft(63), // 2^63 (unsigned 64-bit, > Long.MAX_VALUE)
            BigInteger.ONE.shiftLeft(63).add(BigInteger.ONE),
            BigInteger.ONE.shiftLeft(64).subtract(BigInteger.TWO),
            BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE), // 2^64 - 1 (ULong.MAX_VALUE)
            BigInteger.valueOf(Long.MIN_VALUE + 1L),
            BigInteger.valueOf(Long.MIN_VALUE), // -2^63
            BigInteger.ONE.shiftLeft(63).negate().subtract(BigInteger.ONE), // -2^63 - 1
            BigInteger.ONE.shiftLeft(64).negate().add(BigInteger.ONE), // -2^64 + 1
            BigInteger.ONE.shiftLeft(64).negate(), // -2^64
            BigInteger.ONE.shiftLeft(64), // 2^64 (first positive bignum)
            BigInteger.ONE.shiftLeft(64).add(BigInteger.ONE),
            BigInteger.ONE.shiftLeft(64).negate().subtract(BigInteger.ONE), // -2^64 - 1 (first negative bignum)
            BigInteger.ONE.shiftLeft(128).add(BigInteger.valueOf(12345L)),
            BigInteger.ONE.shiftLeft(128).negate().subtract(BigInteger.valueOf(67890L)),
            BigInteger.ONE.shiftLeft(600).subtract(BigInteger.ONE), // > 64 bytes -> chunked bounded_bytes bignum
            BigInteger.ONE.shiftLeft(600).negate(), // > 64 bytes negative chunked bignum
        )

    @Test
    fun `64-bit PlutusData Int avoids BigInteger materialization across decode encode JSON DataItem and equality`() {
        runBlocking {
            val maxU64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)
            val minN64 = BigInteger.ONE.shiftLeft(64).negate()

            for (bi in boundaryBigIntegers) {
                val fitsIn64 = bi >= minN64 && bi <= maxU64
                val fromBig = PlutusData.Int(bi)
                val encodedFromBig = fromBig.encodeToByteArray()

                // 1. Synchronous decode keeps valueOrNull == null for all 64-bit integers
                val decodedSync = PlutusData.decode(encodedFromBig) as PlutusData.Int
                if (fitsIn64) {
                    assertFalse(
                        isBigIntegerMaterialized(decodedSync),
                        "Expected decodedSync for $bi to stay primitive without BigInteger allocation",
                    )
                }

                // 2. Suspend decode keeps valueOrNull == null for all 64-bit integers
                val pipeIn = CborBytePipe()
                pipeIn.write(encodedFromBig)
                pipeIn.close()
                val decodedSuspend = PlutusData.readFrom(CborParser(pipeIn)) as PlutusData.Int
                if (fitsIn64) {
                    assertFalse(
                        isBigIntegerMaterialized(decodedSuspend),
                        "Expected decodedSuspend for $bi to stay primitive without BigInteger allocation",
                    )
                }

                // 3. JSON round-trip keeps valueOrNull == null for all 64-bit integers
                val jsonCompact = decodedSync.toJson(pretty = false)
                val jsonPretty = decodedSync.toJson(pretty = true)
                assertEquals("{\"int\":$bi}", jsonCompact)
                assertTrue(jsonPretty.contains("\"int\": $bi"))
                val decodedJson = PlutusData.fromJson(jsonCompact) as PlutusData.Int
                if (fitsIn64) {
                    assertFalse(isBigIntegerMaterialized(decodedSync), "toJson should not materialize BigInteger for $bi")
                    assertFalse(isBigIntegerMaterialized(decodedJson), "fromJson should not materialize BigInteger for $bi")
                }

                // 4. DataItem round-trip keeps valueOrNull == null for all 64-bit integers
                val dataItem = decodedSync.toDataItem()
                val fromDataItem = PlutusData.fromDataItem(dataItem) as PlutusData.Int
                if (fitsIn64) {
                    assertFalse(isBigIntegerMaterialized(decodedSync), "toDataItem should not materialize BigInteger for $bi")
                    assertFalse(isBigIntegerMaterialized(fromDataItem), "fromDataItem should not materialize BigInteger for $bi")
                }

                // 5. equals, hashCode, toString, encodeToByteArray, and suspend writeTo all preserve primitive state
                assertEquals("PlutusData.Int(value=$bi)", decodedSync.toString())
                assertEquals(bi.hashCode(), decodedSync.hashCode(), "hashCode mismatch for $bi")
                assertEquals(fromBig.hashCode(), decodedSync.hashCode(), "PlutusData.Int hashCode mismatch for $bi")
                assertEquals(fromBig, decodedSync)
                assertEquals(decodedSync, fromBig)
                assertEquals(decodedSync, decodedSuspend)
                assertEquals(decodedSync, decodedJson)
                assertEquals(decodedSync, fromDataItem)

                val reencodedSync = decodedSync.encodeToByteArray()
                assertContentEquals(encodedFromBig, reencodedSync)

                val pipeOut = CborBytePipe()
                val reencodedSuspend =
                    coroutineScope {
                        val writer =
                            async {
                                CborGenerator(pipe = pipeOut, closePipeOnClose = true).use { gen ->
                                    decodedSync.writeTo(gen)
                                }
                            }
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        while (true) {
                            val n = pipeOut.readAvailable(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                        writer.await()
                        out.toByteArray()
                    }
                assertContentEquals(encodedFromBig, reencodedSuspend)

                if (fitsIn64) {
                    assertFalse(
                        isBigIntegerMaterialized(decodedSync),
                        "Operations before .value access must not materialize BigInteger for $bi",
                    )
                }

                // 6. Lazy .value materialization yields exact BigInteger and preserves equality/hashCode
                assertEquals(bi, decodedSync.value)
                assertTrue(isBigIntegerMaterialized(decodedSync))
                assertEquals(decodedJson, decodedSync)
                assertEquals(decodedSync, decodedJson)
                assertEquals(decodedJson.hashCode(), decodedSync.hashCode())
            }
        }
    }

    @Test
    fun `Long constructor and compareTo match BigInteger ordering across all sign and width combinations`() {
        val longSamples =
            listOf(
                Long.MIN_VALUE,
                Long.MIN_VALUE + 1L,
                -0x1_0000_0001L,
                -0x1_0000_0000L,
                Int.MIN_VALUE.toLong() - 1L,
                Int.MIN_VALUE.toLong(),
                -256L,
                -24L,
                -1L,
                0L,
                1L,
                23L,
                24L,
                255L,
                Int.MAX_VALUE.toLong(),
                Int.MAX_VALUE.toLong() + 1L,
                0xffff_ffffL,
                0x1_0000_0000L,
                Long.MAX_VALUE - 1L,
                Long.MAX_VALUE,
            )

        for (lv in longSamples) {
            val pLong = PlutusData.Int(lv)
            assertFalse(isBigIntegerMaterialized(pLong))
            val pBig = PlutusData.Int(BigInteger.valueOf(lv))
            assertEquals(pBig, pLong)
            assertEquals(pBig.hashCode(), pLong.hashCode())
            assertContentEquals(pBig.encodeToByteArray(), pLong.encodeToByteArray())
            assertFalse(isBigIntegerMaterialized(pLong))
        }

        // Pairwise compareTo across unmaterialized primitive and bignum instances
        val unmaterializedItems =
            boundaryBigIntegers.map { bi ->
                PlutusData.decode(PlutusData.Int(bi).encodeToByteArray()) as PlutusData.Int
            }
        for (i in boundaryBigIntegers.indices) {
            for (j in boundaryBigIntegers.indices) {
                val expectedSign = boundaryBigIntegers[i].compareTo(boundaryBigIntegers[j]).coerceIn(-1, 1)
                val actualSign = unmaterializedItems[i].compareTo(unmaterializedItems[j]).coerceIn(-1, 1)
                assertEquals(
                    expectedSign,
                    actualSign,
                    "compareTo mismatch between ${boundaryBigIntegers[i]} and ${boundaryBigIntegers[j]}",
                )
            }
        }
    }

    @Test
    fun `non-minimal bignums JSON edge cases and duplicate map keys round-trip without primitive corruption`() {
        // Empty Tag 2 -> 0, Empty Tag 3 -> -1, padded 9-byte Tag 2 -> 2^64 - 1
        val zeroFromTag2 =
            PlutusData.fromDataItem(
                CborByteString(byteArrayOf(), tag = CborTag(2uL)),
            ) as PlutusData.Int
        assertFalse(isBigIntegerMaterialized(zeroFromTag2))
        assertEquals(PlutusData.Int(0L), zeroFromTag2)

        val minusOneFromTag3 =
            PlutusData.fromDataItem(
                CborByteString(byteArrayOf(), tag = CborTag(3uL)),
            ) as PlutusData.Int
        assertFalse(isBigIntegerMaterialized(minusOneFromTag3))
        assertEquals(PlutusData.Int(-1L), minusOneFromTag3)

        val paddedMaxU64Bytes = byteArrayOf(0, -1, -1, -1, -1, -1, -1, -1, -1)
        val maxU64FromCbor =
            PlutusData.decode(
                byteArrayOf(0xc2.toByte(), 0x49.toByte()) + paddedMaxU64Bytes,
            ) as PlutusData.Int
        assertFalse(isBigIntegerMaterialized(maxU64FromCbor))
        assertEquals(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE), maxU64FromCbor.value)

        // JSON "-0" normalizes to 0 without BigInteger allocation; malformed ints fail cleanly
        val negZeroJson = PlutusData.fromJson("{\"int\": -0}") as PlutusData.Int
        assertFalse(isBigIntegerMaterialized(negZeroJson))
        assertEquals(PlutusData.Int(0L), negZeroJson)

        assertFailsWith<CborException> { PlutusData.fromJson("{\"int\": }") }
        assertFailsWith<CborException> { PlutusData.fromJson("{\"int\": -}") }
        assertFailsWith<CborException> { PlutusData.fromJson("{\"int\": 12a3}") }

        // Duplicate 64-bit integer keys in PlutusData.Map preserve wire order via entries
        val dupMap =
            PlutusData.Map(
                listOf(
                    PlutusData.Int(1L) to PlutusData.Int(100L),
                    PlutusData.Int(1L) to PlutusData.Int(200L),
                    PlutusData.Int(Long.MIN_VALUE) to PlutusData.Int(Long.MAX_VALUE),
                ),
            )
        val encodedDup = dupMap.encodeToByteArray()
        val decodedDup = PlutusData.decode(encodedDup) as PlutusData.Map
        assertEquals(3, decodedDup.entries.size)
        assertEquals(PlutusData.Int(100L), decodedDup.entries[0].second)
        assertEquals(PlutusData.Int(200L), decodedDup.entries[1].second)
        val lookup = decodedDup.toMap()
        assertNotNull(lookup[PlutusData.Int(Long.MIN_VALUE)])
        assertNull(lookup[PlutusData.Int(999L)])
    }
}
