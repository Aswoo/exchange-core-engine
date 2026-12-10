package io.github.aswoo.exchange.sequencer

import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import io.github.aswoo.exchange.matching.CancelResult
import io.github.aswoo.exchange.matching.Side
import java.io.File
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 명세 #5: 순번 부여, 단일 스레드 처리, 결정적 재생, 거부·종료·스냅샷. */
class EngineTest {
    private fun submit(id: Long, side: Side, price: Long, qty: Long) =
        Request.Submit(id, side, Price(price, 0), Quantity(qty, 0))

    /** 서로 교차하지 않는 주문(매수는 낮은 가격, 매도는 높은 가격). */
    private fun restingOrder(id: Long) =
        if (id % 2 == 0L) submit(id, Side.BUY, 90, 1) else submit(id, Side.SELL, 110, 1)

    /** 스레드 [threads]개가 [perThread]개씩 동시에 넣고, 스레드별 (요청, Future) 목록을 돌려준다. */
    private fun concurrentRun(
        engine: Engine,
        threads: Int,
        perThread: Int,
        make: (Long, Random) -> Request,
    ): List<List<Pair<Request, CompletableFuture<Sequenced<Outcome>>>>> {
        val start = CountDownLatch(1)
        val results = List(threads) { ArrayList<Pair<Request, CompletableFuture<Sequenced<Outcome>>>>() }
        val workers = (0 until threads).map { t ->
            thread {
                val random = Random(t.toLong())
                start.await()
                for (i in 0 until perThread) {
                    val request = make(t * 10_000L + i + 1, random)
                    results[t] += request to engine.submit(request)
                }
            }
        }
        start.countDown()
        workers.forEach { it.join() }
        return results
    }

    private fun crossing(id: Long, random: Random) = submit(
        id,
        if (random.nextBoolean()) Side.BUY else Side.SELL,
        95L + random.nextInt(11),
        1L + random.nextInt(10),
    )

    // 1. 한 스레드에서 N개를 넣으면 순번이 1..N이다
    @Test
    fun `한 스레드에서 넣으면 순번이 1부터 N까지다`() {
        Engine().use { engine ->
            val futures = (1L..10L).map { engine.submit(restingOrder(it)) }
            assertEquals((1L..10L).toList(), futures.map { it.get().sequence })
        }
    }

    // 2. 여러 스레드가 동시에 넣어도 순번이 빈틈·중복 없이 1..N이다
    @Test
    fun `여러 스레드가 동시에 넣어도 순번에 빈틈과 중복이 없다`() {
        Engine().use { engine ->
            val runs = concurrentRun(engine, 4, 500) { id, _ -> restingOrder(id) }
            val sequences = runs.flatten().map { it.second.get().sequence }.sorted()
            assertEquals((1L..2000L).toList(), sequences)
        }
    }

    // 3. 순번 순서 = 실제 처리 순서. 한 스레드가 차례로 넣은 요청은 순번도 차례로 늘고, 로그는 순번 순서다
    @Test
    fun `순번 순서와 처리 순서가 같다`() {
        val engine = Engine()
        val runs = concurrentRun(engine, 4, 500) { id, _ -> restingOrder(id) }
        engine.close()

        // 처리기가 순번이 1씩 이어지는지 검사한다. 순서가 뒤집히면 엔진이 멈추고 Future가 실패한다.
        assertEquals(null, engine.failure)
        runs.forEach { run ->
            val sequences = run.map { it.second.get().sequence }
            assertEquals(sequences.sorted(), sequences, "한 스레드가 먼저 넣은 요청이 더 작은 순번을 받아야 한다")
        }
        assertEquals((1L..2000L).toList(), engine.requestLog().map { it.sequence })
    }

    // 4. 각 요청이 정확히 한 번 처리된다
    @Test
    fun `모든 요청이 정확히 한 번씩 처리된다`() {
        val engine = Engine()
        val runs = concurrentRun(engine, 4, 500) { id, random -> crossing(id, random) }
        engine.close()

        val submitted = runs.flatten().map { (it.first as Request.Submit).id }.sorted()
        val processed = engine.requestLog().map { (it.value as Request.Submit).id }.sorted()
        assertEquals(submitted, processed)
    }

    // 5. 결정적 재생: 동시에 넣은 교차 주문의 로그를 재생하면 결과와 최종 상태가 같다
    @Test
    fun `엔진이 만든 로그를 재생하면 결과와 최종 호가창이 같다`() {
        val engine = Engine()
        val runs = concurrentRun(engine, 4, 500) { id, random -> crossing(id, random) }
        val finalBook = (engine.submit(Request.Snapshot).get().value as Outcome.Book).snapshot
        engine.close()

        val original = runs.flatten().map { it.second.get() }.sortedBy { it.sequence }
        val (replayed, replayedBook) = replay(engine.requestLog().filter { it.value !is Request.Snapshot })

        assertEquals(original, replayed)
        assertEquals(finalBook, replayedBook)
        assertTrue(original.any { it.value is Outcome.Trades && (it.value as Outcome.Trades).events.isNotEmpty() }, "체결이 한 번도 없으면 약한 테스트다")
    }

    // 6. 같은 로그를 두 번 재생하면 결과가 같다(엔진 스레드 없이)
    @Test
    fun `같은 로그를 두 번 재생하면 결과가 같다`() {
        val random = Random(2026)
        val log = (1L..2000L).map { Sequenced(it, crossing(it, random)) }
        assertEquals(replay(log), replay(log))
    }

    // 7. 중복 id는 거부되고 루프는 살아 있으며 순번은 소비된다
    @Test
    fun `중복 id는 거부되고 이후 요청이 정상 처리된다`() {
        Engine().use { engine ->
            val first = engine.submit(submit(1, Side.SELL, 110, 1)).get()
            val duplicate = engine.submit(submit(1, Side.SELL, 110, 1)).get()
            val next = engine.submit(submit(2, Side.SELL, 111, 1)).get()

            assertTrue(first.value is Outcome.Trades)
            assertEquals(2L, duplicate.sequence)
            assertTrue(duplicate.value is Outcome.Rejected)
            assertEquals(3L, next.sequence)
            assertTrue(next.value is Outcome.Trades)
        }
    }

    // 8. close 전에 접수된 요청은 모두 처리되고, 닫힌 뒤 제출은 거부된다
    @Test
    fun `닫기 전에 접수한 요청은 모두 처리되고 닫은 뒤 제출은 거부된다`() {
        val engine = Engine()
        val futures = (1L..1000L).map { engine.submit(restingOrder(it)) }
        engine.close()

        assertTrue(futures.all { it.isDone && !it.isCompletedExceptionally })
        assertFailsWith<IllegalStateException> { engine.submit(restingOrder(1001)) }
    }

    // 9. 엔진 소스에 시계·난수가 없다
    @Test
    fun `엔진 소스에 시계와 난수가 없다`() {
        val forbidden = listOf("currentTimeMillis", "nanoTime", "Random", "UUID", "Instant.now", "LocalDateTime.now")
        val sources = listOf("src/main/kotlin", "../matching-engine/src/main/kotlin", "../journal/src/main/kotlin")
            .flatMap { File(it).walkTopDown().filter { f -> f.extension == "kt" }.toList() }
        assertTrue(sources.isNotEmpty(), "소스를 찾지 못했다. 작업 디렉터리를 확인하라")
        for (file in sources) {
            val text = file.readText()
            forbidden.forEach { assertTrue(it !in text, "${file.name}에 금지된 $it 가 있다") }
        }
    }

    // 10. 스냅샷 요청은 큐를 거쳐 그 순번 시점의 북을 돌려준다
    @Test
    fun `스냅샷은 요청한 순번 시점의 호가창이다`() {
        Engine().use { engine ->
            (1L..3L).forEach { engine.submit(submit(it, Side.SELL, 110 + it, 1)) }
            val snapshot = engine.submit(Request.Snapshot)
            (4L..5L).forEach { engine.submit(submit(it, Side.SELL, 110 + it, 1)) }

            val result = snapshot.get()
            assertEquals(4L, result.sequence)
            assertEquals(listOf(1L, 2L, 3L), (result.value as Outcome.Book).snapshot.asks.map { it.id })
        }
    }

    @Test
    fun `취소 요청도 순번을 받고 결과를 돌려준다`() {
        Engine().use { engine ->
            engine.submit(submit(1, Side.SELL, 110, 3))
            val cancelled = engine.submit(Request.Cancel(1)).get()
            val missing = engine.submit(Request.Cancel(1)).get()

            assertEquals(Outcome.Canceled(CancelResult.Cancelled(1, Quantity(3, 0))), cancelled.value)
            assertEquals(Outcome.Canceled(CancelResult.NotFound), missing.value)
            assertEquals(3L, missing.sequence)
        }
    }

    // 11. 종료와 제출이 동시에 일어나도 접수된 요청은 반드시 끝난다(영영 기다리는 Future가 없다)
    @Test
    fun `종료와 제출이 동시에 일어나도 접수된 요청은 모두 완료된다`() {
        repeat(300) {
            val engine = Engine()
            val accepted = java.util.concurrent.ConcurrentLinkedQueue<CompletableFuture<Sequenced<Outcome>>>()
            val workers = (1..4).map { t ->
                thread {
                    var id = t * 100_000L
                    while (true) {
                        try {
                            accepted += engine.submit(restingOrder(++id))
                        } catch (e: IllegalStateException) {
                            return@thread // 닫혔다
                        }
                    }
                }
            }
            Thread.sleep(1)
            engine.close()
            workers.forEach { it.join() }
            accepted.forEach { it.get(5, java.util.concurrent.TimeUnit.SECONDS) } // 시간 초과면 접수만 되고 처리되지 않은 요청이다
        }
    }

    // 12. 예상 못 한 오류(곱셈 오버플로)가 나면 그 요청은 실패로 알리고, 엔진은 멈추며 남은 요청도 영영 기다리지 않는다
    @Test
    fun `예상 못 한 오류가 나면 엔진이 멈추고 대기 중인 요청이 모두 실패로 끝난다`() {
        val engine = Engine()
        val huge = Long.MAX_VALUE
        engine.submit(submit(1, Side.SELL, huge, 2))
        val boom = engine.submit(submit(2, Side.BUY, huge, 2)) // 금액 계산에서 오버플로
        val after = (3L..50L).map { runCatching { engine.submit(restingOrder(it)) } }
        engine.close()

        assertTrue(boom.isCompletedExceptionally)
        assertTrue(engine.failure is ArithmeticException, "멈춘 이유를 조회할 수 있어야 한다: ${engine.failure}")
        after.forEach { result ->
            // 제출이 거부됐거나(이미 닫힘), 큐에 들어갔다면 실패로 끝나야 한다
            result.fold({ assertTrue(it.isCompletedExceptionally) }, { assertTrue(it is IllegalStateException) })
        }
        assertFailsWith<IllegalStateException> { engine.submit(restingOrder(100)) }
    }

    // 13. 취소가 섞인 동시 실행도 재생하면 결과와 최종 호가창이 같다
    @Test
    fun `취소가 섞인 동시 실행도 재생하면 같은 결과가 나온다`() {
        val engine = Engine()
        val runs = concurrentRun(engine, 4, 500) { id, random ->
            if (random.nextInt(100) < 20) Request.Cancel((id / 10_000) * 10_000L + 1 + random.nextInt(500))
            else crossing(id, random)
        }
        val finalBook = (engine.submit(Request.Snapshot).get().value as Outcome.Book).snapshot
        engine.close()

        val original = runs.flatten().map { it.second.get() }.sortedBy { it.sequence }
        val (replayed, replayedBook) = replay(engine.requestLog().filter { it.value !is Request.Snapshot })

        assertEquals(original, replayed)
        assertEquals(finalBook, replayedBook)
        val cancels = original.count { (it.value as? Outcome.Canceled)?.result is CancelResult.Cancelled }
        assertTrue(cancels > 20, "성공한 취소가 $cancels 건뿐이라 약한 테스트다")
    }

    // 3의 보강. 처리기는 순번이 1씩 이어지지 않으면 거부가 아니라 오류로 멈춘다
    @Test
    fun `처리기는 순번이 이어지지 않으면 오류를 던진다`() {
        val processor = Processor()
        assertFailsWith<IllegalStateException> { processor.apply(2, Request.Snapshot) }
        processor.apply(1, Request.Snapshot)
        assertFailsWith<IllegalStateException> { processor.apply(1, Request.Snapshot) }
        processor.apply(2, Request.Snapshot)
    }
}
