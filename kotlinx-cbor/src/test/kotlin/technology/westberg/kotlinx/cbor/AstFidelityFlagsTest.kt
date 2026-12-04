package technology.westberg.kotlinx.cbor

import kotlinx.coroutines.runBlocking
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.io.CborByteArrayOutputPipe
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AstFidelityFlagsTest {
    @Test
    fun `preserveChunkedFraming on CborByteString and CborBignum bypasses canonical unchunking and bignum collapse`(): Unit =
        runBlocking {
            val c0 = ByteArray(64) { (it + 1).toByte() }
            val c1 = byteArrayOf(0x7f)
            val defaultChunked = CborByteString.chunked(c0, c1)
            assertFalse(defaultChunked.preserveChunkedFraming)

            val preservedChunked =
                CborByteString.chunked(
                    listOf(LongByteBuffer.wrap(c0), LongByteBuffer.wrap(c1)),
                    preserveChunkedFraming = true,
                )
            assertTrue(preservedChunked.preserveChunkedFraming)

            val expectedChunkedBytes =
                ByteArray(1 + 2 + 64 + 1 + 1 + 1).also { out ->
                    out[0] = 0x5f.toByte()
                    out[1] = 0x58.toByte()
                    out[2] = 64.toByte()
                    System.arraycopy(c0, 0, out, 3, 64)
                    out[67] = 0x41.toByte()
                    out[68] = 0x7f.toByte()
                    out[69] = 0xff.toByte()
                }

            // Default chunked byte string unchunks under canonical configs
            val collapsedCanonical = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(defaultChunked)
            assertEquals(0x58.toByte(), collapsedCanonical[0])
            assertEquals(65.toByte(), collapsedCanonical[1])

            // Opt-in preserveChunkedFraming keeps exact chunks in sync and streaming canonical encoders
            for (cbor in listOf(Cbor.DEFAULT, Cbor.CORE_DETERMINISTIC, Cbor.LENGTH_FIRST_CANONICAL)) {
                assertContentEquals(expectedChunkedBytes, cbor.encodeToByteArray(preservedChunked))
            }
            for (cfg in listOf(CborEncoderConfig.CORE_DETERMINISTIC, CborEncoderConfig.LENGTH_FIRST_CANONICAL)) {
                val syncPipe = CborByteArrayOutputPipe()
                CborGenerator.create(syncPipe, cfg).use { gen ->
                    gen.writeDataItemBlocking(preservedChunked)
                }
                assertContentEquals(expectedChunkedBytes, syncPipe.toByteArray())

                val suspendPipe = CborByteArrayOutputPipe()
                CborGenerator.create(suspendPipe, cfg).use { gen ->
                    gen.writeDataItem(preservedChunked)
                }
                assertContentEquals(expectedChunkedBytes, suspendPipe.toByteArray())
            }

            // CborBignum.encodeChunked with preserveChunkedFraming bypasses definiteLengthsOnly AND normalizeBignums
            val big70Mag = ByteArray(70) { ((it % 250) + 1).toByte() }
            val big70 = BigInteger(1, big70Mag)
            val bignumPreserved = CborBignum.encodeChunked(big70, maxChunkBytes = 64, preserveChunkedFraming = true)
            assertTrue(bignumPreserved.preserveChunkedFraming)

            val encodedBignumCanonical = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(bignumPreserved)
            assertEquals(0xc2.toByte(), encodedBignumCanonical[0])
            assertEquals(0x5f.toByte(), encodedBignumCanonical[1])
            assertEquals(0xff.toByte(), encodedBignumCanonical.last())

            val smallBignumPreserved = CborBignum.encodeChunked(BigInteger.valueOf(42L), maxChunkBytes = 64, preserveChunkedFraming = true)
            val encodedSmallBignum = Cbor.CORE_DETERMINISTIC.encodeToByteArray(smallBignumPreserved)
            // Retains Tag 2 instead of collapsing to major type 0 integer 42!
            assertContentEquals(byteArrayOf(0xc2.toByte(), 0x41, 42), encodedSmallBignum)
        }

    @Test
    fun `allowDuplicateKeys on CborMap preserves duplicate keys and order when preserveEntryOrder is true`(): Unit =
        runBlocking {
            val entries: List<Pair<CborDataItem, CborDataItem>> =
                listOf(
                    CborInteger(10) to CborInteger(1),
                    CborInteger(2) to CborInteger(2),
                    CborInteger(10) to CborInteger(3),
                )

            val defaultFromEntries = CborMap.fromEntries(entries, canonical = false)
            assertFalse(defaultFromEntries.allowDuplicateKeys)
            assertTrue(defaultFromEntries.preserveEntryOrder)
            assertFailsWith<CborException> {
                Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(defaultFromEntries)
            }

            // Canonical map cannot bypass duplicate rejection even if allowDuplicateKeys = true
            val canonicalDup = CborMap.fromEntries(entries, canonical = true, allowDuplicateKeys = true)
            assertFalse(canonicalDup.preserveEntryOrder)
            assertTrue(canonicalDup.allowDuplicateKeys)
            assertFailsWith<CborException> {
                Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(canonicalDup)
            }

            // Opt-in preserveEntryOrder = true + allowDuplicateKeys = true retains duplicate keys and order
            val fidelityMap = CborMap.fromEntries(entries, canonical = false, allowDuplicateKeys = true)
            assertTrue(fidelityMap.preserveEntryOrder)
            assertTrue(fidelityMap.allowDuplicateKeys)
            val expectedBytes = byteArrayOf(0xa3.toByte(), 0x0a, 0x01, 0x02, 0x02, 0x0a, 0x03)

            for (cbor in listOf(Cbor.DEFAULT, Cbor.CORE_DETERMINISTIC, Cbor.LENGTH_FIRST_CANONICAL)) {
                assertContentEquals(expectedBytes, cbor.encodeToByteArray(fidelityMap))
            }

            // Also works nested inside an outer canonical map and through streaming CborGenerator
            val outerCanonical =
                CborMap(
                    mutableMapOf<CborDataItem, CborDataItem>(
                        CborInteger(100) to fidelityMap,
                        CborInteger(1) to CborArray(mutableListOf<CborDataItem>(CborInteger(7)), chunked = true, preserveIndefiniteFraming = true),
                    ),
                )
            val syncBytes = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(outerCanonical)

            val genPipe = CborByteArrayOutputPipe()
            CborGenerator.create(genPipe, CborEncoderConfig.LENGTH_FIRST_CANONICAL).use { gen ->
                gen.writeDataItemBlocking(outerCanonical)
            }
            assertContentEquals(syncBytes, genPipe.toByteArray())

            val suspendPipe = CborByteArrayOutputPipe()
            CborGenerator.create(suspendPipe, CborEncoderConfig.LENGTH_FIRST_CANONICAL).use { gen ->
                gen.writeDataItem(outerCanonical)
            }
            assertContentEquals(syncBytes, suspendPipe.toByteArray())

            val decodedKeepAll =
                Cbor.decodeFull(
                    syncBytes,
                    CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL),
                ) as CborMap
            val nestedDecoded = decodedKeepAll[CborInteger(100)] as CborMap
            assertEquals(3, nestedDecoded.entryPairs.size)
            assertEquals(entries, nestedDecoded.entryPairs)
        }
}
