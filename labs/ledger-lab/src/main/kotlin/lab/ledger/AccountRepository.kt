package lab.ledger

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional

interface AccountRepository : JpaRepository<Account, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id = :id")
    fun findByIdForUpdate(@Param("id") id: Long): Account?

    fun findByExternalRole(externalRole: String): Account?

    @Query("select account.id from Account account where account.externalRole = :externalRole")
    fun findIdByExternalRole(@Param("externalRole") externalRole: String): Long?

    @Modifying
    @Transactional
    @Query(
        value = """
            insert into account (available_balance, frozen_balance, external_role)
            values (0, 0, 'DEPOSIT_CLEARING')
            on duplicate key update external_role = 'DEPOSIT_CLEARING'
        """,
        nativeQuery = true,
    )
    fun ensureExternalAccount()
}
