package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborSliceParsers
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import java.util.Comparator
import java.util.function.BiFunction
import java.util.function.Function
import java.util.function.Predicate
import java.util.function.UnaryOperator

private val RELEASED_LAZY_WIRE: Any = Any()

internal class InvalidatingMutableList<E>(
    private val delegate: MutableList<E>,
    private val beforeInvalidate: (() -> Unit)? = null,
) : MutableList<E> {
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var owner: CborDataItem? = null

    @get:JvmSynthetic
    internal var mutationEpoch: Int = 0
        private set

    private fun onMutate() {
        mutationEpoch++
        beforeInvalidate?.invoke()
        owner?.invalidateCbor()
    }

    override val size: Int
        get() = delegate.size

    override fun isEmpty(): Boolean = delegate.isEmpty()

    override fun contains(element: E): Boolean = delegate.contains(element)

    override fun containsAll(elements: Collection<E>): Boolean = delegate.containsAll(elements)

    override fun get(index: Int): E = delegate[index]

    override fun indexOf(element: E): Int = delegate.indexOf(element)

    override fun lastIndexOf(element: E): Int = delegate.lastIndexOf(element)

    override fun add(element: E): Boolean = delegate.add(element).also { if (it) onMutate() }

    override fun add(
        index: Int,
        element: E,
    ) {
        delegate.add(index, element)
        onMutate()
    }

    override fun addAll(
        index: Int,
        elements: Collection<E>,
    ): Boolean = delegate.addAll(index, elements).also { if (it) onMutate() }

    override fun addAll(elements: Collection<E>): Boolean = delegate.addAll(elements).also { if (it) onMutate() }

    override fun set(
        index: Int,
        element: E,
    ): E = delegate.set(index, element).also { onMutate() }

    override fun removeAt(index: Int): E = delegate.removeAt(index).also { onMutate() }

    override fun remove(element: E): Boolean = delegate.remove(element).also { if (it) onMutate() }

    override fun removeAll(elements: Collection<E>): Boolean = delegate.removeAll(elements).also { if (it) onMutate() }

    override fun retainAll(elements: Collection<E>): Boolean = delegate.retainAll(elements).also { if (it) onMutate() }

    override fun clear() {
        delegate.clear()
        onMutate()
    }

    override fun removeIf(filter: Predicate<in E>): Boolean = delegate.removeIf(filter).also { if (it) onMutate() }

    override fun replaceAll(operator: UnaryOperator<E>) {
        delegate.replaceAll(operator)
        onMutate()
    }

    override fun sort(c: Comparator<in E>?) {
        java.util.Collections.sort(delegate, c)
        onMutate()
    }

    override fun iterator(): MutableIterator<E> = InvalidatingMutableIterator(delegate.iterator(), ::onMutate)

    override fun listIterator(): MutableListIterator<E> = InvalidatingMutableListIterator(delegate.listIterator(), ::onMutate)

    override fun listIterator(index: Int): MutableListIterator<E> =
        InvalidatingMutableListIterator(delegate.listIterator(index), ::onMutate)

    override fun subList(
        fromIndex: Int,
        toIndex: Int,
    ): MutableList<E> =
        InvalidatingMutableList(delegate.subList(fromIndex, toIndex), beforeInvalidate).also {
            it.owner = owner
        }

    override fun equals(other: Any?): Boolean = delegate == other

    override fun hashCode(): Int = delegate.hashCode()

    override fun toString(): String = delegate.toString()
}

internal class InvalidatingMutableMap<K, V>(
    private val delegate: MutableMap<K, V>,
) : MutableMap<K, V> {
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var owner: CborDataItem? = null

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var beforeInvalidate: (() -> Unit)? = null

    @get:JvmSynthetic
    internal var mutationEpoch: Int = 0
        private set

    private fun onMutate() {
        mutationEpoch++
        beforeInvalidate?.invoke()
        owner?.invalidateCbor()
    }

    override val size: Int
        get() = delegate.size

    override fun isEmpty(): Boolean = delegate.isEmpty()

    override fun containsKey(key: K): Boolean = delegate.containsKey(key)

    override fun containsValue(value: V): Boolean = delegate.containsValue(value)

    override fun get(key: K): V? = delegate[key]

    override fun getOrDefault(
        key: K,
        defaultValue: V,
    ): V = delegate.getOrDefault(key, defaultValue)

    override fun put(
        key: K,
        value: V,
    ): V? = delegate.put(key, value).also { onMutate() }

    override fun putAll(from: Map<out K, V>) {
        if (from.isNotEmpty()) {
            delegate.putAll(from)
            onMutate()
        }
    }

    override fun remove(key: K): V? {
        val sizeBefore = delegate.size
        val removed = delegate.remove(key)
        if (removed != null || delegate.size != sizeBefore) {
            onMutate()
        }
        return removed
    }

    override fun remove(
        key: K,
        value: V,
    ): Boolean = delegate.remove(key, value).also { if (it) onMutate() }

    override fun clear() {
        delegate.clear()
        onMutate()
    }

    override fun putIfAbsent(
        key: K,
        value: V,
    ): V? {
        val sizeBefore = delegate.size
        return delegate.putIfAbsent(key, value).also {
            if (it == null || delegate.size != sizeBefore) {
                onMutate()
            }
        }
    }

    override fun replace(
        key: K,
        oldValue: V,
        newValue: V,
    ): Boolean = delegate.replace(key, oldValue, newValue).also { if (it) onMutate() }

    override fun replace(
        key: K,
        value: V,
    ): V? {
        val hadKey = delegate.containsKey(key)
        return delegate.replace(key, value).also {
            if (hadKey) {
                onMutate()
            }
        }
    }

    override fun replaceAll(function: BiFunction<in K, in V, out V>) {
        delegate.replaceAll(function)
        onMutate()
    }

    override fun computeIfAbsent(
        key: K,
        mappingFunction: Function<in K, out V>,
    ): V {
        var invoked = false
        return delegate.computeIfAbsent(key) { k ->
            invoked = true
            mappingFunction.apply(k)
        }.also {
            if (invoked) {
                onMutate()
            }
        }
    }

    override fun computeIfPresent(
        key: K,
        remappingFunction: BiFunction<in K, in V & Any, out V?>,
    ): V? {
        var invoked = false
        return delegate.computeIfPresent(key) { k, v ->
            invoked = true
            remappingFunction.apply(k, v)
        }.also {
            if (invoked) {
                onMutate()
            }
        }
    }

    override fun compute(
        key: K,
        remappingFunction: BiFunction<in K, in V?, out V?>,
    ): V? = delegate.compute(key, remappingFunction).also { onMutate() }

    override fun merge(
        key: K,
        value: V & Any,
        remappingFunction: BiFunction<in V & Any, in V & Any, out V?>,
    ): V? = delegate.merge(key, value, remappingFunction).also { onMutate() }

    override val keys: MutableSet<K>
        get() = InvalidatingMutableSet(delegate.keys, ::onMutate)

    override val values: MutableCollection<V>
        get() = InvalidatingMutableCollection(delegate.values, ::onMutate)

    override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
        get() = InvalidatingEntrySet(delegate.entries, ::onMutate)

    override fun equals(other: Any?): Boolean = delegate == other

    override fun hashCode(): Int = delegate.hashCode()

    override fun toString(): String = delegate.toString()
}

internal open class InvalidatingMutableCollection<E>(
    private val delegate: MutableCollection<E>,
    protected val onMutate: () -> Unit,
) : MutableCollection<E> {
    override val size: Int
        get() = delegate.size

    override fun isEmpty(): Boolean = delegate.isEmpty()

    override fun contains(element: E): Boolean = delegate.contains(element)

    override fun containsAll(elements: Collection<E>): Boolean = delegate.containsAll(elements)

    override fun add(element: E): Boolean = delegate.add(element).also { if (it) onMutate() }

    override fun addAll(elements: Collection<E>): Boolean = delegate.addAll(elements).also { if (it) onMutate() }

    override fun remove(element: E): Boolean = delegate.remove(element).also { if (it) onMutate() }

    override fun removeAll(elements: Collection<E>): Boolean = delegate.removeAll(elements).also { if (it) onMutate() }

    override fun retainAll(elements: Collection<E>): Boolean = delegate.retainAll(elements).also { if (it) onMutate() }

    override fun clear() {
        delegate.clear()
        onMutate()
    }

    override fun removeIf(filter: Predicate<in E>): Boolean = delegate.removeIf(filter).also { if (it) onMutate() }

    override fun iterator(): MutableIterator<E> = InvalidatingMutableIterator(delegate.iterator(), onMutate)

    override fun equals(other: Any?): Boolean = delegate == other

    override fun hashCode(): Int = delegate.hashCode()

    override fun toString(): String = delegate.toString()
}

internal class InvalidatingMutableSet<E>(
    delegate: MutableSet<E>,
    onMutate: () -> Unit,
) : InvalidatingMutableCollection<E>(delegate, onMutate), MutableSet<E>

internal class InvalidatingEntrySet<K, V>(
    private val delegate: MutableSet<MutableMap.MutableEntry<K, V>>,
    private val onMutate: () -> Unit,
    private val onEntryValueSet: ((K, V) -> Unit)? = null,
) : AbstractMutableSet<MutableMap.MutableEntry<K, V>>() {
    override val size: Int
        get() = delegate.size

    override fun isEmpty(): Boolean = delegate.isEmpty()

    override fun contains(element: MutableMap.MutableEntry<K, V>): Boolean = delegate.contains(element)

    override fun add(element: MutableMap.MutableEntry<K, V>): Boolean = delegate.add(element).also { if (it) onMutate() }

    override fun remove(element: MutableMap.MutableEntry<K, V>): Boolean = delegate.remove(element).also { if (it) onMutate() }

    override fun clear() {
        delegate.clear()
        onMutate()
    }

    override fun removeIf(filter: Predicate<in MutableMap.MutableEntry<K, V>>): Boolean =
        delegate.removeIf(filter).also { if (it) onMutate() }

    override fun iterator(): MutableIterator<MutableMap.MutableEntry<K, V>> {
        val rawIterator = delegate.iterator()
        return object : MutableIterator<MutableMap.MutableEntry<K, V>> {
            override fun hasNext(): Boolean = rawIterator.hasNext()

            override fun next(): MutableMap.MutableEntry<K, V> =
                InvalidatingMutableEntry(rawIterator.next(), onMutate, onEntryValueSet)

            override fun remove() {
                rawIterator.remove()
                onMutate()
            }
        }
    }
}

private class InvalidatingMutableEntry<K, V>(
    private val delegate: MutableMap.MutableEntry<K, V>,
    private val onMutate: () -> Unit,
    private val onEntryValueSet: ((K, V) -> Unit)? = null,
) : MutableMap.MutableEntry<K, V> {
    override val key: K
        get() = delegate.key

    override val value: V
        get() = delegate.value

    override fun setValue(newValue: V): V {
        val prev = delegate.setValue(newValue)
        val callback = onEntryValueSet
        if (callback != null) {
            callback(delegate.key, newValue)
        } else {
            onMutate()
        }
        return prev
    }

    override fun equals(other: Any?): Boolean = delegate == other

    override fun hashCode(): Int = delegate.hashCode()

    override fun toString(): String = delegate.toString()
}

internal class InvalidatingMutableIterator<E>(
    private val delegate: MutableIterator<E>,
    private val onMutate: () -> Unit,
) : MutableIterator<E> {
    override fun hasNext(): Boolean = delegate.hasNext()

    override fun next(): E = delegate.next()

    override fun remove() {
        delegate.remove()
        onMutate()
    }
}

internal class InvalidatingMutableListIterator<E>(
    private val delegate: MutableListIterator<E>,
    private val onMutate: () -> Unit,
) : MutableListIterator<E> {
    override fun hasNext(): Boolean = delegate.hasNext()

    override fun next(): E = delegate.next()

    override fun hasPrevious(): Boolean = delegate.hasPrevious()

    override fun previous(): E = delegate.previous()

    override fun nextIndex(): Int = delegate.nextIndex()

    override fun previousIndex(): Int = delegate.previousIndex()

    override fun remove() {
        delegate.remove()
        onMutate()
    }

    override fun set(element: E) {
        delegate.set(element)
        onMutate()
    }

    override fun add(element: E) {
        delegate.add(element)
        onMutate()
    }
}

internal class LazySliceMutableList(
    private var wire: Any,
    private var wireOffset: Int,
    private var wireLength: Int,
    private val headerLen: Int,
    private val chunked: Boolean,
    private var knownCount: Int,
    private val config: CborDecoderConfig,
    private val containerParsedDepth: Int,
    private val unmodifiableMaps: Boolean,
    private val preserveAstFidelity: Boolean = false,
) : MutableList<CborDataItem> {
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var owner: CborArray? = null

    private var materialized: ArrayList<CborDataItem>? = null

    @get:JvmSynthetic
    internal val isMaterialized: Boolean
        get() = materialized != null

    @get:JvmSynthetic
    internal val mayContainDuplicatePairs: Boolean
        get() = !isMaterialized && config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL && knownCount != 0

    @get:JvmSynthetic
    internal val tracksDroppedDuplicatePolicy: Boolean
        get() =
            config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_FIRST ||
                config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var droppedDuplicateChecked: Boolean = false

    @get:JvmSynthetic
    internal val mayContainDroppedDuplicates: Boolean
        get() = !isMaterialized && knownCount != 0 && tracksDroppedDuplicatePolicy

    @JvmSynthetic
    internal fun rebaseHeapSlice(
        newWire: ByteArray,
        offsetDelta: Int,
    ) {
        if (materialized == null && wire !== RELEASED_LAZY_WIRE && wire !== newWire) {
            wire = newWire
            wireOffset += offsetDelta
        }
    }

    @JvmSynthetic
    internal fun rebaseRawWire(
        newWire: Any,
        newOffset: Int,
        newLength: Int,
    ) {
        if (materialized == null && wire !== RELEASED_LAZY_WIRE) {
            wire = newWire
            wireOffset = newOffset
            wireLength =
                if (newLength >= 0) {
                    newLength
                } else {
                    (newWire as java.lang.foreign.MemorySegment).byteSize().toInt()
                }
        }
    }

    @JvmSynthetic
    internal fun copyForDetachedWire(
        newWire: Any,
        newOffset: Int,
        newLength: Int,
        newUnmodifiableMaps: Boolean,
    ): LazySliceMutableList =
        LazySliceMutableList(
            wire = newWire,
            wireOffset = newOffset,
            wireLength =
                if (newLength >= 0) {
                    newLength
                } else {
                    (newWire as java.lang.foreign.MemorySegment).byteSize().toInt()
                },
            headerLen = headerLen,
            chunked = chunked,
            knownCount = knownCount,
            config = config,
            containerParsedDepth = containerParsedDepth,
            unmodifiableMaps = newUnmodifiableMaps,
            preserveAstFidelity = preserveAstFidelity,
        )

    @JvmSynthetic
    internal fun ensureMaterialized(): ArrayList<CborDataItem> {
        val existing = materialized
        if (existing != null) return existing
        val built =
            if (knownCount == 0) {
                ArrayList(0)
            } else {
                CborSliceParsers.materializeLazyArrayChildren(
                    wire = wire,
                    wireOffset = wireOffset,
                    wireLength = wireLength,
                    headerLen = headerLen,
                    chunked = chunked,
                    knownCount = knownCount,
                    config = config,
                    containerParsedDepth = containerParsedDepth,
                    unmodifiableMaps = unmodifiableMaps,
                    owner = owner,
                    preserveAstFidelity = preserveAstFidelity,
                )
            }
        materialized = built
        knownCount = built.size
        wire = RELEASED_LAZY_WIRE
        return built
    }

    override val size: Int
        get() {
            val m = materialized
            if (m != null) return m.size
            if (knownCount >= 0) return knownCount
            return ensureMaterialized().size
        }

    override fun isEmpty(): Boolean {
        val m = materialized
        if (m != null) return m.isEmpty()
        if (knownCount >= 0) return knownCount == 0
        return ensureMaterialized().isEmpty()
    }

    override fun contains(element: CborDataItem): Boolean = ensureMaterialized().contains(element)

    override fun containsAll(elements: Collection<CborDataItem>): Boolean = ensureMaterialized().containsAll(elements)

    override fun get(index: Int): CborDataItem = ensureMaterialized()[index]

    override fun indexOf(element: CborDataItem): Int = ensureMaterialized().indexOf(element)

    override fun lastIndexOf(element: CborDataItem): Int = ensureMaterialized().lastIndexOf(element)

    override fun add(element: CborDataItem): Boolean =
        ensureMaterialized().add(element).also { if (it) owner?.invalidateCbor() }

    override fun add(
        index: Int,
        element: CborDataItem,
    ) {
        ensureMaterialized().add(index, element)
        owner?.invalidateCbor()
    }

    override fun addAll(
        index: Int,
        elements: Collection<CborDataItem>,
    ): Boolean = ensureMaterialized().addAll(index, elements).also { if (it) owner?.invalidateCbor() }

    override fun addAll(elements: Collection<CborDataItem>): Boolean =
        ensureMaterialized().addAll(elements).also { if (it) owner?.invalidateCbor() }

    override fun set(
        index: Int,
        element: CborDataItem,
    ): CborDataItem = ensureMaterialized().set(index, element).also { owner?.invalidateCbor() }

    override fun removeAt(index: Int): CborDataItem =
        ensureMaterialized().removeAt(index).also { owner?.invalidateCbor() }

    override fun remove(element: CborDataItem): Boolean =
        ensureMaterialized().remove(element).also { if (it) owner?.invalidateCbor() }

    override fun removeAll(elements: Collection<CborDataItem>): Boolean =
        ensureMaterialized().removeAll(elements).also { if (it) owner?.invalidateCbor() }

    override fun retainAll(elements: Collection<CborDataItem>): Boolean =
        ensureMaterialized().retainAll(elements).also { if (it) owner?.invalidateCbor() }

    override fun clear() {
        val m = materialized
        if (m != null) {
            m.clear()
        } else {
            materialized = ArrayList(0)
            knownCount = 0
            wire = RELEASED_LAZY_WIRE
        }
        owner?.invalidateCbor()
    }

    override fun removeIf(filter: Predicate<in CborDataItem>): Boolean =
        ensureMaterialized().removeIf(filter).also { if (it) owner?.invalidateCbor() }

    override fun replaceAll(operator: UnaryOperator<CborDataItem>) {
        ensureMaterialized().replaceAll(operator)
        owner?.invalidateCbor()
    }

    override fun sort(c: Comparator<in CborDataItem>?) {
        java.util.Collections.sort(ensureMaterialized(), c)
        owner?.invalidateCbor()
    }

    override fun iterator(): MutableIterator<CborDataItem> = ensureMaterialized().iterator()

    override fun listIterator(): MutableListIterator<CborDataItem> = ensureMaterialized().listIterator()

    override fun listIterator(index: Int): MutableListIterator<CborDataItem> = ensureMaterialized().listIterator(index)

    override fun subList(
        fromIndex: Int,
        toIndex: Int,
    ): MutableList<CborDataItem> = ensureMaterialized().subList(fromIndex, toIndex)

    override fun equals(other: Any?): Boolean = ensureMaterialized() == other

    override fun hashCode(): Int = ensureMaterialized().hashCode()

    override fun toString(): String = ensureMaterialized().toString()
}

internal class LazySliceMutableMap(
    private var wire: Any,
    private var wireOffset: Int,
    private var wireLength: Int,
    private val headerLen: Int,
    private val chunked: Boolean,
    private var knownUniqueCount: Int,
    private val config: CborDecoderConfig,
    private val containerParsedDepth: Int,
    private val unmodifiable: Boolean,
    private val preserveAstFidelity: Boolean = false,
) : MutableMap<CborDataItem, CborDataItem> {
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var owner: CborMap? = null

    private var materialized: MutableMap<CborDataItem, CborDataItem>? = null

    @get:JvmSynthetic
    internal val isMaterialized: Boolean
        get() = materialized != null

    @get:JvmSynthetic
    internal val mayContainDuplicatePairs: Boolean
        get() = !isMaterialized && config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_ALL && knownUniqueCount != 0

    @get:JvmSynthetic
    internal val tracksDroppedDuplicatePolicy: Boolean
        get() =
            config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.KEEP_FIRST ||
                config.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var droppedDuplicateChecked: Boolean = false

    @get:JvmSynthetic
    internal val mayContainDroppedDuplicates: Boolean
        get() = !isMaterialized && knownUniqueCount != 0 && tracksDroppedDuplicatePolicy

    @JvmSynthetic
    internal fun rebaseHeapSlice(
        newWire: ByteArray,
        offsetDelta: Int,
    ) {
        if (materialized == null && wire !== RELEASED_LAZY_WIRE && wire !== newWire) {
            wire = newWire
            wireOffset += offsetDelta
        }
    }

    @JvmSynthetic
    internal fun rebaseRawWire(
        newWire: Any,
        newOffset: Int,
        newLength: Int,
    ) {
        if (materialized == null && wire !== RELEASED_LAZY_WIRE) {
            wire = newWire
            wireOffset = newOffset
            wireLength =
                if (newLength >= 0) {
                    newLength
                } else {
                    (newWire as java.lang.foreign.MemorySegment).byteSize().toInt()
                }
        }
    }

    @JvmSynthetic
    internal fun copyForDetachedWire(
        newWire: Any,
        newOffset: Int,
        newLength: Int,
        newUnmodifiable: Boolean,
    ): LazySliceMutableMap =
        LazySliceMutableMap(
            wire = newWire,
            wireOffset = newOffset,
            wireLength =
                if (newLength >= 0) {
                    newLength
                } else {
                    (newWire as java.lang.foreign.MemorySegment).byteSize().toInt()
                },
            headerLen = headerLen,
            chunked = chunked,
            knownUniqueCount = knownUniqueCount,
            config = config,
            containerParsedDepth = containerParsedDepth,
            unmodifiable = newUnmodifiable,
            preserveAstFidelity = preserveAstFidelity,
        )

    @Suppress("UNCHECKED_CAST")
    @JvmSynthetic
    internal fun ensureMaterialized(): MutableMap<CborDataItem, CborDataItem> {
        val existing = materialized
        if (existing != null) return existing
        val rawMap: LinkedHashMap<CborDataItem, CborDataItem> =
            if (knownUniqueCount == 0) {
                LinkedHashMap(0)
            } else {
                CborSliceParsers.materializeLazyMapEntries(
                    wire = wire,
                    wireOffset = wireOffset,
                    wireLength = wireLength,
                    headerLen = headerLen,
                    chunked = chunked,
                    knownUniqueCount = knownUniqueCount,
                    config = config,
                    containerParsedDepth = containerParsedDepth,
                    unmodifiableMaps = unmodifiable,
                    owner = owner,
                    preserveAstFidelity = preserveAstFidelity,
                )
            }
        val wrapped: MutableMap<CborDataItem, CborDataItem> =
            if (unmodifiable) {
                java.util.Collections.unmodifiableMap(rawMap) as MutableMap<CborDataItem, CborDataItem>
            } else {
                rawMap
            }
        materialized = wrapped
        knownUniqueCount = wrapped.size
        wire = RELEASED_LAZY_WIRE
        return wrapped
    }

    override val size: Int
        get() {
            val m = materialized
            if (m != null) return m.size
            if (knownUniqueCount >= 0) return knownUniqueCount
            return ensureMaterialized().size
        }

    override fun isEmpty(): Boolean {
        val m = materialized
        if (m != null) return m.isEmpty()
        if (knownUniqueCount >= 0) return knownUniqueCount == 0
        return ensureMaterialized().isEmpty()
    }

    override fun containsKey(key: CborDataItem): Boolean = ensureMaterialized().containsKey(key)

    override fun containsValue(value: CborDataItem): Boolean = ensureMaterialized().containsValue(value)

    override fun get(key: CborDataItem): CborDataItem? = ensureMaterialized()[key]

    override fun getOrDefault(
        key: CborDataItem,
        defaultValue: CborDataItem,
    ): CborDataItem = ensureMaterialized().getOrDefault(key, defaultValue)

    override fun put(
        key: CborDataItem,
        value: CborDataItem,
    ): CborDataItem? = ensureMaterialized().put(key, value).also { owner?.onMapMutate() }

    override fun putAll(from: Map<out CborDataItem, CborDataItem>) {
        if (unmodifiable) throw UnsupportedOperationException()
        if (from.isNotEmpty()) {
            ensureMaterialized().putAll(from)
            owner?.onMapMutate()
        }
    }

    override fun remove(key: CborDataItem): CborDataItem? {
        val map = ensureMaterialized()
        val sizeBefore = map.size
        val removed = map.remove(key)
        if (removed != null || map.size != sizeBefore) {
            owner?.onMapMutate()
        }
        return removed
    }

    override fun remove(
        key: CborDataItem,
        value: CborDataItem,
    ): Boolean = ensureMaterialized().remove(key, value).also { if (it) owner?.onMapMutate() }

    override fun clear() {
        if (unmodifiable) throw UnsupportedOperationException()
        val m = materialized
        if (m != null) {
            m.clear()
        } else {
            materialized = LinkedHashMap(0)
            knownUniqueCount = 0
            wire = RELEASED_LAZY_WIRE
        }
        owner?.onMapMutate()
    }

    override val keys: MutableSet<CborDataItem>
        get() = ensureMaterialized().keys

    override val values: MutableCollection<CborDataItem>
        get() = ensureMaterialized().values

    override val entries: MutableSet<MutableMap.MutableEntry<CborDataItem, CborDataItem>>
        get() = ensureMaterialized().entries

    override fun forEach(action: java.util.function.BiConsumer<in CborDataItem, in CborDataItem>) {
        ensureMaterialized().forEach(action)
    }

    override fun equals(other: Any?): Boolean = ensureMaterialized() == other

    override fun hashCode(): Int = ensureMaterialized().hashCode()

    override fun toString(): String = ensureMaterialized().toString()
}

internal class LazySliceByteChunkList(
    private var wire: Any,
    private var wireOffset: Int,
    private var wireLength: Int,
    private val headerLen: Int,
) : MutableList<CborByteString> {
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var owner: CborByteString? = null

    private var materialized: ArrayList<CborByteString>? = null

    @get:JvmSynthetic
    internal val isMaterialized: Boolean
        get() = materialized != null

    @JvmSynthetic
    internal fun rebaseHeapSlice(
        newWire: ByteArray,
        offsetDelta: Int,
    ) {
        if (materialized == null && wire !== RELEASED_LAZY_WIRE && wire !== newWire) {
            wire = newWire
            wireOffset += offsetDelta
        }
    }

    @JvmSynthetic
    internal fun rebaseRawWire(
        newWire: Any,
        newOffset: Int,
        newLength: Int,
    ) {
        if (materialized == null && wire !== RELEASED_LAZY_WIRE) {
            wire = newWire
            wireOffset = newOffset
            wireLength =
                if (newLength >= 0) {
                    newLength
                } else {
                    (newWire as java.lang.foreign.MemorySegment).byteSize().toInt()
                }
        }
    }

    @JvmSynthetic
    internal fun copyForDetachedWire(
        newWire: Any,
        newOffset: Int,
        newLength: Int,
    ): LazySliceByteChunkList =
        LazySliceByteChunkList(
            wire = newWire,
            wireOffset = newOffset,
            wireLength =
                if (newLength >= 0) {
                    newLength
                } else {
                    (newWire as java.lang.foreign.MemorySegment).byteSize().toInt()
                },
            headerLen = headerLen,
        )

    @JvmSynthetic
    internal fun ensureMaterialized(): ArrayList<CborByteString> {
        val existing = materialized
        if (existing != null) return existing
        val parent = owner
        val built =
            CborSliceParsers.materializeLazyByteChunks(
                wire = wire,
                wireOffset = wireOffset,
                wireLength = wireLength,
                headerLen = headerLen,
                owner = parent,
            )
        if (parent != null) {
            for (i in 0 until built.size) {
                built[i].addCachedParent(parent)
            }
        }
        materialized = built
        wire = RELEASED_LAZY_WIRE
        return built
    }

    override val size: Int
        get() = ensureMaterialized().size

    override fun isEmpty(): Boolean = ensureMaterialized().isEmpty()

    override fun contains(element: CborByteString): Boolean = ensureMaterialized().contains(element)

    override fun containsAll(elements: Collection<CborByteString>): Boolean = ensureMaterialized().containsAll(elements)

    override fun get(index: Int): CborByteString = ensureMaterialized()[index]

    override fun indexOf(element: CborByteString): Int = ensureMaterialized().indexOf(element)

    override fun lastIndexOf(element: CborByteString): Int = ensureMaterialized().lastIndexOf(element)

    override fun add(element: CborByteString): Boolean = ensureMaterialized().add(element)

    override fun add(
        index: Int,
        element: CborByteString,
    ) {
        ensureMaterialized().add(index, element)
    }

    override fun addAll(
        index: Int,
        elements: Collection<CborByteString>,
    ): Boolean = ensureMaterialized().addAll(index, elements)

    override fun addAll(elements: Collection<CborByteString>): Boolean = ensureMaterialized().addAll(elements)

    override fun set(
        index: Int,
        element: CborByteString,
    ): CborByteString = ensureMaterialized().set(index, element)

    override fun removeAt(index: Int): CborByteString = ensureMaterialized().removeAt(index)

    override fun remove(element: CborByteString): Boolean = ensureMaterialized().remove(element)

    override fun removeAll(elements: Collection<CborByteString>): Boolean = ensureMaterialized().removeAll(elements)

    override fun retainAll(elements: Collection<CborByteString>): Boolean = ensureMaterialized().retainAll(elements)

    override fun clear() {
        val m = materialized
        if (m != null) {
            m.clear()
        } else {
            materialized = ArrayList(0)
            wire = RELEASED_LAZY_WIRE
        }
    }

    override fun iterator(): MutableIterator<CborByteString> = ensureMaterialized().iterator()

    override fun listIterator(): MutableListIterator<CborByteString> = ensureMaterialized().listIterator()

    override fun listIterator(index: Int): MutableListIterator<CborByteString> = ensureMaterialized().listIterator(index)

    override fun subList(
        fromIndex: Int,
        toIndex: Int,
    ): MutableList<CborByteString> = ensureMaterialized().subList(fromIndex, toIndex)

    override fun equals(other: Any?): Boolean = ensureMaterialized() == other

    override fun hashCode(): Int = ensureMaterialized().hashCode()

    override fun toString(): String = ensureMaterialized().toString()
}

internal class LazySliceTextChunkList(
    private var wire: Any,
    private var wireOffset: Int,
    private var wireLength: Int,
    private val headerLen: Int,
) : MutableList<CborTextString> {
    private var materialized: ArrayList<CborTextString>? = null

    @get:JvmSynthetic
    internal val isMaterialized: Boolean
        get() = materialized != null

    @JvmSynthetic
    internal fun rebaseHeapSlice(
        newWire: ByteArray,
        offsetDelta: Int,
    ) {
        if (materialized == null && wire !== RELEASED_LAZY_WIRE && wire !== newWire) {
            wire = newWire
            wireOffset += offsetDelta
        }
    }

    @JvmSynthetic
    internal fun rebaseRawWire(
        newWire: Any,
        newOffset: Int,
        newLength: Int,
    ) {
        if (materialized == null && wire !== RELEASED_LAZY_WIRE) {
            wire = newWire
            wireOffset = newOffset
            wireLength =
                if (newLength >= 0) {
                    newLength
                } else {
                    (newWire as java.lang.foreign.MemorySegment).byteSize().toInt()
                }
        }
    }

    @JvmSynthetic
    internal fun copyForDetachedWire(
        newWire: Any,
        newOffset: Int,
        newLength: Int,
    ): LazySliceTextChunkList =
        LazySliceTextChunkList(
            wire = newWire,
            wireOffset = newOffset,
            wireLength =
                if (newLength >= 0) {
                    newLength
                } else {
                    (newWire as java.lang.foreign.MemorySegment).byteSize().toInt()
                },
            headerLen = headerLen,
        )

    @JvmSynthetic
    internal fun ensureMaterialized(): ArrayList<CborTextString> {
        val existing = materialized
        if (existing != null) return existing
        val built =
            CborSliceParsers.materializeLazyTextChunks(
                wire = wire,
                wireOffset = wireOffset,
                wireLength = wireLength,
                headerLen = headerLen,
            )
        materialized = built
        wire = RELEASED_LAZY_WIRE
        return built
    }

    override val size: Int
        get() = ensureMaterialized().size

    override fun isEmpty(): Boolean = ensureMaterialized().isEmpty()

    override fun contains(element: CborTextString): Boolean = ensureMaterialized().contains(element)

    override fun containsAll(elements: Collection<CborTextString>): Boolean = ensureMaterialized().containsAll(elements)

    override fun get(index: Int): CborTextString = ensureMaterialized()[index]

    override fun indexOf(element: CborTextString): Int = ensureMaterialized().indexOf(element)

    override fun lastIndexOf(element: CborTextString): Int = ensureMaterialized().lastIndexOf(element)

    override fun add(element: CborTextString): Boolean = ensureMaterialized().add(element)

    override fun add(
        index: Int,
        element: CborTextString,
    ) {
        ensureMaterialized().add(index, element)
    }

    override fun addAll(
        index: Int,
        elements: Collection<CborTextString>,
    ): Boolean = ensureMaterialized().addAll(index, elements)

    override fun addAll(elements: Collection<CborTextString>): Boolean = ensureMaterialized().addAll(elements)

    override fun set(
        index: Int,
        element: CborTextString,
    ): CborTextString = ensureMaterialized().set(index, element)

    override fun removeAt(index: Int): CborTextString = ensureMaterialized().removeAt(index)

    override fun remove(element: CborTextString): Boolean = ensureMaterialized().remove(element)

    override fun removeAll(elements: Collection<CborTextString>): Boolean = ensureMaterialized().removeAll(elements)

    override fun retainAll(elements: Collection<CborTextString>): Boolean = ensureMaterialized().retainAll(elements)

    override fun clear() {
        val m = materialized
        if (m != null) {
            m.clear()
        } else {
            materialized = ArrayList(0)
            wire = RELEASED_LAZY_WIRE
        }
    }

    override fun iterator(): MutableIterator<CborTextString> = ensureMaterialized().iterator()

    override fun listIterator(): MutableListIterator<CborTextString> = ensureMaterialized().listIterator()

    override fun listIterator(index: Int): MutableListIterator<CborTextString> = ensureMaterialized().listIterator(index)

    override fun subList(
        fromIndex: Int,
        toIndex: Int,
    ): MutableList<CborTextString> = ensureMaterialized().subList(fromIndex, toIndex)

    override fun equals(other: Any?): Boolean = ensureMaterialized() == other

    override fun hashCode(): Int = ensureMaterialized().hashCode()

    override fun toString(): String = ensureMaterialized().toString()
}
