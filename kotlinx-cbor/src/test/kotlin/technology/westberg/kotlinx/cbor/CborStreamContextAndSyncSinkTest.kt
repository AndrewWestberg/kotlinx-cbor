package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.MappedLongByteBuffer
import technology.westberg.kotlinx.cbor.dsl.cborArray
import technology.westberg.kotlinx.cbor.dsl.cborMap
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborEmbedded
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTags
import technology.westberg.kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream
import java.lang.reflect.Modifier
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CborStreamContextAndSyncSinkTest {
    @Test
    fun `single-threaded synchronous generators encode 20KB and multi-MiB payloads without runBlocking`() {
        val twentyKb = ByteArray(20_000) { (it * 31 + 7).toByte() }
        val twoMib = ByteArray(2 * 1024 * 1024) { (it xor (it ushr 8)).toByte() }

        // 1. CborGenerator.toByteArray inline builder (> 16,384 default pipe capacity)
        val builtBytes =
            CborGenerator.toByteArray {
                writeStartMapBlocking(2)
                writeFieldNameBlocking("twentyKb")
                writeByteStringBlocking(twentyKb)
                writeFieldNameBlocking("twoMib")
                writeByteStringBlocking(twoMib)
                writeEndMapBlocking()
            }
        val decodedMap = Cbor.decodeFull(builtBytes) as CborMap
        assertContentEquals(twentyKb, decodedMap.getBytes("twentyKb"))
        assertContentEquals(twoMib, decodedMap.getBytes("twoMib"))

        // 2. CborGenerator.forByteArray / constructor() with small chunkSize
        val byteGen = CborGenerator.forByteArray(initialCapacity = 64, chunkSize = 128)
        byteGen.use { gen ->
            gen.writeStartArrayBlocking(2)
            gen.writeByteStringBlocking(twentyKb)
            gen.writeTextStringBlocking("ok".repeat(12_000))
            gen.writeEndArrayBlocking()
        }
        assertTrue(byteGen.isClosed)
        val arr = Cbor.decodeFull(byteGen.toByteArray()) as CborArray
        assertEquals(2, arr.size)
        assertContentEquals(twentyKb, (arr[0] as CborByteString).toByteArray())
        assertEquals(24_000, (arr[1] as CborTextString).value.length)

        // 3. OutputStream target verifying zero kotlinx.coroutines frames on the call stack
        var sawCoroutineFrame = false
        var closedStream = false
        val rawOut = ByteArrayOutputStream(32_768)
        val inspectingStream =
            object : OutputStream() {
                override fun write(b: Int) {
                    checkStack()
                    rawOut.write(b)
                }

                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) {
                    checkStack()
                    rawOut.write(b, off, len)
                }

                override fun close() {
                    closedStream = true
                }

                private fun checkStack() {
                    if (Thread.currentThread().stackTrace.any { it.className.startsWith("kotlinx.coroutines.") }) {
                        sawCoroutineFrame = true
                    }
                }
            }

        CborGenerator.toOutputStream(inspectingStream, chunkSize = 256, closeOutputOnClose = true).use { gen ->
            gen.writeStartMapBlocking(2)
            gen.writeFieldNameBlocking("payload")
            gen.writeByteStringBlocking(twentyKb)
            gen.writeFieldIdBlocking(7L)
            gen.writeIntBlocking(42)
            gen.writeEndMapBlocking()
        }
        assertFalse(sawCoroutineFrame, "Expected zero kotlinx.coroutines stack frames on synchronous OutputStream target")
        assertTrue(closedStream, "Expected closeOutputOnClose = true to close OutputStream")
        val streamDecoded = Cbor.decodeFull(rawOut.toByteArray()) as CborMap
        assertContentEquals(twentyKb, streamDecoded.getBytes("payload"))
        assertEquals(42, streamDecoded.getInt(7L))

        // 4. LongByteBuffer target
        val targetBuf = LongByteBuffer.allocate(24_000L)
        CborGenerator.toBuffer(targetBuf, chunkSize = 512).use { gen ->
            gen.writeStartArrayBlocking(2)
            gen.writeByteStringBlocking(twentyKb)
            gen.writeBooleanBlocking(true)
            gen.writeEndArrayBlocking()
        }
        targetBuf.flip()
        val bufDecoded = Cbor.decodeFull(targetBuf) as CborArray
        assertContentEquals(twentyKb, (bufDecoded[0] as CborByteString).toByteArray())
    }

    @Test
    fun `failed generator or parser use block closes managed pipe in finally without hanging peer`(): Unit =
        runBlocking {
            // Case 1: Producer throws mid-array inside CborGenerator(..., closePipeOnClose = true).use
            val pipe1 = CborBytePipe(256L)
            lateinit var capturedGen: CborGenerator
            val consumerJob =
                async(Dispatchers.Default) {
                    val parser = CborParser(pipe1)
                    assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                    assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                    assertEquals(1L, parser.longValue)
                    assertFailsWith<CborException> {
                        while (parser.nextToken() != null) {
                            // Drain until truncated EOF
                        }
                    }
                }

            val boom =
                assertFailsWith<IllegalStateException> {
                    CborGenerator(pipe1, chunkSize = 64, closePipeOnClose = true).use { gen ->
                        capturedGen = gen
                        gen.writeStartArray(5)
                        gen.writeInt(1)
                        error("producer failed mid-array")
                    }
                }
            assertEquals("producer failed mid-array", boom.message)
            assertTrue(boom.suppressed.any { it is CborException }, "Expected unclosed scope CborException as suppressed")
            assertTrue(capturedGen.isClosed)
            assertTrue(pipe1.isClosed)
            withTimeout(5_000L) {
                consumerJob.await()
            }

            // Case 2: Direct close() and closeSuspend() with unclosed container still mark closed and close target
            val pipe2 = CborBytePipe(128L)
            val unclosedGen = CborGenerator(pipe2, closePipeOnClose = true)
            unclosedGen.writeStartMapBlocking(1)
            assertFailsWith<CborException> { unclosedGen.close() }
            assertTrue(unclosedGen.isClosed)
            assertTrue(pipe2.isClosed)

            val outClosed = AtomicBoolean(false)
            val trackingOut =
                object : ByteArrayOutputStream() {
                    override fun close() {
                        outClosed.set(true)
                    }
                }
            val unclosedSyncGen = CborGenerator.toOutputStream(trackingOut, closeOutputOnClose = true)
            unclosedSyncGen.writeStartArray(2)
            assertFailsWith<CborException> { unclosedSyncGen.closeSuspend() }
            assertTrue(unclosedSyncGen.isClosed)
            assertTrue(outClosed.get())

            // Case 3: Consumer throws mid-stream inside CborParser(..., closePipeOnClose = true).use while producer is blocked
            val pipe3 = CborBytePipe(128L)
            val firstReadLatch = CountDownLatch(1)
            val producerJob =
                async(Dispatchers.Default) {
                    assertFailsWith<IllegalStateException> {
                        val gen = CborGenerator(pipe3, chunkSize = 64)
                        gen.writeStartArray(100)
                        repeat(100) {
                            gen.writeByteString(ByteArray(64) { 0x2a })
                        }
                        gen.writeEndArray()
                        gen.flush()
                    }
                }

            lateinit var capturedParser: CborParser
            assertFailsWith<IllegalArgumentException> {
                CborParser(pipe3, closePipeOnClose = true).use { parser ->
                    capturedParser = parser
                    assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                    firstReadLatch.countDown()
                    require(false) { "consumer aborted early" }
                }
            }
            assertTrue(firstReadLatch.await(2, TimeUnit.SECONDS))
            assertTrue(capturedParser.isClosed)
            assertTrue(pipe3.isClosed)
            withTimeout(5_000L) {
                producerJob.await()
            }
        }

    @Test
    fun `writeContext enforces writeFieldName and writeFieldId pairing and rejects duplicate map keys`() {
        val gen = CborGenerator.forByteArray()
        assertTrue(gen.writeContext.inRoot)
        assertNull(gen.currentName)

        // Cannot write field name/id at root
        assertFailsWith<CborException> { gen.writeFieldNameBlocking("bad") }
        assertFailsWith<CborException> { gen.writeFieldIdBlocking(1L) }

        gen.writeStartMapBlocking(3)
        assertTrue(gen.writeContext.inMap)
        assertEquals(3L, gen.writeContext.expectedLength)
        assertEquals(3L, gen.writeContext.remainingExpectedLength)
        assertTrue(gen.writeContext.expectingFieldName)
        assertFalse(gen.writeContext.expectingValue)

        gen.writeFieldNameBlocking("alpha")
        assertEquals("alpha", gen.currentName)
        assertEquals("alpha", gen.writeContext.currentName)
        assertTrue(gen.writeContext.hasCurrentName)
        assertFalse(gen.writeContext.hasCurrentFieldId)
        assertTrue(gen.writeContext.expectingValue)
        assertEquals("$.alpha", gen.writeContext.pathAsString())

        // Cannot write two consecutive field names without a value
        assertFailsWith<CborException> { gen.writeFieldNameBlocking("beta") }
        assertFailsWith<CborException> { gen.writeFieldIdBlocking(2L) }
        // Cannot end map while expecting value
        assertFailsWith<CborException> { gen.writeEndMapBlocking() }

        gen.writeStartArrayBlocking(2)
        assertTrue(gen.writeContext.inArray)
        assertEquals("alpha", gen.writeContext.parent?.currentName)
        assertEquals("$.alpha[0]", gen.writeContext.pathAsString())
        assertFailsWith<CborException> { gen.writeFieldNameBlocking("inArray") }
        gen.writeIntBlocking(10)
        assertEquals("$.alpha[1]", gen.writeContext.pathAsString())
        gen.writeIntBlocking(20)
        gen.writeEndArrayBlocking()

        assertEquals(2L, gen.writeContext.remainingExpectedLength)
        assertNull(gen.currentName)
        // Once explicit writeFieldName/writeFieldId mode is active in this map, raw unannounced value writes fail
        assertFailsWith<CborException> { gen.writeIntBlocking(99) }

        // Duplicate string key rejected
        assertFailsWith<CborException> { gen.writeFieldNameBlocking("alpha") }

        gen.writeFieldIdBlocking(-7L)
        assertEquals("-7", gen.currentName)
        assertTrue(gen.writeContext.hasCurrentFieldId)
        assertEquals(-7L, gen.writeContext.currentFieldId)
        gen.writeBooleanBlocking(true)

        // Duplicate integer fieldId rejected
        assertFailsWith<CborException> { gen.writeFieldIdBlocking(-7L) }

        gen.writeFieldIdBlocking(42L)
        gen.writeTextStringBlocking("done")
        assertEquals(0L, gen.writeContext.remainingExpectedLength)

        // Writing past declared definite map size rejected
        assertFailsWith<CborException> { gen.writeFieldNameBlocking("overflow") }

        gen.writeEndMapBlocking()
        gen.close()

        val decoded = Cbor.decodeFull(gen.toByteArray()) as CborMap
        assertEquals(listOf(CborInteger(10L), CborInteger(20L)), (decoded[CborTextString("alpha")] as CborArray).toList())
        assertEquals(true, decoded.getBoolean(-7L))
        assertEquals("done", decoded.getString(42L))

        // Backward compatibility: raw alternating key/value writes still work and still reject duplicates
        val rawBytes =
            CborGenerator.toByteArray {
                writeStartMapBlocking(2)
                writeTextStringBlocking("k1")
                assertEquals("k1", currentName)
                writeIntBlocking(1)
                assertFailsWith<CborException> { writeTextStringBlocking("k1") }
                writeDataItemBlocking(cborArray { add(1) })
                writeIntBlocking(2)
                writeEndMapBlocking()
            }
        val rawMap = Cbor.decodeFull(rawBytes) as CborMap
        assertEquals(2, rawMap.size)
        assertEquals(1, rawMap.getInt("k1"))
    }

    @Test
    fun `streamed canonical maps sort entries and normalize Tag 2 and Tag 3 bignums`(): Unit =
        runBlocking {
            // 1. CORE_DETERMINISTIC vs LENGTH_FIRST_CANONICAL map key sorting
            // Keys: "bb" (626262) vs "z" (617a) vs 100 (1864) vs -1 (20)
            // Bytewise lexicographic (RFC 8949 4.2.1): 1864 (100), 20 (-1), 617a ("z"), 626262 ("bb")
            // Length-first (RFC 8949 4.2.3): 1-byte keys [20 (-1)], 2-byte keys [1864 (100), 617a ("z")], 3-byte keys [626262 ("bb")]
            val expectedModel =
                cborMap {
                    put("bb", 1)
                    put("z", 2)
                    put(100L, 3)
                    put(-1L, 4)
                }

            val coreStreamed =
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                    writeStartMapBlocking(4)
                    writeFieldNameBlocking("bb")
                    writeIntBlocking(1)
                    writeFieldNameBlocking("z")
                    writeIntBlocking(2)
                    writeFieldIdBlocking(100L)
                    writeIntBlocking(3)
                    writeFieldIdBlocking(-1L)
                    writeIntBlocking(4)
                    writeEndMapBlocking()
                }
            assertContentEquals(Cbor.CORE_DETERMINISTIC.encodeToByteArray(expectedModel), coreStreamed)

            val lengthFirstStreamed =
                CborGenerator.toByteArray(CborEncoderConfig.LENGTH_FIRST_CANONICAL) {
                    writeStartMapBlocking(4)
                    writeFieldNameBlocking("bb")
                    writeIntBlocking(1)
                    writeFieldNameBlocking("z")
                    writeIntBlocking(2)
                    writeFieldIdBlocking(100L)
                    writeIntBlocking(3)
                    writeFieldIdBlocking(-1L)
                    writeIntBlocking(4)
                    writeEndMapBlocking()
                }
            assertContentEquals(Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(expectedModel), lengthFirstStreamed)

            // Indefinite streamed map when canonicalMode != NONE and definiteLengthsOnly = false
            val allowIndefCanonical =
                CborEncoderConfig(
                    canonicalMode = CanonicalMode.CORE_DETERMINISTIC,
                    definiteLengthsOnly = false,
                )
            val indefStreamed =
                CborGenerator.toByteArray(allowIndefCanonical) {
                    writeStartIndefiniteMapBlocking()
                    writeFieldNameBlocking("bb")
                    writeIntBlocking(1)
                    writeFieldNameBlocking("a")
                    writeIntBlocking(2)
                    writeEndMapBlocking()
                }
            assertEquals("a261610262626201", indefStreamed.toHexString())

            // 2. Streamed Tag 2 and Tag 3 bignum normalization
            val largeNineByteWithZeros = byteArrayOf(0x00, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09)
            val bignumStreamed =
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                    writeStartArrayBlocking(5)
                    // Tag 2 with leading zeros fitting in unsigned integer -> basic integer 1
                    writeTagBlocking(2L)
                    writeByteStringBlocking(byteArrayOf(0x00, 0x00, 0x01))
                    // Tag 3 with empty / zero magnitude -> -1 - 0 = -1 (0x20)
                    writeTagBlocking(3L)
                    writeByteStringBlocking(byteArrayOf(0x00, 0x00))
                    // Tag 2 with 9-byte magnitude after stripping leading zeros -> Tag 2 + 9-byte bstr
                    writeTagBlocking(2L)
                    writeByteStringBlocking(largeNineByteWithZeros)
                    // Streaming writeByteStringHeader + writeRawPayload with outer tag 55799 + Tag 2
                    writeTagBlocking(55799L)
                    writeTagBlocking(2L)
                    writeByteStringHeaderBlocking(largeNineByteWithZeros.size.toLong())
                    writeRawPayloadBlocking(largeNineByteWithZeros, 0, 2) // leading zeros chunk
                    writeRawPayloadBlocking(largeNineByteWithZeros, 2, largeNineByteWithZeros.size - 2)
                    // Streaming writeByteStringHeader + writeRawPayload collapsing to basic integer 258
                    writeTagBlocking(2L)
                    writeByteStringHeaderBlocking(4L)
                    writeRawPayloadBlocking(byteArrayOf(0x00, 0x00, 0x01, 0x02))
                    writeEndArrayBlocking()
                }

            val parsedBignums = Cbor.decodeFull(bignumStreamed, CborDecoderConfig.CORE_DETERMINISTIC) as CborArray
            assertEquals(CborInteger(1L), parsedBignums[0])
            assertEquals(CborInteger(-1L), parsedBignums[1])
            val expectedBig = BigInteger(1, largeNineByteWithZeros)
            assertEquals(expectedBig, CborBignum.decode(parsedBignums[2]))
            assertTrue(CborTag.hasOutermostTag(parsedBignums[3], 55799L))
            assertEquals(expectedBig, CborBignum.decode(CborTag.untag(parsedBignums[3])))
            assertEquals(CborInteger(258L), parsedBignums[4])

            // Indefinite bignum byte string when normalizeBignums = true and definiteLengthsOnly = false
            val indefBignumCfg = CborEncoderConfig(normalizeBignums = true, definiteLengthsOnly = false)
            val indefBignumBytes =
                CborGenerator.toByteArray(indefBignumCfg) {
                    writeTagBlocking(3L)
                    writeStartIndefiniteByteStringBlocking()
                    writeByteStringBlocking(byteArrayOf(0x00, 0x00))
                    writeByteStringBlocking(byteArrayOf(0x05))
                    writeEndIndefiniteByteStringBlocking()
                }
            assertEquals(CborInteger(-6L), Cbor.decodeFull(indefBignumBytes, CborDecoderConfig.CORE_DETERMINISTIC))
        }

    @Test
    fun `copyCurrentStructure and copyCurrentEvent emit outer tags once under deterministic and definite configs`(): Unit =
        runBlocking {
            // 1. 258([_ 1, 2]) -> d90102 9f 01 02 ff -> deterministic 258([1, 2]) = d90102820102
            val taggedSetIndef = "d901029f0102ff".hexToByteArray()
            val copiedStructureSet =
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                    CborParser.fromBytes(taggedSetIndef).use { parser ->
                        assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
                        copyCurrentStructureBlocking(parser)
                        assertNull(parser.nextTokenBlocking())
                    }
                }
            assertEquals("d90102820102", copiedStructureSet.toHexString())
            val setItem = Cbor.decodeFull(copiedStructureSet, CborDecoderConfig.CORE_DETERMINISTIC)
            assertEquals(listOf(258L), CborTags.allTags(setItem))

            // 2. 55799({"bb": 1, "a": 2}) -> deterministic 55799({"a": 2, "bb": 1})
            val taggedMapUnsorted =
                Cbor.DEFAULT.encodeToByteArray(
                    CborMap(
                        linkedMapOf(
                            CborTextString("bb") to CborInteger(1L),
                            CborTextString("a") to CborInteger(2L),
                        ),
                        tag = CborTag(55799L),
                    ),
                )
            val copiedStructureMap =
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                    CborParser.fromBytes(taggedMapUnsorted).use { parser ->
                        assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
                        copyCurrentStructureBlocking(parser)
                        assertNull(parser.nextTokenBlocking())
                    }
                }
            assertEquals("d9d9f7a261610262626201", copiedStructureMap.toHexString())
            val mapItem = Cbor.decodeFull(copiedStructureMap, CborDecoderConfig.CORE_DETERMINISTIC)
            assertEquals(listOf(55799L), CborTags.allTags(mapItem))

            // 3. copyCurrentEvent over indefinite tagged map and indefinite tagged array (suspend pipe path too)
            val taggedIndefMap = "d9d9f7bf62626201616102ff".hexToByteArray()
            val pipeIn = CborBytePipe(64L)
            pipeIn.write(taggedIndefMap)
            pipeIn.close()
            val pipeOut = CborBytePipe(64L)
            CborGenerator(pipeOut, CborEncoderConfig.CORE_DETERMINISTIC, closePipeOnClose = true).use { gen ->
                CborParser(pipeIn).use { parser ->
                    while (parser.nextToken() != null) {
                        gen.copyCurrentEvent(parser)
                    }
                    gen.flush()
                }
            }
            val eventCopiedBytes = ByteArray(pipeOut.unreadBytes.toInt())
            pipeOut.readAvailable(eventCopiedBytes)
            assertEquals("d9d9f7a261610262626201", eventCopiedBytes.toHexString())

            // 4. Nested tag chain 55799(258([_ 2, 1]))
            val doubleTagged = "d9d9f7d901029f0102ff".hexToByteArray()
            val copiedDoubleTagged =
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                    CborParser.fromBytes(doubleTagged).use { parser ->
                        assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
                        copyCurrentStructureBlocking(parser)
                    }
                }
            val decodedDouble = Cbor.decodeFull(copiedDoubleTagged, CborDecoderConfig.CORE_DETERMINISTIC)
            assertEquals(listOf(55799L, 258L), CborTags.allTags(decodedDouble))
        }

    @Test
    fun `event copying rejects partial and uncached drained readPayloadBytes and mid-scalar UTF-8 splits`(): Unit =
        runBlocking {
            // 1. Partial readPayloadBytes on definite BYTE_STRING and TEXT_STRING (including mid-scalar UTF-8 split)
            val bytePayload = ByteArray(24) { (it + 1).toByte() }
            val encodedBytes = Cbor.DEFAULT.encodeToByteArray(CborByteString(bytePayload))
            // "a😀b" -> 66 61 f0 9f 98 80 62; reading 3 bytes stops mid 4-byte emoji with utf8Needed == 2
            val emojiText = "a\uD83D\uDE00b"
            val encodedEmoji = Cbor.DEFAULT.encodeToByteArray(CborTextString(emojiText))

            CborParser.fromBytes(encodedBytes).use { parser ->
                assertEquals(CborTokenType.BYTE_STRING, parser.nextTokenBlocking())
                assertEquals(5, parser.readPayloadBytesBlocking(ByteArray(5)))
                assertFailsWith<CborException> { parser.readBytesBlocking() }
                assertFailsWith<CborException> { parser.readBytes() }
                CborGenerator.forByteArray(chunkSize = 16).use { gen ->
                    assertFailsWith<CborException> { gen.copyCurrentEventBlocking(parser) }
                    assertFailsWith<CborException> { gen.copyCurrentEvent(parser) }
                    assertFailsWith<CborException> { gen.copyCurrentStructureBlocking(parser) }
                    assertFailsWith<CborException> { gen.copyCurrentStructure(parser) }
                    assertEquals(0L, gen.bytesWritten)
                    assertEquals(0, gen.bufferedBytes)
                }
            }

            CborParser.fromBytes(encodedEmoji).use { parser ->
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                val prefix = ByteArray(3)
                assertEquals(3, parser.readPayloadBytesBlocking(prefix))
                assertFailsWith<CborException> { parser.readTextBlocking() }
                assertFailsWith<CborException> { parser.readText() }

                val outStream = ByteArrayOutputStream()
                CborGenerator.toOutputStream(outStream, chunkSize = 16).use { gen ->
                    assertFailsWith<CborException> { gen.copyCurrentEventBlocking(parser) }
                    assertFailsWith<CborException> { gen.copyCurrentStructureBlocking(parser) }
                }
                assertEquals(0, outStream.size())

                val targetBuf = LongByteBuffer.allocate(64L)
                CborGenerator.toBuffer(targetBuf, chunkSize = 16).use { gen ->
                    assertFailsWith<CborException> { gen.copyCurrentEvent(parser) }
                    assertFailsWith<CborException> { gen.copyCurrentStructure(parser) }
                }
                assertEquals(0L, targetBuf.position)

                val outPipe = CborBytePipe(64L)
                CborGenerator(outPipe, chunkSize = 16).use { gen ->
                    assertFailsWith<CborException> { gen.copyCurrentEvent(parser) }
                }
                assertEquals(0L, outPipe.unreadBytes)

                val channel = CborChannel(64L)
                channel.parser()
                channel.generator(chunkSize = 16).use { gen ->
                    assertFailsWith<CborException> { gen.copyCurrentEvent(parser) }
                }
                assertEquals(0L, channel.writePos)
            }

            // 2. Uncached drained readPayloadBytes across pipe refills must fail rather than emitting empty 0x40 / 0x60
            val longText = "x".repeat(72)
            val wirePair =
                Cbor.DEFAULT.encodeToByteArray(CborByteString(ByteArray(72) { it.toByte() })) +
                    Cbor.DEFAULT.encodeToByteArray(CborTextString(longText))
            val inPipe = CborBytePipe(32L)
            coroutineScope {
                val writer =
                    launch {
                        var off = 0
                        while (off < wirePair.size) {
                            val step = minOf(17, wirePair.size - off)
                            inPipe.write(wirePair, off, step)
                            off += step
                        }
                        inPipe.close()
                    }
                CborParser(inPipe).use { parser ->
                    val scratch = ByteArray(16)
                    assertEquals(CborTokenType.BYTE_STRING, parser.nextToken())
                    while (parser.readPayloadBytes(scratch) >= 0) {
                        // drain across pipe chunks without caching
                    }
                    assertFailsWith<CborException> { parser.readBytes() }
                    assertFailsWith<CborException> { parser.readBytesBlocking() }
                    CborGenerator.forByteArray(chunkSize = 16).use { gen ->
                        assertFailsWith<CborException> { gen.copyCurrentEvent(parser) }
                        assertFailsWith<CborException> { gen.copyCurrentEventBlocking(parser) }
                    }

                    assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                    while (parser.readPayloadBytes(scratch) >= 0) {
                        // drain across pipe chunks without caching
                    }
                    assertFailsWith<CborException> { parser.readText() }
                    assertFailsWith<CborException> { parser.readTextBlocking() }
                    CborGenerator.forByteArray(chunkSize = 16).use { gen ->
                        assertFailsWith<CborException> { gen.copyCurrentEvent(parser) }
                        assertFailsWith<CborException> { gen.copyCurrentEventBlocking(parser) }
                    }
                    assertNull(parser.nextToken())
                }
                writer.join()
            }
        }

    @Test
    fun `event copying prevalidates UTF-8 before flushing any target and streams multi-byte scalars across chunks`(): Unit =
        runBlocking {
            // 48-byte text payload (> chunkSize 16) with invalid 0xff on the final byte, followed by valid sibling 99
            val badTextPayload = ByteArray(48) { if (it == 47) 0xff.toByte() else 'a'.code.toByte() }
            val badDoc = byteArrayOf(0x82.toByte(), 0x78, 48) + badTextPayload + byteArrayOf(0x18, 99)
            val standaloneBadText = byteArrayOf(0x78, 48) + badTextPayload
            val taggedBadText = byteArrayOf(0xc0.toByte(), 0x78, 48) + badTextPayload

            // 1. Contiguous slice across ByteArray, OutputStream, LongByteBuffer, CborBytePipe, and CborChannel
            for (useStructure in listOf(false, true)) {
                for (useBlocking in listOf(true, false)) {
                    val src = if (useStructure) taggedBadText else standaloneBadText

                    // ByteArray target
                    CborParser.fromBytes(src).use { parser ->
                        parser.nextTokenBlocking()
                        val gen = CborGenerator.forByteArray(chunkSize = 16)
                        assertFailsWith<CborException> {
                            if (useStructure) {
                                if (useBlocking) gen.copyCurrentStructureBlocking(parser) else gen.copyCurrentStructure(parser)
                            } else {
                                if (useBlocking) gen.copyCurrentEventBlocking(parser) else gen.copyCurrentEvent(parser)
                            }
                        }
                        if (!useStructure) {
                            assertEquals(0L, gen.bytesWritten)
                            assertEquals(0, gen.bufferedBytes)
                        }
                    }

                    // OutputStream target
                    val baos = ByteArrayOutputStream()
                    CborParser.fromBytes(src).use { parser ->
                        parser.nextTokenBlocking()
                        val gen = CborGenerator.toOutputStream(baos, chunkSize = 16)
                        assertFailsWith<CborException> {
                            if (useStructure) {
                                if (useBlocking) gen.copyCurrentStructureBlocking(parser) else gen.copyCurrentStructure(parser)
                            } else {
                                if (useBlocking) gen.copyCurrentEventBlocking(parser) else gen.copyCurrentEvent(parser)
                            }
                        }
                    }
                    assertEquals(0, baos.size())

                    // LongByteBuffer target
                    val dstBuf = LongByteBuffer.allocate(128L)
                    CborParser.fromBytes(src).use { parser ->
                        parser.nextTokenBlocking()
                        val gen = CborGenerator.toBuffer(dstBuf, chunkSize = 16)
                        assertFailsWith<CborException> {
                            if (useStructure) {
                                if (useBlocking) gen.copyCurrentStructureBlocking(parser) else gen.copyCurrentStructure(parser)
                            } else {
                                if (useBlocking) gen.copyCurrentEventBlocking(parser) else gen.copyCurrentEvent(parser)
                            }
                        }
                    }
                    assertEquals(0L, dstBuf.position)

                    // CborBytePipe target
                    val dstPipe = CborBytePipe(128L)
                    CborParser.fromBytes(src).use { parser ->
                        parser.nextTokenBlocking()
                        val gen = CborGenerator(dstPipe, chunkSize = 16)
                        assertFailsWith<CborException> {
                            if (useStructure) {
                                if (useBlocking) gen.copyCurrentStructureBlocking(parser) else gen.copyCurrentStructure(parser)
                            } else {
                                if (useBlocking) gen.copyCurrentEventBlocking(parser) else gen.copyCurrentEvent(parser)
                            }
                        }
                    }
                    assertEquals(0L, dstPipe.unreadBytes)

                    // CborChannel target (with active byte subscriber)
                    val dstChannel = CborChannel(128L)
                    dstChannel.parser()
                    val collectedChunks =
                        async {
                            dstChannel.asByteBufferFlow().toList()
                        }
                    CborParser.fromBytes(src).use { parser ->
                        parser.nextTokenBlocking()
                        val gen = dstChannel.generator(chunkSize = 16)
                        assertFailsWith<CborException> {
                            if (useStructure) {
                                if (useBlocking) gen.copyCurrentStructureBlocking(parser) else gen.copyCurrentStructure(parser)
                            } else {
                                if (useBlocking) gen.copyCurrentEventBlocking(parser) else gen.copyCurrentEvent(parser)
                            }
                        }
                    }
                    dstChannel.close()
                    assertTrue(collectedChunks.await().all { it.remaining() == 0L })
                    assertEquals(0L, dstChannel.writePos)
                }
            }

            // 2. Sibling recovery after failed copyCurrentEvent on invalid UTF-8
            CborParser.fromBytes(badDoc).use { parser ->
                assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                val baos = ByteArrayOutputStream()
                CborGenerator.toOutputStream(baos, chunkSize = 16).use { gen ->
                    assertFailsWith<CborException> { gen.copyCurrentEventBlocking(parser) }
                }
                assertEquals(0, baos.size())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                assertEquals(99L, parser.longValue)
                assertEquals(CborTokenType.END_ARRAY, parser.nextTokenBlocking())
            }

            // 3. Multi-chunk pipe source with late invalid UTF-8 flushes zero bytes to all targets
            for (targetKind in 0..4) {
                val pipeIn = CborBytePipe(24L)
                coroutineScope {
                    val writer =
                        launch {
                            var off = 0
                            while (off < standaloneBadText.size) {
                                val step = minOf(11, standaloneBadText.size - off)
                                pipeIn.write(standaloneBadText, off, step)
                                off += step
                            }
                            pipeIn.close()
                        }
                    CborParser(pipeIn).use { parser ->
                        assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                        when (targetKind) {
                            0 -> {
                                val gen = CborGenerator.forByteArray(chunkSize = 16)
                                assertFailsWith<CborException> { gen.copyCurrentEvent(parser) }
                                assertEquals(0L, gen.bytesWritten)
                                assertEquals(0, gen.bufferedBytes)
                            }
                            1 -> {
                                val baos = ByteArrayOutputStream()
                                val gen = CborGenerator.toOutputStream(baos, chunkSize = 16)
                                assertFailsWith<CborException> { gen.copyCurrentEventBlocking(parser) }
                                assertEquals(0, baos.size())
                            }
                            2 -> {
                                val buf = LongByteBuffer.allocate(128L)
                                val gen = CborGenerator.toBuffer(buf, chunkSize = 16)
                                assertFailsWith<CborException> { gen.copyCurrentEvent(parser) }
                                assertEquals(0L, buf.position)
                            }
                            3 -> {
                                val outPipe = CborBytePipe(128L)
                                val gen = CborGenerator(outPipe, chunkSize = 16)
                                assertFailsWith<CborException> { gen.copyCurrentEvent(parser) }
                                assertEquals(0L, outPipe.unreadBytes)
                            }
                            else -> {
                                val outChannel = CborChannel(128L)
                                outChannel.parser()
                                val gen = outChannel.generator(chunkSize = 16)
                                assertFailsWith<CborException> { gen.copyCurrentEvent(parser) }
                                assertEquals(0L, outChannel.writePos)
                            }
                        }
                    }
                    writer.join()
                }
            }

            // 4. Valid multi-byte UTF-8 scalars straddling chunkSize = 16 copy cleanly across all 5 targets
            // 15 ASCII bytes + 4-byte emoji (straddles 16) + 11 ASCII + 3-byte snowman (straddles 32) + 2-byte é
            val straddlingText = "abcdefghijklmno\uD83D\uDE8001234567890\u2603\u00e9"
            val straddlingBytes = ByteArray(45) { (it * 13 + 5).toByte() }
            val validDoc =
                Cbor.DEFAULT.encodeToByteArray(
                    CborArray(
                        mutableListOf(
                            CborTextString(straddlingText),
                            CborByteString(straddlingBytes),
                        ),
                    ),
                )

            suspend fun assertCopiedMatchesAllTargets(useBlocking: Boolean, useStructure: Boolean) {
                suspend fun runCopy(gen: CborGenerator) {
                    if (useBlocking) {
                        CborParser.fromBytes(validDoc).use { p ->
                            if (useStructure) {
                                p.nextTokenBlocking()
                                gen.copyCurrentStructureBlocking(p)
                            } else {
                                while (p.nextTokenBlocking() != null) {
                                    gen.copyCurrentEventBlocking(p)
                                }
                            }
                            gen.flushBlocking()
                        }
                    } else {
                        val pipeIn = CborBytePipe(24L)
                        coroutineScope {
                            val writer =
                                launch {
                                    var off = 0
                                    while (off < validDoc.size) {
                                        val step = minOf(13, validDoc.size - off)
                                        pipeIn.write(validDoc, off, step)
                                        off += step
                                    }
                                    pipeIn.close()
                                }
                            CborParser(pipeIn).use { p ->
                                if (useStructure) {
                                    p.nextToken()
                                    gen.copyCurrentStructure(p)
                                } else {
                                    while (p.nextToken() != null) {
                                        gen.copyCurrentEvent(p)
                                    }
                                }
                                gen.flush()
                            }
                            writer.join()
                        }
                    }
                }

                // Target 1: ByteArray
                val byteGen = CborGenerator.forByteArray(chunkSize = 16)
                byteGen.use { runCopy(it) }
                assertContentEquals(validDoc, byteGen.toByteArray())

                // Target 2: OutputStream
                val baos = ByteArrayOutputStream()
                CborGenerator.toOutputStream(baos, chunkSize = 16).use { runCopy(it) }
                assertContentEquals(validDoc, baos.toByteArray())

                // Target 3: LongByteBuffer
                val backing = ByteArray(validDoc.size + 32)
                val lbb = LongByteBuffer.wrap(backing)
                CborGenerator.toBuffer(lbb, chunkSize = 16).use { runCopy(it) }
                assertContentEquals(validDoc, backing.copyOf(lbb.position.toInt()))

                // Target 4: CborBytePipe
                val outPipe = CborBytePipe(256L)
                CborGenerator(outPipe, chunkSize = 16, closePipeOnClose = true).use { runCopy(it) }
                val pipeBytes = ByteArray(outPipe.unreadBytes.toInt())
                outPipe.readAvailable(pipeBytes)
                assertContentEquals(validDoc, pipeBytes)

                // Target 5: CborChannel
                val channel = CborChannel(256L)
                channel.parser()
                channel.generator(chunkSize = 16).use { runCopy(it) }
                channel.close()
                val decoded = channel.readFull() as CborArray
                assertEquals(straddlingText, decoded.getString(0))
                assertContentEquals(straddlingBytes, decoded.getBytes(1))
            }

            assertCopiedMatchesAllTargets(useBlocking = true, useStructure = false)
            assertCopiedMatchesAllTargets(useBlocking = true, useStructure = true)
            assertCopiedMatchesAllTargets(useBlocking = false, useStructure = false)
            assertCopiedMatchesAllTargets(useBlocking = false, useStructure = true)
        }

    @Test
    fun `event copying handles completed window strings materialized pipe strings and cached indefinite strings`(): Unit =
        runBlocking {
            val longBytes = ByteArray(40) { (it + 10).toByte() }
            val longText = "window-completed-text-payload-0123456789"
            val definitePair =
                Cbor.DEFAULT.encodeToByteArray(
                    CborArray(
                        mutableListOf(
                            CborByteString(longBytes),
                            CborTextString(longText),
                            CborByteString(longBytes),
                            CborTextString(longText),
                        ),
                    ),
                )

            // 1. Definite strings completed in-window via skipChildren* and readCurrentDataItem*
            val copiedFromWindow =
                CborGenerator.toByteArray(chunkSize = 16) {
                    CborParser.fromBytes(definitePair).use { parser ->
                        assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
                        copyCurrentEventBlocking(parser)

                        assertEquals(CborTokenType.BYTE_STRING, parser.nextTokenBlocking())
                        parser.skipChildrenBlocking()
                        copyCurrentEventBlocking(parser)

                        assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                        parser.skipChildrenBlocking()
                        copyCurrentStructureBlocking(parser)

                        assertEquals(CborTokenType.BYTE_STRING, parser.nextTokenBlocking())
                        parser.readCurrentDataItemBlocking()
                        copyCurrentStructureBlocking(parser)

                        assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                        parser.readCurrentDataItemBlocking()
                        copyCurrentEventBlocking(parser)

                        assertEquals(CborTokenType.END_ARRAY, parser.nextTokenBlocking())
                        copyCurrentEventBlocking(parser)
                    }
                }
            assertContentEquals(definitePair, copiedFromWindow)

            // Pipe-backed readCurrentDataItem (cachedMaterializedString) followed by copyCurrentEvent
            val pipeIn = CborBytePipe(32L)
            val pipeOut = CborBytePipe(256L)
            coroutineScope {
                val writer =
                    launch {
                        var off = 0
                        while (off < definitePair.size) {
                            val step = minOf(15, definitePair.size - off)
                            pipeIn.write(definitePair, off, step)
                            off += step
                        }
                        pipeIn.close()
                    }
                CborGenerator(pipeOut, chunkSize = 16, closePipeOnClose = true).use { gen ->
                    CborParser(pipeIn).use { parser ->
                        assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                        gen.copyCurrentEvent(parser)
                        repeat(4) {
                            parser.nextToken()
                            parser.readCurrentDataItem()
                            gen.copyCurrentEvent(parser)
                        }
                        assertEquals(CborTokenType.END_ARRAY, parser.nextToken())
                        gen.copyCurrentEvent(parser)
                        gen.flush()
                    }
                }
                writer.join()
            }
            val pipeCopied = ByteArray(pipeOut.unreadBytes.toInt())
            pipeOut.readAvailable(pipeCopied)
            assertContentEquals(definitePair, pipeCopied)

            // 2. Cached indefinite strings: non-empty, empty (5fff / 7fff without empty chunk), definiteLengthsOnly, and bignum tags
            // Array of: (_ h'0102', h'03'), (_ ), (_ "he", "llo"), (_ ), 2((_ h'00', h'05')), 3((_ h'0000', h'05')), 2((_ ))
            val indefFixtureHex =
                "87" +
                    "5f4201024103ff" +
                    "5fff" +
                    "7f626865636c6c6fff" +
                    "7fff" +
                    "c25f41004105ff" +
                    "c35f4200004105ff" +
                    "c25fff"
            val indefFixture = indefFixtureHex.hexToByteArray()

            // 2a. definiteLengthsOnly = false, normalizeBignums = false -> preserves indefinite framing & exact 5fff / 7fff
            val copiedIndefSync =
                CborGenerator.toByteArray(CborEncoderConfig.DEFAULT, chunkSize = 16) {
                    CborParser.fromBytes(indefFixture).use { parser ->
                        assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
                        copyCurrentEventBlocking(parser)

                        assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, parser.nextTokenBlocking())
                        assertContentEquals(byteArrayOf(1, 2, 3), parser.readBytesBlocking())
                        assertEquals(CborTokenType.END_INDEFINITE_BYTE_STRING, parser.currentToken)
                        copyCurrentEventBlocking(parser)

                        assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, parser.nextTokenBlocking())
                        assertContentEquals(byteArrayOf(), parser.readBytesBlocking())
                        assertEquals(CborTokenType.END_INDEFINITE_BYTE_STRING, parser.currentToken)
                        copyCurrentStructureBlocking(parser)

                        assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, parser.nextTokenBlocking())
                        assertEquals("hello", parser.readTextBlocking())
                        assertEquals(CborTokenType.END_INDEFINITE_TEXT_STRING, parser.currentToken)
                        copyCurrentEventBlocking(parser)

                        assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, parser.nextTokenBlocking())
                        assertEquals("", parser.readTextBlocking())
                        assertEquals(CborTokenType.END_INDEFINITE_TEXT_STRING, parser.currentToken)
                        copyCurrentStructureBlocking(parser)

                        repeat(3) {
                            assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
                            copyCurrentEventBlocking(parser)
                            assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, parser.nextTokenBlocking())
                            parser.readBytesBlocking()
                            copyCurrentEventBlocking(parser)
                        }

                        assertEquals(CborTokenType.END_ARRAY, parser.nextTokenBlocking())
                        copyCurrentEventBlocking(parser)
                    }
                }
            assertEquals(
                "87" +
                    "5f43010203ff" +
                    "5fff" +
                    "7f6568656c6c6fff" +
                    "7fff" +
                    "c25f420005ff" +
                    "c35f43000005ff" +
                    "c25fff",
                copiedIndefSync.toHexString(),
            )

            // 2b. normalizeBignums = true with definiteLengthsOnly = false (suspend path over CborChannel)
            val normIndefConfig = CborEncoderConfig(normalizeBignums = true, definiteLengthsOnly = false)
            val normChannel = CborChannel(256L, encoderConfig = normIndefConfig)
            normChannel.generator(chunkSize = 16).use { gen ->
                val pIn = CborBytePipe(64L)
                pIn.write(indefFixture)
                pIn.close()
                CborParser(pIn).use { parser ->
                    assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                    gen.copyCurrentEvent(parser)

                    assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, parser.nextToken())
                    parser.readBytes()
                    gen.copyCurrentEvent(parser)

                    assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, parser.nextToken())
                    parser.readBytes()
                    gen.copyCurrentStructure(parser)

                    assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, parser.nextToken())
                    parser.readText()
                    gen.copyCurrentEvent(parser)

                    assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, parser.nextToken())
                    parser.readText()
                    gen.copyCurrentStructure(parser)

                    repeat(3) {
                        assertEquals(CborTokenType.TAG, parser.nextToken())
                        gen.copyCurrentEvent(parser)
                        assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, parser.nextToken())
                        parser.readBytes()
                        gen.copyCurrentEvent(parser)
                    }

                    assertEquals(CborTokenType.END_ARRAY, parser.nextToken())
                    gen.copyCurrentEvent(parser)
                    gen.flush()
                }
            }
            normChannel.close()
            val normDecoded = normChannel.readFull() as CborArray
            assertEquals(CborInteger(5L), normDecoded[4])
            assertEquals(CborInteger(-6L), normDecoded[5])
            assertEquals(CborInteger(0L), normDecoded[6])

            // 2c. definiteLengthsOnly = true + normalizeBignums = true (CORE_DETERMINISTIC)
            val copiedDet =
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC, chunkSize = 16) {
                    CborParser.fromBytes(indefFixture).use { parser ->
                        assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
                        copyCurrentEventBlocking(parser)

                        assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, parser.nextTokenBlocking())
                        parser.readBytesBlocking()
                        copyCurrentEventBlocking(parser)

                        assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, parser.nextTokenBlocking())
                        parser.readBytesBlocking()
                        copyCurrentEventBlocking(parser)

                        assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, parser.nextTokenBlocking())
                        parser.readTextBlocking()
                        copyCurrentEventBlocking(parser)

                        assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, parser.nextTokenBlocking())
                        parser.readTextBlocking()
                        copyCurrentEventBlocking(parser)

                        repeat(3) {
                            assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
                            copyCurrentEventBlocking(parser)
                            assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, parser.nextTokenBlocking())
                            parser.readBytesBlocking()
                            copyCurrentEventBlocking(parser)
                        }

                        assertEquals(CborTokenType.END_ARRAY, parser.nextTokenBlocking())
                        copyCurrentEventBlocking(parser)
                    }
                }
            assertEquals("8743010203406568656c6c6f60052500", copiedDet.toHexString())

            // 2d. Unmatched END_INDEFINITE_*_STRING without cached payload still throws CborException
            CborParser.fromBytes("5fff7fff".hexToByteArray()).use { parser ->
                assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, parser.nextTokenBlocking())
                assertEquals(CborTokenType.END_INDEFINITE_BYTE_STRING, parser.nextTokenBlocking())
                CborGenerator.forByteArray().use { gen ->
                    assertFailsWith<CborException> { gen.copyCurrentEventBlocking(parser) }
                    assertFailsWith<CborException> { gen.copyCurrentEvent(parser) }
                }
                assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, parser.nextTokenBlocking())
                assertEquals(CborTokenType.END_INDEFINITE_TEXT_STRING, parser.nextTokenBlocking())
                CborGenerator.forByteArray().use { gen ->
                    assertFailsWith<CborException> { gen.copyCurrentEventBlocking(parser) }
                    assertFailsWith<CborException> { gen.copyCurrentEvent(parser) }
                }
            }
        }

    @Test
    fun `generator preserves map key metadata for long copied text keys cached indefinite keys and canonical modes`(): Unit =
        runBlocking {
            val longKey = "copied_map_key_24_chars_" // 24 bytes > chunkSize 16 and <= 32 simple-identifier path limit
            val indefKeyHex = "7f63696e64645f6b6579ff" // (_ "ind", "_key") -> "ind_key"
            // Map of 3 entries: { longKey: 1, (_ "ind", "_key"): 2, 42: 3 }
            val sourceMapBytes =
                byteArrayOf(0xa3.toByte()) +
                    Cbor.DEFAULT.encodeToByteArray(CborTextString(longKey)) +
                    byteArrayOf(0x01) +
                    indefKeyHex.hexToByteArray() +
                    byteArrayOf(0x02, 0x18, 42, 0x03)

            val configs =
                listOf(
                    CborEncoderConfig.DEFAULT,
                    CborEncoderConfig(allowDuplicateMapKeys = true),
                    CborEncoderConfig.CORE_DETERMINISTIC,
                    CborEncoderConfig.LENGTH_FIRST_CANONICAL,
                    CborEncoderConfig(canonicalMode = CanonicalMode.CORE_DETERMINISTIC, definiteLengthsOnly = false),
                )

            for (cfg in configs) {
                for (useBlocking in listOf(true, false)) {
                    val out = ByteArrayOutputStream()
                    CborGenerator.toOutputStream(out, cfg, chunkSize = 16).use { gen ->
                        CborParser.fromBytes(sourceMapBytes).use { parser ->
                            if (useBlocking) {
                                assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                                gen.copyCurrentEventBlocking(parser)

                                // Entry 1: uninspected definite text key > chunkSize (16)
                                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                                gen.copyCurrentEventBlocking(parser)
                                assertEquals(longKey, gen.currentName)
                                assertEquals(longKey, gen.writeContext.currentName)
                                assertTrue(gen.writeContext.hasCurrentName)
                                assertEquals("$.$longKey", gen.writeContext.pathAsString())
                                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                                gen.copyCurrentEventBlocking(parser)

                                // Entry 2: cached indefinite text key read via nextFieldNameBlocking()
                                assertEquals("ind_key", parser.nextFieldNameBlocking())
                                assertEquals(CborTokenType.END_INDEFINITE_TEXT_STRING, parser.currentToken)
                                gen.copyCurrentEventBlocking(parser)
                                assertEquals("ind_key", gen.currentName)
                                assertEquals("ind_key", gen.writeContext.currentName)
                                assertTrue(gen.writeContext.hasCurrentName)
                                assertEquals("$.ind_key", gen.writeContext.pathAsString())
                                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                                gen.copyCurrentEventBlocking(parser)

                                // Entry 3: integer key in canonical / allowDuplicateMapKeys / default modes
                                assertEquals("42", parser.nextFieldNameBlocking())
                                gen.copyCurrentEventBlocking(parser)
                                assertEquals("42", gen.currentName)
                                assertEquals(42L, gen.writeContext.currentFieldId)
                                assertTrue(gen.writeContext.hasCurrentFieldId)
                                assertTrue(gen.writeContext.hasCurrentName)
                                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                                gen.copyCurrentEventBlocking(parser)

                                assertEquals(CborTokenType.END_MAP, parser.nextTokenBlocking())
                                gen.copyCurrentEventBlocking(parser)
                            } else {
                                assertEquals(CborTokenType.START_MAP, parser.nextToken())
                                gen.copyCurrentEvent(parser)

                                assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                                gen.copyCurrentEvent(parser)
                                assertEquals(longKey, gen.currentName)
                                assertEquals(longKey, gen.writeContext.currentName)
                                assertTrue(gen.writeContext.hasCurrentName)
                                assertEquals("$.$longKey", gen.writeContext.pathAsString())
                                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                                gen.copyCurrentEvent(parser)

                                assertEquals("ind_key", parser.nextFieldName())
                                assertEquals(CborTokenType.END_INDEFINITE_TEXT_STRING, parser.currentToken)
                                gen.copyCurrentEvent(parser)
                                assertEquals("ind_key", gen.currentName)
                                assertEquals("ind_key", gen.writeContext.currentName)
                                assertTrue(gen.writeContext.hasCurrentName)
                                assertEquals("$.ind_key", gen.writeContext.pathAsString())
                                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                                gen.copyCurrentEvent(parser)

                                assertEquals("42", parser.nextFieldName())
                                gen.copyCurrentEvent(parser)
                                assertEquals("42", gen.currentName)
                                assertEquals(42L, gen.writeContext.currentFieldId)
                                assertTrue(gen.writeContext.hasCurrentFieldId)
                                assertTrue(gen.writeContext.hasCurrentName)
                                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                                gen.copyCurrentEvent(parser)

                                assertEquals(CborTokenType.END_MAP, parser.nextToken())
                                gen.copyCurrentEvent(parser)
                                gen.flush()
                            }
                        }
                    }
                    val decoded = Cbor.decodeFull(out.toByteArray()) as CborMap
                    assertEquals(1, decoded.getInt(longKey))
                    assertEquals(2, decoded.getInt("ind_key"))
                    assertEquals(3, decoded.getInt(42L))
                }

                // Direct writeTextString / writeLong / writeDataItem key metadata in canonical and duplicate-allowed modes
                val directBytes =
                    CborGenerator.toByteArray(cfg, chunkSize = 16) {
                        writeStartMapBlocking(3)
                        writeTextStringBlocking("alpha")
                        assertEquals("alpha", currentName)
                        assertEquals("$.alpha", writeContext.pathAsString())
                        writeLongBlocking(10L)

                        writeLongBlocking(-7L)
                        assertEquals("-7", currentName)
                        assertEquals(-7L, writeContext.currentFieldId)
                        writeLongBlocking(20L)

                        writeDataItemBlocking(CborTextString("omega"))
                        assertEquals("omega", currentName)
                        assertEquals("$.omega", writeContext.pathAsString())
                        writeLongBlocking(30L)
                        writeEndMapBlocking()
                    }
                val directDecoded = Cbor.decodeFull(directBytes) as CborMap
                assertEquals(10, directDecoded.getInt("alpha"))
                assertEquals(20, directDecoded.getInt(-7L))
                assertEquals(30, directDecoded.getInt("omega"))
            }
        }

    @Test
    fun `writeDataItem rejects tagged items and indefinite chunks inside open indefinite strings when retainParsedSlices is true`() {
        // Parse wire-backed items so item.cbor != null and CborEncoderConfig.DEFAULT.retainParsedSlices == true
        val wireTaggedBytes = Cbor.decodeFull("d818420102".hexToByteArray()) // 24(h'0102')
        val wireIndefBytes = Cbor.decodeFull("5f41014102ff".hexToByteArray()) // (_ h'01', h'02')
        val wireDefBytes = Cbor.decodeFull("420304".hexToByteArray()) // h'0304'

        val wireTaggedText = Cbor.decodeFull(Cbor.DEFAULT.encodeToByteArray(CborTextString("2026-01-01T00:00:00Z", tag = CborTag(0L))))
        val wireIndefText = Cbor.decodeFull("7f61616162ff".hexToByteArray()) // (_ "a", "b")
        val wireDefText = Cbor.decodeFull("626f6b".hexToByteArray()) // "ok"

        assertNotNull(Cbor.rawSliceOrNull(wireTaggedBytes))
        assertNotNull(Cbor.rawSliceOrNull(wireIndefBytes))
        assertNotNull(Cbor.rawSliceOrNull(wireTaggedText))
        assertNotNull(Cbor.rawSliceOrNull(wireIndefText))

        CborGenerator.forByteArray(CborEncoderConfig.DEFAULT).use { gen ->
            gen.writeStartIndefiniteByteStringBlocking()
            assertFailsWith<CborException> { gen.writeDataItemBlocking(wireTaggedBytes) }
            assertFailsWith<CborException> { gen.writeDataItemBlocking(wireIndefBytes) }
            assertFailsWith<CborException> { gen.writeDataItemBlocking(wireDefText) }
            gen.writeDataItemBlocking(wireDefBytes)
            gen.writeEndIndefiniteByteStringBlocking()
            assertContentEquals(byteArrayOf(3, 4), (Cbor.decodeFull(gen.toByteArray()) as CborByteString).toByteArray())
        }

        CborGenerator.forByteArray(CborEncoderConfig.DEFAULT).use { gen ->
            gen.writeStartIndefiniteTextStringBlocking()
            assertFailsWith<CborException> { gen.writeDataItemBlocking(wireTaggedText) }
            assertFailsWith<CborException> { gen.writeDataItemBlocking(wireIndefText) }
            assertFailsWith<CborException> { gen.writeDataItemBlocking(wireDefBytes) }
            gen.writeDataItemBlocking(wireDefText)
            gen.writeEndIndefiniteTextStringBlocking()
            assertEquals("ok", (Cbor.decodeFull(gen.toByteArray()) as CborTextString).value)
        }
    }

    @Test
    fun `CborParser implements Closeable and reads zero-copy ByteArray slices without CborBytePipe`() {
        val inner =
            Cbor.DEFAULT.encodeToByteArray(
                cborArray {
                    add("abc")
                    add("xyz")
                }
            )
        val backing = ByteArray(5 + inner.size + 4) { 0xff.toByte() }
        inner.copyInto(backing, destinationOffset = 5)

        // Bounds validation
        assertFailsWith<IllegalArgumentException> { CborParser.fromBytes(backing, -1, 2) }
        assertFailsWith<IllegalArgumentException> { CborParser.fromBytes(backing, 5, -1) }
        assertFailsWith<IllegalArgumentException> { CborParser.fromBytes(backing, 5, backing.size) }

        val closeableRef: Closeable = CborParser.fromBytes(backing, 5, inner.size)
        assertFalse((closeableRef as CborParser).isClosed)

        closeableRef.use { parser ->
            assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
            assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
            assertEquals("abc", parser.readTextBlocking())

            // Mutate the second string's payload byte in `backing` BEFORE reading it to prove zero-copy!
            // Layout of ["abc", "xyz"]: 82 (1B) + 63 61 62 63 (4B) + 63 78 79 7a (4B) -> 'x' is at inner[6] == backing[11]
            assertEquals('x'.code.toByte(), backing[11])
            backing[11] = 'Q'.code.toByte()

            assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
            assertEquals("Qyz", parser.readTextBlocking())
            assertEquals(CborTokenType.END_ARRAY, parser.nextTokenBlocking())
            assertNull(parser.nextTokenBlocking())
        }
        assertTrue(closeableRef.isClosed)
        assertNull(closeableRef.nextTokenBlocking())
        assertNull(closeableRef.readDataItemOrNullBlocking())

        // Also test ByteBuffer slice factory (heap with non-zero position/limit and direct ByteBuffer)
        val heapBuf = ByteBuffer.wrap(backing, 5, inner.size)
        CborParser.fromBuffer(heapBuf).use { p ->
            assertEquals(backing.size - 4, heapBuf.position())
            val item = p.readDataItemBlocking() as CborArray
            assertEquals("Qyz", (item[1] as CborTextString).value)
        }
        val directBuf = ByteBuffer.allocateDirect(inner.size)
        directBuf.put(inner).flip()
        CborParser.fromBuffer(directBuf).use { p ->
            val item = p.readDataItemBlocking() as CborArray
            assertEquals("abc", (item[0] as CborTextString).value)
        }

        // Read-only heap ByteBuffer also parses zero-copy without cloning into a temporary ByteArray
        val roBacking = ByteArray(5 + inner.size + 4) { 0xee.toByte() }
        inner.copyInto(roBacking, destinationOffset = 5)
        val roHeapBuf = ByteBuffer.wrap(roBacking, 5, inner.size).asReadOnlyBuffer()
        Cbor.DEFAULT.createParser(roHeapBuf).use { p ->
            assertEquals(roBacking.size - 4, roHeapBuf.position())
            assertEquals(CborTokenType.START_ARRAY, p.nextTokenBlocking())
            assertEquals(CborTokenType.TEXT_STRING, p.nextTokenBlocking())
            assertEquals("abc", p.readTextBlocking())
            roBacking[11] = 'Z'.code.toByte()
            assertEquals(CborTokenType.TEXT_STRING, p.nextTokenBlocking())
            assertEquals("Zyz", p.readTextBlocking())
            assertEquals(CborTokenType.END_ARRAY, p.nextTokenBlocking())
            assertNull(p.nextTokenBlocking())
        }
    }

    @Test
    fun `CborParser skipChildren advances across TAG chains wrapping scalars strings and containers`() {
        val encoded =
            CborGenerator.toByteArray {
                writeStartMapBlocking(6)
                writeFieldNameBlocking("taggedInt")
                writeTagBlocking(1L)
                writeLongBlocking(1_700_000_000L)

                writeFieldNameBlocking("taggedDefText")
                writeTagBlocking(0L)
                writeTextStringBlocking("2026-01-01T00:00:00Z")

                writeFieldNameBlocking("taggedIndefBytes")
                writeTagBlocking(24L)
                writeStartIndefiniteByteStringBlocking()
                writeByteStringBlocking(byteArrayOf(1, 2))
                writeByteStringBlocking(byteArrayOf(3))
                writeEndIndefiniteByteStringBlocking()

                writeFieldNameBlocking("doubleTaggedContainer")
                writeTagBlocking(55799L)
                writeTagBlocking(258L)
                writeStartArrayBlocking(3)
                writeIntBlocking(10)
                writeStartMapBlocking(1)
                writeFieldNameBlocking("nested")
                writeTextStringBlocking("ignored")
                writeEndMapBlocking()
                writeStartArrayBlocking(0)
                writeEndArrayBlocking()
                writeEndArrayBlocking()

                writeFieldNameBlocking("taggedEmptyMap")
                writeTagBlocking(259L)
                writeStartMapBlocking(0)
                writeEndMapBlocking()

                writeFieldNameBlocking("kept")
                writeTextStringBlocking("targetValue")
                writeEndMapBlocking()
            }

        CborParser.fromBytes(encoded).use { parser ->
            assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
            var foundKept: String? = null
            while (true) {
                val field = parser.nextFieldNameBlocking() ?: break
                val valTok = parser.nextTokenBlocking()
                assertNotNull(valTok)
                if (field == "kept") {
                    foundKept = parser.readTextBlocking()
                } else {
                    assertEquals(CborTokenType.TAG, valTok)
                    parser.skipChildrenBlocking()
                }
            }
            assertEquals(CborTokenType.END_MAP, parser.currentToken)
            assertEquals("targetValue", foundKept)
            assertNull(parser.nextTokenBlocking())
        }
    }

    @Test
    fun `CborParser retains active tag chains on enclosed values and caches readText and readBytes per token`(): Unit =
        runBlocking {
            val encoded =
                CborGenerator.toByteArray {
                    writeStartArrayBlocking(5)
                    // 0: Double-tagged definite text string
                    writeTagBlocking(55799L)
                    writeTagBlocking(0L)
                    writeTextStringBlocking("2026-05-01T12:00:00Z")
                    // 1: Single-tagged indefinite byte string
                    writeTagBlocking(24L)
                    writeStartIndefiniteByteStringBlocking()
                    writeByteStringBlocking(byteArrayOf(0x01, 0x02))
                    writeByteStringBlocking(byteArrayOf(0x03))
                    writeEndIndefiniteByteStringBlocking()
                    // 2: Max unsigned 64-bit tag (-1L bits == ULong.MAX_VALUE) wrapping definite array
                    writeTagBlocking(-1L)
                    writeStartArrayBlocking(1)
                    writeIntBlocking(77)
                    writeEndArrayBlocking()
                    // 3: Indefinite text string
                    writeTagBlocking(32L)
                    writeStartIndefiniteTextStringBlocking()
                    writeTextStringBlocking("https://")
                    writeTextStringBlocking("example.com")
                    writeEndIndefiniteTextStringBlocking()
                    // 4: Untagged byte string
                    writeByteStringBlocking(byteArrayOf(9, 8, 7))
                    writeEndArrayBlocking()
                }

            CborParser.fromBytes(encoded).use { p ->
                assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                assertFalse(p.hasCurrentTag)
                assertEquals(emptyList(), p.currentTags)

                // Item 0: 55799(0("2026-05-01T12:00:00Z"))
                assertEquals(CborTokenType.TAG, p.nextToken())
                assertTrue(p.hasCurrentTag)
                assertEquals(55799uL, p.tagValue)
                assertEquals(listOf(55799L), p.currentTags)

                assertEquals(CborTokenType.TAG, p.nextToken())
                assertEquals(0uL, p.tagValue)
                assertEquals(listOf(55799L, 0L), p.currentTags)

                assertEquals(CborTokenType.TEXT_STRING, p.nextToken())
                // Active tag chain retained on enclosed TEXT_STRING token!
                assertTrue(p.hasCurrentTag)
                assertEquals(0uL, p.tagValue)
                assertEquals(0L, p.tagLongValue)
                assertEquals(listOf(55799L, 0L), p.currentTags)
                assertEquals(listOf(55799uL, 0uL), p.currentULongTags)

                // Idempotent readText() calls
                val t1 = p.readText()
                val t2 = p.readText()
                val t3 = p.readTextBlocking()
                assertEquals("2026-05-01T12:00:00Z", t1)
                assertSame(t1, t2)
                assertSame(t1, t3)
                assertEquals(listOf(55799L, 0L), p.currentTags)

                // Item 1: 24((_ h'0102', h'03'))
                assertEquals(CborTokenType.TAG, p.nextToken())
                assertFalse(p.hasCachedText(), "Advancing nextToken() must clear cachedText")
                assertEquals(listOf(24L), p.currentTags)
                assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, p.nextToken())
                assertEquals(24uL, p.tagValue)
                assertEquals(listOf(24L), p.currentTags)

                val b1 = p.readBytes()
                val b2 = p.readBytes()
                assertContentEquals(byteArrayOf(1, 2, 3), b1)
                assertSame(b1, b2)
                assertEquals(listOf(24L), p.currentTags)

                // Item 2: ULong.MAX_VALUE([77])
                assertEquals(CborTokenType.TAG, p.nextToken())
                assertFalse(p.hasCachedBytes(), "Advancing nextToken() must clear cachedBytes")
                assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                assertTrue(p.hasCurrentTag)
                assertEquals(ULong.MAX_VALUE, p.tagValue)
                assertEquals(-1L, p.tagLongValue)
                assertEquals(listOf(-1L), p.currentTags)
                assertEquals(listOf(ULong.MAX_VALUE), p.currentULongTags)

                // Inside the array: tags of the enclosing START_ARRAY must NOT leak to child elements!
                assertEquals(CborTokenType.UNSIGNED_INTEGER, p.nextToken())
                assertFalse(p.hasCurrentTag)
                assertEquals(emptyList(), p.currentTags)
                assertEquals(77, p.intValue)
                assertEquals(CborTokenType.END_ARRAY, p.nextToken())

                // Item 3: 32((_ "https://", "example.com"))
                assertEquals(CborTokenType.TAG, p.nextToken())
                assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, p.nextToken())
                assertEquals(32uL, p.tagValue)
                val url1 = p.readText()
                val url2 = p.readText()
                assertEquals("https://example.com", url1)
                assertSame(url1, url2)
                assertEquals(32uL, p.tagValue)

                // Item 4: untagged definite byte string
                assertEquals(CborTokenType.BYTE_STRING, p.nextToken())
                assertFalse(p.hasCurrentTag)
                assertEquals(emptyList(), p.currentTags)
                val raw1 = p.readBytesBlocking()
                val raw2 = p.readBytesBlocking()
                assertContentEquals(byteArrayOf(9, 8, 7), raw1)
                assertSame(raw1, raw2)

                assertEquals(CborTokenType.END_ARRAY, p.nextToken())
                assertFalse(p.hasCachedBytes())
                assertNull(p.nextToken())
            }
        }

    @Test
    fun `CborReadContext exposes currentName expectedLength remainingExpectedLength and clean mixed EOF`(): Unit =
        runBlocking {
            val encoded =
                CborGenerator.toByteArray {
                    writeStartMapBlocking(3)
                    writeFieldNameBlocking("arr")
                    writeStartArrayBlocking(2)
                    writeIntBlocking(10)
                    writeIntBlocking(20)
                    writeEndArrayBlocking()
                    writeFieldIdBlocking(-5L)
                    writeTextStringBlocking("negIdVal")
                    writeFieldNameBlocking("skippedReadTextKey")
                    writeBooleanBlocking(true)
                    writeEndMapBlocking()
                }

            CborParser.fromBytes(encoded).use { p ->
                assertTrue(p.readContext.inRoot)
                assertEquals(-1L, p.expectedLength)
                assertEquals(-1L, p.remainingExpectedLength)

                assertEquals(CborTokenType.START_MAP, p.nextToken())
                assertTrue(p.readContext.inMap)
                assertEquals(3L, p.expectedLength)
                assertEquals(3L, p.remainingExpectedLength)
                assertNull(p.currentName)

                // 1. nextFieldName -> "arr", value is START_ARRAY [10, 20]
                assertEquals("arr", p.nextFieldName())
                assertEquals("arr", p.currentName)
                assertEquals("arr", p.readContext.currentName)
                assertEquals(3L, p.remainingExpectedLength)

                assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                // On START_ARRAY, parser.currentName returns parent map's currentName ("arr")!
                assertEquals("arr", p.currentName)
                assertTrue(p.readContext.inArray)
                assertEquals(2L, p.expectedLength)
                assertEquals(2L, p.remainingExpectedLength)

                assertEquals(CborTokenType.UNSIGNED_INTEGER, p.nextToken())
                assertNull(p.currentName) // Inside array element, currentName is null
                assertEquals("arr", p.readContext.parent?.currentName)
                assertEquals(1L, p.remainingExpectedLength)

                assertEquals(CborTokenType.UNSIGNED_INTEGER, p.nextToken())
                assertEquals(0L, p.remainingExpectedLength)
                assertEquals(CborTokenType.END_ARRAY, p.nextToken())
                assertEquals(2L, p.remainingExpectedLength)

                // 2. Integer key -5 via nextFieldName
                assertEquals("-5", p.nextFieldName())
                assertEquals("-5", p.currentName)
                assertTrue(p.readContext.hasCurrentFieldId)
                assertEquals(-5L, p.readContext.currentFieldId)
                assertEquals(CborTokenType.TEXT_STRING, p.nextToken())
                assertEquals("-5", p.currentName)
                assertEquals("negIdVal", p.readText())
                assertEquals(1L, p.remainingExpectedLength)

                // 3. Manual nextToken() skipping readText() on key and inspecting currentName on key & value!
                assertEquals(CborTokenType.TEXT_STRING, p.nextToken())
                // Do NOT call readText() on key; advance directly to boolean value
                assertEquals(CborTokenType.SIMPLE_VALUE, p.nextToken())
                assertEquals("skippedReadTextKey", p.currentName)
                assertTrue(p.booleanValue)
                assertEquals(0L, p.remainingExpectedLength)

                assertNull(p.nextFieldName())
                assertEquals(CborTokenType.END_MAP, p.currentToken)
                assertNull(p.nextToken())
            }

            // Mixed nextToken() + readDataItem() + readDataItemOrNull() preserves definite scope boundaries until END tokens
            val nestedDefinite = Cbor.DEFAULT.encodeToByteArray(cborArray { add(cborMap { put("x", cborArray { add(99) }) }) })
            CborParser.fromBytes(nestedDefinite).use { p ->
                assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                assertEquals(CborTokenType.START_MAP, p.nextToken())
                assertEquals("x", p.nextFieldName())
                assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                assertEquals(CborInteger(99L), p.readDataItem())

                // Exhausted open definite frames reject readDataItem / readDataItemOrNull without popping depth
                assertFailsWith<CborException> { p.readDataItem() }
                assertFailsWith<CborException> { p.readDataItemOrNull() }
                assertEquals(3, p.nestingDepth)
                assertEquals(CborTokenType.END_ARRAY, p.nextToken())
                assertEquals(2, p.nestingDepth)

                assertFailsWith<CborException> { p.readDataItem() }
                assertFailsWith<CborException> { p.readDataItemOrNull() }
                assertEquals(2, p.nestingDepth)
                assertEquals(CborTokenType.END_MAP, p.nextToken())
                assertEquals(1, p.nestingDepth)

                assertFailsWith<CborException> { p.readDataItem() }
                assertFailsWith<CborException> { p.readDataItemOrNull() }
                assertEquals(1, p.nestingDepth)
                assertEquals(CborTokenType.END_ARRAY, p.nextToken())
                assertEquals(0, p.nestingDepth)

                assertNull(p.readDataItemOrNull())
                assertFailsWith<CborException> { p.readDataItem() }
                assertEquals(0, p.nestingDepth)
                assertTrue(p.readContext.inRoot)
            }

            // Same mixed definite boundary + root EOF test on pipe-backed CborParser
            val pipe = CborBytePipe(64L)
            pipe.write(nestedDefinite)
            pipe.close()
            CborParser(pipe).use { p ->
                assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                assertEquals(CborTokenType.START_MAP, p.nextToken())
                assertEquals("x", p.nextFieldName())
                assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                assertEquals(CborInteger(99L), p.readDataItem())

                assertFailsWith<CborException> { p.readDataItem() }
                assertFailsWith<CborException> { p.readDataItemOrNull() }
                assertEquals(3, p.nestingDepth)
                assertEquals(CborTokenType.END_ARRAY, p.nextToken())
                assertFailsWith<CborException> { p.readDataItemOrNull() }
                assertEquals(2, p.nestingDepth)
                assertEquals(CborTokenType.END_MAP, p.nextToken())
                assertFailsWith<CborException> { p.readDataItemOrNull() }
                assertEquals(1, p.nestingDepth)
                assertEquals(CborTokenType.END_ARRAY, p.nextToken())

                assertNull(p.readDataItemOrNull())
                assertFailsWith<CborException> { p.readDataItem() }
                assertEquals(0, p.nestingDepth)
            }
        }

    @Test
    fun `zero-copy buffer and embedded Tag 24 decoders share backing slices preserve cursors on error and read sparse above 2 GiB files`(
        @TempDir tempDir: Path,
    ) {
        // Definite Tag 24 wrapping an inner definite byte string: d8 18 45 (44 11 22 33 44)
        val innerBstrWire = "4411223344".hexToByteArray()
        val tag24Wire = "d818454411223344".hexToByteArray()
        val trailingWire = "626f6b".hexToByteArray() // "ok"

        // 1. LongByteBuffer decodeFull, decodeFirst, decodeSequence, and CborEmbedded.decode share backing slice
        val lbbBacking = byteArrayOf(0xaa.toByte(), 0xbb.toByte()) + tag24Wire + trailingWire
        val lbb = LongByteBuffer.wrap(lbbBacking).apply { position(2L) }
        val outerFromLbb = Cbor.decodeFirst(lbb) as CborByteString
        assertEquals(2L + tag24Wire.size, lbb.position())
        val innerFromEmbedded = CborEmbedded.decode(outerFromLbb) as CborByteString
        assertContentEquals(byteArrayOf(0x11, 0x22, 0x33, 0x44), innerFromEmbedded.toByteArray())
        // Mutating caller backing array reflects directly in both outer and embedded decoded byte strings
        lbbBacking[2 + 4] = 0x77
        assertEquals(0x77.toByte(), innerFromEmbedded.toByteArray()[0])
        lbbBacking[2 + 4] = 0x11
        assertEquals(CborTextString("ok"), Cbor.decodeFull(lbb))
        assertFalse(lbb.hasRemaining())

        // Sequence decode shares backing slices and leaves position untouched on mid-sequence error
        val seqBacking = byteArrayOf(0xcc.toByte()) + tag24Wire + innerBstrWire
        val seqBuf = LongByteBuffer.wrap(seqBacking).apply { position(1L) }
        val seqItems = Cbor.decodeSequence(seqBuf)
        assertEquals(2, seqItems.size)
        assertEquals(seqBacking.size.toLong(), seqBuf.position())
        val embeddedSeqBacking = "d81846420102420304".hexToByteArray() // 24(h'420102420304') -> two bstrs
        val embeddedSeqOuter = Cbor.decodeFull(LongByteBuffer.wrap(embeddedSeqBacking))
        val embeddedSeq = CborEmbedded.decodeSequence(embeddedSeqOuter)
        assertEquals(2, embeddedSeq.size)
        embeddedSeqBacking[5] = 0x7f
        assertEquals(0x7f.toByte(), (embeddedSeq[0] as CborByteString).toByteArray()[1])

        val badSeqBuf = LongByteBuffer.wrap(byteArrayOf(0xdd.toByte(), 0x01, 0x18)).apply { position(1L) }
        assertFailsWith<CborException> { Cbor.decodeSequence(badSeqBuf) }
        assertEquals(1L, badSeqBuf.position())

        // 2. Writable heap, read-only heap, and direct ByteBuffers share backing memory without copying
        val roBacking = byteArrayOf(0xee.toByte()) + innerBstrWire + trailingWire
        val roBb = ByteBuffer.wrap(roBacking, 1, innerBstrWire.size + trailingWire.size).asReadOnlyBuffer()
        val roDecoded = Cbor.DEFAULT.decodeFirst(roBb) as CborByteString
        assertEquals(1 + innerBstrWire.size, roBb.position())
        roBacking[2] = 0x55
        assertEquals(0x55.toByte(), roDecoded.toByteArray()[0])
        assertEquals(CborTextString("ok"), Cbor.DEFAULT.decodeFull(roBb))
        assertFalse(roBb.hasRemaining())

        val directBb = ByteBuffer.allocateDirect(1 + innerBstrWire.size + trailingWire.size)
        directBb.put(0xef.toByte()).put(innerBstrWire).put(trailingWire).flip()
        directBb.position(1)
        val directDecoded = Cbor.decodeFirst(directBb) as CborByteString
        assertEquals(1 + innerBstrWire.size, directBb.position())
        directBb.put(2, 0x66.toByte())
        assertEquals(0x66.toByte(), directDecoded.toByteArray()[0])
        assertEquals(CborTextString("ok"), Cbor.decodeFull(directBb))
        assertFalse(directBb.hasRemaining())

        // 3. Sparse >2 GiB MappedLongByteBuffer prefix decode without OutOfMemoryError + arena sharing
        val prefixBytes =
            Cbor.encodeToByteArray(
                cborArray {
                    add(42L)
                    add(byteArrayOf(0xca.toByte(), 0xfe.toByte(), 0xba.toByte(), 0xbe.toByte()))
                },
            )
        val secondItemBytes = Cbor.encodeToByteArray(CborTextString("tail"))
        val sparsePrefixPath = tempDir.resolve("sparse-prefix-over-2gib.cbor")
        val overTwoGibSize = Int.MAX_VALUE.toLong() + 65_536L
        FileChannel.open(
            sparsePrefixPath,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            StandardOpenOption.READ,
        ).use { ch ->
            ch.write(ByteBuffer.wrap(prefixBytes + secondItemBytes), 0L)
            ch.write(ByteBuffer.wrap(byteArrayOf(0x00)), overTwoGibSize - 1L)
        }

        var escapedSliceItem: CborByteString? = null
        LongByteBuffer.mapReadOnly(sparsePrefixPath).use { mapped ->
            assertEquals(overTwoGibSize, mapped.buffer.remaining())
            val first = Cbor.decodeFirst(mapped.buffer) as CborArray
            assertEquals(prefixBytes.size.toLong(), mapped.buffer.position())
            assertEquals(CborInteger(42L), first[0])
            val innerSlice = first[1] as CborByteString
            assertContentEquals(
                byteArrayOf(0xca.toByte(), 0xfe.toByte(), 0xba.toByte(), 0xbe.toByte()),
                innerSlice.toByteArray(),
            )
            escapedSliceItem = innerSlice
            assertEquals(CborTextString("tail"), Cbor.decodeFirst(mapped.buffer))
            assertEquals((prefixBytes.size + secondItemBytes.size).toLong(), mapped.buffer.position())
        }
        // Closing MappedLongByteBuffer closes the shared Arena backing the zero-copy slice
        assertFailsWith<IllegalStateException> {
            escapedSliceItem!!.toByteArray()
        }

        // 4. Sparse >2 GiB definite Tag 24 embedded byte string decodes zero-copy via CborEmbedded.decode
        val innerPayloadLen = Int.MAX_VALUE.toLong() + 32L
        val outerBstrLen = 9L + innerPayloadLen // 0x5b + 8-byte length + innerPayloadLen
        val totalTag24Size = 11L + outerBstrLen // d8 18 (2) + 5b <8B> (9) + outerBstrLen
        val sparseTag24Path = tempDir.resolve("sparse-tag24-over-2gib.cbor")
        FileChannel.open(
            sparseTag24Path,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            StandardOpenOption.READ,
        ).use { ch ->
            val header =
                ByteBuffer.allocate(21).apply {
                    put(0xd8.toByte())
                    put(0x18.toByte())
                    put(0x5b.toByte())
                    putLong(outerBstrLen)
                    put(0x5b.toByte())
                    putLong(innerPayloadLen)
                    put(0x5a.toByte()) // first byte of inner >2 GiB byte string
                    flip()
                }
            ch.write(header, 0L)
            ch.write(ByteBuffer.wrap(byteArrayOf(0xa5.toByte())), totalTag24Size - 1L)
        }

        val unboundedCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints.UNBOUNDED)
        LongByteBuffer.mapReadOnly(sparseTag24Path).use { mapped ->
            val outerTag24 = Cbor.decodeFull(mapped.buffer, unboundedCfg) as CborByteString
            assertEquals(totalTag24Size, mapped.buffer.position())
            assertEquals(outerBstrLen, outerTag24.byteLength)

            val innerBstr = CborEmbedded.decode(outerTag24, unboundedCfg) as CborByteString
            assertEquals(innerPayloadLen, innerBstr.byteLength)
            val innerView = innerBstr.longByteBuffer
            assertEquals(0x5a.toByte(), innerView.get())
            innerView.position(innerPayloadLen - 1L)
            assertEquals(0xa5.toByte(), innerView.get())
        }
    }

    @Test
    fun `CborParser reset with LongByteBuffer rebinds heap native mapped and ByteArray sources matching fromBuffer contract`(
        @TempDir tempDir: Path,
    ) {
        val doc1 =
            Cbor.encodeToByteArray(
                cborArray {
                    add("heap")
                    add(101L)
                },
            )
        val doc2 =
            Cbor.encodeToByteArray(
                cborMap {
                    put("kind", "direct")
                    put("nested", cborArray { add(cborArray { add(7L) }) })
                },
            )
        val doc3 =
            Cbor.encodeToByteArray(
                cborArray {
                    add("mapped")
                    add(byteArrayOf(9, 8, 7, 6))
                },
            )
        val doc4 = Cbor.encodeToByteArray(CborTextString("back-to-bytes"))

        val parser = CborParser.fromBytes(ByteArray(0))

        // 1. Rebind to heap LongByteBuffer with non-zero position and limit < capacity (advances position to limit, preserves mark)
        val paddedHeap = byteArrayOf(0xaa.toByte(), 0xbb.toByte()) + doc1 + byteArrayOf(0xcc.toByte())
        val heapBuf =
            LongByteBuffer.wrap(paddedHeap).apply {
                position(2L)
                limit((2 + doc1.size).toLong())
                mark()
            }
        parser.reset(heapBuf)
        assertEquals((2 + doc1.size).toLong(), heapBuf.position)
        assertEquals((2 + doc1.size).toLong(), heapBuf.limit)
        assertEquals(2L, heapBuf.mark)
        val parsed1 = parser.readDataItemBlocking() as CborArray
        assertEquals("heap", (parsed1[0] as CborTextString).value)
        assertEquals(101L, (parsed1[1] as CborInteger).longValueExact())
        assertNull(parser.nextTokenBlocking())

        // 2. Rebind same parser to native Arena -> LongByteBuffer with custom CborDecoderConfig
        java.lang.foreign.Arena.ofConfined().use { arena ->
            val seg = arena.allocate((4 + doc2.size + 2).toLong())
            java.lang.foreign.MemorySegment.copy(
                byteArrayOf(1, 2, 3, 4) + doc2 + byteArrayOf(5, 6),
                0,
                seg,
                java.lang.foreign.ValueLayout.JAVA_BYTE,
                0L,
                4 + doc2.size + 2,
            )
            val directLbb =
                seg.asLongByteBuffer().apply {
                    position(4L)
                    limit((4 + doc2.size).toLong())
                }
            val shallowConfig =
                CborDecoderConfig(
                    maxNestingDepth = 2,
                    streamConstraints = CborStreamConstraints(maxNestingDepth = 2),
                )
            parser.reset(directLbb, shallowConfig)
            assertEquals((4 + doc2.size).toLong(), directLbb.position)
            assertEquals((4 + doc2.size).toLong(), directLbb.limit)
            assertFailsWith<CborException> {
                parser.readDataItemBlocking()
            }

            // Rewind buffer slice and rebind with sufficient depth
            directLbb.position(4L)
            parser.reset(directLbb, CborDecoderConfig.DEFAULT)
            assertEquals((4 + doc2.size).toLong(), directLbb.position)
            val parsed2 = parser.readDataItemBlocking() as CborMap
            assertEquals("direct", parsed2.getString("kind"))
            parser.close()
        }

        // 3. Rebind same parser to MappedLongByteBuffer, then close parser before closing mapped file
        val mappedFile = tempDir.resolve("parser-reset-mapped.cbor")
        java.nio.file.Files.write(mappedFile, byteArrayOf(0x55) + doc3 + byteArrayOf(0x66))
        LongByteBuffer.mapReadOnly(mappedFile).use { mapped ->
            mapped.buffer.position(1L)
            mapped.buffer.limit((1 + doc3.size).toLong())
            parser.reset(mapped.buffer)
            assertEquals((1 + doc3.size).toLong(), mapped.buffer.position)
            assertEquals((1 + doc3.size).toLong(), mapped.buffer.limit)
            assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
            assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
            assertEquals("mapped", parser.readTextBlocking())
            assertEquals(CborTokenType.BYTE_STRING, parser.nextTokenBlocking())
            assertContentEquals(byteArrayOf(9, 8, 7, 6), parser.readBytesBlocking())
            assertEquals(CborTokenType.END_ARRAY, parser.nextTokenBlocking())
            assertNull(parser.nextTokenBlocking())
            parser.close()
        }

        // 4. Rebind closed parser back to ByteArray and verify clean reuse
        parser.reset(doc4)
        assertFalse(parser.isClosed)
        assertEquals(CborTextString("back-to-bytes"), parser.readDataItemBlocking())
        parser.close()
    }

    @Test
    fun `public streaming and context classes do not expose MemorySegment or Arena in public or protected signatures`() {
        val classes =
            listOf(
                Cbor::class.java,
                CborCodec::class.java,
                CborEmbedded::class.java,
                CborGenerator::class.java,
                CborParser::class.java,
                CborWriteContext::class.java,
                CborReadContext::class.java,
                LongByteBuffer::class.java,
                MappedLongByteBuffer::class.java,
            )
        val forbiddenTypes = setOf("java.lang.foreign.MemorySegment", "java.lang.foreign.Arena")

        for (cls in classes) {
            for (ctor in cls.declaredConstructors) {
                if ((Modifier.isPublic(ctor.modifiers) || Modifier.isProtected(ctor.modifiers)) && !ctor.isSynthetic) {
                    for (param in ctor.parameterTypes) {
                        assertFalse(param.name in forbiddenTypes, "Forbidden FFM parameter ${param.name} in $ctor")
                    }
                }
            }
            for (method in cls.declaredMethods) {
                if ((Modifier.isPublic(method.modifiers) || Modifier.isProtected(method.modifiers)) && !method.isSynthetic) {
                    assertFalse(method.returnType.name in forbiddenTypes, "Forbidden FFM return ${method.returnType.name} in $method")
                    for (param in method.parameterTypes) {
                        assertFalse(param.name in forbiddenTypes, "Forbidden FFM parameter ${param.name} in $method")
                    }
                }
            }
            for (field in cls.declaredFields) {
                if ((Modifier.isPublic(field.modifiers) || Modifier.isProtected(field.modifiers)) && !field.isSynthetic) {
                    assertFalse(field.type.name in forbiddenTypes, "Forbidden FFM field ${field.type.name} in $field")
                }
            }
        }
    }
}
