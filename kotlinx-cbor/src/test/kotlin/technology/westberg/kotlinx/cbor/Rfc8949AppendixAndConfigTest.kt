package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalComparator
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import technology.westberg.kotlinx.cbor.canonical.CoreDeterministicComparator
import technology.westberg.kotlinx.cbor.canonical.canonicalMapOf
import technology.westberg.kotlinx.cbor.canonical.coreDeterministicMapOf
import technology.westberg.kotlinx.cbor.dsl.cborMap
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.decodeEmbeddedCborSequence
import technology.westberg.kotlinx.cbor.model.outermostTag
import technology.westberg.kotlinx.cbor.model.toBigInteger
import technology.westberg.kotlinx.cbor.model.toDiagnosticNotation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.lang.foreign.Arena
import java.math.BigInteger
import java.nio.ByteBuffer
import java.util.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Rfc8949AppendixAndConfigTest {
    @Test
    fun `RFC 8949 Appendix A all diagnostic examples round-trip and canonicalize`(): Unit =
        runBlocking {
            assertEquals(81, Rfc8949TestVectors.APPENDIX_A.size)
            for (vector in Rfc8949TestVectors.APPENDIX_A) {
                val rawBytes = vector.hex.hexToByteArray()

                // 1. Synchronous decodeFull matches streaming CborChannel and CborParser
                val item = decodeAcrossBufferAndStreaming(rawBytes)

                // 2. Wire-preserving default re-encoding
                assertEquals(vector.hex, Cbor.encodeToByteArray(item, CborEncoderConfig.DEFAULT).toHexString())
                assertEquals(vector.hex, Cbor.rawBytesOrNull(item)?.toHexString())

                // 3. Diagnostic notation formatting (RFC 8949 Section 8 indicator-free)
                assertEquals(
                    vector.diagnostic,
                    item.toDiagnosticNotation(encodingIndicators = false),
                    "Diagnostic mismatch for ${vector.hex}",
                )

                // 4. Core Deterministic encoding (RFC 8949 Section 4.2.1)
                val deterministicBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(item)
                assertEquals(
                    vector.deterministicHex,
                    deterministicBytes.toHexString(),
                    "Core deterministic mismatch for ${vector.hex}",
                )

                // 5. Core Deterministic output passes CORE_DETERMINISTIC strict decoder validation across buffer & streaming
                val strictDecoded = decodeAcrossBufferAndStreaming(deterministicBytes, CborDecoderConfig.CORE_DETERMINISTIC)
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
                val copiedBytes = tokenOutPipe.drainToByteArray()
                tokenProducer.await()
                tokenCopier.await()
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
                val genDeterministicBytes = genPipe.drainToByteArray()
                genJob.await()
                assertEquals(
                    vector.deterministicHex,
                    genDeterministicBytes.toHexString(),
                    "Bounded CborGenerator CORE_DETERMINISTIC mismatch for ${vector.hex}",
                )
            }
        }

    @Test
    fun `RFC 8949 Appendix F1 too much data rejected by decodeFull and prefix-decoded by decodeFirst`(): Unit =
        runBlocking {
            val padPrefix = byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte())
            for ((hex, expectedPrefixLen) in Rfc8949TestVectors.APPENDIX_F1_TOO_MUCH_DATA) {
                val bytes = hex.hexToByteArray()
                assertRejectedAcrossBufferAndStreaming(bytes, checkTokenStream = false, label = hex)

                val ex = assertFailsWith<CborException> { Cbor.decodeFull(bytes) }
                assertEquals(expectedPrefixLen, ex.offset)

                val parserEx =
                    assertFailsWith<CborException> {
                        CborParser.fromBytes(bytes).use { it.readDataItemFullBlocking() }
                    }
                assertEquals(expectedPrefixLen, parserEx.offset)

                val padded = padPrefix + bytes
                val fullLbb = LongByteBuffer.wrap(padded).apply { position(3L) }
                val fullLbbEx = assertFailsWith<CborException> { Cbor.decodeFull(fullLbb) }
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
                    val bbEx = assertFailsWith<CborException> { Cbor.decodeFull(candidate) }
                    assertEquals(expectedPrefixLen, bbEx.offset)
                    assertEquals(3, candidate.position())
                }

                val firstResult = Cbor.decodeFirst(bytes)
                assertEquals(expectedPrefixLen, firstResult.bytesConsumed)

                val lbb = LongByteBuffer.wrap(bytes)
                assertEquals(firstResult.item, Cbor.decodeFirst(lbb))
                assertEquals(expectedPrefixLen, lbb.position())
                assertTrue(lbb.hasRemaining())

                val bb = ByteBuffer.wrap(bytes)
                assertEquals(firstResult.item, Cbor.decodeFirst(bb))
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
    fun `RFC 8949 Appendix F2 and F3 truncated and syntax error vectors are rejected`(): Unit =
        runBlocking {
            val pad = byteArrayOf(0xaa.toByte(), 0xbb.toByte())
            for (hex in Rfc8949TestVectors.APPENDIX_F2_TRUNCATED) {
                val raw = if (hex.isEmpty()) ByteArray(0) else hex.hexToByteArray()
                assertRejectedAcrossBufferAndStreaming(raw, label = hex)

                val padded = pad + raw
                val lbb = LongByteBuffer.wrap(padded).apply { position(2L) }
                assertFailsWith<CborException> { Cbor.decodeFirst(lbb) }
                assertEquals(2L, lbb.position())
                assertFailsWith<CborException> { Cbor.decodeLazyFull(lbb) }
                assertEquals(2L, lbb.position())
                if (raw.isNotEmpty()) {
                    assertFailsWith<CborException> { Cbor.decodeSequence(lbb) }
                    assertEquals(2L, lbb.position())
                }
                val roBb = ByteBuffer.wrap(padded, 2, raw.size).asReadOnlyBuffer()
                assertFailsWith<CborException> { Cbor.decodeFirst(roBb) }
                assertEquals(2, roBb.position())
                assertFailsWith<CborException> { Cbor.decodeLazyFull(roBb) }
                assertEquals(2, roBb.position())

                val directTruncBb =
                    ByteBuffer.allocateDirect(padded.size).apply {
                        put(padded)
                        flip()
                        position(2)
                    }
                assertFailsWith<CborException> { Cbor.decodeLazyFull(directTruncBb) }
                assertEquals(2, directTruncBb.position())
            }

            for (hex in Rfc8949TestVectors.APPENDIX_F3_MALFORMED) {
                val raw = hex.hexToByteArray()
                assertRejectedAcrossBufferAndStreaming(raw, label = hex)

                val padded = pad + raw
                val lbb = LongByteBuffer.wrap(padded).apply { position(2L) }
                assertFailsWith<CborException> { Cbor.decodeFirst(lbb) }
                assertEquals(2L, lbb.position())
                assertFailsWith<CborException> { Cbor.decodeLazyFull(lbb) }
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
                assertFailsWith<CborException> { Cbor.decodeLazyFull(directBb) }
                assertEquals(2, directBb.position())
                assertFailsWith<CborException> { Cbor.decodeFirst(directBb) }
                assertEquals(2, directBb.position())
            }
        }

    @Test
    fun `Tag 2 and Tag 3 bignums round-trip canonicalize and enforce RFC 8949 section 3_4_3 edge cases`(): Unit =
        runBlocking {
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
                val decoded = decodeAcrossBufferAndStreaming(wire, CborDecoderConfig.CORE_DETERMINISTIC)
                assertEquals(value, decoded.toBigInteger())
                assertEquals(value, CborBignum.decode(decoded, requireMinimal = true))
            }

            // Basic 64-bit integers via CborInteger.fromBigInteger and CborBignum.encode(preferBasicInteger=true)
            assertIs<CborInteger>(CborInteger.fromBigInteger(BigInteger.valueOf(42)))
            assertIs<CborByteString>(CborInteger.fromBigInteger(twoPow64))
            assertEquals(twoPow64, CborInteger.fromBigInteger(twoPow64).toBigInteger())

            // RFC 8949 Section 3.4.3 non-minimal edge bignums (empty 2(h'')==0 / 3(h'')==-1, leading zeros, <=64-bit):
            // accepted by generic DEFAULT and STRICT (validateBignumTags=true, requirePreferredSerialization=false),
            // rejected by preferred-serialization and deterministic decoders, and normalized by deterministic encoders
            val nonMinimalEdgeBignums: List<Triple<String, BigInteger, String>> =
                listOf(
                    Triple("c240", BigInteger.ZERO, "00"),
                    Triple("c340", BigInteger.valueOf(-1L), "20"),
                    Triple("c24100", BigInteger.ZERO, "00"),
                    Triple("c34100", BigInteger.valueOf(-1L), "20"),
                    Triple("c24105", BigInteger.valueOf(5L), "05"),
                    Triple("c248ffffffffffffffff", CborInteger.MAX_VALUE, "1bffffffffffffffff"),
                    Triple("c348ffffffffffffffff", CborInteger.MIN_VALUE, "3bffffffffffffffff"),
                    Triple("c24a00010000000000000000", twoPow64, "c249010000000000000000"),
                    Triple("c34a00010000000000000000", negBoundary, "c349010000000000000000"),
                    Triple("c25f40ff", BigInteger.ZERO, "00"),
                    Triple("c35f40ff", BigInteger.valueOf(-1L), "20"),
                    Triple("c25f410049010000000000000000ff", twoPow64, "c249010000000000000000"),
                )

            for ((wireHex, expectedValue, expectedDeterministicHex) in nonMinimalEdgeBignums) {
                val wireBytes = wireHex.hexToByteArray()

                val looseItem = decodeAcrossBufferAndStreaming(wireBytes, CborDecoderConfig.DEFAULT)
                val strictItem = decodeAcrossBufferAndStreaming(wireBytes, CborDecoderConfig.STRICT)
                assertEquals(looseItem, strictItem, "DEFAULT vs STRICT mismatch for $wireHex")
                assertEquals(expectedValue, CborBignum.decode(looseItem, requireMinimal = false), "Mismatch for $wireHex")
                assertEquals(expectedValue, CborBignum.decodeOrNull(looseItem), "decodeOrNull mismatch for $wireHex")
                assertFailsWith<CborException>("Expected requireMinimal=true failure for $wireHex") {
                    CborBignum.decode(looseItem, requireMinimal = true)
                }

                for (preferredCfg in listOf(
                    CborDecoderConfig.CORE_DETERMINISTIC,
                    CborDecoderConfig.LENGTH_FIRST_CANONICAL,
                    CborDecoderConfig(requirePreferredSerialization = true),
                )) {
                    assertRejectedAcrossBufferAndStreaming(wireBytes, preferredCfg, label = "$wireHex ($preferredCfg)")
                }

                assertEquals(expectedDeterministicHex, Cbor.CORE_DETERMINISTIC.encodeToByteArray(looseItem).toHexString())
                assertEquals(expectedDeterministicHex, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(looseItem).toHexString())
                assertEquals(
                    expectedDeterministicHex,
                    CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                        writeDataItemBlocking(looseItem)
                    }.toHexString(),
                )
            }

            // Streaming CborGenerator direct Tag 2 / Tag 3 empty byte string writes also collapse in CORE_DETERMINISTIC
            assertEquals(
                "00",
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                    writeTagBlocking(2)
                    writeByteStringBlocking(ByteArray(0))
                }.toHexString(),
            )
            assertEquals(
                "20",
                CborGenerator.toByteArray(CborEncoderConfig.CORE_DETERMINISTIC) {
                    writeTagBlocking(3)
                    writeByteStringBlocking(ByteArray(0))
                }.toHexString(),
            )

            // Chunked >64-bit bignums without leading zeros are valid in generic & STRICT (allowIndefiniteLength=true),
            // rejected by requireMinimal=true and deterministic decoders, and collapsed to definite bignums by deterministic encoders
            for ((chunkedHex, expectedValue, expectedDetHex) in listOf(
                Triple("c25f4101480000000000000000ff", twoPow64, "c249010000000000000000"),
                Triple("c35f4101480000000000000000ff", negBoundary, "c349010000000000000000"),
                Triple(Cbor.DEFAULT.encodeToByteArray(CborBignum.encodeChunked(twoPow64, maxChunkBytes = 4)).toHexString(), twoPow64, "c249010000000000000000"),
            )) {
                val raw = chunkedHex.hexToByteArray()
                val fromDefault = decodeAcrossBufferAndStreaming(raw, CborDecoderConfig.DEFAULT)
                val fromStrict = decodeAcrossBufferAndStreaming(raw, CborDecoderConfig.STRICT)
                assertEquals(fromDefault, fromStrict)
                assertEquals(expectedValue, CborBignum.decode(fromDefault, requireMinimal = false))
                assertFailsWith<CborException> { CborBignum.decode(fromDefault, requireMinimal = true) }
                assertRejectedAcrossBufferAndStreaming(raw, CborDecoderConfig.CORE_DETERMINISTIC, label = chunkedHex)
                assertRejectedAcrossBufferAndStreaming(raw, CborDecoderConfig.LENGTH_FIRST_CANONICAL, label = chunkedHex)
                assertEquals(expectedDetHex, Cbor.CORE_DETERMINISTIC.encodeToByteArray(fromDefault).toHexString())
            }

            // Tag 2 / Tag 3 enclosing any tag or non-byte-string item is invalid CBOR per RFC 8949 section 5.2
            for (wrongPayloadHex in listOf(
                "c200",
                "c320",
                "c260",
                "c380",
                "c2d9d9f700", // 2(55799(0))
                "c2c060", // 2(0(""))
                "c3c249010000000000000000", // 3(2(2^64))
                "c2c24105", // 2(2(h'05'))
            )) {
                val badBytes = wrongPayloadHex.hexToByteArray()
                for (cfg in listOf(
                    CborDecoderConfig.STRICT,
                    CborDecoderConfig.CORE_DETERMINISTIC,
                    CborDecoderConfig.LENGTH_FIRST_CANONICAL,
                    CborDecoderConfig(requirePreferredSerialization = true),
                )) {
                    assertRejectedAcrossBufferAndStreaming(badBytes, cfg, label = "$wrongPayloadHex ($cfg)")
                }
            }
        }

    @Test
    fun `Core Deterministic vs Length-First Canonical map ordering matches RFC 8949 sections 4_2_1 and 4_2_3`() {
        val entries = Rfc8949TestVectors.canonicalOrderInputKeys()
        val expectedBytewise = Rfc8949TestVectors.expectedCoreDeterministicKeys()
        val expectedLengthFirst = Rfc8949TestVectors.expectedLengthFirstKeys()

        val rawMap = LinkedHashMap<CborDataItem, CborDataItem>()
        for ((idx, key) in entries.withIndex()) {
            rawMap[key] = CborInteger(idx.toLong())
        }
        val mapItem = CborMap(rawMap)

        val coreBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(mapItem)
        val coreDecoded = Cbor.CORE_DETERMINISTIC.decodeFull(coreBytes) as CborMap
        assertEquals(expectedBytewise, coreDecoded.keys.toList())

        val lengthFirstBytes = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(mapItem)
        val lengthFirstDecoded = Cbor.LENGTH_FIRST_CANONICAL.decodeFull(lengthFirstBytes) as CborMap
        assertEquals(expectedLengthFirst, lengthFirstDecoded.keys.toList())

        // Cross-mode map order validation rejects out-of-order encodings
        assertFailsWith<CborException> {
            Cbor.CORE_DETERMINISTIC.decodeFull(lengthFirstBytes)
        }
        assertFailsWith<CborException> {
            Cbor.LENGTH_FIRST_CANONICAL.decodeFull(coreBytes)
        }

        // CanonicalMap and KTX helpers match both orders
        val coreTree = coreDeterministicMapOf(*entries.map { it to CborInteger(1) }.toTypedArray())
        assertEquals(expectedBytewise, coreTree.keys.toList())
        val lenTree = canonicalMapOf(*entries.map { it to CborInteger(1) }.toTypedArray())
        assertEquals(expectedLengthFirst, lenTree.keys.toList())
        val ktxCore =
            cborMap(sortOrder = CanonicalSortOrder.CORE_DETERMINISTIC) {
                for (k in entries) put(k, CborInteger(1))
            }
        assertEquals(expectedBytewise, ktxCore.keys.toList())
    }

    @Test
    fun `RFC 8949 section 4_1 preferred serialization and section 4_2_1 definite-length guards hold across codecs`(): Unit =
        runBlocking {
            val strictPreferred = CborDecoderConfig(requirePreferredSerialization = true)

            // Non-preferred widths across all major types 0..7 and float widths rejected across buffer and streaming decoders
            val nonPreferredVectors =
                listOf(
                    // Major Type 0 (unsigned integers)
                    "1800",
                    "1817",
                    "190018",
                    "1900ff",
                    "1a00000100",
                    "1a0000ffff",
                    "1b0000000000010000",
                    "1b00000000ffffffff",
                    // Major Type 1 (negative integers)
                    "3800",
                    "3817",
                    "390018",
                    "3900ff",
                    "3a0000ffff",
                    "3b00000000ffffffff",
                    // Major Type 2 & 3 (byte and text string lengths)
                    "5800",
                    "590001aa",
                    "7800",
                    "79000161",
                    // Major Type 4 & 5 (array and map lengths)
                    "9800",
                    "99000100",
                    "b800",
                    "b900010001",
                    // Major Type 6 (tag numbers)
                    "d80000",
                    "d81700",
                    "d9001800",
                    "da0000ffff00",
                    "db00000000ffffffff00",
                    // Major Type 7 (floats representable in narrower IEEE 754 binary16 / binary32 widths)
                    "fa00000000", // +0.0 as float32 instead of f90000
                    "fa80000000", // -0.0 as float32 instead of f98000
                    "fb0000000000000000", // +0.0 as float64 instead of f90000
                    "fb8000000000000000", // -0.0 as float64 instead of f98000
                    "fa3fc00000", // 1.5 as float32 instead of f93e00
                    "fb3ff8000000000000", // 1.5 as float64 instead of f93e00
                    "fa33800000", // binary16 subnormal 2^-24 as float32 instead of f90001
                    "fb3e70000000000000", // binary16 subnormal 2^-24 as float64 instead of f90001
                    "fb40f86a0000000000", // 100000.0 as float64 instead of float32 fa47c35000
                    "fa7f800000", // Infinity as float32 instead of f97c00
                    "fb7ff0000000000000", // Infinity as float64 instead of f97c00
                    "faff800000", // -Infinity as float32 instead of f9fc00
                    "fbfff0000000000000", // -Infinity as float64 instead of f9fc00
                    "fa7fc00000", // NaN as float32 instead of f97e00
                    "fb7ff8000000000000", // NaN as float64 instead of f97e00
                )
            for (nonPreferredHex in nonPreferredVectors) {
                assertRejectedAcrossBufferAndStreaming(
                    nonPreferredHex.hexToByteArray(),
                    strictPreferred,
                    label = nonPreferredHex,
                )
            }

            // Minimal boundary encodings succeed across buffer and streaming decoders under requirePreferredSerialization = true
            val preferredBoundaries =
                listOf(
                    "17",
                    "1818",
                    "18ff",
                    "190100",
                    "19ffff",
                    "1a00010000",
                    "1affffffff",
                    "1b0000000100000000",
                    "37",
                    "3818",
                    "38ff",
                    "390100",
                    "39ffff",
                    "3a00010000",
                    "3affffffff",
                    "3b0000000100000000",
                    "40",
                    "60",
                    "80",
                    "a0",
                    "d700",
                    "d81800",
                    "f0",
                    "f820",
                    "f8ff",
                    "f90000",
                    "f98000",
                    "f90001",
                    "f93e00",
                    "fa47c35000",
                    "fb3ff199999999999a",
                    "f97c00",
                    "f9fc00",
                    "f97e00",
                )
            for (preferredHex in preferredBoundaries) {
                decodeAcrossBufferAndStreaming(preferredHex.hexToByteArray(), strictPreferred)
            }

            // IEEE 754 binary32/binary64 subnormals and binary16 overflow/underflow boundaries (10 preferred vectors)
            val preferredFloatSubnormalsAndBoundaries =
                listOf(
                    "fa00000001", // smallest positive binary32 subnormal (2^-149)
                    "fa007fffff", // largest positive binary32 subnormal ((2^23 - 1) * 2^-149)
                    "fa80000001", // smallest magnitude negative binary32 subnormal (-2^-149)
                    "fb0000000000000001", // smallest positive binary64 subnormal (2^-1074)
                    "fb000fffffffffffff", // largest positive binary64 subnormal ((2^52 - 1) * 2^-1074)
                    "fb8000000000000001", // smallest magnitude negative binary64 subnormal (-2^-1074)
                    "fa477ff000", // binary16 overflow boundary (+65520.0)
                    "fac77ff000", // binary16 overflow boundary (-65520.0)
                    "fa33000000", // binary16 underflow boundary (+2^-25)
                    "fab3000000", // binary16 underflow boundary (-2^-25)
                )
            val narrowFloatEncoder = CborEncoderConfig(narrowFloats = true)
            for (preferredHex in preferredFloatSubnormalsAndBoundaries) {
                val raw = preferredHex.hexToByteArray()
                val decodedDefault = decodeAcrossBufferAndStreaming(raw, CborDecoderConfig.DEFAULT)
                val decodedPreferred = decodeAcrossBufferAndStreaming(raw, strictPreferred)
                val decodedCore = decodeAcrossBufferAndStreaming(raw, CborDecoderConfig.CORE_DETERMINISTIC)
                assertEquals(decodedDefault, decodedPreferred, "DEFAULT vs preferred mismatch for $preferredHex")
                assertEquals(decodedDefault, decodedCore, "DEFAULT vs CORE_DETERMINISTIC mismatch for $preferredHex")
                assertEquals(
                    preferredHex,
                    Cbor.encodeToByteArray(decodedDefault, narrowFloatEncoder).toHexString(),
                    "narrowFloats=true re-encode mismatch for $preferredHex",
                )
                assertEquals(
                    preferredHex,
                    Cbor.CORE_DETERMINISTIC.encodeToByteArray(decodedDefault).toHexString(),
                    "CORE_DETERMINISTIC re-encode mismatch for $preferredHex",
                )
            }

            // Non-preferred float64 encodings of binary32 subnormals and binary16 overflow/underflow boundaries (7 vectors)
            val nonPreferredFloat64ToMinimal =
                listOf(
                    "fb36a0000000000000" to "fa00000001", // +2^-149 as float64 instead of binary32 subnormal
                    "fb380fffffc0000000" to "fa007fffff", // +(2^23 - 1) * 2^-149 as float64 instead of binary32 subnormal
                    "fbb6a0000000000000" to "fa80000001", // -2^-149 as float64 instead of binary32 subnormal
                    "fb40effe0000000000" to "fa477ff000", // +65520.0 as float64 instead of binary32
                    "fbc0effe0000000000" to "fac77ff000", // -65520.0 as float64 instead of binary32
                    "fb3e60000000000000" to "fa33000000", // +2^-25 as float64 instead of binary32
                    "fbbe60000000000000" to "fab3000000", // -2^-25 as float64 instead of binary32
                )
            for ((nonPreferredHex, expectedMinimalHex) in nonPreferredFloat64ToMinimal) {
                val raw = nonPreferredHex.hexToByteArray()
                assertRejectedAcrossBufferAndStreaming(raw, strictPreferred, label = "$nonPreferredHex (preferred)")
                assertRejectedAcrossBufferAndStreaming(
                    raw,
                    CborDecoderConfig.CORE_DETERMINISTIC,
                    label = "$nonPreferredHex (CORE_DETERMINISTIC)",
                )
                val decodedDefault = decodeAcrossBufferAndStreaming(raw, CborDecoderConfig.DEFAULT)
                assertEquals(
                    expectedMinimalHex,
                    Cbor.encodeToByteArray(decodedDefault, narrowFloatEncoder).toHexString(),
                    "narrowFloats=true narrowing mismatch for $nonPreferredHex",
                )
                assertEquals(
                    expectedMinimalHex,
                    Cbor.CORE_DETERMINISTIC.encodeToByteArray(decodedDefault).toHexString(),
                    "CORE_DETERMINISTIC narrowing mismatch for $nonPreferredHex",
                )
            }

            // Indefinite-length rejection on decoder when allowIndefiniteLength = false
            val noIndefinite = CborDecoderConfig(allowIndefiniteLength = false)
            for (indefHex in listOf("5f4100ff", "7f6161ff", "9f01ff", "bf616101ff")) {
                assertRejectedAcrossBufferAndStreaming(indefHex.hexToByteArray(), noIndefinite, label = indefHex)
            }

            // RFC 8949 Section 4.2.1 definiteLengthsOnly guards on CborGenerator (both blocking and suspend APIs)
            for (definiteCfg in listOf(
                CborEncoderConfig.CORE_DETERMINISTIC,
                CborEncoderConfig.LENGTH_FIRST_CANONICAL,
                CborEncoderConfig(definiteLengthsOnly = true),
            )) {
                assertFailsWith<CborException> {
                    CborGenerator.toByteArray(definiteCfg) { writeStartIndefiniteByteStringBlocking() }
                }
                assertFailsWith<CborException> {
                    CborGenerator.toByteArray(definiteCfg) { writeStartIndefiniteTextStringBlocking() }
                }
                assertFailsWith<CborException> {
                    CborGenerator.toByteArray(definiteCfg) { writeStartIndefiniteArrayBlocking() }
                }
                assertFailsWith<CborException> {
                    CborGenerator.toByteArray(definiteCfg) { writeStartIndefiniteMapBlocking() }
                }

                val pipe = CborBytePipe(64L)
                CborGenerator(pipe, definiteCfg, closePipeOnClose = true).use { gen ->
                    assertFailsWith<CborException> { gen.writeStartIndefiniteByteString() }
                    assertFailsWith<CborException> { gen.writeStartIndefiniteTextString() }
                    assertFailsWith<CborException> { gen.writeStartIndefiniteArray() }
                    assertFailsWith<CborException> { gen.writeStartIndefiniteMap() }
                }

                // Chunked CborDataItems collapse to definite-length encodings via writeDataItem / encodeToByteArray
                for ((chunkedHex, expectedDefiniteHex) in listOf(
                    "5f4201024103ff" to "43010203",
                    "7f6161626263ff" to "63616263",
                    "9f0102ff" to "820102",
                    "bf616101ff" to "a1616101",
                )) {
                    val chunkedItem = Cbor.decodeFull(chunkedHex.hexToByteArray())
                    assertEquals(expectedDefiniteHex, Cbor.encodeToByteArray(chunkedItem, definiteCfg).toHexString())
                    assertEquals(
                        expectedDefiniteHex,
                        CborGenerator.toByteArray(definiteCfg) { writeDataItemBlocking(chunkedItem) }.toHexString(),
                    )
                }
            }

            // Max nesting depth enforcement (applies to both containers and tag chains)
            val depth3Config = CborDecoderConfig(maxNestingDepth = 3)
            assertEquals(
                CborArray(mutableListOf(CborArray(mutableListOf(CborArray(mutableListOf(CborInteger(0))))))),
                decodeAcrossBufferAndStreaming("81818100".hexToByteArray(), depth3Config),
            )
            assertRejectedAcrossBufferAndStreaming("8181818100".hexToByteArray(), depth3Config)
            assertRejectedAcrossBufferAndStreaming("c1c1c1c100".hexToByteArray(), depth3Config)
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
                            val shuffled = sampleKeys.shuffled(Random((worker * 1000 + round).toLong()))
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
            assertFailsWith<CborException> { map.getBigIntegerOrNull("nestedBignum") }
            assertFailsWith<CborException> { map.getBigIntegerOrNull("taggedInt") }
            assertNull(map.getBigIntegerOrNull("missingBignum"))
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

    @Test
    fun `RFC 8742 section 2 CBOR sequences decode adjacent scalars enforce maxDocumentBytes and handle Tag 63`() {
        // 1. Empty sequence yields emptyList() on both ByteArray and LongByteBuffer without mutating position
        assertEquals(emptyList(), Cbor.decodeSequence(ByteArray(0)))
        val emptyLbb = LongByteBuffer.wrap(byteArrayOf(0x01, 0x02)).apply { position(2L) }
        assertEquals(emptyList(), Cbor.decodeSequence(emptyLbb))
        assertEquals(2L, emptyLbb.position())

        // 2. Adjacent self-delimiting scalars concatenated without delimiters (RFC 8742 §2):
        // 00 (0), 01 (1), 20 (-1), 3863 (-100), f4 (false), f5 (true), f6 (null), f7 (undefined),
        // f93c00 (1.0), fa47c35000 (100000.0), fb3ff199999999999a (1.1), 40 (h''), 60 (""), c100 (1(0))
        val adjacentScalarsHex = "0001203863f4f5f6f7f93c00fa47c35000fb3ff199999999999a4060c100"
        val adjacentBytes = adjacentScalarsHex.hexToByteArray()
        val expectedScalars =
            listOf<CborDataItem>(
                CborInteger(0L),
                CborInteger(1L),
                CborInteger(-1L),
                CborInteger(-100L),
                CborSimpleValue.FALSE,
                CborSimpleValue.TRUE,
                CborSimpleValue.NULL,
                CborSimpleValue.UNDEFINED,
                CborFloat(1.0, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                CborFloat(100000.0f),
                CborFloat(1.1),
                CborByteString(ByteArray(0)),
                CborTextString(""),
                CborInteger(0L, CborTag(1L)),
            )

        assertEquals(expectedScalars, Cbor.decodeSequence(adjacentBytes))
        assertEquals(expectedScalars, Cbor.CORE_DETERMINISTIC.decodeSequence(adjacentBytes))

        val prefix = byteArrayOf(0xaa.toByte(), 0xbb.toByte(), 0xcc.toByte())
        val suffix = byteArrayOf(0xdd.toByte())
        val framed = prefix + adjacentBytes + suffix
        val heapLbb =
            LongByteBuffer.wrap(framed.copyOf()).apply {
                position(prefix.size.toLong())
                limit((prefix.size + adjacentBytes.size).toLong())
            }
        assertEquals(expectedScalars, Cbor.decodeSequence(heapLbb, CborDecoderConfig.CORE_DETERMINISTIC))
        assertEquals((prefix.size + adjacentBytes.size).toLong(), heapLbb.position())

        val directSegment =
            Arena.ofAuto().allocate(framed.size.toLong()).apply {
                asByteBuffer().put(framed)
            }
        val directLbb =
            LongByteBuffer(
                position = prefix.size.toLong(),
                limit = (prefix.size + adjacentBytes.size).toLong(),
                capacity = framed.size.toLong(),
                memorySegment = directSegment,
            )
        assertEquals(expectedScalars, Cbor.DEFAULT.decodeSequence(directLbb))
        assertEquals((prefix.size + adjacentBytes.size).toLong(), directLbb.position())

        // 3. maxDocumentBytes bounds each root item in the sequence (max item is 9-byte float64) and rolls back LongByteBuffer cursor on failure
        val exactItemBudgetCfg =
            CborDecoderConfig(
                streamConstraints = CborStreamConstraints(maxDocumentBytes = 9L),
            )
        assertEquals(expectedScalars, Cbor.decodeSequence(adjacentBytes, exactItemBudgetCfg))
        val exactLbb =
            LongByteBuffer.wrap(framed.copyOf()).apply {
                position(prefix.size.toLong())
                limit((prefix.size + adjacentBytes.size).toLong())
            }
        assertEquals(expectedScalars, Cbor.decodeSequence(exactLbb, exactItemBudgetCfg))
        assertEquals((prefix.size + adjacentBytes.size).toLong(), exactLbb.position())

        for (tightLimit in listOf(1L, 4L, 8L)) {
            val tightCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxDocumentBytes = tightLimit))
            assertFailsWith<CborException>("Expected maxDocumentBytes=$tightLimit failure on ByteArray") {
                Cbor.decodeSequence(adjacentBytes, tightCfg)
            }
            val rollbackLbb =
                LongByteBuffer.wrap(framed.copyOf()).apply {
                    position(prefix.size.toLong())
                    limit((prefix.size + adjacentBytes.size).toLong())
                }
            assertFailsWith<CborException>("Expected maxDocumentBytes=$tightLimit failure on LongByteBuffer") {
                Cbor.decodeSequence(rollbackLbb, tightCfg)
            }
            assertEquals(prefix.size.toLong(), rollbackLbb.position())
        }

        // 4. Tag 63 (0xd83f, Encoded CBOR Sequence) wrapping a byte-string CBOR sequence and inside a top-level sequence
        // Inner sequence: 01 (1), 20 (-1), f5 (true), 626f6b ("ok"), f93c00 (1.0) => 9 bytes (49 ...)
        val innerSeqHex = "0120f5626f6bf93c00"
        val tag63WrappedHex = "d83f49$innerSeqHex"
        val expectedInnerSeq =
            listOf<CborDataItem>(
                CborInteger(1L),
                CborInteger(-1L),
                CborSimpleValue.TRUE,
                CborTextString("ok"),
                CborFloat(1.0, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
            )

        val decodedTag63 = Cbor.decodeFull(tag63WrappedHex.hexToByteArray(), CborDecoderConfig.CORE_DETERMINISTIC)
        assertIs<CborByteString>(decodedTag63)
        assertEquals(63L, decodedTag63.outermostTag())
        assertEquals(tag63WrappedHex, Cbor.CORE_DETERMINISTIC.encodeToByteArray(decodedTag63).toHexString())
        assertEquals(expectedInnerSeq, Cbor.decodeSequence(decodedTag63.toByteArray(), CborDecoderConfig.CORE_DETERMINISTIC))
        assertEquals(
            expectedInnerSeq,
            decodedTag63.decodeEmbeddedCborSequence(
                config = CborDecoderConfig.CORE_DETERMINISTIC,
                requireTag = false,
                ignoreOuterTags = true,
            ),
        )

        // Top-level CBOR sequence containing Tag 63 encoded sequence followed by adjacent scalars
        val outerSeqWire = (tag63WrappedHex + "20f4626869").hexToByteArray()
        val expectedOuterSeq =
            listOf<CborDataItem>(
                decodedTag63,
                CborInteger(-1L),
                CborSimpleValue.FALSE,
                CborTextString("hi"),
            )
        assertEquals(expectedOuterSeq, Cbor.decodeSequence(outerSeqWire, CborDecoderConfig.CORE_DETERMINISTIC))
        val outerSeqLbb = LongByteBuffer.wrap(outerSeqWire)
        assertEquals(expectedOuterSeq, Cbor.decodeSequence(outerSeqLbb, CborDecoderConfig.CORE_DETERMINISTIC))
        assertFalse(outerSeqLbb.hasRemaining())

        // 5. Malformed RFC 8742 sequences throw CborException on ByteArray and LongByteBuffer and preserve cursor position
        val noIndefiniteCfg = CborDecoderConfig(allowIndefiniteLength = false)
        val malformedSequenceCases =
            listOf(
                // Stray 0xff break bytes
                Triple("01ff02", CborDecoderConfig.DEFAULT, "stray break between items"),
                Triple("01ff", CborDecoderConfig.DEFAULT, "stray trailing break"),
                Triple("ff", CborDecoderConfig.DEFAULT, "standalone break"),
                // Truncated trailing items
                Triple("011901", CborDecoderConfig.DEFAULT, "truncated trailing uint16"),
                Triple("016261", CborDecoderConfig.DEFAULT, "truncated trailing text string"),
                // Disallowed indefinite-length items under allowIndefiniteLength = false
                Triple("019f02ff", noIndefiniteCfg, "disallowed indefinite array"),
                Triple("015f4102ff", noIndefiniteCfg, "disallowed indefinite byte string"),
                // CORE_DETERMINISTIC violations inside multi-item sequences
                Triple("011800", CborDecoderConfig.CORE_DETERMINISTIC, "non-preferred integer in sequence"),
                Triple("01a202000100", CborDecoderConfig.CORE_DETERMINISTIC, "unsorted map keys in sequence"),
                Triple("01a201000101", CborDecoderConfig.CORE_DETERMINISTIC, "duplicate map keys in sequence"),
            )
        for ((badHex, cfg, description) in malformedSequenceCases) {
            val badBytes = badHex.hexToByteArray()
            assertFailsWith<CborException>("Expected ByteArray decodeSequence failure for $description ($badHex)") {
                Cbor.decodeSequence(badBytes, cfg)
            }
            val framedBad = prefix + badBytes + suffix
            val rollbackLbb =
                LongByteBuffer.wrap(framedBad).apply {
                    position(prefix.size.toLong())
                    limit((prefix.size + badBytes.size).toLong())
                }
            assertFailsWith<CborException>("Expected LongByteBuffer decodeSequence failure for $description ($badHex)") {
                Cbor.decodeSequence(rollbackLbb, cfg)
            }
            assertEquals(
                prefix.size.toLong(),
                rollbackLbb.position(),
                "LongByteBuffer position mutated on decodeSequence failure for $description ($badHex)",
            )
        }
    }

    @Test
    fun `valid indefinite string chunking edge cases decode across buffer 1-byte pipe and token stream`(): Unit =
        runBlocking {
            data class IndefiniteByteCase(
                val hex: String,
                val expectedPayloadHex: String,
                val expectedDeterministicHex: String,
                val expectedChunksHex: List<String>,
            )

            val byteCases =
                listOf(
                    IndefiniteByteCase(
                        hex = "5f41ffff",
                        expectedPayloadHex = "ff",
                        expectedDeterministicHex = "41ff",
                        expectedChunksHex = listOf("ff"),
                    ),
                    IndefiniteByteCase(
                        hex = "5f4040ff",
                        expectedPayloadHex = "",
                        expectedDeterministicHex = "40",
                        expectedChunksHex = listOf("", ""),
                    ),
                    IndefiniteByteCase(
                        hex = "5f4041aa40ff",
                        expectedPayloadHex = "aa",
                        expectedDeterministicHex = "41aa",
                        expectedChunksHex = listOf("", "aa", ""),
                    ),
                )

            for (case in byteCases) {
                val raw = case.hex.hexToByteArray()
                val decoded = decodeAcrossBufferAndStreaming(raw)
                assertIs<CborByteString>(decoded)
                assertEquals(case.expectedPayloadHex, decoded.toByteArray().toHexString(), "Payload mismatch for ${case.hex}")
                assertEquals(
                    case.expectedDeterministicHex,
                    Cbor.CORE_DETERMINISTIC.encodeToByteArray(decoded).toHexString(),
                    "Deterministic collapse mismatch for ${case.hex}",
                )

                // 1-byte CborBytePipe readDataItemFull
                val pipedItem =
                    coroutineScope {
                        val pipe = CborBytePipe(capacity = 1L)
                        val writer =
                            launch {
                                pipe.write(raw)
                                pipe.close()
                            }
                        try {
                            CborParser(pipe).use { it.readDataItemFull() }
                        } finally {
                            writer.cancel()
                            pipe.close()
                            writer.join()
                        }
                    }
                assertEquals(decoded, pipedItem, "1-byte pipe item mismatch for ${case.hex}")

                // Blocking token stream lifecycle via CborParser.fromBytes
                CborParser.fromBytes(raw).use { parser ->
                    assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, parser.nextTokenBlocking())
                    for (expectedChunkHex in case.expectedChunksHex) {
                        assertEquals(CborTokenType.BYTE_STRING, parser.nextTokenBlocking())
                        assertEquals(expectedChunkHex, parser.readBytesBlocking().toHexString())
                    }
                    assertEquals(CborTokenType.END_INDEFINITE_BYTE_STRING, parser.nextTokenBlocking())
                    assertNull(parser.nextTokenBlocking())
                }

                // Suspending token stream lifecycle via 1-byte CborBytePipe
                coroutineScope {
                    val pipe = CborBytePipe(capacity = 1L)
                    val writer =
                        launch {
                            pipe.write(raw)
                            pipe.close()
                        }
                    try {
                        CborParser(pipe).use { parser ->
                            assertEquals(CborTokenType.START_INDEFINITE_BYTE_STRING, parser.nextToken())
                            for (expectedChunkHex in case.expectedChunksHex) {
                                assertEquals(CborTokenType.BYTE_STRING, parser.nextToken())
                                assertEquals(expectedChunkHex, parser.readBytes().toHexString())
                            }
                            assertEquals(CborTokenType.END_INDEFINITE_BYTE_STRING, parser.nextToken())
                            assertNull(parser.nextToken())
                        }
                    } finally {
                        writer.cancel()
                        pipe.close()
                        writer.join()
                    }
                }
            }

            // Consecutive empty text string chunks: 7f 60 60 ff
            val emptyTextRaw = "7f6060ff".hexToByteArray()
            val decodedText = decodeAcrossBufferAndStreaming(emptyTextRaw)
            assertIs<CborTextString>(decodedText)
            assertEquals("", decodedText.value)
            assertEquals("60", Cbor.CORE_DETERMINISTIC.encodeToByteArray(decodedText).toHexString())

            val pipedText =
                coroutineScope {
                    val pipe = CborBytePipe(capacity = 1L)
                    val writer =
                        launch {
                            pipe.write(emptyTextRaw)
                            pipe.close()
                        }
                    try {
                        CborParser(pipe).use { it.readDataItemFull() }
                    } finally {
                        writer.cancel()
                        pipe.close()
                        writer.join()
                    }
                }
            assertEquals(decodedText, pipedText)

            CborParser.fromBytes(emptyTextRaw).use { parser ->
                assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, parser.nextTokenBlocking())
                repeat(2) {
                    assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                    assertEquals("", parser.readTextBlocking())
                }
                assertEquals(CborTokenType.END_INDEFINITE_TEXT_STRING, parser.nextTokenBlocking())
                assertNull(parser.nextTokenBlocking())
            }

            coroutineScope {
                val pipe = CborBytePipe(capacity = 1L)
                val writer =
                    launch {
                        pipe.write(emptyTextRaw)
                        pipe.close()
                    }
                try {
                    CborParser(pipe).use { parser ->
                        assertEquals(CborTokenType.START_INDEFINITE_TEXT_STRING, parser.nextToken())
                        repeat(2) {
                            assertEquals(CborTokenType.TEXT_STRING, parser.nextToken())
                            assertEquals("", parser.readText())
                        }
                        assertEquals(CborTokenType.END_INDEFINITE_TEXT_STRING, parser.nextToken())
                        assertNull(parser.nextToken())
                    }
                } finally {
                    writer.cancel()
                    pipe.close()
                    writer.join()
                }
            }
        }
}
