package technology.westberg.kotlinx.cbor

import com.sun.management.ThreadMXBean
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PagedSlabStreamMaterializerTest {
    @Test
    fun `CborParser contains zero legacy DeferredNode BuildStep PipeTreeFrame WireSpool or ring-pinning helpers`() {
        val forbiddenClassTokens =
            listOf(
                "DeferredNode",
                "DeferredTag",
                "PipeTreeFrame",
                "SliceTreeFrame",
                "BuildStep",
                "ActiveTreeSpool",
                "WireSpool",
            )
        val nestedNames = CborParser::class.java.declaredClasses.map { it.name }
        for (nested in nestedNames) {
            for (forbidden in forbiddenClassTokens) {
                assertFalse(
                    nested.contains(forbidden),
                    "Legacy two-pass or doubling spool class '$forbidden' must not exist in $nested",
                )
            }
        }

        val forbiddenMethodTokens =
            listOf(
                "spoolRemainingSubtree",
                "parseSpooledSegment",
                "materializeDeferred",
                "retainWindowRange",
            )
        for (method in CborParser::class.java.declaredMethods) {
            for (forbidden in forbiddenMethodTokens) {
                assertFalse(
                    method.name.contains(forbidden),
                    "Legacy method '$forbidden' must not exist on CborParser: $method",
                )
            }
        }
    }

    @Test
    fun `single-pass streamed map decoding handles REJECT KEEP_FIRST OVERWRITE_WITH_LAST and KEEP_ALL across chunk boundaries`(): Unit =
        runBlocking {
            // Map with duplicate scalar key (1 encoded as 0x01 and non-preferred 0x18 0x01)
            // and duplicate container key ([10, "k"] twice) plus unique key ("z" -> 99):
            // {_
            //   01: "first-1",
            //   82 0a 61 6b: [1],
            //   18 01: "second-1",
            //   82 0a 61 6b: [2, 3],
            //   61 7a: 18 63
            // }
            val duplicateMapBytes =
                ByteArrayOutputStream().apply {
                    write(0xbf) // indefinite map
                    // entry 0: 1 -> "first-1"
                    write(0x01)
                    write("6766697273742d31".hexToByteArray())
                    // entry 1: [10, "k"] -> [1]
                    write("820a616b8101".hexToByteArray())
                    // entry 2 (duplicate key 1 at offset 16, first byte 0x18): 1 -> "second-1"
                    write("1801".hexToByteArray())
                    write("687365636f6e642d31".hexToByteArray())
                    // entry 3 (duplicate container key [10, "k"]): [10, "k"] -> [2, 3]
                    write("820a616b820203".hexToByteArray())
                    // entry 4: "z" -> 99
                    write("617a1863".hexToByteArray())
                    write(0xff)
                }.toByteArray()

            suspend fun decodeOverChunkedPipe(
                bytes: ByteArray,
                chunkStep: Int,
                config: CborDecoderConfig,
            ): CborDataItem =
                coroutineScope {
                    val pipe = CborBytePipe(capacity = 64L)
                    val writer =
                        launch {
                            var off = 0
                            while (off < bytes.size) {
                                val n = minOf(chunkStep, bytes.size - off)
                                pipe.write(bytes, off, n)
                                off += n
                            }
                            pipe.close()
                        }
                    val parser = CborParser(pipe, config)
                    val item = parser.readDataItem()
                    writer.join()
                    item
                }

            for (chunkStep in listOf(1, 3, 17, duplicateMapBytes.size)) {
                // 1. REJECT
                val rejectErr =
                    assertFailsWith<CborException> {
                        decodeOverChunkedPipe(
                            duplicateMapBytes,
                            chunkStep,
                            CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT),
                        )
                    }
                assertEquals(16L, rejectErr.offset)
                assertEquals(0x18, rejectErr.offendingByte)

                // 2. KEEP_FIRST
                val keepFirst =
                    decodeOverChunkedPipe(
                        duplicateMapBytes,
                        chunkStep,
                        CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_FIRST),
                    ) as CborMap
                assertEquals(3, keepFirst.size)
                assertEquals("first-1", (keepFirst[CborInteger(1)] as CborTextString).value)
                val containerKey = CborArray(mutableListOf<CborDataItem>(CborInteger(10), CborTextString("k")))
                assertEquals(1, (keepFirst[containerKey] as CborArray).size)
                assertEquals(99L, (keepFirst[CborTextString("z")] as CborInteger).value.toLong())
                assertContentEquals(duplicateMapBytes, Cbor.rawBytesOrNull(keepFirst))

                // 3. OVERWRITE_WITH_LAST
                val overwrite =
                    decodeOverChunkedPipe(
                        duplicateMapBytes,
                        chunkStep,
                        CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST),
                    ) as CborMap
                assertEquals(3, overwrite.size)
                assertEquals("second-1", (overwrite[CborTextString("z")] ?: overwrite[CborInteger(1)] as CborTextString).let { (overwrite[CborInteger(1)] as CborTextString).value })
                assertEquals(2, (overwrite[containerKey] as CborArray).size)
                assertEquals(99L, (overwrite[CborTextString("z")] as CborInteger).value.toLong())
                // First key order preserved: 1, [10, "k"], "z"
                assertEquals(listOf<CborDataItem>(CborInteger(1), containerKey, CborTextString("z")), overwrite.keys.toList())
                assertContentEquals(duplicateMapBytes, Cbor.rawBytesOrNull(overwrite))

                // 4. KEEP_ALL
                val keepAll =
                    decodeOverChunkedPipe(
                        duplicateMapBytes,
                        chunkStep,
                        CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL),
                    ) as CborMap
                assertEquals(3, keepAll.size)
                assertEquals("second-1", (keepAll[CborInteger(1)] as CborTextString).value)
                assertEquals(5, keepAll.entryPairs.size)
                assertContentEquals(duplicateMapBytes, Cbor.rawBytesOrNull(keepAll))
                // Even after invalidating raw wire via a child mutation, KEEP_ALL re-encodes all 5 raw entry pairs!
                (keepAll[containerKey] as CborArray).add(CborInteger(4))
                assertNull(Cbor.rawBytesOrNull(keepAll))
                val reencodedKeepAll = Cbor.encodeToByteArray(keepAll, CborEncoderConfig(allowDuplicateMapKeys = true))
                val reparsedKeepAll =
                    Cbor.decodeFull(
                        reencodedKeepAll,
                        CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL),
                    ) as CborMap
                assertEquals(5, reparsedKeepAll.entryPairs.size)
            }
        }

    @Test
    fun `multi-slab items answer encodedSize diagnostic widths and re-encode in O(1) without coalescing and coalesce lazily`(): Unit =
        runBlocking {
            // Construct a >230 KiB document (spanning 4 x 64 KiB slabs) with non-preferred widths:
            // #6.55799_8( [4_4: bigMap(~80 KiB), bigDefiniteBytes(75 KiB), bigDefiniteText(74 KiB), chunkedBytes(~70 KiB)] )
            val bigBytesPayload = ByteArray(75_000) { ((it * 73 + 11) and 0xff).toByte() }
            val bigTextPayload = "λ".repeat(37_000) // 74,000 UTF-8 bytes
            val bigTextUtf8 = bigTextPayload.encodeToByteArray()
            val chunk1 = ByteArray(35_000) { ((it * 19) and 0xff).toByte() }
            val chunk2 = ByteArray(35_500) { ((it * 29 + 3) and 0xff).toByte() }

            val wire =
                ByteArrayOutputStream().apply {
                    // 9-byte non-preferred tag 55799: db 00 00 00 00 00 00 d9 f7
                    write("db000000000000d9f7".hexToByteArray())
                    // 5-byte non-preferred array(4): 9a 00 00 00 04
                    write("9a00000004".hexToByteArray())

                    // Element 0: 5-byte non-preferred map(3) > 80 KiB total
                    write("ba00000003".hexToByteArray())
                    // key 0 (non-preferred 2-byte uint 19 00 00) -> 40 KiB byte string
                    write("1900005a00009c40".hexToByteArray())
                    write(ByteArray(40_000) { (it and 0xff).toByte() })
                    // key 1 -> 42 KiB byte string (crosses first 64 KiB slab boundary!)
                    write("015a0000a410".hexToByteArray())
                    write(ByteArray(42_000) { ((it * 7) and 0xff).toByte() })
                    // key 2 -> nested array [1, 2, 3] (single-slab child inside slab 1)
                    write("0283010203".hexToByteArray())

                    // Element 1: 75 KiB definite byte string
                    write("5a000124f8".hexToByteArray())
                    write(bigBytesPayload)

                    // Element 2: 74 KiB definite text string
                    write("7a00012110".hexToByteArray())
                    write(bigTextUtf8)

                    // Element 3: ~70.5 KiB indefinite byte string with 2 chunks
                    write(0x5f)
                    write("5988b8".hexToByteArray())
                    write(chunk1)
                    write("598aac".hexToByteArray())
                    write(chunk2)
                    write(0xff)
                }.toByteArray()

            assertTrue(wire.size > 290_000, "Expected >4 slabs (>262 KiB), got ${wire.size}")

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
            val parser = CborParser(pipe)
            val root = parser.readDataItem() as CborArray
            writer.join()
            assertEquals(0, pipe.ringReplacementCount)

            val bigMap = root[0] as CborMap
            val smallNestedArray = bigMap[CborInteger(2)] as CborArray
            val bigDefiniteBytes = root[1] as CborByteString
            val bigDefiniteText = root[2] as CborTextString
            val bigChunkedBytes = root[3] as CborByteString

            // Multi-slab descriptors are stored directly without eager coalescing
            assertTrue(root.hasRawWire)
            assertTrue(root.isMultiSlabRawWire(), "Root >290 KiB array must use MultiSlabSlice")
            assertTrue(bigMap.isMultiSlabRawWire(), "82 KiB map must use MultiSlabSlice")
            assertTrue(bigDefiniteBytes.isMultiSlabRawWire(), "75 KiB byte string must use MultiSlabSlice")
            assertTrue(bigDefiniteText.isMultiSlabRawWire(), "74 KiB text string must use MultiSlabSlice")
            assertTrue(bigChunkedBytes.isMultiSlabRawWire(), "70.5 KiB chunked byte string must use MultiSlabSlice")
            assertFalse(smallNestedArray.isMultiSlabRawWire(), "5-byte nested array within one slab must be single-slab MemorySegment")

            // O(1) encodedSize() must NOT coalesce MultiSlabSlice
            assertEquals(wire.size.toULong(), root.encodedSize())
            assertEquals(9L, root.tag!!.rawByteSizeOrNull())
            assertTrue(root.isMultiSlabRawWire(), "encodedSize() must not coalesce root MultiSlabSlice")
            assertTrue(bigMap.isMultiSlabRawWire(), "encodedSize() must not coalesce map MultiSlabSlice")

            // O(1) diagnostic width indicators on containers/tags must NOT coalesce container MultiSlabSlice
            val smallDiag =
                CborArray.trusted(mutableListOf<CborDataItem>(smallNestedArray), root.tag, root.rawWireOrNull()!!, chunked = false)
                    .toDiagnosticString()
            assertTrue(smallDiag.startsWith("55799_3([_2 "), "Expected _3 tag width and _2 array width indicators, got: $smallDiag")
            assertTrue(root.isMultiSlabRawWire(), "Diagnostic width check must not coalesce MultiSlabSlice")

            // Streaming CborGenerator re-encodes MultiSlabSlice segments directly without coalescing!
            val streamedOut = ByteArrayOutputStream(wire.size)
            coroutineScope {
                val outPipe = CborBytePipe(capacity = CborBytePipe.DEFAULT_CAPACITY)
                val reader =
                    launch {
                        outPipe.asByteBufferFlow().collect { chunk ->
                            streamedOut.write(chunk.toByteArray())
                        }
                    }
                val gen = CborGenerator(outPipe)
                gen.writeDataItem(root)
                gen.closeSuspend()
                outPipe.close()
                reader.join()
            }
            assertContentEquals(wire, streamedOut.toByteArray())
            assertTrue(root.isMultiSlabRawWire(), "CborGenerator must stream MultiSlabSlice segments without coalescing")

            // Inspecting payload / raw bytes lazily coalesces only the inspected items and matches wire bytes identically
            assertContentEquals(bigBytesPayload, bigDefiniteBytes.toByteArray())
            assertFalse(bigDefiniteBytes.isMultiSlabRawWire(), "Reading toByteArray() lazily coalesces definite byte string")
            assertEquals(bigTextPayload, bigDefiniteText.value)
            assertFalse(bigDefiniteText.isMultiSlabRawWire(), "Reading .value lazily coalesces definite text string")
            assertTrue(root.isMultiSlabRawWire(), "Coalescing children must not coalesce root")

            val rootRaw = Cbor.rawBytesOrNull(root)
            assertNotNull(rootRaw)
            assertContentEquals(wire, rootRaw)
            assertFalse(root.isMultiSlabRawWire(), "Cbor.rawBytesOrNull(root) lazily coalesces root MultiSlabSlice")
        }

    @Test
    fun `readCurrentDataItem over pipe materializes scalars tags strings and multi-slab containers across slab boundaries`(): Unit =
        runBlocking {
            // Item 0: 65,530-byte array so the next scalar/tag/container straddles the 65,536-byte slab boundary!
            val padPayload = ByteArray(65_520) { (it and 0xff).toByte() }
            // Item 1: tagged 9-byte integer straddling the first 65,536-byte slab boundary
            // Item 2: multi-slab map materialized via nextToken() (START_MAP) + readCurrentDataItem()
            // Item 3: multi-slab definite byte string materialized via nextToken() (BYTE_STRING) + readCurrentDataItem()
            val bigDefinite = ByteArray(70_000) { ((it * 13) and 0xff).toByte() }
            val mapVal = ByteArray(70_000) { ((it * 5 + 1) and 0xff).toByte() }

            val streamBytes =
                ByteArrayOutputStream().apply {
                    // Item 0: 0x81 + 0x59 0xfff0 (65,520) + 65,520 payload bytes = 65,524 bytes
                    write(0x81)
                    write("59fff0".hexToByteArray())
                    write(padPayload)
                    // Item 1: #6.1000(#6.1001(#6.1002(#6.1003(0x0102030405060708)))) -> 21 bytes straddling 65,536!
                    write("d903e8d903e9d903ead903eb1b0102030405060708".hexToByteArray())
                    // Item 2: #6.42({ "big": <70_000B> })
                    write("d82aa1636269675a00011170".hexToByteArray())
                    write(mapVal)
                    // Item 3: <70_000B definite byte string>
                    write("5a00011170".hexToByteArray())
                    write(bigDefinite)
                }.toByteArray()

            val pipe = CborBytePipe(capacity = 8_192L)
            val writer =
                launch(Dispatchers.Default) {
                    var off = 0
                    while (off < streamBytes.size) {
                        val step = minOf(509, streamBytes.size - off)
                        pipe.write(streamBytes, off, step)
                        off += step
                    }
                    pipe.close()
                }

            val parser = CborParser(pipe)
            // Item 0 via readDataItem
            val item0 = parser.readDataItem() as CborArray
            assertEquals(1, item0.size)

            // Item 1: advance through 4 TAG tokens to UNSIGNED_INTEGER, then readCurrentDataItem() across 65,536 slab boundary
            repeat(4) {
                assertEquals(CborTokenType.TAG, parser.nextToken())
            }
            assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
            val item1 = parser.readCurrentDataItem() as CborInteger
            assertEquals(1003uL, item1.tag?.ulongValue)
            assertEquals(0x0102030405060708L, item1.value.toLong())
            assertContentEquals("d903e8d903e9d903ead903eb1b0102030405060708".hexToByteArray(), Cbor.rawBytesOrNull(item1))

            // Item 2: advance through TAG to START_MAP, then readCurrentDataItem() for >70 KiB map
            assertEquals(CborTokenType.TAG, parser.nextToken())
            assertEquals(CborTokenType.START_MAP, parser.nextToken())
            val item2 = parser.readCurrentDataItem() as CborMap
            assertEquals(42uL, item2.tag?.ulongValue)
            assertTrue(item2.isMultiSlabRawWire())
            assertContentEquals(mapVal, (item2[CborTextString("big")] as CborByteString).toByteArray())

            // Item 3: advance to BYTE_STRING, then readCurrentDataItem() for >70 KiB definite byte string
            assertEquals(CborTokenType.BYTE_STRING, parser.nextToken())
            val item3 = parser.readCurrentDataItem() as CborByteString
            assertTrue(item3.isMultiSlabRawWire())
            assertContentEquals(bigDefinite, item3.toByteArray())

            assertNull(parser.nextToken())
            writer.join()
            assertEquals(0, pipe.ringReplacementCount)
        }

    @Test
    fun `mutating subtrees invalidates both uncoalesced MultiSlabSlice descriptors and coalesced MemorySegment slices`(): Unit =
        runBlocking {
            val largeBlob = ByteArray(80_000) { ((it * 41) and 0xff).toByte() }
            val wire =
                ByteArrayOutputStream().apply {
                    write("d82a82".hexToByteArray()) // #6.42([outerMap, untouchedSibling])
                    write("a2".hexToByteArray()) // { "blob": <80 KiB>, "nested": [10, 20] }
                    write("64626c6f625a00013880".hexToByteArray())
                    write(largeBlob)
                    write("666e6573746564820a14".hexToByteArray())
                    write("820102".hexToByteArray()) // untouchedSibling = [1, 2]
                }.toByteArray()

            suspend fun decodeFresh(): CborArray =
                coroutineScope {
                    val pipe = CborBytePipe(capacity = CborBytePipe.DEFAULT_CAPACITY)
                    val writer =
                        launch {
                            pipe.write(wire)
                            pipe.close()
                        }
                    val decoded = CborParser(pipe).readDataItem() as CborArray
                    writer.join()
                    decoded
                }

            // Case A: Mutate while root & outerMap are still uncoalesced MultiSlabSlice descriptors
            val rootA = decodeFresh()
            val outerMapA = rootA[0] as CborMap
            val nestedA = outerMapA[CborTextString("nested")] as CborArray
            val siblingA = rootA[1] as CborArray
            val peerA = rootA.copyWithTag(CborTag(99uL))
            assertTrue(rootA.isMultiSlabRawWire())
            assertTrue(outerMapA.isMultiSlabRawWire())
            assertTrue(peerA.isMultiSlabRawWire())

            nestedA.add(CborInteger(30))

            assertFalse(nestedA.hasRawWire)
            assertFalse(outerMapA.hasRawWire)
            assertFalse(outerMapA.isMultiSlabRawWire())
            assertFalse(rootA.hasRawWire)
            assertFalse(rootA.isMultiSlabRawWire())
            assertFalse(peerA.hasRawWire)
            assertNull(Cbor.rawSliceOrNull(rootA))
            assertNull(Cbor.rawSliceOrNull(outerMapA))
            assertNull(Cbor.rawSliceOrNull(peerA))
            // Untouched sibling retains its wire slice
            assertContentEquals("820102".hexToByteArray(), Cbor.rawBytesOrNull(siblingA))
            val reparsedA = Cbor.decodeFull(Cbor.encodeToByteArray(rootA)) as CborArray
            assertEquals(3, ((reparsedA[0] as CborMap)[CborTextString("nested")] as CborArray).size)

            // Case B: Coalesce root & outerMap first, then mutate deep child
            val rootB = decodeFresh()
            val outerMapB = rootB[0] as CborMap
            val nestedB = outerMapB[CborTextString("nested")] as CborArray
            val peerB = rootB.copyWithTag(CborTag(100uL))
            assertContentEquals(wire, Cbor.rawBytesOrNull(rootB))
            assertNotNull(Cbor.rawBytesOrNull(outerMapB))
            assertFalse(rootB.isMultiSlabRawWire())
            assertTrue(rootB.hasRawWire)

            nestedB.add(CborInteger(40))

            assertFalse(nestedB.hasRawWire)
            assertFalse(outerMapB.hasRawWire)
            assertFalse(rootB.hasRawWire)
            assertFalse(peerB.hasRawWire)
            assertNull(Cbor.rawSliceOrNull(rootB))
            assertNull(Cbor.rawSliceOrNull(outerMapB))
            assertNull(Cbor.rawSliceOrNull(peerB))
        }

    @Test
    fun `streaming 10000 sequence maps over 16 KiB CborChannel triggers zero ring replacements and keeps allocation within one slab copy`(): Unit =
        runBlocking {
            val itemCount = 10_000
            val sequenceBytes = buildSequenceMaps(itemCount)
            val nestedWorkloadBytes = buildNestedMapsTextBytes(itemCount)

            // 1. Stream 10,000 sequence maps over a 16 KiB CborChannel while retaining all 10,000 items
            val seqChannel = CborChannel(bufferSize = 16_384L)
            val retainedItems = ArrayList<CborDataItem>(itemCount)
            coroutineScope {
                val writer =
                    launch(Dispatchers.Default) {
                        seqChannel.write(LongByteBuffer.wrap(sequenceBytes))
                        seqChannel.close()
                    }
                seqChannel.asCborDataItemFlow().toList(retainedItems)
                writer.join()
            }
            assertEquals(itemCount, retainedItems.size)
            assertEquals(
                0,
                seqChannel.bytePipe.ringReplacementCount,
                "Expected zero ring-array replacements in LongCircularByteBuffer.prepareWrite",
            )
            // Spot-check first, middle, and last retained wire slices
            val reencodedAll = ByteArrayOutputStream(sequenceBytes.size)
            for (item in retainedItems) {
                val raw = Cbor.rawBytesOrNull(item)
                assertNotNull(raw)
                reencodedAll.write(raw)
            }
            assertContentEquals(sequenceBytes, reencodedAll.toByteArray())

            // 2. Verify single-thread allocation on nested-maps-text-bytes(10000) is within one slab copy of slice parser
            val mxBean =
                (ManagementFactory.getThreadMXBean() as? ThreadMXBean)
                    ?.takeIf { it.isThreadAllocatedMemorySupported }
            if (mxBean != null) {
                if (!mxBean.isThreadAllocatedMemoryEnabled) {
                    mxBean.isThreadAllocatedMemoryEnabled = true
                }
                val tid = Thread.currentThread().threadId()

                fun allocNow(): Long = mxBean.getThreadAllocatedBytes(tid)

                // Warmup JIT across multiple iterations per round (matching CborBenchmark methodology)
                val warmupRounds = 6
                val measureRounds = 7
                val iterationsPerRound = 5
                val totalRounds = warmupRounds + measureRounds

                val sliceAllocs = LongArray(measureRounds)
                val sliceNanos = LongArray(measureRounds)
                val preChannelAllocs = LongArray(measureRounds)
                val preChannelNanos = LongArray(measureRounds)
                val boundedChannelAllocs = LongArray(measureRounds)
                val boundedChannelNanos = LongArray(measureRounds)
                val boundedSeqNanos = LongArray(measureRounds)

                for (r in 0 until totalRounds) {
                    val mIdx = r - warmupRounds
                    run {
                        val a0 = allocNow()
                        val t0 = System.nanoTime()
                        repeat(iterationsPerRound) {
                            val root = CborParser.fromBytes(nestedWorkloadBytes).readDataItemBlocking() as CborArray
                            check(root.size == itemCount)
                        }
                        val dt = (System.nanoTime() - t0) / iterationsPerRound
                        val da = (allocNow() - a0) / iterationsPerRound
                        if (mIdx >= 0) {
                            sliceNanos[mIdx] = dt
                            sliceAllocs[mIdx] = da
                        }
                    }
                    run {
                        val preCh = CborChannel(nestedWorkloadBytes.size.toLong() * (iterationsPerRound + 1))
                        // Materialize lazy pipe/parser before measuring per-iteration write+read allocation
                        preCh.bytePipe
                        preCh.parser()
                        val buf = ByteBuffer.wrap(nestedWorkloadBytes)
                        val a0 = allocNow()
                        val t0 = System.nanoTime()
                        repeat(iterationsPerRound) {
                            buf.rewind()
                            preCh.write(buf)
                            val root = preCh.read() as CborArray
                            check(root.size == itemCount)
                        }
                        val dt = (System.nanoTime() - t0) / iterationsPerRound
                        val da = (allocNow() - a0) / iterationsPerRound
                        if (mIdx >= 0) {
                            preChannelNanos[mIdx] = dt
                            preChannelAllocs[mIdx] = da
                        }
                    }
                    run {
                        val bndCh = CborChannel(CborBytePipe.DEFAULT_CAPACITY)
                        // Materialize lazy pipe/parser before measuring per-iteration write+read allocation
                        bndCh.bytePipe
                        bndCh.parser()
                        val buf = ByteBuffer.wrap(nestedWorkloadBytes)
                        val a0 = allocNow()
                        val t0 = System.nanoTime()
                        repeat(iterationsPerRound) {
                            coroutineScope {
                                val w =
                                    launch(start = CoroutineStart.UNDISPATCHED) {
                                        buf.rewind()
                                        while (buf.hasRemaining()) {
                                            val wrote = bndCh.bytePipe.tryWriteAvailable(buf)
                                            if (wrote == 0) bndCh.bytePipe.awaitWritableOrClosed()
                                        }
                                    }
                                val root = bndCh.read() as CborArray
                                w.join()
                                check(root.size == itemCount)
                            }
                        }
                        val dt = (System.nanoTime() - t0) / iterationsPerRound
                        val da = (allocNow() - a0) / iterationsPerRound
                        assertEquals(0, bndCh.bytePipe.ringReplacementCount)
                        if (mIdx >= 0) {
                            boundedChannelNanos[mIdx] = dt
                            boundedChannelAllocs[mIdx] = da
                        }
                    }
                    run {
                        val seqCh = CborChannel(CborBytePipe.DEFAULT_CAPACITY)
                        val buf = ByteBuffer.wrap(sequenceBytes)
                        val t0 = System.nanoTime()
                        repeat(iterationsPerRound) {
                            seqCh.reset()
                            coroutineScope {
                                val w =
                                    launch(start = CoroutineStart.UNDISPATCHED) {
                                        buf.rewind()
                                        while (buf.hasRemaining()) {
                                            val wrote = seqCh.bytePipe.tryWriteAvailable(buf)
                                            if (wrote == 0) seqCh.bytePipe.awaitWritableOrClosed()
                                        }
                                        seqCh.close()
                                    }
                                var count = 0
                                while (seqCh.parser().readDataItemOrNull() != null) {
                                    count++
                                }
                                w.join()
                                check(count == itemCount)
                            }
                        }
                        val dt = (System.nanoTime() - t0) / iterationsPerRound
                        assertEquals(0, seqCh.bytePipe.ringReplacementCount)
                        if (mIdx >= 0) {
                            boundedSeqNanos[mIdx] = dt
                        }
                    }
                }

                sliceAllocs.sort()
                sliceNanos.sort()
                preChannelAllocs.sort()
                preChannelNanos.sort()
                boundedChannelAllocs.sort()
                boundedChannelNanos.sort()
                boundedSeqNanos.sort()

                val mid = measureRounds / 2
                val medSliceAlloc = sliceAllocs[mid]
                val medPreAlloc = preChannelAllocs[mid]
                val medBndAlloc = boundedChannelAllocs[mid]
                val medSliceNs = sliceNanos[mid]
                val medPreNs = preChannelNanos[mid]
                val medBndNs = boundedChannelNanos[mid]
                val medSeqNs = boundedSeqNanos[mid]

                fun mibPerSec(
                    bytes: Int,
                    ns: Long,
                ): String = String.format(Locale.ROOT, "%.2f", bytes.toDouble() * 1e9 / ns / (1024.0 * 1024.0))

                println(
                    "BENCHMARK_METRICS nested-maps-text-bytes($itemCount) bytes=${nestedWorkloadBytes.size}: " +
                        "sliceAlloc=$medSliceAlloc (${String.format(Locale.ROOT, "%.2f", medSliceAlloc / 1e6)} MB, ${mibPerSec(nestedWorkloadBytes.size, medSliceNs)} MiB/s), " +
                        "channelPreAlloc=$medPreAlloc (${String.format(Locale.ROOT, "%.2f", medPreAlloc / 1e6)} MB, ${mibPerSec(nestedWorkloadBytes.size, medPreNs)} MiB/s), " +
                        "channelBoundedAlloc=$medBndAlloc (${String.format(Locale.ROOT, "%.2f", medBndAlloc / 1e6)} MB, ${mibPerSec(nestedWorkloadBytes.size, medBndNs)} MiB/s), " +
                        "seqBounded=${mibPerSec(sequenceBytes.size, medSeqNs)} MiB/s",
                )

                // Wire slabs add 1x payload rounded up to 64 KiB slabs (~1.97 MB for 1.91 MB payload).
                // Allow a tight 512 KiB slack for coroutine/pager metadata; previously this was ~47.10 MB (>25 MB above slice!).
                val maxAllowedExtra = nestedWorkloadBytes.size.toLong() + 512_000L
                assertTrue(
                    medPreAlloc <= medSliceAlloc + maxAllowedExtra,
                    "Expected pre-sized CborChannel allocation ($medPreAlloc B) within one slab copy of slice ($medSliceAlloc B + $maxAllowedExtra B)",
                )
                assertTrue(
                    medBndAlloc <= medSliceAlloc + maxAllowedExtra,
                    "Expected 16 KiB CborChannel allocation ($medBndAlloc B) within one slab copy of slice ($medSliceAlloc B + $maxAllowedExtra B)",
                )
            }
        }

    private fun ByteArrayOutputStream.writeHeader(
        major: Int,
        value: Long,
    ) {
        val width =
            when {
                value < 24 -> 0
                value <= 0xff -> 1
                value <= 0xffff -> 2
                value <= 0xffffffffL -> 4
                else -> 8
            }
        val info =
            when (width) {
                0 -> value.toInt()
                1 -> 24
                2 -> 25
                4 -> 26
                else -> 27
            }
        write((major shl 5) or info)
        for (shift in (width - 1) * 8 downTo 0 step 8) {
            write((value ushr shift).toInt() and 0xff)
        }
    }

    private fun buildNestedMapsTextBytes(size: Int): ByteArray {
        val output = ByteArrayOutputStream()
        output.writeHeader(4, size.toLong())
        val text = "CBOR benchmark: café λ 日本語".toByteArray(Charsets.UTF_8)
        val payload = ByteArray(128) { (it * 31).toByte() }
        repeat(size) { index ->
            output.writeMapItem(index, text, payload)
        }
        return output.toByteArray()
    }

    private fun buildSequenceMaps(size: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val text = "CBOR benchmark: café λ 日本語".toByteArray(Charsets.UTF_8)
        val payload = ByteArray(128) { (it * 31).toByte() }
        repeat(size) { index ->
            output.writeMapItem(index, text, payload)
        }
        return output.toByteArray()
    }

    private fun ByteArrayOutputStream.writeMapItem(
        index: Int,
        text: ByteArray,
        payload: ByteArray,
    ) {
        writeHeader(5, 4)
        writeHeader(0, 0)
        writeHeader(0, index.toLong())
        writeHeader(0, 1)
        writeHeader(3, text.size.toLong())
        write(text)
        writeHeader(0, 2)
        writeHeader(2, payload.size.toLong())
        write(payload)
        writeHeader(0, 3)
        writeHeader(4, 2)
        writeHeader(4, 2)
        writeHeader(0, index.toLong())
        writeHeader(1, index.toLong())
        writeHeader(4, 0)
    }
}
