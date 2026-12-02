package technology.westberg.kotlinx.cbor

import com.sun.management.ThreadMXBean
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborDiagnosticNotation
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.lang.management.ManagementFactory
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CanonicalScratchAndPooledStagingTest {
    private object NullOutputStream : OutputStream() {
        override fun write(b: Int) {}

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {}
    }

    private fun encodeAcrossAllSinks(
        item: CborDataItem,
        config: CborEncoderConfig,
        chunkSize: Int = CborBytePipe.DEFAULT_CHUNK_SIZE,
    ): ByteArray {
        val expected = Cbor.encodeToByteArray(item, config)

        val viaToByteArray =
            CborGenerator.toByteArray(config = config, chunkSize = maxOf(CborGenerator.MIN_CHUNK_SIZE, chunkSize)) {
                writeDataItemBlocking(item)
            }
        assertContentEquals(expected, viaToByteArray, "forByteArray/toByteArray mismatch for $config")

        val outBaos = ByteArrayOutputStream()
        CborGenerator.toOutputStream(outBaos, config = config, chunkSize = maxOf(CborGenerator.MIN_CHUNK_SIZE, chunkSize)).use { gen ->
            gen.writeDataItemBlocking(item)
        }
        assertContentEquals(expected, outBaos.toByteArray(), "toOutputStream mismatch for $config")

        val targetBuf = LongByteBuffer.allocate(maxOf(64L, expected.size.toLong() + 64L))
        CborGenerator.toBuffer(targetBuf, config = config, chunkSize = maxOf(CborGenerator.MIN_CHUNK_SIZE, chunkSize)).use { gen ->
            gen.writeDataItemBlocking(item)
        }
        targetBuf.flip()
        val bufBytes = targetBuf.toByteArray()
        assertContentEquals(expected, bufBytes, "toBuffer mismatch for $config")

        val viaSuspendPipe =
            runBlocking {
                val pipe = CborBytePipe(capacity = 256L)
                coroutineScope {
                    val writer =
                        launch {
                            CborGenerator(
                                pipe = pipe,
                                config = config,
                                chunkSize = maxOf(CborGenerator.MIN_CHUNK_SIZE, chunkSize),
                                closePipeOnClose = true,
                            ).use { gen ->
                                gen.writeDataItem(item)
                            }
                        }
                    val collected = ByteArrayOutputStream()
                    val tmp = ByteArray(64)
                    while (true) {
                        val n = pipe.readAvailable(tmp, 0, tmp.size)
                        if (n < 0) break
                        if (n > 0) collected.write(tmp, 0, n)
                    }
                    writer.join()
                    collected.toByteArray()
                }
            }
        assertContentEquals(expected, viaSuspendPipe, "suspend CborBytePipe mismatch for $config")

        val viaChannel =
            runBlocking {
                val ch = CborChannel(encoderConfig = config)
                val collected = ByteArrayOutputStream()
                val reader =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        ch.asByteBufferFlow().collect { bb ->
                            collected.write(bb.toByteArray())
                        }
                    }
                ch.write(item)
                ch.close()
                reader.await()
                collected.toByteArray()
            }
        assertContentEquals(expected, viaChannel, "CborChannel.write mismatch for $config")

        return expected
    }

    @Test
    fun `canonical scratch arena sorts scalar, composite, and over 32 key maps across all map backings and sinks`() {
        for (config in listOf(CborEncoderConfig.CORE_DETERMINISTIC, CborEncoderConfig.LENGTH_FIRST_CANONICAL)) {
            val emptyMap = CborMap(linkedMapOf())
            encodeAcrossAllSinks(emptyMap, config, chunkSize = 32)

            val singletonMap = CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborTextString("only") to CborFloat(-0.0)))
            encodeAcrossAllSinks(singletonMap, config, chunkSize = 32)

            // > 32 keys exercises merge-sort path + slot/byte watermark growth + diverse key types
            val pairs = ArrayList<Pair<CborDataItem, CborDataItem>>(80)
            for (i in 63 downTo 0) {
                val key: CborDataItem =
                    when (i % 8) {
                        0 -> CborInteger(i.toLong() * 200L)
                        1 -> CborInteger(-1L - i.toLong() * 300L)
                        2 -> CborTextString("key-$i-λ-🚀")
                        3 -> CborByteString(ByteArray((i % 12) + 1) { b -> (i + b).toByte() })
                        4 -> CborFloat(if (i == 4) -0.0 else (i * 0.5))
                        5 -> CborArray(mutableListOf(CborInteger(i.toLong()), CborTextString("nested-key-$i")))
                        6 ->
                            CborMap(
                                linkedMapOf<CborDataItem, CborDataItem>(
                                    CborTextString("zz") to CborInteger(i.toLong()),
                                    CborTextString("a") to CborSimpleValue(CborSimpleValueType.TRUE),
                                ),
                            )
                        else -> CborByteString(byteArrayOf(0, 0, 1, 2, 3, 4, 5, 6, 7, 8, i.toByte()), tag = CborTag(2uL))
                    }
                val value: CborDataItem =
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborTextString("beta") to CborTextString("val-$i-café"),
                            CborTextString("a") to CborInteger(i.toLong()),
                        ),
                    )
                pairs.add(key to value)
            }
            pairs.add(CborSimpleValue(CborSimpleValueType.FALSE) to CborInteger(1L))
            pairs.add(CborSimpleValue(CborSimpleValueType.NULL) to CborInteger(2L))
            pairs.add(CborSimpleValue(32u) to CborInteger(3L))

            // 1. Raw entryPairs backing (fromEntries)
            val fromPairs = CborMap.fromEntries(pairs)
            encodeAcrossAllSinks(fromPairs, config, chunkSize = 32)

            // 2. LinkedHashMap backing
            val linked = LinkedHashMap<CborDataItem, CborDataItem>(pairs.size)
            for ((k, v) in pairs) linked[k] = v
            val fromLinked = CborMap(linked)
            encodeAcrossAllSinks(fromLinked, config, chunkSize = 32)

            // 3. Decoded flatKvs backing (decoded from non-canonical wire order)
            val nonCanonicalWire = Cbor.encodeToByteArray(fromPairs, CborEncoderConfig.DEFAULT)
            val decodedFlat = Cbor.decodeFull(nonCanonicalWire)
            encodeAcrossAllSinks(decodedFlat, config, chunkSize = 32)
        }
    }

    @Test
    fun `canonical map preserveEntryOrder and duplicate key diagnostics preserve container paths and unwind cleanly`() {
        val preservePairs =
            listOf<Pair<CborDataItem, CborDataItem>>(
                CborTextString("longer-first") to CborInteger(1L),
                CborTextString("a") to CborInteger(2L),
            )
        val preserved = CborMap.fromEntries(preservePairs, preserveEntryOrder = true)
        val encodedPreserved = encodeAcrossAllSinks(preserved, CborEncoderConfig.CORE_DETERMINISTIC, chunkSize = 32)
        val decodedPreserved = Cbor.decodeFull(encodedPreserved) as CborMap
        assertEquals(listOf(CborTextString("longer-first"), CborTextString("a")), decodedPreserved.keys.toList())

        // Duplicate canonical keys after normalization: 0.0 vs -0.0 and int 5 vs Tag 2(h'0005')
        for (preserve in listOf(false, true)) {
            val dupZeroInner =
                CborMap.fromEntries(
                    listOf(
                        CborFloat(0.0, type = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT) to CborInteger(1L),
                        CborFloat(-0.0, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT) to CborInteger(2L),
                    ),
                    preserveEntryOrder = preserve,
                )
            val rootWithNestedDup =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborTextString("items") to CborArray(mutableListOf(CborInteger(0L), dupZeroInner)),
                    ),
                )

            for (cfg in listOf(CborEncoderConfig.CORE_DETERMINISTIC, CborEncoderConfig.LENGTH_FIRST_CANONICAL)) {
                val syncErr =
                    assertFailsWith<CborException> {
                        CborGenerator.toByteArray(cfg) { writeDataItemBlocking(rootWithNestedDup) }
                    }
                assertTrue(syncErr.message!!.contains("$.items[1]"), "Expected path $.items[1], got: ${syncErr.message}")

                val suspendErr =
                    assertFailsWith<CborException> {
                        runBlocking {
                            val pipe = CborBytePipe(512L)
                            CborGenerator(pipe, cfg, chunkSize = 32, closePipeOnClose = true).use { gen ->
                                gen.writeDataItem(rootWithNestedDup)
                            }
                        }
                    }
                assertTrue(suspendErr.message!!.contains("$.items[1]"), "Expected path $.items[1], got: ${suspendErr.message}")
            }

            val dupBignumRoot =
                CborMap.fromEntries(
                    listOf(
                        CborInteger(5L) to CborTextString("int"),
                        CborByteString(byteArrayOf(0x00, 0x05), tag = CborTag(2uL)) to CborTextString("bignum"),
                    ),
                    preserveEntryOrder = preserve,
                )
            val rootErr =
                assertFailsWith<CborException> {
                    CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                        writeDataItemBlocking(dupBignumRoot)
                    }
                }
            assertTrue(rootErr.message!!.contains("in $"), "Expected root path $, got: ${rootErr.message}")
        }

        // Verify thread-local scratch arena cleanly unwound after exceptions
        val validMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborTextString("z") to CborInteger(10L),
                    CborTextString("a") to CborInteger(20L),
                ),
            )
        encodeAcrossAllSinks(validMap, CborEncoderConfig.CORE_DETERMINISTIC)
    }

    @Test
    fun `CanonicalMapSpool handles definite, indefinite, nested compaction, flush, and duplicate errors`() {
        for (baseCfg in listOf(CborEncoderConfig.CORE_DETERMINISTIC, CborEncoderConfig.LENGTH_FIRST_CANONICAL)) {
            val indefSpoolCfg = baseCfg.copy(definiteLengthsOnly = false)
            val largeBytes = ByteArray(10_000) { (it * 17 + 5).toByte() }
            val out = ByteArrayOutputStream()
            CborGenerator.toOutputStream(out, indefSpoolCfg, chunkSize = 64).use { gen ->
                gen.writeStartArrayBlocking(2)

                // Element 0: definite outer map with nested sorted definite, nested sorted indefinite, and nested unsorted indefinite
                gen.writeStartMapBlocking(4)
                gen.writeFieldNameBlocking("zeta")
                gen.writeByteStringBlocking(largeBytes) // forces spool arena growth

                gen.writeFieldNameBlocking("alreadySortedDef")
                gen.writeStartMapBlocking(2)
                gen.writeFieldNameBlocking("a")
                gen.writeIntBlocking(1)
                gen.writeFieldNameBlocking("bb")
                gen.writeIntBlocking(2)
                gen.writeEndMapBlocking()

                gen.flushBlocking() // flushing while inside canonical spool must be safe

                gen.writeFieldNameBlocking("alreadySortedIndef")
                gen.writeStartIndefiniteMapBlocking()
                gen.writeFieldNameBlocking("x")
                gen.writeIntBlocking(10)
                gen.writeFieldNameBlocking("yy")
                gen.writeIntBlocking(20)
                gen.writeEndMapBlocking()

                gen.writeFieldNameBlocking("unsortedNested")
                gen.writeStartIndefiniteMapBlocking()
                gen.writeFieldNameBlocking("longer")
                gen.writeTextStringBlocking("v1")
                gen.writeFieldNameBlocking("b")
                gen.writeTextStringBlocking("v2")
                gen.writeFieldNameBlocking("a")
                gen.writeTextStringBlocking("v3")
                gen.writeEndMapBlocking()

                gen.writeEndMapBlocking()

                // Element 1: indefinite outer canonical map with alternating integer & complex array keys
                gen.writeStartIndefiniteMapBlocking()
                gen.writeIntBlocking(100)
                gen.writeTextStringBlocking("hundred")
                gen.writeStartArrayBlocking(2)
                gen.writeIntBlocking(1)
                gen.writeIntBlocking(2)
                gen.writeEndArrayBlocking()
                gen.writeBooleanBlocking(true)
                gen.writeIntBlocking(2)
                gen.writeTextStringBlocking("two")
                gen.writeEndMapBlocking()

                gen.writeEndArrayBlocking()
            }

            val streamedBytes = out.toByteArray()
            val decoded = Cbor.decodeFull(streamedBytes)
            val reencoded = Cbor.encodeToByteArray(decoded, baseCfg)
            assertContentEquals(reencoded, streamedBytes)

            // Also test definite-only canonical map spooling directly under baseCfg
            val defBytes =
                CborGenerator.toByteArray(baseCfg, chunkSize = 64) {
                    writeStartMapBlocking(3)
                    writeFieldNameBlocking("zzz")
                    writeIntBlocking(1)
                    writeFieldNameBlocking("nested")
                    writeStartMapBlocking(2)
                    writeFieldNameBlocking("bb")
                    writeIntBlocking(2)
                    writeFieldNameBlocking("a")
                    writeIntBlocking(3)
                    writeEndMapBlocking()
                    writeFieldNameBlocking("id")
                    writeIntBlocking(4)
                    writeEndMapBlocking()
                }
            assertContentEquals(Cbor.encodeToByteArray(Cbor.decodeFull(defBytes), baseCfg), defBytes)
        }

        // Duplicate key inside nested token-streamed canonical map reports container path and unwinds on channel reuse
        val dupErr =
            assertFailsWith<CborException> {
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC.copy(definiteLengthsOnly = false)) {
                    writeStartMapBlocking(1)
                    writeFieldNameBlocking("outer")
                    writeStartIndefiniteMapBlocking()
                    writeFieldNameBlocking("dup")
                    writeIntBlocking(1)
                    writeFieldNameBlocking("other")
                    writeIntBlocking(2)
                    writeFieldNameBlocking("dup")
                    writeIntBlocking(3)
                    writeEndMapBlocking()
                    writeEndMapBlocking()
                }
            }
        assertTrue(dupErr.message!!.contains("$.outer"), "Expected $.outer in error, got: ${dupErr.message}")
    }

    @Test
    fun `pooled 16 KiB staging recycles chunks across 500 writes and preserves toByteArray snapshot safety`() {
        val items =
            (0 until 500).map { i ->
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborTextString("k2") to CborInteger(i.toLong()),
                        CborTextString("a") to CborTextString("value-$i"),
                    ),
                )
            }
        val cfg = CborEncoderConfig.CORE_DETERMINISTIC
        val reusableBuf = LongByteBuffer.allocate(64 * 1024L)

        // Warm up ThreadLocal chunk pool & JIT
        repeat(3) {
            for (item in items) {
                CborGenerator.toOutputStream(NullOutputStream, cfg).use { it.writeDataItemBlocking(item) }
                reusableBuf.clear()
                CborGenerator.toBuffer(reusableBuf, cfg).use { it.writeDataItemBlocking(item) }
            }
        }

        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        val tid = Thread.currentThread().threadId()

        val outAllocBefore = bean.getThreadAllocatedBytes(tid)
        for (item in items) {
            CborGenerator.toOutputStream(NullOutputStream, cfg).use { it.writeDataItemBlocking(item) }
        }
        val outAllocated = bean.getThreadAllocatedBytes(tid) - outAllocBefore
        // Unpooled 500 * 16 KiB would allocate > 8,192,000 B; pooled wrapper objects allocate ~104 KB
        assertTrue(
            outAllocated < 512 * 1024L,
            "Expected pooled toOutputStream 500-item allocations < 512 KiB, got $outAllocated B",
        )

        val bufAllocBefore = bean.getThreadAllocatedBytes(tid)
        for (item in items) {
            reusableBuf.clear()
            CborGenerator.toBuffer(reusableBuf, cfg).use { it.writeDataItemBlocking(item) }
        }
        val bufAllocated = bean.getThreadAllocatedBytes(tid) - bufAllocBefore
        assertTrue(
            bufAllocated < 512 * 1024L,
            "Expected pooled toBuffer 500-item allocations < 512 KiB, got $bufAllocated B",
        )

        // Empty generator snapshot safety before and after close
        val emptyGen = CborGenerator.forByteArray(cfg)
        assertEquals(0, emptyGen.toByteArray().size)
        emptyGen.close()
        assertEquals(0, emptyGen.toByteArray().size)

        // Multi-slab (> 48 KiB) snapshot safety before and after close
        val payload = ByteArray(50_000) { (it * 7 + 1).toByte() }
        val gen = CborGenerator.forByteArray(cfg)
        gen.writeByteStringBlocking(payload)
        val snapBefore1 = gen.toByteArray()
        val expectedSnap = snapBefore1.copyOf()
        snapBefore1[0] = 0x00
        assertContentEquals(expectedSnap, gen.toByteArray())
        gen.close()
        val snapAfter1 = gen.toByteArray()
        assertContentEquals(expectedSnap, snapAfter1)
        snapAfter1[0] = 0x00
        snapAfter1[snapAfter1.lastIndex] = 0x7f
        assertContentEquals(expectedSnap, gen.toByteArray())
    }

    @Test
    fun `two-pass definiteLengthsOnly chunked strings and zero-clone bignum normalization match RFC 8949`() {
        val cfg = CborEncoderConfig.CORE_DETERMINISTIC

        val rawDecodedByteChunk = Cbor.decodeFull(Cbor.encodeToByteArray(CborByteString(byteArrayOf(7, 8, 9)))) as CborByteString
        val chunkedBytes =
            CborByteString(
                chunks =
                    mutableListOf(
                        CborByteString(byteArrayOf()),
                        CborByteString(byteArrayOf(1, 2, 3)),
                        CborByteString(LongByteBuffer.wrap(byteArrayOf(4, 5, 6))),
                        rawDecodedByteChunk,
                    ),
                tag = CborTag(55799uL),
                chunked = true,
            )

        val rawDecodedTextChunk = Cbor.decodeFull(Cbor.encodeToByteArray(CborTextString("-café-"))) as CborTextString
        val chunkedText =
            CborTextString(
                chunks =
                    mutableListOf(
                        CborTextString(""),
                        CborTextString("ascii"),
                        rawDecodedTextChunk,
                        CborTextString("λ-🚀-end"),
                    ),
                chunked = true,
            )

        // Definite & chunked Tag 2 / Tag 3 bignums across zero, <=8B collapse, >8B strip, and outer enclosing tags
        val bignumCases =
            listOf<CborDataItem>(
                CborByteString(byteArrayOf(), tag = CborTag(2uL)),
                CborByteString(byteArrayOf(0, 0, 0), tag = CborTag(3uL)),
                CborByteString(byteArrayOf(0, 0, 0x01, 0x02), tag = CborTag(2uL, tag = CborTag(55799uL))),
                CborByteString(
                    byteArrayOf(0, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte()),
                    tag = CborTag(3uL),
                ),
                CborByteString(
                    byteArrayOf(0, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9),
                    tag = CborTag(2uL, tag = CborTag(55799uL)),
                ),
                CborByteString(
                    chunks =
                        mutableListOf(
                            CborByteString(byteArrayOf(0, 0)),
                            CborByteString(LongByteBuffer.wrap(byteArrayOf(0, 0x12, 0x34))),
                            rawDecodedByteChunk,
                        ),
                    tag = CborTag(2uL),
                    chunked = true,
                ),
                CborByteString(
                    chunks =
                        mutableListOf(
                            CborByteString(byteArrayOf(0, 0, 0x01)),
                            CborByteString(byteArrayOf(2, 3, 4, 5, 6, 7, 8, 9, 10)),
                        ),
                    tag = CborTag(3uL, tag = CborTag(55799uL)),
                    chunked = true,
                ),
            )

        val container =
            CborArray(
                ArrayList<CborDataItem>().apply {
                    add(chunkedBytes)
                    add(chunkedText)
                    addAll(bignumCases)
                },
            )

        encodeAcrossAllSinks(container, cfg, chunkSize = 16)

        // Verify collapsed values semantically
        assertContentEquals(byteArrayOf(0x00), CborGenerator.toByteArray(cfg) { writeDataItemBlocking(bignumCases[0]) })
        assertContentEquals(byteArrayOf(0x20), CborGenerator.toByteArray(cfg) { writeDataItemBlocking(bignumCases[1]) })
    }

    @Test
    fun `concurrent suspend canonical walks isolate scratch state across coroutines`() {
        runBlocking(Dispatchers.Default) {
            val cfg = CborEncoderConfig.CORE_DETERMINISTIC
            val jobs =
                (0 until 12).map { workerId ->
                    async {
                        val entries = LinkedHashMap<CborDataItem, CborDataItem>()
                        for (k in 40 downTo 0) {
                            entries[CborTextString("w$workerId-key-$k")] =
                                CborMap(
                                    linkedMapOf<CborDataItem, CborDataItem>(
                                        CborInteger((k + 10).toLong()) to CborTextString("v-$workerId-$k"),
                                        CborInteger(1L) to CborByteString(ByteArray(24) { (workerId + k + it).toByte() }),
                                    ),
                                )
                        }
                        val doc = CborMap(entries)
                        val expected = Cbor.encodeToByteArray(doc, cfg)
                        repeat(5) {
                            val pipe = CborBytePipe(capacity = 128L)
                            val actual =
                                coroutineScope {
                                    val writer =
                                        launch {
                                            CborGenerator(pipe, cfg, chunkSize = 32, closePipeOnClose = true).use { gen ->
                                                gen.writeDataItem(doc)
                                            }
                                        }
                                    val out = ByteArrayOutputStream()
                                    val buf = ByteArray(48)
                                    while (true) {
                                        val n = pipe.readAvailable(buf, 0, buf.size)
                                        if (n < 0) break
                                        if (n > 0) out.write(buf, 0, n)
                                    }
                                    writer.join()
                                    out.toByteArray()
                                }
                            assertContentEquals(expected, actual)
                        }
                    }
                }
            jobs.awaitAll()
        }
    }

    @Test
    fun `diagnostic container header width indicators preserved in default mode and narrowed in canonical mode`() {
        val diagDoc =
            CborDiagnosticNotation.parse(
                """[_2 [_0 ], {_0 }, {_2 "b": 1, "a": -0.0}, {_1 1: 2, 1: 3}]""",
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
            )
        val retainCfg =
            CborEncoderConfig(
                retainParsedSlices = true,
                canonicalizeNegativeZero = true,
                allowDuplicateMapKeys = true,
            )
        encodeAcrossAllSinks(diagDoc, retainCfg, chunkSize = 16)
        encodeAcrossAllSinks(diagDoc, retainCfg, chunkSize = CborBytePipe.DEFAULT_CHUNK_SIZE)

        val cleanDiagDoc =
            CborDiagnosticNotation.parse(
                """[_2 [_0 ], {_0 }, {_2 "b": 1, "a": -0.0}]""",
            )
        encodeAcrossAllSinks(cleanDiagDoc, CborEncoderConfig.CORE_DETERMINISTIC, chunkSize = 16)
        encodeAcrossAllSinks(cleanDiagDoc, CborEncoderConfig.CORE_DETERMINISTIC, chunkSize = CborBytePipe.DEFAULT_CHUNK_SIZE)
    }
}
