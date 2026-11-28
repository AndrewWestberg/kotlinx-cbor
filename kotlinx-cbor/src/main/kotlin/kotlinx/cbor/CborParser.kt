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

internal class SliceParserSpec private constructor(
    rawSegment: Any,
    @get:JvmSynthetic
    internal val baseOffset: Long,
    @get:JvmSynthetic
    internal val initialDepth: Int,
    @get:JvmSynthetic
    internal val failIncompleteHook: (() -> Nothing)?,
) {
    @get:JvmSynthetic
    internal val segment: MemorySegment = rawSegment as MemorySegment

    companion object {
        @JvmSynthetic
        internal operator fun invoke(
            segment: MemorySegment,
            baseOffset: Long = 0L,
            initialDepth: Int = 0,
            failIncompleteHook: (() -> Nothing)? = null,
        ): SliceParserSpec = SliceParserSpec(segment, baseOffset, initialDepth, failIncompleteHook)
    }
}

/**
 * Incremental pull parser that streams sequential [CborTokenType] events and materializes root
 * items or selected subtrees from a bounded [CborBytePipe] or zero-copy in-memory byte slice.
 *
 * Enforces [CborDecoderConfig] and [CborStreamConstraints] uniformly across synchronous slices and
 * arbitrary streaming chunk boundaries without secondary wire scanners.
 */
public class CborParser private constructor(
    private val pipeOrNull: CborBytePipe?,
    public val config: CborDecoderConfig,
    private val closePipeOnClose: Boolean,
    private val initialSlice: SliceParserSpec?,
) : Closeable {
    @JvmOverloads
    public constructor(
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
    private val initialDepth: Int = initialSlice?.initialDepth ?: 0
    private val documentStartOffset: Long = initialSlice?.baseOffset ?: 0L
    private val failIncompleteHook: (() -> Nothing)? = initialSlice?.failIncompleteHook
    private val effectiveMaxDepth: Long = minOf(config.maxNestingDepth, config.streamConstraints.maxNestingDepth).toLong()

    private var window: MemorySegment = initialSlice?.segment ?: EMPTY_SEGMENT
    private var windowPos: Long = 0L
    private var windowLen: Long = initialSlice?.segment?.byteSize() ?: 0L
    private var windowCommittedPos: Long = 0L
    private var windowBaseOffset: Long = initialSlice?.baseOffset ?: 0L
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
    public var currentToken: CborTokenType? = null
        private set
    public var currentOffset: Long = 0L
        private set
    private var currentItemStartOffset: Long = 0L
    private var currentItemWindowStart: Long = -1L
    private val currentHeaderBytes = ByteArray(9)
    private var currentHeaderLen: Int = 0

    private var rawArgument: ULong = 0uL
    public var currentLength: Long = -1L
        private set
    public var isCurrentIndefinite: Boolean = false
        private set
    public var floatValue: Double = 0.0
        private set
    public var floatWidthBytes: Int = 0
        private set

    // Definite string payload streaming state
    public var remainingPayloadBytes: Long = 0L
        private set
    private var payloadBytesReadSoFar: Long = 0L
    private var pendingStringCompletion: Boolean = false
    private var pendingStringIsText: Boolean = false

    // Stateful UTF-8 decoder across pipe chunks within a single definite text string
    private var utf8Needed: Int = 0
    private var utf8LeadByte: Int = 0
    private var utf8LeadOffset: Long = 0L
    private var utf8CheckSecond: Boolean = false

    // Active map-key capture count and canonical semantic key hasher count
    private var activeKeyCaptures: Int = 0
    private var activeSemanticHashers: Int = 0
    private var currentTokenCompletedItem: Boolean = false

    // Active iterative tree materialization state (for pipe window retention & suppression of redundant key tracking)
    private var activeTreeBuildBaseDepth: Int = -1
    private var activeTreeStartStreamOffset: Long = -1L
    private var activeTreeSpool: ActiveTreeSpool? = null

    public val isClosed: Boolean
        get() = closed

    @get:JvmSynthetic
    internal val isInMemorySlice: Boolean
        get() = pipeOrNull == null

    private val sourceCapacity: Long
        get() = pipeOrNull?.capacity ?: initialSliceCapacity

    public val streamOffset: Long
        get() {
            syncWindowWithPipe()
            return windowBaseOffset + windowPos
        }

    public val nestingDepth: Int
        get() = depth

    public val readContext: CborReadContext
        get() = if (depth == 0) rootContext else framePool[depth - 1].context

    @get:Throws(CborException::class)
    public val currentName: String?
        get() =
            if (currentToken?.isStructureStart == true) {
                readContext.parent?.currentName
            } else {
                readContext.currentName
            }

    public val expectedLength: Long
        get() = readContext.expectedLength

    public val remainingExpectedLength: Long
        get() = readContext.remainingExpectedLength

    public val hasCurrentTag: Boolean
        get() = activeTagCount > 0

    @get:JvmName("getUlongValue")
    public val ulongValue: ULong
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
    public val longValue: Long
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
    public val intValue: Int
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

    public val bigIntegerValue: BigInteger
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
    public val tagValue: ULong
        get() {
            check(activeTagCount > 0) {
                "tagValue requires TAG token or enclosed tagged value, got $currentToken"
            }
            return activeInnermostTag
        }

    /** Returns the raw 64-bit unsigned tag bits as a Java-friendly `long` (interpret with `Long.toUnsignedString`). */
    public val tagLongValue: Long
        get() = tagValue.toLong()

    /**
     * Returns the active tag chain (outermost to innermost) attached to the current [CborTokenType.TAG]
     * or its enclosed value token, as raw 64-bit unsigned tag bits in Java-friendly `Long` form.
     */
    public val currentTags: List<Long>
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
    public val currentULongTags: List<ULong>
        get() {
            if (activeTagCount == 0) return emptyList()
            val out = ArrayList<ULong>(activeTagCount)
            for (i in 0 until activeTagCount) {
                out.add(pendingTagValues[i].toULong())
            }
            return out
        }

    @get:JvmName("getSimpleValue")
    public val simpleValue: UByte
        get() {
            check(currentToken == CborTokenType.SIMPLE_VALUE) { "simpleValue requires SIMPLE_VALUE token, got $currentToken" }
            return rawArgument.toUByte()
        }

    public val simpleByteValue: Byte
        get() = simpleValue.toByte()

    @get:Throws(CborException::class)
    public val booleanValue: Boolean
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

    public fun containerPath(): String = buildContainerPath(depth)

    @JvmSynthetic
    internal fun buildContainerPathUpTo(frameCount: Int): String = buildContainerPath(frameCount)

    @JvmSynthetic
    internal fun hasCachedText(): Boolean = cachedText != null

    @JvmSynthetic
    internal fun hasCachedBytes(): Boolean = cachedBytes != null

    /** Emits all remaining tokens from this parser as a cold [Flow]. */
    public fun asTokenFlow(): Flow<CborTokenType> =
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
    public suspend fun nextToken(): CborTokenType? {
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
    public suspend fun nextFieldName(): String? {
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

    private fun completeDefiniteStringPayload() {
        if (!pendingStringCompletion) return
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
            consumeWindowUpTo(windowPos)
            onItemCompleted(suppressValidationError = true)
            throw utf8Error
        }
        if (activeSemanticHashers > 0) {
            notifySemanticEndDefiniteString()
        }
        onItemCompleted()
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
                if (activeSemanticHashers > 0) {
                    notifySemanticEndContainer()
                }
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
            if (initial != 0xff && parent != null) {
                validateParentIndefiniteCapacityBeforeChild(parent, tokenStartOffset, initial)
            }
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
                enforceDocumentBytesAfterHeader(tokenStartOffset, initial)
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

            enforceDocumentBytesAfterHeader(tokenStartOffset, initial)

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

    private fun nextTokenSlowSlice(): CborTokenType? {
        if (pendingStringCompletion && !trySkipDefiniteStringInWindow()) {
            failIncompleteOrTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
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
                if (activeSemanticHashers > 0) {
                    notifySemanticEndContainer()
                }
                onItemCompleted()
                return endTok
            }
        }

        if (!tryEnsureWindowReadable()) {
            if (pendingTagDepth > 0 || depth > 0) {
                failIncompleteOrTruncated(streamOffset, unreadCount = 0L)
            }
            currentToken = null
            return null
        }

        val parent = if (depth > 0) framePool[depth - 1] else null
        val tokenStartOffset = streamOffset
        val initial = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
        if (pendingTagDepth == 0) {
            if (initial != 0xff && parent != null) {
                validateParentIndefiniteCapacityBeforeChild(parent, tokenStartOffset, initial)
            }
            currentItemStartOffset = tokenStartOffset
            currentItemWindowStart = windowPos
            pendingTagRawSpool.reset()
            onItemStartingInParent(tokenStartOffset)
        }
        currentTokenCompletedItem = false

        try {
            readWindowByteCommittedToKeySpools()
            val major = initial ushr 5
            val info = initial and 31
            currentOffset = tokenStartOffset
            currentHeaderBytes[0] = initial.toByte()
            currentHeaderLen = 1

            if (initial == 0xff) {
                enforceDocumentBytesAfterHeader(tokenStartOffset, initial)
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
                    readArgumentInSlice(info, tokenStartOffset, initial, major)
                }

            enforceDocumentBytesAfterHeader(tokenStartOffset, initial)

            val hadTags = pendingTagDepth > 0
            val innerTag = innermostPendingTag
            if (major == 2 && info != 31 && arg > 0L) {
                if (hadTags &&
                    (config.validateBignumTags || config.requirePreferredSerialization) &&
                    (innerTag == 2uL || innerTag == 3uL)
                ) {
                    if (!tryEnsureWindowReadable()) {
                        failIncompleteOrTruncated(tokenStartOffset, unreadCount = currentHeaderLen.toLong())
                    }
                    val firstPayloadByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
                    if (firstPayloadByte == 0) {
                        pendingTagDepth = 0
                        innermostPendingTag = 0uL
                        armPendingStringPayload(arg, isText = false)
                        fail("Non-preferred leading zero byte in bignum tag $innerTag", streamOffset, 0)
                    }
                }
                if (parent != null && parent.major == 2 && parent.bignumTag != 0uL && !parent.bignumSawFirstByte) {
                    if (!tryEnsureWindowReadable()) {
                        failIncompleteOrTruncated(tokenStartOffset, unreadCount = currentHeaderLen.toLong())
                    }
                    val firstPayloadByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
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
                if (activeSemanticHashers > 0) {
                    notifySemanticEndContainer()
                }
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

        val parent = if (depth > 0) framePool[depth - 1] else null
        val tokenStartOffset = streamOffset
        val initialPeek = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
        if (pendingTagDepth == 0) {
            if (initialPeek != 0xff && parent != null) {
                validateParentIndefiniteCapacityBeforeChild(parent, tokenStartOffset, initialPeek)
            }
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

            if (initial == 0xff) {
                enforceDocumentBytesAfterHeader(tokenStartOffset, initial)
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

            enforceDocumentBytesAfterHeader(tokenStartOffset, initial)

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

    private fun validateParentIndefiniteCapacityBeforeChild(
        parent: ParserFrame,
        tokenStartOffset: Long,
        initial: Int,
    ) {
        if (!parent.indefinite) return
        when (parent.major) {
            2, 3 -> {
                val maxChunks = config.streamConstraints.maxChunks
                if (parent.index >= maxChunks) {
                    fail(
                        "Indefinite CBOR ${containerKind(parent.major)} chunk count exceeds maxChunks ($maxChunks)",
                        tokenStartOffset,
                        initial,
                    )
                }
            }
            4 -> {
                val maxLen = config.streamConstraints.maxCollectionLength
                if (parent.index >= maxLen) {
                    fail(
                        "Indefinite CBOR array length exceeds maxCollectionLength ($maxLen)",
                        tokenStartOffset,
                        initial,
                    )
                }
            }
            5 -> {
                if (!parent.inValue) {
                    val maxLen = config.streamConstraints.maxCollectionLength
                    if (parent.index >= maxLen) {
                        fail(
                            "Indefinite CBOR map length exceeds maxCollectionLength ($maxLen)",
                            tokenStartOffset,
                            initial,
                        )
                    }
                }
            }
        }
    }

    private fun enforceDocumentBytesAfterHeader(
        tokenStartOffset: Long,
        initial: Int,
    ) {
        val maxDocBytes = config.streamConstraints.maxDocumentBytes
        if (streamOffset - documentStartOffset > maxDocBytes) {
            fail(
                "CBOR document size exceeds maxDocumentBytes ($maxDocBytes)",
                tokenStartOffset,
                initial,
            )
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
        if (activeSemanticHashers > 0) {
            if (parent.major in 2..3) {
                notifySemanticEndIndefiniteString()
            } else {
                notifySemanticEndContainer()
            }
        }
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
            if (initialDepth.toLong() + depth.toLong() + pendingTagDepth.toLong() + 1L > effectiveMaxDepth) {
                fail("CBOR tag nesting depth exceeds maxNestingDepth ($effectiveMaxDepth)", tokenStartOffset, initial)
            }
            val uTag = arg.toULong()
            pushPendingTag(uTag)
            pendingTagRawSpool.append(currentHeaderBytes, 0, currentHeaderLen)
            if (activeSemanticHashers > 0) {
                notifySemanticTag(uTag)
            }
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
                if (activeSemanticHashers > 0) {
                    notifySemanticScalar(0, uArg)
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
                if (activeSemanticHashers > 0) {
                    notifySemanticScalar(1, uArg)
                }
                onItemCompleted()
                return CborTokenType.NEGATIVE_INTEGER
            }
            2, 3 -> {
                if (info == 31) {
                    if (initialDepth.toLong() + depth.toLong() + 1L > effectiveMaxDepth) {
                        fail(
                            "CBOR container nesting depth exceeds maxNestingDepth ($effectiveMaxDepth)",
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
                    if (activeSemanticHashers > 0) {
                        notifySemanticStartIndefiniteString(major)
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
                val maxStringBytes = config.streamConstraints.maxStringBytes
                if (arg > maxStringBytes) {
                    fail(
                        "CBOR ${containerKind(major)} length ($arg bytes) exceeds maxStringBytes ($maxStringBytes)",
                        tokenStartOffset,
                        initial,
                    )
                }
                val remainingDocBudget = config.streamConstraints.maxDocumentBytes - (streamOffset - documentStartOffset)
                if (arg > remainingDocBudget) {
                    fail(
                        "CBOR document size exceeds maxDocumentBytes (${config.streamConstraints.maxDocumentBytes})",
                        tokenStartOffset,
                        initial,
                    )
                }
                if (parent != null && parent.major in 2..3) {
                    if (arg > maxStringBytes - parent.indefStringTotalBytes) {
                        fail(
                            "Indefinite CBOR ${containerKind(parent.major)} total length exceeds maxStringBytes ($maxStringBytes)",
                            tokenStartOffset,
                            initial,
                        )
                    }
                    parent.indefStringTotalBytes += arg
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

                if (activeSemanticHashers > 0) {
                    notifySemanticStartDefiniteString(major)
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
                if (info != 31 && arg > config.streamConstraints.maxCollectionLength) {
                    fail(
                        "CBOR ${containerKind(major)} length ($arg) exceeds maxCollectionLength (${config.streamConstraints.maxCollectionLength})",
                        tokenStartOffset,
                        initial,
                    )
                }
                if (arg != 0L && initialDepth.toLong() + depth.toLong() + 1L > effectiveMaxDepth) {
                    fail(
                        "CBOR container nesting depth exceeds maxNestingDepth ($effectiveMaxDepth)",
                        tokenStartOffset,
                        initial,
                    )
                }
                if (activeSemanticHashers > 0) {
                    if (major == 4) {
                        notifySemanticStartArray()
                    } else {
                        notifySemanticStartMap()
                    }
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
                        val uArg = arg.toULong()
                        rawArgument = uArg
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.SIMPLE_VALUE
                        if (activeSemanticHashers > 0) {
                            notifySemanticScalar(6, uArg)
                        }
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
                        val uArg = arg.toULong()
                        rawArgument = uArg
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.SIMPLE_VALUE
                        if (activeSemanticHashers > 0) {
                            notifySemanticScalar(6, uArg)
                        }
                        onItemCompleted()
                        return CborTokenType.SIMPLE_VALUE
                    }
                    25 -> {
                        val halfBits = arg.toInt() and 0xffff
                        val v = halfBitsToDouble(halfBits)
                        if (v.isNaN() && (config.requireCanonicalNaN || config.requirePreferredSerialization) && halfBits != 0x7e00) {
                            fail(
                                "Non-canonical float16 NaN encoding (expected 0xf97e00)",
                                tokenStartOffset,
                                initial,
                            )
                        }
                        floatValue = v
                        floatWidthBytes = 2
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.FLOAT
                        if (activeSemanticHashers > 0) {
                            notifySemanticFloat(v)
                        }
                        onItemCompleted()
                        return CborTokenType.FLOAT
                    }
                    26 -> {
                        val v = singleBitsToDoublePreservingNaN(arg.toInt())
                        if (v.isNaN() && (config.requireCanonicalNaN || config.requirePreferredSerialization)) {
                            fail(
                                "Non-canonical float32 NaN encoding (expected 0xf97e00)",
                                tokenStartOffset,
                                initial,
                            )
                        }
                        if (config.requirePreferredSerialization && shortestFloatByteWidth(v) < 4) {
                            fail("Non-preferred float32 encoding for $v", tokenStartOffset, initial)
                        }
                        floatValue = v
                        floatWidthBytes = 4
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.FLOAT
                        if (activeSemanticHashers > 0) {
                            notifySemanticFloat(v)
                        }
                        onItemCompleted()
                        return CborTokenType.FLOAT
                    }
                    27 -> {
                        val v = Double.fromBits(arg)
                        if (v.isNaN() && (config.requireCanonicalNaN || config.requirePreferredSerialization)) {
                            fail(
                                "Non-canonical float64 NaN encoding (expected 0xf97e00)",
                                tokenStartOffset,
                                initial,
                            )
                        }
                        if (config.requirePreferredSerialization && shortestFloatByteWidth(v) < 8) {
                            fail("Non-preferred float64 encoding for $v", tokenStartOffset, initial)
                        }
                        floatValue = v
                        floatWidthBytes = 8
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.FLOAT
                        if (activeSemanticHashers > 0) {
                            notifySemanticFloat(v)
                        }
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
                ParserFrame(owner = this, context = CborReadContext.create(owner = this, parent = parentCtx, nestingDepth = idx + 1)).also {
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
    public suspend fun readPayloadBytes(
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
            completeDefiniteStringPayload()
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
        if (activeSemanticHashers > 0) {
            notifySemanticStringPayload(window, startPos, avail.toLong())
        }
        windowPos = endPos
        payloadBytesReadSoFar += avail
        remainingPayloadBytes -= avail
        currentItemWindowStart = -1L

        if (remainingPayloadBytes == 0L) {
            completeDefiniteStringPayload()
        }
        return avail
    }

    /**
     * Reads the complete byte payload of the current definite [CborTokenType.BYTE_STRING] or
     * [CborTokenType.START_INDEFINITE_BYTE_STRING]. Repeated calls on the same token return
     * the cached payload until [nextToken] advances.
     */
    @Throws(CborException::class)
    public suspend fun readBytes(): ByteArray {
        cachedBytes?.let { return it }
        return when (currentToken) {
            CborTokenType.BYTE_STRING -> {
                readBytesDefiniteInWindowOrNull()?.let { return it }
                val total = checkArrayStringCapacity(remainingPayloadBytes, "Byte string")
                val out = readDefinitePayloadIncremental(total)
                completeDefiniteStringPayload()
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

    private fun checkArrayStringCapacity(
        byteLen: Long,
        kind: String,
    ): Int {
        if (byteLen > MAX_ARRAY_SIZE.toLong()) {
            throw CborException(
                "$kind length $byteLen exceeds ByteArray limit; use readPayloadBytes",
                offset = currentOffset,
                containerPath = containerPath(),
            )
        }
        return byteLen.toInt()
    }

    private suspend fun readDefinitePayloadIncremental(total: Int): ByteArray {
        if (total == 0) return EMPTY_BYTES
        val maxPrealloc = config.streamConstraints.maxPreallocationBytes.coerceIn(16, MAX_ARRAY_SIZE)
        var buf = ByteArray(minOf(total, maxPrealloc))
        var pos = 0
        while (pos < total) {
            if (pos == buf.size) {
                val nextSize = if (buf.size >= MAX_ARRAY_SIZE / 2) MAX_ARRAY_SIZE else buf.size * 2
                buf = buf.copyOf(minOf(total, maxOf(nextSize, pos + 1)))
            }
            val n = readPayloadBytes(buf, pos, minOf(total - pos, buf.size - pos))
            if (n < 0) break
            pos += n
        }
        return if (buf.size == total) buf else buf.copyOf(total)
    }

    private fun readDefinitePayloadIncrementalBlocking(total: Int): ByteArray {
        if (total == 0) return EMPTY_BYTES
        val maxPrealloc = config.streamConstraints.maxPreallocationBytes.coerceIn(16, MAX_ARRAY_SIZE)
        var buf = ByteArray(minOf(total, maxPrealloc))
        var pos = 0
        while (pos < total) {
            if (pos == buf.size) {
                val nextSize = if (buf.size >= MAX_ARRAY_SIZE / 2) MAX_ARRAY_SIZE else buf.size * 2
                buf = buf.copyOf(minOf(total, maxOf(nextSize, pos + 1)))
            }
            val n = readPayloadBytesBlocking(buf, pos, minOf(total - pos, buf.size - pos))
            if (n < 0) break
            pos += n
        }
        return if (buf.size == total) buf else buf.copyOf(total)
    }

    private fun readBytesDefiniteInWindowOrNull(): ByteArray? {
        val total = checkArrayStringCapacity(remainingPayloadBytes, "Byte string")
        if (total == 0) {
            completeDefiniteStringPayload()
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
            if (activeSemanticHashers > 0) {
                notifySemanticStringPayload(window, startPos, total.toLong())
            }
            windowPos = endPos
            payloadBytesReadSoFar += total
            remainingPayloadBytes = 0L
            completeDefiniteStringPayload()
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
    public suspend fun readText(): String {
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
                val total = checkArrayStringCapacity(remainingPayloadBytes, "Text string")
                val out = readDefinitePayloadIncremental(total)
                completeDefiniteStringPayload()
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
        val total = checkArrayStringCapacity(remainingPayloadBytes, "Text string")
        val mapKeyFrame =
            if (depth > 0 && activeTagCount == 0) {
                framePool[depth - 1].takeIf { it.major == 5 && !it.inValue }
            } else {
                null
            }
        if (total == 0) {
            completeDefiniteStringPayload()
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
            if (activeSemanticHashers > 0) {
                notifySemanticStringPayload(window, startPos, total.toLong())
            }
            windowPos = endPos
            payloadBytesReadSoFar += total
            remainingPayloadBytes = 0L
            completeDefiniteStringPayload()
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
    public suspend fun skipChildren() {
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
            if (activeSemanticHashers > 0) {
                notifySemanticStringPayload(window, startPos, rem)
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
        if (activeSemanticHashers > 0) {
            notifySemanticEndDefiniteString()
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
    public suspend fun readDataItemOrNull(): CborDataItem? =
        if (isInMemorySlice) {
            readNextItemSlice(initialTag = null, allowRootEof = true)
        } else {
            readNextItemPipe(initialTag = null, allowRootEof = true)
        }

    /**
     * Materializes the next complete [CborDataItem] from the stream, throwing [CborException] at EOF.
     * Preserves raw wire slices across pipe refills so [Cbor.rawSliceOrNull] remains lossless.
     */
    @Throws(CborException::class)
    public suspend fun readDataItem(): CborDataItem =
        if (isInMemorySlice) {
            readNextItemSlice(initialTag = null, allowRootEof = false)!!
        } else {
            readNextItemPipe(initialTag = null, allowRootEof = false)!!
        }

    /**
     * Materializes a single root [CborDataItem] and verifies clean end-of-stream with zero trailing bytes.
     *
     * When backed by a [CborBytePipe], any malformed input, constraint failure, or trailing byte
     * immediately aborts the pipe via [CborBytePipe.abort] so concurrent writers wake without deadlocking.
     */
    @Throws(CborException::class)
    public suspend fun readDataItemFull(): CborDataItem = readRootFullWithPendingTag(null)

    @JvmSynthetic
    internal suspend fun readRootWithPendingTag(tag: CborTag?): CborDataItem? =
        if (isInMemorySlice) {
            readNextItemSlice(initialTag = tag, allowRootEof = true)
        } else {
            readNextItemPipe(initialTag = tag, allowRootEof = true)
        }

    @JvmSynthetic
    internal suspend fun readRootFullWithPendingTag(tag: CborTag?): CborDataItem {
        if (isInMemorySlice) {
            return readRootFullSliceWithPendingTag(tag)
        }
        if (depth != 0 || pendingTagDepth != 0 || pendingStringCompletion) {
            val ex =
                CborException(
                    "readDataItemFull requires parser at root boundary at offset $streamOffset",
                    offset = streamOffset,
                    containerPath = containerPath(),
                )
            pipeOrNull?.abort(ex)
            throw ex
        }
        try {
            val item = readNextItemPipe(initialTag = tag, allowRootEof = false)!!
            if (ensureWindowReadable()) {
                val offending = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
                throw CborException(
                    message = "Trailing bytes after CBOR data item at offset $streamOffset (${formatHexByte(offending)}) in $",
                    offset = streamOffset,
                    offendingByte = offending,
                    containerPath = "$",
                )
            }
            return item
        } catch (t: Throwable) {
            pipeOrNull?.abort(t)
            throw t
        }
    }

    @JvmSynthetic
    internal fun readRootFullSliceWithPendingTag(tag: CborTag?): CborDataItem {
        if (depth != 0 || pendingTagDepth != 0 || pendingStringCompletion) {
            throw CborException(
                "readDataItemFull requires parser at root boundary at offset $streamOffset",
                offset = streamOffset,
                containerPath = containerPath(),
            )
        }
        val item = readNextItemSlice(initialTag = tag, allowRootEof = false)!!
        if (tryEnsureWindowReadable()) {
            val offending = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
            throw CborException(
                message = "Trailing bytes after CBOR data item at offset $streamOffset (${formatHexByte(offending)}) in $",
                offset = streamOffset,
                offendingByte = offending,
                containerPath = "$",
            )
        }
        return item
    }

    /**
     * Materializes the complete [CborDataItem] (including any enclosing tags) starting at [currentToken],
     * detaching or pinning its wire bytes across pipe window refills so [Cbor.rawSliceOrNull] and
     * `KeepRaw.fromDataItem` remain lossless.
     */
    @Throws(CborException::class)
    public suspend fun readCurrentDataItem(): CborDataItem =
        if (isInMemorySlice) {
            readCurrentDataItemSlice()
        } else {
            readCurrentDataItemPipe()
        }

    private fun recoverFromTreeBuildFailure(savedBaseDepth: Int) {
        if (pendingStringCompletion && remainingPayloadBytes > 0L) {
            discardRemainingStringPayloadBlocking()
        } else {
            consumeWindowUpTo(windowPos)
        }
        finishTreeBuildRecovery(savedBaseDepth)
    }

    private suspend fun recoverFromTreeBuildFailureSuspend(savedBaseDepth: Int) {
        if (pendingStringCompletion && remainingPayloadBytes > 0L) {
            discardRemainingStringPayload()
        } else {
            consumeWindowUpTo(windowPos)
        }
        finishTreeBuildRecovery(savedBaseDepth)
    }

    private fun finishTreeBuildRecovery(savedBaseDepth: Int) {
        val poppedAnyFrame = depth > savedBaseDepth
        while (depth > savedBaseDepth) {
            val popped = framePool[--depth]
            if (popped.capturingKey) {
                popped.capturingKey = false
                activeKeyCaptures = (activeKeyCaptures - 1).coerceAtLeast(0)
            }
            if (popped.capturingSemanticKey) {
                popped.capturingSemanticKey = false
                activeSemanticHashers = (activeSemanticHashers - 1).coerceAtLeast(0)
            }
            popped.clearPendingKeyPreview()
        }
        pendingTagDepth = 0
        innermostPendingTag = 0uL
        activeTagCount = 0
        activeInnermostTag = 0uL
        remainingPayloadBytes = 0L
        payloadBytesReadSoFar = 0L
        utf8Needed = 0
        utf8CheckSecond = false
        pendingStringCompletion = false
        currentToken = null
        currentItemWindowStart = -1L
        if (savedBaseDepth > 0 && poppedAnyFrame) {
            onItemCompleted(suppressValidationError = true)
        }
    }

    private fun buildActiveCborTagChain(): CborTag? {
        if (activeTagCount == 0) return null
        var cur: CborTag? = null
        for (i in 0 until activeTagCount) {
            cur = CborTag(pendingTagValues[i].toULong(), tag = cur)
        }
        return cur
    }

    private fun attachOuterPendingTag(
        outerTag: CborTag?,
        innerTag: CborTag?,
    ): CborTag? {
        if (outerTag == null) return innerTag
        if (innerTag == null) return outerTag
        val chain = ArrayList<CborTag>(4)
        var cur: CborTag? = innerTag
        while (cur != null) {
            chain.add(cur)
            cur = cur.tag
        }
        var acc: CborTag = outerTag
        for (i in chain.lastIndex downTo 0) {
            val t = chain[i]
            val tSlice = t.cbor
            acc =
                if (tSlice != null) {
                    CborTag.trusted(t.ulongValue, acc, tSlice)
                } else {
                    CborTag(t.ulongValue, acc)
                }
        }
        return acc
    }

    private fun countOuterPendingTags(tag: CborTag?): Int {
        var c = 0
        var cur = tag
        while (cur != null) {
            c++
            cur = cur.tag
        }
        return c
    }

    // =========================================================================
    // Synchronous Zero-Copy Slice Iterative Tree Materializer
    // =========================================================================

    @JvmSynthetic
    internal fun readNextItemSlice(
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
        if (pendingStringCompletion && !trySkipDefiniteStringInWindow()) {
            failIncompleteOrTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
        }
        popCompletedDefiniteFrames()
        if (!tryEnsureWindowReadable()) {
            if (pendingTagDepth > 0 || depth > 0) {
                failIncompleteOrTruncated(streamOffset, unreadCount = 0L)
            }
            if (allowRootEof) return null
            failIncompleteHook?.invoke()
            val eofOffset = streamOffset
            throw CborException(
                message = "End of CBOR input at offset $eofOffset (unread=0, capacity=$sourceCapacity)",
                offset = eofOffset,
                containerPath = "$",
            )
        }

        val outerTagDepth = countOuterPendingTags(initialTag)
        if (outerTagDepth > 0 && initialDepth.toLong() + depth.toLong() + outerTagDepth.toLong() > effectiveMaxDepth) {
            val firstByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
            fail("CBOR tag nesting depth exceeds maxNestingDepth ($effectiveMaxDepth)", streamOffset, firstByte)
        }

        val baseDepth = depth
        val savedBaseDepth = activeTreeBuildBaseDepth
        val savedTreeStart = activeTreeStartStreamOffset
        activeTreeBuildBaseDepth = baseDepth
        activeTreeStartStreamOffset = streamOffset
        try {
            val item = materializeSliceLoop(initialOuterTag = initialTag, initialOpenFrame = null)
            currentToken = null
            currentItemWindowStart = -1L
            return item
        } catch (e: CborException) {
            recoverFromTreeBuildFailure(baseDepth)
            throw e
        } finally {
            activeTreeBuildBaseDepth = savedBaseDepth
            activeTreeStartStreamOffset = savedTreeStart
        }
    }

    private fun readCurrentDataItemSlice(): CborDataItem {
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
            return CborTextString(text, tag = buildActiveCborTagChain()).also {
                it.parsedDepth = initialDepth + depth
            }
        }
        if (tok == CborTokenType.BYTE_STRING && cachedBytes != null) {
            val bytes = cachedBytes!!
            cachedBytes = null
            return CborByteString(bytes, tag = buildActiveCborTagChain()).also {
                it.parsedDepth = initialDepth + depth
            }
        }
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            check(payloadBytesReadSoFar == 0L) {
                "Cannot materialize $tok at offset $currentOffset after partial payload read ($payloadBytesReadSoFar bytes)"
            }
        }

        val itemWinStart = currentItemWindowStart
        check(itemWinStart >= 0L) { "Expected contiguous window start for in-memory slice token" }

        // Scalar already finished
        if (tok == CborTokenType.UNSIGNED_INTEGER ||
            tok == CborTokenType.NEGATIVE_INTEGER ||
            tok == CborTokenType.SIMPLE_VALUE ||
            tok == CborTokenType.FLOAT
        ) {
            val bodyStart = windowPos - currentHeaderLen
            val tagChain = parseSliceTagHeaders(itemWinStart, bodyStart, outerTag = null)
            val bodySlice = window.asSlice(bodyStart, currentHeaderLen.toLong())
            currentItemWindowStart = -1L
            return buildScalarItemFromCurrent(tok, tagChain, bodySlice, parsedDepth = initialDepth + depth)
        }

        // Definite string before payload read
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            val bodyStart = windowPos - currentHeaderLen
            val tagChain = parseSliceTagHeaders(itemWinStart, bodyStart, outerTag = null)
            if (!trySkipDefiniteStringInWindow()) {
                failIncompleteOrTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
            }
            val bodySlice = window.asSlice(bodyStart, windowPos - bodyStart)
            return if (tok == CborTokenType.BYTE_STRING) {
                CborByteString.trusted(tagChain, bodySlice).also { it.parsedDepth = initialDepth + depth }
            } else {
                CborTextString.trusted(tagChain, bodySlice).also { it.parsedDepth = initialDepth + depth }
            }
        }

        val baseDepth = if (tok.isStructureStart) depth - 1 else depth
        val savedBaseDepth = activeTreeBuildBaseDepth
        val savedTreeStart = activeTreeStartStreamOffset
        activeTreeBuildBaseDepth = baseDepth
        activeTreeStartStreamOffset = currentItemStartOffset
        try {
            if (tok == CborTokenType.TAG) {
                val preTags = parseSliceTagHeaders(itemWinStart, windowPos, outerTag = null)
                return materializeSliceLoop(initialOuterTag = preTags, initialOpenFrame = null)
            }
            // tok.isStructureStart: framePool[depth - 1] is already open!
            val openParserFrame = framePool[depth - 1]
            openParserFrame.disableDuplicateKeyTrackingForTreeBuild()
            val bodyStart = windowPos - currentHeaderLen
            val tagChain = parseSliceTagHeaders(itemWinStart, bodyStart, outerTag = null)
            val rootFrame =
                SliceTreeFrame(
                    major = openParserFrame.major,
                    indefinite = openParserFrame.indefinite,
                    declaredRemaining = openParserFrame.remaining,
                    bodyWinStart = bodyStart,
                    tag = tagChain,
                    containerParsedDepth = initialDepth + depth - 1,
                    parserFrameDepth = depth - 1,
                    maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                )
            return materializeSliceLoop(initialOuterTag = null, initialOpenFrame = rootFrame)
        } catch (e: CborException) {
            recoverFromTreeBuildFailure(baseDepth)
            throw e
        } finally {
            activeTreeBuildBaseDepth = savedBaseDepth
            activeTreeStartStreamOffset = savedTreeStart
        }
    }

    private fun parseSliceTagHeaders(
        fromWinPos: Long,
        toWinPos: Long,
        outerTag: CborTag?,
    ): CborTag? {
        var curTag = outerTag
        var p = fromWinPos
        while (p < toWinPos) {
            val b = window.get(ValueLayout.JAVA_BYTE, p).toInt() and 0xff
            val info = b and 31
            val argLen =
                when (info) {
                    in 0..23 -> 0L
                    24 -> 1L
                    25 -> 2L
                    26 -> 4L
                    else -> 8L
                }
            val uVal: ULong =
                when (argLen) {
                    0L -> info.toULong()
                    1L -> (window.get(ValueLayout.JAVA_BYTE, p + 1L).toInt() and 0xff).toULong()
                    2L -> (java.lang.Short.reverseBytes(window.get(ValueLayout.JAVA_SHORT_UNALIGNED, p + 1L)).toInt() and 0xffff).toULong()
                    4L -> Integer.reverseBytes(window.get(ValueLayout.JAVA_INT_UNALIGNED, p + 1L)).toUInt().toULong()
                    else -> java.lang.Long.reverseBytes(window.get(ValueLayout.JAVA_LONG_UNALIGNED, p + 1L)).toULong()
                }
            val headerLen = 1L + argLen
            curTag = CborTag.trusted(uVal, curTag, window.asSlice(p, headerLen))
            p += headerLen
        }
        return curTag
    }

    private fun buildScalarItemFromCurrent(
        tok: CborTokenType,
        tagChain: CborTag?,
        bodySlice: MemorySegment,
        parsedDepth: Int,
    ): CborDataItem {
        val item: CborDataItem =
            when (tok) {
                CborTokenType.UNSIGNED_INTEGER ->
                    CborInteger.trusted(rawArgument, CborMajorType.POSITIVE_INTEGER, tagChain, bodySlice)
                CborTokenType.NEGATIVE_INTEGER ->
                    CborInteger.trusted(rawArgument, CborMajorType.NEGATIVE_INTEGER, tagChain, bodySlice)
                CborTokenType.SIMPLE_VALUE -> {
                    val otherType = if (currentHeaderLen == 1) CborOtherType.SIMPLE_VALUE else CborOtherType.SIMPLE_VALUE_NEXT_BYTE
                    CborSimpleValue.trusted(rawArgument.toByte(), otherType, tagChain, bodySlice)
                }
                CborTokenType.FLOAT -> {
                    val otherType =
                        when (floatWidthBytes) {
                            2 -> CborOtherType.IEEE_754_HALF_PRECISION_FLOAT
                            4 -> CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT
                            else -> CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT
                        }
                    CborFloat.trusted(floatValue, otherType, tagChain, bodySlice)
                }
                else -> error("Unexpected scalar token $tok")
            }
        item.parsedDepth = parsedDepth
        return item
    }

    private fun materializeSliceLoop(
        initialOuterTag: CborTag?,
        initialOpenFrame: SliceTreeFrame?,
    ): CborDataItem {
        val stack = ArrayList<SliceTreeFrame>(4)
        var pendingTag: CborTag? = initialOuterTag
        if (initialOpenFrame != null) {
            stack.add(initialOpenFrame)
        }

        while (true) {
            val topBefore = stack.lastOrNull()
            val atMapKeyStart =
                topBefore != null && topBefore.major == 5 && !topBefore.hasPendingKey && pendingTag == null
            prepareNextTokenTransition()
            val tok = tryNextTokenFast() ?: nextTokenSlowSlice() ?: failIncompleteOrTruncated(streamOffset, 0L)

            if (atMapKeyStart && tok != CborTokenType.END_MAP) {
                topBefore.keyStartStreamOffset = currentOffset
                topBefore.keyFirstByte = currentHeaderBytes[0].toInt() and 0xff
            }

            if (tok == CborTokenType.TAG) {
                val tagHeaderStart = windowPos - currentHeaderLen
                pendingTag =
                    CborTag.trusted(
                        rawArgument,
                        pendingTag,
                        window.asSlice(tagHeaderStart, currentHeaderLen.toLong()),
                    )
                continue
            }

            if (tok.isStructureEnd) {
                val finished = stack.removeAt(stack.lastIndex)
                val slice = window.asSlice(finished.bodyWinStart, windowPos - finished.bodyWinStart)
                val completed = finished.finish(slice, config.duplicateMapKeyPolicy)
                if (stack.isEmpty()) return completed
                attachChildToSliceFrame(stack[stack.lastIndex], completed)
                continue
            }

            val itemTag = pendingTag
            pendingTag = null
            val itemParsedDepth = initialDepth + stack.size
            val bodyStart = windowPos - currentHeaderLen

            if (tok.isStructureStart) {
                val openedParserFrame = framePool[depth - 1]
                stack.add(
                    SliceTreeFrame(
                        major = openedParserFrame.major,
                        indefinite = openedParserFrame.indefinite,
                        declaredRemaining = openedParserFrame.remaining,
                        bodyWinStart = bodyStart,
                        tag = itemTag,
                        containerParsedDepth = itemParsedDepth,
                        parserFrameDepth = depth - 1,
                        maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                    ),
                )
                continue
            }

            val completed: CborDataItem =
                if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
                    if (!trySkipDefiniteStringInWindow()) {
                        failIncompleteOrTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
                    }
                    val bodySlice = window.asSlice(bodyStart, windowPos - bodyStart)
                    if (tok == CborTokenType.BYTE_STRING) {
                        CborByteString.trusted(itemTag, bodySlice).also { it.parsedDepth = itemParsedDepth }
                    } else {
                        CborTextString.trusted(itemTag, bodySlice).also { it.parsedDepth = itemParsedDepth }
                    }
                } else {
                    val bodySlice = window.asSlice(bodyStart, currentHeaderLen.toLong())
                    buildScalarItemFromCurrent(tok, itemTag, bodySlice, itemParsedDepth)
                }

            if (stack.isEmpty()) return completed
            attachChildToSliceFrame(stack[stack.lastIndex], completed)
        }
    }

    private fun attachChildToSliceFrame(
        frame: SliceTreeFrame,
        child: CborDataItem,
    ) {
        when (frame.major) {
            2 -> frame.byteChunks!!.add(child as CborByteString)
            3 -> frame.textChunks!!.add(child as CborTextString)
            4 -> frame.arrayItems!!.add(child)
            else -> {
                if (!frame.hasPendingKey) {
                    frame.pendingKey = child
                    frame.hasPendingKey = true
                } else {
                    val key = frame.pendingKey!!
                    frame.pendingKey = null
                    frame.hasPendingKey = false
                    when (config.duplicateMapKeyPolicy) {
                        DuplicateMapKeyPolicy.REJECT -> {
                            if (frame.mapEntries!!.put(key, child) != null) {
                                fail(
                                    reason = "Duplicate map key ${previewCborItem(key)}",
                                    streamFailOffset = frame.keyStartStreamOffset,
                                    offendingByte = frame.keyFirstByte,
                                    frameCount = frame.parserFrameDepth,
                                )
                            }
                        }
                        DuplicateMapKeyPolicy.KEEP_FIRST -> {
                            frame.mapEntries!!.putIfAbsent(key, child)
                        }
                        DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> {
                            frame.mapEntries!![key] = child
                        }
                        DuplicateMapKeyPolicy.KEEP_ALL -> {
                            val prev = frame.mapEntries!!.put(key, child)
                            if (prev != null) {
                                frame.sawDuplicateKeys = true
                            }
                            frame.rawPairs!!.add(key to child)
                        }
                    }
                }
            }
        }
    }

    private class SliceTreeFrame(
        val major: Int,
        val indefinite: Boolean,
        declaredRemaining: Long,
        val bodyWinStart: Long,
        val tag: CborTag?,
        val containerParsedDepth: Int,
        val parserFrameDepth: Int,
        maxPreallocBytes: Int,
    ) {
        private val cappedInitCap: Int =
            if (!indefinite && declaredRemaining > 0L) {
                minOf(declaredRemaining, maxOf(16, maxPreallocBytes / 32).toLong(), 64L).toInt()
            } else {
                0
            }

        val byteChunks: ArrayList<CborByteString>? = if (major == 2) ArrayList() else null
        val textChunks: ArrayList<CborTextString>? = if (major == 3) ArrayList() else null
        val arrayItems: ArrayList<CborDataItem>? = if (major == 4) ArrayList(cappedInitCap) else null
        val mapEntries: LinkedHashMap<CborDataItem, CborDataItem>? =
            if (major == 5) LinkedHashMap(maxOf(4, cappedInitCap)) else null
        var rawPairs: ArrayList<Pair<CborDataItem, CborDataItem>>? = if (major == 5) ArrayList(cappedInitCap) else null
        var sawDuplicateKeys: Boolean = false
        var pendingKey: CborDataItem? = null
        var hasPendingKey: Boolean = false
        var keyStartStreamOffset: Long = 0L
        var keyFirstByte: Int = 0

        fun finish(
            slice: MemorySegment,
            policy: DuplicateMapKeyPolicy,
        ): CborDataItem {
            val out: CborDataItem =
                when (major) {
                    2 -> CborByteString.trusted(tag, slice, chunked = true, chunks = byteChunks!!)
                    3 -> CborTextString.trusted(tag, slice, chunked = true, chunks = textChunks!!)
                    4 -> CborArray.trusted(arrayItems!!, tag, slice, chunked = indefinite)
                    else -> {
                        val retainedPairs =
                            if (policy == DuplicateMapKeyPolicy.KEEP_ALL && sawDuplicateKeys) {
                                rawPairs
                            } else {
                                null
                            }
                        CborMap.trusted(
                            items = mapEntries!!,
                            tag = tag,
                            cbor = slice,
                            chunked = indefinite,
                            rawEntryPairs = retainedPairs,
                        )
                    }
                }
            out.parsedDepth = containerParsedDepth
            return out
        }
    }

    // =========================================================================
    // Streaming Bounded-Pipe Iterative Tree Materializer
    // =========================================================================

    private suspend fun readNextItemPipe(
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

        val outerTagDepth = countOuterPendingTags(initialTag)
        if (outerTagDepth > 0 && initialDepth.toLong() + depth.toLong() + outerTagDepth.toLong() > effectiveMaxDepth) {
            val firstByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
            fail("CBOR tag nesting depth exceeds maxNestingDepth ($effectiveMaxDepth)", streamOffset, firstByte)
        }

        val treeStartStream = streamOffset
        val spoolTracker = ActiveTreeSpool(baseStreamOffset = treeStartStream, initialWindowAnchor = windowPos)
        val baseDepth = depth
        val savedBaseDepth = activeTreeBuildBaseDepth
        val savedTreeStart = activeTreeStartStreamOffset
        val savedSpool = activeTreeSpool
        activeTreeBuildBaseDepth = baseDepth
        activeTreeStartStreamOffset = treeStartStream
        activeTreeSpool = spoolTracker
        try {
            val rootNode =
                materializePipeLoop(
                    spoolTracker = spoolTracker,
                    initialDeferredTags = null,
                    initialOuterTag = initialTag,
                    initialOpenFrame = null,
                )
            val baseSeg = spoolTracker.finishSegment(window, windowPos, this)
            val item = materializeDeferredRoot(rootNode, baseSeg)
            currentToken = null
            currentItemWindowStart = -1L
            return item
        } catch (e: CborException) {
            recoverFromTreeBuildFailureSuspend(baseDepth)
            throw e
        } finally {
            activeTreeBuildBaseDepth = savedBaseDepth
            activeTreeStartStreamOffset = savedTreeStart
            activeTreeSpool = savedSpool
        }
    }

    private suspend fun readCurrentDataItemPipe(): CborDataItem {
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
            return CborTextString(text, tag = buildActiveCborTagChain()).also {
                it.parsedDepth = initialDepth + depth
            }
        }
        if (tok == CborTokenType.BYTE_STRING && cachedBytes != null) {
            val bytes = cachedBytes!!
            cachedBytes = null
            return CborByteString(bytes, tag = buildActiveCborTagChain()).also {
                it.parsedDepth = initialDepth + depth
            }
        }
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            check(payloadBytesReadSoFar == 0L) {
                "Cannot materialize $tok at offset $currentOffset after partial payload read ($payloadBytesReadSoFar bytes)"
            }
        }

        // Case 1: Scalar already finished during nextToken()
        if (tok == CborTokenType.UNSIGNED_INTEGER ||
            tok == CborTokenType.NEGATIVE_INTEGER ||
            tok == CborTokenType.SIMPLE_VALUE ||
            tok == CborTokenType.FLOAT
        ) {
            if (currentItemWindowStart >= 0L) {
                val startInWin = currentItemWindowStart
                val endInWin = windowPos
                val bodyStart = endInWin - currentHeaderLen
                val tagChain = parseSliceTagHeaders(startInWin, bodyStart, outerTag = null)
                val bodySlice = window.asSlice(bodyStart, currentHeaderLen.toLong())
                retainWindowRange(startInWin, endInWin)
                currentItemWindowStart = -1L
                return buildScalarItemFromCurrent(tok, tagChain, bodySlice, parsedDepth = initialDepth + depth)
            }
            val tagSeg = MemorySegment.ofArray(pendingTagRawSpool.toByteArray())
            val tagChain = parseSegmentTagHeaders(tagSeg, 0L, tagSeg.byteSize(), outerTag = null)
            val bodyBytes = currentHeaderBytes.copyOf(currentHeaderLen)
            return buildScalarItemFromCurrent(
                tok,
                tagChain,
                MemorySegment.ofArray(bodyBytes),
                parsedDepth = initialDepth + depth,
            )
        }

        // Case 2: Definite string before payload bytes read
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            val payloadLen = remainingPayloadBytes
            if (currentItemWindowStart >= 0L && windowLen - windowPos >= payloadLen) {
                val startInWin = currentItemWindowStart
                val bodyStart = windowPos - currentHeaderLen
                val tagChain = parseSliceTagHeaders(startInWin, bodyStart, outerTag = null)
                check(trySkipDefiniteStringInWindow())
                val endInWin = windowPos
                val bodySlice = window.asSlice(bodyStart, endInWin - bodyStart)
                retainWindowRange(startInWin, endInWin)
                return if (tok == CborTokenType.BYTE_STRING) {
                    CborByteString.trusted(tagChain, bodySlice).also { it.parsedDepth = initialDepth + depth }
                } else {
                    CborTextString.trusted(tagChain, bodySlice).also { it.parsedDepth = initialDepth + depth }
                }
            }
            val spoolTracker =
                createSpoolForCurrentPrefix(
                    includeCurrentHeader = true,
                    initialCapHint = pendingTagRawSpool.size + currentHeaderLen + minOf(payloadLen, 65_536L),
                )
            val tagEndRel = pendingTagRawSpool.size.toLong()
            val savedTreeStart = activeTreeStartStreamOffset
            val savedSpool = activeTreeSpool
            activeTreeStartStreamOffset = currentItemStartOffset
            activeTreeSpool = spoolTracker
            try {
                finishPendingStringPayload()
                val baseSeg = spoolTracker.finishSegment(window, windowPos, this)
                val tagChain = parseSegmentTagHeaders(baseSeg, 0L, tagEndRel, outerTag = null)
                val bodySlice = baseSeg.asSlice(tagEndRel, baseSeg.byteSize() - tagEndRel)
                return if (tok == CborTokenType.BYTE_STRING) {
                    CborByteString.trusted(tagChain, bodySlice).also { it.parsedDepth = initialDepth + depth }
                } else {
                    CborTextString.trusted(tagChain, bodySlice).also { it.parsedDepth = initialDepth + depth }
                }
            } finally {
                activeTreeStartStreamOffset = savedTreeStart
                activeTreeSpool = savedSpool
            }
        }

        // Case 3 & 4: TAG or Structure start
        val includeHeader = tok.isStructureStart
        val spoolTracker = createSpoolForCurrentPrefix(includeCurrentHeader = includeHeader, initialCapHint = 128L)
        val preTags = buildDeferredTagsFromPendingSpool()
        val baseDepth = if (tok.isStructureStart) depth - 1 else depth
        val savedBaseDepth = activeTreeBuildBaseDepth
        val savedTreeStart = activeTreeStartStreamOffset
        val savedSpool = activeTreeSpool
        activeTreeBuildBaseDepth = baseDepth
        activeTreeStartStreamOffset = currentItemStartOffset
        activeTreeSpool = spoolTracker
        try {
            val rootNode =
                if (tok == CborTokenType.TAG) {
                    materializePipeLoop(
                        spoolTracker = spoolTracker,
                        initialDeferredTags = preTags,
                        initialOuterTag = null,
                        initialOpenFrame = null,
                    )
                } else {
                    val openParserFrame = framePool[depth - 1]
                    openParserFrame.disableDuplicateKeyTrackingForTreeBuild()
                    val bodyRelStart = pendingTagRawSpool.size.toLong()
                    val openPipeFrame =
                        PipeTreeFrame(
                            major = openParserFrame.major,
                            indefinite = openParserFrame.indefinite,
                            declaredRemaining = openParserFrame.remaining,
                            bodyRelStart = bodyRelStart,
                            outerTag = null,
                            deferredTags = preTags,
                            containerParsedDepth = initialDepth + depth - 1,
                            parserFrameDepth = depth - 1,
                            maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                        )
                    materializePipeLoop(
                        spoolTracker = spoolTracker,
                        initialDeferredTags = null,
                        initialOuterTag = null,
                        initialOpenFrame = openPipeFrame,
                    )
                }
            val baseSeg = spoolTracker.finishSegment(window, windowPos, this)
            return materializeDeferredRoot(rootNode, baseSeg)
        } catch (e: CborException) {
            recoverFromTreeBuildFailureSuspend(baseDepth)
            throw e
        } finally {
            activeTreeBuildBaseDepth = savedBaseDepth
            activeTreeStartStreamOffset = savedTreeStart
            activeTreeSpool = savedSpool
        }
    }

    private fun createSpoolForCurrentPrefix(
        includeCurrentHeader: Boolean,
        initialCapHint: Long,
    ): ActiveTreeSpool {
        if (currentItemWindowStart >= 0L) {
            return ActiveTreeSpool(baseStreamOffset = currentItemStartOffset, initialWindowAnchor = currentItemWindowStart)
        }
        val spool = WireSpool(initialCapHint)
        spool.append(pendingTagRawSpool.buffer, 0, pendingTagRawSpool.size)
        if (includeCurrentHeader) {
            spool.append(currentHeaderBytes, 0, currentHeaderLen)
        }
        return ActiveTreeSpool(
            baseStreamOffset = currentItemStartOffset,
            initialWindowAnchor = windowPos,
            preseededSpool = spool,
        )
    }

    private fun buildDeferredTagsFromPendingSpool(): ArrayList<DeferredTag>? {
        if (activeTagCount == 0) return null
        val out = ArrayList<DeferredTag>(activeTagCount)
        val buf = pendingTagRawSpool.buffer
        val limit = pendingTagRawSpool.size
        var p = 0
        var idx = 0
        while (p < limit && idx < activeTagCount) {
            val info = buf[p].toInt() and 31
            val argLen =
                when (info) {
                    in 0..23 -> 0
                    24 -> 1
                    25 -> 2
                    26 -> 4
                    else -> 8
                }
            val nextP = p + 1 + argLen
            out.add(
                DeferredTag(
                    ulongValue = pendingTagValues[idx].toULong(),
                    relStart = p.toLong(),
                    relEnd = nextP.toLong(),
                ),
            )
            p = nextP
            idx++
        }
        return out
    }

    private fun parseSegmentTagHeaders(
        seg: MemorySegment,
        fromPos: Long,
        toPos: Long,
        outerTag: CborTag?,
    ): CborTag? {
        var curTag = outerTag
        var p = fromPos
        while (p < toPos) {
            val b = seg.get(ValueLayout.JAVA_BYTE, p).toInt() and 0xff
            val info = b and 31
            val argLen =
                when (info) {
                    in 0..23 -> 0L
                    24 -> 1L
                    25 -> 2L
                    26 -> 4L
                    else -> 8L
                }
            val uVal: ULong =
                when (argLen) {
                    0L -> info.toULong()
                    1L -> (seg.get(ValueLayout.JAVA_BYTE, p + 1L).toInt() and 0xff).toULong()
                    2L -> (java.lang.Short.reverseBytes(seg.get(ValueLayout.JAVA_SHORT_UNALIGNED, p + 1L)).toInt() and 0xffff).toULong()
                    4L -> Integer.reverseBytes(seg.get(ValueLayout.JAVA_INT_UNALIGNED, p + 1L)).toUInt().toULong()
                    else -> java.lang.Long.reverseBytes(seg.get(ValueLayout.JAVA_LONG_UNALIGNED, p + 1L)).toULong()
                }
            val headerLen = 1L + argLen
            curTag = CborTag.trusted(uVal, curTag, seg.asSlice(p, headerLen))
            p += headerLen
        }
        return curTag
    }

    private suspend fun materializePipeLoop(
        spoolTracker: ActiveTreeSpool,
        initialDeferredTags: ArrayList<DeferredTag>?,
        initialOuterTag: CborTag?,
        initialOpenFrame: PipeTreeFrame?,
    ): DeferredNode {
        val stack = ArrayList<PipeTreeFrame>(4)
        var pendingOuterTag: CborTag? = initialOuterTag
        var pendingTags: ArrayList<DeferredTag>? = initialDeferredTags
        if (initialOpenFrame != null) {
            stack.add(initialOpenFrame)
        }

        while (true) {
            val topBefore = stack.lastOrNull()
            val atMapKeyStart =
                topBefore != null &&
                    topBefore.major == 5 &&
                    topBefore.pendingKeyNode == null &&
                    pendingTags == null &&
                    pendingOuterTag == null
            prepareNextTokenTransition()
            val tok = tryNextTokenFast() ?: nextTokenSlow() ?: failTruncated(streamOffset, 0L)

            if (atMapKeyStart && tok != CborTokenType.END_MAP) {
                topBefore.keyStartStreamOffset = currentOffset
                topBefore.keyFirstByte = currentHeaderBytes[0].toInt() and 0xff
            }

            if (tok == CborTokenType.TAG) {
                val list = pendingTags ?: ArrayList<DeferredTag>(2).also { pendingTags = it }
                val relStart = currentOffset - spoolTracker.baseStreamOffset
                val relEnd = streamOffset - spoolTracker.baseStreamOffset
                list.add(DeferredTag(ulongValue = rawArgument, relStart = relStart, relEnd = relEnd))
                continue
            }

            if (tok.isStructureEnd) {
                val finished = stack.removeAt(stack.lastIndex)
                val relEnd = streamOffset - spoolTracker.baseStreamOffset
                val completedNode = finished.finishNode(relEnd)
                if (stack.isEmpty()) return completedNode
                attachChildToPipeFrame(stack[stack.lastIndex], completedNode, spoolTracker)
                continue
            }

            val curOuterTag = pendingOuterTag
            val curTags = pendingTags
            pendingOuterTag = null
            pendingTags = null
            val itemParsedDepth = initialDepth + stack.size
            val bodyRelStart = currentOffset - spoolTracker.baseStreamOffset

            if (tok.isStructureStart) {
                val openedParserFrame = framePool[depth - 1]
                stack.add(
                    PipeTreeFrame(
                        major = openedParserFrame.major,
                        indefinite = openedParserFrame.indefinite,
                        declaredRemaining = openedParserFrame.remaining,
                        bodyRelStart = bodyRelStart,
                        outerTag = curOuterTag,
                        deferredTags = curTags,
                        containerParsedDepth = itemParsedDepth,
                        parserFrameDepth = depth - 1,
                        maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                    ),
                )
                continue
            }

            val completedNode: DeferredNode =
                if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
                    if (!trySkipDefiniteStringInWindow()) {
                        finishPendingStringPayload()
                    }
                    val bodyRelEnd = streamOffset - spoolTracker.baseStreamOffset
                    DeferredNode.DefiniteString(
                        isText = tok == CborTokenType.TEXT_STRING,
                        outerTag = curOuterTag,
                        tags = curTags,
                        bodyRelStart = bodyRelStart,
                        bodyRelEnd = bodyRelEnd,
                        parsedDepth = itemParsedDepth,
                    )
                } else {
                    val bodyRelEnd = streamOffset - spoolTracker.baseStreamOffset
                    DeferredNode.Scalar(
                        token = tok,
                        rawUArg = rawArgument.toLong(),
                        headerLen = currentHeaderLen,
                        fltVal = floatValue,
                        fltWidth = floatWidthBytes,
                        outerTag = curOuterTag,
                        tags = curTags,
                        bodyRelStart = bodyRelStart,
                        bodyRelEnd = bodyRelEnd,
                        parsedDepth = itemParsedDepth,
                    )
                }

            if (stack.isEmpty()) return completedNode
            attachChildToPipeFrame(stack[stack.lastIndex], completedNode, spoolTracker)
        }
    }

    private fun attachChildToPipeFrame(
        frame: PipeTreeFrame,
        child: DeferredNode,
        spoolTracker: ActiveTreeSpool,
    ) {
        when (frame.major) {
            2, 3, 4 -> frame.children!!.add(child)
            else -> {
                val keyNode = frame.pendingKeyNode
                if (keyNode == null) {
                    frame.pendingKeyNode = child
                } else {
                    frame.pendingKeyNode = null
                    val keyStartRel = keyNode.firstRelStart()
                    val keyEndRel = keyNode.bodyRelEnd
                    val tempKeySeg = spoolTracker.extractAvailableRange(window, keyStartRel, keyEndRel)
                    val keyItem = materializeDeferredWithOffset(keyNode, tempKeySeg, -keyStartRel)
                    when (config.duplicateMapKeyPolicy) {
                        DuplicateMapKeyPolicy.REJECT -> {
                            if (frame.seenKeyIndices!!.put(keyItem, frame.entryPairs!!.size) != null) {
                                fail(
                                    reason = "Duplicate map key ${previewCborItem(keyItem)}",
                                    streamFailOffset = frame.keyStartStreamOffset,
                                    offendingByte = frame.keyFirstByte,
                                    frameCount = frame.parserFrameDepth,
                                )
                            }
                            frame.entryPairs.add(keyNode to child)
                        }
                        DuplicateMapKeyPolicy.KEEP_FIRST -> {
                            if (frame.seenKeyIndices!!.putIfAbsent(keyItem, frame.entryPairs!!.size) == null) {
                                frame.entryPairs.add(keyNode to child)
                            }
                        }
                        DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> {
                            val existingIdx = frame.seenKeyIndices!!.putIfAbsent(keyItem, frame.entryPairs!!.size)
                            if (existingIdx == null) {
                                frame.entryPairs.add(keyNode to child)
                            } else {
                                val firstKeyNode = frame.entryPairs[existingIdx].first
                                frame.entryPairs[existingIdx] = firstKeyNode to child
                            }
                        }
                        DuplicateMapKeyPolicy.KEEP_ALL -> {
                            if (frame.seenKeyIndices!!.put(keyItem, frame.entryPairs!!.size) != null) {
                                frame.sawDuplicateKeys = true
                            }
                            frame.entryPairs.add(keyNode to child)
                        }
                    }
                }
            }
        }
    }

    private class ActiveTreeSpool(
        val baseStreamOffset: Long,
        initialWindowAnchor: Long,
        preseededSpool: WireSpool? = null,
    ) {
        private var spool: WireSpool? = preseededSpool
        private var windowAnchor: Long = initialWindowAnchor

        fun flushBeforeWindowRelease(
            seg: MemorySegment,
            currentWinPos: Long,
        ) {
            val len = currentWinPos - windowAnchor
            val target = spool ?: WireSpool(maxOf(128L, len * 2L)).also { spool = it }
            if (len > 0L) {
                target.appendSegment(seg, windowAnchor, len)
            }
            windowAnchor = 0L
        }

        fun extractAvailableRange(
            currentWindow: MemorySegment,
            relStart: Long,
            relEnd: Long,
        ): MemorySegment {
            val len = relEnd - relStart
            val sp = spool
            if (sp == null) {
                return currentWindow.asSlice(windowAnchor + relStart, len)
            }
            val spSize = sp.size
            if (relEnd <= spSize) {
                return sp.slicePrefix(relStart, len)
            }
            if (relStart >= spSize) {
                val winStart = windowAnchor + (relStart - spSize)
                return currentWindow.asSlice(winStart, len)
            }
            // Straddles spool and current window: copy just this key's range
            val out = WireSpool(len)
            val fromSpool = spSize - relStart
            out.appendSegment(sp.slicePrefix(relStart, fromSpool), 0L, fromSpool)
            val fromWin = len - fromSpool
            out.appendSegment(currentWindow, windowAnchor, fromWin)
            return out.toSegment()
        }

        fun finishSegment(
            currentWindow: MemorySegment,
            currentWinPos: Long,
            parser: CborParser,
        ): MemorySegment {
            val sp = spool
            if (sp == null) {
                val startInWin = windowAnchor
                val endInWin = currentWinPos
                val slice = currentWindow.asSlice(startInWin, endInWin - startInWin)
                parser.retainWindowRange(startInWin, endInWin)
                return slice
            }
            val tailLen = currentWinPos - windowAnchor
            if (tailLen > 0L) {
                sp.appendSegment(currentWindow, windowAnchor, tailLen)
            }
            parser.consumeWindowUpTo(currentWinPos)
            return sp.toSegment()
        }
    }

    private class DeferredTag(
        val ulongValue: ULong,
        val relStart: Long,
        val relEnd: Long,
    )

    private sealed class DeferredNode(
        val outerTag: CborTag?,
        val tags: ArrayList<DeferredTag>?,
        val bodyRelStart: Long,
        val bodyRelEnd: Long,
        val parsedDepth: Int,
    ) {
        fun firstRelStart(): Long =
            if (!tags.isNullOrEmpty()) tags[0].relStart else bodyRelStart

        class Scalar(
            val token: CborTokenType,
            val rawUArg: Long,
            val headerLen: Int,
            val fltVal: Double,
            val fltWidth: Int,
            outerTag: CborTag?,
            tags: ArrayList<DeferredTag>?,
            bodyRelStart: Long,
            bodyRelEnd: Long,
            parsedDepth: Int,
        ) : DeferredNode(outerTag, tags, bodyRelStart, bodyRelEnd, parsedDepth)

        class DefiniteString(
            val isText: Boolean,
            outerTag: CborTag?,
            tags: ArrayList<DeferredTag>?,
            bodyRelStart: Long,
            bodyRelEnd: Long,
            parsedDepth: Int,
        ) : DeferredNode(outerTag, tags, bodyRelStart, bodyRelEnd, parsedDepth)

        class Container(
            val major: Int,
            val indefinite: Boolean,
            val children: ArrayList<DeferredNode>?,
            val entryPairs: ArrayList<Pair<DeferredNode, DeferredNode>>?,
            val retainAllDuplicatePairs: Boolean,
            outerTag: CborTag?,
            tags: ArrayList<DeferredTag>?,
            bodyRelStart: Long,
            bodyRelEnd: Long,
            parsedDepth: Int,
        ) : DeferredNode(outerTag, tags, bodyRelStart, bodyRelEnd, parsedDepth)
    }

    private class PipeTreeFrame(
        val major: Int,
        val indefinite: Boolean,
        declaredRemaining: Long,
        val bodyRelStart: Long,
        val outerTag: CborTag?,
        val deferredTags: ArrayList<DeferredTag>?,
        val containerParsedDepth: Int,
        val parserFrameDepth: Int,
        maxPreallocBytes: Int,
    ) {
        private val cappedInitCap: Int =
            if (!indefinite && declaredRemaining > 0L) {
                minOf(declaredRemaining, maxOf(16, maxPreallocBytes / 32).toLong(), 64L).toInt()
            } else {
                0
            }

        val children: ArrayList<DeferredNode>? = if (major in 2..4) ArrayList(cappedInitCap) else null
        val entryPairs: ArrayList<Pair<DeferredNode, DeferredNode>>? = if (major == 5) ArrayList(cappedInitCap) else null
        val seenKeyIndices: HashMap<CborDataItem, Int>? = if (major == 5) HashMap(maxOf(4, cappedInitCap)) else null
        var sawDuplicateKeys: Boolean = false
        var pendingKeyNode: DeferredNode? = null
        var keyStartStreamOffset: Long = 0L
        var keyFirstByte: Int = 0

        fun finishNode(bodyRelEnd: Long): DeferredNode.Container =
            DeferredNode.Container(
                major = major,
                indefinite = indefinite,
                children = children,
                entryPairs = entryPairs,
                retainAllDuplicatePairs = sawDuplicateKeys,
                outerTag = outerTag,
                tags = deferredTags,
                bodyRelStart = bodyRelStart,
                bodyRelEnd = bodyRelEnd,
                parsedDepth = containerParsedDepth,
            )
    }

    private fun materializeDeferredRoot(
        root: DeferredNode,
        baseSeg: MemorySegment,
    ): CborDataItem = materializeDeferredWithOffset(root, baseSeg, 0L)

    private fun materializeDeferredWithOffset(
        root: DeferredNode,
        seg: MemorySegment,
        relDelta: Long,
    ): CborDataItem {
        fun buildTags(node: DeferredNode): CborTag? {
            var cur = node.outerTag
            val list = node.tags
            if (list != null) {
                for (i in 0 until list.size) {
                    val t = list[i]
                    val s = seg.asSlice(t.relStart + relDelta, t.relEnd - t.relStart)
                    cur = CborTag.trusted(t.ulongValue, cur, s)
                }
            }
            return cur
        }

        fun buildLeaf(node: DeferredNode): CborDataItem {
            val tagChain = buildTags(node)
            val bodySlice = seg.asSlice(node.bodyRelStart + relDelta, node.bodyRelEnd - node.bodyRelStart)
            val out: CborDataItem =
                when (node) {
                    is DeferredNode.Scalar ->
                        when (node.token) {
                            CborTokenType.UNSIGNED_INTEGER ->
                                CborInteger.trusted(node.rawUArg.toULong(), CborMajorType.POSITIVE_INTEGER, tagChain, bodySlice)
                            CborTokenType.NEGATIVE_INTEGER ->
                                CborInteger.trusted(node.rawUArg.toULong(), CborMajorType.NEGATIVE_INTEGER, tagChain, bodySlice)
                            CborTokenType.SIMPLE_VALUE -> {
                                val otherType =
                                    if (node.headerLen == 1) CborOtherType.SIMPLE_VALUE else CborOtherType.SIMPLE_VALUE_NEXT_BYTE
                                CborSimpleValue.trusted(node.rawUArg.toByte(), otherType, tagChain, bodySlice)
                            }
                            CborTokenType.FLOAT -> {
                                val otherType =
                                    when (node.fltWidth) {
                                        2 -> CborOtherType.IEEE_754_HALF_PRECISION_FLOAT
                                        4 -> CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT
                                        else -> CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT
                                    }
                                CborFloat.trusted(node.fltVal, otherType, tagChain, bodySlice)
                            }
                            else -> error("Unexpected scalar token ${node.token}")
                        }
                    is DeferredNode.DefiniteString ->
                        if (node.isText) {
                            CborTextString.trusted(tagChain, bodySlice)
                        } else {
                            CborByteString.trusted(tagChain, bodySlice)
                        }
                    is DeferredNode.Container -> error("Expected leaf node")
                }
            out.parsedDepth = node.parsedDepth
            return out
        }

        if (root !is DeferredNode.Container) {
            return buildLeaf(root)
        }

        class BuildStep(
            val node: DeferredNode.Container,
            var index: Int = 0,
            var inMapValue: Boolean = false,
            var builtKey: CborDataItem? = null,
            val byteChunks: ArrayList<CborByteString>? = if (node.major == 2) ArrayList(node.children!!.size) else null,
            val textChunks: ArrayList<CborTextString>? = if (node.major == 3) ArrayList(node.children!!.size) else null,
            val arrayItems: ArrayList<CborDataItem>? = if (node.major == 4) ArrayList(node.children!!.size) else null,
            val mapItems: LinkedHashMap<CborDataItem, CborDataItem>? =
                if (node.major == 5) LinkedHashMap(maxOf(4, node.entryPairs!!.size)) else null,
            val rawPairs: ArrayList<Pair<CborDataItem, CborDataItem>>? =
                if (node.major == 5 && node.retainAllDuplicatePairs) ArrayList(node.entryPairs!!.size) else null,
        )

        val work = ArrayList<BuildStep>(8)
        work.add(BuildStep(root))

        while (true) {
            val top = work[work.lastIndex]
            val container = top.node
            if (container.major in 2..4) {
                val kids = container.children!!
                if (top.index < kids.size) {
                    val childNode = kids[top.index++]
                    if (childNode is DeferredNode.Container) {
                        work.add(BuildStep(childNode))
                    } else {
                        val built = buildLeaf(childNode)
                        when (container.major) {
                            2 -> top.byteChunks!!.add(built as CborByteString)
                            3 -> top.textChunks!!.add(built as CborTextString)
                            else -> top.arrayItems!!.add(built)
                        }
                    }
                    continue
                }
            } else {
                val pairs = container.entryPairs!!
                if (top.index < pairs.size) {
                    val pair = pairs[top.index]
                    if (!top.inMapValue) {
                        top.inMapValue = true
                        val kNode = pair.first
                        if (kNode is DeferredNode.Container) {
                            work.add(BuildStep(kNode))
                        } else {
                            top.builtKey = buildLeaf(kNode)
                        }
                        continue
                    } else {
                        top.inMapValue = false
                        top.index++
                        val vNode = pair.second
                        if (vNode is DeferredNode.Container) {
                            work.add(BuildStep(vNode))
                        } else {
                            val kBuilt = top.builtKey!!
                            top.builtKey = null
                            val vBuilt = buildLeaf(vNode)
                            top.mapItems!![kBuilt] = vBuilt
                            top.rawPairs?.add(kBuilt to vBuilt)
                        }
                        continue
                    }
                }
            }

            // Finish `top`
            work.removeAt(work.lastIndex)
            val tagChain = buildTags(container)
            val bodySlice = seg.asSlice(container.bodyRelStart + relDelta, container.bodyRelEnd - container.bodyRelStart)
            val finishedItem: CborDataItem =
                when (container.major) {
                    2 -> CborByteString.trusted(tagChain, bodySlice, chunked = true, chunks = top.byteChunks!!)
                    3 -> CborTextString.trusted(tagChain, bodySlice, chunked = true, chunks = top.textChunks!!)
                    4 -> CborArray.trusted(top.arrayItems!!, tagChain, bodySlice, chunked = container.indefinite)
                    else ->
                        CborMap.trusted(
                            items = top.mapItems!!,
                            tag = tagChain,
                            cbor = bodySlice,
                            chunked = container.indefinite,
                            rawEntryPairs = top.rawPairs,
                        )
                }
            finishedItem.parsedDepth = container.parsedDepth
            if (work.isEmpty()) return finishedItem

            val parent = work[work.lastIndex]
            when (parent.node.major) {
                2 -> parent.byteChunks!!.add(finishedItem as CborByteString)
                3 -> parent.textChunks!!.add(finishedItem as CborTextString)
                4 -> parent.arrayItems!!.add(finishedItem)
                else -> {
                    if (parent.inMapValue) {
                        parent.builtKey = finishedItem
                    } else {
                        val kBuilt = parent.builtKey!!
                        parent.builtKey = null
                        parent.mapItems!![kBuilt] = finishedItem
                        parent.rawPairs?.add(kBuilt to finishedItem)
                    }
                }
            }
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
            if (activeSemanticHashers > 0) {
                notifySemanticStringPayload(window, startPos, chunk)
            }
            windowPos = endPos
            payloadBytesReadSoFar += chunk
            rem -= chunk
            remainingPayloadBytes = rem
        }
        completeDefiniteStringPayload()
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

    private fun readArgumentInSlice(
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
        val avail = (windowLen - windowPos).toInt().coerceAtLeast(0)
        windowPos = windowLen
        failIncompleteOrTruncated(tokenStartOffset, unreadCount = (1 + avail).toLong())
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
                if (activeSemanticHashers > 0) {
                    notifySemanticEndContainer()
                }
                onItemCompleted()
            } else {
                break
            }
        }
    }

    private fun effectiveMapKeyTracking(): MapKeyTracking {
        if (activeTreeBuildBaseDepth >= 0 && depth >= activeTreeBuildBaseDepth) {
            return MapKeyTracking.NONE
        }
        return if (config.duplicateMapKeyPolicy != DuplicateMapKeyPolicy.REJECT) {
            MapKeyTracking.NONE
        } else {
            config.mapKeyTracking
        }
    }

    private fun onItemStartingInParent(itemStartOffset: Long) {
        if (depth == 0) return
        val parent = framePool[depth - 1]
        if (parent.major == 5 && !parent.inValue && !parent.capturingKey) {
            parent.clearPendingKeyPreview()
            parent.keyStartOffset = itemStartOffset
            val needFullSpool = config.mapOrderValidation != null || parent.mapKeyTracking == MapKeyTracking.FULL
            val needBoundedSemantic = parent.mapKeyTracking == MapKeyTracking.BOUNDED
            if (needFullSpool || needBoundedSemantic) {
                parent.capturingKey = true
                parent.resetCurrentKeyCapture(
                    captureFullBytes = needFullSpool,
                    captureBoundedSemantic = needBoundedSemantic,
                )
                activeKeyCaptures++
                if (needBoundedSemantic) {
                    parent.capturingSemanticKey = true
                    activeSemanticHashers++
                }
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

    private fun notifySemanticTag(uTag: ULong) {
        for (i in 0 until depth) {
            val frame = framePool[i]
            if (frame.capturingSemanticKey) frame.semanticHasher.onTag(uTag)
        }
    }

    private fun notifySemanticScalar(
        typeCode: Int,
        uArg: ULong,
    ) {
        for (i in 0 until depth) {
            val frame = framePool[i]
            if (frame.capturingSemanticKey) frame.semanticHasher.onScalar(typeCode, uArg)
        }
    }

    private fun notifySemanticFloat(v: Double) {
        val canonicalBits = if (v == 0.0) 0uL else v.toRawBits().toULong()
        for (i in 0 until depth) {
            val frame = framePool[i]
            if (frame.capturingSemanticKey) frame.semanticHasher.onScalar(7, canonicalBits)
        }
    }

    private fun notifySemanticStartDefiniteString(major: Int) {
        for (i in 0 until depth) {
            val frame = framePool[i]
            if (frame.capturingSemanticKey) frame.semanticHasher.onStartDefiniteString(major)
        }
    }

    private fun notifySemanticStringPayload(
        seg: MemorySegment,
        offset: Long,
        length: Long,
    ) {
        for (i in 0 until depth) {
            val frame = framePool[i]
            if (frame.capturingSemanticKey) frame.semanticHasher.onStringPayload(seg, offset, length)
        }
    }

    private fun notifySemanticEndDefiniteString() {
        for (i in 0 until depth) {
            val frame = framePool[i]
            if (frame.capturingSemanticKey) frame.semanticHasher.onEndDefiniteString()
        }
    }

    private fun notifySemanticStartIndefiniteString(major: Int) {
        for (i in 0 until depth) {
            val frame = framePool[i]
            if (frame.capturingSemanticKey) frame.semanticHasher.onStartIndefiniteString(major)
        }
    }

    private fun notifySemanticEndIndefiniteString() {
        for (i in 0 until depth) {
            val frame = framePool[i]
            if (frame.capturingSemanticKey) frame.semanticHasher.onEndIndefiniteString()
        }
    }

    private fun notifySemanticStartArray() {
        for (i in 0 until depth) {
            val frame = framePool[i]
            if (frame.capturingSemanticKey) frame.semanticHasher.onStartArray()
        }
    }

    private fun notifySemanticStartMap() {
        for (i in 0 until depth) {
            val frame = framePool[i]
            if (frame.capturingSemanticKey) frame.semanticHasher.onStartMap()
        }
    }

    private fun notifySemanticEndContainer() {
        for (i in 0 until depth) {
            val frame = framePool[i]
            if (frame.capturingSemanticKey) frame.semanticHasher.onEndContainer()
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
                        if (parent.capturingSemanticKey) {
                            parent.capturingSemanticKey = false
                            activeSemanticHashers--
                        }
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
                                orderErrorKeyPreview = parent.previewCurrentKeySafe()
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
                    if (parent.mapKeyTracking != MapKeyTracking.NONE && !suppressValidationError) {
                        val keyEntry = parent.buildTrackedKeyEntryOrNull()
                        if (keyEntry != null && !parent.recordTrackedKey(keyEntry)) {
                            duplicateKeyPreview = parent.previewCurrentKeySafe()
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
            activeTreeSpool?.flushBeforeWindowRelease(window, windowPos)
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
                    val keyItem = frame.tryDecodePreviewItemSafe()
                    if (keyItem != null) {
                        val ident = (keyItem as? CborTextString)?.let(::simpleIdentifierOrNull)
                        if (ident != null) {
                            sb.append('.').append(ident)
                        } else {
                            sb.append('[').append(previewCborItem(keyItem, maxChars = 32)).append(']')
                        }
                    } else {
                        sb.append('[').append(frame.previewCurrentKeySafe()).append(']')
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

    private fun failIncompleteOrTruncated(
        streamFailOffset: Long,
        unreadCount: Long,
    ): Nothing {
        failIncompleteHook?.invoke()
        failTruncated(streamFailOffset, unreadCount)
    }

    private fun failTruncated(
        streamFailOffset: Long,
        unreadCount: Long,
    ): Nothing {
        val reportedUnread =
            if (activeTreeStartStreamOffset >= 0L) {
                maxOf(unreadCount, streamOffset - activeTreeStartStreamOffset)
            } else {
                unreadCount
            }
        val path = containerPath()
        throw CborException(
            message = "Truncated CBOR input at offset $streamFailOffset in $path (unread=$reportedUnread, capacity=$sourceCapacity)",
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
        if (remainingPayloadBytes > MAX_ARRAY_SIZE.toLong()) return null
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
    public suspend fun skipBytes(maxBytes: Long): Long {
        require(maxBytes >= 0L) { "maxBytes must be non-negative, got $maxBytes" }
        if (closed || maxBytes == 0L) return 0L
        syncWindowWithPipe()
        clearPendingTokenStateForRecovery()
        return skipRemainingStreamBytes(maxBytes)
    }

    /** Blocking convenience wrapper around [skipBytes] for synchronous Java/Kotlin callers. */
    public fun skipBytesBlocking(maxBytes: Long): Long {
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
    public fun reset() {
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
            windowBaseOffset = initialSlice?.baseOffset ?: 0L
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
            if (frame.capturingSemanticKey) {
                frame.capturingSemanticKey = false
                frame.semanticHasher.reset()
            }
        }
        activeKeyCaptures = 0
        activeSemanticHashers = 0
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
            framePool[i].capturingSemanticKey = false
            framePool[i].semanticHasher.reset()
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
        activeSemanticHashers = 0
        activeTreeSpool = null
        activeTreeBuildBaseDepth = -1
        activeTreeStartStreamOffset = -1L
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
            activeSemanticHashers = 0
            activeTreeSpool = null
            activeTreeBuildBaseDepth = -1
            activeTreeStartStreamOffset = -1L
            depth = 0
            if (closePipeOnClose) {
                pipeOrNull?.close()
            }
        }
    }

    /** Blocking convenience wrapper around [nextToken] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    public fun nextTokenBlocking(): CborTokenType? {
        if (closed) return null
        prepareNextTokenTransition()
        tryNextTokenFast()?.let { return it }
        if (isInMemorySlice) {
            return nextTokenSlowSlice()
        }
        return runBlocking { nextTokenSlow() }
    }

    /** Blocking convenience wrapper around [nextFieldName] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    public fun nextFieldNameBlocking(): String? {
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
    public fun readPayloadBytesBlocking(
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
            completeDefiniteStringPayload()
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
            if (activeSemanticHashers > 0) {
                notifySemanticStringPayload(window, startPos, avail.toLong())
            }
            windowPos = endPos
            payloadBytesReadSoFar += avail
            remainingPayloadBytes -= avail
            currentItemWindowStart = -1L
            if (remainingPayloadBytes == 0L) {
                completeDefiniteStringPayload()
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
            failIncompleteOrTruncated(currentOffset, unreadCount = unreadSoFar)
        }
        return runBlocking { readPayloadBytes(dst, offset, maxLength) }
    }

    /** Blocking convenience wrapper around [readBytes] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    public fun readBytesBlocking(): ByteArray {
        cachedBytes?.let { return it }
        return when (currentToken) {
            CborTokenType.BYTE_STRING -> {
                readBytesDefiniteInWindowOrNull()?.let { return it }
                val total = checkArrayStringCapacity(remainingPayloadBytes, "Byte string")
                val out = readDefinitePayloadIncrementalBlocking(total)
                completeDefiniteStringPayload()
                cachedBytes = out
                out
            }
            CborTokenType.START_INDEFINITE_BYTE_STRING -> {
                val savedTagCount = activeTagCount
                val savedInnermost = activeInnermostTag
                val spool = ByteSpool(64)
                while (true) {
                    val tok = nextTokenBlocking() ?: failIncompleteOrTruncated(streamOffset, 0L)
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
    public fun readTextBlocking(): String {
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
                val total = checkArrayStringCapacity(remainingPayloadBytes, "Text string")
                val out = readDefinitePayloadIncrementalBlocking(total)
                completeDefiniteStringPayload()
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
                    val tok = nextTokenBlocking() ?: failIncompleteOrTruncated(streamOffset, 0L)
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
    public fun skipChildrenBlocking() {
        var tok = currentToken ?: return
        if (tok == CborTokenType.TAG) {
            while (tok == CborTokenType.TAG) {
                tok = nextTokenBlocking() ?: failIncompleteOrTruncated(streamOffset, 0L)
            }
        }
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            if (!trySkipDefiniteStringInWindow()) {
                if (isInMemorySlice) {
                    failIncompleteOrTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
                }
                runBlocking { finishPendingStringPayload() }
            }
            return
        }
        if (!tok.isStructureStart) return
        val targetDepth = depth - 1
        while (depth > targetDepth) {
            val next = nextTokenBlocking()
            if (next == null) failIncompleteOrTruncated(streamOffset, 0L)
        }
    }

    /** Blocking convenience wrapper around [readDataItem] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    public fun readDataItemBlocking(): CborDataItem =
        if (isInMemorySlice) {
            readNextItemSlice(initialTag = null, allowRootEof = false)!!
        } else {
            runBlocking { readDataItem() }
        }

    /** Blocking convenience wrapper around [readDataItemOrNull] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    public fun readDataItemOrNullBlocking(): CborDataItem? =
        if (isInMemorySlice) {
            readNextItemSlice(initialTag = null, allowRootEof = true)
        } else {
            runBlocking { readDataItemOrNull() }
        }

    /** Blocking convenience wrapper around [readDataItemFull] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    public fun readDataItemFullBlocking(): CborDataItem =
        if (isInMemorySlice) {
            readRootFullSliceWithPendingTag(null)
        } else {
            runBlocking { readDataItemFull() }
        }

    /** Blocking convenience wrapper around [readCurrentDataItem] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    public fun readCurrentDataItemBlocking(): CborDataItem =
        if (isInMemorySlice) {
            readCurrentDataItemSlice()
        } else {
            runBlocking { readCurrentDataItem() }
        }

    private class ParserFrame(
        val owner: CborParser,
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

        var indefStringTotalBytes: Long = 0L
        var bignumTotalLen: Long = 0L
        var bignumSawFirstByte: Boolean = false
        var bignumLeadingZero: Boolean = false

        // Map key tracking & preview state (lazily allocated and pooled per nesting depth)
        var capturingKey: Boolean = false
        var capturingSemanticKey: Boolean = false
        var keyStartOffset: Long = 0L
        var keyFirstByte: Int = 0
        private var sawKeyFirstByte: Boolean = false
        private var captureFull: Boolean = false
        private var keySpool: ByteSpool? = null
        private var keyPreviewPrefix: ByteArray? = null
        private var keyPreviewPrefixLen: Int = 0
        private var keyTotalBytes: Long = 0L
        private var cachedKeyItem: CborDataItem? = null
        private var finalizedSemanticDigest: SemanticKeyDigest? = null
        private var semanticHasherField: SemanticKeyHasher? = null
        val semanticHasher: SemanticKeyHasher
            get() = semanticHasherField ?: SemanticKeyHasher().also { semanticHasherField = it }

        // Zero-copy window key coordinates when MapKeyTracking.NONE and mapOrderValidation == null
        private var lazyKeySeg: MemorySegment? = null
        private var lazyKeyStart: Long = -1L
        private var lazyKeyEnd: Long = -1L

        var hasPrevKey: Boolean = false
        var prevKeyBytes: ByteArray? = null

        private var fullSeenKeys: HashSet<Any>? = null
        private var boundedSeenKeys: BoundedLruKeyMap? = null

        fun disableDuplicateKeyTrackingForTreeBuild() {
            mapKeyTracking = MapKeyTracking.NONE
        }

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
            this.indefStringTotalBytes = 0L
            this.bignumTotalLen = 0L
            this.bignumSawFirstByte = false
            this.bignumLeadingZero = false
            this.capturingKey = false
            this.capturingSemanticKey = false
            this.keyStartOffset = 0L
            this.keyFirstByte = 0
            this.sawKeyFirstByte = false
            this.keyPreviewPrefixLen = 0
            this.keyTotalBytes = 0L
            this.cachedKeyItem = null
            this.finalizedSemanticDigest = null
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
            captureBoundedSemantic: Boolean,
        ) {
            sawKeyFirstByte = false
            keyFirstByte = 0
            captureFull = captureFullBytes
            keySpool?.reset()
            keyPreviewPrefixLen = 0
            keyTotalBytes = 0L
            cachedKeyItem = null
            finalizedSemanticDigest = null
            lazyKeySeg = null
            lazyKeyStart = -1L
            lazyKeyEnd = -1L
            if (captureBoundedSemantic) {
                semanticHasher.reset()
            }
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
            }
        }

        fun finalizeKeyCapture() {
            if (mapKeyTracking == MapKeyTracking.BOUNDED) {
                finalizedSemanticDigest = semanticHasher.finishRootDigest()
            }
        }

        fun currentKeyFullBytes(): ByteArray = keySpool?.toByteArray() ?: EMPTY_BYTES

        fun tryDecodePreviewItem(): CborDataItem? {
            cachedKeyItem?.let { return it }
            val keyDepth = owner.initialDepth + context.nestingDepth
            val lSeg = lazyKeySeg
            if (lSeg != null && lazyKeyStart >= 0L && lazyKeyEnd > lazyKeyStart) {
                val len = lazyKeyEnd - lazyKeyStart
                if (len <= MAX_PREVIEW_CAPTURE_BYTES.toLong()) {
                    val bytes = ByteArray(len.toInt())
                    MemorySegment.copy(lSeg, ValueLayout.JAVA_BYTE, lazyKeyStart, bytes, 0, len.toInt())
                    val item = CborSliceParsers.decodePreviewKey(bytes, owner.config, initialDepth = keyDepth)
                    cachedKeyItem = item
                    return item
                }
            }
            val spool = keySpool
            if (spool != null && spool.size > 0) {
                val bytes = spool.toByteArray()
                val item = CborSliceParsers.decodePreviewKey(bytes, owner.config, initialDepth = keyDepth)
                cachedKeyItem = item
                return item
            }
            val prefix = keyPreviewPrefix
            if (prefix != null && keyTotalBytes > 0L && keyTotalBytes == keyPreviewPrefixLen.toLong()) {
                val bytes = prefix.copyOf(keyPreviewPrefixLen)
                val item = CborSliceParsers.decodePreviewKey(bytes, owner.config, initialDepth = keyDepth)
                cachedKeyItem = item
                return item
            }
            return null
        }

        fun tryDecodePreviewItemSafe(): CborDataItem? =
            try {
                tryDecodePreviewItem()
            } catch (_: CborException) {
                null
            }

        fun previewCurrentKeySafe(): String {
            tryDecodePreviewItemSafe()?.let { return previewCborItem(it) }
            return "key@$keyStartOffset(${keyTotalBytes}B)"
        }

        fun buildTrackedKeyEntryOrNull(): Any? {
            if (mapKeyTracking == MapKeyTracking.BOUNDED) {
                return finalizedSemanticDigest
            }
            return tryDecodePreviewItemSafe()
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
            finalizedSemanticDigest = null
            keyPreviewPrefixLen = 0
            keyTotalBytes = 0L
            keySpool?.reset()
            lazyKeySeg = null
            lazyKeyStart = -1L
            lazyKeyEnd = -1L
        }
    }

    /**
     * Streaming canonical semantic hasher for [MapKeyTracking.BOUNDED].
     *
     * Computes wire-independent 256-bit semantic digests in `O(depth)` memory without buffering
     * oversized keys, ensuring semantically equal keys collide even when encoded with different
     * integer widths, string chunking, or map entry order.
     */
    private class SemanticKeyHasher {
        private var pendingTags = LongArray(4)
        private var pendingTagCount = 0
        private val stack = ArrayList<HashFrame>(4)
        private val mdPool = ArrayList<MessageDigest>(4)
        private val scratch = ByteArray(256)
        private var rootDigest: ByteArray? = null

        fun reset() {
            pendingTagCount = 0
            for (i in stack.lastIndex downTo 0) {
                releaseDigest(stack[i].md)
            }
            stack.clear()
            rootDigest = null
        }

        fun onTag(uTag: ULong) {
            if (pendingTagCount == pendingTags.size) {
                pendingTags = pendingTags.copyOf(pendingTags.size * 2)
            }
            pendingTags[pendingTagCount++] = uTag.toLong()
        }

        fun onScalar(
            typeCode: Int,
            uArg: ULong,
        ) {
            val md = acquireDigest()
            feedTags(md, takePendingTags())
            md.update(typeCode.toByte())
            putLongBE(md, uArg.toLong())
            val d = md.digest()
            releaseDigest(md)
            completeItemDigest(d)
        }

        fun onStartDefiniteString(major: Int) {
            val top = stack.lastOrNull()
            if (top != null && top.kind == KIND_INDEF_STRING) {
                top.inChunk = true
                return
            }
            stack.add(
                HashFrame(
                    kind = KIND_DEF_STRING,
                    major = major,
                    tags = takePendingTags(),
                    md = acquireDigest(),
                ),
            )
        }

        fun onStringPayload(
            seg: MemorySegment,
            offset: Long,
            length: Long,
        ) {
            if (length <= 0L) return
            val top = stack.lastOrNull() ?: return
            val md = top.md ?: return
            var rem = length
            var pos = offset
            while (rem > 0L) {
                val chunk = minOf(rem, scratch.size.toLong()).toInt()
                MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, pos, scratch, 0, chunk)
                md.update(scratch, 0, chunk)
                pos += chunk
                rem -= chunk
            }
            top.totalLen += length
        }

        fun onEndDefiniteString() {
            val top = stack.lastOrNull() ?: return
            if (top.kind == KIND_INDEF_STRING && top.inChunk) {
                top.inChunk = false
                return
            }
            stack.removeAt(stack.lastIndex)
            val payloadHash = top.md!!.digest()
            val outer = top.md
            outer.reset()
            feedTags(outer, top.tags)
            outer.update(top.major.toByte())
            putLongBE(outer, top.totalLen)
            outer.update(payloadHash)
            val d = outer.digest()
            releaseDigest(outer)
            completeItemDigest(d)
        }

        fun onStartIndefiniteString(major: Int) {
            stack.add(
                HashFrame(
                    kind = KIND_INDEF_STRING,
                    major = major,
                    tags = takePendingTags(),
                    md = acquireDigest(),
                ),
            )
        }

        fun onEndIndefiniteString() {
            val top = stack.removeAt(stack.lastIndex)
            val payloadHash = top.md!!.digest()
            val outer = top.md
            outer.reset()
            feedTags(outer, top.tags)
            outer.update(top.major.toByte())
            putLongBE(outer, top.totalLen)
            outer.update(payloadHash)
            val d = outer.digest()
            releaseDigest(outer)
            completeItemDigest(d)
        }

        fun onStartArray() {
            stack.add(
                HashFrame(
                    kind = KIND_ARRAY,
                    major = 4,
                    tags = takePendingTags(),
                    md = acquireDigest(),
                ),
            )
        }

        fun onStartMap() {
            stack.add(
                HashFrame(
                    kind = KIND_MAP,
                    major = 5,
                    tags = takePendingTags(),
                    md = acquireDigest(),
                ),
            )
        }

        fun onEndContainer() {
            val top = stack.removeAt(stack.lastIndex)
            val md = top.md!!
            val d: ByteArray =
                if (top.kind == KIND_ARRAY) {
                    val elemsHash = md.digest()
                    md.reset()
                    feedTags(md, top.tags)
                    md.update(4.toByte())
                    putLongBE(md, top.count)
                    md.update(elemsHash)
                    md.digest()
                } else {
                    md.reset()
                    feedTags(md, top.tags)
                    md.update(5.toByte())
                    putLongBE(md, top.count)
                    putLongBE(md, top.mapAcc0)
                    putLongBE(md, top.mapAcc1)
                    putLongBE(md, top.mapAcc2)
                    putLongBE(md, top.mapAcc3)
                    md.digest()
                }
            releaseDigest(md)
            completeItemDigest(d)
        }

        fun finishRootDigest(): SemanticKeyDigest {
            val d = rootDigest ?: error("Incomplete semantic key digest")
            rootDigest = null
            return SemanticKeyDigest(d)
        }

        private fun completeItemDigest(d: ByteArray) {
            val parent = stack.lastOrNull()
            if (parent == null) {
                rootDigest = d
                return
            }
            if (parent.kind == KIND_ARRAY) {
                parent.md!!.update(d)
                parent.count++
            } else if (parent.kind == KIND_MAP) {
                val k = parent.pendingMapKeyDigest
                if (k == null) {
                    parent.pendingMapKeyDigest = d
                } else {
                    parent.pendingMapKeyDigest = null
                    val md = parent.md!!
                    md.reset()
                    md.update(5.toByte())
                    md.update(k)
                    md.update(d)
                    val entryHash = md.digest()
                    parent.mapAcc0 += readLongBE(entryHash, 0)
                    parent.mapAcc1 += readLongBE(entryHash, 8)
                    parent.mapAcc2 += readLongBE(entryHash, 16)
                    parent.mapAcc3 += readLongBE(entryHash, 24)
                    parent.count++
                }
            }
        }

        private fun takePendingTags(): LongArray? {
            if (pendingTagCount == 0) return null
            val out = pendingTags.copyOf(pendingTagCount)
            pendingTagCount = 0
            return out
        }

        private fun feedTags(
            md: MessageDigest,
            tags: LongArray?,
        ) {
            if (tags == null || tags.isEmpty()) {
                putIntBE(md, 0)
                return
            }
            putIntBE(md, tags.size)
            for (t in tags) {
                putLongBE(md, t)
            }
        }

        private fun putIntBE(
            md: MessageDigest,
            v: Int,
        ) {
            scratch[0] = (v ushr 24).toByte()
            scratch[1] = (v ushr 16).toByte()
            scratch[2] = (v ushr 8).toByte()
            scratch[3] = v.toByte()
            md.update(scratch, 0, 4)
        }

        private fun putLongBE(
            md: MessageDigest,
            v: Long,
        ) {
            scratch[0] = (v ushr 56).toByte()
            scratch[1] = (v ushr 48).toByte()
            scratch[2] = (v ushr 40).toByte()
            scratch[3] = (v ushr 32).toByte()
            scratch[4] = (v ushr 24).toByte()
            scratch[5] = (v ushr 16).toByte()
            scratch[6] = (v ushr 8).toByte()
            scratch[7] = v.toByte()
            md.update(scratch, 0, 8)
        }

        private fun readLongBE(
            b: ByteArray,
            off: Int,
        ): Long =
            ((b[off].toLong() and 0xffL) shl 56) or
                ((b[off + 1].toLong() and 0xffL) shl 48) or
                ((b[off + 2].toLong() and 0xffL) shl 40) or
                ((b[off + 3].toLong() and 0xffL) shl 32) or
                ((b[off + 4].toLong() and 0xffL) shl 24) or
                ((b[off + 5].toLong() and 0xffL) shl 16) or
                ((b[off + 6].toLong() and 0xffL) shl 8) or
                (b[off + 7].toLong() and 0xffL)

        private fun acquireDigest(): MessageDigest =
            if (mdPool.isNotEmpty()) {
                mdPool.removeAt(mdPool.lastIndex).apply { reset() }
            } else {
                MessageDigest.getInstance("SHA-256")
            }

        private fun releaseDigest(md: MessageDigest?) {
            if (md != null && mdPool.size < 8) {
                md.reset()
                mdPool.add(md)
            }
        }

        private class HashFrame(
            val kind: Int,
            val major: Int,
            val tags: LongArray?,
            val md: MessageDigest?,
        ) {
            var inChunk: Boolean = false
            var totalLen: Long = 0L
            var count: Long = 0L
            var pendingMapKeyDigest: ByteArray? = null
            var mapAcc0: Long = 0L
            var mapAcc1: Long = 0L
            var mapAcc2: Long = 0L
            var mapAcc3: Long = 0L
        }

        companion object {
            private const val KIND_DEF_STRING = 1
            private const val KIND_INDEF_STRING = 2
            private const val KIND_ARRAY = 3
            private const val KIND_MAP = 4
        }
    }

    private class SemanticKeyDigest(
        private val sha256: ByteArray,
    ) {
        private val cachedHash: Int =
            ((sha256[0].toInt() and 0xff) shl 24) or
                ((sha256[1].toInt() and 0xff) shl 16) or
                ((sha256[2].toInt() and 0xff) shl 8) or
                (sha256[3].toInt() and 0xff)

        override fun equals(other: Any?): Boolean =
            other is SemanticKeyDigest && sha256.contentEquals(other.sha256)

        override fun hashCode(): Int = cachedHash
    }

    private class BoundedLruKeyMap(
        val maxKeys: Int,
    ) : LinkedHashMap<Any, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, Boolean>?): Boolean = size > maxKeys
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

        fun slicePrefix(
            offset: Long,
            length: Long,
        ): MemorySegment {
            val hb = heapBuf
            return if (hb != null) {
                MemorySegment.ofArray(hb).asSlice(offset, length)
            } else {
                nativeSeg!!.asSlice(offset, length)
            }
        }

        fun toSegment(): MemorySegment = slicePrefix(0L, size)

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

    public companion object {
        private val EMPTY_BYTES = ByteArray(0)
        private val EMPTY_SEGMENT: MemorySegment = MemorySegment.ofArray(EMPTY_BYTES)
        private const val MAX_PREVIEW_CAPTURE_BYTES: Int = 256
        private const val MAX_ARRAY_SIZE: Int = Int.MAX_VALUE - 8

        @JvmSynthetic
        internal fun fromSliceSpec(
            spec: SliceParserSpec,
            config: CborDecoderConfig,
        ): CborParser =
            CborParser(
                pipeOrNull = null,
                config = config,
                closePipeOnClose = false,
                initialSlice = spec,
            )

        /**
         * Creates a zero-copy [CborParser] reading directly from [bytes] without allocating
         * a [CborBytePipe] or entering `runBlocking`.
         */
        @JvmStatic
        @JvmOverloads
        public fun fromBytes(
            bytes: ByteArray,
            config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ): CborParser = fromBytes(bytes, 0, bytes.size, config)

        /**
         * Creates a zero-copy [CborParser] reading directly from `bytes[offset .. offset + length)`
         * without copying the slice or allocating a [CborBytePipe].
         */
        @JvmStatic
        @JvmOverloads
        public fun fromBytes(
            bytes: ByteArray,
            offset: Int,
            length: Int,
            config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ): CborParser {
            require(offset >= 0 && length >= 0 && offset <= bytes.size - length) {
                "Slice (offset=$offset, length=$length) out of bounds for array of size ${bytes.size}"
            }
            val slice = MemorySegment.ofArray(bytes).asSlice(offset.toLong(), length.toLong())
            return fromSliceSpec(SliceParserSpec(segment = slice), config)
        }

        /**
         * Creates a zero-copy [CborParser] over [buffer]'s remaining bytes (`position .. limit`),
         * advancing `buffer.position` to `limit` without allocating a [CborBytePipe].
         */
        @JvmStatic
        @JvmOverloads
        public fun fromBuffer(
            buffer: LongByteBuffer,
            config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ): CborParser {
            val slice = buffer.asSlice()
            buffer.position(buffer.limit())
            return fromSliceSpec(SliceParserSpec(segment = slice), config)
        }

        /**
         * Creates a [CborParser] over [buffer]'s remaining bytes (`position .. limit`),
         * advancing `buffer.position` to `limit` without allocating a [CborBytePipe].
         */
        @JvmStatic
        @JvmOverloads
        public fun fromBuffer(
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
                return fromSliceSpec(SliceParserSpec(segment = slice), config)
            }
            val copy = ByteArray(buffer.remaining())
            buffer.get(copy)
            return fromBytes(copy, 0, copy.size, config)
        }
    }
}

internal object CborSliceParsers {
    private val SLICE_VALIDATION_CONFIG =
        CborDecoderConfig(
            duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
            mapKeyTracking = MapKeyTracking.NONE,
            streamConstraints = CborStreamConstraints.UNBOUNDED,
        )

    @JvmSynthetic
    fun decodeFirst(
        segment: MemorySegment,
        baseOffset: Long,
        config: CborDecoderConfig,
        initialDepth: Int = 0,
    ): CborDecodeResult {
        val parser =
            CborParser.fromSliceSpec(
                SliceParserSpec(segment = segment, baseOffset = baseOffset, initialDepth = initialDepth),
                config = config,
            )
        val item = parser.readNextItemSlice(initialTag = null, allowRootEof = false)!!
        return CborDecodeResult(item = item, bytesConsumed = parser.streamOffset - baseOffset)
    }

    @JvmSynthetic
    fun decodeFullBuffer(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
        initialDepth: Int = 0,
    ): CborDataItem {
        val seg = copyBufferToIndependentSegment(buffer)
        val parser =
            CborParser.fromSliceSpec(
                SliceParserSpec(segment = seg, baseOffset = 0L, initialDepth = initialDepth),
                config = config,
            )
        return parser.readRootFullSliceWithPendingTag(null)
    }

    @JvmSynthetic
    fun decodeSequenceSegment(
        segment: MemorySegment,
        config: CborDecoderConfig,
        initialDepth: Int = 0,
    ): List<CborDataItem> {
        if (segment.byteSize() == 0L) return emptyList()
        val parser =
            CborParser.fromSliceSpec(
                SliceParserSpec(segment = segment, baseOffset = 0L, initialDepth = initialDepth),
                config = config,
            )
        val out = ArrayList<CborDataItem>()
        while (true) {
            val item = parser.readNextItemSlice(initialTag = null, allowRootEof = true) ?: break
            out.add(item)
        }
        return out
    }

    @JvmSynthetic
    fun decodeSequenceBuffer(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
        initialDepth: Int = 0,
    ): List<CborDataItem> {
        if (!buffer.hasRemaining()) return emptyList()
        val seg = copyBufferToIndependentSegment(buffer)
        return decodeSequenceSegment(seg, config, initialDepth = initialDepth)
    }

    @JvmSynthetic
    fun tryReadOrThrowIncomplete(
        segment: MemorySegment,
        baseOffset: Long,
        config: CborDecoderConfig,
        pendingTag: CborTag?,
        onIncomplete: () -> Nothing,
    ): CborDecodeResult {
        val parser =
            CborParser.fromSliceSpec(
                SliceParserSpec(
                    segment = segment,
                    baseOffset = baseOffset,
                    initialDepth = 0,
                    failIncompleteHook = onIncomplete,
                ),
                config = config,
            )
        val item = parser.readNextItemSlice(initialTag = pendingTag, allowRootEof = false)!!
        return CborDecodeResult(item = item, bytesConsumed = parser.streamOffset - baseOffset)
    }

    @JvmSynthetic
    fun decodePreviewKey(
        bytes: ByteArray,
        baseConfig: CborDecoderConfig,
        initialDepth: Int,
    ): CborDataItem {
        val previewConfig =
            if (baseConfig.streamConstraints.maxDocumentBytes == Long.MAX_VALUE) {
                baseConfig
            } else {
                baseConfig.copy(
                    streamConstraints = baseConfig.streamConstraints.copy(maxDocumentBytes = Long.MAX_VALUE),
                )
            }
        val parser =
            CborParser.fromSliceSpec(
                SliceParserSpec(
                    segment = MemorySegment.ofArray(bytes),
                    baseOffset = 0L,
                    initialDepth = initialDepth,
                ),
                config = previewConfig,
            )
        return parser.readRootFullSliceWithPendingTag(null)
    }

    @JvmSynthetic
    fun validateCompleteSlice(
        cbor: MemorySegment,
        unsignedInitial: Int,
        typeName: String,
    ) {
        val parser =
            CborParser.fromSliceSpec(
                SliceParserSpec(segment = cbor, baseOffset = 0L, initialDepth = 0),
                config = SLICE_VALIDATION_CONFIG,
            )
        try {
            val tok = parser.nextTokenBlocking()
            if (tok == null) {
                throw CborException(
                    "Truncated $typeName slice (${formatHexByte(unsignedInitial)})",
                    offset = 0L,
                    offendingByte = unsignedInitial,
                    containerPath = "$",
                )
            }
            parser.skipChildrenBlocking()
        } catch (e: CborException) {
            val msg = e.message ?: ""
            if (msg.contains(typeName)) throw e
            throw CborException(
                message = "Invalid $typeName slice: $msg",
                cause = e,
                offset = e.offset,
                offendingByte = e.offendingByte,
                containerPath = e.containerPath,
            )
        }
        val consumed = parser.streamOffset
        val total = cbor.byteSize()
        if (consumed < total) {
            val trailing = cbor.get(ValueLayout.JAVA_BYTE, consumed).toInt() and 0xff
            throw CborException(
                "Invalid $typeName slice length: unexpected trailing byte at offset $consumed (${formatHexByte(trailing)})",
                offset = consumed,
                offendingByte = trailing,
                containerPath = "$",
            )
        }
    }

    private fun copyBufferToIndependentSegment(buffer: LongByteBuffer): MemorySegment {
        val slice = buffer.asSlice()
        val len = slice.byteSize()
        val copy =
            if (len <= (Int.MAX_VALUE - 8).toLong()) {
                val arr = ByteArray(len.toInt())
                MemorySegment.copy(slice, ValueLayout.JAVA_BYTE, 0L, arr, 0, len.toInt())
                MemorySegment.ofArray(arr)
            } else {
                val native = Arena.ofAuto().allocate(len)
                MemorySegment.copy(slice, 0L, native, 0L, len)
                native
            }
        buffer.position(buffer.limit())
        return copy
    }
}
