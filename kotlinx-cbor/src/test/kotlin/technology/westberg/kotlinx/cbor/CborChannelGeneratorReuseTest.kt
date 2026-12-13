package technology.westberg.kotlinx.cbor

import com.sun.management.ThreadMXBean
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CborChannelGeneratorReuseTest {
    @Test
    fun `single-item writes with and without caller buffer deliver immediately without close`(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val sampleMapWire =
                    Cbor.encodeToByteArray(
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborTextString("k") to CborInteger(99L),
                                CborTextString("v") to CborByteString(byteArrayOf(1, 2, 3, 4)),
                            ),
                        ),
                    )
                val items =
                    listOf<CborDataItem>(
                        CborInteger(0L),
                        CborInteger(-1_000_000_000_000L, tag = CborTag(1uL)),
                        CborSimpleValue.TRUE,
                        CborSimpleValue(32u, tag = CborTag(55799uL)),
                        CborFloat(1.5, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                        CborFloat(3.25f, tag = CborTag(42uL)),
                        CborByteString(byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte(), 0xef.toByte())),
                        CborTextString("hello-rfc8742-λ", tag = CborTag(32uL)),
                        Cbor.decodeFull(sampleMapWire),
                    )

                val channel = CborChannel()
                val reusableBuffer = LongByteBuffer.allocate(128)
                for (item in items) {
                    val expectedHex = Cbor.encodeToByteArray(item).toHexString()
                    channel.assertChannelEncode(expectedHex to item)
                    channel.assertChannelEncode(expectedHex to item, buffer = reusableBuffer)
                }
            }
        }

    @Test
    fun `high-volume byte-only streaming coalesces chunks and defers pipe and parser allocation`(): Unit =
        runBlocking {
            withTimeout(20_000L) {
                val bean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
                bean?.let { if (!it.isThreadAllocatedMemoryEnabled) it.isThreadAllocatedMemoryEnabled = true }
                val tid = Thread.currentThread().threadId()

                val prototypeMap =
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborTextString("id") to CborInteger(42_000_123L),
                            CborTextString("type") to CborTextString("transaction_event"),
                            CborTextString("active") to CborSimpleValue.TRUE,
                            CborTextString("tags") to
                                CborArray(
                                    mutableListOf<CborDataItem>(
                                        CborInteger(1L),
                                        CborInteger(256L),
                                        CborTextString("ledger"),
                                    ),
                                ),
                            CborTextString("hash") to CborByteString(ByteArray(32) { (it * 7 + 3).toByte() }),
                        ),
                    )
                val mapBytes = Cbor.encodeToByteArray(prototypeMap)
                val sliceMaps = Array(5_000) { Cbor.decodeFull(mapBytes) as CborMap }

                // Warm up once before measuring allocations
                run {
                    val warmupChannel = CborChannel()
                    val col =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            warmupChannel.asByteBufferFlow().collect { }
                        }
                    for (i in 0 until 500) warmupChannel.write(sliceMaps[i])
                    warmupChannel.close()
                    col.await()
                }

                val mapChannel = CborChannel()
                assertFalse(mapChannel.hasAllocatedBytePipe(), "CborBytePipe must not be allocated eagerly")
                assertFalse(mapChannel.hasAllocatedParser(), "CborParser must not be allocated eagerly")

                val mapOut = ByteArrayOutputStream(mapBytes.size * sliceMaps.size)
                var mapChunks = 0
                val allocStartMaps = bean?.getThreadAllocatedBytes(tid) ?: -1L
                val mapCollector =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        mapChannel.asByteBufferFlow().collect { chunk ->
                            mapChunks++
                            val bytes = chunk.toByteArray()
                            mapOut.write(bytes)
                        }
                    }
                for (m in sliceMaps) {
                    mapChannel.write(m)
                }
                mapChannel.close()
                mapCollector.await()
                val allocEndMaps = bean?.getThreadAllocatedBytes(tid) ?: -1L

                assertFalse(
                    mapChannel.hasAllocatedBytePipe(),
                    "Byte-only streaming must never instantiate CborBytePipe",
                )
                assertFalse(
                    mapChannel.hasAllocatedParser(),
                    "Byte-only streaming must never instantiate CborParser",
                )
                assertTrue(
                    mapChunks < 200,
                    "Expected coalesced chunks (< 200) for 5,000 maps, got $mapChunks",
                )
                assertEquals(mapBytes.size * sliceMaps.size, mapOut.size())
                if (allocStartMaps >= 0L && allocEndMaps >= 0L) {
                    val allocatedMapsBytes = allocEndMaps - allocStartMaps
                    // Including mapOut.write(chunk.toByteArray()) in test (~0.96 MiB), total must stay well below 3.24 MiB
                    assertTrue(
                        allocatedMapsBytes < 3_397_386L,
                        "Expected < 3.24 MiB allocated for 5,000 slice maps, got $allocatedMapsBytes bytes",
                    )
                }

                // Accessing bytePipe afterwards initializes it lazily in closed state with 0 unread bytes
                assertEquals(0L, mapChannel.bytePipe.unreadBytes)
                assertTrue(mapChannel.bytePipe.isClosed)
                assertTrue(mapChannel.hasAllocatedBytePipe())
                assertFalse(mapChannel.hasAllocatedParser())

                // Stream 5,000 CborInteger items and verify elimination of 17,024 B/item generator allocation
                val integers = Array(5_000) { CborInteger(it.toLong()) }
                val intChannel = CborChannel()
                var intChunks = 0
                var intTotalBytes = 0L
                val allocStartInts = bean?.getThreadAllocatedBytes(tid) ?: -1L
                val intCollector =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        intChannel.asByteBufferFlow().collect { chunk ->
                            intChunks++
                            intTotalBytes += chunk.remaining()
                        }
                    }
                for (v in integers) {
                    intChannel.write(v)
                }
                intChannel.close()
                intCollector.await()
                val allocEndInts = bean?.getThreadAllocatedBytes(tid) ?: -1L

                assertFalse(intChannel.hasAllocatedBytePipe())
                assertFalse(intChannel.hasAllocatedParser())
                assertTrue(intChunks <= 16, "Expected coalesced chunks (<= 16) for 5,000 integers, got $intChunks")
                assertTrue(intTotalBytes > 10_000L)
                if (allocStartInts >= 0L && allocEndInts >= 0L) {
                    val allocatedPerInt = (allocEndInts - allocStartInts).toDouble() / integers.size
                    assertTrue(
                        allocatedPerInt < 200.0,
                        "Expected < 200 B/item amortized allocation for 5,000 integers, got $allocatedPerInt B/item",
                    )
                }
            }
        }

    @Test
    fun `caller LongByteBuffer stages small, oversized, and streaming items without internal buffer allocation`(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val channel = CborChannel()
                val callerBuffer = LongByteBuffer.allocate(32)
                val out = ByteArrayOutputStream()
                var chunkCount = 0

                val collector =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        channel.asByteBufferFlow().collect { chunk ->
                            chunkCount++
                            out.write(chunk.toByteArray())
                        }
                    }

                val oversizedBytes = ByteArray(500) { (it * 13 + 5).toByte() }
                val items =
                    listOf<CborDataItem>(
                        CborInteger(7L),
                        CborTextString("short"),
                        CborByteString(oversizedBytes),
                        CborTextString(
                            chunked = true,
                            chunkWriterFlow =
                                flow {
                                    emit(CborTextString("streaming-part-one-exceeding-32-bytes-easily"))
                                    emit(CborTextString("-and-part-two-with-unicode-🚀"))
                                },
                        ),
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborTextString("a") to CborInteger(1L),
                                CborTextString("b") to CborByteString(ByteArray(96) { it.toByte() }),
                            ),
                        ),
                    )

                // Reusing the same callerBuffer repeatedly without clearing it manually
                for (item in items) {
                    channel.write(item, callerBuffer)
                }
                assertFalse(
                    channel.hasAllocatedGeneratorDefaultBuffer(),
                    "Caller LongByteBuffer >= MIN_CHUNK_SIZE must avoid internal generator defaultBuffer allocation",
                )
                assertFalse(channel.hasAllocatedBytePipe())

                channel.close()
                collector.await()
                assertTrue(chunkCount >= 1)

                val decoded = Cbor.decodeSequence(out.toByteArray())
                assertEquals(items.size, decoded.size)
                assertEquals<CborDataItem>(CborInteger(7L), decoded[0])
                assertEquals<CborDataItem>(CborTextString("short"), decoded[1])
                assertContentEquals(oversizedBytes, (decoded[2] as CborByteString).longByteBuffer.toByteArray())
                assertEquals(
                    "streaming-part-one-exceeding-32-bytes-easily-and-part-two-with-unicode-🚀",
                    (decoded[3] as CborTextString).value,
                )

                // Undersized buffer (< MIN_CHUNK_SIZE = 16) safely falls back to internal staging buffer
                val tinyCallerBuf = LongByteBuffer.allocate(8)
                val fallbackChannel = CborChannel()
                val singleAsync =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        fallbackChannel.asByteBufferFlow().first()
                    }
                fallbackChannel.write(CborInteger(123456L), tinyCallerBuf)
                assertEquals<CborDataItem>(CborInteger(123456L), Cbor.decodeFull(singleAsync.await().toByteArray()))
                assertTrue(fallbackChannel.hasAllocatedGeneratorDefaultBuffer())
            }
        }

    @Test
    fun `staged bytes flush when subscriber awaits, item readers run, or raw write executes`(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                // 1. Subscriber drains queued chunk and awaits staged bytes WITHOUT close()
                val channel = CborChannel()
                val receivedItems = ArrayList<CborDataItem>()
                val gate = CompletableDeferred<Unit>()
                val collector =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        var seenChunks = 0
                        channel.asByteBufferFlow().collect { chunk ->
                            seenChunks++
                            if (seenChunks == 1) {
                                // Hold subscriber busy after receiving chunk 1 so subsequent writes stage
                                gate.await()
                            }
                            receivedItems.addAll(Cbor.decodeSequence(chunk.toByteArray()))
                            if (receivedItems.size == 10) {
                                throw kotlinx.coroutines.CancellationException("Done")
                            }
                        }
                    }

                // Write item 0 (wakes awaiting collector -> chunk 1) and items 1..9 (stage while collector awaits gate)
                for (i in 0 until 10) {
                    channel.write(CborInteger(i.toLong()))
                }
                gate.complete(Unit)
                try {
                    collector.await()
                } catch (_: Throwable) {
                    // collector cancels after receiving expected items
                }
                assertEquals<List<CborDataItem>>((0L until 10L).map { CborInteger(it) }, receivedItems)

                // 2. Interleaving write(dataItem) with raw write(LongByteBuffer) and write(ByteBuffer) preserves order and raw boundaries
                val mixedChannel = CborChannel()
                val mixedGate = CompletableDeferred<Unit>()
                val chunksHex = ArrayList<String>()
                val mixedSub =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        var idx = 0
                        mixedChannel.asByteBufferFlow().take(4).collect { chunk ->
                            idx++
                            if (idx == 1) mixedGate.await()
                            chunksHex.add(chunk.toByteArray().toHexString())
                        }
                    }
                mixedChannel.write(CborInteger(1L)) // chunk 1 ("01")
                mixedChannel.write(CborInteger(2L)) // staged ("02")
                mixedChannel.write(CborInteger(3L)) // staged ("0203")
                mixedChannel.write(LongByteBuffer.wrap(byteArrayOf(0x04))) // flushes "0203" as chunk 2, emits raw "04" as chunk 3
                mixedChannel.write(ByteBuffer.wrap(byteArrayOf(0x05))) // emits raw "05" as chunk 4 (not coalesced with "04")
                mixedGate.complete(Unit)
                mixedSub.await()
                assertEquals(listOf("01", "0203", "04", "05"), chunksHex)

                // 3. CborChannel.parser() reads staged write(CborDataItem) bytes without hanging while preserving subscriber bytes
                val parserCh = CborChannel()
                val parserGate = CompletableDeferred<Unit>()
                val parserSubBytes = ByteArrayOutputStream()
                val parserSub =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        var seen = 0
                        parserCh.asByteBufferFlow().collect { chunk ->
                            seen++
                            parserSubBytes.write(chunk.toByteArray())
                            if (seen == 1) parserGate.await()
                        }
                    }
                parserCh.write(CborInteger(100L)) // wakes subscriber -> pauses at parserGate
                parserCh.write(CborInteger(101L)) // queued in subscriber
                parserCh.write(CborTextString("staged-for-parser")) // staged in channelGenerator!
                parserCh.write(CborArray(mutableListOf(CborInteger(7L), CborInteger(8L)))) // staged in channelGenerator!

                val p = parserCh.parser()
                assertEquals<CborDataItem>(CborTextString("staged-for-parser"), p.readDataItem())
                assertEquals(CborTokenType.START_ARRAY, p.nextTokenBlocking())
                assertEquals(CborTokenType.UNSIGNED_INTEGER, p.nextToken())
                assertEquals(7L, p.longValue)
                assertEquals<CborDataItem>(CborInteger(8L), p.readDataItemBlocking())
                assertEquals(CborTokenType.END_ARRAY, p.nextToken())

                parserGate.complete(Unit)
                parserCh.close()
                parserSub.await()
                assertEquals<List<CborDataItem>>(
                    listOf(
                        CborInteger(100L),
                        CborInteger(101L),
                        CborTextString("staged-for-parser"),
                        CborArray(mutableListOf(CborInteger(7L), CborInteger(8L))),
                    ),
                    Cbor.decodeSequence(parserSubBytes.toByteArray()),
                )

                // 4. Tiny bufferSize (< MIN_CHUNK_SIZE = 16) + full subscriber queue flushes staged slices incrementally without deadlock
                val tinyStagedCh = CborChannel(bufferSize = 4L)
                val tinyGate = CompletableDeferred<Unit>()
                val tinySubBytes = ByteArrayOutputStream()
                val tinySub =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        var seen = 0
                        tinyStagedCh.asByteBufferFlow().collect { chunk ->
                            seen++
                            tinySubBytes.write(chunk.toByteArray())
                            if (seen == 1) tinyGate.await()
                        }
                    }
                // Wake subscriber (chunk 1) and fill its 4-slot queue with uncoalesced raw chunks while paused
                tinyStagedCh.write(ByteBuffer.wrap(byteArrayOf(0x01)))
                repeat(4) { idx ->
                    tinyStagedCh.write(ByteBuffer.wrap(byteArrayOf((idx + 2).toByte())))
                }
                // Stage 13 bytes (> 4-byte pipe capacity, <= 16-byte generator chunk size) while subscriber queue is full
                val stagedPayload = CborTextString("twelve-bytes") // 1 + 12 = 13 wire bytes
                tinyStagedCh.write(stagedPayload)

                val tinyParser = tinyStagedCh.parser()
                assertEquals<CborDataItem>(stagedPayload, tinyParser.readDataItem())

                tinyGate.complete(Unit)
                tinyStagedCh.close()
                tinySub.await()
                assertEquals<List<CborDataItem>>(
                    listOf(
                        CborInteger(1L),
                        CborInteger(2L),
                        CborInteger(3L),
                        CborInteger(4L),
                        CborInteger(5L),
                        stagedPayload,
                    ),
                    Cbor.decodeSequence(tinySubBytes.toByteArray()),
                )
            }
        }

    @Test
    fun `failed item writes and clear reset close lifecycle leave channel writer clean`(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val channel = CborChannel()

                // 1. Direct CborSimpleValue.RESERVED failure and tagged CborSimpleValue.RESERVED failure
                assertFailsWith<CborException> {
                    channel.write(CborSimpleValue.RESERVED)
                }
                assertFailsWith<CborException> {
                    channel.write(CborSimpleValue(CborSimpleValueType.RESERVED, tag = CborTag(1uL)))
                }

                // Writer must remain completely clean for subsequent valid writes without close()
                val firstRead = async(start = CoroutineStart.UNDISPATCHED) { channel.read() }
                channel.write(CborTextString("clean-after-reserved"))
                assertEquals<CborDataItem?>(CborTextString("clean-after-reserved"), firstRead.await())

                // 2. Duplicate map key failure mid-tree (normalized bignum colliding with integer key)
                val collidingKeyA = CborInteger(1L)
                val collidingKeyB = CborByteString(byteArrayOf(0x01), tag = CborTag(2uL))
                val normChannel =
                    CborChannel(
                        encoderConfig = CborEncoderConfig(normalizeBignums = true, allowDuplicateMapKeys = false),
                    )
                assertFailsWith<CborException> {
                    normChannel.write(
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                collidingKeyA to CborTextString("first"),
                                collidingKeyB to CborTextString("duplicate"),
                            ),
                        ),
                    )
                }
                normChannel.clear()
                val afterDupRead = async(start = CoroutineStart.UNDISPATCHED) { normChannel.read() }
                normChannel.write(CborInteger(99L))
                assertEquals<CborDataItem?>(CborInteger(99L), afterDupRead.await())

                // 3. Streaming flow failure mid-item + clear() + reset() + close() + reset()
                assertFailsWith<CborException> {
                    channel.write(
                        CborByteString(
                            chunked = true,
                            chunkWriterFlow =
                                flow {
                                    emit(CborByteString(byteArrayOf(1, 2, 3)))
                                    throw CborException("Synthetic stream failure")
                                },
                        ),
                    )
                }
                channel.clear()
                channel.write(CborInteger(10L))
                assertEquals<CborDataItem?>(CborInteger(10L), channel.read())

                channel.close()
                assertFailsWith<IllegalStateException> {
                    channel.write(CborInteger(11L))
                }
                channel.reset()
                val reopenedSub = async(start = CoroutineStart.UNDISPATCHED) { channel.asByteBufferFlow().first() }
                val reopenedItem = async(start = CoroutineStart.UNDISPATCHED) { channel.asCborDataItemFlow().first() }
                val reopenedWrite = async { channel.write(CborInteger(777L)) }
                val res = awaitAll(reopenedSub, reopenedItem, reopenedWrite)
                assertEquals("190309", (res[0] as LongByteBuffer).toByteArray().toHexString())
                assertEquals<Any?>(CborInteger(777L), res[1])

                // 4. White-box CborGenerator.resetStateForChannelReuse clears open containers, tags, deferred bignum, and spools
                val gen =
                    CborGenerator(
                        config =
                            CborEncoderConfig(
                                canonicalMode = CanonicalMode.CORE_DETERMINISTIC,
                                normalizeBignums = true,
                            ),
                    )
                gen.writeStartMap(2)
                gen.writeFieldName("alpha")
                gen.writeStartArray(3)
                gen.writeTag(2uL) // sets pendingTagCount and deferredBignumTag = 2
                assertTrue(gen.nestingDepth > 0)
                gen.resetStateForChannelReuse(0)
                assertEquals(0, gen.nestingDepth)
                assertEquals(0, gen.bufferedBytes)
                assertEquals(0L, gen.bytesWritten)
                assertFalse(gen.isClosed)
                assertNull(gen.currentName)
                gen.writeInt(42)
                assertContentEquals(byteArrayOf(0x18, 0x2a), gen.toByteArray())

                // 5. clear() and reset() discard uncommitted stagedGeneratorBytes without leaking them to subscribers, while close() flushes
                val clearLeakCh = CborChannel()
                val clearGate = CompletableDeferred<Unit>()
                val clearSubOut = ByteArrayOutputStream()
                val clearSub =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        var idx = 0
                        clearLeakCh.asByteBufferFlow().collect { chunk ->
                            idx++
                            clearSubOut.write(chunk.toByteArray())
                            if (idx == 1) clearGate.await()
                        }
                    }
                clearLeakCh.write(CborTextString("committed-1")) // delivered to waiting subscriber -> pauses
                clearLeakCh.write(CborTextString("committed-2")) // queued in subscriber (hasQueuedChunks = true)
                clearLeakCh.write(CborTextString("uncommitted-before-clear")) // staged in channelGenerator!
                clearLeakCh.clear() // must discard "uncommitted-before-clear" without flushing to clearSub

                val postClearSubOut = ByteArrayOutputStream()
                val postClearSub =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        clearLeakCh.asByteBufferFlow().collect { chunk ->
                            postClearSubOut.write(chunk.toByteArray())
                        }
                    }
                clearLeakCh.write(CborTextString("after-clear-1"))
                clearLeakCh.write(CborTextString("after-clear-staged")) // staged while clearSub is still paused!
                clearGate.complete(Unit)
                clearLeakCh.close() // normal close() flushes "after-clear-staged"
                clearSub.await()
                postClearSub.await()

                assertEquals<List<CborDataItem>>(
                    listOf(
                        CborTextString("committed-1"),
                        CborTextString("committed-2"),
                        CborTextString("after-clear-1"),
                        CborTextString("after-clear-staged"),
                    ),
                    Cbor.decodeSequence(clearSubOut.toByteArray()),
                )
                assertEquals<List<CborDataItem>>(
                    listOf(
                        CborTextString("after-clear-1"),
                        CborTextString("after-clear-staged"),
                    ),
                    Cbor.decodeSequence(postClearSubOut.toByteArray()),
                )

                val resetLeakCh = CborChannel()
                val resetGate = CompletableDeferred<Unit>()
                val resetSubOut = ByteArrayOutputStream()
                val resetSub =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        var idx = 0
                        resetLeakCh.asByteBufferFlow().collect { chunk ->
                            idx++
                            resetSubOut.write(chunk.toByteArray())
                            if (idx == 1) resetGate.await()
                        }
                    }
                resetLeakCh.write(CborTextString("pre-reset-1")) // delivered -> pauses
                resetLeakCh.write(CborTextString("pre-reset-2")) // queued (hasQueuedChunks = true)
                resetLeakCh.write(CborTextString("uncommitted-before-reset")) // staged in channelGenerator!
                resetLeakCh.reset() // must discard "uncommitted-before-reset" without flushing to resetSub

                val postResetSubOut = ByteArrayOutputStream()
                val postResetSub =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        resetLeakCh.asByteBufferFlow().collect { chunk ->
                            postResetSubOut.write(chunk.toByteArray())
                        }
                    }
                resetLeakCh.write(CborTextString("after-reset"))
                resetGate.complete(Unit)
                resetLeakCh.close()
                resetSub.await()
                postResetSub.await()

                assertEquals<List<CborDataItem>>(
                    listOf(
                        CborTextString("pre-reset-1"),
                        CborTextString("pre-reset-2"),
                        CborTextString("after-reset"),
                    ),
                    Cbor.decodeSequence(resetSubOut.toByteArray()),
                )
                assertEquals<List<CborDataItem>>(
                    listOf(CborTextString("after-reset")),
                    Cbor.decodeSequence(postResetSubOut.toByteArray()),
                )
            }
        }

    @Test
    fun `uncached containers hand off mid-tree TreeCursor without repeating prefix and roll back pos and bytesWritten on pre-flush failure`(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                // 1. Mid-tree staging overflow handoff on uncached CborMap and CborArray preserves staged prefix bytes
                val overflowChannel = CborChannel(bufferSize = 256L)
                val uncachedMapEntries = LinkedHashMap<CborDataItem, CborDataItem>()
                for (i in 0 until 80) {
                    uncachedMapEntries[CborTextString("key-$i")] =
                        CborByteString(ByteArray(32) { ((i + it) and 0xff).toByte() })
                }
                val uncachedMap = CborMap(uncachedMapEntries)
                val uncachedArray =
                    CborArray(
                        MutableList<CborDataItem>(80) { idx ->
                            CborTextString("elem-$idx-🚀-payload")
                        },
                    )

                val overflowGate = CompletableDeferred<Unit>()
                val overflowCollector =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        val out = ByteArrayOutputStream()
                        var seen = 0
                        overflowChannel.asByteBufferFlow().collect { chunk ->
                            seen++
                            out.write(chunk.toByteArray())
                            if (seen == 1) overflowGate.await()
                        }
                        out.toByteArray()
                    }
                // Chunk 1 wakes collector and pauses it at overflowGate so the 777L prefix stages at pos > 0
                overflowChannel.write(CborInteger(1L))
                overflowChannel.write(CborInteger(777L))
                overflowGate.complete(Unit)
                overflowChannel.write(uncachedMap)
                overflowChannel.write(uncachedArray)
                overflowChannel.close()

                val expectedOverflowBytes =
                    Cbor.encodeToByteArray(CborInteger(1L)) +
                        Cbor.encodeToByteArray(CborInteger(777L)) +
                        Cbor.encodeToByteArray(uncachedMap) +
                        Cbor.encodeToByteArray(uncachedArray)
                assertContentEquals(expectedOverflowBytes, overflowCollector.await())

                // 2. Mid-tree active Flow handoff after synchronous prefix entries into staging space
                val flowChannel = CborChannel(bufferSize = 4_096L)
                val flowMapEntries = LinkedHashMap<CborDataItem, CborDataItem>()
                for (i in 0 until 5) {
                    flowMapEntries[CborTextString("sync-before-$i")] = CborInteger(i.toLong())
                }
                flowMapEntries[CborTextString("active-flow")] =
                    CborArray(
                        chunked = true,
                        chunkWriterFlow =
                            flow {
                                emit(CborTextString("flow-part-1"))
                                emit(CborByteString(byteArrayOf(0x10, 0x20, 0x30)))
                            },
                    )
                for (i in 0 until 5) {
                    flowMapEntries[CborTextString("sync-after-$i")] = CborTextString("tail-$i")
                }
                val midTreeFlowMap = CborMap(flowMapEntries)

                val flowGate = CompletableDeferred<Unit>()
                val flowCollector =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        val out = ByteArrayOutputStream()
                        var seen = 0
                        flowChannel.asByteBufferFlow().collect { chunk ->
                            seen++
                            out.write(chunk.toByteArray())
                            if (seen == 1) flowGate.await()
                        }
                        out.toByteArray()
                    }
                flowChannel.write(CborInteger(2L))
                flowChannel.write(CborTextString("prefix-before-flow-map"))
                flowGate.complete(Unit)
                flowChannel.write(midTreeFlowMap)
                flowChannel.close()

                val expectedFlowBytes =
                    Cbor.encodeToByteArray(CborInteger(2L)) +
                        Cbor.encodeToByteArray(CborTextString("prefix-before-flow-map")) +
                        Cbor.encodeToByteArray(midTreeFlowMap)
                assertContentEquals(expectedFlowBytes, flowCollector.await())

                // 3. Pre-flush mid-tree failure rolls back both pos and bytesWritten while preserving prior staged item
                val rollbackChannel =
                    CborChannel(
                        bufferSize = 4_096L,
                        encoderConfig = CborEncoderConfig(normalizeBignums = true, allowDuplicateMapKeys = false),
                    )
                val rollbackGate = CompletableDeferred<Unit>()
                val rollbackCollector =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        val out = ByteArrayOutputStream()
                        var seen = 0
                        rollbackChannel.asByteBufferFlow().collect { chunk ->
                            seen++
                            out.write(chunk.toByteArray())
                            if (seen == 1) rollbackGate.await()
                        }
                        out.toByteArray()
                    }
                rollbackChannel.write(CborInteger(3L))
                rollbackChannel.write(CborTextString("kept-prefix"))

                // Fails mid-tree on invalid unpaired surrogate after writing map header and initial entries into staging
                val badSurrogateMap =
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborTextString("ok-1") to CborInteger(100L),
                            CborTextString("ok-2") to CborByteString(byteArrayOf(1, 2, 3, 4)),
                            CborTextString("bad-utf8") to CborTextString("broken-\uD83D"),
                        ),
                    )
                assertFailsWith<CborException> {
                    rollbackChannel.write(badSurrogateMap)
                }

                // Fails on duplicate normalized key without corrupting staged prefix
                val badDuplicateMap =
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborInteger(5L) to CborTextString("first"),
                            CborByteString(byteArrayOf(0x05), tag = CborTag(2uL)) to CborTextString("dup"),
                        ),
                    )
                assertFailsWith<CborException> {
                    rollbackChannel.write(badDuplicateMap)
                }

                rollbackChannel.write(CborTextString("after-rollback"))
                rollbackGate.complete(Unit)
                rollbackChannel.close()

                val expectedRollbackBytes =
                    Cbor.encodeToByteArray(CborInteger(3L)) +
                        Cbor.encodeToByteArray(CborTextString("kept-prefix")) +
                        Cbor.encodeToByteArray(CborTextString("after-rollback"))
                assertContentEquals(expectedRollbackBytes, rollbackCollector.await())
            }
        }

    @Test
    fun `concurrent reader suspended on readerMutex never blocks writer on writerMutex`(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val channel = CborChannel()
                val readerEntered = CompletableDeferred<Unit>()

                // Reader acquires readerMutex and suspends awaiting bytes from pipe
                val blockedReader =
                    launch(Dispatchers.Default) {
                        readerEntered.complete(Unit)
                        val item = channel.read()
                        assertEquals<CborDataItem?>(CborTextString("unblocked"), item)
                    }
                readerEntered.await()

                // Writer acquires writerMutex independently (never deadlocks behind readerMutex!)
                channel.write(CborTextString("unblocked"))
                blockedReader.join()
            }
        }

    @Test
    fun `raw ByteBuffer and LongByteBuffer writes skip lazyPipe during byte-only collection and serialize with item writes`(): Unit =
        runBlocking {
            withTimeout(20_000L) {
                // 1. Byte-only collection streams oversized ByteBuffer and LongByteBuffer payloads without allocating lazyPipe
                val payload = Cbor.encodeToByteArray(CborByteString(ByteArray(16_385) { 0x11 }))
                val channel = CborChannel()
                val collector = async(start = CoroutineStart.UNDISPATCHED) { channel.asByteBufferFlow().toList() }
                channel.write(ByteBuffer.wrap(payload.copyOf()))
                channel.write(LongByteBuffer.wrap(payload.copyOf()))
                assertFalse(channel.hasAllocatedBytePipe(), "Byte-only raw writes must not allocate lazyPipe")
                assertFalse(channel.hasAllocatedParser(), "Byte-only raw writes must not allocate lazyParser")
                channel.close()
                assertEquals(0L, channel.bytePipe.unreadBytes)
                val collectedChunks = collector.await()
                assertEquals(payload.size * 2L, collectedChunks.sumOf { it.remaining() })

                // Verify empty raw buffer writes also skip lazyPipe allocation and preserve non-coalesced empty chunks
                val emptyChannel = CborChannel()
                val emptyCollector = async(start = CoroutineStart.UNDISPATCHED) { emptyChannel.asByteBufferFlow().toList() }
                emptyChannel.write(ByteBuffer.allocate(0))
                emptyChannel.write(LongByteBuffer.allocate(0L))
                assertFalse(emptyChannel.hasAllocatedBytePipe())
                emptyChannel.close()
                val emptyChunks = emptyCollector.await()
                assertEquals(2, emptyChunks.size)
                assertTrue(emptyChunks.all { it.remaining() == 0L })

                // 2. Concurrent write(CborDataItem), write(ByteBuffer), and write(LongByteBuffer) serialize cleanly in byte-only mode
                val concurrentByteChannel = CborChannel(bufferSize = 128L)
                val byteStreamOut = ByteArrayOutputStream()
                val byteStreamSub =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        concurrentByteChannel.asByteBufferFlow().collect { chunk ->
                            byteStreamOut.write(chunk.toByteArray())
                        }
                    }

                val perWriterCount = 25
                val oversizedItem = CborByteString(ByteArray(600) { (0x20 + (it % 40)).toByte() })
                val rawHeapPayload = Cbor.encodeToByteArray(CborByteString(ByteArray(520) { 0x33 }))
                val rawLongPayload = Cbor.encodeToByteArray(CborByteString(ByteArray(540) { 0x44 }))

                val byteOnlyWriters =
                    listOf(
                        async(Dispatchers.Default) {
                            repeat(perWriterCount) { idx ->
                                concurrentByteChannel.write(CborInteger(idx.toLong()))
                                concurrentByteChannel.write(oversizedItem)
                            }
                        },
                        async(Dispatchers.Default) {
                            repeat(perWriterCount) {
                                concurrentByteChannel.write(ByteBuffer.wrap(rawHeapPayload.copyOf()))
                            }
                        },
                        async(Dispatchers.Default) {
                            repeat(perWriterCount) {
                                concurrentByteChannel.write(LongByteBuffer.wrap(rawLongPayload.copyOf()))
                            }
                        },
                    )
                byteOnlyWriters.awaitAll()
                assertFalse(concurrentByteChannel.hasAllocatedBytePipe())
                concurrentByteChannel.close()
                byteStreamSub.await()

                val decodedByteOnly = Cbor.decodeSequence(byteStreamOut.toByteArray())
                assertEquals(perWriterCount * 4, decodedByteOnly.size)

                // 3. Concurrent item and raw writes in dual-consumer mode preserve identical lock-ordered stream across both consumers
                val dualChannel = CborChannel(bufferSize = 128L)
                val dualByteOut = ByteArrayOutputStream()
                val dualByteSub =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        dualChannel.asByteBufferFlow().collect { chunk ->
                            dualByteOut.write(chunk.toByteArray())
                        }
                    }
                val dualItemsSub =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        dualChannel.asCborDataItemFlow().toList()
                    }

                val dualWriters =
                    listOf(
                        async(Dispatchers.Default) {
                            repeat(perWriterCount) { idx ->
                                dualChannel.write(
                                    CborArray(
                                        mutableListOf<CborDataItem>(
                                            CborInteger(idx.toLong()),
                                            CborByteString(ByteArray(350) { (idx + it).toByte() }),
                                        ),
                                    ),
                                )
                            }
                        },
                        async(Dispatchers.Default) {
                            repeat(perWriterCount) { idx ->
                                val rawBytes =
                                    Cbor.encodeToByteArray(
                                        CborMap(
                                            linkedMapOf<CborDataItem, CborDataItem>(
                                                CborTextString("k") to CborInteger(idx.toLong()),
                                                CborTextString("v") to CborByteString(ByteArray(320) { 0x55 }),
                                            ),
                                        ),
                                    )
                                dualChannel.write(ByteBuffer.wrap(rawBytes))
                            }
                        },
                        async(Dispatchers.Default) {
                            repeat(perWriterCount) { idx ->
                                val rawBytes =
                                    Cbor.encodeToByteArray(
                                        CborTextString("raw-lbb-$idx-" + "x".repeat(300)),
                                    )
                                dualChannel.write(LongByteBuffer.wrap(rawBytes))
                            }
                        },
                    )
                dualWriters.awaitAll()
                dualChannel.close()
                dualByteSub.await()
                val dualItems = dualItemsSub.await()
                val dualDecodedFromBytes = Cbor.decodeSequence(dualByteOut.toByteArray())
                assertEquals(perWriterCount * 3, dualItems.size)
                assertEquals(dualItems, dualDecodedFromBytes)
            }
        }

    @Test
    fun `closed CborBytePipe readChunk returns retained zero-copy slice and guards against overwrite on reset`(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                // 1. Contiguous tail slice on closed pipe
                val pipe = CborBytePipe(capacity = 64L)
                val payload = byteArrayOf(0x65, 0x68, 0x65, 0x6c, 0x6c, 0x6f) // "hello"
                pipe.write(payload, 0, payload.size)
                pipe.close()

                val tailChunk = requireNotNull(pipe.readChunk(maxBytes = 64))
                assertNull(pipe.readChunk(maxBytes = 64))

                // Reopen pipe via reset() and overwrite ring buffer; retained tailChunk must remain intact!
                pipe.reset()
                pipe.write(ByteArray(64) { 0xff.toByte() }, 0, 64)
                assertContentEquals(payload, tailChunk.toByteArray())

                // 2. Wrapped unread bytes across circular boundary on closed pipe still read accurately
                pipe.clear()
                pipe.write(ByteArray(56) { 0x01 }, 0, 56)
                val discard = ByteArray(50)
                assertEquals(50, pipe.readAvailable(discard, 0, 50)) // readPos = 50, writePos = 56 (6 bytes of 0x01)
                val wrapBytes = ByteArray(20) { (0x10 + it).toByte() } // wraps past 64 -> 12 bytes at [0..12)
                pipe.write(wrapBytes, 0, wrapBytes.size)
                pipe.close()

                val wrappedChunk = requireNotNull(pipe.readChunk(maxBytes = 64))
                assertEquals(26L, wrappedChunk.remaining())
                val expectedWrapped = ByteArray(6) { 0x01 } + wrapBytes
                assertContentEquals(expectedWrapped, wrappedChunk.toByteArray())
                assertNull(pipe.readChunk(maxBytes = 64))
            }
        }

    @Test
    fun `eager bufferSize validation and CborGenerator method bytecode size guardrails`() {
        assertFailsWith<IllegalArgumentException> { CborChannel(0L) }
        assertFailsWith<IllegalArgumentException> { CborChannel(-16L) }

        val classBytes =
            requireNotNull(CborGenerator::class.java.getResourceAsStream("CborGenerator.class")) {
                "Missing CborGenerator.class resource"
            }.use { it.readAllBytes() }

        val methodCodeLengths = parseClassMethodCodeLengths(classBytes).filter { it.codeLength > 0 }
        assertTrue(methodCodeLengths.isNotEmpty())
        for (method in methodCodeLengths) {
            val nameAndDesc = "${method.name}${method.descriptor}"
            val codeLen = method.codeLength
            assertTrue(
                codeLen < 48_000,
                "CborGenerator.$nameAndDesc bytecode length ($codeLen) must stay below 48,000 bytes",
            )
            if (nameAndDesc.startsWith("tryWriteDirectDataItemSuspend") ||
                nameAndDesc.startsWith("tryWriteChannelRootItemNoFlush") ||
                nameAndDesc.startsWith("writeChannelRootItem") ||
                nameAndDesc.startsWith("writeSingleTagNoFlush") ||
                nameAndDesc.startsWith("writeHeaderNoFlush") ||
                nameAndDesc.startsWith("writeTagChainSuspend") ||
                nameAndDesc.startsWith("writeSegmentChunkedSuspend") ||
                nameAndDesc.startsWith("writeHeaderSuspend") ||
                nameAndDesc.startsWith("emitSimpleValueItemSuspend") ||
                nameAndDesc.startsWith("emitFloatItemSuspend") ||
                nameAndDesc.startsWith("resetStateForChannelReuse")
            ) {
                assertTrue(
                    codeLen < 8_000,
                    "Fast-path helper CborGenerator.$nameAndDesc bytecode length ($codeLen) must stay below 8,000 bytes",
                )
            }
        }
    }

    @Test
    fun `aborted deferred bignum tag preserves outer pending tag state and cleans single deferred tag`(): Unit =
        runBlocking {
            val bignumConfig = CborEncoderConfig(normalizeBignums = true)

            // 1. Outer tag + deferred bignum tag (blocking): outer tag stays tracked after abort
            val blockingOuter = CborGenerator(config = bignumConfig)
            blockingOuter.writeTagBlocking(100L)
            blockingOuter.writeTagBlocking(2L)
            assertFailsWith<CborException> { blockingOuter.writeIntBlocking(1) }
            assertFailsWith<CborException> { blockingOuter.toByteArray() }
            assertFailsWith<CborException> { blockingOuter.close() }

            // 2. Outer tag + deferred bignum tag (suspend): outer tag stays tracked after abort
            val suspendOuter = CborGenerator(config = bignumConfig)
            suspendOuter.writeTag(100uL)
            suspendOuter.writeTag(2uL)
            assertFailsWith<CborException> { suspendOuter.writeInt(1) }
            assertFailsWith<CborException> { suspendOuter.toByteArray() }
            assertFailsWith<CborException> { suspendOuter.close() }

            // 3. Outer tag + deferred bignum tag inside array/map rejects premature container close
            val arrayOuter = CborGenerator(config = bignumConfig)
            arrayOuter.writeStartArrayBlocking(1)
            arrayOuter.writeTagBlocking(100L)
            arrayOuter.writeTagBlocking(2L)
            assertFailsWith<CborException> { arrayOuter.writeIntBlocking(1) }
            assertFailsWith<CborException> { arrayOuter.writeEndArrayBlocking() }

            val mapOuter = CborGenerator(config = bignumConfig)
            mapOuter.writeStartMapBlocking(1)
            mapOuter.writeTagBlocking(100L)
            mapOuter.writeTagBlocking(2L)
            assertFailsWith<CborException> { mapOuter.writeIntBlocking(1) }
            assertFailsWith<CborException> { mapOuter.writeEndMapBlocking() }

            // 4. Single deferred bignum tag abort resets cleanly (no tag bytes buffered)
            val singleDeferred = CborGenerator(config = bignumConfig)
            singleDeferred.writeTagBlocking(2L)
            assertFailsWith<CborException> { singleDeferred.writeIntBlocking(1) }
            assertContentEquals(ByteArray(0), singleDeferred.toByteArray())
            singleDeferred.close()

            // 5. Single deferred bignum tag in map key position cancels complex key capture cleanly
            val mapKeyDeferred = CborGenerator(config = bignumConfig)
            mapKeyDeferred.writeStartMapBlocking(1)
            mapKeyDeferred.writeTagBlocking(2L)
            assertFailsWith<CborException> { mapKeyDeferred.writeIntBlocking(1) }
            mapKeyDeferred.writeTextStringBlocking("ok")
            mapKeyDeferred.writeIntBlocking(7)
            mapKeyDeferred.writeEndMapBlocking()
            assertContentEquals(
                Cbor.encodeToByteArray(CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborTextString("ok") to CborInteger(7L)))),
                mapKeyDeferred.toByteArray(),
            )
            mapKeyDeferred.close()
        }

    @Test
    fun `tagged unpaired-surrogate text string preserves pending tag state`(): Unit =
        runBlocking {
            val unpairedHigh = "\uD800"
            val unpairedLow = "\uDC00"

            // 1. Blocking root tagged unpaired surrogate
            val blockingGen = CborGenerator()
            blockingGen.writeTagBlocking(1L)
            assertFailsWith<CborException> { blockingGen.writeTextStringBlocking(unpairedHigh) }
            assertFailsWith<CborException> { blockingGen.toByteArray() }
            assertFailsWith<CborException> { blockingGen.close() }

            // 2. Blocking inside array rejects writeEndArrayBlocking
            val arrayGen = CborGenerator()
            arrayGen.writeStartArrayBlocking(1)
            arrayGen.writeTagBlocking(1L)
            assertFailsWith<CborException> { arrayGen.writeTextStringBlocking(unpairedLow) }
            assertFailsWith<CborException> { arrayGen.writeEndArrayBlocking() }

            // 3. Suspend root tagged unpaired surrogate
            val suspendGen = CborGenerator()
            suspendGen.writeTag(1uL)
            assertFailsWith<CborException> { suspendGen.writeTextString(unpairedHigh) }
            assertFailsWith<CborException> { suspendGen.toByteArray() }
            assertFailsWith<CborException> { suspendGen.close() }
        }

    @Test
    fun `tagged invalid data items pre-validate body before writing tag headers`(): Unit =
        runBlocking {
            val canonicalConfig =
                CborEncoderConfig(
                    canonicalMode = CanonicalMode.CORE_DETERMINISTIC,
                    narrowFloats = false,
                )
            val canonicalNarrowConfig =
                CborEncoderConfig(
                    canonicalMode = CanonicalMode.CORE_DETERMINISTIC,
                    narrowFloats = true,
                )
            val multiTag = CborTag(1uL, tag = CborTag(2uL))
            var deepTag = CborTag(1uL)
            for (i in 2..12) {
                deepTag = CborTag(i.toULong(), tag = deepTag)
            }

            val invalidCases =
                listOf(
                    canonicalConfig to CborFloat(Double.NaN, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, tag = CborTag(1uL)),
                    canonicalConfig to CborFloat(Double.NaN, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, tag = multiTag),
                    canonicalConfig to CborFloat(Double.NaN, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, tag = deepTag),
                    canonicalNarrowConfig to
                        CborFloat(
                            Double.fromBits(0x7ff8000000000001L),
                            CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
                            tag = CborTag(1uL),
                        ),
                    CborEncoderConfig.DEFAULT to CborSimpleValue(CborSimpleValueType.RESERVED, tag = CborTag(1uL)),
                    CborEncoderConfig.DEFAULT to CborSimpleValue(CborSimpleValueType.RESERVED, tag = multiTag),
                    CborEncoderConfig.DEFAULT to CborSimpleValue(CborSimpleValueType.RESERVED, tag = deepTag),
                    CborEncoderConfig.DEFAULT to CborTextString("\uD800", tag = CborTag(1uL)),
                    CborEncoderConfig.DEFAULT to CborTextString("\uD800", tag = multiTag),
                    CborEncoderConfig.DEFAULT to CborTextString("\uD800", tag = deepTag),
                    CborEncoderConfig.DEFAULT to
                        CborTextString(
                            tag = CborTag(1uL),
                            chunked = true,
                            chunks = mutableListOf(CborTextString("ok"), CborTextString("\uD800")),
                        ),
                    CborEncoderConfig.DEFAULT to
                        CborTextString(
                            tag = multiTag,
                            chunked = true,
                            chunks = mutableListOf(CborTextString("ok"), CborTextString("\uDC00")),
                        ),
                )

            for ((cfg, item) in invalidCases) {
                // Blocking path
                val blockingGen = CborGenerator(config = cfg, chunkSize = 64)
                assertFailsWith<CborException> { blockingGen.writeDataItemBlocking(item) }
                assertContentEquals(ByteArray(0), blockingGen.toByteArray())
                blockingGen.close()

                // Suspend path
                val suspendGen = CborGenerator(config = cfg, chunkSize = 64)
                assertFailsWith<CborException> { suspendGen.writeDataItem(item) }
                assertContentEquals(ByteArray(0), suspendGen.toByteArray())
                suspendGen.close()
            }

            // Lazy streaming Flow on a tagged chunked CborTextString is collected once (not prematurely during validation)
            var collectCount = 0
            val taggedStreamText =
                CborTextString(
                    tag = CborTag(1uL),
                    chunked = true,
                    chunkWriterFlow =
                        flow {
                            collectCount++
                            emit(CborTextString("ab"))
                            emit(CborTextString("cd"))
                        },
                )
            val streamGen = CborGenerator()
            streamGen.writeDataItem(taggedStreamText)
            assertEquals(1, collectCount)
            assertEquals("c17f626162626364ff", streamGen.toByteArray().toHexString())
            streamGen.close()
        }
}
