package kotlinx.cbor.model

/** Container keys can nest arbitrarily; hashing and equality must not recurse on untrusted input. */
@JvmSynthetic
internal fun containerHashCode(root: CborDataItem): Int {
    val stack = ArrayDeque<HashFrame>()
    var item = root
    var result: Int
    while (true) {
        if (item is CborArray || item is CborMap) {
            val frame = HashFrame(item)
            val child = frame.next()
            if (child != null) {
                stack.addLast(frame)
                item = child
                continue
            }
            result = frame.finish()
        } else {
            result = item.hashCode()
        }
        while (true) {
            if (stack.isEmpty()) return result
            val frame = stack.last()
            frame.add(result)
            val child = frame.next()
            if (child != null) {
                item = child
                break
            }
            result = frame.finish()
            stack.removeLast()
        }
    }
}

private class HashFrame(private val item: CborDataItem) {
    private val array = (item as? CborArray)?.semanticItems()
    private val rawPairs = (item as? CborMap)?.internalEntryPairs()
    private val entries = if (rawPairs == null) (item as? CborMap)?.semanticItems()?.entries?.iterator() else null
    private var index = 0
    private var entry: Map.Entry<CborDataItem, CborDataItem>? = null
    private var pair: Pair<CborDataItem, CborDataItem>? = null
    private var keyHash = 0
    private var valueNext = false
    private var result = if (array != null) 1 else 0

    fun next(): CborDataItem? {
        if (array != null) return if (index < array.size) array[index++] else null
        if (rawPairs != null) {
            if (valueNext) {
                valueNext = false
                return pair!!.second
            }
            if (index >= rawPairs.size) return null
            pair = rawPairs[index++]
            valueNext = true
            return pair!!.first
        }
        if (valueNext) {
            valueNext = false
            return entry!!.value
        }
        if (!entries!!.hasNext()) return null
        entry = entries.next()
        valueNext = true
        return entry!!.key
    }

    fun add(hash: Int) {
        if (array != null) {
            result = 31 * result + hash
        } else if (valueNext) {
            keyHash = hash
        } else {
            result += keyHash xor hash
        }
    }

    fun finish(): Int = 31 * item.headerHashCode() + result
}

@JvmSynthetic
internal fun containerEquals(
    left: CborDataItem,
    right: CborDataItem
): Boolean {
    val stack = ArrayDeque<EqualityFrame>()
    var a = left
    var b = right
    var equal: Boolean
    while (true) {
        if (a === b) {
            equal = true
        } else if (!a.headerEquals(b)) {
            equal = false
        } else if (a is CborArray || a is CborMap) {
            val frame = EqualityFrame(a, b)
            if (frame.advance(true)) {
                stack.addLast(frame)
                a = frame.left!!
                b = frame.right!!
                continue
            }
            equal = frame.equal
        } else {
            equal = a == b
        }
        while (true) {
            if (stack.isEmpty()) return equal
            val frame = stack.last()
            if (frame.advance(equal)) {
                a = frame.left!!
                b = frame.right!!
                break
            }
            equal = frame.equal
            stack.removeLast()
        }
    }
}

private class EqualityFrame(a: CborDataItem, b: CborDataItem) {
    private val arrayA = (a as? CborArray)?.semanticItems()
    private val arrayB = (b as? CborArray)?.semanticItems()
    private val cborMapA = a as? CborMap
    private val cborMapB = b as? CborMap
    private val usePairMultiset =
        cborMapA != null &&
            (cborMapA.internalEntryPairs() != null || cborMapB!!.internalEntryPairs() != null)
    private val pairsA = if (usePairMultiset) cborMapA!!.entryPairs else null
    private val pairsB = if (usePairMultiset) cborMapB!!.entryPairs else null
    private val matchedB = if (usePairMultiset) BooleanArray(pairsB!!.size) else null
    private val mapA = if (!usePairMultiset) cborMapA?.semanticItems() else null
    private val mapB = if (!usePairMultiset) cborMapB?.semanticItems() else null
    private val entries = mapA?.entries?.iterator()
    private var candidates: Iterator<Map.Entry<CborDataItem, CborDataItem>>? = null
    private var entry: Map.Entry<CborDataItem, CborDataItem>? = null
    private var candidate: Map.Entry<CborDataItem, CborDataItem>? = null
    private var pairIndexA = 0
    private var candidateIndexB = 0
    private var keyHash = 0
    private var index = 0
    private var phase = 0 // 0: next entry, 1: candidate key, 2: matched value
    var equal =
        when {
            arrayA != null -> arrayA.size == arrayB!!.size
            usePairMultiset -> pairsA!!.size == pairsB!!.size
            else -> mapA!!.size == mapB!!.size
        }
        private set
    var left: CborDataItem? = null
        private set
    var right: CborDataItem? = null
        private set

    fun advance(previous: Boolean): Boolean {
        if (!equal) return false
        if (arrayA != null) {
            if (!previous) {
                equal = false
                return false
            }
            if (index == arrayA.size) return false
            left = arrayA[index]
            right = arrayB!![index++]
            return true
        }
        if (usePairMultiset) {
            return advancePairMultiset(previous)
        }
        if (phase == 1 && previous) {
            left = entry!!.value
            right = candidate!!.value
            phase = 2
            return true
        }
        if (phase == 2 && !previous) {
            equal = false
            return false
        }
        if (phase != 1) {
            if (!entries!!.hasNext()) return false
            entry = entries.next()
            keyHash = entry!!.key.hashCode()
            // ponytail: O(n²) map equality; add hash buckets if large-map comparisons dominate.
            candidates = mapB!!.entries.iterator()
        }
        while (candidates!!.hasNext()) {
            candidate = candidates!!.next()
            if (candidate!!.key.hashCode() == keyHash) {
                left = entry!!.key
                right = candidate!!.key
                phase = 1
                return true
            }
        }
        equal = false
        return false
    }

    private fun advancePairMultiset(previous: Boolean): Boolean {
        val listA = pairsA!!
        val listB = pairsB!!
        val used = matchedB!!
        if (phase == 1 && previous) {
            left = listA[pairIndexA].second
            right = listB[candidateIndexB].second
            phase = 2
            return true
        }
        if (phase == 2) {
            if (previous) {
                used[candidateIndexB] = true
                pairIndexA++
                phase = 0
            } else {
                candidateIndexB++
                phase = 1
            }
        } else if (phase == 1 && !previous) {
            candidateIndexB++
        }
        if (phase == 0) {
            if (pairIndexA >= listA.size) return false
            keyHash = listA[pairIndexA].first.hashCode()
            candidateIndexB = 0
        }
        while (candidateIndexB < listB.size) {
            if (!used[candidateIndexB] && listB[candidateIndexB].first.hashCode() == keyHash) {
                left = listA[pairIndexA].first
                right = listB[candidateIndexB].first
                phase = 1
                return true
            }
            candidateIndexB++
        }
        equal = false
        return false
    }
}
