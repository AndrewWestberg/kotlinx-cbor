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
                "aa" to 1
                "b" to 2
                "a" to 3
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
                "a" to "short-text"
                1000 to "three-byte-uint"
            }
        assertEquals(listOf<CborDataItem>(CborInteger(1000), CborTextString("a")), coreMixed.keys.toList())

        val lengthFirstMixed =
            cborMap(sortOrder = CanonicalSortOrder.LENGTH_FIRST) {
                "a" to "short-text"
                1000 to "three-byte-uint"
            }
        assertEquals(listOf<CborDataItem>(CborTextString("a"), CborInteger(1000)), lengthFirstMixed.keys.toList())

        val nonCanonical =
            cborMap(canonical = false) {
                "zz" to 1
                "a" to 2
                "mm" to 3
            }
        assertFalse(nonCanonical.chunked)
        assertEquals(
            listOf<CborDataItem>(CborTextString("zz"), CborTextString("a"), CborTextString("mm")),
            nonCanonical.keys.toList(),
        )

        val chunked =
            cborMap(chunked = true) {
                "second" to 2
                "first" to 1
            }
        assertTrue(chunked.chunked)
        assertEquals(listOf<CborDataItem>(CborTextString("second"), CborTextString("first")), chunked.keys.toList())
        val chunkedWire = chunked.encodeToByteArray()
        assertEquals(0xbf.toByte(), chunkedWire.first())
        assertEquals(0xff.toByte(), chunkedWire.last())

        assertFailsWith<IllegalArgumentException> {
            cborMap(canonical = true, chunked = true) {
                "a" to 1
            }
        }
    }

    @Test
    fun `CborMapBuilder infix to and nested container helpers round-trip all key and value types`() {
        val now = Instant.parse("2026-06-15T12:30:45Z")
        val endpoint = URI.create("https://example.com/cbor")
        val ratio = CborRational.of(3L, 4L)
        val hugeInt = BigInteger.ONE.shiftLeft(80).add(BigInteger.valueOf(7L))

        val built =
            cborMap(canonical = false, tag = tag(55799uL)) {
                "nullKey" to null
                "nullExplicit" to nullValue
                "undefExplicit" to undefinedValue
                "bool" to true
                "byte" to 7.toByte()
                "short" to 300.toShort()
                "int" to -42
                "long" to 9_000_000_000L
                "ubyte" to 250u.toUByte()
                "ushort" to 65000u.toUShort()
                "uint" to 4_000_000_000u
                "ulong" to ULong.MAX_VALUE
                "float" to 1.5f
                "double" to 3.25
                "bigint" to hugeInt
                "string" to "hello"
                "bytes" to byteArrayOf(0x01, 0x02, 0x03)
                "instant" to now
                "uri" to endpoint
                "rational" to ratio
                1 to "int-key"
                2L to 99L
                3u to true
                ULong.MAX_VALUE to "max-ulong-key"
                CborByteString(byteArrayOf(0xaa.toByte())) to hex("deadbeef")
                "nestedArray" to
                    array {
                        +"alpha"
                        +true
                        +42u
                        +ULong.MAX_VALUE
                        +BigInteger.valueOf(-100L)
                        +byteArrayOf(9, 8)
                        +now
                        +endpoint
                        +ratio
                        +nullValue
                        +undefinedValue
                    }
                "nestedMap" to
                    map(sortOrder = CanonicalSortOrder.CORE_DETERMINISTIC) {
                        "bb" to 2
                        "a" to 1
                    }
                "taggedVal" to
                    tagged(42uL) {
                        text("payload")
                    }
                "embeddedVal" to
                    embedded {
                        map {
                            "inner" to 123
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
    fun `CborMapBuilder mixes deferred to entries with put putAll and putUnsignedKey deterministically`() {
        val map =
            cborMap(canonical = false) {
                "a" to 1
                put("a", 2)
                "b" to 10
                add(CborTextString("c") to CborInteger(30))
                putAll(listOf(CborTextString("d") to CborInteger(40), CborTextString("e") to CborInteger(50)))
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
    fun `cborArray supports definite chunked unaryPlus and nested builders`() {
        val arr =
            cborArray(chunked = true, tag = tag(99L)) {
                +"one"
                +false
                +10u.toUByte()
                +500u.toUShort()
                +1000u
                +2000uL
                +int(-7)
                +float16(0.5)
                addArray {
                    add(1)
                    add(2)
                }
                addMap {
                    "k" to "v"
                }
                addNull()
                addUndefined()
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
                    "zz" to 1
                    "a" to
                        array {
                            int(-5)
                            uint(42uL)
                            text("stream")
                            bytes(byteArrayOf(0xaa.toByte(), 0xbb.toByte()))
                            bool(true)
                            nullValue()
                            float(1.5)
                        }
                    "tagged" to
                        tag(0uL) {
                            text("2026-01-01T00:00:00Z")
                        }
                    "sized" to
                        map(size = 2) {
                            1 to "one"
                            2L to true
                        }
                }
            }

        val astEquivalent =
            cborMap {
                "zz" to 1
                "a" to
                    array {
                        add(-5)
                        add(42uL)
                        add("stream")
                        add(byteArrayOf(0xaa.toByte(), 0xbb.toByte()))
                        add(true)
                        addNull()
                        add(float16(1.5))
                    }
                "tagged" to
                    tagged(0uL) {
                        text("2026-01-01T00:00:00Z")
                    }
                "sized" to
                    map {
                        1 to "one"
                        2L to true
                    }
            }.encodeToByteArray(Cbor.CORE_DETERMINISTIC)

        assertContentEquals(astEquivalent, streamed)

        val buf = LongByteBuffer.allocate(128L)
        buf.writeCbor {
            array(chunked = true) {
                text("chunk-1")
                map(chunked = true) {
                    10u to "ten"
                    20uL to 99uL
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
            "alpha" to 1
            10u to "uint-after-string"
            -7 to true
            ULong.MAX_VALUE to "ulong-max"
            byteKey1 to CborInteger(99L)
            entry("blockText") { int(2) }
            entry(42L) { text("blockLong") }
            entry(byteKey2) { bool(false) }
            20uL to 30uL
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
                    "k" to snan32Only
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
                    "b" to
                        array {
                            item(lockedOverlongOne)
                            map {
                                "inner" to lockedIndefiniteArr
                            }
                        }
                    "a" to lockedOverlongOne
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
                    "k" to
                        map(chunked = true) {
                            "x" to 1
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
                    "deep" to deepAst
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
                        "bytes" to mapScratch
                        mapScratch.fill(0)
                        assertFailsWith<CborException> {
                            entry("badEntry") {
                                int(1)
                                int(2)
                            }
                        }
                        assertFailsWith<CborException> {
                            "badNested" to
                                map(size = 1) {
                                    // missing map entry
                                }
                        }
                        "ok" to 7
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
                    "status" to 200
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
    fun `CborMapBuilder prunes nested deferred to pairs in CborMap fromEntries and CborArray subtrees`() {
        val dupMap =
            cborMap(canonical = false) {
                "dupNested" to
                    CborMap.fromEntries(
                        listOf(
                            "x" to 1,
                            "x" to 2,
                            "y" to 3,
                        ),
                        preserveEntryOrder = true,
                        allowDuplicateKeys = true,
                    )
                "arrNested" to
                    CborArray(
                        mutableListOf(
                            CborMap.fromEntries(
                                listOf("insideArray" to "keptInInnerOnly"),
                            ),
                        ),
                    )
                CborMap.fromEntries(listOf("insideKey" to 9)) to "mapAsKey"
            }

        assertEquals(3, dupMap.size)
        assertFalse(dupMap.containsKey(CborTextString("x")))
        assertFalse(dupMap.containsKey(CborTextString("y")))
        assertFalse(dupMap.containsKey(CborTextString("insideArray")))
        assertFalse(dupMap.containsKey(CborTextString("insideKey")))

        val nestedDup = assertIs<CborMap>(dupMap[CborTextString("dupNested")])
        assertEquals(
            listOf(
                CborTextString("x") to CborInteger(1),
                CborTextString("x") to CborInteger(2),
                CborTextString("y") to CborInteger(3),
            ),
            nestedDup.entryPairs,
        )

        val canonicalPruned =
            cborMap {
                "nested" to CborMap.fromEntries(listOf("x" to 1, "y" to 2))
                "arrNested" to
                    CborArray(
                        mutableListOf(
                            CborMap.fromEntries(listOf("insideArray" to "keptInInnerOnly")),
                        ),
                    )
                CborMap.fromEntries(listOf("insideKey" to 9)) to "mapAsKey"
            }
        assertEquals(3, canonicalPruned.size)
        assertFalse(canonicalPruned.containsKey(CborTextString("x")))
        assertFalse(canonicalPruned.containsKey(CborTextString("y")))
        assertFalse(canonicalPruned.containsKey(CborTextString("insideArray")))
        assertFalse(canonicalPruned.containsKey(CborTextString("insideKey")))

        // Verify put, add, and putAll also prune nested subtrees without losing prior deferred entries
        val mixedStaged =
            cborMap(canonical = false) {
                "before" to 0
                put("viaPut", CborMap.fromEntries(listOf("p" to 1)))
                "middle" to 10
                add(Pair(CborTextString("viaAdd"), CborMap.fromEntries(listOf("q" to 2))))
                "beforePutAll" to 20
                putAll(listOf("viaPutAll" to CborMap.fromEntries(listOf("r" to 3))))
                "beforeMapPutAll" to 30
                putAll(mapOf(CborTextString("viaMap") to CborMap.fromEntries(listOf("s" to 4))))
            }
        assertEquals(
            listOf(
                CborTextString("before"),
                CborTextString("viaPut"),
                CborTextString("middle"),
                CborTextString("viaAdd"),
                CborTextString("beforePutAll"),
                CborTextString("viaPutAll"),
                CborTextString("beforeMapPutAll"),
                CborTextString("viaMap"),
            ),
            mixedStaged.keys.toList(),
        )

        // Single-match rule: identical key/value instances used in both outer map and nested map must preserve outer entry
        val sharedKey = CborTextString("shared")
        val sharedVal = CborInteger(42)
        val singleMatchMap =
            cborMap(canonical = false) {
                sharedKey to sharedVal
                val sub = CborMap.fromEntries(listOf(sharedKey to sharedVal))
                "sub1" to sub
                "sub2" to sub
            }
        assertEquals(3, singleMatchMap.size)
        assertEquals(sharedVal, singleMatchMap[sharedKey])
        assertEquals(sharedVal, assertIs<CborMap>(singleMatchMap[CborTextString("sub1")])[sharedKey])
        assertEquals(sharedVal, assertIs<CborMap>(singleMatchMap[CborTextString("sub2")])[sharedKey])
    }
}
