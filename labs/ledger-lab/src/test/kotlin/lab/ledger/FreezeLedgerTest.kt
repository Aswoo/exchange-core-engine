package lab.ledger

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest
class FreezeLedgerTest @Autowired constructor(
    private val accounts: AccountRepository,
    private val entries: LedgerEntryRepository,
    private val reservations: OrderReservationRepository,
    private val transfers: TransferService,
) {
    private var accountId: Long = 0

    @BeforeEach
    fun setUp() {
        entries.deleteAll()
        reservations.deleteAll()
        accounts.deleteAll()
        accountId = transfers.openAccount()
    }

    @Test
    fun `new account starts at zero and deposit records balanced entries`() {
        assertEquals(0, account(accountId).availableBalance)
        assertEquals(0, account(accountId).frozenBalance)
        assertEquals(0, entries.count())

        transfers.deposit(accountId, 100)

        val depositEntries = entries.findAll().filter { it.type == LedgerEntryType.DEPOSIT }
        assertEquals(2, depositEntries.size)
        assertEquals(0L, depositEntries.sumOf { it.amount })
        assertEquals(100, account(accountId).availableBalance)
        val external = accounts.findByExternalRole(Account.EXTERNAL_ROLE)!!
        assertEquals(-100, external.availableBalance)
        assertLedgerInvariants()
    }

    @Test
    fun `freeze and release move funds between balances without ledger entries`() {
        transfers.deposit(accountId, 100)
        val entriesAfterDeposit = entries.count()

        transfers.freeze(accountId, 70)
        assertEquals(30, account(accountId).availableBalance)
        assertEquals(70, account(accountId).frozenBalance)
        assertEquals(entriesAfterDeposit, entries.count())

        transfers.release(accountId, 20)
        assertEquals(50, account(accountId).availableBalance)
        assertEquals(50, account(accountId).frozenBalance)
        assertEquals(entriesAfterDeposit, entries.count())
        assertLedgerInvariants()
    }

    @Test
    fun `settle consumes frozen funds and records balanced entries`() {
        transfers.deposit(accountId, 100)
        transfers.freeze(accountId, 80)
        val countBeforeSettlement = entries.count()

        transfers.settle(accountId, 30)

        assertEquals(20, account(accountId).availableBalance)
        assertEquals(50, account(accountId).frozenBalance)
        val settlementEntries = entries.findAll().filter { it.type == LedgerEntryType.SETTLEMENT }
        assertEquals(2, settlementEntries.size)
        assertEquals(0L, settlementEntries.sumOf { it.amount })
        assertEquals(countBeforeSettlement + 2, entries.count())
        assertLedgerInvariants()
    }

    @Test
    fun `freezing more than available funds is rejected without changing state`() {
        transfers.deposit(accountId, 25)
        val entriesBefore = entries.count()

        assertThrows(InsufficientFundsException::class.java) {
            transfers.freeze(accountId, 26)
        }
        assertThrows(InsufficientFundsException::class.java) {
            transfers.freezeOrder("order-too-large", accountId, 26)
        }

        assertEquals(25, account(accountId).availableBalance)
        assertEquals(0, account(accountId).frozenBalance)
        assertEquals(entriesBefore, entries.count())
        assertLedgerInvariants()
    }

    @Test
    fun `released order is terminal and cannot be frozen or settled again`() {
        transfers.deposit(accountId, 100)
        transfers.freezeOrder("order-release", accountId, 60)
        val entriesBeforeRelease = entries.count()

        transfers.releaseOrder("order-release")

        assertEquals(100, account(accountId).availableBalance)
        assertEquals(0, account(accountId).frozenBalance)
        assertEquals(entriesBeforeRelease, entries.count())
        assertThrows(ReservationAlreadyExistsException::class.java) {
            transfers.freezeOrder("order-release", accountId, 10)
        }
        assertThrows(TerminalOrderException::class.java) {
            transfers.settleOrder("order-release", 1)
        }
        assertLedgerInvariants()
    }

    @Test
    fun `release order rejects funds already released through account path`() {
        transfers.deposit(accountId, 100)
        transfers.freezeOrder("order-mixed-release", accountId, 60)
        transfers.release(accountId, 60)

        assertThrows(InsufficientFrozenFundsException::class.java) {
            transfers.releaseOrder("order-mixed-release")
        }

        assertEquals(100, account(accountId).availableBalance)
        assertEquals(0, account(accountId).frozenBalance)
        assertLedgerInvariants()
    }

    @Test
    fun `fully settled order becomes terminal`() {
        transfers.deposit(accountId, 100)
        transfers.freezeOrder("order-settle", accountId, 60)

        transfers.settleOrder("order-settle", 30)
        assertEquals(30, account(accountId).frozenBalance)
        transfers.settleOrder("order-settle", 30)

        assertEquals(0, account(accountId).frozenBalance)
        assertEquals(40, account(accountId).availableBalance)
        assertThrows(TerminalOrderException::class.java) {
            transfers.releaseOrder("order-settle")
        }
        assertLedgerInvariants()
    }

    @Test
    fun `release or settle beyond frozen funds is rejected`() {
        transfers.deposit(accountId, 40)
        transfers.freeze(accountId, 10)
        val entriesBefore = entries.count()

        assertThrows(InsufficientFrozenFundsException::class.java) {
            transfers.release(accountId, 11)
        }
        assertThrows(InsufficientFrozenFundsException::class.java) {
            transfers.settle(accountId, 11)
        }

        assertEquals(30, account(accountId).availableBalance)
        assertEquals(10, account(accountId).frozenBalance)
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
            if (!account.isExternal) {
                assertTrue(account.availableBalance >= 0, "available balance must not be negative")
                assertTrue(account.frozenBalance >= 0, "frozen balance must not be negative")
            } else {
                assertTrue(account.availableBalance <= 0, "external clearing balance must not be positive")
                assertEquals(0, account.frozenBalance)
            }
        }
        assertEquals(0L, allAccounts.sumOf { it.availableBalance + it.frozenBalance })
    }
}
