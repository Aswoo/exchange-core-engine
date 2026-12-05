package io.github.aswoo.exchange.matching

import io.github.aswoo.exchange.common.Price
import io.github.aswoo.exchange.common.Quantity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 명세 #4의 1~4: 취소 후 사라짐, 이후 체결 안 됨, 중간 취소 시 순서 유지, 레벨 제거. */
class OrderBookCancelTest {
    private fun price(units: Long) = Price(units, 0)
    private fun qty(units: Long) = Quantity(units, 0)
    private fun order(id: Long, side: Side, price: Long, quantity: Long, sequence: Long = id) =
        Order(id, side, price(price), qty(quantity), sequence)

    private fun OrderBook.askIds() = snapshot().asks.map { it.id }
    private fun OrderBook.bidIds() = snapshot().bids.map { it.id }

    // 1. 취소한 주문은 북에서 사라지고 최우선 호가가 갱신된다
    @Test
    fun `최우선 매도 주문을 취소하면 사라지고 다음 호가가 최우선이 된다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 3))
        book.submit(order(2, Side.SELL, 101, 2))

        val result = book.cancel(1)

        assertEquals(CancelResult.Cancelled(1, qty(3)), result)
        assertEquals(listOf(2L), book.askIds())
        assertEquals(price(101), book.bestAsk())
    }

    @Test
    fun `최우선 매수 주문을 취소하면 사라지고 다음 호가가 최우선이 된다`() {
        val book = OrderBook()
        book.submit(order(1, Side.BUY, 99, 4))
        book.submit(order(2, Side.BUY, 98, 1))

        val result = book.cancel(1)

        assertEquals(CancelResult.Cancelled(1, qty(4)), result)
        assertEquals(listOf(2L), book.bidIds())
        assertEquals(price(98), book.bestBid())
    }

    // 2. 취소된 주문은 이후에 체결되지 않는다
    @Test
    fun `취소된 주문은 이후 주문과 체결되지 않는다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 1))
        book.submit(order(2, Side.SELL, 101, 1))
        book.cancel(1)

        val trades = book.submit(order(10, Side.BUY, 105, 1))

        assertEquals(listOf(2L), trades.map { it.makerOrderId }) // 1번 대신 101원의 2번이 체결된다
        assertEquals(price(101), trades.single().price)
    }

    // 3. 같은 가격 줄의 중간 주문을 취소해도 나머지 순서는 유지된다
    @Test
    fun `같은 가격의 중간 주문을 취소해도 나머지 순서는 그대로다`() {
        val book = OrderBook()
        book.submit(order(1, Side.SELL, 100, 1))
        book.submit(order(2, Side.SELL, 100, 1))
        book.submit(order(3, Side.SELL, 100, 1))

        book.cancel(2)

        assertEquals(listOf(1L, 3L), book.askIds())
        val trades = book.submit(order(10, Side.BUY, 100, 2))
        assertEquals(listOf(1L, 3L), trades.map { it.makerOrderId })
    }

    // 4. 가격 레벨의 마지막 주문을 취소하면 레벨이 사라진다
    @Test
    fun `레벨의 마지막 주문을 취소하면 그 가격 레벨이 사라진다`() {
        val book = OrderBook()
        book.submit(order(1, Side.BUY, 99, 1))
        book.submit(order(2, Side.BUY, 98, 1))

        book.cancel(1)
        assertEquals(price(98), book.bestBid()) // 99원 레벨이 사라졌다

        book.cancel(2)
        assertNull(book.bestBid()) // 북이 비었다
    }

    @Test
    fun `같은 가격의 주문이 여러 개면 하나를 취소해도 레벨은 남는다`() {
        val book = OrderBook()
        book.submit(order(1, Side.BUY, 99, 1))
        book.submit(order(2, Side.BUY, 99, 1))

        book.cancel(1)

        assertEquals(price(99), book.bestBid())
        assertEquals(listOf(2L), book.bidIds())
    }
}
