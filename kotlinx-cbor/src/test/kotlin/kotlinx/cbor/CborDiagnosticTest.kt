package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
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
        val appendixAVectors =
            listOf(
                "00" to "0",
                "01" to "1",
                "0a" to "10",
                "17" to "23",
                "1818" to "24",
                "1819" to "25",
                "1864" to "100",
                "1903e8" to "1000",
                "1a000f4240" to "1000000",
                "1b000000e8d4a51000" to "1000000000000",
                "1bffffffffffffffff" to "18446744073709551615",
                "c249010000000000000000" to "18446744073709551616",
                "3bffffffffffffffff" to "-18446744073709551616",
                "c349010000000000000000" to "-18446744073709551617",
                "20" to "-1",
                "29" to "-10",
                "3863" to "-100",
                "3903e7" to "-1000",
                "f90000" to "0.0",
                "f98000" to "-0.0",
                "f93c00" to "1.0",
                "fb3ff199999999999a" to "1.1",
                "f93e00" to "1.5",
                "f97bff" to "65504.0",
                "fa47c35000" to "100000.0",
                "fa7f7fffff" to "3.4028234663852886e+38",
                "fb7e37e43c8800759c" to "1.0e+300",
                "f90001" to "5.960464477539063e-8",
                "f90400" to "0.00006103515625",
                "f9c400" to "-4.0",
                "fbc010666666666666" to "-4.1",
                "f97c00" to "Infinity",
                "f97e00" to "NaN",
                "f9fc00" to "-Infinity",
                "f97c00" to "Infinity",
                "f97e00" to "NaN",
                "f9fc00" to "-Infinity",
                "f97c00" to "Infinity",
                "f97e00" to "NaN",
                "f9fc00" to "-Infinity",
                "f4" to "false",
                "f5" to "true",
                "f6" to "null",
                "f7" to "undefined",
                "f0" to "simple(16)",
                "f8ff" to "simple(255)",
                "c074323031332d30332d32315432303a30343a30305a" to "0(\"2013-03-21T20:04:00Z\")",
                "c11a514b67b0" to "1(1363896240)",
                "c1fb41d452d9ec200000" to "1(1363896240.5)",
                "d74401020304" to "23(h'01020304')",
                "d818456449455446" to "24(h'6449455446')",
                "d82076687474703a2f2f7777772e6578616d706c652e636f6d" to "32(\"http://www.example.com\")",
                "40" to "h''",
                "4401020304" to "h'01020304'",
                "60" to "\"\"",
                "6161" to "\"a\"",
                "6449455446" to "\"IETF\"",
                "62225c" to "\"\\\"\\\\\"",
                "62c3bc" to "\"\u00fc\"",
                "63e6b0b4" to "\"\u6c34\"",
                "64f0908591" to "\"\ud800\udd51\"",
                "80" to "[]",
                "83010203" to "[1, 2, 3]",
                "8301820203820405" to "[1, [2, 3], [4, 5]]",
                "98190102030405060708090a0b0c0d0e0f101112131415161718181819" to
                    "[1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25]",
                "a0" to "{}",
                "a201020304" to "{1: 2, 3: 4}",
                "a26161016162820203" to "{\"a\": 1, \"b\": [2, 3]}",
                "826161a161626163" to "[\"a\", {\"b\": \"c\"}]",
                "a56161614161626142616361436164614461656145" to "{\"a\": \"A\", \"b\": \"B\", \"c\": \"C\", \"d\": \"D\", \"e\": \"E\"}",
                "450102030405" to "(_ h'0102', h'030405')",
                "6973747265616d696e67" to "(_ \"strea\", \"ming\")",
                "80" to "[_ ]",
                "8301820203820405" to "[_ 1, [2, 3], [_ 4, 5]]",
                "8301820203820405" to "[_ 1, [2, 3], [4, 5]]",
                "8301820203820405" to "[1, [2, 3], [_ 4, 5]]",
                "8301820203820405" to "[1, [_ 2, 3], [4, 5]]",
                "98190102030405060708090a0b0c0d0e0f101112131415161718181819" to
                    "[_ 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25]",
                "a26161016162820203" to "{_ \"a\": 1, \"b\": [_ 2, 3]}",
                "826161a161626163" to "[\"a\", {_ \"b\": \"c\"}]",
                "a263416d74216346756ef5" to "{_ \"Fun\": true, \"Amt\": -2}",
            )

        assertEquals(81, appendixAVectors.size)
        for ((deterministicHex, diagnostic) in appendixAVectors) {
            val parsed = CborDiagnosticNotation.parse(diagnostic)
            assertEquals(
                deterministicHex,
                Cbor.CORE_DETERMINISTIC.encodeToByteArray(parsed).toHexString(),
                "CORE_DETERMINISTIC hex mismatch for diagnostic: $diagnostic",
            )
            assertEquals(
                diagnostic,
                parsed.toDiagnosticNotation(),
                "toDiagnosticNotation() round-trip mismatch for diagnostic: $diagnostic",
            )
            assertEquals(
                deterministicHex,
                CborDiagnosticNotation.parseToByteArray(diagnostic, CborEncoderConfig.CORE_DETERMINISTIC).toHexString(),
            )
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
        assertEquals(expectedDup24Diag, CborDiagnosticNotation.format(decodedDup24, encodingIndicators = true))
        assertEquals(expectedDup24Diag, decodedDup24.toString())

        val keepAllForms =
            listOf(
                "{\"a\": 1, \"a\": 2}" to "a2616101616102",
                "{_ \"a\": 1, \"a\": 2}" to "bf616101616102ff",
                "55799({\"a\": 1, \"a\": 2})" to "d9d9f7a2616101616102",
                "{_0 \"a\": 1, \"a\": 2}" to "b802616101616102",
            )
        for ((diag, expectedHex) in keepAllForms) {
            val parsedDup = CborDiagnosticNotation.parse(diag, duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL)
            assertEquals(expectedHex, Cbor.DEFAULT.encodeToByteArray(parsedDup).toHexString(), "Cbor.DEFAULT encode mismatch for $diag")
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
                "(\"a\" h'01')",
                "(h'01' \"a\")",
                "(\"a\" \"\"_)",
                "(h'01' ''_)",
                "(1(\"a\"))",
                "(123)",
                "(\"a\"",
                "\"a\"_0 \"b\"",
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
}
