package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.lang.foreign.MemorySegment
import java.math.BigInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CborDiagnosticTest {
    private fun decode(
        hex: String,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): CborDataItem = Cbor.decodeFull(hex.hexToByteArray(), config)

    @Test
    fun `scalars and containers render RFC 8949 diagnostic notation with and without encoding indicators`() {
        val vectors =
            listOf(
                // Preferred vs non-preferred unsigned and negative integers
                Triple("00", "0", "0"),
                Triple("1800", "0_0", "0"),
                Triple("190001", "1_1", "1"),
                Triple("1a00000018", "24_2", "24"),
                Triple("1b00000000001d15b9", "1906105_3", "1906105"),
                Triple("1818", "24", "24"),
                Triple("1bffffffffffffffff", "18446744073709551615", "18446744073709551615"),
                Triple("20", "-1", "-1"),
                Triple("3800", "-1_0", "-1"),
                Triple("3817", "-24_0", "-24"),
                Triple("3818", "-25", "-25"),
                Triple("390018", "-25_1", "-25"),
                Triple("3a00000100", "-257_2", "-257"),
                Triple("3b00000000ffffffff", "-4294967296_3", "-4294967296"),
                Triple("3bffffffffffffffff", "-18446744073709551616", "-18446744073709551616"),
                // Definite and indefinite byte strings (including zero-chunk ''_)
                Triple("40", "h''", "h''"),
                Triple("5800", "h''_0", "h''"),
                Triple("580161", "h'61'_0", "h'61'"),
                Triple("5900020102", "h'0102'_1", "h'0102'"),
                Triple("5a00000001aa", "h'aa'_2", "h'aa'"),
                Triple("5b0000000000000001bb", "h'bb'_3", "h'bb'"),
                Triple("5fff", "''_", "''_"),
                Triple("5f40ff", "(_ h'')", "(_ h'')"),
                Triple("5f580101420203ff", "(_ h'01'_0, h'0203')", "(_ h'01', h'0203')"),
                // Definite and indefinite text strings (including zero-chunk ""_ and escapes)
                Triple("60", "\"\"", "\"\""),
                Triple("7800", "\"\"_0", "\"\""),
                Triple("780161", "\"a\"_0", "\"a\""),
                Triple("79000161", "\"a\"_1", "\"a\""),
                Triple("7a0000000161", "\"a\"_2", "\"a\""),
                Triple("7b000000000000000161", "\"a\"_3", "\"a\""),
                Triple("7fff", "\"\"_", "\"\"_"),
                Triple("7f60ff", "(_ \"\")", "(_ \"\")"),
                Triple("7f78057374726561646d696e67ff", "(_ \"strea\"_0, \"ming\")", "(_ \"strea\", \"ming\")"),
                // Tags (preferred and non-preferred, single and chained)
                Triple("c100", "1(0)", "1(0)"),
                Triple("d8011800", "1_0(0_0)", "1(0)"),
                Triple("d90001d80200", "1_1(2_0(0))", "1(2(0))"),
                Triple("da0000000100", "1_2(0)", "1(0)"),
                Triple("db00000000001d15b91a001d15b9", "1906105_3(1906105)", "1906105(1906105)"),
                // Definite and indefinite arrays
                Triple("80", "[]", "[]"),
                Triple("9800", "[_0 ]", "[]"),
                Triple("98020102", "[_0 1, 2]", "[1, 2]"),
                Triple("99000100", "[_1 0]", "[0]"),
                Triple("9a0000000100", "[_2 0]", "[0]"),
                Triple("9fff", "[_ ]", "[_ ]"),
                Triple("9f018202039f0405ffff", "[_ 1, [2, 3], [_ 4, 5]]", "[_ 1, [2, 3], [_ 4, 5]]"),
                // Definite and indefinite maps
                Triple("a0", "{}", "{}"),
                Triple("b800", "{_0 }", "{}"),
                Triple("b801616101", "{_0 \"a\": 1}", "{\"a\": 1}"),
                Triple("b900010102", "{_1 1: 2}", "{1: 2}"),
                Triple("ba000000010102", "{_2 1: 2}", "{1: 2}"),
                Triple("bfff", "{_ }", "{_ }"),
                Triple("bf61610161629f0203ffff", "{_ \"a\": 1, \"b\": [_ 2, 3]}", "{_ \"a\": 1, \"b\": [_ 2, 3]}"),
                // Simple values
                Triple("e0", "simple(0)", "simple(0)"),
                Triple("f3", "simple(19)", "simple(19)"),
                Triple("f4", "false", "false"),
                Triple("f5", "true", "true"),
                Triple("f6", "null", "null"),
                Triple("f7", "undefined", "undefined"),
                Triple("f820", "simple(32)", "simple(32)"),
                Triple("f8ff", "simple(255)", "simple(255)"),
                // Floats (_1, _2, _3 across 0.0, -0.0, finite, Infinity, -Infinity, NaN)
                Triple("f90000", "0.0_1", "0.0"),
                Triple("f98000", "-0.0_1", "-0.0"),
                Triple("fa80000000", "-0.0_2", "-0.0"),
                Triple("fb8000000000000000", "-0.0_3", "-0.0"),
                Triple("f93e00", "1.5_1", "1.5"),
                Triple("fa47c35000", "100000.0_2", "100000.0"),
                Triple("fb3ff199999999999a", "1.1_3", "1.1"),
                Triple("f97c00", "Infinity_1", "Infinity"),
                Triple("fa7f800000", "Infinity_2", "Infinity"),
                Triple("fb7ff0000000000000", "Infinity_3", "Infinity"),
                Triple("f9fc00", "-Infinity_1", "-Infinity"),
                Triple("faff800000", "-Infinity_2", "-Infinity"),
                Triple("fbfff0000000000000", "-Infinity_3", "-Infinity"),
                Triple("f97e00", "NaN_1", "NaN"),
                Triple("fa7fc00000", "NaN_2", "NaN"),
                Triple("fb7ff8000000000000", "NaN_3", "NaN"),
                Triple("d904d2f97e00", "1234(NaN_1)", "1234(NaN)"),
            )

        for ((hex, withIndicators, withoutIndicators) in vectors) {
            val item = decode(hex)
            assertEquals(withIndicators, item.toString(), "toString mismatch for $hex")
            assertEquals(withIndicators, item.toDiagnosticString(), "toDiagnosticString() mismatch for $hex")
            assertEquals(
                withoutIndicators,
                item.toDiagnosticString(includeEncodingIndicators = false),
                "toDiagnosticString(false) mismatch for $hex",
            )

            // Round-trip with encoding indicators -> byte-for-byte wire equivalence
            val parsedWith = CborDiagnosticNotation.parse(withIndicators)
            assertEquals(hex, Cbor.encodeToByteArray(parsedWith).toHexString(), "Wire round-trip mismatch for $withIndicators")
            assertEquals(hex, CborDiagnosticNotation.parseToByteArray(withIndicators).toHexString(), "parseToByteArray mismatch for $withIndicators")
            assertEquals(withIndicators, parsedWith.toString(), "Parsed toString() mismatch for $withIndicators")
            assertEquals(item, parsedWith, "Semantic item mismatch for $withIndicators")

            // Round-trip without encoding indicators -> semantic equivalence and indicator-free formatting
            val parsedWithout = CborDiagnosticNotation.parse(withoutIndicators)
            assertEquals(
                withoutIndicators,
                parsedWithout.toDiagnosticString(includeEncodingIndicators = false),
                "Indicator-free round-trip mismatch for $withoutIndicators",
            )
            if (item is CborFloat && item.doubleValue.isNaN()) {
                assertTrue(parsedWithout is CborFloat && parsedWithout.doubleValue.isNaN())
            } else {
                assertEquals(item, parsedWithout, "Semantic mismatch for $withoutIndicators (from $hex)")
            }
        }
    }

    @Test
    fun `string control characters standalone tags break and flow-backed strings format cleanly`() {
        val controls = CborTextString("\"\\\b\u000c\n\r\t\u0001")
        assertEquals("\"\\\"\\\\\\b\\f\\n\\r\\t\\u0001\"", controls.toString())

        val singleFloat = CborFloat(2.5f, tag = CborTag(1uL))
        assertEquals("1(2.5_2)", singleFloat.toString())
        assertEquals("1(2.5)", singleFloat.toDiagnosticString(includeEncodingIndicators = false))

        val standaloneTag = CborTag(2uL, CborTag(1uL))
        assertEquals("1(2())", standaloneTag.toString())
        val nonPreferredTag = CborTag(cbor = MemorySegment.ofArray("d802".hexToByteArray()))
        assertEquals("2_0()", nonPreferredTag.toString())
        assertEquals("2()", nonPreferredTag.toDiagnosticString(includeEncodingIndicators = false))

        assertEquals("simple(24)", CborSimpleValue.RESERVED.toString())

        val flowEmptyBytes = CborByteString(chunked = true)
        assertEquals("''_", flowEmptyBytes.toString())
        val flowBytes =
            CborByteString(
                chunked = true,
                chunkWriterFlow =
                    flowOf(
                        CborByteString(LongByteBuffer.wrap(byteArrayOf(0x0a))),
                        CborByteString(LongByteBuffer.wrap(byteArrayOf(0x0b, 0x0c))),
                    ),
            )
        assertEquals("(_ h'0a', h'0b0c')", flowBytes.toString())
        runBlocking {
            assertEquals("5f410a420b0cff", flowBytes.encodeCbor(LongByteBuffer.allocate(32)).hex())
            val pipe = CborBytePipe(64)
            CborGenerator(pipe, closePipeOnClose = true).use { gen ->
                gen.writeDataItem(flowBytes)
                gen.flush()
            }
            assertEquals("5f410a420b0cff", pipe.readChunk(64)!!.hex())
        }

        val flowEmptyText = CborTextString(chunked = true)
        assertEquals("\"\"_", flowEmptyText.toString())
        val flowText =
            CborTextString(
                chunked = true,
                chunkWriterFlow = flowOf(CborTextString("ab"), CborTextString("cd")),
            )
        assertEquals("(_ \"ab\", \"cd\")", flowText.toString())
        runBlocking {
            assertEquals("7f626162626364ff", flowText.encodeCbor(LongByteBuffer.allocate(32)).hex())
            val pipe = CborBytePipe(64)
            CborGenerator(pipe, closePipeOnClose = true).use { gen ->
                gen.writeDataItem(flowText)
                gen.flush()
            }
            assertEquals("7f626162626364ff", pipe.readChunk(64)!!.hex())
        }

        // Stream-parsed items via CborParser preserve encoding indicators in toString() / toDiagnosticString()
        runBlocking {
            val streamedHex = "98031800f98000d8015801aa"
            val parser = CborParser.fromBytes(streamedHex.hexToByteArray())
            val parsed = parser.readDataItem()
            assertEquals("[_0 0_0, -0.0_1, 1_0(h'aa'_0)]", parsed.toString())
            assertEquals("[0, -0.0, 1(h'aa')]", parsed.toDiagnosticString(includeEncodingIndicators = false))
        }
    }

    @Test
    fun `20000-deep nested arrays maps and tag chains format iteratively without overflowing call stack`() {
        val depth = 20_000
        val unbounded = CborDecoderConfig(streamConstraints = CborStreamConstraints.UNBOUNDED)

        assertFailsWith<CborException> { decode("81".repeat(depth) + "00") }
        val deepArray = decode("81".repeat(depth) + "00", unbounded)
        assertEquals("[".repeat(depth) + "0" + "]".repeat(depth), deepArray.toString())

        assertFailsWith<CborException> { decode("c1".repeat(depth) + "00") }
        val deepTags = decode("c1".repeat(depth) + "00", unbounded)
        assertEquals("1(".repeat(depth) + "0" + ")".repeat(depth), deepTags.toString())

        var deepMapValue: CborDataItem = CborInteger(0)
        repeat(depth) {
            deepMapValue = CborMap(mutableMapOf(CborInteger(1) to deepMapValue))
        }
        assertEquals("{1: ".repeat(depth) + "0" + "}".repeat(depth), deepMapValue.toString())

        val deepArrayKey = decode("a1" + "81".repeat(depth) + "00" + "01", unbounded)
        assertEquals("{" + "[".repeat(depth) + "0" + "]".repeat(depth) + ": 1}", deepArrayKey.toString())
    }

    @Test
    fun `cyclic containers terminate with ellipsis while shared non-cyclic subtrees render in full`() {
        val sharedLeaf = CborArray(mutableListOf(CborInteger(7)))
        val dag = CborArray(mutableListOf(sharedLeaf, sharedLeaf))
        assertEquals("[[7], [7]]", dag.toString())

        val selfArray = CborArray()
        selfArray.add(CborInteger(1))
        selfArray.add(selfArray)
        assertEquals("[1, [...]]", selfArray.toString())

        val selfMap = CborMap()
        selfMap[CborTextString("self")] = selfMap
        assertEquals("{\"self\": {...}}", selfMap.toString())

        val mutualArray = CborArray(tag = CborTag(9uL))
        val mutualMap = CborMap()
        mutualMap[CborInteger(0)] = mutualArray
        mutualArray.add(mutualMap)
        assertEquals("9([{0: 9([...])}])", mutualArray.toString())
    }

    @Test
    fun `all 81 RFC 8949 Appendix A diagnostic vectors parse and canonicalize identically`() {
        assertEquals(81, Rfc8949TestVectors.APPENDIX_A.size)
        for (vector in Rfc8949TestVectors.APPENDIX_A) {
            val wireDecoded = decode(vector.hex)
            assertEquals(
                vector.diagnostic,
                wireDecoded.toDiagnosticNotation(encodingIndicators = false),
                "Wire toDiagnosticNotation(encodingIndicators = false) mismatch for ${vector.hex}",
            )
            val withIndicators = wireDecoded.toDiagnosticNotation()
            assertEquals(
                vector.hex,
                CborDiagnosticNotation.parseToByteArray(withIndicators).toHexString(),
                "Default toDiagnosticNotation() wire mismatch for ${vector.hex} ($withIndicators)",
            )

            val parsed = CborDiagnosticNotation.parse(vector.diagnostic)
            assertEquals(
                vector.deterministicHex,
                Cbor.CORE_DETERMINISTIC.encodeToByteArray(parsed).toHexString(),
                "CORE_DETERMINISTIC hex mismatch for diagnostic: ${vector.diagnostic}",
            )
            assertEquals(
                vector.diagnostic,
                parsed.toDiagnosticNotation(encodingIndicators = false),
                "toDiagnosticNotation(encodingIndicators = false) round-trip mismatch for diagnostic: ${vector.diagnostic}",
            )
            assertEquals(
                vector.deterministicHex,
                CborDiagnosticNotation.parseToByteArray(vector.diagnostic, CborEncoderConfig.CORE_DETERMINISTIC).toHexString(),
            )
        }
    }

    @Test
    fun `RFC 8949 Section 8 simple value diagnostic notation maps simple 20 through 23 and rejects reserved values`() {
        for (v in 0..19) {
            val expectedHex = (0xe0 + v).toByte().toHexString()
            val parsed = CborDiagnosticNotation.parse("simple($v)")
            assertEquals(CborSimpleValue.ofUnsigned(v), parsed)
            assertEquals("simple($v)", parsed.toDiagnosticNotation())
            assertEquals(expectedHex, Cbor.encodeToByteArray(parsed).toHexString())
        }

        // RFC 8949 §8: simple(20)..simple(23) denote false, true, null, undefined
        val namedSimpleVectors =
            listOf(
                Triple(20, CborSimpleValue.FALSE, "false" to "f4"),
                Triple(21, CborSimpleValue.TRUE, "true" to "f5"),
                Triple(22, CborSimpleValue.NULL, "null" to "f6"),
                Triple(23, CborSimpleValue.UNDEFINED, "undefined" to "f7"),
            )
        for ((code, expectedItem, nameAndHex) in namedSimpleVectors) {
            val (canonicalDiag, expectedHex) = nameAndHex
            val parsed = CborDiagnosticNotation.parse("simple($code)")
            assertEquals(expectedItem, parsed)
            assertEquals(canonicalDiag, parsed.toDiagnosticNotation())
            assertEquals(canonicalDiag, parsed.toDiagnosticNotation(encodingIndicators = true))
            assertEquals(expectedHex, Cbor.encodeToByteArray(parsed).toHexString())
            assertEquals(expectedHex, CborDiagnosticNotation.parseToByteArray("simple( / comment / $code )").toHexString())

            val tagged = CborDiagnosticNotation.parse("1234(simple($code))")
            assertEquals("1234($canonicalDiag)", tagged.toDiagnosticNotation())
            assertEquals("d904d2$expectedHex", Cbor.encodeToByteArray(tagged).toHexString())
        }

        for (v in 32..255) {
            val expectedHex = "f8" + v.toByte().toHexString()
            val parsed = CborDiagnosticNotation.parse("simple($v)")
            assertEquals(CborSimpleValue.ofUnsigned(v), parsed)
            assertEquals("simple($v)", parsed.toDiagnosticNotation())
            assertEquals(expectedHex, Cbor.encodeToByteArray(parsed).toHexString())
        }

        for (reserved in 24..31) {
            assertFailsWith<CborException>("Expected reserved simple($reserved) to fail") {
                CborDiagnosticNotation.parse("simple($reserved)")
            }
        }
        for (badSimple in listOf("simple(-1)", "simple(01)", "simple(256)", "simple(16)_0", "simple(20)_0")) {
            assertFailsWith<CborException>("Expected invalid '$badSimple' to fail") {
                CborDiagnosticNotation.parse(badSimple)
            }
        }
    }

    @Test
    fun `EDN comments single-quoted strings base64 radices bignums hex floats and embedded CBOR parse accurately`() {
        // Inline / ... / and end-of-line # comments across root, arrays, maps, tags, h'...', and b64'...'
        val commented =
            """
            # leading header comment
            / outer comment / 55799( # tag comment
                { / map start /
                    "hex": h'dead / inner hex comment / beef # hex eol comment
                        0102',
                    "b64": b64'AQID # inner b64 eol comment
                        BA==',
                    "b64Slashes": b64'////',
                    "b32": b32'CI2F / inner b32 comment / M6A',
                    "h32": h32'28p1 # inner h32 comment
                        a5u0',
                    "arr": [1 / c1 /, 2 # c2
                        , 3]
                }
            ) / trailing comment /
            # final eol comment
            """.trimIndent()
        val parsedCommented = CborDiagnosticNotation.parse(commented)
        assertTrue(parsedCommented.hasOutermostTag(CborTag.SELF_DESCRIBED_CBOR))
        val innerMap = parsedCommented.untag() as CborMap
        assertContentEquals("deadbeef0102".hexToByteArray(), (innerMap[CborTextString("hex")] as CborByteString).toByteArray())
        assertContentEquals(byteArrayOf(1, 2, 3, 4), (innerMap[CborTextString("b64")] as CborByteString).toByteArray())
        assertContentEquals("ffffff".hexToByteArray(), (innerMap[CborTextString("b64Slashes")] as CborByteString).toByteArray())
        assertContentEquals("12345678".hexToByteArray(), (innerMap[CborTextString("b32")] as CborByteString).toByteArray())
        assertContentEquals("12321517c0".hexToByteArray(), (innerMap[CborTextString("h32")] as CborByteString).toByteArray())
        assertEquals(CborArray(mutableListOf(CborInteger(1), CborInteger(2), CborInteger(3))), innerMap[CborTextString("arr")])

        // Single-quoted UTF-8 byte strings, escapes, surrogate pairs, width indicators, and ''_
        assertEquals(CborByteString("hello".encodeToByteArray()), CborDiagnosticNotation.parse("'hello'"))
        val escapedBytes = CborDiagnosticNotation.parse("'\\'\\\\\\/\\b\\f\\n\\r\\t\\u0041\\ud83d\\ude00\"'") as CborByteString
        assertContentEquals("'\\/\b\u000c\n\r\tA\ud83d\ude00\"".encodeToByteArray(), escapedBytes.toByteArray())
        assertEquals("580568656c6c6f", CborDiagnosticNotation.parseToByteArray("'hello'_0").toHexString())
        assertEquals("5fff", CborDiagnosticNotation.parseToByteArray("''_").toHexString())

        // Base64 and Base64url byte strings (slashes as sextet 63, # comments, padded, unpadded, empty, width indicator)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), (CborDiagnosticNotation.parse("b64'AQIDBA=='") as CborByteString).toByteArray())
        assertContentEquals(byteArrayOf(1, 2, 3, 4), (CborDiagnosticNotation.parse("b64'AQIDBA'") as CborByteString).toByteArray())
        assertContentEquals("fbff".hexToByteArray(), (CborDiagnosticNotation.parse("b64'-_8'") as CborByteString).toByteArray())
        assertContentEquals(byteArrayOf(), (CborDiagnosticNotation.parse("b64''") as CborByteString).toByteArray())
        assertEquals("580101", CborDiagnosticNotation.parseToByteArray("b64'AQ=='_0").toHexString())
        assertEquals("43ffffff", CborDiagnosticNotation.parseToByteArray("b64'/ / / /'").toHexString())
        assertEquals("43ffffff", CborDiagnosticNotation.parseToByteArray("b64'// //'").toHexString())
        assertEquals("47010fdc9a7b7f04", CborDiagnosticNotation.parseToByteArray("b64'AQ/cmnt/BA=='").toHexString())
        assertEquals("4401020304", CborDiagnosticNotation.parseToByteArray("b64'AQID # c\n BA=='").toHexString())
        assertFailsWith<CborException> { CborDiagnosticNotation.parse("b64'+_=='") }

        // Base32 (b32'...') and Extended Hex Base32 (h32'...') byte strings
        assertEquals("4412345678", CborDiagnosticNotation.parseToByteArray("b32'CI2FM6A'").toHexString())
        assertEquals("4412345678", CborDiagnosticNotation.parseToByteArray("b32'ci2fm6a='").toHexString())
        assertEquals("4512321517c0", CborDiagnosticNotation.parseToByteArray("h32'28p1a5u0'").toHexString())
        assertEquals("46666f6f626172", CborDiagnosticNotation.parseToByteArray("b32'MZXW6YTBOI======'").toHexString())
        assertEquals("46666f6f626172", CborDiagnosticNotation.parseToByteArray("h32'CPNMUOJ1E8======'").toHexString())
        assertEquals("40", CborDiagnosticNotation.parseToByteArray("b32''").toHexString())
        assertEquals("580166", CborDiagnosticNotation.parseToByteArray("h32'CO'_0").toHexString())

        // Parenthesized and whitespace-adjacent definite string concatenation (RFC 8610 Appendix G.4)
        assertEquals(CborTextString("helloworld"), CborDiagnosticNotation.parse("(\"hello\" \"world\")"))
        assertEquals(CborTextString("hello world!"), CborDiagnosticNotation.parse("\"hello \" (\"world\" \"!\")"))
        assertEquals("780a68656c6c6f776f726c64", CborDiagnosticNotation.parseToByteArray("(\"hello\" \"world\")_0").toHexString())
        assertEquals(
            CborByteString("hello!".encodeToByteArray()),
            CborDiagnosticNotation.parse("('hel' / c / h'6c6f' b64'IQ==')"),
        )
        assertEquals(
            CborTextString("http://example.com/foo", tag = CborTag(32uL)),
            CborDiagnosticNotation.parse("32(\"http://example.com/\" \"foo\")"),
        )

        // Spaceless non-alphanumeric delimiters after container indicators (RFC 8949 Section 8.1)
        assertEquals("9f6161ff", CborDiagnosticNotation.parseToByteArray("[_\"a\"]").toHexString())
        assertEquals("7f6161ff", CborDiagnosticNotation.parseToByteArray("(_\"a\")").toHexString())
        assertEquals("bf616101ff", CborDiagnosticNotation.parseToByteArray("{_\"a\": 1}").toHexString())
        assertEquals("98016161", CborDiagnosticNotation.parseToByteArray("[_0\"a\"]").toHexString())
        assertEquals("b801616101", CborDiagnosticNotation.parseToByteArray("{_0\"a\": 1}").toHexString())

        // Hex, octal, and binary integers + width indicators + >64-bit bignums + non-minimal bignum round-trips
        assertEquals(CborInteger(255), CborDiagnosticNotation.parse("0xff"))
        assertEquals(CborInteger(-16), CborDiagnosticNotation.parse("-0x10"))
        assertEquals("1b00000000deadbeef", CborDiagnosticNotation.parseToByteArray("0xdeadbeef_3").toHexString())
        assertEquals(CborInteger(63), CborDiagnosticNotation.parse("0o77"))
        assertEquals(CborInteger(-8), CborDiagnosticNotation.parse("-0o10"))
        assertEquals(CborInteger(10), CborDiagnosticNotation.parse("0b1010"))
        assertEquals(CborInteger(-3), CborDiagnosticNotation.parse("-0b11"))

        val unsignedBignum = CborDiagnosticNotation.parse("18446744073709551616")
        assertEquals("c249010000000000000000", Cbor.encodeToByteArray(unsignedBignum).toHexString())
        assertEquals(BigInteger("18446744073709551616"), CborBignum.decode(unsignedBignum))
        assertEquals(unsignedBignum, CborDiagnosticNotation.parse("0x10000000000000000"))

        val negativeBignum = CborDiagnosticNotation.parse("-18446744073709551617")
        assertEquals("c349010000000000000000", Cbor.encodeToByteArray(negativeBignum).toHexString())
        assertEquals(BigInteger("-18446744073709551617"), CborBignum.decode(negativeBignum))

        val taggedBignum = CborDiagnosticNotation.parse("55799(18446744073709551616)")
        assertEquals("d9d9f7c249010000000000000000", Cbor.encodeToByteArray(taggedBignum).toHexString())
        assertEquals(listOf(55799L, 2L), CborTags.allTags(taggedBignum))
        assertEquals("55799(18446744073709551616)", taggedBignum.toDiagnosticNotation())
        assertEquals("55799(2(h'010000000000000000'))", taggedBignum.toDiagnosticNotation(interpretBignums = false))

        val nonMinimalBignumHexes =
            listOf(
                "c240" to "2(h'')",
                "c340" to "3(h'')",
                "c24101" to "2(h'01')",
                "d9d9f7c240" to "55799(2(h''))",
                "c24a00010000000000000000" to "2(h'00010000000000000000')",
                "c25f49010000000000000000ff" to "2((_ h'010000000000000000'))",
            )
        for ((hex, expectedDiag) in nonMinimalBignumHexes) {
            val decodedBignum = decode(hex)
            val formatted = CborDiagnosticNotation.format(decodedBignum)
            assertEquals(expectedDiag, formatted, "Non-minimal bignum diagnostic mismatch for $hex")
            val reparsed = CborDiagnosticNotation.parse(formatted)
            assertEquals(hex, Cbor.encodeToByteArray(reparsed).toHexString(), "Non-minimal bignum wire round-trip mismatch for $hex")
        }

        val widthIndicatedBignumHexes =
            listOf(
                "d80249010000000000000000" to "2_0(h'010000000000000000')",
                "c25809010000000000000000" to "2(h'010000000000000000'_0)",
            )
        for ((hex, expectedDiag) in widthIndicatedBignumHexes) {
            val decodedBignum = decode(hex)
            val formatted = CborDiagnosticNotation.format(decodedBignum, encodingIndicators = true)
            assertEquals(expectedDiag, formatted, "Width-indicated bignum diagnostic mismatch for $hex")
            val reparsed = CborDiagnosticNotation.parse(formatted)
            assertEquals(hex, Cbor.encodeToByteArray(reparsed).toHexString(), "Width-indicated bignum wire round-trip mismatch for $hex")
        }

        val nestedBignumTags = decode("c3c249010000000000000000")
        assertEquals("3(2(h'010000000000000000'))", nestedBignumTags.toDiagnosticNotation())
        val bignumTaggedInteger = decode("c305")
        assertEquals("3(5)", bignumTaggedInteger.toDiagnosticNotation())

        // Single-step narrow float rounding, finite overflow rejection, hex floats, and explicit infinities
        assertEquals("f93e00", CborDiagnosticNotation.parseToByteArray("0x1.8p0").toHexString())
        assertEquals("f9b400", CborDiagnosticNotation.parseToByteArray("-0x1.0p-2").toHexString())
        assertEquals("fb3ff8000000000000", CborDiagnosticNotation.parseToByteArray("0x1.8p0_3").toHexString())
        assertEquals("f93c01", CborDiagnosticNotation.parseToByteArray("1.00146484374999997_1").toHexString())
        assertEquals("f9bc01", CborDiagnosticNotation.parseToByteArray("-1.00146484374999997_1").toHexString())
        assertEquals("f93c02", CborDiagnosticNotation.parseToByteArray("1.00146484375_1").toHexString())
        assertEquals("f93c01", CborDiagnosticNotation.parseToByteArray("1.00048828125000001_1").toHexString())
        assertEquals("f97bff", CborDiagnosticNotation.parseToByteArray("65519.99999999999999_1").toHexString())
        assertEquals("f93c01", CborDiagnosticNotation.parseToByteArray("0x1.005ffffffffff8p0_1").toHexString())
        assertEquals("f97c00", CborDiagnosticNotation.parseToByteArray("+Infinity").toHexString())
        assertEquals("f97c00", CborDiagnosticNotation.parseToByteArray("Infinity_1").toHexString())
        assertEquals("fa7f800000", CborDiagnosticNotation.parseToByteArray("+Infinity_2").toHexString())
        assertEquals("fa7f800000", CborDiagnosticNotation.parseToByteArray("Infinity_2").toHexString())
        assertFailsWith<CborException> { CborDiagnosticNotation.parse("100000.0_1") }
        assertFailsWith<CborException> { CborDiagnosticNotation.parse("65520.0_1") }
        assertFailsWith<CborException> { CborDiagnosticNotation.parse("1e99999999_1") }
        assertFailsWith<CborException> { CborDiagnosticNotation.parse("1e40_2") }

        // Embedded CBOR << ... >>
        assertEquals("40", CborDiagnosticNotation.parseToByteArray("<< >>").toHexString())
        assertEquals("580101", CborDiagnosticNotation.parseToByteArray("<< 1 >>_0").toHexString())
        assertEquals("d818456449455446", CborDiagnosticNotation.parseToByteArray("24(<< \"IETF\" >>)").toHexString())
        val multiEmbedded = CborDiagnosticNotation.parse("<< 1, [2, 3] >>") as CborByteString
        assertEquals("01820203", multiEmbedded.toByteArray().toHexString())
        assertEquals(
            listOf(CborInteger(1), CborArray(mutableListOf(CborInteger(2), CborInteger(3)))),
            Cbor.decodeSequence(multiEmbedded.toByteArray()),
        )
    }

    @Test
    fun `CBOR diagnostic sequences duplicate map key policies and CborCodec entry points work end to end`() {
        assertEquals(emptyList(), CborDiagnosticNotation.parseSequence(""))
        assertEquals(emptyList(), CborDiagnosticNotation.parseSequence("  / only comment /  # eol\n "))
        assertEquals(listOf(CborInteger(42)), CborDiagnosticNotation.parseSequence("42"))
        assertEquals(
            listOf(CborInteger(1), CborTextString("two"), CborArray(mutableListOf(CborSimpleValue.TRUE))),
            CborDiagnosticNotation.parseSequence("1, \"two\", [true]"),
        )
        assertEquals(
            listOf(CborInteger(1), CborTextString("two"), CborMap(mutableMapOf(CborInteger(3) to CborSimpleValue.NULL))),
            CborDiagnosticNotation.parseSequence("1 \"two\"\n{3: null}"),
        )
        assertEquals(
            listOf(CborTextString("Hello world")),
            CborDiagnosticNotation.parseSequence("\"Hello \" \"world\""),
        )
        assertEquals(
            listOf(CborTextString("Hello "), CborTextString("world")),
            CborDiagnosticNotation.parseSequence("\"Hello \", \"world\""),
        )

        // Duplicate map key policies: formatting, width indicators, and Cbor.DEFAULT.encodeToByteArray
        assertFailsWith<CborException> {
            CborDiagnosticNotation.parse("{\"a\": 1, \"a\": 2}", duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT)
        }
        val keepFirst =
            CborDiagnosticNotation.parse(
                "{\"a\": 1, \"a\": 2}",
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_FIRST,
            ) as CborMap
        assertEquals(1, keepFirst.getInt("a"))

        val overwriteLast =
            CborDiagnosticNotation.parse(
                "{\"a\": 1, \"a\": 2}",
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST,
            ) as CborMap
        assertEquals(2, overwriteLast.getInt("a"))

        val keepAllConfig = CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL)
        val decodedDup = decode("a2616101616102", keepAllConfig)
        assertEquals("{\"a\": 1, \"a\": 2}", CborDiagnosticNotation.format(decodedDup))
        assertEquals("{\"a\": 1, \"a\": 2}", CborDiagnosticNotation.format(decodedDup, encodingIndicators = true))

        val dup24Hex = "b818" + (0 until 24).joinToString("") { "6161" + it.toByte().toHexString() }
        val decodedDup24 = decode(dup24Hex, keepAllConfig)
        val expectedDup24Diag = "{" + (0 until 24).joinToString(", ") { "\"a\": $it" } + "}"
        assertEquals(expectedDup24Diag, CborDiagnosticNotation.format(decodedDup24))
        assertEquals(expectedDup24Diag, CborDiagnosticNotation.format(decodedDup24, encodingIndicators = true))
        assertEquals(expectedDup24Diag, decodedDup24.toString())

        val keepAllForms =
            listOf(
                "{\"a\": 1, \"a\": 2}" to "a2616101616102",
                "{_ \"a\": 1, \"a\": 2}" to "bf616101616102ff",
                "55799({\"a\": 1, \"a\": 2})" to "d9d9f7a2616101616102",
                "{_0 \"a\": 1, \"a\": 2}" to "b802616101616102",
            )
        val allowDupCfg = CborEncoderConfig(allowDuplicateMapKeys = true)
        for ((diag, expectedHex) in keepAllForms) {
            val parsedDup = CborDiagnosticNotation.parse(diag, duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL)
            assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(parsedDup) }
            assertEquals(expectedHex, Cbor.encodeToByteArray(parsedDup, allowDupCfg).toHexString(), "allowDuplicateMapKeys encode mismatch for $diag")
            assertEquals(
                expectedHex,
                Cbor.DEFAULT.encodeToByteArray(Cbor.lockRawSlice(decode(expectedHex, keepAllConfig))).toHexString(),
                "locked slice encode mismatch for $diag",
            )
            assertEquals(
                expectedHex,
                CborDiagnosticNotation.parseToByteArray(diag, duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL).toHexString(),
            )
        }

        val keepAll =
            CborDiagnosticNotation.parse(
                "{\"a\": 1, \"a\": 2}",
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
            ) as CborMap
        assertEquals(
            listOf(CborTextString("a") to CborInteger(1), CborTextString("a") to CborInteger(2)),
            keepAll.entryPairs,
        )

        // Cbor & CborCodec diagnostic entry points and decoder config enforcement
        val item = Cbor.parseDiagnostic("{1: \"one\"}")
        assertEquals("{1: \"one\"}", Cbor.formatDiagnostic(item))
        assertEquals("{1: \"one\"}", Cbor.DEFAULT.formatDiagnostic(item))
        assertEquals(listOf(CborInteger(1), CborInteger(2)), Cbor.parseDiagnosticSequence("1, 2"))
        assertEquals(listOf(CborInteger(1), CborInteger(2)), Cbor.DEFAULT.parseDiagnosticSequence("1 2"))

        // CORE_DETERMINISTIC rejects indefinite lengths, non-preferred widths, and unsorted map keys
        assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.parseDiagnostic("[_ 1, 2]") }
        assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.parseDiagnostic("0_0") }
        assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.parseDiagnostic("{\"bb\": 1, \"a\": 2}") }
        assertEquals(
            CborMap(mutableMapOf(CborTextString("a") to CborInteger(2), CborTextString("bb") to CborInteger(1))),
            Cbor.CORE_DETERMINISTIC.parseDiagnostic("{\"a\": 2, \"bb\": 1}"),
        )
    }

    @Test
    fun `20000-deep nested arrays maps tags and embedded CBOR parse iteratively and enforce maxNestingDepth`() {
        val depth = 20_000

        val deepArrayDiag = "[".repeat(depth) + "0" + "]".repeat(depth)
        assertFailsWith<CborException> { CborDiagnosticNotation.parse(deepArrayDiag) }
        val parsedArray = CborDiagnosticNotation.parse(deepArrayDiag, maxNestingDepth = Int.MAX_VALUE)
        assertEquals(deepArrayDiag, parsedArray.toString())

        val deepMapDiag = "{1: ".repeat(depth) + "0" + "}".repeat(depth)
        assertFailsWith<CborException> { CborDiagnosticNotation.parse(deepMapDiag) }
        val parsedMap = CborDiagnosticNotation.parse(deepMapDiag, maxNestingDepth = Int.MAX_VALUE)
        assertEquals(deepMapDiag, parsedMap.toString())

        val deepTagDiag = "1(".repeat(depth) + "0" + ")".repeat(depth)
        assertFailsWith<CborException> { CborDiagnosticNotation.parse(deepTagDiag) }
        val parsedTag = CborDiagnosticNotation.parse(deepTagDiag, maxNestingDepth = Int.MAX_VALUE)
        assertEquals(deepTagDiag, parsedTag.toString())

        val deepConcatDiag = "(".repeat(depth) + "\"a\"" + ")".repeat(depth)
        assertFailsWith<CborException> { CborDiagnosticNotation.parse(deepConcatDiag) }
        val parsedConcat = CborDiagnosticNotation.parse(deepConcatDiag, maxNestingDepth = Int.MAX_VALUE)
        assertEquals(CborTextString("a"), parsedConcat)

        val embeddedDepth = 4_000
        val deepEmbeddedDiag = "<< ".repeat(embeddedDepth) + "0" + " >>".repeat(embeddedDepth)
        assertFailsWith<CborException> { CborDiagnosticNotation.parse(deepEmbeddedDiag) }
        val parsedEmbedded = CborDiagnosticNotation.parse(deepEmbeddedDiag, maxNestingDepth = Int.MAX_VALUE)
        assertTrue(parsedEmbedded is CborByteString && parsedEmbedded.byteLength > embeddedDepth)

        // Stream constraints on Base32, Base64, string concatenation, and sequences
        val tightBytesCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxStringBytes = 3))
        assertFailsWith<CborException> { Cbor.parseDiagnostic("b32'CI2FM6A'", tightBytesCfg) }
        assertFailsWith<CborException> { Cbor.parseDiagnostic("h32'28p1a5u0'", tightBytesCfg) }
        assertFailsWith<CborException> { Cbor.parseDiagnostic("b64'AQIDBA=='", tightBytesCfg) }
        assertFailsWith<CborException> { Cbor.parseDiagnostic("(\"ab\" \"cd\")", tightBytesCfg) }
        assertFailsWith<CborException> { Cbor.parseDiagnostic("'ab' 'cd'", tightBytesCfg) }

        val tightChunksCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxChunks = 2))
        assertEquals(CborTextString("ab"), Cbor.parseDiagnostic("\"a\" \"b\"", tightChunksCfg))
        assertFailsWith<CborException> { Cbor.parseDiagnostic("\"a\" \"b\" \"c\"", tightChunksCfg) }
        assertFailsWith<CborException> { Cbor.parseDiagnostic("(\"a\" \"b\" \"c\")", tightChunksCfg) }

        val tightCollectionCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxCollectionLength = 2))
        assertEquals(listOf(CborInteger(1), CborInteger(2)), Cbor.parseDiagnosticSequence("1, 2", tightCollectionCfg))
        assertFailsWith<CborException> { Cbor.parseDiagnosticSequence("1, 2, 3", tightCollectionCfg) }
        assertFailsWith<CborException> { Cbor.parseDiagnostic("<< 1, 2, 3 >>", tightCollectionCfg) }
    }

    @Test
    fun `malformed diagnostic inputs fail with CborException and diagnostic offset`() {
        val invalidInputs =
            listOf(
                "",
                "   / comment only / ",
                "1 2",
                "1 trailing",
                "+1",
                "01",
                "-01",
                "0x",
                "0o8",
                "0b2",
                "1.",
                ".5",
                "1e",
                "1e+",
                "0x1.5",
                "1e400",
                "100000.0_1",
                "65520.0_1",
                "1e99999999_1",
                "1e40_2",
                "\"unclosed",
                "'unclosed",
                "\"bad\\escape\"",
                "\"\\'\"",
                "\"\\u12\"",
                "\"\\uZZZZ\"",
                "\"\\ud800\"",
                "\"\\udc00\"",
                "\"\\ud800\\u0041\"",
                "\"\u0001\"",
                "h'0'",
                "h'010'",
                "h'zz'",
                "h'01",
                "b64'abcde'",
                "b64'A=== '",
                "b64'AQ=A'",
                "b64'AQ='",
                "b64'===='",
                "b64'+_=='",
                "b64'-/'",
                "b64'***'",
                "b64'AQID",
                "b32'1890'",
                "b32'A'",
                "b32'AAA'",
                "b32'AAAAAA'",
                "b32'MY=='",
                "b32'========'",
                "b32'MY======A'",
                "b32'CI2F",
                "h32'wxyz'",
                "h32'0'",
                "h32'000'",
                "h32'000000'",
                "h32'CO=='",
                "h32'28p1",
                "/ unclosed comment",
                "simple()",
                "simple(-1)",
                "simple(01)",
                "simple(24)",
                "simple(31)",
                "simple(256)",
                "true_0",
                "null_1",
                "256_0",
                "-257_0",
                "65536_1",
                "4294967296_2",
                "18446744073709551616_3",
                "0.0_0",
                "1.0_4",
                "NaN_0",
                "Infinity_0",
                "1()",
                "1(",
                "18446744073709551616(0)",
                "256_0(0)",
                "[1, ]",
                "[1 2]",
                "[1, 2",
                "[_01, 2]",
                "[_true]",
                "[__]",
                "[_0_]",
                "{1: 2, }",
                "{1 2}",
                "{1: }",
                "{1: 2",
                "(_ )",
                "(_ h'01', \"a\")",
                "(_ \"a\", h'01')",
                "(_ ''_)",
                "(_ \"\"_)",
                "(_ 1(\"a\"))",
                "(_ 123)",
                "()",
                "(\"a\", \"b\")",
                "(\"a\" h'ff')",
                "(h'ff' \"a\")",
                "\"a\" h'ff'",
                "\"a\" + h'ff'",
                "\"\" h'eda080'",
                "\"a\" +",
                "(\"a\" +)",
                "\"a\" + + \"b\"",
                "\"a\" + 123",
                "\"a\" + \"\"_",
                "(\"a\" \"\"_)",
                "(h'01' ''_)",
                "(1(\"a\"))",
                "(123)",
                "(\"a\"",
                "\"a\"_0 \"b\"",
                "\"a\"_0 + \"b\"",
                "h'01 / unclosed'",
                "b32'CI2F / unclosed'",
                "float''",
                "float'01'",
                "float'010203'",
                "float'010203040506070809'",
                "float'7c0'",
                "float'zzzz'",
                "float'7c01",
                "float'7c01'_1",
                "dt''",
                "dt'1969-07-21'",
                "dt'1969-07-21 02:56:16Z'",
                "dt'1969-02-29T00:00:00Z'",
                "dt'2016-12-31T22:59:60Z'",
                "dt'1969-07-21T02:56:16.'",
                "dt'1969-07-21T02:56:16+24:00'",
                "dt'1969-07-21T02:56:16Z'_0",
                "DT'1969-07-21T02:56:16Z'_0",
                "ip''",
                "ip'localhost'",
                "ip'example.com'",
                "ip'256.0.0.1'",
                "ip'192.0.02.1'",
                "ip'192.0.2'",
                "ip'192.0.2.1.2'",
                "ip'192.0.2.0/33'",
                "ip'192.0.2.0/08'",
                "ip'192.0.2.42/24'",
                "IP'2001:db8::42/64'",
                "ip'2001:db8:::1'",
                "ip'2001:db8::1::2'",
                "ip'2001:db8:1:2:3:4:5:6:7'",
                "ip'fe80::1%eth0'",
                "IP'192.0.2.42'_0",
                "unknown'abc'",
                "<< 1, >>",
                "<< 1",
                "< 1 >",
            )

        for (bad in invalidInputs) {
            val ex =
                assertFailsWith<CborException>("Expected CborException for invalid input: <$bad>") {
                    CborDiagnosticNotation.parse(bad)
                }
            assertNotNull(ex.offset, "Expected character offset on CborException for <$bad>, got: $ex")
        }

        // Overflowing _0 on a 256-element array and 256-entry map
        val array256 = "[_0 " + (0 until 256).joinToString(", ") + "]"
        assertFailsWith<CborException> { CborDiagnosticNotation.parse(array256) }
        val map256 = "{_0 " + (0 until 256).joinToString(", ") { "$it: $it" } + "}"
        assertFailsWith<CborException> { CborDiagnosticNotation.parse(map256) }

        // Trailing or leading comma in sequence
        assertFailsWith<CborException> { CborDiagnosticNotation.parseSequence(", 1") }
        assertFailsWith<CborException> { CborDiagnosticNotation.parseSequence("1, ") }
        assertFailsWith<CborException> { CborDiagnosticNotation.parseSequence("1, , 2") }
    }

    @Test
    fun `EDN quote-terminated hash comments mixed and plus concatenations application literals and sequence formatting round-trip`() {
        // Requirement 1: quote-terminated # comments inside h'...', b64'...', b32'...', and h32'...'
        val b64CommentItem = CborDiagnosticNotation.parse("b64'/base64 not a comment/ but one follows # comment'") as CborByteString
        val expectedB64 = CborDiagnosticNotation.parse("b64'/base64notacomment/butonefollows'") as CborByteString
        assertEquals(24, b64CommentItem.byteLength.toInt())
        assertContentEquals(expectedB64.toByteArray(), b64CommentItem.toByteArray())
        assertContentEquals(
            byteArrayOf(0x01, 0x02),
            (CborDiagnosticNotation.parse("h'0102 # eol comment'") as CborByteString).toByteArray(),
        )
        assertContentEquals(
            "12345678".hexToByteArray(),
            (CborDiagnosticNotation.parse("b32'CI2FM6A # eol'") as CborByteString).toByteArray(),
        )
        assertContentEquals(
            "12321517c0".hexToByteArray(),
            (CborDiagnosticNotation.parse("h32'28p1a5u0 # eol'") as CborByteString).toByteArray(),
        )

        // Requirement 2: mixed text/byte concatenation and '+' concatenation in parse and parseSequence
        for (mixedHello in listOf("\"Hello\" h'20' \"world\"", "\"Hello\" + h'20' + \"world\"", "(\"Hello\" + h'20' + \"world\")")) {
            assertEquals(CborTextString("Hello world"), CborDiagnosticNotation.parse(mixedHello))
            assertEquals(listOf(CborTextString("Hello world")), CborDiagnosticNotation.parseSequence(mixedHello))
        }
        assertEquals(CborTextString("\uD83D\uDE00"), CborDiagnosticNotation.parse("\"\" h'f09f' h'9880'"))
        assertEquals(listOf(CborTextString("\uD83D\uDE00")), CborDiagnosticNotation.parseSequence("\"\" h'f09f' h'9880'"))
        assertEquals(CborTextString("a\u0001"), CborDiagnosticNotation.parse("(\"a\" h'01')"))
        assertEquals(CborTextString("\u0001a"), CborDiagnosticNotation.parse("(h'01' \"a\")"))
        assertEquals(
            CborByteString("hello!".encodeToByteArray()),
            CborDiagnosticNotation.parse("'hel' + h'6c6f' + b64'IQ=='"),
        )
        assertEquals(
            listOf(CborTextString("a"), CborFloat(Double.POSITIVE_INFINITY, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT)),
            CborDiagnosticNotation.parseSequence("\"a\" +Infinity"),
        )
        assertFailsWith<CborException> { CborDiagnosticNotation.parse("(\"a\" h'ff')") }
        assertFailsWith<CborException> { CborDiagnosticNotation.parseSequence("(\"a\" h'ff')") }

        // Requirement 3: float'...', dt'...' / DT'...', and ip'...' / IP'...' without DNS lookups
        assertEquals("f97c01", CborDiagnosticNotation.parseToByteArray("float'7c01'").toHexString())
        assertEquals("f97c01", CborDiagnosticNotation.parseToByteArray("float'7c 01 # half sNaN'").toHexString())
        assertEquals("fa7f800001", CborDiagnosticNotation.parseToByteArray("float'7f800001'").toHexString())
        assertEquals("fb7ff0000000000042", CborDiagnosticNotation.parseToByteArray("float'7ff0000000000042'").toHexString())

        assertEquals(CborInteger(-14159024L), CborDiagnosticNotation.parse("dt'1969-07-21T02:56:16Z'"))
        assertEquals("3a00d80caf", CborDiagnosticNotation.parseToByteArray("dt'1969-07-21T02:56:16Z'").toHexString())
        assertEquals(
            CborInteger(-14159024L, tag = CborTag(1uL)),
            CborDiagnosticNotation.parse("DT'1969-07-21T02:56:16Z'"),
        )
        assertEquals("c13a00d80caf", CborDiagnosticNotation.parseToByteArray("DT'1969-07-21T02:56:16Z'").toHexString())
        assertEquals(
            "c1fb41d452d9ec200000",
            CborDiagnosticNotation.parseToByteArray("DT'2013-03-21T20:04:00.5Z'").toHexString(),
        )
        assertEquals(
            CborInteger(1363896240L, tag = CborTag(1uL)),
            CborDiagnosticNotation.parse("DT'2013-03-21t21:04:00+01:00 # offset'"),
        )
        assertEquals(
            CborFloat(-14159023.5, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT),
            CborDiagnosticNotation.parse("dt'1969-07-21T02:56:16.5Z'"),
        )
        assertEquals(CborInteger(1483228799L), CborDiagnosticNotation.parse("dt'2016-12-31T23:59:60Z'"))

        assertEquals("44c000022a", CborDiagnosticNotation.parseToByteArray("ip'192.0.2.42'").toHexString())
        assertEquals("d83444c000022a", CborDiagnosticNotation.parseToByteArray("IP'192.0.2.42'").toHexString())
        assertEquals(
            "5020010db8000000000000000000000042",
            CborDiagnosticNotation.parseToByteArray("ip'2001:db8::42'").toHexString(),
        )
        assertEquals(
            "d8365020010db8000000000000000000000042",
            CborDiagnosticNotation.parseToByteArray("IP'2001:db8::42'").toHexString(),
        )
        assertEquals(
            "d8365000000000000000000000ffffc000022a",
            CborDiagnosticNotation.parseToByteArray("IP'::ffff:192.0.2.42 # v4-mapped'").toHexString(),
        )
        assertEquals("82181843c00002", CborDiagnosticNotation.parseToByteArray("ip'192.0.2.0/24'").toHexString())
        assertEquals("d83482181843c00002", CborDiagnosticNotation.parseToByteArray("IP'192.0.2.0/24'").toHexString())
        assertEquals("d8368218204420010db8", CborDiagnosticNotation.parseToByteArray("IP'2001:db8::/32'").toHexString())
        assertEquals("d834820040", CborDiagnosticNotation.parseToByteArray("IP'0.0.0.0/0'").toHexString())
        assertEquals("d836820040", CborDiagnosticNotation.parseToByteArray("IP'::/0'").toHexString())
        assertEquals("d83482181944c0000280", CborDiagnosticNotation.parseToByteArray("IP'192.0.2.128/25'").toHexString())

        // Requirements 4 & 5: lossless custom NaN formatting and default wire-lossless single-item round-trips
        val losslessWireVectors =
            listOf(
                "f97c01" to "float'7c01'",
                "f9fe00" to "float'fe00'",
                "fa7f800001" to "float'7f800001'",
                "fb7ff0000000000042" to "float'7ff0000000000042'",
                "fb3ff8000000000000" to "1.5_3",
                "1800" to "0_0",
                "d80249010000000000000000" to "2_0(h'010000000000000000')",
            )
        for ((wireHex, expectedDiag) in losslessWireVectors) {
            val decoded = decode(wireHex)
            val diagFromNotation = CborDiagnosticNotation.format(decoded)
            val diagFromCbor = Cbor.formatDiagnostic(decoded)
            val diagFromCodec = Cbor.DEFAULT.formatDiagnostic(decoded)
            val diagFromExt = decoded.toDiagnosticNotation()
            assertEquals(expectedDiag, diagFromNotation, "Default format mismatch for $wireHex")
            assertEquals(expectedDiag, diagFromCbor, "Default Cbor.formatDiagnostic mismatch for $wireHex")
            assertEquals(expectedDiag, diagFromCodec, "Default CborCodec.formatDiagnostic mismatch for $wireHex")
            assertEquals(expectedDiag, diagFromExt, "Default toDiagnosticNotation mismatch for $wireHex")
            assertEquals(
                wireHex,
                CborDiagnosticNotation.parseToByteArray(diagFromNotation).toHexString(),
                "Wire round-trip mismatch for $wireHex via $diagFromNotation",
            )
            assertEquals(
                wireHex,
                Cbor.encodeToByteArray(Cbor.parseDiagnostic(diagFromCbor)).toHexString(),
                "Cbor.parseDiagnostic wire round-trip mismatch for $wireHex",
            )
        }
        // Custom NaN omits _1/_2/_3 even when encodingIndicators = false, whereas canonical NaN formats as bare NaN
        assertEquals("float'7c01'", decode("f97c01").toDiagnosticNotation(encodingIndicators = false))
        assertEquals("NaN_1", decode("f97e00").toDiagnosticNotation())
        assertEquals("NaN", decode("f97e00").toDiagnosticNotation(encodingIndicators = false))

        // Requirement 6: RFC 8742 Section 4.2 sequence formatting without merging adjacent strings
        val stringSeq = listOf(CborTextString("Hello "), CborTextString("world"))
        val formattedSeq = CborDiagnosticNotation.formatSequence(stringSeq)
        assertEquals("\"Hello \", \"world\"", formattedSeq)
        assertEquals(formattedSeq, Cbor.formatDiagnosticSequence(stringSeq))
        assertEquals(formattedSeq, Cbor.DEFAULT.formatDiagnosticSequence(stringSeq))
        assertEquals(formattedSeq, stringSeq.toDiagnosticNotationSequence())
        assertEquals(stringSeq, CborDiagnosticNotation.parseSequence(formattedSeq))
        assertEquals(stringSeq, Cbor.parseDiagnosticSequence(formattedSeq))

        assertEquals("", CborDiagnosticNotation.formatSequence(emptyList()))
        assertEquals("", Cbor.formatDiagnosticSequence(emptyList()))
        assertEquals(emptyList(), CborDiagnosticNotation.parseSequence(CborDiagnosticNotation.formatSequence(emptyList())))

        val mixedWireSeq = listOf(decode("1800"), decode("f97c01"), decode("d80249010000000000000000"))
        val mixedWireSeqDiag = Cbor.formatDiagnosticSequence(mixedWireSeq)
        assertEquals("0_0, float'7c01', 2_0(h'010000000000000000')", mixedWireSeqDiag)
        val reparsedSeq = Cbor.parseDiagnosticSequence(mixedWireSeqDiag)
        assertEquals(
            mixedWireSeq.map { Cbor.encodeToByteArray(it).toHexString() },
            reparsedSeq.map { Cbor.encodeToByteArray(it).toHexString() },
        )
        assertEquals(
            "0, float'7c01', 18446744073709551616",
            Cbor.formatDiagnosticSequence(mixedWireSeq, interpretBignums = true, encodingIndicators = false),
        )
    }

    @Test
    fun `512-deep embedded CBOR byte strings spool linearly with nested tags widths and concat rewinds`() {
        val depth = 512
        val deepCfg = CborDecoderConfig(maxNestingDepth = 2048)

        // Bare 512-deep << ... << 1 >> ... >>
        val bareDiag = "<< ".repeat(depth) + "1" + " >>".repeat(depth)
        var cur: CborDataItem = Cbor.parseDiagnostic(bareDiag, deepCfg)
        repeat(depth) {
            assertTrue(cur is CborByteString)
            cur = Cbor.decodeFull(cur.toByteArray())
        }
        assertEquals(CborInteger(1), cur)

        // Payload-bearing 512-deep << h'<256B>', << ... >> >>
        val payload256 = ByteArray(256) { (it and 0xff).toByte() }
        val payloadHex = payload256.toHexString()
        val payloadSb = StringBuilder(depth * (payloadHex.length + 12) + 8)
        repeat(depth) { payloadSb.append("<< h'").append(payloadHex).append("', ") }
        payloadSb.append("42")
        repeat(depth) { payloadSb.append(" >>") }
        var curPayload: CborDataItem = Cbor.parseDiagnostic(payloadSb.toString(), deepCfg)
        repeat(depth) {
            val bs = curPayload as CborByteString
            val seq = Cbor.decodeSequence(bs.toByteArray())
            assertEquals(2, seq.size)
            assertContentEquals(payload256, (seq[0] as CborByteString).toByteArray())
            curPayload = seq[1]
        }
        assertEquals(CborInteger(42), curPayload)

        // Nested tagged embedded CBOR with explicit widths: << 24(<< 1 >>) >> and << 24_1(<< 1_0 >>_0) >>
        assertEquals(
            "44d8184101",
            CborDiagnosticNotation.parseToByteArray("<< 24(<< 1 >>) >>").toHexString(),
        )
        assertEquals(
            "47d9001858021800",
            CborDiagnosticNotation.parseToByteArray("<< 24_1(<< 0_0 >>_0) >>").toHexString(),
        )

        // Concatenation rewind when >> is followed by adjacent byte/text literals or '+'
        assertEquals(
            "43420102",
            CborDiagnosticNotation.parseToByteArray("<< (<< 1 >> h'02') >>").toHexString(),
        )
        assertEquals(
            "45d818420102",
            CborDiagnosticNotation.parseToByteArray("<< 24(<< 1 >> + h'02') >>").toHexString(),
        )
        assertEquals(
            "4443010203",
            CborDiagnosticNotation.parseToByteArray("<< (h'01' + << 2 >> + h'03') >>").toHexString(),
        )
        assertEquals(
            CborTextString("A8a"),
            CborDiagnosticNotation.parse("(\"A\" + << -98 >>)"),
        )
    }

    @Test
    fun `container width indicators _0 to _3 round-trip across encoders and clear on mutation`() {
        val widthVectors =
            listOf(
                "[_0 ]" to "9800",
                "[_1 ]" to "990000",
                "[_2 ]" to "9a00000000",
                "[_3 ]" to "9b0000000000000000",
                "[_0 1, 2]" to "98020102",
                "[_1 1, 2]" to "9900020102",
                "[_2 1, 2]" to "9a000000020102",
                "[_3 1, 2]" to "9b00000000000000020102",
                "{_0 }" to "b800",
                "{_1 }" to "b90000",
                "{_2 }" to "ba00000000",
                "{_3 }" to "bb0000000000000000",
                "{_0 1: 2}" to "b8010102",
                "{_1 1: 2}" to "b900010102",
                "{_2 1: 2}" to "ba000000010102",
                "{_3 1: 2}" to "bb00000000000000010102",
            )
        for ((diag, expectedHex) in widthVectors) {
            val item = CborDiagnosticNotation.parse(diag)
            assertEquals(expectedHex, Cbor.DEFAULT.encodeToByteArray(item).toHexString(), "Direct encode mismatch for $diag")
            assertEquals(expectedHex.length / 2, item.encodedSize().toInt(), "encodedSize mismatch for $diag")
            assertEquals(diag, item.toDiagnosticNotation(), "Diagnostic format mismatch for $diag")

            // Sync CborGenerator path
            val syncOut = ByteArrayOutputStream()
            CborGenerator.encodeItemToOutputStream(syncOut, item, CborEncoderConfig.DEFAULT)
            assertEquals(expectedHex, syncOut.toByteArray().toHexString(), "Sync generator mismatch for $diag")

            // Suspend CborGenerator path
            runBlocking {
                val pipe = CborBytePipe(64)
                CborGenerator(pipe, config = CborEncoderConfig.DEFAULT, closePipeOnClose = true).use { gen ->
                    gen.writeDataItem(item)
                    gen.flush()
                }
                assertEquals(expectedHex, pipe.readChunk(64)!!.hex(), "Suspend generator mismatch for $diag")
            }

            // Cbor.detachRawSlice and copyWithTag preserve headerWidthIndicator
            val detached = Cbor.detachRawSlice(item)
            assertEquals(expectedHex, Cbor.DEFAULT.encodeToByteArray(detached).toHexString(), "Detached mismatch for $diag")
            val tagged =
                when (item) {
                    is CborArray -> item.copyWithTag(CborTag(42uL))
                    is CborMap -> item.copyWithTag(CborTag(42uL))
                    else -> item
                }
            assertEquals("d82a$expectedHex", Cbor.DEFAULT.encodeToByteArray(tagged).toHexString(), "Tagged mismatch for $diag")

            // Canonical encoders (retainSlices = false) ignore non-preferred container widths
            val canonicalHex = Cbor.CORE_DETERMINISTIC.encodeToByteArray(item).toHexString()
            val lengthFirstHex = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(item).toHexString()
            assertEquals(canonicalHex, lengthFirstHex)
            assertTrue(canonicalHex.length < expectedHex.length, "Expected canonical header shorter than $expectedHex")
        }

        // Chunked strings preserve per-chunk width indicators without re-encoding
        val chunkedBytes = CborDiagnosticNotation.parse("(_ h'0102'_0, h'03'_1)")
        assertEquals("5f5802010259000103ff", Cbor.DEFAULT.encodeToByteArray(chunkedBytes).toHexString())
        assertEquals("(_ h'0102'_0, h'03'_1)", chunkedBytes.toDiagnosticNotation())
        val chunkedText = CborDiagnosticNotation.parse("(_ \"ab\"_0, \"cd\"_1)")
        assertEquals("7f780261627900026364ff", Cbor.DEFAULT.encodeToByteArray(chunkedText).toHexString())
        assertEquals("(_ \"ab\"_0, \"cd\"_1)", chunkedText.toDiagnosticNotation())

        // 512-deep [_0 ...] and {_0 ...} with payload scale linearly and preserve every width indicator
        val depth = 512
        val deepCfg = CborDecoderConfig(maxNestingDepth = 2048)
        val payloadHex = ByteArray(256) { (it and 0xff).toByte() }.toHexString()
        val deepArrDiag = "[_0 h'$payloadHex', ".repeat(depth) + "1" + "]".repeat(depth)
        val deepArrWire = Cbor.DEFAULT.encodeToByteArray(Cbor.parseDiagnostic(deepArrDiag, deepCfg))
        assertEquals(0x98, deepArrWire[0].toInt() and 0xff)
        assertEquals(0x02, deepArrWire[1].toInt() and 0xff)

        val deepMapDiag = "{_0 1: ".repeat(depth) + "2" + "}".repeat(depth)
        val deepMapWire = Cbor.DEFAULT.encodeToByteArray(Cbor.parseDiagnostic(deepMapDiag, deepCfg))
        repeat(depth) { i ->
            assertEquals(0xb8, deepMapWire[i * 3].toInt() and 0xff)
            assertEquals(0x01, deepMapWire[i * 3 + 1].toInt() and 0xff)
            assertEquals(0x01, deepMapWire[i * 3 + 2].toInt() and 0xff)
        }

        // Mutating CborArray (add, set, removeAt, clear, or nested child mutation) clears headerWidthIndicator
        val arrAdd = CborDiagnosticNotation.parse("[_0 1, 2]") as CborArray
        arrAdd.add(CborInteger(3))
        assertEquals("83010203", Cbor.DEFAULT.encodeToByteArray(arrAdd).toHexString())

        val arrSet = CborDiagnosticNotation.parse("[_1 1, 2]") as CborArray
        arrSet[0] = CborInteger(9)
        assertEquals("820902", Cbor.DEFAULT.encodeToByteArray(arrSet).toHexString())

        val arrRemove = CborDiagnosticNotation.parse("[_2 1, 2]") as CborArray
        arrRemove.removeAt(1)
        assertEquals("8101", Cbor.DEFAULT.encodeToByteArray(arrRemove).toHexString())

        val arrClear = CborDiagnosticNotation.parse("[_3 1, 2]") as CborArray
        arrClear.clear()
        assertEquals("80", Cbor.DEFAULT.encodeToByteArray(arrClear).toHexString())

        val arrNested = CborDiagnosticNotation.parse("[_0 [1]]") as CborArray
        (arrNested[0] as CborArray).add(CborInteger(2))
        assertEquals("81820102", Cbor.DEFAULT.encodeToByteArray(arrNested).toHexString())

        // Mutating CborMap (put, remove, clear, or nested child mutation) clears headerWidthIndicator
        val mapPut = CborDiagnosticNotation.parse("{_0 1: 2}") as CborMap
        mapPut[CborInteger(3)] = CborInteger(4)
        assertEquals("a201020304", Cbor.DEFAULT.encodeToByteArray(mapPut).toHexString())

        val mapRemove = CborDiagnosticNotation.parse("{_1 1: 2, 3: 4}") as CborMap
        mapRemove.remove(CborInteger(3))
        assertEquals("a10102", Cbor.DEFAULT.encodeToByteArray(mapRemove).toHexString())

        val mapClear = CborDiagnosticNotation.parse("{_2 1: 2}") as CborMap
        mapClear.clear()
        assertEquals("a0", Cbor.DEFAULT.encodeToByteArray(mapClear).toHexString())

        val mapNested = CborDiagnosticNotation.parse("{_0 1: [2]}") as CborMap
        (mapNested[CborInteger(1)] as CborArray).add(CborInteger(3))
        assertEquals("a101820203", Cbor.DEFAULT.encodeToByteArray(mapNested).toHexString())
    }

    @Test
    fun `512-deep KEEP_ALL duplicate-key maps splice linearly and invalidate wire slices on mutation`() {
        val depth = 512
        val keepAllCfg =
            CborDecoderConfig(
                maxNestingDepth = 2048,
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
            )

        // Payload-bearing 512-deep duplicate-key maps {1: h'<256B>', 1: {1: h'<256B>', 1: ...}}
        val payload256 = ByteArray(256) { ((it * 7) and 0xff).toByte() }
        val payloadHex = payload256.toHexString()
        val sb = StringBuilder(depth * (payloadHex.length + 18) + 8)
        repeat(depth) { sb.append("{1: h'").append(payloadHex).append("', 1: ") }
        sb.append("99")
        repeat(depth) { sb.append('}') }

        val allowDupEncoder = CborEncoderConfig(allowDuplicateMapKeys = true)
        val root = Cbor.parseDiagnostic(sb.toString(), keepAllCfg) as CborMap
        assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(root) }
        val encoded = Cbor.encodeToByteArray(root, allowDupEncoder)
        val redecoded = Cbor.decodeFull(encoded, keepAllCfg) as CborMap
        assertEquals(2, redecoded.entryPairs.size)
        assertContentEquals(payload256, (redecoded.entryPairs[0].second as CborByteString).toByteArray())

        // Wrapped nested KEEP_ALL maps (tagged and array-wrapped) splice accurately into outer KEEP_ALL map
        val wrappedDiag = "{1: 42({1: 10, 1: 20}), 1: [{1: 30, 1: 40}]}"
        val wrappedMap = Cbor.parseDiagnostic(wrappedDiag, keepAllCfg)
        assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(wrappedMap) }
        assertEquals("a201d82aa2010a01140181a201181e011828", Cbor.encodeToByteArray(wrappedMap, allowDupEncoder).toHexString())
        assertEquals(wrappedDiag, wrappedMap.toDiagnosticNotation())

        // Direct mutation of a KEEP_ALL map clears rawWire and headerWidthIndicator
        val mutableDup = Cbor.parseDiagnostic("{_0 1: 10, 1: 20}", keepAllCfg) as CborMap
        assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(mutableDup) }
        assertEquals("b802010a0114", Cbor.encodeToByteArray(mutableDup, allowDupEncoder).toHexString())
        mutableDup[CborInteger(2)] = CborInteger(30)
        assertEquals("a3010a011402181e", Cbor.encodeToByteArray(mutableDup, allowDupEncoder).toHexString())
        mutableDup.remove(CborInteger(1))
        assertEquals("a102181e", Cbor.DEFAULT.encodeToByteArray(mutableDup).toHexString())

        // Mutating a nested child container inside a KEEP_ALL map invalidates the parent rawWire slice
        val nestedChildDup = Cbor.parseDiagnostic("{1: [10], 1: [20]}", keepAllCfg) as CborMap
        assertFailsWith<CborException> { Cbor.DEFAULT.encodeToByteArray(nestedChildDup) }
        assertEquals("a201810a018114", Cbor.encodeToByteArray(nestedChildDup, allowDupEncoder).toHexString())
        (nestedChildDup[CborInteger(1)] as CborArray).add(CborInteger(21))
        assertEquals("a201810a01821415", Cbor.encodeToByteArray(nestedChildDup, allowDupEncoder).toHexString())
    }

    @Test
    fun `STRICT and canonical decoder profiles validate diagnostic notation in flight`() {
        // STRICT rejects non-byte-string bignum tags, nested bignum tags, and duplicate keys
        val strictRejects =
            listOf(
                "2(\"not-bstr\")",
                "3(42)",
                "2([1])",
                "2({1: 2})",
                "2(2(h'01'))",
                "3(2(h'01'))",
                "2(DT'2020-01-01T00:00:00Z')",
                "{1: 1, 1: 2}",
                "{0.0: 1, -0.0: 2}",
            )
        for (bad in strictRejects) {
            assertFailsWith<CborException>("Expected STRICT rejection for <$bad>") {
                Cbor.parseDiagnostic(bad, CborDecoderConfig.STRICT)
            }
        }

        // STRICT accepts indefinite lengths, non-minimal bignum byte strings, non-preferred widths, non-canonical NaNs, and unsorted keys
        val strictAccepts =
            listOf(
                "[_ 1, 2]",
                "{_ 1: 2}",
                "(_ h'01')",
                "2(h'')",
                "2(h'00')",
                "2(h'05')",
                "1_0",
                "[_0 1]",
                "{_0 2: 1, 1: 2}",
                "NaN_3",
                "float'7c01'",
            )
        for (ok in strictAccepts) {
            assertNotNull(Cbor.parseDiagnostic(ok, CborDecoderConfig.STRICT), "Expected STRICT acceptance for <$ok>")
        }

        // CORE_DETERMINISTIC & LENGTH_FIRST_CANONICAL shared rejections
        val canonicalRejects =
            listOf(
                // Indefinite lengths
                "[_ 1, 2]",
                "{_ 1: 2}",
                "(_ h'01')",
                "(_ \"a\")",
                "''_",
                "\"\"_",
                // Overlong _0.._3 widths across scalars, tags, strings, concat strings, containers, and outer << >>
                "0_0",
                "23_0",
                "255_1",
                "65535_2",
                "-1_0",
                "-24_0",
                "1_0(0)",
                "23_0(\"a\")",
                "h'01'_0",
                "(h'01' h'02'_0)",
                "\"a\"_0",
                "(\"a\" \"b\"_0)",
                "[_0 ]",
                "[_0 1]",
                "{_0 }",
                "{_0 1: 2}",
                "<< 1 >>_0",
                // Non-preferred float widths
                "0.0_2",
                "0.0_3",
                "-0.0_3",
                "1.5_2",
                "1.5_3",
                "100000.0_3",
                "Infinity_2",
                "-Infinity_3",
                "float'3fc00000'",
                "float'3ff8000000000000'",
                // Non-canonical NaNs (wrong width, payload bits, sign bit, signaling NaN)
                "NaN_2",
                "NaN_3",
                "float'7e01'",
                "float'fe00'",
                "float'7c01'",
                "float'7fc00000'",
                "float'7ff8000000000000'",
                // -0.0 anywhere inside map keys
                "{-0.0: 1}",
                "{[-0.0]: 1}",
                "{{\"k\": -0.0}: 1}",
                // Non-minimal bignums (<= 8 bytes or leading zero byte)
                "2(h'')",
                "3(h'')",
                "2(h'01')",
                "2(h'ffffffffffffffff')",
                "2(h'000102030405060708')",
                "3(h'000102030405060708')",
                // Duplicate keys (including canonical float equivalence)
                "{1: 1, 1: 2}",
            )
        for (bad in canonicalRejects) {
            assertFailsWith<CborException>("Expected CORE_DETERMINISTIC rejection for <$bad>") {
                Cbor.CORE_DETERMINISTIC.parseDiagnostic(bad)
            }
            assertFailsWith<CborException>("Expected LENGTH_FIRST_CANONICAL rejection for <$bad>") {
                Cbor.LENGTH_FIRST_CANONICAL.parseDiagnostic(bad)
            }
        }

        // Canonical positive cases (preferred explicit widths, -0.0 in map values, minimal 9-byte bignums, opaque << >>)
        val canonicalAccepts =
            listOf(
                "24_0",
                "256_1",
                "65536_2",
                "4294967296_3",
                "-25_0",
                "1.5_1",
                "100000.0_2",
                "float'47c35000'",
                "0.1_3",
                "NaN_1",
                "float'7e00'",
                "Infinity_1",
                "-Infinity_1",
                "{\"a\": -0.0}",
                "{1: [-0.0]}",
                "2(h'010000000000000000')",
                "18446744073709551616",
                "<< [_0 1], 1.5_3, {2: 1, 1: 2} >>",
            )
        for (ok in canonicalAccepts) {
            assertNotNull(Cbor.CORE_DETERMINISTIC.parseDiagnostic(ok), "Expected CORE_DETERMINISTIC acceptance for <$ok>")
            assertNotNull(Cbor.LENGTH_FIRST_CANONICAL.parseDiagnostic(ok), "Expected LENGTH_FIRST_CANONICAL acceptance for <$ok>")
        }

        // RFC 8949 §4.2.1 bytewise lexicographic vs RFC 7049 §3.9 length-first divergence:
        // 256 encodes as 0x190100 (3 bytes, first byte 0x19) while "a" encodes as 0x6161 (2 bytes, first byte 0x61).
        assertNotNull(Cbor.CORE_DETERMINISTIC.parseDiagnostic("{256: 1, \"a\": 2}"))
        assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.parseDiagnostic("{\"a\": 2, 256: 1}") }

        assertNotNull(Cbor.LENGTH_FIRST_CANONICAL.parseDiagnostic("{\"a\": 2, 256: 1}"))
        assertFailsWith<CborException> { Cbor.LENGTH_FIRST_CANONICAL.parseDiagnostic("{256: 1, \"a\": 2}") }

        // Standalone mapOrderValidation with requireCanonicalNaN = false compares exact NaN bit patterns
        val rawOrderCfg =
            CborDecoderConfig(
                mapOrderValidation = CanonicalSortOrder.CORE_DETERMINISTIC,
                requireCanonicalNaN = false,
            )
        assertNotNull(Cbor.parseDiagnostic("{float'7e01': 1, float'7e02': 2}", rawOrderCfg))
        assertFailsWith<CborException> { Cbor.parseDiagnostic("{float'7e02': 1, float'7e01': 2}", rawOrderCfg) }
    }

    @Test
    fun `narrow CborFloat items round-trip cleanly through diagnostic notation and wire codecs`() {
        val half = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT
        val single = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT

        val cases =
            listOf(
                CborFloat(70000.0, half) to "Infinity_1",
                CborFloat(-70000.0, half) to "-Infinity_1",
                CborFloat(1e300, single) to "Infinity_2",
                CborFloat(-1e300, single) to "-Infinity_2",
                CborFloat(1.00048828125, half) to "1.0_1",
                CborFloat(0.1, single) to "0.10000000149011612_2",
                CborFloat(Double.fromBits(0x7ff0000000000001L), half) to "float'7c01'",
                CborFloat(Double.fromBits(0x7ff0000000000001L), single) to "float'7f800001'",
                CborFloat(Float.fromBits(0x7f800001), half) to "float'7c01'",
            )

        for ((item, expectedDiag) in cases) {
            val formatted = CborDiagnosticNotation.format(item)
            assertEquals(expectedDiag, formatted)
            val parsed = CborDiagnosticNotation.parse(formatted)
            assertEquals(item, parsed)
            assertEquals(item.hashCode(), parsed.hashCode())
            val wire = Cbor.encodeToByteArray(item, CborEncoderConfig(narrowFloats = false))
            assertContentEquals(wire, Cbor.encodeToByteArray(parsed, CborEncoderConfig(narrowFloats = false)))
            val wireDecoded = Cbor.decodeFull(wire)
            assertEquals(item, wireDecoded)
            assertEquals(item.hashCode(), wireDecoded.hashCode())
        }
    }

    @Test
    fun `diagnostic formatting preserves valid surrogate pairs and rejects unpaired surrogates and invalid chunks`() {
        // Valid supplementary characters (surrogate pairs) remain intact
        val validRocket = CborTextString("hi-\uD83D\uDE80-ok")
        assertEquals("\"hi-\uD83D\uDE80-ok\"", CborDiagnosticNotation.format(validRocket))
        assertEquals(validRocket, CborDiagnosticNotation.parse(CborDiagnosticNotation.format(validRocket)))

        // Unpaired surrogates fail with CborException across all diagnostic formatting entrypoints
        val unpairedCases =
            listOf(
                CborTextString("\uD800"),
                CborTextString("prefix-\uDBFF"),
                CborTextString("\uD800x"),
                CborTextString("\uDC00"),
                CborTextString("prefix-\uDFFF-suffix"),
                CborTextString("\uDC00\uD800"),
                CborTextString(chunked = true, chunks = mutableListOf(CborTextString("ok"), CborTextString("\uD83D"))),
                CborTextString(chunked = true, chunks = mutableListOf(CborTextString("\uD83D"), CborTextString("\uDE80"))),
            )
        for (badText in unpairedCases) {
            assertFailsWith<CborException> { CborDiagnosticNotation.format(badText) }
            assertFailsWith<CborException> { CborDiagnosticNotation.formatSequence(listOf(badText)) }
            assertFailsWith<CborException> { badText.toDiagnosticNotation() }
            assertFailsWith<CborException> { badText.toDiagnosticString() }
            assertFailsWith<CborException> { Cbor.formatDiagnostic(badText) }
        }

        // Tagged or nested-chunked string chunks fail with CborException (including post-parse mutation)
        val taggedByteChunk =
            CborByteString(
                chunked = true,
                chunks = mutableListOf(CborByteString(byteArrayOf(0x01), tag = CborTag(24uL))),
            )
        val nestedByteChunk =
            CborByteString(
                chunked = true,
                chunks = mutableListOf(CborByteString(chunked = true, chunks = mutableListOf(CborByteString(byteArrayOf(0x01))))),
            )
        val mutatedParsedByteChunks =
            (decode("5f4101ff") as CborByteString).also { parsed ->
                parsed.chunks!!.add(CborByteString(byteArrayOf(0x02), tag = CborTag(24uL)))
            }
        val taggedTextChunk =
            CborTextString(
                chunked = true,
                chunks = mutableListOf(CborTextString("a", tag = CborTag(32uL))),
            )
        val nestedTextChunk =
            CborTextString(
                chunked = true,
                chunks = mutableListOf(CborTextString(chunked = true, chunks = mutableListOf(CborTextString("a")))),
            )

        for (invalidChunked in listOf(taggedByteChunk, nestedByteChunk, mutatedParsedByteChunks, taggedTextChunk, nestedTextChunk)) {
            assertFailsWith<CborException> { CborDiagnosticNotation.format(invalidChunked) }
            assertFailsWith<CborException> { invalidChunked.toDiagnosticString() }
            assertFailsWith<CborException> { Cbor.encodeToByteArray(invalidChunked) }
        }
    }
}
