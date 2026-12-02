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
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.math.BigInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CborGeneratorBytecodeAndStreamingTest {
    @Test
    fun `CborGenerator methods stay below OpenJDK C2 compilation and inline bytecode thresholds`() {
        val classBytes =
            checkNotNull(CborGenerator::class.java.getResourceAsStream("CborGenerator.class")) {
                "Unable to load CborGenerator.class bytes"
            }.use { it.readBytes() }

        val methodSizes = parseClassMethodCodeLengths(classBytes)
        assertTrue(methodSizes.isNotEmpty(), "Expected methods in CborGenerator.class")

        val oversized4k = methodSizes.filter { it.codeLength >= 4_000 }
        assertTrue(
            oversized4k.isEmpty(),
            "Expected all methods in CborGenerator.class < 4000 bytes (and < 8000 B HugeMethodLimit), " +
                "found: $oversized4k",
        )

        val freqInlineTargets =
            setOf(
                "putByte",
                "putHeaderBits",
                "putHeaderBitsWide",
                "putFixedWidth",
                "writeUnsignedLongBlocking",
                "writeNegativeIntegerBlocking",
                "writeLongBlocking",
                "writeIntBlocking",
                "writeBigIntegerBlocking",
                "writeBooleanBlocking",
                "writeNullBlocking",
                "writeTagBlocking",
                "writeFloat32Blocking",
                "writeFloat64Blocking",
                "emitOrPushTreeItemSync",
            )
        for (target in freqInlineTargets) {
            val matched = methodSizes.filter { it.name == target }
            assertTrue(matched.isNotEmpty(), "Expected helper/writer '$target' in CborGenerator.class")
            for (method in matched) {
                assertTrue(
                    method.codeLength < 325,
                    "Expected hot helper/writer ${method.name}${method.descriptor} < 325 B (FreqInlineSize), " +
                        "got ${method.codeLength} B",
                )
            }
        }
    }

    @Test
    fun `synchronous tree encoding emits zero coroutines stack frames and lazily drains Flow nodes`() {
        val tree =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborArray(mutableListOf(), chunked = true),
                    CborMap(mutableMapOf(), chunked = true),
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborInteger(42L),
                            CborInteger(-99L),
                            CborBignum.encode(BigInteger.ONE.shiftLeft(80).add(BigInteger.valueOf(7))),
                            CborByteString(byteArrayOf(1, 2, 3, 4)),
                            CborByteString(LongByteBuffer.wrap(byteArrayOf(5, 6, 7)), chunked = true),
                            CborTextString("hello café"),
                            CborTextString("foobar", chunked = true),
                            CborSimpleValue.TRUE,
                            CborSimpleValue.NULL,
                            CborFloat(3.5),
                        ),
                        chunked = true,
                    ),
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborTextString("k1") to CborInteger(1L),
                            CborTextString("k2") to CborArray(mutableListOf(CborTextString("nested"))),
                        ),
                        chunked = true,
                    ),
                ),
            )

        val coroutineFrames = mutableListOf<String>()
        val probingOut =
            object : OutputStream() {
                private val delegate = ByteArrayOutputStream()

                override fun write(b: Int) {
                    recordCoroutineFrames()
                    delegate.write(b)
                }

                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) {
                    recordCoroutineFrames()
                    delegate.write(b, off, len)
                }

                private fun recordCoroutineFrames() {
                    for (frame in Thread.currentThread().stackTrace) {
                        if (frame.className.startsWith("kotlinx.coroutines.")) {
                            coroutineFrames.add("${frame.className}.${frame.methodName}")
                        }
                    }
                }

                fun bytes(): ByteArray = delegate.toByteArray()
            }

        CborGenerator.toOutputStream(probingOut, chunkSize = 16).use { gen ->
            gen.writeDataItemBlocking(tree)
        }
        assertTrue(
            coroutineFrames.isEmpty(),
            "Expected zero kotlinx.coroutines stack frames on synchronous non-Flow tree write, got: $coroutineFrames",
        )

        val viaByteArray = Cbor.encodeToByteArray(tree)
        assertContentEquals(viaByteArray, probingOut.bytes())

        // Verify lazy Flow collection inside synchronous writeDataItemBlocking and Cbor.encodeToByteArray
        val flowContainer =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborTextString("arr") to
                        CborArray(
                            chunked = true,
                            chunkWriterFlow =
                                flow {
                                    emit(CborInteger(10L))
                                    emit(CborTextString("streamed"))
                                },
                        ),
                    CborTextString("bytes") to
                        CborByteString(
                            chunked = true,
                            chunkWriterFlow =
                                flow {
                                    emit(CborByteString(byteArrayOf(0xaa.toByte(), 0xbb.toByte())))
                                    emit(CborByteString(byteArrayOf(0xcc.toByte())))
                                },
                        ),
                    CborTextString("text") to
                        CborTextString(
                            chunked = true,
                            chunkWriterFlow =
                                flow {
                                    emit(CborTextString("hel"))
                                    emit(CborTextString("lo"))
                                },
                        ),
                    CborTextString("map") to
                        CborMap(
                            chunked = true,
                            chunkWriterFlow =
                                flow {
                                    emit(Pair<CborDataItem, CborDataItem>(CborInteger(1L), CborSimpleValue.TRUE))
                                    emit(Pair<CborDataItem, CborDataItem>(CborInteger(2L), CborSimpleValue.FALSE))
                                },
                        ),
                ),
            )

        val encodedFlowBytes = Cbor.encodeToByteArray(flowContainer)
        val decodedFlow = Cbor.decodeFull(encodedFlowBytes) as CborMap
        assertEquals(2, (decodedFlow[CborTextString("arr")] as CborArray).size)
        assertContentEquals(
            byteArrayOf(0xaa.toByte(), 0xbb.toByte(), 0xcc.toByte()),
            (decodedFlow[CborTextString("bytes")] as CborByteString).toByteArray(),
        )
        assertEquals("hello", (decodedFlow[CborTextString("text")] as CborTextString).value)
        assertEquals(2, (decodedFlow[CborTextString("map")] as CborMap).size)

        // Duplicate keys emitted from a Flow-backed CborMap must still fail when allowDuplicateMapKeys = false
        val dupFlowMap =
            CborMap(
                chunked = true,
                chunkWriterFlow =
                    flow {
                        emit(Pair<CborDataItem, CborDataItem>(CborTextString("dup"), CborInteger(1L)))
                        emit(Pair<CborDataItem, CborDataItem>(CborTextString("dup"), CborInteger(2L)))
                    },
            )
        assertFailsWith<CborException> {
            Cbor.encodeToByteArray(dupFlowMap)
        }
    }

    @Test
    fun `SegmentedByteSink handles small chunks multi-chunk growth snapshots and canonical spooling`() {
        // Empty output
        val emptyGen = CborGenerator.forByteArray(initialCapacity = 16, chunkSize = 16)
        assertEquals(0, emptyGen.toByteArray().size)
        emptyGen.close()
        assertEquals(0, emptyGen.toByteArray().size)

        // Multi-chunk rotation with minimum chunkSize = 16, mid-sequence snapshots, and complex map keys
        val gen = CborGenerator.forByteArray(initialCapacity = 16, chunkSize = 16)
        gen.writeStartMapBlocking(3)

        // Entry 1: complex array key spanning multiple 16-byte chunks
        gen.writeStartArrayBlocking(2)
        gen.writeTextStringBlocking("complex-key-part-one-exceeding-16-bytes")
        gen.writeByteStringBlocking(ByteArray(40) { (it * 7).toByte() })
        gen.writeEndArrayBlocking()
        gen.writeIntBlocking(100)

        // Snapshot while container is still open must be rejected cleanly
        assertFailsWith<CborException> {
            gen.toByteArray()
        }

        // Entry 2: nested map via writeDataItemBlocking
        val nestedMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborTextString("longer-key") to CborByteString(ByteArray(96) { it.toByte() }),
                    CborTextString("a") to CborInteger(1L),
                ),
            )
        gen.writeTextStringBlocking("nested")
        gen.writeDataItemBlocking(nestedMap)

        // Entry 3: large payload (> 64 KiB)
        val bigPayload = ByteArray(70_000) { (it * 13 + 3).toByte() }
        gen.writeTextStringBlocking("payload")
        gen.writeByteStringBlocking(bigPayload)
        gen.writeEndMapBlocking()

        val beforeClose = gen.toByteArray()
        val beforeCloseCopy = beforeClose.copyOf()
        beforeClose[0] = 0x00 // Mutating caller array must not corrupt subsequent snapshots
        val beforeClose2 = gen.toByteArray()
        assertContentEquals(beforeCloseCopy, beforeClose2)
        gen.close()
        val afterClose = gen.toByteArray()
        assertContentEquals(beforeCloseCopy, afterClose)
        afterClose[0] = 0x00 // Mutating first post-close array must not corrupt subsequent calls
        val afterClose2 = gen.toByteArray()
        assertContentEquals(beforeCloseCopy, afterClose2)

        val decoded = Cbor.decodeFull(afterClose2) as CborMap
        assertEquals(3, decoded.size)
        assertContentEquals(bigPayload, (decoded[CborTextString("payload")] as CborByteString).toByteArray())

        // Canonical mode over SegmentedByteSink (exercises canonical spooling over SegmentedByteSink)
        val canonicalBytes =
            CborGenerator.toByteArray(config = CborEncoderConfig.CORE_DETERMINISTIC, initialCapacity = 16, chunkSize = 16) {
                writeDataItemBlocking(decoded)
            }
        val viaCborEncode = Cbor.encodeToByteArray(decoded, CborEncoderConfig.CORE_DETERMINISTIC)
        assertContentEquals(canonicalBytes, viaCborEncode)
    }

    @Test
    fun `TreeCursor encodes deep nesting parity and invalidates cached map key verification on mutation`() {
        runBlocking {
            // 1. Deep nesting > 64 levels (exercises TreeCursor.grow() and sync/suspend parity)
            var current: CborDataItem = CborTextString("leaf")
            for (depth in 0 until 80) {
                current =
                    if (depth % 2 == 0) {
                        CborArray(
                            mutableListOf<CborDataItem>(CborInteger(depth.toLong()), current),
                            tag = CborTag(100uL + depth.toULong()),
                        )
                    } else {
                        val complexKey = CborArray(mutableListOf<CborDataItem>(CborInteger(depth.toLong())))
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                complexKey to current,
                                CborTextString("d") to CborFloat(-0.0),
                            ),
                        )
                    }
            }

            val bytesViaCbor = Cbor.encodeToByteArray(current, CborEncoderConfig.CORE_DETERMINISTIC)
            val bytesViaGen =
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                    writeDataItemBlocking(current)
                }
            val pipe = CborBytePipe()
            val bytesViaSuspend =
                coroutineScope {
                    val writer =
                        async {
                            CborGenerator(
                                pipe = pipe,
                                config = CborEncoderConfig.CORE_DETERMINISTIC,
                                closePipeOnClose = true,
                            ).use { g ->
                                g.writeDataItem(current)
                            }
                        }
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    while (true) {
                        val n = pipe.readAvailable(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    writer.await()
                    out.toByteArray()
                }
            assertContentEquals(bytesViaCbor, bytesViaGen)
            assertContentEquals(bytesViaCbor, bytesViaSuspend)

            // 2. Decoded map with verifiedImmutablePlainKeys invalidated by inserting a mutable complex key
            val rawMapBytes =
                Cbor.encodeToByteArray(
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborInteger(1L) to CborTextString("one"),
                            CborInteger(2L) to CborTextString("two"),
                        ),
                    ),
                )
            val decodedMap = Cbor.decodeFull(rawMapBytes) as CborMap
            assertContentEquals(rawMapBytes, Cbor.encodeToByteArray(decodedMap))

            val mutableKey1 = CborArray(mutableListOf<CborDataItem>(CborInteger(10L)))
            val mutableKey2 = CborArray(mutableListOf<CborDataItem>(CborInteger(20L)))
            decodedMap[mutableKey1] = CborTextString("a")
            decodedMap[mutableKey2] = CborTextString("b")
            mutableKey2[0] = CborInteger(10L)

            assertFailsWith<CborException> {
                Cbor.encodeToByteArray(decodedMap)
            }
        }
    }

    private data class MethodSizeInfo(
        val name: String,
        val descriptor: String,
        val codeLength: Int,
    )

    private fun parseClassMethodCodeLengths(bytes: ByteArray): List<MethodSizeInfo> {
        val dis = DataInputStream(bytes.inputStream())
        check(dis.readInt() == 0xCAFEBABE.toInt()) { "Invalid class magic" }
        dis.readUnsignedShort() // minor
        dis.readUnsignedShort() // major
        val cpCount = dis.readUnsignedShort()
        val utf8Pool = arrayOfNulls<String>(cpCount)
        var i = 1
        while (i < cpCount) {
            when (val tag = dis.readUnsignedByte()) {
                1 -> utf8Pool[i] = dis.readUTF()
                3, 4 -> dis.skipBytes(4)
                5, 6 -> {
                    dis.skipBytes(8)
                    i++
                }
                7, 8, 16, 19, 20 -> dis.skipBytes(2)
                9, 10, 11, 12, 17, 18 -> dis.skipBytes(4)
                15 -> dis.skipBytes(3)
                else -> error("Unknown constant pool tag: $tag")
            }
            i++
        }
        dis.skipBytes(6) // access_flags, this_class, super_class
        val interfacesCount = dis.readUnsignedShort()
        dis.skipBytes(interfacesCount * 2)
        val fieldsCount = dis.readUnsignedShort()
        repeat(fieldsCount) {
            dis.skipBytes(6)
            val attrCount = dis.readUnsignedShort()
            repeat(attrCount) {
                dis.skipBytes(2)
                val attrLen = dis.readInt()
                dis.skipBytes(attrLen)
            }
        }
        val methodsCount = dis.readUnsignedShort()
        val result = ArrayList<MethodSizeInfo>(methodsCount)
        repeat(methodsCount) {
            dis.readUnsignedShort() // access_flags
            val nameIdx = dis.readUnsignedShort()
            val descIdx = dis.readUnsignedShort()
            val attrCount = dis.readUnsignedShort()
            var codeLen = 0
            repeat(attrCount) {
                val attrNameIdx = dis.readUnsignedShort()
                val attrLen = dis.readInt()
                if (utf8Pool[attrNameIdx] == "Code") {
                    dis.readUnsignedShort() // max_stack
                    dis.readUnsignedShort() // max_locals
                    codeLen = dis.readInt()
                    dis.skipBytes(attrLen - 8)
                } else {
                    dis.skipBytes(attrLen)
                }
            }
            result.add(
                MethodSizeInfo(
                    name = utf8Pool[nameIdx] ?: "",
                    descriptor = utf8Pool[descIdx] ?: "",
                    codeLength = codeLen,
                ),
            )
        }
        return result
    }
}
