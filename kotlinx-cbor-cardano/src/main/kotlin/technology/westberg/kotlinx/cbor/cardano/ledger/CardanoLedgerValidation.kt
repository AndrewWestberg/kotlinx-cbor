package technology.westberg.kotlinx.cbor.cardano.ledger

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborTokenType
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.CardanoConfigCache
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.CardanoParserPool
import technology.westberg.kotlinx.cbor.cardano.CborSet
import technology.westberg.kotlinx.cbor.cardano.UnitInterval
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import java.math.BigInteger
import java.util.Collections
import java.util.zip.CRC32

internal object CardanoLedgerValidation {
    private val MAX_UINT64_BIGINT: BigInteger = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)
    private val MIN_INT64_BIGINT: BigInteger = BigInteger.valueOf(Long.MIN_VALUE)
    private val MAX_INT64_BIGINT: BigInteger = BigInteger.valueOf(Long.MAX_VALUE)
    private val TAG24_ULONG: ULong = CborTag.ENCODED_CBOR.toULong()
    private val SET_TAG_ULONG: ULong = CborSet.SET_TAG.toULong()
    private val HEX_DIGITS_ASCII = "0123456789abcdef".toByteArray(Charsets.US_ASCII)

    @JvmSynthetic
    fun fastHexLower(bytes: ByteArray): String {
        val n = bytes.size
        if (n == 0) return ""
        val out = ByteArray(n shl 1)
        val table = HEX_DIGITS_ASCII
        var j = 0
        for (i in 0 until n) {
            val v = bytes[i].toInt() and 0xff
            out[j] = table[v ushr 4]
            out[j + 1] = table[v and 0x0f]
            j += 2
        }
        return String(out, Charsets.ISO_8859_1)
    }

    @JvmSynthetic
    fun lowercaseAsciiHexIfNeeded(hex: String): String {
        for (i in 0 until hex.length) {
            if (hex[i] in 'A'..'F') {
                return hex.lowercase()
            }
        }
        return hex
    }

    @JvmSynthetic
    fun ulongToBigInteger(u64: ULong): BigInteger =
        if (u64 <= Long.MAX_VALUE.toULong()) {
            BigInteger.valueOf(u64.toLong())
        } else {
            BigInteger.valueOf(u64.toLong() and Long.MAX_VALUE).setBit(63)
        }

    // =========================================================================
    // Address & Reward Account Validation (pallas-addresses & dijkstra.cddl)
    // =========================================================================

    @JvmSynthetic
    fun validateCardanoAddress(
        bytes: ByteArray,
        context: String,
    ) {
        if (bytes.isEmpty()) {
            throw CborException("$context Cardano address must not be empty")
        }
        val header = bytes[0].toInt() and 0xff
        when (val addrType = header ushr 4) {
            0, 1, 2, 3 -> {
                if (bytes.size != 57) {
                    throw CborException("$context Shelley base address (type $addrType) expected 57 bytes, got ${bytes.size}")
                }
            }
            4, 5 -> {
                if (bytes.size < 32) {
                    throw CborException("$context Shelley pointer address (type $addrType) expected >= 32 bytes, got ${bytes.size}")
                }
                var cursor = 29
                repeat(3) { idx ->
                    cursor = consumePointerVarintU64(bytes, cursor, context, idx)
                }
                if (cursor != bytes.size) {
                    throw CborException(
                        "$context Shelley pointer address has ${bytes.size - cursor} trailing byte(s) after 3 pointer varints",
                    )
                }
            }
            6, 7 -> {
                if (bytes.size != 29) {
                    throw CborException("$context Shelley enterprise address (type $addrType) expected 29 bytes, got ${bytes.size}")
                }
            }
            8 -> validateByronBootstrapAddress(bytes, context)
            14, 15 -> {
                if (bytes.size != 29) {
                    throw CborException("$context Shelley stake address (type $addrType) expected 29 bytes, got ${bytes.size}")
                }
            }
            else -> throw CborException("$context invalid Cardano address header 0x${header.toString(16).padStart(2, '0')} (type $addrType)")
        }
    }

    @JvmSynthetic
    fun validateRewardAccount(
        bytes: ByteArray,
        context: String,
    ) {
        if (bytes.size != 29) {
            throw CborException("$context expected 29-byte reward_account, got ${bytes.size} bytes")
        }
        val header = bytes[0].toInt() and 0xff
        if ((header and 0xe0) != 0xe0) {
            throw CborException(
                "$context expected Shelley stake/reward address header (types 14 or 15, top bits 0b111x), got 0x${header.toString(16).padStart(2, '0')}",
            )
        }
    }

    @JvmSynthetic
    fun requireRewardAccount(
        item: CborDataItem,
        context: String,
    ): ByteArray {
        val bytes = requireBytes(item, context, expectedSize = 29)
        validateRewardAccount(bytes, context)
        return bytes
    }

    @JvmSynthetic
    fun readRewardAccountAtCurrentToken(
        parser: CborParser,
        tok: CborTokenType,
        context: String,
    ): ByteArray {
        val bytes = readUntaggedBytes(parser, tok, context, expectedSize = 29)
        validateRewardAccount(bytes, context)
        return bytes
    }

    private fun consumePointerVarintU64(
        bytes: ByteArray,
        startCursor: Int,
        context: String,
        varintIdx: Int,
    ): Int {
        var cursor = startCursor
        var count = 0
        var firstByte = 0
        while (true) {
            if (cursor >= bytes.size) {
                throw CborException("$context Shelley pointer address truncated in varint[$varintIdx]")
            }
            val b = bytes[cursor++].toInt() and 0xff
            if (count == 0) {
                firstByte = b
            }
            count++
            if (count > 10 || (count == 10 && (firstByte and 0x7e) != 0)) {
                throw CborException("$context Shelley pointer address varint[$varintIdx] overflows uint64")
            }
            if ((b and 0x80) == 0) {
                return cursor
            }
        }
    }

    private fun validateByronBootstrapAddress(
        bytes: ByteArray,
        context: String,
    ) {
        val tokenCfg = CardanoConfigCache.toPlutusTokenConfig(CardanoEra.BYRON.decoderConfig)
        val (payloadBytes, expectedCrc) =
            CardanoParserPool.withBorrowedParser(bytes, 0, bytes.size, tokenCfg) { parser ->
                val outerTok = parser.nextTokenBlocking() ?: throw CborException("$context empty Byron address")
                if (outerTok != CborTokenType.START_ARRAY || (!parser.isCurrentIndefinite && parser.currentLength != 2L)) {
                    throw CborException("$context Byron address must be a 2-element CBOR array [#6.24(payload), crc32]")
                }
                val tagTok = parser.nextTokenBlocking() ?: throw CborException("$context truncated Byron address[0]")
                if (tagTok != CborTokenType.TAG || parser.tagValue != TAG24_ULONG) {
                    throw CborException("$context Byron address[0] must be CBOR Tag 24 (#6.24) byte string")
                }
                val bstrTok = parser.nextTokenBlocking() ?: throw CborException("$context truncated Byron address Tag 24 payload")
                if (bstrTok != CborTokenType.BYTE_STRING && bstrTok != CborTokenType.START_INDEFINITE_BYTE_STRING) {
                    throw CborException("$context Byron address Tag 24 must wrap a byte string, got $bstrTok")
                }
                val innerPayload = parser.readBytesBlocking()
                val crcTok = parser.nextTokenBlocking() ?: throw CborException("$context truncated Byron address crc32")
                if (crcTok != CborTokenType.UNSIGNED_INTEGER || parser.hasCurrentTag || parser.ulongValue > MAX_UINT32.toULong()) {
                    throw CborException("$context Byron address[1] expected untagged uint32 CRC32")
                }
                val crcVal = parser.ulongValue.toLong()
                if (parser.nextTokenBlocking() != CborTokenType.END_ARRAY) {
                    throw CborException("$context Byron address outer array must have exactly 2 elements")
                }
                if (parser.nextTokenBlocking() != null) {
                    throw CborException("$context Byron address has trailing bytes after outer 2-element array")
                }
                innerPayload to crcVal
            }
        val crc = CRC32()
        crc.update(payloadBytes)
        if (crc.value != expectedCrc) {
            throw CborException("$context Byron address CRC32 mismatch: expected $expectedCrc, computed ${crc.value}")
        }
        CardanoParserPool.withBorrowedParser(payloadBytes, 0, payloadBytes.size, tokenCfg) { inner ->
            val arrTok = inner.nextTokenBlocking() ?: throw CborException("$context Byron address payload is empty")
            if (arrTok != CborTokenType.START_ARRAY || (!inner.isCurrentIndefinite && inner.currentLength != 3L)) {
                throw CborException("$context Byron address inner payload must be a 3-element array [root, attrs, addrType]")
            }
            val rootTok = inner.nextTokenBlocking() ?: throw CborException("$context truncated Byron address root")
            val rootBytes = readUntaggedBytes(inner, rootTok, "$context.root", expectedSize = 28)
            checkHashSize(rootBytes, 28, "$context.root")
            val attrsTok = inner.nextTokenBlocking() ?: throw CborException("$context truncated Byron address attributes")
            if (attrsTok != CborTokenType.START_MAP) {
                throw CborException("$context Byron address attributes must be an untagged CBOR map, got $attrsTok")
            }
            inner.skipChildrenBlocking()
            val typeTok = inner.nextTokenBlocking() ?: throw CborException("$context truncated Byron address type")
            if (typeTok != CborTokenType.UNSIGNED_INTEGER || inner.hasCurrentTag || inner.ulongValue > 2uL) {
                throw CborException("$context Byron address type must be untagged uint in 0..2")
            }
            if (inner.nextTokenBlocking() != CborTokenType.END_ARRAY) {
                throw CborException("$context Byron address inner payload must have exactly 3 elements")
            }
            if (inner.nextTokenBlocking() != null) {
                throw CborException("$context Byron address inner payload has trailing bytes")
            }
        }
    }

    // =========================================================================
    // CardanoMultiAsset & CardanoMint Validation & Streaming
    // =========================================================================

    @JvmSynthetic
    fun normalizeAndValidateMultiAssetPolicies(
        policies: Map<String, Map<String, BigInteger>>,
    ): Map<String, Map<String, BigInteger>> {
        if (policies.isEmpty()) {
            return emptyMap()
        }
        val outer = LinkedHashMap<String, Map<String, BigInteger>>(policies.size)
        for ((rawPolicyHex, assets) in policies) {
            val policyHex = validateHexKey(rawPolicyHex, exactBytes = 28, maxBytes = 28, "CardanoMultiAsset.policyId")
            if (outer.containsKey(policyHex)) {
                throw CborException("Duplicate policyId '$policyHex' in CardanoMultiAsset")
            }
            if (assets.isEmpty()) {
                throw CborException("CardanoMultiAsset inner asset map for policy $policyHex must be non-empty")
            }
            val inner = LinkedHashMap<String, BigInteger>(assets.size)
            for ((rawAssetHex, qty) in assets) {
                val assetHex = validateHexKey(rawAssetHex, exactBytes = null, maxBytes = 32, "CardanoMultiAsset.assetName")
                if (inner.containsKey(assetHex)) {
                    throw CborException("Duplicate assetName '$assetHex' under policy $policyHex in CardanoMultiAsset")
                }
                if (qty <= BigInteger.ZERO || qty > MAX_UINT64_BIGINT) {
                    throw CborException("CardanoMultiAsset quantity must be in 1..2^64-1 (positive_coin), got $qty")
                }
                inner[assetHex] = qty
            }
            outer[policyHex] = Collections.unmodifiableMap(inner)
        }
        return Collections.unmodifiableMap(outer)
    }

    @JvmSynthetic
    fun normalizeAndValidateMintPolicies(
        policies: Map<String, Map<String, Long>>,
    ): Map<String, Map<String, Long>> {
        if (policies.isEmpty()) {
            return emptyMap()
        }
        val outer = LinkedHashMap<String, Map<String, Long>>(policies.size)
        for ((rawPolicyHex, assets) in policies) {
            val policyHex = validateHexKey(rawPolicyHex, exactBytes = 28, maxBytes = 28, "CardanoMint.policyId")
            if (outer.containsKey(policyHex)) {
                throw CborException("Duplicate policyId '$policyHex' in CardanoMint")
            }
            if (assets.isEmpty()) {
                throw CborException("CardanoMint inner asset map for policy $policyHex must be non-empty")
            }
            val inner = LinkedHashMap<String, Long>(assets.size)
            for ((rawAssetHex, qty) in assets) {
                val assetHex = validateHexKey(rawAssetHex, exactBytes = null, maxBytes = 32, "CardanoMint.assetName")
                if (inner.containsKey(assetHex)) {
                    throw CborException("Duplicate assetName '$assetHex' under policy $policyHex in CardanoMint")
                }
                if (qty == 0L) {
                    throw CborException("CardanoMint quantity must be non-zero int64, got 0")
                }
                inner[assetHex] = qty
            }
            outer[policyHex] = Collections.unmodifiableMap(inner)
        }
        return Collections.unmodifiableMap(outer)
    }

    private fun validateHexKey(
        hex: String,
        exactBytes: Int?,
        maxBytes: Int,
        context: String,
    ): String {
        if ((hex.length and 1) != 0) {
            throw CborException("$context must have an even number of hex characters, got length ${hex.length}")
        }
        val byteLen = hex.length ushr 1
        if (exactBytes != null && byteLen != exactBytes) {
            throw CborException("$context expected $exactBytes bytes (${exactBytes * 2} hex chars), got $byteLen bytes")
        }
        if (byteLen > maxBytes) {
            throw CborException("$context expected at most $maxBytes bytes, got $byteLen bytes")
        }
        for (i in 0 until hex.length) {
            val c = hex[i]
            val ok = (c in '0'..'9') || (c in 'a'..'f') || (c in 'A'..'F')
            if (!ok) {
                throw CborException("$context contains invalid hex character '$c' at index $i")
            }
        }
        return lowercaseAsciiHexIfNeeded(hex)
    }

    @JvmSynthetic
    fun decodeMultiAssetFromItem(
        item: CborDataItem,
        dupPolicy: DuplicateMapKeyPolicy,
        era: CardanoEra,
    ): Pair<CborMap, CardanoMultiAsset> {
        val allowEmptyOuter = era < CardanoEra.DIJKSTRA
        val pruneEmptyAndZero = era < CardanoEra.CONWAY
        val outerMap = requireUntaggedMap(item, "multiasset")
        val pairs = outerMap.entryPairs
        if (pairs.isEmpty()) {
            if (!allowEmptyOuter) {
                throw CborException("Cardano multiasset<positive_coin> map must be non-empty")
            }
            return Cbor.detachRawSliceUnmodifiable(outerMap) to CardanoMultiAsset.trusted(emptyMap())
        }
        val typedOuter = LinkedHashMap<String, Map<String, BigInteger>>(pairs.size)
        var collapsedAnyDuplicate = false
        for ((policyKey, innerVal) in pairs) {
            val policyBytes = requireBytes(policyKey, "multiasset.policyId", expectedSize = 28)
            val policyHex = fastHexLower(policyBytes)
            val alreadySeen = typedOuter.containsKey(policyHex)
            if (alreadySeen) {
                if (dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                    throw CborException("Duplicate policy_id $policyHex in multiasset")
                }
                if (dupPolicy != DuplicateMapKeyPolicy.KEEP_ALL) {
                    collapsedAnyDuplicate = true
                }
            }
            val innerMap = requireUntaggedMap(innerVal, "multiasset[$policyHex]")
            val innerPairs = innerMap.entryPairs
            if (innerPairs.isEmpty()) {
                if (!pruneEmptyAndZero) {
                    throw CborException("Cardano multiasset[$policyHex] inner asset map must be non-empty")
                }
                if (!alreadySeen || dupPolicy != DuplicateMapKeyPolicy.KEEP_FIRST) {
                    typedOuter[policyHex] = emptyMap()
                }
                continue
            }
            val typedInner = LinkedHashMap<String, BigInteger>(innerPairs.size)
            for ((assetKey, qtyItem) in innerPairs) {
                val assetBytes = requireBytes(assetKey, "multiasset.assetName")
                if (assetBytes.size > 32) {
                    throw CborException("multiasset.assetName expected 0..32 bytes, got ${assetBytes.size}")
                }
                val assetHex = fastHexLower(assetBytes)
                val innerSeen = typedInner.containsKey(assetHex)
                if (innerSeen) {
                    if (dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                        throw CborException("Duplicate asset_name '$assetHex' under policy $policyHex in multiasset")
                    }
                    if (dupPolicy != DuplicateMapKeyPolicy.KEEP_ALL) {
                        collapsedAnyDuplicate = true
                    }
                }
                val qty =
                    if (pruneEmptyAndZero) {
                        requireCoinBigInt(qtyItem, "multiasset.coin")
                    } else {
                        requirePositiveCoinBigInt(qtyItem, "multiasset.positive_coin")
                    }
                if (!innerSeen || dupPolicy != DuplicateMapKeyPolicy.KEEP_FIRST) {
                    typedInner[assetHex] = qty
                }
            }
            if (pruneEmptyAndZero) {
                typedInner.values.removeIf { it == BigInteger.ZERO }
            }
            if (!alreadySeen || dupPolicy != DuplicateMapKeyPolicy.KEEP_FIRST) {
                typedOuter[policyHex] = if (typedInner.isEmpty()) emptyMap() else Collections.unmodifiableMap(typedInner)
            }
        }
        if (pruneEmptyAndZero) {
            typedOuter.entries.removeIf { it.value.isEmpty() }
        }
        val typedMa = CardanoMultiAsset.trusted(if (typedOuter.isEmpty()) emptyMap() else Collections.unmodifiableMap(typedOuter))
        val detachedOuter =
            if (collapsedAnyDuplicate) {
                Cbor.detachRawSliceUnmodifiable(typedMa.toCborMap())
            } else {
                Cbor.detachRawSliceUnmodifiable(outerMap)
            }
        return detachedOuter to typedMa
    }

    @JvmSynthetic
    fun streamMultiAssetAtCurrentToken(
        parser: CborParser,
        dupPolicy: DuplicateMapKeyPolicy,
        era: CardanoEra,
    ): Pair<CborMap, CardanoMultiAsset> {
        val allowEmptyOuter = era < CardanoEra.DIJKSTRA
        val pruneEmptyAndZero = era < CardanoEra.CONWAY
        val tok = parser.currentToken ?: throw CborException("Missing multiasset")
        if (tok != CborTokenType.START_MAP) {
            throw CborException("multiasset expected untagged CBOR map, got $tok")
        }
        val initCap = boundedCap(parser, 4)
        val typedOuter = LinkedHashMap<String, Map<String, BigInteger>>(initCap)
        val cborOuter = LinkedHashMap<CborDataItem, CborDataItem>(initCap)
        while (true) {
            val pkTok = parser.nextTokenBlocking() ?: throw CborException("Truncated multiasset")
            if (pkTok == CborTokenType.END_MAP) break
            val policyBytes = readUntaggedBytes(parser, pkTok, "multiasset.policyId", expectedSize = 28)
            val policyHex = fastHexLower(policyBytes)
            val alreadySeen = typedOuter.containsKey(policyHex)
            if (alreadySeen && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                throw CborException("Duplicate policy_id $policyHex in multiasset")
            }
            val innerTok = parser.nextTokenBlocking() ?: throw CborException("Truncated multiasset[$policyHex]")
            if (innerTok != CborTokenType.START_MAP) {
                throw CborException("multiasset[$policyHex] expected untagged CBOR map, got $innerTok")
            }
            val innerCap = boundedCap(parser, 4)
            val typedInner = LinkedHashMap<String, BigInteger>(innerCap)
            val cborInner = LinkedHashMap<CborDataItem, CborDataItem>(innerCap)
            while (true) {
                val akTok = parser.nextTokenBlocking() ?: throw CborException("Truncated multiasset[$policyHex]")
                if (akTok == CborTokenType.END_MAP) break
                val assetBytes = readUntaggedBytes(parser, akTok, "multiasset.assetName", expectedSize = null, maxSize = 32)
                val assetHex = fastHexLower(assetBytes)
                val innerSeen = typedInner.containsKey(assetHex)
                if (innerSeen && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                    throw CborException("Duplicate asset_name '$assetHex' under policy $policyHex in multiasset")
                }
                val qtyTok = parser.nextTokenBlocking() ?: throw CborException("Truncated multiasset quantity")
                if (qtyTok != CborTokenType.UNSIGNED_INTEGER || parser.hasCurrentTag) {
                    throw CborException("multiasset.positive_coin expected untagged unsigned 64-bit integer, got $qtyTok")
                }
                val qtyU64 = parser.ulongValue
                if (!pruneEmptyAndZero && qtyU64 == 0uL) {
                    throw CborException("multiasset.positive_coin must be > 0, got 0")
                }
                if (!innerSeen || dupPolicy != DuplicateMapKeyPolicy.KEEP_FIRST) {
                    if (qtyU64 == 0uL) {
                        typedInner[assetHex] = BigInteger.ZERO
                        cborInner.remove(CborByteString(LongByteBuffer.wrap(assetBytes)))
                    } else {
                        val qtyBig = ulongToBigInteger(qtyU64)
                        typedInner[assetHex] = qtyBig
                        cborInner[CborByteString(LongByteBuffer.wrap(assetBytes))] = CborInteger(qtyU64)
                    }
                }
            }
            if (pruneEmptyAndZero) {
                typedInner.values.removeIf { it == BigInteger.ZERO }
            }
            if (!pruneEmptyAndZero && typedInner.isEmpty()) {
                throw CborException("Cardano multiasset[$policyHex] inner asset map must be non-empty")
            }
            if (!alreadySeen || dupPolicy != DuplicateMapKeyPolicy.KEEP_FIRST) {
                val policyKey = CborByteString(LongByteBuffer.wrap(policyBytes))
                if (typedInner.isEmpty()) {
                    typedOuter[policyHex] = emptyMap()
                    cborOuter.remove(policyKey)
                } else {
                    typedOuter[policyHex] = Collections.unmodifiableMap(typedInner)
                    cborOuter[policyKey] = Cbor.detachRawSliceUnmodifiable(CborMap(cborInner))
                }
            }
        }
        if (pruneEmptyAndZero) {
            typedOuter.entries.removeIf { it.value.isEmpty() }
        }
        if (!allowEmptyOuter && typedOuter.isEmpty()) {
            throw CborException("Cardano multiasset<positive_coin> map must be non-empty")
        }
        val finalPolicies = if (typedOuter.isEmpty()) emptyMap() else Collections.unmodifiableMap(typedOuter)
        return Cbor.detachRawSliceUnmodifiable(CborMap(cborOuter)) to CardanoMultiAsset.trusted(finalPolicies)
    }

    @JvmSynthetic
    fun decodeMultiAssetBytes(
        bytes: ByteArray,
        era: CardanoEra,
    ): CardanoMultiAsset {
        val tokenCfg = CardanoConfigCache.toPlutusTokenConfig(era.readerDecoderConfig)
        return CardanoParserPool.withBorrowedParser(bytes, 0, bytes.size, tokenCfg) { parser ->
            parser.nextTokenBlocking() ?: throw CborException("Empty multiasset payload")
            val (_, typed) = streamMultiAssetAtCurrentToken(parser, era.decoderConfig.duplicateMapKeyPolicy, era)
            if (parser.nextTokenBlocking() != null) {
                throw CborException("Trailing bytes after multiasset at offset ${parser.currentOffset}")
            }
            typed
        }
    }

    @JvmSynthetic
    fun decodeMultiAssetBuffer(
        buffer: LongByteBuffer,
        era: CardanoEra,
    ): CardanoMultiAsset {
        buffer.validateCursorBounds()
        val startPos = buffer.position()
        val oldLimit = buffer.limit()
        val remaining = oldLimit - startPos
        val tokenCfg = CardanoConfigCache.toPlutusTokenConfig(era.readerDecoderConfig)
        try {
            val typed =
                CardanoParserPool.withBorrowedParser(buffer, startPos, remaining, tokenCfg) { parser ->
                    parser.nextTokenBlocking() ?: throw CborException("Empty multiasset payload")
                    val (_, ma) = streamMultiAssetAtCurrentToken(parser, era.decoderConfig.duplicateMapKeyPolicy, era)
                    if (parser.nextTokenBlocking() != null) {
                        throw CborException("Trailing bytes after multiasset at offset ${parser.currentOffset}")
                    }
                    ma
                }
            buffer.limit(oldLimit)
            buffer.position(oldLimit)
            return typed
        } catch (t: Throwable) {
            buffer.limit(oldLimit)
            buffer.position(startPos)
            throw t
        }
    }

    @JvmSynthetic
    fun decodeMintFromItem(
        item: CborDataItem,
        dupPolicy: DuplicateMapKeyPolicy,
        era: CardanoEra,
    ): CardanoMint {
        val allowEmptyOuter = era < CardanoEra.DIJKSTRA
        val pruneEmptyAndZero = era < CardanoEra.CONWAY
        val outerMap = requireUntaggedMap(item, "mint")
        val pairs = outerMap.entryPairs
        if (pairs.isEmpty()) {
            if (!allowEmptyOuter) {
                throw CborException("Cardano mint map must be non-empty")
            }
            return CardanoMint.trusted(emptyMap())
        }
        val typedOuter = LinkedHashMap<String, Map<String, Long>>(pairs.size)
        for ((policyKey, innerVal) in pairs) {
            val policyBytes = requireBytes(policyKey, "mint.policyId", expectedSize = 28)
            val policyHex = fastHexLower(policyBytes)
            val alreadySeen = typedOuter.containsKey(policyHex)
            if (alreadySeen && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                throw CborException("Duplicate policy_id $policyHex in mint")
            }
            val innerMap = requireUntaggedMap(innerVal, "mint[$policyHex]")
            val innerPairs = innerMap.entryPairs
            if (innerPairs.isEmpty()) {
                if (!pruneEmptyAndZero) {
                    throw CborException("Cardano mint[$policyHex] inner asset map must be non-empty")
                }
                if (!alreadySeen || dupPolicy != DuplicateMapKeyPolicy.KEEP_FIRST) {
                    typedOuter[policyHex] = emptyMap()
                }
                continue
            }
            val typedInner = LinkedHashMap<String, Long>(innerPairs.size)
            for ((assetKey, qtyItem) in innerPairs) {
                val assetBytes = requireBytes(assetKey, "mint.assetName")
                if (assetBytes.size > 32) {
                    throw CborException("mint.assetName expected 0..32 bytes, got ${assetBytes.size}")
                }
                val assetHex = fastHexLower(assetBytes)
                val innerSeen = typedInner.containsKey(assetHex)
                if (innerSeen && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                    throw CborException("Duplicate asset_name '$assetHex' under policy $policyHex in mint")
                }
                val qty = requireInt64(qtyItem, if (pruneEmptyAndZero) "mint.int64" else "mint.nonZeroInt64", allowZero = pruneEmptyAndZero)
                if (!innerSeen || dupPolicy != DuplicateMapKeyPolicy.KEEP_FIRST) {
                    typedInner[assetHex] = qty
                }
            }
            if (pruneEmptyAndZero) {
                typedInner.values.removeIf { it == 0L }
            }
            if (!alreadySeen || dupPolicy != DuplicateMapKeyPolicy.KEEP_FIRST) {
                typedOuter[policyHex] = if (typedInner.isEmpty()) emptyMap() else Collections.unmodifiableMap(typedInner)
            }
        }
        if (pruneEmptyAndZero) {
            typedOuter.entries.removeIf { it.value.isEmpty() }
        }
        val finalPolicies = if (typedOuter.isEmpty()) emptyMap() else Collections.unmodifiableMap(typedOuter)
        return CardanoMint.trusted(finalPolicies)
    }

    @JvmSynthetic
    fun streamMintAtCurrentToken(
        parser: CborParser,
        dupPolicy: DuplicateMapKeyPolicy,
        era: CardanoEra,
    ): CardanoMint {
        val allowEmptyOuter = era < CardanoEra.DIJKSTRA
        val pruneEmptyAndZero = era < CardanoEra.CONWAY
        val tok = parser.currentToken ?: throw CborException("Missing mint")
        if (tok != CborTokenType.START_MAP) {
            throw CborException("mint expected untagged CBOR map, got $tok")
        }
        val typedOuter = LinkedHashMap<String, Map<String, Long>>(boundedCap(parser, 4))
        while (true) {
            val pkTok = parser.nextTokenBlocking() ?: throw CborException("Truncated mint")
            if (pkTok == CborTokenType.END_MAP) break
            val policyBytes = readUntaggedBytes(parser, pkTok, "mint.policyId", expectedSize = 28)
            val policyHex = fastHexLower(policyBytes)
            val alreadySeen = typedOuter.containsKey(policyHex)
            if (alreadySeen && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                throw CborException("Duplicate policy_id $policyHex in mint")
            }
            val innerTok = parser.nextTokenBlocking() ?: throw CborException("Truncated mint[$policyHex]")
            if (innerTok != CborTokenType.START_MAP) {
                throw CborException("mint[$policyHex] expected untagged CBOR map, got $innerTok")
            }
            val typedInner = LinkedHashMap<String, Long>(boundedCap(parser, 4))
            while (true) {
                val akTok = parser.nextTokenBlocking() ?: throw CborException("Truncated mint[$policyHex]")
                if (akTok == CborTokenType.END_MAP) break
                val assetBytes = readUntaggedBytes(parser, akTok, "mint.assetName", expectedSize = null, maxSize = 32)
                val assetHex = fastHexLower(assetBytes)
                val innerSeen = typedInner.containsKey(assetHex)
                if (innerSeen && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                    throw CborException("Duplicate asset_name '$assetHex' under policy $policyHex in mint")
                }
                val qtyTok = parser.nextTokenBlocking() ?: throw CborException("Truncated mint quantity")
                val qty =
                    readInt64AtCurrentToken(
                        parser,
                        qtyTok,
                        if (pruneEmptyAndZero) "mint.int64" else "mint.nonZeroInt64",
                        allowZero = pruneEmptyAndZero,
                    )
                if (!innerSeen || dupPolicy != DuplicateMapKeyPolicy.KEEP_FIRST) {
                    typedInner[assetHex] = qty
                }
            }
            if (pruneEmptyAndZero) {
                typedInner.values.removeIf { it == 0L }
            }
            if (!pruneEmptyAndZero && typedInner.isEmpty()) {
                throw CborException("Cardano mint[$policyHex] inner asset map must be non-empty")
            }
            if (!alreadySeen || dupPolicy != DuplicateMapKeyPolicy.KEEP_FIRST) {
                typedOuter[policyHex] = if (typedInner.isEmpty()) emptyMap() else Collections.unmodifiableMap(typedInner)
            }
        }
        if (pruneEmptyAndZero) {
            typedOuter.entries.removeIf { it.value.isEmpty() }
        }
        if (!allowEmptyOuter && typedOuter.isEmpty()) {
            throw CborException("Cardano mint map must be non-empty")
        }
        val finalPolicies = if (typedOuter.isEmpty()) emptyMap() else Collections.unmodifiableMap(typedOuter)
        return CardanoMint.trusted(finalPolicies)
    }

    @JvmSynthetic
    fun decodeMintBytes(
        bytes: ByteArray,
        era: CardanoEra,
    ): CardanoMint {
        val tokenCfg = CardanoConfigCache.toPlutusTokenConfig(era.readerDecoderConfig)
        return CardanoParserPool.withBorrowedParser(bytes, 0, bytes.size, tokenCfg) { parser ->
            parser.nextTokenBlocking() ?: throw CborException("Empty mint payload")
            val mint = streamMintAtCurrentToken(parser, era.decoderConfig.duplicateMapKeyPolicy, era)
            if (parser.nextTokenBlocking() != null) {
                throw CborException("Trailing bytes after mint at offset ${parser.currentOffset}")
            }
            mint
        }
    }

    @JvmSynthetic
    fun decodeMintBuffer(
        buffer: LongByteBuffer,
        era: CardanoEra,
    ): CardanoMint {
        buffer.validateCursorBounds()
        val startPos = buffer.position()
        val oldLimit = buffer.limit()
        val remaining = oldLimit - startPos
        val tokenCfg = CardanoConfigCache.toPlutusTokenConfig(era.readerDecoderConfig)
        try {
            val mint =
                CardanoParserPool.withBorrowedParser(buffer, startPos, remaining, tokenCfg) { parser ->
                    parser.nextTokenBlocking() ?: throw CborException("Empty mint payload")
                    val m = streamMintAtCurrentToken(parser, era.decoderConfig.duplicateMapKeyPolicy, era)
                    if (parser.nextTokenBlocking() != null) {
                        throw CborException("Trailing bytes after mint at offset ${parser.currentOffset}")
                    }
                    m
                }
            buffer.limit(oldLimit)
            buffer.position(oldLimit)
            return mint
        } catch (t: Throwable) {
            buffer.limit(oldLimit)
            buffer.position(startPos)
            throw t
        }
    }

    private fun requireInt64(
        item: CborDataItem,
        context: String,
        allowZero: Boolean,
    ): Long {
        val intItem = item as? CborInteger ?: throw CborException("$context expected CBOR integer, got ${item.majorType}")
        if (intItem.tag != null) {
            throw CborException("$context expected untagged int64, got tagged $intItem")
        }
        val v = intItem.value
        if (v < MIN_INT64_BIGINT || v > MAX_INT64_BIGINT) {
            throw CborException("$context expected signed int64 (${Long.MIN_VALUE}..${Long.MAX_VALUE}), got $v")
        }
        val longVal = v.toLong()
        if (!allowZero && longVal == 0L) {
            throw CborException("$context must be non-zero, got 0")
        }
        return longVal
    }

    private fun readInt64AtCurrentToken(
        parser: CborParser,
        tok: CborTokenType,
        context: String,
        allowZero: Boolean,
    ): Long {
        if (parser.hasCurrentTag) {
            throw CborException("$context expected untagged int64")
        }
        return when (tok) {
            CborTokenType.UNSIGNED_INTEGER -> {
                val u64 = parser.ulongValue
                if (!allowZero && u64 == 0uL) {
                    throw CborException("$context must be non-zero, got 0")
                }
                if (u64 > Long.MAX_VALUE.toULong()) {
                    throw CborException("$context expected signed int64 (<= ${Long.MAX_VALUE}), got $u64")
                }
                u64.toLong()
            }
            CborTokenType.NEGATIVE_INTEGER -> {
                val rawNegArg = parser.ulongValue
                if (rawNegArg > Long.MAX_VALUE.toULong()) {
                    throw CborException("$context underflows signed int64 (< ${Long.MIN_VALUE})")
                }
                parser.longValue
            }
            else -> throw CborException("$context expected untagged signed int64, got $tok")
        }
    }

    // =========================================================================
    // Withdrawals, Voting Procedures & Proposal Procedures (Conway / Dijkstra)
    // =========================================================================

    @JvmSynthetic
    fun validateWithdrawalsFromItem(
        item: CborDataItem,
        dupPolicy: DuplicateMapKeyPolicy,
        context: String,
    ) {
        val map = requireUntaggedMap(item, context)
        val seen = HashSet<String>(map.entryPairs.size)
        for ((k, v) in map.entryPairs) {
            val rewardHex = fastHexLower(requireRewardAccount(k, "$context.rewardAccount"))
            if (!seen.add(rewardHex) && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                throw CborException("Duplicate reward_account $rewardHex in $context")
            }
            requireCoinBigInt(v, "$context.coin")
        }
    }

    @JvmSynthetic
    fun streamWithdrawalsAtCurrentToken(
        parser: CborParser,
        dupPolicy: DuplicateMapKeyPolicy,
        context: String,
    ) {
        val tok = parser.currentToken ?: throw CborException("Missing $context")
        if (tok != CborTokenType.START_MAP) {
            throw CborException("$context expected untagged CBOR map, got $tok")
        }
        val seen = HashSet<String>(boundedCap(parser, 4))
        while (true) {
            val kTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context")
            if (kTok == CborTokenType.END_MAP) break
            val rewardHex = fastHexLower(readRewardAccountAtCurrentToken(parser, kTok, "$context.rewardAccount"))
            if (!seen.add(rewardHex) && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                throw CborException("Duplicate reward_account $rewardHex in $context")
            }
            val vTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context.coin")
            if (vTok != CborTokenType.UNSIGNED_INTEGER || parser.hasCurrentTag) {
                throw CborException("$context.coin expected untagged unsigned 64-bit integer, got $vTok")
            }
        }
    }

    @JvmSynthetic
    fun validateVotingProceduresFromItem(
        item: CborDataItem,
        dupPolicy: DuplicateMapKeyPolicy,
        context: String,
    ) {
        val outerMap = requireUntaggedMap(item, context)
        val outerPairs = outerMap.entryPairs
        if (outerPairs.isEmpty()) {
            throw CborException("$context map must be non-empty")
        }
        val seenVoters = HashSet<Pair<Int, String>>(outerPairs.size)
        for ((voterItem, innerItem) in outerPairs) {
            val voterArr = requireArray(voterItem, "$context.voter", minSize = 2, maxSize = 2)
            val voterKind = requireUint(voterArr[0], "$context.voter.kind")
            if (voterKind !in 0L..4L) {
                throw CborException("$context.voter.kind expected 0..4, got $voterKind")
            }
            val voterHashHex = fastHexLower(requireBytes(voterArr[1], "$context.voter.hash", expectedSize = 28))
            if (!seenVoters.add(voterKind.toInt() to voterHashHex) && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                throw CborException("Duplicate voter ($voterKind, $voterHashHex) in $context")
            }
            val innerMap = requireUntaggedMap(innerItem, "$context.votes")
            val innerPairs = innerMap.entryPairs
            if (innerPairs.isEmpty()) {
                throw CborException("$context inner gov_action_id map must be non-empty")
            }
            val seenActions = HashSet<Pair<String, Int>>(innerPairs.size)
            for ((govIdItem, procItem) in innerPairs) {
                val govId = parseGovActionIdItem(govIdItem, "$context.gov_action_id")
                if (!seenActions.add(govId) && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                    throw CborException("Duplicate gov_action_id $govId in $context")
                }
                val procArr = requireArray(procItem, "$context.voting_procedure", minSize = 2, maxSize = 2)
                val vote = requireUint(procArr[0], "$context.vote")
                if (vote !in 0L..2L) {
                    throw CborException("$context.vote expected 0..2, got $vote")
                }
                if (!isCborNull(procArr[1])) {
                    validateAnchorItem(procArr[1], "$context.anchor")
                }
            }
        }
    }

    @JvmSynthetic
    fun streamVotingProceduresAtCurrentToken(
        parser: CborParser,
        dupPolicy: DuplicateMapKeyPolicy,
        context: String,
    ) {
        val tok = parser.currentToken ?: throw CborException("Missing $context")
        if (tok != CborTokenType.START_MAP) {
            throw CborException("$context expected untagged CBOR map, got $tok")
        }
        val seenVoters = HashSet<Pair<Int, String>>(boundedCap(parser, 4))
        while (true) {
            val vTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context")
            if (vTok == CborTokenType.END_MAP) break
            requireUntaggedFixedArray(parser, vTok, 2, "$context.voter")
            val kindTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context.voter.kind")
            val voterKind = readBoundedUint(parser, kindTok, 4uL, "$context.voter.kind").toInt()
            val hashTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context.voter.hash")
            val voterHashHex = fastHexLower(readUntaggedBytes(parser, hashTok, "$context.voter.hash", expectedSize = 28))
            requireEndArray(parser, "$context.voter")
            if (!seenVoters.add(voterKind to voterHashHex) && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                throw CborException("Duplicate voter ($voterKind, $voterHashHex) in $context")
            }

            val innerTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context.votes")
            if (innerTok != CborTokenType.START_MAP) {
                throw CborException("$context.votes expected untagged CBOR map, got $innerTok")
            }
            val seenActions = HashSet<Pair<String, Int>>(boundedCap(parser, 4))
            while (true) {
                val gidTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context.votes")
                if (gidTok == CborTokenType.END_MAP) break
                val govId = streamGovActionIdAtCurrentToken(parser, gidTok, "$context.gov_action_id")
                if (!seenActions.add(govId) && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                    throw CborException("Duplicate gov_action_id $govId in $context")
                }
                val procTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context.voting_procedure")
                requireUntaggedFixedArray(parser, procTok, 2, "$context.voting_procedure")
                val voteTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context.vote")
                readBoundedUint(parser, voteTok, 2uL, "$context.vote")
                val anchorOrNullTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context.anchor")
                if (!(anchorOrNullTok == CborTokenType.SIMPLE_VALUE && !parser.hasCurrentTag && parser.ulongValue == 22uL)) {
                    streamAnchorAtCurrentToken(parser, anchorOrNullTok, "$context.anchor")
                }
                requireEndArray(parser, "$context.voting_procedure")
            }
            if (seenActions.isEmpty()) {
                throw CborException("$context inner gov_action_id map must be non-empty")
            }
        }
        if (seenVoters.isEmpty()) {
            throw CborException("$context map must be non-empty")
        }
    }

    @JvmSynthetic
    fun decodeProposalProceduresListFromItem(
        item: CborDataItem,
        era: CardanoEra,
        context: String,
    ): List<CardanoProposalProcedure> {
        val tag = item.tag
        if (tag != null) {
            if (tag.ulongValue != SET_TAG_ULONG || tag.tag != null) {
                throw CborException("Unexpected CBOR tag $tag on $context (expected untagged or #6.258)")
            }
            if (!era.allowSetTag258) {
                throw CborException("Cardano era $era forbids CBOR Tag 258 (#6.258) on $context")
            }
        }
        val arr = item as? CborArray ?: throw CborException("$context expected CBOR array, got ${item.majorType}")
        if (arr.isEmpty()) {
            throw CborException("$era $context must be non-empty")
        }
        val seen = if (era.rejectDuplicateSetElements) LinkedHashSet<CardanoProposalProcedure>(arr.size) else null
        val out = ArrayList<CardanoProposalProcedure>(arr.size)
        for (elem in arr) {
            val decoded = decodeProposalProcedureFromItem(elem, era)
            if (seen != null && !seen.add(decoded)) {
                throw CborException("Duplicate proposal_procedure in $era $context")
            }
            out.add(decoded)
        }
        return Collections.unmodifiableList(out)
    }

    @JvmSynthetic
    fun streamProposalProceduresListAtCurrentToken(
        parser: CborParser,
        era: CardanoEra,
        context: String,
    ): List<CardanoProposalProcedure> {
        var cur = parser.currentToken ?: throw CborException("Missing $context")
        if (cur == CborTokenType.TAG) {
            val tagVal = parser.tagValue
            cur = parser.nextTokenBlocking() ?: throw CborException("Truncated tagged $context")
            if (cur == CborTokenType.TAG || tagVal != SET_TAG_ULONG) {
                throw CborException("Unexpected CBOR tag #$tagVal on $context (expected untagged or #6.258)")
            }
            if (!era.allowSetTag258) {
                throw CborException("Cardano era $era forbids CBOR Tag 258 (#6.258) on $context")
            }
        }
        if (cur != CborTokenType.START_ARRAY) {
            throw CborException("$context expected CBOR array, got $cur")
        }
        val cap = boundedCap(parser, 4)
        val seen = if (era.rejectDuplicateSetElements) LinkedHashSet<CardanoProposalProcedure>(cap) else null
        val out = ArrayList<CardanoProposalProcedure>(cap)
        while (true) {
            val elemTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context")
            if (elemTok == CborTokenType.END_ARRAY) break
            val decoded = streamProposalProcedureAtCurrentToken(parser, elemTok, era)
            if (seen != null && !seen.add(decoded)) {
                throw CborException("Duplicate proposal_procedure in $era $context")
            }
            out.add(decoded)
        }
        if (out.isEmpty()) {
            throw CborException("$era $context must be non-empty")
        }
        return Collections.unmodifiableList(out)
    }

    @JvmSynthetic
    fun decodeProposalProcedureFromItem(
        item: CborDataItem,
        era: CardanoEra,
    ): CardanoProposalProcedure {
        val arr = requireArray(item, "proposal_procedure", minSize = 4, maxSize = 4)
        val depositU64 = requireUintULong(arr[0], "proposal_procedure.deposit")
        val rewardAccount = requireRewardAccount(arr[1], "proposal_procedure.reward_account")
        val govActionArr = requireArray(arr[2], "proposal_procedure.gov_action", minSize = 1, maxSize = 5)
        val (actionTag, threshold) = validateGovActionArray(govActionArr, era)
        val (anchorUrl, anchorHash) = validateAnchorItem(arr[3], "proposal_procedure.anchor")
        return CardanoProposalProcedure.trusted(
            deposit = depositU64.toLong(),
            ownedRewardAccount = rewardAccount,
            govActionTag = actionTag,
            detachedGovAction = detachGovAction(govActionArr),
            committeeThreshold = threshold,
            anchorUrl = anchorUrl,
            ownedAnchorHash = anchorHash,
        )
    }

    @JvmSynthetic
    fun streamProposalProcedureAtCurrentToken(
        parser: CborParser,
        tok: CborTokenType,
        era: CardanoEra,
    ): CardanoProposalProcedure {
        requireUntaggedFixedArray(parser, tok, 4, "proposal_procedure")
        val depTok = parser.nextTokenBlocking() ?: throw CborException("Truncated proposal_procedure.deposit")
        if (depTok != CborTokenType.UNSIGNED_INTEGER || parser.hasCurrentTag) {
            throw CborException("proposal_procedure.deposit expected untagged unsigned 64-bit integer, got $depTok")
        }
        val depositBits = parser.ulongValue.toLong()

        val rewTok = parser.nextTokenBlocking() ?: throw CborException("Truncated proposal_procedure.reward_account")
        val rewardAccount = readRewardAccountAtCurrentToken(parser, rewTok, "proposal_procedure.reward_account")

        val govTok = parser.nextTokenBlocking() ?: throw CborException("Truncated proposal_procedure.gov_action")
        if (govTok != CborTokenType.START_ARRAY) {
            throw CborException("proposal_procedure.gov_action expected untagged CBOR array, got $govTok")
        }
        val govItem = parser.readCurrentDetachedUnmodifiableDataItemBlocking()
        val govArr = govItem as? CborArray ?: throw CborException("proposal_procedure.gov_action expected CBOR array")
        val (actionTag, threshold) = validateGovActionArray(govArr, era)

        val anchorTok = parser.nextTokenBlocking() ?: throw CborException("Truncated proposal_procedure.anchor")
        val (anchorUrl, anchorHash) = streamAnchorAtCurrentToken(parser, anchorTok, "proposal_procedure.anchor")
        requireEndArray(parser, "proposal_procedure")

        return CardanoProposalProcedure.trusted(
            deposit = depositBits,
            ownedRewardAccount = rewardAccount,
            govActionTag = actionTag,
            detachedGovAction = govArr,
            committeeThreshold = threshold,
            anchorUrl = anchorUrl,
            ownedAnchorHash = anchorHash,
        )
    }

    @JvmSynthetic
    fun decodeProposalProcedureBytes(
        bytes: ByteArray,
        era: CardanoEra,
    ): CardanoProposalProcedure {
        val tokenCfg = CardanoConfigCache.toPlutusTokenConfig(era.readerDecoderConfig)
        return CardanoParserPool.withBorrowedParser(bytes, 0, bytes.size, tokenCfg) { parser ->
            val first = parser.nextTokenBlocking() ?: throw CborException("Empty proposal_procedure payload")
            val prop = streamProposalProcedureAtCurrentToken(parser, first, era)
            if (parser.nextTokenBlocking() != null) {
                throw CborException("Trailing bytes after proposal_procedure at offset ${parser.currentOffset}")
            }
            prop
        }
    }

    @JvmSynthetic
    fun decodeProposalProcedureBuffer(
        buffer: LongByteBuffer,
        era: CardanoEra,
    ): CardanoProposalProcedure {
        buffer.validateCursorBounds()
        val startPos = buffer.position()
        val oldLimit = buffer.limit()
        val remaining = oldLimit - startPos
        val tokenCfg = CardanoConfigCache.toPlutusTokenConfig(era.readerDecoderConfig)
        try {
            val prop =
                CardanoParserPool.withBorrowedParser(buffer, startPos, remaining, tokenCfg) { parser ->
                    val first = parser.nextTokenBlocking() ?: throw CborException("Empty proposal_procedure payload")
                    val p = streamProposalProcedureAtCurrentToken(parser, first, era)
                    if (parser.nextTokenBlocking() != null) {
                        throw CborException("Trailing bytes after proposal_procedure at offset ${parser.currentOffset}")
                    }
                    p
                }
            buffer.limit(oldLimit)
            buffer.position(oldLimit)
            return prop
        } catch (t: Throwable) {
            buffer.limit(oldLimit)
            buffer.position(startPos)
            throw t
        }
    }

    @JvmSynthetic
    fun detachGovAction(govAction: CborArray): CborArray =
        Cbor.detachRawSliceUnmodifiable(govAction)

    @JvmSynthetic
    fun validateGovActionArray(
        govAction: CborArray,
        era: CardanoEra,
    ): Pair<Int, UnitInterval?> {
        if (govAction.tag != null) {
            throw CborException("Unexpected CBOR tag ${govAction.tag} on gov_action")
        }
        if (govAction.isEmpty()) {
            throw CborException("gov_action must not be empty")
        }
        val tagU64 = requireUintULong(govAction[0], "gov_action.tag")
        if (tagU64 > 6uL) {
            throw CborException("Invalid gov_action tag $tagU64 (expected 0..6)")
        }
        val tag = tagU64.toInt()
        val dupPolicy = era.decoderConfig.duplicateMapKeyPolicy
        when (tag) {
            0 -> {
                if (govAction.size != 4) {
                    throw CborException("parameter_change_action (tag 0) expected 4 elements, got ${govAction.size}")
                }
                validateNullableGovActionIdItem(govAction[1], "parameter_change_action.gov_action_id")
                requireUntaggedMap(govAction[2], "parameter_change_action.protocol_param_update")
                validateNullableHash28(govAction[3], "parameter_change_action.policy_hash")
                return 0 to null
            }
            1 -> {
                if (govAction.size != 3) {
                    throw CborException("hard_fork_initiation_action (tag 1) expected 3 elements, got ${govAction.size}")
                }
                validateNullableGovActionIdItem(govAction[1], "hard_fork_initiation_action.gov_action_id")
                val pv = requireArray(govAction[2], "hard_fork_initiation_action.protocol_version", minSize = 2, maxSize = 2)
                requireUintULong(pv[0], "protocol_version.major")
                requireUintULong(pv[1], "protocol_version.minor")
                return 1 to null
            }
            2 -> {
                if (govAction.size != 3) {
                    throw CborException("treasury_withdrawals_action (tag 2) expected 3 elements, got ${govAction.size}")
                }
                validateWithdrawalsFromItem(govAction[1], dupPolicy, "treasury_withdrawals_action.withdrawals")
                validateNullableHash28(govAction[2], "treasury_withdrawals_action.policy_hash")
                return 2 to null
            }
            3 -> {
                if (govAction.size != 2) {
                    throw CborException("no_confidence (tag 3) expected 2 elements, got ${govAction.size}")
                }
                validateNullableGovActionIdItem(govAction[1], "no_confidence.gov_action_id")
                return 3 to null
            }
            4 -> {
                if (govAction.size != 5) {
                    throw CborException("update_committee (tag 4) expected 5 elements, got ${govAction.size}")
                }
                validateNullableGovActionIdItem(govAction[1], "update_committee.gov_action_id")
                CborSet.fromDataItem(govAction[2], era, nonEmpty = false) { CardanoCredential.fromDataItem(it) }
                val addedMap = requireUntaggedMap(govAction[3], "update_committee.added_members")
                val seenAdded = HashSet<CardanoCredential>(addedMap.entryPairs.size)
                for ((credItem, epochItem) in addedMap.entryPairs) {
                    val cred = CardanoCredential.fromDataItem(credItem)
                    if (!seenAdded.add(cred) && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                        throw CborException("Duplicate committee_cold_credential $cred in update_committee")
                    }
                    requireUintULong(epochItem, "update_committee.epoch")
                }
                val threshold = UnitInterval.fromDataItem(govAction[4], era)
                return 4 to threshold
            }
            5 -> {
                if (govAction.size != 3) {
                    throw CborException("new_constitution (tag 5) expected 3 elements, got ${govAction.size}")
                }
                validateNullableGovActionIdItem(govAction[1], "new_constitution.gov_action_id")
                val constArr = requireArray(govAction[2], "new_constitution.constitution", minSize = 2, maxSize = 2)
                validateAnchorItem(constArr[0], "constitution.anchor")
                validateNullableHash28(constArr[1], "constitution.script_hash")
                return 5 to null
            }
            else -> {
                if (govAction.size != 1) {
                    throw CborException("info_action (tag 6) expected 1 element, got ${govAction.size}")
                }
                return 6 to null
            }
        }
    }

    private fun validateNullableGovActionIdItem(
        item: CborDataItem,
        context: String,
    ) {
        if (!isCborNull(item)) {
            parseGovActionIdItem(item, context)
        }
    }

    private fun parseGovActionIdItem(
        item: CborDataItem,
        context: String,
    ): Pair<String, Int> {
        val arr = requireArray(item, context, minSize = 2, maxSize = 2)
        val txIdHex = fastHexLower(requireBytes(arr[0], "$context.txId", expectedSize = 32))
        val ixU64 = requireUintULong(arr[1], "$context.govActionIx")
        if (ixU64 > 65_535uL) {
            throw CborException("$context.govActionIx expected uint16 (0..65535), got $ixU64")
        }
        return txIdHex to ixU64.toInt()
    }

    private fun streamGovActionIdAtCurrentToken(
        parser: CborParser,
        tok: CborTokenType,
        context: String,
    ): Pair<String, Int> {
        requireUntaggedFixedArray(parser, tok, 2, context)
        val txTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context.txId")
        val txIdHex = fastHexLower(readUntaggedBytes(parser, txTok, "$context.txId", expectedSize = 32))
        val ixTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context.govActionIx")
        val ix = readBoundedUint(parser, ixTok, 65_535uL, "$context.govActionIx").toInt()
        requireEndArray(parser, context)
        return txIdHex to ix
    }

    private fun validateNullableHash28(
        item: CborDataItem,
        context: String,
    ) {
        if (!isCborNull(item)) {
            requireBytes(item, context, expectedSize = 28)
        }
    }

    @JvmSynthetic
    fun validateAnchorUrl(
        url: String,
        context: String,
    ) {
        val utf8Len = url.encodeToByteArray().size
        if (utf8Len > 128) {
            throw CborException("$context expected UTF-8 text .size (0..128), got $utf8Len bytes")
        }
    }

    private fun validateAnchorItem(
        item: CborDataItem,
        context: String,
    ): Pair<String, ByteArray> {
        val arr = requireArray(item, context, minSize = 2, maxSize = 2)
        val tstr = arr[0] as? CborTextString ?: throw CborException("$context.url expected CBOR text string, got ${arr[0].majorType}")
        if (tstr.tag != null) {
            throw CborException("Unexpected CBOR tag ${tstr.tag} on $context.url")
        }
        val url = tstr.value
        validateAnchorUrl(url, "$context.url")
        val hash = requireBytes(arr[1], "$context.dataHash", expectedSize = 32)
        return url to hash
    }

    private fun streamAnchorAtCurrentToken(
        parser: CborParser,
        tok: CborTokenType,
        context: String,
    ): Pair<String, ByteArray> {
        requireUntaggedFixedArray(parser, tok, 2, context)
        val urlTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context.url")
        if (urlTok != CborTokenType.TEXT_STRING && urlTok != CborTokenType.START_INDEFINITE_TEXT_STRING) {
            throw CborException("$context.url expected untagged CBOR text string, got $urlTok")
        }
        val url = parser.readTextBlocking()
        validateAnchorUrl(url, "$context.url")
        val hashTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context.dataHash")
        val hash = readUntaggedBytes(parser, hashTok, "$context.dataHash", expectedSize = 32)
        requireEndArray(parser, context)
        return url to hash
    }

    // =========================================================================
    // Low-Level Untagged AST & Token Primitives
    // =========================================================================

    @JvmSynthetic
    fun requireUntaggedMap(
        item: CborDataItem,
        context: String,
    ): CborMap {
        val map = item as? CborMap ?: throw CborException("$context expected CBOR map, got ${item.majorType}")
        if (map.tag != null) {
            throw CborException("Unexpected CBOR tag ${map.tag} on $context")
        }
        return map
    }

    @JvmSynthetic
    fun enforceAstMapDuplicatePolicy(
        map: CborMap,
        dupPolicy: DuplicateMapKeyPolicy,
        context: String,
    ) {
        if (dupPolicy != DuplicateMapKeyPolicy.REJECT) return
        val pairs = map.entryPairs
        if (pairs.size <= 1) return
        val seen = HashSet<CborDataItem>(pairs.size)
        for ((k, _) in pairs) {
            if (!seen.add(k)) {
                throw CborException("Duplicate CBOR map key $k in $context")
            }
        }
    }

    @JvmSynthetic
    fun enforceAstDuplicateKeysRecursively(
        root: CborDataItem,
        dupPolicy: DuplicateMapKeyPolicy,
        context: String,
    ) {
        if (dupPolicy != DuplicateMapKeyPolicy.REJECT) return
        val stack = ArrayDeque<CborDataItem>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            when (val cur = stack.removeLast()) {
                is CborMap -> {
                    val pairs = cur.entryPairs
                    if (pairs.size > 1) {
                        val seen = HashSet<CborDataItem>(pairs.size)
                        for ((k, _) in pairs) {
                            if (!seen.add(k)) {
                                throw CborException("Duplicate CBOR map key $k in $context")
                            }
                        }
                    }
                    for ((k, v) in pairs) {
                        stack.addLast(v)
                        stack.addLast(k)
                    }
                }
                is CborArray -> {
                    for (elem in cur) {
                        stack.addLast(elem)
                    }
                }
                else -> Unit
            }
        }
    }

    @JvmSynthetic
    fun isPlutusConstrTag(tagValue: ULong): Boolean =
        tagValue == 102uL || tagValue in 121uL..127uL || tagValue in 1280uL..1400uL

    @JvmSynthetic
    fun validateStreamLedgerTag(
        tagValue: ULong,
        innerToken: CborTokenType,
        allowSetTag258: Boolean,
        context: String = "ledger value",
    ) {
        if (innerToken == CborTokenType.TAG) {
            throw CborException("Nested CBOR tag #$tagValue in $context")
        }
        when {
            tagValue == 2uL || tagValue == 3uL -> {
                if (innerToken != CborTokenType.BYTE_STRING) {
                    throw CborException("CBOR bignum tag #$tagValue must wrap a byte string in $context")
                }
            }
            tagValue == 24uL -> {
                if (innerToken != CborTokenType.BYTE_STRING) {
                    throw CborException("CBOR Tag 24 (#6.24) must wrap a byte string in $context")
                }
            }
            tagValue == 30uL -> {
                if (innerToken != CborTokenType.START_ARRAY) {
                    throw CborException("CBOR rational tag #30 must wrap an array in $context")
                }
            }
            tagValue == 258uL -> {
                if (!allowSetTag258) {
                    throw CborException("CBOR Tag 258 (#6.258) is forbidden in $context")
                }
                if (innerToken != CborTokenType.START_ARRAY) {
                    throw CborException("CBOR set tag #258 must wrap an array in $context")
                }
            }
            tagValue == 259uL -> {
                if (innerToken != CborTokenType.START_MAP) {
                    throw CborException("CBOR explicit map tag #259 must wrap a map in $context")
                }
            }
            isPlutusConstrTag(tagValue) -> {
                if (innerToken != CborTokenType.START_ARRAY) {
                    throw CborException("Plutus constructor tag #$tagValue must wrap an array in $context")
                }
            }
            else -> throw CborException("Unexpected CBOR tag #$tagValue in $context")
        }
    }

    @JvmSynthetic
    fun validateAstLedgerTagsRecursively(
        root: CborDataItem,
        context: String,
        allowSetTag258: Boolean,
    ) {
        val stack = ArrayDeque<CborDataItem>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val t = cur.tag
            if (t != null) {
                if (t.tag != null) {
                    throw CborException("Nested CBOR tag $t in $context")
                }
                val tv = t.ulongValue
                when {
                    tv == 2uL || tv == 3uL -> {
                        if (cur !is CborByteString) {
                            throw CborException("CBOR bignum tag #$tv must wrap a byte string in $context")
                        }
                    }
                    tv == 24uL -> {
                        if (cur !is CborByteString) {
                            throw CborException("CBOR Tag 24 (#6.24) must wrap a byte string in $context")
                        }
                    }
                    tv == 30uL -> {
                        if (cur !is CborArray) {
                            throw CborException("CBOR rational tag #30 must wrap an array in $context")
                        }
                    }
                    tv == 258uL -> {
                        if (!allowSetTag258) {
                            throw CborException("CBOR Tag 258 (#6.258) is forbidden in $context")
                        }
                        if (cur !is CborArray) {
                            throw CborException("CBOR set tag #258 must wrap an array in $context")
                        }
                    }
                    tv == 259uL -> {
                        if (cur !is CborMap) {
                            throw CborException("CBOR explicit map tag #259 must wrap a map in $context")
                        }
                    }
                    isPlutusConstrTag(tv) -> {
                        if (cur !is CborArray) {
                            throw CborException("Plutus constructor tag #$tv must wrap an array in $context")
                        }
                    }
                    else -> throw CborException("Unexpected CBOR tag #$tv in $context")
                }
            }
            when (cur) {
                is CborMap -> {
                    for ((k, v) in cur.entryPairs) {
                        stack.addLast(v)
                        stack.addLast(k)
                    }
                }
                is CborArray -> {
                    for (elem in cur) {
                        stack.addLast(elem)
                    }
                }
                else -> Unit
            }
        }
    }

    @JvmSynthetic
    fun normalizeMapAstDuplicates(
        map: CborMap,
        dupPolicy: DuplicateMapKeyPolicy,
    ): CborMap {
        if (dupPolicy == DuplicateMapKeyPolicy.KEEP_ALL) return map
        val pairs = map.entryPairs
        if (pairs.size <= 1) return map
        val normalized = LinkedHashMap<CborDataItem, CborDataItem>(pairs.size)
        for ((k, v) in pairs) {
            val normK = normalizeItemDuplicates(k, dupPolicy)
            val normV = normalizeItemDuplicates(v, dupPolicy)
            if (!normalized.containsKey(normK) || dupPolicy != DuplicateMapKeyPolicy.KEEP_FIRST) {
                normalized[normK] = normV
            }
        }
        return Cbor.detachRawSliceUnmodifiable(CborMap(normalized, map.tag, map.chunked))
    }

    private fun normalizeItemDuplicates(
        item: CborDataItem,
        dupPolicy: DuplicateMapKeyPolicy,
    ): CborDataItem =
        when (item) {
            is CborMap ->
                if (item.entryPairs.size != item.size) {
                    normalizeMapAstDuplicates(item, dupPolicy)
                } else {
                    var changed = false
                    val out = LinkedHashMap<CborDataItem, CborDataItem>(item.size)
                    for ((k, v) in item.entryPairs) {
                        val nk = normalizeItemDuplicates(k, dupPolicy)
                        val nv = normalizeItemDuplicates(v, dupPolicy)
                        if (nk !== k || nv !== v) changed = true
                        out[nk] = nv
                    }
                    if (changed) Cbor.detachRawSliceUnmodifiable(CborMap(out, item.tag, item.chunked)) else item
                }
            is CborArray -> {
                var changed = false
                val out = ArrayList<CborDataItem>(item.size)
                for (e in item) {
                    val ne = normalizeItemDuplicates(e, dupPolicy)
                    if (ne !== e) changed = true
                    out.add(ne)
                }
                if (changed) Cbor.detachRawSliceUnmodifiable(CborArray(out, item.tag, item.chunked, item.preserveIndefiniteFraming)) else item
            }
            else -> item
        }

    private fun readUntaggedBytes(
        parser: CborParser,
        tok: CborTokenType,
        context: String,
        expectedSize: Int?,
        maxSize: Int = Int.MAX_VALUE,
    ): ByteArray {
        if (tok != CborTokenType.BYTE_STRING && tok != CborTokenType.START_INDEFINITE_BYTE_STRING) {
            throw CborException("$context expected untagged CBOR byte string, got $tok")
        }
        if (tok == CborTokenType.BYTE_STRING) {
            val len = parser.currentLength
            if (expectedSize != null && len != expectedSize.toLong()) {
                parser.skipChildrenBlocking()
                throw CborException("$context expected $expectedSize bytes, got $len")
            }
            if (len > maxSize.toLong()) {
                parser.skipChildrenBlocking()
                throw CborException("$context expected at most $maxSize bytes, got $len")
            }
        }
        val out = parser.readBytesBlocking()
        if (expectedSize != null) {
            checkHashSize(out, expectedSize, context)
        } else if (out.size > maxSize) {
            throw CborException("$context expected at most $maxSize bytes, got ${out.size}")
        }
        return out
    }

    private fun requireUntaggedFixedArray(
        parser: CborParser,
        tok: CborTokenType,
        expectedSize: Int,
        context: String,
    ) {
        if (tok != CborTokenType.START_ARRAY) {
            throw CborException("$context expected untagged CBOR array, got $tok")
        }
        if (!parser.isCurrentIndefinite && parser.currentLength != expectedSize.toLong()) {
            throw CborException("$context expected array size in $expectedSize..$expectedSize, got ${parser.currentLength}")
        }
    }

    private fun requireEndArray(
        parser: CborParser,
        context: String,
    ) {
        val endTok = parser.nextTokenBlocking()
        if (endTok != CborTokenType.END_ARRAY) {
            throw CborException("$context expected END_ARRAY, got $endTok")
        }
    }

    private fun readBoundedUint(
        parser: CborParser,
        tok: CborTokenType,
        maxInclusive: ULong,
        context: String,
    ): ULong {
        if (tok != CborTokenType.UNSIGNED_INTEGER || parser.hasCurrentTag) {
            throw CborException("$context expected untagged unsigned integer, got $tok")
        }
        val u64 = parser.ulongValue
        if (u64 > maxInclusive) {
            throw CborException("$context expected 0..$maxInclusive, got $u64")
        }
        return u64
    }

    private fun boundedCap(
        parser: CborParser,
        defaultIndefiniteCap: Int,
    ): Int {
        if (parser.isCurrentIndefinite) return defaultIndefiniteCap
        val len = parser.currentLength
        if (len <= 0L) return 0
        return minOf(len, 4096L).toInt()
    }
}
