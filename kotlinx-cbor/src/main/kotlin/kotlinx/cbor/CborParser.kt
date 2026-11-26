package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import java.io.Closeable
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Incremental pull parser that streams sequential [CborTokenType] events and materializes root
 * items or selected subtrees from a bounded [CborBytePipe] or zero-copy in-memory byte slice.
 *
 * Enforces [CborDecoderConfig] across arbitrary chunk boundaries, including multi-byte integer/tag/float
 * headers, stateful UTF-8 validation across pipe chunks (while still rejecting UTF-8 code points split
 * across CBOR indefinite text chunks), indefinite strings/containers, `Tag 2`/`Tag 3` bignum rules,
 * nesting limits, canonical map key ordering, and configurable [MapKeyTracking].
 */
class CborParser private constructor(
    private val pipeOrNull: CborBytePipe?,
    val config: CborDecoderConfig,
    private val closePipeOnClose: Boolean,
    private val initialSlice: SliceSource?,
) : Closeable {
    private class SliceSource(
        val segment: MemorySegment,
    )

    @JvmOverloads
    constructor(
        pipe: CborBytePipe,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        closePipeOnClose: Boolean = false,
    ) : this(
        pipeOrNull = pipe,
        config = config,
        closePipeOnClose = closePipeOnClose,
        initialSlice = null,
    )

    private val initialSliceCapacity: Long = initialSlice?.segment?.byteSize() ?: 0L
    private var window: MemorySegment = initialSlice?.segment ?: EMPTY_SEGMENT
    private var windowPos: Long = 0L
    private var windowLen: Long = initialSlice?.segment?.byteSize() ?: 0L
    private var windowCommittedPos: Long = 0L
    private var windowBaseOffset: Long = 0L
    private var windowReadEpoch: Long = pipeOrNull?.readEpoch ?: 0L
    private val windowMeta = LongArray(2)
    private var closed: Boolean = false

    private val rootContext = CborReadContext.create(owner = this, parent = null, nestingDepth = 0)
    private val framePool = ArrayList<ParserFrame>(8)
    private var depth: Int = 0

    // Pending tag chain state for the item currently being parsed + retained active tag chain on its value token
    private var pendingTagDepth: Int = 0
    private var innermostPendingTag: ULong = 0uL
    private var activeTagCount: Int = 0
    private var activeInnermostTag: ULong = 0uL
    private var pendingTagValues = LongArray(8)
    private val pendingTagRawSpool = ByteSpool(32)

    // Decoded payload caches for idempotent readText() / readBytes() within a single token
    private var cachedText: String? = null
    private var cachedBytes: ByteArray? = null

    // Current token state (zero heap allocation per scalar/container token)
    var currentToken: CborTokenType? = null
        private set
    var currentOffset: Long = 0L
        private set
    private var currentItemStartOffset: Long = 0L
    private var currentItemWindowStart: Long = -1L
    private val currentHeaderBytes = ByteArray(9)
    private var currentHeaderLen: Int = 0

    private var rawArgument: ULong = 0uL
    var currentLength: Long = -1L
        private set
    var isCurrentIndefinite: Boolean = false
        private set
    var floatValue: Double = 0.0
        private set
    var floatWidthBytes: Int = 0
        private set

    // Definite string payload streaming state
    var remainingPayloadBytes: Long = 0L
        private set
    private var payloadBytesReadSoFar: Long = 0L
    private var pendingStringCompletion: Boolean = false
    private var pendingStringIsText: Boolean = false

    // Stateful UTF-8 decoder across pipe chunks within a single definite text string
    private var utf8Needed: Int = 0
    private var utf8LeadByte: Int = 0
    private var utf8LeadOffset: Long = 0L
    private var utf8CheckSecond: Boolean = false

    // Active map-key capture count (frames actively spooling map key bytes across chunks)
    private var activeKeyCaptures: Int = 0
    private var currentTokenCompletedItem: Boolean = false

    val isClosed: Boolean
        get() = closed

    @get:JvmSynthetic
    internal val isInMemorySlice: Boolean
        get() = pipeOrNull == null

    private val sourceCapacity: Long
        get() = pipeOrNull?.capacity ?: initialSliceCapacity

    val streamOffset: Long
        get() {
            syncWindowWithPipe()
            return windowBaseOffset + windowPos
        }

    val nestingDepth: Int
        get() = depth

    val readContext: CborReadContext
        get() = if (depth == 0) rootContext else framePool[depth - 1].context

    @get:Throws(CborException::class)
    val currentName: String?
        get() =
            if (currentToken?.isStructureStart == true) {
                readContext.parent?.currentName
            } else {
                readContext.currentName
            }

    val expectedLength: Long
        get() = readContext.expectedLength

    val remainingExpectedLength: Long
        get() = readContext.remainingExpectedLength

    val hasCurrentTag: Boolean
        get() = activeTagCount > 0

    @get:JvmName("getUlongValue")
    val ulongValue: ULong
        get() {
            val tok = currentToken
            check(
                tok == CborTokenType.UNSIGNED_INTEGER ||
                    tok == CborTokenType.NEGATIVE_INTEGER ||
                    tok == CborTokenType.TAG ||
                    tok == CborTokenType.SIMPLE_VALUE,
            ) { "ulongValue is not available for token $tok" }
            return rawArgument
        }

    @get:Throws(CborException::class)
    val longValue: Long
        get() =
            when (currentToken) {
                CborTokenType.UNSIGNED_INTEGER -> {
                    if (rawArgument > Long.MAX_VALUE.toULong()) {
                        throw CborException(
                            "Unsigned CBOR integer $rawArgument overflows signed Long at offset $currentOffset",
                            offset = currentOffset,
                            containerPath = containerPath(),
                        )
                    }
                    rawArgument.toLong()
                }
                CborTokenType.NEGATIVE_INTEGER -> {
                    if (rawArgument > Long.MAX_VALUE.toULong()) {
                        throw CborException(
                            "Negative CBOR integer (-1 - $rawArgument) overflows signed Long at offset $currentOffset",
                            offset = currentOffset,
                            containerPath = containerPath(),
                        )
                    }
                    rawArgument.toLong().inv()
                }
                else -> error("longValue requires UNSIGNED_INTEGER or NEGATIVE_INTEGER, got $currentToken")
            }

    @get:Throws(CborException::class)
    val intValue: Int
        get() {
            val lv = longValue
            if (lv < Int.MIN_VALUE.toLong() || lv > Int.MAX_VALUE.toLong()) {
                throw CborException(
                    "CBOR integer $lv overflows signed Int at offset $currentOffset",
                    offset = currentOffset,
                    containerPath = containerPath(),
                )
            }
            return lv.toInt()
        }

    val bigIntegerValue: BigInteger
        get() {
            val tok = currentToken
            check(tok == CborTokenType.UNSIGNED_INTEGER || tok == CborTokenType.NEGATIVE_INTEGER) {
                "bigIntegerValue requires UNSIGNED_INTEGER or NEGATIVE_INTEGER, got $tok"
            }
            val unsigned =
                if (rawArgument <= Long.MAX_VALUE.toULong()) {
                    BigInteger.valueOf(rawArgument.toLong())
                } else {
                    BigInteger.valueOf(rawArgument.toLong() and Long.MAX_VALUE).setBit(63)
                }
            return if (tok == CborTokenType.NEGATIVE_INTEGER) unsigned.not() else unsigned
        }

    @get:JvmName("getTagValue")
    val tagValue: ULong
        get() {
            check(activeTagCount > 0) {
                "tagValue requires TAG token or enclosed tagged value, got $currentToken"
            }
            return activeInnermostTag
        }

    /** Returns the raw 64-bit unsigned tag bits as a Java-friendly `long` (interpret with `Long.toUnsignedString`). */
    val tagLongValue: Long
        get() = tagValue.toLong()

    /**
     * Returns the active tag chain (outermost to innermost) attached to the current [CborTokenType.TAG]
     * or its enclosed value token, as raw 64-bit unsigned tag bits in Java-friendly `Long` form.
     */
    val currentTags: List<Long>
        get() {
            if (activeTagCount == 0) return emptyList()
            val out = ArrayList<Long>(activeTagCount)
            for (i in 0 until activeTagCount) {
                out.add(pendingTagValues[i])
            }
            return out
        }

    /** Returns the active tag chain (outermost to innermost) as unsigned [ULong] values. */
    @get:JvmSynthetic
    val currentULongTags: List<ULong>
        get() {
            if (activeTagCount == 0) return emptyList()
            val out = ArrayList<ULong>(activeTagCount)
            for (i in 0 until activeTagCount) {
                out.add(pendingTagValues[i].toULong())
            }
            return out
        }

    @get:JvmName("getSimpleValue")
    val simpleValue: UByte
        get() {
            check(currentToken == CborTokenType.SIMPLE_VALUE) { "simpleValue requires SIMPLE_VALUE token, got $currentToken" }
            return rawArgument.toUByte()
        }

    val simpleByteValue: Byte
        get() = simpleValue.toByte()

    @get:Throws(CborException::class)
    val booleanValue: Boolean
        get() =
            when (simpleValue.toInt()) {
                20 -> false
                21 -> true
                else -> throw CborException(
                    "Expected CBOR boolean simple value (20 or 21), got ${simpleValue.toInt()} at offset $currentOffset",
                    offset = currentOffset,
                    containerPath = containerPath(),
                )
            }

    fun containerPath(): String = buildContainerPath(depth)

    @JvmSynthetic
    internal fun buildContainerPathUpTo(frameCount: Int): String = buildContainerPath(frameCount)

    @JvmSynthetic
    internal fun hasCachedText(): Boolean = cachedText != null

    @JvmSynthetic
    internal fun hasCachedBytes(): Boolean = cachedBytes != null

    /** Emits all remaining tokens from this parser as a cold [Flow]. */
    fun asTokenFlow(): Flow<CborTokenType> =
        flow {
            while (true) {
                val token = nextToken() ?: break
                emit(token)
            }
        }

    /**
     * Advances to the next CBOR token, or returns `null` at clean end-of-stream or when closed.
     *
     * Uses a non-suspending fast path for tokens residing within the current input window
     * and tail-calls [nextTokenSlow] only at chunk refills or end-of-stream, avoiding
     * per-token coroutine state-machine allocations.
     */
    @Throws(CborException::class)
    suspend fun nextToken(): CborTokenType? {
        if (closed) return null
        prepareNextTokenTransition()
        val fast = tryNextTokenFast()
        if (fast != null) return fast
        return nextTokenSlow()
    }

    /**
     * Advances to the next map entry key when positioned inside a CBOR map at key position,
     * returning its decoded field name (or decimal string for integer field IDs), or `null`
     * when reaching [CborTokenType.END_MAP], non-scalar keys, or outside map-key position.
     */
    @Throws(CborException::class)
    suspend fun nextFieldName(): String? {
        if (closed) return null
        if (depth == 0) {
            nextToken()
            return null
        }
        val top = framePool[depth - 1]
        if (top.major != 5 || top.inValue) {
            nextToken()
            return null
        }
        val tok = nextToken() ?: return null
        if (tok == CborTokenType.END_MAP) return null
        return when (tok) {
            CborTokenType.TEXT_STRING, CborTokenType.START_INDEFINITE_TEXT_STRING -> readText()
            CborTokenType.UNSIGNED_INTEGER, CborTokenType.NEGATIVE_INTEGER -> {
                val formatted = if (top.context.hasFieldId) top.context.fieldIdValue.toString() else bigIntegerValue.toString()
                top.context.cachedCurrentName = formatted
                formatted
            }
            else -> null
        }
    }

    private fun prepareNextTokenTransition() {
        syncWindowWithPipe()
        cachedText = null
        cachedBytes = null
        if (pendingTagDepth == 0) {
            activeTagCount = 0
            activeInnermostTag = 0uL
        }
    }

    private fun tryNextTokenFast(): CborTokenType? {
        if (pendingStringCompletion) {
            val rem = remainingPayloadBytes
            if (windowLen - windowPos < rem) return null
            completeDefiniteStringInWindow(rem)
        }

        if (pendingTagDepth == 0 && depth > 0) {
            val top = framePool[depth - 1]
            if (!top.indefinite && top.remaining == 0L) {
                depth--
                currentOffset = streamOffset
                currentItemStartOffset = currentOffset
                currentItemWindowStart = -1L
                currentHeaderLen = 0
                currentLength = -1L
                isCurrentIndefinite = false
                val endTok = if (top.major == 4) CborTokenType.END_ARRAY else CborTokenType.END_MAP
                currentToken = endTok
                onItemCompleted()
                return endTok
            }
        }

        if (windowPos >= windowLen && !tryEnsureWindowReadable()) {
            return null
        }

        val avail = windowLen - windowPos
        val initial = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
        val parent = if (depth > 0) framePool[depth - 1] else null

        if (initial != 0xff) {
            val major = initial ushr 5
            val info = initial and 31
            val headerNeeded =
                when (info) {
                    in 0..23, in 28..31 -> 1L
                    24 -> 2L
                    25 -> 3L
                    26 -> 5L
                    else -> 9L
                }
            if (avail < headerNeeded) return null
            if (major == 2 && info != 31) {
                val checkBignum =
                    (
                        (config.validateBignumTags || config.requirePreferredSerialization) &&
                            pendingTagDepth > 0 &&
                            (innermostPendingTag == 2uL || innermostPendingTag == 3uL)
                    ) ||
                        (parent != null && parent.major == 2 && parent.bignumTag != 0uL && !parent.bignumSawFirstByte)
                if (checkBignum && avail < headerNeeded + 1L) {
                    return null
                }
            }
        }

        return decodeInWindowToken(initial, parent)
    }

    private fun decodeInWindowToken(
        initial: Int,
        parent: ParserFrame?,
    ): CborTokenType {
        val tokenStartOffset = windowBaseOffset + windowPos
        if (pendingTagDepth == 0) {
            currentItemStartOffset = tokenStartOffset
            currentItemWindowStart = windowPos
            pendingTagRawSpool.reset()
            onItemStartingInParent(tokenStartOffset)
        }
        currentTokenCompletedItem = false

        try {
            val firstPos = windowPos
            if (activeKeyCaptures > 0) {
                appendWindowRangeToActiveKeys(firstPos, firstPos + 1L)
            }
            windowPos = firstPos + 1L

            val major = initial ushr 5
            val info = initial and 31
            currentOffset = tokenStartOffset
            currentHeaderBytes[0] = initial.toByte()
            currentHeaderLen = 1

            if (initial == 0xff) {
                return finishBreakToken(tokenStartOffset, initial, parent)
            }

            if (parent != null && parent.major in 2..3 && (major != parent.major || info == 31)) {
                fail(
                    "Indefinite ${containerKind(parent.major)} chunks must be untagged definite strings of the same type",
                    tokenStartOffset,
                    initial,
                )
            }
            if (info == 31 && major !in 2..5) {
                fail("Indefinite length is invalid for major type $major", tokenStartOffset, initial)
            }
            if (info == 31 && !config.allowIndefiniteLength) {
                fail("Indefinite-length encoding is disabled for ${containerKind(major)}", tokenStartOffset, initial)
            }

            val arg =
                if (info == 31) {
                    -1L
                } else {
                    readArgumentInWindow(info, tokenStartOffset, initial, major)
                }

            return dispatchDecodedToken(
                tokenStartOffset = tokenStartOffset,
                initial = initial,
                major = major,
                info = info,
                arg = arg,
                parent = parent,
                inWindowBignumPeek = true,
            )
        } catch (e: CborException) {
            consumeWindowUpTo(windowPos)
            if (!pendingStringCompletion && !currentTokenCompletedItem) {
                pendingTagDepth = 0
                innermostPendingTag = 0uL
                currentToken = null
                currentItemWindowStart = -1L
                onItemCompleted(suppressValidationError = true)
            }
            throw e
        }
    }

    private suspend fun nextTokenSlow(): CborTokenType? {
        if (pendingStringCompletion) {
            finishPendingStringPayload()
        }

        if (pendingTagDepth == 0 && depth > 0) {
            val top = framePool[depth - 1]
            if (!top.indefinite && top.remaining == 0L) {
                depth--
                currentOffset = streamOffset
                currentItemStartOffset = currentOffset
                currentItemWindowStart = -1L
                currentHeaderLen = 0
                currentLength = -1L
                isCurrentIndefinite = false
                val endTok = if (top.major == 4) CborTokenType.END_ARRAY else CborTokenType.END_MAP
                currentToken = endTok
                onItemCompleted()
                return endTok
            }
        }

        if (!ensureWindowReadable()) {
            if (pendingTagDepth > 0 || depth > 0) {
                failTruncated(streamOffset, unreadCount = 0L)
            }
            currentToken = null
            return null
        }

        val tokenStartOffset = streamOffset
        if (pendingTagDepth == 0) {
            currentItemStartOffset = tokenStartOffset
            currentItemWindowStart = windowPos
            pendingTagRawSpool.reset()
            onItemStartingInParent(tokenStartOffset)
        }
        currentTokenCompletedItem = false

        try {
            val initial = readWindowByteCommittedToKeySpools()
            val major = initial ushr 5
            val info = initial and 31
            currentOffset = tokenStartOffset
            currentHeaderBytes[0] = initial.toByte()
            currentHeaderLen = 1

            val parent = if (depth > 0) framePool[depth - 1] else null

            if (initial == 0xff) {
                return finishBreakToken(tokenStartOffset, initial, parent)
            }

            if (parent != null && parent.major in 2..3 && (major != parent.major || info == 31)) {
                fail(
                    "Indefinite ${containerKind(parent.major)} chunks must be untagged definite strings of the same type",
                    tokenStartOffset,
                    initial,
                )
            }
            if (info == 31 && major !in 2..5) {
                fail("Indefinite length is invalid for major type $major", tokenStartOffset, initial)
            }
            if (info == 31 && !config.allowIndefiniteLength) {
                fail("Indefinite-length encoding is disabled for ${containerKind(major)}", tokenStartOffset, initial)
            }

            val arg =
                if (info == 31) {
                    -1L
                } else {
                    readArgument(info, tokenStartOffset, initial, major)
                }

            val hadTags = pendingTagDepth > 0
            val innerTag = innermostPendingTag
            if (major == 2 && info != 31 && arg > 0L) {
                if (hadTags &&
                    (config.validateBignumTags || config.requirePreferredSerialization) &&
                    (innerTag == 2uL || innerTag == 3uL)
                ) {
                    val firstPayloadByte = peekNextByteOrFailTruncated(tokenStartOffset)
                    if (firstPayloadByte == 0) {
                        pendingTagDepth = 0
                        innermostPendingTag = 0uL
                        armPendingStringPayload(arg, isText = false)
                        fail("Non-preferred leading zero byte in bignum tag $innerTag", streamOffset, 0)
                    }
                }
                if (parent != null && parent.major == 2 && parent.bignumTag != 0uL && !parent.bignumSawFirstByte) {
                    val firstPayloadByte = peekNextByteOrFailTruncated(tokenStartOffset)
                    parent.bignumSawFirstByte = true
                    if (firstPayloadByte == 0) {
                        parent.bignumLeadingZero = true
                    }
                }
            }

            return dispatchDecodedToken(
                tokenStartOffset = tokenStartOffset,
                initial = initial,
                major = major,
                info = info,
                arg = arg,
                parent = parent,
                inWindowBignumPeek = false,
            )
        } catch (e: CborException) {
            consumeWindowUpTo(windowPos)
            if (!pendingStringCompletion && !currentTokenCompletedItem) {
                pendingTagDepth = 0
                innermostPendingTag = 0uL
                currentToken = null
                currentItemWindowStart = -1L
                onItemCompleted(suppressValidationError = true)
            }
            throw e
        }
    }

    private fun finishBreakToken(
        tokenStartOffset: Long,
        initial: Int,
        parent: ParserFrame?,
    ): CborTokenType {
        if (pendingTagDepth > 0) {
            fail("Unexpected break after tag $innermostPendingTag", tokenStartOffset, initial)
        }
        if (parent == null) {
            fail("Unexpected break at root", tokenStartOffset, initial)
        }
        if (parent.major == 5 && parent.inValue) {
            fail("Unexpected break in map value", tokenStartOffset, initial)
        }
        if (!parent.indefinite) {
            fail("Unexpected break in definite-length ${containerKind(parent.major)}", tokenStartOffset, initial)
        }
        depth--
        if (parent.major == 2 && parent.bignumTag != 0uL) {
            if (parent.bignumLeadingZero) {
                fail("Non-preferred leading zero byte in bignum tag ${parent.bignumTag}", parent.startOffset, initial)
            }
            if (parent.bignumTotalLen <= 8L) {
                fail(
                    "Non-preferred bignum tag ${parent.bignumTag}: payload (${parent.bignumTotalLen} bytes) fits in 64-bit integer",
                    parent.startOffset,
                    initial,
                )
            }
        }
        currentItemWindowStart = -1L
        currentLength = -1L
        isCurrentIndefinite = true
        val endTok =
            when (parent.major) {
                2 -> CborTokenType.END_INDEFINITE_BYTE_STRING
                3 -> CborTokenType.END_INDEFINITE_TEXT_STRING
                4 -> CborTokenType.END_ARRAY
                else -> CborTokenType.END_MAP
            }
        currentToken = endTok
        onItemCompleted()
        return endTok
    }

    private fun dispatchDecodedToken(
        tokenStartOffset: Long,
        initial: Int,
        major: Int,
        info: Int,
        arg: Long,
        parent: ParserFrame?,
        inWindowBignumPeek: Boolean,
    ): CborTokenType {
        if (major == 6) {
            if (depth + pendingTagDepth + 1 > config.maxNestingDepth) {
                fail("CBOR tag nesting depth exceeds maxNestingDepth (${config.maxNestingDepth})", tokenStartOffset, initial)
            }
            val uTag = arg.toULong()
            pushPendingTag(uTag)
            pendingTagRawSpool.append(currentHeaderBytes, 0, currentHeaderLen)
            rawArgument = uTag
            currentLength = -1L
            isCurrentIndefinite = false
            currentToken = CborTokenType.TAG
            return CborTokenType.TAG
        }

        val hadTags = pendingTagDepth > 0
        val innerTag = innermostPendingTag
        pendingTagDepth = 0
        innermostPendingTag = 0uL

        if (hadTags &&
            (config.validateBignumTags || config.requirePreferredSerialization) &&
            (innerTag == 2uL || innerTag == 3uL) &&
            major != 2
        ) {
            fail("Bignum tag $innerTag requires a byte string, got major type $major", tokenStartOffset, initial)
        }

        when (major) {
            0 -> {
                val uArg = arg.toULong()
                rawArgument = uArg
                currentLength = -1L
                isCurrentIndefinite = false
                currentToken = CborTokenType.UNSIGNED_INTEGER
                if (!hadTags && parent != null && parent.major == 5 && !parent.inValue && uArg <= Long.MAX_VALUE.toULong()) {
                    parent.context.hasFieldId = true
                    parent.context.fieldIdValue = uArg.toLong()
                }
                onItemCompleted()
                return CborTokenType.UNSIGNED_INTEGER
            }
            1 -> {
                val uArg = arg.toULong()
                rawArgument = uArg
                currentLength = -1L
                isCurrentIndefinite = false
                currentToken = CborTokenType.NEGATIVE_INTEGER
                if (!hadTags && parent != null && parent.major == 5 && !parent.inValue && uArg <= Long.MAX_VALUE.toULong()) {
                    parent.context.hasFieldId = true
                    parent.context.fieldIdValue = uArg.toLong().inv()
                }
                onItemCompleted()
                return CborTokenType.NEGATIVE_INTEGER
            }
            2, 3 -> {
                if (info == 31) {
                    if (depth + 1 > config.maxNestingDepth) {
                        fail(
                            "CBOR container nesting depth exceeds maxNestingDepth (${config.maxNestingDepth})",
                            tokenStartOffset,
                            initial,
                        )
                    }
                    val bignumTag =
                        if (hadTags &&
                            (config.validateBignumTags || config.requirePreferredSerialization) &&
                            (innerTag == 2uL || innerTag == 3uL)
                        ) {
                            innerTag
                        } else {
                            0uL
                        }
                    pushFrame(
                        major = major,
                        startOffset = tokenStartOffset,
                        indefinite = true,
                        remaining = -1L,
                        bignumTag = bignumTag,
                        mapKeyTracking = MapKeyTracking.NONE,
                    )
                    currentLength = -1L
                    isCurrentIndefinite = true
                    val tok =
                        if (major == 2) {
                            CborTokenType.START_INDEFINITE_BYTE_STRING
                        } else {
                            CborTokenType.START_INDEFINITE_TEXT_STRING
                        }
                    currentToken = tok
                    return tok
                }

                if (arg < 0L) {
                    fail(
                        "String length ${arg.toULong()} exceeds supported address space",
                        tokenStartOffset,
                        initial,
                    )
                }

                if (major == 2) {
                    if (hadTags &&
                        (config.validateBignumTags || config.requirePreferredSerialization) &&
                        (innerTag == 2uL || innerTag == 3uL)
                    ) {
                        if (inWindowBignumPeek && arg > 0L) {
                            val firstPayloadByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
                            if (firstPayloadByte == 0) {
                                armPendingStringPayload(arg, isText = false)
                                fail("Non-preferred leading zero byte in bignum tag $innerTag", streamOffset, 0)
                            }
                        }
                        if (arg <= 8L) {
                            armPendingStringPayload(arg, isText = false)
                            fail(
                                "Non-preferred bignum tag $innerTag: payload ($arg bytes) fits in 64-bit integer",
                                tokenStartOffset,
                                initial,
                            )
                        }
                    }
                    if (parent != null && parent.major == 2 && parent.bignumTag != 0uL && arg > 0L) {
                        if (inWindowBignumPeek && !parent.bignumSawFirstByte) {
                            val firstPayloadByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
                            parent.bignumSawFirstByte = true
                            if (firstPayloadByte == 0) {
                                parent.bignumLeadingZero = true
                            }
                        }
                        parent.bignumTotalLen += arg
                    }
                }

                armPendingStringPayload(arg, isText = major == 3)
                val tok = if (major == 2) CborTokenType.BYTE_STRING else CborTokenType.TEXT_STRING
                currentToken = tok
                return tok
            }
            4, 5 -> {
                if (info != 31 && arg < 0L) {
                    fail(
                        "Collection length ${arg.toULong()} exceeds supported address space",
                        tokenStartOffset,
                        initial,
                    )
                }
                if (arg != 0L && depth + 1 > config.maxNestingDepth) {
                    fail(
                        "CBOR container nesting depth exceeds maxNestingDepth (${config.maxNestingDepth})",
                        tokenStartOffset,
                        initial,
                    )
                }
                pushFrame(
                    major = major,
                    startOffset = tokenStartOffset,
                    indefinite = info == 31,
                    remaining = arg,
                    bignumTag = 0uL,
                    mapKeyTracking = if (major == 5) effectiveMapKeyTracking() else MapKeyTracking.NONE,
                )
                currentLength = arg
                isCurrentIndefinite = info == 31
                val tok = if (major == 4) CborTokenType.START_ARRAY else CborTokenType.START_MAP
                currentToken = tok
                return tok
            }
            else -> {
                when (info) {
                    in 0..23 -> {
                        rawArgument = arg.toULong()
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.SIMPLE_VALUE
                        onItemCompleted()
                        return CborTokenType.SIMPLE_VALUE
                    }
                    24 -> {
                        if (arg < 32L) {
                            fail(
                                "Two-byte simple value $arg must be at least 32",
                                tokenStartOffset + 1L,
                                arg.toInt(),
                            )
                        }
                        rawArgument = arg.toULong()
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.SIMPLE_VALUE
                        onItemCompleted()
                        return CborTokenType.SIMPLE_VALUE
                    }
                    25 -> {
                        floatValue = halfBitsToDouble(arg.toInt() and 0xffff)
                        floatWidthBytes = 2
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.FLOAT
                        onItemCompleted()
                        return CborTokenType.FLOAT
                    }
                    26 -> {
                        val v = singleBitsToDoublePreservingNaN(arg.toInt())
                        if (config.requirePreferredSerialization && shortestFloatByteWidth(v) < 4) {
                            fail("Non-preferred float32 encoding for $v", tokenStartOffset, initial)
                        }
                        floatValue = v
                        floatWidthBytes = 4
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.FLOAT
                        onItemCompleted()
                        return CborTokenType.FLOAT
                    }
                    27 -> {
                        val v = Double.fromBits(arg)
                        if (config.requirePreferredSerialization && shortestFloatByteWidth(v) < 8) {
                            fail("Non-preferred float64 encoding for $v", tokenStartOffset, initial)
                        }
                        floatValue = v
                        floatWidthBytes = 8
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.FLOAT
                        onItemCompleted()
                        return CborTokenType.FLOAT
                    }
                    else -> fail("Invalid simple value", tokenStartOffset, initial)
                }
            }
        }
    }

    private fun pushFrame(
        major: Int,
        startOffset: Long,
        indefinite: Boolean,
        remaining: Long,
        bignumTag: ULong,
        mapKeyTracking: MapKeyTracking,
    ) {
        val idx = depth
        val frame =
            if (idx < framePool.size) {
                framePool[idx]
            } else {
                val parentCtx = if (idx == 0) rootContext else framePool[idx - 1].context
                ParserFrame(CborReadContext.create(owner = this, parent = parentCtx, nestingDepth = idx + 1)).also {
                    framePool.add(it)
                }
            }
        frame.reset(
            major = major,
            startOffset = startOffset,
            indefinite = indefinite,
            remaining = remaining,
            bignumTag = bignumTag,
            mapKeyTracking = mapKeyTracking,
            maxTrackedMapKeys = config.maxTrackedMapKeys,
        )
        depth = idx + 1
    }

    /**
     * Reads up to [maxLength] bytes from the current definite [CborTokenType.BYTE_STRING] or
     * [CborTokenType.TEXT_STRING] payload into `dst[offset .. offset + maxLength)`.
     * Returns `-1` when all payload bytes of the current string token have been read.
     */
    @JvmOverloads
    @Throws(CborException::class)
    suspend fun readPayloadBytes(
        dst: ByteArray,
        offset: Int = 0,
        maxLength: Int = dst.size - offset,
    ): Int {
        require(offset >= 0 && maxLength >= 0 && offset <= dst.size - maxLength) {
            "Slice (offset=$offset, length=$maxLength) out of bounds for array of size ${dst.size}"
        }
        val tok = currentToken
        check(tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            "readPayloadBytes requires BYTE_STRING or TEXT_STRING token, got $tok"
        }
        if (remainingPayloadBytes == 0L) {
            if (pendingStringCompletion) {
                var utf8Error: CborException? = null
                if (pendingStringIsText && utf8Needed != 0) {
                    try {
                        fail("Truncated UTF-8 code point", utf8LeadOffset, utf8LeadByte)
                    } catch (e: CborException) {
                        utf8Error = e
                    }
                }
                utf8Needed = 0
                utf8CheckSecond = false
                pendingStringCompletion = false
                currentItemWindowStart = -1L
                if (utf8Error != null) {
                    onItemCompleted(suppressValidationError = true)
                    throw utf8Error
                }
                onItemCompleted()
            }
            return -1
        }
        if (maxLength == 0) return 0

        if (!ensureWindowReadable()) {
            val unreadSoFar = payloadBytesReadSoFar
            remainingPayloadBytes = 0L
            utf8Needed = 0
            utf8CheckSecond = false
            pendingStringCompletion = false
            currentItemWindowStart = -1L
            onItemCompleted(suppressValidationError = true)
            failTruncated(currentOffset, unreadCount = unreadSoFar)
        }
        val avail = minOf(windowLen - windowPos, remainingPayloadBytes, maxLength.toLong()).toInt()
        val startPos = windowPos
        val endPos = startPos + avail
        if (pendingStringIsText) {
            try {
                validateUtf8Chunk(window, startPos, endPos, isFinalChunk = avail.toLong() == remainingPayloadBytes)
            } catch (e: CborException) {
                discardRemainingStringPayload()
                throw e
            }
        }
        MemorySegment.copy(window, ValueLayout.JAVA_BYTE, startPos, dst, offset, avail)
        if (activeKeyCaptures > 0) {
            appendWindowRangeToActiveKeys(startPos, endPos)
        }
        windowPos = endPos
        payloadBytesReadSoFar += avail
        remainingPayloadBytes -= avail
        currentItemWindowStart = -1L

        if (remainingPayloadBytes == 0L && pendingStringCompletion) {
            var utf8Error: CborException? = null
            if (pendingStringIsText && utf8Needed != 0) {
                try {
                    fail("Truncated UTF-8 code point", utf8LeadOffset, utf8LeadByte)
                } catch (e: CborException) {
                    utf8Error = e
                }
            }
            utf8Needed = 0
            utf8CheckSecond = false
            pendingStringCompletion = false
            if (utf8Error != null) {
                onItemCompleted(suppressValidationError = true)
                throw utf8Error
            }
            onItemCompleted()
        }
        return avail
    }

    /**
     * Reads the complete byte payload of the current definite [CborTokenType.BYTE_STRING] or
     * [CborTokenType.START_INDEFINITE_BYTE_STRING]. Repeated calls on the same token return
     * the cached payload until [nextToken] advances.
     */
    @Throws(CborException::class)
    suspend fun readBytes(): ByteArray {
        cachedBytes?.let { return it }
        return when (currentToken) {
            CborTokenType.BYTE_STRING -> {
                readBytesDefiniteInWindowOrNull()?.let { return it }
                val total = remainingPayloadBytes.toInt()
                val out = ByteArray(total)
                var pos = 0
                while (pos < total) {
                    val n = readPayloadBytes(out, pos, total - pos)
                    if (n < 0) break
                    pos += n
                }
                if (pendingStringCompletion) {
                    pendingStringCompletion = false
                    onItemCompleted()
                }
                cachedBytes = out
                out
            }
            CborTokenType.START_INDEFINITE_BYTE_STRING -> {
                val savedTagCount = activeTagCount
                val savedInnermost = activeInnermostTag
                val spool = ByteSpool(64)
                while (true) {
                    val tok = nextToken() ?: failTruncated(streamOffset, 0L)
                    if (tok == CborTokenType.END_INDEFINITE_BYTE_STRING) break
                    check(tok == CborTokenType.BYTE_STRING) { "Expected BYTE_STRING chunk, got $tok" }
                    val chunk = readBytes()
                    spool.append(chunk, 0, chunk.size)
                }
                val result = spool.toByteArray()
                cachedBytes = result
                activeTagCount = savedTagCount
                activeInnermostTag = savedInnermost
                result
            }
            else -> error("readBytes requires BYTE_STRING or START_INDEFINITE_BYTE_STRING, got $currentToken")
        }
    }

    private fun readBytesDefiniteInWindowOrNull(): ByteArray? {
        if (remainingPayloadBytes > Int.MAX_VALUE) {
            throw CborException(
                "Byte string length $remainingPayloadBytes exceeds ByteArray limit; use readPayloadBytes",
                offset = currentOffset,
                containerPath = containerPath(),
            )
        }
        val total = remainingPayloadBytes.toInt()
        if (total == 0) {
            if (pendingStringCompletion) {
                pendingStringCompletion = false
                onItemCompleted()
            }
            val empty = EMPTY_BYTES
            cachedBytes = empty
            return empty
        }
        if (windowLen - windowPos >= total) {
            val startPos = windowPos
            val endPos = startPos + total
            val out = ByteArray(total)
            MemorySegment.copy(window, ValueLayout.JAVA_BYTE, startPos, out, 0, total)
            if (activeKeyCaptures > 0) {
                appendWindowRangeToActiveKeys(startPos, endPos)
            }
            windowPos = endPos
            payloadBytesReadSoFar += total
            remainingPayloadBytes = 0L
            pendingStringCompletion = false
            currentItemWindowStart = -1L
            onItemCompleted()
            cachedBytes = out
            return out
        }
        return null
    }

    /**
     * Reads and decodes the complete UTF-8 string of the current definite [CborTokenType.TEXT_STRING]
     * or [CborTokenType.START_INDEFINITE_TEXT_STRING]. Repeated calls on the same token return
     * the cached string until [nextToken] advances.
     */
    @Throws(CborException::class)
    suspend fun readText(): String {
        cachedText?.let { return it }
        return when (currentToken) {
            CborTokenType.TEXT_STRING -> {
                readTextDefiniteInWindowOrNull()?.let { return it }
                val mapKeyFrame =
                    if (depth > 0 && activeTagCount == 0) {
                        framePool[depth - 1].takeIf { it.major == 5 && !it.inValue }
                    } else {
                        null
                    }
                val total = remainingPayloadBytes.toInt()
                val out = ByteArray(total)
                var pos = 0
                while (pos < total) {
                    val n = readPayloadBytes(out, pos, total - pos)
                    if (n < 0) break
                    pos += n
                }
                val decoded = out.decodeToString()
                if (mapKeyFrame != null) {
                    mapKeyFrame.context.cachedCurrentName = decoded
                }
                cachedText = decoded
                decoded
            }
            CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                val savedTagCount = activeTagCount
                val savedInnermost = activeInnermostTag
                val mapKeyFrame =
                    if (depth > 1 && savedTagCount == 0) {
                        framePool[depth - 2].takeIf { it.major == 5 && !it.inValue }
                    } else {
                        null
                    }
                val sb = StringBuilder()
                while (true) {
                    val tok = nextToken() ?: failTruncated(streamOffset, 0L)
                    if (tok == CborTokenType.END_INDEFINITE_TEXT_STRING) break
                    check(tok == CborTokenType.TEXT_STRING) { "Expected TEXT_STRING chunk, got $tok" }
                    sb.append(readText())
                }
                val decoded = sb.toString()
                if (mapKeyFrame != null) {
                    mapKeyFrame.context.cachedCurrentName = decoded
                }
                cachedText = decoded
                activeTagCount = savedTagCount
                activeInnermostTag = savedInnermost
                decoded
            }
            else -> error("readText requires TEXT_STRING or START_INDEFINITE_TEXT_STRING, got $currentToken")
        }
    }

    private fun readTextDefiniteInWindowOrNull(): String? {
        if (remainingPayloadBytes > Int.MAX_VALUE) {
            throw CborException(
                "Text string length $remainingPayloadBytes exceeds String byte array limit; use readPayloadBytes",
                offset = currentOffset,
                containerPath = containerPath(),
            )
        }
        val mapKeyFrame =
            if (depth > 0 && activeTagCount == 0) {
                framePool[depth - 1].takeIf { it.major == 5 && !it.inValue }
            } else {
                null
            }
        val total = remainingPayloadBytes.toInt()
        if (total == 0) {
            if (pendingStringCompletion) {
                pendingStringCompletion = false
                onItemCompleted()
            }
            if (mapKeyFrame != null) {
                mapKeyFrame.context.cachedCurrentName = ""
            }
            cachedText = ""
            return ""
        }
        if (windowLen - windowPos >= total) {
            val startPos = windowPos
            val endPos = startPos + total
            try {
                validateUtf8Chunk(window, startPos, endPos, isFinalChunk = true)
            } catch (e: CborException) {
                if (activeKeyCaptures > 0) {
                    appendWindowRangeToActiveKeys(startPos, endPos)
                }
                consumeWindowUpTo(endPos)
                payloadBytesReadSoFar += total
                remainingPayloadBytes = 0L
                utf8Needed = 0
                utf8CheckSecond = false
                pendingStringCompletion = false
                currentItemWindowStart = -1L
                onItemCompleted(suppressValidationError = true)
                throw e
            }
            val bytes = ByteArray(total)
            MemorySegment.copy(window, ValueLayout.JAVA_BYTE, startPos, bytes, 0, total)
            if (activeKeyCaptures > 0) {
                appendWindowRangeToActiveKeys(startPos, endPos)
            }
            windowPos = endPos
            payloadBytesReadSoFar += total
            remainingPayloadBytes = 0L
            utf8Needed = 0
            utf8CheckSecond = false
            pendingStringCompletion = false
            currentItemWindowStart = -1L
            onItemCompleted()
            val decoded = bytes.decodeToString()
            if (mapKeyFrame != null) {
                mapKeyFrame.context.cachedCurrentName = decoded
            }
            cachedText = decoded
            return decoded
        }
        return null
    }

    /**
     * Skips all nested tokens of the currently open structure (`START_ARRAY`, `START_MAP`,
     * `START_INDEFINITE_BYTE_STRING`, `START_INDEFINITE_TEXT_STRING`), definite string payload,
     * or [CborTokenType.TAG] chain (and its enclosed scalar, string, or container item) while
     * still validating CBOR framing, UTF-8, and configured decoder rules in constant memory.
     */
    @Throws(CborException::class)
    suspend fun skipChildren() {
        var tok = currentToken ?: return
        if (tok == CborTokenType.TAG) {
            while (tok == CborTokenType.TAG) {
                tok = nextToken() ?: failTruncated(streamOffset, 0L)
            }
        }
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            if (!trySkipDefiniteStringInWindow()) {
                finishPendingStringPayload()
            }
            return
        }
        if (!tok.isStructureStart) return
        val targetDepth = depth - 1
        while (depth > targetDepth) {
            prepareNextTokenTransition()
            val next = tryNextTokenFast() ?: nextTokenSlow()
            if (next == null) failTruncated(streamOffset, 0L)
        }
    }

    private fun trySkipDefiniteStringInWindow(): Boolean {
        if (!pendingStringCompletion) return true
        val rem = remainingPayloadBytes
        if (windowLen - windowPos < rem) return false
        completeDefiniteStringInWindow(rem)
        return true
    }

    private fun completeDefiniteStringInWindow(rem: Long) {
        val startPos = windowPos
        val endPos = startPos + rem
        var utf8Error: CborException? = null
        if (rem > 0L) {
            if (pendingStringIsText) {
                try {
                    validateUtf8Chunk(window, startPos, endPos, isFinalChunk = true)
                } catch (e: CborException) {
                    utf8Error = e
                }
            }
            if (activeKeyCaptures > 0) {
                appendWindowRangeToActiveKeys(startPos, endPos)
            }
            windowPos = endPos
            payloadBytesReadSoFar += rem
            remainingPayloadBytes = 0L
        }
        if (utf8Error == null && pendingStringIsText && utf8Needed != 0) {
            try {
                fail("Truncated UTF-8 code point", utf8LeadOffset, utf8LeadByte)
            } catch (e: CborException) {
                utf8Error = e
            }
        }
        utf8Needed = 0
        utf8CheckSecond = false
        pendingStringCompletion = false
        currentItemWindowStart = -1L
        if (utf8Error != null) {
            consumeWindowUpTo(windowPos)
            onItemCompleted(suppressValidationError = true)
            throw utf8Error
        }
        onItemCompleted()
    }

    private fun armPendingStringPayload(
        arg: Long,
        isText: Boolean,
    ) {
        currentLength = arg
        isCurrentIndefinite = false
        remainingPayloadBytes = arg
        payloadBytesReadSoFar = 0L
        pendingStringCompletion = true
        pendingStringIsText = isText
        utf8Needed = 0
        utf8CheckSecond = false
    }

    /**
     * Materializes the next complete [CborDataItem] from the stream, or returns `null` at clean root EOF.
     * Preserves raw wire slices across pipe refills so [Cbor.rawSliceOrNull] remains lossless.
     */
    @Throws(CborException::class)
    suspend fun readDataItemOrNull(): CborDataItem? = readNextItemInternal(initialTag = null, allowRootEof = true)

    /**
     * Materializes the next complete [CborDataItem] from the stream, throwing [CborException] at EOF.
     * Preserves raw wire slices across pipe refills so [Cbor.rawSliceOrNull] remains lossless.
     */
    @Throws(CborException::class)
    suspend fun readDataItem(): CborDataItem = readNextItemInternal(initialTag = null, allowRootEof = false)!!

    @JvmSynthetic
    internal suspend fun readRootWithPendingTag(tag: CborTag?): CborDataItem? =
        readNextItemInternal(initialTag = tag, allowRootEof = true)

    /**
     * Materializes the complete [CborDataItem] (including any enclosing tags) starting at [currentToken],
     * detaching or pinning its wire bytes across pipe window refills so [Cbor.rawSliceOrNull] and
     * `KeepRaw.fromDataItem` remain lossless.
     */
    @Throws(CborException::class)
    suspend fun readCurrentDataItem(): CborDataItem {
        val tok =
            currentToken ?: throw CborException(
                "No current token to materialize at offset $streamOffset; call nextToken() first",
                offset = streamOffset,
                containerPath = containerPath(),
            )
        if (tok.isStructureEnd) {
            throw CborException(
                "Cannot materialize CborDataItem from structure-end token $tok at offset $currentOffset",
                offset = currentOffset,
                containerPath = containerPath(),
            )
        }

        // Case 1: Scalar already completed during nextToken()
        if (tok == CborTokenType.UNSIGNED_INTEGER ||
            tok == CborTokenType.NEGATIVE_INTEGER ||
            tok == CborTokenType.SIMPLE_VALUE ||
            tok == CborTokenType.FLOAT
        ) {
            if (currentItemWindowStart >= 0L) {
                val startInWin = currentItemWindowStart
                val endInWin = windowPos
                retainWindowRange(startInWin, endInWin)
                val slice = window.asSlice(startInWin, endInWin - startInWin)
                currentItemWindowStart = -1L
                return CborReader(slice, baseOffset = currentItemStartOffset, config = config).read()
            }
            val totalBytes = pendingTagRawSpool.size + currentHeaderLen
            val raw = ByteArray(totalBytes)
            pendingTagRawSpool.copyInto(raw, 0)
            currentHeaderBytes.copyInto(raw, pendingTagRawSpool.size, 0, currentHeaderLen)
            return CborReader(MemorySegment.ofArray(raw), baseOffset = currentItemStartOffset, config = config).read()
        }

        // Case 2: Definite string (either cached from readText/readBytes or before payload bytes consumed)
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            if (tok == CborTokenType.TEXT_STRING && cachedText != null) {
                val text = cachedText!!
                cachedText = null
                return CborTextString(text, tag = buildActiveCborTagChain())
            }
            if (tok == CborTokenType.BYTE_STRING && cachedBytes != null) {
                val bytes = cachedBytes!!
                cachedBytes = null
                return CborByteString(bytes, tag = buildActiveCborTagChain())
            }
            check(payloadBytesReadSoFar == 0L) {
                "Cannot materialize $tok at offset $currentOffset after partial payload read ($payloadBytesReadSoFar bytes)"
            }
            val payloadLen = remainingPayloadBytes
            if (currentItemWindowStart >= 0L && windowLen - windowPos >= payloadLen) {
                val startInWin = currentItemWindowStart
                val endInWin = windowPos + payloadLen
                val slice = window.asSlice(startInWin, endInWin - startInWin)
                val fastReader = CborReader(slice, baseOffset = currentItemStartOffset, config = config)
                val item =
                    try {
                        fastReader.read()
                    } catch (e: CborException) {
                        val consumedEnd = minOf(endInWin, maxOf(windowPos, startInWin + maxOf(1L, fastReader.position)))
                        if (activeKeyCaptures > 0 && endInWin > windowPos) {
                            appendWindowRangeToActiveKeys(windowPos, endInWin)
                        }
                        consumeWindowUpTo(maxOf(consumedEnd, endInWin))
                        payloadBytesReadSoFar += payloadLen
                        remainingPayloadBytes = 0L
                        utf8Needed = 0
                        utf8CheckSecond = false
                        pendingStringCompletion = false
                        currentItemWindowStart = -1L
                        onItemCompleted(suppressValidationError = true)
                        throw e
                    }
                if (activeKeyCaptures > 0) {
                    appendWindowRangeToActiveKeys(windowPos, endInWin)
                }
                retainWindowRange(startInWin, endInWin)
                remainingPayloadBytes = 0L
                utf8Needed = 0
                utf8CheckSecond = false
                pendingStringCompletion = false
                currentItemWindowStart = -1L
                onItemCompleted()
                return item
            }
            val spool = WireSpool(maxOf(64L, pendingTagRawSpool.size + currentHeaderLen + minOf(payloadLen, 65_536L)))
            spool.append(pendingTagRawSpool.buffer, 0, pendingTagRawSpool.size)
            spool.append(currentHeaderBytes, 0, currentHeaderLen)
            currentItemWindowStart = -1L
            val item =
                try {
                    copyBytesFromStreamToSpool(payloadLen, spool, itemBaseOffset = currentItemStartOffset)
                    val seg = spool.toSegment()
                    parseSpooledSegment(seg, baseOffset = currentItemStartOffset)
                } catch (e: CborException) {
                    consumeWindowUpTo(windowPos)
                    remainingPayloadBytes = 0L
                    utf8Needed = 0
                    utf8CheckSecond = false
                    pendingStringCompletion = false
                    onItemCompleted(suppressValidationError = true)
                    throw e
                }
            consumeWindowUpTo(windowPos)
            remainingPayloadBytes = 0L
            utf8Needed = 0
            utf8CheckSecond = false
            pendingStringCompletion = false
            onItemCompleted()
            return item
        }

        // Case 3: TAG token — read the rest of the tagged item and return tagged CborDataItem
        if (tok == CborTokenType.TAG) {
            if (currentItemWindowStart >= 0L) {
                val startInWin = currentItemWindowStart
                val availSlice = window.asSlice(startInWin, windowLen - startInWin)
                val fastReader = CborReader(availSlice, baseOffset = currentItemStartOffset, config = config)
                try {
                    val item = fastReader.read()
                    val endInWin = startInWin + fastReader.position
                    if (activeKeyCaptures > 0 && endInWin > windowPos) {
                        appendWindowRangeToActiveKeys(windowPos, endInWin)
                    }
                    retainWindowRange(startInWin, endInWin)
                    pendingTagDepth = 0
                    innermostPendingTag = 0uL
                    currentItemWindowStart = -1L
                    onItemCompleted()
                    return item
                } catch (_: CborReader.Incomplete) {
                    // Spans chunk boundary; fall through to spool
                } catch (e: CborException) {
                    val endInWin = minOf(windowLen, maxOf(windowPos, startInWin + maxOf(1L, fastReader.position)))
                    if (activeKeyCaptures > 0 && endInWin > windowPos) {
                        appendWindowRangeToActiveKeys(windowPos, endInWin)
                    }
                    consumeWindowUpTo(endInWin)
                    pendingTagDepth = 0
                    innermostPendingTag = 0uL
                    currentItemWindowStart = -1L
                    onItemCompleted(suppressValidationError = true)
                    throw e
                }
            }
            val spool = WireSpool(64L)
            spool.append(pendingTagRawSpool.buffer, 0, pendingTagRawSpool.size)
            pendingTagDepth = 0
            innermostPendingTag = 0uL
            currentItemWindowStart = -1L
            spoolRemainingSubtree(spool, initialFrameCode = 0L)
            val seg = spool.toSegment()
            val item =
                try {
                    parseSpooledSegment(seg, baseOffset = currentItemStartOffset)
                } catch (e: CborException) {
                    consumeWindowUpTo(windowPos)
                    onItemCompleted(suppressValidationError = true)
                    throw e
                }
            consumeWindowUpTo(windowPos)
            onItemCompleted()
            return item
        }

        // Case 4: Structure start (START_ARRAY, START_MAP, START_INDEFINITE_BYTE_STRING, START_INDEFINITE_TEXT_STRING)
        val openedFrame = framePool[--depth]
        val openedMajor = openedFrame.major
        val openedIndefinite = openedFrame.indefinite
        val openedRemaining = openedFrame.remaining
        if (currentItemWindowStart >= 0L) {
            val startInWin = currentItemWindowStart
            val availSlice = window.asSlice(startInWin, windowLen - startInWin)
            val fastReader = CborReader(availSlice, baseOffset = currentItemStartOffset, config = config)
            try {
                val item = fastReader.read()
                val endInWin = startInWin + fastReader.position
                if (activeKeyCaptures > 0 && endInWin > windowPos) {
                    appendWindowRangeToActiveKeys(windowPos, endInWin)
                }
                retainWindowRange(startInWin, endInWin)
                currentItemWindowStart = -1L
                onItemCompleted()
                return item
            } catch (_: CborReader.Incomplete) {
                // Spans chunk boundary; fall through to spool
            } catch (e: CborException) {
                val endInWin = minOf(windowLen, maxOf(windowPos, startInWin + maxOf(1L, fastReader.position)))
                if (activeKeyCaptures > 0 && endInWin > windowPos) {
                    appendWindowRangeToActiveKeys(windowPos, endInWin)
                }
                consumeWindowUpTo(endInWin)
                currentItemWindowStart = -1L
                onItemCompleted(suppressValidationError = true)
                throw e
            }
        }

        val spool = WireSpool(128L)
        spool.append(pendingTagRawSpool.buffer, 0, pendingTagRawSpool.size)
        spool.append(currentHeaderBytes, 0, currentHeaderLen)
        currentItemWindowStart = -1L
        val initialFrameCode =
            when (openedMajor) {
                2 -> SCAN_INDEF_BYTES
                3 -> SCAN_INDEF_TEXT
                4 -> {
                    if (openedIndefinite) {
                        SCAN_INDEF_ARRAY
                    } else if (openedRemaining > Int.MAX_VALUE.toLong()) {
                        0L
                    } else {
                        openedRemaining
                    }
                }
                else -> {
                    if (openedIndefinite) {
                        SCAN_INDEF_MAP_KEY
                    } else if (openedRemaining > Int.MAX_VALUE.toLong()) {
                        0L
                    } else {
                        openedRemaining * 2L
                    }
                }
            }
        if (initialFrameCode != 0L) {
            spoolRemainingSubtree(spool, initialFrameCode = initialFrameCode)
        }
        val seg = spool.toSegment()
        val item =
            try {
                parseSpooledSegment(seg, baseOffset = currentItemStartOffset)
            } catch (e: CborException) {
                consumeWindowUpTo(windowPos)
                onItemCompleted(suppressValidationError = true)
                throw e
            }
        consumeWindowUpTo(windowPos)
        onItemCompleted()
        return item
    }

    private fun buildActiveCborTagChain(): CborTag? {
        if (activeTagCount == 0) return null
        var cur: CborTag? = null
        for (i in 0 until activeTagCount) {
            cur = CborTag(pendingTagValues[i].toULong(), tag = cur)
        }
        return cur
    }

    private suspend fun readNextItemInternal(
        initialTag: CborTag?,
        allowRootEof: Boolean,
    ): CborDataItem? {
        if (closed) {
            if (allowRootEof) return null
            val eofOffset = streamOffset
            throw CborException(
                message = "Parser is closed at offset $eofOffset",
                offset = eofOffset,
                containerPath = "$",
            )
        }
        prepareNextTokenTransition()
        if (pendingStringCompletion) {
            finishPendingStringPayload()
        }
        popCompletedDefiniteFrames()
        if (!ensureWindowReadable()) {
            if (pendingTagDepth > 0 || depth > 0) {
                failTruncated(streamOffset, unreadCount = 0L)
            }
            if (allowRootEof) return null
            val eofOffset = streamOffset
            throw CborException(
                message = "End of CBOR input at offset $eofOffset (unread=0, capacity=$sourceCapacity)",
                offset = eofOffset,
                containerPath = "$",
            )
        }

        val baseOffset = streamOffset
        onItemStartingInParent(baseOffset)

        // Fast zero-copy path when complete item already resides in current contiguous window
        val startInWin = windowPos
        val availSlice = window.asSlice(startInWin, windowLen - startInWin)
        val fastReader = CborReader(availSlice, pendingTag = initialTag, baseOffset = baseOffset, config = config)
        try {
            val item = fastReader.read()
            val endInWin = startInWin + fastReader.position
            if (activeKeyCaptures > 0) {
                appendWindowRangeToActiveKeys(startInWin, endInWin)
            }
            retainWindowRange(startInWin, endInWin)
            currentToken = null
            currentItemWindowStart = -1L
            onItemCompleted()
            return item
        } catch (_: CborReader.Incomplete) {
            // Item spans across chunk boundary or awaits producer bytes; spool wire bytes
        } catch (e: CborException) {
            val endInWin = minOf(windowLen, startInWin + maxOf(1L, fastReader.position))
            if (activeKeyCaptures > 0) {
                appendWindowRangeToActiveKeys(startInWin, endInWin)
            }
            consumeWindowUpTo(endInWin)
            currentToken = null
            currentItemWindowStart = -1L
            onItemCompleted(suppressValidationError = true)
            throw e
        }

        val spool = WireSpool(maxOf(64L, windowLen - startInWin))
        spoolRemainingSubtree(spool, initialFrameCode = 0L)
        val seg = spool.toSegment()
        val item =
            try {
                parseSpooledSegment(seg, baseOffset = baseOffset, pendingTag = initialTag)
            } catch (e: CborException) {
                consumeWindowUpTo(windowPos)
                currentToken = null
                currentItemWindowStart = -1L
                onItemCompleted(suppressValidationError = true)
                throw e
            }
        consumeWindowUpTo(windowPos)
        currentToken = null
        currentItemWindowStart = -1L
        onItemCompleted()
        return item
    }

    private fun parseSpooledSegment(
        seg: MemorySegment,
        baseOffset: Long,
        pendingTag: CborTag? = null,
    ): CborDataItem {
        val reader = CborReader(seg, pendingTag = pendingTag, baseOffset = baseOffset, config = config)
        return try {
            reader.read()
        } catch (_: CborReader.Incomplete) {
            val failOffset = reader.streamPosition
            val path = reader.currentContainerPath()
            val offending =
                if (reader.position < seg.byteSize()) {
                    seg.get(ValueLayout.JAVA_BYTE, reader.position).toInt() and 0xff
                } else {
                    null
                }
            throw CborException(
                message = "Truncated CBOR input at offset $failOffset in $path (unread=${seg.byteSize()}, capacity=$sourceCapacity)",
                offset = failOffset,
                offendingByte = offending,
                containerPath = path,
            )
        }
    }

    /**
     * Vectorized structural scanner that copies wire bytes from contiguous pipe windows into [spool]
     * in bulk slices until one complete CBOR item (or the open container denoted by [initialFrameCode])
     * finishes, or until EOF / malformed byte (which [CborReader] diagnoses with exact stream context).
     */
    private suspend fun spoolRemainingSubtree(
        spool: WireSpool,
        initialFrameCode: Long,
    ) {
        var stack = LongArray(16)
        var sp = 0

        fun push(code: Long) {
            if (sp == stack.size) stack = stack.copyOf(stack.size * 2)
            stack[sp++] = code
        }

        fun completeOneScannedItem() {
            while (sp > 0) {
                val parentCode = stack[sp - 1]
                if (parentCode > 0L) {
                    val next = parentCode - 1L
                    if (next == 0L) {
                        sp--
                    } else {
                        stack[sp - 1] = next
                        break
                    }
                } else if (parentCode == SCAN_INDEF_MAP_KEY) {
                    stack[sp - 1] = SCAN_INDEF_MAP_VAL
                    break
                } else if (parentCode == SCAN_INDEF_MAP_VAL) {
                    stack[sp - 1] = SCAN_INDEF_MAP_KEY
                    break
                } else {
                    break
                }
            }
        }

        if (initialFrameCode != 0L) {
            push(initialFrameCode)
        }

        var awaitingTaggedTarget = initialFrameCode == 0L

        outer@ while (sp > 0 || awaitingTaggedTarget) {
            if (windowPos >= windowLen && !ensureWindowReadable()) return
            val seg = window
            val limit = windowLen
            var p = windowPos
            val batchStart = p

            fun flushBatch() {
                val len = p - batchStart
                if (len > 0L) {
                    spool.appendSegment(seg, batchStart, len)
                    if (activeKeyCaptures > 0) {
                        appendWindowRangeToActiveKeys(batchStart, p)
                    }
                    windowPos = p
                }
            }

            while ((sp > 0 || awaitingTaggedTarget) && p < limit) {
                val b = seg.get(ValueLayout.JAVA_BYTE, p).toInt() and 0xff
                val major = b ushr 5
                val info = b and 31
                val top = if (sp > 0) stack[sp - 1] else 0L

                if (b == 0xff) {
                    p++
                    if (awaitingTaggedTarget && sp == 0) {
                        flushBatch()
                        return
                    }
                    when (top) {
                        SCAN_INDEF_BYTES,
                        SCAN_INDEF_TEXT,
                        SCAN_INDEF_ARRAY,
                        SCAN_INDEF_MAP_KEY,
                        -> sp--
                        else -> {
                            flushBatch()
                            return
                        }
                    }
                    awaitingTaggedTarget = false
                    completeOneScannedItem()
                    continue
                }

                if (top == SCAN_INDEF_BYTES && (major != 2 || info == 31)) {
                    p++
                    flushBatch()
                    return
                }
                if (top == SCAN_INDEF_TEXT && (major != 3 || info == 31)) {
                    p++
                    flushBatch()
                    return
                }
                if (info in 28..30) {
                    p++
                    flushBatch()
                    return
                }
                if (info == 31 && major !in 2..5) {
                    p++
                    flushBatch()
                    return
                }

                if (info == 31) {
                    p++
                    val code =
                        when (major) {
                            2 -> SCAN_INDEF_BYTES
                            3 -> SCAN_INDEF_TEXT
                            4 -> SCAN_INDEF_ARRAY
                            else -> SCAN_INDEF_MAP_KEY
                        }
                    push(code)
                    awaitingTaggedTarget = false
                    continue
                }

                val argCount =
                    when (info) {
                        in 0..23 -> 0
                        24 -> 1
                        25 -> 2
                        26 -> 4
                        else -> 8
                    }

                var arg: Long
                if (limit - (p + 1L) >= argCount) {
                    val argPos = p + 1L
                    arg =
                        when (argCount) {
                            0 -> info.toLong()
                            1 -> seg.get(ValueLayout.JAVA_BYTE, argPos).toLong() and 0xffL
                            2 -> java.lang.Short.reverseBytes(seg.get(ValueLayout.JAVA_SHORT_UNALIGNED, argPos)).toLong() and 0xffffL
                            4 -> Integer.reverseBytes(seg.get(ValueLayout.JAVA_INT_UNALIGNED, argPos)).toLong() and 0xffffffffL
                            else -> java.lang.Long.reverseBytes(seg.get(ValueLayout.JAVA_LONG_UNALIGNED, argPos))
                        }
                    p = argPos + argCount
                } else {
                    // Header straddles window boundary: flush preceding bytes and read across windows
                    p++
                    flushBatch()
                    arg = 0L
                    repeat(argCount) {
                        if (!ensureWindowReadable()) return
                        arg = (arg shl 8) or readByteIntoSpool(spool).toLong()
                    }
                    if (major == 6) {
                        awaitingTaggedTarget = true
                        continue@outer
                    }
                    awaitingTaggedTarget = false
                    when (major) {
                        2, 3 -> {
                            if (arg < 0L) return
                            if (!tryCopyBytesFromStreamToSpool(arg, spool)) return
                        }
                        4, 5 -> {
                            if (arg < 0L || arg > Int.MAX_VALUE.toLong()) return
                            val slots = if (major == 5) arg * 2L else arg
                            if (slots > 0L) {
                                push(slots)
                                continue@outer
                            }
                        }
                    }
                    completeOneScannedItem()
                    continue@outer
                }

                if (major == 6) {
                    awaitingTaggedTarget = true
                    continue
                }

                awaitingTaggedTarget = false

                when (major) {
                    2, 3 -> {
                        if (arg < 0L) {
                            flushBatch()
                            return
                        }
                        val remInWin = limit - p
                        if (arg <= remInWin) {
                            p += arg
                        } else {
                            p = limit
                            flushBatch()
                            if (!tryCopyBytesFromStreamToSpool(arg - remInWin, spool)) return
                            completeOneScannedItem()
                            continue@outer
                        }
                    }
                    4, 5 -> {
                        if (arg < 0L || arg > Int.MAX_VALUE.toLong()) {
                            flushBatch()
                            return
                        }
                        val slots = if (major == 5) arg * 2L else arg
                        if (slots > 0L) {
                            push(slots)
                            continue
                        }
                    }
                }

                completeOneScannedItem()
            }

            flushBatch()
        }
    }

    private fun readByteIntoSpool(spool: WireSpool): Int {
        val pos = windowPos
        val b = window.get(ValueLayout.JAVA_BYTE, pos).toInt() and 0xff
        spool.appendByte(b)
        if (activeKeyCaptures > 0) {
            appendWindowRangeToActiveKeys(pos, pos + 1L)
        }
        windowPos = pos + 1L
        return b
    }

    private suspend fun tryCopyBytesFromStreamToSpool(
        count: Long,
        spool: WireSpool,
    ): Boolean {
        var rem = count
        while (rem > 0L) {
            if (!ensureWindowReadable()) return false
            val chunk = minOf(rem, windowLen - windowPos)
            val startPos = windowPos
            val endPos = startPos + chunk
            spool.appendSegment(window, startPos, chunk)
            if (activeKeyCaptures > 0) {
                appendWindowRangeToActiveKeys(startPos, endPos)
            }
            windowPos = endPos
            rem -= chunk
        }
        return true
    }

    private suspend fun copyBytesFromStreamToSpool(
        count: Long,
        spool: WireSpool,
        itemBaseOffset: Long,
    ) {
        if (!tryCopyBytesFromStreamToSpool(count, spool)) {
            val seg = spool.toSegment()
            parseSpooledSegment(seg, baseOffset = itemBaseOffset)
        }
    }

    private suspend fun finishPendingStringPayload() {
        var rem = remainingPayloadBytes
        val isText = pendingStringIsText
        while (rem > 0L) {
            if (!ensureWindowReadable()) {
                val unreadSoFar = payloadBytesReadSoFar
                remainingPayloadBytes = 0L
                utf8Needed = 0
                utf8CheckSecond = false
                pendingStringCompletion = false
                currentItemWindowStart = -1L
                onItemCompleted(suppressValidationError = true)
                failTruncated(currentOffset, unreadCount = unreadSoFar)
            }
            val chunk = minOf(rem, windowLen - windowPos)
            val startPos = windowPos
            val endPos = startPos + chunk
            if (isText) {
                try {
                    validateUtf8Chunk(window, startPos, endPos, isFinalChunk = chunk == rem)
                } catch (e: CborException) {
                    discardRemainingStringPayload()
                    throw e
                }
            }
            if (activeKeyCaptures > 0) {
                appendWindowRangeToActiveKeys(startPos, endPos)
            }
            windowPos = endPos
            payloadBytesReadSoFar += chunk
            rem -= chunk
            remainingPayloadBytes = rem
        }
        var utf8Error: CborException? = null
        if (isText && utf8Needed != 0) {
            try {
                fail("Truncated UTF-8 code point", utf8LeadOffset, utf8LeadByte)
            } catch (e: CborException) {
                utf8Error = e
            }
        }
        utf8Needed = 0
        utf8CheckSecond = false
        pendingStringCompletion = false
        currentItemWindowStart = -1L
        if (utf8Error != null) {
            consumeWindowUpTo(windowPos)
            onItemCompleted(suppressValidationError = true)
            throw utf8Error
        }
        onItemCompleted()
    }

    private suspend fun discardRemainingStringPayload() {
        var rem = remainingPayloadBytes
        while (rem > 0L) {
            if (!ensureWindowReadable()) break
            val chunk = minOf(rem, windowLen - windowPos)
            val startPos = windowPos
            val endPos = startPos + chunk
            if (activeKeyCaptures > 0) {
                appendWindowRangeToActiveKeys(startPos, endPos)
            }
            windowPos = endPos
            payloadBytesReadSoFar += chunk
            rem -= chunk
            remainingPayloadBytes = rem
        }
        consumeWindowUpTo(windowPos)
        remainingPayloadBytes = 0L
        utf8Needed = 0
        utf8CheckSecond = false
        pendingStringCompletion = false
        currentItemWindowStart = -1L
        onItemCompleted(suppressValidationError = true)
    }

    private fun discardRemainingStringPayloadBlocking() {
        var rem = remainingPayloadBytes
        while (rem > 0L && tryEnsureWindowReadable()) {
            val chunk = minOf(rem, windowLen - windowPos)
            val startPos = windowPos
            val endPos = startPos + chunk
            if (activeKeyCaptures > 0) {
                appendWindowRangeToActiveKeys(startPos, endPos)
            }
            windowPos = endPos
            payloadBytesReadSoFar += chunk
            rem -= chunk
            remainingPayloadBytes = rem
        }
        if (rem > 0L && !isInMemorySlice) {
            runBlocking { discardRemainingStringPayload() }
            return
        }
        consumeWindowUpTo(windowPos)
        remainingPayloadBytes = 0L
        utf8Needed = 0
        utf8CheckSecond = false
        pendingStringCompletion = false
        currentItemWindowStart = -1L
        onItemCompleted(suppressValidationError = true)
    }

    private fun validateUtf8Chunk(
        seg: MemorySegment,
        start: Long,
        end: Long,
        isFinalChunk: Boolean,
    ) {
        var p = start

        // Finish any multi-byte UTF-8 sequence carried over from the previous pipe chunk
        while (utf8Needed > 0 && p < end) {
            val bOffset = windowBaseOffset + p
            val b = seg.get(ValueLayout.JAVA_BYTE, p++).toInt() and 0xff
            if (b !in 0x80..0xbf) {
                fail("Invalid UTF-8 continuation byte", bOffset, b)
            }
            if (utf8CheckSecond) {
                val first = utf8LeadByte
                if ((first == 0xe0 && b < 0xa0) || (first == 0xed && b >= 0xa0) ||
                    (first == 0xf0 && b < 0x90) || (first == 0xf4 && b >= 0x90)
                ) {
                    fail("Invalid UTF-8 scalar value", bOffset, b)
                }
                utf8CheckSecond = false
            }
            utf8Needed--
        }

        // Fast 8-byte SWAR ASCII scan
        while (end - p >= 8L) {
            val word = seg.get(ValueLayout.JAVA_LONG_UNALIGNED, p)
            if ((word and -0x7f7f7f7f7f7f7f80L) == 0L) {
                p += 8L
            } else {
                break
            }
        }

        while (p < end) {
            val firstPos = p
            val first = seg.get(ValueLayout.JAVA_BYTE, p++).toInt() and 0xff
            if (first < 0x80) continue
            val firstStreamOffset = windowBaseOffset + firstPos
            val count =
                when (first) {
                    in 0xc2..0xdf -> 1
                    in 0xe0..0xef -> 2
                    in 0xf0..0xf4 -> 3
                    else -> fail("Invalid UTF-8 leading byte", firstStreamOffset, first)
                }
            if (end - p >= count) {
                val secondPos = p
                val second = seg.get(ValueLayout.JAVA_BYTE, p).toInt() and 0xff
                if (second !in 0x80..0xbf) {
                    fail("Invalid UTF-8 continuation byte", windowBaseOffset + secondPos, second)
                }
                if ((first == 0xe0 && second < 0xa0) || (first == 0xed && second >= 0xa0) ||
                    (first == 0xf0 && second < 0x90) || (first == 0xf4 && second >= 0x90)
                ) {
                    fail("Invalid UTF-8 scalar value", windowBaseOffset + secondPos, second)
                }
                p++
                repeat(count - 1) {
                    val contPos = p
                    val cont = seg.get(ValueLayout.JAVA_BYTE, p++).toInt() and 0xff
                    if (cont !in 0x80..0xbf) {
                        fail("Invalid UTF-8 continuation byte", windowBaseOffset + contPos, cont)
                    }
                }
            } else {
                if (isFinalChunk) {
                    fail("Truncated UTF-8 code point", firstStreamOffset, first)
                }
                utf8Needed = count
                utf8LeadByte = first
                utf8LeadOffset = firstStreamOffset
                utf8CheckSecond = true
                while (p < end) {
                    val bOffset = windowBaseOffset + p
                    val b = seg.get(ValueLayout.JAVA_BYTE, p++).toInt() and 0xff
                    if (b !in 0x80..0xbf) {
                        fail("Invalid UTF-8 continuation byte", bOffset, b)
                    }
                    if (utf8CheckSecond) {
                        if ((first == 0xe0 && b < 0xa0) || (first == 0xed && b >= 0xa0) ||
                            (first == 0xf0 && b < 0x90) || (first == 0xf4 && b >= 0x90)
                        ) {
                            fail("Invalid UTF-8 scalar value", bOffset, b)
                        }
                        utf8CheckSecond = false
                    }
                    utf8Needed--
                }
            }
        }

        if (isFinalChunk && utf8Needed != 0) {
            fail("Truncated UTF-8 code point", utf8LeadOffset, utf8LeadByte)
        }
    }

    private fun readArgumentInWindow(
        info: Int,
        tokenStartOffset: Long,
        initial: Int,
        major: Int,
    ): Long {
        if (info < 24) return info.toLong()
        val count =
            when (info) {
                24 -> 1
                25 -> 2
                26 -> 4
                27 -> 8
                else -> fail("Reserved additional information $info", tokenStartOffset, initial)
            }
        val pos = windowPos
        val result =
            when (count) {
                1 -> {
                    val b0 = window.get(ValueLayout.JAVA_BYTE, pos)
                    currentHeaderBytes[1] = b0
                    b0.toLong() and 0xffL
                }
                2 -> {
                    val s = java.lang.Short.reverseBytes(window.get(ValueLayout.JAVA_SHORT_UNALIGNED, pos)).toLong() and 0xffffL
                    currentHeaderBytes[1] = (s ushr 8).toByte()
                    currentHeaderBytes[2] = s.toByte()
                    s
                }
                4 -> {
                    val i = Integer.reverseBytes(window.get(ValueLayout.JAVA_INT_UNALIGNED, pos)).toLong() and 0xffffffffL
                    currentHeaderBytes[1] = (i ushr 24).toByte()
                    currentHeaderBytes[2] = (i ushr 16).toByte()
                    currentHeaderBytes[3] = (i ushr 8).toByte()
                    currentHeaderBytes[4] = i.toByte()
                    i
                }
                else -> {
                    val l = java.lang.Long.reverseBytes(window.get(ValueLayout.JAVA_LONG_UNALIGNED, pos))
                    for (idx in 0 until 8) {
                        currentHeaderBytes[1 + idx] = (l ushr ((7 - idx) * 8)).toByte()
                    }
                    l
                }
            }
        currentHeaderLen = 1 + count
        if (activeKeyCaptures > 0) {
            appendWindowRangeToActiveKeys(pos, pos + count)
        }
        windowPos = pos + count
        if (config.requirePreferredSerialization && major != 7) {
            validatePreferredWidth(info, result, tokenStartOffset, initial, major)
        }
        return result
    }

    private suspend fun readArgument(
        info: Int,
        tokenStartOffset: Long,
        initial: Int,
        major: Int,
    ): Long {
        if (info < 24) return info.toLong()
        if (info > 27) {
            fail("Reserved additional information $info", tokenStartOffset, initial)
        }
        val count = 1 shl (info - 24)
        if (windowLen - windowPos >= count) {
            return readArgumentInWindow(info, tokenStartOffset, initial, major)
        }
        currentItemWindowStart = -1L
        var acc = 0L
        for (i in 0 until count) {
            if (!ensureWindowReadable()) {
                failTruncated(tokenStartOffset, unreadCount = (1 + i).toLong())
            }
            val b = readWindowByteCommittedToKeySpools()
            currentHeaderBytes[1 + i] = b.toByte()
            acc = (acc shl 8) or b.toLong()
        }
        currentHeaderLen = 1 + count
        if (config.requirePreferredSerialization && major != 7) {
            validatePreferredWidth(info, acc, tokenStartOffset, initial, major)
        }
        return acc
    }

    private fun validatePreferredWidth(
        info: Int,
        result: Long,
        tokenStartOffset: Long,
        initial: Int,
        major: Int,
    ) {
        val unsigned = result.toULong()
        val preferred =
            when (info) {
                24 -> unsigned >= 24uL
                25 -> unsigned >= 256uL
                26 -> unsigned >= 65536uL
                else -> unsigned >= 4294967296uL
            }
        if (!preferred) {
            fail("Non-preferred encoding width for major type $major (value=$unsigned)", tokenStartOffset, initial)
        }
    }

    private suspend fun peekNextByteOrFailTruncated(tokenStartOffset: Long): Int {
        if (!ensureWindowReadable()) {
            failTruncated(tokenStartOffset, unreadCount = currentHeaderLen.toLong())
        }
        return window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
    }

    private fun readWindowByteCommittedToKeySpools(): Int {
        val pos = windowPos
        val b = window.get(ValueLayout.JAVA_BYTE, pos).toInt() and 0xff
        if (activeKeyCaptures > 0) {
            appendWindowRangeToActiveKeys(pos, pos + 1L)
        }
        windowPos = pos + 1L
        return b
    }

    private fun pushPendingTag(uTag: ULong) {
        if (pendingTagDepth == pendingTagValues.size) {
            pendingTagValues = pendingTagValues.copyOf(pendingTagValues.size * 2)
        }
        pendingTagValues[pendingTagDepth++] = uTag.toLong()
        innermostPendingTag = uTag
        activeTagCount = pendingTagDepth
        activeInnermostTag = uTag
    }

    private fun popCompletedDefiniteFrames() {
        while (pendingTagDepth == 0 && depth > 0) {
            val top = framePool[depth - 1]
            if (!top.indefinite && top.remaining == 0L && !(top.major == 5 && top.inValue)) {
                depth--
                onItemCompleted()
            } else {
                break
            }
        }
    }

    private fun effectiveMapKeyTracking(): MapKeyTracking =
        if (config.duplicateMapKeyPolicy != DuplicateMapKeyPolicy.REJECT) {
            MapKeyTracking.NONE
        } else {
            config.mapKeyTracking
        }

    private fun onItemStartingInParent(itemStartOffset: Long) {
        if (depth == 0) return
        val parent = framePool[depth - 1]
        if (parent.major == 5 && !parent.inValue && !parent.capturingKey) {
            parent.clearPendingKeyPreview()
            parent.keyStartOffset = itemStartOffset
            val needSpool = config.mapOrderValidation != null || parent.mapKeyTracking != MapKeyTracking.NONE
            if (needSpool) {
                parent.capturingKey = true
                parent.resetCurrentKeyCapture(
                    captureFullBytes = config.mapOrderValidation != null || parent.mapKeyTracking == MapKeyTracking.FULL,
                    captureBoundedBytes = parent.mapKeyTracking == MapKeyTracking.BOUNDED,
                )
                activeKeyCaptures++
            } else {
                parent.beginLazyWindowKey(window, windowPos)
            }
        }
    }

    private fun appendWindowRangeToActiveKeys(
        startInWin: Long,
        endInWin: Long,
    ) {
        val len = endInWin - startInWin
        if (len <= 0L) return
        for (i in 0 until depth) {
            val frame = framePool[i]
            if (frame.capturingKey) {
                frame.appendKeySlice(window, startInWin, len)
            }
        }
    }

    private fun onItemCompleted(suppressValidationError: Boolean = false) {
        currentTokenCompletedItem = true
        val parentIndex = depth - 1
        if (parentIndex < 0) return
        val parent = framePool[parentIndex]
        when (parent.major) {
            2, 3 -> parent.index++
            4 -> {
                parent.index++
                if (!parent.indefinite) parent.remaining--
            }
            5 -> {
                if (!parent.inValue) {
                    if (parent.capturingKey) {
                        parent.capturingKey = false
                        activeKeyCaptures--
                        parent.finalizeKeyCapture()
                    } else {
                        parent.endLazyWindowKey(window, windowPos)
                    }
                    var orderErrorKeyPreview: String? = null
                    val orderValidation = config.mapOrderValidation
                    if (orderValidation != null) {
                        val curKeyBytes = parent.currentKeyFullBytes()
                        if (parent.hasPrevKey && !suppressValidationError) {
                            val cmp = compareEncodedBytes(parent.prevKeyBytes!!, curKeyBytes, orderValidation)
                            if (cmp >= 0) {
                                orderErrorKeyPreview = parent.previewCurrentKey()
                            }
                        }
                        parent.prevKeyBytes = curKeyBytes
                        parent.hasPrevKey = true
                    }
                    parent.inValue = true
                    if (orderErrorKeyPreview != null) {
                        fail(
                            reason = "Non-canonical map key order ($orderValidation) at key $orderErrorKeyPreview",
                            streamFailOffset = parent.keyStartOffset,
                            offendingByte = parent.keyFirstByte,
                            frameCount = parentIndex,
                        )
                    }
                } else {
                    var duplicateKeyPreview: String? = null
                    var duplicateKeyOffset = 0L
                    var duplicateKeyFirstByte = 0
                    if (parent.mapKeyTracking != MapKeyTracking.NONE) {
                        val keyEntry = parent.buildTrackedKeyEntryOrNull()
                        if (keyEntry != null && !parent.recordTrackedKey(keyEntry) && !suppressValidationError) {
                            duplicateKeyPreview = parent.previewCurrentKey()
                            duplicateKeyOffset = parent.keyStartOffset
                            duplicateKeyFirstByte = parent.keyFirstByte
                        }
                    }
                    parent.inValue = false
                    parent.index++
                    if (!parent.indefinite) parent.remaining--
                    if (duplicateKeyPreview != null) {
                        fail(
                            reason = "Duplicate map key $duplicateKeyPreview",
                            streamFailOffset = duplicateKeyOffset,
                            offendingByte = duplicateKeyFirstByte,
                            frameCount = parentIndex,
                        )
                    }
                }
            }
        }
    }

    private fun consumeWindowUpTo(endInWin: Long) {
        val pipe = pipeOrNull
        val target = endInWin.coerceIn(windowPos, windowLen)
        if (pipe != null) {
            if (windowReadEpoch != pipe.readEpoch) {
                syncWindowWithPipe()
                return
            }
            val toConsume = target - windowCommittedPos
            if (toConsume > 0L) {
                windowReadEpoch = pipe.consumeUnread(toConsume)
            }
        }
        windowPos = target
        windowCommittedPos = target
    }

    private fun retainWindowRange(
        startInWin: Long,
        endInWin: Long,
    ) {
        val pipe = pipeOrNull
        if (pipe != null) {
            if (windowReadEpoch != pipe.readEpoch) {
                syncWindowWithPipe()
                return
            }
            val skipBefore = startInWin - windowCommittedPos
            if (skipBefore > 0L) {
                windowReadEpoch = pipe.consumeUnread(skipBefore)
            }
            val retainLen = endInWin - startInWin
            if (retainLen > 0L) {
                windowReadEpoch = pipe.retainAndConsumeUnread(retainLen)
            }
        }
        windowPos = endInWin
        windowCommittedPos = endInWin
    }

    private fun syncWindowWithPipe() {
        val pipe = pipeOrNull ?: return
        val pipeEpoch = pipe.readEpoch
        if (windowReadEpoch == pipeEpoch) return
        if (windowLen > 0L) {
            for (i in 0 until depth) {
                framePool[i].detachLazyKeyBeforeWindowRelease()
            }
            window = EMPTY_SEGMENT
            windowPos = 0L
            windowLen = 0L
            windowCommittedPos = 0L
            currentItemWindowStart = -1L
        }
        windowBaseOffset = pipe.totalBytesRead
        windowReadEpoch = pipeEpoch
    }

    private fun releaseCurrentWindow() {
        val pipe = pipeOrNull
        if (pipe != null) {
            if (windowReadEpoch != pipe.readEpoch) {
                syncWindowWithPipe()
                return
            }
            val unconsumed = windowPos - windowCommittedPos
            if (unconsumed > 0L) {
                windowReadEpoch = pipe.consumeUnread(unconsumed)
                windowCommittedPos = windowPos
            }
        }
        if (windowLen > 0L) {
            // Detach any lazy in-window map key previews before overwriting the ring buffer
            for (i in 0 until depth) {
                framePool[i].detachLazyKeyBeforeWindowRelease()
            }
            windowBaseOffset += windowPos
            window = EMPTY_SEGMENT
            windowPos = 0L
            windowLen = 0L
            windowCommittedPos = 0L
            currentItemWindowStart = -1L
        }
    }

    private fun tryEnsureWindowReadable(): Boolean {
        syncWindowWithPipe()
        if (windowPos < windowLen) return true
        releaseCurrentWindow()
        val pipe = pipeOrNull
        if (pipe == null) {
            window = EMPTY_SEGMENT
            return false
        }
        val nextSeg = pipe.tryPeekWindow(windowMeta)
        windowReadEpoch = windowMeta[0]
        windowBaseOffset = windowMeta[1]
        if (nextSeg != null && nextSeg.byteSize() > 0L) {
            window = nextSeg
            windowLen = nextSeg.byteSize()
            return true
        }
        window = EMPTY_SEGMENT
        return false
    }

    private suspend fun ensureWindowReadable(): Boolean {
        if (tryEnsureWindowReadable()) return true
        val pipe = pipeOrNull ?: return false
        while (true) {
            if (!pipe.awaitReadableOrClosed()) {
                windowReadEpoch = pipe.readEpoch
                windowBaseOffset = pipe.totalBytesRead
                window = EMPTY_SEGMENT
                return false
            }
            val nextSeg = pipe.tryPeekWindow(windowMeta)
            windowReadEpoch = windowMeta[0]
            windowBaseOffset = windowMeta[1]
            if (nextSeg != null && nextSeg.byteSize() > 0L) {
                window = nextSeg
                windowLen = nextSeg.byteSize()
                return true
            }
        }
    }

    private fun buildContainerPath(frameCount: Int): String {
        val count = frameCount.coerceIn(0, depth)
        if (count == 0) return "$"
        val sb = StringBuilder("$")
        if (count <= MAX_CONTAINER_PATH_DEPTH) {
            for (i in 0 until count) {
                appendFrameSegment(sb, framePool[i])
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
            }
        } else {
            val head = MAX_CONTAINER_PATH_DEPTH / 2
            val tail = MAX_CONTAINER_PATH_DEPTH - head
            for (i in 0 until head) {
                appendFrameSegment(sb, framePool[i])
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
            }
            if (sb.length < MAX_CONTAINER_PATH_CHARS) sb.append("...")
            for (i in count - tail until count) {
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
                appendFrameSegment(sb, framePool[i])
            }
        }
        if (sb.length > MAX_CONTAINER_PATH_CHARS) {
            sb.setLength(MAX_CONTAINER_PATH_CHARS - 3)
            sb.append("...")
        }
        return sb.toString()
    }

    private fun appendFrameSegment(
        sb: StringBuilder,
        frame: ParserFrame,
    ) {
        when (frame.major) {
            2, 3 -> sb.append("[chunk ").append(frame.index).append(']')
            4 -> sb.append('[').append(frame.index).append(']')
            else -> {
                if (frame.inValue) {
                    val keyItem = frame.tryDecodePreviewItem()
                    if (keyItem != null) {
                        val ident = (keyItem as? CborTextString)?.let(::simpleIdentifierOrNull)
                        if (ident != null) {
                            sb.append('.').append(ident)
                        } else {
                            sb.append('[').append(previewCborItem(keyItem, maxChars = 32)).append(']')
                        }
                    } else {
                        sb.append('[').append(frame.previewCurrentKey()).append(']')
                    }
                } else {
                    sb.append("[key ").append(frame.index).append(']')
                }
            }
        }
    }

    private fun containerKind(major: Int): String =
        when (major) {
            2 -> "byte string"
            3 -> "text string"
            4 -> "array"
            else -> "map"
        }

    private fun fail(
        reason: String,
        streamFailOffset: Long,
        offendingByte: Int,
        frameCount: Int = depth,
    ): Nothing {
        val unsignedByte = offendingByte and 0xff
        val path = buildContainerPath(frameCount)
        throw CborException(
            message = "$reason at offset $streamFailOffset (${formatHexByte(unsignedByte)}) in $path",
            offset = streamFailOffset,
            offendingByte = unsignedByte,
            containerPath = path,
        )
    }

    private fun failTruncated(
        streamFailOffset: Long,
        unreadCount: Long,
    ): Nothing {
        val path = containerPath()
        throw CborException(
            message = "Truncated CBOR input at offset $streamFailOffset in $path (unread=$unreadCount, capacity=$sourceCapacity)",
            offset = streamFailOffset,
            containerPath = path,
        )
    }

    @JvmSynthetic
    internal fun resolveFrameCurrentName(ctx: CborReadContext): String? {
        if (ctx.major != 5) return null
        val frameIdx = ctx.nestingDepth - 1
        if (frameIdx !in 0 until depth) return null
        val frame = framePool[frameIdx]
        if (frame.context !== ctx) return null

        if (!frame.inValue && frameIdx == depth - 1 && activeTagCount == 0) {
            if (currentToken == CborTokenType.TEXT_STRING && (pendingStringCompletion || cachedText != null)) {
                cachedText?.let {
                    ctx.cachedCurrentName = it
                    return it
                }
                peekDefiniteTextInWindowOrNull()?.let {
                    ctx.cachedCurrentName = it
                    return it
                }
                if (pendingStringCompletion) {
                    return readTextBlocking()
                }
            } else if (currentToken == CborTokenType.START_INDEFINITE_TEXT_STRING) {
                return readTextBlocking()
            }
        }

        val keyItem = frame.tryDecodePreviewItem() ?: return null
        val resolved =
            when {
                keyItem is CborTextString && keyItem.tag == null -> keyItem.value
                keyItem is CborInteger && keyItem.tag == null -> keyItem.value.toString()
                else -> previewCborItem(keyItem)
            }
        ctx.cachedCurrentName = resolved
        return resolved
    }

    private fun peekDefiniteTextInWindowOrNull(): String? {
        if (!pendingStringCompletion || payloadBytesReadSoFar != 0L) return null
        if (remainingPayloadBytes > Int.MAX_VALUE) return null
        val total = remainingPayloadBytes.toInt()
        if (total == 0) return ""
        if (windowLen - windowPos < total) return null
        val bytes = ByteArray(total)
        MemorySegment.copy(window, ValueLayout.JAVA_BYTE, windowPos, bytes, 0, total)
        return try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            try {
                validateUtf8Chunk(window, windowPos, windowPos + total, isFinalChunk = true)
            } finally {
                utf8Needed = 0
                utf8CheckSecond = false
            }
            error("Unreachable after invalid UTF-8 validation")
        }
    }

    /**
     * Skips up to [maxBytes] raw bytes from this parser's underlying slice or [CborBytePipe],
     * clearing any pending partial-token payload state and suspending across pipe refills until
     * [maxBytes] bytes have been skipped or clean EOF is reached.
     */
    suspend fun skipBytes(maxBytes: Long): Long {
        require(maxBytes >= 0L) { "maxBytes must be non-negative, got $maxBytes" }
        if (closed || maxBytes == 0L) return 0L
        syncWindowWithPipe()
        clearPendingTokenStateForRecovery()
        return skipRemainingStreamBytes(maxBytes)
    }

    /** Blocking convenience wrapper around [skipBytes] for synchronous Java/Kotlin callers. */
    fun skipBytesBlocking(maxBytes: Long): Long {
        require(maxBytes >= 0L) { "maxBytes must be non-negative, got $maxBytes" }
        if (closed || maxBytes == 0L) return 0L
        syncWindowWithPipe()
        clearPendingTokenStateForRecovery()
        var rem = maxBytes
        var skipped = 0L
        while (rem > 0L && tryEnsureWindowReadable()) {
            val chunk = minOf(rem, windowLen - windowPos)
            consumeWindowUpTo(windowPos + chunk)
            rem -= chunk
            skipped += chunk
        }
        if (rem == 0L || isInMemorySlice) return skipped
        return skipped + runBlocking { skipRemainingStreamBytes(rem) }
    }

    private suspend fun skipRemainingStreamBytes(maxBytes: Long): Long {
        var rem = maxBytes
        var skipped = 0L
        while (rem > 0L) {
            if (!ensureWindowReadable()) break
            val chunk = minOf(rem, windowLen - windowPos)
            consumeWindowUpTo(windowPos + chunk)
            rem -= chunk
            skipped += chunk
        }
        return skipped
    }

    /**
     * Resets parser framing, pending tags/payloads, and token state back to root, reopening this
     * parser if previously closed. Rewinds in-memory slice parsers to byte 0 and commits any
     * already-consumed window bytes to a backing [CborBytePipe] before syncing with the pipe.
     */
    fun reset() {
        val pipe = pipeOrNull
        if (pipe != null) {
            if (!closed) {
                releaseCurrentWindow()
            }
            closed = false
            window = EMPTY_SEGMENT
            windowPos = 0L
            windowLen = 0L
            windowCommittedPos = 0L
            windowReadEpoch = pipe.readEpoch
            windowBaseOffset = pipe.totalBytesRead
        } else {
            closed = false
            val seg = initialSlice?.segment ?: EMPTY_SEGMENT
            window = seg
            windowPos = 0L
            windowLen = seg.byteSize()
            windowCommittedPos = 0L
            windowBaseOffset = 0L
        }
        resetFrameAndTokenState(startOffset = windowBaseOffset)
    }

    @JvmSynthetic
    internal fun clearBufferedState() {
        syncWindowWithPipe()
        resetFrameAndTokenState(startOffset = windowBaseOffset)
    }

    private fun clearPendingTokenStateForRecovery() {
        for (i in 0 until depth) {
            val frame = framePool[i]
            if (frame.capturingKey) {
                frame.capturingKey = false
            }
        }
        activeKeyCaptures = 0
        if (pendingStringCompletion) {
            pendingStringCompletion = false
            remainingPayloadBytes = 0L
            payloadBytesReadSoFar = 0L
            utf8Needed = 0
            utf8CheckSecond = false
            onItemCompleted(suppressValidationError = true)
        } else if (pendingTagDepth > 0) {
            pendingTagDepth = 0
            innermostPendingTag = 0uL
            onItemCompleted(suppressValidationError = true)
        }
        activeTagCount = 0
        activeInnermostTag = 0uL
        currentToken = null
        cachedText = null
        cachedBytes = null
        currentItemWindowStart = -1L
    }

    private fun resetFrameAndTokenState(startOffset: Long) {
        for (i in 0 until framePool.size) {
            framePool[i].clearPendingKeyPreview()
            framePool[i].capturingKey = false
        }
        depth = 0
        rootContext.resetContext(
            major = CborReadContext.ROOT_MAJOR,
            startOffset = startOffset,
            indefinite = false,
            remaining = -1L,
        )
        pendingTagDepth = 0
        innermostPendingTag = 0uL
        activeTagCount = 0
        activeInnermostTag = 0uL
        pendingTagRawSpool.reset()
        cachedText = null
        cachedBytes = null
        currentToken = null
        currentOffset = startOffset
        currentItemStartOffset = startOffset
        currentItemWindowStart = -1L
        currentHeaderLen = 0
        rawArgument = 0uL
        currentLength = -1L
        isCurrentIndefinite = false
        floatValue = 0.0
        floatWidthBytes = 0
        remainingPayloadBytes = 0L
        payloadBytesReadSoFar = 0L
        pendingStringCompletion = false
        pendingStringIsText = false
        utf8Needed = 0
        utf8LeadByte = 0
        utf8LeadOffset = 0L
        utf8CheckSecond = false
        activeKeyCaptures = 0
        currentTokenCompletedItem = false
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            releaseCurrentWindow()
        } finally {
            window = EMPTY_SEGMENT
            windowPos = 0L
            windowLen = 0L
            windowCommittedPos = 0L
            currentToken = null
            cachedText = null
            cachedBytes = null
            activeTagCount = 0
            activeInnermostTag = 0uL
            pendingTagDepth = 0
            innermostPendingTag = 0uL
            pendingStringCompletion = false
            remainingPayloadBytes = 0L
            activeKeyCaptures = 0
            depth = 0
            if (closePipeOnClose) {
                pipeOrNull?.close()
            }
        }
    }

    /** Blocking convenience wrapper around [nextToken] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    fun nextTokenBlocking(): CborTokenType? {
        if (closed) return null
        prepareNextTokenTransition()
        tryNextTokenFast()?.let { return it }
        if (isInMemorySlice && !pendingStringCompletion && pendingTagDepth == 0 && depth == 0 && windowPos >= windowLen) {
            releaseCurrentWindow()
            currentToken = null
            return null
        }
        return runBlocking { nextTokenSlow() }
    }

    /** Blocking convenience wrapper around [nextFieldName] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    fun nextFieldNameBlocking(): String? {
        if (closed) return null
        if (depth == 0) {
            nextTokenBlocking()
            return null
        }
        val top = framePool[depth - 1]
        if (top.major != 5 || top.inValue) {
            nextTokenBlocking()
            return null
        }
        val tok = nextTokenBlocking() ?: return null
        if (tok == CborTokenType.END_MAP) return null
        return when (tok) {
            CborTokenType.TEXT_STRING, CborTokenType.START_INDEFINITE_TEXT_STRING -> readTextBlocking()
            CborTokenType.UNSIGNED_INTEGER, CborTokenType.NEGATIVE_INTEGER -> {
                val formatted = if (top.context.hasFieldId) top.context.fieldIdValue.toString() else bigIntegerValue.toString()
                top.context.cachedCurrentName = formatted
                formatted
            }
            else -> null
        }
    }

    /** Blocking convenience wrapper around [readPayloadBytes] for synchronous Java/Kotlin callers. */
    @JvmOverloads
    @Throws(CborException::class)
    fun readPayloadBytesBlocking(
        dst: ByteArray,
        offset: Int = 0,
        maxLength: Int = dst.size - offset,
    ): Int {
        require(offset >= 0 && maxLength >= 0 && offset <= dst.size - maxLength) {
            "Slice (offset=$offset, length=$maxLength) out of bounds for array of size ${dst.size}"
        }
        val tok = currentToken
        check(tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            "readPayloadBytes requires BYTE_STRING or TEXT_STRING token, got $tok"
        }
        if (remainingPayloadBytes == 0L) {
            if (pendingStringCompletion) {
                var utf8Error: CborException? = null
                if (pendingStringIsText && utf8Needed != 0) {
                    try {
                        fail("Truncated UTF-8 code point", utf8LeadOffset, utf8LeadByte)
                    } catch (e: CborException) {
                        utf8Error = e
                    }
                }
                utf8Needed = 0
                utf8CheckSecond = false
                pendingStringCompletion = false
                currentItemWindowStart = -1L
                if (utf8Error != null) {
                    onItemCompleted(suppressValidationError = true)
                    throw utf8Error
                }
                onItemCompleted()
            }
            return -1
        }
        if (maxLength == 0) return 0
        if (tryEnsureWindowReadable()) {
            val avail = minOf(windowLen - windowPos, remainingPayloadBytes, maxLength.toLong()).toInt()
            val startPos = windowPos
            val endPos = startPos + avail
            if (pendingStringIsText) {
                try {
                    validateUtf8Chunk(window, startPos, endPos, isFinalChunk = avail.toLong() == remainingPayloadBytes)
                } catch (e: CborException) {
                    discardRemainingStringPayloadBlocking()
                    throw e
                }
            }
            MemorySegment.copy(window, ValueLayout.JAVA_BYTE, startPos, dst, offset, avail)
            if (activeKeyCaptures > 0) {
                appendWindowRangeToActiveKeys(startPos, endPos)
            }
            windowPos = endPos
            payloadBytesReadSoFar += avail
            remainingPayloadBytes -= avail
            currentItemWindowStart = -1L
            if (remainingPayloadBytes == 0L && pendingStringCompletion) {
                var utf8Error: CborException? = null
                if (pendingStringIsText && utf8Needed != 0) {
                    try {
                        fail("Truncated UTF-8 code point", utf8LeadOffset, utf8LeadByte)
                    } catch (e: CborException) {
                        utf8Error = e
                    }
                }
                utf8Needed = 0
                utf8CheckSecond = false
                pendingStringCompletion = false
                if (utf8Error != null) {
                    onItemCompleted(suppressValidationError = true)
                    throw utf8Error
                }
                onItemCompleted()
            }
            return avail
        }
        if (isInMemorySlice) {
            val unreadSoFar = payloadBytesReadSoFar
            remainingPayloadBytes = 0L
            utf8Needed = 0
            utf8CheckSecond = false
            pendingStringCompletion = false
            currentItemWindowStart = -1L
            onItemCompleted(suppressValidationError = true)
            failTruncated(currentOffset, unreadCount = unreadSoFar)
        }
        return runBlocking { readPayloadBytes(dst, offset, maxLength) }
    }

    /** Blocking convenience wrapper around [readBytes] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    fun readBytesBlocking(): ByteArray {
        cachedBytes?.let { return it }
        return when (currentToken) {
            CborTokenType.BYTE_STRING -> {
                readBytesDefiniteInWindowOrNull()?.let { return it }
                val total = remainingPayloadBytes.toInt()
                val out = ByteArray(total)
                var pos = 0
                while (pos < total) {
                    val n = readPayloadBytesBlocking(out, pos, total - pos)
                    if (n < 0) break
                    pos += n
                }
                if (pendingStringCompletion) {
                    pendingStringCompletion = false
                    onItemCompleted()
                }
                cachedBytes = out
                out
            }
            CborTokenType.START_INDEFINITE_BYTE_STRING -> {
                val savedTagCount = activeTagCount
                val savedInnermost = activeInnermostTag
                val spool = ByteSpool(64)
                while (true) {
                    val tok = nextTokenBlocking() ?: failTruncated(streamOffset, 0L)
                    if (tok == CborTokenType.END_INDEFINITE_BYTE_STRING) break
                    check(tok == CborTokenType.BYTE_STRING) { "Expected BYTE_STRING chunk, got $tok" }
                    val chunk = readBytesBlocking()
                    spool.append(chunk, 0, chunk.size)
                }
                val result = spool.toByteArray()
                cachedBytes = result
                activeTagCount = savedTagCount
                activeInnermostTag = savedInnermost
                result
            }
            else -> error("readBytes requires BYTE_STRING or START_INDEFINITE_BYTE_STRING, got $currentToken")
        }
    }

    /** Blocking convenience wrapper around [readText] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    fun readTextBlocking(): String {
        cachedText?.let { return it }
        return when (currentToken) {
            CborTokenType.TEXT_STRING -> {
                readTextDefiniteInWindowOrNull()?.let { return it }
                val mapKeyFrame =
                    if (depth > 0 && activeTagCount == 0) {
                        framePool[depth - 1].takeIf { it.major == 5 && !it.inValue }
                    } else {
                        null
                    }
                val total = remainingPayloadBytes.toInt()
                val out = ByteArray(total)
                var pos = 0
                while (pos < total) {
                    val n = readPayloadBytesBlocking(out, pos, total - pos)
                    if (n < 0) break
                    pos += n
                }
                val decoded = out.decodeToString()
                if (mapKeyFrame != null) {
                    mapKeyFrame.context.cachedCurrentName = decoded
                }
                cachedText = decoded
                decoded
            }
            CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                val savedTagCount = activeTagCount
                val savedInnermost = activeInnermostTag
                val mapKeyFrame =
                    if (depth > 1 && savedTagCount == 0) {
                        framePool[depth - 2].takeIf { it.major == 5 && !it.inValue }
                    } else {
                        null
                    }
                val sb = StringBuilder()
                while (true) {
                    val tok = nextTokenBlocking() ?: failTruncated(streamOffset, 0L)
                    if (tok == CborTokenType.END_INDEFINITE_TEXT_STRING) break
                    check(tok == CborTokenType.TEXT_STRING) { "Expected TEXT_STRING chunk, got $tok" }
                    sb.append(readTextBlocking())
                }
                val decoded = sb.toString()
                if (mapKeyFrame != null) {
                    mapKeyFrame.context.cachedCurrentName = decoded
                }
                cachedText = decoded
                activeTagCount = savedTagCount
                activeInnermostTag = savedInnermost
                decoded
            }
            else -> error("readText requires TEXT_STRING or START_INDEFINITE_TEXT_STRING, got $currentToken")
        }
    }

    /** Blocking convenience wrapper around [skipChildren] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    fun skipChildrenBlocking() {
        var tok = currentToken ?: return
        if (tok == CborTokenType.TAG) {
            while (tok == CborTokenType.TAG) {
                tok = nextTokenBlocking() ?: failTruncated(streamOffset, 0L)
            }
        }
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            if (!trySkipDefiniteStringInWindow()) {
                if (isInMemorySlice) {
                    failTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
                }
                runBlocking { finishPendingStringPayload() }
            }
            return
        }
        if (!tok.isStructureStart) return
        val targetDepth = depth - 1
        while (depth > targetDepth) {
            val next = nextTokenBlocking()
            if (next == null) failTruncated(streamOffset, 0L)
        }
    }

    /** Blocking convenience wrapper around [readDataItem] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    fun readDataItemBlocking(): CborDataItem =
        if (isInMemorySlice) {
            readNextItemInMemorySlice(allowRootEof = false)!!
        } else {
            runBlocking { readDataItem() }
        }

    /** Blocking convenience wrapper around [readDataItemOrNull] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    fun readDataItemOrNullBlocking(): CborDataItem? =
        if (isInMemorySlice) {
            readNextItemInMemorySlice(allowRootEof = true)
        } else {
            runBlocking { readDataItemOrNull() }
        }

    /** Blocking convenience wrapper around [readCurrentDataItem] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    fun readCurrentDataItemBlocking(): CborDataItem =
        if (isInMemorySlice) {
            readCurrentDataItemInMemorySlice()
        } else {
            runBlocking { readCurrentDataItem() }
        }

    private fun readNextItemInMemorySlice(allowRootEof: Boolean): CborDataItem? {
        if (closed) {
            if (allowRootEof) return null
            val eofOffset = streamOffset
            throw CborException(
                message = "Parser is closed at offset $eofOffset",
                offset = eofOffset,
                containerPath = "$",
            )
        }
        prepareNextTokenTransition()
        if (pendingStringCompletion && !trySkipDefiniteStringInWindow()) {
            failTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
        }
        popCompletedDefiniteFrames()
        if (!tryEnsureWindowReadable()) {
            if (pendingTagDepth > 0 || depth > 0) {
                failTruncated(streamOffset, unreadCount = 0L)
            }
            if (allowRootEof) return null
            val eofOffset = streamOffset
            throw CborException(
                message = "End of CBOR input at offset $eofOffset (unread=0, capacity=$sourceCapacity)",
                offset = eofOffset,
                containerPath = "$",
            )
        }
        val baseOffset = streamOffset
        onItemStartingInParent(baseOffset)
        val startInWin = windowPos
        val availSlice = window.asSlice(startInWin, windowLen - startInWin)
        val fastReader = CborReader(availSlice, baseOffset = baseOffset, config = config)
        val parsed =
            try {
                fastReader.read()
            } catch (_: CborReader.Incomplete) {
                try {
                    parseSpooledSegment(availSlice, baseOffset = baseOffset)
                } catch (e: CborException) {
                    if (activeKeyCaptures > 0 && windowLen > startInWin) {
                        appendWindowRangeToActiveKeys(startInWin, windowLen)
                    }
                    consumeWindowUpTo(windowLen)
                    currentToken = null
                    currentItemWindowStart = -1L
                    onItemCompleted(suppressValidationError = true)
                    throw e
                }
            } catch (e: CborException) {
                val endInWin = minOf(windowLen, startInWin + maxOf(1L, fastReader.position))
                if (activeKeyCaptures > 0) {
                    appendWindowRangeToActiveKeys(startInWin, endInWin)
                }
                consumeWindowUpTo(endInWin)
                currentToken = null
                currentItemWindowStart = -1L
                onItemCompleted(suppressValidationError = true)
                throw e
            }
        val endInWin = startInWin + fastReader.position
        if (activeKeyCaptures > 0) {
            appendWindowRangeToActiveKeys(startInWin, endInWin)
        }
        retainWindowRange(startInWin, endInWin)
        currentToken = null
        currentItemWindowStart = -1L
        onItemCompleted()
        return parsed
    }

    private fun readCurrentDataItemInMemorySlice(): CborDataItem {
        val tok =
            currentToken ?: throw CborException(
                "No current token to materialize at offset $streamOffset; call nextToken() first",
                offset = streamOffset,
                containerPath = containerPath(),
            )
        if (tok.isStructureEnd) {
            throw CborException(
                "Cannot materialize CborDataItem from structure-end token $tok at offset $currentOffset",
                offset = currentOffset,
                containerPath = containerPath(),
            )
        }
        if (tok == CborTokenType.TEXT_STRING && cachedText != null) {
            val text = cachedText!!
            cachedText = null
            return CborTextString(text, tag = buildActiveCborTagChain())
        }
        if (tok == CborTokenType.BYTE_STRING && cachedBytes != null) {
            val bytes = cachedBytes!!
            cachedBytes = null
            return CborByteString(bytes, tag = buildActiveCborTagChain())
        }
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            check(payloadBytesReadSoFar == 0L) {
                "Cannot materialize $tok at offset $currentOffset after partial payload read ($payloadBytesReadSoFar bytes)"
            }
        }
        if (tok.isStructureStart) {
            depth--
        }
        val startInWin = currentItemWindowStart
        check(startInWin >= 0L) { "Expected in-memory item start offset" }
        val availSlice = window.asSlice(startInWin, windowLen - startInWin)
        val fastReader = CborReader(availSlice, baseOffset = currentItemStartOffset, config = config)
        val item =
            try {
                fastReader.read()
            } catch (_: CborReader.Incomplete) {
                try {
                    parseSpooledSegment(availSlice, baseOffset = currentItemStartOffset)
                } catch (e: CborException) {
                    if (activeKeyCaptures > 0 && windowLen > windowPos) {
                        appendWindowRangeToActiveKeys(windowPos, windowLen)
                    }
                    consumeWindowUpTo(windowLen)
                    pendingTagDepth = 0
                    innermostPendingTag = 0uL
                    remainingPayloadBytes = 0L
                    utf8Needed = 0
                    utf8CheckSecond = false
                    pendingStringCompletion = false
                    currentItemWindowStart = -1L
                    if (tok == CborTokenType.BYTE_STRING ||
                        tok == CborTokenType.TEXT_STRING ||
                        tok == CborTokenType.TAG ||
                        tok.isStructureStart
                    ) {
                        onItemCompleted(suppressValidationError = true)
                    }
                    throw e
                }
            } catch (e: CborException) {
                val minStringEnd =
                    if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
                        minOf(windowLen, windowPos + remainingPayloadBytes)
                    } else {
                        windowPos
                    }
                val endInWin = minOf(windowLen, maxOf(minStringEnd, startInWin + maxOf(1L, fastReader.position)))
                if (activeKeyCaptures > 0 && endInWin > windowPos) {
                    appendWindowRangeToActiveKeys(windowPos, endInWin)
                }
                consumeWindowUpTo(endInWin)
                pendingTagDepth = 0
                innermostPendingTag = 0uL
                remainingPayloadBytes = 0L
                utf8Needed = 0
                utf8CheckSecond = false
                pendingStringCompletion = false
                currentItemWindowStart = -1L
                if (tok == CborTokenType.BYTE_STRING ||
                    tok == CborTokenType.TEXT_STRING ||
                    tok == CborTokenType.TAG ||
                    tok.isStructureStart
                ) {
                    onItemCompleted(suppressValidationError = true)
                }
                throw e
            }
        val endInWin = startInWin + fastReader.position
        if (activeKeyCaptures > 0 && endInWin > windowPos) {
            appendWindowRangeToActiveKeys(windowPos, endInWin)
        }
        retainWindowRange(startInWin, endInWin)
        pendingTagDepth = 0
        innermostPendingTag = 0uL
        remainingPayloadBytes = 0L
        pendingStringCompletion = false
        currentItemWindowStart = -1L
        if (tok == CborTokenType.BYTE_STRING ||
            tok == CborTokenType.TEXT_STRING ||
            tok == CborTokenType.TAG ||
            tok.isStructureStart
        ) {
            onItemCompleted()
        }
        return item
    }

    private class ParserFrame(
        val context: CborReadContext,
    ) {
        inline var major: Int
            get() = context.major
            set(value) {
                context.major = value
            }

        inline var startOffset: Long
            get() = context.startOffset
            set(value) {
                context.startOffset = value
            }

        inline var indefinite: Boolean
            get() = context.indefinite
            set(value) {
                context.indefinite = value
            }

        inline var remaining: Long
            get() = context.remaining
            set(value) {
                context.remaining = value
            }

        var bignumTag: ULong = 0uL
        var mapKeyTracking: MapKeyTracking = MapKeyTracking.NONE
        var maxTrackedMapKeys: Int = 4096

        inline var index: Long
            get() = context.index
            set(value) {
                context.index = value
            }

        inline var inValue: Boolean
            get() = context.inValue
            set(value) {
                context.inValue = value
            }
        var bignumTotalLen: Long = 0L
        var bignumSawFirstByte: Boolean = false
        var bignumLeadingZero: Boolean = false

        // Map key tracking & preview state (lazily allocated and pooled per nesting depth)
        var capturingKey: Boolean = false
        var keyStartOffset: Long = 0L
        var keyFirstByte: Int = 0
        private var sawKeyFirstByte: Boolean = false
        private var captureFull: Boolean = false
        private var captureBounded: Boolean = false
        private var keySpool: ByteSpool? = null
        private var keyPreviewPrefix: ByteArray? = null
        private var keyPreviewPrefixLen: Int = 0
        private var keyTotalBytes: Long = 0L
        private var oversizedDigest: MessageDigest? = null
        private var cachedKeyItem: CborDataItem? = null

        // Zero-copy window key coordinates when MapKeyTracking.NONE and mapOrderValidation == null
        private var lazyKeySeg: MemorySegment? = null
        private var lazyKeyStart: Long = -1L
        private var lazyKeyEnd: Long = -1L

        var hasPrevKey: Boolean = false
        var prevKeyBytes: ByteArray? = null

        private var fullSeenKeys: HashSet<Any>? = null
        private var boundedSeenKeys: BoundedLruKeyMap? = null

        fun reset(
            major: Int,
            startOffset: Long,
            indefinite: Boolean,
            remaining: Long,
            bignumTag: ULong,
            mapKeyTracking: MapKeyTracking,
            maxTrackedMapKeys: Int,
        ) {
            context.resetContext(
                major = major,
                startOffset = startOffset,
                indefinite = indefinite,
                remaining = remaining,
            )
            this.bignumTag = bignumTag
            this.mapKeyTracking = mapKeyTracking
            this.maxTrackedMapKeys = maxTrackedMapKeys
            this.bignumTotalLen = 0L
            this.bignumSawFirstByte = false
            this.bignumLeadingZero = false
            this.capturingKey = false
            this.keyStartOffset = 0L
            this.keyFirstByte = 0
            this.sawKeyFirstByte = false
            this.keyPreviewPrefixLen = 0
            this.keyTotalBytes = 0L
            this.oversizedDigest = null
            this.cachedKeyItem = null
            this.lazyKeySeg = null
            this.lazyKeyStart = -1L
            this.lazyKeyEnd = -1L
            this.hasPrevKey = false
            this.prevKeyBytes = null

            if (major == 5) {
                when (mapKeyTracking) {
                    MapKeyTracking.FULL -> {
                        val existing = fullSeenKeys
                        if (existing == null || existing.size > 512) {
                            fullSeenKeys = HashSet()
                        } else {
                            existing.clear()
                        }
                    }
                    MapKeyTracking.BOUNDED -> {
                        val existing = boundedSeenKeys
                        if (existing == null || existing.maxKeys != maxTrackedMapKeys) {
                            boundedSeenKeys = BoundedLruKeyMap(maxTrackedMapKeys)
                        } else {
                            existing.clear()
                        }
                    }
                    MapKeyTracking.NONE -> {
                        // Zero collection allocation
                    }
                }
            }
        }

        fun beginLazyWindowKey(
            seg: MemorySegment,
            pos: Long,
        ) {
            lazyKeySeg = seg
            lazyKeyStart = pos
            lazyKeyEnd = -1L
            keyPreviewPrefixLen = 0
            keyTotalBytes = 0L
            cachedKeyItem = null
        }

        fun endLazyWindowKey(
            seg: MemorySegment,
            pos: Long,
        ) {
            if (lazyKeySeg === seg && lazyKeyStart >= 0L && pos >= lazyKeyStart) {
                lazyKeyEnd = pos
                keyTotalBytes = pos - lazyKeyStart
            } else {
                lazyKeySeg = null
                lazyKeyStart = -1L
                lazyKeyEnd = -1L
            }
        }

        fun detachLazyKeyBeforeWindowRelease() {
            val seg = lazyKeySeg ?: return
            val start = lazyKeyStart
            val end = lazyKeyEnd
            if (start >= 0L && end > start && end - start <= MAX_PREVIEW_CAPTURE_BYTES.toLong()) {
                val len = (end - start).toInt()
                val prefix = keyPreviewPrefix ?: ByteArray(MAX_PREVIEW_CAPTURE_BYTES).also { keyPreviewPrefix = it }
                MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, start, prefix, 0, len)
                keyPreviewPrefixLen = len
                keyTotalBytes = len.toLong()
            }
            lazyKeySeg = null
            lazyKeyStart = -1L
            lazyKeyEnd = -1L
        }

        fun resetCurrentKeyCapture(
            captureFullBytes: Boolean,
            captureBoundedBytes: Boolean,
        ) {
            sawKeyFirstByte = false
            keyFirstByte = 0
            captureFull = captureFullBytes
            captureBounded = captureBoundedBytes
            keySpool?.reset()
            keyPreviewPrefixLen = 0
            keyTotalBytes = 0L
            oversizedDigest = null
            cachedKeyItem = null
            lazyKeySeg = null
            lazyKeyStart = -1L
            lazyKeyEnd = -1L
        }

        fun appendKeySlice(
            seg: MemorySegment,
            offset: Long,
            length: Long,
        ) {
            if (length <= 0L) return
            if (!sawKeyFirstByte) {
                keyFirstByte = seg.get(ValueLayout.JAVA_BYTE, offset).toInt() and 0xff
                sawKeyFirstByte = true
            }
            val prefixBuf = keyPreviewPrefix ?: ByteArray(MAX_PREVIEW_CAPTURE_BYTES).also { keyPreviewPrefix = it }
            if (keyPreviewPrefixLen < prefixBuf.size) {
                val toCopy = minOf(length, (prefixBuf.size - keyPreviewPrefixLen).toLong()).toInt()
                MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset, prefixBuf, keyPreviewPrefixLen, toCopy)
                keyPreviewPrefixLen += toCopy
            }
            keyTotalBytes += length

            if (captureFull) {
                val spool = keySpool ?: ByteSpool(32).also { keySpool = it }
                spool.appendSegment(seg, offset, length)
            } else if (captureBounded) {
                val digest = oversizedDigest
                if (digest != null) {
                    updateDigest(digest, seg, offset, length)
                } else {
                    val spool = keySpool ?: ByteSpool(32).also { keySpool = it }
                    if (spool.size.toLong() + length <= MAX_BOUNDED_KEY_BYTES) {
                        spool.appendSegment(seg, offset, length)
                    } else {
                        val md = MessageDigest.getInstance("SHA-256")
                        md.update(spool.buffer, 0, spool.size)
                        spool.reset()
                        updateDigest(md, seg, offset, length)
                        oversizedDigest = md
                    }
                }
            }
        }

        fun finalizeKeyCapture() {
            // Ready for preview / comparison / duplicate check
        }

        fun currentKeyFullBytes(): ByteArray = keySpool?.toByteArray() ?: ByteArray(0)

        fun tryDecodePreviewItem(): CborDataItem? {
            cachedKeyItem?.let { return it }
            val lSeg = lazyKeySeg
            if (lSeg != null && lazyKeyStart >= 0L && lazyKeyEnd > lazyKeyStart) {
                val len = lazyKeyEnd - lazyKeyStart
                if (len <= MAX_PREVIEW_CAPTURE_BYTES.toLong()) {
                    val bytes = ByteArray(len.toInt())
                    MemorySegment.copy(lSeg, ValueLayout.JAVA_BYTE, lazyKeyStart, bytes, 0, len.toInt())
                    val item = runCatching { CborReader(MemorySegment.ofArray(bytes)).read() }.getOrNull()
                    if (item != null) {
                        cachedKeyItem = item
                        return item
                    }
                }
            }
            val spool = keySpool
            if (spool != null && spool.size > 0 && oversizedDigest == null) {
                val bytes = spool.toByteArray()
                val item = runCatching { CborReader(MemorySegment.ofArray(bytes)).read() }.getOrNull()
                if (item != null) {
                    cachedKeyItem = item
                    return item
                }
            }
            val prefix = keyPreviewPrefix
            if (prefix != null && keyTotalBytes > 0L && keyTotalBytes == keyPreviewPrefixLen.toLong()) {
                val bytes = prefix.copyOf(keyPreviewPrefixLen)
                val item = runCatching { CborReader(MemorySegment.ofArray(bytes)).read() }.getOrNull()
                if (item != null) {
                    cachedKeyItem = item
                    return item
                }
            }
            return null
        }

        fun previewCurrentKey(): String {
            tryDecodePreviewItem()?.let { return previewCborItem(it) }
            return "key@$keyStartOffset(${keyTotalBytes}B)"
        }

        fun buildTrackedKeyEntryOrNull(): Any? {
            val md = oversizedDigest
            if (md != null) {
                return OversizedKeyDigest(keyTotalBytes, md.digest())
            }
            return tryDecodePreviewItem()
        }

        fun recordTrackedKey(entry: Any): Boolean =
            when (mapKeyTracking) {
                MapKeyTracking.FULL -> fullSeenKeys!!.add(entry)
                MapKeyTracking.BOUNDED -> boundedSeenKeys!!.put(entry, true) == null
                MapKeyTracking.NONE -> true
            }

        fun clearPendingKeyPreview() {
            context.clearEntryKeyName()
            cachedKeyItem = null
            keyPreviewPrefixLen = 0
            keyTotalBytes = 0L
            oversizedDigest = null
            keySpool?.reset()
            lazyKeySeg = null
            lazyKeyStart = -1L
            lazyKeyEnd = -1L
        }

        private fun updateDigest(
            md: MessageDigest,
            seg: MemorySegment,
            offset: Long,
            length: Long,
        ) {
            val scratch = ByteArray(minOf(length, 4096L).toInt())
            var rem = length
            var pos = offset
            while (rem > 0L) {
                val chunk = minOf(rem, scratch.size.toLong()).toInt()
                MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, pos, scratch, 0, chunk)
                md.update(scratch, 0, chunk)
                pos += chunk
                rem -= chunk
            }
        }
    }

    private class BoundedLruKeyMap(
        val maxKeys: Int,
    ) : LinkedHashMap<Any, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, Boolean>?): Boolean = size > maxKeys
    }

    private class OversizedKeyDigest(
        private val byteLength: Long,
        private val sha256: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean =
            other is OversizedKeyDigest && byteLength == other.byteLength && sha256.contentEquals(other.sha256)

        override fun hashCode(): Int = 31 * byteLength.hashCode() + sha256.contentHashCode()
    }

    private class ByteSpool(initialCapacity: Int) {
        var buffer: ByteArray = ByteArray(maxOf(16, initialCapacity))
            private set
        var size: Int = 0
            private set

        fun reset() {
            size = 0
        }

        fun append(
            src: ByteArray,
            offset: Int,
            length: Int,
        ) {
            if (length == 0) return
            ensureCapacity(size + length)
            src.copyInto(buffer, size, offset, offset + length)
            size += length
        }

        fun appendSegment(
            seg: MemorySegment,
            offset: Long,
            length: Long,
        ) {
            if (length == 0L) return
            if (size.toLong() + length > MAX_ARRAY_SIZE.toLong()) {
                throw CborException("Captured CBOR key exceeds JVM ByteArray capacity")
            }
            val intLen = length.toInt()
            ensureCapacity(size + intLen)
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset, buffer, size, intLen)
            size += intLen
        }

        fun copyInto(
            dst: ByteArray,
            dstOffset: Int,
        ) {
            if (size > 0) {
                buffer.copyInto(dst, dstOffset, 0, size)
            }
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)

        private fun ensureCapacity(required: Int) {
            if (required <= buffer.size) return
            var next = buffer.size
            while (next < required) {
                next = if (next >= MAX_ARRAY_SIZE / 2) MAX_ARRAY_SIZE else next * 2
                if (next < required && next == MAX_ARRAY_SIZE) {
                    throw CborException("Spool capacity overflow: required $required bytes")
                }
            }
            buffer = buffer.copyOf(next)
        }
    }

    private class WireSpool(initialCapacity: Long) {
        private var heapBuf: ByteArray? = ByteArray(minOf(maxOf(32L, initialCapacity), 65_536L).toInt())
        private var nativeSeg: MemorySegment? = null
        var size: Long = 0L
            private set

        fun appendByte(b: Int) {
            ensureCapacity(size + 1L)
            val hb = heapBuf
            if (hb != null) {
                hb[size.toInt()] = b.toByte()
            } else {
                nativeSeg!!.set(ValueLayout.JAVA_BYTE, size, b.toByte())
            }
            size++
        }

        fun append(
            src: ByteArray,
            offset: Int,
            length: Int,
        ) {
            if (length == 0) return
            ensureCapacity(size + length.toLong())
            val hb = heapBuf
            if (hb != null) {
                src.copyInto(hb, size.toInt(), offset, offset + length)
            } else {
                MemorySegment.copy(src, offset, nativeSeg!!, ValueLayout.JAVA_BYTE, size, length)
            }
            size += length
        }

        fun appendSegment(
            seg: MemorySegment,
            offset: Long,
            length: Long,
        ) {
            if (length == 0L) return
            ensureCapacity(size + length)
            val hb = heapBuf
            if (hb != null) {
                MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset, hb, size.toInt(), length.toInt())
            } else {
                MemorySegment.copy(seg, offset, nativeSeg!!, size, length)
            }
            size += length
        }

        fun toSegment(): MemorySegment {
            val hb = heapBuf
            return if (hb != null) {
                MemorySegment.ofArray(hb).asSlice(0L, size)
            } else {
                nativeSeg!!.asSlice(0L, size)
            }
        }

        private fun ensureCapacity(required: Long) {
            val hb = heapBuf
            if (hb != null) {
                if (required <= hb.size.toLong()) return
                if (required <= MAX_ARRAY_SIZE.toLong()) {
                    var next = hb.size.toLong()
                    while (next < required) {
                        next = minOf(MAX_ARRAY_SIZE.toLong(), next * 2L)
                    }
                    heapBuf = hb.copyOf(next.toInt())
                    return
                }
                // Promote >2 GiB item wire snapshot to auto-managed off-heap Arena segment
                var nextCap = maxOf(hb.size.toLong() * 2L, required)
                if (nextCap < required) nextCap = required
                val promoted = Arena.ofAuto().allocate(nextCap)
                MemorySegment.copy(hb, 0, promoted, ValueLayout.JAVA_BYTE, 0L, size.toInt())
                heapBuf = null
                nativeSeg = promoted
                return
            }
            val ns = nativeSeg!!
            if (required <= ns.byteSize()) return
            val nextCap = maxOf(ns.byteSize() * 2L, required)
            val grown = Arena.ofAuto().allocate(nextCap)
            MemorySegment.copy(ns, 0L, grown, 0L, size)
            nativeSeg = grown
        }
    }

    companion object {
        private val EMPTY_BYTES = ByteArray(0)
        private val EMPTY_SEGMENT: MemorySegment = MemorySegment.ofArray(EMPTY_BYTES)
        private const val MAX_PREVIEW_CAPTURE_BYTES: Int = 256
        private const val MAX_BOUNDED_KEY_BYTES: Long = 65_536L
        private const val MAX_ARRAY_SIZE: Int = Int.MAX_VALUE - 8

        private const val SCAN_INDEF_ARRAY: Long = -1L
        private const val SCAN_INDEF_MAP_KEY: Long = -2L
        private const val SCAN_INDEF_MAP_VAL: Long = -3L
        private const val SCAN_INDEF_BYTES: Long = -4L
        private const val SCAN_INDEF_TEXT: Long = -5L

        /**
         * Creates a zero-copy [CborParser] reading directly from [bytes] without allocating
         * a [CborBytePipe] or entering `runBlocking`.
         */
        @JvmStatic
        @JvmOverloads
        fun fromBytes(
            bytes: ByteArray,
            config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ): CborParser = fromBytes(bytes, 0, bytes.size, config)

        /**
         * Creates a zero-copy [CborParser] reading directly from `bytes[offset .. offset + length)`
         * without copying the slice or allocating a [CborBytePipe].
         */
        @JvmStatic
        @JvmOverloads
        fun fromBytes(
            bytes: ByteArray,
            offset: Int,
            length: Int,
            config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ): CborParser {
            require(offset >= 0 && length >= 0 && offset <= bytes.size - length) {
                "Slice (offset=$offset, length=$length) out of bounds for array of size ${bytes.size}"
            }
            val slice = MemorySegment.ofArray(bytes).asSlice(offset.toLong(), length.toLong())
            return CborParser(
                pipeOrNull = null,
                config = config,
                closePipeOnClose = false,
                initialSlice = SliceSource(slice),
            )
        }

        /**
         * Creates a zero-copy [CborParser] over [buffer]'s remaining bytes (`position .. limit`),
         * advancing `buffer.position` to `limit` without allocating a [CborBytePipe].
         */
        @JvmStatic
        @JvmOverloads
        fun fromBuffer(
            buffer: LongByteBuffer,
            config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ): CborParser {
            val slice = buffer.asSlice()
            buffer.position(buffer.limit())
            return CborParser(
                pipeOrNull = null,
                config = config,
                closePipeOnClose = false,
                initialSlice = SliceSource(slice),
            )
        }

        /**
         * Creates a [CborParser] over [buffer]'s remaining bytes (`position .. limit`),
         * advancing `buffer.position` to `limit` without allocating a [CborBytePipe].
         */
        @JvmStatic
        @JvmOverloads
        fun fromBuffer(
            buffer: ByteBuffer,
            config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ): CborParser {
            if (buffer.hasArray() && !buffer.isReadOnly) {
                val arrayOffset = buffer.arrayOffset() + buffer.position()
                val len = buffer.remaining()
                buffer.position(buffer.limit())
                return fromBytes(buffer.array(), arrayOffset, len, config)
            }
            if (buffer.isDirect) {
                val slice = MemorySegment.ofBuffer(buffer)
                buffer.position(buffer.limit())
                return CborParser(
                    pipeOrNull = null,
                    config = config,
                    closePipeOnClose = false,
                    initialSlice = SliceSource(slice),
                )
            }
            val copy = ByteArray(buffer.remaining())
            buffer.get(copy)
            return fromBytes(copy, 0, copy.size, config)
        }
    }
}
