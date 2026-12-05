package io.github.aswoo.exchange.matching

import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import io.github.aswoo.exchange.common.notional
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 명세 9~13: 시드를 고정한 무작위 주문으로 불변식·결정성·기준 구현 일치를 확인한다. */
class OrderBookPropertyTest {
    // 가격 범위를 좁게 잡아 교차와 같은 가격 레벨 충돌이 자주 일어나게 한다.
    private fun orders(seed: Long, count: Int): List<Order> {
        val random = Random(seed)
        return List(count) { index ->
            val id = index + 1L
            Order(
                id = id,
                side = if (random.nextBoolean()) Side.BUY else Side.SELL,
                price = Price(random.nextLong(95, 106), 0),
                quantity = Quantity(random.nextLong(1, 11), 0),
                sequence = id, // 접수 순서가 곧 sequence다
            )
        }
    }

    private val seeds = listOf(1L, 2L, 3L, 2026_12_05L, 99L)

    private fun List<RestingOrderView>.units() = sumOf { it.remaining.units }

    // 9. 수량 보존: 접수한 수량의 합 = 체결 수량 합의 2배(taker와 maker가 각각 소모) + 북에 남은 수량
    @Test
    fun `접수 수량은 체결과 북 잔량으로 보존된다`() {
        for (seed in seeds) {
            val book = OrderBook()
            var submitted = 0L
            var traded = 0L
            for (order in orders(seed, 2_000)) {
                val trades = book.submit(order)
                submitted += order.quantity.units
                traded += trades.sumOf { it.quantity.units }

                val snapshot = book.snapshot()
                assertEquals(submitted, 2 * traded + snapshot.bids.units() + snapshot.asks.units(), "seed=$seed order=${order.id}")

                // 방금 접수한 주문: 못 채운 만큼만 북에 남는다.
                val filled = trades.sumOf { it.quantity.units }
                val rested = (snapshot.bids + snapshot.asks).find { it.id == order.id }?.remaining?.units ?: 0L
                assertEquals(order.quantity.units - filled, rested, "seed=$seed order=${order.id}")
            }
        }
    }

    // 10. 북은 항상 교차하지 않는다
    @Test
    fun `북은 어느 시점에도 교차 상태가 아니다`() {
        for (seed in seeds) {
            val book = OrderBook()
            for (order in orders(seed, 2_000)) {
                book.submit(order)
                val bid = book.bestBid()
                val ask = book.bestAsk()
                if (bid != null && ask != null) assertTrue(bid < ask, "seed=$seed order=${order.id} bid=$bid ask=$ask")
            }
        }
    }

    // 11. 이벤트의 체결 금액 = notional(가격, 수량)
    @Test
    fun `모든 체결 이벤트의 금액은 notional과 같다`() {
        for (seed in seeds) {
            val book = OrderBook()
            for (order in orders(seed, 2_000)) {
                for (trade in book.submit(order)) {
                    assertEquals(notional(trade.price, trade.quantity), trade.notional, "seed=$seed trade=$trade")
                }
            }
        }
    }

    // 12. 결정성: 같은 입력 순서는 항상 같은 이벤트와 같은 상태를 만든다
    @Test
    fun `같은 입력은 같은 이벤트와 같은 상태를 만든다`() {
        for (seed in seeds) {
            val input = orders(seed, 2_000)
            fun run(): Pair<List<TradeEvent>, BookSnapshot> {
                val book = OrderBook()
                val events = input.flatMap { book.submit(it) }
                return events to book.snapshot()
            }
            assertEquals(run(), run(), "seed=$seed")
        }
    }

    // 13. 기준 구현과 같은 결과
    @Test
    fun `정렬 리스트 기준 구현과 이벤트와 북 상태가 모두 같다`() {
        for (seed in seeds) {
            val book = OrderBook()
            val reference = ReferenceBook()
            for (order in orders(seed, 2_000)) {
                assertEquals(reference.submit(order), book.submit(order), "seed=$seed order=${order.id} 이벤트")
                assertEquals(reference.snapshot(), book.snapshot(), "seed=$seed order=${order.id} 북 상태")
            }
        }
    }

    // 입력이 한쪽으로 치우치면 위 속성 테스트가 아무것도 검증하지 못한다. 입력이 충분히 다양한지 확인한다.
    @Test
    fun `무작위 입력이 체결 부분체결 깊은 호가창을 모두 만든다`() {
        val book = OrderBook()
        var events = 0
        var partialTakers = 0
        var maxDepth = 0
        for (order in orders(1L, 2_000)) {
            val trades = book.submit(order)
            events += trades.size
            val filled = trades.sumOf { it.quantity.units }
            if (filled > 0 && filled < order.quantity.units) partialTakers++
            val snapshot = book.snapshot()
            maxDepth = maxOf(maxDepth, snapshot.bids.size, snapshot.asks.size)
        }
        assertTrue(events > 1_000, "체결이 너무 적다: $events")
        assertTrue(partialTakers > 50, "부분체결이 너무 적다: $partialTakers")
        assertTrue(maxDepth > 50, "호가창이 너무 얕다: $maxDepth")
    }
}
