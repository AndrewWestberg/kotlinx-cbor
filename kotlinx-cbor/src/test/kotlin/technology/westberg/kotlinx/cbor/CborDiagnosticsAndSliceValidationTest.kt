package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongCircularByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalComparator
import technology.westberg.kotlinx.cbor.model.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.IOException
import java.lang.foreign.MemorySegment
import kotlin.test.*

class CborDiagnosticsAndSliceValidationTest {
    private fun segment(hex: String): MemorySegment =
        if (hex.isEmpty()) MemorySegment.ofArray(byteArrayOf()) else MemorySegment.ofArray(hex.hexToByteArray())

    private suspend fun decodeHex(hex: String): CborDataItem {
        val bytes = hex.hexToByteArray()
        val channel = CborChannel(maxOf(bytes.size, 1).toLong())
        channel.write(LongByteBuffer.wrap(bytes))
        channel.close()
        return channel.read()
    }

    @Test
    fun `CborException preserves IOException hierarchy and two-argument constructor compatibility`() {
        val rootCause = IllegalStateException("io failure")
        val twoArg = CborException("boom", rootCause)
        assertTrue(IOException::class.java.isAssignableFrom(CborException::class.java))
        val caughtAsIo: IOException = twoArg
        assertEquals("boom", caughtAsIo.message)
        assertSame(rootCause, twoArg.cause)
        assertNull(twoArg.offset)
        assertNull(twoArg.offendingByte)
        assertNull(twoArg.containerPath)

        val oneArg = CborException("plain")
        assertEquals("plain", oneArg.message)
        assertNull(oneArg.cause)
        assertNull(oneArg.offset)
        assertNull(oneArg.offendingByte)
        assertNull(oneArg.containerPath)

        val enriched =
            CborException(
                message = "Invalid byte",
                cause = rootCause,
                offset = 42L,
                offendingByte = 0xff,
                containerPath = "$.records[3]",
            )
        assertEquals(42L, enriched.offset)
        assertEquals(255, enriched.offendingByte)
        assertEquals("$.records[3]", enriched.containerPath)

        // Verify exact JVM binary constructors (String) and (String, Throwable) exist for Java/Kotlin linkage.
        val ctorOne = CborException::class.java.getConstructor(String::class.java)
        val ctorTwo = CborException::class.java.getConstructor(String::class.java, Throwable::class.java)
        assertEquals("via-1", ctorOne.newInstance("via-1").message)
        assertSame(rootCause, ctorTwo.newInstance("via-2", rootCause).cause)

        assertFailsWith<IllegalArgumentException> { CborException("bad", offendingByte = -1) }
        assertFailsWith<IllegalArgumentException> { CborException("bad", offendingByte = 256) }
    }

    @Test
    fun `nested duplicate map key after ring buffer wraps reports monotonic offset path and key summary`() =
        runBlocking {
            // Capacity 16 forces multiple ring-buffer wrap-arounds before decoding the malformed item.
            val channel = CborChannel(16)
            var expectedStreamOffset = 0L
            repeat(5) {
                // 5-byte text string "6461626364" ("abcd") -> 5 * 5 = 25 bytes consumed (wraps 16-byte ring).
                val valid = "6461626364".hexToByteArray()
                channel.write(LongByteBuffer.wrap(valid))
                assertEquals("abcd", (channel.read() as CborTextString).value)
                expectedStreamOffset += valid.size
            }
            assertEquals(25L, expectedStreamOffset)
            assertNotEquals(expectedStreamOffset, channel.readPos, "Ring buffer readPos must have wrapped")

            // Malformed item: {"k": [{"id": 1, "id": 2}]}
            // Hex layout relative to item start (offset 25):
            // 0: a1             map(1)
            // 1..2: 61 6b       "k"
            // 3: 81             array(1)
            // 4: a2             map(2)
            // 5..7: 62 69 64    "id" (first key)
            // 8: 01             1
            // 9..11: 62 69 64   "id" (duplicate key starts at local offset 9 -> stream offset 34, byte 0x62)
            // 12: 02            2
            val malformed = "a1616b81a26269640162696402".hexToByteArray()
            // Write in fragments across ring wrap boundary.
            channel.write(LongByteBuffer.wrap(malformed.copyOfRange(0, 6)))
            channel.write(LongByteBuffer.wrap(malformed.copyOfRange(6, malformed.size)))

            val ex = assertFailsWith<CborException> { channel.read() }
            assertEquals(34L, ex.offset)
            assertEquals(0x62, ex.offendingByte)
            assertEquals("$.k[0]", ex.containerPath)
            assertTrue(ex.message!!.contains("\"id\""), "Expected key summary in: ${ex.message}")
            assertTrue(ex.message!!.contains("34"), "Expected monotonic offset in: ${ex.message}")
            assertTrue(ex.message!!.contains("0x62"), "Expected hex byte in: ${ex.message}")
            assertTrue(ex.message!!.contains("$.k[0]"), "Expected containerPath in: ${ex.message}")
        }

    @Test
    fun `duplicate key preview and deep container paths cap length and nesting depth`() =
        runBlocking {
            // 500-deep nested array key duplicated in a root map
            val deepKey = "81".repeat(500) + "00"
            val dupDeepEx = assertFailsWith<CborException> { decodeHex("a2" + deepKey + "01" + deepKey + "02") }
            assertEquals(1 + 501 + 1L, dupDeepEx.offset)
            assertEquals(0x81, dupDeepEx.offendingByte)
            assertEquals("$", dupDeepEx.containerPath)
            assertTrue(dupDeepEx.message!!.contains("[...]"), "Expected depth-capped preview in: ${dupDeepEx.message}")
            assertTrue(dupDeepEx.message!!.length < 256, "Message must remain bounded: ${dupDeepEx.message!!.length}")

            // Oversized text key duplicated in a map
            val longText = "a".repeat(200)
            val longTextHex = "78c8" + "61".repeat(200)
            val dupTextEx = assertFailsWith<CborException> { decodeHex("a2" + longTextHex + "01" + longTextHex + "02") }
            assertEquals(1 + 202 + 1L, dupTextEx.offset)
            assertEquals(0x78, dupTextEx.offendingByte)
            assertTrue(dupTextEx.message!!.contains("...\""), "Expected truncated string preview in: ${dupTextEx.message}")
            assertFalse(dupTextEx.message!!.contains(longText), "Must not embed full 200-char key in message")

            // Deep container path (> 16 frames) with syntax error at leaf
            val deepBad = "81".repeat(40) + "1c"
            val pathEx = assertFailsWith<CborException> { decodeHex(deepBad) }
            assertEquals(40L, pathEx.offset)
            assertEquals(0x1c, pathEx.offendingByte)
            assertNotNull(pathEx.containerPath)
            assertTrue(pathEx.containerPath.contains("..."), "Expected elided deep path: ${pathEx.containerPath}")
            assertTrue(pathEx.containerPath.length <= 256)
        }

    @Test
    fun `invalid UTF-8 in decoder reports exact byte offset unsigned offendingByte and containerPath`(): Unit =
        runBlocking {
            // 1. Invalid leading byte 0xff inside {"msg": ["ok", <bad>]}
            // a1 (0) 636d7367 (1..4) 82 (5) 626f6b (6..8) 61 (9) ff (10)
            val leadEx = assertFailsWith<CborException> { decodeHex("a1636d736782626f6b61ff") }
            assertEquals(10L, leadEx.offset)
            assertEquals(0xff, leadEx.offendingByte)
            assertEquals("$.msg[1]", leadEx.containerPath)
            assertTrue(leadEx.message!!.contains("0xff"))

            // 2. Surrogate scalar value 0xed 0xa0 0x80 -> offending byte is 0xa0 at offset 2
            val surrogateEx = assertFailsWith<CborException> { decodeHex("63eda080") }
            assertEquals(2L, surrogateEx.offset)
            assertEquals(0xa0, surrogateEx.offendingByte)
            assertEquals("$", surrogateEx.containerPath)
            assertTrue(surrogateEx.message!!.contains("0xa0"))

            // 3. Invalid continuation byte: 63 e2 82 41 -> 0x41 at offset 3
            val contEx = assertFailsWith<CborException> { decodeHex("63e28241") }
            assertEquals(3L, contEx.offset)
            assertEquals(0x41, contEx.offendingByte)
            assertEquals("$", contEx.containerPath)
            assertTrue(contEx.message!!.contains("0x41"))

            // 4. Truncated UTF-8 code point split across indefinite text chunks:
            // 7f (0) 626f6b (1..3, chunk 0) 61 (4) c2 (5, chunk 1 leading byte without continuation) 6180 (6..7) ff (8)
            val splitEx = assertFailsWith<CborException> { decodeHex("7f626f6b61c26180ff") }
            assertEquals(5L, splitEx.offset)
            assertEquals(0xc2, splitEx.offendingByte)
            assertEquals("$[chunk 1]", splitEx.containerPath)
            assertTrue(splitEx.message!!.contains("0xc2"))
        }

    @Test
    fun `unexpected 0xff break bytes produce four distinct messages across contexts`() =
        runBlocking {
            val afterTag = assertFailsWith<CborException> { decodeHex("c0ff") }
            assertEquals(1L, afterTag.offset)
            assertEquals(0xff, afterTag.offendingByte)
            assertEquals("$", afterTag.containerPath)
            assertTrue(afterTag.message!!.contains("tag 0"), "After-tag message: ${afterTag.message}")

            val atRoot = assertFailsWith<CborException> { decodeHex("ff") }
            assertEquals(0L, atRoot.offset)
            assertEquals(0xff, atRoot.offendingByte)
            assertEquals("$", atRoot.containerPath)
            assertTrue(atRoot.message!!.contains("root"), "At-root message: ${atRoot.message}")

            val inDefinite = assertFailsWith<CborException> { decodeHex("81ff") }
            assertEquals(1L, inDefinite.offset)
            assertEquals(0xff, inDefinite.offendingByte)
            assertEquals("$[0]", inDefinite.containerPath)
            assertTrue(inDefinite.message!!.contains("definite-length"), "Definite message: ${inDefinite.message}")

            val inMapValue = assertFailsWith<CborException> { decodeHex("bf6161ff") }
            assertEquals(3L, inMapValue.offset)
            assertEquals(0xff, inMapValue.offendingByte)
            assertEquals("$.a", inMapValue.containerPath)
            assertTrue(inMapValue.message!!.contains("map value"), "Map-value message: ${inMapValue.message}")

            // Definite map value position (a1 61 61 ff) also reports map value
            val inDefiniteMapValue = assertFailsWith<CborException> { decodeHex("a16161ff") }
            assertEquals(3L, inDefiniteMapValue.offset)
            assertEquals(0xff, inDefiniteMapValue.offendingByte)
            assertEquals("$.a", inDefiniteMapValue.containerPath)
            assertTrue(inDefiniteMapValue.message!!.contains("map value"))

            val distinctReasons =
                setOf(
                    afterTag.message!!.substringBefore(" at offset"),
                    atRoot.message!!.substringBefore(" at offset"),
                    inDefinite.message!!.substringBefore(" at offset"),
                    inMapValue.message!!.substringBefore(" at offset"),
                )
            assertEquals(4, distinctReasons.size, "All 4 break contexts must produce distinct messages: $distinctReasons")
        }

    @Test
    fun `channel end of input truncation and capacity overflow report offset unread count and capacity`() =
        runBlocking {
            // 1. End of CBOR input after ring wrap
            val eofChannel = CborChannel(8)
            repeat(3) {
                eofChannel.write(LongByteBuffer.wrap("63616263".hexToByteArray())) // 4 bytes each -> 12 total
                assertEquals("abc", (eofChannel.read() as CborTextString).value)
            }
            eofChannel.close()
            val eofEx = assertFailsWith<CborException> { eofChannel.read() }
            assertEquals(12L, eofEx.offset)
            assertTrue(eofEx.message!!.contains("offset 12"), "EOF message: ${eofEx.message}")
            assertTrue(eofEx.message!!.contains("unread=0"), "EOF message: ${eofEx.message}")
            assertTrue(eofEx.message!!.contains("capacity=8"), "EOF message: ${eofEx.message}")

            // 2. Truncated CBOR input after prior reads
            val truncChannel = CborChannel(8)
            repeat(3) {
                truncChannel.write(LongByteBuffer.wrap("63616263".hexToByteArray())) // 12 bytes consumed
                truncChannel.read()
            }
            // Write incomplete array [1, <truncated uint16>] -> 82 01 19 01 (4 unread bytes; stalls at element 1, local offset 2 -> stream 14)
            truncChannel.write(LongByteBuffer.wrap("82011901".hexToByteArray()))
            truncChannel.close()
            val truncEx = assertFailsWith<CborException> { truncChannel.read() }
            assertEquals(14L, truncEx.offset)
            assertEquals("$[1]", truncEx.containerPath)
            assertTrue(truncEx.message!!.contains("offset 14"), "Truncated message: ${truncEx.message}")
            assertTrue(truncEx.message!!.contains("unread=4"), "Truncated message: ${truncEx.message}")
            assertTrue(truncEx.message!!.contains("capacity=8"), "Truncated message: ${truncEx.message}")

            // 3. Oversized item streams across refills on bounded 8-byte channel with writer backpressure
            val capChannel = CborChannel(8)
            repeat(3) {
                capChannel.write(LongByteBuffer.wrap("63616263".hexToByteArray())) // 12 bytes consumed
                capChannel.read()
            }
            val writerJob =
                this.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    capChannel.write(LongByteBuffer.wrap("6a6162636465666768696a".hexToByteArray())) // 11 bytes > capacity=8
                    capChannel.close()
                }
            assertFalse(writerJob.isCompleted, "Writer should suspend when 8-byte pipe fills")
            assertEquals("abcdefghij", (capChannel.read() as CborTextString).value)
            writerJob.await()
            val afterStreamEof = assertFailsWith<CborException> { capChannel.read() }
            assertEquals(23L, afterStreamEof.offset)
        }

    @Test
    fun `direct construction of model items over malformed slices throws CborException`() {
        // 1. CborInteger: empty, truncated, trailing, mistyped, reserved, indefinite, missing
        for (badHex in listOf("", "18", "1901", "1a010203", "1b01020304050607", "0000", "40", "60", "c0", "1c", "3f")) {
            val ex = assertFailsWith<CborException>("CborInteger($badHex)") { CborInteger(cbor = segment(badHex)) }
            assertTrue(ex.message!!.contains("CborInteger"), "Expected CborInteger in: ${ex.message}")
        }
        assertFailsWith<CborException> { CborInteger(cbor = null) }
        assertFailsWith<CborException> { CborInteger(1, cbor = segment("20")) }
        assertFailsWith<CborException> { CborInteger(5, cbor = segment("01")) }

        // 2. CborTag: empty, truncated, trailing, mistyped, reserved, indefinite, missing
        for (badHex in listOf("", "d8", "d901", "da010203", "db01020304050607", "c000", "00", "20", "40", "dc", "df")) {
            val ex = assertFailsWith<CborException>("CborTag($badHex)") { CborTag(cbor = segment(badHex)) }
            assertTrue(ex.message!!.contains("CborTag"), "Expected CborTag in: ${ex.message}")
            assertFalse(ex.message!!.contains("positive integers"), "Must not blame positive integers: ${ex.message}")
        }
        assertFailsWith<CborException> { CborTag(cbor = null) }
        assertFailsWith<CborException> { CborTag(2uL, cbor = segment("c1")) }

        // 3. CborFloat: empty, truncated, trailing, mistyped major, mismatched float width, reserved, missing
        val half = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT
        val single = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT
        val double = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT
        for ((badHex, floatType) in listOf(
            "" to half,
            "f9" to half,
            "f900" to half,
            "f9000000" to half,
            "000000" to half,
            "fa3fc00000" to half,
            "fc0000" to half,
            "fa0001" to single,
            "fb00010203" to double,
        )) {
            val ex =
                assertFailsWith<CborException>("CborFloat($badHex, $floatType)") { CborFloat(type = floatType, cbor = segment(badHex)) }
            assertTrue(ex.message!!.contains("CborFloat"), "Expected CborFloat in: ${ex.message}")
        }
        assertFailsWith<CborException> { CborFloat(cbor = null) }

        // 4. CborByteString: empty, truncated header/payload, trailing, mistyped, reserved, indefinite mismatch
        for (badHex in listOf("", "58", "5900", "5a0001", "5b00010203", "4201", "58040102", "410102", "6161", "00", "5c", "5f")) {
            val ex = assertFailsWith<CborException>("CborByteString($badHex)") { CborByteString(cbor = segment(badHex)) }
            assertTrue(ex.message!!.contains("CborByteString"), "Expected CborByteString in: ${ex.message}")
        }
        for (badChunkedHex in listOf("4101", "5f4101", "5f6161ff", "5fff00")) {
            val ex =
                assertFailsWith<CborException>("CborByteString(chunked, $badChunkedHex)") {
                    CborByteString(cbor = segment(badChunkedHex), chunked = true)
                }
            assertTrue(ex.message!!.contains("CborByteString"), "Expected CborByteString in: ${ex.message}")
        }

        // 5. CborTextString: empty, truncated header/payload, trailing, mistyped, reserved, indefinite mismatch, invalid UTF-8
        for (badHex in listOf(
            "",
            "78",
            "7900",
            "6261",
            "78046162",
            "616100",
            "4161",
            "00",
            "7c",
            "7f",
            "61ff",
            "62c080",
            "63eda080",
            "62e282",
        )) {
            val ex = assertFailsWith<CborException>("CborTextString($badHex)") { CborTextString(cbor = segment(badHex)) }
            assertTrue(ex.message!!.contains("CborTextString"), "Expected CborTextString in: ${ex.message}")
        }
        val badUtf8TextEx = assertFailsWith<CborException> { CborTextString(cbor = segment("6261ff")) }
        assertEquals(2L, badUtf8TextEx.offset)
        assertEquals(0xff, badUtf8TextEx.offendingByte)

        for (badChunkedHex in listOf("6161", "7f6161", "7f4161ff", "7f61ffff", "7fff00")) {
            val ex =
                assertFailsWith<CborException>("CborTextString(chunked, $badChunkedHex)") {
                    CborTextString(cbor = segment(badChunkedHex), chunked = true)
                }
            assertTrue(ex.message!!.contains("CborTextString"), "Expected CborTextString in: ${ex.message}")
        }
        assertFailsWith<CborException> { CborTextString("\ud800").longByteBuffer }

        // 6. CborSimpleValue, CborOther, CborArray, and CborMap slices
        assertFailsWith<CborException> { CborSimpleValue(20, cbor = segment("f5")) }
        assertFailsWith<CborException> { CborSimpleValue(32, cbor = segment("f8")) }
        assertFailsWith<CborException> { CborSimpleValue(32, cbor = segment("f81f")) }
        assertFailsWith<CborException> { CborSimpleValue(20, cbor = segment("ff")) }
        assertFailsWith<CborException> { CborFloat(type = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT, cbor = segment("00")) }
        assertFailsWith<CborException> { CborArray(cbor = segment("a0")) }
        assertFailsWith<CborException> { CborArray(cbor = segment("8201")) }
        assertFailsWith<CborException> { CborMap(cbor = segment("80")) }
        assertFailsWith<CborException> { CborMap(cbor = segment("a101")) }
    }

    @Test
    fun `model canonical and circular buffer errors report accurate names hex bytes Long MAX_VALUE and unread counts`() =
        runBlocking {
            // 1. CborOtherType reserved 28..30 reports CborOtherType and unsigned hex (not signed decimal or "Not implemented")
            for ((rawByte, expectedHex) in listOf(0xfc to "0xfc", 0xfd to "0xfd", 0xfe to "0xfe")) {
                val ex = assertFailsWith<CborException> { CborOtherType.fromByte(rawByte.toByte()) }
                assertEquals(rawByte, ex.offendingByte)
                assertTrue(ex.message!!.contains("CborOtherType"), "Expected CborOtherType in: ${ex.message}")
                assertTrue(ex.message!!.contains(expectedHex), "Expected $expectedHex in: ${ex.message}")
                assertFalse(ex.message!!.contains("Not implemented"), "Unexpected legacy text in: ${ex.message}")
                assertFalse(ex.message!!.contains("-"), "Must not print signed byte in: ${ex.message}")
            }

            // 2. CborDiscreteNumber negative integer and tag slices report exact class names and unsigned hex
            val negIndef = assertFailsWith<CborException> { CborInteger(cbor = segment("3f")) }
            assertEquals(0x3f, negIndef.offendingByte)
            assertTrue(negIndef.message!!.contains("CborInteger"))
            assertTrue(negIndef.message!!.contains("0x3f"))
            assertFalse(negIndef.message!!.contains("positive integers"))

            val tagReserved = assertFailsWith<CborException> { CborTag(cbor = segment("dc")) }
            assertEquals(0xdc, tagReserved.offendingByte)
            assertTrue(tagReserved.message!!.contains("CborTag"))
            assertTrue(tagReserved.message!!.contains("0xdc"))
            assertFalse(tagReserved.message!!.contains("positive integers"))

            // 3. CanonicalComparator and CoreDeterministicComparator cite comparator name and Long.MAX_VALUE (not Long.MAX_LONG)
            val oversizedItem = CborByteString(LongByteBuffer.allocate(0).apply { limit = Long.MAX_VALUE })
            val cmpEx =
                assertFailsWith<IllegalArgumentException> {
                    CanonicalComparator.compare(oversizedItem, CborInteger(0))
                }
            assertTrue(cmpEx.message!!.contains("CanonicalComparator"), "Expected CanonicalComparator in: ${cmpEx.message}")
            assertTrue(cmpEx.message!!.contains("Long.MAX_VALUE"), "Expected Long.MAX_VALUE in: ${cmpEx.message}")
            assertFalse(cmpEx.message!!.contains("MAX_LONG"), "Must not cite Long.MAX_LONG: ${cmpEx.message}")

            val coreCmpEx =
                assertFailsWith<IllegalArgumentException> {
                    technology.westberg.kotlinx.cbor.canonical.CoreDeterministicComparator.compare(CborInteger(0), oversizedItem)
                }
            assertTrue(
                coreCmpEx.message!!.contains("CoreDeterministicComparator"),
                "Expected CoreDeterministicComparator in: ${coreCmpEx.message}",
            )
            assertTrue(coreCmpEx.message!!.contains("Long.MAX_VALUE"), "Expected Long.MAX_VALUE in: ${coreCmpEx.message}")
            assertFalse(coreCmpEx.message!!.contains("MAX_LONG"), "Must not cite Long.MAX_LONG: ${coreCmpEx.message}")

            // 4. LongCircularByteBuffer reports remaining unread bytes and capacity instead of false "Buffer is empty"
            val ring = LongCircularByteBuffer.allocate(8)
            val emptyByteEx = assertFailsWith<IllegalStateException> { ring.getByte() }
            assertTrue(emptyByteEx.message!!.contains("LongCircularByteBuffer"))
            assertTrue(emptyByteEx.message!!.contains("unread=0"))
            assertTrue(emptyByteEx.message!!.contains("capacity=8"))

            ring.putByte(0x11)
            for (op in listOf<() -> Any>(
                { ring.getShort() },
                { ring.getInt() },
                { ring.getLong() },
                { ring.readSkip(2) },
            )) {
                val underflowEx = assertFailsWith<IllegalStateException> { op() }
                assertTrue(underflowEx.message!!.contains("LongCircularByteBuffer"), "Msg: ${underflowEx.message}")
                assertTrue(underflowEx.message!!.contains("unread=1"), "Expected unread=1 in: ${underflowEx.message}")
                assertTrue(underflowEx.message!!.contains("capacity=8"), "Expected capacity=8 in: ${underflowEx.message}")
                assertFalse(
                    underflowEx.message!!.contains("is empty"),
                    "Must not claim buffer is empty when 1 byte remains: ${underflowEx.message}"
                )
            }
            // The 1 unread byte is still intact after rejected multibyte reads/skips.
            assertEquals(1L, ring.currentSize)
            assertEquals(0x11.toByte(), ring.getByte())
        }

    @Test
    fun `container paths and duplicate key previews cover integer byte float tagged and map keys`() =
        runBlocking {
            // Syntax error in map key slot #1: a2 01 02 1c -> path $[key 1], offset 3, byte 0x1c
            val keySlotEx = assertFailsWith<CborException> { decodeHex("a201021c") }
            assertEquals(3L, keySlotEx.offset)
            assertEquals(0x1c, keySlotEx.offendingByte)
            assertEquals("$[key 1]", keySlotEx.containerPath)

            // Syntax error under integer map key and non-identifier text key: {7: {"a.b": <reserved 0x1c>}}
            // a1 (0) 07 (1) a1 (2) 63612e62 (3..6) 1c (7)
            val nonIdentPathEx = assertFailsWith<CborException> { decodeHex("a107a163612e621c") }
            assertEquals(7L, nonIdentPathEx.offset)
            assertEquals(0x1c, nonIdentPathEx.offendingByte)
            assertEquals("$[7][\"a.b\"]", nonIdentPathEx.containerPath)

            // Duplicate byte-string key h'deadbeef': a2 44deadbeef 01 44deadbeef 02
            val byteKeyEx = assertFailsWith<CborException> { decodeHex("a244deadbeef0144deadbeef02") }
            assertEquals(7L, byteKeyEx.offset)
            assertEquals(0x44, byteKeyEx.offendingByte)
            assertTrue(byteKeyEx.message!!.contains("h'deadbeef'"), "Msg: ${byteKeyEx.message}")

            // Duplicate tagged integer key 42(9): a2 d82a09 01 d82a09 02
            val taggedKeyEx = assertFailsWith<CborException> { decodeHex("a2d82a0901d82a0902") }
            assertEquals(5L, taggedKeyEx.offset)
            assertEquals(0xd8, taggedKeyEx.offendingByte)
            assertTrue(taggedKeyEx.message!!.contains("42(9)"), "Msg: ${taggedKeyEx.message}")

            // Duplicate signed-zero float key (0.0 vs -0.0): a2 f90000 01 f98000 02
            val floatKeyEx = assertFailsWith<CborException> { decodeHex("a2f9000001f9800002") }
            assertEquals(5L, floatKeyEx.offset)
            assertEquals(0xf9, floatKeyEx.offendingByte)
            assertTrue(floatKeyEx.message!!.contains("-0.0"), "Msg: ${floatKeyEx.message}")
        }

    @Test
    fun `channel advances past malformed items and supports skipBytes clear and reset recovery`(): Unit =
        runBlocking {
            // 1. Automatic cursor advancement past malformed root items preserves exact diagnostic offsets
            val channel = CborChannel(16)
            // Stream: "ok" (626f6b, 3B) + reserved 0x1c (1B at offset 3) + bad UTF-8 6261ff (3B, 0xff at offset 6) + 42 (182a, 2B)
            channel.write(LongByteBuffer.wrap("626f6b1c6261ff182a".hexToByteArray()))
            val okItem = channel.read()
            assertEquals("ok", (okItem as CborTextString).value)
            val okRawSlice = Cbor.rawSliceOrNull(okItem)
            assertNotNull(okRawSlice)
            assertContentEquals("626f6b".hexToByteArray(), okRawSlice.toByteArray())

            val reservedEx = assertFailsWith<CborException> { channel.read() }
            assertEquals(3L, reservedEx.offset)
            assertEquals(0x1c, reservedEx.offendingByte)

            val utf8Ex = assertFailsWith<CborException> { channel.read() }
            assertEquals(6L, utf8Ex.offset)
            assertEquals(0xff, utf8Ex.offendingByte)

            assertEquals(CborInteger(42), channel.read())

            // 2. skipBytes skips trailing sibling bytes when an item inside a container fails mid-way
            // Array [1c, 01, 02] (83 1c 01 02) followed by "after" (656166746572):
            // Failing on 831c consumes 2 bytes (83 + 1c), leaving 2 sibling bytes (01, 02) before "after".
            channel.write(LongByteBuffer.wrap("831c0102656166746572".hexToByteArray()))
            val containerEx = assertFailsWith<CborException> { channel.read() }
            assertEquals(9L + 1L, containerEx.offset)
            assertEquals(0x1c, containerEx.offendingByte)
            assertEquals("$[0]", containerEx.containerPath)

            assertEquals(2L, channel.skipBytes(2L))
            val retainedZeroCopy = channel.read()
            assertEquals("after", (retainedZeroCopy as CborTextString).value)
            val rawSlice = Cbor.rawSliceOrNull(retainedZeroCopy)
            assertNotNull(rawSlice)
            assertContentEquals("656166746572".hexToByteArray(), rawSlice.toByteArray())

            // 3. clear() drains corrupt unread bytes, wakes suspended writers, preserves monotonic offsets and zero-copy slices
            val corruptFill = ByteArray(16) { 0x1c }
            channel.write(LongByteBuffer.wrap(corruptFill))
            val blockedWriter =
                async(start = CoroutineStart.UNDISPATCHED) {
                    // Valid item (3 bytes) + malformed 0x1d (1 byte)
                    channel.write(LongByteBuffer.wrap("6268691d".hexToByteArray()))
                }
            assertFalse(blockedWriter.isCompleted, "Writer should suspend on full 16-byte channel")
            channel.clear()
            blockedWriter.await()

            assertEquals("hi", (channel.read() as CborTextString).value)
            // Offset is monotonic: 9 + 10 + 16 (cleared) + 3 ("hi") = 38
            val postClearEx = assertFailsWith<CborException> { channel.read() }
            assertEquals(38L, postClearEx.offset)
            assertEquals(0x1d, postClearEx.offendingByte)
            // Previously materialized zero-copy item slices remain intact after clear() + new writes!
            assertContentEquals("626f6b".hexToByteArray(), okRawSlice.toByteArray())
            assertContentEquals("656166746572".hexToByteArray(), rawSlice.toByteArray())

            // 4. reset() reopens a closed channel and resets streamOffset back to 0
            val preResetBytes =
                async(start = CoroutineStart.UNDISPATCHED) {
                    channel
                        .asByteBufferFlow()
                        .toList()
                        .fold(byteArrayOf()) { acc, chunk -> acc + chunk.toByteArray() }
                }
            channel.write(LongByteBuffer.wrap("1c".hexToByteArray()))
            channel.close()
            channel.reset()

            val postResetBytes =
                async(start = CoroutineStart.UNDISPATCHED) {
                    channel
                        .asByteBufferFlow()
                        .toList()
                        .fold(byteArrayOf()) { acc, chunk -> acc + chunk.toByteArray() }
                }
            assertContentEquals("1c".hexToByteArray(), preResetBytes.await())

            val postResetItem = async(start = CoroutineStart.UNDISPATCHED) { channel.read() as CborTextString }
            channel.write(LongByteBuffer.wrap("636e65771c".hexToByteArray()))
            channel.close()
            assertContentEquals("636e65771c".hexToByteArray(), postResetBytes.await())
            assertEquals("new", postResetItem.await().value)
            val postResetEx = assertFailsWith<CborException> { channel.read() }
            assertEquals(4L, postResetEx.offset)
            assertEquals(0x1c, postResetEx.offendingByte)
        }
}
