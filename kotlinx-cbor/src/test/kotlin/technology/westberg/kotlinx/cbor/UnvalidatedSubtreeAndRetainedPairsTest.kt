package technology.westberg.kotlinx.cbor

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnvalidatedSubtreeAndRetainedPairsTest {
    @Test
    fun `hasRetainedDuplicatePairs reflects raw entry-pair list retention across map policies`() {
        val duplicateMapBytes = "a2010a0114".hexToByteArray()

        val overwritten =
            Cbor.decodeFull(
                duplicateMapBytes,
                CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST),
            ) as CborMap
        assertFalse(Cbor.hasRetainedDuplicatePairs(overwritten))
        assertEquals(1, overwritten.size)
        assertNotNull(Cbor.rawSliceOrNull(overwritten))

        val keptFirst =
            Cbor.decodeFull(
                duplicateMapBytes,
                CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_FIRST),
            ) as CborMap
        assertFalse(Cbor.hasRetainedDuplicatePairs(keptFirst))
        assertEquals(1, keptFirst.size)

        val keptAll =
            Cbor.decodeFull(
                duplicateMapBytes,
                CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL),
            ) as CborMap
        assertTrue(Cbor.hasRetainedDuplicatePairs(keptAll))
        assertEquals(2, keptAll.entryPairs.size)

        val distinctKeptAll =
            Cbor.decodeFull(
                "a2010a0214".hexToByteArray(),
                CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL),
            ) as CborMap
        assertFalse(Cbor.hasRetainedDuplicatePairs(distinctKeptAll))
        assertEquals(2, distinctKeptAll.entryPairs.size)

        val fromEntriesDup =
            CborMap.fromEntries(
                listOf(
                    CborInteger(1) to CborInteger(10),
                    CborInteger(1) to CborInteger(20),
                ),
            )
        assertTrue(Cbor.hasRetainedDuplicatePairs(fromEntriesDup))
    }

    @Test
    fun `enterUnvalidatedSubtree suspends duplicate key and bignum validation then restores outer enforcement`(): Unit =
        runBlocking {
            // Outer array of 3 elements:
            //   [0]: map with duplicate integer keys, nested duplicate long byte-string keys (> 64B),
            //        composite keys, indefinite map, and tag #6.2 wrapping an unsigned integer (c205)
            //   [1]: map with distinct keys under restored REJECT policy
            //   [2]: map with duplicate keys {7: 1, 7: 2} that MUST fail once scope exits
            val longKeyHex = "5848" + "ab".repeat(72)
            val subtreeHex =
                "a4" +
                    "01" + "0a" +
                    "01" + "14" +
                    "02" + "bf" + longKeyHex + "c205" + longKeyHex + "c306" + "ff" +
                    "03" + "a2" + "820102" + "01" + "820102" + "02"
            val validSiblingHex = "a2010a0214"
            val invalidSiblingHex = "a207010702"
            val payload = ("83" + subtreeHex + validSiblingHex + invalidSiblingHex).hexToByteArray()

            val strictConfigs =
                listOf(
                    CborDecoderConfig(
                        duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                        mapKeyTracking = MapKeyTracking.FULL,
                        validateBignumTags = true,
                    ),
                    CborDecoderConfig(
                        duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                        mapKeyTracking = MapKeyTracking.BOUNDED,
                        maxTrackedMapKeys = 64,
                        validateBignumTags = true,
                    ),
                )

            for (config in strictConfigs) {
                // 1. ByteArray parser: enterUnvalidatedSubtree(includeCurrentToken = false) before child START_MAP
                CborParser.fromBytes(payload, config).use { parser ->
                    assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
                    val saved = parser.enterUnvalidatedSubtree(includeCurrentToken = false)
                    try {
                        assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                        parser.skipChildrenBlocking()
                    } finally {
                        parser.exitUnvalidatedSubtree(saved)
                    }

                    // Element [1] has distinct keys and succeeds
                    assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                    parser.skipChildrenBlocking()

                    // Element [2] has duplicate keys and MUST throw CborException now that scope exited
                    assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                    assertFailsWith<CborException> {
                        parser.skipChildrenBlocking()
                    }
                }

                // 2. LongByteBuffer parser: enterUnvalidatedSubtree(includeCurrentToken = true) AT child START_MAP
                CborParser.fromBuffer(LongByteBuffer.wrap(payload), config).use { parser ->
                    assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
                    assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                    val outerSaved = parser.enterUnvalidatedSubtree(includeCurrentToken = true)
                    try {
                        // First duplicate pair {1: 10}, {1: 20}
                        assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                        assertEquals(1L, parser.longValue)
                        assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                        assertEquals(10L, parser.longValue)
                        assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                        assertEquals(1L, parser.longValue)
                        assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                        assertEquals(20L, parser.longValue)

                        // Key 2 -> nested indefinite map with nested enterUnvalidatedSubtree scope
                        assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                        assertEquals(2L, parser.longValue)
                        val innerSaved = parser.enterUnvalidatedSubtree(includeCurrentToken = false)
                        try {
                            assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                            parser.skipChildrenBlocking()
                        } finally {
                            parser.exitUnvalidatedSubtree(innerSaved)
                        }

                        // Key 3 -> composite duplicate map still inside outerSaved scope!
                        assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                        assertEquals(3L, parser.longValue)
                        assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                        parser.skipChildrenBlocking()
                        assertEquals(CborTokenType.END_MAP, parser.nextTokenBlocking())
                    } finally {
                        parser.exitUnvalidatedSubtree(outerSaved)
                    }

                    assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                    parser.skipChildrenBlocking()

                    assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                    assertFailsWith<CborException> {
                        parser.skipChildrenBlocking()
                    }
                }

                // 3. 1-byte chunked async CborBytePipe streaming
                coroutineScope {
                    val pipe = CborBytePipe(capacity = 16)
                    launch {
                        for (b in payload) {
                            pipe.write(byteArrayOf(b), 0, 1)
                        }
                        pipe.close()
                    }
                    CborParser(pipe, config).use { parser ->
                        assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                        assertEquals(CborTokenType.START_MAP, parser.nextToken())
                        val saved = parser.enterUnvalidatedSubtree(includeCurrentToken = true)
                        try {
                            parser.skipChildren()
                        } finally {
                            parser.exitUnvalidatedSubtree(saved)
                        }
                        assertEquals(CborTokenType.START_MAP, parser.nextToken())
                        parser.skipChildren()
                        assertEquals(CborTokenType.START_MAP, parser.nextToken())
                        assertFailsWith<CborException> {
                            parser.skipChildren()
                        }
                    }
                }
            }

            // Verify validateBignumTags = true is also restored after exiting subtree scope
            val bignumAfterScope = ("82" + "c205" + "c205").hexToByteArray()
            val bignumCfg = CborDecoderConfig(validateBignumTags = true)
            CborParser.fromBytes(bignumAfterScope, bignumCfg).use { parser ->
                assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
                val saved = parser.enterUnvalidatedSubtree(includeCurrentToken = false)
                try {
                    assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
                    assertEquals(2L, parser.tagLongValue)
                    assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                    assertEquals(5L, parser.longValue)
                } finally {
                    parser.exitUnvalidatedSubtree(saved)
                }
                assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
                assertEquals(2L, parser.tagLongValue)
                assertFailsWith<CborException> {
                    parser.nextTokenBlocking()
                }
            }
        }

    @Test
    fun `skipChildrenUnvalidatedBlocking skips duplicate keys while preserving preferred encoding and stream constraints`() {
        val dupAndTagPayload = ("82" + "a201c2050114" + "a2010a0214").hexToByteArray()
        val strictPreferredCfg =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                validateBignumTags = true,
                requirePreferredSerialization = true,
            )

        CborParser.fromBytes(dupAndTagPayload, strictPreferredCfg).use { parser ->
            assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
            assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
            parser.skipChildrenUnvalidatedBlocking()
            assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
            parser.skipChildrenBlocking()
            assertEquals(CborTokenType.END_ARRAY, parser.nextTokenBlocking())
            assertNull(parser.nextTokenBlocking())
        }

        // Non-preferred integer width (18 01) inside skipChildrenUnvalidatedBlocking still fails when required
        val nonPreferredInSubtree = "a118010a".hexToByteArray()
        CborParser.fromBytes(nonPreferredInSubtree, strictPreferredCfg).use { parser ->
            assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
            assertFailsWith<CborException> {
                parser.skipChildrenUnvalidatedBlocking()
            }
        }

        // Stream constraints (nesting depth, collection length, string bytes, document bytes) remain enforced inside unvalidated subtrees
        val deepArrays = ByteArray(12) { 0x81.toByte() } + byteArrayOf(0x00)
        val depthCfg =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                streamConstraints = CborStreamConstraints(maxNestingDepth = 5),
            )
        CborParser.fromBytes(deepArrays, depthCfg).use { parser ->
            val saved = parser.enterUnvalidatedSubtree(includeCurrentToken = false)
            try {
                assertFailsWith<CborException> {
                    while (parser.nextTokenBlocking() != null) {
                        // advance until maxNestingDepth triggers
                    }
                }
            } finally {
                parser.exitUnvalidatedSubtree(saved)
            }
        }

        val declaredCollectionBomb = "9a10000000".hexToByteArray()
        val lenCfg =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                streamConstraints = CborStreamConstraints(maxCollectionLength = 1024L),
            )
        CborParser.fromBytes(declaredCollectionBomb, lenCfg).use { parser ->
            val saved = parser.enterUnvalidatedSubtree(includeCurrentToken = false)
            try {
                assertFailsWith<CborException> {
                    parser.nextTokenBlocking()
                }
            } finally {
                parser.exitUnvalidatedSubtree(saved)
            }
        }

        val docLimitPayload = "8244010203044405060708".hexToByteArray()
        val docCfg =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                streamConstraints = CborStreamConstraints(maxDocumentBytes = 6L),
            )
        CborParser.fromBytes(docLimitPayload, docCfg).use { parser ->
            assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
            assertFailsWith<CborException> {
                parser.skipChildrenUnvalidatedBlocking()
            }
        }
    }

    @Test
    fun `CborParser exposes no MemorySegment Arena or legacy spool methods on its public binary surface`() {
        for (method in CborParser::class.java.declaredMethods) {
            assertFalse(
                method.name.contains("spoolRemainingSubtree") || method.name.contains("parseSpooledSegment"),
                "Unexpected spool method on CborParser: $method",
            )
        }
        for (method in CborParser::class.java.methods) {
            if (method.isSynthetic || method.name.contains('$')) continue
            val types = method.parameterTypes.toList() + method.returnType
            for (type in types) {
                assertFalse(
                    type == MemorySegment::class.java || type == Arena::class.java,
                    "Unexpected foreign memory type on public CborParser method: $method",
                )
            }
        }
    }
}
