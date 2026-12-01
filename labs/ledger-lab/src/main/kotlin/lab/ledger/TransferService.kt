package lab.ledger

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

class InvalidTransferException(message: String) : RuntimeException(message)
class InsufficientFundsException(message: String) : RuntimeException(message)
class AccountNotFoundException(id: Long) : RuntimeException("Account $id not found")

@Service
class TransferService(
    private val accounts: AccountRepository,
    private val ledgerEntries: LedgerEntryRepository,
) {
    @Transactional
    fun transfer(fromId: Long, toId: Long, amount: Long) {
        if (amount <= 0) throw InvalidTransferException("Transfer amount must be positive")
        if (fromId == toId) throw InvalidTransferException("Source and destination must differ")

        // Lock in ID order so concurrent opposite-direction transfers acquire locks consistently.
        val (from, to) = if (fromId < toId) {
            val first = accounts.findByIdForUpdate(fromId) ?: throw AccountNotFoundException(fromId)
            val second = accounts.findByIdForUpdate(toId) ?: throw AccountNotFoundException(toId)
            first to second
        } else {
            val first = accounts.findByIdForUpdate(toId) ?: throw AccountNotFoundException(toId)
            val second = accounts.findByIdForUpdate(fromId) ?: throw AccountNotFoundException(fromId)
            second to first
        }

        if (from.balance < amount) throw InsufficientFundsException("Insufficient funds in account $fromId")
        val destinationBalance = Math.addExact(to.balance, amount)

        from.balance -= amount
        to.balance = destinationBalance
        ledgerEntries.saveAll(listOf(LedgerEntry(from, -amount), LedgerEntry(to, amount)))
    }
}
