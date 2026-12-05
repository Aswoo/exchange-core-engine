package io.github.aswoo.exchange.matching

import io.github.aswoo.exchange.common.Money
import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 명세 6~8: 여러 레벨 가로지르기, 부분체결 잔량, maker 잔량의 순번 유지. */
class OrderBookMatchingTest {
    private fun price(units: Long) = Price(units, 0)
    private fun qty(units: Long) = Quantity(units, 0)
    private fun order(id: Long, side: Side, price: Long, quantity: Long, sequence: Long = id) =
        Order(id, side, price(price), qty(quantity), sequence)

    // 6. 한 주문이 여러 주문·여러 가격 레벨을 가로지르고, 이벤트 순서가 우선순위 순서다
    @Test
    fun `한 주문이 여러 가격 레벨을 가로질러 우선순위 순서로 체결된다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 2))
        book.submit(order(2, Side.SELL, 100, 1))
        book.submit(order(3, Side.SELL, 101, 3))
        book.submit(order(4, Side.SELL, 102, 5))

        val trades = book.submit(order(10, Side.BUY, 105, 7))

        // 100원(1번, 2번) → 101원(3번) → 102원(4번의 일부)
        assertEquals(listOf(1L, 2L, 3L, 4L), trades.map { it.makerOrderId })
        assertEquals(listOf(100L, 100L, 101L, 102L), trades.map { it.price.units })
        assertEquals(listOf(2L, 1L, 3L, 1L), trades.map { it.quantity.units })
        assertEquals(listOf(Money(200), Money(100), Money(303), Money(102)), trades.map { it.notional })
        assertEquals(price(102), book.bestAsk()) // 4번이 잔량 4로 남아 있다
    }

    @Test
    fun `가로지르기는 내가 부른 가격에서 멈춘다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 2))
        book.submit(order(2, Side.SELL, 101, 3))
        book.submit(order(3, Side.SELL, 102, 5))

        val trades = book.submit(order(10, Side.BUY, 101, 10))

        assertEquals(listOf(1L, 2L), trades.map { it.makerOrderId }) // 102원은 내 가격 위라 체결되지 않는다
        assertEquals(price(102), book.bestAsk())
        assertEquals(price(101), book.bestBid()) // 못 채운 5개가 101원 매수로 쌓였다
    }

    // 7. taker가 다 못 채우면 남은 수량이 북에 쌓인다
    @Test
    fun `taker가 다 못 채우면 남은 수량이 호가창에 쌓인다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 3))

        val trades = book.submit(order(10, Side.BUY, 100, 5))

        assertEquals(1, trades.size)
        assertEquals(qty(3), trades.single().quantity)
        assertEquals(price(100), book.bestBid()) // 남은 2개가 매수로 쌓였다
        assertNull(book.bestAsk()) // 매도는 모두 소진됐다

        // 쌓인 잔량이 정확히 2개인지는 다음 주문이 만나 보면 안다.
        val next = book.submit(order(11, Side.SELL, 100, 10))
        assertEquals(listOf(10L), next.map { it.makerOrderId })
        assertEquals(qty(2), next.single().quantity)
    }

    @Test
    fun `완전히 체결되면 호가창에 아무것도 남지 않는다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 3))

        book.submit(order(10, Side.BUY, 100, 3))

        assertNull(book.bestBid())
        assertNull(book.bestAsk())
    }

    // 8. maker가 일부만 체결되면 남은 수량이 원래 순번을 유지한다
    @Test
    fun `일부만 체결된 maker는 같은 가격에서 계속 맨 앞이다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 5, sequence = 1))
        book.submit(order(2, Side.SELL, 100, 3, sequence = 2))

        val first = book.submit(order(10, Side.BUY, 100, 2))
        assertEquals(listOf(1L), first.map { it.makerOrderId })
        assertEquals(qty(2), first.single().quantity)

        // 1번의 남은 3개가 먼저 체결되고, 그다음 2번이 체결된다.
        val second = book.submit(order(11, Side.BUY, 100, 4))
        assertEquals(listOf(1L, 2L), second.map { it.makerOrderId })
        assertEquals(listOf(3L, 1L), second.map { it.quantity.units })
    }
}
