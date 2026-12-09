package technology.westberg.kotlinx.cbor

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalComparator
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import technology.westberg.kotlinx.cbor.canonical.CanonicalMapBuilder
import technology.westberg.kotlinx.cbor.canonical.CoreDeterministicComparator
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborDiagnosticNotation
import technology.westberg.kotlinx.cbor.model.CborEmbedded
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTags
import technology.westberg.kotlinx.cbor.model.CborTextString
import java.io.ByteArrayOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class UnifiedKeyNormalizerFlowAndSurrogateTest {
    private fun encodeBlockingWithGenerator(
        item: CborDataItem,
        config: CborEncoderConfig,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        CborGenerator.toOutputStream(out, config).use { gen ->
            gen.writeDataItemBlocking(item)
        }
        return out.toByteArray()
    }

    private suspend fun encodeSuspendWithGenerator(
        item: CborDataItem,
        config: CborEncoderConfig,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        CborGenerator.toOutputStream(out, config).use { gen ->
            gen.writeDataItem(item)
        }
        return out.toByteArray()
    }

    @Test
    fun `composite bignum and composite or scalar NaN keys collide under plain and streaming encoders`(): Unit =
        runBlocking {
            val bignumCollision =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborArray(mutableListOf(CborInteger(1L))) to CborInteger(10L),
                        CborArray(mutableListOf(CborByteString(byteArrayOf(0x01), tag = CborTag(2uL)))) to CborInteger(20L),
                    ),
                )

            // Encoding first with normalizeBignums = false succeeds and must NOT cache PLAIN_KEYS_NORMALIZED
            val unnormalizedBytes = Cbor.DEFAULT.encodeToByteArray(bignumCollision)
            assertEquals(2, (Cbor.decodeFull(unnormalizedBytes) as CborMap).size)

            val bignumCfg = CborEncoderConfig(normalizeBignums = true, allowDuplicateMapKeys = false)
            val bignumCbor = Cbor(encoderConfig = bignumCfg)
            assertFailsWith<CborException> { bignumCbor.encodeToByteArray(bignumCollision) }
            assertFailsWith<CborException> { bignumCbor.encode(bignumCollision, null) }
            assertFailsWith<CborException> { bignumCbor.encode(bignumCollision, LongByteBuffer.allocate(64)) }
            assertFailsWith<CborException> { CborEmbedded.encodeSequence(listOf(bignumCollision), config = bignumCfg) }
            assertFailsWith<CborException> { encodeBlockingWithGenerator(bignumCollision, bignumCfg) }
            assertFailsWith<CborException> { encodeSuspendWithGenerator(bignumCollision, bignumCfg) }

            // Streaming writeStartMap + writeDataItemBlocking and Flow-backed maps also reject composite bignum collisions
            assertFailsWith<CborException> {
                CborGenerator.toOutputStream(ByteArrayOutputStream(), bignumCfg).use { gen ->
                    gen.writeStartMapBlocking(2L)
                    gen.writeDataItemBlocking(CborArray(mutableListOf(CborInteger(1L))))
                    gen.writeDataItemBlocking(CborInteger(10L))
                    gen.writeDataItemBlocking(CborArray(mutableListOf(CborByteString(byteArrayOf(0x01), tag = CborTag(2uL)))))
                    gen.writeDataItemBlocking(CborInteger(20L))
                    gen.writeEndMapBlocking()
                }
            }
            assertFailsWith<CborException> {
                val flowMap =
                    CborMap(
                        chunked = true,
                        chunkWriterFlow =
                            flowOf<Pair<CborDataItem, CborDataItem>>(
                                CborArray(mutableListOf(CborInteger(1L))) to CborInteger(10L),
                                CborArray(mutableListOf(CborByteString(byteArrayOf(0x01), tag = CborTag(2uL)))) to CborInteger(20L),
                            ),
                    )
                encodeSuspendWithGenerator(flowMap, bignumCfg)
            }

            // Deep (> 64 levels) composite bignum collision exercises iterative fallback in normalizePlainKeyForDuplicateCheck
            fun wrapNestedArray(
                leaf: CborDataItem,
                depth: Int,
            ): CborDataItem {
                var cur = leaf
                repeat(depth) {
                    cur = CborArray(mutableListOf(cur))
                }
                return cur
            }
            val deepCollision =
                CborMap(
                    linkedMapOf(
                        wrapNestedArray(CborInteger(1L), 72) to CborInteger(10L),
                        wrapNestedArray(CborByteString(byteArrayOf(0x01), tag = CborTag(2uL)), 72) to CborInteger(20L),
                    ),
                )
            assertFailsWith<CborException> { bignumCbor.encodeToByteArray(deepCollision) }
            assertFailsWith<CborException> { encodeBlockingWithGenerator(deepCollision, bignumCfg) }

            // Distinct NaN payloads in scalar keys and composite array/map/tagged keys collide under canonicalizeNaN = true
            val nan1 = CborFloat(Double.fromBits(0x7ff8000000000001L), CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT)
            val nan2 = CborFloat(Double.fromBits(0x7ff8000000000002L), CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT)

            val scalarNanCollision =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        nan1 to CborInteger(10L),
                        nan2 to CborInteger(20L),
                    ),
                )
            val compositeNanCollision =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborArray(mutableListOf(nan1)) to CborInteger(10L),
                        CborArray(mutableListOf(nan2)) to CborInteger(20L),
                    ),
                )
            val nestedMapNanCollision =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborTextString("k") to nan1), tag = CborTag(999uL)) to
                            CborInteger(10L),
                        CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborTextString("k") to nan2), tag = CborTag(999uL)) to
                            CborInteger(20L),
                    ),
                )

            // Pre-encoding under DEFAULT (canonicalizeNaN = false) succeeds and must NOT poison plain-key cache
            Cbor.DEFAULT.encodeToByteArray(scalarNanCollision)
            Cbor.DEFAULT.encodeToByteArray(compositeNanCollision)

            val nanCfg = CborEncoderConfig(canonicalizeNaN = true, allowDuplicateMapKeys = false)
            val nanCbor = Cbor(encoderConfig = nanCfg)
            for (item in listOf(scalarNanCollision, compositeNanCollision, nestedMapNanCollision)) {
                assertFailsWith<CborException> { nanCbor.encodeToByteArray(item) }
                assertFailsWith<CborException> { nanCbor.encode(item, null) }
                assertFailsWith<CborException> { encodeBlockingWithGenerator(item, nanCfg) }
                assertFailsWith<CborException> { encodeSuspendWithGenerator(item, nanCfg) }
            }

            // Streaming writeStartMap + writeDataItemBlocking and Flow-backed maps also reject scalar/composite NaN collisions
            assertFailsWith<CborException> {
                CborGenerator.toOutputStream(ByteArrayOutputStream(), nanCfg).use { gen ->
                    gen.writeStartMapBlocking(2L)
                    gen.writeDataItemBlocking(nan1)
                    gen.writeDataItemBlocking(CborInteger(10L))
                    gen.writeDataItemBlocking(nan2)
                    gen.writeDataItemBlocking(CborInteger(20L))
                    gen.writeEndMapBlocking()
                }
            }
            assertFailsWith<CborException> {
                val flowNan =
                    CborMap(
                        chunked = true,
                        chunkWriterFlow =
                            flowOf<Pair<CborDataItem, CborDataItem>>(
                                nan1 to CborInteger(10L),
                                nan2 to CborInteger(20L),
                            ),
                    )
                encodeSuspendWithGenerator(flowNan, nanCfg)
            }

            // Decoded flat/kvSlice map with retainParsedSlices = false also enforces composite key normalization
            val decodedCompositeWire = Cbor.DEFAULT.encodeToByteArray(bignumCollision)
            val decodedComposite = Cbor.decodeFull(decodedCompositeWire)
            val noSlicesBignumCbor =
                Cbor(
                    encoderConfig =
                        CborEncoderConfig(
                            normalizeBignums = true,
                            retainParsedSlices = false,
                            allowDuplicateMapKeys = false,
                        ),
                )
            assertFailsWith<CborException> { noSlicesBignumCbor.encodeToByteArray(decodedComposite) }
            assertFailsWith<CborException> { bignumCbor.encodeToByteArray(decodedComposite) }
        }

    @Test
    fun `unlocked KEEP_ALL duplicate maps bypass retained slices and fail while locked slices emit verbatim`(): Unit =
        runBlocking {
            val keepAllDecoder = Cbor(decoderConfig = CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL))
            val dupMapWire = "a2616101616102".hexToByteArray() // {"a": 1, "a": 2}
            val outerArrayWire = "81a2616101616102".hexToByteArray() // [{"a": 1, "a": 2}]
            val outerMapWire = "a16178a2616101616102".hexToByteArray() // {"x": {"a": 1, "a": 2}}

            // 1. Top-level unlocked KEEP_ALL duplicate map
            val unlockedTop = keepAllDecoder.decodeFull(dupMapWire) as CborMap
            assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(unlockedTop) }
            assertFailsWith<CborException> { Cbor.DEFAULT.encode(unlockedTop, null) }
            assertFailsWith<CborException> { encodeBlockingWithGenerator(unlockedTop, CborEncoderConfig.DEFAULT) }
            assertFailsWith<CborException> { encodeSuspendWithGenerator(unlockedTop, CborEncoderConfig.DEFAULT) }

            // 2. Nested inside unmaterialized LazySliceMutableList and LazySliceMutableMap
            val unlockedInLazyArray = keepAllDecoder.decodeFull(outerArrayWire) as CborArray
            assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(unlockedInLazyArray) }
            assertFailsWith<CborException> {
                encodeBlockingWithGenerator(keepAllDecoder.decodeFull(outerArrayWire), CborEncoderConfig.DEFAULT)
            }
            assertFailsWith<CborException> {
                encodeSuspendWithGenerator(keepAllDecoder.decodeFull(outerArrayWire), CborEncoderConfig.DEFAULT)
            }

            val unlockedInLazyMap = keepAllDecoder.decodeFull(outerMapWire) as CborMap
            assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(unlockedInLazyMap) }
            assertFailsWith<CborException> {
                encodeBlockingWithGenerator(keepAllDecoder.decodeFull(outerMapWire), CborEncoderConfig.DEFAULT)
            }

            // 3. Diagnostic KEEP_ALL map also fails when unlocked under DEFAULT
            val diagKeepAll =
                CborDiagnosticNotation.parse(
                    "{\"a\": 1, \"a\": 2}",
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
                )
            assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(diagKeepAll) }
            assertFailsWith<CborException> { encodeBlockingWithGenerator(diagKeepAll, CborEncoderConfig.DEFAULT) }

            // 4. Locked slices preserve verbatim duplicate bytes
            val lockedTop = Cbor.lockRawSlice(keepAllDecoder.decodeFull(dupMapWire))
            assertContentEquals(dupMapWire, Cbor.DEFAULT.encodeToByteArray(lockedTop))
            assertContentEquals(dupMapWire, encodeBlockingWithGenerator(lockedTop, CborEncoderConfig.DEFAULT))
            assertContentEquals(dupMapWire, encodeSuspendWithGenerator(lockedTop, CborEncoderConfig.DEFAULT))

            val lockedArray = Cbor.lockRawSlice(keepAllDecoder.decodeFull(outerArrayWire))
            assertContentEquals(outerArrayWire, Cbor.DEFAULT.encodeToByteArray(lockedArray))
            assertContentEquals(outerArrayWire, encodeBlockingWithGenerator(lockedArray, CborEncoderConfig.DEFAULT))

            // 5. allowDuplicateMapKeys = true permits unlocked KEEP_ALL maps
            val allowDupsCbor = Cbor(encoderConfig = CborEncoderConfig(allowDuplicateMapKeys = true))
            assertContentEquals(dupMapWire, allowDupsCbor.encodeToByteArray(keepAllDecoder.decodeFull(dupMapWire)))
            assertContentEquals(
                dupMapWire,
                encodeBlockingWithGenerator(keepAllDecoder.decodeFull(dupMapWire), allowDupsCbor.encoderConfig),
            )

            // 6. CborTags peer copies sharing SharedEntryPairs still bypass retained slices and fail when unlocked
            val taggedDupMapWire = "d820a2616101616102".hexToByteArray() // 32({"a": 1, "a": 2})
            val taggedDup = keepAllDecoder.decodeFull(taggedDupMapWire) as CborMap
            val untaggedPeer = CborTags.untag(taggedDup) as CborMap
            val retaggedPeer = CborTags.withOuterTag(untaggedPeer, 32L) as CborMap
            assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(taggedDup) }
            assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(untaggedPeer) }
            assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(retaggedPeer) }
            assertFailsWith<CborException> { encodeBlockingWithGenerator(untaggedPeer, CborEncoderConfig.DEFAULT) }
            assertContentEquals(dupMapWire, allowDupsCbor.encodeToByteArray(untaggedPeer))
            assertContentEquals(taggedDupMapWire, allowDupsCbor.encodeToByteArray(retaggedPeer))
        }

    @Test
    fun `CborGenerator definiteLengthsOnly preserves or rejects duplicate Flow map entries per allowDuplicateMapKeys`(): Unit =
        runBlocking {
            fun newDupFlowMap(): CborMap =
                CborMap(
                    chunked = true,
                    chunkWriterFlow =
                        flowOf<Pair<CborDataItem, CborDataItem>>(
                            CborTextString("a") to CborInteger(1L),
                            CborTextString("a") to CborInteger(2L),
                        ),
                )

            val rejectCfg = CborEncoderConfig(definiteLengthsOnly = true, allowDuplicateMapKeys = false)
            assertFailsWith<CborException> { encodeBlockingWithGenerator(newDupFlowMap(), rejectCfg) }
            assertFailsWith<CborException> { encodeSuspendWithGenerator(newDupFlowMap(), rejectCfg) }

            val allowCfg = CborEncoderConfig(definiteLengthsOnly = true, allowDuplicateMapKeys = true)
            val expectedHex = "a2616101616102"
            assertEquals(expectedHex, encodeBlockingWithGenerator(newDupFlowMap(), allowCfg).toHexString())
            assertEquals(expectedHex, encodeSuspendWithGenerator(newDupFlowMap(), allowCfg).toHexString())

            // Nested Flow map inside CborArray under definiteLengthsOnly = true
            val nestedAllow = CborArray(mutableListOf<CborDataItem>(newDupFlowMap()))
            assertEquals("81$expectedHex", encodeBlockingWithGenerator(nestedAllow, allowCfg).toHexString())
            assertEquals(
                "81$expectedHex",
                encodeSuspendWithGenerator(CborArray(mutableListOf<CborDataItem>(newDupFlowMap())), allowCfg).toHexString(),
            )
        }

    @Test
    fun `CanonicalMap CanonicalMapBuilder CoreDeterministicComparator and CanonicalComparator collect Flow maps and reject duplicates`() {
        fun newUniqueFlowMap(): CborMap =
            CborMap(
                chunked = true,
                chunkWriterFlow =
                    flowOf<Pair<CborDataItem, CborDataItem>>(
                        CborTextString("bb") to CborInteger(2L),
                        CborTextString("a") to CborInteger(1L),
                    ),
            )

        fun newDupFlowMap(): CborMap =
            CborMap(
                chunked = true,
                chunkWriterFlow =
                    flowOf<Pair<CborDataItem, CborDataItem>>(
                        CborTextString("a") to CborInteger(1L),
                        CborTextString("a") to CborInteger(2L),
                    ),
            )

        fun newBignumDupFlowMap(): CborMap =
            CborMap(
                chunked = true,
                chunkWriterFlow =
                    flowOf<Pair<CborDataItem, CborDataItem>>(
                        CborInteger(1L) to CborInteger(10L),
                        CborByteString(byteArrayOf(0x01), tag = CborTag(2uL)) to CborInteger(20L),
                    ),
            )

        val expectedMaterialized =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborTextString("a") to CborInteger(1L),
                    CborTextString("bb") to CborInteger(2L),
                ),
            )

        // Unique-key Flow maps are collected and normalized across constructors, putAll, put, and comparators
        val fromCtor = CanonicalMap(newUniqueFlowMap())
        assertEquals(listOf(CborTextString("a"), CborTextString("bb")), fromCtor.keys.toList())

        val fromPutAll = CanonicalMap().apply { putAll(newUniqueFlowMap()) }
        assertEquals(fromCtor, fromPutAll)

        val fromBuilder = CanonicalMapBuilder().apply { putAll(newUniqueFlowMap()) }.build()
        assertEquals(fromCtor, fromBuilder)

        val fromNestedPut =
            CanonicalMap().apply {
                put(CborTextString("nested"), newUniqueFlowMap())
            }
        assertEquals(2, (fromNestedPut[CborTextString("nested")] as CborMap).size)

        // Deeply nested Flow map (> MAX_FAST_NORM_DEPTH) exercises normalizeCanonicalItemIterative
        var deepNested: CborDataItem = newUniqueFlowMap()
        repeat(10) {
            deepNested = CborArray(mutableListOf(deepNested))
        }
        val fromDeepPut = CanonicalMap().apply { put(CborTextString("deep"), deepNested) }
        var cursor = fromDeepPut[CborTextString("deep")]!!
        repeat(10) { cursor = (cursor as CborArray)[0] }
        assertEquals(2, (cursor as CborMap).size)

        assertEquals(0, CoreDeterministicComparator.compare(newUniqueFlowMap(), expectedMaterialized))
        assertEquals(0, CanonicalComparator.compare(newUniqueFlowMap(), expectedMaterialized))
        // Flow maps inside composite keys in comparators
        assertEquals(
            0,
            CoreDeterministicComparator.compare(
                CborArray(mutableListOf<CborDataItem>(newUniqueFlowMap())),
                CborArray(mutableListOf<CborDataItem>(expectedMaterialized)),
            ),
        )
        assertEquals(
            0,
            CanonicalComparator.compare(
                CborArray(mutableListOf<CborDataItem>(newUniqueFlowMap())),
                CborArray(mutableListOf<CborDataItem>(expectedMaterialized)),
            ),
        )

        // Duplicate-key Flow maps (literal and canonical-bignum collision) throw CborException everywhere
        for (factory in listOf(::newDupFlowMap, ::newBignumDupFlowMap)) {
            assertFailsWith<CborException> { CanonicalMap(factory()) }
            assertFailsWith<CborException> { CanonicalMap().putAll(factory()) }
            assertFailsWith<CborException> { CanonicalMapBuilder().putAll(factory()) }
            assertFailsWith<CborException> { CanonicalMap().put(CborTextString("k"), factory()) }
            assertFailsWith<CborException> {
                var deepDup: CborDataItem = factory()
                repeat(10) { deepDup = CborArray(mutableListOf(deepDup)) }
                CanonicalMap().put(CborTextString("deepDup"), deepDup)
            }
            assertFailsWith<CborException> { CoreDeterministicComparator.compare(factory(), expectedMaterialized) }
            assertFailsWith<CborException> { CanonicalComparator.compare(factory(), expectedMaterialized) }
            assertFailsWith<CborException> {
                CoreDeterministicComparator.compare(
                    CborArray(mutableListOf<CborDataItem>(factory())),
                    CborArray(mutableListOf<CborDataItem>(expectedMaterialized)),
                )
            }
            assertFailsWith<CborException> {
                CanonicalComparator.compare(
                    CborArray(mutableListOf<CborDataItem>(factory())),
                    CborArray(mutableListOf<CborDataItem>(expectedMaterialized)),
                )
            }
        }
    }

    @Test
    fun `canonical definite and streaming encoders plus CanonicalMap reject unpaired surrogates in any text chunk`(): Unit =
        runBlocking {
            val loneSurrogateChunked =
                CborTextString(
                    chunked = true,
                    chunks =
                        mutableListOf(
                            CborTextString("ok-prefix"),
                            CborTextString("bad-\uD83D"),
                        ),
                )
            val splitPairAcrossChunks =
                CborTextString(
                    chunked = true,
                    chunks =
                        mutableListOf(
                            CborTextString("head-\uD83D"),
                            CborTextString("\uDE80-tail"),
                        ),
                )

            for (badText in listOf(loneSurrogateChunked, splitPairAcrossChunks)) {
                val asValueInMap = CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborTextString("k") to badText))
                val asKeyInMap = CborMap(linkedMapOf<CborDataItem, CborDataItem>(badText to CborInteger(1L)))

                for (cbor in listOf(
                    Cbor.CORE_DETERMINISTIC,
                    Cbor.LENGTH_FIRST_CANONICAL,
                    Cbor(encoderConfig = CborEncoderConfig(definiteLengthsOnly = true)),
                    Cbor.DEFAULT,
                )) {
                    for (target in listOf(badText, asValueInMap, asKeyInMap)) {
                        assertFailsWith<CborException> { cbor.encodeToByteArray(target) }
                        assertFailsWith<CborException> { cbor.encode(target, null) }
                        assertFailsWith<CborException> { encodeBlockingWithGenerator(target, cbor.encoderConfig) }
                        assertFailsWith<CborException> { encodeSuspendWithGenerator(target, cbor.encoderConfig) }
                    }
                }

                // CanonicalMap.put and CanonicalMapBuilder.put reject bad chunked text in both keys and values
                for (order in listOf(CanonicalSortOrder.CORE_DETERMINISTIC, CanonicalSortOrder.LENGTH_FIRST)) {
                    assertFailsWith<CborException> { CanonicalMap(order).put(badText, CborInteger(1L)) }
                    assertFailsWith<CborException> { CanonicalMap(order).put(CborTextString("v"), badText) }
                    assertFailsWith<CborException> { CanonicalMapBuilder(order).put(badText, CborInteger(1L)) }
                    assertFailsWith<CborException> { CanonicalMapBuilder(order).put(CborTextString("v"), badText) }
                }

                // Comparators also reject bad chunked text
                assertFailsWith<CborException> { CoreDeterministicComparator.compare(badText, CborTextString("z")) }
                assertFailsWith<CborException> { CanonicalComparator.compare(badText, CborTextString("z")) }
            }

            // Flow-backed CborTextString with split surrogate chunks also throws CborException in CborGenerator
            for (cfg in listOf(
                CborEncoderConfig.DEFAULT,
                CborEncoderConfig(definiteLengthsOnly = true),
                CborEncoderConfig.CORE_DETERMINISTIC,
            )) {
                val flowBad =
                    CborTextString(
                        chunked = true,
                        chunkWriterFlow =
                            flowOf(
                                CborTextString("head-\uD83D"),
                                CborTextString("\uDE80-tail"),
                            ),
                    )
                assertFailsWith<CborException> { encodeBlockingWithGenerator(flowBad, cfg) }
                val flowBadSuspend =
                    CborTextString(
                        chunked = true,
                        chunkWriterFlow =
                            flowOf(
                                CborTextString("head-\uD83D"),
                                CborTextString("\uDE80-tail"),
                            ),
                    )
                assertFailsWith<CborException> { encodeSuspendWithGenerator(flowBadSuspend, cfg) }
            }
        }

    @Test
    fun `CanonicalMapBuilder reuse across build and put preserves immutable prior snapshots and accurate hash lookups`() {
        for (order in listOf(CanonicalSortOrder.CORE_DETERMINISTIC, CanonicalSortOrder.LENGTH_FIRST)) {
            val builder = CanonicalMapBuilder(order)
            // Insert 6 unsorted entries to trigger the hash-table path (threshold >= 5)
            builder.put(CborTextString("f"), CborInteger(6L))
            builder.put(CborTextString("b"), CborInteger(2L))
            builder.put(CborTextString("e"), CborInteger(5L))
            builder.put(CborTextString("a"), CborInteger(1L))
            builder.put(CborTextString("d"), CborInteger(4L))
            builder.put(CborTextString("c"), CborInteger(3L))

            val snapshot1 = builder.build()
            assertEquals(6, snapshot1.size)
            assertEquals(
                listOf("a", "b", "c", "d", "e", "f").map(::CborTextString),
                snapshot1.keys.toList(),
            )
            assertEquals(CborInteger(1L), snapshot1[CborTextString("a")])
            assertEquals(CborInteger(6L), snapshot1[CborTextString("f")])

            // Mutate builder after first build(): overwrite an existing key and add unsorted new keys
            builder.put(CborTextString("a"), CborInteger(100L))
            builder.put(CborTextString("z"), CborInteger(26L))
            builder.put(CborTextString("aa"), CborInteger(99L))
            builder.put(CborTextString("c"), CborInteger(300L))

            val snapshot2 = builder.build()

            // Prior snapshot must remain completely immutable and unaffected
            assertEquals(6, snapshot1.size)
            assertEquals(CborInteger(1L), snapshot1[CborTextString("a")])
            assertEquals(CborInteger(3L), snapshot1[CborTextString("c")])
            assertEquals(null, snapshot1[CborTextString("z")])
            assertEquals(null, snapshot1[CborTextString("aa")])

            // Second snapshot must reflect updates and remain accurately searchable
            assertEquals(8, snapshot2.size)
            assertEquals(CborInteger(100L), snapshot2[CborTextString("a")])
            assertEquals(CborInteger(2L), snapshot2[CborTextString("b")])
            assertEquals(CborInteger(300L), snapshot2[CborTextString("c")])
            assertEquals(CborInteger(26L), snapshot2[CborTextString("z")])
            assertEquals(CborInteger(99L), snapshot2[CborTextString("aa")])

            // Third build() without intervening writes returns another independent equal snapshot
            val snapshot3 = builder.build()
            assertEquals(snapshot2, snapshot3)
            builder.put(CborTextString("m"), CborInteger(13L))
            val snapshot4 = builder.build()
            assertEquals(8, snapshot3.size)
            assertEquals(null, snapshot3[CborTextString("m")])
            assertEquals(9, snapshot4.size)
            assertEquals(CborInteger(13L), snapshot4[CborTextString("m")])
        }
    }
}
