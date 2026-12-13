package io.github.aswoo.exchange.sequencer

import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import io.github.aswoo.exchange.journal.FileJournal
import io.github.aswoo.exchange.matching.BookSnapshot
import io.github.aswoo.exchange.matching.RestingOrderView
import io.github.aswoo.exchange.matching.Side
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections
import java.util.HexFormat
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.io.path.deleteIfExists
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** 명세 #7: 상태 해시. 같은 상태는 같은 해시, 다른 상태는 다른 해시, 형식은 고정. */
class StateHashTest {
    private val created = mutableListOf<Path>()

    @AfterTest
    fun cleanup() = created.forEach { it.deleteIfExists() }

    private fun tmp(): Path = Files.createTempFile("state-hash", ".log").also { created.add(it) }

    private fun order(id: Long, price: Long, remaining: Long, priceScale: Int = 0, qtyScale: Int = 0) =
        RestingOrderView(id, Price(price, priceScale), Quantity(remaining, qtyScale))

    private fun book(bids: List<RestingOrderView> = emptyList(), asks: List<RestingOrderView> = emptyList()) =
        BookSnapshot(bids, asks)

    private fun submit(id: Long, side: Side, price: Long, qty: Long) =
        Request.Submit(id, side, Price(price, 0), Quantity(qty, 0))

    private fun randomLog(seed: Long, size: Int): List<Sequenced<Request>> {
        val random = Random(seed)
        return (1L..size).map { seq ->
            val request: Request =
                if (random.nextInt(100) < 15) Request.Cancel(1L + random.nextInt(maxOf(1, seq.toInt())))
                else submit(seq, if (random.nextBoolean()) Side.BUY else Side.SELL, 95L + random.nextInt(11), 1L + random.nextInt(10))
            Sequenced(seq, request)
        }
    }

    private val base = book(
        bids = listOf(order(2, 100, 5)),
        asks = listOf(order(1, 110, 3)),
    )

    // 1. 같은 로그를 두 번 재생하면 해시가 같다
    @Test
    fun `같은 로그를 두 번 재생하면 해시가 같다`() {
        val log = randomLog(2026, 500)
        assertEquals(hashOfLog(log), hashOfLog(log))
    }

    // 2. 4스레드로 돌린 엔진의 해시 = 그 로그를 재생한 해시
    @Test
    fun `엔진의 해시와 로그 재생 해시가 같다`() {
        val engine = Engine()
        val start = CountDownLatch(1)
        val futures = Collections.synchronizedList(ArrayList<CompletableFuture<*>>())
        val workers = (0 until 4).map { t ->
            thread {
                val random = Random(t.toLong())
                start.await()
                for (i in 1..500) {
                    futures += engine.submit(
                        submit(t * 10_000L + i, if (random.nextBoolean()) Side.BUY else Side.SELL, 95L + random.nextInt(11), 1L + random.nextInt(10)),
                    )
                }
            }
        }
        start.countDown()
        workers.forEach { it.join() }
        engine.close()

        assertEquals(hashOfLog(engine.requestLog()), engine.finalStateHash())
        assertTrue(engine.finalSnapshot().bids.isNotEmpty() || engine.finalSnapshot().asks.isNotEmpty(), "빈 북이면 약한 테스트다")
    }

    // 3. 재시작 복구한 엔진의 해시 = 복구 전 엔진의 해시
    @Test
    fun `복구한 엔진의 해시가 복구 전과 같다`() {
        val path = tmp()
        val engine = Engine(FileJournal.open(path))
        randomLog(7, 300).forEach { engine.submit(it.value).get() }
        engine.close()
        val before = engine.finalStateHash()

        val recovered = Engine.recover(path)
        recovered.close()

        assertEquals(before, recovered.finalStateHash())
        assertEquals(before, hashOfLog(recovered.requestLog()))
    }

    // 4. 다른 경로, 같은 상태: 같은 호가창이 되고 마지막 순번도 같으면 해시가 같다
    @Test
    fun `다른 경로로 같은 상태에 도착해도 해시가 같다`() {
        val a = listOf(submit(1, Side.SELL, 110, 5), Request.Cancel(99)) // 없는 id 취소
        val b = listOf(submit(1, Side.SELL, 110, 8), submit(2, Side.BUY, 110, 3)) // 3 체결, #1 잔량 5
        fun log(requests: List<Request>) = requests.mapIndexed { i, r -> Sequenced(i + 1L, r) }

        assertEquals(replay(log(a)).second, replay(log(b)).second, "두 경로의 호가창이 같아야 이 테스트가 성립한다")
        assertEquals(hashOfLog(log(a)), hashOfLog(log(b)))
    }

    // 5. 주문의 필드 하나만 바꿔도 해시가 달라진다
    @Test
    fun `주문의 어느 필드든 하나만 바뀌면 해시가 달라진다`() {
        val baseHash = stateHash(3, base)
        val variants = mapOf(
            "id" to book(listOf(order(9, 100, 5)), listOf(order(1, 110, 3))),
            "가격 units" to book(listOf(order(2, 101, 5)), listOf(order(1, 110, 3))),
            "가격 scale" to book(listOf(order(2, 100, 5, priceScale = 1)), listOf(order(1, 110, 3))),
            "잔량 units" to book(listOf(order(2, 100, 6)), listOf(order(1, 110, 3))),
            "잔량 scale" to book(listOf(order(2, 100, 5, qtyScale = 1)), listOf(order(1, 110, 3))),
            "매도 id" to book(listOf(order(2, 100, 5)), listOf(order(9, 110, 3))),
            "매도 가격" to book(listOf(order(2, 100, 5)), listOf(order(1, 111, 3))),
            "매도 잔량" to book(listOf(order(2, 100, 5)), listOf(order(1, 110, 4))),
            "방향(매수 -> 매도)" to book(emptyList(), listOf(order(2, 100, 5), order(1, 110, 3))),
        )
        variants.forEach { (name, snapshot) -> assertNotEquals(baseHash, stateHash(3, snapshot), name) }
        assertEquals(variants.size, variants.values.map { stateHash(3, it) }.toSet().size, "변형끼리도 서로 달라야 한다")
    }

    // 6. 같은 가격 레벨 안의 순서가 바뀌면 해시가 달라진다
    @Test
    fun `같은 가격 레벨에서 주문 순서가 바뀌면 해시가 달라진다`() {
        val ab = book(bids = listOf(order(1, 100, 5), order(2, 100, 5)))
        val ba = book(bids = listOf(order(2, 100, 5), order(1, 100, 5)))
        assertNotEquals(stateHash(2, ab), stateHash(2, ba))
    }

    // 7. 마지막 순번만 다르면 해시가 달라진다
    @Test
    fun `마지막 순번만 다르면 해시가 달라진다`() {
        assertNotEquals(stateHash(3, base), stateHash(4, base))
    }

    // 8. 목록 경계가 모호하지 않다
    @Test
    fun `매수와 매도의 경계가 달라지면 해시가 달라진다`() {
        val a = order(1, 100, 5)
        val b = order(2, 100, 5)
        val hashes = listOf(
            book(bids = listOf(a, b)),
            book(bids = listOf(a), asks = listOf(b)),
            book(asks = listOf(a, b)),
        ).map { stateHash(2, it) }
        assertEquals(3, hashes.toSet().size)
    }

    // 9. 빈 호가창도 해시가 정의되어 있고 순번에 따라 달라진다
    @Test
    fun `빈 호가창도 해시가 있고 순번에 따라 달라진다`() {
        val empty = stateHash(0, book())
        assertTrue(Regex("[0-9a-f]{64}").matches(empty), empty)
        assertNotEquals(empty, stateHash(1, book()))
    }

    // 10. 골든 벡터: 형식이 구현과 별개로 고정되어 있다
    @Test
    fun `해시 형식이 고정되어 있다`() {
        val snapshot = book(
            bids = listOf(order(2, 100, 5)),
            asks = listOf(order(1, 110, 3), order(4, 111, 7)),
        )
        // 구현 코드를 쓰지 않고 형식 설명만 보고 다시 만든 바이트
        val expectedBytes = ByteBuffer.allocate(113)
            .put(1).putLong(3).putInt(1)
            .putLong(2).putLong(100).putInt(0).putLong(5).putInt(0)
            .putInt(2)
            .putLong(1).putLong(110).putInt(0).putLong(3).putInt(0)
            .putLong(4).putLong(111).putInt(0).putLong(7).putInt(0)
            .array()
        val independent = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(expectedBytes))

        assertEquals(independent, stateHash(3, snapshot))
        // 파이썬(struct, hashlib)으로 따로 계산해 박아 둔 값. 형식이 바뀌면 이 줄이 실패해 알려 준다
        assertEquals("b854d16097e9d63ffa36d0662f7c934cf046c48aa131839c7d8ae5510eb442cc", stateHash(3, snapshot))
        assertEquals("f0d278eacbee4eeac1f3cc75d5efda8dc5dff129bed3da9ad3b0e11fc64ae910", stateHash(0, book()))
    }

    // 11. 접두어 일치: 모든 k에서 "k번째 직후의 해시 = 앞의 k개를 재생한 해시"
    @Test
    fun `모든 시점에서 단계별 해시와 접두어 재생 해시가 같다`() {
        val log = randomLog(11, 300)
        val processor = Processor()
        log.forEachIndexed { index, entry ->
            processor.apply(entry.sequence, entry.value)
            val k = index + 1
            assertEquals(hashOfLog(log.take(k)), stateHash(k.toLong(), processor.snapshot()), "k=$k")
        }
    }

    // 12. 서로 다른 시드의 최종 해시가 모두 다르다
    @Test
    fun `서로 다른 입력 100개의 최종 해시가 모두 다르다`() {
        val hashes = (1L..100L).map { hashOfLog(randomLog(it, 200)) }
        assertEquals(100, hashes.toSet().size)
    }

    // 13. 해시를 계산해도 상태가 바뀌지 않는다
    @Test
    fun `해시를 계산해도 상태가 바뀌지 않는다`() {
        val engine = Engine()
        randomLog(3, 200).forEach { engine.submit(it.value).get() }
        engine.close()
        val snapshotBefore = engine.finalSnapshot()
        val logBefore = engine.requestLog()

        val first = engine.finalStateHash()
        val second = engine.finalStateHash()

        assertEquals(first, second)
        assertEquals(snapshotBefore, engine.finalSnapshot())
        assertEquals(logBefore, engine.requestLog())
    }
}
