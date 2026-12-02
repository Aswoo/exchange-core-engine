package lab.ledger

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest
class FreezeLedgerTest @Autowired constructor(
    private val accounts: AccountRepository,
    private val entries: LedgerEntryRepository,
    private val transfers: TransferService,
) {
    private var fromId: Long = 0
    private var toId: Long = 0

    @BeforeEach
    fun setUp() {
        entries.deleteAll()
        accounts.deleteAll()
        fromId = transfers.openAccount()
        toId = transfers.openAccount()
    }

    @Test
    fun `new account starts at zero and deposit records balanced entries`() {
        assertEquals(0, account(fromId).availableBalance)
        assertEquals(0, account(fromId).frozenBalance)
        assertEquals(0, entries.count())

        transfers.deposit(fromId, 100)

        val depositEntries = entries.findAll().filter { it.type == LedgerEntryType.DEPOSIT }
        assertEquals(2, depositEntries.size)
        assertEquals(0L, depositEntries.sumOf { it.amount })
        assertEquals(100, account(fromId).availableBalance)
        val external = accounts.findByExternalRole(Account.EXTERNAL_ROLE)!!
        assertEquals(-100, external.availableBalance)
        assertLedgerInvariants()
    }

    @ParameterizedTest
    @ValueSource(longs = [0, -1])
    fun `deposit rejects non positive amounts`(amount: Long) {
        assertThrows(InvalidTransferException::class.java) {
            transfers.deposit(fromId, amount)
        }
        assertEquals(0, account(fromId).availableBalance)
        assertEquals(0, entries.count())
        assertLedgerInvariants()
    }

    @Test
    fun `freeze and release move funds between balances without ledger entries`() {
        transfers.deposit(fromId, 100)
        val entriesAfterDeposit = entries.count()

        transfers.freeze(fromId, 70)
        assertEquals(30, account(fromId).availableBalance)
        assertEquals(70, account(fromId).frozenBalance)
        assertEquals(entriesAfterDeposit, entries.count())

        transfers.release(fromId, 20)
        assertEquals(50, account(fromId).availableBalance)
        assertEquals(50, account(fromId).frozenBalance)
        assertEquals(entriesAfterDeposit, entries.count())
        assertLedgerInvariants()
    }

    @Test
    fun `freezing more than available funds is rejected without changing state`() {
        transfers.deposit(fromId, 25)
        val entriesBefore = entries.count()

        assertThrows(InsufficientFundsException::class.java) {
            transfers.freeze(fromId, 26)
        }

        assertEquals(25, account(fromId).availableBalance)
        assertEquals(0, account(fromId).frozenBalance)
        assertEquals(entriesBefore, entries.count())
        assertLedgerInvariants()
    }

    @Test
    fun `releasing the same frozen amount twice cannot make available negative funds`() {
        transfers.deposit(fromId, 100)
        transfers.freeze(fromId, 60)
        transfers.release(fromId, 60)

        assertThrows(InsufficientFrozenFundsException::class.java) {
            transfers.release(fromId, 60)
        }

        assertEquals(100, account(fromId).availableBalance)
        assertEquals(0, account(fromId).frozenBalance)
        assertLedgerInvariants()
    }

    @Test
    fun `settle reduces frozen funds and credits the destination account`() {
        transfers.deposit(fromId, 100)
        transfers.freeze(fromId, 80)
        val countBeforeSettlement = entries.count()

        transfers.settle(fromId, toId, 30)

        assertEquals(20, account(fromId).availableBalance)
        assertEquals(50, account(fromId).frozenBalance)
        assertEquals(30, account(toId).availableBalance)
        val settlementEntries = entries.findAll().filter { it.type == LedgerEntryType.SETTLEMENT }
        assertEquals(2, settlementEntries.size)
        assertEquals(0L, settlementEntries.sumOf { it.amount })
        assertEquals(countBeforeSettlement + 2, entries.count())
        assertLedgerInvariants()
    }

    @Test
    fun `release and settle reject amounts beyond frozen funds`() {
        transfers.deposit(fromId, 40)
        transfers.freeze(fromId, 10)
        val entriesBefore = entries.count()

        assertThrows(InsufficientFrozenFundsException::class.java) {
            transfers.release(fromId, 11)
        }
        assertThrows(InsufficientFrozenFundsException::class.java) {
            transfers.settle(fromId, toId, 11)
        }

        assertEquals(30, account(fromId).availableBalance)
        assertEquals(10, account(fromId).frozenBalance)
        assertEquals(0, account(toId).availableBalance)
        assertEquals(entriesBefore, entries.count())
        assertLedgerInvariants()
    }

    @Test
    fun `mixed freeze release settle transfer and deposit preserve all invariants`() {
        transfers.deposit(fromId, 100)
        transfers.deposit(toId, 50)
        transfers.freeze(fromId, 60)
        transfers.release(fromId, 20)
        transfers.settle(fromId, toId, 30)
        transfers.transfer(toId, fromId, 20)

        assertEquals(80, account(fromId).availableBalance)
        assertEquals(10, account(fromId).frozenBalance)
        assertEquals(60, account(toId).availableBalance)
        assertLedgerInvariants()
    }

    @Test
    fun `unknown account is rejected`() {
        assertThrows(AccountNotFoundException::class.java) {
            transfers.freeze(Long.MAX_VALUE, 1)
        }
        assertEquals(0, entries.count())
    }

    @Test
    fun `deposit overflow leaves account and ledger unchanged`() {
        transfers.deposit(fromId, Long.MAX_VALUE)
        val entriesBefore = entries.count()

        assertThrows(ArithmeticException::class.java) {
            transfers.deposit(fromId, 1)
        }

        assertEquals(Long.MAX_VALUE, account(fromId).availableBalance)
        assertEquals(0, account(fromId).frozenBalance)
        assertEquals(entriesBefore, entries.count())
        assertLedgerInvariants()
    }

    private fun account(id: Long): Account = accounts.findById(id).orElseThrow()

    private fun assertLedgerInvariants() {
        val allAccounts = accounts.findAll()
        val entryTotals = entries.findAll()
            .groupBy { it.account.id!! }
            .mapValues { (_, accountEntries) -> accountEntries.sumOf { it.amount } }

        allAccounts.forEach { account ->
            val ledgerTotal = entryTotals[account.id] ?: 0L
            assertEquals(account.availableBalance + account.frozenBalance, ledgerTotal)
            assertTrue(account.frozenBalance >= 0, "frozen balance must not be negative")
            if (!account.isExternal) {
                assertTrue(account.availableBalance >= 0, "customer available balance must not be negative")
            } else {
                assertTrue(account.availableBalance <= 0, "external clearing balance must not be positive")
                assertEquals(0, account.frozenBalance)
            }
        }
        assertEquals(0L, allAccounts.sumOf { it.availableBalance + it.frozenBalance })
    }
}
