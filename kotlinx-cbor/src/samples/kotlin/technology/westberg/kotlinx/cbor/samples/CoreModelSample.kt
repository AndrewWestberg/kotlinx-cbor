package technology.westberg.kotlinx.cbor.samples

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.canonical.coreDeterministicMapOf
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborDiagnosticNotation
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTextString

fun main() {
    val tags = CborArray(mutableListOf<CborDataItem>(CborTextString("rfc8949"), CborTextString("streaming")))
    val canonical =
        coreDeterministicMapOf(
            CborTextString("name") to CborTextString("kotlinx-cbor"),
            CborTextString("version") to CborInteger(2L),
            CborTextString("tags") to tags,
        )
    val document = CborMap(canonical)

    val wireBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(document)
    val decoded = Cbor.CORE_DETERMINISTIC.decodeFull(wireBytes) as CborMap
    check(decoded.getString("name") == "kotlinx-cbor")
    check(decoded.getInt("version") == 2)

    val parsedDiag = Cbor.parseDiagnostic("""{"a": 1, "b": h'deadbeef', "c": [true, null]}""")
    val diagBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(parsedDiag)
    val formatted = Cbor.formatDiagnostic(Cbor.decodeFull(diagBytes))
    check("deadbeef" in formatted)

    val first = Cbor.decodeFirst(wireBytes + diagBytes)
    val sequence = Cbor.decodeSequence(wireBytes + diagBytes)
    val ednSequence = CborDiagnosticNotation.parseSequence("1, 'hello', b64'AQID'")
    check(first.item == document && sequence.size == 2 && ednSequence.size == 3)
}
