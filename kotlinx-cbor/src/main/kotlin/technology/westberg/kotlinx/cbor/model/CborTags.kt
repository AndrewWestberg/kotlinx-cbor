package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException

/**
 * Iterative outer-to-inner CBOR tag inspection and zero-loss tag removal helpers.
 *
 * [CborDataItem.tag] stores the innermost tag first ([CborTag.tag] points outward to enclosing tags).
 * All helpers here traverse and rebuild tag chains iteratively without recursion so deeply nested
 * tag chains never overflow the JVM call stack, and preserve retained wire slices on remaining tags
 * and body items so [technology.westberg.kotlinx.cbor.Cbor.rawBytesOrNull] remains zero-loss.
 */
public object CborTags {
    /**
     * Returns the outermost tag number on [item], or `null` if [item] is untagged.
     *
     * The returned [Long] carries the raw 64-bit unsigned bit pattern of [CborTag.ulongValue].
     *
     * @param item CBOR data item to inspect.
     * @return Outermost tag number, or `null` if [item] has no tags.
     */
    @JvmStatic
    public fun outermostTag(item: CborDataItem): Long? = outermostULongTag(item)?.toLong()

    /**
     * Returns the innermost tag number on [item], or `null` if [item] is untagged.
     *
     * The returned [Long] carries the raw 64-bit unsigned bit pattern of [CborTag.ulongValue].
     *
     * @param item CBOR data item to inspect.
     * @return Innermost tag number, or `null` if [item] has no tags.
     */
    @JvmStatic
    public fun innermostTag(item: CborDataItem): Long? = innermostULongTag(item)?.toLong()

    /**
     * Returns all tag numbers enclosing [item] ordered from outermost to innermost, or an empty list if [item] is untagged.
     *
     * Each returned [Long] carries the raw 64-bit unsigned bit pattern of [CborTag.ulongValue].
     *
     * @param item CBOR data item to inspect.
     * @return Tag numbers ordered from outermost to innermost.
     */
    @JvmStatic
    public fun allTags(item: CborDataItem): List<Long> {
        var current = item.tag ?: return emptyList()
        val result = ArrayList<Long>(2)
        while (true) {
            result.add(current.ulongValue.toLong())
            current = current.tag ?: break
        }
        result.reverse()
        return result
    }

    /**
     * Returns `true` if [item] is enclosed by [tagValue] anywhere in its tag chain.
     *
     * @param item CBOR data item to inspect.
     * @param tagValue Tag number (raw 64-bit unsigned bits) to search for.
     * @return `true` if [tagValue] is present in [item]'s tag chain.
     */
    @JvmStatic
    public fun hasTag(
        item: CborDataItem,
        tagValue: Long,
    ): Boolean = hasTagULong(item, tagValue.toULong())

    /**
     * Returns `true` if [item] is tagged and its outermost tag equals [tagValue].
     *
     * @param item CBOR data item to inspect.
     * @param tagValue Expected outermost tag number (raw 64-bit unsigned bits).
     * @return `true` if [item] is tagged and its outermost tag matches [tagValue].
     */
    @JvmStatic
    public fun hasOutermostTag(
        item: CborDataItem,
        tagValue: Long,
    ): Boolean = outermostULongTag(item) == tagValue.toULong()

    /**
     * Removes the single outermost tag from [item] while preserving any remaining inner tags and retained wire slices.
     *
     * Returns [item] unchanged if it has no tags. For mutable containers ([CborArray], [CborMap], and
     * chunked [CborByteString]), the returned copy shares underlying collection storage with [item]
     * and links both instances for slice invalidation so mutating either container stays synchronized
     * and invalidates retained wire slices on both.
     *
     * @param item CBOR data item to untag.
     * @return A copy without the outermost tag, or [item] unchanged if untagged.
     */
    @JvmStatic
    public fun untag(item: CborDataItem): CborDataItem {
        val first = item.tag ?: return item
        if (first.tag == null) {
            return copyDataItemWithTag(item, null)
        }
        val chain = collectChainInnerFirst(first)
        var rebuilt: CborTag? = null
        for (i in chain.lastIndex - 1 downTo 0) {
            rebuilt = copyTagWithEnclosing(chain[i], rebuilt)
        }
        return copyDataItemWithTag(item, rebuilt)
    }

    /**
     * Removes the single outermost tag from [item] if its value equals [tagValue], preserving remaining inner tags and retained wire slices.
     *
     * Returns [item] unchanged if [item] is untagged or its outermost tag does not equal [tagValue].
     * For mutable containers ([CborArray], [CborMap], and chunked [CborByteString]), the returned copy
     * shares underlying collection storage with [item] and links both instances for slice invalidation.
     *
     * @param item CBOR data item to untag.
     * @param tagValue Outermost tag number (raw 64-bit unsigned bits) to remove.
     * @return A copy without the matching outermost tag, or [item] unchanged otherwise.
     */
    @JvmStatic
    public fun untag(
        item: CborDataItem,
        tagValue: Long,
    ): CborDataItem = untagULong(item, tagValue.toULong())

    /**
     * Removes all tags from [item] while preserving the body item's retained wire slice.
     *
     * Returns [item] unchanged if it has no tags. For mutable containers ([CborArray], [CborMap], and
     * chunked [CborByteString]), the returned copy shares underlying collection storage with [item]
     * and links both instances for slice invalidation so mutating either container stays synchronized
     * and invalidates retained wire slices on both.
     *
     * @param item CBOR data item to untag.
     * @return An untagged copy of [item], or [item] unchanged if already untagged.
     */
    @JvmStatic
    public fun untagAll(item: CborDataItem): CborDataItem {
        if (item.tag == null) return item
        return copyDataItemWithTag(item, null)
    }

    /**
     * Removes all occurrences of [tagValue] from [item]'s tag chain while preserving remaining tags and retained wire slices.
     *
     * Returns [item] unchanged if [tagValue] is absent. For mutable containers ([CborArray], [CborMap],
     * and chunked [CborByteString]), the returned copy shares underlying collection storage with [item]
     * and links both instances for slice invalidation so mutating either container stays synchronized
     * and invalidates retained wire slices on both.
     *
     * @param item CBOR data item to untag.
     * @param tagValue Tag number (raw 64-bit unsigned bits) to remove throughout the tag chain.
     * @return A copy with every occurrence of [tagValue] removed, or [item] unchanged if absent.
     */
    @JvmStatic
    public fun untagAll(
        item: CborDataItem,
        tagValue: Long,
    ): CborDataItem = untagAllULong(item, tagValue.toULong())

    /**
     * Encloses [item] in an outer [CborTag] with [tagValue], preserving existing inner tags and retained wire slices.
     *
     * @param item CBOR data item to wrap.
     * @param tagValue Outer tag number (raw 64-bit unsigned bits).
     * @return A copy of [item] enclosed by [tagValue] as its outermost tag.
     */
    @JvmStatic
    public fun withOuterTag(
        item: CborDataItem,
        tagValue: Long,
    ): CborDataItem = withOuterTagULong(item, tagValue.toULong())

    /**
     * Encloses [item] in an outer [CborTag] with unsigned 64-bit [tagValue], preserving existing inner tags and retained wire slices.
     *
     * @param item CBOR data item to wrap.
     * @param tagValue Unsigned 64-bit outer tag number.
     * @return A copy of [item] enclosed by [tagValue] as its outermost tag.
     */
    @JvmSynthetic
    public fun withOuterTagULong(
        item: CborDataItem,
        tagValue: ULong,
    ): CborDataItem {
        val first = item.tag
        if (first == null) {
            return copyDataItemWithTag(item, CborTag.programmatic(tagValue, null))
        }
        val chain = collectChainInnerFirst(first)
        var rebuilt: CborTag? = CborTag.programmatic(tagValue, null)
        for (i in chain.lastIndex downTo 0) {
            rebuilt = copyTagWithEnclosing(chain[i], rebuilt)
        }
        return copyDataItemWithTag(item, rebuilt)
    }

    @JvmSynthetic
    internal fun outermostULongTag(item: CborDataItem): ULong? {
        var current = item.tag ?: return null
        while (true) {
            val next = current.tag ?: return current.ulongValue
            current = next
        }
    }

    @JvmSynthetic
    internal fun innermostULongTag(item: CborDataItem): ULong? = item.tag?.ulongValue

    @JvmSynthetic
    internal fun allULongTags(item: CborDataItem): List<ULong> {
        var current = item.tag ?: return emptyList()
        val result = ArrayList<ULong>(2)
        while (true) {
            result.add(current.ulongValue)
            current = current.tag ?: break
        }
        result.reverse()
        return result
    }

    @JvmSynthetic
    internal fun hasTagULong(
        item: CborDataItem,
        target: ULong,
    ): Boolean {
        var current = item.tag
        while (current != null) {
            if (current.ulongValue == target) return true
            current = current.tag
        }
        return false
    }

    @JvmSynthetic
    internal fun untagULong(
        item: CborDataItem,
        target: ULong,
    ): CborDataItem {
        val first = item.tag ?: return item
        if (first.tag == null) {
            return if (first.ulongValue == target) copyDataItemWithTag(item, null) else item
        }
        val chain = collectChainInnerFirst(first)
        if (chain[chain.lastIndex].ulongValue != target) return item
        var rebuilt: CborTag? = null
        for (i in chain.lastIndex - 1 downTo 0) {
            rebuilt = copyTagWithEnclosing(chain[i], rebuilt)
        }
        return copyDataItemWithTag(item, rebuilt)
    }

    @JvmSynthetic
    internal fun untagAllULong(
        item: CborDataItem,
        target: ULong,
    ): CborDataItem {
        val first = item.tag ?: return item
        if (!hasTagULong(item, target)) return item
        val chain = collectChainInnerFirst(first)
        var rebuilt: CborTag? = null
        for (i in chain.lastIndex downTo 0) {
            val orig = chain[i]
            if (orig.ulongValue != target) {
                rebuilt = copyTagWithEnclosing(orig, rebuilt)
            }
        }
        return copyDataItemWithTag(item, rebuilt)
    }

    private fun copyTagWithEnclosing(
        orig: CborTag,
        enclosing: CborTag?,
    ): CborTag {
        val code = orig.wireWidthCodeInt()
        return if (code != 0) {
            CborTag.trustedWithWidthCode(orig.ulongValue, enclosing, code)
        } else {
            CborTag.programmatic(orig.ulongValue, enclosing)
        }
    }

    private fun collectChainInnerFirst(first: CborTag): ArrayList<CborTag> {
        val chain = ArrayList<CborTag>(2)
        var current: CborTag? = first
        while (current != null) {
            chain.add(current)
            current = current.tag
        }
        return chain
    }

    @JvmSynthetic
    internal fun copyDataItemWithTag(
        item: CborDataItem,
        newTag: CborTag?,
    ): CborDataItem {
        if (item.tag === newTag) return item
        return when (item) {
            is CborInteger -> item.copyWithTag(newTag)
            is CborByteString -> item.copyWithTag(newTag)
            is CborTextString -> item.copyWithTag(newTag)
            is CborArray -> item.copyWithTag(newTag)
            is CborMap -> item.copyWithTag(newTag)
            is CborSimpleValue -> item.copyWithTag(newTag)
            is CborFloat -> item.copyWithTag(newTag)
        }
    }
}

/** Returns the outermost tag number on this [CborDataItem], or `null` if untagged. */
public fun CborDataItem.outermostTag(): Long? = CborTags.outermostTag(this)

/** Returns the innermost tag number on this [CborDataItem], or `null` if untagged. */
public fun CborDataItem.innermostTag(): Long? = CborTags.innermostTag(this)

/** Returns all tag numbers enclosing this [CborDataItem] ordered from outermost to innermost. */
public fun CborDataItem.allTags(): List<Long> = CborTags.allTags(this)

/** Returns the outermost unsigned 64-bit tag number on this [CborDataItem], or `null` if untagged. */
@JvmSynthetic
public fun CborDataItem.outermostULongTag(): ULong? = CborTags.outermostULongTag(this)

/** Returns the innermost unsigned 64-bit tag number on this [CborDataItem], or `null` if untagged. */
@JvmSynthetic
public fun CborDataItem.innermostULongTag(): ULong? = CborTags.innermostULongTag(this)

/** Returns all unsigned 64-bit tag numbers enclosing this [CborDataItem] ordered from outermost to innermost. */
@JvmSynthetic
public fun CborDataItem.allULongTags(): List<ULong> = CborTags.allULongTags(this)

/** Returns `true` if this [CborDataItem] has [tagValue] anywhere in its tag chain. */
public fun CborDataItem.hasTag(tagValue: Long): Boolean = CborTags.hasTag(this, tagValue)

/** Returns `true` if this [CborDataItem] has [tagValue] anywhere in its tag chain. */
@JvmSynthetic
public fun CborDataItem.hasTag(tagValue: ULong): Boolean = CborTags.hasTagULong(this, tagValue)

/** Returns `true` if this [CborDataItem] is tagged and its outermost tag equals [tagValue]. */
public fun CborDataItem.hasOutermostTag(tagValue: Long): Boolean = CborTags.hasOutermostTag(this, tagValue)

/** Returns `true` if this [CborDataItem] is tagged and its outermost tag equals [tagValue]. */
@JvmSynthetic
public fun CborDataItem.hasOutermostTag(tagValue: ULong): Boolean = CborTags.outermostULongTag(this) == tagValue

/**
 * Removes the single outermost tag from this [CborDataItem], preserving remaining tags and retained wire slices.
 *
 * For mutable containers, the returned copy shares underlying collection storage and invalidates
 * retained wire slices across both instances on mutation.
 *
 * @return A copy without the outermost tag, or this item unchanged if untagged.
 */
public fun CborDataItem.untag(): CborDataItem = CborTags.untag(this)

/**
 * Removes the single outermost tag from this [CborDataItem] if it equals [tagValue], preserving retained wire slices.
 *
 * For mutable containers, the returned copy shares underlying collection storage and invalidates
 * retained wire slices across both instances on mutation.
 *
 * @param tagValue Outermost tag number (raw 64-bit unsigned bits) to remove.
 * @return A copy without the matching outermost tag, or this item unchanged otherwise.
 */
public fun CborDataItem.untag(tagValue: Long): CborDataItem = CborTags.untag(this, tagValue)

/**
 * Removes the single outermost tag from this [CborDataItem] if it equals [tagValue], preserving retained wire slices.
 *
 * For mutable containers, the returned copy shares underlying collection storage and invalidates
 * retained wire slices across both instances on mutation.
 *
 * @param tagValue Outermost unsigned 64-bit tag number to remove.
 * @return A copy without the matching outermost tag, or this item unchanged otherwise.
 */
@JvmSynthetic
public fun CborDataItem.untag(tagValue: ULong): CborDataItem = CborTags.untagULong(this, tagValue)

/**
 * Removes all tags from this [CborDataItem], preserving the body item's retained wire slice.
 *
 * For mutable containers, the returned copy shares underlying collection storage and invalidates
 * retained wire slices across both instances on mutation.
 *
 * @return An untagged copy of this item, or this item unchanged if already untagged.
 */
public fun CborDataItem.untagAll(): CborDataItem = CborTags.untagAll(this)

/**
 * Removes all occurrences of [tagValue] from this [CborDataItem]'s tag chain, preserving remaining tags and retained wire slices.
 *
 * For mutable containers, the returned copy shares underlying collection storage and invalidates
 * retained wire slices across both instances on mutation.
 *
 * @param tagValue Tag number (raw 64-bit unsigned bits) to remove throughout the tag chain.
 * @return A copy with every occurrence of [tagValue] removed, or this item unchanged if absent.
 */
public fun CborDataItem.untagAll(tagValue: Long): CborDataItem = CborTags.untagAll(this, tagValue)

/**
 * Removes all occurrences of [tagValue] from this [CborDataItem]'s tag chain, preserving remaining tags and retained wire slices.
 *
 * For mutable containers, the returned copy shares underlying collection storage and invalidates
 * retained wire slices across both instances on mutation.
 *
 * @param tagValue Unsigned 64-bit tag number to remove throughout the tag chain.
 * @return A copy with every occurrence of [tagValue] removed, or this item unchanged if absent.
 */
@JvmSynthetic
public fun CborDataItem.untagAll(tagValue: ULong): CborDataItem = CborTags.untagAllULong(this, tagValue)
