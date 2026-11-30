package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.canonical.CanonicalComparator
import kotlinx.cbor.canonical.CanonicalMap
import kotlinx.cbor.canonical.CoreDeterministicComparator
import kotlinx.cbor.canonical.canonicalMapOf
import kotlinx.cbor.canonical.coreDeterministicMapOf
import kotlinx.cbor.ktx.cborMap
import kotlinx.cbor.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.nio.ByteBuffer
import kotlin.test.*

class Rfc8949AppendixAndConfigTest {
    private data class AppendixAVector(
        val hex: String,
        val deterministicHex: String,
        val diagnostic: String,
    )

    private val appendixAVectors: List<AppendixAVector> =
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
                "d8207668747474703a2f2f7777772e6578616d706c652e636f6d".replace("74747470", "747470"),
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

    @Test
    fun `RFC 8949 Appendix A all diagnostic examples round-trip and canonicalize`() =
        runBlocking {
            assertEquals(81, appendixAVectors.size)
            for (vector in appendixAVectors) {
                val rawBytes = vector.hex.hexToByteArray()

                // 1. Synchronous decodeFull matches streaming CborChannel
                val item = Cbor.decodeFull(rawBytes)
                val channel = CborChannel(maxOf(rawBytes.size.toLong(), 1L))
                channel.write(LongByteBuffer.wrap(rawBytes))
                channel.close()
                val streamedItem = channel.read()
                assertEquals(streamedItem, item, "Sync vs channel mismatch for ${vector.hex}")

                // 2. Wire-preserving default re-encoding
                assertEquals(vector.hex, Cbor.encodeToByteArray(item, CborEncoderConfig.DEFAULT).toHexString())
                assertEquals(vector.hex, Cbor.rawBytesOrNull(item)?.toHexString())

                // 3. Diagnostic notation formatting
                assertEquals(vector.diagnostic, item.toDiagnosticNotation(), "Diagnostic mismatch for ${vector.hex}")

                // 4. Core Deterministic encoding (RFC 8949 Section 4.2.1)
                val deterministicBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(item)
                assertEquals(
                    vector.deterministicHex,
                    deterministicBytes.toHexString(),
                    "Core deterministic mismatch for ${vector.hex}",
                )

                // 5. Core Deterministic output passes CORE_DETERMINISTIC strict decoder validation
                val strictDecoded = Cbor.CORE_DETERMINISTIC.decodeFull(deterministicBytes)
                assertEquals(
                    vector.deterministicHex,
                    Cbor.CORE_DETERMINISTIC.encodeToByteArray(strictDecoded).toHexString(),
                )

                // 6. 1-byte bounded pipe CborParser + CborGenerator round-trip (item + token streaming)
                val inPipe = CborBytePipe(capacity = 1L)
                val writer =
                    async {
                        inPipe.write(rawBytes)
                        inPipe.close()
                    }
                val itemParser = CborParser(inPipe)
                val pipedItem = itemParser.readDataItem()
                assertNull(itemParser.nextToken())
                writer.await()
                assertEquals(item, pipedItem, "1-byte pipe readDataItem mismatch for ${vector.hex}")
                assertEquals(vector.hex, Cbor.rawBytesOrNull(pipedItem)?.toHexString())

                val tokenInPipe = CborBytePipe(capacity = 1L)
                val tokenOutPipe = CborBytePipe(capacity = 2L)
                val tokenProducer =
                    async {
                        tokenInPipe.write(rawBytes)
                        tokenInPipe.close()
                    }
                val tokenCopier =
                    async {
                        val p = CborParser(tokenInPipe)
                        val g =
                            CborGenerator(
                                pipe = tokenOutPipe,
                                config = CborEncoderConfig.DEFAULT,
                                closePipeOnClose = true,
                            )
                        assertNotNull(p.nextToken())
                        g.copyCurrentStructure(p)
                        assertNull(p.nextToken())
                        g.close()
                    }
                val copiedOut = java.io.ByteArrayOutputStream()
                tokenOutPipe.asByteBufferFlow().collect { chunk -> copiedOut.write(chunk.toByteArray()) }
                tokenProducer.await()
                tokenCopier.await()
                val copiedBytes = copiedOut.toByteArray()
                // Note: copyCurrentStructure copies event-by-event structure; re-decoding matches item value
                assertEquals(item, Cbor.decodeFull(copiedBytes), "Token copyCurrentStructure mismatch for ${vector.hex}")

                val genPipe = CborBytePipe(capacity = 2L)
                val genJob =
                    async {
                        val g =
                            CborGenerator(
                                pipe = genPipe,
                                config = CborEncoderConfig.CORE_DETERMINISTIC,
                                closePipeOnClose = true,
                            )
                        g.writeDataItem(item)
                        g.close()
                    }
                val genOut = java.io.ByteArrayOutputStream()
                genPipe.asByteBufferFlow().collect { chunk -> genOut.write(chunk.toByteArray()) }
                genJob.await()
                val genDeterministicBytes = genOut.toByteArray()
                assertEquals(
                    vector.deterministicHex,
                    genDeterministicBytes.toHexString(),
                    "Bounded CborGenerator CORE_DETERMINISTIC mismatch for ${vector.hex}",
                )
            }
        }

    @Test
    fun `RFC 8949 Appendix F1 too much data rejected by decodeFull and prefix-decoded by decodeFirst`() {
        val tooMuchDataVectors =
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
        val padPrefix = byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte())
        for ((hex, expectedPrefixLen) in tooMuchDataVectors) {
            val bytes = hex.hexToByteArray()
            val ex =
                assertFailsWith<CborException>("Expected trailing byte failure for $hex") {
                    Cbor.decodeFull(bytes)
                }
            assertEquals(expectedPrefixLen, ex.offset)

            val padded = padPrefix + bytes
            val fullLbb = LongByteBuffer.wrap(padded).apply { position(3L) }
            val fullLbbEx =
                assertFailsWith<CborException>("Expected LongByteBuffer trailing byte failure for $hex") {
                    Cbor.decodeFull(fullLbb)
                }
            assertEquals(expectedPrefixLen, fullLbbEx.offset)
            assertEquals(3L, fullLbb.position())

            val heapFullBb = ByteBuffer.wrap(padded, 3, bytes.size)
            val roFullBb = ByteBuffer.wrap(padded, 3, bytes.size).asReadOnlyBuffer()
            val directFullBb =
                ByteBuffer.allocateDirect(padded.size).apply {
                    put(padded)
                    flip()
                    position(3)
                }
            for (candidate in listOf(heapFullBb, roFullBb, directFullBb)) {
                val bbEx =
                    assertFailsWith<CborException>("Expected ByteBuffer trailing byte failure for $hex") {
                        Cbor.decodeFull(candidate)
                    }
                assertEquals(expectedPrefixLen, bbEx.offset)
                assertEquals(3, candidate.position())
            }

            val firstResult = Cbor.decodeFirst(bytes)
            assertEquals(expectedPrefixLen, firstResult.bytesConsumed)

            val lbb = LongByteBuffer.wrap(bytes)
            val lbbItem = Cbor.decodeFirst(lbb)
            assertEquals(firstResult.item, lbbItem)
            assertEquals(expectedPrefixLen, lbb.position())
            assertTrue(lbb.hasRemaining())

            val bb = ByteBuffer.wrap(bytes)
            val bbItem = Cbor.decodeFirst(bb)
            assertEquals(firstResult.item, bbItem)
            assertEquals(expectedPrefixLen.toInt(), bb.position())
            assertTrue(bb.hasRemaining())

            val roFirstBb = ByteBuffer.wrap(padded, 3, bytes.size).asReadOnlyBuffer()
            assertEquals(firstResult.item, Cbor.decodeFirst(roFirstBb))
            assertEquals(3 + expectedPrefixLen.toInt(), roFirstBb.position())

            val directFirstBb =
                ByteBuffer.allocateDirect(padded.size).apply {
                    put(padded)
                    flip()
                    position(3)
                }
            assertEquals(firstResult.item, Cbor.decodeFirst(directFirstBb))
            assertEquals(3 + expectedPrefixLen.toInt(), directFirstBb.position())
        }
    }

    @Test
    fun `RFC 8949 Appendix F2 and F3 truncated and syntax error vectors are rejected`() {
        val truncatedF2 =
            listOf(
                "",
                "18",
                "1901",
                "1a010203",
                "1b01020304050607",
                "38",
                "4201",
                "6261",
                "81",
                "8201",
                "a101",
                "a2010203",
                "c2",
                "d818",
                "5f4100",
                "7f6161",
                "9f01",
                "bf616101",
                "f8",
                "f900",
                "fa0000",
                "fb000000",
            )
        val pad = byteArrayOf(0xaa.toByte(), 0xbb.toByte())
        for (hex in truncatedF2) {
            val raw = if (hex.isEmpty()) ByteArray(0) else hex.hexToByteArray()
            assertFailsWith<CborException>("Expected truncation failure for '$hex'") {
                Cbor.decodeFull(raw)
            }
            val padded = pad + raw
            val lbb = LongByteBuffer.wrap(padded).apply { position(2L) }
            assertFailsWith<CborException> { Cbor.decodeFull(lbb) }
            assertEquals(2L, lbb.position())
            assertFailsWith<CborException> { Cbor.decodeFirst(lbb) }
            assertEquals(2L, lbb.position())
            if (raw.isNotEmpty()) {
                assertFailsWith<CborException> { Cbor.decodeSequence(lbb) }
                assertEquals(2L, lbb.position())
            }
            val roBb = ByteBuffer.wrap(padded, 2, raw.size).asReadOnlyBuffer()
            assertFailsWith<CborException> { Cbor.decodeFull(roBb) }
            assertEquals(2, roBb.position())
            assertFailsWith<CborException> { Cbor.decodeFirst(roBb) }
            assertEquals(2, roBb.position())
        }

        // All 32 reserved two-byte simple value encodings f800..f81f plus reserved additional info
        val reservedSimpleTwoByte = (0..31).map { "f8" + it.toByte().toHexString() }
        val syntaxF3 =
            reservedSimpleTwoByte +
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
                    "5f6161ff",
                    "7f4100ff",
                    "5f5f4100ffff",
                    "7f7f6161ffff",
                    "bf01ff",
                    "bf6161016162ff",
                )
        for (hex in syntaxF3) {
            val raw = hex.hexToByteArray()
            assertFailsWith<CborException>("Expected syntax failure for '$hex'") {
                Cbor.decodeFull(raw)
            }
            val padded = pad + raw
            val lbb = LongByteBuffer.wrap(padded).apply { position(2L) }
            assertFailsWith<CborException> { Cbor.decodeFull(lbb) }
            assertEquals(2L, lbb.position())
            assertFailsWith<CborException> { Cbor.decodeFirst(lbb) }
            assertEquals(2L, lbb.position())
            assertFailsWith<CborException> { Cbor.decodeSequence(lbb) }
            assertEquals(2L, lbb.position())

            val directBb =
                ByteBuffer.allocateDirect(padded.size).apply {
                    put(padded)
                    flip()
                    position(2)
                }
            assertFailsWith<CborException> { Cbor.decodeFull(directBb) }
            assertEquals(2, directBb.position())
            assertFailsWith<CborException> { Cbor.decodeFirst(directBb) }
            assertEquals(2, directBb.position())
        }
    }

    @Test
    fun `Tag 2 and Tag 3 bignums round-trip canonicalize and enforce strictness`() {
        val twoPow64 = BigInteger.ONE.shiftLeft(64)
        val negBoundary = twoPow64.negate().subtract(BigInteger.ONE) // -2^64 - 1
        val hugePos = BigInteger.ONE.shiftLeft(512).add(BigInteger("12345678901234567890"))
        val hugeNeg = BigInteger.ONE.shiftLeft(520).negate().subtract(BigInteger("987654321"))

        for ((value, expectedHexPrefix) in listOf(
            twoPow64 to "c249010000000000000000",
            negBoundary to "c349010000000000000000",
            hugePos to "c2",
            hugeNeg to "c3",
        )) {
            val encodedItem = CborBignum.encode(value, preferBasicInteger = true)
            assertTrue(CborBignum.isBignum(encodedItem))
            val wire = Cbor.encodeToByteArray(encodedItem)
            assertTrue(wire.toHexString().startsWith(expectedHexPrefix))
            val decoded = Cbor.CORE_DETERMINISTIC.decodeFull(wire)
            assertEquals(value, decoded.toBigInteger())
            assertEquals(value, CborBignum.decode(decoded))
        }

        // Basic 64-bit integers via CborInteger.fromBigInteger and CborBignum.encode(preferBasicInteger=true)
        assertIs<CborInteger>(CborInteger.fromBigInteger(BigInteger.valueOf(42)))
        assertIs<CborByteString>(CborInteger.fromBigInteger(twoPow64))
        assertEquals(twoPow64, CborInteger.fromBigInteger(twoPow64).toBigInteger())

        // Non-minimal bignum (leading zero byte, fits in 64-bit integer, or indefinite-length chunks)
        val leadingZeroBignum = "c24a00010000000000000000".hexToByteArray()
        val smallValueBignum = "c24105".hexToByteArray() // 2(h'05') == 5, fits in Major Type 0
        val emptyZeroBignum = "c240".hexToByteArray() // 2(h'') == 0
        val chunkedBignum = "c25f4101480000000000000000ff".hexToByteArray() // 2((_ h'01', h'0000000000000000')) == 2^64

        // Generic DEFAULT and STRICT decoders accept valid non-minimal bignums per RFC 8949 section 3.4.3,
        // while preferred-serialization and canonical decoders reject them.
        val looseSmall = Cbor.DEFAULT.decodeFull(smallValueBignum)
        assertEquals(BigInteger.valueOf(5), CborBignum.decode(looseSmall, requireMinimal = false))
        assertFailsWith<CborException> { CborBignum.decode(looseSmall, requireMinimal = true) }

        assertEquals(twoPow64, Cbor.decodeFull(leadingZeroBignum, CborDecoderConfig.STRICT).toBigInteger())
        assertEquals(BigInteger.valueOf(5), Cbor.decodeFull(smallValueBignum, CborDecoderConfig.STRICT).toBigInteger())
        assertEquals(BigInteger.ZERO, Cbor.decodeFull(emptyZeroBignum, CborDecoderConfig.STRICT).toBigInteger())
        assertEquals(twoPow64, Cbor.decodeFull(chunkedBignum, CborDecoderConfig.STRICT).toBigInteger())

        for (preferredCfg in listOf(
            CborDecoderConfig.CORE_DETERMINISTIC,
            CborDecoderConfig.LENGTH_FIRST_CANONICAL,
            CborDecoderConfig(requirePreferredSerialization = true),
        )) {
            for (nonMinimal in listOf(leadingZeroBignum, smallValueBignum, emptyZeroBignum, chunkedBignum)) {
                assertFailsWith<CborException> { Cbor.decodeFull(nonMinimal, preferredCfg) }
            }
        }

        // Deterministic encoder collapses small Tag 2/Tag 3 bignums to basic integers and strips leading zeros on >64-bit bignums
        assertEquals("05", Cbor.CORE_DETERMINISTIC.encodeToByteArray(looseSmall).toHexString())
        assertEquals("00", Cbor.CORE_DETERMINISTIC.encodeToByteArray(Cbor.DEFAULT.decodeFull(emptyZeroBignum)).toHexString())
        assertEquals(
            "c249010000000000000000",
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(Cbor.DEFAULT.decodeFull(leadingZeroBignum)).toHexString(),
        )

        // Tag 2 or Tag 3 enclosing any tag or non-byte-string item is invalid CBOR per RFC 8949 section 5.2
        assertFailsWith<CborException> {
            Cbor.decodeFull("c200".hexToByteArray(), CborDecoderConfig.STRICT)
        }
        for (invalidNestedHex in listOf(
            "c2d9d9f700", // 2(55799(0))
            "c2c060", // 2(0(""))
            "c3c249010000000000000000", // 3(2(2^64))
            "c2c24105", // 2(2(h'05'))
        )) {
            val badBytes = invalidNestedHex.hexToByteArray()
            for (cfg in listOf(
                CborDecoderConfig.STRICT,
                CborDecoderConfig.CORE_DETERMINISTIC,
                CborDecoderConfig.LENGTH_FIRST_CANONICAL,
                CborDecoderConfig(requirePreferredSerialization = true),
            )) {
                assertFailsWith<CborException>("Expected decodeFull($invalidNestedHex) to fail for $cfg") {
                    Cbor.decodeFull(badBytes, cfg)
                }
                assertFailsWith<CborException>("Expected CborParser($invalidNestedHex) to fail for $cfg") {
                    CborParser.fromBytes(badBytes, cfg).use { parser ->
                        while (parser.nextTokenBlocking() != null) {
                            // drain tokens
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `Core Deterministic vs Length-First Canonical map ordering matches RFC 8949 sections 4_2_1 and 4_2_3`() {
        val entries: List<CborDataItem> =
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

        val rawMap = LinkedHashMap<CborDataItem, CborDataItem>()
        for ((idx, key) in entries.withIndex()) {
            rawMap[key] = CborInteger(idx.toLong())
        }
        val mapItem = CborMap(rawMap)

        val coreBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(mapItem)
        val coreDecoded = Cbor.CORE_DETERMINISTIC.decodeFull(coreBytes) as CborMap
        assertEquals(
            listOf(
                CborInteger(10),
                CborInteger(100),
                CborInteger(-1),
                CborTextString("z"),
                CborTextString("aa"),
                CborArray(mutableListOf(CborInteger(100))),
                CborArray(mutableListOf(CborInteger(-1))),
                CborSimpleValue.FALSE,
            ),
            coreDecoded.keys.toList(),
        )

        val lengthFirstBytes = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(mapItem)
        val lengthFirstDecoded = Cbor.LENGTH_FIRST_CANONICAL.decodeFull(lengthFirstBytes) as CborMap
        assertEquals(
            listOf(
                CborInteger(10),
                CborInteger(-1),
                CborSimpleValue.FALSE,
                CborInteger(100),
                CborTextString("z"),
                CborArray(mutableListOf(CborInteger(-1))),
                CborTextString("aa"),
                CborArray(mutableListOf(CborInteger(100))),
            ),
            lengthFirstDecoded.keys.toList(),
        )

        // Cross-mode map order validation rejects out-of-order encodings
        assertFailsWith<CborException> {
            Cbor.CORE_DETERMINISTIC.decodeFull(lengthFirstBytes)
        }
        assertFailsWith<CborException> {
            Cbor.LENGTH_FIRST_CANONICAL.decodeFull(coreBytes)
        }

        // CanonicalMap and KTX helpers match both orders
        val coreTree = coreDeterministicMapOf(*entries.map { it to CborInteger(1) }.toTypedArray())
        assertEquals(coreDecoded.keys.toList(), coreTree.keys.toList())
        val lenTree = canonicalMapOf(*entries.map { it to CborInteger(1) }.toTypedArray())
        assertEquals(lengthFirstDecoded.keys.toList(), lenTree.keys.toList())
        val ktxCore =
            cborMap(sortOrder = CanonicalSortOrder.CORE_DETERMINISTIC) {
                for (k in entries) add(k to CborInteger(1))
            }
        assertEquals(coreDecoded.keys.toList(), ktxCore.keys.toList())
    }

    @Test
    fun `CborDecoderConfig enforces duplicate key policies preferred widths indefinite policy and max nesting`() {
        // Map with duplicate semantic key: { 0: "first", 0x18 0x00: "second" }
        val dupMapBytes = "a2006566697273741800667365636f6e64".hexToByteArray()

        assertFailsWith<CborException> {
            Cbor.decodeFull(dupMapBytes, CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT))
        }

        val keepFirst =
            Cbor.decodeFull(
                dupMapBytes,
                CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_FIRST),
            ) as CborMap
        assertEquals("first", (keepFirst[CborInteger(0)] as CborTextString).value)

        val overwriteLast =
            Cbor.decodeFull(
                dupMapBytes,
                CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST),
            ) as CborMap
        assertEquals("second", (overwriteLast[CborInteger(0)] as CborTextString).value)

        // Preferred width enforcement rejects non-minimal integer/length/float
        val strictPreferred = CborDecoderConfig(requirePreferredSerialization = true)
        for (nonPreferredHex in listOf(
            "1800", // 0 in 1 byte
            "190018", // 24 in 2 bytes
            "1a0000ffff", // 65535 in 4 bytes
            "1b00000000ffffffff", // 2^32-1 in 8 bytes
            "3817", // -24 in 1 byte
            "5800", // h'' with 1-byte length
            "fa3fc00000", // 1.5 as float32 instead of float16 f93e00
            "fb3ff8000000000000", // 1.5 as float64 instead of float16 f93e00
            "fb7ff8000000000000", // canonical NaN as float64 instead of float16 f97e00
        )) {
            assertFailsWith<CborException>("Expected preferred-width rejection for $nonPreferredHex") {
                Cbor.decodeFull(nonPreferredHex.hexToByteArray(), strictPreferred)
            }
        }

        // Indefinite-length rejection
        val noIndefinite = CborDecoderConfig(allowIndefiniteLength = false)
        for (indefHex in listOf("5f4100ff", "7f6161ff", "9f01ff", "bf616101ff")) {
            assertFailsWith<CborException>("Expected indefinite rejection for $indefHex") {
                Cbor.decodeFull(indefHex.hexToByteArray(), noIndefinite)
            }
        }

        // Max nesting depth enforcement (applies to both containers and tag chains)
        val depth3Config = CborDecoderConfig(maxNestingDepth = 3)
        assertEquals(
            CborArray(mutableListOf(CborArray(mutableListOf(CborArray(mutableListOf(CborInteger(0))))))),
            Cbor.decodeFull("81818100".hexToByteArray(), depth3Config),
        )
        assertFailsWith<CborException> {
            Cbor.decodeFull("8181818100".hexToByteArray(), depth3Config)
        }
        assertFailsWith<CborException> {
            Cbor.decodeFull("c1c1c1c100".hexToByteArray(), depth3Config)
        }
    }

    @Test
    fun `CanonicalComparator and CoreDeterministicComparator are safe under concurrent multithreaded sorting`() {
        runBlocking<Unit>(Dispatchers.Default) {
            val sampleKeys =
                (0 until 64).map { idx ->
                    when (idx % 6) {
                        0 -> CborInteger(idx.toLong() * 17L - 100L)
                        1 -> CborTextString("key-$idx-" + "x".repeat(idx % 7))
                        2 -> CborArray(mutableListOf(CborInteger(idx.toLong()), CborTextString("v$idx")))
                        3 -> CborBignum.encode(BigInteger.valueOf(idx.toLong() + 10_000L), preferBasicInteger = false)
                        4 -> Cbor.decodeFull("19${(idx + 5000).toString(16).padStart(4, '0')}".hexToByteArray())
                        else -> if (idx == 5) CborFloat(-0.0) else CborFloat(idx * 0.5)
                    }
                }
            val expectedLengthFirst =
                CanonicalMap(CanonicalComparator)
                    .apply { sampleKeys.forEach { put(it, CborInteger(1)) } }
                    .keys
                    .toList()
            val expectedCore =
                CanonicalMap(CoreDeterministicComparator)
                    .apply { sampleKeys.forEach { put(it, CborInteger(1)) } }
                    .keys
                    .toList()

            val jobs =
                (0 until 24).map { worker ->
                    async {
                        repeat(25) { round ->
                            val shuffled = sampleKeys.shuffled(java.util.Random((worker * 1000 + round).toLong()))
                            val m1 = CanonicalMap(CanonicalComparator)
                            val m2 = CanonicalMap(CoreDeterministicComparator)
                            for (k in shuffled) {
                                m1[k] = CborInteger(1)
                                m2[k] = CborInteger(1)
                            }
                            assertEquals(expectedLengthFirst, m1.keys.toList())
                            assertEquals(expectedCore, m2.keys.toList())
                            assertEquals(0, CanonicalComparator.compare(CborFloat(-0.0), CborFloat(0.0)))
                            assertEquals(0, CoreDeterministicComparator.compare(CborFloat(-0.0), CborFloat(0.0)))
                        }
                    }
                }
            jobs.awaitAll()
        }
    }

    @Test
    fun `normalizing encoders CborBignum and CborMap reject nested and non-byte-string bignum tags while preserving Tag 55799`(): Unit =
        runBlocking {
            val twoPow64 = BigInteger.ONE.shiftLeft(64)

            // Invalid decoded/constructed bignum items: 2(2(h'05')), 3(2(2^64)), 3(5), and 2(0(h''))
            val nestedSmall = Cbor.DEFAULT.decodeFull("c2c24105".hexToByteArray())
            val nestedOppositeSign = Cbor.DEFAULT.decodeFull("c3c249010000000000000000".hexToByteArray())
            val bignumTaggedInt = Cbor.DEFAULT.decodeFull("c305".hexToByteArray())
            val bignumEnclosingOtherTag = Cbor.DEFAULT.decodeFull("c2c040".hexToByteArray())

            for (badItem in listOf(nestedSmall, nestedOppositeSign, bignumTaggedInt, bignumEnclosingOtherTag)) {
                for (codec in listOf(
                    Cbor.CORE_DETERMINISTIC,
                    Cbor.LENGTH_FIRST_CANONICAL,
                    Cbor(encoderConfig = CborEncoderConfig(normalizeBignums = true)),
                )) {
                    assertFailsWith<CborException> { codec.encodeToByteArray(badItem) }
                    assertFailsWith<CborException> { codec.encode(badItem, LongByteBuffer.allocate(64)) }
                    assertFailsWith<CborException> { codec.encodeToByteArray(CborArray(mutableListOf(badItem))) }
                    assertFailsWith<CborException> {
                        codec.encodeToByteArray(CborMap.fromEntries(listOf(badItem to CborInteger(1), CborTextString("z") to CborInteger(2))))
                    }
                }
                assertFailsWith<CborException> {
                    val m = CanonicalMap(CoreDeterministicComparator)
                    m[badItem] = CborInteger(1)
                }
                assertFailsWith<CborException> {
                    val out = java.io.ByteArrayOutputStream()
                    CborGenerator(out, CborEncoderConfig.CORE_DETERMINISTIC).use { gen ->
                        gen.writeDataItemBlocking(badItem)
                    }
                }
                assertFailsWith<CborException> {
                    val pipe = CborBytePipe(64)
                    CborGenerator(pipe, CborEncoderConfig.CORE_DETERMINISTIC, closePipeOnClose = true).use { gen ->
                        gen.writeDataItem(badItem)
                    }
                }
            }

            // Normalizing CborGenerator rejects writeTag(2/3) followed by inner tag, tagged item, or non-byte-string and clears pending tag state
            val syncOut = java.io.ByteArrayOutputStream()
            CborGenerator(syncOut, CborEncoderConfig.CORE_DETERMINISTIC).use { gen ->
                gen.writeStartArrayBlocking(2)
                gen.writeTagBlocking(2L)
                assertFailsWith<CborException> { gen.writeTagBlocking(0L) }
                gen.writeTagBlocking(3L)
                assertFailsWith<CborException> {
                    gen.writeDataItemBlocking(CborByteString(LongByteBuffer.wrap(byteArrayOf(5)), tag = CborTag(0uL)))
                }
                gen.writeTagBlocking(2L)
                assertFailsWith<CborException> { gen.writeIntBlocking(5) }
                // Pending tag state was cleared on each rejection, so valid items complete the array cleanly
                gen.writeTagBlocking(55799L)
                gen.writeTagBlocking(2L)
                gen.writeByteStringBlocking(byteArrayOf(5))
                gen.writeIntBlocking(7)
                gen.writeEndArrayBlocking()
            }
            assertEquals("82d9d9f70507", syncOut.toByteArray().toHexString())

            val asyncPipe = CborBytePipe(64)
            CborGenerator(asyncPipe, CborEncoderConfig.CORE_DETERMINISTIC, closePipeOnClose = true).use { gen ->
                gen.writeStartMap(1)
                gen.writeTag(2uL)
                assertFailsWith<CborException> { gen.writeTag(0uL) }
                gen.writeTag(3uL)
                assertFailsWith<CborException> {
                    gen.writeDataItem(CborInteger(5, tag = CborTag(0uL)))
                }
                gen.writeTextString("ok")
                gen.writeInt(1)
                gen.writeEndMap()
            }
            assertEquals("a1626f6b01", asyncPipe.readChunk(64)!!.hex())

            // Model predicates, BigInteger decoders, and CborMap getters reject 3(2(2^64)) and 3(5) without sign flip
            assertFalse(CborBignum.isBignum(nestedOppositeSign))
            assertFalse(CborBignum.isBignum(nestedSmall))
            assertFalse(CborBignum.isBignum(bignumTaggedInt))

            for (ignoreOuter in listOf(false, true)) {
                assertFailsWith<CborException> { CborBignum.decode(nestedOppositeSign, ignoreOuterTags = ignoreOuter) }
                assertFailsWith<CborException> { CborBignum.decode(bignumTaggedInt, ignoreOuterTags = ignoreOuter) }
                assertNull(CborBignum.decodeOrNull(nestedOppositeSign, ignoreOuterTags = ignoreOuter))
                assertNull(CborBignum.decodeOrNull(bignumTaggedInt, ignoreOuterTags = ignoreOuter))
            }

            // Valid non-bignum outer tags such as Tag 55799 remain accepted
            val selfDescribedBignum = Cbor.DEFAULT.decodeFull("d9d9f7c249010000000000000000".hexToByteArray())
            val selfDescribedInt = Cbor.DEFAULT.decodeFull("d9d9f705".hexToByteArray())
            assertTrue(CborBignum.isBignum(selfDescribedBignum))
            assertEquals(twoPow64, CborBignum.decode(selfDescribedBignum, ignoreOuterTags = true))
            assertEquals(twoPow64, CborBignum.decodeOrNull(selfDescribedBignum, ignoreOuterTags = true))
            assertEquals(BigInteger.valueOf(5), CborBignum.decode(selfDescribedInt, ignoreOuterTags = true))
            assertEquals(BigInteger.valueOf(5), CborBignum.decodeOrNull(selfDescribedInt, ignoreOuterTags = true))

            val map =
                CborMap.fromEntries(
                    listOf(
                        CborTextString("nestedBignum") to nestedOppositeSign,
                        CborTextString("taggedInt") to bignumTaggedInt,
                        CborTextString("selfDescribedBignum") to selfDescribedBignum,
                        CborTextString("selfDescribedInt") to selfDescribedInt,
                    ),
                )
            assertFailsWith<CborException> { map.getBigInteger("nestedBignum") }
            assertFailsWith<CborException> { map.getBigInteger("taggedInt") }
            assertNull(map.getBigIntegerOrNull("nestedBignum"))
            assertNull(map.getBigIntegerOrNull("taggedInt"))
            assertEquals(twoPow64, map.getBigInteger("selfDescribedBignum"))
            assertEquals(twoPow64, map.getBigIntegerOrNull("selfDescribedBignum"))
            assertEquals(BigInteger.valueOf(5), map.getBigInteger("selfDescribedInt"))
            assertEquals(BigInteger.valueOf(5), map.getBigIntegerOrNull("selfDescribedInt"))

            // CborChannel.read / readFull enforce Tag 2/3 validity on both wire and pre-supplied outer tags
            suspend fun channelOf(
                hex: String,
                decoderConfig: CborDecoderConfig,
            ): CborChannel =
                CborChannel(decoderConfig = decoderConfig).apply {
                    write(ByteBuffer.wrap(hex.hexToByteArray()))
                    close()
                }

            assertFailsWith<CborException> {
                channelOf("c2c060", CborDecoderConfig.STRICT).read()
            }
            assertFailsWith<CborException> {
                channelOf("c060", CborDecoderConfig.STRICT).read(CborTag(2uL))
            }
            assertEquals(
                BigInteger.valueOf(5),
                CborBignum.decode(channelOf("4105", CborDecoderConfig.STRICT).read(CborTag(2uL))),
            )
            assertFailsWith<CborException> {
                channelOf("4105", CborDecoderConfig.CORE_DETERMINISTIC).readFull(CborTag(2uL))
            }
        }
}
