package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.ktx.readInt
import technology.westberg.kotlinx.cbor.ktx.readLong
import technology.westberg.kotlinx.cbor.ktx.readShort
import technology.westberg.kotlinx.cbor.model.*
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
    /** Active decoder configuration enforced by this parser. */
    public var config: CborDecoderConfig = initialConfig
        private set

    /**
     * Creates a streaming [CborParser] that reads incrementally from `pipe`.
     *
     * @param pipe Bounded asynchronous byte pipe supplying CBOR wire bytes.
     * @param config Decoder configuration controlling validation and resource bounds.
     * @param closePipeOnClose Whether closing this parser via [close] also closes `pipe`.
     */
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
    private var maxDocBytes: Long = config.streamConstraints.maxDocumentBytes
    private var maxColLen: Long = config.streamConstraints.maxCollectionLength
    private var maxStrBytes: Long = config.streamConstraints.maxStringBytes
    private var maxChunksCfg: Long = config.streamConstraints.maxChunks
    private var reqPreferredCfg: Boolean = config.requirePreferredSerialization
    private var allowIndefCfg: Boolean = config.allowIndefiniteLength

    private var window: MemorySegment = initialSliceSegment
    private var windowHeapArray: ByteArray? = if (pipeOrNull == null) extractHeapArray(initialSliceSegment) else null
    private var windowHeapBaseOffset: Int =
        if (windowHeapArray != null) extractHeapBaseOffset(initialSliceSegment, windowHeapArray) else 0
    private var windowPos: Long = 0L
    private var windowLen: Long = initialSliceCapacity
    private var windowCommittedPos: Long = 0L
    private var windowBaseOffset: Long = pipeOrNull?.totalBytesRead ?: initialSliceBaseOffset
    private var windowReadEpoch: Long = pipeOrNull?.readEpoch ?: 0L
    private val windowMeta = LongArray(2)
    private var closed: Boolean = false

    private val rootContext = CborReadContext.create(owner = this, parent = null, nestingDepth = 0)
    private var stackMajor: ByteArray = ByteArray(16)
    private var stackIndefinite: BooleanArray = BooleanArray(16)
    private var stackDeclaredLen: LongArray = LongArray(16)
    private var stackRemaining: LongArray = LongArray(16)
    private var stackIndex: LongArray = LongArray(16)
    private var stackInValue: BooleanArray = BooleanArray(16)
    private var stackStartOffset: LongArray = LongArray(16)
    private var stackTagCount: IntArray = IntArray(16)
    private var stackSemanticMark: IntArray = IntArray(16)
    private var stackCanonicalMark: IntArray = IntArray(16)
    private var frameSlots: Array<ParserFrame?> = arrayOfNulls(16)

    @Suppress("unused")
    private var framePool: List<ParserFrame?> = frameSlots.asList()
    private var depth: Int = 0
    private var enclosingTagDepth: Int = 0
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

    /** Most recently emitted [CborTokenType], or `null` before the first token, after EOF, or when closed. */
    public var currentToken: CborTokenType? = null
        private set

    /** Monotonic byte offset from stream or slice byte zero where [currentToken] starts. */
    public var currentOffset: Long = 0L
        private set
    private var currentItemStartOffset: Long = 0L
    private var currentItemWindowStart: Long = -1L
    private val currentHeaderBytes = ByteArray(9)
    private var currentHeaderLen: Int = 0

    private var rawArgument: ULong = 0uL

    /**
     * Declared definite byte length or element/pair count of [currentToken], or `-1L` for indefinite-length or non-sized tokens.
     */
    public var currentLength: Long = -1L
        private set

    /** Whether [currentToken] is an indefinite-length container or indefinite-length string marker. */
    public var isCurrentIndefinite: Boolean = false
        private set

    /** Decoded IEEE 754 floating-point value when [currentToken] is [CborTokenType.FLOAT]. */
    public var floatValue: Double = 0.0
        private set

    /** Encoded IEEE 754 wire width in bytes (`2`, `4`, or `8`) when [currentToken] is [CborTokenType.FLOAT], or `0` otherwise. */
    public var floatWidthBytes: Int = 0
        private set

    // Definite string payload streaming state

    /** Remaining unread payload bytes for the current definite [CborTokenType.BYTE_STRING] or [CborTokenType.TEXT_STRING] token. */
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
    private var activeOrderSpoolCaptures: Int = 0
    private var activeFullMapFrames: Int = 0
    private var sharedComplexKeyPool: KeySlabPool? = null
    private var sharedOrderKeySpool: CompactionSpool? = null
    private var sharedCanonicalKeySpool: CompactionSpool? = null
    private var activeKeyCanonicalizers: Int = 0
    private val parserKeyCanonicalizer = StreamingKeyCanonicalizer()
    private var activeSemanticHashers: Int = 0
    private val parserSemanticHasher = SemanticKeyHasher()
    private var activeStringKeyFrame: ParserFrame? = null
    private var lazyWindowFrames: Array<ParserFrame?> = arrayOfNulls(8)
    private var lazyWindowFrameCount: Int = 0
    private var currentTokenCompletedItem: Boolean = false

    // Lazily cached preview config and slice parser for composite/tagged map keys
    private var cachedPreviewConfig: CborDecoderConfig? = null
    private var cachedPreviewParser: CborParser? = null

    // Active iterative tree materialization state (for paged wire slabs & suppression of redundant key tracking)
    private val pipeSlabPager: WireSlabPager? = if (pipeOrNull != null) WireSlabPager() else null
    private var activeTreeBuildBaseDepth: Int = -1
    private var unvalidatedSubtreeBaseDepth: Int = -1
    private var activeTreeStartStreamOffset: Long = -1L
    private var activeTreePager: WireSlabPager? = null
    private var suppressMapKeyStateForTreeBuild: Boolean = false
    private var permissiveMapKeyBaseDepth: Int = -1
    private var treeFramePool: Array<TreeFrame?> = arrayOfNulls(16)
    private var activeTreeDepth: Int = 0
    private var mutableChildrenStack: Array<CborDataItem?> = arrayOfNulls(16)
    private var mutableChildrenCount: Int = 0
    private var lastMaterializedRootBodyStart: Long = 0L

    /** Whether this parser has been closed via [close]. */
    public val isClosed: Boolean
        get() = closed

    @get:JvmSynthetic
    internal val isInMemorySlice: Boolean
        get() = pipeOrNull == null

    private val sourceCapacity: Long
        get() = pipeOrNull?.capacity ?: initialSliceCapacity

    /** Current monotonic byte cursor offset from stream or slice byte zero. */
    public val streamOffset: Long
        get() {
            syncWindowWithPipe()
            return windowBaseOffset + windowPos
        }

    /** Current container nesting depth (`0` at the root outside any array, map, or indefinite string). */
    public val nestingDepth: Int
        get() = depth

    /** Pooled [CborReadContext] describing the innermost open container or root context. */
    public val readContext: CborReadContext
        get() = if (depth == 0) rootContext else frameAt(depth - 1).context

    /**
     * Textual name of the active map key for the current token, or `null` when not positioned inside a map entry.
     *
     * @throws CborException If resolving a deferred UTF-8 map key slice encounters invalid UTF-8.
     */
    @get:Throws(CborException::class)
    public val currentName: String?
        get() =
            if (currentToken?.isStructureStart == true) {
                if (depth <= 1) null else resolveFrameCurrentNameByIndex(depth - 2)
            } else {
                if (depth == 0) null else resolveFrameCurrentNameByIndex(depth - 1)
            }

    /** Declared definite element or entry count of the innermost open definite array or map, or `-1L` otherwise. */
    public val expectedLength: Long
        get() {
            if (depth == 0) return -1L
            val top = depth - 1
            return if (stackMajor[top].toInt() in 4..5 && !stackIndefinite[top]) stackDeclaredLen[top] else -1L
        }

    /** Remaining element or entry count of the innermost open definite array or map, or `-1L` otherwise. */
    public val remainingExpectedLength: Long
        get() {
            if (depth == 0) return -1L
            val top = depth - 1
            return if (stackMajor[top].toInt() in 4..5 && !stackIndefinite[top]) stackRemaining[top] else -1L
        }

    /** Whether one or more CBOR semantic tags are active on [currentToken]. */
    public val hasCurrentTag: Boolean
        get() = activeTagCount > 0

    /**
     * Raw unsigned 64-bit CBOR argument of [currentToken] for integer, tag, or simple-value tokens.
     *
     * For [CborTokenType.NEGATIVE_INTEGER], this is the raw CBOR argument `n` representing `-1 - n`.
     * Exposed to Java as `getUlongValue()` returning the raw 64-bit bit pattern as a `long`.
     *
     * @throws IllegalStateException If [currentToken] is not `UNSIGNED_INTEGER`, `NEGATIVE_INTEGER`, `TAG`, or `SIMPLE_VALUE`.
     */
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

    /**
     * Signed 64-bit integer value of [currentToken] when it fits in [Long].
     *
     * @throws IllegalStateException If [currentToken] is neither [CborTokenType.UNSIGNED_INTEGER] nor [CborTokenType.NEGATIVE_INTEGER].
     * @throws CborException If the CBOR integer overflows signed [Long] (`< Long.MIN_VALUE` or `> Long.MAX_VALUE`).
     */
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

    /**
     * Signed 32-bit integer value of [currentToken] when it fits in [Int].
     *
     * @throws IllegalStateException If [currentToken] is neither [CborTokenType.UNSIGNED_INTEGER] nor [CborTokenType.NEGATIVE_INTEGER].
     * @throws CborException If the CBOR integer overflows signed [Int].
     */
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

    /**
     * Exact [BigInteger] value of [currentToken], supporting the full CBOR major type 0 and 1 integer range without overflow.
     *
     * @throws IllegalStateException If [currentToken] is neither [CborTokenType.UNSIGNED_INTEGER] nor [CborTokenType.NEGATIVE_INTEGER].
     */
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

    /**
     * Innermost active unsigned 64-bit semantic tag number on the current [CborTokenType.TAG] or its enclosed value token.
     *
     * Java callers may prefer [tagLongValue], which exposes the same unsigned 64-bit bit pattern as a `long`.
     *
     * @throws IllegalStateException If [hasCurrentTag] is `false`.
     */
    @get:JvmName("getTagValue")
    public val tagValue: ULong
        get() {
            check(activeTagCount > 0) {
                "tagValue requires TAG token or enclosed tagged value, got $currentToken"
            }
            return activeInnermostTag
        }

    /**
     * Innermost active 64-bit unsigned tag bits as a Java-friendly `long` (interpret unsigned with `Long.toUnsignedString`).
     *
     * @throws IllegalStateException If [hasCurrentTag] is `false`.
     */
    public val tagLongValue: Long
        get() = tagValue.toLong()

    /**
     * Active tag chain (outermost to innermost) attached to the current [CborTokenType.TAG] or its enclosed value token.
     *
     * Returned as raw 64-bit unsigned tag bit patterns in Java-friendly [Long] form (empty when untagged).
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

    /**
     * Kotlin-only active tag chain (outermost to innermost) as unsigned [ULong] values.
     *
     * Hidden from Java callers via `@get:JvmSynthetic`; Java callers should use [currentTags].
     */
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

    /**
     * Unsigned 8-bit simple value code when [currentToken] is [CborTokenType.SIMPLE_VALUE].
     *
     * Java callers may prefer [simpleByteValue], which exposes the same 8-bit unsigned bit pattern as a `byte`.
     *
     * @throws IllegalStateException If [currentToken] is not [CborTokenType.SIMPLE_VALUE].
     */
    @get:JvmName("getSimpleValue")
    public val simpleValue: UByte
        get() {
            check(currentToken == CborTokenType.SIMPLE_VALUE) { "simpleValue requires SIMPLE_VALUE token, got $currentToken" }
            return rawArgument.toUByte()
        }

    /**
     * Raw 8-bit unsigned simple value bits as a Java-friendly `byte` (mask with `0xff`).
     *
     * @throws IllegalStateException If [currentToken] is not [CborTokenType.SIMPLE_VALUE].
     */
    public val simpleByteValue: Byte
        get() = simpleValue.toByte()

    /**
     * Boolean value when [currentToken] is [CborTokenType.SIMPLE_VALUE] with code `20` (`false`) or `21` (`true`).
     *
     * @throws IllegalStateException If [currentToken] is not [CborTokenType.SIMPLE_VALUE].
     * @throws CborException If the simple value code is neither `20` nor `21`.
     */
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

    /**
     * Formats the bounded container path from the root (`"$"`) down to the current parser depth.
     *
     * @return A bounded path expression suitable for diagnostics and error reporting.
     */
    public fun containerPath(): String = buildContainerPath(depth)

    @JvmSynthetic
    internal fun buildContainerPathUpTo(frameCount: Int): String = buildContainerPath(frameCount)

    @JvmSynthetic
    internal fun enclosingTagDepthUpTo(frameCount: Int): Int {
        val limit = frameCount.coerceIn(0, depth)
        var sum = 0
        for (i in 0 until limit) {
            sum += stackTagCount[i]
        }
        return sum
    }

    @JvmSynthetic
    internal fun stackMajorAt(idx: Int): Int = stackMajor[idx].toInt()

    @JvmSynthetic
    internal fun stackStartOffsetAt(idx: Int): Long = stackStartOffset[idx]

    @JvmSynthetic
    internal fun stackIndefiniteAt(idx: Int): Boolean = stackIndefinite[idx]

    @JvmSynthetic
    internal fun stackDeclaredLenAt(idx: Int): Long = stackDeclaredLen[idx]

    @JvmSynthetic
    internal fun stackRemainingAt(idx: Int): Long = stackRemaining[idx]

    @JvmSynthetic
    internal fun stackIndexAt(idx: Int): Long = stackIndex[idx]

    @JvmSynthetic
    internal fun stackInValueAt(idx: Int): Boolean = stackInValue[idx]

    @JvmSynthetic
    internal fun frameHasFieldIdAt(idx: Int): Boolean =
        idx in 0 until depth && frameSlots[idx]?.hasFieldId == true

    @JvmSynthetic
    internal fun frameFieldIdValueAt(idx: Int): Long =
        frameSlots[idx]?.fieldIdValue ?: 0L

    private fun ensureStackCapacity(requiredIdx: Int) {
        if (requiredIdx < stackMajor.size) return
        var newCap = stackMajor.size * 2
        while (newCap <= requiredIdx) {
            newCap *= 2
        }
        stackMajor = stackMajor.copyOf(newCap)
        stackIndefinite = stackIndefinite.copyOf(newCap)
        stackDeclaredLen = stackDeclaredLen.copyOf(newCap)
        stackRemaining = stackRemaining.copyOf(newCap)
        stackIndex = stackIndex.copyOf(newCap)
        stackInValue = stackInValue.copyOf(newCap)
        stackStartOffset = stackStartOffset.copyOf(newCap)
        stackTagCount = stackTagCount.copyOf(newCap)
        stackSemanticMark = stackSemanticMark.copyOf(newCap)
        stackCanonicalMark = stackCanonicalMark.copyOf(newCap)
        frameSlots = frameSlots.copyOf(newCap)
        framePool = frameSlots.asList()
    }

    private fun frameAt(idx: Int): ParserFrame {
        if (idx >= frameSlots.size) ensureStackCapacity(idx)
        return frameSlots[idx] ?: ParserFrame(owner = this, frameIndex = idx).also { frameSlots[idx] = it }
    }

    private fun trimFrameStacks() {
        stackMajor = ByteArray(16)
        stackIndefinite = BooleanArray(16)
        stackDeclaredLen = LongArray(16)
        stackRemaining = LongArray(16)
        stackIndex = LongArray(16)
        stackInValue = BooleanArray(16)
        stackStartOffset = LongArray(16)
        stackTagCount = IntArray(16)
        stackSemanticMark = IntArray(16)
        stackCanonicalMark = IntArray(16)
        frameSlots = arrayOfNulls(16)
        framePool = frameSlots.asList()
    }

    private fun syncCachedConfigFields(cfg: CborDecoderConfig) {
        effectiveMaxDepth = minOf(cfg.maxNestingDepth, cfg.streamConstraints.maxNestingDepth).toLong()
        maxDocBytes = cfg.streamConstraints.maxDocumentBytes
        maxColLen = cfg.streamConstraints.maxCollectionLength
        maxStrBytes = cfg.streamConstraints.maxStringBytes
        maxChunksCfg = cfg.streamConstraints.maxChunks
        reqPreferredCfg = cfg.requirePreferredSerialization
        allowIndefCfg = cfg.allowIndefiniteLength
    }

    @JvmSynthetic
    internal fun hasCachedText(): Boolean = cachedText != null

    @JvmSynthetic
    internal fun hasCachedBytes(): Boolean = cachedBytes != null

    @JvmSynthetic
    internal fun hasCachedMaterializedText(): Boolean = cachedMaterializedString is CborTextString

    @JvmSynthetic
    internal fun hasCachedMaterializedBytes(): Boolean = cachedMaterializedString is CborByteString

    @JvmSynthetic
    internal fun payloadBytesRead(): Long = payloadBytesReadSoFar

    @JvmSynthetic
    internal fun hasCompletedStringInWindow(): Boolean =
        !pendingStringCompletion &&
            remainingPayloadBytes == 0L &&
            payloadBytesReadSoFar == currentLength &&
            (currentLength == 0L || (currentItemWindowStart >= 0L && windowPos >= currentLength))

    @JvmSynthetic
    internal fun ensureUnreadDefinitePayload(kind: String) {
        if (!pendingStringCompletion || payloadBytesReadSoFar != 0L) {
            throw CborException(
                "Cannot read or copy full $kind at offset $currentOffset after readPayloadBytes consumed $payloadBytesReadSoFar of $currentLength bytes",
                offset = currentOffset,
                containerPath = containerPath(),
            )
        }
    }

    @JvmSynthetic
    internal fun ensureInMemorySlicePayloadAvailable() {
        if (isInMemorySlice && windowLen - windowPos < remainingPayloadBytes) {
            val avail = windowLen - windowPos
            if (avail > 0L && activeKeyCaptures > 0) {
                appendWindowRangeToActiveKeys(windowPos, windowLen)
            }
            val unreadSoFar = payloadBytesReadSoFar + avail
            windowPos = windowLen
            consumeWindowUpTo(windowLen)
            remainingPayloadBytes = 0L
            utf8Needed = 0
            utf8CheckSecond = false
            pendingStringSuppressValidation = false
            pendingStringCompletion = false
            currentItemWindowStart = -1L
            onItemCompleted(suppressValidationError = true)
            failIncompleteOrTruncated(currentOffset, unreadCount = unreadSoFar)
        }
    }

    /**
     * Emits all remaining tokens from this parser as a cold [Flow].
     *
     * @return A cold [Flow] emitting each [CborTokenType] until clean EOF or parser closure.
     */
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
     * Uses a non-suspending fast path for tokens residing within the current input window and falls back
     * to a suspending slow-path refill only across chunk boundaries or at end-of-stream, avoiding per-token
     * coroutine state-machine allocations.
     *
     * @return The next [CborTokenType], or `null` at clean EOF or when closed.
     * @throws CborException If malformed CBOR, invalid UTF-8, or a [CborDecoderConfig] constraint violation is encountered.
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
     * Advances the parser by one token and returns the decoded map key name when positioned at map-key position.
     *
     * Returns the decoded text string (consuming all chunks for an indefinite text string) or decimal string
     * representation of an integer key. When invoked outside map-key position (such as at root, inside an array,
     * or at a map value), this method still advances the parser by one token before returning `null`. Also returns
     * `null` on [CborTokenType.END_MAP], non-string/non-integer keys, clean EOF, or when closed.
     *
     * @return The decoded field name or integer key string, or `null` otherwise.
     * @throws CborException If malformed CBOR, invalid UTF-8, or a [CborDecoderConfig] constraint violation is encountered.
     */
    @Throws(CborException::class)
    public suspend fun nextFieldName(): String? {
        if (closed) return null
        if (depth == 0) {
            nextToken()
            return null
        }
        val topIdx = depth - 1
        if (stackMajor[topIdx].toInt() != 5 || stackInValue[topIdx]) {
            nextToken()
            return null
        }
        val top = frameAt(topIdx)
        val tok = nextToken() ?: return null
        if (tok == CborTokenType.END_MAP) return null
        return when (tok) {
            CborTokenType.TEXT_STRING, CborTokenType.START_INDEFINITE_TEXT_STRING -> readText()
            CborTokenType.UNSIGNED_INTEGER, CborTokenType.NEGATIVE_INTEGER -> {
                val formatted = if (top.hasFieldId) top.fieldIdValue.toString() else bigIntegerValue.toString()
                top.cachedCurrentName = formatted
                formatted
            }
            else -> null
        }
    }

    private fun prepareNextTokenTransition() {
        if (pipeOrNull != null) {
            syncWindowWithPipe()
        }
        if (cachedText != null) cachedText = null
        if (cachedBytes != null) cachedBytes = null
        if (cachedMaterializedString != null) cachedMaterializedString = null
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
        if (activeKeyCanonicalizers > 0) {
            notifyCanonicalEndDefiniteString()
        }
        onItemCompleted()
    }

    private fun tryNextTokenFast(): CborTokenType? = tryNextTokenFast(true)

    private fun tryNextTokenFast(allowRefill: Boolean): CborTokenType? {
        if (pendingStringCompletion) {
            val rem = remainingPayloadBytes
            if (windowLen - windowPos < rem) return null
            completeDefiniteStringInWindow(rem)
        }

        if (pendingTagDepth == 0 && depth > 0) {
            val topIdx = depth - 1
            if (!stackIndefinite[topIdx] && stackRemaining[topIdx] == 0L) {
                val topMajor = stackMajor[topIdx].toInt()
                depth = topIdx
                enclosingTagDepth -= stackTagCount[topIdx]
                if (topMajor == 5) {
                    frameSlots[topIdx]?.let(::onFramePopped)
                }
                val endOffset = windowBaseOffset + windowPos
                currentOffset = endOffset
                currentItemStartOffset = endOffset
                currentItemWindowStart = -1L
                currentHeaderLen = 0
                currentLength = -1L
                isCurrentIndefinite = false
                val endTok = if (topMajor == 4) CborTokenType.END_ARRAY else CborTokenType.END_MAP
                currentToken = endTok
                if (activeSemanticHashers > 0) {
                    notifySemanticEndContainer()
                }
                if (activeKeyCanonicalizers > 0) {
                    notifyCanonicalEndContainer()
                }
                onItemCompleted()
                return endTok
            }
        }

        if (windowPos >= windowLen && (!allowRefill || !tryEnsureWindowReadable())) {
            return null
        }

        val avail = windowLen - windowPos
        val heapArr = windowHeapArray
        val initial =
            if (heapArr != null) {
                heapArr[windowHeapBaseOffset + windowPos.toInt()].toInt() and 0xff
            } else {
                window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
            }
        val parentIdx = depth - 1
        val parentMajor = if (parentIdx >= 0) stackMajor[parentIdx].toInt() else -1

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
                        reqPreferredCfg &&
                            pendingTagDepth > 0 &&
                            (innermostPendingTag == 2uL || innermostPendingTag == 3uL)
                    ) ||
                        (parentMajor == 2 && frameSlots[parentIdx]?.let { it.bignumTag != 0uL && !it.bignumSawFirstByte } == true)
                if (checkBignum && avail < headerNeeded + 1L) {
                    return null
                }
            }
        }

        return decodeInWindowToken(initial, parentIdx, parentMajor)
    }

    private fun decodeInWindowToken(
        initial: Int,
        parentIdx: Int,
        parentMajor: Int,
    ): CborTokenType {
        val tokenStartOffset = windowBaseOffset + windowPos
        if (pendingTagDepth == 0) {
            if (initial != 0xff && parentIdx >= 0 && stackIndefinite[parentIdx]) {
                validateParentIndefiniteCapacityBeforeChild(parentIdx, parentMajor, tokenStartOffset, initial)
            }
            currentItemStartOffset = tokenStartOffset
            currentItemWindowStart = windowPos
            if (pendingTagRawSpool.size != 0) {
                pendingTagRawSpool.reset()
            }
            if (initial != 0xff && parentMajor == 5 &&
                (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
            ) {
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
                return finishBreakToken(tokenStartOffset, initial, parentIdx, parentMajor)
            }

            if (parentMajor in 2..3 && (major != parentMajor || info == 31)) {
                fail(
                    "Indefinite ${containerKind(parentMajor)} chunks must be untagged definite strings of the same type",
                    tokenStartOffset,
                    initial,
                )
            }
            if (info == 31 && major !in 2..5) {
                fail("Indefinite length is invalid for major type $major", tokenStartOffset, initial)
            }
            if (info == 31 && !allowIndefCfg) {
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
                parentIdx = parentIdx,
                parentMajor = parentMajor,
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
            val topIdx = depth - 1
            if (!stackIndefinite[topIdx] && stackRemaining[topIdx] == 0L) {
                val topMajor = stackMajor[topIdx].toInt()
                depth = topIdx
                enclosingTagDepth -= stackTagCount[topIdx]
                if (topMajor == 5) {
                    frameSlots[topIdx]?.let(::onFramePopped)
                }
                currentOffset = streamOffset
                currentItemStartOffset = currentOffset
                currentItemWindowStart = -1L
                currentHeaderLen = 0
                currentLength = -1L
                isCurrentIndefinite = false
                val endTok = if (topMajor == 4) CborTokenType.END_ARRAY else CborTokenType.END_MAP
                currentToken = endTok
                if (activeSemanticHashers > 0) {
                    notifySemanticEndContainer()
                }
                if (activeKeyCanonicalizers > 0) {
                    notifyCanonicalEndContainer()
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

        val parentIdx = depth - 1
        val parentMajor = if (parentIdx >= 0) stackMajor[parentIdx].toInt() else -1
        val tokenStartOffset = streamOffset
        val initial = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
        if (pendingTagDepth == 0) {
            if (initial != 0xff && parentIdx >= 0 && stackIndefinite[parentIdx]) {
                validateParentIndefiniteCapacityBeforeChild(parentIdx, parentMajor, tokenStartOffset, initial)
            }
            currentItemStartOffset = tokenStartOffset
            currentItemWindowStart = windowPos
            pendingTagRawSpool.reset()
            if (initial != 0xff && parentMajor == 5 &&
                (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
            ) {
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
                return finishBreakToken(tokenStartOffset, initial, parentIdx, parentMajor)
            }

            if (parentMajor in 2..3 && (major != parentMajor || info == 31)) {
                fail(
                    "Indefinite ${containerKind(parentMajor)} chunks must be untagged definite strings of the same type",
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
                    !isSubtreeValidationSuspended() &&
                    (innerTag == 2uL || innerTag == 3uL)
                ) {
                    if (!tryEnsureWindowReadable()) {
                        failIncompleteOrTruncated(tokenStartOffset, unreadCount = currentHeaderLen.toLong())
                    }
                    val firstPayloadByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
                    if (firstPayloadByte == 0) {
                        pendingTagDepth = 0
                        innermostPendingTag = 0uL
                        armPendingStringPayload(arg, isText = false, suppressValidation = true)
                        fail("Non-preferred leading zero byte in bignum tag $innerTag", streamOffset, 0)
                    }
                }
                if (parentMajor == 2) {
                    val parent = frameAt(parentIdx)
                    if (parent.bignumTag != 0uL && !parent.bignumSawFirstByte) {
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
            }

            return dispatchDecodedToken(
                tokenStartOffset = tokenStartOffset,
                initial = initial,
                major = major,
                info = info,
                arg = arg,
                parentIdx = parentIdx,
                parentMajor = parentMajor,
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
            val topIdx = depth - 1
            if (!stackIndefinite[topIdx] && stackRemaining[topIdx] == 0L) {
                val topMajor = stackMajor[topIdx].toInt()
                depth = topIdx
                enclosingTagDepth -= stackTagCount[topIdx]
                if (topMajor == 5) {
                    frameSlots[topIdx]?.let(::onFramePopped)
                }
                currentOffset = streamOffset
                currentItemStartOffset = currentOffset
                currentItemWindowStart = -1L
                currentHeaderLen = 0
                currentLength = -1L
                isCurrentIndefinite = false
                val endTok = if (topMajor == 4) CborTokenType.END_ARRAY else CborTokenType.END_MAP
                currentToken = endTok
                if (activeSemanticHashers > 0) {
                    notifySemanticEndContainer()
                }
                if (activeKeyCanonicalizers > 0) {
                    notifyCanonicalEndContainer()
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

        val parentIdx = depth - 1
        val parentMajor = if (parentIdx >= 0) stackMajor[parentIdx].toInt() else -1
        val tokenStartOffset = streamOffset
        val initialPeek = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
        if (pendingTagDepth == 0) {
            if (initialPeek != 0xff && parentIdx >= 0 && stackIndefinite[parentIdx]) {
                validateParentIndefiniteCapacityBeforeChild(parentIdx, parentMajor, tokenStartOffset, initialPeek)
            }
            currentItemStartOffset = tokenStartOffset
            currentItemWindowStart = windowPos
            pendingTagRawSpool.reset()
            if (initialPeek != 0xff && parentMajor == 5 &&
                (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
            ) {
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
                return finishBreakToken(tokenStartOffset, initial, parentIdx, parentMajor)
            }

            if (parentMajor in 2..3 && (major != parentMajor || info == 31)) {
                fail(
                    "Indefinite ${containerKind(parentMajor)} chunks must be untagged definite strings of the same type",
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
                    !isSubtreeValidationSuspended() &&
                    (innerTag == 2uL || innerTag == 3uL)
                ) {
                    val firstPayloadByte = peekNextByteOrFailTruncated(tokenStartOffset)
                    if (firstPayloadByte == 0) {
                        pendingTagDepth = 0
                        innermostPendingTag = 0uL
                        armPendingStringPayload(arg, isText = false, suppressValidation = true)
                        fail("Non-preferred leading zero byte in bignum tag $innerTag", streamOffset, 0)
                    }
                }
                if (parentMajor == 2) {
                    val parent = frameAt(parentIdx)
                    if (parent.bignumTag != 0uL && !parent.bignumSawFirstByte) {
                        val firstPayloadByte = peekNextByteOrFailTruncated(tokenStartOffset)
                        parent.bignumSawFirstByte = true
                        if (firstPayloadByte == 0) {
                            parent.bignumLeadingZero = true
                        }
                    }
                }
            }

            return dispatchDecodedToken(
                tokenStartOffset = tokenStartOffset,
                initial = initial,
                major = major,
                info = info,
                arg = arg,
                parentIdx = parentIdx,
                parentMajor = parentMajor,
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
        parentIdx: Int,
        parentMajor: Int,
        tokenStartOffset: Long,
        initial: Int,
    ) {
        if (!stackIndefinite[parentIdx]) return
        when (parentMajor) {
            2, 3 -> {
                val maxChunks = maxChunksCfg
                if (stackIndex[parentIdx] >= maxChunks) {
                    fail(
                        "Indefinite CBOR ${containerKind(parentMajor)} chunk count exceeds maxChunks ($maxChunks)",
                        tokenStartOffset,
                        initial,
                    )
                }
            }
            4 -> {
                val maxLen = maxColLen
                if (stackIndex[parentIdx] >= maxLen) {
                    fail(
                        "Indefinite CBOR array length exceeds maxCollectionLength ($maxLen)",
                        tokenStartOffset,
                        initial,
                    )
                }
            }
            5 -> {
                if (!stackInValue[parentIdx]) {
                    val maxLen = maxColLen
                    if (stackIndex[parentIdx] >= maxLen) {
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
        val currentOffsetAfterHdr = if (pipeOrNull == null) windowBaseOffset + windowPos else streamOffset
        if (currentOffsetAfterHdr - documentStartOffset > maxDocBytes) {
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
        parentIdx: Int,
        parentMajor: Int,
    ): CborTokenType {
        if (pendingTagDepth > 0) {
            fail("Unexpected break after tag $innermostPendingTag", tokenStartOffset, initial)
        }
        if (parentIdx < 0) {
            fail("Unexpected break at root", tokenStartOffset, initial)
        }
        if (parentMajor == 5 && stackInValue[parentIdx]) {
            fail("Unexpected break in map value", tokenStartOffset, initial)
        }
        if (!stackIndefinite[parentIdx]) {
            fail("Unexpected break in definite-length ${containerKind(parentMajor)}", tokenStartOffset, initial)
        }
        depth = parentIdx
        enclosingTagDepth -= stackTagCount[parentIdx]
        if (parentMajor == 5) {
            frameSlots[parentIdx]?.let(::onFramePopped)
        }
        if (parentMajor == 2) {
            val parent = frameSlots[parentIdx]
            if (parent != null && parent.bignumTag != 0uL) {
                if (parent.bignumLeadingZero) {
                    fail("Non-preferred leading zero byte in bignum tag ${parent.bignumTag}", stackStartOffset[parentIdx], initial)
                }
                if (parent.bignumTotalLen <= 8L) {
                    fail(
                        "Non-preferred bignum tag ${parent.bignumTag}: payload (${parent.bignumTotalLen} bytes) fits in 64-bit integer",
                        stackStartOffset[parentIdx],
                        initial,
                    )
                }
            }
        }
        currentItemWindowStart = -1L
        currentLength = -1L
        isCurrentIndefinite = true
        val endTok =
            when (parentMajor) {
                2 -> CborTokenType.END_INDEFINITE_BYTE_STRING
                3 -> CborTokenType.END_INDEFINITE_TEXT_STRING
                4 -> CborTokenType.END_ARRAY
                else -> CborTokenType.END_MAP
            }
        currentToken = endTok
        if (activeSemanticHashers > 0) {
            if (parentMajor in 2..3) {
                notifySemanticEndIndefiniteString()
            } else {
                notifySemanticEndContainer()
            }
        }
        if (activeKeyCanonicalizers > 0) {
            if (parentMajor in 2..3) {
                notifyCanonicalEndIndefiniteString()
            } else {
                notifyCanonicalEndContainer()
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
        parentIdx: Int,
        parentMajor: Int,
        inWindowBignumPeek: Boolean,
    ): CborTokenType {
        if (major == 6) {
            if (pendingTagDepth > 0 &&
                !isSubtreeValidationSuspended() &&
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
                    1L
            if (nextTagDepth > effectiveMaxDepth) {
                fail("CBOR tag nesting depth exceeds maxNestingDepth ($effectiveMaxDepth)", tokenStartOffset, initial)
            }
            if (pendingTagDepth == 1 && parentMajor == 5 && !stackInValue[parentIdx] &&
                (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
            ) {
                val parent = frameAt(parentIdx)
                if (parent.isPendingSingleTagKey) {
                    promotePendingSingleTagToComplex(parent, innermostPendingTag)
                }
            }
            val uTag = arg.toULong()
            if (activeKeyCanonicalizers > 0) {
                notifyCanonicalTag(info, uTag)
            }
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

        val itemTagCount = pendingTagDepth
        val hadTags = pendingTagDepth > 0
        val innerTag = innermostPendingTag
        pendingTagDepth = 0
        innermostPendingTag = 0uL

        if (hadTags &&
            !isSubtreeValidationSuspended() &&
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
                if ((!hadTags || itemTagCount == 1) && parentMajor == 5 && !stackInValue[parentIdx] &&
                    (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
                ) {
                    val parent = frameAt(parentIdx)
                    if (!hadTags) {
                        if (uArg <= Long.MAX_VALUE.toULong()) {
                            parent.hasFieldId = true
                            parent.fieldIdValue = uArg.toLong()
                        }
                        parent.setScalarKey(KEY_UINT, uArg.toLong(), uArg.toLong(), false, 0L)
                    } else if (parent.isPendingSingleTagKey) {
                        parent.setScalarKey(KEY_UINT, uArg.toLong(), uArg.toLong(), true, innerTag.toLong())
                    }
                }
                if (activeSemanticHashers > 0) {
                    notifySemanticScalar(0, uArg)
                }
                if (activeKeyCanonicalizers > 0) {
                    notifyCanonicalInteger(0, info, uArg)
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
                if ((!hadTags || itemTagCount == 1) && parentMajor == 5 && !stackInValue[parentIdx] &&
                    (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
                ) {
                    val parent = frameAt(parentIdx)
                    if (!hadTags) {
                        if (uArg <= Long.MAX_VALUE.toULong()) {
                            parent.hasFieldId = true
                            parent.fieldIdValue = uArg.toLong().inv()
                        }
                        parent.setScalarKey(KEY_NINT, uArg.toLong(), uArg.toLong(), false, 0L)
                    } else if (parent.isPendingSingleTagKey) {
                        parent.setScalarKey(KEY_NINT, uArg.toLong(), uArg.toLong(), true, innerTag.toLong())
                    }
                }
                if (activeSemanticHashers > 0) {
                    notifySemanticScalar(1, uArg)
                }
                if (activeKeyCanonicalizers > 0) {
                    notifyCanonicalInteger(1, info, uArg)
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
                        reqPreferredCfg &&
                        !isSubtreeValidationSuspended() &&
                        (innerTag == 2uL || innerTag == 3uL)
                    ) {
                        fail("Non-preferred indefinite-length byte string in bignum tag $innerTag", tokenStartOffset, initial)
                    }
                    if (hadTags && itemTagCount == 1 && parentMajor == 5 && !stackInValue[parentIdx] &&
                        (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
                    ) {
                        val parent = frameAt(parentIdx)
                        if (parent.isPendingSingleTagKey) {
                            parent.beginStringKey(
                                major = major,
                                indefinite = true,
                                hasSingleTag = true,
                                singleTag = innerTag.toLong(),
                            )
                            activeStringKeyFrame = parent
                        }
                    }
                    val bignumTag = 0uL
                    val semMark = if (activeSemanticHashers > 0) parserSemanticHasher.currentStackDepth() else 0
                    if (activeSemanticHashers > 0) {
                        notifySemanticStartIndefiniteString(major)
                    }
                    val canonMark =
                        if (activeKeyCanonicalizers > 0) {
                            notifyCanonicalStartIndefiniteString(major)
                        } else {
                            0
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
                        canonicalStackMark = canonMark,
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
                val maxStringBytes = maxStrBytes
                if (arg > maxStringBytes) {
                    fail(
                        "CBOR ${containerKind(major)} length ($arg bytes) exceeds maxStringBytes ($maxStringBytes)",
                        tokenStartOffset,
                        initial,
                    )
                }
                val currentOffAfterHdr = if (pipeOrNull == null) windowBaseOffset + windowPos else streamOffset
                val remainingDocBudget = maxDocBytes - (currentOffAfterHdr - documentStartOffset)
                if (arg > remainingDocBudget) {
                    fail(
                        "CBOR document size exceeds maxDocumentBytes ($maxDocBytes)",
                        tokenStartOffset,
                        initial,
                    )
                }
                if (parentMajor in 2..3) {
                    val parent = frameAt(parentIdx)
                    if (arg > maxStringBytes - parent.indefStringTotalBytes) {
                        fail(
                            "Indefinite CBOR ${containerKind(parentMajor)} total length exceeds maxStringBytes ($maxStringBytes)",
                            tokenStartOffset,
                            initial,
                        )
                    }
                    parent.indefStringTotalBytes += arg
                }

                if (major == 2) {
                    if (hadTags &&
                        reqPreferredCfg &&
                        !isSubtreeValidationSuspended() &&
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
                    if (parentMajor == 2 && arg > 0L) {
                        val parent = frameAt(parentIdx)
                        if (parent.bignumTag != 0uL) {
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
                }

                if (parentMajor == 5 && !stackInValue[parentIdx] &&
                    (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
                ) {
                    if (!hadTags) {
                        frameAt(parentIdx).setDefiniteStringKeyDeclaredLen(arg)
                    } else if (itemTagCount == 1) {
                        val parent = frameAt(parentIdx)
                        if (parent.isPendingSingleTagKey) {
                            parent.beginStringKey(
                                major = major,
                                indefinite = false,
                                hasSingleTag = true,
                                singleTag = innerTag.toLong(),
                            )
                            parent.setDefiniteStringKeyDeclaredLen(arg)
                            activeStringKeyFrame = parent
                        }
                    }
                }
                if (activeSemanticHashers > 0) {
                    notifySemanticStartDefiniteString(major)
                }
                if (activeKeyCanonicalizers > 0) {
                    notifyCanonicalStartDefiniteString(major, info, arg)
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
                if (info != 31 && arg > maxColLen) {
                    fail(
                        "CBOR ${containerKind(major)} length ($arg) exceeds maxCollectionLength ($maxColLen)",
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
                if (hadTags && itemTagCount == 1 && parentMajor == 5 && !stackInValue[parentIdx] &&
                    (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
                ) {
                    val parent = frameAt(parentIdx)
                    if (parent.isPendingSingleTagKey) {
                        promotePendingSingleTagToComplex(parent, innerTag)
                    }
                }
                val semMark = if (activeSemanticHashers > 0) parserSemanticHasher.currentStackDepth() else 0
                if (activeSemanticHashers > 0) {
                    if (major == 4) {
                        notifySemanticStartArray()
                    } else {
                        notifySemanticStartMap()
                    }
                }
                val canonMark =
                    if (activeKeyCanonicalizers > 0) {
                        notifyCanonicalStartContainer(major, info, arg)
                    } else {
                        0
                    }
                if (major == 4) {
                    pushArrayFrame(
                        startOffset = tokenStartOffset,
                        indefinite = info == 31,
                        remaining = arg,
                        tagCount = itemTagCount,
                        semanticStackMark = semMark,
                        canonicalStackMark = canonMark,
                    )
                    currentLength = arg
                    isCurrentIndefinite = info == 31
                    currentToken = CborTokenType.START_ARRAY
                    return CborTokenType.START_ARRAY
                }
                val tracking =
                    if (info == 31 || arg > 1L) {
                        effectiveMapKeyTracking()
                    } else {
                        MapKeyTracking.NONE
                    }
                pushFrame(
                    major = 5,
                    startOffset = tokenStartOffset,
                    indefinite = info == 31,
                    remaining = arg,
                    bignumTag = 0uL,
                    tagCount = itemTagCount,
                    mapKeyTracking = tracking,
                    semanticStackMark = semMark,
                    canonicalStackMark = canonMark,
                )
                currentLength = arg
                isCurrentIndefinite = info == 31
                currentToken = CborTokenType.START_MAP
                return CborTokenType.START_MAP
            }
            else -> {
                when (info) {
                    in 0..23 -> {
                        val uArg = arg.toULong()
                        rawArgument = uArg
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.SIMPLE_VALUE
                        if ((!hadTags || itemTagCount == 1) && parentMajor == 5 && !stackInValue[parentIdx] &&
                            (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
                        ) {
                            val parent = frameAt(parentIdx)
                            if (!hadTags || parent.isPendingSingleTagKey) {
                                parent.setScalarKey(
                                    KEY_SIMPLE,
                                    uArg.toLong(),
                                    (uArg and 0xffuL).toLong(),
                                    hadTags,
                                    if (hadTags) innerTag.toLong() else 0L,
                                )
                            }
                        }
                        if (activeSemanticHashers > 0) {
                            notifySemanticScalar(6, uArg)
                        }
                        if (activeKeyCanonicalizers > 0) {
                            notifyCanonicalSimple(uArg)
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
                        if ((!hadTags || itemTagCount == 1) && parentMajor == 5 && !stackInValue[parentIdx] &&
                            (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
                        ) {
                            val parent = frameAt(parentIdx)
                            if (!hadTags || parent.isPendingSingleTagKey) {
                                parent.setScalarKey(
                                    KEY_SIMPLE,
                                    uArg.toLong(),
                                    (uArg and 0xffuL).toLong(),
                                    hadTags,
                                    if (hadTags) innerTag.toLong() else 0L,
                                )
                            }
                        }
                        if (activeSemanticHashers > 0) {
                            notifySemanticScalar(6, uArg)
                        }
                        if (activeKeyCanonicalizers > 0) {
                            notifyCanonicalSimple(uArg)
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
                        if ((!hadTags || itemTagCount == 1) && parentMajor == 5 && !stackInValue[parentIdx] &&
                            (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
                        ) {
                            val parent = frameAt(parentIdx)
                            if (!hadTags || parent.isPendingSingleTagKey) {
                                val raw = v.toRawBits()
                                parent.setScalarKey(
                                    KEY_FLOAT,
                                    raw,
                                    if (v == 0.0) 0L else raw,
                                    hadTags,
                                    if (hadTags) innerTag.toLong() else 0L,
                                )
                            }
                        }
                        if (activeSemanticHashers > 0) {
                            notifySemanticFloat(v)
                        }
                        if (activeKeyCanonicalizers > 0) {
                            notifyCanonicalFloat16(halfBits, v)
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
                        if (reqPreferredCfg && shortestFloatByteWidth(v) < 4) {
                            fail("Non-preferred float32 encoding for $v", tokenStartOffset, initial)
                        }
                        floatValue = v
                        floatWidthBytes = 4
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.FLOAT
                        if ((!hadTags || itemTagCount == 1) && parentMajor == 5 && !stackInValue[parentIdx] &&
                            (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
                        ) {
                            val parent = frameAt(parentIdx)
                            if (!hadTags || parent.isPendingSingleTagKey) {
                                val raw = v.toRawBits()
                                parent.setScalarKey(
                                    KEY_FLOAT,
                                    raw,
                                    if (v == 0.0) 0L else raw,
                                    hadTags,
                                    if (hadTags) innerTag.toLong() else 0L,
                                )
                            }
                        }
                        if (activeSemanticHashers > 0) {
                            notifySemanticFloat(v)
                        }
                        if (activeKeyCanonicalizers > 0) {
                            notifyCanonicalFloatWide(4, v)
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
                        if (reqPreferredCfg && shortestFloatByteWidth(v) < 8) {
                            fail("Non-preferred float64 encoding for $v", tokenStartOffset, initial)
                        }
                        floatValue = v
                        floatWidthBytes = 8
                        currentLength = -1L
                        isCurrentIndefinite = false
                        currentToken = CborTokenType.FLOAT
                        if ((!hadTags || itemTagCount == 1) && parentMajor == 5 && !stackInValue[parentIdx] &&
                            (!suppressMapKeyStateForTreeBuild || parentIdx < activeTreeBuildBaseDepth)
                        ) {
                            val parent = frameAt(parentIdx)
                            if (!hadTags || parent.isPendingSingleTagKey) {
                                val raw = v.toRawBits()
                                parent.setScalarKey(
                                    KEY_FLOAT,
                                    raw,
                                    if (v == 0.0) 0L else raw,
                                    hadTags,
                                    if (hadTags) innerTag.toLong() else 0L,
                                )
                            }
                        }
                        if (activeSemanticHashers > 0) {
                            notifySemanticFloat(v)
                        }
                        if (activeKeyCanonicalizers > 0) {
                            notifyCanonicalFloatWide(8, v)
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
            reqPreferredCfg &&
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
            if (stackMajor[i].toInt() == 5 && !stackInValue[i]) return true
        }
        return false
    }

    private fun pushArrayFrame(
        startOffset: Long,
        indefinite: Boolean,
        remaining: Long,
        tagCount: Int,
        semanticStackMark: Int,
        canonicalStackMark: Int = 0,
    ) {
        val idx = depth
        if (idx >= stackMajor.size) {
            ensureStackCapacity(idx)
        }
        stackMajor[idx] = 4
        stackStartOffset[idx] = startOffset
        stackIndefinite[idx] = indefinite
        val decl = if (indefinite) -1L else remaining
        stackDeclaredLen[idx] = decl
        stackRemaining[idx] = decl
        stackIndex[idx] = 0L
        stackInValue[idx] = false
        stackTagCount[idx] = tagCount
        stackSemanticMark[idx] = semanticStackMark
        stackCanonicalMark[idx] = canonicalStackMark
        frameSlots[idx]?.resetForArray()
        depth = idx + 1
        enclosingTagDepth += tagCount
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
        canonicalStackMark: Int = 0,
    ) {
        val idx = depth
        if (idx >= stackMajor.size) {
            ensureStackCapacity(idx)
        }
        stackMajor[idx] = major.toByte()
        stackStartOffset[idx] = startOffset
        stackIndefinite[idx] = indefinite
        val decl = if (indefinite) -1L else remaining
        stackDeclaredLen[idx] = decl
        stackRemaining[idx] = decl
        stackIndex[idx] = 0L
        stackInValue[idx] = false
        stackTagCount[idx] = tagCount
        stackSemanticMark[idx] = semanticStackMark
        stackCanonicalMark[idx] = canonicalStackMark
        val boundedDeclaredMapEntries =
            if (major == 5 && !indefinite) {
                if (pipeOrNull == null) minOf(decl, (windowLen - windowPos).coerceAtLeast(0L) ushr 1) else decl
            } else {
                -1L
            }
        val frame = frameAt(idx)
        frame.resetNonArray(
            major = major,
            bignumTag = bignumTag,
            mapKeyTracking = mapKeyTracking,
            maxTrackedMapKeys = config.maxTrackedMapKeys,
            declaredMapEntries = boundedDeclaredMapEntries,
            maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
            skipMapState = suppressMapKeyStateForTreeBuild && idx >= activeTreeBuildBaseDepth,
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
        frame.clearOrderStateOnPop()
        if (frame.countedInFullMapFrames) {
            frame.countedInFullMapFrames = false
            if (--activeFullMapFrames <= 0) {
                activeFullMapFrames = 0
                resetSharedComplexKeyPool()
            }
        }
    }

    private fun ensureSharedComplexKeyPool(): KeySlabPool =
        sharedComplexKeyPool ?: KeySlabPool(maxRetainedSlabs = 4).also { sharedComplexKeyPool = it }

    private fun resetSharedComplexKeyPool() {
        sharedComplexKeyPool?.reset()
    }

    private fun ensureSharedOrderKeySpool(): CompactionSpool =
        sharedOrderKeySpool ?: CompactionSpool(256).also { sharedOrderKeySpool = it }

    private fun resetSharedOrderKeySpool() {
        sharedOrderKeySpool?.reset()
    }

    private fun ensureSharedCanonicalKeySpool(): CompactionSpool =
        sharedCanonicalKeySpool ?: CompactionSpool(256).also { sharedCanonicalKeySpool = it }

    private fun resetSharedCanonicalKeySpool() {
        sharedCanonicalKeySpool?.reset()
    }

    private fun maybeCompactSharedOrderKeySpool(upcomingBytes: Long) {
        val spool = sharedOrderKeySpool ?: return
        if (spool.size == 0) return
        var minPinned = spool.writeOffset
        var maxPinnedEnd = spool.baseOffset
        val hasActive = activeOrderSpoolCaptures > 0
        if (hasActive) {
            maxPinnedEnd = spool.writeOffset
        }
        for (i in 0 until depth) {
            val f = frameSlots[i] ?: continue
            val ms = f.mapStateOrNull() ?: continue
            if (ms.prevOrderInSpool && ms.hasPrevKey) {
                if (ms.prevOrderStart < minPinned) minPinned = ms.prevOrderStart
                val end = ms.prevOrderStart + ms.prevOrderLen
                if (end > maxPinnedEnd) maxPinnedEnd = end
            }
            if (ms.capturingOrderSpool && ms.hasOrderSpool) {
                if (ms.curOrderStart < minPinned) minPinned = ms.curOrderStart
            }
        }
        if (!hasActive && maxPinnedEnd < spool.writeOffset) {
            spool.truncate(maxPinnedEnd)
        }
        spool.maybeCompactPrefix(minPinned, upcomingBytes)
    }

    private fun maybeCompactSharedCanonicalKeySpool(upcomingBytes: Long) {
        val spool = sharedCanonicalKeySpool ?: return
        if (spool.size == 0) return
        var minPinned = spool.writeOffset
        var maxPinnedEnd = spool.baseOffset
        val activeMaterialized = activeKeyCanonicalizers > 0 && parserKeyCanonicalizer.isMaterialized
        if (activeMaterialized) {
            maxPinnedEnd = spool.writeOffset
        }
        for (i in 0 until depth) {
            val f = frameSlots[i] ?: continue
            val ms = f.mapStateOrNull() ?: continue
            if (ms.prevCanonInSpool && ms.hasPrevKey) {
                if (ms.prevCanonRawStart < minPinned) minPinned = ms.prevCanonRawStart
                if (ms.prevCanonRawEnd > maxPinnedEnd) maxPinnedEnd = ms.prevCanonRawEnd
            }
            if (ms.capturingCanonicalKey && ms.curCanonFromSpool) {
                if (ms.curCanonRawStart < minPinned) minPinned = ms.curCanonRawStart
            }
        }
        if (!activeMaterialized && maxPinnedEnd < spool.writeOffset) {
            spool.truncate(maxPinnedEnd)
        }
        spool.maybeCompactPrefix(minPinned, upcomingBytes)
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
     * Reads up to [maxLength] bytes from the current definite [CborTokenType.BYTE_STRING] or [CborTokenType.TEXT_STRING] payload into [dst].
     *
     * Writes into [dst] starting at [offset] and incrementally validates UTF-8 for text strings across chunk boundaries.
     * Returns `-1` when all payload bytes of the current string token have been read.
     *
     * @param dst Destination byte array.
     * @param offset Inclusive starting index within [dst].
     * @param maxLength Maximum number of payload bytes to read.
     * @return Number of bytes read, `0` when [maxLength] is `0`, or `-1` when the string payload is exhausted.
     * @throws IllegalArgumentException If [offset] and [maxLength] are out of bounds for [dst].
     * @throws IllegalStateException If [currentToken] is neither [CborTokenType.BYTE_STRING] nor [CborTokenType.TEXT_STRING].
     * @throws CborException If input is truncated or a text string contains invalid UTF-8.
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
        if (activeKeyCanonicalizers > 0) {
            notifyCanonicalStringPayload(window, startPos, avail.toLong())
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
     * Reads the complete byte payload of the current definite [CborTokenType.BYTE_STRING] or [CborTokenType.START_INDEFINITE_BYTE_STRING].
     *
     * When called on [CborTokenType.START_INDEFINITE_BYTE_STRING], consumes all constituent byte-string chunks and
     * advances [currentToken] to [CborTokenType.END_INDEFINITE_BYTE_STRING]. Repeated calls before [nextToken]
     * advances return the cached payload.
     *
     * @return The complete byte string payload.
     * @throws IllegalStateException If [currentToken] is neither [CborTokenType.BYTE_STRING] nor [CborTokenType.START_INDEFINITE_BYTE_STRING].
     * @throws CborException If the payload exceeds JVM array limits, is truncated, or violates [config].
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
        if (hasCompletedStringInWindow()) {
            val completedLen = checkArrayStringCapacity(currentLength, "Byte string")
            if (completedLen == 0) {
                cachedBytes = EMPTY_BYTES
                return EMPTY_BYTES
            }
            val out = ByteArray(completedLen)
            MemorySegment.copy(window, ValueLayout.JAVA_BYTE, windowPos - completedLen, out, 0, completedLen)
            cachedBytes = out
            return out
        }
        ensureUnreadDefinitePayload("byte string")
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
            if (activeKeyCanonicalizers > 0) {
                notifyCanonicalStringPayload(window, startPos, total.toLong())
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
     * Reads and decodes the complete UTF-8 string of the current definite [CborTokenType.TEXT_STRING] or [CborTokenType.START_INDEFINITE_TEXT_STRING].
     *
     * When called on [CborTokenType.START_INDEFINITE_TEXT_STRING], consumes all constituent text-string chunks and
     * advances [currentToken] to [CborTokenType.END_INDEFINITE_TEXT_STRING]. Repeated calls before [nextToken]
     * advances return the cached string.
     *
     * @return The complete decoded UTF-8 string.
     * @throws IllegalStateException If [currentToken] is neither [CborTokenType.TEXT_STRING] nor [CborTokenType.START_INDEFINITE_TEXT_STRING].
     * @throws CborException If the payload exceeds JVM array limits, is truncated, contains invalid UTF-8, or violates [config].
     */
    @Throws(CborException::class)
    public suspend fun readText(): String {
        cachedText?.let { return it }
        (cachedMaterializedString as? CborTextString)?.let { item ->
            checkArrayStringCapacity(currentLength, "Text string")
            val decoded = item.value
            if (depth > 0 && activeTagCount == 0 && stackMajor[depth - 1].toInt() == 5 && !stackInValue[depth - 1]) {
                frameAt(depth - 1).cachedCurrentName = decoded
            }
            cachedText = decoded
            return decoded
        }
        return when (currentToken) {
            CborTokenType.TEXT_STRING -> {
                readTextDefiniteInWindowOrNull()?.let { return it }
                val mapKeyFrame =
                    if (depth > 0 && activeTagCount == 0 && stackMajor[depth - 1].toInt() == 5 && !stackInValue[depth - 1]) {
                        frameAt(depth - 1)
                    } else {
                        null
                    }
                val total = checkArrayStringCapacity(remainingPayloadBytes, "Text string")
                val out = readDefinitePayloadIncremental(total)
                completeDefiniteStringPayload()
                val decoded = out.decodeToString()
                if (mapKeyFrame != null) {
                    mapKeyFrame.cachedCurrentName = decoded
                }
                cachedText = decoded
                decoded
            }
            CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                val savedTagCount = activeTagCount
                val savedInnermost = activeInnermostTag
                val mapKeyFrame =
                    if (depth > 1 && savedTagCount == 0 && stackMajor[depth - 2].toInt() == 5 && !stackInValue[depth - 2]) {
                        frameAt(depth - 2)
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
                    mapKeyFrame.cachedCurrentName = decoded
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
            if (depth > 0 && activeTagCount == 0 && stackMajor[depth - 1].toInt() == 5 && !stackInValue[depth - 1]) {
                frameAt(depth - 1)
            } else {
                null
            }
        if (hasCompletedStringInWindow()) {
            val completedLen = checkArrayStringCapacity(currentLength, "Text string")
            if (completedLen == 0) {
                if (mapKeyFrame != null) {
                    mapKeyFrame.cachedCurrentName = ""
                }
                cachedText = ""
                return ""
            }
            val bytes = ByteArray(completedLen)
            MemorySegment.copy(window, ValueLayout.JAVA_BYTE, windowPos - completedLen, bytes, 0, completedLen)
            val decoded = bytes.decodeToString()
            if (mapKeyFrame != null) {
                mapKeyFrame.cachedCurrentName = decoded
            }
            cachedText = decoded
            return decoded
        }
        ensureUnreadDefinitePayload("text string")
        val total = checkArrayStringCapacity(remainingPayloadBytes, "Text string")
        if (total == 0) {
            completeDefiniteStringPayload()
            if (mapKeyFrame != null) {
                mapKeyFrame.cachedCurrentName = ""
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
            if (activeKeyCanonicalizers > 0) {
                notifyCanonicalStringPayload(window, startPos, total.toLong())
            }
            windowPos = endPos
            payloadBytesReadSoFar += total
            remainingPayloadBytes = 0L
            completeDefiniteStringPayload()
            val decoded = bytes.decodeToString()
            if (mapKeyFrame != null) {
                mapKeyFrame.cachedCurrentName = decoded
            }
            cachedText = decoded
            return decoded
        }
        return null
    }

    @JvmSynthetic
    internal fun prevalidateDefiniteTextInWindowOrNull(): Boolean {
        val rem = remainingPayloadBytes
        if (windowLen - windowPos < rem) return false
        if (rem > 0L) {
            val startPos = windowPos
            val endPos = startPos + rem
            utf8Needed = 0
            utf8CheckSecond = false
            try {
                validateUtf8Chunk(window, startPos, endPos, isFinalChunk = true)
            } catch (e: CborException) {
                if (activeKeyCaptures > 0) {
                    appendWindowRangeToActiveKeys(startPos, endPos)
                }
                consumeWindowUpTo(endPos)
                payloadBytesReadSoFar += rem
                remainingPayloadBytes = 0L
                utf8Needed = 0
                utf8CheckSecond = false
                pendingStringSuppressValidation = false
                pendingStringCompletion = false
                currentItemWindowStart = -1L
                onItemCompleted(suppressValidationError = true)
                throw e
            }
        }
        return true
    }

    @JvmSynthetic
    internal suspend fun readValidatedDefiniteTextBytes(): ByteArray {
        ensureUnreadDefinitePayload("text string")
        ensureInMemorySlicePayloadAvailable()
        val total = checkArrayStringCapacity(remainingPayloadBytes, "Text string")
        val out = readDefinitePayloadIncremental(total)
        completeDefiniteStringPayload()
        return out
    }

    @JvmSynthetic
    internal fun readValidatedDefiniteTextBytesBlocking(): ByteArray {
        ensureUnreadDefinitePayload("text string")
        ensureInMemorySlicePayloadAvailable()
        val total = checkArrayStringCapacity(remainingPayloadBytes, "Text string")
        val out = readDefinitePayloadIncrementalBlocking(total)
        completeDefiniteStringPayload()
        return out
    }

    /**
     * Skips all nested tokens of the currently open structure, definite string payload, or [CborTokenType.TAG] chain.
     *
     * Validates CBOR framing, UTF-8, and configured decoder rules across skipped items (`START_ARRAY`, `START_MAP`,
     * `START_INDEFINITE_BYTE_STRING`, `START_INDEFINITE_TEXT_STRING`, definite strings, and tagged subtrees).
     * Runs in constant memory under [MapKeyTracking.NONE] and [MapKeyTracking.BOUNDED], whereas [MapKeyTracking.FULL]
     * tracks keys inside skipped maps (`O(mapSize)` memory per open map).
     *
     * @throws CborException If any skipped item is truncated, malformed, or violates [config].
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
            if (activeKeyCanonicalizers > 0) {
                notifyCanonicalStringPayload(window, startPos, rem)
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
        if (activeKeyCanonicalizers > 0) {
            notifyCanonicalEndDefiniteString()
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
     *
     * Preserves raw wire slices across pipe refills so [Cbor.rawSliceOrNull] and [Cbor.rawBytesOrNull] remain lossless.
     *
     * @return The next decoded [CborDataItem], or `null` at clean EOF or when closed.
     * @throws CborException If the input is malformed, truncated, or violates [config].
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
     *
     * Preserves raw wire slices across pipe refills so [Cbor.rawSliceOrNull] and [Cbor.rawBytesOrNull] remain lossless.
     *
     * @return The next decoded [CborDataItem].
     * @throws CborException If EOF is reached or the input is malformed, truncated, or violates [config].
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
     * Requires the parser to be at a root boundary (`nestingDepth == 0` with no pending tags or unfinished definite
     * string payload); otherwise throws [CborException]. When backed by a [CborBytePipe], any precondition failure,
     * malformed input, constraint violation, or trailing byte immediately aborts the pipe via [CborBytePipe.abort]
     * so concurrent writers wake without deadlocking.
     *
     * @return The single decoded root [CborDataItem].
     * @throws CborException If not at a root boundary, if EOF or parse errors occur, or if trailing bytes remain.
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

    @JvmSynthetic
    internal fun readLazyRootFullSlice(
        lazyConfig: CborDecoderConfig,
        preserveAstFidelity: Boolean = false,
    ): CborDataItem {
        if (!tryEnsureWindowReadable()) {
            val eofOffset = streamOffset
            throw CborException(
                message = "End of CBOR input at offset $eofOffset (unread=0, capacity=$sourceCapacity)",
                offset = eofOffset,
                containerPath = "$",
            )
        }
        val item =
            readNextLazyItemSlice(
                lazyConfig = lazyConfig,
                unmodifiableMaps = false,
                preserveAstFidelity = preserveAstFidelity,
            )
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

    @JvmSynthetic
    internal fun readNextLazyChildSliceOrNull(
        lazyConfig: CborDecoderConfig,
        unmodifiableMaps: Boolean,
        preserveAstFidelity: Boolean = false,
    ): CborDataItem? {
        if (!tryEnsureWindowReadable()) return null
        return readNextLazyItemSlice(
            lazyConfig = lazyConfig,
            unmodifiableMaps = unmodifiableMaps,
            preserveAstFidelity = preserveAstFidelity,
        )
    }

    private fun readNextLazyItemSlice(
        lazyConfig: CborDecoderConfig,
        unmodifiableMaps: Boolean,
        preserveAstFidelity: Boolean = false,
    ): CborDataItem {
        var tok = nextTokenBlocking() ?: failIncompleteOrTruncated(streamOffset, 0L)
        var itemTag: CborTag? = null
        while (tok == CborTokenType.TAG) {
            itemTag = CborTag.trusted(rawArgument, itemTag, currentHeaderLen)
            tok = nextTokenBlocking() ?: failIncompleteOrTruncated(streamOffset, 0L)
        }
        val bodyStart = windowPos - currentHeaderLen
        val bodyHeaderLen = currentHeaderLen

        if (tok == CborTokenType.UNSIGNED_INTEGER ||
            tok == CborTokenType.NEGATIVE_INTEGER ||
            tok == CborTokenType.SIMPLE_VALUE ||
            tok == CborTokenType.FLOAT
        ) {
            return buildScalarItemFromCurrentLen(tok, itemTag, bodyHeaderLen).also {
                it.markRawSliceLocked()
            }
        }

        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            val itemParsedDepth = initialDepth + depth + enclosingTagDepth
            if (!trySkipDefiniteStringInWindow()) {
                failIncompleteOrTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
            }
            val bodyLen = (windowPos - bodyStart).toInt()
            val heapArr = windowHeapArray
            val wire: Any
            val wireOff: Int
            if (heapArr != null) {
                wire = heapArr
                wireOff = windowHeapBaseOffset + bodyStart.toInt()
            } else {
                wire = window
                wireOff = bodyStart.toInt()
            }
            return if (tok == CborTokenType.BYTE_STRING) {
                CborByteString.trustedSlice(itemTag, wire, wireOff, bodyLen).also {
                    it.parsedDepth = itemParsedDepth
                    it.markRawSliceLocked()
                }
            } else {
                CborTextString.trustedSlice(itemTag, wire, wireOff, bodyLen).also {
                    it.markRawSliceLocked()
                }
            }
        }

        val openIdx = depth - 1
        val indefinite = stackIndefinite[openIdx]
        val declaredLen = if (indefinite) -1L else stackRemaining[openIdx]
        val containerParsedDepth = initialDepth + openIdx + enclosingTagDepth
        skipChildrenBlocking()
        val bodyLen = (windowPos - bodyStart).toInt()
        val heapArr = windowHeapArray
        val wire: Any
        val wireOff: Int
        if (heapArr != null) {
            wire = heapArr
            wireOff = windowHeapBaseOffset + bodyStart.toInt()
        } else {
            wire = window
            wireOff = bodyStart.toInt()
        }

        return when (tok) {
            CborTokenType.START_INDEFINITE_BYTE_STRING -> {
                if (bodyLen == bodyHeaderLen + 1) {
                    CborByteString.trustedSlice(
                        itemTag,
                        wire,
                        wireOff,
                        bodyLen,
                        chunked = true,
                        chunks = ArrayList(0),
                        preserveChunkedFraming = preserveAstFidelity,
                    ).also {
                        it.parsedDepth = containerParsedDepth
                        it.markRawSliceLocked()
                    }
                } else {
                    val lazyChunks = LazySliceByteChunkList(wire, wireOff, bodyLen, bodyHeaderLen)
                    CborByteString.trustedSlice(
                        itemTag,
                        wire,
                        wireOff,
                        bodyLen,
                        chunked = true,
                        chunks = lazyChunks,
                        preserveChunkedFraming = preserveAstFidelity,
                    ).also {
                        lazyChunks.owner = it
                        it.parsedDepth = containerParsedDepth
                        it.markRawSliceLocked()
                    }
                }
            }
            CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                if (bodyLen == bodyHeaderLen + 1) {
                    CborTextString.trustedSlice(itemTag, wire, wireOff, bodyLen, chunked = true, chunks = ArrayList(0)).also {
                        it.markRawSliceLocked()
                    }
                } else {
                    val lazyChunks = LazySliceTextChunkList(wire, wireOff, bodyLen, bodyHeaderLen)
                    CborTextString.trustedSlice(itemTag, wire, wireOff, bodyLen, chunked = true, chunks = lazyChunks).also {
                        it.markRawSliceLocked()
                    }
                }
            }
            CborTokenType.START_ARRAY -> {
                val knownCount =
                    when {
                        !indefinite -> declaredLen.toInt()
                        bodyLen == bodyHeaderLen + 1 -> 0
                        else -> -1
                    }
                val lazyList =
                    LazySliceMutableList(
                        wire = wire,
                        wireOffset = wireOff,
                        wireLength = bodyLen,
                        headerLen = bodyHeaderLen,
                        chunked = indefinite,
                        knownCount = knownCount,
                        config = lazyConfig,
                        containerParsedDepth = containerParsedDepth,
                        unmodifiableMaps = unmodifiableMaps,
                        preserveAstFidelity = preserveAstFidelity,
                    )
                CborArray.trustedLazy(
                    lazyItems = lazyList,
                    tag = itemTag,
                    cbor = wire,
                    chunked = indefinite,
                    preserveIndefiniteFraming = preserveAstFidelity && indefinite,
                    wireOffset = wireOff,
                    wireLength = bodyLen,
                ).also {
                    it.markRawSliceLocked()
                }
            }
            CborTokenType.START_MAP -> {
                val knownUniqueCount =
                    when {
                        !indefinite && declaredLen == 0L -> 0
                        indefinite && bodyLen == bodyHeaderLen + 1 -> 0
                        !indefinite && lazyConfig.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.REJECT -> declaredLen.toInt()
                        else -> -1
                    }
                val lazyMap =
                    LazySliceMutableMap(
                        wire = wire,
                        wireOffset = wireOff,
                        wireLength = bodyLen,
                        headerLen = bodyHeaderLen,
                        chunked = indefinite,
                        knownUniqueCount = knownUniqueCount,
                        config = lazyConfig,
                        containerParsedDepth = containerParsedDepth,
                        unmodifiable = unmodifiableMaps,
                        preserveAstFidelity = preserveAstFidelity,
                    )
                CborMap.trustedLazy(
                    lazyItems = lazyMap,
                    tag = itemTag,
                    cbor = wire,
                    chunked = indefinite,
                    preserveEntryOrder = preserveAstFidelity,
                    unmodifiable = unmodifiableMaps,
                    wireOffset = wireOff,
                    wireLength = bodyLen,
                    allowDuplicateKeys = preserveAstFidelity,
                ).also {
                    it.markRawSliceLocked()
                }
            }
            else -> error("Unexpected token $tok while building lazy CBOR shell")
        }
    }

    /**
     * Materializes the complete [CborDataItem] (including any enclosing tags) starting at [currentToken].
     *
     * Retains the raw wire bytes across pipe window refills so callers can inspect the exact original encoding
     * losslessly via [Cbor.rawSliceOrNull] or [Cbor.rawBytesOrNull].
     *
     * @return The materialized [CborDataItem] for the current token or subtree.
     * @throws CborException If [currentToken] cannot start a data item or decoding fails under [config].
     */
    @Throws(CborException::class)
    public suspend fun readCurrentDataItem(): CborDataItem =
        if (isInMemorySlice) {
            readCurrentDataItemSlice()
        } else {
            readCurrentDataItemPipe()
        }

    /**
     * Materializes the complete [CborDataItem] (including any enclosing tags) starting at [currentToken] into a standalone detached subtree.
     *
     * Copies retained wire slices up to `Int.MAX_VALUE - 8` bytes into a compact heap [ByteArray] and falls back to
     * an off-heap `Arena.ofAuto()` segment for payloads larger than `Int.MAX_VALUE - 8` bytes, holding no reference to
     * the parser's backing input array, pipe window, or parent containers.
     *
     * @return A detached [CborDataItem] subtree owning its own compact wire slice.
     * @throws CborException If [currentToken] cannot start a data item or decoding fails under [config].
     */
    @Throws(CborException::class)
    public suspend fun readCurrentDetachedDataItem(): CborDataItem =
        if (isInMemorySlice) {
            readCurrentDetachedDataItemSlice(unmodifiableMaps = false)
        } else {
            readCurrentDataItemPipe(unmodifiableMaps = false, detach = true)
        }

    /**
     * Kotlin-only variant of [readCurrentDetachedDataItem] whose detached [CborMap] instances use unmodifiable storage.
     *
     * Hidden from Java callers via `@JvmSynthetic`. Copies retained wire slices up to `Int.MAX_VALUE - 8` bytes into a
     * compact heap [ByteArray] and falls back to an off-heap `Arena.ofAuto()` segment for larger payloads.
     *
     * @return A detached [CborDataItem] subtree with unmodifiable map storage.
     * @throws CborException If [currentToken] cannot start a data item or decoding fails under [config].
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public suspend fun readCurrentDetachedUnmodifiableDataItem(): CborDataItem =
        if (isInMemorySlice) {
            readCurrentDetachedDataItemSlice(unmodifiableMaps = true)
        } else {
            readCurrentDataItemPipe(unmodifiableMaps = true, detach = true)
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
        var lowestCanonicalMark = -1
        while (depth > savedBaseDepth) {
            val popIdx = --depth
            enclosingTagDepth -= stackTagCount[popIdx]
            lowestSemanticMark = stackSemanticMark[popIdx]
            lowestCanonicalMark = stackCanonicalMark[popIdx]
            val popped = frameSlots[popIdx]
            if (popped != null) {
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
                if (popped.capturingOrderSpool) {
                    popped.capturingOrderSpool = false
                    activeOrderSpoolCaptures = (activeOrderSpoolCaptures - 1).coerceAtLeast(0)
                    activeKeyCaptures = (activeKeyCaptures - 1).coerceAtLeast(0)
                }
                if (popped.capturingSemanticKey) {
                    popped.capturingSemanticKey = false
                    activeSemanticHashers = (activeSemanticHashers - 1).coerceAtLeast(0)
                }
                if (popped.capturingCanonicalKey) {
                    popped.capturingCanonicalKey = false
                    activeKeyCanonicalizers = (activeKeyCanonicalizers - 1).coerceAtLeast(0)
                }
                if (activeStringKeyFrame === popped) {
                    activeStringKeyFrame = null
                }
                popped.clearPendingKeyPreview()
            }
        }
        if (activeSemanticHashers == 0) {
            parserSemanticHasher.reset()
        } else if (lowestSemanticMark >= 0) {
            parserSemanticHasher.truncateTo(lowestSemanticMark)
        }
        if (activeKeyCanonicalizers == 0) {
            parserKeyCanonicalizer.reset()
            maybeCompactSharedCanonicalKeySpool(0L)
        } else if (lowestCanonicalMark >= 0 && parserKeyCanonicalizer.isMaterialized) {
            parserKeyCanonicalizer.truncateTo(lowestCanonicalMark)
        }
        if (activeOrderSpoolCaptures == 0) {
            maybeCompactSharedOrderKeySpool(0L)
        }
        pendingTagDepth = 0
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
        } else if (depth == 0 && pendingTagDepth == 0 && !pendingStringCompletion) {
            documentStartOffset = windowBaseOffset + windowPos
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

    private fun seedInitialOuterTagsForMaterialization(initialTag: CborTag?): CborTag? {
        if (pendingTagDepth > 0) {
            val preConsumed = pendingTagDepth
            if (initialTag != null) {
                if (!isSubtreeValidationSuspended() &&
                    (config.validateBignumTags || config.requirePreferredSerialization) &&
                    CborBignum.hasBignumTag(initialTag)
                ) {
                    val offending =
                        if (pendingTagRawSpool.size > 0) {
                            pendingTagRawSpool.buffer[0].toInt() and 0xff
                        } else {
                            window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
                        }
                    fail("Bignum tag 2 or 3 requires a byte string, got major type 6", currentItemStartOffset, offending)
                }
                val outerCount = countOuterPendingTags(initialTag)
                val total = outerCount + preConsumed
                if (pendingTagValues.size < total) {
                    var cap = pendingTagValues.size
                    while (cap < total) cap *= 2
                    pendingTagValues = pendingTagValues.copyOf(cap)
                }
                System.arraycopy(pendingTagValues, 0, pendingTagValues, outerCount, preConsumed)
                var cur = initialTag
                var idx = outerCount - 1
                while (cur != null) {
                    pendingTagValues[idx--] = cur.ulongValue.toLong()
                    cur = cur.tag
                }
                pendingTagDepth = total
                activeTagCount = total
            }
            val buf = pendingTagRawSpool.buffer
            val limit = pendingTagRawSpool.size
            val baseIdx = pendingTagDepth - preConsumed
            var curTag: CborTag? = initialTag
            var p = 0
            for (i in 0 until preConsumed) {
                val uVal = pendingTagValues[baseIdx + i].toULong()
                val headerLen =
                    if (p < limit) {
                        val info = buf[p].toInt() and 31
                        val argLen =
                            when (info) {
                                in 0..23 -> 0
                                24 -> 1
                                25 -> 2
                                26 -> 4
                                else -> 8
                            }
                        1 + argLen
                    } else {
                        0
                    }
                curTag = if (headerLen > 0) CborTag.trusted(uVal, curTag, headerLen) else CborTag(uVal, curTag)
                p += headerLen
            }
            return curTag
        }
        if (initialTag == null) return null
        val firstByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
        val startOffset = streamOffset
        if (firstByte != 0xff) {
            if (depth > 0 && stackIndefinite[depth - 1]) {
                validateParentIndefiniteCapacityBeforeChild(depth - 1, stackMajor[depth - 1].toInt(), startOffset, firstByte)
            }
            currentItemStartOffset = startOffset
            currentItemWindowStart = windowPos
            pendingTagRawSpool.reset()
            if (depth > 0 && stackMajor[depth - 1].toInt() == 5) {
                onItemStartingInParent(startOffset, firstByte)
            }
        }
        if (!isSubtreeValidationSuspended() &&
            (config.validateBignumTags || config.requirePreferredSerialization) &&
            CborBignum.hasBignumTag(initialTag.tag)
        ) {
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
            val uTag = tags[i].toULong()
            if (activeKeyCanonicalizers > 0) {
                if (!parserKeyCanonicalizer.isMaterialized) {
                    materializeCanonicalizerFromCleanWindow(windowPos)
                }
                parserKeyCanonicalizer.onTag(uTag)
            }
            pushPendingTag(uTag)
            if (activeSemanticHashers > 0) {
                notifySemanticTag(uTag)
            }
        }
        return initialTag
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
        rejectOpenDefiniteContainerEnd()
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
        rejectOpenIndefiniteBreakIfPresent(initialTag)

        val outerTagDepth = countOuterPendingTags(initialTag)
        if (outerTagDepth > 0 &&
            initialDepth.toLong() + depth.toLong() + enclosingTagDepth.toLong() + pendingTagDepth.toLong() + outerTagDepth.toLong() >
            effectiveMaxDepth
        ) {
            val firstByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
            fail("CBOR tag nesting depth exceeds maxNestingDepth ($effectiveMaxDepth)", streamOffset, firstByte)
        }

        val heapArr = windowHeapArray
        if (
            heapArr != null &&
            initialTag == null &&
            depth == 0 &&
            pendingTagDepth == 0 &&
            config.mapOrderValidation == null &&
            !config.requirePreferredSerialization &&
            !config.requireCanonicalNaN &&
            windowLen <= Int.MAX_VALUE.toLong()
        ) {
            val fast =
                decodeTreeFastFromByteArray(
                    buf = heapArr,
                    heapBase = windowHeapBaseOffset,
                    startWinPos = windowPos.toInt(),
                    endWinPos = windowLen.toInt(),
                    unmodifiableMaps = unmodifiableMaps,
                )
            if (fast != null) {
                currentToken = null
                currentItemWindowStart = -1L
                return fast
            }
        }

        val baseDepth = depth
        val savedBaseDepth = activeTreeBuildBaseDepth
        val savedTreeStart = activeTreeStartStreamOffset
        val savedSuppressMapKey = suppressMapKeyStateForTreeBuild
        activeTreeBuildBaseDepth = baseDepth
        activeTreeStartStreamOffset = streamOffset
        suppressMapKeyStateForTreeBuild = config.mapOrderValidation == null
        try {
            val seededOuterTag = seedInitialOuterTagsForMaterialization(initialTag)
            val item =
                materializeSliceLoop(
                    initialOuterTag = seededOuterTag,
                    hasInitialOpenFrame = false,
                    unmodifiableMaps = unmodifiableMaps,
                )
            currentToken = null
            currentItemWindowStart = -1L
            return item
        } catch (e: CborException) {
            recoverFromTreeBuildFailure(baseDepth)
            throw e
        } finally {
            clearTreeBuildStacks()
            activeTreeBuildBaseDepth = savedBaseDepth
            activeTreeStartStreamOffset = savedTreeStart
            suppressMapKeyStateForTreeBuild = savedSuppressMapKey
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
            return CborTextString.trusted(tagChain, bodySlice, value = cachedText)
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
            return buildScalarItemFromCurrentLen(tok, tagChain, currentHeaderLen)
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
                CborTextString.trusted(tagChain, bodySlice)
            }
        }

        val baseDepth = if (tok.isStructureStart) depth - 1 else depth
        val savedBaseDepth = activeTreeBuildBaseDepth
        val savedTreeStart = activeTreeStartStreamOffset
        val savedSuppressMapKey = suppressMapKeyStateForTreeBuild
        activeTreeBuildBaseDepth = baseDepth
        activeTreeStartStreamOffset = currentItemStartOffset
        suppressMapKeyStateForTreeBuild = config.mapOrderValidation == null
        try {
            if (tok == CborTokenType.TAG) {
                val preTags = parseSliceTagHeaders(itemWinStart, windowPos, outerTag = null)
                return materializeSliceLoop(initialOuterTag = preTags, hasInitialOpenFrame = false)
            }
            // tok.isStructureStart: top frame at depth - 1 is already open!
            val openIdx = depth - 1
            frameSlots[openIdx]?.disableDuplicateKeyTrackingForTreeBuild()
            val bodyStart = windowPos - currentHeaderLen
            val tagChain = parseSliceTagHeaders(itemWinStart, bodyStart, outerTag = null)
            pushPooledTreeFrame(
                major = stackMajor[openIdx].toInt(),
                indefinite = stackIndefinite[openIdx],
                declaredRemaining = stackRemaining[openIdx],
                bodyStart = bodyStart,
                tag = tagChain,
                containerParsedDepth = initialDepth + openIdx + (enclosingTagDepth - stackTagCount[openIdx]),
                parserFrameDepth = openIdx,
                maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                keepAllDuplicates = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL,
            )
            return materializeSliceLoop(initialOuterTag = null, hasInitialOpenFrame = true)
        } catch (e: CborException) {
            recoverFromTreeBuildFailure(baseDepth)
            throw e
        } finally {
            clearTreeBuildStacks()
            activeTreeBuildBaseDepth = savedBaseDepth
            activeTreeStartStreamOffset = savedTreeStart
            suppressMapKeyStateForTreeBuild = savedSuppressMapKey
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
            val bodyStart = itemWinStart + pendingTagRawSpool.size
            val tagChain = parseSliceTagHeaders(itemWinStart, bodyStart, outerTag = null)
            return buildDetachedDefiniteSliceString(tok, tagChain, bodyStart, windowPos, currentParsedDepth, cachedText)
        }
        if (tok == CborTokenType.BYTE_STRING && cachedBytes != null) {
            val bodyStart = itemWinStart + pendingTagRawSpool.size
            val tagChain = parseSliceTagHeaders(itemWinStart, bodyStart, outerTag = null)
            return buildDetachedDefiniteSliceString(tok, tagChain, bodyStart, windowPos, currentParsedDepth, null)
        }
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            val alreadyCompletedInWindow = !pendingStringCompletion && remainingPayloadBytes == 0L && payloadBytesReadSoFar == currentLength
            check(payloadBytesReadSoFar == 0L || alreadyCompletedInWindow) {
                "Cannot materialize $tok at offset $currentOffset after partial payload read ($payloadBytesReadSoFar bytes)"
            }
        }

        // Scalar already finished: scalars and CborTag store wireWidthCode and retain zero wire slices.
        if (tok == CborTokenType.UNSIGNED_INTEGER ||
            tok == CborTokenType.NEGATIVE_INTEGER ||
            tok == CborTokenType.SIMPLE_VALUE ||
            tok == CborTokenType.FLOAT
        ) {
            val bodyStart = windowPos - currentHeaderLen
            val tagChain = parseSliceTagHeaders(itemWinStart, bodyStart, outerTag = null)
            return buildScalarItemFromCurrentLen(tok, tagChain, currentHeaderLen)
        }

        // Definite string before payload read: validate/advance in window, then copy untagged body once.
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            val bodyStart = itemWinStart + pendingTagRawSpool.size
            val tagChain = parseSliceTagHeaders(itemWinStart, bodyStart, outerTag = null)
            if (!trySkipDefiniteStringInWindow()) {
                failIncompleteOrTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
            }
            return buildDetachedDefiniteSliceString(tok, tagChain, bodyStart, windowPos, currentParsedDepth, null)
        }

        val baseDepth = if (tok.isStructureStart) depth - 1 else depth
        val savedBaseDepth = activeTreeBuildBaseDepth
        val savedTreeStart = activeTreeStartStreamOffset
        val savedSuppressMapKey = suppressMapKeyStateForTreeBuild
        activeTreeBuildBaseDepth = baseDepth
        activeTreeStartStreamOffset = currentItemStartOffset
        suppressMapKeyStateForTreeBuild = config.mapOrderValidation == null
        try {
            val item: CborDataItem
            val rootBodyStart: Long
            if (tok == CborTokenType.TAG) {
                val preTags = parseSliceTagHeaders(itemWinStart, windowPos, outerTag = null)
                lastMaterializedRootBodyStart = -1L
                item =
                    materializeSliceLoop(
                        initialOuterTag = preTags,
                        hasInitialOpenFrame = false,
                        unmodifiableMaps = unmodifiableMaps,
                    )
                rootBodyStart = lastMaterializedRootBodyStart
            } else {
                val openIdx = depth - 1
                frameSlots[openIdx]?.disableDuplicateKeyTrackingForTreeBuild()
                val bodyStart = windowPos - currentHeaderLen
                val tagChain = parseSliceTagHeaders(itemWinStart, bodyStart, outerTag = null)
                pushPooledTreeFrame(
                    major = stackMajor[openIdx].toInt(),
                    indefinite = stackIndefinite[openIdx],
                    declaredRemaining = stackRemaining[openIdx],
                    bodyStart = bodyStart,
                    tag = tagChain,
                    containerParsedDepth = initialDepth + openIdx + (enclosingTagDepth - stackTagCount[openIdx]),
                    parserFrameDepth = openIdx,
                    maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                    keepAllDuplicates = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL,
                    knownRemainingBytes = windowLen - windowPos,
                )
                item =
                    materializeSliceLoop(
                        initialOuterTag = null,
                        hasInitialOpenFrame = true,
                        unmodifiableMaps = unmodifiableMaps,
                    )
                rootBodyStart = bodyStart
            }
            if (item.hasBackingWireSlice) {
                rebaseSliceSubtreeInPlace(item, rootBodyStart, windowPos)
            }
            return item
        } catch (e: CborException) {
            recoverFromTreeBuildFailure(baseDepth)
            throw e
        } finally {
            clearTreeBuildStacks()
            activeTreeBuildBaseDepth = savedBaseDepth
            activeTreeStartStreamOffset = savedTreeStart
            suppressMapKeyStateForTreeBuild = savedSuppressMapKey
        }
    }

    private fun buildDetachedDefiniteSliceString(
        tok: CborTokenType,
        tagChain: CborTag?,
        bodyStartInWin: Long,
        bodyEndInWin: Long,
        parsedDepth: Int,
        cachedTextValue: String?,
    ): CborDataItem {
        val totalLen = bodyEndInWin - bodyStartInWin
        if (totalLen <= MAX_HEAP_SLICE_BYTES) {
            val len = totalLen.toInt()
            val copy = ByteArray(len)
            if (len > 0) {
                val heapArr = windowHeapArray
                if (heapArr != null) {
                    System.arraycopy(heapArr, windowHeapBaseOffset + bodyStartInWin.toInt(), copy, 0, len)
                } else {
                    MemorySegment.copy(window, ValueLayout.JAVA_BYTE, bodyStartInWin, copy, 0, len)
                }
            }
            return if (tok == CborTokenType.BYTE_STRING) {
                CborByteString.trustedSlice(tagChain, copy, 0, len).also { it.parsedDepth = parsedDepth }
            } else {
                CborTextString.trustedSlice(tagChain, copy, 0, len, value = cachedTextValue)
            }
        }
        val seg = Arena.ofAuto().allocate(totalLen)
        MemorySegment.copy(window, bodyStartInWin, seg, 0L, totalLen)
        return if (tok == CborTokenType.BYTE_STRING) {
            CborByteString.trusted(tagChain, seg).also { it.parsedDepth = parsedDepth }
        } else {
            CborTextString.trusted(tagChain, seg, value = cachedTextValue)
        }
    }

    private fun rebaseSliceSubtreeInPlace(
        root: CborDataItem,
        startInWin: Long,
        endInWin: Long,
    ) {
        val totalLen = endInWin - startInWin
        val heapArr = windowHeapArray
        val heapBase = windowHeapBaseOffset
        if (heapArr != null) {
            val len = totalLen.toInt()
            val srcStart = heapBase + startInWin.toInt()
            val compactBytes = ByteArray(len)
            if (len > 0) {
                System.arraycopy(heapArr, srcStart, compactBytes, 0, len)
            }
            rebaseHeapSubtreeFast(root, compactBytes, -srcStart)
            return
        }

        val winBaseAddr = window.address()
        val compactBytes: ByteArray?
        val compactSeg: MemorySegment?
        val compactStartAddr: Long
        val compactEndAddr: Long
        if (totalLen <= MAX_HEAP_SLICE_BYTES) {
            val len = totalLen.toInt()
            val arr = ByteArray(len)
            if (len > 0) {
                MemorySegment.copy(window, ValueLayout.JAVA_BYTE, startInWin, arr, 0, len)
            }
            compactBytes = arr
            compactSeg = null
            compactStartAddr = 0L
            compactEndAddr = -1L
        } else {
            val seg = Arena.ofAuto().allocate(totalLen)
            MemorySegment.copy(window, startInWin, seg, 0L, totalLen)
            compactBytes = null
            compactSeg = seg
            compactStartAddr = seg.address()
            compactEndAddr = compactStartAddr + totalLen
        }

        var cur: CborDataItem = root
        while (true) {
            val raw = cur.rawWireOrNull()
            if (raw != null) {
                val alreadyRebased =
                    if (compactBytes != null) {
                        raw === compactBytes
                    } else {
                        raw === compactSeg ||
                            (raw is MemorySegment && raw.address() in compactStartAddr..compactEndAddr)
                    }
                if (!alreadyRebased) {
                    val wLen = cur.rawWireLength()
                    val nodeStartInWin: Long
                    val nodeLen: Long
                    if (wLen >= 0) {
                        nodeStartInWin = cur.rawWireOffset().toLong()
                        nodeLen = wLen.toLong()
                    } else {
                        val seg = raw as MemorySegment
                        nodeStartInWin = seg.address() - winBaseAddr
                        nodeLen = seg.byteSize()
                    }
                    val relOff = nodeStartInWin - startInWin
                    if (compactBytes != null) {
                        cur.rebaseRawWire(compactBytes, relOff.toInt(), nodeLen.toInt())
                    } else if (relOff <= Int.MAX_VALUE.toLong() && nodeLen <= Int.MAX_VALUE.toLong()) {
                        cur.rebaseRawWire(compactSeg, relOff.toInt(), nodeLen.toInt())
                    } else {
                        cur.rebaseRawWire(compactSeg!!.asSlice(relOff, nodeLen), 0, -1)
                    }
                    pushBackingWireChildrenForRebase(cur)
                }
            }
            val count = mutableChildrenCount
            if (count == 0) break
            val nextIdx = count - 1
            val stack = mutableChildrenStack
            val next = stack[nextIdx]!!
            stack[nextIdx] = null
            mutableChildrenCount = nextIdx
            cur = next
        }
    }

    private fun rebaseHeapSubtreeFast(
        root: CborDataItem,
        compactBytes: ByteArray,
        offsetDelta: Int,
    ) {
        var cur: CborDataItem = root
        while (true) {
            when (cur.flags and technology.westberg.kotlinx.cbor.model.MAJOR_TYPE_MASK) {
                2 -> {
                    val bs = cur as CborByteString
                    if (bs.rebaseHeapSlice(compactBytes, offsetDelta)) {
                        val chunks = bs.rawChunks
                        if (chunks != null) {
                            for (i in 0 until chunks.size) {
                                chunks[i].rebaseHeapSlice(compactBytes, offsetDelta)
                            }
                        }
                    }
                }
                3 -> {
                    val ts = cur as CborTextString
                    if (ts.rebaseHeapSlice(compactBytes, offsetDelta)) {
                        val chunks = ts.rawChunksOrNull
                        if (chunks != null) {
                            for (i in 0 until chunks.size) {
                                chunks[i].rebaseHeapSlice(compactBytes, offsetDelta)
                            }
                        }
                    }
                }
                4 -> {
                    val ca = cur as CborArray
                    if (ca.rebaseHeapSlice(compactBytes, offsetDelta)) {
                        val arr = ca.rawArrayOrNull()
                        if (arr != null) {
                            for (i in arr.indices) {
                                rebaseOrPushHeapChild(arr[i], compactBytes, offsetDelta)
                            }
                        } else {
                            val list = ca.rawListOrNull()
                            if (list != null) {
                                for (i in 0 until list.size) {
                                    rebaseOrPushHeapChild(list[i], compactBytes, offsetDelta)
                                }
                            }
                        }
                    }
                }
                5 -> {
                    val cm = cur as CborMap
                    if (cm.rebaseHeapSlice(compactBytes, offsetDelta)) {
                        val pairs = cm.internalEntryPairs()
                        if (pairs != null) {
                            for (i in 0 until pairs.size) {
                                val (k, v) = pairs[i]
                                rebaseOrPushHeapChild(k, compactBytes, offsetDelta)
                                rebaseOrPushHeapChild(v, compactBytes, offsetDelta)
                            }
                        } else {
                            val flat = cm.flatKvsOrNull()
                            if (flat != null) {
                                for (i in flat.indices) {
                                    rebaseOrPushHeapChild(flat[i], compactBytes, offsetDelta)
                                }
                            } else {
                                val map = cm.mapStorageOrNull()
                                if (map != null && map.isNotEmpty()) {
                                    map.forEach { k, v ->
                                        rebaseOrPushHeapChild(k, compactBytes, offsetDelta)
                                        rebaseOrPushHeapChild(v, compactBytes, offsetDelta)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val count = mutableChildrenCount
            if (count == 0) break
            val nextIdx = count - 1
            val stack = mutableChildrenStack
            val next = stack[nextIdx]!!
            stack[nextIdx] = null
            mutableChildrenCount = nextIdx
            cur = next
        }
    }

    private fun rebaseOrPushHeapChild(
        child: CborDataItem,
        compactBytes: ByteArray,
        offsetDelta: Int,
    ) {
        val m = child.flags and technology.westberg.kotlinx.cbor.model.MAJOR_TYPE_MASK
        if (m < 2 || m > 5) return
        if (m == 2) {
            val bs = child as CborByteString
            if (!bs.chunked) {
                bs.rebaseHeapSlice(compactBytes, offsetDelta)
                return
            }
        } else if (m == 3) {
            val ts = child as CborTextString
            if (!ts.chunked) {
                ts.rebaseHeapSlice(compactBytes, offsetDelta)
                return
            }
        }
        if (child.hasRawWire) {
            pushMutableChild(child)
        }
    }

    private fun pushBackingWireChildrenForRebase(node: CborDataItem) {
        when (node) {
            is CborByteString -> {
                val chunks = node.rawChunks ?: return
                if (chunks is LazySliceByteChunkList && !chunks.isMaterialized) return
                for (i in 0 until chunks.size) {
                    val ch = chunks[i]
                    if (ch.hasBackingWireSlice) pushMutableChild(ch)
                }
            }
            is CborTextString -> {
                val chunks = node.rawChunksOrNull ?: return
                if (chunks is LazySliceTextChunkList && !chunks.isMaterialized) return
                for (i in 0 until chunks.size) {
                    val ch = chunks[i]
                    if (ch.hasBackingWireSlice) pushMutableChild(ch)
                }
            }
            is CborArray -> {
                val lazy = node.lazyStorageOrNull()
                if (lazy != null && !lazy.isMaterialized) return
                val arr = node.rawArrayOrNull()
                if (arr != null) {
                    for (i in arr.indices) {
                        val ch = arr[i]
                        if (ch.hasBackingWireSlice) pushMutableChild(ch)
                    }
                } else {
                    val list = node.rawListOrNull() ?: return
                    for (i in 0 until list.size) {
                        val ch = list[i]
                        if (ch.hasBackingWireSlice) pushMutableChild(ch)
                    }
                }
            }
            is CborMap -> {
                val lazy = node.lazyStorageOrNull()
                if (lazy != null && !lazy.isMaterialized) return
                val pairs = node.internalEntryPairs()
                if (pairs != null) {
                    for (i in 0 until pairs.size) {
                        val (k, v) = pairs[i]
                        if (k.hasBackingWireSlice) pushMutableChild(k)
                        if (v.hasBackingWireSlice) pushMutableChild(v)
                    }
                    return
                }
                val flat = node.flatKvsOrNull()
                if (flat != null) {
                    for (i in flat.indices) {
                        val item = flat[i]
                        if (item.hasBackingWireSlice) pushMutableChild(item)
                    }
                    return
                }
                val map = node.mapStorageOrNull() ?: return
                if (map.isNotEmpty()) {
                    map.forEach { k, v ->
                        if (k.hasBackingWireSlice) pushMutableChild(k)
                        if (v.hasBackingWireSlice) pushMutableChild(v)
                    }
                }
            }
            else -> {}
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
                    2L -> window.readShort(p + 1L)
                    4L -> window.readInt(p + 1L)
                    else -> window.readLong(p + 1L)
                }
            val headerLen = 1L + argLen
            curTag = CborTag.trusted(uVal, curTag, headerLen.toInt())
            p += headerLen
        }
        return curTag
    }

    private fun buildScalarItemFromCurrentLen(
        tok: CborTokenType,
        tagChain: CborTag?,
        headerLen: Int,
    ): CborDataItem =
        when (tok) {
            CborTokenType.UNSIGNED_INTEGER ->
                CborInteger.trusted(rawArgument, CborMajorType.POSITIVE_INTEGER, tagChain, headerLen)
            CborTokenType.NEGATIVE_INTEGER ->
                CborInteger.trusted(rawArgument, CborMajorType.NEGATIVE_INTEGER, tagChain, headerLen)
            CborTokenType.SIMPLE_VALUE -> {
                val otherType = if (headerLen == 1) CborOtherType.SIMPLE_VALUE else CborOtherType.SIMPLE_VALUE_NEXT_BYTE
                CborSimpleValue.trusted(rawArgument.toByte(), otherType, tagChain, headerLen)
            }
            CborTokenType.FLOAT -> {
                val otherType =
                    when (floatWidthBytes) {
                        2 -> CborOtherType.IEEE_754_HALF_PRECISION_FLOAT
                        4 -> CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT
                        else -> CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT
                    }
                CborFloat.trusted(floatValue, otherType, tagChain, headerLen)
            }
            else -> error("Unexpected scalar token $tok")
        }

    private fun pushMutableChild(child: CborDataItem) {
        var arr = mutableChildrenStack
        val idx = mutableChildrenCount
        if (idx == arr.size) {
            arr = arr.copyOf(arr.size shl 1)
            mutableChildrenStack = arr
        }
        arr[idx] = child
        mutableChildrenCount = idx + 1
    }

    private fun pushPooledTreeFrame(
        major: Int,
        indefinite: Boolean,
        declaredRemaining: Long,
        bodyStart: Long,
        tag: CborTag?,
        containerParsedDepth: Int,
        parserFrameDepth: Int,
        maxPreallocBytes: Int,
        keepAllDuplicates: Boolean,
        tagCount: Int = 0,
        knownRemainingBytes: Long = -1L,
    ): TreeFrame {
        val idx = activeTreeDepth
        var pool = treeFramePool
        if (idx >= pool.size) {
            pool = pool.copyOf(pool.size shl 1)
            treeFramePool = pool
        }
        val frame = pool[idx] ?: TreeFrame().also { pool[idx] = it }
        frame.initFrame(
            major = major,
            indefinite = indefinite,
            declaredRemaining = declaredRemaining,
            bodyStart = bodyStart,
            tag = tag,
            containerParsedDepth = containerParsedDepth,
            parserFrameDepth = parserFrameDepth,
            maxPreallocBytes = maxPreallocBytes,
            keepAllDuplicates = keepAllDuplicates,
            mutableChildrenStart = mutableChildrenCount,
            tagCount = tagCount,
            knownRemainingBytes = knownRemainingBytes,
        )
        activeTreeDepth = idx + 1
        return frame
    }

    private fun finishPooledTreeFrame(
        frame: TreeFrame,
        slice: Any,
        wireOffset: Int,
        wireLength: Int,
        unmodifiableMaps: Boolean,
    ): CborDataItem {
        val mutableStart = frame.mutableChildrenStart
        val completed = frame.finish(slice, wireOffset, wireLength, config.duplicateMapKeyPolicy, unmodifiableMaps)
        if (completed.droppedDuplicateSliceHazard && activeTreeDepth > 0) {
            treeFramePool[activeTreeDepth - 1]!!.hasDroppedDuplicateHazard = true
        }
        val end = mutableChildrenCount
        if (end > mutableStart) {
            val arr = mutableChildrenStack
            if (completed.hasRawWire && !(completed is CborMap && completed.isUnmodifiable)) {
                for (i in mutableStart until end) {
                    arr[i]!!.addCachedParent(completed)
                    arr[i] = null
                }
            } else {
                for (i in mutableStart until end) {
                    arr[i] = null
                }
            }
            mutableChildrenCount = mutableStart
        }
        frame.clearReferences()
        return completed
    }

    private fun clearTreeBuildStacks() {
        val td = activeTreeDepth
        if (td > 0) {
            val pool = treeFramePool
            for (i in 0 until td) {
                pool[i]!!.clearReferences()
            }
        }
        activeTreeDepth = 0
        val mc = mutableChildrenCount
        if (mc > 0) {
            val arr = mutableChildrenStack
            for (i in 0 until mc) {
                arr[i] = null
            }
        }
        mutableChildrenCount = 0
    }

    private fun materializeSliceLoop(
        initialOuterTag: CborTag?,
        hasInitialOpenFrame: Boolean,
        unmodifiableMaps: Boolean = false,
    ): CborDataItem {
        val keepAllDuplicates = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL
        var pendingTag: CborTag? = initialOuterTag
        if (!hasInitialOpenFrame) {
            activeTreeDepth = 0
            mutableChildrenCount = 0
        }

        cachedText = null
        cachedBytes = null
        cachedMaterializedString = null
        while (true) {
            val topBefore = if (activeTreeDepth > 0) treeFramePool[activeTreeDepth - 1]!! else null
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
                pendingTag = CborTag.trusted(rawArgument, pendingTag, currentHeaderLen)
                continue
            }

            if (tok.isStructureEnd) {
                if (activeTreeDepth <= 0) {
                    throw CborException(
                        message = "Unexpected structure-end token $tok at offset $currentOffset in ${containerPath()}",
                        offset = currentOffset,
                        containerPath = containerPath(),
                    )
                }
                val finished = treeFramePool[--activeTreeDepth]!!
                val bodyStart = finished.bodyStart
                val bodyLen = windowPos - bodyStart
                val heapArr = windowHeapArray
                val completed: CborDataItem =
                    if (heapArr != null) {
                        finishPooledTreeFrame(
                            finished,
                            heapArr,
                            windowHeapBaseOffset + bodyStart.toInt(),
                            bodyLen.toInt(),
                            unmodifiableMaps,
                        )
                    } else if (bodyStart <= Int.MAX_VALUE.toLong() && bodyLen <= Int.MAX_VALUE.toLong()) {
                        finishPooledTreeFrame(finished, window, bodyStart.toInt(), bodyLen.toInt(), unmodifiableMaps)
                    } else {
                        finishPooledTreeFrame(finished, window.asSlice(bodyStart, bodyLen), 0, -1, unmodifiableMaps)
                    }
                if (activeTreeDepth == 0) return completed
                attachChildToTreeFrame(treeFramePool[activeTreeDepth - 1]!!, completed)
                continue
            }

            val itemTag = pendingTag
            pendingTag = null
            val bodyStart = windowPos - currentHeaderLen
            if (activeTreeDepth == 0) {
                lastMaterializedRootBodyStart = bodyStart
            }

            if (tok.isStructureStart) {
                val openIdx = depth - 1
                val containerParsedDepth = initialDepth + openIdx + (enclosingTagDepth - stackTagCount[openIdx])
                pushPooledTreeFrame(
                    major = stackMajor[openIdx].toInt(),
                    indefinite = stackIndefinite[openIdx],
                    declaredRemaining = stackRemaining[openIdx],
                    bodyStart = bodyStart,
                    tag = itemTag,
                    containerParsedDepth = containerParsedDepth,
                    parserFrameDepth = openIdx,
                    maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                    keepAllDuplicates = keepAllDuplicates,
                    knownRemainingBytes = windowLen - windowPos,
                )
                continue
            }

            val completed: CborDataItem =
                if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
                    if (!trySkipDefiniteStringInWindow()) {
                        failIncompleteOrTruncated(currentOffset, unreadCount = payloadBytesReadSoFar)
                    }
                    val bodyLen = windowPos - bodyStart
                    val heapArr = windowHeapArray
                    val wire: Any
                    val wireOff: Int
                    val wireLen: Int
                    if (heapArr != null) {
                        wire = heapArr
                        wireOff = windowHeapBaseOffset + bodyStart.toInt()
                        wireLen = bodyLen.toInt()
                    } else if (bodyStart <= Int.MAX_VALUE.toLong() && bodyLen <= Int.MAX_VALUE.toLong()) {
                        wire = window
                        wireOff = bodyStart.toInt()
                        wireLen = bodyLen.toInt()
                    } else {
                        wire = window.asSlice(bodyStart, bodyLen)
                        wireOff = 0
                        wireLen = -1
                    }
                    if (tok == CborTokenType.BYTE_STRING) {
                        CborByteString.trustedSlice(itemTag, wire, wireOff, wireLen).also {
                            it.parsedDepth = initialDepth + depth + enclosingTagDepth
                        }
                    } else {
                        CborTextString.trustedSlice(itemTag, wire, wireOff, wireLen)
                    }
                } else {
                    buildScalarItemFromCurrentLen(tok, itemTag, currentHeaderLen)
                }

            if (activeTreeDepth == 0) return completed
            attachChildToTreeFrame(treeFramePool[activeTreeDepth - 1]!!, completed)
        }
    }

    private fun attachChildToTreeFrame(
        frame: TreeFrame,
        child: CborDataItem,
    ) {
        when (frame.major) {
            2 -> {
                frame.byteChunks!!.add(child as CborByteString)
                if (child.canPropagateInvalidation()) {
                    pushMutableChild(child)
                }
            }
            3 -> frame.textChunks!!.add(child as CborTextString)
            4 -> {
                val buf = frame.arrayBuf
                if (buf != null) {
                    buf[frame.arrayCount++] = child
                } else {
                    frame.arrayItems!!.add(child)
                }
                if (child.canPropagateInvalidation()) {
                    pushMutableChild(child)
                }
            }
            else -> {
                if (!frame.hasPendingKey) {
                    frame.pendingKey = child
                    frame.hasPendingKey = true
                } else {
                    val key = frame.pendingKey!!
                    frame.pendingKey = null
                    frame.hasPendingKey = false
                    val entries = frame.mapEntries
                    if (entries == null) {
                        val kvs = frame.smallKvs
                        val count = frame.smallKvCount
                        val limit = count shl 1
                        var dupIdx = -1
                        var i = 0
                        while (i < limit) {
                            if (kvs[i] == key) {
                                dupIdx = i
                                break
                            }
                            i += 2
                        }
                        if (dupIdx >= 0) {
                            when (config.duplicateMapKeyPolicy) {
                                DuplicateMapKeyPolicy.REJECT -> {
                                    fail(
                                        reason = "Duplicate map key ${previewCborItem(key)}",
                                        streamFailOffset = frame.keyStartStreamOffset,
                                        offendingByte = frame.keyFirstByte,
                                        frameCount = frame.parserFrameDepth,
                                    )
                                }
                                DuplicateMapKeyPolicy.KEEP_FIRST -> {
                                    frame.sawDuplicateKeys = true
                                }
                                DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> {
                                    kvs[dupIdx + 1] = child
                                    frame.sawDuplicateKeys = true
                                    if (child.canPropagateInvalidation()) pushMutableChild(child)
                                }
                                DuplicateMapKeyPolicy.KEEP_ALL -> {
                                    kvs[dupIdx + 1] = child
                                    frame.sawDuplicateKeys = true
                                    frame.rawPairs!!.add(key to child)
                                    if (key.canPropagateInvalidation()) pushMutableChild(key)
                                    if (child.canPropagateInvalidation()) pushMutableChild(child)
                                }
                            }
                        } else if (count < TreeFrame.SMALL_MAP_LIMIT) {
                            kvs[limit] = key
                            kvs[limit + 1] = child
                            frame.smallKvCount = count + 1
                            if (config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL) {
                                frame.rawPairs!!.add(key to child)
                            }
                            if (key.canPropagateInvalidation()) pushMutableChild(key)
                            if (child.canPropagateInvalidation()) pushMutableChild(child)
                        } else {
                            val promoted = frame.promoteSmallMap()
                            promoted[key] = child
                            if (config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL) {
                                frame.rawPairs!!.add(key to child)
                            }
                            if (key.canPropagateInvalidation()) pushMutableChild(key)
                            if (child.canPropagateInvalidation()) pushMutableChild(child)
                        }
                    } else {
                        when (config.duplicateMapKeyPolicy) {
                            DuplicateMapKeyPolicy.REJECT -> {
                                if (entries.put(key, child) != null) {
                                    fail(
                                        reason = "Duplicate map key ${previewCborItem(key)}",
                                        streamFailOffset = frame.keyStartStreamOffset,
                                        offendingByte = frame.keyFirstByte,
                                        frameCount = frame.parserFrameDepth,
                                    )
                                }
                                if (key.canPropagateInvalidation()) pushMutableChild(key)
                                if (child.canPropagateInvalidation()) pushMutableChild(child)
                            }
                            DuplicateMapKeyPolicy.KEEP_FIRST -> {
                                if (entries.putIfAbsent(key, child) == null) {
                                    if (key.canPropagateInvalidation()) pushMutableChild(key)
                                    if (child.canPropagateInvalidation()) pushMutableChild(child)
                                } else {
                                    frame.sawDuplicateKeys = true
                                }
                            }
                            DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> {
                                if (entries.put(key, child) != null) {
                                    frame.sawDuplicateKeys = true
                                }
                                if (key.canPropagateInvalidation()) pushMutableChild(key)
                                if (child.canPropagateInvalidation()) pushMutableChild(child)
                            }
                            DuplicateMapKeyPolicy.KEEP_ALL -> {
                                val prev = entries.put(key, child)
                                if (prev != null) {
                                    frame.sawDuplicateKeys = true
                                }
                                frame.rawPairs!!.add(key to child)
                                if (key.canPropagateInvalidation()) pushMutableChild(key)
                                if (child.canPropagateInvalidation()) pushMutableChild(child)
                            }
                        }
                    }
                }
            }
        }
    }

    private class TreeFrame {
        var major: Int = 0
        var indefinite: Boolean = false
        var remaining: Long = 0L
        var entryCount: Long = 0L
        var totalChunkBytes: Long = 0L
        var tagCount: Int = 0
        var bodyStart: Long = 0L
        var tag: CborTag? = null
        var containerParsedDepth: Int = 0
        var parserFrameDepth: Int = 0
        var mutableChildrenStart: Int = 0
        var cappedInitCap: Int = 0

        var byteChunks: ArrayList<CborByteString>? = null
        var textChunks: ArrayList<CborTextString>? = null
        var arrayBuf: Array<CborDataItem?>? = null
        var arrayCount: Int = 0
        var arrayItems: ArrayList<CborDataItem>? = null
        val smallKvs: Array<CborDataItem?> = arrayOfNulls(SMALL_MAP_LIMIT * 2)
        var smallKvCount: Int = 0
        var mapEntries: LinkedHashMap<CborDataItem, CborDataItem>? = null
        var rawPairs: ArrayList<Pair<CborDataItem, CborDataItem>>? = null
        var sawDuplicateKeys: Boolean = false
        var hasDroppedDuplicateHazard: Boolean = false
        var pendingKey: CborDataItem? = null
        var hasPendingKey: Boolean = false
        var keyStartStreamOffset: Long = 0L
        var keyFirstByte: Int = 0

        fun initFrame(
            major: Int,
            indefinite: Boolean,
            declaredRemaining: Long,
            bodyStart: Long,
            tag: CborTag?,
            containerParsedDepth: Int,
            parserFrameDepth: Int,
            maxPreallocBytes: Int,
            keepAllDuplicates: Boolean,
            mutableChildrenStart: Int,
            tagCount: Int = 0,
            knownRemainingBytes: Long = -1L,
        ) {
            this.major = major
            this.indefinite = indefinite
            this.remaining = declaredRemaining
            this.entryCount = 0L
            this.totalChunkBytes = 0L
            this.tagCount = tagCount
            this.bodyStart = bodyStart
            this.tag = tag
            this.containerParsedDepth = containerParsedDepth
            this.parserFrameDepth = parserFrameDepth
            this.mutableChildrenStart = mutableChildrenStart
            this.sawDuplicateKeys = false
            this.hasDroppedDuplicateHazard = false
            this.pendingKey = null
            this.hasPendingKey = false
            this.keyStartStreamOffset = 0L
            this.keyFirstByte = 0
            this.arrayCount = 0
            this.smallKvCount = 0

            val maxArrayCap = maxOf(16L, (maxPreallocBytes.toLong() ushr 2).coerceAtMost(4_194_304L))
            val boundedCap =
                if (!indefinite && declaredRemaining > 0L) {
                    if (knownRemainingBytes >= 0L) {
                        minOf(declaredRemaining, knownRemainingBytes, maxArrayCap).toInt()
                    } else {
                        minOf(declaredRemaining, maxArrayCap).toInt()
                    }
                } else {
                    0
                }
            this.cappedInitCap = boundedCap
            this.byteChunks = if (major == 2) ArrayList() else null
            this.textChunks = if (major == 3) ArrayList() else null
            if (major == 4) {
                if (!indefinite && declaredRemaining <= boundedCap.toLong()) {
                    this.arrayBuf = if (declaredRemaining == 0L) null else arrayOfNulls(declaredRemaining.toInt())
                    this.arrayItems = null
                } else {
                    this.arrayBuf = null
                    this.arrayItems = ArrayList(boundedCap)
                }
            } else {
                this.arrayBuf = null
                this.arrayItems = null
            }
            if (major == 5) {
                // Use inline smallKvs up to SMALL_MAP_LIMIT entries; pre-size LinkedHashMap within maxPreallocBytes.
                val maxTableSlots = Integer.highestOneBit(maxOf(16, (maxPreallocBytes ushr 2).coerceAtMost(1 shl 30)))
                val maxSafeEntries = (maxTableSlots.toLong() * 3L) ushr 2
                this.mapEntries =
                    if (!indefinite && declaredRemaining > SMALL_MAP_LIMIT.toLong()) {
                        val safeEntries: Long =
                            if (knownRemainingBytes >= 0L) {
                                minOf(declaredRemaining, knownRemainingBytes ushr 1, maxSafeEntries)
                            } else {
                                minOf(declaredRemaining, maxSafeEntries)
                            }
                        val mapCap =
                            if (safeEntries > 12L) {
                                minOf((safeEntries * 4L + 2L) / 3L + 1L, maxTableSlots.toLong()).toInt()
                            } else {
                                16
                            }
                        LinkedHashMap(mapCap)
                    } else {
                        null
                    }
                val pairCap =
                    if (keepAllDuplicates && !indefinite && declaredRemaining > 0L) {
                        val maxPairCap = maxOf(16L, (maxPreallocBytes.toLong() ushr 3).coerceAtMost(4_194_304L))
                        if (knownRemainingBytes >= 0L) {
                            minOf(declaredRemaining, knownRemainingBytes ushr 1, maxPairCap).toInt()
                        } else {
                            minOf(declaredRemaining, maxPairCap).toInt()
                        }
                    } else {
                        0
                    }
                this.rawPairs = if (keepAllDuplicates) ArrayList(pairCap) else null
            } else {
                this.mapEntries = null
                this.rawPairs = null
            }
        }

        fun promoteSmallMap(): LinkedHashMap<CborDataItem, CborDataItem> {
            val map = LinkedHashMap<CborDataItem, CborDataItem>(maxOf(32, cappedInitCap))
            val limit = smallKvCount shl 1
            var i = 0
            while (i < limit) {
                map[smallKvs[i]!!] = smallKvs[i + 1]!!
                smallKvs[i] = null
                smallKvs[i + 1] = null
                i += 2
            }
            smallKvCount = 0
            mapEntries = map
            return map
        }

        fun clearReferences() {
            tag = null
            byteChunks = null
            textChunks = null
            arrayBuf = null
            arrayCount = 0
            arrayItems = null
            if (smallKvCount > 0) {
                smallKvs.fill(null, 0, smallKvCount shl 1)
                smallKvCount = 0
            }
            mapEntries = null
            rawPairs = null
            pendingKey = null
            hasPendingKey = false
        }

        fun finish(
            slice: Any,
            wireOffset: Int,
            wireLength: Int,
            policy: DuplicateMapKeyPolicy,
            unmodifiableMaps: Boolean = false,
        ): CborDataItem {
            val out: CborDataItem =
                when (major) {
                    2 ->
                        CborByteString.trustedSlice(
                            tag,
                            slice,
                            wireOffset,
                            wireLength,
                            chunked = true,
                            chunks = byteChunks!!,
                            skipRegisterCachedSubtree = true,
                        )
                    3 -> CborTextString.trustedSlice(tag, slice, wireOffset, wireLength, chunked = true, chunks = textChunks!!)
                    4 -> {
                        val buf = arrayBuf
                        val list = arrayItems
                        if (buf != null) {
                            @Suppress("UNCHECKED_CAST")
                            CborArray.trustedArray(
                                buf as Array<CborDataItem>,
                                tag,
                                slice,
                                chunked = indefinite,
                                skipRegisterCachedSubtree = true,
                                wireOffset = wireOffset,
                                wireLength = wireLength,
                            )
                        } else if (list != null) {
                            CborArray.trusted(
                                list,
                                tag,
                                slice,
                                chunked = indefinite,
                                skipRegisterCachedSubtree = true,
                                wireOffset = wireOffset,
                                wireLength = wireLength,
                            )
                        } else {
                            CborArray.trustedArray(
                                EMPTY_DATA_ITEM_ARRAY,
                                tag,
                                slice,
                                chunked = indefinite,
                                skipRegisterCachedSubtree = true,
                                wireOffset = wireOffset,
                                wireLength = wireLength,
                            )
                        }
                    }
                    else -> {
                        val retainedPairs =
                            if (policy == DuplicateMapKeyPolicy.KEEP_ALL && sawDuplicateKeys) {
                                rawPairs
                            } else {
                                null
                            }
                        val entries = mapEntries
                        if (entries == null) {
                            val count = smallKvCount
                            val kvs: Array<CborDataItem> =
                                if (count == 0) {
                                    EMPTY_DATA_ITEM_ARRAY
                                } else {
                                    val len = count shl 1

                                    @Suppress("UNCHECKED_CAST")
                                    val copy = smallKvs.copyOf(len) as Array<CborDataItem>
                                    smallKvs.fill(null, 0, len)
                                    smallKvCount = 0
                                    copy
                                }
                            CborMap.trustedFlat(
                                kvs = kvs,
                                tag = tag,
                                cbor = slice,
                                chunked = indefinite,
                                rawEntryPairs = retainedPairs,
                                unmodifiable = unmodifiableMaps,
                                skipRegisterCachedSubtree = true,
                                wireOffset = wireOffset,
                                wireLength = wireLength,
                            )
                        } else if (unmodifiableMaps) {
                            CborMap.trustedUnmodifiable(
                                items = entries,
                                tag = tag,
                                cbor = slice,
                                chunked = indefinite,
                                rawEntryPairs = retainedPairs,
                                wireOffset = wireOffset,
                                wireLength = wireLength,
                            )
                        } else {
                            CborMap.trusted(
                                items = entries,
                                tag = tag,
                                cbor = slice,
                                chunked = indefinite,
                                rawEntryPairs = retainedPairs,
                                skipRegisterCachedSubtree = true,
                                wireOffset = wireOffset,
                                wireLength = wireLength,
                            )
                        }
                    }
                }
            if (out is CborByteString) {
                out.parsedDepth = containerParsedDepth
            }
            if (hasDroppedDuplicateHazard ||
                (
                    major == 5 &&
                        sawDuplicateKeys &&
                        (policy == DuplicateMapKeyPolicy.KEEP_FIRST || policy == DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST)
                )
            ) {
                out.droppedDuplicateSliceHazard = true
            }
            return out
        }

        companion object {
            const val SMALL_MAP_LIMIT: Int = 8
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
        rejectOpenDefiniteContainerEnd()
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
        rejectOpenIndefiniteBreakIfPresent(initialTag)

        val outerTagDepth = countOuterPendingTags(initialTag)
        if (outerTagDepth > 0 &&
            initialDepth.toLong() + depth.toLong() + enclosingTagDepth.toLong() + pendingTagDepth.toLong() + outerTagDepth.toLong() >
            effectiveMaxDepth
        ) {
            val firstByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
            fail("CBOR tag nesting depth exceeds maxNestingDepth ($effectiveMaxDepth)", streamOffset, firstByte)
        }

        if (pendingTagDepth == 0 && canReadTaggedScalarInWindow(windowPos, windowLen)) {
            val baseDepth = depth
            val savedBaseDepth = activeTreeBuildBaseDepth
            val savedTreeStart = activeTreeStartStreamOffset
            val savedSuppressMapKey = suppressMapKeyStateForTreeBuild
            activeTreeBuildBaseDepth = baseDepth
            activeTreeStartStreamOffset = streamOffset
            suppressMapKeyStateForTreeBuild = config.mapOrderValidation == null
            try {
                var pendingTag: CborTag? = seedInitialOuterTagsForMaterialization(initialTag)
                while (true) {
                    val tok = tryNextTokenFast(allowRefill = false) ?: error("Expected in-window scalar token")
                    if (tok == CborTokenType.TAG) {
                        pendingTag = CborTag.trusted(rawArgument, pendingTag, currentHeaderLen)
                        continue
                    }
                    val item = buildScalarItemFromCurrentLen(tok, pendingTag, currentHeaderLen)
                    consumeWindowUpTo(windowPos)
                    currentToken = null
                    currentItemWindowStart = -1L
                    return item
                }
            } catch (e: CborException) {
                recoverFromTreeBuildFailureSuspend(baseDepth)
                throw e
            } finally {
                clearTreeBuildStacks()
                activeTreeBuildBaseDepth = savedBaseDepth
                activeTreeStartStreamOffset = savedTreeStart
                suppressMapKeyStateForTreeBuild = savedSuppressMapKey
            }
        }

        val pipe = pipeOrNull!!
        if (
            initialTag == null &&
            depth == 0 &&
            pendingTagDepth == 0 &&
            config.mapOrderValidation == null &&
            pipe.capacity > CborBytePipe.DEFAULT_CAPACITY &&
            windowPos < windowLen
        ) {
            val direct = tryReadCompleteRootItemFromPipeWindow()
            if (direct != null) {
                return direct
            }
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
        val savedSuppressMapKey = suppressMapKeyStateForTreeBuild
        activeTreeBuildBaseDepth = baseDepth
        activeTreeStartStreamOffset = treeStartStream
        activeTreePager = pager
        suppressMapKeyStateForTreeBuild = config.mapOrderValidation == null
        try {
            val seededOuterTag = seedInitialOuterTagsForMaterialization(initialTag)
            val item =
                materializePipeLoop(
                    pager = pager,
                    initialOuterTag = seededOuterTag,
                    hasInitialOpenFrame = false,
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
            clearTreeBuildStacks()
            activeTreeBuildBaseDepth = savedBaseDepth
            activeTreeStartStreamOffset = savedTreeStart
            activeTreePager = savedPager
            suppressMapKeyStateForTreeBuild = savedSuppressMapKey
        }
    }

    private fun materializeCachedPipeString(
        tok: CborTokenType,
        parsedDepth: Int,
    ): CborDataItem {
        val tagChain = buildTagsFromSpool()
        val bodyStartInWin = currentItemWindowStart
        if (bodyStartInWin >= 0L) {
            val untaggedStart = bodyStartInWin + pendingTagRawSpool.size
            val item =
                buildDetachedDefiniteSliceString(
                    tok = tok,
                    tagChain = tagChain,
                    bodyStartInWin = untaggedStart,
                    bodyEndInWin = windowPos,
                    parsedDepth = parsedDepth,
                    cachedTextValue = cachedText,
                )
            consumeWindowUpTo(windowPos)
            cachedMaterializedString = item
            return item
        }
        val payload = if (tok == CborTokenType.BYTE_STRING) cachedBytes!! else cachedText!!.encodeToByteArray()
        val hdrLen = currentHeaderLen
        val wire = ByteArray(hdrLen + payload.size)
        System.arraycopy(currentHeaderBytes, 0, wire, 0, hdrLen)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, wire, hdrLen, payload.size)
        }
        consumeWindowUpTo(windowPos)
        return (
            if (tok == CborTokenType.BYTE_STRING) {
                CborByteString.trustedSlice(tagChain, wire, 0, wire.size).also { it.parsedDepth = parsedDepth }
            } else {
                CborTextString.trustedSlice(tagChain, wire, 0, wire.size, value = cachedText)
            }
        ).also {
            cachedMaterializedString = it
        }
    }

    private suspend fun readCurrentDataItemPipe(
        unmodifiableMaps: Boolean = false,
        detach: Boolean = false,
    ): CborDataItem {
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
        cachedMaterializedString?.let {
            return if (detach) {
                if (unmodifiableMaps) Cbor.detachRawSliceUnmodifiable(it) else Cbor.detachRawSlice(it)
            } else {
                it
            }
        }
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
                val tagChain = buildTagsFromSpool()
                val bodyStart = currentItemWindowStart + pendingTagRawSpool.size
                val item =
                    buildDetachedDefiniteSliceString(
                        tok = tok,
                        tagChain = tagChain,
                        bodyStartInWin = bodyStart,
                        bodyEndInWin = windowPos,
                        parsedDepth = currentParsedDepth,
                        cachedTextValue = null,
                    )
                consumeWindowUpTo(windowPos)
                cachedMaterializedString = item
                return item
            }
            check(payloadBytesReadSoFar == 0L) {
                "Cannot materialize $tok at offset $currentOffset after partial payload read ($payloadBytesReadSoFar bytes)"
            }
        }

        // Case 1: Scalar already finished during nextToken() — skip WireSlabPager completely
        if (tok == CborTokenType.UNSIGNED_INTEGER ||
            tok == CborTokenType.NEGATIVE_INTEGER ||
            tok == CborTokenType.SIMPLE_VALUE ||
            tok == CborTokenType.FLOAT
        ) {
            val tagChain = buildTagsFromSpool()
            consumeWindowUpTo(windowPos)
            return buildScalarItemFromCurrentLen(tok, tagChain, currentHeaderLen)
        }

        // Fast path for TAG wrapping an in-window scalar — skip WireSlabPager completely
        if (tok == CborTokenType.TAG && canReadTaggedScalarInWindow(windowPos, windowLen)) {
            val preTags = buildTagsFromSpool()
            val baseDepth = depth
            val savedBaseDepth = activeTreeBuildBaseDepth
            val savedTreeStart = activeTreeStartStreamOffset
            activeTreeBuildBaseDepth = baseDepth
            activeTreeStartStreamOffset = currentItemStartOffset
            try {
                var pendingTag: CborTag? = preTags
                while (true) {
                    val nextTok = tryNextTokenFast(allowRefill = false) ?: error("Expected in-window scalar token")
                    if (nextTok == CborTokenType.TAG) {
                        pendingTag = CborTag.trusted(rawArgument, pendingTag, currentHeaderLen)
                        continue
                    }
                    val item = buildScalarItemFromCurrentLen(nextTok, pendingTag, currentHeaderLen)
                    consumeWindowUpTo(windowPos)
                    currentItemWindowStart = -1L
                    return item
                }
            } catch (e: CborException) {
                recoverFromTreeBuildFailureSuspend(baseDepth)
                throw e
            } finally {
                activeTreeBuildBaseDepth = savedBaseDepth
                activeTreeStartStreamOffset = savedTreeStart
            }
        }
        val pager = pipeSlabPager!!

        // Case 2: Definite string before payload bytes read
        if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
            beginPagerForCurrentPrefix(pager, includeCurrentHeader = true)
            pager.ensureCopied(window, windowPos, windowLen, allowPrefetch = true)
            val tagEndRel = pendingTagRawSpool.size.toLong()
            val tagChain = buildTagsFromSpool()
            val savedTreeStart = activeTreeStartStreamOffset
            val savedPager = activeTreePager
            activeTreeStartStreamOffset = currentItemStartOffset
            activeTreePager = pager
            try {
                if (!trySkipDefiniteStringInWindow()) {
                    finishPendingStringPayload()
                }
                pager.ensureCopied(window, windowPos, windowLen, allowPrefetch = !detach)
                val bodyEndRel = pager.currentRelOffset(windowPos)
                val item: CborDataItem =
                    if (detach) {
                        val compactWire = pager.compactRangeAlreadyCopied(tagEndRel, bodyEndRel)
                        val wireLen = if (compactWire is ByteArray) compactWire.size else -1
                        if (tok == CborTokenType.BYTE_STRING) {
                            CborByteString.trustedSlice(tagChain, compactWire, 0, wireLen)
                        } else {
                            CborTextString.trustedSlice(tagChain, compactWire, 0, wireLen)
                        }
                    } else {
                        pager.sliceCompactAlreadyCopied(tagEndRel, bodyEndRel)
                        if (tok == CborTokenType.BYTE_STRING) {
                            CborByteString.trustedSlice(
                                tagChain,
                                pager.lastWire,
                                pager.lastWireOffset,
                                pager.lastWireLength,
                            )
                        } else {
                            CborTextString.trustedSlice(
                                tagChain,
                                pager.lastWire,
                                pager.lastWireOffset,
                                pager.lastWireLength,
                            )
                        }
                    }
                if (item is CborByteString) {
                    item.parsedDepth = currentParsedDepth
                }
                cachedMaterializedString = item
                consumeWindowUpTo(windowPos)
                pager.finishTreeAfterConsume(window, windowPos, windowLen, windowReadEpoch)
                return item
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
        val preTags = buildTagsFromSpool()
        val baseDepth = if (tok.isStructureStart) depth - 1 else depth
        val savedBaseDepth = activeTreeBuildBaseDepth
        val savedTreeStart = activeTreeStartStreamOffset
        val savedPager = activeTreePager
        val savedSuppressMapKey = suppressMapKeyStateForTreeBuild
        activeTreeBuildBaseDepth = baseDepth
        activeTreeStartStreamOffset = currentItemStartOffset
        activeTreePager = pager
        suppressMapKeyStateForTreeBuild = config.mapOrderValidation == null
        try {
            val item: CborDataItem
            val rootRelStart: Long
            if (tok == CborTokenType.TAG) {
                item =
                    materializePipeLoop(
                        pager = pager,
                        initialOuterTag = preTags,
                        hasInitialOpenFrame = false,
                        unmodifiableMaps = unmodifiableMaps,
                    )
                rootRelStart = lastMaterializedRootBodyStart
            } else {
                val openIdx = depth - 1
                frameSlots[openIdx]?.disableDuplicateKeyTrackingForTreeBuild()
                val bodyRelStart = pendingTagRawSpool.size.toLong()
                pushPooledTreeFrame(
                    major = stackMajor[openIdx].toInt(),
                    indefinite = stackIndefinite[openIdx],
                    declaredRemaining = stackRemaining[openIdx],
                    bodyStart = bodyRelStart,
                    tag = preTags,
                    containerParsedDepth = initialDepth + openIdx + (enclosingTagDepth - stackTagCount[openIdx]),
                    parserFrameDepth = openIdx,
                    maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                    keepAllDuplicates = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL,
                )
                rootRelStart = bodyRelStart
                item =
                    materializePipeLoop(
                        pager = pager,
                        initialOuterTag = null,
                        hasInitialOpenFrame = true,
                        unmodifiableMaps = unmodifiableMaps,
                    )
            }
            pager.ensureCopied(window, windowPos, windowLen, allowPrefetch = !detach)
            if (detach && item.hasBackingWireSlice) {
                val rootRelEnd = pager.currentRelOffset(windowPos)
                rebasePipeSubtreeInPlace(pager, item, rootRelStart, rootRelEnd)
            }
            consumeWindowUpTo(windowPos)
            pager.finishTreeAfterConsume(window, windowPos, windowLen, windowReadEpoch)
            currentItemWindowStart = -1L
            if (currentToken == CborTokenType.BYTE_STRING || currentToken == CborTokenType.TEXT_STRING) {
                cachedMaterializedString = item
            }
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
            clearTreeBuildStacks()
            activeTreeBuildBaseDepth = savedBaseDepth
            activeTreeStartStreamOffset = savedTreeStart
            activeTreePager = savedPager
            suppressMapKeyStateForTreeBuild = savedSuppressMapKey
        }
    }

    private fun rebasePipeSubtreeInPlace(
        pager: WireSlabPager,
        root: CborDataItem,
        rootRelStart: Long,
        rootRelEnd: Long,
    ) {
        pager.prepareSlabLookupIndex()
        val compactTarget = pager.compactRangeAlreadyCopied(rootRelStart, rootRelEnd)
        val compactBytes = compactTarget as? ByteArray
        val compactSeg = compactTarget as? MemorySegment

        var cur: CborDataItem = root
        while (true) {
            val raw = cur.rawWireOrNull()
            if (raw != null && raw !== compactTarget) {
                val nodeRelStart = pager.resolveNodeRelStart(cur, raw, rootRelStart)
                if (nodeRelStart >= 0L) {
                    val nodeLen = pager.resolveNodeByteLength(cur, raw)
                    val relOff = nodeRelStart - rootRelStart
                    if (compactBytes != null) {
                        cur.rebaseRawWire(compactBytes, relOff.toInt(), nodeLen.toInt())
                    } else if (relOff <= Int.MAX_VALUE.toLong() && nodeLen <= Int.MAX_VALUE.toLong()) {
                        cur.rebaseRawWire(compactSeg, relOff.toInt(), nodeLen.toInt())
                    } else {
                        cur.rebaseRawWire(compactSeg!!.asSlice(relOff, nodeLen), 0, -1)
                    }
                }
                pushBackingWireChildrenForRebase(cur)
            }
            val count = mutableChildrenCount
            if (count == 0) break
            val nextIdx = count - 1
            val stack = mutableChildrenStack
            val next = stack[nextIdx]!!
            stack[nextIdx] = null
            mutableChildrenCount = nextIdx
            cur = next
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

    private fun canReadTaggedScalarInWindow(
        startPos: Long,
        limit: Long,
    ): Boolean {
        var p = startPos
        var tags = 0
        while (p < limit) {
            val b = window.get(ValueLayout.JAVA_BYTE, p).toInt() and 0xff
            val major = b ushr 5
            val info = b and 31
            if (info > 27) return false
            val hdrLen =
                when (info) {
                    in 0..23 -> 1L
                    24 -> 2L
                    25 -> 3L
                    26 -> 5L
                    else -> 9L
                }
            if (p + hdrLen > limit) return false
            if (major == 6) {
                tags++
                if (tags > 32) return false
                p += hdrLen
                continue
            }
            return major == 0 || major == 1 || major == 7
        }
        return false
    }

    private fun buildTagsFromSpool(): CborTag? {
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
            val headerLen = 1 + argLen
            curTag = CborTag.trusted(pendingTagValues[idx].toULong(), curTag, headerLen)
            p += headerLen
            idx++
        }
        return curTag
    }

    private suspend fun materializePipeLoop(
        pager: WireSlabPager,
        initialOuterTag: CborTag?,
        hasInitialOpenFrame: Boolean,
        unmodifiableMaps: Boolean = false,
    ): CborDataItem {
        val keepAllDuplicates = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL
        var pendingTag: CborTag? = initialOuterTag
        if (!hasInitialOpenFrame) {
            activeTreeDepth = 0
            mutableChildrenCount = 0
        }

        cachedText = null
        cachedBytes = null
        cachedMaterializedString = null
        while (true) {
            val topBefore = if (activeTreeDepth > 0) treeFramePool[activeTreeDepth - 1]!! else null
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
                pendingTag = CborTag.trusted(rawArgument, pendingTag, currentHeaderLen)
                continue
            }

            if (tok.isStructureEnd) {
                if (activeTreeDepth <= 0) {
                    throw CborException(
                        message = "Unexpected structure-end token $tok at offset $currentOffset in ${containerPath()}",
                        offset = currentOffset,
                        containerPath = containerPath(),
                    )
                }
                val finished = treeFramePool[--activeTreeDepth]!!
                val relEnd = streamOffset - pager.baseStreamOffset
                pager.sliceCompact(window, windowPos, windowLen, finished.bodyStart, relEnd)
                val completed =
                    finishPooledTreeFrame(
                        finished,
                        pager.lastWire,
                        pager.lastWireOffset,
                        pager.lastWireLength,
                        unmodifiableMaps = unmodifiableMaps,
                    )
                if (activeTreeDepth == 0) return completed
                attachChildToTreeFrame(treeFramePool[activeTreeDepth - 1]!!, completed)
                continue
            }

            val itemTag = pendingTag
            pendingTag = null
            val bodyRelStart = currentOffset - pager.baseStreamOffset
            if (activeTreeDepth == 0) {
                lastMaterializedRootBodyStart = bodyRelStart
            }

            if (tok.isStructureStart) {
                val openIdx = depth - 1
                val containerParsedDepth = initialDepth + openIdx + (enclosingTagDepth - stackTagCount[openIdx])
                pushPooledTreeFrame(
                    major = stackMajor[openIdx].toInt(),
                    indefinite = stackIndefinite[openIdx],
                    declaredRemaining = stackRemaining[openIdx],
                    bodyStart = bodyRelStart,
                    tag = itemTag,
                    containerParsedDepth = containerParsedDepth,
                    parserFrameDepth = openIdx,
                    maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                    keepAllDuplicates = keepAllDuplicates,
                )
                continue
            }

            val completed: CborDataItem =
                if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
                    if (!trySkipDefiniteStringInWindow()) {
                        finishPendingStringPayload()
                    }
                    val bodyRelEnd = streamOffset - pager.baseStreamOffset
                    pager.sliceCompact(window, windowPos, windowLen, bodyRelStart, bodyRelEnd)
                    if (tok == CborTokenType.BYTE_STRING) {
                        CborByteString.trustedSlice(
                            itemTag,
                            pager.lastWire,
                            pager.lastWireOffset,
                            pager.lastWireLength,
                        ).also { it.parsedDepth = initialDepth + depth + enclosingTagDepth }
                    } else {
                        val predecodedKeyText =
                            if (activeTreeDepth > 0 && pager.lastWire is MultiSlabSlice) {
                                val pf = treeFramePool[activeTreeDepth - 1]!!
                                if (pf.major == 5 && !pf.hasPendingKey) {
                                    decodeMultiSlabTextPayload(pager.lastWire as MultiSlabSlice)
                                } else {
                                    null
                                }
                            } else {
                                null
                            }
                        CborTextString.trustedSlice(
                            itemTag,
                            pager.lastWire,
                            pager.lastWireOffset,
                            pager.lastWireLength,
                            value = predecodedKeyText,
                        )
                    }
                } else {
                    buildScalarItemFromCurrentLen(tok, itemTag, currentHeaderLen)
                }

            if (activeTreeDepth == 0) return completed
            attachChildToTreeFrame(treeFramePool[activeTreeDepth - 1]!!, completed)
        }
    }

    private fun decodeMultiSlabTextPayload(slice: MultiSlabSlice): String {
        val info = slice.firstByte.toInt() and 31
        val hdr =
            when (info) {
                in 0..23 -> 1L
                24 -> 2L
                25 -> 3L
                26 -> 5L
                else -> 9L
            }
        val lenLong = slice.byteLength - hdr
        if (lenLong > Int.MAX_VALUE.toLong()) {
            throw CborException("Text string length $lenLong exceeds JVM array limit")
        }
        val len = lenLong.toInt()
        val out = ByteArray(len)
        var skip = hdr
        var dstOff = 0
        for (seg in slice.segments) {
            val size = seg.byteSize()
            if (skip >= size) {
                skip -= size
                continue
            }
            val n = (size - skip).toInt()
            if (n > 0) {
                MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, skip, out, dstOff, n)
                dstOff += n
            }
            skip = 0L
        }
        return out.decodeToString(throwOnInvalidSequence = true)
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
            if (activeKeyCanonicalizers > 0) {
                notifyCanonicalStringPayload(window, startPos, chunk)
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
        baseStreamOffset: Long = windowBaseOffset,
    ) {
        var p = start

        // Finish any multi-byte UTF-8 sequence carried over from the previous pipe chunk
        while (utf8Needed > 0 && p < end) {
            val bOffset = baseStreamOffset + p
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
            val firstStreamOffset = baseStreamOffset + firstPos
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
                    fail("Invalid UTF-8 continuation byte", baseStreamOffset + secondPos, second)
                }
                if ((first == 0xe0 && second < 0xa0) || (first == 0xed && second >= 0xa0) ||
                    (first == 0xf0 && second < 0x90) || (first == 0xf4 && second >= 0x90)
                ) {
                    fail("Invalid UTF-8 scalar value", baseStreamOffset + secondPos, second)
                }
                p++
                repeat(count - 1) {
                    val contPos = p
                    val cont = seg.get(ValueLayout.JAVA_BYTE, p++).toInt() and 0xff
                    if (cont !in 0x80..0xbf) {
                        fail("Invalid UTF-8 continuation byte", baseStreamOffset + contPos, cont)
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
                    val bOffset = baseStreamOffset + p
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

    private fun rejectOpenDefiniteContainerEnd() {
        if (pendingTagDepth != 0 || depth <= 0) return
        val topIdx = depth - 1
        val topMajor = stackMajor[topIdx].toInt()
        if (!stackIndefinite[topIdx] && stackRemaining[topIdx] == 0L && !(topMajor == 5 && stackInValue[topIdx])) {
            val curOffset = streamOffset
            val path = containerPath()
            val endTok = if (topMajor == 4) CborTokenType.END_ARRAY else CborTokenType.END_MAP
            throw CborException(
                message =
                    "Cannot materialize CborDataItem at end of definite-length ${containerKind(topMajor)} " +
                        "at offset $curOffset in $path; call nextToken() to consume $endTok",
                offset = curOffset,
                containerPath = path,
            )
        }
    }

    private fun rejectOpenIndefiniteBreakIfPresent(initialTag: CborTag?) {
        if (initialTag != null || pendingTagDepth != 0 || depth <= 0) return
        val topIdx = depth - 1
        val topMajor = stackMajor[topIdx].toInt()
        if (!stackIndefinite[topIdx] || (topMajor == 5 && stackInValue[topIdx])) return
        val nextByte = window.get(ValueLayout.JAVA_BYTE, windowPos).toInt() and 0xff
        if (nextByte == 0xff) {
            fail(
                reason =
                    "Cannot materialize CborDataItem at break stop code in indefinite ${containerKind(topMajor)}; " +
                        "call nextToken() to consume break",
                streamFailOffset = streamOffset,
                offendingByte = 0xff,
            )
        }
    }

    private fun isSubtreeValidationSuspended(): Boolean =
        unvalidatedSubtreeBaseDepth >= 0 && depth >= unvalidatedSubtreeBaseDepth

    private fun effectiveMapKeyTracking(): MapKeyTracking {
        if ((activeTreeBuildBaseDepth >= 0 && depth >= activeTreeBuildBaseDepth) ||
            (permissiveMapKeyBaseDepth >= 0 && depth >= permissiveMapKeyBaseDepth) ||
            isSubtreeValidationSuspended()
        ) {
            return MapKeyTracking.NONE
        }
        return if (config.duplicateMapKeyPolicy != DuplicateMapKeyPolicy.REJECT) {
            MapKeyTracking.NONE
        } else {
            config.mapKeyTracking
        }
    }

    /**
     * Temporarily suppresses duplicate map-key rejection for the current or upcoming subtree on this parser.
     *
     * Used by domain decoders whose inner map grammar permits duplicate keys inside an outer strict-map document.
     *
     * @return Previous permissive base depth token to pass to [exitPermissiveMapKeySubtree].
     */
    @JvmSynthetic
    public fun enterPermissiveMapKeySubtree(): Int {
        val saved = permissiveMapKeyBaseDepth
        val targetDepth = if (currentToken == CborTokenType.START_MAP) depth - 1 else depth
        if (currentToken == CborTokenType.START_MAP && targetDepth >= 0) {
            frameSlots[targetDepth]?.disableDuplicateKeyTrackingForTreeBuild()
        }
        if (saved < 0 || targetDepth < saved) {
            permissiveMapKeyBaseDepth = targetDepth
        }
        return saved
    }

    /**
     * Restores the permissive map-key base depth returned by [enterPermissiveMapKeySubtree].
     *
     * @param savedDepth Depth token previously returned by [enterPermissiveMapKeySubtree].
     */
    @JvmSynthetic
    public fun exitPermissiveMapKeySubtree(savedDepth: Int) {
        permissiveMapKeyBaseDepth = savedDepth
    }

    private fun onItemStartingInParent(
        itemStartOffset: Long,
        initialByte: Int,
    ) {
        if (depth == 0) return
        val parentIndex = depth - 1
        if (stackMajor[parentIndex].toInt() != 5 || stackInValue[parentIndex]) return
        if (suppressMapKeyStateForTreeBuild && parentIndex >= activeTreeBuildBaseDepth) return
        if (permissiveMapKeyBaseDepth >= 0 && parentIndex >= permissiveMapKeyBaseDepth && config.mapOrderValidation == null) return
        val parent = frameAt(parentIndex)
        if (!parent.keyActive) {
            parent.clearPendingKeyPreview()
            parent.keyActive = true
            parent.keyStartOffset = itemStartOffset
            parent.keyFirstByte = initialByte
            val keyMajor = initialByte ushr 5
            val needOrderForFrame =
                config.mapOrderValidation != null &&
                    (parent.indefinite || parent.remaining > 1L || parent.hasPrevOrderKey)
            val directRawOrder = needOrderForFrame && canCompareRawKeyBytesDirectly()
            val canonicalOrder = needOrderForFrame && !directRawOrder
            val tracking = parent.mapKeyTracking

            if (tracking == MapKeyTracking.BOUNDED || (tracking == MapKeyTracking.FULL && keyMajor in 4..5)) {
                if (activeSemanticHashers == 0) {
                    parserSemanticHasher.reset()
                }
                parent.capturingSemanticKey = true
                activeSemanticHashers++
            }

            if (canonicalOrder) {
                if (isInMemorySlice) {
                    if (activeKeyCanonicalizers == 0) {
                        parserKeyCanonicalizer.beginLazyInWindow(windowPos, parentIndex)
                    }
                    parent.beginCanonicalKeyCapture(parserKeyCanonicalizer)
                    parent.capturingCanonicalKey = true
                    activeKeyCanonicalizers++
                } else {
                    val canonSpool = ensureSharedCanonicalKeySpool()
                    if (activeKeyCanonicalizers == 0) {
                        maybeCompactSharedCanonicalKeySpool(0L)
                        parserKeyCanonicalizer.beginActiveOnSpool(canonSpool)
                    }
                    parent.beginCanonicalKeyCapture(parserKeyCanonicalizer)
                    parent.capturingCanonicalKey = true
                    activeKeyCanonicalizers++
                }
            } else if (directRawOrder && !isInMemorySlice) {
                val orderSpool = ensureSharedOrderKeySpool()
                maybeCompactSharedOrderKeySpool(0L)
                parent.beginSharedOrderSpool(orderSpool.writeOffset)
                parent.capturingOrderSpool = true
                activeOrderSpoolCaptures++
                activeKeyCaptures++
            }

            when (keyMajor) {
                0, 1, 7 -> {
                    if (needOrderForFrame && isInMemorySlice) {
                        parent.beginLazyWindowKey(window, windowPos)
                    }
                }
                2, 3 -> {
                    val indefinite = (initialByte and 31) == 31
                    parent.beginStringKey(major = keyMajor, indefinite = indefinite, hasSingleTag = false, singleTag = 0L)
                    activeStringKeyFrame = parent
                    if (needOrderForFrame && isInMemorySlice) {
                        parent.beginLazyWindowKey(window, windowPos)
                    }
                }
                6 -> {
                    if (tracking == MapKeyTracking.BOUNDED) {
                        parent.beginComplexKey()
                        parent.beginLazyWindowKey(window, windowPos)
                    } else {
                        parent.beginPendingSingleTagKey()
                        if (isInMemorySlice || tracking != MapKeyTracking.FULL) {
                            parent.beginLazyWindowKey(window, windowPos)
                        }
                    }
                }
                else -> {
                    parent.beginComplexKey()
                    if (isInMemorySlice) {
                        parent.beginLazyWindowKey(window, windowPos)
                    } else {
                        if (tracking == MapKeyTracking.FULL) {
                            parent.beginSharedComplexSpool(ensureSharedComplexKeyPool().size)
                            parent.capturingComplexSpool = true
                            activeComplexSpoolCaptures++
                            activeKeyCaptures++
                        } else {
                            parent.beginLazyWindowKey(window, windowPos)
                        }
                    }
                }
            }
        }
    }

    private fun promotePendingSingleTagToComplex(
        parent: ParserFrame,
        firstTag: ULong,
    ) {
        parent.beginComplexKey()
        val tracking = parent.mapKeyTracking
        if (tracking == MapKeyTracking.FULL) {
            if (activeSemanticHashers == 0) {
                parserSemanticHasher.reset()
                parserSemanticHasher.onTag(firstTag)
            }
            parent.capturingSemanticKey = true
            activeSemanticHashers++
            if (!isInMemorySlice) {
                parent.clearLazyWindowKey()
                val pool = ensureSharedComplexKeyPool()
                if (activeComplexSpoolCaptures > 0) {
                    val start =
                        (pool.size - pendingTagRawSpool.size.toLong() - currentHeaderLen.toLong()).coerceAtLeast(0L)
                    parent.beginSharedComplexSpool(start)
                } else {
                    val start = pool.size
                    pool.append(pendingTagRawSpool.buffer, 0, pendingTagRawSpool.size)
                    pool.append(currentHeaderBytes, 0, currentHeaderLen)
                    parent.beginSharedComplexSpool(start)
                }
                parent.capturingComplexSpool = true
                activeComplexSpoolCaptures++
                activeKeyCaptures++
            }
        } else if (!isInMemorySlice && !parent.hasActiveLazyWindowKey) {
            if (parent.seedComplexPreviewPrefix(
                    pendingTagRawSpool.buffer,
                    pendingTagRawSpool.size,
                    currentHeaderBytes,
                    currentHeaderLen,
                ) && !parent.capturingKey
            ) {
                parent.capturingKey = true
                activeFrameKeyCaptures++
                activeKeyCaptures++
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
            ensureSharedComplexKeyPool().appendSegment(window, startInWin, len)
        }
        if (activeOrderSpoolCaptures > 0) {
            maybeCompactSharedOrderKeySpool(len)
            ensureSharedOrderKeySpool().appendSegment(window, startInWin, len)
        }
        if (activeFrameKeyCaptures > 0) {
            for (i in 0 until depth) {
                val frame = frameSlots[i] ?: continue
                if (frame.capturingKey && frame.appendKeySliceAndCheckDisarm(window, startInWin, len)) {
                    frame.capturingKey = false
                    activeFrameKeyCaptures--
                    activeKeyCaptures--
                }
            }
        }
    }

    private fun isPreferredHeaderWidth(
        info: Int,
        unsigned: ULong,
    ): Boolean =
        when {
            info < 24 -> true
            info == 24 -> unsigned >= 24uL
            info == 25 -> unsigned >= 256uL
            info == 26 -> unsigned >= 65536uL
            info == 27 -> unsigned >= 4294967296uL
            else -> false
        }

    private fun materializeCanonicalizerFromCleanWindow(cleanEndWinPos: Long) {
        val canonSpool = ensureSharedCanonicalKeySpool()
        val cleanStart = parserKeyCanonicalizer.cleanBaseWinPos
        val cleanLen = (cleanEndWinPos - cleanStart).coerceAtLeast(0L)
        maybeCompactSharedCanonicalKeySpool(cleanLen + 16L)
        val rawBase = canonSpool.writeOffset
        if (cleanLen > 0L) {
            canonSpool.appendSegment(window, cleanStart, cleanLen)
        }
        val outermostIdx = parserKeyCanonicalizer.outermostMapIndex
        parserKeyCanonicalizer.activateMaterializedFromCleanSlice(canonSpool, cleanLen)
        for (i in outermostIdx until depth) {
            val f = frameSlots[i] ?: continue
            val ms = f.mapStateOrNull() ?: continue
            if (ms.capturingCanonicalKey && !ms.curCanonFromSpool) {
                val rel = (ms.lazyKeyWindowStart() - cleanStart).coerceAtLeast(0L)
                ms.promoteToMaterializedCanonicalSpool(rawBase + rel, rel)
            }
        }
        for (i in (outermostIdx + 1) until depth) {
            val maj = stackMajor[i].toInt()
            parserKeyCanonicalizer.seedOpenDefiniteContainer(maj)
            stackCanonicalMark[i] = parserKeyCanonicalizer.currentStackDepth() - 1
        }
    }

    private fun notifyCanonicalTag(
        info: Int,
        uTag: ULong,
    ) {
        if (!parserKeyCanonicalizer.isMaterialized) {
            if (isPreferredHeaderWidth(info, uTag) && uTag != 2uL && uTag != 3uL) {
                return
            }
            materializeCanonicalizerFromCleanWindow(windowPos - currentHeaderLen)
        }
        parserKeyCanonicalizer.onTag(uTag)
    }

    private fun notifyCanonicalInteger(
        major: Int,
        info: Int,
        uArg: ULong,
    ) {
        if (!parserKeyCanonicalizer.isMaterialized) {
            if (isPreferredHeaderWidth(info, uArg)) return
            materializeCanonicalizerFromCleanWindow(windowPos - currentHeaderLen)
        }
        parserKeyCanonicalizer.onInteger(major, uArg)
    }

    private fun notifyCanonicalSimple(uArg: ULong) {
        if (!parserKeyCanonicalizer.isMaterialized) return
        parserKeyCanonicalizer.onSimple(uArg)
    }

    private fun notifyCanonicalFloat16(
        halfBits: Int,
        v: Double,
    ) {
        if (!parserKeyCanonicalizer.isMaterialized) {
            if (halfBits != 0x8000 && (!v.isNaN() || halfBits == 0x7e00)) return
            materializeCanonicalizerFromCleanWindow(windowPos - currentHeaderLen)
        }
        parserKeyCanonicalizer.onFloat(v)
    }

    private fun notifyCanonicalFloatWide(
        widthBytes: Int,
        v: Double,
    ) {
        if (!parserKeyCanonicalizer.isMaterialized) {
            if (!v.isNaN() && v.toRawBits() != Long.MIN_VALUE && shortestFloatByteWidth(v) == widthBytes) {
                return
            }
            materializeCanonicalizerFromCleanWindow(windowPos - currentHeaderLen)
        }
        parserKeyCanonicalizer.onFloat(v)
    }

    private fun notifyCanonicalStartDefiniteString(
        major: Int,
        info: Int,
        declaredLen: Long,
    ) {
        if (!parserKeyCanonicalizer.isMaterialized) {
            if (isPreferredHeaderWidth(info, declaredLen.toULong())) return
            materializeCanonicalizerFromCleanWindow(windowPos - currentHeaderLen)
        }
        parserKeyCanonicalizer.onStartDefiniteString(major, declaredLen)
    }

    private fun notifyCanonicalStartIndefiniteString(major: Int): Int {
        if (!parserKeyCanonicalizer.isMaterialized) {
            materializeCanonicalizerFromCleanWindow(windowPos - currentHeaderLen)
        }
        val mark = parserKeyCanonicalizer.currentStackDepth()
        parserKeyCanonicalizer.onStartIndefiniteString(major)
        return mark
    }

    private fun notifyCanonicalStringPayload(
        seg: MemorySegment,
        offset: Long,
        length: Long,
    ) {
        if (!parserKeyCanonicalizer.isMaterialized) return
        maybeCompactSharedCanonicalKeySpool(length)
        parserKeyCanonicalizer.onStringPayload(seg, offset, length)
    }

    private fun notifyCanonicalEndDefiniteString() {
        if (!parserKeyCanonicalizer.isMaterialized) return
        parserKeyCanonicalizer.onEndDefiniteString()
    }

    private fun notifyCanonicalEndIndefiniteString() {
        if (!parserKeyCanonicalizer.isMaterialized) return
        parserKeyCanonicalizer.onEndIndefiniteString()
    }

    private fun notifyCanonicalStartContainer(
        major: Int,
        info: Int,
        declaredLen: Long,
    ): Int {
        if (!parserKeyCanonicalizer.isMaterialized) {
            if (info != 31 && isPreferredHeaderWidth(info, declaredLen.toULong())) {
                return 0
            }
            materializeCanonicalizerFromCleanWindow(windowPos - currentHeaderLen)
        }
        val mark = parserKeyCanonicalizer.currentStackDepth()
        parserKeyCanonicalizer.onStartContainer(major, indefinite = info == 31, declaredLen = declaredLen)
        return mark
    }

    private fun notifyCanonicalEndContainer() {
        if (!parserKeyCanonicalizer.isMaterialized) return
        parserKeyCanonicalizer.onEndContainer()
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

    private fun onItemCompleted() {
        currentTokenCompletedItem = true
        val parentIndex = depth - 1
        if (parentIndex < 0) {
            if (pendingTagDepth == 0 && !pendingStringCompletion) {
                documentStartOffset = windowBaseOffset + windowPos
            }
            return
        }
        when (stackMajor[parentIndex].toInt()) {
            4 -> {
                stackIndex[parentIndex]++
                if (!stackIndefinite[parentIndex]) stackRemaining[parentIndex]--
            }
            2, 3 -> stackIndex[parentIndex]++
            5 -> {
                if ((suppressMapKeyStateForTreeBuild && parentIndex >= activeTreeBuildBaseDepth) ||
                    (permissiveMapKeyBaseDepth >= 0 && parentIndex >= permissiveMapKeyBaseDepth && config.mapOrderValidation == null)
                ) {
                    if (!stackInValue[parentIndex]) {
                        stackInValue[parentIndex] = true
                    } else {
                        stackInValue[parentIndex] = false
                        stackIndex[parentIndex]++
                        if (!stackIndefinite[parentIndex]) stackRemaining[parentIndex]--
                    }
                    return
                }
                onMapChildCompletedSlow(frameAt(parentIndex), parentIndex, suppressValidationError = false)
            }
        }
    }

    private fun onItemCompleted(suppressValidationError: Boolean) {
        currentTokenCompletedItem = true
        val parentIndex = depth - 1
        if (parentIndex < 0) {
            if (pendingTagDepth == 0 && !pendingStringCompletion) {
                documentStartOffset = windowBaseOffset + windowPos
            }
            return
        }
        when (stackMajor[parentIndex].toInt()) {
            4 -> {
                stackIndex[parentIndex]++
                if (!stackIndefinite[parentIndex]) stackRemaining[parentIndex]--
            }
            2, 3 -> stackIndex[parentIndex]++
            5 -> {
                if ((suppressMapKeyStateForTreeBuild && parentIndex >= activeTreeBuildBaseDepth) ||
                    (permissiveMapKeyBaseDepth >= 0 && parentIndex >= permissiveMapKeyBaseDepth && config.mapOrderValidation == null)
                ) {
                    if (!stackInValue[parentIndex]) {
                        stackInValue[parentIndex] = true
                    } else {
                        stackInValue[parentIndex] = false
                        stackIndex[parentIndex]++
                        if (!stackIndefinite[parentIndex]) stackRemaining[parentIndex]--
                    }
                    return
                }
                onMapChildCompletedSlow(frameAt(parentIndex), parentIndex, suppressValidationError)
            }
        }
    }

    private fun onMapChildCompletedSlow(
        parent: ParserFrame,
        parentIndex: Int,
        suppressValidationError: Boolean,
    ) {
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
            if (parent.capturingOrderSpool) {
                parent.capturingOrderSpool = false
                activeOrderSpoolCaptures--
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
            if (parent.capturingCanonicalKey) {
                parent.capturingCanonicalKey = false
                activeKeyCanonicalizers--
                parent.finalizeCanonicalKey(parserKeyCanonicalizer, suppressValidationError)
                if (activeKeyCanonicalizers == 0) {
                    parserKeyCanonicalizer.reset()
                }
            }
            parent.endKeyCapture(window, windowPos, windowBaseOffset + windowPos, suppressValidationError)

            var orderErrorKeyPreview: String? = null
            val orderValidation = config.mapOrderValidation
            if (orderValidation != null) {
                if (!suppressValidationError && parent.checkAndAdvanceKeyOrder(window, isInMemorySlice, orderValidation)) {
                    orderErrorKeyPreview = parent.previewCurrentKeySafe(window)
                }
                if (activeOrderSpoolCaptures == 0 && sharedOrderKeySpool != null) {
                    maybeCompactSharedOrderKeySpool(0L)
                }
                if (activeKeyCanonicalizers == 0 && sharedCanonicalKeySpool != null) {
                    maybeCompactSharedCanonicalKeySpool(0L)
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

    private fun abortFastByteArrayDecode(): CborDataItem? {
        clearTreeBuildStacks()
        return null
    }

    private fun validateUtf8FastByteArray(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Boolean {
        var i = start
        while (i < end) {
            val b0 = buf[i++].toInt() and 0xff
            if (b0 < 0x80) continue
            when (b0) {
                in 0xc2..0xdf -> {
                    if (i >= end) return false
                    val b1 = buf[i++].toInt() and 0xff
                    if (b1 !in 0x80..0xbf) return false
                }
                in 0xe0..0xef -> {
                    if (i + 1 >= end) return false
                    val b1 = buf[i++].toInt() and 0xff
                    if (b1 !in 0x80..0xbf) return false
                    if ((b0 == 0xe0 && b1 < 0xa0) || (b0 == 0xed && b1 >= 0xa0)) return false
                    val b2 = buf[i++].toInt() and 0xff
                    if (b2 !in 0x80..0xbf) return false
                }
                in 0xf0..0xf4 -> {
                    if (i + 2 >= end) return false
                    val b1 = buf[i++].toInt() and 0xff
                    if (b1 !in 0x80..0xbf) return false
                    if ((b0 == 0xf0 && b1 < 0x90) || (b0 == 0xf4 && b1 >= 0x90)) return false
                    val b2 = buf[i++].toInt() and 0xff
                    if (b2 !in 0x80..0xbf) return false
                    val b3 = buf[i++].toInt() and 0xff
                    if (b3 !in 0x80..0xbf) return false
                }
                else -> return false
            }
        }
        return true
    }

    private fun attachChildFast(
        frame: TreeFrame,
        child: CborDataItem,
        dupPolicy: DuplicateMapKeyPolicy,
        maxColLen: Long,
        maxChunks: Long,
    ): Boolean {
        when (frame.major) {
            2 -> {
                val chunks = frame.byteChunks!!
                if (chunks.size.toLong() >= maxChunks) return false
                chunks.add(child as CborByteString)
                if (child.canPropagateInvalidation()) {
                    pushMutableChild(child)
                }
                return true
            }
            3 -> {
                val chunks = frame.textChunks!!
                if (chunks.size.toLong() >= maxChunks) return false
                chunks.add(child as CborTextString)
                return true
            }
            4 -> {
                val buf = frame.arrayBuf
                if (buf != null) {
                    buf[frame.arrayCount++] = child
                    frame.remaining--
                } else {
                    val list = frame.arrayItems!!
                    if (frame.indefinite) {
                        if (list.size.toLong() >= maxColLen) return false
                    } else {
                        frame.remaining--
                    }
                    list.add(child)
                }
                if (child.canPropagateInvalidation()) {
                    pushMutableChild(child)
                }
                return true
            }
            else -> {
                if (!frame.hasPendingKey) {
                    if (frame.indefinite && frame.entryCount >= maxColLen) return false
                    frame.pendingKey = child
                    frame.hasPendingKey = true
                    return true
                }
                val key = frame.pendingKey!!
                frame.pendingKey = null
                frame.hasPendingKey = false
                val entries = frame.mapEntries
                if (entries == null) {
                    val kvs = frame.smallKvs
                    val count = frame.smallKvCount
                    val limit = count shl 1
                    var dupIdx = -1
                    var i = 0
                    while (i < limit) {
                        if (kvs[i] == key) {
                            dupIdx = i
                            break
                        }
                        i += 2
                    }
                    if (dupIdx >= 0) {
                        when (dupPolicy) {
                            DuplicateMapKeyPolicy.REJECT -> return false
                            DuplicateMapKeyPolicy.KEEP_FIRST -> {
                                frame.sawDuplicateKeys = true
                            }
                            DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> {
                                kvs[dupIdx + 1] = child
                                frame.sawDuplicateKeys = true
                                if (child.canPropagateInvalidation()) pushMutableChild(child)
                            }
                            DuplicateMapKeyPolicy.KEEP_ALL -> {
                                kvs[dupIdx + 1] = child
                                frame.sawDuplicateKeys = true
                                frame.rawPairs!!.add(key to child)
                                if (key.canPropagateInvalidation()) pushMutableChild(key)
                                if (child.canPropagateInvalidation()) pushMutableChild(child)
                            }
                        }
                    } else if (count < TreeFrame.SMALL_MAP_LIMIT) {
                        kvs[limit] = key
                        kvs[limit + 1] = child
                        frame.smallKvCount = count + 1
                        if (dupPolicy == DuplicateMapKeyPolicy.KEEP_ALL) {
                            frame.rawPairs!!.add(key to child)
                        }
                        if (key.canPropagateInvalidation()) pushMutableChild(key)
                        if (child.canPropagateInvalidation()) pushMutableChild(child)
                    } else {
                        val promoted = frame.promoteSmallMap()
                        promoted[key] = child
                        if (dupPolicy == DuplicateMapKeyPolicy.KEEP_ALL) {
                            frame.rawPairs!!.add(key to child)
                        }
                        if (key.canPropagateInvalidation()) pushMutableChild(key)
                        if (child.canPropagateInvalidation()) pushMutableChild(child)
                    }
                } else {
                    when (dupPolicy) {
                        DuplicateMapKeyPolicy.REJECT -> {
                            if (entries.put(key, child) != null) return false
                            if (key.canPropagateInvalidation()) pushMutableChild(key)
                            if (child.canPropagateInvalidation()) pushMutableChild(child)
                        }
                        DuplicateMapKeyPolicy.KEEP_FIRST -> {
                            if (entries.putIfAbsent(key, child) == null) {
                                if (key.canPropagateInvalidation()) pushMutableChild(key)
                                if (child.canPropagateInvalidation()) pushMutableChild(child)
                            } else {
                                frame.sawDuplicateKeys = true
                            }
                        }
                        DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> {
                            if (entries.put(key, child) != null) {
                                frame.sawDuplicateKeys = true
                            }
                            if (key.canPropagateInvalidation()) pushMutableChild(key)
                            if (child.canPropagateInvalidation()) pushMutableChild(child)
                        }
                        DuplicateMapKeyPolicy.KEEP_ALL -> {
                            if (entries.put(key, child) != null) {
                                frame.sawDuplicateKeys = true
                            }
                            frame.rawPairs!!.add(key to child)
                            if (key.canPropagateInvalidation()) pushMutableChild(key)
                            if (child.canPropagateInvalidation()) pushMutableChild(child)
                        }
                    }
                }
                if (frame.indefinite) {
                    frame.entryCount++
                } else {
                    frame.remaining--
                }
                return true
            }
        }
    }

    private fun decodeTreeFastFromByteArray(
        buf: ByteArray,
        heapBase: Int,
        startWinPos: Int,
        endWinPos: Int,
        unmodifiableMaps: Boolean,
    ): CborDataItem? {
        val constraints = config.streamConstraints
        val maxDocBytes = constraints.maxDocumentBytes
        val docUsedBefore = (windowBaseOffset + startWinPos.toLong()) - documentStartOffset
        if (docUsedBefore > maxDocBytes) return null
        val remDoc = maxDocBytes - docUsedBefore
        val availLen = endWinPos - startWinPos
        val limit = if (remDoc < availLen.toLong()) startWinPos + remDoc.toInt() else endWinPos

        val maxDepth = effectiveMaxDepth
        val maxColLen = constraints.maxCollectionLength
        val maxStrBytes = constraints.maxStringBytes
        val maxChunks = constraints.maxChunks
        val maxPrealloc = constraints.maxPreallocationBytes
        val allowIndef = config.allowIndefiniteLength
        val validateBignums = config.validateBignumTags
        val dupPolicy = config.duplicateMapKeyPolicy
        val keepAllDups = dupPolicy == DuplicateMapKeyPolicy.KEEP_ALL
        val baseDepth = initialDepth

        var p = startWinPos
        var pendingTag: CborTag? = null
        var curTagCount = 0
        var enclosingTags = 0
        var top: TreeFrame? = null
        activeTreeDepth = 0
        mutableChildrenCount = 0
        cachedText = null
        cachedBytes = null
        cachedMaterializedString = null

        while (true) {
            if (p >= limit) return abortFastByteArrayDecode()
            val itemStart = p
            val b0 = buf[heapBase + p++].toInt() and 0xff

            if (b0 == 0xff) {
                val curTop = top
                if (
                    curTop == null ||
                    !curTop.indefinite ||
                    pendingTag != null ||
                    (curTop.major == 5 && curTop.hasPendingKey)
                ) {
                    return abortFastByteArrayDecode()
                }
                activeTreeDepth--
                enclosingTags -= curTop.tagCount
                val bodyOff = curTop.bodyStart.toInt()
                var curItem = finishPooledTreeFrame(curTop, buf, heapBase + bodyOff, p - bodyOff, unmodifiableMaps)
                top = if (activeTreeDepth > 0) treeFramePool[activeTreeDepth - 1] else null
                while (true) {
                    val parent = top
                    if (parent == null) {
                        val endPos = p.toLong()
                        windowPos = endPos
                        documentStartOffset = windowBaseOffset + endPos
                        return curItem
                    }
                    if (!attachChildFast(parent, curItem, dupPolicy, maxColLen, maxChunks)) {
                        return abortFastByteArrayDecode()
                    }
                    if (!parent.indefinite && parent.remaining == 0L) {
                        activeTreeDepth--
                        enclosingTags -= parent.tagCount
                        val pOff = parent.bodyStart.toInt()
                        curItem = finishPooledTreeFrame(parent, buf, heapBase + pOff, p - pOff, unmodifiableMaps)
                        top = if (activeTreeDepth > 0) treeFramePool[activeTreeDepth - 1] else null
                        continue
                    }
                    break
                }
                continue
            }

            val major = b0 ushr 5
            val info = b0 and 31

            val curTopBefore = top
            if (curTopBefore != null && (curTopBefore.major == 2 || curTopBefore.major == 3)) {
                if (pendingTag != null || major != curTopBefore.major || info == 31) {
                    return abortFastByteArrayDecode()
                }
            }

            if (pendingTag != null && validateBignums && (pendingTag.ulongValue == 2uL || pendingTag.ulongValue == 3uL) && major != 2) {
                return abortFastByteArrayDecode()
            }

            if (info == 31) {
                if (!allowIndef || major !in 2..5) return abortFastByteArrayDecode()
                val containerDepth = baseDepth + activeTreeDepth + enclosingTags
                if (containerDepth.toLong() + curTagCount.toLong() + 1L > maxDepth) {
                    return abortFastByteArrayDecode()
                }
                val pushed =
                    pushPooledTreeFrame(
                        major = major,
                        indefinite = true,
                        declaredRemaining = -1L,
                        bodyStart = itemStart.toLong(),
                        tag = pendingTag,
                        containerParsedDepth = containerDepth,
                        parserFrameDepth = activeTreeDepth,
                        maxPreallocBytes = maxPrealloc,
                        keepAllDuplicates = keepAllDups,
                        tagCount = curTagCount,
                        knownRemainingBytes = (limit - p).toLong(),
                    )
                enclosingTags += curTagCount
                pendingTag = null
                curTagCount = 0
                top = pushed
                continue
            }

            val arg: Long
            val hdrLen: Int
            if (info <= 23) {
                arg = info.toLong()
                hdrLen = 1
            } else if (info == 24) {
                if (p >= limit) return abortFastByteArrayDecode()
                arg = (buf[heapBase + p++].toInt() and 0xff).toLong()
                hdrLen = 2
            } else if (info == 25) {
                if (p + 2 > limit) return abortFastByteArrayDecode()
                val i0 = heapBase + p
                arg = (((buf[i0].toInt() and 0xff) shl 8) or (buf[i0 + 1].toInt() and 0xff)).toLong()
                p += 2
                hdrLen = 3
            } else if (info == 26) {
                if (p + 4 > limit) return abortFastByteArrayDecode()
                val i0 = heapBase + p
                arg =
                    ((buf[i0].toInt() and 0xff).toLong() shl 24) or
                    ((buf[i0 + 1].toInt() and 0xff).toLong() shl 16) or
                    ((buf[i0 + 2].toInt() and 0xff).toLong() shl 8) or
                    (buf[i0 + 3].toInt() and 0xff).toLong()
                p += 4
                hdrLen = 5
            } else if (info == 27) {
                if (p + 8 > limit) return abortFastByteArrayDecode()
                val i0 = heapBase + p
                arg =
                    ((buf[i0].toLong() and 0xffL) shl 56) or
                    ((buf[i0 + 1].toLong() and 0xffL) shl 48) or
                    ((buf[i0 + 2].toLong() and 0xffL) shl 40) or
                    ((buf[i0 + 3].toLong() and 0xffL) shl 32) or
                    ((buf[i0 + 4].toLong() and 0xffL) shl 24) or
                    ((buf[i0 + 5].toLong() and 0xffL) shl 16) or
                    ((buf[i0 + 6].toLong() and 0xffL) shl 8) or
                    (buf[i0 + 7].toLong() and 0xffL)
                p += 8
                hdrLen = 9
            } else {
                return abortFastByteArrayDecode()
            }

            if (major == 6) {
                val nextTagCount = curTagCount + 1
                if (baseDepth.toLong() + activeTreeDepth.toLong() + enclosingTags.toLong() + nextTagCount.toLong() > maxDepth) {
                    return abortFastByteArrayDecode()
                }
                pendingTag = CborTag.trusted(arg.toULong(), pendingTag, hdrLen)
                curTagCount = nextTagCount
                continue
            }

            val completed: CborDataItem
            if (major == 4 || major == 5) {
                if (arg < 0L || arg > maxColLen) return abortFastByteArrayDecode()
                val containerDepth = baseDepth + activeTreeDepth + enclosingTags
                if (containerDepth.toLong() + curTagCount.toLong() + 1L > maxDepth) {
                    return abortFastByteArrayDecode()
                }
                if (arg > 0L) {
                    val pushed =
                        pushPooledTreeFrame(
                            major = major,
                            indefinite = false,
                            declaredRemaining = arg,
                            bodyStart = itemStart.toLong(),
                            tag = pendingTag,
                            containerParsedDepth = containerDepth,
                            parserFrameDepth = activeTreeDepth,
                            maxPreallocBytes = maxPrealloc,
                            keepAllDuplicates = keepAllDups,
                            tagCount = curTagCount,
                            knownRemainingBytes = (limit - p).toLong(),
                        )
                    enclosingTags += curTagCount
                    pendingTag = null
                    curTagCount = 0
                    top = pushed
                    continue
                }
                completed =
                    if (major == 4) {
                        CborArray.trustedArray(
                            items = EMPTY_DATA_ITEM_ARRAY,
                            tag = pendingTag,
                            cbor = buf,
                            chunked = false,
                            skipRegisterCachedSubtree = true,
                            wireOffset = heapBase + itemStart,
                            wireLength = hdrLen,
                        )
                    } else {
                        CborMap.trustedFlat(
                            kvs = EMPTY_DATA_ITEM_ARRAY,
                            tag = pendingTag,
                            cbor = buf,
                            chunked = false,
                            unmodifiable = unmodifiableMaps,
                            skipRegisterCachedSubtree = true,
                            wireOffset = heapBase + itemStart,
                            wireLength = hdrLen,
                        )
                    }
                pendingTag = null
                curTagCount = 0
            } else {
                completed =
                    when (major) {
                        0 -> CborInteger.trusted(arg.toULong(), CborMajorType.POSITIVE_INTEGER, pendingTag, hdrLen)
                        1 -> CborInteger.trusted(arg.toULong(), CborMajorType.NEGATIVE_INTEGER, pendingTag, hdrLen)
                        2 -> {
                            if (arg < 0L || arg > maxStrBytes || arg > (limit - p).toLong()) {
                                return abortFastByteArrayDecode()
                            }
                            if (curTopBefore != null && curTopBefore.major == 2) {
                                val nextTotal = curTopBefore.totalChunkBytes + arg
                                if (nextTotal > maxStrBytes) return abortFastByteArrayDecode()
                                curTopBefore.totalChunkBytes = nextTotal
                            }
                            p += arg.toInt()
                            CborByteString.trustedSlice(pendingTag, buf, heapBase + itemStart, p - itemStart).also {
                                it.parsedDepth = baseDepth + activeTreeDepth + enclosingTags
                            }
                        }
                        3 -> {
                            if (arg < 0L || arg > maxStrBytes || arg > (limit - p).toLong()) {
                                return abortFastByteArrayDecode()
                            }
                            if (curTopBefore != null && curTopBefore.major == 3) {
                                val nextTotal = curTopBefore.totalChunkBytes + arg
                                if (nextTotal > maxStrBytes) return abortFastByteArrayDecode()
                                curTopBefore.totalChunkBytes = nextTotal
                            }
                            val strLen = arg.toInt()
                            if (strLen > 0 && !validateUtf8FastByteArray(buf, heapBase + p, heapBase + p + strLen)) {
                                return abortFastByteArrayDecode()
                            }
                            p += strLen
                            CborTextString.trustedSlice(pendingTag, buf, heapBase + itemStart, p - itemStart)
                        }
                        else -> {
                            when (info) {
                                in 0..23 -> CborSimpleValue.trusted(info.toByte(), CborOtherType.SIMPLE_VALUE, pendingTag, 1)
                                24 -> {
                                    if (arg < 32L) return abortFastByteArrayDecode()
                                    CborSimpleValue.trusted(arg.toByte(), CborOtherType.SIMPLE_VALUE_NEXT_BYTE, pendingTag, 2)
                                }
                                25 -> CborFloat.trusted(halfBitsToDouble(arg.toInt()), CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, pendingTag, 3)
                                26 -> CborFloat.trusted(singleBitsToDoublePreservingNaN(arg.toInt()), CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT, pendingTag, 5)
                                else -> CborFloat.trusted(Double.fromBits(arg), CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, pendingTag, 9)
                            }
                        }
                    }
                pendingTag = null
                curTagCount = 0
            }

            var curItem = completed
            while (true) {
                val parent = top
                if (parent == null) {
                    val endPos = p.toLong()
                    windowPos = endPos
                    documentStartOffset = windowBaseOffset + endPos
                    return curItem
                }
                if (!attachChildFast(parent, curItem, dupPolicy, maxColLen, maxChunks)) {
                    return abortFastByteArrayDecode()
                }
                if (!parent.indefinite && parent.remaining == 0L) {
                    activeTreeDepth--
                    enclosingTags -= parent.tagCount
                    val pOff = parent.bodyStart.toInt()
                    curItem = finishPooledTreeFrame(parent, buf, heapBase + pOff, p - pOff, unmodifiableMaps)
                    top = if (activeTreeDepth > 0) treeFramePool[activeTreeDepth - 1] else null
                    continue
                }
                break
            }
        }
    }

    private fun tryReadCompleteRootItemFromPipeWindow(): CborDataItem? {
        val savedWindowPos = windowPos
        val heapArr = extractHeapArray(window)
        val heapBase = extractHeapBaseOffset(window, heapArr)
        if (
            heapArr != null &&
            !config.requirePreferredSerialization &&
            !config.requireCanonicalNaN &&
            windowLen <= Int.MAX_VALUE.toLong()
        ) {
            val fast =
                decodeTreeFastFromByteArray(
                    buf = heapArr,
                    heapBase = heapBase,
                    startWinPos = windowPos.toInt(),
                    endWinPos = windowLen.toInt(),
                    unmodifiableMaps = false,
                )
            if (fast != null) {
                consumeWindowRetainingOrDetaching(windowPos)
                currentToken = null
                currentItemWindowStart = -1L
                return fast
            }
            // Fall back to WireSlabPager (do not run slow duplicate direct loop)
            windowPos = savedWindowPos
            return null
        }

        val savedBaseDepth = activeTreeBuildBaseDepth
        val savedTreeStart = activeTreeStartStreamOffset
        val savedSuppressMapKey = suppressMapKeyStateForTreeBuild
        val keepAllDuplicates = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL

        activeTreeBuildBaseDepth = 0
        activeTreeStartStreamOffset = streamOffset
        suppressMapKeyStateForTreeBuild = true
        activeTreeDepth = 0
        mutableChildrenCount = 0
        cachedText = null
        cachedBytes = null
        cachedMaterializedString = null

        var pendingTag: CborTag? = null
        try {
            while (true) {
                val topBefore = if (activeTreeDepth > 0) treeFramePool[activeTreeDepth - 1]!! else null
                val atMapKeyStart =
                    topBefore != null && topBefore.major == 5 && !topBefore.hasPendingKey && pendingTag == null
                if (pendingTagDepth == 0) {
                    activeTagCount = 0
                    activeInnermostTag = 0uL
                }
                val tok = tryNextTokenFast(allowRefill = false)
                if (tok == null) {
                    rollbackDirectPipeWindowAttempt(savedWindowPos)
                    return null
                }

                if (atMapKeyStart && tok != CborTokenType.END_MAP) {
                    topBefore.keyStartStreamOffset = currentOffset
                    topBefore.keyFirstByte = currentHeaderBytes[0].toInt() and 0xff
                }

                if (tok == CborTokenType.TAG) {
                    pendingTag = CborTag.trusted(rawArgument, pendingTag, currentHeaderLen)
                    continue
                }

                if (tok.isStructureEnd) {
                    if (activeTreeDepth <= 0) {
                        throw CborException(
                            message = "Unexpected structure-end token $tok at offset $currentOffset in ${containerPath()}",
                            offset = currentOffset,
                            containerPath = containerPath(),
                        )
                    }
                    val finished = treeFramePool[--activeTreeDepth]!!
                    val bodyStart = finished.bodyStart
                    val bodyLen = windowPos - bodyStart
                    val completed: CborDataItem =
                        if (heapArr != null) {
                            finishPooledTreeFrame(
                                finished,
                                heapArr,
                                heapBase + bodyStart.toInt(),
                                bodyLen.toInt(),
                                unmodifiableMaps = false,
                            )
                        } else if (bodyStart <= Int.MAX_VALUE.toLong() && bodyLen <= Int.MAX_VALUE.toLong()) {
                            finishPooledTreeFrame(finished, window, bodyStart.toInt(), bodyLen.toInt(), unmodifiableMaps = false)
                        } else {
                            finishPooledTreeFrame(finished, window.asSlice(bodyStart, bodyLen), 0, -1, unmodifiableMaps = false)
                        }
                    if (activeTreeDepth == 0) {
                        consumeWindowRetainingOrDetaching(windowPos)
                        currentToken = null
                        currentItemWindowStart = -1L
                        return completed
                    }
                    attachChildToTreeFrame(treeFramePool[activeTreeDepth - 1]!!, completed)
                    continue
                }

                val itemTag = pendingTag
                pendingTag = null
                val bodyStart = windowPos - currentHeaderLen

                if (tok.isStructureStart) {
                    val openIdx = depth - 1
                    val containerParsedDepth = initialDepth + openIdx + (enclosingTagDepth - stackTagCount[openIdx])
                    pushPooledTreeFrame(
                        major = stackMajor[openIdx].toInt(),
                        indefinite = stackIndefinite[openIdx],
                        declaredRemaining = stackRemaining[openIdx],
                        bodyStart = bodyStart,
                        tag = itemTag,
                        containerParsedDepth = containerParsedDepth,
                        parserFrameDepth = openIdx,
                        maxPreallocBytes = config.streamConstraints.maxPreallocationBytes,
                        keepAllDuplicates = keepAllDuplicates,
                        knownRemainingBytes = windowLen - windowPos,
                    )
                    continue
                }

                val completed: CborDataItem =
                    if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
                        if (!trySkipDefiniteStringInWindow()) {
                            rollbackDirectPipeWindowAttempt(savedWindowPos)
                            return null
                        }
                        val bodyLen = windowPos - bodyStart
                        val wire: Any
                        val wireOff: Int
                        val wireLen: Int
                        if (heapArr != null) {
                            wire = heapArr
                            wireOff = heapBase + bodyStart.toInt()
                            wireLen = bodyLen.toInt()
                        } else if (bodyStart <= Int.MAX_VALUE.toLong() && bodyLen <= Int.MAX_VALUE.toLong()) {
                            wire = window
                            wireOff = bodyStart.toInt()
                            wireLen = bodyLen.toInt()
                        } else {
                            wire = window.asSlice(bodyStart, bodyLen)
                            wireOff = 0
                            wireLen = -1
                        }
                        if (tok == CborTokenType.BYTE_STRING) {
                            CborByteString.trustedSlice(itemTag, wire, wireOff, wireLen).also {
                                it.parsedDepth = initialDepth + depth + enclosingTagDepth
                            }
                        } else {
                            CborTextString.trustedSlice(itemTag, wire, wireOff, wireLen)
                        }
                    } else {
                        buildScalarItemFromCurrentLen(tok, itemTag, currentHeaderLen)
                    }

                if (activeTreeDepth == 0) {
                    consumeWindowRetainingOrDetaching(windowPos)
                    currentToken = null
                    currentItemWindowStart = -1L
                    return completed
                }
                attachChildToTreeFrame(treeFramePool[activeTreeDepth - 1]!!, completed)
            }
        } catch (e: CborException) {
            clearTreeBuildStacks()
            recoverFromTreeBuildFailure(0)
            throw e
        } finally {
            activeTreeBuildBaseDepth = savedBaseDepth
            activeTreeStartStreamOffset = savedTreeStart
            suppressMapKeyStateForTreeBuild = savedSuppressMapKey
        }
    }

    private fun rollbackDirectPipeWindowAttempt(savedWindowPos: Long) {
        clearTreeBuildStacks()
        while (depth > 0) {
            val idx = --depth
            stackMajor[idx] = 0
            stackIndefinite[idx] = false
            stackDeclaredLen[idx] = 0L
            stackRemaining[idx] = 0L
            stackIndex[idx] = 0L
            stackInValue[idx] = false
            stackStartOffset[idx] = 0L
            stackTagCount[idx] = 0
            stackSemanticMark[idx] = 0
            stackCanonicalMark[idx] = 0
            frameSlots[idx]?.resetForArray()
        }
        enclosingTagDepth = 0
        pendingTagDepth = 0
        activeTagCount = 0
        activeInnermostTag = 0uL
        maxMapFrameDepth = 0
        remainingPayloadBytes = 0L
        payloadBytesReadSoFar = 0L
        pendingStringCompletion = false
        pendingStringIsText = false
        pendingStringSuppressValidation = false
        utf8Needed = 0
        utf8CheckSecond = false
        currentToken = null
        currentTokenCompletedItem = false
        currentItemWindowStart = -1L
        windowPos = savedWindowPos
    }

    private fun consumeWindowRetainingOrDetaching(endInWin: Long) {
        val pipe = pipeOrNull!!
        val target = endInWin.coerceIn(windowPos, windowLen)
        if (windowReadEpoch != pipe.readEpoch) {
            syncWindowWithPipe()
            return
        }
        val toConsume = target - windowCommittedPos
        if (toConsume > 0L) {
            val detached = pipe.consumeUnreadRetainingOrDetaching(toConsume, windowMeta)
            windowReadEpoch = windowMeta[0]
            if (detached) {
                window = EMPTY_SEGMENT
                windowPos = 0L
                windowLen = 0L
                windowCommittedPos = 0L
                windowBaseOffset = windowMeta[1]
                return
            }
        }
        windowPos = target
        windowCommittedPos = target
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
        val pipe = pipeOrNull ?: return windowPos < windowLen
        syncWindowWithPipe()
        if (windowPos < windowLen) return true
        releaseCurrentWindow()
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
                appendFrameSegment(sb, i)
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
            }
        } else {
            val head = MAX_CONTAINER_PATH_DEPTH / 2
            val tail = MAX_CONTAINER_PATH_DEPTH - head
            for (i in 0 until head) {
                appendFrameSegment(sb, i)
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
            }
            if (sb.length < MAX_CONTAINER_PATH_CHARS) sb.append("...")
            for (i in count - tail until count) {
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
                appendFrameSegment(sb, i)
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
        frameIndex: Int,
    ) {
        when (stackMajor[frameIndex].toInt()) {
            2, 3 -> sb.append("[chunk ").append(stackIndex[frameIndex]).append(']')
            4 -> sb.append('[').append(stackIndex[frameIndex]).append(']')
            else -> {
                if (stackInValue[frameIndex]) {
                    if (suppressMapKeyStateForTreeBuild && frameIndex >= activeTreeBuildBaseDepth) {
                        val key = findActiveTreePendingKey(frameIndex)
                        if (key != null) {
                            val ident = (key as? CborTextString)?.takeIf { it.tag == null }?.let(::simpleIdentifierOrNull)
                            if (ident != null) {
                                sb.append('.').append(ident)
                            } else {
                                sb.append('[').append(previewCborItem(key, maxChars = 32)).append(']')
                            }
                            return
                        }
                    }
                    val frame = frameSlots[frameIndex]
                    if (frame != null) {
                        frame.appendMapValuePathSegment(sb, window)
                    } else {
                        sb.append("[key@0(0B)]")
                    }
                } else {
                    sb.append("[key ").append(stackIndex[frameIndex]).append(']')
                }
            }
        }
    }

    private fun findActiveTreePendingKey(parserFrameDepth: Int): CborDataItem? {
        for (i in activeTreeDepth - 1 downTo 0) {
            val tf = treeFramePool[i]!!
            if (tf.parserFrameDepth == parserFrameDepth) {
                return if (tf.hasPendingKey) tf.pendingKey else null
            }
        }
        return null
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
        val frame = frameSlots[frameIdx] ?: return null
        if (!frame.matchesContext(ctx)) return null
        return resolveFrameCurrentNameInternal(frame, frameIdx)
    }

    private fun resolveFrameCurrentNameByIndex(frameIdx: Int): String? {
        if (frameIdx !in 0 until depth) return null
        if (stackMajor[frameIdx].toInt() != 5) return null
        val frame = frameSlots[frameIdx] ?: return null
        return resolveFrameCurrentNameInternal(frame, frameIdx)
    }

    private fun resolveFrameCurrentNameInternal(
        frame: ParserFrame,
        frameIdx: Int,
    ): String? {
        frame.cachedCurrentName?.let { return it }
        if (frame.hasFieldId) {
            val s = frame.fieldIdValue.toString()
            frame.cachedCurrentName = s
            return s
        }
        if (!stackInValue[frameIdx] &&
            frameIdx == depth - 1 &&
            activeTagCount == 0 &&
            currentToken == CborTokenType.TEXT_STRING
        ) {
            cachedText?.let {
                frame.cachedCurrentName = it
                return it
            }
            if (pendingStringCompletion) {
                val peeked = peekActiveDefiniteTextKeyOrNull(frame) ?: return null
                frame.cachedCurrentName = peeked
                return peeked
            }
        }
        if (frame.keyActive) {
            return null
        }

        val resolved = frame.resolveCompletedKeyNameOrNull(window) ?: return null
        frame.cachedCurrentName = resolved
        return resolved
    }

    private fun peekActiveDefiniteTextKeyOrNull(frame: ParserFrame): String? {
        if (!pendingStringCompletion) return null
        val prefixLong = payloadBytesReadSoFar
        val remLong = remainingPayloadBytes
        if (prefixLong < 0L || remLong < 0L || prefixLong > MAX_ARRAY_SIZE.toLong() - remLong) return null
        val total = (prefixLong + remLong).toInt()
        if (total == 0) return ""
        val prefixLen = prefixLong.toInt()
        val remInt = remLong.toInt()
        val bytes = ByteArray(total)
        if (remInt > 0) {
            if (windowLen - windowPos >= remLong) {
                MemorySegment.copy(window, ValueLayout.JAVA_BYTE, windowPos, bytes, prefixLen, remInt)
            } else {
                val pipe = pipeOrNull ?: return null
                if (windowPos == windowCommittedPos && windowReadEpoch != pipe.readEpoch) {
                    syncWindowWithPipe()
                }
                val ringOffset = windowPos - windowCommittedPos
                if (ringOffset < 0L || !pipe.tryPeekBytes(windowReadEpoch, ringOffset, bytes, prefixLen, remInt)) {
                    return null
                }
            }
        }
        if (prefixLen > 0 && !frame.copyActiveTextKeyPrefixInto(window, bytes, prefixLen)) {
            return null
        }
        return try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            val savedNeeded = utf8Needed
            val savedLeadByte = utf8LeadByte
            val savedLeadOffset = utf8LeadOffset
            val savedCheckSecond = utf8CheckSecond
            val unreadStreamStart = windowBaseOffset + windowPos
            try {
                validateUtf8Chunk(
                    seg = MemorySegment.ofArray(bytes),
                    start = prefixLong,
                    end = total.toLong(),
                    isFinalChunk = true,
                    baseStreamOffset = unreadStreamStart - prefixLong,
                )
            } finally {
                utf8Needed = savedNeeded
                utf8LeadByte = savedLeadByte
                utf8LeadOffset = savedLeadOffset
                utf8CheckSecond = savedCheckSecond
            }
            error("Unreachable after invalid UTF-8 validation")
        }
    }

    /**
     * Skips up to [maxBytes] raw bytes from this parser's underlying slice or [CborBytePipe].
     *
     * Clears any pending partial-token payload state and suspends across pipe refills until [maxBytes] bytes have
     * been skipped or clean EOF is reached.
     *
     * @param maxBytes Maximum number of raw bytes to skip.
     * @return Exact number of bytes skipped (`0L` if closed or [maxBytes] is `0L`).
     * @throws IllegalArgumentException If [maxBytes] is negative.
     */
    public suspend fun skipBytes(maxBytes: Long): Long {
        require(maxBytes >= 0L) { "maxBytes must be non-negative, got $maxBytes" }
        if (closed || maxBytes == 0L) return 0L
        syncWindowWithPipe()
        clearPendingTokenStateForRecovery()
        val skipped = skipRemainingStreamBytes(maxBytes)
        if (depth == 0 && pendingTagDepth == 0 && !pendingStringCompletion) {
            documentStartOffset = windowBaseOffset + windowPos
        }
        return skipped
    }

    /**
     * Blocking convenience wrapper around [skipBytes] for synchronous Java and Kotlin callers.
     *
     * @param maxBytes Maximum number of raw bytes to skip.
     * @return Exact number of bytes skipped (`0L` if closed or [maxBytes] is `0L`).
     * @throws IllegalArgumentException If [maxBytes] is negative.
     */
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
        val totalSkipped =
            if (rem == 0L || isInMemorySlice) {
                skipped
            } else {
                skipped + runBlocking { skipRemainingStreamBytes(rem) }
            }
        if (depth == 0 && pendingTagDepth == 0 && !pendingStringCompletion) {
            documentStartOffset = windowBaseOffset + windowPos
        }
        return totalSkipped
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
     * Resets parser framing, pending tags, payload cursors, and token state back to root, reopening this parser if closed.
     *
     * For in-memory slice parsers, rewinds to offset `0` of the bound slice. For pipe-backed parsers, commits any
     * already-consumed window bytes to the backing [CborBytePipe] before resynchronizing with the pipe cursor.
     */
    public fun reset() {
        val pipe = pipeOrNull
        if (pipe != null) {
            if (!closed) {
                releaseCurrentWindow()
            }
            closed = false
            window = EMPTY_SEGMENT
            windowHeapArray = null
            windowHeapBaseOffset = 0
            windowPos = 0L
            windowLen = 0L
            windowCommittedPos = 0L
            windowReadEpoch = pipe.readEpoch
            windowBaseOffset = pipe.totalBytesRead
        } else {
            closed = false
            val seg = initialSliceSegment
            window = seg
            windowHeapArray = extractHeapArray(seg)
            windowHeapBaseOffset = extractHeapBaseOffset(seg, windowHeapArray)
            windowPos = 0L
            windowLen = seg.byteSize()
            windowCommittedPos = 0L
            windowBaseOffset = initialSliceBaseOffset
        }
        resetFrameAndTokenState(startOffset = windowBaseOffset)
    }

    /**
     * Rebinds an in-memory [CborParser] to a slice of [bytes] with [config] without allocating a new parser or frame pool.
     *
     * Binds [length] bytes starting at [offset] and reopens this parser if previously closed.
     *
     * @param bytes New backing byte array.
     * @param offset Inclusive starting index within [bytes].
     * @param length Number of bytes exposed to this parser.
     * @param config Replacement [CborDecoderConfig] (defaults to the current [config]).
     * @throws IllegalStateException If this parser is backed by a [CborBytePipe].
     * @throws IllegalArgumentException If [offset] and [length] are out of bounds for [bytes].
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
            if (stackMajor.size > MAX_RETAINED_FRAME_POOL_DEPTH) {
                trimFrameStacks()
            }
            if (treeFramePool.size > MAX_RETAINED_FRAME_POOL_DEPTH) {
                treeFramePool = arrayOfNulls(16)
            }
            if (mutableChildrenStack.size > 1024) {
                mutableChildrenStack = arrayOfNulls(16)
            }
        }
    }

    /**
     * Rebinds an in-memory [CborParser] to the remaining bytes of [buffer] with [config] without allocating a new parser or frame pool.
     *
     * Snapshots [buffer]'s remaining slice (`position` to `limit`), immediately advances `buffer.position` to
     * `buffer.limit`, and reopens this parser if previously closed.
     *
     * @param buffer New source buffer whose remaining bytes will be parsed.
     * @param config Replacement [CborDecoderConfig] (defaults to the current [config]).
     * @throws IllegalStateException If this parser is backed by a [CborBytePipe].
     * @throws CborException If [buffer] has invalid cursor bounds.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun reset(
        buffer: LongByteBuffer,
        config: CborDecoderConfig = this.config,
    ) {
        check(pipeOrNull == null) { "Cannot rebind a pipe-backed CborParser to a LongByteBuffer" }
        val slice = buffer.checkedSlice()
        val rem = slice.byteSize()
        val seg = if (rem == 0L) EMPTY_SEGMENT else slice
        buffer.position(buffer.limit())
        rebindForSegmentSlice(seg, baseOffset = 0L, newInitialDepth = 0, newConfig = config)
        if (rem == 0L) {
            cachedPreviewParser?.releaseSliceReferences()
            if (stackMajor.size > MAX_RETAINED_FRAME_POOL_DEPTH) {
                trimFrameStacks()
            }
            if (treeFramePool.size > MAX_RETAINED_FRAME_POOL_DEPTH) {
                treeFramePool = arrayOfNulls(16)
            }
            if (mutableChildrenStack.size > 1024) {
                mutableChildrenStack = arrayOfNulls(16)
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
            val frame = frameSlots[i] ?: continue
            frame.keyActive = false
            if (frame.capturingKey) {
                frame.capturingKey = false
            }
            if (frame.capturingComplexSpool) {
                frame.capturingComplexSpool = false
            }
            if (frame.capturingOrderSpool) {
                frame.capturingOrderSpool = false
            }
            if (frame.capturingSemanticKey) {
                frame.capturingSemanticKey = false
            }
            if (frame.capturingCanonicalKey) {
                frame.capturingCanonicalKey = false
            }
        }
        activeKeyCaptures = 0
        activeFrameKeyCaptures = 0
        activeComplexSpoolCaptures = 0
        activeOrderSpoolCaptures = 0
        activeKeyCanonicalizers = 0
        parserKeyCanonicalizer.reset()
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
            innermostPendingTag = 0uL
            onItemCompleted(suppressValidationError = true)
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
        val dirtyLimit = minOf(maxMapFrameDepth, frameSlots.size)
        for (i in 0 until dirtyLimit) {
            val frame = frameSlots[i] ?: continue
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
        documentStartOffset = startOffset
        lastObservedClearedBytes = pipeOrNull?.clearedBytesTotal ?: 0L
        lastObservedClearEpoch = pipeOrNull?.clearEpoch ?: 0L
        rootContext.resetRoot(startOffset)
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
        activeOrderSpoolCaptures = 0
        activeFullMapFrames = 0
        resetSharedComplexKeyPool()
        resetSharedOrderKeySpool()
        resetSharedCanonicalKeySpool()
        activeKeyCanonicalizers = 0
        parserKeyCanonicalizer.reset()
        activeSemanticHashers = 0
        parserSemanticHasher.reset()
        activeStringKeyFrame = null
        activeTreePager = null
        pipeSlabPager?.reset()
        activeTreeBuildBaseDepth = -1
        unvalidatedSubtreeBaseDepth = -1
        activeTreeStartStreamOffset = -1L
        suppressMapKeyStateForTreeBuild = false
        permissiveMapKeyBaseDepth = -1
        clearTreeBuildStacks()
        currentTokenCompletedItem = false
    }

    /**
     * Closes this parser, releases any pinned input window, and optionally closes the backing [CborBytePipe].
     *
     * Subsequent calls to [nextToken] or [nextTokenBlocking] return `null` until [reset] is invoked.
     */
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
            windowHeapArray = null
            windowHeapBaseOffset = 0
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
            activeOrderSpoolCaptures = 0
            activeFullMapFrames = 0
            sharedComplexKeyPool = null
            sharedOrderKeySpool = null
            sharedCanonicalKeySpool = null
            activeKeyCanonicalizers = 0
            parserKeyCanonicalizer.reset()
            activeSemanticHashers = 0
            parserSemanticHasher.reset()
            activeStringKeyFrame = null
            activeTreePager = null
            pipeSlabPager?.reset()
            activeTreeBuildBaseDepth = -1
            unvalidatedSubtreeBaseDepth = -1
            activeTreeStartStreamOffset = -1L
            suppressMapKeyStateForTreeBuild = false
            permissiveMapKeyBaseDepth = -1
            clearTreeBuildStacks()
            depth = 0
            enclosingTagDepth = 0
            if (closePipeOnClose) {
                pipeOrNull?.close()
            }
        }
    }

    /**
     * Blocking convenience wrapper around [nextToken] for synchronous Java and Kotlin callers.
     *
     * @return The next [CborTokenType], or `null` at clean EOF or when closed.
     * @throws CborException If malformed CBOR, invalid UTF-8, or a [CborDecoderConfig] constraint violation is encountered.
     */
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

    /**
     * Blocking convenience wrapper around [nextFieldName] for synchronous Java and Kotlin callers.
     *
     * Advances the parser by one token even when called outside map-key position before returning `null`.
     *
     * @return The decoded field name or integer key string, or `null` otherwise.
     * @throws CborException If malformed CBOR, invalid UTF-8, or a [CborDecoderConfig] constraint violation is encountered.
     */
    @Throws(CborException::class)
    public fun nextFieldNameBlocking(): String? {
        if (closed) return null
        if (depth == 0) {
            nextTokenBlocking()
            return null
        }
        val topIdx = depth - 1
        if (stackMajor[topIdx].toInt() != 5 || stackInValue[topIdx]) {
            nextTokenBlocking()
            return null
        }
        val top = frameAt(topIdx)
        val tok = nextTokenBlocking() ?: return null
        if (tok == CborTokenType.END_MAP) return null
        return when (tok) {
            CborTokenType.TEXT_STRING, CborTokenType.START_INDEFINITE_TEXT_STRING -> readTextBlocking()
            CborTokenType.UNSIGNED_INTEGER, CborTokenType.NEGATIVE_INTEGER -> {
                val formatted = if (top.hasFieldId) top.fieldIdValue.toString() else bigIntegerValue.toString()
                top.cachedCurrentName = formatted
                formatted
            }
            else -> null
        }
    }

    /**
     * Blocking convenience wrapper around [readPayloadBytes] for synchronous Java and Kotlin callers.
     *
     * @param dst Destination byte array.
     * @param offset Inclusive starting index within [dst].
     * @param maxLength Maximum number of payload bytes to read.
     * @return Number of bytes read, `0` when [maxLength] is `0`, or `-1` when the string payload is exhausted.
     * @throws IllegalArgumentException If [offset] and [maxLength] are out of bounds for [dst].
     * @throws IllegalStateException If [currentToken] is neither [CborTokenType.BYTE_STRING] nor [CborTokenType.TEXT_STRING].
     * @throws CborException If input is truncated or a text string contains invalid UTF-8.
     */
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
            if (activeKeyCanonicalizers > 0) {
                notifyCanonicalStringPayload(window, startPos, avail.toLong())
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

    /**
     * Blocking convenience wrapper around [readBytes] for synchronous Java and Kotlin callers.
     *
     * When called on [CborTokenType.START_INDEFINITE_BYTE_STRING], consumes all chunks and advances [currentToken]
     * to [CborTokenType.END_INDEFINITE_BYTE_STRING].
     *
     * @return The complete byte string payload.
     * @throws IllegalStateException If [currentToken] is neither [CborTokenType.BYTE_STRING] nor [CborTokenType.START_INDEFINITE_BYTE_STRING].
     * @throws CborException If the payload exceeds JVM array limits, is truncated, or violates [config].
     */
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

    /**
     * Blocking convenience wrapper around [readText] for synchronous Java and Kotlin callers.
     *
     * When called on [CborTokenType.START_INDEFINITE_TEXT_STRING], consumes all chunks and advances [currentToken]
     * to [CborTokenType.END_INDEFINITE_TEXT_STRING].
     *
     * @return The complete decoded UTF-8 string.
     * @throws IllegalStateException If [currentToken] is neither [CborTokenType.TEXT_STRING] nor [CborTokenType.START_INDEFINITE_TEXT_STRING].
     * @throws CborException If the payload exceeds JVM array limits, is truncated, contains invalid UTF-8, or violates [config].
     */
    @Throws(CborException::class)
    public fun readTextBlocking(): String {
        cachedText?.let { return it }
        (cachedMaterializedString as? CborTextString)?.let { item ->
            checkArrayStringCapacity(currentLength, "Text string")
            val decoded = item.value
            if (depth > 0 && activeTagCount == 0) {
                val topIdx = depth - 1
                if (stackMajor[topIdx].toInt() == 5 && !stackInValue[topIdx]) {
                    frameAt(topIdx).cachedCurrentName = decoded
                }
            }
            cachedText = decoded
            return decoded
        }
        return when (currentToken) {
            CborTokenType.TEXT_STRING -> {
                readTextDefiniteInWindowOrNull()?.let { return it }
                val mapKeyFrame =
                    if (depth > 0 && activeTagCount == 0 && stackMajor[depth - 1].toInt() == 5 && !stackInValue[depth - 1]) {
                        frameAt(depth - 1)
                    } else {
                        null
                    }
                val total = checkArrayStringCapacity(remainingPayloadBytes, "Text string")
                val out = readDefinitePayloadIncrementalBlocking(total)
                completeDefiniteStringPayload()
                val decoded = out.decodeToString()
                if (mapKeyFrame != null) {
                    mapKeyFrame.cachedCurrentName = decoded
                }
                cachedText = decoded
                decoded
            }
            CborTokenType.START_INDEFINITE_TEXT_STRING -> {
                val savedTagCount = activeTagCount
                val savedInnermost = activeInnermostTag
                val mapKeyFrame =
                    if (depth > 1 && savedTagCount == 0 && stackMajor[depth - 2].toInt() == 5 && !stackInValue[depth - 2]) {
                        frameAt(depth - 2)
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
                    mapKeyFrame.cachedCurrentName = decoded
                }
                cachedText = decoded
                activeTagCount = savedTagCount
                activeInnermostTag = savedInnermost
                decoded
            }
            else -> error("readText requires TEXT_STRING or START_INDEFINITE_TEXT_STRING, got $currentToken")
        }
    }

    /**
     * Blocking convenience wrapper around [skipChildren] for synchronous Java and Kotlin callers.
     *
     * @throws CborException If any skipped item is truncated, malformed, or violates [config].
     */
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

    /**
     * Blocking convenience wrapper around [readDataItem] for synchronous Java and Kotlin callers.
     *
     * @return The next decoded [CborDataItem].
     * @throws CborException If EOF is reached or the input is malformed, truncated, or violates [config].
     */
    @Throws(CborException::class)
    public fun readDataItemBlocking(): CborDataItem =
        if (isInMemorySlice) {
            readNextItemSlice(initialTag = null, allowRootEof = false)!!
        } else {
            runBlocking { readDataItem() }
        }

    /**
     * Blocking convenience wrapper around [readDataItemOrNull] for synchronous Java and Kotlin callers.
     *
     * @return The next decoded [CborDataItem], or `null` at clean EOF or when closed.
     * @throws CborException If the input is malformed, truncated, or violates [config].
     */
    @Throws(CborException::class)
    public fun readDataItemOrNullBlocking(): CborDataItem? =
        if (isInMemorySlice) {
            readNextItemSlice(initialTag = null, allowRootEof = true)
        } else {
            runBlocking { readDataItemOrNull() }
        }

    /**
     * Blocking convenience wrapper around [readDataItemFull] for synchronous Java and Kotlin callers.
     *
     * Requires the parser to be at a root boundary (`nestingDepth == 0` with no pending tags or unfinished string payload).
     *
     * @return The single decoded root [CborDataItem].
     * @throws CborException If not at a root boundary, if EOF or parse errors occur, or if trailing bytes remain.
     */
    @Throws(CborException::class)
    public fun readDataItemFullBlocking(): CborDataItem =
        if (isInMemorySlice) {
            readRootFullSliceWithPendingTag(null)
        } else {
            runBlocking { readDataItemFull() }
        }

    /**
     * Blocking convenience wrapper around [readCurrentDataItem] for synchronous Java and Kotlin callers.
     *
     * @return The materialized [CborDataItem] for the current token or subtree.
     * @throws CborException If [currentToken] cannot start a data item or decoding fails under [config].
     */
    @Throws(CborException::class)
    public fun readCurrentDataItemBlocking(): CborDataItem =
        if (isInMemorySlice) {
            readCurrentDataItemSlice()
        } else {
            runBlocking { readCurrentDataItem() }
        }

    /**
     * Blocking convenience wrapper around [readCurrentDetachedDataItem] for synchronous Java and Kotlin callers.
     *
     * @return A detached [CborDataItem] subtree owning its own compact wire slice.
     * @throws CborException If [currentToken] cannot start a data item or decoding fails under [config].
     */
    @Throws(CborException::class)
    public fun readCurrentDetachedDataItemBlocking(): CborDataItem =
        if (isInMemorySlice) {
            readCurrentDetachedDataItemSlice(unmodifiableMaps = false)
        } else {
            runBlocking { readCurrentDataItemPipe(unmodifiableMaps = false, detach = true) }
        }

    /**
     * Kotlin-only blocking convenience wrapper around [readCurrentDetachedUnmodifiableDataItem].
     *
     * Hidden from Java callers via `@JvmSynthetic`.
     *
     * @return A detached [CborDataItem] subtree with unmodifiable map storage.
     * @throws CborException If [currentToken] cannot start a data item or decoding fails under [config].
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun readCurrentDetachedUnmodifiableDataItemBlocking(): CborDataItem =
        if (isInMemorySlice) {
            readCurrentDetachedDataItemSlice(unmodifiableMaps = true)
        } else {
            runBlocking { readCurrentDataItemPipe(unmodifiableMaps = true, detach = true) }
        }

    /**
     * Kotlin-only scope entry suspending duplicate map-key tracking and bignum tag payload checks at and below the active subtree depth.
     *
     * Hidden from Java callers via `@JvmSynthetic`. Always pair with [exitUnvalidatedSubtree] in a `finally` block.
     *
     * @param includeCurrentToken `true` when [currentToken] already represents the root token of the subtree.
     * @return Previous subtree base depth token to pass to [exitUnvalidatedSubtree].
     */
    @JvmSynthetic
    public fun enterUnvalidatedSubtree(includeCurrentToken: Boolean = false): Int {
        val saved = unvalidatedSubtreeBaseDepth
        val tok = currentToken
        val targetDepth =
            if (includeCurrentToken && tok?.isStructureStart == true) {
                val openIdx = depth - 1
                if (tok == CborTokenType.START_MAP) {
                    frameSlots[openIdx]?.disableDuplicateKeyTrackingForTreeBuild()
                }
                openIdx
            } else {
                depth
            }
        if (saved < 0 || targetDepth < saved) {
            unvalidatedSubtreeBaseDepth = targetDepth
        }
        return saved
    }

    /**
     * Kotlin-only scope exit restoring the subtree validation depth returned by [enterUnvalidatedSubtree].
     *
     * Hidden from Java callers via `@JvmSynthetic`.
     *
     * @param savedBaseDepth Previous subtree base depth returned by [enterUnvalidatedSubtree].
     */
    @JvmSynthetic
    public fun exitUnvalidatedSubtree(savedBaseDepth: Int) {
        unvalidatedSubtreeBaseDepth = savedBaseDepth
    }

    /**
     * Kotlin-only helper skipping the current item and all descendants while suspending duplicate map-key tracking and bignum tag checks inside the skipped subtree.
     *
     * Hidden from Java callers via `@JvmSynthetic`. Structural limits from [CborStreamConstraints] remain enforced.
     *
     * @throws CborException If any skipped item is truncated, malformed, or violates structural [CborStreamConstraints].
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun skipChildrenUnvalidatedBlocking() {
        val saved = enterUnvalidatedSubtree(includeCurrentToken = true)
        try {
            skipChildrenBlocking()
        } finally {
            exitUnvalidatedSubtree(saved)
        }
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

    private fun rebindForPreviewSlice(
        seg: MemorySegment,
        keyDepth: Int,
    ) {
        closed = false
        initialSliceSegment = seg
        initialSliceCapacity = seg.byteSize()
        initialDepth = keyDepth
        documentStartOffset = 0L
        window = seg
        windowHeapArray = extractHeapArray(seg)
        windowHeapBaseOffset = extractHeapBaseOffset(seg, windowHeapArray)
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
            syncCachedConfigFields(newConfig)
            cachedPreviewConfig = null
            cachedPreviewParser = null
        }
        val cap = seg.byteSize()
        closed = false
        initialSliceSegment = seg
        initialSliceBaseOffset = baseOffset
        initialSliceCapacity = cap
        initialDepth = newInitialDepth
        documentStartOffset = baseOffset
        window = seg
        windowHeapArray = extractHeapArray(seg)
        windowHeapBaseOffset = extractHeapBaseOffset(seg, windowHeapArray)
        windowPos = 0L
        windowLen = cap
        windowCommittedPos = 0L
        windowBaseOffset = baseOffset
        resetFrameAndTokenState(startOffset = baseOffset)
    }

    @JvmSynthetic
    internal fun releaseSliceReferences() {
        window = EMPTY_SEGMENT
        windowHeapArray = null
        windowHeapBaseOffset = 0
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
        resetFrameAndTokenState(startOffset = 0L)
        if (stackMajor.size > MAX_RETAINED_FRAME_POOL_DEPTH) {
            trimFrameStacks()
        }
        clearTreeBuildStacks()
        if (treeFramePool.size > MAX_RETAINED_FRAME_POOL_DEPTH) {
            treeFramePool = arrayOfNulls(16)
        }
        if (mutableChildrenStack.size > 1024) {
            mutableChildrenStack = arrayOfNulls(16)
        }
    }

    private class ParserFrame(
        val owner: CborParser,
        val frameIndex: Int,
    ) {
        private var lazyContext: CborReadContext? = null

        val context: CborReadContext
            get() =
                lazyContext ?: CborReadContext.create(
                    owner = owner,
                    parent = if (frameIndex == 0) owner.rootContext else owner.frameAt(frameIndex - 1).context,
                    nestingDepth = frameIndex + 1,
                ).also { lazyContext = it }

        fun matchesContext(ctx: CborReadContext): Boolean = lazyContext === ctx

        inline var major: Int
            get() = owner.stackMajor[frameIndex].toInt()
            set(value) {
                owner.stackMajor[frameIndex] = value.toByte()
            }

        inline var startOffset: Long
            get() = owner.stackStartOffset[frameIndex]
            set(value) {
                owner.stackStartOffset[frameIndex] = value
            }

        inline var indefinite: Boolean
            get() = owner.stackIndefinite[frameIndex]
            set(value) {
                owner.stackIndefinite[frameIndex] = value
            }

        inline var remaining: Long
            get() = owner.stackRemaining[frameIndex]
            set(value) {
                owner.stackRemaining[frameIndex] = value
            }

        inline var index: Long
            get() = owner.stackIndex[frameIndex]
            set(value) {
                owner.stackIndex[frameIndex] = value
            }

        inline var inValue: Boolean
            get() = owner.stackInValue[frameIndex]
            set(value) {
                owner.stackInValue[frameIndex] = value
            }

        var cachedCurrentName: String? = null
        var hasFieldId: Boolean = false
        var fieldIdValue: Long = 0L
        var bignumTag: ULong = 0uL
        var indefStringTotalBytes: Long = 0L
        var bignumTotalLen: Long = 0L
        var bignumSawFirstByte: Boolean = false
        var bignumLeadingZero: Boolean = false
        var countedInFullMapFrames: Boolean = false
        var registeredLazyWindow: Boolean = false

        var scalarStates: ByteArray? = null
        var strStates: ByteArray? = null
        var boundedKeys: BoundedKeyTable? = null

        private var mapState: MapFrameState? = null

        fun mapStateOrNull(): MapFrameState? = mapState

        private fun requireMapState(): MapFrameState =
            mapState ?: MapFrameState(this, owner).also { mapState = it }

        val mapKeyTracking: MapKeyTracking
            get() = mapState?.mapKeyTracking ?: MapKeyTracking.NONE

        val hasPrevOrderKey: Boolean
            get() = mapState?.hasPrevKey == true

        val hasActiveLazyWindowKey: Boolean
            get() = mapState?.hasActiveLazyWindowKey == true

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

        var capturingOrderSpool: Boolean
            get() = mapState?.capturingOrderSpool == true
            set(value) {
                if (value) {
                    requireMapState().capturingOrderSpool = true
                } else {
                    mapState?.capturingOrderSpool = false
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

        var capturingCanonicalKey: Boolean
            get() = mapState?.capturingCanonicalKey == true
            set(value) {
                if (value) {
                    requireMapState().capturingCanonicalKey = true
                } else {
                    mapState?.capturingCanonicalKey = false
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

        fun resetForArray() {
            this.cachedCurrentName = null
            this.hasFieldId = false
            this.fieldIdValue = 0L
            this.bignumTag = 0uL
            this.indefStringTotalBytes = 0L
            this.bignumTotalLen = 0L
            this.bignumSawFirstByte = false
            this.bignumLeadingZero = false
            this.countedInFullMapFrames = false
            mapState?.resetUnused()
        }

        val isPendingSingleTagKey: Boolean
            get() = mapState?.isPendingSingleTagKey == true

        fun resetNonArray(
            major: Int,
            bignumTag: ULong,
            mapKeyTracking: MapKeyTracking,
            maxTrackedMapKeys: Int,
            declaredMapEntries: Long = -1L,
            maxPreallocBytes: Int = CborStreamConstraints.DEFAULT_MAX_PREALLOCATION_BYTES,
            skipMapState: Boolean = false,
        ) {
            this.cachedCurrentName = null
            this.hasFieldId = false
            this.fieldIdValue = 0L
            this.bignumTag = bignumTag
            this.indefStringTotalBytes = 0L
            this.bignumTotalLen = 0L
            this.bignumSawFirstByte = false
            this.bignumLeadingZero = false
            if (major == 5) {
                if (!skipMapState) {
                    requireMapState().reset(mapKeyTracking, maxTrackedMapKeys, declaredMapEntries, maxPreallocBytes)
                }
            } else if (!skipMapState) {
                mapState?.resetUnused()
            }
        }

        fun resetPooledStateOnParserReset() {
            this.cachedCurrentName = null
            this.hasFieldId = false
            this.fieldIdValue = 0L
            mapState?.resetPooledStateOnParserReset()
        }

        fun clearPendingKeyPreview() {
            if (this.cachedCurrentName != null) {
                this.cachedCurrentName = null
            }
            if (this.hasFieldId) {
                this.hasFieldId = false
                this.fieldIdValue = 0L
            }
            mapState?.clearPendingKeyPreview()
        }

        fun setScalarKey(
            kind: Int,
            rawBits: Long,
            eqBits: Long,
            hasSingleTag: Boolean,
            singleTag: Long,
        ) {
            requireMapState().setScalarKey(kind, rawBits, eqBits, hasSingleTag, singleTag)
        }

        fun beginStringKey(
            major: Int,
            indefinite: Boolean,
            hasSingleTag: Boolean,
            singleTag: Long,
        ) {
            requireMapState().beginStringKey(major, indefinite, hasSingleTag, singleTag)
        }

        fun beginPendingSingleTagKey() {
            requireMapState().beginPendingSingleTagKey()
        }

        fun seedComplexPreviewPrefix(
            prefix1: ByteArray,
            len1: Int,
            prefix2: ByteArray,
            len2: Int,
        ): Boolean = requireMapState().seedComplexPreviewPrefix(prefix1, len1, prefix2, len2)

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

        fun clearLazyWindowKey() {
            mapState?.clearLazyWindowKey()
        }

        fun beginSharedComplexSpool(spoolStart: Long) {
            requireMapState().beginSharedComplexSpool(spoolStart)
        }

        fun beginSharedOrderSpool(spoolStart: Long) {
            requireMapState().beginSharedOrderSpool(spoolStart)
        }

        fun beginCanonicalKeyCapture(canonicalizer: StreamingKeyCanonicalizer) {
            requireMapState().beginCanonicalKeyCapture(canonicalizer)
        }

        fun finalizeCanonicalKey(
            canonicalizer: StreamingKeyCanonicalizer,
            suppressError: Boolean,
        ) {
            mapState?.finalizeCanonicalKey(canonicalizer, suppressError)
        }

        fun clearOrderStateOnPop() {
            mapState?.clearOrderStateOnPop()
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

        fun copyActiveTextKeyPrefixInto(
            window: MemorySegment,
            dst: ByteArray,
            expectedLen: Int,
        ): Boolean = mapState?.copyActiveTextKeyPrefixInto(window, dst, expectedLen) == true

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
    ) {
        var mapKeyTracking: MapKeyTracking = MapKeyTracking.NONE
        var maxTrackedMapKeys: Int = 4096
        private var declaredMapEntries: Long = -1L
        private var maxPreallocBytes: Int = CborStreamConstraints.DEFAULT_MAX_PREALLOCATION_BYTES

        inline val inValue: Boolean
            get() = frame.inValue

        val isPendingSingleTagKey: Boolean
            get() = curKeyKind == KEY_PENDING_SINGLE_TAG

        // Active map key state (lazily allocated and pooled per nesting depth)
        var keyActive: Boolean = false
        var capturingKey: Boolean = false
        var capturingComplexSpool: Boolean = false
        var capturingOrderSpool: Boolean = false
        var capturingSemanticKey: Boolean = false
        var capturingCanonicalKey: Boolean = false
        var keyStartOffset: Long = 0L
        var keyFirstByte: Int = 0

        private var curKeyKind: Int = KEY_NONE
        private var curKeyHasSingleTag: Boolean = false
        private var curKeySingleTag: Long = 0L
        private var curScalarRawBits: Long = 0L
        private var curScalarEqBits: Long = 0L

        // String key state (untagged or single-tagged)
        private var curStrIndefinite: Boolean = false
        private var curStrDeclaredLen: Long = -1L
        private var curStrTotalBytes: Long = 0L
        private var curStrChunkCount: Int = 0
        private var curStrInSlice: Boolean = false
        private var curStrInArena: Boolean = false
        private var curStrOffset: Long = 0L
        private var curStrArenaStart: Long = 0L
        private var curStrHashAcc: Long = 0L
        private var curStrHashTail: Long = 0L
        private var curStrHashTailLen: Int = 0
        private var curStrFinalHash: Long = 0L
        private var lazyPayloadSeg: MemorySegment? = null
        private var lazyPayloadStart: Long = 0L
        private var lazyPayloadLen: Long = 0L

        // Complex / pipe-straddling / canonical-order capture state
        private var hasComplexSpool: Boolean = false
        var hasOrderSpool: Boolean = false
            private set
        private var captureStraddlingPrefix: Boolean = false
        private var curComplexSpoolStart: Long = 0L
        private var curComplexSpoolLen: Int = 0
        var curOrderStart: Long = 0L
            private set
        var curOrderLen: Long = 0L
            private set
        private var keyPreviewPrefix: ByteArray? = null
        private var keyPreviewPrefixLen: Int = 0
        private var keyTotalBytes: Long = 0L
        private var cachedKeyItem: CborDataItem? = null

        // Lazy zero-copy window key coordinates (for complex keys & slice mapOrderValidation)
        private var lazyKeySeg: MemorySegment? = null
        private var lazyKeyStart: Long = -1L
        private var lazyKeyEnd: Long = -1L

        val hasActiveLazyWindowKey: Boolean
            get() = lazyKeySeg != null && lazyKeyStart >= 0L

        fun lazyKeyWindowStart(): Long = lazyKeyStart

        // Canonical map-key order state (zero-copy slice coordinates or shared spool spans)
        var hasPrevKey: Boolean = false
            private set
        private var prevKeySliceStart: Long = -1L
        private var prevKeySliceEnd: Long = -1L
        var prevOrderInSpool: Boolean = false
            private set
        var prevOrderStart: Long = 0L
            private set
        var prevOrderLen: Long = 0L
            private set
        private var hasCanonicalKey: Boolean = false
        var curCanonFromSpool: Boolean = false
            private set
        var curCanonRawStart: Long = 0L
            private set
        private var curCanonRawEnd: Long = 0L
        private var curCanonLogicalStart: Long = 0L
        private var curCanonLogicalLen: Long = 0L
        var prevCanonInSpool: Boolean = false
            private set
        var prevCanonRawStart: Long = 0L
            private set
        var prevCanonRawEnd: Long = 0L
            private set
        private var prevCanonLogicalLen: Long = 0L

        // MapKeyTracking.FULL pooled open-addressed scalar, string, and 128-bit complex tables + paged string slabs
        private inline var scalarStates: ByteArray?
            get() = frame.scalarStates
            set(value) {
                frame.scalarStates = value
            }
        private var scalarBits: LongArray? = null
        private var scalarTags: LongArray? = null
        private var scalarCount: Int = 0

        private inline var strStates: ByteArray?
            get() = frame.strStates
            set(value) {
                frame.strStates = value
            }
        private var strHashes: LongArray? = null
        private var strSpans: LongArray? = null
        private var strLargeSpans: LongArray? = null
        private var strTags: LongArray? = null
        private var strCount: Int = 0

        private var mapArena: KeySlabPool? = null

        private var complexStates: ByteArray? = null
        private var complexH0: LongArray? = null
        private var complexH1: LongArray? = null
        private var complexSpans: LongArray? = null
        private var complexLargeSpans: LongArray? = null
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
            declaredMapEntries: Long,
            maxPreallocBytes: Int,
        ) {
            this.mapKeyTracking = mapKeyTracking
            this.maxTrackedMapKeys = maxTrackedMapKeys
            this.declaredMapEntries = declaredMapEntries
            this.maxPreallocBytes = maxPreallocBytes
            this.keyActive = false
            this.capturingKey = false
            this.capturingComplexSpool = false
            this.capturingOrderSpool = false
            this.capturingSemanticKey = false
            this.capturingCanonicalKey = false
            this.keyStartOffset = 0L
            this.keyFirstByte = 0
            clearOrderStateOnPop()
            resetEntryKeyPreviewFields()
            releaseOrClearPooledTables()
            if (mapKeyTracking == MapKeyTracking.BOUNDED && maxTrackedMapKeys > 0) {
                val bk = boundedKeys ?: BoundedKeyTable().also { boundedKeys = it }
                bk.reset(maxTrackedMapKeys)
            }
        }

        fun clearOrderStateOnPop() {
            hasPrevKey = false
            prevKeySliceStart = -1L
            prevKeySliceEnd = -1L
            prevOrderInSpool = false
            prevOrderStart = 0L
            prevOrderLen = 0L
            prevCanonInSpool = false
            prevCanonRawStart = 0L
            prevCanonRawEnd = 0L
            prevCanonLogicalLen = 0L
        }

        fun resetUnused() {
            if (
                keyActive ||
                capturingKey ||
                capturingComplexSpool ||
                capturingOrderSpool ||
                capturingSemanticKey ||
                capturingCanonicalKey ||
                hasPrevKey ||
                lazyPayloadSeg != null ||
                lazyKeySeg != null ||
                cachedKeyItem != null
            ) {
                keyActive = false
                capturingKey = false
                capturingComplexSpool = false
                capturingOrderSpool = false
                capturingSemanticKey = false
                capturingCanonicalKey = false
                clearOrderStateOnPop()
                lazyPayloadSeg = null
                lazyKeySeg = null
                cachedKeyItem = null
            }
        }

        fun resetPooledStateOnParserReset() {
            keyActive = false
            capturingKey = false
            capturingComplexSpool = false
            capturingOrderSpool = false
            capturingSemanticKey = false
            capturingCanonicalKey = false
            clearOrderStateOnPop()
            declaredMapEntries = -1L
            resetEntryKeyPreviewFields()
            releaseOrClearPooledTables()
        }

        fun clearPendingKeyPreview() {
            if (lazyKeyStart >= 0L || lazyKeySeg != null) {
                lazyKeySeg = null
                lazyKeyStart = -1L
                lazyKeyEnd = -1L
            }
            if (hasBoundedHash) {
                hasBoundedHash = false
            }
            if (captureStraddlingPrefix) {
                captureStraddlingPrefix = false
            }
            if (hasOrderSpool) {
                hasOrderSpool = false
                curOrderStart = 0L
                curOrderLen = 0L
            }
            if (hasCanonicalKey) {
                hasCanonicalKey = false
                curCanonFromSpool = false
                curCanonRawStart = 0L
                curCanonRawEnd = 0L
                curCanonLogicalStart = 0L
                curCanonLogicalLen = 0L
            }
            when (curKeyKind) {
                KEY_NONE -> {}
                KEY_UINT, KEY_NINT, KEY_SIMPLE, KEY_FLOAT -> {
                    curScalarRawBits = 0L
                    curScalarEqBits = 0L
                    if (curKeyHasSingleTag) {
                        curKeyHasSingleTag = false
                        curKeySingleTag = 0L
                    }
                    if (keyPreviewPrefixLen != 0) keyPreviewPrefixLen = 0
                    keyTotalBytes = 0L
                    curKeyKind = KEY_NONE
                }
                KEY_BYTES, KEY_TEXT -> {
                    if (curStrInArena && mapKeyTracking != MapKeyTracking.FULL) {
                        mapArena?.reset()
                    }
                    curStrInSlice = false
                    curStrInArena = false
                    curStrTotalBytes = 0L
                    curStrFinalHash = 0L
                    if (curKeyHasSingleTag) {
                        curKeyHasSingleTag = false
                        curKeySingleTag = 0L
                    }
                    if (lazyPayloadSeg != null) {
                        lazyPayloadSeg = null
                        lazyPayloadStart = 0L
                        lazyPayloadLen = 0L
                    }
                    if (keyPreviewPrefixLen != 0) keyPreviewPrefixLen = 0
                    keyTotalBytes = 0L
                    curKeyKind = KEY_NONE
                }
                else -> {
                    hasComplexSpool = false
                    curComplexSpoolStart = 0L
                    curComplexSpoolLen = 0
                    if (cachedKeyItem != null) {
                        cachedKeyItem = null
                    }
                    if (curKeyHasSingleTag) {
                        curKeyHasSingleTag = false
                        curKeySingleTag = 0L
                    }
                    if (keyPreviewPrefixLen != 0) keyPreviewPrefixLen = 0
                    keyTotalBytes = 0L
                    curKeyKind = KEY_NONE
                }
            }
        }

        private fun releaseOrClearPooledTables() {
            val scStates = scalarStates
            if (scStates != null) {
                if (scStates.size > MAX_RETAINED_TABLE_CAPACITY) {
                    scalarStates = null
                    scalarBits = null
                    scalarTags = null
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
                    strSpans = null
                    strLargeSpans = null
                    strTags = null
                } else if (strCount > 0) {
                    sStates.fill(0)
                    strLargeSpans = null
                }
                strCount = 0
            }
            mapArena?.reset()
            val cStates = complexStates
            if (cStates != null) {
                if (cStates.size > MAX_RETAINED_TABLE_CAPACITY) {
                    complexStates = null
                    complexH0 = null
                    complexH1 = null
                    complexSpans = null
                    complexLargeSpans = null
                    complexDecodedItems = null
                } else if (complexCount > 0) {
                    cStates.fill(0)
                    complexLargeSpans = null
                    complexDecodedItems?.fill(null)
                }
                complexCount = 0
            }
            val bk = boundedKeys
            if (bk != null) {
                bk.reset(maxTrackedMapKeys)
            }
        }

        private fun resetEntryKeyPreviewFields() {
            curKeyKind = KEY_NONE
            curKeyHasSingleTag = false
            curKeySingleTag = 0L
            curScalarRawBits = 0L
            curScalarEqBits = 0L
            curStrIndefinite = false
            curStrDeclaredLen = -1L
            curStrTotalBytes = 0L
            curStrChunkCount = 0
            curStrInSlice = false
            curStrInArena = false
            curStrOffset = 0L
            curStrArenaStart = 0L
            curStrHashTail = 0L
            curStrHashTailLen = 0
            curStrFinalHash = 0L
            lazyPayloadSeg = null
            lazyPayloadStart = 0L
            lazyPayloadLen = 0L
            hasComplexSpool = false
            hasOrderSpool = false
            captureStraddlingPrefix = false
            curComplexSpoolStart = 0L
            curComplexSpoolLen = 0
            curOrderStart = 0L
            curOrderLen = 0L
            hasCanonicalKey = false
            curCanonFromSpool = false
            curCanonRawStart = 0L
            curCanonRawEnd = 0L
            curCanonLogicalStart = 0L
            curCanonLogicalLen = 0L
            keyPreviewPrefixLen = 0
            keyTotalBytes = 0L
            cachedKeyItem = null
            hasBoundedHash = false
            lazyKeySeg = null
            lazyKeyStart = -1L
            lazyKeyEnd = -1L
        }

        private fun initialFullTableCapacity(bytesPerSlot: Int): Int {
            val entries = declaredMapEntries
            if (entries <= 12L) return 16
            val maxSlotsByBudget = maxOf(16, maxPreallocBytes / bytesPerSlot)
            val maxPow2 = Integer.highestOneBit(maxSlotsByBudget.coerceAtMost(1 shl 30))
            val neededSlots = ((entries * 4L + 2L) / 3L).coerceAtMost(maxPow2.toLong()).toInt()
            if (neededSlots <= 16) return 16
            val rounded = Integer.highestOneBit(neededSlots - 1) shl 1
            return minOf(maxOf(16, rounded), maxPow2)
        }

        fun setScalarKey(
            kind: Int,
            rawBits: Long,
            eqBits: Long,
            hasSingleTag: Boolean,
            singleTag: Long,
        ) {
            curKeyKind = kind
            curScalarRawBits = rawBits
            curScalarEqBits = eqBits
            curKeyHasSingleTag = hasSingleTag
            curKeySingleTag = singleTag
        }

        fun beginStringKey(
            major: Int,
            indefinite: Boolean,
            hasSingleTag: Boolean,
            singleTag: Long,
        ) {
            curKeyKind = if (major == 2) KEY_BYTES else KEY_TEXT
            curKeyHasSingleTag = hasSingleTag
            curKeySingleTag = singleTag
            curStrIndefinite = indefinite
            curStrDeclaredLen = -1L
            curStrTotalBytes = 0L
            curStrChunkCount = 0
            curStrInSlice = false
            curStrInArena = false
            curStrOffset = 0L
            if (mapKeyTracking == MapKeyTracking.FULL) {
                curStrHashAcc = stringHashSeed(major, hasSingleTag, singleTag)
                curStrHashTail = 0L
                curStrHashTailLen = 0
            }
        }

        fun beginPendingSingleTagKey() {
            curKeyKind = KEY_PENDING_SINGLE_TAG
        }

        fun seedComplexPreviewPrefix(
            prefix1: ByteArray,
            len1: Int,
            prefix2: ByteArray,
            len2: Int,
        ): Boolean {
            val total = len1 + len2
            keyTotalBytes = total.toLong()
            val prefixBuf = keyPreviewPrefix ?: ByteArray(MAX_PREVIEW_CAPTURE_BYTES).also { keyPreviewPrefix = it }
            val copy1 = minOf(len1, prefixBuf.size)
            if (copy1 > 0) {
                prefix1.copyInto(prefixBuf, 0, 0, copy1)
            }
            val copy2 = minOf(len2, prefixBuf.size - copy1)
            if (copy2 > 0) {
                prefix2.copyInto(prefixBuf, copy1, 0, copy2)
            }
            keyPreviewPrefixLen = copy1 + copy2
            if (keyPreviewPrefixLen >= prefixBuf.size) {
                captureStraddlingPrefix = false
                return false
            }
            captureStraddlingPrefix = true
            return true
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
                    curStrFinalHash =
                        hashStringSlice64(curKeyKind, curKeyHasSingleTag, curKeySingleTag, seg, offset, length)
                    return
                }
                val arena = mapArena ?: KeySlabPool(maxRetainedSlabs = 1).also { mapArena = it }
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
                val spoolUntaggedText =
                    curKeyKind == KEY_TEXT &&
                        !curKeyHasSingleTag &&
                        (curStrInArena || curStrTotalBytes + length > MAX_PREVIEW_CAPTURE_BYTES.toLong())
                if (spoolUntaggedText) {
                    val arena = mapArena ?: KeySlabPool(maxRetainedSlabs = 1).also { mapArena = it }
                    if (!curStrInArena) {
                        curStrInArena = true
                        curStrArenaStart = arena.size
                        if (lpSeg != null) {
                            arena.appendSegment(lpSeg, lazyPayloadStart, lazyPayloadLen)
                        } else if (curStrTotalBytes > 0L && keyPreviewPrefix != null) {
                            arena.append(keyPreviewPrefix!!, 0, keyPreviewPrefixLen)
                        }
                    }
                    arena.appendSegment(seg, offset, length)
                }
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
                curStrInSlice = false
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

        fun clearLazyWindowKey() {
            lazyKeySeg = null
            lazyKeyStart = -1L
            lazyKeyEnd = -1L
        }

        fun beginSharedComplexSpool(spoolStart: Long) {
            hasComplexSpool = true
            curComplexSpoolStart = spoolStart
            curComplexSpoolLen = 0
        }

        fun beginSharedOrderSpool(spoolStart: Long) {
            hasOrderSpool = true
            curOrderStart = spoolStart
            curOrderLen = 0L
        }

        fun beginCanonicalKeyCapture(canonicalizer: StreamingKeyCanonicalizer) {
            hasCanonicalKey = true
            if (canonicalizer.isMaterialized) {
                curCanonFromSpool = true
                curCanonRawStart = canonicalizer.currentRawOffset()
                curCanonLogicalStart = canonicalizer.logicalBytesWritten
            } else {
                curCanonFromSpool = false
                curCanonRawStart = 0L
                curCanonLogicalStart = 0L
            }
            curCanonRawEnd = 0L
            curCanonLogicalLen = 0L
        }

        fun promoteToMaterializedCanonicalSpool(
            rawStart: Long,
            logicalStart: Long,
        ) {
            curCanonFromSpool = true
            curCanonRawStart = rawStart
            curCanonLogicalStart = logicalStart
        }

        fun finalizeCanonicalKey(
            canonicalizer: StreamingKeyCanonicalizer,
            suppressError: Boolean,
        ) {
            if (suppressError) {
                hasCanonicalKey = false
                curCanonFromSpool = false
                return
            }
            if (curCanonFromSpool) {
                curCanonRawEnd = canonicalizer.currentRawOffset()
                curCanonLogicalLen = canonicalizer.logicalBytesWritten - curCanonLogicalStart
            }
        }

        fun appendKeySliceAndCheckDisarm(
            seg: MemorySegment,
            offset: Long,
            length: Long,
        ): Boolean {
            if (length <= 0L) return false
            keyTotalBytes += length
            if (captureStraddlingPrefix) {
                val prefixBuf = keyPreviewPrefix ?: ByteArray(MAX_PREVIEW_CAPTURE_BYTES).also { keyPreviewPrefix = it }
                if (keyPreviewPrefixLen < prefixBuf.size) {
                    val toCopy = minOf(length, (prefixBuf.size - keyPreviewPrefixLen).toLong()).toInt()
                    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset, prefixBuf, keyPreviewPrefixLen, toCopy)
                    keyPreviewPrefixLen += toCopy
                }
                if (keyPreviewPrefixLen >= prefixBuf.size) {
                    captureStraddlingPrefix = false
                    return true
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
            if (hasOrderSpool) {
                val spool = owner.sharedOrderKeySpool
                if (suppressError || spool == null) {
                    hasOrderSpool = false
                    curOrderLen = 0L
                } else {
                    curOrderLen = (spool.writeOffset - curOrderStart).coerceAtLeast(0L)
                    if (curKeyKind == KEY_COMPLEX) {
                        keyTotalBytes = curOrderLen
                    }
                }
            }
            if (hasComplexSpool) {
                val pool = owner.sharedComplexKeyPool
                if (suppressError) {
                    if (pool != null && owner.activeComplexSpoolCaptures == 0) {
                        pool.truncate(curComplexSpoolStart)
                    }
                    curComplexSpoolLen = 0
                    hasComplexSpool = false
                } else if (pool != null) {
                    curComplexSpoolLen = (pool.size - curComplexSpoolStart).toInt()
                    keyTotalBytes = curComplexSpoolLen.toLong()
                }
            }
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
                if (mapKeyTracking != MapKeyTracking.FULL &&
                    curKeyKind == KEY_TEXT &&
                    !curKeyHasSingleTag &&
                    lazyPayloadLen > MAX_PREVIEW_CAPTURE_BYTES.toLong() &&
                    !curStrInArena
                ) {
                    val arena = mapArena ?: KeySlabPool(maxRetainedSlabs = 1).also { mapArena = it }
                    curStrInArena = true
                    curStrArenaStart = arena.size
                    arena.appendSegment(lpSeg, lazyPayloadStart, lazyPayloadLen)
                }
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
            val retainPrev = frame.indefinite || frame.remaining > 1L
            if (!hasPrevKey && !retainPrev) {
                return false
            }
            if (!owner.canCompareRawKeyBytesDirectly()) {
                val canonSpool = owner.sharedCanonicalKeySpool
                val curInSpool = curCanonFromSpool
                val curRawStart: Long
                val curRawEnd: Long
                val curLogicalLen: Long
                if (curInSpool) {
                    curRawStart = curCanonRawStart
                    curRawEnd = curCanonRawEnd
                    curLogicalLen = curCanonLogicalLen
                } else {
                    curRawStart = lazyKeyStart
                    curRawEnd = lazyKeyEnd
                    curLogicalLen = curRawEnd - curRawStart
                }

                var outOfOrder = false
                if (hasPrevKey) {
                    outOfOrder =
                        owner.compareCanonicalKeySpans(
                            window = window,
                            canonSpool = canonSpool,
                            leftInSpool = prevCanonInSpool,
                            leftRawStart = if (prevCanonInSpool) prevCanonRawStart else prevKeySliceStart,
                            leftRawEnd = if (prevCanonInSpool) prevCanonRawEnd else prevKeySliceEnd,
                            leftLogicalLen = if (prevCanonInSpool) prevCanonLogicalLen else (prevKeySliceEnd - prevKeySliceStart),
                            rightInSpool = curInSpool,
                            rightRawStart = curRawStart,
                            rightRawEnd = curRawEnd,
                            rightLogicalLen = curLogicalLen,
                            order = order,
                        ) >= 0
                }

                if (retainPrev) {
                    hasPrevKey = true
                    if (curInSpool) {
                        prevCanonInSpool = true
                        prevCanonRawStart = curRawStart
                        prevCanonRawEnd = curRawEnd
                        prevCanonLogicalLen = curLogicalLen
                    } else {
                        prevCanonInSpool = false
                        prevKeySliceStart = curRawStart
                        prevKeySliceEnd = curRawEnd
                    }
                } else {
                    clearOrderStateOnPop()
                }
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
                if (retainPrev) {
                    prevKeySliceStart = curStart
                    prevKeySliceEnd = curEnd
                    hasPrevKey = true
                } else {
                    clearOrderStateOnPop()
                }
                return outOfOrder
            }

            val spool = owner.sharedOrderKeySpool ?: return false
            val seg = spool.segment
            val base = spool.baseOffset
            var outOfOrder = false
            if (hasPrevKey && prevOrderInSpool) {
                val pStart = prevOrderStart - base
                val cStart = curOrderStart - base
                outOfOrder =
                    compareEncodedSlices(
                        seg,
                        pStart,
                        pStart + prevOrderLen,
                        seg,
                        cStart,
                        cStart + curOrderLen,
                        order,
                    ) >= 0
            }
            if (retainPrev) {
                prevOrderInSpool = true
                prevOrderStart = curOrderStart
                prevOrderLen = curOrderLen
                hasPrevKey = true
            } else {
                clearOrderStateOnPop()
            }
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
                KEY_UINT, KEY_NINT, KEY_SIMPLE, KEY_FLOAT -> {
                    val state =
                        if (curKeyHasSingleTag) {
                            (curKeyKind or KEY_SINGLE_TAG_FLAG).toByte()
                        } else {
                            curKeyKind.toByte()
                        }
                    recordFullScalarKey(state, curScalarEqBits, curKeyHasSingleTag, curKeySingleTag)
                }
                KEY_BYTES, KEY_TEXT -> recordFullStringKey(window)
                KEY_COMPLEX -> recordFullComplexKey(window)
                else -> true
            }

        private fun recordFullComplexKey(window: MemorySegment): Boolean {
            if (!hasBoundedHash) return true
            val h0 = curBoundedH0
            val h1 = curBoundedH1
            val isSlab: Boolean
            val rawOff: Long
            val len: Long
            val lSeg = lazyKeySeg
            if (owner.isInMemorySlice && lSeg === window && lazyKeyStart >= 0L && lazyKeyEnd >= lazyKeyStart) {
                isSlab = false
                rawOff = lazyKeyStart
                len = lazyKeyEnd - lazyKeyStart
            } else if (hasComplexSpool) {
                isSlab = true
                rawOff = curComplexSpoolStart
                len = curComplexSpoolLen.toLong()
            } else {
                return true
            }

            var states = complexStates
            var h0Arr = complexH0
            var h1Arr = complexH1
            var spans = complexSpans
            if (states == null || h0Arr == null || h1Arr == null || spans == null) {
                val initCap = initialFullTableCapacity(bytesPerSlot = 25)
                states = ByteArray(initCap)
                h0Arr = LongArray(initCap)
                h1Arr = LongArray(initCap)
                spans = LongArray(initCap)
                complexStates = states
                complexH0 = h0Arr
                complexH1 = h1Arr
                complexSpans = spans
            } else if ((complexCount + 1) * 4 >= states.size * 3) {
                val newCap = states.size * 2
                val newStates = ByteArray(newCap)
                val newH0 = LongArray(newCap)
                val newH1 = LongArray(newCap)
                val newSpans = LongArray(newCap)
                val oldLarge = complexLargeSpans
                val newLarge = if (oldLarge != null) LongArray(newCap shl 1) else null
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
                        newSpans[slot] = spans[i]
                        if (newLarge != null) {
                            newLarge[slot shl 1] = oldLarge!![i shl 1]
                            newLarge[(slot shl 1) + 1] = oldLarge[(i shl 1) + 1]
                        }
                        if (newDecoded != null) {
                            newDecoded[slot] = oldDecoded!![i]
                        }
                    }
                }
                states = newStates
                h0Arr = newH0
                h1Arr = newH1
                spans = newSpans
                complexStates = newStates
                complexH0 = newH0
                complexH1 = newH1
                complexSpans = newSpans
                complexLargeSpans = newLarge
                complexDecodedItems = newDecoded
            }

            val mask = states.size - 1
            var idx = mixBoundedSlot(h0, h1) and mask
            var decodedCollisionCurItem: CborDataItem? = null
            while (true) {
                if (states[idx].toInt() == 0) {
                    states[idx] = 1
                    h0Arr[idx] = h0
                    h1Arr[idx] = h1
                    storePackedSpan(spans, idx, isSlab, rawOff, len, isComplex = true)
                    complexCount++
                    return true
                }
                if (h0Arr[idx] == h0 && h1Arr[idx] == h1) {
                    val packed = spans[idx]
                    val existSlab = packed < 0L
                    val existOff: Long
                    val existLen: Long
                    if ((packed and SPAN_OVERFLOW_SENTINEL) != SPAN_OVERFLOW_SENTINEL) {
                        existOff = packed and 0xffff_ffffL
                        existLen = (packed ushr 32) and 0x7fff_ffffL
                    } else {
                        val large = complexLargeSpans!!
                        existOff = large[idx shl 1]
                        existLen = large[(idx shl 1) + 1]
                    }
                    if (existLen == len && complexWireEquals(window, existSlab, existOff, isSlab, rawOff, len)) {
                        return false
                    }
                    val curItem =
                        decodedCollisionCurItem
                            ?: decodeCurrentFullComplexKeySafe(window, isSlab, rawOff, len)?.also {
                                decodedCollisionCurItem = it
                            }
                            ?: return true
                    val existingItem = decodeComplexSlotSafe(window, states.size, idx, existSlab, existOff, existLen) ?: return true
                    if (existingItem == curItem) {
                        return false
                    }
                }
                idx = (idx + 1) and mask
            }
        }

        private fun decodeCurrentFullComplexKeySafe(
            window: MemorySegment,
            isSlab: Boolean,
            rawOff: Long,
            len: Long,
        ): CborDataItem? {
            if (len <= 0L) return null
            val frameDepth = frame.frameIndex + 1
            val keyDepth = owner.initialDepth + frameDepth + owner.enclosingTagDepthUpTo(frameDepth)
            return try {
                if (!isSlab) {
                    owner.decodePreviewKeySegment(window, rawOff, len, keyDepth)
                } else {
                    val pool = owner.sharedComplexKeyPool ?: return null
                    pool.decodeKeyWith(owner, rawOff, len, keyDepth)
                }
            } catch (_: CborException) {
                null
            }
        }

        private fun storePackedSpan(
            spans: LongArray,
            slot: Int,
            isSlab: Boolean,
            rawOff: Long,
            len: Long,
            isComplex: Boolean,
        ) {
            val slabFlag = if (isSlab) SPAN_SLAB_BIT else 0L
            if (rawOff in 0L..0xffff_fffeL && len in 0L..0x7fff_fffeL) {
                spans[slot] = slabFlag or (len shl 32) or rawOff
            } else {
                spans[slot] = slabFlag or SPAN_OVERFLOW_SENTINEL
                val large =
                    if (isComplex) {
                        complexLargeSpans ?: LongArray(spans.size shl 1).also { complexLargeSpans = it }
                    } else {
                        strLargeSpans ?: LongArray(spans.size shl 1).also { strLargeSpans = it }
                    }
                large[slot shl 1] = rawOff
                large[(slot shl 1) + 1] = len
            }
        }

        private fun complexWireEquals(
            window: MemorySegment,
            existingIsSlab: Boolean,
            existingOff: Long,
            curIsSlab: Boolean,
            curOff: Long,
            len: Long,
        ): Boolean {
            if (len == 0L) return true
            if (!existingIsSlab && !curIsSlab) {
                return existingOff == curOff ||
                    MemorySegment.mismatch(window, existingOff, existingOff + len, window, curOff, curOff + len) < 0L
            }
            val pool = owner.sharedComplexKeyPool ?: return false
            if (existingIsSlab && curIsSlab) {
                return pool.equalsRanges(existingOff, curOff, len)
            }
            return if (!existingIsSlab) {
                pool.equalsSegment(curOff, window, existingOff, len)
            } else {
                pool.equalsSegment(existingOff, window, curOff, len)
            }
        }

        private fun decodeComplexSlotSafe(
            window: MemorySegment,
            tableCap: Int,
            slot: Int,
            isSlab: Boolean,
            rawOff: Long,
            len: Long,
        ): CborDataItem? {
            var decodedArr = complexDecodedItems
            if (decodedArr != null) {
                decodedArr[slot]?.let { return it }
            }
            val frameDepth = frame.frameIndex + 1
            val keyDepth = owner.initialDepth + frameDepth + owner.enclosingTagDepthUpTo(frameDepth)
            val decoded =
                try {
                    if (!isSlab) {
                        owner.decodePreviewKeySegment(window, rawOff, len, keyDepth)
                    } else {
                        val pool = owner.sharedComplexKeyPool ?: return null
                        pool.decodeKeyWith(owner, rawOff, len, keyDepth)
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
            hasSingleTag: Boolean,
            singleTag: Long,
        ): Boolean {
            var states = scalarStates
            var bits = scalarBits
            if (states == null || bits == null) {
                val initCap = initialFullTableCapacity(bytesPerSlot = if (hasSingleTag) 17 else 9)
                states = ByteArray(initCap)
                bits = LongArray(initCap)
                scalarStates = states
                scalarBits = bits
                if (hasSingleTag) {
                    scalarTags = LongArray(initCap)
                }
            } else if ((scalarCount + 1) * 4 >= states.size * 3) {
                val newCap = states.size * 2
                val newStates = ByteArray(newCap)
                val newBits = LongArray(newCap)
                val oldTags = scalarTags
                val newTags = if (oldTags != null || hasSingleTag) LongArray(newCap) else null
                val newMask = newCap - 1
                for (i in states.indices) {
                    val st = states[i]
                    if (st.toInt() != 0) {
                        val b = bits[i]
                        val isTagged = (st.toInt() and KEY_SINGLE_TAG_FLAG) != 0
                        val t = if (isTagged) oldTags!![i] else 0L
                        var slot =
                            (if (isTagged) mixTaggedScalarSlot(st, t, b) else mixScalarSlot(st, b)) and newMask
                        while (newStates[slot].toInt() != 0) {
                            slot = (slot + 1) and newMask
                        }
                        newStates[slot] = st
                        newBits[slot] = b
                        if (isTagged) {
                            newTags!![slot] = t
                        }
                    }
                }
                states = newStates
                bits = newBits
                scalarStates = newStates
                scalarBits = newBits
                scalarTags = newTags
            } else if (hasSingleTag && scalarTags == null) {
                scalarTags = LongArray(states.size)
            }

            val tags = scalarTags
            val mask = states.size - 1
            var idx =
                (if (hasSingleTag) mixTaggedScalarSlot(targetState, singleTag, eqBits) else mixScalarSlot(targetState, eqBits)) and mask
            while (true) {
                val st = states[idx]
                if (st.toInt() == 0) {
                    states[idx] = targetState
                    bits[idx] = eqBits
                    if (hasSingleTag) {
                        tags!![idx] = singleTag
                    }
                    scalarCount++
                    return true
                }
                if (st == targetState && bits[idx] == eqBits && (!hasSingleTag || tags!![idx] == singleTag)) {
                    return false
                }
                idx = (idx + 1) and mask
            }
        }

        private fun recordFullStringKey(window: MemorySegment): Boolean {
            val baseState = if (curKeyKind == KEY_BYTES) 2 else 3
            val hasTag = curKeyHasSingleTag
            val singleTag = curKeySingleTag
            val targetState: Byte = (if (hasTag) (baseState or KEY_SINGLE_TAG_FLAG) else baseState).toByte()
            val h = curStrFinalHash
            val len = curStrTotalBytes
            val isSlab = !curStrInSlice
            val rawOff = if (curStrInSlice) curStrOffset else curStrArenaStart

            var states = strStates
            var hashes = strHashes
            var spans = strSpans
            if (states == null || hashes == null || spans == null) {
                val initCap = initialFullTableCapacity(bytesPerSlot = if (hasTag) 25 else 17)
                states = ByteArray(initCap)
                hashes = LongArray(initCap)
                spans = LongArray(initCap)
                strStates = states
                strHashes = hashes
                strSpans = spans
                if (hasTag) {
                    strTags = LongArray(initCap)
                }
            } else if ((strCount + 1) * 4 >= states.size * 3) {
                val newCap = states.size * 2
                val newStates = ByteArray(newCap)
                val newHashes = LongArray(newCap)
                val newSpans = LongArray(newCap)
                val oldLarge = strLargeSpans
                val newLarge = if (oldLarge != null) LongArray(newCap shl 1) else null
                val oldTags = strTags
                val newTags = if (oldTags != null || hasTag) LongArray(newCap) else null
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
                        newSpans[slot] = spans[i]
                        if (newLarge != null) {
                            newLarge[slot shl 1] = oldLarge!![i shl 1]
                            newLarge[(slot shl 1) + 1] = oldLarge[(i shl 1) + 1]
                        }
                        if ((st.toInt() and KEY_SINGLE_TAG_FLAG) != 0) {
                            newTags!![slot] = oldTags!![i]
                        }
                    }
                }
                states = newStates
                hashes = newHashes
                spans = newSpans
                strStates = newStates
                strHashes = newHashes
                strSpans = newSpans
                strLargeSpans = newLarge
                strTags = newTags
            } else if (hasTag && strTags == null) {
                strTags = LongArray(states.size)
            }

            val tags = strTags
            val mask = states.size - 1
            var idx = mixHashToSlot(h) and mask
            while (true) {
                val st = states[idx]
                if (st.toInt() == 0) {
                    states[idx] = targetState
                    hashes[idx] = h
                    storePackedSpan(spans, idx, isSlab, rawOff, len, isComplex = false)
                    if (hasTag) {
                        tags!![idx] = singleTag
                    }
                    strCount++
                    return true
                }
                if (st == targetState && hashes[idx] == h && (!hasTag || tags!![idx] == singleTag)) {
                    val packed = spans[idx]
                    val existSlab = packed < 0L
                    val existOff: Long
                    val existLen: Long
                    if ((packed and SPAN_OVERFLOW_SENTINEL) != SPAN_OVERFLOW_SENTINEL) {
                        existOff = packed and 0xffff_ffffL
                        existLen = (packed ushr 32) and 0x7fff_ffffL
                    } else {
                        val large = strLargeSpans!!
                        existOff = large[idx shl 1]
                        existLen = large[(idx shl 1) + 1]
                    }
                    if (existLen == len && stringPayloadEquals(window, existSlab, existOff, isSlab, rawOff, len)) {
                        return false
                    }
                }
                idx = (idx + 1) and mask
            }
        }

        private fun stringPayloadEquals(
            window: MemorySegment,
            existingIsSlab: Boolean,
            existingOff: Long,
            curIsSlab: Boolean,
            curOff: Long,
            len: Long,
        ): Boolean {
            if (len == 0L) return true
            if (!existingIsSlab && !curIsSlab) {
                return existingOff == curOff ||
                    MemorySegment.mismatch(window, existingOff, existingOff + len, window, curOff, curOff + len) < 0L
            }
            val arena = mapArena ?: return false
            if (existingIsSlab && curIsSlab) {
                return arena.equalsRanges(existingOff, curOff, len)
            }
            return if (!existingIsSlab) {
                arena.equalsSegment(curOff, window, existingOff, len)
            } else {
                arena.equalsSegment(existingOff, window, curOff, len)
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
            val frameDepth = frame.frameIndex + 1
            val keyDepth = owner.initialDepth + frameDepth + owner.enclosingTagDepthUpTo(frameDepth)
            val lSeg = lazyKeySeg
            if (lSeg != null && lazyKeyStart >= 0L && lazyKeyEnd > lazyKeyStart) {
                val len = lazyKeyEnd - lazyKeyStart
                if (len <= MAX_PREVIEW_CAPTURE_BYTES.toLong()) {
                    val item = owner.decodePreviewKeySegment(lSeg, lazyKeyStart, len, keyDepth)
                    cachedKeyItem = item
                    return item
                }
                return null
            }
            val sharedPool = owner.sharedComplexKeyPool
            if (hasComplexSpool && sharedPool != null) {
                if (curComplexSpoolLen in 1..MAX_PREVIEW_CAPTURE_BYTES) {
                    val item = sharedPool.decodeKeyWith(owner, curComplexSpoolStart, curComplexSpoolLen.toLong(), keyDepth)
                    cachedKeyItem = item
                    return item
                }
                return null
            }
            val orderSpool = owner.sharedOrderKeySpool
            if (hasOrderSpool && orderSpool != null) {
                if (curOrderLen in 1L..MAX_PREVIEW_CAPTURE_BYTES.toLong() && curOrderStart >= orderSpool.baseOffset) {
                    val relStart = curOrderStart - orderSpool.baseOffset
                    if (relStart + curOrderLen <= orderSpool.size.toLong()) {
                        val item = owner.decodePreviewKeySegment(orderSpool.segment, relStart, curOrderLen, keyDepth)
                        cachedKeyItem = item
                        return item
                    }
                }
                if (curOrderLen > MAX_PREVIEW_CAPTURE_BYTES.toLong()) {
                    return null
                }
            }
            val prefix = keyPreviewPrefix
            if (prefix != null &&
                keyTotalBytes in 1L..MAX_PREVIEW_CAPTURE_BYTES.toLong() &&
                keyTotalBytes == keyPreviewPrefixLen.toLong()
            ) {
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
                KEY_UINT, KEY_NINT, KEY_SIMPLE, KEY_FLOAT -> {
                    val base = formatScalarKey(curKeyKind, curScalarRawBits)
                    if (curKeyHasSingleTag) {
                        formatTaggedKeyPreview(curKeySingleTag.toULong(), base, MAX_KEY_PREVIEW_CHARS)
                    } else {
                        base
                    }
                }
                KEY_TEXT -> {
                    if (curKeyHasSingleTag) {
                        if (hasCompleteOrPreviewableStringBytes(window)) {
                            formatTaggedKeyPreview(
                                curKeySingleTag.toULong(),
                                formatTextKeyPreview(window, MAX_KEY_PREVIEW_CHARS),
                                MAX_KEY_PREVIEW_CHARS,
                            )
                        } else {
                            null
                        }
                    } else {
                        frame.cachedCurrentName?.let { return it }
                        extractExactStringBytesOrNull(window)?.decodeToString()
                    }
                }
                KEY_BYTES -> {
                    if (hasCompleteOrPreviewableStringBytes(window)) {
                        val base = formatBytesKeyPreview(window, MAX_KEY_PREVIEW_CHARS)
                        if (curKeyHasSingleTag) {
                            formatTaggedKeyPreview(curKeySingleTag.toULong(), base, MAX_KEY_PREVIEW_CHARS)
                        } else {
                            base
                        }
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
                    val base = formatScalarKey(curKeyKind, curScalarRawBits)
                    val formatted =
                        if (curKeyHasSingleTag) {
                            formatTaggedKeyPreview(curKeySingleTag.toULong(), base, maxChars = 32)
                        } else {
                            base
                        }
                    sb.append('[').append(formatted).append(']')
                }
                KEY_TEXT -> {
                    if (curKeyHasSingleTag) {
                        val preview = formatTextKeyPreview(window, maxChars = 32)
                        sb.append('[').append(formatTaggedKeyPreview(curKeySingleTag.toULong(), preview, maxChars = 32)).append(']')
                    } else {
                        val ident = resolveSimpleTextIdentOrNull(window)
                        if (ident != null) {
                            sb.append('.').append(ident)
                        } else {
                            sb.append('[').append(formatTextKeyPreview(window, maxChars = 32)).append(']')
                        }
                    }
                }
                KEY_BYTES -> {
                    val base = formatBytesKeyPreview(window, maxChars = 32)
                    val formatted =
                        if (curKeyHasSingleTag) {
                            formatTaggedKeyPreview(curKeySingleTag.toULong(), base, maxChars = 32)
                        } else {
                            base
                        }
                    sb.append('[').append(formatted).append(']')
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
                KEY_UINT, KEY_NINT, KEY_SIMPLE, KEY_FLOAT -> {
                    val base = formatScalarKey(curKeyKind, curScalarRawBits)
                    if (curKeyHasSingleTag) {
                        formatTaggedKeyPreview(curKeySingleTag.toULong(), base, MAX_KEY_PREVIEW_CHARS)
                    } else {
                        base
                    }
                }
                KEY_TEXT -> {
                    val base = formatTextKeyPreview(window, maxChars = MAX_KEY_PREVIEW_CHARS)
                    if (curKeyHasSingleTag && !base.startsWith("key@")) {
                        formatTaggedKeyPreview(curKeySingleTag.toULong(), base, MAX_KEY_PREVIEW_CHARS)
                    } else {
                        base
                    }
                }
                KEY_BYTES -> {
                    val base = formatBytesKeyPreview(window, maxChars = MAX_KEY_PREVIEW_CHARS)
                    if (curKeyHasSingleTag && !base.startsWith("key@")) {
                        formatTaggedKeyPreview(curKeySingleTag.toULong(), base, MAX_KEY_PREVIEW_CHARS)
                    } else {
                        base
                    }
                }
                KEY_COMPLEX -> {
                    tryDecodeComplexItemSafe(window)?.let { return previewCborItem(it) }
                    "key@$keyStartOffset(${keyTotalBytes}B)"
                }
                else -> "key@$keyStartOffset(${keyTotalBytes}B)"
            }

        private fun hasReadableSliceKeySpan(
            window: MemorySegment,
            total: Long,
        ): Boolean = curStrInSlice && curStrOffset >= 0L && window.byteSize() - curStrOffset >= total

        private fun hasCompleteOrPreviewableStringBytes(window: MemorySegment): Boolean {
            val total = curStrTotalBytes
            if (total == 0L) return true
            if (hasReadableSliceKeySpan(window, total)) return true
            if (curStrInArena && mapArena != null) return true
            if (lazyPayloadSeg != null) return true
            return keyPreviewPrefix != null && total == keyPreviewPrefixLen.toLong()
        }

        fun copyActiveTextKeyPrefixInto(
            window: MemorySegment,
            dst: ByteArray,
            expectedLen: Int,
        ): Boolean {
            if (expectedLen == 0) return true
            if (curKeyKind != KEY_TEXT || curKeyHasSingleTag || curStrTotalBytes != expectedLen.toLong()) return false
            if (curStrInSlice) {
                if (!hasReadableSliceKeySpan(window, expectedLen.toLong())) return false
                MemorySegment.copy(window, ValueLayout.JAVA_BYTE, curStrOffset, dst, 0, expectedLen)
                return true
            }
            if (curStrInArena) {
                val arena = mapArena ?: return false
                arena.copyInto(curStrArenaStart, dst, 0, expectedLen)
                return true
            }
            val lpSeg = lazyPayloadSeg
            if (lpSeg != null && lazyPayloadLen == expectedLen.toLong()) {
                MemorySegment.copy(lpSeg, ValueLayout.JAVA_BYTE, lazyPayloadStart, dst, 0, expectedLen)
                return true
            }
            val prefix = keyPreviewPrefix
            if (prefix != null && keyPreviewPrefixLen == expectedLen) {
                prefix.copyInto(dst, 0, 0, expectedLen)
                return true
            }
            return false
        }

        private fun extractExactStringBytesOrNull(window: MemorySegment): ByteArray? {
            val total = curStrTotalBytes
            if (total == 0L) return EMPTY_BYTES
            if (total > MAX_ARRAY_SIZE.toLong()) return null
            val intLen = total.toInt()
            if (hasReadableSliceKeySpan(window, total)) {
                val out = ByteArray(intLen)
                MemorySegment.copy(window, ValueLayout.JAVA_BYTE, curStrOffset, out, 0, intLen)
                return out
            }
            if (curStrInArena) {
                val arena = mapArena ?: return null
                return arena.toByteArray(curStrArenaStart, intLen)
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
            frame.cachedCurrentName?.let { cached ->
                return if (isSimpleAsciiIdent(cached)) cached else null
            }
            val total = curStrTotalBytes
            if (total !in 1L..MAX_KEY_PREVIEW_STRING_CHARS.toLong()) return null
            val intLen = total.toInt()
            if (curStrInArena) {
                val arena = mapArena ?: return null
                val b0 = arena.readByte(curStrArenaStart).toInt() and 0xff
                if (!isAsciiIdentStart(b0)) return null
                for (i in 1 until intLen) {
                    val b = arena.readByte(curStrArenaStart + i.toLong()).toInt() and 0xff
                    if (!isAsciiIdentPart(b)) return null
                }
                val chars = CharArray(intLen) { i -> (arena.readByte(curStrArenaStart + i.toLong()).toInt() and 0xff).toChar() }
                return String(chars)
            }
            val seg: MemorySegment
            val base: Long
            when {
                hasReadableSliceKeySpan(window, total) -> {
                    seg = window
                    base = curStrOffset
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
            if (!curKeyHasSingleTag) {
                frame.cachedCurrentName?.let { cached ->
                    return formatStringSamplePreview(
                        text = if (cached.length <= MAX_KEY_PREVIEW_STRING_CHARS) cached else cached.substring(0, MAX_KEY_PREVIEW_STRING_CHARS),
                        truncated = cached.length > MAX_KEY_PREVIEW_STRING_CHARS,
                        maxChars = maxChars,
                    )
                }
            }
            val total = curStrTotalBytes
            if (total == 0L) return "\"\""
            if (curStrInArena) {
                val arena = mapArena ?: return "key@$keyStartOffset(${total}B)"
                val maxSampleBytes = minOf(total, (MAX_KEY_PREVIEW_STRING_CHARS.toLong() + 1L) * 4L)
                var safeEnd = maxSampleBytes
                if (safeEnd < total) {
                    var back = safeEnd - 1L
                    while (back >= 0L && safeEnd - back <= 4L &&
                        (arena.readByte(curStrArenaStart + back).toInt() and 0xc0) == 0x80
                    ) {
                        back--
                    }
                    if (back >= 0L) {
                        val lead = arena.readByte(curStrArenaStart + back).toInt() and 0xff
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
                val sampleBytes = arena.toByteArray(curStrArenaStart, safeEnd.toInt())
                val decoded = sampleBytes.decodeToString()
                val truncated = decoded.length > MAX_KEY_PREVIEW_STRING_CHARS || safeEnd < total
                val sampleText =
                    if (decoded.length <= MAX_KEY_PREVIEW_STRING_CHARS) decoded else decoded.substring(0, MAX_KEY_PREVIEW_STRING_CHARS)
                return formatStringSamplePreview(sampleText, truncated, maxChars)
            }
            val seg: MemorySegment
            val base: Long
            val availBytes: Long
            when {
                hasReadableSliceKeySpan(window, total) -> {
                    seg = window
                    base = curStrOffset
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
            if (curStrInArena) {
                val arena = mapArena ?: return "key@$keyStartOffset(${total}B)"
                val showCount = minOf(total, MAX_KEY_PREVIEW_BYTES.toLong()).toInt()
                val sb = StringBuilder(2 + showCount * 2 + 4)
                sb.append("h'")
                val digits = HEX_DIGITS
                for (i in 0 until showCount) {
                    val b = arena.readByte(curStrArenaStart + i.toLong()).toInt() and 0xff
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
            val seg: MemorySegment
            val base: Long
            val availBytes: Long
            when {
                hasReadableSliceKeySpan(window, total) -> {
                    seg = window
                    base = curStrOffset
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

    private class CompactionSpool(initialCapacity: Int) {
        var buffer: ByteArray = ByteArray(maxOf(64, initialCapacity))
            private set
        var segment: MemorySegment = MemorySegment.ofArray(buffer)
            private set
        var size: Int = 0
            private set
        var baseOffset: Long = 0L
            private set

        var gapStarts: LongArray = LongArray(8)
            private set
        var gapLens: IntArray = IntArray(8)
            private set
        var gapCount: Int = 0
            private set

        inline val writeOffset: Long
            get() = baseOffset + size

        fun reset() {
            size = 0
            baseOffset = 0L
            gapCount = 0
            if (buffer.size > MAX_RETAINED_ARENA_BYTES) {
                buffer = ByteArray(256)
                segment = MemorySegment.ofArray(buffer)
            }
            if (gapStarts.size > MAX_RETAINED_TABLE_CAPACITY) {
                gapStarts = LongArray(8)
                gapLens = IntArray(8)
            }
        }

        fun truncate(logicalEnd: Long) {
            val newSize = (logicalEnd - baseOffset).toInt()
            if (newSize <= 0) {
                baseOffset = logicalEnd.coerceAtLeast(baseOffset)
                size = 0
                gapCount = 0
            } else if (newSize < size) {
                size = newSize
                while (gapCount > 0 && gapStarts[gapCount - 1] >= logicalEnd) {
                    gapCount--
                }
            }
        }

        fun maybeCompactPrefix(
            minPinnedOffset: Long,
            upcomingBytes: Long,
        ) {
            if (minPinnedOffset <= baseOffset) return
            val drop = minPinnedOffset - baseOffset
            if (drop >= size.toLong()) {
                baseOffset += size.toLong()
                size = 0
                gapCount = 0
                return
            }
            if (drop >= 4096L && (drop * 2L >= size.toLong() || size.toLong() + upcomingBytes > buffer.size.toLong())) {
                val dropInt = drop.toInt()
                System.arraycopy(buffer, dropInt, buffer, 0, size - dropInt)
                size -= dropInt
                baseOffset += dropInt.toLong()
                if (gapCount > 0) {
                    var firstKeep = 0
                    while (firstKeep < gapCount && gapStarts[firstKeep] + gapLens[firstKeep] <= baseOffset) {
                        firstKeep++
                    }
                    if (firstKeep > 0) {
                        val rem = gapCount - firstKeep
                        if (rem > 0) {
                            System.arraycopy(gapStarts, firstKeep, gapStarts, 0, rem)
                            System.arraycopy(gapLens, firstKeep, gapLens, 0, rem)
                        }
                        gapCount = rem
                    }
                }
            }
        }

        fun reserveGapSlot(initialLogicalPos: Long): Int {
            val idx = gapCount
            if (idx == gapStarts.size) {
                val next = gapStarts.size * 2
                gapStarts = gapStarts.copyOf(next)
                gapLens = gapLens.copyOf(next)
            }
            gapStarts[idx] = initialLogicalPos
            gapLens[idx] = 0
            gapCount = idx + 1
            return idx
        }

        fun reserveBytes(count: Int): Long {
            ensureCapacity(size + count)
            val pos = writeOffset
            size += count
            return pos
        }

        fun readByteAt(logicalPos: Long): Byte = buffer[(logicalPos - baseOffset).toInt()]

        fun appendByte(b: Int) {
            ensureCapacity(size + 1)
            buffer[size++] = b.toByte()
        }

        fun appendCborHeader(
            major: Int,
            unsignedBits: Long,
        ): Int {
            ensureCapacity(size + 9)
            val newPos = writeCborHeaderToArray(buffer, size, major, unsignedBits)
            val written = newPos - size
            size = newPos
            return written
        }

        fun appendSegment(
            seg: MemorySegment,
            offset: Long,
            length: Long,
        ) {
            if (length <= 0L) return
            if (size.toLong() + length > MAX_ARRAY_SIZE.toLong()) {
                throw CborException("Captured CBOR key exceeds JVM ByteArray capacity")
            }
            val intLen = length.toInt()
            ensureCapacity(size + intLen)
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset, buffer, size, intLen)
            size += intLen
        }

        fun finishReservedHeader(
            headerLogicalPos: Long,
            reservedBytes: Int,
            gapSlot: Int,
            major: Int,
            unsignedBits: Long,
        ): Int {
            val hdrIdx = (headerLogicalPos - baseOffset).toInt()
            val endHdrIdx = writeCborHeaderToArray(buffer, hdrIdx, major, unsignedBits)
            val hdrLen = endHdrIdx - hdrIdx
            val unused = reservedBytes - hdrLen
            val bodyStartLogical = headerLogicalPos + reservedBytes
            val bodyLen = writeOffset - bodyStartLogical
            if (unused == 0) {
                if (gapSlot == gapCount - 1) gapCount--
                return hdrLen
            }
            if (bodyLen <= 64L && gapSlot == gapCount - 1) {
                val bLen = bodyLen.toInt()
                if (bLen > 0) {
                    System.arraycopy(buffer, hdrIdx + reservedBytes, buffer, endHdrIdx, bLen)
                }
                size = endHdrIdx + bLen
                gapCount--
                return hdrLen
            }
            gapStarts[gapSlot] = headerLogicalPos + hdrLen
            gapLens[gapSlot] = unused
            return hdrLen
        }

        fun finishBignumAsInteger(
            headerLogicalPos: Long,
            gapSlot: Int,
            major: Int,
            unsignedBits: Long,
        ): Int {
            val hdrIdx = (headerLogicalPos - baseOffset).toInt()
            val endHdrIdx = writeCborHeaderToArray(buffer, hdrIdx, major, unsignedBits)
            size = endHdrIdx
            if (gapSlot == gapCount - 1) {
                gapCount--
            } else {
                gapCount = gapSlot
            }
            return endHdrIdx - hdrIdx
        }

        fun finishBignumHeader(
            headerLogicalPos: Long,
            gapSlot: Int,
            bignumTag: ULong,
            sigLen: Long,
        ): Int {
            val hdrIdx = (headerLogicalPos - baseOffset).toInt()
            buffer[hdrIdx] = (if (bignumTag == 3uL) 0xc3 else 0xc2).toByte()
            val endHdrIdx = writeCborHeaderToArray(buffer, hdrIdx + 1, 2, sigLen)
            val totalHdrLen = endHdrIdx - hdrIdx
            val unused = 10 - totalHdrLen
            if (unused == 0) {
                if (gapSlot == gapCount - 1) gapCount--
                return totalHdrLen
            }
            if (sigLen <= 64L && gapSlot == gapCount - 1) {
                val sLen = sigLen.toInt()
                System.arraycopy(buffer, hdrIdx + 10, buffer, endHdrIdx, sLen)
                size = endHdrIdx + sLen
                gapCount--
                return totalHdrLen
            }
            gapStarts[gapSlot] = headerLogicalPos + totalHdrLen
            gapLens[gapSlot] = unused
            return totalHdrLen
        }

        fun firstGapIndexAtOrAfter(logicalStart: Long): Int {
            var lo = 0
            var hi = gapCount - 1
            var ans = gapCount
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val gapEnd = gapStarts[mid] + gapLens[mid]
                if (gapEnd > logicalStart) {
                    ans = mid
                    hi = mid - 1
                } else {
                    lo = mid + 1
                }
            }
            return ans
        }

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
            segment = MemorySegment.ofArray(buffer)
        }
    }

    private class StreamingKeyCanonicalizer {
        var isMaterialized: Boolean = false
            private set
        var cleanBaseWinPos: Long = 0L
            private set
        var outermostMapIndex: Int = 0
            private set
        var logicalBytesWritten: Long = 0L
            private set

        private var spool: CompactionSpool? = null
        private var pendingTags = LongArray(8)
        private var pendingTagCount: Int = 0
        private val framePool = ArrayList<CanonFrame>(4)
        private var stackDepth: Int = 0

        fun currentStackDepth(): Int = stackDepth

        fun currentRawOffset(): Long = spool?.writeOffset ?: 0L

        fun beginLazyInWindow(
            winPos: Long,
            mapIndex: Int,
        ) {
            isMaterialized = false
            cleanBaseWinPos = winPos
            outermostMapIndex = mapIndex
            logicalBytesWritten = 0L
            spool = null
            pendingTagCount = 0
            stackDepth = 0
        }

        fun beginActiveOnSpool(target: CompactionSpool) {
            isMaterialized = true
            cleanBaseWinPos = 0L
            outermostMapIndex = 0
            logicalBytesWritten = 0L
            spool = target
            pendingTagCount = 0
            stackDepth = 0
        }

        fun activateMaterializedFromCleanSlice(
            target: CompactionSpool,
            copiedCleanBytes: Long,
        ) {
            isMaterialized = true
            spool = target
            logicalBytesWritten = copiedCleanBytes
            pendingTagCount = 0
            stackDepth = 0
        }

        fun seedOpenDefiniteContainer(major: Int) {
            pushFrame(if (major == 4) KIND_DEF_ARRAY else KIND_DEF_MAP, major)
        }

        fun truncateTo(mark: Int) {
            if (mark in 0..stackDepth) {
                stackDepth = mark
            }
            pendingTagCount = 0
        }

        fun reset() {
            isMaterialized = false
            cleanBaseWinPos = 0L
            outermostMapIndex = 0
            logicalBytesWritten = 0L
            spool = null
            pendingTagCount = 0
            stackDepth = 0
            if (framePool.size > MAX_RETAINED_TABLE_CAPACITY) {
                framePool.subList(16, framePool.size).clear()
                framePool.trimToSize()
            }
        }

        fun onTag(uTag: ULong) {
            if (pendingTagCount == pendingTags.size) {
                pendingTags = pendingTags.copyOf(pendingTags.size * 2)
            }
            pendingTags[pendingTagCount++] = uTag.toLong()
        }

        private fun flushPendingTags(count: Int) {
            val out = spool!!
            for (i in 0 until count) {
                logicalBytesWritten += out.appendCborHeader(6, pendingTags[i])
            }
        }

        fun onInteger(
            major: Int,
            uArg: ULong,
        ) {
            if (pendingTagCount > 0) {
                flushPendingTags(pendingTagCount)
                pendingTagCount = 0
            }
            logicalBytesWritten += spool!!.appendCborHeader(major, uArg.toLong())
            completeChildInParent()
        }

        fun onSimple(uArg: ULong) {
            if (pendingTagCount > 0) {
                flushPendingTags(pendingTagCount)
                pendingTagCount = 0
            }
            val out = spool!!
            val u = uArg.toInt() and 0xff
            if (u < 24) {
                out.appendByte(0xe0 or u)
                logicalBytesWritten += 1L
            } else {
                out.appendByte(0xf8)
                out.appendByte(u)
                logicalBytesWritten += 2L
            }
            completeChildInParent()
        }

        fun onFloat(v: Double) {
            if (pendingTagCount > 0) {
                flushPendingTags(pendingTagCount)
                pendingTagCount = 0
            }
            val out = spool!!
            if (v.isNaN()) {
                out.appendByte(0xf9)
                out.appendByte(0x7e)
                out.appendByte(0x00)
                logicalBytesWritten += 3L
                completeChildInParent()
                return
            }
            val rawBits = v.toRawBits()
            if ((rawBits and Long.MAX_VALUE) == 0L) {
                out.appendByte(0xf9)
                out.appendByte(0x00)
                out.appendByte(0x00)
                logicalBytesWritten += 3L
                completeChildInParent()
                return
            }
            val half = doubleToHalfBits(v)
            if (halfBitsToDouble(half).toRawBits() == rawBits) {
                val h = half and 0xffff
                out.appendByte(0xf9)
                out.appendByte(h ushr 8)
                out.appendByte(h)
                logicalBytesWritten += 3L
                completeChildInParent()
                return
            }
            val single = v.toFloat()
            if (single.toDouble().toRawBits() == rawBits) {
                val sBits = single.toRawBits()
                out.appendByte(0xfa)
                out.appendByte(sBits ushr 24)
                out.appendByte(sBits ushr 16)
                out.appendByte(sBits ushr 8)
                out.appendByte(sBits)
                logicalBytesWritten += 5L
                completeChildInParent()
                return
            }
            out.appendByte(0xfb)
            for (shift in 56 downTo 0 step 8) {
                out.appendByte((rawBits ushr shift).toInt())
            }
            logicalBytesWritten += 9L
            completeChildInParent()
        }

        fun onStartDefiniteString(
            major: Int,
            declaredLen: Long,
        ) {
            if (stackDepth > 0) {
                val top = framePool[stackDepth - 1]
                if (top.kind == KIND_INDEF_STRING || top.kind == KIND_INDEF_BIGNUM) {
                    top.inChunk = true
                    return
                }
            }
            val out = spool!!
            if (major == 2 && pendingTagCount > 0) {
                val inner = pendingTags[pendingTagCount - 1].toULong()
                if (inner == 2uL || inner == 3uL) {
                    if (pendingTagCount > 1) {
                        flushPendingTags(pendingTagCount - 1)
                    }
                    pendingTagCount = 0
                    val f = pushFrame(KIND_DEF_BIGNUM, 2)
                    f.bignumTag = inner
                    f.gapSlot = out.reserveGapSlot(out.writeOffset)
                    f.headerPos = out.reserveBytes(10)
                    f.inLeadingZeros = true
                    f.leadingZeros = 0L
                    f.totalLen = 0L
                    return
                }
            }
            if (pendingTagCount > 0) {
                flushPendingTags(pendingTagCount)
                pendingTagCount = 0
            }
            logicalBytesWritten += out.appendCborHeader(major, declaredLen)
            pushFrame(KIND_DEF_STRING, major)
        }

        fun onStartIndefiniteString(major: Int) {
            val out = spool!!
            if (major == 2 && pendingTagCount > 0) {
                val inner = pendingTags[pendingTagCount - 1].toULong()
                if (inner == 2uL || inner == 3uL) {
                    if (pendingTagCount > 1) {
                        flushPendingTags(pendingTagCount - 1)
                    }
                    pendingTagCount = 0
                    val f = pushFrame(KIND_INDEF_BIGNUM, 2)
                    f.bignumTag = inner
                    f.gapSlot = out.reserveGapSlot(out.writeOffset)
                    f.headerPos = out.reserveBytes(10)
                    f.inLeadingZeros = true
                    f.leadingZeros = 0L
                    f.totalLen = 0L
                    return
                }
            }
            if (pendingTagCount > 0) {
                flushPendingTags(pendingTagCount)
                pendingTagCount = 0
            }
            val f = pushFrame(KIND_INDEF_STRING, major)
            f.gapSlot = out.reserveGapSlot(out.writeOffset)
            f.headerPos = out.reserveBytes(9)
            f.totalLen = 0L
        }

        fun onStringPayload(
            seg: MemorySegment,
            offset: Long,
            length: Long,
        ) {
            if (length <= 0L || stackDepth == 0) return
            val top = framePool[stackDepth - 1]
            val out = spool!!
            if (top.kind == KIND_DEF_BIGNUM || top.kind == KIND_INDEF_BIGNUM) {
                top.totalLen += length
                var pos = offset
                val end = offset + length
                if (top.inLeadingZeros) {
                    while (pos < end && seg.get(ValueLayout.JAVA_BYTE, pos) == 0.toByte()) {
                        pos++
                    }
                    top.leadingZeros += (pos - offset)
                    if (pos == end) return
                    top.inLeadingZeros = false
                }
                out.appendSegment(seg, pos, end - pos)
                return
            }
            out.appendSegment(seg, offset, length)
            top.totalLen += length
            logicalBytesWritten += length
        }

        fun onEndDefiniteString() {
            if (stackDepth == 0) return
            val top = framePool[stackDepth - 1]
            if ((top.kind == KIND_INDEF_STRING || top.kind == KIND_INDEF_BIGNUM) && top.inChunk) {
                top.inChunk = false
                return
            }
            stackDepth--
            if (top.kind == KIND_DEF_BIGNUM) {
                finishBignumFrame(top)
            } else {
                completeChildInParent()
            }
        }

        fun onEndIndefiniteString() {
            if (stackDepth == 0) return
            val top = framePool[--stackDepth]
            if (top.kind == KIND_INDEF_BIGNUM) {
                finishBignumFrame(top)
            } else {
                val hdrLen =
                    spool!!.finishReservedHeader(
                        headerLogicalPos = top.headerPos,
                        reservedBytes = 9,
                        gapSlot = top.gapSlot,
                        major = top.major,
                        unsignedBits = top.totalLen,
                    )
                logicalBytesWritten += hdrLen
                completeChildInParent()
            }
        }

        private fun finishBignumFrame(top: CanonFrame) {
            val out = spool!!
            val sigLen = top.totalLen - top.leadingZeros
            if (sigLen <= 8L) {
                var u = 0uL
                val sigStart = top.headerPos + 10L
                for (i in 0 until sigLen.toInt()) {
                    val b = out.readByteAt(sigStart + i).toInt() and 0xff
                    u = (u shl 8) or b.toULong()
                }
                val intMajor = if (top.bignumTag == 3uL) 1 else 0
                val intHdrLen = out.finishBignumAsInteger(top.headerPos, top.gapSlot, intMajor, u.toLong())
                logicalBytesWritten += intHdrLen
            } else {
                val totalHdrLen = out.finishBignumHeader(top.headerPos, top.gapSlot, top.bignumTag, sigLen)
                logicalBytesWritten += totalHdrLen + sigLen
            }
            completeChildInParent()
        }

        fun onStartContainer(
            major: Int,
            indefinite: Boolean,
            declaredLen: Long,
        ) {
            if (pendingTagCount > 0) {
                flushPendingTags(pendingTagCount)
                pendingTagCount = 0
            }
            val out = spool!!
            if (!indefinite) {
                logicalBytesWritten += out.appendCborHeader(major, declaredLen)
                pushFrame(if (major == 4) KIND_DEF_ARRAY else KIND_DEF_MAP, major)
            } else {
                val f = pushFrame(if (major == 4) KIND_INDEF_ARRAY else KIND_INDEF_MAP, major)
                f.gapSlot = out.reserveGapSlot(out.writeOffset)
                f.headerPos = out.reserveBytes(9)
                f.count = 0L
                f.inMapValue = false
            }
        }

        fun onEndContainer() {
            if (stackDepth == 0) return
            val top = framePool[--stackDepth]
            if (top.kind == KIND_INDEF_ARRAY || top.kind == KIND_INDEF_MAP) {
                val hdrLen =
                    spool!!.finishReservedHeader(
                        headerLogicalPos = top.headerPos,
                        reservedBytes = 9,
                        gapSlot = top.gapSlot,
                        major = top.major,
                        unsignedBits = top.count,
                    )
                logicalBytesWritten += hdrLen
            }
            completeChildInParent()
        }

        private fun completeChildInParent() {
            if (stackDepth == 0) return
            val parent = framePool[stackDepth - 1]
            if (parent.kind == KIND_INDEF_ARRAY) {
                parent.count++
            } else if (parent.kind == KIND_INDEF_MAP) {
                if (!parent.inMapValue) {
                    parent.inMapValue = true
                } else {
                    parent.inMapValue = false
                    parent.count++
                }
            }
        }

        private fun pushFrame(
            kind: Int,
            major: Int,
        ): CanonFrame {
            val idx = stackDepth
            val f =
                if (idx < framePool.size) {
                    framePool[idx]
                } else {
                    CanonFrame().also { framePool.add(it) }
                }
            f.kind = kind
            f.major = major
            f.inChunk = false
            f.inLeadingZeros = false
            f.inMapValue = false
            f.bignumTag = 0uL
            f.headerPos = 0L
            f.gapSlot = -1
            f.leadingZeros = 0L
            f.totalLen = 0L
            f.count = 0L
            stackDepth = idx + 1
            return f
        }

        private class CanonFrame {
            var kind: Int = 0
            var major: Int = 0
            var inChunk: Boolean = false
            var inLeadingZeros: Boolean = false
            var inMapValue: Boolean = false
            var bignumTag: ULong = 0uL
            var headerPos: Long = 0L
            var gapSlot: Int = -1
            var leadingZeros: Long = 0L
            var totalLen: Long = 0L
            var count: Long = 0L
        }

        companion object {
            private const val KIND_DEF_STRING = 1
            private const val KIND_INDEF_STRING = 2
            private const val KIND_DEF_BIGNUM = 3
            private const val KIND_INDEF_BIGNUM = 4
            private const val KIND_DEF_ARRAY = 5
            private const val KIND_INDEF_ARRAY = 6
            private const val KIND_DEF_MAP = 7
            private const val KIND_INDEF_MAP = 8
        }
    }

    private fun compareCanonicalKeySpans(
        window: MemorySegment,
        canonSpool: CompactionSpool?,
        leftInSpool: Boolean,
        leftRawStart: Long,
        leftRawEnd: Long,
        leftLogicalLen: Long,
        rightInSpool: Boolean,
        rightRawStart: Long,
        rightRawEnd: Long,
        rightLogicalLen: Long,
        order: CanonicalSortOrder,
    ): Int {
        if (order == CanonicalSortOrder.LENGTH_FIRST && leftLogicalLen != rightLogicalLen) {
            return leftLogicalLen.compareTo(rightLogicalLen)
        }
        val leftHasGaps = leftInSpool && (leftRawEnd - leftRawStart) != leftLogicalLen
        val rightHasGaps = rightInSpool && (rightRawEnd - rightRawStart) != rightLogicalLen
        if (!leftHasGaps && !rightHasGaps) {
            val leftSeg: MemorySegment
            val lStart: Long
            val lEnd: Long
            if (leftInSpool) {
                val sp = canonSpool!!
                leftSeg = sp.segment
                lStart = leftRawStart - sp.baseOffset
                lEnd = leftRawEnd - sp.baseOffset
            } else {
                leftSeg = window
                lStart = leftRawStart
                lEnd = leftRawEnd
            }
            val rightSeg: MemorySegment
            val rStart: Long
            val rEnd: Long
            if (rightInSpool) {
                val sp = canonSpool!!
                rightSeg = sp.segment
                rStart = rightRawStart - sp.baseOffset
                rEnd = rightRawEnd - sp.baseOffset
            } else {
                rightSeg = window
                rStart = rightRawStart
                rEnd = rightRawEnd
            }
            return compareEncodedSlices(leftSeg, lStart, lEnd, rightSeg, rStart, rEnd, order)
        }

        val sp = canonSpool!!
        val spoolSeg = sp.segment
        val base = sp.baseOffset
        val gapStarts = sp.gapStarts
        val gapLens = sp.gapLens
        val gapCount = sp.gapCount

        var lCur = leftRawStart
        var lGapIdx = if (leftHasGaps) sp.firstGapIndexAtOrAfter(leftRawStart) else gapCount
        var rCur = rightRawStart
        var rGapIdx = if (rightHasGaps) sp.firstGapIndexAtOrAfter(rightRawStart) else gapCount

        while (true) {
            if (leftHasGaps) {
                while (lGapIdx < gapCount) {
                    val gs = gapStarts[lGapIdx]
                    val gl = gapLens[lGapIdx]
                    if (gl == 0 || gs + gl <= lCur) {
                        lGapIdx++
                    } else if (gs <= lCur) {
                        lCur = gs + gl
                        lGapIdx++
                    } else {
                        break
                    }
                }
            }
            if (rightHasGaps) {
                while (rGapIdx < gapCount) {
                    val gs = gapStarts[rGapIdx]
                    val gl = gapLens[rGapIdx]
                    if (gl == 0 || gs + gl <= rCur) {
                        rGapIdx++
                    } else if (gs <= rCur) {
                        rCur = gs + gl
                        rGapIdx++
                    } else {
                        break
                    }
                }
            }

            val lLim =
                if (leftHasGaps && lGapIdx < gapCount) {
                    minOf(leftRawEnd, gapStarts[lGapIdx])
                } else {
                    leftRawEnd
                }
            val rLim =
                if (rightHasGaps && rGapIdx < gapCount) {
                    minOf(rightRawEnd, gapStarts[rGapIdx])
                } else {
                    rightRawEnd
                }

            val lAvail = lLim - lCur
            val rAvail = rLim - rCur
            if (lAvail <= 0L || rAvail <= 0L) {
                return leftLogicalLen.compareTo(rightLogicalLen)
            }

            val step = minOf(lAvail, rAvail)
            val lSeg = if (leftInSpool) spoolSeg else window
            val lOff = if (leftInSpool) lCur - base else lCur
            val rSeg = if (rightInSpool) spoolSeg else window
            val rOff = if (rightInSpool) rCur - base else rCur

            val mm = MemorySegment.mismatch(lSeg, lOff, lOff + step, rSeg, rOff, rOff + step)
            if (mm >= 0L) {
                val a = lSeg.get(ValueLayout.JAVA_BYTE, lOff + mm).toInt() and 0xff
                val b = rSeg.get(ValueLayout.JAVA_BYTE, rOff + mm).toInt() and 0xff
                return a.compareTo(b)
            }
            lCur += step
            rCur += step
        }
    }

    private class KeySlabPool(private val maxRetainedSlabs: Int) {
        private var slabs: Array<ByteArray?> = arrayOfNulls(8)
        var size: Long = 0L
            private set

        fun reset() {
            val usedSlabs = ((size + SLAB_MASK.toLong()) ushr SLAB_SHIFT).toInt()
            val limit = minOf(usedSlabs, slabs.size)
            for (i in maxRetainedSlabs until limit) {
                slabs[i] = null
            }
            size = 0L
        }

        fun truncate(newSize: Long) {
            if (newSize in 0L until size) {
                size = newSize
            }
        }

        private fun slabAt(slabIdx: Int): ByteArray {
            if (slabIdx >= slabs.size) {
                slabs = slabs.copyOf(maxOf(slabs.size * 2, slabIdx + 1))
            }
            return slabs[slabIdx] ?: ByteArray(SLAB_SIZE).also { slabs[slabIdx] = it }
        }

        fun append(
            src: ByteArray,
            offset: Int,
            length: Int,
        ) {
            var rem = length
            var srcPos = offset
            while (rem > 0) {
                val slabIdx = (size ushr SLAB_SHIFT).toInt()
                val offInSlab = size.toInt() and SLAB_MASK
                val step = minOf(rem, SLAB_SIZE - offInSlab)
                src.copyInto(slabAt(slabIdx), offInSlab, srcPos, srcPos + step)
                srcPos += step
                size += step.toLong()
                rem -= step
            }
        }

        fun appendSegment(
            seg: MemorySegment,
            offset: Long,
            length: Long,
        ) {
            var rem = length
            var curOff = offset
            while (rem > 0L) {
                val slabIdx = (size ushr SLAB_SHIFT).toInt()
                val offInSlab = size.toInt() and SLAB_MASK
                val step = minOf(rem, (SLAB_SIZE - offInSlab).toLong()).toInt()
                MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, curOff, slabAt(slabIdx), offInSlab, step)
                curOff += step.toLong()
                size += step.toLong()
                rem -= step.toLong()
            }
        }

        fun readByte(pos: Long): Byte = slabs[(pos ushr SLAB_SHIFT).toInt()]!![pos.toInt() and SLAB_MASK]

        fun equalsRanges(
            offA: Long,
            offB: Long,
            len: Long,
        ): Boolean {
            if (len == 0L || offA == offB) return true
            val offInA = offA.toInt() and SLAB_MASK
            val offInB = offB.toInt() and SLAB_MASK
            if (offInA.toLong() + len <= SLAB_SIZE.toLong() && offInB.toLong() + len <= SLAB_SIZE.toLong()) {
                val intLen = len.toInt()
                return Arrays.mismatch(
                    slabs[(offA ushr SLAB_SHIFT).toInt()]!!,
                    offInA,
                    offInA + intLen,
                    slabs[(offB ushr SLAB_SHIFT).toInt()]!!,
                    offInB,
                    offInB + intLen,
                ) < 0
            }
            var curA = offA
            var curB = offB
            var rem = len
            while (rem > 0L) {
                val oa = curA.toInt() and SLAB_MASK
                val ob = curB.toInt() and SLAB_MASK
                val step = minOf(rem, minOf((SLAB_SIZE - oa).toLong(), (SLAB_SIZE - ob).toLong())).toInt()
                if (Arrays.mismatch(
                        slabs[(curA ushr SLAB_SHIFT).toInt()]!!,
                        oa,
                        oa + step,
                        slabs[(curB ushr SLAB_SHIFT).toInt()]!!,
                        ob,
                        ob + step,
                    ) >= 0
                ) {
                    return false
                }
                curA += step.toLong()
                curB += step.toLong()
                rem -= step.toLong()
            }
            return true
        }

        fun equalsSegment(
            slabOff: Long,
            seg: MemorySegment,
            segOff: Long,
            len: Long,
        ): Boolean {
            if (len == 0L) return true
            val offInSlab = slabOff.toInt() and SLAB_MASK
            if (offInSlab.toLong() + len <= SLAB_SIZE.toLong()) {
                return equalsByteArrayAndSegment(
                    slabs[(slabOff ushr SLAB_SHIFT).toInt()]!!,
                    offInSlab,
                    seg,
                    segOff,
                    len.toInt(),
                )
            }
            var curSlab = slabOff
            var curSeg = segOff
            var rem = len
            while (rem > 0L) {
                val oa = curSlab.toInt() and SLAB_MASK
                val step = minOf(rem, (SLAB_SIZE - oa).toLong()).toInt()
                if (!equalsByteArrayAndSegment(slabs[(curSlab ushr SLAB_SHIFT).toInt()]!!, oa, seg, curSeg, step)) {
                    return false
                }
                curSlab += step.toLong()
                curSeg += step.toLong()
                rem -= step.toLong()
            }
            return true
        }

        fun copyInto(
            start: Long,
            dst: ByteArray,
            dstOffset: Int,
            len: Int,
        ) {
            if (len <= 0) return
            var cur = start
            var outPos = dstOffset
            var rem = len
            while (rem > 0) {
                val offInSlab = cur.toInt() and SLAB_MASK
                val step = minOf(rem, SLAB_SIZE - offInSlab)
                slabs[(cur ushr SLAB_SHIFT).toInt()]!!.copyInto(dst, outPos, offInSlab, offInSlab + step)
                cur += step.toLong()
                outPos += step
                rem -= step
            }
        }

        fun toByteArray(
            start: Long,
            len: Int,
        ): ByteArray {
            if (len <= 0) return EMPTY_BYTES
            val out = ByteArray(len)
            copyInto(start, out, 0, len)
            return out
        }

        fun decodeKeyWith(
            owner: CborParser,
            start: Long,
            len: Long,
            keyDepth: Int,
        ): CborDataItem {
            val offInSlab = start.toInt() and SLAB_MASK
            if (offInSlab.toLong() + len <= SLAB_SIZE.toLong()) {
                return owner.decodePreviewKeySegment(
                    MemorySegment.ofArray(slabs[(start ushr SLAB_SHIFT).toInt()]!!),
                    offInSlab.toLong(),
                    len,
                    keyDepth,
                )
            }
            if (len > MAX_ARRAY_SIZE.toLong()) {
                throw CborException("Captured CBOR key exceeds JVM ByteArray capacity")
            }
            val bytes = toByteArray(start, len.toInt())
            return owner.decodePreviewKeySegment(MemorySegment.ofArray(bytes), 0L, len, keyDepth)
        }

        companion object {
            const val SLAB_SHIFT: Int = 14
            const val SLAB_SIZE: Int = 1 shl SLAB_SHIFT
            const val SLAB_MASK: Int = SLAB_SIZE - 1
        }
    }

    private class WireSlabPager {
        var baseStreamOffset: Long = 0L
            private set

        private var slabs: Array<MemorySegment?> = arrayOfNulls(8)
        private var slabArrays: Array<ByteArray?> = arrayOfNulls(8)
        private var slabBaseOffsets: IntArray = IntArray(8)
        private var slabRelStarts: LongArray = LongArray(8)
        private var slabCount: Int = 0

        var lastWire: Any = PAGER_EMPTY_SEGMENT
            private set
        var lastWireOffset: Int = 0
            private set
        var lastWireLength: Int = -1
            private set

        private var windowAnchorPos: Long = 0L
        private var windowAnchorRelOffset: Long = 0L
        private var copiedRelBytes: Long = 0L

        private var carrySlab: MemorySegment? = null
        private var carryArray: ByteArray? = null
        private var carryBaseOffset: Int = 0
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
                slabArrays[0] = carryArray
                slabBaseOffsets[0] = carryBaseOffset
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
                slabArrays[0] = carryArray
                slabBaseOffsets[0] = carryBaseOffset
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

        fun sliceCompact(
            window: MemorySegment,
            windowPos: Long,
            windowLen: Long,
            relStart: Long,
            relEnd: Long,
        ) {
            if (relEnd <= relStart) {
                lastWire = PAGER_EMPTY_SEGMENT
                lastWireOffset = 0
                lastWireLength = -1
                return
            }
            ensureCopied(window, windowPos, windowLen, allowPrefetch = true)
            sliceCompactAlreadyCopied(relStart, relEnd)
        }

        fun sliceCompactAlreadyCopied(
            relStart: Long,
            relEnd: Long,
        ) {
            val byteLen = relEnd - relStart
            if (byteLen <= 0L) {
                lastWire = PAGER_EMPTY_SEGMENT
                lastWireOffset = 0
                lastWireLength = -1
                return
            }
            val lastIdx = slabCount - 1
            val lastStart = slabRelStarts[lastIdx]
            if (relStart >= lastStart) {
                val off = relStart - lastStart
                val arr = slabArrays[lastIdx]
                if (arr != null) {
                    lastWire = arr
                    lastWireOffset = slabBaseOffsets[lastIdx] + off.toInt()
                    lastWireLength = byteLen.toInt()
                } else if (off <= Int.MAX_VALUE.toLong() && byteLen <= Int.MAX_VALUE.toLong()) {
                    lastWire = slabs[lastIdx]!!
                    lastWireOffset = off.toInt()
                    lastWireLength = byteLen.toInt()
                } else {
                    lastWire = slabs[lastIdx]!!.asSlice(off, byteLen)
                    lastWireOffset = 0
                    lastWireLength = -1
                }
                return
            }
            val startIdx = findSlabIndex(relStart)
            val firstSlab = slabs[startIdx]!!
            val firstSlabStart = slabRelStarts[startIdx]
            val offsetInFirst = relStart - firstSlabStart
            val firstPartLen = firstSlab.byteSize() - offsetInFirst
            if (byteLen <= firstPartLen) {
                val arr = slabArrays[startIdx]
                if (arr != null) {
                    lastWire = arr
                    lastWireOffset = slabBaseOffsets[startIdx] + offsetInFirst.toInt()
                    lastWireLength = byteLen.toInt()
                } else if (offsetInFirst <= Int.MAX_VALUE.toLong() && byteLen <= Int.MAX_VALUE.toLong()) {
                    lastWire = firstSlab
                    lastWireOffset = offsetInFirst.toInt()
                    lastWireLength = byteLen.toInt()
                } else {
                    lastWire = firstSlab.asSlice(offsetInFirst, byteLen)
                    lastWireOffset = 0
                    lastWireLength = -1
                }
                return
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
            lastWire =
                MultiSlabSlice(
                    segments = segs,
                    byteLength = byteLen,
                    firstByte = firstByte,
                )
            lastWireOffset = 0
            lastWireLength = -1
        }

        private var slabHashHeads: IntArray? = null
        private var slabHashNext: IntArray? = null

        fun prepareSlabLookupIndex() {
            val n = slabCount
            if (n <= 8) {
                slabHashHeads = null
                slabHashNext = null
                return
            }
            var cap = 16
            while (cap < n * 2) cap = cap shl 1
            val mask = cap - 1
            val heads = IntArray(cap) { -1 }
            val next = IntArray(n) { -1 }
            val arrays = slabArrays
            for (i in n - 1 downTo 0) {
                val arr = arrays[i] ?: continue
                val h = System.identityHashCode(arr) * -0x61c88647
                val slot = (h xor (h ushr 16)) and mask
                next[i] = heads[slot]
                heads[slot] = i
            }
            slabHashHeads = heads
            slabHashNext = next
        }

        fun compactRangeAlreadyCopied(
            relStart: Long,
            relEnd: Long,
        ): Any {
            val totalLen = relEnd - relStart
            if (totalLen <= 0L) return ByteArray(0)
            val startIdx =
                if (relStart >= slabRelStarts[slabCount - 1]) {
                    slabCount - 1
                } else {
                    findSlabIndex(relStart)
                }
            if (totalLen <= MAX_HEAP_SLICE_BYTES) {
                val out = ByteArray(totalLen.toInt())
                var rem = totalLen
                var idx = startIdx
                var offInSlab = relStart - slabRelStarts[idx]
                var dstPos = 0
                while (rem > 0L) {
                    val seg = slabs[idx]!!
                    val step = minOf(rem, seg.byteSize() - offInSlab)
                    val stepInt = step.toInt()
                    if (stepInt > 0) {
                        val arr = slabArrays[idx]
                        if (arr != null) {
                            System.arraycopy(arr, slabBaseOffsets[idx] + offInSlab.toInt(), out, dstPos, stepInt)
                        } else {
                            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offInSlab, out, dstPos, stepInt)
                        }
                        dstPos += stepInt
                    }
                    rem -= step
                    idx++
                    offInSlab = 0L
                }
                return out
            }
            val outSeg = Arena.ofAuto().allocate(totalLen)
            var rem = totalLen
            var idx = startIdx
            var offInSlab = relStart - slabRelStarts[idx]
            var dstPos = 0L
            while (rem > 0L) {
                val seg = slabs[idx]!!
                val step = minOf(rem, seg.byteSize() - offInSlab)
                if (step > 0L) {
                    MemorySegment.copy(seg, offInSlab, outSeg, dstPos, step)
                    dstPos += step
                }
                rem -= step
                idx++
                offInSlab = 0L
            }
            return outSeg
        }

        fun resolveNodeRelStart(
            node: CborDataItem,
            raw: Any,
            fallbackRelStart: Long,
        ): Long {
            when (raw) {
                is ByteArray -> {
                    val idx = findSlabByHeapArray(raw)
                    if (idx < 0) return -1L
                    return slabRelStarts[idx] + (node.rawWireOffset() - slabBaseOffsets[idx]).toLong()
                }
                is MultiSlabSlice -> {
                    val firstSeg = raw.segments[0]
                    if (!firstSeg.isNative) {
                        val hb = firstSeg.heapBase().orElse(null) as? ByteArray ?: return -1L
                        val idx = findSlabByHeapArray(hb)
                        if (idx < 0) return -1L
                        return slabRelStarts[idx] + (firstSeg.address() - slabBaseOffsets[idx].toLong())
                    }
                    val idx = findNativeSlabByAddress(firstSeg.address())
                    if (idx < 0) return -1L
                    return slabRelStarts[idx] + (firstSeg.address() - slabs[idx]!!.address())
                }
                is MemorySegment -> {
                    if (raw === PAGER_EMPTY_SEGMENT) return fallbackRelStart
                    val segOff = node.rawWireOffset().toLong()
                    val addr = raw.address() + segOff
                    if (!raw.isNative) {
                        val hb = raw.heapBase().orElse(null) as? ByteArray ?: return -1L
                        val idx = findSlabByHeapArray(hb)
                        if (idx < 0) return -1L
                        return slabRelStarts[idx] + (addr - slabBaseOffsets[idx].toLong())
                    }
                    val idx = findNativeSlabByAddress(addr)
                    if (idx < 0) return -1L
                    return slabRelStarts[idx] + (addr - slabs[idx]!!.address())
                }
                else -> return -1L
            }
        }

        fun resolveNodeByteLength(
            node: CborDataItem,
            raw: Any,
        ): Long =
            when (raw) {
                is ByteArray -> node.rawWireLength().toLong()
                is MultiSlabSlice -> raw.byteLength
                is MemorySegment -> {
                    val wLen = node.rawWireLength()
                    if (wLen >= 0) wLen.toLong() else raw.byteSize()
                }
                else -> 0L
            }

        private fun findSlabByHeapArray(arr: ByteArray): Int {
            val heads = slabHashHeads
            val arrays = slabArrays
            if (heads != null) {
                val next = slabHashNext!!
                val h = System.identityHashCode(arr) * -0x61c88647
                var i = heads[(h xor (h ushr 16)) and (heads.size - 1)]
                while (i >= 0) {
                    if (arrays[i] === arr) return i
                    i = next[i]
                }
                return -1
            }
            val n = slabCount
            for (i in n - 1 downTo 0) {
                if (arrays[i] === arr) return i
            }
            return -1
        }

        private fun findNativeSlabByAddress(addr: Long): Int {
            val arrays = slabArrays
            val segs = slabs
            val n = slabCount
            for (i in n - 1 downTo 0) {
                if (arrays[i] == null) {
                    val seg = segs[i]!!
                    val base = seg.address()
                    if (addr >= base && addr <= base + seg.byteSize()) return i
                }
            }
            return -1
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
                    carryArray = slabArrays[lastIdx]
                    carryBaseOffset = slabBaseOffsets[lastIdx] + usedInLast.toInt()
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
                slabArrays = slabArrays.copyOf(nextLen)
                slabBaseOffsets = slabBaseOffsets.copyOf(nextLen)
                slabRelStarts = slabRelStarts.copyOf(nextLen)
            }
            val idx = slabCount++
            if (copiedRelBytes < HEAP_SLAB_LIMIT) {
                val arr = ByteArray(HEAP_SLAB_BYTES)
                slabArrays[idx] = arr
                slabBaseOffsets[idx] = 0
                slabs[idx] = MemorySegment.ofArray(arr)
            } else {
                slabArrays[idx] = null
                slabBaseOffsets[idx] = 0
                slabs[idx] = Arena.ofAuto().allocate(OFF_HEAP_SLAB_BYTES)
            }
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
                slabArrays[i] = null
                slabBaseOffsets[i] = 0
            }
            slabCount = 0
            slabHashHeads = null
            slabHashNext = null
            lastWire = PAGER_EMPTY_SEGMENT
            lastWireOffset = 0
            lastWireLength = -1
        }

        private fun clearCarry() {
            carrySlab = null
            carryArray = null
            carryBaseOffset = 0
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

    /** Zero-copy factory methods for creating [CborParser] instances over in-memory arrays and buffers. */
    public companion object {
        private val EMPTY_BYTES = ByteArray(0)
        private val EMPTY_SEGMENT: MemorySegment = MemorySegment.ofArray(EMPTY_BYTES)

        private fun extractHeapArray(seg: MemorySegment): ByteArray? {
            val hb = seg.heapBase().orElse(null) as? ByteArray ?: return null
            val addr = seg.address()
            val size = seg.byteSize()
            return if (addr >= 0L && addr <= Int.MAX_VALUE.toLong() && addr + size <= hb.size.toLong()) hb else null
        }

        private fun extractHeapBaseOffset(
            seg: MemorySegment,
            heapArray: ByteArray?,
        ): Int = if (heapArray != null) seg.address().toInt() else 0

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
         * Creates a zero-copy [CborParser] reading directly from [bytes] without allocating a [CborBytePipe].
         *
         * @param bytes Backing byte array containing CBOR wire bytes.
         * @param config Decoder configuration controlling validation and resource bounds.
         * @return A zero-copy [CborParser] bound to [bytes].
         */
        @JvmStatic
        @JvmOverloads
        public fun fromBytes(
            bytes: ByteArray,
            config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ): CborParser = fromBytes(bytes, 0, bytes.size, config)

        /**
         * Creates a zero-copy [CborParser] reading directly from a slice of [bytes] without copying or allocating a [CborBytePipe].
         *
         * Exposes [length] bytes starting at [offset].
         *
         * @param bytes Backing byte array containing CBOR wire bytes.
         * @param offset Inclusive starting index within [bytes].
         * @param length Number of bytes exposed to the parser.
         * @param config Decoder configuration controlling validation and resource bounds.
         * @return A zero-copy [CborParser] bound to the slice.
         * @throws IllegalArgumentException If [offset] and [length] are out of bounds for [bytes].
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
         * Creates a zero-copy [CborParser] over the remaining bytes of [buffer] without allocating a [CborBytePipe].
         *
         * Snapshots [buffer]'s remaining slice (`position` to `limit`) and immediately advances `buffer.position` to `buffer.limit`.
         *
         * @param buffer Source buffer whose remaining bytes will be parsed.
         * @param config Decoder configuration controlling validation and resource bounds.
         * @return A zero-copy [CborParser] bound to the snapshotted slice.
         * @throws CborException If [buffer] has invalid cursor bounds.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromBuffer(
            buffer: LongByteBuffer,
            config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ): CborParser {
            val slice = buffer.checkedSlice()
            buffer.position(buffer.limit())
            return fromSliceSpec(SliceParserSpec(segment = slice), config)
        }

        /**
         * Creates a zero-copy [CborParser] over the remaining bytes of [buffer] without allocating a [CborBytePipe].
         *
         * Snapshots [buffer]'s remaining slice (`position` to `limit`) and immediately advances `buffer.position()` to `buffer.limit()`.
         *
         * @param buffer Source buffer whose remaining bytes will be parsed.
         * @param config Decoder configuration controlling validation and resource bounds.
         * @return A zero-copy [CborParser] bound to the snapshotted slice.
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
        val seg = buffer.checkedSlice()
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
        val seg = buffer.checkedSlice()
        if (!buffer.hasRemaining()) return emptyList()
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

    private const val MAX_POOLED_LAZY_SCAN_STACK: Int = 32_768

    private class LazyFastScanScratch {
        var inUse: Boolean = false
        var rem: LongArray = LongArray(64)
        var kind: ByteArray = ByteArray(64)

        fun push(
            sp: Int,
            remainingOrCount: Long,
            containerKind: Int,
        ): Int {
            if (sp == rem.size) {
                val newCap = rem.size * 2
                rem = rem.copyOf(newCap)
                kind = kind.copyOf(newCap)
            }
            rem[sp] = remainingOrCount
            kind[sp] = containerKind.toByte()
            return sp + 1
        }

        fun release() {
            if (rem.size > MAX_POOLED_LAZY_SCAN_STACK) {
                rem = LongArray(64)
                kind = ByteArray(64)
            }
            inUse = false
        }
    }

    private val LAZY_FAST_SCAN_POOL: ThreadLocal<LazyFastScanScratch> =
        ThreadLocal.withInitial { LazyFastScanScratch() }

    private fun acquireLazyFastScan(): LazyFastScanScratch {
        val candidate = LAZY_FAST_SCAN_POOL.get()
        val scratch = if (!candidate.inUse) candidate else LazyFastScanScratch()
        scratch.inUse = true
        return scratch
    }

    private fun readHeaderRawArg(
        bytes: ByteArray,
        posAfterInitial: Int,
        end: Int,
        ai: Int,
    ): Long {
        if (ai < 24) return ai.toLong()
        return when (ai) {
            24 -> {
                if (posAfterInitial + 1 > end) return Long.MIN_VALUE
                (bytes[posAfterInitial].toInt() and 0xff).toLong()
            }
            25 -> {
                if (posAfterInitial + 2 > end) return Long.MIN_VALUE
                (((bytes[posAfterInitial].toInt() and 0xff) shl 8) or (bytes[posAfterInitial + 1].toInt() and 0xff)).toLong()
            }
            26 -> {
                if (posAfterInitial + 4 > end) return Long.MIN_VALUE
                ((bytes[posAfterInitial].toLong() and 0xffL) shl 24) or
                    ((bytes[posAfterInitial + 1].toLong() and 0xffL) shl 16) or
                    ((bytes[posAfterInitial + 2].toLong() and 0xffL) shl 8) or
                    (bytes[posAfterInitial + 3].toLong() and 0xffL)
            }
            27 -> {
                if (posAfterInitial + 8 > end) return Long.MIN_VALUE
                ((bytes[posAfterInitial].toLong() and 0xffL) shl 56) or
                    ((bytes[posAfterInitial + 1].toLong() and 0xffL) shl 48) or
                    ((bytes[posAfterInitial + 2].toLong() and 0xffL) shl 40) or
                    ((bytes[posAfterInitial + 3].toLong() and 0xffL) shl 32) or
                    ((bytes[posAfterInitial + 4].toLong() and 0xffL) shl 24) or
                    ((bytes[posAfterInitial + 5].toLong() and 0xffL) shl 16) or
                    ((bytes[posAfterInitial + 6].toLong() and 0xffL) shl 8) or
                    (bytes[posAfterInitial + 7].toLong() and 0xffL)
            }
            else -> Long.MIN_VALUE
        }
    }

    private fun extraArgBytes(ai: Int): Int =
        when {
            ai < 24 -> 0
            ai == 24 -> 1
            ai == 25 -> 2
            ai == 26 -> 4
            ai == 27 -> 8
            else -> -1
        }

    private fun skipIndefiniteStringChunks(
        bytes: ByteArray,
        startPos: Int,
        end: Int,
        expectedMt: Int,
        validateAscii: Boolean,
        maxTotalBytes: Long,
        maxChunks: Long,
    ): Int {
        var pos = startPos
        var total = 0L
        var chunks = 0L
        while (true) {
            if (pos >= end) return -1
            val cb = bytes[pos++].toInt() and 0xff
            if (cb == 0xff) return pos
            if ((cb ushr 5) != expectedMt) return -1
            chunks++
            if (chunks > maxChunks) return -1
            val cai = cb and 0x1f
            val extra = extraArgBytes(cai)
            if (extra < 0 || pos + extra > end) return -1
            val clen =
                if (cai == 27) {
                    val raw = readHeaderRawArg(bytes, pos, end, 27)
                    if (raw < 0L) return -1
                    raw
                } else {
                    readHeaderRawArg(bytes, pos, end, cai)
                }
            pos += extra
            if (clen > (end - pos).toLong()) return -1
            total += clen
            if (total < 0L || total > maxTotalBytes) return -1
            val cEnd = pos + clen.toInt()
            if (validateAscii) {
                var i = pos
                while (i < cEnd) {
                    if (bytes[i] < 0) return -1
                    i++
                }
            }
            pos = cEnd
        }
    }

    private fun tryFastDecodeLazyByteArray(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        config: CborDecoderConfig,
        initialDepth: Int,
        preserveAstFidelity: Boolean = false,
    ): CborDataItem? {
        if (config.requirePreferredSerialization || config.requireCanonicalNaN || config.mapOrderValidation != null) {
            return null
        }
        val constraints = config.streamConstraints
        if (length <= 0 || length.toLong() > constraints.maxDocumentBytes) return null
        val maxDepth = minOf(config.maxNestingDepth, constraints.maxNestingDepth)
        val allowIndef = config.allowIndefiniteLength
        val rejectDupMapKeys = config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.REJECT
        val validateBignum = config.validateBignumTags

        val end = offset + length
        var pos = offset
        var rootTag: CborTag? = null
        var rootTagCount = 0

        while (pos < end) {
            val b = bytes[pos].toInt() and 0xff
            if ((b ushr 5) != 6) break
            val ai = b and 0x1f
            val extra = extraArgBytes(ai)
            if (extra < 0 || pos + 1 + extra >= end) return null
            val rawTag =
                if (ai == 27) {
                    if (pos + 9 > end) return null
                    ((bytes[pos + 1].toLong() and 0xffL) shl 56) or
                        ((bytes[pos + 2].toLong() and 0xffL) shl 48) or
                        ((bytes[pos + 3].toLong() and 0xffL) shl 40) or
                        ((bytes[pos + 4].toLong() and 0xffL) shl 32) or
                        ((bytes[pos + 5].toLong() and 0xffL) shl 24) or
                        ((bytes[pos + 6].toLong() and 0xffL) shl 16) or
                        ((bytes[pos + 7].toLong() and 0xffL) shl 8) or
                        (bytes[pos + 8].toLong() and 0xffL)
                } else {
                    readHeaderRawArg(bytes, pos + 1, end, ai)
                }
            if (validateBignum && (rawTag == 2L || rawTag == 3L)) return null
            rootTagCount++
            if (initialDepth.toLong() + rootTagCount.toLong() > maxDepth.toLong()) return null
            val hdrLen = 1 + extra
            rootTag = CborTag.trusted(rawTag.toULong(), rootTag, hdrLen)
            pos += hdrLen
        }
        if (pos >= end) return null

        val bodyStart = pos
        val rootByte = bytes[pos].toInt() and 0xff
        val rootMt = rootByte ushr 5
        if (rootMt != 4 && rootMt != 5) return null
        val rootAi = rootByte and 0x1f
        if (rootMt == 5 && rejectDupMapKeys && rootAi != 0) return null
        if (initialDepth.toLong() + rootTagCount.toLong() + 1L > maxDepth.toLong()) return null

        val maxCollectionLen = constraints.maxCollectionLength
        val rootIndef: Boolean
        val rootDeclaredLen: Long
        val bodyHdrLen: Int
        if (rootAi == 31) {
            if (!allowIndef) return null
            rootIndef = true
            rootDeclaredLen = -1L
            bodyHdrLen = 1
        } else {
            val extra = extraArgBytes(rootAi)
            if (extra < 0 || pos + 1 + extra > end) return null
            val raw = readHeaderRawArg(bytes, pos + 1, end, rootAi)
            if (raw < 0L || raw > maxCollectionLen || raw > Int.MAX_VALUE.toLong()) return null
            rootIndef = false
            rootDeclaredLen = raw
            bodyHdrLen = 1 + extra
        }
        pos += bodyHdrLen

        if (!scanContainerBodyFast(
                bytes = bytes,
                startPos = pos,
                end = end,
                rootMt = rootMt,
                rootIndef = rootIndef,
                rootDeclaredLen = rootDeclaredLen,
                baseDepth = initialDepth + rootTagCount,
                maxDepth = maxDepth,
                allowIndef = allowIndef,
                rejectDupMapKeys = rejectDupMapKeys,
                validateBignum = validateBignum,
                constraints = constraints,
            )
        ) {
            return null
        }

        val bodyLen = end - bodyStart
        val containerParsedDepth = initialDepth + rootTagCount
        return if (rootMt == 4) {
            val knownCount =
                when {
                    !rootIndef -> rootDeclaredLen.toInt()
                    bodyLen == bodyHdrLen + 1 -> 0
                    else -> -1
                }
            val lazyList =
                LazySliceMutableList(
                    wire = bytes,
                    wireOffset = bodyStart,
                    wireLength = bodyLen,
                    headerLen = bodyHdrLen,
                    chunked = rootIndef,
                    knownCount = knownCount,
                    config = config,
                    containerParsedDepth = containerParsedDepth,
                    unmodifiableMaps = false,
                    preserveAstFidelity = preserveAstFidelity,
                )
            CborArray.trustedLazy(
                lazyItems = lazyList,
                tag = rootTag,
                cbor = bytes,
                chunked = rootIndef,
                preserveIndefiniteFraming = preserveAstFidelity && rootIndef,
                wireOffset = bodyStart,
                wireLength = bodyLen,
            ).also { it.markRawSliceLocked() }
        } else {
            val knownUniqueCount =
                when {
                    !rootIndef && rootDeclaredLen == 0L -> 0
                    rootIndef && bodyLen == bodyHdrLen + 1 -> 0
                    !rootIndef && rejectDupMapKeys -> rootDeclaredLen.toInt()
                    else -> -1
                }
            val lazyMap =
                LazySliceMutableMap(
                    wire = bytes,
                    wireOffset = bodyStart,
                    wireLength = bodyLen,
                    headerLen = bodyHdrLen,
                    chunked = rootIndef,
                    knownUniqueCount = knownUniqueCount,
                    config = config,
                    containerParsedDepth = containerParsedDepth,
                    unmodifiable = false,
                    preserveAstFidelity = preserveAstFidelity,
                )
            CborMap.trustedLazy(
                lazyItems = lazyMap,
                tag = rootTag,
                cbor = bytes,
                chunked = rootIndef,
                preserveEntryOrder = preserveAstFidelity,
                unmodifiable = false,
                wireOffset = bodyStart,
                wireLength = bodyLen,
                allowDuplicateKeys = preserveAstFidelity,
            ).also { it.markRawSliceLocked() }
        }
    }

    private fun scanContainerBodyFast(
        bytes: ByteArray,
        startPos: Int,
        end: Int,
        rootMt: Int,
        rootIndef: Boolean,
        rootDeclaredLen: Long,
        baseDepth: Int,
        maxDepth: Int,
        allowIndef: Boolean,
        rejectDupMapKeys: Boolean,
        validateBignum: Boolean,
        constraints: CborStreamConstraints,
    ): Boolean {
        if (!rootIndef && rootDeclaredLen == 0L) {
            return startPos == end
        }
        val maxCollectionLen = constraints.maxCollectionLength
        val maxStrBytes = constraints.maxStringBytes
        val maxChunks = constraints.maxChunks

        val scratch = acquireLazyFastScan()
        try {
            var sp =
                if (rootIndef) {
                    scratch.push(0, 0L, if (rootMt == 4) 1 else 2)
                } else {
                    scratch.push(0, if (rootMt == 4) rootDeclaredLen else (rootDeclaredLen shl 1), 0)
                }
            var rem = scratch.rem
            var kind = scratch.kind
            var pos = startPos
            var pendingTags = 0

            while (sp > 0) {
                while (sp > 0 && pendingTags == 0 && kind[sp - 1].toInt() == 0 && rem[sp - 1] == 0L) {
                    sp--
                }
                if (sp == 0) break
                if (pos >= end) return false
                val b = bytes[pos++].toInt() and 0xff
                if (b == 0xff) {
                    if (pendingTags != 0) return false
                    val k = kind[sp - 1].toInt()
                    if (k == 1) {
                        sp--
                        continue
                    }
                    if (k == 2) {
                        if ((rem[sp - 1] and 1L) != 0L) return false
                        sp--
                        continue
                    }
                    return false
                }
                if (pendingTags == 0) {
                    val top = sp - 1
                    val k = kind[top].toInt()
                    if (k == 0) {
                        rem[top] = rem[top] - 1L
                    } else {
                        val nextCount = rem[top] + 1L
                        if (k == 1) {
                            if (nextCount > maxCollectionLen) return false
                        } else {
                            if (((nextCount + 1L) ushr 1) > maxCollectionLen) return false
                        }
                        rem[top] = nextCount
                    }
                }
                val mt = b ushr 5
                val ai = b and 0x1f
                when (mt) {
                    0, 1 -> {
                        pendingTags = 0
                        val extra = extraArgBytes(ai)
                        if (extra < 0 || pos + extra > end) return false
                        pos += extra
                    }
                    2 -> {
                        pendingTags = 0
                        if (ai == 31) {
                            if (!allowIndef || baseDepth.toLong() + sp.toLong() + 1L > maxDepth.toLong()) return false
                            pos = skipIndefiniteStringChunks(bytes, pos, end, 2, false, maxStrBytes, maxChunks)
                            if (pos < 0) return false
                        } else {
                            val extra = extraArgBytes(ai)
                            if (extra < 0 || pos + extra > end) return false
                            val slen = readHeaderRawArg(bytes, pos, end, ai)
                            pos += extra
                            if (slen < 0L || slen > maxStrBytes || slen > (end - pos).toLong()) return false
                            pos += slen.toInt()
                        }
                    }
                    3 -> {
                        if (ai == 31) {
                            if (!allowIndef || baseDepth.toLong() + sp.toLong() + 1L > maxDepth.toLong()) return false
                            pos = skipIndefiniteStringChunks(bytes, pos, end, 3, true, maxStrBytes, maxChunks)
                            if (pos < 0) return false
                            pendingTags = 0
                        } else {
                            val extra = extraArgBytes(ai)
                            if (extra < 0 || pos + extra > end) return false
                            val tlen = readHeaderRawArg(bytes, pos, end, ai)
                            pos += extra
                            if (tlen < 0L || tlen > maxStrBytes || tlen > (end - pos).toLong()) return false
                            val tEnd = pos + tlen.toInt()
                            var i = pos
                            while (i < tEnd) {
                                if (bytes[i] < 0) return false
                                i++
                            }
                            pendingTags = 0
                            pos = tEnd
                        }
                    }
                    4, 5 -> {
                        if (mt == 5 && rejectDupMapKeys && ai != 0) return false
                        if (baseDepth.toLong() + sp.toLong() + pendingTags.toLong() + 1L > maxDepth.toLong()) return false
                        pendingTags = 0
                        if (ai == 31) {
                            if (!allowIndef) return false
                            sp = scratch.push(sp, 0L, if (mt == 4) 1 else 2)
                            rem = scratch.rem
                            kind = scratch.kind
                        } else {
                            val extra = extraArgBytes(ai)
                            if (extra < 0 || pos + extra > end) return false
                            val cnt = readHeaderRawArg(bytes, pos, end, ai)
                            pos += extra
                            if (cnt < 0L || cnt > maxCollectionLen) return false
                            if (mt == 4) {
                                if (cnt > 0L) {
                                    sp = scratch.push(sp, cnt, 0)
                                    rem = scratch.rem
                                    kind = scratch.kind
                                }
                            } else {
                                if (cnt > (Long.MAX_VALUE ushr 1)) return false
                                if (cnt > 0L) {
                                    sp = scratch.push(sp, cnt shl 1, 0)
                                    rem = scratch.rem
                                    kind = scratch.kind
                                }
                            }
                        }
                    }
                    6 -> {
                        val extra = extraArgBytes(ai)
                        if (extra < 0 || pos + extra >= end) return false
                        val rawTag =
                            if (ai == 27) {
                                ((bytes[pos].toLong() and 0xffL) shl 56) or
                                    ((bytes[pos + 1].toLong() and 0xffL) shl 48) or
                                    ((bytes[pos + 2].toLong() and 0xffL) shl 40) or
                                    ((bytes[pos + 3].toLong() and 0xffL) shl 32) or
                                    ((bytes[pos + 4].toLong() and 0xffL) shl 24) or
                                    ((bytes[pos + 5].toLong() and 0xffL) shl 16) or
                                    ((bytes[pos + 6].toLong() and 0xffL) shl 8) or
                                    (bytes[pos + 7].toLong() and 0xffL)
                            } else {
                                readHeaderRawArg(bytes, pos, end, ai)
                            }
                        pos += extra
                        if (validateBignum && (rawTag == 2L || rawTag == 3L)) return false
                        pendingTags++
                        if (baseDepth.toLong() + sp.toLong() + pendingTags.toLong() > maxDepth.toLong()) return false
                    }
                    7 -> {
                        pendingTags = 0
                        when {
                            ai < 24 -> {}
                            ai == 24 -> {
                                if (pos >= end) return false
                                if ((bytes[pos++].toInt() and 0xff) < 32) return false
                            }
                            ai == 25 -> {
                                if (pos + 2 > end) return false
                                pos += 2
                            }
                            ai == 26 -> {
                                if (pos + 4 > end) return false
                                pos += 4
                            }
                            ai == 27 -> {
                                if (pos + 8 > end) return false
                                pos += 8
                            }
                            else -> return false
                        }
                    }
                }
            }
            return pendingTags == 0 && pos == end
        } finally {
            scratch.release()
        }
    }

    @JvmSynthetic
    fun decodeLazyFullByteArray(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        config: CborDecoderConfig,
        initialDepth: Int = 0,
        preserveAstFidelity: Boolean = false,
    ): CborDataItem {
        tryFastDecodeLazyByteArray(bytes, offset, length, config, initialDepth, preserveAstFidelity)?.let { return it }
        val segment = MemorySegment.ofArray(bytes).asSlice(offset.toLong(), length.toLong())
        return decodeLazyFullSegment(segment, config, initialDepth = initialDepth, preserveAstFidelity = preserveAstFidelity)
    }

    @JvmSynthetic
    fun decodeLazyFullSegment(
        segment: MemorySegment,
        config: CborDecoderConfig,
        initialDepth: Int = 0,
        preserveAstFidelity: Boolean = false,
    ): CborDataItem {
        if (segment.byteSize() > Int.MAX_VALUE.toLong()) {
            return withBorrowedSliceParser(segment, 0L, initialDepth, config) { parser ->
                parser.readRootFullSliceWithPendingTag(null)
            }.also { it.markRawSliceLocked() }
        }
        val validationConfig =
            if (config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.REJECT &&
                config.mapKeyTracking != MapKeyTracking.FULL
            ) {
                config.copy(mapKeyTracking = MapKeyTracking.FULL)
            } else {
                config
            }
        return withBorrowedSliceParser(segment, 0L, initialDepth, validationConfig) { parser ->
            parser.readLazyRootFullSlice(lazyConfig = config, preserveAstFidelity = preserveAstFidelity)
        }
    }

    @JvmSynthetic
    fun decodeLazyFullBuffer(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
        initialDepth: Int = 0,
    ): CborDataItem {
        val seg = buffer.checkedSlice()
        val item = decodeLazyFullSegment(seg, config, initialDepth = initialDepth)
        buffer.position(buffer.limit())
        return item
    }

    private fun sliceChildrenSegment(
        wire: Any,
        wireOffset: Int,
        wireLength: Int,
        headerLen: Int,
        chunked: Boolean,
    ): MemorySegment {
        val childrenStart = wireOffset + headerLen
        val childrenLen = wireLength - headerLen - (if (chunked) 1 else 0)
        return when (wire) {
            is ByteArray -> MemorySegment.ofArray(wire).asSlice(childrenStart.toLong(), childrenLen.toLong())
            is MemorySegment -> wire.asSlice(childrenStart.toLong(), childrenLen.toLong())
            else -> error("Unsupported lazy CBOR wire backing ${wire.javaClass.name}")
        }
    }

    @JvmSynthetic
    fun materializeLazyArrayChildren(
        wire: Any,
        wireOffset: Int,
        wireLength: Int,
        headerLen: Int,
        chunked: Boolean,
        knownCount: Int,
        config: CborDecoderConfig,
        containerParsedDepth: Int,
        unmodifiableMaps: Boolean,
        owner: CborArray?,
        preserveAstFidelity: Boolean = false,
    ): ArrayList<CborDataItem> {
        val childrenSeg = sliceChildrenSegment(wire, wireOffset, wireLength, headerLen, chunked)
        val initialCap =
            if (knownCount >= 0) {
                minOf(knownCount, config.streamConstraints.maxPreallocationBytes)
            } else {
                8
            }
        val out = ArrayList<CborDataItem>(initialCap)
        withBorrowedSliceParser(childrenSeg, 0L, containerParsedDepth + 1, SLICE_VALIDATION_CONFIG) { parser ->
            while (true) {
                val child =
                    parser.readNextLazyChildSliceOrNull(config, unmodifiableMaps, preserveAstFidelity)
                        ?: break
                if (owner != null && child.canPropagateInvalidation()) {
                    child.addCachedParent(owner)
                }
                out.add(child)
            }
        }
        return out
    }

    @JvmSynthetic
    fun materializeLazyMapEntries(
        wire: Any,
        wireOffset: Int,
        wireLength: Int,
        headerLen: Int,
        chunked: Boolean,
        knownUniqueCount: Int,
        config: CborDecoderConfig,
        containerParsedDepth: Int,
        unmodifiableMaps: Boolean,
        owner: CborMap?,
        preserveAstFidelity: Boolean = false,
    ): LinkedHashMap<CborDataItem, CborDataItem> {
        val childrenSeg = sliceChildrenSegment(wire, wireOffset, wireLength, headerLen, chunked)
        val initialCap =
            if (knownUniqueCount >= 0) {
                maxOf(4, minOf(knownUniqueCount * 2, config.streamConstraints.maxPreallocationBytes))
            } else {
                8
            }
        val out = LinkedHashMap<CborDataItem, CborDataItem>(initialCap)
        val policy = config.duplicateMapKeyPolicy
        val pairs = if (policy == DuplicateMapKeyPolicy.KEEP_ALL) ArrayList<Pair<CborDataItem, CborDataItem>>() else null
        var sawDuplicates = false
        var sawDroppedDuplicates = false
        val ownerMap = if (unmodifiableMaps) null else owner
        withBorrowedSliceParser(childrenSeg, 0L, containerParsedDepth + 1, SLICE_VALIDATION_CONFIG) { parser ->
            while (true) {
                val key =
                    parser.readNextLazyChildSliceOrNull(config, unmodifiableMaps, preserveAstFidelity)
                        ?: break
                val value =
                    parser.readNextLazyChildSliceOrNull(config, unmodifiableMaps, preserveAstFidelity)
                        ?: throw CborException("Truncated map value in lazy CBOR map slice")
                when (policy) {
                    DuplicateMapKeyPolicy.REJECT -> {
                        out[key] = value
                        if (ownerMap != null) {
                            if (key.canPropagateInvalidation()) key.addCachedParent(ownerMap)
                            if (value.canPropagateInvalidation()) value.addCachedParent(ownerMap)
                        }
                    }
                    DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST -> {
                        if (out.put(key, value) != null) {
                            sawDroppedDuplicates = true
                        }
                        if (ownerMap != null) {
                            if (key.canPropagateInvalidation()) key.addCachedParent(ownerMap)
                            if (value.canPropagateInvalidation()) value.addCachedParent(ownerMap)
                        }
                    }
                    DuplicateMapKeyPolicy.KEEP_FIRST -> {
                        if (out.putIfAbsent(key, value) == null) {
                            if (ownerMap != null) {
                                if (key.canPropagateInvalidation()) key.addCachedParent(ownerMap)
                                if (value.canPropagateInvalidation()) value.addCachedParent(ownerMap)
                            }
                        } else {
                            sawDroppedDuplicates = true
                        }
                    }
                    DuplicateMapKeyPolicy.KEEP_ALL -> {
                        if (out.put(key, value) != null) {
                            sawDuplicates = true
                        }
                        pairs!!.add(key to value)
                        if (ownerMap != null) {
                            if (key.canPropagateInvalidation()) key.addCachedParent(ownerMap)
                            if (value.canPropagateInvalidation()) value.addCachedParent(ownerMap)
                        }
                    }
                }
            }
        }
        if (sawDuplicates && pairs != null && owner != null) {
            owner.initLazyRawEntryPairs(pairs)
        }
        if (sawDroppedDuplicates && owner != null) {
            owner.markDroppedDuplicateSliceHazard()
        }
        return out
    }

    @JvmSynthetic
    fun materializeLazyByteChunks(
        wire: Any,
        wireOffset: Int,
        wireLength: Int,
        headerLen: Int,
        owner: CborByteString?,
    ): ArrayList<CborByteString> {
        val childrenSeg = sliceChildrenSegment(wire, wireOffset, wireLength, headerLen, chunked = true)
        val out = ArrayList<CborByteString>(4)
        val childDepth = (owner?.parsedDepth ?: 0)
        withBorrowedSliceParser(childrenSeg, 0L, childDepth, SLICE_VALIDATION_CONFIG) { parser ->
            while (true) {
                val chunk = (parser.readNextLazyChildSliceOrNull(SLICE_VALIDATION_CONFIG, false) ?: break) as CborByteString
                if (owner != null && chunk.canPropagateInvalidation()) {
                    chunk.addCachedParent(owner)
                }
                out.add(chunk)
            }
        }
        return out
    }

    @JvmSynthetic
    fun materializeLazyTextChunks(
        wire: Any,
        wireOffset: Int,
        wireLength: Int,
        headerLen: Int,
    ): ArrayList<CborTextString> {
        val childrenSeg = sliceChildrenSegment(wire, wireOffset, wireLength, headerLen, chunked = true)
        val out = ArrayList<CborTextString>(4)
        withBorrowedSliceParser(childrenSeg, 0L, 0, SLICE_VALIDATION_CONFIG) { parser ->
            while (true) {
                val chunk = (parser.readNextLazyChildSliceOrNull(SLICE_VALIDATION_CONFIG, false) ?: break) as CborTextString
                out.add(chunk)
            }
        }
        return out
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
private const val KEY_PENDING_SINGLE_TAG: Int = 8
private const val KEY_SINGLE_TAG_FLAG: Int = 0x10

private const val SPAN_SLAB_BIT: Long = Long.MIN_VALUE
private const val SPAN_OVERFLOW_SENTINEL: Long = 0x7fff_ffff_ffff_ffffL

private const val MAX_HEAP_SLICE_BYTES: Long = (Int.MAX_VALUE - 8).toLong()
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

private fun stringHashSeed(
    major: Int,
    hasSingleTag: Boolean,
    singleTag: Long,
): Long {
    val base = STR_HASH_SEED xor ((if (hasSingleTag) (major or KEY_SINGLE_TAG_FLAG) else major).toLong() * HASH_P0)
    return if (hasSingleTag) mixWord64(base, singleTag) else base
}

private fun hashStringSlice64(
    keyKind: Int,
    hasSingleTag: Boolean,
    singleTag: Long,
    seg: MemorySegment,
    offset: Long,
    length: Long,
): Long {
    val major = if (keyKind == KEY_BYTES) 2 else 3
    var acc = stringHashSeed(major, hasSingleTag, singleTag)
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

private fun mixTaggedScalarSlot(
    state: Byte,
    singleTag: Long,
    bits: Long,
): Int {
    var z = mixWord64(singleTag xor (state.toLong() * HASH_P0), bits)
    z = (z xor (z ushr 33)) * -0xae502812aa7333L
    return (z xor (z ushr 32)).toInt()
}

private fun formatTaggedKeyPreview(
    tag: ULong,
    innerPreview: String,
    maxChars: Int,
): String {
    val prefix = tag.toString()
    val sb = StringBuilder(prefix.length + innerPreview.length + 2)
    sb.append(prefix).append('(').append(innerPreview).append(')')
    if (sb.length > maxChars) {
        sb.setLength(maxOf(0, maxChars - 3))
        sb.append("...")
    }
    return sb.toString()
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
