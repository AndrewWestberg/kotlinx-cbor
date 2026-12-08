package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborEmbedded
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMajorType
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.decodeEmbeddedCbor
import technology.westberg.kotlinx.cbor.model.validateContainerSlice
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.lang.foreign.MemorySegment
import java.lang.management.ManagementFactory
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Modifier
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.IdentityHashMap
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

        // Document byte cap enforced per root item across decodeFull, decodeFirst, decodeSequence, CborEmbedded.decodeSequence, CborParser, and CborChannel
        val docCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxDocumentBytes = 4L))
        assertNotNull(Cbor.decodeFull("83010203".hexToByteArray(), docCfg))
        assertFailsWith<CborException> { Cbor.decodeFull("8401020304".hexToByteArray(), docCfg) }
        assertFailsWith<CborException> { Cbor.decodeFirst("8401020304".hexToByteArray(), docCfg) }
        assertEquals(
            listOf<CborDataItem>(
                CborInteger(1),
                CborInteger(2),
                CborInteger(3),
                CborInteger(4),
                CborInteger(5),
            ),
            Cbor.decodeSequence("0102030405".hexToByteArray(), docCfg),
        )
        assertFailsWith<CborException> { Cbor.decodeSequence("01028401020304".hexToByteArray(), docCfg) }

        val validEmbeddedSeq = CborByteString("830102038304050607".hexToByteArray(), CborTag(24uL))
        assertEquals(
            listOf<CborDataItem>(
                CborArray(mutableListOf(CborInteger(1), CborInteger(2), CborInteger(3))),
                CborArray(mutableListOf(CborInteger(4), CborInteger(5), CborInteger(6))),
                CborInteger(7),
            ),
            CborEmbedded.decodeSequence(validEmbeddedSeq, docCfg),
        )
        val oversizedEmbeddedSeq = CborByteString("018401020304".hexToByteArray(), CborTag(24uL))
        assertFailsWith<CborException> { CborEmbedded.decodeSequence(oversizedEmbeddedSeq, docCfg) }

        // Enclosing root tags count toward the active root item's document budget (c0 + 63616263 = 5 bytes > 4)
        assertFailsWith<CborException> { Cbor.decodeSequence("01c063616263".hexToByteArray(), docCfg) }
        assertEquals(
            listOf<CborDataItem>(
                CborInteger(1),
                CborTextString("ab", CborTag(0uL)),
                CborArray(mutableListOf(CborInteger(1), CborInteger(2), CborInteger(3))),
            ),
            Cbor.decodeSequence("01c062616283010203".hexToByteArray(), docCfg),
        )

        // CborParser slice & pipe (both tree materialization, token streaming, skipBytes, and recovery)
        val slowDocCfg =
            CborDecoderConfig(
                requirePreferredSerialization = true,
                streamConstraints = CborStreamConstraints(maxDocumentBytes = 4L),
            )
        for (cfg in listOf(docCfg, slowDocCfg)) {
            CborParser.fromBytes("830102039f0102ff07".hexToByteArray(), cfg).use { p ->
                assertEquals(CborArray(mutableListOf(CborInteger(1), CborInteger(2), CborInteger(3))), p.readDataItemBlocking())
                assertEquals(CborArray(mutableListOf(CborInteger(1), CborInteger(2)), chunked = true), p.readDataItemBlocking())
                assertEquals(CborInteger(7), p.readDataItemBlocking())
                assertNull(p.readDataItemOrNullBlocking())
            }
            CborParser.fromBytes("83010203999983040506".hexToByteArray(), cfg).use { p ->
                assertEquals(CborArray(mutableListOf(CborInteger(1), CborInteger(2), CborInteger(3))), p.readDataItemBlocking())
                assertEquals(2L, p.skipBytesBlocking(2L))
                assertEquals(CborArray(mutableListOf(CborInteger(4), CborInteger(5), CborInteger(6))), p.readDataItemBlocking())
                assertNull(p.readDataItemOrNullBlocking())
            }
        }

        runBlocking {
            val pipe = CborBytePipe(64L)
            pipe.write("830102038501020304999983050607".hexToByteArray())
            pipe.close()
            CborParser(pipe, docCfg).use { p ->
                assertEquals(CborArray(mutableListOf(CborInteger(1), CborInteger(2), CborInteger(3))), p.readDataItem())
                // Second item (85 01 02 03 04 99 99) exceeds 4 bytes on header 04; skip remaining 99 99 and read next 4-byte item
                assertFailsWith<CborException> { p.readDataItem() }
                assertEquals(2L, p.skipBytes(2L))
                assertEquals(CborArray(mutableListOf(CborInteger(5), CborInteger(6), CborInteger(7))), p.readDataItem())
                assertNull(p.readDataItemOrNull())
            }

            val seqCh = CborChannel(64, decoderConfig = docCfg)
            seqCh.write(LongByteBuffer.wrap("830102038304050607".hexToByteArray()))
            seqCh.close()
            assertEquals(CborArray(mutableListOf(CborInteger(1), CborInteger(2), CborInteger(3))), seqCh.read())
            assertEquals(CborArray(mutableListOf(CborInteger(4), CborInteger(5), CborInteger(6))), seqCh.read())
            assertEquals(CborInteger(7), seqCh.read())
            assertFailsWith<CborException> { seqCh.read() }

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

    @Test
    fun `pooled FULL and 128-bit BOUNDED key tables enforce exact CBOR equality across scalars strings tags and composites`() {
        val fullCfg =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                mapKeyTracking = MapKeyTracking.FULL,
            )
        val boundedCfg =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                mapKeyTracking = MapKeyTracking.BOUNDED,
                maxTrackedMapKeys = 64,
            )

        fun assertStreamDuplicate(
            hex: String,
            expectedKeyPreview: String? = null,
        ) {
            val wire = hex.hexToByteArray()
            for (cfg in listOf(fullCfg, boundedCfg)) {
                val sliceEx =
                    assertFailsWith<CborException>("Expected slice parser ($cfg) to reject $hex") {
                        val p = CborParser.fromBytes(wire, cfg)
                        while (p.nextTokenBlocking() != null) {
                            // drain tokens via skip path
                        }
                    }
                if (expectedKeyPreview != null) {
                    assertTrue(
                        sliceEx.message!!.contains("Duplicate map key $expectedKeyPreview"),
                        "Expected '$expectedKeyPreview' in '${sliceEx.message}'",
                    )
                }

                runBlocking {
                    val pipe = CborBytePipe(capacity = 16L)
                    val writer =
                        launch {
                            var off = 0
                            while (off < wire.size) {
                                val n = minOf(3, wire.size - off)
                                pipe.write(wire, off, n)
                                off += n
                            }
                            pipe.close()
                        }
                    val pipeEx =
                        assertFailsWith<CborException>("Expected pipe parser ($cfg) to reject $hex") {
                            val p = CborParser(pipe, cfg)
                            while (true) {
                                val tok = p.nextToken() ?: break
                                if (tok == CborTokenType.TEXT_STRING) p.readText()
                                if (tok == CborTokenType.BYTE_STRING) p.readBytes()
                            }
                        }
                    pipe.abort(pipeEx)
                    writer.join()
                    if (expectedKeyPreview != null) {
                        assertTrue(
                            pipeEx.message!!.contains("Duplicate map key $expectedKeyPreview"),
                            "Expected '$expectedKeyPreview' in '${pipeEx.message}'",
                        )
                    }
                }
            }
        }

        fun assertStreamDistinct(hex: String) {
            val wire = hex.hexToByteArray()
            for (cfg in listOf(fullCfg, boundedCfg)) {
                val p = CborParser.fromBytes(wire, cfg)
                while (p.nextTokenBlocking() != null) {
                    // succeeds
                }
                runBlocking {
                    val pipe = CborBytePipe(capacity = 16L)
                    val writer =
                        launch {
                            var off = 0
                            while (off < wire.size) {
                                val n = minOf(3, wire.size - off)
                                pipe.write(wire, off, n)
                                off += n
                            }
                            pipe.close()
                        }
                    val pp = CborParser(pipe, cfg)
                    while (true) {
                        val tok = pp.nextToken() ?: break
                        if (tok == CborTokenType.TEXT_STRING) pp.readText()
                        if (tok == CborTokenType.BYTE_STRING) pp.readBytes()
                    }
                    writer.join()
                }
            }
        }

        // 1. Integer widths: non-preferred encodings of the same integer collide
        assertStreamDuplicate("a20001180002", "0") // 0 (0x00) vs 0_0 (0x1800)
        assertStreamDuplicate("a219002a011b000000000000002a02", "42") // 42_1 vs 42_3
        assertStreamDuplicate("a2200139000002", "-1") // -1 (0x20) vs -1_1 (0x390000)
        assertStreamDuplicate("a21bffffffffffffffff011bffffffffffffffff02", "18446744073709551615")
        assertStreamDuplicate("a23bffffffffffffffff013bffffffffffffffff02", "-18446744073709551616")
        // ULong.MAX_VALUE (major 0, raw -1L) vs -2^64 (major 1, raw -1L) must remain distinct!
        assertStreamDistinct("a21bffffffffffffffff013bffffffffffffffff02")

        // 2. Plain integers remain distinct from Tag 2 / Tag 3 bignums in generic CBOR data model
        val nonValidatingFull = fullCfg.copy(validateBignumTags = false)
        val nonValidatingBounded = boundedCfg.copy(validateBignumTags = false)
        for (cfg in listOf(nonValidatingFull, nonValidatingBounded)) {
            // { 42: 1, 2(h'2a'): 2, -1: 3, 3(h'00'): 4 }
            val p = CborParser.fromBytes("a4182a01c2412a022003c3410004".hexToByteArray(), cfg)
            while (p.nextTokenBlocking() != null) {
                // plain ints and tagged byte strings are distinct
            }
        }
        // Duplicate 9-byte Tag 2 bignum: definite vs indefinite chunked byte string collides
        assertStreamDuplicate(
            "a2c24901000000000000000001c25f4401000000450000000000ff02",
        )

        // 3. Signed zeros (+0.0 vs -0.0 collide across widths; 0, +0.0, simple(0) remain distinct)
        assertStreamDuplicate("a2f9000001fb800000000000000002", "-0.0")
        assertStreamDuplicate("a2fa8000000001f9000002", "0.0")
        assertStreamDistinct("a30001f9000002e003") // 0, 0.0, simple(0)

        // 4. NaN bits: identical NaN sign + payload bits collide across widths; distinct NaN payloads/signs do not
        assertStreamDuplicate("a2f97e0001fb7ff800000000000002", "NaN")
        assertStreamDuplicate("a2fa7fc0000001f97e0002", "NaN")
        assertStreamDistinct("a4f97e0001f9fe0002f97e0103fb7ff000000000000104")

        // 5. Definite vs indefinite chunked byte & text strings (empty, ASCII, multi-byte UTF-8)
        assertStreamDuplicate("a260017fff02", "\"\"") // "" vs (_ )
        assertStreamDuplicate("a27f60ff016002", "\"\"") // (_ "") vs ""
        assertStreamDistinct("a240016002") // h'' vs ""
        // "λ🚀ok" = ce bb f0 9f 9a 80 6f 6b
        assertStreamDuplicate("a268cebbf09f9a806f6b017f62cebb64f09f9a80626f6bff02", "\"λ🚀ok\"")
        assertStreamDuplicate("a24a0102030405060708090a015f4301020344040506074308090aff02", "h'0102030405060708090a'")

        // 6. Composite keys: arrays, nested maps with reordered keys, and tagged items with tight maxDocumentBytes
        val tightCompositeCfg =
            fullCfg.copy(
                streamConstraints = CborStreamConstraints(maxDocumentBytes = 48L),
            )
        // { [1, "a"]: 0, [1, (_ "a")]: 1 } -> 14 bytes total, composite key [1, "a"] collides
        assertFailsWith<CborException> {
            val p = CborParser.fromBytes("a2820161610082017f6161ff01".hexToByteArray(), tightCompositeCfg)
            while (p.nextTokenBlocking() != null) {
                // composite key preview parser reuses cached config without tripping outer document offset
            }
        }
        // Nested map keys with reordered entries collide: { {"a": 1, "b": 2}: 0, {"b": 2, "a": 1}: 1 }
        assertStreamDuplicate("a2a261610161620200a261620261610101")
        // Distinct tagged vs untagged text keys: { "2026-01-01": 1, 0("2026-01-01"): 2 }
        assertStreamDistinct("a26a323032362d30312d303101c06a323032362d30312d303102")
    }

    @Test
    fun `MapKeyTracking BOUNDED handles maxTrackedMapKeys zero and ParserFrame releases pooled tables above 512`() {
        // 1. maxTrackedMapKeys = 0 under MapKeyTracking.BOUNDED safely disables token-level window tracking
        // without throwing or indexing zero-sized arrays, while readDataItem() still enforces REJECT.
        val zeroBoundedCfg =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                mapKeyTracking = MapKeyTracking.BOUNDED,
                maxTrackedMapKeys = 0,
            )
        val dupMapWire =
            CborGenerator.toByteArray(CborEncoderConfig(allowDuplicateMapKeys = true)) {
                writeStartMapBlocking(4)
                writeIntBlocking(1)
                writeIntBlocking(10)
                writeIntBlocking(1)
                writeIntBlocking(20)
                writeTextStringBlocking("dup")
                writeIntBlocking(30)
                writeTextStringBlocking("dup")
                writeIntBlocking(40)
                writeEndMapBlocking()
            }
        val tokenParser = CborParser.fromBytes(dupMapWire, zeroBoundedCfg)
        while (tokenParser.nextTokenBlocking() != null) {
            // succeeds cleanly with maxTrackedMapKeys = 0
        }
        tokenParser.reset()
        assertFailsWith<CborException> {
            tokenParser.readDataItemBlocking()
        }

        // 2. Pooled scalar, string, and bounded tables release backing arrays > 512 entries on frame reset
        val largeThenSmallWire =
            ByteArrayOutputStream().apply {
                // Sequence of two maps: first has 600 scalar keys + 600 string keys (table cap grows to 1024 > 512),
                // second has 2 keys (triggers frame reset on depth 0).
                write(
                    CborGenerator.toByteArray {
                        writeStartMapBlocking(1200)
                        for (i in 0 until 600) {
                            writeIntBlocking(i)
                            writeBooleanBlocking(true)
                        }
                        for (i in 0 until 600) {
                            writeTextStringBlocking("key-$i")
                            writeBooleanBlocking(false)
                        }
                        writeEndMapBlocking()
                    },
                )
                write(
                    CborGenerator.toByteArray {
                        writeStartMapBlocking(2)
                        writeIntBlocking(1)
                        writeTextStringBlocking("a")
                        writeTextStringBlocking("k")
                        writeTextStringBlocking("b")
                        writeEndMapBlocking()
                    },
                )
            }.toByteArray()

        for (cfg in listOf(
            CborDecoderConfig.DEFAULT,
            CborDecoderConfig(mapKeyTracking = MapKeyTracking.BOUNDED, maxTrackedMapKeys = 600),
        )) {
            val parser = CborParser.fromBytes(largeThenSmallWire, cfg)
            // Drain first large map (1200 entries)
            assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
            parser.skipChildrenBlocking()

            // Start second small map (resets framePool[0] and shrinks >512 tables)
            assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
            val framePoolField = CborParser::class.java.getDeclaredField("framePool").apply { isAccessible = true }
            val frames = framePoolField.get(parser) as List<*>
            val frame0 = frames[0]!!
            val scalarStatesField = frame0.javaClass.getDeclaredField("scalarStates").apply { isAccessible = true }
            val strStatesField = frame0.javaClass.getDeclaredField("strStates").apply { isAccessible = true }
            assertNull(scalarStatesField.get(frame0), "Expected >512 scalarStates array to be released on frame reset")
            assertNull(strStatesField.get(frame0), "Expected >512 strStates array to be released on frame reset")

            if (cfg.mapKeyTracking == MapKeyTracking.BOUNDED) {
                val boundedKeysField = frame0.javaClass.getDeclaredField("boundedKeys").apply { isAccessible = true }
                val bk = boundedKeysField.get(frame0)!!
                val bkStatesField = bk.javaClass.getDeclaredField("states").apply { isAccessible = true }
                assertNull(bkStatesField.get(bk), "Expected >512 BoundedKeyTable states array to be released on reset")
            }

            // Drain remainder of second map and verify small tables allocate cleanly at initial capacity 16
            parser.skipChildrenBlocking()
            assertNull(parser.nextTokenBlocking())
            if (cfg.mapKeyTracking == MapKeyTracking.FULL) {
                assertEquals(16, (scalarStatesField.get(frame0) as ByteArray).size)
                assertEquals(16, (strStatesField.get(frame0) as ByteArray).size)
            }
        }
    }

    @Test
    fun `readCurrentDetachedDataItemSlice handles empty single-entry multi-entry and duplicate-key maps`() {
        val sequenceWire =
            ByteArrayOutputStream().apply {
                // 0-entry map: {}
                write("a0".hexToByteArray())
                // 1-entry non-bstr map: {1: "only"} (exercises lazy null seenKeyIndices fast path)
                write(
                    CborGenerator.toByteArray {
                        writeStartMapBlocking(1)
                        writeIntBlocking(1)
                        writeTextStringBlocking("only")
                        writeEndMapBlocking()
                    },
                )
                // Multi-entry nested map: {"a": {10: "ten"}, "b": [1, 2]}
                write(
                    CborGenerator.toByteArray {
                        writeStartMapBlocking(2)
                        writeTextStringBlocking("a")
                        writeStartMapBlocking(1)
                        writeIntBlocking(10)
                        writeTextStringBlocking("ten")
                        writeEndMapBlocking()
                        writeTextStringBlocking("b")
                        writeStartArrayBlocking(2)
                        writeIntBlocking(1)
                        writeIntBlocking(2)
                        writeEndArrayBlocking()
                        writeEndMapBlocking()
                    },
                )
            }.toByteArray()

        for (unmodifiable in listOf(false, true)) {
            val backingCopy = sequenceWire.copyOf()
            val parser = CborParser.fromBytes(backingCopy)

            assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
            val emptyMap =
                (if (unmodifiable) parser.readCurrentDetachedUnmodifiableDataItemBlocking() else parser.readCurrentDetachedDataItemBlocking()) as CborMap
            assertEquals(0, emptyMap.size)
            assertEquals(unmodifiable, emptyMap.isUnmodifiable)

            assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
            val singleMap =
                (if (unmodifiable) parser.readCurrentDetachedUnmodifiableDataItemBlocking() else parser.readCurrentDetachedDataItemBlocking()) as CborMap
            assertEquals(1, singleMap.size)
            assertEquals(CborTextString("only"), singleMap[CborInteger(1)])
            assertEquals(unmodifiable, singleMap.isUnmodifiable)

            assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
            val multiMap =
                (if (unmodifiable) parser.readCurrentDetachedUnmodifiableDataItemBlocking() else parser.readCurrentDetachedDataItemBlocking()) as CborMap
            assertEquals(2, multiMap.size)
            val nestedSingle = multiMap[CborTextString("a")] as CborMap
            assertEquals(CborTextString("ten"), nestedSingle[CborInteger(10)])
            assertEquals(unmodifiable, multiMap.isUnmodifiable)
            assertEquals(unmodifiable, nestedSingle.isUnmodifiable)
            assertNull(parser.nextTokenBlocking())

            // Mutating input array must not mutate detached wire slices
            val expectedSingleHex = Cbor.rawBytesOrNull(singleMap)!!.toHexString()
            backingCopy.fill(0xff.toByte())
            assertEquals(expectedSingleHex, Cbor.rawBytesOrNull(singleMap)!!.toHexString())
        }

        // Duplicate keys: {1: "first", 2: "two", 1_0(0x1801): "last"}
        val dupWireHex = "a301656669727374026374776f1801646c617374"
        val dupWire = dupWireHex.hexToByteArray()

        for (unmodifiable in listOf(false, true)) {
            val rejectParser = CborParser.fromBytes(dupWire, CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT))
            assertEquals(CborTokenType.START_MAP, rejectParser.nextTokenBlocking())
            assertFailsWith<CborException> {
                if (unmodifiable) rejectParser.readCurrentDetachedUnmodifiableDataItemBlocking() else rejectParser.readCurrentDetachedDataItemBlocking()
            }

            val keepFirstParser = CborParser.fromBytes(dupWire, CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_FIRST))
            assertEquals(CborTokenType.START_MAP, keepFirstParser.nextTokenBlocking())
            val keepFirstMap =
                (if (unmodifiable) keepFirstParser.readCurrentDetachedUnmodifiableDataItemBlocking() else keepFirstParser.readCurrentDetachedDataItemBlocking()) as CborMap
            assertEquals(2, keepFirstMap.size)
            assertEquals(CborTextString("first"), keepFirstMap[CborInteger(1)])
            assertEquals(CborTextString("two"), keepFirstMap[CborInteger(2)])

            val overwriteParser = CborParser.fromBytes(dupWire, CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST))
            assertEquals(CborTokenType.START_MAP, overwriteParser.nextTokenBlocking())
            val overwriteMap =
                (if (unmodifiable) overwriteParser.readCurrentDetachedUnmodifiableDataItemBlocking() else overwriteParser.readCurrentDetachedDataItemBlocking()) as CborMap
            assertEquals(2, overwriteMap.size)
            assertEquals(CborTextString("last"), overwriteMap[CborInteger(1)])
            assertEquals(CborTextString("two"), overwriteMap[CborInteger(2)])

            val keepAllParser = CborParser.fromBytes(dupWire, CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL))
            assertEquals(CborTokenType.START_MAP, keepAllParser.nextTokenBlocking())
            val keepAllMap =
                (if (unmodifiable) keepAllParser.readCurrentDetachedUnmodifiableDataItemBlocking() else keepAllParser.readCurrentDetachedDataItemBlocking()) as CborMap
            assertEquals(3, keepAllMap.entryPairs.size)
            assertEquals(
                listOf("first", "two", "last"),
                keepAllMap.entryPairs.map { (_, v) -> (v as CborTextString).value },
            )
            assertEquals(dupWireHex, Cbor.rawBytesOrNull(keepAllMap)!!.toHexString())
        }
    }

    @Test
    fun `cumulative tag and container depth and empty container limits hold across all decoders`() {
        // 500 interleaved tag+array wrappers = 1000 combined nesting depth (succeeds at default 1000)
        val ok500Wrappers = ("c081".repeat(500) + "00").hexToByteArray()
        assertNotNull(Cbor.decodeFull(ok500Wrappers))

        // 501 wrappers (depth 1002) and 9,010 wrappers must fail with CborException across slice, pull, and channel
        val bad501Wrappers = ("c081".repeat(501) + "00").hexToByteArray()
        val bad9010Wrappers = ("c081".repeat(9_010) + "00").hexToByteArray()
        for (payload in listOf(bad501Wrappers, bad9010Wrappers)) {
            assertFailsWith<CborException> { Cbor.decodeFull(payload) }
            assertFailsWith<CborException> {
                CborParser.fromBytes(payload).use { parser ->
                    while (parser.nextTokenBlocking() != null) {
                        // exhaust tokens
                    }
                }
            }
            runBlocking {
                val ch = CborChannel(4096)
                coroutineScope {
                    val writer =
                        launch {
                            try {
                                ch.write(LongByteBuffer.wrap(payload))
                                ch.close()
                            } catch (_: CborException) {
                                // aborted by reader
                            }
                        }
                    assertFailsWith<CborException> { ch.readFull() }
                    writer.join()
                }
            }
        }

        // CborParser.nestingDepth continues to report container depth rather than tag count
        CborParser.fromBytes("c08107".hexToByteArray()).use { parser ->
            assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
            assertEquals(0, parser.nestingDepth)
            assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
            assertEquals(1, parser.nestingDepth)
            assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
            assertEquals(1, parser.nestingDepth)
            assertEquals(CborTokenType.END_ARRAY, parser.nextTokenBlocking())
            assertEquals(0, parser.nestingDepth)
        }

        // Empty containers (arg == 0) and tagged containers enforce maxNestingDepth
        val depth1Cfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxNestingDepth = 1))
        val depth2Cfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxNestingDepth = 2))
        for (validAtDepth1 in listOf("80", "a0", "c001")) {
            assertNotNull(Cbor.decodeFull(validAtDepth1.hexToByteArray(), depth1Cfg))
        }
        for (invalidAtDepth1 in listOf("8180", "a101a0", "c080", "c0a0", "c05f4101ff")) {
            val bytes = invalidAtDepth1.hexToByteArray()
            assertFailsWith<CborException>("Expected $invalidAtDepth1 to fail at maxNestingDepth=1") {
                Cbor.decodeFull(bytes, depth1Cfg)
            }
            assertFailsWith<CborException>("Expected pull parser on $invalidAtDepth1 to fail at maxNestingDepth=1") {
                CborParser.fromBytes(bytes, depth1Cfg).use { p ->
                    while (p.nextTokenBlocking() != null) {
                        // exhaust
                    }
                }
            }
            assertNotNull(Cbor.decodeFull(bytes, depth2Cfg))
        }

        // Enclosing tags on open containers propagate into parsedDepth for nested Tag 24 embedded CBOR
        // 0([ 24(h'8180') ]): tag 0 (1) + outer array (2) + tag 24 (3) + inner array (4) + empty inner array (5)
        val embeddedEmptyNested = "c081d818428180".hexToByteArray()
        val depth4Cfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxNestingDepth = 4))
        val depth5Cfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxNestingDepth = 5))

        val outer4 = Cbor.decodeFull(embeddedEmptyNested, depth4Cfg) as CborArray
        assertFailsWith<CborException> {
            outer4[0].decodeEmbeddedCbor(config = depth4Cfg)
        }
        val outer5 = Cbor.decodeFull(embeddedEmptyNested, depth5Cfg) as CborArray
        assertEquals(CborArray(mutableListOf(CborArray())), outer5[0].decodeEmbeddedCbor(config = depth5Cfg))

        runBlocking {
            val ch = CborChannel(64, decoderConfig = depth4Cfg)
            ch.write(LongByteBuffer.wrap(embeddedEmptyNested))
            ch.close()
            val streamedOuter = ch.readFull() as CborArray
            assertFailsWith<CborException> {
                CborEmbedded.decode(streamedOuter[0], depth4Cfg)
            }

            // CborChannel.read(tag), readFull(tag), tryReadOrThrowIncomplete, and asTokenFlow single-count outer tags
            val depth3Cfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxNestingDepth = 3))
            val tag42 = CborTag(42uL)
            val twoOuterTags = CborTag(42uL, tag = CborTag(43uL))

            for (payloadHex in listOf("80", "a0", "c001", "5f4101ff", "7f6161ff")) {
                val payloadBytes = payloadHex.hexToByteArray()

                // Fails at maxNestingDepth = 1 (outer tag = 1, inner container/tag/chunked-string = 2)
                val failReadCh = CborChannel(64, decoderConfig = depth1Cfg)
                failReadCh.write(LongByteBuffer.wrap(payloadBytes))
                failReadCh.close()
                assertFailsWith<CborException>("Expected read(tag) on $payloadHex to fail at depth 1") {
                    failReadCh.read(tag = tag42)
                }

                val failReadFullCh = CborChannel(8, decoderConfig = depth1Cfg)
                kotlinx.coroutines.supervisorScope {
                    val blockedWriter =
                        async {
                            failReadFullCh.write(LongByteBuffer.wrap(payloadBytes + ByteArray(32) { 0x01 }))
                        }
                    assertFailsWith<CborException>("Expected readFull(tag) on $payloadHex to fail and abort at depth 1") {
                        failReadFullCh.readFull(tag = tag42)
                    }
                    assertTrue(failReadFullCh.bytePipe.isAborted)
                    assertFailsWith<CborException> {
                        blockedWriter.await()
                    }
                }

                assertFailsWith<CborException>("Expected tryReadOrThrowIncomplete on $payloadHex to fail at depth 1") {
                    CborSliceParsers.tryReadOrThrowIncomplete(
                        segment = MemorySegment.ofArray(payloadBytes),
                        baseOffset = 0L,
                        config = depth1Cfg,
                        pendingTag = tag42,
                        onIncomplete = { error("Unexpected incomplete input") },
                    )
                }

                // Succeeds at exact maxNestingDepth = 2 without aborting the channel
                val okReadCh = CborChannel(64, decoderConfig = depth2Cfg)
                okReadCh.write(LongByteBuffer.wrap(payloadBytes))
                okReadCh.close()
                val readItem = okReadCh.read(tag = tag42)
                assertTrue(CborTag.hasOutermostTag(readItem, 42L))

                val okReadFullCh = CborChannel(64, decoderConfig = depth2Cfg)
                okReadFullCh.write(LongByteBuffer.wrap(payloadBytes))
                okReadFullCh.close()
                val readFullItem = okReadFullCh.readFull(tag = tag42)
                assertFalse(okReadFullCh.bytePipe.isAborted)
                assertEquals(readItem, readFullItem)

                val sliceRes =
                    CborSliceParsers.tryReadOrThrowIncomplete(
                        segment = MemorySegment.ofArray(payloadBytes),
                        baseOffset = 0L,
                        config = depth2Cfg,
                        pendingTag = tag42,
                        onIncomplete = { error("Unexpected incomplete input") },
                    )
                assertEquals(payloadBytes.size.toLong(), sliceRes.bytesConsumed)
                assertEquals(readItem, sliceRes.item)
            }

            // Chained outer tags: 43(42(1)) has depth 2; 43(42([])) has depth 3
            val scalar01 = "01".hexToByteArray()
            assertFailsWith<CborException> {
                CborSliceParsers.tryReadOrThrowIncomplete(
                    segment = MemorySegment.ofArray(scalar01),
                    baseOffset = 0L,
                    config = depth1Cfg,
                    pendingTag = twoOuterTags,
                    onIncomplete = { error("Unexpected incomplete") },
                )
            }
            val twoTagScalar =
                CborSliceParsers.tryReadOrThrowIncomplete(
                    segment = MemorySegment.ofArray(scalar01),
                    baseOffset = 0L,
                    config = depth2Cfg,
                    pendingTag = twoOuterTags,
                    onIncomplete = { error("Unexpected incomplete") },
                )
            assertEquals(listOf(43L, 42L), CborTag.allTags(twoTagScalar.item))

            val emptyArrBytes = "80".hexToByteArray()
            val failTwoTagCh = CborChannel(64, decoderConfig = depth2Cfg)
            failTwoTagCh.write(LongByteBuffer.wrap(emptyArrBytes))
            failTwoTagCh.close()
            assertFailsWith<CborException> {
                failTwoTagCh.readFull(tag = twoOuterTags)
            }
            val okTwoTagCh = CborChannel(64, decoderConfig = depth3Cfg)
            okTwoTagCh.write(LongByteBuffer.wrap(emptyArrBytes))
            okTwoTagCh.close()
            val okTwoTagArr = okTwoTagCh.readFull(tag = twoOuterTags)
            assertFalse(okTwoTagCh.bytePipe.isAborted)
            assertEquals(listOf(43L, 42L), CborTag.allTags(okTwoTagArr))

            // Pre-consumed wire tag via parser().nextToken() + read(tag) chains tags and enforces exact depth
            val preConsumedFailScalar = CborChannel(64, decoderConfig = depth1Cfg)
            preConsumedFailScalar.write(LongByteBuffer.wrap("c001".hexToByteArray()))
            preConsumedFailScalar.close()
            assertEquals(CborTokenType.TAG, preConsumedFailScalar.parser().nextToken())
            assertFailsWith<CborException> {
                preConsumedFailScalar.read(tag = tag42)
            }

            val preConsumedOkScalar = CborChannel(64, decoderConfig = depth2Cfg)
            preConsumedOkScalar.write(LongByteBuffer.wrap("c001".hexToByteArray()))
            preConsumedOkScalar.close()
            assertEquals(CborTokenType.TAG, preConsumedOkScalar.parser().nextToken())
            val chainedScalar = preConsumedOkScalar.read(tag = tag42)
            assertEquals(listOf(42L, 0L), CborTag.allTags(chainedScalar))

            val preConsumedFailArr = CborChannel(64, decoderConfig = depth2Cfg)
            preConsumedFailArr.write(LongByteBuffer.wrap("c080".hexToByteArray()))
            preConsumedFailArr.close()
            assertEquals(CborTokenType.TAG, preConsumedFailArr.parser().nextToken())
            assertFailsWith<CborException> {
                preConsumedFailArr.read(tag = tag42)
            }

            val preConsumedOkArr = CborChannel(64, decoderConfig = depth3Cfg)
            preConsumedOkArr.write(LongByteBuffer.wrap("c080".hexToByteArray()))
            preConsumedOkArr.close()
            assertEquals(CborTokenType.TAG, preConsumedOkArr.parser().nextToken())
            val chainedArr = preConsumedOkArr.read(tag = tag42)
            assertEquals(listOf(42L, 0L), CborTag.allTags(chainedArr))

            CborParser.fromBytes("c080".hexToByteArray(), depth3Cfg).use { sp ->
                assertEquals(CborTokenType.TAG, sp.nextTokenBlocking())
                val sliceChained = sp.readNextItemSlice(initialTag = tag42, allowRootEof = false)!!
                assertEquals(listOf(42L, 0L), CborTag.allTags(sliceChained))
            }

            // Outer-tagged container propagating parsedDepth into nested Tag 24 CborEmbedded:
            // 42([ 24(h'8180') ]) -> tag 42 (1) + outer array (2) + tag 24 (3) + inner array (4) + inner empty array (5)
            val untaggedOuterEmbedded = "81d818428180".hexToByteArray()
            val embCh4 = CborChannel(64, decoderConfig = depth4Cfg)
            embCh4.write(LongByteBuffer.wrap(untaggedOuterEmbedded))
            embCh4.close()
            val embOuter4 = embCh4.readFull(tag = tag42) as CborArray
            assertFailsWith<CborException> {
                CborEmbedded.decode(embOuter4[0], depth4Cfg)
            }

            val embCh5 = CborChannel(64, decoderConfig = depth5Cfg)
            embCh5.write(LongByteBuffer.wrap(untaggedOuterEmbedded))
            embCh5.close()
            val embOuter5 = embCh5.readFull(tag = tag42) as CborArray
            assertEquals(CborArray(mutableListOf(CborArray())), CborEmbedded.decode(embOuter5[0], depth5Cfg))

            val sliceEmb5 =
                CborSliceParsers.tryReadOrThrowIncomplete(
                    segment = MemorySegment.ofArray(untaggedOuterEmbedded),
                    baseOffset = 0L,
                    config = depth5Cfg,
                    pendingTag = tag42,
                    onIncomplete = { error("Unexpected incomplete") },
                ).item as CborArray
            assertEquals(CborArray(mutableListOf(CborArray())), CborEmbedded.decode(sliceEmb5[0], depth5Cfg))

            // CborChannel.asTokenFlow enforces maxNestingDepth across containers, tags, and chunked strings
            val depth1ValidFlows =
                mapOf(
                    "80" to listOf(CborTokenType.START_ARRAY, CborTokenType.END_ARRAY),
                    "a0" to listOf(CborTokenType.START_MAP, CborTokenType.END_MAP),
                    "c001" to listOf(CborTokenType.TAG, CborTokenType.UNSIGNED_INTEGER),
                    "5f4101ff" to
                        listOf(
                            CborTokenType.START_INDEFINITE_BYTE_STRING,
                            CborTokenType.BYTE_STRING,
                            CborTokenType.END_INDEFINITE_BYTE_STRING,
                        ),
                    "7f6161ff" to
                        listOf(
                            CborTokenType.START_INDEFINITE_TEXT_STRING,
                            CborTokenType.TEXT_STRING,
                            CborTokenType.END_INDEFINITE_TEXT_STRING,
                        ),
                )
            for ((hex, expectedTokens) in depth1ValidFlows) {
                val flowCh = CborChannel(64, decoderConfig = depth1Cfg)
                flowCh.write(LongByteBuffer.wrap(hex.hexToByteArray()))
                flowCh.close()
                assertEquals(expectedTokens, flowCh.asTokenFlow().toList(), "Expected valid depth-1 token flow for $hex")
            }

            val depth2OnlyFlows =
                mapOf(
                    "8180" to
                        listOf(
                            CborTokenType.START_ARRAY,
                            CborTokenType.START_ARRAY,
                            CborTokenType.END_ARRAY,
                            CborTokenType.END_ARRAY,
                        ),
                    "a101a0" to
                        listOf(
                            CborTokenType.START_MAP,
                            CborTokenType.UNSIGNED_INTEGER,
                            CborTokenType.START_MAP,
                            CborTokenType.END_MAP,
                            CborTokenType.END_MAP,
                        ),
                    "c0c101" to listOf(CborTokenType.TAG, CborTokenType.TAG, CborTokenType.UNSIGNED_INTEGER),
                    "c080" to listOf(CborTokenType.TAG, CborTokenType.START_ARRAY, CborTokenType.END_ARRAY),
                    "c05f4101ff" to
                        listOf(
                            CborTokenType.TAG,
                            CborTokenType.START_INDEFINITE_BYTE_STRING,
                            CborTokenType.BYTE_STRING,
                            CborTokenType.END_INDEFINITE_BYTE_STRING,
                        ),
                    "c07f6161ff" to
                        listOf(
                            CborTokenType.TAG,
                            CborTokenType.START_INDEFINITE_TEXT_STRING,
                            CborTokenType.TEXT_STRING,
                            CborTokenType.END_INDEFINITE_TEXT_STRING,
                        ),
                )
            for ((hex, expectedTokens) in depth2OnlyFlows) {
                val failFlowCh = CborChannel(64, decoderConfig = depth1Cfg)
                failFlowCh.write(LongByteBuffer.wrap(hex.hexToByteArray()))
                failFlowCh.close()
                assertFailsWith<CborException>("Expected asTokenFlow on $hex to fail at depth 1") {
                    failFlowCh.asTokenFlow().toList()
                }

                val okFlowCh = CborChannel(64, decoderConfig = depth2Cfg)
                okFlowCh.write(LongByteBuffer.wrap(hex.hexToByteArray()))
                okFlowCh.close()
                assertEquals(expectedTokens, okFlowCh.asTokenFlow().toList(), "Expected valid depth-2 token flow for $hex")
            }
        }
    }

    @Test
    fun `unpaired UTF-16 surrogates throw CborException across CborGenerator and Cbor encoders`() {
        val badStrings = listOf("\uD800", "\uDC00", "prefix\uD83D", "a\uD800b", "\uDC00suffix")
        for (bad in badStrings) {
            assertFailsWith<CborException> {
                Cbor.encodeToByteArray(CborTextString(bad))
            }
            assertFailsWith<CborException> {
                Cbor.encode(CborTextString(bad))
            }
            assertFailsWith<CborException> {
                writeConfiguredItem(ByteArrayOutputStream(), CborTextString(bad), CborEncoderConfig.DEFAULT)
            }
            assertFailsWith<CborException> {
                CborGenerator.forByteArray(initialCapacity = 16, chunkSize = 16).use { gen ->
                    gen.writeTextStringBlocking(bad)
                }
            }
            assertFailsWith<CborException> {
                CborGenerator.forByteArray(initialCapacity = 16, chunkSize = 16).use { gen ->
                    gen.writeStartMapBlocking(1L)
                    gen.writeFieldNameBlocking(bad)
                }
            }
            assertFailsWith<CborException> {
                CborGenerator.forByteArray(initialCapacity = 16, chunkSize = 16).use { gen ->
                    gen.writeDataItemBlocking(CborTextString(bad))
                }
            }
            assertFailsWith<CborException> {
                CborGenerator.toOutputStream(ByteArrayOutputStream(), chunkSize = 16).use { gen ->
                    gen.writeTextStringBlocking("0123456789abcdef$bad")
                }
            }
            runBlocking {
                val pipe = CborBytePipe(64L)
                assertFailsWith<CborException> {
                    CborGenerator(pipe, chunkSize = 16, closePipeOnClose = true).use { gen ->
                        gen.writeTextString("0123456789abcdef$bad")
                    }
                }
            }
        }
    }

    @Test
    fun `readCurrentDataItem preserves cached text and bytes and retains wire slices across slice and pipe`() {
        // Non-canonical tagged text: 256("hello"_1) = d9 0100 78 05 68656c6c6f
        val taggedTextHex = "d90100780568656c6c6f"
        // Non-canonical tagged bytes: 42(h'deadbeef'_1) = d8 2a 58 04 deadbeef
        val taggedBytesHex = "d82a5804deadbeef"
        val combined = (taggedTextHex + taggedBytesHex + "182a").hexToByteArray()

        CborParser.fromBytes(combined).use { parser ->
            assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
            assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
            assertEquals("hello", parser.readTextBlocking())
            assertTrue(parser.hasCachedText())

            val sliceItem = parser.readCurrentDataItemBlocking() as CborTextString
            assertTrue(parser.hasCachedText())
            assertEquals("hello", parser.readTextBlocking())
            assertEquals(taggedTextHex, Cbor.rawBytesOrNull(sliceItem)?.toHexString())

            val detachedItem = parser.readCurrentDetachedDataItemBlocking() as CborTextString
            assertTrue(parser.hasCachedText())
            assertEquals("hello", parser.readTextBlocking())
            assertEquals(taggedTextHex, Cbor.rawBytesOrNull(detachedItem)?.toHexString())

            assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
            assertEquals(CborTokenType.BYTE_STRING, parser.nextTokenBlocking())
            assertContentEquals("deadbeef".hexToByteArray(), parser.readBytesBlocking())
            assertTrue(parser.hasCachedBytes())

            val byteSliceItem = parser.readCurrentDataItemBlocking() as CborByteString
            assertTrue(parser.hasCachedBytes())
            assertContentEquals("deadbeef".hexToByteArray(), parser.readBytesBlocking())
            assertEquals(taggedBytesHex, Cbor.rawBytesOrNull(byteSliceItem)?.toHexString())

            val byteDetachedItem = parser.readCurrentDetachedDataItemBlocking() as CborByteString
            assertTrue(parser.hasCachedBytes())
            assertContentEquals("deadbeef".hexToByteArray(), parser.readBytesBlocking())
            assertEquals(taggedBytesHex, Cbor.rawBytesOrNull(byteDetachedItem)?.toHexString())

            // Repeated readCurrentDataItem on scalar token also retains wire slice
            assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
            val firstScalar = parser.readCurrentDataItemBlocking()
            val secondScalar = parser.readCurrentDataItemBlocking()
            assertEquals("182a", Cbor.rawBytesOrNull(firstScalar)?.toHexString())
            assertEquals("182a", Cbor.rawBytesOrNull(secondScalar)?.toHexString())
            assertNull(parser.nextTokenBlocking())
        }

        // Reverse order on slice: readCurrentDataItem() followed by readText() / readBytes()
        CborParser.fromBytes((taggedTextHex + taggedBytesHex).hexToByteArray()).use { parser ->
            assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
            assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
            val itemFirst = parser.readCurrentDataItemBlocking()
            assertEquals(taggedTextHex, Cbor.rawBytesOrNull(itemFirst)?.toHexString())
            assertEquals("hello", parser.readTextBlocking())

            assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
            assertEquals(CborTokenType.BYTE_STRING, parser.nextTokenBlocking())
            val bytesFirst = parser.readCurrentDataItemBlocking()
            assertEquals(taggedBytesHex, Cbor.rawBytesOrNull(bytesFirst)?.toHexString())
            assertContentEquals("deadbeef".hexToByteArray(), parser.readBytesBlocking())
        }

        // Multi-chunk pipe: payload spans multiple refills of a small 32-byte CborBytePipe
        val longText = "abcdefghij".repeat(10) // 100 ASCII bytes
        val longBytes = ByteArray(96) { (it * 7 + 3).toByte() }
        // d9 0200 (tag 512) + 79 0064 (2-byte text len 100) + payload
        val multiChunkTextWire = "d90200790064".hexToByteArray() + longText.encodeToByteArray()
        // d9 0201 (tag 513) + 59 0060 (2-byte byte len 96) + payload
        val multiChunkBytesWire = "d90201590060".hexToByteArray() + longBytes
        val fullPipePayload = multiChunkTextWire + multiChunkBytesWire

        runBlocking {
            val pipe = CborBytePipe(32L)
            coroutineScope {
                val writer =
                    launch {
                        var off = 0
                        while (off < fullPipePayload.size) {
                            val step = minOf(19, fullPipePayload.size - off)
                            pipe.write(fullPipePayload, off, step)
                            off += step
                        }
                        pipe.close()
                    }
                CborParser(pipe).use { parser ->
                    assertEquals(CborTokenType.TAG, parser.nextToken())
                    assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                    assertEquals(longText, parser.readText())
                    assertTrue(parser.hasCachedText())
                    val pipeTextItem = parser.readCurrentDataItem() as CborTextString
                    assertTrue(parser.hasCachedText())
                    assertEquals(longText, parser.readText())
                    assertContentEquals(multiChunkTextWire, Cbor.rawBytesOrNull(pipeTextItem))

                    assertEquals(CborTokenType.TAG, parser.nextToken())
                    assertEquals(CborTokenType.BYTE_STRING, parser.nextToken())
                    assertContentEquals(longBytes, parser.readBytes())
                    assertTrue(parser.hasCachedBytes())
                    val pipeBytesItem = parser.readCurrentDetachedDataItem() as CborByteString
                    assertTrue(parser.hasCachedBytes())
                    assertContentEquals(longBytes, parser.readBytes())
                    assertContentEquals(multiChunkBytesWire, Cbor.rawBytesOrNull(pipeBytesItem))

                    assertNull(parser.nextToken())
                }
                writer.join()
            }
        }
    }

    @Test
    fun `maxDocumentBytes rebases across CborBytePipe clear and CborChannel clear with monotonic offsets`() {
        val docCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxDocumentBytes = 4L))

        runBlocking {
            val pipe = CborBytePipe(64L)
            val parser = CborParser(pipe, docCfg)

            // Discard 20 unread bytes via pipe.clear(); next 4-byte document must succeed
            pipe.write(ByteArray(20) { 0x01 })
            pipe.clear()
            assertEquals(20L, pipe.totalBytesRead)

            pipe.write("83010203".hexToByteArray())
            assertEquals(CborArray(mutableListOf(CborInteger(1), CborInteger(2), CborInteger(3))), parser.readDataItem())
            assertEquals(24L, parser.streamOffset)

            // Clear with zero unread bytes in pipe after consuming a 4-byte document; next 4-byte document still succeeds
            pipe.clear()
            pipe.write("83040506".hexToByteArray())
            assertEquals(CborArray(mutableListOf(CborInteger(4), CborInteger(5), CborInteger(6))), parser.readDataItem())
            assertEquals(28L, parser.streamOffset)

            // A 5-byte document after clear must still fail maxDocumentBytes = 4L with monotonic offset >= 28L
            pipe.clear()
            pipe.write("8401020304".hexToByteArray())
            val ex = assertFailsWith<CborException> { parser.readDataItem() }
            assertNotNull(ex.offset)
            assertTrue(ex.offset >= 28L)

            // CborChannel.clear() also rebases maxDocumentBytes cleanly
            val channel = CborChannel(64, decoderConfig = docCfg)
            channel.write(LongByteBuffer.wrap(ByteArray(16) { 0x02 }))
            channel.clear()
            channel.write(LongByteBuffer.wrap("83070809".hexToByteArray()))
            assertEquals(CborArray(mutableListOf(CborInteger(7), CborInteger(8), CborInteger(9))), channel.read())
            channel.clear()
            channel.write(LongByteBuffer.wrap("8401020304".hexToByteArray()))
            assertFailsWith<CborException> { channel.read() }
        }
    }

    @Test
    fun `big-endian multi-byte integer and tag headers decode accurately across slice detached and pipe paths`() {
        // [ 4660(4660), 305419896(305419896), 1311768467463790320(1311768467463790320) ]
        val wireHex =
            "83" +
                "d91234191234" +
                "da123456781a12345678" +
                "db123456789abcdef01b123456789abcdef0"
        val wire = wireHex.hexToByteArray()

        val decodedSlice = Cbor.decodeFull(wire) as CborArray
        assertEquals(3, decodedSlice.size)
        assertEquals(0x1234uL, decodedSlice[0].tag?.ulongValue)
        assertEquals(0x1234L, (decodedSlice[0] as CborInteger).longValueExact())
        assertEquals(0x12345678uL, decodedSlice[1].tag?.ulongValue)
        assertEquals(0x12345678L, (decodedSlice[1] as CborInteger).longValueExact())
        assertEquals(0x123456789abcdef0uL, decodedSlice[2].tag?.ulongValue)
        assertEquals(0x123456789abcdef0L, (decodedSlice[2] as CborInteger).longValueExact())

        CborParser.fromBytes(wire).use { parser ->
            assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
            for ((expectedTag, expectedVal) in listOf(
                0x1234uL to 0x1234L,
                0x12345678uL to 0x12345678L,
                0x123456789abcdef0uL to 0x123456789abcdef0L,
            )) {
                assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
                assertEquals(expectedTag, parser.tagValue)
                val detached = parser.readCurrentDetachedDataItemBlocking() as CborInteger
                assertEquals(expectedTag, detached.tag?.ulongValue)
                assertEquals(expectedVal, detached.longValueExact())
            }
            assertEquals(CborTokenType.END_ARRAY, parser.nextTokenBlocking())
        }

        runBlocking {
            val pipe = CborBytePipe(64L)
            pipe.write(wire)
            pipe.close()
            val streamed = CborParser(pipe).readDataItemFull() as CborArray
            assertEquals(decodedSlice, streamed)
            assertEquals(wireHex, Cbor.rawBytesOrNull(streamed)?.toHexString())
        }
    }

    @Test
    fun `slice detached reads rebase containers strings and tags in one pass across heap direct and mapped buffers`() {
        val innerMapEntries = linkedMapOf<CborDataItem, CborDataItem>()
        // Include > 8 entries with both CborByteString and CborTextString keys (including colliding 2-char UTF-8 hashes "Aa" and "BB")
        innerMapEntries[CborTextString("Aa")] = CborArray(mutableListOf(CborInteger(10), CborInteger(20)))
        innerMapEntries[CborTextString("BB")] = CborByteString(byteArrayOf(1, 2, 3, 4))
        for (i in 0 until 10) {
            innerMapEntries[CborByteString(byteArrayOf(0x10, i.toByte()))] =
                CborTextString("val-$i")
        }
        val chunkedBytes =
            CborByteString(
                chunked = true,
                chunks = mutableListOf(CborByteString(byteArrayOf(0x0a, 0x0b)), CborByteString(byteArrayOf(0x0c))),
            )
        val chunkedText =
            CborTextString(
                chunked = true,
                chunks = mutableListOf(CborTextString("hel"), CborTextString("lo")),
            )
        val taggedSubtree =
            CborArray(
                mutableListOf(
                    CborMap(innerMapEntries),
                    chunkedBytes,
                    chunkedText,
                ),
                tag = CborTag(258uL),
            )
        val outerDoc =
            CborArray(
                mutableListOf(
                    CborInteger(42, tag = CborTag(1000uL)),
                    CborTextString("standalone-text", tag = CborTag(32uL)),
                    taggedSubtree,
                ),
            )
        val docBytes = Cbor.encodeToByteArray(outerDoc, CborEncoderConfig(definiteLengthsOnly = false))
        val subtreeTotalEncodedBytes = Cbor.encodeToByteArray(taggedSubtree, CborEncoderConfig(definiteLengthsOnly = false)).size
        // Tag 258 header is 3 bytes (0xd9 0x01 0x02), so untagged root body is subtreeTotalEncodedBytes - 3
        val expectedUntaggedBodyBytes = subtreeTotalEncodedBytes - 3

        val paddedHeap = ByteArray(docBytes.size + 128)
        System.arraycopy(docBytes, 0, paddedHeap, 37, docBytes.size)
        val directBacking =
            ByteBuffer.allocateDirect(docBytes.size).apply {
                put(docBytes)
                flip()
            }

        val tempFile = Files.createTempFile("kotlinx-cbor-slice-detach-", ".cbor")
        try {
            Files.write(tempFile, paddedHeap)
            LongByteBuffer.mapReadOnly(tempFile).use { mappedBuf ->
                val parserFactories: List<Pair<String, () -> CborParser>> =
                    listOf(
                        "ByteArray" to { CborParser.fromBytes(paddedHeap, offset = 37, length = docBytes.size) },
                        "OffsetHeapBuffer" to {
                            CborParser.fromBuffer(
                                LongByteBuffer.wrap(paddedHeap).apply {
                                    position(37L)
                                    limit(37L + docBytes.size.toLong())
                                },
                            )
                        },
                        "DirectBuffer" to {
                            CborParser.fromBuffer(MemorySegment.ofBuffer(directBacking).asLongByteBuffer())
                        },
                        "MappedBuffer" to {
                            mappedBuf.buffer.position(37L)
                            mappedBuf.buffer.limit(37L + docBytes.size.toLong())
                            CborParser.fromBuffer(mappedBuf.buffer)
                        },
                    )

                for ((label, openParser) in parserFactories) {
                    for (unmodifiable in listOf(false, true)) {
                        openParser().use { parser ->
                            assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking(), label)

                            // Item 0: tagged scalar retains zero ByteArrays
                            assertEquals(CborTokenType.TAG, parser.nextTokenBlocking(), label)
                            val detachedScalar =
                                if (unmodifiable) {
                                    parser.readCurrentDetachedUnmodifiableDataItemBlocking()
                                } else {
                                    parser.readCurrentDetachedDataItemBlocking()
                                }
                            assertEquals(CborInteger(42, tag = CborTag(1000uL)), detachedScalar, label)
                            assertEquals(0, collectReachableByteArrays(detachedScalar).size, "$label scalar arrays")

                            // Item 1: tagged definite text string retains 1 compact ByteArray (untagged body)
                            assertEquals(CborTokenType.TAG, parser.nextTokenBlocking(), label)
                            val detachedText =
                                (
                                    if (unmodifiable) {
                                        parser.readCurrentDetachedUnmodifiableDataItemBlocking()
                                    } else {
                                        parser.readCurrentDetachedDataItemBlocking()
                                    }
                                ) as CborTextString
                            assertNull(detachedText.cachedBufferOrNull(), "$label text cachedBuffer before read")
                            assertEquals(1, collectReachableByteArrays(detachedText).size, "$label text array count")
                            assertFalse(collectReachableByteArrays(detachedText).any { it === paddedHeap }, label)
                            assertEquals("standalone-text", detachedText.value, label)
                            assertEquals(32uL, detachedText.tag?.ulongValue, label)

                            // Item 2: tagged nested container with > 8 map entries and chunked strings
                            assertEquals(CborTokenType.TAG, parser.nextTokenBlocking(), label)
                            val detachedTree =
                                (
                                    if (unmodifiable) {
                                        parser.readCurrentDetachedUnmodifiableDataItemBlocking()
                                    } else {
                                        parser.readCurrentDetachedDataItemBlocking()
                                    }
                                ) as CborArray

                            assertNull(detachedTree.parentStateOrNull(), "$label detached root cachedParents")
                            val innerMap = detachedTree[0] as CborMap
                            for ((k, v) in innerMap) {
                                if (k is CborByteString) assertNull(k.cachedBufferOrNull(), "$label bstr key cachedBuffer")
                                if (k is CborTextString) assertNull(k.cachedBufferOrNull(), "$label tstr key cachedBuffer")
                                if (v is CborByteString) assertNull(v.cachedBufferOrNull(), "$label bstr val cachedBuffer")
                                if (v is CborTextString) assertNull(v.cachedBufferOrNull(), "$label tstr val cachedBuffer")
                                if (unmodifiable) {
                                    assertNull(k.parentStateOrNull(), "$label unmodifiable map key parentState")
                                    assertNull(v.parentStateOrNull(), "$label unmodifiable map val parentState")
                                }
                            }

                            val retainedArrays = collectReachableByteArrays(detachedTree)
                            assertEquals(1, retainedArrays.size, "$label unmodifiable=$unmodifiable retained ByteArray count")
                            assertFalse(retainedArrays.single() === paddedHeap, "$label must not retain outer array")
                            assertEquals(expectedUntaggedBodyBytes, retainedArrays.single().size, "$label compact body size")
                            assertNoNativeMemorySegments(detachedTree, "$label unmodifiable=$unmodifiable")

                            assertEquals(taggedSubtree, detachedTree, label)
                            assertContentEquals(
                                Cbor.encodeToByteArray(taggedSubtree, CborEncoderConfig(definiteLengthsOnly = false)),
                                Cbor.rawBytesOrNull(detachedTree),
                                "$label raw wire parity",
                            )

                            if (unmodifiable) {
                                assertFailsWith<UnsupportedOperationException> {
                                    innerMap[CborTextString("mut")] = CborInteger(1)
                                }
                            } else {
                                val nestedArr = innerMap[CborTextString("Aa")] as CborArray
                                nestedArr.add(CborInteger(30))
                                assertFalse(detachedTree.hasRawWire, "$label mutable child mutation invalidates root rawWire")
                            }

                            assertEquals(CborTokenType.END_ARRAY, parser.nextTokenBlocking(), label)
                        }
                    }
                }
            }
        } finally {
            Files.deleteIfExists(tempFile)
        }

        // DuplicateMapKeyPolicy.KEEP_ALL rebases shadowed duplicate keys/values idempotently onto 1 ByteArray
        val keepAllCfg = CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL)
        // [ { h'0102': "first", h'0102': "second" } ]
        val keepAllHex = "81a2420102656669727374420102667365636f6e64"
        val keepAllWire = keepAllHex.hexToByteArray()
        CborParser.fromBytes(keepAllWire, config = keepAllCfg).use { parser ->
            assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
            assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
            val detachedMap = parser.readCurrentDetachedDataItemBlocking() as CborMap
            val arrays = collectReachableByteArrays(detachedMap)
            assertEquals(1, arrays.size)
            assertFalse(arrays.single() === keepAllWire)
            assertEquals(keepAllWire.size - 1, arrays.single().size)
            assertFailsWith<CborException> { Cbor.encodeToByteArray(detachedMap) }
            assertEquals(
                "a2420102656669727374420102667365636f6e64",
                Cbor.encodeToByteArray(detachedMap, CborEncoderConfig(allowDuplicateMapKeys = true)).toHexString(),
            )
            assertEquals(
                "a2420102656669727374420102667365636f6e64",
                Cbor.encodeToByteArray(Cbor.lockRawSlice(detachedMap)).toHexString(),
            )
        }

        // Malformed subtree throws CborException at identical stream offset as readCurrentDataItemBlocking
        val truncatedSubtree = "8201830102".hexToByteArray()
        val paddedTrunc = ByteArray(20 + truncatedSubtree.size)
        System.arraycopy(truncatedSubtree, 0, paddedTrunc, 20, truncatedSubtree.size)
        val expectedEx =
            CborParser.fromBytes(paddedTrunc, offset = 20, length = truncatedSubtree.size).use { p ->
                assertEquals(CborTokenType.START_ARRAY, p.nextTokenBlocking())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, p.nextTokenBlocking())
                assertEquals(CborTokenType.START_ARRAY, p.nextTokenBlocking())
                assertFailsWith<CborException> { p.readCurrentDataItemBlocking() }
            }
        val actualEx =
            CborParser.fromBytes(paddedTrunc, offset = 20, length = truncatedSubtree.size).use { p ->
                assertEquals(CborTokenType.START_ARRAY, p.nextTokenBlocking())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, p.nextTokenBlocking())
                assertEquals(CborTokenType.START_ARRAY, p.nextTokenBlocking())
                assertFailsWith<CborException> { p.readCurrentDetachedDataItemBlocking() }
            }
        assertEquals(expectedEx.offset, actualEx.offset)
    }

    @Test
    fun `pipe detached reads compact slabs once across carrySlab boundaries and deep multi-slab trees`(): Unit =
        runBlocking {
            // 1. Subtree with 16 child slices straddling a 64 KiB carrySlab boundary retains 1 ByteArray (not 16)
            val prefixItem = CborByteString(ByteArray(64_500) { (it and 0xff).toByte() })
            val straddlingEntries = linkedMapOf<CborDataItem, CborDataItem>()
            for (i in 0 until 16) {
                straddlingEntries[CborByteString(ByteArray(16) { (i + it).toByte() })] =
                    CborArray(
                        mutableListOf(
                            CborByteString(ByteArray(180) { ((i * 7 + it) and 0xff).toByte() }),
                            CborTextString("item-$i-" + "x".repeat(40)),
                        ),
                    )
            }
            val straddlingMap = CborMap(straddlingEntries, tag = CborTag(259uL))
            val straddlingDoc = Cbor.encodeToByteArray(CborArray(mutableListOf(prefixItem, straddlingMap)))
            val expectedMapBodySize = Cbor.encodeToByteArray(CborMap(straddlingEntries)).size

            for (unmodifiable in listOf(false, true)) {
                coroutineScope {
                    val pipe = CborBytePipe(capacity = 16_384L)
                    val writer =
                        launch {
                            var off = 0
                            while (off < straddlingDoc.size) {
                                val step = minOf(4096, straddlingDoc.size - off)
                                pipe.write(straddlingDoc, off, step)
                                off += step
                            }
                            pipe.close()
                        }
                    CborParser(pipe).use { parser ->
                        assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                        assertEquals(CborTokenType.BYTE_STRING, parser.nextToken())
                        // Non-detached read populates WireSlabPager and leaves ~1 KiB carrySlab tail
                        val prefixRead = parser.readCurrentDataItem()
                        assertEquals(prefixItem, prefixRead)

                        assertEquals(CborTokenType.TAG, parser.nextToken())
                        val detached =
                            (
                                if (unmodifiable) {
                                    parser.readCurrentDetachedUnmodifiableDataItem()
                                } else {
                                    parser.readCurrentDetachedDataItem()
                                }
                            ) as CborMap
                        assertEquals(CborTokenType.END_ARRAY, parser.nextToken())

                        val arrays = collectReachableByteArrays(detached)
                        assertEquals(1, arrays.size, "carrySlab-straddling subtree must retain 1 ByteArray")
                        assertEquals(expectedMapBodySize, arrays.single().size)
                        assertEquals(straddlingMap, detached)
                        for ((k, v) in detached) {
                            if (k is CborByteString) assertNull(k.cachedBufferOrNull())
                            if (unmodifiable) {
                                assertNull(k.parentStateOrNull())
                                assertNull(v.parentStateOrNull())
                            }
                        }
                    }
                    writer.join()
                }
            }

            // 2. Multi-slab > 64 KiB byte-string and text-string map keys retain 1 shared ByteArray with null cachedBuffer
            val bigKeyMapEntries = linkedMapOf<CborDataItem, CborDataItem>()
            val bigBstrKey = CborByteString(ByteArray(68_000) { ((it * 3) and 0xff).toByte() })
            val bigTstrKey = CborTextString("k".repeat(68_000))
            bigKeyMapEntries[bigBstrKey] = CborByteString(byteArrayOf(1, 2, 3))
            bigKeyMapEntries[bigTstrKey] = CborTextString("big-text-key-val")
            for (i in 0 until 9) {
                bigKeyMapEntries[CborTextString("small-$i")] = CborInteger(i)
            }
            val bigKeyMap = CborMap(bigKeyMapEntries)
            val bigKeyWire = Cbor.encodeToByteArray(bigKeyMap)
            coroutineScope {
                val pipe = CborBytePipe(capacity = 16_384L)
                val writer =
                    launch {
                        pipe.write(bigKeyWire)
                        pipe.close()
                    }
                CborParser(pipe).use { parser ->
                    assertEquals(CborTokenType.START_MAP, parser.nextToken())
                    val detached = parser.readCurrentDetachedUnmodifiableDataItem() as CborMap
                    val arrays = collectReachableByteArrays(detached)
                    assertEquals(1, arrays.size, "Multi-slab string keys must share single rebased ByteArray")
                    assertEquals(bigKeyWire.size, arrays.single().size)
                    for ((k, _) in detached) {
                        if (k is CborByteString) assertNull(k.cachedBufferOrNull())
                        if (k is CborTextString) assertNull(k.cachedBufferOrNull())
                    }
                    assertEquals(CborByteString(byteArrayOf(1, 2, 3)), detached[bigBstrKey])
                    assertEquals(CborTextString("big-text-key-val"), detached[bigTstrKey])
                }
                writer.join()
            }

            // 3. 256 KiB depth-64 multi-slab detached pipe read allocates linear O(B) memory and retains 1 ByteArray
            val deepRoot = buildDeepMultiSlabNestedArray(depth = 64, totalPayloadBytes = 262_144)
            val deepWire = Cbor.encodeToByteArray(deepRoot)
            assertTrue(deepWire.size > 262_144)

            // Warmup once
            streamDetachedDeepPipe(deepWire, unmodifiable = true)

            val allocated =
                measureCurrentThreadAllocatedBytes {
                    val detached = streamDetachedDeepPipe(deepWire, unmodifiable = true)
                    val arrays = collectReachableByteArrays(detached)
                    assertEquals(1, arrays.size, "256 KiB depth-64 detached pipe read must retain 1 ByteArray")
                    assertEquals(deepWire.size, arrays.single().size)
                    assertContentEquals(deepWire, Cbor.rawBytesOrNull(detached))
                }
            assertTrue(
                allocated < 3L * 1024L * 1024L,
                "Expected linear O(B) allocation (< 3 MiB) for 256 KiB depth-64 detached pipe read, got $allocated bytes",
            )
        }

    @Test
    fun `Cbor detachRawSlice and detachRawSliceUnmodifiable coalesce multi-slab and off-heap ASTs once in linear memory`(): Unit =
        runBlocking {
            val deepRoot = buildDeepMultiSlabNestedArray(depth = 64, totalPayloadBytes = 262_144)
            val deepWire = Cbor.encodeToByteArray(deepRoot)

            val multiSlabAst =
                coroutineScope {
                    val pipe = CborBytePipe(capacity = 16_384L)
                    val writer =
                        launch {
                            var off = 0
                            while (off < deepWire.size) {
                                val step = minOf(8192, deepWire.size - off)
                                pipe.write(deepWire, off, step)
                                off += step
                            }
                            pipe.close()
                        }
                    val parsed = CborParser(pipe).use { it.readDataItem() as CborArray }
                    writer.join()
                    parsed
                }

            assertTrue(multiSlabAst.rawWireOrNull()!!.javaClass.simpleName == "MultiSlabSlice")
            val childLevel1 = multiSlabAst[1] as CborArray
            assertTrue(childLevel1.rawWireOrNull()!!.javaClass.simpleName == "MultiSlabSlice")

            // Warmup
            Cbor.detachRawSlice(multiSlabAst)
            Cbor.detachRawSliceUnmodifiable(multiSlabAst)

            // Descendant MultiSlabSlice on source AST must NOT have been coalesced!
            assertEquals("MultiSlabSlice", multiSlabAst.rawWireOrNull()!!.javaClass.simpleName)
            assertEquals("MultiSlabSlice", childLevel1.rawWireOrNull()!!.javaClass.simpleName)

            val allocMutable =
                measureCurrentThreadAllocatedBytes {
                    val detached = Cbor.detachRawSlice(multiSlabAst)
                    val arrays = collectReachableByteArrays(detached)
                    assertEquals(1, arrays.size)
                    assertEquals(deepWire.size, arrays.single().size)
                    assertContentEquals(deepWire, Cbor.rawBytesOrNull(detached))
                }
            val allocUnmod =
                measureCurrentThreadAllocatedBytes {
                    val detached = Cbor.detachRawSliceUnmodifiable(multiSlabAst)
                    val arrays = collectReachableByteArrays(detached)
                    assertEquals(1, arrays.size)
                    assertEquals(deepWire.size, arrays.single().size)
                    assertContentEquals(deepWire, Cbor.rawBytesOrNull(detached))
                }
            assertTrue(
                allocMutable < 2L * 1024L * 1024L,
                "Expected < 2 MiB allocated in Cbor.detachRawSlice on 256 KiB depth-64 AST, got $allocMutable bytes",
            )
            assertTrue(
                allocUnmod < 2L * 1024L * 1024L,
                "Expected < 2 MiB allocated in Cbor.detachRawSliceUnmodifiable on 256 KiB depth-64 AST, got $allocUnmod bytes",
            )

            // Direct ByteBuffer AST + small map (<= 8), large map (> 8), KEEP_ALL map, and rawSliceLocked preservation
            val smallMap = CborMap(linkedMapOf(CborTextString("a") to CborByteString(byteArrayOf(1, 2))))
            val largeEntries = linkedMapOf<CborDataItem, CborDataItem>()
            for (i in 0 until 12) {
                largeEntries[CborByteString(byteArrayOf(i.toByte()))] = CborTextString("v$i")
            }
            val mixedDoc = CborArray(mutableListOf(smallMap, CborMap(largeEntries)))
            val mixedBytes = Cbor.encodeToByteArray(mixedDoc)
            val directSegBuf =
                MemorySegment.ofBuffer(
                    ByteBuffer.allocateDirect(mixedBytes.size).apply {
                        put(mixedBytes)
                        flip()
                    },
                ).asLongByteBuffer()
            val directAst = Cbor.decodeFull(directSegBuf) as CborArray
            directAst.rawSliceLocked = true
            val detachedDirect = Cbor.detachRawSliceUnmodifiable(directAst)
            assertTrue(detachedDirect.rawSliceLocked)
            assertNoNativeMemorySegments(detachedDirect, "directAst detached")
            assertEquals(1, collectReachableByteArrays(detachedDirect).size)
            assertEquals(mixedDoc, detachedDirect)
            assertFailsWith<UnsupportedOperationException> {
                (detachedDirect[0] as CborMap)[CborTextString("x")] = CborInteger(1)
            }
            assertFailsWith<UnsupportedOperationException> {
                (detachedDirect[1] as CborMap)[CborTextString("x")] = CborInteger(1)
            }
        }

    private suspend fun streamDetachedDeepPipe(
        wire: ByteArray,
        unmodifiable: Boolean,
    ): CborDataItem =
        coroutineScope {
            val pipe = CborBytePipe(capacity = 16_384L)
            val writer =
                launch {
                    var off = 0
                    while (off < wire.size) {
                        val step = minOf(8192, wire.size - off)
                        pipe.write(wire, off, step)
                        off += step
                    }
                    pipe.close()
                }
            val item =
                CborParser(pipe).use { parser ->
                    assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                    if (unmodifiable) {
                        parser.readCurrentDetachedUnmodifiableDataItem()
                    } else {
                        parser.readCurrentDetachedDataItem()
                    }
                }
            writer.join()
            item
        }

    private fun buildDeepMultiSlabNestedArray(
        depth: Int,
        totalPayloadBytes: Int,
    ): CborArray {
        val perLevelBytes = totalPayloadBytes / depth
        var cur =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborByteString(ByteArray(perLevelBytes) { (it and 0xff).toByte() }),
                ),
            )
        for (d in 1 until depth) {
            cur =
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborByteString(ByteArray(perLevelBytes) { ((d + it) and 0xff).toByte() }),
                        cur,
                    ),
                )
        }
        return cur
    }

    private inline fun measureCurrentThreadAllocatedBytes(block: () -> Unit): Long {
        val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val tid = Thread.currentThread().threadId()
        val before = mx.getThreadAllocatedBytes(tid)
        block()
        val after = mx.getThreadAllocatedBytes(tid)
        return after - before
    }

    private fun collectReachableByteArrays(root: Any): Set<ByteArray> {
        val found = IdentityHashMap<ByteArray, Boolean>()
        val visited = IdentityHashMap<Any, Boolean>()
        val queue = ArrayDeque<Any>()
        visited[root] = true
        queue.addLast(root)

        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (current is ByteArray) {
                found[current] = true
                continue
            }
            if (current is MemorySegment) {
                val base = current.heapBase().orElse(null)
                if (base is ByteArray) {
                    found[base] = true
                }
                continue
            }
            val cls = current.javaClass
            if (cls == String::class.java ||
                cls == BigInteger::class.java ||
                cls.isEnum ||
                cls == Class::class.java ||
                cls == IntArray::class.java ||
                cls == LongArray::class.java ||
                cls == ShortArray::class.java ||
                cls == DoubleArray::class.java ||
                cls == FloatArray::class.java ||
                cls == BooleanArray::class.java ||
                cls == CharArray::class.java
            ) {
                continue
            }
            if (cls.isArray) {
                val len = ReflectArray.getLength(current)
                for (i in 0 until len) {
                    val elem = ReflectArray.get(current, i) ?: continue
                    if (visited.put(elem, true) == null) {
                        queue.addLast(elem)
                    }
                }
                continue
            }
            val pkg = cls.packageName
            if (pkg.startsWith("java.lang.ref") || pkg.startsWith("jdk.internal.ref") || pkg.startsWith("sun.")) {
                continue
            }
            var c: Class<*>? = cls
            while (c != null && c != Any::class.java) {
                val cPkg = c.packageName
                if (!cPkg.startsWith("java.") || cPkg.startsWith("java.util") || cPkg.startsWith("java.nio")) {
                    for (field in c.declaredFields) {
                        if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                        if (!field.trySetAccessible()) continue
                        val child = field.get(current) ?: continue
                        if (visited.put(child, true) == null) {
                            queue.addLast(child)
                        }
                    }
                }
                c = c.superclass
            }
        }
        return found.keys
    }

    private fun assertNoNativeMemorySegments(
        root: Any,
        label: String,
    ) {
        val visited = IdentityHashMap<Any, Boolean>()
        val queue = ArrayDeque<Any>()
        visited[root] = true
        queue.addLast(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (current is MemorySegment) {
                assertFalse(current.isNative, "$label retained native MemorySegment")
                continue
            }
            val cls = current.javaClass
            if (cls.isPrimitive || cls == String::class.java || cls == ByteArray::class.java || cls.isEnum || cls == Class::class.java) {
                continue
            }
            if (cls.isArray) {
                if (!cls.componentType.isPrimitive) {
                    val len = ReflectArray.getLength(current)
                    for (i in 0 until len) {
                        val elem = ReflectArray.get(current, i) ?: continue
                        if (visited.put(elem, true) == null) queue.addLast(elem)
                    }
                }
                continue
            }
            val pkg = cls.packageName
            if (pkg.startsWith("java.lang.ref") || pkg.startsWith("jdk.internal.ref") || pkg.startsWith("sun.")) continue
            var c: Class<*>? = cls
            while (c != null && c != Any::class.java) {
                val cPkg = c.packageName
                if (!cPkg.startsWith("java.") || cPkg.startsWith("java.util") || cPkg.startsWith("java.nio")) {
                    for (field in c.declaredFields) {
                        if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                        if (!field.trySetAccessible()) continue
                        val child = field.get(current) ?: continue
                        if (visited.put(child, true) == null) queue.addLast(child)
                    }
                }
                c = c.superclass
            }
        }
    }

    @Test
    fun `deeply nested map keys with mapOrderValidation share order and canonical spools with bounded memory`() {
        val wire = buildNestedMapWithByteStringKey(999, 1_048_576)
        val config = CborDecoderConfig(mapOrderValidation = CanonicalSortOrder.CORE_DETERMINISTIC)
        val cbor = Cbor.configured(config, CborEncoderConfig.DEFAULT)

        val pipe = CborBytePipe(capacity = 65_536L)
        val writerThread =
            Thread {
                var pos = 0
                while (pos < wire.size) {
                    val step = minOf(8_192, wire.size - pos)
                    pipe.writeBlocking(wire, pos, step)
                    pos += step
                }
                pipe.close()
            }
        writerThread.start()
        try {
            cbor.createParser(pipe, true).use { parser ->
                val root = parser.readDataItemFullBlocking()
                assertTrue(root is CborMap)
                assertEquals(1, root.entries.size)
            }
        } catch (t: Throwable) {
            pipe.abort(t)
            throw t
        } finally {
            writerThread.join()
        }

        val decoded = Cbor.decodeFull(wire, config)
        assertTrue(decoded is CborMap)
        assertEquals(1, decoded.entries.size)

        // Two-entry nested maps (remaining == 2L) retain prev keys across all 500 enclosing frames simultaneously
        // while sharing a single underlying spool buffer for both raw-order and canonical-order modes.
        val twoEntryNested = buildNestedTwoEntryMapWithByteStringKey(500, 1_048_576)
        for (modeConfig in listOf(config, CborDecoderConfig.CORE_DETERMINISTIC)) {
            val modeCbor = Cbor.configured(modeConfig, CborEncoderConfig.DEFAULT)
            val streamPipe = CborBytePipe(capacity = 65_536L)
            val feeder =
                Thread {
                    var pos = 0
                    while (pos < twoEntryNested.size) {
                        val step = minOf(8_192, twoEntryNested.size - pos)
                        streamPipe.writeBlocking(twoEntryNested, pos, step)
                        pos += step
                    }
                    streamPipe.close()
                }
            feeder.start()
            try {
                modeCbor.createParser(streamPipe, true).use { parser ->
                    while (parser.nextTokenBlocking() != null) {
                        // Drain all tokens across 500 active map order validators
                    }
                    assertBoundedSpoolBuffers(parser, maxBytesPerSpool = 4 * 1_048_576)
                }
            } catch (t: Throwable) {
                streamPipe.abort(t)
                throw t
            } finally {
                feeder.join()
            }
        }
    }

    @Test
    fun `nested array map keys validate canonical order in one bottom-up pass`() {
        val config = CborDecoderConfig(mapOrderValidation = CanonicalSortOrder.CORE_DETERMINISTIC)
        val nested = buildNestedMapWithArrayKey(500, 16_384)
        CborParser.fromBytes(nested, config).use { p ->
            assertEquals(CborTokenType.START_MAP, p.nextTokenBlocking())
            p.skipChildrenBlocking()
            assertNull(p.nextTokenBlocking())
        }

        // Verify two-entry nested maps with both wire-canonical and non-canonical (indefinite-length) inner keys
        // validate order in linear time without quadratic re-canonicalization.
        // `true` (0xf5) sorts after both `[h'...']` (0x81) at the innermost map and `{...}` (0xa2) at enclosing maps.
        for (indefiniteInner in listOf(false, true)) {
            val validTwoEntry =
                buildNestedTwoEntryMapWithArrayKey(
                    depth = 500,
                    payloadBytes = 16_384,
                    secondKey = byteArrayOf(0xf5.toByte()),
                    indefiniteInnerBytes = indefiniteInner,
                )
            CborParser.fromBytes(validTwoEntry, config).use { p ->
                assertEquals(CborTokenType.START_MAP, p.nextTokenBlocking())
                p.skipChildrenBlocking()
                assertNull(p.nextTokenBlocking())
                assertBoundedSpoolBuffers(p, maxBytesPerSpool = 131_072)
            }

            // Out-of-order second key (`[]` = 0x80 sorts before `[h'...']` = 0x81) must still fail with non-canonical order error.
            val invalidTwoEntry =
                buildNestedTwoEntryMapWithArrayKey(
                    depth = 500,
                    payloadBytes = 16_384,
                    secondKey = byteArrayOf(0x80.toByte()),
                    indefiniteInnerBytes = indefiniteInner,
                )
            val orderEx =
                assertFailsWith<CborException> {
                    CborParser.fromBytes(invalidTwoEntry, config).use { p ->
                        assertEquals(CborTokenType.START_MAP, p.nextTokenBlocking())
                        p.skipChildrenBlocking()
                    }
                }
            assertTrue(orderEx.message!!.contains("Non-canonical map key order"))
        }
    }

    @Test
    fun `complex key currentName previews are capped at 256 bytes across slices and pipes while preserving duplicate detection`() {
        val nestedTwoEntry = buildNestedTwoEntryMapWithArrayKey(500, 16_384, 0x80.toByte())
        val observedNames = ArrayList<String?>()
        CborParser.fromBytes(nestedTwoEntry, CborDecoderConfig.DEFAULT).use { p ->
            while (p.nextTokenBlocking() != null) {
                val name = p.currentName
                if (name != null) {
                    observedNames.add(name)
                }
            }
        }
        assertTrue(observedNames.isNotEmpty())
        assertTrue(observedNames.all { it == "[]" })

        // Verify pipe streaming across FULL, BOUNDED, and NONE tracking modes:
        // complex key > 256 bytes yields null currentName; complex key <= 256 bytes yields exact formatted preview.
        val largeComplexKey =
            ByteArrayOutputStream().apply {
                write(0x81)
                write(0x59)
                write(0x01)
                write(0x2c) // 300-byte byte string -> total key length 304 > 256
                write(ByteArray(300) { 0x42 })
            }.toByteArray()
        val smallComplexKey = byteArrayOf(0x82.toByte(), 0x01, 0x02) // [1, 2] -> 3 bytes <= 256
        val pipeDoc =
            ByteArrayOutputStream().apply {
                write(0xa2)
                write(largeComplexKey)
                write(0x01)
                write(smallComplexKey)
                write(0x02)
            }.toByteArray()

        for (tracking in listOf(MapKeyTracking.FULL, MapKeyTracking.BOUNDED, MapKeyTracking.NONE)) {
            val cfg = CborDecoderConfig(mapKeyTracking = tracking)
            val cbor = Cbor.configured(cfg, CborEncoderConfig.DEFAULT)
            val pipe = CborBytePipe(capacity = 4_096L)
            pipe.writeBlocking(pipeDoc)
            pipe.close()
            cbor.createParser(pipe, true).use { p ->
                assertEquals(CborTokenType.START_MAP, p.nextTokenBlocking())
                assertEquals(CborTokenType.START_ARRAY, p.nextTokenBlocking()) // largeComplexKey
                p.skipChildrenBlocking()
                assertEquals(CborTokenType.UNSIGNED_INTEGER, p.nextTokenBlocking()) // value 1
                assertNull(p.currentName)

                assertEquals(CborTokenType.START_ARRAY, p.nextTokenBlocking()) // smallComplexKey
                assertNull(p.currentName)
                p.skipChildrenBlocking()
                assertEquals(CborTokenType.UNSIGNED_INTEGER, p.nextTokenBlocking()) // value 2
                assertEquals("[1, 2]", p.currentName)
                assertEquals(CborTokenType.END_MAP, p.nextTokenBlocking())
            }
        }

        // Verify MapKeyTracking.FULL still rejects semantically duplicate > 256-byte complex keys
        // (definite vs indefinite encoding) even though currentName preview is null.
        val indefiniteLargeComplexKey =
            ByteArrayOutputStream().apply {
                write(0x9f) // [_
                write(0x5f) // (_
                write(0x58)
                write(150)
                write(ByteArray(150) { 0x42 })
                write(0x58)
                write(150)
                write(ByteArray(150) { 0x42 })
                write(0xff)
                write(0xff)
            }.toByteArray()
        val dupComplexDoc =
            ByteArrayOutputStream().apply {
                write(0xa2)
                write(largeComplexKey)
                write(0x01)
                write(indefiniteLargeComplexKey)
                write(0x02)
            }.toByteArray()

        val sliceDupEx =
            assertFailsWith<CborException> {
                CborParser.fromBytes(dupComplexDoc, CborDecoderConfig.DEFAULT).use { p ->
                    while (p.nextTokenBlocking() != null) {
                        p.currentName
                    }
                }
            }
        assertTrue(sliceDupEx.message!!.contains("Duplicate map key"))

        val dupPipe = CborBytePipe(capacity = 4_096L)
        dupPipe.writeBlocking(dupComplexDoc)
        dupPipe.close()
        val pipeDupEx =
            assertFailsWith<CborException> {
                Cbor.DEFAULT.createParser(dupPipe, true).use { p ->
                    while (p.nextTokenBlocking() != null) {
                        p.currentName
                    }
                }
            }
        assertTrue(pipeDupEx.message!!.contains("Duplicate map key"))
    }

    @Test
    fun `shared order and canonical spools compact unpinned prefix bytes across multi-key streaming maps`() {
        val entryCount = 48
        val payloadLen = 8_192
        val rawSortedOut = ByteArrayOutputStream()
        rawSortedOut.write(0xb8)
        rawSortedOut.write(entryCount)
        val canonSortedOut = ByteArrayOutputStream()
        canonSortedOut.write(0xb8)
        canonSortedOut.write(entryCount)

        for (i in 0 until entryCount) {
            val payload = ByteArray(payloadLen) { idx -> if (idx == 0) i.toByte() else 0x55 }
            // Definite byte string key for strict raw-order mode
            rawSortedOut.write(0x59)
            rawSortedOut.write((payloadLen ushr 8) and 0xff)
            rawSortedOut.write(payloadLen and 0xff)
            rawSortedOut.write(payload)
            rawSortedOut.write(0x00)

            // Indefinite byte string key (> 64B payload exercises gap table + prefix compaction)
            canonSortedOut.write(0x5f)
            canonSortedOut.write(0x59)
            canonSortedOut.write(0x10)
            canonSortedOut.write(0x00)
            canonSortedOut.write(payload, 0, 4_096)
            canonSortedOut.write(0x59)
            canonSortedOut.write(0x10)
            canonSortedOut.write(0x00)
            canonSortedOut.write(payload, 4_096, 4_096)
            canonSortedOut.write(0xff)
            canonSortedOut.write(0x00)
        }

        val rawBytes = rawSortedOut.toByteArray()
        val rawPipe = CborBytePipe(capacity = 16_384L)
        val rawFeeder =
            Thread {
                var pos = 0
                while (pos < rawBytes.size) {
                    val step = minOf(2_048, rawBytes.size - pos)
                    rawPipe.writeBlocking(rawBytes, pos, step)
                    pos += step
                }
                rawPipe.close()
            }
        rawFeeder.start()
        Cbor.CORE_DETERMINISTIC.createParser(rawPipe, true).use { parser ->
            while (parser.nextTokenBlocking() != null) {
                // Consume all entries (~393 KB of keys)
            }
            assertBoundedSpoolBuffers(parser, maxBytesPerSpool = 65_536)
        }
        rawFeeder.join()

        val canonBytes = canonSortedOut.toByteArray()
        val canonCfg = CborDecoderConfig(mapOrderValidation = CanonicalSortOrder.CORE_DETERMINISTIC)
        val canonPipe = CborBytePipe(capacity = 16_384L)
        val canonFeeder =
            Thread {
                var pos = 0
                while (pos < canonBytes.size) {
                    val step = minOf(2_048, canonBytes.size - pos)
                    canonPipe.writeBlocking(canonBytes, pos, step)
                    pos += step
                }
                canonPipe.close()
            }
        canonFeeder.start()
        Cbor.configured(canonCfg, CborEncoderConfig.DEFAULT).createParser(canonPipe, true).use { parser ->
            while (parser.nextTokenBlocking() != null) {
                // Consume all indefinite-string entries (~393 KB of keys)
            }
            assertBoundedSpoolBuffers(parser, maxBytesPerSpool = 65_536)
        }
        canonFeeder.join()
    }

    @Test
    fun `bottom-up streaming key canonicalizer matches canonical encoding rules across tags bignums floats and indefinite containers`() {
        for (order in listOf(CanonicalSortOrder.CORE_DETERMINISTIC, CanonicalSortOrder.LENGTH_FIRST)) {
            val cfg =
                CborDecoderConfig(
                    mapOrderValidation = order,
                    requireCanonicalNaN = false,
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
                    mapKeyTracking = MapKeyTracking.NONE,
                )

            // Overlong integer `0x18 0x01` canonicalizes to `0x01`, which sorts BEFORE `0x02`.
            val overlongIntValid = byteArrayOf(0xa2.toByte(), 0x18, 0x01, 0x00, 0x02, 0x00)
            val overlongIntInvalid = byteArrayOf(0xa2.toByte(), 0x02, 0x00, 0x18, 0x01, 0x00)
            assertValidAndInvalidAcrossSliceAndPipe(overlongIntValid, overlongIntInvalid, cfg)

            // Clean preferred outer tag wrapping non-canonical inner item (`4(0x18 0x01)` -> `0xc4 0x01`, `4(2(h'0001'))` -> `0xc4 0x01`)
            // sorts before `4(2)` (`0xc4 0x02`).
            val taggedOverlongKey = byteArrayOf(0xc4.toByte(), 0x18, 0x01)
            val taggedBignumKey = byteArrayOf(0xc4.toByte(), 0xc2.toByte(), 0x42, 0x00, 0x01)
            val taggedTwoKey = byteArrayOf(0xc4.toByte(), 0x02)
            assertValidAndInvalidAcrossSliceAndPipe(
                buildTwoKeyMapDoc(taggedOverlongKey, taggedTwoKey),
                buildTwoKeyMapDoc(taggedTwoKey, taggedOverlongKey),
                cfg,
            )
            assertValidAndInvalidAcrossSliceAndPipe(
                buildTwoKeyMapDoc(taggedBignumKey, taggedTwoKey),
                buildTwoKeyMapDoc(taggedTwoKey, taggedBignumKey),
                cfg,
            )

            // Tag 2 bignum with leading zeros `2(h'000001')` canonicalizes to integer `1` (`0x01`), sorting before `2` (`0x02`).
            val bignumDemoteValid =
                byteArrayOf(0xa2.toByte(), 0xc2.toByte(), 0x43, 0x00, 0x00, 0x01, 0x00, 0x02, 0x00)
            val bignumDemoteInvalid =
                byteArrayOf(0xa2.toByte(), 0x02, 0x00, 0xc2.toByte(), 0x43, 0x00, 0x00, 0x01, 0x00)
            assertValidAndInvalidAcrossSliceAndPipe(bignumDemoteValid, bignumDemoteInvalid, cfg)

            // Tag 2 large bignum (> 64 bytes with leading zeros and indefinite chunks) vs larger bignum
            val mag70A = ByteArray(70).also { it[0] = 0x01 }
            val mag70B =
                ByteArray(70).also {
                    it[0] = 0x01
                    it[69] = 0x01
                }
            val largeBignumKeyA =
                ByteArrayOutputStream().apply {
                    write(0xc2)
                    write(0x5f)
                    write(0x42)
                    write(0x00)
                    write(0x00) // leading zeros stripped
                    write(0x58)
                    write(70)
                    write(mag70A)
                    write(0xff)
                }.toByteArray()
            val largeBignumKeyB =
                ByteArrayOutputStream().apply {
                    write(0xc2)
                    write(0x58)
                    write(70)
                    write(mag70B)
                }.toByteArray()
            val largeBignumValid = buildTwoKeyMapDoc(largeBignumKeyA, largeBignumKeyB)
            val largeBignumInvalid = buildTwoKeyMapDoc(largeBignumKeyB, largeBignumKeyA)
            assertValidAndInvalidAcrossSliceAndPipe(largeBignumValid, largeBignumInvalid, cfg)

            // Float64 -0.0 (`0xfb 8000000000000000`) canonicalizes to `0xf9 0000`, sorting before float16 `1.0` (`0xf9 3c00`).
            val negZeroKey =
                byteArrayOf(
                    0xfb.toByte(),
                    0x80.toByte(),
                    0x00,
                    0x00,
                    0x00,
                    0x00,
                    0x00,
                    0x00,
                    0x00,
                )
            val oneHalfFloatKey = byteArrayOf(0xf9.toByte(), 0x3c, 0x00)
            assertValidAndInvalidAcrossSliceAndPipe(
                buildTwoKeyMapDoc(negZeroKey, oneHalfFloatKey),
                buildTwoKeyMapDoc(oneHalfFloatKey, negZeroKey),
                cfg,
            )

            // Non-canonical float64 NaN (`0xfb 7ff8000000000001`) canonicalizes to `0xf9 7e00`, sorting after `0xf9 7c00` (+Inf).
            val posInfHalf = byteArrayOf(0xf9.toByte(), 0x7c, 0x00)
            val nonCanonNan64 =
                byteArrayOf(
                    0xfb.toByte(),
                    0x7f,
                    0xf8.toByte(),
                    0x00,
                    0x00,
                    0x00,
                    0x00,
                    0x00,
                    0x01,
                )
            assertValidAndInvalidAcrossSliceAndPipe(
                buildTwoKeyMapDoc(posInfHalf, nonCanonNan64),
                buildTwoKeyMapDoc(nonCanonNan64, posInfHalf),
                cfg,
            )

            // Indefinite map inside key with > 64-byte payload vs definite map
            val bigValA = ByteArray(80) { 0x61 }
            val bigValB = ByteArray(80) { 0x62 }
            val indefMapKeyA =
                ByteArrayOutputStream().apply {
                    write(0xbf) // {_
                    write(0x01)
                    write(0x78)
                    write(80)
                    write(bigValA)
                    write(0xff)
                }.toByteArray()
            val defMapKeyB =
                ByteArrayOutputStream().apply {
                    write(0xa1)
                    write(0x01)
                    write(0x78)
                    write(80)
                    write(bigValB)
                }.toByteArray()
            assertValidAndInvalidAcrossSliceAndPipe(
                buildTwoKeyMapDoc(indefMapKeyA, defMapKeyB),
                buildTwoKeyMapDoc(defMapKeyB, indefMapKeyA),
                cfg,
            )
        }
    }

    private fun buildTwoKeyMapDoc(
        key1: ByteArray,
        key2: ByteArray,
    ): ByteArray =
        ByteArrayOutputStream(1 + key1.size + key2.size + 2).apply {
            write(0xa2)
            write(key1)
            write(0x01)
            write(key2)
            write(0x02)
        }.toByteArray()

    private fun assertValidAndInvalidAcrossSliceAndPipe(
        validDoc: ByteArray,
        invalidDoc: ByteArray,
        config: CborDecoderConfig,
    ) {
        CborParser.fromBytes(validDoc, config).use { p ->
            while (p.nextTokenBlocking() != null) {
                // Valid order
            }
        }
        val sliceEx =
            assertFailsWith<CborException> {
                CborParser.fromBytes(invalidDoc, config).use { p ->
                    while (p.nextTokenBlocking() != null) {
                        // Must fail
                    }
                }
            }
        assertTrue(sliceEx.message!!.contains("Non-canonical map key order"))

        val cbor = Cbor.configured(config, CborEncoderConfig.DEFAULT)
        val validPipe = CborBytePipe(capacity = 1_024L)
        var pos = 0
        while (pos < validDoc.size) {
            val step = minOf(7, validDoc.size - pos)
            validPipe.writeBlocking(validDoc, pos, step)
            pos += step
        }
        validPipe.close()
        cbor.createParser(validPipe, true).use { p ->
            while (p.nextTokenBlocking() != null) {
                // Valid order over chunked pipe
            }
        }

        val invalidPipe = CborBytePipe(capacity = 1_024L)
        pos = 0
        while (pos < invalidDoc.size) {
            val step = minOf(7, invalidDoc.size - pos)
            invalidPipe.writeBlocking(invalidDoc, pos, step)
            pos += step
        }
        invalidPipe.close()
        val pipeEx =
            assertFailsWith<CborException> {
                cbor.createParser(invalidPipe, true).use { p ->
                    while (p.nextTokenBlocking() != null) {
                        // Must fail over chunked pipe
                    }
                }
            }
        assertTrue(pipeEx.message!!.contains("Non-canonical map key order"))
    }

    private fun buildNestedMapWithByteStringKey(
        depth: Int,
        byteLen: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream(depth * 2 + byteLen + 16)
        repeat(depth) {
            out.write(0xa1)
        }
        writeByteStringHeader(out, byteLen)
        out.write(ByteArray(byteLen))
        repeat(depth) {
            out.write(0x00)
        }
        return out.toByteArray()
    }

    private fun buildNestedTwoEntryMapWithByteStringKey(
        depth: Int,
        byteLen: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream(depth * 4 + byteLen + 16)
        repeat(depth) {
            out.write(0xa2)
        }
        writeByteStringHeader(out, byteLen)
        out.write(ByteArray(byteLen))
        repeat(depth) {
            out.write(0x00) // first entry value
            out.write(0xf5) // second key: true (0xf5 > 0xa2 and 0xf5 > 0x5a in CORE_DETERMINISTIC)
            out.write(0x00) // second entry value
        }
        return out.toByteArray()
    }

    private fun buildNestedMapWithArrayKey(
        depth: Int,
        payloadBytes: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream(depth * 2 + payloadBytes + 16)
        repeat(depth) {
            out.write(0xa1)
        }
        out.write(0x81)
        writeByteStringHeader(out, payloadBytes)
        out.write(ByteArray(payloadBytes))
        repeat(depth) {
            out.write(0x00)
        }
        return out.toByteArray()
    }

    private fun buildNestedTwoEntryMapWithArrayKey(
        depth: Int,
        payloadBytes: Int,
        secondKey: Byte,
    ): ByteArray =
        buildNestedTwoEntryMapWithArrayKey(
            depth = depth,
            payloadBytes = payloadBytes,
            secondKey = byteArrayOf(secondKey),
            indefiniteInnerBytes = false,
        )

    private fun buildNestedTwoEntryMapWithArrayKey(
        depth: Int,
        payloadBytes: Int,
        secondKey: ByteArray,
        indefiniteInnerBytes: Boolean,
    ): ByteArray {
        val out = ByteArrayOutputStream(depth * (2 + secondKey.size + 2) + payloadBytes + 32)
        repeat(depth) {
            out.write(0xa2)
        }
        if (indefiniteInnerBytes) {
            out.write(0x9f) // [_
            out.write(0x5f) // (_
            val half = payloadBytes / 2
            writeByteStringHeader(out, half)
            out.write(ByteArray(half))
            writeByteStringHeader(out, payloadBytes - half)
            out.write(ByteArray(payloadBytes - half))
            out.write(0xff)
            out.write(0xff)
        } else {
            out.write(0x81)
            writeByteStringHeader(out, payloadBytes)
            out.write(ByteArray(payloadBytes))
        }
        repeat(depth) {
            out.write(0x00) // first entry value
            out.write(secondKey)
            out.write(0x00) // second entry value
        }
        return out.toByteArray()
    }

    private fun writeByteStringHeader(
        out: ByteArrayOutputStream,
        len: Int,
    ) {
        when {
            len < 24 -> out.write(0x40 or len)
            len <= 0xff -> {
                out.write(0x58)
                out.write(len)
            }
            len <= 0xffff -> {
                out.write(0x59)
                out.write((len ushr 8) and 0xff)
                out.write(len and 0xff)
            }
            else -> {
                out.write(0x5a)
                out.write((len ushr 24) and 0xff)
                out.write((len ushr 16) and 0xff)
                out.write((len ushr 8) and 0xff)
                out.write(len and 0xff)
            }
        }
    }

    @Test
    fun `open container materialization enforces FULL and BOUNDED map validation updates CborReadContext and guards boundaries`() {
        val configs =
            listOf(
                CborDecoderConfig(
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                    mapKeyTracking = MapKeyTracking.FULL,
                ),
                CborDecoderConfig(
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                    mapKeyTracking = MapKeyTracking.BOUNDED,
                    maxTrackedMapKeys = 64,
                ),
            )

        // 1. Duplicate keys inside open definite and indefinite maps must throw CborException across slice, pipe, and CborChannel.parser()
        val duplicateMapVectors =
            listOf(
                // Definite map with duplicate fast-path uint keys: {1: 10, 1: 20}
                "a2010a0114".hexToByteArray(),
                // Indefinite map with duplicate nint keys: {_ -5: 1, -5: 2}
                "bf24012402ff".hexToByteArray(),
                // Definite map with duplicate float 0.0 and -0.0 keys: {0.0_half: 1, -0.0_half: 2}
                "a2f9000001f9800002".hexToByteArray(),
                // Definite map with duplicate single-tagged scalar keys: {1(100): 1, 1(100): 2}
                "a2c1186401c1186402".hexToByteArray(),
                // Definite map with duplicate text keys and fast-path scalar values: {"k": 1, "k": 2}
                "a2616b01616b02".hexToByteArray(),
                // Definite map with duplicate container keys and fast-path scalar values: {[1, 2]: 10, [1, 2]: 20}
                "a28201020a82010214".hexToByteArray(),
            )

        for (cfg in configs) {
            for (wire in duplicateMapVectors) {
                // Slice (blocking)
                CborParser.fromBytes(wire, cfg).use { parser ->
                    assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                    assertNotNull(parser.readDataItemBlocking()) // key 0
                    assertNotNull(parser.readDataItemBlocking()) // val 0
                    assertNotNull(parser.readDataItemOrNullBlocking()) // key 1
                    val dupEx = assertFailsWith<CborException> { parser.readDataItemBlocking() } // val 1
                    assertTrue(dupEx.message!!.contains("Duplicate map key"), "Unexpected message: ${dupEx.message}")
                    assertEquals(1, parser.nestingDepth)
                    assertEquals(CborTokenType.END_MAP, parser.nextTokenBlocking())
                    assertNull(parser.readDataItemOrNullBlocking())
                }

                // Pipe (single-window fast path & small chunked) + CborChannel.parser()
                runBlocking {
                    for (pipeCap in listOf(256L, 16L)) {
                        val pipe = CborBytePipe(pipeCap)
                        val writer =
                            launch {
                                var off = 0
                                val step = if (pipeCap == 256L) wire.size else 3
                                while (off < wire.size) {
                                    val len = minOf(step, wire.size - off)
                                    pipe.write(wire, off, len)
                                    off += len
                                }
                                pipe.close()
                            }
                        CborParser(pipe, cfg).use { parser ->
                            assertEquals(CborTokenType.START_MAP, parser.nextToken())
                            assertNotNull(parser.readDataItem())
                            assertNotNull(parser.readDataItem())
                            assertNotNull(parser.readDataItemOrNull())
                            val dupEx = assertFailsWith<CborException> { parser.readDataItem() }
                            assertTrue(dupEx.message!!.contains("Duplicate map key"), "Unexpected message: ${dupEx.message}")
                            assertEquals(1, parser.nestingDepth)
                            assertEquals(CborTokenType.END_MAP, parser.nextToken())
                            assertNull(parser.readDataItemOrNull())
                        }
                        writer.join()
                    }

                    val ch = CborChannel(256L, decoderConfig = cfg)
                    ch.write(LongByteBuffer.wrap(wire))
                    ch.close()
                    val chParser = ch.parser()
                    assertEquals(CborTokenType.START_MAP, chParser.nextToken())
                    assertNotNull(chParser.readDataItem())
                    assertNotNull(chParser.readDataItem())
                    assertNotNull(chParser.readDataItem())
                    val chEx = assertFailsWith<CborException> { chParser.readDataItemOrNull() }
                    assertTrue(chEx.message!!.contains("Duplicate map key"), "Unexpected message: ${chEx.message}")
                    assertEquals(CborTokenType.END_MAP, chParser.nextToken())
                    assertNull(chParser.readDataItemOrNull())
                }
            }
        }

        // 2. Distinct map mixing text/complex keys, container values, and fast-path scalar keys clears curKeyKind cleanly
        // {"alpha": [1, 2], 42: [3, 4], -7: {"inner": 9}, 1(100): [5], [8, 9]: 11}
        val distinctMixedWire =
            CborGenerator.toByteArray {
                writeStartMapBlocking(5)
                writeTextStringBlocking("alpha")
                writeStartArrayBlocking(2)
                writeIntBlocking(1)
                writeIntBlocking(2)
                writeEndArrayBlocking()

                writeIntBlocking(42)
                writeStartArrayBlocking(2)
                writeIntBlocking(3)
                writeIntBlocking(4)
                writeEndArrayBlocking()

                writeIntBlocking(-7)
                writeStartMapBlocking(1)
                writeTextStringBlocking("inner")
                writeIntBlocking(9)
                writeEndMapBlocking()

                writeTagBlocking(1L)
                writeIntBlocking(100)
                writeStartArrayBlocking(1)
                writeIntBlocking(5)
                writeEndArrayBlocking()

                writeStartArrayBlocking(2)
                writeIntBlocking(8)
                writeIntBlocking(9)
                writeEndArrayBlocking()
                writeIntBlocking(11)
                writeEndMapBlocking()
            }

        suspend fun verifyDistinctAndContextOnParser(
            nextTok: suspend () -> CborTokenType?,
            readItem: suspend () -> CborDataItem,
            readItemOrNull: suspend () -> CborDataItem?,
            parser: CborParser,
        ) {
            assertEquals(CborTokenType.START_MAP, nextTok())
            assertEquals(5L, parser.readContext.expectedLength)
            assertTrue(parser.readContext.expectingFieldName)

            // Entry 0: "alpha" -> [1, 2]
            assertEquals(CborTextString("alpha"), readItem())
            assertTrue(parser.readContext.expectingValue)
            assertFalse(parser.readContext.hasCurrentFieldId)
            assertNull(parser.readContext.currentFieldId)
            assertEquals("alpha", parser.readContext.currentName)
            assertEquals("alpha", parser.currentName)
            assertEquals("$.alpha", parser.containerPath())
            assertEquals(CborArray(mutableListOf(CborInteger(1), CborInteger(2))), readItem())

            // Entry 1: 42 -> [3, 4] (scalar key after text key + container value must clear curKeyKind and set fieldId)
            assertEquals(CborInteger(42), readItem())
            assertTrue(parser.readContext.expectingValue)
            assertTrue(parser.readContext.hasCurrentFieldId)
            assertEquals(42L, parser.readContext.currentFieldId)
            assertEquals("42", parser.readContext.currentName)
            assertEquals("42", parser.currentName)
            assertEquals("$[42]", parser.containerPath())
            assertEquals(CborArray(mutableListOf(CborInteger(3), CborInteger(4))), readItem())

            // Entry 2: -7 -> {"inner": 9}
            assertEquals(CborInteger(-7), readItem())
            assertTrue(parser.readContext.hasCurrentFieldId)
            assertEquals(-7L, parser.readContext.currentFieldId)
            assertEquals("-7", parser.readContext.currentName)
            assertEquals("$[-7]", parser.containerPath())
            val innerMap = readItem() as CborMap
            assertEquals(CborInteger(9), innerMap[CborTextString("inner")])

            // Entry 3: 1(100) -> [5]
            assertEquals(CborInteger(100L, CborTag(1uL)), readItem())
            assertFalse(parser.readContext.hasCurrentFieldId)
            assertEquals("1(100)", parser.readContext.currentName)
            assertEquals("$[1(100)]", parser.containerPath())
            assertEquals(CborArray(mutableListOf(CborInteger(5))), readItem())

            // Entry 4: [8, 9] -> 11
            assertEquals(CborArray(mutableListOf(CborInteger(8), CborInteger(9))), readItem())
            assertFalse(parser.readContext.hasCurrentFieldId)
            assertEquals("[8, 9]", parser.readContext.currentName)
            assertEquals("$[[8, 9]]", parser.containerPath())
            assertEquals(CborInteger(11), readItem())

            // Definite map is now exhausted (remaining == 0): readDataItem / readDataItemOrNull must throw without popping
            assertEquals(0L, parser.readContext.remainingExpectedLength)
            assertFailsWith<CborException> { readItem() }
            assertFailsWith<CborException> { readItemOrNull() }
            assertEquals(1, parser.nestingDepth)

            assertEquals(CborTokenType.END_MAP, nextTok())
            assertEquals(0, parser.nestingDepth)
            assertNull(readItemOrNull())
            assertFailsWith<CborException> { readItem() }
        }

        for (cfg in configs) {
            runBlocking {
                CborParser.fromBytes(distinctMixedWire, cfg).use { p ->
                    verifyDistinctAndContextOnParser(
                        nextTok = { p.nextTokenBlocking() },
                        readItem = { p.readDataItemBlocking() },
                        readItemOrNull = { p.readDataItemOrNullBlocking() },
                        parser = p,
                    )
                }
                for (pipeCap in listOf(256L, 16L)) {
                    val pipe = CborBytePipe(pipeCap)
                    val writer =
                        launch {
                            var off = 0
                            val step = if (pipeCap == 256L) distinctMixedWire.size else 5
                            while (off < distinctMixedWire.size) {
                                val len = minOf(step, distinctMixedWire.size - off)
                                pipe.write(distinctMixedWire, off, len)
                                off += len
                            }
                            pipe.close()
                        }
                    CborParser(pipe, cfg).use { p ->
                        verifyDistinctAndContextOnParser(
                            nextTok = { p.nextToken() },
                            readItem = { p.readDataItem() },
                            readItemOrNull = { p.readDataItemOrNull() },
                            parser = p,
                        )
                    }
                    writer.join()
                }

                val ch = CborChannel(256L, decoderConfig = cfg)
                ch.write(LongByteBuffer.wrap(distinctMixedWire))
                ch.close()
                val cp = ch.parser()
                verifyDistinctAndContextOnParser(
                    nextTok = { cp.nextToken() },
                    readItem = { cp.readDataItemBlocking() },
                    readItemOrNull = { cp.readDataItemOrNullBlocking() },
                    parser = cp,
                )
            }
        }

        // 3a. Nested open maps under FULL and BOUNDED: outer scalar keys tracked in parent FrameState while inner
        // materialized subtrees use TreeFrame duplicate checks (with suppressMapKeyStateForTreeBuild = true).
        val nestedDupWire =
            (
                "a3" +
                    "01" + "a261610a616214" + // 1: {"a": 10, "b": 20} (valid inner map)
                    "01" + "a16163181e" + // 1: {"c": 30} (duplicate outer scalar key 1!)
                    "02" + "a2617801617802" // 2: {"x": 1, "x": 2} (duplicate inner key "x" via TreeFrame!)
            ).hexToByteArray()

        suspend fun verifyNestedDup(
            nextTok: suspend () -> CborTokenType?,
            readItem: suspend () -> CborDataItem,
            readItemOrNull: suspend () -> CborDataItem?,
            parser: CborParser,
        ) {
            assertEquals(CborTokenType.START_MAP, nextTok())
            assertEquals(CborInteger(1), readItem())
            assertEquals(1L, parser.readContext.currentFieldId)
            assertEquals(2, (readItem() as CborMap).size)

            // Second outer entry has duplicate scalar key 1; rejected when its inner map value completes!
            assertEquals(CborInteger(1), readItem())
            val outerDupEx = assertFailsWith<CborException> { readItem() }
            assertTrue(outerDupEx.message!!.contains("Duplicate map key"), "Unexpected: ${outerDupEx.message}")
            assertEquals(1, parser.nestingDepth)

            // Third outer entry has distinct outer key 2, but inner map {"x": 1, "x": 2} fails TreeFrame check!
            assertEquals(CborInteger(2), readItem())
            assertEquals(2L, parser.readContext.currentFieldId)
            val innerDupEx = assertFailsWith<CborException> { readItem() }
            assertTrue(innerDupEx.message!!.contains("Duplicate map key"), "Unexpected: ${innerDupEx.message}")
            assertEquals(1, parser.nestingDepth)

            assertEquals(CborTokenType.END_MAP, nextTok())
            assertNull(readItemOrNull())
        }

        for (cfg in configs) {
            runBlocking {
                CborParser.fromBytes(nestedDupWire, cfg).use { p ->
                    verifyNestedDup(
                        nextTok = { p.nextTokenBlocking() },
                        readItem = { p.readDataItemBlocking() },
                        readItemOrNull = { p.readDataItemOrNullBlocking() },
                        parser = p,
                    )
                }
                val pipe = CborBytePipe(256L)
                pipe.write(nestedDupWire)
                pipe.close()
                CborParser(pipe, cfg).use { p ->
                    verifyNestedDup(
                        nextTok = { p.nextToken() },
                        readItem = { p.readDataItem() },
                        readItemOrNull = { p.readDataItemOrNull() },
                        parser = p,
                    )
                }
                val ch = CborChannel(256L, decoderConfig = cfg)
                ch.write(LongByteBuffer.wrap(nestedDupWire))
                ch.close()
                val cp = ch.parser()
                verifyNestedDup(
                    nextTok = { cp.nextToken() },
                    readItem = { cp.readDataItemBlocking() },
                    readItemOrNull = { cp.readDataItemOrNullBlocking() },
                    parser = cp,
                )
            }
        }

        // 3b. Nested open maps under CORE_DETERMINISTIC and LENGTH_FIRST_CANONICAL validate canonical ordering across
        // both outer fast-path scalar keys and inner materialized maps.
        val nestedOrderWire =
            (
                "a3" +
                    "01" + "a261610a616214" + // 1: {"a": 10, "b": 20}
                    "03" + "a16163181e" + // 3: {"c": 30}
                    "02" + "00" // 2: 0 (outer non-canonical key order: 2 < 3)
            ).hexToByteArray()
        for (cfg in listOf(CborDecoderConfig.CORE_DETERMINISTIC, CborDecoderConfig.LENGTH_FIRST_CANONICAL)) {
            runBlocking {
                val ch = CborChannel(256L, decoderConfig = cfg)
                ch.write(LongByteBuffer.wrap(nestedOrderWire))
                ch.close()
                val p = ch.parser()
                assertEquals(CborTokenType.START_MAP, p.nextToken())

                assertEquals(CborInteger(1), p.readDataItem())
                assertEquals(1L, p.readContext.currentFieldId)
                assertEquals(2, (p.readDataItem() as CborMap).size)

                assertEquals(CborInteger(3), p.readDataItem())
                assertEquals(3L, p.readContext.currentFieldId)
                assertEquals(1, (p.readDataItem() as CborMap).size)

                val outerOrderEx = assertFailsWith<CborException> { p.readDataItem() }
                assertTrue(outerOrderEx.message!!.contains("Non-canonical map key order"), "Unexpected: ${outerOrderEx.message}")
                assertEquals(CborInteger(0), p.readDataItem())
                assertEquals(CborTokenType.END_MAP, p.nextToken())
                assertNull(p.readDataItemOrNull())
            }
        }

        // 4. Definite sibling boundary & indefinite 0xff break preservation + clean subsequent readCurrentDataItem()
        // Stream: [[99], 42] followed by [_ 7 ] followed by {_ "k": 8 } followed by [1, 2]
        val boundaryWire = ("82811863182a" + "9f07ff" + "bf616b08ff" + "820102").hexToByteArray()
        for (useChannel in listOf(false, true)) {
            runBlocking {
                val parser =
                    if (useChannel) {
                        CborChannel(256L).also {
                            it.write(LongByteBuffer.wrap(boundaryWire))
                            it.close()
                        }.parser()
                    } else {
                        CborParser.fromBytes(boundaryWire)
                    }
                parser.use { p ->
                    // Definite [[99], 42]
                    assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                    assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                    assertEquals(CborInteger(99), p.readDataItem())
                    // Inner definite array exhausted: must NOT pop or consume outer sibling 42!
                    assertFailsWith<CborException> { p.readDataItem() }
                    assertFailsWith<CborException> { p.readDataItemOrNull() }
                    assertEquals(2, p.nestingDepth)
                    assertEquals(CborTokenType.END_ARRAY, p.nextToken())
                    assertEquals(1, p.nestingDepth)
                    assertEquals(CborInteger(42), p.readDataItem())
                    assertFailsWith<CborException> { p.readDataItemOrNull() }
                    assertEquals(1, p.nestingDepth)
                    assertEquals(CborTokenType.END_ARRAY, p.nextToken())
                    assertEquals(0, p.nestingDepth)

                    // Indefinite [_ 7 ]
                    assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                    assertEquals(CborInteger(7), p.readDataItem())
                    val indefArrEx = assertFailsWith<CborException> { p.readDataItemOrNull() }
                    assertEquals(0xff, indefArrEx.offendingByte)
                    assertEquals(1, p.nestingDepth)
                    assertFailsWith<CborException> { p.readDataItem() }
                    assertEquals(1, p.nestingDepth)
                    assertEquals(CborTokenType.END_ARRAY, p.nextToken())
                    assertEquals(0, p.nestingDepth)

                    // Indefinite {_ "k": 8 }
                    assertEquals(CborTokenType.START_MAP, p.nextToken())
                    assertEquals(CborTextString("k"), p.readDataItem())
                    assertEquals(CborInteger(8), p.readDataItem())
                    val indefMapEx = assertFailsWith<CborException> { p.readDataItem() }
                    assertEquals(0xff, indefMapEx.offendingByte)
                    assertEquals(1, p.nestingDepth)
                    assertEquals(CborTokenType.END_MAP, p.nextToken())
                    assertEquals(0, p.nestingDepth)

                    // Subsequent readCurrentDataItem() on [1, 2] verifies treeFramePool was never corrupted
                    assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                    assertEquals(CborArray(mutableListOf(CborInteger(1), CborInteger(2))), p.readCurrentDataItem())
                    assertNull(p.readDataItemOrNull())
                }
            }
        }
    }

    @Test
    fun `pipe FULL tracking rejects duplicate multi-tagged and tagged-container keys across refills`(): Unit =
        runBlocking {
            val fullConfig = CborDecoderConfig(mapKeyTracking = MapKeyTracking.FULL)
            val padShort = CborByteString(ByteArray(40) { (it and 0xff).toByte() })
            val padLong = CborByteString(ByteArray(320) { ((it * 7) and 0xff).toByte() })

            val multiTaggedScalar = CborInteger(1, CborTag(200uL, CborTag(100uL)))
            val taggedArray =
                CborArray(
                    mutableListOf(CborInteger(1), CborInteger(2)),
                    CborTag(100uL),
                )
            val taggedMap =
                CborMap(
                    linkedMapOf(CborInteger(1) to CborInteger(2)),
                    CborTag(100uL),
                )
            val longMultiTaggedContainer =
                CborArray(
                    mutableListOf(CborByteString(ByteArray(300) { ((it * 3) and 0xff).toByte() })),
                    CborTag(200uL, CborTag(100uL)),
                )

            fun encodeDupMap(
                key: CborDataItem,
                firstVal: CborDataItem,
                secondVal: CborDataItem,
            ): ByteArray {
                val out = ByteArrayOutputStream()
                out.write(0xa2) // map(2)
                out.write(Cbor.encodeToByteArray(key))
                out.write(Cbor.encodeToByteArray(firstVal))
                out.write(Cbor.encodeToByteArray(key))
                out.write(Cbor.encodeToByteArray(secondVal))
                return out.toByteArray()
            }

            val cases =
                listOf(
                    "multi-tagged scalar (short refill)" to encodeDupMap(multiTaggedScalar, padShort, CborInteger(2)),
                    "multi-tagged scalar (long refill)" to encodeDupMap(multiTaggedScalar, padLong, CborInteger(2)),
                    "tagged array (short refill)" to encodeDupMap(taggedArray, padShort, CborInteger(2)),
                    "tagged array (long refill)" to encodeDupMap(taggedArray, padLong, CborInteger(2)),
                    "tagged map (long refill)" to encodeDupMap(taggedMap, padLong, CborInteger(2)),
                    "long >256B multi-tagged container" to encodeDupMap(longMultiTaggedContainer, padLong, CborInteger(2)),
                )

            for ((label, wire) in cases) {
                for (pipeCap in listOf(32L, 64L, 128L)) {
                    for (chunkSize in listOf(13, 29, 64)) {
                        // 1. nextToken loop
                        assertFailsWith<CborException>("Expected nextToken rejection for $label (cap=$pipeCap, chunk=$chunkSize)") {
                            coroutineScope {
                                val pipe = CborBytePipe(capacity = pipeCap)
                                val writer =
                                    launch {
                                        try {
                                            var off = 0
                                            while (off < wire.size) {
                                                val step = minOf(chunkSize, wire.size - off)
                                                pipe.write(wire, off, step)
                                                off += step
                                            }
                                            pipe.close()
                                        } catch (_: Throwable) {
                                            pipe.close()
                                        }
                                    }
                                try {
                                    CborParser(pipe, fullConfig).use { parser ->
                                        while (parser.nextToken() != null) {
                                            // drain
                                        }
                                    }
                                } finally {
                                    pipe.close()
                                    writer.cancel()
                                    writer.join()
                                }
                            }
                        }

                        // 2. skipChildren inside open map
                        assertFailsWith<CborException>("Expected skipChildren rejection for $label (cap=$pipeCap, chunk=$chunkSize)") {
                            coroutineScope {
                                val pipe = CborBytePipe(capacity = pipeCap)
                                val writer =
                                    launch {
                                        try {
                                            var off = 0
                                            while (off < wire.size) {
                                                val step = minOf(chunkSize, wire.size - off)
                                                pipe.write(wire, off, step)
                                                off += step
                                            }
                                            pipe.close()
                                        } catch (_: Throwable) {
                                            pipe.close()
                                        }
                                    }
                                try {
                                    CborParser(pipe, fullConfig).use { parser ->
                                        assertEquals(CborTokenType.START_MAP, parser.nextToken())
                                        parser.skipChildren()
                                    }
                                } finally {
                                    pipe.close()
                                    writer.cancel()
                                    writer.join()
                                }
                            }
                        }

                        // 3. readDataItem inside open map
                        assertFailsWith<CborException>("Expected open-map readDataItem rejection for $label (cap=$pipeCap, chunk=$chunkSize)") {
                            coroutineScope {
                                val pipe = CborBytePipe(capacity = pipeCap)
                                val writer =
                                    launch {
                                        try {
                                            var off = 0
                                            while (off < wire.size) {
                                                val step = minOf(chunkSize, wire.size - off)
                                                pipe.write(wire, off, step)
                                                off += step
                                            }
                                            pipe.close()
                                        } catch (_: Throwable) {
                                            pipe.close()
                                        }
                                    }
                                try {
                                    CborParser(pipe, fullConfig).use { parser ->
                                        assertEquals(CborTokenType.START_MAP, parser.nextToken())
                                        parser.readDataItem() // k1
                                        parser.readDataItem() // v1
                                        parser.readDataItem() // k2 (duplicate)
                                        parser.readDataItem() // v2
                                    }
                                } finally {
                                    pipe.close()
                                    writer.cancel()
                                    writer.join()
                                }
                            }
                        }

                        // 4. CborChannel.readFull
                        assertFailsWith<CborException>("Expected CborChannel.readFull rejection for $label (cap=$pipeCap, chunk=$chunkSize)") {
                            coroutineScope {
                                val channel = CborChannel(pipeCap, decoderConfig = fullConfig)
                                val writer =
                                    launch {
                                        try {
                                            var off = 0
                                            while (off < wire.size) {
                                                val step = minOf(chunkSize, wire.size - off)
                                                channel.write(LongByteBuffer.wrap(wire.copyOfRange(off, off + step)))
                                                off += step
                                            }
                                            channel.close()
                                        } catch (_: Throwable) {
                                            channel.close()
                                        }
                                    }
                                try {
                                    channel.readFull()
                                } finally {
                                    channel.close()
                                    writer.cancel()
                                    writer.join()
                                }
                            }
                        }
                    }
                }
            }

            // Nested map inside a tagged key (activeComplexSpoolCaptures > 0) across pipe refills
            val nestedDupMapKeyWire =
                ByteArrayOutputStream().apply {
                    write(0xa1) // outer map(1)
                    write(Cbor.encodeToByteArray(CborInteger(100)).let { byteArrayOf(0xd8.toByte(), 100.toByte()) }) // tag(100)
                    write(0xa2) // inner map(2)
                    write(Cbor.encodeToByteArray(multiTaggedScalar))
                    write(Cbor.encodeToByteArray(padLong))
                    write(Cbor.encodeToByteArray(multiTaggedScalar))
                    write(0x01)
                    write(0x00) // outer value
                }.toByteArray()
            assertFailsWith<CborException>("Expected nested map inside tagged key duplicate rejection across pipe refills") {
                coroutineScope {
                    val pipe = CborBytePipe(capacity = 64L)
                    val writer =
                        launch {
                            try {
                                var off = 0
                                while (off < nestedDupMapKeyWire.size) {
                                    val step = minOf(23, nestedDupMapKeyWire.size - off)
                                    pipe.write(nestedDupMapKeyWire, off, step)
                                    off += step
                                }
                                pipe.close()
                            } catch (_: Throwable) {
                                pipe.close()
                            }
                        }
                    try {
                        CborParser(pipe, fullConfig).use { parser ->
                            while (parser.nextToken() != null) {
                                // drain
                            }
                        }
                    } finally {
                        pipe.close()
                        writer.cancel()
                        writer.join()
                    }
                }
            }
        }

    @Test
    fun `open-map readDataItem and CborChannel read reject duplicate multi-tagged scalar keys`(): Unit =
        runBlocking {
            val fullConfig = CborDecoderConfig(mapKeyTracking = MapKeyTracking.FULL)
            val k1 = CborInteger(1, CborTag(20uL, CborTag(10uL)))
            val k2 = CborInteger(2, CborTag(20uL, CborTag(10uL)))
            val v1 = CborInteger(7, CborTag(40uL, CborTag(30uL)))
            val v2 = CborInteger(8, CborTag(40uL, CborTag(30uL)))

            val validWire =
                ByteArrayOutputStream().apply {
                    write(0xa2)
                    write(Cbor.encodeToByteArray(k1))
                    write(Cbor.encodeToByteArray(v1))
                    write(Cbor.encodeToByteArray(k2))
                    write(Cbor.encodeToByteArray(v2))
                }.toByteArray()

            val dupWire =
                ByteArrayOutputStream().apply {
                    write(0xa2)
                    write(Cbor.encodeToByteArray(k1))
                    write(Cbor.encodeToByteArray(v1))
                    write(Cbor.encodeToByteArray(k1))
                    write(Cbor.encodeToByteArray(v2))
                }.toByteArray()

            // Valid open-map reads succeed via slice, pipe, and CborChannel
            CborParser.fromBytes(validWire, fullConfig).use { p ->
                assertEquals(CborTokenType.START_MAP, p.nextTokenBlocking())
                assertEquals(k1, p.readDataItemBlocking())
                assertEquals(v1, p.readDataItemBlocking())
                assertEquals(k2, p.readDataItemBlocking())
                assertEquals(v2, p.readDataItemBlocking())
                assertEquals(CborTokenType.END_MAP, p.nextTokenBlocking())
            }
            val validChan = CborChannel(256L, decoderConfig = fullConfig)
            validChan.write(LongByteBuffer.wrap(validWire))
            validChan.close()
            assertEquals(CborTokenType.START_MAP, validChan.parser().nextToken())
            assertEquals(k1, validChan.read())
            assertEquals(v1, validChan.read())
            assertEquals(k2, validChan.read())
            assertEquals(v2, validChan.read())
            assertEquals(CborTokenType.END_MAP, validChan.parser().nextToken())

            // Duplicate multi-tagged scalar keys rejected on open-map slice, pipe, and CborChannel.read
            assertFailsWith<CborException> {
                CborParser.fromBytes(dupWire, fullConfig).use { p ->
                    assertEquals(CborTokenType.START_MAP, p.nextTokenBlocking())
                    assertEquals(k1, p.readDataItemBlocking())
                    assertEquals(v1, p.readDataItemBlocking())
                    assertEquals(k1, p.readDataItemBlocking())
                    p.readDataItemBlocking()
                }
            }
            assertFailsWith<CborException> {
                val pipe = CborBytePipe(256L)
                pipe.write(dupWire)
                pipe.close()
                CborParser(pipe, fullConfig).use { p ->
                    assertEquals(CborTokenType.START_MAP, p.nextToken())
                    assertEquals(k1, p.readDataItem())
                    assertEquals(v1, p.readDataItem())
                    assertEquals(k1, p.readDataItem())
                    p.readDataItem()
                }
            }
            assertFailsWith<CborException> {
                val dupChan = CborChannel(256L, decoderConfig = fullConfig)
                dupChan.write(LongByteBuffer.wrap(dupWire))
                dupChan.close()
                assertEquals(CborTokenType.START_MAP, dupChan.parser().nextToken())
                assertEquals(k1, dupChan.read())
                assertEquals(v1, dupChan.read())
                assertEquals(k1, dupChan.read())
                dupChan.read()
            }
        }

    @Test
    fun `tagged keys preserve outer preferred tags during lazy canonicalization for CORE_DETERMINISTIC and LENGTH_FIRST`(): Unit =
        runBlocking {
            val coreCfg = CborDecoderConfig(mapOrderValidation = CanonicalSortOrder.CORE_DETERMINISTIC)
            val lenFirstCfg = CborDecoderConfig(mapOrderValidation = CanonicalSortOrder.LENGTH_FIRST)

            fun map2(
                k1Hex: String,
                k2Hex: String,
            ): ByteArray = ("a2" + k1Hex + "01" + k2Hex + "02").hexToByteArray()

            // 1. Wire-canonical tagged bignum: 55799(2(h'010000000000000000')) -> d9d9f7 c2 49 010000000000000000 (14 bytes)
            val tag55798Zero = "d9d9f600" // 4 bytes
            val tag55799Bignum = "d9d9f7c249010000000000000000" // 14 bytes
            val tag55800Zero = "d9d9f800" // 4 bytes
            val tag55800Bytes9 = "d9d9f849010203040506070809" // 13 bytes

            decodeAcrossBufferAndStreaming(map2(tag55798Zero, tag55799Bignum), coreCfg)
            assertRejectedAcrossBufferAndStreaming(map2(tag55799Bignum, tag55798Zero), coreCfg, label = "core reversed bignum < 55798")
            decodeAcrossBufferAndStreaming(map2(tag55799Bignum, tag55800Zero), coreCfg)
            assertRejectedAcrossBufferAndStreaming(map2(tag55800Zero, tag55799Bignum), coreCfg, label = "core reversed 55800 < 55799 bignum")

            decodeAcrossBufferAndStreaming(map2(tag55800Bytes9, tag55799Bignum), lenFirstCfg)
            assertRejectedAcrossBufferAndStreaming(
                map2(tag55799Bignum, tag55800Bytes9),
                lenFirstCfg,
                label = "length-first reversed 14B < 13B bignum",
            )

            // 2. Outer preferred tag over -0.0: 100(-0.0) -> canonical d864 f90000 (5 bytes)
            val tag99Zero = "d86300" // 3 bytes
            val tag100NegZero = "d864f98000" // canonical d864f90000 (5 bytes)
            val tag101Zero = "d86500" // 3 bytes
            val tag101Bytes2 = "d865420102" // 5 bytes

            decodeAcrossBufferAndStreaming(map2(tag99Zero, tag100NegZero), coreCfg)
            assertRejectedAcrossBufferAndStreaming(map2(tag100NegZero, tag99Zero), coreCfg, label = "core reversed 100(-0.0) < 99(0)")
            decodeAcrossBufferAndStreaming(map2(tag100NegZero, tag101Zero), coreCfg)
            assertRejectedAcrossBufferAndStreaming(map2(tag101Zero, tag100NegZero), coreCfg, label = "core reversed 101(0) < 100(-0.0)")
            decodeAcrossBufferAndStreaming(map2(tag100NegZero, tag101Bytes2), lenFirstCfg)
            assertRejectedAcrossBufferAndStreaming(
                map2(tag101Bytes2, tag100NegZero),
                lenFirstCfg,
                label = "length-first reversed 101(h'0102') < 100(-0.0)",
            )

            // 3. Outer preferred tag over non-canonical float32 NaN: 100(NaN32) -> canonical d864 f97e00 (5 bytes)
            val coreNonCanonNanCfg = coreCfg.copy(requireCanonicalNaN = false)
            val lenFirstNonCanonNanCfg = lenFirstCfg.copy(requireCanonicalNaN = false)
            val tag100Nan32 = "d864fa7fc00000"
            decodeAcrossBufferAndStreaming(map2(tag99Zero, tag100Nan32), coreNonCanonNanCfg)
            assertRejectedAcrossBufferAndStreaming(
                map2(tag100Nan32, tag99Zero),
                coreNonCanonNanCfg,
                label = "core reversed 100(NaN32) < 99(0)",
            )
            decodeAcrossBufferAndStreaming(map2(tag100Nan32, tag101Bytes2), lenFirstNonCanonNanCfg)
            assertRejectedAcrossBufferAndStreaming(
                map2(tag101Bytes2, tag100Nan32),
                lenFirstNonCanonNanCfg,
                label = "length-first reversed 101(h'0102') < 100(NaN32)",
            )

            // 4. Outer preferred tag over non-preferred int: 100(uint16(1)) -> canonical d864 01 (3 bytes)
            val tag100NonPrefInt = "d864190001"
            decodeAcrossBufferAndStreaming(map2(tag99Zero, tag100NonPrefInt), coreCfg)
            assertRejectedAcrossBufferAndStreaming(map2(tag100NonPrefInt, tag99Zero), coreCfg, label = "core reversed 100(int) < 99(0)")
            decodeAcrossBufferAndStreaming(map2(tag100NonPrefInt, tag101Zero), lenFirstCfg)
            assertRejectedAcrossBufferAndStreaming(
                map2(tag101Zero, tag100NonPrefInt),
                lenFirstCfg,
                label = "length-first reversed 101(0) < 100(int)",
            )

            // 5. Outer preferred tag over indefinite array 100([_ 1]) -> canonical d864 8101 (4 bytes)
            //    and indefinite text string 100((_ "a")) -> canonical d864 6161 (4 bytes)
            val tag100IndefArr = "d8649f01ff"
            val tag100IndefText = "d8647f6161ff"
            val tag101Bytes1 = "d8654101" // 4 bytes
            decodeAcrossBufferAndStreaming(map2(tag99Zero, tag100IndefArr), coreCfg)
            assertRejectedAcrossBufferAndStreaming(map2(tag100IndefArr, tag99Zero), coreCfg, label = "core reversed 100([_ 1]) < 99(0)")
            decodeAcrossBufferAndStreaming(map2(tag100IndefArr, tag101Bytes1), lenFirstCfg)
            assertRejectedAcrossBufferAndStreaming(
                map2(tag101Bytes1, tag100IndefArr),
                lenFirstCfg,
                label = "length-first reversed 101(h'01') < 100([_ 1])",
            )
            decodeAcrossBufferAndStreaming(map2(tag99Zero, tag100IndefText), coreCfg)
            assertRejectedAcrossBufferAndStreaming(
                map2(tag100IndefText, tag99Zero),
                coreCfg,
                label = "core reversed 100((_ \"a\")) < 99(0)",
            )
            decodeAcrossBufferAndStreaming(map2(tag100IndefText, tag101Bytes1), lenFirstCfg)
            assertRejectedAcrossBufferAndStreaming(
                map2(tag101Bytes1, tag100IndefText),
                lenFirstCfg,
                label = "length-first reversed 101(h'01') < 100((_ \"a\"))",
            )

            // 6. Synthetic outer tag (>= 2^32) via readRootWithPendingTag inside an open map on slice
            // Key 1: 100("a") (d864 6161, 4 bytes); Key 2: synthetic tag(5_000_000_000) over "a" (db 000000012a05f200 6161, 11 bytes)
            val openMapSynthWire = ("a2" + "d8646161" + "01" + "6161" + "02").hexToByteArray()
            for (cfg in listOf(coreCfg, lenFirstCfg)) {
                CborParser.fromBytes(openMapSynthWire, cfg).use { p ->
                    assertEquals(CborTokenType.START_MAP, p.nextTokenBlocking())
                    assertEquals(CborTextString("a", CborTag(100uL)), p.readDataItemBlocking())
                    assertEquals(CborInteger(1), p.readDataItemBlocking())
                    val k2 = p.readRootWithPendingTag(CborTag(5_000_000_000uL))
                    assertEquals(CborTextString("a", CborTag(5_000_000_000uL)), k2)
                    assertEquals(CborInteger(2), p.readDataItemBlocking())
                    assertEquals(CborTokenType.END_MAP, p.nextTokenBlocking())
                }
            }
            // Reversed: Key 1 = tag(5_000_000_001)("a"), Key 2 = synthetic tag(5_000_000_000)("a") -> MUST reject!
            val openMapSynthBadWire = ("a2" + "db000000012a05f2016161" + "01" + "6161" + "02").hexToByteArray()
            for (cfg in listOf(coreCfg, lenFirstCfg)) {
                assertFailsWith<CborException> {
                    CborParser.fromBytes(openMapSynthBadWire, cfg).use { p ->
                        assertEquals(CborTokenType.START_MAP, p.nextTokenBlocking())
                        p.readDataItemBlocking()
                        p.readDataItemBlocking()
                        p.readRootWithPendingTag(CborTag(5_000_000_000uL))
                    }
                }
            }

            // 7. Wire-canonical tagged keys on slices stay zero-copy without allocating complex or canonical spools
            val canonicalTaggedWire = map2("d8646161", "d9d9f76162") // { 100("a"): 1, 55799("b"): 2 }
            val sliceFullCore =
                CborDecoderConfig(
                    mapKeyTracking = MapKeyTracking.FULL,
                    mapOrderValidation = CanonicalSortOrder.CORE_DETERMINISTIC,
                )
            CborParser.fromBytes(canonicalTaggedWire, sliceFullCore).use { p ->
                while (p.nextTokenBlocking() != null) {
                    // drain
                }
                for (fieldName in listOf("sharedComplexKeyPool", "sharedCanonicalKeySpool")) {
                    val field = CborParser::class.java.getDeclaredField(fieldName)
                    field.isAccessible = true
                    assertNull(
                        field.get(p),
                        "Expected $fieldName to remain null for wire-canonical tagged keys on slice",
                    )
                }
            }
        }

    private fun assertBoundedSpoolBuffers(
        parser: CborParser,
        maxBytesPerSpool: Int,
    ) {
        for (fieldName in listOf("sharedOrderKeySpool", "sharedCanonicalKeySpool")) {
            val field = CborParser::class.java.getDeclaredField(fieldName)
            field.isAccessible = true
            val spool = field.get(parser) ?: continue
            val bufField = spool.javaClass.getDeclaredField("buffer")
            bufField.isAccessible = true
            val buf = bufField.get(spool) as ByteArray
            assertTrue(
                buf.size <= maxBytesPerSpool,
                "Expected $fieldName buffer <= $maxBytesPerSpool bytes, got ${buf.size}",
            )
        }
    }
}
