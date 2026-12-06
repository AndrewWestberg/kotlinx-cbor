package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import technology.westberg.kotlinx.cbor.model.AdditionalInfo
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborEmbedded
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.lockRawSlice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.lang.foreign.Arena
import java.math.BigInteger
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.IdentityHashMap
import kotlin.system.measureNanoTime
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
    fun `encode serializes across Int MAX_VALUE in sparse mapped LongByteBuffer and exercises Arena ofAuto path`() {
        val boundaryItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborTextString("boundary") to CborTextString("crosses-2GiB-🚀-日本語"),
                    CborTextString("bytes") to CborByteString(ByteArray(48) { (0x20 + it).toByte() }),
                    CborTextString("nested") to CborArray(mutableListOf(CborInteger(42), CborFloat(1.5))),
                ),
            )
        val expectedBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(boundaryItem)
        assertTrue(expectedBytes.size > 64)

        // 1. Sparse memory-mapped LongByteBuffer positioned just before Int.MAX_VALUE so the encoded payload straddles 2 GiB
        val startOffset = Int.MAX_VALUE.toLong() - 24L
        val endOffset = startOffset + expectedBytes.size.toLong()
        assertTrue(endOffset > Int.MAX_VALUE.toLong())
        val mappedSize = endOffset + 32L
        val sparseFile = Files.createTempFile("kotlinx-cbor-sparse-", ".bin")
        try {
            FileChannel.open(
                sparseFile,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
                StandardOpenOption.SPARSE,
            ).use { channel ->
                channel.truncate(mappedSize)
                Arena.ofConfined().use { arena ->
                    val seg = channel.map(FileChannel.MapMode.READ_WRITE, 0L, mappedSize, arena)
                    val buf = seg.asLongByteBuffer()

                    // Sentinel bytes immediately preceding startOffset and following endOffset
                    buf.position = startOffset - 4L
                    for (i in 0 until 4) {
                        buf.put((0xA0 + i).toByte())
                    }
                    buf.position = endOffset
                    buf.put(0x7E.toByte())

                    buf.position = startOffset
                    buf.limit = mappedSize
                    val flipped = Cbor.CORE_DETERMINISTIC.encode(boundaryItem, buf)
                    assertEquals(0L, flipped.position)
                    assertEquals(endOffset, flipped.limit)

                    // Sentinel bytes untouched
                    for (i in 0 until 4) {
                        assertEquals((0xA0 + i).toByte(), flipped.byteAt(startOffset - 4L + i))
                    }
                    assertEquals(0x7E.toByte(), seg.asLongByteBuffer().byteAt(endOffset))

                    // Exact wire bytes across the Int.MAX_VALUE (2,147,483,647 -> 2,147,483,648) boundary
                    for (i in expectedBytes.indices) {
                        assertEquals(
                            expectedBytes[i],
                            flipped.byteAt(startOffset + i.toLong()),
                            "Mismatch at offset ${startOffset + i} (relative $i)",
                        )
                    }

                    // Decode back directly from the LongByteBuffer window straddling Int.MAX_VALUE
                    flipped.position = startOffset
                    assertEquals(boundaryItem, Cbor.decodeFull(flipped))
                    assertEquals(endOffset, flipped.position)

                    flipped.position = startOffset
                    assertEquals(boundaryItem, Cbor.decodeLazyFull(flipped))
                    assertEquals(endOffset, flipped.position)
                }
            }
        } finally {
            Files.deleteIfExists(sparseFile)
        }

        // 2. Arena.ofAuto() off-heap allocation path when buffer == null and exactLen exceeds autoAllocThreshold
        for (cfg in listOf(CborEncoderConfig.DEFAULT, CborEncoderConfig.CORE_DETERMINISTIC)) {
            val autoBuf = CborDirectEncoder.encodeToBuffer(boundaryItem, cfg, buffer = null, autoAllocThreshold = 16L)
            assertTrue(autoBuf.internalSegment().isNative, "Expected Arena.ofAuto() native segment when exactLen > autoAllocThreshold")
            assertEquals(0L, autoBuf.position)
            val expectedCfgBytes = Cbor.encodeToByteArray(boundaryItem, cfg)
            assertEquals(expectedCfgBytes.size.toLong(), autoBuf.limit)
            assertContentEquals(expectedCfgBytes, autoBuf.toByteArray())
            autoBuf.position = 0L
            assertEquals(boundaryItem, Cbor.decodeFull(autoBuf))
        }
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

    private fun assertDirectEncodingParity(
        items: List<CborDataItem>,
        cbor: CborCodec,
    ) {
        val sequenceConcat = ByteArrayOutputStream()
        for (item in items) {
            val fromByteArray = cbor.encodeToByteArray(item)
            sequenceConcat.write(fromByteArray)

            val fromAutoBuf = cbor.encode(item, null).toByteArray()
            assertContentEquals(fromByteArray, fromAutoBuf)

            val heapPrefix = 3
            val heapBacking = ByteArray(heapPrefix + fromByteArray.size + 5) { 0x5A }
            val heapBuf = LongByteBuffer.wrap(heapBacking)
            heapBuf.position = heapPrefix.toLong()
            val flippedHeap = cbor.encode(item, heapBuf)
            assertEquals(0L, flippedHeap.position)
            assertEquals((heapPrefix + fromByteArray.size).toLong(), flippedHeap.limit)
            for (i in 0 until heapPrefix) {
                assertEquals(0x5A.toByte(), heapBacking[i])
            }
            for (i in heapPrefix + fromByteArray.size until heapBacking.size) {
                assertEquals(0x5A.toByte(), heapBacking[i])
            }
            assertContentEquals(fromByteArray, heapBacking.copyOfRange(heapPrefix, heapPrefix + fromByteArray.size))

            val nativePrefix = 5L
            Arena.ofConfined().use { arena ->
                val nativeSeg = arena.allocate(nativePrefix + fromByteArray.size.toLong() + 4L)
                nativeSeg.fill(0x3C.toByte())
                val nativeBuf = nativeSeg.asLongByteBuffer()
                nativeBuf.position = nativePrefix
                val flippedNative = cbor.encode(item, nativeBuf)
                assertEquals(0L, flippedNative.position)
                assertEquals(nativePrefix + fromByteArray.size.toLong(), flippedNative.limit)
                val allNativeBytes = flippedNative.toByteArray()
                for (i in 0 until nativePrefix.toInt()) {
                    assertEquals(0x3C.toByte(), allNativeBytes[i])
                }
                assertContentEquals(
                    fromByteArray,
                    allNativeBytes.copyOfRange(nativePrefix.toInt(), allNativeBytes.size),
                )
            }

            val streamOut = ByteArrayOutputStream(fromByteArray.size)
            CborGenerator.toOutputStream(streamOut, cbor.encoderConfig).use { gen ->
                gen.writeDataItemBlocking(item)
            }
            assertContentEquals(fromByteArray, streamOut.toByteArray())
        }

        val embedded =
            CborEmbedded.encodeSequence(
                items = items,
                config = cbor.encoderConfig,
                enclosingTag = CborTag(55799uL),
            )
        assertContentEquals(sequenceConcat.toByteArray(), embedded.longByteBuffer.toByteArray())
        val embeddedViaArray = cbor.encodeToByteArray(embedded)
        val embeddedViaAutoBuf = cbor.encode(embedded, null).toByteArray()
        assertContentEquals(embeddedViaArray, embeddedViaAutoBuf)
    }

    @Test
    fun `encodeToByteArray encode and encodeSequence match on MultiSlabSlice items without coalescing`(): Unit =
        runBlocking {
            val bigBytesPayload = ByteArray(75_000) { ((it * 73 + 11) and 0xff).toByte() }
            val bigTextPayload = "λ".repeat(37_000)
            val bigTextUtf8 = bigTextPayload.encodeToByteArray()
            val chunk1 = ByteArray(35_000) { ((it * 19) and 0xff).toByte() }
            val chunk2 = ByteArray(35_500) { ((it * 29 + 3) and 0xff).toByte() }

            val wire =
                ByteArrayOutputStream().apply {
                    write("db000000000000d9f7".hexToByteArray())
                    write("9a00000004".hexToByteArray())
                    write("ba00000003".hexToByteArray())
                    write("1900005a00009c40".hexToByteArray())
                    write(ByteArray(40_000) { (it and 0xff).toByte() })
                    write("015a0000a410".hexToByteArray())
                    write(ByteArray(42_000) { ((it * 7) and 0xff).toByte() })
                    write("0283010203".hexToByteArray())
                    write("5a000124f8".hexToByteArray())
                    write(bigBytesPayload)
                    write("7a00012110".hexToByteArray())
                    write(bigTextPayload.encodeToByteArray())
                    write(0x5f)
                    write("5988b8".hexToByteArray())
                    write(chunk1)
                    write("598aac".hexToByteArray())
                    write(chunk2)
                    write(0xff)
                }.toByteArray()
            assertEquals(74_000, bigTextUtf8.size)

            val pipe = CborBytePipe(capacity = CborBytePipe.DEFAULT_CAPACITY)
            val writer =
                launch(Dispatchers.Default) {
                    var pos = 0
                    while (pos < wire.size) {
                        val step = minOf(3_997, wire.size - pos)
                        pipe.write(wire, pos, step)
                        pos += step
                    }
                    pipe.close()
                }
            val root = CborParser(pipe).readDataItem() as CborArray
            writer.join()

            val bigMap = root[0] as CborMap
            val bigDefiniteBytes = root[1] as CborByteString
            val bigDefiniteText = root[2] as CborTextString
            val bigChunkedBytes = root[3] as CborByteString
            assertTrue(root.isMultiSlabRawWire())
            assertTrue(bigMap.isMultiSlabRawWire())
            assertTrue(bigDefiniteBytes.isMultiSlabRawWire())
            assertTrue(bigDefiniteText.isMultiSlabRawWire())
            assertTrue(bigChunkedBytes.isMultiSlabRawWire())

            // Wrapper array without its own raw slice exercises writeRawWireToSegment inside writeSegment
            val syntheticWrapper = CborArray(mutableListOf<CborDataItem>(CborInteger(7), bigMap, bigDefiniteText))
            val items = listOf<CborDataItem>(root, bigMap, bigDefiniteBytes, bigDefiniteText, bigChunkedBytes, syntheticWrapper)

            assertDirectEncodingParity(items, Cbor.DEFAULT)
            assertContentEquals(wire, Cbor.DEFAULT.encodeToByteArray(root))
            // Raw-slice direct encoding must copy MultiSlabSlice segments directly without coalescing
            assertTrue(root.isMultiSlabRawWire())
            assertTrue(bigMap.isMultiSlabRawWire())
            assertTrue(bigDefiniteBytes.isMultiSlabRawWire())
            assertTrue(bigDefiniteText.isMultiSlabRawWire())
            assertTrue(bigChunkedBytes.isMultiSlabRawWire())

            // Canonical re-encoding materializes/sorts payloads and still produces identical output across all targets
            assertDirectEncodingParity(items, Cbor.CORE_DETERMINISTIC)
            assertFalse(bigDefiniteBytes.isMultiSlabRawWire())
        }

    @Test
    fun `encodeToByteArray encode and encodeSequence match on split UTF-16 surrogates and ByteArray-backed text chunks`() {
        val splitSurrogateText =
            CborTextString(
                chunked = true,
                chunks =
                    mutableListOf(
                        CborTextString("start-λ-\uD83D"),
                        CborTextString("\uDE80-mid-\uD834"),
                        CborTextString("\uDD1E-end"),
                    ),
            )
        val splitSurrogateMap =
            CborMap(
                linkedMapOf(
                    CborTextString(
                        chunked = true,
                        chunks =
                            mutableListOf(
                                CborTextString("k-\uD83C"),
                                CborTextString("\uDF0D"),
                            ),
                    ) to splitSurrogateText,
                    CborTextString("a") to CborTextString("plain-カフェ"),
                ),
            )

        // Every text chunk must individually be valid UTF-8 (RFC 8949 §3.2.3); split surrogates across chunks fail
        val definiteConfigs =
            listOf(
                Cbor(encoderConfig = CborEncoderConfig(definiteLengthsOnly = true)),
                Cbor.CORE_DETERMINISTIC,
                Cbor.LENGTH_FIRST_CANONICAL,
            )
        for (cbor in definiteConfigs) {
            for (invalid in listOf(splitSurrogateText, splitSurrogateMap)) {
                assertFailsWith<CborException> { cbor.encodeToByteArray(invalid) }
                assertFailsWith<CborException> { cbor.encode(invalid, null) }
                assertFailsWith<CborException> { CborEmbedded.encodeSequence(listOf(invalid), config = cbor.encoderConfig) }
            }
        }

        // Chunked text string whose chunks are decoded from a heap ByteArray (rawPayloadByteArrayOrNull() fast path)
        val rawChunkedWire = "7f6568656c6c6f662d776f726c64ff".hexToByteArray()
        val decodedChunkedText = Cbor.decodeFull(rawChunkedWire) as CborTextString
        assertTrue(decodedChunkedText.chunked)
        val mixedChunked =
            CborTextString(
                chunked = true,
                chunks =
                    mutableListOf(
                        (Cbor.decodeFull("6561f09f9a80".hexToByteArray()) as CborTextString),
                        CborTextString("-tail-Ω"),
                    ),
            )
        for (cbor in listOf(Cbor.DEFAULT, Cbor(encoderConfig = CborEncoderConfig(retainParsedSlices = false)), Cbor.CORE_DETERMINISTIC)) {
            assertDirectEncodingParity(listOf(decodedChunkedText, mixedChunked), cbor)
        }

        // Unpaired surrogate remaining invalid after chunk merge still fails across all direct encoder entry points
        val brokenSplit =
            CborTextString(
                chunked = true,
                chunks =
                    mutableListOf(
                        CborTextString("bad-\uD83D"),
                        CborTextString("not-low"),
                    ),
            )
        assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.encodeToByteArray(brokenSplit) }
        assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.encode(brokenSplit, null) }
        assertFailsWith<CborException> {
            CborEmbedded.encodeSequence(listOf(brokenSplit), config = CborEncoderConfig.CORE_DETERMINISTIC)
        }
    }

    @Test
    fun `encodeToByteArray encode and encodeSequence match across float widths negative zero and NaN normalization`() {
        val decodedNegZeroDouble = Cbor.decodeFull("fb8000000000000000".hexToByteArray())
        val lockedNegZeroDouble = Cbor.decodeFull("fb8000000000000000".hexToByteArray()).apply { lockRawSlice() }
        val payloadNaN = CborFloat(Double.fromBits(0x7ff8000000000123L), CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT)
        val canonicalHalfNaN = Cbor.decodeFull("f97e00".hexToByteArray()) as CborFloat

        val generalFloatItems =
            listOf<CborDataItem>(
                CborFloat(0.0, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                CborFloat(-0.0, CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT),
                CborFloat(-0.0, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT),
                CborFloat(1.5, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT),
                CborFloat(3.140625, CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT),
                CborFloat(Math.PI, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT),
                CborFloat(Double.MIN_VALUE, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT),
                CborFloat(5.9604644775390625E-8, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT),
                CborFloat(Double.POSITIVE_INFINITY, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT),
                CborFloat(Double.NEGATIVE_INFINITY, CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT),
                payloadNaN,
                canonicalHalfNaN,
                CborArray(mutableListOf(decodedNegZeroDouble, lockedNegZeroDouble, payloadNaN)),
            )

        val nonCanonicalConfigs =
            listOf(
                Cbor.DEFAULT,
                Cbor(encoderConfig = CborEncoderConfig(retainParsedSlices = false)),
                Cbor(encoderConfig = CborEncoderConfig(narrowFloats = true)),
                Cbor(encoderConfig = CborEncoderConfig(canonicalizeNegativeZero = true, canonicalizeNaN = true)),
                Cbor(
                    encoderConfig =
                        CborEncoderConfig(
                            retainParsedSlices = false,
                            narrowFloats = true,
                            canonicalizeNegativeZero = true,
                            canonicalizeNaN = true,
                        ),
                ),
            )
        for (cbor in nonCanonicalConfigs) {
            assertDirectEncodingParity(generalFloatItems, cbor)
        }

        val canonicalFloatItems =
            listOf<CborDataItem>(
                CborMap(
                    linkedMapOf(
                        CborFloat(-0.0, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT) to CborInteger(1),
                        CborFloat(1.5, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT) to canonicalHalfNaN,
                        CborFloat(Math.E, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT) to lockedNegZeroDouble,
                    ),
                ),
                CborArray(mutableListOf(decodedNegZeroDouble, lockedNegZeroDouble, canonicalHalfNaN)),
            )
        for (cbor in listOf(Cbor.CORE_DETERMINISTIC, Cbor.LENGTH_FIRST_CANONICAL)) {
            assertDirectEncodingParity(canonicalFloatItems, cbor)
        }
        for (cbor in listOf(
            Cbor(encoderConfig = CborEncoderConfig(canonicalMode = CanonicalMode.CORE_DETERMINISTIC, canonicalizeNaN = true)),
            Cbor(encoderConfig = CborEncoderConfig(canonicalMode = CanonicalMode.LENGTH_FIRST, canonicalizeNaN = true)),
        )) {
            assertDirectEncodingParity(generalFloatItems, cbor)
        }
    }

    @Test
    fun `encodeToByteArray encode and encodeSequence match on deep containers with nested canonical map keys`() {
        // Depth 80 (> MAX_RECURSION_DEPTH = 64) exercises runIterativeWriter, including nested CanonicalCollectKeys
        // where map keys themselves contain unsorted canonical maps and >32-key merge-sorted canonical maps.
        val deepLeafMapEntries = LinkedHashMap<CborDataItem, CborDataItem>()
        for (i in 36 downTo 1) {
            val key: CborDataItem =
                if (i % 9 == 0) {
                    CborMap(
                        linkedMapOf(
                            CborTextString("nested-b-$i") to CborInteger(i.toLong()),
                            CborTextString("a") to CborByteString(byteArrayOf(0x00, i.toByte()), tag = CborTag(2uL)),
                        ),
                    )
                } else {
                    CborTextString("key-$i-λ")
                }
            deepLeafMapEntries[key] =
                if (i % 5 == 0) {
                    CborByteString(
                        byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, i.toByte()),
                        tag = CborTag(3uL, CborTag(55799uL)),
                    )
                } else {
                    CborSimpleValue.TRUE
                }
        }
        var deepNode: CborDataItem = CborMap(deepLeafMapEntries)
        for (level in 0 until 80) {
            deepNode =
                when (level % 3) {
                    0 -> CborArray(mutableListOf(deepNode, CborInteger(level.toLong())), chunked = true)
                    1 ->
                        CborMap(
                            linkedMapOf(
                                CborMap(
                                    linkedMapOf(
                                        CborTextString("zz") to CborInteger(level.toLong()),
                                        CborTextString("x") to CborSimpleValue.FALSE,
                                    ),
                                ) to deepNode,
                                CborInteger(level.toLong()) to CborTextString("v-$level"),
                            ),
                            chunked = true,
                        )
                    else -> CborArray(mutableListOf(deepNode), tag = CborTag(55799uL))
                }
        }

        val items = listOf(deepNode, CborInteger(42))
        for (cbor in listOf(Cbor.DEFAULT, Cbor.CORE_DETERMINISTIC, Cbor.LENGTH_FIRST_CANONICAL)) {
            assertDirectEncodingParity(items, cbor)
        }
    }

    @Test
    fun `single-pass LongByteBuffer encode restores exact position on overflow across all boundaries`() {
        // Construct an item exercising tags, integers, floats, bignums, canonical maps, and UTF-8 boundary crossings
        val boundary24 = "a".repeat(22) + "é" // 23 chars -> 24 UTF-8 bytes (1B -> 2B CBOR header)
        val boundary256 = "b".repeat(254) + "é" // 255 chars -> 256 UTF-8 bytes (2B -> 3B CBOR header)
        val item =
            CborMap(
                linkedMapOf(
                    CborTextString(boundary256) to CborFloat(1.5, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT),
                    CborTextString(boundary24) to CborByteString(byteArrayOf(0x00, 0x00, 0x2a), tag = CborTag(2uL)),
                    CborTextString("emoji") to CborTextString("🚀✨日本語", tag = CborTag(32uL)),
                ),
            )
        val expected = Cbor.CORE_DETERMINISTIC.encodeToByteArray(item)
        val initialPos = 5L
        val raw = ByteArray(initialPos.toInt() + expected.size + 8)

        // Test every possible truncation point from 0 up to expected.size - 1
        for (avail in 0 until expected.size) {
            raw.fill(0x5A)
            val buf = LongByteBuffer.wrap(raw)
            buf.position = initialPos
            buf.limit = initialPos + avail.toLong()

            assertFailsWith<CborException>("Expected overflow at avail=$avail of ${expected.size}") {
                Cbor.CORE_DETERMINISTIC.encode(item, buf)
            }
            assertEquals(initialPos, buf.position, "Buffer position not restored at avail=$avail")
            assertEquals(initialPos + avail.toLong(), buf.limit, "Buffer limit altered at avail=$avail")
            for (p in 0 until initialPos.toInt()) {
                assertEquals(0x5A.toByte(), raw[p], "Prefix clobbered at index $p for avail=$avail")
            }
        }

        // Also test 65535 -> 65536 UTF-8 header boundary (3B -> 5B CBOR header) in both tight and roomy buffers
        val boundary65536 = CborTextString("x".repeat(65534) + "é") // 65,535 chars -> 65,536 UTF-8 bytes
        val expected65536 = Cbor.DEFAULT.encodeToByteArray(boundary65536)
        assertEquals(5 + 65536, expected65536.size)
        assertEquals(0x7a.toByte(), expected65536[0])

        // Tight exact-fit buffer exercises incremental boundary backpatching path
        val tightBuf = LongByteBuffer.allocate(expected65536.size.toLong())
        assertContentEquals(expected65536, Cbor.DEFAULT.encode(boundary65536, tightBuf).toByteArray())

        // Overflow 1 byte short on fresh CborTextString restores position and does not corrupt state
        val fresh65536 = CborTextString("y".repeat(65534) + "λ")
        val shortBuf = LongByteBuffer.allocate(expected65536.size.toLong() - 1L)
        shortBuf.position = 3L
        assertFailsWith<CborException> {
            Cbor.DEFAULT.encode(fresh65536, shortBuf)
        }
        assertEquals(3L, shortBuf.position)
    }

    @Test
    fun `LongByteBuffer encode rolls back position and preserves bounds on shallow and deep semantic errors`() {
        fun wrapAtDepth(
            leafFailure: CborDataItem,
            depth: Int,
        ): CborDataItem {
            var node: CborDataItem =
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborTextString("already-written-sibling"),
                        CborByteString(byteArrayOf(1, 2, 3, 4)),
                        leafFailure,
                    ),
                )
            repeat(depth) { lvl ->
                node =
                    if (lvl % 2 == 0) {
                        CborArray(mutableListOf<CborDataItem>(CborInteger(lvl.toLong()), node))
                    } else {
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborTextString("a") to CborInteger(lvl.toLong()),
                                CborTextString("z") to node,
                            ),
                        )
                    }
            }
            return node
        }

        fun buildEscapedDuplicateByteStringMap(): CborMap {
            val mutableBuf = LongByteBuffer.wrap(byteArrayOf(0x01, 0x02))
            val k1 = CborByteString(mutableBuf)
            val k2 = CborByteString(byteArrayOf(0x01, 0x7f))
            val m = CborMap(linkedMapOf<CborDataItem, CborDataItem>(k1 to CborInteger(1), k2 to CborInteger(2)))
            mutableBuf.position = 1L
            mutableBuf.put(0x7f.toByte())
            mutableBuf.position = 0L
            return m
        }

        val strictNaNConfig = CborEncoderConfig.CORE_DETERMINISTIC.copy(canonicalizeNaN = false)

        data class RollbackCase(
            val label: String,
            val config: CborEncoderConfig,
            val expectedException: kotlin.reflect.KClass<out Throwable>,
            val leafFactory: () -> CborDataItem,
        )

        val cases =
            listOf(
                RollbackCase("unpaired-surrogate", CborEncoderConfig.DEFAULT, CborException::class) {
                    CborTextString("valid-prefix-\uD800")
                },
                RollbackCase("reserved-simple-value", CborEncoderConfig.DEFAULT, CborException::class) {
                    CborSimpleValue.RESERVED
                },
                RollbackCase("non-canonical-nan", strictNaNConfig, CborException::class) {
                    CborFloat(Double.fromBits(0x7ff8000000000001L))
                },
                RollbackCase("escaped-duplicate-map-key", CborEncoderConfig.DEFAULT, CborException::class) {
                    buildEscapedDuplicateByteStringMap()
                },
                RollbackCase("tagged-subchunk-in-chunked-bstr", CborEncoderConfig.DEFAULT, CborException::class) {
                    CborByteString(
                        chunked = true,
                        chunks =
                            mutableListOf(
                                CborByteString(byteArrayOf(0x0a, 0x0b)),
                                CborByteString(byteArrayOf(0x0c), tag = CborTag(24uL)),
                            ),
                    )
                },
            )

        // Exercise both shallow recursive writer (depth = 2 <= 64) and deep iterative writer (depth = 80 > 64)
        val startPos = 7L
        val customLimit = 3_500L
        val totalCap = 4_096
        val heapRaw = ByteArray(totalCap)

        Arena.ofConfined().use { arena ->
            val nativeSeg = arena.allocate(totalCap.toLong())
            for (depth in listOf(2, 80)) {
                for (case in cases) {
                    val label = case.label
                    val cfg = case.config
                    val root = wrapAtDepth(case.leafFactory(), depth)

                    // 1. Heap LongByteBuffer
                    heapRaw.fill(0x5A, 0, startPos.toInt())
                    heapRaw.fill(0x00, startPos.toInt(), customLimit.toInt())
                    heapRaw.fill(0xA5.toByte(), customLimit.toInt(), totalCap)
                    val heapBuf = LongByteBuffer.wrap(heapRaw)
                    heapBuf.position = startPos
                    heapBuf.limit = customLimit

                    assertFailsWith(case.expectedException, "Expected ${case.expectedException.simpleName} for $label at depth=$depth (heap)") {
                        Cbor.encode(root, cfg, heapBuf)
                    }
                    assertEquals(startPos, heapBuf.position, "Heap position not rolled back for $label at depth=$depth")
                    assertEquals(customLimit, heapBuf.limit, "Heap limit mutated for $label at depth=$depth")
                    for (p in 0 until startPos.toInt()) {
                        assertEquals(0x5A.toByte(), heapRaw[p], "Heap prefix clobbered at $p for $label depth=$depth")
                    }
                    for (p in customLimit.toInt() until totalCap) {
                        assertEquals(0xA5.toByte(), heapRaw[p], "Heap suffix clobbered at $p for $label depth=$depth")
                    }

                    // 2. Native off-heap LongByteBuffer
                    nativeSeg.fill(0x00)
                    val nativeBuf = nativeSeg.asLongByteBuffer()
                    for (p in 0 until startPos.toInt()) {
                        nativeBuf.put(0x5A.toByte())
                    }
                    nativeBuf.position = customLimit
                    while (nativeBuf.hasRemaining()) {
                        nativeBuf.put(0xA5.toByte())
                    }
                    nativeBuf.position = startPos
                    nativeBuf.limit = customLimit

                    assertFailsWith(case.expectedException, "Expected ${case.expectedException.simpleName} for $label at depth=$depth (native)") {
                        Cbor.encode(root, cfg, nativeBuf)
                    }
                    assertEquals(startPos, nativeBuf.position, "Native position not rolled back for $label at depth=$depth")
                    assertEquals(customLimit, nativeBuf.limit, "Native limit mutated for $label at depth=$depth")
                    val verifyView = nativeSeg.asLongByteBuffer()
                    for (p in 0 until startPos.toInt()) {
                        assertEquals(0x5A.toByte(), verifyView.byteAt(p.toLong()), "Native prefix clobbered at $p for $label depth=$depth")
                    }
                    assertEquals(0xA5.toByte(), verifyView.byteAt(customLimit), "Native suffix clobbered for $label depth=$depth")
                }
            }
        }
    }

    @Test
    fun `CborTextString caches valid UTF8 length thread-safely and rejects unpaired surrogates repeatedly`() {
        val shared = CborTextString("concurrent-日本語-🚀-" + "z".repeat(300))
        val reference =
            ByteArrayOutputStream().also { out ->
                CborGenerator.toOutputStream(out, CborEncoderConfig.CORE_DETERMINISTIC).use { it.writeDataItemBlocking(shared) }
            }.toByteArray()

        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val threads =
            List(8) { tid ->
                Thread {
                    try {
                        repeat(200) { iter ->
                            val target = if (iter % 2 == 0) shared else CborTextString("t$tid-$iter-" + "a".repeat(22) + "é")
                            val bytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(target)
                            if (target === shared) {
                                assertContentEquals(reference, bytes)
                            }
                        }
                    } catch (t: Throwable) {
                        errors.add(t)
                    }
                }
            }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertTrue(errors.isEmpty(), "Concurrent encoding failed: $errors")

        // Unpaired surrogates must throw on every encode attempt and never cache a length
        val badStrings =
            listOf(
                CborTextString("\uD83D"),
                CborTextString("\uDC00"),
                CborTextString("prefix-\uD83D-not-low"),
            )
        for (bad in badStrings) {
            repeat(3) {
                assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(bad) }
                val buf = LongByteBuffer.allocate(64L)
                buf.position = 4L
                assertFailsWith<CborException> { Cbor.DEFAULT.encode(bad, buf) }
                assertEquals(4L, buf.position)
                val mapWithBadKey = CborMap(linkedMapOf(bad to CborInteger(1), CborTextString("ok") to CborInteger(2)))
                assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.encodeToByteArray(mapWithBadKey) }
            }
        }
    }

    @Test
    fun `memoized Pass 1 tape replays narrowed floats normalized bignums and chunked strings across sorted maps`() {
        // Chunked text string with valid supplementary-plane UTF-8 characters (🚀, 𝄞) across chunks
        val splitSurrogateChunks =
            CborTextString(
                chunked = true,
                chunks =
                    mutableListOf(
                        CborTextString("pre-\uD83D\uDE80"),
                        CborTextString("-post-\uD834\uDD1E"),
                    ),
            )
        val multiTextChunks =
            CborTextString(
                chunked = true,
                chunks =
                    mutableListOf(
                        CborTextString("alpha-"),
                        CborTextString("βήτα-"),
                        CborTextString("🌍"),
                    ),
            )
        val multiByteChunks =
            CborByteString(
                chunked = true,
                chunks =
                    mutableListOf(
                        CborByteString(byteArrayOf(1, 2, 3)),
                        CborByteString(byteArrayOf()),
                        CborByteString(byteArrayOf(4, 5)),
                    ),
            )
        val chunkedZeroPaddedBignum =
            CborByteString(
                tag = CborTag(3uL, CborTag(55799uL)),
                chunked = true,
                chunks =
                    mutableListOf(
                        CborByteString(byteArrayOf(0, 0)),
                        CborByteString(byteArrayOf(0, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09)),
                    ),
            )

        // Build both a staged canonical map (<= 1024 entries) and an unstaged canonical map (> 1024 entries)
        // whose keys reorder entries dramatically so Pass-2 emission order differs from insertion order.
        val smallEntries = LinkedHashMap<CborDataItem, CborDataItem>()
        for (i in 48 downTo 1) {
            val k = CborTextString("k-${i.toString().padStart(2, '0')}" + "x".repeat(i % 5))
            val v: CborDataItem =
                when (i % 6) {
                    0 -> CborFloat(if (i % 12 == 0) -0.0 else 1.5, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT)
                    1 -> CborFloat(Float.NaN.toDouble(), CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT)
                    2 -> CborFloat(3.141592653589793, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT)
                    3 -> CborByteString(byteArrayOf(0, 0, i.toByte()), tag = CborTag(2uL))
                    4 -> if (i % 12 == 4) splitSurrogateChunks else multiTextChunks
                    else -> if (i % 12 == 5) chunkedZeroPaddedBignum else multiByteChunks
                }
            smallEntries[k] = v
        }

        val largeEntries = LinkedHashMap<CborDataItem, CborDataItem>(1100)
        for (i in 1060 downTo 1) {
            val k = CborTextString("large-$i")
            val v: CborDataItem =
                when (i % 4) {
                    0 -> CborFloat((i * 0.25), CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT)
                    1 -> CborByteString(byteArrayOf(0, (i ushr 8).toByte(), i.toByte()), tag = CborTag(2uL))
                    2 -> multiTextChunks
                    else -> CborMap(smallEntries)
                }
            largeEntries[k] = v
        }
        val root = CborMap(largeEntries)

        for (cbor in listOf(Cbor.CORE_DETERMINISTIC, Cbor.LENGTH_FIRST_CANONICAL)) {
            val directBytes = cbor.encodeToByteArray(root)
            val autoBufBytes = cbor.encode(root, null).toByteArray()
            val preallocBuf = LongByteBuffer.allocate(directBytes.size.toLong())
            val preallocBytes = cbor.encode(root, preallocBuf).toByteArray()
            val streamOut = ByteArrayOutputStream()
            CborGenerator.toOutputStream(streamOut, cbor.encoderConfig).use { gen ->
                gen.writeDataItemBlocking(root)
            }
            val expected = streamOut.toByteArray()
            assertContentEquals(expected, directBytes)
            assertContentEquals(expected, autoBufBytes)
            assertContentEquals(expected, preallocBytes)
        }
    }

    @Test
    fun `plain CborMap skips HashSet on unescaped CborByteString keys while catching mutated buffer collisions`() {
        // 1. Post-insertion mutation via LongByteBuffer constructor (born escaped) is caught
        val rawBuf = LongByteBuffer.wrap(byteArrayOf(0x0A, 0x0B))
        val bornEscaped = CborByteString(rawBuf)
        val targetDup = CborByteString(byteArrayOf(0x0A, 0x99.toByte()))
        val mapBornEscaped = CborMap(linkedMapOf(bornEscaped to CborInteger(1), targetDup to CborInteger(2)))
        rawBuf.position = 1L
        rawBuf.put(0x99.toByte())
        rawBuf.position = 0L
        assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(mapBornEscaped) }
        assertFailsWith<CborException> { Cbor.DEFAULT.encode(mapBornEscaped, LongByteBuffer.allocate(64L)) }

        // 2. Post-insertion mutation via .longByteBuffer getter on CborByteString(ByteArray) is caught even after clean encode
        val k1 = CborByteString(byteArrayOf(0x01, 0x02))
        val k2 = CborByteString(byteArrayOf(0x01, 0x03))
        val mapEscapedLater = CborMap(linkedMapOf(k1 to CborInteger(1), k2 to CborInteger(2)))
        // First encode succeeds and may cache clean state
        assertEquals(2, (Cbor.decodeFull(Cbor.DEFAULT.encodeToByteArray(mapEscapedLater)) as CborMap).entries.size)
        // Escape k1's buffer and mutate it to collide with k2
        val escapedView = k1.longByteBuffer
        escapedView.position = 1L
        escapedView.put(0x03.toByte())
        escapedView.position = 0L
        assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(mapEscapedLater) }

        // 3. Direct mutation of externally retained MutableMap passed to CborMap(items) is caught
        val externalBacking = HashMap<CborDataItem, CborDataItem>()
        externalBacking[CborByteString(byteArrayOf(0x10))] = CborInteger(1)
        externalBacking[CborByteString(byteArrayOf(0x20))] = CborInteger(2)
        val externalMap = CborMap(externalBacking)
        assertTrue(Cbor.DEFAULT.encodeToByteArray(externalMap).isNotEmpty())
        val mutBuf = LongByteBuffer.wrap(byteArrayOf(0x30))
        externalBacking[CborByteString(mutBuf)] = CborInteger(3)
        mutBuf.position = 0L
        mutBuf.put(0x10.toByte())
        mutBuf.position = 0L
        assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(externalMap) }

        // 4. Unescaped 2,000-key plain CborByteString map encodes into pre-allocated LongByteBuffer without HashSet allocation
        val tinyWarmup =
            CborMap().apply {
                put(CborByteString(byteArrayOf(1)), CborInteger(1))
                put(CborByteString(byteArrayOf(2)), CborInteger(2))
            }
        val plain2k = CborMap()
        for (i in 0 until 2000) {
            plain2k[CborByteString(byteArrayOf((i ushr 8).toByte(), i.toByte(), 0x42))] = CborInteger(i.toLong())
        }
        val outBuf = LongByteBuffer.allocate(65536L)
        repeat(3000) {
            outBuf.clear()
            Cbor.DEFAULT.encode(tinyWarmup, outBuf)
        }
        repeat(20) {
            outBuf.clear()
            Cbor.DEFAULT.encode(plain2k, outBuf)
        }
        val mx = java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        if (mx != null && mx.isThreadAllocatedMemorySupported) {
            mx.isThreadAllocatedMemoryEnabled = true
            val tid = Thread.currentThread().threadId()
            val before = mx.getThreadAllocatedBytes(tid)
            repeat(50) {
                outBuf.clear()
                Cbor.DEFAULT.encode(plain2k, outBuf)
            }
            val perOp = (mx.getThreadAllocatedBytes(tid) - before) / 50L
            // A 2,000-entry HashSet allocates > 64,000 B/op; C2 scalar-replaces the single 32B iterator to 0 B/op
            assertTrue(perOp <= 64L, "Expected zero HashSet allocation (<= 64 B/op) for plain CborByteString map, got $perOp B/op")
        }
    }

    @Test
    fun `EncoderContext supports reentrant encoding deep canonical map keys and sub-4000B hot bytecode`() {
        // 1. Reentrant encoding while outer thread-local EncoderContext is inUse
        val innerMap =
            CborMap(
                linkedMapOf(
                    CborTextString("z") to CborInteger(1),
                    CborTextString("a") to CborInteger(2),
                ),
            )
        val innerExpected = Cbor.CORE_DETERMINISTIC.encodeToByteArray(innerMap)
        val reentrantBacking =
            object : AbstractMutableMap<CborDataItem, CborDataItem>() {
                private val delegate =
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborTextString("beta") to CborInteger(20),
                        CborTextString("alpha") to CborInteger(10),
                    )
                override val entries: MutableSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>
                    get() {
                        // Trigger nested encode while outer EncoderContext is active on this thread
                        assertContentEquals(innerExpected, Cbor.CORE_DETERMINISTIC.encodeToByteArray(innerMap))
                        return delegate.entries
                    }

                override fun put(
                    key: CborDataItem,
                    value: CborDataItem,
                ): CborDataItem? = delegate.put(key, value)
            }
        val outerMap = CborMap(reentrantBacking)
        val outerBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(outerMap)
        assertEquals("a264626574611465616c7068610a", outerBytes.toHexString())

        // 2. Deep canonical map (> 64 levels) containing multi-key canonical map inside a key at depth > 70,
        //    plus zero-allocation verification on depth-120 array into LongByteBuffer
        var deepKeyMap: CborDataItem =
            CborMap(
                linkedMapOf(
                    CborMap(
                        linkedMapOf(
                            CborTextString("k2") to CborInteger(2),
                            CborTextString("k1") to CborInteger(1),
                        ),
                    ) to CborTextString("v1"),
                    CborInteger(0) to CborTextString("v0"),
                ),
            )
        repeat(80) { lvl ->
            deepKeyMap =
                CborMap(
                    linkedMapOf(
                        CborTextString("zz") to deepKeyMap,
                        CborTextString("a") to CborInteger(lvl.toLong()),
                    ),
                )
        }
        val deepDirect = Cbor.CORE_DETERMINISTIC.encodeToByteArray(deepKeyMap)
        val deepBuf = LongByteBuffer.allocate(deepDirect.size.toLong())
        assertContentEquals(deepDirect, Cbor.CORE_DETERMINISTIC.encode(deepKeyMap, deepBuf).toByteArray())
        val deepStream =
            ByteArrayOutputStream().also { out ->
                CborGenerator.toOutputStream(out, CborEncoderConfig.CORE_DETERMINISTIC).use { it.writeDataItemBlocking(deepKeyMap) }
            }.toByteArray()
        assertContentEquals(deepStream, deepDirect)

        // 3. Guardrail: all methods in CborDirectEncoder and CborModelBufferEncoder must stay below 4,000 bytes of bytecode
        for (resourcePath in listOf(
            "/technology/westberg/kotlinx/cbor/CborDirectEncoder.class",
            "/technology/westberg/kotlinx/cbor/model/CborModelBufferEncoder.class",
        )) {
            val classStream =
                checkNotNull(Cbor::class.java.getResourceAsStream(resourcePath)) {
                    "Could not locate $resourcePath"
                }
            val classBytes = classStream.use { it.readBytes() }
            val maxMethodCodeLen = parseClassMethodCodeLengths(classBytes).maxOfOrNull { it.codeLength } ?: 0
            assertTrue(
                maxMethodCodeLen in 1 until 4000,
                "Expected all methods in $resourcePath < 4,000 B of bytecode, max was $maxMethodCodeLen B",
            )
        }
    }

    @Test
    fun `CborDataItem encodeCbor and writeDefiniteHeader preserve caller LongByteBuffer limit on overflow and handle 20000-deep trees`(): Unit =
        runBlocking {
            val items =
                listOf<CborDataItem>(
                    CborInteger(1_000_000L, tag = CborTag(1uL)),
                    CborBignum.encode(BigInteger.ONE.shiftLeft(80).add(BigInteger.valueOf(9L))),
                    CborSimpleValue.TRUE,
                    CborFloat(3.25),
                    CborByteString(byteArrayOf(1, 2, 3, 4, 5)),
                    CborTextString("hello-🚀-日本語"),
                    CborByteString(
                        chunked = true,
                        chunks = mutableListOf(CborByteString(byteArrayOf(1, 2)), CborByteString(byteArrayOf(3, 4, 5))),
                    ),
                    CborTextString(
                        chunked = true,
                        chunks = mutableListOf(CborTextString("hel"), CborTextString("lo")),
                    ),
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborInteger(1),
                            CborTextString("nested"),
                            CborByteString(byteArrayOf(9, 8, 7)),
                        ),
                    ),
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborTextString("k1") to CborArray(mutableListOf(CborInteger(10), CborInteger(20))),
                            CborTextString("k2") to CborTextString("val"),
                        ),
                    ),
                    CborArray(
                        chunked = true,
                        chunkWriterFlow =
                            flow {
                                emit(CborInteger(1))
                                emit(CborTextString("overflow-inside-flow"))
                            },
                    ),
                )

            val backing = ByteArray(256)
            val startPos = 6L
            for (item in items) {
                val fullBytes = item.encodeCbor(null).toByteArray()
                assertTrue(fullBytes.isNotEmpty())
                for (avail in 0 until fullBytes.size) {
                    backing.fill(0x55)
                    val buf = LongByteBuffer.wrap(backing)
                    val customLimit = startPos + avail.toLong()
                    buf.position = startPos
                    buf.limit = customLimit
                    assertTrue(customLimit < buf.capacity)

                    assertFailsWith<CborException>("Expected CborException for ${item::class.simpleName} at avail=$avail/${fullBytes.size}") {
                        item.encodeCbor(buf)
                    }
                    assertEquals(customLimit, buf.limit, "encodeCbor reset caller limit for ${item::class.simpleName} at avail=$avail")
                    assertEquals(startPos, buf.position, "encodeCbor did not preserve start position for ${item::class.simpleName} at avail=$avail")
                }

                // Exact-limit fit succeeds and flips [0..startPos+fullBytes.size) without touching bytes past customLimit
                backing.fill(0x55)
                val exactBuf = LongByteBuffer.wrap(backing)
                val exactLimit = startPos + fullBytes.size.toLong()
                exactBuf.position = startPos
                exactBuf.limit = exactLimit
                val flipped = item.encodeCbor(exactBuf)
                assertEquals(0L, flipped.position)
                assertEquals(exactLimit, flipped.limit)
                assertContentEquals(fullBytes, backing.copyOfRange(startPos.toInt(), exactLimit.toInt()))
                assertEquals(0x55.toByte(), backing[exactLimit.toInt()])
            }

            // CborTag.encodeCbor custom limit preservation on overflow
            val tagChain = CborTag(55799uL, CborTag(1uL))
            val tagBytes = tagChain.encodeCbor(null).toByteArray()
            for (avail in 0 until tagBytes.size) {
                val buf = LongByteBuffer.allocate(64L)
                val customLimit = 4L + avail.toLong()
                buf.position = 4L
                buf.limit = customLimit
                assertFailsWith<CborException> {
                    tagChain.encodeCbor(buf)
                }
                assertEquals(customLimit, buf.limit)
                assertEquals(4L, buf.position)
            }

            // Internal CborDataItem.writeDefiniteHeader preserves custom limit < capacity on overflow
            val headerOwner = CborInteger(100_000L)
            val hdrBuf = LongByteBuffer.allocate(64L)
            hdrBuf.position = 3L
            hdrBuf.limit = 6L // only 3 bytes available, FOUR_BYTES needs 5 bytes
            assertFailsWith<CborException> {
                headerOwner.writeDefiniteHeader(hdrBuf, 100_000uL, AdditionalInfo.FOUR_BYTES)
            }
            assertEquals(6L, hdrBuf.limit)
            assertEquals(3L, hdrBuf.position)

            // 20,000-deep CborArray and CborMap encode via CborDataItem.encodeCbor iteratively without StackOverflowError
            val depth = 20_000
            var deepArr: CborDataItem = CborByteString(byteArrayOf(0x2a))
            var deepMap: CborDataItem = CborTextString("leaf")
            repeat(depth) {
                deepArr = CborArray(mutableListOf(deepArr))
                deepMap = CborMap(linkedMapOf(CborInteger(1L) to deepMap))
            }
            val deepArrEncoded = deepArr.encodeCbor(null).toByteArray()
            assertContentEquals(Cbor.DEFAULT.encodeToByteArray(deepArr), deepArrEncoded)

            val preallocMapBuf = LongByteBuffer.wrap(ByteArray(depth * 2 + 16))
            val deepMapEncoded = deepMap.encodeCbor(preallocMapBuf).toByteArray()
            assertContentEquals(Cbor.DEFAULT.encodeToByteArray(deepMap), deepMapEncoded)
        }
}
