package technology.westberg.kotlinx.cbor.model

import java.util.Comparator
import java.util.function.BiFunction
import java.util.function.Function
import java.util.function.Predicate
import java.util.function.UnaryOperator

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

            override fun next(): MutableMap.MutableEntry<K, V> = InvalidatingMutableEntry(rawIterator.next(), onMutate)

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
) : MutableMap.MutableEntry<K, V> {
    override val key: K
        get() = delegate.key

    override val value: V
        get() = delegate.value

    override fun setValue(newValue: V): V = delegate.setValue(newValue).also { onMutate() }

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
