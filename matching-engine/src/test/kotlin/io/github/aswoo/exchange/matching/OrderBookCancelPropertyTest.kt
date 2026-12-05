package io.github.aswoo.exchange.matching

import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 명세 #4의 10~12: 취소가 섞인 무작위 입력에서 수량 보존, 기준 구현 일치, 결정성. */
class OrderBookCancelPropertyTest {
    private sealed interface Op {
        data class Submit(val order: Order) : Op
        data class Cancel(val orderId: Long) : Op
    }

    /** 한 연산의 결과. 체결 목록이거나 취소 결과다. */
    private sealed interface Outcome {
        data class Trades(val trades: List<TradeEvent>) : Outcome
        data class Canceled(val result: CancelResult) : Outcome
    }

    // 약 15%는 취소다. 취소 대상은 이미 접수한 id 중에서 고르므로 북에 남은 주문, 이미 체결된 주문,
    // 이미 취소된 주문이 모두 섞인다. 가끔은 한 번도 접수된 적 없는 id도 넣는다.
    private fun ops(seed: Long, count: Int): List<Op> {
        val random = Random(seed)
        var nextId = 1L
        return List(count) {
            if (nextId > 1 && random.nextInt(100) < 15) {
                val target = when (random.nextInt(10)) {
                    0 -> 1_000_000L + random.nextInt(100) // 한 번도 접수된 적 없는 id
                    in 1..6 -> random.nextLong(maxOf(1L, nextId - 40), nextId) // 최근 id라 아직 북에 남아 있을 가능성이 높다
                    else -> random.nextLong(1, nextId) // 오래된 id: 대부분 이미 체결됐거나 취소됐다
                }
                Op.Cancel(target)
            } else {
                val id = nextId++
                Op.Submit(
                    Order(
                        id = id,
                        side = if (random.nextBoolean()) Side.BUY else Side.SELL,
                        price = Price(random.nextLong(95, 106), 0),
                        quantity = Quantity(random.nextLong(1, 11), 0),
                        sequence = id,
                    ),
                )
            }
        }
    }

    private val seeds = listOf(1L, 2L, 3L, 2026_12_05L, 99L)

    private fun List<RestingOrderView>.units() = sumOf { it.remaining.units }

    // 10. 수량 보존: 접수 합 = 체결 합 × 2 + 취소 합 + 북 잔량
    @Test
    fun `취소가 섞여도 접수 수량은 체결 취소 북 잔량으로 보존된다`() {
        for (seed in seeds) {
            val book = OrderBook()
            var submitted = 0L
            var traded = 0L
            var canceled = 0L
            for (op in ops(seed, 2_000)) {
                when (op) {
                    is Op.Submit -> {
                        submitted += op.order.quantity.units
                        traded += book.submit(op.order).sumOf { it.quantity.units }
                    }
                    is Op.Cancel -> (book.cancel(op.orderId) as? CancelResult.Cancelled)?.let { canceled += it.canceledQuantity.units }
                }
                val snapshot = book.snapshot()
                assertEquals(
                    submitted,
                    2 * traded + canceled + snapshot.bids.units() + snapshot.asks.units(),
                    "seed=$seed op=$op",
                )
            }
        }
    }

    // 11. 기준 구현과 같은 결과(이벤트, 취소 결과, 북 상태)
    @Test
    fun `취소가 섞인 입력에서 기준 구현과 결과와 북 상태가 모두 같다`() {
        for (seed in seeds) {
            val book = OrderBook()
            val reference = ReferenceBook()
            for (op in ops(seed, 2_000)) {
                when (op) {
                    is Op.Submit -> assertEquals(reference.submit(op.order), book.submit(op.order), "seed=$seed op=$op")
                    is Op.Cancel -> assertEquals(reference.cancel(op.orderId), book.cancel(op.orderId), "seed=$seed op=$op")
                }
                assertEquals(reference.snapshot(), book.snapshot(), "seed=$seed op=$op 북 상태")
            }
        }
    }

    // 12. 결정성
    @Test
    fun `취소가 섞인 입력도 두 번 실행하면 같은 결과와 같은 상태를 만든다`() {
        for (seed in seeds) {
            val input = ops(seed, 2_000)
            fun run(): Pair<List<Outcome>, BookSnapshot> {
                val book = OrderBook()
                val outcomes = input.map { op ->
                    when (op) {
                        is Op.Submit -> Outcome.Trades(book.submit(op.order))
                        is Op.Cancel -> Outcome.Canceled(book.cancel(op.orderId))
                    }
                }
                return outcomes to book.snapshot()
            }
            assertEquals(run(), run(), "seed=$seed")
        }
    }

    // 입력이 한쪽으로 치우치면 위 테스트가 아무것도 검증하지 못한다.
    @Test
    fun `무작위 입력이 성공 취소 실패 취소 체결을 모두 충분히 만든다`() {
        val book = OrderBook()
        var cancelled = 0
        var notFound = 0
        var trades = 0
        for (op in ops(1L, 2_000)) {
            when (op) {
                is Op.Submit -> trades += book.submit(op.order).size
                is Op.Cancel -> when (book.cancel(op.orderId)) {
                    is CancelResult.Cancelled -> cancelled++
                    CancelResult.NotFound -> notFound++
                }
            }
        }
        assertTrue(cancelled > 60, "성공한 취소가 너무 적다: $cancelled")
        assertTrue(notFound > 100, "실패한 취소가 너무 적다: $notFound")
        assertTrue(trades > 500, "체결이 너무 적다: $trades")
    }
}
