package technology.westberg.kotlinx.cbor.cardano.samples

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.CardanoCbor
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.CborOrderedMap
import technology.westberg.kotlinx.cbor.cardano.CborSet
import technology.westberg.kotlinx.cbor.cardano.PlutusData
import technology.westberg.kotlinx.cbor.cardano.UnitInterval
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTransactionReader
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxInput
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue

fun main() {
    val datum =
        PlutusData.constrOf(
            0L,
            PlutusData.I(42L),
            PlutusData.bytesOf(ByteArray(70) { 0xab.toByte() }),
        )
    val datumCbor = datum.encodeCanonicalToByteArray()
    val datumDecoded = CardanoCbor.CONWAY.decodePlutusData(datumCbor)
    val datumJson = datum.toJson(pretty = true)
    check(datumDecoded == datum && PlutusData.fromJson(datumJson) == datum)

    val set = CborSet.of(listOf(10L, 20L))
    val ordered = CborOrderedMap.ofNonEmpty(listOf("b" to 1L, "a" to 2L))
    val interval = UnitInterval.of(1L, 2L)
    check(CardanoCbor.DIJKSTRA.decodeUnitInterval(interval.encodeToByteArray()) == interval)
    check(set.size == 2 && ordered.size == 2)

    val txBodyMap = CborMap()
    txBodyMap.put(0L, CborArray(mutableListOf(CardanoTxInput(ByteArray(32), 0L).toDataItem())))
    val txOutputMap = CborMap()
    val enterpriseAddr = ByteArray(29) { if (it == 0) 0x61 else 0 }
    txOutputMap.put(0L, CborByteString(LongByteBuffer.wrap(enterpriseAddr)))
    txOutputMap.put(1L, CborInteger(2_000_000L))
    txBodyMap.put(1L, CborArray(mutableListOf(txOutputMap)))
    txBodyMap.put(2L, CborInteger(170_000L))
    val txTuple =
        CborArray(
            mutableListOf(txBodyMap, CborMap(), CborSimpleValue.TRUE, CborSimpleValue.NULL),
        )
    val txCborBytes = Cbor.DEFAULT.encodeToByteArray(txTuple)

    val rawTx = CardanoTransactionReader.decode(txCborBytes, CardanoEra.CONWAY)
    val exactTxBodyBytes = rawTx.value.body.rawBytes()
    check(exactTxBodyBytes.isNotEmpty() && rawTx.value.body.value.feeU64 == 170_000uL)
}
