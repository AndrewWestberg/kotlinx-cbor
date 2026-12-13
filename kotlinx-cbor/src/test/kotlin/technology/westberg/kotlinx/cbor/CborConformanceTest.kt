package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
    fun `UTF8 rejects overlong surrogates out of range and split code points`(): Unit =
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
                "7f61c261a2ff",
            )) {
                assertRejectedAcrossBufferAndStreaming(hex.hexToByteArray(), label = hex)
            }
            for ((hex, text) in listOf(
                "62c280" to "\u0080",
                "63e0a080" to "\u0800",
                "63ed9fbf" to "\ud7ff",
                "64f0908080" to "\ud800\udc00",
                "64f48fbfbf" to "\udbff\udfff",
            )) {
                assertEquals(text, (decodeAcrossBufferAndStreaming(hex.hexToByteArray()) as CborTextString).value)
            }
            assertEquals(
                "ü水",
                (decodeAcrossBufferAndStreaming("7f62c3bc63e6b0b4ff".hexToByteArray()) as CborTextString).unchunked().value,
            )
        }

    @Test
    fun `unsigned integer boundaries and nonpreferred widths retain values`(): Unit =
        runBlocking {
            for ((hex, value) in listOf(
                "00" to "0",
                "1800" to "0",
                "19ffff" to "65535",
                "1affffffff" to "4294967295",
                "1bffffffffffffffff" to "18446744073709551615",
                "3bffffffffffffffff" to "-18446744073709551616",
            )) {
                val item = decodeAcrossBufferAndStreaming(hex.hexToByteArray()) as CborInteger
                assertEquals(value.toBigInteger(), item.value)
                assertEquals(hex, item.encodeCbor().asSlice().toArray(ValueLayout.JAVA_BYTE).toHexString())
            }
            assertEquals(ULong.MAX_VALUE, (decode("dbffffffffffffffff00").tag!!).ulongValue)
            for (value in 0..19) {
                assertEquals(value.toByte(), (decode((224 + value).toByte().toHexString()) as CborSimpleValue).value)
            }
        }

    @Test
    fun `map keys compare semantically and duplicates are rejected`(): Unit =
        runBlocking {
            val map = decodeAcrossBufferAndStreaming("a201616161626163".hexToByteArray()) as CborMap
            assertEquals("a", (map[CborInteger(1)] as CborTextString).value)
            assertEquals("c", (map[CborTextString("b")] as CborTextString).value)

            // RFC 8949 §5.6.1 generic-data-model duplicate keys across widths, chunked strings/containers,
            // ±0.0, float widths, tags, and nested maps with permuted wire entry order:
            val semanticDuplicates =
                listOf(
                    "a20001180002", // 0 vs 0_0
                    "a22001380002", // -1 vs -1_0
                    "a240015fff02", // h'' vs ''_
                    "a260017fff02", // "" vs ""_
                    "a26161017f6161ff02", // "a" vs (_ "a")
                    "a24161015f4161ff02", // h'61' vs (_ h'61')
                    "a28100019f00ff02", // [0] vs [_ 0]
                    "a2a161610101bf616101ff02", // {"a": 1} vs {_ "a": 1}
                    "a2f9000001f9800002", // 0.0_1 vs -0.0_1
                    "a2f9000001fb800000000000000002", // 0.0_1 vs -0.0_3
                    "a2f93c0001fa3f80000002", // 1.0_1 vs 1.0_2
                    "a2f93e0001fb3ff800000000000002", // 1.5_1 vs 1.5_3
                    "a2f97c0001fb7ff000000000000002", // Infinity_1 vs Infinity_3
                    "a2c10001d801180002", // 1(0) vs 1_0(0_0)
                    "a2c24001d900025fff02", // 2(h'') vs 2_1(''_)
                    "a2a261610161620201a261620261610102", // {"a": 1, "b": 2} vs {"b": 2, "a": 1}
                    "bf6161017f6161ff02ff", // indefinite map with "a" vs (_ "a")
                )
            for (hex in semanticDuplicates) {
                assertRejectedAcrossBufferAndStreaming(hex.hexToByteArray(), label = hex)
            }

            // Distinct major types / tags remain distinct in the generic CBOR data model (RFC 8949 §2),
            // whereas extended bignum / canonical modes reject colliding basic-int and Tag 2/3 bignum keys
            for (distinctHex in listOf("a20001f9000002", "a20001c00002", "a20001613002", "a20001c24002", "a22001c34002")) {
                assertEquals(2, (decodeAcrossBufferAndStreaming(distinctHex.hexToByteArray()) as CborMap).size)
            }
            for (bignumDupHex in listOf("a20001c24002", "a20501c2410502", "a22001c34002", "a2c2410501c242000502")) {
                val raw = bignumDupHex.hexToByteArray()
                assertEquals(2, (decodeAcrossBufferAndStreaming(raw, CborDecoderConfig.STRICT) as CborMap).size)
                for (preferredCfg in listOf(
                    CborDecoderConfig.CORE_DETERMINISTIC,
                    CborDecoderConfig.LENGTH_FIRST_CANONICAL,
                    CborDecoderConfig(requirePreferredSerialization = true),
                )) {
                    assertRejectedAcrossBufferAndStreaming(raw, preferredCfg, label = "$bignumDupHex ($preferredCfg)")
                }
                val looseMap = Cbor.decodeFull(raw)
                assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.encodeToByteArray(looseMap) }
                assertFailsWith<CborException> { Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(looseMap) }
            }

            // DuplicateMapKeyPolicy modes (KEEP_FIRST, OVERWRITE_WITH_LAST, KEEP_ALL) across buffer & streaming decoders
            val definiteVsChunkedKey = "a261616566697273747f6161ff667365636f6e64".hexToByteArray() // {"a": "first", (_ "a"): "second"}
            val keepFirstCfg = CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_FIRST)
            val keepFirstMap = decodeAcrossBufferAndStreaming(definiteVsChunkedKey, keepFirstCfg) as CborMap
            assertEquals(1, keepFirstMap.size)
            assertEquals("first", (keepFirstMap[CborTextString("a")] as CborTextString).value)

            val overwriteCfg = CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST)
            val overwriteMap = decodeAcrossBufferAndStreaming(definiteVsChunkedKey, overwriteCfg) as CborMap
            assertEquals(1, overwriteMap.size)
            assertEquals("second", (overwriteMap[CborTextString("a")] as CborTextString).value)

            val keepAllCfg = CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL)
            val keepAllMap = decodeAcrossBufferAndStreaming(definiteVsChunkedKey, keepAllCfg) as CborMap
            assertEquals(2, keepAllMap.entryPairs.size)
            assertEquals("first", (keepAllMap.entryPairs[0].second as CborTextString).value)
            assertEquals("second", (keepAllMap.entryPairs[1].second as CborTextString).value)

            // Streaming CborGenerator rejects semantic duplicate keys by default and allows them only when configured
            assertFailsWith<CborException> {
                CborGenerator.toByteArray(CborEncoderConfig.DEFAULT) {
                    writeStartMapBlocking(2)
                    writeTextStringBlocking("a")
                    writeIntBlocking(1)
                    writeStartIndefiniteTextStringBlocking()
                    writeTextStringBlocking("a")
                    writeEndIndefiniteTextStringBlocking()
                    writeIntBlocking(2)
                    writeEndMapBlocking()
                }
            }
            assertFailsWith<CborException> {
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                    writeStartMapBlocking(2)
                    writeIntBlocking(0)
                    writeIntBlocking(1)
                    writeTagBlocking(2)
                    writeByteStringBlocking(ByteArray(0))
                    writeIntBlocking(2)
                    writeEndMapBlocking()
                }
            }
            val allowedDupWire =
                CborGenerator.toByteArray(CborEncoderConfig(allowDuplicateMapKeys = true)) {
                    writeStartMapBlocking(2)
                    writeTextStringBlocking("a")
                    writeIntBlocking(1)
                    writeStartIndefiniteTextStringBlocking()
                    writeTextStringBlocking("a")
                    writeEndIndefiniteTextStringBlocking()
                    writeIntBlocking(2)
                    writeEndMapBlocking()
                }
            assertEquals("a26161017f6161ff02", allowedDupWire.toHexString())
        }

    @Test
    fun `deep containers and tag chains do not consume call stack`(): Unit =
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
    fun `fragmentation preserves tags frames and chunk boundaries`(): Unit =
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
                    writeSlice: suspend (CborChannel, ByteArray, Int, Int) -> Unit,
                ): Pair<List<CborDataItem>, List<String>> {
                    val channel = CborChannel(8)
                    channel.parser()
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

        fun accepts(bytes: ByteArray): Boolean =
            try {
                Cbor.decodeFull(bytes)
                true
            } catch (_: CborException) {
                false
            }

        fun isBranchingPrefix(first: Int): Boolean =
            when (first) {
                0x18, 0x38, 0x41, 0x61, 0x58, 0x78, 0x98, 0xb8, 0x81, 0x5f, 0x7f, 0x9f, 0xbf, 0xf8 -> true
                in 0xc0..0xd7 -> true
                else -> false
            }

        val allSeconds = IntArray(256) { it }
        val boundarySeconds = intArrayOf(0x00, 0x01, 0x17, 0x18, 0x1f, 0x20, 0x7f, 0x80, 0xff)

        for (first in 0..255) {
            assertEquals(scalar(first), accepts(byteArrayOf(first.toByte())), first.toString(16))
            val seconds = if (isBranchingPrefix(first)) allSeconds else boundarySeconds
            for (second in seconds) {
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
    fun `all 65536 binary16 encodings including subnormals signed zero and 1022 signaling NaNs round-trip across public codecs`(): Unit =
        runBlocking {
            var signalingNanCount = 0
            val narrowOnlyConfig = CborEncoderConfig(narrowFloats = true, retainParsedSlices = false)
            for (bits in 0..65535) {
                val exponent = (bits ushr 10) and 31
                val fraction = bits and 1023
                val magnitude =
                    when (exponent) {
                        0 -> Math.scalb(fraction.toDouble(), -24)
                        31 -> if (fraction == 0) Double.POSITIVE_INFINITY else Double.NaN
                        else -> Math.scalb((1024 + fraction).toDouble(), exponent - 25)
                    }
                val expected = if (bits and 0x8000 != 0) -magnitude else magnitude

                val v = halfBitsToDouble(bits)
                val raw = v.toRawBits()
                if (expected.isNaN()) {
                    assertTrue(v.isNaN(), "Expected NaN at 0x${bits.toString(16)}")
                } else {
                    assertEquals(expected.toRawBits(), raw, "IEEE 754 binary16 mismatch at 0x${bits.toString(16)}")
                }

                assertEquals(bits, doubleToHalfBits(v), "doubleToHalfBits round-trip mismatch at 0x${bits.toString(16)}")
                assertEquals(2, shortestFloatByteWidth(v, canonicalizeNaN = false), "shortestFloatByteWidth mismatch at 0x${bits.toString(16)}")

                if (exponent == 31 && fraction != 0 && (fraction and 0x0200) == 0) {
                    signalingNanCount++
                    assertEquals(0L, raw and 0x0008000000000000L, "Signaling NaN quieted at 0x${bits.toString(16)}")
                }
            }
            assertEquals(1022, signalingNanCount)

            val representativeBits =
                intArrayOf(
                    // Signed zeros
                    0x0000,
                    0x8000,
                    // Positive and negative subnormals (min, mid, max)
                    0x0001,
                    0x0200,
                    0x03ff,
                    0x8001,
                    0x8200,
                    0x83ff,
                    // Positive and negative normals (min normal, 1.0, 1.5, -2.0, max finite)
                    0x0400,
                    0x3c00,
                    0x3e00,
                    0x7bff,
                    0x8400,
                    0xbc00,
                    0xc000,
                    0xfbff,
                    // Infinities
                    0x7c00,
                    0xfc00,
                    // Canonical quiet NaN
                    0x7e00,
                    // Non-canonical quiet NaNs (positive payload, negative zero/non-zero payload)
                    0x7e01,
                    0x7fff,
                    0xfe00,
                    0xfe01,
                    0xffff,
                    // Signaling NaNs (positive and negative, min/mid/max payload)
                    0x7c01,
                    0x7cff,
                    0x7dff,
                    0xfc01,
                    0xfcff,
                    0xfdff,
                )

            val wire = ByteArray(3)
            wire[0] = 0xf9.toByte()
            for (bits in representativeBits) {
                wire[1] = (bits ushr 8).toByte()
                wire[2] = bits.toByte()

                val v = halfBitsToDouble(bits)
                val raw = v.toRawBits()
                val decoded = (Cbor.decodeFull(wire) as CborFloat).value
                assertEquals(raw, decoded.toRawBits(), "Cbor.decodeFull payload mismatch at 0x${bits.toString(16)}")

                val floatItem = CborFloat(v, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT)
                assertContentEquals(wire, Cbor.encodeToByteArray(floatItem, narrowOnlyConfig), "Cbor narrowing mismatch at 0x${bits.toString(16)}")
                assertContentEquals(
                    wire,
                    CborGenerator.toByteArray(narrowOnlyConfig) { writeFloat64Blocking(v) },
                    "CborGenerator sync narrowing mismatch at 0x${bits.toString(16)}",
                )

                if (!v.isNaN() || bits == 0x7e00) {
                    assertContentEquals(wire, Cbor.CORE_DETERMINISTIC.encodeToByteArray(floatItem))
                    assertContentEquals(
                        wire,
                        CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) { writeFloat64Blocking(v) },
                    )
                } else {
                    assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.encodeToByteArray(floatItem) }
                    assertFailsWith<CborException> {
                        CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) { writeFloat64Blocking(v) }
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
            }

            // Verify coroutine CborGenerator narrowing and copyCurrentStructureBlocking on signaling NaN 0x7c01 and float32 sNaN
            val sNanHalfWire = "f97c01".hexToByteArray()
            val sNanHalfVal = halfBitsToDouble(0x7c01)
            val pipe = CborBytePipe(64L)
            CborGenerator(pipe, narrowOnlyConfig, closePipeOnClose = true).use { gen ->
                gen.writeFloat64(sNanHalfVal)
                gen.closeSuspend()
            }
            assertContentEquals(sNanHalfWire, pipe.drainToByteArray())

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
    fun `deep array and map keys hash and compare without recursion`(): Unit =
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

    @Test
    fun `streaming depth 1500 map keys decode hash and compare across small pipe refills`(): Unit =
        runBlocking {
            val unbounded = CborDecoderConfig(streamConstraints = CborStreamConstraints.UNBOUNDED)
            val depth = 1500
            val wire = ByteArray(depth * 2 + 1)
            for (i in 0 until depth) {
                wire[i] = 0xa1.toByte()
            }

            suspend fun decodeViaSmallPipe(
                bytes: ByteArray,
                config: CborDecoderConfig,
                windowBytes: Long = 64L,
            ): CborDataItem =
                coroutineScope {
                    val pipe = CborBytePipe(windowBytes)
                    val parser = CborParser(pipe, config, closePipeOnClose = true)
                    val writer =
                        launch {
                            try {
                                var pos = 0
                                while (pos < bytes.size) {
                                    val end = minOf(pos + 19, bytes.size)
                                    pipe.write(ByteBuffer.wrap(bytes, pos, end - pos))
                                    pos = end
                                }
                                pipe.close()
                            } catch (_: Throwable) {
                                // Reader may fail early on duplicate keys and close the pipe.
                            }
                        }
                    try {
                        parser.readDataItem()
                    } finally {
                        parser.close()
                        writer.join()
                    }
                }

            // Warm up pipe and slice decode paths once
            val warmLeft = decodeViaSmallPipe(wire, unbounded)
            val warmRight = Cbor.decodeFull(wire, unbounded)
            assertEquals(warmLeft.hashCode(), warmRight.hashCode())
            assertEquals(warmLeft, warmRight)
            assertContentEquals(wire, Cbor.rawBytesOrNull(warmLeft))

            val startNanos = System.nanoTime()
            val pipedLeft = decodeViaSmallPipe(wire, unbounded, windowBytes = 128L)
            val pipedRight = decodeViaSmallPipe(wire, unbounded, windowBytes = 128L)
            assertEquals(pipedLeft.hashCode(), pipedRight.hashCode())
            assertTrue(pipedLeft == pipedRight)
            val elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L
            assertTrue(elapsedMillis < 500L, "Expected depth-1500 pipe decode + hash + equals well under budget, took ${elapsedMillis}ms")

            // Duplicate depth-1500 map key across small pipe refills preserves exact offset and offending byte
            val dupMapWire = ByteArray(1 + wire.size + 1 + wire.size + 1)
            var cursor = 0
            dupMapWire[cursor++] = 0xa2.toByte()
            wire.copyInto(dupMapWire, cursor)
            cursor += wire.size
            dupMapWire[cursor++] = 0x01
            wire.copyInto(dupMapWire, cursor)
            cursor += wire.size
            dupMapWire[cursor] = 0x02

            val ex = assertFailsWith<CborException> { decodeViaSmallPipe(dupMapWire, unbounded, windowBytes = 64L) }
            assertEquals((1 + wire.size + 1).toLong(), ex.offset)
            assertEquals(0xa1, ex.offendingByte)
        }

    @Test
    fun `nested multi-entry complex map keys scale linearly under default and bounded tracking`(): Unit =
        runBlocking {
            // Build nested 2-entry maps: { { ... { 0: 1, 2: 3 } ... : 1, 2: 3 } : 1, 2: 3 }
            // Every level has major=5 and arg=2, activating duplicate-key tracking at all depths under CborDecoderConfig.DEFAULT.
            fun buildNestedTwoEntryMapKeys(levels: Int): ByteArray {
                val out = java.io.ByteArrayOutputStream(levels * 3 + 4)
                repeat(levels) { out.write(0xa2) }
                out.write(0x00)
                out.write(0x01)
                out.write(0x02)
                out.write(0x03)
                repeat(levels - 1) {
                    out.write(0x01)
                    out.write(0x02)
                    out.write(0x03)
                }
                return out.toByteArray()
            }

            val deepDefaultWire = buildNestedTwoEntryMapKeys(450)

            // 1. Slice token-streaming with CborDecoderConfig.DEFAULT (MapKeyTracking.FULL)
            CborParser.fromBytes(deepDefaultWire, CborDecoderConfig.DEFAULT).use { parser ->
                assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                parser.skipChildrenBlocking()
                assertNull(parser.nextTokenBlocking())
            }

            // 2. Pipe token-streaming across 64-byte refills with CborDecoderConfig.DEFAULT
            val pipe = CborBytePipe(64L)
            val pipeParser = CborParser(pipe, CborDecoderConfig.DEFAULT)
            val tokenCountDeferred =
                async {
                    var count = 0
                    while (pipeParser.nextToken() != null) {
                        count++
                    }
                    count
                }
            var off = 0
            while (off < deepDefaultWire.size) {
                val n = minOf(31, deepDefaultWire.size - off)
                pipe.write(ByteBuffer.wrap(deepDefaultWire, off, n))
                off += n
            }
            pipe.close()
            assertTrue(tokenCountDeferred.await() > 1800)
            pipeParser.close()

            // 3. Tree materialization over pipe and slice with CborDecoderConfig.DEFAULT
            val fromSlice = Cbor.decodeFull(deepDefaultWire, CborDecoderConfig.DEFAULT) as CborMap
            val channel = CborChannel(64L, decoderConfig = CborDecoderConfig.DEFAULT)
            val writer =
                async {
                    var p = 0
                    while (p < deepDefaultWire.size) {
                        val n = minOf(29, deepDefaultWire.size - p)
                        channel.write(ByteBuffer.wrap(deepDefaultWire, p, n))
                        p += n
                    }
                    channel.close()
                }
            val fromPipe = channel.read() as CborMap
            writer.await()
            assertEquals(fromSlice.hashCode(), fromPipe.hashCode())
            assertEquals(fromSlice, fromPipe)

            // 4. Bounded tracking with >512B complex key inside deep 2-entry maps over small pipe refills
            val boundedCfg = CborDecoderConfig(mapKeyTracking = MapKeyTracking.BOUNDED)
            val bigPayload = ByteArray(1024) { (it and 0xff).toByte() }
            val boundedWire =
                CborGenerator.toByteArray {
                    repeat(200) { writeStartMapBlocking(2L) }
                    writeStartArrayBlocking(2L)
                    writeByteStringBlocking(bigPayload)
                    writeIntBlocking(1)
                    writeEndArrayBlocking()
                    writeIntBlocking(10)
                    writeIntBlocking(2)
                    writeIntBlocking(20)
                    writeEndMapBlocking()
                    repeat(199) {
                        writeIntBlocking(1)
                        writeIntBlocking(2)
                        writeIntBlocking(3)
                        writeEndMapBlocking()
                    }
                }
            val bPipe = CborBytePipe(64L)
            val bParser = CborParser(bPipe, boundedCfg)
            val bReader =
                async {
                    while (bParser.nextToken() != null) {
                        // exhaust all tokens
                    }
                }
            var bp = 0
            while (bp < boundedWire.size) {
                val n = minOf(37, boundedWire.size - bp)
                bPipe.write(ByteBuffer.wrap(boundedWire, bp, n))
                bp += n
            }
            bPipe.close()
            bReader.await()
            bParser.close()
        }

    @Test
    fun `streaming complex map keys enforce duplicate policies semantic equivalences and table growth across refills`(): Unit =
        runBlocking {
            suspend fun streamViaSmallPipe(
                bytes: ByteArray,
                config: CborDecoderConfig,
                tokenMode: Boolean,
            ): CborDataItem? =
                coroutineScope {
                    val pipe = CborBytePipe(32L)
                    val parser = CborParser(pipe, config, closePipeOnClose = true)
                    val writer =
                        launch {
                            try {
                                var p = 0
                                while (p < bytes.size) {
                                    val n = minOf(7, bytes.size - p)
                                    pipe.write(ByteBuffer.wrap(bytes, p, n))
                                    p += n
                                }
                                pipe.close()
                            } catch (_: Throwable) {
                                // Reader may abort early on duplicate keys and close the pipe.
                            }
                        }
                    try {
                        if (tokenMode) {
                            while (parser.nextToken() != null) {
                                // consume tokens
                            }
                            null
                        } else {
                            parser.readDataItem()
                        }
                    } finally {
                        parser.close()
                        writer.join()
                    }
                }

            // Key 1: definite [ "ab", -0.0 (half), {1: 2, 3: 4} ]
            // Key 2 (semantically equal!): indefinite [_ (_ "a", "b"), +0.0 (double), {_ 3 (2B): 4, 1: 2} ]
            val keyDefiniteHex = "83626162f98000a201020304"
            val keyIndefiniteHex = "9f7f61616162fffb0000000000000000bf190003040102ffff"
            val dupComplexHex = "a2" + keyDefiniteHex + "6166" + keyIndefiniteHex + "6173"
            val dupComplexBytes = dupComplexHex.hexToByteArray()

            // REJECT in both token mode and tree mode
            for (tokenMode in listOf(true, false)) {
                val err =
                    assertFailsWith<CborException> {
                        streamViaSmallPipe(dupComplexBytes, CborDecoderConfig.DEFAULT, tokenMode = tokenMode)
                    }
                assertEquals((1 + keyDefiniteHex.length / 2 + 2).toLong(), err.offset)
                assertEquals(0x9f, err.offendingByte)
            }

            // Tagged NaN payload equivalence vs distinctness:
            // tag 1([f97e01]) == tag 1([fa7fc02000]) -> duplicate rejected
            val sameNanTagged = "a2c181f97e0101c181fa7fc0200002".hexToByteArray()
            assertFailsWith<CborException> {
                streamViaSmallPipe(sameNanTagged, CborDecoderConfig.DEFAULT, tokenMode = true)
            }
            // tag 1([f97e01]) != tag 1([f97e00]) -> distinct NaN payloads accepted
            val distinctNanTagged = "a2c181f97e0101c181f97e0002".hexToByteArray()
            assertNull(streamViaSmallPipe(distinctNanTagged, CborDecoderConfig.DEFAULT, tokenMode = true))
            assertEquals(2, (streamViaSmallPipe(distinctNanTagged, CborDecoderConfig.DEFAULT, tokenMode = false) as CborMap).size)

            // KEEP_FIRST, OVERWRITE_WITH_LAST, KEEP_ALL on duplicate complex keys across 7-byte refills
            val lookupKey = Cbor.decodeFull(keyDefiniteHex.hexToByteArray())
            val keptFirst =
                streamViaSmallPipe(
                    dupComplexBytes,
                    CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_FIRST),
                    tokenMode = false,
                ) as CborMap
            assertEquals(1, keptFirst.size)
            assertEquals("f", keptFirst.getString(lookupKey))

            val keptLast =
                streamViaSmallPipe(
                    dupComplexBytes,
                    CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST),
                    tokenMode = false,
                ) as CborMap
            assertEquals(1, keptLast.size)
            assertEquals("s", keptLast.getString(lookupKey))

            val keptAll =
                streamViaSmallPipe(
                    dupComplexBytes,
                    CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL),
                    tokenMode = false,
                ) as CborMap
            assertEquals(2, keptAll.entryPairs.size)
            val reversedDupBytes = ("a2" + keyIndefiniteHex + "6173" + keyDefiniteHex + "6166").hexToByteArray()
            val keptAllReversed =
                Cbor.decodeFull(
                    reversedDupBytes,
                    CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL),
                ) as CborMap
            assertEquals(keptAll.hashCode(), keptAllReversed.hashCode())
            assertEquals(keptAll, keptAllReversed)

            // > 600 distinct complex keys in a single map exercises 128-bit table growth and parser reset shrinking
            val manyComplexKeysWire =
                CborGenerator.toByteArray {
                    writeStartMapBlocking(600L)
                    for (i in 0 until 600) {
                        writeStartArrayBlocking(2L)
                        writeIntBlocking(i)
                        writeTextStringBlocking("k$i")
                        writeEndArrayBlocking()
                        writeIntBlocking(i)
                    }
                    writeEndMapBlocking()
                }
            assertNull(streamViaSmallPipe(manyComplexKeysWire, CborDecoderConfig.DEFAULT, tokenMode = true))
            val manyDecoded = streamViaSmallPipe(manyComplexKeysWire, CborDecoderConfig.DEFAULT, tokenMode = false) as CborMap
            assertEquals(600, manyDecoded.size)
        }

    @Test
    fun `wide maps and colliding 32-bit key hashes compare accurately without quadratic blowup`() {
        // 1. Wide 2,000-entry maps in reversed insertion order with nested container keys and values
        val count = 2_000
        val entriesForward = LinkedHashMap<CborDataItem, CborDataItem>(count * 2)
        for (i in 0 until count) {
            val k = CborArray(mutableListOf(CborInteger(i.toLong()), CborTextString("key-$i")))
            val v = CborMap(linkedMapOf(CborTextString("v") to CborInteger((i * 3).toLong())))
            entriesForward[k] = v
        }
        val entriesReverse = LinkedHashMap<CborDataItem, CborDataItem>(count * 2)
        for (i in (count - 1) downTo 0) {
            val k = CborArray(mutableListOf(CborInteger(i.toLong()), CborTextString("key-$i")))
            val v = CborMap(linkedMapOf(CborTextString("v") to CborInteger((i * 3).toLong())))
            entriesReverse[k] = v
        }
        val wideA = CborMap(entriesForward)
        val wideB = CborMap(entriesReverse)
        assertEquals(wideA.hashCode(), wideB.hashCode())
        assertEquals(wideA, wideB)

        val entriesMismatch = LinkedHashMap(entriesReverse)
        val lastKey = CborArray(mutableListOf(CborInteger((count - 1).toLong()), CborTextString("key-${count - 1}")))
        entriesMismatch[lastKey] = CborMap(linkedMapOf(CborTextString("v") to CborInteger(-1L)))
        val wideMismatch = CborMap(entriesMismatch)
        assertNotEquals(wideA, wideMismatch)

        // 2. Keys with guaranteed identical 32-bit hashCode() ("Aa" and "BB" blocks)
        val baseCollisions = listOf("Aa", "BB")
        val collidingStrings = ArrayList<CborTextString>(16)
        for (a in baseCollisions) {
            for (b in baseCollisions) {
                for (c in baseCollisions) {
                    for (d in baseCollisions) {
                        collidingStrings.add(CborTextString(a + b + c + d))
                    }
                }
            }
        }
        val commonHash = collidingStrings.first().hashCode()
        for (s in collidingStrings) {
            assertEquals(commonHash, s.hashCode())
        }

        val colMapA = CborMap()
        for ((idx, k) in collidingStrings.withIndex()) {
            colMapA[k] = CborArray(mutableListOf(CborInteger(idx.toLong())))
        }
        val colMapB = CborMap()
        for (idx in collidingStrings.indices.reversed()) {
            colMapB[CborTextString(collidingStrings[idx].value)] = CborArray(mutableListOf(CborInteger(idx.toLong())))
        }
        assertEquals(colMapA.hashCode(), colMapB.hashCode())
        assertEquals(colMapA, colMapB)

        colMapB[CborTextString(collidingStrings[0].value)] = CborArray(mutableListOf(CborInteger(999L)))
        assertNotEquals(colMapA, colMapB)

        // 3. KEEP_ALL multiset equality with 32-bit colliding keys and duplicate entries
        val multisetA =
            CborMap.fromEntries(
                listOf(
                    CborTextString("AaAa") to CborInteger(1),
                    CborTextString("AaAa") to CborInteger(2),
                    CborTextString("BBBB") to CborInteger(1),
                    CborTextString("AaBB") to CborInteger(3),
                ),
            )
        val multisetB =
            CborMap.fromEntries(
                listOf(
                    CborTextString("AaBB") to CborInteger(3),
                    CborTextString("AaAa") to CborInteger(2),
                    CborTextString("BBBB") to CborInteger(1),
                    CborTextString("AaAa") to CborInteger(1),
                ),
            )
        val multisetWrongMultiplicity =
            CborMap.fromEntries(
                listOf(
                    CborTextString("AaAa") to CborInteger(1),
                    CborTextString("BBBB") to CborInteger(2),
                    CborTextString("BBBB") to CborInteger(1),
                    CborTextString("AaBB") to CborInteger(3),
                ),
            )
        assertEquals(multisetA.hashCode(), multisetB.hashCode())
        assertEquals(multisetA, multisetB)
        assertNotEquals(multisetA, multisetWrongMultiplicity)
    }
}
