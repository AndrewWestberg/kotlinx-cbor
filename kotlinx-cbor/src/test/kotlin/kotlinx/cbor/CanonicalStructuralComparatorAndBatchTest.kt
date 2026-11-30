package kotlinx.cbor

import com.sun.management.ThreadMXBean
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.canonical.CanonicalComparator
import kotlinx.cbor.canonical.CanonicalMap
import kotlinx.cbor.canonical.CoreDeterministicComparator
import kotlinx.cbor.canonical.canonicalMapOf
import kotlinx.cbor.canonical.coreDeterministicMapOf
import kotlinx.cbor.canonical.lengthFirstMapOf
import kotlinx.cbor.ktx.cborArray
import kotlinx.cbor.ktx.cborMap
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborBignum
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborFloat
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborMap
import kotlinx.cbor.model.CborOtherType
import kotlinx.cbor.model.CborSimpleValue
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.math.BigInteger
import java.util.Comparator
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.sign
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CanonicalStructuralComparatorAndBatchTest {
    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    @Test
    fun `structural comparators match canonical byte encoding across all CBOR types tags bignums surrogates and locked slices`() {
        val laxDecoder = CborDecoderConfig.DEFAULT
        val corpus =
            buildList<CborDataItem> {
                // Boundary positive & negative integers + non-preferred decoded slices
                addAll(
                    listOf(
                        CborInteger(0),
                        CborInteger(1),
                        CborInteger(23),
                        CborInteger(24),
                        CborInteger(255),
                        CborInteger(256),
                        CborInteger(65535),
                        CborInteger(65536),
                        CborInteger(0xffffffffL),
                        CborInteger(0x100000000L),
                        CborInteger(ULong.MAX_VALUE),
                        CborInteger(-1),
                        CborInteger(-24),
                        CborInteger(-25),
                        CborInteger(-256),
                        CborInteger(-257),
                        CborInteger(-65536),
                        CborInteger(-65537),
                        CborInteger(Long.MIN_VALUE),
                        CborInteger(CborInteger.MIN_VALUE),
                        Cbor.decodeFull(hex("1801"), laxDecoder),
                        Cbor.decodeFull(hex("190018"), laxDecoder),
                        Cbor.decodeFull(hex("3800"), laxDecoder),
                        Cbor.lockRawSlice(Cbor.decodeFull(hex("1801"), laxDecoder)),
                        Cbor.lockRawSlice(Cbor.decodeFull(hex("190001"), laxDecoder)),
                    ),
                )

                // Bignums: empty, leading-zero demoted, 8-byte max, 9-byte minimal & non-minimal, chunked, outer-tagged, locked
                val nineBytesA = byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0, 0)
                val nineBytesB = byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0, 1)
                val paddedEightBytes = byteArrayOf(0, 0, -1, -1, -1, -1, -1, -1, -1, -1)
                val paddedNineBytes = byteArrayOf(0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0)
                addAll(
                    listOf(
                        CborByteString(byteArrayOf(), tag = CborTag(2)),
                        CborByteString(byteArrayOf(0, 0, 1), tag = CborTag(2)),
                        CborByteString(byteArrayOf(0, 0, 0), tag = CborTag(3)),
                        CborByteString(paddedEightBytes, tag = CborTag(2)),
                        CborByteString(paddedEightBytes, tag = CborTag(3)),
                        CborByteString(nineBytesA, tag = CborTag(2)),
                        CborByteString(nineBytesB, tag = CborTag(2)),
                        CborByteString(paddedNineBytes, tag = CborTag(2)),
                        CborByteString(nineBytesA, tag = CborTag(3)),
                        CborBignum.encodeChunked(BigInteger.ONE.shiftLeft(72).add(BigInteger.valueOf(5)), maxChunkBytes = 3),
                        CborBignum.encodeChunked(BigInteger.valueOf(42), maxChunkBytes = 1, preferBasicInteger = false),
                        CborByteString(byteArrayOf(0, 1), tag = CborTag(2, CborTag(55799))),
                        CborByteString(paddedNineBytes, tag = CborTag(2, CborTag(55799))),
                        Cbor.lockRawSlice(Cbor.decodeFull(hex("c24101"), laxDecoder)),
                    ),
                )

                // Byte strings: empty, definite, sliced, chunked
                addAll(
                    listOf(
                        CborByteString(byteArrayOf()),
                        CborByteString(byteArrayOf(0)),
                        CborByteString(byteArrayOf(1)),
                        CborByteString(byteArrayOf(0, 1)),
                        CborByteString(ByteArray(24) { it.toByte() }),
                        Cbor.decodeFull(hex("43010203")),
                        CborByteString(
                            chunked = true,
                            chunks =
                                mutableListOf(
                                    CborByteString(byteArrayOf(1)),
                                    CborByteString(byteArrayOf(2, 3)),
                                ),
                        ),
                    ),
                )

                // UTF-8 text strings: ASCII, 2-byte, 3-byte BMP, 4-byte surrogate pairs vs U+E000..U+FFFF, sliced, buffer-cached, chunked
                val cachedBufText = CborTextString("hello").also { it.longByteBuffer }
                addAll(
                    listOf(
                        CborTextString(""),
                        CborTextString("a"),
                        CborTextString("b"),
                        CborTextString("aa"),
                        CborTextString("hello"),
                        cachedBufText,
                        Cbor.decodeFull(hex("6568656c6c6f")),
                        CborTextString("\u0080"),
                        CborTextString("\u07FF"),
                        CborTextString("\u0800"),
                        CborTextString("\uD7FF"),
                        // Equal 4-byte UTF-8 length cases testing surrogate pair (U+10000 -> F0 90 80 80) vs U+E000 (EE 80 80) + 'a'
                        CborTextString("\uE000a"),
                        CborTextString("\uFFFFa"),
                        CborTextString("\uD800\uDC00"),
                        CborTextString("\uDBFF\uDFFF"),
                        Cbor.decodeFull(Cbor.CORE_DETERMINISTIC.encodeToByteArray(CborTextString("\uE000a"))),
                        Cbor.decodeFull(Cbor.CORE_DETERMINISTIC.encodeToByteArray(CborTextString("\uD800\uDC00"))),
                        CborTextString(
                            chunked = true,
                            chunks =
                                mutableListOf(
                                    CborTextString("he"),
                                    CborTextString("llo"),
                                ),
                        ),
                    ),
                )

                // Tag chains of depth 1..3
                addAll(
                    listOf(
                        CborInteger(1, tag = CborTag(0)),
                        CborInteger(1, tag = CborTag(1)),
                        CborInteger(1, tag = CborTag(24)),
                        CborInteger(1, tag = CborTag(55799)),
                        CborInteger(1, tag = CborTag(1, CborTag(55799))),
                        CborInteger(1, tag = CborTag(32, CborTag(55799))),
                        CborInteger(1, tag = CborTag(1, CborTag(24, CborTag(55799)))),
                    ),
                )

                // Simple values & floats (including -0.0, +0.0, subnormals, infinities, canonical NaN, tagged -0.0)
                addAll(
                    listOf(
                        CborSimpleValue.ofUnsigned(0),
                        CborSimpleValue.FALSE,
                        CborSimpleValue.TRUE,
                        CborSimpleValue.NULL,
                        CborSimpleValue.UNDEFINED,
                        CborSimpleValue.ofUnsigned(23),
                        CborSimpleValue.ofUnsigned(32),
                        CborSimpleValue.ofUnsigned(255),
                        CborFloat(0.0),
                        CborFloat(-0.0),
                        CborFloat(-0.0f),
                        CborFloat(0.0, tag = CborTag(99)),
                        CborFloat(-0.0, tag = CborTag(99)),
                        CborFloat(1.5),
                        CborFloat(-1.5),
                        CborFloat(5.960464477539063e-8), // half subnormal
                        CborFloat(1.0e30f), // single-only
                        CborFloat(1.1), // double-only
                        CborFloat(Double.POSITIVE_INFINITY),
                        CborFloat(Double.NEGATIVE_INFINITY),
                        CborFloat(Double.NaN),
                        Cbor.decodeFull(hex("fb8000000000000000"), laxDecoder),
                    ),
                )

                // Composite CborArray and CborMap keys (plain, chunked, canonical CORE_DETERMINISTIC & LENGTH_FIRST)
                addAll(
                    listOf(
                        CborArray(),
                        cborArray { add(1) },
                        cborArray { add(-0.0) },
                        cborArray { add(+0.0) },
                        CborArray(mutableListOf(CborInteger(1), CborInteger(2)), chunked = true),
                        cborMap {
                            put("aa", 1)
                            put("b", 2)
                        },
                        cborMap(sortOrder = CanonicalSortOrder.LENGTH_FIRST) {
                            put("aa", 1)
                            put("b", 2)
                        },
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborTextString("aa") to CborFloat(-0.0),
                                CborTextString("b") to CborByteString(byteArrayOf(0, 1), tag = CborTag(2)),
                            ),
                            chunked = true,
                        ),
                    ),
                )
            }

        for (i in corpus.indices) {
            val a = corpus[i]
            val coreBytesA = encodeCanonicalKeyToByteArray(a, CborEncoderConfig.CORE_DETERMINISTIC)
            val lenBytesA = encodeCanonicalKeyToByteArray(a, CborEncoderConfig.LENGTH_FIRST_CANONICAL)
            for (j in corpus.indices) {
                val b = corpus[j]
                val coreBytesB = encodeCanonicalKeyToByteArray(b, CborEncoderConfig.CORE_DETERMINISTIC)
                val lenBytesB = encodeCanonicalKeyToByteArray(b, CborEncoderConfig.LENGTH_FIRST_CANONICAL)

                val expectedCore = compareEncodedBytes(coreBytesA, coreBytesB, CanonicalSortOrder.CORE_DETERMINISTIC).sign
                val actualCore = CoreDeterministicComparator.compare(a, b).sign
                assertEquals(
                    expectedCore,
                    actualCore,
                    "CoreDeterministicComparator mismatch at ($i, $j): a=$a (${coreBytesA.toHexString()}) vs b=$b (${coreBytesB.toHexString()})",
                )

                val expectedLen = compareEncodedBytes(lenBytesA, lenBytesB, CanonicalSortOrder.LENGTH_FIRST).sign
                val actualLen = CanonicalComparator.compare(a, b).sign
                assertEquals(
                    expectedLen,
                    actualLen,
                    "CanonicalComparator mismatch at ($i, $j): a=$a (${lenBytesA.toHexString()}) vs b=$b (${lenBytesB.toHexString()})",
                )
            }
        }
    }

    @Test
    fun `normalized scalar key comparisons allocate zero heap bytes and are thread-safe and stack-safe at 20_000 depth`() {
        val scalars =
            listOf<CborDataItem>(
                CborInteger(0),
                CborInteger(255),
                CborInteger(-100),
                CborTextString("alpha"),
                CborTextString("beta"),
                CborTextString("\uE000a"),
                CborTextString("\uD800\uDC00"),
                CborByteString(byteArrayOf(1, 2, 3, 4)),
                CborByteString(byteArrayOf(1, 2, 3, 5)),
                CborSimpleValue.FALSE,
                CborSimpleValue.TRUE,
                CborFloat.trusted(1.5, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, null, null),
                CborFloat.trusted(1.1, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, null, null),
            )

        // Warm up JIT thoroughly
        var sink = 0
        repeat(5_000) {
            for (i in scalars.indices) {
                for (j in scalars.indices) {
                    sink += CoreDeterministicComparator.compare(scalars[i], scalars[j])
                    sink += CanonicalComparator.compare(scalars[i], scalars[j])
                }
            }
        }

        val mxBean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
        if (mxBean != null && mxBean.isThreadAllocatedMemorySupported) {
            mxBean.isThreadAllocatedMemoryEnabled = true
            val tid = Thread.currentThread().threadId()
            val before = mxBean.getThreadAllocatedBytes(tid)
            repeat(500) {
                for (i in scalars.indices) {
                    for (j in scalars.indices) {
                        sink += CoreDeterministicComparator.compare(scalars[i], scalars[j])
                        sink += CanonicalComparator.compare(scalars[i], scalars[j])
                    }
                }
            }
            val allocated = mxBean.getThreadAllocatedBytes(tid) - before
            assertEquals(
                0L,
                allocated,
                "Expected zero heap bytes allocated during normalized scalar key comparisons, got $allocated (sink=$sink)",
            )
        }

        // Invalid keys fail even on self-comparison or cross-major comparison
        val nonCanonicalNaN = CborFloat(Double.fromBits(0x7ff8000000000001L))
        val unpairedSurrogate = CborTextString("\uD800")
        for (bad in listOf(nonCanonicalNaN, CborSimpleValue.RESERVED, unpairedSurrogate)) {
            assertFailsWith<CborException> { CoreDeterministicComparator.compare(bad, bad) }
            assertFailsWith<CborException> { CoreDeterministicComparator.compare(CborInteger(1), bad) }
            assertFailsWith<CborException> { CanonicalComparator.compare(bad, bad) }
            assertFailsWith<CborException> { CanonicalComparator.compare(CborInteger(1), bad) }
        }

        // 20,000-deep array keys compare iteratively without StackOverflowError
        var deepA: CborDataItem = CborInteger(1)
        var deepB: CborDataItem = CborInteger(2)
        repeat(20_000) {
            deepA = CborArray(mutableListOf(deepA))
            deepB = CborArray(mutableListOf(deepB))
        }
        assertTrue(CoreDeterministicComparator.compare(deepA, deepB) < 0)
        assertTrue(CanonicalComparator.compare(deepA, deepB) < 0)

        // Concurrent thread safety across worker threads
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks =
                (0 until 16).map { seed ->
                    Callable {
                        val map =
                            cborMap {
                                for (k in 0 until 200) {
                                    put("k-${(k * 37 + seed) % 200}", k)
                                }
                            }
                        assertEquals(200, map.size)
                        map.keys.zipWithNext { x, y ->
                            assertTrue(CoreDeterministicComparator.compare(x, y) < 0)
                        }
                    }
                }
            pool.invokeAll(tasks).forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `staged CborMapBuilder preserves single put overwrite return values rejects putAll collisions and builds balanced CanonicalMap`() {
        var firstInsertPrev: CborDataItem? = CborInteger(-1)
        var negZeroOverwritePrev: CborDataItem? = null
        var bignumOverwritePrev: CborDataItem? = null
        var postFailedPutAllPrev: CborDataItem? = null

        val built =
            cborMap {
                firstInsertPrev = put(CborFloat(-0.0), "first-zero")
                negZeroOverwritePrev = put(CborFloat(+0.0), "second-zero")

                assertNull(put(CborByteString(byteArrayOf(0, 1), tag = CborTag(2)), 10))
                bignumOverwritePrev = put(1L, 20)

                // Scale past small-map threshold so hash table indexing exercises overwrites too
                for (i in 2..40) {
                    assertNull(put("key-$i", i))
                }
                assertEquals(CborInteger(25), put("key-25", 250))

                // Colliding batch in putAll(Iterable) is rejected atomically without corrupting staged state
                assertFailsWith<CborException> {
                    putAll(
                        listOf(
                            CborTextString("staged-a") to CborInteger(1),
                            CborFloat(-0.0) to CborInteger(2),
                            CborFloat(+0.0) to CborInteger(3),
                        ),
                    )
                }
                assertFailsWith<CborException> {
                    putAll(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborInteger(99) to CborInteger(1),
                            CborByteString(byteArrayOf(99), tag = CborTag(2)) to CborInteger(2),
                        ),
                    )
                }

                // Earlier staged entry "key-25" == 250 is untouched and non-colliding putAll overwrites cleanly
                postFailedPutAllPrev = put("key-25", 2500)
                putAll(
                    listOf(
                        CborTextString("key-10") to CborInteger(1000),
                        CborTextString("batch-only") to CborInteger(777),
                    ),
                )
            }

        assertNull(firstInsertPrev)
        assertEquals(CborTextString("first-zero"), negZeroOverwritePrev)
        assertEquals(CborInteger(10), bignumOverwritePrev)
        assertEquals(CborInteger(250), postFailedPutAllPrev)

        val backing = built.rawItems as CanonicalMap
        assertEquals(CborTextString("second-zero"), backing[CborFloat(-0.0)])
        assertEquals(CborInteger(20), backing[CborInteger(1)])
        assertEquals(CborInteger(2500), backing[CborTextString("key-25")])
        assertEquals(CborInteger(1000), backing[CborTextString("key-10")])
        assertEquals(CborInteger(777), backing[CborTextString("batch-only")])

        // Batch construction of 5,000 entries and NavigableMap operations + clone()
        val plain5000 = LinkedHashMap<CborDataItem, CborDataItem>(5000)
        for (i in 4999 downTo 0) {
            plain5000[CborTextString("item-$i")] = CborInteger(i)
        }
        val fromCopyCtor = CanonicalMap(plain5000)
        val fromDslBatch = cborMap { putAll(plain5000) }.rawItems as CanonicalMap
        val cloned = fromCopyCtor.clone() as CanonicalMap

        assertEquals(5000, fromCopyCtor.size)
        assertEquals(fromCopyCtor.entries.toList(), fromDslBatch.entries.toList())
        assertEquals(fromCopyCtor.entries.toList(), cloned.entries.toList())
        assertEquals(CborInteger(1234), fromCopyCtor[CborTextString("item-1234")])
        assertEquals(fromCopyCtor.firstKey(), cloned.firstKey())
        assertEquals(fromCopyCtor.lastKey(), cloned.lastKey())
        assertEquals(10, fromCopyCtor.headMap(fromCopyCtor.keys.elementAt(10)).size)

        // Factory helpers still enforce canonical order & collision rejection
        val lf = canonicalMapOf(CborInteger(1000) to CborInteger(1), CborTextString("a") to CborInteger(2))
        assertEquals(listOf<CborDataItem>(CborTextString("a"), CborInteger(1000)), lf.keys.toList())
        assertEquals(lf.entries.toList(), lengthFirstMapOf(CborInteger(1000) to CborInteger(1), CborTextString("a") to CborInteger(2)).entries.toList())
        val cd = coreDeterministicMapOf(CborTextString("a") to CborInteger(2), CborInteger(1000) to CborInteger(1))
        assertEquals(listOf<CborDataItem>(CborInteger(1000), CborTextString("a")), cd.keys.toList())
    }

    @Test
    fun `ArrayFrame preserves identity for already normalized non-empty CborArray values and copies dirty arrays`() {
        val innerClean =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborInteger(42),
                    CborTextString("clean"),
                    CborFloat.trusted(1.5, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, null, null),
                ),
            )
        val outerClean =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborInteger(1),
                    innerClean,
                ),
            )

        val map = CanonicalMap()
        map[CborTextString("clean")] = outerClean
        assertSame(outerClean, map[CborTextString("clean")], "Expected already-normalized non-empty CborArray to keep identity")
        assertSame(innerClean, (map[CborTextString("clean")] as CborArray)[1])

        val dslMap = cborMap { put("clean", outerClean) }
        assertSame(outerClean, dslMap[CborTextString("clean")])

        // Dirty array with unnarrowed float element allocates a normalized outer array while keeping clean sibling innerClean ===
        val outerWithDirtyElem =
            CborArray(
                mutableListOf<CborDataItem>(
                    innerClean,
                    CborFloat(1.5), // double width -> narrows to half width
                ),
            )
        map[CborTextString("dirtyElem")] = outerWithDirtyElem
        val normalizedDirtyElem = map[CborTextString("dirtyElem")] as CborArray
        assertNotSame(outerWithDirtyElem, normalizedDirtyElem)
        assertSame(innerClean, normalizedDirtyElem.rawItems[0], "Clean sibling child array should still preserve identity")
        assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, (normalizedDirtyElem.rawItems[1] as CborFloat).type)

        // Chunked array with clean elements still allocates definite replacement
        val chunkedArray = CborArray(mutableListOf<CborDataItem>(CborInteger(7)), chunked = true)
        map[CborTextString("chunked")] = chunkedArray
        val normalizedChunked = map[CborTextString("chunked")] as CborArray
        assertNotSame(chunkedArray, normalizedChunked)
        assertEquals(false, normalizedChunked.chunked)
    }

    @Test
    fun `pre-sorted CanonicalMap fast path matches across encoders and falls back for custom comparators canonicalizeNaN and mutated composite keys`() {
        fun assertAllCanonicalEncodersMatch(
            mapItem: CborDataItem,
            config: CborEncoderConfig,
            expectedReferencePlain: CborDataItem,
        ) {
            val expected = Cbor.encodeToByteArray(expectedReferencePlain, config)
            val directBytes = Cbor.encodeToByteArray(mapItem, config)
            val segmentBytes = Cbor.encode(mapItem, config).toByteArray()
            val streamOut = ByteArrayOutputStream()
            CborGenerator.encodeItemToOutputStream(streamOut, mapItem, config)
            val asyncBytes =
                runBlocking {
                    val pipe = CborBytePipe()
                    CborGenerator(pipe, config, closePipeOnClose = true).use { gen ->
                        gen.writeDataItem(mapItem)
                    }
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(256)
                    while (true) {
                        val n = pipe.readAvailable(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }

            assertContentEquals(expected, directBytes)
            assertContentEquals(expected, segmentBytes)
            assertContentEquals(expected, streamOut.toByteArray())
            assertContentEquals(expected, asyncBytes)
        }

        // 1. Standard pre-sorted CORE_DETERMINISTIC and LENGTH_FIRST maps (both matching and cross-mode!)
        val entries =
            listOf<Pair<CborDataItem, CborDataItem>>(
                CborTextString("aa") to CborInteger(1),
                CborTextString("b") to CborInteger(2),
                CborInteger(10) to CborTextString("ten"),
                CborInteger(-1) to CborFloat(-0.0),
            )
        val plainRef = CborMap(LinkedHashMap<CborDataItem, CborDataItem>().apply { entries.forEach { put(it.first, it.second) } })
        val coreMap = CborMap(CanonicalMap(CanonicalSortOrder.CORE_DETERMINISTIC).apply { entries.forEach { put(it.first, it.second) } })
        val lenMap = CborMap(CanonicalMap(CanonicalSortOrder.LENGTH_FIRST).apply { entries.forEach { put(it.first, it.second) } })

        assertAllCanonicalEncodersMatch(coreMap, CborEncoderConfig.CORE_DETERMINISTIC, plainRef)
        assertAllCanonicalEncodersMatch(coreMap, CborEncoderConfig.LENGTH_FIRST_CANONICAL, plainRef)
        assertAllCanonicalEncodersMatch(lenMap, CborEncoderConfig.LENGTH_FIRST_CANONICAL, plainRef)
        assertAllCanonicalEncodersMatch(lenMap, CborEncoderConfig.CORE_DETERMINISTIC, plainRef)

        // Deep (>64) pre-sorted CanonicalMap exercises runIterativeWriter fast path
        var deepCanonical: CborDataItem = coreMap
        var deepPlain: CborDataItem = plainRef
        repeat(70) {
            deepCanonical = CborArray(mutableListOf(deepCanonical))
            deepPlain = CborArray(mutableListOf(deepPlain))
        }
        assertContentEquals(
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(deepPlain),
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(deepCanonical),
        )

        // 2. Fallback for custom comparator CanonicalMap (reverse order!)
        val reverseCanonical =
            CanonicalMap(Comparator { a, b -> CoreDeterministicComparator.compare(b, a) }).apply {
                entries.forEach { put(it.first, it.second) }
            }
        assertAllCanonicalEncodersMatch(CborMap(reverseCanonical), CborEncoderConfig.CORE_DETERMINISTIC, plainRef)

        // 3. Fallback for canonicalizeNaN = true with distinct NaN keys in mutated composite CanonicalMap keys
        val nanA = CborFloat(Double.fromBits(0x7ff8000000000000L))
        val nanB = CborFloat(Double.fromBits(0x7ff8000000000001L))
        val nanCanonicalConfig = CborEncoderConfig.CORE_DETERMINISTIC.copy(canonicalizeNaN = true)
        assertFailsWith<CborException> {
            CanonicalMap().put(nanB, CborInteger(2))
        }
        val nanArr1 = CborArray(mutableListOf<CborDataItem>(nanA))
        val nanArr2 = CborArray(mutableListOf<CborDataItem>(CborInteger(1)))
        val mutatedNanMap =
            CanonicalMap().apply {
                put(nanArr1, CborInteger(1))
                put(nanArr2, CborInteger(2))
            }
        nanArr2[0] = nanB
        assertFailsWith<CborException> {
            Cbor.encodeToByteArray(CborMap(mutatedNanMap), nanCanonicalConfig)
        }
        val singleNanCanonical = CanonicalMap().apply { put(nanA, CborInteger(7)) }
        val singleNanPlain = CborMap(linkedMapOf<CborDataItem, CborDataItem>(nanA to CborInteger(7)))
        assertAllCanonicalEncodersMatch(CborMap(singleNanCanonical), nanCanonicalConfig, singleNanPlain)

        // 4. Fallback for composite CborArray / CborMap keys mutated in-place after insertion into CanonicalMap
        val mutableArrKey1 = CborArray(mutableListOf<CborDataItem>(CborInteger(1)))
        val mutableArrKey2 = CborArray(mutableListOf<CborDataItem>(CborInteger(2)))
        val compositeCanonical =
            CanonicalMap().apply {
                put(mutableArrKey1, CborTextString("one"))
                put(mutableArrKey2, CborTextString("two"))
            }
        // Mutate mutableArrKey1 in-place so [1, 9, 9] now sorts AFTER [2] in canonical order!
        mutableArrKey1.add(CborInteger(9))
        mutableArrKey1.add(CborInteger(9))

        val plainMutatedRef =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborArray(mutableListOf<CborDataItem>(CborInteger(1), CborInteger(9), CborInteger(9))) to CborTextString("one"),
                    CborArray(mutableListOf<CborDataItem>(CborInteger(2))) to CborTextString("two"),
                ),
            )
        assertAllCanonicalEncodersMatch(CborMap(compositeCanonical), CborEncoderConfig.CORE_DETERMINISTIC, plainMutatedRef)

        // Mutate composite key to collide with existing sibling key -> encoder fallback must reject duplicate canonical key!
        val collideArr1 = CborArray(mutableListOf<CborDataItem>(CborInteger(1)))
        val collideArr2 = CborArray(mutableListOf<CborDataItem>(CborInteger(1), CborInteger(2)))
        val collidingCanonical =
            CanonicalMap().apply {
                put(collideArr1, CborInteger(10))
                put(collideArr2, CborInteger(20))
            }
        collideArr1.add(CborInteger(2))
        assertFailsWith<CborException> {
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(CborMap(collidingCanonical))
        }
        assertFailsWith<CborException> {
            CborGenerator.encodeItemToOutputStream(
                ByteArrayOutputStream(),
                CborMap(collidingCanonical),
                CborEncoderConfig.CORE_DETERMINISTIC,
            )
        }
    }
}
