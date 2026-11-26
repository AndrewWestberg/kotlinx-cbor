package kotlinx.cbor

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
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.fold
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.util.IdentityHashMap
import java.util.SortedMap
import java.util.TreeMap
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalStdlibApi::class)
class CanonicalMapNormalizationAndZeroKeyTest {
    @Test
    fun `default CanonicalMap and cborMap builders emit Core Deterministic bytewise order`() {
        runBlocking<Unit> {
            // RFC 8949 §4.2.1 vs §4.2.3 distinguishing keys:
            //   10   -> 0a (1 byte)
            //   100  -> 1864 (2 bytes)
            //   -1   -> 20 (1 byte)
            //   "z"  -> 617a (2 bytes)
            //   "aa" -> 626161 (3 bytes)
            //   [100]-> 811864 (3 bytes)
            //   [-1] -> 8120 (2 bytes)
            //   false-> f4 (1 byte)
            // Bytewise (Core Deterministic): 0a, 1864, 20, 617a, 626161, 811864, 8120, f4
            // Length-first (RFC 7049 / §4.2.3): 0a, 20, f4, 1864, 617a, 8120, 626161, 811864
            val keys =
                listOf(
                    CborSimpleValue.FALSE,
                    CborArray(mutableListOf(CborInteger(-1))),
                    CborArray(mutableListOf(CborInteger(100))),
                    CborTextString("aa"),
                    CborTextString("z"),
                    CborInteger(-1),
                    CborInteger(100),
                    CborInteger(10),
                )
            val expectedBytewise =
                listOf(
                    CborInteger(10),
                    CborInteger(100),
                    CborInteger(-1),
                    CborTextString("z"),
                    CborTextString("aa"),
                    CborArray(mutableListOf(CborInteger(100))),
                    CborArray(mutableListOf(CborInteger(-1))),
                    CborSimpleValue.FALSE,
                )
            val expectedLengthFirst =
                listOf(
                    CborInteger(10),
                    CborInteger(-1),
                    CborSimpleValue.FALSE,
                    CborInteger(100),
                    CborTextString("z"),
                    CborArray(mutableListOf(CborInteger(-1))),
                    CborTextString("aa"),
                    CborArray(mutableListOf(CborInteger(100))),
                )

            val defaultCanonical = CanonicalMap()
            for ((idx, k) in keys.withIndex()) {
                defaultCanonical[k] = CborInteger(idx.toLong())
            }
            assertEquals(expectedBytewise, defaultCanonical.keys.toList())

            val copiedFromPlain = CanonicalMap(keys.associateWith { CborInteger(1) })
            assertEquals(expectedBytewise, copiedFromPlain.keys.toList())

            val ktxDefault =
                cborMap {
                    for ((idx, k) in keys.withIndex()) {
                        put(k, idx)
                    }
                }
            assertEquals(expectedBytewise, ktxDefault.keys.toList())

            val nestedBuilders =
                cborArray {
                    addMap {
                        for (k in keys) put(k, 1)
                    }
                }
            assertEquals(expectedBytewise, nestedBuilders.getMap(0).keys.toList())

            val outerPutMap =
                cborMap {
                    putMap("child") {
                        for (k in keys) put(k, 1)
                    }
                }
            assertEquals(expectedBytewise, outerPutMap.getMap("child").keys.toList())

            // Direct model encodeCbor() and Cbor.DEFAULT pass strict CORE_DETERMINISTIC decoding
            val encodedViaModel = ktxDefault.encodeCbor().toByteArray()
            val encodedViaDefault = Cbor.DEFAULT.encodeToByteArray(ktxDefault)
            val encodedViaCore = Cbor.CORE_DETERMINISTIC.encodeToByteArray(ktxDefault)
            assertContentEquals(encodedViaCore, encodedViaModel)
            assertContentEquals(encodedViaCore, encodedViaDefault)
            assertEquals(ktxDefault, Cbor.CORE_DETERMINISTIC.decodeFull(encodedViaModel))

            // Explicit length-first constructors & helpers preserve RFC 8949 §4.2.3 order
            val lenCtor = CanonicalMap(CanonicalSortOrder.LENGTH_FIRST).apply { keys.forEach { put(it, CborInteger(1)) } }
            val lenCmpCtor = CanonicalMap(CanonicalComparator).apply { keys.forEach { put(it, CborInteger(1)) } }
            val lenCopyCtor = CanonicalMap(keys.associateWith { CborInteger(1) }, CanonicalSortOrder.LENGTH_FIRST)
            val lenHelper1 = canonicalMapOf(*keys.map { it to CborInteger(1) }.toTypedArray())
            val lenHelper2 = lengthFirstMapOf(*keys.map { it to CborInteger(1) }.toTypedArray())
            val lenKtx = cborMap(sortOrder = CanonicalSortOrder.LENGTH_FIRST) { keys.forEach { put(it, 1) } }
            assertEquals(expectedLengthFirst, lenCtor.keys.toList())
            assertEquals(expectedLengthFirst, lenCmpCtor.keys.toList())
            assertEquals(expectedLengthFirst, lenCopyCtor.keys.toList())
            assertEquals(expectedLengthFirst, lenHelper1.keys.toList())
            assertEquals(expectedLengthFirst, lenHelper2.keys.toList())
            assertEquals(expectedLengthFirst, lenKtx.keys.toList())
            assertEquals(lenKtx, Cbor.LENGTH_FIRST_CANONICAL.decodeFull(lenKtx.encodeCbor().toByteArray()))
        }
    }

    @Test
    fun `canonical map normalizes floats slices bignums and indefinite children across model default and channel encoders`() {
        runBlocking<Unit> {
            val decodedNonPreferredInt = Cbor.decodeFull("1801".hexToByteArray()) // uint 1 in 2 bytes
            val decodedBignumFive = Cbor.decodeFull("c24105".hexToByteArray()) // Tag 2 bignum 5
            val nonPreferredTagSlice = Cbor.decodeFull("d8186161".hexToByteArray()) // Tag 24 in 2 bytes ("d818") wrapping "a"
            val indefBytes =
                CborByteString(
                    chunked = true,
                    chunks = mutableListOf(CborByteString(byteArrayOf(0x01, 0x02)), CborByteString(byteArrayOf(0x03))),
                )
            val indefText =
                CborTextString(
                    chunked = true,
                    chunks = mutableListOf(CborTextString("hel"), CborTextString("lo")),
                )
            val indefArray =
                CborArray(
                    items = mutableListOf(CborFloat(-4.0), decodedNonPreferredInt, decodedBignumFive),
                    chunked = true,
                )
            val indefNestedMap =
                CborMap(
                    items =
                        linkedMapOf(
                            CborTextString("bb") to CborFloat(1.1),
                            CborTextString("a") to indefBytes,
                        ),
                    chunked = true,
                )

            val map =
                cborMap {
                    put(decodedNonPreferredInt, CborFloat(1.1))
                    put(decodedBignumFive, CborFloat(-4.0))
                    put(nonPreferredTagSlice, indefText)
                    put("arr", indefArray)
                    put("nested", indefNestedMap)
                }

            // Verify in-memory normalization of stored keys and values
            val halfMinusFour = map[CborInteger(5)] as CborFloat
            assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, halfMinusFour.type)
            assertEquals(-4.0, halfMinusFour.value)

            val doubleOnePointOne = map[CborInteger(1)] as CborFloat
            assertEquals(CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, doubleOnePointOne.type)
            assertEquals(1.1, doubleOnePointOne.value)

            val normalizedText = map[CborTextString("a", tag = CborTag(24))] as CborTextString
            assertFalse(normalizedText.chunked)
            assertEquals("hello", normalizedText.value)

            val normalizedArr = map.getArray("arr")
            assertFalse(normalizedArr.chunked)
            assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, (normalizedArr[0] as CborFloat).type)
            assertEquals(CborInteger(1), normalizedArr[1])
            assertEquals(CborInteger(5), normalizedArr[2])

            val normalizedNested = map.getMap("nested")
            assertFalse(normalizedNested.chunked)
            assertEquals(listOf(CborTextString("a"), CborTextString("bb")), normalizedNested.keys.toList())
            assertFalse((normalizedNested["a"] as CborByteString).chunked)

            val expectedCoreBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(map)
            val modelBytes = map.encodeCbor().toByteArray()
            val defaultBytes = Cbor.DEFAULT.encodeToByteArray(map)

            val channel = CborChannel(4096L)
            val collector =
                async {
                    channel.asByteBufferFlow().fold(java.io.ByteArrayOutputStream()) { acc, bb ->
                        acc.write(bb.toByteArray())
                        acc
                    }.toByteArray()
                }
            // Yield once so subscriber is registered before write
            kotlinx.coroutines.yield()
            channel.write(map)
            channel.close()
            val channelBytes = collector.await()

            assertContentEquals(expectedCoreBytes, modelBytes)
            assertContentEquals(expectedCoreBytes, defaultBytes)
            assertContentEquals(expectedCoreBytes, channelBytes)

            // Verify strict CORE_DETERMINISTIC decoding accepts the output
            assertEquals(map, Cbor.CORE_DETERMINISTIC.decodeFull(modelBytes))
        }
    }

    @Test
    fun `negative zero map keys normalize to positive zero in comparators canonical maps and deterministic encoders`() {
        runBlocking<Unit> {
            val v = CborTextString("found")
            val coreMap = coreDeterministicMapOf(CborFloat(-0.0) to v)
            assertEquals(v, coreMap[CborFloat(0.0)])
            assertEquals(v, coreMap[CborFloat(-0.0f)])
            assertTrue(coreMap.containsKey(CborFloat(0.0)))

            val storedKey = coreMap.keys.single() as CborFloat
            assertEquals(0L, storedKey.value.toRawBits())
            assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, storedKey.type)
            assertContentEquals("f90000".hexToByteArray(), storedKey.encodeCbor().toByteArray())

            val wrappedCore = CborMap(coreMap)
            assertContentEquals("a1f9000065666f756e64".hexToByteArray(), wrappedCore.encodeCbor().toByteArray())
            assertContentEquals("a1f9000065666f756e64".hexToByteArray(), Cbor.DEFAULT.encodeToByteArray(wrappedCore))
            assertContentEquals("a1f9000065666f756e64".hexToByteArray(), Cbor.CORE_DETERMINISTIC.encodeToByteArray(wrappedCore))

            val lenMap = canonicalMapOf(CborFloat(-0.0) to v)
            assertEquals(v, lenMap[CborFloat(0.0)])
            assertContentEquals("a1f9000065666f756e64".hexToByteArray(), CborMap(lenMap).encodeCbor().toByteArray())

            // Composite array/map keys containing -0.0 also normalize -0.0 -> +0.0 while preserving -0.0 in map values
            val compositeKeyNeg = CborArray(mutableListOf(CborFloat(-0.0), CborMap(mutableMapOf(CborTextString("k") to CborFloat(-0.0)))))
            val compositeKeyPos = CborArray(mutableListOf(CborFloat(0.0), CborMap(mutableMapOf(CborTextString("k") to CborFloat(0.0)))))
            assertEquals(0, CoreDeterministicComparator.compare(compositeKeyNeg, compositeKeyPos))
            assertEquals(0, CanonicalComparator.compare(compositeKeyNeg, compositeKeyPos))

            val mapWithNegZeroValue =
                cborMap {
                    put(compositeKeyNeg, CborFloat(-0.0))
                }
            assertEquals(CborFloat(-0.0), mapWithNegZeroValue[compositeKeyPos])
            val encodedComposite = mapWithNegZeroValue.encodeCbor().toByteArray().toHexString()
            // Key has f90000 (+0.0) twice; value has f98000 (-0.0)
            assertEquals("a182f90000a1616bf90000f98000", encodedComposite)
            assertContentEquals(
                mapWithNegZeroValue.encodeCbor().toByteArray(),
                Cbor.CORE_DETERMINISTIC.encodeToByteArray(mapWithNegZeroValue),
            )

            // Streaming deterministic CborGenerator also normalizes -0.0 inside map keys while keeping -0.0 in map values
            val streamedHex =
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                    writeStartMapBlocking(2)
                    writeFloat64Blocking(-0.0)
                    writeFloat64Blocking(-0.0)
                    writeStartArrayBlocking(1)
                    writeFloat32Blocking(-0.0f)
                    writeEndArrayBlocking()
                    writeStartArrayBlocking(1)
                    writeFloat32Blocking(-0.0f)
                    writeEndArrayBlocking()
                    writeEndMapBlocking()
                }.toHexString()
            // Sorted bytewise: [0.0] (81f90000) -> [-0.0] (81f98000), then 0.0 (f90000) -> -0.0 (f98000)
            assertEquals("a281f9000081f98000f90000f98000", streamedHex)
        }
    }

    @Test
    fun `encoding plain CborMap with both 0_0 and -0_0 throws CborException in Cbor and CborGenerator`() {
        runBlocking<Unit> {
            val rawIdentity =
                IdentityHashMap<CborDataItem, CborDataItem>().apply {
                    put(CborFloat(0.0), CborInteger(1))
                    put(CborFloat(-0.0), CborInteger(2))
                }
            val plainDupZeroMap = CborMap(rawIdentity)

            for (cfg in listOf(
                CborEncoderConfig.DEFAULT,
                CborEncoderConfig.CORE_DETERMINISTIC,
                CborEncoderConfig.LENGTH_FIRST_CANONICAL,
            )) {
                assertFailsWith<CborException>("Expected Cbor.encodeToByteArray ($cfg) to reject duplicate ±0.0 keys") {
                    Cbor.encodeToByteArray(plainDupZeroMap, cfg)
                }
                assertFailsWith<CborException>("Expected CborGenerator.writeDataItemBlocking ($cfg) to reject duplicate ±0.0 keys") {
                    CborGenerator.toByteArray(cfg) {
                        writeDataItemBlocking(plainDupZeroMap)
                    }
                }
                val pipe = CborBytePipe(256L)
                val gen = CborGenerator(pipe, cfg, closePipeOnClose = true)
                assertFailsWith<CborException>("Expected suspend CborGenerator.writeDataItem ($cfg) to reject duplicate ±0.0 keys") {
                    gen.writeDataItem(plainDupZeroMap)
                }
                gen.close()

                assertFailsWith<CborException>("Expected streaming CborGenerator ($cfg) to reject duplicate ±0.0 keys") {
                    CborGenerator.toByteArray(cfg) {
                        writeStartMapBlocking(2)
                        writeFloat64Blocking(0.0)
                        writeIntBlocking(1)
                        writeFloat64Blocking(-0.0)
                        writeIntBlocking(2)
                        writeEndMapBlocking()
                    }
                }
            }

            // Streaming flow-backed CborMap with duplicate 0.0 and -0.0 keys also fails in CborGenerator
            val flowDupZeroMap =
                CborMap(
                    chunked = true,
                    chunkWriterFlow =
                        flow {
                            emit(CborFloat(0.0) to CborInteger(1))
                            emit(CborFloat(-0.0) to CborInteger(2))
                        },
                )
            val pipe = CborBytePipe(256L)
            val gen = CborGenerator(pipe, CborEncoderConfig.DEFAULT, closePipeOnClose = true)
            assertFailsWith<CborException> {
                gen.writeDataItem(flowDupZeroMap)
            }
            gen.close()
        }
    }

    @Test
    fun `bulk copying colliding normalized keys into canonical maps throws CborException while single put overwrites`() {
        val bignumOne = CborBignum.encode(BigInteger.ONE, preferBasicInteger = false)
        val basicOne = CborInteger(1)
        val plainCollidingBignum =
            linkedMapOf<CborDataItem, CborDataItem>(
                basicOne to CborTextString("basic"),
                bignumOne to CborTextString("bignum"),
            )

        assertFailsWith<CborException> { CanonicalMap(plainCollidingBignum) }
        assertFailsWith<CborException> { CanonicalMap(plainCollidingBignum, CanonicalSortOrder.LENGTH_FIRST) }

        val existing = CanonicalMap().apply { put(CborTextString("keep"), CborInteger(99)) }
        assertFailsWith<CborException> { existing.putAll(plainCollidingBignum) }
        // Atomic staging ensures failed putAll leaves existing entries intact
        assertEquals(mapOf<CborDataItem, CborDataItem>(CborTextString("keep") to CborInteger(99)), existing)

        assertFailsWith<CborException> {
            coreDeterministicMapOf(
                basicOne to CborTextString("a"),
                bignumOne to CborTextString("b"),
            )
        }
        assertFailsWith<CborException> {
            canonicalMapOf(
                CborFloat(0.0) to CborTextString("a"),
                CborFloat(-0.0) to CborTextString("b"),
            )
        }
        assertFailsWith<CborException> {
            lengthFirstMapOf(
                Cbor.decodeFull("1801".hexToByteArray()) to CborTextString("a"),
                basicOne to CborTextString("b"),
            )
        }
        assertFailsWith<CborException> {
            cborMap {
                putAll(plainCollidingBignum)
            }
        }
        assertFailsWith<CborException> {
            cborMap {
                putAll(listOf(basicOne to CborInteger(1), bignumOne to CborInteger(2)))
            }
        }

        // SortedMap with raw comparator holding colliding canonical keys also fails on CanonicalMap(SortedMap)
        val rawSorted: SortedMap<CborDataItem, CborDataItem> =
            TreeMap<CborDataItem, CborDataItem> { a, b ->
                System.identityHashCode(a).compareTo(System.identityHashCode(b)).let { if (it != 0) it else 1 }
            }.apply {
                put(CborFloat(0.0), CborInteger(1))
                put(CborFloat(-0.0), CborInteger(2))
            }
        assertFailsWith<CborException> { CanonicalMap(rawSorted) }

        // Nested plain CborMap inserted as a value into CanonicalMap also rejects colliding normalized keys
        assertFailsWith<CborException> {
            val target = CanonicalMap()
            target[CborTextString("nested")] = CborMap(plainCollidingBignum)
        }

        // Single-entry put / indexer overwrites normally as expected of MutableMap
        val singleOverwrite = CanonicalMap()
        assertNull(singleOverwrite.put(basicOne, CborTextString("first")))
        assertEquals(CborTextString("first"), singleOverwrite.put(bignumOne, CborTextString("second")))
        assertEquals(1, singleOverwrite.size)
        assertEquals(CborTextString("second"), singleOverwrite[basicOne])
    }

    @Test
    fun `canonical maps demote 64-bit bignums for equals and hashCode while preserving plain item equality`() {
        val bignumOne = CborBignum.encode(BigInteger.ONE, preferBasicInteger = false)
        val basicOne = CborInteger(1)

        // Guardrail: plain CborInteger and Tag 2 CborByteString remain distinct outside canonical maps
        assertNotEquals<CborDataItem>(basicOne, bignumOne)

        // Canonical maps built from bignumOne vs basicOne (as keys and as values) are equal with equal hashCodes
        val fromBignums =
            coreDeterministicMapOf(
                bignumOne to CborBignum.encode(BigInteger.valueOf(-1L), preferBasicInteger = false),
                CborTextString("maxU64") to CborBignum.encode(CborInteger.MAX_VALUE, preferBasicInteger = false),
                CborTextString("minN64") to CborBignum.encode(CborInteger.MIN_VALUE, preferBasicInteger = false),
                CborTextString("zero") to Cbor.decodeFull("c2420000".hexToByteArray()),
            )
        val fromIntegers =
            coreDeterministicMapOf(
                basicOne to CborInteger(-1),
                CborTextString("maxU64") to CborInteger.fromBigInteger(CborInteger.MAX_VALUE),
                CborTextString("minN64") to CborInteger.fromBigInteger(CborInteger.MIN_VALUE),
                CborTextString("zero") to CborInteger(0),
            )

        assertEquals(fromIntegers, fromBignums)
        assertEquals(fromIntegers.hashCode(), fromBignums.hashCode())
        assertEquals(CborMap(fromIntegers), CborMap(fromBignums))
        assertEquals(CborMap(fromIntegers).hashCode(), CborMap(fromBignums).hashCode())

        // >64-bit bignum strips leading zeros while staying Tag 2 / Tag 3, and outer tags are preserved
        val padded2Pow64 = CborByteString("0000010000000000000000".hexToByteArray(), tag = CborTag(2, CborTag(55799)))
        val minimal2Pow64 = CborByteString("010000000000000000".hexToByteArray(), tag = CborTag(2, CborTag(55799)))
        val mPadded = coreDeterministicMapOf(CborTextString("big") to padded2Pow64)
        val mMinimal = coreDeterministicMapOf(CborTextString("big") to minimal2Pow64)
        assertEquals(mMinimal, mPadded)
        assertEquals(mMinimal.hashCode(), mPadded.hashCode())
        assertContentEquals(
            (mMinimal[CborTextString("big")] as CborByteString).toByteArray(),
            (mPadded[CborTextString("big")] as CborByteString).toByteArray(),
        )

        // Guardrail: application tags other than Tag 2 and Tag 3 (e.g. Tag 0, Tag 1, Tag 32) are not semantically reduced
        val tag1Epoch = CborInteger(0, tag = CborTag(1))
        val mTagged = coreDeterministicMapOf(CborTextString("ts") to tag1Epoch)
        assertEquals(CborTag(1), mTagged[CborTextString("ts")]?.tag)
    }

    @Test
    fun `CanonicalMap mutators and 20_000-deep containers normalize iteratively without StackOverflowError`() {
        val m = CanonicalMap()
        m.putIfAbsent(CborFloat(-0.0), CborFloat(2.0))
        assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, (m[CborFloat(0.0)] as CborFloat).type)

        m.replace(CborFloat(-0.0), CborFloat(4.0))
        assertEquals(4.0, (m[CborFloat(0.0)] as CborFloat).value)
        assertTrue(m.replace(CborFloat(-0.0), CborFloat(4.0), CborFloat(8.0)))
        assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, (m[CborFloat(0.0)] as CborFloat).type)

        m.computeIfAbsent(CborBignum.encode(BigInteger.TWO, preferBasicInteger = false)) { CborFloat(0.5) }
        assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, (m[CborInteger(2)] as CborFloat).type)

        m.computeIfPresent(CborInteger(2)) { _, _ -> Cbor.decodeFull("1807".hexToByteArray()) }
        assertNull(Cbor.rawBytesOrNull(m[CborInteger(2)]!!))

        m.merge(CborInteger(2), CborFloat(16.0)) { _, inc -> inc }
        assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, (m[CborInteger(2)] as CborFloat).type)

        for (entry in m.entries) {
            if (entry.key == CborInteger(2)) {
                entry.setValue(CborFloat(32.0))
            }
        }
        assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, (m[CborInteger(2)] as CborFloat).type)

        m.replaceAll { _, _ -> CborFloat(64.0) }
        assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, (m[CborInteger(2)] as CborFloat).type)

        // 20,000-deep nested array and tag chain normalize iteratively without StackOverflowError
        val depth = 20_000
        var deepItem: CborDataItem = CborFloat(-0.0)
        repeat(depth) {
            deepItem = CborArray(items = mutableListOf(deepItem), chunked = true)
        }
        var deepTag: CborTag? = null
        repeat(2_000) {
            deepTag = CborTag(55799, deepTag)
        }
        val deepTaggedLeaf = CborFloat(1.5, tag = deepTag)

        val deepMap = CanonicalMap()
        deepMap[CborTextString("deepVal")] = deepItem
        deepMap[CborTextString("deepTag")] = deepTaggedLeaf

        var cursor = deepMap[CborTextString("deepVal")]!!
        repeat(depth) {
            val arr = cursor as CborArray
            assertFalse(arr.chunked)
            cursor = arr[0]
        }
        val innerFloat = cursor as CborFloat
        assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, innerFloat.type)
        assertEquals(Long.MIN_VALUE, innerFloat.value.toRawBits()) // Map value preserves -0.0
    }

    @Test
    fun `canonicalizeNegativeZero encoder flag normalizes standalone and array -0_0 while default preserves f98000`() {
        val standaloneNegZero = CborFloat(-0.0)
        val arrayNegZero = CborArray(mutableListOf(CborFloat(-0.0), CborFloat(-0.0f)))

        // Guardrail: standalone and array -0.0 emit f98000 by default even in CORE_DETERMINISTIC
        assertEquals("f98000", Cbor.CORE_DETERMINISTIC.encodeToByteArray(standaloneNegZero).toHexString())
        assertEquals("82f98000f98000", Cbor.CORE_DETERMINISTIC.encodeToByteArray(arrayNegZero).toHexString())
        assertEquals(
            "f98000",
            CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                writeFloat64Blocking(-0.0)
            }.toHexString(),
        )

        // Optional canonicalizeNegativeZero = true normalizes -0.0 -> +0.0 across standalone, arrays, and map values
        val corePosZeroCfg = CborEncoderConfig.CORE_DETERMINISTIC.copy(canonicalizeNegativeZero = true)
        assertEquals("f90000", Cbor.encodeToByteArray(standaloneNegZero, corePosZeroCfg).toHexString())
        assertEquals("82f90000f90000", Cbor.encodeToByteArray(arrayNegZero, corePosZeroCfg).toHexString())
        assertEquals(
            "83f90000f90000f90000",
            CborGenerator.toByteArray(corePosZeroCfg) {
                writeStartArrayBlocking(3)
                writeFloat16Blocking(-0.0)
                writeFloat32Blocking(-0.0f)
                writeFloat64Blocking(-0.0)
                writeEndArrayBlocking()
            }.toHexString(),
        )

        // Decoded wire slice f98000 also normalizes when canonicalizeNegativeZero = true while other slices stay intact
        val decodedWireNegZero = Cbor.decodeFull("f98000".hexToByteArray())
        val decodedNonPreferredInt = Cbor.decodeFull("1801".hexToByteArray())
        val fixedWidthPosZeroCfg = CborEncoderConfig(canonicalizeNegativeZero = true)
        assertEquals("f90000", Cbor.encodeToByteArray(decodedWireNegZero, fixedWidthPosZeroCfg).toHexString())
        assertEquals("1801", Cbor.encodeToByteArray(decodedNonPreferredInt, fixedWidthPosZeroCfg).toHexString())
        assertEquals(
            "fa00000000",
            CborGenerator.toByteArray(fixedWidthPosZeroCfg) {
                writeFloat32Blocking(-0.0f)
            }.toHexString(),
        )
    }

    @Test
    fun `CborGenerator writeFloat32 with narrowFloats preserves signaling NaN payload bits`() {
        runBlocking<Unit> {
            val sNan32 = Float.fromBits(0x7f800001)
            val narrowCfg = CborEncoderConfig(narrowFloats = true)

            val syncBytes =
                CborGenerator.toByteArray(narrowCfg) {
                    writeFloat32Blocking(sNan32)
                }
            assertEquals("fa7f800001", syncBytes.toHexString())

            val pipe = CborBytePipe(128L)
            val gen = CborGenerator(pipe, narrowCfg, closePipeOnClose = true)
            gen.writeFloat32(sNan32)
            gen.closeSuspend()
            val suspendBytes = pipe.readRemainingBytesForTest()
            assertEquals("fa7f800001", suspendBytes.toHexString())

            // Half-width signaling NaN in float32 (payload in top 10 fraction bits, low 13 bits zero: 0x7f802000 -> f97c01)
            val halfRepresentableSNan32 = Float.fromBits(0x7f802000)
            val narrowedToHalf =
                CborGenerator.toByteArray(narrowCfg) {
                    writeFloat32Blocking(halfRepresentableSNan32)
                }
            assertEquals("f97c01", narrowedToHalf.toHexString())

            // Core Deterministic rejects non-0xf97e00 signaling NaN unless canonicalizeNaN = true
            assertFailsWith<CborException> {
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                    writeFloat32Blocking(sNan32)
                }
            }
            assertFailsWith<CborException> {
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                    writeFloat32Blocking(halfRepresentableSNan32)
                }
            }
            val canonicalizedSNan =
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC.copy(canonicalizeNaN = true)) {
                    writeFloat32Blocking(sNan32)
                }
            assertEquals("f97e00", canonicalizedSNan.toHexString())
        }
    }

    private suspend fun CborBytePipe.readRemainingBytesForTest(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64)
        while (true) {
            val n = readAvailable(buf, 0, buf.size)
            if (n < 0) break
            if (n > 0) out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
