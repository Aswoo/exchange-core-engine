package lab.ledger

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

class InvalidTransferException(message: String) : RuntimeException(message)
class InsufficientFundsException(message: String) : RuntimeException(message)
class InsufficientFrozenFundsException(message: String) : RuntimeException(message)
class AccountNotFoundException(id: Long) : RuntimeException("Account $id not found")
class ReservationNotFoundException(orderId: String) : RuntimeException("Reservation for order $orderId not found")
class ReservationAlreadyExistsException(orderId: String) : RuntimeException("Reservation for order $orderId already exists")
class TerminalOrderException(orderId: String) : RuntimeException("Order $orderId is already terminal")

@Service
class TransferService(
    private val accounts: AccountRepository,
    private val ledgerEntries: LedgerEntryRepository,
    private val reservations: OrderReservationRepository,
) {
    @Transactional
    fun openAccount(): Long = accounts.save(Account()).id!!

    @Transactional
    fun transfer(fromId: Long, toId: Long, amount: Long) {
        requirePositiveAmount(amount)
        if (fromId == toId) throw InvalidTransferException("Source and destination must differ")

        val (from, to) = lockPair(fromId, toId)
        requireCustomerAccount(from)
        requireCustomerAccount(to)
        if (from.availableBalance < amount) throw InsufficientFundsException("Insufficient funds in account $fromId")

        val destinationBalance = Math.addExact(to.availableBalance, amount)
        from.availableBalance -= amount
        to.availableBalance = destinationBalance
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
        val external = externalAccount()
        val (customer, lockedExternal) = lockPair(accountId, external.id!!)
        requireCustomerAccount(customer)

        val customerBalance = Math.addExact(customer.availableBalance, amount)
        val externalBalance = Math.subtractExact(lockedExternal.availableBalance, amount)
        customer.availableBalance = customerBalance
        lockedExternal.availableBalance = externalBalance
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
    fun freezeOrder(orderId: String, accountId: Long, amount: Long) {
        requireValidOrderId(orderId)
        requirePositiveAmount(amount)
        if (reservations.findByOrderIdForUpdate(orderId) != null) {
            throw ReservationAlreadyExistsException(orderId)
        }

        val account = lockAccount(accountId)
        requireCustomerAccount(account)
        if (account.availableBalance < amount) {
            throw InsufficientFundsException("Insufficient available funds in account $accountId")
        }

        val newFrozenBalance = Math.addExact(account.frozenBalance, amount)
        account.availableBalance -= amount
        account.frozenBalance = newFrozenBalance
        reservations.save(OrderReservation(orderId, account, amount, amount))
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
    fun releaseOrder(orderId: String) {
        val reservation = activeReservation(orderId)
        val account = lockAccount(reservation.account.id!!)
        val amount = reservation.remainingAmount
        val newAvailableBalance = Math.addExact(account.availableBalance, amount)

        account.frozenBalance -= amount
        account.availableBalance = newAvailableBalance
        reservation.remainingAmount = 0
        reservation.status = ReservationStatus.RELEASED
    }

    @Transactional
    fun settle(accountId: Long, amount: Long) {
        requirePositiveAmount(amount)
        val external = externalAccount()
        val (customer, lockedExternal) = lockPair(accountId, external.id!!)
        requireCustomerAccount(customer)
        if (customer.frozenBalance < amount) {
            throw InsufficientFrozenFundsException("Insufficient frozen funds in account $accountId")
        }

        val newExternalBalance = Math.addExact(lockedExternal.availableBalance, amount)
        customer.frozenBalance -= amount
        lockedExternal.availableBalance = newExternalBalance
        ledgerEntries.saveAll(
            listOf(
                LedgerEntry(customer, -amount, LedgerEntryType.SETTLEMENT),
                LedgerEntry(lockedExternal, amount, LedgerEntryType.SETTLEMENT),
            ),
        )
    }

    @Transactional
    fun settleOrder(orderId: String, amount: Long) {
        requirePositiveAmount(amount)
        val reservation = activeReservation(orderId)
        if (reservation.remainingAmount < amount) {
            throw InsufficientFrozenFundsException("Settlement exceeds frozen amount for order $orderId")
        }

        val external = externalAccount()
        val (customer, lockedExternal) = lockPair(reservation.account.id!!, external.id!!)
        if (customer.frozenBalance < amount) {
            throw InsufficientFrozenFundsException("Insufficient frozen funds for order $orderId")
        }

        val newExternalBalance = Math.addExact(lockedExternal.availableBalance, amount)
        customer.frozenBalance -= amount
        lockedExternal.availableBalance = newExternalBalance
        reservation.remainingAmount -= amount
        if (reservation.remainingAmount == 0L) reservation.status = ReservationStatus.SETTLED
        ledgerEntries.saveAll(
            listOf(
                LedgerEntry(customer, -amount, LedgerEntryType.SETTLEMENT),
                LedgerEntry(lockedExternal, amount, LedgerEntryType.SETTLEMENT),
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

    private fun externalAccount(): Account =
        accounts.findByExternalRole(Account.EXTERNAL_ROLE) ?: accounts.save(Account.external())

    private fun activeReservation(orderId: String): OrderReservation {
        requireValidOrderId(orderId)
        val reservation = reservations.findByOrderIdForUpdate(orderId) ?: throw ReservationNotFoundException(orderId)
        if (reservation.status != ReservationStatus.ACTIVE) throw TerminalOrderException(orderId)
        return reservation
    }

    private fun requireCustomerAccount(account: Account) {
        if (account.isExternal) throw InvalidTransferException("External accounts cannot be used as customer accounts")
    }

    private fun requirePositiveAmount(amount: Long) {
        if (amount <= 0) throw InvalidTransferException("Amount must be positive")
    }

    private fun requireValidOrderId(orderId: String) {
        if (orderId.isBlank()) throw InvalidTransferException("Order ID must not be blank")
    }
}
