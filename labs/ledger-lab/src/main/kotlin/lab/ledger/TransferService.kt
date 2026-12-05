package lab.ledger

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

class InvalidTransferException(message: String) : RuntimeException(message)
class InsufficientFundsException(message: String) : RuntimeException(message)
class InsufficientFrozenFundsException(message: String) : RuntimeException(message)
class AccountNotFoundException(id: Long) : RuntimeException("Account $id not found")

@Service
class TransferService(
    private val accounts: AccountRepository,
    private val ledgerEntries: LedgerEntryRepository,
) {
    @Transactional
    fun openAccount(): Long = accounts.save(Account()).id!!

    @Transactional
    fun transfer(fromId: Long, toId: Long, amount: Long) {
        requirePositiveAmount(amount)
        requireDifferentAccounts(fromId, toId)
        val (from, to) = lockPair(fromId, toId)
        requireCustomerAccount(from)
        requireCustomerAccount(to)
        if (from.availableBalance < amount) throw InsufficientFundsException("Insufficient funds in account $fromId")

        val newDestinationBalance = Math.addExact(to.availableBalance, amount)
        from.availableBalance -= amount
        to.availableBalance = newDestinationBalance
        ledgerEntries.saveAll(
            listOf(
                LedgerEntry(from, -amount, LedgerEntryType.TRANSFER),
                LedgerEntry(to, amount, LedgerEntryType.TRANSFER),
            ),
        )
    }

    @Transactional
    fun deposit(accountId: Long, amount: Long) {
        requirePositiveAmount(amount)
        val externalId = externalAccountId()
        val (customer, lockedExternal) = lockPair(accountId, externalId)
        requireCustomerAccount(customer)

        val newCustomerBalance = Math.addExact(customer.availableBalance, amount)
        val newExternalBalance = Math.subtractExact(lockedExternal.availableBalance, amount)
        customer.availableBalance = newCustomerBalance
        lockedExternal.availableBalance = newExternalBalance
        ledgerEntries.saveAll(
            listOf(
                LedgerEntry(lockedExternal, -amount, LedgerEntryType.DEPOSIT),
                LedgerEntry(customer, amount, LedgerEntryType.DEPOSIT),
            ),
        )
    }

    @Transactional
    fun freeze(accountId: Long, amount: Long) {
        requirePositiveAmount(amount)
        val account = lockAccount(accountId)
        requireCustomerAccount(account)
        if (account.availableBalance < amount) {
            throw InsufficientFundsException("Insufficient available funds in account $accountId")
        }

        val newFrozenBalance = Math.addExact(account.frozenBalance, amount)
        account.availableBalance -= amount
        account.frozenBalance = newFrozenBalance
    }

    @Transactional
    fun release(accountId: Long, amount: Long) {
        requirePositiveAmount(amount)
        val account = lockAccount(accountId)
        requireCustomerAccount(account)
        if (account.frozenBalance < amount) {
            throw InsufficientFrozenFundsException("Insufficient frozen funds in account $accountId")
        }

        val newAvailableBalance = Math.addExact(account.availableBalance, amount)
        account.frozenBalance -= amount
        account.availableBalance = newAvailableBalance
    }

    @Transactional
    fun settle(fromId: Long, toId: Long, amount: Long) {
        requirePositiveAmount(amount)
        requireDifferentAccounts(fromId, toId)
        val (from, to) = lockPair(fromId, toId)
        requireCustomerAccount(from)
        requireCustomerAccount(to)
        if (from.frozenBalance < amount) {
            throw InsufficientFrozenFundsException("Insufficient frozen funds in account $fromId")
        }

        val newDestinationBalance = Math.addExact(to.availableBalance, amount)
        from.frozenBalance -= amount
        to.availableBalance = newDestinationBalance
        ledgerEntries.saveAll(
            listOf(
                LedgerEntry(from, -amount, LedgerEntryType.SETTLEMENT),
                LedgerEntry(to, amount, LedgerEntryType.SETTLEMENT),
            ),
        )
    }

    private fun lockAccount(id: Long): Account =
        accounts.findByIdForUpdate(id) ?: throw AccountNotFoundException(id)

    private fun lockPair(leftId: Long, rightId: Long): Pair<Account, Account> {
        // Lock in ID order so opposite-direction operations use a consistent order.
        val low = lockAccount(minOf(leftId, rightId))
        val high = lockAccount(maxOf(leftId, rightId))
        return if (leftId < rightId) low to high else high to low
    }

    private fun externalAccountId(): Long {
        // Read only the ID so the later FOR UPDATE query loads a fresh, locked entity.
        accounts.findIdByExternalRole(Account.EXTERNAL_ROLE)?.let { return it }

        // The common path is read-only. Only concurrent first creation reaches the upsert.
        accounts.ensureExternalAccount()
        return accounts.findIdByExternalRole(Account.EXTERNAL_ROLE)
            ?: error("External clearing account was not created")
    }

    private fun requireCustomerAccount(account: Account) {
        if (account.isExternal) throw InvalidTransferException("External accounts cannot be used as customer accounts")
    }

    private fun requirePositiveAmount(amount: Long) {
        if (amount <= 0) throw InvalidTransferException("Amount must be positive")
    }

    private fun requireDifferentAccounts(fromId: Long, toId: Long) {
        if (fromId == toId) throw InvalidTransferException("Source and destination must differ")
    }
}
