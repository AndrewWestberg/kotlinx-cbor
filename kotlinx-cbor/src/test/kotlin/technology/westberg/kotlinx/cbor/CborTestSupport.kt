package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

internal fun LongByteBuffer.hex(): String =
    buildString {
        while (hasRemaining()) append(get().toHexString())
    }

internal suspend fun CborBytePipe.drainToByteArray(): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(64)
    while (true) {
        val n = readAvailable(buf, 0, buf.size)
        if (n < 0) break
        if (n > 0) out.write(buf, 0, n)
    }
    return out.toByteArray()
}

internal inline fun <reified T : CborDataItem> CborChannel.assertChannelDecode(
    arguments: Pair<String, T>,
    crossinline assertDecoded: suspend (expectedValue: T, readerResult: T) -> Unit,
): Unit =
    runBlocking {
        val (hex, expectedValue) = arguments
        val writerAsync =
            async {
                val bytes = hex.hexToByteArray()
                val buffer = LongByteBuffer.wrap(bytes)
                write(buffer)
            }
        val readerAsync = async { asCborDataItemFlow().first() }

        val deferreds = awaitAll(readerAsync, writerAsync)
        assertTrue(deferreds[0] is T, "Expected ${T::class.simpleName}, got ${deferreds[0]}")
        assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
        val readerResult = deferreds[0] as T
        assertDecoded(expectedValue, readerResult)
        assertEquals(readPos, writePos, "Expected readPos to equal writePos")
    }

internal fun CborChannel.assertChannelEncode(
    arguments: Pair<String, CborDataItem>,
    buffer: LongByteBuffer? = null,
): Unit =
    runBlocking {
        val (expectedHex, value) = arguments

        val readerAsync = async(start = CoroutineStart.UNDISPATCHED) { asByteBufferFlow().first() }
        val readerAsync2 = async(start = CoroutineStart.UNDISPATCHED) { asCborDataItemFlow().first() }
        val writerAsync = async { write(value, buffer) }

        val deferreds = awaitAll(readerAsync, writerAsync, readerAsync2)
        assertTrue(deferreds[0] is LongByteBuffer, "Expected LongByteBuffer, got ${deferreds[0]}")
        assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
        val encodedHex = (deferreds[0] as LongByteBuffer).hex()
        assertEquals(expectedHex, encodedHex, "Expected $expectedHex, got $encodedHex")
        assertEquals(readPos, writePos, "Expected readPos to equal writePos")
    }

internal suspend fun decodeAcrossBufferAndStreaming(
    bytes: ByteArray,
    config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
): CborDataItem {
    val fromArray = Cbor.decodeFull(bytes, config)
    val lbb = LongByteBuffer.wrap(bytes)
    val fromLbb = Cbor.decodeFull(lbb, config)
    assertEquals(bytes.size.toLong(), lbb.position())
    val bb = ByteBuffer.wrap(bytes)
    val fromBb = Cbor.decodeFull(bb, config)
    assertEquals(bytes.size, bb.position())

    val channel = CborChannel(maxOf(bytes.size, 1).toLong(), decoderConfig = config)
    channel.write(LongByteBuffer.wrap(bytes))
    channel.close()
    val fromChannel = channel.readFull()

    val pipe = CborBytePipe(maxOf(bytes.size, 16).toLong())
    pipe.write(bytes)
    pipe.close()
    val fromPipeParser = CborParser(pipe, config).use { it.readDataItemFull() }
    val fromSliceParser = CborParser.fromBytes(bytes, config).use { it.readDataItemFullBlocking() }

    val fromLazyArray = Cbor.decodeLazyFull(bytes, config)
    val padded = byteArrayOf(0xaa.toByte(), 0xbb.toByte()) + bytes + byteArrayOf(0xcc.toByte())
    val fromLazySlice = Cbor.decodeLazyFull(padded, 2, bytes.size, config)
    val lazyLbb =
        LongByteBuffer.wrap(padded).apply {
            position(2L)
            limit(2L + bytes.size.toLong())
        }
    val fromLazyLbb = Cbor.decodeLazyFull(lazyLbb, config)
    assertEquals(2L + bytes.size.toLong(), lazyLbb.position())
    val lazyBb = ByteBuffer.wrap(padded, 2, bytes.size)
    val fromLazyBb = Cbor.decodeLazyFull(lazyBb, config)
    assertEquals(2 + bytes.size, lazyBb.position())

    assertEquals(fromArray, fromLbb)
    assertEquals(fromArray, fromBb)
    assertEquals(fromArray, fromChannel)
    assertEquals(fromArray, fromPipeParser)
    assertEquals(fromArray, fromSliceParser)
    assertEquals(fromArray, fromLazyArray)
    assertEquals(fromArray, fromLazySlice)
    assertEquals(fromArray, fromLazyLbb)
    assertEquals(fromArray, fromLazyBb)
    return fromArray
}

internal suspend fun assertRejectedAcrossBufferAndStreaming(
    bytes: ByteArray,
    config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    checkTokenStream: Boolean = bytes.isNotEmpty(),
    checkOneBytePipe: Boolean = bytes.size <= 64,
    label: String = bytes.toHexString(),
) {
    assertFailsWith<CborException>("Expected Cbor.decodeFull(ByteArray) rejection for '$label'") {
        Cbor.decodeFull(bytes, config)
    }
    assertFailsWith<CborException>("Expected Cbor.decodeLazyFull(ByteArray) rejection for '$label'") {
        Cbor.decodeLazyFull(bytes, config)
    }

    val pad = byteArrayOf(0xaa.toByte(), 0xbb.toByte())
    val suffix = byteArrayOf(0xcc.toByte())
    val padded = pad + bytes
    val sliceBacking = padded + suffix
    assertFailsWith<CborException>("Expected Cbor.decodeLazyFull(ByteArray, offset, length) rejection for '$label'") {
        Cbor.decodeLazyFull(sliceBacking, 2, bytes.size, config)
    }

    val lbb = LongByteBuffer.wrap(padded).apply { position(2L) }
    assertFailsWith<CborException>("Expected Cbor.decodeFull(LongByteBuffer) rejection for '$label'") {
        Cbor.decodeFull(lbb, config)
    }
    assertEquals(2L, lbb.position(), "LongByteBuffer position mutated on '$label'")

    val lazyLbb = LongByteBuffer.wrap(padded).apply { position(2L) }
    assertFailsWith<CborException>("Expected Cbor.decodeLazyFull(LongByteBuffer) rejection for '$label'") {
        Cbor.decodeLazyFull(lazyLbb, config)
    }
    assertEquals(2L, lazyLbb.position(), "LongByteBuffer position mutated on decodeLazyFull '$label'")

    val bb = ByteBuffer.wrap(padded, 2, bytes.size).asReadOnlyBuffer()
    assertFailsWith<CborException>("Expected Cbor.decodeFull(ByteBuffer) rejection for '$label'") {
        Cbor.decodeFull(bb, config)
    }
    assertEquals(2, bb.position(), "ByteBuffer position mutated on '$label'")

    val lazyBb = ByteBuffer.wrap(padded, 2, bytes.size).asReadOnlyBuffer()
    assertFailsWith<CborException>("Expected Cbor.decodeLazyFull(ByteBuffer) rejection for '$label'") {
        Cbor.decodeLazyFull(lazyBb, config)
    }
    assertEquals(2, lazyBb.position(), "ByteBuffer position mutated on decodeLazyFull '$label'")

    val directLazyBb =
        ByteBuffer.allocateDirect(sliceBacking.size).apply {
            put(sliceBacking)
            position(2)
            limit(2 + bytes.size)
        }
    assertFailsWith<CborException>("Expected Cbor.decodeLazyFull(direct ByteBuffer) rejection for '$label'") {
        Cbor.decodeLazyFull(directLazyBb, config)
    }
    assertEquals(2, directLazyBb.position(), "Direct ByteBuffer position mutated on decodeLazyFull '$label'")

    val channel = CborChannel(maxOf(bytes.size, 1).toLong(), decoderConfig = config)
    channel.write(LongByteBuffer.wrap(bytes))
    channel.close()
    assertFailsWith<CborException>("Expected CborChannel.readFull rejection for '$label'") {
        channel.readFull()
    }

    val pipe = CborBytePipe(maxOf(bytes.size, 16).toLong())
    pipe.write(bytes)
    pipe.close()
    assertFailsWith<CborException>("Expected CborParser(CborBytePipe).readDataItemFull rejection for '$label'") {
        CborParser(pipe, config).use { it.readDataItemFull() }
    }

    if (checkOneBytePipe) {
        coroutineScope {
            val oneBytePipe = CborBytePipe(capacity = 1L)
            val writer =
                launch {
                    try {
                        if (bytes.isNotEmpty()) {
                            oneBytePipe.write(bytes)
                        }
                        oneBytePipe.close()
                    } catch (_: IllegalStateException) {
                        // Expected when pipe is closed after early parser failure.
                    } catch (_: CborException) {
                        // Expected when pipe is closed after early parser failure.
                    }
                }
            try {
                assertFailsWith<CborException>(
                    "Expected 1-byte CborBytePipe readDataItemFull rejection for '$label'",
                ) {
                    CborParser(oneBytePipe, config).use { it.readDataItemFull() }
                }
            } finally {
                writer.cancel()
                oneBytePipe.close()
                writer.join()
            }
        }
    }

    val fullTrackingConfig =
        if (config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.REJECT &&
            config.mapKeyTracking != MapKeyTracking.FULL
        ) {
            config.copy(mapKeyTracking = MapKeyTracking.FULL)
        } else {
            config
        }

    assertFailsWith<CborException>("Expected CborParser.fromBytes.readDataItemFullBlocking rejection for '$label'") {
        CborParser.fromBytes(bytes, config).use { it.readDataItemFullBlocking() }
    }
    assertFailsWith<CborException>("Expected FULL CborParser.fromBytes.readDataItemFullBlocking rejection for '$label'") {
        CborParser.fromBytes(bytes, fullTrackingConfig).use { it.readDataItemFullBlocking() }
    }

    if (checkTokenStream && bytes.isNotEmpty()) {
        assertFailsWith<CborException>("Expected CborParser token stream rejection for '$label'") {
            CborParser.fromBytes(bytes, config).use { parser ->
                while (true) {
                    val token = parser.nextTokenBlocking() ?: break
                    when (token) {
                        CborTokenType.BYTE_STRING -> parser.readBytesBlocking()
                        CborTokenType.TEXT_STRING -> parser.readTextBlocking()
                        else -> Unit
                    }
                }
            }
        }
        assertFailsWith<CborException>("Expected FULL CborParser lazy token stream rejection for '$label'") {
            CborParser.fromBytes(bytes, fullTrackingConfig).use { parser ->
                while (parser.nextTokenBlocking() != null) {
                    // Intentionally skip string payloads lazily via nextTokenBlocking()
                }
            }
        }
        if (checkOneBytePipe) {
            coroutineScope {
                val oneBytePipe = CborBytePipe(capacity = 1L)
                val writer =
                    launch {
                        try {
                            oneBytePipe.write(bytes)
                            oneBytePipe.close()
                        } catch (_: IllegalStateException) {
                            // Expected when pipe is closed after early parser failure.
                        } catch (_: CborException) {
                            // Expected when pipe is closed after early parser failure.
                        }
                    }
                try {
                    assertFailsWith<CborException>(
                        "Expected 1-byte CborBytePipe token stream rejection for '$label'",
                    ) {
                        CborParser(oneBytePipe, config).use { parser ->
                            while (true) {
                                val token = parser.nextToken() ?: break
                                when (token) {
                                    CborTokenType.BYTE_STRING -> parser.readBytes()
                                    CborTokenType.TEXT_STRING -> parser.readText()
                                    else -> Unit
                                }
                            }
                        }
                    }
                } finally {
                    writer.cancel()
                    oneBytePipe.close()
                    writer.join()
                }
            }
        }
    }
}

internal data class AppendixAVector(
    val hex: String,
    val deterministicHex: String,
    val diagnostic: String,
)

internal object Rfc8949TestVectors {
    val APPENDIX_A: List<AppendixAVector> =
        listOf(
            AppendixAVector("00", "00", "0"),
            AppendixAVector("01", "01", "1"),
            AppendixAVector("0a", "0a", "10"),
            AppendixAVector("17", "17", "23"),
            AppendixAVector("1818", "1818", "24"),
            AppendixAVector("1819", "1819", "25"),
            AppendixAVector("1864", "1864", "100"),
            AppendixAVector("1903e8", "1903e8", "1000"),
            AppendixAVector("1a000f4240", "1a000f4240", "1000000"),
            AppendixAVector("1b000000e8d4a51000", "1b000000e8d4a51000", "1000000000000"),
            AppendixAVector("1bffffffffffffffff", "1bffffffffffffffff", "18446744073709551615"),
            AppendixAVector("c249010000000000000000", "c249010000000000000000", "18446744073709551616"),
            AppendixAVector("3bffffffffffffffff", "3bffffffffffffffff", "-18446744073709551616"),
            AppendixAVector("c349010000000000000000", "c349010000000000000000", "-18446744073709551617"),
            AppendixAVector("20", "20", "-1"),
            AppendixAVector("29", "29", "-10"),
            AppendixAVector("3863", "3863", "-100"),
            AppendixAVector("3903e7", "3903e7", "-1000"),
            AppendixAVector("f90000", "f90000", "0.0"),
            AppendixAVector("f98000", "f98000", "-0.0"),
            AppendixAVector("f93c00", "f93c00", "1.0"),
            AppendixAVector("fb3ff199999999999a", "fb3ff199999999999a", "1.1"),
            AppendixAVector("f93e00", "f93e00", "1.5"),
            AppendixAVector("f97bff", "f97bff", "65504.0"),
            AppendixAVector("fa47c35000", "fa47c35000", "100000.0"),
            AppendixAVector("fa7f7fffff", "fa7f7fffff", "3.4028234663852886e+38"),
            AppendixAVector("fb7e37e43c8800759c", "fb7e37e43c8800759c", "1.0e+300"),
            AppendixAVector("f90001", "f90001", "5.960464477539063e-8"),
            AppendixAVector("f90400", "f90400", "0.00006103515625"),
            AppendixAVector("f9c400", "f9c400", "-4.0"),
            AppendixAVector("fbc010666666666666", "fbc010666666666666", "-4.1"),
            AppendixAVector("f97c00", "f97c00", "Infinity"),
            AppendixAVector("f97e00", "f97e00", "NaN"),
            AppendixAVector("f9fc00", "f9fc00", "-Infinity"),
            AppendixAVector("fa7f800000", "f97c00", "Infinity"),
            AppendixAVector("fa7fc00000", "f97e00", "NaN"),
            AppendixAVector("faff800000", "f9fc00", "-Infinity"),
            AppendixAVector("fb7ff0000000000000", "f97c00", "Infinity"),
            AppendixAVector("fb7ff8000000000000", "f97e00", "NaN"),
            AppendixAVector("fbfff0000000000000", "f9fc00", "-Infinity"),
            AppendixAVector("f4", "f4", "false"),
            AppendixAVector("f5", "f5", "true"),
            AppendixAVector("f6", "f6", "null"),
            AppendixAVector("f7", "f7", "undefined"),
            AppendixAVector("f0", "f0", "simple(16)"),
            AppendixAVector("f8ff", "f8ff", "simple(255)"),
            AppendixAVector(
                "c074323031332d30332d32315432303a30343a30305a",
                "c074323031332d30332d32315432303a30343a30305a",
                "0(\"2013-03-21T20:04:00Z\")",
            ),
            AppendixAVector("c11a514b67b0", "c11a514b67b0", "1(1363896240)"),
            AppendixAVector("c1fb41d452d9ec200000", "c1fb41d452d9ec200000", "1(1363896240.5)"),
            AppendixAVector("d74401020304", "d74401020304", "23(h'01020304')"),
            AppendixAVector("d818456449455446", "d818456449455446", "24(h'6449455446')"),
            AppendixAVector(
                "d82076687474703a2f2f7777772e6578616d706c652e636f6d",
                "d82076687474703a2f2f7777772e6578616d706c652e636f6d",
                "32(\"http://www.example.com\")",
            ),
            AppendixAVector("40", "40", "h''"),
            AppendixAVector("4401020304", "4401020304", "h'01020304'"),
            AppendixAVector("60", "60", "\"\""),
            AppendixAVector("6161", "6161", "\"a\""),
            AppendixAVector("6449455446", "6449455446", "\"IETF\""),
            AppendixAVector("62225c", "62225c", "\"\\\"\\\\\""),
            AppendixAVector("62c3bc", "62c3bc", "\"\u00fc\""),
            AppendixAVector("63e6b0b4", "63e6b0b4", "\"\u6c34\""),
            AppendixAVector("64f0908591", "64f0908591", "\"\ud800\udd51\""),
            AppendixAVector("80", "80", "[]"),
            AppendixAVector("83010203", "83010203", "[1, 2, 3]"),
            AppendixAVector("8301820203820405", "8301820203820405", "[1, [2, 3], [4, 5]]"),
            AppendixAVector(
                "98190102030405060708090a0b0c0d0e0f101112131415161718181819",
                "98190102030405060708090a0b0c0d0e0f101112131415161718181819",
                "[1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25]",
            ),
            AppendixAVector("a0", "a0", "{}"),
            AppendixAVector("a201020304", "a201020304", "{1: 2, 3: 4}"),
            AppendixAVector("a26161016162820203", "a26161016162820203", "{\"a\": 1, \"b\": [2, 3]}"),
            AppendixAVector("826161a161626163", "826161a161626163", "[\"a\", {\"b\": \"c\"}]"),
            AppendixAVector(
                "a56161614161626142616361436164614461656145",
                "a56161614161626142616361436164614461656145",
                "{\"a\": \"A\", \"b\": \"B\", \"c\": \"C\", \"d\": \"D\", \"e\": \"E\"}",
            ),
            AppendixAVector("5f42010243030405ff", "450102030405", "(_ h'0102', h'030405')"),
            AppendixAVector("7f657374726561646d696e67ff", "6973747265616d696e67", "(_ \"strea\", \"ming\")"),
            AppendixAVector("9fff", "80", "[_ ]"),
            AppendixAVector("9f018202039f0405ffff", "8301820203820405", "[_ 1, [2, 3], [_ 4, 5]]"),
            AppendixAVector("9f01820203820405ff", "8301820203820405", "[_ 1, [2, 3], [4, 5]]"),
            AppendixAVector("83018202039f0405ff", "8301820203820405", "[1, [2, 3], [_ 4, 5]]"),
            AppendixAVector("83019f0203ff820405", "8301820203820405", "[1, [_ 2, 3], [4, 5]]"),
            AppendixAVector(
                "9f0102030405060708090a0b0c0d0e0f101112131415161718181819ff",
                "98190102030405060708090a0b0c0d0e0f101112131415161718181819",
                "[_ 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25]",
            ),
            AppendixAVector("bf61610161629f0203ffff", "a26161016162820203", "{_ \"a\": 1, \"b\": [_ 2, 3]}"),
            AppendixAVector("826161bf61626163ff", "826161a161626163", "[\"a\", {_ \"b\": \"c\"}]"),
            AppendixAVector("bf6346756ef563416d7421ff", "a263416d74216346756ef5", "{_ \"Fun\": true, \"Amt\": -2}"),
        )

    val APPENDIX_F1_TOO_MUCH_DATA: List<Pair<String, Long>> =
        listOf(
            "0000" to 1L,
            "0102" to 1L,
            "1818ff" to 2L,
            "4000" to 1L,
            "616100" to 2L,
            "8000" to 1L,
            "a001" to 1L,
            "9fff00" to 2L,
            "bfff00" to 2L,
            "c074323031332d30332d32315432303a30343a30305a00" to 22L,
        )

    val APPENDIX_F2_TRUNCATED: List<String> =
        listOf(
            "",
            "18",
            "19",
            "1a",
            "1b",
            "1901",
            "1a0102",
            "1a010203",
            "1b01020304050607",
            "38",
            "58",
            "78",
            "98",
            "9a01ff00",
            "b8",
            "d8",
            "d818",
            "f8",
            "f900",
            "fa0000",
            "fb000000",
            "41",
            "4201",
            "61",
            "6261",
            "5affffffff00",
            "5bffffffffffffffff010203",
            "7affffffff00",
            "7b7fffffffffffffff010203",
            "81",
            "818181818181818181",
            "8200",
            "8201",
            "a1",
            "a100",
            "a101",
            "a16161",
            "a162c3bc",
            "a142cafe",
            "a1c06a323032362d30312d3031",
            "a1d7420102",
            "a161618201",
            "a20102",
            "a2010203",
            "a2000000",
            "a26161016162",
            "c0",
            "c2",
            "5f4100",
            "7f6100",
            "7f6161",
            "9f",
            "9f01",
            "9f0102",
            "bf",
            "bf6161",
            "bf616101",
            "bf6161016162",
            "bf01020102",
            "819f",
            "9f8000",
            "9f9f9f9f9fffffffff",
            "9f819f819f9fffffff",
        )

    val APPENDIX_F3_MALFORMED: List<String> =
        (0..31).map { "f8" + it.toByte().toHexString() } +
            listOf(
                "1c",
                "1d",
                "1e",
                "1f",
                "3c",
                "3d",
                "3e",
                "3f",
                "5c",
                "5d",
                "5e",
                "7c",
                "7d",
                "7e",
                "9c",
                "9d",
                "9e",
                "bc",
                "bd",
                "be",
                "dc",
                "dd",
                "de",
                "df",
                "fc",
                "fd",
                "fe",
                "ff",
                "5f00ff",
                "5f21ff",
                "5f6100ff",
                "5f6161ff",
                "5f80ff",
                "5fa0ff",
                "5fc000ff",
                "5fc04101ff",
                "5fe0ff",
                "7f4100ff",
                "7fc06161ff",
                "5f5f4100ffff",
                "7f7f6100ffff",
                "7f7f6161ffff",
                "81ff",
                "8200ff",
                "a1ff",
                "a1ff00",
                "a100ff",
                "a20000ff",
                "9f81ff",
                "9f829f819f9fffffffff",
                "bf00ff",
                "bf01ff",
                "bf000000ff",
                "bf6161016162ff",
            )

    /**
     * RFC 8949 §4.2.1 vs §4.2.3 distinguishing map keys:
     *   10 -> 0a (1B), 100 -> 1864 (2B), -1 -> 20 (1B), "z" -> 617a (2B),
     *   "aa" -> 626161 (3B), [100] -> 811864 (3B), [-1] -> 8120 (2B), false -> f4 (1B).
     */
    fun canonicalOrderInputKeys(): List<CborDataItem> =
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

    fun expectedCoreDeterministicKeys(): List<CborDataItem> =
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

    fun expectedLengthFirstKeys(): List<CborDataItem> =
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
}

internal data class ClassMethodCodeInfo(
    val name: String,
    val descriptor: String,
    val codeLength: Int,
)

internal fun parseClassMethodCodeLengths(classBytes: ByteArray): List<ClassMethodCodeInfo> {
    val dis = DataInputStream(ByteArrayInputStream(classBytes))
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
            else -> error("Unsupported constant pool tag: $tag")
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
    val result = ArrayList<ClassMethodCodeInfo>(methodsCount)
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
            ClassMethodCodeInfo(
                name = utf8Pool[nameIdx] ?: "",
                descriptor = utf8Pool[descIdx] ?: "",
                codeLength = codeLen,
            ),
        )
    }
    return result
}
