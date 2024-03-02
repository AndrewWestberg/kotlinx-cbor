package kotlinx.cbor

import kotlinx.cbor.model.PositiveInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

class CborChannelTest {
    @Test
    fun testCborChannel() =
        runBlocking {
            val cborChannel = CborChannel()
            val writerAsync =
                async {
                    delay(1000)
                    cborChannel.write(PositiveInteger(123456789uL))
                }
            val readerAsync = async { cborChannel.read() }

            val deferreds = awaitAll(readerAsync, writerAsync)
            val readerResult = deferreds[0]
            val writerResult = deferreds[1]
            assertTrue(readerResult is PositiveInteger, "Expected PositiveInteger, got $readerResult")
            assertTrue(writerResult is Unit, "Expected Unit, got $writerResult")
        }
}
