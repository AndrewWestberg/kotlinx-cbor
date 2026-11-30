package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborEmbedded
import kotlinx.cbor.model.CborFloat
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborMap
import kotlinx.cbor.model.CborOtherType
import kotlinx.cbor.model.CborSimpleValue
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.CborTextString
import kotlinx.cbor.model.lockRawSlice
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.lang.foreign.Arena
import java.util.IdentityHashMap
import kotlin.system.measureNanoTime
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalStdlibApi::class)
class DirectSegmentEncodingTest {
    private fun LongByteBuffer.byteAt(index: Long): Byte {
        val saved = position
        position = index
        val b = get()
        position = saved
        return b
    }

    @Test
    fun `encodeToByteArray rejects payloads exceeding Int MAX_VALUE before allocation`() {
        val chunkSize = 64 * 1024 * 1024 // 64 MiB
        val sharedBytes = ByteArray(chunkSize)
        sharedBytes[0] = 0x11
        sharedBytes[chunkSize - 1] = 0x77
        val sharedChunk = CborByteString(sharedBytes)

        // 34 * 64 MiB = 2,176 MiB (2,281,701,376 payload bytes > Int.MAX_VALUE)
        val elements = MutableList<CborDataItem>(34) { sharedChunk }
        val oversizedArray = CborArray(elements)

        val exDefault =
            assertFailsWith<CborException> {
                Cbor.DEFAULT.encodeToByteArray(oversizedArray)
            }
        assertTrue(exDefault.message!!.contains("exceeds JVM ByteArray limit"))

        val exDeterministic =
            assertFailsWith<CborException> {
                Cbor.CORE_DETERMINISTIC.encodeToByteArray(oversizedArray)
            }
        assertTrue(exDeterministic.message!!.contains("exceeds JVM ByteArray limit"))
    }

    @Test
    fun `encode serializes payloads larger than Int MAX_VALUE into preallocated and auto LongByteBuffers`() {
        val chunkSize = 64 * 1024 * 1024 // 64 MiB
        val sharedBytes = ByteArray(chunkSize)
        sharedBytes[0] = 0x2A
        sharedBytes[chunkSize - 1] = 0x5D
        val sharedChunk = CborByteString(sharedBytes)

        val chunkCount = 34
        val oversizedArray = CborArray(MutableList<CborDataItem>(chunkCount) { sharedChunk })
        // Array header: 0x98 0x22 (2 bytes)
        // Each chunk: 0x5a + 4-byte length (5 bytes) + 64 MiB payload
        val expectedWireLen = 2L + chunkCount.toLong() * (5L + chunkSize.toLong())
        assertTrue(expectedWireLen > Int.MAX_VALUE.toLong())

        // 1. Preallocated LongByteBuffer with non-zero initial offset
        val prefixOffset = 7L
        Arena.ofConfined().use { arena ->
            val seg = arena.allocate(prefixOffset + expectedWireLen + 5L)
            val buf = seg.asLongByteBuffer()
            for (i in 0 until prefixOffset.toInt()) {
                buf.put((0xA0 + i).toByte())
            }
            assertEquals(prefixOffset, buf.position)

            val flipped = Cbor.DEFAULT.encode(oversizedArray, buf)
            assertEquals(0L, flipped.position)
            assertEquals(prefixOffset + expectedWireLen, flipped.limit)

            // Prefix bytes preserved untouched
            for (i in 0 until prefixOffset.toInt()) {
                assertEquals((0xA0 + i).toByte(), flipped.byteAt(i.toLong()))
            }
            // Array(34) header = 0x98 0x22
            assertEquals(0x98.toByte(), flipped.byteAt(prefixOffset))
            assertEquals(0x22.toByte(), flipped.byteAt(prefixOffset + 1L))
            // First chunk header: 0x5a 0x04000000 + first payload byte 0x2A
            assertEquals(0x5a.toByte(), flipped.byteAt(prefixOffset + 2L))
            assertEquals(0x04.toByte(), flipped.byteAt(prefixOffset + 3L))
            assertEquals(0x2A.toByte(), flipped.byteAt(prefixOffset + 7L))
            // Last byte beyond 2 GiB boundary
            assertEquals(0x5D.toByte(), flipped.byteAt(prefixOffset + expectedWireLen - 1L))
        }

        // 2. Auto-allocated off-heap LongByteBuffer when buffer == null
        val nonNullAuto = Cbor.DEFAULT.encode(oversizedArray, null)
        assertEquals(0L, nonNullAuto.position)
        assertEquals(expectedWireLen, nonNullAuto.limit)
        assertEquals(0x98.toByte(), nonNullAuto.byteAt(0L))
        assertEquals(0x22.toByte(), nonNullAuto.byteAt(1L))
        assertEquals(0x2A.toByte(), nonNullAuto.byteAt(7L))
        assertEquals(0x5D.toByte(), nonNullAuto.byteAt(expectedWireLen - 1L))
    }

    @Test
    fun `encode into supplied LongByteBuffer flips cursor and rejects insufficient remaining space`() {
        val item =
            CborMap(
                linkedMapOf(
                    CborTextString("hello") to CborInteger(42),
                    CborTextString("emoji") to CborTextString("🚀✨"),
                ),
            )
        val expected = Cbor.CORE_DETERMINISTIC.encodeToByteArray(item)

        val backing = ByteArray(expected.size + 16)
        backing[0] = 0x7E
        backing[1] = 0x7F
        val target = LongByteBuffer.wrap(backing)
        target.position = 2L

        val encoded = Cbor.CORE_DETERMINISTIC.encode(item, target)
        assertEquals(0L, encoded.position)
        assertEquals(2L + expected.size.toLong(), encoded.limit)
        assertEquals(0x7E.toByte(), backing[0])
        assertEquals(0x7F.toByte(), backing[1])
        assertContentEquals(expected, backing.copyOfRange(2, 2 + expected.size))

        val tooSmall = LongByteBuffer.allocate((expected.size - 1).toLong())
        assertFailsWith<CborException> {
            Cbor.CORE_DETERMINISTIC.encode(item, tooSmall)
        }
    }

    @Test
    fun `canonicalizeNegativeZero with retainParsedSlices scales linearly on 20000-deep decoded tree`() {
        val depth = 20_000
        // 20,000 nested 1-element arrays wrapping IEEE 754 half-precision -0.0 (f98000)
        val wire = ByteArray(depth + 3) { if (it < depth) 0x81.toByte() else 0 }
        wire[depth] = 0xf9.toByte()
        wire[depth + 1] = 0x80.toByte()
        wire[depth + 2] = 0x00.toByte()

        val decoded = Cbor.decodeFull(wire, CborDecoderConfig(maxNestingDepth = 25_000))
        val config =
            CborEncoderConfig(
                retainParsedSlices = true,
                canonicalizeNegativeZero = true,
            )
        val cbor = Cbor(encoderConfig = config)

        var outBytes: ByteArray? = null
        val elapsedDirectNs =
            measureNanoTime {
                outBytes = cbor.encodeToByteArray(decoded)
            }
        val directResult = requireNotNull(outBytes)
        assertEquals(depth + 3, directResult.size)
        for (i in 0 until depth) {
            assertEquals(0x81.toByte(), directResult[i])
        }
        assertEquals(0xf9.toByte(), directResult[depth])
        assertEquals(0x00.toByte(), directResult[depth + 1])
        assertEquals(0x00.toByte(), directResult[depth + 2])
        assertTrue(
            elapsedDirectNs < 3_000_000_000L,
            "Expected linear O(N) negative-zero encoding (< 3s), took ${elapsedDirectNs / 1_000_000} ms",
        )

        // Verify CborGenerator streaming path also uses the linear O(N) bypass map
        val streamOut = ByteArrayOutputStream(depth + 3)
        val elapsedGenNs =
            measureNanoTime {
                CborGenerator.toOutputStream(streamOut, config).use { gen ->
                    gen.writeDataItemBlocking(decoded)
                }
            }
        assertContentEquals(directResult, streamOut.toByteArray())
        assertTrue(
            elapsedGenNs < 3_000_000_000L,
            "Expected linear O(N) CborGenerator negative-zero encoding (< 3s), took ${elapsedGenNs / 1_000_000} ms",
        )
    }

    @Test
    fun `deeply nested 20000-level arrays maps canonical maps and tags encode without StackOverflowError`() {
        val depth = 20_000

        // 1. 20,000-deep constructed array chain
        var nestedArray: CborDataItem = CborInteger(99)
        repeat(depth) {
            nestedArray = CborArray(mutableListOf(nestedArray))
        }
        val encodedArr = Cbor.DEFAULT.encodeToByteArray(nestedArray)
        assertEquals(depth + 2, encodedArr.size)
        assertEquals(0x81.toByte(), encodedArr[0])
        assertEquals(0x18.toByte(), encodedArr[depth])
        assertEquals(99.toByte(), encodedArr[depth + 1])

        // Verify segment writer on 20,000-deep array as well
        val segBuf = LongByteBuffer.allocate((depth + 2).toLong())
        val flippedSeg = Cbor.DEFAULT.encode(nestedArray, segBuf)
        assertContentEquals(encodedArr, flippedSeg.toByteArray())

        // 2. 20,000-deep canonical map chain (with 2 keys at deep levels to exercise iterative canonical sorting)
        var nestedMap: CborDataItem = CborTextString("leaf")
        for (level in 0 until depth) {
            nestedMap =
                if (level < 5) {
                    // Bottom 5 levels (at depth > 19,995) have 2 unsorted keys
                    CborMap(
                        linkedMapOf(
                            CborTextString("bb") to nestedMap,
                            CborTextString("a") to CborInteger(level.toLong()),
                        ),
                    )
                } else {
                    CborMap(linkedMapOf(CborInteger(1) to nestedMap))
                }
        }
        val canonicalBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(nestedMap)
        val canonicalSegBuf = LongByteBuffer.allocate(canonicalBytes.size.toLong())
        val canonicalFromSeg = Cbor.CORE_DETERMINISTIC.encode(nestedMap, canonicalSegBuf).toByteArray()
        assertContentEquals(canonicalBytes, canonicalFromSeg)

        // 3. 20,000-deep CborTag chain
        var tagChain: CborTag? = null
        repeat(depth) {
            tagChain = CborTag(1uL, tagChain)
        }
        val deeplyTagged = CborInteger(7, tag = tagChain)
        val taggedBytes = Cbor.DEFAULT.encodeToByteArray(deeplyTagged)
        assertEquals(depth + 1, taggedBytes.size)
        assertEquals(0xc1.toByte(), taggedBytes[0])
        assertEquals(0x07.toByte(), taggedBytes[depth])
    }

    @Test
    fun `plain map unique key validation handles IdentityHashMap negative zero and normalized bignum collisions`() {
        // IdentityHashMap with +0.0 and -0.0: distinct object references that are semantically equal in CborFloat
        val idMap = IdentityHashMap<CborDataItem, CborDataItem>()
        idMap[CborFloat(0.0, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT)] = CborInteger(1)
        idMap[CborFloat(-0.0, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT)] = CborInteger(2)
        assertEquals(2, idMap.size)
        val floatCollisionMap = CborMap(idMap)

        assertFailsWith<CborException> {
            Cbor.DEFAULT.encodeToByteArray(floatCollisionMap)
        }
        val allowed =
            Cbor(encoderConfig = CborEncoderConfig(allowDuplicateMapKeys = true))
                .encodeToByteArray(floatCollisionMap)
        assertTrue(allowed.isNotEmpty())

        // LinkedHashMap and HashMap with CborInteger(1) and unlocked Tag(2, h'01')
        for (backing in listOf<MutableMap<CborDataItem, CborDataItem>>(LinkedHashMap(), HashMap())) {
            backing[CborInteger(1)] = CborTextString("int")
            backing[CborByteString(byteArrayOf(0x01), tag = CborTag(2uL))] = CborTextString("bignum")
            val bignumMap = CborMap(backing)

            // Default plain mode (normalizeBignums = false): distinct keys
            val plainBytes = Cbor.DEFAULT.encodeToByteArray(bignumMap)
            assertTrue(plainBytes.isNotEmpty())

            // Plain mode with normalizeBignums = true: Tag(2, h'01') demotes to CborInteger(1) -> duplicate key!
            val normPlain = Cbor(encoderConfig = CborEncoderConfig(normalizeBignums = true))
            assertFailsWith<CborException> {
                normPlain.encodeToByteArray(bignumMap)
            }
        }

        // Locked raw slice bignum preserves its Tag(2, h'01') identity even when normalizeBignums = true
        val lockedBignum = Cbor.decodeFull("c24101".hexToByteArray()).apply { lockRawSlice() }
        val lockedMap =
            CborMap(
                linkedMapOf(
                    CborInteger(1) to CborTextString("int"),
                    lockedBignum to CborTextString("locked"),
                ),
            )
        val normPlain = Cbor(encoderConfig = CborEncoderConfig(normalizeBignums = true))
        assertTrue(normPlain.encodeToByteArray(lockedMap).isNotEmpty())
    }

    @Test
    fun `canonical map scratch sorter handles merge sort nested key maps preserveEntryOrder and UTF8 strings`() {
        // > 32 keys exercises mergeSortSlots in CanonicalScratch, including nested canonical maps inside keys
        val entries = LinkedHashMap<CborDataItem, CborDataItem>()
        for (i in 40 downTo 0) {
            val key: CborDataItem =
                when {
                    i % 7 == 0 ->
                        CborMap(
                            linkedMapOf(
                                CborTextString("zz_$i") to CborInteger(i.toLong()),
                                CborTextString("a") to CborTextString("café λ 🌍 #$i"),
                            ),
                        )
                    i % 3 == 0 -> CborTextString("str-$i-日本語-🎉")
                    else -> CborInteger((i * 17 - 100).toLong())
                }
            entries[key] = CborTextString("val-$i-🚀-Ω")
        }
        val largeMap = CborMap(entries)

        for (cbor in listOf(Cbor.CORE_DETERMINISTIC, Cbor.LENGTH_FIRST_CANONICAL)) {
            val bytes = cbor.encodeToByteArray(largeMap)
            val segBuf = LongByteBuffer.allocate(bytes.size.toLong())
            val fromSeg = cbor.encode(largeMap, segBuf).toByteArray()
            assertContentEquals(bytes, fromSeg)

            val streamOut = ByteArrayOutputStream()
            CborGenerator.toOutputStream(streamOut, cbor.encoderConfig).use { gen ->
                gen.writeDataItemBlocking(largeMap)
            }
            assertContentEquals(streamOut.toByteArray(), bytes)
        }

        // preserveEntryOrder = true retains insertion order while still rejecting normalized duplicates
        val preserved =
            CborMap(
                items =
                    linkedMapOf(
                        CborTextString("bb") to CborInteger(1),
                        CborTextString("a") to CborInteger(2),
                    ),
                preserveEntryOrder = true,
            )
        assertEquals("a262626201616102", Cbor.CORE_DETERMINISTIC.encodeToByteArray(preserved).toHexString())

        val preservedDup =
            CborMap(
                items =
                    linkedMapOf(
                        CborInteger(1) to CborInteger(10),
                        CborByteString(byteArrayOf(0x00, 0x01), tag = CborTag(2uL)) to CborInteger(20),
                    ),
                preserveEntryOrder = true,
            )
        assertFailsWith<CborException> {
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(preservedDup)
        }

        // Unpaired surrogate in CborTextString is rejected cleanly
        val invalidSurrogate = CborTextString("\uD83D")
        assertFailsWith<CborException> {
            Cbor.DEFAULT.encodeToByteArray(invalidSurrogate)
        }
    }

    @Test
    fun `CborEmbedded encodeSequence encodes multi-item CBOR sequences directly`() {
        val emptyEmbedded = CborEmbedded.encodeSequence(emptyList())
        assertEquals("d81840", Cbor.DEFAULT.encodeToByteArray(emptyEmbedded).toHexString())

        val seqItems =
            listOf(
                CborInteger(1),
                CborTextString("seq-λ-🚀"),
                CborMap(
                    linkedMapOf(
                        CborTextString("bb") to CborSimpleValue.TRUE,
                        CborTextString("a") to CborSimpleValue.FALSE,
                    ),
                ),
            )
        val embedded =
            CborEmbedded.encodeSequence(
                items = seqItems,
                config = CborEncoderConfig.CORE_DETERMINISTIC,
                enclosingTag = CborTag(55799uL),
            )
        assertEquals(24uL, embedded.tag?.ulongValue)
        assertEquals(55799uL, embedded.tag?.tag?.ulongValue)
        val expectedInner =
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(seqItems[0]) +
                Cbor.CORE_DETERMINISTIC.encodeToByteArray(seqItems[1]) +
                Cbor.CORE_DETERMINISTIC.encodeToByteArray(seqItems[2])
        assertContentEquals(expectedInner, embedded.longByteBuffer.toByteArray())
    }

    @Test
    fun `CborDataItem and CborTag encodeCbor preserve custom caller LongByteBuffer limit on overflow and stream Flows lazily`(): Unit =
        runBlocking {
            val nestedTree =
                CborMap(
                    items =
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborTextString("id") to CborInteger(123456L),
                            CborTextString("bytes") to CborByteString(byteArrayOf(1, 2, 3, 4, 5)),
                            CborTextString("nested") to
                                CborArray(
                                    mutableListOf<CborDataItem>(
                                        CborSimpleValue.TRUE,
                                        CborFloat(2.5),
                                        CborTextString("café-🚀"),
                                    ),
                                    tag = CborTag(55799uL),
                                ),
                        ),
                    tag = CborTag(24uL, CborTag(55799uL)),
                )

            val itemsToVerify =
                listOf<CborDataItem>(
                    CborInteger(65536L, tag = CborTag(2uL)),
                    CborSimpleValue(32u),
                    CborFloat(1.5, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                    CborByteString(byteArrayOf(0x0a, 0x0b, 0x0c, 0x0d)),
                    CborTextString("hello-λ-日本語"),
                    CborArray(mutableListOf<CborDataItem>(CborInteger(1L), CborTextString("two"))),
                    nestedTree,
                )

            for (item in itemsToVerify) {
                val expected = item.encodeCbor(null).toByteArray()
                val backing = ByteArray(expected.size + 32) { 0x5A }
                val window = LongByteBuffer.wrap(backing)
                val startOffset = 5L
                val exactLimit = startOffset + expected.size.toLong()
                window.position = startOffset
                window.limit = exactLimit

                val encoded = item.encodeCbor(window)
                assertEquals(0L, encoded.position)
                assertEquals(exactLimit, encoded.limit)
                for (i in 0 until startOffset.toInt()) {
                    assertEquals(0x5A.toByte(), backing[i])
                }
                assertContentEquals(expected, backing.copyOfRange(startOffset.toInt(), exactLimit.toInt()))
                for (i in exactLimit.toInt() until backing.size) {
                    assertEquals(0x5A.toByte(), backing[i], "Bytes past custom caller limit must remain untouched")
                }

                // Overflow when limit < startOffset + encodedSize() MUST throw CborException WITHOUT resetting limit to capacity!
                val tightBacking = ByteArray(expected.size + 64)
                val tightBuf = LongByteBuffer.wrap(tightBacking)
                val customLimit = startOffset + expected.size.toLong() - 1L
                tightBuf.position = startOffset
                tightBuf.limit = customLimit
                assertFailsWith<CborException> {
                    item.encodeCbor(tightBuf)
                }
                assertEquals(
                    customLimit,
                    tightBuf.limit,
                    "encodeCbor overflow for ${item.javaClass.simpleName} must preserve caller limit ($customLimit) instead of resetting to capacity (${tightBuf.capacity})",
                )
            }

            // Verify CborTag.encodeCbor custom limit preservation on both exact fit and overflow
            val multiTag = CborTag(24uL, CborTag(55799uL))
            val tagExpected = multiTag.encodeCbor(null).toByteArray()
            val tagBuf = LongByteBuffer.allocate(64L)
            tagBuf.position = 3L
            tagBuf.limit = 3L + tagExpected.size.toLong() - 1L
            val savedTagLimit = tagBuf.limit
            assertFailsWith<CborException> {
                multiTag.encodeCbor(tagBuf)
            }
            assertEquals(savedTagLimit, tagBuf.limit)

            // Verify Flow-backed container encodeCbor streams lazily into bounded window and preserves caller limit on overflow
            val flowMap =
                CborMap(
                    chunked = true,
                    chunkWriterFlow =
                        flow {
                            emit(Pair<CborDataItem, CborDataItem>(CborTextString("a"), CborInteger(1L)))
                            emit(Pair<CborDataItem, CborDataItem>(CborTextString("b"), CborTextString("overflow-payload")))
                        },
                )
            val overflowFlowBuf = LongByteBuffer.allocate(128L)
            overflowFlowBuf.limit = 8L
            assertFailsWith<CborException> {
                flowMap.encodeCbor(overflowFlowBuf)
            }
            assertEquals(8L, overflowFlowBuf.limit, "Flow-backed encodeCbor must preserve caller limit on overflow")

            // Flow remains uncollected/unmaterialized on the container and succeeds when given a sufficient window
            assertEquals(0, flowMap.size)
            val validFlowBuf = LongByteBuffer.allocate(128L)
            validFlowBuf.limit = 48L
            val encodedFlow = flowMap.encodeCbor(validFlowBuf)
            assertEquals(0L, encodedFlow.position)
            assertTrue(encodedFlow.limit in 1L..48L)

            // 20,000-deep plain CborMap via CborDataItem.encodeCbor directly (O(1) call stack, zero per-child continuations)
            val depth = 20_000
            var deepPlainMap: CborDataItem = CborInteger(7L)
            repeat(depth) {
                deepPlainMap = CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(1L) to deepPlainMap))
            }
            val deepPrealloc = LongByteBuffer.allocate((depth * 2 + 16).toLong())
            deepPrealloc.limit = (depth * 2 + 1).toLong()
            val deepEncoded = deepPlainMap.encodeCbor(deepPrealloc)
            assertEquals((depth * 2 + 1).toLong(), deepEncoded.limit)
        }
}
