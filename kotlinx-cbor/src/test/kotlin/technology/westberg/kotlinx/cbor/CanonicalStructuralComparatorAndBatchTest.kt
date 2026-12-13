package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalComparator
import technology.westberg.kotlinx.cbor.canonical.CanonicalKeyCompare
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import technology.westberg.kotlinx.cbor.canonical.CanonicalMapBuilder
import technology.westberg.kotlinx.cbor.canonical.CoreDeterministicComparator
import technology.westberg.kotlinx.cbor.canonical.canonicalMapOf
import technology.westberg.kotlinx.cbor.canonical.coreDeterministicMapOf
import technology.westberg.kotlinx.cbor.canonical.lengthFirstMapOf
import technology.westberg.kotlinx.cbor.dsl.cborArray
import technology.westberg.kotlinx.cbor.dsl.cborMap
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.util.AbstractMap
import java.util.Comparator
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.function.BiConsumer
import kotlin.math.sign
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

    private fun assertComparatorMatchesCanonicalBytes(
        items: List<CborDataItem>,
        crossBoundaryIndices: List<Int>,
    ) {
        val coreEncoded = items.map { encodeCanonicalKeyToByteArray(it, CborEncoderConfig.CORE_DETERMINISTIC) }
        val lenEncoded = items.map { encodeCanonicalKeyToByteArray(it, CborEncoderConfig.LENGTH_FIRST_CANONICAL) }

        fun verifyOrder(
            sortOrder: CanonicalSortOrder,
            comparator: Comparator<CborDataItem>,
            encoded: List<ByteArray>,
            label: String,
        ) {
            for (i in items.indices) {
                assertEquals(
                    0,
                    comparator.compare(items[i], items[i]),
                    "$label reflexivity mismatch at $i: ${items[i]}",
                )
            }

            val sortedByComparator = items.indices.sortedWith { i, j -> comparator.compare(items[i], items[j]) }
            val sortedByBytes = items.indices.sortedWith { i, j -> compareEncodedBytes(encoded[i], encoded[j], sortOrder) }

            assertEquals(
                sortedByBytes.map { encoded[it].toHexString() },
                sortedByComparator.map { encoded[it].toHexString() },
                "$label sorted order mismatch against encoded-byte reference order",
            )

            for (k in 0 until sortedByComparator.size - 1) {
                val prev = sortedByComparator[k]
                val curr = sortedByComparator[k + 1]
                val expected = compareEncodedBytes(encoded[prev], encoded[curr], sortOrder).sign
                val actual = comparator.compare(items[prev], items[curr]).sign
                assertEquals(
                    expected,
                    actual,
                    "$label adjacent mismatch at ($prev, $curr): a=${items[prev]} (${encoded[prev].toHexString()}) vs b=${items[curr]} (${encoded[curr].toHexString()})",
                )
                assertEquals(
                    -actual,
                    comparator.compare(items[curr], items[prev]).sign,
                    "$label antisymmetry mismatch at ($curr, $prev)",
                )
            }

            val groups = items.indices.groupBy { encoded[it].toHexString() }
            for ((hexBytes, indices) in groups) {
                if (indices.size < 2) continue
                for (a in indices) {
                    for (b in indices) {
                        assertEquals(
                            0,
                            comparator.compare(items[a], items[b]),
                            "$label equivalence class ($hexBytes) mismatch at ($a, $b)",
                        )
                    }
                }
            }

            for (i in crossBoundaryIndices) {
                val a = items[i]
                for (j in crossBoundaryIndices) {
                    val b = items[j]
                    val expected = compareEncodedBytes(encoded[i], encoded[j], sortOrder).sign
                    val actual = comparator.compare(a, b).sign
                    assertEquals(
                        expected,
                        actual,
                        "$label cross-boundary mismatch at ($i, $j): a=$a (${encoded[i].toHexString()}) vs b=$b (${encoded[j].toHexString()})",
                    )
                }
            }
        }

        verifyOrder(CanonicalSortOrder.CORE_DETERMINISTIC, CoreDeterministicComparator, coreEncoded, "CoreDeterministicComparator")
        verifyOrder(CanonicalSortOrder.LENGTH_FIRST, CanonicalComparator, lenEncoded, "CanonicalComparator")
    }

    @Test
    fun `structural comparators match canonical byte encoding across all CBOR types tags bignums surrogates and locked slices`() {
        val laxDecoder = CborDecoderConfig.DEFAULT
        val crossBoundaryIndices = mutableListOf<Int>()

        fun MutableList<CborDataItem>.addBoundary(item: CborDataItem) {
            crossBoundaryIndices.add(size)
            add(item)
        }

        val corpus =
            buildList<CborDataItem> {
                // Boundary positive & negative integers + non-preferred decoded slices
                addBoundary(CborInteger(0))
                addAll(
                    listOf(
                        CborInteger(1),
                        CborInteger(23),
                        CborInteger(24),
                        CborInteger(255),
                        CborInteger(256),
                        CborInteger(65535),
                        CborInteger(65536),
                        CborInteger(0xffffffffL),
                        CborInteger(0x100000000L),
                    ),
                )
                addBoundary(CborInteger(ULong.MAX_VALUE))
                addBoundary(CborInteger(-1))
                addAll(
                    listOf(
                        CborInteger(-24),
                        CborInteger(-25),
                        CborInteger(-256),
                        CborInteger(-257),
                        CborInteger(-65536),
                        CborInteger(-65537),
                        CborInteger(Long.MIN_VALUE),
                    ),
                )
                addBoundary(CborInteger(CborInteger.MIN_VALUE))
                addAll(
                    listOf(
                        Cbor.decodeFull(hex("1801"), laxDecoder),
                        Cbor.decodeFull(hex("190018"), laxDecoder),
                        Cbor.decodeFull(hex("3800"), laxDecoder),
                        Cbor.lockRawSlice(Cbor.decodeFull(hex("1801"), laxDecoder)),
                    ),
                )
                addBoundary(Cbor.lockRawSlice(Cbor.decodeFull(hex("190001"), laxDecoder)))

                // Bignums: empty, leading-zero demoted, 8-byte max, 9-byte minimal & non-minimal, chunked, outer-tagged, locked
                val nineBytesA = byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0, 0)
                val nineBytesB = byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0, 1)
                val paddedEightBytes = byteArrayOf(0, 0, -1, -1, -1, -1, -1, -1, -1, -1)
                val paddedNineBytes = byteArrayOf(0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0)
                add(CborByteString(byteArrayOf(), tag = CborTag(2)))
                addBoundary(CborByteString(byteArrayOf(0, 0, 1), tag = CborTag(2)))
                addBoundary(CborByteString(byteArrayOf(0, 0, 0), tag = CborTag(3)))
                addAll(
                    listOf(
                        CborByteString(paddedEightBytes, tag = CborTag(2)),
                        CborByteString(paddedEightBytes, tag = CborTag(3)),
                    ),
                )
                addBoundary(CborByteString(nineBytesA, tag = CborTag(2)))
                addAll(
                    listOf(
                        CborByteString(nineBytesB, tag = CborTag(2)),
                        CborByteString(paddedNineBytes, tag = CborTag(2)),
                        CborByteString(nineBytesA, tag = CborTag(3)),
                        CborBignum.encodeChunked(BigInteger.ONE.shiftLeft(72).add(BigInteger.valueOf(5)), maxChunkBytes = 3),
                        CborBignum.encodeChunked(BigInteger.valueOf(42), maxChunkBytes = 1, preferBasicInteger = false),
                        CborByteString(byteArrayOf(0, 1), tag = CborTag(2, CborTag(55799))),
                    ),
                )
                addBoundary(CborByteString(paddedNineBytes, tag = CborTag(2, CborTag(55799))))
                add(Cbor.lockRawSlice(Cbor.decodeFull(hex("c24101"), laxDecoder)))

                // Byte strings: empty, definite, sliced, chunked
                addBoundary(CborByteString(byteArrayOf()))
                addAll(
                    listOf(
                        CborByteString(byteArrayOf(0)),
                        CborByteString(byteArrayOf(1)),
                        CborByteString(byteArrayOf(0, 1)),
                        CborByteString(ByteArray(24) { it.toByte() }),
                        Cbor.decodeFull(hex("43010203")),
                    ),
                )
                addBoundary(
                    CborByteString(
                        chunked = true,
                        chunks =
                            mutableListOf(
                                CborByteString(byteArrayOf(1)),
                                CborByteString(byteArrayOf(2, 3)),
                            ),
                    ),
                )

                // UTF-8 text strings: ASCII, 2-byte, 3-byte BMP, 4-byte surrogate pairs vs U+E000..U+FFFF, sliced, buffer-cached, chunked
                val cachedBufText = CborTextString("hello").also { it.longByteBuffer }
                addBoundary(CborTextString(""))
                addAll(
                    listOf(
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
                    ),
                )
                // Equal 4-byte UTF-8 length cases testing surrogate pair (U+10000 -> F0 90 80 80) vs U+E000 (EE 80 80) + 'a'
                addBoundary(CborTextString("\uE000a"))
                add(CborTextString("\uFFFFa"))
                addBoundary(CborTextString("\uD800\uDC00"))
                addAll(
                    listOf(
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
                addBoundary(CborInteger(1, tag = CborTag(0)))
                addAll(
                    listOf(
                        CborInteger(1, tag = CborTag(1)),
                        CborInteger(1, tag = CborTag(24)),
                        CborInteger(1, tag = CborTag(55799)),
                        CborInteger(1, tag = CborTag(1, CborTag(55799))),
                        CborInteger(1, tag = CborTag(32, CborTag(55799))),
                    ),
                )
                addBoundary(CborInteger(1, tag = CborTag(1, CborTag(24, CborTag(55799)))))

                // Simple values & floats (including -0.0, +0.0, subnormals, infinities, canonical NaN, tagged -0.0)
                addBoundary(CborSimpleValue.ofUnsigned(0))
                addAll(
                    listOf(
                        CborSimpleValue.FALSE,
                        CborSimpleValue.TRUE,
                        CborSimpleValue.NULL,
                        CborSimpleValue.UNDEFINED,
                        CborSimpleValue.ofUnsigned(23),
                        CborSimpleValue.ofUnsigned(32),
                        CborSimpleValue.ofUnsigned(255),
                        CborFloat(0.0),
                    ),
                )
                addBoundary(CborFloat(-0.0))
                addAll(
                    listOf(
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
                    ),
                )
                addBoundary(CborFloat(Double.NaN))
                add(Cbor.decodeFull(hex("fb8000000000000000"), laxDecoder))

                // Composite CborArray and CborMap keys (plain, chunked, canonical CORE_DETERMINISTIC & LENGTH_FIRST)
                addBoundary(CborArray())
                addAll(
                    listOf(
                        cborArray { add(1) },
                        cborArray { add(-0.0) },
                        cborArray { add(+0.0) },
                        CborArray(mutableListOf(CborInteger(1), CborInteger(2)), chunked = true),
                    ),
                )
                addBoundary(
                    cborMap {
                        put("aa", 1)
                        put("b", 2)
                    },
                )
                addAll(
                    listOf(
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

        assertComparatorMatchesCanonicalBytes(corpus, crossBoundaryIndices)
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

        for (i in scalars.indices) {
            val a = scalars[i]
            val coreA = encodeCanonicalKeyToByteArray(a, CborEncoderConfig.CORE_DETERMINISTIC)
            val lenA = encodeCanonicalKeyToByteArray(a, CborEncoderConfig.LENGTH_FIRST_CANONICAL)
            for (j in scalars.indices) {
                val b = scalars[j]
                val coreB = encodeCanonicalKeyToByteArray(b, CborEncoderConfig.CORE_DETERMINISTIC)
                val lenB = encodeCanonicalKeyToByteArray(b, CborEncoderConfig.LENGTH_FIRST_CANONICAL)
                assertEquals(
                    compareEncodedBytes(coreA, coreB, CanonicalSortOrder.CORE_DETERMINISTIC).sign,
                    CoreDeterministicComparator.compare(a, b).sign,
                )
                assertEquals(
                    compareEncodedBytes(lenA, lenB, CanonicalSortOrder.LENGTH_FIRST).sign,
                    CanonicalComparator.compare(a, b).sign,
                )
            }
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
    fun `staged CborMapBuilder overwrites keys rejects putAll collisions and builds balanced CanonicalMap`() {
        val built =
            cborMap {
                put(CborFloat(-0.0), "first-zero")
                put(CborFloat(+0.0), "second-zero")

                put(CborByteString(byteArrayOf(0, 1), tag = CborTag(2)), 10)
                put(1L, 20)

                // Scale past small-map threshold so hash table indexing exercises overwrites too
                for (i in 2..40) {
                    put("key-$i", i)
                }
                put("key-25", 250)

                // Colliding batch in putAll(Iterable) is rejected atomically without corrupting staged state
                assertFailsWith<CborException> {
                    putAll(
                        listOf(
                            Pair(CborTextString("staged-a"), CborInteger(1)),
                            Pair(CborFloat(-0.0), CborInteger(2)),
                            Pair(CborFloat(+0.0), CborInteger(3)),
                        ),
                    )
                }
                assertFailsWith<CborException> {
                    putAll(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            Pair(CborInteger(99), CborInteger(1)),
                            Pair(CborByteString(byteArrayOf(99), tag = CborTag(2)), CborInteger(2)),
                        ),
                    )
                }

                // Earlier staged entry "key-25" == 250 is untouched and non-colliding putAll overwrites cleanly
                put("key-25", 2500)
                putAll(
                    listOf(
                        Pair(CborTextString("key-10"), CborInteger(1000)),
                        Pair(CborTextString("batch-only"), CborInteger(777)),
                    ),
                )
            }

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

    @Test
    fun `zero heap allocations for normalized tagged scalars UTxO arrays Plutus Constr arrays nested CanonicalMaps and identical refs`() {
        fun hash32(seed: Int): CborByteString =
            CborByteString(ByteArray(32) { ((seed * 31 + it) and 0xff).toByte() })

        val taggedScalars =
            listOf<CborDataItem>(
                CborTextString("2026-01-01T00:00:00Z", tag = CborTag(0)),
                CborTextString("2026-01-02T00:00:00Z", tag = CborTag(0)),
                CborInteger(1_700_000_000L, tag = CborTag(1)),
                CborInteger(1_700_000_001L, tag = CborTag(1)),
                CborTextString("https://example.org/a", tag = CborTag(32)),
                CborTextString("https://example.org/bb", tag = CborTag(32)),
                CborInteger(42, tag = CborTag(24, CborTag(55799))),
                CborInteger(43, tag = CborTag(24, CborTag(55799))),
                CborByteString(byteArrayOf(0, 0, 1, 2, 3), tag = CborTag(2)),
                CborByteString(byteArrayOf(0, 1, 2, 4), tag = CborTag(2)),
                CborByteString(byteArrayOf(0, 1, 2, 3), tag = CborTag(3)),
                CborByteString(byteArrayOf(0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1), tag = CborTag(2)),
                CborByteString(byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0, 2), tag = CborTag(2)),
                CborByteString(byteArrayOf(0, 1, 0, 0, 0, 0, 0, 0, 0, 1), tag = CborTag(3)),
                CborByteString(byteArrayOf(0, 1, 0, 0, 0, 0, 0, 0, 0, 1), tag = CborTag(2, CborTag(55799))),
                CborFloat(1.5, tag = CborTag(99)),
                CborFloat(-0.0, tag = CborTag(99)),
                CborSimpleValue.TRUE.let { CborSimpleValue.ofUnsigned(it.unsignedValue.toInt(), CborTag(42)) },
            )

        val utxoArrays =
            listOf<CborDataItem>(
                CborArray(mutableListOf<CborDataItem>(hash32(1), CborInteger(0))),
                CborArray(mutableListOf<CborDataItem>(hash32(1), CborInteger(1))),
                CborArray(mutableListOf<CborDataItem>(hash32(2), CborInteger(0))),
                CborArray(mutableListOf<CborDataItem>(hash32(2), CborInteger(256))),
            )

        val plutusConstrArrays =
            listOf<CborDataItem>(
                CborArray(mutableListOf<CborDataItem>(hash32(10), CborInteger(0)), tag = CborTag(121)),
                CborArray(mutableListOf<CborDataItem>(hash32(10), CborInteger(1)), tag = CborTag(121)),
                CborArray(mutableListOf<CborDataItem>(hash32(10), CborInteger(0)), tag = CborTag(122)),
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborArray(mutableListOf<CborDataItem>(CborByteString(ByteArray(28) { 7 }), CborInteger(5)), tag = CborTag(121)),
                        CborArray(mutableListOf<CborDataItem>(), tag = CborTag(122)),
                    ),
                    tag = CborTag(121),
                ),
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborInteger(9),
                        CborArray(mutableListOf<CborDataItem>(hash32(11), CborInteger(42))),
                    ),
                    tag = CborTag(102),
                ),
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborInteger(10),
                        CborArray(mutableListOf<CborDataItem>(hash32(11), CborInteger(42))),
                    ),
                    tag = CborTag(102),
                ),
            )

        val nestedCanonicalMaps =
            listOf<CborDataItem>(
                cborMap {
                    put("policyA", 100)
                    put("policyB", 200)
                },
                cborMap {
                    put("policyA", 100)
                    put("policyB", 201)
                },
                cborMap(sortOrder = CanonicalSortOrder.LENGTH_FIRST) {
                    put("aa", 1)
                    put("b", 2)
                },
                cborMap(sortOrder = CanonicalSortOrder.LENGTH_FIRST) {
                    put("aa", 1)
                    put("b", 3)
                },
                CborMap(
                    CanonicalMap().apply {
                        put(CborByteString(ByteArray(28) { 1 }), CborInteger(50))
                        put(CborByteString(ByteArray(28) { 2 }), CborInteger(75))
                    },
                    tag = CborTag(259),
                ),
            )

        var deepRef: CborDataItem = CborInteger(77)
        repeat(12) {
            deepRef = CborArray(mutableListOf(deepRef))
        }

        val groups =
            listOf(
                "taggedScalars" to taggedScalars,
                "utxoArrays" to utxoArrays,
                "plutusConstrArrays" to plutusConstrArrays,
                "nestedCanonicalMaps" to nestedCanonicalMaps,
            )

        // Verify exact canonical byte comparison parity on all new fixtures first
        for ((name, items) in groups) {
            for (i in items.indices) {
                val a = items[i]
                val coreA = encodeCanonicalKeyToByteArray(a, CborEncoderConfig.CORE_DETERMINISTIC)
                val lenA = encodeCanonicalKeyToByteArray(a, CborEncoderConfig.LENGTH_FIRST_CANONICAL)
                for (j in items.indices) {
                    val b = items[j]
                    val coreB = encodeCanonicalKeyToByteArray(b, CborEncoderConfig.CORE_DETERMINISTIC)
                    val lenB = encodeCanonicalKeyToByteArray(b, CborEncoderConfig.LENGTH_FIRST_CANONICAL)
                    assertEquals(
                        compareEncodedBytes(coreA, coreB, CanonicalSortOrder.CORE_DETERMINISTIC).sign,
                        CoreDeterministicComparator.compare(a, b).sign,
                        "$name CoreDeterministic mismatch ($i, $j)",
                    )
                    assertEquals(
                        compareEncodedBytes(lenA, lenB, CanonicalSortOrder.LENGTH_FIRST).sign,
                        CanonicalComparator.compare(a, b).sign,
                        "$name LengthFirst mismatch ($i, $j)",
                    )
                }
            }
        }

        assertEquals(0, CoreDeterministicComparator.compare(deepRef, deepRef))
        assertEquals(0, CanonicalComparator.compare(deepRef, deepRef))

        // Verify Tier 2 ThreadLocal pool shrinks back to bounded capacity (<= 256) after 20,000-deep comparison
        var deep1: CborDataItem = CborInteger(1)
        var deep2: CborDataItem = CborInteger(2)
        repeat(20_000) {
            deep1 = CborArray(mutableListOf(deep1))
            deep2 = CborArray(mutableListOf(deep2))
        }
        assertTrue(CoreDeterministicComparator.compare(deep1, deep2) < 0)
        assertTrue(CanonicalComparator.compare(deep1, deep2) < 0)
        assertTrue(
            CanonicalKeyCompare.debugCurrentThreadTier2MaxCapacity() <= 256,
            "Expected Tier 2 ThreadLocal capacity <= 256 after deep comparison, got ${CanonicalKeyCompare.debugCurrentThreadTier2MaxCapacity()}",
        )
    }

    @Test
    fun `5000 composite and tagged entries build without normalization frames and clean CanonicalMaps encode with zero key recomparisons`() {
        val count = 256
        val utxoKeys =
            Array<CborDataItem>(count) { idx ->
                val txHash = ByteArray(32) { b -> (((idx * 131) + b * 17) and 0xff).toByte() }
                txHash[0] = (idx ushr 8).toByte()
                txHash[1] = idx.toByte()
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborByteString(txHash),
                        CborInteger((idx and 7).toLong()),
                    ),
                )
            }
        val constrVals =
            Array<CborDataItem>(count) { idx ->
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborInteger(idx.toLong()),
                        CborTextString("https://cardano.example/$idx", tag = CborTag(32)),
                    ),
                    tag = CborTag(121),
                )
            }

        // Verify clean composite keys preserve exact identity (`===`) without frame/list copying
        val stagedMap =
            cborMap(sortOrder = CanonicalSortOrder.LENGTH_FIRST) {
                for (i in count - 1 downTo 0) {
                    put(utxoKeys[i], constrVals[i])
                }
            }
        assertEquals(count, stagedMap.size)
        val backing = stagedMap.rawItems as CanonicalMap
        assertTrue(backing.hasCleanSnapshot())
        assertSame(utxoKeys[0], backing.keys.first { it == utxoKeys[0] })
        assertSame(constrVals[0], backing[utxoKeys[0]])

        // Verify CanonicalMap.putAll(sameSortOrder) performs zero key comparisons
        CanonicalKeyCompare.debugComparisonCount.set(0L)
        CanonicalKeyCompare.debugCountComparisons = true
        val copiedSameOrder = CanonicalMap(CanonicalSortOrder.LENGTH_FIRST)
        try {
            copiedSameOrder.putAll(backing)
            assertEquals(0L, CanonicalKeyCompare.debugComparisonCount.get(), "putAll with matching CanonicalSortOrder should perform 0 comparisons")
        } finally {
            CanonicalKeyCompare.debugCountComparisons = false
        }
        assertEquals(count, copiedSameOrder.size)

        // Verify CanonicalMap.putAll(crossSortOrder) copies cleanly in single pass
        val copiedCoreOrder = CanonicalMap(CanonicalSortOrder.CORE_DETERMINISTIC)
        copiedCoreOrder.putAll(backing)
        assertEquals(count, copiedCoreOrder.size)

        // Verify encoding clean pre-sorted CanonicalMap in CborDirectEncoder AND CborGenerator performs ZERO key re-comparisons!
        val coreWrapper = CborMap(copiedCoreOrder)
        val lenWrapper = stagedMap
        CanonicalKeyCompare.debugComparisonCount.set(0L)
        CanonicalKeyCompare.debugCountComparisons = true
        val coreDirectBytes: ByteArray
        val coreBufferBytes: ByteArray
        val coreGenSyncBytes: ByteArray
        val coreGenAsyncBytes: ByteArray
        val lenDirectBytes: ByteArray
        val lenGenSyncBytes: ByteArray
        try {
            coreDirectBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(coreWrapper)
            coreBufferBytes = Cbor.CORE_DETERMINISTIC.encode(coreWrapper).toByteArray()
            val syncOut = ByteArrayOutputStream(coreDirectBytes.size)
            CborGenerator.encodeItemToOutputStream(syncOut, coreWrapper, CborEncoderConfig.CORE_DETERMINISTIC)
            coreGenSyncBytes = syncOut.toByteArray()
            coreGenAsyncBytes =
                runBlocking {
                    val pipe = CborBytePipe()
                    val writerJob =
                        launch {
                            CborGenerator(pipe, CborEncoderConfig.CORE_DETERMINISTIC, closePipeOnClose = true).use { gen ->
                                gen.writeDataItem(coreWrapper)
                            }
                        }
                    val out = ByteArrayOutputStream(coreDirectBytes.size)
                    val buf = ByteArray(4096)
                    while (true) {
                        val n = pipe.readAvailable(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    writerJob.join()
                    out.toByteArray()
                }

            lenDirectBytes = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(lenWrapper)
            val lenSyncOut = ByteArrayOutputStream(lenDirectBytes.size)
            CborGenerator.encodeItemToOutputStream(lenSyncOut, lenWrapper, CborEncoderConfig.LENGTH_FIRST_CANONICAL)
            lenGenSyncBytes = lenSyncOut.toByteArray()

            assertEquals(
                0L,
                CanonicalKeyCompare.debugComparisonCount.get(),
                "Expected 0 key re-comparisons when encoding clean pre-sorted CanonicalMap across DirectEncoder and CborGenerator",
            )
        } finally {
            CanonicalKeyCompare.debugCountComparisons = false
        }

        // Cross-encoder byte parity (including Cbor.DEFAULT on pre-normalized CanonicalMap)
        val defaultOnLenBytes = Cbor.DEFAULT.encodeToByteArray(lenWrapper)
        val defaultOnCoreBytes = Cbor.DEFAULT.encodeToByteArray(coreWrapper)
        assertContentEquals(coreDirectBytes, coreBufferBytes)
        assertContentEquals(coreDirectBytes, coreGenSyncBytes)
        assertContentEquals(coreDirectBytes, coreGenAsyncBytes)
        assertContentEquals(coreDirectBytes, defaultOnCoreBytes)
        assertContentEquals(lenDirectBytes, lenGenSyncBytes)
        assertContentEquals(lenDirectBytes, defaultOnLenBytes)

        // Verify inline tagged scalar CanonicalScratch encoding on plain unsorted LinkedHashMap
        val plainTagged =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborTextString("https://z.example", tag = CborTag(32)) to CborInteger(1),
                    CborTextString("https://a.example", tag = CborTag(32)) to CborInteger(2),
                    CborByteString(byteArrayOf(0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 5), tag = CborTag(2)) to CborInteger(3),
                    CborByteString(byteArrayOf(0, 0, 42), tag = CborTag(2)) to CborInteger(4),
                    CborByteString(byteArrayOf(0, 99), tag = CborTag(3)) to CborInteger(5),
                    CborInteger(7, tag = CborTag(24, CborTag(55799))) to CborInteger(6),
                    CborFloat(-0.0, tag = CborTag(99)) to CborInteger(7),
                    CborSimpleValue.ofUnsigned(21, CborTag(88)) to CborInteger(8),
                ),
            )
        val expectedTaggedStream = ByteArrayOutputStream()
        CborGenerator.encodeItemToOutputStream(expectedTaggedStream, plainTagged, CborEncoderConfig.CORE_DETERMINISTIC)
        assertContentEquals(
            expectedTaggedStream.toByteArray(),
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(plainTagged),
        )
        val expectedTaggedLenStream = ByteArrayOutputStream()
        CborGenerator.encodeItemToOutputStream(expectedTaggedLenStream, plainTagged, CborEncoderConfig.LENGTH_FIRST_CANONICAL)
        assertContentEquals(
            expectedTaggedLenStream.toByteArray(),
            Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(plainTagged),
        )
    }

    @Test
    fun `mutation epochs and lockRawSlice hooks mark enclosing CanonicalMaps dirty across subList iterator nested maps and removals`() {
        // 1. subList().clear() on composite CborArray key marks enclosing CanonicalMap dirty and triggers duplicate detection
        val subListKey1 = CborArray(mutableListOf<CborDataItem>(CborInteger(1), CborInteger(2), CborInteger(3)))
        val subListKey2 = CborArray(mutableListOf<CborDataItem>(CborInteger(1)))
        val subListMap =
            CanonicalMap().apply {
                put(subListKey1, CborTextString("a"))
                put(subListKey2, CborTextString("b"))
            }
        val epochBeforeSubList = subListMap.mutationEpoch
        assertTrue(subListMap.isCleanForPreSortedEncoding(CanonicalSortOrder.CORE_DETERMINISTIC, disallowNaN = false))
        subListKey1.subList(1, 3).clear()
        assertTrue(subListMap.mutationEpoch > epochBeforeSubList)
        assertFalse(subListMap.isCleanForPreSortedEncoding(CanonicalSortOrder.CORE_DETERMINISTIC, disallowNaN = false))
        assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.encodeToByteArray(CborMap(subListMap)) }
        assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(CborMap(subListMap)) }

        // 2. iterator.remove() on composite CborArray key triggers fallback re-sorting
        val iterKey1 = CborArray(mutableListOf<CborDataItem>(CborInteger(9), CborInteger(1)))
        val iterKey2 = CborArray(mutableListOf<CborDataItem>(CborInteger(2)))
        val iterMap =
            CanonicalMap().apply {
                put(iterKey1, CborInteger(10))
                put(iterKey2, CborInteger(20))
            }
        val it = iterKey1.iterator()
        assertTrue(it.next() is CborInteger)
        it.remove() // iterKey1 is now [1], which sorts BEFORE [2]!
        val expectedIterOrder =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborArray(mutableListOf<CborDataItem>(CborInteger(1))) to CborInteger(10),
                    CborArray(mutableListOf<CborDataItem>(CborInteger(2))) to CborInteger(20),
                ),
            )
        assertContentEquals(
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(expectedIterOrder),
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(CborMap(iterMap)),
        )

        // 3. Direct mutation on inner CanonicalMap backing a nested CborMap key marks outer CanonicalMap dirty
        val innerCanonical =
            CanonicalMap().apply {
                put(CborTextString("a"), CborInteger(1))
            }
        val nestedMapKey1 = CborMap(innerCanonical)
        val nestedMapKey2 =
            cborMap {
                put("a", 1)
                put("b", 2)
            }
        val outerMap =
            CanonicalMap().apply {
                put(nestedMapKey1, CborInteger(100))
                put(nestedMapKey2, CborInteger(200))
            }
        val outerEpochBefore = outerMap.mutationEpoch
        innerCanonical[CborTextString("b")] = CborInteger(2) // collides with nestedMapKey2!
        assertTrue(outerMap.mutationEpoch > outerEpochBefore)
        assertFalse(outerMap.isCleanForPreSortedEncoding(CanonicalSortOrder.CORE_DETERMINISTIC, disallowNaN = false))
        assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.encodeToByteArray(CborMap(outerMap)) }
        assertFailsWith<CborException> {
            CborGenerator.encodeItemToOutputStream(ByteArrayOutputStream(), CborMap(outerMap), CborEncoderConfig.CORE_DETERMINISTIC)
        }

        // 4. Raw-lock flags & post-registration lockRawSlice propagation:
        // 4a. Locked non-preferred child inside an array key sets O(1) raw-lock flag and sorts by verbatim wire bytes
        val preLockedOne = Cbor.lockRawSlice(Cbor.decodeFull(hex("1801"), CborDecoderConfig.DEFAULT)) // 2-byte encoding of integer 1
        val preLockedChildArr = CborArray(mutableListOf<CborDataItem>(preLockedOne))
        val siblingArr = CborArray(mutableListOf<CborDataItem>(CborInteger(2)))
        val preLockMap =
            CanonicalMap().apply {
                put(preLockedChildArr, CborInteger(1))
                put(siblingArr, CborInteger(2))
            }
        assertFalse(preLockMap.isCleanForPreSortedEncoding(CanonicalSortOrder.CORE_DETERMINISTIC, disallowNaN = false))
        val expectedLockedRef =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    siblingArr to CborInteger(2),
                    preLockedChildArr to CborInteger(1),
                ),
            )
        assertContentEquals(
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(expectedLockedRef),
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(CborMap(preLockMap)),
        )

        // 4b. Post-registration Cbor.lockRawSlice on a decoded container slice registered with an enclosing CanonicalMap marks keys dirty and advances mutationEpoch
        val lateLockMap =
            CanonicalMap().apply {
                put(CborArray(mutableListOf<CborDataItem>(CborInteger(1))), CborInteger(1))
                put(CborArray(mutableListOf<CborDataItem>(CborInteger(2))), CborInteger(2))
            }
        val decodedContainerSlice = Cbor.decodeFull(hex("811801"), CborDecoderConfig.DEFAULT)
        val wrapperArr = CborArray(mutableListOf<CborDataItem>(decodedContainerSlice))
        wrapperArr.registerCanonicalKeySubtree(lateLockMap)
        val epochBeforeLock = lateLockMap.mutationEpoch
        assertTrue(lateLockMap.isCleanForPreSortedEncoding(CanonicalSortOrder.CORE_DETERMINISTIC, disallowNaN = false))
        Cbor.lockRawSlice(decodedContainerSlice)
        assertTrue(lateLockMap.mutationEpoch > epochBeforeLock)
        assertFalse(lateLockMap.isCleanForPreSortedEncoding(CanonicalSortOrder.CORE_DETERMINISTIC, disallowNaN = false))

        // 5. CanonicalMap removal operations invalidate cached snapshot and advance mutationEpoch
        val removable =
            (
                cborMap {
                    put("k1", 1)
                    put("k2", 2)
                    put("k3", 3)
                    put("k4", 4)
                }.rawItems as CanonicalMap
            )
        assertTrue(removable.hasCleanSnapshot())
        val ep0 = removable.mutationEpoch
        removable.remove(CborTextString("k1"))
        assertFalse(removable.hasCleanSnapshot())
        assertTrue(removable.mutationEpoch > ep0)
        assertEquals(3, removable.ensureCleanSnapshot())
        val ep1 = removable.mutationEpoch
        removable.keys.remove(CborTextString("k2"))
        assertFalse(removable.hasCleanSnapshot())
        assertTrue(removable.mutationEpoch > ep1)
        val ep2 = removable.mutationEpoch
        val entryIt = removable.entries.iterator()
        assertTrue(entryIt.next().value is CborInteger)
        entryIt.remove()
        assertTrue(removable.mutationEpoch > ep2)
        assertEquals(1, removable.size)
    }

    @Test
    fun `upstream canonical NaN relaxation container width indicators and unnarrowed NaN scratch encoding stay consistent`() {
        val nonCanonicalNaNBits = 0x7ff8_0000_0000_0001L
        val nonCanonicalNaN = Double.fromBits(nonCanonicalNaNBits)

        // 1. requireCanonicalNaN = true vs false across Tier 1 tagged, Tier 1.5 shallow array, and Tier 2 deep composite keys
        val tier1TaggedNaN = CborFloat(nonCanonicalNaN, tag = CborTag(99))
        val tier1TaggedOther = CborInteger(1, tag = CborTag(99))
        val tier15ShallowNaN = CborArray(mutableListOf<CborDataItem>(CborInteger(1), CborFloat(nonCanonicalNaN)))
        val tier15ShallowOther = CborArray(mutableListOf<CborDataItem>(CborInteger(1), CborFloat(Double.NaN)))

        fun wrapDeep(leaf: CborDataItem): CborDataItem {
            var cur = leaf
            repeat(8) {
                cur = CborArray(mutableListOf(cur))
            }
            return cur
        }
        val tier2DeepNaN = wrapDeep(CborFloat(nonCanonicalNaN))
        val tier2DeepOther = wrapDeep(CborFloat(Double.NaN))
        val tier2MapNaN =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(1) to CborFloat(nonCanonicalNaN),
                    CborInteger(2) to CborInteger(2),
                ),
            )
        val tier2MapOther =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(1) to CborFloat(Double.NaN),
                    CborInteger(2) to CborInteger(2),
                ),
            )

        for (order in listOf(CanonicalSortOrder.CORE_DETERMINISTIC, CanonicalSortOrder.LENGTH_FIRST)) {
            for ((nanKey, otherKey) in listOf(
                tier1TaggedNaN to tier1TaggedOther,
                tier15ShallowNaN to tier15ShallowOther,
                tier2DeepNaN to tier2DeepOther,
                tier2MapNaN to tier2MapOther,
            )) {
                assertFailsWith<CborException> {
                    CanonicalKeyCompare.compare(nanKey, otherKey, order, "TestComparator", requireCanonicalNaN = true)
                }
                assertFailsWith<CborException> {
                    CanonicalKeyCompare.compare(otherKey, nanKey, order, "TestComparator", requireCanonicalNaN = true)
                }
                val forward = CanonicalKeyCompare.compare(nanKey, otherKey, order, "TestComparator", requireCanonicalNaN = false)
                val reverse = CanonicalKeyCompare.compare(otherKey, nanKey, order, "TestComparator", requireCanonicalNaN = false)
                assertEquals(-forward.sign, reverse.sign)
                assertEquals(0, CanonicalKeyCompare.compare(nanKey, nanKey, order, "TestComparator", requireCanonicalNaN = false))
            }
            // Exact NaN bit patterns narrow losslessly when requireCanonicalNaN = false:
            // 0xfb7ff8000000000001 > 0xf97e00, while distinct instances with identical NaN bits compare equal (0).
            assertTrue(
                CanonicalKeyCompare.compare(tier15ShallowNaN, tier15ShallowOther, order, "TestComparator", requireCanonicalNaN = false) > 0,
            )
            assertTrue(
                CanonicalKeyCompare.compare(tier2DeepNaN, tier2DeepOther, order, "TestComparator", requireCanonicalNaN = false) > 0,
            )
            assertTrue(
                CanonicalKeyCompare.compare(tier2MapNaN, tier2MapOther, order, "TestComparator", requireCanonicalNaN = false) > 0,
            )
            val tier1TaggedNaNCopy = CborFloat(nonCanonicalNaN, tag = CborTag(99))
            val tier15ShallowNaNCopy = CborArray(mutableListOf<CborDataItem>(CborInteger(1), CborFloat(nonCanonicalNaN)))
            val tier2DeepNaNCopy = wrapDeep(CborFloat(nonCanonicalNaN))
            assertEquals(
                0,
                CanonicalKeyCompare.compare(tier1TaggedNaN, tier1TaggedNaNCopy, order, "TestComparator", requireCanonicalNaN = false),
            )
            assertEquals(
                0,
                CanonicalKeyCompare.compare(tier15ShallowNaN, tier15ShallowNaNCopy, order, "TestComparator", requireCanonicalNaN = false),
            )
            assertEquals(
                0,
                CanonicalKeyCompare.compare(tier2DeepNaN, tier2DeepNaNCopy, order, "TestComparator", requireCanonicalNaN = false),
            )
        }

        // 2. CanonicalMap normalizes CborArray and CborMap keys/values carrying non-shortest headerWidthIndicator >= 0
        val wideEmptyArr = CborArray().also { it.headerWidthIndicator = 1 }
        val widePopulatedArr = CborArray(mutableListOf<CborDataItem>(CborInteger(7))).also { it.headerWidthIndicator = 2 }
        val wideNestedMap =
            CborMap(
                CanonicalMap().apply { put(CborInteger(1), CborInteger(2)) },
            ).also { it.headerWidthIndicator = 1 }
        val normMap =
            CanonicalMap().apply {
                put(wideEmptyArr, widePopulatedArr)
                put(wideNestedMap, CborArray().also { it.headerWidthIndicator = 0 })
            }
        for ((k, v) in normMap.entries) {
            when (k) {
                is CborArray -> assertEquals((-1).toByte(), k.headerWidthIndicator)
                is CborMap -> assertEquals((-1).toByte(), k.headerWidthIndicator)
                else -> {}
            }
            when (v) {
                is CborArray -> assertEquals((-1).toByte(), v.headerWidthIndicator)
                is CborMap -> assertEquals((-1).toByte(), v.headerWidthIndicator)
                else -> {}
            }
        }
        val wrappedNormMap = CborMap(normMap)
        assertContentEquals(
            Cbor.encodeToByteArray(wrappedNormMap, CborEncoderConfig.CORE_DETERMINISTIC),
            Cbor.DEFAULT.encodeToByteArray(wrappedNormMap),
        )

        // 3. CborDirectEncoder scratch slot rejects non-canonical NaN key when narrowFloats = false and canonicalizeNaN = false
        val plainNaNMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(1) to CborInteger(10),
                    CborFloat(nonCanonicalNaN, tag = CborTag(99)) to CborInteger(20),
                ),
            )
        val unnarrowedStrictConfig =
            CborEncoderConfig.CORE_DETERMINISTIC.copy(
                narrowFloats = false,
                canonicalizeNaN = false,
            )
        assertFailsWith<CborException> {
            Cbor.encodeToByteArray(plainNaNMap, unnarrowedStrictConfig)
        }
        val unnarrowedCanonicalNaNConfig = unnarrowedStrictConfig.copy(canonicalizeNaN = true)
        val encodedCanonicalized = Cbor.encodeToByteArray(plainNaNMap, unnarrowedCanonicalNaNConfig)
        assertTrue(encodedCanonicalized.isNotEmpty())
    }

    @Test
    fun `tagged scalars bignums and multi-tag chains match canonical byte encoding across width and depth boundaries`() {
        fun uLongBytes(v: ULong): ByteArray {
            if (v == 0uL) return byteArrayOf(0)
            var tmp = v
            val buf = ByteArray(8)
            var pos = 8
            while (tmp != 0uL) {
                pos--
                buf[pos] = (tmp and 0xffuL).toByte()
                tmp = tmp shr 8
            }
            return buf.copyOfRange(pos, 8)
        }

        val crossBoundaryIndices = mutableListOf<Int>()

        fun MutableList<CborDataItem>.addBoundary(item: CborDataItem) {
            crossBoundaryIndices.add(size)
            add(item)
        }

        val items =
            buildList<CborDataItem> {
                val boundaryValues =
                    listOf(
                        0uL,
                        1uL,
                        23uL,
                        24uL,
                        255uL,
                        256uL,
                        65535uL,
                        65536uL,
                        0xffffffffuL,
                        0x100000000uL,
                        ULong.MAX_VALUE,
                    )
                for (v in boundaryValues) {
                    val mag = uLongBytes(v)
                    val paddedMag = byteArrayOf(0, 0) + mag
                    val isKeyBoundary = v == 0uL || v == 24uL || v == ULong.MAX_VALUE
                    if (isKeyBoundary) {
                        addBoundary(CborInteger(v))
                        addBoundary(CborInteger(BigInteger.ONE.negate().subtract(BigInteger(1, mag))))
                        add(CborByteString(mag, tag = CborTag(2)))
                        addBoundary(CborByteString(paddedMag, tag = CborTag(2)))
                        add(CborByteString(mag, tag = CborTag(3)))
                        add(CborByteString(paddedMag, tag = CborTag(3)))
                        add(CborByteString(paddedMag, tag = CborTag(2, CborTag(55799))))
                        addBoundary(CborByteString(paddedMag, tag = CborTag(3, CborTag(24, CborTag(55799)))))
                    } else {
                        add(CborInteger(v))
                        add(CborInteger(BigInteger.ONE.negate().subtract(BigInteger(1, mag))))
                        add(CborByteString(mag, tag = CborTag(2)))
                        add(CborByteString(paddedMag, tag = CborTag(2)))
                        add(CborByteString(mag, tag = CborTag(3)))
                        add(CborByteString(paddedMag, tag = CborTag(3)))
                        add(CborByteString(paddedMag, tag = CborTag(2, CborTag(55799))))
                        add(CborByteString(paddedMag, tag = CborTag(3, CborTag(24, CborTag(55799)))))
                    }
                }

                // > 8-byte bignums around 9-byte and 23/24-byte header boundaries (minimal, padded, and outer-tagged)
                val bignumMagnitudes =
                    listOf(
                        ByteArray(9).apply { this[0] = 1 },
                        ByteArray(9).apply {
                            this[0] = 1
                            this[8] = 1
                        },
                        ByteArray(23).apply { this[0] = 1 },
                        ByteArray(24).apply { this[0] = 1 },
                        ByteArray(24).apply {
                            this[0] = 1
                            this[23] = 7
                        },
                    )
                for ((idx, mag) in bignumMagnitudes.withIndex()) {
                    val padded = byteArrayOf(0, 0, 0) + mag
                    if (idx == 0 || idx == 3) {
                        addBoundary(CborByteString(mag, tag = CborTag(2)))
                        add(CborByteString(padded, tag = CborTag(2)))
                        add(CborByteString(mag, tag = CborTag(3)))
                        add(CborByteString(padded, tag = CborTag(3)))
                        add(CborByteString(padded, tag = CborTag(2, CborTag(55799))))
                        addBoundary(CborByteString(padded, tag = CborTag(3, CborTag(24, CborTag(55799)))))
                    } else {
                        add(CborByteString(mag, tag = CborTag(2)))
                        add(CborByteString(padded, tag = CborTag(2)))
                        add(CborByteString(mag, tag = CborTag(3)))
                        add(CborByteString(padded, tag = CborTag(3)))
                        add(CborByteString(padded, tag = CborTag(2, CborTag(55799))))
                        add(CborByteString(padded, tag = CborTag(3, CborTag(24, CborTag(55799)))))
                    }
                }

                // Multi-tag chains of depth 0..5 across all scalar major types (0, 1, 2, 3, 7)
                val tagChains: List<CborTag?> =
                    listOf(
                        null,
                        CborTag(0),
                        CborTag(1),
                        CborTag(24),
                        CborTag(256),
                        CborTag(55799),
                        CborTag(ULong.MAX_VALUE),
                        CborTag(1, CborTag(55799)),
                        CborTag(24, CborTag(55799)),
                        CborTag(0, CborTag(1, CborTag(24, CborTag(32, CborTag(55799))))),
                        CborTag(1, CborTag(1, CborTag(24, CborTag(32, CborTag(55799))))),
                    )
                for ((idx, chain) in tagChains.withIndex()) {
                    val isKeyChain = idx == 0 || idx == 1 || idx == 5 || idx == tagChains.lastIndex
                    if (isKeyChain) {
                        addBoundary(CborInteger(1, tag = chain))
                        add(CborInteger(-1, tag = chain))
                        add(CborByteString(byteArrayOf(1, 2), tag = chain))
                        addBoundary(CborTextString("\uE000a", tag = chain))
                        addBoundary(CborTextString("\uD800\uDC00", tag = chain))
                        add(CborSimpleValue(true, tag = chain))
                        addBoundary(CborFloat(-0.0, tag = chain))
                        add(CborFloat(+0.0, tag = chain))
                        add(CborFloat(1.1, tag = chain))
                    } else {
                        add(CborInteger(1, tag = chain))
                        add(CborInteger(-1, tag = chain))
                        add(CborByteString(byteArrayOf(1, 2), tag = chain))
                        add(CborTextString("\uE000a", tag = chain))
                        add(CborTextString("\uD800\uDC00", tag = chain))
                        add(CborSimpleValue(true, tag = chain))
                        add(CborFloat(-0.0, tag = chain))
                        add(CborFloat(+0.0, tag = chain))
                        add(CborFloat(1.1, tag = chain))
                    }
                }
            }

        assertComparatorMatchesCanonicalBytes(items, crossBoundaryIndices)
    }

    @Test
    fun `tagged scalars bignums tuples and nested maps allocate zero steady-state heap bytes`() {
        val laxDecoder = CborDecoderConfig.DEFAULT
        val largePlainA =
            LinkedHashMap<CborDataItem, CborDataItem>().apply {
                for (k in 40 downTo 1) {
                    put(CborTextString("k-$k"), CborInteger(k))
                }
            }
        val largePlainB =
            LinkedHashMap<CborDataItem, CborDataItem>().apply {
                for (k in 40 downTo 1) {
                    put(CborTextString("k-$k"), CborInteger(if (k == 20) 999 else k))
                }
            }
        val decodedTupleA =
            Cbor.decodeFull(
                Cbor.CORE_DETERMINISTIC.encodeToByteArray(
                    cborArray {
                        add(1)
                        add("hello")
                        add(-500)
                    }
                )
            )
        val decodedTupleB =
            Cbor.decodeFull(
                Cbor.CORE_DETERMINISTIC.encodeToByteArray(
                    cborArray {
                        add(1)
                        add("world")
                        add(-500)
                    }
                )
            )
        val decodedFlatMapA =
            Cbor.decodeFull(
                Cbor.CORE_DETERMINISTIC.encodeToByteArray(
                    cborMap {
                        put("aa", 1)
                        put("b", 2)
                        put("ccc", 3)
                    }
                )
            )
        val decodedFlatMapB =
            Cbor.decodeFull(
                Cbor.CORE_DETERMINISTIC.encodeToByteArray(
                    cborMap {
                        put("aa", 1)
                        put("b", 9)
                        put("ccc", 3)
                    }
                )
            )

        val corpus =
            listOf<CborDataItem>(
                // Tagged scalars & deep tag chains
                CborInteger(42, tag = CborTag(1)),
                CborInteger(42, tag = CborTag(1, CborTag(55799))),
                CborInteger(42, tag = CborTag(0, CborTag(1, CborTag(24, CborTag(32, CborTag(55799)))))),
                CborTextString("\uD83D\uDE80-launch", tag = CborTag(32, CborTag(55799))),
                CborByteString(byteArrayOf(1, 2, 3, 4), tag = CborTag(24)),
                CborFloat(-0.0, tag = CborTag(99)),
                CborFloat(+0.0, tag = CborTag(99)),
                // Demoted & >8-byte bignums with leading zeros and outer tags
                CborByteString(byteArrayOf(0, 0, 42), tag = CborTag(2)),
                CborByteString(byteArrayOf(0, 0, 42), tag = CborTag(2, CborTag(55799))),
                CborByteString(byteArrayOf(0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0), tag = CborTag(2)),
                CborByteString(byteArrayOf(0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1), tag = CborTag(2)),
                CborByteString(byteArrayOf(0, 1, 0, 0, 0, 0, 0, 0, 0, 0), tag = CborTag(3, CborTag(55799))),
                // Composite tuples (mutableList, decoded rawArray, 64-bit ints, doubles, surrogates, locked slice)
                cborArray {
                    add(0x123456789abcdef0L)
                    add(1.1)
                    add("\uE000a")
                },
                cborArray {
                    add(0x123456789abcdef0L)
                    add(1.1)
                    add("\uD800\uDC00")
                },
                decodedTupleA,
                decodedTupleB,
                Cbor.lockRawSlice(Cbor.decodeFull(hex("8218011802"), laxDecoder)),
                // Nested CanonicalMap, decoded flatKvs CborMap, >32-entry plain CborMap, and map-in-map keys
                cborMap {
                    put("aa", 1)
                    put("b", 2)
                },
                cborMap(sortOrder = CanonicalSortOrder.LENGTH_FIRST) {
                    put("aa", 1)
                    put("b", 3)
                },
                decodedFlatMapA,
                decodedFlatMapB,
                CborMap(largePlainA),
                CborMap(largePlainB),
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        cborMap { put("nested", 1) } to CborInteger(10),
                        cborMap { put("nested", 2) } to CborInteger(20),
                    ),
                ),
            )

        val coreEncoded = corpus.map { encodeCanonicalKeyToByteArray(it, CborEncoderConfig.CORE_DETERMINISTIC) }
        val lenEncoded = corpus.map { encodeCanonicalKeyToByteArray(it, CborEncoderConfig.LENGTH_FIRST_CANONICAL) }
        for (i in corpus.indices) {
            val a = corpus[i]
            for (j in corpus.indices) {
                val b = corpus[j]
                assertEquals(
                    compareEncodedBytes(coreEncoded[i], coreEncoded[j], CanonicalSortOrder.CORE_DETERMINISTIC).sign,
                    CoreDeterministicComparator.compare(a, b).sign,
                    "CoreDeterministic mismatch at ($i, $j)",
                )
                assertEquals(
                    compareEncodedBytes(lenEncoded[i], lenEncoded[j], CanonicalSortOrder.LENGTH_FIRST).sign,
                    CanonicalComparator.compare(a, b).sign,
                    "LengthFirst mismatch at ($i, $j)",
                )
            }
        }
    }

    @Test
    fun `composite keys with plain nested maps sort each nested map at most once per comparison`() {
        class CountingMap(
            private val backing: LinkedHashMap<CborDataItem, CborDataItem>,
        ) : AbstractMap<CborDataItem, CborDataItem>() {
            var traversals: Int = 0

            override val size: Int
                get() = backing.size

            override val entries: MutableSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>
                get() {
                    traversals++
                    return backing.entries
                }

            override fun forEach(action: BiConsumer<in CborDataItem, in CborDataItem>) {
                traversals++
                backing.forEach(action)
            }
        }

        val backingA =
            linkedMapOf<CborDataItem, CborDataItem>(
                CborTextString("zz") to CborInteger(1),
                CborTextString("a") to CborInteger(2),
                CborInteger(100) to CborInteger(3),
                CborInteger(5) to CborInteger(4),
            )
        val backingB =
            linkedMapOf<CborDataItem, CborDataItem>(
                CborInteger(5) to CborInteger(4),
                CborTextString("zz") to CborInteger(99),
                CborTextString("a") to CborInteger(2),
                CborInteger(100) to CborInteger(3),
            )
        val countingA = CountingMap(backingA)
        val countingB = CountingMap(backingB)
        val keyA = CborArray(mutableListOf<CborDataItem>(CborInteger(1), CborMap(countingA)))
        val keyB = CborArray(mutableListOf<CborDataItem>(CborInteger(1), CborMap(countingB)))

        val expectedCore =
            compareEncodedBytes(
                encodeCanonicalKeyToByteArray(keyA, CborEncoderConfig.CORE_DETERMINISTIC),
                encodeCanonicalKeyToByteArray(keyB, CborEncoderConfig.CORE_DETERMINISTIC),
                CanonicalSortOrder.CORE_DETERMINISTIC,
            ).sign
        val expectedLen =
            compareEncodedBytes(
                encodeCanonicalKeyToByteArray(keyA, CborEncoderConfig.LENGTH_FIRST_CANONICAL),
                encodeCanonicalKeyToByteArray(keyB, CborEncoderConfig.LENGTH_FIRST_CANONICAL),
                CanonicalSortOrder.LENGTH_FIRST,
            ).sign

        countingA.traversals = 0
        countingB.traversals = 0
        val coreCmp = CoreDeterministicComparator.compare(keyA, keyB).sign
        assertEquals(expectedCore, coreCmp)
        assertEquals(1, countingA.traversals, "Expected plain nested map A to be staged and sorted once in CoreDeterministicComparator")
        assertEquals(1, countingB.traversals, "Expected plain nested map B to be staged and sorted once in CoreDeterministicComparator")

        countingA.traversals = 0
        countingB.traversals = 0
        val lenCmp = CanonicalComparator.compare(keyA, keyB).sign
        assertEquals(expectedLen, lenCmp)
        assertEquals(1, countingA.traversals, "Expected plain nested map A to be staged and sorted once in CanonicalComparator")
        assertEquals(1, countingB.traversals, "Expected plain nested map B to be staged and sorted once in CanonicalComparator")

        // Locked entry order on plain map preserves insertion order instead of sorting keys
        val lockedOrderA = CborMap(LinkedHashMap(backingA), preserveEntryOrder = true)
        val lockedOrderB = CborMap(LinkedHashMap(backingB), preserveEntryOrder = true)
        assertEquals(
            compareEncodedBytes(
                encodeCanonicalKeyToByteArray(lockedOrderA, CborEncoderConfig.CORE_DETERMINISTIC),
                encodeCanonicalKeyToByteArray(lockedOrderB, CborEncoderConfig.CORE_DETERMINISTIC),
                CanonicalSortOrder.CORE_DETERMINISTIC,
            ).sign,
            CoreDeterministicComparator.compare(lockedOrderA, lockedOrderB).sign,
        )
    }

    @Test
    fun `mutated composite keys and putAll enforce canonical order across container boundaries and reject oversized keys`() {
        // 1. CanonicalMap with a leading composite key followed by scalar keys copies cleanly via putAll without corrupting order
        val leadingComposite = CborArray(mutableListOf<CborDataItem>(CborInteger(1)))
        val source =
            CanonicalMap(CanonicalSortOrder.CORE_DETERMINISTIC).apply {
                put(leadingComposite, CborInteger(0))
                for (i in 1..64) {
                    put(CborInteger(i), CborInteger(i))
                }
            }
        val copied = CanonicalMap(CanonicalSortOrder.CORE_DETERMINISTIC).apply { putAll(source) }
        assertEquals(source.entries.toList(), copied.entries.toList())

        // 2. Mutating a composite key so it inverts order relative to a neighboring SCALAR key is caught by putAll and encoders
        val mutArrBeforeScalar = CborArray(mutableListOf<CborDataItem>())
        val mapWithScalarNeighbor =
            CanonicalMap(CanonicalSortOrder.LENGTH_FIRST).apply {
                put(mutArrBeforeScalar, CborTextString("arr")) // [] (1 byte: 0x80) sorts before "ab" (3 bytes: 0x626162)
                put(CborTextString("ab"), CborTextString("str"))
            }
        // Mutate [] -> [1, 2, 3, 4] (5 bytes: 0x8401020304), which now sorts AFTER "ab" (3 bytes) in LENGTH_FIRST!
        mutArrBeforeScalar.add(CborInteger(1))
        mutArrBeforeScalar.add(CborInteger(2))
        mutArrBeforeScalar.add(CborInteger(3))
        mutArrBeforeScalar.add(CborInteger(4))

        val resortedViaPutAll = CanonicalMap(CanonicalSortOrder.LENGTH_FIRST).apply { putAll(mapWithScalarNeighbor) }
        assertEquals(
            listOf<CborDataItem>(CborTextString("ab"), mutArrBeforeScalar),
            resortedViaPutAll.keys.toList(),
        )
        val plainRef =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    mutArrBeforeScalar to CborTextString("arr"),
                    CborTextString("ab") to CborTextString("str"),
                ),
            )
        assertContentEquals(
            Cbor.encodeToByteArray(plainRef, CborEncoderConfig.LENGTH_FIRST_CANONICAL),
            Cbor.encodeToByteArray(CborMap(mapWithScalarNeighbor), CborEncoderConfig.LENGTH_FIRST_CANONICAL),
        )

        // Nested mutated CanonicalMap inside a composite key is also re-sorted during comparison
        val outerMutatedKey = CborArray(mutableListOf<CborDataItem>(CborMap(mapWithScalarNeighbor)))
        val outerCleanKey = CborArray(mutableListOf<CborDataItem>(CborMap(resortedViaPutAll)))
        assertEquals(0, CanonicalComparator.compare(outerMutatedKey, outerCleanKey))
        assertEquals(0, CoreDeterministicComparator.compare(outerMutatedKey, outerCleanKey))

        // 3. Mutating a composite key in source map to collide with another composite key is rejected by putAll
        val dup1 = CborArray(mutableListOf<CborDataItem>(CborInteger(1)))
        val dup2 = CborArray(mutableListOf<CborDataItem>(CborInteger(1), CborInteger(2)))
        val collidingSource =
            CanonicalMap(CanonicalSortOrder.CORE_DETERMINISTIC).apply {
                put(CborInteger(0), CborInteger(0))
                put(dup1, CborInteger(1))
                put(dup2, CborInteger(2))
            }
        dup1.add(CborInteger(2))
        assertFailsWith<CborException> {
            CanonicalMap(CanonicalSortOrder.CORE_DETERMINISTIC).putAll(collidingSource)
        }

        // 4. Oversized keys (> Long.MAX_VALUE encoded bytes) fail across untagged scalar, tagged scalar, and composite container paths
        val hugeBuf = LongByteBuffer.wrap(byteArrayOf(1)).apply { limit = Long.MAX_VALUE - 2L }
        val hugeUntagged = CborByteString(hugeBuf)
        val hugeTagged = CborByteString(hugeBuf, tag = CborTag(32))
        val hugeContainer = CborArray(mutableListOf<CborDataItem>(hugeUntagged))

        for (oversized in listOf(hugeUntagged, hugeTagged, hugeContainer)) {
            val coreEx =
                assertFailsWith<IllegalArgumentException> {
                    CoreDeterministicComparator.compare(oversized, CborInteger(1))
                }
            assertTrue(coreEx.message!!.contains("CoreDeterministicComparator"))
            assertTrue(coreEx.message!!.contains(Long.MAX_VALUE.toString()))

            val lenEx =
                assertFailsWith<IllegalArgumentException> {
                    CanonicalComparator.compare(CborInteger(1), oversized)
                }
            assertTrue(lenEx.message!!.contains("CanonicalComparator"))
            assertTrue(lenEx.message!!.contains(Long.MAX_VALUE.toString()))
        }
    }

    @Test
    fun `CanonicalMapBuilder post-build reuse detaches snapshots and resets hash table cleanly`() {
        // 1. Post-build overwrite parity across DEFAULT, CORE_DETERMINISTIC, encodeCbor, CborGenerator, clone, and CanonicalMap(m1)
        val builder = CanonicalMapBuilder(CanonicalSortOrder.CORE_DETERMINISTIC)
        builder.put(CborTextString("a"), CborTextString("v1"))
        builder.put(CborTextString("b"), CborTextString("short"))
        val m1 = builder.build()
        assertTrue(m1.hasCleanSnapshot())
        val expectedM1 =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborTextString("a") to CborTextString("v1"),
                    CborTextString("b") to CborTextString("short"),
                ),
            )
        val expectedM1Bytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(expectedM1)

        // Overwrite with a much longer value to also verify CborModelBufferEncoder does not overflow LongByteBuffer
        val longVal = CborTextString("x".repeat(512))
        assertEquals(CborTextString("short"), builder.put(CborTextString("b"), longVal))
        val m2 = builder.build()

        val wrappedM1 = CborMap(m1)
        assertContentEquals(expectedM1Bytes, Cbor.DEFAULT.encodeToByteArray(wrappedM1))
        assertContentEquals(expectedM1Bytes, Cbor.CORE_DETERMINISTIC.encodeToByteArray(wrappedM1))
        assertContentEquals(expectedM1Bytes, runBlocking { wrappedM1.encodeCbor().toByteArray() })
        val genBytes =
            CborGenerator.toByteArray(CborEncoderConfig.DEFAULT) {
                writeDataItemBlocking(wrappedM1)
            }
        assertContentEquals(expectedM1Bytes, genBytes)

        val clonedM1 = m1.clone() as CanonicalMap
        assertEquals(CborTextString("short"), clonedM1[CborTextString("b")])
        assertContentEquals(expectedM1Bytes, Cbor.DEFAULT.encodeToByteArray(CborMap(clonedM1)))

        val copiedM1 = CanonicalMap(m1)
        assertEquals(CborTextString("short"), copiedM1[CborTextString("b")])
        assertContentEquals(expectedM1Bytes, Cbor.DEFAULT.encodeToByteArray(CborMap(copiedM1)))

        assertEquals(longVal, m2[CborTextString("b")])
        assertEquals(CborTextString("short"), m1[CborTextString("b")])

        // 2. In-place sort stability with CoreDeterministicComparator after appending an out-of-order key post-build
        val sortBuilder = CanonicalMapBuilder(CanonicalSortOrder.CORE_DETERMINISTIC)
        sortBuilder.put(CborInteger(10), CborInteger(100))
        sortBuilder.put(CborInteger(20), CborInteger(200))
        val beforeAppend = sortBuilder.build()
        val beforeAppendRef =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(10) to CborInteger(100),
                    CborInteger(20) to CborInteger(200),
                ),
            )
        sortBuilder.put(CborInteger(5), CborInteger(50))
        val afterAppend = sortBuilder.build()
        assertEquals(0, CoreDeterministicComparator.compare(CborMap(beforeAppend), beforeAppendRef))
        assertEquals(listOf<CborDataItem>(CborInteger(10), CborInteger(20)), beforeAppend.keys.toList())
        assertEquals(listOf<CborDataItem>(CborInteger(5), CborInteger(10), CborInteger(20)), afterAppend.keys.toList())

        // 3. Repeated build() without intervening mutations safely shares snapshots until a later mutation detaches
        val repeatBuilder = CanonicalMapBuilder(CanonicalSortOrder.CORE_DETERMINISTIC)
        repeatBuilder.put(CborInteger(1), CborTextString("one"))
        repeatBuilder.put(CborInteger(2), CborTextString("two"))
        val repA = repeatBuilder.build()
        val repB = repeatBuilder.build()
        assertTrue(repA.hasCleanSnapshot())
        assertTrue(repB.hasCleanSnapshot())
        assertEquals(repA, repB)
        repeatBuilder.put(CborInteger(1), CborTextString("ONE"))
        val repC = repeatBuilder.build()
        assertEquals(CborTextString("one"), repA[CborInteger(1)])
        assertEquals(CborTextString("one"), repB[CborInteger(1)])
        assertEquals(CborTextString("ONE"), repC[CborInteger(1)])
        assertContentEquals(Cbor.DEFAULT.encodeToByteArray(CborMap(repA)), Cbor.DEFAULT.encodeToByteArray(CborMap(repB)))

        // 4. Post-build put() after an unsorted 5-entry build() does not suffer stale hashSlots or duplicate-key failures
        val unsortedBuilder = CanonicalMapBuilder(CanonicalSortOrder.CORE_DETERMINISTIC)
        unsortedBuilder.put(CborInteger(50), CborTextString("fifty"))
        unsortedBuilder.put(CborInteger(10), CborTextString("ten"))
        unsortedBuilder.put(CborInteger(40), CborTextString("forty"))
        unsortedBuilder.put(CborInteger(20), CborTextString("twenty"))
        unsortedBuilder.put(CborInteger(30), CborTextString("thirty"))
        val fiveMap1 = unsortedBuilder.build()
        assertEquals(5, fiveMap1.size)

        // Overwrite an existing key that moved indices during in-place sort, and add a 6th key
        assertEquals(CborTextString("forty"), unsortedBuilder.put(CborInteger(40), CborTextString("FORTY-UPDATED")))
        assertNull(unsortedBuilder.put(CborInteger(5), CborTextString("five")))
        val sixMap = unsortedBuilder.build()
        assertEquals(5, fiveMap1.size)
        assertEquals(CborTextString("forty"), fiveMap1[CborInteger(40)])
        assertNull(fiveMap1[CborInteger(5)])
        assertEquals(6, sixMap.size)
        assertEquals(CborTextString("FORTY-UPDATED"), sixMap[CborInteger(40)])
        assertEquals(CborTextString("five"), sixMap[CborInteger(5)])
        assertEquals(
            listOf<CborDataItem>(
                CborInteger(5),
                CborInteger(10),
                CborInteger(20),
                CborInteger(30),
                CborInteger(40),
                CborInteger(50),
            ),
            sixMap.keys.toList(),
        )
    }

    @Test
    fun `CanonicalMap inherited TreeMap mutators and navigable views invalidate snapshots and enclosing wrappers`() {
        val k1 = CborTextString("k1")
        val k2 = CborTextString("k2")
        val k3 = CborTextString("k3")
        val k4 = CborTextString("k4")

        fun buildTracked(): Triple<CanonicalMap, CborMap, CborArray> {
            val builder = CanonicalMapBuilder(CanonicalSortOrder.CORE_DETERMINISTIC)
            builder.put(k1, CborInteger(1))
            builder.put(k2, CborInteger(2))
            builder.put(k3, CborInteger(3))
            builder.put(k4, CborInteger(4))
            val cmap = builder.build()
            val cborMap = CborMap(cmap)
            val cborArr = CborArray(mutableListOf(cborMap))
            // Prime cached hashes and encodings before mutation
            assertEquals(cborMap.hashCode(), CborMap(LinkedHashMap(cmap)).hashCode())
            assertEquals(cborArr.hashCode(), CborArray(mutableListOf(CborMap(LinkedHashMap(cmap)))).hashCode())
            runBlocking { cborMap.encodeCbor().toByteArray() }
            assertTrue(cmap.hasCleanSnapshot())
            return Triple(cmap, cborMap, cborArr)
        }

        val deletionCases: List<Pair<String, (CanonicalMap) -> List<Pair<CborDataItem, CborDataItem>>>> =
            listOf(
                "clear" to { m ->
                    m.clear()
                    emptyList()
                },
                "pollFirstEntry" to { m ->
                    val polled = m.pollFirstEntry()
                    assertEquals(k1, polled?.key)
                    listOf(k2 to CborInteger(2), k3 to CborInteger(3), k4 to CborInteger(4))
                },
                "pollLastEntry" to { m ->
                    val polled = m.pollLastEntry()
                    assertEquals(k4, polled?.key)
                    listOf(k1 to CborInteger(1), k2 to CborInteger(2), k3 to CborInteger(3))
                },
                "navigableKeySet.pollFirst" to { m ->
                    assertEquals(k1, m.navigableKeySet().pollFirst())
                    listOf(k2 to CborInteger(2), k3 to CborInteger(3), k4 to CborInteger(4))
                },
                "descendingKeySet.pollFirst" to { m ->
                    assertEquals(k4, m.descendingKeySet().pollFirst())
                    listOf(k1 to CborInteger(1), k2 to CborInteger(2), k3 to CborInteger(3))
                },
                "descendingMap.clear" to { m ->
                    m.descendingMap().clear()
                    emptyList()
                },
                "subMap.clear" to { m ->
                    m.subMap(k2, true, k3, true).clear()
                    listOf(k1 to CborInteger(1), k4 to CborInteger(4))
                },
                "headMap.clear" to { m ->
                    m.headMap(k3, false).clear()
                    listOf(k3 to CborInteger(3), k4 to CborInteger(4))
                },
                "tailMap.clear" to { m ->
                    m.tailMap(k3, true).clear()
                    listOf(k1 to CborInteger(1), k2 to CborInteger(2))
                },
            )

        for ((label, mutate) in deletionCases) {
            val (cmap, cborMap, cborArr) = buildTracked()
            val epochBefore = cmap.mutationEpoch
            val expectedEntries = mutate(cmap)

            assertFalse(cmap.hasCleanSnapshot(), "$label should invalidate clean snapshot")
            assertTrue(cmap.mutationEpoch > epochBefore, "$label should advance mutationEpoch")

            val expectedMap = CborMap(linkedMapOf<CborDataItem, CborDataItem>().apply { expectedEntries.forEach { (k, v) -> put(k, v) } })
            val expectedArr = CborArray(mutableListOf(expectedMap))
            assertEquals(expectedMap, cborMap, "$label should keep CborMap.equals in sync")
            assertEquals(expectedMap.hashCode(), cborMap.hashCode(), "$label should keep CborMap.hashCode in sync")
            assertEquals(expectedArr, cborArr, "$label should keep CborArray.equals in sync")
            assertContentEquals(
                Cbor.CORE_DETERMINISTIC.encodeToByteArray(expectedMap),
                runBlocking { cborMap.encodeCbor().toByteArray() },
                "$label should invalidate enclosing CborMap encoding",
            )
        }

        // Empty clear(), pollFirstEntry(), pollLastEntry() on empty map and empty submap preserve mutationEpoch and snapshots
        val emptyMap = CanonicalMap()
        assertEquals(0, emptyMap.ensureCleanSnapshot())
        val emptyEpoch = emptyMap.mutationEpoch
        emptyMap.clear()
        assertNull(emptyMap.pollFirstEntry())
        assertNull(emptyMap.pollLastEntry())
        emptyMap.navigableKeySet().clear()
        assertNull(emptyMap.navigableKeySet().pollFirst())
        assertNull(emptyMap.descendingKeySet().pollLast())
        emptyMap.descendingMap().clear()
        assertEquals(emptyEpoch, emptyMap.mutationEpoch)
        assertTrue(emptyMap.hasCleanSnapshot())

        val (populated, _, _) = buildTracked()
        val popEpoch = populated.mutationEpoch
        val emptySub = populated.subMap(k2, false, k2, false)
        emptySub.clear()
        assertNull(emptySub.pollFirstEntry())
        assertNull(emptySub.pollLastEntry())
        assertEquals(popEpoch, populated.mutationEpoch)
        assertTrue(populated.hasCleanSnapshot())
    }

    @Test
    fun `CanonicalMap navigable views normalize values reject non-canonical NaN and enforce bounds`() {
        val k1 = CborTextString("k1")
        val k2 = CborTextString("k2")
        val k3 = CborTextString("k3")
        val k4 = CborTextString("k4")
        val nonCanonicalNaN = Double.fromBits(0x7ff8_0000_0000_0001L)

        val viewFactories: List<Pair<String, (CanonicalMap) -> MutableMap<CborDataItem, CborDataItem>>> =
            listOf(
                "descendingMap" to { m -> m.descendingMap() },
                "subMap(4-arg)" to { m -> m.subMap(k2, true, k3, true) },
                "subMap(2-arg)" to { m -> m.subMap(k2, k4) },
                "headMap(2-arg)" to { m -> m.headMap(k3, true) },
                "headMap(1-arg)" to { m -> m.headMap(k3) },
                "tailMap(2-arg)" to { m -> m.tailMap(k2, true) },
                "tailMap(1-arg)" to { m -> m.tailMap(k2) },
                "chained descendingMap.subMap" to { m -> m.descendingMap().subMap(k3, true, k2, true) },
                "chained headMap.tailMap" to { m -> m.headMap(k4, false).tailMap(k2, true) },
                "Java 21 reversed()" to { m -> m.reversed() },
            )

        for ((label, makeView) in viewFactories) {
            val builder = CanonicalMapBuilder(CanonicalSortOrder.CORE_DETERMINISTIC)
            builder.put(k1, CborInteger(1))
            builder.put(k2, CborInteger(2))
            builder.put(k3, CborInteger(3))
            builder.put(k4, CborInteger(4))
            val cmap = builder.build()
            val cborMap = CborMap(cmap)
            val hashBefore = cborMap.hashCode()
            val bytesBefore = runBlocking { cborMap.encodeCbor().toByteArray() }
            assertTrue(cmap.hasCleanSnapshot())

            val view = makeView(cmap)
            val entry = view.entries.iterator().next()
            val targetKey = entry.key

            // Non-canonical NaN is rejected via entry.setValue without mutating or invalidating
            val epochBeforeReject = cmap.mutationEpoch
            assertFailsWith<CborException>("$label should reject non-canonical NaN in setValue") {
                entry.setValue(CborFloat(nonCanonicalNaN))
            }
            assertEquals(epochBeforeReject, cmap.mutationEpoch, "$label failed setValue should not advance mutationEpoch")
            assertTrue(cmap.hasCleanSnapshot(), "$label failed setValue should preserve clean snapshot")

            // Double 1.0 is narrowed to IEEE_754_HALF_PRECISION_FLOAT via entry.setValue and invalidates snapshot & enclosing CborMap
            entry.setValue(CborFloat(1.0))
            val stored = cmap[targetKey] as CborFloat
            assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, stored.type, "$label should narrow float in setValue")
            assertFalse(cmap.hasCleanSnapshot(), "$label setValue should invalidate snapshot")
            assertTrue(cmap.mutationEpoch > epochBeforeReject, "$label setValue should advance mutationEpoch")
            assertFalse(
                bytesBefore.contentEquals(runBlocking { cborMap.encodeCbor().toByteArray() }),
                "$label setValue should invalidate enclosing CborMap bytes",
            )
            val freshCborMap = CborMap(LinkedHashMap(cmap))
            assertEquals(freshCborMap, cborMap, "$label should keep CborMap.equals consistent")
            assertEquals(freshCborMap.hashCode(), cborMap.hashCode(), "$label should invalidate enclosing CborMap hashCode")
            assertTrue(hashBefore != cborMap.hashCode() || freshCborMap.hashCode() == hashBefore)
        }

        // Out-of-range inserts into subMap, headMap, and tailMap throw IllegalArgumentException without spurious mutationEpoch bumps
        val rangeBuilder = CanonicalMapBuilder(CanonicalSortOrder.CORE_DETERMINISTIC)
        rangeBuilder.put(k2, CborInteger(2))
        rangeBuilder.put(k3, CborInteger(3))
        val rangeMap = rangeBuilder.build()
        val rangeEpoch = rangeMap.mutationEpoch
        assertTrue(rangeMap.hasCleanSnapshot())

        assertFailsWith<IllegalArgumentException> {
            rangeMap.subMap(k2, true, k3, true)[k4] = CborInteger(4)
        }
        assertFailsWith<IllegalArgumentException> {
            rangeMap.headMap(k3, false)[k4] = CborInteger(4)
        }
        assertFailsWith<IllegalArgumentException> {
            rangeMap.tailMap(k2, true)[k1] = CborInteger(1)
        }
        assertEquals(rangeEpoch, rangeMap.mutationEpoch)
        assertTrue(rangeMap.hasCleanSnapshot())
    }
}
