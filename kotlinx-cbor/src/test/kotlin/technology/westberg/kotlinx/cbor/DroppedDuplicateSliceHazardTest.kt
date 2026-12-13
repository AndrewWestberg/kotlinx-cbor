package technology.westberg.kotlinx.cbor

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTags
import java.io.ByteArrayOutputStream
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class DroppedDuplicateSliceHazardTest {
    private val policies = listOf(DuplicateMapKeyPolicy.KEEP_FIRST, DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST)

    private val encoderConfigs =
        listOf(
            CborEncoderConfig.DEFAULT,
            CborEncoderConfig(retainParsedSlices = false),
            CborEncoderConfig(allowDuplicateMapKeys = true),
            CborEncoderConfig.CORE_DETERMINISTIC,
        )

    private val strictRejectConfig =
        CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT)

    private fun expectedSingleDupMap(policy: DuplicateMapKeyPolicy): CborMap {
        val value = if (policy == DuplicateMapKeyPolicy.KEEP_FIRST) 10 else 20
        return CborMap(linkedMapOf(CborInteger(1) to CborInteger(value)))
    }

    /** Builds a 10-entry CBOR map with duplicate key 1 (first=100, last=200) to trigger TreeFrame map promotion (> 8 entries). */
    private fun promotedDuplicateMapBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        // Definite map of 11 entries: keys 1..10, plus duplicate key 1 at the end
        out.write(0xab) // major 5, count 11
        out.write(0x01)
        out.write(0x18)
        out.write(100)
        for (k in 2..10) {
            out.write(k)
            out.write(k)
        }
        out.write(0x01)
        out.write(0x18)
        out.write(200)
        return out.toByteArray()
    }

    private fun expectedPromotedMap(policy: DuplicateMapKeyPolicy): CborMap {
        val map = LinkedHashMap<CborDataItem, CborDataItem>()
        val firstVal = if (policy == DuplicateMapKeyPolicy.KEEP_FIRST) 100 else 200
        map[CborInteger(1)] = CborInteger(firstVal)
        for (k in 2..10) {
            map[CborInteger(k)] = CborInteger(k)
        }
        return CborMap(map)
    }

    private fun decodeViaDirectSlice(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): CborDataItem =
        Arena.ofConfined().use { arena ->
            val seg = arena.allocate(bytes.size.toLong())
            MemorySegment.copy(bytes, 0, seg, ValueLayout.JAVA_BYTE, 0L, bytes.size)
            val decoded = Cbor.decodeFull(seg.asLongByteBuffer(), config)
            Cbor.detachRawSlice(decoded)
        }

    private fun decodeViaPipe(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): CborDataItem =
        runBlocking {
            val pipe = CborBytePipe()
            val writer =
                launch {
                    var i = 0
                    while (i < bytes.size) {
                        val end = minOf(i + 2, bytes.size)
                        pipe.write(bytes, i, end - i)
                        i = end
                    }
                    pipe.close()
                }
            val item =
                CborParser(pipe, config).use { parser ->
                    parser.nextToken()
                    parser.readCurrentDataItem()
                }
            writer.join()
            item
        }

    private fun assertAllEncodersEmitDeduplicated(
        item: CborDataItem,
        expected: CborDataItem,
    ) {
        // 1. CborDataItem.encodedSize() and encodeCbor()
        runBlocking {
            val expectedSize = item.encodedSize()
            val encodedBuf = item.encodeCbor()
            assertEquals(expectedSize, encodedBuf.remaining().toULong(), "encodedSize() must match encodeCbor() length")
            val modelBytes = encodedBuf.toByteArray()
            val decoded = Cbor.decodeFull(modelBytes, strictRejectConfig)
            assertEquals(expected, decoded)
        }

        // 2. Cbor.encodeToByteArray, Cbor.encode(LongByteBuffer), CborGenerator sync & suspend across configs
        for (encConfig in encoderConfigs) {
            val directBytes = Cbor.encodeToByteArray(item, encConfig)
            assertEquals(expected, Cbor.decodeFull(directBytes, strictRejectConfig))

            val buf = LongByteBuffer.allocate(maxOf(64L, directBytes.size.toLong() + 16L))
            val encodedBuf = Cbor.encode(item, encConfig, buf)
            val bufBytes = encodedBuf.toByteArray()
            assertContentEquals(directBytes, bufBytes)
            assertEquals(expected, Cbor.decodeFull(bufBytes, strictRejectConfig))

            val baos = ByteArrayOutputStream()
            CborGenerator.toOutputStream(baos, encConfig).use { gen ->
                gen.writeDataItemBlocking(item)
                gen.flushBlocking()
            }
            val genSyncBytes = baos.toByteArray()
            assertEquals(expected, Cbor.decodeFull(genSyncBytes, strictRejectConfig))

            runBlocking {
                val asyncOut = ByteArrayOutputStream()
                val pipe = CborBytePipe()
                val reader =
                    launch {
                        while (true) {
                            val chunk = pipe.readChunk(64) ?: break
                            asyncOut.write(chunk.toByteArray())
                        }
                    }
                CborGenerator(pipe, encConfig).use { gen ->
                    gen.writeDataItem(item)
                    gen.flush()
                }
                pipe.close()
                reader.join()
                val genAsyncBytes = asyncOut.toByteArray()
                assertEquals(expected, Cbor.decodeFull(genAsyncBytes, strictRejectConfig))
            }
        }
    }

    @Test
    fun `eager top-level, nested, and promoted duplicate maps re-encode cleanly across all encoders`() {
        val topLevelBytes = "a2010a0114".hexToByteArray() // {1: 10, 1: 20}
        val nestedInArrayBytes = "81a2010a0114".hexToByteArray() // [{1: 10, 1: 20}]
        val nestedInMapValBytes = "a100a2010a0114".hexToByteArray() // {0: {1: 10, 1: 20}}
        val nestedInMapKeyBytes = "a1a2010a011400".hexToByteArray() // {{1: 10, 1: 20}: 0}
        val promotedBytes = promotedDuplicateMapBytes()

        for (policy in policies) {
            val decConfig = CborDecoderConfig(duplicateMapKeyPolicy = policy)
            val expectedMap = expectedSingleDupMap(policy)
            val expectedArray = CborArray(mutableListOf(expectedMap))
            val expectedOuterVal = CborMap(linkedMapOf(CborInteger(0) to expectedMap))
            val expectedOuterKey = CborMap(linkedMapOf(expectedMap to CborInteger(0)))
            val expectedPromoted = expectedPromotedMap(policy)

            val cases =
                listOf(
                    topLevelBytes to expectedMap,
                    nestedInArrayBytes to expectedArray,
                    nestedInMapValBytes to expectedOuterVal,
                    nestedInMapKeyBytes to expectedOuterKey,
                    promotedBytes to expectedPromoted,
                )

            for ((wire, expected) in cases) {
                // Fast ByteArray decode
                val fromBytes = Cbor.decodeFull(wire, decConfig)
                assertNotNull(Cbor.rawSliceOrNull(fromBytes))
                if (fromBytes is CborMap) {
                    assertFalse(Cbor.hasRetainedDuplicatePairs(fromBytes))
                }
                assertAllEncodersEmitDeduplicated(fromBytes, expected)

                // Direct MemorySegment decode + detachRawSlice
                val fromDirectDetached = decodeViaDirectSlice(wire, decConfig)
                assertNotNull(Cbor.rawSliceOrNull(fromDirectDetached))
                assertAllEncodersEmitDeduplicated(fromDirectDetached, expected)

                // Pipe streaming decode
                val fromPipe = decodeViaPipe(wire, decConfig)
                assertNotNull(Cbor.rawSliceOrNull(fromPipe))
                assertAllEncodersEmitDeduplicated(fromPipe, expected)

                // Detached from ByteArray decode
                val detached = Cbor.detachRawSlice(fromBytes)
                assertNotNull(Cbor.rawSliceOrNull(detached))
                assertAllEncodersEmitDeduplicated(detached, expected)

                // Re-tagged copy (copyWithTag)
                val retagged = CborTags.withOuterTag(fromBytes, 42L)
                val expectedTagged = CborTags.withOuterTag(expected, 42L)
                assertAllEncodersEmitDeduplicated(retagged, expectedTagged)
            }
        }
    }

    @Test
    fun `lazy decoded containers with duplicate maps re-encode cleanly untouched, partially, and fully materialized`() {
        val topLevelBytes = "a2010a0114".hexToByteArray()
        val indefTopLevelBytes = "bf010a0114ff".hexToByteArray()
        val nestedInArrayBytes = "81a2010a0114".hexToByteArray()
        val nestedInMapBytes = "a100a2010a0114".hexToByteArray()
        val promotedBytes = promotedDuplicateMapBytes()

        for (policy in policies) {
            val decConfig = CborDecoderConfig(duplicateMapKeyPolicy = policy)
            val expectedMap = expectedSingleDupMap(policy)
            val expectedArray = CborArray(mutableListOf(expectedMap))
            val expectedOuterMap = CborMap(linkedMapOf(CborInteger(0) to expectedMap))
            val expectedPromoted = expectedPromotedMap(policy)

            // Untouched lazy decode
            val cases =
                listOf(
                    topLevelBytes to expectedMap,
                    indefTopLevelBytes to expectedMap,
                    nestedInArrayBytes to expectedArray,
                    nestedInMapBytes to expectedOuterMap,
                    promotedBytes to expectedPromoted,
                )
            for ((wire, expected) in cases) {
                // Fresh untouched lazy decode for each encoder path
                assertAllEncodersEmitDeduplicated(Cbor.decodeLazyFull(wire, decConfig), expected)

                // Detached untouched lazy decode
                val detachedLazy = Cbor.detachRawSlice(Cbor.decodeLazyFull(wire, decConfig))
                assertAllEncodersEmitDeduplicated(detachedLazy, expected)

                // Re-tagged lazy decode
                val retaggedLazy = CborTags.withOuterTag(Cbor.decodeLazyFull(wire, decConfig), 99L)
                assertAllEncodersEmitDeduplicated(retaggedLazy, CborTags.withOuterTag(expected, 99L))
            }

            // Partially materialized outer array (outer materialized, inner map still lazy)
            val partialArray = Cbor.decodeLazyFull(nestedInArrayBytes, decConfig) as CborArray
            val innerFromArray = partialArray[0] as CborMap
            assertNotNull(innerFromArray)
            assertAllEncodersEmitDeduplicated(partialArray, expectedArray)

            // Partially materialized outer map (outer materialized, inner map still lazy)
            val partialMap = Cbor.decodeLazyFull(nestedInMapBytes, decConfig) as CborMap
            val innerFromMap = partialMap[CborInteger(0)] as CborMap
            assertNotNull(innerFromMap)
            assertAllEncodersEmitDeduplicated(partialMap, expectedOuterMap)

            // Fully materialized lazy map before re-encoding
            val fullyMaterialized = Cbor.decodeLazyFull(topLevelBytes, decConfig) as CborMap
            assertEquals(1, fullyMaterialized.size)
            assertFalse(Cbor.hasRetainedDuplicatePairs(fullyMaterialized))
            assertNotNull(Cbor.rawSliceOrNull(fullyMaterialized))
            assertAllEncodersEmitDeduplicated(fullyMaterialized, expectedMap)
        }
    }

    @Test
    fun `maps without duplicate keys under KEEP_FIRST and OVERWRITE_WITH_LAST preserve zero-copy raw slices`() {
        // Non-preferred uint8 widths (18 0a, 18 14) and indefinite map framing (bf ... ff)
        // prove that DEFAULT encoding copied the raw wire slice verbatim instead of re-encoding.
        val distinctNonPreferredWire = "bf01180a021814ff".hexToByteArray()

        for (policy in policies) {
            val decConfig = CborDecoderConfig(duplicateMapKeyPolicy = policy)
            val eager = Cbor.decodeFull(distinctNonPreferredWire, decConfig) as CborMap
            assertEquals(2, eager.size)
            assertContentEquals(distinctNonPreferredWire, Cbor.encodeToByteArray(eager, CborEncoderConfig.DEFAULT))

            val baos = ByteArrayOutputStream()
            CborGenerator.toOutputStream(baos, CborEncoderConfig.DEFAULT).use { gen ->
                gen.writeDataItemBlocking(eager)
                gen.flushBlocking()
            }
            assertContentEquals(distinctNonPreferredWire, baos.toByteArray())

            // Lazy container without duplicates also stays consistent across Pass 1 / Pass 2 under CORE_DETERMINISTIC
            val lazyNoDup = Cbor.decodeLazyFull(distinctNonPreferredWire, decConfig) as CborMap
            val lazyEncoded = Cbor.encodeToByteArray(lazyNoDup, CborEncoderConfig.CORE_DETERMINISTIC)
            assertEquals(eager, Cbor.decodeFull(lazyEncoded, strictRejectConfig))
            runBlocking {
                val sz = lazyNoDup.encodedSize()
                val buf = lazyNoDup.encodeCbor()
                assertEquals(sz, buf.remaining().toULong())
            }
        }
    }

    @Test
    fun `canonical map and canonical key comparison bypass locked slices with dropped duplicate hazards`() {
        val dupKeyWire = "a2010a0114".hexToByteArray() // {1: 10, 1: 20}
        for (policy in policies) {
            val decConfig = CborDecoderConfig(duplicateMapKeyPolicy = policy)
            val lazyKey = Cbor.decodeLazyFull(dupKeyWire, decConfig) as CborMap
            val lazyVal = Cbor.decodeLazyFull(dupKeyWire, decConfig) as CborMap
            val expectedInner = expectedSingleDupMap(policy)

            val canonical = CanonicalMap(CanonicalSortOrder.CORE_DETERMINISTIC)
            canonical[lazyKey] = lazyVal
            canonical[CborInteger(99)] = CborInteger(1)

            val encoded = Cbor.encodeToByteArray(CborMap(canonical), CborEncoderConfig.CORE_DETERMINISTIC)
            val decoded = Cbor.decodeFull(encoded, strictRejectConfig) as CborMap
            assertEquals(2, decoded.size)
            assertEquals(expectedInner, decoded[expectedInner])
            assertEquals(CborInteger(1), decoded[CborInteger(99)])
        }
    }
}
