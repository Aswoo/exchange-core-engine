package lab.ledger

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
        from = accounts.findById(transfers.openAccount()).orElseThrow()
        to = accounts.findById(transfers.openAccount()).orElseThrow()
        transfers.deposit(from.id!!, 1_000)
        transfers.deposit(to.id!!, 250)
    }

    @Test
    fun `successful transfer updates both balances`() {
        transfers.transfer(from.id!!, to.id!!, 300)

        assertEquals(700, balance(from.id!!))
        assertEquals(550, balance(to.id!!))
    }

    @Test
    fun `one transfer creates two entries whose amounts sum to zero`() {
        val before = entries.count()
        transfers.transfer(from.id!!, to.id!!, 300)

        val saved = entries.findAll().filter { it.type == LedgerEntryType.TRANSFER }
        assertEquals(2, saved.size)
        assertEquals(0L, saved.sumOf { it.amount })
        assertEquals(before + 2, entries.count())
    }

    @Test
    fun `insufficient funds rolls back balances and ledger entries`() {
        val entryCountBefore = entries.count()
        assertThrows(InsufficientFundsException::class.java) {
            transfers.transfer(from.id!!, to.id!!, 1_001)
        }

        assertEquals(1_000, balance(from.id!!))
        assertEquals(250, balance(to.id!!))
        assertEquals(entryCountBefore, entries.count())
    }

    @Test
    fun `failure after ledger save rolls back balances and ledger entries`() {
        val entryCountBefore = entries.count()
        val injectedFailure = IllegalStateException("injected failure after ledger save")
        injectFailureAfterEntryWrite(injectedFailure)

        assertThrows(IllegalStateException::class.java) {
            transfers.transfer(from.id!!, to.id!!, 300)
        }

        assertEquals(1_000, balance(from.id!!))
        assertEquals(250, balance(to.id!!))
        assertEquals(entryCountBefore, entries.count())
    }

    @Test
    fun `deposit failure after entry write rolls back balances and entries`() {
        val entryCountBefore = entries.count()
        val externalId = accounts.findByExternalRole(Account.EXTERNAL_ROLE)!!.id!!
        val injectedFailure = IllegalStateException("injected failure after deposit entries")
        injectFailureAfterEntryWrite(injectedFailure)

        assertThrows(IllegalStateException::class.java) {
            transfers.deposit(from.id!!, 40)
        }

        assertEquals(1_000, balance(from.id!!))
        assertEquals(250, balance(to.id!!))
        assertEquals(-1_250, balance(externalId))
        assertEquals(entryCountBefore, entries.count())
    }

    @Test
    fun `deposit does not execute external account upsert when clearing account exists`() {
        Mockito.clearInvocations(accounts)

        transfers.deposit(from.id!!, 10)

        Mockito.verify(accounts, Mockito.never()).ensureExternalAccount()
    }

    @Test
    fun `concurrent first deposits create one clearing account and balanced entries`() {
        entries.deleteAll()
        accounts.deleteAll()
        val depositCount = 24
        val customerIds = (1..depositCount).map { transfers.openAccount() }
        val ready = CountDownLatch(depositCount)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(depositCount)

        try {
            val futures = customerIds.map { accountId ->
                executor.submit {
                    ready.countDown()
                    check(start.await(10, TimeUnit.SECONDS)) { "Timed out waiting to start deposits" }
                    transfers.deposit(accountId, 1)
                }
            }
            assertEquals(true, ready.await(10, TimeUnit.SECONDS))
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }

        val external = accounts.findAll().single { it.isExternal }
        assertEquals(-depositCount.toLong(), external.availableBalance)
        customerIds.forEach { assertEquals(1L, balance(it)) }
        assertEquals(depositCount * 2L, entries.count())
        assertEquals(0L, entries.findAll().sumOf { it.amount })
        assertEquals(0L, accounts.findAll().sumOf { it.availableBalance + it.frozenBalance })
    }

    @Test
    fun `concurrent deposits to an existing clearing account keep the external balance exact`() {
        // 정상 상태(외부 계정이 이미 있음)에서 잠금 전에 엔티티를 읽으면 오래된 값으로 계산해 잔고가 유실된다.
        val externalBefore = accounts.findAll().single { it.isExternal }.availableBalance
        val depositCount = 24
        val customerIds = (1..depositCount).map { transfers.openAccount() }
        val ready = CountDownLatch(depositCount)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(depositCount)

        try {
            val futures = customerIds.map { accountId ->
                executor.submit {
                    ready.countDown()
                    check(start.await(10, TimeUnit.SECONDS)) { "Timed out waiting to start deposits" }
                    transfers.deposit(accountId, 1)
                }
            }
            assertEquals(true, ready.await(10, TimeUnit.SECONDS))
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }

        val external = accounts.findAll().single { it.isExternal }
        assertEquals(externalBefore - depositCount, external.availableBalance)
        customerIds.forEach { assertEquals(1L, balance(it)) }
        assertEquals(0L, accounts.findAll().sumOf { it.availableBalance + it.frozenBalance })
    }

    @Test
    fun `settlement failure after entry write rolls back balances and entries`() {
        transfers.freeze(from.id!!, 300)
        val entryCountBefore = entries.count()
        val injectedFailure = IllegalStateException("injected failure after settlement entries")
        injectFailureAfterEntryWrite(injectedFailure)

        assertThrows(IllegalStateException::class.java) {
            transfers.settle(from.id!!, to.id!!, 100)
        }

        assertEquals(700, balance(from.id!!))
        assertEquals(300, accounts.findById(from.id!!).orElseThrow().frozenBalance)
        assertEquals(250, balance(to.id!!))
        assertEquals(entryCountBefore, entries.count())
    }

    @ParameterizedTest
    @ValueSource(longs = [0, -1])
    fun `non positive amounts are rejected`(amount: Long) {
        val entryCountBefore = entries.count()
        assertThrows(InvalidTransferException::class.java) {
            transfers.transfer(from.id!!, to.id!!, amount)
        }
        assertEquals(entryCountBefore, entries.count())
    }

    @Test
    fun `transfers to the same account are rejected`() {
        val entryCountBefore = entries.count()
        assertThrows(InvalidTransferException::class.java) {
            transfers.transfer(from.id!!, from.id!!, 100)
        }

        assertEquals(1_000, balance(from.id!!))
        assertEquals(entryCountBefore, entries.count())
    }

    @Test
    fun `total balance is preserved across multiple transfers`() {
        val third = accounts.findById(transfers.openAccount()).orElseThrow()
        transfers.deposit(third.id!!, 500)
        val totalBefore = accounts.findAll().sumOf { it.availableBalance + it.frozenBalance }

        transfers.transfer(from.id!!, to.id!!, 300)
        transfers.transfer(to.id!!, third.id!!, 125)
        transfers.transfer(third.id!!, from.id!!, 75)

        assertEquals(totalBefore, accounts.findAll().sumOf { it.availableBalance + it.frozenBalance })
        assertEquals(775, balance(from.id!!))
        assertEquals(425, balance(to.id!!))
        assertEquals(550, balance(third.id!!))
    }

    private fun balance(id: Long): Long = accounts.findById(id).orElseThrow().balance

    private fun injectFailureAfterEntryWrite(failure: RuntimeException) {
        // Bypass the locking query so this test isolates the service transaction boundary.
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
            throw failure
        }.`when`(entries).saveAll(Mockito.any<Iterable<LedgerEntry>>())
    }
}
