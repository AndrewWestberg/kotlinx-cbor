package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborEmbedded
import kotlinx.cbor.model.CborFloat
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborMajorType
import kotlinx.cbor.model.CborMap
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.CborTextString
import kotlinx.cbor.model.decodeEmbeddedCbor
import kotlinx.cbor.model.validateContainerSlice
import java.lang.foreign.MemorySegment
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnifiedParserAndStreamConstraintsTest {
    @Test
    fun `CborStreamConstraints defaults UNBOUNDED and presets enforce expected limits`() {
        val defaults = CborStreamConstraints.DEFAULT
        assertEquals(1000, defaults.maxNestingDepth)
        assertEquals(65_536, defaults.maxPreallocationBytes)
        assertEquals(33_554_432L, defaults.maxCollectionLength)
        assertEquals(134_217_728L, defaults.maxStringBytes)
        assertEquals(1_048_576L, defaults.maxChunks)
        assertEquals(17_179_869_184L, defaults.maxDocumentBytes)

        val unbounded = CborStreamConstraints.UNBOUNDED
        assertEquals(Int.MAX_VALUE, unbounded.maxNestingDepth)
        assertEquals(65_536, unbounded.maxPreallocationBytes)
        assertEquals(Long.MAX_VALUE, unbounded.maxCollectionLength)
        assertEquals(Long.MAX_VALUE, unbounded.maxStringBytes)
        assertEquals(Long.MAX_VALUE, unbounded.maxChunks)
        assertEquals(Long.MAX_VALUE, unbounded.maxDocumentBytes)

        for (preset in listOf(
            CborDecoderConfig.DEFAULT,
            CborDecoderConfig.STRICT,
            CborDecoderConfig.CORE_DETERMINISTIC,
            CborDecoderConfig.LENGTH_FIRST_CANONICAL,
        )) {
            assertEquals(CborStreamConstraints.DEFAULT, preset.streamConstraints)
            assertEquals(1000, preset.maxNestingDepth)
        }

        assertTrue(CborDecoderConfig.CORE_DETERMINISTIC.requireCanonicalNaN)
        assertTrue(CborDecoderConfig.LENGTH_FIRST_CANONICAL.requireCanonicalNaN)
        assertFalse(CborDecoderConfig.DEFAULT.requireCanonicalNaN)
        assertFalse(CborDecoderConfig.STRICT.requireCanonicalNaN)

        assertFailsWith<IllegalArgumentException> { CborStreamConstraints(maxNestingDepth = -1) }
        assertFailsWith<IllegalArgumentException> { CborStreamConstraints(maxPreallocationBytes = 0) }
        assertFailsWith<IllegalArgumentException> { CborStreamConstraints(maxCollectionLength = -1L) }
        assertFailsWith<IllegalArgumentException> { CborStreamConstraints(maxStringBytes = -1L) }
        assertFailsWith<IllegalArgumentException> { CborStreamConstraints(maxChunks = -1L) }
        assertFailsWith<IllegalArgumentException> { CborStreamConstraints(maxDocumentBytes = -1L) }

        // Verify spoolRemainingSubtree has been completely eliminated from CborParser
        val spoolMethods =
            CborParser::class.java.declaredMethods.filter {
                it.name.contains("spoolRemainingSubtree") || it.name.contains("parseSpooledSegment")
            }
        assertTrue(spoolMethods.isEmpty(), "Unexpected legacy spool methods on CborParser: $spoolMethods")
    }

    @Test
    fun `5-byte 256MiB string headers 5a10000000 and 7a10000000 throw CborException without OutOfMemoryError`() {
        val bstrBomb = "5a10000000".hexToByteArray()
        val tstrBomb = "7a10000000".hexToByteArray()
        val configs =
            listOf(
                CborDecoderConfig.DEFAULT,
                CborDecoderConfig(streamConstraints = CborStreamConstraints.UNBOUNDED),
            )

        for (cfg in configs) {
            for (bomb in listOf(bstrBomb, tstrBomb)) {
                assertFailsWith<CborException> { Cbor.decodeFull(bomb, cfg) }
                assertFailsWith<CborException> { Cbor.decodeFirst(bomb, cfg) }

                val sliceParser = CborParser.fromBytes(bomb, cfg)
                assertFailsWith<CborException> {
                    val tok = sliceParser.nextTokenBlocking()
                    if (tok == CborTokenType.BYTE_STRING) {
                        sliceParser.readBytesBlocking()
                    } else if (tok == CborTokenType.TEXT_STRING) {
                        sliceParser.readTextBlocking()
                    }
                }

                runBlocking {
                    val pipe = CborBytePipe(256)
                    pipe.write(LongByteBuffer.wrap(bomb))
                    pipe.close()
                    val pipeParser = CborParser(pipe, cfg)
                    assertFailsWith<CborException> {
                        val tok = pipeParser.nextToken()
                        if (tok == CborTokenType.BYTE_STRING) {
                            pipeParser.readBytes()
                        } else if (tok == CborTokenType.TEXT_STRING) {
                            pipeParser.readText()
                        }
                    }
                }
            }
        }

        // Legitimate >64 KiB payloads grow incrementally beyond maxPreallocationBytes and round-trip cleanly
        val smallPreallocCfg =
            CborDecoderConfig(
                streamConstraints = CborStreamConstraints(maxPreallocationBytes = 1024),
            )
        val payload200k = ByteArray(200_000) { ((it * 37) and 0xff).toByte() }
        val text200k = "κ".repeat(100_000) // 200,000 UTF-8 bytes
        val encodedBytes = Cbor.encodeToByteArray(CborByteString(LongByteBuffer.wrap(payload200k)))
        val encodedText = Cbor.encodeToByteArray(CborTextString(text200k))

        val sliceByteParser = CborParser.fromBytes(encodedBytes, smallPreallocCfg)
        assertEquals(CborTokenType.BYTE_STRING, sliceByteParser.nextTokenBlocking())
        assertContentEquals(payload200k, sliceByteParser.readBytesBlocking())

        val sliceTextParser = CborParser.fromBytes(encodedText, smallPreallocCfg)
        assertEquals(CborTokenType.TEXT_STRING, sliceTextParser.nextTokenBlocking())
        assertEquals(text200k, sliceTextParser.readTextBlocking())

        runBlocking {
            val pipe = CborBytePipe(4096)
            val parser = CborParser(pipe, smallPreallocCfg)
            coroutineScope {
                launch {
                    pipe.write(LongByteBuffer.wrap(encodedBytes))
                    pipe.write(LongByteBuffer.wrap(encodedText))
                    pipe.close()
                }
                assertEquals(CborTokenType.BYTE_STRING, parser.nextToken())
                assertContentEquals(payload200k, parser.readBytes())
                assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                assertEquals(text200k, parser.readText())
                assertNull(parser.nextToken())
            }
        }
    }

    @Test
    fun `stream constraints enforce depth collection string chunk and document caps including nested Tag 24`() {
        // Depth 1000 succeeds, depth 1001 fails across Cbor, CborParser, and CborChannel
        val ok1000 = ("81".repeat(1000) + "00").hexToByteArray()
        val bad1001 = ("81".repeat(1001) + "00").hexToByteArray()
        assertNotNull(Cbor.decodeFull(ok1000))
        assertFailsWith<CborException> { Cbor.decodeFull(bad1001) }

        runBlocking {
            val ch = CborChannel(8192)
            ch.write(LongByteBuffer.wrap(bad1001))
            ch.close()
            assertFailsWith<CborException> { ch.readFull() }
        }

        // Nested Tag 24 payloads cannot bypass maxNestingDepth via CborEmbedded.decode
        val depthLimitCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxNestingDepth = 10))
        val inner6 = Cbor.encodeToByteArray(Cbor.decodeFull(("81".repeat(6) + "00").hexToByteArray()))
        val outer6WithTag24 =
            run {
                var node: CborDataItem = CborByteString(LongByteBuffer.wrap(inner6), tag = CborTag(CborTag.ENCODED_CBOR))
                repeat(6) {
                    node = CborArray(mutableListOf(node))
                }
                Cbor.encodeToByteArray(node)
            }
        val parsedOuter = Cbor.decodeFull(outer6WithTag24, depthLimitCfg)
        var cursor = parsedOuter
        repeat(6) { cursor = (cursor as CborArray)[0] }
        assertFailsWith<CborException> {
            cursor.decodeEmbeddedCbor(config = depthLimitCfg)
        }

        // Collection length cap (definite and indefinite)
        val colCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxCollectionLength = 3L))
        assertFailsWith<CborException> { Cbor.decodeFull("8401020304".hexToByteArray(), colCfg) }
        assertFailsWith<CborException> { Cbor.decodeFull("9f01020304ff".hexToByteArray(), colCfg) }
        assertFailsWith<CborException> { Cbor.decodeFull("a40101020203030404".hexToByteArray(), colCfg) }
        assertFailsWith<CborException> { Cbor.decodeFull("bf0101020203030404ff".hexToByteArray(), colCfg) }

        // String byte cap (definite and indefinite cumulative)
        val strCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxStringBytes = 5L))
        assertFailsWith<CborException> { Cbor.decodeFull("46010203040506".hexToByteArray(), strCfg) }
        assertFailsWith<CborException> { Cbor.decodeFull("5f4301020343040506ff".hexToByteArray(), strCfg) }
        assertFailsWith<CborException> { Cbor.decodeFull("66616263646566".hexToByteArray(), strCfg) }
        assertFailsWith<CborException> { Cbor.decodeFull("7f6361626363646566ff".hexToByteArray(), strCfg) }

        // Indefinite chunk count cap
        val chunkCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxChunks = 2L))
        assertNotNull(Cbor.decodeFull("5f41014102ff".hexToByteArray(), chunkCfg))
        assertFailsWith<CborException> { Cbor.decodeFull("5f410141024103ff".hexToByteArray(), chunkCfg) }

        // Document byte cap across decodeFull, decodeFirst, decodeSequence, and CborChannel
        val docCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxDocumentBytes = 4L))
        assertNotNull(Cbor.decodeFull("83010203".hexToByteArray(), docCfg))
        assertFailsWith<CborException> { Cbor.decodeFull("8401020304".hexToByteArray(), docCfg) }
        assertFailsWith<CborException> { Cbor.decodeFirst("8401020304".hexToByteArray(), docCfg) }
        assertFailsWith<CborException> { Cbor.decodeSequence("0102030405".hexToByteArray(), docCfg) }
        runBlocking {
            val ch = CborChannel(64, decoderConfig = docCfg)
            ch.write(LongByteBuffer.wrap("8401020304".hexToByteArray()))
            ch.close()
            assertFailsWith<CborException> { ch.readFull() }
        }
    }

    @Test
    fun `readFull and readDataItemFull reject 01ffdeadbeef and wake blocked writers without deadlocks`() {
        val trailingVector = "01ffdeadbeef".hexToByteArray()

        // Synchronous parser readDataItemFullBlocking rejects 01ffdeadbeef
        assertFailsWith<CborException> {
            CborParser.fromBytes(trailingVector).readDataItemFullBlocking()
        }
        assertEquals(CborInteger(1), CborParser.fromBytes("01".hexToByteArray()).readDataItemFullBlocking())

        // Suspending parser and CborChannel reject 01ffdeadbeef
        runBlocking {
            assertFailsWith<CborException> {
                CborParser.fromBytes(trailingVector).readDataItemFull()
            }
            val ch = CborChannel(64)
            ch.write(LongByteBuffer.wrap(trailingVector))
            ch.close()
            assertFailsWith<CborException> { ch.readFull() }

            val okCh = CborChannel(64)
            okCh.write(LongByteBuffer.wrap("82016161".hexToByteArray()))
            okCh.close()
            assertEquals(
                CborArray(mutableListOf(CborInteger(1), CborTextString("a"))),
                okCh.readFull(),
            )
        }

        // Concurrent writer blocked on bounded pipe wakes immediately when readFull / readDataItemFull aborts
        runBlocking {
            val largeTrailing = ByteArray(64 * 1024) { 0xab.toByte() }
            val combined = trailingVector + largeTrailing

            withTimeout(3_000L) {
                val channel = CborChannel(64)
                var writerWokeWithCborException = false
                coroutineScope {
                    val writer =
                        async {
                            try {
                                channel.write(LongByteBuffer.wrap(combined))
                            } catch (_: CborException) {
                                writerWokeWithCborException = true
                            }
                        }
                    assertFailsWith<CborException> {
                        channel.readFull()
                    }
                    writer.await()
                }
                assertTrue(writerWokeWithCborException, "Expected blocked channel.write() to wake with CborException on pipe abort")
            }

            withTimeout(3_000L) {
                val pipe = CborBytePipe(64)
                val parser = CborParser(pipe)
                var writerWokeWithCborException = false
                coroutineScope {
                    val writer =
                        async {
                            try {
                                pipe.write(LongByteBuffer.wrap(combined))
                            } catch (_: CborException) {
                                writerWokeWithCborException = true
                            }
                        }
                    assertFailsWith<CborException> {
                        parser.readDataItemFull()
                    }
                    writer.await()
                }
                assertTrue(writerWokeWithCborException, "Expected blocked pipe.write() to wake with CborException on parser abort")
            }
        }
    }

    @Test
    fun `tryDecodePreviewItem honors active config and MapKeyTracking BOUNDED hashes canonical semantics above 64KiB`() {
        // Outer map whose composite map-key itself contains duplicate keys: { {1: "a", 1: "b"}: 0 }
        val compositeDupKeyWire = "a1a201616101616200".hexToByteArray()
        assertFailsWith<CborException> {
            Cbor.decodeFull(compositeDupKeyWire, CborDecoderConfig.DEFAULT)
        }
        val overwriteCfg = CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST)
        runBlocking {
            val pipe = CborBytePipe(128)
            pipe.write(LongByteBuffer.wrap(compositeDupKeyWire))
            pipe.close()
            val parser = CborParser(pipe, overwriteCfg)
            assertEquals(CborTokenType.START_MAP, parser.nextToken())
            assertEquals(CborTokenType.START_MAP, parser.nextToken())
            parser.skipChildren()
            assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
            assertEquals(CborTokenType.END_MAP, parser.nextToken())
            assertNull(parser.nextToken())
        }

        // MapKeyTracking.BOUNDED above 64 KiB:
        // 1) 70,000-byte definite byte string key vs 70,000-byte chunked indefinite byte string key -> semantic collision!
        val bigPayload = ByteArray(70_000) { ((it * 13 + 7) and 0xff).toByte() }
        val definiteBigKey = CborByteString(LongByteBuffer.wrap(bigPayload))
        val chunkedBigKey =
            CborByteString(
                chunked = true,
                chunks =
                    mutableListOf(
                        CborByteString(LongByteBuffer.wrap(bigPayload.copyOfRange(0, 35_000))),
                        CborByteString(LongByteBuffer.wrap(bigPayload.copyOfRange(35_000, 70_000))),
                    ),
            )
        val dupBoundedBstrMap =
            ByteArrayOutputStream().apply {
                write(0xa2)
                write(Cbor.encodeToByteArray(definiteBigKey))
                write(0x01)
                write(Cbor.encodeToByteArray(chunkedBigKey))
                write(0x02)
            }.toByteArray()

        val boundedCfg =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                mapKeyTracking = MapKeyTracking.BOUNDED,
            )
        val boundedParser = CborParser.fromBytes(dupBoundedBstrMap, boundedCfg)
        assertFailsWith<CborException> {
            while (boundedParser.nextTokenBlocking() != null) {
                // drain all tokens (including skipping/reading string payloads)
            }
        }

        // 2) >64 KiB composite map keys with reordered inner entries + non-preferred int + chunked bytes -> semantic collision!
        // Key A: {"a": 1, "big": <definite 70KB>}
        // Key B: {"big": <chunked 70KB>, "a": 1_1 (0x190001)}
        val keyABytes =
            ByteArrayOutputStream().apply {
                write(0xa2)
                write("6161".hexToByteArray()) // "a"
                write(0x01) // 1
                write("63626967".hexToByteArray()) // "big"
                write(Cbor.encodeToByteArray(definiteBigKey))
            }.toByteArray()
        val keyBBytes =
            ByteArrayOutputStream().apply {
                write(0xa2)
                write("63626967".hexToByteArray()) // "big"
                write(Cbor.encodeToByteArray(chunkedBigKey))
                write("6161".hexToByteArray()) // "a"
                write("190001".hexToByteArray()) // non-preferred 1_1
            }.toByteArray()
        val dupCompositeLargeMap =
            ByteArrayOutputStream().apply {
                write(0xa2)
                write(keyABytes)
                write(0x0a)
                write(keyBBytes)
                write(0x0b)
            }.toByteArray()

        val compositeBoundedParser = CborParser.fromBytes(dupCompositeLargeMap, boundedCfg)
        assertFailsWith<CborException> {
            while (compositeBoundedParser.nextTokenBlocking() != null) {
                // drain tokens
            }
        }

        // 3) Distinct >64 KiB keys differing only in the very last byte succeed under MapKeyTracking.BOUNDED
        val slightlyDifferentPayload = bigPayload.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 0x01).toByte() }
        val distinctMapBytes =
            ByteArrayOutputStream().apply {
                write(0xa2)
                write(Cbor.encodeToByteArray(definiteBigKey))
                write(0x01)
                write(Cbor.encodeToByteArray(CborByteString(LongByteBuffer.wrap(slightlyDifferentPayload))))
                write(0x02)
            }.toByteArray()
        val distinctParser = CborParser.fromBytes(distinctMapBytes, boundedCfg)
        while (distinctParser.nextTokenBlocking() != null) {
            // succeeds cleanly
        }
    }

    @Test
    fun `canonical presets reject non-0xf97e00 NaN encodings on decode and encode`() {
        val canonicalNaNHex = "f97e00"
        val nonCanonicalNaNs =
            listOf(
                "f97e01", // half quiet NaN with payload bit 0 set
                "f9fe00", // negative half quiet NaN
                "f97c01", // half signaling NaN
                "fa7fc00000", // float32 quiet NaN
                "faffc00000", // negative float32 quiet NaN
                "fa7f800001", // float32 signaling NaN
                "fb7ff8000000000000", // float64 quiet NaN
                "fbfff8000000000000", // negative float64 quiet NaN
                "fb7ff0000000000001", // float64 signaling NaN
            )

        for (cfg in listOf(
            CborDecoderConfig.CORE_DETERMINISTIC,
            CborDecoderConfig.LENGTH_FIRST_CANONICAL,
            CborDecoderConfig(requirePreferredSerialization = true),
            CborDecoderConfig(requireCanonicalNaN = true),
        )) {
            val ok = Cbor.decodeFull(canonicalNaNHex.hexToByteArray(), cfg) as CborFloat
            assertTrue(ok.doubleValue.isNaN())

            for (badHex in nonCanonicalNaNs) {
                assertFailsWith<CborException>("Expected $badHex to be rejected under $cfg") {
                    Cbor.decodeFull(badHex.hexToByteArray(), cfg)
                }
                runBlocking {
                    val pipe = CborBytePipe(32)
                    pipe.write(LongByteBuffer.wrap(badHex.hexToByteArray()))
                    pipe.close()
                    val parser = CborParser(pipe, cfg)
                    assertFailsWith<CborException>("Expected streaming parser to reject $badHex") {
                        parser.nextToken()
                    }
                }
            }
        }

        // Default non-canonical decoder accepts all RFC 8949 NaN widths and retains exact wire bytes
        for (hex in nonCanonicalNaNs) {
            val decoded = Cbor.decodeFull(hex.hexToByteArray(), CborDecoderConfig.DEFAULT) as CborFloat
            assertTrue(decoded.doubleValue.isNaN())
            assertEquals(hex, Cbor.rawBytesOrNull(decoded)!!.toHexString())
        }

        // Canonical encode emits 0xf97e00 for narrowed NaN and rejects forced 32/64-bit or retained non-canonical NaN slices
        assertEquals(
            canonicalNaNHex,
            Cbor.encodeToByteArray(CborFloat(Double.NaN), CborEncoderConfig.CORE_DETERMINISTIC).toHexString(),
        )
        assertEquals(
            canonicalNaNHex,
            Cbor.encodeToByteArray(CborFloat(Double.NaN), CborEncoderConfig.LENGTH_FIRST_CANONICAL).toHexString(),
        )
        assertEquals(
            canonicalNaNHex,
            CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) { writeFloatBlocking(Double.NaN) }.toHexString(),
        )

        val retainedFloat64NaN = Cbor.decodeFull("fb7ff8000000000000".hexToByteArray(), CborDecoderConfig.DEFAULT)
        assertFailsWith<CborException> {
            Cbor.encodeToByteArray(
                retainedFloat64NaN,
                CborEncoderConfig(canonicalMode = CanonicalMode.CORE_DETERMINISTIC, narrowFloats = false, retainParsedSlices = true),
            )
        }
        assertFailsWith<CborException> {
            CborGenerator.toByteArray(CborEncoderConfig(canonicalMode = CanonicalMode.CORE_DETERMINISTIC, narrowFloats = false)) {
                writeFloat32Blocking(Float.NaN)
            }
        }
        assertFailsWith<CborException> {
            CborGenerator.toByteArray(CborEncoderConfig(canonicalMode = CanonicalMode.LENGTH_FIRST, narrowFloats = false)) {
                writeFloat64Blocking(Double.NaN)
            }
        }
    }

    @Test
    fun `DuplicateMapKeyPolicy KEEP_ALL CborMap entryPairs and TrustedSlice retention round-trip losslessly`() {
        // {1: "first", 2: [10, 20], 1: "second", 1_0(0x1801): "third"}
        val dupWireHex = "a40165666972737402820a1401667365636f6e641801657468697264"
        val dupWire = dupWireHex.hexToByteArray()
        val keepAllCfg = CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL)

        val mapSlice = Cbor.decodeFull(dupWire, keepAllCfg) as CborMap
        assertEquals(dupWireHex, Cbor.rawBytesOrNull(mapSlice)!!.toHexString())
        assertEquals(4, mapSlice.entryPairs.size)
        assertEquals(
            listOf("first", "[10, 20]", "second", "third"),
            mapSlice.entryPairs.map { (_, v) ->
                (v as? CborTextString)?.value ?: v.toDiagnosticString(false)
            },
        )
        assertEquals("1801", Cbor.rawBytesOrNull(mapSlice.entryPairs[3].first)!!.toHexString())

        // Streaming CborChannel.readFull with KEEP_ALL produces identical entryPairs and exact retained wire slices
        val mapStreamed =
            runBlocking {
                val ch = CborChannel(16, decoderConfig = keepAllCfg)
                coroutineScope {
                    launch {
                        // Feed byte-by-byte to exercise cross-window spooling in CborParser
                        for (b in dupWire) {
                            ch.write(LongByteBuffer.wrap(byteArrayOf(b)))
                        }
                        ch.close()
                    }
                    ch.readFull() as CborMap
                }
            }
        assertEquals(dupWireHex, Cbor.rawBytesOrNull(mapStreamed)!!.toHexString())
        assertEquals(mapSlice.entryPairs, mapStreamed.entryPairs)
        assertEquals(mapSlice, mapStreamed)
        assertEquals(mapSlice.hashCode(), mapStreamed.hashCode())

        // Construct CborMap.fromEntries in memory and encode with allowDuplicateMapKeys = true
        val constructed =
            CborMap.fromEntries(
                listOf(
                    CborInteger(1) to CborTextString("x"),
                    CborInteger(1) to CborTextString("y"),
                ),
            )
        val distinctSingle = CborMap.fromEntries(listOf(CborInteger(1) to CborTextString("y")))
        assertNotEquals(distinctSingle, constructed)

        assertFailsWith<CborException> {
            Cbor.encodeToByteArray(constructed, CborEncoderConfig.DEFAULT)
        }
        val encodedConstructed =
            Cbor.encodeToByteArray(constructed, CborEncoderConfig(allowDuplicateMapKeys = true))
        assertEquals("a2016178016179", encodedConstructed.toHexString())
        assertEquals(
            "a2016178016179",
            CborGenerator.toByteArray(CborEncoderConfig(allowDuplicateMapKeys = true)) {
                writeDataItemBlocking(constructed)
            }.toHexString(),
        )

        // validateContainerSlice routes through CborParser for both valid and truncated/trailing slices
        validateContainerSlice(
            MemorySegment.ofArray(dupWire),
            CborMajorType.MAP,
            chunked = false,
            typeName = "CborMap",
        )
        assertFailsWith<CborException> {
            validateContainerSlice(
                MemorySegment.ofArray("8201".hexToByteArray()),
                CborMajorType.ARRAY,
                chunked = false,
                typeName = "CborArray",
            )
        }
        assertFailsWith<CborException> {
            validateContainerSlice(
                MemorySegment.ofArray("8101ff".hexToByteArray()),
                CborMajorType.ARRAY,
                chunked = false,
                typeName = "CborArray",
            )
        }
    }
}
