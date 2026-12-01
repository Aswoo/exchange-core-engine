package lab.ledger

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest
class TransferServiceTest @Autowired constructor(
    private val accounts: AccountRepository,
    private val entries: LedgerEntryRepository,
    private val transfers: TransferService,
) {
    private lateinit var from: Account
    private lateinit var to: Account

    @BeforeEach
    fun setUp() {
        entries.deleteAll()
        accounts.deleteAll()
        from = accounts.save(Account(balance = 1_000))
        to = accounts.save(Account(balance = 250))
    }

    @Test
    fun `successful transfer updates both balances`() {
        transfers.transfer(from.id!!, to.id!!, 300)

        assertEquals(700, balance(from.id!!))
        assertEquals(550, balance(to.id!!))
    }

    @Test
    fun `one transfer creates two entries whose amounts sum to zero`() {
        transfers.transfer(from.id!!, to.id!!, 300)

        val saved = entries.findAll()
        assertEquals(2, saved.size)
        assertEquals(0L, saved.sumOf { it.amount })
    }

    @Test
    fun `insufficient funds rolls back balances and ledger entries`() {
        assertThrows(InsufficientFundsException::class.java) {
            transfers.transfer(from.id!!, to.id!!, 1_001)
        }

        assertEquals(1_000, balance(from.id!!))
        assertEquals(250, balance(to.id!!))
        assertEquals(0, entries.count())
    }

    @Test
    fun `non positive amounts are rejected`() {
        for (amount in listOf(0L, -1L)) {
            assertThrows(InvalidTransferException::class.java) {
                transfers.transfer(from.id!!, to.id!!, amount)
            }
        }
        assertEquals(0, entries.count())
    }

    @Test
    fun `transfers to the same account are rejected`() {
        assertThrows(InvalidTransferException::class.java) {
            transfers.transfer(from.id!!, from.id!!, 100)
        }

        assertEquals(1_000, balance(from.id!!))
        assertEquals(0, entries.count())
    }

    @Test
    fun `total balance is preserved across multiple transfers`() {
        val third = accounts.save(Account(balance = 500))
        val totalBefore = accounts.findAll().sumOf { it.balance }

        transfers.transfer(from.id!!, to.id!!, 300)
        transfers.transfer(to.id!!, third.id!!, 125)
        transfers.transfer(third.id!!, from.id!!, 75)

        assertEquals(totalBefore, accounts.findAll().sumOf { it.balance })
    }

    private fun balance(id: Long): Long = accounts.findById(id).orElseThrow().balance
}
