package lab.ledger

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean

@SpringBootTest
class TransferServiceTest @Autowired constructor(
    private val transfers: TransferService,
) {
    @field:MockitoSpyBean
    private lateinit var accounts: AccountRepository

    @field:MockitoSpyBean
    private lateinit var entries: LedgerEntryRepository

    @Autowired
    private lateinit var entityManager: EntityManager

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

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
    fun `failure after ledger save rolls back balances and ledger entries`() {
        val injectedFailure = IllegalStateException("injected failure after ledger save")
        // Keep this test focused on the service transaction; without an outer transaction,
        // the repository's pessimistic-lock query itself would fail before reaching the write.
        Mockito.doAnswer { invocation ->
            accounts.findById(invocation.getArgument<Long>(0)).orElse(null)
        }.`when`(accounts).findByIdForUpdate(Mockito.anyLong())
        Mockito.doAnswer { invocation ->
            val pendingEntries = invocation.getArgument<Iterable<LedgerEntry>>(0)
            // REQUIRED joins the service transaction, or commits these rows if it is absent.
            TransactionTemplate(transactionManager).executeWithoutResult {
                pendingEntries.forEach(entityManager::persist)
                entityManager.flush()
            }
            throw injectedFailure
        }.`when`(entries).saveAll(Mockito.any<Iterable<LedgerEntry>>())

        assertThrows(IllegalStateException::class.java) {
            transfers.transfer(from.id!!, to.id!!, 300)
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
        assertEquals(775, balance(from.id!!))
        assertEquals(425, balance(to.id!!))
        assertEquals(550, balance(third.id!!))
    }

    private fun balance(id: Long): Long = accounts.findById(id).orElseThrow().balance
}
