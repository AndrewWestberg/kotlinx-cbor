package technology.westberg.kotlinx.cbor.dsl.samples

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.dsl.cborBytes
import technology.westberg.kotlinx.cbor.dsl.writeCbor
import technology.westberg.kotlinx.cbor.model.CborMap

fun main() {
    val streamedBytes =
        cborBytes(CborEncoderConfig.CORE_DETERMINISTIC) {
            map(2) {
                "service" to "indexer"
                "slots" to
                    array(3) {
                        int(100L)
                        int(101L)
                        int(102L)
                    }
            }
        }

    val buffer = LongByteBuffer.allocate(64L)
    buffer.writeCbor(CborEncoderConfig.CORE_DETERMINISTIC) {
        map(1) {
            "ok" to true
        }
    }
    buffer.flip()

    val first = Cbor.CORE_DETERMINISTIC.decodeFull(streamedBytes) as CborMap
    val second = Cbor.CORE_DETERMINISTIC.decodeFull(buffer) as CborMap
    check(first.getString("service") == "indexer" && second.getBoolean("ok"))
}
