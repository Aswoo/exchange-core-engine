package lab.ledger

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

interface OrderReservationRepository : JpaRepository<OrderReservation, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from OrderReservation r where r.orderId = :orderId")
    fun findByOrderIdForUpdate(@Param("orderId") orderId: String): OrderReservation?
}
