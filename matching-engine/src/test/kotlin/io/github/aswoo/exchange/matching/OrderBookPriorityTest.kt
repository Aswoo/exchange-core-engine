package io.github.aswoo.exchange.matching

import io.github.aswoo.exchange.common.Money
import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OrderBookPriorityTest {
    private fun price(units: Long) = Price(units, 0)
    private fun qty(units: Long) = Quantity(units, 0)
    private fun order(id: Long, side: Side, price: Long, quantity: Long, sequence: Long = id) =
        Order(id, side, price(price), qty(quantity), sequence)

    private fun List<TradeEvent>.makerIds() = map { it.makerOrderId }

    // 1. 가격 우선
    @Test
    fun `매도 호가는 싼 가격부터 체결된다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 101, 1))
        book.submit(order(2, Side.SELL, 100, 1))
        book.submit(order(3, Side.SELL, 102, 1))

        val trades = book.submit(order(10, Side.BUY, 105, 2))

        assertEquals(listOf(2L, 1L), trades.makerIds()) // 100, 101 순서. 102는 남는다
        assertEquals(price(102), book.bestAsk())
    }

    @Test
    fun `매수 호가는 비싼 가격부터 체결된다`() {
        val book = OrderBook()
        book.submit(order(1, Side.BUY, 99, 1))
        book.submit(order(2, Side.BUY, 101, 1))
        book.submit(order(3, Side.BUY, 100, 1))

        val trades = book.submit(order(10, Side.SELL, 95, 2))

        assertEquals(listOf(2L, 3L), trades.makerIds()) // 101, 100 순서. 99는 남는다
        assertEquals(price(99), book.bestBid())
    }

    // 2. 같은 가격은 시간 우선
    @Test
    fun `같은 가격이면 먼저 접수된 주문이 먼저 체결된다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 1, sequence = 1))
        book.submit(order(2, Side.SELL, 100, 1, sequence = 2))
        book.submit(order(3, Side.SELL, 100, 1, sequence = 3))

        val trades = book.submit(order(10, Side.BUY, 100, 2))

        assertEquals(listOf(1L, 2L), trades.makerIds())
        assertEquals(price(100), book.bestAsk()) // 3번이 남아 있다
    }

    // 3. 교차하지 않으면 체결 없이 북에 들어간다
    @Test
    fun `교차하지 않으면 체결 없이 북에 쌓인다`() {
        val book = OrderBook()
        assertEquals(emptyList(), book.submit(order(1, Side.BUY, 99, 1)))
        assertEquals(emptyList(), book.submit(order(2, Side.SELL, 100, 1)))

        assertEquals(price(99), book.bestBid())
        assertEquals(price(100), book.bestAsk())
    }

    @Test
    fun `빈 북에는 최우선 호가가 없다`() {
        val book = OrderBook()
        assertNull(book.bestBid())
        assertNull(book.bestAsk())
    }

    // 4. 경계: 같은 가격은 체결된다, 한 틱 모자라면 체결되지 않는다
    @Test
    fun `매수 가격이 매도 가격과 같으면 체결된다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 1))

        assertEquals(listOf(1L), book.submit(order(10, Side.BUY, 100, 1)).makerIds())
    }

    @Test
    fun `매수 가격이 매도 가격보다 1 낮으면 체결되지 않는다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 1))

        assertEquals(emptyList(), book.submit(order(10, Side.BUY, 99, 1)))
        assertEquals(price(99), book.bestBid())
        assertEquals(price(100), book.bestAsk())
    }

    // 5. 체결 가격은 maker(북에 있던 주문) 가격이다
    @Test
    fun `매수 taker가 더 높은 가격을 불러도 maker 가격으로 체결된다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 3))

        val trade = book.submit(order(10, Side.BUY, 105, 3)).single()

        assertEquals(price(100), trade.price)
        assertEquals(Money(300), trade.notional) // notional(100, 3)
    }

    @Test
    fun `매도 taker가 더 낮은 가격을 불러도 maker 가격으로 체결된다`() {
        val book = OrderBook()
        book.submit(order(1, Side.BUY, 100, 3))

        val trade = book.submit(order(10, Side.SELL, 95, 3)).single()

        assertEquals(price(100), trade.price)
        assertEquals(Money(300), trade.notional)
    }
}
