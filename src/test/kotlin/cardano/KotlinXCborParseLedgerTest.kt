package cardano

import com.google.common.truth.Truth.assertThat
import kotlinx.cbor.CborChannel
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborInteger
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.foreign.Arena
import java.nio.channels.FileChannel
import java.nio.file.Path

@Tag("ledger")
class KotlinXCborParseLedgerTest {
    @Test
    fun `test parse ledger guild`() =
        runBlocking {
            val ledger = readLedger("guild")
            assertThat(ledger.size).isEqualTo(2)
            assertThat((ledger[0] as CborInteger).value).isEqualTo(4.toBigInteger())
            val embedded = ((ledger[1] as CborArray)[0] as CborByteString).longByteBuffer
            val size = embedded.remaining()
            assertThat(size).isEqualTo(59_304_292L)
            val channel = CborChannel(size)
            channel.write(embedded)
            channel.close()
            val inner = channel.read()
            assertThat(inner).isInstanceOf(CborArray::class.java)
            assertThat(inner.encodedSize()).isEqualTo(size.toULong())
        }

    @Test
    fun `test parse ledger preprod`() =
        runBlocking {
            val ledger = readLedger("preprod")
            assertThat(ledger.size).isEqualTo(7)
            assertThat((ledger[0] as CborInteger).value).isEqualTo(133.toBigInteger())
        }

    @Tag("mainnet")
    @Test
    fun `test parse ledger mainnet`() =
        runBlocking {
            val ledger = readLedger("mainnet")
            assertThat(ledger.size).isEqualTo(7)
            assertThat((ledger[0] as CborInteger).value).isEqualTo(475.toBigInteger())
        }

    private suspend fun readLedger(name: String): CborArray =
        Arena.ofShared().use { arena ->
            FileChannel.open(Path.of("build/fixtures/$name.cbor")).use { file ->
                val size = file.size()
                val input = file.map(FileChannel.MapMode.READ_ONLY, 0, size, arena)
                val channel = CborChannel(size)
                channel.write(input.asLongByteBuffer())
                channel.close()
                val ledger = channel.read() as CborArray
                assertThat(ledger.encodedSize()).isEqualTo(size.toULong())
                ledger
            }
        }
}
