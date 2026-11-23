package kotlinx.cbor.propertytest

import io.kotest.core.spec.style.StringSpec
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bigInt
import io.kotest.property.arbitrary.long
import io.kotest.property.forAll
import kotlinx.cbor.model.CborInteger

class CborIntegerPropertyTest : StringSpec({
    "CborInteger.encodedSize() - Long" {
        forAll(100_000, Arb.bigInt(64, 64)) { n ->
            val cborInteger = CborInteger(n)
            val result = cborInteger.encodedSize() <= 9uL
            if (!result) {
                println("n: $n, encodedSize: ${cborInteger.encodedSize()}")
            }
            result
        }
    }

    "CborInteger.encodedSize() - Int" {
        forAll(100_000, Arb.bigInt(32, 32)) { n ->
            val cborInteger = CborInteger(n)
            val result = cborInteger.encodedSize() <= 5uL
            if (!result) {
                println("n: $n, encodedSize: ${cborInteger.encodedSize()}")
            }
            result
        }
    }

    "CborInteger.encodedSize() - Short" {
        forAll(100_000, Arb.bigInt(16, 16)) { n ->
            val cborInteger = CborInteger(n)
            val result = cborInteger.encodedSize() <= 3uL
            if (!result) {
                println("n: $n, encodedSize: ${cborInteger.encodedSize()}")
            }
            result
        }
    }

    "CborInteger.encodedSize() - Byte" {
        forAll(100_000, Arb.bigInt(8, 8)) { n ->
            val cborInteger = CborInteger(n)
            val result = cborInteger.encodedSize() <= 2uL
            if (!result) {
                println("n: $n, encodedSize: ${cborInteger.encodedSize()}")
            }
            result
        }
    }

    "CborInteger.encodedSize() - Direct" {
        forAll(100_000, Arb.long(-24L..23L)) { n ->
            val cborInteger = CborInteger(n)
            val result = cborInteger.encodedSize() == 1uL
            if (!result) {
                println("n: $n, encodedSize: ${cborInteger.encodedSize()}")
            }
            result
        }
    }
})
