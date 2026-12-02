package lab.ledger

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table

@Entity
@Table(name = "account")
class Account(
    balance: Long = 0,
    @Column(nullable = false)
    var frozenBalance: Long = 0,
    @Column(name = "external_role", unique = true)
    var externalRole: String? = null,
) {
    @Column(nullable = false)
    var availableBalance: Long = balance

    // Compatibility alias for the #11 API; ordinary account balance means available funds.
    var balance: Long
        get() = availableBalance
        set(value) { availableBalance = value }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    val isExternal: Boolean
        get() = externalRole == EXTERNAL_ROLE

    companion object {
        const val EXTERNAL_ROLE = "DEPOSIT_CLEARING"

        fun external(): Account = Account(externalRole = EXTERNAL_ROLE)
    }
}
