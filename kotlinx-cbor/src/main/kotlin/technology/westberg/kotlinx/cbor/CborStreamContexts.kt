package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMajorType
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.MAX_CONTAINER_PATH_CHARS
import technology.westberg.kotlinx.cbor.model.MAX_CONTAINER_PATH_DEPTH
import technology.westberg.kotlinx.cbor.model.previewCborItem
import technology.westberg.kotlinx.cbor.model.simpleIdentifierOrNull
import java.io.ByteArrayOutputStream
import java.lang.foreign.MemorySegment

/**
 * Streaming write cursor context exposed by [CborGenerator.writeContext], tracking container
 * nesting, expected definite lengths, field-name/field-id pairing, and duplicate map keys.
 *
 * Context instances are pooled per nesting depth inside [CborGenerator] so non-canonical scalar
 * and container writes perform zero per-token heap allocations.
 *
 * @property parent Enclosing parent write context, or `null` at the root context.
 * @property nestingDepth Zero-based nesting depth of this context (`0` at the root).
 */
public class CborWriteContext private constructor(
    public val parent: CborWriteContext?,
    public val nestingDepth: Int,
) {
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var major: Int = ROOT_MAJOR

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var indefinite: Boolean = false

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var declaredLength: Long = -1L

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var remaining: Long = -1L

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var completedCount: Long = 0L

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var inValue: Boolean = false

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var explicitFieldMode: Boolean = false

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var activeFieldName: String? = null

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var activeHasFieldId: Boolean = false

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var activeFieldId: Long = 0L

    // Open-addressed String duplicate-key table (lazily allocated per pooled frame, zero Node allocations)
    private var stringTable: Array<String?>? = null
    private var stringCount: Int = 0

    // Open-addressed primitive integer duplicate-key table (states: 0 = empty, 1 = major 0, 2 = major 1)
    private var intArgs: LongArray? = null
    private var intStates: ByteArray? = null
    private var intCount: Int = 0

    // Fallback semantic set for complex/tagged CBOR map keys or mixed-representation keys
    private var complexKeys: HashSet<CborDataItem>? = null

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var capturingComplexKey: Boolean = false

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var complexKeySpool: ByteArrayOutputStream? = null

    // Watermarked canonical map spool offsets when CborEncoderConfig.canonicalMode != CanonicalMode.NONE
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var useCanonicalSpool: Boolean = false

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var spoolEntriesStart: Int = 0

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var spoolBaseSlot: Int = 0

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var spoolEntryCount: Int = 0

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var spoolCurKeyStart: Int = 0

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var spoolCurKeyEnd: Int = 0

    // Indefinite bignum byte-string spool when normalizeBignums = true and definiteLengthsOnly = false
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var bignumIndefTag: Int = 0

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var bignumIndefHadOuterTags: Boolean = false

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var bignumIndefSpool: ByteArrayOutputStream? = null

    /** Whether this context represents the top-level root stream outside any container. */
    public val inRoot: Boolean
        get() = major == ROOT_MAJOR

    /** Whether this context represents an open CBOR array (major type 4). */
    public val inArray: Boolean
        get() = major == 4

    /** Whether this context represents an open CBOR map (major type 5). */
    public val inMap: Boolean
        get() = major == 5

    /** Whether this context represents an open indefinite-length byte string (major type 2). */
    public val inIndefiniteByteString: Boolean
        get() = major == 2

    /** Whether this context represents an open indefinite-length text string (major type 3). */
    public val inIndefiniteTextString: Boolean
        get() = major == 3

    /** Whether the current container or string uses indefinite-length encoding. */
    public val isIndefinite: Boolean
        get() = indefinite

    /** Declared definite element or entry count for an open definite array or map, or `-1L` otherwise. */
    public val expectedLength: Long
        get() = if (major in 4..5 && !indefinite) declaredLength else -1L

    /** Remaining element or entry count for an open definite array or map, or `-1L` otherwise. */
    public val remainingExpectedLength: Long
        get() = if (major in 4..5 && !indefinite) remaining else -1L

    /** Whether [expectedLength] is defined (non-negative) for the current definite array or map. */
    public val hasExpectedLength: Boolean
        get() = expectedLength >= 0L

    /** Zero-based count of completed elements, map entries, or chunks written in this context. */
    public val currentIndex: Long
        get() = completedCount

    /**
     * Textual name of the active map key when [inMap] and [expectingValue] are `true`, or `null` otherwise.
     *
     * For integer map keys recorded as a field ID, formats the integer key lazily as a decimal string.
     */
    public val currentName: String?
        get() {
            if (major != 5 || !inValue) return null
            activeFieldName?.let { return it }
            if (activeHasFieldId) {
                val formatted = activeFieldId.toString()
                activeFieldName = formatted
                return formatted
            }
            return null
        }

    /** Whether a map key name or field ID is currently active for the value being written. */
    public val hasCurrentName: Boolean
        get() = major == 5 && inValue && (activeFieldName != null || activeHasFieldId)

    /** Whether the active map key is a signed 64-bit integer field ID. */
    public val hasCurrentFieldId: Boolean
        get() = major == 5 && inValue && activeHasFieldId

    /** Active signed 64-bit integer map key when [hasCurrentFieldId] is `true`, or `null` otherwise. */
    public val currentFieldId: Long?
        get() = if (hasCurrentFieldId) activeFieldId else null

    /** Whether this context is inside a map and the next written item must be a key. */
    public val expectingFieldName: Boolean
        get() = major == 5 && !inValue

    /** Whether this context is inside a map and the next written item must be a value. */
    public val expectingValue: Boolean
        get() = major == 5 && inValue

    /**
     * Returns a short human-readable description of this context kind (`"root"`, `"array"`, `"map"`,
     * `"indefinite byte string"`, or `"indefinite text string"`).
     *
     * @return The human-readable context type name.
     */
    public fun typeDesc(): String =
        when (major) {
            ROOT_MAJOR -> "root"
            2 -> "indefinite byte string"
            3 -> "indefinite text string"
            4 -> "array"
            else -> "map"
        }

    /**
     * Formats the bounded container path from the root (`"$"`) down to this context.
     *
     * @return A bounded path expression suitable for diagnostics and error messages.
     */
    public fun pathAsString(): String {
        if (nestingDepth == 0) return "$"
        val chain = ArrayList<CborWriteContext>(nestingDepth)
        var cur: CborWriteContext? = this
        while (cur != null && cur.nestingDepth > 0) {
            chain.add(cur)
            cur = cur.parent
        }
        chain.reverse()
        val count = chain.size
        val sb = StringBuilder("$")
        if (count <= MAX_CONTAINER_PATH_DEPTH) {
            for (i in 0 until count) {
                appendSegment(sb, chain[i])
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
            }
        } else {
            val head = MAX_CONTAINER_PATH_DEPTH / 2
            val tail = MAX_CONTAINER_PATH_DEPTH - head
            for (i in 0 until head) {
                appendSegment(sb, chain[i])
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
            }
            if (sb.length < MAX_CONTAINER_PATH_CHARS) sb.append("...")
            for (i in count - tail until count) {
                if (sb.length >= MAX_CONTAINER_PATH_CHARS) break
                appendSegment(sb, chain[i])
            }
        }
        if (sb.length > MAX_CONTAINER_PATH_CHARS) {
            sb.setLength(MAX_CONTAINER_PATH_CHARS - 3)
            sb.append("...")
        }
        return sb.toString()
    }

    /**
     * Returns the bounded container path for this write context via [pathAsString].
     *
     * @return Bounded path expression from the root to this context.
     */
    override fun toString(): String = pathAsString()

    @JvmSynthetic
    internal fun reset(
        major: Int,
        indefinite: Boolean,
        size: Long,
        useCanonicalSpool: Boolean,
    ) {
        this.major = major
        this.indefinite = indefinite
        this.declaredLength = if (indefinite) -1L else size
        this.remaining = if (indefinite) -1L else size
        this.completedCount = 0L
        this.inValue = false
        this.explicitFieldMode = false
        this.activeFieldName = null
        this.activeHasFieldId = false
        this.activeFieldId = 0L
        this.capturingComplexKey = false
        this.bignumIndefTag = 0
        this.bignumIndefHadOuterTags = false
        this.bignumIndefSpool?.reset()

        if (stringCount > 0) {
            val st = stringTable
            if (st != null) {
                if (st.size > MAX_RETAINED_TABLE_CAPACITY) {
                    stringTable = null
                } else {
                    st.fill(null)
                }
            }
            stringCount = 0
        }
        if (intCount > 0) {
            val states = intStates
            if (states != null) {
                if (states.size > MAX_RETAINED_TABLE_CAPACITY) {
                    intArgs = null
                    intStates = null
                } else {
                    states.fill(0)
                }
            }
            intCount = 0
        }
        val ck = complexKeys
        if (ck != null && ck.isNotEmpty()) {
            if (ck.size > MAX_RETAINED_TABLE_CAPACITY) {
                complexKeys = null
            } else {
                ck.clear()
            }
        }
        complexKeySpool?.reset()

        this.useCanonicalSpool = useCanonicalSpool && (indefinite || size > 0L)
        spoolEntriesStart = 0
        spoolBaseSlot = 0
        spoolEntryCount = 0
        spoolCurKeyStart = 0
        spoolCurKeyEnd = 0
    }

    @JvmSynthetic
    internal fun clearActiveEntryMetadata() {
        activeFieldName = null
        activeHasFieldId = false
        activeFieldId = 0L
    }

    @JvmSynthetic
    internal fun setStringKeyMetadataOnly(key: String) {
        activeFieldName = key
        activeHasFieldId = false
    }

    @JvmSynthetic
    internal fun setIntKeyMetadataOnly(
        major: Int,
        unsignedArg: ULong,
    ) {
        if (unsignedArg <= Long.MAX_VALUE.toULong()) {
            activeHasFieldId = true
            activeFieldId = if (major == 0) unsignedArg.toLong() else unsignedArg.toLong().inv()
            activeFieldName = null
        } else {
            activeHasFieldId = false
            val item = buildUntaggedCborInteger(major, unsignedArg)
            activeFieldName = item.value.toString()
        }
    }

    @JvmSynthetic
    internal fun setDataItemKeyMetadataOnly(item: CborDataItem) {
        when (item) {
            is CborTextString -> {
                if (item.tag == null) {
                    setStringKeyMetadataOnly(item.value)
                    return
                }
            }
            is CborInteger -> {
                if (item.tag == null) {
                    setIntKeyMetadataOnly(item.majorType.value, item.ulongValue)
                    return
                }
            }
            else -> {}
        }
        activeHasFieldId = false
        activeFieldName = previewCborItem(item)
    }

    @JvmSynthetic
    internal fun recordStringKey(key: String) {
        activeFieldName = key
        activeHasFieldId = false
        val ck = complexKeys
        if (ck != null) {
            val item = CborTextString(key)
            if (!ck.add(item)) {
                throw CborException("Duplicate map key \"$key\" in ${pathAsString()}")
            }
            return
        }
        var table = stringTable
        if (table == null) {
            table = arrayOfNulls(16)
            stringTable = table
        } else if ((stringCount + 1) * 4 >= table.size * 3) {
            table = growStringTable(table)
        }
        val mask = table.size - 1
        var idx = smearHash(key.hashCode()) and mask
        while (true) {
            val existing = table[idx]
            if (existing == null) {
                table[idx] = key
                stringCount++
                return
            }
            if (existing == key) {
                throw CborException("Duplicate map key \"$key\" in ${pathAsString()}")
            }
            idx = (idx + 1) and mask
        }
    }

    @JvmSynthetic
    internal fun recordIntKey(
        major: Int,
        unsignedArg: ULong,
    ) {
        if (unsignedArg <= Long.MAX_VALUE.toULong()) {
            activeHasFieldId = true
            activeFieldId = if (major == 0) unsignedArg.toLong() else unsignedArg.toLong().inv()
            activeFieldName = null
        } else {
            activeHasFieldId = false
            val item = buildUntaggedCborInteger(major, unsignedArg)
            activeFieldName = item.value.toString()
        }

        val ck = complexKeys
        if (ck != null) {
            val item = buildUntaggedCborInteger(major, unsignedArg)
            if (!ck.add(item)) {
                throw CborException("Duplicate map key ${item.value} in ${pathAsString()}")
            }
            return
        }

        var states = intStates
        var args = intArgs
        if (states == null || args == null) {
            states = ByteArray(16)
            args = LongArray(16)
            intStates = states
            intArgs = args
        } else if ((intCount + 1) * 4 >= states.size * 3) {
            val newCap = states.size * 2
            val newStates = ByteArray(newCap)
            val newArgs = LongArray(newCap)
            val newMask = newCap - 1
            for (i in states.indices) {
                val st = states[i]
                if (st.toInt() != 0) {
                    val a = args[i]
                    var slot = smearLong(a xor (st.toLong() * 0x9e3779b97f4a7c15uL.toLong())) and newMask
                    while (newStates[slot].toInt() != 0) {
                        slot = (slot + 1) and newMask
                    }
                    newStates[slot] = st
                    newArgs[slot] = a
                }
            }
            states = newStates
            args = newArgs
            intStates = newStates
            intArgs = newArgs
        }

        val targetState: Byte = if (major == 0) 1 else 2
        val rawBits = unsignedArg.toLong()
        val mask = states.size - 1
        var idx = smearLong(rawBits xor (targetState.toLong() * 0x9e3779b97f4a7c15uL.toLong())) and mask
        while (true) {
            val st = states[idx]
            if (st.toInt() == 0) {
                states[idx] = targetState
                args[idx] = rawBits
                intCount++
                return
            }
            if (st == targetState && args[idx] == rawBits) {
                val item = buildUntaggedCborInteger(major, unsignedArg)
                throw CborException("Duplicate map key ${item.value} in ${pathAsString()}")
            }
            idx = (idx + 1) and mask
        }
    }

    @JvmSynthetic
    internal fun recordDataItemKey(item: CborDataItem) {
        when (item) {
            is CborTextString -> {
                if (item.tag == null) {
                    recordStringKey(item.value)
                    return
                }
            }
            is CborInteger -> {
                if (item.tag == null) {
                    recordIntKey(item.majorType.value, item.ulongValue)
                    return
                }
            }
            else -> {}
        }
        val ck = promoteToComplexKeys()
        activeHasFieldId = false
        activeFieldName = previewCborItem(item)
        if (!ck.add(item)) {
            throw CborException("Duplicate map key ${previewCborItem(item)} in ${pathAsString()}")
        }
    }

    private fun promoteToComplexKeys(): HashSet<CborDataItem> {
        complexKeys?.let { return it }
        val set = HashSet<CborDataItem>(maxOf(16, (stringCount + intCount) * 2))
        if (stringCount > 0) {
            val st = stringTable!!
            for (s in st) {
                if (s != null) set.add(CborTextString(s))
            }
            st.fill(null)
            stringCount = 0
        }
        if (intCount > 0) {
            val states = intStates!!
            val args = intArgs!!
            for (i in states.indices) {
                val st = states[i].toInt()
                if (st != 0) {
                    set.add(buildUntaggedCborInteger(if (st == 1) 0 else 1, args[i].toULong()))
                }
            }
            states.fill(0)
            intCount = 0
        }
        complexKeys = set
        return set
    }

    private fun growStringTable(old: Array<String?>): Array<String?> {
        val next = arrayOfNulls<String>(old.size * 2)
        val mask = next.size - 1
        for (s in old) {
            if (s != null) {
                var idx = smearHash(s.hashCode()) and mask
                while (next[idx] != null) {
                    idx = (idx + 1) and mask
                }
                next[idx] = s
            }
        }
        stringTable = next
        return next
    }

    internal class CanonicalMapSpool private constructor() {
        companion object {
            private const val INITIAL_BYTE_CAPACITY: Int = 256
            private const val RETAINED_BYTE_CAP_LIMIT: Int = 65_536
            private const val INITIAL_SLOT_CAPACITY: Int = 16

            @JvmSynthetic
            internal fun create(): CanonicalMapSpool = CanonicalMapSpool()
        }

        @get:JvmSynthetic
        var buf: ByteArray = ByteArray(INITIAL_BYTE_CAPACITY)
            private set

        private var rawSeg: MemorySegment = MemorySegment.ofArray(buf)

        @get:JvmSynthetic
        var keyStarts: IntArray = IntArray(INITIAL_SLOT_CAPACITY)
            private set

        @get:JvmSynthetic
        var keyEnds: IntArray = IntArray(INITIAL_SLOT_CAPACITY)
            private set

        @get:JvmSynthetic
        var valEnds: IntArray = IntArray(INITIAL_SLOT_CAPACITY)
            private set

        @get:JvmSynthetic
        var order: IntArray = IntArray(INITIAL_SLOT_CAPACITY)
            private set

        private var mergeTmp: IntArray = IntArray(INITIAL_SLOT_CAPACITY)

        @get:JvmSynthetic
        @set:JvmSynthetic
        var slotWatermark: Int = 0

        @JvmSynthetic
        fun rawSegment(): Any = rawSeg

        @JvmSynthetic
        fun growForWrite(
            currentPos: Int,
            minAdditional: Int = 16,
        ): ByteArray {
            val required =
                try {
                    Math.addExact(currentPos, maxOf(minAdditional, 16))
                } catch (_: ArithmeticException) {
                    throw CborException("Canonical map spool exceeds JVM ByteArray limit")
                }
            if (required <= buf.size) return buf
            var cap = buf.size
            while (cap < required) {
                val doubled = cap shl 1
                cap = if (doubled > 0) doubled else required
                if (doubled <= 0) break
            }
            val grown = buf.copyOf(cap)
            buf = grown
            rawSeg = MemorySegment.ofArray(grown)
            return grown
        }

        @JvmSynthetic
        fun finishValue(
            frame: CborWriteContext,
            valEnd: Int,
        ) {
            val slot = slotWatermark
            if (slot + 1 > keyStarts.size) {
                val doubled = keyStarts.size shl 1
                val newCap = if (doubled > 0 && doubled >= slot + 1) doubled else slot + 1
                keyStarts = keyStarts.copyOf(newCap)
                keyEnds = keyEnds.copyOf(newCap)
                valEnds = valEnds.copyOf(newCap)
                order = order.copyOf(newCap)
                mergeTmp = IntArray(newCap)
            }
            keyStarts[slot] = frame.spoolCurKeyStart
            keyEnds[slot] = frame.spoolCurKeyEnd
            valEnds[slot] = valEnd
            order[slot] = slot
            slotWatermark = slot + 1
            frame.spoolEntryCount++
            frame.spoolCurKeyStart = valEnd
        }

        @JvmSynthetic
        fun sortAndVerify(
            baseSlot: Int,
            count: Int,
            sortOrder: CanonicalSortOrder,
            checkDuplicates: Boolean,
            frame: CborWriteContext,
        ) {
            if (count <= 1) return
            sortSlotRange(rawSeg, keyStarts, keyEnds, order, mergeTmp, baseSlot, count, sortOrder)
            if (checkDuplicates) {
                val dupSlot = findAdjacentDuplicateSlot(rawSeg, keyStarts, keyEnds, order, baseSlot, count)
                if (dupSlot >= 0) {
                    val preview = formatDuplicateCanonicalKeyPreview(buf, keyStarts[dupSlot], keyEnds[dupSlot])
                    throw CborException("Duplicate canonical map key $preview in ${frame.pathAsString()}")
                }
            }
        }

        @JvmSynthetic
        fun compactNestedInPlace(
            frame: CborWriteContext,
            currentPos: Int,
        ): Int {
            val entriesStart = frame.spoolEntriesStart
            val baseSlot = frame.spoolBaseSlot
            val count = frame.spoolEntryCount
            val entriesLen = currentPos - entriesStart
            var alreadySorted = true
            for (i in 0 until count) {
                if (order[baseSlot + i] != baseSlot + i) {
                    alreadySorted = false
                    break
                }
            }
            if (!frame.indefinite && alreadySorted) {
                slotWatermark = baseSlot
                return currentPos
            }
            val hdrLen = if (frame.indefinite) cborHeaderByteLength(count.toLong()) else 0
            if (frame.indefinite && alreadySorted) {
                val b = if (currentPos + hdrLen > buf.size) growForWrite(currentPos, hdrLen) else buf
                if (entriesLen > 0) {
                    System.arraycopy(b, entriesStart, b, entriesStart + hdrLen, entriesLen)
                }
                writeCborHeaderToArray(b, entriesStart, 5, count.toLong())
                slotWatermark = baseSlot
                return currentPos + hdrLen
            }
            val compactedLen = hdrLen + entriesLen
            val b = if (currentPos + compactedLen > buf.size) growForWrite(currentPos, compactedLen) else buf
            var dstOff = currentPos
            if (hdrLen > 0) {
                dstOff = writeCborHeaderToArray(b, dstOff, 5, count.toLong())
            }
            var i = 0
            while (i < count) {
                val firstSlot = order[baseSlot + i]
                val runStart = keyStarts[firstSlot]
                var runEnd = valEnds[firstSlot]
                i++
                while (i < count) {
                    val nextSlot = order[baseSlot + i]
                    if (keyStarts[nextSlot] != runEnd) break
                    runEnd = valEnds[nextSlot]
                    i++
                }
                val runLen = runEnd - runStart
                if (runLen > 0) {
                    System.arraycopy(b, runStart, b, dstOff, runLen)
                    dstOff += runLen
                }
            }
            System.arraycopy(b, currentPos, b, entriesStart, compactedLen)
            slotWatermark = baseSlot
            return entriesStart + compactedLen
        }

        @JvmSynthetic
        fun resetAfterOutermost() {
            slotWatermark = 0
            if (buf.size > RETAINED_BYTE_CAP_LIMIT) {
                val shrunk = ByteArray(4096)
                buf = shrunk
                rawSeg = MemorySegment.ofArray(shrunk)
            }
        }
    }

    internal companion object {
        internal const val ROOT_MAJOR: Int = -1
        private const val MAX_RETAINED_TABLE_CAPACITY: Int = 512

        @JvmSynthetic
        internal fun create(
            parent: CborWriteContext?,
            nestingDepth: Int,
        ): CborWriteContext = CborWriteContext(parent = parent, nestingDepth = nestingDepth)

        private fun buildUntaggedCborInteger(
            major: Int,
            unsignedArg: ULong,
        ): CborInteger =
            CborInteger.trusted(
                ulongValue = unsignedArg,
                majorType = if (major == 0) CborMajorType.POSITIVE_INTEGER else CborMajorType.NEGATIVE_INTEGER,
                tag = null,
                cbor = null,
            )

        private fun smearHash(h: Int): Int {
            var x = h
            x = x xor (x ushr 16)
            x *= -0x7a143595
            x = x xor (x ushr 13)
            return x
        }

        private fun smearLong(v: Long): Int {
            var x = v xor (v ushr 33)
            x *= -0xae502812aa7333L
            x = x xor (x ushr 33)
            return x.toInt()
        }

        private fun appendSegment(
            sb: StringBuilder,
            ctx: CborWriteContext,
        ) {
            when (ctx.major) {
                2, 3 -> sb.append("[chunk ").append(ctx.completedCount).append(']')
                4 -> sb.append('[').append(ctx.completedCount).append(']')
                else -> {
                    if (ctx.inValue) {
                        val name = ctx.activeFieldName
                        if (name != null && isSimpleIdent(name)) {
                            sb.append('.').append(name)
                        } else if (ctx.activeHasFieldId) {
                            sb.append('[').append(ctx.activeFieldId).append(']')
                        } else if (name != null) {
                            sb.append("[\"").append(name.take(32)).append("\"]")
                        } else {
                            sb.append("[key ").append(ctx.completedCount).append(']')
                        }
                    } else {
                        sb.append("[key ").append(ctx.completedCount).append(']')
                    }
                }
            }
        }

        private fun isSimpleIdent(s: String): Boolean {
            if (s.isEmpty() || s.length > 32) return false
            val c0 = s[0]
            if (!(c0 in 'a'..'z' || c0 in 'A'..'Z' || c0 == '_')) return false
            for (i in 1 until s.length) {
                val c = s[i]
                if (!(c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_')) return false
            }
            return true
        }
    }
}

/**
 * Streaming read cursor context exposed by [CborParser.readContext], tracking container
 * nesting, expected and remaining definite lengths, and active map field names/IDs.
 *
 * Context instances are pooled per nesting depth inside [CborParser] so pull-parser token
 * traversal performs zero per-token heap allocations.
 *
 * @property parent Enclosing parent read context, or `null` at the root context.
 * @property nestingDepth Zero-based nesting depth of this context (`0` at the root).
 */
public class CborReadContext private constructor(
    private val owner: CborParser,
    public val parent: CborReadContext?,
    public val nestingDepth: Int,
) {
    private var rootStartOffset: Long = 0L

    @get:JvmSynthetic
    internal val major: Int
        get() = if (nestingDepth == 0) ROOT_MAJOR else owner.stackMajorAt(nestingDepth - 1)

    @get:JvmSynthetic
    internal val startOffset: Long
        get() = if (nestingDepth == 0) rootStartOffset else owner.stackStartOffsetAt(nestingDepth - 1)

    @get:JvmSynthetic
    internal val indefinite: Boolean
        get() = if (nestingDepth == 0) false else owner.stackIndefiniteAt(nestingDepth - 1)

    @get:JvmSynthetic
    internal val declaredLength: Long
        get() = if (nestingDepth == 0) -1L else owner.stackDeclaredLenAt(nestingDepth - 1)

    @get:JvmSynthetic
    internal val remaining: Long
        get() = if (nestingDepth == 0) -1L else owner.stackRemainingAt(nestingDepth - 1)

    @get:JvmSynthetic
    internal val index: Long
        get() = if (nestingDepth == 0) 0L else owner.stackIndexAt(nestingDepth - 1)

    @get:JvmSynthetic
    internal val inValue: Boolean
        get() = if (nestingDepth == 0) false else owner.stackInValueAt(nestingDepth - 1)

    /** Whether this context represents the top-level root stream outside any container. */
    public val inRoot: Boolean
        get() = major == ROOT_MAJOR

    /** Whether this context represents an open CBOR array (major type 4). */
    public val inArray: Boolean
        get() = major == 4

    /** Whether this context represents an open CBOR map (major type 5). */
    public val inMap: Boolean
        get() = major == 5

    /** Whether this context represents an open indefinite-length byte string (major type 2). */
    public val inIndefiniteByteString: Boolean
        get() = major == 2

    /** Whether this context represents an open indefinite-length text string (major type 3). */
    public val inIndefiniteTextString: Boolean
        get() = major == 3

    /** Whether the current container or string uses indefinite-length encoding. */
    public val isIndefinite: Boolean
        get() = indefinite

    /** Declared definite element or entry count for an open definite array or map, or `-1L` otherwise. */
    public val expectedLength: Long
        get() = if (major in 4..5 && !indefinite) declaredLength else -1L

    /** Remaining element or entry count for an open definite array or map, or `-1L` otherwise. */
    public val remainingExpectedLength: Long
        get() = if (major in 4..5 && !indefinite) remaining else -1L

    /** Whether [expectedLength] is defined (non-negative) for the current definite array or map. */
    public val hasExpectedLength: Boolean
        get() = expectedLength >= 0L

    /** Zero-based index of the current element, map entry, or chunk within this context. */
    public val currentIndex: Long
        get() = index

    /**
     * Textual name of the active map key in this context, or `null` when not inside a map or no textual key is active.
     *
     * @throws CborException If resolving a deferred UTF-8 map key slice encounters invalid UTF-8.
     */
    @get:Throws(CborException::class)
    public val currentName: String?
        get() {
            if (nestingDepth == 0 || major != 5) return null
            return owner.resolveFrameCurrentName(this)
        }

    /**
     * Whether [currentName] resolves to a non-null map key name in this context.
     *
     * @throws CborException If resolving a deferred UTF-8 map key slice encounters invalid UTF-8.
     */
    @get:Throws(CborException::class)
    public val hasCurrentName: Boolean
        get() = currentName != null

    /** Whether the active map key is a signed 64-bit integer field ID. */
    public val hasCurrentFieldId: Boolean
        get() = nestingDepth > 0 && major == 5 && owner.frameHasFieldIdAt(nestingDepth - 1)

    /** Active signed 64-bit integer map key when [hasCurrentFieldId] is `true`, or `null` otherwise. */
    public val currentFieldId: Long?
        get() = if (hasCurrentFieldId) owner.frameFieldIdValueAt(nestingDepth - 1) else null

    /** Whether this context is inside a map and positioned to read a key. */
    public val expectingFieldName: Boolean
        get() = major == 5 && !inValue

    /** Whether this context is inside a map and positioned to read a value. */
    public val expectingValue: Boolean
        get() = major == 5 && inValue

    /**
     * Returns a short human-readable description of this context kind (`"root"`, `"array"`, `"map"`,
     * `"indefinite byte string"`, or `"indefinite text string"`).
     *
     * @return The human-readable context type name.
     */
    public fun typeDesc(): String =
        when (major) {
            ROOT_MAJOR -> "root"
            2 -> "indefinite byte string"
            3 -> "indefinite text string"
            4 -> "array"
            else -> "map"
        }

    /**
     * Formats the bounded container path from the root (`"$"`) down to this context.
     *
     * @return A bounded path expression suitable for diagnostics and error messages.
     */
    public fun pathAsString(): String = owner.buildContainerPathUpTo(nestingDepth)

    /**
     * Returns the bounded container path for this read context via [pathAsString].
     *
     * @return Bounded path expression from the root to this context.
     */
    override fun toString(): String = pathAsString()

    @JvmSynthetic
    internal fun resetRoot(startOffset: Long) {
        this.rootStartOffset = startOffset
    }

    internal companion object {
        internal const val ROOT_MAJOR: Int = -1

        @JvmSynthetic
        internal fun create(
            owner: CborParser,
            parent: CborReadContext?,
            nestingDepth: Int,
        ): CborReadContext = CborReadContext(owner = owner, parent = parent, nestingDepth = nestingDepth)

        @JvmSynthetic
        internal fun appendPreviewKeySegment(
            sb: StringBuilder,
            keyItem: CborDataItem?,
            fallbackPreview: () -> String,
        ) {
            if (keyItem != null) {
                val ident = (keyItem as? CborTextString)?.let(::simpleIdentifierOrNull)
                if (ident != null) {
                    sb.append('.').append(ident)
                } else {
                    sb.append('[').append(previewCborItem(keyItem, maxChars = 32)).append(']')
                }
            } else {
                sb.append('[').append(fallbackPreview()).append(']')
            }
        }
    }
}
