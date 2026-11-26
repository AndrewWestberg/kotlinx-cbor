package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.lang.foreign.MemorySegment
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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
}
