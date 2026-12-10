package io.github.aswoo.exchange.sequencer

import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import io.github.aswoo.exchange.journal.CorruptedJournalException
import io.github.aswoo.exchange.journal.FileJournal
import io.github.aswoo.exchange.journal.Journal
import io.github.aswoo.exchange.matching.Side
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 명세 #6: write-ahead 순서, 기록 실패 시 상태 불변, 재시작 복구, 순번 이어쓰기, 반복 재시작. */
class JournalEngineTest {
    private val created = mutableListOf<Path>()

    @AfterTest
    fun cleanup() = created.forEach { it.deleteIfExists() }

    private fun tmp(): Path = Files.createTempFile("engine-journal", ".log").also { created.add(it) }

    private fun submit(id: Long, side: Side, price: Long, qty: Long) =
        Request.Submit(id, side, Price(price, 0), Quantity(qty, 0))

    private fun resting(id: Long) = if (id % 2 == 0L) submit(id, Side.BUY, 90, 1) else submit(id, Side.SELL, 110, 1)

    private fun crossing(id: Long, random: Random) = submit(
        id,
        if (random.nextBoolean()) Side.BUY else Side.SELL,
        95L + random.nextInt(11),
        1L + random.nextInt(10),
    )

    /** 호출 순서를 기록하고 원하는 때 실패하는 가짜 로그. 로그에 쓰는 것은 엔진 스레드 하나다. */
    private class FakeJournal(
        val failAppendAt: Int = -1,
        val failSyncAt: Int = -1,
        val syncGate: CountDownLatch? = null,
    ) : Journal {
        val events: MutableList<String> = Collections.synchronizedList(ArrayList())
        val syncEntered = CountDownLatch(1)
        private var appends = 0
        private var syncs = 0

        override fun append(sequence: Long, payload: ByteArray) {
            if (++appends == failAppendAt) throw IOException("append 실패")
            events += "append:$sequence"
        }

        override fun sync() {
            if (++syncs == failSyncAt) throw IOException("sync 실패")
            events += "sync"
            syncEntered.countDown()
            syncGate?.await()
        }

        override fun close() {
            events += "close"
        }
    }

    // 7. 응답은 append와 sync가 끝난 뒤에 나온다
    @Test
    fun `응답은 기록과 sync가 끝난 뒤에야 완료된다`() {
        val gate = CountDownLatch(1)
        val fake = FakeJournal(syncGate = gate)
        val engine = Engine(fake)

        val reply = engine.submit(resting(1))
        assertTrue(fake.syncEntered.await(5, TimeUnit.SECONDS), "sync에 들어가지 못했다")
        assertEquals(listOf("append:1", "sync"), fake.events.toList(), "append가 sync보다 앞서야 한다")
        assertFalse(reply.isDone, "sync가 끝나기 전에 응답이 나가면 안 된다")

        gate.countDown()
        assertEquals(1L, reply.get(5, TimeUnit.SECONDS).sequence)
        engine.close()
    }

    // 8. 기록이 실패하면 오더북은 바뀌지 않고 그 요청은 실패하며 엔진은 멈춘다
    private fun assertFailureLeavesBookUntouched(journal: FakeJournal, message: String) {
        val engine = Engine(journal)
        engine.submit(resting(1)).get(5, TimeUnit.SECONDS)
        engine.submit(resting(3)).get(5, TimeUnit.SECONDS)
        val failed = engine.submit(resting(5))

        assertFailsWith<ExecutionException> { failed.get(5, TimeUnit.SECONDS) }
        engine.close()

        assertEquals(message, engine.failure?.message)
        assertEquals(listOf(1L, 3L), engine.finalSnapshot().asks.map { it.id }, "기록에 실패한 주문이 오더북에 들어갔다")
        assertEquals(listOf(1L, 2L), engine.requestLog().map { it.sequence })
        assertFailsWith<IllegalStateException> { engine.submit(resting(7)) }
    }

    @Test
    fun `append가 실패하면 적용하지 않고 엔진이 멈춘다`() = assertFailureLeavesBookUntouched(FakeJournal(failAppendAt = 3), "append 실패")

    @Test
    fun `sync가 실패하면 적용하지 않고 엔진이 멈춘다`() = assertFailureLeavesBookUntouched(FakeJournal(failSyncAt = 3), "sync 실패")

    // 9, 10. 재시작 복구: 4스레드 교차 주문 뒤 같은 파일로 새 엔진을 열면 호가창이 같고 순번이 이어진다
    @Test
    fun `재시작하면 호가창이 같고 순번이 이어진다`() {
        val path = tmp()
        val engine = Engine(FileJournal.open(path))
        val start = CountDownLatch(1)
        val futures = Collections.synchronizedList(ArrayList<CompletableFuture<*>>())
        val workers = (0 until 4).map { t ->
            thread {
                val random = Random(t.toLong())
                start.await()
                for (i in 1..500) futures += engine.submit(crossing(t * 10_000L + i, random))
            }
        }
        start.countDown()
        workers.forEach { it.join() }
        engine.close()
        futures.forEach { it.get() }
        val before = engine.finalSnapshot()
        val trades = engine.requestLog().size

        assertEquals(2000, trades)
        assertTrue(before.bids.isNotEmpty() && before.asks.isNotEmpty(), "한쪽이 비면 약한 테스트다")

        val recovered = Engine.recover(path)
        val first = recovered.submit(Request.Snapshot).get(5, TimeUnit.SECONDS)
        recovered.close()

        assertEquals(2001L, first.sequence, "이어서 N+1부터 받아야 한다")
        assertEquals(before, (first.value as Outcome.Book).snapshot)
        assertEquals(before, recovered.finalSnapshot())
    }

    // 11. 거부된 요청도 기록되고 재시작 뒤에 같은 거부로 재생된다
    @Test
    fun `거부된 요청도 기록되고 재시작 뒤에도 같은 거부로 재생된다`() {
        val path = tmp()
        Engine(FileJournal.open(path)).use { engine ->
            assertTrue(engine.submit(resting(1)).get().value is Outcome.Trades)
            assertTrue(engine.submit(resting(1)).get().value is Outcome.Rejected)
        }
        FileJournal.open(path).use { assertEquals(2, it.recovered.size) }

        val recovered = Engine.recover(path)
        val again = recovered.submit(resting(1)).get(5, TimeUnit.SECONDS) // 북에 아직 #1이 있다
        recovered.close()

        assertEquals(3L, again.sequence)
        assertTrue(again.value is Outcome.Rejected)
        val (outcomes, _) = replay(recovered.requestLog())
        assertTrue(outcomes[1].value is Outcome.Rejected, "로그 속 두 번째 요청은 재생해도 거부여야 한다")
    }

    // 12(엔진 단위). 꼬리가 끊긴 로그로도 엔진이 복구된다
    @Test
    fun `꼬리가 끊긴 로그로도 엔진이 복구되고 이어서 기록한다`() {
        val path = tmp()
        val random = Random(7)
        val requests = (1L..50L).map { crossing(it, random) }
        Engine(FileJournal.open(path)).use { engine -> requests.forEach { engine.submit(it).get() } }
        path.writeBytes(path.readBytes().let { it.copyOf(it.size - 5) }) // 마지막 레코드가 쓰다 끊김

        val expected = Engine().also { engine -> requests.take(49).forEach { engine.submit(it).get() }; engine.close() }
        val recovered = Engine.recover(path)
        val next = recovered.submit(Request.Snapshot).get(5, TimeUnit.SECONDS)
        recovered.close()

        assertEquals(50L, next.sequence, "잘린 50번이 빠지고 49 다음인 50번을 받는다")
        assertEquals(expected.finalSnapshot(), (next.value as Outcome.Book).snapshot)
        FileJournal.open(path).use { assertEquals(50, it.recovered.size) }
    }

    @Test
    fun `중간이 훼손된 로그는 복구를 거부한다`() {
        val path = tmp()
        Engine(FileJournal.open(path)).use { engine -> (1L..5L).forEach { engine.submit(resting(it)).get() } }
        val bytes = path.readBytes()
        bytes[30] = (bytes[30].toInt() xor 0x5A).toByte()
        path.writeBytes(bytes)

        assertFailsWith<CorruptedJournalException> { Engine.recover(path) }
    }

    // 13. 재시작 -> 기록 -> 재시작을 반복해도 처음부터 끝까지 한 번에 돌린 것과 결과가 같다
    @Test
    fun `여러 번 재시작해도 한 번에 돌린 것과 호가창이 같다`() {
        val path = tmp()
        val reference = Engine()

        repeat(3) { round ->
            val random = Random(round.toLong())
            val engine = if (round == 0) Engine(FileJournal.open(path)) else Engine.recover(path)
            (1L..100L).forEach { i ->
                val request = crossing(round * 1_000L + i, random)
                engine.submit(request).get(5, TimeUnit.SECONDS)
                reference.submit(request).get(5, TimeUnit.SECONDS)
            }
            engine.close()
        }
        reference.close()

        val last = Engine.recover(path)
        last.close()
        assertEquals(300, last.requestLog().size)
        assertEquals(reference.finalSnapshot(), last.finalSnapshot())
    }
}
