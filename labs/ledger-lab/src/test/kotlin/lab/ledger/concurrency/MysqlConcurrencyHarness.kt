package lab.ledger.concurrency

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class MysqlConcurrencyHarness : AutoCloseable {
    val threadCount: Int = envInt("LEDGER_EXPERIMENT_THREADS", 100)
    val poolSize: Int = envInt("LEDGER_MYSQL_POOL_SIZE", 120)
    val measuredTrials: Int = envInt("LEDGER_EXPERIMENT_TRIALS", 3)
    val seed: Long = envLong("LEDGER_EXPERIMENT_SEED", 13_013)

    val dataSource: HikariDataSource = HikariDataSource(HikariConfig().apply {
        jdbcUrl = System.getenv("LEDGER_MYSQL_URL")
            ?: "jdbc:mysql://127.0.0.1:3307/ledger?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Seoul"
        username = System.getenv("LEDGER_MYSQL_USER") ?: "root"
        password = System.getenv("LEDGER_MYSQL_PASSWORD") ?: "lab"
        driverClassName = "com.mysql.cj.jdbc.Driver"
        maximumPoolSize = poolSize
        minimumIdle = minOf(10, poolSize)
        connectionTimeout = 60_000
        poolName = "ledger-lab-mysql-experiment"
    })

    init {
        require(threadCount >= 2) { "LEDGER_EXPERIMENT_THREADS must be at least 2" }
        require(poolSize >= threadCount) {
            "LEDGER_MYSQL_POOL_SIZE ($poolSize) must be at least the worker count ($threadCount)"
        }
        require(measuredTrials >= 3) { "At least three measured trials are required" }
        createTables()
    }

    fun environmentSummary(): String = dataSource.connection.use { connection ->
        val metadata = connection.metaData
        val mysqlSettings = connection.createStatement().use { statement ->
            statement.executeQuery(
                "select @@transaction_isolation, @@max_connections, @@innodb_lock_wait_timeout",
            ).use { result ->
                check(result.next())
                "isolation=${result.getString(1)}; maxConnections=${result.getInt(2)}; " +
                    "lockWait=${result.getInt(3)}s"
            }
        }
        "OS=${System.getProperty("os.name")} ${System.getProperty("os.version")}; " +
            "JDK=${System.getProperty("java.version")}; " +
            "MySQL=${metadata.databaseProductVersion}; " +
            "driver=${metadata.driverVersion}; " +
            "$mysqlSettings; poolMax=$poolSize; workers=$threadCount; trials=$measuredTrials; seed=$seed"
    }

    fun resetAccounts(count: Int, startingBalance: Long) {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { statement ->
                statement.executeUpdate("delete from lab13_account")
            }
            connection.prepareStatement(
                "insert into lab13_account(id, available, version) values (?, ?, 0)",
            ).use { statement ->
                for (id in 1..count) {
                    statement.setLong(1, id.toLong())
                    statement.setLong(2, startingBalance)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
            connection.commit()
        }
    }

    fun balances(count: Int): List<Long> = dataSource.connection.use { connection ->
        connection.prepareStatement("select id, available from lab13_account where id <= ? order by id").use { statement ->
            statement.setInt(1, count)
            statement.executeQuery().use { result ->
                buildList {
                    while (result.next()) add(result.getLong("available"))
                }
            }
        }
    }

    fun resetExternalTable() {
        dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("truncate table lab13_external_account") }
        }
    }

    fun externalRowCount(): Int = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("select count(*) from lab13_external_account").use { result ->
                result.next()
                result.getInt(1)
            }
        }
    }

    fun externalBalance(): Long? = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("select balance from lab13_external_account where role = 'DEPOSIT_CLEARING'")
                .use { result -> if (result.next()) result.getLong(1) else null }
        }
    }

    fun externalBalanceSum(): Long = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("select coalesce(sum(balance), 0) from lab13_external_account").use { result ->
                result.next()
                result.getLong(1)
            }
        }
    }

    fun customerBalanceSum(): Long = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("select coalesce(sum(available), 0) from lab13_account").use { result ->
                result.next()
                result.getLong(1)
            }
        }
    }

    fun externalAccountId(): Long? = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("select id from lab13_external_account where role = 'DEPOSIT_CLEARING'")
                .use { result -> if (result.next()) result.getLong(1) else null }
        }
    }

    fun createAccountTablesForRace() {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    create table if not exists lab13_account (
                        id bigint not null primary key,
                        available bigint not null,
                        version bigint not null default 0
                    ) engine=InnoDB
                    """.trimIndent(),
                )
                statement.execute(
                    """
                    create table if not exists lab13_external_account (
                        id bigint not null auto_increment primary key,
                        role varchar(64) not null unique,
                        balance bigint not null
                    ) engine=InnoDB
                    """.trimIndent(),
                )
            }
        }
    }

    private fun createTables() = createAccountTablesForRace()

    override fun close() = dataSource.close()

    companion object {
        fun <T> runTogether(workers: Int, operation: (Int) -> T): ParallelRun<T> {
            val executor = Executors.newFixedThreadPool(workers)
            val ready = CountDownLatch(workers)
            val start = CountDownLatch(1)
            try {
                val futures = (0 until workers).map { worker ->
                    executor.submit(Callable {
                        ready.countDown()
                        check(start.await(60, TimeUnit.SECONDS)) { "timed out waiting for the shared start" }
                        operation(worker)
                    })
                }
                check(ready.await(60, TimeUnit.SECONDS)) { "workers did not become ready" }
                val startedAt = System.nanoTime()
                start.countDown()
                val results = futures.map { it.get(180, TimeUnit.SECONDS) }
                return ParallelRun((System.nanoTime() - startedAt) / 1_000_000.0, results)
            } finally {
                start.countDown()
                executor.shutdownNow()
                executor.awaitTermination(10, TimeUnit.SECONDS)
            }
        }

        fun await(barrier: CyclicBarrier) {
            barrier.await(90, TimeUnit.SECONDS)
        }

        fun isDeadlock(exception: SQLException): Boolean =
            generateSequence(exception) { it.nextException }.any {
                it.errorCode == 1213 || it.sqlState == "40001"
            }

        fun isLockTimeout(exception: SQLException): Boolean =
            generateSequence(exception) { it.nextException }.any { it.errorCode == 1205 }

        fun rollbackQuietly(connection: Connection) {
            runCatching { connection.rollback() }
        }

        private fun envInt(name: String, default: Int): Int =
            System.getenv(name)?.toIntOrNull() ?: default

        private fun envLong(name: String, default: Long): Long =
            System.getenv(name)?.toLongOrNull() ?: default
    }
}

internal data class ParallelRun<T>(val elapsedMillis: Double, val values: List<T>)

internal data class DebitResult(
    val successful: Boolean,
    val retries: Int = 0,
)

internal data class TrialMetric(
    val elapsedMillis: Double,
    val successful: Int,
    val failed: Int,
    val retries: Long,
    val finalBalance: Long,
    val negativeRows: Int,
) {
    val throughputPerSecond: Double
        get() = successful / (elapsedMillis / 1_000.0)
}

internal fun summarize(label: String, metrics: List<TrialMetric>): String {
    val sortedTimes = metrics.map { it.elapsedMillis }.sorted()
    val sortedThroughputs = metrics.map { it.throughputPerSecond }.sorted()
    val medianTime = sortedTimes[sortedTimes.size / 2]
    val medianThroughput = sortedThroughputs[sortedThroughputs.size / 2]
    val timeRange = "${"%.2f".format(sortedTimes.first())}..${"%.2f".format(sortedTimes.last())} ms"
    val throughputRange = "${"%.1f".format(sortedThroughputs.first())}..${"%.1f".format(sortedThroughputs.last())} op/s"
    val failures = metrics.sumOf { it.failed }
    val retries = metrics.sumOf { it.retries }
    return "$label: median=${"%.2f".format(medianTime)} ms ($timeRange), " +
        "throughput median=${"%.1f".format(medianThroughput)} op/s ($throughputRange), " +
        "failures=$failures, retries=$retries"
}
