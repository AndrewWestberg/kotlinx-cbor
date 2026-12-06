package technology.westberg.kotlinx.cbor.model

private fun isContainerStorageHashCacheable(container: CborDataItem): Boolean =
    when (container) {
        is CborArray -> container.canCacheHashStorage()
        is CborMap -> container.canCacheHashStorage()
        else -> false
    }

private fun isLeafHashCacheableAfterHash(leaf: CborDataItem): Boolean =
    when (leaf) {
        is CborByteString -> leaf.hasCachedHash
        is CborTextString -> !leaf.isMutableChunked
        else -> true
    }

/** Container keys can nest arbitrarily; hashing and equality must not recurse on untrusted input. */
@JvmSynthetic
internal fun containerHashCode(root: CborDataItem): Int {
    if (root is CborArray) {
        if (root.hasCachedHash) return root.cachedHash
        val arr = root.rawArrayOrNull()
        if (arr != null && arr.size <= 4) {
            var allScalars = true
            var canCache = root.canCacheHashStorage()
            var h = 1
            for (i in 0 until arr.size) {
                val c = arr[i]
                if (c is CborArray || c is CborMap) {
                    allScalars = false
                    break
                }
                if (canCache && c.canPropagateInvalidation()) {
                    c.addCachedParent(root)
                }
                h = 31 * h + c.hashCode()
                if (canCache && !isLeafHashCacheableAfterHash(c)) {
                    canCache = false
                }
            }
            if (allScalars) {
                val computed = 31 * root.headerHashCode() + h
                if (canCache) {
                    root.cachedHash = computed
                    root.hasCachedHash = true
                }
                return computed
            }
        }
    } else if (root is CborMap) {
        if (root.hasCachedHash) return root.cachedHash
    } else {
        return root.hashCode()
    }

    // Flat iterative stack allocated lazily only when descending into an uncached child container.
    // Per pushed frame i:
    //   owners[i]      = CborArray or CborMap being hashed
    //   sources[i]     = List<CborDataItem> (array), List<Pair<...>> (rawPairs), Array<CborDataItem> (smallKvs),
    //                    or Iterator<Map.Entry<...>> (general map)
    //   pendingVals[i] = pending map value while hashing key, or null
    //   ints[i * 4 + 0] = kind (0 = array, 1 = rawPairs, 2 = smallKvs, 3 = mapIter, 4 = rawArray;
    //                     bit 8 = awaitingKey, bit 9 = canCache)
    //   ints[i * 4 + 1] = index
    //   ints[i * 4 + 2] = result
    //   ints[i * 4 + 3] = keyHash
    var owners: Array<CborDataItem?>? = null
    var sources: Array<Any?>? = null
    var pendingVals: Array<CborDataItem?>? = null
    var ints: IntArray? = null
    var sp = 0

    var curOwner: CborDataItem = root
    var curKind = 0
    var curSource: Any? = null
    var curPendingVal: CborDataItem? = null
    var curIndex = 0
    var curResult = 0
    var curKeyHash = 0
    var curAwaitingKey = false
    var curCanCache = true
    var entering: CborDataItem? = root

    outer@ while (true) {
        val enterTarget = entering
        if (enterTarget != null) {
            entering = null
            curOwner = enterTarget
            curPendingVal = null
            curIndex = 0
            curKeyHash = 0
            curAwaitingKey = false
            curCanCache = isContainerStorageHashCacheable(enterTarget)
            if (enterTarget is CborArray) {
                enterTarget.ensureMaterializedForRead()
                val arr = enterTarget.rawArrayOrNull()
                if (arr != null) {
                    curKind = 4
                    curSource = arr
                } else {
                    curKind = 0
                    curSource = enterTarget.rawListOrNull()!!
                }
                curResult = 1
            } else {
                val map = enterTarget as CborMap
                curResult = 0
                val pairs = map.internalEntryPairs()
                if (pairs != null) {
                    curKind = 1
                    curSource = pairs
                } else {
                    map.ensureMaterializedForRead()
                    val kvs = map.flatKvsOrNull()
                    if (kvs != null) {
                        curKind = 2
                        curSource = kvs
                    } else {
                        val backing = map.mapStorageOrNull()!!
                        curKind = 3
                        curSource = if (backing.isEmpty()) null else backing.entries.iterator()
                    }
                }
            }
        }

        var descendChild: CborDataItem? = null
        if (curKind == 4) {
            @Suppress("UNCHECKED_CAST")
            val arr = curSource as Array<CborDataItem>
            val size = arr.size
            while (curIndex < size) {
                val child = arr[curIndex++]
                if (curCanCache && child.canPropagateInvalidation()) {
                    child.addCachedParent(curOwner)
                }
                if (child is CborArray) {
                    if (child.hasCachedHash) {
                        curResult = 31 * curResult + child.cachedHash
                    } else {
                        descendChild = child
                        break
                    }
                } else if (child is CborMap) {
                    if (child.hasCachedHash) {
                        curResult = 31 * curResult + child.cachedHash
                    } else {
                        descendChild = child
                        break
                    }
                } else {
                    curResult = 31 * curResult + child.hashCode()
                    if (curCanCache && !isLeafHashCacheableAfterHash(child)) {
                        curCanCache = false
                    }
                }
            }
        } else if (curKind == 0) {
            @Suppress("UNCHECKED_CAST")
            val list = curSource as List<CborDataItem>
            val size = list.size
            while (curIndex < size) {
                val child = list[curIndex++]
                if (curCanCache && child.canPropagateInvalidation()) {
                    child.addCachedParent(curOwner)
                }
                if (child is CborArray) {
                    if (child.hasCachedHash) {
                        curResult = 31 * curResult + child.cachedHash
                    } else {
                        descendChild = child
                        break
                    }
                } else if (child is CborMap) {
                    if (child.hasCachedHash) {
                        curResult = 31 * curResult + child.cachedHash
                    } else {
                        descendChild = child
                        break
                    }
                } else {
                    curResult = 31 * curResult + child.hashCode()
                    if (curCanCache && !isLeafHashCacheableAfterHash(child)) {
                        curCanCache = false
                    }
                }
            }
        } else {
            while (true) {
                val valItem = curPendingVal
                if (valItem != null) {
                    curPendingVal = null
                    curAwaitingKey = false
                    if (curCanCache && valItem.canPropagateInvalidation()) {
                        valItem.addCachedParent(curOwner)
                    }
                    if (valItem is CborArray) {
                        if (valItem.hasCachedHash) {
                            curResult += curKeyHash xor valItem.cachedHash
                            continue
                        }
                        descendChild = valItem
                        break
                    }
                    if (valItem is CborMap) {
                        if (valItem.hasCachedHash) {
                            curResult += curKeyHash xor valItem.cachedHash
                            continue
                        }
                        descendChild = valItem
                        break
                    }
                    curResult += curKeyHash xor valItem.hashCode()
                    if (curCanCache && !isLeafHashCacheableAfterHash(valItem)) {
                        curCanCache = false
                    }
                    continue
                }

                val keyItem: CborDataItem
                val nextVal: CborDataItem
                when (curKind) {
                    1 -> {
                        @Suppress("UNCHECKED_CAST")
                        val pairs = curSource as List<Pair<CborDataItem, CborDataItem>>
                        if (curIndex >= pairs.size) break
                        val p = pairs[curIndex++]
                        keyItem = p.first
                        nextVal = p.second
                    }
                    2 -> {
                        @Suppress("UNCHECKED_CAST")
                        val kvs = curSource as Array<CborDataItem>
                        if (curIndex >= kvs.size) break
                        keyItem = kvs[curIndex]
                        nextVal = kvs[curIndex + 1]
                        curIndex += 2
                    }
                    else -> {
                        @Suppress("UNCHECKED_CAST")
                        val iter = (curSource as? Iterator<Map.Entry<CborDataItem, CborDataItem>>) ?: break
                        if (!iter.hasNext()) break
                        val e = iter.next()
                        keyItem = e.key
                        nextVal = e.value
                    }
                }

                curPendingVal = nextVal
                if (curCanCache && keyItem.canPropagateInvalidation()) {
                    keyItem.addCachedParent(curOwner)
                }
                if (keyItem is CborArray) {
                    if (keyItem.hasCachedHash) {
                        curKeyHash = keyItem.cachedHash
                    } else {
                        curAwaitingKey = true
                        descendChild = keyItem
                        break
                    }
                } else if (keyItem is CborMap) {
                    if (keyItem.hasCachedHash) {
                        curKeyHash = keyItem.cachedHash
                    } else {
                        curAwaitingKey = true
                        descendChild = keyItem
                        break
                    }
                } else {
                    curKeyHash = keyItem.hashCode()
                    if (curCanCache && !isLeafHashCacheableAfterHash(keyItem)) {
                        curCanCache = false
                    }
                }
            }
        }

        if (descendChild != null) {
            val cap = owners?.size ?: 0
            if (sp == cap) {
                val newCap = if (cap == 0) 16 else cap shl 1
                owners = owners?.copyOf(newCap) ?: arrayOfNulls(newCap)
                sources = sources?.copyOf(newCap) ?: arrayOfNulls(newCap)
                pendingVals = pendingVals?.copyOf(newCap) ?: arrayOfNulls(newCap)
                ints = ints?.copyOf(newCap shl 2) ?: IntArray(newCap shl 2)
            }
            val ow = owners!!
            val sr = sources!!
            val pv = pendingVals!!
            val st = ints!!
            ow[sp] = curOwner
            sr[sp] = curSource
            pv[sp] = curPendingVal
            val base = sp shl 2
            var packed = curKind
            if (curAwaitingKey) packed = packed or 0x100
            if (curCanCache) packed = packed or 0x200
            st[base] = packed
            st[base + 1] = curIndex
            st[base + 2] = curResult
            st[base + 3] = curKeyHash
            sp++
            entering = descendChild
            continue@outer
        }

        val computed = 31 * curOwner.headerHashCode() + curResult
        val childWasCached = curCanCache
        if (childWasCached) {
            if (curOwner is CborArray) {
                curOwner.cachedHash = computed
                curOwner.hasCachedHash = true
            } else {
                val mapOwner = curOwner as CborMap
                mapOwner.cachedHash = computed
                mapOwner.hasCachedHash = true
            }
        }
        if (sp == 0) {
            return computed
        }

        sp--
        val ow = owners!!
        val sr = sources!!
        val pv = pendingVals!!
        val st = ints!!
        curOwner = ow[sp]!!
        curSource = sr[sp]
        curPendingVal = pv[sp]
        ow[sp] = null
        sr[sp] = null
        pv[sp] = null
        val base = sp shl 2
        val packedKind = st[base]
        curKind = packedKind and 0xff
        curAwaitingKey = (packedKind and 0x100) != 0
        curCanCache = (packedKind and 0x200) != 0 && childWasCached
        curIndex = st[base + 1]
        curResult = st[base + 2]
        curKeyHash = st[base + 3]

        if (curKind == 0 || curKind == 4) {
            curResult = 31 * curResult + computed
        } else if (curAwaitingKey) {
            curKeyHash = computed
            curAwaitingKey = false
        } else {
            curResult += curKeyHash xor computed
        }
    }
}

@JvmSynthetic
internal fun containerEquals(
    left: CborDataItem,
    right: CborDataItem,
): Boolean {
    var stack: ArrayDeque<EqualityFrame>? = null
    var a = left
    var b = right
    var equal: Boolean
    while (true) {
        if (a === b) {
            equal = true
        } else if (cachedHashMismatch(a, b)) {
            equal = false
        } else if (!a.headerEquals(b)) {
            equal = false
        } else if (a is CborArray) {
            val listA = a.readOnlyItems()
            val listB = (b as CborArray).readOnlyItems()
            val n = listA.size
            if (n != listB.size) {
                equal = false
            } else if (n == 0) {
                equal = true
            } else {
                var idx = 0
                var mismatch = false
                var pushed = false
                while (idx < n - 1) {
                    val ca = listA[idx]
                    val cb = listB[idx]
                    idx++
                    if (ca === cb) continue
                    if (cachedHashMismatch(ca, cb)) {
                        mismatch = true
                        break
                    }
                    if (ca is CborArray || ca is CborMap || cb is CborArray || cb is CborMap) {
                        val frame = EqualityFrame.forArray(listA, listB, idx)
                        val s = stack ?: ArrayDeque<EqualityFrame>().also { stack = it }
                        s.addLast(frame)
                        a = ca
                        b = cb
                        pushed = true
                        break
                    }
                    if (ca != cb) {
                        mismatch = true
                        break
                    }
                }
                if (pushed) continue
                if (!mismatch) {
                    a = listA[n - 1]
                    b = listB[n - 1]
                    continue
                }
                equal = false
            }
        } else if (a is CborMap) {
            val mapA = a
            val mapB = b as CborMap
            val rawPairsA = mapA.internalEntryPairs()
            val rawPairsB = mapB.internalEntryPairs()
            if (rawPairsA == null) mapA.ensureMaterializedForRead()
            if (rawPairsB == null) mapB.ensureMaterializedForRead()
            val kvsA = if (rawPairsA == null) mapA.flatKvsOrNull() else null
            val kvsB = if (rawPairsB == null) mapB.flatKvsOrNull() else null
            val roA = if (rawPairsA == null && kvsA == null) mapA.mapStorageOrNull() else null
            val roB = if (rawPairsB == null && kvsB == null) mapB.mapStorageOrNull() else null
            val sizeA = rawPairsA?.size ?: if (kvsA != null) kvsA.size ushr 1 else roA!!.size
            val sizeB = rawPairsB?.size ?: if (kvsB != null) kvsB.size ushr 1 else roB!!.size
            if (sizeA != sizeB) {
                equal = false
            } else if (sizeA == 0) {
                equal = true
            } else if (sizeA == 1) {
                val kA: CborDataItem
                val vA: CborDataItem
                if (rawPairsA != null) {
                    val p = rawPairsA[0]
                    kA = p.first
                    vA = p.second
                } else if (kvsA != null) {
                    kA = kvsA[0]
                    vA = kvsA[1]
                } else {
                    val e = roA!!.entries.iterator().next()
                    kA = e.key
                    vA = e.value
                }
                val kB: CborDataItem
                val vB: CborDataItem
                if (rawPairsB != null) {
                    val p = rawPairsB[0]
                    kB = p.first
                    vB = p.second
                } else if (kvsB != null) {
                    kB = kvsB[0]
                    vB = kvsB[1]
                } else {
                    val e = roB!!.entries.iterator().next()
                    kB = e.key
                    vB = e.value
                }

                if (cachedHashMismatch(kA, kB) || cachedHashMismatch(vA, vB)) {
                    equal = false
                } else if (vA !is CborArray && vA !is CborMap && vB !is CborArray && vB !is CborMap) {
                    if (vA === vB || vA == vB) {
                        a = kA
                        b = kB
                        continue
                    }
                    equal = false
                } else if (kA !is CborArray && kA !is CborMap && kB !is CborArray && kB !is CborMap) {
                    if (kA === kB || kA == kB) {
                        a = vA
                        b = vB
                        continue
                    }
                    equal = false
                } else {
                    val frame = EqualityFrame.forSecondPair(vA, vB)
                    val s = stack ?: ArrayDeque<EqualityFrame>().also { stack = it }
                    s.addLast(frame)
                    a = kA
                    b = kB
                    continue
                }
            } else {
                val frame = EqualityFrame.forMultiMap(rawPairsA, kvsA, roA, rawPairsB, kvsB, roB, sizeA)
                if (frame.advance(true)) {
                    val s = stack ?: ArrayDeque<EqualityFrame>().also { stack = it }
                    s.addLast(frame)
                    a = frame.left!!
                    b = frame.right!!
                    continue
                }
                equal = frame.equal
            }
        } else {
            equal = a == b
        }

        while (true) {
            val s = stack
            if (s == null || s.isEmpty()) return equal
            val frame = s.last()
            if (frame.advance(equal)) {
                a = frame.left!!
                b = frame.right!!
                break
            }
            equal = frame.equal
            s.removeLast()
        }
    }
}

private class EqualityFrame private constructor(
    private val kind: Int, // 0: array, 1: secondPair, 2: multiMap
) {
    private var arrayA: List<CborDataItem>? = null
    private var arrayB: List<CborDataItem>? = null

    private var secondLeft: CborDataItem? = null
    private var secondRight: CborDataItem? = null

    private var kvsA: Array<CborDataItem>? = null
    private var kvsB: Array<CborDataItem>? = null
    private var bucketHeads: IntArray? = null
    private var nextInBucket: IntArray? = null
    private var bKeyHashes: IntArray? = null
    private var usedB: BooleanArray? = null
    private var bucketMask: Int = 0

    private var mapSize: Int = 0
    private var pairIndexA: Int = 0
    private var candidateIndexB: Int = -1
    private var keyHash: Int = 0
    private var index: Int = 0
    private var phase: Int = 0

    var equal: Boolean = true
        private set
    var left: CborDataItem? = null
        private set
    var right: CborDataItem? = null
        private set

    fun advance(previous: Boolean): Boolean {
        if (!equal) return false
        if (kind == 0) {
            if (!previous) {
                equal = false
                return false
            }
            val listA = arrayA!!
            val listB = arrayB!!
            val n = listA.size
            while (index < n) {
                val ca = listA[index]
                val cb = listB[index]
                index++
                if (ca === cb) continue
                if (cachedHashMismatch(ca, cb)) {
                    equal = false
                    return false
                }
                if (ca is CborArray || ca is CborMap || cb is CborArray || cb is CborMap) {
                    left = ca
                    right = cb
                    return true
                }
                if (ca != cb) {
                    equal = false
                    return false
                }
            }
            return false
        }
        if (kind == 1) {
            if (!previous) {
                equal = false
                return false
            }
            if (phase == 0) {
                left = secondLeft
                right = secondRight
                phase = 1
                return true
            }
            return false
        }

        val flatA = kvsA!!
        val flatB = kvsB!!
        val used = usedB!!
        val next = nextInBucket!!
        val hashes = bKeyHashes!!

        if (phase == 1 && previous) {
            left = flatA[(pairIndexA shl 1) + 1]
            right = flatB[(candidateIndexB shl 1) + 1]
            phase = 2
            return true
        }
        if (phase == 2) {
            if (previous) {
                used[candidateIndexB] = true
                pairIndexA++
                phase = 0
            } else {
                candidateIndexB = next[candidateIndexB]
                phase = 1
            }
        } else if (phase == 1) {
            candidateIndexB = next[candidateIndexB]
        }

        if (phase == 0) {
            if (pairIndexA >= mapSize) return false
            keyHash = flatA[pairIndexA shl 1].hashCode()
            candidateIndexB = bucketHeads!![mixMapEqBucket(keyHash) and bucketMask]
        }
        while (candidateIndexB >= 0) {
            if (!used[candidateIndexB] && hashes[candidateIndexB] == keyHash) {
                left = flatA[pairIndexA shl 1]
                right = flatB[candidateIndexB shl 1]
                phase = 1
                return true
            }
            candidateIndexB = next[candidateIndexB]
        }
        equal = false
        return false
    }

    companion object {
        fun forArray(
            listA: List<CborDataItem>,
            listB: List<CborDataItem>,
            nextIndex: Int,
        ): EqualityFrame =
            EqualityFrame(0).also {
                it.arrayA = listA
                it.arrayB = listB
                it.index = nextIndex
            }

        fun forSecondPair(
            secondA: CborDataItem,
            secondB: CborDataItem,
        ): EqualityFrame =
            EqualityFrame(1).also {
                it.secondLeft = secondA
                it.secondRight = secondB
            }

        fun forMultiMap(
            rawPairsA: List<Pair<CborDataItem, CborDataItem>>?,
            kvsA: Array<CborDataItem>?,
            roA: Map<CborDataItem, CborDataItem>?,
            rawPairsB: List<Pair<CborDataItem, CborDataItem>>?,
            kvsB: Array<CborDataItem>?,
            roB: Map<CborDataItem, CborDataItem>?,
            size: Int,
        ): EqualityFrame {
            val f = EqualityFrame(2)
            val flatA = extractFlatKvs(rawPairsA, kvsA, roA, size)
            val flatB = extractFlatKvs(rawPairsB, kvsB, roB, size)
            f.kvsA = flatA
            f.kvsB = flatB
            f.mapSize = size
            val bucketCount = Integer.highestOneBit((size * 2 - 1).coerceAtLeast(4))
            val mask = bucketCount - 1
            f.bucketMask = mask
            val heads = IntArray(bucketCount) { -1 }
            val next = IntArray(size)
            val hashes = IntArray(size)
            for (j in size - 1 downTo 0) {
                val h = flatB[j shl 1].hashCode()
                hashes[j] = h
                val bucket = mixMapEqBucket(h) and mask
                next[j] = heads[bucket]
                heads[bucket] = j
            }
            f.bucketHeads = heads
            f.nextInBucket = next
            f.bKeyHashes = hashes
            f.usedB = BooleanArray(size)
            return f
        }
    }
}

private fun extractFlatKvs(
    rawPairs: List<Pair<CborDataItem, CborDataItem>>?,
    kvs: Array<CborDataItem>?,
    roMap: Map<CborDataItem, CborDataItem>?,
    size: Int,
): Array<CborDataItem> {
    if (rawPairs != null) {
        @Suppress("UNCHECKED_CAST")
        val out = arrayOfNulls<CborDataItem>(size shl 1) as Array<CborDataItem>
        for (i in 0 until size) {
            val p = rawPairs[i]
            val base = i shl 1
            out[base] = p.first
            out[base + 1] = p.second
        }
        return out
    }
    if (kvs != null) {
        return kvs
    }
    val map = roMap!!

    @Suppress("UNCHECKED_CAST")
    val out = arrayOfNulls<CborDataItem>(size shl 1) as Array<CborDataItem>
    var pos = 0
    for ((k, v) in map) {
        out[pos++] = k
        out[pos++] = v
    }
    return out
}

private fun mixMapEqBucket(h: Int): Int {
    val x = h xor (h ushr 16)
    return x * -0x7a143595
}

private fun cachedHashMismatch(
    a: CborDataItem,
    b: CborDataItem,
): Boolean {
    val hashA =
        when (a) {
            is CborByteString -> if (a.hasCachedHash) a.cachedHash else return false
            is CborArray -> if (a.hasCachedHash) a.cachedHash else return false
            is CborMap -> if (a.hasCachedHash) a.cachedHash else return false
            else -> return false
        }
    val hashB =
        when (b) {
            is CborByteString -> if (b.hasCachedHash) b.cachedHash else return false
            is CborArray -> if (b.hasCachedHash) b.cachedHash else return false
            is CborMap -> if (b.hasCachedHash) b.cachedHash else return false
            else -> return false
        }
    return hashA != hashB
}
