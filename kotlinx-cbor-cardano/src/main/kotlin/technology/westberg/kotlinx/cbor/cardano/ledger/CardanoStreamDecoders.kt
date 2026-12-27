package technology.westberg.kotlinx.cbor.cardano.ledger

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborTokenType
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.CardanoConfigCache
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.CardanoParserPool
import technology.westberg.kotlinx.cbor.cardano.CborOrderedMap
import technology.westberg.kotlinx.cbor.cardano.CborSet
import technology.westberg.kotlinx.cbor.cardano.KeepRaw
import technology.westberg.kotlinx.cbor.cardano.PlutusData
import technology.westberg.kotlinx.cbor.cardano.UnitInterval
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborEmbedded
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMajorType
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import java.math.BigInteger
import java.util.AbstractMap
import java.util.AbstractSet
import java.util.Arrays
import java.util.Collections

@get:JvmSynthetic
internal val CardanoEra.readerDecoderConfig: CborDecoderConfig
    get() = CardanoConfigCache.readerConfig(this)

private val TAG24_ULONG: ULong = CborTag.ENCODED_CBOR.toULong()
private val SET_TAG_ULONG: ULong = CborSet.SET_TAG.toULong()
private val AUX_MAP_TAG_ULONG: ULong = CborTag.EXPLICIT_MAP.toULong()
private const val BLOCKFETCH_MSG_BLOCK_TAG: ULong = 4uL
internal const val MAX_BLOCK_TAG24_ENVELOPES: Int = 4

internal object CardanoStreamDecoders {
    private class CardanoByteSource(
        val array: ByteArray?,
        val buffer: LongByteBuffer?,
    ) {
        fun byteAt(offset: Long): Int =
            if (array != null) {
                array[offset.toInt()].toInt() and 0xff
            } else {
                buffer!!.get(offset).toInt() and 0xff
            }

        fun copyRange(
            offset: Long,
            length: Int,
        ): ByteArray =
            if (array != null) {
                val start = offset.toInt()
                array.copyOfRange(start, start + length)
            } else {
                buffer!!.copyRange(offset, length)
            }

        fun copyCheckedSlice(
            startOffset: Long,
            endOffset: Long,
        ): ByteArray {
            val lenLong = endOffset - startOffset
            if (lenLong < 0L || lenLong > Int.MAX_VALUE.toLong()) {
                throw CborException("KeepRaw retained slice length ($lenLong bytes) exceeds ByteArray capacity (${Int.MAX_VALUE})")
            }
            return copyRange(startOffset, lenLong.toInt())
        }
    }

    private class ConsumedHolder {
        var bytesConsumed: Long = 0L
    }

    private inline fun <T> withBorrowedSourceParser(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        config: CborDecoderConfig,
        block: (CborParser) -> T,
    ): T {
        val arr = source.array
        return if (arr != null) {
            CardanoParserPool.withBorrowedParser(arr, offset.toInt(), length.toInt(), config, block)
        } else {
            CardanoParserPool.withBorrowedParser(source.buffer!!, offset, length, config, block)
        }
    }

    private inline fun <T> withBorrowedLedgerParser(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        config: CborDecoderConfig,
        block: (CborParser) -> T,
    ): T = withBorrowedSourceParser(source, offset, length, CardanoConfigCache.toPlutusTokenConfig(config), block)

    private inline fun <T> withBorrowedLedgerBytesParser(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        config: CborDecoderConfig,
        block: (CborParser) -> T,
    ): T = CardanoParserPool.withBorrowedParser(bytes, offset, length, CardanoConfigCache.toPlutusTokenConfig(config), block)

    private fun skipAndValidateRawExtensionValue(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        effectiveConfig: CborDecoderConfig,
    ) {
        val depth = parser.nestingDepth
        val startAbs = baseOffset + parser.currentOffset
        parser.skipChildrenBlocking()
        val endAbs = baseOffset + parser.streamOffset
        val len = endAbs - startAbs
        if (
            len > 1L &&
            (
                effectiveConfig.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.REJECT ||
                    effectiveConfig.validateBignumTags ||
                    !effectiveConfig.allowIndefiniteLength
            )
        ) {
            val valConfig = KeepRaw.reduceNestingDepth(effectiveConfig, depth)
            withBorrowedSourceParser(source, startAbs, len, valConfig) { subParser ->
                if (subParser.nextTokenBlocking() != null) {
                    subParser.skipChildrenBlocking()
                }
            }
        }
    }

    private fun skipAndValidateLedgerValue(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        effectiveConfig: CborDecoderConfig,
        allowSetTag258: Boolean = true,
        context: String = "ledger value",
    ) {
        val depth = parser.nestingDepth
        val startAbs = baseOffset + parser.currentOffset
        parser.skipChildrenBlocking()
        val endAbs = baseOffset + parser.streamOffset
        val len = endAbs - startAbs
        if (len > 1L) {
            val valConfig = KeepRaw.reduceNestingDepth(effectiveConfig, depth)
            withBorrowedSourceParser(source, startAbs, len, valConfig) { subParser ->
                while (true) {
                    val tok = subParser.nextTokenBlocking() ?: break
                    if (tok == CborTokenType.TAG) {
                        val tv = subParser.tagValue
                        val innerTok =
                            subParser.nextTokenBlocking()
                                ?: throw CborException("Truncated tagged value for #$tv in $context")
                        CardanoLedgerValidation.validateStreamLedgerTag(tv, innerTok, allowSetTag258, context)
                    }
                }
            }
        }
    }

    private inline fun <T> executeBytesDecode(
        bytes: ByteArray,
        requireFullInput: Boolean,
        maxMessageBytes: Long,
        context: String,
        block: (CardanoByteSource, Long, Long, ConsumedHolder) -> T,
    ): T {
        val len = bytes.size.toLong()
        if (requireFullInput && len > maxMessageBytes) {
            throw CborException("$context payload length ($len bytes) exceeds maxMessageBytes ($maxMessageBytes)")
        }
        val consumed = ConsumedHolder()
        val source = CardanoByteSource(array = bytes, buffer = null)
        val result = block(source, 0L, len, consumed)
        if (!requireFullInput && consumed.bytesConsumed > maxMessageBytes) {
            throw CborException("$context payload length (${consumed.bytesConsumed} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
        }
        return result
    }

    private inline fun <T> executeBufferDecode(
        buffer: LongByteBuffer,
        requireFullInput: Boolean,
        maxMessageBytes: Long,
        context: String,
        block: (CardanoByteSource, Long, Long, ConsumedHolder) -> T,
    ): T {
        buffer.validateCursorBounds()
        val startPos = buffer.position()
        val oldLimit = buffer.limit()
        val remaining = oldLimit - startPos
        if (requireFullInput && remaining > maxMessageBytes) {
            throw CborException("$context payload length ($remaining bytes) exceeds maxMessageBytes ($maxMessageBytes)")
        }
        val consumed = ConsumedHolder()
        val source = CardanoByteSource(array = null, buffer = buffer)
        try {
            val result = block(source, startPos, remaining, consumed)
            if (!requireFullInput && consumed.bytesConsumed > maxMessageBytes) {
                throw CborException("$context payload length (${consumed.bytesConsumed} bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            buffer.limit(oldLimit)
            buffer.position(if (requireFullInput) oldLimit else startPos + consumed.bytesConsumed)
            return result
        } catch (t: Throwable) {
            buffer.limit(oldLimit)
            buffer.position(startPos)
            throw t
        }
    }

    // =========================================================================
    // Block transaction streaming (Shelley..Dijkstra, HFC, BlockFetch, Tag 24)
    // =========================================================================

    fun decodeBlockTransactionsAuto(
        bytes: ByteArray,
        explicitConfig: CborDecoderConfig?,
        requireFullInput: Boolean = true,
    ): List<CardanoTransaction> {
        val maxMsg = (explicitConfig ?: CardanoEra.CONWAY.readerDecoderConfig).streamConstraints.maxDocumentBytes
        return executeBytesDecode(bytes, requireFullInput, maxMsg, "CardanoBlock") { source, offset, len, consumed ->
            decodeBlockSlice(
                source = source,
                offset = offset,
                length = len,
                expectedEra = null,
                explicitConfig = explicitConfig,
                requireFullInput = requireFullInput,
                consumedOut = consumed,
            )
        }
    }

    fun decodeBlockTransactionsAuto(
        buffer: LongByteBuffer,
        explicitConfig: CborDecoderConfig?,
        requireFullInput: Boolean = true,
    ): List<CardanoTransaction> {
        val maxMsg = (explicitConfig ?: CardanoEra.CONWAY.readerDecoderConfig).streamConstraints.maxDocumentBytes
        return executeBufferDecode(buffer, requireFullInput, maxMsg, "CardanoBlock") { source, offset, len, consumed ->
            decodeBlockSlice(
                source = source,
                offset = offset,
                length = len,
                expectedEra = null,
                explicitConfig = explicitConfig,
                requireFullInput = requireFullInput,
                consumedOut = consumed,
            )
        }
    }

    fun decodeBlockTransactionsForEra(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig,
        requireFullInput: Boolean = true,
    ): List<CardanoTransaction> {
        if (era == CardanoEra.BYRON) {
            throw CborException("Byron blocks are not supported by CardanoTransactionReader")
        }
        val maxMsg = config.streamConstraints.maxDocumentBytes
        return executeBytesDecode(bytes, requireFullInput, maxMsg, "CardanoBlock") { source, offset, len, consumed ->
            decodeBlockSlice(
                source = source,
                offset = offset,
                length = len,
                expectedEra = era,
                explicitConfig = config,
                requireFullInput = requireFullInput,
                consumedOut = consumed,
            )
        }
    }

    fun decodeBlockTransactionsForEra(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig,
        requireFullInput: Boolean = true,
    ): List<CardanoTransaction> {
        if (era == CardanoEra.BYRON) {
            throw CborException("Byron blocks are not supported by CardanoTransactionReader")
        }
        val maxMsg = config.streamConstraints.maxDocumentBytes
        return executeBufferDecode(buffer, requireFullInput, maxMsg, "CardanoBlock") { source, offset, len, consumed ->
            decodeBlockSlice(
                source = source,
                offset = offset,
                length = len,
                expectedEra = era,
                explicitConfig = config,
                requireFullInput = requireFullInput,
                consumedOut = consumed,
            )
        }
    }

    private fun decodeBlockSlice(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        expectedEra: CardanoEra?,
        explicitConfig: CborDecoderConfig?,
        requireFullInput: Boolean,
        consumedOut: ConsumedHolder?,
    ): List<CardanoTransaction> {
        var curSource = source
        var curOffset = offset
        var curLength = length
        var curExpectedEra = expectedEra
        var curAccumulatedDepth = 0
        var curRequireFullInput = requireFullInput
        var curConsumedOut = consumedOut
        var unwrappedEnvelopes = 0
        var sawChunkedTag24 = false

        while (true) {
            val probeBase =
                explicitConfig
                    ?: curExpectedEra?.readerDecoderConfig
                    ?: peekFastBlockEraConfig(curSource, curOffset, curLength)
            val probeConfig = KeepRaw.reduceNestingDepth(probeBase, curAccumulatedDepth)
            if (curRequireFullInput && curLength > probeConfig.streamConstraints.maxDocumentBytes) {
                throw CborException(
                    "CardanoBlock payload length ($curLength bytes) exceeds maxDocumentBytes (${probeConfig.streamConstraints.maxDocumentBytes})",
                )
            }

            var nextSource: CardanoByteSource = curSource
            var nextOffset: Long = curOffset
            var nextLength: Long = curLength
            var nextDepth: Int = curAccumulatedDepth
            var outerTagEraFromWrapper: CardanoEra? = null
            var hasOuterHfcWrapper = false

            val decoded =
                withBorrowedSourceParser(curSource, curOffset, curLength, probeConfig) { probe ->
                    val firstTok =
                        probe.nextTokenBlocking()
                            ?: throw CborException("Empty CBOR input for CardanoBlock", offset = 0L)

                    // Top-level Tag 24 (#6.24(bstr .cbor block_or_hfc_block))
                    if (firstTok == CborTokenType.TAG && probe.tagValue == TAG24_ULONG) {
                        val depthAfterTag = curAccumulatedDepth + 1
                        KeepRaw.reduceNestingDepth(probeBase, depthAfterTag)
                        unwrappedEnvelopes++
                        if (unwrappedEnvelopes > MAX_BLOCK_TAG24_ENVELOPES) {
                            throw CborException(
                                "Maximum nested CBOR Tag 24 (#6.24) block envelopes ($MAX_BLOCK_TAG24_ENVELOPES) exceeded",
                            )
                        }
                        val chunked =
                            readTag24BlockEnvelopeFromParser(
                                outerParser = probe,
                                curSource = curSource,
                                baseOffset = curOffset,
                                curExpectedEra = curExpectedEra,
                                requireOuterEndArray = false,
                                requireFullInput = curRequireFullInput,
                                consumedOut = curConsumedOut,
                                setSlice = { s, o, l ->
                                    nextSource = s
                                    nextOffset = o
                                    nextLength = l
                                },
                            )
                        if (chunked) {
                            sawChunkedTag24 = true
                        }
                        nextDepth = depthAfterTag
                        return@withBorrowedSourceParser null
                    }

                    val outerTag = consumeOptionalSingleTag(probe, firstTok, "CardanoBlock")
                    if (outerTag != null) {
                        throw CborException("Unexpected CBOR tag #$outerTag on CardanoBlock")
                    }
                    if (probe.currentToken != CborTokenType.START_ARRAY) {
                        throw CborException("CardanoBlock expected CBOR array, got ${probe.currentToken}")
                    }
                    val outerIndef = probe.isCurrentIndefinite
                    val outerKnownLen = probe.currentLength

                    val elem0Tok =
                        probe.nextTokenBlocking()
                            ?: throw CborException("Truncated CardanoBlock array", offset = probe.streamOffset)
                    if (elem0Tok == CborTokenType.END_ARRAY) {
                        throw CborException("CardanoBlock array must not be empty")
                    }

                    // Case 1: 2-element envelope starting with untagged integer (`[hfc_tag, block]` or `[4, #6.24([hfc_tag, block])]`)
                    if (elem0Tok == CborTokenType.UNSIGNED_INTEGER && !probe.hasCurrentTag && (outerIndef || outerKnownLen == 2L)) {
                        val tagU64 = probe.ulongValue
                        val elem1StartRel = probe.streamOffset
                        val elem1Tok =
                            probe.nextTokenBlocking()
                                ?: throw CborException("Truncated CardanoBlock HFC envelope", offset = probe.streamOffset)
                        if (elem1Tok == CborTokenType.END_ARRAY) {
                            throw CborException("Unsupported unwrapped Cardano block arity: 1")
                        }

                        if (elem1Tok == CborTokenType.TAG && probe.tagValue == TAG24_ULONG) {
                            // Could be `[hfc_tag, #6.24(unwrapped_block)]` OR Ouroboros BlockFetch `[4, #6.24([hfc_tag, block])]`.
                            val outerCandidateEra = parseHfcTagEraOrNull(tagU64)
                            if (outerCandidateEra == null && tagU64 != BLOCKFETCH_MSG_BLOCK_TAG) {
                                parseHfcTagEraU64(tagU64)
                            }
                            val depthAfterTag = curAccumulatedDepth + probe.nestingDepth + 1
                            KeepRaw.reduceNestingDepth(probeBase, depthAfterTag)
                            unwrappedEnvelopes++
                            if (unwrappedEnvelopes > MAX_BLOCK_TAG24_ENVELOPES) {
                                throw CborException(
                                    "Maximum nested CBOR Tag 24 (#6.24) block envelopes ($MAX_BLOCK_TAG24_ENVELOPES) exceeded",
                                )
                            }
                            val chunked =
                                readTag24BlockEnvelopeFromParser(
                                    outerParser = probe,
                                    curSource = curSource,
                                    baseOffset = curOffset,
                                    curExpectedEra = curExpectedEra,
                                    requireOuterEndArray = true,
                                    requireFullInput = curRequireFullInput,
                                    consumedOut = curConsumedOut,
                                    setSlice = { s, o, l ->
                                        nextSource = s
                                        nextOffset = o
                                        nextLength = l
                                    },
                                )
                            if (chunked) {
                                sawChunkedTag24 = true
                            }
                            nextDepth = depthAfterTag
                            outerTagEraFromWrapper = outerCandidateEra
                            hasOuterHfcWrapper = true
                            return@withBorrowedSourceParser null
                        }

                        // `[hfc_tag, unwrapped_block]` (or >2-element array whose elem0 happened to be uint, which fails below)
                        val tagEra = parseHfcTagEraU64(tagU64)
                        if (tagEra == CardanoEra.BYRON) {
                            throw CborException("Byron blocks are not supported by CardanoTransactionReader")
                        }
                        if (curExpectedEra != null && tagEra != curExpectedEra) {
                            throw CborException("Expected $curExpectedEra HFC block wrapper, got $tagEra")
                        }
                        if (sawChunkedTag24 && tagEra.requireDefiniteTag24Bytes) {
                            throw CborException("$tagEra embedded CBOR (#6.24) requires a definite-length byte string")
                        }

                        val targetBase = explicitConfig ?: tagEra.readerDecoderConfig
                        if (targetBase === probeBase) {
                            // Stream inner unwrapped block directly on `probe` in the same pass!
                            val txs =
                                streamUnwrappedBlockAtCurrentToken(
                                    parser = probe,
                                    source = curSource,
                                    baseOffset = curOffset,
                                    era = tagEra,
                                    effectiveConfig = probeConfig,
                                )
                            val endOuter = probe.nextTokenBlocking()
                            if (endOuter != CborTokenType.END_ARRAY) {
                                throw CborException("CardanoBlock HFC wrapper expected 2 elements, got extra token $endOuter")
                            }
                            if (curRequireFullInput) {
                                requireNoTrailingTokens(probe, "CardanoBlock")
                            }
                            curConsumedOut?.bytesConsumed = probe.streamOffset
                            return@withBorrowedSourceParser txs
                        } else {
                            // Re-anchor a zero-copy parser on elem1..end using the detected era's decoder config
                            probe.skipChildrenUnvalidatedBlocking()
                            val elem1EndRel = probe.streamOffset
                            val endOuter = probe.nextTokenBlocking()
                            if (endOuter != CborTokenType.END_ARRAY) {
                                throw CborException("CardanoBlock HFC wrapper expected 2 elements, got extra token $endOuter")
                            }
                            if (curRequireFullInput) {
                                requireNoTrailingTokens(probe, "CardanoBlock")
                            }
                            curConsumedOut?.bytesConsumed = probe.streamOffset
                            val innerConfig = KeepRaw.reduceNestingDepth(targetBase, curAccumulatedDepth + 1)
                            return@withBorrowedSourceParser withBorrowedSourceParser(
                                curSource,
                                curOffset + elem1StartRel,
                                elem1EndRel - elem1StartRel,
                                innerConfig,
                            ) { innerParser ->
                                innerParser.nextTokenBlocking()
                                    ?: throw CborException("Empty unwrapped CardanoBlock", offset = elem1StartRel)
                                val txs =
                                    streamUnwrappedBlockAtCurrentToken(
                                        parser = innerParser,
                                        source = curSource,
                                        baseOffset = curOffset + elem1StartRel,
                                        era = tagEra,
                                        effectiveConfig = innerConfig,
                                    )
                                requireNoTrailingTokens(innerParser, "CardanoBlock")
                                txs
                            }
                        }
                    }

                    // Case 2: Unwrapped block `[header, ...]`
                    val resolvedEra =
                        curExpectedEra
                            ?: inferUnwrappedBlockEra(curSource, curOffset, curLength, outerIndef, outerKnownLen, probeConfig)
                    if (sawChunkedTag24 && resolvedEra.requireDefiniteTag24Bytes) {
                        throw CborException("$resolvedEra embedded CBOR (#6.24) requires a definite-length byte string")
                    }
                    val targetBase = explicitConfig ?: resolvedEra.readerDecoderConfig
                    if (targetBase === probeBase) {
                        val txs =
                            streamUnwrappedBlockFromOpenArray(
                                parser = probe,
                                source = curSource,
                                baseOffset = curOffset,
                                era = resolvedEra,
                                effectiveConfig = probeConfig,
                                outerIndef = outerIndef,
                                outerKnownLen = outerKnownLen,
                            )
                        if (curRequireFullInput) {
                            requireNoTrailingTokens(probe, "$resolvedEra Block")
                        }
                        curConsumedOut?.bytesConsumed = probe.streamOffset
                        txs
                    } else {
                        val effectiveConfig = KeepRaw.reduceNestingDepth(targetBase, curAccumulatedDepth)
                        withBorrowedSourceParser(curSource, curOffset, curLength, effectiveConfig) { parser ->
                            val tok = parser.nextTokenBlocking() ?: throw CborException("Empty $resolvedEra Block")
                            if (tok != CborTokenType.START_ARRAY) {
                                throw CborException("$resolvedEra Block expected CBOR array, got $tok")
                            }
                            val indef = parser.isCurrentIndefinite
                            val knownLen = parser.currentLength
                            parser.nextTokenBlocking() ?: throw CborException("Truncated $resolvedEra Block")
                            val txs =
                                streamUnwrappedBlockFromOpenArray(
                                    parser = parser,
                                    source = curSource,
                                    baseOffset = curOffset,
                                    era = resolvedEra,
                                    effectiveConfig = effectiveConfig,
                                    outerIndef = indef,
                                    outerKnownLen = knownLen,
                                )
                            if (curRequireFullInput) {
                                requireNoTrailingTokens(parser, "$resolvedEra Block")
                            }
                            curConsumedOut?.bytesConsumed = parser.streamOffset
                            txs
                        }
                    }
                }

            if (decoded != null) {
                return decoded
            }

            curSource = nextSource
            curOffset = nextOffset
            curLength = nextLength
            curAccumulatedDepth = nextDepth
            curRequireFullInput = true
            curConsumedOut = null

            if (hasOuterHfcWrapper && !peekSliceIsHfcEnvelope(curSource, curOffset, curLength)) {
                val outerEra =
                    outerTagEraFromWrapper
                        ?: throw CborException("Unknown Cardano HFC block tag in Tag 24 envelope")
                if (outerEra == CardanoEra.BYRON) {
                    throw CborException("Byron blocks are not supported by CardanoTransactionReader")
                }
                if (curExpectedEra != null && outerEra != curExpectedEra) {
                    throw CborException("Expected $curExpectedEra HFC block wrapper, got $outerEra")
                }
                if (sawChunkedTag24 && outerEra.requireDefiniteTag24Bytes) {
                    throw CborException("$outerEra embedded CBOR (#6.24) requires a definite-length byte string")
                }
                curExpectedEra = outerEra
            }
        }
    }

    private inline fun readTag24BlockEnvelopeFromParser(
        outerParser: CborParser,
        curSource: CardanoByteSource,
        baseOffset: Long,
        curExpectedEra: CardanoEra?,
        requireOuterEndArray: Boolean,
        requireFullInput: Boolean,
        consumedOut: ConsumedHolder?,
        setSlice: (CardanoByteSource, Long, Long) -> Unit,
    ): Boolean {
        val bodyTok =
            outerParser.nextTokenBlocking()
                ?: throw CborException("Truncated CBOR Tag 24 (#6.24) block payload", offset = outerParser.streamOffset)
        if (bodyTok == CborTokenType.TAG) {
            throw CborException("Unexpected nested tag ${outerParser.tagValue} inside CBOR Tag 24 (#6.24)")
        }
        if (bodyTok != CborTokenType.BYTE_STRING && bodyTok != CborTokenType.START_INDEFINITE_BYTE_STRING) {
            throw CborException("CBOR Tag 24 (#6.24) must wrap a byte string, got $bodyTok")
        }
        val maxDocBytes = outerParser.config.streamConstraints.maxDocumentBytes

        val chunked: Boolean
        if (bodyTok == CborTokenType.BYTE_STRING) {
            val innerLenLong = outerParser.currentLength
            if (innerLenLong > maxDocBytes) {
                throw CborException("Embedded CBOR Tag 24 payload length ($innerLenLong bytes) exceeds maxDocumentBytes ($maxDocBytes)")
            }
            if (innerLenLong > Int.MAX_VALUE.toLong()) {
                throw CborException("Embedded CBOR Tag 24 payload length ($innerLenLong bytes) exceeds ByteArray capacity")
            }
            val innerOffset = baseOffset + outerParser.streamOffset
            // Zero-allocation skip over the definite byte-string payload on outerParser!
            outerParser.skipChildrenBlocking()
            setSlice(curSource, innerOffset, innerLenLong)
            chunked = false
        } else {
            if (curExpectedEra?.requireDefiniteTag24Bytes == true || !outerParser.config.allowIndefiniteLength) {
                throw CborException(
                    if (!outerParser.config.allowIndefiniteLength) {
                        "Indefinite-length CBOR Tag 24 (#6.24) byte string is not allowed when allowIndefiniteLength=false"
                    } else {
                        "$curExpectedEra embedded CBOR (#6.24) requires a definite-length byte string"
                    },
                )
            }
            val innerBytes = outerParser.readBytesBlocking()
            if (innerBytes.size.toLong() > maxDocBytes) {
                throw CborException(
                    "Embedded CBOR Tag 24 payload length (${innerBytes.size} bytes) exceeds maxDocumentBytes ($maxDocBytes)",
                )
            }
            setSlice(CardanoByteSource(array = innerBytes, buffer = null), 0L, innerBytes.size.toLong())
            chunked = true
        }

        if (requireOuterEndArray) {
            val endTok = outerParser.nextTokenBlocking()
            if (endTok != CborTokenType.END_ARRAY) {
                throw CborException("Expected closing END_ARRAY after Tag 24 block payload, got $endTok")
            }
        }
        if (requireFullInput) {
            requireNoTrailingTokens(outerParser, "CardanoBlock")
        }
        consumedOut?.bytesConsumed = outerParser.streamOffset
        return chunked
    }

    private fun streamUnwrappedBlockAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        effectiveConfig: CborDecoderConfig,
    ): List<CardanoTransaction> {
        val tok = parser.currentToken ?: throw CborException("Missing $era Block token")
        val tag = consumeOptionalSingleTag(parser, tok, "$era Block")
        if (tag != null) {
            throw CborException("Unexpected CBOR tag #$tag on $era Block")
        }
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("$era Block expected CBOR array, got ${parser.currentToken}")
        }
        val outerIndef = parser.isCurrentIndefinite
        val outerKnownLen = parser.currentLength
        val firstElem =
            parser.nextTokenBlocking()
                ?: throw CborException("Truncated $era Block", offset = parser.streamOffset)
        if (firstElem == CborTokenType.END_ARRAY) {
            throw CborException("$era Block must not be empty")
        }
        return streamUnwrappedBlockFromOpenArray(
            parser = parser,
            source = source,
            baseOffset = baseOffset,
            era = era,
            effectiveConfig = effectiveConfig,
            outerIndef = outerIndef,
            outerKnownLen = outerKnownLen,
        )
    }

    /**
     * Precondition: the outer block `START_ARRAY` has been opened AND `parser.currentToken` is positioned
     * at element 0 (`header`). Consumes through the block's closing `END_ARRAY`.
     */
    private fun streamUnwrappedBlockFromOpenArray(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        effectiveConfig: CborDecoderConfig,
        outerIndef: Boolean,
        outerKnownLen: Long,
    ): List<CardanoTransaction> {
        if (era >= CardanoEra.DIJKSTRA) {
            if (!outerIndef && outerKnownLen != 2L) {
                throw CborException("DijkstraBlock expected array size in 2..2, got $outerKnownLen")
            }
            streamShelleyFamilyBlockHeaderAtCurrentToken(parser, source, baseOffset, era, retainHeaderKeepRaw = false)
            parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraBlock missing block_body")
            val body = streamDijkstraBlockBodyAtCurrentToken(parser, source, baseOffset, effectiveConfig, retainTxKeepRaw = false)
            val endTok = parser.nextTokenBlocking()
            if (endTok != CborTokenType.END_ARRAY) {
                throw CborException("DijkstraBlock expected 2 elements, got extra token $endTok")
            }
            return body.first
        }

        val expectedArity = if (era >= CardanoEra.ALONZO) 5L else 4L
        if (!outerIndef && outerKnownLen != expectedArity) {
            throw CborException("$era Block expected array size in $expectedArity..$expectedArity, got $outerKnownLen")
        }

        // 0: header (validated without allocating KeepRaw copies)
        streamShelleyFamilyBlockHeaderAtCurrentToken(parser, source, baseOffset, era, retainHeaderKeepRaw = false)

        // 1: transaction_bodies
        val bodiesTok =
            parser.nextTokenBlocking()
                ?: throw CborException("Truncated $era Block missing transaction_bodies")
        val bodiesTag = consumeOptionalSingleTag(parser, bodiesTok, "$era Block.transactionBodies")
        if (bodiesTag != null) {
            throw CborException("Unexpected tag #$bodiesTag on $era Block.transactionBodies")
        }
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("$era Block.transactionBodies expected CBOR array, got ${parser.currentToken}")
        }
        val txBodies = ArrayList<KeepRaw<CardanoTxBody>>(boundedCollectionCap(parser, 256))
        while (true) {
            val next =
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated $era Block.transactionBodies", offset = parser.streamOffset)
            if (next == CborTokenType.END_ARRAY) break
            txBodies.add(streamShelleyFamilyTxBodyKeepRawAtCurrentToken(parser, source, baseOffset, era, effectiveConfig))
        }

        // 2: transaction_witness_sets
        val witsTok =
            parser.nextTokenBlocking()
                ?: throw CborException("Truncated $era Block missing transaction_witness_sets")
        val witsTag = consumeOptionalSingleTag(parser, witsTok, "$era Block.transactionWitnessSets")
        if (witsTag != null) {
            throw CborException("Unexpected tag #$witsTag on $era Block.transactionWitnessSets")
        }
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("$era Block.transactionWitnessSets expected CBOR array, got ${parser.currentToken}")
        }
        if (!parser.isCurrentIndefinite && parser.currentLength != txBodies.size.toLong()) {
            throw CborException(
                "$era Block transaction_bodies count (${txBodies.size}) != transaction_witness_sets count (${parser.currentLength})",
            )
        }
        val witnessSets = ArrayList<CardanoWitnessSet>(txBodies.size)
        while (true) {
            val next =
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated $era Block.transactionWitnessSets", offset = parser.streamOffset)
            if (next == CborTokenType.END_ARRAY) break
            witnessSets.add(streamWitnessSetAtCurrentToken(parser, source, baseOffset, era, effectiveConfig))
        }
        if (txBodies.size != witnessSets.size) {
            throw CborException(
                "$era Block transaction_bodies count (${txBodies.size}) != transaction_witness_sets count (${witnessSets.size})",
            )
        }

        // 3: auxiliary_data_set : { * transaction_index => auxiliary_data }
        val auxMapTok =
            parser.nextTokenBlocking()
                ?: throw CborException("Truncated $era Block missing auxiliary_data_set")
        val auxMapTag = consumeOptionalSingleTag(parser, auxMapTok, "$era Block.auxiliaryDataSet")
        if (auxMapTag != null) {
            throw CborException("Unexpected tag #$auxMapTag on $era Block.auxiliaryDataSet")
        }
        if (parser.currentToken != CborTokenType.START_MAP) {
            throw CborException("$era Block.auxiliaryDataSet expected CBOR map, got ${parser.currentToken}")
        }
        var auxByTxIndex: HashMap<Int, KeepRaw<CardanoAuxiliaryData>>? = null
        val dupPolicy = effectiveConfig.duplicateMapKeyPolicy
        while (true) {
            val keyTok =
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated $era Block.auxiliaryDataSet", offset = parser.streamOffset)
            if (keyTok == CborTokenType.END_MAP) break
            val txIdxU64 = requireUintULongAtCurrentToken(parser, "$era Block.auxiliaryDataSet.txIndex")
            if (txIdxU64 >= txBodies.size.toULong()) {
                throw CborException("$era Block.auxiliaryDataSet index $txIdxU64 out of range 0..<${txBodies.size}")
            }
            val txIdx = txIdxU64.toInt()
            val mapRef = auxByTxIndex ?: HashMap<Int, KeepRaw<CardanoAuxiliaryData>>(4).also { auxByTxIndex = it }
            val alreadyPresent = mapRef.containsKey(txIdx)
            if (alreadyPresent && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                throw CborException("Duplicate auxiliary_data_set transaction index $txIdx in $era Block")
            }
            val valTok =
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated $era Block.auxiliaryDataSet value", offset = parser.streamOffset)
            if (alreadyPresent && dupPolicy == DuplicateMapKeyPolicy.KEEP_FIRST) {
                parser.skipChildrenBlocking()
                continue
            }
            if (isUntaggedNullAtCurrentToken(parser, valTok)) {
                if (alreadyPresent) {
                    // Preserve existing behavior when OVERWRITE_WITH_LAST overwrites with null
                    mapRef.remove(txIdx)
                }
            } else {
                if (alreadyPresent && dupPolicy != DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST && dupPolicy != DuplicateMapKeyPolicy.KEEP_ALL) {
                    throw CborException("Duplicate auxiliary_data_set transaction index $txIdx in $era Block")
                }
                // Note: in `fromBlockDataItem`, `auxByTxIndex.containsKey(txIdx)` is checked after CborMap deduplication,
                // so distinct non-preferred encodings never survive CborMap, and unique indices succeed.
                mapRef[txIdx] = streamAuxiliaryDataKeepRawAtCurrentToken(parser, source, baseOffset, era, effectiveConfig)
            }
        }

        // 4: invalid_transactions (Alonzo..Conway)
        var invalidIndices: HashSet<Int>? = null
        if (expectedArity == 5L) {
            val invTok =
                parser.nextTokenBlocking()
                    ?: throw CborException("$era Block expected 5 elements, got 4")
            if (invTok == CborTokenType.END_ARRAY) {
                throw CborException("$era Block expected array size in 5..5, got 4")
            }
            val invTag = consumeOptionalSingleTag(parser, invTok, "$era Block.invalidTransactions")
            if (invTag != null) {
                throw CborException("Unexpected tag #$invTag on $era Block.invalidTransactions")
            }
            if (parser.currentToken != CborTokenType.START_ARRAY) {
                throw CborException("$era Block.invalidTransactions expected CBOR array, got ${parser.currentToken}")
            }
            while (true) {
                val itemTok =
                    parser.nextTokenBlocking()
                        ?: throw CborException("Truncated $era Block.invalidTransactions", offset = parser.streamOffset)
                if (itemTok == CborTokenType.END_ARRAY) break
                val idxU64 = requireUintULongAtCurrentToken(parser, "$era Block.invalidTransactions.txIndex")
                if (idxU64 >= txBodies.size.toULong()) {
                    throw CborException("$era Block.invalidTransactions index $idxU64 out of range 0..<${txBodies.size}")
                }
                val setRef = invalidIndices ?: HashSet<Int>(4).also { invalidIndices = it }
                setRef.add(idxU64.toInt())
            }
        }

        val endBlockTok = parser.nextTokenBlocking()
        if (endBlockTok != CborTokenType.END_ARRAY) {
            throw CborException("$era Block expected $expectedArity elements, got extra token $endBlockTok")
        }

        if (txBodies.isEmpty()) return emptyList()
        val out = ArrayList<CardanoTransaction>(txBodies.size)
        for (i in 0 until txBodies.size) {
            out.add(
                CardanoTransaction(
                    era = era,
                    body = txBodies[i],
                    witnessSet = witnessSets[i],
                    auxiliaryData = auxByTxIndex?.get(i),
                    isValid = invalidIndices == null || i !in invalidIndices,
                ),
            )
        }
        return out
    }

    // =========================================================================
    // DijkstraBlock, DijkstraTransaction, LeiosCertificate byte decoders
    // =========================================================================

    fun decodeDijkstraBlockKeepRaw(
        bytes: ByteArray,
        config: CborDecoderConfig = CardanoEra.DIJKSTRA.readerDecoderConfig,
        maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        requireFullInput: Boolean = true,
    ): KeepRaw<DijkstraBlock> =
        executeBytesDecode(bytes, requireFullInput, maxMessageBytes, "DijkstraBlock") { source, offset, len, consumed ->
            decodeDijkstraBlockSlice(source, offset, len, config, maxMessageBytes, requireFullInput, consumed)
        }

    fun decodeDijkstraBlockKeepRaw(
        buffer: LongByteBuffer,
        config: CborDecoderConfig = CardanoEra.DIJKSTRA.readerDecoderConfig,
        maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        requireFullInput: Boolean = true,
    ): KeepRaw<DijkstraBlock> =
        executeBufferDecode(buffer, requireFullInput, maxMessageBytes, "DijkstraBlock") { source, offset, len, consumed ->
            decodeDijkstraBlockSlice(source, offset, len, config, maxMessageBytes, requireFullInput, consumed)
        }

    private fun decodeDijkstraBlockSlice(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        config: CborDecoderConfig,
        maxMessageBytes: Long,
        requireFullInput: Boolean,
        consumedOut: ConsumedHolder,
    ): KeepRaw<DijkstraBlock> {
        val era = CardanoEra.DIJKSTRA
        val effectiveConfig = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
        return withBorrowedLedgerParser(source, offset, length, effectiveConfig) { parser ->
            val rootTok = parser.nextTokenBlocking() ?: throw CborException("Empty DijkstraBlock input", offset = 0L)
            val rootTag = consumeOptionalSingleTag(parser, rootTok, "DijkstraBlock")
            if (rootTag != null) {
                throw CborException("Unexpected CBOR tag #$rootTag on DijkstraBlock")
            }
            if (parser.currentToken != CborTokenType.START_ARRAY) {
                throw CborException("DijkstraBlock expected CBOR array, got ${parser.currentToken}")
            }
            val outerIndef = parser.isCurrentIndefinite
            val outerLen = parser.currentLength
            if (!outerIndef && outerLen != 2L) {
                throw CborException("DijkstraBlock expected array size in 2..2, got $outerLen")
            }
            val firstElemTok = parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraBlock")
            if (firstElemTok == CborTokenType.END_ARRAY) {
                throw CborException("DijkstraBlock expected array size in 2..2, got 0")
            }

            // HFC `[8, block_or_tag24]`
            if (firstElemTok == CborTokenType.UNSIGNED_INTEGER && !parser.hasCurrentTag) {
                val tagEra = parseHfcTagEraU64(parser.ulongValue)
                if (tagEra != era) {
                    throw CborException("Expected Dijkstra HFC block tag ${DijkstraBlock.HFC_BLOCK_TAG}, got $tagEra")
                }
                val payloadStartAbs = offset + parser.streamOffset
                val payloadTok = parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraBlock HFC payload")
                if (payloadTok == CborTokenType.TAG && parser.tagValue == TAG24_ULONG) {
                    val innerBytes = readTag24PayloadBytesAtCurrentTag(parser, era, maxMessageBytes)
                    val endOuter = parser.nextTokenBlocking()
                    if (endOuter != CborTokenType.END_ARRAY) {
                        throw CborException("DijkstraBlock HFC envelope expected 2 elements, got extra token $endOuter")
                    }
                    if (requireFullInput) {
                        requireNoTrailingTokens(parser, "DijkstraBlock")
                    }
                    consumedOut.bytesConsumed = parser.streamOffset
                    val innerConfig = KeepRaw.reduceNestingDepth(effectiveConfig, 2)
                    val innerBlock = decodeUnwrappedDijkstraBlockBytes(innerBytes, innerConfig)
                    return@withBorrowedLedgerParser KeepRaw.trustedFromOwnedBytes(innerBlock, innerBytes)
                } else {
                    val block = streamUnwrappedDijkstraBlockAtCurrentToken(parser, source, offset, effectiveConfig)
                    val payloadEndAbs = offset + parser.streamOffset
                    val endOuter = parser.nextTokenBlocking()
                    if (endOuter != CborTokenType.END_ARRAY) {
                        throw CborException("DijkstraBlock HFC envelope expected 2 elements, got extra token $endOuter")
                    }
                    if (requireFullInput) {
                        requireNoTrailingTokens(parser, "DijkstraBlock")
                    }
                    consumedOut.bytesConsumed = parser.streamOffset
                    return@withBorrowedLedgerParser KeepRaw.trustedFromOwnedBytes(
                        block,
                        source.copyCheckedSlice(payloadStartAbs, payloadEndAbs),
                    )
                }
            }

            // Unwrapped `[header, block_body]` where `parser.currentToken` is already `header`
            val headerStartAbs = offset + parser.currentOffset
            val header = streamShelleyFamilyBlockHeaderAtCurrentToken(parser, source, offset, era, retainHeaderKeepRaw = true)!!
            val headerEndAbs = offset + parser.streamOffset
            val headerKeepRaw = KeepRaw.trustedFromOwnedBytes(header, source.copyCheckedSlice(headerStartAbs, headerEndAbs))
            parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraBlock missing block_body")
            val (_, body) = streamDijkstraBlockBodyAtCurrentToken(parser, source, offset, effectiveConfig, retainTxKeepRaw = true)
            val endTok = parser.nextTokenBlocking()
            if (endTok != CborTokenType.END_ARRAY) {
                throw CborException("DijkstraBlock expected 2 elements, got extra token $endTok")
            }
            val blockEndRel = parser.streamOffset
            if (requireFullInput) {
                requireNoTrailingTokens(parser, "DijkstraBlock")
            }
            consumedOut.bytesConsumed = blockEndRel
            KeepRaw.trustedFromOwnedBytes(
                DijkstraBlock(headerKeepRaw, body!!),
                source.copyCheckedSlice(offset, offset + blockEndRel),
            )
        }
    }

    private fun decodeUnwrappedDijkstraBlockBytes(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): DijkstraBlock {
        val innerSource = CardanoByteSource(array = bytes, buffer = null)
        return withBorrowedLedgerBytesParser(bytes, 0, bytes.size, config) { parser ->
            parser.nextTokenBlocking() ?: throw CborException("Empty DijkstraBlock")
            val block = streamUnwrappedDijkstraBlockAtCurrentToken(parser, innerSource, 0L, config)
            requireNoTrailingTokens(parser, "DijkstraBlock")
            block
        }
    }

    private fun streamUnwrappedDijkstraBlockAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        config: CborDecoderConfig,
    ): DijkstraBlock {
        val era = CardanoEra.DIJKSTRA
        val tok = parser.currentToken ?: throw CborException("Missing DijkstraBlock token")
        val tag = consumeOptionalSingleTag(parser, tok, "DijkstraBlock")
        if (tag != null) {
            throw CborException("Unexpected tag #$tag on DijkstraBlock")
        }
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("DijkstraBlock expected CBOR array, got ${parser.currentToken}")
        }
        if (!parser.isCurrentIndefinite && parser.currentLength != 2L) {
            throw CborException("DijkstraBlock expected array size in 2..2, got ${parser.currentLength}")
        }
        parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraBlock")
        val headerStart = baseOffset + parser.currentOffset
        val header = streamShelleyFamilyBlockHeaderAtCurrentToken(parser, source, baseOffset, era, retainHeaderKeepRaw = true)!!
        val headerEnd = baseOffset + parser.streamOffset
        val headerKeepRaw = KeepRaw.trustedFromOwnedBytes(header, source.copyCheckedSlice(headerStart, headerEnd))
        parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraBlock missing block_body")
        val (_, body) = streamDijkstraBlockBodyAtCurrentToken(parser, source, baseOffset, config, retainTxKeepRaw = true)
        val endTok = parser.nextTokenBlocking()
        if (endTok != CborTokenType.END_ARRAY) {
            throw CborException("DijkstraBlock expected 2 elements, got extra token $endTok")
        }
        return DijkstraBlock(headerKeepRaw, body!!)
    }

    /**
     * Streams `DijkstraBlockBody = [transactions, leios_certificate / nil, peras_certificate / nil]`.
     * When [retainTxKeepRaw] is `false`, skips copying per-transaction outer byte slices and directly returns
     * `List<CardanoTransaction>` as `first`. When `true`, populates `DijkstraBlockBody` as `second`.
     */
    private fun streamDijkstraBlockBodyAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        config: CborDecoderConfig,
        retainTxKeepRaw: Boolean,
    ): Pair<List<CardanoTransaction>, DijkstraBlockBody?> {
        val tok = parser.currentToken ?: throw CborException("Missing Dijkstra block_body")
        val tag = consumeOptionalSingleTag(parser, tok, "Dijkstra block_body")
        if (tag != null) {
            throw CborException("Unexpected tag #$tag on Dijkstra block_body")
        }
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("Dijkstra block_body expected CBOR array, got ${parser.currentToken}")
        }
        if (!parser.isCurrentIndefinite && parser.currentLength != 3L) {
            throw CborException("Dijkstra block_body expected array size in 3..3, got ${parser.currentLength}")
        }

        val txsTok = parser.nextTokenBlocking() ?: throw CborException("Truncated Dijkstra block_body.transactions")
        val txsTag = consumeOptionalSingleTag(parser, txsTok, "Dijkstra block_body.transactions")
        if (txsTag != null) {
            throw CborException("Unexpected tag #$txsTag on Dijkstra block_body.transactions")
        }
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("Dijkstra block_body.transactions expected CBOR array, got ${parser.currentToken}")
        }

        val cap = boundedCollectionCap(parser, 64)
        val cardanoTxs = if (!retainTxKeepRaw) ArrayList<CardanoTransaction>(cap) else emptyList()
        val keepRawTxs = if (retainTxKeepRaw) ArrayList<KeepRaw<DijkstraTransaction>>(cap) else null

        while (true) {
            val next = parser.nextTokenBlocking() ?: throw CborException("Truncated Dijkstra block_body.transactions")
            if (next == CborTokenType.END_ARRAY) break
            val txStart = if (retainTxKeepRaw) baseOffset + parser.currentOffset else 0L
            val djTx = streamDijkstraBlockTransactionAtCurrentToken(parser, source, baseOffset, config)
            if (retainTxKeepRaw) {
                val txEnd = baseOffset + parser.streamOffset
                keepRawTxs!!.add(KeepRaw.trustedFromOwnedBytes(djTx, source.copyCheckedSlice(txStart, txEnd)))
            } else {
                (cardanoTxs as ArrayList).add(djTx.toCardanoTransaction())
            }
        }

        val leiosTok = parser.nextTokenBlocking() ?: throw CborException("Truncated Dijkstra block_body.leiosCertificate")
        val leios =
            if (isUntaggedNullAtCurrentToken(parser, leiosTok)) {
                null
            } else {
                streamLeiosCertificateAtCurrentToken(parser)
            }

        val perasTok = parser.nextTokenBlocking() ?: throw CborException("Truncated Dijkstra block_body.perasCertificate")
        val peras =
            if (isUntaggedNullAtCurrentToken(parser, perasTok)) {
                null
            } else if (retainTxKeepRaw) {
                readBytesAtCurrentToken(parser, "Dijkstra block_body.perasCertificate")
            } else {
                skipByteStringAnyLength(parser, "Dijkstra block_body.perasCertificate")
                null
            }

        val endTok = parser.nextTokenBlocking()
        if (endTok != CborTokenType.END_ARRAY) {
            throw CborException("Dijkstra block_body expected 3 elements, got extra token $endTok")
        }

        return if (retainTxKeepRaw) {
            emptyList<CardanoTransaction>() to DijkstraBlockBody(keepRawTxs!!, leios, peras)
        } else {
            cardanoTxs to null
        }
    }

    fun decodeDijkstraBlockTransactionKeepRaw(
        bytes: ByteArray,
        config: CborDecoderConfig = CardanoEra.DIJKSTRA.readerDecoderConfig,
        maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        requireFullInput: Boolean = true,
    ): KeepRaw<DijkstraTransaction> =
        executeBytesDecode(bytes, requireFullInput, maxMessageBytes, "Dijkstra block_transaction") { source, offset, len, consumed ->
            decodeDijkstraTxSlice(source, offset, len, config, maxMessageBytes, isMempool = false, requireFullInput, consumed)
        }

    fun decodeDijkstraBlockTransactionKeepRaw(
        buffer: LongByteBuffer,
        config: CborDecoderConfig = CardanoEra.DIJKSTRA.readerDecoderConfig,
        maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        requireFullInput: Boolean = true,
    ): KeepRaw<DijkstraTransaction> =
        executeBufferDecode(buffer, requireFullInput, maxMessageBytes, "Dijkstra block_transaction") { source, offset, len, consumed ->
            decodeDijkstraTxSlice(source, offset, len, config, maxMessageBytes, isMempool = false, requireFullInput, consumed)
        }

    fun decodeDijkstraMempoolTransactionKeepRaw(
        bytes: ByteArray,
        config: CborDecoderConfig = CardanoEra.DIJKSTRA.readerDecoderConfig,
        maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        requireFullInput: Boolean = true,
    ): KeepRaw<DijkstraTransaction> =
        executeBytesDecode(bytes, requireFullInput, maxMessageBytes, "Dijkstra mempool_transaction") { source, offset, len, consumed ->
            decodeDijkstraTxSlice(source, offset, len, config, maxMessageBytes, isMempool = true, requireFullInput, consumed)
        }

    fun decodeDijkstraMempoolTransactionKeepRaw(
        buffer: LongByteBuffer,
        config: CborDecoderConfig = CardanoEra.DIJKSTRA.readerDecoderConfig,
        maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        requireFullInput: Boolean = true,
    ): KeepRaw<DijkstraTransaction> =
        executeBufferDecode(buffer, requireFullInput, maxMessageBytes, "Dijkstra mempool_transaction") { source, offset, len, consumed ->
            decodeDijkstraTxSlice(source, offset, len, config, maxMessageBytes, isMempool = true, requireFullInput, consumed)
        }

    private fun decodeDijkstraTxSlice(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        config: CborDecoderConfig,
        maxMessageBytes: Long,
        isMempool: Boolean,
        requireFullInput: Boolean,
        consumedOut: ConsumedHolder,
    ): KeepRaw<DijkstraTransaction> {
        val ctx = if (isMempool) "Dijkstra mempool_transaction" else "Dijkstra block_transaction"
        val effectiveConfig = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
        return withBorrowedLedgerParser(source, offset, length, effectiveConfig) { parser ->
            parser.nextTokenBlocking() ?: throw CborException("Empty $ctx")
            val tx =
                if (isMempool) {
                    streamDijkstraMempoolTransactionAtCurrentToken(parser, source, offset, effectiveConfig)
                } else {
                    streamDijkstraBlockTransactionAtCurrentToken(parser, source, offset, effectiveConfig)
                }
            val txLen = parser.streamOffset
            if (requireFullInput) {
                requireNoTrailingTokens(parser, ctx)
            }
            consumedOut.bytesConsumed = txLen
            KeepRaw.trustedFromOwnedBytes(tx, source.copyCheckedSlice(offset, offset + txLen))
        }
    }

    private const val DIJKSTRA_TUPLE_BLOCK: Int = 0
    private const val DIJKSTRA_TUPLE_MEMPOOL: Int = 1
    private const val DIJKSTRA_TUPLE_ANY: Int = 2

    private fun streamDijkstraBlockTransactionAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        config: CborDecoderConfig,
    ): DijkstraTransaction =
        streamDijkstraTupleAtCurrentToken(parser, source, baseOffset, config, DIJKSTRA_TUPLE_BLOCK)

    private fun streamDijkstraMempoolTransactionAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        config: CborDecoderConfig,
    ): DijkstraTransaction =
        streamDijkstraTupleAtCurrentToken(parser, source, baseOffset, config, DIJKSTRA_TUPLE_MEMPOOL)

    private fun streamLeiosCertificateAtCurrentToken(parser: CborParser): LeiosCertificate {
        val tok = parser.currentToken ?: throw CborException("Missing LeiosCertificate")
        val tag = consumeOptionalSingleTag(parser, tok, "LeiosCertificate")
        if (tag != null) {
            throw CborException("Unexpected tag #$tag on LeiosCertificate")
        }
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("LeiosCertificate expected CBOR array, got ${parser.currentToken}")
        }
        if (!parser.isCurrentIndefinite && parser.currentLength != 2L) {
            throw CborException("LeiosCertificate expected array size in 2..2, got ${parser.currentLength}")
        }
        parser.nextTokenBlocking() ?: throw CborException("Truncated LeiosCertificate.signers")
        val signers = readBytesAtCurrentToken(parser, "LeiosCertificate.signers")
        if (signers.size > LeiosCertificate.MAX_SIGNERS_BYTES) {
            throw CborException("LeiosCertificate.signers expected 0..${LeiosCertificate.MAX_SIGNERS_BYTES} bytes, got ${signers.size}")
        }
        parser.nextTokenBlocking() ?: throw CborException("Truncated LeiosCertificate.signature")
        val sig = readBytesAtCurrentToken(parser, "LeiosCertificate.signature", expectedSize = LeiosCertificate.SIGNATURE_BYTES)
        val endTok = parser.nextTokenBlocking()
        if (endTok != CborTokenType.END_ARRAY) {
            throw CborException("LeiosCertificate expected 2 elements, got extra token $endTok")
        }
        return LeiosCertificate(signers, sig)
    }

    // =========================================================================
    // Standalone & Mempool Transaction Streaming (`CardanoTransactionReader`)
    // =========================================================================

    fun decodeTransactionAuto(
        bytes: ByteArray,
        explicitConfig: CborDecoderConfig? = null,
        requireFullInput: Boolean = true,
    ): KeepRaw<CardanoTransaction> {
        val maxMsg = (explicitConfig ?: CardanoEra.CONWAY.readerDecoderConfig).streamConstraints.maxDocumentBytes
        return executeBytesDecode(bytes, requireFullInput, maxMsg, "CardanoTransaction") { source, offset, len, consumed ->
            decodeTransactionSlice(source, offset, len, expectedEra = null, explicitConfig = explicitConfig, accumulatedDepth = 0, requireFullInput = requireFullInput, consumedOut = consumed)
        }
    }

    fun decodeTransactionAuto(
        buffer: LongByteBuffer,
        explicitConfig: CborDecoderConfig? = null,
        requireFullInput: Boolean = true,
    ): KeepRaw<CardanoTransaction> {
        val maxMsg = (explicitConfig ?: CardanoEra.CONWAY.readerDecoderConfig).streamConstraints.maxDocumentBytes
        return executeBufferDecode(buffer, requireFullInput, maxMsg, "CardanoTransaction") { source, offset, len, consumed ->
            decodeTransactionSlice(source, offset, len, expectedEra = null, explicitConfig = explicitConfig, accumulatedDepth = 0, requireFullInput = requireFullInput, consumedOut = consumed)
        }
    }

    fun decodeTransactionForEra(
        bytes: ByteArray,
        era: CardanoEra,
        explicitConfig: CborDecoderConfig?,
        requireFullInput: Boolean = true,
    ): KeepRaw<CardanoTransaction> {
        if (era == CardanoEra.BYRON) {
            throw CborException("Byron transactions are not supported by CardanoTransactionReader; use CardanoTxBody.decodeKeepRaw")
        }
        val maxMsg = (explicitConfig ?: era.readerDecoderConfig).streamConstraints.maxDocumentBytes
        return executeBytesDecode(bytes, requireFullInput, maxMsg, "CardanoTransaction") { source, offset, len, consumed ->
            decodeTransactionSlice(source, offset, len, expectedEra = era, explicitConfig = explicitConfig, accumulatedDepth = 0, requireFullInput = requireFullInput, consumedOut = consumed)
        }
    }

    fun decodeTransactionForEra(
        buffer: LongByteBuffer,
        era: CardanoEra,
        explicitConfig: CborDecoderConfig?,
        requireFullInput: Boolean = true,
    ): KeepRaw<CardanoTransaction> {
        if (era == CardanoEra.BYRON) {
            throw CborException("Byron transactions are not supported by CardanoTransactionReader; use CardanoTxBody.decodeKeepRaw")
        }
        val maxMsg = (explicitConfig ?: era.readerDecoderConfig).streamConstraints.maxDocumentBytes
        return executeBufferDecode(buffer, requireFullInput, maxMsg, "CardanoTransaction") { source, offset, len, consumed ->
            decodeTransactionSlice(source, offset, len, expectedEra = era, explicitConfig = explicitConfig, accumulatedDepth = 0, requireFullInput = requireFullInput, consumedOut = consumed)
        }
    }

    fun decodeMempoolTransactionForEra(
        bytes: ByteArray,
        era: CardanoEra,
        explicitConfig: CborDecoderConfig? = null,
        requireFullInput: Boolean = true,
    ): KeepRaw<CardanoTransaction> {
        if (era == CardanoEra.BYRON) {
            throw CborException("Byron transactions are not supported by CardanoTransactionReader")
        }
        val config = explicitConfig ?: era.readerDecoderConfig
        val maxMsg = config.streamConstraints.maxDocumentBytes
        return executeBytesDecode(bytes, requireFullInput, maxMsg, "$era mempool transaction") { source, offset, len, consumed ->
            decodeMempoolTxSlice(source, offset, len, era, config, requireFullInput, consumed)
        }
    }

    fun decodeMempoolTransactionForEra(
        buffer: LongByteBuffer,
        era: CardanoEra,
        explicitConfig: CborDecoderConfig? = null,
        requireFullInput: Boolean = true,
    ): KeepRaw<CardanoTransaction> {
        if (era == CardanoEra.BYRON) {
            throw CborException("Byron transactions are not supported by CardanoTransactionReader")
        }
        val config = explicitConfig ?: era.readerDecoderConfig
        val maxMsg = config.streamConstraints.maxDocumentBytes
        return executeBufferDecode(buffer, requireFullInput, maxMsg, "$era mempool transaction") { source, offset, len, consumed ->
            decodeMempoolTxSlice(source, offset, len, era, config, requireFullInput, consumed)
        }
    }

    private fun decodeMempoolTxSlice(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        era: CardanoEra,
        config: CborDecoderConfig,
        requireFullInput: Boolean,
        consumedOut: ConsumedHolder,
    ): KeepRaw<CardanoTransaction> =
        withBorrowedLedgerParser(source, offset, length, config) { parser ->
            parser.nextTokenBlocking() ?: throw CborException("Empty mempool transaction")
            val tx =
                if (era >= CardanoEra.DIJKSTRA) {
                    streamDijkstraMempoolTransactionAtCurrentToken(parser, source, offset, config).toCardanoTransaction()
                } else {
                    val decoded = streamPreDijkstraTupleAtCurrentToken(parser, source, offset, era, config)
                    if (!decoded.isValid) {
                        throw CborException("Value `false` is not allowed for `is_valid` in $era mempool transaction")
                    }
                    decoded
                }
            val txLen = parser.streamOffset
            if (requireFullInput) {
                requireNoTrailingTokens(parser, "$era mempool transaction")
            }
            consumedOut.bytesConsumed = txLen
            KeepRaw.trustedFromOwnedBytes(tx, source.copyCheckedSlice(offset, offset + txLen))
        }

    private fun decodeTransactionSlice(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        expectedEra: CardanoEra?,
        explicitConfig: CborDecoderConfig?,
        accumulatedDepth: Int,
        requireFullInput: Boolean,
        consumedOut: ConsumedHolder,
    ): KeepRaw<CardanoTransaction> {
        val probeBase = explicitConfig ?: (expectedEra ?: CardanoEra.CONWAY).readerDecoderConfig
        val probeConfig = KeepRaw.reduceNestingDepth(probeBase, accumulatedDepth)
        return withBorrowedLedgerParser(source, offset, length, probeConfig) { probe ->
            val firstTok = probe.nextTokenBlocking() ?: throw CborException("Empty CardanoTransaction input", offset = 0L)
            val outerTag = consumeOptionalSingleTag(probe, firstTok, "CardanoTransaction")
            if (outerTag != null) {
                throw CborException("Unexpected CBOR tag #$outerTag on CardanoTransaction")
            }
            if (probe.currentToken != CborTokenType.START_ARRAY) {
                throw CborException("CardanoTransaction expected CBOR array, got ${probe.currentToken}")
            }
            val outerIndef = probe.isCurrentIndefinite
            val outerLen = probe.currentLength
            val elem0Tok = probe.nextTokenBlocking() ?: throw CborException("Truncated CardanoTransaction")
            if (elem0Tok == CborTokenType.END_ARRAY) {
                throw CborException("CardanoTransaction array must not be empty")
            }

            // HFC `[hfc_tag, tx_or_tag24]`
            if (elem0Tok == CborTokenType.UNSIGNED_INTEGER && !probe.hasCurrentTag && (outerIndef || outerLen == 2L)) {
                val tagEra = parseHfcTagEraU64(probe.ulongValue)
                if (tagEra == CardanoEra.BYRON) {
                    throw CborException("Byron transactions are not supported by CardanoTransactionReader; use CardanoTxBody.decodeKeepRaw")
                }
                if (expectedEra != null && tagEra != expectedEra) {
                    throw CborException("Expected $expectedEra HFC transaction wrapper, got $tagEra")
                }
                val payloadStartRel = probe.streamOffset
                val payloadTok = probe.nextTokenBlocking() ?: throw CborException("Truncated CardanoTransaction HFC payload")
                if (payloadTok == CborTokenType.TAG && probe.tagValue == TAG24_ULONG) {
                    val innerBytes =
                        readTag24PayloadBytesAtCurrentTag(
                            parser = probe,
                            era = tagEra,
                            maxMessageBytes = probeConfig.streamConstraints.maxDocumentBytes,
                        )
                    val endTok = probe.nextTokenBlocking()
                    if (endTok != CborTokenType.END_ARRAY) {
                        throw CborException("CardanoTransaction HFC wrapper expected 2 elements, got extra token $endTok")
                    }
                    if (requireFullInput) {
                        requireNoTrailingTokens(probe, "CardanoTransaction")
                    }
                    consumedOut.bytesConsumed = probe.streamOffset
                    val innerBase = explicitConfig ?: tagEra.readerDecoderConfig
                    val innerConfig = KeepRaw.reduceNestingDepth(innerBase, accumulatedDepth + 2)
                    val innerSource = CardanoByteSource(array = innerBytes, buffer = null)
                    return@withBorrowedLedgerParser withBorrowedLedgerBytesParser(
                        innerBytes,
                        0,
                        innerBytes.size,
                        innerConfig,
                    ) { innerParser ->
                        innerParser.nextTokenBlocking() ?: throw CborException("Empty embedded CardanoTransaction")
                        val tx = streamTupleAtCurrentToken(innerParser, innerSource, 0L, tagEra, innerConfig)
                        requireNoTrailingTokens(innerParser, "CardanoTransaction")
                        KeepRaw.trustedFromOwnedBytes(tx, innerBytes)
                    }
                } else {
                    val targetBase = explicitConfig ?: tagEra.readerDecoderConfig
                    if (targetBase === probeBase) {
                        val tx = streamTupleAtCurrentToken(probe, source, offset, tagEra, probeConfig)
                        val payloadEndRel = probe.streamOffset
                        val endTok = probe.nextTokenBlocking()
                        if (endTok != CborTokenType.END_ARRAY) {
                            throw CborException("CardanoTransaction HFC wrapper expected 2 elements, got extra token $endTok")
                        }
                        if (requireFullInput) {
                            requireNoTrailingTokens(probe, "CardanoTransaction")
                        }
                        consumedOut.bytesConsumed = probe.streamOffset
                        return@withBorrowedLedgerParser KeepRaw.trustedFromOwnedBytes(
                            tx,
                            source.copyCheckedSlice(offset + payloadStartRel, offset + payloadEndRel),
                        )
                    } else {
                        probe.skipChildrenUnvalidatedBlocking()
                        val payloadEndRel = probe.streamOffset
                        val endTok = probe.nextTokenBlocking()
                        if (endTok != CborTokenType.END_ARRAY) {
                            throw CborException("CardanoTransaction HFC wrapper expected 2 elements, got extra token $endTok")
                        }
                        if (requireFullInput) {
                            requireNoTrailingTokens(probe, "CardanoTransaction")
                        }
                        consumedOut.bytesConsumed = probe.streamOffset
                        val innerBytes = source.copyCheckedSlice(offset + payloadStartRel, offset + payloadEndRel)
                        val innerConfig = KeepRaw.reduceNestingDepth(targetBase, accumulatedDepth + 1)
                        val innerSource = CardanoByteSource(array = innerBytes, buffer = null)
                        return@withBorrowedLedgerParser withBorrowedLedgerBytesParser(
                            innerBytes,
                            0,
                            innerBytes.size,
                            innerConfig,
                        ) { innerParser ->
                            innerParser.nextTokenBlocking() ?: throw CborException("Empty CardanoTransaction")
                            val tx = streamTupleAtCurrentToken(innerParser, innerSource, 0L, tagEra, innerConfig)
                            requireNoTrailingTokens(innerParser, "CardanoTransaction")
                            KeepRaw.trustedFromOwnedBytes(tx, innerBytes)
                        }
                    }
                }
            }

            // Unwrapped transaction tuple
            val resolvedEra = expectedEra ?: peekUnwrappedTxEra(source, offset, length, probeConfig)
            val targetBase = explicitConfig ?: resolvedEra.readerDecoderConfig
            val targetConfig = KeepRaw.reduceNestingDepth(targetBase, accumulatedDepth)
            withBorrowedLedgerParser(source, offset, length, targetConfig) { parser ->
                parser.nextTokenBlocking() ?: throw CborException("Empty CardanoTransaction")
                val tx = streamTupleAtCurrentToken(parser, source, offset, resolvedEra, targetConfig)
                val txLen = parser.streamOffset
                if (requireFullInput) {
                    requireNoTrailingTokens(parser, "CardanoTransaction")
                }
                consumedOut.bytesConsumed = txLen
                KeepRaw.trustedFromOwnedBytes(tx, source.copyCheckedSlice(offset, offset + txLen))
            }
        }
    }

    private fun streamTupleAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): CardanoTransaction {
        if (era >= CardanoEra.DIJKSTRA) {
            return streamDijkstraTupleAtCurrentToken(parser, source, baseOffset, config, DIJKSTRA_TUPLE_ANY).toCardanoTransaction()
        }
        return streamPreDijkstraTupleAtCurrentToken(parser, source, baseOffset, era, config)
    }

    private fun openTransactionTupleAndStreamBody(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        config: CborDecoderConfig,
        minArity: Long,
        maxArity: Long,
        context: String,
    ): KeepRaw<CardanoTxBody> {
        val tok = parser.currentToken ?: throw CborException("Missing $context")
        val tag = consumeOptionalSingleTag(parser, tok, context)
        if (tag != null) {
            throw CborException("Unexpected tag #$tag on $context")
        }
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("$context expected CBOR array, got ${parser.currentToken}")
        }
        if (!parser.isCurrentIndefinite) {
            val knownLen = parser.currentLength
            if (knownLen < minArity || knownLen > maxArity) {
                throw CborException("$context expected array size in $minArity..$maxArity, got $knownLen")
            }
        }
        parser.nextTokenBlocking() ?: throw CborException("Truncated $context.body")
        return streamShelleyFamilyTxBodyKeepRawAtCurrentToken(parser, source, baseOffset, era, config)
    }

    private fun streamNextTupleWitnessSet(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        config: CborDecoderConfig,
        context: String,
    ): CardanoWitnessSet {
        parser.nextTokenBlocking() ?: throw CborException("Truncated $context.witnessSet")
        return streamWitnessSetAtCurrentToken(parser, source, baseOffset, era, config)
    }

    private fun streamFourthSlotAuxiliaryAndEnd(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        config: CborDecoderConfig,
        tupleContext: String,
        threeElementLabel: String,
        flag: Boolean,
        forbidFalseContext: String?,
    ): KeepRaw<CardanoAuxiliaryData>? {
        val fourthTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $tupleContext[3]")
        if (fourthTok == CborTokenType.END_ARRAY) {
            throw CborException("$threeElementLabel expects auxiliary_data/nil at index 2, got $flag")
        }
        if (forbidFalseContext != null && !flag) {
            throw CborException("Value `false` is not allowed for `is_valid` in $forbidFalseContext")
        }
        val aux = streamNullableAuxiliaryDataKeepRawAtCurrentToken(parser, fourthTok, source, baseOffset, era, config)
        requireFourElementTupleEnd(parser, tupleContext)
        return aux
    }

    private fun requireFourElementTupleEnd(
        parser: CborParser,
        context: String,
    ) {
        val endTok = parser.nextTokenBlocking()
        if (endTok != CborTokenType.END_ARRAY) {
            throw CborException("$context expected 4 elements, got extra token $endTok")
        }
    }

    private fun streamDijkstraTupleAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        config: CborDecoderConfig,
        mode: Int,
    ): DijkstraTransaction {
        val era = CardanoEra.DIJKSTRA
        val context =
            when (mode) {
                DIJKSTRA_TUPLE_BLOCK -> "Dijkstra block_transaction"
                DIJKSTRA_TUPLE_MEMPOOL -> "Dijkstra mempool_transaction"
                else -> "Dijkstra transaction"
            }
        val minArity = if (mode == DIJKSTRA_TUPLE_BLOCK) 4L else 3L
        val bodyKeepRaw = openTransactionTupleAndStreamBody(parser, source, baseOffset, era, config, minArity, 4L, context)
        val wits = streamNextTupleWitnessSet(parser, source, baseOffset, era, config, context)

        if (mode == DIJKSTRA_TUPLE_BLOCK) {
            val auxTok = parser.nextTokenBlocking() ?: throw CborException("Truncated Dijkstra block_transaction.auxiliaryData")
            val aux = streamNullableAuxiliaryDataKeepRawAtCurrentToken(parser, auxTok, source, baseOffset, era, config)
            parser.nextTokenBlocking() ?: throw CborException("Truncated Dijkstra block_transaction.isValid")
            val isValid = requireBoolAtCurrentToken(parser, "Dijkstra block_transaction.isValid")
            requireFourElementTupleEnd(parser, context)
            return DijkstraTransaction(bodyKeepRaw, wits, aux, isValid)
        }

        val thirdTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context[2]")
        if (isUntaggedBoolAtCurrentToken(parser, thirdTok)) {
            // Legacy 4-element mempool `[body, wits, true, aux/nil]` (or invalid 3-element `[body, wits, bool]`)
            val flag = requireBoolAtCurrentToken(parser, "Dijkstra mempool_transaction.isValid")
            val aux =
                streamFourthSlotAuxiliaryAndEnd(
                    parser = parser,
                    source = source,
                    baseOffset = baseOffset,
                    era = era,
                    config = config,
                    tupleContext = context,
                    threeElementLabel = "Dijkstra 3-element mempool_transaction",
                    flag = flag,
                    forbidFalseContext = "Dijkstra mempool_transaction",
                )
            return DijkstraTransaction(bodyKeepRaw, wits, aux, isValid = true)
        }

        if (thirdTok == CborTokenType.SIMPLE_VALUE && !parser.hasCurrentTag && parser.ulongValue != 22uL) {
            val label = if (mode == DIJKSTRA_TUPLE_MEMPOOL) "Dijkstra 3-element mempool_transaction" else "Dijkstra transaction"
            throw CborException("$label expects auxiliary_data/nil at index 2")
        }
        val aux = streamNullableAuxiliaryDataKeepRawAtCurrentToken(parser, thirdTok, source, baseOffset, era, config)
        if (mode == DIJKSTRA_TUPLE_MEMPOOL) {
            val endTok = parser.nextTokenBlocking()
            if (endTok != CborTokenType.END_ARRAY) {
                throw CborException("Dijkstra 3-element mempool_transaction expected END_ARRAY at index 3, got $endTok")
            }
            return DijkstraTransaction(bodyKeepRaw, wits, aux, isValid = true)
        }

        val fourthOrEnd = parser.nextTokenBlocking() ?: throw CborException("Truncated Dijkstra transaction")
        if (fourthOrEnd == CborTokenType.END_ARRAY) {
            // 3-element mempool `[body, wits, aux/nil]`
            return DijkstraTransaction(bodyKeepRaw, wits, aux, isValid = true)
        }
        // 4-element block `[body, wits, aux/nil, is_valid : bool]`
        val isValid = requireBoolAtCurrentToken(parser, "Dijkstra block_transaction.isValid")
        requireFourElementTupleEnd(parser, context)
        return DijkstraTransaction(bodyKeepRaw, wits, aux, isValid = isValid)
    }

    private fun streamPreDijkstraTupleAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): CardanoTransaction {
        val context = "$era transaction"
        val maxArity = if (era >= CardanoEra.ALONZO) 4L else 3L
        val bodyKeepRaw = openTransactionTupleAndStreamBody(parser, source, baseOffset, era, config, 3L, maxArity, context)
        val wits = streamNextTupleWitnessSet(parser, source, baseOffset, era, config, context)

        val thirdTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context[2]")
        if (isUntaggedBoolAtCurrentToken(parser, thirdTok)) {
            if (maxArity == 3L) {
                throw CborException("$era 3-element transaction expects auxiliary_data/nil at index 2")
            }
            val flag = requireBoolAtCurrentToken(parser, "$context.isValid")
            val aux =
                streamFourthSlotAuxiliaryAndEnd(
                    parser = parser,
                    source = source,
                    baseOffset = baseOffset,
                    era = era,
                    config = config,
                    tupleContext = context,
                    threeElementLabel = "$era 3-element transaction",
                    flag = flag,
                    forbidFalseContext = null,
                )
            return CardanoTransaction(era = era, body = bodyKeepRaw, witnessSet = wits, auxiliaryData = aux, isValid = flag)
        }

        val aux = streamNullableAuxiliaryDataKeepRawAtCurrentToken(parser, thirdTok, source, baseOffset, era, config)
        val endTok = parser.nextTokenBlocking()
        if (endTok != CborTokenType.END_ARRAY) {
            throw CborException("$context expected END_ARRAY after auxiliary_data, got $endTok")
        }
        return CardanoTransaction(era = era, body = bodyKeepRaw, witnessSet = wits, auxiliaryData = aux, isValid = true)
    }

    private fun streamAuxiliaryDataKeepRawAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoAuxiliaryData> {
        val auxStart = baseOffset + parser.currentOffset
        val auxVal = streamAuxiliaryDataAtCurrentToken(parser, source, baseOffset, era, config)
        val auxEnd = baseOffset + parser.streamOffset
        return KeepRaw.trustedFromOwnedBytes(auxVal, source.copyCheckedSlice(auxStart, auxEnd))
    }

    private fun streamNullableAuxiliaryDataKeepRawAtCurrentToken(
        parser: CborParser,
        tok: CborTokenType,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoAuxiliaryData>? =
        if (isUntaggedNullAtCurrentToken(parser, tok)) {
            null
        } else {
            streamAuxiliaryDataKeepRawAtCurrentToken(parser, source, baseOffset, era, config)
        }

    // =========================================================================
    // Headers: MultiEraHeaderEnvelope, ByronBlockHeader, ShelleyFamilyBlockHeader
    // =========================================================================

    fun decodeMultiEraHeaderEnvelope(
        bytes: ByteArray,
        customConfig: CborDecoderConfig?,
        maxMessageBytes: Long,
        requireFullInput: Boolean = true,
    ): MultiEraHeaderEnvelope =
        executeBytesDecode(bytes, requireFullInput, maxMessageBytes, "MultiEraHeaderEnvelope") { source, offset, len, consumed ->
            decodeMultiEraHeaderEnvelopeSlice(source, offset, len, customConfig, maxMessageBytes, requireFullInput, consumed)
        }

    fun decodeMultiEraHeaderEnvelope(
        buffer: LongByteBuffer,
        customConfig: CborDecoderConfig?,
        maxMessageBytes: Long,
        requireFullInput: Boolean = true,
    ): MultiEraHeaderEnvelope =
        executeBufferDecode(buffer, requireFullInput, maxMessageBytes, "MultiEraHeaderEnvelope") { source, offset, len, consumed ->
            decodeMultiEraHeaderEnvelopeSlice(source, offset, len, customConfig, maxMessageBytes, requireFullInput, consumed)
        }

    private fun decodeMultiEraHeaderEnvelopeSlice(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        customConfig: CborDecoderConfig?,
        maxMessageBytes: Long,
        requireFullInput: Boolean,
        consumedOut: ConsumedHolder,
    ): MultiEraHeaderEnvelope {
        val outerBase = customConfig ?: CardanoEra.BYRON.decoderConfig
        val effectiveOuter = KeepRaw.constrainMaxMessageBytes(outerBase, maxMessageBytes)
        return withBorrowedSourceParser(source, offset, length, effectiveOuter) { parser ->
            val rootTok = parser.nextTokenBlocking() ?: throw CborException("Empty MultiEraHeaderEnvelope", offset = 0L)
            val rootTag = consumeOptionalSingleTag(parser, rootTok, "MultiEraHeaderEnvelope")
            if (rootTag != null) {
                throw CborException("Unexpected tag #$rootTag on MultiEraHeaderEnvelope")
            }
            if (parser.currentToken != CborTokenType.START_ARRAY) {
                throw CborException("MultiEraHeaderEnvelope expected CBOR array, got ${parser.currentToken}")
            }
            if (!parser.isCurrentIndefinite && parser.currentLength != 2L) {
                throw CborException("MultiEraHeaderEnvelope expected array size in 2..2, got ${parser.currentLength}")
            }

            parser.nextTokenBlocking() ?: throw CborException("Truncated MultiEraHeaderEnvelope.eraTag")
            val eraTagU64 = requireUintULongAtCurrentToken(parser, "MultiEraHeaderEnvelope.eraTag")
            if (eraTagU64 > Int.MAX_VALUE.toULong()) {
                throw CborException("Unknown Cardano era ID: $eraTagU64")
            }
            val eraTag = eraTagU64.toInt()

            if (eraTag == 0) {
                val byronBase = customConfig ?: CardanoEra.BYRON.decoderConfig
                val byronMax = minOf(maxMessageBytes, byronBase.streamConstraints.maxDocumentBytes)
                val byronConfig = KeepRaw.constrainMaxMessageBytes(byronBase, byronMax)

                val secondStartAbs = offset + parser.streamOffset
                val secondTok = parser.nextTokenBlocking() ?: throw CborException("Truncated Byron header envelope")
                val isEbb: Boolean
                val rawHeader: KeepRaw<CardanoBlockHeader>

                if (secondTok == CborTokenType.START_ARRAY && (parser.isCurrentIndefinite || parser.currentLength == 2L)) {
                    val firstSubTok = parser.nextTokenBlocking() ?: throw CborException("Truncated ByronHeaderPrefix")
                    if (firstSubTok == CborTokenType.START_ARRAY) {
                        val prefIndef = parser.isCurrentIndefinite
                        val prefLen = parser.currentLength
                        if (!prefIndef && (prefLen < 1L || prefLen > 2L)) {
                            throw CborException("ByronHeaderPrefix expected array size in 1..2, got $prefLen")
                        }
                        parser.nextTokenBlocking() ?: throw CborException("Truncated ByronHeaderPrefix.variant")
                        val variant = requireBoundedIntAtCurrentToken(parser, 0, 1, "ByronHeaderPrefix.variant")
                        var prefCount = 1
                        while (true) {
                            val nextPref = parser.nextTokenBlocking() ?: throw CborException("Truncated ByronHeaderPrefix")
                            if (nextPref == CborTokenType.END_ARRAY) break
                            prefCount++
                            if (prefCount > 2) throw CborException("ByronHeaderPrefix expected array size in 1..2, got >2")
                            parser.skipChildrenBlocking()
                        }
                        isEbb = (variant == 0)
                        val embStartAbs = offset + parser.streamOffset
                        val embTok = parser.nextTokenBlocking() ?: throw CborException("Truncated Byron embedded header")
                        rawHeader =
                            decodeEmbeddedOrInlineByronHeader(
                                parser = parser,
                                source = source,
                                baseOffset = offset,
                                embStartAbs = embStartAbs,
                                embTok = embTok,
                                isEbb = isEbb,
                                byronConfig = byronConfig,
                                byronMax = byronMax,
                            )
                        val endPair = parser.nextTokenBlocking()
                        if (endPair != CborTokenType.END_ARRAY) {
                            throw CborException("Expected closing END_ARRAY for Byron header pair, got $endPair")
                        }
                    } else {
                        throw CborException("ByronHeaderPrefix expected CBOR array, got $firstSubTok")
                    }
                } else {
                    isEbb = false
                    rawHeader =
                        decodeEmbeddedOrInlineByronHeader(
                            parser = parser,
                            source = source,
                            baseOffset = offset,
                            embStartAbs = secondStartAbs,
                            embTok = secondTok,
                            isEbb = isEbb,
                            byronConfig = byronConfig,
                            byronMax = byronMax,
                        )
                }

                val endOuter = parser.nextTokenBlocking()
                if (endOuter != CborTokenType.END_ARRAY) {
                    throw CborException("MultiEraHeaderEnvelope expected 2 elements, got extra token $endOuter")
                }
                if (requireFullInput) {
                    requireNoTrailingTokens(parser, "MultiEraHeaderEnvelope")
                }
                consumedOut.bytesConsumed = parser.streamOffset
                return@withBorrowedSourceParser MultiEraHeaderEnvelope(CardanoEra.BYRON, rawHeader)
            }

            val era =
                try {
                    CardanoEra.fromEraId(eraTag)
                } catch (e: IllegalArgumentException) {
                    throw CborException(e.message ?: "Unknown Cardano era ID: $eraTag", cause = e)
                }
            val eraBase = customConfig ?: era.decoderConfig
            val eraMax = minOf(maxMessageBytes, eraBase.streamConstraints.maxDocumentBytes)
            val eraConfig = KeepRaw.constrainMaxMessageBytes(eraBase, eraMax)

            val payloadStartAbs = offset + parser.streamOffset
            val payloadTok = parser.nextTokenBlocking() ?: throw CborException("Truncated MultiEraHeaderEnvelope payload")
            val rawHeader: KeepRaw<CardanoBlockHeader> =
                if (payloadTok == CborTokenType.TAG && parser.tagValue == TAG24_ULONG) {
                    val innerDepth = parser.nestingDepth + 1
                    val innerBytes = readTag24PayloadBytesAtCurrentTag(parser, era, eraMax)
                    val innerConfig = KeepRaw.reduceNestingDepth(eraConfig, innerDepth)
                    val innerSource = CardanoByteSource(array = innerBytes, buffer = null)
                    CardanoParserPool.withBorrowedParser(innerBytes, 0, innerBytes.size, innerConfig) { innerParser ->
                        innerParser.nextTokenBlocking() ?: throw CborException("Empty embedded $era BlockHeader")
                        val decoded = streamShelleyFamilyBlockHeaderAtCurrentToken(innerParser, innerSource, 0L, era, retainHeaderKeepRaw = true)!!
                        requireNoTrailingTokens(innerParser, "$era BlockHeader")
                        KeepRaw.trustedFromOwnedBytes(decoded, innerBytes)
                    }
                } else {
                    if (eraConfig === effectiveOuter) {
                        val decoded = streamShelleyFamilyBlockHeaderAtCurrentToken(parser, source, offset, era, retainHeaderKeepRaw = true)!!
                        val payloadEndAbs = offset + parser.streamOffset
                        KeepRaw.trustedFromOwnedBytes(decoded, source.copyCheckedSlice(payloadStartAbs, payloadEndAbs))
                    } else {
                        parser.skipChildrenBlocking()
                        val payloadEndAbs = offset + parser.streamOffset
                        val rawSlice = source.copyCheckedSlice(payloadStartAbs, payloadEndAbs)
                        val innerConfig = KeepRaw.reduceNestingDepth(eraConfig, 1)
                        val innerSource = CardanoByteSource(array = rawSlice, buffer = null)
                        CardanoParserPool.withBorrowedParser(rawSlice, 0, rawSlice.size, innerConfig) { innerParser ->
                            innerParser.nextTokenBlocking() ?: throw CborException("Empty $era BlockHeader")
                            val decoded = streamShelleyFamilyBlockHeaderAtCurrentToken(innerParser, innerSource, 0L, era, retainHeaderKeepRaw = true)!!
                            requireNoTrailingTokens(innerParser, "$era BlockHeader")
                            KeepRaw.trustedFromOwnedBytes(decoded, rawSlice)
                        }
                    }
                }

            val endOuter = parser.nextTokenBlocking()
            if (endOuter != CborTokenType.END_ARRAY) {
                throw CborException("MultiEraHeaderEnvelope expected 2 elements, got extra token $endOuter")
            }
            if (requireFullInput) {
                requireNoTrailingTokens(parser, "MultiEraHeaderEnvelope")
            }
            consumedOut.bytesConsumed = parser.streamOffset
            MultiEraHeaderEnvelope(era, rawHeader)
        }
    }

    private fun decodeEmbeddedOrInlineByronHeader(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        embStartAbs: Long,
        embTok: CborTokenType,
        isEbb: Boolean,
        byronConfig: CborDecoderConfig,
        byronMax: Long,
    ): KeepRaw<CardanoBlockHeader> =
        if (embTok == CborTokenType.TAG && parser.tagValue == TAG24_ULONG) {
            val innerDepth = parser.nestingDepth + 1
            val innerBytes = readTag24PayloadBytesAtCurrentTag(parser, CardanoEra.BYRON, byronMax)
            val innerConfig = KeepRaw.reduceNestingDepth(byronConfig, innerDepth)
            CardanoParserPool.withBorrowedParser(innerBytes, 0, innerBytes.size, innerConfig) { innerParser ->
                innerParser.nextTokenBlocking() ?: throw CborException("Empty embedded ByronBlockHeader")
                val header = streamByronBlockHeaderAtCurrentToken(innerParser, isEbb)
                requireNoTrailingTokens(innerParser, "ByronBlockHeader")
                KeepRaw.trustedFromOwnedBytes(header, innerBytes)
            }
        } else {
            val header = streamByronBlockHeaderAtCurrentToken(parser, isEbb)
            val embEndAbs = baseOffset + parser.streamOffset
            KeepRaw.trustedFromOwnedBytes(header, source.copyCheckedSlice(embStartAbs, embEndAbs))
        }

    private fun streamByronBlockHeaderAtCurrentToken(
        parser: CborParser,
        isEpochBoundary: Boolean,
    ): ByronBlockHeader {
        val tok = parser.currentToken ?: throw CborException("Missing ByronBlockHeader")
        val tag = consumeOptionalSingleTag(parser, tok, "ByronBlockHeader")
        if (tag != null) {
            throw CborException("Unexpected tag #$tag on ByronBlockHeader")
        }
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("ByronBlockHeader expected CBOR array, got ${parser.currentToken}")
        }
        if (!parser.isCurrentIndefinite && parser.currentLength != 5L) {
            throw CborException("ByronBlockHeader expected array size in 5..5, got ${parser.currentLength}")
        }
        parser.nextTokenBlocking() ?: throw CborException("Truncated ByronBlockHeader.protocolMagic")
        val magic = requireUintAtCurrentToken(parser, "ByronBlockHeader.protocolMagic")
        parser.nextTokenBlocking() ?: throw CborException("Truncated ByronBlockHeader.prevBlockHash")
        val prevHash = readBytesAtCurrentToken(parser, "ByronBlockHeader.prevBlockHash", expectedSize = 32)
        // [2]: body_proof (skip)
        parser.nextTokenBlocking() ?: throw CborException("Truncated ByronBlockHeader.bodyProof")
        parser.skipChildrenBlocking()
        // [3]: consensusData
        val consTok = parser.nextTokenBlocking() ?: throw CborException("Truncated ByronBlockHeader.consensusData")
        val consTag = consumeOptionalSingleTag(parser, consTok, "ByronBlockHeader.consensusData")
        if (consTag != null) throw CborException("Unexpected tag #$consTag on ByronBlockHeader.consensusData")
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("ByronBlockHeader.consensusData expected CBOR array, got ${parser.currentToken}")
        }
        val header =
            if (isEpochBoundary) {
                if (!parser.isCurrentIndefinite && parser.currentLength != 2L) {
                    throw CborException("Byron EBB consensusData expects 2 elements, got ${parser.currentLength}")
                }
                parser.nextTokenBlocking() ?: throw CborException("Truncated ByronEbb.epoch")
                val epoch = requireUintAtCurrentToken(parser, "ByronEbb.epoch")
                val diffTok = parser.nextTokenBlocking() ?: throw CborException("Truncated ByronEbb.difficulty")
                requireUntaggedFixedArrayStart(parser, diffTok, 1, "ByronEbb.difficulty")
                parser.nextTokenBlocking() ?: throw CborException("Truncated ByronEbb.difficulty[0]")
                val difficulty = requireUintAtCurrentToken(parser, "ByronEbb.difficulty[0]")
                requireArrayEnd(parser, "ByronEbb.difficulty", 1)
                requireArrayEnd(parser, "Byron EBB consensusData", 2)
                ByronBlockHeader(magic, prevHash, epoch, 0L, difficulty, isEpochBoundary = true)
            } else {
                if (!parser.isCurrentIndefinite && parser.currentLength != 4L) {
                    throw CborException("Byron main header consensusData expects 4 elements, got ${parser.currentLength}")
                }
                val slotIdTok = parser.nextTokenBlocking() ?: throw CborException("Truncated ByronHeader.slotId")
                requireUntaggedFixedArrayStart(parser, slotIdTok, 2, "ByronHeader.slotId")
                parser.nextTokenBlocking() ?: throw CborException("Truncated ByronHeader.epoch")
                val epoch = requireUintAtCurrentToken(parser, "ByronHeader.epoch")
                parser.nextTokenBlocking() ?: throw CborException("Truncated ByronHeader.slot")
                val slot = requireUintAtCurrentToken(parser, "ByronHeader.slot")
                requireArrayEnd(parser, "ByronHeader.slotId", 2)
                // pubkey (skip)
                parser.nextTokenBlocking() ?: throw CborException("Truncated ByronHeader.pubKey")
                parser.skipChildrenBlocking()
                // difficulty: [uint]
                val diffTok = parser.nextTokenBlocking() ?: throw CborException("Truncated ByronHeader.difficulty")
                requireUntaggedFixedArrayStart(parser, diffTok, 1, "ByronHeader.difficulty")
                parser.nextTokenBlocking() ?: throw CborException("Truncated ByronHeader.difficulty[0]")
                val difficulty = requireUintAtCurrentToken(parser, "ByronHeader.difficulty[0]")
                requireArrayEnd(parser, "ByronHeader.difficulty", 1)
                // sig (skip)
                parser.nextTokenBlocking() ?: throw CborException("Truncated ByronHeader.signature")
                parser.skipChildrenBlocking()
                requireArrayEnd(parser, "Byron main header consensusData", 4)
                ByronBlockHeader(magic, prevHash, epoch, slot, difficulty, isEpochBoundary = false)
            }
        // [4]: extra (skip)
        parser.nextTokenBlocking() ?: throw CborException("Truncated ByronBlockHeader.extra")
        parser.skipChildrenBlocking()
        requireArrayEnd(parser, "ByronBlockHeader", 5)
        return header
    }

    private fun streamShelleyFamilyBlockHeaderAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        retainHeaderKeepRaw: Boolean,
    ): ShelleyFamilyBlockHeader? {
        val tok = parser.currentToken ?: throw CborException("Missing $era BlockHeader")
        val tag = consumeOptionalSingleTag(parser, tok, "$era BlockHeader")
        if (tag != null) {
            throw CborException("Unexpected tag #$tag on $era BlockHeader")
        }
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("$era BlockHeader expected CBOR array, got ${parser.currentToken}")
        }
        if (!parser.isCurrentIndefinite && parser.currentLength != 2L) {
            throw CborException("$era BlockHeader expected array size in 2..2, got ${parser.currentLength}")
        }

        parser.nextTokenBlocking() ?: throw CborException("Truncated $era BlockHeader.headerBody")
        val bodyStart = if (retainHeaderKeepRaw) baseOffset + parser.currentOffset else 0L
        val headerBody = streamShelleyFamilyHeaderBodyAtCurrentToken(parser, era, retainValues = retainHeaderKeepRaw)
        val bodyEnd = if (retainHeaderKeepRaw) baseOffset + parser.streamOffset else 0L

        parser.nextTokenBlocking() ?: throw CborException("Truncated $era BlockHeader.kesSignature")
        val kesSig =
            if (retainHeaderKeepRaw) {
                readBytesAtCurrentToken(parser, "$era BlockHeader.kesSignature")
            } else {
                skipByteStringAnyLength(parser, "$era BlockHeader.kesSignature")
                EMPTY_BYTES
            }
        requireArrayEnd(parser, "$era BlockHeader", 2)

        if (!retainHeaderKeepRaw) return null
        val bodyKeepRaw = KeepRaw.trustedFromOwnedBytes(headerBody!!, source.copyCheckedSlice(bodyStart, bodyEnd))
        return ShelleyFamilyBlockHeader(era, bodyKeepRaw, kesSig)
    }

    private fun streamShelleyFamilyHeaderBodyAtCurrentToken(
        parser: CborParser,
        era: CardanoEra,
        retainValues: Boolean,
    ): ShelleyFamilyHeaderBody? {
        val expectedArity =
            when {
                era >= CardanoEra.DIJKSTRA -> 12
                era >= CardanoEra.BABBAGE -> 10
                else -> 15
            }
        val tok = parser.currentToken ?: throw CborException("Missing $era HeaderBody")
        requireUntaggedFixedArrayStart(parser, tok, expectedArity, "$era HeaderBody")

        // 0: blockNumber
        parser.nextTokenBlocking() ?: throw CborException("Truncated HeaderBody.blockNumber")
        val blockNo = requireUintAtCurrentToken(parser, "HeaderBody.blockNumber")
        // 1: slot
        parser.nextTokenBlocking() ?: throw CborException("Truncated HeaderBody.slot")
        val slot = requireUintAtCurrentToken(parser, "HeaderBody.slot")
        // 2: prevHash (null or bstr(0 / 32))
        val prevTok = parser.nextTokenBlocking() ?: throw CborException("Truncated HeaderBody.prevHash")
        val prevHash: ByteArray? =
            when {
                prevTok == CborTokenType.SIMPLE_VALUE -> {
                    if (parser.hasCurrentTag || parser.ulongValue != 22uL) {
                        throw CborException("HeaderBody.prevHash simple value must be untagged null")
                    }
                    null
                }
                prevTok == CborTokenType.BYTE_STRING || prevTok == CborTokenType.START_INDEFINITE_BYTE_STRING -> {
                    if (retainValues) {
                        val b = readBytesAtCurrentToken(parser, "HeaderBody.prevHash")
                        if (b.isEmpty()) null else b.also { checkHashSize(it, 32, "HeaderBody.prevHash") }
                    } else {
                        val len = skipByteStringReturningLength(parser, "HeaderBody.prevHash")
                        if (len != 0L && len != 32L) {
                            throw CborException("HeaderBody.prevHash expected 32 bytes, got $len")
                        }
                        null
                    }
                }
                else -> throw CborException("Invalid HeaderBody.prevHash token: $prevTok")
            }
        // 3: issuerVkey (32)
        parser.nextTokenBlocking() ?: throw CborException("Truncated HeaderBody.issuerVkey")
        val issuerVkey =
            if (retainValues) {
                readBytesAtCurrentToken(parser, "HeaderBody.issuerVkey", expectedSize = 32)
            } else {
                skipByteStringExactLength(parser, "HeaderBody.issuerVkey", 32)
                EMPTY_BYTES
            }
        // 4: vrfVkey (32)
        parser.nextTokenBlocking() ?: throw CborException("Truncated HeaderBody.vrfVkey")
        val vrfVkey =
            if (retainValues) {
                readBytesAtCurrentToken(parser, "HeaderBody.vrfVkey", expectedSize = 32)
            } else {
                skipByteStringExactLength(parser, "HeaderBody.vrfVkey", 32)
                EMPTY_BYTES
            }

        return when {
            era >= CardanoEra.DIJKSTRA -> {
                val vrfTok = parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraHeaderBody.vrfResult")
                requireUntaggedFixedArrayStart(parser, vrfTok, 2, "DijkstraHeaderBody.vrfResult")
                parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraHeaderBody.vrfResult.output")
                skipByteStringExactLength(parser, "DijkstraHeaderBody.vrfResult.output", 64)
                parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraHeaderBody.vrfResult.proof")
                skipByteStringExactLength(parser, "DijkstraHeaderBody.vrfResult.proof", 80)
                requireArrayEnd(parser, "DijkstraHeaderBody.vrfResult", 2)

                parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraHeaderBody.blockBodySize")
                val bodySize = requireUint32AtCurrentToken(parser, "DijkstraHeaderBody.blockBodySize")

                parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraHeaderBody.blockBodyHash")
                val bodyHash =
                    if (retainValues) {
                        readBytesAtCurrentToken(parser, "DijkstraHeaderBody.blockBodyHash", expectedSize = 32)
                    } else {
                        skipByteStringExactLength(parser, "DijkstraHeaderBody.blockBodyHash", 32)
                        EMPTY_BYTES
                    }

                val opCertTok = parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraHeaderBody.operationalCert")
                skipFixedArrayElements(parser, opCertTok, 4, "DijkstraHeaderBody.operationalCert")

                val verTok = parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraHeaderBody.headerVersionInfo")
                requireUntaggedFixedArrayStart(parser, verTok, 2, "DijkstraHeaderBody.headerVersionInfo")
                parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraHeaderBody.highestSupportedMajorVersion")
                val highestMajor =
                    requireBoundedIntAtCurrentToken(parser, 0, Int.MAX_VALUE, "DijkstraHeaderBody.highestSupportedMajorVersion")
                parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraHeaderBody.selfReportedSoftwareTag")
                val softwareTag = requireUint32AtCurrentToken(parser, "DijkstraHeaderBody.selfReportedSoftwareTag").toInt()
                requireArrayEnd(parser, "DijkstraHeaderBody.headerVersionInfo", 2)

                parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraHeaderBody.blockBodyContainsLeiosCert")
                val hasLeiosCert = requireBoolAtCurrentToken(parser, "DijkstraHeaderBody.blockBodyContainsLeiosCert")

                val ebTok = parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraHeaderBody.ebAnnouncement")
                val ebAnn =
                    if (isUntaggedNullAtCurrentToken(parser, ebTok)) {
                        null
                    } else {
                        streamEbReferencesAnnouncementAtCurrentToken(parser)
                    }
                requireArrayEnd(parser, "$era HeaderBody", 12)

                if (!retainValues) {
                    null
                } else {
                    ShelleyFamilyHeaderBody(
                        era = era,
                        blockNumber = blockNo,
                        slot = slot,
                        prevHash = prevHash,
                        issuerVkey = issuerVkey,
                        vrfVkey = vrfVkey,
                        blockBodySize = bodySize,
                        blockBodyHash = bodyHash,
                        protocolMajor = highestMajor,
                        protocolMinor = softwareTag,
                        containsLeiosCert = hasLeiosCert,
                        ebReferencesAnnouncement = ebAnn,
                    )
                }
            }
            era >= CardanoEra.BABBAGE -> {
                val vrfTok = parser.nextTokenBlocking() ?: throw CborException("Truncated PraosHeaderBody.vrfResult")
                requireUntaggedFixedArrayStart(parser, vrfTok, 2, "PraosHeaderBody.vrfResult")
                parser.nextTokenBlocking() ?: throw CborException("Truncated PraosHeaderBody.vrfResult.output")
                skipByteStringAnyLength(parser, "PraosHeaderBody.vrfResult.output")
                parser.nextTokenBlocking() ?: throw CborException("Truncated PraosHeaderBody.vrfResult.proof")
                skipByteStringExactLength(parser, "PraosHeaderBody.vrfResult.proof", 80)
                requireArrayEnd(parser, "PraosHeaderBody.vrfResult", 2)

                parser.nextTokenBlocking() ?: throw CborException("Truncated PraosHeaderBody.blockBodySize")
                val bodySize = requireUintAtCurrentToken(parser, "PraosHeaderBody.blockBodySize")

                parser.nextTokenBlocking() ?: throw CborException("Truncated PraosHeaderBody.blockBodyHash")
                val bodyHash =
                    if (retainValues) {
                        readBytesAtCurrentToken(parser, "PraosHeaderBody.blockBodyHash", expectedSize = 32)
                    } else {
                        skipByteStringExactLength(parser, "PraosHeaderBody.blockBodyHash", 32)
                        EMPTY_BYTES
                    }

                val opCertTok = parser.nextTokenBlocking() ?: throw CborException("Truncated PraosHeaderBody.operationalCert")
                skipFixedArrayElements(parser, opCertTok, 4, "PraosHeaderBody.operationalCert")

                val protoTok = parser.nextTokenBlocking() ?: throw CborException("Truncated PraosHeaderBody.protocolVersion")
                requireUntaggedFixedArrayStart(parser, protoTok, 2, "PraosHeaderBody.protocolVersion")
                parser.nextTokenBlocking() ?: throw CborException("Truncated PraosHeaderBody.protoMajor")
                val major = requireBoundedIntAtCurrentToken(parser, 0, Int.MAX_VALUE, "PraosHeaderBody.protoMajor")
                parser.nextTokenBlocking() ?: throw CborException("Truncated PraosHeaderBody.protoMinor")
                val minor = requireBoundedIntAtCurrentToken(parser, 0, Int.MAX_VALUE, "PraosHeaderBody.protoMinor")
                requireArrayEnd(parser, "PraosHeaderBody.protocolVersion", 2)

                requireArrayEnd(parser, "$era HeaderBody", 10)
                if (!retainValues) {
                    null
                } else {
                    ShelleyFamilyHeaderBody(era, blockNo, slot, prevHash, issuerVkey, vrfVkey, bodySize, bodyHash, major, minor)
                }
            }
            else -> {
                // TPraos 15-element flat tuple
                val nonceTok = parser.nextTokenBlocking() ?: throw CborException("Truncated TpraosHeaderBody.nonceVrf")
                skipFixedArrayElements(parser, nonceTok, 2, "TpraosHeaderBody.nonceVrf")
                val leaderTok = parser.nextTokenBlocking() ?: throw CborException("Truncated TpraosHeaderBody.leaderVrf")
                skipFixedArrayElements(parser, leaderTok, 2, "TpraosHeaderBody.leaderVrf")

                parser.nextTokenBlocking() ?: throw CborException("Truncated TpraosHeaderBody.blockBodySize")
                val bodySize = requireUintAtCurrentToken(parser, "TpraosHeaderBody.blockBodySize")

                parser.nextTokenBlocking() ?: throw CborException("Truncated TpraosHeaderBody.blockBodyHash")
                val bodyHash =
                    if (retainValues) {
                        readBytesAtCurrentToken(parser, "TpraosHeaderBody.blockBodyHash", expectedSize = 32)
                    } else {
                        skipByteStringExactLength(parser, "TpraosHeaderBody.blockBodyHash", 32)
                        EMPTY_BYTES
                    }

                // [9..12]: opCert flat fields (4 items)
                for (k in 9..12) {
                    parser.nextTokenBlocking() ?: throw CborException("Truncated TpraosHeaderBody[$k]")
                    parser.skipChildrenBlocking()
                }

                parser.nextTokenBlocking() ?: throw CborException("Truncated TpraosHeaderBody.protoMajor")
                val major = requireBoundedIntAtCurrentToken(parser, 0, Int.MAX_VALUE, "TpraosHeaderBody.protoMajor")
                parser.nextTokenBlocking() ?: throw CborException("Truncated TpraosHeaderBody.protoMinor")
                val minor = requireBoundedIntAtCurrentToken(parser, 0, Int.MAX_VALUE, "TpraosHeaderBody.protoMinor")

                requireArrayEnd(parser, "$era HeaderBody", 15)
                if (!retainValues) {
                    null
                } else {
                    ShelleyFamilyHeaderBody(era, blockNo, slot, prevHash, issuerVkey, vrfVkey, bodySize, bodyHash, major, minor)
                }
            }
        }
    }

    private fun streamEbReferencesAnnouncementAtCurrentToken(parser: CborParser): EbReferencesAnnouncement {
        val tok = parser.currentToken ?: throw CborException("Missing EbReferencesAnnouncement")
        requireUntaggedFixedArrayStart(parser, tok, 2, "EbReferencesAnnouncement")
        parser.nextTokenBlocking() ?: throw CborException("Truncated EbReferencesAnnouncement.ebHash")
        val hash = readBytesAtCurrentToken(parser, "EbReferencesAnnouncement.ebHash", expectedSize = 32)
        parser.nextTokenBlocking() ?: throw CborException("Truncated EbReferencesAnnouncement.ebSize")
        val size = requireUint32AtCurrentToken(parser, "EbReferencesAnnouncement.ebSize")
        requireArrayEnd(parser, "EbReferencesAnnouncement", 2)
        return EbReferencesAnnouncement(hash, size)
    }

    fun decodeEbReferences(
        bytes: ByteArray,
        config: CborDecoderConfig = CardanoEra.DIJKSTRA.decoderConfig,
        maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        requireFullInput: Boolean = true,
    ): CborOrderedMap<String, Long> =
        executeBytesDecode(bytes, requireFullInput, maxMessageBytes, "eb_references") { source, offset, len, consumed ->
            decodeEbReferencesSlice(source, offset, len, config, maxMessageBytes, requireFullInput, consumed)
        }

    fun decodeEbReferences(
        buffer: LongByteBuffer,
        config: CborDecoderConfig = CardanoEra.DIJKSTRA.decoderConfig,
        maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        requireFullInput: Boolean = true,
    ): CborOrderedMap<String, Long> =
        executeBufferDecode(buffer, requireFullInput, maxMessageBytes, "eb_references") { source, offset, len, consumed ->
            decodeEbReferencesSlice(source, offset, len, config, maxMessageBytes, requireFullInput, consumed)
        }

    private fun decodeEbReferencesSlice(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        config: CborDecoderConfig,
        maxMessageBytes: Long,
        requireFullInput: Boolean,
        consumedOut: ConsumedHolder,
    ): CborOrderedMap<String, Long> {
        val strictBase =
            if (config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.REJECT) {
                config
            } else {
                config.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT)
            }
        val effectiveConfig = KeepRaw.constrainMaxMessageBytes(strictBase, maxMessageBytes)
        return withBorrowedSourceParser(source, offset, length, effectiveConfig) { parser ->
            val tok = parser.nextTokenBlocking() ?: throw CborException("Empty eb_references", offset = 0L)
            if (tok == CborTokenType.TAG) {
                throw CborException("Expected untagged CBOR map for CborOrderedMap, got tag=#${parser.tagValue}")
            }
            if (tok != CborTokenType.START_MAP) {
                throw CborException("CborOrderedMap requires a CBOR map payload, got $tok")
            }
            val result = LinkedHashMap<String, Long>(boundedCollectionCap(parser, 16))
            while (true) {
                val keyTok =
                    parser.nextTokenBlocking()
                        ?: throw CborException("Truncated eb_references", offset = parser.streamOffset)
                if (keyTok == CborTokenType.END_MAP) break
                val txHashHex = readBytesAtCurrentToken(parser, "eb_references.txHash", expectedSize = 32).toHexString()
                if (result.containsKey(txHashHex)) {
                    throw CborException("Duplicate decoded key in CborOrderedMap: $txHashHex")
                }
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated eb_references.txSize", offset = parser.streamOffset)
                val txSize = requireUint32AtCurrentToken(parser, "eb_references.txSize")
                result[txHashHex] = txSize
            }
            if (result.isEmpty()) {
                throw CborException("Cardano nonempty_omap ({+ K => V}) must not be empty")
            }
            val consumed = parser.streamOffset
            if (requireFullInput) {
                requireNoTrailingTokens(parser, "eb_references")
            }
            consumedOut.bytesConsumed = consumed
            CborOrderedMap.ofOwnedUniqueMap(result)
        }
    }

    // =========================================================================
    // CardanoTxBody & CardanoTxOutput Streaming
    // =========================================================================

    fun decodeTxBodyKeepRaw(
        bytes: ByteArray,
        config: CborDecoderConfig,
        era: CardanoEra,
        maxMessageBytes: Long,
        requireFullInput: Boolean = true,
    ): KeepRaw<CardanoTxBody> =
        executeBytesDecode(bytes, requireFullInput, maxMessageBytes, "$era transaction_body") { source, offset, len, consumed ->
            decodeTxBodySlice(source, offset, len, config, era, maxMessageBytes, requireFullInput, consumed)
        }

    fun decodeTxBodyKeepRaw(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
        era: CardanoEra,
        maxMessageBytes: Long,
        requireFullInput: Boolean = true,
    ): KeepRaw<CardanoTxBody> =
        executeBufferDecode(buffer, requireFullInput, maxMessageBytes, "$era transaction_body") { source, offset, len, consumed ->
            decodeTxBodySlice(source, offset, len, config, era, maxMessageBytes, requireFullInput, consumed)
        }

    private fun decodeTxBodySlice(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        config: CborDecoderConfig,
        era: CardanoEra,
        maxMessageBytes: Long,
        requireFullInput: Boolean,
        consumedOut: ConsumedHolder,
    ): KeepRaw<CardanoTxBody> {
        val effectiveConfig = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
        return withBorrowedLedgerParser(source, offset, length, effectiveConfig) { parser ->
            parser.nextTokenBlocking() ?: throw CborException("Empty $era transaction_body", offset = 0L)
            val keepRaw =
                if (era == CardanoEra.BYRON) {
                    val bodyStart = offset + parser.currentOffset
                    val body = streamByronTxBodyAtCurrentToken(parser, source, offset, effectiveConfig)
                    val bodyEnd = offset + parser.streamOffset
                    KeepRaw.trustedFromOwnedBytes(body, source.copyCheckedSlice(bodyStart, bodyEnd))
                } else {
                    streamShelleyFamilyTxBodyKeepRawAtCurrentToken(parser, source, offset, era, effectiveConfig)
                }
            val bodyLen = parser.streamOffset
            if (requireFullInput) {
                requireNoTrailingTokens(parser, "$era transaction_body")
            }
            consumedOut.bytesConsumed = bodyLen
            keepRaw
        }
    }

    private fun streamByronTxBodyAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        config: CborDecoderConfig,
    ): CardanoTxBody {
        val tok = parser.currentToken ?: throw CborException("Missing ByronTxBody")
        requireUntaggedFixedArrayStart(parser, tok, 3, "ByronTxBody")

        // [0]: inputs = [+ [uint, #6.24(bstr .cbor [txId, ix])]] (with optional #6.0 on ByronTxIn)
        val inTok = parser.nextTokenBlocking() ?: throw CborException("Truncated ByronTxBody.inputs")
        val inTag = consumeOptionalSingleTag(parser, inTok, "ByronTxBody.inputs")
        if (inTag != null) throw CborException("Unexpected tag #$inTag on ByronTxBody.inputs")
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("ByronTxBody.inputs expected CBOR array, got ${parser.currentToken}")
        }
        val inputSet = LinkedHashSet<CardanoTxInput>(boundedCollectionCap(parser, 8))
        var inputCount = 0
        while (true) {
            val elemTok = parser.nextTokenBlocking() ?: throw CborException("Truncated ByronTxBody.inputs")
            if (elemTok == CborTokenType.END_ARRAY) break
            inputCount++
            val txInTag = consumeOptionalSingleTag(parser, elemTok, "ByronTxIn")
            if (txInTag != null && txInTag != 0uL) {
                throw CborException("ByronTxIn expected untagged or #6.0 CBOR array, got tag #$txInTag")
            }
            if (parser.currentToken != CborTokenType.START_ARRAY) {
                throw CborException("ByronTxIn expected CBOR array, got ${parser.currentToken}")
            }
            if (!parser.isCurrentIndefinite && parser.currentLength != 2L) {
                throw CborException("ByronTxIn expected array size in 2..2, got ${parser.currentLength}")
            }
            parser.nextTokenBlocking() ?: throw CborException("Truncated ByronTxIn[0]")
            val inType = requireUintAtCurrentToken(parser, "ByronTxIn.type")
            if (inType != 0L) {
                throw CborException("Unsupported ByronTxIn type $inType (expected 0)")
            }
            val ptrTok = parser.nextTokenBlocking() ?: throw CborException("Truncated ByronTxIn[1]")
            if (ptrTok != CborTokenType.TAG || parser.tagValue != TAG24_ULONG) {
                throw CborException("Expected CBOR Tag 24 (#6.24) in ByronTxIn[1], got $ptrTok")
            }
            val innerDepth = parser.nestingDepth + 1
            val ptrBytes = readTag24PayloadBytesAtCurrentTag(parser, CardanoEra.BYRON, config.streamConstraints.maxDocumentBytes)
            requireArrayEnd(parser, "ByronTxIn", 2)
            val innerConfig = KeepRaw.reduceNestingDepth(config, innerDepth)
            CardanoParserPool.withBorrowedParser(ptrBytes, 0, ptrBytes.size, innerConfig) { ptrParser ->
                ptrParser.nextTokenBlocking() ?: throw CborException("Empty ByronTxIn pointer")
                inputSet.add(streamTxInputAtCurrentToken(ptrParser))
                requireNoTrailingTokens(ptrParser, "ByronTxIn pointer")
            }
        }
        if (inputCount == 0) {
            throw CborException("Byron transaction inputs must not be empty")
        }

        // [1]: outputs = [+ [address_cbor, coin]]
        val outTok = parser.nextTokenBlocking() ?: throw CborException("Truncated ByronTxBody.outputs")
        val outTag = consumeOptionalSingleTag(parser, outTok, "ByronTxBody.outputs")
        if (outTag != null) throw CborException("Unexpected tag #$outTag on ByronTxBody.outputs")
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("ByronTxBody.outputs expected CBOR array, got ${parser.currentToken}")
        }
        val outputs = ArrayList<CardanoTxOutput>(boundedCollectionCap(parser, 8))
        while (true) {
            val elemTok = parser.nextTokenBlocking() ?: throw CborException("Truncated ByronTxBody.outputs")
            if (elemTok == CborTokenType.END_ARRAY) break
            requireUntaggedFixedArrayStart(parser, elemTok, 2, "ByronTxOut")
            val addrTok = parser.nextTokenBlocking() ?: throw CborException("Truncated ByronTxOut.address")
            val addrStart = baseOffset + parser.currentOffset
            skipFixedArrayElements(parser, addrTok, 2, "ByronTxOut.address")
            val addrEnd = baseOffset + parser.streamOffset
            val addrBytes = source.copyCheckedSlice(addrStart, addrEnd)
            CardanoLedgerValidation.validateCardanoAddress(addrBytes, "ByronTxOut.address")
            parser.nextTokenBlocking() ?: throw CborException("Truncated ByronTxOut.coin")
            val coin = ulongToBigInteger(requireUintULongAtCurrentToken(parser, "ByronTxOut.coin"))
            requireArrayEnd(parser, "ByronTxOut", 2)
            outputs.add(CardanoTxOutput.trusted(addrBytes, coin, null, null, null, emptyMap()))
        }
        if (outputs.isEmpty()) {
            throw CborException("Byron transaction outputs must not be empty")
        }

        // [2]: attributes (untagged CBOR map)
        val attrTok = parser.nextTokenBlocking() ?: throw CborException("Truncated ByronTxBody.attributes")
        if (attrTok != CborTokenType.START_MAP) {
            throw CborException("ByronTxBody.attributes expected untagged CBOR map, got $attrTok")
        }
        skipAndValidateRawExtensionValue(parser, source, baseOffset, config)
        requireArrayEnd(parser, "ByronTxBody", 3)

        return CardanoTxBody.trusted(
            era = CardanoEra.BYRON,
            inputs = CborSet.create(inputSet, hasTag258 = true),
            outputs = outputs,
            fee = BigInteger.ZERO,
            rawFields = emptyMap(),
        )
    }

    /**
     * Streams a Shelley..Dijkstra `transaction_body` map directly from tokens in ONE pass while
     * capturing `[bodyStart, bodyEnd)` once for `KeepRaw<CardanoTxBody>` and sharing `ownedBodyBytes`
     * with the body's lazy `rawFields` map, while giving each post-Alonzo map output its own isolated slice.
     */
    @Suppress("UNCHECKED_CAST")
    private fun streamShelleyFamilyTxBodyKeepRawAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        effectiveConfig: CborDecoderConfig,
    ): KeepRaw<CardanoTxBody> =
        streamBodyMapKeepRawAtCurrentToken(parser, source, baseOffset, era, effectiveConfig, isSubTx = false) as KeepRaw<CardanoTxBody>

    @Suppress("UNCHECKED_CAST")
    private fun streamDijkstraSubTxBodyKeepRawAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        effectiveConfig: CborDecoderConfig,
    ): KeepRaw<DijkstraSubTxBody> =
        streamBodyMapKeepRawAtCurrentToken(
            parser = parser,
            source = source,
            baseOffset = baseOffset,
            era = CardanoEra.DIJKSTRA,
            effectiveConfig = effectiveConfig,
            isSubTx = true,
        ) as KeepRaw<DijkstraSubTxBody>

    private inline fun <R> streamIntKeyMapWithRawFields(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        sliceBaseAbs: Long,
        effectiveConfig: CborDecoderConfig,
        allowSetTag258: Boolean,
        pool: ThreadLocal<RawFieldsSpanBuilder>,
        defaultIndefiniteCap: Int,
        context: String,
        decodeEntry: (isPositive: Boolean, keyUlong: ULong, keyLong: Long) -> Unit,
        finish: (rawFieldsBuilder: RawFieldsSpanBuilder, mapDepth: Int) -> R,
    ): R {
        val mapDepth = parser.nestingDepth
        val rawFieldsBuilder = acquireSpanBuilder(pool, boundedCollectionCap(parser, defaultIndefiniteCap))
        try {
            val dupPolicy = effectiveConfig.duplicateMapKeyPolicy
            var seenOtherKeys: HashSet<CborDataItem>? = null
            while (true) {
                val keyTok =
                    parser.nextTokenBlocking()
                        ?: throw CborException("Truncated $context", offset = parser.streamOffset)
                if (keyTok == CborTokenType.END_MAP) break

                if (keyTok == CborTokenType.TAG || parser.hasCurrentTag) {
                    val keyOffset = parser.currentOffset
                    val badTag = parser.tagValue
                    parser.skipChildrenBlocking()
                    parser.nextTokenBlocking()
                        ?: throw CborException("Truncated $context value", offset = parser.streamOffset)
                    throw CborException("Unexpected CBOR tag #$badTag on $context key", offset = keyOffset)
                }

                if (keyTok == CborTokenType.UNSIGNED_INTEGER || keyTok == CborTokenType.NEGATIVE_INTEGER) {
                    val isPositive = keyTok == CborTokenType.UNSIGNED_INTEGER
                    val keyUlong = parser.ulongValue
                    val fitsSigned64 = keyUlong <= Long.MAX_VALUE.toULong()
                    val keyLong: Long? =
                        if (isPositive) {
                            if (fitsSigned64) keyUlong.toLong() else null
                        } else if (fitsSigned64) {
                            parser.longValue
                        } else {
                            null
                        }

                    if (keyLong != null) {
                        val alreadySeen = rawFieldsBuilder.containsKey(keyLong)
                        if (alreadySeen && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                            throw CborException("Duplicate CBOR map key $keyLong in $context")
                        }
                        parser.nextTokenBlocking()
                            ?: throw CborException("Truncated $context value", offset = parser.streamOffset)
                        if (alreadySeen && dupPolicy == DuplicateMapKeyPolicy.KEEP_FIRST) {
                            skipAndValidateRawExtensionValue(parser, source, baseOffset, effectiveConfig)
                            continue
                        }
                        val valStartAbs = baseOffset + parser.currentOffset
                        decodeEntry(isPositive, keyUlong, keyLong)
                        val valEndAbs = baseOffset + parser.streamOffset
                        rawFieldsBuilder.put(
                            keyLong,
                            checkSliceLengthInt(valStartAbs - sliceBaseAbs),
                            checkSliceLengthInt(valEndAbs - valStartAbs),
                        )
                    } else {
                        if (dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                            val detachedKey = parser.readCurrentDetachedUnmodifiableDataItemBlocking()
                            val set = seenOtherKeys ?: HashSet<CborDataItem>(4).also { seenOtherKeys = it }
                            if (!set.add(detachedKey)) {
                                throw CborException("Duplicate CBOR map key in $context")
                            }
                        }
                        parser.nextTokenBlocking()
                            ?: throw CborException("Truncated $context value", offset = parser.streamOffset)
                        skipAndValidateRawExtensionValue(parser, source, baseOffset, effectiveConfig)
                    }
                } else {
                    if (dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                        val detachedKey = parser.readCurrentDetachedUnmodifiableDataItemBlocking()
                        CardanoLedgerValidation.validateAstLedgerTagsRecursively(detachedKey, "$context.key", allowSetTag258)
                        val set = seenOtherKeys ?: HashSet<CborDataItem>(4).also { seenOtherKeys = it }
                        if (!set.add(detachedKey)) {
                            throw CborException("Duplicate CBOR map key in $context")
                        }
                    } else {
                        skipAndValidateLedgerValue(parser, source, baseOffset, effectiveConfig, allowSetTag258, "$context.key")
                    }
                    parser.nextTokenBlocking()
                        ?: throw CborException("Truncated $context value", offset = parser.streamOffset)
                    skipAndValidateRawExtensionValue(parser, source, baseOffset, effectiveConfig)
                }
            }
            return finish(rawFieldsBuilder, mapDepth)
        } finally {
            releaseSpanBuilder(rawFieldsBuilder)
        }
    }

    private fun streamBodyMapKeepRawAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        effectiveConfig: CborDecoderConfig,
        isSubTx: Boolean,
    ): KeepRaw<Any> {
        val bodyStart = baseOffset + parser.currentOffset
        val mapLabel = if (isSubTx) "Dijkstra sub_transaction_body" else "$era transaction_body"
        val fieldPrefix = if (isSubTx) "sub_transaction_body" else "transaction_body"
        val missingPrefix = if (isSubTx) "sub_transaction_body" else "$era transaction_body"

        val tok = parser.currentToken ?: throw CborException("Missing $mapLabel")
        val tag = consumeOptionalSingleTag(parser, tok, mapLabel)
        if (tag != null) {
            throw CborException("Unexpected tag #$tag on $mapLabel")
        }
        if (parser.currentToken != CborTokenType.START_MAP) {
            throw CborException("$mapLabel must be a CBOR map, got ${parser.currentToken}")
        }

        val nonEmptyInputs = !isSubTx && era == CardanoEra.CONWAY
        val enforceNonEmptySets = era >= CardanoEra.CONWAY
        val maxHandledKey = if (isSubTx) 26uL else 27uL

        var inputs: CborSet<CardanoTxInput>? = null
        var outputs: List<CardanoTxOutput>? = null
        var hasFee = false
        var feeU64 = 0uL
        var ttl: Long? = null
        var validityStart: Long? = null
        var mint: CardanoMint? = null
        var scriptDataHash: ByteArray? = null
        var collateral: CborSet<CardanoTxInput>? = null
        var signers: CborSet<String>? = null
        var guards: CborSet<CardanoCredential>? = null
        var networkId: Int? = null
        var refInputs: CborSet<CardanoTxInput>? = null
        var proposalProcedures: List<CardanoProposalProcedure> = emptyList()
        var govThreshold: UnitInterval? = null
        var hasCurrentTreasury = false
        var currentTreasuryU64 = 0uL
        var hasTreasuryDonation = false
        var treasuryDonationU64 = 0uL
        var subTransactions: CborSet<KeepRaw<DijkstraSubTransaction>>? = null
        var reqTopLevelGuards: Map<CardanoCredential, PlutusData?>? = null
        var directDeposits: Map<String, BigInteger>? = null
        var accountIntervals: Map<String, AccountBalanceInterval>? = null
        var startingAccountIntervals: Map<String, AccountBalanceInterval>? = null

        return streamIntKeyMapWithRawFields(
            parser = parser,
            source = source,
            baseOffset = baseOffset,
            sliceBaseAbs = bodyStart,
            effectiveConfig = effectiveConfig,
            allowSetTag258 = era.allowSetTag258,
            pool = TX_BODY_SPAN_BUILDER_POOL,
            defaultIndefiniteCap = 16,
            context = mapLabel,
            decodeEntry = { isPositive, keyUlong, keyLong ->
                if (isSubTx) {
                    if (isPositive && keyUlong <= Long.MAX_VALUE.toULong() && DijkstraSubTxBody.isForbiddenTopLevelKey(keyLong)) {
                        throw CborException("Dijkstra sub_transaction_body forbids top-level key $keyLong")
                    }
                } else if (isPositive && era < CardanoEra.DIJKSTRA && keyUlong in 23uL..27uL) {
                    throw CborException("transaction_body key $keyUlong requires DIJKSTRA era, got $era")
                }

                if (isPositive && keyUlong <= maxHandledKey) {
                    when (keyUlong.toInt()) {
                        0 -> inputs = streamTxInputSetAtCurrentToken(parser, era, nonEmpty = nonEmptyInputs)
                        1 ->
                            outputs =
                                streamTxOutputsListAtCurrentToken(
                                    parser = parser,
                                    source = source,
                                    baseOffset = baseOffset,
                                    era = era,
                                    effectiveConfig = effectiveConfig,
                                )
                        2 -> {
                            feeU64 = requireUintULongAtCurrentToken(parser, "$era transaction_body.fee")
                            hasFee = true
                        }
                        3 -> ttl = requireUintAtCurrentToken(parser, "$fieldPrefix.ttl")
                        5 ->
                            CardanoLedgerValidation.streamWithdrawalsAtCurrentToken(
                                parser = parser,
                                dupPolicy = effectiveConfig.duplicateMapKeyPolicy,
                                context = "$fieldPrefix.withdrawals",
                            )
                        8 -> validityStart = requireUintAtCurrentToken(parser, "$fieldPrefix.validity_interval_start")
                        9 -> {
                            if (era < CardanoEra.MARY) {
                                throw CborException("$fieldPrefix key 9 (mint) requires MARY or later era, got $era")
                            }
                            mint = CardanoLedgerValidation.streamMintAtCurrentToken(parser, effectiveConfig.duplicateMapKeyPolicy, era)
                        }
                        11 -> scriptDataHash = readBytesAtCurrentToken(parser, "$fieldPrefix.script_data_hash", expectedSize = 32)
                        13 -> collateral = streamTxInputSetAtCurrentToken(parser, era, nonEmpty = enforceNonEmptySets)
                        14 -> {
                            val pair =
                                if (era >= CardanoEra.DIJKSTRA) {
                                    streamDijkstraGuardsAtCurrentToken(parser, era)
                                } else {
                                    streamPreDijkstraRequiredSignersAtCurrentToken(parser, era)
                                }
                            guards = pair.first
                            signers = pair.second
                        }
                        15 -> {
                            if (isSubTx) {
                                networkId = requireBoundedIntAtCurrentToken(parser, 0, 1, "sub_transaction_body.network_id")
                            } else {
                                skipAndValidateLedgerValue(parser, source, baseOffset, effectiveConfig, era.allowSetTag258, mapLabel)
                            }
                        }
                        16 -> {
                            if (era < CardanoEra.BABBAGE) {
                                throw CborException("$fieldPrefix key 16 (collateral_return) requires BABBAGE or later era, got $era")
                            }
                            streamTxOutputAtCurrentToken(parser, source, baseOffset, era, effectiveConfig)
                        }
                        18 -> refInputs = streamTxInputSetAtCurrentToken(parser, era, nonEmpty = enforceNonEmptySets)
                        19 -> {
                            if (era < CardanoEra.CONWAY) {
                                throw CborException("$fieldPrefix key 19 (voting_procedures) requires CONWAY or later era, got $era")
                            }
                            CardanoLedgerValidation.streamVotingProceduresAtCurrentToken(
                                parser = parser,
                                dupPolicy = effectiveConfig.duplicateMapKeyPolicy,
                                context = "$fieldPrefix.voting_procedures",
                            )
                        }
                        20 -> {
                            if (era < CardanoEra.CONWAY) {
                                throw CborException("$fieldPrefix key 20 (proposal_procedures) requires CONWAY or later era, got $era")
                            }
                            proposalProcedures =
                                CardanoLedgerValidation.streamProposalProceduresListAtCurrentToken(
                                    parser = parser,
                                    era = era,
                                    context = "$fieldPrefix.proposal_procedures",
                                )
                            govThreshold = proposalProcedures.firstNotNullOfOrNull { it.committeeThreshold }
                        }
                        21 -> {
                            currentTreasuryU64 = requireUintULongAtCurrentToken(parser, "$fieldPrefix.current_treasury_value")
                            hasCurrentTreasury = true
                        }
                        22 -> {
                            treasuryDonationU64 = requirePositiveCoinULongAtCurrentToken(parser, "$fieldPrefix.treasury_donation")
                            hasTreasuryDonation = true
                        }
                        23 -> {
                            subTransactions =
                                streamCborSetAtCurrentToken(parser, era, nonEmpty = true, strictSet = true) {
                                    streamDijkstraSubTransactionKeepRawAtCurrentToken(parser, source, baseOffset, effectiveConfig)
                                }
                        }
                        24 -> reqTopLevelGuards = streamRequiredTopLevelGuardsAtCurrentToken(parser, era)
                        25 -> directDeposits = streamDirectDepositsAtCurrentToken(parser)
                        26 ->
                            accountIntervals =
                                streamAccountBalanceIntervalsAtCurrentToken(
                                    parser,
                                    "$fieldPrefix.account_balance_intervals",
                                )
                        27 ->
                            startingAccountIntervals =
                                streamAccountBalanceIntervalsAtCurrentToken(
                                    parser,
                                    "transaction_body.starting_account_balance_intervals",
                                )
                        else -> skipAndValidateLedgerValue(parser, source, baseOffset, effectiveConfig, era.allowSetTag258, mapLabel)
                    }
                } else {
                    skipAndValidateRawExtensionValue(parser, source, baseOffset, effectiveConfig)
                }
            },
            finish = { rawFieldsBuilder, mapDepth ->
                val finalInputs = inputs ?: throw CborException("$missingPrefix missing required key 0 (inputs)")
                val finalOutputs = outputs ?: throw CborException("$missingPrefix missing required key 1 (outputs)")
                if (!isSubTx && !hasFee) {
                    throw CborException("$missingPrefix missing required key 2 (fee)")
                }

                val bodyEnd = baseOffset + parser.streamOffset
                val ownedBodyBytes = source.copyCheckedSlice(bodyStart, bodyEnd)
                val fieldDecodeConfig = KeepRaw.reduceNestingDepth(effectiveConfig, mapDepth)
                val rawFields = rawFieldsBuilder.build(ownedBodyBytes, fieldDecodeConfig, plutusBodyFields = era >= CardanoEra.DIJKSTRA)

                val decodedBody: Any =
                    if (isSubTx) {
                        DijkstraSubTxBody.trusted(
                            inputs = finalInputs,
                            outputs = finalOutputs,
                            ttl = ttl,
                            validityIntervalStart = validityStart,
                            scriptDataHashBytes = scriptDataHash,
                            guards = guards,
                            networkId = networkId,
                            referenceInputs = refInputs,
                            currentTreasuryValue = if (hasCurrentTreasury) ulongToBigInteger(currentTreasuryU64) else null,
                            treasuryDonation = if (hasTreasuryDonation) ulongToBigInteger(treasuryDonationU64) else null,
                            governanceThreshold = govThreshold,
                            requiredTopLevelGuards = reqTopLevelGuards,
                            directDeposits = directDeposits,
                            accountBalanceIntervals = accountIntervals,
                            rawFields = rawFields,
                            mint = mint,
                            proposalProcedures = proposalProcedures,
                        )
                    } else {
                        CardanoTxBody.trusted(
                            era = era,
                            inputs = finalInputs,
                            outputs = finalOutputs,
                            fee = ulongToBigInteger(feeU64),
                            ttl = ttl,
                            validityIntervalStart = validityStart,
                            scriptDataHash = scriptDataHash,
                            collateralInputs = collateral,
                            requiredSigners = signers,
                            referenceInputs = refInputs,
                            currentTreasuryValue = if (hasCurrentTreasury) ulongToBigInteger(currentTreasuryU64) else null,
                            treasuryDonation = if (hasTreasuryDonation) ulongToBigInteger(treasuryDonationU64) else null,
                            governanceThreshold = govThreshold,
                            guards = guards,
                            subTransactions = subTransactions,
                            requiredTopLevelGuards = reqTopLevelGuards,
                            directDeposits = directDeposits,
                            accountBalanceIntervals = accountIntervals,
                            startingAccountBalanceIntervals = startingAccountIntervals,
                            rawFields = rawFields,
                            mint = mint,
                            proposalProcedures = proposalProcedures,
                        )
                    }
                KeepRaw.trustedFromOwnedBytes(decodedBody, ownedBodyBytes)
            },
        )
    }

    private fun checkSliceLengthInt(length: Long): Int {
        if (length < 0L || length > Int.MAX_VALUE.toLong()) {
            throw CborException("KeepRaw retained slice length ($length bytes) exceeds ByteArray capacity (${Int.MAX_VALUE})")
        }
        return length.toInt()
    }

    private fun streamPreDijkstraRequiredSignersAtCurrentToken(
        parser: CborParser,
        era: CardanoEra,
    ): Pair<CborSet<CardanoCredential>, CborSet<String>> {
        var singleCred: CardanoCredential? = null
        var credList: ArrayList<CardanoCredential>? = null
        var credCount = 0
        val reqSigners =
            streamCborSetAtCurrentToken(parser, era, nonEmpty = era == CardanoEra.CONWAY, strictSet = true) {
                val hashBytes = readBytesAtCurrentToken(parser, "required_signer", expectedSize = 28)
                val cred = CardanoCredential.KeyHash(hashBytes)
                if (credCount == 0) {
                    singleCred = cred
                    credCount = 1
                } else {
                    val list =
                        credList ?: ArrayList<CardanoCredential>(4).also {
                            it.add(singleCred!!)
                            credList = it
                        }
                    if (!list.contains(cred)) {
                        list.add(cred)
                        credCount = list.size
                    }
                }
                fastHexLower(hashBytes)
            }
        val guards: CborSet<CardanoCredential> =
            when (credCount) {
                0 -> CborSet.empty(hasTag258 = true)
                1 -> CborSet.singleton(singleCred!!, hasTag258 = true)
                else -> CborSet.ofOwnedUniqueArray(credList!!.toArray(), hasTag258 = true)
            }
        return guards to reqSigners
    }

    private fun streamDijkstraGuardsAtCurrentToken(
        parser: CborParser,
        era: CardanoEra,
    ): Pair<CborSet<CardanoCredential>, CborSet<String>?> {
        val hasTag258 = openWitnessListOrSet(parser, era, isStrictSet = true)
        val initialCap = boundedCollectionCap(parser, 4)
        val firstCur =
            parser.nextTokenBlocking()
                ?: throw CborException("Truncated $era guards", offset = parser.streamOffset)
        if (firstCur == CborTokenType.END_ARRAY) {
            throw CborException("$era guards must be non-empty")
        }
        if (firstCur == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("Unexpected CBOR tag on $era guards element")
        }

        val rejectDuplicates = era.rejectDuplicateSetElements
        if (firstCur == CborTokenType.START_ARRAY) {
            val firstCred = streamCredentialAtCurrentToken(parser)
            var nextTok =
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated $era guards", offset = parser.streamOffset)
            if (nextTok == CborTokenType.END_ARRAY) {
                return CborSet.singleton(firstCred, hasTag258) to null
            }
            val creds = LinkedHashSet<CardanoCredential>(maxOf(2, initialCap))
            creds.add(firstCred)
            while (true) {
                if (nextTok == CborTokenType.TAG || parser.hasCurrentTag) {
                    throw CborException("Unexpected CBOR tag on $era guards element")
                }
                if (nextTok != CborTokenType.START_ARRAY) {
                    throw CborException("Dijkstra guards cannot mix credential tuples and raw addr_keyhash byte strings")
                }
                val cred = streamCredentialAtCurrentToken(parser)
                if (!creds.add(cred) && rejectDuplicates) {
                    throw CborException("Duplicate decoded element in $era CborSet (Tag 258): $cred")
                }
                nextTok =
                    parser.nextTokenBlocking()
                        ?: throw CborException("Truncated $era guards", offset = parser.streamOffset)
                if (nextTok == CborTokenType.END_ARRAY) break
            }
            return CborSet.create(creds, hasTag258 = hasTag258) to null
        } else {
            val firstHash = readBytesAtCurrentToken(parser, "guards.addrKeyHash", expectedSize = 28)
            val firstCred: CardanoCredential = CardanoCredential.KeyHash(firstHash)
            val firstHex = fastHexLower(firstHash)
            var nextTok =
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated $era guards", offset = parser.streamOffset)
            if (nextTok == CborTokenType.END_ARRAY) {
                return CborSet.singleton(firstCred, hasTag258) to CborSet.singleton(firstHex, hasTag258)
            }
            val creds = LinkedHashSet<CardanoCredential>(maxOf(2, initialCap))
            val keyHashes = LinkedHashSet<String>(maxOf(2, initialCap))
            creds.add(firstCred)
            keyHashes.add(firstHex)
            while (true) {
                if (nextTok == CborTokenType.TAG || parser.hasCurrentTag) {
                    throw CborException("Unexpected CBOR tag on $era guards element")
                }
                if (nextTok == CborTokenType.START_ARRAY) {
                    throw CborException("Dijkstra guards cannot mix raw addr_keyhash byte strings and credential tuples")
                }
                val hashBytes = readBytesAtCurrentToken(parser, "guards.addrKeyHash", expectedSize = 28)
                val hex = fastHexLower(hashBytes)
                if (!keyHashes.add(hex) && rejectDuplicates) {
                    throw CborException("Duplicate decoded element in $era CborSet (Tag 258): $hex")
                }
                creds.add(CardanoCredential.KeyHash(hashBytes))
                nextTok =
                    parser.nextTokenBlocking()
                        ?: throw CborException("Truncated $era guards", offset = parser.streamOffset)
                if (nextTok == CborTokenType.END_ARRAY) break
            }
            return CborSet.create(creds, hasTag258 = hasTag258) to CborSet.create(keyHashes, hasTag258 = hasTag258)
        }
    }

    private fun streamRequiredTopLevelGuardsAtCurrentToken(
        parser: CborParser,
        era: CardanoEra,
    ): Map<CardanoCredential, PlutusData?> {
        val cur = parser.currentToken ?: throw CborException("Missing required_top_level_guards")
        if (cur == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("required_top_level_guards expected untagged CBOR map, got tag")
        }
        if (cur != CborTokenType.START_MAP) {
            throw CborException("required_top_level_guards must be a CBOR map, got $cur")
        }
        val out = LinkedHashMap<CardanoCredential, PlutusData?>(boundedCollectionCap(parser, 8))
        while (true) {
            val keyTok =
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated required_top_level_guards", offset = parser.streamOffset)
            if (keyTok == CborTokenType.END_MAP) break
            val cred = streamCredentialAtCurrentToken(parser)
            if (out.containsKey(cred)) {
                throw CborException("Duplicate credential in required_top_level_guards: $cred")
            }
            val valTok =
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated required_top_level_guards value", offset = parser.streamOffset)
            out[cred] =
                if (isUntaggedNullAtCurrentToken(parser, valTok)) {
                    null
                } else {
                    PlutusData.readCurrentFromBlocking(parser, era)
                }
        }
        if (out.isEmpty()) {
            throw CborException("Dijkstra required_top_level_guards ({+ credential => plutus_data / nil}) must be non-empty")
        }
        return out
    }

    private fun streamDirectDepositsAtCurrentToken(parser: CborParser): Map<String, BigInteger> {
        val cur = parser.currentToken ?: throw CborException("Missing direct_deposits")
        if (cur == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("direct_deposits expected untagged CBOR map, got tag")
        }
        if (cur != CborTokenType.START_MAP) {
            throw CborException("direct_deposits must be a CBOR map, got $cur")
        }
        val out = LinkedHashMap<String, BigInteger>(boundedCollectionCap(parser, 8))
        while (true) {
            val keyTok =
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated direct_deposits", offset = parser.streamOffset)
            if (keyTok == CborTokenType.END_MAP) break
            val rewardAccountBytes =
                CardanoLedgerValidation.readRewardAccountAtCurrentToken(
                    parser = parser,
                    tok = keyTok,
                    context = "direct_deposits.rewardAccount",
                )
            val rewardAccountHex = fastHexLower(rewardAccountBytes)
            parser.nextTokenBlocking()
                ?: throw CborException("Truncated direct_deposits.coin", offset = parser.streamOffset)
            val coin = ulongToBigInteger(requireUintULongAtCurrentToken(parser, "direct_deposits.coin"))
            if (out.put(rewardAccountHex, coin) != null) {
                throw CborException("Duplicate reward_account in direct_deposits: $rewardAccountHex")
            }
        }
        if (out.isEmpty()) {
            throw CborException("Dijkstra direct_deposits ({+ reward_account => coin}) must be non-empty")
        }
        return out
    }

    private fun streamAccountBalanceIntervalsAtCurrentToken(
        parser: CborParser,
        context: String,
    ): Map<String, AccountBalanceInterval> {
        val cur = parser.currentToken ?: throw CborException("Missing $context")
        if (cur == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("$context expected untagged CBOR map, got tag")
        }
        if (cur != CborTokenType.START_MAP) {
            throw CborException("$context must be a CBOR map, got $cur")
        }
        val out = LinkedHashMap<String, AccountBalanceInterval>(boundedCollectionCap(parser, 8))
        while (true) {
            val keyTok =
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated $context", offset = parser.streamOffset)
            if (keyTok == CborTokenType.END_MAP) break
            val rewardAccountBytes =
                CardanoLedgerValidation.readRewardAccountAtCurrentToken(
                    parser = parser,
                    tok = keyTok,
                    context = "$context.rewardAccount",
                )
            val rewardAccountHex = fastHexLower(rewardAccountBytes)
            val valTok =
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated $context.interval", offset = parser.streamOffset)
            val interval = streamAccountBalanceIntervalAtCurrentToken(parser, valTok)
            if (out.put(rewardAccountHex, interval) != null) {
                throw CborException("Duplicate reward_account in $context: $rewardAccountHex")
            }
        }
        if (out.isEmpty()) {
            throw CborException("Dijkstra $context ({+ reward_account => account_balance_interval}) must be non-empty")
        }
        return out
    }

    private fun streamAccountBalanceIntervalAtCurrentToken(
        parser: CborParser,
        tok: CborTokenType,
    ): AccountBalanceInterval {
        if (tok == CborTokenType.UNSIGNED_INTEGER && !parser.hasCurrentTag) {
            return AccountBalanceInterval.Exact(ulongToBigInteger(parser.ulongValue))
        }
        if (tok == CborTokenType.NEGATIVE_INTEGER && !parser.hasCurrentTag) {
            throw CborException("AccountBalanceInterval.exact expected untagged unsigned 64-bit integer, got $tok")
        }
        requireUntaggedFixedArrayStart(parser, tok, 2, "AccountBalanceInterval")
        val lowTok = parser.nextTokenBlocking() ?: throw CborException("Truncated AccountBalanceInterval.lower")
        val lower =
            if (isUntaggedNullAtCurrentToken(parser, lowTok)) {
                null
            } else {
                ulongToBigInteger(requireUintULongAtCurrentToken(parser, "AccountBalanceInterval.lower"))
            }
        val upTok = parser.nextTokenBlocking() ?: throw CborException("Truncated AccountBalanceInterval.upper")
        val upper =
            if (isUntaggedNullAtCurrentToken(parser, upTok)) {
                null
            } else {
                ulongToBigInteger(requireUintULongAtCurrentToken(parser, "AccountBalanceInterval.upper"))
            }
        requireArrayEnd(parser, "AccountBalanceInterval", 2)
        return when {
            lower != null && upper != null -> AccountBalanceInterval.BothBounds(lower, upper)
            lower != null -> AccountBalanceInterval.LowerBound(lower)
            upper != null -> AccountBalanceInterval.UpperBound(upper)
            else -> throw CborException("AccountBalanceInterval bounds cannot both be nil")
        }
    }

    private fun streamDijkstraSubTransactionKeepRawAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        effectiveConfig: CborDecoderConfig,
    ): KeepRaw<DijkstraSubTransaction> {
        val subStart = baseOffset + parser.currentOffset
        val curTok = parser.currentToken ?: throw CborException("Missing DijkstraSubTransaction")
        requireUntaggedFixedArrayStart(parser, curTok, 3, "DijkstraSubTransaction")

        parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraSubTransaction.body")
        val bodyKeepRaw = streamDijkstraSubTxBodyKeepRawAtCurrentToken(parser, source, baseOffset, effectiveConfig)

        parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraSubTransaction.witnessSet")
        val wits = streamWitnessSetAtCurrentToken(parser, source, baseOffset, CardanoEra.DIJKSTRA, effectiveConfig)

        val auxTok = parser.nextTokenBlocking() ?: throw CborException("Truncated DijkstraSubTransaction.auxiliaryData")
        val aux = streamNullableAuxiliaryDataKeepRawAtCurrentToken(parser, auxTok, source, baseOffset, CardanoEra.DIJKSTRA, effectiveConfig)
        requireArrayEnd(parser, "DijkstraSubTransaction", 3)
        val subEnd = baseOffset + parser.streamOffset
        return KeepRaw.trustedFromOwnedBytes(DijkstraSubTransaction(bodyKeepRaw, wits, aux), source.copyCheckedSlice(subStart, subEnd))
    }

    private fun streamTxInputSetAtCurrentToken(
        parser: CborParser,
        era: CardanoEra,
        nonEmpty: Boolean,
    ): CborSet<CardanoTxInput> =
        streamCborSetAtCurrentToken(parser, era, nonEmpty, strictSet = true) {
            streamTxInputAtCurrentToken(parser)
        }

    private fun streamTxOutputsListAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        effectiveConfig: CborDecoderConfig,
    ): List<CardanoTxOutput> {
        val cur = parser.currentToken ?: throw CborException("Missing $era transaction_body.outputs")
        if (cur == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("$era transaction_body.outputs expected untagged CBOR array, got tag")
        }
        if (cur != CborTokenType.START_ARRAY) {
            throw CborException("$era transaction_body.outputs expected CBOR array, got $cur")
        }
        if (!parser.isCurrentIndefinite) {
            val len = parser.currentLength
            if (len == 0L) {
                val endTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $era transaction_body.outputs")
                if (endTok != CborTokenType.END_ARRAY) {
                    throw CborException("Expected END_ARRAY for empty outputs, got $endTok")
                }
                return emptyList()
            }
            if (len == 1L) {
                val only = streamNextTxOutput(parser, source, baseOffset, era, effectiveConfig)
                val endTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $era transaction_body.outputs")
                if (endTok != CborTokenType.END_ARRAY) {
                    throw CborException("Expected END_ARRAY for single-element outputs, got $endTok")
                }
                return java.util.List.of(only)
            }
            if (len == 2L) {
                val first = streamNextTxOutput(parser, source, baseOffset, era, effectiveConfig)
                val second = streamNextTxOutput(parser, source, baseOffset, era, effectiveConfig)
                val endTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $era transaction_body.outputs")
                if (endTok != CborTokenType.END_ARRAY) {
                    throw CborException("Expected END_ARRAY for two-element outputs, got $endTok")
                }
                return java.util.List.of(first, second)
            }
            if (len in 3L..16L) {
                val n = len.toInt()
                val arr = arrayOfNulls<CardanoTxOutput>(n)
                for (i in 0 until n) {
                    arr[i] = streamNextTxOutput(parser, source, baseOffset, era, effectiveConfig)
                }
                val endTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $era transaction_body.outputs")
                if (endTok != CborTokenType.END_ARRAY) {
                    throw CborException("Expected END_ARRAY for outputs, got $endTok")
                }
                @Suppress("UNCHECKED_CAST")
                return java.util.List.of(*(arr as Array<CardanoTxOutput>))
            }
        }
        val cap = boundedCollectionCap(parser, 8)
        var list: ArrayList<CardanoTxOutput>? = null
        while (true) {
            val elemTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $era transaction_body.outputs")
            if (elemTok == CborTokenType.END_ARRAY) break
            val target = list ?: ArrayList<CardanoTxOutput>(maxOf(1, cap)).also { list = it }
            target.add(
                streamTxOutputAtCurrentToken(parser, source, baseOffset, era, effectiveConfig),
            )
        }
        return list ?: emptyList()
    }

    private fun streamNextTxOutput(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        effectiveConfig: CborDecoderConfig,
    ): CardanoTxOutput {
        parser.nextTokenBlocking() ?: throw CborException("Truncated $era transaction_body.outputs")
        return streamTxOutputAtCurrentToken(parser, source, baseOffset, era, effectiveConfig)
    }

    private fun streamTxOutputAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        effectiveConfig: CborDecoderConfig,
    ): CardanoTxOutput {
        val outStart = baseOffset + parser.currentOffset
        val cur = parser.currentToken ?: throw CborException("Missing CardanoTxOutput")
        if (cur == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("CardanoTxOutput expected untagged CBOR array or map, got tag")
        }
        return when (cur) {
            CborTokenType.START_ARRAY -> {
                if (!parser.isCurrentIndefinite && (parser.currentLength < 2L || parser.currentLength > 3L)) {
                    throw CborException("Legacy TxOutput array expects 2 or 3 elements, got ${parser.currentLength}")
                }
                parser.nextTokenBlocking() ?: throw CborException("Truncated TxOutput.address")
                val addr = readBytesAtCurrentToken(parser, "TxOutput.address")
                CardanoLedgerValidation.validateCardanoAddress(addr, "TxOutput.address")
                parser.nextTokenBlocking() ?: throw CborException("Truncated TxOutput.amount")
                val (coin, multiAsset, typedMultiAsset) = streamTxOutAmountAtCurrentToken(parser, era, effectiveConfig)
                val thirdOrEnd = parser.nextTokenBlocking() ?: throw CborException("Truncated Legacy TxOutput")
                val datum: DatumOption? =
                    if (thirdOrEnd == CborTokenType.END_ARRAY) {
                        null
                    } else {
                        if (era < CardanoEra.ALONZO) {
                            throw CborException("Legacy 3-element TxOutput with datum_hash requires ALONZO or later era, got $era")
                        }
                        val hash = readBytesAtCurrentToken(parser, "TxOutput.datumHash", expectedSize = 32)
                        val endTok = parser.nextTokenBlocking()
                        if (endTok != CborTokenType.END_ARRAY) {
                            throw CborException("Legacy TxOutput array expects 2 or 3 elements, got >3")
                        }
                        DatumOption.Hash.trusted(hash)
                    }
                CardanoTxOutput.trusted(addr, coin, datum, null, multiAsset, emptyMap(), typedMultiAsset)
            }
            CborTokenType.START_MAP -> {
                if (era < CardanoEra.BABBAGE) {
                    throw CborException("Post-Alonzo map TxOutput requires BABBAGE or later era, got $era")
                }
                var address: ByteArray? = null
                var hasAmount = false
                var lovelace: BigInteger = BigInteger.ZERO
                var multiAsset: CborMap? = null
                var typedMultiAsset: CardanoMultiAsset? = null
                var datumOption: DatumOption? = null
                var scriptRef: KeepRaw<CborDataItem>? = null

                streamIntKeyMapWithRawFields(
                    parser = parser,
                    source = source,
                    baseOffset = baseOffset,
                    sliceBaseAbs = outStart,
                    effectiveConfig = effectiveConfig,
                    allowSetTag258 = era.allowSetTag258,
                    pool = TX_OUT_SPAN_BUILDER_POOL,
                    defaultIndefiniteCap = 4,
                    context = "Post-Alonzo TxOutput",
                    decodeEntry = { isPos, keyUlong, _ ->
                        when {
                            isPos && keyUlong == 0uL -> {
                                val addr = readBytesAtCurrentToken(parser, "TxOutput.address")
                                CardanoLedgerValidation.validateCardanoAddress(addr, "TxOutput.address")
                                address = addr
                            }
                            isPos && keyUlong == 1uL -> {
                                val (c, ma, typedMa) = streamTxOutAmountAtCurrentToken(parser, era, effectiveConfig)
                                lovelace = c
                                multiAsset = ma
                                typedMultiAsset = typedMa
                                hasAmount = true
                            }
                            isPos && keyUlong == 2uL -> {
                                datumOption = streamDatumOptionAtCurrentToken(parser, era, effectiveConfig)
                            }
                            isPos && keyUlong == 3uL -> {
                                scriptRef = streamEmbeddedTag24DataItemAtCurrentToken(parser, era, effectiveConfig)
                            }
                            else ->
                                skipAndValidateRawExtensionValue(
                                    parser,
                                    source,
                                    baseOffset,
                                    effectiveConfig,
                                )
                        }
                    },
                    finish = { rawFieldsBuilder, mapDepth ->
                        val finalAddr = address ?: throw CborException("Post-Alonzo TxOutput missing key 0 (address)")
                        if (!hasAmount) {
                            throw CborException("Post-Alonzo TxOutput missing key 1 (amount)")
                        }
                        val outEnd = baseOffset + parser.streamOffset
                        val rawFields =
                            if (rawFieldsBuilder.size == 0) {
                                emptyMap()
                            } else {
                                val ownedOutBytes = source.copyCheckedSlice(outStart, outEnd)
                                val fieldDecodeConfig = KeepRaw.reduceNestingDepth(effectiveConfig, mapDepth)
                                rawFieldsBuilder.build(ownedOutBytes, fieldDecodeConfig, plutusBodyFields = false)
                            }
                        CardanoTxOutput.trusted(
                            address = finalAddr,
                            lovelace = lovelace,
                            datumOption = datumOption,
                            scriptRef = scriptRef,
                            multiAsset = multiAsset,
                            rawFields = rawFields,
                            typedMultiAsset = typedMultiAsset,
                        )
                    },
                )
            }
            else -> throw CborException("Expected array or map for CardanoTxOutput, got $cur")
        }
    }

    private fun streamTxOutAmountAtCurrentToken(
        parser: CborParser,
        era: CardanoEra,
        effectiveConfig: CborDecoderConfig,
    ): Triple<BigInteger, CborMap?, CardanoMultiAsset?> {
        val cur = parser.currentToken ?: throw CborException("Missing TxOutput.amount")
        if (cur == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("TxOutput.amount expected untagged integer or [coin, multiasset] array, got tag")
        }
        if (cur == CborTokenType.UNSIGNED_INTEGER) {
            return Triple(ulongToBigInteger(requireUintULongAtCurrentToken(parser, "TxOutput.lovelace")), null, null)
        }
        if (cur == CborTokenType.NEGATIVE_INTEGER) {
            throw CborException("TxOutput.lovelace expected untagged unsigned 64-bit integer, got $cur")
        }
        if (cur == CborTokenType.START_ARRAY) {
            if (era < CardanoEra.MARY) {
                throw CborException("Multi-asset TxOutput requires MARY or later era, got $era")
            }
            if (!parser.isCurrentIndefinite && parser.currentLength != 2L) {
                throw CborException("Multi-asset value expects [coin, multiasset], got ${parser.currentLength}")
            }
            parser.nextTokenBlocking() ?: throw CborException("Truncated Multi-asset value[0]")
            val coin = ulongToBigInteger(requireUintULongAtCurrentToken(parser, "TxOutput.lovelace"))
            parser.nextTokenBlocking() ?: throw CborException("Truncated Multi-asset value[1]")
            val maItem = parser.readCurrentDetachedUnmodifiableDataItemBlocking()
            val rawMap = requireMap(maItem, "Multi-asset value[1]")
            val dupPolicy = effectiveConfig.duplicateMapKeyPolicy
            val (compatMap, typedMultiAsset) = CardanoLedgerValidation.decodeMultiAssetFromItem(rawMap, dupPolicy, era)
            requireArrayEnd(parser, "Multi-asset value", 2)
            return Triple(coin, compatMap, typedMultiAsset)
        }
        throw CborException("Invalid TxOutput value token: $cur")
    }

    private fun streamDatumOptionAtCurrentToken(
        parser: CborParser,
        era: CardanoEra,
        effectiveConfig: CborDecoderConfig,
    ): DatumOption {
        val tok = parser.currentToken ?: throw CborException("Missing DatumOption")
        requireUntaggedFixedArrayStart(parser, tok, 2, "DatumOption")
        parser.nextTokenBlocking() ?: throw CborException("Truncated DatumOption.kind")
        val kind = requireBoundedIntAtCurrentToken(parser, 0, 1, "DatumOption.kind")
        val datum =
            when (kind) {
                0 -> {
                    parser.nextTokenBlocking() ?: throw CborException("Truncated DatumOption.hash")
                    DatumOption.Hash.trusted(readBytesAtCurrentToken(parser, "DatumOption.hash", expectedSize = 32))
                }
                else -> {
                    val tagTok = parser.nextTokenBlocking() ?: throw CborException("Truncated DatumOption.inline")
                    if (tagTok != CborTokenType.TAG || parser.tagValue != TAG24_ULONG) {
                        throw CborException("Expected CBOR Tag 24 (#6.24) embedded CBOR byte string, got $tagTok")
                    }
                    val maxMsgBytes = effectiveConfig.streamConstraints.maxDocumentBytes
                    val innerDepth = parser.nestingDepth + 1
                    val innerBytes = readTag24PayloadBytesAtCurrentTag(parser, era, maxMsgBytes)
                    val innerConfig = KeepRaw.reduceNestingDepth(effectiveConfig, innerDepth)
                    val plutus = PlutusData.decodeOwnedSlice(innerBytes, 0, innerBytes.size, innerConfig, era, maxMsgBytes)
                    DatumOption.Inline(KeepRaw.trustedFromOwnedBytes(plutus, innerBytes))
                }
            }
        requireArrayEnd(parser, "DatumOption", 2)
        return datum
    }

    private fun streamEmbeddedTag24DataItemAtCurrentToken(
        parser: CborParser,
        era: CardanoEra,
        effectiveConfig: CborDecoderConfig,
    ): KeepRaw<CborDataItem> {
        val tok = parser.currentToken ?: throw CborException("Missing Tag 24 item")
        if (tok != CborTokenType.TAG || parser.tagValue != TAG24_ULONG) {
            throw CborException("Expected CBOR Tag 24 (#6.24) embedded CBOR byte string, got $tok")
        }
        val maxMsgBytes = effectiveConfig.streamConstraints.maxDocumentBytes
        val innerDepth = parser.nestingDepth + 1
        val innerBytes = readTag24PayloadBytesAtCurrentTag(parser, era, maxMsgBytes)
        val innerConfig = KeepRaw.reduceNestingDepth(effectiveConfig, innerDepth)
        val innerItem = Cbor.decodeFull(innerBytes, innerConfig)
        return KeepRaw.trustedFromOwnedBytes(innerItem, innerBytes)
    }

    private const val RAW_FIELDS_INDEX_THRESHOLD: Int = 16
    private const val MAX_POOLED_SPAN_BUILDER_CAP: Int = 1024

    private val TX_BODY_SPAN_BUILDER_POOL = ThreadLocal.withInitial { RawFieldsSpanBuilder(16) }
    private val TX_OUT_SPAN_BUILDER_POOL = ThreadLocal.withInitial { RawFieldsSpanBuilder(8) }

    private fun mixIntKey(key: Int): Int {
        val x = key xor (key ushr 16)
        return x * -0x7a143595
    }

    private fun mixLongKey(key: Long): Int {
        val folded = (key xor (key ushr 32)).toInt()
        val x = folded xor (folded ushr 16)
        return x * -0x7a143595
    }

    private fun buildIntKeyIndex(
        triples: IntArray,
        count: Int,
    ): IntArray {
        val tableSize = Integer.highestOneBit(count * 2 - 1) shl 1
        val mask = tableSize - 1
        val table = IntArray(tableSize)
        var pos = 0
        for (i in 0 until count) {
            val key = triples[pos]
            pos += 3
            var slot = mixIntKey(key) and mask
            while (table[slot] != 0) {
                slot = (slot + 1) and mask
            }
            table[slot] = i + 1
        }
        return table
    }

    private fun buildLongKeyIndex(
        keys: LongArray,
        count: Int,
    ): IntArray {
        val tableSize = Integer.highestOneBit(count * 2 - 1) shl 1
        val mask = tableSize - 1
        val table = IntArray(tableSize)
        for (i in 0 until count) {
            var slot = mixLongKey(keys[i]) and mask
            while (table[slot] != 0) {
                slot = (slot + 1) and mask
            }
            table[slot] = i + 1
        }
        return table
    }

    private fun acquireSpanBuilder(
        pool: ThreadLocal<RawFieldsSpanBuilder>,
        initialCap: Int,
    ): RawFieldsSpanBuilder {
        val candidate = pool.get()
        if (!candidate.inUse) {
            candidate.inUse = true
            candidate.reset()
            return candidate
        }
        return RawFieldsSpanBuilder(initialCap).also { it.inUse = true }
    }

    private fun releaseSpanBuilder(builder: RawFieldsSpanBuilder) {
        builder.reset()
        builder.inUse = false
    }

    private class RawFieldsSpanBuilder(initialCap: Int) {
        var inUse: Boolean = false
        private var keys = LongArray(maxOf(4, initialCap))
        private var spans = LongArray(maxOf(4, initialCap))
        private var allIntKeys: Boolean = true
        private var indexTable: IntArray? = null
        private var usedSlots: IntArray? = null
        private var usedSlotCount: Int = 0
        private var indexActive: Boolean = false
        var size: Int = 0
            private set

        fun reset() {
            if (keys.size > MAX_POOLED_SPAN_BUILDER_CAP) {
                keys = LongArray(RAW_FIELDS_INDEX_THRESHOLD)
                spans = LongArray(RAW_FIELDS_INDEX_THRESHOLD)
                indexTable = null
                usedSlots = null
                usedSlotCount = 0
                indexActive = false
            } else if (usedSlotCount > 0) {
                val table = indexTable!!
                val used = usedSlots!!
                for (i in 0 until usedSlotCount) {
                    table[used[i]] = 0
                }
                usedSlotCount = 0
                indexActive = false
            } else {
                indexActive = false
            }
            size = 0
            allIntKeys = true
        }

        fun containsKey(key: Long): Boolean = indexOf(key) >= 0

        private fun indexOf(key: Long): Int {
            if (indexActive) {
                val table = indexTable!!
                val mask = table.size - 1
                var slot = mixLongKey(key) and mask
                while (true) {
                    val entryPlusOne = table[slot]
                    if (entryPlusOne == 0) return -1
                    val idx = entryPlusOne - 1
                    if (keys[idx] == key) return idx
                    slot = (slot + 1) and mask
                }
            }
            for (i in 0 until size) {
                if (keys[i] == key) return i
            }
            return -1
        }

        private fun insertIntoIndex(
            table: IntArray,
            key: Long,
            entryIdx: Int,
        ) {
            val mask = table.size - 1
            var slot = mixLongKey(key) and mask
            while (table[slot] != 0) {
                slot = (slot + 1) and mask
            }
            table[slot] = entryIdx + 1
            var used = usedSlots
            if (used == null) {
                used = IntArray(maxOf(32, table.size ushr 1))
                usedSlots = used
            } else if (usedSlotCount == used.size) {
                used = used.copyOf(used.size * 2)
                usedSlots = used
            }
            used[usedSlotCount++] = slot
        }

        private fun activateIndex() {
            val neededCap = Integer.highestOneBit(size * 2 - 1) shl 1
            val existing = indexTable
            val table =
                if (existing != null && existing.size >= neededCap) {
                    existing
                } else {
                    IntArray(neededCap).also { indexTable = it }
                }
            usedSlotCount = 0
            indexActive = true
            for (i in 0 until size) {
                insertIntoIndex(table, keys[i], i)
            }
        }

        private fun rehashIndex(newTableCap: Int) {
            val table = IntArray(newTableCap)
            indexTable = table
            val existingUsed = usedSlots
            if (existingUsed == null || existingUsed.size < newTableCap ushr 1) {
                usedSlots = IntArray(newTableCap ushr 1)
            }
            usedSlotCount = 0
            for (i in 0 until size) {
                insertIntoIndex(table, keys[i], i)
            }
        }

        fun put(
            key: Long,
            relOffset: Int,
            length: Int,
        ) {
            val packed = (relOffset.toLong() shl 32) or (length.toLong() and 0xffffffffL)
            val existing = indexOf(key)
            if (existing >= 0) {
                spans[existing] = packed
                return
            }
            if (key < Int.MIN_VALUE.toLong() || key > Int.MAX_VALUE.toLong()) {
                allIntKeys = false
            }
            val newIdx = size
            if (newIdx == keys.size) {
                val newCap = keys.size * 2
                keys = keys.copyOf(newCap)
                spans = spans.copyOf(newCap)
            }
            keys[newIdx] = key
            spans[newIdx] = packed
            size = newIdx + 1
            if (!indexActive) {
                if (size > RAW_FIELDS_INDEX_THRESHOLD) {
                    activateIndex()
                }
            } else {
                val table = indexTable!!
                if (size * 2 > table.size) {
                    rehashIndex(table.size * 2)
                } else {
                    insertIntoIndex(table, key, newIdx)
                }
            }
        }

        fun build(
            ownedBytes: ByteArray,
            decodeConfig: CborDecoderConfig,
            plutusBodyFields: Boolean = false,
        ): Map<Long, CborDataItem> {
            val count = size
            if (count == 0) return emptyMap()
            if (allIntKeys) {
                val packedTriples = IntArray(count * 3)
                var pos = 0
                for (i in 0 until count) {
                    val span = spans[i]
                    packedTriples[pos++] = keys[i].toInt()
                    packedTriples[pos++] = (span ushr 32).toInt()
                    packedTriples[pos++] = span.toInt()
                }
                val keyIndex = if (count > RAW_FIELDS_INDEX_THRESHOLD) buildIntKeyIndex(packedTriples, count) else null
                return CompactIntLazyRawFieldsMap(ownedBytes, packedTriples, keyIndex, decodeConfig, plutusBodyFields)
            }
            val trimmedKeys = keys.copyOf(count)
            val trimmedSpans = spans.copyOf(count)
            val keyIndex = if (count > RAW_FIELDS_INDEX_THRESHOLD) buildLongKeyIndex(trimmedKeys, count) else null
            return LazyDetachedRawFieldsMap(ownedBytes, trimmedKeys, trimmedSpans, keyIndex, decodeConfig, plutusBodyFields)
        }
    }

    /**
     * Shared unmodifiable lazy `Map<Long, CborDataItem>` base class that synchronizes per-slot decoding,
     * releases [backingBytes] once all entries materialize, and streams `hashCode` and symmetric `Map`
     * `equals` directly over raw slices without materializing [decodedValues].
     */
    private abstract class AbstractLazyRawFieldsMap(
        @Volatile private var backingBytes: ByteArray?,
        private val decodeConfig: CborDecoderConfig,
        protected val plutusBodyFields: Boolean = false,
    ) : AbstractMap<Long, CborDataItem>() {
        @Volatile
        private var decodedValues: Array<CborDataItem?>? = null
        private var materializedCount: Int = 0
        private var cachedEntrySet: MutableSet<MutableMap.MutableEntry<Long, CborDataItem>>? = null
        private var cachedHashCode: Int = 0

        @Volatile
        private var hashCached: Boolean = false

        final override fun isEmpty(): Boolean = size == 0

        final override fun containsKey(key: Long): Boolean = indexOfKey(key) >= 0

        final override fun get(key: Long): CborDataItem? {
            val idx = indexOfKey(key)
            return if (idx >= 0) valueAt(idx) else null
        }

        protected val mapDecodeConfig: CborDecoderConfig
            get() = decodeConfig

        protected fun backingBytesOrNull(): ByteArray? = backingBytes

        internal fun hasMaterializedValues(): Boolean = decodedValues != null

        protected open fun fastRawEqualsSameType(other: AbstractLazyRawFieldsMap): Boolean? = null

        protected abstract fun indexOfKey(key: Long): Int

        protected abstract fun keyAt(index: Int): Long

        protected abstract fun packedSpanAt(index: Int): Long

        private fun configForIndex(index: Int): CborDecoderConfig {
            if (plutusBodyFields) {
                val k = keyAt(index)
                if (k == 23L || k == 24L) {
                    return CardanoConfigCache.toPlutusTokenConfig(decodeConfig)
                }
            }
            return decodeConfig
        }

        private fun valueAt(index: Int): CborDataItem {
            val fast = decodedValues
            if (fast != null) {
                val existing = fast[index]
                if (existing != null) return existing
            }
            return synchronized(this) {
                val total = size
                var arr = decodedValues
                if (arr == null) {
                    arr = arrayOfNulls(total)
                    decodedValues = arr
                }
                val cached = arr[index]
                if (cached != null) {
                    cached
                } else {
                    val src = backingBytes ?: error("${javaClass.simpleName} backingBytes unexpectedly cleared")
                    val span = packedSpanAt(index)
                    val relOffset = (span ushr 32).toInt()
                    val sliceLen = span.toInt()
                    val ownedFieldBytes = src.copyOfRange(relOffset, relOffset + sliceLen)
                    val decoded = Cbor.decodeFull(ownedFieldBytes, configForIndex(index))
                    arr[index] = decoded
                    materializedCount++
                    if (materializedCount == total) {
                        backingBytes = null
                    }
                    decoded
                }
            }
        }

        private fun entryValueHashCode(index: Int): Int {
            val fast = decodedValues
            if (fast != null) {
                val existing = fast[index]
                if (existing != null) return existing.hashCode()
            }
            val src = backingBytes
            if (src != null) {
                val span = packedSpanAt(index)
                return hashRawCborSlice(src, (span ushr 32).toInt(), span.toInt(), configForIndex(index))
            }
            return (decodedValues?.get(index) ?: valueAt(index)).hashCode()
        }

        private fun entryValueEqualsLazy(
            index: Int,
            other: AbstractLazyRawFieldsMap,
            otherIndex: Int,
        ): Boolean {
            val itemA = decodedValues?.get(index)
            val itemB = other.decodedValues?.get(otherIndex)
            if (itemA != null && itemB != null) {
                return itemA == itemB
            }
            val cfgA = configForIndex(index)
            val cfgB = other.configForIndex(otherIndex)
            if (itemA != null) {
                val srcB = other.backingBytes
                if (srcB != null) {
                    val spanB = other.packedSpanAt(otherIndex)
                    return rawSliceEqualsDataItem(srcB, (spanB ushr 32).toInt(), spanB.toInt(), cfgB, itemA)
                }
                return itemA == (other.decodedValues?.get(otherIndex) ?: other.valueAt(otherIndex))
            }
            if (itemB != null) {
                val srcA = backingBytes
                if (srcA != null) {
                    val spanA = packedSpanAt(index)
                    return rawSliceEqualsDataItem(srcA, (spanA ushr 32).toInt(), spanA.toInt(), cfgA, itemB)
                }
                return (decodedValues?.get(index) ?: valueAt(index)) == itemB
            }
            val srcA = backingBytes
            val srcB = other.backingBytes
            if (srcA != null && srcB != null) {
                val spanA = packedSpanAt(index)
                val offA = (spanA ushr 32).toInt()
                val lenA = spanA.toInt()
                val spanB = other.packedSpanAt(otherIndex)
                val offB = (spanB ushr 32).toInt()
                val lenB = spanB.toInt()
                if (lenA == lenB &&
                    cfgA.duplicateMapKeyPolicy == cfgB.duplicateMapKeyPolicy &&
                    Arrays.equals(srcA, offA, offA + lenA, srcB, offB, offB + lenB)
                ) {
                    return true
                }
                return rawSlicesSemanticallyEqual(srcA, offA, lenA, cfgA, srcB, offB, lenB, cfgB)
            }
            if (srcA == null && srcB == null) {
                val matA = decodedValues?.get(index) ?: valueAt(index)
                val matB = other.decodedValues?.get(otherIndex) ?: valueAt(otherIndex)
                return matA == matB
            }
            if (srcA == null) {
                val matA = decodedValues?.get(index) ?: valueAt(index)
                val spanB = other.packedSpanAt(otherIndex)
                return rawSliceEqualsDataItem(srcB!!, (spanB ushr 32).toInt(), spanB.toInt(), cfgB, matA)
            }
            val matB = other.decodedValues?.get(otherIndex) ?: valueAt(otherIndex)
            val spanA = packedSpanAt(index)
            return rawSliceEqualsDataItem(srcA, (spanA ushr 32).toInt(), spanA.toInt(), cfgA, matB)
        }

        private fun entryValueEqualsItem(
            index: Int,
            target: CborDataItem,
        ): Boolean {
            val itemA = decodedValues?.get(index)
            if (itemA != null) return itemA == target
            val srcA = backingBytes
            if (srcA != null) {
                val spanA = packedSpanAt(index)
                return rawSliceEqualsDataItem(srcA, (spanA ushr 32).toInt(), spanA.toInt(), configForIndex(index), target)
            }
            return (decodedValues?.get(index) ?: valueAt(index)) == target
        }

        final override fun hashCode(): Int {
            if (hashCached) return cachedHashCode
            val total = size
            var sum = 0
            for (i in 0 until total) {
                sum += keyAt(i).hashCode() xor entryValueHashCode(i)
            }
            cachedHashCode = sum
            hashCached = true
            return sum
        }

        final override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Map<*, *>) return false
            val total = size
            if (other.size != total) return false
            if (total == 0) return true
            if (other is AbstractLazyRawFieldsMap) {
                if (hashCached && other.hashCached && cachedHashCode != other.cachedHashCode) {
                    return false
                }
                val fastRaw = fastRawEqualsSameType(other)
                if (fastRaw != null) return fastRaw
                for (i in 0 until total) {
                    val otherIdx = other.indexOfKey(keyAt(i))
                    if (otherIdx < 0) return false
                    if (!entryValueEqualsLazy(i, other, otherIdx)) return false
                }
                return true
            }
            for (i in 0 until total) {
                val k = keyAt(i)
                val otherVal =
                    try {
                        other[k]
                    } catch (_: ClassCastException) {
                        return false
                    } catch (_: NullPointerException) {
                        return false
                    }
                if (otherVal !is CborDataItem) return false
                if (!entryValueEqualsItem(i, otherVal)) return false
            }
            return true
        }

        final override val entries: MutableSet<MutableMap.MutableEntry<Long, CborDataItem>>
            get() {
                val existing = cachedEntrySet
                if (existing != null) return existing
                val total = size
                val created =
                    object : AbstractSet<MutableMap.MutableEntry<Long, CborDataItem>>() {
                        override val size: Int
                            get() = total

                        override fun iterator(): MutableIterator<MutableMap.MutableEntry<Long, CborDataItem>> =
                            object : MutableIterator<MutableMap.MutableEntry<Long, CborDataItem>> {
                                private var cursor = 0

                                override fun hasNext(): Boolean = cursor < total

                                override fun next(): MutableMap.MutableEntry<Long, CborDataItem> {
                                    if (cursor >= total) throw NoSuchElementException()
                                    val i = cursor++
                                    @Suppress("UNCHECKED_CAST")
                                    return SimpleImmutableEntry(keyAt(i), valueAt(i)) as MutableMap.MutableEntry<Long, CborDataItem>
                                }

                                override fun remove(): Nothing = throw UnsupportedOperationException("rawFields map is unmodifiable")
                            }
                    }
                cachedEntrySet = created
                return created
            }
    }

    /**
     * Compact unmodifiable `Map<Long, CborDataItem>` packing `[intKey, relOffset, sliceLen]` into a single
     * `IntArray` with an optional open-addressed `IntArray` key index above `16` entries.
     */
    private class CompactIntLazyRawFieldsMap(
        ownedBytes: ByteArray,
        private val triples: IntArray,
        private val keyIndex: IntArray?,
        decodeConfig: CborDecoderConfig,
        plutusBodyFields: Boolean = false,
    ) : AbstractLazyRawFieldsMap(ownedBytes, decodeConfig, plutusBodyFields) {
        override val size: Int
            get() = triples.size / 3

        override fun indexOfKey(key: Long): Int {
            if (key < Int.MIN_VALUE.toLong() || key > Int.MAX_VALUE.toLong()) return -1
            val target = key.toInt()
            val table = keyIndex
            if (table != null) {
                val mask = table.size - 1
                var slot = mixIntKey(target) and mask
                while (true) {
                    val entryPlusOne = table[slot]
                    if (entryPlusOne == 0) return -1
                    val idx = entryPlusOne - 1
                    if (triples[idx * 3] == target) return idx
                    slot = (slot + 1) and mask
                }
            }
            var pos = 0
            var idx = 0
            while (pos < triples.size) {
                if (triples[pos] == target) return idx
                pos += 3
                idx++
            }
            return -1
        }

        override fun keyAt(index: Int): Long = triples[index * 3].toLong()

        override fun packedSpanAt(index: Int): Long {
            val base = index * 3
            return (triples[base + 1].toLong() shl 32) or (triples[base + 2].toLong() and 0xffffffffL)
        }

        override fun fastRawEqualsSameType(other: AbstractLazyRawFieldsMap): Boolean? {
            if (other !is CompactIntLazyRawFieldsMap) return null
            if (hasMaterializedValues() || other.hasMaterializedValues()) return null
            if (plutusBodyFields != other.plutusBodyFields) return null
            if (mapDecodeConfig.duplicateMapKeyPolicy != other.mapDecodeConfig.duplicateMapKeyPolicy) return null
            val srcA = backingBytesOrNull() ?: return null
            val srcB = other.backingBytesOrNull() ?: return null
            if (srcA === srcB && Arrays.equals(triples, other.triples)) {
                return true
            }
            val otherTriples = other.triples
            var base = 0
            while (base < triples.size) {
                if (triples[base] != otherTriples[base]) return null
                val len = triples[base + 2]
                if (len != otherTriples[base + 2]) return null
                val offA = triples[base + 1]
                val offB = otherTriples[base + 1]
                if (!Arrays.equals(srcA, offA, offA + len, srcB, offB, offB + len)) {
                    return null
                }
                base += 3
            }
            return true
        }
    }

    /**
     * Unmodifiable `Map<Long, CborDataItem>` fallback for 64-bit map keys outside `Int` range.
     */
    private class LazyDetachedRawFieldsMap(
        ownedBytes: ByteArray,
        private val fieldKeys: LongArray,
        private val spans: LongArray,
        private val keyIndex: IntArray?,
        decodeConfig: CborDecoderConfig,
        plutusBodyFields: Boolean = false,
    ) : AbstractLazyRawFieldsMap(ownedBytes, decodeConfig, plutusBodyFields) {
        override val size: Int
            get() = fieldKeys.size

        override fun indexOfKey(key: Long): Int {
            val table = keyIndex
            if (table != null) {
                val mask = table.size - 1
                var slot = mixLongKey(key) and mask
                while (true) {
                    val entryPlusOne = table[slot]
                    if (entryPlusOne == 0) return -1
                    val idx = entryPlusOne - 1
                    if (fieldKeys[idx] == key) return idx
                    slot = (slot + 1) and mask
                }
            }
            for (i in fieldKeys.indices) {
                if (fieldKeys[i] == key) return i
            }
            return -1
        }

        override fun keyAt(index: Int): Long = fieldKeys[index]

        override fun packedSpanAt(index: Int): Long = spans[index]

        override fun fastRawEqualsSameType(other: AbstractLazyRawFieldsMap): Boolean? {
            if (other !is LazyDetachedRawFieldsMap) return null
            if (hasMaterializedValues() || other.hasMaterializedValues()) return null
            if (plutusBodyFields != other.plutusBodyFields) return null
            if (mapDecodeConfig.duplicateMapKeyPolicy != other.mapDecodeConfig.duplicateMapKeyPolicy) return null
            val srcA = backingBytesOrNull() ?: return null
            val srcB = other.backingBytesOrNull() ?: return null
            if (!Arrays.equals(fieldKeys, other.fieldKeys)) return null
            if (srcA === srcB && Arrays.equals(spans, other.spans)) {
                return true
            }
            val otherSpans = other.spans
            for (i in spans.indices) {
                val spanA = spans[i]
                val spanB = otherSpans[i]
                val lenA = spanA.toInt()
                if (lenA != spanB.toInt()) return null
                val offA = (spanA ushr 32).toInt()
                val offB = (spanB ushr 32).toInt()
                if (!Arrays.equals(srcA, offA, offA + lenA, srcB, offB, offB + lenA)) {
                    return null
                }
            }
            return true
        }
    }

    @JvmSynthetic
    internal fun isRawFieldsUnmaterialized(map: Map<Long, CborDataItem>): Boolean {
        val lazyMap = map as? AbstractLazyRawFieldsMap ?: return false
        return !lazyMap.hasMaterializedValues()
    }

    // =========================================================================
    // Iterative Zero-AST Raw CBOR Slice Hashing & Symmetric Equality
    // =========================================================================

    private const val MAX_POOLED_RAW_SLICE_STACK: Int = 4096

    private fun packAbsSpan(
        absOffset: Int,
        length: Int,
    ): Long = (absOffset.toLong() shl 32) or (length.toLong() and 0xffffffffL)

    private class MapBucketTable(initialEntriesCap: Int) {
        var bucketHeads: IntArray
        var nextInBucket: IntArray

        init {
            val tableCap = Integer.highestOneBit((initialEntriesCap * 2 - 1).coerceAtLeast(32)) shl 1
            bucketHeads = IntArray(tableCap) { -1 }
            nextInBucket = IntArray(maxOf(32, initialEntriesCap))
        }

        fun rebuildFrom(
            entryHashes: IntArray,
            start: Int,
            endExclusive: Int,
        ) {
            val count = endExclusive - start
            val neededBuckets = Integer.highestOneBit((count * 2 - 1).coerceAtLeast(32)) shl 1
            if (bucketHeads.size < neededBuckets) {
                bucketHeads = IntArray(neededBuckets) { -1 }
            } else {
                Arrays.fill(bucketHeads, -1)
            }
            if (nextInBucket.size < count) {
                nextInBucket = IntArray(maxOf(count, nextInBucket.size * 2))
            }
            val mask = bucketHeads.size - 1
            for (absIdx in start until endExclusive) {
                val rel = absIdx - start
                val b = mixIntKey(entryHashes[absIdx]) and mask
                nextInBucket[rel] = bucketHeads[b]
                bucketHeads[b] = rel
            }
        }

        fun insertRel(
            entryHashes: IntArray,
            start: Int,
            newAbsIdx: Int,
        ) {
            val rel = newAbsIdx - start
            val newCount = rel + 1
            if (newCount * 2 > bucketHeads.size) {
                rebuildFrom(entryHashes, start, newAbsIdx + 1)
                return
            }
            if (rel == nextInBucket.size) {
                nextInBucket = nextInBucket.copyOf(nextInBucket.size * 2)
            }
            val b = mixIntKey(entryHashes[newAbsIdx]) and (bucketHeads.size - 1)
            nextInBucket[rel] = bucketHeads[b]
            bucketHeads[b] = rel
        }
    }

    private class RawSliceSemanticsScratch {
        var inUse: Boolean = false
        val payloadBuf = ByteArray(256)
        val secondaryBuf = ByteArray(256)
        var tagStack = LongArray(16)
        var secondaryTagStack = LongArray(16)

        var frameKind = IntArray(32)
        var frameHeaderHash = IntArray(32)
        var frameResult = IntArray(32)
        var frameKeyHash = IntArray(32)
        var frameKeyStartAbs = IntArray(32)
        var frameKeySpan = LongArray(32)
        var frameMapEntryStart = IntArray(32)
        var frameBucketIdx = IntArray(32)

        var entryKeyHashes = IntArray(32)
        var entryValHashes = IntArray(32)
        var entryKeySpans = LongArray(32)
        var mapEntriesSize: Int = 0

        private var bucketPool = arrayOfNulls<MapBucketTable>(8)
        private var bucketPoolUsed: Int = 0

        fun pushTag(
            idx: Int,
            rawTagBits: Long,
        ) {
            if (idx == tagStack.size) {
                tagStack = tagStack.copyOf(tagStack.size * 2)
            }
            tagStack[idx] = rawTagBits
        }

        fun pushSecondaryTag(
            idx: Int,
            rawTagBits: Long,
        ) {
            if (idx == secondaryTagStack.size) {
                secondaryTagStack = secondaryTagStack.copyOf(secondaryTagStack.size * 2)
            }
            secondaryTagStack[idx] = rawTagBits
        }

        fun pushHashFrame(
            depth: Int,
            kind: Int,
            headerHash: Int,
            initialResult: Int,
        ): Int {
            if (depth == frameKind.size) {
                val newCap = frameKind.size * 2
                frameKind = frameKind.copyOf(newCap)
                frameHeaderHash = frameHeaderHash.copyOf(newCap)
                frameResult = frameResult.copyOf(newCap)
                frameKeyHash = frameKeyHash.copyOf(newCap)
                frameKeyStartAbs = frameKeyStartAbs.copyOf(newCap)
                frameKeySpan = frameKeySpan.copyOf(newCap)
                frameMapEntryStart = frameMapEntryStart.copyOf(newCap)
                frameBucketIdx = frameBucketIdx.copyOf(newCap)
            }
            frameKind[depth] = kind
            frameHeaderHash[depth] = headerHash
            frameResult[depth] = initialResult
            frameMapEntryStart[depth] = mapEntriesSize
            frameBucketIdx[depth] = -1
            return depth + 1
        }

        fun popMapFrameEntries(depth: Int) {
            mapEntriesSize = frameMapEntryStart[depth]
            if (frameBucketIdx[depth] >= 0) {
                bucketPoolUsed = frameBucketIdx[depth]
                frameBucketIdx[depth] = -1
            }
        }

        fun findMatchingMapKey(
            depth: Int,
            keyHash: Int,
            packedKeySpan: Long,
            bytes: ByteArray,
            config: CborDecoderConfig,
        ): Int {
            val start = frameMapEntryStart[depth]
            val end = mapEntriesSize
            if (start == end) return -1
            val keyOff = (packedKeySpan ushr 32).toInt()
            val keyLen = packedKeySpan.toInt()
            val bIdx = frameBucketIdx[depth]
            if (bIdx >= 0) {
                val table = bucketPool[bIdx]!!
                var rel = table.bucketHeads[mixIntKey(keyHash) and (table.bucketHeads.size - 1)]
                while (rel >= 0) {
                    val absIdx = start + rel
                    if (entryKeyHashes[absIdx] == keyHash) {
                        val prevSpan = entryKeySpans[absIdx]
                        val prevOff = (prevSpan ushr 32).toInt()
                        val prevLen = prevSpan.toInt()
                        if (rawSlicesSemanticallyEqual(bytes, prevOff, prevLen, config, bytes, keyOff, keyLen, config)) {
                            return absIdx
                        }
                    }
                    rel = table.nextInBucket[rel]
                }
                return -1
            }
            for (absIdx in start until end) {
                if (entryKeyHashes[absIdx] == keyHash) {
                    val prevSpan = entryKeySpans[absIdx]
                    val prevOff = (prevSpan ushr 32).toInt()
                    val prevLen = prevSpan.toInt()
                    if (rawSlicesSemanticallyEqual(bytes, prevOff, prevLen, config, bytes, keyOff, keyLen, config)) {
                        return absIdx
                    }
                }
            }
            return -1
        }

        fun appendMapEntry(
            depth: Int,
            keyHash: Int,
            valHash: Int,
            packedKeySpan: Long,
        ) {
            val newAbsIdx = mapEntriesSize
            if (newAbsIdx == entryKeyHashes.size) {
                val newCap = entryKeyHashes.size * 2
                entryKeyHashes = entryKeyHashes.copyOf(newCap)
                entryValHashes = entryValHashes.copyOf(newCap)
                entryKeySpans = entryKeySpans.copyOf(newCap)
            }
            entryKeyHashes[newAbsIdx] = keyHash
            entryValHashes[newAbsIdx] = valHash
            entryKeySpans[newAbsIdx] = packedKeySpan
            mapEntriesSize = newAbsIdx + 1

            val start = frameMapEntryStart[depth]
            val count = mapEntriesSize - start
            val bIdx = frameBucketIdx[depth]
            if (bIdx >= 0) {
                bucketPool[bIdx]!!.insertRel(entryKeyHashes, start, newAbsIdx)
            } else if (count > RAW_FIELDS_INDEX_THRESHOLD) {
                val slot = bucketPoolUsed++
                if (slot == bucketPool.size) {
                    bucketPool = bucketPool.copyOf(bucketPool.size * 2)
                }
                val table = bucketPool[slot] ?: MapBucketTable(count).also { bucketPool[slot] = it }
                table.rebuildFrom(entryKeyHashes, start, mapEntriesSize)
                frameBucketIdx[depth] = slot
            }
        }

        fun release() {
            mapEntriesSize = 0
            bucketPoolUsed = 0
            if (frameKind.size > MAX_POOLED_RAW_SLICE_STACK) {
                frameKind = IntArray(32)
                frameHeaderHash = IntArray(32)
                frameResult = IntArray(32)
                frameKeyHash = IntArray(32)
                frameKeyStartAbs = IntArray(32)
                frameKeySpan = LongArray(32)
                frameMapEntryStart = IntArray(32)
                frameBucketIdx = IntArray(32)
            }
            if (entryKeyHashes.size > MAX_POOLED_RAW_SLICE_STACK) {
                entryKeyHashes = IntArray(32)
                entryValHashes = IntArray(32)
                entryKeySpans = LongArray(32)
            }
            if (tagStack.size > MAX_POOLED_RAW_SLICE_STACK) {
                tagStack = LongArray(16)
            }
            if (secondaryTagStack.size > MAX_POOLED_RAW_SLICE_STACK) {
                secondaryTagStack = LongArray(16)
            }
            inUse = false
        }
    }

    private val RAW_SLICE_SCRATCH_POOL = ThreadLocal.withInitial { RawSliceSemanticsScratch() }

    private fun acquireRawSliceScratch(): RawSliceSemanticsScratch {
        val candidate = RAW_SLICE_SCRATCH_POOL.get()
        if (!candidate.inUse) {
            candidate.inUse = true
            return candidate
        }
        return RawSliceSemanticsScratch().also { it.inUse = true }
    }

    private fun computeHeaderHash(
        majorTypeValue: Int,
        tagStack: LongArray,
        tagCount: Int,
    ): Int {
        var result = majorTypeValue
        for (i in tagCount - 1 downTo 0) {
            val bits = tagStack[i]
            result = 31 * result + (bits xor (bits ushr 32)).toInt()
        }
        return result
    }

    private fun hashByteStringPayload(
        parser: CborParser,
        tok: CborTokenType,
        seed: Int,
        buf: ByteArray,
    ): Int {
        var result = seed
        if (tok == CborTokenType.BYTE_STRING) {
            while (true) {
                val n = parser.readPayloadBytesBlocking(buf, 0, buf.size)
                if (n < 0) break
                for (i in 0 until n) {
                    result = 31 * result + buf[i].toInt()
                }
            }
            return result
        }
        while (true) {
            val chunkTok = parser.nextTokenBlocking() ?: throw CborException("Truncated indefinite byte string in rawFields")
            if (chunkTok == CborTokenType.END_INDEFINITE_BYTE_STRING) break
            if (chunkTok != CborTokenType.BYTE_STRING) {
                throw CborException("Invalid chunk token $chunkTok in indefinite byte string")
            }
            while (true) {
                val n = parser.readPayloadBytesBlocking(buf, 0, buf.size)
                if (n < 0) break
                for (i in 0 until n) {
                    result = 31 * result + buf[i].toInt()
                }
            }
        }
        return result
    }

    private fun hashUtf8PayloadAsUtf16(
        parser: CborParser,
        tok: CborTokenType,
        buf: ByteArray,
    ): Int {
        var strHash = 0
        var cp = 0
        var rem = 0

        fun feedChunk() {
            while (true) {
                val n = parser.readPayloadBytesBlocking(buf, 0, buf.size)
                if (n < 0) break
                for (i in 0 until n) {
                    val b = buf[i].toInt() and 0xff
                    if (rem == 0) {
                        when {
                            b < 0x80 -> strHash = 31 * strHash + b
                            (b and 0xe0) == 0xc0 -> {
                                cp = b and 0x1f
                                rem = 1
                            }
                            (b and 0xf0) == 0xe0 -> {
                                cp = b and 0x0f
                                rem = 2
                            }
                            else -> {
                                cp = b and 0x07
                                rem = 3
                            }
                        }
                    } else {
                        cp = (cp shl 6) or (b and 0x3f)
                        if (--rem == 0) {
                            if (cp < 0x10000) {
                                strHash = 31 * strHash + cp
                            } else {
                                val u = cp - 0x10000
                                strHash = 31 * (31 * strHash + (0xd800 + (u ushr 10))) + (0xdc00 + (u and 0x3ff))
                            }
                        }
                    }
                }
            }
        }

        if (tok == CborTokenType.TEXT_STRING) {
            feedChunk()
            return strHash
        }
        while (true) {
            val chunkTok = parser.nextTokenBlocking() ?: throw CborException("Truncated indefinite text string in rawFields")
            if (chunkTok == CborTokenType.END_INDEFINITE_TEXT_STRING) break
            if (chunkTok != CborTokenType.TEXT_STRING) {
                throw CborException("Invalid chunk token $chunkTok in indefinite text string")
            }
            feedChunk()
        }
        return strHash
    }

    private fun hashRawCborSlice(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        config: CborDecoderConfig,
    ): Int {
        val scratch = acquireRawSliceScratch()
        try {
            return CardanoParserPool.withBorrowedParser(bytes, offset, length, config) { parser ->
                val firstTok = parser.nextTokenBlocking() ?: throw CborException("Empty CBOR slice in rawFields")
                hashItemAtCurrentToken(parser, firstTok, bytes, offset, config, scratch)
            }
        } finally {
            scratch.release()
        }
    }

    private fun hashItemAtCurrentToken(
        parser: CborParser,
        initialTok: CborTokenType,
        bytes: ByteArray,
        sliceBaseOffset: Int,
        config: CborDecoderConfig,
        scratch: RawSliceSemanticsScratch,
    ): Int {
        val dedupMode =
            when (config.duplicateMapKeyPolicy) {
                DuplicateMapKeyPolicy.KEEP_FIRST -> 1
                DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> 2
                DuplicateMapKeyPolicy.REJECT, DuplicateMapKeyPolicy.KEEP_ALL -> 0
            }

        var stackDepth = 0
        var pendingTok: CborTokenType? = initialTok

        mainLoop@ while (true) {
            var tok =
                if (pendingTok != null) {
                    val t = pendingTok
                    pendingTok = null
                    t
                } else {
                    parser.nextTokenBlocking() ?: throw CborException("Truncated CBOR container in rawFields")
                }

            val completedHash: Int
            if (tok == CborTokenType.END_ARRAY || tok == CborTokenType.END_MAP) {
                val top = --stackDepth
                completedHash = 31 * scratch.frameHeaderHash[top] + scratch.frameResult[top]
                if (scratch.frameKind[top] != 0 && dedupMode != 0) {
                    scratch.popMapFrameEntries(top)
                }
            } else {
                val itemStartAbs = sliceBaseOffset + parser.currentOffset.toInt()
                if (stackDepth > 0 && scratch.frameKind[stackDepth - 1] == 1) {
                    scratch.frameKeyStartAbs[stackDepth - 1] = itemStartAbs
                }
                var tagCount = 0
                while (tok == CborTokenType.TAG) {
                    scratch.pushTag(tagCount++, parser.ulongValue.toLong())
                    tok = parser.nextTokenBlocking() ?: throw CborException("Truncated tagged CBOR item in rawFields")
                }
                when (tok) {
                    CborTokenType.START_ARRAY -> {
                        val hdr = computeHeaderHash(4, scratch.tagStack, tagCount)
                        stackDepth = scratch.pushHashFrame(stackDepth, 0, hdr, 1)
                        continue@mainLoop
                    }
                    CborTokenType.START_MAP -> {
                        val hdr = computeHeaderHash(5, scratch.tagStack, tagCount)
                        stackDepth = scratch.pushHashFrame(stackDepth, 1, hdr, 0)
                        continue@mainLoop
                    }
                    CborTokenType.UNSIGNED_INTEGER -> {
                        completedHash = 31 * computeHeaderHash(0, scratch.tagStack, tagCount) + parser.ulongValue.hashCode()
                    }
                    CborTokenType.NEGATIVE_INTEGER -> {
                        completedHash = 31 * computeHeaderHash(1, scratch.tagStack, tagCount) + parser.ulongValue.hashCode()
                    }
                    CborTokenType.BYTE_STRING, CborTokenType.START_INDEFINITE_BYTE_STRING -> {
                        val hdr = computeHeaderHash(2, scratch.tagStack, tagCount)
                        completedHash = hashByteStringPayload(parser, tok, hdr, scratch.payloadBuf)
                    }
                    CborTokenType.TEXT_STRING, CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                        val hdr = computeHeaderHash(3, scratch.tagStack, tagCount)
                        completedHash = 31 * hdr + hashUtf8PayloadAsUtf16(parser, tok, scratch.payloadBuf)
                    }
                    CborTokenType.SIMPLE_VALUE -> {
                        completedHash = 31 * computeHeaderHash(7, scratch.tagStack, tagCount) + parser.ulongValue.toByte().toInt()
                    }
                    CborTokenType.FLOAT -> {
                        val v = parser.floatValue
                        val eqBits = if (v == 0.0) 0L else v.toRawBits()
                        completedHash = 31 * computeHeaderHash(7, scratch.tagStack, tagCount) + eqBits.hashCode()
                    }
                    else -> throw CborException("Unexpected CBOR token $tok in rawFields")
                }
            }

            if (stackDepth == 0) return completedHash
            val parent = stackDepth - 1
            when (scratch.frameKind[parent]) {
                0 -> scratch.frameResult[parent] = 31 * scratch.frameResult[parent] + completedHash
                1 -> {
                    val keyStartAbs = scratch.frameKeyStartAbs[parent]
                    val keyEndAbs = sliceBaseOffset + parser.streamOffset.toInt()
                    val packedKeySpan = packAbsSpan(keyStartAbs, keyEndAbs - keyStartAbs)
                    if (dedupMode == 1) {
                        val dupIdx = scratch.findMatchingMapKey(parent, completedHash, packedKeySpan, bytes, config)
                        if (dupIdx >= 0) {
                            parser.nextTokenBlocking() ?: throw CborException("Truncated CBOR map value in rawFields")
                            parser.skipChildrenBlocking()
                            continue@mainLoop
                        }
                        scratch.appendMapEntry(parent, completedHash, 0, packedKeySpan)
                    }
                    scratch.frameKeyHash[parent] = completedHash
                    scratch.frameKeySpan[parent] = packedKeySpan
                    scratch.frameKind[parent] = 2
                }
                else -> {
                    val kHash = scratch.frameKeyHash[parent]
                    if (dedupMode == 2) {
                        val kSpan = scratch.frameKeySpan[parent]
                        val existingIdx = scratch.findMatchingMapKey(parent, kHash, kSpan, bytes, config)
                        if (existingIdx >= 0) {
                            val prevValHash = scratch.entryValHashes[existingIdx]
                            scratch.frameResult[parent] -= (kHash xor prevValHash)
                            scratch.entryValHashes[existingIdx] = completedHash
                            scratch.frameResult[parent] += (kHash xor completedHash)
                        } else {
                            scratch.appendMapEntry(parent, kHash, completedHash, kSpan)
                            scratch.frameResult[parent] += (kHash xor completedHash)
                        }
                    } else {
                        scratch.frameResult[parent] += (kHash xor completedHash)
                    }
                    scratch.frameKind[parent] = 1
                }
            }
        }
    }

    private class ScannedMapEntries(
        val size: Int,
        val keyHashes: IntArray,
        val keySpans: LongArray,
        val valSpans: LongArray,
    )

    private fun scanMapEntriesOnParser(
        parser: CborParser,
        bytes: ByteArray,
        sliceBaseOffset: Int,
        config: CborDecoderConfig,
        scratch: RawSliceSemanticsScratch,
    ): ScannedMapEntries {
        val dupPolicy = config.duplicateMapKeyPolicy
        val initCap = maxOf(4, boundedCollectionCap(parser, 8))
        var keyHashes = IntArray(initCap)
        var keySpans = LongArray(initCap)
        var valSpans = LongArray(initCap)
        var count = 0
        var bucketTable: MapBucketTable? = null

        fun findDupIndex(
            kHash: Int,
            kOff: Int,
            kLen: Int,
        ): Int {
            val bt = bucketTable
            if (bt != null) {
                var idx = bt.bucketHeads[mixIntKey(kHash) and (bt.bucketHeads.size - 1)]
                while (idx >= 0) {
                    if (keyHashes[idx] == kHash) {
                        val prev = keySpans[idx]
                        if (rawSlicesSemanticallyEqual(bytes, (prev ushr 32).toInt(), prev.toInt(), config, bytes, kOff, kLen, config)) {
                            return idx
                        }
                    }
                    idx = bt.nextInBucket[idx]
                }
                return -1
            }
            for (i in 0 until count) {
                if (keyHashes[i] == kHash) {
                    val prev = keySpans[i]
                    if (rawSlicesSemanticallyEqual(bytes, (prev ushr 32).toInt(), prev.toInt(), config, bytes, kOff, kLen, config)) {
                        return i
                    }
                }
            }
            return -1
        }

        while (true) {
            val keyTok = parser.nextTokenBlocking() ?: throw CborException("Truncated CBOR map in rawFields")
            if (keyTok == CborTokenType.END_MAP) break
            val keyStartAbs = sliceBaseOffset + parser.currentOffset.toInt()
            val keyHash = hashItemAtCurrentToken(parser, keyTok, bytes, sliceBaseOffset, config, scratch)
            val keyEndAbs = sliceBaseOffset + parser.streamOffset.toInt()
            val keyLen = keyEndAbs - keyStartAbs

            parser.nextTokenBlocking() ?: throw CborException("Truncated CBOR map value in rawFields")
            val valStartAbs = sliceBaseOffset + parser.currentOffset.toInt()
            parser.skipChildrenBlocking()
            val valEndAbs = sliceBaseOffset + parser.streamOffset.toInt()
            val packedVal = packAbsSpan(valStartAbs, valEndAbs - valStartAbs)

            when (dupPolicy) {
                DuplicateMapKeyPolicy.KEEP_FIRST -> {
                    if (findDupIndex(keyHash, keyStartAbs, keyLen) >= 0) continue
                }
                DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> {
                    val existing = findDupIndex(keyHash, keyStartAbs, keyLen)
                    if (existing >= 0) {
                        valSpans[existing] = packedVal
                        continue
                    }
                }
                DuplicateMapKeyPolicy.REJECT, DuplicateMapKeyPolicy.KEEP_ALL -> {}
            }

            if (count == keyHashes.size) {
                val newCap = keyHashes.size * 2
                keyHashes = keyHashes.copyOf(newCap)
                keySpans = keySpans.copyOf(newCap)
                valSpans = valSpans.copyOf(newCap)
            }
            val newIdx = count++
            keyHashes[newIdx] = keyHash
            keySpans[newIdx] = packAbsSpan(keyStartAbs, keyLen)
            valSpans[newIdx] = packedVal

            if (dupPolicy == DuplicateMapKeyPolicy.KEEP_FIRST || dupPolicy == DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST) {
                val bt = bucketTable
                if (bt != null) {
                    bt.insertRel(keyHashes, 0, newIdx)
                } else if (count > RAW_FIELDS_INDEX_THRESHOLD) {
                    bucketTable = MapBucketTable(count).also { it.rebuildFrom(keyHashes, 0, count) }
                }
            }
        }
        return ScannedMapEntries(count, keyHashes, keySpans, valSpans)
    }

    private fun drainRemainingArraySpans(
        parser: CborParser,
        sliceBaseOffset: Int,
    ): LongArray {
        var spans = LongArray(8)
        var count = 0
        while (true) {
            val tok = parser.nextTokenBlocking() ?: throw CborException("Truncated CBOR array in rawFields")
            if (tok == CborTokenType.END_ARRAY) break
            val elemStart = sliceBaseOffset + parser.currentOffset.toInt()
            parser.skipChildrenBlocking()
            val elemEnd = sliceBaseOffset + parser.streamOffset.toInt()
            if (count == spans.size) {
                spans = spans.copyOf(spans.size * 2)
            }
            spans[count++] = packAbsSpan(elemStart, elemEnd - elemStart)
        }
        return if (count == spans.size) spans else spans.copyOf(count)
    }

    private sealed class SliceEqFrame {
        var equal: Boolean = true
            protected set
        var leftSpan: Long = 0L
            protected set
        var rightSpan: Long = 0L
            protected set

        abstract fun advance(previous: Boolean): Boolean
    }

    private class SliceSeqEqFrame(
        private val spansA: LongArray,
        private val spansB: LongArray,
    ) : SliceEqFrame() {
        private var index: Int = 0

        override fun advance(previous: Boolean): Boolean {
            if (!previous) {
                equal = false
                return false
            }
            if (index >= spansA.size) return false
            leftSpan = spansA[index]
            rightSpan = spansB[index]
            index++
            return true
        }
    }

    private class SliceMapEqFrame(
        private val mapA: ScannedMapEntries,
        private val mapB: ScannedMapEntries,
    ) : SliceEqFrame() {
        private val bucketMask: Int
        private val bucketHeads: IntArray
        private val nextInBucket: IntArray
        private val usedB = BooleanArray(mapB.size)
        private var pairIndexA: Int = 0
        private var candidateIndexB: Int = -1
        private var keyHash: Int = 0
        private var phase: Int = 0

        init {
            val n = mapB.size
            val bucketCount = Integer.highestOneBit((n * 2 - 1).coerceAtLeast(4))
            val mask = bucketCount - 1
            bucketMask = mask
            val heads = IntArray(bucketCount) { -1 }
            val next = IntArray(n)
            for (j in n - 1 downTo 0) {
                val b = mixIntKey(mapB.keyHashes[j]) and mask
                next[j] = heads[b]
                heads[b] = j
            }
            bucketHeads = heads
            nextInBucket = next
        }

        override fun advance(previous: Boolean): Boolean {
            if (!equal) return false
            if (phase == 1 && previous) {
                leftSpan = mapA.valSpans[pairIndexA]
                rightSpan = mapB.valSpans[candidateIndexB]
                phase = 2
                return true
            }
            if (phase == 2) {
                if (previous) {
                    usedB[candidateIndexB] = true
                    pairIndexA++
                    phase = 0
                } else {
                    candidateIndexB = nextInBucket[candidateIndexB]
                    phase = 1
                }
            } else if (phase == 1) {
                candidateIndexB = nextInBucket[candidateIndexB]
            }

            if (phase == 0) {
                if (pairIndexA >= mapA.size) return false
                keyHash = mapA.keyHashes[pairIndexA]
                candidateIndexB = bucketHeads[mixIntKey(keyHash) and bucketMask]
            }
            while (candidateIndexB >= 0) {
                if (!usedB[candidateIndexB] && mapB.keyHashes[candidateIndexB] == keyHash) {
                    leftSpan = mapA.keySpans[pairIndexA]
                    rightSpan = mapB.keySpans[candidateIndexB]
                    phase = 1
                    return true
                }
                candidateIndexB = nextInBucket[candidateIndexB]
            }
            equal = false
            return false
        }
    }

    private fun streamPayloadsEqual(
        parserA: CborParser,
        tokA: CborTokenType,
        parserB: CborParser,
        tokB: CborTokenType,
        isText: Boolean,
        bufA: ByteArray,
        bufB: ByteArray,
    ): Boolean {
        val indefStart = if (isText) CborTokenType.START_INDEFINITE_TEXT_STRING else CborTokenType.START_INDEFINITE_BYTE_STRING
        val indefEnd = if (isText) CborTokenType.END_INDEFINITE_TEXT_STRING else CborTokenType.END_INDEFINITE_BYTE_STRING
        val chunkType = if (isText) CborTokenType.TEXT_STRING else CborTokenType.BYTE_STRING

        if (tokA == chunkType && tokB == chunkType && parserA.currentLength != parserB.currentLength) {
            return false
        }

        val inIndefA = tokA == indefStart
        val inIndefB = tokB == indefStart
        var activeChunkA = !inIndefA
        var activeChunkB = !inIndefB
        var posA = 0
        var limA = 0
        var posB = 0
        var limB = 0

        fun fillA(): Boolean {
            while (true) {
                if (activeChunkA) {
                    val n = parserA.readPayloadBytesBlocking(bufA, 0, bufA.size)
                    if (n > 0) {
                        posA = 0
                        limA = n
                        return true
                    }
                    if (n < 0) {
                        activeChunkA = false
                    }
                }
                if (!inIndefA) return false
                val next = parserA.nextTokenBlocking() ?: throw CborException("Truncated indefinite string in rawFields")
                if (next == indefEnd) return false
                if (next != chunkType) throw CborException("Invalid chunk token $next in indefinite string")
                activeChunkA = true
            }
        }

        fun fillB(): Boolean {
            while (true) {
                if (activeChunkB) {
                    val n = parserB.readPayloadBytesBlocking(bufB, 0, bufB.size)
                    if (n > 0) {
                        posB = 0
                        limB = n
                        return true
                    }
                    if (n < 0) {
                        activeChunkB = false
                    }
                }
                if (!inIndefB) return false
                val next = parserB.nextTokenBlocking() ?: throw CborException("Truncated indefinite string in rawFields")
                if (next == indefEnd) return false
                if (next != chunkType) throw CborException("Invalid chunk token $next in indefinite string")
                activeChunkB = true
            }
        }

        while (true) {
            if (posA == limA && !fillA()) {
                return posB == limB && !fillB()
            }
            if (posB == limB && !fillB()) {
                return false
            }
            val step = minOf(limA - posA, limB - posB)
            if (!Arrays.equals(bufA, posA, posA + step, bufB, posB, posB + step)) {
                return false
            }
            posA += step
            posB += step
        }
    }

    private fun rawSlicesSemanticallyEqual(
        bytesA: ByteArray,
        offA: Int,
        lenA: Int,
        cfgA: CborDecoderConfig,
        bytesB: ByteArray,
        offB: Int,
        lenB: Int,
        cfgB: CborDecoderConfig,
    ): Boolean {
        val sameDupPolicy = cfgA.duplicateMapKeyPolicy == cfgB.duplicateMapKeyPolicy
        if (sameDupPolicy && lenA == lenB && Arrays.equals(bytesA, offA, offA + lenA, bytesB, offB, offB + lenB)) {
            return true
        }

        val scratch = acquireRawSliceScratch()
        try {
            var stack: ArrayDeque<SliceEqFrame>? = null
            var curOffA = offA
            var curLenA = lenA
            var curOffB = offB
            var curLenB = lenB

            while (true) {
                var delegatedToStack = false
                var equal =
                    if (sameDupPolicy &&
                        curLenA == curLenB &&
                        Arrays.equals(bytesA, curOffA, curOffA + curLenA, bytesB, curOffB, curOffB + curLenB)
                    ) {
                        true
                    } else {
                        CardanoParserPool.withBorrowedParser(bytesA, curOffA, curLenA, cfgA) { pA ->
                            CardanoParserPool.withBorrowedParser(bytesB, curOffB, curLenB, cfgB) { pB ->
                                var localKinds = IntArray(16)
                                var openDepth = 0

                                lockstep@ while (true) {
                                    var tokA = pA.nextTokenBlocking() ?: return@withBorrowedParser false
                                    var tokB = pB.nextTokenBlocking() ?: return@withBorrowedParser false

                                    if (tokA == CborTokenType.END_ARRAY || tokB == CborTokenType.END_ARRAY) {
                                        if (tokA != CborTokenType.END_ARRAY || tokB != CborTokenType.END_ARRAY) {
                                            return@withBorrowedParser false
                                        }
                                        openDepth--
                                    } else {
                                        var tagCountA = 0
                                        while (tokA == CborTokenType.TAG) {
                                            scratch.pushTag(tagCountA++, pA.ulongValue.toLong())
                                            tokA = pA.nextTokenBlocking() ?: return@withBorrowedParser false
                                        }
                                        var tagCountB = 0
                                        while (tokB == CborTokenType.TAG) {
                                            scratch.pushSecondaryTag(tagCountB++, pB.ulongValue.toLong())
                                            tokB = pB.nextTokenBlocking() ?: return@withBorrowedParser false
                                        }
                                        if (tagCountA != tagCountB ||
                                            !Arrays.equals(scratch.tagStack, 0, tagCountA, scratch.secondaryTagStack, 0, tagCountB)
                                        ) {
                                            return@withBorrowedParser false
                                        }

                                        when (tokA) {
                                            CborTokenType.UNSIGNED_INTEGER -> {
                                                if (tokB != CborTokenType.UNSIGNED_INTEGER || pA.ulongValue != pB.ulongValue) {
                                                    return@withBorrowedParser false
                                                }
                                            }
                                            CborTokenType.NEGATIVE_INTEGER -> {
                                                if (tokB != CborTokenType.NEGATIVE_INTEGER || pA.ulongValue != pB.ulongValue) {
                                                    return@withBorrowedParser false
                                                }
                                            }
                                            CborTokenType.SIMPLE_VALUE -> {
                                                if (tokB != CborTokenType.SIMPLE_VALUE ||
                                                    (pA.ulongValue and 0xffuL) != (pB.ulongValue and 0xffuL)
                                                ) {
                                                    return@withBorrowedParser false
                                                }
                                            }
                                            CborTokenType.FLOAT -> {
                                                if (tokB != CborTokenType.FLOAT) return@withBorrowedParser false
                                                val va = pA.floatValue
                                                val vb = pB.floatValue
                                                val eqA = if (va == 0.0) 0L else va.toRawBits()
                                                val eqB = if (vb == 0.0) 0L else vb.toRawBits()
                                                if (eqA != eqB) return@withBorrowedParser false
                                            }
                                            CborTokenType.BYTE_STRING, CborTokenType.START_INDEFINITE_BYTE_STRING -> {
                                                if (tokB != CborTokenType.BYTE_STRING &&
                                                    tokB != CborTokenType.START_INDEFINITE_BYTE_STRING
                                                ) {
                                                    return@withBorrowedParser false
                                                }
                                                if (!streamPayloadsEqual(
                                                        pA,
                                                        tokA,
                                                        pB,
                                                        tokB,
                                                        isText = false,
                                                        scratch.payloadBuf,
                                                        scratch.secondaryBuf,
                                                    )
                                                ) {
                                                    return@withBorrowedParser false
                                                }
                                            }
                                            CborTokenType.TEXT_STRING, CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                                                if (tokB != CborTokenType.TEXT_STRING &&
                                                    tokB != CborTokenType.START_INDEFINITE_TEXT_STRING
                                                ) {
                                                    return@withBorrowedParser false
                                                }
                                                if (!streamPayloadsEqual(
                                                        pA,
                                                        tokA,
                                                        pB,
                                                        tokB,
                                                        isText = true,
                                                        scratch.payloadBuf,
                                                        scratch.secondaryBuf,
                                                    )
                                                ) {
                                                    return@withBorrowedParser false
                                                }
                                            }
                                            CborTokenType.START_ARRAY -> {
                                                if (tokB != CborTokenType.START_ARRAY) return@withBorrowedParser false
                                                if (!pA.isCurrentIndefinite && !pB.isCurrentIndefinite &&
                                                    pA.currentLength != pB.currentLength
                                                ) {
                                                    return@withBorrowedParser false
                                                }
                                                if (openDepth == localKinds.size) {
                                                    localKinds = localKinds.copyOf(localKinds.size * 2)
                                                }
                                                localKinds[openDepth++] = 0
                                                continue@lockstep
                                            }
                                            CborTokenType.START_MAP -> {
                                                if (tokB != CborTokenType.START_MAP) return@withBorrowedParser false
                                                if (!pA.isCurrentIndefinite && !pB.isCurrentIndefinite &&
                                                    pA.currentLength == 1L && pB.currentLength == 1L
                                                ) {
                                                    if (openDepth == localKinds.size) {
                                                        localKinds = localKinds.copyOf(localKinds.size * 2)
                                                    }
                                                    localKinds[openDepth++] = 1
                                                    continue@lockstep
                                                }
                                                val entriesA = scanMapEntriesOnParser(pA, bytesA, curOffA, cfgA, scratch)
                                                val entriesB = scanMapEntriesOnParser(pB, bytesB, curOffB, cfgB, scratch)
                                                if (entriesA.size != entriesB.size) return@withBorrowedParser false
                                                if (entriesA.size > 0) {
                                                    val mapFrame = SliceMapEqFrame(entriesA, entriesB)
                                                    if (!mapFrame.advance(true)) return@withBorrowedParser false

                                                    var drainedFrames: ArrayList<SliceSeqEqFrame>? = null
                                                    for (d in openDepth - 1 downTo 0) {
                                                        when (localKinds[d]) {
                                                            0 -> {
                                                                val remA = drainRemainingArraySpans(pA, curOffA)
                                                                val remB = drainRemainingArraySpans(pB, curOffB)
                                                                if (remA.size != remB.size) return@withBorrowedParser false
                                                                if (remA.isNotEmpty()) {
                                                                    val list = drainedFrames ?: ArrayList<SliceSeqEqFrame>(4).also { drainedFrames = it }
                                                                    list.add(SliceSeqEqFrame(remA, remB))
                                                                }
                                                            }
                                                            1 -> {
                                                                pA.nextTokenBlocking() ?: return@withBorrowedParser false
                                                                val vStartA = curOffA + pA.currentOffset.toInt()
                                                                pA.skipChildrenBlocking()
                                                                val vEndA = curOffA + pA.streamOffset.toInt()
                                                                if (pA.nextTokenBlocking() != CborTokenType.END_MAP) return@withBorrowedParser false

                                                                pB.nextTokenBlocking() ?: return@withBorrowedParser false
                                                                val vStartB = curOffB + pB.currentOffset.toInt()
                                                                pB.skipChildrenBlocking()
                                                                val vEndB = curOffB + pB.streamOffset.toInt()
                                                                if (pB.nextTokenBlocking() != CborTokenType.END_MAP) return@withBorrowedParser false

                                                                val list = drainedFrames ?: ArrayList<SliceSeqEqFrame>(4).also { drainedFrames = it }
                                                                list.add(
                                                                    SliceSeqEqFrame(
                                                                        longArrayOf(packAbsSpan(vStartA, vEndA - vStartA)),
                                                                        longArrayOf(packAbsSpan(vStartB, vEndB - vStartB)),
                                                                    ),
                                                                )
                                                            }
                                                            else -> {
                                                                if (pA.nextTokenBlocking() != CborTokenType.END_MAP) return@withBorrowedParser false
                                                                if (pB.nextTokenBlocking() != CborTokenType.END_MAP) return@withBorrowedParser false
                                                            }
                                                        }
                                                    }
                                                    val s = stack ?: ArrayDeque<SliceEqFrame>().also { stack = it }
                                                    val df = drainedFrames
                                                    if (df != null) {
                                                        for (i in df.size - 1 downTo 0) {
                                                            s.addLast(df[i])
                                                        }
                                                    }
                                                    s.addLast(mapFrame)
                                                    curOffA = (mapFrame.leftSpan ushr 32).toInt()
                                                    curLenA = mapFrame.leftSpan.toInt()
                                                    curOffB = (mapFrame.rightSpan ushr 32).toInt()
                                                    curLenB = mapFrame.rightSpan.toInt()
                                                    delegatedToStack = true
                                                    return@withBorrowedParser true
                                                }
                                            }
                                            else -> return@withBorrowedParser false
                                        }
                                    }

                                    while (openDepth > 0 && localKinds[openDepth - 1] == 2) {
                                        if (pA.nextTokenBlocking() != CborTokenType.END_MAP ||
                                            pB.nextTokenBlocking() != CborTokenType.END_MAP
                                        ) {
                                            return@withBorrowedParser false
                                        }
                                        openDepth--
                                    }
                                    if (openDepth == 0) return@withBorrowedParser true
                                    if (localKinds[openDepth - 1] == 1) {
                                        localKinds[openDepth - 1] = 2
                                    }
                                }
                                false
                            }
                        }
                    }

                if (delegatedToStack) continue

                while (true) {
                    val s = stack
                    if (s == null || s.isEmpty()) return equal
                    val topFrame = s.last()
                    if (topFrame.advance(equal)) {
                        curOffA = (topFrame.leftSpan ushr 32).toInt()
                        curLenA = topFrame.leftSpan.toInt()
                        curOffB = (topFrame.rightSpan ushr 32).toInt()
                        curLenB = topFrame.rightSpan.toInt()
                        break
                    }
                    equal = topFrame.equal
                    s.removeLast()
                }
            }
        } finally {
            scratch.release()
        }
    }

    private sealed class ItemEqFrame {
        var equal: Boolean = true
            protected set
        var leftSpan: Long = 0L
            protected set
        var rightItem: CborDataItem? = null
            protected set

        abstract fun advance(previous: Boolean): Boolean
    }

    private class ItemSeqEqFrame(
        private val spansA: LongArray,
        private val itemsB: List<CborDataItem>,
        private val startIndexB: Int,
    ) : ItemEqFrame() {
        private var offset: Int = 0

        override fun advance(previous: Boolean): Boolean {
            if (!previous) {
                equal = false
                return false
            }
            if (offset >= spansA.size) return false
            leftSpan = spansA[offset]
            rightItem = itemsB[startIndexB + offset]
            offset++
            return true
        }
    }

    private class ItemMapEqFrame(
        private val mapA: ScannedMapEntries,
        private val pairsB: List<Pair<CborDataItem, CborDataItem>>,
    ) : ItemEqFrame() {
        private val bucketMask: Int
        private val bucketHeads: IntArray
        private val nextInBucket: IntArray
        private val hashesB: IntArray
        private val usedB = BooleanArray(pairsB.size)
        private var pairIndexA: Int = 0
        private var candidateIndexB: Int = -1
        private var keyHash: Int = 0
        private var phase: Int = 0

        init {
            val n = pairsB.size
            val bucketCount = Integer.highestOneBit((n * 2 - 1).coerceAtLeast(4))
            val mask = bucketCount - 1
            bucketMask = mask
            val heads = IntArray(bucketCount) { -1 }
            val next = IntArray(n)
            val bHashes = IntArray(n)
            for (j in n - 1 downTo 0) {
                val h = pairsB[j].first.hashCode()
                bHashes[j] = h
                val b = mixIntKey(h) and mask
                next[j] = heads[b]
                heads[b] = j
            }
            bucketHeads = heads
            nextInBucket = next
            hashesB = bHashes
        }

        override fun advance(previous: Boolean): Boolean {
            if (!equal) return false
            if (phase == 1 && previous) {
                leftSpan = mapA.valSpans[pairIndexA]
                rightItem = pairsB[candidateIndexB].second
                phase = 2
                return true
            }
            if (phase == 2) {
                if (previous) {
                    usedB[candidateIndexB] = true
                    pairIndexA++
                    phase = 0
                } else {
                    candidateIndexB = nextInBucket[candidateIndexB]
                    phase = 1
                }
            } else if (phase == 1) {
                candidateIndexB = nextInBucket[candidateIndexB]
            }

            if (phase == 0) {
                if (pairIndexA >= mapA.size) return false
                keyHash = mapA.keyHashes[pairIndexA]
                candidateIndexB = bucketHeads[mixIntKey(keyHash) and bucketMask]
            }
            while (candidateIndexB >= 0) {
                if (!usedB[candidateIndexB] && hashesB[candidateIndexB] == keyHash) {
                    leftSpan = mapA.keySpans[pairIndexA]
                    rightItem = pairsB[candidateIndexB].first
                    phase = 1
                    return true
                }
                candidateIndexB = nextInBucket[candidateIndexB]
            }
            equal = false
            return false
        }
    }

    private fun tagsMatchItem(
        tagStack: LongArray,
        tagCount: Int,
        itemTag: CborTag?,
    ): Boolean {
        var cur = itemTag
        for (i in tagCount - 1 downTo 0) {
            if (cur == null || cur.ulongValue.toLong() != tagStack[i]) return false
            cur = cur.tag
        }
        return cur == null
    }

    private fun streamByteStringEqualsItem(
        parser: CborParser,
        tok: CborTokenType,
        target: CborByteString,
        buf: ByteArray,
    ): Boolean {
        val expectedLen = target.byteLength
        if (tok == CborTokenType.BYTE_STRING && parser.currentLength != expectedLen) {
            return false
        }
        val targetBytes = target.toByteArray()
        var pos = 0

        fun compareChunk(): Boolean {
            while (true) {
                val n = parser.readPayloadBytesBlocking(buf, 0, buf.size)
                if (n < 0) return true
                if (pos + n > targetBytes.size) return false
                if (!Arrays.equals(buf, 0, n, targetBytes, pos, pos + n)) return false
                pos += n
            }
        }

        if (tok == CborTokenType.BYTE_STRING) {
            return compareChunk() && pos == targetBytes.size
        }
        while (true) {
            val chunkTok = parser.nextTokenBlocking() ?: throw CborException("Truncated indefinite byte string in rawFields")
            if (chunkTok == CborTokenType.END_INDEFINITE_BYTE_STRING) break
            if (chunkTok != CborTokenType.BYTE_STRING) {
                throw CborException("Invalid chunk token $chunkTok in indefinite byte string")
            }
            if (!compareChunk()) return false
        }
        return pos == targetBytes.size
    }

    private fun streamUtf8EqualsString(
        parser: CborParser,
        tok: CborTokenType,
        target: String,
        buf: ByteArray,
    ): Boolean {
        var charPos = 0
        var cp = 0
        var rem = 0

        fun compareChunk(): Boolean {
            while (true) {
                val n = parser.readPayloadBytesBlocking(buf, 0, buf.size)
                if (n < 0) return true
                for (i in 0 until n) {
                    val b = buf[i].toInt() and 0xff
                    if (rem == 0) {
                        when {
                            b < 0x80 -> {
                                if (charPos >= target.length || target[charPos++].code != b) return false
                            }
                            (b and 0xe0) == 0xc0 -> {
                                cp = b and 0x1f
                                rem = 1
                            }
                            (b and 0xf0) == 0xe0 -> {
                                cp = b and 0x0f
                                rem = 2
                            }
                            else -> {
                                cp = b and 0x07
                                rem = 3
                            }
                        }
                    } else {
                        cp = (cp shl 6) or (b and 0x3f)
                        if (--rem == 0) {
                            if (cp < 0x10000) {
                                if (charPos >= target.length || target[charPos++].code != cp) return false
                            } else {
                                val u = cp - 0x10000
                                val high = 0xd800 + (u ushr 10)
                                val low = 0xdc00 + (u and 0x3ff)
                                if (charPos + 1 >= target.length ||
                                    target[charPos].code != high ||
                                    target[charPos + 1].code != low
                                ) {
                                    return false
                                }
                                charPos += 2
                            }
                        }
                    }
                }
            }
        }

        if (tok == CborTokenType.TEXT_STRING) {
            return compareChunk() && charPos == target.length
        }
        while (true) {
            val chunkTok = parser.nextTokenBlocking() ?: throw CborException("Truncated indefinite text string in rawFields")
            if (chunkTok == CborTokenType.END_INDEFINITE_TEXT_STRING) break
            if (chunkTok != CborTokenType.TEXT_STRING) {
                throw CborException("Invalid chunk token $chunkTok in indefinite text string")
            }
            if (!compareChunk()) return false
        }
        return charPos == target.length
    }

    private fun rawSliceEqualsDataItem(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        config: CborDecoderConfig,
        rootTarget: CborDataItem,
    ): Boolean {
        val scratch = acquireRawSliceScratch()
        try {
            var stack: ArrayDeque<ItemEqFrame>? = null
            var curOff = offset
            var curLen = length
            var curTarget: CborDataItem = rootTarget

            while (true) {
                var delegatedToStack = false
                var equal =
                    CardanoParserPool.withBorrowedParser(bytes, curOff, curLen, config) { parser ->
                        var localKinds = IntArray(16)
                        var localTargets = arrayOfNulls<Any>(16)
                        var localIndices = IntArray(16)
                        var openDepth = 0
                        var activeItem: CborDataItem = curTarget

                        lockstep@ while (true) {
                            var tok = parser.nextTokenBlocking() ?: return@withBorrowedParser false

                            if (tok == CborTokenType.END_ARRAY) {
                                return@withBorrowedParser false
                            }

                            var tagCount = 0
                            while (tok == CborTokenType.TAG) {
                                scratch.pushTag(tagCount++, parser.ulongValue.toLong())
                                tok = parser.nextTokenBlocking() ?: return@withBorrowedParser false
                            }
                            if (!tagsMatchItem(scratch.tagStack, tagCount, activeItem.tag)) {
                                return@withBorrowedParser false
                            }

                            when (tok) {
                                CborTokenType.UNSIGNED_INTEGER -> {
                                    if (activeItem !is CborInteger ||
                                        activeItem.majorType != CborMajorType.POSITIVE_INTEGER ||
                                        parser.ulongValue != activeItem.ulongValue
                                    ) {
                                        return@withBorrowedParser false
                                    }
                                }
                                CborTokenType.NEGATIVE_INTEGER -> {
                                    if (activeItem !is CborInteger ||
                                        activeItem.majorType != CborMajorType.NEGATIVE_INTEGER ||
                                        parser.ulongValue != activeItem.ulongValue
                                    ) {
                                        return@withBorrowedParser false
                                    }
                                }
                                CborTokenType.SIMPLE_VALUE -> {
                                    if (activeItem !is CborSimpleValue ||
                                        (parser.ulongValue.toInt() and 0xff) != activeItem.intValue
                                    ) {
                                        return@withBorrowedParser false
                                    }
                                }
                                CborTokenType.FLOAT -> {
                                    if (activeItem !is CborFloat) return@withBorrowedParser false
                                    val va = parser.floatValue
                                    val vb = activeItem.value
                                    val eqA = if (va == 0.0) 0L else va.toRawBits()
                                    val eqB = if (vb == 0.0) 0L else vb.toRawBits()
                                    if (eqA != eqB) return@withBorrowedParser false
                                }
                                CborTokenType.BYTE_STRING, CborTokenType.START_INDEFINITE_BYTE_STRING -> {
                                    if (activeItem !is CborByteString) return@withBorrowedParser false
                                    if (!streamByteStringEqualsItem(parser, tok, activeItem, scratch.payloadBuf)) {
                                        return@withBorrowedParser false
                                    }
                                }
                                CborTokenType.TEXT_STRING, CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                                    if (activeItem !is CborTextString) return@withBorrowedParser false
                                    if (!streamUtf8EqualsString(parser, tok, activeItem.value, scratch.payloadBuf)) {
                                        return@withBorrowedParser false
                                    }
                                }
                                CborTokenType.START_ARRAY -> {
                                    if (activeItem !is CborArray) return@withBorrowedParser false
                                    val arrSize = activeItem.size
                                    if (!parser.isCurrentIndefinite && parser.currentLength != arrSize.toLong()) {
                                        return@withBorrowedParser false
                                    }
                                    if (arrSize == 0) {
                                        if (parser.nextTokenBlocking() != CborTokenType.END_ARRAY) {
                                            return@withBorrowedParser false
                                        }
                                    } else {
                                        if (openDepth == localKinds.size) {
                                            val newCap = localKinds.size * 2
                                            localKinds = localKinds.copyOf(newCap)
                                            localTargets = localTargets.copyOf(newCap)
                                            localIndices = localIndices.copyOf(newCap)
                                        }
                                        localKinds[openDepth] = 0
                                        localTargets[openDepth] = activeItem
                                        localIndices[openDepth] = 1
                                        openDepth++
                                        activeItem = activeItem[0]
                                        continue@lockstep
                                    }
                                }
                                CborTokenType.START_MAP -> {
                                    if (activeItem !is CborMap) return@withBorrowedParser false
                                    val targetPairs = activeItem.entryPairs
                                    if (!parser.isCurrentIndefinite && parser.currentLength == 0L) {
                                        if (parser.nextTokenBlocking() != CborTokenType.END_MAP) {
                                            return@withBorrowedParser false
                                        }
                                        if (targetPairs.isNotEmpty()) return@withBorrowedParser false
                                    } else if (!parser.isCurrentIndefinite && parser.currentLength == 1L) {
                                        if (targetPairs.size != 1) return@withBorrowedParser false
                                        val singlePair = targetPairs[0]
                                        if (openDepth == localKinds.size) {
                                            val newCap = localKinds.size * 2
                                            localKinds = localKinds.copyOf(newCap)
                                            localTargets = localTargets.copyOf(newCap)
                                            localIndices = localIndices.copyOf(newCap)
                                        }
                                        localKinds[openDepth] = 1
                                        localTargets[openDepth] = singlePair.second
                                        localIndices[openDepth] = 0
                                        openDepth++
                                        activeItem = singlePair.first
                                        continue@lockstep
                                    } else {
                                        val entriesA = scanMapEntriesOnParser(parser, bytes, curOff, config, scratch)
                                        if (entriesA.size != targetPairs.size) return@withBorrowedParser false
                                        if (entriesA.size > 0) {
                                            val mapFrame = ItemMapEqFrame(entriesA, targetPairs)
                                            if (!mapFrame.advance(true)) return@withBorrowedParser false

                                            var drainedFrames: ArrayList<ItemSeqEqFrame>? = null
                                            for (d in openDepth - 1 downTo 0) {
                                                when (localKinds[d]) {
                                                    0 -> {
                                                        val targetArr = localTargets[d] as CborArray
                                                        val nextIdx = localIndices[d]
                                                        val remA = drainRemainingArraySpans(parser, curOff)
                                                        if (remA.size != targetArr.size - nextIdx) {
                                                            return@withBorrowedParser false
                                                        }
                                                        if (remA.isNotEmpty()) {
                                                            val list = drainedFrames ?: ArrayList<ItemSeqEqFrame>(4).also { drainedFrames = it }
                                                            list.add(ItemSeqEqFrame(remA, targetArr, nextIdx))
                                                        }
                                                    }
                                                    1 -> {
                                                        val pendingVal = localTargets[d] as CborDataItem
                                                        parser.nextTokenBlocking() ?: return@withBorrowedParser false
                                                        val vStart = curOff + parser.currentOffset.toInt()
                                                        parser.skipChildrenBlocking()
                                                        val vEnd = curOff + parser.streamOffset.toInt()
                                                        if (parser.nextTokenBlocking() != CborTokenType.END_MAP) {
                                                            return@withBorrowedParser false
                                                        }
                                                        val list = drainedFrames ?: ArrayList<ItemSeqEqFrame>(4).also { drainedFrames = it }
                                                        list.add(
                                                            ItemSeqEqFrame(
                                                                longArrayOf(packAbsSpan(vStart, vEnd - vStart)),
                                                                java.util.List.of(pendingVal),
                                                                0,
                                                            ),
                                                        )
                                                    }
                                                    else -> {
                                                        if (parser.nextTokenBlocking() != CborTokenType.END_MAP) {
                                                            return@withBorrowedParser false
                                                        }
                                                    }
                                                }
                                            }
                                            val s = stack ?: ArrayDeque<ItemEqFrame>().also { stack = it }
                                            val df = drainedFrames
                                            if (df != null) {
                                                for (i in df.size - 1 downTo 0) {
                                                    s.addLast(df[i])
                                                }
                                            }
                                            s.addLast(mapFrame)
                                            curOff = (mapFrame.leftSpan ushr 32).toInt()
                                            curLen = mapFrame.leftSpan.toInt()
                                            curTarget = mapFrame.rightItem!!
                                            delegatedToStack = true
                                            return@withBorrowedParser true
                                        }
                                    }
                                }
                                else -> return@withBorrowedParser false
                            }

                            while (openDepth > 0) {
                                val top = openDepth - 1
                                when (localKinds[top]) {
                                    0 -> {
                                        val targetArr = localTargets[top] as CborArray
                                        val nextIdx = localIndices[top]
                                        if (nextIdx < targetArr.size) {
                                            localIndices[top] = nextIdx + 1
                                            activeItem = targetArr[nextIdx]
                                            continue@lockstep
                                        }
                                        if (parser.nextTokenBlocking() != CborTokenType.END_ARRAY) {
                                            return@withBorrowedParser false
                                        }
                                        openDepth--
                                    }
                                    1 -> {
                                        localKinds[top] = 2
                                        activeItem = localTargets[top] as CborDataItem
                                        continue@lockstep
                                    }
                                    else -> {
                                        if (parser.nextTokenBlocking() != CborTokenType.END_MAP) {
                                            return@withBorrowedParser false
                                        }
                                        openDepth--
                                    }
                                }
                            }
                            return@withBorrowedParser true
                        }
                        false
                    }

                if (delegatedToStack) continue

                while (true) {
                    val s = stack
                    if (s == null || s.isEmpty()) return equal
                    val topFrame = s.last()
                    if (topFrame.advance(equal)) {
                        curOff = (topFrame.leftSpan ushr 32).toInt()
                        curLen = topFrame.leftSpan.toInt()
                        curTarget = topFrame.rightItem!!
                        break
                    }
                    equal = topFrame.equal
                    s.removeLast()
                }
            }
        } finally {
            scratch.release()
        }
    }

    @JvmSynthetic
    internal fun decodeField14SignersOrGuards(
        rawField14: CborDataItem,
        era: CardanoEra,
    ): Pair<CborSet<CardanoCredential>, CborSet<String>?> {
        if (era >= CardanoEra.DIJKSTRA) {
            return decodeDijkstraGuards(rawField14, era)
        }
        val credSet = LinkedHashSet<CardanoCredential>()
        val reqSigners =
            CborSet.fromDataItem(rawField14, era, nonEmpty = era == CardanoEra.CONWAY) { elem ->
                val hashBytes = requireBytes(elem, "required_signer", 28)
                credSet.add(CardanoCredential.KeyHash(hashBytes))
                hashBytes.toHexString()
            }
        return CborSet.create(credSet, hasTag258 = true) to reqSigners
    }

    @JvmSynthetic
    internal fun decodeTxOutputFromItemDetached(
        item: CborDataItem,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): CardanoTxOutput {
        if (item.tag != null) {
            throw CborException("Unexpected CBOR tag ${item.tag} on CardanoTxOutput")
        }
        val dupPolicy = config.duplicateMapKeyPolicy
        return when (item) {
            is CborArray -> {
                val arr = requireArray(item, "Legacy TxOutput", minSize = 2, maxSize = 3)
                val addr = requireBytes(arr[0], "TxOutput.address")
                CardanoLedgerValidation.validateCardanoAddress(addr, "TxOutput.address")
                val (coin, multiAsset, typedMultiAsset) = extractDetachedAmount(arr[1], era, dupPolicy)
                val datum =
                    if (arr.size == 3) {
                        if (era < CardanoEra.ALONZO) {
                            throw CborException("Legacy 3-element TxOutput with datum_hash requires ALONZO or later era, got $era")
                        }
                        DatumOption.Hash.trusted(requireBytes(arr[2], "TxOutput.datumHash", 32))
                    } else {
                        null
                    }
                CardanoTxOutput.trusted(addr, coin, datum, null, multiAsset, emptyMap(), typedMultiAsset)
            }
            is CborMap -> {
                if (era < CardanoEra.BABBAGE) {
                    throw CborException("Post-Alonzo map TxOutput requires BABBAGE or later era, got $era")
                }
                val map = requireMap(item, "Post-Alonzo TxOutput")
                requireNoDuplicateMapEntriesForEra(map, era, "transaction_output")
                CardanoLedgerValidation.enforceAstMapDuplicatePolicy(map, dupPolicy, "Post-Alonzo TxOutput")
                val rejectEraDuplicates = era.decoderConfig.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.REJECT
                for ((k, v) in map.entryPairs) {
                    if (k.tag != null) {
                        throw CborException("Unexpected CBOR tag ${k.tag} on Post-Alonzo TxOutput key")
                    }
                    if (rejectEraDuplicates) {
                        requireNoDuplicateMapKeysDeepForEra(k, era, "transaction_output.key")
                    }
                    CardanoLedgerValidation.enforceAstDuplicateKeysRecursively(k, dupPolicy, "Post-Alonzo TxOutput.key")
                    val isPlutusOrTag24Value =
                        k is CborInteger &&
                            k.tag == null &&
                            k.majorType == CborMajorType.POSITIVE_INTEGER &&
                            (k.ulongValue == 2uL || k.ulongValue == 3uL)
                    if (rejectEraDuplicates && !isPlutusOrTag24Value) {
                        requireNoDuplicateMapKeysDeepForEra(v, era, "transaction_output[$k]")
                    }
                    CardanoLedgerValidation.enforceAstDuplicateKeysRecursively(v, dupPolicy, "Post-Alonzo TxOutput")
                    if (k is CborInteger && k.majorType == CborMajorType.POSITIVE_INTEGER && k.ulongValue <= 3uL) {
                        CardanoLedgerValidation.validateAstLedgerTagsRecursively(
                            v,
                            "Post-Alonzo TxOutput",
                            allowSetTag258 = era.allowSetTag258,
                        )
                    }
                }
                val addrItem = map[CborInteger(0)] ?: throw CborException("Post-Alonzo TxOutput missing key 0 (address)")
                val valItem = map[CborInteger(1)] ?: throw CborException("Post-Alonzo TxOutput missing key 1 (amount)")
                val addr = requireBytes(addrItem, "TxOutput.address")
                CardanoLedgerValidation.validateCardanoAddress(addr, "TxOutput.address")
                val (coin, multiAsset, typedMultiAsset) = extractDetachedAmount(valItem, era, dupPolicy)
                val entryConfig = KeepRaw.reduceNestingDepth(config, 1)
                val datum = map[CborInteger(2)]?.let { decodeDatumOptionSinglePass(it, era, entryConfig) }
                val scriptRef =
                    map[CborInteger(3)]?.let { refItem ->
                        decodeEmbeddedTag24SinglePass(refItem, era, entryConfig)
                    }
                CardanoTxOutput.trusted(
                    address = addr,
                    lovelace = coin,
                    datumOption = datum,
                    scriptRef = scriptRef,
                    multiAsset = multiAsset,
                    rawFields = extractDetachedRawFields(map),
                    typedMultiAsset = typedMultiAsset,
                )
            }
            else -> throw CborException("Expected array or map for CardanoTxOutput, got ${item.majorType}")
        }
    }

    private fun extractTag24BytesFromItem(
        item: CborDataItem,
        era: CardanoEra,
        maxMsgBytes: Long,
        allowIndefiniteLength: Boolean = true,
    ): ByteArray {
        val tag = item.tag
        if (tag == null || tag.ulongValue != TAG24_ULONG || tag.tag != null) {
            throw CborException("Expected CBOR Tag 24 (#6.24) embedded CBOR byte string, got tag=$tag on ${item.majorType}")
        }
        val bstr =
            item as? CborByteString
                ?: throw CborException("CBOR Tag 24 (#6.24) must wrap a byte string, got ${item.majorType}")
        if (bstr.chunked && (era.requireDefiniteTag24Bytes || !allowIndefiniteLength)) {
            throw CborException(
                if (era.requireDefiniteTag24Bytes) {
                    "$era embedded CBOR (#6.24) requires a definite-length byte string"
                } else {
                    "Indefinite-length CBOR Tag 24 (#6.24) byte string is not allowed when allowIndefiniteLength=false"
                },
            )
        }
        val innerLen = bstr.byteLength
        if (innerLen > maxMsgBytes) {
            throw CborException("Embedded CBOR Tag 24 payload length ($innerLen bytes) exceeds maxMessageBytes ($maxMsgBytes)")
        }
        if (innerLen > Int.MAX_VALUE.toLong()) {
            throw CborException("KeepRaw retained slice length ($innerLen bytes) exceeds ByteArray capacity (${Int.MAX_VALUE})")
        }
        return bstr.toByteArray()
    }

    @JvmSynthetic
    internal fun decodeScriptRefTag24SinglePass(
        item: CborDataItem,
        era: CardanoEra,
    ): KeepRaw<CardanoScript> {
        val baseConfig = era.readerDecoderConfig
        val innerBytes = extractTag24BytesFromItem(item, era, baseConfig.streamConstraints.maxDocumentBytes, baseConfig.allowIndefiniteLength)
        val innerConfig = KeepRaw.reduceNestingDepth(baseConfig, 1)
        return CardanoParserPool.withBorrowedParser(innerBytes, 0, innerBytes.size, innerConfig) { parser ->
            val firstTok = parser.nextTokenBlocking() ?: throw CborException("Empty embedded CardanoScript")
            requireUntaggedFixedArrayStart(parser, firstTok, 2, "CardanoScript")
            parser.nextTokenBlocking() ?: throw CborException("Truncated CardanoScript.tag")
            val scriptTag = requireBoundedIntAtCurrentToken(parser, 0, 4, "CardanoScript.tag")
            parser.nextTokenBlocking() ?: throw CborException("Truncated CardanoScript.body")
            val script: CardanoScript =
                when (scriptTag) {
                    0 -> CardanoScript.Native(streamNativeScriptAtCurrentToken(parser, era))
                    else -> {
                        val lang = PlutusLanguage.fromLanguageId(scriptTag - 1, era)
                        CardanoScript.Plutus(lang, readBytesAtCurrentToken(parser, "CardanoScript.${lang.name}"))
                    }
                }
            requireArrayEnd(parser, "CardanoScript", 2)
            requireNoTrailingTokens(parser, "CardanoScript")
            KeepRaw.trustedFromOwnedBytes(script, innerBytes)
        }
    }

    @JvmSynthetic
    internal fun extractDetachedAmount(
        valueItem: CborDataItem,
        era: CardanoEra = CardanoEra.CONWAY,
        dupPolicy: DuplicateMapKeyPolicy = era.decoderConfig.duplicateMapKeyPolicy,
    ): Triple<BigInteger, CborMap?, CardanoMultiAsset?> {
        if (valueItem.tag != null) {
            throw CborException("Unexpected CBOR tag ${valueItem.tag} on TxOutput.amount")
        }
        return when (valueItem) {
            is CborInteger -> Triple(requireCoinBigInt(valueItem, "TxOutput.lovelace"), null, null)
            is CborArray -> {
                if (era < CardanoEra.MARY) {
                    throw CborException("Multi-asset TxOutput requires MARY or later era, got $era")
                }
                val arr = requireArray(valueItem, "Multi-asset value", minSize = 2, maxSize = 2)
                val coin = requireCoinBigInt(arr[0], "TxOutput.lovelace")
                val rawMultiAsset = requireMap(arr[1], "Multi-asset value[1]")
                val (compatMap, typedMa) = CardanoLedgerValidation.decodeMultiAssetFromItem(rawMultiAsset, dupPolicy, era)
                Triple(coin, compatMap, typedMa)
            }
            else -> throw CborException("Invalid TxOutput value item: ${valueItem.majorType}")
        }
    }

    /**
     * Unwraps `datum_option = [0, $hash32 // 1, #6.24(bytes .cbor plutus_data)]` in one single inner pass
     * by streaming `PlutusData` directly from the embedded byte string without building an intermediate `CborDataItem` AST.
     */
    @JvmSynthetic
    internal fun decodeDatumOptionSinglePass(
        item: CborDataItem,
        era: CardanoEra,
        config: CborDecoderConfig = era.readerDecoderConfig,
    ): DatumOption {
        val arr = requireArray(item, "DatumOption", minSize = 2, maxSize = 2)
        return when (requireBoundedInt(arr[0], 0, 1, "DatumOption.kind")) {
            0 -> DatumOption.Hash.trusted(requireBytes(arr[1], "DatumOption.hash", expectedSize = 32))
            else -> {
                PlutusData.requirePlutusEra(era)
                val maxMsgBytes = config.streamConstraints.maxDocumentBytes
                val innerBytes = extractTag24BytesFromItem(arr[1], era, maxMsgBytes, config.allowIndefiniteLength)
                // Propagate outer nesting depth (bstr's depth inside current container + 1 for #6.24)
                val innerConfig = KeepRaw.reduceNestingDepth(config, 2)
                val plutus = PlutusData.decodeOwnedSlice(innerBytes, 0, innerBytes.size, innerConfig, era, maxMsgBytes)
                DatumOption.Inline(KeepRaw.trustedFromOwnedBytes(plutus, innerBytes))
            }
        }
    }

    @JvmSynthetic
    internal fun decodeEmbeddedTag24SinglePass(
        item: CborDataItem,
        era: CardanoEra,
        config: CborDecoderConfig = era.readerDecoderConfig,
    ): KeepRaw<CborDataItem> {
        val innerBytes = extractTag24BytesFromItem(item, era, config.streamConstraints.maxDocumentBytes, config.allowIndefiniteLength)
        val innerConfig = KeepRaw.reduceNestingDepth(config, 1)
        val innerItem = Cbor.decodeFull(innerBytes, innerConfig)
        return KeepRaw.trustedFromOwnedBytes(innerItem, innerBytes)
    }

    @JvmSynthetic
    internal fun extractDetachedRawFields(
        map: CborMap,
        era: CardanoEra? = null,
        plutusBodyFields: Boolean = false,
    ): Map<Long, CborDataItem> {
        if (map.isEmpty()) return emptyMap()
        val out = LinkedHashMap<Long, CborDataItem>(map.size)
        for ((k, v) in map) {
            if (k is CborInteger && k.tag == null) {
                val keyLong =
                    if (k.majorType == CborMajorType.POSITIVE_INTEGER) {
                        if (k.ulongValue <= Long.MAX_VALUE.toULong()) k.ulongValue.toLong() else continue
                    } else if (k.ulongValue <= Long.MAX_VALUE.toULong()) {
                        k.longValueExact()
                    } else {
                        continue
                    }
                out[keyLong] =
                    if (plutusBodyFields && era != null && (keyLong == 24L || keyLong == 23L) && hasCollapsedWireMaps(v)) {
                        val rawBytes = Cbor.rawBytesOrNull(v)
                        if (rawBytes != null) {
                            Cbor.decodeFull(rawBytes, CardanoConfigCache.keepAllConfig(era.decoderConfig))
                        } else {
                            Cbor.detachRawSlice(v)
                        }
                    } else {
                        Cbor.detachRawSlice(v)
                    }
            }
        }
        return if (out.isEmpty()) emptyMap() else Collections.unmodifiableMap(out)
    }

    private fun hasCollapsedWireMaps(root: CborDataItem): Boolean {
        if (root !is CborMap && root !is CborArray) return false
        val stack = ArrayDeque<CborDataItem>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            when (val cur = stack.removeLast()) {
                is CborMap -> {
                    if (!Cbor.hasRetainedDuplicatePairs(cur) && mapHasCollapsedWireEntries(cur)) {
                        return true
                    }
                    for ((mk, mv) in cur.entryPairs) {
                        if (mk is CborMap || mk is CborArray) stack.addLast(mk)
                        if (mv is CborMap || mv is CborArray) stack.addLast(mv)
                    }
                }
                is CborArray -> {
                    for (elem in cur) {
                        if (elem is CborMap || elem is CborArray) stack.addLast(elem)
                    }
                }
                else -> {}
            }
        }
        return false
    }

    // =========================================================================
    // CardanoWitnessSet Streaming (Zero-Hex Witness Counting & Iterative NativeScript)
    // =========================================================================

    fun decodeWitnessSetBytes(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig = era.readerDecoderConfig,
        maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        requireFullInput: Boolean = true,
    ): CardanoWitnessSet =
        executeBytesDecode(bytes, requireFullInput, maxMessageBytes, "$era transaction_witness_set") { source, offset, len, consumed ->
            decodeWitnessSetSlice(source, offset, len, era, config, maxMessageBytes, requireFullInput, consumed)
        }

    fun decodeWitnessSetBuffer(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig = era.readerDecoderConfig,
        maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        requireFullInput: Boolean = true,
    ): CardanoWitnessSet =
        executeBufferDecode(buffer, requireFullInput, maxMessageBytes, "$era transaction_witness_set") { source, offset, len, consumed ->
            decodeWitnessSetSlice(source, offset, len, era, config, maxMessageBytes, requireFullInput, consumed)
        }

    private fun decodeWitnessSetSlice(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        era: CardanoEra,
        config: CborDecoderConfig,
        maxMessageBytes: Long,
        requireFullInput: Boolean,
        consumedOut: ConsumedHolder,
    ): CardanoWitnessSet {
        val effectiveConfig = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
        return withBorrowedLedgerParser(source, offset, length, effectiveConfig) { parser ->
            parser.nextTokenBlocking() ?: throw CborException("Empty $era transaction_witness_set", offset = 0L)
            val wits = streamWitnessSetAtCurrentToken(parser, source, offset, era, effectiveConfig)
            val witsLen = parser.streamOffset
            if (requireFullInput) {
                requireNoTrailingTokens(parser, "$era transaction_witness_set")
            }
            consumedOut.bytesConsumed = witsLen
            wits
        }
    }

    private fun streamWitnessSetAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): CardanoWitnessSet {
        val tok = parser.currentToken ?: throw CborException("Missing $era transaction_witness_set")
        val tag = consumeOptionalSingleTag(parser, tok, "$era transaction_witness_set")
        if (tag != null) {
            throw CborException("Unexpected tag #$tag on $era transaction_witness_set")
        }
        if (parser.currentToken != CborTokenType.START_MAP) {
            throw CborException("$era transaction_witness_set must be a CBOR map, got ${parser.currentToken}")
        }

        val enforceNonEmpty = era >= CardanoEra.CONWAY
        val dupPolicy = config.duplicateMapKeyPolicy
        var seenKeyMask = 0
        var seenUnknownKeys: HashSet<CborDataItem>? = null

        var vkeyWitnessCount = 0
        var nativeScripts: CborSet<CardanoNativeScript>? = null
        var rawNativeScripts: List<KeepRaw<CardanoNativeScript>> = emptyList()
        var bootstrapWitnessCount = 0
        var plutusV1Scripts: CborSet<PlutusData.Bytes>? = null
        var plutusData: CborSet<PlutusData>? = null
        var rawPlutusData: List<KeepRaw<PlutusData>> = emptyList()
        var redeemers: List<CardanoRedeemer> = emptyList()
        var rawRedeemers: List<KeepRaw<CardanoRedeemer>> = emptyList()
        var plutusV2Scripts: CborSet<PlutusData.Bytes>? = null
        var plutusV3Scripts: CborSet<PlutusData.Bytes>? = null
        var plutusV4Scripts: CborSet<PlutusData.Bytes>? = null

        while (true) {
            val keyTok =
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated $era transaction_witness_set", offset = parser.streamOffset)
            if (keyTok == CborTokenType.END_MAP) break
            if (keyTok == CborTokenType.TAG || parser.hasCurrentTag) {
                val badTag = parser.tagValue
                val keyOffset = parser.currentOffset
                parser.skipChildrenBlocking()
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated $era transaction_witness_set value", offset = parser.streamOffset)
                throw CborException("Unexpected CBOR tag #$badTag on $era transaction_witness_set key", offset = keyOffset)
            }

            if (keyTok != CborTokenType.UNSIGNED_INTEGER || parser.ulongValue > 8uL) {
                if (dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                    val unknownKey = parser.readCurrentDetachedDataItemBlocking()
                    CardanoLedgerValidation.validateAstLedgerTagsRecursively(
                        unknownKey,
                        "transaction_witness_set.unknownKey",
                        allowSetTag258 = era.allowSetTag258,
                    )
                    val seen = seenUnknownKeys ?: HashSet<CborDataItem>().also { seenUnknownKeys = it }
                    if (!seen.add(unknownKey)) {
                        throw CborException("Duplicate witness key $unknownKey in $era transaction_witness_set")
                    }
                } else {
                    skipAndValidateLedgerValue(parser, source, baseOffset, config, era.allowSetTag258, "transaction_witness_set.unknownKey")
                }
                parser.nextTokenBlocking()
                    ?: throw CborException("Truncated $era transaction_witness_set value", offset = parser.streamOffset)
                skipAndValidateRawExtensionValue(parser, source, baseOffset, config)
                continue
            }

            val keyInt = parser.ulongValue.toInt()
            val bit = 1 shl keyInt
            val alreadySeen = (seenKeyMask and bit) != 0
            parser.nextTokenBlocking()
                ?: throw CborException("Truncated $era transaction_witness_set[$keyInt]", offset = parser.streamOffset)

            if (alreadySeen) {
                when (dupPolicy) {
                    DuplicateMapKeyPolicy.REJECT ->
                        throw CborException("Duplicate witness key $keyInt in $era transaction_witness_set")
                    DuplicateMapKeyPolicy.KEEP_FIRST -> {
                        skipAndValidateLedgerValue(parser, source, baseOffset, config, era.allowSetTag258, "$era transaction_witness_set")
                        continue
                    }
                    DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST, DuplicateMapKeyPolicy.KEEP_ALL -> Unit
                }
            }
            seenKeyMask = seenKeyMask or bit

            when (keyInt) {
                0 -> vkeyWitnessCount = streamVKeyWitnessesAtCurrentToken(parser, source, baseOffset, era, enforceNonEmpty)
                1 -> {
                    val parsed = streamNativeScriptSetWithKeepRawAtCurrentToken(parser, source, baseOffset, era, enforceNonEmpty)
                    nativeScripts = parsed.first
                    rawNativeScripts = parsed.second
                }
                2 -> bootstrapWitnessCount = streamBootstrapWitnessesAtCurrentToken(parser, source, baseOffset, era, enforceNonEmpty)
                3 -> plutusV1Scripts = streamPlutusScriptSetAtCurrentToken(parser, era, enforceNonEmpty, "plutus_v1_script")
                4 -> {
                    val parsed = streamPlutusDataSetWithKeepRawAtCurrentToken(parser, source, baseOffset, era, enforceNonEmpty)
                    plutusData = parsed.first
                    rawPlutusData = parsed.second
                }
                5 -> {
                    val parsed = streamRedeemersAtCurrentToken(parser, source, baseOffset, era, config)
                    redeemers = parsed.first
                    rawRedeemers = parsed.second
                }
                6 -> plutusV2Scripts = streamPlutusScriptSetAtCurrentToken(parser, era, enforceNonEmpty, "plutus_v2_script")
                7 -> {
                    if (era < CardanoEra.CONWAY) {
                        throw CborException("plutus_v3_script witness (key 7) requires CONWAY or later era, got $era")
                    }
                    plutusV3Scripts = streamPlutusScriptSetAtCurrentToken(parser, era, enforceNonEmpty, "plutus_v3_script")
                }
                8 -> {
                    if (era < CardanoEra.DIJKSTRA) {
                        throw CborException("plutus_v4_script witness (key 8) requires DIJKSTRA era, got $era")
                    }
                    plutusV4Scripts = streamPlutusScriptSetAtCurrentToken(parser, era, nonEmpty = true, "plutus_v4_script")
                }
            }
        }

        return CardanoWitnessSet.trusted(
            era = era,
            vkeyWitnessCount = vkeyWitnessCount,
            nativeScripts = nativeScripts,
            bootstrapWitnessCount = bootstrapWitnessCount,
            plutusV1Scripts = plutusV1Scripts,
            plutusData = plutusData,
            redeemers = redeemers,
            plutusV2Scripts = plutusV2Scripts,
            plutusV3Scripts = plutusV3Scripts,
            plutusV4Scripts = plutusV4Scripts,
            rawNativeScripts = rawNativeScripts,
            rawPlutusData = rawPlutusData,
            rawRedeemers = rawRedeemers,
        )
    }

    private fun streamNativeScriptSetWithKeepRawAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        nonEmpty: Boolean,
    ): Pair<CborSet<CardanoNativeScript>, List<KeepRaw<CardanoNativeScript>>> =
        streamWitnessKeepRawSetOrList(parser, source, baseOffset, era, nonEmpty) {
            streamNativeScriptAtCurrentToken(parser, era)
        }

    private fun streamPlutusDataSetWithKeepRawAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        nonEmpty: Boolean,
    ): Pair<CborSet<PlutusData>, List<KeepRaw<PlutusData>>> =
        streamWitnessKeepRawSetOrList(parser, source, baseOffset, era, nonEmpty) {
            PlutusData.readCurrentFromBlocking(parser, era)
        }

    private inline fun <T> streamWitnessKeepRawSetOrList(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        nonEmpty: Boolean,
        elementReader: () -> T,
    ): Pair<CborSet<T>, List<KeepRaw<T>>> {
        val isDijkstra = era >= CardanoEra.DIJKSTRA
        val hasTag258 = openWitnessListOrSet(parser, era, isStrictSet = isDijkstra)
        val rejectRawDuplicates = isDijkstra && era.rejectDuplicateSetElements
        val cap = boundedCollectionCap(parser, 8)
        val rawList = ArrayList<KeepRaw<T>>(cap)
        val dedupValues = LinkedHashSet<T>(cap)
        val seenKeepRaw = if (rejectRawDuplicates) HashSet<KeepRaw<T>>(cap) else null

        while (true) {
            val next = parser.nextTokenBlocking() ?: throw CborException("Truncated $era witness set/list")
            if (next == CborTokenType.END_ARRAY) break
            val elemStart = baseOffset + parser.currentOffset
            val decoded = elementReader()
            val elemEnd = baseOffset + parser.streamOffset
            val kr = KeepRaw.trustedFromOwnedBytes(decoded, source.copyCheckedSlice(elemStart, elemEnd))
            if (seenKeepRaw != null && !seenKeepRaw.add(kr)) {
                throw CborException("Duplicate element in $era CborSet (Tag 258): $decoded")
            }
            rawList.add(kr)
            dedupValues.add(decoded)
        }
        if (nonEmpty && rawList.isEmpty()) {
            throwEmptySetOrList(era, isDijkstra)
        }
        val rawOut: List<KeepRaw<T>> = if (rawList.isEmpty()) emptyList() else Collections.unmodifiableList(rawList)
        return CborSet.create(dedupValues, hasTag258 = hasTag258) to rawOut
    }

    private fun streamPlutusScriptSetAtCurrentToken(
        parser: CborParser,
        era: CardanoEra,
        nonEmpty: Boolean,
        scriptLabel: String,
    ): CborSet<PlutusData.Bytes> =
        streamCborSetAtCurrentToken(parser, era, nonEmpty, strictSet = true) {
            PlutusData.Bytes.trusted(readBytesAtCurrentToken(parser, scriptLabel))
        }

    private inline fun <K : Any> streamCountedWitnessTuplesAtCurrentToken(
        parser: CborParser,
        era: CardanoEra,
        nonEmpty: Boolean,
        witnessName: String,
        expectedArity: Int,
        defaultIndefiniteCap: Int,
        skipPreDijkstraFields: () -> Unit,
        readDijkstraKey: (elemStartRel: Long, elemTag: ULong?) -> K,
    ): Int {
        val isDijkstra = era >= CardanoEra.DIJKSTRA
        openWitnessListOrSet(parser, era, isStrictSet = isDijkstra)
        val seenDijkstra = if (isDijkstra) HashSet<K>(boundedCollectionCap(parser, defaultIndefiniteCap)) else null
        var count = 0

        while (true) {
            val elemTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $witnessName list")
            if (elemTok == CborTokenType.END_ARRAY) break
            val elemStartRel = parser.currentOffset
            requireUntaggedFixedArrayStart(parser, elemTok, expectedArity, witnessName)

            if (seenDijkstra == null) {
                skipPreDijkstraFields()
                requireArrayEnd(parser, witnessName, expectedArity)
            } else {
                val key = readDijkstraKey(elemStartRel, null)
                if (!seenDijkstra.add(key)) {
                    throw CborException("Duplicate $witnessName in $era CborSet")
                }
            }
            count++
        }

        if (nonEmpty && count == 0) {
            throw CborException("$era $witnessName list/set must not be empty")
        }
        return count
    }

    /**
     * Counts `vkeywitness = [vkey : bstr .size 32, signature : bstr .size 64]` entries on stream tokens
     * with ZERO hex string or ByteArray allocations. In Dijkstra (`nonempty_set`), rejects duplicate
     * witnesses directly over raw witness bytes (plus semantic fallback when indefinite/chunked).
     */
    private fun streamVKeyWitnessesAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        nonEmpty: Boolean,
    ): Int =
        streamCountedWitnessTuplesAtCurrentToken(
            parser = parser,
            era = era,
            nonEmpty = nonEmpty,
            witnessName = "vkeywitness",
            expectedArity = 2,
            defaultIndefiniteCap = 8,
            skipPreDijkstraFields = {
                // Shelley..Conway fast path: zero copies, zero allocations, preserve exact duplicate count
                parser.nextTokenBlocking() ?: throw CborException("Truncated vkeywitness.vkey")
                skipByteStringExactLength(parser, "vkeywitness.vkey", 32)
                parser.nextTokenBlocking() ?: throw CborException("Truncated vkeywitness.signature")
                skipByteStringExactLength(parser, "vkeywitness.signature", 64)
            },
            readDijkstraKey = { elemStartRel, elemTag ->
                // Dijkstra fast path: zero-copy slice on ByteArray, compact owned bytes on LongByteBuffer or chunked bstr
                val elemStart = baseOffset + elemStartRel
                val vkeyTok = parser.nextTokenBlocking() ?: throw CborException("Truncated vkeywitness.vkey")
                val vkeySlice = readOrSliceBytes(parser, vkeyTok, source, baseOffset, 32, "vkeywitness.vkey")
                val sigTok = parser.nextTokenBlocking() ?: throw CborException("Truncated vkeywitness.signature")
                val sigSlice = readOrSliceBytes(parser, sigTok, source, baseOffset, 64, "vkeywitness.signature")
                requireArrayEnd(parser, "vkeywitness", 2)
                val elemEnd = baseOffset + parser.streamOffset
                val rawBacking = source.array
                VKeyWitnessKey(
                    rawBacking = rawBacking,
                    rawOffset = if (rawBacking != null) elemStart.toInt() else 0,
                    rawLen = if (rawBacking != null) (elemEnd - elemStart).toInt() else 0,
                    vkeyBacking = vkeySlice.backing,
                    vkeyOffset = vkeySlice.offset,
                    sigBacking = sigSlice.backing,
                    sigOffset = sigSlice.offset,
                    outerTag = elemTag,
                )
            },
        )

    /**
     * Counts `bootstrap_witness = [public_key : bstr .size 32, signature : bstr .size 64, chain_code : bstr, attributes : bstr]`
     * entries on stream tokens with ZERO hex string allocations.
     */
    private fun streamBootstrapWitnessesAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        nonEmpty: Boolean,
    ): Int =
        streamCountedWitnessTuplesAtCurrentToken(
            parser = parser,
            era = era,
            nonEmpty = nonEmpty,
            witnessName = "bootstrap_witness",
            expectedArity = 4,
            defaultIndefiniteCap = 4,
            skipPreDijkstraFields = {
                parser.nextTokenBlocking() ?: throw CborException("Truncated bootstrap_witness.publicKey")
                skipByteStringExactLength(parser, "bootstrap_witness.publicKey", 32)
                parser.nextTokenBlocking() ?: throw CborException("Truncated bootstrap_witness.signature")
                skipByteStringExactLength(parser, "bootstrap_witness.signature", 64)
                parser.nextTokenBlocking() ?: throw CborException("Truncated bootstrap_witness.chainCode")
                skipByteStringAnyLength(parser, "bootstrap_witness.chainCode")
                parser.nextTokenBlocking() ?: throw CborException("Truncated bootstrap_witness.attributes")
                skipByteStringAnyLength(parser, "bootstrap_witness.attributes")
            },
            readDijkstraKey = { _, elemTag ->
                val pkTok = parser.nextTokenBlocking() ?: throw CborException("Truncated bootstrap_witness.publicKey")
                val pkSlice = readOrSliceBytes(parser, pkTok, source, baseOffset, 32, "bootstrap_witness.publicKey")
                val sigTok = parser.nextTokenBlocking() ?: throw CborException("Truncated bootstrap_witness.signature")
                val sigSlice = readOrSliceBytes(parser, sigTok, source, baseOffset, 64, "bootstrap_witness.signature")
                val ccTok = parser.nextTokenBlocking() ?: throw CborException("Truncated bootstrap_witness.chainCode")
                val ccSlice = readOrSliceBytes(parser, ccTok, source, baseOffset, 32, "bootstrap_witness.chainCode")
                val attrTok = parser.nextTokenBlocking() ?: throw CborException("Truncated bootstrap_witness.attributes")
                val attrSlice = readOrSliceBytes(parser, attrTok, source, baseOffset, null, "bootstrap_witness.attributes")
                requireArrayEnd(parser, "bootstrap_witness", 4)
                BootstrapWitnessKey(pkSlice, sigSlice, ccSlice, attrSlice, elemTag)
            },
        )

    private inline fun <T> streamCborSetAtCurrentToken(
        parser: CborParser,
        era: CardanoEra,
        nonEmpty: Boolean,
        strictSet: Boolean,
        elementReader: () -> T,
    ): CborSet<T> {
        val effectiveStrict = strictSet || era >= CardanoEra.DIJKSTRA
        val hasTag258 = openWitnessListOrSet(parser, era, isStrictSet = effectiveStrict)
        val containerLabel = if (effectiveStrict) "$era CborSet" else "$era witness list"
        val rejectDuplicates = effectiveStrict && era.rejectDuplicateSetElements

        if (!parser.isCurrentIndefinite && parser.currentLength <= 16L) {
            val declared = parser.currentLength.toInt()
            if (declared == 0) {
                requireArrayEnd(parser, containerLabel, 0)
                if (nonEmpty) {
                    throwEmptySetOrList(era, effectiveStrict)
                }
                return CborSet.empty(hasTag258)
            }
            if (declared == 1) {
                parser.nextTokenBlocking() ?: throw CborException("Truncated $containerLabel")
                val elem = elementReader()
                requireArrayEnd(parser, containerLabel, 1)
                return CborSet.singleton(elem, hasTag258)
            }
            val arr = arrayOfNulls<Any?>(declared)
            var uniqueCount = 0
            for (i in 0 until declared) {
                parser.nextTokenBlocking() ?: throw CborException("Truncated $containerLabel")
                val decoded = elementReader()
                var dup = false
                for (k in 0 until uniqueCount) {
                    if (arr[k] == decoded) {
                        if (rejectDuplicates) {
                            throw CborException("Duplicate decoded element in $era CborSet (Tag 258): $decoded")
                        }
                        dup = true
                        break
                    }
                }
                if (!dup) {
                    arr[uniqueCount++] = decoded
                }
            }
            requireArrayEnd(parser, containerLabel, declared)
            if (uniqueCount == 1) {
                @Suppress("UNCHECKED_CAST")
                return CborSet.singleton(arr[0] as T, hasTag258)
            }
            val finalArr = if (uniqueCount == arr.size) arr else arr.copyOf(uniqueCount)
            return CborSet.ofOwnedUniqueArray(finalArr, hasTag258)
        }
        val result = LinkedHashSet<T>(boundedCollectionCap(parser, 8))
        var rawCount = 0
        while (true) {
            val next = parser.nextTokenBlocking() ?: throw CborException("Truncated $containerLabel")
            if (next == CborTokenType.END_ARRAY) break
            rawCount++
            val decoded = elementReader()
            if (!result.add(decoded) && rejectDuplicates) {
                throw CborException("Duplicate decoded element in $era CborSet (Tag 258): $decoded")
            }
        }
        if (nonEmpty && rawCount == 0) {
            throwEmptySetOrList(era, effectiveStrict)
        }
        return CborSet.create(result, hasTag258 = hasTag258)
    }

    private fun throwEmptySetOrList(
        era: CardanoEra,
        effectiveStrict: Boolean,
    ): Nothing {
        if (effectiveStrict) {
            throw CborException("Cardano non-empty CborSet (#6.258([+ T])) must not be empty")
        }
        throw CborException("$era witness nonempty_list must not be empty")
    }

    private fun openWitnessListOrSet(
        parser: CborParser,
        era: CardanoEra,
        isStrictSet: Boolean,
    ): Boolean {
        val tok = parser.currentToken ?: throw CborException("Missing $era set/list")
        val hasTag258 =
            if (tok == CborTokenType.TAG) {
                val tagNum = parser.tagValue
                val innerTok = parser.nextTokenBlocking() ?: throw CborException("Truncated tagged $era set/list")
                if (innerTok == CborTokenType.TAG || tagNum != SET_TAG_ULONG) {
                    throw CborException("Expected CBOR Tag 258 (#6.258) for $era set/list, got tag=$tagNum")
                }
                if (!era.allowSetTag258) {
                    throw CborException("Cardano era $era forbids CBOR Tag 258 (#6.258) on CborSet")
                }
                true
            } else {
                if (isStrictSet && era.requireSetTag258) {
                    throw CborException("Cardano era $era requires CBOR Tag 258 (#6.258) on CborSet")
                }
                false
            }
        if (parser.currentToken != CborTokenType.START_ARRAY) {
            throw CborException("CborSet/list requires a CBOR array payload, got ${parser.currentToken}")
        }
        return hasTag258
    }

    // =========================================================================
    // Iterative Heap-Stack CardanoNativeScript Token Decoder (Depth > 10,772)
    // =========================================================================

    private const val MAX_POOLED_SCRIPT_STACK: Int = 16_384

    private class NativeScriptScratch {
        var inUse: Boolean = false
        var frameKinds: IntArray = IntArray(64)
        var frameChildStarts: IntArray = IntArray(64)
        var frameRequiredCounts: LongArray = LongArray(64)
        var frameOuterIndef: BooleanArray = BooleanArray(64)
        var frameScriptsIndef: BooleanArray = BooleanArray(64)
        var children: Array<CardanoNativeScript?> = arrayOfNulls(64)
        var childrenSize: Int = 0

        fun pushFrame(
            stackDepth: Int,
            kind: Int,
            outerIndef: Boolean,
            scriptsIndef: Boolean,
            requiredCount: Long = 0L,
        ): Int {
            if (stackDepth == frameKinds.size) {
                val newCap = frameKinds.size * 2
                frameKinds = frameKinds.copyOf(newCap)
                frameChildStarts = frameChildStarts.copyOf(newCap)
                frameRequiredCounts = frameRequiredCounts.copyOf(newCap)
                frameOuterIndef = frameOuterIndef.copyOf(newCap)
                frameScriptsIndef = frameScriptsIndef.copyOf(newCap)
            }
            frameKinds[stackDepth] = kind
            frameChildStarts[stackDepth] = childrenSize
            frameRequiredCounts[stackDepth] = requiredCount
            frameOuterIndef[stackDepth] = outerIndef
            frameScriptsIndef[stackDepth] = scriptsIndef
            return stackDepth + 1
        }

        fun pushChild(script: CardanoNativeScript) {
            if (childrenSize == children.size) {
                children = children.copyOf(children.size * 2)
            }
            children[childrenSize++] = script
        }

        fun popChildrenList(childStart: Int): List<CardanoNativeScript> {
            val childCount = childrenSize - childStart
            val result: List<CardanoNativeScript> =
                when (childCount) {
                    0 -> emptyList()
                    1 -> {
                        val c0 = children[childStart]!!
                        children[childStart] = null
                        java.util.List.of(c0)
                    }
                    2 -> {
                        val c0 = children[childStart]!!
                        val c1 = children[childStart + 1]!!
                        children[childStart] = null
                        children[childStart + 1] = null
                        java.util.List.of(c0, c1)
                    }
                    else -> {
                        @Suppress("UNCHECKED_CAST")
                        val slice = Arrays.copyOfRange(children, childStart, childrenSize) as Array<CardanoNativeScript>
                        Arrays.fill(children, childStart, childrenSize, null)
                        java.util.List.of(*slice)
                    }
                }
            childrenSize = childStart
            return result
        }

        fun release() {
            if (childrenSize > 0) {
                Arrays.fill(children, 0, childrenSize, null)
                childrenSize = 0
            }
            if (frameKinds.size > MAX_POOLED_SCRIPT_STACK) {
                frameKinds = IntArray(64)
                frameChildStarts = IntArray(64)
                frameRequiredCounts = LongArray(64)
                frameOuterIndef = BooleanArray(64)
                frameScriptsIndef = BooleanArray(64)
            }
            if (children.size > MAX_POOLED_SCRIPT_STACK) {
                children = arrayOfNulls(64)
            }
            inUse = false
        }
    }

    private val NATIVE_SCRIPT_SCRATCH_POOL = ThreadLocal.withInitial { NativeScriptScratch() }

    @JvmSynthetic
    internal fun streamNativeScriptAtCurrentToken(
        parser: CborParser,
        era: CardanoEra,
    ): CardanoNativeScript {
        var borrowedScratch: NativeScriptScratch? = null
        var stackDepth = 0
        try {
            while (true) {
                val curTok = parser.currentToken ?: throw CborException("Missing CardanoNativeScript")
                if (curTok == CborTokenType.TAG || parser.hasCurrentTag) {
                    throw CborException("CardanoNativeScript expected untagged CBOR array, got tag")
                }
                if (curTok != CborTokenType.START_ARRAY) {
                    throw CborException("CardanoNativeScript expected CBOR array, got $curTok")
                }
                val outerIndef = parser.isCurrentIndefinite
                val outerExpected = parser.currentLength
                if (!outerIndef && (outerExpected < 2L || outerExpected > 3L)) {
                    throw CborException("CardanoNativeScript expected array size in 2..3, got $outerExpected")
                }

                parser.nextTokenBlocking() ?: throw CborException("Truncated CardanoNativeScript.tag")
                val tagU64 = requireUintULongAtCurrentToken(parser, "CardanoNativeScript.tag")
                if (tagU64 > 6uL) {
                    throw CborException("Invalid CardanoNativeScript tag $tagU64")
                }
                val tag = tagU64.toInt()

                var completed: CardanoNativeScript =
                    when (tag) {
                        0 -> {
                            if (!outerIndef && outerExpected != 2L) {
                                throw CborException("script_pubkey expected 2 elements, got $outerExpected")
                            }
                            parser.nextTokenBlocking() ?: throw CborException("Truncated script_pubkey.addrKeyHash")
                            val keyHash = readBytesAtCurrentToken(parser, "script_pubkey.addrKeyHash", expectedSize = 28)
                            requireArrayEnd(parser, "script_pubkey", 2)
                            CardanoNativeScript.PubKey.trusted(keyHash, outerIndef)
                        }
                        1, 2 -> {
                            val ctx = if (tag == 1) "script_all" else "script_any"
                            if (!outerIndef && outerExpected != 2L) {
                                throw CborException("$ctx expected 2 elements, got $outerExpected")
                            }
                            val childrenTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $ctx.scripts")
                            if (childrenTok == CborTokenType.TAG || parser.hasCurrentTag) {
                                throw CborException("$ctx.scripts expected untagged CBOR array, got tag")
                            }
                            if (childrenTok != CborTokenType.START_ARRAY) {
                                throw CborException("$ctx.scripts expected CBOR array, got $childrenTok")
                            }
                            val scriptsIndef = parser.isCurrentIndefinite
                            val firstChildTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $ctx.scripts")
                            if (firstChildTok == CborTokenType.END_ARRAY) {
                                requireArrayEnd(parser, ctx, 2)
                                if (tag == 1) {
                                    CardanoNativeScript.All.trusted(emptyList(), outerIndef, scriptsIndef)
                                } else {
                                    CardanoNativeScript.AnyScript.trusted(emptyList(), outerIndef, scriptsIndef)
                                }
                            } else {
                                val scratch = borrowedScratch ?: acquireNativeScriptScratch().also { borrowedScratch = it }
                                stackDepth = scratch.pushFrame(stackDepth, tag, outerIndef, scriptsIndef)
                                continue
                            }
                        }
                        3 -> {
                            if (!outerIndef && outerExpected != 3L) {
                                throw CborException("script_n_of_k expected 3 elements, got $outerExpected")
                            }
                            val nTok = parser.nextTokenBlocking() ?: throw CborException("Truncated script_n_of_k.n")
                            if (nTok == CborTokenType.TAG || parser.hasCurrentTag) {
                                throw CborException("script_n_of_k.n expected untagged int64, got tag")
                            }
                            val nVal =
                                if (era < CardanoEra.DIJKSTRA) {
                                    if (nTok != CborTokenType.UNSIGNED_INTEGER || parser.ulongValue > Long.MAX_VALUE.toULong()) {
                                        throw CborException("script_n_of_k.n in $era must be non-negative uint (0..${Long.MAX_VALUE}), got $nTok")
                                    }
                                    parser.ulongValue.toLong()
                                } else {
                                    if ((nTok != CborTokenType.UNSIGNED_INTEGER && nTok != CborTokenType.NEGATIVE_INTEGER) ||
                                        parser.ulongValue > Long.MAX_VALUE.toULong()
                                    ) {
                                        throw CborException("script_n_of_k.n must be int64, got $nTok")
                                    }
                                    parser.longValue
                                }
                            val childrenTok = parser.nextTokenBlocking() ?: throw CborException("Truncated script_n_of_k.scripts")
                            if (childrenTok == CborTokenType.TAG || parser.hasCurrentTag) {
                                throw CborException("script_n_of_k.scripts expected untagged CBOR array, got tag")
                            }
                            if (childrenTok != CborTokenType.START_ARRAY) {
                                throw CborException("script_n_of_k.scripts expected CBOR array, got $childrenTok")
                            }
                            val scriptsIndef = parser.isCurrentIndefinite
                            val firstChildTok = parser.nextTokenBlocking() ?: throw CborException("Truncated script_n_of_k.scripts")
                            if (firstChildTok == CborTokenType.END_ARRAY) {
                                requireArrayEnd(parser, "script_n_of_k", 3)
                                CardanoNativeScript.NOfK.trusted(nVal, emptyList(), outerIndef, scriptsIndef)
                            } else {
                                val scratch = borrowedScratch ?: acquireNativeScriptScratch().also { borrowedScratch = it }
                                stackDepth = scratch.pushFrame(stackDepth, 3, outerIndef, scriptsIndef, nVal)
                                continue
                            }
                        }
                        4 -> {
                            if (era < CardanoEra.ALLEGRA) {
                                throw CborException("script_invalid_before (tag 4) requires ALLEGRA or later era, got $era")
                            }
                            if (!outerIndef && outerExpected != 2L) {
                                throw CborException("script_invalid_before expected 2 elements, got $outerExpected")
                            }
                            parser.nextTokenBlocking() ?: throw CborException("Truncated script_invalid_before.slot")
                            val slot = requireUintAtCurrentToken(parser, "script_invalid_before.slot")
                            requireArrayEnd(parser, "script_invalid_before", 2)
                            CardanoNativeScript.InvalidBefore.trusted(slot, outerIndef)
                        }
                        5 -> {
                            if (era < CardanoEra.ALLEGRA) {
                                throw CborException("script_invalid_hereafter (tag 5) requires ALLEGRA or later era, got $era")
                            }
                            if (!outerIndef && outerExpected != 2L) {
                                throw CborException("script_invalid_hereafter expected 2 elements, got $outerExpected")
                            }
                            parser.nextTokenBlocking() ?: throw CborException("Truncated script_invalid_hereafter.slot")
                            val slot = requireUintAtCurrentToken(parser, "script_invalid_hereafter.slot")
                            requireArrayEnd(parser, "script_invalid_hereafter", 2)
                            CardanoNativeScript.InvalidHereafter.trusted(slot, outerIndef)
                        }
                        else -> {
                            if (era < CardanoEra.DIJKSTRA) {
                                throw CborException("script_require_guard (tag 6) requires DIJKSTRA era, got $era")
                            }
                            if (!outerIndef && outerExpected != 2L) {
                                throw CborException("script_require_guard expected 2 elements, got $outerExpected")
                            }
                            parser.nextTokenBlocking() ?: throw CborException("Truncated script_require_guard.credential")
                            val cred = streamCredentialAtCurrentToken(parser)
                            requireArrayEnd(parser, "script_require_guard", 2)
                            CardanoNativeScript.RequireGuard.trusted(cred, outerIndef)
                        }
                    }

                while (true) {
                    if (stackDepth == 0) return completed
                    val topIdx = stackDepth - 1
                    val scratch = borrowedScratch!!
                    scratch.pushChild(completed)
                    val nextChildOrEnd =
                        parser.nextTokenBlocking()
                            ?: throw CborException("Truncated native_script children", offset = parser.streamOffset)
                    if (nextChildOrEnd != CborTokenType.END_ARRAY) {
                        break
                    }
                    val kind = scratch.frameKinds[topIdx]
                    val childStart = scratch.frameChildStarts[topIdx]
                    val fOuterIndef = scratch.frameOuterIndef[topIdx]
                    val fScriptsIndef = scratch.frameScriptsIndef[topIdx]
                    val outerArity = if (kind == 3) 3 else 2
                    requireArrayEnd(parser, "CardanoNativeScript", outerArity)
                    stackDepth = topIdx
                    val ownedChildren = scratch.popChildrenList(childStart)
                    completed =
                        when (kind) {
                            1 -> CardanoNativeScript.All.trusted(ownedChildren, fOuterIndef, fScriptsIndef)
                            2 -> CardanoNativeScript.AnyScript.trusted(ownedChildren, fOuterIndef, fScriptsIndef)
                            else -> CardanoNativeScript.NOfK.trusted(scratch.frameRequiredCounts[topIdx], ownedChildren, fOuterIndef, fScriptsIndef)
                        }
                }
            }
        } finally {
            borrowedScratch?.release()
        }
    }

    @JvmSynthetic
    internal fun decodeNativeScriptBytes(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig = era.readerDecoderConfig,
        maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        requireFullInput: Boolean = true,
    ): CardanoNativeScript =
        executeBytesDecode(bytes, requireFullInput, maxMessageBytes, "$era CardanoNativeScript") { source, offset, len, consumed ->
            decodeNativeScriptSlice(source, offset, len, era, config, maxMessageBytes, requireFullInput, consumed)
        }

    @JvmSynthetic
    internal fun decodeNativeScriptBuffer(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig = era.readerDecoderConfig,
        maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        requireFullInput: Boolean = true,
    ): CardanoNativeScript =
        executeBufferDecode(buffer, requireFullInput, maxMessageBytes, "$era CardanoNativeScript") { source, offset, len, consumed ->
            decodeNativeScriptSlice(source, offset, len, era, config, maxMessageBytes, requireFullInput, consumed)
        }

    private fun decodeNativeScriptSlice(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        era: CardanoEra,
        config: CborDecoderConfig,
        maxMessageBytes: Long,
        requireFullInput: Boolean,
        consumedOut: ConsumedHolder,
    ): CardanoNativeScript {
        val effectiveConfig = KeepRaw.constrainMaxMessageBytes(config, maxMessageBytes)
        return withBorrowedSourceParser(source, offset, length, effectiveConfig) { parser ->
            parser.nextTokenBlocking() ?: throw CborException("Empty $era CardanoNativeScript", offset = 0L)
            val script = streamNativeScriptAtCurrentToken(parser, era)
            val scriptLen = parser.streamOffset
            if (requireFullInput) {
                requireNoTrailingTokens(parser, "$era CardanoNativeScript")
            }
            consumedOut.bytesConsumed = scriptLen
            script
        }
    }

    @JvmSynthetic
    internal fun readNativeScriptFromBlocking(
        parser: CborParser,
        era: CardanoEra,
    ): CardanoNativeScript {
        parser.nextTokenBlocking() ?: throw CborException("Empty $era CardanoNativeScript", offset = parser.streamOffset)
        return streamNativeScriptAtCurrentToken(parser, era)
    }

    @JvmSynthetic
    internal suspend fun readNativeScriptFromSuspend(
        parser: CborParser,
        era: CardanoEra,
    ): CardanoNativeScript {
        parser.nextToken() ?: throw CborException("Empty $era CardanoNativeScript", offset = parser.streamOffset)
        val scratch = NativeScriptScratch()
        var stackDepth = 0
        while (true) {
            val curTok = parser.currentToken ?: throw CborException("Missing CardanoNativeScript")
            if (curTok == CborTokenType.TAG || parser.hasCurrentTag) {
                throw CborException("CardanoNativeScript expected untagged CBOR array, got tag")
            }
            if (curTok != CborTokenType.START_ARRAY) {
                throw CborException("CardanoNativeScript expected CBOR array, got $curTok")
            }
            val outerIndef = parser.isCurrentIndefinite
            val outerExpected = parser.currentLength
            if (!outerIndef && (outerExpected < 2L || outerExpected > 3L)) {
                throw CborException("CardanoNativeScript expected array size in 2..3, got $outerExpected")
            }

            val tagTok = parser.nextToken() ?: throw CborException("Truncated CardanoNativeScript.tag")
            if (tagTok != CborTokenType.UNSIGNED_INTEGER || parser.hasCurrentTag) {
                throw CborException("CardanoNativeScript.tag expected untagged unsigned integer, got $tagTok")
            }
            val tagU64 = parser.ulongValue
            if (tagU64 > 6uL) {
                throw CborException("Invalid CardanoNativeScript tag $tagU64")
            }
            val tag = tagU64.toInt()

            var completed: CardanoNativeScript =
                when (tag) {
                    0 -> {
                        if (!outerIndef && outerExpected != 2L) {
                            throw CborException("script_pubkey expected 2 elements, got $outerExpected")
                        }
                        parser.nextToken() ?: throw CborException("Truncated script_pubkey.addrKeyHash")
                        val keyHash = readBytesAtCurrentTokenSuspend(parser, "script_pubkey.addrKeyHash", expectedSize = 28)
                        requireArrayEndSuspend(parser, "script_pubkey", 2)
                        CardanoNativeScript.PubKey.trusted(keyHash, outerIndef)
                    }
                    1, 2 -> {
                        val ctx = if (tag == 1) "script_all" else "script_any"
                        if (!outerIndef && outerExpected != 2L) {
                            throw CborException("$ctx expected 2 elements, got $outerExpected")
                        }
                        val childrenTok = parser.nextToken() ?: throw CborException("Truncated $ctx.scripts")
                        if (childrenTok == CborTokenType.TAG || parser.hasCurrentTag) {
                            throw CborException("$ctx.scripts expected untagged CBOR array, got tag")
                        }
                        if (childrenTok != CborTokenType.START_ARRAY) {
                            throw CborException("$ctx.scripts expected CBOR array, got $childrenTok")
                        }
                        val scriptsIndef = parser.isCurrentIndefinite
                        val firstChildTok = parser.nextToken() ?: throw CborException("Truncated $ctx.scripts")
                        if (firstChildTok == CborTokenType.END_ARRAY) {
                            requireArrayEndSuspend(parser, ctx, 2)
                            if (tag == 1) {
                                CardanoNativeScript.All.trusted(emptyList(), outerIndef, scriptsIndef)
                            } else {
                                CardanoNativeScript.AnyScript.trusted(emptyList(), outerIndef, scriptsIndef)
                            }
                        } else {
                            stackDepth = scratch.pushFrame(stackDepth, tag, outerIndef, scriptsIndef)
                            continue
                        }
                    }
                    3 -> {
                        if (!outerIndef && outerExpected != 3L) {
                            throw CborException("script_n_of_k expected 3 elements, got $outerExpected")
                        }
                        val nTok = parser.nextToken() ?: throw CborException("Truncated script_n_of_k.n")
                        if (nTok == CborTokenType.TAG || parser.hasCurrentTag) {
                            throw CborException("script_n_of_k.n expected untagged int64, got tag")
                        }
                        val nVal =
                            if (era < CardanoEra.DIJKSTRA) {
                                if (nTok != CborTokenType.UNSIGNED_INTEGER || parser.ulongValue > Long.MAX_VALUE.toULong()) {
                                    throw CborException("script_n_of_k.n in $era must be non-negative uint (0..${Long.MAX_VALUE}), got $nTok")
                                }
                                parser.ulongValue.toLong()
                            } else {
                                if ((nTok != CborTokenType.UNSIGNED_INTEGER && nTok != CborTokenType.NEGATIVE_INTEGER) ||
                                    parser.ulongValue > Long.MAX_VALUE.toULong()
                                ) {
                                    throw CborException("script_n_of_k.n must be int64, got $nTok")
                                }
                                parser.longValue
                            }
                        val childrenTok = parser.nextToken() ?: throw CborException("Truncated script_n_of_k.scripts")
                        if (childrenTok == CborTokenType.TAG || parser.hasCurrentTag) {
                            throw CborException("script_n_of_k.scripts expected untagged CBOR array, got tag")
                        }
                        if (childrenTok != CborTokenType.START_ARRAY) {
                            throw CborException("script_n_of_k.scripts expected CBOR array, got $childrenTok")
                        }
                        val scriptsIndef = parser.isCurrentIndefinite
                        val firstChildTok = parser.nextToken() ?: throw CborException("Truncated script_n_of_k.scripts")
                        if (firstChildTok == CborTokenType.END_ARRAY) {
                            requireArrayEndSuspend(parser, "script_n_of_k", 3)
                            CardanoNativeScript.NOfK.trusted(nVal, emptyList(), outerIndef, scriptsIndef)
                        } else {
                            stackDepth = scratch.pushFrame(stackDepth, 3, outerIndef, scriptsIndef, nVal)
                            continue
                        }
                    }
                    4 -> {
                        if (era < CardanoEra.ALLEGRA) {
                            throw CborException("script_invalid_before (tag 4) requires ALLEGRA or later era, got $era")
                        }
                        if (!outerIndef && outerExpected != 2L) {
                            throw CborException("script_invalid_before expected 2 elements, got $outerExpected")
                        }
                        val slotTok = parser.nextToken() ?: throw CborException("Truncated script_invalid_before.slot")
                        if (slotTok != CborTokenType.UNSIGNED_INTEGER || parser.hasCurrentTag) {
                            throw CborException("script_invalid_before.slot expected untagged uint64, got $slotTok")
                        }
                        val slot = parser.ulongValue.toLong()
                        requireArrayEndSuspend(parser, "script_invalid_before", 2)
                        CardanoNativeScript.InvalidBefore.trusted(slot, outerIndef)
                    }
                    5 -> {
                        if (era < CardanoEra.ALLEGRA) {
                            throw CborException("script_invalid_hereafter (tag 5) requires ALLEGRA or later era, got $era")
                        }
                        if (!outerIndef && outerExpected != 2L) {
                            throw CborException("script_invalid_hereafter expected 2 elements, got $outerExpected")
                        }
                        val slotTok = parser.nextToken() ?: throw CborException("Truncated script_invalid_hereafter.slot")
                        if (slotTok != CborTokenType.UNSIGNED_INTEGER || parser.hasCurrentTag) {
                            throw CborException("script_invalid_hereafter.slot expected untagged uint64, got $slotTok")
                        }
                        val slot = parser.ulongValue.toLong()
                        requireArrayEndSuspend(parser, "script_invalid_hereafter", 2)
                        CardanoNativeScript.InvalidHereafter.trusted(slot, outerIndef)
                    }
                    else -> {
                        if (era < CardanoEra.DIJKSTRA) {
                            throw CborException("script_require_guard (tag 6) requires DIJKSTRA era, got $era")
                        }
                        if (!outerIndef && outerExpected != 2L) {
                            throw CborException("script_require_guard expected 2 elements, got $outerExpected")
                        }
                        val credTok = parser.nextToken() ?: throw CborException("Truncated script_require_guard.credential")
                        if (credTok != CborTokenType.START_ARRAY || parser.hasCurrentTag || (!parser.isCurrentIndefinite && parser.currentLength != 2L)) {
                            throw CborException("CardanoCredential expected 2-element untagged CBOR array, got $credTok")
                        }
                        val cTagTok = parser.nextToken() ?: throw CborException("Truncated CardanoCredential.tag")
                        if (cTagTok != CborTokenType.UNSIGNED_INTEGER || parser.hasCurrentTag) {
                            throw CborException("CardanoCredential.tag expected untagged uint, got $cTagTok")
                        }
                        val credTag = parser.ulongValue
                        if (credTag > 1uL) {
                            throw CborException("Invalid CardanoCredential tag $credTag (expected 0 or 1)")
                        }
                        parser.nextToken() ?: throw CborException("Truncated CardanoCredential.hash")
                        val hash = readBytesAtCurrentTokenSuspend(parser, "CardanoCredential.hash", expectedSize = 28)
                        requireArrayEndSuspend(parser, "CardanoCredential", 2)
                        requireArrayEndSuspend(parser, "script_require_guard", 2)
                        val cred =
                            if (credTag == 0uL) {
                                CardanoCredential.KeyHash.trusted(hash)
                            } else {
                                CardanoCredential.ScriptHash.trusted(hash)
                            }
                        CardanoNativeScript.RequireGuard.trusted(cred, outerIndef)
                    }
                }

            while (true) {
                if (stackDepth == 0) return completed
                val topIdx = stackDepth - 1
                scratch.pushChild(completed)
                val nextChildOrEnd =
                    parser.nextToken()
                        ?: throw CborException("Truncated native_script children", offset = parser.streamOffset)
                if (nextChildOrEnd != CborTokenType.END_ARRAY) {
                    break
                }
                val kind = scratch.frameKinds[topIdx]
                val childStart = scratch.frameChildStarts[topIdx]
                val fOuterIndef = scratch.frameOuterIndef[topIdx]
                val fScriptsIndef = scratch.frameScriptsIndef[topIdx]
                val outerArity = if (kind == 3) 3 else 2
                requireArrayEndSuspend(parser, "CardanoNativeScript", outerArity)
                stackDepth = topIdx
                val ownedChildren = scratch.popChildrenList(childStart)
                completed =
                    when (kind) {
                        1 -> CardanoNativeScript.All.trusted(ownedChildren, fOuterIndef, fScriptsIndef)
                        2 -> CardanoNativeScript.AnyScript.trusted(ownedChildren, fOuterIndef, fScriptsIndef)
                        else -> CardanoNativeScript.NOfK.trusted(scratch.frameRequiredCounts[topIdx], ownedChildren, fOuterIndef, fScriptsIndef)
                    }
            }
        }
    }

    private suspend fun readBytesAtCurrentTokenSuspend(
        parser: CborParser,
        context: String,
        expectedSize: Int? = null,
    ): ByteArray {
        val cur = parser.currentToken ?: throw CborException("Missing $context")
        if (cur == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("$context expected untagged CBOR byte string, got tag")
        }
        if (cur != CborTokenType.BYTE_STRING && cur != CborTokenType.START_INDEFINITE_BYTE_STRING) {
            throw CborException("$context expected CBOR byte string, got $cur")
        }
        if (expectedSize != null && cur == CborTokenType.BYTE_STRING && parser.currentLength != expectedSize.toLong()) {
            val actual = parser.currentLength
            parser.skipChildren()
            throw CborException("$context expected $expectedSize bytes, got $actual")
        }
        val out = parser.readBytes()
        if (expectedSize != null) {
            checkHashSize(out, expectedSize, context)
        }
        return out
    }

    private suspend fun requireArrayEndSuspend(
        parser: CborParser,
        context: String,
        expectedElements: Int,
    ) {
        val endTok = parser.nextToken() ?: throw CborException("Truncated $context", offset = parser.streamOffset)
        if (endTok != CborTokenType.END_ARRAY) {
            throw CborException("$context expected $expectedElements elements before END_ARRAY, got extra token $endTok")
        }
    }

    private fun acquireNativeScriptScratch(): NativeScriptScratch {
        val candidate = NATIVE_SCRIPT_SCRATCH_POOL.get()
        val scratch = if (!candidate.inUse) candidate else NativeScriptScratch()
        scratch.inUse = true
        return scratch
    }

    private fun streamCredentialAtCurrentToken(parser: CborParser): CardanoCredential {
        val tok = parser.currentToken ?: throw CborException("Missing CardanoCredential")
        requireUntaggedFixedArrayStart(parser, tok, 2, "CardanoCredential")
        parser.nextTokenBlocking() ?: throw CborException("Truncated CardanoCredential.tag")
        val credTag = requireBoundedIntAtCurrentToken(parser, 0, 1, "CardanoCredential.tag")
        parser.nextTokenBlocking() ?: throw CborException("Truncated CardanoCredential.hash")
        val hash = readBytesAtCurrentToken(parser, "CardanoCredential.hash", expectedSize = 28)
        requireArrayEnd(parser, "CardanoCredential", 2)
        return when (credTag) {
            0 -> CardanoCredential.KeyHash.trusted(hash)
            else -> CardanoCredential.ScriptHash.trusted(hash)
        }
    }

    // =========================================================================
    // Redeemers & AuxiliaryData Streaming
    // =========================================================================

    private fun streamRedeemersAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): Pair<List<CardanoRedeemer>, List<KeepRaw<CardanoRedeemer>>> {
        val tok = parser.currentToken ?: throw CborException("Missing redeemers")
        if (tok == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("Expected untagged CBOR map or array for redeemers, got tag")
        }
        return when (tok) {
            CborTokenType.START_MAP -> {
                if (era < CardanoEra.CONWAY) {
                    throw CborException("Map-encoded redeemers require CONWAY or DIJKSTRA era, got $era")
                }
                val cap = boundedCollectionCap(parser, 4)
                val dupPolicy = config.duplicateMapKeyPolicy
                val byPointer = LinkedHashMap<Pair<RedeemerTag, Long>, Pair<CardanoRedeemer, KeepRaw<CardanoRedeemer>>>(cap)
                while (true) {
                    val keyTok = parser.nextTokenBlocking() ?: throw CborException("Truncated redeemers map")
                    if (keyTok == CborTokenType.END_MAP) break
                    requireUntaggedFixedArrayStart(parser, keyTok, 2, "redeemer_key")
                    val pointer = streamRedeemerPointerFields(parser, era)
                    requireArrayEnd(parser, "redeemer_key", 2)

                    val (rTag, rIdx) = pointer
                    val alreadySeen = byPointer.containsKey(pointer)
                    val valTok = parser.nextTokenBlocking() ?: throw CborException("Truncated redeemer_value")
                    if (alreadySeen) {
                        when (dupPolicy) {
                            DuplicateMapKeyPolicy.REJECT, DuplicateMapKeyPolicy.KEEP_ALL ->
                                throw CborException("Duplicate redeemer pointer ($rTag, $rIdx) in $era redeemers map")
                            DuplicateMapKeyPolicy.KEEP_FIRST -> {
                                skipAndValidateLedgerValue(parser, source, baseOffset, config, era.allowSetTag258, "$era redeemers map")
                                continue
                            }
                            DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> {
                                throw CborException("Duplicate redeemer pointer ($rTag, $rIdx) in $era redeemers map")
                            }
                        }
                    }

                    val valStart = baseOffset + parser.currentOffset
                    requireUntaggedFixedArrayStart(parser, valTok, 2, "redeemer_value")
                    val redeemer = streamRedeemerPayloadFields(parser, era, rTag, rIdx)
                    requireArrayEnd(parser, "redeemer_value", 2)
                    val valEnd = baseOffset + parser.streamOffset
                    val kr = KeepRaw.trustedFromOwnedBytes(redeemer, source.copyCheckedSlice(valStart, valEnd))
                    byPointer[pointer] = redeemer to kr
                }
                if (byPointer.isEmpty()) {
                    throw CborException("$era redeemers map must be non-empty")
                }
                val redeemersOut = ArrayList<CardanoRedeemer>(byPointer.size)
                val rawOut = ArrayList<KeepRaw<CardanoRedeemer>>(byPointer.size)
                for ((r, kr) in byPointer.values) {
                    redeemersOut.add(r)
                    rawOut.add(kr)
                }
                redeemersOut to Collections.unmodifiableList(rawOut)
            }
            CborTokenType.START_ARRAY -> {
                if (era >= CardanoEra.DIJKSTRA) {
                    throw CborException("Dijkstra redeemers must use map format; flat array format was removed in dijkstra.cddl")
                }
                val cap = boundedCollectionCap(parser, 4)
                val out = ArrayList<CardanoRedeemer>(cap)
                val rawOut = ArrayList<KeepRaw<CardanoRedeemer>>(cap)
                while (true) {
                    val elemTok = parser.nextTokenBlocking() ?: throw CborException("Truncated redeemers array")
                    if (elemTok == CborTokenType.END_ARRAY) break
                    val elemStart = baseOffset + parser.currentOffset
                    requireUntaggedFixedArrayStart(parser, elemTok, 4, "redeemer")
                    val (rTag, rIdx) = streamRedeemerPointerFields(parser, era)
                    val redeemer = streamRedeemerPayloadFields(parser, era, rTag, rIdx)
                    requireArrayEnd(parser, "redeemer", 4)
                    val elemEnd = baseOffset + parser.streamOffset
                    val kr = KeepRaw.trustedFromOwnedBytes(redeemer, source.copyCheckedSlice(elemStart, elemEnd))
                    out.add(redeemer)
                    rawOut.add(kr)
                }
                if (era == CardanoEra.CONWAY && out.isEmpty()) {
                    throw CborException("Conway redeemers array must be non-empty")
                }
                out to (if (rawOut.isEmpty()) emptyList() else Collections.unmodifiableList(rawOut))
            }
            else -> throw CborException("Expected CBOR map or array for redeemers, got $tok")
        }
    }

    private fun streamRedeemerPointerFields(
        parser: CborParser,
        era: CardanoEra,
    ): Pair<RedeemerTag, Long> {
        parser.nextTokenBlocking() ?: throw CborException("Truncated redeemer.tag")
        val rTag = RedeemerTag.fromTagId(requireBoundedIntAtCurrentToken(parser, 0, 6, "redeemer.tag"), era)
        parser.nextTokenBlocking() ?: throw CborException("Truncated redeemer.index")
        val rIdx = requireUint32AtCurrentToken(parser, "redeemer.index")
        return rTag to rIdx
    }

    private fun streamRedeemerPayloadFields(
        parser: CborParser,
        era: CardanoEra,
        rTag: RedeemerTag,
        rIdx: Long,
    ): CardanoRedeemer {
        parser.nextTokenBlocking() ?: throw CborException("Truncated redeemer.data")
        val pData = PlutusData.readCurrentFromBlocking(parser, era)
        val unitsTok = parser.nextTokenBlocking() ?: throw CborException("Truncated redeemer.exUnits")
        val units = streamExUnitsAtCurrentToken(parser, unitsTok)
        return CardanoRedeemer(rTag, rIdx, pData, units)
    }

    private fun streamExUnitsAtCurrentToken(
        parser: CborParser,
        tok: CborTokenType,
    ): ExUnits {
        requireUntaggedFixedArrayStart(parser, tok, 2, "ExUnits")
        parser.nextTokenBlocking() ?: throw CborException("Truncated ExUnits.mem")
        val mem = requireInt64NonNegativeAtCurrentToken(parser, "ExUnits.mem")
        parser.nextTokenBlocking() ?: throw CborException("Truncated ExUnits.steps")
        val steps = requireInt64NonNegativeAtCurrentToken(parser, "ExUnits.steps")
        requireArrayEnd(parser, "ExUnits", 2)
        return ExUnits(mem, steps)
    }

    private fun streamAuxiliaryDataAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): CardanoAuxiliaryData {
        val tok = parser.currentToken ?: throw CborException("Missing auxiliary_data")
        val dupPolicy = config.duplicateMapKeyPolicy
        if (tok == CborTokenType.TAG) {
            val tagNum = parser.tagValue
            val innerTok = parser.nextTokenBlocking() ?: throw CborException("Truncated tagged auxiliary_data")
            if (innerTok == CborTokenType.TAG || tagNum != AUX_MAP_TAG_ULONG) {
                throw CborException("Unexpected CBOR tag on auxiliary_data: $tagNum (expected #6.259)")
            }
            if (era < CardanoEra.ALONZO) {
                throw CborException("auxiliary_data_map (#6.259) requires ALONZO or later era, got $era")
            }
            if (innerTok != CborTokenType.START_MAP) {
                throw CborException("auxiliary_data_map (#6.259) must wrap a CBOR map")
            }
            var metadata: CborMap? = null
            var nativeScripts: List<CardanoNativeScript> = emptyList()
            var rawNativeScripts: List<KeepRaw<CardanoNativeScript>> = emptyList()
            var v1 = 0
            var v2 = 0
            var v3 = 0
            var v4 = 0
            var seenMask = 0
            var seenUnknownKeys: HashSet<CborDataItem>? = null

            while (true) {
                val keyTok = parser.nextTokenBlocking() ?: throw CborException("Truncated auxiliary_data_map")
                if (keyTok == CborTokenType.END_MAP) break
                if (keyTok == CborTokenType.TAG || parser.hasCurrentTag) {
                    val badTag = parser.tagValue
                    val keyOffset = parser.currentOffset
                    parser.skipChildrenBlocking()
                    parser.nextTokenBlocking()
                        ?: throw CborException("Truncated auxiliary_data_map value", offset = parser.streamOffset)
                    throw CborException("Unexpected CBOR tag #$badTag on auxiliary_data_map key", offset = keyOffset)
                }
                if (keyTok != CborTokenType.UNSIGNED_INTEGER || parser.ulongValue > 5uL) {
                    if (dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                        val unknownKey = parser.readCurrentDetachedDataItemBlocking()
                        CardanoLedgerValidation.validateAstLedgerTagsRecursively(
                            unknownKey,
                            "auxiliary_data_map.unknownKey",
                            allowSetTag258 = era.allowSetTag258,
                        )
                        val seen = seenUnknownKeys ?: HashSet<CborDataItem>().also { seenUnknownKeys = it }
                        if (!seen.add(unknownKey)) {
                            throw CborException("Duplicate key $unknownKey in $era auxiliary_data_map")
                        }
                    } else {
                        skipAndValidateLedgerValue(parser, source, baseOffset, config, era.allowSetTag258, "auxiliary_data_map.unknownKey")
                    }
                    parser.nextTokenBlocking() ?: throw CborException("Truncated auxiliary_data_map value")
                    skipAndValidateRawExtensionValue(parser, source, baseOffset, config)
                    continue
                }
                val k = parser.ulongValue.toInt()
                val bit = 1 shl k
                val alreadySeen = (seenMask and bit) != 0
                val valTok = parser.nextTokenBlocking() ?: throw CborException("Truncated auxiliary_data_map[$k]")
                if (alreadySeen) {
                    when (dupPolicy) {
                        DuplicateMapKeyPolicy.REJECT ->
                            throw CborException("Duplicate key $k in $era auxiliary_data_map")
                        DuplicateMapKeyPolicy.KEEP_FIRST -> {
                            skipAndValidateLedgerValue(parser, source, baseOffset, config, era.allowSetTag258, "$era auxiliary_data_map")
                            continue
                        }
                        DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST, DuplicateMapKeyPolicy.KEEP_ALL -> Unit
                    }
                }
                seenMask = seenMask or bit

                when (k) {
                    0 -> {
                        val detached = parser.readCurrentDetachedDataItemBlocking()
                        val metaMap = requireMap(detached, "auxiliary_data_map.metadata")
                        CardanoLedgerValidation.enforceAstDuplicateKeysRecursively(metaMap, dupPolicy, "auxiliary_data_map.metadata")
                        metadata =
                            if (dupPolicy != DuplicateMapKeyPolicy.KEEP_ALL && metaMap.entryPairs.size != metaMap.size) {
                                CardanoLedgerValidation.normalizeMapAstDuplicates(metaMap, dupPolicy)
                            } else {
                                metaMap
                            }
                    }
                    1 -> {
                        val parsed = streamNativeScriptListAtCurrentToken(parser, source, baseOffset, valTok, era, "auxiliary_data_map.native_scripts")
                        nativeScripts = parsed.first
                        rawNativeScripts = parsed.second
                    }
                    2 -> v1 = streamCountByteScriptsAtCurrentToken(parser, valTok, "auxiliary_data_map.plutus_v1_scripts")
                    3 -> v2 = streamCountByteScriptsAtCurrentToken(parser, valTok, "auxiliary_data_map.plutus_v2_scripts")
                    4 -> {
                        if (era < CardanoEra.CONWAY) {
                            throw CborException("auxiliary_data_map key 4 (Plutus V3) requires CONWAY+")
                        }
                        v3 = streamCountByteScriptsAtCurrentToken(parser, valTok, "auxiliary_data_map.plutus_v3_scripts")
                    }
                    5 -> {
                        if (era < CardanoEra.DIJKSTRA) {
                            throw CborException("auxiliary_data_map key 5 (Plutus V4) requires DIJKSTRA")
                        }
                        v4 = streamCountByteScriptsAtCurrentToken(parser, valTok, "auxiliary_data_map.plutus_v4_scripts")
                    }
                }
            }
            return CardanoAuxiliaryData.trusted(metadata, nativeScripts, v1, v2, v3, v4, rawNativeScripts)
        }

        return when (tok) {
            CborTokenType.START_MAP -> {
                val detached = parser.readCurrentDetachedDataItemBlocking() as CborMap
                CardanoLedgerValidation.enforceAstDuplicateKeysRecursively(detached, dupPolicy, "auxiliary_data.metadata")
                val normalized =
                    if (dupPolicy != DuplicateMapKeyPolicy.KEEP_ALL && detached.entryPairs.size != detached.size) {
                        CardanoLedgerValidation.normalizeMapAstDuplicates(detached, dupPolicy)
                    } else {
                        detached
                    }
                CardanoAuxiliaryData(metadata = normalized)
            }
            CborTokenType.START_ARRAY -> {
                if (era < CardanoEra.ALLEGRA) {
                    throw CborException("auxiliary_data_array requires ALLEGRA or later era, got $era")
                }
                if (!parser.isCurrentIndefinite && parser.currentLength != 2L) {
                    throw CborException("auxiliary_data_array expected array size in 2..2, got ${parser.currentLength}")
                }
                val metaTok = parser.nextTokenBlocking() ?: throw CborException("Truncated auxiliary_data_array[0]")
                val meta =
                    if (isUntaggedNullAtCurrentToken(parser, metaTok)) {
                        null
                    } else {
                        val detached = parser.readCurrentDetachedDataItemBlocking()
                        val metaMap = requireMap(detached, "auxiliary_data_array[0]")
                        CardanoLedgerValidation.enforceAstDuplicateKeysRecursively(metaMap, dupPolicy, "auxiliary_data_array.metadata")
                        if (dupPolicy != DuplicateMapKeyPolicy.KEEP_ALL && metaMap.entryPairs.size != metaMap.size) {
                            CardanoLedgerValidation.normalizeMapAstDuplicates(metaMap, dupPolicy)
                        } else {
                            metaMap
                        }
                    }
                val scriptsTok = parser.nextTokenBlocking() ?: throw CborException("Truncated auxiliary_data_array[1]")
                val (scripts, rawScripts) = streamNativeScriptListAtCurrentToken(parser, source, baseOffset, scriptsTok, era, "auxiliary_data_array.scripts")
                requireArrayEnd(parser, "auxiliary_data_array", 2)
                CardanoAuxiliaryData.trusted(
                    metadata = meta,
                    nativeScripts = scripts,
                    plutusV1ScriptCount = 0,
                    plutusV2ScriptCount = 0,
                    plutusV3ScriptCount = 0,
                    plutusV4ScriptCount = 0,
                    rawNativeScripts = rawScripts,
                )
            }
            else -> throw CborException("Unsupported auxiliary_data token: $tok")
        }
    }

    private fun streamNativeScriptListAtCurrentToken(
        parser: CborParser,
        source: CardanoByteSource,
        baseOffset: Long,
        tok: CborTokenType,
        era: CardanoEra,
        context: String,
    ): Pair<List<CardanoNativeScript>, List<KeepRaw<CardanoNativeScript>>> {
        if (tok == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("$context expected untagged CBOR array, got tag")
        }
        if (tok != CborTokenType.START_ARRAY) {
            throw CborException("$context expected CBOR array, got $tok")
        }
        val cap = boundedCollectionCap(parser, 4)
        val out = ArrayList<CardanoNativeScript>(cap)
        val rawOut = ArrayList<KeepRaw<CardanoNativeScript>>(cap)
        while (true) {
            val elemTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context")
            if (elemTok == CborTokenType.END_ARRAY) break
            val elemStart = baseOffset + parser.currentOffset
            val script = streamNativeScriptAtCurrentToken(parser, era)
            val elemEnd = baseOffset + parser.streamOffset
            out.add(script)
            rawOut.add(KeepRaw.trustedFromOwnedBytes(script, source.copyCheckedSlice(elemStart, elemEnd)))
        }
        val rawList: List<KeepRaw<CardanoNativeScript>> = if (rawOut.isEmpty()) emptyList() else Collections.unmodifiableList(rawOut)
        return out to rawList
    }

    private fun streamCountByteScriptsAtCurrentToken(
        parser: CborParser,
        tok: CborTokenType,
        context: String,
    ): Int {
        if (tok == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("$context expected untagged CBOR array, got tag")
        }
        if (tok != CborTokenType.START_ARRAY) {
            throw CborException("$context expected CBOR array, got $tok")
        }
        var count = 0
        while (true) {
            val elemTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context")
            if (elemTok == CborTokenType.END_ARRAY) break
            skipByteStringAnyLength(parser, "$context.script")
            count++
        }
        return count
    }

    private fun streamTxInputAtCurrentToken(parser: CborParser): CardanoTxInput {
        val tok = parser.currentToken ?: throw CborException("Missing CardanoTxInput")
        requireUntaggedFixedArrayStart(parser, tok, 2, "CardanoTxInput")
        parser.nextTokenBlocking() ?: throw CborException("Truncated CardanoTxInput.txHash")
        val txHash = readBytesAtCurrentToken(parser, "CardanoTxInput.txHash", expectedSize = 32)
        parser.nextTokenBlocking() ?: throw CborException("Truncated CardanoTxInput.index")
        val ix = requireUint32AtCurrentToken(parser, "CardanoTxInput.index")
        requireArrayEnd(parser, "CardanoTxInput", 2)
        return CardanoTxInput.trusted(txHash, ix)
    }

    // =========================================================================
    // Witness Zero-Copy Duplicate Detection Keys & Fast Token Primitives
    // =========================================================================

    private class ByteSliceRef(
        val backing: ByteArray,
        val offset: Int,
        val length: Int,
    )

    private class VKeyWitnessKey(
        val rawBacking: ByteArray?,
        val rawOffset: Int,
        val rawLen: Int,
        val vkeyBacking: ByteArray,
        val vkeyOffset: Int,
        val sigBacking: ByteArray,
        val sigOffset: Int,
        val outerTag: ULong?,
    ) {
        private val cachedHash: Int

        init {
            var h = outerTag?.hashCode() ?: 0
            for (i in 0 until 32) {
                h = 31 * h + vkeyBacking[vkeyOffset + i].toInt()
            }
            for (i in 0 until 64) {
                h = 31 * h + sigBacking[sigOffset + i].toInt()
            }
            cachedHash = h
        }

        override fun hashCode(): Int = cachedHash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is VKeyWitnessKey) return false
            if (cachedHash != other.cachedHash || outerTag != other.outerTag) return false
            val selfRaw = rawBacking
            val otherRaw = other.rawBacking
            if (selfRaw != null && otherRaw != null && rawLen == other.rawLen &&
                Arrays.equals(
                    selfRaw,
                    rawOffset,
                    rawOffset + rawLen,
                    otherRaw,
                    other.rawOffset,
                    other.rawOffset + other.rawLen,
                )
            ) {
                return true
            }
            return Arrays.equals(vkeyBacking, vkeyOffset, vkeyOffset + 32, other.vkeyBacking, other.vkeyOffset, other.vkeyOffset + 32) &&
                Arrays.equals(sigBacking, sigOffset, sigOffset + 64, other.sigBacking, other.sigOffset, other.sigOffset + 64)
        }
    }

    private class BootstrapWitnessKey(
        val pk: ByteSliceRef,
        val sig: ByteSliceRef,
        val cc: ByteSliceRef,
        val attr: ByteSliceRef,
        val outerTag: ULong?,
    ) {
        private val cachedHash: Int

        init {
            var h = outerTag?.hashCode() ?: 0
            h = 31 * h + sliceHash(pk)
            h = 31 * h + sliceHash(sig)
            h = 31 * h + sliceHash(cc)
            h = 31 * h + sliceHash(attr)
            cachedHash = h
        }

        override fun hashCode(): Int = cachedHash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is BootstrapWitnessKey) return false
            return cachedHash == other.cachedHash &&
                outerTag == other.outerTag &&
                sliceEquals(pk, other.pk) &&
                sliceEquals(sig, other.sig) &&
                sliceEquals(cc, other.cc) &&
                sliceEquals(attr, other.attr)
        }

        companion object {
            private fun sliceHash(s: ByteSliceRef): Int {
                var h = s.length
                for (i in 0 until s.length) {
                    h = 31 * h + s.backing[s.offset + i].toInt()
                }
                return h
            }

            private fun sliceEquals(
                a: ByteSliceRef,
                b: ByteSliceRef,
            ): Boolean =
                a.length == b.length &&
                    Arrays.equals(a.backing, a.offset, a.offset + a.length, b.backing, b.offset, b.offset + b.length)
        }
    }

    private fun readOrSliceBytes(
        parser: CborParser,
        tok: CborTokenType,
        source: CardanoByteSource,
        baseOffset: Long,
        expectedSize: Int?,
        context: String,
    ): ByteSliceRef {
        if (tok == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("$context expected untagged CBOR byte string, got tag")
        }
        if (tok == CborTokenType.BYTE_STRING) {
            val lenLong = parser.currentLength
            val payloadOffset = baseOffset + parser.streamOffset
            parser.skipChildrenBlocking()
            val lenInt =
                if (expectedSize != null) {
                    if (lenLong != expectedSize.toLong()) {
                        throw CborException("$context expected $expectedSize bytes, got $lenLong")
                    }
                    expectedSize
                } else {
                    if (lenLong > Int.MAX_VALUE.toLong()) {
                        throw CborException("$context length $lenLong exceeds ByteArray capacity")
                    }
                    lenLong.toInt()
                }
            val arr = source.array
            return if (arr != null) {
                ByteSliceRef(arr, payloadOffset.toInt(), lenInt)
            } else {
                ByteSliceRef(source.copyRange(payloadOffset, lenInt), 0, lenInt)
            }
        }
        if (tok == CborTokenType.START_INDEFINITE_BYTE_STRING) {
            val copied = parser.readBytesBlocking()
            if (expectedSize != null) {
                checkHashSize(copied, expectedSize, context)
            }
            return ByteSliceRef(copied, 0, copied.size)
        }
        throw CborException("$context expected CBOR byte string, got $tok")
    }

    private fun skipByteStringExactLength(
        parser: CborParser,
        context: String,
        expectedSize: Int,
    ) {
        val len = skipByteStringReturningLength(parser, context)
        if (len != expectedSize.toLong()) {
            throw CborException("$context expected $expectedSize bytes, got $len")
        }
    }

    private fun skipByteStringAnyLength(
        parser: CborParser,
        context: String,
    ) {
        skipByteStringReturningLength(parser, context)
    }

    private fun skipByteStringReturningLength(
        parser: CborParser,
        context: String,
    ): Long {
        val cur = parser.currentToken ?: throw CborException("Missing $context")
        if (cur == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("$context expected untagged CBOR byte string, got tag")
        }
        if (cur == CborTokenType.BYTE_STRING) {
            val len = parser.currentLength
            parser.skipChildrenBlocking()
            return len
        }
        if (cur == CborTokenType.START_INDEFINITE_BYTE_STRING) {
            var total = 0L
            while (true) {
                val chunkTok = parser.nextTokenBlocking() ?: throw CborException("Truncated indefinite byte string in $context")
                if (chunkTok == CborTokenType.END_INDEFINITE_BYTE_STRING) break
                if (chunkTok != CborTokenType.BYTE_STRING) {
                    throw CborException("Invalid chunk token $chunkTok in indefinite byte string ($context)")
                }
                val chunkLen = parser.currentLength
                parser.skipChildrenBlocking()
                total += chunkLen
            }
            return total
        }
        throw CborException("$context expected CBOR byte string, got $cur")
    }

    private fun readBytesAtCurrentToken(
        parser: CborParser,
        context: String,
        expectedSize: Int? = null,
    ): ByteArray {
        val cur = parser.currentToken ?: throw CborException("Missing $context")
        if (cur == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("$context expected untagged CBOR byte string, got tag")
        }
        if (cur != CborTokenType.BYTE_STRING && cur != CborTokenType.START_INDEFINITE_BYTE_STRING) {
            throw CborException("$context expected CBOR byte string, got $cur")
        }
        if (expectedSize != null && cur == CborTokenType.BYTE_STRING && parser.currentLength != expectedSize.toLong()) {
            val actual = parser.currentLength
            parser.skipChildrenBlocking()
            throw CborException("$context expected $expectedSize bytes, got $actual")
        }
        val out = parser.readBytesBlocking()
        if (expectedSize != null) {
            checkHashSize(out, expectedSize, context)
        }
        return out
    }

    private fun readTag24PayloadBytesAtCurrentTag(
        parser: CborParser,
        era: CardanoEra,
        maxMessageBytes: Long,
    ): ByteArray {
        val bodyTok =
            parser.nextTokenBlocking()
                ?: throw CborException("Truncated CBOR Tag 24 (#6.24) embedded CBOR byte string", offset = parser.streamOffset)
        if (bodyTok == CborTokenType.TAG) {
            throw CborException("Expected single CBOR Tag 24 (#6.24), got nested tag ${parser.tagValue}")
        }
        if (bodyTok != CborTokenType.BYTE_STRING && bodyTok != CborTokenType.START_INDEFINITE_BYTE_STRING) {
            throw CborException("CBOR Tag 24 (#6.24) must wrap a byte string, got $bodyTok")
        }
        if (bodyTok == CborTokenType.START_INDEFINITE_BYTE_STRING &&
            (era.requireDefiniteTag24Bytes || !parser.config.allowIndefiniteLength)
        ) {
            throw CborException(
                if (era.requireDefiniteTag24Bytes) {
                    "$era embedded CBOR (#6.24) requires a definite-length byte string"
                } else {
                    "Indefinite-length CBOR Tag 24 (#6.24) byte string is not allowed when allowIndefiniteLength=false"
                },
            )
        }
        if (bodyTok == CborTokenType.BYTE_STRING) {
            val innerLen = parser.currentLength
            if (innerLen > maxMessageBytes) {
                throw CborException("Embedded CBOR Tag 24 payload length ($innerLen bytes) exceeds maxMessageBytes ($maxMessageBytes)")
            }
            if (innerLen > Int.MAX_VALUE.toLong()) {
                throw CborException("KeepRaw retained slice length ($innerLen bytes) exceeds ByteArray capacity (${Int.MAX_VALUE})")
            }
        }
        val innerBytes = parser.readBytesBlocking()
        if (innerBytes.size.toLong() > maxMessageBytes) {
            throw CborException(
                "Embedded CBOR Tag 24 payload length (${innerBytes.size} bytes) exceeds maxMessageBytes ($maxMessageBytes)",
            )
        }
        return innerBytes
    }

    private fun consumeOptionalSingleTag(
        parser: CborParser,
        tok: CborTokenType,
        context: String,
    ): ULong? {
        if (tok != CborTokenType.TAG) return null
        val tagVal = parser.tagValue
        val inner = parser.nextTokenBlocking() ?: throw CborException("Truncated tagged $context")
        if (inner == CborTokenType.TAG) {
            throw CborException("Unexpected nested CBOR tag ${parser.tagValue} inside #$tagVal on $context")
        }
        return tagVal
    }

    private fun requireUntaggedFixedArrayStart(
        parser: CborParser,
        tok: CborTokenType,
        expectedSize: Int,
        context: String,
    ) {
        if (tok == CborTokenType.TAG || parser.hasCurrentTag) {
            throw CborException("$context expected untagged CBOR array, got tag")
        }
        if (tok != CborTokenType.START_ARRAY) {
            throw CborException("$context expected CBOR array, got $tok")
        }
        if (!parser.isCurrentIndefinite && parser.currentLength != expectedSize.toLong()) {
            throw CborException("$context expected array size in $expectedSize..$expectedSize, got ${parser.currentLength}")
        }
    }

    private fun skipFixedArrayElements(
        parser: CborParser,
        tok: CborTokenType,
        expectedSize: Int,
        context: String,
    ) {
        requireUntaggedFixedArrayStart(parser, tok, expectedSize, context)
        var count = 0
        while (true) {
            val elemTok = parser.nextTokenBlocking() ?: throw CborException("Truncated $context")
            if (elemTok == CborTokenType.END_ARRAY) break
            count++
            if (count > expectedSize) {
                throw CborException("$context expected array size in $expectedSize..$expectedSize, got >$expectedSize")
            }
            parser.skipChildrenBlocking()
        }
        if (count != expectedSize) {
            throw CborException("$context expected array size in $expectedSize..$expectedSize, got $count")
        }
    }

    private fun requireArrayEnd(
        parser: CborParser,
        context: String,
        expectedArity: Int,
    ) {
        val endTok = parser.nextTokenBlocking()
        if (endTok != CborTokenType.END_ARRAY) {
            throw CborException("$context expected array size in $expectedArity..$expectedArity, got extra token $endTok")
        }
    }

    private fun requireNoTrailingTokens(
        parser: CborParser,
        context: String,
    ) {
        if (parser.nextTokenBlocking() != null) {
            throw CborException("Trailing bytes after $context at offset ${parser.currentOffset}", offset = parser.currentOffset)
        }
    }

    private fun requireUintULongAtCurrentToken(
        parser: CborParser,
        context: String,
    ): ULong {
        if (parser.currentToken != CborTokenType.UNSIGNED_INTEGER || parser.hasCurrentTag) {
            throw CborException("$context expected untagged unsigned 64-bit integer, got ${parser.currentToken}")
        }
        return parser.ulongValue
    }

    private fun requireUintAtCurrentToken(
        parser: CborParser,
        context: String,
    ): Long = requireUintULongAtCurrentToken(parser, context).toLong()

    private fun requireUint32AtCurrentToken(
        parser: CborParser,
        context: String,
    ): Long {
        val u64 = requireUintULongAtCurrentToken(parser, context)
        if (u64 > MAX_UINT32.toULong()) {
            throw CborException("$context expected uint32 (0..$MAX_UINT32), got $u64")
        }
        return u64.toLong()
    }

    private fun requireBoundedIntAtCurrentToken(
        parser: CborParser,
        min: Int,
        max: Int,
        context: String,
    ): Int {
        val u64 = requireUintULongAtCurrentToken(parser, context)
        if (u64 < min.toULong() || u64 > max.toULong()) {
            throw CborException("$context expected $min..$max, got $u64")
        }
        return u64.toInt()
    }

    private fun requirePositiveCoinULongAtCurrentToken(
        parser: CborParser,
        context: String,
    ): ULong {
        val u64 = requireUintULongAtCurrentToken(parser, context)
        if (u64 == 0uL) {
            throw CborException("$context positive_coin must be > 0, got 0")
        }
        return u64
    }

    private fun requireInt64NonNegativeAtCurrentToken(
        parser: CborParser,
        context: String,
    ): Long {
        val u64 = requireUintULongAtCurrentToken(parser, context)
        if (u64 > Long.MAX_VALUE.toULong()) {
            throw CborException("$context expected 0..${Long.MAX_VALUE}, got $u64")
        }
        return u64.toLong()
    }

    private fun requireBoolAtCurrentToken(
        parser: CborParser,
        context: String,
    ): Boolean {
        if (parser.currentToken != CborTokenType.SIMPLE_VALUE) {
            throw CborException("$context expected CBOR boolean, got ${parser.currentToken}")
        }
        if (parser.hasCurrentTag) {
            throw CborException("$context expected untagged CBOR boolean")
        }
        return when (parser.ulongValue) {
            20uL -> false
            21uL -> true
            else -> throw CborException("$context expected CBOR boolean, got simple(${parser.ulongValue})")
        }
    }

    private fun isUntaggedNullAtCurrentToken(
        parser: CborParser,
        tok: CborTokenType,
    ): Boolean = tok == CborTokenType.SIMPLE_VALUE && !parser.hasCurrentTag && parser.ulongValue == 22uL

    private fun isUntaggedBoolAtCurrentToken(
        parser: CborParser,
        tok: CborTokenType,
    ): Boolean = tok == CborTokenType.SIMPLE_VALUE && !parser.hasCurrentTag && (parser.ulongValue == 20uL || parser.ulongValue == 21uL)

    private fun boundedCollectionCap(
        parser: CborParser,
        defaultIndefiniteCap: Int,
    ): Int {
        if (parser.isCurrentIndefinite) return defaultIndefiniteCap
        val len = parser.currentLength
        if (len <= 0L) return 0
        return minOf(len, 4096L).toInt()
    }

    // =========================================================================
    // Era Auto-Detection Helpers (O(1) Header Inspection + Token Fallback)
    // =========================================================================

    private fun parseHfcTagEraOrNull(tagU64: ULong): CardanoEra? {
        if (tagU64 > 8uL) return null
        return CardanoEra.fromHfcBlockTag(tagU64.toInt())
    }

    private fun parseHfcTagEraU64(tagU64: ULong): CardanoEra {
        if (tagU64 > Int.MAX_VALUE.toULong()) {
            throw CborException("Unknown Cardano HFC block tag: $tagU64")
        }
        return try {
            CardanoEra.fromHfcBlockTag(tagU64.toInt())
        } catch (e: IllegalArgumentException) {
            throw CborException(e.message ?: "Unknown Cardano HFC block tag: $tagU64", cause = e)
        }
    }

    private fun peekFastBlockEraConfig(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
    ): CborDecoderConfig {
        if (length <= 0L) return CardanoEra.CONWAY.readerDecoderConfig
        val b0 = source.byteAt(offset)
        if (b0 == 0x82 && length >= 2L) {
            val b1 = source.byteAt(offset + 1L)
            if (b1 in 0x00..0x08) {
                // Check if `[4, #6.24(...)]` BlockFetch envelope; if so, Byron permissive outer config handles outer 2-array cleanly
                if (length >= 4L && source.byteAt(offset + 2L) == 0xd8 && source.byteAt(offset + 3L) == 0x18) {
                    return CardanoEra.BYRON.readerDecoderConfig
                }
                return CardanoEra.fromHfcBlockTag(b1).readerDecoderConfig
            }
            if (b1 == 0x18 && length >= 3L) {
                val tag = source.byteAt(offset + 2L)
                if (tag in 0..8) return CardanoEra.fromHfcBlockTag(tag).readerDecoderConfig
            }
            return CardanoEra.DIJKSTRA.readerDecoderConfig
        }
        return when (b0) {
            0x84 -> CardanoEra.SHELLEY.readerDecoderConfig
            0x85 -> CardanoEra.CONWAY.readerDecoderConfig
            0xd8 -> CardanoEra.BYRON.readerDecoderConfig
            else -> CardanoEra.BYRON.readerDecoderConfig
        }
    }

    private fun peekSliceIsHfcEnvelope(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
    ): Boolean = peekSliceHfcEraOrNull(source, offset, length) != null

    @JvmSynthetic
    internal fun peekSliceHfcEraOrNull(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): CardanoEra? = peekSliceHfcEraOrNull(CardanoByteSource(bytes, null), offset.toLong(), length.toLong())

    private fun peekSliceHfcEraOrNull(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
    ): CardanoEra? {
        if (length < 2L) return null
        val b0 = source.byteAt(offset)
        val b1 = source.byteAt(offset + 1L)
        if (b0 == 0x82) {
            if (b1 in 0x00..0x08) return CardanoEra.fromHfcBlockTag(b1)
            if (b1 == 0x18 && length >= 3L) {
                val tag = source.byteAt(offset + 2L)
                if (tag in 0..8) return CardanoEra.fromHfcBlockTag(tag)
            }
            return null
        }
        if (b0 != 0x9f && b0 !in 0x98..0x9b) return null
        return try {
            withBorrowedSourceParser(source, offset, length, CardanoEra.BYRON.readerDecoderConfig) { p ->
                if (p.nextTokenBlocking() != CborTokenType.START_ARRAY) return@withBorrowedSourceParser null
                if (!p.isCurrentIndefinite && p.currentLength != 2L) return@withBorrowedSourceParser null
                val t0 = p.nextTokenBlocking()
                if (t0 != CborTokenType.UNSIGNED_INTEGER || p.hasCurrentTag) return@withBorrowedSourceParser null
                val tagU64 = p.ulongValue
                if (tagU64 > 8uL) return@withBorrowedSourceParser null
                val t1 = p.nextTokenBlocking() ?: return@withBorrowedSourceParser null
                if (t1 == CborTokenType.END_ARRAY) return@withBorrowedSourceParser null
                p.skipChildrenUnvalidatedBlocking()
                if (p.nextTokenBlocking() != CborTokenType.END_ARRAY) return@withBorrowedSourceParser null
                CardanoEra.fromHfcBlockTag(tagU64.toInt())
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun inferUnwrappedBlockEra(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        outerIndef: Boolean,
        outerKnownLen: Long,
        config: CborDecoderConfig,
    ): CardanoEra {
        val arity =
            if (!outerIndef) {
                outerKnownLen
            } else {
                countTopLevelArrayArity(source, offset, length, config)
            }
        return when (arity) {
            2L -> CardanoEra.DIJKSTRA
            4L -> CardanoEra.SHELLEY
            5L -> CardanoEra.CONWAY
            else -> throw CborException("Unsupported unwrapped Cardano block arity: $arity")
        }
    }

    private fun countTopLevelArrayArity(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        config: CborDecoderConfig,
    ): Long {
        withBorrowedSourceParser<Unit>(source, offset, length, config) { p ->
            val savedScope = p.enterUnvalidatedSubtree()
            try {
                val tok = p.nextTokenBlocking() ?: return 0L
                if (tok != CborTokenType.START_ARRAY || p.hasCurrentTag) return -1L
                if (!p.isCurrentIndefinite) return p.currentLength
                var count = 0L
                while (true) {
                    val next = p.nextTokenBlocking() ?: throw CborException("Truncated CardanoBlock array")
                    if (next == CborTokenType.END_ARRAY) return count
                    count++
                    p.skipChildrenUnvalidatedBlocking()
                }
            } finally {
                p.exitUnvalidatedSubtree(savedScope)
            }
        }
        return -1L
    }

    /**
     * Streams a standalone unwrapped transaction tuple with a lightweight token scan to detect Dijkstra
     * features (trailing boolean at index 3, body keys `23..27`, credential tuples in body key `14`,
     * witness key `8`, or `#6.259` aux data key `5`), defaulting to `CONWAY` otherwise.
     */
    private fun peekUnwrappedTxEra(
        source: CardanoByteSource,
        offset: Long,
        length: Long,
        config: CborDecoderConfig,
    ): CardanoEra {
        return try {
            withBorrowedSourceParser(source, offset, length, config) { p ->
                val savedScope = p.enterUnvalidatedSubtree()
                try {
                    if (p.nextTokenBlocking() != CborTokenType.START_ARRAY) return@withBorrowedSourceParser CardanoEra.CONWAY
                    // [0]: body map
                    val bodyTok = p.nextTokenBlocking() ?: return@withBorrowedSourceParser CardanoEra.CONWAY
                    if (bodyTok == CborTokenType.END_ARRAY) return@withBorrowedSourceParser CardanoEra.CONWAY
                    if (bodyTok == CborTokenType.START_MAP) {
                        while (true) {
                            val kt = p.nextTokenBlocking() ?: return@withBorrowedSourceParser CardanoEra.CONWAY
                            if (kt == CborTokenType.END_MAP) break
                            if (kt == CborTokenType.UNSIGNED_INTEGER && !p.hasCurrentTag) {
                                val k = p.ulongValue
                                if (k in 23uL..27uL) return@withBorrowedSourceParser CardanoEra.DIJKSTRA
                                if (k == 14uL) {
                                    var vt = p.nextTokenBlocking() ?: return@withBorrowedSourceParser CardanoEra.CONWAY
                                    if (vt == CborTokenType.TAG) {
                                        vt = p.nextTokenBlocking() ?: return@withBorrowedSourceParser CardanoEra.CONWAY
                                    }
                                    if (vt == CborTokenType.START_ARRAY) {
                                        val firstGuard = p.nextTokenBlocking() ?: return@withBorrowedSourceParser CardanoEra.CONWAY
                                        if (firstGuard == CborTokenType.START_ARRAY) {
                                            return@withBorrowedSourceParser CardanoEra.DIJKSTRA
                                        }
                                        if (firstGuard != CborTokenType.END_ARRAY) {
                                            p.skipChildrenBlocking()
                                            while (true) {
                                                val rem = p.nextTokenBlocking() ?: return@withBorrowedSourceParser CardanoEra.CONWAY
                                                if (rem == CborTokenType.END_ARRAY) break
                                                p.skipChildrenBlocking()
                                            }
                                        }
                                        continue
                                    }
                                    p.skipChildrenBlocking()
                                    continue
                                }
                            } else {
                                p.skipChildrenBlocking()
                            }
                            p.nextTokenBlocking() ?: return@withBorrowedSourceParser CardanoEra.CONWAY
                            p.skipChildrenBlocking()
                        }
                    } else {
                        p.skipChildrenBlocking()
                    }

                    // [1]: witness map
                    val witsTok = p.nextTokenBlocking() ?: return@withBorrowedSourceParser CardanoEra.CONWAY
                    if (witsTok == CborTokenType.END_ARRAY) return@withBorrowedSourceParser CardanoEra.CONWAY
                    if (witsTok == CborTokenType.START_MAP) {
                        while (true) {
                            val kt = p.nextTokenBlocking() ?: return@withBorrowedSourceParser CardanoEra.CONWAY
                            if (kt == CborTokenType.END_MAP) break
                            if (kt == CborTokenType.UNSIGNED_INTEGER && !p.hasCurrentTag && p.ulongValue == 8uL) {
                                return@withBorrowedSourceParser CardanoEra.DIJKSTRA
                            }
                            p.skipChildrenBlocking()
                            p.nextTokenBlocking() ?: return@withBorrowedSourceParser CardanoEra.CONWAY
                            p.skipChildrenBlocking()
                        }
                    } else {
                        p.skipChildrenBlocking()
                    }

                    // [2] and optional [3]
                    val thirdTok = p.nextTokenBlocking() ?: return@withBorrowedSourceParser CardanoEra.CONWAY
                    if (thirdTok == CborTokenType.END_ARRAY) return@withBorrowedSourceParser CardanoEra.CONWAY
                    val thirdWasTag259AuxWithKey5 = checkAuxTag259HasKey5AndFinish(p, thirdTok)
                    val fourthTok = p.nextTokenBlocking() ?: return@withBorrowedSourceParser CardanoEra.CONWAY
                    if (fourthTok == CborTokenType.END_ARRAY) {
                        return@withBorrowedSourceParser if (thirdWasTag259AuxWithKey5) CardanoEra.DIJKSTRA else CardanoEra.CONWAY
                    }
                    if (isUntaggedBoolAtCurrentToken(p, fourthTok)) {
                        return@withBorrowedSourceParser CardanoEra.DIJKSTRA
                    }
                    if (checkAuxTag259HasKey5AndFinish(p, fourthTok)) {
                        return@withBorrowedSourceParser CardanoEra.DIJKSTRA
                    }
                    CardanoEra.CONWAY
                } finally {
                    p.exitUnvalidatedSubtree(savedScope)
                }
            }
        } catch (_: Exception) {
            CardanoEra.CONWAY
        }
    }

    private fun checkAuxTag259HasKey5AndFinish(
        p: CborParser,
        tok: CborTokenType,
    ): Boolean {
        if (tok == CborTokenType.TAG && p.tagValue == AUX_MAP_TAG_ULONG) {
            val inner = p.nextTokenBlocking() ?: return false
            if (inner == CborTokenType.START_MAP) {
                var found5 = false
                while (true) {
                    val kt = p.nextTokenBlocking() ?: return found5
                    if (kt == CborTokenType.END_MAP) break
                    if (kt == CborTokenType.UNSIGNED_INTEGER && !p.hasCurrentTag && p.ulongValue == 5uL) {
                        found5 = true
                    }
                    p.skipChildrenBlocking()
                    p.nextTokenBlocking() ?: return found5
                    p.skipChildrenBlocking()
                }
                return found5
            }
            p.skipChildrenBlocking()
            return false
        }
        p.skipChildrenBlocking()
        return false
    }

    // =========================================================================
    // AST (`fromDataItem` / `fromBlockDataItem`) Single-Pass & Zero-Hex Helpers
    // =========================================================================

    fun unwrapTag24SinglePass(
        payload: CborDataItem,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): CborDataItem {
        val tag = payload.tag
        if (tag == null || tag.ulongValue != TAG24_ULONG) {
            return payload
        }
        if (tag.tag != null) {
            throw CborException("Expected single CBOR Tag 24 (#6.24), got nested tag=$tag")
        }
        val bstr =
            payload as? CborByteString
                ?: throw CborException("CBOR Tag 24 (#6.24) must wrap a byte string, got ${payload.majorType}")
        if (bstr.chunked && (era.requireDefiniteTag24Bytes || !config.allowIndefiniteLength)) {
            throw CborException(
                if (era.requireDefiniteTag24Bytes) {
                    "$era embedded CBOR (#6.24) requires a definite-length byte string"
                } else {
                    "Indefinite-length CBOR Tag 24 (#6.24) byte string is not allowed when allowIndefiniteLength=false"
                },
            )
        }
        return CborEmbedded.decode(bstr, CardanoConfigCache.keepAllConfig(config), requireTag = true)
    }

    private inline fun countWitnessesFromItem(
        item: CborDataItem,
        era: CardanoEra,
        nonEmpty: Boolean,
        validateElement: (CborDataItem) -> Unit,
    ): Int {
        val isDijkstra = era >= CardanoEra.DIJKSTRA
        val hasTag258 = validateAstWitnessListOrSet(item, era, isStrictSet = isDijkstra)
        val arr =
            requireArray(
                item,
                if (isDijkstra) "$era witness set" else "$era witness list",
                allowedTag = if (hasTag258) SET_TAG_ULONG else null,
            )
        if (nonEmpty && arr.isEmpty()) {
            throwEmptySetOrList(era, isDijkstra)
        }
        val seen = if (isDijkstra) HashSet<CborDataItem>(arr.size) else null
        for (elem in arr) {
            validateElement(elem)
            if (seen != null && !seen.add(elem)) {
                throw CborException("Duplicate CBOR element in $era CborSet (Tag 258): $elem")
            }
        }
        return arr.size
    }

    fun countVKeyWitnessesFromItem(
        item: CborDataItem,
        era: CardanoEra,
        nonEmpty: Boolean,
    ): Int =
        countWitnessesFromItem(item, era, nonEmpty) { elem ->
            val pair = requireArray(elem, "vkeywitness", minSize = 2, maxSize = 2)
            requireByteStringLength(pair[0], "vkeywitness.vkey", expectedSize = 32)
            requireByteStringLength(pair[1], "vkeywitness.signature", expectedSize = 64)
        }

    fun countBootstrapWitnessesFromItem(
        item: CborDataItem,
        era: CardanoEra,
        nonEmpty: Boolean,
    ): Int {
        val expectedChainCodeSize = if (era >= CardanoEra.DIJKSTRA) 32 else null
        return countWitnessesFromItem(item, era, nonEmpty) { elem ->
            val tuple = requireArray(elem, "bootstrap_witness", minSize = 4, maxSize = 4)
            requireByteStringLength(tuple[0], "bootstrap_witness.publicKey", expectedSize = 32)
            requireByteStringLength(tuple[1], "bootstrap_witness.signature", expectedSize = 64)
            requireByteStringLength(tuple[2], "bootstrap_witness.chainCode", expectedSize = expectedChainCodeSize)
            requireByteStringLength(tuple[3], "bootstrap_witness.attributes", expectedSize = null)
        }
    }

    @JvmSynthetic
    internal fun requireByteStringLength(
        item: CborDataItem,
        context: String,
        expectedSize: Int?,
    ) {
        if (item.tag != null) {
            throw CborException("Unexpected CBOR tag ${item.tag} on $context")
        }
        val bstr = item as? CborByteString ?: throw CborException("$context expected CBOR byte string, got ${item.majorType}")
        if (bstr.tag != null) {
            throw CborException("$context expected untagged CBOR byte string, got tag=${bstr.tag}")
        }
        if (expectedSize != null) {
            val len = bstr.byteLength
            if (len != expectedSize.toLong()) {
                throw CborException("$context expected $expectedSize bytes, got $len")
            }
        }
    }

    private fun validateAstWitnessListOrSet(
        item: CborDataItem,
        era: CardanoEra,
        isStrictSet: Boolean,
    ): Boolean {
        val tag = item.tag
        return if (tag != null) {
            if (tag.ulongValue != SET_TAG_ULONG || tag.tag != null) {
                throw CborException("Expected CBOR Tag 258 (#6.258) on $era witness list, got tag=$tag")
            }
            if (!era.allowSetTag258) {
                throw CborException("Cardano era $era forbids CBOR Tag 258 (#6.258) on witness list")
            }
            true
        } else {
            if (isStrictSet && era.requireSetTag258) {
                throw CborException("Cardano era $era requires CBOR Tag 258 (#6.258) on CborSet")
            }
            false
        }
    }

    private val EMPTY_BYTES = ByteArray(0)
    private val HEX_DIGITS_ASCII = "0123456789abcdef".toByteArray(Charsets.US_ASCII)

    private fun fastHexLower(bytes: ByteArray): String {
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
}
