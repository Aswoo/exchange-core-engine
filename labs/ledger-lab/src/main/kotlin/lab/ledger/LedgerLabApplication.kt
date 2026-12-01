package lab.ledger

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class LedgerLabApplication

fun main(args: Array<String>) {
    runApplication<LedgerLabApplication>(*args)
}
