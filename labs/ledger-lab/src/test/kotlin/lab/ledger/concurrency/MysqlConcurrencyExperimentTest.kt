package lab.ledger.concurrency

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Tag
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.CyclicBarrier
import kotlin.random.Random

@Tag("mysql-experiment")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MysqlConcurrencyExperimentTest {
    private lateinit var db: MysqlConcurrencyHarness

    @BeforeAll
    fun connectToMysql() {
        db = MysqlConcurrencyHarness()
        println("Environment: ${db.environmentSummary()}")
    }

    @AfterAll
    fun closeMysql() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun `A - unlocked read calculate write loses concurrent updates`() {
        runLossyTrial() // 워밍업 결과는 빈도에서 뺀다.
        val trials = List(db.measuredTrials) { runLossyTrial() }
        val lost = trials.count { it.finalBalance != 0L }

        trials.forEachIndexed { index, trial ->
            println("A trial ${index + 1}: final=${trial.finalBalance}, " +
                "lost=${trial.finalBalance != 0L}, elapsed=${"%.2f".format(trial.elapsedMillis)} ms")
        }
        println("A lost-update frequency: $lost/${trials.size}")
        assertTrue(lost > 0, "unlocked read-calculate-write should reproduce a lost update")
    }

    @Test
    fun `B - compare conditional update pessimistic and optimistic debit`() {
        for (strategy in DebitStrategy.entries) {
            for (distributed in listOf(false, true)) {
                runDebitScenario(strategy, distributed) // 워밍업 결과는 요약에서 뺀다.
                val metrics = List(db.measuredTrials) { runDebitScenario(strategy, distributed) }
                val placement = if (distributed) "100 accounts" else "one hot account"
                println(summarize("B ${strategy.label}, $placement", metrics))
                println("  trials=${metrics.map { it.elapsedMillis.map2() }}, " +
                    "finalBalances=${metrics.map { it.finalBalance }}, " +
                    "negativeRows=${metrics.sumOf { it.negativeRows }}")
                assertTrue(metrics.all { it.finalBalance == 0L })
                assertTrue(metrics.all { it.negativeRows == 0 })
                assertTrue(metrics.all { it.failed == 0 }, "$strategy unexpectedly rejected a funded debit")
            }
        }
    }

    @Test
    fun `C - unordered opposite account locks deadlock and ordered locks do not`() {
        runLockPairRound(ordered = false) // 워밍업
        runLockPairRound(ordered = true) // 워밍업

        val unordered = List(db.measuredTrials) { runLockPairRound(ordered = false) }
        val ordered = List(db.measuredTrials) { runLockPairRound(ordered = true) }
        println("C unordered lock order: deadlocks=${unordered.sumOf { it.deadlocks }}, " +
            "timeouts=${unordered.sumOf { it.timeouts }}, perTrial=${unordered.map { it.deadlocks }}")
        println("C ID-ordered lockPair: deadlocks=${ordered.sumOf { it.deadlocks }}, " +
            "timeouts=${ordered.sumOf { it.timeouts }}, perTrial=${ordered.map { it.deadlocks }}")
        assertTrue(unordered.sumOf { it.deadlocks } > 0, "opposite lock order should reproduce a deadlock")
        assertEquals(0, ordered.sumOf { it.deadlocks }, "ID-ordered locks should avoid this two-row cycle")
    }

    @Test
    fun `D - one external account serializes deposits and atomic creation avoids duplicate rows`() {
        val oneRow = measureExternalDeposits(shardCount = 1)
        val sharded = measureExternalDeposits(shardCount = db.threadCount)
        println(summarize("D one DEPOSIT_CLEARING row, ${db.threadCount} concurrent deposits", oneRow))
        println(summarize("D ${db.threadCount} clearing rows, same deposits", sharded))
        println("  externalBalanceSums(single)=${oneRow.map { it.finalBalance }}, " +
            "externalBalanceSums(sharded)=${sharded.map { it.finalBalance }}")
        assertTrue(oneRow.all { it.finalBalance == -db.threadCount.toLong() })
        assertTrue(sharded.all { it.finalBalance == -db.threadCount.toLong() })
        assertTrue(oneRow.all { it.successful == db.threadCount })
        assertTrue(sharded.all { it.successful == db.threadCount })

        runExternalCreateRace(safe = false) // 워밍업
        val unsafe = List(db.measuredTrials) { runExternalCreateRace(safe = false) }
        println("D query-then-insert race: duplicate-key failures=${unsafe.sumOf { it.duplicateKeys }}, " +
            "perTrial=${unsafe.map { it.duplicateKeys }}, rows=${unsafe.map { it.rowCount }}")
        assertTrue(unsafe.all { it.duplicateKeys > 0 })
        assertTrue(unsafe.all { it.rowCount == 1 })

        runExternalCreateRace(safe = true) // 워밍업
        val atomic = List(db.measuredTrials) { runExternalCreateRace(safe = true) }
        println("D atomic upsert: failures=${atomic.sumOf { it.failures }}, " +
            "perTrial=${atomic.map { it.failures }}, rows=${atomic.map { it.rowCount }}")
        assertTrue(atomic.all { it.failures == 0 })
        assertTrue(atomic.all { it.rowCount == 1 })
    }

    private fun runLossyTrial(): TrialMetric {
        db.resetAccounts(1, db.threadCount.toLong())
        val barrier = CyclicBarrier(db.threadCount)
        val run = MysqlConcurrencyHarness.runTogether(db.threadCount) {
            db.dataSource.connection.use { connection ->
                connection.autoCommit = false
                val observed = connection.prepareStatement(
                    "select available from lab13_account where id = 1",
                ).use { statement ->
                    statement.executeQuery().use { result ->
                        check(result.next())
                        result.getLong(1)
                    }
                }
                MysqlConcurrencyHarness.await(barrier)
                connection.prepareStatement("update lab13_account set available = ? where id = 1").use { statement ->
                    statement.setLong(1, observed - 1)
                    check(statement.executeUpdate() == 1)
                }
                connection.commit()
                observed
            }
        }
        val finalBalance = db.balances(1).single()
        return TrialMetric(
            elapsedMillis = run.elapsedMillis,
            successful = run.values.size,
            failed = 0,
            retries = 0,
            finalBalance = finalBalance,
            negativeRows = if (finalBalance < 0) 1 else 0,
        )
    }

    private fun runDebitScenario(strategy: DebitStrategy, distributed: Boolean): TrialMetric {
        val accountCount = if (distributed) db.threadCount else 1
        val startingBalance = if (distributed) 1L else db.threadCount.toLong()
        db.resetAccounts(accountCount, startingBalance)
        val ids = (1..accountCount).map { it.toLong() }
            .shuffled(Random(db.seed + strategy.ordinal * 31L + if (distributed) 1L else 0L))

        val run = MysqlConcurrencyHarness.runTogether(db.threadCount) { worker ->
            val id = if (distributed) ids[worker] else ids.first()
            when (strategy) {
                DebitStrategy.CONDITIONAL -> conditionalDebit(id)
                DebitStrategy.PESSIMISTIC -> pessimisticDebit(id)
                DebitStrategy.OPTIMISTIC -> optimisticDebit(id)
            }
        }
        val finalBalances = db.balances(accountCount)
        return TrialMetric(
            elapsedMillis = run.elapsedMillis,
            successful = run.values.count { it.successful },
            failed = run.values.count { !it.successful },
            retries = run.values.sumOf { it.retries.toLong() },
            finalBalance = finalBalances.sum(),
            negativeRows = finalBalances.count { it < 0 },
        )
    }

    private fun conditionalDebit(id: Long): DebitResult = db.dataSource.connection.use { connection ->
        connection.autoCommit = false
        val updated = connection.prepareStatement(
            "update lab13_account set available = available - 1, version = version + 1 " +
                "where id = ? and available >= 1",
        ).use { statement ->
            statement.setLong(1, id)
            statement.executeUpdate()
        }
        connection.commit()
        DebitResult(updated == 1)
    }

    private fun pessimisticDebit(id: Long): DebitResult = db.dataSource.connection.use { connection ->
        connection.autoCommit = false
        val available = connection.prepareStatement(
            "select available from lab13_account where id = ? for update",
        ).use { statement ->
            statement.setLong(1, id)
            statement.executeQuery().use { result ->
                check(result.next())
                result.getLong(1)
            }
        }
        if (available < 1) {
            connection.commit()
            return DebitResult(false)
        }
        connection.prepareStatement(
            "update lab13_account set available = available - 1, version = version + 1 where id = ?",
        ).use { statement ->
            statement.setLong(1, id)
            check(statement.executeUpdate() == 1)
        }
        connection.commit()
        DebitResult(true)
    }

    private fun optimisticDebit(id: Long): DebitResult {
        var retries = 0
        repeat(MAX_OPTIMISTIC_RETRIES) {
            db.dataSource.connection.use { connection ->
                connection.autoCommit = false
                val snapshot = connection.prepareStatement(
                    "select available, version from lab13_account where id = ?",
                ).use { statement ->
                    statement.setLong(1, id)
                    statement.executeQuery().use { result ->
                        check(result.next())
                        result.getLong("available") to result.getLong("version")
                    }
                }
                if (snapshot.first < 1) {
                    connection.commit()
                    return DebitResult(false, retries)
                }
                val updated = connection.prepareStatement(
                    "update lab13_account set available = available - 1, version = version + 1 " +
                        "where id = ? and version = ? and available >= 1",
                ).use { statement ->
                    statement.setLong(1, id)
                    statement.setLong(2, snapshot.second)
                    statement.executeUpdate()
                }
                if (updated == 1) {
                    connection.commit()
                    return DebitResult(true, retries)
                }
                connection.rollback()
                retries++
            }
            // 실패한 트랜잭션을 롤백한 뒤 다음 재시도를 시작한다.
            Thread.yield()
        }
        error("optimistic debit exhausted $MAX_OPTIMISTIC_RETRIES retries for account $id")
    }

    private fun runLockPairRound(ordered: Boolean): LockRound {
        db.resetAccounts(2, 100)
        val barrier = CyclicBarrier(2)
        val run = MysqlConcurrencyHarness.runTogether(2) { worker ->
            db.dataSource.connection.use { connection ->
                connection.autoCommit = false
                try {
                    if (ordered) {
                        lock(connection, 1)
                        lock(connection, 2)
                    } else {
                        val first = if (worker == 0) 1L else 2L
                        val second = if (worker == 0) 2L else 1L
                        lock(connection, first)
                        MysqlConcurrencyHarness.await(barrier)
                        lock(connection, second)
                    }
                    val fromId = if (worker == 0) 1L else 2L
                    val toId = if (worker == 0) 2L else 1L
                    updateBalance(connection, fromId, -1)
                    updateBalance(connection, toId, 1)
                    connection.commit()
                    "committed"
                } catch (exception: SQLException) {
                    MysqlConcurrencyHarness.rollbackQuietly(connection)
                    when {
                        MysqlConcurrencyHarness.isDeadlock(exception) -> "deadlock"
                        MysqlConcurrencyHarness.isLockTimeout(exception) -> "timeout"
                        else -> throw exception
                    }
                }
            }
        }
        val balances = db.balances(2)
        check(balances.sum() == 200L && balances.all { it >= 0 }) {
            "opposite-direction transfer changed the pair total or made a balance negative: $balances"
        }
        return LockRound(
            committed = run.values.count { it == "committed" },
            deadlocks = run.values.count { it == "deadlock" },
            timeouts = run.values.count { it == "timeout" },
            elapsedMillis = run.elapsedMillis,
        )
    }

    private fun lock(connection: Connection, id: Long) {
        connection.prepareStatement("select id from lab13_account where id = ? for update").use { statement ->
            statement.setLong(1, id)
            statement.executeQuery().use { result -> check(result.next()) }
        }
    }

    private fun updateBalance(connection: Connection, id: Long, delta: Long) {
        connection.prepareStatement(
            "update lab13_account set available = available + ? where id = ? and available + ? >= 0",
        ).use { statement ->
            statement.setLong(1, delta)
            statement.setLong(2, id)
            statement.setLong(3, delta)
            check(statement.executeUpdate() == 1)
        }
    }

    private fun measureExternalDeposits(shardCount: Int): List<TrialMetric> {
        runExternalDepositTrial(shardCount) // 워밍업
        return List(db.measuredTrials) { runExternalDepositTrial(shardCount) }
    }

    private fun runExternalDepositTrial(shardCount: Int): TrialMetric {
        db.resetAccounts(db.threadCount, 0)
        db.resetExternalTable()
        db.dataSource.connection.use { connection ->
            connection.prepareStatement("insert into lab13_external_account(role, balance) values (?, 0)").use {
                for (shard in 1..shardCount) {
                    it.setString(1, "DEPOSIT_CLEARING_$shard")
                    it.addBatch()
                }
                it.executeBatch()
            }
        }

        val run = MysqlConcurrencyHarness.runTogether(db.threadCount) { worker ->
            db.dataSource.connection.use { connection ->
                connection.autoCommit = false
                connection.prepareStatement(
                    "update lab13_account set available = available + 1 where id = ?",
                ).use { statement ->
                    statement.setLong(1, worker + 1L)
                    check(statement.executeUpdate() == 1)
                }
                connection.prepareStatement(
                    "update lab13_external_account set balance = balance - 1 where id = ?",
                ).use { statement ->
                    statement.setLong(1, worker % shardCount + 1L)
                    check(statement.executeUpdate() == 1)
                }
                connection.commit()
                true
            }
        }
        val externalBalance = db.externalBalanceSum()
        check(db.customerBalanceSum() + externalBalance == 0L) { "external and customer totals do not balance" }
        return TrialMetric(
            elapsedMillis = run.elapsedMillis,
            successful = run.values.count { it },
            failed = run.values.count { !it },
            retries = 0,
            finalBalance = externalBalance,
            negativeRows = 0,
        )
    }

    private fun runExternalCreateRace(safe: Boolean): CreateRaceResult {
        db.resetExternalTable()
        val workers = minOf(8, db.threadCount)
        val barrier = CyclicBarrier(workers)
        val run = MysqlConcurrencyHarness.runTogether(workers) {
            db.dataSource.connection.use { connection ->
                connection.autoCommit = false
                try {
                    connection.prepareStatement(
                        "select id from lab13_external_account where role = 'DEPOSIT_CLEARING'",
                    ).use { statement -> statement.executeQuery().use { it.next() } }
                    MysqlConcurrencyHarness.await(barrier)
                    if (safe) {
                        connection.prepareStatement(
                            "insert into lab13_external_account(role, balance) values ('DEPOSIT_CLEARING', 0) " +
                                "on duplicate key update role = 'DEPOSIT_CLEARING'",
                        ).use { it.executeUpdate() }
                    } else {
                        connection.createStatement().use {
                            it.executeUpdate(
                                "insert into lab13_external_account(role, balance) values ('DEPOSIT_CLEARING', 0)",
                            )
                        }
                    }
                    connection.commit()
                    "success"
                } catch (exception: SQLException) {
                    MysqlConcurrencyHarness.rollbackQuietly(connection)
                    if (exception.errorCode == MYSQL_DUPLICATE_ENTRY) "duplicate" else throw exception
                }
            }
        }
        return CreateRaceResult(
            duplicateKeys = run.values.count { it == "duplicate" },
            failures = run.values.count { it != "success" },
            rowCount = db.externalRowCount(),
        )
    }

    private data class LockRound(
        val committed: Int,
        val deadlocks: Int,
        val timeouts: Int,
        val elapsedMillis: Double,
    )

    private data class CreateRaceResult(
        val duplicateKeys: Int,
        val failures: Int,
        val rowCount: Int,
    )

    private enum class DebitStrategy(val label: String) {
        CONDITIONAL("conditional UPDATE"),
        PESSIMISTIC("PESSIMISTIC_WRITE"),
        OPTIMISTIC("SQL version-column check + retry"),
    }

    companion object {
        private const val MAX_OPTIMISTIC_RETRIES = 20_000
        private const val MYSQL_DUPLICATE_ENTRY = 1062
    }
}

private fun Double.map2(): String = "%.2f".format(this)
