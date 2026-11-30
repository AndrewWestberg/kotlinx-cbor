package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.ktx.readInt
import kotlinx.cbor.ktx.readLong
import kotlinx.cbor.ktx.readShort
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
import java.nio.ByteOrder
import java.util.Arrays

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
    initialConfig: CborDecoderConfig,
    private val closePipeOnClose: Boolean,
    initialSlice: SliceParserSpec?,
) : Closeable {
    public var config: CborDecoderConfig = initialConfig
        private set

    @JvmOverloads
    public constructor(
        pipe: CborBytePipe,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        closePipeOnClose: Boolean = false,
    ) : this(
        pipeOrNull = pipe,
        initialConfig = config,
        closePipeOnClose = closePipeOnClose,
        initialSlice = null,
    )

    private var initialSliceSegment: MemorySegment = initialSlice?.segment ?: EMPTY_SEGMENT
    private var initialSliceBaseOffset: Long = initialSlice?.baseOffset ?: 0L
    private var initialSliceCapacity: Long = initialSliceSegment.byteSize()
    private var initialDepth: Int = initialSlice?.initialDepth ?: 0
    private var documentStartOffset: Long = pipeOrNull?.totalBytesRead ?: initialSliceBaseOffset
    private var lastObservedClearedBytes: Long = pipeOrNull?.clearedBytesTotal ?: 0L
    private var lastObservedClearEpoch: Long = pipeOrNull?.clearEpoch ?: 0L
    private val failIncompleteHook: (() -> Nothing)? = initialSlice?.failIncompleteHook
    private var effectiveMaxDepth: Long = minOf(config.maxNestingDepth, config.streamConstraints.maxNestingDepth).toLong()

    private var window: MemorySegment = initialSliceSegment
    private var windowPos: Long = 0L
    private var windowLen: Long = initialSliceCapacity
    private var windowCommittedPos: Long = 0L
    private var windowBaseOffset: Long = pipeOrNull?.totalBytesRead ?: initialSliceBaseOffset
    private var windowReadEpoch: Long = pipeOrNull?.readEpoch ?: 0L
    private val windowMeta = LongArray(2)
    private var closed: Boolean = false

    private val rootContext = CborReadContext.create(owner = this, parent = null, nestingDepth = 0)
    private val framePool = ArrayList<ParserFrame>(8)
    private var depth: Int = 0
    private var enclosingTagDepth: Int = 0
    private var syntheticPendingTagDepth: Int = 0
    private var maxMapFrameDepth: Int = 0

    // Pending tag chain state for the item currently being parsed + retained active tag chain on its value token
    private var pendingTagDepth: Int = 0
    private var innermostPendingTag: ULong = 0uL
    private var activeTagCount: Int = 0
    private var activeInnermostTag: ULong = 0uL
    private var pendingTagValues = LongArray(8)
    private val pendingTagRawSpool = ByteSpool(32)

    // Decoded payload caches for idempotent readText() / readBytes() / readCurrentDataItem() within a single token
    private var cachedText: String? = null
    private var cachedBytes: ByteArray? = null
    private var cachedMaterializedString: CborDataItem? = null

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
    private var pendingStringSuppressValidation: Boolean = false

    // Stateful UTF-8 decoder across pipe chunks within a single definite text string
    private var utf8Needed: Int = 0
    private var utf8LeadByte: Int = 0
    private var utf8LeadOffset: Long = 0L
    private var utf8CheckSecond: Boolean = false

    // Active map-key capture counts, untagged string key frame, and canonical semantic key hasher state
    private var activeKeyCaptures: Int = 0
    private var activeFrameKeyCaptures: Int = 0
    private var activeComplexSpoolCaptures: Int = 0
    private var activeFullMapFrames: Int = 0
    private var sharedComplexKeySpool: ByteSpool? = null
    private var activeSemanticHashers: Int = 0
    private val parserSemanticHasher = SemanticKeyHasher()
    private var activeStringKeyFrame: ParserFrame? = null
    private var lazyWindowFrames: Array<ParserFrame?> = arrayOfNulls(8)
    private var lazyWindowFrameCount: Int = 0
    private var currentTokenCompletedItem: Boolean = false

    // Lazily cached preview config and slice parser for composite/tagged map keys
    private var cachedPreviewConfig: CborDecoderConfig? = null
    private var cachedPreviewParser: CborParser? = null
    private var cachedOrderKeyParser: CborParser? = null

    // Active iterative tree materialization state (for paged wire slabs & suppression of redundant key tracking)
    private val pipeSlabPager: WireSlabPager? = if (pipeOrNull != null) WireSlabPager() else null
    private var activeTreeBuildBaseDepth: Int = -1
    private var activeTreeStartStreamOffset: Long = -1L
    private var activeTreePager: WireSlabPager? = null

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
            if (rawArgument <= Long.MAX_VALUE.toULong()) {
                val rawLong = rawArgument.toLong()
                return BigInteger.valueOf(if (tok == CborTokenType.NEGATIVE_INTEGER) rawLong.inv() else rawLong)
            }
            val unsigned = BigInteger.valueOf(rawArgument.toLong() and Long.MAX_VALUE).setBit(63)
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
    internal fun enclosingTagDepthUpTo(frameCount: Int): Int {
        val limit = frameCount.coerceIn(0, depth)
        var sum = 0
        for (i in 0 until limit) {
            sum += framePool[i].tagCount
        }
        return sum
    }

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
        cachedMaterializedString = null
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
        val suppressValidation = pendingStringSuppressValidation
        pendingStringSuppressValidation = false
        pendingStringCompletion = false
        if (utf8Error != null) {
            currentItemWindowStart = -1L
            consumeWindowUpTo(windowPos)
            onItemCompleted(suppressValidationError = true)
            throw utf8Error
        }
        if (suppressValidation) {
            onItemCompleted(suppressValidationError = true)
            return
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
                enclosingTagDepth -= top.tagCount
                onFramePopped(top)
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
                        config.requirePreferredSerialization &&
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
            if (initial != 0xff) {
                onItemStartingInParent(tokenStartOffset, initial)
            }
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
                syntheticPendingTagDepth = 0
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
                enclosingTagDepth -= top.tagCount
                onFramePopped(top)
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
            if (initial != 0xff) {
                onItemStartingInParent(tokenStartOffset, initial)
            }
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
                    config.requirePreferredSerialization &&
                    (innerTag == 2uL || innerTag == 3uL)
                ) {
                    if (!tryEnsureWindowReadable()) {
                        failIncompleteOrTruncated(tokenStartOffset, unreadCount = currentHeaderLen.toLong())
                    }
                    val firstPayloadByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
                    if (firstPayloadByte == 0) {
                        pendingTagDepth = 0
                        syntheticPendingTagDepth = 0
                        innermostPendingTag = 0uL
                        armPendingStringPayload(arg, isText = false, suppressValidation = true)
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
                syntheticPendingTagDepth = 0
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
                enclosingTagDepth -= top.tagCount
                onFramePopped(top)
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
            if (initialPeek != 0xff) {
                onItemStartingInParent(tokenStartOffset, initialPeek)
            }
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
                    config.requirePreferredSerialization &&
                    (innerTag == 2uL || innerTag == 3uL)
                ) {
                    val firstPayloadByte = peekNextByteOrFailTruncated(tokenStartOffset)
                    if (firstPayloadByte == 0) {
                        pendingTagDepth = 0
                        syntheticPendingTagDepth = 0
                        innermostPendingTag = 0uL
                        armPendingStringPayload(arg, isText = false, suppressValidation = true)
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
                syntheticPendingTagDepth = 0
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
        enclosingTagDepth -= parent.tagCount
        onFramePopped(parent)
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
            if (pendingTagDepth > 0 &&
                (config.validateBignumTags || config.requirePreferredSerialization) &&
                (innermostPendingTag == 2uL || innermostPendingTag == 3uL)
            ) {
                fail("Bignum tag $innermostPendingTag requires a byte string, got major type 6", tokenStartOffset, initial)
            }
            val nextTagDepth =
                initialDepth.toLong() +
                    depth.toLong() +
                    enclosingTagDepth.toLong() +
                    pendingTagDepth.toLong() +
                    syntheticPendingTagDepth.toLong() +
                    1L
            if (nextTagDepth > effectiveMaxDepth) {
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

        val itemTagCount = pendingTagDepth + syntheticPendingTagDepth
        val hadTags = pendingTagDepth > 0
        val innerTag = innermostPendingTag
        pendingTagDepth = 0
        syntheticPendingTagDepth = 0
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
                if (!hadTags && parent != null && parent.major == 5 && !parent.inValue) {
                    if (uArg <= Long.MAX_VALUE.toULong()) {
                        parent.context.hasFieldId = true
                        parent.context.fieldIdValue = uArg.toLong()
                    }
                    parent.setScalarKey(KEY_UINT, uArg.toLong(), uArg.toLong())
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
                if (!hadTags && parent != null && parent.major == 5 && !parent.inValue) {
                    if (uArg <= Long.MAX_VALUE.toULong()) {
                        parent.context.hasFieldId = true
                        parent.context.fieldIdValue = uArg.toLong().inv()
                    }
                    parent.setScalarKey(KEY_NINT, uArg.toLong(), uArg.toLong())
                }
                if (activeSemanticHashers > 0) {
                    notifySemanticScalar(1, uArg)
                }
                onItemCompleted()
                return CborTokenType.NEGATIVE_INTEGER
            }
            2, 3 -> {
                if (info == 31) {
                    if (initialDepth.toLong() + depth.toLong() + enclosingTagDepth.toLong() + itemTagCount.toLong() + 1L > effectiveMaxDepth) {
                        fail(
                            "CBOR container nesting depth exceeds maxNestingDepth ($effectiveMaxDepth)",
                            tokenStartOffset,
                            initial,
                        )
                    }
                    if (major == 2 &&
                        hadTags &&
                        config.requirePreferredSerialization &&
                        (innerTag == 2uL || innerTag == 3uL)
                    ) {
                        fail("Non-preferred indefinite-length byte string in bignum tag $innerTag", tokenStartOffset, initial)
                    }
                    val bignumTag = 0uL
                    val semMark = parserSemanticHasher.currentStackDepth()
                    if (activeSemanticHashers > 0) {
                        notifySemanticStartIndefiniteString(major)
                    }
                    pushFrame(
                        major = major,
                        startOffset = tokenStartOffset,
                        indefinite = true,
                        remaining = -1L,
                        bignumTag = bignumTag,
                        tagCount = itemTagCount,
                        mapKeyTracking = MapKeyTracking.NONE,
                        semanticStackMark = semMark,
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
                        config.requirePreferredSerialization &&
                        (innerTag == 2uL || innerTag == 3uL)
                    ) {
                        if (inWindowBignumPeek && arg > 0L) {
                            val firstPayloadByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
                            if (firstPayloadByte == 0) {
                                armPendingStringPayload(arg, isText = false, suppressValidation = true)
                                fail("Non-preferred leading zero byte in bignum tag $innerTag", streamOffset, 0)
                            }
                        }
                        if (arg <= 8L) {
                            armPendingStringPayload(arg, isText = false, suppressValidation = true)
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

                if (!hadTags && parent != null && parent.major == 5 && !parent.inValue) {
                    parent.setDefiniteStringKeyDeclaredLen(arg)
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
                if (initialDepth.toLong() + depth.toLong() + enclosingTagDepth.toLong() + itemTagCount.toLong() + 1L > effectiveMaxDepth) {
                    fail(
                        "CBOR container nesting depth exceeds maxNestingDepth ($effectiveMaxDepth)",
                        tokenStartOffset,
                        initial,
                    )
                }
                val semMark = parserSemanticHasher.currentStackDepth()
                if (activeSemanticHashers > 0) {
                    if (major == 4) {
                        notifySemanticStartArray()
                    } else {
                        notifySemanticStartMap()
                    }
                }
                val tracking =
                    if (major == 5 && (info == 31 || arg > 1L)) {
                        effectiveMapKeyTracking()
                    } else {
                        MapKeyTracking.NONE
                    }
                pushFrame(
                    major = major,
                    startOffset = tokenStartOffset,
                    indefinite = info == 31,
                    remaining = arg,
                    bignumTag = 0uL,
                    tagCount = itemTagCount,
                    mapKeyTracking = tracking,
                    semanticStackMark = semMark,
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
                        if (!hadTags && parent != null && parent.major == 5 && !parent.inValue) {
                            parent.setScalarKey(KEY_SIMPLE, uArg.toLong(), (uArg and 0xffuL).toLong())
                        }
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
                        if (!hadTags && parent != null && parent.major == 5 && !parent.inValue) {
                            parent.setScalarKey(KEY_SIMPLE, uArg.toLong(), (uArg and 0xffuL).toLong())
                        }
                        if (activeSemanticHashers > 0) {
                            notifySemanticScalar(6, uArg)
                        }
                        onItemCompleted()
                        return CborTokenType.SIMPLE_VALUE
                    }
                    25 -> {
                        val halfBits = arg.toInt() and 0xffff
                        val v = halfBitsToDouble(halfBits)
                        if (v.isNaN() && config.requireCanonicalNaN && halfBits != 0x7e00) {
                            fail(
                                "Non-canonical float16 NaN encoding (expected 0xf97e00)",
                                tokenStartOffset,
                                initial,
                            )
                        }
                        validateDecodedFloatInMapKey(v, tokenStartOffset, initial)
                        floatValue = v
                        floatWidthBytes = 2
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.FLOAT
                        if (!hadTags && parent != null && parent.major == 5 && !parent.inValue) {
                            val raw = v.toRawBits()
                            parent.setScalarKey(KEY_FLOAT, raw, if (v == 0.0) 0L else raw)
                        }
                        if (activeSemanticHashers > 0) {
                            notifySemanticFloat(v)
                        }
                        onItemCompleted()
                        return CborTokenType.FLOAT
                    }
                    26 -> {
                        val v = singleBitsToDoublePreservingNaN(arg.toInt())
                        if (v.isNaN() && config.requireCanonicalNaN) {
                            fail(
                                "Non-canonical float32 NaN encoding (expected 0xf97e00)",
                                tokenStartOffset,
                                initial,
                            )
                        }
                        validateDecodedFloatInMapKey(v, tokenStartOffset, initial)
                        if (config.requirePreferredSerialization && shortestFloatByteWidth(v) < 4) {
                            fail("Non-preferred float32 encoding for $v", tokenStartOffset, initial)
                        }
                        floatValue = v
                        floatWidthBytes = 4
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.FLOAT
                        if (!hadTags && parent != null && parent.major == 5 && !parent.inValue) {
                            val raw = v.toRawBits()
                            parent.setScalarKey(KEY_FLOAT, raw, if (v == 0.0) 0L else raw)
                        }
                        if (activeSemanticHashers > 0) {
                            notifySemanticFloat(v)
                        }
                        onItemCompleted()
                        return CborTokenType.FLOAT
                    }
                    27 -> {
                        val v = Double.fromBits(arg)
                        if (v.isNaN() && config.requireCanonicalNaN) {
                            fail(
                                "Non-canonical float64 NaN encoding (expected 0xf97e00)",
                                tokenStartOffset,
                                initial,
                            )
                        }
                        validateDecodedFloatInMapKey(v, tokenStartOffset, initial)
                        if (config.requirePreferredSerialization && shortestFloatByteWidth(v) < 8) {
                            fail("Non-preferred float64 encoding for $v", tokenStartOffset, initial)
                        }
                        floatValue = v
                        floatWidthBytes = 8
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.FLOAT
                        if (!hadTags && parent != null && parent.major == 5 && !parent.inValue) {
                            val raw = v.toRawBits()
                            parent.setScalarKey(KEY_FLOAT, raw, if (v == 0.0) 0L else raw)
                        }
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

    private fun validateDecodedFloatInMapKey(
        v: Double,
        tokenStartOffset: Long,
        initial: Int,
    ) {
        if (v.toRawBits() == Long.MIN_VALUE &&
            config.requirePreferredSerialization &&
            config.mapOrderValidation != null &&
            isInsideMapKey()
        ) {
            fail(
                "Negative zero (-0.0) is not permitted inside deterministic CBOR map keys",
                tokenStartOffset,
                initial,
            )
        }
    }

    private fun isInsideMapKey(): Boolean {
        for (i in 0 until depth) {
            val f = framePool[i]
            if (f.major == 5 && !f.inValue) return true
        }
        return false
    }

    private fun pushFrame(
        major: Int,
        startOffset: Long,
        indefinite: Boolean,
        remaining: Long,
        bignumTag: ULong,
        tagCount: Int,
        mapKeyTracking: MapKeyTracking,
        semanticStackMark: Int,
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
        frame.semanticStackMark = semanticStackMark
        frame.reset(
            major = major,
            startOffset = startOffset,
            indefinite = indefinite,
            remaining = remaining,
            bignumTag = bignumTag,
            tagCount = tagCount,
            mapKeyTracking = mapKeyTracking,
            maxTrackedMapKeys = config.maxTrackedMapKeys,
        )
        if (mapKeyTracking == MapKeyTracking.FULL) {
            frame.countedInFullMapFrames = true
            activeFullMapFrames++
        } else {
            frame.countedInFullMapFrames = false
        }
        val nextDepth = idx + 1
        if (major == 5 && nextDepth > maxMapFrameDepth) {
            maxMapFrameDepth = nextDepth
        }
        depth = nextDepth
        enclosingTagDepth += tagCount
    }

    private fun onFramePopped(frame: ParserFrame) {
        if (frame.countedInFullMapFrames) {
            frame.countedInFullMapFrames = false
            if (--activeFullMapFrames <= 0) {
                activeFullMapFrames = 0
                resetSharedComplexKeySpool()
            }
        }
    }

    private fun ensureSharedComplexKeySpool(): ByteSpool =
        sharedComplexKeySpool ?: ByteSpool(64).also { sharedComplexKeySpool = it }

    private fun resetSharedComplexKeySpool() {
        val spool = sharedComplexKeySpool ?: return
        if (spool.buffer.size > MAX_RETAINED_ARENA_BYTES) {
            sharedComplexKeySpool = null
        } else {
            spool.reset()
        }
    }

    private fun registerLazyWindowFrame(frame: ParserFrame) {
        if (frame.registeredLazyWindow) return
        frame.registeredLazyWindow = true
        if (lazyWindowFrameCount == lazyWindowFrames.size) {
            lazyWindowFrames = lazyWindowFrames.copyOf(lazyWindowFrames.size * 2)
        }
        lazyWindowFrames[lazyWindowFrameCount++] = frame
    }

    private fun detachRegisteredLazyWindowKeys(currentWinPos: Long) {
        val count = lazyWindowFrameCount
        if (count == 0) return
        val frames = lazyWindowFrames
        for (i in 0 until count) {
            val f = frames[i]!!
            frames[i] = null
            f.registeredLazyWindow = false
            if (f.detachLazyKeyBeforeWindowRelease(currentWinPos) && !f.capturingKey) {
                f.capturingKey = true
                activeFrameKeyCaptures++
                activeKeyCaptures++
            }
        }
        lazyWindowFrameCount = 0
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
            pendingStringSuppressValidation = false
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
        activeStringKeyFrame?.onStringKeyPayload(window, startPos, avail.toLong(), isInMemorySlice)
        if (activeSemanticHashers > 0) {
            notifySemanticStringPayload(window, startPos, avail.toLong())
        }
        windowPos = endPos
        payloadBytesReadSoFar += avail
        remainingPayloadBytes -= avail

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
        (cachedMaterializedString as? CborByteString)?.let { item ->
            checkArrayStringCapacity(currentLength, "Byte string")
            val out = item.toByteArray()
            cachedBytes = out
            return out
        }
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
        if (!pendingStringCompletion &&
            remainingPayloadBytes == 0L &&
            currentItemWindowStart >= 0L &&
            payloadBytesReadSoFar == currentLength
        ) {
            val completedLen = checkArrayStringCapacity(currentLength, "Byte string")
            if (completedLen == 0) {
                cachedBytes = EMPTY_BYTES
                return EMPTY_BYTES
            }
            if (windowPos >= completedLen) {
                val out = ByteArray(completedLen)
                MemorySegment.copy(window, ValueLayout.JAVA_BYTE, windowPos - completedLen, out, 0, completedLen)
                cachedBytes = out
                return out
            }
        }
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
            activeStringKeyFrame?.onStringKeyPayload(window, startPos, total.toLong(), isInMemorySlice)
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
        (cachedMaterializedString as? CborTextString)?.let { item ->
            checkArrayStringCapacity(currentLength, "Text string")
            val decoded = item.value
            if (depth > 0 && activeTagCount == 0) {
                framePool[depth - 1].takeIf { it.major == 5 && !it.inValue }?.let {
                    it.context.cachedCurrentName = decoded
                }
            }
            cachedText = decoded
            return decoded
        }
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
        val mapKeyFrame =
            if (depth > 0 && activeTagCount == 0) {
                framePool[depth - 1].takeIf { it.major == 5 && !it.inValue }
            } else {
                null
            }
        if (!pendingStringCompletion &&
            remainingPayloadBytes == 0L &&
            currentItemWindowStart >= 0L &&
            payloadBytesReadSoFar == currentLength
        ) {
            val completedLen = checkArrayStringCapacity(currentLength, "Text string")
            if (completedLen == 0) {
                if (mapKeyFrame != null) {
                    mapKeyFrame.context.cachedCurrentName = ""
                }
                cachedText = ""
                return ""
            }
            if (windowPos >= completedLen) {
                val bytes = ByteArray(completedLen)
                MemorySegment.copy(window, ValueLayout.JAVA_BYTE, windowPos - completedLen, bytes, 0, completedLen)
                val decoded = bytes.decodeToString()
                if (mapKeyFrame != null) {
                    mapKeyFrame.context.cachedCurrentName = decoded
                }
                cachedText = decoded
                return decoded
            }
        }
        val total = checkArrayStringCapacity(remainingPayloadBytes, "Text string")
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
                pendingStringSuppressValidation = false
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
            activeStringKeyFrame?.onStringKeyPayload(window, startPos, total.toLong(), isInMemorySlice)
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
            if (utf8Error == null) {
                activeStringKeyFrame?.onStringKeyPayload(window, startPos, rem, isInMemorySlice)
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
        val suppressValidation = pendingStringSuppressValidation
        pendingStringSuppressValidation = false
        pendingStringCompletion = false
        if (utf8Error != null) {
            currentItemWindowStart = -1L
            consumeWindowUpTo(windowPos)
            onItemCompleted(suppressValidationError = true)
            throw utf8Error
        }
        if (suppressValidation) {
            onItemCompleted(suppressValidationError = true)
            return
        }
        if (activeSemanticHashers > 0) {
            notifySemanticEndDefiniteString()
        }
        onItemCompleted()
    }

    private fun armPendingStringPayload(
        arg: Long,
        isText: Boolean,
        suppressValidation: Boolean = false,
    ) {
        currentLength = arg
        isCurrentIndefinite = false
        remainingPayloadBytes = arg
        payloadBytesReadSoFar = 0L
        pendingStringCompletion = true
        pendingStringIsText = isText
        pendingStringSuppressValidation = suppressValidation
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

    /**
     * Materializes the complete [CborDataItem] (including any enclosing tags) starting at [currentToken]
     * into a standalone subtree whose wire slice owns a compact [ByteArray] detached from the parser's
     * backing input array or pipe window and holds no parent container links.
     */
    @Throws(CborException::class)
    public suspend fun readCurrentDetachedDataItem(): CborDataItem =
        if (isInMemorySlice) {
            readCurrentDetachedDataItemSlice(unmodifiableMaps = false)
        } else {
            Cbor.detachRawSlice(readCurrentDataItemPipe())
        }

    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun readCurrentDetachedUnmodifiableDataItem(): CborDataItem =
        if (isInMemorySlice) {
            readCurrentDetachedDataItemSlice(unmodifiableMaps = true)
        } else {
            Cbor.detachRawSliceUnmodifiable(readCurrentDataItemPipe())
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
        var lowestSemanticMark = -1
        while (depth > savedBaseDepth) {
            val popped = framePool[--depth]
            enclosingTagDepth -= popped.tagCount
            lowestSemanticMark = popped.semanticStackMark
            onFramePopped(popped)
            if (popped.capturingKey) {
                popped.capturingKey = false
                activeFrameKeyCaptures = (activeFrameKeyCaptures - 1).coerceAtLeast(0)
                activeKeyCaptures = (activeKeyCaptures - 1).coerceAtLeast(0)
            }
            if (popped.capturingComplexSpool) {
                popped.capturingComplexSpool = false
                activeComplexSpoolCaptures = (activeComplexSpoolCaptures - 1).coerceAtLeast(0)
                activeKeyCaptures = (activeKeyCaptures - 1).coerceAtLeast(0)
            }
            if (popped.capturingSemanticKey) {
                popped.capturingSemanticKey = false
                activeSemanticHashers = (activeSemanticHashers - 1).coerceAtLeast(0)
            }
            if (activeStringKeyFrame === popped) {
                activeStringKeyFrame = null
            }
            popped.clearPendingKeyPreview()
        }
        if (activeSemanticHashers == 0) {
            parserSemanticHasher.reset()
        } else if (lowestSemanticMark >= 0) {
            parserSemanticHasher.truncateTo(lowestSemanticMark)
        }
        pendingTagDepth = 0
        syntheticPendingTagDepth = 0
        innermostPendingTag = 0uL
        activeTagCount = 0
        activeInnermostTag = 0uL
        remainingPayloadBytes = 0L
        payloadBytesReadSoFar = 0L
        utf8Needed = 0
        utf8CheckSecond = false
        pendingStringSuppressValidation = false
        pendingStringCompletion = false
        currentToken = null
        currentItemWindowStart = -1L
        if (savedBaseDepth > 0 && poppedAnyFrame) {
            onItemCompleted(suppressValidationError = true)
        }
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

    private fun seedInitialOuterTagsForMaterialization(initialTag: CborTag?) {
        if (initialTag == null || pendingTagDepth != 0) return
        val firstByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
        val startOffset = streamOffset
        if (firstByte != 0xff) {
            if (depth > 0) {
                validateParentIndefiniteCapacityBeforeChild(framePool[depth - 1], startOffset, firstByte)
            }
            currentItemStartOffset = startOffset
            currentItemWindowStart = windowPos
            pendingTagRawSpool.reset()
            onItemStartingInParent(startOffset, firstByte)
        }
        if ((config.validateBignumTags || config.requirePreferredSerialization) && CborBignum.hasBignumTag(initialTag.tag)) {
            fail("Bignum tag 2 or 3 requires a byte string, got major type 6", startOffset, firstByte)
        }
        val count = countOuterPendingTags(initialTag)
        val tags = LongArray(count)
        var cur = initialTag
        var idx = count - 1
        while (cur != null) {
            tags[idx--] = cur.ulongValue.toLong()
            cur = cur.tag
        }
        for (i in 0 until count) {
            pushPendingTag(tags[i].toULong())
        }
    }

    // =========================================================================
    // Synchronous Zero-Copy Slice Iterative Tree Materializer
    // =========================================================================

    @JvmSynthetic
    internal fun readNextItemSlice(
        initialTag: CborTag?,
        allowRootEof: Boolean,
        unmodifiableMaps: Boolean = false,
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
        if (outerTagDepth > 0 &&
            initialDepth.toLong() + depth.toLong() + enclosingTagDepth.toLong() + outerTagDepth.toLong() > effectiveMaxDepth
        ) {
            val firstByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
            fail("CBOR tag nesting depth exceeds maxNestingDepth ($effectiveMaxDepth)", streamOffset, firstByte)
        }

        val baseDepth = depth
        val savedBaseDepth = activeTreeBuildBaseDepth
        val savedTreeStart = activeTreeStartStreamOffset
        activeTreeBuildBaseDepth = baseDepth
        activeTreeStartStreamOffset = streamOffset
        syntheticPendingTagDepth = outerTagDepth
        try {
            seedInitialOuterTagsForMaterialization(initialTag)
            val item =
                materializeSliceLoop(
                    initialOuterTag = initialTag,
                    initialOpenFrame = null,
                    unmodifiableMaps = unmodifiableMaps,
                )
            currentToken = null
            currentItemWindowStart = -1L
            return item
        } catch (e: CborException) {
            recoverFromTreeBuildFailure(baseDepth)
            throw e
        } finally {
            syntheticPendingTagDepth = 0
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
        val itemWinStart = currentItemWindowStart
        check(itemWinStart >= 0L) { "Expected contiguous window start for in-memory slice token" }
        val currentParsedDepth = initialDepth + depth + enclosingTagDepth

        if (tok == CborTokenType.TEXT_STRING && cachedText != null) {
            val bodyStart = itemWinStart + pendingTagRawSpool.size
            val tagChain = parseSliceTagHeaders(itemWinStart, bodyStart, outerTag = null)
            val bodySlice = window.asSlice(bodyStart, windowPos - bodyStart)
            return CborTextString.trusted(tagChain, bodySlice, value = cachedText).also {
                it.parsedDepth = currentParsedDepth
            }
        }
        if (tok == CborTokenType.BYTE_STRING && cachedBytes != null) {
            val bodyStart = itemWinStart + pendingTagRawSpool.size
            val tagChain = parseSliceTagHeaders(itemWinStart, bodyStart, outerTag = null)
            val bodySlice = window.asSlice(bodyStart, windowPos - bodyStart)
            return CborByteString.trusted(tagChain, bodySlice).also {
                it.parsedDepth = currentParsedDepth
            }
        }
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            val alreadyCompletedInWindow = !pendingStringCompletion && remainingPayloadBytes == 0L && payloadBytesReadSoFar == currentLength
            check(payloadBytesReadSoFar == 0L || alreadyCompletedInWindow) {
                "Cannot materialize $tok at offset $currentOffset after partial payload read ($payloadBytesReadSoFar bytes)"
            }
        }

        // Scalar already finished
        if (tok == CborTokenType.UNSIGNED_INTEGER ||
            tok == CborTokenType.NEGATIVE_INTEGER ||
            tok == CborTokenType.SIMPLE_VALUE ||
            tok == CborTokenType.FLOAT
        ) {
            val bodyStart = windowPos - currentHeaderLen
            val tagChain = parseSliceTagHeaders(itemWinStart, bodyStart, outerTag = null)
            val bodySlice = window.asSlice(bodyStart, currentHeaderLen.toLong())
            return buildScalarItemFromCurrent(tok, tagChain, bodySlice, parsedDepth = currentParsedDepth)
        }

        // Definite string before payload read (or re-materialized after complete in-window skip)
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            val bodyStart = itemWinStart + pendingTagRawSpool.size
            val tagChain = parseSliceTagHeaders(itemWinStart, bodyStart, outerTag = null)
            if (!trySkipDefiniteStringInWindow()) {
                failIncompleteOrTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
            }
            val bodySlice = window.asSlice(bodyStart, windowPos - bodyStart)
            return if (tok == CborTokenType.BYTE_STRING) {
                CborByteString.trusted(tagChain, bodySlice).also { it.parsedDepth = currentParsedDepth }
            } else {
                CborTextString.trusted(tagChain, bodySlice).also { it.parsedDepth = currentParsedDepth }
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
                TreeFrame(
                    major = openParserFrame.major,
                    indefinite = openParserFrame.indefinite,
                    declaredRemaining = openParserFrame.remaining,
                    bodyStart = bodyStart,
                    tag = tagChain,
                    containerParsedDepth = initialDepth + (depth - 1) + (enclosingTagDepth - openParserFrame.tagCount),
                    parserFrameDepth = depth - 1,
                    maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                    keepAllDuplicates = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL,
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

    private fun readCurrentDetachedDataItemSlice(unmodifiableMaps: Boolean = false): CborDataItem {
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
        val itemWinStart = currentItemWindowStart
        check(itemWinStart >= 0L) { "Expected contiguous window start for in-memory slice token" }
        val currentParsedDepth = initialDepth + depth + enclosingTagDepth

        if (tok == CborTokenType.TEXT_STRING && cachedText != null) {
            val endInWin = windowPos
            val compactSeg = copyWindowRangeDetached(itemWinStart, endInWin)
            val tagEndRel = pendingTagRawSpool.size.toLong()
            val tagChain = parseSegmentTagHeaders(compactSeg, 0L, tagEndRel, outerTag = null)
            val bodySlice = if (tagEndRel == 0L) compactSeg else compactSeg.asSlice(tagEndRel, (endInWin - itemWinStart) - tagEndRel)
            return CborTextString.trusted(tagChain, bodySlice, value = cachedText).also {
                it.parsedDepth = currentParsedDepth
            }
        }
        if (tok == CborTokenType.BYTE_STRING && cachedBytes != null) {
            val endInWin = windowPos
            val compactSeg = copyWindowRangeDetached(itemWinStart, endInWin)
            val tagEndRel = pendingTagRawSpool.size.toLong()
            val tagChain = parseSegmentTagHeaders(compactSeg, 0L, tagEndRel, outerTag = null)
            val bodySlice = if (tagEndRel == 0L) compactSeg else compactSeg.asSlice(tagEndRel, (endInWin - itemWinStart) - tagEndRel)
            return CborByteString.trusted(tagChain, bodySlice).also {
                it.parsedDepth = currentParsedDepth
            }
        }
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            val alreadyCompletedInWindow = !pendingStringCompletion && remainingPayloadBytes == 0L && payloadBytesReadSoFar == currentLength
            check(payloadBytesReadSoFar == 0L || alreadyCompletedInWindow) {
                "Cannot materialize $tok at offset $currentOffset after partial payload read ($payloadBytesReadSoFar bytes)"
            }
        }

        // Scalar already finished: copy exact [itemWinStart .. windowPos) once
        if (tok == CborTokenType.UNSIGNED_INTEGER ||
            tok == CborTokenType.NEGATIVE_INTEGER ||
            tok == CborTokenType.SIMPLE_VALUE ||
            tok == CborTokenType.FLOAT
        ) {
            val endInWin = windowPos
            val compactSeg = copyWindowRangeDetached(itemWinStart, endInWin)
            val tagEndRel = (endInWin - currentHeaderLen) - itemWinStart
            val tagChain = parseSegmentTagHeaders(compactSeg, 0L, tagEndRel, outerTag = null)
            val bodySlice = if (tagEndRel == 0L) compactSeg else compactSeg.asSlice(tagEndRel, currentHeaderLen.toLong())
            return buildScalarItemFromCurrent(tok, tagChain, bodySlice, parsedDepth = currentParsedDepth)
        }

        // Definite string before payload read: validate/advance in window, then copy exact [itemWinStart .. windowPos) once
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            val tagEndRel = pendingTagRawSpool.size.toLong()
            if (!trySkipDefiniteStringInWindow()) {
                failIncompleteOrTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
            }
            val endInWin = windowPos
            val compactSeg = copyWindowRangeDetached(itemWinStart, endInWin)
            val tagChain = parseSegmentTagHeaders(compactSeg, 0L, tagEndRel, outerTag = null)
            val bodySlice = if (tagEndRel == 0L) compactSeg else compactSeg.asSlice(tagEndRel, (endInWin - itemWinStart) - tagEndRel)
            return if (tok == CborTokenType.BYTE_STRING) {
                CborByteString.trusted(tagChain, bodySlice).also { it.parsedDepth = currentParsedDepth }
            } else {
                CborTextString.trusted(tagChain, bodySlice).also { it.parsedDepth = currentParsedDepth }
            }
        }

        // Fast path for small untagged unmodifiable maps (including Cardano multiAsset `{ bstr => { bstr => int } }`)
        if (unmodifiableMaps &&
            tok == CborTokenType.START_MAP &&
            !hasCurrentTag &&
            !isCurrentIndefinite &&
            currentLength in 0L..8L &&
            activeSemanticHashers == 0 &&
            config.duplicateMapKeyPolicy != DuplicateMapKeyPolicy.KEEP_ALL &&
            itemWinStart == windowPos - currentHeaderLen
        ) {
            if (currentLength == 0L) {
                val baseDepth = depth - 1
                try {
                    val endTok = nextTokenBlocking()
                    check(endTok == CborTokenType.END_MAP) { "Expected END_MAP for empty map, got $endTok" }
                    val compactSeg = copyWindowRangeDetached(itemWinStart, windowPos)
                    return CborMap.trustedSmallUnmodifiable(EMPTY_DATA_ITEM_ARRAY, null, compactSeg, chunked = false).also {
                        it.parsedDepth = initialDepth + depth + enclosingTagDepth
                    }
                } catch (e: CborException) {
                    recoverFromTreeBuildFailure(baseDepth)
                    throw e
                }
            }
            val fastEnd = peekSimpleTwoLevelByteIntMapEnd(itemWinStart)
            if (fastEnd >= 0L) {
                val baseDepth = depth - 1
                try {
                    return readSimpleTwoLevelByteIntMapDetached(itemWinStart, fastEnd)
                } catch (e: CborException) {
                    recoverFromTreeBuildFailure(baseDepth)
                    throw e
                }
            }
        }

        val baseDepth = if (tok.isStructureStart) depth - 1 else depth
        val outerEnclosingTagDepth =
            if (tok.isStructureStart) {
                enclosingTagDepth - framePool[depth - 1].tagCount
            } else {
                enclosingTagDepth
            }
        val itemStartOffset = currentItemStartOffset
        val savedBaseDepth = activeTreeBuildBaseDepth
        val savedTreeStart = activeTreeStartStreamOffset
        activeTreeBuildBaseDepth = baseDepth
        activeTreeStartStreamOffset = itemStartOffset
        try {
            if (tok.isStructureStart) {
                framePool[depth - 1].disableDuplicateKeyTrackingForTreeBuild()
            }
            skipChildrenBlocking()
            val compactSeg = copyWindowRangeDetached(itemWinStart, windowPos)
            val subParser =
                CborParser(
                    pipeOrNull = null,
                    initialConfig = config,
                    closePipeOnClose = false,
                    initialSlice =
                        SliceParserSpec(
                            segment = compactSeg,
                            baseOffset = itemStartOffset,
                            initialDepth = initialDepth + baseDepth + outerEnclosingTagDepth,
                        ),
                )
            return subParser.readNextItemSlice(
                initialTag = null,
                allowRootEof = false,
                unmodifiableMaps = unmodifiableMaps,
            )!!
        } catch (e: CborException) {
            recoverFromTreeBuildFailure(baseDepth)
            throw e
        } finally {
            activeTreeBuildBaseDepth = savedBaseDepth
            activeTreeStartStreamOffset = savedTreeStart
        }
    }

    private fun peekSimpleTwoLevelByteIntMapEnd(p0: Long): Long {
        val limit = windowLen
        var p = windowPos
        val outerCount = currentLength.toInt()
        for (i in 0 until outerCount) {
            p = skipPeekDefiniteBstr(p, limit)
            if (p < 0L) return -1L
            if (p >= limit) return -1L
            val imByte = window.get(ValueLayout.JAVA_BYTE, p).toInt() and 0xff
            if ((imByte ushr 5) != 5) return -1L
            val imInfo = imByte and 31
            val innerCount: Int
            when {
                imInfo <= 8 -> {
                    innerCount = imInfo
                    p += 1L
                }
                imInfo == 24 -> {
                    if (p + 2L > limit) return -1L
                    val arg = window.get(ValueLayout.JAVA_BYTE, p + 1L).toInt() and 0xff
                    if (arg > 8) return -1L
                    innerCount = arg
                    p += 2L
                }
                else -> return -1L
            }
            for (j in 0 until innerCount) {
                p = skipPeekDefiniteBstr(p, limit)
                if (p < 0L) return -1L
                p = skipPeekBasicInteger(p, limit)
                if (p < 0L) return -1L
            }
        }
        if (p - p0 > 4096L) return -1L
        return p
    }

    private fun skipPeekDefiniteBstr(
        pos: Long,
        limit: Long,
    ): Long {
        if (pos >= limit) return -1L
        val b = window.get(ValueLayout.JAVA_BYTE, pos).toInt() and 0xff
        if ((b ushr 5) != 2) return -1L
        val info = b and 31
        val hdrLen: Long
        val byteLen: Long
        when {
            info < 24 -> {
                hdrLen = 1L
                byteLen = info.toLong()
            }
            info == 24 -> {
                if (pos + 2L > limit) return -1L
                hdrLen = 2L
                byteLen = (window.get(ValueLayout.JAVA_BYTE, pos + 1L).toInt() and 0xff).toLong()
            }
            info == 25 -> {
                if (pos + 3L > limit) return -1L
                hdrLen = 3L
                val hi = window.get(ValueLayout.JAVA_BYTE, pos + 1L).toInt() and 0xff
                val lo = window.get(ValueLayout.JAVA_BYTE, pos + 2L).toInt() and 0xff
                byteLen = ((hi shl 8) or lo).toLong()
            }
            else -> return -1L
        }
        if (byteLen > 1024L) return -1L
        val next = pos + hdrLen + byteLen
        return if (next <= limit) next else -1L
    }

    private fun skipPeekBasicInteger(
        pos: Long,
        limit: Long,
    ): Long {
        if (pos >= limit) return -1L
        val b = window.get(ValueLayout.JAVA_BYTE, pos).toInt() and 0xff
        val major = b ushr 5
        if (major != 0 && major != 1) return -1L
        val hdrLen =
            when (b and 31) {
                in 0..23 -> 1L
                24 -> 2L
                25 -> 3L
                26 -> 5L
                27 -> 9L
                else -> return -1L
            }
        val next = pos + hdrLen
        return if (next <= limit) next else -1L
    }

    private fun readSimpleTwoLevelByteIntMapDetached(
        p0: Long,
        endInWin: Long,
    ): CborMap {
        val outerDepth = initialDepth + depth - 1 + enclosingTagDepth
        val outerDeclared = currentLength.toInt()
        val dupPolicy = config.duplicateMapKeyPolicy
        val compactSeg = copyWindowRangeDetached(p0, endInWin)
        val outerKvs = arrayOfNulls<CborDataItem>(outerDeclared * 2)
        var outerSize = 0

        for (i in 0 until outerDeclared) {
            val kTok = nextTokenBlocking()
            check(kTok == CborTokenType.BYTE_STRING) { "Expected BYTE_STRING policy key, got $kTok" }
            val kStart = windowPos - currentHeaderLen
            if (!trySkipDefiniteStringInWindow()) {
                failIncompleteOrTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
            }
            val kEnd = windowPos
            val kItem =
                CborByteString.trusted(null, compactSeg.asSlice(kStart - p0, kEnd - kStart)).also {
                    it.parsedDepth = outerDepth + 1
                }

            val imTok = nextTokenBlocking()
            check(imTok == CborTokenType.START_MAP) { "Expected START_MAP asset map, got $imTok" }
            val imStart = windowPos - currentHeaderLen
            val innerDeclared = currentLength.toInt()
            val imItem: CborMap =
                if (innerDeclared == 0) {
                    val imEndTok = nextTokenBlocking()
                    check(imEndTok == CborTokenType.END_MAP) { "Expected END_MAP, got $imEndTok" }
                    val imEnd = windowPos
                    CborMap.trustedSmallUnmodifiable(
                        EMPTY_DATA_ITEM_ARRAY,
                        null,
                        compactSeg.asSlice(imStart - p0, imEnd - imStart),
                        chunked = false,
                    ).also { it.parsedDepth = outerDepth + 1 }
                } else {
                    val innerKvs = arrayOfNulls<CborDataItem>(innerDeclared * 2)
                    var innerSize = 0
                    for (j in 0 until innerDeclared) {
                        val akTok = nextTokenBlocking()
                        check(akTok == CborTokenType.BYTE_STRING) { "Expected BYTE_STRING asset key, got $akTok" }
                        val akStart = windowPos - currentHeaderLen
                        if (!trySkipDefiniteStringInWindow()) {
                            failIncompleteOrTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
                        }
                        val akEnd = windowPos
                        val akItem =
                            CborByteString.trusted(null, compactSeg.asSlice(akStart - p0, akEnd - akStart)).also {
                                it.parsedDepth = outerDepth + 2
                            }

                        val avTok = nextTokenBlocking()
                        val avMajor =
                            if (avTok == CborTokenType.UNSIGNED_INTEGER) {
                                CborMajorType.POSITIVE_INTEGER
                            } else {
                                check(avTok == CborTokenType.NEGATIVE_INTEGER) { "Expected INTEGER asset value, got $avTok" }
                                CborMajorType.NEGATIVE_INTEGER
                            }
                        val avStart = windowPos - currentHeaderLen
                        val avEnd = windowPos
                        val avItem =
                            CborInteger.trusted(ulongValue, avMajor, null, compactSeg.asSlice(avStart - p0, avEnd - avStart)).also {
                                it.parsedDepth = outerDepth + 2
                            }
                        innerSize = putSmallKvEntry(innerKvs, innerSize, akItem, avItem, dupPolicy)
                    }
                    val imEndTok = nextTokenBlocking()
                    check(imEndTok == CborTokenType.END_MAP) { "Expected inner END_MAP, got $imEndTok" }
                    val imEnd = windowPos

                    @Suppress("UNCHECKED_CAST")
                    val finalInnerKvs =
                        (if (innerSize * 2 == innerKvs.size) innerKvs else innerKvs.copyOf(innerSize * 2)) as Array<CborDataItem>
                    CborMap.trustedSmallUnmodifiable(
                        finalInnerKvs,
                        null,
                        compactSeg.asSlice(imStart - p0, imEnd - imStart),
                        chunked = false,
                    ).also { it.parsedDepth = outerDepth + 1 }
                }
            outerSize = putSmallKvEntry(outerKvs, outerSize, kItem, imItem, dupPolicy)
        }
        val outerEndTok = nextTokenBlocking()
        check(outerEndTok == CborTokenType.END_MAP) { "Expected outer END_MAP, got $outerEndTok" }
        @Suppress("UNCHECKED_CAST")
        val finalOuterKvs =
            (if (outerSize * 2 == outerKvs.size) outerKvs else outerKvs.copyOf(outerSize * 2)) as Array<CborDataItem>
        return CborMap.trustedSmallUnmodifiable(finalOuterKvs, null, compactSeg, chunked = false).also {
            it.parsedDepth = outerDepth
        }
    }

    private fun putSmallKvEntry(
        kvs: Array<CborDataItem?>,
        currentSize: Int,
        key: CborDataItem,
        value: CborDataItem,
        dupPolicy: DuplicateMapKeyPolicy,
    ): Int {
        var idx = 0
        val limit = currentSize * 2
        while (idx < limit) {
            if (kvs[idx] == key) {
                return when (dupPolicy) {
                    DuplicateMapKeyPolicy.REJECT -> throw CborException("Duplicate CBOR map key: $key", offset = currentOffset)
                    DuplicateMapKeyPolicy.KEEP_FIRST -> currentSize
                    DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> {
                        kvs[idx + 1] = value
                        currentSize
                    }
                    DuplicateMapKeyPolicy.KEEP_ALL -> error("Unexpected KEEP_ALL in putSmallKvEntry")
                }
            }
            idx += 2
        }
        kvs[limit] = key
        kvs[limit + 1] = value
        return currentSize + 1
    }

    private fun copyWindowRangeDetached(
        startInWin: Long,
        endInWin: Long,
    ): MemorySegment {
        val totalLen = endInWin - startInWin
        if (totalLen <= Int.MAX_VALUE.toLong()) {
            val len = totalLen.toInt()
            val copy = ByteArray(len)
            if (len > 0) {
                MemorySegment.copy(window, ValueLayout.JAVA_BYTE, startInWin, copy, 0, len)
            }
            return MemorySegment.ofArray(copy)
        }
        val seg = Arena.ofAuto().allocate(totalLen)
        MemorySegment.copy(window, startInWin, seg, 0L, totalLen)
        return seg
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
                    2L -> window.readShort(p + 1L)
                    4L -> window.readInt(p + 1L)
                    else -> window.readLong(p + 1L)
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
        bodySlice: Any,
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
        initialOpenFrame: TreeFrame?,
        unmodifiableMaps: Boolean = false,
    ): CborDataItem {
        val stack = ArrayList<TreeFrame>(4)
        val keepAllDuplicates = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL
        var pendingTag: CborTag? = initialOuterTag
        if (initialOpenFrame != null) {
            stack.add(initialOpenFrame)
        }

        cachedText = null
        cachedBytes = null
        cachedMaterializedString = null
        while (true) {
            val topBefore = stack.lastOrNull()
            val atMapKeyStart =
                topBefore != null && topBefore.major == 5 && !topBefore.hasPendingKey && pendingTag == null
            if (pendingTagDepth == 0) {
                activeTagCount = 0
                activeInnermostTag = 0uL
            }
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
                val slice = window.asSlice(finished.bodyStart, windowPos - finished.bodyStart)
                val completed = finished.finish(slice, config.duplicateMapKeyPolicy, unmodifiableMaps)
                if (stack.isEmpty()) return completed
                attachChildToTreeFrame(stack[stack.lastIndex], completed)
                continue
            }

            val itemTag = pendingTag
            pendingTag = null
            val bodyStart = windowPos - currentHeaderLen

            if (tok.isStructureStart) {
                val openedParserFrame = framePool[depth - 1]
                val containerParsedDepth = initialDepth + (depth - 1) + (enclosingTagDepth - openedParserFrame.tagCount)
                stack.add(
                    TreeFrame(
                        major = openedParserFrame.major,
                        indefinite = openedParserFrame.indefinite,
                        declaredRemaining = openedParserFrame.remaining,
                        bodyStart = bodyStart,
                        tag = itemTag,
                        containerParsedDepth = containerParsedDepth,
                        parserFrameDepth = depth - 1,
                        maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                        keepAllDuplicates = keepAllDuplicates,
                    ),
                )
                continue
            }

            val itemParsedDepth = initialDepth + depth + enclosingTagDepth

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
            attachChildToTreeFrame(stack[stack.lastIndex], completed)
        }
    }

    private fun attachChildToTreeFrame(
        frame: TreeFrame,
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

    private class TreeFrame(
        val major: Int,
        val indefinite: Boolean,
        declaredRemaining: Long,
        val bodyStart: Long,
        val tag: CborTag?,
        val containerParsedDepth: Int,
        val parserFrameDepth: Int,
        maxPreallocBytes: Int,
        keepAllDuplicates: Boolean = false,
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
        val rawPairs: ArrayList<Pair<CborDataItem, CborDataItem>>? =
            if (major == 5 && keepAllDuplicates) ArrayList(cappedInitCap) else null
        var sawDuplicateKeys: Boolean = false
        var pendingKey: CborDataItem? = null
        var hasPendingKey: Boolean = false
        var keyStartStreamOffset: Long = 0L
        var keyFirstByte: Int = 0

        fun finish(
            slice: Any,
            policy: DuplicateMapKeyPolicy,
            unmodifiableMaps: Boolean = false,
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
                        if (unmodifiableMaps) {
                            CborMap.trustedUnmodifiable(
                                items = mapEntries!!,
                                tag = tag,
                                cbor = slice,
                                chunked = indefinite,
                                rawEntryPairs = retainedPairs,
                            )
                        } else {
                            CborMap.trusted(
                                items = mapEntries!!,
                                tag = tag,
                                cbor = slice,
                                chunked = indefinite,
                                rawEntryPairs = retainedPairs,
                            )
                        }
                    }
                }
            out.parsedDepth = containerParsedDepth
            return out
        }
    }

    // =========================================================================
    // Streaming Bounded-Pipe Single-Pass Paged-Slab Tree Materializer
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
        if (outerTagDepth > 0 &&
            initialDepth.toLong() + depth.toLong() + enclosingTagDepth.toLong() + outerTagDepth.toLong() > effectiveMaxDepth
        ) {
            val firstByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
            fail("CBOR tag nesting depth exceeds maxNestingDepth ($effectiveMaxDepth)", streamOffset, firstByte)
        }

        val pager = pipeSlabPager!!
        val treeStartStream = streamOffset
        pager.beginTree(
            baseStreamOffset = treeStartStream,
            currentWindow = window,
            currentEpoch = windowReadEpoch,
            initialWindowPos = windowPos,
        )
        val baseDepth = depth
        val savedBaseDepth = activeTreeBuildBaseDepth
        val savedTreeStart = activeTreeStartStreamOffset
        val savedPager = activeTreePager
        activeTreeBuildBaseDepth = baseDepth
        activeTreeStartStreamOffset = treeStartStream
        activeTreePager = pager
        syntheticPendingTagDepth = outerTagDepth
        try {
            seedInitialOuterTagsForMaterialization(initialTag)
            val item =
                materializePipeLoop(
                    pager = pager,
                    initialOuterTag = initialTag,
                    initialOpenFrame = null,
                )
            pager.ensureCopied(window, windowPos, windowLen, allowPrefetch = true)
            consumeWindowUpTo(windowPos)
            pager.finishTreeAfterConsume(window, windowPos, windowLen, windowReadEpoch)
            currentToken = null
            currentItemWindowStart = -1L
            return item
        } catch (e: CborException) {
            pager.abortTree()
            activeTreePager = savedPager
            recoverFromTreeBuildFailureSuspend(baseDepth)
            throw e
        } catch (t: Throwable) {
            pager.abortTree()
            throw t
        } finally {
            syntheticPendingTagDepth = 0
            activeTreeBuildBaseDepth = savedBaseDepth
            activeTreeStartStreamOffset = savedTreeStart
            activeTreePager = savedPager
        }
    }

    private fun materializeCachedPipeString(
        tok: CborTokenType,
        parsedDepth: Int,
    ): CborDataItem {
        val seg: MemorySegment =
            if (currentItemWindowStart >= 0L) {
                copyWindowRangeDetached(currentItemWindowStart, windowPos)
            } else {
                val payload = if (tok == CborTokenType.BYTE_STRING) cachedBytes!! else cachedText!!.encodeToByteArray()
                val tagLen = pendingTagRawSpool.size
                val hdrLen = currentHeaderLen
                val wire = ByteArray(tagLen + hdrLen + payload.size)
                if (tagLen > 0) {
                    System.arraycopy(pendingTagRawSpool.buffer, 0, wire, 0, tagLen)
                }
                System.arraycopy(currentHeaderBytes, 0, wire, tagLen, hdrLen)
                if (payload.isNotEmpty()) {
                    System.arraycopy(payload, 0, wire, tagLen + hdrLen, payload.size)
                }
                MemorySegment.ofArray(wire)
            }
        val tagEndRel = pendingTagRawSpool.size.toLong()
        val tagChain = parseSegmentTagHeaders(seg, 0L, tagEndRel, outerTag = null)
        val bodySlice = if (tagEndRel == 0L) seg else seg.asSlice(tagEndRel, seg.byteSize() - tagEndRel)
        consumeWindowUpTo(windowPos)
        return (
            if (tok == CborTokenType.BYTE_STRING) {
                CborByteString.trusted(tagChain, bodySlice)
            } else {
                CborTextString.trusted(tagChain, bodySlice, value = cachedText)
            }
        ).also {
            it.parsedDepth = parsedDepth
            cachedMaterializedString = it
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
        cachedMaterializedString?.let { return it }
        val currentParsedDepth = initialDepth + depth + enclosingTagDepth
        if (tok == CborTokenType.TEXT_STRING && cachedText != null) {
            return materializeCachedPipeString(tok, currentParsedDepth)
        }
        if (tok == CborTokenType.BYTE_STRING && cachedBytes != null) {
            return materializeCachedPipeString(tok, currentParsedDepth)
        }
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            val alreadyCompletedInWindow =
                !pendingStringCompletion &&
                    remainingPayloadBytes == 0L &&
                    currentItemWindowStart >= 0L &&
                    payloadBytesReadSoFar == currentLength
            if (alreadyCompletedInWindow) {
                val seg = copyWindowRangeDetached(currentItemWindowStart, windowPos)
                val tagEndRel = pendingTagRawSpool.size.toLong()
                val tagChain = parseSegmentTagHeaders(seg, 0L, tagEndRel, outerTag = null)
                val bodySlice = if (tagEndRel == 0L) seg else seg.asSlice(tagEndRel, seg.byteSize() - tagEndRel)
                consumeWindowUpTo(windowPos)
                return (
                    if (tok == CborTokenType.BYTE_STRING) {
                        CborByteString.trusted(tagChain, bodySlice)
                    } else {
                        CborTextString.trusted(tagChain, bodySlice)
                    }
                ).also {
                    it.parsedDepth = currentParsedDepth
                    cachedMaterializedString = it
                }
            }
            check(payloadBytesReadSoFar == 0L) {
                "Cannot materialize $tok at offset $currentOffset after partial payload read ($payloadBytesReadSoFar bytes)"
            }
        }

        val pager = pipeSlabPager!!

        // Case 1: Scalar already finished during nextToken()
        if (tok == CborTokenType.UNSIGNED_INTEGER ||
            tok == CborTokenType.NEGATIVE_INTEGER ||
            tok == CborTokenType.SIMPLE_VALUE ||
            tok == CborTokenType.FLOAT
        ) {
            beginPagerForCurrentPrefix(pager, includeCurrentHeader = true)
            pager.ensureCopied(window, windowPos, windowLen, allowPrefetch = true)
            val tagEndRel = pendingTagRawSpool.size.toLong()
            val bodyEndRel = pager.currentRelOffset(windowPos)
            val tagChain = buildTagsFromPagerPrefix(pager)
            val bodySlice = pager.sliceAlreadyCopied(tagEndRel, bodyEndRel)
            consumeWindowUpTo(windowPos)
            pager.finishTreeAfterConsume(window, windowPos, windowLen, windowReadEpoch)
            return buildScalarItemFromCurrent(tok, tagChain, bodySlice, parsedDepth = currentParsedDepth)
        }

        // Case 2: Definite string before payload bytes read
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            beginPagerForCurrentPrefix(pager, includeCurrentHeader = true)
            pager.ensureCopied(window, windowPos, windowLen, allowPrefetch = true)
            val tagEndRel = pendingTagRawSpool.size.toLong()
            val tagChain = buildTagsFromPagerPrefix(pager)
            val savedTreeStart = activeTreeStartStreamOffset
            val savedPager = activeTreePager
            activeTreeStartStreamOffset = currentItemStartOffset
            activeTreePager = pager
            try {
                if (!trySkipDefiniteStringInWindow()) {
                    finishPendingStringPayload()
                }
                val bodyEndRel = pager.currentRelOffset(windowPos)
                val bodySlice = pager.slice(window, windowPos, windowLen, tagEndRel, bodyEndRel)
                consumeWindowUpTo(windowPos)
                pager.finishTreeAfterConsume(window, windowPos, windowLen, windowReadEpoch)
                return (
                    if (tok == CborTokenType.BYTE_STRING) {
                        CborByteString.trusted(tagChain, bodySlice)
                    } else {
                        CborTextString.trusted(tagChain, bodySlice)
                    }
                ).also {
                    it.parsedDepth = currentParsedDepth
                    cachedMaterializedString = it
                }
            } catch (t: Throwable) {
                pager.abortTree()
                throw t
            } finally {
                activeTreeStartStreamOffset = savedTreeStart
                activeTreePager = savedPager
            }
        }

        // Case 3 & 4: TAG or Structure start
        val includeHeader = tok.isStructureStart
        beginPagerForCurrentPrefix(pager, includeCurrentHeader = includeHeader)
        pager.ensureCopied(window, windowPos, windowLen, allowPrefetch = true)
        val preTags = buildTagsFromPagerPrefix(pager)
        val baseDepth = if (tok.isStructureStart) depth - 1 else depth
        val savedBaseDepth = activeTreeBuildBaseDepth
        val savedTreeStart = activeTreeStartStreamOffset
        val savedPager = activeTreePager
        activeTreeBuildBaseDepth = baseDepth
        activeTreeStartStreamOffset = currentItemStartOffset
        activeTreePager = pager
        try {
            val item =
                if (tok == CborTokenType.TAG) {
                    materializePipeLoop(
                        pager = pager,
                        initialOuterTag = preTags,
                        initialOpenFrame = null,
                    )
                } else {
                    val openParserFrame = framePool[depth - 1]
                    openParserFrame.disableDuplicateKeyTrackingForTreeBuild()
                    val bodyRelStart = pendingTagRawSpool.size.toLong()
                    val openFrame =
                        TreeFrame(
                            major = openParserFrame.major,
                            indefinite = openParserFrame.indefinite,
                            declaredRemaining = openParserFrame.remaining,
                            bodyStart = bodyRelStart,
                            tag = preTags,
                            containerParsedDepth = initialDepth + (depth - 1) + (enclosingTagDepth - openParserFrame.tagCount),
                            parserFrameDepth = depth - 1,
                            maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                            keepAllDuplicates = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL,
                        )
                    materializePipeLoop(
                        pager = pager,
                        initialOuterTag = null,
                        initialOpenFrame = openFrame,
                    )
                }
            pager.ensureCopied(window, windowPos, windowLen, allowPrefetch = true)
            consumeWindowUpTo(windowPos)
            pager.finishTreeAfterConsume(window, windowPos, windowLen, windowReadEpoch)
            currentItemWindowStart = -1L
            return item
        } catch (e: CborException) {
            pager.abortTree()
            activeTreePager = savedPager
            recoverFromTreeBuildFailureSuspend(baseDepth)
            throw e
        } catch (t: Throwable) {
            pager.abortTree()
            throw t
        } finally {
            activeTreeBuildBaseDepth = savedBaseDepth
            activeTreeStartStreamOffset = savedTreeStart
            activeTreePager = savedPager
        }
    }

    private fun beginPagerForCurrentPrefix(
        pager: WireSlabPager,
        includeCurrentHeader: Boolean,
    ) {
        if (currentItemWindowStart >= 0L) {
            pager.beginTree(
                baseStreamOffset = currentItemStartOffset,
                currentWindow = window,
                currentEpoch = windowReadEpoch,
                initialWindowPos = currentItemWindowStart,
            )
        } else {
            pager.beginTreePreseeded(
                baseStreamOffset = currentItemStartOffset,
                initialWindowPos = windowPos,
                prefix1 = pendingTagRawSpool.buffer,
                prefix1Len = pendingTagRawSpool.size,
                prefix2 = if (includeCurrentHeader) currentHeaderBytes else null,
                prefix2Len = if (includeCurrentHeader) currentHeaderLen else 0,
            )
        }
    }

    private fun buildTagsFromPagerPrefix(pager: WireSlabPager): CborTag? {
        if (activeTagCount == 0) return null
        val buf = pendingTagRawSpool.buffer
        val limit = pendingTagRawSpool.size
        var curTag: CborTag? = null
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
            val tagSlice = pager.sliceAlreadyCopied(p.toLong(), nextP.toLong())
            curTag = CborTag.trusted(pendingTagValues[idx].toULong(), curTag, tagSlice)
            p = nextP
            idx++
        }
        return curTag
    }

    private suspend fun materializePipeLoop(
        pager: WireSlabPager,
        initialOuterTag: CborTag?,
        initialOpenFrame: TreeFrame?,
    ): CborDataItem {
        val stack = ArrayList<TreeFrame>(4)
        val keepAllDuplicates = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL
        var pendingTag: CborTag? = initialOuterTag
        if (initialOpenFrame != null) {
            stack.add(initialOpenFrame)
        }

        cachedText = null
        cachedBytes = null
        cachedMaterializedString = null
        while (true) {
            val topBefore = stack.lastOrNull()
            val atMapKeyStart =
                topBefore != null && topBefore.major == 5 && !topBefore.hasPendingKey && pendingTag == null
            if (pendingTagDepth == 0) {
                activeTagCount = 0
                activeInnermostTag = 0uL
            }
            val tok = tryNextTokenFast() ?: nextTokenSlow() ?: failTruncated(streamOffset, 0L)

            if (atMapKeyStart && tok != CborTokenType.END_MAP) {
                topBefore.keyStartStreamOffset = currentOffset
                topBefore.keyFirstByte = currentHeaderBytes[0].toInt() and 0xff
            }

            if (tok == CborTokenType.TAG) {
                val relStart = currentOffset - pager.baseStreamOffset
                val relEnd = streamOffset - pager.baseStreamOffset
                val tagSlice = pager.slice(window, windowPos, windowLen, relStart, relEnd)
                pendingTag = CborTag.trusted(rawArgument, pendingTag, tagSlice)
                continue
            }

            if (tok.isStructureEnd) {
                val finished = stack.removeAt(stack.lastIndex)
                val relEnd = streamOffset - pager.baseStreamOffset
                val slice = pager.slice(window, windowPos, windowLen, finished.bodyStart, relEnd)
                val completed = finished.finish(slice, config.duplicateMapKeyPolicy)
                if (stack.isEmpty()) return completed
                attachChildToTreeFrame(stack[stack.lastIndex], completed)
                continue
            }

            val itemTag = pendingTag
            pendingTag = null
            val bodyRelStart = currentOffset - pager.baseStreamOffset

            if (tok.isStructureStart) {
                val openedParserFrame = framePool[depth - 1]
                val containerParsedDepth = initialDepth + (depth - 1) + (enclosingTagDepth - openedParserFrame.tagCount)
                stack.add(
                    TreeFrame(
                        major = openedParserFrame.major,
                        indefinite = openedParserFrame.indefinite,
                        declaredRemaining = openedParserFrame.remaining,
                        bodyStart = bodyRelStart,
                        tag = itemTag,
                        containerParsedDepth = containerParsedDepth,
                        parserFrameDepth = depth - 1,
                        maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                        keepAllDuplicates = keepAllDuplicates,
                    ),
                )
                continue
            }

            val itemParsedDepth = initialDepth + depth + enclosingTagDepth

            val completed: CborDataItem =
                if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
                    if (!trySkipDefiniteStringInWindow()) {
                        finishPendingStringPayload()
                    }
                    val bodyRelEnd = streamOffset - pager.baseStreamOffset
                    val bodySlice = pager.slice(window, windowPos, windowLen, bodyRelStart, bodyRelEnd)
                    if (tok == CborTokenType.BYTE_STRING) {
                        CborByteString.trusted(itemTag, bodySlice).also { it.parsedDepth = itemParsedDepth }
                    } else {
                        CborTextString.trusted(itemTag, bodySlice).also { it.parsedDepth = itemParsedDepth }
                    }
                } else {
                    val bodyRelEnd = streamOffset - pager.baseStreamOffset
                    val bodySlice = pager.slice(window, windowPos, windowLen, bodyRelStart, bodyRelEnd)
                    buildScalarItemFromCurrent(tok, itemTag, bodySlice, itemParsedDepth)
                }

            if (stack.isEmpty()) return completed
            attachChildToTreeFrame(stack[stack.lastIndex], completed)
        }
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
                    2L -> seg.readShort(p + 1L)
                    4L -> seg.readInt(p + 1L)
                    else -> seg.readLong(p + 1L)
                }
            val headerLen = 1L + argLen
            curTag = CborTag.trusted(uVal, curTag, seg.asSlice(p, headerLen))
            p += headerLen
        }
        return curTag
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
                pendingStringSuppressValidation = false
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
            activeStringKeyFrame?.onStringKeyPayload(window, startPos, chunk, isInMemorySlice)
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
        pendingStringSuppressValidation = false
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
        pendingStringSuppressValidation = false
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
                    val s = window.readShort(pos).toLong()
                    currentHeaderBytes[1] = (s ushr 8).toByte()
                    currentHeaderBytes[2] = s.toByte()
                    s
                }
                4 -> {
                    val i = window.readInt(pos).toLong()
                    currentHeaderBytes[1] = (i ushr 24).toByte()
                    currentHeaderBytes[2] = (i ushr 16).toByte()
                    currentHeaderBytes[3] = (i ushr 8).toByte()
                    currentHeaderBytes[4] = i.toByte()
                    i
                }
                else -> {
                    val l = window.readLong(pos).toLong()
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
                enclosingTagDepth -= top.tagCount
                onFramePopped(top)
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

    private fun onItemStartingInParent(
        itemStartOffset: Long,
        initialByte: Int,
    ) {
        if (depth == 0) return
        val parent = framePool[depth - 1]
        if (parent.major == 5 && !parent.inValue && !parent.keyActive) {
            parent.clearPendingKeyPreview()
            parent.keyActive = true
            parent.keyStartOffset = itemStartOffset
            parent.keyFirstByte = initialByte
            val keyMajor = initialByte ushr 5
            val needOrderBytes = config.mapOrderValidation != null
            val tracking = parent.mapKeyTracking

            if (tracking == MapKeyTracking.BOUNDED || (tracking == MapKeyTracking.FULL && keyMajor in 4..6)) {
                if (activeSemanticHashers == 0) {
                    parserSemanticHasher.reset()
                }
                parent.capturingSemanticKey = true
                activeSemanticHashers++
            }

            when (keyMajor) {
                0, 1, 7 -> {
                    if (needOrderBytes) {
                        if (isInMemorySlice) {
                            parent.beginLazyWindowKey(window, windowPos)
                        } else {
                            parent.armKeyByteCapture(captureOrderSpool = true)
                            activeFrameKeyCaptures++
                            activeKeyCaptures++
                        }
                    }
                }
                2, 3 -> {
                    val indefinite = (initialByte and 31) == 31
                    parent.beginUntaggedStringKey(major = keyMajor, indefinite = indefinite)
                    activeStringKeyFrame = parent
                    if (needOrderBytes) {
                        if (isInMemorySlice) {
                            parent.beginLazyWindowKey(window, windowPos)
                        } else {
                            parent.armKeyByteCapture(captureOrderSpool = true)
                            activeFrameKeyCaptures++
                            activeKeyCaptures++
                        }
                    }
                }
                else -> {
                    parent.beginComplexKey()
                    if (isInMemorySlice) {
                        parent.beginLazyWindowKey(window, windowPos)
                    } else {
                        if (tracking == MapKeyTracking.FULL) {
                            parent.beginSharedComplexSpool(ensureSharedComplexKeySpool().size)
                            parent.capturingComplexSpool = true
                            activeComplexSpoolCaptures++
                            activeKeyCaptures++
                        }
                        if (needOrderBytes) {
                            parent.armKeyByteCapture(captureOrderSpool = true)
                            activeFrameKeyCaptures++
                            activeKeyCaptures++
                        } else if (tracking != MapKeyTracking.FULL) {
                            parent.beginLazyWindowKey(window, windowPos)
                        }
                    }
                }
            }
        }
    }

    private fun appendWindowRangeToActiveKeys(
        startInWin: Long,
        endInWin: Long,
    ) {
        val len = endInWin - startInWin
        if (len <= 0L) return
        if (activeComplexSpoolCaptures > 0) {
            ensureSharedComplexKeySpool().appendSegment(window, startInWin, len)
        }
        if (activeFrameKeyCaptures > 0) {
            for (i in 0 until depth) {
                val frame = framePool[i]
                if (frame.capturingKey && frame.appendKeySliceAndCheckDisarm(window, startInWin, len)) {
                    frame.capturingKey = false
                    activeFrameKeyCaptures--
                    activeKeyCaptures--
                }
            }
        }
    }

    private fun notifySemanticTag(uTag: ULong) {
        parserSemanticHasher.onTag(uTag)
    }

    private fun notifySemanticScalar(
        typeCode: Int,
        uArg: ULong,
    ) {
        parserSemanticHasher.onScalar(typeCode, uArg)
    }

    private fun notifySemanticFloat(v: Double) {
        val canonicalBits = if (v == 0.0) 0uL else v.toRawBits().toULong()
        parserSemanticHasher.onScalar(7, canonicalBits)
    }

    private fun notifySemanticStartDefiniteString(major: Int) {
        parserSemanticHasher.onStartDefiniteString(major)
    }

    private fun notifySemanticStringPayload(
        seg: MemorySegment,
        offset: Long,
        length: Long,
    ) {
        parserSemanticHasher.onStringPayload(seg, offset, length)
    }

    private fun notifySemanticEndDefiniteString() {
        parserSemanticHasher.onEndDefiniteString()
    }

    private fun notifySemanticStartIndefiniteString(major: Int) {
        parserSemanticHasher.onStartIndefiniteString(major)
    }

    private fun notifySemanticEndIndefiniteString() {
        parserSemanticHasher.onEndIndefiniteString()
    }

    private fun notifySemanticStartArray() {
        parserSemanticHasher.onStartArray()
    }

    private fun notifySemanticStartMap() {
        parserSemanticHasher.onStartMap()
    }

    private fun notifySemanticEndContainer() {
        parserSemanticHasher.onEndContainer()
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
                    parent.keyActive = false
                    if (activeStringKeyFrame === parent) {
                        activeStringKeyFrame = null
                        parent.finalizeStringKey(suppressValidationError)
                    }
                    if (parent.capturingKey) {
                        parent.capturingKey = false
                        activeFrameKeyCaptures--
                        activeKeyCaptures--
                    }
                    if (parent.capturingComplexSpool) {
                        parent.capturingComplexSpool = false
                        activeComplexSpoolCaptures--
                        activeKeyCaptures--
                    }
                    if (parent.capturingSemanticKey) {
                        parent.capturingSemanticKey = false
                        activeSemanticHashers--
                        if (!suppressValidationError) {
                            parent.finalizeSemanticKey(
                                parserSemanticHasher.lastCompletedH0,
                                parserSemanticHasher.lastCompletedH1,
                            )
                        } else if (activeSemanticHashers == 0) {
                            parserSemanticHasher.reset()
                        }
                    }
                    parent.endKeyCapture(window, windowPos, windowBaseOffset + windowPos, suppressValidationError)

                    var orderErrorKeyPreview: String? = null
                    val orderValidation = config.mapOrderValidation
                    if (orderValidation != null) {
                        if (!suppressValidationError && parent.checkAndAdvanceKeyOrder(window, isInMemorySlice, orderValidation)) {
                            orderErrorKeyPreview = parent.previewCurrentKeySafe(window)
                        }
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
                        if (!parent.recordTrackedKey(window)) {
                            duplicateKeyPreview = parent.previewCurrentKeySafe(window)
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

    private fun syncWindowWithPipe() {
        val pipe = pipeOrNull ?: return
        val pipeEpoch = pipe.readEpoch
        if (windowReadEpoch == pipeEpoch) return
        if (windowLen > 0L) {
            detachRegisteredLazyWindowKeys(windowPos)
            window = EMPTY_SEGMENT
            windowPos = 0L
            windowLen = 0L
            windowCommittedPos = 0L
            currentItemWindowStart = -1L
        }
        val newBase = pipe.totalBytesRead
        val curClearEpoch = pipe.clearEpoch
        val curClearedBytes = pipe.clearedBytesTotal
        if (newBase < windowBaseOffset || curClearedBytes < lastObservedClearedBytes) {
            documentStartOffset = newBase
            lastObservedClearedBytes = curClearedBytes
            lastObservedClearEpoch = curClearEpoch
        } else if (curClearEpoch != lastObservedClearEpoch) {
            val clearedDelta = curClearedBytes - lastObservedClearedBytes
            documentStartOffset =
                if (depth == 0 && pendingTagDepth == 0 && !pendingStringCompletion) {
                    newBase
                } else {
                    documentStartOffset + clearedDelta
                }
            lastObservedClearedBytes = curClearedBytes
            lastObservedClearEpoch = curClearEpoch
        }
        windowBaseOffset = newBase
        windowReadEpoch = pipeEpoch
    }

    private fun releaseCurrentWindow() {
        val pipe = pipeOrNull
        if (pipe != null) {
            if (windowReadEpoch != pipe.readEpoch) {
                syncWindowWithPipe()
                return
            }
            activeTreePager?.flushBeforeWindowRelease(window, windowPos)
            val unconsumed = windowPos - windowCommittedPos
            if (unconsumed > 0L) {
                windowReadEpoch = pipe.consumeUnread(unconsumed)
                windowCommittedPos = windowPos
            }
        }
        if (windowLen > 0L) {
            // Detach any lazy in-window map key previews before overwriting the ring buffer
            detachRegisteredLazyWindowKeys(windowPos)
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
                syncWindowWithPipe()
                window = EMPTY_SEGMENT
                return false
            }
            syncWindowWithPipe()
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
                    frame.appendMapValuePathSegment(sb, window)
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

        val resolved = frame.resolveCompletedKeyNameOrNull(window) ?: return null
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
            val seg = initialSliceSegment
            window = seg
            windowPos = 0L
            windowLen = seg.byteSize()
            windowCommittedPos = 0L
            windowBaseOffset = initialSliceBaseOffset
        }
        resetFrameAndTokenState(startOffset = windowBaseOffset)
    }

    /**
     * Rebinds an in-memory [CborParser] to `bytes[offset .. offset + length)` with [config] without
     * allocating a new parser or frame pool, and reopens this parser if previously closed.
     */
    @JvmOverloads
    public fun reset(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
        config: CborDecoderConfig = this.config,
    ) {
        check(pipeOrNull == null) { "Cannot rebind a pipe-backed CborParser to a ByteArray slice" }
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length) {
            "Slice (offset=$offset, length=$length) out of bounds for array of size ${bytes.size}"
        }
        val seg =
            if (length == 0 && bytes.isEmpty()) {
                EMPTY_SEGMENT
            } else if (offset == 0 && length == bytes.size) {
                MemorySegment.ofArray(bytes)
            } else {
                MemorySegment.ofArray(bytes).asSlice(offset.toLong(), length.toLong())
            }
        rebindForSegmentSlice(seg, baseOffset = 0L, newInitialDepth = 0, newConfig = config)
        if (length == 0 && bytes.isEmpty()) {
            cachedPreviewParser?.releaseSliceReferences()
            cachedOrderKeyParser?.releaseSliceReferences()
            if (framePool.size > MAX_RETAINED_FRAME_POOL_DEPTH) {
                framePool.subList(MAX_RETAINED_FRAME_POOL_DEPTH, framePool.size).clear()
                framePool.trimToSize()
            }
        }
    }

    @JvmSynthetic
    internal fun clearBufferedState() {
        syncWindowWithPipe()
        resetFrameAndTokenState(startOffset = windowBaseOffset)
    }

    private fun clearPendingTokenStateForRecovery() {
        for (i in 0 until depth) {
            val frame = framePool[i]
            frame.keyActive = false
            if (frame.capturingKey) {
                frame.capturingKey = false
            }
            if (frame.capturingComplexSpool) {
                frame.capturingComplexSpool = false
            }
            if (frame.capturingSemanticKey) {
                frame.capturingSemanticKey = false
            }
        }
        activeKeyCaptures = 0
        activeFrameKeyCaptures = 0
        activeComplexSpoolCaptures = 0
        activeSemanticHashers = 0
        parserSemanticHasher.reset()
        activeStringKeyFrame = null
        if (pendingStringCompletion) {
            pendingStringSuppressValidation = false
            pendingStringCompletion = false
            remainingPayloadBytes = 0L
            payloadBytesReadSoFar = 0L
            utf8Needed = 0
            utf8CheckSecond = false
            onItemCompleted(suppressValidationError = true)
        } else if (pendingTagDepth > 0) {
            pendingTagDepth = 0
            syntheticPendingTagDepth = 0
            innermostPendingTag = 0uL
            onItemCompleted(suppressValidationError = true)
        } else {
            syntheticPendingTagDepth = 0
        }
        activeTagCount = 0
        activeInnermostTag = 0uL
        currentToken = null
        cachedText = null
        cachedBytes = null
        cachedMaterializedString = null
        currentItemWindowStart = -1L
    }

    private fun resetFrameAndTokenState(startOffset: Long) {
        val dirtyLimit = minOf(maxMapFrameDepth, framePool.size)
        for (i in 0 until dirtyLimit) {
            val frame = framePool[i]
            frame.countedInFullMapFrames = false
            frame.registeredLazyWindow = false
            frame.resetPooledStateOnParserReset()
        }
        for (i in 0 until lazyWindowFrameCount) {
            val f = lazyWindowFrames[i]
            if (f != null) {
                f.registeredLazyWindow = false
                lazyWindowFrames[i] = null
            }
        }
        lazyWindowFrameCount = 0
        maxMapFrameDepth = 0
        depth = 0
        enclosingTagDepth = 0
        syntheticPendingTagDepth = 0
        documentStartOffset = startOffset
        lastObservedClearedBytes = pipeOrNull?.clearedBytesTotal ?: 0L
        lastObservedClearEpoch = pipeOrNull?.clearEpoch ?: 0L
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
        cachedMaterializedString = null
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
        pendingStringSuppressValidation = false
        utf8Needed = 0
        utf8LeadByte = 0
        utf8LeadOffset = 0L
        utf8CheckSecond = false
        activeKeyCaptures = 0
        activeFrameKeyCaptures = 0
        activeComplexSpoolCaptures = 0
        activeFullMapFrames = 0
        resetSharedComplexKeySpool()
        activeSemanticHashers = 0
        parserSemanticHasher.reset()
        activeStringKeyFrame = null
        activeTreePager = null
        pipeSlabPager?.reset()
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
            for (i in 0 until lazyWindowFrameCount) {
                lazyWindowFrames[i]?.registeredLazyWindow = false
                lazyWindowFrames[i] = null
            }
            lazyWindowFrameCount = 0
            window = EMPTY_SEGMENT
            windowPos = 0L
            windowLen = 0L
            windowCommittedPos = 0L
            currentToken = null
            cachedText = null
            cachedBytes = null
            cachedMaterializedString = null
            activeTagCount = 0
            activeInnermostTag = 0uL
            pendingTagDepth = 0
            innermostPendingTag = 0uL
            pendingStringSuppressValidation = false
            pendingStringCompletion = false
            remainingPayloadBytes = 0L
            activeKeyCaptures = 0
            activeFrameKeyCaptures = 0
            activeComplexSpoolCaptures = 0
            activeFullMapFrames = 0
            sharedComplexKeySpool = null
            activeSemanticHashers = 0
            parserSemanticHasher.reset()
            activeStringKeyFrame = null
            activeTreePager = null
            pipeSlabPager?.reset()
            activeTreeBuildBaseDepth = -1
            activeTreeStartStreamOffset = -1L
            depth = 0
            enclosingTagDepth = 0
            syntheticPendingTagDepth = 0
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
            activeStringKeyFrame?.onStringKeyPayload(window, startPos, avail.toLong(), isInMemorySlice)
            if (activeSemanticHashers > 0) {
                notifySemanticStringPayload(window, startPos, avail.toLong())
            }
            windowPos = endPos
            payloadBytesReadSoFar += avail
            remainingPayloadBytes -= avail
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
            pendingStringSuppressValidation = false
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
        (cachedMaterializedString as? CborByteString)?.let { item ->
            checkArrayStringCapacity(currentLength, "Byte string")
            val out = item.toByteArray()
            cachedBytes = out
            return out
        }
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
        (cachedMaterializedString as? CborTextString)?.let { item ->
            checkArrayStringCapacity(currentLength, "Text string")
            val decoded = item.value
            if (depth > 0 && activeTagCount == 0) {
                framePool[depth - 1].takeIf { it.major == 5 && !it.inValue }?.let {
                    it.context.cachedCurrentName = decoded
                }
            }
            cachedText = decoded
            return decoded
        }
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

    /** Blocking convenience wrapper around [readCurrentDetachedDataItem] for synchronous Java/Kotlin callers. */
    @Throws(CborException::class)
    public fun readCurrentDetachedDataItemBlocking(): CborDataItem =
        if (isInMemorySlice) {
            readCurrentDetachedDataItemSlice(unmodifiableMaps = false)
        } else {
            Cbor.detachRawSlice(readCurrentDataItemBlocking())
        }

    @JvmSynthetic
    @Throws(CborException::class)
    public fun readCurrentDetachedUnmodifiableDataItemBlocking(): CborDataItem =
        if (isInMemorySlice) {
            readCurrentDetachedDataItemSlice(unmodifiableMaps = true)
        } else {
            Cbor.detachRawSliceUnmodifiable(readCurrentDataItemBlocking())
        }

    @JvmSynthetic
    internal fun decodePreviewKeySegment(
        rawSegment: Any,
        offset: Long,
        length: Long,
        keyDepth: Int,
    ): CborDataItem {
        val seg = (rawSegment as MemorySegment).asSlice(offset, length)
        val previewCfg =
            cachedPreviewConfig ?: run {
                val cfg =
                    if (config.streamConstraints.maxDocumentBytes == Long.MAX_VALUE) {
                        config
                    } else {
                        config.copy(
                            streamConstraints = config.streamConstraints.copy(maxDocumentBytes = Long.MAX_VALUE),
                        )
                    }
                cachedPreviewConfig = cfg
                cfg
            }
        val parser =
            cachedPreviewParser ?: fromSliceSpec(
                SliceParserSpec(segment = EMPTY_SEGMENT, baseOffset = 0L, initialDepth = keyDepth),
                config = previewCfg,
            ).also { cachedPreviewParser = it }
        parser.rebindForPreviewSlice(seg, keyDepth)
        return parser.readRootFullSliceWithPendingTag(null)
    }

    @JvmSynthetic
    internal fun canCompareRawKeyBytesDirectly(): Boolean =
        config.requirePreferredSerialization &&
            !config.allowIndefiniteLength &&
            config.requireCanonicalNaN

    @JvmSynthetic
    internal fun canonicalizeCapturedKeyBytes(
        segment: MemorySegment,
        offset: Long,
        length: Long,
        keyDepth: Int,
        order: CanonicalSortOrder,
    ): ByteArray {
        val orderDecoderCfg =
            when (config.duplicateMapKeyPolicy) {
                DuplicateMapKeyPolicy.KEEP_FIRST -> ORDER_KEY_DECODER_KEEP_FIRST
                DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> ORDER_KEY_DECODER_OVERWRITE_LAST
                else -> ORDER_KEY_DECODER_KEEP_ALL
            }
        val slice = segment.asSlice(offset, length)
        val parser =
            cachedOrderKeyParser?.also {
                it.rebindForSegmentSlice(slice, baseOffset = 0L, newInitialDepth = keyDepth, newConfig = orderDecoderCfg)
            } ?: fromSliceSpec(
                SliceParserSpec(segment = slice, baseOffset = 0L, initialDepth = keyDepth),
                config = orderDecoderCfg,
            ).also { cachedOrderKeyParser = it }
        val keyItem = parser.readRootFullSliceWithPendingTag(null)
        val encoderConfig =
            if (order == CanonicalSortOrder.CORE_DETERMINISTIC) {
                CORE_DETERMINISTIC_CANONICAL_NAN_KEY_CONFIG
            } else {
                LENGTH_FIRST_CANONICAL_NAN_KEY_CONFIG
            }
        return encodeCanonicalKeyToByteArray(keyItem, encoderConfig)
    }

    private fun rebindForPreviewSlice(
        seg: MemorySegment,
        keyDepth: Int,
    ) {
        closed = false
        initialSliceCapacity = seg.byteSize()
        initialDepth = keyDepth
        documentStartOffset = 0L
        window = seg
        windowPos = 0L
        windowLen = seg.byteSize()
        windowCommittedPos = 0L
        windowBaseOffset = 0L
        resetFrameAndTokenState(startOffset = 0L)
    }

    @JvmSynthetic
    internal fun rebindForSegmentSlice(
        seg: MemorySegment,
        baseOffset: Long,
        newInitialDepth: Int,
        newConfig: CborDecoderConfig,
    ) {
        check(pipeOrNull == null) { "rebindForSegmentSlice requires an in-memory slice parser" }
        if (config !== newConfig) {
            config = newConfig
            effectiveMaxDepth = minOf(newConfig.maxNestingDepth, newConfig.streamConstraints.maxNestingDepth).toLong()
            cachedPreviewConfig = null
            cachedPreviewParser = null
            cachedOrderKeyParser = null
        }
        val cap = seg.byteSize()
        closed = false
        initialSliceSegment = seg
        initialSliceBaseOffset = baseOffset
        initialSliceCapacity = cap
        initialDepth = newInitialDepth
        documentStartOffset = baseOffset
        window = seg
        windowPos = 0L
        windowLen = cap
        windowCommittedPos = 0L
        windowBaseOffset = baseOffset
        resetFrameAndTokenState(startOffset = baseOffset)
    }

    @JvmSynthetic
    internal fun releaseSliceReferences() {
        window = EMPTY_SEGMENT
        windowPos = 0L
        windowLen = 0L
        windowCommittedPos = 0L
        windowBaseOffset = 0L
        initialSliceSegment = EMPTY_SEGMENT
        initialSliceBaseOffset = 0L
        initialSliceCapacity = 0L
        initialDepth = 0
        documentStartOffset = 0L
        cachedPreviewParser?.releaseSliceReferences()
        cachedOrderKeyParser?.releaseSliceReferences()
        resetFrameAndTokenState(startOffset = 0L)
        if (framePool.size > MAX_RETAINED_FRAME_POOL_DEPTH) {
            framePool.subList(MAX_RETAINED_FRAME_POOL_DEPTH, framePool.size).clear()
            framePool.trimToSize()
        }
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

        var bignumTag: ULong = 0uL
        var tagCount: Int = 0
        var indefStringTotalBytes: Long = 0L
        var bignumTotalLen: Long = 0L
        var bignumSawFirstByte: Boolean = false
        var bignumLeadingZero: Boolean = false
        var semanticStackMark: Int = 0
        var countedInFullMapFrames: Boolean = false
        var registeredLazyWindow: Boolean = false

        var scalarStates: ByteArray? = null
        var strStates: ByteArray? = null
        var boundedKeys: BoundedKeyTable? = null

        private var mapState: MapFrameState? = null

        private fun requireMapState(): MapFrameState =
            mapState ?: MapFrameState(this, owner, context).also { mapState = it }

        val mapKeyTracking: MapKeyTracking
            get() = mapState?.mapKeyTracking ?: MapKeyTracking.NONE

        var keyActive: Boolean
            get() = mapState?.keyActive == true
            set(value) {
                if (value) {
                    requireMapState().keyActive = true
                } else {
                    mapState?.keyActive = false
                }
            }

        var capturingKey: Boolean
            get() = mapState?.capturingKey == true
            set(value) {
                if (value) {
                    requireMapState().capturingKey = true
                } else {
                    mapState?.capturingKey = false
                }
            }

        var capturingComplexSpool: Boolean
            get() = mapState?.capturingComplexSpool == true
            set(value) {
                if (value) {
                    requireMapState().capturingComplexSpool = true
                } else {
                    mapState?.capturingComplexSpool = false
                }
            }

        var capturingSemanticKey: Boolean
            get() = mapState?.capturingSemanticKey == true
            set(value) {
                if (value) {
                    requireMapState().capturingSemanticKey = true
                } else {
                    mapState?.capturingSemanticKey = false
                }
            }

        var keyStartOffset: Long
            get() = mapState?.keyStartOffset ?: 0L
            set(value) {
                requireMapState().keyStartOffset = value
            }

        var keyFirstByte: Int
            get() = mapState?.keyFirstByte ?: 0
            set(value) {
                requireMapState().keyFirstByte = value
            }

        fun disableDuplicateKeyTrackingForTreeBuild() {
            mapState?.disableDuplicateKeyTrackingForTreeBuild()
        }

        fun reset(
            major: Int,
            startOffset: Long,
            indefinite: Boolean,
            remaining: Long,
            bignumTag: ULong,
            tagCount: Int,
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
            this.tagCount = tagCount
            this.indefStringTotalBytes = 0L
            this.bignumTotalLen = 0L
            this.bignumSawFirstByte = false
            this.bignumLeadingZero = false
            if (major == 5) {
                requireMapState().reset(mapKeyTracking, maxTrackedMapKeys)
            } else {
                mapState?.resetUnused()
            }
        }

        fun resetPooledStateOnParserReset() {
            context.clearEntryKeyName()
            mapState?.resetPooledStateOnParserReset()
        }

        fun clearPendingKeyPreview() {
            context.clearEntryKeyName()
            mapState?.clearPendingKeyPreview()
        }

        fun setScalarKey(
            kind: Int,
            rawBits: Long,
            eqBits: Long,
        ) {
            requireMapState().setScalarKey(kind, rawBits, eqBits)
        }

        fun beginUntaggedStringKey(
            major: Int,
            indefinite: Boolean,
        ) {
            requireMapState().beginUntaggedStringKey(major, indefinite)
        }

        fun setDefiniteStringKeyDeclaredLen(declaredLen: Long) {
            mapState?.setDefiniteStringKeyDeclaredLen(declaredLen)
        }

        fun onStringKeyPayload(
            seg: MemorySegment,
            offset: Long,
            length: Long,
            isInMemorySlice: Boolean,
        ) {
            mapState?.onStringKeyPayload(seg, offset, length, isInMemorySlice)
        }

        fun finalizeStringKey(suppressError: Boolean) {
            mapState?.finalizeStringKey(suppressError)
        }

        fun beginComplexKey() {
            requireMapState().beginComplexKey()
        }

        fun beginLazyWindowKey(
            seg: MemorySegment,
            pos: Long,
        ) {
            requireMapState().beginLazyWindowKey(seg, pos)
        }

        fun beginSharedComplexSpool(spoolStart: Int) {
            requireMapState().beginSharedComplexSpool(spoolStart)
        }

        fun armKeyByteCapture(captureOrderSpool: Boolean) {
            requireMapState().armKeyByteCapture(captureOrderSpool)
        }

        fun appendKeySliceAndCheckDisarm(
            seg: MemorySegment,
            offset: Long,
            length: Long,
        ): Boolean = mapState?.appendKeySliceAndCheckDisarm(seg, offset, length) == true

        fun endKeyCapture(
            seg: MemorySegment,
            pos: Long,
            streamEndOffset: Long,
            suppressError: Boolean,
        ) {
            mapState?.endKeyCapture(seg, pos, streamEndOffset, suppressError)
        }

        fun detachLazyKeyBeforeWindowRelease(currentWinPos: Long): Boolean =
            mapState?.detachLazyKeyBeforeWindowRelease(currentWinPos) == true

        fun finalizeSemanticKey(
            h0: Long,
            h1: Long,
        ) {
            mapState?.finalizeSemanticKey(h0, h1)
        }

        fun checkAndAdvanceKeyOrder(
            window: MemorySegment,
            isInMemorySlice: Boolean,
            order: CanonicalSortOrder,
        ): Boolean = mapState?.checkAndAdvanceKeyOrder(window, isInMemorySlice, order) == true

        fun recordTrackedKey(window: MemorySegment): Boolean =
            mapState?.recordTrackedKey(window) ?: true

        fun resolveCompletedKeyNameOrNull(window: MemorySegment): String? =
            mapState?.resolveCompletedKeyNameOrNull(window)

        fun appendMapValuePathSegment(
            sb: StringBuilder,
            window: MemorySegment,
        ) {
            val ms = mapState
            if (ms != null) {
                ms.appendMapValuePathSegment(sb, window)
            } else {
                sb.append("[key@0(0B)]")
            }
        }

        fun previewCurrentKeySafe(window: MemorySegment): String =
            mapState?.previewCurrentKeySafe(window) ?: "key@0(0B)"
    }

    private class MapFrameState(
        val frame: ParserFrame,
        val owner: CborParser,
        val context: CborReadContext,
    ) {
        var mapKeyTracking: MapKeyTracking = MapKeyTracking.NONE
        var maxTrackedMapKeys: Int = 4096

        inline val inValue: Boolean
            get() = context.inValue

        // Active map key state (lazily allocated and pooled per nesting depth)
        var keyActive: Boolean = false
        var capturingKey: Boolean = false
        var capturingComplexSpool: Boolean = false
        var capturingSemanticKey: Boolean = false
        var keyStartOffset: Long = 0L
        var keyFirstByte: Int = 0

        private var curKeyKind: Int = KEY_NONE
        private var curScalarRawBits: Long = 0L
        private var curScalarEqBits: Long = 0L

        // Untagged string key state
        private var curStrIndefinite: Boolean = false
        private var curStrDeclaredLen: Long = -1L
        private var curStrTotalBytes: Long = 0L
        private var curStrChunkCount: Int = 0
        private var curStrInSlice: Boolean = false
        private var curStrInArena: Boolean = false
        private var curStrOffset: Long = 0L
        private var curStrArenaStart: Int = 0
        private var curStrHashAcc: Long = 0L
        private var curStrHashTail: Long = 0L
        private var curStrHashTailLen: Int = 0
        private var curStrFinalHash: Long = 0L
        private var lazyPayloadSeg: MemorySegment? = null
        private var lazyPayloadStart: Long = 0L
        private var lazyPayloadLen: Long = 0L

        // Complex / pipe-straddling / canonical-order capture state
        private var hasComplexSpool: Boolean = false
        private var captureOrderToSpool: Boolean = false
        private var captureStraddlingPrefix: Boolean = false
        private var curComplexSpoolStart: Int = 0
        private var curComplexSpoolLen: Int = 0
        private var keyPreviewPrefix: ByteArray? = null
        private var keyPreviewPrefixLen: Int = 0
        private var keyTotalBytes: Long = 0L
        private var cachedKeyItem: CborDataItem? = null

        // Lazy zero-copy window key coordinates (for complex keys & slice mapOrderValidation)
        private var lazyKeySeg: MemorySegment? = null
        private var lazyKeyStart: Long = -1L
        private var lazyKeyEnd: Long = -1L

        // Canonical map-key order state (zero-copy slice coordinates on in-memory slices, swapped spools on pipes)
        private var hasPrevKey: Boolean = false
        private var prevKeySliceStart: Long = -1L
        private var prevKeySliceEnd: Long = -1L
        private var prevOrderSpool: ByteSpool? = null
        private var curOrderSpool: ByteSpool? = null
        private var prevCanonicalKeyBytes: ByteArray? = null

        // MapKeyTracking.FULL pooled open-addressed scalar, string, and 128-bit complex tables + string byte arena
        private inline var scalarStates: ByteArray?
            get() = frame.scalarStates
            set(value) {
                frame.scalarStates = value
            }
        private var scalarBits: LongArray? = null
        private var scalarCount: Int = 0

        private inline var strStates: ByteArray?
            get() = frame.strStates
            set(value) {
                frame.strStates = value
            }
        private var strHashes: LongArray? = null
        private var strOffsets: LongArray? = null
        private var strLengths: LongArray? = null
        private var strCount: Int = 0

        private var mapArena: ByteSpool? = null

        private var complexStates: ByteArray? = null
        private var complexH0: LongArray? = null
        private var complexH1: LongArray? = null
        private var complexOffsets: LongArray? = null
        private var complexLengths: LongArray? = null
        private var complexDecodedItems: Array<CborDataItem?>? = null
        private var complexCount: Int = 0

        // 128-bit semantic key digest + MapKeyTracking.BOUNDED pooled primitive open-addressed LRU table
        private var curBoundedH0: Long = 0L
        private var curBoundedH1: Long = 0L
        private var hasBoundedHash: Boolean = false
        private inline var boundedKeys: BoundedKeyTable?
            get() = frame.boundedKeys
            set(value) {
                frame.boundedKeys = value
            }

        fun disableDuplicateKeyTrackingForTreeBuild() {
            mapKeyTracking = MapKeyTracking.NONE
        }

        fun reset(
            mapKeyTracking: MapKeyTracking,
            maxTrackedMapKeys: Int,
        ) {
            this.mapKeyTracking = mapKeyTracking
            this.maxTrackedMapKeys = maxTrackedMapKeys
            this.keyActive = false
            this.capturingKey = false
            this.capturingComplexSpool = false
            this.capturingSemanticKey = false
            this.keyStartOffset = 0L
            this.keyFirstByte = 0
            this.hasPrevKey = false
            this.prevKeySliceStart = -1L
            this.prevKeySliceEnd = -1L
            this.prevCanonicalKeyBytes = null
            resetEntryKeyPreviewFields()
            releaseOrClearPooledTables()
            if (mapKeyTracking == MapKeyTracking.BOUNDED && maxTrackedMapKeys > 0) {
                val bk = boundedKeys ?: BoundedKeyTable().also { boundedKeys = it }
                bk.reset(maxTrackedMapKeys)
            }
        }

        fun resetUnused() {
            if (
                keyActive ||
                capturingKey ||
                capturingComplexSpool ||
                capturingSemanticKey ||
                lazyPayloadSeg != null ||
                lazyKeySeg != null ||
                cachedKeyItem != null
            ) {
                keyActive = false
                capturingKey = false
                capturingComplexSpool = false
                capturingSemanticKey = false
                lazyPayloadSeg = null
                lazyKeySeg = null
                cachedKeyItem = null
            }
        }

        fun resetPooledStateOnParserReset() {
            keyActive = false
            capturingKey = false
            capturingComplexSpool = false
            capturingSemanticKey = false
            hasPrevKey = false
            prevKeySliceStart = -1L
            prevKeySliceEnd = -1L
            prevCanonicalKeyBytes = null
            resetEntryKeyPreviewFields()
            releaseOrClearPooledTables()
        }

        fun clearPendingKeyPreview() {
            resetEntryKeyPreviewFields()
            curOrderSpool?.reset()
        }

        private fun releaseOrClearPooledTables() {
            val scStates = scalarStates
            if (scStates != null) {
                if (scStates.size > MAX_RETAINED_TABLE_CAPACITY) {
                    scalarStates = null
                    scalarBits = null
                } else if (scalarCount > 0) {
                    scStates.fill(0)
                }
                scalarCount = 0
            }
            val sStates = strStates
            if (sStates != null) {
                if (sStates.size > MAX_RETAINED_TABLE_CAPACITY) {
                    strStates = null
                    strHashes = null
                    strOffsets = null
                    strLengths = null
                } else if (strCount > 0) {
                    sStates.fill(0)
                }
                strCount = 0
            }
            val arena = mapArena
            if (arena != null) {
                if (arena.buffer.size > MAX_RETAINED_ARENA_BYTES) {
                    mapArena = null
                } else {
                    arena.reset()
                }
            }
            val cStates = complexStates
            if (cStates != null) {
                if (cStates.size > MAX_RETAINED_TABLE_CAPACITY) {
                    complexStates = null
                    complexH0 = null
                    complexH1 = null
                    complexOffsets = null
                    complexLengths = null
                    complexDecodedItems = null
                } else if (complexCount > 0) {
                    cStates.fill(0)
                    complexDecodedItems?.fill(null)
                }
                complexCount = 0
            }
            val bk = boundedKeys
            if (bk != null) {
                bk.reset(maxTrackedMapKeys)
            }
            val pos = prevOrderSpool
            if (pos != null) {
                if (pos.buffer.size > MAX_RETAINED_ARENA_BYTES) prevOrderSpool = null else pos.reset()
            }
            val cos = curOrderSpool
            if (cos != null) {
                if (cos.buffer.size > MAX_RETAINED_ARENA_BYTES) curOrderSpool = null else cos.reset()
            }
        }

        private fun resetEntryKeyPreviewFields() {
            curKeyKind = KEY_NONE
            curScalarRawBits = 0L
            curScalarEqBits = 0L
            curStrIndefinite = false
            curStrDeclaredLen = -1L
            curStrTotalBytes = 0L
            curStrChunkCount = 0
            curStrInSlice = false
            curStrInArena = false
            curStrOffset = 0L
            curStrArenaStart = 0
            curStrHashTail = 0L
            curStrHashTailLen = 0
            curStrFinalHash = 0L
            lazyPayloadSeg = null
            lazyPayloadStart = 0L
            lazyPayloadLen = 0L
            hasComplexSpool = false
            captureOrderToSpool = false
            captureStraddlingPrefix = false
            curComplexSpoolStart = 0
            curComplexSpoolLen = 0
            keyPreviewPrefixLen = 0
            keyTotalBytes = 0L
            cachedKeyItem = null
            hasBoundedHash = false
            lazyKeySeg = null
            lazyKeyStart = -1L
            lazyKeyEnd = -1L
        }

        fun setScalarKey(
            kind: Int,
            rawBits: Long,
            eqBits: Long,
        ) {
            curKeyKind = kind
            curScalarRawBits = rawBits
            curScalarEqBits = eqBits
        }

        fun beginUntaggedStringKey(
            major: Int,
            indefinite: Boolean,
        ) {
            curKeyKind = if (major == 2) KEY_BYTES else KEY_TEXT
            curStrIndefinite = indefinite
            curStrDeclaredLen = -1L
            curStrTotalBytes = 0L
            curStrChunkCount = 0
            curStrInSlice = false
            curStrInArena = false
            curStrOffset = 0L
            if (mapKeyTracking == MapKeyTracking.FULL) {
                curStrHashAcc = STR_HASH_SEED xor (major.toLong() * HASH_P0)
                curStrHashTail = 0L
                curStrHashTailLen = 0
            }
        }

        fun setDefiniteStringKeyDeclaredLen(declaredLen: Long) {
            if (!curStrIndefinite && curStrDeclaredLen < 0L) {
                curStrDeclaredLen = declaredLen
            }
        }

        fun onStringKeyPayload(
            seg: MemorySegment,
            offset: Long,
            length: Long,
            isInMemorySlice: Boolean,
        ) {
            if (length <= 0L) return
            if (mapKeyTracking == MapKeyTracking.FULL) {
                if (isInMemorySlice && !curStrIndefinite && curStrChunkCount == 0 && length == curStrDeclaredLen) {
                    curStrInSlice = true
                    curStrOffset = offset
                    curStrTotalBytes = length
                    curStrChunkCount = 1
                    curStrFinalHash = hashStringSlice64(curKeyKind, seg, offset, length)
                    return
                }
                val arena = mapArena ?: ByteSpool(64).also { mapArena = it }
                if (!curStrInArena) {
                    curStrInArena = true
                    curStrArenaStart = arena.size
                }
                arena.appendSegment(seg, offset, length)
                updateStreamingHash64(seg, offset, length)
            } else {
                if (!curStrIndefinite && curStrChunkCount == 0 && length == curStrDeclaredLen) {
                    lazyPayloadSeg = seg
                    lazyPayloadStart = offset
                    lazyPayloadLen = length
                    curStrTotalBytes = length
                    curStrChunkCount = 1
                    if (!isInMemorySlice) {
                        owner.registerLazyWindowFrame(frame)
                    }
                    return
                }
                val lpSeg = lazyPayloadSeg
                if (lpSeg != null) {
                    val toCopyFirst = minOf(lazyPayloadLen, MAX_PREVIEW_CAPTURE_BYTES.toLong()).toInt()
                    val prefix = keyPreviewPrefix ?: ByteArray(MAX_PREVIEW_CAPTURE_BYTES).also { keyPreviewPrefix = it }
                    MemorySegment.copy(lpSeg, ValueLayout.JAVA_BYTE, lazyPayloadStart, prefix, 0, toCopyFirst)
                    keyPreviewPrefixLen = toCopyFirst
                    lazyPayloadSeg = null
                }
                val prefix = keyPreviewPrefix ?: ByteArray(MAX_PREVIEW_CAPTURE_BYTES).also { keyPreviewPrefix = it }
                if (keyPreviewPrefixLen < prefix.size) {
                    val toCopy = minOf(length, (prefix.size - keyPreviewPrefixLen).toLong()).toInt()
                    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset, prefix, keyPreviewPrefixLen, toCopy)
                    keyPreviewPrefixLen += toCopy
                }
            }
            curStrTotalBytes += length
            curStrChunkCount++
        }

        fun finalizeStringKey(suppressError: Boolean) {
            if (suppressError) {
                if (curStrInArena) {
                    mapArena?.truncate(curStrArenaStart)
                    curStrInArena = false
                }
                return
            }
            keyTotalBytes = curStrTotalBytes
            if (mapKeyTracking == MapKeyTracking.FULL && !curStrInSlice) {
                curStrFinalHash = finishStreamingHash64(curStrHashAcc, curStrHashTail, curStrHashTailLen, curStrTotalBytes)
            }
        }

        fun beginComplexKey() {
            curKeyKind = KEY_COMPLEX
        }

        fun beginLazyWindowKey(
            seg: MemorySegment,
            pos: Long,
        ) {
            lazyKeySeg = seg
            lazyKeyStart = pos
            lazyKeyEnd = -1L
            if (!owner.isInMemorySlice) {
                owner.registerLazyWindowFrame(frame)
            }
        }

        fun beginSharedComplexSpool(spoolStart: Int) {
            hasComplexSpool = true
            curComplexSpoolStart = spoolStart
            curComplexSpoolLen = 0
        }

        fun armKeyByteCapture(captureOrderSpool: Boolean) {
            capturingKey = true
            captureOrderToSpool = captureOrderSpool
            captureStraddlingPrefix = false
            if (captureOrderSpool) {
                val spool = curOrderSpool ?: ByteSpool(32).also { curOrderSpool = it }
                spool.reset()
            }
        }

        fun appendKeySliceAndCheckDisarm(
            seg: MemorySegment,
            offset: Long,
            length: Long,
        ): Boolean {
            if (length <= 0L) return false
            keyTotalBytes += length
            if (captureOrderToSpool) {
                curOrderSpool!!.appendSegment(seg, offset, length)
            }
            if (captureStraddlingPrefix || !captureOrderToSpool) {
                val prefixBuf = keyPreviewPrefix ?: ByteArray(MAX_PREVIEW_CAPTURE_BYTES).also { keyPreviewPrefix = it }
                if (keyPreviewPrefixLen < prefixBuf.size) {
                    val toCopy = minOf(length, (prefixBuf.size - keyPreviewPrefixLen).toLong()).toInt()
                    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset, prefixBuf, keyPreviewPrefixLen, toCopy)
                    keyPreviewPrefixLen += toCopy
                }
                if (keyPreviewPrefixLen >= prefixBuf.size) {
                    captureStraddlingPrefix = false
                    if (!captureOrderToSpool) {
                        return true
                    }
                }
            }
            return false
        }

        fun endKeyCapture(
            seg: MemorySegment,
            pos: Long,
            streamEndOffset: Long,
            suppressError: Boolean,
        ) {
            if (suppressError) {
                lazyKeySeg = null
                lazyKeyStart = -1L
                lazyKeyEnd = -1L
                curOrderSpool?.reset()
                curKeyKind = KEY_NONE
                hasBoundedHash = false
            } else if (lazyKeySeg === seg && lazyKeyStart >= 0L && pos >= lazyKeyStart) {
                lazyKeyEnd = pos
                keyTotalBytes = pos - lazyKeyStart
            } else {
                if (lazyKeySeg != null) {
                    lazyKeySeg = null
                    lazyKeyStart = -1L
                    lazyKeyEnd = -1L
                }
                if (!suppressError && curKeyKind == KEY_COMPLEX) {
                    keyTotalBytes = (streamEndOffset - keyStartOffset).coerceAtLeast(0L)
                }
            }
            if (hasComplexSpool) {
                val spool = owner.sharedComplexKeySpool
                if (suppressError) {
                    if (spool != null && owner.activeComplexSpoolCaptures == 0) {
                        spool.truncate(curComplexSpoolStart)
                    }
                    curComplexSpoolLen = 0
                    hasComplexSpool = false
                } else if (spool != null) {
                    curComplexSpoolLen = spool.size - curComplexSpoolStart
                    keyTotalBytes = curComplexSpoolLen.toLong()
                }
            }
            captureOrderToSpool = false
            captureStraddlingPrefix = false
        }

        /**
         * Detaches any in-window lazy preview bytes before the pipe window is released.
         * Returns `true` if a short complex key is currently mid-capture across a pipe refill
         * and needs `appendKeySliceAndCheckDisarm` armed for up to `MAX_PREVIEW_CAPTURE_BYTES`.
         */
        fun detachLazyKeyBeforeWindowRelease(currentWinPos: Long): Boolean {
            val lpSeg = lazyPayloadSeg
            if (lpSeg != null) {
                val toCopy = minOf(lazyPayloadLen, MAX_PREVIEW_CAPTURE_BYTES.toLong()).toInt()
                if (toCopy > 0) {
                    val prefix = keyPreviewPrefix ?: ByteArray(MAX_PREVIEW_CAPTURE_BYTES).also { keyPreviewPrefix = it }
                    MemorySegment.copy(lpSeg, ValueLayout.JAVA_BYTE, lazyPayloadStart, prefix, 0, toCopy)
                    keyPreviewPrefixLen = toCopy
                }
                lazyPayloadSeg = null
            }

            val seg = lazyKeySeg ?: return false
            val start = lazyKeyStart
            val end = lazyKeyEnd
            lazyKeySeg = null
            lazyKeyStart = -1L
            lazyKeyEnd = -1L
            if (start >= 0L && end > start) {
                if (end - start <= MAX_PREVIEW_CAPTURE_BYTES.toLong()) {
                    val len = (end - start).toInt()
                    val prefix = keyPreviewPrefix ?: ByteArray(MAX_PREVIEW_CAPTURE_BYTES).also { keyPreviewPrefix = it }
                    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, start, prefix, 0, len)
                    keyPreviewPrefixLen = len
                    keyTotalBytes = len.toLong()
                }
                return false
            }
            if (keyActive && start >= 0L && currentWinPos >= start) {
                val avail = currentWinPos - start
                keyTotalBytes = avail
                if (avail > MAX_PREVIEW_CAPTURE_BYTES.toLong()) {
                    return false
                }
                val toCopy = avail.toInt()
                if (toCopy > 0) {
                    val prefix = keyPreviewPrefix ?: ByteArray(MAX_PREVIEW_CAPTURE_BYTES).also { keyPreviewPrefix = it }
                    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, start, prefix, 0, toCopy)
                    keyPreviewPrefixLen = toCopy
                }
                if (toCopy >= MAX_PREVIEW_CAPTURE_BYTES) {
                    return false
                }
                captureStraddlingPrefix = true
                return true
            }
            return false
        }

        fun finalizeSemanticKey(
            h0: Long,
            h1: Long,
        ) {
            curBoundedH0 = h0
            curBoundedH1 = h1
            hasBoundedHash = true
        }

        fun checkAndAdvanceKeyOrder(
            window: MemorySegment,
            isInMemorySlice: Boolean,
            order: CanonicalSortOrder,
        ): Boolean {
            if (!owner.canCompareRawKeyBytesDirectly()) {
                val keyDepth = owner.initialDepth + context.nestingDepth
                val curCanonical =
                    if (isInMemorySlice) {
                        val curStart = lazyKeyStart
                        val curEnd = lazyKeyEnd
                        owner.canonicalizeCapturedKeyBytes(window, curStart, curEnd - curStart, keyDepth, order)
                    } else {
                        val cur = curOrderSpool!!
                        val bytes =
                            owner.canonicalizeCapturedKeyBytes(
                                MemorySegment.ofArray(cur.buffer),
                                0L,
                                cur.size.toLong(),
                                keyDepth,
                                order,
                            )
                        cur.reset()
                        bytes
                    }
                val prevCanonical = prevCanonicalKeyBytes
                val outOfOrder =
                    hasPrevKey &&
                        prevCanonical != null &&
                        compareEncodedBytes(prevCanonical, curCanonical, order) >= 0
                prevCanonicalKeyBytes = curCanonical
                hasPrevKey = true
                return outOfOrder
            }
            if (isInMemorySlice) {
                val curStart = lazyKeyStart
                val curEnd = lazyKeyEnd
                val outOfOrder =
                    hasPrevKey &&
                        compareEncodedSlices(
                            window,
                            prevKeySliceStart,
                            prevKeySliceEnd,
                            curStart,
                            curEnd,
                            order,
                        ) >= 0
                prevKeySliceStart = curStart
                prevKeySliceEnd = curEnd
                hasPrevKey = true
                return outOfOrder
            }
            val cur = curOrderSpool!!
            var outOfOrder = false
            if (hasPrevKey) {
                val prev = prevOrderSpool!!
                val prevSeg = MemorySegment.ofArray(prev.buffer)
                val curSeg = MemorySegment.ofArray(cur.buffer)
                outOfOrder =
                    compareEncodedSlices(
                        prevSeg,
                        0L,
                        prev.size.toLong(),
                        curSeg,
                        0L,
                        cur.size.toLong(),
                        order,
                    ) >= 0
            }
            val nextCur = prevOrderSpool ?: ByteSpool(32)
            nextCur.reset()
            prevOrderSpool = cur
            curOrderSpool = nextCur
            hasPrevKey = true
            return outOfOrder
        }

        fun recordTrackedKey(window: MemorySegment): Boolean =
            when (mapKeyTracking) {
                MapKeyTracking.FULL -> recordFullKey(window)
                MapKeyTracking.BOUNDED -> {
                    if (!hasBoundedHash || maxTrackedMapKeys <= 0) {
                        true
                    } else {
                        val bk =
                            boundedKeys ?: BoundedKeyTable().also {
                                it.reset(maxTrackedMapKeys)
                                boundedKeys = it
                            }
                        bk.putIfNotPresent(curBoundedH0, curBoundedH1)
                    }
                }
                MapKeyTracking.NONE -> true
            }

        private fun recordFullKey(window: MemorySegment): Boolean =
            when (curKeyKind) {
                KEY_UINT, KEY_NINT, KEY_SIMPLE, KEY_FLOAT -> recordFullScalarKey(curKeyKind.toByte(), curScalarEqBits)
                KEY_BYTES, KEY_TEXT -> recordFullStringKey(window)
                KEY_COMPLEX -> recordFullComplexKey(window)
                else -> true
            }

        private fun recordFullComplexKey(window: MemorySegment): Boolean {
            if (!hasBoundedHash) return true
            val h0 = curBoundedH0
            val h1 = curBoundedH1
            val encodedOff: Long
            val len: Long
            val lSeg = lazyKeySeg
            if (lSeg === window && lazyKeyStart >= 0L && lazyKeyEnd >= lazyKeyStart) {
                encodedOff = lazyKeyStart
                len = lazyKeyEnd - lazyKeyStart
            } else if (hasComplexSpool) {
                encodedOff = -(curComplexSpoolStart.toLong() + 1L)
                len = curComplexSpoolLen.toLong()
            } else {
                return true
            }

            var states = complexStates
            var h0Arr = complexH0
            var h1Arr = complexH1
            var offsets = complexOffsets
            var lengths = complexLengths
            if (states == null || h0Arr == null || h1Arr == null || offsets == null || lengths == null) {
                states = ByteArray(16)
                h0Arr = LongArray(16)
                h1Arr = LongArray(16)
                offsets = LongArray(16)
                lengths = LongArray(16)
                complexStates = states
                complexH0 = h0Arr
                complexH1 = h1Arr
                complexOffsets = offsets
                complexLengths = lengths
            } else if ((complexCount + 1) * 4 >= states.size * 3) {
                val newCap = states.size * 2
                val newStates = ByteArray(newCap)
                val newH0 = LongArray(newCap)
                val newH1 = LongArray(newCap)
                val newOffsets = LongArray(newCap)
                val newLengths = LongArray(newCap)
                val oldDecoded = complexDecodedItems
                val newDecoded = if (oldDecoded != null) arrayOfNulls<CborDataItem>(newCap) else null
                val newMask = newCap - 1
                for (i in states.indices) {
                    if (states[i].toInt() != 0) {
                        val eh0 = h0Arr[i]
                        val eh1 = h1Arr[i]
                        var slot = mixBoundedSlot(eh0, eh1) and newMask
                        while (newStates[slot].toInt() != 0) {
                            slot = (slot + 1) and newMask
                        }
                        newStates[slot] = 1
                        newH0[slot] = eh0
                        newH1[slot] = eh1
                        newOffsets[slot] = offsets[i]
                        newLengths[slot] = lengths[i]
                        if (newDecoded != null) {
                            newDecoded[slot] = oldDecoded!![i]
                        }
                    }
                }
                states = newStates
                h0Arr = newH0
                h1Arr = newH1
                offsets = newOffsets
                lengths = newLengths
                complexStates = newStates
                complexH0 = newH0
                complexH1 = newH1
                complexOffsets = newOffsets
                complexLengths = newLengths
                complexDecodedItems = newDecoded
            }

            val mask = states.size - 1
            var idx = mixBoundedSlot(h0, h1) and mask
            while (true) {
                if (states[idx].toInt() == 0) {
                    states[idx] = 1
                    h0Arr[idx] = h0
                    h1Arr[idx] = h1
                    offsets[idx] = encodedOff
                    lengths[idx] = len
                    complexCount++
                    return true
                }
                if (h0Arr[idx] == h0 && h1Arr[idx] == h1) {
                    if (lengths[idx] == len && complexWireEquals(window, offsets[idx], encodedOff, len)) {
                        return false
                    }
                    val curItem = tryDecodeComplexItemSafe(window) ?: return true
                    val existingItem = decodeComplexSlotSafe(window, states.size, idx, offsets[idx], lengths[idx]) ?: return true
                    if (existingItem == curItem) {
                        return false
                    }
                }
                idx = (idx + 1) and mask
            }
        }

        private fun complexWireEquals(
            window: MemorySegment,
            existingOff: Long,
            curOff: Long,
            len: Long,
        ): Boolean {
            if (len == 0L) return true
            if (existingOff >= 0L && curOff >= 0L) {
                return existingOff == curOff ||
                    MemorySegment.mismatch(window, existingOff, existingOff + len, window, curOff, curOff + len) < 0L
            }
            val spoolBuf = owner.sharedComplexKeySpool?.buffer ?: return false
            if (existingOff < 0L && curOff < 0L) {
                val aOff = (-existingOff - 1L).toInt()
                val bOff = (-curOff - 1L).toInt()
                val intLen = len.toInt()
                return Arrays.mismatch(spoolBuf, aOff, aOff + intLen, spoolBuf, bOff, bOff + intLen) < 0
            }
            val spoolSeg = MemorySegment.ofArray(spoolBuf)
            return if (existingOff >= 0L) {
                val bOff = -curOff - 1L
                MemorySegment.mismatch(window, existingOff, existingOff + len, spoolSeg, bOff, bOff + len) < 0L
            } else {
                val aOff = -existingOff - 1L
                MemorySegment.mismatch(spoolSeg, aOff, aOff + len, window, curOff, curOff + len) < 0L
            }
        }

        private fun decodeComplexSlotSafe(
            window: MemorySegment,
            tableCap: Int,
            slot: Int,
            encodedOff: Long,
            len: Long,
        ): CborDataItem? {
            var decodedArr = complexDecodedItems
            if (decodedArr != null) {
                decodedArr[slot]?.let { return it }
            }
            val keyDepth = owner.initialDepth + context.nestingDepth
            val decoded =
                try {
                    if (encodedOff >= 0L) {
                        owner.decodePreviewKeySegment(window, encodedOff, len, keyDepth)
                    } else {
                        val spoolBuf = owner.sharedComplexKeySpool?.buffer ?: return null
                        owner.decodePreviewKeySegment(MemorySegment.ofArray(spoolBuf), -encodedOff - 1L, len, keyDepth)
                    }
                } catch (_: CborException) {
                    return null
                }
            if (decodedArr == null) {
                decodedArr = arrayOfNulls(tableCap)
                complexDecodedItems = decodedArr
            }
            decodedArr[slot] = decoded
            return decoded
        }

        private fun recordFullScalarKey(
            targetState: Byte,
            eqBits: Long,
        ): Boolean {
            var states = scalarStates
            var bits = scalarBits
            if (states == null || bits == null) {
                states = ByteArray(16)
                bits = LongArray(16)
                scalarStates = states
                scalarBits = bits
            } else if ((scalarCount + 1) * 4 >= states.size * 3) {
                val newCap = states.size * 2
                val newStates = ByteArray(newCap)
                val newBits = LongArray(newCap)
                val newMask = newCap - 1
                for (i in states.indices) {
                    val st = states[i]
                    if (st.toInt() != 0) {
                        val b = bits[i]
                        var slot = mixScalarSlot(st, b) and newMask
                        while (newStates[slot].toInt() != 0) {
                            slot = (slot + 1) and newMask
                        }
                        newStates[slot] = st
                        newBits[slot] = b
                    }
                }
                states = newStates
                bits = newBits
                scalarStates = newStates
                scalarBits = newBits
            }

            val mask = states.size - 1
            var idx = mixScalarSlot(targetState, eqBits) and mask
            while (true) {
                val st = states[idx]
                if (st.toInt() == 0) {
                    states[idx] = targetState
                    bits[idx] = eqBits
                    scalarCount++
                    return true
                }
                if (st == targetState && bits[idx] == eqBits) {
                    return false
                }
                idx = (idx + 1) and mask
            }
        }

        private fun recordFullStringKey(window: MemorySegment): Boolean {
            val targetState: Byte = if (curKeyKind == KEY_BYTES) 2 else 3
            val h = curStrFinalHash
            val len = curStrTotalBytes
            val encodedOff = if (curStrInSlice) curStrOffset else -(curStrArenaStart.toLong() + 1L)

            var states = strStates
            var hashes = strHashes
            var offsets = strOffsets
            var lengths = strLengths
            if (states == null || hashes == null || offsets == null || lengths == null) {
                states = ByteArray(16)
                hashes = LongArray(16)
                offsets = LongArray(16)
                lengths = LongArray(16)
                strStates = states
                strHashes = hashes
                strOffsets = offsets
                strLengths = lengths
            } else if ((strCount + 1) * 4 >= states.size * 3) {
                val newCap = states.size * 2
                val newStates = ByteArray(newCap)
                val newHashes = LongArray(newCap)
                val newOffsets = LongArray(newCap)
                val newLengths = LongArray(newCap)
                val newMask = newCap - 1
                for (i in states.indices) {
                    val st = states[i]
                    if (st.toInt() != 0) {
                        val eh = hashes[i]
                        var slot = mixHashToSlot(eh) and newMask
                        while (newStates[slot].toInt() != 0) {
                            slot = (slot + 1) and newMask
                        }
                        newStates[slot] = st
                        newHashes[slot] = eh
                        newOffsets[slot] = offsets[i]
                        newLengths[slot] = lengths[i]
                    }
                }
                states = newStates
                hashes = newHashes
                offsets = newOffsets
                lengths = newLengths
                strStates = newStates
                strHashes = newHashes
                strOffsets = newOffsets
                strLengths = newLengths
            }

            val mask = states.size - 1
            var idx = mixHashToSlot(h) and mask
            while (true) {
                val st = states[idx]
                if (st.toInt() == 0) {
                    states[idx] = targetState
                    hashes[idx] = h
                    offsets[idx] = encodedOff
                    lengths[idx] = len
                    strCount++
                    return true
                }
                if (st == targetState && hashes[idx] == h && lengths[idx] == len &&
                    stringPayloadEquals(window, offsets[idx], encodedOff, len)
                ) {
                    return false
                }
                idx = (idx + 1) and mask
            }
        }

        private fun stringPayloadEquals(
            window: MemorySegment,
            existingOff: Long,
            curOff: Long,
            len: Long,
        ): Boolean {
            if (len == 0L) return true
            if (existingOff >= 0L && curOff >= 0L) {
                return existingOff == curOff ||
                    MemorySegment.mismatch(window, existingOff, existingOff + len, window, curOff, curOff + len) < 0L
            }
            val arenaBuf = mapArena!!.buffer
            if (existingOff < 0L && curOff < 0L) {
                val aOff = (-existingOff - 1L).toInt()
                val bOff = (-curOff - 1L).toInt()
                val intLen = len.toInt()
                return Arrays.mismatch(arenaBuf, aOff, aOff + intLen, arenaBuf, bOff, bOff + intLen) < 0
            }
            val arenaSeg = MemorySegment.ofArray(arenaBuf)
            return if (existingOff >= 0L) {
                val bOff = -curOff - 1L
                MemorySegment.mismatch(window, existingOff, existingOff + len, arenaSeg, bOff, bOff + len) < 0L
            } else {
                val aOff = -existingOff - 1L
                MemorySegment.mismatch(arenaSeg, aOff, aOff + len, window, curOff, curOff + len) < 0L
            }
        }

        private fun updateStreamingHash64(
            seg: MemorySegment,
            offset: Long,
            length: Long,
        ) {
            var pos = offset
            var rem = length
            if (curStrHashTailLen > 0) {
                while (curStrHashTailLen < 8 && rem > 0L) {
                    val b = seg.get(ValueLayout.JAVA_BYTE, pos++).toLong() and 0xffL
                    curStrHashTail = curStrHashTail or (b shl (curStrHashTailLen * 8))
                    curStrHashTailLen++
                    rem--
                }
                if (curStrHashTailLen == 8) {
                    curStrHashAcc = mixWord64(curStrHashAcc, curStrHashTail)
                    curStrHashTail = 0L
                    curStrHashTailLen = 0
                }
            }
            while (rem >= 8L) {
                val word = seg.get(LONG_LE_UNALIGNED, pos)
                curStrHashAcc = mixWord64(curStrHashAcc, word)
                pos += 8L
                rem -= 8L
            }
            while (rem > 0L) {
                val b = seg.get(ValueLayout.JAVA_BYTE, pos++).toLong() and 0xffL
                curStrHashTail = curStrHashTail or (b shl (curStrHashTailLen * 8))
                curStrHashTailLen++
                rem--
            }
        }

        private fun tryDecodeComplexItem(window: MemorySegment): CborDataItem? {
            cachedKeyItem?.let { return it }
            if (curKeyKind != KEY_COMPLEX) return null
            val keyDepth = owner.initialDepth + context.nestingDepth + owner.enclosingTagDepthUpTo(context.nestingDepth)
            val lSeg = lazyKeySeg
            if (lSeg != null && lazyKeyStart >= 0L && lazyKeyEnd > lazyKeyStart) {
                val len = lazyKeyEnd - lazyKeyStart
                if (mapKeyTracking == MapKeyTracking.FULL || len <= MAX_PREVIEW_CAPTURE_BYTES.toLong()) {
                    val item = owner.decodePreviewKeySegment(lSeg, lazyKeyStart, len, keyDepth)
                    cachedKeyItem = item
                    return item
                }
                return null
            }
            val sharedSpool = owner.sharedComplexKeySpool
            if (hasComplexSpool && sharedSpool != null && curComplexSpoolLen > 0) {
                val item =
                    owner.decodePreviewKeySegment(
                        MemorySegment.ofArray(sharedSpool.buffer),
                        curComplexSpoolStart.toLong(),
                        curComplexSpoolLen.toLong(),
                        keyDepth,
                    )
                cachedKeyItem = item
                return item
            }
            val prevOrd = prevOrderSpool
            if (inValue && prevOrd != null && prevOrd.size in 1..MAX_PREVIEW_CAPTURE_BYTES) {
                val item =
                    owner.decodePreviewKeySegment(
                        MemorySegment.ofArray(prevOrd.buffer),
                        0L,
                        prevOrd.size.toLong(),
                        keyDepth,
                    )
                cachedKeyItem = item
                return item
            }
            val curOrd = curOrderSpool
            if (!inValue && curOrd != null && curOrd.size in 1..MAX_PREVIEW_CAPTURE_BYTES) {
                val item =
                    owner.decodePreviewKeySegment(
                        MemorySegment.ofArray(curOrd.buffer),
                        0L,
                        curOrd.size.toLong(),
                        keyDepth,
                    )
                cachedKeyItem = item
                return item
            }
            val prefix = keyPreviewPrefix
            if (prefix != null && keyTotalBytes > 0L && keyTotalBytes == keyPreviewPrefixLen.toLong()) {
                val item =
                    owner.decodePreviewKeySegment(
                        MemorySegment.ofArray(prefix),
                        0L,
                        keyPreviewPrefixLen.toLong(),
                        keyDepth,
                    )
                cachedKeyItem = item
                return item
            }
            if (window.byteSize() == 0L) return null
            return null
        }

        private fun tryDecodeComplexItemSafe(window: MemorySegment): CborDataItem? =
            try {
                tryDecodeComplexItem(window)
            } catch (_: CborException) {
                null
            }

        fun resolveCompletedKeyNameOrNull(window: MemorySegment): String? =
            when (curKeyKind) {
                KEY_UINT, KEY_NINT, KEY_SIMPLE, KEY_FLOAT -> formatScalarKey(curKeyKind, curScalarRawBits)
                KEY_TEXT -> {
                    context.cachedCurrentName?.let { return it }
                    extractExactStringBytesOrNull(window)?.decodeToString()
                }
                KEY_BYTES -> {
                    if (hasCompleteOrPreviewableStringBytes(window)) {
                        formatBytesKeyPreview(window, MAX_KEY_PREVIEW_CHARS)
                    } else {
                        null
                    }
                }
                KEY_COMPLEX -> {
                    val item = tryDecodeComplexItem(window) ?: return null
                    when {
                        item is CborTextString && item.tag == null -> item.value
                        item is CborInteger && item.tag == null -> item.value.toString()
                        else -> previewCborItem(item)
                    }
                }
                else -> null
            }

        fun appendMapValuePathSegment(
            sb: StringBuilder,
            window: MemorySegment,
        ) {
            when (curKeyKind) {
                KEY_UINT, KEY_NINT, KEY_SIMPLE, KEY_FLOAT -> {
                    sb.append('[').append(formatScalarKey(curKeyKind, curScalarRawBits)).append(']')
                }
                KEY_TEXT -> {
                    val ident = resolveSimpleTextIdentOrNull(window)
                    if (ident != null) {
                        sb.append('.').append(ident)
                    } else {
                        sb.append('[').append(formatTextKeyPreview(window, maxChars = 32)).append(']')
                    }
                }
                KEY_BYTES -> {
                    sb.append('[').append(formatBytesKeyPreview(window, maxChars = 32)).append(']')
                }
                KEY_COMPLEX -> {
                    val item = tryDecodeComplexItemSafe(window)
                    if (item != null) {
                        val ident = (item as? CborTextString)?.let(::simpleIdentifierOrNull)
                        if (ident != null) {
                            sb.append('.').append(ident)
                        } else {
                            sb.append('[').append(previewCborItem(item, maxChars = 32)).append(']')
                        }
                    } else {
                        sb.append("[key@").append(keyStartOffset).append('(').append(keyTotalBytes).append("B)]")
                    }
                }
                else -> sb.append("[key@").append(keyStartOffset).append('(').append(keyTotalBytes).append("B)]")
            }
        }

        fun previewCurrentKeySafe(window: MemorySegment): String =
            when (curKeyKind) {
                KEY_UINT, KEY_NINT, KEY_SIMPLE, KEY_FLOAT -> formatScalarKey(curKeyKind, curScalarRawBits)
                KEY_TEXT -> formatTextKeyPreview(window, maxChars = MAX_KEY_PREVIEW_CHARS)
                KEY_BYTES -> formatBytesKeyPreview(window, maxChars = MAX_KEY_PREVIEW_CHARS)
                KEY_COMPLEX -> {
                    tryDecodeComplexItemSafe(window)?.let { return previewCborItem(it) }
                    "key@$keyStartOffset(${keyTotalBytes}B)"
                }
                else -> "key@$keyStartOffset(${keyTotalBytes}B)"
            }

        private fun hasCompleteOrPreviewableStringBytes(window: MemorySegment): Boolean {
            if (curStrTotalBytes == 0L) return true
            if (curStrInSlice && window.byteSize() >= curStrOffset + curStrTotalBytes) return true
            if (curStrInArena && mapArena != null) return true
            if (lazyPayloadSeg != null) return true
            return keyPreviewPrefix != null && curStrTotalBytes == keyPreviewPrefixLen.toLong()
        }

        private fun extractExactStringBytesOrNull(window: MemorySegment): ByteArray? {
            val total = curStrTotalBytes
            if (total == 0L) return EMPTY_BYTES
            if (total > MAX_ARRAY_SIZE.toLong()) return null
            val intLen = total.toInt()
            if (curStrInSlice) {
                val out = ByteArray(intLen)
                MemorySegment.copy(window, ValueLayout.JAVA_BYTE, curStrOffset, out, 0, intLen)
                return out
            }
            if (curStrInArena) {
                val arena = mapArena ?: return null
                return arena.buffer.copyOfRange(curStrArenaStart, curStrArenaStart + intLen)
            }
            val lpSeg = lazyPayloadSeg
            if (lpSeg != null) {
                val out = ByteArray(intLen)
                MemorySegment.copy(lpSeg, ValueLayout.JAVA_BYTE, lazyPayloadStart, out, 0, intLen)
                return out
            }
            val prefix = keyPreviewPrefix
            if (prefix != null && total == keyPreviewPrefixLen.toLong()) {
                return prefix.copyOf(keyPreviewPrefixLen)
            }
            return null
        }

        private fun resolveSimpleTextIdentOrNull(window: MemorySegment): String? {
            context.cachedCurrentName?.let { cached ->
                return if (isSimpleAsciiIdent(cached)) cached else null
            }
            val total = curStrTotalBytes
            if (total !in 1L..MAX_KEY_PREVIEW_STRING_CHARS.toLong()) return null
            val intLen = total.toInt()
            val seg: MemorySegment
            val base: Long
            when {
                curStrInSlice -> {
                    seg = window
                    base = curStrOffset
                }
                curStrInArena -> {
                    seg = MemorySegment.ofArray(mapArena!!.buffer)
                    base = curStrArenaStart.toLong()
                }
                lazyPayloadSeg != null -> {
                    seg = lazyPayloadSeg!!
                    base = lazyPayloadStart
                }
                keyPreviewPrefix != null && keyPreviewPrefixLen >= intLen -> {
                    seg = MemorySegment.ofArray(keyPreviewPrefix!!)
                    base = 0L
                }
                else -> return null
            }
            val b0 = seg.get(ValueLayout.JAVA_BYTE, base).toInt() and 0xff
            if (!isAsciiIdentStart(b0)) return null
            for (i in 1 until intLen) {
                val b = seg.get(ValueLayout.JAVA_BYTE, base + i).toInt() and 0xff
                if (!isAsciiIdentPart(b)) return null
            }
            val chars = CharArray(intLen) { i -> (seg.get(ValueLayout.JAVA_BYTE, base + i).toInt() and 0xff).toChar() }
            return String(chars)
        }

        private fun formatTextKeyPreview(
            window: MemorySegment,
            maxChars: Int,
        ): String {
            context.cachedCurrentName?.let { cached ->
                return formatStringSamplePreview(
                    text = if (cached.length <= MAX_KEY_PREVIEW_STRING_CHARS) cached else cached.substring(0, MAX_KEY_PREVIEW_STRING_CHARS),
                    truncated = cached.length > MAX_KEY_PREVIEW_STRING_CHARS,
                    maxChars = maxChars,
                )
            }
            val total = curStrTotalBytes
            if (total == 0L) return "\"\""
            val seg: MemorySegment
            val base: Long
            val availBytes: Long
            when {
                curStrInSlice -> {
                    seg = window
                    base = curStrOffset
                    availBytes = total
                }
                curStrInArena -> {
                    seg = MemorySegment.ofArray(mapArena!!.buffer)
                    base = curStrArenaStart.toLong()
                    availBytes = total
                }
                lazyPayloadSeg != null -> {
                    seg = lazyPayloadSeg!!
                    base = lazyPayloadStart
                    availBytes = lazyPayloadLen
                }
                keyPreviewPrefix != null && keyPreviewPrefixLen > 0 -> {
                    seg = MemorySegment.ofArray(keyPreviewPrefix!!)
                    base = 0L
                    availBytes = keyPreviewPrefixLen.toLong()
                }
                else -> return "key@$keyStartOffset(${total}B)"
            }
            val maxSampleBytes = minOf(availBytes, (MAX_KEY_PREVIEW_STRING_CHARS.toLong() + 1L) * 4L)
            var safeEnd = maxSampleBytes
            if (safeEnd < total) {
                var back = safeEnd - 1L
                while (back >= 0L && safeEnd - back <= 4L && (seg.get(ValueLayout.JAVA_BYTE, base + back).toInt() and 0xc0) == 0x80) {
                    back--
                }
                if (back >= 0L) {
                    val lead = seg.get(ValueLayout.JAVA_BYTE, base + back).toInt() and 0xff
                    val seqLen =
                        when (lead) {
                            in 0x00..0x7f -> 1L
                            in 0xc2..0xdf -> 2L
                            in 0xe0..0xef -> 3L
                            in 0xf0..0xf4 -> 4L
                            else -> 1L
                        }
                    if (back + seqLen > safeEnd) {
                        safeEnd = back
                    }
                }
            }
            val sampleBytes = ByteArray(safeEnd.toInt())
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, base, sampleBytes, 0, sampleBytes.size)
            val decoded = sampleBytes.decodeToString()
            val truncated = decoded.length > MAX_KEY_PREVIEW_STRING_CHARS || safeEnd < total
            val sampleText = if (decoded.length <= MAX_KEY_PREVIEW_STRING_CHARS) decoded else decoded.substring(0, MAX_KEY_PREVIEW_STRING_CHARS)
            return formatStringSamplePreview(sampleText, truncated, maxChars)
        }

        private fun formatBytesKeyPreview(
            window: MemorySegment,
            maxChars: Int,
        ): String {
            val total = curStrTotalBytes
            if (total == 0L) return "h''"
            val seg: MemorySegment
            val base: Long
            val availBytes: Long
            when {
                curStrInSlice -> {
                    seg = window
                    base = curStrOffset
                    availBytes = total
                }
                curStrInArena -> {
                    seg = MemorySegment.ofArray(mapArena!!.buffer)
                    base = curStrArenaStart.toLong()
                    availBytes = total
                }
                lazyPayloadSeg != null -> {
                    seg = lazyPayloadSeg!!
                    base = lazyPayloadStart
                    availBytes = lazyPayloadLen
                }
                keyPreviewPrefix != null && keyPreviewPrefixLen > 0 -> {
                    seg = MemorySegment.ofArray(keyPreviewPrefix!!)
                    base = 0L
                    availBytes = keyPreviewPrefixLen.toLong()
                }
                else -> return "key@$keyStartOffset(${total}B)"
            }
            val showCount = minOf(availBytes, MAX_KEY_PREVIEW_BYTES.toLong()).toInt()
            val sb = StringBuilder(2 + showCount * 2 + 4)
            sb.append("h'")
            val digits = HEX_DIGITS
            for (i in 0 until showCount) {
                val b = seg.get(ValueLayout.JAVA_BYTE, base + i).toInt() and 0xff
                sb.append(digits[b ushr 4]).append(digits[b and 0x0f])
            }
            if (total > showCount.toLong()) {
                sb.append("...")
            }
            sb.append('\'')
            if (sb.length > maxChars) {
                sb.setLength(maxOf(0, maxChars - 3))
                sb.append("...")
            }
            return sb.toString()
        }
    }

    /**
     * Streaming non-cryptographic 128-bit canonical semantic hasher for [MapKeyTracking.BOUNDED].
     *
     * Computes wire-independent 128-bit semantic fingerprints in two `Long` lanes without
     * `MessageDigest`, `ByteArray`, or wrapper allocations, ensuring semantically equal keys
     * collide across integer widths, float widths, signed zeros, string chunking, and map order.
     */
    private class SemanticKeyHasher {
        private var pendingTagCount: Int = 0
        private var pendingTagH0: Long = TAG_SEED0
        private var pendingTagH1: Long = TAG_SEED1
        private val framePool = ArrayList<HashFrame>(4)
        private var stackDepth: Int = 0
        var lastCompletedH0: Long = 0L
            private set
        var lastCompletedH1: Long = 0L
            private set

        fun currentStackDepth(): Int = stackDepth

        fun truncateTo(mark: Int) {
            if (mark in 0..stackDepth) {
                stackDepth = mark
            }
            pendingTagCount = 0
            pendingTagH0 = TAG_SEED0
            pendingTagH1 = TAG_SEED1
        }

        fun reset() {
            pendingTagCount = 0
            pendingTagH0 = TAG_SEED0
            pendingTagH1 = TAG_SEED1
            stackDepth = 0
            lastCompletedH0 = 0L
            lastCompletedH1 = 0L
            if (framePool.size > MAX_RETAINED_TABLE_CAPACITY) {
                framePool.subList(16, framePool.size).clear()
                framePool.trimToSize()
            }
        }

        fun onTag(uTag: ULong) {
            val raw = uTag.toLong()
            pendingTagCount++
            val a0 = pendingTagH0 xor raw
            val a1 = pendingTagH1 xor raw.rotateLeft(29)
            pendingTagH0 = (a0 * HASH_P0) xor Math.unsignedMultiplyHigh(a1, HASH_P1)
            pendingTagH1 = (a1 * HASH_P1) xor Math.unsignedMultiplyHigh(a0, HASH_P0)
        }

        fun onScalar(
            typeCode: Int,
            uArg: ULong,
        ) {
            val raw = uArg.toLong()
            var h0 = SCALAR_SEED0 xor (typeCode.toLong() * HASH_P2)
            var h1 = SCALAR_SEED1 xor (typeCode.toLong() * HASH_P3)
            if (pendingTagCount > 0) {
                h0 = mixWord64(h0 xor pendingTagH0, pendingTagCount.toLong())
                h1 = mixWord64(h1 xor pendingTagH1, pendingTagCount.toLong() xor HASH_P0)
                pendingTagCount = 0
                pendingTagH0 = TAG_SEED0
                pendingTagH1 = TAG_SEED1
            }
            val m0 = h0 xor raw
            val m1 = h1 xor raw.rotateLeft(31)
            val lo0 = m0 * HASH_P0
            val hi0 = Math.unsignedMultiplyHigh(m0, HASH_P0)
            val lo1 = m1 * HASH_P1
            val hi1 = Math.unsignedMultiplyHigh(m1, HASH_P1)
            val out0 = avalanche64(lo0 xor hi1)
            val out1 = avalanche64(lo1 xor hi0)
            completeItem(out0, out1)
        }

        fun onStartDefiniteString(major: Int) {
            if (stackDepth > 0) {
                val top = framePool[stackDepth - 1]
                if (top.kind == KIND_INDEF_STRING) {
                    top.inChunk = true
                    return
                }
            }
            pushFrame(KIND_DEF_STRING, major)
        }

        fun onStringPayload(
            seg: MemorySegment,
            offset: Long,
            length: Long,
        ) {
            if (length <= 0L || stackDepth == 0) return
            val top = framePool[stackDepth - 1]
            var pos = offset
            var rem = length
            top.totalLen += length

            if (top.tailLen > 0) {
                while (top.tailLen < 8 && rem > 0L) {
                    val b = seg.get(ValueLayout.JAVA_BYTE, pos++).toLong() and 0xffL
                    top.tail = top.tail or (b shl (top.tailLen * 8))
                    top.tailLen++
                    rem--
                }
                if (top.tailLen == 8) {
                    top.mixStringWord(top.tail)
                    top.tail = 0L
                    top.tailLen = 0
                }
            }
            while (rem >= 8L) {
                val word = seg.get(LONG_LE_UNALIGNED, pos)
                top.mixStringWord(word)
                pos += 8L
                rem -= 8L
            }
            while (rem > 0L) {
                val b = seg.get(ValueLayout.JAVA_BYTE, pos++).toLong() and 0xffL
                top.tail = top.tail or (b shl (top.tailLen * 8))
                top.tailLen++
                rem--
            }
        }

        fun onEndDefiniteString() {
            if (stackDepth == 0) return
            val top = framePool[stackDepth - 1]
            if (top.kind == KIND_INDEF_STRING && top.inChunk) {
                top.inChunk = false
                return
            }
            stackDepth--
            finishStringFrame(top)
        }

        fun onStartIndefiniteString(major: Int) {
            pushFrame(KIND_INDEF_STRING, major)
        }

        fun onEndIndefiniteString() {
            if (stackDepth == 0) return
            val top = framePool[--stackDepth]
            finishStringFrame(top)
        }

        private fun finishStringFrame(top: HashFrame) {
            var h0 = top.h0
            var h1 = top.h1
            if (top.tailLen > 0) {
                val w = top.tail xor ((top.tailLen.toLong() and 0xffL) shl 56)
                val x0 = h0 xor w
                val x1 = h1 xor top.tail.rotateLeft(23)
                h0 = (x0 * HASH_P0) xor Math.unsignedMultiplyHigh(x1, HASH_P1)
                h1 = (x1 * HASH_P1) xor Math.unsignedMultiplyHigh(x0, HASH_P0)
            }
            h0 = mixWord64(h0, top.totalLen)
            h1 = mixWord64(h1, top.totalLen.rotateLeft(32) xor top.major.toLong())
            if (top.tagCount > 0) {
                h0 = mixWord64(h0 xor top.tagH0, top.tagCount.toLong())
                h1 = mixWord64(h1 xor top.tagH1, top.tagCount.toLong() xor HASH_P2)
            }
            completeItem(avalanche64(h0 xor Math.unsignedMultiplyHigh(h1, HASH_P2)), avalanche64(h1 xor Math.unsignedMultiplyHigh(h0, HASH_P3)))
        }

        fun onStartArray() {
            pushFrame(KIND_ARRAY, 4)
        }

        fun onStartMap() {
            pushFrame(KIND_MAP, 5)
        }

        fun onEndContainer() {
            if (stackDepth == 0) return
            val top = framePool[--stackDepth]
            var h0: Long
            var h1: Long
            if (top.kind == KIND_ARRAY) {
                h0 = mixWord64(top.h0, top.count)
                h1 = mixWord64(top.h1, top.count.rotateLeft(32) xor 4L)
            } else {
                h0 = mixWord64(top.mapSum0 xor top.mapXor0, top.count)
                h1 = mixWord64(top.mapSum1 xor top.mapXor1, top.count.rotateLeft(32) xor 5L)
            }
            if (top.tagCount > 0) {
                h0 = mixWord64(h0 xor top.tagH0, top.tagCount.toLong())
                h1 = mixWord64(h1 xor top.tagH1, top.tagCount.toLong() xor HASH_P3)
            }
            val out0 = avalanche64(h0 xor Math.unsignedMultiplyHigh(h1, HASH_P0))
            val out1 = avalanche64(h1 xor Math.unsignedMultiplyHigh(h0, HASH_P1))
            completeItem(out0, out1)
        }

        private fun pushFrame(
            kind: Int,
            major: Int,
        ) {
            val idx = stackDepth
            val frame =
                if (idx < framePool.size) {
                    framePool[idx]
                } else {
                    HashFrame().also { framePool.add(it) }
                }
            frame.init(kind, major, pendingTagCount, pendingTagH0, pendingTagH1)
            pendingTagCount = 0
            pendingTagH0 = TAG_SEED0
            pendingTagH1 = TAG_SEED1
            stackDepth = idx + 1
        }

        private fun completeItem(
            d0: Long,
            d1: Long,
        ) {
            lastCompletedH0 = d0
            lastCompletedH1 = d1
            if (stackDepth == 0) {
                return
            }
            val parent = framePool[stackDepth - 1]
            if (parent.kind == KIND_ARRAY) {
                val a0 = parent.h0 xor d0
                val a1 = parent.h1 xor d1
                parent.h0 = (a0 * HASH_P0) + Math.unsignedMultiplyHigh(a1, HASH_P1) + HASH_P2
                parent.h1 = (a1 * HASH_P1) + Math.unsignedMultiplyHigh(a0, HASH_P0) + HASH_P3
                parent.count++
            } else if (parent.kind == KIND_MAP) {
                if (!parent.hasPendingKey) {
                    parent.pendingKey0 = d0
                    parent.pendingKey1 = d1
                    parent.hasPendingKey = true
                } else {
                    parent.hasPendingKey = false
                    val k0 = parent.pendingKey0
                    val k1 = parent.pendingKey1
                    val m0 = (k0 xor HASH_P2) * HASH_P0 + d0
                    val m1 = (k1 xor HASH_P3) * HASH_P1 + d1
                    val e0 = avalanche64(m0 xor Math.unsignedMultiplyHigh(k1 xor d0, HASH_P2))
                    val e1 = avalanche64(m1 xor Math.unsignedMultiplyHigh(k0 xor d1, HASH_P3))
                    val sum0 = parent.mapSum0 + e0
                    val carry = if (sum0.toULong() < parent.mapSum0.toULong()) 1L else 0L
                    parent.mapSum0 = sum0
                    parent.mapSum1 += e1 + carry
                    parent.mapXor0 = parent.mapXor0 xor e0.rotateLeft(17)
                    parent.mapXor1 = parent.mapXor1 xor e1.rotateLeft(41)
                    parent.count++
                }
            }
        }

        private class HashFrame {
            var kind: Int = 0
            var major: Int = 0
            var tagCount: Int = 0
            var tagH0: Long = 0L
            var tagH1: Long = 0L
            var inChunk: Boolean = false
            var h0: Long = 0L
            var h1: Long = 0L
            var tail: Long = 0L
            var tailLen: Int = 0
            var totalLen: Long = 0L
            var count: Long = 0L
            var hasPendingKey: Boolean = false
            var pendingKey0: Long = 0L
            var pendingKey1: Long = 0L
            var mapSum0: Long = 0L
            var mapSum1: Long = 0L
            var mapXor0: Long = 0L
            var mapXor1: Long = 0L

            fun init(
                kind: Int,
                major: Int,
                tagCount: Int,
                tagH0: Long,
                tagH1: Long,
            ) {
                this.kind = kind
                this.major = major
                this.tagCount = tagCount
                this.tagH0 = tagH0
                this.tagH1 = tagH1
                this.inChunk = false
                this.h0 = STR_SEED0 xor (major.toLong() * HASH_P0)
                this.h1 = STR_SEED1 xor (major.toLong() * HASH_P1)
                this.tail = 0L
                this.tailLen = 0
                this.totalLen = 0L
                this.count = 0L
                this.hasPendingKey = false
                this.mapSum0 = 0L
                this.mapSum1 = 0L
                this.mapXor0 = 0L
                this.mapXor1 = 0L
            }

            fun mixStringWord(word: Long) {
                val a0 = h0 xor word
                val a1 = h1 xor word.rotateLeft(32)
                val lo0 = a0 * HASH_P0
                val hi0 = Math.unsignedMultiplyHigh(a0, HASH_P0)
                val lo1 = a1 * HASH_P1
                val hi1 = Math.unsignedMultiplyHigh(a1, HASH_P1)
                h0 = (lo0 xor hi1) + HASH_P2
                h1 = (lo1 xor hi0) + HASH_P3
            }
        }

        companion object {
            private const val KIND_DEF_STRING = 1
            private const val KIND_INDEF_STRING = 2
            private const val KIND_ARRAY = 3
            private const val KIND_MAP = 4
            private const val TAG_SEED0 = -0x517cc1b727220a95L
            private const val TAG_SEED1 = 0x4cf5ad432745937fL
            private const val SCALAR_SEED0 = 0x243f6a8885a308d3L
            private const val SCALAR_SEED1 = 0x13198a2e03707344L
            private const val STR_SEED0 = -0x5befab76df9b0c43L
            private const val STR_SEED1 = 0x6a09e667f3bcc909L
        }
    }

    /**
     * Pooled primitive open-addressed 128-bit LRU table for [MapKeyTracking.BOUNDED]
     * using Knuth Algorithm R backward-shift deletion (tombstone-free `O(1)` eviction).
     */
    private class BoundedKeyTable {
        private var maxKeys: Int = 0
        private var states: ByteArray? = null
        private var keys0: LongArray? = null
        private var keys1: LongArray? = null
        private var prev: IntArray? = null
        private var next: IntArray? = null
        private var head: Int = -1
        private var tail: Int = -1
        private var size: Int = 0

        fun reset(maxKeys: Int) {
            this.maxKeys = maxKeys
            val st = states
            if (st != null) {
                if (st.size > MAX_RETAINED_TABLE_CAPACITY || maxKeys <= 0) {
                    states = null
                    keys0 = null
                    keys1 = null
                    prev = null
                    next = null
                } else if (size > 0) {
                    st.fill(0)
                }
            }
            head = -1
            tail = -1
            size = 0
        }

        fun putIfNotPresent(
            k0: Long,
            k1: Long,
        ): Boolean {
            if (maxKeys <= 0) return true
            var st = states
            if (st == null) {
                val initCap = 16
                st = ByteArray(initCap)
                states = st
                keys0 = LongArray(initCap)
                keys1 = LongArray(initCap)
                prev = IntArray(initCap)
                next = IntArray(initCap)
            }

            var k0Arr = keys0!!
            var k1Arr = keys1!!
            var mask = st.size - 1
            var idx = mixBoundedSlot(k0, k1) and mask
            while (st[idx].toInt() != 0) {
                if (k0Arr[idx] == k0 && k1Arr[idx] == k1) {
                    moveToTail(idx)
                    return false
                }
                idx = (idx + 1) and mask
            }

            if (size >= maxKeys) {
                evictHead()
            } else if ((size + 1) * 4 >= st.size * 3) {
                grow(st.size * 2)
                st = states!!
                k0Arr = keys0!!
                k1Arr = keys1!!
                mask = st.size - 1
            }

            var ins = mixBoundedSlot(k0, k1) and mask
            while (st[ins].toInt() != 0) {
                ins = (ins + 1) and mask
            }
            st[ins] = 1
            k0Arr[ins] = k0
            k1Arr[ins] = k1
            linkAtTail(ins)
            size++
            return true
        }

        private fun grow(newCap: Int) {
            val newStates = ByteArray(newCap)
            val newK0 = LongArray(newCap)
            val newK1 = LongArray(newCap)
            val newPrev = IntArray(newCap)
            val newNext = IntArray(newCap)
            val newMask = newCap - 1
            val oldK0 = keys0!!
            val oldK1 = keys1!!
            val oldNext = next!!

            var newHead = -1
            var newTail = -1
            var cur = head
            while (cur >= 0) {
                val c0 = oldK0[cur]
                val c1 = oldK1[cur]
                var slot = mixBoundedSlot(c0, c1) and newMask
                while (newStates[slot].toInt() != 0) {
                    slot = (slot + 1) and newMask
                }
                newStates[slot] = 1
                newK0[slot] = c0
                newK1[slot] = c1
                newPrev[slot] = newTail
                newNext[slot] = -1
                if (newTail >= 0) {
                    newNext[newTail] = slot
                } else {
                    newHead = slot
                }
                newTail = slot
                cur = oldNext[cur]
            }
            states = newStates
            keys0 = newK0
            keys1 = newK1
            prev = newPrev
            next = newNext
            head = newHead
            tail = newTail
        }

        private fun evictHead() {
            val evictSlot = head
            if (evictSlot < 0) return
            val nextArr = next!!
            val prevArr = prev!!
            val nextHead = nextArr[evictSlot]
            head = nextHead
            if (nextHead >= 0) {
                prevArr[nextHead] = -1
            } else {
                tail = -1
            }
            size--

            val st = states!!
            val k0Arr = keys0!!
            val k1Arr = keys1!!
            val mask = st.size - 1
            var i = evictSlot
            var j = i
            while (true) {
                j = (j + 1) and mask
                if (st[j].toInt() == 0) {
                    st[i] = 0
                    break
                }
                val k = mixBoundedSlot(k0Arr[j], k1Arr[j]) and mask
                val inRightPlace = if (i <= j) (i < k && k <= j) else (i < k || k <= j)
                if (!inRightPlace) {
                    st[i] = 1
                    k0Arr[i] = k0Arr[j]
                    k1Arr[i] = k1Arr[j]
                    val p = prevArr[j]
                    val n = nextArr[j]
                    prevArr[i] = p
                    nextArr[i] = n
                    if (p >= 0) nextArr[p] = i else head = i
                    if (n >= 0) prevArr[n] = i else tail = i
                    i = j
                }
            }
        }

        private fun linkAtTail(slot: Int) {
            val prevArr = prev!!
            val nextArr = next!!
            prevArr[slot] = tail
            nextArr[slot] = -1
            if (tail >= 0) {
                nextArr[tail] = slot
            } else {
                head = slot
            }
            tail = slot
        }

        private fun moveToTail(slot: Int) {
            if (slot == tail) return
            val prevArr = prev!!
            val nextArr = next!!
            val p = prevArr[slot]
            val n = nextArr[slot]
            if (p >= 0) nextArr[p] = n else head = n
            if (n >= 0) prevArr[n] = p
            prevArr[slot] = tail
            nextArr[slot] = -1
            if (tail >= 0) nextArr[tail] = slot else head = slot
            tail = slot
        }
    }

    private class ByteSpool(initialCapacity: Int) {
        var buffer: ByteArray = ByteArray(maxOf(16, initialCapacity))
            private set
        var size: Int = 0
            private set

        fun reset() {
            size = 0
        }

        fun truncate(newSize: Int) {
            if (newSize in 0 until size) {
                size = newSize
            }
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

    private class WireSlabPager {
        var baseStreamOffset: Long = 0L
            private set

        private var slabs: Array<MemorySegment?> = arrayOfNulls(8)
        private var slabRelStarts: LongArray = LongArray(8)
        private var slabCount: Int = 0

        private var windowAnchorPos: Long = 0L
        private var windowAnchorRelOffset: Long = 0L
        private var copiedRelBytes: Long = 0L

        private var carrySlab: MemorySegment? = null
        private var carryPrefetchWindow: MemorySegment? = null
        private var carryPrefetchEpoch: Long = -1L
        private var carryPrefetchWindowStart: Long = -1L
        private var carryPrefetchBytes: Long = 0L

        fun currentRelOffset(windowPos: Long): Long = windowAnchorRelOffset + (windowPos - windowAnchorPos)

        fun beginTree(
            baseStreamOffset: Long,
            currentWindow: MemorySegment,
            currentEpoch: Long,
            initialWindowPos: Long,
        ) {
            this.baseStreamOffset = baseStreamOffset
            this.windowAnchorPos = initialWindowPos
            this.windowAnchorRelOffset = 0L
            val carried = carrySlab
            if (carried != null) {
                slabs[0] = carried
                slabRelStarts[0] = 0L
                slabCount = 1
                copiedRelBytes =
                    if (
                        currentWindow === carryPrefetchWindow &&
                        currentEpoch == carryPrefetchEpoch &&
                        initialWindowPos == carryPrefetchWindowStart
                    ) {
                        carryPrefetchBytes
                    } else {
                        0L
                    }
            } else {
                slabCount = 0
                copiedRelBytes = 0L
            }
            clearCarry()
        }

        fun beginTreePreseeded(
            baseStreamOffset: Long,
            initialWindowPos: Long,
            prefix1: ByteArray,
            prefix1Len: Int,
            prefix2: ByteArray?,
            prefix2Len: Int,
        ) {
            this.baseStreamOffset = baseStreamOffset
            val carried = carrySlab
            if (carried != null) {
                slabs[0] = carried
                slabRelStarts[0] = 0L
                slabCount = 1
            } else {
                slabCount = 0
            }
            clearCarry()
            this.copiedRelBytes = 0L
            appendByteArray(prefix1, 0, prefix1Len)
            if (prefix2 != null && prefix2Len > 0) {
                appendByteArray(prefix2, 0, prefix2Len)
            }
            this.windowAnchorPos = initialWindowPos
            this.windowAnchorRelOffset = copiedRelBytes
        }

        fun ensureCopied(
            window: MemorySegment,
            windowPos: Long,
            windowLen: Long,
            allowPrefetch: Boolean,
        ) {
            val targetRel = windowAnchorRelOffset + (windowPos - windowAnchorPos)
            if (targetRel <= copiedRelBytes) return
            var srcOff = windowAnchorPos + (copiedRelBytes - windowAnchorRelOffset)
            var reqRem = targetRel - copiedRelBytes
            while (reqRem > 0L) {
                val tailIdx = ensureTailSlabWithSpace()
                val tailSeg = slabs[tailIdx]!!
                val tailRelStart = slabRelStarts[tailIdx]
                val offsetInTail = copiedRelBytes - tailRelStart
                val tailAvail = tailSeg.byteSize() - offsetInTail
                val toCopy =
                    if (allowPrefetch && reqRem <= tailAvail) {
                        val maxFromWin = windowLen - srcOff
                        val desired = minOf(maxFromWin, reqRem + PREFETCH_BYTES)
                        minOf(tailAvail, maxOf(reqRem, desired))
                    } else {
                        minOf(reqRem, tailAvail)
                    }
                MemorySegment.copy(window, srcOff, tailSeg, offsetInTail, toCopy)
                srcOff += toCopy
                copiedRelBytes += toCopy
                reqRem = (targetRel - copiedRelBytes).coerceAtLeast(0L)
            }
        }

        fun flushBeforeWindowRelease(
            window: MemorySegment,
            windowPos: Long,
        ) {
            val targetRel = windowAnchorRelOffset + (windowPos - windowAnchorPos)
            if (targetRel > copiedRelBytes) {
                ensureCopied(window, windowPos, windowPos, allowPrefetch = false)
            } else if (copiedRelBytes > targetRel) {
                copiedRelBytes = targetRel
            }
            windowAnchorRelOffset = targetRel
            windowAnchorPos = 0L
        }

        fun slice(
            window: MemorySegment,
            windowPos: Long,
            windowLen: Long,
            relStart: Long,
            relEnd: Long,
        ): Any {
            if (relEnd <= relStart) return PAGER_EMPTY_SEGMENT
            ensureCopied(window, windowPos, windowLen, allowPrefetch = true)
            return sliceAlreadyCopied(relStart, relEnd)
        }

        fun sliceAlreadyCopied(
            relStart: Long,
            relEnd: Long,
        ): Any {
            val byteLen = relEnd - relStart
            if (byteLen <= 0L) return PAGER_EMPTY_SEGMENT
            val lastIdx = slabCount - 1
            val lastStart = slabRelStarts[lastIdx]
            if (relStart >= lastStart) {
                return slabs[lastIdx]!!.asSlice(relStart - lastStart, byteLen)
            }
            val startIdx = findSlabIndex(relStart)
            val firstSlab = slabs[startIdx]!!
            val firstSlabStart = slabRelStarts[startIdx]
            val offsetInFirst = relStart - firstSlabStart
            val firstPartLen = firstSlab.byteSize() - offsetInFirst
            if (byteLen <= firstPartLen) {
                return firstSlab.asSlice(offsetInFirst, byteLen)
            }
            val endIdx = findSlabIndex(relEnd - 1L)
            val count = endIdx - startIdx + 1
            val segs =
                Array<MemorySegment>(count) { i ->
                    val slabIdx = startIdx + i
                    val seg = slabs[slabIdx]!!
                    when (i) {
                        0 -> seg.asSlice(offsetInFirst, firstPartLen)
                        count - 1 -> seg.asSlice(0L, relEnd - slabRelStarts[slabIdx])
                        else -> seg
                    }
                }
            val firstByte = firstSlab.get(ValueLayout.JAVA_BYTE, offsetInFirst)
            return MultiSlabSlice(
                segments = segs,
                byteLength = byteLen,
                firstByte = firstByte,
            )
        }

        fun finishTreeAfterConsume(
            window: MemorySegment,
            windowPos: Long,
            windowLen: Long,
            postConsumeEpoch: Long,
        ) {
            val finalTreeRelLen = windowAnchorRelOffset + (windowPos - windowAnchorPos)
            if (slabCount > 0) {
                val lastIdx = slabCount - 1
                val lastSeg = slabs[lastIdx]!!
                val lastStart = slabRelStarts[lastIdx]
                val usedInLast = finalTreeRelLen - lastStart
                val remainingInLast = lastSeg.byteSize() - usedInLast
                if (remainingInLast > 0L && !lastSeg.isNative) {
                    carrySlab = lastSeg.asSlice(usedInLast, remainingInLast)
                    val extraPrefetched = copiedRelBytes - finalTreeRelLen
                    if (extraPrefetched > 0L && windowLen > windowPos) {
                        carryPrefetchWindow = window
                        carryPrefetchEpoch = postConsumeEpoch
                        carryPrefetchWindowStart = windowPos
                        carryPrefetchBytes = extraPrefetched
                    }
                }
                clearActiveSlabs()
            }
        }

        fun abortTree() {
            clearActiveSlabs()
            clearCarry()
            copiedRelBytes = 0L
            windowAnchorPos = 0L
            windowAnchorRelOffset = 0L
        }

        fun reset() {
            abortTree()
        }

        private fun appendByteArray(
            src: ByteArray,
            offset: Int,
            length: Int,
        ) {
            var srcPos = offset
            var rem = length
            while (rem > 0) {
                val tailIdx = ensureTailSlabWithSpace()
                val tailSeg = slabs[tailIdx]!!
                val tailRelStart = slabRelStarts[tailIdx]
                val offsetInTail = copiedRelBytes - tailRelStart
                val avail = minOf(rem.toLong(), tailSeg.byteSize() - offsetInTail).toInt()
                MemorySegment.copy(src, srcPos, tailSeg, ValueLayout.JAVA_BYTE, offsetInTail, avail)
                srcPos += avail
                rem -= avail
                copiedRelBytes += avail.toLong()
            }
        }

        private fun ensureTailSlabWithSpace(): Int {
            if (slabCount > 0) {
                val lastIdx = slabCount - 1
                val lastSeg = slabs[lastIdx]!!
                val lastStart = slabRelStarts[lastIdx]
                if (copiedRelBytes < lastStart + lastSeg.byteSize()) {
                    return lastIdx
                }
            }
            if (slabCount == slabs.size) {
                val nextLen = slabs.size * 2
                slabs = slabs.copyOf(nextLen)
                slabRelStarts = slabRelStarts.copyOf(nextLen)
            }
            val newSeg: MemorySegment =
                if (copiedRelBytes < HEAP_SLAB_LIMIT) {
                    MemorySegment.ofArray(ByteArray(HEAP_SLAB_BYTES))
                } else {
                    Arena.ofAuto().allocate(OFF_HEAP_SLAB_BYTES)
                }
            val idx = slabCount++
            slabs[idx] = newSeg
            slabRelStarts[idx] = copiedRelBytes
            return idx
        }

        private fun findSlabIndex(relOffset: Long): Int {
            var lo = 0
            var hi = slabCount - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val midStart = slabRelStarts[mid]
                if (relOffset < midStart) {
                    hi = mid - 1
                } else {
                    val midEnd = midStart + slabs[mid]!!.byteSize()
                    if (relOffset >= midEnd) {
                        lo = mid + 1
                    } else {
                        return mid
                    }
                }
            }
            error("Slab offset $relOffset out of range (copiedRelBytes=$copiedRelBytes, slabCount=$slabCount)")
        }

        private fun clearActiveSlabs() {
            for (i in 0 until slabCount) {
                slabs[i] = null
            }
            slabCount = 0
        }

        private fun clearCarry() {
            carrySlab = null
            carryPrefetchWindow = null
            carryPrefetchEpoch = -1L
            carryPrefetchWindowStart = -1L
            carryPrefetchBytes = 0L
        }

        companion object {
            private val PAGER_EMPTY_SEGMENT: MemorySegment = MemorySegment.ofArray(ByteArray(0))
            private const val HEAP_SLAB_BYTES: Int = 65_536
            private const val PREFETCH_BYTES: Long = 65_536L
            private const val HEAP_SLAB_LIMIT: Long = 1L shl 31
            private const val OFF_HEAP_SLAB_BYTES: Long = 16L * 1024L * 1024L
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
                initialConfig = config,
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
         * Creates a zero-copy [CborParser] over [buffer]'s remaining bytes (`position .. limit`),
         * advancing `buffer.position` to `limit` without allocating a [CborBytePipe].
         */
        @JvmStatic
        @JvmOverloads
        public fun fromBuffer(
            buffer: ByteBuffer,
            config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ): CborParser {
            val slice = MemorySegment.ofBuffer(buffer)
            buffer.position(buffer.limit())
            return fromSliceSpec(SliceParserSpec(segment = slice), config)
        }

        private val ORDER_KEY_DECODER_KEEP_ALL: CborDecoderConfig =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
                allowIndefiniteLength = true,
                requirePreferredSerialization = false,
                mapOrderValidation = null,
                validateBignumTags = false,
                maxNestingDepth = Int.MAX_VALUE,
                mapKeyTracking = MapKeyTracking.NONE,
                streamConstraints = CborStreamConstraints.UNBOUNDED,
                requireCanonicalNaN = false,
            )

        private val ORDER_KEY_DECODER_KEEP_FIRST: CborDecoderConfig =
            ORDER_KEY_DECODER_KEEP_ALL.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_FIRST)

        private val ORDER_KEY_DECODER_OVERWRITE_LAST: CborDecoderConfig =
            ORDER_KEY_DECODER_KEEP_ALL.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST)

        private val CORE_DETERMINISTIC_CANONICAL_NAN_KEY_CONFIG: CborEncoderConfig =
            CborEncoderConfig.CORE_DETERMINISTIC.copy(canonicalizeNaN = true)

        private val LENGTH_FIRST_CANONICAL_NAN_KEY_CONFIG: CborEncoderConfig =
            CborEncoderConfig.LENGTH_FIRST_CANONICAL.copy(canonicalizeNaN = true)
    }
}

internal object CborSliceParsers {
    private const val MAX_POOLED_SLICE_PARSERS: Int = 8

    private val SLICE_VALIDATION_CONFIG =
        CborDecoderConfig(
            duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
            mapKeyTracking = MapKeyTracking.NONE,
            streamConstraints = CborStreamConstraints.UNBOUNDED,
        )

    private class SliceParserPool {
        val slots = arrayOfNulls<CborParser>(MAX_POOLED_SLICE_PARSERS)
        var count: Int = 0
    }

    private val threadPool = ThreadLocal.withInitial { SliceParserPool() }

    private inline fun <T> withBorrowedSliceParser(
        segment: MemorySegment,
        baseOffset: Long,
        initialDepth: Int,
        config: CborDecoderConfig,
        block: (CborParser) -> T,
    ): T {
        val pool = threadPool.get()
        val parser =
            if (pool.count > 0) {
                val idx = --pool.count
                val p = pool.slots[idx]!!
                pool.slots[idx] = null
                p.rebindForSegmentSlice(segment, baseOffset, initialDepth, config)
                p
            } else {
                CborParser.fromSliceSpec(
                    SliceParserSpec(segment = segment, baseOffset = baseOffset, initialDepth = initialDepth),
                    config = config,
                )
            }
        try {
            return block(parser)
        } finally {
            parser.releaseSliceReferences()
            if (pool.count < MAX_POOLED_SLICE_PARSERS) {
                pool.slots[pool.count++] = parser
            }
        }
    }

    @JvmSynthetic
    fun decodeFirst(
        segment: MemorySegment,
        baseOffset: Long,
        config: CborDecoderConfig,
        initialDepth: Int = 0,
    ): CborDecodeResult =
        withBorrowedSliceParser(segment, baseOffset, initialDepth, config) { parser ->
            val item = parser.readNextItemSlice(initialTag = null, allowRootEof = false)!!
            CborDecodeResult(item = item, bytesConsumed = parser.streamOffset - baseOffset)
        }

    @JvmSynthetic
    fun decodeFullBuffer(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
        initialDepth: Int = 0,
    ): CborDataItem {
        val seg = buffer.asSlice()
        val item =
            withBorrowedSliceParser(seg, 0L, initialDepth, config) { parser ->
                parser.readRootFullSliceWithPendingTag(null)
            }
        buffer.position(buffer.limit())
        return item
    }

    @JvmSynthetic
    fun decodeSequenceSegment(
        segment: MemorySegment,
        config: CborDecoderConfig,
        initialDepth: Int = 0,
    ): List<CborDataItem> {
        if (segment.byteSize() == 0L) return emptyList()
        return withBorrowedSliceParser(segment, 0L, initialDepth, config) { parser ->
            val out = ArrayList<CborDataItem>()
            while (true) {
                val item = parser.readNextItemSlice(initialTag = null, allowRootEof = true) ?: break
                out.add(item)
            }
            out
        }
    }

    @JvmSynthetic
    fun decodeSequenceBuffer(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
        initialDepth: Int = 0,
    ): List<CborDataItem> {
        if (!buffer.hasRemaining()) return emptyList()
        val seg = buffer.asSlice()
        val items = decodeSequenceSegment(seg, config, initialDepth = initialDepth)
        buffer.position(buffer.limit())
        return items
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
    fun validateCompleteSlice(
        cbor: MemorySegment,
        unsignedInitial: Int,
        typeName: String,
    ) {
        withBorrowedSliceParser(cbor, 0L, 0, SLICE_VALIDATION_CONFIG) { parser ->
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
    }
}

private const val KEY_NONE: Int = 0
private const val KEY_UINT: Int = 1
private const val KEY_NINT: Int = 2
private const val KEY_SIMPLE: Int = 3
private const val KEY_FLOAT: Int = 4
private const val KEY_BYTES: Int = 5
private const val KEY_TEXT: Int = 6
private const val KEY_COMPLEX: Int = 7

private const val MAX_RETAINED_TABLE_CAPACITY: Int = 512
private const val MAX_RETAINED_ARENA_BYTES: Int = 16_384
private const val MAX_RETAINED_FRAME_POOL_DEPTH: Int = 16_384

private const val STR_HASH_SEED: Long = -0x395b59544348b023L
private const val HASH_P0: Long = -0x61c8864680b583ebL
private const val HASH_P1: Long = -0x3c5a37a36834ced9L
private const val HASH_P2: Long = -0x6b28888f31c06b03L
private const val HASH_P3: Long = -0x1f8e2e61d311c8cbL
private const val HEX_DIGITS: String = "0123456789abcdef"

private val LONG_LE_UNALIGNED: ValueLayout.OfLong =
    ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)

private fun mixWord64(
    acc: Long,
    word: Long,
): Long {
    val x = acc xor word
    val lo = x * HASH_P0
    val hi = Math.unsignedMultiplyHigh(x, HASH_P0)
    return (lo xor hi) + HASH_P1
}

private fun avalanche64(v: Long): Long {
    var z = v
    z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
    z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
    return z xor (z ushr 31)
}

private fun hashStringSlice64(
    keyKind: Int,
    seg: MemorySegment,
    offset: Long,
    length: Long,
): Long {
    val major = if (keyKind == KEY_BYTES) 2 else 3
    var acc = STR_HASH_SEED xor (major.toLong() * HASH_P0)
    var pos = offset
    var rem = length
    while (rem >= 8L) {
        val word = seg.get(LONG_LE_UNALIGNED, pos)
        acc = mixWord64(acc, word)
        pos += 8L
        rem -= 8L
    }
    var tail = 0L
    var shift = 0
    while (rem > 0L) {
        val b = seg.get(ValueLayout.JAVA_BYTE, pos++).toLong() and 0xffL
        tail = tail or (b shl shift)
        shift += 8
        rem--
    }
    return finishStreamingHash64(acc, tail, shift ushr 3, length)
}

private fun finishStreamingHash64(
    acc: Long,
    tail: Long,
    tailLen: Int,
    totalLen: Long,
): Long {
    var h = acc
    if (tailLen > 0) {
        h = mixWord64(h, tail xor ((tailLen.toLong() and 0xffL) shl 56))
    }
    return avalanche64(mixWord64(h, totalLen))
}

private fun mixScalarSlot(
    state: Byte,
    bits: Long,
): Int {
    var z = bits + state.toLong() * HASH_P0
    z = (z xor (z ushr 33)) * -0xae502812aa7333L
    z = (z xor (z ushr 33)) * -0x3b314601e57a13adL
    return (z xor (z ushr 32)).toInt()
}

private fun mixHashToSlot(h: Long): Int = (h xor (h ushr 32)).toInt()

private fun mixBoundedSlot(
    k0: Long,
    k1: Long,
): Int {
    val m = k0 xor k1.rotateLeft(29)
    return (m xor (m ushr 32)).toInt()
}

private fun formatScalarKey(
    kind: Int,
    rawBits: Long,
): String =
    when (kind) {
        KEY_UINT -> rawBits.toULong().toString()
        KEY_NINT -> {
            if (rawBits >= 0L) {
                (-1L - rawBits).toString()
            } else {
                val magnitudeBytes = ByteArray(8)
                for (i in 0 until 8) {
                    magnitudeBytes[i] = (rawBits ushr ((7 - i) * 8)).toByte()
                }
                "-${BigInteger.ONE.add(BigInteger(1, magnitudeBytes))}"
            }
        }
        KEY_SIMPLE -> {
            when (val u = rawBits.toInt() and 0xff) {
                20 -> "false"
                21 -> "true"
                22 -> "null"
                23 -> "undefined"
                else -> "simple($u)"
            }
        }
        KEY_FLOAT -> {
            val v = Double.fromBits(rawBits)
            if (v == 0.0 && rawBits == Long.MIN_VALUE) "-0.0" else v.toString()
        }
        else -> ""
    }

private fun formatStringSamplePreview(
    text: String,
    truncated: Boolean,
    maxChars: Int,
): String {
    val sb = StringBuilder(text.length + 6)
    sb.append('"')
    for (ch in text) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> {
                if (ch.code < 0x20) {
                    sb.append("\\u")
                    sb.append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(ch)
                }
            }
        }
        if (sb.length >= maxChars) break
    }
    if (truncated) {
        sb.append("...")
    }
    sb.append('"')
    if (sb.length > maxChars) {
        sb.setLength(maxOf(0, maxChars - 3))
        sb.append("...")
    }
    return sb.toString()
}

private fun isSimpleAsciiIdent(s: String): Boolean {
    if (s.isEmpty() || s.length > MAX_KEY_PREVIEW_STRING_CHARS) return false
    if (!isAsciiIdentStart(s[0].code)) return false
    for (i in 1 until s.length) {
        if (!isAsciiIdentPart(s[i].code)) return false
    }
    return true
}

private fun isAsciiIdentStart(c: Int): Boolean =
    (c in 'a'.code..'z'.code) || (c in 'A'.code..'Z'.code) || c == '_'.code

private fun isAsciiIdentPart(c: Int): Boolean =
    isAsciiIdentStart(c) || (c in '0'.code..'9'.code)
