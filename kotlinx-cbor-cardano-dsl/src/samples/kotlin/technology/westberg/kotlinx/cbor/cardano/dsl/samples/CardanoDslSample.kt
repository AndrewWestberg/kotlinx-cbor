package technology.westberg.kotlinx.cbor.cardano.dsl.samples

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.cardano.CardanoCbor
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.dsl.cardanoTxBody
import technology.westberg.kotlinx.cbor.cardano.dsl.cborSet
import technology.westberg.kotlinx.cbor.cardano.dsl.encodeToByteArray
import technology.westberg.kotlinx.cbor.cardano.dsl.nativeScript
import technology.westberg.kotlinx.cbor.cardano.dsl.plutusData
import technology.westberg.kotlinx.cbor.cardano.dsl.toDataItem
import technology.westberg.kotlinx.cbor.cardano.dsl.unitInterval
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTransactionReader
import technology.westberg.kotlinx.cbor.dsl.cborArray

fun main() {
    val datum =
        plutusData {
            constr(0L) {
                int(42L)
                hexBytes("deadbeef")
            }
        }
    check(CardanoCbor.CONWAY.decodePlutusData(datum.encodeToByteArray(canonical = true)) == datum)

    val guardKeyHex = "11".repeat(28)
    val policy =
        nativeScript {
            allOf {
                sig(guardKeyHex)
                invalidBefore(100_000L)
                requireKeyGuard(guardKeyHex)
            }
        }
    check(policy.toDataItem().size == 2)

    val txBody =
        cardanoTxBody(CardanoEra.CONWAY) {
            inputs {
                input("aa".repeat(32), 0L)
            }
            val enterpriseAddr = ByteArray(29) { if (it == 0) 0x61 else 0 }
            output(enterpriseAddr, 2_000_000L) {
                inlineDatum(datum)
            }
            fee(180_000L)
            ttl(500_000L)
        }
    val txBytes =
        cborArray {
            item(txBody.toDataItem())
            map {}
            bool(true)
            nullValue()
        }.let(Cbor.DEFAULT::encodeToByteArray)

    val decodedTx = CardanoTransactionReader.decode(txBytes, CardanoEra.CONWAY)
    val intervals = cborSet { add(unitInterval(1L, 2L)) }
    check(decodedTx.value.body.value.feeU64 == 180_000uL && intervals.size == 1)
}
