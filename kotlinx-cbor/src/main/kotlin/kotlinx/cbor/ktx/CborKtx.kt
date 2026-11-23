package kotlinx.cbor.ktx

import kotlinx.cbor.CanonicalSortOrder
import kotlinx.cbor.canonical.CanonicalMap
import kotlinx.cbor.canonical.canonicalMapOf
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborMap
import kotlinx.cbor.model.CborTag

fun cborArray(
    tag: CborTag? = null,
    block: MutableList<CborDataItem>.() -> Unit
): CborArray {
    val items = mutableListOf<CborDataItem>()
    items.block()
    return CborArray(items, tag)
}

fun cborMap(
    canonical: Boolean = true,
    tag: CborTag? = null,
    block: MutableList<Pair<CborDataItem, CborDataItem>>.() -> Unit
): CborMap {
    val items =
        if (canonical) {
            canonicalMapOf()
        } else {
            mutableMapOf()
        }
    val pairs = mutableListOf<Pair<CborDataItem, CborDataItem>>()
    pairs.block()
    items.putAll(pairs)
    return CborMap(items, tag)
}

fun cborMap(
    sortOrder: CanonicalSortOrder,
    tag: CborTag? = null,
    block: MutableList<Pair<CborDataItem, CborDataItem>>.() -> Unit
): CborMap {
    val items = CanonicalMap(sortOrder)
    val pairs = mutableListOf<Pair<CborDataItem, CborDataItem>>()
    pairs.block()
    items.putAll(pairs)
    return CborMap(items, tag)
}
