package technology.westberg.kotlinx.cbor

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AstFidelityFlagsTest {
    private suspend fun encodeViaPipe(
        item: CborDataItem,
        config: CborEncoderConfig,
    ): ByteArray {
        val pipe = CborBytePipe(64)
        val out = ByteArrayOutputStream()
        kotlinx.coroutines.coroutineScope {
            val writer =
                launch {
                    CborGenerator(pipe, config = config, closePipeOnClose = true).use { gen ->
                        gen.writeDataItem(item)
                    }
                }
            val buf = ByteArray(64)
            while (true) {
                val n = pipe.readAvailable(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            writer.join()
        }
        return out.toByteArray()
    }

    @Test
    fun `preserveChunkedFraming on CborByteString and CborBignum bypasses canonical unchunking and bignum collapse`(): Unit =
        runBlocking {
            val c0 = ByteArray(64) { (it + 1).toByte() }
            val c1 = byteArrayOf(0x7f)
            val defaultChunked =
                CborByteString(
                    chunked = true,
                    chunks = mutableListOf(CborByteString(c0), CborByteString(c1)),
                )
            assertTrue(defaultChunked.chunked)
            assertFalse(defaultChunked.preserveChunkedFraming)

            val preservedChunked =
                CborByteString(
                    chunks = mutableListOf(CborByteString(c0), CborByteString(c1)),
                    preserveChunkedFraming = true,
                )
            assertTrue(preservedChunked.chunked)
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
                val syncBytes =
                    CborGenerator.toByteArray(cfg) {
                        writeDataItemBlocking(preservedChunked)
                    }
                assertContentEquals(expectedChunkedBytes, syncBytes)

                val suspendSyncTarget =
                    CborGenerator(config = cfg).use { gen ->
                        gen.writeDataItem(preservedChunked)
                        gen.toByteArray()
                    }
                assertContentEquals(expectedChunkedBytes, suspendSyncTarget)

                val suspendPipeBytes = encodeViaPipe(preservedChunked, cfg)
                assertContentEquals(expectedChunkedBytes, suspendPipeBytes)
            }

            // CborBignum.encodeChunked with preserveChunkedFraming bypasses definiteLengthsOnly AND normalizeBignums
            val big70Mag = ByteArray(70) { ((it % 250) + 1).toByte() }
            val big70 = BigInteger(1, big70Mag)
            val bignumPreserved = CborBignum.encodeChunked(big70, maxChunkBytes = 64, preserveChunkedFraming = true) as CborByteString
            assertTrue(bignumPreserved.preserveChunkedFraming)

            val encodedBignumCanonical = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(bignumPreserved)
            assertEquals(0xc2.toByte(), encodedBignumCanonical[0])
            assertEquals(0x5f.toByte(), encodedBignumCanonical[1])
            assertEquals(0xff.toByte(), encodedBignumCanonical.last())

            // Even a chunked bignum whose value fits in 64-bit integer range retains its chunked Tag 2 framing when opted in
            val smallBignumPreserved =
                CborBignum.encodeChunked(
                    BigInteger.valueOf(0x0102L),
                    maxChunkBytes = 1,
                    preferBasicInteger = false,
                    preserveChunkedFraming = true,
                )
            val encodedSmallBignum = Cbor.CORE_DETERMINISTIC.encodeToByteArray(smallBignumPreserved)
            assertContentEquals(
                byteArrayOf(0xc2.toByte(), 0x5f, 0x41, 0x01, 0x41, 0x02, 0xff.toByte()),
                encodedSmallBignum,
            )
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

            val defaultFromEntries = CborMap.fromEntries(entries, preserveEntryOrder = true)
            assertFalse(defaultFromEntries.allowDuplicateKeys)
            assertTrue(defaultFromEntries.preserveEntryOrder)
            assertFailsWith<CborException> {
                Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(defaultFromEntries)
            }

            // Canonical map (preserveEntryOrder = false) cannot bypass duplicate rejection even if allowDuplicateKeys = true
            val canonicalDup = CborMap.fromEntries(entries, preserveEntryOrder = false, allowDuplicateKeys = true)
            assertFalse(canonicalDup.preserveEntryOrder)
            assertTrue(canonicalDup.allowDuplicateKeys)
            assertFailsWith<CborException> {
                Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(canonicalDup)
            }

            // Opt-in preserveEntryOrder = true + allowDuplicateKeys = true retains duplicate keys and order
            val fidelityMap = CborMap.fromEntries(entries, preserveEntryOrder = true, allowDuplicateKeys = true)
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

            val genBytes =
                CborGenerator.toByteArray(CborEncoderConfig.LENGTH_FIRST_CANONICAL) {
                    writeDataItemBlocking(outerCanonical)
                }
            assertContentEquals(syncBytes, genBytes)

            val suspendPipeBytes = encodeViaPipe(outerCanonical, CborEncoderConfig.LENGTH_FIRST_CANONICAL)
            assertContentEquals(syncBytes, suspendPipeBytes)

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
