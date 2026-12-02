package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.isRawSliceLocked
import technology.westberg.kotlinx.cbor.model.lockRawSlice
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AstFidelityControlsTest {
    private fun encodeAllWays(
        item: CborDataItem,
        config: CborEncoderConfig,
    ): List<String> {
        val viaCborBytes = Cbor.encodeToByteArray(item, config).toHexString()

        val outStream = ByteArrayOutputStream()
        CborGenerator.toOutputStream(outStream, config).use { gen ->
            gen.writeDataItemBlocking(item)
        }
        val viaOutputStream = outStream.toByteArray().toHexString()

        val targetBuf = LongByteBuffer.allocate(4096)
        Cbor.encode(item, config, targetBuf)
        val viaBuffer = targetBuf.toByteArray().toHexString()

        val syncGen = CborGenerator(config)
        syncGen.writeDataItemBlocking(item)
        syncGen.close()
        val viaSyncGen = syncGen.toByteArray().toHexString()

        val viaAsyncGen =
            runBlocking {
                val pipe = CborBytePipe()
                val writer =
                    launch {
                        val gen = CborGenerator(pipe, config, closePipeOnClose = true)
                        gen.writeDataItem(item)
                        gen.close()
                    }
                val collected = ByteArrayOutputStream()
                pipe.asByteBufferFlow().collect { chunk ->
                    val bytes = chunk.toByteArray()
                    collected.write(bytes)
                }
                writer.join()
                collected.toByteArray().toHexString()
            }

        return listOf(viaCborBytes, viaOutputStream, viaBuffer, viaSyncGen, viaAsyncGen)
    }

    @Test
    fun `locked raw slices emit verbatim across non-retaining and canonical configs until mutated`() {
        val inMemory = CborInteger(5)
        assertFalse(inMemory.isRawSliceLocked)
        inMemory.lockRawSlice()
        assertFalse(inMemory.isRawSliceLocked)
        assertFalse(Cbor.isRawSliceLocked(inMemory))

        // Non-canonical wire payload: Tag 242 wrapping indefinite array [overlong 1 (1801), overlong bignum 2 (c24102), -0.0 (f98000), unsorted map {"bb": 1, "a": 2}]
        val nonCanonicalWireHex = "d8f29f1801c24102f98000a262626201616102ff"
        val parsed = Cbor.decodeFull(nonCanonicalWireHex.hexToByteArray())
        assertFalse(parsed.isRawSliceLocked)
        Cbor.lockRawSlice(parsed)
        assertTrue(parsed.isRawSliceLocked)
        assertTrue(Cbor.isRawSliceLocked(parsed))

        val configs =
            listOf(
                CborEncoderConfig(retainParsedSlices = false),
                CborEncoderConfig.CORE_DETERMINISTIC,
                CborEncoderConfig.LENGTH_FIRST_CANONICAL,
            )

        for (cfg in configs) {
            for (actualHex in encodeAllWays(parsed, cfg)) {
                assertEquals(nonCanonicalWireHex, actualHex, "Expected verbatim slice under $cfg")
            }
        }

        // Embed locked item inside a canonical parent map alongside an unlocked unsorted map & non-preferred integer
        val unlockedSiblingHex = "a2627a7a1805616101" // {"zz": 5_0, "a": 1} -> canonical length-first: a2 6161 01 627a7a 05
        val unlockedSibling = Cbor.decodeFull(unlockedSiblingHex.hexToByteArray())
        val parentMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborTextString("raw") to parsed,
                    CborTextString("norm") to unlockedSibling,
                ),
            )
        // Length-first canonical order of keys: "raw" (63726177, len 4) comes BEFORE "norm" (646e6f726d, len 5)
        val expectedParentHex = "a2" + "63726177" + nonCanonicalWireHex + "646e6f726d" + "a2616101627a7a05"
        for (actualHex in encodeAllWays(parentMap, CborEncoderConfig.LENGTH_FIRST_CANONICAL)) {
            assertEquals(expectedParentHex, actualHex)
        }

        // copyWithTag creates a new tag without wire slice -> not locked
        val retagged = (parsed as CborArray).copyWithTag(CborTag(99L))
        assertFalse(retagged.isRawSliceLocked)

        // Mutating a nested map inside `parsed` invalidates and unlocks `parsed`
        val nestedMap = parsed[3] as CborMap
        nestedMap[CborTextString("c")] = CborInteger(3)
        assertFalse(parsed.isRawSliceLocked)
        assertFalse(Cbor.isRawSliceLocked(parsed))

        // Subsequent canonical encoding normalizes the mutated tree:
        // LENGTH_FIRST_CANONICAL keeps -0.0 in non-key value position (f98000), while CORE_DETERMINISTIC normalizes -0.0 -> +0.0 (f90000)
        for (actualHex in encodeAllWays(parsed, CborEncoderConfig.LENGTH_FIRST_CANONICAL)) {
            assertEquals("d8f2840102f98000a361610261630362626201", actualHex)
        }
        for (actualHex in encodeAllWays(parsed, CborEncoderConfig.CORE_DETERMINISTIC.copy(canonicalizeNegativeZero = true))) {
            assertEquals("d8f2840102f90000a361610261630362626201", actualHex)
        }
    }

    @Test
    fun `locked raw slice works as canonical map key and unlocks on direct container mutation`() {
        val overlongKey1 = Cbor.decodeFull("1802".hexToByteArray()).lockRawSlice() // 2 encoded as 2-byte 0x18 0x02
        val canonicalKey2 = CborInteger(100) // 0x18 0x64
        val map =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    canonicalKey2 to CborInteger(1),
                    overlongKey1 to CborInteger(2),
                ),
            )
        // Both keys have 2 encoded bytes (1802 vs 1864); 1802 sorts before 1864 and retains 1802!
        val expectedHex = "a2180202186401"
        for (actualHex in encodeAllWays(map, CborEncoderConfig.LENGTH_FIRST_CANONICAL)) {
            assertEquals(expectedHex, actualHex)
        }

        // Direct container mutation on a locked CborMap clears lock
        val parsedMap = Cbor.decodeFull("bf616201616102ff".hexToByteArray()) as CborMap
        parsedMap.lockRawSlice()
        assertTrue(parsedMap.isRawSliceLocked)
        parsedMap[CborTextString("c")] = CborInteger(3)
        assertFalse(parsedMap.isRawSliceLocked)
        assertEquals("a3616102616201616303", Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(parsedMap).toHexString())
    }

    @Test
    fun `CborMap preserveEntryOrder keeps outer order while canonicalizing nested maps and rejecting duplicate canonical keys`() {
        val nestedUnsorted =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborTextString("zz") to Cbor.decodeFull("1807".hexToByteArray()),
                    CborTextString("a") to CborInteger(1),
                ),
            )
        val orderedOuter =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborTextString("longerKey") to nestedUnsorted,
                    CborTextString("k") to CborBignum.encode(BigInteger.valueOf(5)), // Tag 2 bignum -> normalized to 05
                ),
                preserveEntryOrder = true,
            )
        assertTrue(orderedOuter.preserveEntryOrder)

        // Outer map keeps "longerKey" BEFORE "k", while nestedUnsorted sorts "a" before "zz" and narrows 1807 -> 07, and bignum(5) -> 05
        val expectedHex =
            "a2" +
                "696c6f6e6765724b6579" + "a2616101627a7a07" +
                "616b" + "05"

        for (cfg in listOf(CborEncoderConfig.CORE_DETERMINISTIC, CborEncoderConfig.LENGTH_FIRST_CANONICAL)) {
            for (actualHex in encodeAllWays(orderedOuter, cfg)) {
                assertEquals(expectedHex, actualHex, "Mismatch for $cfg")
            }
        }

        // copyWithTag preserves preserveEntryOrder
        val taggedCopy = orderedOuter.copyWithTag(CborTag(259L))
        assertTrue(taggedCopy.preserveEntryOrder)
        assertEquals("d90103$expectedHex", Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(taggedCopy).toHexString())

        // Duplicate canonical keys after normalization (integer 1 vs Tag 2 bignum 0x01, or -0.0 vs +0.0) are rejected
        val collidingBignumMap =
            CborMap.fromEntries(
                listOf(
                    CborInteger(1) to CborInteger(10),
                    CborByteString(byteArrayOf(1), tag = CborTag(2L)) to CborInteger(20),
                ),
                preserveEntryOrder = true,
            )
        assertTrue(collidingBignumMap.preserveEntryOrder)
        assertFailsWith<CborException> {
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(collidingBignumMap)
        }
        val gen = CborGenerator(CborEncoderConfig.LENGTH_FIRST_CANONICAL)
        assertFailsWith<CborException> {
            gen.writeDataItemBlocking(collidingBignumMap)
        }

        val collidingZeroMap =
            CborMap.fromEntries(
                listOf(
                    CborFloat(-0.0, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT) to CborInteger(1),
                    CborFloat(0.0, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT) to CborInteger(2),
                ),
                preserveEntryOrder = true,
            )
        assertFailsWith<CborException> {
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(collidingZeroMap)
        }
    }

    @Test
    fun `CborArray preserveIndefiniteFraming keeps 0x9f framing under canonical and definite-only configs while canonicalizing children`() {
        val innerRegularIndefinite =
            CborArray(
                mutableListOf<CborDataItem>(
                    Cbor.decodeFull("1803".hexToByteArray()),
                    CborInteger(4),
                ),
                chunked = true,
                preserveIndefiniteFraming = false,
            )
        val innerUnsortedMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborTextString("bb") to CborInteger(2),
                    CborTextString("a") to CborInteger(1),
                ),
            )
        val framedSetArray =
            CborArray(
                mutableListOf<CborDataItem>(innerRegularIndefinite, innerUnsortedMap),
                tag = CborTag(258L),
                preserveIndefiniteFraming = true,
            )
        assertTrue(framedSetArray.chunked)
        assertTrue(framedSetArray.preserveIndefiniteFraming)

        // Under definiteLengthsOnly (canonicalMode = NONE), outer array keeps 0x9f...0xff while innerRegularIndefinite becomes definite 820304
        for (actualHex in encodeAllWays(framedSetArray, CborEncoderConfig(definiteLengthsOnly = true, retainParsedSlices = false))) {
            assertEquals("d901029f820304a262626202616101ff", actualHex)
        }

        // Under canonical configs, outer array keeps Tag 258 + 0x9f...0xff, innerRegularIndefinite becomes 820304, and innerUnsortedMap sorts to a261610162626202
        val expectedCanonicalHex = "d901029f820304a261610162626202ff"
        for (cfg in listOf(CborEncoderConfig.CORE_DETERMINISTIC, CborEncoderConfig.LENGTH_FIRST_CANONICAL)) {
            for (actualHex in encodeAllWays(framedSetArray, cfg)) {
                assertEquals(expectedCanonicalHex, actualHex, "Mismatch for $cfg")
            }
        }

        // Streaming flow with preserveIndefiniteFraming = true also emits 0x9f ... 0xff under canonical config
        val streamingFramed =
            CborArray(
                chunked = true,
                chunkWriterFlow = flowOf(Cbor.decodeFull("1809".hexToByteArray()), CborInteger(10)),
                preserveIndefiniteFraming = true,
            )
        val pipeBytes =
            runBlocking {
                val pipe = CborBytePipe()
                val writer =
                    launch {
                        val gen = CborGenerator(pipe, CborEncoderConfig.LENGTH_FIRST_CANONICAL, closePipeOnClose = true)
                        gen.writeDataItem(streamingFramed)
                        gen.close()
                    }
                val out = ByteArrayOutputStream()
                pipe.asByteBufferFlow().collect { chunk ->
                    out.write(chunk.toByteArray())
                }
                writer.join()
                out.toByteArray().toHexString()
            }
        assertEquals("9f090aff", pipeBytes)
    }

    @Test
    fun `CborByteString normalizes non-zero position and custom limit on LongByteBuffer without mutating caller cursor`(): Unit =
        runBlocking {
            val backing = byteArrayOf(0xaa.toByte(), 0xbb.toByte(), 0x10, 0x20, 0x30, 0xcc.toByte(), 0xdd.toByte())
            val shifted = LongByteBuffer.wrap(backing)
            shifted.position(2L)
            shifted.limit(5L)

            val byteStr = CborByteString(shifted)
            // Caller cursor is untouched
            assertEquals(2L, shifted.position)
            assertEquals(5L, shifted.limit)

            // Subsequent caller cursor changes do not affect CborByteString
            shifted.position(0L)
            shifted.limit(backing.size.toLong())

            assertEquals(3L, byteStr.byteLength)
            assertEquals(4uL, byteStr.encodedSize())
            assertEquals("h'102030'", byteStr.toDiagnosticString())
            assertContentEquals(byteArrayOf(0x10, 0x20, 0x30), byteStr.longByteBuffer.toByteArray())
            assertContentEquals(byteArrayOf(0x10, 0x20, 0x30), byteStr.toByteArray())
            assertContentEquals(byteArrayOf(0x10, 0x20, 0x30), byteStr.toLongByteBuffer().toByteArray())
            assertEquals("43102030", byteStr.encodeCbor().toByteArray().toHexString())

            for (actualHex in encodeAllWays(byteStr, CborEncoderConfig.CORE_DETERMINISTIC)) {
                assertEquals("43102030", actualHex)
            }

            val directEquivalent = CborByteString(byteArrayOf(0x10, 0x20, 0x30))
            assertEquals(directEquivalent, byteStr)
            assertEquals(directEquivalent.hashCode(), byteStr.hashCode())
        }
}
