package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.lang.foreign.MemorySegment
import java.math.BigInteger
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CborStreamingPipeAndTokenTest {
    @Test
    fun `failure mode 1 - item writes succeed without byte subscriber and byte-only collection never fills parser storage`(): Unit =
        runBlocking {
            // Part A: Item writes succeed without any asByteBufferFlow() subscriber
            withTimeout(5_000L) {
                val channel = CborChannel(bufferSize = 64L)
                val producer =
                    launch {
                        for (i in 0 until 50) {
                            channel.write(
                                CborMap(
                                    linkedMapOf<CborDataItem, CborDataItem>(
                                        CborTextString("idx") to CborInteger(i.toLong()),
                                        CborTextString("payload") to CborTextString("value-$i-padding-across-bounded-64b-pipe"),
                                    ),
                                ),
                            )
                        }
                        channel.close()
                    }
                val items = channel.asCborDataItemFlow().toList()
                producer.join()
                assertEquals(50, items.size)
                assertEquals(
                    CborInteger(49L),
                    (items.last() as CborMap)[CborTextString("idx")],
                )
            }

            // Part B: Byte-only collection streams megabytes through tiny channel without filling parser bytePipe
            withTimeout(10_000L) {
                val channel = CborChannel(bufferSize = 64L)
                val collectedBytes = java.io.ByteArrayOutputStream()
                val collector =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        channel.asByteBufferFlow().collect { chunk ->
                            val bytes = chunk.toByteArray()
                            collectedBytes.write(bytes)
                        }
                    }

                val totalItems = 200
                val payload = ByteArray(1_024) { (it and 0xff).toByte() }
                for (i in 0 until totalItems) {
                    channel.write(
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborInteger(i.toLong()),
                                CborByteString(LongByteBuffer.wrap(payload.copyOf())),
                            ),
                        ),
                    )
                    assertEquals(
                        0L,
                        channel.bytePipe.unreadBytes,
                        "Byte-only collection must not accumulate unread bytes in parser storage",
                    )
                }
                channel.close()
                collector.await()
                assertEquals(0L, channel.bytePipe.unreadBytes)

                // Verify streamed bytes decode cleanly back to all 200 items
                val verifyBuf = LongByteBuffer.wrap(collectedBytes.toByteArray())
                for (i in 0 until totalItems) {
                    val decoded = Cbor.decodeFirst(verifyBuf) as CborArray
                    assertEquals(CborInteger(i.toLong()), decoded[0])
                    assertContentEquals(payload, (decoded[1] as CborByteString).longByteBuffer.toByteArray())
                }
                assertFalse(verifyBuf.hasRemaining())
            }
        }

    @Test
    fun `failure mode 2 - flow-backed items and oversized structures stream through tiny 64-byte channel`(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val channel = CborChannel(bufferSize = 64L)
                val streamedArray =
                    CborArray(
                        chunked = true,
                        chunkWriterFlow =
                            flow {
                                for (i in 0 until 120) {
                                    emit(
                                        CborMap(
                                            chunked = true,
                                            chunkWriterFlow =
                                                flow {
                                                    emit(CborTextString("id") to CborInteger(i.toLong()))
                                                    emit(
                                                        CborTextString("blob") to
                                                            CborByteString(
                                                                chunked = true,
                                                                chunkWriterFlow =
                                                                    flow {
                                                                        emit(
                                                                            CborByteString(
                                                                                LongByteBuffer.wrap(
                                                                                    ByteArray(41) { (i + it).toByte() },
                                                                                ),
                                                                            ),
                                                                        )
                                                                        emit(
                                                                            CborByteString(
                                                                                LongByteBuffer.wrap(
                                                                                    ByteArray(37) { (i xor it).toByte() },
                                                                                ),
                                                                            ),
                                                                        )
                                                                    },
                                                            ),
                                                    )
                                                    emit(
                                                        CborTextString("txt") to
                                                            CborTextString(
                                                                chunked = true,
                                                                chunkWriterFlow =
                                                                    flow {
                                                                        emit(CborTextString("chunk-$i-"))
                                                                        emit(CborTextString("λ-水-\uD83D\uDE80"))
                                                                    },
                                                            ),
                                                    )
                                                },
                                        ),
                                    )
                                }
                            },
                    )

                val writer =
                    launch(Dispatchers.Default) {
                        channel.write(streamedArray)
                        channel.close()
                    }

                val parser = channel.parser()
                assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                assertTrue(parser.isCurrentIndefinite)
                var count = 0
                while (true) {
                    val tok = parser.nextToken() ?: error("Unexpected EOF")
                    if (tok == CborTokenType.END_ARRAY) break
                    assertEquals(CborTokenType.START_MAP, tok)
                    val entry = parser.readCurrentDataItem() as CborMap
                    assertEquals(CborInteger(count.toLong()), entry[CborTextString("id")])
                    val bstr = (entry[CborTextString("blob")] as CborByteString).unchunked().longByteBuffer.toByteArray()
                    assertEquals(78, bstr.size)
                    val tstr = (entry[CborTextString("txt")] as CborTextString).value
                    assertEquals("chunk-$count-λ-水-\uD83D\uDE80", tstr)
                    count++
                }
                assertEquals(120, count)
                assertNull(parser.nextToken())
                writer.join()
            }
        }

    @Test
    fun `failure mode 3 - close delivers remaining buffered chunks and completes byte and item flows deterministically`(): Unit =
        runBlocking {
            withTimeout(5_000L) {
                val pipe = CborBytePipe(capacity = 32L)
                val collected = ArrayList<ByteArray>()
                val readerJob =
                    async(Dispatchers.Default) {
                        pipe.asByteBufferFlow(maxChunkBytes = 11).collect { buf ->
                            collected.add(buf.toByteArray())
                        }
                    }

                val source = ByteArray(105) { (it * 3 + 1).toByte() }
                pipe.write(source)
                pipe.close()
                readerJob.await()

                val joined = ByteArray(collected.sumOf { it.size })
                var offset = 0
                for (part in collected) {
                    part.copyInto(joined, offset)
                    offset += part.size
                }
                assertContentEquals(source, joined)

                // Also verify CborChannel.close() completes both asByteBufferFlow() and asCborDataItemFlow()
                val channel = CborChannel(bufferSize = 48L)
                val byteFlowCollector =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        channel.asByteBufferFlow().toList()
                    }
                val itemFlowCollector =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        channel.asCborDataItemFlow().toList()
                    }

                for (i in 1..5) {
                    channel.write(CborTextString("message-$i-across-48b-ring"))
                }
                channel.close()

                val items = itemFlowCollector.await()
                val rawChunks = byteFlowCollector.await()
                assertEquals(5, items.size)
                assertTrue(rawChunks.isNotEmpty())
            }
        }

    @Test
    fun `failure mode 4 - ByteBuffer and LongByteBuffer writes advance cursors and suspend under backpressure`(): Unit =
        runBlocking {
            withTimeout(5_000L) {
                val pipe = CborBytePipe(capacity = 16L)
                val writerCompleted = AtomicBoolean(false)

                // Heap ByteBuffer with non-zero initial position & custom limit
                val backing = ByteArray(80) { it.toByte() }
                val heapBuf = ByteBuffer.wrap(backing, 10, 50) // 50 bytes [10..60)
                val writerJob =
                    launch {
                        pipe.write(heapBuf)
                        writerCompleted.set(true)
                    }

                delay(30L)
                // Pipe capacity is 16 bytes, so 50-byte write must have transferred 16 bytes and suspended!
                assertFalse(writerCompleted.get(), "Writer must suspend when 16-byte pipe is full")
                assertEquals(26, heapBuf.position(), "Caller ByteBuffer cursor must advance by 16 transferred bytes")

                val out = ByteArray(50)
                var readTotal = 0
                while (readTotal < 50) {
                    val n = pipe.readAvailable(out, readTotal, minOf(13, 50 - readTotal))
                    assertTrue(n > 0)
                    readTotal += n
                }
                writerJob.join()
                assertTrue(writerCompleted.get())
                assertEquals(60, heapBuf.position())
                assertEquals(0, heapBuf.remaining())
                assertContentEquals(backing.copyOfRange(10, 60), out)

                // Direct ByteBuffer + LongByteBuffer cursor advancement
                val direct = ByteBuffer.allocateDirect(40)
                for (i in 0 until 40) direct.put((100 + i).toByte())
                direct.position(5)
                direct.limit(35) // 30 bytes

                val lbbBytes = ByteArray(36) { (200 + it).toByte() }
                val lbb =
                    LongByteBuffer.wrap(lbbBytes).apply {
                        position(4L)
                        limit(32L) // 28 bytes
                    }

                val drainJob =
                    async(Dispatchers.Default) {
                        val acc = ByteArray(58)
                        var p = 0
                        while (p < 58) {
                            val n = pipe.readAvailable(acc, p, 58 - p)
                            if (n < 0) break
                            p += n
                        }
                        acc
                    }

                pipe.write(direct)
                assertEquals(35, direct.position())
                assertEquals(0, direct.remaining())

                pipe.write(lbb)
                assertEquals(32L, lbb.position())
                assertEquals(0L, lbb.remaining())

                pipe.close()
                val combined = drainJob.await()
                val expectedDirect = ByteArray(30) { (105 + it).toByte() }
                val expectedLbb = lbbBytes.copyOfRange(4, 32)
                assertContentEquals(expectedDirect + expectedLbb, combined)
            }
        }

    @Test
    fun `raw ByteBuffer and LongByteBuffer writes past bufferSize bypass lazyPipe in byte-only mode and serialize under writerMutex`(): Unit =
        runBlocking {
            withTimeout(15_000L) {
                // 1. Exact default-capacity check: oversized ByteBuffer and LongByteBuffer writes during byte-only collection
                val payload = Cbor.encodeToByteArray(CborByteString(ByteArray(16_385) { 0x11 }))
                val channel = CborChannel()
                val collector = async(start = CoroutineStart.UNDISPATCHED) { channel.asByteBufferFlow().toList() }
                channel.write(ByteBuffer.wrap(payload.copyOf()))
                channel.write(LongByteBuffer.wrap(payload.copyOf()))
                channel.close()
                assertEquals(0L, channel.bytePipe.unreadBytes)
                assertEquals(payload.size * 2L, collector.await().sumOf { it.remaining() })

                // 2. Tiny 64-byte channel with sliced direct ByteBuffer, sliced LongByteBuffer, and concurrent flow-backed item writes
                val tinyChannel = CborChannel(bufferSize = 64L)
                val out = java.io.ByteArrayOutputStream()
                val tinyCollector =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        tinyChannel.asByteBufferFlow().collect { chunk ->
                            out.write(chunk.toByteArray())
                        }
                    }

                val rawItemBytes = Cbor.encodeToByteArray(CborByteString(ByteArray(512) { (it * 7 + 1).toByte() }))
                val directPadded =
                    ByteBuffer.allocateDirect(rawItemBytes.size + 16).apply {
                        position(5)
                        put(rawItemBytes)
                        position(5)
                        limit(5 + rawItemBytes.size)
                    }
                val lbbPaddedBytes = ByteArray(rawItemBytes.size + 12)
                rawItemBytes.copyInto(lbbPaddedBytes, destinationOffset = 4)
                val lbbSliced =
                    LongByteBuffer.wrap(lbbPaddedBytes).apply {
                        position(4L)
                        limit(4L + rawItemBytes.size.toLong())
                    }

                tinyChannel.write(directPadded)
                assertEquals(5 + rawItemBytes.size, directPadded.position())
                assertEquals(5 + rawItemBytes.size, directPadded.limit())

                tinyChannel.write(lbbSliced)
                assertEquals(4L + rawItemBytes.size.toLong(), lbbSliced.position())
                assertEquals(4L + rawItemBytes.size.toLong(), lbbSliced.limit())
                assertFalse(tinyChannel.hasAllocatedBytePipe())

                val streamingWriters =
                    (0 until 4).map { writerId ->
                        launch(Dispatchers.Default) {
                            repeat(10) { seq ->
                                if ((writerId + seq) % 2 == 0) {
                                    tinyChannel.write(
                                        CborByteString(
                                            chunked = true,
                                            chunkWriterFlow =
                                                flow {
                                                    emit(CborByteString(ByteArray(90) { writerId.toByte() }))
                                                    emit(CborByteString(ByteArray(85) { seq.toByte() }))
                                                },
                                        ),
                                    )
                                } else {
                                    val encoded = Cbor.encodeToByteArray(CborTextString("w$writerId-s$seq-" + "z".repeat(180)))
                                    tinyChannel.write(ByteBuffer.wrap(encoded))
                                }
                            }
                        }
                    }
                for (job in streamingWriters) {
                    job.join()
                }
                assertFalse(tinyChannel.hasAllocatedBytePipe())
                tinyChannel.close()
                tinyCollector.await()
                assertEquals(0L, tinyChannel.bytePipe.unreadBytes)

                val allDecoded = Cbor.decodeSequence(out.toByteArray())
                assertEquals(2 + 4 * 10, allDecoded.size)
            }
        }

    @Test
    fun `streaming pipe and SliceParserSpec cross Int MAX_VALUE offset deterministically in fixed memory`(): Unit =
        runBlocking {
            val seedOffset = Int.MAX_VALUE.toLong() - 64L
            val elementCount = 8L
            val chunkPayloadSize = 4_096 // 8 * 4 KiB = 32 KiB (> 16 KiB pipe capacity, crossing Int.MAX_VALUE on chunk 0)
            val pipe = CborBytePipe(capacity = CborBytePipe.DEFAULT_CAPACITY)
            pipe.seedByteCountersForTest(seedOffset)

            val producer =
                launch(Dispatchers.Default) {
                    val sharedChunk = ByteArray(chunkPayloadSize) { ((it * 13 + 7) and 0xff).toByte() }
                    CborGenerator(
                        pipe = pipe,
                        config = CborEncoderConfig.DEFAULT,
                        chunkSize = 2_048,
                        closePipeOnClose = true,
                    ).use { gen ->
                        gen.writeStartArray(elementCount)
                        for (i in 0L until elementCount) {
                            gen.writeByteStringHeader(chunkPayloadSize.toLong())
                            gen.writeRawPayload(sharedChunk)
                        }
                        gen.writeEndArray()
                    }
                }

            val parser =
                CborParser(
                    pipe = pipe,
                    config = CborDecoderConfig(mapKeyTracking = MapKeyTracking.NONE),
                )
            assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
            assertEquals(seedOffset, parser.currentOffset)
            assertEquals(elementCount, parser.currentLength)

            var traversedItems = 0L
            var peakBufferedPipeBytes = 0L
            var crossedIntMaxOnToken = false
            while (true) {
                val tok = parser.nextToken() ?: error("Unexpected EOF")
                if (tok == CborTokenType.END_ARRAY) break
                assertEquals(CborTokenType.BYTE_STRING, tok)
                assertEquals(chunkPayloadSize.toLong(), parser.currentLength)
                if (parser.currentOffset > Int.MAX_VALUE.toLong()) {
                    crossedIntMaxOnToken = true
                }
                peakBufferedPipeBytes = maxOf(peakBufferedPipeBytes, pipe.unreadBytes)
                parser.skipChildren()
                traversedItems++
            }
            assertNull(parser.nextToken())
            producer.join()

            assertEquals(elementCount, traversedItems)
            assertTrue(crossedIntMaxOnToken, "Expected token start offsets to cross Int.MAX_VALUE")
            assertEquals(0L, pipe.unreadBytes)
            assertTrue(peakBufferedPipeBytes <= pipe.capacity)
            assertTrue(parser.streamOffset > Int.MAX_VALUE.toLong())
            assertEquals(pipe.totalBytesWritten, parser.streamOffset)
            assertEquals(pipe.totalBytesRead, parser.streamOffset)

            // Malformed byte past Int.MAX_VALUE on seeded pipe reports exact Long offset > Int.MAX_VALUE
            val badPipe = CborBytePipe(capacity = 64L)
            val badSeed = Int.MAX_VALUE.toLong() + 10L
            badPipe.seedByteCountersForTest(badSeed)
            badPipe.write(byteArrayOf(0x82.toByte(), 0x01, 0x1c)) // reserved additional info 28 at offset badSeed + 2
            badPipe.close()
            val pipeErr =
                assertFailsWith<CborException> {
                    CborParser(badPipe).use { it.readDataItem() }
                }
            assertEquals(badSeed + 2L, pipeErr.offset)

            // SliceParserSpec with baseOffset straddling Int.MAX_VALUE tracks exact Long offsets across tokens and errors
            val sliceBase = Int.MAX_VALUE.toLong() - 4L
            val validWire =
                Cbor.encodeToByteArray(
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborTextString("abc"), // 4 bytes -> crosses Int.MAX_VALUE
                            CborInteger(99L),
                            CborByteString(byteArrayOf(0x11, 0x22, 0x33)),
                        ),
                    ),
                )
            CborParser.fromSliceSpec(
                SliceParserSpec(segment = MemorySegment.ofArray(validWire), baseOffset = sliceBase),
                CborDecoderConfig.DEFAULT,
            ).use { sliceParser ->
                assertEquals(CborTokenType.START_ARRAY, sliceParser.nextTokenBlocking())
                assertEquals(sliceBase, sliceParser.currentOffset)
                assertEquals(CborTokenType.TEXT_STRING, sliceParser.nextTokenBlocking())
                assertEquals("abc", sliceParser.readTextBlocking())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, sliceParser.nextTokenBlocking())
                assertTrue(sliceParser.currentOffset > Int.MAX_VALUE.toLong())
                assertEquals(99L, sliceParser.longValue)
                assertEquals(CborTokenType.BYTE_STRING, sliceParser.nextTokenBlocking())
                assertContentEquals(byteArrayOf(0x11, 0x22, 0x33), sliceParser.readBytesBlocking())
                assertEquals(CborTokenType.END_ARRAY, sliceParser.nextTokenBlocking())
                assertNull(sliceParser.nextTokenBlocking())
                assertEquals(sliceBase + validWire.size.toLong(), sliceParser.streamOffset)
                assertTrue(sliceParser.streamOffset > Int.MAX_VALUE.toLong())
            }

            val badSliceWire = byteArrayOf(0x83.toByte(), 0x63, 0x61, 0x62, 0x63, 0x01, 0x1c) // invalid 0x1c at index 6
            val sliceErr =
                assertFailsWith<CborException> {
                    CborParser.fromSliceSpec(
                        SliceParserSpec(segment = MemorySegment.ofArray(badSliceWire), baseOffset = sliceBase),
                        CborDecoderConfig.DEFAULT,
                    ).use { it.readDataItemBlocking() }
                }
            assertEquals(sliceBase + 6L, sliceErr.offset)
            assertTrue(sliceErr.offset!! > Int.MAX_VALUE.toLong())
        }

    @Test
    fun `UTF-8 multi-byte code points split across pipe chunks succeed while UTF-8 split across CBOR indefinite chunks fails`(): Unit =
        runBlocking {
            val complexText = "ASCII-äöü-水漢-\uD83D\uDE80\uD83E\uDD80-end"
            val encoded = Cbor.encodeToByteArray(CborTextString(complexText))

            // Feed 1 byte at a time and 2 bytes at a time so every 2-, 3-, and 4-byte UTF-8 sequence straddles pipe refills
            for (step in listOf(1, 2, 3, 5)) {
                val pipe = CborBytePipe(capacity = 16L)
                val feeder =
                    launch {
                        var pos = 0
                        while (pos < encoded.size) {
                            val n = minOf(step, encoded.size - pos)
                            pipe.write(encoded, pos, n)
                            pos += n
                        }
                        pipe.close()
                    }
                val parser = CborParser(pipe)
                assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                assertEquals(complexText, parser.readText())
                assertNull(parser.nextToken())
                feeder.join()

                // Also verify skipChildren() validates UTF-8 across 1-byte chunks
                val skipPipe = CborBytePipe(capacity = 16L)
                val skipFeeder =
                    launch {
                        for (b in encoded) {
                            skipPipe.write(byteArrayOf(b))
                        }
                        skipPipe.close()
                    }
                val skipParser = CborParser(skipPipe)
                assertEquals(CborTokenType.TEXT_STRING, skipParser.nextToken())
                skipParser.skipChildren()
                assertNull(skipParser.nextToken())
                skipFeeder.join()
            }

            // Indefinite CBOR text string where a 3-byte UTF-8 character (e6 b0 b4 = '水') is split across two CBOR chunks:
            // 7f (start indef tstr) + 61 e6 (1-byte tstr chunk with truncated lead byte) + 62 b0 b4 + ff -> MUST FAIL per RFC 8949!
            val invalidIndefSplit = "7f61e662b0b4ff".hexToByteArray()
            val badPipe = CborBytePipe(capacity = 16L)
            badPipe.write(invalidIndefSplit)
            badPipe.close()
            val badParser = CborParser(badPipe)
            assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, badParser.nextToken())
            val ex =
                assertFailsWith<CborException> {
                    badParser.readText()
                }
            assertEquals(2L, ex.offset)
            assertEquals(0xe6, ex.offendingByte)
        }

    @Test
    fun `CborParser enforces CborDecoderConfig across 1-byte and 3-byte chunk boundaries with accurate CborException diagnostics`(): Unit =
        runBlocking {
            suspend fun feedChunked(
                bytes: ByteArray,
                chunkSize: Int = 2,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
            ): CborParser {
                val pipe = CborBytePipe(capacity = 16L)
                CoroutineScopeLoop.feedAsync(this, pipe, bytes, chunkSize)
                return CborParser(pipe, config)
            }

            // 1. Non-preferred integer width rejected in CORE_DETERMINISTIC
            val nonPreferredInt = "82011805".hexToByteArray() // [1, 5 encoded with 1-byte extra arg]
            val detParser = feedChunked(nonPreferredInt, chunkSize = 1, config = CborDecoderConfig.CORE_DETERMINISTIC)
            assertEquals(CborTokenType.START_ARRAY, detParser.nextToken())
            assertEquals(CborTokenType.UNSIGNED_INTEGER, detParser.nextToken())
            val intEx = assertFailsWith<CborException> { detParser.nextToken() }
            assertEquals(2L, intEx.offset)
            assertEquals(0x18, intEx.offendingByte)
            assertEquals("$[1]", intEx.containerPath)

            // 2. Canonical map key order violation across chunks
            // {"bb": 1, "a": 2} -> valid in CORE_DETERMINISTIC? Wait: "a" = 6161, "bb" = 626262 -> 6161 < 626262 in BOTH orders!
            // So {"bb": 1, "a": 2} (a2 62 62 62 01 61 61 02) violates CORE_DETERMINISTIC at second key offset 5!
            val outOfOrderMap = "a262626201616102".hexToByteArray()
            val orderParser = feedChunked(outOfOrderMap, chunkSize = 2, config = CborDecoderConfig.CORE_DETERMINISTIC)
            assertEquals(CborTokenType.START_MAP, orderParser.nextToken())
            assertEquals(CborTokenType.TEXT_STRING, orderParser.nextToken())
            assertEquals("bb", orderParser.readText())
            assertEquals(CborTokenType.UNSIGNED_INTEGER, orderParser.nextToken())
            assertEquals(1L, orderParser.longValue)
            val keyEx =
                assertFailsWith<CborException> {
                    assertEquals(CborTokenType.TEXT_STRING, orderParser.nextToken())
                    orderParser.readText()
                }
            assertEquals(5L, keyEx.offset)

            // 3. Tag 2 bignum validation: STRICT decodes valid non-minimal bignums while CORE_DETERMINISTIC rejects them,
            // and both reject nested tags inside Tag 2/3.
            val leadingZeroBignum = "c249000102030405060708".hexToByteArray()
            val strictBignumParser = feedChunked(leadingZeroBignum, chunkSize = 2, config = CborDecoderConfig.STRICT)
            assertEquals(CborTokenType.TAG, strictBignumParser.nextToken())
            assertEquals(2uL, strictBignumParser.tagValue)
            assertEquals(CborTokenType.BYTE_STRING, strictBignumParser.nextToken())
            assertContentEquals("000102030405060708".hexToByteArray(), strictBignumParser.readBytes())
            assertNull(strictBignumParser.nextToken())

            for (strictIndefHex in listOf("c24105", "c25f4101480000000000000000ff")) {
                val item = feedChunked(strictIndefHex.hexToByteArray(), chunkSize = 2, config = CborDecoderConfig.STRICT).readDataItem()
                assertTrue(CborBignum.isBignum(item))
            }

            val detBignumParser = feedChunked(leadingZeroBignum, chunkSize = 2, config = CborDecoderConfig.CORE_DETERMINISTIC)
            assertEquals(CborTokenType.TAG, detBignumParser.nextToken())
            assertEquals(2uL, detBignumParser.tagValue)
            assertFailsWith<CborException> {
                detBignumParser.nextToken()
            }

            for (nestedHex in listOf("c2d9d9f700", "c2c060", "c3c249010000000000000000")) {
                for (cfg in listOf(CborDecoderConfig.STRICT, CborDecoderConfig.CORE_DETERMINISTIC)) {
                    val p = feedChunked(nestedHex.hexToByteArray(), chunkSize = 1, config = cfg)
                    assertEquals(CborTokenType.TAG, p.nextToken())
                    assertFailsWith<CborException> { p.nextToken() }
                }
            }

            // 4. maxNestingDepth enforced across chunks
            val deepArray = "81818100".hexToByteArray()
            val depthParser =
                feedChunked(
                    deepArray,
                    chunkSize = 1,
                    config = CborDecoderConfig(maxNestingDepth = 2),
                )
            assertEquals(CborTokenType.START_ARRAY, depthParser.nextToken())
            assertEquals(CborTokenType.START_ARRAY, depthParser.nextToken())
            val depthEx = assertFailsWith<CborException> { depthParser.nextToken() }
            assertEquals(2L, depthEx.offset)
            assertEquals("$[0][0]", depthEx.containerPath)
        }

    @Test
    fun `MapKeyTracking FULL BOUNDED and NONE behave as configured during token traversal and materialization`(): Unit =
        runBlocking {
            // Build map with 6 keys where key #0 ("key-0") is duplicated at the end:
            // keys: "key-0", "key-1", "key-2", "key-3", "key-4", "key-0"
            val dupPipeFull = CborBytePipe(capacity = 32L)
            val rawMapWithLateDup = buildRawMapWithKeys(listOf("key-0", "key-1", "key-2", "key-3", "key-4", "key-0"))

            // 1. FULL tracking catches the duplicate at index 5
            CoroutineScopeLoop.feedAsync(this, dupPipeFull, rawMapWithLateDup, chunkSize = 5)
            val fullParser =
                CborParser(
                    dupPipeFull,
                    CborDecoderConfig(
                        duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                        mapKeyTracking = MapKeyTracking.FULL,
                    ),
                )
            assertFailsWith<CborException> {
                while (fullParser.nextToken() != null) {
                    // drain all tokens
                }
            }

            // 2. BOUNDED tracking with maxTrackedMapKeys = 3 catches adjacent/recent duplicates within window
            val nearDupBytes = buildRawMapWithKeys(listOf("key-0", "key-1", "key-2", "key-1"))
            val nearDupPipe = CborBytePipe(capacity = 32L)
            CoroutineScopeLoop.feedAsync(this, nearDupPipe, nearDupBytes, chunkSize = 5)
            val boundedNearParser =
                CborParser(
                    nearDupPipe,
                    CborDecoderConfig(
                        duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                        mapKeyTracking = MapKeyTracking.BOUNDED,
                        maxTrackedMapKeys = 3,
                    ),
                )
            assertFailsWith<CborException> {
                while (boundedNearParser.nextToken() != null) {
                    // drain
                }
            }

            // And BOUNDED tracking evicts oldest keys beyond maxTrackedMapKeys = 2 during pure token streaming
            val evictedDupPipe = CborBytePipe(capacity = 32L)
            CoroutineScopeLoop.feedAsync(this, evictedDupPipe, rawMapWithLateDup, chunkSize = 7)
            val boundedEvictedParser =
                CborParser(
                    evictedDupPipe,
                    CborDecoderConfig(
                        duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                        mapKeyTracking = MapKeyTracking.BOUNDED,
                        maxTrackedMapKeys = 2,
                    ),
                )
            while (boundedEvictedParser.nextToken() != null) {
                // succeeds in bounded memory after key-0 was evicted
            }

            // 3. NONE tracking skips duplicate key allocation during token traversal,
            // YET materialized readDataItem() STILL enforces DuplicateMapKeyPolicy.REJECT!
            val noneTokenPipe = CborBytePipe(capacity = 32L)
            CoroutineScopeLoop.feedAsync(this, noneTokenPipe, rawMapWithLateDup, chunkSize = 7)
            val noneTokenParser =
                CborParser(
                    noneTokenPipe,
                    CborDecoderConfig(
                        duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                        mapKeyTracking = MapKeyTracking.NONE,
                    ),
                )
            while (noneTokenParser.nextToken() != null) {
                // O(1) token traversal succeeds
            }

            val noneMaterializePipe = CborBytePipe(capacity = 32L)
            CoroutineScopeLoop.feedAsync(this, noneMaterializePipe, rawMapWithLateDup, chunkSize = 7)
            val noneMaterializeParser =
                CborParser(
                    noneMaterializePipe,
                    CborDecoderConfig(
                        duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                        mapKeyTracking = MapKeyTracking.NONE,
                    ),
                )
            assertFailsWith<CborException> {
                noneMaterializeParser.readDataItem()
            }
        }

    @Test
    fun `CborGenerator honors CborEncoderConfig presets float narrowing bignum normalization and copyCurrentStructure`(): Unit =
        runBlocking {
            // Construct non-canonical item:
            // - Map with unsorted keys "bb" and "a"
            // - Indefinite byte string
            // - Float64 carrying exact 1.5 (narrows to float16 f93e00)
            // - Tag 2 bignum carrying value 42 (normalizes to unsigned int 182a)
            val nonPreferredBignum = Cbor.decodeFull("c2412a".hexToByteArray()) // 2(h'2a') == 42
            val indefBytes = Cbor.decodeFull("5f4201024103ff".hexToByteArray())
            val item =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborTextString("bb") to CborFloat(1.5),
                        CborTextString("a") to CborArray(mutableListOf(nonPreferredBignum, indefBytes)),
                    ),
                )

            suspend fun encodeViaGenerator(config: CborEncoderConfig): ByteArray {
                val pipe = CborBytePipe(capacity = 32L)
                val out = java.io.ByteArrayOutputStream()
                val reader =
                    async {
                        val buf = ByteArray(19)
                        while (true) {
                            val n = pipe.readAvailable(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                CborGenerator(pipe, config = config, chunkSize = 16, closePipeOnClose = true).use { gen ->
                    gen.writeDataItem(item)
                }
                reader.await()
                return out.toByteArray()
            }

            val coreDetStreamed = encodeViaGenerator(CborEncoderConfig.CORE_DETERMINISTIC)
            val coreDetExpected = Cbor.CORE_DETERMINISTIC.encodeToByteArray(item)
            assertContentEquals(coreDetExpected, coreDetStreamed)

            val lengthFirstStreamed = encodeViaGenerator(CborEncoderConfig.LENGTH_FIRST_CANONICAL)
            val lengthFirstExpected = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(item)
            assertContentEquals(lengthFirstExpected, lengthFirstStreamed)

            val defaultStreamed = encodeViaGenerator(CborEncoderConfig.DEFAULT)
            val defaultExpected = Cbor.DEFAULT.encodeToByteArray(item)
            assertContentEquals(defaultExpected, defaultStreamed)

            // Verify copyCurrentStructure across small pipes preserves structure and converts when configured
            val srcPipe = CborBytePipe(capacity = 24L)
            val dstPipe = CborBytePipe(capacity = 24L)
            CoroutineScopeLoop.feedAsync(this, srcPipe, defaultExpected, chunkSize = 5)
            val collectedCopy =
                async {
                    val bos = java.io.ByteArrayOutputStream()
                    val tmp = ByteArray(11)
                    while (true) {
                        val n = dstPipe.readAvailable(tmp)
                        if (n < 0) break
                        bos.write(tmp, 0, n)
                    }
                    bos.toByteArray()
                }
            val srcParser = CborParser(srcPipe)
            assertNotNull(srcParser.nextToken())
            CborGenerator(
                dstPipe,
                config = CborEncoderConfig.CORE_DETERMINISTIC,
                chunkSize = 16,
                closePipeOnClose = true,
            ).use { dstGen ->
                dstGen.copyCurrentStructure(srcParser)
            }
            assertContentEquals(coreDetExpected, collectedCopy.await())
        }

    @Test
    fun `readCurrentDataItem detaches wire snapshots across pipe window refills so rawSliceOrNull stays lossless`(): Unit =
        runBlocking {
            // Outer array of 20 items where each item has non-preferred encodings (e.g., 0x18 0x05 for integer 5)
            // Stream through a small 32-byte pipe so the ring buffer wraps and overwrites dozens of times!
            val rawElements =
                (0 until 20).map { idx ->
                    // Non-preferred array header 98 02 + non-preferred uint 18 idx + text string
                    val txt = "item-$idx-wire-snapshot-test".encodeToByteArray()
                    byteArrayOf(0x98.toByte(), 0x02, 0x18, idx.toByte(), (0x78).toByte(), txt.size.toByte()) + txt
                }
            val outerHeader = byteArrayOf(0x98.toByte(), rawElements.size.toByte())
            val fullWire =
                java.io.ByteArrayOutputStream().apply {
                    write(outerHeader)
                    rawElements.forEach { write(it) }
                }.toByteArray()

            val pipe = CborBytePipe(capacity = 32L)
            CoroutineScopeLoop.feedAsync(this, pipe, fullWire, chunkSize = 7)

            val parser = CborParser(pipe)
            assertEquals(CborTokenType.START_ARRAY, parser.nextToken())

            val retainedSelected = ArrayList<Pair<Int, CborDataItem>>()
            for (idx in 0 until 20) {
                val tok = parser.nextToken()
                assertEquals(CborTokenType.START_ARRAY, tok)
                if (idx % 3 == 0) {
                    // Selectively materialize every 3rd subtree
                    val subtree = parser.readCurrentDataItem()
                    retainedSelected.add(idx to subtree)
                } else {
                    // Skip others in constant memory, overwriting ring buffer windows repeatedly
                    parser.skipChildren()
                }
            }
            assertEquals(CborTokenType.END_ARRAY, parser.nextToken())
            assertNull(parser.nextToken())

            // Verify every retained subtree STILL has its exact original non-preferred wire bytes intact!
            for ((idx, item) in retainedSelected) {
                val rawSlice = Cbor.rawSliceOrNull(item)
                assertNotNull(rawSlice, "Materialized subtree $idx must retain raw wire slice after pipe refills")
                assertContentEquals(rawElements[idx], rawSlice.toByteArray())
                assertContentEquals(rawElements[idx], Cbor.encodeToByteArray(item))
            }
        }

    @Test
    fun `token parser and generator round-trip diverse scalar types including BigInteger half-float simple values and tags`(): Unit =
        runBlocking {
            val pipe = CborBytePipe(capacity = 48L)
            val bigPos = BigInteger.ONE.shiftLeft(80).add(BigInteger.valueOf(12345L))
            val bigNeg = BigInteger.ONE.shiftLeft(95).negate().subtract(BigInteger.valueOf(99L))

            val writer =
                launch {
                    CborGenerator(pipe, chunkSize = 16, closePipeOnClose = true).use { gen ->
                        gen.writeStartArray(9L)
                        gen.writeUnsignedInteger(ULong.MAX_VALUE)
                        gen.writeNegativeInteger(ULong.MAX_VALUE)
                        gen.writeBigInteger(bigPos)
                        gen.writeBigInteger(bigNeg)
                        gen.writeFloat16(1.5)
                        gen.writeFloat32(3.25f)
                        gen.writeFloat64(Double.NEGATIVE_INFINITY)
                        gen.writeSimpleValue(200u)
                        gen.writeNull()
                        gen.writeEndArray()
                    }
                }

            val parser = CborParser(pipe, CborDecoderConfig.STRICT)
            assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
            assertEquals(9L, parser.currentLength)

            assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
            assertEquals(ULong.MAX_VALUE, parser.ulongValue)

            assertEquals(CborTokenType.NEGATIVE_INTEGER, parser.nextToken())
            assertEquals(BigInteger("-18446744073709551616"), parser.bigIntegerValue)

            assertEquals(CborTokenType.TAG, parser.nextToken())
            assertEquals(2uL, parser.tagValue)
            val decodedBigPos = CborBignum.decode(parser.readCurrentDataItem())
            assertEquals(bigPos, decodedBigPos)

            assertEquals(CborTokenType.TAG, parser.nextToken())
            assertEquals(3uL, parser.tagValue)
            val decodedBigNeg = CborBignum.decode(parser.readCurrentDataItem())
            assertEquals(bigNeg, decodedBigNeg)

            assertEquals(CborTokenType.FLOAT, parser.nextToken())
            assertEquals(1.5, parser.floatValue)
            assertEquals(2, parser.floatWidthBytes)

            assertEquals(CborTokenType.FLOAT, parser.nextToken())
            assertEquals(3.25, parser.floatValue)
            assertEquals(4, parser.floatWidthBytes)

            assertEquals(CborTokenType.FLOAT, parser.nextToken())
            assertEquals(Double.NEGATIVE_INFINITY, parser.floatValue)
            assertEquals(8, parser.floatWidthBytes)

            assertEquals(CborTokenType.SIMPLE_VALUE, parser.nextToken())
            assertEquals(200u.toUByte(), parser.simpleValue)

            assertEquals(CborTokenType.SIMPLE_VALUE, parser.nextToken())
            assertEquals(CborSimpleValue(CborSimpleValueType.NULL), parser.readCurrentDataItem())

            assertEquals(CborTokenType.END_ARRAY, parser.nextToken())
            assertNull(parser.nextToken())
            writer.join()
        }

    @Test
    fun `fast-path readDataItem and readCurrentDataItem advance past malformed headers UTF-8 and bignums`(): Unit =
        runBlocking {
            // Stream:
            // 1. Valid int 1 (01)
            // 2. Malformed reserved header (1c)
            // 3. Invalid 2-byte simple value (f801)
            // 4. Invalid UTF-8 text string (63 61 ff 62) -> skips full 4-byte item
            // 5. Invalid non-preferred Tag 2 bignum in CORE_DETERMINISTIC (c2 41 01) -> skips tag + bignum
            // 6. Valid text "ok" (62 6f 6b)
            // 7. Array [ "pre", <bad UTF-8: 62 ff 61>, <bad simple: f802>, "post" ]
            val streamHex =
                "01" +
                    "1c" +
                    "f801" +
                    "6361ff62" +
                    "c24101" +
                    "626f6b" +
                    "846370726562ff61f80264706f7374"
            val wire = streamHex.hexToByteArray()

            // Part A: Pipe-backed CborParser (single window and chunked)
            for (capacity in listOf(128L, 16L)) {
                val pipe = CborBytePipe(capacity = capacity)
                CoroutineScopeLoop.feedAsync(this, pipe, wire, chunkSize = if (capacity == 128L) wire.size else 5)
                val parser = CborParser(pipe, CborDecoderConfig.CORE_DETERMINISTIC)

                assertEquals(CborInteger(1), parser.readDataItem())
                val ex1 = assertFailsWith<CborException> { parser.readDataItem() }
                assertEquals(0x1c, ex1.offendingByte)

                val ex2 = assertFailsWith<CborException> { parser.readDataItem() }
                assertEquals(0x01, ex2.offendingByte)

                val ex3 = assertFailsWith<CborException> { parser.readDataItem() }
                assertEquals(0xff, ex3.offendingByte)

                assertFailsWith<CborException> { parser.readDataItem() }
                assertEquals(CborTextString("ok"), parser.readDataItem())

                // Step into the 4-element array and use readCurrentDataItem() on each element
                assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                assertEquals(CborTextString("pre"), parser.readCurrentDataItem())

                // Element 1 has invalid UTF-8: either nextToken() or readCurrentDataItem() throws and advances
                assertFailsWith<CborException> {
                    parser.nextToken()
                    parser.readCurrentDataItem()
                }
                // Element 2 has invalid 2-byte simple value f802: nextToken() throws and advances
                assertFailsWith<CborException> { parser.nextToken() }

                assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                assertEquals(CborTextString("post"), parser.readCurrentDataItem())
                assertEquals(CborTokenType.END_ARRAY, parser.nextToken())
                assertNull(parser.readDataItemOrNull())
            }

            // Part B: In-memory slice CborParser.fromBytes blocking fast-path recovery
            CborParser.fromBytes(wire, CborDecoderConfig.CORE_DETERMINISTIC).use { sliceParser ->
                assertEquals(CborInteger(1), sliceParser.readDataItemBlocking())
                assertFailsWith<CborException> { sliceParser.readDataItemBlocking() }
                assertFailsWith<CborException> { sliceParser.readDataItemBlocking() }
                assertFailsWith<CborException> { sliceParser.readDataItemBlocking() }
                assertFailsWith<CborException> { sliceParser.readDataItemBlocking() }
                assertEquals(CborTextString("ok"), sliceParser.readDataItemBlocking())

                assertEquals(CborTokenType.START_ARRAY, sliceParser.nextTokenBlocking())
                assertEquals(CborTokenType.TEXT_STRING, sliceParser.nextTokenBlocking())
                assertEquals(CborTextString("pre"), sliceParser.readCurrentDataItemBlocking())
                assertFailsWith<CborException> {
                    sliceParser.nextTokenBlocking()
                    sliceParser.readCurrentDataItemBlocking()
                }
                assertFailsWith<CborException> { sliceParser.nextTokenBlocking() }
                assertEquals(CborTokenType.TEXT_STRING, sliceParser.nextTokenBlocking())
                assertEquals(CborTextString("post"), sliceParser.readCurrentDataItemBlocking())
                assertEquals(CborTokenType.END_ARRAY, sliceParser.nextTokenBlocking())
                assertNull(sliceParser.readDataItemOrNullBlocking())
            }
        }

    @Test
    fun `token parser skips remaining TEXT_STRING bytes resets utf8 state and completes item on invalid UTF-8`(): Unit =
        runBlocking {
            // Array of 5 elements:
            // [0] 10-byte text string with invalid 0xff at index 1 followed by valid ASCII tail ("a" + 0xff + "bcdefghi")
            //     and valid sibling int 7
            // [1] 12-byte text string with split truncated UTF-8 lead 0xe2 followed by 'X' ("abcd" + 0xe2 + "Xghijkl")
            // [2] 9-byte text string with invalid 0xfe skipped implicitly by nextToken() ("ab" + 0xfe + "cdefgh")
            // [3] Indefinite text string (7f 62 6f 6b 63 61 ff 62 ff) with invalid UTF-8 in chunk 1
            // [4] Final valid text string "clean-end"
            val bad1 = byteArrayOf(0x6a, 'a'.code.toByte(), 0xff.toByte()) + "bcdefghi".encodeToByteArray()
            val bad2 = byteArrayOf(0x6c) + "abcd".encodeToByteArray() + byteArrayOf(0xe2.toByte()) + "Xghijkl".encodeToByteArray()
            val bad3 = byteArrayOf(0x69, 'a'.code.toByte(), 'b'.code.toByte(), 0xfe.toByte()) + "cdefgh".encodeToByteArray()
            val cleanEnd = byteArrayOf(0x69) + "clean-end".encodeToByteArray()
            val arrayBytes = byteArrayOf(0x85.toByte()) + bad1 + byteArrayOf(0x07) + bad2 + bad3 + cleanEnd
            // Wait: 5 elements = bad1, 07, bad2, bad3, cleanEnd -> 5 elements total!

            // Test across both large single-window pipe and tiny 8-byte chunked pipe:
            for ((cap, chunk) in listOf(128L to arrayBytes.size, 8L to 3)) {
                // Mode 1: readText() throws, nextToken() reads sibling 7, readPayloadBytes() throws, nextToken() skips bad3
                val pipe = CborBytePipe(capacity = cap)
                CoroutineScopeLoop.feedAsync(this, pipe, arrayBytes, chunkSize = chunk)
                val parser = CborParser(pipe)

                assertEquals(CborTokenType.START_ARRAY, parser.nextToken())

                // Element 0: readText() fails on invalid UTF-8 and discards remaining bytes of bad1
                val tok0 =
                    try {
                        parser.nextToken()
                    } catch (e: CborException) {
                        assertEquals(0xff, e.offendingByte)
                        null
                    }
                if (tok0 != null) {
                    assertEquals(CborTokenType.TEXT_STRING, tok0)
                    val ex0 = assertFailsWith<CborException> { parser.readText() }
                    assertEquals(0xff, ex0.offendingByte)
                }

                // Element 1: sibling integer 7 parses cleanly!
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                assertEquals(7L, parser.longValue)

                // Element 2: readPayloadBytes() fails on invalid UTF-8 and discards remaining bytes of bad2
                val tok2 =
                    try {
                        parser.nextToken()
                    } catch (e: CborException) {
                        null
                    }
                if (tok2 != null) {
                    assertEquals(CborTokenType.TEXT_STRING, tok2)
                    assertFailsWith<CborException> {
                        val tmp = ByteArray(32)
                        while (parser.readPayloadBytes(tmp) >= 0) {
                            // drain chunks until invalid UTF-8
                        }
                    }
                }

                // Element 3: position on TEXT_STRING (if lazy) and advance with nextToken() without reading text
                val tok3 =
                    try {
                        parser.nextToken()
                    } catch (e: CborException) {
                        assertEquals(0xfe, e.offendingByte)
                        null
                    }
                if (tok3 != null) {
                    assertEquals(CborTokenType.TEXT_STRING, tok3)
                    // Implicit skip during nextToken() throws on invalid UTF-8 AND still finishes skipping bad3!
                    val skipEx = assertFailsWith<CborException> { parser.nextToken() }
                    assertEquals(0xfe, skipEx.offendingByte)
                }

                // Element 4: "clean-end" is decoded without any leftover utf8Needed or pendingStringCompletion!
                assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                assertEquals("clean-end", parser.readText())
                assertEquals(CborTokenType.END_ARRAY, parser.nextToken())
                assertNull(parser.nextToken())
            }

            // Also verify blocking readPayloadBytesBlocking() on a slice parser recovers cleanly
            CborParser.fromBytes(arrayBytes).use { parser ->
                assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                assertFailsWith<CborException> { parser.readPayloadBytesBlocking(ByteArray(32)) }
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                assertEquals(7L, parser.longValue)
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                assertFailsWith<CborException> { parser.readTextBlocking() }
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                assertFailsWith<CborException> { parser.skipChildrenBlocking() }
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                assertEquals("clean-end", parser.readTextBlocking())
                assertEquals(CborTokenType.END_ARRAY, parser.nextTokenBlocking())
                assertNull(parser.nextTokenBlocking())
            }
        }

    @Test
    fun `bignum validation errors arm pendingStringCompletion and map key errors advance frame state`(): Unit =
        runBlocking {
            // Part A: Tag 2 / Tag 3 bignum errors in CORE_DETERMINISTIC
            // Array of 4 items:
            // [0] Tag 2 with 2-byte bignum h'0102' (non-preferred <= 8 bytes: c2 42 01 02)
            // [1] Valid int 10 (0a)
            // [2] Tag 3 with 10-byte leading-zero bignum (c3 4a 00 01 02 03 04 05 06 07 08 09)
            // [3] Valid text "done" (64 64 6f 6e 65)
            val bignumStream =
                (
                    "84" +
                        "c2420102" +
                        "0a" +
                        "c34a00010203040506070809" +
                        "64646f6e65"
                ).hexToByteArray()

            for ((cap, chunk) in listOf(64L to bignumStream.size, 8L to 2)) {
                val pipe = CborBytePipe(capacity = cap)
                CoroutineScopeLoop.feedAsync(this, pipe, bignumStream, chunkSize = chunk)
                val parser = CborParser(pipe, CborDecoderConfig.CORE_DETERMINISTIC)

                assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                assertEquals(CborTokenType.TAG, parser.nextToken())
                assertEquals(2uL, parser.tagValue)
                // Bignum BYTE_STRING header throws CborException and arms pendingStringCompletion for its 2-byte payload
                assertFailsWith<CborException> { parser.nextToken() }

                // Next call skips the 2-byte bignum payload and lands cleanly on sibling integer 10
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                assertEquals(10L, parser.longValue)

                assertEquals(CborTokenType.TAG, parser.nextToken())
                assertEquals(3uL, parser.tagValue)
                // Leading-zero 10-byte bignum throws and arms pendingStringCompletion for remaining 9 bytes
                assertFailsWith<CborException> { parser.nextToken() }

                // Next call skips remaining 9 bignum bytes across pipe chunks and lands on "done"
                assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                assertEquals("done", parser.readText())
                assertEquals(CborTokenType.END_ARRAY, parser.nextToken())
                assertNull(parser.nextToken())
            }

            // Part B: Map frame state advances before canonical key-order and duplicate-key errors,
            // and malformed map keys do not cause secondary preview crashes on subsequent keys.
            // 1) CORE_DETERMINISTIC key-order recovery: {"bb": 1, "a": 2, "cc": 3}
            val orderMapBytes =
                (
                    "a3" +
                        "62626201" +
                        "616102" +
                        "62636303"
                ).hexToByteArray()

            CborParser.fromBytes(orderMapBytes, CborDecoderConfig.CORE_DETERMINISTIC).use { parser ->
                assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())

                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                assertEquals("bb", parser.readTextBlocking())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                assertEquals(1L, parser.longValue)

                // Entry 2 key "a": non-canonical order throws when key completes, advancing inValue = true
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                val orderEx = assertFailsWith<CborException> { parser.readTextBlocking() }
                assertTrue(orderEx.message!!.contains("Non-canonical map key order"), "Unexpected msg: ${orderEx.message}")
                assertTrue(parser.readContext.expectingValue, "Map frame must advance to value slot after key error")

                // Entry 2 value 2 completes entry 2 and transitions back to key slot
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                assertEquals(2L, parser.longValue)

                // Entry 3 "cc": 3 and END_MAP
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                assertEquals("cc", parser.readTextBlocking())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                assertEquals(3L, parser.longValue)
                assertEquals(CborTokenType.END_MAP, parser.nextTokenBlocking())
                assertNull(parser.nextTokenBlocking())
            }

            // 1b) Rejected non-preferred bignum map key skips payload without corrupting canonical key baseline
            // { 2(h'05'): 1, "b": 2 } -> a2 c24105 01 6162 02
            val rejectedFirstBignumKeyMap = "a2c2410501616202".hexToByteArray()
            CborParser.fromBytes(rejectedFirstBignumKeyMap, CborDecoderConfig.CORE_DETERMINISTIC).use { parser ->
                assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
                assertEquals(2uL, parser.tagValue)
                assertFailsWith<CborException> { parser.nextTokenBlocking() }
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                assertEquals(1L, parser.longValue)
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                assertEquals("b", parser.readTextBlocking())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                assertEquals(2L, parser.longValue)
                assertEquals(CborTokenType.END_MAP, parser.nextTokenBlocking())
                assertNull(parser.nextTokenBlocking())
            }
            val pipe1 = CborBytePipe(capacity = 8L)
            CoroutineScopeLoop.feedAsync(this, pipe1, rejectedFirstBignumKeyMap, chunkSize = 1)
            CborParser(pipe1, CborDecoderConfig.CORE_DETERMINISTIC).use { parser ->
                assertEquals(CborTokenType.START_MAP, parser.nextToken())
                assertEquals(CborTokenType.TAG, parser.nextToken())
                assertEquals(2uL, parser.tagValue)
                assertFailsWith<CborException> { parser.nextToken() }
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                assertEquals(1L, parser.longValue)
                assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                assertEquals("b", parser.readText())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                assertEquals(2L, parser.longValue)
                assertEquals(CborTokenType.END_MAP, parser.nextToken())
                assertNull(parser.nextToken())
            }

            // Prior valid key baseline ("b") remains intact when a middle bignum key is rejected:
            // { "b": 0, 2(h'00010000000000000000'): 1, "c": 2, "a": 3 }
            val middleRejectedBignumKeyMap = ("a4" + "616200" + "c24a0001000000000000000001" + "616302" + "616103").hexToByteArray()
            val pipe2 = CborBytePipe(capacity = 8L)
            CoroutineScopeLoop.feedAsync(this, pipe2, middleRejectedBignumKeyMap, chunkSize = 2)
            CborParser(pipe2, CborDecoderConfig.CORE_DETERMINISTIC).use { parser ->
                assertEquals(CborTokenType.START_MAP, parser.nextToken())
                assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                assertEquals("b", parser.readText())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                assertEquals(0L, parser.longValue)

                // Rejected leading-zero bignum key leaves prior valid baseline "b" unchanged
                assertEquals(CborTokenType.TAG, parser.nextToken())
                assertFailsWith<CborException> { parser.nextToken() }
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                assertEquals(1L, parser.longValue)

                // "c" > "b" succeeds without false canonical order error
                assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                assertEquals("c", parser.readText())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                assertEquals(2L, parser.longValue)

                // "a" < "c" still fails canonical order validation
                assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                assertFailsWith<CborException> { parser.readText() }
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                assertEquals(3L, parser.longValue)
                assertEquals(CborTokenType.END_MAP, parser.nextToken())
                assertNull(parser.nextToken())
            }

            // 2) STRICT duplicate-key recovery (when mapOrderValidation == null): {"a": 1, "a": 2, "cc": 3}
            val dupMapBytes =
                (
                    "a3" +
                        "616101" +
                        "616102" +
                        "62636303"
                ).hexToByteArray()

            CborParser.fromBytes(dupMapBytes, CborDecoderConfig.STRICT).use { parser ->
                assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())

                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                assertEquals("a", parser.readTextBlocking())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                assertEquals(1L, parser.longValue)

                // Entry 2 ("a": 2) throws Duplicate map key when entry value completes, after advancing back to key slot
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                assertEquals("a", parser.readTextBlocking())
                val dupEx = assertFailsWith<CborException> { parser.nextTokenBlocking() }
                assertTrue(dupEx.message!!.contains("Duplicate map key"), "Unexpected msg: ${dupEx.message}")
                assertTrue(parser.readContext.expectingFieldName, "Map frame must advance to next key slot after duplicate entry")

                // Entry 3 ("cc": 3) and END_MAP parse cleanly
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                assertEquals("cc", parser.readTextBlocking())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                assertEquals(3L, parser.longValue)
                assertEquals(CborTokenType.END_MAP, parser.nextTokenBlocking())
                assertNull(parser.nextTokenBlocking())
            }

            // Malformed UTF-8 map key followed by valid entries in CORE_DETERMINISTIC does not crash tryDecodePreviewItem
            val badKeyMap = ("a2" + "61ff" + "01" + "626f6b" + "02").hexToByteArray()
            CborParser.fromBytes(badKeyMap, CborDecoderConfig.CORE_DETERMINISTIC).use { parser ->
                assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                assertFailsWith<CborException> { parser.readTextBlocking() }
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                assertEquals(1L, parser.longValue)
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                assertEquals("ok", parser.readTextBlocking())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                assertEquals(2L, parser.longValue)
                assertEquals(CborTokenType.END_MAP, parser.nextTokenBlocking())
            }
        }

    @Test
    fun `CborBytePipe and CborParser skipBytes clear and reset sync window epoch and preserve zero-copy slices`(): Unit =
        runBlocking {
            // 1. CborParser.skipBytes across pipe refills and corrupt declared string length
            val pipe = CborBytePipe(capacity = 8L)
            // Corrupt text string claiming 100 bytes (78 64) + 10 junk bytes + valid "recovered" (69 7265636f7665726564)
            val corruptAndValid =
                byteArrayOf(0x78, 0x64) +
                    ByteArray(10) { 0x55 } +
                    "697265636f7665726564".hexToByteArray()
            val writer = CoroutineScopeLoop.feedAsync(this, pipe, corruptAndValid, chunkSize = 4)

            val parser = CborParser(pipe)
            assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
            assertEquals(100L, parser.currentLength)
            // Caller detects implausible length (100) and skips the 10 actual junk bytes via parser.skipBytes(10)
            assertEquals(10L, parser.skipBytes(10L))
            assertEquals(12L, parser.streamOffset)
            assertEquals(CborTextString("recovered"), parser.readDataItem())
            assertNull(parser.readDataItemOrNull())
            writer.join()

            // 2. External pipe.skipBytes / pipe.clear invalidates cached parser window via readEpoch
            // and preserves previously materialized zero-copy CborDataItem slices!
            val syncPipe = CborBytePipe(capacity = 32L)
            // Write non-preferred uint 5 (18 05) + 4 junk bytes (1c 1d 1e 1f) + text "after-skip" (6a ...)
            val firstBatch = "18051c1d1e1f6a61667465722d736b6970".hexToByteArray()
            syncPipe.write(firstBatch)
            val syncParser = CborParser(syncPipe)
            // Materialize first item: caches remaining bytes of firstBatch in syncParser's window!
            val zeroCopyItem = syncParser.readDataItem()
            val rawZeroCopy = Cbor.rawSliceOrNull(zeroCopyItem)
            assertNotNull(rawZeroCopy)
            assertContentEquals("1805".hexToByteArray(), rawZeroCopy.toByteArray())

            // Skip the 4 junk bytes directly on the underlying CborBytePipe
            assertEquals(4L, syncPipe.skipBytes(4L))
            // syncParser detects readEpoch change, drops stale window, and reads "after-skip" at offset 6!
            assertEquals(6L, syncParser.streamOffset)
            assertEquals(CborTextString("after-skip"), syncParser.readDataItem())

            // Fill syncPipe completely with junk so a writer suspends, then call syncPipe.clear()
            syncPipe.write(ByteArray(32) { 0x1c })
            val suspendedWriter =
                async(start = CoroutineStart.UNDISPATCHED) {
                    syncPipe.write("656672657368".hexToByteArray()) // "fresh"
                }
            assertFalse(suspendedWriter.isCompleted)
            syncPipe.clear()
            suspendedWriter.await()
            assertEquals(CborTextString("fresh"), syncParser.readDataItem())
            // Verify zero-copy slice from before clear() + overwrite was NOT corrupted!
            assertContentEquals("1805".hexToByteArray(), rawZeroCopy.toByteArray())

            // 3. CborBytePipe.reset() and CborParser.reset() reopen closed pipe and rewind slice parser
            syncPipe.close()
            assertNull(syncParser.readDataItemOrNull())
            syncPipe.reset()
            syncParser.reset()
            assertEquals(0L, syncParser.streamOffset)
            syncPipe.write("182a".hexToByteArray())
            syncPipe.close()
            assertEquals(CborInteger(42), syncParser.readDataItem())

            // Slice parser skipBytesBlocking and reset()
            val sliceBytes = "011c1d626f6b".hexToByteArray()
            CborParser.fromBytes(sliceBytes).use { sp ->
                assertEquals(CborInteger(1), sp.readDataItemBlocking())
                assertEquals(2L, sp.skipBytesBlocking(2L))
                assertEquals(CborTextString("ok"), sp.readDataItemBlocking())
                assertEquals(0L, sp.skipBytesBlocking(8L))
                sp.reset()
                assertEquals(0L, sp.streamOffset)
                assertEquals(CborInteger(1), sp.readDataItemBlocking())
            }
        }

    @Test
    fun `token streaming under MapKeyTracking FULL and BOUNDED matches NONE and reuses pooled key frames`() {
        // Build a nested-maps-text-bytes document (16 outer entries * (1 outer key + 8 inner keys) = 144 keys/doc)
        // mixing text keys, unsigned/negative int keys, float keys, simple keys, and byte-string keys.
        val outerEntries = LinkedHashMap<CborDataItem, CborDataItem>(16)
        for (i in 0 until 16) {
            val innerEntries = LinkedHashMap<CborDataItem, CborDataItem>(8)
            innerEntries[CborTextString("id")] = CborInteger(i.toLong())
            innerEntries[CborTextString("title")] = CborTextString("item-title-$i")
            innerEntries[CborTextString("payload")] = CborByteString(ByteArray(24) { (it + i).toByte() })
            innerEntries[CborInteger(i.toLong())] = CborSimpleValue(if (i % 2 == 0) CborSimpleValueType.TRUE else CborSimpleValueType.FALSE)
            innerEntries[CborInteger((-1 - i).toLong())] = CborFloat(i * 0.5)
            innerEntries[CborByteString(byteArrayOf(0x0a, i.toByte()))] = CborInteger((i * 10).toLong())
            innerEntries[CborFloat(i + 0.25)] = CborSimpleValue(CborSimpleValueType.NULL)
            innerEntries[CborSimpleValue(if (i < 8) CborSimpleValueType.TRUE else CborSimpleValueType.FALSE)] = CborTextString("ok")
            outerEntries[CborTextString("section_$i")] = CborMap(innerEntries)
        }
        val nestedMapsDoc = Cbor.encodeToByteArray(CborMap(outerEntries))

        fun collectTrace(
            parser: CborParser,
            includeNames: Boolean,
        ): Pair<List<String>, List<String>> {
            val tokens = ArrayList<String>()
            val names = ArrayList<String>()
            while (true) {
                val tok = parser.nextTokenBlocking() ?: break
                val summary =
                    when (tok) {
                        CborTokenType.TEXT_STRING -> "$tok@${parser.currentOffset}:${parser.readTextBlocking()}"
                        CborTokenType.BYTE_STRING -> "$tok@${parser.currentOffset}:${parser.readBytesBlocking().toHexString()}"
                        CborTokenType.UNSIGNED_INTEGER, CborTokenType.NEGATIVE_INTEGER -> "$tok@${parser.currentOffset}:${parser.longValue}"
                        CborTokenType.FLOAT -> "$tok@${parser.currentOffset}:${parser.floatValue.toRawBits()}"
                        CborTokenType.SIMPLE_VALUE -> "$tok@${parser.currentOffset}:${parser.simpleValue}"
                        else -> "$tok@${parser.currentOffset}:${parser.currentLength}"
                    }
                tokens.add(summary)
                if (includeNames) {
                    names.add(
                        "${parser.nestingDepth}:${parser.readContext.currentIndex}:" +
                            "${parser.readContext.currentName}:${parser.readContext.currentFieldId}",
                    )
                }
            }
            return tokens to names
        }

        val frameSlotsField = CborParser::class.java.getDeclaredField("frameSlots").apply { isAccessible = true }

        val tracesByTracking = LinkedHashMap<MapKeyTracking, Pair<List<String>, List<String>>>()
        for (tracking in listOf(MapKeyTracking.NONE, MapKeyTracking.BOUNDED, MapKeyTracking.FULL)) {
            val cfg =
                CborDecoderConfig(
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                    mapKeyTracking = tracking,
                    maxTrackedMapKeys = 64,
                )

            // Single-shot trace
            val singleShotTrace =
                CborParser.fromBytes(nestedMapsDoc, cfg).use { p ->
                    collectTrace(p, includeNames = tracking != MapKeyTracking.NONE)
                }

            // Reused parser across reset() passes reuses identical pooled ParserFrame instances at each depth
            CborParser.fromBytes(nestedMapsDoc, cfg).use { reused ->
                val firstPass = collectTrace(reused, includeNames = tracking != MapKeyTracking.NONE)
                assertEquals(singleShotTrace, firstPass, "Single-shot vs first pass mismatch for $tracking")

                @Suppress("UNCHECKED_CAST")
                val slotsAfterFirst = (frameSlotsField.get(reused) as Array<Any?>).copyOf()
                assertNotNull(slotsAfterFirst[0], "Expected pooled root map frame at depth 0 for $tracking")
                assertNotNull(slotsAfterFirst[1], "Expected pooled nested map frame at depth 1 for $tracking")

                reused.reset()
                val secondPass = collectTrace(reused, includeNames = tracking != MapKeyTracking.NONE)
                assertEquals(firstPass, secondPass, "Reset pass mismatch for $tracking")

                @Suppress("UNCHECKED_CAST")
                val slotsAfterSecond = frameSlotsField.get(reused) as Array<Any?>
                assertSame(slotsAfterFirst[0], slotsAfterSecond[0], "Depth 0 ParserFrame must be pooled across reset() for $tracking")
                assertSame(slotsAfterFirst[1], slotsAfterSecond[1], "Depth 1 ParserFrame must be pooled across reset() for $tracking")
            }

            tracesByTracking[tracking] = singleShotTrace
        }

        val noneTokens = tracesByTracking.getValue(MapKeyTracking.NONE).first
        val boundedTrace = tracesByTracking.getValue(MapKeyTracking.BOUNDED)
        val fullTrace = tracesByTracking.getValue(MapKeyTracking.FULL)
        assertEquals(noneTokens, boundedTrace.first, "Token stream under BOUNDED must match NONE")
        assertEquals(noneTokens, fullTrace.first, "Token stream under FULL must match NONE")
        assertEquals(fullTrace.second, boundedTrace.second, "Context key names/paths under BOUNDED (<=64 keys/map) must match FULL")

        // Verify duplicate-key behavior across FULL, BOUNDED, and NONE
        val dupWire = "a26269640162696402".hexToByteArray() // {"id": 1, "id": 2}
        for (tracking in listOf(MapKeyTracking.FULL, MapKeyTracking.BOUNDED)) {
            val cfg = CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT, mapKeyTracking = tracking, maxTrackedMapKeys = 8)
            assertFailsWith<CborException>("Expected duplicate rejection under $tracking") {
                CborParser.fromBytes(dupWire, cfg).use { p ->
                    while (p.nextTokenBlocking() != null) {
                        // consume tokens
                    }
                }
            }
        }
        val noneCfg = CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT, mapKeyTracking = MapKeyTracking.NONE)
        CborParser.fromBytes(dupWire, noneCfg).use { p ->
            var count = 0
            while (p.nextTokenBlocking() != null) count++
            assertEquals(6, count)
        }
    }

    @Test
    fun `readContext currentName and containerPath preserve exact formatting across pooled scalar string and complex keys`(): Unit =
        runBlocking {
            // Map with 1-element array values so we can inspect both mapCtx.currentName and containerPath() while inValue == true:
            // 1) indefinite text key (_ "al", "pha") -> [1]
            // 2) -2^64 negative int key (0x3bffffffffffffffff) -> [2]
            // 3) -0.0 float16 key (0xf98000) -> [3]
            // 4) byte string key h'cafe' -> [4]
            // 5) composite array key [1, "x"] -> [5]
            val wire =
                (
                    "a5" +
                        "7f62616c63706861ff" + "8101" +
                        "3bffffffffffffffff" + "8102" +
                        "f98000" + "8103" +
                        "42cafe" + "8104" +
                        "82016178" + "8105"
                ).hexToByteArray()

            for (tracking in listOf(MapKeyTracking.FULL, MapKeyTracking.BOUNDED, MapKeyTracking.NONE)) {
                val cfg = CborDecoderConfig(mapKeyTracking = tracking)
                val pipe = CborBytePipe(capacity = 16L)
                CoroutineScopeLoop.feedAsync(this, pipe, wire, chunkSize = 4)
                val parser = CborParser(pipe, cfg)

                assertEquals(CborTokenType.START_MAP, parser.nextToken())
                val mapCtx = parser.readContext

                // Entry 1: (_ "al", "pha") -> [1]
                assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, parser.nextToken())
                parser.skipChildren()
                assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                assertEquals("alpha", mapCtx.currentName)
                assertEquals("$.alpha[0]", parser.containerPath())
                parser.skipChildren()

                // Entry 2: -2^64 -> [2]
                assertEquals(CborTokenType.NEGATIVE_INTEGER, parser.nextToken())
                assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                assertEquals("-18446744073709551616", mapCtx.currentName)
                assertEquals("$[-18446744073709551616][0]", parser.containerPath())
                parser.skipChildren()

                // Entry 3: -0.0 -> [3]
                assertEquals(CborTokenType.FLOAT, parser.nextToken())
                assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                assertEquals("-0.0", mapCtx.currentName)
                assertEquals("$[-0.0][0]", parser.containerPath())
                parser.skipChildren()

                // Entry 4: h'cafe' -> [4]
                assertEquals(CborTokenType.BYTE_STRING, parser.nextToken())
                assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                assertEquals("h'cafe'", mapCtx.currentName)
                assertEquals("$[h'cafe'][0]", parser.containerPath())
                parser.skipChildren()

                // Entry 5: [1, "x"] -> [5]
                assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                parser.skipChildren()
                assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                assertEquals("[1, \"x\"]", mapCtx.currentName)
                assertEquals("$[[1, \"x\"]][0]", parser.containerPath())
                parser.skipChildren()

                assertEquals(CborTokenType.END_MAP, parser.nextToken())
                assertNull(parser.nextToken())
            }
        }

    @Test
    fun `large 32768-byte pipe unwinds open frames on window tree-build failure without phantom end tokens`(): Unit =
        runBlocking {
            // 82 a1 61 6b 1c ("k": reserved info 28) followed by a valid root item 62 6f 6b ("ok")
            // Under requirePreferredSerialization = true and bufferSize = 32_768 (> 16_384),
            // tryReadCompleteRootItemFromPipeWindow executes its in-window token loop and must unwind open frames on failure.
            val wire = "82a1616b1c626f6b".hexToByteArray()
            val strictCfg = CborDecoderConfig(requirePreferredSerialization = true)

            val pipe = CborBytePipe(capacity = 32_768L)
            pipe.write(wire)
            pipe.close()
            CborParser(pipe, strictCfg).use { parser ->
                assertFailsWith<CborException> { parser.readDataItem() }
                assertEquals(0, parser.nestingDepth)
                assertTrue(parser.readContext.inRoot)
                assertNull(parser.currentToken)
                // Next item in stream is decoded cleanly with zero phantom END_MAP / END_ARRAY tokens
                assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                assertEquals("ok", parser.readText())
                assertNull(parser.nextToken())
            }

            val channel = CborChannel(bufferSize = 32_768L, decoderConfig = strictCfg)
            channel.write(LongByteBuffer.wrap(wire))
            channel.close()
            assertFailsWith<CborException> { channel.read() }
            assertEquals(CborTextString("ok"), channel.read())
            assertFailsWith<CborException> { channel.read() }
        }

    @Test
    fun `readCurrentDataItem on pipe caches materialized tagged strings for readBytes readText and repeat calls`(): Unit =
        runBlocking {
            // Array of [0("2026-12-06T00:00:00Z"), 24(h'63666f6f')] streamed through a small pipe
            val expectedText = "2026-12-06T00:00:00Z"
            val expectedBytes = "63666f6f".hexToByteArray()
            val doc =
                CborArray(
                    mutableListOf(
                        CborTextString(expectedText, CborTag(0uL)),
                        CborByteString(expectedBytes, CborTag(24uL)),
                    ),
                )
            val wire = Cbor.encodeToByteArray(doc)

            for (detachFirst in listOf(false, true)) {
                val pipe = CborBytePipe(capacity = 16L)
                val writer = CoroutineScopeLoop.feedAsync(this, pipe, wire, chunkSize = 3)
                CborParser(pipe).use { parser ->
                    assertEquals(CborTokenType.START_ARRAY, parser.nextToken())

                    // Element 1: TAG(0) wrapping TEXT_STRING
                    assertEquals(CborTokenType.TAG, parser.nextToken())
                    assertEquals(0uL, parser.tagValue)
                    val firstTextItem =
                        if (detachFirst) {
                            parser.readCurrentDetachedDataItem()
                        } else {
                            parser.readCurrentDataItem()
                        }
                    assertEquals(CborTextString(expectedText, CborTag(0uL)), firstTextItem)
                    assertEquals(CborTokenType.TEXT_STRING, parser.currentToken)
                    assertEquals(expectedText, parser.readText())
                    assertEquals(expectedText, parser.readTextBlocking())
                    assertEquals(firstTextItem, parser.readCurrentDataItem())
                    assertEquals(firstTextItem, parser.readCurrentDetachedDataItem())

                    // Element 2: TAG(24) wrapping BYTE_STRING
                    assertEquals(CborTokenType.TAG, parser.nextToken())
                    assertEquals(24uL, parser.tagValue)
                    val firstBytesItem =
                        if (detachFirst) {
                            parser.readCurrentDetachedDataItem()
                        } else {
                            parser.readCurrentDataItem()
                        }
                    assertEquals(CborByteString(expectedBytes, CborTag(24uL)), firstBytesItem)
                    assertEquals(CborTokenType.BYTE_STRING, parser.currentToken)
                    assertContentEquals(expectedBytes, parser.readBytes())
                    assertContentEquals(expectedBytes, parser.readBytesBlocking())
                    assertEquals(firstBytesItem, parser.readCurrentDataItem())
                    assertEquals(firstBytesItem, parser.readCurrentDetachedDataItem())

                    assertEquals(CborTokenType.END_ARRAY, parser.nextToken())
                    assertNull(parser.nextToken())
                }
                writer.join()
            }
        }

    @Test
    fun `currentName resolves non-destructively across partial readPayloadBytes ring wraparound unbuffered pipes and long keys`(): Unit =
        runBlocking {
            // 1. Unbuffered pipe key returns null without consuming bytes, then resolves across prefix + ring wraparound
            val pipe = CborBytePipe(capacity = 16L)
            // Advance ring readPos/writePos near wrap boundary (12 bytes written and read)
            val warmup = ByteArray(12) { 0x01 }
            pipe.write(warmup)
            CborParser(pipe).use { parser ->
                repeat(12) {
                    assertEquals(CborInteger(1), parser.readDataItem())
                }

                // Write map header + text key header (length 10: "wrapKeyXYZ") + first 3 bytes ("wra")
                // Ring readPos is 12 out of 16, so bytes wrap around offset 16 -> 0!
                pipe.write("a16a".hexToByteArray() + "wra".encodeToByteArray())
                assertEquals(CborTokenType.START_MAP, parser.nextToken())
                assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())

                // Only 3 of 10 key bytes are buffered -> currentName returns null without draining anything
                assertNull(parser.currentName)

                // Read 2 bytes ("wr") via readPayloadBytes; 8 bytes remain (only 1 byte "a" buffered so far)
                val streamedKey = ByteArray(10)
                assertEquals(2, parser.readPayloadBytes(streamedKey, 0, 2))
                assertNull(parser.currentName)

                // Write remaining 7 key bytes ("pKeyXYZ") + map value 42 (0x18 0x2a), wrapping around ring capacity 16
                pipe.write("pKeyXYZ".encodeToByteArray() + "182a".hexToByteArray())
                pipe.close()

                // Now all unread key bytes are buffered across ring wraparound -> currentName resolves full 10-byte key!
                assertEquals("wrapKeyXYZ", parser.currentName)

                // Drain remaining 8 bytes via readPayloadBytes to prove zero bytes were lost or consumed by currentName
                var pos = 2
                while (true) {
                    val n = parser.readPayloadBytes(streamedKey, pos, minOf(3, streamedKey.size - pos))
                    if (n == -1) break
                    pos += n
                }
                assertEquals(10, pos)
                assertEquals("wrapKeyXYZ", streamedKey.decodeToString())
                assertEquals("wrapKeyXYZ", parser.currentName)

                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                assertEquals(42L, parser.longValue)
                assertEquals("wrapKeyXYZ", parser.currentName)
                assertEquals(CborTokenType.END_MAP, parser.nextToken())
                assertNull(parser.nextToken())
            }

            // 2. Multi-chunk untagged text keys > 64 bytes under FULL, BOUNDED, and NONE (with readPayloadBytes & indefinite chunks)
            val longDefKey = "longKey_" + "0123456789abcdef".repeat(9) // 152 bytes (> 64B)
            val longIndefPart1 = "indefKey_" + "abcdefghij".repeat(4) // 49 bytes
            val longIndefPart2 = "_tail_" + "klmnopqrst".repeat(5) // 56 bytes (total 105B > 64B)
            val longIndefKey = longIndefPart1 + longIndefPart2

            val bos = java.io.ByteArrayOutputStream()
            bos.write(0xa2) // map(2)
            val defBytes = longDefKey.encodeToByteArray()
            bos.write(0x78)
            bos.write(defBytes.size)
            bos.write(defBytes)
            bos.write(0x01)
            bos.write(0x7f) // (_
            val p1Bytes = longIndefPart1.encodeToByteArray()
            bos.write(0x78)
            bos.write(p1Bytes.size)
            bos.write(p1Bytes)
            val p2Bytes = longIndefPart2.encodeToByteArray()
            bos.write(0x78)
            bos.write(p2Bytes.size)
            bos.write(p2Bytes)
            bos.write(0xff) // )
            bos.write(0x02)
            val longMapWire = bos.toByteArray()

            for (tracking in listOf(MapKeyTracking.FULL, MapKeyTracking.BOUNDED, MapKeyTracking.NONE)) {
                val cfg = CborDecoderConfig(mapKeyTracking = tracking)

                // Synchronous pipe check: read 80 bytes (>64B) via readPayloadBytes, peek remaining 72 bytes via currentName mid-key!
                val midPipe = CborBytePipe(capacity = 512L)
                midPipe.write(longMapWire, 0, 83) // map(2) + 0x78 0x98 + first 80 key bytes
                CborParser(midPipe, cfg).use { midParser ->
                    assertEquals(CborTokenType.START_MAP, midParser.nextToken())
                    assertEquals(CborTokenType.TEXT_STRING, midParser.nextToken())
                    val midAcc = ByteArray(defBytes.size)
                    var midRead = 0
                    while (midRead < 80) {
                        val n = midParser.readPayloadBytes(midAcc, midRead, minOf(30, 80 - midRead))
                        assertTrue(n > 0)
                        midRead += n
                    }
                    // Remaining 72 key bytes not yet buffered -> currentName is null
                    assertNull(midParser.currentName)
                    // Buffer remaining bytes -> mid-key currentName resolves all 152 bytes from mapArena prefix + pipe ring peek!
                    midPipe.write(longMapWire, 83, longMapWire.size - 83)
                    midPipe.close()
                    assertEquals(longDefKey, midParser.currentName)
                    while (true) {
                        val n = midParser.readPayloadBytes(midAcc, midRead, minOf(29, midAcc.size - midRead))
                        if (n == -1) break
                        midRead += n
                    }
                    assertEquals(defBytes.size, midRead)
                    assertEquals(longDefKey, midAcc.decodeToString())
                }

                val p = CborBytePipe(capacity = 32L)
                val writer = CoroutineScopeLoop.feedAsync(this, p, longMapWire, chunkSize = 19)
                CborParser(p, cfg).use { parser ->
                    assertEquals(CborTokenType.START_MAP, parser.nextToken())
                    val mapCtx = parser.readContext

                    // Entry 1: >64B definite text key read in 40B + 40B chunks via readPayloadBytes, inspecting currentName
                    assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                    val acc = ByteArray(defBytes.size)
                    var readTotal = 0
                    while (readTotal < 80) {
                        val n = parser.readPayloadBytes(acc, readTotal, minOf(25, 80 - readTotal))
                        assertTrue(n > 0)
                        readTotal += n
                    }
                    // Finish remaining bytes via readPayloadBytes while checking currentName once buffered or completed
                    while (true) {
                        val n = parser.readPayloadBytes(acc, readTotal, minOf(23, acc.size - readTotal))
                        if (n == -1) break
                        readTotal += n
                    }
                    assertEquals(defBytes.size, readTotal)
                    assertEquals(longDefKey, acc.decodeToString())
                    assertEquals(longDefKey, parser.currentName)

                    assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                    assertEquals(1L, parser.longValue)
                    assertEquals(longDefKey, parser.currentName)
                    assertEquals(longDefKey, mapCtx.currentName)

                    // Entry 2: >64B indefinite text key returns null while keyActive, then exact full string on value
                    assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, parser.nextToken())
                    assertNull(parser.currentName)
                    assertNull(mapCtx.currentName)
                    assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                    assertEquals(longIndefPart1, parser.readText())
                    assertNull(mapCtx.currentName)
                    assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                    assertEquals(longIndefPart2, parser.readText())
                    assertEquals(CborTokenType.END_INDEFINITE_TEXT_STRING, parser.nextToken())
                    assertEquals(longIndefKey, parser.currentName)

                    assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                    assertEquals(2L, parser.longValue)
                    assertEquals(longIndefKey, parser.currentName)
                    assertEquals(longIndefKey, mapCtx.currentName)

                    assertEquals(CborTokenType.END_MAP, parser.nextToken())
                    assertNull(parser.nextToken())
                }
                writer.join()
            }

            // 3. Invalid UTF-8 during currentName peek after partial multi-byte readPayloadBytes restores UTF-8 state
            // Key length 4: 'a' (0x61), 0xe2 (3-byte lead), 0x28 (invalid continuation!), 'z' (0x7a)
            val invalidKeyMap = "a16461e2287a01".hexToByteArray()
            CborParser.fromBytes(invalidKeyMap).use { parser ->
                assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                val firstTwo = ByteArray(2)
                // Reads 'a' and lead byte 0xe2 -> utf8Needed == 2, utf8CheckSecond == true
                assertEquals(2, parser.readPayloadBytesBlocking(firstTwo, 0, 2))
                assertFailsWith<CborException> { parser.currentName }
                // Subsequent readPayloadBytesBlocking still sees the exact unread invalid continuation byte 0x28 and fails cleanly
                val rest = ByteArray(2)
                val ex = assertFailsWith<CborException> { parser.readPayloadBytesBlocking(rest, 0, 2) }
                assertEquals(0x28, ex.offendingByte)
            }
        }

    @Test
    fun `open container readDataItem guards scalar fast-path maps definite ends and valid or malformed 0xff breaks`(): Unit =
        runBlocking {
            // Part A: Indefinite byte/text strings & empty definite containers preserve boundaries across slice, pipe, and channel
            // Stream: [] + {} + (_ h'aa') + (_ "hi") + [9]
            val containersWire = ("80" + "a0" + "5f41aaff" + "7f626869ff" + "8109").hexToByteArray()
            for (mode in listOf("slice", "pipe-fast", "pipe-1b", "channel")) {
                val parser =
                    when (mode) {
                        "slice" -> CborParser.fromBytes(containersWire)
                        "pipe-fast" -> {
                            val pipe = CborBytePipe(128L)
                            CoroutineScopeLoop.feedAsync(this, pipe, containersWire, chunkSize = containersWire.size)
                            CborParser(pipe)
                        }
                        "pipe-1b" -> {
                            val pipe = CborBytePipe(16L)
                            CoroutineScopeLoop.feedAsync(this, pipe, containersWire, chunkSize = 1)
                            CborParser(pipe)
                        }
                        else -> {
                            val ch = CborChannel(64L)
                            ch.write(LongByteBuffer.wrap(containersWire))
                            ch.close()
                            ch.parser()
                        }
                    }

                parser.use { p ->
                    // Empty definite array []
                    assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                    assertFailsWith<CborException> { p.readDataItem() }
                    assertFailsWith<CborException> { p.readDataItemOrNull() }
                    assertEquals(1, p.nestingDepth)
                    assertEquals(CborTokenType.END_ARRAY, p.nextToken())
                    assertEquals(0, p.nestingDepth)

                    // Empty definite map {}
                    assertEquals(CborTokenType.START_MAP, p.nextToken())
                    assertFailsWith<CborException> { p.readDataItem() }
                    assertFailsWith<CborException> { p.readDataItemOrNull() }
                    assertEquals(1, p.nestingDepth)
                    assertEquals(CborTokenType.END_MAP, p.nextToken())
                    assertEquals(0, p.nestingDepth)

                    // Indefinite byte string (_ h'aa')
                    assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, p.nextToken())
                    val chunkBytes = p.readDataItem() as CborByteString
                    assertContentEquals(byteArrayOf(0xaa.toByte()), chunkBytes.toByteArray())
                    val bstrBreakEx = assertFailsWith<CborException> { p.readDataItemOrNull() }
                    assertEquals(0xff, bstrBreakEx.offendingByte)
                    assertEquals(1, p.nestingDepth)
                    assertEquals(CborTokenType.END_INDEFINITE_BYTE_STRING, p.nextToken())
                    assertEquals(0, p.nestingDepth)

                    // Indefinite text string (_ "hi")
                    assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, p.nextToken())
                    assertEquals(CborTextString("hi"), p.readDataItem())
                    val tstrBreakEx = assertFailsWith<CborException> { p.readDataItem() }
                    assertEquals(0xff, tstrBreakEx.offendingByte)
                    assertEquals(1, p.nestingDepth)
                    assertEquals(CborTokenType.END_INDEFINITE_TEXT_STRING, p.nextToken())
                    assertEquals(0, p.nestingDepth)

                    // Trailing [9] materialized via readCurrentDataItem()
                    assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                    assertEquals(CborArray(mutableListOf(CborInteger(9))), p.readCurrentDataItem())
                    assertNull(p.readDataItemOrNull())
                    assertFailsWith<CborException> { p.readDataItem() }
                }
            }

            // Part B: Malformed 0xff bytes at root, after TAG, in non-empty definite containers, and in map values
            // still advance past 0xff and throw CborException across slice, pipe, and CborChannel.parser().
            // Stream:
            //   1) ff (malformed break at root)
            //   2) 01 (valid root int 1)
            //   3) c0 ff (malformed break after TAG 0 via readDataItem)
            //   4) c1 ff (malformed break after nextToken()==TAG 1 then readDataItem)
            //   5) 02 (valid root int 2)
            //   6) 82 ff 03 (definite 2-element array with malformed break at index 0, then valid 3)
            //   7) bf 61 61 ff 61 62 04 ff (indefinite map {_ "a": <bad ff>, "b": 4 })
            //   8) a2 61 78 ff 61 79 05 (definite map {"x": <bad ff>, "y": 5})
            val malformedBreakStream =
                (
                    "ff" +
                        "01" +
                        "c0ff" +
                        "c1ff" +
                        "02" +
                        "82ff03" +
                        "bf6161ff616204ff" +
                        "a26178ff617905"
                ).hexToByteArray()

            for (mode in listOf("slice", "pipe-fast", "pipe-chunked", "channel")) {
                val parser =
                    when (mode) {
                        "slice" -> CborParser.fromBytes(malformedBreakStream)
                        "pipe-fast" -> {
                            val pipe = CborBytePipe(128L)
                            CoroutineScopeLoop.feedAsync(this, pipe, malformedBreakStream, chunkSize = malformedBreakStream.size)
                            CborParser(pipe)
                        }
                        "pipe-chunked" -> {
                            val pipe = CborBytePipe(16L)
                            CoroutineScopeLoop.feedAsync(this, pipe, malformedBreakStream, chunkSize = 2)
                            CborParser(pipe)
                        }
                        else -> {
                            val ch = CborChannel(128L)
                            ch.write(LongByteBuffer.wrap(malformedBreakStream))
                            ch.close()
                            ch.parser()
                        }
                    }

                parser.use { p ->
                    // 1) Root 0xff advances and throws
                    val rootEx = assertFailsWith<CborException> { p.readDataItemOrNull() }
                    assertEquals(0xff, rootEx.offendingByte)
                    assertEquals(CborInteger(1), p.readDataItem())

                    // 3) TAG 0 followed by 0xff via readDataItem advances and throws
                    val tagEx1 = assertFailsWith<CborException> { p.readDataItem() }
                    assertEquals(0xff, tagEx1.offendingByte)

                    // 4) nextToken() == TAG 1 followed by readDataItem on 0xff advances and throws
                    assertEquals(CborTokenType.TAG, p.nextToken())
                    val tagEx2 = assertFailsWith<CborException> { p.readDataItemOrNull() }
                    assertEquals(0xff, tagEx2.offendingByte)
                    assertEquals(CborInteger(2), p.readDataItem())

                    // 6) Non-empty definite array [ <bad ff>, 3 ]
                    assertEquals(CborTokenType.START_ARRAY, p.nextToken())
                    val defArrEx = assertFailsWith<CborException> { p.readDataItem() }
                    assertEquals(0xff, defArrEx.offendingByte)
                    assertEquals(1, p.nestingDepth)
                    assertEquals(CborInteger(3), p.readDataItem())
                    assertFailsWith<CborException> { p.readDataItemOrNull() }
                    assertEquals(CborTokenType.END_ARRAY, p.nextToken())

                    // 7) Indefinite map {_ "a": <bad ff>, "b": 4 }
                    assertEquals(CborTokenType.START_MAP, p.nextToken())
                    assertEquals(CborTextString("a"), p.readDataItem())
                    assertTrue(p.readContext.expectingValue)
                    val indefValEx = assertFailsWith<CborException> { p.readDataItemOrNull() }
                    assertEquals(0xff, indefValEx.offendingByte)
                    assertTrue(p.readContext.expectingFieldName)
                    assertEquals(CborTextString("b"), p.readDataItem())
                    assertEquals(CborInteger(4), p.readDataItem())
                    // Closing 0xff of indefinite map is NOT consumed by readDataItemOrNull!
                    assertFailsWith<CborException> { p.readDataItemOrNull() }
                    assertEquals(1, p.nestingDepth)
                    assertEquals(CborTokenType.END_MAP, p.nextToken())
                    assertEquals(0, p.nestingDepth)

                    // 8) Definite map {"x": <bad ff>, "y": 5}
                    assertEquals(CborTokenType.START_MAP, p.nextToken())
                    assertEquals(CborTextString("x"), p.readDataItem())
                    val defValEx = assertFailsWith<CborException> { p.readDataItem() }
                    assertEquals(0xff, defValEx.offendingByte)
                    assertEquals(CborTextString("y"), p.readDataItem())
                    assertEquals(CborInteger(5), p.readDataItem())
                    assertFailsWith<CborException> { p.readDataItemOrNull() }
                    assertEquals(CborTokenType.END_MAP, p.nextToken())
                    assertNull(p.readDataItemOrNull())
                }
            }

            // Part C: Mixing nextToken() on map keys with readDataItem() on fast-path scalar values enforces FULL and BOUNDED tracking
            val mixedTokenAndFastScalarWire = ("a3" + "616101" + "028109" + "0203").hexToByteArray() // {"a": 1, 2: [9], 2: 3}
            for (tracking in listOf(MapKeyTracking.FULL, MapKeyTracking.BOUNDED)) {
                val cfg = CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT, mapKeyTracking = tracking)
                val pipe = CborBytePipe(64L)
                pipe.write(mixedTokenAndFastScalarWire)
                pipe.close()
                CborParser(pipe, cfg).use { p ->
                    assertEquals(CborTokenType.START_MAP, p.nextToken())
                    assertEquals("a", p.nextFieldName())
                    assertEquals(CborInteger(1), p.readDataItem()) // fast-path scalar value records "a"

                    assertEquals(CborInteger(2), p.readDataItem()) // fast-path scalar key clears "a" & sets fieldId 2
                    assertEquals(2L, p.readContext.currentFieldId)
                    assertEquals(CborArray(mutableListOf(CborInteger(9))), p.readDataItem()) // container value records 2 without false "a" dup

                    assertEquals(CborInteger(2), p.readDataItem()) // duplicate scalar key 2
                    val dupEx = assertFailsWith<CborException> { p.readDataItem() } // fast-path scalar value rejects duplicate 2
                    assertTrue(dupEx.message!!.contains("Duplicate map key"), "Unexpected: ${dupEx.message}")
                    assertEquals(CborTokenType.END_MAP, p.nextToken())
                    assertNull(p.readDataItemOrNull())
                }
            }
        }

    private fun buildRawMapWithKeys(keys: List<String>): ByteArray {
        val bos = java.io.ByteArrayOutputStream()
        bos.write(0xa0 or keys.size)
        for ((idx, key) in keys.withIndex()) {
            val kb = key.encodeToByteArray()
            bos.write(0x60 or kb.size)
            bos.write(kb)
            bos.write(idx and 0x17)
        }
        return bos.toByteArray()
    }

    private object CoroutineScopeLoop {
        fun feedAsync(
            scope: kotlinx.coroutines.CoroutineScope,
            pipe: CborBytePipe,
            bytes: ByteArray,
            chunkSize: Int,
        ) = scope.launch(Dispatchers.Default) {
            var offset = 0
            while (offset < bytes.size) {
                val n = minOf(chunkSize, bytes.size - offset)
                pipe.write(bytes, offset, n)
                offset += n
            }
            pipe.close()
        }
    }
}
