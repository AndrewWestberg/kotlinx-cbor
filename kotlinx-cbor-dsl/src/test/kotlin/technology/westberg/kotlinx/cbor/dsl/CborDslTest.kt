package technology.westberg.kotlinx.cbor.dsl

import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.CanonicalSortOrder
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborDateTime
import technology.westberg.kotlinx.cbor.model.CborEmbedded
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborRational
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.CborUri
import technology.westberg.kotlinx.cbor.model.lockRawSlice
import java.math.BigInteger
import java.net.URI
import java.time.Instant
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CborDslTest {
    @Test
    fun `cborMap supports Core Deterministic Length-First non-canonical and chunked modes`() {
        val coreMap =
            cborMap {
                put("aa", 1)
                put("b", 2)
                put("a", 3)
            }
        assertFalse(coreMap.chunked)
        assertEquals(
            listOf<CborDataItem>(CborTextString("a"), CborTextString("b"), CborTextString("aa")),
            coreMap.keys.toList(),
        )
        assertContentEquals(
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(coreMap),
            coreMap.encodeToByteArray(),
        )

        // In Core Deterministic (bytewise), int(100) [0x18 0x64] < text("a") [0x61 0x61];
        // in Length-First, 2-byte [0x18 0x64] == 2-byte [0x61 0x61] so bytewise tie-break puts 0x18 first,
        // whereas 3-byte int(1000) [0x19 0x03 0xe8] sorts BEFORE "a" in Core Deterministic (0x19 < 0x61)
        // and AFTER "a" in Length-First (3 bytes > 2 bytes).
        val coreMixed =
            cborMap {
                put("a", "short-text")
                put(1000, "three-byte-uint")
            }
        assertEquals(listOf<CborDataItem>(CborInteger(1000), CborTextString("a")), coreMixed.keys.toList())

        val lengthFirstMixed =
            cborMap(sortOrder = CanonicalSortOrder.LENGTH_FIRST) {
                put("a", "short-text")
                put(1000, "three-byte-uint")
            }
        assertEquals(listOf<CborDataItem>(CborTextString("a"), CborInteger(1000)), lengthFirstMixed.keys.toList())

        val nonCanonical =
            cborMap(canonical = false) {
                put("zz", 1)
                put("a", 2)
                put("mm", 3)
            }
        assertFalse(nonCanonical.chunked)
        assertEquals(
            listOf<CborDataItem>(CborTextString("zz"), CborTextString("a"), CborTextString("mm")),
            nonCanonical.keys.toList(),
        )

        val chunked =
            cborMap(chunked = true) {
                put("second", 2)
                put("first", 1)
            }
        assertTrue(chunked.chunked)
        assertEquals(listOf<CborDataItem>(CborTextString("second"), CborTextString("first")), chunked.keys.toList())
        val chunkedWire = chunked.encodeToByteArray()
        assertEquals(0xbf.toByte(), chunkedWire.first())
        assertEquals(0xff.toByte(), chunkedWire.last())

        assertFailsWith<IllegalArgumentException> {
            cborMap(canonical = true, chunked = true) {
                put("a", 1)
            }
        }
    }

    @Test
    fun `CborMapBuilder imperative put entry and nested container helpers round-trip all key and value types`() {
        val now = Instant.parse("2026-06-15T12:30:45Z")
        val endpoint = URI.create("https://example.com/cbor")
        val ratio = CborRational.of(3L, 4L)
        val hugeInt = BigInteger.ONE.shiftLeft(80).add(BigInteger.valueOf(7L))

        val built =
            cborMap(canonical = false, tag = tag(55799uL)) {
                put("nullKey", null as CborDataItem?)
                putNull("nullExplicit")
                putUndefined("undefExplicit")
                put("bool", true)
                put("byte", 7.toByte())
                put("short", 300.toShort())
                put("int", -42)
                put("long", 9_000_000_000L)
                put("ubyte", 250u.toUByte())
                put("ushort", 65000u.toUShort())
                put("uint", 4_000_000_000u)
                put("ulong", ULong.MAX_VALUE)
                put("float", 1.5f)
                put("double", 3.25)
                put("bigint", hugeInt)
                put("string", "hello")
                put("bytes", byteArrayOf(0x01, 0x02, 0x03))
                put("instant", now)
                put("uri", endpoint)
                put("rational", ratio)
                put(1, "int-key")
                put(2L, 99L)
                put(3u, true)
                put(ULong.MAX_VALUE, "max-ulong-key")
                put(CborByteString(byteArrayOf(0xaa.toByte())), hex("deadbeef"))
                putArray("nestedArray") {
                    text("alpha")
                    bool(true)
                    uint(42u)
                    uint(ULong.MAX_VALUE)
                    add(BigInteger.valueOf(-100L))
                    bytes(byteArrayOf(9, 8))
                    add(now)
                    add(endpoint)
                    add(ratio)
                    nullValue()
                    undefinedValue()
                }
                putMap("nestedMap", sortOrder = CanonicalSortOrder.CORE_DETERMINISTIC) {
                    put("bb", 2)
                    put("a", 1)
                }
                putTag("taggedVal", 42uL) {
                    text("payload")
                }
                entry("embeddedVal") {
                    embedded {
                        map {
                            put("inner", 123)
                        }
                    }
                }
            }

        assertEquals(55799uL, built.tag?.ulongValue)
        val wire = built.encodeToByteArray()
        val decoded = assertIs<CborMap>(Cbor.DEFAULT.decodeFull(wire))

        assertEquals(CborSimpleValue.NULL, decoded[CborTextString("nullKey")])
        assertEquals(CborSimpleValue.NULL, decoded[CborTextString("nullExplicit")])
        assertEquals(CborSimpleValue.UNDEFINED, decoded[CborTextString("undefExplicit")])
        assertEquals(true, decoded.getBoolean("bool"))
        assertEquals(7, decoded.getInt("byte"))
        assertEquals(300, decoded.getInt("short"))
        assertEquals(-42, decoded.getInt("int"))
        assertEquals(9_000_000_000L, decoded.getLong("long"))
        assertEquals(250, decoded.getInt("ubyte"))
        assertEquals(65000, decoded.getInt("ushort"))
        assertEquals(4_000_000_000L, decoded.getLong("uint"))
        assertEquals(CborInteger(ULong.MAX_VALUE), decoded[CborTextString("ulong")])
        assertEquals(hugeInt, CborBignum.decode(decoded.getValue(CborTextString("bigint"))))
        assertEquals("hello", decoded.getString("string"))
        assertContentEquals(byteArrayOf(1, 2, 3), decoded.getBytes("bytes"))
        assertEquals(now, CborDateTime.decodeInstant(decoded.getValue(CborTextString("instant"))))
        assertEquals(endpoint, CborUri.decode(decoded.getValue(CborTextString("uri"))))
        assertEquals(ratio, CborRational.fromDataItem(decoded.getValue(CborTextString("rational"))))
        assertEquals("int-key", decoded.getString(1))
        assertEquals(99L, decoded.getLong(2L))
        assertEquals(CborSimpleValue.TRUE, decoded[CborInteger(3u)])
        assertEquals(CborTextString("max-ulong-key"), decoded[CborInteger(ULong.MAX_VALUE)])
        assertContentEquals(
            byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte(), 0xef.toByte()),
            (decoded[CborByteString(byteArrayOf(0xaa.toByte()))] as CborByteString).toByteArray(),
        )

        val nestedMap = assertIs<CborMap>(decoded[CborTextString("nestedMap")])
        assertEquals(listOf<CborDataItem>(CborTextString("a"), CborTextString("bb")), nestedMap.keys.toList())

        val taggedVal = decoded.getValue(CborTextString("taggedVal"))
        assertEquals(42uL, taggedVal.tag?.ulongValue)
        assertEquals("payload", (taggedVal as CborTextString).value)

        val embeddedVal = assertIs<CborByteString>(decoded.getValue(CborTextString("embeddedVal")))
        assertEquals(CborTag.ENCODED_CBOR.toULong(), embeddedVal.tag?.ulongValue)
        val innerEmbedded = assertIs<CborMap>(CborEmbedded.decode(embeddedVal))
        assertEquals(123, innerEmbedded.getInt("inner"))
    }

    @Test
    fun `CborMapBuilder mixes put add putAll and putUnsignedKey deterministically`() {
        val map =
            cborMap(canonical = false) {
                put("a", 1)
                put("a", 2)
                put("b", 10)
                add(Pair(CborTextString("c"), CborInteger(30)))
                putAll(listOf(Pair(CborTextString("d"), CborInteger(40)), Pair(CborTextString("e"), CborInteger(50))))
                putUnsignedKey(-1L, "maxU64")
            }
        assertEquals(2, map.getInt("a"))
        assertEquals(10, map.getInt("b"))
        assertEquals(30, map.getInt("c"))
        assertEquals(40, map.getInt("d"))
        assertEquals(50, map.getInt("e"))
        assertEquals(CborTextString("maxU64"), map[CborInteger(ULong.MAX_VALUE)])
        assertEquals(6, map.size)
    }

    @Test
    fun `scalar and semantic tag helpers produce expected RFC 8949 wire items`() {
        val tagChainItem = CborTextString("wrapped", tag = tag(1uL, 2uL, 3uL))
        val encodedChain = tagChainItem.encodeToByteArray()
        assertEquals(0xc1.toByte(), encodedChain[0])
        assertEquals(0xc2.toByte(), encodedChain[1])
        assertEquals(0xc3.toByte(), encodedChain[2])

        @OptIn(ExperimentalUnsignedTypes::class)
        val fourTagChain = CborTextString("wrapped4", tag = tag(1uL, 2uL, 3uL, 4uL)).encodeToByteArray()
        assertEquals(0xc1.toByte(), fourTagChain[0])
        assertEquals(0xc4.toByte(), fourTagChain[3])

        val nestedTagged =
            cborTagged(100L) {
                tagged(200uL) {
                    int(7)
                }
            }
        assertEquals("100(200(7))", nestedTagged.toDiagnostic())

        val decodedHex = hex("cafebabe")
        assertContentEquals(byteArrayOf(0xca.toByte(), 0xfe.toByte(), 0xba.toByte(), 0xbe.toByte()), decodedHex.toByteArray())

        val raw = byteArrayOf(10, 20, 30, 40, 50)
        val decodedB64 = base64(Base64.getEncoder().encodeToString(raw))
        assertContentEquals(raw, decodedB64.toByteArray())

        val instant = Instant.ofEpochSecond(1_700_000_000L)
        val rfc3339Item = dateTime(instant, useEpoch = false)
        assertEquals(0uL, rfc3339Item.tag?.ulongValue)
        assertEquals(instant, CborDateTime.decodeInstant(rfc3339Item))

        val epochItem = dateTime(instant, useEpoch = true)
        assertEquals(1uL, epochItem.tag?.ulongValue)
        assertEquals(instant, CborDateTime.decodeInstant(epochItem))

        val uriFromString = uri("https://cardano.org/specs")
        val uriFromJava = uri(URI.create("https://cardano.org/specs"))
        assertEquals(uriFromString, uriFromJava)
        assertEquals(32uL, uriFromString.tag?.ulongValue)

        val smallBig = BigInteger.valueOf(42L)
        val forcedBignum = bignum(smallBig, preferBasicInteger = false)
        assertIs<CborByteString>(forcedBignum)
        assertEquals(2uL, forcedBignum.tag?.ulongValue)
        val basicInt = bignum(smallBig, preferBasicInteger = true)
        assertEquals(CborInteger(42L), basicInt)

        val rat = rational(6L, 8L)
        assertEquals(30uL, rat.tag?.ulongValue)
        assertEquals(CborRational.of(6L, 8L), CborRational.fromDataItem(rat))
        val bigRat = rational(BigInteger.valueOf(3L), BigInteger.valueOf(4L))
        assertEquals(CborRational.of(3L, 4L), CborRational.fromDataItem(bigRat))

        val half = float16(1.5)
        assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, half.type)
        assertEquals(3, half.encodeToByteArray(Cbor(encoderConfig = CborEncoderConfig(narrowFloats = false))).size)

        val single = float32(1.25f)
        assertEquals(CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT, single.type)
        assertEquals(5, single.encodeToByteArray(Cbor(encoderConfig = CborEncoderConfig(narrowFloats = false))).size)
    }

    @Test
    fun `cborArray supports definite chunked imperative statements and nested builders`() {
        val arr =
            cborArray(chunked = true, tag = tag(99L)) {
                text("one")
                bool(false)
                add(10u.toUByte())
                add(500u.toUShort())
                uint(1000u)
                uint(2000uL)
                int(-7)
                float16(0.5)
                array {
                    int(1)
                    int(2)
                }
                map {
                    put("k", "v")
                }
                nullValue()
                undefinedValue()
            }
        assertTrue(arr.chunked)
        assertEquals(99uL, arr.tag?.ulongValue)
        val roundTripped = assertIs<CborArray>(Cbor.DEFAULT.decodeFull(arr.encodeToByteArray()))
        assertEquals(12, roundTripped.size)
        assertEquals("one", (roundTripped[0] as CborTextString).value)
        assertEquals(CborSimpleValue.FALSE, roundTripped[1])
        assertEquals(-7L, (roundTripped[6] as CborInteger).longValueExact())
        assertEquals("v", (roundTripped[9] as CborMap).getString("k"))
        assertEquals(CborSimpleValue.NULL, roundTripped[10])
        assertEquals(CborSimpleValue.UNDEFINED, roundTripped[11])
    }

    @Test
    fun `streaming cborBytes and writeCbor match AST encoding across definite indefinite and canonical configs`() {
        val streamed =
            cborBytes(CborEncoderConfig.CORE_DETERMINISTIC) {
                map {
                    put("zz", 1)
                    putArray("a") {
                        int(-5)
                        uint(42uL)
                        text("stream")
                        bytes(byteArrayOf(0xaa.toByte(), 0xbb.toByte()))
                        bool(true)
                        nullValue()
                        float(1.5)
                    }
                    putTag("tagged", 0uL) {
                        text("2026-01-01T00:00:00Z")
                    }
                    putMap("sized", size = 2) {
                        put(1, "one")
                        put(2L, true)
                    }
                }
            }

        val astEquivalent =
            cborMap {
                put("zz", 1)
                putArray("a") {
                    int(-5)
                    uint(42uL)
                    text("stream")
                    bytes(byteArrayOf(0xaa.toByte(), 0xbb.toByte()))
                    bool(true)
                    nullValue()
                    float16(1.5)
                }
                putTag("tagged", 0uL) {
                    text("2026-01-01T00:00:00Z")
                }
                putMap("sized") {
                    put(1, "one")
                    put(2L, true)
                }
            }.encodeToByteArray(Cbor.CORE_DETERMINISTIC)

        assertContentEquals(astEquivalent, streamed)

        val buf = LongByteBuffer.allocate(128L)
        buf.writeCbor {
            array(chunked = true) {
                text("chunk-1")
                map(chunked = true) {
                    put(10u, "ten")
                    put(20uL, 99uL)
                    entry("nullField", null as CborDataItem?)
                }
                undefinedValue()
            }
        }
        val decodedBuf = assertIs<CborArray>(Cbor.DEFAULT.decodeFull(buf.toByteArray()))
        assertTrue(decodedBuf.chunked)
        assertEquals(3, decodedBuf.size)
        val innerChunkedMap = assertIs<CborMap>(decodedBuf[1])
        assertTrue(innerChunkedMap.chunked)
        assertEquals("ten", innerChunkedMap.getString(10))
        assertEquals(CborSimpleValue.NULL, innerChunkedMap[CborTextString("nullField")])

        assertFailsWith<CborException> {
            cborBytes {
                tag(1uL) {
                    // zero enclosed items must fail
                }
            }
        }
        assertFailsWith<CborException> {
            cborBytes {
                tag(1uL) {
                    int(1)
                    int(2)
                }
            }
        }
    }

    @Test
    fun `CborStreamMapWriter mixes String Int Long UInt ULong and CborDataItem keys in any order`() {
        val byteKey1 = CborByteString(byteArrayOf(0x01))
        val byteKey2 = CborByteString(byteArrayOf(0x02, 0x03))

        fun CborStreamMapWriter.emitMixedEntries() {
            put("alpha", 1)
            put(10u, "uint-after-string")
            put(-7, true)
            put(ULong.MAX_VALUE, "ulong-max")
            put(byteKey1, CborInteger(99L))
            entry("blockText") { int(2) }
            entry(42L) { text("blockLong") }
            entry(byteKey2) { bool(false) }
            put(20uL, 30uL)
        }

        val sizedWire = cborBytes(CborEncoderConfig.CORE_DETERMINISTIC) { map(9) { emitMixedEntries() } }
        val unsizedWire = cborBytes(CborEncoderConfig.CORE_DETERMINISTIC) { map { emitMixedEntries() } }
        assertContentEquals(sizedWire, unsizedWire)

        val decoded = assertIs<CborMap>(Cbor.CORE_DETERMINISTIC.decodeFull(unsizedWire))
        assertEquals(9, decoded.size)
        assertEquals(1, decoded.getInt("alpha"))
        assertEquals("uint-after-string", decoded.getString(10))
        assertEquals(true, decoded.getBoolean(-7))
        assertEquals(CborTextString("ulong-max"), decoded[CborInteger(ULong.MAX_VALUE)])
        assertEquals(CborInteger(99L), decoded[byteKey1])
        assertEquals(2, decoded.getInt("blockText"))
        assertEquals("blockLong", decoded.getString(42L))
        assertEquals(CborSimpleValue.FALSE, decoded[byteKey2])
        assertEquals(CborInteger(30uL), decoded[CborInteger(20uL)])

        val chunkedWire = cborBytes { map(chunked = true) { emitMixedEntries() } }
        val chunkedDecoded = assertIs<CborMap>(Cbor.DEFAULT.decodeFull(chunkedWire))
        assertTrue(chunkedDecoded.chunked)
        assertEquals(9, chunkedDecoded.size)
    }

    @Test
    fun `CborStreamWriter float preserves binary32 signaling NaN payloads during narrowing`() {
        // Signaling binary32 NaN with payload bit 0 set (cannot narrow to binary16)
        val snan32Only = Float.fromBits(0x7f800001)
        val expectedSnan32Wire = byteArrayOf(0xfa.toByte(), 0x7f, 0x80.toByte(), 0x00, 0x01)

        assertContentEquals(
            expectedSnan32Wire,
            cborBytes(CborEncoderConfig(narrowFloats = true)) { float(snan32Only) },
        )
        assertContentEquals(
            expectedSnan32Wire,
            cborBytes(CborEncoderConfig(narrowFloats = false)) { float(snan32Only) },
        )
        assertContentEquals(
            byteArrayOf(0x81.toByte()) + expectedSnan32Wire,
            cborBytes(CborEncoderConfig(narrowFloats = true)) {
                array {
                    float(snan32Only)
                }
            },
        )
        assertContentEquals(
            byteArrayOf(0xa1.toByte(), 0x61, 'k'.code.toByte()) + expectedSnan32Wire,
            cborBytes(CborEncoderConfig(narrowFloats = true)) {
                map {
                    put("k", snan32Only)
                }
            },
        )

        // Signaling binary32 NaN whose top 10 significand bits are 0x001 and low 13 bits are 0 (narrows to binary16 sNaN 0x7c01)
        val snanNarrowable = Float.fromBits(0x7f802000)
        assertContentEquals(
            byteArrayOf(0xf9.toByte(), 0x7c, 0x01),
            cborBytes(CborEncoderConfig(narrowFloats = true)) { float(snanNarrowable) },
        )
        assertContentEquals(
            byteArrayOf(0xfa.toByte(), 0x7f, 0x80.toByte(), 0x20, 0x00),
            cborBytes(CborEncoderConfig(narrowFloats = false)) { float(snanNarrowable) },
        )

        // Finite binary32 narrowing still works as expected
        assertContentEquals(
            byteArrayOf(0xf9.toByte(), 0x3e, 0x00),
            cborBytes(CborEncoderConfig(narrowFloats = true)) { float(1.5f) },
        )
    }

    @Test
    fun `unsized streaming containers preserve locked slices enforce definiteLengthsOnly and support deep nesting`() {
        // Overlong integer `1` (0x18 0x01) and indefinite array `[1, 2]` (0x9f 0x01 0x02 0xff) locked verbatim
        val lockedOverlongOne = Cbor.DEFAULT.decodeFull(byteArrayOf(0x18, 0x01)).lockRawSlice()
        val lockedIndefiniteArr =
            Cbor.DEFAULT.decodeFull(byteArrayOf(0x9f.toByte(), 0x01, 0x02, 0xff.toByte())).lockRawSlice()

        val lockedStreamed =
            cborBytes(CborEncoderConfig.CORE_DETERMINISTIC) {
                map {
                    putArray("b") {
                        item(lockedOverlongOne)
                        map {
                            put("inner", lockedIndefiniteArr)
                        }
                    }
                    put("a", lockedOverlongOne)
                }
            }
        val expectedLocked =
            byteArrayOf(
                0xa2.toByte(),
                // "a": 0x18 0x01
                0x61,
                'a'.code.toByte(),
                0x18,
                0x01,
                // "b": [0x18 0x01, {"inner": [1, 2]_}]
                0x61,
                'b'.code.toByte(),
                0x82.toByte(),
                0x18,
                0x01,
                0xa1.toByte(),
                0x65,
                'i'.code.toByte(),
                'n'.code.toByte(),
                'n'.code.toByte(),
                'e'.code.toByte(),
                'r'.code.toByte(),
                0x9f.toByte(),
                0x01,
                0x02,
                0xff.toByte(),
            )
        assertContentEquals(expectedLocked, lockedStreamed)

        // definiteLengthsOnly must reject nested chunked containers inside unsized array and map
        assertFailsWith<CborException> {
            cborBytes(CborEncoderConfig.CORE_DETERMINISTIC) {
                array {
                    array(chunked = true) {
                        int(1)
                    }
                }
            }
        }
        assertFailsWith<CborException> {
            cborBytes(CborEncoderConfig.CORE_DETERMINISTIC) {
                map {
                    putMap("k", chunked = true) {
                        put("x", 1)
                    }
                }
            }
        }
        assertFailsWith<CborException> {
            cborBytes(CborEncoderConfig.CORE_DETERMINISTIC) {
                array {
                    map(chunked = true) {}
                }
            }
        }

        // >1000 nesting depth in both streaming unsized containers and staged AST items
        val targetDepth = 1100

        fun CborStreamWriter.emitDeepUnsizedArrays(remaining: Int) {
            if (remaining == 0) {
                int(42)
            } else {
                array {
                    emitDeepUnsizedArrays(remaining - 1)
                }
            }
        }

        val deepStreamBytes = cborBytes { emitDeepUnsizedArrays(targetDepth) }
        val deepDecoded = Cbor.decodeFull(deepStreamBytes, CborDecoderConfig(maxNestingDepth = targetDepth + 50))
        var cursor: CborDataItem = deepDecoded
        repeat(targetDepth) {
            cursor = assertIs<CborArray>(cursor).single()
        }
        assertEquals(CborInteger(42), cursor)

        var deepAst: CborDataItem = CborInteger(7)
        repeat(targetDepth) {
            deepAst = CborArray(mutableListOf(deepAst))
        }
        val wrappedDeepAstBytes =
            cborBytes {
                map {
                    put("deep", deepAst)
                }
            }
        val decodedMap =
            assertIs<CborMap>(
                Cbor.decodeFull(wrappedDeepAstBytes, CborDecoderConfig(maxNestingDepth = targetDepth + 50)),
            )
        var astCursor: CborDataItem = decodedMap.getValue(CborTextString("deep"))
        repeat(targetDepth) {
            astCursor = assertIs<CborArray>(astCursor).single()
        }
        assertEquals(CborInteger(7), astCursor)
    }

    @Test
    fun `unsized streaming tape copies ByteArray slices immediately and rolls back failed nested writes`() {
        val scratch = byteArrayOf(0x10, 0x20, 0x30, 0x40)
        val wire =
            cborBytes {
                array {
                    bytes(scratch, 1, 2)
                    scratch.fill(0x7f)

                    assertFailsWith<CborException> {
                        array(size = 2) {
                            int(1)
                        }
                    }
                    assertFailsWith<CborException> {
                        tag(1uL) {
                            // missing enclosed value
                        }
                    }
                    assertFailsWith<IllegalStateException> {
                        array {
                            int(999)
                            throw IllegalStateException("abort nested unsized array")
                        }
                    }
                    map {
                        val mapScratch = byteArrayOf(0xaa.toByte(), 0xbb.toByte())
                        put("bytes", mapScratch)
                        mapScratch.fill(0)
                        assertFailsWith<CborException> {
                            entry("badEntry") {
                                int(1)
                                int(2)
                            }
                        }
                        assertFailsWith<CborException> {
                            putMap("badNested", size = 1) {
                                // missing map entry
                            }
                        }
                        put("ok", 7)
                    }
                }
            }

        val outer = assertIs<CborArray>(Cbor.DEFAULT.decodeFull(wire))
        assertEquals(2, outer.size)
        assertContentEquals(byteArrayOf(0x20, 0x30), assertIs<CborByteString>(outer[0]).toByteArray())
        val innerMap = assertIs<CborMap>(outer[1])
        assertEquals(2, innerMap.size)
        assertContentEquals(byteArrayOf(0xaa.toByte(), 0xbb.toByte()), innerMap.getBytes("bytes"))
        assertEquals(7, innerMap.getInt("ok"))
    }

    @Test
    fun `LongByteBuffer writeCbor flips buffer on success and restores position and mark on failure`() {
        val buf = LongByteBuffer.allocate(64L)
        val returned =
            buf.writeCbor(CborEncoderConfig.CORE_DETERMINISTIC) {
                map {
                    put("status", 200)
                }
            }
        assertTrue(returned === buf)
        assertEquals(0L, buf.position)
        assertEquals(-1L, buf.mark)
        assertTrue(buf.limit > 0L)
        val decoded = assertIs<CborMap>(Cbor.CORE_DETERMINISTIC.decodeFull(buf))
        assertEquals(200, decoded.getInt("status"))

        // Non-zero initial position with mark: flip() sets limit to end of written bytes and resets position/mark
        val prefixed = LongByteBuffer.allocate(64L)
        prefixed.put(byteArrayOf(0x01, 0x02, 0x03, 0x04))
        prefixed.mark()
        assertEquals(4L, prefixed.position)
        assertEquals(4L, prefixed.mark)
        prefixed.writeCbor {
            int(42)
        }
        assertEquals(0L, prefixed.position)
        assertEquals(6L, prefixed.limit)
        assertEquals(-1L, prefixed.mark)
        prefixed.position(4L)
        assertEquals(CborInteger(42), Cbor.DEFAULT.decodeFull(prefixed))

        // Overflow restores position and mark
        val small = LongByteBuffer.allocate(16L)
        small.position(6L)
        small.mark()
        small.position(10L)
        assertFailsWith<CborException> {
            small.writeCbor {
                bytes(ByteArray(32) { 0x55 })
            }
        }
        assertEquals(10L, small.position)
        assertEquals(6L, small.mark)
        assertEquals(16L, small.limit)

        // Mid-stream failure after flushing chunks restores position and mark
        val large = LongByteBuffer.allocate(16_384L)
        large.position(12L)
        large.mark()
        large.position(24L)
        assertFailsWith<CborException> {
            large.writeCbor {
                array(size = 3) {
                    bytes(ByteArray(8_192) { 0x11 })
                    // emit only 1 of 3 declared elements
                }
            }
        }
        assertEquals(24L, large.position)
        assertEquals(12L, large.mark)
        assertEquals(16_384L, large.limit)
    }

    @Test
    fun `CborMapBuilder and CborStreamMapWriter have full key and value parity without leaking local Pair maps or cborValue blocks`() {
        val byteKey = CborByteString(byteArrayOf(0x42))
        val astBytes =
            cborMap {
                // Local Pair map and pure cborValue block must never mutate enclosing builder
                val localMap = mapOf(Pair("ignored", 1), Pair("alsoIgnored", 2))
                val standalone = cborValue { int(999) }
                assertEquals(2, localMap.size)
                assertEquals(CborInteger(999), standalone)

                put("s", "text")
                putNull("sNull")
                putUndefined("sUndef")
                putArray("sArr") {
                    int(42)
                    float(1.5)
                    array { text("nested") }
                }
                putMap("sMap") { put("inner", true) }
                putTag("sTag", 42uL) { text("tagged") }
                entry("sEntry") { int(7) }

                put(1, 10)
                putNull(2)
                putUndefined(3)
                putArray(4) { int(1) }
                putMap(5) { put("k", 2) }
                putTag(6, 10uL) { int(3) }

                put(100L, 200L)
                putNull(101L)
                putUndefined(102L)
                putArray(103L) { bool(false) }
                putMap(104L) { put(1, 2) }
                putTag(105L, 11uL) { text("l") }

                put(200u, 300u)
                putNull(201u)
                putUndefined(202u)
                putArray(203u) { uint(5u) }
                putMap(204u) { put(2u, "u") }
                putTag(205u, 12uL) { uint(6u) }

                put(300uL, 400uL)
                putNull(301uL)
                putUndefined(302uL)
                putArray(303uL) { uint(7uL) }
                putMap(304uL) { put(3uL, "ul") }
                putTag(305uL, 13uL) { uint(8uL) }

                put(byteKey, byteArrayOf(1, 2))
                putNull(CborByteString(byteArrayOf(0x43)))
                putUndefined(CborByteString(byteArrayOf(0x44)))
                putArray(CborByteString(byteArrayOf(0x45))) { text("b") }
                putMap(CborByteString(byteArrayOf(0x46))) { put("b", 1) }
                putTag(CborByteString(byteArrayOf(0x47)), 14uL) { bytes(byteArrayOf(9)) }
            }.encodeToByteArray(Cbor.CORE_DETERMINISTIC)

        val streamBytes =
            cborBytes(CborEncoderConfig.CORE_DETERMINISTIC) {
                map {
                    val localMap = mapOf(Pair("ignored", 1), Pair("alsoIgnored", 2))
                    val standalone = cborValue { int(999) }
                    assertEquals(2, localMap.size)
                    assertEquals(CborInteger(999), standalone)

                    put("s", "text")
                    putNull("sNull")
                    putUndefined("sUndef")
                    putArray("sArr") {
                        int(42)
                        float(1.5)
                        array { text("nested") }
                    }
                    putMap("sMap") { put("inner", true) }
                    putTag("sTag", 42uL) { text("tagged") }
                    entry("sEntry") { int(7) }

                    put(1, 10)
                    putNull(2)
                    putUndefined(3)
                    putArray(4) { int(1) }
                    putMap(5) { put("k", 2) }
                    putTag(6, 10uL) { int(3) }

                    put(100L, 200L)
                    putNull(101L)
                    putUndefined(102L)
                    putArray(103L) { bool(false) }
                    putMap(104L) { put(1, 2) }
                    putTag(105L, 11uL) { text("l") }

                    put(200u, 300u)
                    putNull(201u)
                    putUndefined(202u)
                    putArray(203u) { uint(5u) }
                    putMap(204u) { put(2u, "u") }
                    putTag(205u, 12uL) { uint(6u) }

                    put(300uL, 400uL)
                    putNull(301uL)
                    putUndefined(302uL)
                    putArray(303uL) { uint(7uL) }
                    putMap(304uL) { put(3uL, "ul") }
                    putTag(305uL, 13uL) { uint(8uL) }

                    put(byteKey, byteArrayOf(1, 2))
                    putNull(CborByteString(byteArrayOf(0x43)))
                    putUndefined(CborByteString(byteArrayOf(0x44)))
                    putArray(CborByteString(byteArrayOf(0x45))) { text("b") }
                    putMap(CborByteString(byteArrayOf(0x46))) { put("b", 1) }
                    putTag(CborByteString(byteArrayOf(0x47)), 14uL) { bytes(byteArrayOf(9)) }
                }
            }

        assertContentEquals(astBytes, streamBytes)
        val decoded = assertIs<CborMap>(Cbor.CORE_DETERMINISTIC.decodeFull(streamBytes))
        assertFalse(decoded.containsKey(CborTextString("ignored")))
        assertFalse(decoded.containsKey(CborTextString("alsoIgnored")))
        assertEquals(37, decoded.size)
    }
}
