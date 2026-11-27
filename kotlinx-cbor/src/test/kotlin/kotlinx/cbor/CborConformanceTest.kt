package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import kotlin.test.*

class CborConformanceTest {
    private suspend fun decode(
        hex: String,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem {
        val bytes = hex.hexToByteArray()
        val channel = CborChannel(maxOf(bytes.size, 1).toLong(), decoderConfig = config)
        channel.write(LongByteBuffer.wrap(bytes))
        channel.close()
        return channel.read()
    }

    @Test
    fun `RFC 8949 appendix F malformed inputs are rejected`() =
        runBlocking {
            val invalid =
                """
                18 19 1a 1b 1901 1a0102 1b01020304050607 38 58 78 98 9a01ff00 b8 d8 f8 f900 fa0000 fb000000
                41 61 5affffffff00 5bffffffffffffffff010203 7affffffff00 7b7fffffffffffffff010203
                81 818181818181818181 8200 a1 a20102 a100 a2000000 c0
                5f4100 7f6100 9f 9f0102 bf bf01020102 819f 9f8000 9f9f9f9f9fffffffff 9f819f819f9fffffff
                1c 1d 1e 3c 3d 3e 5c 5d 5e 7c 7d 7e 9c 9d 9e bc bd be dc dd de fc fd fe
                f800 f801 f818 f81f
                5f00ff 5f21ff 5f6100ff 5f80ff 5fa0ff 5fc000ff 5fe0ff 7f4100ff
                5f5f4100ffff 7f7f6100ffff
                ff 81ff 8200ff a1ff a1ff00 a100ff a20000ff 9f81ff 9f829f819f9fffffffff bf00ff bf000000ff
                1f 3f df
                """.trimIndent().split(Regex("\\s+"))
            for (hex in invalid) assertFailsWith<CborException>(hex) { decode(hex) }
        }

    @Test
    fun `UTF8 rejects overlong surrogates out of range and split code points`() =
        runBlocking {
            for (hex in listOf(
                "61ff",
                "62c080",
                "62c1bf",
                "63e08080",
                "63eda080",
                "64f0808080",
                "64f4908080",
                "65f888808080",
                "62e282",
                "7f61c261a2ff"
            )) {
                assertFailsWith<CborException>(hex) { decode(hex) }
            }
            for ((hex, text) in listOf(
                "62c280" to "\u0080",
                "63e0a080" to "\u0800",
                "63ed9fbf" to "\ud7ff",
                "64f0908080" to "\ud800\udc00",
                "64f48fbfbf" to "\udbff\udfff"
            )) {
                assertEquals(text, (decode(hex) as CborTextString).value)
            }
            assertEquals("ü水", (decode("7f62c3bc63e6b0b4ff") as CborTextString).unchunked().value)
        }

    @Test
    fun `unsigned integer boundaries and nonpreferred widths retain values`() =
        runBlocking {
            for ((hex, value) in listOf(
                "00" to "0",
                "1800" to "0",
                "19ffff" to "65535",
                "1affffffff" to "4294967295",
                "1bffffffffffffffff" to "18446744073709551615",
                "3bffffffffffffffff" to "-18446744073709551616"
            )) {
                val item = decode(hex) as CborInteger
                assertEquals(value.toBigInteger(), item.value)
                assertEquals(hex, item.encodeCbor().asSlice().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE).toHexString())
            }
            assertEquals(ULong.MAX_VALUE, (decode("dbffffffffffffffff00").tag!!).ulongValue)
            for (value in 0..19) assertEquals(value.toByte(), (decode((224 + value).toByte().toHexString()) as CborSimpleValue).value)
        }

    @Test
    fun `map keys compare semantically and duplicates are rejected`() =
        runBlocking {
            val map = decode("a201616161626163") as CborMap
            assertEquals("a", (map[CborInteger(1)] as CborTextString).value)
            assertEquals("c", (map[CborTextString("b")] as CborTextString).value)
            for (hex in listOf(
                "a20001180002",
                "a26161017f6161ff02",
                "a24161015f4161ff02",
                "a28100019f00ff02",
                "a2f9000001f9800002",
                "a2f93c0001fa3f80000002"
            )) {
                assertFailsWith<CborException>(hex) { decode(hex) }
            }
            assertEquals(2, (decode("a20001f9000002") as CborMap).size)
            assertEquals(2, (decode("a20001c00002") as CborMap).size)
        }

    @Test
    fun `deep containers and tag chains do not consume call stack`() =
        runBlocking {
            val unbounded = CborDecoderConfig(streamConstraints = CborStreamConstraints.UNBOUNDED)
            assertFailsWith<CborException> { decode("81".repeat(20000) + "00") }
            var item = decode("81".repeat(20000) + "00", unbounded)
            repeat(20000) { item = (item as CborArray)[0] }
            assertEquals(0.toBigInteger(), (item as CborInteger).value)
            assertFailsWith<CborException> { decode("c1".repeat(20000) + "00") }
            item = decode("c1".repeat(20000) + "00", unbounded)
            var tag = item.tag
            repeat(20000) {
                val nonNullTag = assertNotNull(tag)
                assertEquals(1uL, nonNullTag.ulongValue)
                tag = nonNullTag.tag
            }
            assertNull(tag)
        }

    @Test
    fun `channel waits for fragments and retains parsed values across reuse`(): Unit =
        runBlocking {
            withTimeout(5000) {
                val channel = CborChannel(16)
                val reader = async { channel.read() as CborTextString }
                channel.write(LongByteBuffer.wrap("63".hexToByteArray()))
                kotlinx.coroutines.yield()
                channel.write(LongByteBuffer.wrap("616263".hexToByteArray()))
                val first = reader.await()
                repeat(8) {
                    channel.write(LongByteBuffer.wrap("63646566".hexToByteArray()))
                    assertEquals("def", (channel.read() as CborTextString).value)
                }
                assertEquals("abc", first.value)
                channel.close()
                assertFailsWith<CborException> { channel.read() }
            }
        }

    @Test
    fun `fragmentation preserves tags frames and chunk boundaries`() =
        runBlocking {
            withTimeout(5000) {
                val hex = "c182c0636162639f1bffffffffffffffff7f62c3bc63e6b0b4ffff"
                val channel = CborChannel(128)
                val pending = async { channel.read() as CborArray }
                for (byte in hex.hexToByteArray()) {
                    channel.write(LongByteBuffer.wrap(byteArrayOf(byte)))
                    kotlinx.coroutines.yield()
                }
                channel.close()
                val array = pending.await()
                assertEquals(1uL, array.tag!!.ulongValue)
                assertEquals(0uL, array[0].tag!!.ulongValue)
                assertEquals("abc", (array[0] as CborTextString).value)
                val nested = array[1] as CborArray
                assertEquals(CborInteger.MAX_VALUE, (nested[0] as CborInteger).value)
                assertEquals("ü水", (nested[1] as CborTextString).unchunked().value)
            }
        }

    @Test
    fun `closed sequence flow consumes roots and terminates`(): Unit =
        runBlocking {
            val channel = CborChannel(16)
            channel.write(LongByteBuffer.wrap("0001f5".hexToByteArray()))
            channel.close()
            val items = channel.asCborDataItemFlow().toList()
            assertEquals(listOf(CborInteger(0), CborInteger(1), CborSimpleValue.TRUE), items)
            assertFailsWith<IllegalStateException> { channel.write(LongByteBuffer.wrap(byteArrayOf(0))) }
            assertFailsWith<IllegalStateException> { channel.write(ByteBuffer.wrap(byteArrayOf(0))) }
        }

    @Test
    fun `ByteBuffer and LongByteBuffer writes match across decoding slices and channel errors`(): Unit =
        runBlocking {
            withTimeout(5000) {
                suspend fun exercise(
                    writeSlice: suspend (CborChannel, ByteArray, Int, Int) -> Unit
                ): Pair<List<CborDataItem>, List<String>> {
                    val channel = CborChannel(8)
                    val published =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            channel
                                .asByteBufferFlow()
                                .take(4)
                                .map { it.toByteArray().toHexString() }
                                .toList()
                        }

                    val paddedFirst = "ffff6461626364ff".hexToByteArray()
                    writeSlice(channel, paddedFirst, 2, 5)
                    assertEquals(CborTextString("abcd"), channel.read())

                    writeSlice(channel, byteArrayOf(0x99.toByte()), 1, 0)
                    writeSlice(channel, "0182".hexToByteArray(), 0, 2)
                    writeSlice(channel, "aa1818f5bb".hexToByteArray(), 1, 3)

                    // 5 unread bytes buffered in 8-byte channel; writing 4 more bytes suspends on backpressure until read() drains
                    val blockedWrite =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            writeSlice(channel, "02030405".hexToByteArray(), 0, 4)
                        }
                    assertFalse(blockedWrite.isCompleted)
                    assertEquals(CborInteger(1), channel.read())
                    blockedWrite.await()

                    channel.close()
                    assertFailsWith<IllegalStateException> {
                        writeSlice(channel, byteArrayOf(0), 0, 1)
                    }

                    val remainingItems = channel.asCborDataItemFlow().toList()
                    return (listOf(CborTextString("abcd"), CborInteger(1)) + remainingItems) to published.await()
                }

                val viaLongByteBuffer =
                    exercise { channel, array, offset, length ->
                        val buf =
                            LongByteBuffer.wrap(array).apply {
                                position(offset.toLong())
                                limit((offset + length).toLong())
                            }
                        channel.write(buf)
                        assertEquals((offset + length).toLong(), buf.position())
                        assertEquals((offset + length).toLong(), buf.limit())
                    }

                val viaByteBuffer =
                    exercise { channel, array, offset, length ->
                        val buf =
                            ByteBuffer.wrap(array).apply {
                                position(offset)
                                limit(offset + length)
                            }
                        channel.write(buf)
                        assertEquals(offset + length, buf.position())
                        assertEquals(offset + length, buf.limit())
                    }

                assertEquals(viaLongByteBuffer, viaByteBuffer)
                assertEquals(
                    listOf(
                        CborTextString("abcd"),
                        CborInteger(1),
                        CborArray(mutableListOf(CborInteger(24), CborSimpleValue.TRUE)),
                        CborInteger(2),
                        CborInteger(3),
                        CborInteger(4),
                        CborInteger(5),
                    ),
                    viaByteBuffer.first,
                )
                assertEquals(listOf("6461626364", "", "0182", "1818f5"), viaByteBuffer.second)
            }
        }

    @Test
    fun `all one and two byte encodings match the RFC grammar`() {
        fun scalar(initial: Int): Boolean =
            initial in 0..23 || initial in 32..55 || initial in listOf(64, 96, 128, 160) || initial in 224..247

        fun accepts(bytes: ByteArray): Boolean {
            val reader = CborReader(java.lang.foreign.MemorySegment.ofArray(bytes))
            return try {
                reader.read()
                reader.position == bytes.size.toLong()
            } catch (_: CborReader.Incomplete) {
                false
            } catch (_: CborException) {
                false
            }
        }
        for (first in 0..255) {
            assertEquals(scalar(first), accepts(byteArrayOf(first.toByte())), first.toString(16))
            for (second in 0..255) {
                val expected =
                    when (first) {
                        0x18, 0x38, 0x41 -> true
                        0x61 -> second < 128
                        0x58, 0x78, 0x98, 0xb8 -> second == 0
                        0x81 -> scalar(second)
                        in 0xc0..0xd7 -> scalar(second)
                        0x5f, 0x7f, 0x9f, 0xbf -> second == 255
                        0xf8 -> second >= 32
                        else -> false
                    }
                assertEquals(expected, accepts(byteArrayOf(first.toByte(), second.toByte())), "$first $second")
            }
        }
    }

    @Test
    fun `every binary16 encoding decodes including subnormals and signed zero`() {
        for (bits in 0..65535) {
            val reader =
                CborReader(java.lang.foreign.MemorySegment.ofArray(byteArrayOf(0xf9.toByte(), (bits ushr 8).toByte(), bits.toByte())))
            val actual = (reader.read() as CborFloat).value
            val exponent = (bits ushr 10) and 31
            val fraction = bits and 1023
            val magnitude =
                when (exponent) {
                    0 -> Math.scalb(fraction.toDouble(), -24)
                    31 -> if (fraction == 0) Double.POSITIVE_INFINITY else Double.NaN
                    else -> Math.scalb((1024 + fraction).toDouble(), exponent - 25)
                }
            val expected = if (bits and 0x8000 != 0) -magnitude else magnitude
            if (expected.isNaN()) assertTrue(actual.isNaN()) else assertEquals(expected.toRawBits(), actual.toRawBits(), bits.toString(16))
        }
    }

    @Test
    fun `all 65536 binary16 patterns and 1022 signaling NaNs preserve payload parity across codecs`(): Unit =
        runBlocking {
            var signalingNanCount = 0
            val narrowOnlyConfig = CborEncoderConfig(narrowFloats = true, retainParsedSlices = false)
            val wire = ByteArray(3)
            wire[0] = 0xf9.toByte()
            for (bits in 0..65535) {
                wire[1] = (bits ushr 8).toByte()
                wire[2] = bits.toByte()

                val v = halfBitsToDouble(bits)
                val raw = v.toRawBits()
                assertEquals(bits, doubleToHalfBits(v), "doubleToHalfBits round-trip mismatch at 0x${bits.toString(16)}")
                assertEquals(2, shortestFloatByteWidth(v, canonicalizeNaN = false), "shortestFloatByteWidth mismatch at 0x${bits.toString(16)}")

                val exponent = (bits ushr 10) and 31
                val fraction = bits and 1023
                if (exponent == 31 && fraction != 0 && (fraction and 0x0200) == 0) {
                    signalingNanCount++
                    assertEquals(0L, raw and 0x0008000000000000L, "Signaling NaN quieted at 0x${bits.toString(16)}")
                }

                val floatItem = CborFloat(v, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT)
                val cborBytes = Cbor.encodeToByteArray(floatItem, narrowOnlyConfig)
                assertContentEquals(wire, cborBytes, "Cbor preferred narrowing mismatch at 0x${bits.toString(16)}")

                val genBytes =
                    CborGenerator.toByteArray(narrowOnlyConfig) {
                        writeFloat64Blocking(v)
                    }
                assertContentEquals(wire, genBytes, "CborGenerator sync narrowing mismatch at 0x${bits.toString(16)}")

                if (!v.isNaN() || bits == 0x7e00) {
                    assertContentEquals(wire, Cbor.CORE_DETERMINISTIC.encodeToByteArray(floatItem))
                    assertContentEquals(
                        wire,
                        CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                            writeFloat64Blocking(v)
                        },
                    )
                } else {
                    assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.encodeToByteArray(floatItem) }
                    assertFailsWith<CborException> {
                        CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                            writeFloat64Blocking(v)
                        }
                    }
                }

                val modelBytes = CborFloat(v, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT).encodeCbor().toByteArray()
                assertContentEquals(wire, modelBytes, "CborOther.encodeCbor mismatch at 0x${bits.toString(16)}")

                val parsedRaw =
                    CborParser.fromBytes(wire).use { parser ->
                        assertEquals(CborTokenType.FLOAT, parser.nextTokenBlocking())
                        parser.floatValue.toRawBits()
                    }
                assertEquals(raw, parsedRaw, "CborParser mismatch at 0x${bits.toString(16)}")
                assertEquals(raw, (Cbor.decodeFull(wire) as CborFloat).value.toRawBits(), "CborReader mismatch at 0x${bits.toString(16)}")
            }
            assertEquals(1022, signalingNanCount)

            // Verify coroutine CborGenerator narrowing and copyCurrentEvent on signaling NaN 0x7c01 and float32 sNaN
            val sNanHalfWire = "f97c01".hexToByteArray()
            val sNanHalfVal = halfBitsToDouble(0x7c01)
            val pipe = CborBytePipe(64L)
            CborGenerator(pipe, narrowOnlyConfig, closePipeOnClose = true).use { gen ->
                gen.writeFloat64(sNanHalfVal)
                gen.closeSuspend()
            }
            val out = java.io.ByteArrayOutputStream()
            pipe.asByteBufferFlow().collect { out.write(it.toByteArray()) }
            assertContentEquals(sNanHalfWire, out.toByteArray())

            val sNanSingleWire = "fa7f800001".hexToByteArray()
            val copiedSync =
                CborGenerator.toByteArray(CborEncoderConfig.DEFAULT) {
                    CborParser.fromBytes(sNanSingleWire).use { parser ->
                        assertEquals(CborTokenType.FLOAT, parser.nextTokenBlocking())
                        copyCurrentStructureBlocking(parser)
                    }
                }
            assertContentEquals(sNanSingleWire, copiedSync)
        }

    @Test
    fun `deep array and map keys hash and compare without recursion`() =
        runBlocking {
            val unbounded = CborDecoderConfig(streamConstraints = CborStreamConstraints.UNBOUNDED)
            val arrayKey = "81".repeat(20000) + "00"
            assertFailsWith<CborException> { decode("a1" + arrayKey + "01") }
            val map = decode("a1" + arrayKey + "01", unbounded) as CborMap
            val equivalent = decode(arrayKey, unbounded)
            assertEquals(1.toBigInteger(), (map[equivalent] as CborInteger).value)
            assertFailsWith<CborException> { decode("a2" + arrayKey + "00" + arrayKey + "01", unbounded) }
            val mapKey = "a1".repeat(1500) + "00" + "00".repeat(1500)
            val left = decode(mapKey, unbounded)
            val right = decode(mapKey, unbounded)
            assertEquals(left.hashCode(), right.hashCode())
            assertTrue(left == right)
        }
}
